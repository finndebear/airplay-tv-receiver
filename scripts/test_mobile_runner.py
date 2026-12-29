"""CLI and safety checks. No external devices, installs, keys or SDKs needed."""
import itertools
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

if (Path(__file__).parent / "mobile_runner.py").exists():
    import mobile_runner as cli
else:
    import runner as cli


class Arguments(unittest.TestCase):
    def test_android_arm_help_matches_project_packaging(self):
        for portable, expected in (("1", "portable"), ("0", "ARM32")):
            with patch.dict(os.environ, MOBILE_PORTABLE=portable), patch("builtins.print") as show:
                cli.help_text(False, False)
                self.assertIn(f"android-arm {expected} release/production APK", show.call_args.args[0])

    def test_device_matrix(self):
        for target in cli.TARGETS:
            for device in [*cli.AVDS, "phone"]:
                for tail in itertools.permutations(["android", device, "-s SERIAL"]):
                    opts = cli.parse([target, *" ".join(tail).split()])
                    self.assertEqual((opts.device, opts.serial, opts.build), (device, "SERIAL", False))
            for platform in ("android", "ios"):
                for flag in ("build", "--build-only"):
                    self.assertTrue(cli.parse([target, flag, platform], True).build)
            opts = cli.parse([target, "ios"], True)
            self.assertEqual(opts.build, target != "debug")
            self.assertEqual(opts.sdk, "simulator" if target == "debug" else "iphone")
            phone = cli.parse([target, "phone", "ios"], True)
            self.assertEqual((phone.sdk, phone.build), ("iphone", False))
        self.assertEqual(cli.parse(["ios"], True), cli.parse(["debug", "ios"], True))
        for target in ["release", "production"]:
            self.assertEqual(cli.parse([target, "android-arm", "build"]).abi, "armeabi-v7a")

    def test_package_commands(self):
        for name in cli.SPECIAL:
            args = [name, "ios"] if name == "testflight" else [name]
            opts = cli.parse(args, True)
            self.assertTrue(opts.build)
            self.assertEqual(opts.target, "release" if name == "lint-release" else "production")
        self.assertTrue(cli.parse(["testflight", "macos"], True, True).build)

    def test_invalid_combinations(self):
        for line in ["bundle ios", "testflight", "lint phone", "debug ios avg", "release tv medium",
                     "debug phone build", "debug -s", "debug -s --build-only", "debug build -s A",
                     "production android ios", "debug -s a -s b", "debug android-arm", "debug bad",
                     "release build build", "testflight macos", "debug -s bad;id"]:
            with self.subTest(line=line), self.assertRaises(ValueError):
                cli.parse(line.split(), True)
        with self.assertRaises(ValueError):
            cli.parse(["ios"])

    @patch.dict(os.environ, MOBILE_PROJECT="example", MOBILE_DEFAULT="medium", MOBILE_IOS_NAME="Example")
    @patch.object(cli, "iphone_device")
    @patch.object(cli, "android_device")
    @patch.object(cli, "build")
    def test_build_only_never_touches_devices(self, build, android, ios):
        with tempfile.TemporaryDirectory() as work, patch.dict(os.environ, MOBILE_LOCK=work + "/lock"):
            for args in ("release build", "production ios", "testflight ios", "debug ios build",
                         "lint", "lint-release", "bundle", "apk"):
                cli.main(args.split())
        self.assertEqual(build.call_count, 8)
        android.assert_not_called()
        ios.assert_not_called()


class Devices(unittest.TestCase):
    @patch.object(cli, "output", return_value=cli.AVDS["tv"])
    @patch.object(cli.sp, "Popen")
    @patch.object(cli, "connections")
    def test_emulator_log_kept_only_for_reported_failure(self, connections, popen, output):
        name = cli.AVDS["tv"]
        with tempfile.TemporaryDirectory() as temp, patch.object(tempfile, "tempdir", temp), patch("builtins.print"):
            connections.return_value = [("emulator-5554", name)]
            self.assertEqual(cli.start_avd(name), "emulator-5554")
            self.assertEqual(list(Path(temp).iterdir()), [])
            connections.return_value = []
            popen.return_value.poll.return_value = 1
            with self.assertRaises(RuntimeError) as failure:
                cli.start_avd(name)
            log, = Path(temp).iterdir()
            self.assertIn(str(log), str(failure.exception))
            popen.side_effect = OSError("could not spawn")
            with self.assertRaises(OSError):
                cli.start_avd(name)
            self.assertEqual(list(Path(temp).iterdir()), [log])

    @patch.dict(os.environ, MOBILE_DEFAULT="tv", MOBILE_PORTABLE="1", MOBILE_ID="test.app")
    @patch.object(cli, "run", side_effect=AssertionError("install sent to replacement AVD"))
    @patch.object(cli, "output")
    @patch.object(cli, "connections")
    def test_reused_emulator_serial_cannot_redirect_install(self, connections, output, run):
        serial = "emulator-5554"
        manifest = "package: name='test.app' versionCode='1'\nlaunchable-activity: name='test.app.Main'"
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, ANDROID_HOME=temp):
            (Path(temp) / "build-tools/37.0.0").mkdir(parents=True)
            tv = [(serial, cli.AVDS["tv"])]
            qa = [(serial, "QA")]
            for args, before in ((["tv"], tv), (["-s", serial], tv), ([], tv), (["tv"], qa)):
                with self.subTest(args=args, before=before), patch.object(cli, "start_avd", return_value=serial):
                    connections.side_effect = [before, qa]
                    output.side_effect = ["1", manifest]
                    opts = cli.parse(["release", *args])
                    self.assertEqual(cli.android_device(opts), serial)
                    with self.assertRaises(RuntimeError):
                        cli.launch_android("file.apk", serial, opts)
                    run.assert_not_called()

    @patch.dict(os.environ, MOBILE_DEFAULT="tv", MOBILE_PORTABLE="1", MOBILE_ID="test.app")
    @patch.object(cli, "run")
    @patch.object(cli, "output")
    def test_usb_selection_and_install_skip_unrelated_emulators(self, output, run):
        def respond(*args, **kwargs):
            if args[1] == "devices":
                return "emulator-5554 device\nUSB device usb:1-1\nemulator-5556 device"
            if args[1] == "dump":
                return "package: name='test.app' versionCode='1'\nlaunchable-activity: name='test.app.Main'"
            if "start" in args:
                return "Status: ok"
            return "QA" if "emu" in args else "1"
        output.side_effect = respond
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, ANDROID_HOME=temp):
            (Path(temp) / "build-tools/37.0.0").mkdir(parents=True)
            for args in (["phone"], ["-s", "USB"]):
                with self.subTest(args=args):
                    output.reset_mock()
                    run.reset_mock()
                    opts = cli.parse(["release", *args])
                    self.assertEqual(cli.android_device(opts), "USB")
                    with patch.object(cli.time, "sleep"), patch("builtins.print"):
                        cli.launch_android("file.apk", "USB", opts)
                    run.assert_called_once_with("adb", "-s", "USB", "install", "-r", "file.apk", timeout=180)
                    self.assertEqual(sum("devices" in c.args for c in output.call_args_list), 2)
                    self.assertEqual(sum("emu" in c.args for c in output.call_args_list), 0)

    @patch.dict(os.environ, MOBILE_DEFAULT="avg", MOBILE_PORTABLE="0")
    @patch.object(cli, "connections", return_value=[("emulator-5554", cli.AVDS["avg"])])
    @patch.object(cli.time, "sleep")
    @patch.object(cli, "output", side_effect=[cli.sp.CalledProcessError(1, ["adb"]), "", "1", "arm64-v8a"])
    def test_cold_boot_waits_for_adb_on_same_device(self, output, sleep, connections):
        opts = cli.parse(["debug", "avg"])
        self.assertEqual(cli.android_device(opts), "emulator-5554")
        self.assertEqual(sleep.call_count, 2)
        self.assertTrue(all(call.args[2] == "emulator-5554" for call in output.call_args_list))

    def test_android_priority_and_qa_isolation(self):
        rows = [("emu1", "QA"), ("remote", "network"), ("usb1", "usb"), ("usb2", "usb"),
                ("emu2", cli.AVDS["avg"]), ("emu3", cli.AVDS["tv"])]
        for args, expected in [("", "emu2"), ("phone", "usb1"), ("phone -s usb2", "usb2"),
                               ("tv", "emu3"), ("medium", ""), ("-s remote", "remote")]:
            opts = cli.parse(["debug", *args.split()])
            self.assertEqual(cli.select_android(opts, rows, "medium")[0], expected)
        auto = cli.parse(["production"])
        self.assertEqual(cli.select_android(auto, rows[:4], "medium")[0], "usb1")
        self.assertEqual(cli.select_android(auto, rows[:2], "tv"), ("", cli.AVDS["tv"]))
        for args in ("-s missing", "phone -s emu2", "tv -s emu2"):
            with self.assertRaises(RuntimeError):
                cli.select_android(cli.parse(["release", *args.split()]), rows, "medium")
        with self.assertRaises(RuntimeError):
            cli.select_android(cli.parse(["debug", "phone"]), rows[:2], "medium")

    def test_avd_names_cannot_impersonate_physical_transports(self):
        serial = "emulator-5554"
        for name in ("usb", "network"):
            rows = [(serial, name), ("real", "usb")]
            with self.subTest(name=name, selector="phone -s"), self.assertRaises(RuntimeError):
                cli.select_android(cli.parse(["debug", "phone", "-s", serial]), rows, "tv")
            with self.subTest(name=name, selector="auto"):
                self.assertEqual(cli.select_android(cli.parse(["debug"]), rows, "tv")[0], "real")
                self.assertEqual(cli.select_android(cli.parse(["debug"]), rows[:1], "tv"), ("", cli.AVDS["tv"]))
            self.assertEqual(cli.select_android(cli.parse(["debug", "-s", serial]), rows, "tv")[0], serial)

    @patch.dict(os.environ, MOBILE_IOS_NAME="Demo", MOBILE_SIMULATOR="")
    @patch.object(cli, "phones", return_value=[("other", "localNetwork"), ("real", "wired")])
    @patch.object(cli, "simulators", return_value=[
        dict(name="Other iPhone", udid="foreign", state="Booted"),
        dict(name="Demo iPhone 18", udid="sim", state="Shutdown")])
    def test_ios_priority_and_physical_device(self, *_):
        for command, expected in [("ios", "sim"), ("debug ios phone", "real"),
                                  ("release ios -s real", "real"), ("debug ios -s foreign", "foreign"),
                                  ("production phone ios -s other", "other")]:
            opts = cli.parse(command.split(), True)
            self.assertEqual(cli.iphone_device(opts), expected)
            self.assertEqual(opts.sdk, "iphone" if expected in ("other", "real") else "simulator")
        for command in ["debug ios phone -s sim", "production ios -s sim", "debug ios -s missing"]:
            with self.assertRaises(RuntimeError):
                cli.iphone_device(cli.parse(command.split(), True))

    @patch.dict(os.environ, MOBILE_ID="test.app", MOBILE_DEBUG_ID="test.app.dev")
    @patch.object(cli, "connections", return_value=[("usb", "usb")])
    @patch.object(cli, "run", side_effect=cli.sp.CalledProcessError(1, ["adb"]))
    @patch.object(cli, "output", return_value="package: name='test.app' versionCode='1'\nlaunchable-activity: name='test.app.Main'")
    def test_failed_upgrade_never_uninstalls(self, output, run, connections):
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, ANDROID_HOME=temp):
            (Path(temp) / "build-tools/37.0.0").mkdir(parents=True)
            with self.assertRaises(cli.sp.CalledProcessError):
                cli.launch_android("file.apk", "usb", cli.parse(["production"]))
            run.assert_called_once_with("adb", "-s", "usb", "install", "-r", "file.apk", timeout=180)


    @patch.dict(os.environ, MOBILE_ID="test.app", MOBILE_FLUTTER_APP="app")
    @patch.object(cli, "run")
    def test_device_launch_paths(self, run):
        for target in cli.TARGETS:
            opts = cli.parse([target, "ios", "phone"], True)
            run.reset_mock()
            cli.launch_ios(Path("/tmp/example.app"), "UDID", opts)
            calls = [c.args for c in run.call_args_list]
            self.assertTrue(all("UDID" in args for args in calls))
            if target == "debug":
                self.assertEqual(calls[0][:2], ("flutter", "run"))
                self.assertIn("--use-application-binary=/tmp/example.app", calls[0])
            else:
                self.assertEqual(calls[0][3:5], ("install", "app"))
                self.assertEqual(calls[1][3:5], ("process", "launch"))

    @patch.object(cli, "output", return_value="List of devices attached\n"
                  "A device usb:1-1 product:phone\n"
                  "B unauthorized usb:1-1\nC offline usb:1-1\n192.0.2.1:5555 device")
    def test_usb_selection_excludes_offline_and_network(self, output):
        self.assertEqual(cli.connections(), [("A", "usb"), ("192.0.2.1:5555", "network")])


class Artifacts(unittest.TestCase):
    def test_separate_candidate_and_symbol_record(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            old = folder / "demo-1-production.apk"
            old.write_bytes(b"accepted")
            stage = folder / ".demo-test"
            symbols = stage / "symbols"
            symbols.mkdir(parents=True)
            (symbols / "mapping.txt").write_text("symbols")
            (stage / old.name).write_bytes(b"lint")
            with patch("builtins.print"):
                new = cli.publish(stage, "demo", cli.parse(["lint"]))
            self.assertEqual(new.read_bytes(), b"lint")
            self.assertEqual(old.read_bytes(), b"accepted")
            record, = (folder / "symbols/demo").glob("*/build.json")
            self.assertIn(cli.digest(new), record.read_text())
            self.assertTrue((record.parent / "mapping.txt").exists())


if __name__ == "__main__":
    unittest.main()
