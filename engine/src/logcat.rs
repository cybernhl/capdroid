//! The phone's log. There is no logd here: an app writes its log to stderr, in the threadtime format. `capture` puts a small
//! process of our own behind that stderr, which passes every byte on as before and also writes `run/INSTANCE/log`, one complete
//! threadtime line each. `logcat` reads those files.

use crate::store::Instance;
use std::{
    collections::HashMap,
    env, fs,
    io::{self, Read, Seek, SeekFrom, Write},
    os::{
        fd::{AsRawFd, OwnedFd},
        unix::fs::MetadataExt,
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};

/// A log file is moved aside to `log.1` at this size, so an instance keeps at most twice as much.
const MOST: u64 = 4 << 20;
const PRIORITIES: &str = "VDIWEFS";

// ---- time ------------------------------------------------------------------------------------------------------------------------

#[repr(C)]
pub struct Tm {
    pub sec: i32,
    pub min: i32,
    pub hour: i32,
    pub mday: i32,
    pub mon: i32,
    pub year: i32,
    pub wday: i32,
    pub yday: i32,
    pub isdst: i32,
    gmtoff: i64,
    zone: *const u8,
}

unsafe extern "C" {
    fn localtime_r(time: *const i64, tm: *mut Tm) -> *mut Tm;
    fn mktime(tm: *mut Tm) -> i64;
    fn strftime(to: *mut u8, max: usize, format: *const u8, tm: *const Tm) -> usize;
    fn signal(which: i32, handler: usize) -> usize;
}

pub fn local(seconds: i64) -> Tm {
    // SAFETY: all zeros is a `tm`, and localtime_r fills it
    unsafe {
        let mut tm: Tm = std::mem::zeroed();
        localtime_r(&seconds, &mut tm);
        tm
    }
}

pub fn format_time(format: &str, seconds: i64) -> String {
    let mut out = [0u8; 256];
    let format = format!("{format}\0");
    // SAFETY: the format ends with 0 and `out` is as large as said
    let n = unsafe { strftime(out.as_mut_ptr(), out.len(), format.as_ptr(), &local(seconds)) };
    String::from_utf8_lossy(&out[..n]).into_owned()
}

fn now() -> (i64, u32) {
    let since = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default();
    (since.as_secs() as i64, since.subsec_millis())
}

fn stamp() -> String {
    let (seconds, millis) = now();
    format!("{}.{millis:03}", format_time("%m-%d %H:%M:%S", seconds))
}

/// Sets what a signal does: 0 is what it does by itself, 1 nothing.
pub fn on_signal(which: i32, handler: usize) {
    // SAFETY: only the two constant handlers are passed
    unsafe { signal(which, handler) };
}

// ---- lines -----------------------------------------------------------------------------------------------------------------------

#[derive(Debug, PartialEq)]
pub struct Entry<'a> {
    pub time: &'a str,
    pub pid: u32,
    pub tid: u64,
    pub priority: char,
    pub tag: &'a str,
    pub message: &'a str,
    /// Everything before the message
    pub header: &'a str,
}

/// "MM-DD HH:MM:SS.mmm  PID  TID P TAG     : message"
pub fn parse(line: &str) -> Option<Entry<'_>> {
    let time = line.get(..18)?;
    let digits = |b: &[u8]| time.bytes().zip(b"00-00 00:00:00.000").all(|(c, &p)| if p == b'0' { c.is_ascii_digit() } else { c == p }) && !b.is_empty();
    if !digits(time.as_bytes()) {
        return None;
    }
    let rest = line.get(18..)?.strip_prefix(' ')?.trim_start();
    let (pid, rest) = rest.split_once(' ')?;
    let (tid, rest) = rest.trim_start().split_once(' ')?;
    let (priority, rest) = rest.split_once(' ')?;
    let priority = priority.chars().next().filter(|c| priority.len() == 1 && PRIORITIES.contains(*c))?;
    let (tag, message) = rest.split_once(": ").or_else(|| rest.strip_suffix(':').map(|t| (t, "")))?;
    let header = &line[..line.len() - message.len()];
    Some(Entry { time, pid: pid.parse().ok()?, tid: tid.parse().ok()?, priority, tag: tag.trim_end(), message, header })
}

/// Gives every line of what an app writes a header: the other lines of one message get that of its first.
#[derive(Default)]
struct Stamper {
    header: String,
    at: Option<Instant>,
}

impl Stamper {
    fn line(&mut self, line: &str, pid: &str, now: Instant) -> String {
        if let Some(entry) = parse(line) {
            self.header = entry.header.to_string();
            self.at = Some(now);
            return line.to_string();
        }
        // Lines of one message come at once. What is written past the log, a stack trace for example, gets a tag of its own.
        let trace = line.starts_with("\tat ") || line.starts_with("Caused by: ") || line.starts_with("\t... ");
        if !self.header.is_empty() && (trace || self.at.is_some_and(|at| now.duration_since(at) < Duration::from_millis(20))) {
            self.at = Some(now);
            return format!("{}{line}", self.header);
        }
        format!("{} {pid:>5} {pid:>5} W System.err: {line}", stamp())
    }
}

struct LogFile {
    path: PathBuf,
    file: Option<fs::File>,
}

impl LogFile {
    fn write(&mut self, bytes: &[u8]) {
        // Opened anew if it was removed, for example by `reset` or `logcat -c`
        if self.file.as_ref().is_none_or(|f| f.metadata().map_or(true, |m| m.nlink() == 0)) {
            self.file = fs::File::options().create(true).append(true).open(&self.path).ok();
        }
        let Some(file) = &mut self.file else { return };
        let _ = file.write_all(bytes);
        if file.metadata().is_ok_and(|m| m.len() >= MOST) {
            let _ = fs::rename(&self.path, self.path.with_extension("1"));
            self.file = None;
        }
    }
}

/// The process behind an app's stderr: `__log FILE PID`. It ends when the app has ended, not before.
pub fn tee(path: &str, pid: &str) {
    for which in [1, 2, 3, 15] {
        on_signal(which, 1); // what ends the app's process group must not cut off its last words
    }
    let mut log = LogFile { path: path.into(), file: None };
    let (mut input, mut stamper, mut rest) = (io::stdin().lock(), Stamper::default(), Vec::new());
    let mut piece = vec![0; 1 << 16];
    loop {
        let n = match input.read(&mut piece) {
            Ok(n) => n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => 0,
        };
        let _ = io::stderr().write_all(&piece[..n]);
        rest.extend_from_slice(&piece[..n]);
        let whole = if n == 0 || rest.len() > 1 << 20 { rest.len() } else { rest.iter().rposition(|&b| b == b'\n').map_or(0, |i| i + 1) };
        if whole > 0 {
            let at = Instant::now();
            let mut out = String::new();
            for line in String::from_utf8_lossy(&rest[..whole]).lines() {
                // The empty line after a stack trace is none of logcat's
                if !line.is_empty() {
                    out += &stamper.line(line, pid, at);
                    out.push('\n');
                }
            }
            log.write(out.as_bytes());
            rest.drain(..whole);
        }
        if n == 0 {
            return;
        }
    }
}

/// Makes what `app` writes to stderr, and to stdout where that is the same, part of the instance's log too.
pub fn capture(instance: &Instance, app: &mut Command) -> io::Result<()> {
    let mut tee = Command::new(env::current_exe()?);
    tee.arg("__log").arg(instance.path.join("log")).arg(std::process::id().to_string()).stdin(Stdio::piped()).stdout(Stdio::null());
    let pipe = OwnedFd::from(tee.spawn()?.stdin.take().ok_or(io::ErrorKind::BrokenPipe)?);
    let same = |fd: i32| fs::metadata(format!("/dev/fd/{fd}")).map(|m| (m.dev(), m.ino())).ok();
    if same(io::stdout().as_raw_fd()).is_some_and(|out| Some(out) == same(io::stderr().as_raw_fd())) {
        app.stdout(Stdio::from(pipe.try_clone()?));
    }
    app.stderr(Stdio::from(pipe));
    Ok(())
}

// ---- logcat ----------------------------------------------------------------------------------------------------------------------

#[derive(Debug, Default)]
pub struct Options {
    format: String,
    epoch: bool,
    year: bool,
    dump: bool,
    follow: bool,
    clear: bool,
    silent: bool,
    crash_only: bool,
    nothing: bool,
    tail: Option<usize>,
    since: Option<String>,
    pid: Option<u32>,
    pattern: Option<String>,
    most: Option<usize>,
    file: Option<String>,
    tags: HashMap<String, usize>,
    other: Option<usize>,
}

fn priority(letter: &str) -> Option<usize> {
    let letter = letter.to_ascii_uppercase();
    match letter.as_str() {
        "*" => Some(0),
        _ if letter.len() == 1 => PRIORITIES.find(&letter),
        _ => None,
    }
}

impl Options {
    /// Where `-f FILE` wants the log.
    pub fn file(&self) -> Option<&str> {
        self.file.as_deref()
    }

    /// `cli`: the engine's own command, where -f follows. On a phone, `-f FILE` writes to a file, and logcat follows unless told not to.
    pub fn parse(args: &[&str], cli: bool) -> Result<Options, String> {
        let mut o = Options { format: "threadtime".into(), follow: !cli, ..Options::default() };
        let mut words = args.iter();
        let mut buffers = Vec::new();
        while let Some(&word) = words.next() {
            let (flag, inline) = match word.split_once('=') {
                Some((f, v)) if f.starts_with("--") => (f, Some(v)),
                _ if word.starts_with('-') && !word.starts_with("--") && word.len() > 2 => (&word[..2], Some(&word[2..])),
                _ => (word, None),
            };
            let mut value = || inline.or_else(|| words.next().copied()).ok_or_else(|| format!("{flag} needs a value"));
            match flag {
                "-d" | "--dump" => {
                    o.dump = true;
                    o.follow = false;
                }
                "-c" | "--clear" => o.clear = true,
                "-s" | "--silent" => o.silent = true,
                "-v" | "--format" => {
                    for format in value()?.split([',', ' ']) {
                        match format {
                            "brief" | "process" | "tag" | "raw" | "time" | "threadtime" | "long" => o.format = format.into(),
                            "epoch" => o.epoch = true,
                            "year" => o.year = true,
                            "printable" | "uid" | "usec" | "descriptive" => {}
                            _ => return Err(format!("unsupported format: {format}")),
                        }
                    }
                }
                "-b" | "--buffer" => buffers.extend(value()?.split(',').map(str::to_string)),
                "-t" | "-T" => {
                    let v = value()?;
                    match v.parse::<usize>() {
                        Ok(n) => o.tail = Some(n),
                        Err(_) => o.since = Some(v.to_string()),
                    }
                    if flag == "-t" {
                        o.follow = false;
                        o.dump = true;
                    } else if !o.dump {
                        o.follow = true;
                    }
                }
                "-f" if cli => o.follow = true,
                "-f" | "--file" => o.file = Some(value()?.to_string()),
                "--pid" => o.pid = Some(value()?.parse().map_err(|_| "--pid needs a number")?),
                "-e" | "--regex" => o.pattern = Some(value()?.to_string()),
                "-m" | "--max-count" => o.most = Some(value()?.parse().map_err(|_| "-m needs a number")?),
                "-r" | "-n" => {
                    value()?;
                    return Err(format!("unsupported option: {flag}"));
                }
                _ if word.starts_with('-') => return Err(format!("unsupported option: {word}")),
                _ => {
                    for spec in word.split_whitespace() {
                        let (tag, level) = spec.rsplit_once(':').unwrap_or((spec, if spec == "*" { "D" } else { "V" }));
                        let level = priority(level).ok_or_else(|| format!("invalid filter expression: {spec}"))?;
                        if tag == "*" {
                            o.other = Some(level);
                        } else {
                            o.tags.insert(tag.to_string(), level);
                        }
                    }
                }
            }
        }
        if !buffers.is_empty() {
            let shown = |b: &str| ["main", "system", "default", "all"].contains(&b);
            o.crash_only = !buffers.iter().any(|b| shown(b)) && buffers.iter().any(|b| b == "crash");
            o.nothing = !o.crash_only && !buffers.iter().any(|b| shown(b));
        }
        Ok(o)
    }

    fn wants(&self, e: &Entry) -> bool {
        let level = PRIORITIES.find(e.priority).unwrap_or(0);
        let least = self.tags.get(e.tag).copied().or(self.other).unwrap_or(if self.silent { 6 } else { 0 });
        level >= least
            && least < 6
            && !self.nothing
            && (!self.crash_only || ["AndroidRuntime", "DEBUG"].contains(&e.tag) && level >= 4)
            && self.pid.is_none_or(|p| p == e.pid)
            && self.pattern.as_ref().is_none_or(|p| crate::adbshell::matches(p, e.message, false))
    }

    fn show(&self, e: &Entry) -> String {
        let (p, tag, pid, m) = (e.priority, e.tag, e.pid, e.message);
        let mut time = e.time.to_string();
        if self.epoch || self.year {
            let seconds = seconds_of(e.time);
            if self.epoch {
                time = format!("{seconds}.{}", &e.time[15..]);
            } else {
                time = format!("{}-{time}", local(seconds).year + 1900);
            }
        }
        match self.format.as_str() {
            "brief" => format!("{p}/{tag:<8}({pid:>5}): {m}\n"),
            "process" => format!("{p}({pid:>5}) {m}  ({tag})\n"),
            "tag" => format!("{p}/{tag:<8}: {m}\n"),
            "raw" => format!("{m}\n"),
            "time" => format!("{time} {p}/{tag:<8}({pid:>5}): {m}\n"),
            "long" => format!("[ {time} {pid:>5}:{:>5} {p}/{tag:<8} ]\n{m}\n\n", e.tid),
            _ => format!("{time} {pid:>5} {:>5} {p} {tag:<8}: {m}\n", e.tid),
        }
    }
}

/// The log has no year: it is the latest one that does not put the line into the future.
fn seconds_of(time: &str) -> i64 {
    let number = |at: usize| time[at..at + 2].parse::<i32>().unwrap_or(0);
    let today = local(now().0);
    let year = if (number(0) - 1) > today.mon { today.year - 1 } else { today.year };
    // SAFETY: all zeros is a `tm`
    let mut tm: Tm = unsafe { std::mem::zeroed() };
    (tm.sec, tm.min, tm.hour, tm.mday, tm.mon, tm.year, tm.isdst) = (number(12), number(9), number(6), number(3), number(0) - 1, year, -1);
    // SAFETY: `tm` is filled
    unsafe { mktime(&mut tm) }
}

/// Reads what is new in one log, also across a rotation.
#[derive(Default)]
struct Tail {
    inode: u64,
    at: u64,
}

fn lines_from(path: &Path, at: &mut u64, out: &mut Vec<String>) {
    let Ok(mut file) = fs::File::open(path) else { return };
    if file.metadata().is_ok_and(|m| m.len() < *at) {
        *at = 0;
    }
    let mut bytes = Vec::new();
    if file.seek(SeekFrom::Start(*at)).is_err() || file.take(2 * MOST).read_to_end(&mut bytes).is_err() {
        return;
    }
    let whole = bytes.iter().rposition(|&b| b == b'\n').map_or(0, |i| i + 1);
    *at += whole as u64;
    out.extend(String::from_utf8_lossy(&bytes[..whole]).lines().map(str::to_string));
}

impl Tail {
    fn read(&mut self, folder: &Path, first: bool) -> Vec<String> {
        let (path, old) = (folder.join("log"), folder.join("log.1"));
        let inode = fs::metadata(&path).map_or(0, |m| m.ino());
        let mut out = Vec::new();
        if first {
            lines_from(&old, &mut 0, &mut out);
        } else if inode != self.inode && fs::metadata(&old).is_ok_and(|m| m.ino() == self.inode) {
            lines_from(&old, &mut self.at, &mut out);
        }
        if inode != self.inode {
            (self.inode, self.at) = (inode, 0);
        }
        lines_from(&path, &mut self.at, &mut out);
        out
    }
}

fn folders(name: Option<&str>) -> Result<Vec<PathBuf>, String> {
    Ok(match name {
        Some(name) => vec![Instance::new(name)?.path],
        None => Instance::all().into_iter().map(|i| i.path).collect(),
    })
}

/// The new lines of all the logs, merged by their time.
fn gather(tails: &mut HashMap<PathBuf, Tail>, name: Option<&str>, first: bool) -> Result<Vec<String>, String> {
    let mut lines = Vec::new();
    for folder in folders(name)? {
        let tail = tails.entry(folder.clone()).or_default();
        lines.extend(tail.read(&folder, first));
    }
    lines.sort_by(|a, b| a.get(..18).cmp(&b.get(..18))); // stable: the lines of one log stay in their order
    Ok(lines)
}

/// `gone` is set once nobody reads the output any more.
pub fn run(name: Option<&str>, options: &Options, out: &mut dyn Write, gone: &AtomicBool) -> Result<(), String> {
    let o = options;
    if o.clear {
        for folder in folders(name)? {
            let _ = fs::remove_file(folder.join("log.1"));
            if folder.join("log").exists() {
                fs::File::create(folder.join("log")).map_err(|e| format!("cannot clear the log: {e}"))?;
            }
        }
        return Ok(());
    }
    let mut tails = HashMap::new();
    let mut lines = gather(&mut tails, name, true)?;
    if let Some(since) = &o.since {
        lines.retain(|l| l.get(..since.len().min(18)).is_some_and(|t| t >= since.as_str()));
    }
    if let Some(n) = o.tail {
        lines.drain(..lines.len().saturating_sub(n));
    }
    let (mut count, mut first, starter) = (0, true, std::os::unix::process::parent_id());
    loop {
        let mut text = String::new();
        for e in lines.iter().filter_map(|l| parse(l)).filter(|e| o.wants(e)) {
            if o.most.is_some_and(|m| count >= m) {
                break;
            }
            if std::mem::take(&mut first) && o.format != "raw" {
                text += "--------- beginning of main\n";
            }
            text += &o.show(&e);
            count += 1;
        }
        if !text.is_empty() && out.write_all(text.as_bytes()).and_then(|_| out.flush()).is_err() {
            return Ok(());
        }
        // Whoever wanted to read this may have ended without a word
        if !o.follow || std::os::unix::process::parent_id() != starter || gone.load(Ordering::Relaxed) || o.most.is_some_and(|m| count >= m) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(100));
        lines = gather(&mut tails, name, false)?;
    }
}

/// The engine's own `logcat [--instance NAME] [-t N] [-f] FILTERS...`.
pub fn main(args: &[&str]) -> Result<u8, String> {
    let (mut name, mut rest) = (None, Vec::new());
    let mut words = args.iter();
    while let Some(&word) = words.next() {
        if word == "--instance" {
            name = Some(*words.next().ok_or("--instance needs a name")?);
        } else {
            rest.push(word);
        }
    }
    let options = Options::parse(&rest, true)?;
    if options.file().is_some() {
        return Err("logcat writes to its output here".into());
    }
    run(name, &options, &mut io::stdout().lock(), &AtomicBool::new(false))?;
    Ok(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    const LINE: &str = "12-27 15:52:27.008 70643 6499613 I dalvikvm: heap.cc:453 Using: this";

    #[test]
    fn parses_a_threadtime_line() {
        let e = parse(LINE).unwrap();
        assert_eq!((e.pid, e.tid, e.priority, e.tag, e.message), (70643, 6499613, 'I', "dalvikvm", "heap.cc:453 Using: this"));
        assert_eq!(parse("12-27 15:52:27.065 1 2 W HWUI    : x").unwrap().tag, "HWUI");
        assert_eq!(parse("\tat android.os.SystemClock.sleep(SystemClock.java:139)"), None);
        assert_eq!(parse(""), None);
    }

    #[test]
    fn gives_other_lines_a_header() {
        let (mut s, t) = (Stamper::default(), Instant::now());
        assert!(s.line("before any header", "7", t).contains(" W System.err: before any header"));
        s.line(LINE, "7", t);
        assert_eq!(s.line("second", "7", t), "12-27 15:52:27.008 70643 6499613 I dalvikvm: second");
        assert!(s.line("later", "7", t + Duration::from_secs(1)).contains("System.err: later"));
    }

    #[test]
    fn filters_and_formats() {
        let e = parse(LINE).unwrap();
        let wants = |args: &[&str]| Options::parse(args, true).unwrap().wants(&e);
        assert!(wants(&[]) && wants(&["dalvikvm:I", "*:S"]) && wants(&["-s", "dalvikvm"]));
        assert!(!wants(&["dalvikvm:W"]) && !wants(&["*:S"]) && !wants(&["-s", "other"]) && !wants(&["--pid=3"]));
        let show = |f: &str| Options::parse(&["-v", f], true).unwrap().show(&e);
        assert_eq!(show("brief"), "I/dalvikvm(70643): heap.cc:453 Using: this\n");
        assert_eq!(show("raw"), "heap.cc:453 Using: this\n");
        assert_eq!(show("threadtime"), format!("{LINE}\n"));
        assert!(Options::parse(&["-v", "color"], true).is_err());
        assert!(Options::parse(&["-f"], true).unwrap().follow);
        assert_eq!(Options::parse(&["-f", "/sdcard/x"], false).unwrap().file.as_deref(), Some("/sdcard/x"));
        assert!(!Options::parse(&["-t", "5"], false).unwrap().follow);
    }
}
