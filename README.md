# AirPlay & DLNA Receiver for Android TV / Google TV

> **100% Free, Open-Source & Ad-Free AirPlay + DLNA/UPnP Cast Receiver for Android TV**
> *Forked and customized for clean, true borderless full-screen mirroring with pitch-black margins.*

---

## English

### Overview
A clean, lightweight, open-source Apple AirPlay screen mirroring receiver built specifically for Android TV, Google TV, and TV boxes. Unlike commercial alternatives (e.g. AirScreen, CastReceiver) that suffer from subscription paywalls, timeouts, and regional ad-blocking interruptions, this receiver runs **100% locally on your LAN without internet access, tracking, or ads**.

### Key Features
- **AirPlay Mirroring**: Full-screen mirroring from Mac, iPhone, and iPad. Zero decorative borders, moulding frames, or background wallpaper leakage. Letterboxing margins are rendered in pitch-black (`#000000`), perfectly matching OLED/LED TV bezels.
- **DLNA / UPnP Media Cast (new in 1.2)**: Built-in MediaRenderer — cast any video/music/photo from Android players (KMPlayer, VLC, BubbleUPnP, nPlayer, etc.) straight to the TV. Powered by libVLC, so **AVI/XviD/DivX, MKV and other formats the stock cast receiver chokes on play fine**.
- **Hardware-Accelerated AirPlay Decoding**: Video stream (H.264) decoded natively via Android `MediaCodec` direct to `SurfaceView`.
- **Synchronized Audio**: Hardware-accelerated AAC-ELD audio decryption and low-latency playback via `AudioTrack`.
- **Zero Configuration**: AirPlay via mDNS (`_airplay._tcp:7000` / `_raop._tcp:5000`), DLNA via SSDP/UPnP. Instantly discoverable in macOS Control Center, iOS Screen Mirroring and any DLNA control point on the network.
- **TV Remote Friendly**: Supports standard Android TV remote D-Pad controls: OK pauses, ←/→ seek ±30s, ↑/↓ volume, long-OK/menu opens app info. Controls auto-hide during playback.
- **Companion to [OpenDisplay](https://github.com/alexqem/OpenDisplay)**: Pairs with OpenDisplay on Apple Silicon Mac for desktop resolution and HiDPI controls. Native 1440p/4K transport is not supported by the current H.264 negotiation; see validation notes below.

### Installation
Download the pre-built `airplay-tv-receiver.apk` from [Releases](https://github.com/alexqem/airplay-tv-receiver/releases) and install via ADB:
```bash
adb install -r airplay-tv-receiver.apk
```
Or transfer to your TV via flash drive / file manager and open it.

---

## Русский

### Описание
Быстрый, полностью бесплатный и открытый AirPlay-ресивер для Android TV и Google TV. В отличие от коммерческих приложений (AirScreen, CastReceiver и др.), которые прерывают просмотр рекламой, блокируются из-за сетевых ограничений или требуют платную подписку (VIP), этот ресивер работает **исключительно внутри домашней локальной сети без интернета, рекламы и ограничений по времени**.

### Основные возможности
- **AirPlay-зеркалирование**: Полноэкранный повтор экрана с Mac, iPhone и iPad. Убраны все декоративные рамки, градиенты и фоновые обои. Поля при несовпадении пропорций (letterbox) — идеально черные (`#000000`), без засветов при просмотре фильмов.
- **DLNA / UPnP приёмник (новое в 1.2)**: Встроенный MediaRenderer — кастуйте любое видео/музыку/фото с Android-планшетов и телефонов (KMPlayer, VLC, BubbleUPnP, nPlayer и др.) прямо на ТВ. Движок libVLC «переваривает» **AVI/XviD/DivX, MKV и другие форматы, которые встроенный Chromecast-приёмник не берёт** (в нём будет только звук).
- **Аппаратное ускорение AirPlay (H.264)**: Поток видео декодируется нативным чипом телевизора через `MediaCodec` на `SurfaceView` с минимальным нагревом и нагрузкой на CPU.
- **Синхронный звук**: Декодирование аудиопотока AAC-ELD без рассинхрона через `AudioTrack`.
- **Мгновенное обнаружение**: AirPlay анонсируется по Bonjour mDNS (`_airplay._tcp:7000`, `_raop._tcp:5000`), DLNA — по SSDP/UPnP. Появляется в меню «Повтор экрана» на Mac/iOS и в списке устройств любого DLNA-плеера.
- **Управление пультом**: Полноценная поддержка пульта Android TV (D-Pad): ОК — пауза, ←/→ — перемотка ±30с, ↑/↓ — громкость, долгое ОК/меню — «О приложении». Интерфейс автоматически скрывается при начале трансляции.
- **Совместимость с [OpenDisplay](https://github.com/alexqem/OpenDisplay)**: Позволяет управлять разрешением рабочего стола и HiDPI с Mac. Нативный поток 1440p/4K текущей версией не подтверждён: см. результаты проверки ниже.

### Установка
Скачайте готовый `airplay-tv-receiver.apk` со страницы [Releases](https://github.com/alexqem/airplay-tv-receiver/releases) и установите через ADB:
```bash
adb install -r airplay-tv-receiver.apk
```
Либо установите APK с флешки через любой файловый менеджер на ТВ.

---

### Keywords / Ключевые слова
`airplay`, `dlna`, `upnp`, `chromecast-alternative`, `android-tv`, `google-tv`, `screen-mirroring`, `airplay-receiver`, `dlna-renderer`, `avi-xvid`, `libvlc`, `media-codec`, `h264`, `opendisplay`, `ad-free`, `open-source`, `аирплей`, `длна`, `трансляция-экрана`, `повтор-экрана`, `андроид-тв`, `каст-avi`.

### License
GPL-3.0 License. Based on [GodMingFeng/airplay-android](https://github.com/GodMingFeng/airplay-android) & [serezhka/java-airplay-lib](https://github.com/serezhka/java-airplay-lib).


### Building a release

Use JDK 17 and Android SDK 33, then run:

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease
python3 scripts/verify-release.py
```

Release builds use R8, resource shrinking and a warning-level SLF4J backend. Android verbose,
debug and info calls are removed by R8; warnings and errors remain available. Netty
uses warning-level logging. Required classpath crypto tables and third-party license
notices are preserved. No wallpaper or duplicate asset tables are packaged.

DLNA playback includes libVLC's required native codecs for ARMv7 and ARM64, so the
combined APK is larger than the AirPlay-only build. Release builds silence libVLC's
native diagnostic output and disable automatic network metadata fetching.

The foreground service advertises both protocols while the UI is in the background,
starts after boot, and refreshes discovery after standby or a network change. Grant
the optional overlay permission to open playback automatically; otherwise use the
playback notification. Only one AirPlay or DLNA session owns playback at a time;
another sender receives a busy response until the active session is released.

Copy `keystore.properties.example` to `keystore.properties` and configure your release
keystore. Without signing configuration Gradle produces an unsigned release APK;
it never falls back to a debug certificate. Keep the keystore and its credentials
private and backed up: future updates require the same signing identity.

Select Settings in the TV controls to change the receiver name, adjust video
synchronization by -500 to +500 ms, or enable approval of unfamiliar senders.
Approval uses the verified sender identity and is disabled by default. It is not an
AirPlay PIN/SRP implementation. Reconnect after approving a sender.

Video remains H.264 decoded to a SurfaceView. The picture retains its aspect ratio
with a black background. AAC-ELD is decoded through MediaCodec and played through
AudioTrack using the negotiated rate and channel count. Unimplemented codecs are
rejected instead of treating compressed data as PCM. Validation on 2026-11-15 with
OpenDisplay commit `4c97f9738bc2f5824658209875207f8e0ae468d0` and Fire TV AFTKA
found that Ultra Sharp changes the Mac desktop to 1440p/4K, while the receiver
still decodes 1920×1080 H.264. Desktop resolution must not be mistaken for encoded
video resolution. The receiver advertises 1080p and does not implement the
ScreenMultiCodec/HEVC path needed for higher resolution AirPlay streams on current
Apple clients. Native 1440p/4K transport is therefore not claimed for this build.

Minimum delay mode is enabled by default for cursor and desktop interaction. It renders
video without waiting for the TV audio output path and limits the pending video queue
to forty access units with an 8 MiB byte budget. TCP backpressure preserves H.264
reference pictures during bursts rather than freezing until a future keyframe. For movies, disable Minimum delay in Settings to synchronize
video presentation to the measured AudioTrack clock. Changing this mode does not
restart the server or discard queued reference pictures.

On Amazon Fire TV with an OMX MediaTek decoder, the release enables the vendor
low-latency decoder path and retries a standard configuration if it is rejected.
Other devices retain the standard configuration. The advertised 1080p60 mode is a
maximum: macOS can adapt the actual transmission rate. The AirPlay display
`refreshRate` field is a frame period in seconds (`1/60`), not a frequency in Hz.

Read in-memory decoder/queue timing without enabling verbose logs:

```sh
adb -s <device> shell dumpsys activity service com.airplay.android/.AirPlayService
```

Measurements and the review against the original commit are under
`validation/latency-1080p-2026-11-15/`. Screen-capture timing measures the composed
image; it does not measure the TV panel's picture processing or touchpad input.
