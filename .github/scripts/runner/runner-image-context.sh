#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=runner-image-target.sh
. "${SCRIPT_DIR}/runner-image-target.sh"

usage() {
  cat <<'USAGE'
Usage: runner-image-context.sh <resolve|ci-changed|cli-consumer|turbo-consumer|playwright-consumer|crates-consumer|image-inputs|needed|artifact-name>

resolve:
  Computes release skip, canonical job ref, and head SHA from GitHub event env.

ci-changed <crates|turbo|runner-image> <base-ref>:
  Computes whether CI workflow, action, script, or Ansible inputs changed since
  <base-ref> for the selected scope. Prints true or false to stdout and exits
  non-zero on invalid arguments or git diff failures.

needed:
  Computes runner image consumer demand and current-image selection from
  explicit workflow selection booleans.

cli-consumer:
  Computes host CLI E2E demand independently of metal hosts and image reuse.

turbo-consumer:
  Computes whether Turbo runner E2E is a runner image consumer from the same
  change booleans used by turbo.yml.

playwright-consumer:
  Computes whether Playwright needs a dedicated runner.

crates-consumer:
  Computes whether Crates runner tests are a runner image consumer from the
  same change booleans used by crates.yml runner-test-prepare.

image-inputs:
  Computes whether current commit inputs can change the produced runner image.

artifact-name:
  Computes the GitHub artifact name for a runner image manifest.
USAGE
}

bool() {
  case "${1:-false}" in
    true|True|TRUE|1|yes|YES) echo "true" ;;
    *) echo "false" ;;
  esac
}

is_true() {
  [ "$(bool "${1:-false}")" = "true" ]
}

emit() {
  local key=$1 value=$2
  printf '%s=%s\n' "$key" "$value"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$key" "$value" >> "$GITHUB_OUTPUT"
  fi
}

require_env() {
  local name=$1
  if [ -z "${!name:-}" ]; then
    echo "missing required env: ${name}" >&2
    exit 2
  fi
}

env_value() {
  local name=$1
  printf '%s\n' "${!name}"
}

pr_branch() {
  local pr_number=$1
  if [ -n "${MOCK_PR_BRANCH:-}" ]; then
    printf '%s\n' "$MOCK_PR_BRANCH"
    return 0
  fi
  require_env REPO
  require_env GH_TOKEN
  gh pr view "$pr_number" --repo "$REPO" --json headRefName --jq .headRefName 2>/dev/null || true
}

pr_state() {
  local pr_number=$1
  if [ -n "${MOCK_PR_STATE:-}" ]; then
    printf '%s\n' "$MOCK_PR_STATE"
    return 0
  fi
  require_env REPO
  require_env GH_TOKEN
  curl -fsSL --retry 3 --retry-delay 2 --retry-all-errors \
    -H "Authorization: Bearer ${GH_TOKEN}" \
    "https://api.github.com/repos/${REPO}/pulls/${pr_number}" \
    | jq -r .state
}

resolve() {
  require_env EVENT_NAME
  local head_sha="${HEAD_SHA:-${GITHUB_SHA:-}}"
  if [ -z "$head_sha" ]; then
    echo "missing HEAD_SHA or GITHUB_SHA" >&2
    exit 2
  fi
  local producer_head_sha="${PRODUCER_HEAD_SHA:-$head_sha}"

  local job_ref="" release_skip="false" skip_reason="" pr_number="" pr_head_ref=""

  case "$EVENT_NAME" in
    pull_request)
      require_env PR_NUMBER
      pr_number=$(env_value PR_NUMBER)
      local head_ref="${HEAD_REF:-}"
      pr_head_ref="$head_ref"
      if [[ "$head_ref" == release-please--branches--* ]]; then
        release_skip="true"
        skip_reason="release-please-pr"
      elif is_true "${CHECK_PR_OPEN:-false}"; then
        local state
        state=$(pr_state "$pr_number")
        if [ -z "$state" ]; then
          echo "failed to query PR #${pr_number} state" >&2
          exit 1
        fi
        if [ "$state" != "open" ]; then
          release_skip="true"
          skip_reason="pr-${state}"
        fi
      fi
      if [ "$release_skip" != "true" ]; then
        job_ref="pr-${pr_number}"
      fi
      ;;
    merge_group)
      require_env MQ_HEAD_REF
      pr_number=$(printf '%s\n' "$MQ_HEAD_REF" | grep -oE 'pr-[0-9]+' | head -1 | sed 's/pr-//' || true)
      if [ -z "$pr_number" ]; then
        echo "failed to extract PR number from merge_group head_ref: ${MQ_HEAD_REF}" >&2
        exit 1
      fi
      local branch
      branch=$(pr_branch "$pr_number")
      pr_head_ref="$branch"
      if [[ "$branch" == release-please--branches--* ]]; then
        release_skip="true"
        skip_reason="release-please-merge-queue"
      else
        job_ref="pr-${pr_number}"
      fi
      ;;
    push)
      if [[ "${COMMIT_MSG:-}" == chore:\ release* ]]; then
        release_skip="true"
        skip_reason="release-please-push"
      else
        job_ref="staging-${head_sha:0:12}"
      fi
      ;;
    *)
      echo "unsupported EVENT_NAME: ${EVENT_NAME}" >&2
      exit 2
      ;;
  esac

  emit "release-skip" "$release_skip"
  emit "skip-reason" "$skip_reason"
  emit "job-ref" "$job_ref"
  emit "head-sha" "$head_sha"
  emit "producer-head-sha" "$producer_head_sha"
  emit "pr-number" "$pr_number"
  emit "pr-head-ref" "$pr_head_ref"
}

needed() {
  require_env EVENT_NAME

  local release_skip
  release_skip=$(bool "${RELEASE_SKIP:-false}")

  local runner_host_groups_configured
  runner_host_groups_configured=$(bool "${RUNNER_HOST_GROUPS_CONFIGURED:-false}")

  local metal_hosts="${METAL_HOSTS:-}"
  local has_metal_hosts="false"
  if [ "$runner_host_groups_configured" = "true" ] || printf '%s\n' "$metal_hosts" | tr ',' '\n' | grep '[^[:space:]]' >/dev/null; then
    has_metal_hosts="true"
  fi

  local turbo_consumer
  turbo_consumer=$(bool "${TURBO_RUNNER_CONSUMER_NEEDED:-false}")
  if [ "$EVENT_NAME" = "push" ]; then
    turbo_consumer="false"
  fi

  local playwright_consumer
  playwright_consumer=$(bool "${PLAYWRIGHT_RUNNER_CONSUMER_NEEDED:-false}")

  local crates_consumer
  crates_consumer=$(bool "${CRATES_RUNNER_CONSUMER_NEEDED:-false}")

  local image_inputs_changed
  image_inputs_changed=$(bool "${RUNNER_IMAGE_INPUTS_CHANGED:-false}")

  local stable_reuse_enabled
  stable_reuse_enabled=$(bool "${STABLE_RUNNER_IMAGE_REUSE_ENABLED:-false}")

  local runner_consumer="false"
  local current_image_needed="false"
  local stable_image_allowed="false"
  local reason="no-runner-image-consumer"

  if [ "$release_skip" = "true" ]; then
    turbo_consumer="false"
    playwright_consumer="false"
    crates_consumer="false"
    image_inputs_changed="false"
    reason="release-skip"
  elif [ "$has_metal_hosts" != "true" ]; then
    turbo_consumer="false"
    playwright_consumer="false"
    crates_consumer="false"
    image_inputs_changed="false"
    reason="no-metal-hosts"
  else
    if [ "$turbo_consumer" = "true" ] ||
      [ "$playwright_consumer" = "true" ] ||
      [ "$crates_consumer" = "true" ]; then
      runner_consumer="true"
    fi

    if [ "$runner_consumer" = "true" ]; then
      if [ "$image_inputs_changed" = "true" ]; then
        current_image_needed="true"
        reason="runner-image-inputs-changed"
      else
        stable_image_allowed="true"
        if [ "$stable_reuse_enabled" = "true" ]; then
          reason="stable-runner-image-allowed"
        else
          current_image_needed="true"
          reason="runner-image-consumer-without-stable-reuse"
        fi
      fi
    fi
  fi

  emit "has-metal-hosts" "$has_metal_hosts"
  emit "turbo-runner-consumer-needed" "$turbo_consumer"
  emit "playwright-runner-consumer-needed" "$playwright_consumer"
  emit "crates-runner-consumer-needed" "$crates_consumer"
  emit "runner-image-consumer-needed" "$runner_consumer"
  emit "runner-image-inputs-changed" "$image_inputs_changed"
  emit "current-runner-image-needed" "$current_image_needed"
  emit "stable-runner-image-allowed" "$stable_image_allowed"
  emit "image-selection-reason" "$reason"
}

cli_consumer() {
  local consumer="false" name
  for name in API_CHANGED CLI_CHANGED CRATES_CHANGED CI_CHANGED E2E_CHANGED; do
    if is_true "${!name:-false}"; then consumer="true"; fi
  done
  emit "cli-e2e-consumer-needed" "$consumer"
}

turbo_consumer() {
  require_env EVENT_NAME

  local consumer="false"
  if [ "$EVENT_NAME" != "push" ] && {
    is_true "${WEB_CHANGED:-false}" ||
    is_true "${API_CHANGED:-false}" ||
    is_true "${CLI_CHANGED:-false}" ||
    is_true "${CRATES_CHANGED:-false}" ||
    is_true "${CI_CHANGED:-false}" ||
    is_true "${E2E_CHANGED:-false}"
  }; then
    consumer="true"
  fi

  emit "turbo-runner-consumer-needed" "$consumer"
}

playwright_consumer() {
  local consumer="false"
  if {
    is_true "${API_CHANGED:-false}" ||
    is_true "${PLATFORM_CHANGED:-false}" ||
    is_true "${CLI_CHANGED:-false}" ||
    is_true "${CI_CHANGED:-false}" ||
    is_true "${E2E_CHANGED:-false}"
  }; then
    consumer="true"
  fi

  emit "playwright-runner-consumer-needed" "$consumer"
}

crates_consumer() {
  local consumer="false"
  if is_true "${CI_CHANGED:-false}" ||
    is_true "${RUNNER_CHANGED:-false}"; then
    consumer="true"
  fi

  emit "crates-runner-consumer-needed" "$consumer"
}

image_inputs() {
  local crate_image_inputs_changed="false"
  if is_true "${RUNNER_CHANGED:-false}"; then
    crate_image_inputs_changed="true"
  fi

  local ci_image_inputs_changed
  ci_image_inputs_changed=$(bool "${RUNNER_IMAGE_CI_CHANGED:-false}")

  local runner_image_inputs_changed="false"
  if [ "$crate_image_inputs_changed" = "true" ] || [ "$ci_image_inputs_changed" = "true" ]; then
    runner_image_inputs_changed="true"
  fi

  emit "crate-image-inputs-changed" "$crate_image_inputs_changed"
  emit "ci-image-inputs-changed" "$ci_image_inputs_changed"
  emit "runner-image-inputs-changed" "$runner_image_inputs_changed"
}

artifact_name() {
  require_env HEAD_SHA
  require_env JOB_REF
  require_env TARGET
  local head_sha job_ref target
  head_sha=$(env_value HEAD_SHA)
  job_ref=$(env_value JOB_REF)
  target=$(env_value TARGET)
  local artifact_name
  artifact_name=$(runner_image_artifact_name "$target" "$head_sha" "$job_ref")
  emit "artifact-name" "$artifact_name"
}

CI_CHANGED_TMP=""

cleanup_ci_changed_tmp() {
  if [ -n "${CI_CHANGED_TMP:-}" ]; then
    rm -f -- "$CI_CHANGED_TMP"
  fi
}

ci_script_path_matches() {
  local scope=$1 path=$2
  case "$path" in
    # Independently verified by Security's workflow-script-tests shards and
    # guarded by runner-image-context-test.sh's static transitive-closure check.
    .github/scripts/tests/* | .github/scripts/__tests__/*)
      return 1
      ;;
    .github/scripts/release/browser-extension-registry.mjs | \
    .github/scripts/release/resolve-browser-extension.mjs)
      if [ "$scope" = "turbo" ]; then return 0; fi
      return 1
      ;;
    .github/scripts/release/*)
      return 1
      ;;
    # Explicitly audited non-relevant scripts shared across crates, turbo
    # (ci-changed-gated jobs), and runner-image. Every path listed below is
    # verified to exist and to have no transitive caller in those scopes.
    .github/scripts/artifacts/README.md | \
    .github/scripts/artifacts/build-okou-android-aab.sh | \
    .github/scripts/artifacts/build-okou-android-apk.sh | \
    .github/scripts/artifacts/build-okou-desktop-artifact.sh | \
    .github/scripts/artifacts/cleanup-okou-app-artifacts.py | \
    .github/scripts/artifacts/fetch-okou-app-artifact.sh | \
    .github/scripts/artifacts/fetch-okou-desktop-artifact.sh | \
    .github/scripts/artifacts/r2-copy.sh | \
    .github/scripts/artifacts/sign-okou-android-aab.sh | \
    .github/scripts/artifacts/sign-okou-android-apk.sh | \
    .github/scripts/artifacts/upload-okou-app-artifact.sh | \
    .github/scripts/artifacts/verify-okou-app-artifact.sh | \
    .github/scripts/artifacts/verify-okou-desktop-artifact.sh | \
    .github/scripts/checks/README.md | \
    .github/scripts/checks/android-published-version.mjs | \
    .github/scripts/checks/android_launcher.py | \
    .github/scripts/checks/check-action-pins.py | \
    .github/scripts/checks/check-db-boundary.sh | \
    .github/scripts/checks/check-gitleaks-config.py | \
    .github/scripts/checks/check-pr-ci-capacity.sh | \
    .github/scripts/checks/check-pr-title.sh | \
    .github/scripts/checks/check-product-names.py | \
    .github/scripts/checks/check-release-please-component-releases.sh | \
    .github/scripts/checks/check-release-please-workspace-coverage.sh | \
    .github/scripts/checks/check-rust-workspace-cycles.py | \
    .github/scripts/checks/check-workflow-shell-compatibility.sh | \
    .github/scripts/checks/classify-native-changes.sh | \
    .github/scripts/checks/codeql-overlay-cache.sh | \
    .github/scripts/checks/detect-native-only.sh | \
    .github/scripts/checks/read-ios-availability.mjs | \
    .github/scripts/checks/report-ios-api-usage.sh | \
    .github/scripts/checks/resolve-pr-title.sh | \
    .github/scripts/checks/run-semgrep.sh | \
    .github/scripts/checks/semgrep-results.py | \
    .github/scripts/deploy-discord-gateway.sh | \
    .github/scripts/deploy-link-approval.sh | \
    .github/scripts/deploy-wechat-gateway.sh | \
    .github/scripts/diagnose-discord-gateway.py | \
    .github/scripts/normalize-github-app-private-key.sh | \
    .github/scripts/prepare-okou-app-worker-shell.sh | \
    .github/scripts/resolve-app-preview-alias.sh | \
    .github/scripts/resolve-app-worker-preview-url.sh | \
    .github/scripts/run-workflow-script-test-shard.sh | \
    .github/scripts/runner-memory-calibrate.md | \
    .github/scripts/runner-memory-calibrate.py | \
    .github/scripts/verify-app-preview-ingress.sh | \
    .github/scripts/verify-okou-production-domains.sh | \
    .github/scripts/wait-production-deploy-queue.sh | \
    .github/scripts/workflow-script-test-shards.txt)
      return 1
      ;;
    # Turbo-only preview, CLI-E2E, and parity scripts.
    .github/scripts/artifacts/verify-okou-cli-artifact.sh | \
    .github/scripts/checks/install-subscription-usage-clis.sh | \
    .github/scripts/api-worker-preview.cjs | \
    .github/scripts/api-worker-preview.test.cjs | \
    .github/scripts/api-worker-workflow.test.cjs | \
    .github/scripts/neon-preview-branch.sh | \
    .github/scripts/resolve-app-preview-url.sh | \
    .github/scripts/resolve-build-commit-sha.sh | \
    .github/scripts/verify-api-worker-preview.sh)
      if [ "$scope" = "turbo" ]; then return 0; fi
      return 1
      ;;
    # Crates-only scripts.
    .github/scripts/checks/crates-coverage-needed.sh | \
    .github/scripts/check-packaged-addon-control.sh)
      if [ "$scope" = "crates" ]; then return 0; fi
      return 1
      ;;
    # Fail closed for .github/scripts/runner/*, CLI artifact helpers, shared
    # helpers, and any newly added or unknown script under .github/scripts/.
    .github/scripts/*)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

ci_changed_path_matches() {
  local scope=$1 path=$2
  case "$path" in
    .github/workflows/crates.yml | \
    .github/workflows/runner-image.yml | \
    .github/workflows/runner-image-architecture.yml | \
    .github/actions/build-runner-cli/* | \
    .github/actions/provision/* | \
    .github/actions/report-memory-peak/* | \
    .github/actions/setup-aws-cli/* | \
    .github/actions/setup-gnu-coreutils/* | \
    .github/actions/setup-r2-sccache/* | \
    .github/actions/setup-ssh-tunnel/* | \
    ansible/*)
      return 0
      ;;
    .github/workflows/turbo.yml | \
    .github/workflows/staging.yml | \
    .github/workflows/benchmark.yml)
      if [ "$scope" = "turbo" ] || [ "$scope" = "runner-image" ]; then return 0; fi
      return 1
      ;;
    .github/actions/web-api-env/*)
      if [ "$scope" = "turbo" ]; then return 0; fi
      return 1
      ;;
    .github/scripts/*)
      if ci_script_path_matches "$scope" "$path"; then return 0; fi
      return 1
      ;;
    *)
      return 1
      ;;
  esac
}

ci_changed() {
  if [ "$#" -ne 2 ]; then
    echo "usage: runner-image-context.sh ci-changed <crates|turbo|runner-image> <base-ref>" >&2
    exit 2
  fi
  local scope=$1 base_ref=$2
  case "$scope" in
    crates | turbo | runner-image) ;;
    *)
      echo "unsupported ci-changed scope: ${scope}" >&2
      exit 2
      ;;
  esac

  local repo_root base matched="false" path
  repo_root="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
  base="$(git -C "$repo_root" rev-parse --verify --end-of-options "${base_ref}^{commit}")"
  CI_CHANGED_TMP="$(mktemp)"
  trap cleanup_ci_changed_tmp EXIT
  # Include both sides of renames and preserve whitespace/newlines via NUL delimiters.
  git -C "$repo_root" diff --no-renames --name-only -z "$base" HEAD -- > "$CI_CHANGED_TMP"

  while IFS= read -r -d '' path; do
    if ci_changed_path_matches "$scope" "$path"; then
      matched="true"
      break
    fi
  done < "$CI_CHANGED_TMP"

  printf '%s\n' "$matched"
}

cmd="${1:-}"
case "$cmd" in
  resolve) resolve ;;
  ci-changed) shift; ci_changed "$@" ;;
  cli-consumer) cli_consumer ;;
  turbo-consumer) turbo_consumer ;;
  playwright-consumer) playwright_consumer ;;
  crates-consumer) crates_consumer ;;
  image-inputs) image_inputs ;;
  needed) needed ;;
  artifact-name) artifact_name ;;
  -h|--help|help) usage ;;
  *) usage >&2; exit 2 ;;
esac
