#!/usr/bin/env bash
set -euo pipefail
repo_root=$(git rev-parse --show-toplevel)
cd "$repo_root"
case "${EVENT_NAME:?EVENT_NAME is required}" in
  workflow_dispatch) printf 'needed=true\nshallow-discovery=true\nplay-needed=true\n'; exit 0 ;;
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
play_needed=false
while IFS= read -r -d '' path; do
  case "$path" in
    rust-toolchain.toml | crates/Cargo.toml | crates/Cargo.lock | crates/okou-node-android/* | \
      crates/okou-node/src/* | crates/okou-node/build.rs | crates/okou-node/Cargo.toml | \
      crates/ably-subscriber/src/* | crates/ably-subscriber/build.rs | crates/ably-subscriber/Cargo.toml)
      needed=true
      ;;
    android/* | mobile/design/* | .node-version | docs/android/* | docs/docs.md | \
      .github/workflows/android.yml | .github/workflows/android-node.yml | .github/workflows/android-release-apk.yml | \
      .github/scripts/artifacts/*okou-android-apk.sh | .github/scripts/artifacts/*okou-android-aab.sh | \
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
      play_needed=true
      ;;
    .github/workflows/android-release-apk.yml | .github/scripts/artifacts/*okou-android-aab.sh | \
      android/app/src/play/* | android/app/src/apk/* | android/app/src/main/AndroidManifest.xml | \
      android/app/src/main/*/MainActivity.kt | android/app/src/main/*/OkouApplication.kt | \
      android/app/src/main/*/AppUpdateControls.kt | android/app/src/testPlay/* | \
      android/app/src/main/*/chat/FinancialActions.kt | android/app/src/main/*/chat/ConversationActionCards.kt | \
      android/app/src/main/*/chat/ConversationUrlScanner.kt | android/app/src/main/*/chat/HistoryMarkdown.kt | \
      android/app/src/main/*/chat/WorkspaceConversation*.kt | android/app/src/main/*/chat/HistoryProjection.kt | \
      android/app/src/main/*/chat/AssistantRunFailureCopy.kt | android/app/src/main/*/auth/WorkspaceSession.kt | \
      android/app/src/main/*/WorkspaceListPaneHost.kt | android/app/src/main/*/WorkspaceHub.kt | \
      android/core/markdown/src/main/*/MarkdownDocument.kt | android/core/markdown/src/main/*/ConversationLinks.kt | \
      android/core/markdown/src/main/*/ConversationMarkdownLinks.kt | android/core/network/src/main/*/TrustedPlatformUrls.kt | \
      android/feature/remote-devices/*/ComputersCatalogBody.kt | android/feature/banking/* | \
      android/feature/updates/* | android/feature/play-updates/* | \
      android/core/ui/src/main/kotlin/ai/okou/android/RequiredUpdateLayout.kt | \
      android/scripts/check-auth-manifest.py)
      play_needed=true
      ;;
  esac
done < "$changed_files"
printf 'needed=%s\nshallow-discovery=%s\nplay-needed=%s\n' "$needed" "$shallow_discovery" "$play_needed"
