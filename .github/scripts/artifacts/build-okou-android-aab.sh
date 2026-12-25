#!/usr/bin/env bash
# Run from the repository root with the Android SDK, JDK and unzip. Leave the
# verified unsigned Play AAB and R8 map in the Gradle output tree.
set -euo pipefail
cd android
./gradlew :app:bundlePlay "$@" --no-daemon
test -s app/build/outputs/mapping/play/mapping.txt
bundle=app/build/outputs/bundle/play/app-play.aab
abis=(arm64-v8a armeabi-v7a x86_64)
files=(base/manifest/AndroidManifest.xml base/dex/classes.dex)
for abi in "${abis[@]}"; do
  files+=("base/lib/$abi/libokou_node_android.so")
done
unzip -tq "$bundle" "${files[@]}"
# Dependencies can add native libraries for other ABIs.
unzip -Z1 "$bundle" 'base/lib/*/*.so' | cut -d/ -f3 | sort -u |
  diff -u <(printf '%s\n' "${abis[@]}") -
python3 scripts/check-release-dex.py "$bundle" app/build/outputs/mapping/play/mapping.txt
