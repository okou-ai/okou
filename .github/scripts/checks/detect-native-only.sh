#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
cd "$(git rev-parse --show-toplevel)"

case "${EVENT_NAME:?EVENT_NAME is required}" in
  pull_request)
    base=$(bash "$script_dir/changed-base-ref.sh")
    ;;
  merge_group)
    # Include every entry in the group, not just the last synthetic commit.
    base=${MERGE_GROUP_BASE_SHA:?MERGE_GROUP_BASE_SHA is required}
    ;;
  push)
    # Main builds produce commit-addressed artifacts for release promotion.
    printf 'ios-only=false\nturbo-ts-checks-needed=true\ncodeql-needed=true\n'
    printf 'workflow-script-tests-needed=true\ndesktop-needed=true\n'
    exit 0
    ;;
  *)
    echo "Unsupported native-only detection event: $EVENT_NAME" >&2
    exit 2
    ;;
esac

base=$(git rev-parse --verify "${base}^{commit}")
git merge-base --is-ancestor "$base" HEAD || {
  echo "Native-only CI base is not an ancestor of HEAD" >&2
  exit 2
}

bash "$script_dir/classify-native-changes.sh" "$base" HEAD
