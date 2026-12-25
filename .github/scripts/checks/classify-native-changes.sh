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
has_paths=false
ts_checks_needed=false
deploy_app_needed=false
runtime_api_compat_needed=false
codeql_needed=false
desktop_needed=false
while IFS= read -r -d '' path; do
  has_paths=true
  # Any combination of non-TS surfaces can omit the Turbo TypeScript suite.
  # Turbo verifies generated bindings, fixtures, Android preview URLs, and
  # docs/billing/stripe-contract.md. Crates (runner E2E) and Desktop still
  # require deploy-app, and code changes still require runtime API compat.
  if [[ "$path" != */* && "$path" == *.[mM][dD] ]]; then
    :
  else
    case "$path" in
      docs/billing/stripe-contract.md | \
        desktop/Okou/Core/Generated/* | android/*/api/generated/* | \
        android/*/api/historyfixtures/* | android/*/api-bindings/* | \
        android/*/OfficialArtifactPreviews.kt)
        ts_checks_needed=true
        deploy_app_needed=true
        runtime_api_compat_needed=true
        ;;
      mobile/design/*.[mM][dD] | docs/*.[mM][dD] | \
        android/*.[mM][dD] | ios/*.[mM][dD] | \
        .github/scripts/checks/README.md | \
        .github/scripts/checks/check-mobile-design-docs.py | \
        .github/scripts/tests/check-mobile-design-docs-test.py)
        ;;
      ios/* | \
        android/*.kt | android/*.kts | android/*.xml | android/*.webp | \
        android/*.properties | android/*.toml)
        runtime_api_compat_needed=true
        ;;
      crates/* | desktop/*.swift)
        deploy_app_needed=true
        runtime_api_compat_needed=true
        ;;
      *)
        ts_checks_needed=true
        deploy_app_needed=true
        runtime_api_compat_needed=true
        ;;
    esac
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
  # The JS extractor also reads templates, config and extensionless files.
  # Exempt only known non-inputs so new or unfamiliar formats receive a scan.
  case "$path" in
    */.eslintrc* | .eslintrc*) codeql_needed=true ;;
    *.[mM][dD]) ;;
    .github/scripts/checks/check-mobile-design-docs.py | \
      .github/scripts/tests/check-mobile-design-docs-test.py) ;;
    ios/* | android/* | crates/* | desktop/* | docs/*)
      case "${path##*.}" in
        swift | kt | kts | rs | py | c | h | sh | toml | lock | png | jpg | webp | ttf) ;;
        *) codeql_needed=true ;;
      esac
      ;;
    *) codeql_needed=true ;;
  esac
done < "$changed_files"

if [[ "$has_paths" != true ]]; then
  ts_checks_needed=true
  deploy_app_needed=true
  runtime_api_compat_needed=true
  codeql_needed=true
  desktop_needed=true
fi
printf 'turbo-ts-checks-needed=%s\ndeploy-app-needed=%s\nruntime-api-compat-needed=%s\ncodeql-needed=%s\ndesktop-needed=%s\n' \
  "$ts_checks_needed" "$deploy_app_needed" "$runtime_api_compat_needed" "$codeql_needed" "$desktop_needed"
