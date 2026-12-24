#!/usr/bin/env bash
set -euo pipefail

# Each case supplies its own REPO fixture instead of the calling workflow's repo.
unset GITHUB_REPOSITORY
# Artifact and quota fixtures use a push consumer; PR lifecycle has its own suite.
export GITHUB_EVENT_NAME=push

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WAIT="${SCRIPT_DIR}/runner/wait-runner-image.sh"
TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

mkdir -p "${TMPDIR}/bin"
cat > "${TMPDIR}/manifest.json" <<'JSON'
{
  "schemaVersion": 1,
  "headSha": "build-sha",
  "jobRef": "pr-123",
  "target": "aarch64-unknown-linux-musl",
  "profile": "vm0/default",
  "binDir": "/var/lib/vm0-runner/bin/pr-123",
  "runnerDir": "/var/lib/vm0-runner/runners/pr-123",
  "runnerSha256": "runner-sha",
  "guestSha256": {
    "okou-node": "l",
    "guest-agent": "a",
    "guest-storage-apply": "b",
    "guest-init": "c",
    "claude-mock": "d",
    "codex-mock": "e",
    "guest-state-restore": "f",
    "guest-tool-exec": "h",
    "guest-task-exec": "k",
    "runner-rpc-client": "i",
    "guest-write-file": "g",
    "guest-home-mount": "j"
  },
  "hosts": {
    "dev-1": {
      "rootfsHash": "rootfs-1",
      "snapshotHash": "snapshot-1",
      "completedAt": "2026-05-11T00:00:00Z"
    }
  }
}
JSON
sed 's/aarch64-unknown-linux-musl/x86_64-unknown-linux-musl/' "${TMPDIR}/manifest.json" > "${TMPDIR}/manifest-x86.json"

cat > "${TMPDIR}/bin/gh" <<'BASH'
#!/usr/bin/env bash
set -euo pipefail

now=$(date +%s)
printf '%s %s\n' "$now" "$*" >> "${GH_ARGS_LOG}"

respond_error() {
  printf 'HTTP/2.0 %s Error\r\n' "$1"
  printf '%b\r\n' "$2"
  printf '{"message":"%s"}\n' "$3"
  printf 'gh: %s (HTTP %s)\n' "$3" "$1" >&2
  exit 1
}

if [ "$1" = "api" ]; then
  [[ "$*" == *' --include' ]] || [[ "$2" == *'/actions/runs/'*'/jobs'* ]] || exit 1
  case "${FAKE_MODE:-artifact}" in
    primary)
      if [ "$now" -lt 1007 ]; then
        respond_error 403 'X-RateLimit-Remaining: 0\r\nX-RateLimit-Reset: 1006\r\n' 'API rate limit exceeded for installation'
      fi
      ;;
    retry-after)
      if [ "$now" -lt 1012 ]; then
        respond_error 429 'rEtRy-AfTeR: 7\r\nX-RateLimit-Remaining: 0\r\nX-RateLimit-Reset: 1011\r\n' 'rate limited'
      fi
      ;;
    headerless)
      count=$(wc -l <"$GH_ARGS_LOG")
      if [ "$count" -le 4 ]; then respond_error 403 '' 'API rate limit exceeded for installation'; fi
      ;;
    invalid-headers)
      if [ "$now" -lt 1060 ]; then
        respond_error 429 'Retry-After: invalid\r\nX-RateLimit-Remaining: 0\r\nX-RateLimit-Reset: invalid\r\n' 'rate limited'
      fi
      ;;
    beyond-deadline)
      respond_error 403 'X-RateLimit-Remaining: 0\r\nX-RateLimit-Reset: 4000\r\n' 'API rate limit exceeded for installation'
      ;;
    forbidden)
      respond_error 403 'X-RateLimit-Remaining: 42\r\n' 'Resource not accessible by integration'
      ;;
    unauthorized)
      respond_error 401 '' 'Bad credentials'
      ;;
    unavailable)
      respond_error 503 '' 'Service unavailable'
      ;;
    transient)
      if [ "$now" -lt 1060 ]; then respond_error 502 '' 'Bad gateway'; fi
      ;;
  esac

  if [[ "$2" == *'/actions/runs/'*'/jobs'* ]]; then
    if [ "${FAKE_JOB_LOOKUP:-ok}" = "fail" ]; then
      printf '{"message":"unavailable"}\n' >&2
      exit 1
    fi
    printf '{"jobs":[{"id":901,"name":"Runner image (arm64) / Build runner image (arm64)","html_url":"https://github.com/example/runner-images/actions/runs/42/job/901"},{"id":902,"name":"Runner image (x86_64) / Build runner image (x86_64)","html_url":"https://github.com/example/runner-images/actions/runs/42/job/902"}]}\n'
    exit 0
  fi

  if [[ "$2" == *'/actions/workflows/'* ]]; then
    if [[ "${FAKE_MODE:-artifact}" == workflow-rate* ]] && [ "$now" -lt 1007 ]; then
      respond_error 403 'Retry-After: 7\r\n' 'secondary rate limit'
    fi
    printf 'HTTP/2.0 200 OK\r\n\r\n'
    if [ "${FAKE_MODE:-artifact}" = "no-producer" ]; then
      printf '{"workflow_runs":[]}\n'
    else
      status=in_progress
      conclusion=null
      if [ "${FAKE_MODE:-artifact}" = "failed-run" ] ||
        [ "${FAKE_MODE:-artifact}" = "workflow-rate-failure" ] || {
        [ "${FAKE_MODE:-artifact}" = "later-failure" ] && [ "$now" -ge 1060 ]
      }; then
        status=completed
        conclusion='"failure"'
      fi
      printf '{"workflow_runs":[{"id":42,"status":"%s","conclusion":%s,"created_at":"2026-05-11T00:00:00Z","html_url":"https://example.test/run/42","head_sha":"head-sha"}]}\n' "$status" "$conclusion"
    fi
    exit 0
  fi

  [[ "$2" == *'/actions/artifacts?name='* ]] || exit 1
  printf 'HTTP/2.0 200 OK\r\n\r\n'
  if [ "${FAKE_MODE:-artifact}" = "failed-run" ] ||
    [ "${FAKE_MODE:-artifact}" = "later-failure" ] ||
    [ "${FAKE_MODE:-artifact}" = "no-producer" ] ||
    [ "$now" -lt "${AVAILABLE_AT:-0}" ]; then
    printf '{"artifacts":[]}\n'
    exit 0
  fi
  printf '{"artifacts":[{"id":123,"name":"%s","expired":false,"created_at":"2026-05-11T00:00:00Z","workflow_run":{"id":42,"head_sha":"head-sha"}}]}\n' "${EXPECTED_ARTIFACT_NAME}"
  exit 0
fi

if [ "$1" = "run" ] && [ "$2" = "download" ]; then
  if [ "${FAKE_MODE:-artifact}" = "download-rate" ] && [ "$now" -lt 1060 ]; then
    echo 'gh: API rate limit exceeded for installation (HTTP 403)' >&2
    exit 1
  fi
  if [ "${FAKE_MODE:-artifact}" = "download-unavailable" ]; then
    echo 'artifact is not downloadable yet' >&2
    exit 1
  fi
  artifact=""
  output_dir=""
  while [ "$#" -gt 0 ]; do
    case "$1" in
      -n)
        artifact=$2
        shift 2
        ;;
      -D)
        output_dir=$2
        shift 2
        ;;
      *)
        shift
        ;;
    esac
  done
  [ "$artifact" = "${EXPECTED_ARTIFACT_NAME}" ] || exit 1
  mkdir -p "$output_dir"
  cp "${FAKE_MANIFEST}" "${output_dir}/manifest.json"
  exit 0
fi

echo "unexpected gh call: $*" >&2
exit 1
BASH
chmod +x "${TMPDIR}/bin/gh"

# Control the external clock and sleep commands so real cooldowns can be tested
# without waiting minutes or replacing any production script functions.
cat > "${TMPDIR}/bin/date" <<'BASH'
#!/usr/bin/env bash
set -euo pipefail
[ "$*" = '+%s' ]
cat "$CLOCK_FILE"
BASH
cat > "${TMPDIR}/bin/sleep" <<'BASH'
#!/usr/bin/env bash
set -euo pipefail
now=$(cat "$CLOCK_FILE")
echo "$((now + $1))" >"$CLOCK_FILE"
printf '%s\n' "$1" >>"$SLEEP_LOG"
BASH
chmod +x "${TMPDIR}/bin/date" "${TMPDIR}/bin/sleep"
export CLOCK_FILE="${TMPDIR}/clock" SLEEP_LOG="${TMPDIR}/sleep.log"
echo 1000 >"$CLOCK_FILE"

out=$(PATH="${TMPDIR}/bin:${PATH}" \
  GH_ARGS_LOG="${TMPDIR}/gh-args.log" \
  FAKE_MANIFEST="${TMPDIR}/manifest.json" \
  EXPECTED_ARTIFACT_NAME=runner-image-manifest-aarch64-unknown-linux-musl-build-sha-pr-123 \
  GITHUB_REPOSITORY=example/runner-images \
  REPO=example/ignored \
  HEAD_SHA=build-sha \
  LOOKUP_SHA=head-sha \
  JOB_REF=pr-123 \
  METAL_HOSTS=dev-1 \
  TARGET=aarch64-unknown-linux-musl \
  PROFILE=vm0/default \
  OUTPUT_DIR="${TMPDIR}/out" \
  POLL_SECONDS=0 \
  "$WAIT")

grep -q -- 'api repos/example/runner-images/actions/artifacts?name=runner-image-manifest-aarch64-unknown-linux-musl-build-sha-pr-123&per_page=100 --include' "${TMPDIR}/gh-args.log" || fail "expected artifact lookup by exact name in GITHUB_REPOSITORY"
if grep -q -- '/actions/workflows/' "${TMPDIR}/gh-args.log"; then
  fail "expected artifact-first path to skip producer lookup after artifact is found"
fi
grep -q -- 'run download 42 -n runner-image-manifest-aarch64-unknown-linux-musl-build-sha-pr-123' "${TMPDIR}/gh-args.log" || fail "expected artifact name to include target and HEAD_SHA"
grep -qxF 'producer-run-id=42' <<<"$out" || fail "expected producer-run-id output"
grep -qxF 'producer-run-url=https://github.com/example/runner-images/actions/runs/42' <<<"$out" || fail "expected artifact-first producer-run-url output"
grep -qxF 'bin-dir=/var/lib/vm0-runner/bin/pr-123' <<<"$out" || fail "expected manifest outputs"

: > "${TMPDIR}/gh-args.log"
out=$(PATH="${TMPDIR}/bin:${PATH}" \
  GH_ARGS_LOG="${TMPDIR}/gh-args.log" \
  FAKE_MANIFEST="${TMPDIR}/manifest-x86.json" \
  EXPECTED_ARTIFACT_NAME=runner-image-manifest-x86_64-unknown-linux-musl-build-sha-pr-123 \
  GITHUB_REPOSITORY='' \
  REPO=example/runner-images \
  HEAD_SHA=build-sha \
  LOOKUP_SHA=head-sha \
  JOB_REF=pr-123 \
  METAL_HOSTS=dev-1 \
  TARGET=x86_64-unknown-linux-musl \
  PROFILE=vm0/default \
  OUTPUT_DIR="${TMPDIR}/out-x86" \
  POLL_SECONDS=0 \
  "$WAIT")
grep -q -- 'api repos/example/runner-images/actions/artifacts?name=runner-image-manifest-x86_64-unknown-linux-musl-build-sha-pr-123&per_page=100 --include' "${TMPDIR}/gh-args.log" || fail "expected x86 artifact lookup by exact name in REPO"
grep -q -- 'run download 42 -n runner-image-manifest-x86_64-unknown-linux-musl-build-sha-pr-123' "${TMPDIR}/gh-args.log" || fail "expected x86 artifact download by exact name"
grep -qxF 'producer-run-id=42' <<<"$out" || fail "expected x86 producer-run-id output"

: > "${TMPDIR}/gh-args.log"
if PATH="${TMPDIR}/bin:${PATH}" \
  GH_ARGS_LOG="${TMPDIR}/gh-args.log" \
  FAKE_MANIFEST="${TMPDIR}/manifest.json" \
  GITHUB_REPOSITORY=example/runner-images \
  HEAD_SHA=build-sha \
  LOOKUP_SHA=head-sha \
  JOB_REF=pr-123 \
  METAL_HOSTS=dev-1 \
  TARGET=powerpc-unknown-linux-musl \
  PROFILE=vm0/default \
  OUTPUT_DIR="${TMPDIR}/unsupported-out" \
  POLL_SECONDS=0 \
  "$WAIT" >"${TMPDIR}/unsupported.out" 2>"${TMPDIR}/unsupported.err"; then
  fail "expected unsupported target to fail"
fi
[ ! -s "${TMPDIR}/gh-args.log" ] || fail "expected unsupported target to fail before gh calls"
grep -q -- 'unsupported runner image target: powerpc-unknown-linux-musl' "${TMPDIR}/unsupported.err" || fail "expected unsupported target message"

: > "${TMPDIR}/gh-args.log"
if PATH="${TMPDIR}/bin:${PATH}" \
  GH_ARGS_LOG="${TMPDIR}/gh-args.log" \
  FAKE_MODE=failed-run \
  EXPECTED_ARTIFACT_NAME=runner-image-manifest-aarch64-unknown-linux-musl-build-sha-pr-123 \
  GITHUB_REPOSITORY=example/runner-images \
  HEAD_SHA=build-sha \
  LOOKUP_SHA=head-sha \
  JOB_REF=pr-123 \
  METAL_HOSTS=dev-1 \
  TARGET=aarch64-unknown-linux-musl \
  PROFILE=vm0/default \
  OUTPUT_DIR="${TMPDIR}/failed-out" \
  POLL_SECONDS=0 \
  "$WAIT" >"${TMPDIR}/failed.out" 2>"${TMPDIR}/failed.err"; then
  fail "expected failed producer run without artifact to fail"
fi
grep -q -- '/actions/workflows/runner-image.yml/runs?head_sha=head-sha&per_page=20' "${TMPDIR}/gh-args.log" || fail "expected failed path to query producer run by LOOKUP_SHA"
grep -q -- 'runner image workflow completed with conclusion=failure' "${TMPDIR}/failed.err" || fail "expected producer failure message"

run_wait() {
  echo 1000 >"$CLOCK_FILE"
  : >"$SLEEP_LOG"
  : >"${TMPDIR}/gh-args.log"
  env PATH="${TMPDIR}/bin:${PATH}" \
    GH_ARGS_LOG="${TMPDIR}/gh-args.log" \
    FAKE_MANIFEST="${TMPDIR}/manifest.json" \
    EXPECTED_ARTIFACT_NAME=runner-image-manifest-aarch64-unknown-linux-musl-build-sha-pr-123 \
    GITHUB_REPOSITORY=example/runner-images HEAD_SHA=build-sha LOOKUP_SHA=head-sha JOB_REF=pr-123 \
    METAL_HOSTS=dev-1 TARGET=aarch64-unknown-linux-musl PROFILE=vm0/default \
    OUTPUT_DIR="${TMPDIR}/out" "$@" "$WAIT" >"${TMPDIR}/case.out" 2>"${TMPDIR}/case.err"
}

expect_success() {
  if ! run_wait "$@"; then
    cat "${TMPDIR}/case.err" >&2
    fail "expected successful manifest: $*"
  fi
  grep -qxF 'bin-dir=/var/lib/vm0-runner/bin/pr-123' "${TMPDIR}/case.out" || fail "expected validated manifest outputs"
}

expect_failure() {
  if run_wait "$@"; then fail "expected failure: $*"; fi
  if grep -q '^bin-dir=' "${TMPDIR}/case.out"; then fail "failed wait must not publish manifest outputs"; fi
}

expect_success FAKE_MODE=primary
[ "$(cat "$SLEEP_LOG")" = 7 ] || fail "expected primary quota reset plus boundary second"
grep -q '^1007 run download ' "${TMPDIR}/gh-args.log" || fail "expected download after primary reset"

expect_success FAKE_MODE=retry-after
[ "$(cat "$SLEEP_LOG")" = 12 ] || fail "expected later of Retry-After and quota reset"

expect_success FAKE_MODE=headerless
[ "$(paste -sd, "$SLEEP_LOG")" = '60,120,240,300' ] || fail "expected capped exponential cooldown beyond three responses"

expect_success FAKE_MODE=invalid-headers
[ "$(cat "$SLEEP_LOG")" = 60 ] || fail "expected cooldown for unusable headers"

expect_success FAKE_MODE=workflow-rate AVAILABLE_AT=1007
grep -q '^1007 api .*workflows/' "${TMPDIR}/gh-args.log" || fail "expected producer request after Retry-After"

expect_success FAKE_MODE=workflow-rate-failure AVAILABLE_AT=1007
grep -q '^1007 run download ' "${TMPDIR}/gh-args.log" || fail "expected artifact uploaded during status cooldown to take priority"

expect_success FAKE_MODE=download-rate
[ "$(cat "$SLEEP_LOG")" = 60 ] || fail "expected conservative download cooldown"

expect_success FAKE_MODE=transient
[ "$(paste -sd, "$SLEEP_LOG")" = '30,30' ] || fail "expected transient metadata recovery"

for mode in forbidden unauthorized beyond-deadline; do
  expect_failure FAKE_MODE="$mode"
  [ ! -s "$SLEEP_LOG" ] || fail "expected immediate permanent failure or unsatisfiable deadline"
  [ "$(wc -l <"${TMPDIR}/gh-args.log")" -eq 1 ] || fail "must not retry permanent failures or before quota reset"
done
grep -q 'cannot retry within runner image wait deadline' "${TMPDIR}/case.err" || fail "expected deadline diagnosis"

expect_failure FAKE_MODE=unavailable
[ "$(wc -l <"${TMPDIR}/gh-args.log")" -eq 3 ] || fail "expected bounded transient error attempts"

expect_failure FAKE_MODE=headerless TIMEOUT_SECONDS=100
[ "$(cat "$SLEEP_LOG")" = 60 ] || fail "must not shorten cooldown to fit deadline"

expect_failure FAKE_MODE=no-producer TIMEOUT_SECONDS=60
grep -q 'cannot retry within runner image wait deadline' "${TMPDIR}/case.err" || fail "expected bounded producer discovery"

expect_failure TIMEOUT_SECONDS=0
[ ! -s "${TMPDIR}/gh-args.log" ] || fail "must not start requests after deadline"

expect_failure FAKE_MODE=download-unavailable TIMEOUT_SECONDS=10
[ "$(cat "$SLEEP_LOG")" = 5 ] || fail "expected download retry budget bounded by deadline"

expect_success AVAILABLE_AT=1090
[ "$(grep -c '/actions/workflows/' "${TMPDIR}/gh-args.log")" -eq 2 ] || fail "expected fewer producer status requests"
grep -q '^1060 api .*workflows/' "${TMPDIR}/gh-args.log" || fail "expected producer refresh after 60 seconds"
grep -q '^1090 run download ' "${TMPDIR}/gh-args.log" || fail "expected artifact readiness between producer checks"

expect_failure FAKE_MODE=later-failure
grep -q 'workflow completed with conclusion=failure' "${TMPDIR}/case.err" || fail "expected refreshed producer failure"

expect_failure HEAD_SHA=wrong-sha EXPECTED_ARTIFACT_NAME=runner-image-manifest-aarch64-unknown-linux-musl-wrong-sha-pr-123
grep -q 'headSha mismatch' "${TMPDIR}/case.err" || fail "expected exact manifest identity validation"

cat > "${TMPDIR}/bin/sudo" <<'BASH'
#!/usr/bin/env bash
exec "$@"
BASH
cat > "${TMPDIR}/bin/ssh" <<'BASH'
#!/usr/bin/env bash
set -euo pipefail
if [ "${FAKE_SSH_FAIL:-0}" = "1" ]; then
  echo "ssh: connection closed" >&2
  exit 255
fi
remote=$1
shift
[ "$remote" = "ci@dev-1" ] || exit 1
[ "$1" = "bash" ] && [ "$2" = "-s" ] && [ "$3" = "--" ] || exit 1
shift 3
script_body=$(cat)
script_body=${script_body//\/var\/lib\/vm0-runner/${FAKE_HOST_ROOT}\/var\/lib\/vm0-runner}
bash -s -- "$@" <<<"$script_body"
BASH
chmod +x "${TMPDIR}/bin/sudo" "${TMPDIR}/bin/ssh"

HOST_ROOT="${TMPDIR}/host-dev-1"
IMAGE_DIR="${HOST_ROOT}/var/lib/vm0-runner/images/rootfs-1"
SNAP_DIR="${IMAGE_DIR}/snapshots/snapshot-1"
mkdir -p "$SNAP_DIR"

# Missing host image files fail without emitting manifest outputs and surface
# exact producer and consumer rerun commands.
expect_failure FAKE_HOST_ROOT="$HOST_ROOT" SELECTED_HOST=dev-1 METAL_USER=ci GITHUB_RUN_ID=888
grep -Fq '::error title=Missing runner image files on host::' "${TMPDIR}/case.err" || fail "expected missing host image annotation"
grep -Fq 'gh run rerun --job 901 --repo example/runner-images' "${TMPDIR}/case.err" || fail "expected targeted producer job rerun command"
grep -Fq 'gh run rerun 42 --repo example/runner-images' "${TMPDIR}/case.err" || fail "expected full producer run rerun command"
grep -Fq 'gh run rerun 888 --failed --repo example/runner-images' "${TMPDIR}/case.err" || fail "expected consumer failed-job rerun command"

# Transport errors during host inspection must not be misclassified as missing image files.
expect_failure FAKE_HOST_ROOT="$HOST_ROOT" FAKE_SSH_FAIL=1 SELECTED_HOST=dev-1 METAL_USER=ci GITHUB_RUN_ID=888
grep -Fq 'failed to inspect runner image files on dev-1' "${TMPDIR}/case.err" || fail "expected SSH inspection failure message"
if grep -Fq 'Missing runner image files on host' "${TMPDIR}/case.err"; then
  fail "SSH inspection failure must not report missing host image files"
fi

# Malformed SSH user values are rejected before invoking ssh.
expect_failure FAKE_HOST_ROOT="$HOST_ROOT" SELECTED_HOST=dev-1 METAL_USER=-oProxyCommand=bad GITHUB_RUN_ID=888
grep -Fq 'invalid runner host SSH destination' "${TMPDIR}/case.err" || fail "expected invalid SSH destination rejection"

# Restoring the missing host image files allows the consumer retry to succeed.
touch "${IMAGE_DIR}/rootfs.ext4" \
  "${SNAP_DIR}/.snapshot-complete" \
  "${SNAP_DIR}/snapshot.bin" \
  "${SNAP_DIR}/memory.bin" \
  "${SNAP_DIR}/cow.img" \
  "${SNAP_DIR}/cow.img.bitmap"
expect_success FAKE_HOST_ROOT="$HOST_ROOT" SELECTED_HOST=dev-1 METAL_USER=ci GITHUB_RUN_ID=888
grep -qxF 'selected-rootfs-hash=rootfs-1' "${TMPDIR}/case.out" || fail "expected restored host check to emit selected-rootfs-hash"
grep -qxF 'selected-snapshot-hash=snapshot-1' "${TMPDIR}/case.out" || fail "expected restored host check to emit selected-snapshot-hash"

# A partial snapshot (missing memory.bin) is still rejected before outputs are emitted.
rm -f "${SNAP_DIR}/memory.bin"
expect_failure FAKE_HOST_ROOT="$HOST_ROOT" FAKE_JOB_LOOKUP=fail SELECTED_HOST=dev-1 METAL_USER=ci GITHUB_RUN_ID=888
grep -Fq 'snapshot memory (' "${TMPDIR}/case.err" || fail "expected missing snapshot memory diagnostic"
grep -Fq 'Run URL:  https://github.com/example/runner-images/actions/runs/42' "${TMPDIR}/case.err" || fail "expected producer run URL fallback when job lookup fails"

echo "wait-runner-image-test: ok"
