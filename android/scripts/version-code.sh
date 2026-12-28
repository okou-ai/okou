#!/usr/bin/env bash
# Stable APK build identity: count every commit reachable from the checked-out source,
# or use an explicit CI override for Android CI validation jobs.
set -euo pipefail
if [ -n "${OKOU_ANDROID_CI_VERSION_CODE:-}" ]; then
  code=$OKOU_ANDROID_CI_VERSION_CODE
  if [[ ! "$code" =~ ^[1-9][0-9]*$ ]] || (( ${#code} > 10 || code > 2147483647 )); then
    echo 'OKOU_ANDROID_CI_VERSION_CODE must be an integer between 1 and 2147483647' >&2
    exit 1
  fi
  echo "$code"
  exit 0
fi
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [ "$(git -C "$root" rev-parse --is-shallow-repository)" != false ]; then
  echo 'Android versionCode requires complete Git history; fetch with --unshallow' >&2
  exit 1
fi
code=$(git -C "$root" rev-list --count HEAD)
if (( code < 1 || code > 2147483647 )); then
  echo 'Git commit count does not fit an Android versionCode' >&2
  exit 1
fi
echo "$code"
