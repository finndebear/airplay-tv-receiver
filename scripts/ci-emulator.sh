#!/usr/bin/env bash
# Run only on an ephemeral Linux runner with KVM and an Android SDK.
set -euo pipefail
image='system-images;android-37.0;aosp_atd;x86_64'
sdkmanager emulator 'platforms;android-37.0' 'build-tools;37.0.0' 'ndk;30.0.16248370' "$image"
export ANDROID_AVD_HOME="$RUNNER_TEMP/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | avdmanager create avd -n ciReceiver -k "$image"
"$ANDROID_HOME/emulator/emulator" -avd ciReceiver -no-window -no-snapshot -no-boot-anim \
    -no-audio -gpu software -port 5570 > "$RUNNER_TEMP/emulator.log" 2>&1 &
serial=emulator-5570
trap 'adb -s "$serial" emu kill || true' EXIT
./gradlew assembleRelease -PreceiverAbi=x86_64 --no-daemon
# Ephemeral CI key, never used for distributed APKs.
key="$RUNNER_TEMP/smoke.p12"
keytool -genkeypair -alias smoke -keystore "$key" -storepass ephemeral -keyalg RSA \
    -keysize 2048 -validity 1 -dname CN=Smoke
"$ANDROID_HOME/build-tools/37.0.0/apksigner" sign --ks "$key" --ks-pass pass:ephemeral \
    --out "$RUNNER_TEMP/smoke.apk" app/build/outputs/apk/release/app-release-unsigned.apk
timeout 180 adb -s "$serial" wait-for-device
for attempt in {1..120}; do
    if [[ "$(adb -s "$serial" shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]; then
        python3 scripts/smoke-release.py "$serial" "$RUNNER_TEMP/smoke.apk"
        exit 0
    fi
    sleep 1
done
tail -80 "$RUNNER_TEMP/emulator.log"
exit 1
