# AirPlay Receiver for Android TV

A local receiver for Android TV, Google TV and Fire TV, Android 8.0 or later. Each device displays **one session**. Other senders receive a busy response until the active AirPlay connection ends.

| Feature | Behavior |
| --- | --- |
| Discovery | Bonjour `_airplay._tcp:7000` and `_raop._tcp:5000`. The control channel negotiates an available video port if 7000 is occupied. |
| AirPlay video | H.264 via MediaCodec and SurfaceView, up to 1920 × 1080 at 60 fps. Hardware decoding is preferred. The sender selects the actual rate. Fullscreen with black #000000 letterboxing. |
| AirPlay audio | AAC-ELD over UDP, 480 samples per packet. Stereo at 44.1 or 48 kHz, mono at 16, 24, 44.1 or 48 kHz. MediaCodec decodes to 16-bit PCM for AudioTrack. |
| Interactive mode | Minimum delay is on by default. Video never waits for the audio clock. Sound can follow the image on TVs with a slow output path. |
| Movie mode | Disable Minimum delay to schedule video against the measured AudioTrack clock. Fine-tune the offset by ±500 ms. |
| Remote | Use the D-pad to navigate the receiver. Controls hide automatically when mirroring starts. |

[OpenDisplay](https://github.com/alexqem/OpenDisplay) can adjust desktop scaling and HiDPI on Mac. This receiver advertises 1080p60. Higher desktop resolutions do not imply native 1440p/4K transport. ScreenMultiCodec/HEVC is unsupported.

## Setup

Install the [signed APK](#release-builds) with `adb -s "$serial" install -r "$apk"` after setting `serial` to the chosen ADB device and `apk` to the file path. Open the app and grant local network access on Android 17. Connect the sender and receiver to the same LAN with multicast enabled. Select the receiver in Screen Mirroring. A foreground service maintains discovery in the background. Enable notifications to open the player from an alert when automatic launch is unavailable. Drawing over other apps is optional. Settings lets you enable startup after boot. A manual stop persists across restarts.

Optional sender approval is off by default. The app remembers the verified sender identity. Approval is separate from AirPlay PIN/SRP. Reconnect after approval. Revoke entries under Trusted devices. If the receiver identity is unreadable, reset it explicitly in Settings and pair again.

## По-русски

В форке `stpork` разработка и проверка идут в `develop`. После приёмки изменения попадают в `main`, откуда выпускаются релизы. [Инструкция для Codex и разработчиков](AGENTS.md) описывает настройку после клонирования, подключение оригинала и порядок проверок.

Приёмник показывает одну сессию AirPlay. Подключите телевизор и Mac, iPhone или iPad к одной локальной сети. На Android 17 разрешите доступ к локальной сети. Откройте ресивер и выберите его в «Повторе экрана». Картинка сохраняет пропорции, поля полностью чёрные, меню скрывается автоматически.

Для работы с курсором оставьте включённой минимальную задержку. Видео H.264 до 1080p60 сразу поступает на экран, звук AAC-ELD может отставать. Для фильмов выключите этот режим и при необходимости отрегулируйте синхронизацию. Выбор HiDPI на Mac меняет рабочий стол. Поток остаётся в пределах 1080p.

Один APK подходит для всех поддерживаемых архитектур. В настройках можно изменить имя, выбрать запуск при включении телевизора, разрешить уведомления и отозвать доверие к устройствам. После ручной остановки включите приём кнопкой запуска.

## Development

Clone the [stpork fork](https://github.com/stpork/airplay-tv-receiver). Read [AGENTS.md](AGENTS.md) for the first checkout, source map, upstream integration, TV tests and acceptance. Work goes to `origin/develop`. Releases come from `origin/main` after acceptance.

```sh
git clone --branch develop https://github.com/stpork/airplay-tv-receiver.git
cd airplay-tv-receiver
```

## Build and run

The checkout includes the shared [mobile CLI](scripts/mobile_runner.py). Use
the prerequisites below, `./run.sh help` for syntax and `./run.sh devices`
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
