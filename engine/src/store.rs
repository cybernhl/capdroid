//! Where the phone keeps its apps. Every instance is a folder of its own, and holds the apps installed there:
//!
//!     ROOT/run/INSTANCE/data/app/PACKAGE-XYZ/base.apk the app, with its other parts beside it and its libraries in lib/arm64
//!     ROOT/run/INSTANCE/data/data/PACKAGE/            what the app keeps
//!     ROOT/run/INSTANCE/control.sock                  answers while the instance runs
//!     ROOT/run/INSTANCE/.lock                         locked for as long as it runs

use crate::apk::{self, Apk, Problem};
use crate::zip::Zip;
use std::{
    env,
    fs::{self, File},
    io,
    os::fd::AsRawFd,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
};

pub const SDK: i32 = 37;
const STORAGE: &str = "INSTALL_FAILED_INSUFFICIENT_STORAGE";
const INTERNAL: &str = "INSTALL_FAILED_INTERNAL_ERROR";

pub struct Instance {
    pub name: String,
    pub path: PathBuf,
}

fn runs() -> PathBuf {
    let root = env::var_os("DROIDSIM_ROOT").map(PathBuf::from);
    root.unwrap_or_else(|| PathBuf::from(env::var_os("HOME").unwrap_or_default()).join(".apksim")).join("run")
}

unsafe extern "C" {
    fn flock(fd: i32, how: i32) -> i32;
}

impl Instance {
    pub fn new(name: &str) -> Result<Instance, String> {
        let fine = !name.is_empty() && name.len() < 200 && !name.starts_with(['.', '-']);
        if !fine || !name.chars().all(|c| c.is_ascii_alphanumeric() || "._-".contains(c)) {
            return Err(format!("{name:?} cannot be the name of an instance"));
        }
        Ok(Instance { name: name.into(), path: runs().join(name) })
    }

    pub fn all() -> Vec<Instance> {
        let names = fs::read_dir(runs()).into_iter().flatten().flatten().filter_map(|e| e.file_name().into_string().ok());
        let mut found: Vec<Instance> = names.filter_map(|n| Instance::new(&n).ok()).filter(|i| i.path.is_dir()).collect();
        found.sort_by(|a, b| a.name.cmp(&b.name));
        found
    }

    /// Where an app's APKs are. As on a phone, that is another folder after each installation.
    pub fn app(&self, package: &str) -> PathBuf {
        let apps = self.path.join("data/app");
        let mut found: Vec<PathBuf> = self.folders().filter(|(name, _)| name == package).map(|(_, path)| path).collect();
        found.sort_by_key(|p| fs::metadata(p).and_then(|m| m.modified()).ok());
        found.pop().unwrap_or_else(|| apps.join(format!("{package}-0")))
    }

    fn folders(&self) -> impl Iterator<Item = (String, PathBuf)> {
        let found = fs::read_dir(self.path.join("data/app")).into_iter().flatten().flatten();
        found.filter(|e| e.path().join("base.apk").is_file()).filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            Some((name.split('-').next()?.to_string(), e.path()))
        })
    }

    /// The folders with what an app keeps.
    pub fn data(&self, package: &str) -> [PathBuf; 5] {
        ["data/data", "data/user_de/0", "data/system/keystore", "sdcard/Android/data", "sdcard/Android/media"].map(|f| self.path.join(f).join(package))
    }

    pub fn apps(&self) -> Vec<String> {
        let mut names: Vec<String> = self.folders().map(|(name, _)| name).filter(|n| apk::valid_name(n)).collect();
        names.sort();
        names.dedup();
        names
    }

    /// Puts Gboard in this instance, once. Apps use it as the keyboard.
    pub fn ensure_gboard(&self, apk: &Path) -> Result<(), String> {
        if !self.app("com.google.android.inputmethod.latin").join("base.apk").is_file() {
            self.install(apk).map_err(|(_, why)| why)?;
        }
        Ok(())
    }

    /// Puts the system's WebView in this instance, once. Apps load it from there.
    pub fn ensure_webview(&self, apk: &Path) -> Result<(), String> {
        if !self.app("com.android.webview").join("base.apk").is_file() {
            self.install(apk).map_err(|(_, why)| why)?;
        }
        // The Chromium APK does not carry this one: a phone has it in /system, and WebView loads it by name.
        let support = apk.with_file_name("libwebviewchromium_plat_support.so");
        let into = self.app("com.android.webview").join("lib/arm64/libwebviewchromium_plat_support.so");
        fs::create_dir_all(into.parent().unwrap()).map_err(|e| e.to_string())?;
        fs::copy(&support, &into).map_err(|e| format!("{}: {e}", support.display()))?;
        Ok(())
    }

    /// Takes the instance for this process, and for the program that it becomes. None while it runs already.
    pub fn lock(&self) -> io::Result<Option<File>> {
        fs::create_dir_all(&self.path)?;
        let file = File::options().create(true).append(true).open(self.path.join(".lock"))?;
        // SAFETY: the descriptor belongs to `file`; 6 is LOCK_EX | LOCK_NB
        Ok((unsafe { flock(file.as_raw_fd(), 6) } == 0).then_some(file))
    }

    pub fn is_running(&self) -> bool {
        self.path.join(".lock").exists() && matches!(self.lock(), Ok(None))
    }

    /// Forgets everything of this instance. What locks it stays.
    pub fn reset(&self) -> io::Result<()> {
        for entry in fs::read_dir(&self.path).into_iter().flatten().flatten().filter(|e| e.file_name() != ".lock") {
            if entry.file_type()?.is_dir() { fs::remove_dir_all(entry.path())? } else { fs::remove_file(entry.path())? }
        }
        Ok(())
    }

    pub fn uninstall(&self, package: &str) -> Result<(), Problem> {
        if !apk::valid_name(package) || !self.app(package).is_dir() {
            return Err(("DELETE_FAILED_INTERNAL_ERROR", format!("{package} is not installed")));
        }
        for path in self.folders().filter(|(name, _)| name == package).map(|(_, path)| path).chain(self.data(package)) {
            if path.exists() {
                fs::remove_dir_all(&path).map_err(|e| ("DELETE_FAILED_INTERNAL_ERROR", e.to_string()))?;
            }
        }
        let _ = fs::remove_file(self.path.join("data/system/uids").join(package));
        Ok(())
    }

    /// Installs an APK, or a folder with all parts of one app. The app that was there is replaced only once the new one is complete.
    pub fn install(&self, from: &Path) -> Result<Apk, Problem> {
        let mut files = Vec::new();
        if from.is_dir() {
            for entry in fs::read_dir(from).map_err(|e| (INTERNAL, e.to_string()))?.flatten() {
                if entry.path().extension().is_some_and(|e| e == "apk") {
                    files.push(entry.path());
                }
            }
            files.sort();
        } else {
            files.push(from.to_path_buf());
        }
        let mut parts = Vec::new();
        for file in &files {
            let (apk, zip) = apk::read(file)?;
            parts.push((file, apk, zip));
        }
        let base = parts.iter().position(|p| p.1.split.is_none()).ok_or(("INSTALL_FAILED_MISSING_SPLIT", "the main APK is missing".to_string()))?;
        parts.swap(0, base);
        let app = parts[0].1.clone();
        let mut names = std::collections::BTreeSet::new();
        for (file, part, _) in &parts {
            if part.package != app.package || part.version != app.version || !names.insert(&part.split) {
                return Err(("INSTALL_FAILED_INVALID_APK", format!("{} does not belong to this app", file.display())));
            }
            if part.signers != app.signers {
                return Err(("INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES", format!("{} has another signature", file.display())));
            }
        }
        if app.required_splits && parts.len() == 1 {
            return Err(("INSTALL_FAILED_MISSING_SPLIT", format!("{} needs its other parts", app.package)));
        }
        if app.min_sdk > SDK {
            return Err(("INSTALL_FAILED_OLDER_SDK", format!("{} needs Android {}, this is {SDK}", app.package, app.min_sdk)));
        }
        let before = self.app(&app.package);
        if let Ok((old, _)) = apk::read(&before.join("base.apk")) {
            if old.signers != app.signers {
                return Err(("INSTALL_FAILED_UPDATE_INCOMPATIBLE", format!("the installed {} has another signature", app.package)));
            }
            if old.version > app.version {
                return Err(("INSTALL_FAILED_VERSION_DOWNGRADE", format!("version {} is installed, this is {}", old.version, app.version)));
            }
        }
        let zips: Vec<&Zip> = parts.iter().map(|p| &p.2).collect();
        let native = |abi: &str| zips.iter().any(|z| z.entries.keys().any(|n| n.starts_with("lib/") && (abi.is_empty() || n.starts_with(&format!("lib/{abi}/")))));
        if native("") && !native("arm64-v8a") {
            return Err(("INSTALL_FAILED_NO_MATCHING_ABIS", format!("{} has no libraries for arm64", app.package)));
        }

        let apps = self.path.join("data/app");
        let new = apps.join(format!(".new-{}", app.package));
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default();
        let place = apps.join(format!("{}-{:x}", app.package, now.as_nanos()));
        let done = || -> io::Result<()> {
            if new.exists() {
                fs::remove_dir_all(&new)?;
            }
            fs::create_dir_all(new.join("lib/arm64"))?;
            for (file, part, zip) in &parts {
                let name = part.split.as_ref().map_or("base.apk".into(), |s| format!("split_{}.apk", s.replace('/', "_")));
                fs::copy(file, new.join(&name))?;
                for library in zip.entries.keys().filter_map(|n| n.strip_prefix("lib/arm64-v8a/")).filter(|n| !n.contains('/') && *n != "..") {
                    let library_path = new.join("lib/arm64").join(library);
                    fs::write(&library_path, zip.read(&format!("lib/arm64-v8a/{library}"))?)?;
                    // Chromium runs helpers such as crashpad_handler from this folder.
                    fs::set_permissions(&library_path, fs::Permissions::from_mode(0o755))?;
                }
            }
            fs::rename(&new, &place)?;
            if before.exists() { fs::remove_dir_all(&before) } else { Ok(()) }
        };
        done().map_err(|e| {
            let _ = fs::remove_dir_all(&new);
            (if e.kind() == io::ErrorKind::StorageFull { STORAGE } else { INTERNAL }, e.to_string())
        })?;
        Ok(app)
    }
}
