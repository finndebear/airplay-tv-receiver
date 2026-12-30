# Airel receiver engineering guide

Start with `git status -sb`, `git branch -vv` and the current diff. A normal code change needs neither a signing key nor access to a TV. Use the Gradle wrapper and the existing Android SDK. Follow the [build requirements](README.md#release-builds).

## Identify the checkout

The local folder may be named `airel`. Its GitHub repository is [stpork/airplay-tv-receiver](https://github.com/stpork/airplay-tv-receiver). Routine work targets `develop`. Preserve the owner's changes and keep `main` for accepted revisions. Feature branches use `feature/`.

Before a requested integration, compare `git remote -v` and `git remote get-url --push --all origin`. The fork's `master` tracks [alexqem/airplay-tv-receiver](https://github.com/alexqem/airplay-tv-receiver) on `upstream/main`. The mirror is `finndebear/airplay-tv-receiver`. Never push to upstream. Do not modify remotes or branch tracking as a side effect of setup.

## Reproduce the failure at the right boundary

| Symptom | First distinction | Smallest useful check |
| --- | --- | --- |
| No receiver after standby | Discovery restart vs. session teardown | `ReceiverManagerTest`, `AirPlayServerStandbyTest` |
| Second sender takes over | Pending approval vs. current controller | `SessionLifecycleTest`, `RtspSetupTest` |
| Blank picture after HOME | Surface replacement vs. decoder restart | `BackgroundAudioTest`, `VideoLatencyTest` |
| Audio repeats or drifts | Packet order, flush generation, output clock | `AudioGapTest`, `AudioFlushTest`, `NtpTimestampTest` |
| Wrong device or package | Selector resolution vs. install command | `python3 -B -m unittest discover -s scripts` |

For documentation-only changes, check names against `app/build.gradle`, `./run.sh help` and the CI workflow. Do not increment the version to make the prose match.

## Find the relevant code

The application lives in [app/src/main](app/src/main). Java classes below are in `java/com/airplay/android/` unless noted. [Unit tests](app/src/test/java) follow the same packages.

| Change | Start here |
| --- | --- |
| Fullscreen, remote control, settings | `MainActivity`, `TvWindow`, `VideoGeometry`, `ReceiverSettings`, `res/` |
| Start, stop, network changes, approval | `BootReceiver`, `AirPlayService`, `ReceiverManager`, `Approval` |
| Discovery, RTSP and screen ownership | `server/AirPlayServer`, `server/RtspControlServer`, `java/com/github/serezhka/jap2lib/AirPlayBonjour` |
| H.264 and surface lifecycle | `server/MirroringReceiver`, `VideoHolder`, `VideoDecoderSession`, `AndroidVideoCodec` |
| AAC-ELD, output buffer and timing | `server/AudioReceiver`, `server/AudioControlServer`, `AudioOutput`, `AudioPlayer`, `AudioReserve`, `AvSync` |
| Packaging and dependencies | [app/build.gradle](app/build.gradle), [R8 rules](app/proguard-rules.pro), [third-party notices](THIRD_PARTY_NOTICES.md) |
| Device selection, local builds, APK checks | [run.sh](run.sh), [mobile_runner.py](scripts/mobile_runner.py), [build.sh](scripts/build.sh), [check.sh](scripts/check.sh) |
| Startup measurements | `-PmeasureStartup` in [settings.gradle](settings.gradle) and [app/build.gradle](app/build.gradle), [FrameBenchmarkActivity](app/src/benchmark/), [StartupBenchmark](macrobenchmark/src/main/), [ART profile](app/src/main/baseline-prof.txt) |

Keep the receiver AirPlay-only. One control connection owns the screen and sound. Preserve Bonjour discovery, black letterboxing, D-pad controls, hardware H.264 on SurfaceView and AAC-ELD through AudioTrack. The advertised maximum is 1080p60. In Minimum delay mode video must never wait for audio. Production strips application logging. The diagnostic `./run.sh release` explicitly enables INFO with `-PairelInfo=true`. Direct Gradle release and wrapper production use [production.pro](app/production.pro). Keep the optional [startup benchmark](README.md#startup-benchmark) out of production.

### Ownership and recovery

- `ReceiverSettings` owns the shared preferences used by the activity, service and boot receiver. Preserve manual stop across boot and foreground retries. Keep outstanding approval across activity replacement and accept only the current, unexpired offer. Preserve the identity file format and explicit reset on read failure. Check `ReceiverSettingsTest` and `PairingCompatibilityTest`.
- `ReceiverManager` serializes server updates and close across service instances. Coalesce network, wake and start events. A running task can survive cancellation, so it must never clear a newer refresh or start a parallel retry chain. Keep discovery restart separate from media teardown after standby. Check `ReceiverManagerTest` and `AirPlayServerStandbyTest`.
- `RtspControlServer` serializes ownership on the session executor. Return busy before prompting another sender. Bind before replying, release an idle claim after failed SETUP, and end only the named streams on partial TEARDOWN. Late reader callbacks must match both owner and receiver. Keep plist handling in `jap2lib` and check `RtspSetupTest`, `SessionLifecycleTest` and `TransportRecoveryTest`.
- The activity owns the surface. The video stream owns the codec. Preserve reference pictures and the 40-frame / 8 MiB queue bound, release outside the queue lock and ignore callbacks from replaced codecs. Use `VideoLatencyTest` and `BackgroundAudioTest` for recovery and HOME.
- Validate RTP before recording duplicates. Keep reorder, concealment and queued PCM within one flush generation and in sample order. Drained workers block until input or stop. Preserve deadlines for reordering, codec output and short sounds. Preserve gain on FLUSH and reset it on session end. Check `AudioPacketTest`, `AudioGapTest`, `AudioFlushTest`, `AudioPlayerTest` and both timestamp conversions in `NtpTimestampTest`.

## Check the change

Use the [build prerequisites](README.md#release-builds). Run focused tests during edits, then the same checks as CI. The OSV lookup is optional locally.

```sh
./gradlew testDebugUnitTest
./scripts/check.sh
git diff --check
```

For example, target the single-session tests with `./gradlew testDebugUnitTest --tests '*SessionLifecycleTest'`. The [CI workflow](.github/workflows/android.yml) also runs a separate smoke test on a disposable Android 17 emulator.

For receiver changes, check busy responses, disconnect, reconnect, HOME and resume. For timing changes use the authorized TV selected by `adb -s`, moving Mac content and continuous sound. Compare early and late [diagnostics](README.md#diagnostics). Report drops, underruns, concealment and queue growth. Separate decoder timing from physical cursor delay. State which checks actually ran.

Run `python3 -B -m unittest discover -s scripts` from the root for launcher changes. The Android-only wrapper builds a portable APK. Preserve the selected device across the build and never uninstall on failed upgrade. Keep `receiverDependencies` and the checked APK together when validating the license inventory.

When ownership, variants or checks change, reconcile these rules with the source and tests. If present locally, `docs/review/STATE.md` and `docs/review/HISTORY.md` record measurements and outstanding device checks. A clean checkout must work without them.

## Integrate and deliver

- Work on `develop` unless directed otherwise. Commit only when requested. Stage specific files and inspect `git diff --cached` and `git diff --cached --check`. Keep credentials, signing files, local Codex state, device addresses, APKs, R8 mappings, reports and captures outside Git.
- When asked to integrate the original project, fetch `upstream`, review `git log --left-right --oneline develop...upstream/main`, then merge `upstream/main` into `develop`. Preserve the AirPlay-only scope, recheck both audio and video and review the resulting diff.
- For an authorized push, send `develop` to `origin` first. Check configured push URLs before updating `backup` and verify both heads. For a PR within the fork, specify `--repo stpork/airplay-tv-receiver` explicitly. Present the tested commit hash for acceptance.
- Keep `main` unchanged until the owner accepts a specific revision. CI success alone does not grant acceptance. If `origin/main` has diverged, integrate it in `develop`, retest and confirm the revised commit before promotion. Promote only the accepted revision to `origin/main`.
- Test builds are allowed on `develop`. Only tag, sign for distribution or publish on request from the accepted commit on `main`. Verify `origin/main`, version code, version name, signing and [license inventory](THIRD_PARTY_NOTICES.md) first.
