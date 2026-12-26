# AirPlay Receiver for Android TV

Read this file first. The checkout contains the build, tests and instructions. No previous chat, private Codex setup, signing keys or TV is required for a normal code change.

## First session

1. Inspect the checkout before editing. Preserve uncommitted changes and local commits. Use the existing working branch if the user explicitly requested one.

   ```sh
   git status -sb
   git remote -v
   git branch -vv
   ```

2. Check both fetch and push URLs. HTTPS and SSH are fine. Resolve unexpected owners before changing remotes or pushing.

   | Remote | GitHub repository | Role |
   | --- | --- | --- |
   | `origin` | [stpork/airplay-tv-receiver](https://github.com/stpork/airplay-tv-receiver) | Fork. Default branch and development on `develop`. Releases on `main`. |
   | `upstream` | [alexqem/airplay-tv-receiver](https://github.com/alexqem/airplay-tv-receiver) | Original project. Read from `main`. Never push here. |

3. On a fresh clone of the fork, run these commands from the repository root. They set defaults for this checkout only. Add the original remote only if missing.

   ```sh
   git remote get-url upstream >/dev/null 2>&1 || git remote add upstream https://github.com/alexqem/airplay-tv-receiver.git
   git config --local remote.pushDefault origin
   git config --local push.default simple
   git fetch origin --prune
   git switch develop
   git branch --set-upstream-to=origin/develop develop
   git merge --ff-only origin/develop
   git status -sb
   ```

   Expect `develop...origin/develop`. On an existing checkout, inspect divergence with `git log --left-right --oneline origin/develop...HEAD` before reconciling changes. Avoid hard resets and force pushes.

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

Keep the receiver AirPlay-only. One control connection owns the screen and sound. Preserve Bonjour discovery, black letterboxing, D-pad controls, hardware H.264 on SurfaceView and AAC-ELD through AudioTrack. The advertised maximum is 1080p60. In Minimum delay mode video must never wait for audio. Keep release logging at warning/error level. Keep the optional [startup benchmark](README.md#startup-benchmark) out of production.

## Check the change

Use the [build prerequisites](README.md#release-builds). Run focused tests during edits, then the same checks as CI. The OSV lookup is optional locally.

```sh
./gradlew testDebugUnitTest
./scripts/check.sh
git diff --check
```

For example, target the single-session tests with `./gradlew testDebugUnitTest --tests '*SessionLifecycleTest'`. The [CI workflow](.github/workflows/android.yml) also runs a separate smoke test on a disposable Android 17 emulator.

For receiver changes, check busy responses, disconnect, reconnect, HOME and resume. For timing changes use the authorized TV selected by `adb -s`, moving Mac content and continuous sound. Compare early and late [diagnostics](README.md#diagnostics). Report drops, underruns, concealment and queue growth. Separate decoder timing from physical cursor delay. State which checks actually ran.

## Integrate and deliver

- Implement, test and commit on `develop`. Stage specific files and inspect `git diff --cached` and `git diff --cached --check`. Keep credentials, signing files, local Codex state, device addresses, APKs, R8 mappings, reports and captures outside Git.
- When asked to integrate the original project, fetch `upstream`, review `git log --left-right --oneline develop...upstream/main`, then merge `upstream/main` into `develop`. Preserve the AirPlay-only scope, recheck both audio and video and review the resulting diff.
- When asked to push, use `git push origin develop`. For a PR within the fork, specify `--repo stpork/airplay-tv-receiver` explicitly. Present the tested commit hash for acceptance.
- Keep `main` unchanged until the owner accepts a specific revision. CI success alone does not grant acceptance. If `origin/main` has diverged, integrate it in `develop`, retest and confirm the revised commit before promotion. Promote only the accepted revision to `origin/main`.
- Test builds are allowed on `develop`. Only tag, sign for distribution or publish on request from the accepted commit on `main`. Verify `origin/main`, version code, version name, signing and [license inventory](THIRD_PARTY_NOTICES.md) first.
