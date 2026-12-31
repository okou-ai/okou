#!/usr/bin/env bash
set -euo pipefail
repo_root=$(git rev-parse --show-toplevel)
cd "$repo_root"
case "${EVENT_NAME:?EVENT_NAME is required}" in
  workflow_dispatch) printf 'needed=true\nshallow-discovery=true\n'; exit 0 ;;
  pull_request) base=$(bash .github/scripts/checks/changed-base-ref.sh) ;;
  merge_group) base=${MERGE_GROUP_BASE_SHA:?MERGE_GROUP_BASE_SHA is required} ;;
  push) base=${PUSH_BEFORE_SHA:?PUSH_BEFORE_SHA is required} ;;
  *) echo "Unsupported Android CI event: $EVENT_NAME" >&2; exit 2 ;;
esac
base=$(git rev-parse --verify "${base}^{commit}")
git merge-base --is-ancestor "$base" HEAD || {
  echo 'Android CI base is not an ancestor of HEAD' >&2
  exit 2
}
changed_files=$(mktemp)
trap 'rm -f "$changed_files"' EXIT
git diff --no-renames --name-only -z "$base" HEAD > "$changed_files"
needed=false
shallow_discovery=false
while IFS= read -r -d '' path; do
  # Keep watched paths aligned with android/scripts/ci-reuse.py (LS_TREE_PATHS).
  case "$path" in
    android/*.[mM][dD] | ios/Okou/Resources/Fonts/*.[mM][dD])
      continue
      ;;
    rust-toolchain.toml | crates/Cargo.toml | crates/Cargo.lock | crates/okou-node-android/* | \
      crates/okou-node/src/* | crates/okou-node/build.rs | crates/okou-node/Cargo.toml | \
      crates/ably-subscriber/src/* | crates/ably-subscriber/build.rs | crates/ably-subscriber/Cargo.toml)
      needed=true
      ;;
    android/* | .github/actions/validate-android-wrapper/* | \
      .github/workflows/android.yml | .github/workflows/android-node.yml | .github/workflows/android-release-apk.yml | \
      .github/scripts/artifacts/*okou-android-apk.sh | .github/scripts/artifacts/*okou-android-aab.sh | \
      .github/scripts/download-verified.sh | .github/scripts/r2_cache_core.py | \
      .github/scripts/runner/runner-binary-build/stabilize-ci-versions.py | \
      .github/scripts/checks/changed-base-ref.sh | .github/scripts/checks/android_launcher.py | \
      ios/Okou/Resources/Fonts/* | turbo/packages/api-contracts/src/validators/fixtures/*)
      needed=true
      ;;
  esac
  case "$path" in
    android/*.gradle | android/*.gradle.kts | android/gradle.properties | android/*/gradle.properties | \
      android/gradle/* | android/gradlew | android/gradlew.bat | android/version.txt | \
      android/ndk-version.txt | android/scripts/version-code.sh | android/scripts/ci-changed.sh | \
      .github/scripts/checks/changed-base-ref.sh | .github/workflows/android.yml)
      shallow_discovery=true
      ;;
  esac
done < "$changed_files"
printf 'needed=%s\nshallow-discovery=%s\n' "$needed" "$shallow_discovery"
