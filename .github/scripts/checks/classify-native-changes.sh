#!/usr/bin/env bash
set -euo pipefail

# Callers supply the two Git revisions. Desktop has only the two endpoint
# trees in its shallow checkout, while event-based callers verify ancestry.
base=$(git rev-parse --verify --end-of-options "${1:?missing base revision}^{commit}")
head=$(git rev-parse --verify --end-of-options "${2:?missing head revision}^{commit}")
changed_files=$(mktemp)
trap 'rm -f "$changed_files"' EXIT
# A move across the boundary must include both its old and new paths.
git diff --no-renames --name-only -z "$base" "$head" -- > "$changed_files"
scope=
codeql_needed=false
workflow_script_tests_needed=false
desktop_needed=false
while IFS= read -r -d '' path; do
  # Only a single known native surface can omit the Turbo TypeScript suite.
  # Turbo verifies generated bindings, fixtures and Android preview URLs.
  case "$path" in
    ios/* | docs/ios/*.[mM][dD]) surface=ios ;;
    crates/*) surface=crates ;;
    mobile/design/*.[mM][dD]) surface=mobile-docs ;;
    desktop/Okou/Core/Generated/* | android/*/api/generated/* | \
      android/*/api/historyfixtures/* | android/*/api-bindings/* | \
      android/*/OfficialArtifactPreviews.kt) surface=other ;;
    desktop/*.swift) surface=desktop ;;
    android/*.kt | android/*.kts | android/*.xml | android/*.webp | \
      android/*.properties | android/*.toml | android/*.[mM][dD] | docs/android/*.[mM][dD]) surface=android ;;
    *) surface=other ;;
  esac
  if [[ -z "$scope" ]]; then
    scope=$surface
  elif [[ "$scope" != "$surface" ]]; then
    scope=mixed
  fi
  # Desktop bundles the Chrome extension and okou-node (including ably-subscriber).
  # Its cache transport is shared with iOS. Count both sides of moves and deletions.
  case "$path" in
    desktop/* | turbo/apps/desktop-browser-extension/* | \
      rust-toolchain.toml | .cargo/* | crates/.cargo/* | crates/Cargo.toml | crates/Cargo.lock | \
      crates/okou-node/* | crates/ably-subscriber/* | ios/scripts/build-cache.py | \
      .github/actions/setup-ios-build-cache/publish/* | .github/actions/restore-desktop-cache/* | \
      .github/actions/setup-r2-sccache/* | .github/scripts/report-sccache-stats.sh | \
      .github/scripts/r2_cache_core.py | \
      .github/scripts/checks/changed-base-ref.sh | .github/scripts/checks/classify-native-changes.sh | \
      .github/scripts/resolve-app-preview-url.sh | .github/scripts/resolve-build-commit-sha.sh | \
      .github/scripts/artifacts/*desktop* | .github/scripts/artifacts/r2-copy.sh | \
      .github/scripts/release/resolve-desktop-version-change.sh | \
      .github/workflows/desktop.yml | .github/workflows/release-please.yml) desktop_needed=true ;;
  esac
  # App sources, string catalogs and docs do not feed the workflow fixtures.
  # Keep the suite for scripts, tools, configuration and unknown inputs.
  case "$path" in
    ios/*.[mM][dD] | docs/ios/*.[mM][dD] | mobile/design/*.[mM][dD]) ;;
    ios/scripts/* | ios/Tools/* | */Package.swift) workflow_script_tests_needed=true ;;
    ios/*.swift | ios/*.xcstrings) ;;
    *) workflow_script_tests_needed=true ;;
  esac
  # The JS extractor also reads templates, config and extensionless files.
  # Exempt only known non-inputs so new or unfamiliar formats receive a scan.
  case "$path" in
    */.eslintrc* | .eslintrc*) codeql_needed=true ;;
    *.[mM][dD]) ;;
    ios/* | android/* | crates/* | desktop/* | docs/*)
      case "${path##*.}" in
        swift | kt | kts | rs | py | c | h | sh | toml | lock | png | jpg | webp | ttf) ;;
        *) codeql_needed=true ;;
      esac
      ;;
    *) codeql_needed=true ;;
  esac
done < "$changed_files"

if [[ -z "$scope" ]]; then
  codeql_needed=true
  workflow_script_tests_needed=true
  desktop_needed=true
fi
ios_only=false
if [[ "$scope" == ios ]]; then
  ios_only=true
fi
ts_checks_needed=true
case "$scope" in
  ios | crates | mobile-docs | desktop | android) ts_checks_needed=false ;;
esac
printf 'ios-only=%s\nturbo-ts-checks-needed=%s\ncodeql-needed=%s\n' \
  "$ios_only" "$ts_checks_needed" "$codeql_needed"
printf 'workflow-script-tests-needed=%s\ndesktop-needed=%s\n' \
  "$workflow_script_tests_needed" "$desktop_needed"
