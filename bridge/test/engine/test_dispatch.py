"""Contract tests using isolated homes; never invoke a real phone or Android CLI."""
import contextlib
import io
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[3]
NATIVE = "/tmp/capdroid-test-engine"
LEGACY = "/does/not/exist/android"


class Dispatch(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="capdroid-dispatch-")
        self.addCleanup(folder.cleanup)
        home = folder.name
        isolated = patch.dict(os.environ, {
            "HOME": home,
            "CFFIXED_USER_HOME": home,
            "PATH": "/usr/bin:/bin",
            "APKBOX_ANDROID": LEGACY,
            "ANDROID_CLI_APKSIM": "inherited",
        }, clear=True)
        isolated.start()
        self.addCleanup(isolated.stop)
        self.module = runpy.run_path(str(ROOT / "capdroid"))

    def test_native_uses_only_our_engine(self):
        with patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}), patch("shutil.which") as which:
            self.assertEqual(self.module["command"](["version"]), [NATIVE, "version"])
            self.assertNotIn("ANDROID_CLI_APKSIM", self.module["environment"]())
            which.assert_not_called()

    def test_legacy_unchanged_for_absent_and_empty_native_selection(self):
        for native in ({}, {"CAPDROID_ENGINE": ""}):
            with self.subTest(native=native), patch.dict(os.environ, native):
                self.assertEqual(
                    self.module["command"](["version"]),
                    [LEGACY, "apksim", "--", "version"],
                )
                self.assertEqual(self.module["environment"]()["ANDROID_CLI_APKSIM"], "1")

    def test_merged_child_environment(self):
        base = {"HOME": "/tmp/another-isolated-home", "ANDROID_CLI_APKSIM": "old", "DROIDSIM_ROOT": "/tmp/phone",
                "DYLD_INSERT_LIBRARIES": "/tmp/bridge.dylib"}
        with patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}):
            self.assertEqual(
                self.module["environment"](base),
                # Native mode removes only the legacy CLI opt-in. The phone's
                # explicitly supplied bridge is required for cross-app IPC.
                {"HOME": base["HOME"], "DROIDSIM_ROOT": base["DROIDSIM_ROOT"],
                 "DYLD_INSERT_LIBRARIES": base["DYLD_INSERT_LIBRARIES"]},
            )
        self.assertEqual(self.module["environment"](base), {**base, "ANDROID_CLI_APKSIM": "1"})
        self.assertEqual(base["ANDROID_CLI_APKSIM"], "old")

    def test_raw_preserves_native_failure_without_fallback(self):
        with patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}), patch("subprocess.call", return_value=2) as child:
            self.assertEqual(self.module["main"](["raw", "--", "run", "sample.apk"]), 2)
            child.assert_called_once()
            self.assertEqual(child.call_args.args[0], [NATIVE, "run", "sample.apk"])
            self.assertNotIn("ANDROID_CLI_APKSIM", child.call_args.kwargs["env"])

    def test_missing_native_binary_does_not_fall_back(self):
        stderr = io.StringIO()
        with patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}), patch(
            "subprocess.call", side_effect=FileNotFoundError(2, "No such file or directory", NATIVE),
        ) as child, contextlib.redirect_stderr(stderr):
            self.assertNotEqual(self.module["main"](["raw", "--", "version"]), 0)
            child.assert_called_once()
            self.assertEqual(child.call_args.args[0], [NATIVE, "version"])
            self.assertIn(NATIVE, stderr.getvalue())

    def test_native_doctor_uses_runtime_version_only(self):
        stdout = io.StringIO()
        result = subprocess.CompletedProcess([NATIVE, "version"], 0, "capdroid-engine 0.1.0\n", "")
        with patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}), patch(
            "subprocess.run", return_value=result,
        ) as child, contextlib.redirect_stdout(stdout):
            self.assertEqual(self.module["main"](["doctor"]), 0)
            child.assert_called_once()
            self.assertEqual(child.call_args.args[0], [NATIVE, "version"])
            self.assertNotIn("ANDROID_CLI_APKSIM", child.call_args.kwargs["env"])
            self.assertIn("capdroid-engine 0.1.0", stdout.getvalue())
            self.assertNotIn("android CLI", stdout.getvalue())

    def test_phone_and_apk_commands_run_on_the_native_engine(self):
        handlers = self.module["main"].__globals__
        for name, args in (("cmd_new", ["new"]), ("cmd_home", ["home"]), ("cmd_run", ["run", "sample.apk"]), ("cmd_start", ["start", "sample.apk"])):
            command = Mock(return_value=0)
            with self.subTest(args=args), patch.dict(os.environ, {"CAPDROID_ENGINE": NATIVE}), patch.dict(handlers, {name: command}):
                self.assertEqual(self.module["main"](args), 0)
                command.assert_called_once()
                self.assertEqual(handlers["command"](["version"]), [NATIVE, "version"])

    def test_google_provider_activity_has_a_screen_and_returns_to_requester(self):
        home = self.module["Home"].__new__(self.module["Home"])
        provider = self.module["MICROG_INSTANCES"][0]
        requester = "com.twitter.android"
        home.microg = {provider: Mock(**{"poll.return_value": None})}
        home.children = {requester: Mock(**{"poll.return_value": None})}
        home.front, home.keys, home.opening = requester, {requester: requester}, {}
        home.sheet, home.over = None, None
        home.tell = Mock()
        home.is_seen = lambda instance: home.front == instance
        home.show(provider)
        self.assertEqual(home.front, provider)
        self.assertEqual(home.tell.call_args_list[0].kwargs, {"show": provider, "title": "Google services"})
        self.assertEqual(home.tell.call_args_list[1].kwargs, {"front": provider})
        self.assertTrue(home.needs_microg())
        home.tell.reset_mock()
        home.show(requester)
        self.assertEqual(home.front, requester)
        self.assertEqual(home.tell.call_args_list[0].kwargs, {"front": requester})
        self.assertEqual(home.tell.call_args_list[1].kwargs, {"gone": provider})
        self.assertIn(provider, home.microg)

    def test_dead_google_provider_is_not_foregrounded(self):
        home = self.module["Home"].__new__(self.module["Home"])
        provider = self.module["MICROG_INSTANCES"][0]
        home.microg = {provider: Mock(**{"poll.return_value": 1})}
        home.front, home.keys = "requester", {}
        home.sheet, home.over = None, None
        home.tell = Mock()
        home.show(provider)
        self.assertEqual(home.front, "requester")
        home.tell.assert_not_called()

    def test_foreground_provider_is_kept_alive_when_temporarily_obscured(self):
        home = self.module["Home"].__new__(self.module["Home"])
        provider = self.module["MICROG_INSTANCES"][0]
        home.microg = {provider: Mock(**{"poll.return_value": None})}
        home.front = provider
        home.is_seen = lambda instance: False
        self.assertTrue(home.needs_microg())

    def test_microg_settings_entry_uses_managed_provider_not_installed_apps(self):
        home = self.module["Home"].__new__(self.module["Home"])
        home.uses_microg = True
        apk = self.module["microg_apks"]()[0]
        apk.parent.mkdir(parents=True, exist_ok=True)
        self.assertEqual(home.microg_settings_rows(), [])
        apk.touch()
        row, = home.microg_settings_rows()
        provider = self.module["MICROG_INSTANCES"][0]
        self.assertEqual(row["id"], f"{provider}/com.google.android.gms")
        self.assertEqual(row["apk"], str(apk))
        self.assertEqual(row["managedActivity"], "org.microg.gms.ui.MainSettingsActivity")
        self.assertIn(row["id"], home.microg_apps())
        self.assertNotIn(row["id"], self.module["installed_apps"]())
        home.uses_microg = False
        self.assertEqual(home.microg_settings_rows(), [])

    def test_microg_store_entry_uses_managed_companion(self):
        home = self.module["Home"].__new__(self.module["Home"])
        home.uses_microg = True
        services, store = self.module["microg_apks"]()
        store.parent.mkdir(parents=True, exist_ok=True)
        store.touch()
        row, = home.microg_settings_rows()
        self.assertEqual(row, {"id": "apkbox-home-store/com.android.vending", "apk": str(store),
                               "state": "", "managedActivity": "org.microg.vending.ui.MainActivity"})
        self.assertIn(row["id"], home.microg_apps())
        self.assertNotIn(row["id"], self.module["installed_apps"]())
        services.touch()
        settings, again = home.microg_settings_rows()
        self.assertEqual(settings["id"], "apkbox-home-gms/com.google.android.gms")
        self.assertEqual(again, row)
        home.uses_microg = False
        self.assertEqual(home.microg_settings_rows(), [])


if __name__ == "__main__":
    unittest.main()
