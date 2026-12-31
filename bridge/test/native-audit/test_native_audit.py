"""Tests for bridge/native_audit.py with synthetic ELF libraries in synthetic APKs.

Run anywhere: python3 -m unittest discover bridge/test/native-audit
"""
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import native_audit


def make_elf(soname="libfoo.so", needed=("libc.so",), machine=183, align=16384):
    """A minimal ELF64 shared library: one PT_LOAD covering the file, one PT_DYNAMIC."""
    strings = b"\0" + soname.encode() + b"\0" + b"".join(n.encode() + b"\0" for n in needed)
    soname_at = 1
    needed_at, at = [], 1 + len(soname) + 1
    for name in needed:
        needed_at.append(at)
        at += len(name) + 1
    header, phdr = 64, 56
    dynamic_at = header + 2 * phdr
    entries = [(14, soname_at)] + [(1, n) for n in needed_at] + [(5, 0), (0, 0)]  # SONAME, NEEDED…, STRTAB, NULL
    strtab_at = dynamic_at + 16 * len(entries)
    entries[-2] = (5, strtab_at)  # vaddr == offset: the load segment starts at 0
    size = strtab_at + len(strings)
    data = bytearray(size)
    data[:4] = b"\x7fELF"
    data[4], data[5] = 2, 1
    struct.pack_into("<H", data, 16, 3)          # ET_DYN
    struct.pack_into("<H", data, 18, machine)
    struct.pack_into("<Q", data, 32, header)     # e_phoff
    struct.pack_into("<HH", data, 54, phdr, 2)   # e_phentsize, e_phnum
    struct.pack_into("<IIQQQQQQ", data, header, 1, 5, 0, 0, 0, size, size, align)
    struct.pack_into("<IIQQQQQQ", data, header + phdr, 2, 6, dynamic_at, dynamic_at, dynamic_at,
                     16 * len(entries), 16 * len(entries), 8)
    for i, (tag, value) in enumerate(entries):
        struct.pack_into("<qQ", data, dynamic_at + 16 * i, tag, value)
    data[strtab_at:] = strings
    return bytes(data)


def make_apk(folder, libraries, name="app.apk"):
    apk = Path(folder) / name
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("AndroidManifest.xml", b"")
        for path, data in libraries.items():
            z.writestr(path, data)
    return apk


class ElfTest(unittest.TestCase):
    def test_reads_soname_needed_machine_align(self):
        about = native_audit.elf(make_elf(needed=("libc.so", "libssl.so")))
        self.assertEqual(about["soname"], "libfoo.so")
        self.assertEqual(about["needed"], ["libc.so", "libssl.so"])
        self.assertEqual(about["machine"], "arm64")
        self.assertEqual(about["align"], 16384)

    def test_rejects_non_elf(self):
        self.assertIsNone(native_audit.elf(b"not a library"))
        self.assertIsNone(native_audit.elf(b""))


class AuditTest(unittest.TestCase):
    def test_missing_shimmed_unaligned_foreign(self):
        with tempfile.TemporaryDirectory() as folder:
            apk = make_apk(folder, {
                "lib/arm64-v8a/libfoo.so": make_elf(needed=("libc.so", "libbar.so", "libvulkan.so", "libgone.so")),
                "lib/arm64-v8a/libbar.so": make_elf("libbar.so", ("liblog.so",), align=4096),
                "lib/x86_64/libfoo.so": make_elf(machine=62),
            })
            report = native_audit.audit([apk])
        self.assertEqual(report["missing"], ["libgone.so"])
        self.assertEqual(report["shimmed"], ["libvulkan.so"])
        self.assertEqual(report["unaligned"], ["libbar.so"])
        self.assertEqual(report["foreign"], ["libfoo.so"])
        self.assertEqual(report["abis"], ["arm64-v8a", "x86_64"])
        self.assertIn("MISSING libgone.so", native_audit.describe(report))

    def test_no_native_libraries(self):
        with tempfile.TemporaryDirectory() as folder:
            report = native_audit.audit([make_apk(folder, {})])
        self.assertEqual(report["libraries"], [])
        self.assertEqual(report["missing"], [])
        self.assertEqual(native_audit.describe(report), "native: no native libraries")

    def test_split_apks_together(self):
        with tempfile.TemporaryDirectory() as folder:
            base = make_apk(folder, {"lib/arm64-v8a/libfoo.so": make_elf(needed=("libsplit.so",))}, "base.apk")
            split = make_apk(folder, {"lib/arm64-v8a/libsplit.so": make_elf("libsplit.so")}, "split.apk")
            self.assertEqual(native_audit.audit([base])["missing"], ["libsplit.so"])
            self.assertEqual(native_audit.audit([base, split])["missing"], [])


if __name__ == "__main__":
    unittest.main()
