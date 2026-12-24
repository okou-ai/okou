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
has_changes=false
ios_only=true
crates_only=true
mobile_design_docs_only=true
codeql_needed=false
workflow_script_tests_needed=false
desktop_needed=false
while IFS= read -r -d '' path; do
  has_changes=true
  case "$path" in
    ios/* | docs/ios/*.[mM][dD])
      crates_only=false
      mobile_design_docs_only=false
      ;;
    crates/*)
      ios_only=false
      mobile_design_docs_only=false
      ;;
    mobile/design/*.[mM][dD])
      ios_only=false
      crates_only=false
      ;;
    *)
      ios_only=false
      crates_only=false
      mobile_design_docs_only=false
      ;;
  esac
  # Desktop restores and publishes its caches with the iOS cache helper.
  if [[ "$path" == ios/scripts/build-cache.py ]]; then
    desktop_needed=true
  fi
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

if [ "$has_changes" = false ]; then
  ios_only=false
  crates_only=false
  mobile_design_docs_only=false
  codeql_needed=true
  workflow_script_tests_needed=true
fi
if [ "$ios_only" = false ] && [ "$mobile_design_docs_only" = false ]; then
  desktop_needed=true
fi
ts_checks_needed=true
if [ "$ios_only" = true ] || [ "$crates_only" = true ] || [ "$mobile_design_docs_only" = true ]; then
  ts_checks_needed=false
fi
printf 'ios-only=%s\nturbo-ts-checks-needed=%s\ncodeql-needed=%s\n' \
  "$ios_only" "$ts_checks_needed" "$codeql_needed"
printf 'workflow-script-tests-needed=%s\ndesktop-needed=%s\n' \
  "$workflow_script_tests_needed" "$desktop_needed"
