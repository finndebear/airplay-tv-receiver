#!/usr/bin/env bash
# Run the same release checks locally and in CI. Signing remains optional.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --osv ) ]]; then
    echo "Usage: scripts/check.sh [--osv]" >&2
    exit 2
fi
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory (see README.md)}"
tools="$ANDROID_HOME/build-tools/37.0.0"
if [[ ! -x "$tools/dexdump" || ! -f "$ANDROID_HOME/platforms/android-37.0/android.jar" ]]; then
    echo "Install Android SDK Platform 37.0 and Build Tools 37.0.0 under ANDROID_HOME (see README.md)" >&2
    exit 1
fi

python3 -B -m unittest discover -s scripts
./gradlew testDebugUnitTest lintRelease assembleRelease receiverDependencies --no-daemon

# Use the output selected by Gradle, even if a stale APK from another build exists.
dir=app/build/outputs/apk/release
file=$(python3 - "$dir/output-metadata.json" <<'PY'
import json
import sys
from pathlib import Path

output, = json.loads(Path(sys.argv[1]).read_text())['elements']
print(output['outputFile'])
PY
)
case "$file" in
    app-release.apk) "$tools/apksigner" verify "$dir/$file" ;;
    app-release-unsigned.apk) echo "Unsigned build for verification only" ;;
    *) echo "Unexpected release output $file" >&2; exit 1 ;;
esac
"$tools/zipalign" -c -P 16 4 "$dir/$file"
python3 scripts/verify-release.py "$dir/$file" --dexdump "$tools/dexdump"
python3 scripts/check-dependencies.py "$dir/$file" "$@"
echo "Verified $dir/$file"
