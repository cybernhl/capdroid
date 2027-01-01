"""Platform detection for the WSL2 headless port. Pure logic, runs anywhere."""
import importlib.util
import pathlib
import unittest

spec = importlib.util.spec_from_loader("capdroid", loader=None)
capdroid = importlib.util.module_from_spec(spec)
source = pathlib.Path(__file__).resolve().parents[2] / "capdroid"
exec(compile(source.read_text(), str(source), "exec"), capdroid.__dict__)


class PlatformReport(unittest.TestCase):
    def test_mac_apple_silicon(self):
        r = capdroid.platform_report(system="darwin", machine="arm64", osrelease="")
        self.assertTrue(r["supported"]); self.assertTrue(r["bridge"]); self.assertFalse(r["wsl"])

    def test_intel_mac_rejected(self):
        r = capdroid.platform_report(system="darwin", machine="x86_64", osrelease="")
        self.assertFalse(r["supported"]); self.assertTrue(r["problems"])

    def test_linux_x86_64(self):
        r = capdroid.platform_report(system="linux", machine="x86_64", osrelease="6.8.0-generic")
        self.assertTrue(r["supported"]); self.assertFalse(r["bridge"]); self.assertFalse(r["wsl"])

    def test_wsl2_detected(self):
        r = capdroid.platform_report(system="linux", machine="x86_64",
                                     osrelease="5.15.153.1-microsoft-standard-WSL2")
        self.assertTrue(r["supported"]); self.assertTrue(r["wsl"])

    def test_wsl_home_on_windows_drive_warns(self):
        r = capdroid.platform_report(system="linux", machine="x86_64",
                                     osrelease="microsoft-standard-WSL2", home="/mnt/c/Users/x")
        self.assertTrue(any("/mnt/" in p for p in r["problems"]))

    def test_arm_linux_rejected(self):
        r = capdroid.platform_report(system="linux", machine="aarch64", osrelease="")
        self.assertFalse(r["supported"])

    def test_native_windows_points_to_wsl2(self):
        r = capdroid.platform_report(system="win32", machine="AMD64", osrelease="")
        self.assertFalse(r["supported"])
        self.assertTrue(any("WSL2" in p for p in r["problems"]))


if __name__ == "__main__":
    unittest.main()
