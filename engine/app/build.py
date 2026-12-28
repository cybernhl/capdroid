#!/usr/bin/env python3
"""Puts the engine together: OUT/home gets everything that capdroid-engine needs to run apps.

    build.py SOURCE OUT [--no-boot]     after art/build.py, art/corelib.py, framework/framework.py and framework/native.py

--no-boot leaves out compiling Android's own Java code to machine code. Apps then start much slower."""
import os, re, shutil, subprocess, sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SRC, OUT = (Path(a).resolve() for a in sys.argv[1:3])
HOME, JAVA, WORK = OUT / "home", OUT / "java", OUT / "app"
SDK = Path(os.environ.get("ANDROID_HOME") or Path.home() / "Library/Android/sdk")
JDK = Path(os.environ.get("JAVA_HOME") or subprocess.run(["/usr/libexec/java_home", "-v", "21"], capture_output=True, text=True).stdout.strip())
BUILD_TOOLS = max((SDK / "build-tools").iterdir(), key=lambda p: [int(n) for n in re.findall(r"\d+", p.name)])
BOOT = ["core-oj", "core-libart", "okhttp", "bouncycastle", "apache-xml", "core-icu4j", "framework", "framework-modules"]  # as in ../src/main.rs


def replace(from_, to):
    """macOS ends programs whose file changes under them, and remembers the signature of the one before: so it is a new file."""
    new = to.with_name(to.name + ".new")
    shutil.copy(from_, new)
    new.replace(to)


def run(*command, **more):
    done = subprocess.run([str(c) for c in command], capture_output=True, text=True, **more)
    if done.returncode:
        raise SystemExit(f"build.py: {Path(str(command[0])).name} failed:\n" + (done.stdout + done.stderr)[-6000:])
    return done.stdout


def link(to, target):
    to.parent.mkdir(parents=True, exist_ok=True)
    if to.is_symlink() or to.exists():
        to.unlink()
    to.symlink_to(target)


def engine_jar():
    """The engine's own Java, compiled against all of Android's classes."""
    shutil.rmtree(WORK / "classes", ignore_errors=True)
    path = ":".join(str(JAVA / f"{n}.classes.jar") for n in BOOT)
    sources = sorted((HERE / "java").rglob("*.java"))
    run(JDK / "bin/javac", "-nowarn", "-source", "21", "-target", "21", "-XDignore.symbol.file",
        f"--patch-module=java.base={JAVA / 'core-oj.classes.jar'}:{JAVA / 'core-libart.classes.jar'}", "-cp", path, "-d", WORK / "classes", *sources)
    run(JDK / "bin/jar", "cf", WORK / "engine.jar", "-C", WORK / "classes", ".")
    run(JDK / "bin/java", "-cp", BUILD_TOOLS / "lib/d8.jar", "com.android.tools.r8.D8", "--release", "--min-api", "10000", "--classpath", JAVA / "framework.classes.jar",
        "--lib", JAVA / "core-oj.classes.jar", "--output", WORK / "capdroid-engine.jar", WORK / "engine.jar")
    link(HOME / "framework/capdroid-engine.jar", WORK / "capdroid-engine.jar")


# Libraries that classes of Android load for their native methods. The methods are answered elsewhere: by native/absent.cpp,
# and those of the media classes by libandroid_runtime.so
EMPTY = ["framework-connectivity-jni", "framework-connectivity-tiramisu-jni", "vintf_jni", "media_jni", "soundpool", "audioeffect_jni"]


def empty_libraries():
    for name in EMPTY:
        to = OUT / f"lib{name}.so"
        if not to.exists():
            run("clang", "-x", "c", "/dev/null", "-dynamiclib", "-arch", "arm64", "-mmacosx-version-min=14.4", "-install_name", f"@rpath/{to.name}", "-o", to)


def boot_image():
    """Android's own Java code as machine code, which every app maps."""
    folder = HOME / "boot"
    jars = [HOME / "framework" / f"{n}.jar" for n in BOOT]
    if (folder / "arm64/boot.art").exists() and (folder / "arm64/boot.art").stat().st_mtime > max(p.stat().st_mtime for p in [*jars, OUT / "libart.so"]):
        return
    shutil.rmtree(folder, ignore_errors=True)
    (folder / "arm64").mkdir(parents=True)
    env = {**os.environ, "ANDROID_ROOT": str(HOME / "system"), "ANDROID_DATA": str(WORK / "data"), "ANDROID_ART_ROOT": str(HOME / "art"),
           "ANDROID_I18N_ROOT": str(HOME / "i18n"), "ANDROID_TZDATA_ROOT": str(HOME / "tzdata"), "ANDROID_LOG_TAGS": "*:w", "TMPDIR": str(WORK)}
    run(HOME / "bin/dex2oat", "--runtime-arg", "-Xms64m", "--runtime-arg", "-Xmx2g", *(f"--dex-file={j}" for j in jars), *(f"--dex-location={j}" for j in jars),
        f"--image={folder}/arm64/boot.art", f"--oat-file={folder}/arm64/boot.oat", "--base=0x7070000000", "--instruction-set=arm64",
        f"--android-root={HOME / 'system'}", "--compiler-filter=speed", "--generate-build-id", "--no-watch-dog", "--instruction-set-variant=cortex-a76",
        f"-j{os.environ.get('JOBS', 6)}", env=env)


def main():
    (WORK / "data").mkdir(parents=True, exist_ok=True)
    for name in ("bin", "framework"):
        (HOME / name).mkdir(parents=True, exist_ok=True)
    for name in ("dalvikvm", "dex2oat"):
        link(HOME / "bin" / name, OUT / name)
    for name in (*(f"{n}.jar" for n in BOOT), "framework-res.apk", "compat.txt"):
        link(HOME / "framework" / name, JAVA / name)
    for name in ("art", "i18n", "tzdata"):
        link(HOME / name, OUT.parent / "run" / name)
    if (HOME / "system").is_symlink():
        (HOME / "system").unlink()
    for name in ("etc", "fonts"):
        link(HOME / "system" / name, OUT.parent / "run/system" / name)
    # Conscrypt reads these when /apex/com.android.conscrypt/cacerts is absent. They are the public AOSP roots.
    certs = SRC / "external/conscrypt/apex/ca-certificates/files"
    if not certs.is_dir():
        raise SystemExit(f"build.py: AOSP CA certificates are missing at {certs}")
    dest = OUT.parent / "run/system/etc/security/cacerts"
    dest.mkdir(parents=True, exist_ok=True)
    for file in certs.glob("*.0"):
        target = dest / file.name
        if not target.exists() or target.stat().st_mtime < file.stat().st_mtime:
            shutil.copy(file, target)
    for name, ending in (("keychars", "kcm"), ("keylayout", "kl")):
        for file in (OUT.parent / "src/frameworks/base/data/keyboards").glob(f"*.{ending}"):
            link(HOME / "system/usr" / name / file.name, file)
    link(HOME / "system/build.prop", HERE / "build.prop")
    link(HOME / "system/framework", HOME / "framework")
    run("cargo", "build", "--offline", "--release", "-p", "capdroid-engine", cwd=HERE.parent, env={**os.environ, "CARGO_TARGET_DIR": str(OUT / "cargo")})
    replace(OUT / "cargo/release/capdroid-engine", HOME / "bin/capdroid-engine")
    run("cargo", "build", "--offline", "--release", "--manifest-path", HERE.parent / "crates/paths/Cargo.toml", env={**os.environ, "CARGO_TARGET_DIR": str(OUT / "cargo")})
    (HOME / "lib").mkdir(exist_ok=True)
    empty_libraries()
    replace(OUT / "cargo/release/libpaths.dylib", HOME / "lib/libpaths.dylib")
    webview = OUT.parent / "webview/webview.apk"
    if webview.is_file():
        (HOME / "webview").mkdir(exist_ok=True)
        replace(webview, HOME / "webview/webview.apk")
        support = OUT / "libwebviewchromium_plat_support.so"
        if support.is_file():
            replace(support, HOME / "webview/libwebviewchromium_plat_support.so")
    gboard = OUT.parent / "gboard/gboard.apk"
    if gboard.is_file():
        (HOME / "gboard").mkdir(exist_ok=True)
        replace(gboard, HOME / "gboard/gboard.apk")
    engine_jar()
    if "--no-boot" not in sys.argv:
        boot_image()


if __name__ == "__main__":
    main()
