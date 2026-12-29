"""Portable mobile CLI. Project-specific packaging lives in scripts/build.sh."""
from __future__ import annotations

import fcntl
import hashlib
import json
import os
import plistlib
import re
import shutil
import subprocess as sp
import sys
import tempfile
import time
import zipfile
from dataclasses import dataclass
from pathlib import Path

AVDS = {"medium": "Medium_Phone_API_36", "avg": "Average_Phone_API_36", "tv": "TV_1080_API36"}
TARGETS = ("debug", "release", "production")
SPECIAL = {"bundle": "production", "apk": "production", "lint": "production",
           "lint-release": "release", "testflight": "production"}


@dataclass
class Options:
    action: str
    target: str
    platform: str = "android"
    device: str = ""
    serial: str = ""
    build: bool = False
    abi: str = "arm64-v8a"
    selected_kind: str = ""

    @property
    def sdk(self):
        if self.platform != "ios":
            return self.platform
        return "simulator" if self.target == "debug" and self.device != "phone" else "iphone"


def parse(args, apple=False, mac=False):
    action, *rest = args
    if action == "ios":
        action, rest = "debug", ["ios", *rest]
    if action not in TARGETS and action not in SPECIAL:
        raise ValueError(f"Unknown command: {action}")
    opts = Options(action, SPECIAL.get(action, action))
    seen = set()
    tokens = iter(rest)
    for token in tokens:
        if token in ("ios", "android", "android-arm", "macos"):
            field = "platform"
            if token == "android-arm":
                opts.abi = "armeabi-v7a"
            else:
                opts.platform = token
        elif token in AVDS or token == "phone":
            field = "device"
            opts.device = token
        elif token in ("build", "--build-only"):
            field = "build"
            opts.build = True
        elif token == "-s":
            field = "serial"
            opts.serial = next(tokens, "")
            if not re.fullmatch(r"[a-zA-Z0-9_][a-zA-Z0-9_.:\[\]-]*", opts.serial):
                raise ValueError("-s requires a serial or UDID")
        else:
            raise ValueError(f"Unknown option: {token}")
        if field in seen:
            raise ValueError(f"Repeated or conflicting {field}")
        seen.add(field)
    if opts.platform == "ios" and not apple:
        raise ValueError("This application only supports Android")
    if opts.platform == "macos" and not (mac and action == "testflight"):
        raise ValueError("Unsupported macOS target")
    if action in SPECIAL:
        if seen - {"platform"} or opts.abi == "armeabi-v7a":
            raise ValueError(f"{action} is a packaging command and takes no device options")
        if (action == "testflight") != (opts.platform in ("ios", "macos")):
            raise ValueError("Use testflight ios, or an Android packaging command")
        opts.build = True
    if opts.abi == "armeabi-v7a":
        if action not in ("release", "production"):
            raise ValueError("android-arm requires release or production")
        opts.build = True
    if opts.build and (opts.serial or opts.device):
        raise ValueError("Build-only does not take a device or -s")
    if opts.platform == "ios":
        if opts.device in AVDS:
            raise ValueError("Android AVDs cannot run iOS apps")
        if opts.target != "debug" and not (opts.device or opts.serial):
            opts.build = True
    return opts


def help_text(apple, mac):
    apk_kind = "portable" if os.environ.get("MOBILE_PORTABLE") == "1" else "ARM32"
    print("""./run.sh debug|release|production [android%s] [medium|avg|tv|phone] [-s ID] [build]
  debug       development build, DEBUG and higher
  release     optimized build, INFO and higher
  production  distribution optimizations, application logs off
  build       build only (--build-only), without contacting devices
  phone       first USB phone, or use -s SERIAL for an exact device
  android-arm %s release/production APK, build only
  bundle      signed production AAB
  apk         production APK, build only
  lint        production APK + Android lint
  lint-release  release APK + Android lint
  devices     list devices and emulator profiles
  help        show this help""" % ("|ios" if apple else "", apk_kind))
    if apple:
        print("""  ios         shorthand for debug ios (iPhone Simulator)
  ios phone   after a target, run on a provisioned iPhone
  release/production ios without a phone or UDID builds an unsigned .app
  testflight ios  export a signed IPA locally""")
    if mac:
        print("  testflight macos  export a signed PKG locally")


def output(*args, timeout=30):
    return sp.check_output(args, text=True, timeout=timeout).strip()


def run(*args, **kwargs):
    sp.run(args, check=True, **kwargs)


def digest(path):
    h = hashlib.sha256()
    files = sorted(path.rglob("*")) if path.is_dir() else [path]
    for item in files:
        if item.is_file():
            if item != path:
                h.update(str(item.relative_to(path)).encode() + b"\0")
                h.update(item.stat().st_size.to_bytes(8, "big"))
            with item.open("rb") as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    h.update(chunk)
    return h.hexdigest()


def verify_bundle(path):
    # Gradle may write the JAR signature last. Streaming JAR readers require
    # manifest and signature entries first. Payload and signed content stay intact.
    def order(name):
        if name == "META-INF/MANIFEST.MF":
            return 0
        if name.startswith("META-INF/"):
            return 1 if name.endswith(".SF") else 2
        return 3

    ordered = path.with_suffix(".ordered")
    with zipfile.ZipFile(path) as src:
        names = src.namelist()
        if len(set(names)) != len(names) or not any(name.endswith(".SF") for name in names):
            raise RuntimeError("Unsigned bundle or duplicate entries")
        if sorted(names, key=order) != names:
            with zipfile.ZipFile(ordered, "w") as dst:
                for name in sorted(names, key=order):
                    dst.writestr(src.getinfo(name), src.read(name))
    if ordered.exists():
        ordered.replace(path)
    output("jarsigner", "-verify", path, timeout=120)


def publish(stage, project, opts):
    out = stage.parent
    ext = {"bundle": ".aab", "testflight": ".pkg" if opts.platform == "macos" else ".ipa"}
    suffix = ext.get(opts.action, ".apk" if opts.platform == "android" else ".app")
    artifact, = stage.glob(f"{project}-*{suffix}")
    if suffix == ".aab":
        verify_bundle(artifact)
    if suffix == ".app":
        info = plistlib.loads((artifact / "Info.plist").read_bytes())
        if info["CFBundleIdentifier"] != os.environ["MOBILE_ID"]:
            raise ValueError("Unexpected iOS bundle identifier")
    if opts.action.startswith("lint"):
        artifact = artifact.rename(artifact.with_name(artifact.stem + "-lint.apk"))
    symbols = stage / "symbols"
    metadata = stage / "build.json"
    data = json.loads(metadata.read_text()) if metadata.exists() else {}
    data.update(file=artifact.name, platform=opts.platform, mode=opts.target,
                sha256=digest(artifact), action=opts.action)
    data.pop("symbols", None)
    (symbols / "build.json").write_text(json.dumps(data, indent=2) + "\n")
    folder = out / "symbols" / project
    folder.mkdir(parents=True, exist_ok=True)
    records = folder / (artifact.name + "-" + stage.name[len(project) + 2:])
    symbols.rename(records)
    for other in stage.iterdir():
        if other not in (metadata, artifact):
            if opts.action.startswith("lint"):
                other.rename(records / other.name)
            else:
                other.replace(out / other.name)
    dest = out / artifact.name
    if dest.is_dir():
        if dest.is_symlink() or not (dest / "Info.plist").is_file():
            raise ValueError(f"Refusing to overwrite {dest}")
        dest.rename(stage / "previous.app")
    try:
        artifact.replace(dest)
    except OSError:
        if (stage / "previous.app").exists():
            (stage / "previous.app").rename(dest)
        raise
    print(f"Built {dest}\nSymbols and verification: {records}", flush=True)
    return dest


def build(project, opts, udid=""):
    out = (Path.cwd().parent / "builds").resolve()
    out.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=f".{project}-", dir=out) as folder:
        stage = Path(folder)
        symbols = stage / "symbols"
        symbols.mkdir()
        flags = ["--debug"]
        if opts.target != "debug":
            flags = ["--release", "--tree-shake-icons", f"--split-debug-info={symbols}",
                     "--obfuscate" if opts.target == "production" else "--no-obfuscate"]
        run("bash", "scripts/build.sh", opts.action, opts.target, opts.platform, opts.abi,
            opts.sdk, *flags, env=dict(os.environ, MOBILE_OUT=folder, MOBILE_SYMBOLS=str(symbols)))
        if opts.sdk == "iphone" and udid:
            app, = stage.glob("*.app")
            sign_phone(app, udid)
            app.rename(app.with_name(app.stem + "-signed.app"))
        return publish(stage, project, opts)


def setup_android():
    home = Path.home()
    configured = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    paths = [Path(configured)] if configured else [home / "Library/Android/sdk", home / "Android/Sdk"]
    for sdk in paths:
        if (sdk / "platform-tools").is_dir():
            os.environ["ANDROID_HOME"] = os.environ["ANDROID_SDK_ROOT"] = str(sdk)
            os.environ["PATH"] = os.pathsep.join((str(sdk / "platform-tools"), str(sdk / "emulator"),
                                                  os.environ["PATH"]))
            break


def connections(only_serial="", *, physical_only=False):
    rows = []
    for line in output("adb", "devices", "-l").splitlines():
        fields = line.split()
        if len(fields) < 2 or fields[1] != "device":
            continue
        serial = fields[0]
        if only_serial and serial != only_serial:
            continue
        if serial.startswith("emulator-"):
            if physical_only:
                continue
            try:
                name = output("adb", "-s", serial, "emu", "avd", "name", timeout=5).splitlines()[0]
            except (sp.SubprocessError, IndexError):
                continue
            rows.append((serial, name))
        else:
            rows.append((serial, "usb" if any(f.startswith("usb:") for f in fields) else "network"))
    return rows


def start_avd(name):
    if name not in output("emulator", "-list-avds").splitlines():
        raise RuntimeError(f"No AVD named {name}. Run ./run.sh devices")
    print(f"Starting existing AVD {name}", flush=True)
    with tempfile.NamedTemporaryFile(prefix="mobile-emulator-", suffix=".log", delete=False) as log:
        keep_log = False
        try:
            proc = sp.Popen(["emulator", "-avd", name, "-no-snapshot-save"],
                            start_new_session=True, stdin=sp.DEVNULL, stdout=log, stderr=sp.STDOUT)
            end = time.monotonic() + 180
            while time.monotonic() < end:
                for serial, avd in connections():
                    if avd == name:
                        return serial
                if proc.poll() is not None:
                    break
                time.sleep(2)
            keep_log = True
        finally:
            if not keep_log:
                Path(log.name).unlink(missing_ok=True)
    raise RuntimeError(f"Could not start {name}. See {log.name}")


def select_android(opts, rows, default):
    avd = AVDS.get(opts.device)
    if opts.serial:
        kind = dict(rows).get(opts.serial)
        # A private AVD can itself be named "usb" or "network".
        physical = kind in ("usb", "network") and not opts.serial.startswith("emulator-")
        if not kind or (avd and avd != kind) or (opts.device == "phone" and not physical):
            raise RuntimeError("Requested ADB device unavailable or incompatible with the selector")
        return opts.serial, None
    if avd:
        return next((s for s, name in rows if name == avd), ""), avd
    usb = next((s for s, kind in rows if kind == "usb" and not s.startswith("emulator-")), "")
    if opts.device == "phone":
        if not usb:
            raise RuntimeError("No authorized physical USB device. Use -s SERIAL for a specific device")
        return usb, None
    # Reserve dedicated QA profiles for explicit selection.
    running = next((s for s, name in rows if name in AVDS.values()), "")
    return running or usb, AVDS[default]


def android_device(opts):
    rows = connections(opts.serial, physical_only=opts.device == "phone")
    serial, avd = select_android(opts, rows, os.environ["MOBILE_DEFAULT"])
    # An emulator serial names a port that a different AVD can reuse during the build.
    if serial:
        opts.selected_kind = dict(rows)[serial]
    else:
        serial = start_avd(avd)
        opts.selected_kind = avd
    end = time.monotonic() + 300
    while True:
        try:
            if output("adb", "-s", serial, "shell", "getprop", "sys.boot_completed") == "1":
                break
        except sp.SubprocessError:
            # During a cold boot adbd can restart after first appearing online.
            if not serial.startswith("emulator-"):
                raise
        if time.monotonic() >= end:
            raise RuntimeError(f"{serial} did not finish booting")
        time.sleep(2)
    if os.environ.get("MOBILE_PORTABLE") != "1":
        abis = output("adb", "-s", serial, "shell", "getprop", "ro.product.cpu.abilist").split(",")
        opts.abi = next((abi for abi in ("arm64-v8a", "armeabi-v7a") if abi in abis), "")
        if not opts.abi:
            raise RuntimeError(f"No compatible ARM ABI for {serial}: {abis}")
    return serial


def launch_android(apk, serial, opts):
    adb = ["adb", "-s", serial]
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools"
    latest = max((d for d in tools.iterdir() if re.fullmatch(r"\d+(\.\d+)+", d.name)),
                 key=lambda d: tuple(map(int, d.name.split("."))))
    manifest = output(latest / "aapt2", "dump", "badging", apk)
    package = os.environ["MOBILE_ID"]
    if opts.target == "debug":
        package = os.environ.get("MOBILE_DEBUG_ID") or package
    if not manifest.startswith(f"package: name='{package}' "):
        raise RuntimeError("APK identity mismatch")
    activity = re.search(r"^launchable-activity: name='([\w.$]+)'", manifest, re.M)
    if not activity:
        raise RuntimeError("No Android launcher activity")
    kind = dict(connections(serial)).get(serial)
    if not kind or (opts.selected_kind and kind != opts.selected_kind):
        raise RuntimeError(f"Lost or changed device {serial}")
    # A rejected upgrade must never turn into an uninstall or a downgrade.
    run(*adb, "install", "-r", apk, timeout=180)
    result = output(*adb, "shell", "am", "start", "-W", "-n",
                    package + "/" + activity[1], timeout=90)
    print(result)
    if "Status: ok" not in result:
        raise RuntimeError(f"Activity failed on {serial}")
    time.sleep(2)
    if not output(*adb, "shell", "pidof", package):
        raise RuntimeError(f"{package} exited immediately")


def simulators():
    data = json.loads(output("xcrun", "simctl", "list", "devices", "available", "-j"))
    return [d for group in data["devices"].values() for d in group
            if ".iPhone-" in d["deviceTypeIdentifier"]]


def phones():
    data = json.loads(output("xcrun", "devicectl", "list", "devices", "-q", "--json-output", "-"))
    result = []
    for device in data["result"]["devices"]:
        props = device.get("properties", {})
        hw = props.get("hardware", device.get("hardwareProperties", {}))
        conn = props.get("connection", device.get("connectionProperties", {}))
        if (hw.get("productFamily", hw.get("deviceType")) == "iPhone"
                and hw.get("fidelity", hw.get("reality")) == "physical"
                and conn.get("pairingState") == "paired"
                and (conn.get("transportType") in ("wired", "usb")
                     or conn.get("state", conn.get("tunnelState")) == "connected")):
            result.append((hw["udid"], conn.get("transportType")))
    return result


def iphone_device(opts):
    if opts.device != "phone":
        uid = opts.serial or os.environ.get("MOBILE_SIMULATOR")
        prefix = os.environ["MOBILE_IOS_NAME"] + " iPhone "
        sims = [d for d in simulators() if (d["udid"] == uid if uid else d["name"].startswith(prefix))]
        if sims and opts.target == "debug":
            sim = max(sims, key=lambda d: d["state"] == "Booted")
            return sim["udid"]
        if sims and opts.serial:
            raise RuntimeError("The iPhone Simulator requires debug. Use ios phone for release/production")
        if not opts.serial:
            raise RuntimeError(f"No {prefix}simulator found. Use ./run.sh devices and -s UDID")
    for udid, transport in phones():
        if (udid == opts.serial if opts.serial else transport in ("wired", "usb")):
            opts.device = "phone"
            return udid
    raise RuntimeError("No matching paired iPhone. Check the USB connection, UDID and Developer Mode")


def sign_phone(app, udid):
    """Use an installed development profile. Never enroll a device or change team resources."""
    from datetime import datetime, timezone
    bundle = os.environ["MOBILE_ID"]
    team = os.environ["MOBILE_TEAM"]
    appid = f"{team}.{bundle}"
    if plistlib.loads((app / "Info.plist").read_bytes())["CFBundleIdentifier"] != bundle:
        raise RuntimeError("Unexpected device bundle ID")
    identities = output("security", "find-identity", "-v", "-p", "codesigning")
    library = Path.home() / "Library"
    paths = [Path.home() / ".config" / os.environ["MOBILE_PROJECT"] / "ios",
             library / "Developer/Xcode/UserData/Provisioning Profiles",
             library / "MobileDevice/Provisioning Profiles"]
    candidates = []
    for base in paths:
        for path in base.glob("*.mobileprovision"):
            proc = sp.run(["security", "cms", "-D", "-i", path], capture_output=True)
            if proc.returncode:
                continue
            profile = plistlib.loads(proc.stdout)
            rights = profile["Entitlements"]
            if (rights.get("application-identifier") not in (appid, team + ".*")
                    or not rights.get("get-task-allow")
                    or udid not in profile.get("ProvisionedDevices", [])
                    or profile["ExpirationDate"].replace(tzinfo=timezone.utc) <= datetime.now(timezone.utc)):
                continue
            for cert in profile["DeveloperCertificates"]:
                fingerprint = hashlib.sha1(cert).hexdigest().upper()
                if fingerprint in identities:
                    candidates.append((profile["ExpirationDate"], path, fingerprint))
    if not candidates:
        raise RuntimeError(f"Install a development profile for {appid} covering this iPhone in Xcode")
    _, path, identity = max(candidates)
    shutil.copyfile(path, app / "embedded.mobileprovision")
    rights = {"application-identifier": appid, "com.apple.developer.team-identifier": team,
              "get-task-allow": True, "keychain-access-groups": [appid]}
    sign = ["codesign", "--force", "--sign", identity, "--timestamp=none"]
    for item in (app / "Frameworks").iterdir():
        if item.suffix in (".framework", ".dylib"):
            run(*sign, item)
    with tempfile.NamedTemporaryFile(suffix=".plist") as spec:
        spec.write(plistlib.dumps(rights))
        spec.flush()
        run(*sign, "--entitlements", spec.name, app)
    run("codesign", "--verify", "--deep", "--strict", app)


def launch_ios(app, udid, opts):
    bundle = os.environ["MOBILE_ID"]
    if opts.sdk == "simulator":
        run("xcrun", "simctl", "bootstatus", udid, "-b", timeout=600)
        dev = Path(output("xcode-select", "-p"))
        for viewer in (dev.parent / "Applications/DeviceHub.app", dev / "Applications/Simulator.app"):
            if viewer.is_dir():
                sp.run(["open", viewer, "--args", "-CurrentDeviceUDID", udid])
                break
        run("xcrun", "simctl", "install", udid, app, timeout=600)
        run("xcrun", "simctl", "launch", "--terminate-running-process", udid, bundle, timeout=120)
    elif opts.target == "debug":
        # Flutter's device debugger enables JIT on iOS. Use the already signed app.
        run("flutter", "run", "--debug", "-d", udid, "--no-pub", "--no-resident",
            f"--use-application-binary={app}", cwd=os.environ["MOBILE_FLUTTER_APP"])
    else:
        run("xcrun", "devicectl", "device", "install", "app", "--device", udid, app)
        run("xcrun", "devicectl", "device", "process", "launch", "--device", udid,
            "--terminate-existing", bundle)


def list_devices(apple):
    if shutil.which("adb"):
        print(output("adb", "devices", "-l"))
    if shutil.which("emulator"):
        profiles = output("emulator", "-list-avds").splitlines()
        for alias, name in AVDS.items():
            print(alias, name, "available" if name in profiles else "missing")
    if apple and shutil.which("xcrun"):
        for sim in simulators():
            print(sim["name"], sim["udid"], sim["state"])
        for udid, kind in phones():
            print("iPhone", udid, kind)


def main(args):
    setup_android()
    project = os.environ["MOBILE_PROJECT"]
    apple = bool(os.environ.get("MOBILE_IOS_NAME"))
    mac = os.environ.get("MOBILE_MAC") == "1"
    if not args or args in (["help"], ["--help"], ["-h"]):
        help_text(apple, mac)
        return
    if args == ["devices"]:
        list_devices(apple)
        return
    opts = parse(args, apple, mac)

    lock = Path(os.environ["MOBILE_LOCK"])
    lock.parent.mkdir(parents=True, exist_ok=True)
    with lock.open("a") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        serial = ""
        if not opts.build:
            serial = android_device(opts) if opts.platform == "android" else iphone_device(opts)
            print(f"Selected {serial} for {project} {opts.target}", flush=True)
        artifact = build(project, opts, serial)
        if serial:
            if opts.platform == "android":
                launch_android(artifact, serial, opts)
            else:
                launch_ios(artifact, serial, opts)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except ValueError as exc:
        sys.exit(f"{exc}. See ./run.sh help")
    except sp.CalledProcessError as exc:
        sys.exit(f"{exc.cmd[0]} failed (exit {exc.returncode})")
    except (OSError, RuntimeError, sp.TimeoutExpired) as exc:
        sys.exit(str(exc))
