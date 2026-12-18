#!/bin/bash
# Executed before checkout by the dedicated runner. Read only the installed policy.
set -euo pipefail
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
groups=$(id -Gn)
[[ "$(id -un)" == okouci && " $groups " != *" admin "* && "$HOME" == /Users/okouci ]] || exit 1
[[ "${RUNNER_NAME:-}" == sea-mini-1-ios && "${GITHUB_REPOSITORY_ID:-}" == 1096175506 ]] || exit 1
[[ "${GITHUB_EVENT_NAME:-}" == merge_group && "${GITHUB_JOB:-}" == build-test-mini ]] || exit 1
[[ "${GITHUB_WORKFLOW_REF:-}" == "okou-ai/okou/.github/workflows/ios.yml@${GITHUB_REF:?}" ]] || exit 1
[[ "${GITHUB_WORKFLOW_SHA:-}" == "${GITHUB_SHA:?}" ]] || exit 1
# This public-repository lookup uses no credentials. Reject any ambiguous queue entry.
exec "$HOME/.local/opt/okou-ios-ci/bin/python3" -I "$HOME/ios-actions-runner/queue-policy.py" --guard
