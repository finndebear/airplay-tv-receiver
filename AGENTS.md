# Working on the Android TV receiver

## Start here after cloning

This checkout belongs to the **stpork** fork. Work on `develop`. The release branch is `main`.

| Remote | Repository | Use |
| --- | --- | --- |
| `origin` | https://github.com/stpork/airplay-tv-receiver | Pull and push the fork's branches |
| `upstream` | https://github.com/alexqem/airplay-tv-receiver | Fetch the original project for integration |

1. Run `git status -sb`, `git remote -v` and `git branch -vv`. Preserve existing work. If a remote points to a different owner, resolve the mismatch before pushing. The repository may use SSH or HTTPS.
2. A fresh clone only has `origin`. After checking its owner, run the following from the repository root. Add `upstream` only if missing.

   ```sh
   git remote get-url upstream >/dev/null 2>&1 || git remote add upstream https://github.com/alexqem/airplay-tv-receiver.git
   git config --local remote.pushDefault origin
   git config --local push.default simple
   git fetch origin --prune
   git switch develop
   git branch --set-upstream-to=origin/develop develop
   git merge --ff-only origin/develop
   ```

3. If fast-forward fails, inspect the divergence. Preserve local commits and avoid force pushes. Confirm `git status -sb` shows `develop...origin/develop`.

## Development and acceptance

- Implement, test and commit on `develop`. When asked to push, use `git push origin develop`. For a PR within the fork, specify `--repo stpork/airplay-tv-receiver` explicitly. GitHub may otherwise target the parent repository.
- To integrate the original project, fetch `upstream`, review `git log --left-right --oneline develop...upstream/main`, then merge `upstream/main` into `develop`. Resolve conflicts preserving both sets of fixes. Recheck the single-session rule and both media paths.
- Present the tested commit for acceptance. Passing CI alone does not grant acceptance. Keep `main` unchanged until the owner explicitly accepts the changes. If new commits land, verify which revision was accepted.
- After acceptance, promote the accepted revision from `develop` to **`origin/main`**. Check the target belongs to stpork. If `main` has moved independently, integrate it in `develop` and retest before promotion. Keep both branches' history connected.
- Build test APKs on `develop` as needed. Only tag, sign for distribution and publish a release from the accepted commit on `main` when requested. Verify the version code and name in `app/build.gradle` and the commit on `origin/main`. Do not push to `upstream`.

## Build and verification

Use the Gradle wrapper, JDK 21 and the SDK/NDK versions in [README.md](README.md#release-builds). Set `ANDROID_HOME` or use an ignored `local.properties`. An unsigned build works without release credentials.

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease receiverDependencies
git diff --check
```

Follow the [APK checks](README.md#release-builds) before switching variants. For packaging, dependency or shared code changes, also run `./gradlew testDebugUnitTest assembleRelease -PairplayOnly=true` and verify the lean APK. The next build overwrites the preceding variant's output. CI checks the minified APK on an emulator. For documentation changes, check links and commands in a fresh clone.

## Receiver constraints

- One screen can have one owner. A paused DLNA session retains the screen. Test busy responses, disconnect, reconnect, HOME and resume.
- Preserve black fullscreen letterboxing, D-pad navigation, Bonjour/SSDP discovery, hardware H.264 and AAC-ELD. The advertised maximum is 1080p60. In minimum-delay mode, video must never wait for audio.
- For timing changes, use an authorized TV selected by `adb -s` and a moving Mac display with continuous sound. Compare early and late intervals in [diagnostics](README.md#diagnostics). Report drops, underruns, audio concealment and queue growth. Decoder timings alone cannot establish physical cursor latency.
- Keep keys, signing settings, APKs, R8 mappings, reports, traces, device addresses and recordings out of Git. Stage specific files and inspect `git diff --cached`. Keep release logging at warning/error level.
