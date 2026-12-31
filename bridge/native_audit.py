"""Reads the native libraries in an APK before it is installed, and says what they need.

An app's own System.loadLibrary is served inside apksim, so a missing library shows up as a
crash after launch with an unclear log. Every ELF library lists the libraries it needs
(DT_NEEDED) in its header; reading those lists at install time turns the crash into a report:
which libraries the app brings, which the system is known to have, which CapDroid shims, and
which are missing. The audit never blocks an install. See docs/NATIVE_SO_PLAN.md.

Usable by itself: python3 native_audit.py [--json] app.apk [more.apk ...]
Exit status is 1 when a needed library is missing, else 0.
"""
import json
import struct
import sys
import zipfile
from pathlib import Path

# Libraries apksim's Android 17 system is known or expected to provide by name. This is a
# name list, not a promise about behaviour: a library can be present and still be a stand-in.
SYSTEM = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libstdc++.so",
    "libandroid.so", "libjnigraphics.so", "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so",
    "libGLESv3.so", "libOpenSLES.so", "libaaudio.so", "libmediandk.so", "libmedia.so",
    "libnativewindow.so", "libsync.so", "libui.so", "libgui.so", "libbinder.so",
    "libutils.so", "libcutils.so", "libbase.so", "libcrypto.so", "libssl.so",
    "libsqlite.so", "libicuuc.so", "libicui18n.so", "libexpat.so", "libft2.so",
    "libharfbuzz_ng.so", "libminikin.so", "libsonivox.so", "libstagefright_foundation.so",
    "libwilhelm.so", "libOpenMAXAL.so", "libvulkan.so", "libcamera2ndk.so",
    "libneuralnetworks.so", "libRS.so", "librs.so", "libRSCpuRef.so", "libblas.so",
    "libandroid_runtime.so", "libart.so", "libdvm.so", "libnativehelper.so",
    "libjavacore.so", "libopenjdk.so", "libcore.so", "libconscrypt.so",
}

# Libraries CapDroid itself preloads as empty/fake-success stubs (bridge/build.sh, Bridge.load).
SHIMMED = {"libvulkan.so", "libcamera2ndk.so"}

MACHINES = {183: "arm64", 40: "arm", 62: "x86_64", 3: "x86", 243: "riscv64"}
PAGE = 16384


def elf(data):
    """What one ELF file says about itself, or None if it is not a 64-bit little-endian ELF.

    Returns {machine, soname, needed: [...], align: the smallest PT_LOAD alignment}.
    """
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        return None
    machine = struct.unpack_from("<H", data, 18)[0]
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phsize, phcount = struct.unpack_from("<HH", data, 54)
    if phsize != 56 or not 0 < phcount <= 128:
        return None
    loads, dynamic = [], None
    for i in range(phcount):
        at = phoff + i * phsize
        if at + phsize > len(data):
            return None
        kind = struct.unpack_from("<I", data, at)[0]
        offset, vaddr, filesz, align = struct.unpack_from("<QQ8xQ8xQ", data, at + 8)
        if kind == 1:        # PT_LOAD
            loads.append((vaddr, offset, filesz, align))
        elif kind == 2:      # PT_DYNAMIC
            dynamic = (offset, filesz)
    soname, needed = None, []
    if dynamic:
        offset, size = dynamic
        strtab, wanted = None, []
        for at in range(offset, min(offset + size, len(data) - 15), 16):
            tag, value = struct.unpack_from("<qQ", data, at)
            if tag == 0:     # DT_NULL
                break
            if tag == 1:     # DT_NEEDED
                wanted.append(("needed", value))
            elif tag == 14:  # DT_SONAME
                wanted.append(("soname", value))
            elif tag == 5:   # DT_STRTAB
                strtab = value
        if strtab is not None:
            base = next((off - va for va, off, filesz, _ in loads if va <= strtab < va + filesz), None)
            if base is not None:
                for what, at in wanted:
                    text = cstring(data, base + strtab + at)
                    if text:
                        if what == "soname":
                            soname = text
                        else:
                            needed.append(text)
    return {"machine": MACHINES.get(machine, str(machine)), "soname": soname, "needed": needed,
            "align": min((align for *_, align in loads), default=0)}


def cstring(data, at):
    if not 0 <= at < len(data):
        return None
    end = data.find(b"\0", at, at + 512)
    return data[at:end].decode("utf-8", "replace") if end > at else None


def audit(apks):
    """The native libraries of an APK set (base plus splits), and what they need.

    Returns {libraries: [{name, abi, apk, machine, soname, needed, align, stored}],
             abis: [...], missing: [...], shimmed: [...], unaligned: [...], foreign: [...]}
    A needed library counts as present when the set bundles it, the system is known to
    have it, or CapDroid shims it; anything else is missing.
    """
    libraries = []
    for apk in apks:
        try:
            with zipfile.ZipFile(apk) as z:
                for info in z.infolist():
                    parts = info.filename.split("/")
                    if len(parts) != 3 or parts[0] != "lib" or not parts[2].endswith(".so"):
                        continue
                    about = elf(z.read(info)) or {}
                    libraries.append({"name": parts[2], "abi": parts[1], "apk": Path(apk).name,
                                      "stored": info.compress_type == zipfile.ZIP_STORED, **about})
        except (OSError, zipfile.BadZipFile, RuntimeError, NotImplementedError):
            continue
    bundled = {lib["name"] for lib in libraries} | {lib["soname"] for lib in libraries if lib.get("soname")}
    needed = {name for lib in libraries for name in lib.get("needed", [])}
    return {
        "libraries": libraries,
        "abis": sorted({lib["abi"] for lib in libraries}),
        "missing": sorted(needed - bundled - SYSTEM),
        "shimmed": sorted(needed & SHIMMED - bundled),
        "unaligned": sorted(lib["name"] for lib in libraries if lib.get("align", 0) < PAGE),
        "foreign": sorted(lib["name"] for lib in libraries if lib.get("machine") not in (None, "arm64")),
    }


def describe(report):
    """The audit in words, for a terminal or an install log."""
    lines = []
    if not report["libraries"]:
        return "native: no native libraries"
    lines.append(f"native: {len(report['libraries'])} libraries ({', '.join(report['abis'])})")
    for lib in report["libraries"]:
        needs = ", ".join(lib.get("needed", [])) or "nothing"
        lines.append(f"  {lib['abi']}/{lib['name']}: needs {needs}")
    if report["missing"]:
        lines.append(f"native: MISSING {', '.join(report['missing'])} — the app may crash when it loads them")
    if report["shimmed"]:
        lines.append(f"native: {', '.join(report['shimmed'])} provided by CapDroid's stub")
    if report["unaligned"]:
        lines.append(f"native: not 16 KB aligned: {', '.join(report['unaligned'])}")
    if report["foreign"]:
        lines.append(f"native: not arm64: {', '.join(report['foreign'])}")
    if not report["missing"]:
        lines.append("native: every needed library is bundled, in the system, or shimmed")
    return "\n".join(lines)


def main(argv):
    as_json = "--json" in argv
    apks = [a for a in argv if a != "--json"]
    if not apks:
        print(__doc__.strip().splitlines()[-2], file=sys.stderr)
        return 2
    report = audit(apks)
    print(json.dumps(report, indent=1) if as_json else describe(report))
    return 1 if report["missing"] else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
