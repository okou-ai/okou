#!/bin/bash
# Only the preinstalled policy may inspect a job before any checkout.
set -euo pipefail
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
[[ "$(id -u)" != 0 && "$HOME" == "/Users/$(id -un)" ]] || exit 1
[[ "${RUNNER_NAME:-}" == sea-mini-1 && "${GITHUB_REPOSITORY_ID:-}" == 1096175506 ]] || exit 1
[[ "${GITHUB_REPOSITORY:-}" == okou-ai/okou && "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]] || exit 1
[[ "${GITHUB_JOB:-}" == build-test-mini && "${GITHUB_RUN_ATTEMPT:-}" == 1 ]] || exit 1
[[ "${GITHUB_ACTOR_ID:-}" == 41898282 && "${GITHUB_REF:-}" == refs/heads/main ]] || exit 1
[[ "${GITHUB_WORKFLOW_REF:-}" == okou-ai/okou/.github/workflows/ios-simulator.yml@refs/heads/main ]] || exit 1
[[ "${GITHUB_WORKFLOW_SHA:-}" == "${GITHUB_SHA:?}" ]] || exit 1
policy="$HOME/actions-runner/hooks/ios-reviewed"
exec "$HOME/.local/opt/okou-ios-ci/bin/python3" -I "$policy/select-simulator-runner.py" --guard
