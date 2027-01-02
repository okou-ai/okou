#!/usr/bin/env bash
set -euo pipefail
dir=android/capture/issue-62247
export ANDROID_HOME=${ANDROID_HOME:-$HOME/.local/share/android-sdk}
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
python3 "$dir/prepare.py"
export SENTRY_DSN_ANDROID=https://fixture@errors.invalid/1
clerk_host=$(printf '%s' 'clerk.invalid$' | base64 -w0 | tr -d '=')
bash android/scripts/gradle.sh :app:assembleRelease --no-daemon --console=plain -PokouProfileable=true \
  -Pokou.apiOrigin=https://api.invalid -Pokou.webOrigin=https://app.invalid \
  -Pokou.clerkPublishableKey="pk_test_$clerk_host"
export ANDROID_AVD_HOME="$RUNNER_TEMP/entry-avd"
mkdir "$ANDROID_AVD_HOME"
echo no | "$ANDROID_HOME/cmdline-tools/17093898/bin/avdmanager" create avd -n entry -k 'system-images;android-35;default;x86_64' -d pixel_2
"$ANDROID_HOME/emulator/emulator" -avd entry -port 5554 -no-window -no-audio -no-snapshot -gpu swiftshader_indirect >"$OKOU_CAPTURE_OUTPUT_DIR/emulator.log" 2>&1 &
pid=$!
trap 'kill "$pid" || true' EXIT
export ANDROID_SERIAL=emulator-5554
timeout 180 bash -c 'adb wait-for-device; until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" == 1 ]]; do sleep 1; done'
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell svc wifi disable
adb shell svc data disable
adb install android/app/build/outputs/apk/release/app-release.apk
python3 -u "$dir/measure.py"
