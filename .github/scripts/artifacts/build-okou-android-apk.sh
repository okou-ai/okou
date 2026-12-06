#!/usr/bin/env bash
# Build/align the Android release and retain its R8 map without signing credentials.
# Arguments: expected x.y.z or x.y.z+<sha> and output directory. Requires ANDROID_HOME and JDK.
set -euo pipefail
umask 077

if [ "$#" -ne 2 ] || [ "${#1}" -gt 64 ] || [[ ! "$1" =~ ^([0-9]+\.[0-9]+\.[0-9]+)(\+([0-9a-f]{7,40}))?$ ]]; then
  echo 'Usage: build-okou-android-apk.sh <version> <output-directory>' >&2
  exit 2
fi
version=$1
base_version=${BASH_REMATCH[1]}
build_metadata=${BASH_REMATCH[3]:-}
root=$(git rev-parse --show-toplevel)
version_code=$(bash "$root/android/scripts/version-code.sh")
output=$(realpath -m "$2")
[ "$(cat "$root/android/version.txt")" = "$base_version" ] || {
  echo 'Android release version does not match version.txt' >&2
  exit 1
}
if [ -n "$build_metadata" ] && [[ "$(git -C "$root" rev-parse HEAD)" != "$build_metadata"* ]]; then
  echo 'Android build metadata does not match HEAD commit' >&2
  exit 1
fi
: "${ANDROID_HOME:?Android SDK is required}"
tools="$ANDROID_HOME/build-tools/37.0.0"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$root/android"
gradle_args=(:app:assembleRelease --no-daemon)
if [ -n "$build_metadata" ]; then
  gradle_args+=("-Pokou.versionBuildMetadata=$build_metadata")
fi
./gradlew "${gradle_args[@]}"
unsigned="$root/android/app/build/outputs/apk/release/app-release.apk"
mapping="$root/android/app/build/outputs/mapping/release/mapping.txt"
test -s "$mapping"
badging=$("$tools/aapt" dump badging "$unsigned")
if [[ "$badging" != "package: name='ai.okou.android' versionCode='$version_code' versionName='$version' "* ]]; then
  echo 'Built APK package/version does not match the Android release' >&2
  exit 1
fi
if grep -qx 'application-debuggable' <<< "$badging"; then
  echo 'Publishing requires a non-debuggable APK' >&2
  exit 1
fi
# The intermediate APK name is the same with and without a signing config.
test -x "$tools/apksigner"
if "$tools/apksigner" verify "$unsigned" >/dev/null 2>&1; then
  echo 'Expected an unsigned Android release APK' >&2
  exit 1
fi
"$tools/zipalign" -f -P 16 4 "$unsigned" "$work/aligned.apk"
"$tools/zipalign" -c -P 16 4 "$work/aligned.apk"
mkdir -p "$output"
# Refuse to overwrite a caller's existing output.
(
  set -o noclobber
  cat "$work/aligned.apk" > "$output/okou-android-$version-unsigned.apk"
  gzip -n -c "$mapping" > "$output/okou-android-$version-mapping.txt.gz"
)
echo "Unsigned Android APK: $output/okou-android-$version-unsigned.apk"
echo "R8 mapping: $output/okou-android-$version-mapping.txt.gz"
