#!/usr/bin/env bash
set -euo pipefail
action=$1 target=$2
tools="$ANDROID_HOME/build-tools/37.0.0"
keys=${AIREL_SIGNING_DIR:-"$HOME/.config/airel/android"}
if [[ $target != debug && ! -s "$keys/airel.p12" && ! -s keystore.properties ]]; then
  echo 'Signed builds require Airel signing credentials. See README.md.' >&2
  exit 1
fi
version=$(awk -F '"' '/^ *versionName =/ {print $2; exit}' app/build.gradle)
[[ -n $version ]]
name="airel-$version-$target"
if [[ $target == debug ]]; then
  ./gradlew :app:assembleDebug
  file=app/build/outputs/apk/debug/app-debug.apk
else
  tasks=(:app:assembleRelease)
  if [[ $action == bundle ]]; then tasks=(:app:bundleRelease); fi
  if [[ $target == release ]]; then tasks+=(-PairelInfo=true); fi
  if [[ $action == lint* ]]; then tasks+=(:app:lintRelease); fi
  ./gradlew "${tasks[@]}"
  cp app/build/outputs/mapping/release/mapping.txt "$MOBILE_SYMBOLS/"
  if [[ $action == bundle ]]; then
    file=app/build/outputs/bundle/release/app-release.aab
    keytool -printcert -jarfile "$file" >/dev/null
    cp "$file" "$MOBILE_OUT/$name.aab"
    exit 0
  fi
  file=app/build/outputs/apk/release/app-release.apk
  if [[ $target == production ]]; then
    python3 scripts/verify-release.py "$file" --dexdump "$tools/dexdump"
  else
    python3 scripts/verify-release.py "$file"
  fi
fi
"$tools/apksigner" verify "$file"
"$tools/zipalign" -c -P 16 4 "$file"
cp "$file" "$MOBILE_OUT/$name.apk"
