# capdroid on Windows (WSL2, headless)

## Why WSL2

Google's Android CLI has a Windows build, but **apksim** — the runtime
capdroid drives — does not: it ships only for macOS arm64 (Apple Silicon) and
Linux x86_64, and its platform check rejects Windows. So on a Windows
machine capdroid runs inside **WSL2**, where the Linux x86_64 apksim works.

The macOS phone shell (bridge library, Swift window, menu bar) does not run
on Linux/WSL2. What works headless, and is the point of this port:

`run --headless`, `start`, `ps`, `stop`, `shot`, `tree`, `inspect`, `tap`,
`type`, `key`, `log`, `smoke`, `audit`, `doctor`, `raw`

## One command

From this repo's `windows/` folder, in PowerShell or cmd:

```powershell
.\capdroid.cmd doctor
.\capdroid.cmd audit C:\path\to\app.apk
.\capdroid.cmd run C:\path\to\app.apk --headless
.\capdroid.cmd start C:\path\to\app.apk
.\capdroid.cmd shot shot.png
.\capdroid.cmd log -f
```

The first run sets everything up by itself, idempotently:

1. WSL2 + Ubuntu distro (`wsl --install`; a reboot may be asked once —
   reboot and run the same command again)
2. Python 3, git, curl inside the distro
3. Google's Android CLI (Linux x86_64) inside the distro
4. a capdroid checkout at `~/capdroid` inside the distro, kept updated

Later runs skip straight to capdroid. Windows file paths in arguments are
translated with `wslpath` automatically.

Overrides (environment variables): `CAPDROID_DISTRO` (default `Ubuntu`),
`CAPDROID_REPO`, `CAPDROID_BRANCH`.

## Rules that matter

- **Keep everything on the Linux filesystem.** capdroid, the Android CLI and
  `~/.apkbox`/`~/.apksim` must not live under `/mnt/c/...`: Unix sockets do
  not work reliably on Windows drives and file access is slow. The launcher
  already does this; APK paths on Windows drives are fine as arguments.
- **x86_64 Windows only.** apksim rejects ARM Linux, so ARM Windows/WSL2
  will not work.
- First `doctor`/`run` downloads apksim (a few hundred MB) through the
  Android CLI.
- No window is guaranteed headless; use `shot`/`tree`/`tap`/`type`/`key` to
  drive the app, or `raw` to pass options straight to apksim.

## Checking where you stand

`capdroid doctor` reports the platform (including WSL2 detection), whether
apksim is supported there, whether the bridge/phone shell is available, and
whether the Android CLI is installed — without downloading anything.
