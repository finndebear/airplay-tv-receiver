# Airel · AirPlay receiver for Android TV

Mirror a Mac, iPhone or iPad to an Android TV, Google TV or Fire TV running Android 8.0 or later. A single sender owns the picture and sound. Another sender gets a busy response until the active session ends.

[Connect a sender](#setup) · [Run a debug build](#development) · [Build a signed APK](#release-builds) · [Diagnose playback](#diagnostics)

The [Android project](app/build.gradle) declares **1.6.0** (version code **8**). This is the source version. Check the version on the APK when installing a prebuilt package.

## Playback modes

| Feature | Behavior |
| --- | --- |
| Discovery | Bonjour `_airplay._tcp:7000` and `_raop._tcp:5000`. The control channel negotiates an available video port if 7000 is occupied. |
| AirPlay video | H.264 via MediaCodec and SurfaceView, up to 1920 × 1080 at 60 fps. Hardware decoding is preferred. The sender selects the actual rate. Fullscreen with black letterboxing. |
| AirPlay audio | AAC-ELD over UDP, 480 samples per packet. Stereo at 44.1 or 48 kHz, mono at 16, 24, 44.1 or 48 kHz. MediaCodec decodes to 16-bit PCM for AudioTrack. |
| Interactive mode | Minimum delay is on by default. Video never waits for the audio clock. Sound can follow the image on TVs with a slow output path. |
| Movie mode | Disable Minimum delay to schedule video against the measured AudioTrack clock. Fine-tune the offset by ±500 ms. |
| Remote | Use the D-pad to navigate the receiver. Controls hide automatically when mirroring starts. |

[OpenDisplay](https://github.com/alexqem/OpenDisplay) can adjust desktop scaling and HiDPI on Mac. This receiver advertises 1080p60. Higher desktop resolutions do not imply native 1440p/4K transport. ScreenMultiCodec/HEVC is unsupported.

## Setup

1. Install a signed build on the TV. With Platform-Tools, select the receiver in `adb devices -l`, set `serial` and `apk`, then run `adb -s "$serial" install -r "$apk"`.
2. Connect both devices to the same local network. Bonjour needs multicast. On Android 17 grant local network access when prompted.
3. Open Airel, choose a recognizable receiver name and start reception. On the sending device, open **Control Center → Screen Mirroring** and select that name.
4. For a desktop or game, leave **Minimum delay** enabled. For a film, turn it off and adjust the audio offset while watching speech.

The foreground service keeps discovery running in the background. Notifications let you return to the receiver when Android blocks automatic launch. Drawing over other apps is optional. Startup after boot is configurable. If you stopped reception manually, start it again in the app.

### Connection problems

| Symptom | What to check |
| --- | --- |
| The TV is missing from Screen Mirroring | Check local network permission, multicast and whether the receiver was stopped. Guest Wi-Fi can separate clients. |
| A second sender gets a busy response | End the first sender's session before reconnecting. |
| The TV asks for approval | Approve the sender and reconnect. Optional sender approval is off by default and separate from AirPlay PIN pairing. Revoke a sender under **Trusted devices**. |
| The receiver cannot read its identity | Use the explicit identity reset in Settings, then pair again. |
| Sound lags while mirroring the desktop | Minimum delay prioritizes video. Try movie mode before adjusting the offset. |

## Development

Clone the [stpork fork](https://github.com/stpork/airplay-tv-receiver). Read [AGENTS.md](AGENTS.md) for the first checkout, source map, upstream integration, TV tests and acceptance. Work goes to `origin/develop`. Releases come from `origin/main` after acceptance.

```sh
git clone --branch develop https://github.com/stpork/airplay-tv-receiver.git
cd airplay-tv-receiver
```

With JDK 21, the Android SDK and Python available, start with a build that needs neither a TV nor release credentials.

```sh
./gradlew testDebugUnitTest
./run.sh debug build
```

The debug package uses `com.airplay.android.dev`. It can coexist with the regular `com.airplay.android` package. Stop the other receiver before testing discovery on the same TV.

## Build and run

The checkout includes the shared [mobile CLI](scripts/mobile_runner.py). Use
the [SDK prerequisites](#release-builds), `./run.sh help` for syntax and `./run.sh devices`
to list devices. Airel targets Android only. Every APK is portable across
supported CPU architectures. The optional benchmark stays separate.

```text
./run.sh debug|release|production [android] [medium|avg|tv|phone] [-s SERIAL] [build]
```

| Command | Result |
|---|---|
| `./run.sh debug` | Development APK with debug symbols, debug signing and separate ID `com.airplay.android.dev` |
| `./run.sh release tv` | Optimized, minified APK with R8 and resource shrinking, INFO and higher application logs, on Android TV |
| `./run.sh production phone` | Distribution APK with application logs removed on the first authorized USB device |
| `./run.sh debug medium`, `./run.sh release avg` | Reuse or boot the corresponding shared AVD |
| `./run.sh production -s SERIAL` | Use exactly this ADB transport, including an explicitly connected TV |
| `./run.sh production build` | Build only. Equivalent to `./run.sh production --build-only` or `./run.sh apk` |
| `./run.sh bundle` | Signed production AAB. This Java app has no native libraries requiring ABI splits |
| `./run.sh lint`, `./run.sh lint-release` | Production or release APK plus Android Lint, with a separate output name |

Without a selector the launcher picks the first running shared AVD, then an
authorized USB device, otherwise it boots `TV_1080_API36`. Explicit selection
never falls back to another device. `build` accepts no device selector.
Installs use `adb install -r` with no automatic uninstall or data reset.
Validated files go to `../builds/airel-<version>-<target>.apk` or `.aab`.
Keep the records in `../builds/symbols/airel/` with the matching R8 mapping.
The CLI does not publish to a store or GitHub.

## Release builds

Use JDK 21, Bash, Python 3.9+ and the Gradle wrapper in the checkout. Point `ANDROID_HOME` at the SDK root. Set `JAVA_HOME` to JDK 21 if another Java version is selected. If the SDK packages are missing, install them with the Android command-line tools.

```sh
sdkmanager --sdk_root="$ANDROID_HOME" 'platforms;android-37.0' 'build-tools;37.0.0' 'platform-tools'
```

Run the following command at the repository root. A clean clone works without signing credentials.

```sh
./scripts/check.sh
```

The script runs unit tests and release lint, assembles one portable APK, checks ZIP alignment, contents, ART profile and logging, and writes a CycloneDX license inventory under `app/build/reports/`. It verifies the signature of signed builds. Add `--osv` for the same dependency lookup as CI. Only public Maven coordinates go to OSV.

| Local setup | File under `app/build/outputs/apk/release/` |
| --- | --- |
| Fresh clone | `app-release-unsigned.apk` for inspection and CI |
| Configured signing | `app-release.apk` for installation |

For signed builds put `airel.p12` (alias `airel`), `store.pass` and the matching
public certificate `airel.pem` in `~/.config/airel/android/`. Override the
directory with `AIREL_SIGNING_DIR`. The folder should be private (0700), files
0600. Keep an encrypted backup outside Git. Existing checkouts without this
configuration can use the legacy [keystore.properties](keystore.properties.example)
format. Preserve the signing identity for updates. An APK signed by an unrelated
key cannot directly replace an installed release. The wrapper requires signing
for release, production and bundle. Direct `./gradlew assembleRelease` retains
the production logging policy and supports unsigned inspection on a clean clone.
Keep the license inventory with your private build artifacts.

## Diagnostics

For the signed package use the service below. For debug, use `com.airplay.android.dev/com.airplay.android.AirPlayService` instead.

```sh
adb devices -l
# Set serial to the chosen device before running the next command.
adb -s "${serial:?Choose an ADB serial}" shell dumpsys activity service com.airplay.android/.AirPlayService
```

The receive-to-decode percentiles cover the receiver queue and codec through the output callback. The relative drift compares elapsed sender timestamps with elapsed decoder time, including clock drift. Compare stable motion intervals after startup. For actual input-to-screen delay, capture the source and panel together with a high-speed camera. AudioTrack timing excludes downstream TV processing.

The H.264 queue is limited to 40 access units and 8 MiB. Backpressure preserves reference pictures. The audio ring starts at 200 ms on typical devices and can grow to 240 ms on starvation. A small rate adjustment compensates for slow clock differences. None of these audio settings delay the video in Minimum delay mode.

## Startup benchmark

Use a dedicated Android 10+ device with no other receiver running. Set `serial` to its ADB serial. The optional target and test harness have separate package names and use local debug signing.

```sh
./gradlew -PmeasureStartup :app:assembleBenchmark :macrobenchmark:assembleBenchmark
adb -s "$serial" install -r -g app/build/outputs/apk/benchmark/app-benchmark.apk
adb -s "$serial" install -r -g macrobenchmark/build/outputs/apk/benchmark/macrobenchmark-benchmark.apk
adb -s "$serial" shell am instrument -w -e class com.airplay.benchmark.StartupBenchmark com.airplay.benchmark/androidx.test.runner.AndroidJUnitRunner
```

Each mode runs ten cold starts with or without the packaged ART profile. PixelCopy confirms that a synthetic H.264 frame reached the surface. The trace starts just before the decoder receives its parameters. It excludes network discovery, transport and panel delay. Use a physical device for performance comparisons.

## License

GPL-3.0. See [Third-party notices and source history](THIRD_PARTY_NOTICES.md).
