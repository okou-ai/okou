#!/usr/bin/env bash
# Run one Android Debug instrumentation shard on the Pixel 2 API 35 managed device.
# CI uses --install-emulator (Bash 5.1+) to install the emulator and AOSP API 35
# image and restore a clean R2 Quick Boot snapshot in parallel with APK assembly.
# Without it, the caller runs a single Gradle invocation against the existing SDK.
set -euo pipefail
umask 077

install_emulator_mode=false
if [[ $# -gt 1 || ( $# -eq 1 && $1 != --install-emulator ) ]]; then
  echo "Usage: $0 [--install-emulator]" >&2
  exit 2
fi
if [[ ${1:-} == --install-emulator ]]; then
  install_emulator_mode=true
fi

: "${SHARD_INDEX:?Set SHARD_INDEX}"
: "${SHARD_COUNT:?Set SHARD_COUNT}"

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
cd "$root"
mkdir -p build/reports/instrumentation
gradle_log="$root/build/reports/instrumentation/gradle.log"

assembly=()
if [[ "$SHARD_INDEX" == 2 ]]; then
  assembly=(:app:assembleDebug)
fi

test_args=(
  :app:pixel2Api35DebugAndroidTest
  -Pandroid.testInstrumentationRunnerArguments.filter=ai.okou.android.DeviceShardFilter
  "-Pandroid.testInstrumentationRunnerArguments.okouShardIndex=$SHARD_INDEX"
  "-Pandroid.testInstrumentationRunnerArguments.okouShardCount=$SHARD_COUNT"
  -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect
  --stacktrace
  --console=plain
)

if [[ "$install_emulator_mode" == false ]]; then
  python3 scripts/run-native-tests.py build/reports/instrumentation/logcat -- \
    ./gradlew "${assembly[@]}" "${test_args[0]}" --no-daemon "${test_args[@]:1}" \
    2>&1 | tee "$gradle_log"
  exit 0
fi

if [[ -n "${OKOU_AVD_ROOT:-}" ]]; then
  # Snapshots record absolute SDK and AVD locations. Each hosted job owns a
  # fresh directory at the same path as the clean snapshot producer.
  work=$OKOU_AVD_ROOT
  mkdir "$work"
else
  unset OKOU_AVD_ROOT
  work=$(mktemp -d)
fi
export ANDROID_AVD_HOME="$work/avd"
# AGP ignores ANDROID_AVD_HOME unless the directory already exists on disk.
mkdir "$ANDROID_AVD_HOME"
device_sdk="$work/sdk"
daemon_started=false

stop_jobs() {
  local pid
  for pid in $(jobs -pr); do
    kill -KILL -- "-$pid" 2>/dev/null || true
  done
  wait 2>/dev/null || true
}

cleanup() {
  if [[ "$daemon_started" == true ]]; then
    ./gradlew --stop >/dev/null 2>&1 || true
  fi
  if ! rm -rf "$work" 2>/dev/null; then
    # UTP can finish tearing down emulator lock files briefly after Gradle exits.
    sleep 2
    rm -rf "$work" || true
  fi
}

trap 'cleanup' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Only the device installer writes to device_sdk while Gradle builds APKs against
# the original ANDROID_HOME, preventing sdkmanager package-metadata races.
install_emulator() {
  local start=$SECONDS attempt status package archive
  renice -n 19 -p "$BASHPID" >/dev/null
  if [[ $(uname -s) == Linux ]]; then
    ionice -c 3 -p "$BASHPID"
  fi
  for attempt in 1 2; do
    mkdir -p "$device_sdk/cmdline-tools"
    cp -R "$ANDROID_HOME/cmdline-tools/17093898" "$device_sdk/cmdline-tools/"
    cp -R "$ANDROID_HOME"/{licenses,platform-tools} "$device_sdk/"
    if ANDROID_HOME="$device_sdk" ANDROID_SDK_ROOT="$device_sdk" \
      "$device_sdk/cmdline-tools/17093898/bin/sdkmanager" --sdk_root="$device_sdk" \
        emulator 'system-images;android-35;default;x86_64' 2>&1 | tee "$work/sdkmanager.log"; then
      break
    else
      status=$?
    fi
    if (( status != 1 )); then return "$status"; fi
    if grep -Fq 'SDK package Android Emulator: Error on ZipFile unknown archive' "$work/sdkmanager.log"; then
      package='Android Emulator'
      archive='emulator-linux_x64-*.zip'
    elif grep -Fq 'System Image: Error on ZipFile unknown archive' "$work/sdkmanager.log"; then
      package='Android system image'
      archive='x86_64-35_r*.zip'
    else
      return "$status"
    fi
    find "$device_sdk" -type f -name "$archive" -exec wc -c {} +
    if (( attempt == 2 )); then return "$status"; fi
    echo "::warning::Unreadable $package archive, retrying once with a clean device SDK"
    rm -rf "$device_sdk"
  done
  echo "Instrumentation emulator packages installed in $((SECONDS - start))s"
  if [[ -n "${OKOU_AVD_ROOT:-}" ]]; then
    timeout --foreground 270s python3 scripts/release_avd.py --restore-gmd \
      || echo "::warning::Instrumentation AVD restore unavailable"
  fi
}

build_tasks=(:app:packageDebug :app:packageDebugAndroidTest)
if [[ "$SHARD_INDEX" == 2 ]]; then
  build_tasks=(:app:assembleDebug :app:packageDebugAndroidTest)
fi

build_apks() {
  ./gradlew "${build_tasks[@]}" --stacktrace --console=plain 2>&1 | tee "$gradle_log"
}

# Job control gives each command its own process group. On failure or
# cancellation stop the other job, including children of its shell wrapper.
set -m
trap 'stop_jobs; cleanup' EXIT
install_emulator </dev/null &
installer=$!
daemon_started=true
build_apks </dev/null &
builder=$!
wait -n -p first
if [[ $first == "$installer" ]]; then
  wait "$builder"
  echo "Instrumentation assembly completed with emulator packages ready"
else
  start=$SECONDS
  wait "$installer"
  echo "Instrumentation assembly waited $((SECONDS - start))s for emulator packages"
fi
set +m
trap 'cleanup' EXIT

# Move the installed emulator and AOSP API 35 image into ANDROID_HOME before
# Phase 2 so Gradle Managed Devices see the exact runtime SDK paths recorded in
# the Quick Boot snapshot without re-downloading.
rm -rf "$ANDROID_HOME/emulator"
mv "$device_sdk/emulator" "$ANDROID_HOME/emulator"
mkdir -p "$ANDROID_HOME/system-images/android-35/default"
rm -rf "$ANDROID_HOME/system-images/android-35/default/x86_64"
mv "$device_sdk/system-images/android-35/default/x86_64" \
  "$ANDROID_HOME/system-images/android-35/default/x86_64"
rm -rf "$device_sdk"

# Phase 1 already built both APKs and their listing redirects in this checkout.
# Exclude those tasks here so Phase 2 skips redundant UP-TO-DATE checks across
# the upstream compilation and packaging graph before launching the emulator.
python3 scripts/run-native-tests.py build/reports/instrumentation/logcat -- \
  ./gradlew "${test_args[@]}" \
    -x :app:packageDebug \
    -x :app:packageDebugAndroidTest \
    -x :app:createDebugApkListingFileRedirect \
    -x :app:createDebugAndroidTestApkListingFileRedirect \
  2>&1 | tee -a "$gradle_log"

if [[ -n "${OKOU_AVD_ROOT:-}" && -n "${GITHUB_OUTPUT:-}" ]]; then
  python3 scripts/release_avd.py --check-gmd-refresh
fi
