# AirPlay & DLNA Receiver for Android TV

Development happens on [`develop`](https://github.com/stpork/airplay-tv-receiver/tree/develop) in the stpork fork. Releases come from [`main`](https://github.com/stpork/airplay-tv-receiver/tree/main) after acceptance. See [AGENTS.md](AGENTS.md) for clone setup, upstream integration, checks and release rules.

A local receiver for Android TV, Google TV and Fire TV, Android 8.0 or later. Each device displays **one session**. A paused DLNA player keeps the screen until playback ends. Other senders receive a busy response.

| Feature | Behavior |
| --- | --- |
| Discovery | Bonjour `_airplay._tcp:7000` and `_raop._tcp:5000`. The control channel negotiates an available video port if 7000 is occupied. DLNA uses SSDP and UPnP. |
| AirPlay video | H.264 via MediaCodec and SurfaceView, up to 1920 × 1080 at 60 fps. Hardware decoding is preferred. The sender selects the actual rate. Fullscreen with black #000000 letterboxing. |
| AirPlay audio | AAC-ELD over UDP, 480 samples per packet. Stereo at 44.1 or 48 kHz, mono at 16, 24, 44.1 or 48 kHz. MediaCodec decodes to 16-bit PCM for AudioTrack. |
| Interactive mode | Minimum delay is on by default. Video never waits for the audio clock. Sound can follow the image on TVs with a slow output path. |
| Movie mode | Disable Minimum delay to schedule video against the measured AudioTrack clock. Fine-tune the offset by ±500 ms. |
| DLNA | libVLC plays direct HTTP(S) sources on private IPv4 LAN addresses. Hostnames, credentials, public addresses and local file URLs are rejected. The initial address check does not sandbox redirects or nested playlists. Use trusted sources. Control points should poll for state. GENA subscriptions are unsupported. |
| Remote | AirPlay controls hide during mirroring. For DLNA, OK toggles playback, left/right seek 30 seconds, up/down adjust volume and Back ends playback. |

[OpenDisplay](https://github.com/alexqem/OpenDisplay) can adjust desktop scaling and HiDPI on Mac. This receiver advertises 1080p60. Higher desktop resolutions do not imply native 1440p/4K transport. ScreenMultiCodec/HEVC is unsupported.

## Setup

Install the signed APK with `adb -s <device> install -r <apk>`. Open the app and grant local network access on Android 17. Connect the sender and receiver to the same LAN with multicast enabled. Select the receiver in Screen Mirroring or a DLNA player. A foreground service maintains discovery in the background. Enable notifications to open the player from an alert when automatic launch is unavailable. Drawing over other apps is optional. Settings includes startup after boot and a persistent manual Stop option.

Optional sender approval is off by default. For AirPlay the app remembers the verified sender identity. For DLNA it remembers only the sender IP, which can be reassigned. Approval is separate from AirPlay PIN/SRP. Reconnect after approval. Revoke entries under Trusted devices. If the receiver identity is unreadable, reset it explicitly in Settings and pair again.

## По-русски

В форке `stpork` разработка и проверка идут в `develop`. После приёмки изменения попадают в `main`, откуда выпускаются релизы. [Инструкция для Codex и разработчиков](AGENTS.md) описывает настройку после клонирования, подключение оригинала и порядок проверок.

Приёмник показывает одну сессию AirPlay или DLNA. Подключите телевизор и Mac, iPhone или iPad к одной локальной сети. На Android 17 разрешите доступ к локальной сети. Откройте ресивер и выберите его в «Повторе экрана». Картинка сохраняет пропорции, поля полностью чёрные, меню скрывается автоматически.

Для работы с курсором оставьте включённой минимальную задержку. Видео H.264 до 1080p60 сразу поступает на экран, звук AAC-ELD может отставать. Для фильмов выключите этот режим и при необходимости отрегулируйте синхронизацию. Выбор HiDPI на Mac меняет рабочий стол. Поток остаётся в пределах 1080p.

Полная версия поддерживает DLNA по HTTP(S) с локальных частных IPv4-адресов. Версия AirPlay-only не включает DLNA и libVLC. В настройках можно изменить имя, выбрать запуск при включении телевизора, разрешить уведомления и отозвать доверие к устройствам. После ручной остановки включите приём кнопкой запуска.

## Release builds

Use JDK 21, Android SDK Platform 37.0, Build Tools 37.0.0 and NDK 30.0.16248370. The wrapper runs Gradle 9.9.4 and AGP 9.5.3. Copy `keystore.properties.example` to the ignored `keystore.properties` and configure the release keystore privately. Keep a backup for future updates. Without a local signing configuration Gradle produces an unsigned APK.

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease receiverDependencies
python3 scripts/verify-release.py --dexdump "$ANDROID_HOME/build-tools/37.0.0/dexdump"
python3 scripts/check-dependencies.py app/build/outputs/apk/release/app-release.apk --osv
```

For unsigned builds pass the path ending in `app-release-unsigned.apk` to both scripts. The second script writes a CycloneDX inventory under `app/build/reports`. The optional OSV check sends public Maven coordinates only.

| Build property | Release package | Verification option |
| --- | --- | --- |
| Default | ARMv7 and ARM64, including libVLC | none |
| `-PreceiverAbi=armeabi-v7a` | 32-bit ARM with DLNA | `--abi armeabi-v7a` |
| `-PreceiverAbi=arm64-v8a` | 64-bit ARM with DLNA | `--abi arm64-v8a` |
| `-PairplayOnly=true` | AirPlay only, no native libraries | `--airplay-only` |

Each build writes to the same release output directory. Copy the APK and matching R8 mapping before building a different variant. Use `adb -s <device> shell getprop ro.product.cpu.abilist` to check the Android userspace ABI. The x86_64 build is for emulator tests. Releases use resource shrinking, R8 and an ART baseline profile. Android verbose, debug and info calls are stripped. Warning and error diagnostics remain.

## Diagnostics

```sh
adb -s <device> shell dumpsys activity service com.airplay.android/.AirPlayService
```

The receive-to-decode percentiles cover the receiver queue and codec through the output callback. The relative drift compares elapsed sender timestamps with elapsed decoder time, including clock drift. Compare stable motion intervals after startup. For actual input-to-screen delay, capture the source and panel together with a high-speed camera. AudioTrack timing excludes downstream TV processing.

The H.264 queue is limited to 40 access units and 8 MiB. Backpressure preserves reference pictures. The audio ring starts at 200 ms on typical devices and can grow to 240 ms on starvation. A small rate adjustment compensates for slow clock differences. None of these audio settings delay the video in Minimum delay mode.

## License

GPL-3.0. See [Third-party notices and source history](THIRD_PARTY_NOTICES.md).
