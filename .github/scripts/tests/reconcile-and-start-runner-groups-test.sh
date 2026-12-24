#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
script="${repo_root}/.github/scripts/runner/reconcile-and-start-runner-groups.sh"
tmp_dir=$(mktemp -d)
trap 'rm -rf "$tmp_dir"' EXIT
mkdir -p "${tmp_dir}/bin"

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

cat >"${tmp_dir}/bin/ssh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

if [ "${1:-}" = "-n" ]; then
  shift
fi
host=${1#*@}
shift
case "$host" in
  arm-1) arch=aarch64; target=aarch64-unknown-linux-musl ;;
  x86-1|x86-2) arch=x86_64; target=x86_64-unknown-linux-musl ;;
  *) echo "unexpected SSH host: $host" >&2; exit 1 ;;
esac

if [ "$*" = "uname -m" ]; then
  echo "$arch"
  exit 0
fi
if [ "$*" = "bash -s -- $BIN_DIR $BIN_DIR" ]; then
  cat >/dev/null
  if [ "${MOCK_RECOVERY:-false}" = true ]; then
    if [ -f "${MOCK_REMOTE_ROOT}/${host}/bin/runner" ]; then
      sha256sum "${MOCK_REMOTE_ROOT}/${host}/bin/runner" | awk '{print $1}'
    else
      echo missing
    fi
    exit 0
  fi
  jq -r --arg target "$target" '.[$target]' <<<"$RUNNER_SHA_MAP"
  exit 0
fi
if [ "$*" = "bash -s -- $RUNNER_DIR" ]; then
  bash -s -- "${MOCK_REMOTE_ROOT}/${host}"
  exit 0
fi
if [ "$1" = "bash" ] && [ "$2" = "-s" ] && [ "$3" = "--" ] && [ "$#" -eq 5 ]; then
  if [ "${MOCK_FAILURE:-none}" = inspect-ssh ]; then
    echo "ssh: connection reset" >&2
    exit 255
  fi
  shift 3
  script_body=$(cat)
  script_body=${script_body//\/var\/lib\/vm0-runner/${MOCK_REMOTE_ROOT}\/${host}\/var\/lib\/vm0-runner}
  bash -s -- "$@" <<<"$script_body"
  exit 0
fi
if [[ "$*" == "bash -s -- ${BIN_DIR}/runner.recovery."* ]]; then
  shift 3
  mapped_args=()
  for arg in "$@"; do
    mapped_args+=("${arg//"$BIN_DIR"/"${MOCK_REMOTE_ROOT}/${host}/bin"}")
  done
  bash -s -- "${mapped_args[@]}"
  exit 0
fi
if [ "$*" = "sudo mkdir -p -- $BIN_DIR" ]; then
  mkdir -p "${MOCK_REMOTE_ROOT}/${host}/bin"
  exit 0
fi
if [[ "$*" == "sudo install -m 755 /dev/stdin ${BIN_DIR}/runner.recovery."* ]]; then
  destination=${*: -1}
  install -m 755 /proc/self/fd/0 "${MOCK_REMOTE_ROOT}/${host}/bin/${destination##*/}"
  exit 0
fi

printf '%s\t%s\n' "$host" "$*" >>"$MOCK_SERVICE_LOG"
service_name=$(printf '%s\n' "$*" | sed -n "s/.*--name ['\"]*\\([a-z0-9-]*\\).*/\\1/p")
case "$*" in
  "test -x ${BIN_DIR}/runner") ;;
  "sudo ${BIN_DIR}/runner config "*)
    if [ "${MOCK_FAILURE:-none}" = config-missing-snapshot ]; then
      echo "error: config error: profile vm0/default snapshot is incomplete: snapshot complete marker is invalid" >&2
      exit 1
    fi
    printf '%s\n' "$*" >"${MOCK_REMOTE_ROOT}/${host}/config"
    ;;
  "sudo ${BIN_DIR}/runner service stop "*)
    if [ "${MOCK_FAILURE:-none}" = retire ] && [ "$host" = x86-2 ]; then
      exit 1
    fi
    rm -f "${MOCK_REMOTE_ROOT}/${host}/${service_name}"
    ;;
  "sudo rm -f ${RUNNER_DIR}/status.json") ;;
  "sudo ${BIN_DIR}/runner service start "*)
    if [[ "$*" == *" --env-from-stdin" ]]; then
      [[ "$(cat)" == $'AXIOM_TOKEN_SESSIONS=fixture-session=token\nAXIOM_TOKEN_TELEMETRY=fixture-telemetry=token\nAXIOM_DATASET_SUFFIX=dev' ]] || exit 1
      [[ "$RUNNER_SERVICE_REF" == staging ]] || exit 1
    elif [[ "$RUNNER_SERVICE_REF" == staging ]]; then
      exit 1
    fi
    printf '%s\n' "$*" >"${MOCK_REMOTE_ROOT}/${host}/${service_name}"
    printf '550e8400-e29b-41d4-a716-446655440000\n' >"${MOCK_REMOTE_ROOT}/${host}/runner_id"
    printf '7\n' >"${MOCK_REMOTE_ROOT}/${host}/heartbeat_generation"
    if [ "${MOCK_FAILURE:-none}" = identity ]; then
      printf 'invalid\n' >"${MOCK_REMOTE_ROOT}/${host}/heartbeat_generation"
    fi
    ;;
  "sudo ${BIN_DIR}/runner service wait-running "*)
    [[ "$*" == *" --check-health" ]] || exit 1
    if [ "${MOCK_FAILURE:-none}" = health ]; then
      exit 1
    fi
    if [ "${MOCK_FAILURE:-none}" = cancel ]; then
      kill -TERM "$MOCK_DEPLOY_PID"
      exit 0
    fi
    echo 35
    ;;
  *) echo "unexpected SSH command: $*" >&2; exit 1 ;;
esac
SH
chmod +x "${tmp_dir}/bin/ssh"
cat >"${tmp_dir}/bin/sudo" <<'SH'
#!/usr/bin/env bash
exec "$@"
SH
chmod +x "${tmp_dir}/bin/sudo"

cat >"${tmp_dir}/bin/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [ "${1:-}" = "api" ] && [[ "${2:-}" == "repos/okou-ai/okou/actions/runs/42/jobs"* ]]; then
  cat <<'JSON'
{"jobs":[
  {"id":9900,"name":"Runner image (arm64) / Build runner image (arm64)","html_url":"https://github.com/okou-ai/okou/actions/runs/42/job/9900"},
  {"id":9901,"name":"Runner image (x86_64) / Build runner image (x86_64)","html_url":"https://github.com/okou-ai/okou/actions/runs/42/job/9901"}
]}
JSON
  exit 0
fi
echo "unexpected gh command: $*" >&2
exit 1
SH
chmod +x "${tmp_dir}/bin/gh"

cat >"${tmp_dir}/bin/curl" <<'PYTHON'
#!/usr/bin/env python3
import io, json, os, pathlib, sys, urllib.parse, zipfile
args = sys.argv[1:]; url = urllib.parse.urlsplit(args[-1])
assert url.hostname == 'api.github.com' and 'Authorization: Bearer fixture-token' in sys.stdin.read()
output = pathlib.Path(args[args.index('--output')+1]); headers = pathlib.Path(args[args.index('--dump-header')+1])
headers.write_text('HTTP/2 200\r\n')
if url.path.endswith('/actions/artifacts'):
    name = urllib.parse.parse_qs(url.query)['name'][0]
    artifact = 120 if 'aarch64' in name else 121
    output.write_text(json.dumps({'artifacts':[{'id':artifact,'name':name,'expired':False,'size_in_bytes':1000,
      'created_at':'2026-09-11T00:00:00Z','workflow_run':{'id':20}}]}))
elif url.path.endswith('/zip'):
    artifact = int(url.path.split('/')[-2]); assert artifact in (120,121)
    target = 'aarch64-unknown-linux-musl' if artifact == 120 else 'x86_64-unknown-linux-musl'
    manifests = list(pathlib.Path(os.environ['MOCK_CACHE_ROOT']).glob('runner-binary-asset-'+target+'-*.json'))
    assert len(manifests) == 1
    archive = io.BytesIO()
    with zipfile.ZipFile(archive,'w') as zipped: zipped.writestr('manifest.json',manifests[0].read_bytes())
    output.write_bytes(archive.getvalue())
else: raise AssertionError('unexpected external GitHub endpoint')
print('200',end='')
PYTHON
cat >"${tmp_dir}/bin/aws" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[ "$1" = s3api ] || exit 2
case "$2" in
  head-object) printf '{}\n' ;;
  get-object) cp "${MOCK_CACHE_ROOT}/cached-runner.zst" "${*: -1}" ;;
  *) exit 2 ;;
esac
SH
chmod +x "${tmp_dir}/bin/curl" "${tmp_dir}/bin/aws"

printf '#!/usr/bin/env bash\nprintf "cached runner fixture\\n"\n' >"${tmp_dir}/cached-runner"
zstd -q -3 -o "${tmp_dir}/cached-runner.zst" "${tmp_dir}/cached-runner"
cached_sha=$(sha256sum "${tmp_dir}/cached-runner" | awk '{print $1}')
guests=$(jq -c --arg sha "$cached_sha" \
  'map({key: .binary, value: $sha}) | from_entries' \
  "${repo_root}/crates/runner/guest-binaries.json")
for target in aarch64-unknown-linux-musl x86_64-unknown-linux-musl; do
  digest_output=$("${repo_root}/.github/scripts/runner/runner-binary-build/digest.sh" "$target")
  digest=$(sed -n 's/^binary-input-digest=//p' <<<"$digest_output")
  toolchain=$(sed -n 's/^toolchain-image=//p' <<<"$digest_output")
  jq -n --arg target "$target" --arg digest "$digest" \
    --arg sha "$cached_sha" --arg toolchain "$toolchain" \
    --argjson guests "$guests" '{
      schemaVersion: 1, target: $target, binaryInputDigest: $digest,
      toolchainImage: $toolchain, guests: $guests,
      object: {key: ("runner-binaries/" + $target + "/" + $sha + ".zst")}
    }' >"${tmp_dir}/runner-binary-asset-${target}-${digest}.json"
done

cat >"${tmp_dir}/run-deployment" <<'SH'
#!/usr/bin/env bash
export MOCK_DEPLOY_PID=$$
exec bash "$@"
SH

run_case() {
  local case_name=$1 job_ref=$2 selected_host=$3 selected_index=$4 failure=$5 recovery=${6:-false}
  local case_dir="${tmp_dir}/${case_name}"
  local runner_sha_map='{"aarch64-unknown-linux-musl":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","x86_64-unknown-linux-musl":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}'
  if [ "$recovery" = true ]; then
    runner_sha_map=$(jq -c --arg sha "$cached_sha" 'map_values($sha)' <<<"$runner_sha_map")
  fi
  local service_ref=$job_ref
  local axiom_sessions_token=
  local axiom_telemetry_token=
  if [[ "$job_ref" == staging-* ]]; then
    service_ref=staging
    axiom_sessions_token=fixture-session=token
    axiom_telemetry_token=fixture-telemetry=token
  fi
  local host host_index=0 rootfs_hash snapshot_hash
  local rootfs_map='{"arm-1":"rootfs-arm","x86-1":"rootfs-x86-1","x86-2":"rootfs-x86-2"}'
  local snapshot_map='{"arm-1":"snapshot-arm","x86-1":"snapshot-x86-1","x86-2":"snapshot-x86-2"}'
  local producer_run_map='{"arm-1":{"runId":"42","runUrl":"https://github.com/okou-ai/okou/actions/runs/42","target":"aarch64-unknown-linux-musl"},"x86-1":{"runId":"42","runUrl":"https://github.com/okou-ai/okou/actions/runs/42","target":"x86_64-unknown-linux-musl"},"x86-2":{"runId":"42","runUrl":"https://github.com/okou-ai/okou/actions/runs/42","target":"x86_64-unknown-linux-musl"}}'
  if [ ! -d "$case_dir" ]; then
    for host in arm-1 x86-1 x86-2; do
      host_index=$((host_index + 1))
      mkdir -p "${case_dir}/${host}"
      printf 'existing-service\n' >"${case_dir}/${host}/${service_ref}-${host_index}"
      printf 'unrelated-service\n' >"${case_dir}/${host}/pr-999-${host_index}"
      if [ "$recovery" = true ] && [ "$host" != x86-1 ]; then
        mkdir -p "${case_dir}/${host}/bin"
        cp "${tmp_dir}/cached-runner" "${case_dir}/${host}/bin/runner"
      fi
    done
  fi
  for host in arm-1 x86-1 x86-2; do
    rootfs_hash=$(jq -r --arg h "$host" '.[$h]' <<<"$rootfs_map")
    snapshot_hash=$(jq -r --arg h "$host" '.[$h]' <<<"$snapshot_map")
    local image_dir="${case_dir}/${host}/var/lib/vm0-runner/images/${rootfs_hash}"
    local snap_dir="${image_dir}/snapshots/${snapshot_hash}"
    if [ "$failure" = missing-image ] && [ "$host" = "$selected_host" ]; then
      rm -rf "$image_dir"
    else
      mkdir -p "$snap_dir"
      touch "${image_dir}/rootfs.ext4" \
        "${snap_dir}/.snapshot-complete" \
        "${snap_dir}/snapshot.bin" \
        "${snap_dir}/memory.bin" \
        "${snap_dir}/cow.img" \
        "${snap_dir}/cow.img.bitmap"
    fi
  done
  : >"${case_dir}/service.log"

  local status=0
  env \
    PATH="${tmp_dir}/bin:$PATH" \
    AWS_METAL_RUNNER_HOSTS=arm-1,x86-1,x86-2 \
    AXIOM_TOKEN_SESSIONS="$axiom_sessions_token" \
    AXIOM_TOKEN_TELEMETRY="$axiom_telemetry_token" \
    BIN_DIR="/var/lib/vm0-runner/bin/${job_ref}" \
    GITHUB_RUN_ID=777 \
    JOB_REF="$job_ref" \
    METAL_HOSTS=arm-1,x86-1,x86-2 \
    METAL_USER=ci \
    OFFICIAL_RUNNER_SECRET=test-secret \
    PRODUCER_RUN_MAP="$producer_run_map" \
    REPO=okou-ai/okou \
    GH_TOKEN=fixture-token \
    ROOTFS_HASH_MAP="$rootfs_map" \
    RUNNER_API_URL=https://api.example.test \
    RUNNER_DIR="/var/lib/vm0-runner/runners/${job_ref}" \
    RUNNER_GROUP="vm0/development-${service_ref}" \
    RUNNER_SERVICE_REF="$service_ref" \
    RUNNER_SHA_MAP="$runner_sha_map" \
    SNAPSHOT_HASH_MAP="$snapshot_map" \
    SELECTED_HOST="$selected_host" \
    VERCEL_BYPASS=test-bypass \
    AWS_ACCESS_KEY_ID=test-access \
    AWS_SECRET_ACCESS_KEY=test-secret \
    R2_ACCOUNT_ID=test-account \
    R2_BUCKET_NAME=test-bucket \
    MOCK_CACHE_ROOT="$tmp_dir" \
    MOCK_RECOVERY="$recovery" \
    MOCK_REMOTE_ROOT="$case_dir" \
    MOCK_SERVICE_LOG="${case_dir}/service.log" \
    MOCK_FAILURE="$failure" \
    GITHUB_OUTPUT="${case_dir}/github-output" \
    bash "${tmp_dir}/run-deployment" "$script" >"${case_dir}/output" 2>&1 || status=$?

  if [ "$failure" = placement ]; then
    [ "$status" -eq 2 ] || fail "${case_name}: invalid placement must fail"
    [ ! -s "${case_dir}/service.log" ] || fail "${case_name}: invalid placement touched services"
    [ ! -s "${case_dir}/github-output" ] || fail "${case_name}: invalid placement published a receipt"
    return
  fi
  if [ "$failure" = missing-image ] || [ "$failure" = inspect-ssh ]; then
    [ "$status" -eq 1 ] || fail "${case_name}: ${failure} must fail deployment with status 1"
    [ ! -s "${case_dir}/service.log" ] || fail "${case_name}: ${failure} must fail before stopping or starting services"
    [ ! -s "${case_dir}/github-output" ] || fail "${case_name}: ${failure} published a deployment receipt"
    host_index=0
    for host in arm-1 x86-1 x86-2; do
      host_index=$((host_index + 1))
      [ -f "${case_dir}/${host}/${service_ref}-${host_index}" ] ||
        fail "${case_name}: ${failure} retired existing service on ${host}"
    done
    if [ "$failure" = missing-image ]; then
      grep -Fq '::error title=Missing runner image files on host::' "${case_dir}/output" ||
        fail "${case_name}: missing host image error annotation absent"
      grep -Fq 'gh run rerun --job 9901 --repo okou-ai/okou' "${case_dir}/output" ||
        fail "${case_name}: missing targeted Runner Image job rerun command"
      grep -Fq 'gh run rerun 42 --repo okou-ai/okou' "${case_dir}/output" ||
        fail "${case_name}: missing full Runner Image run rerun command"
      grep -Fq 'gh run rerun 777 --failed --repo okou-ai/okou' "${case_dir}/output" ||
        fail "${case_name}: missing consumer failed-job rerun command"
    else
      grep -Fq "failed to inspect runner image files on ${selected_host}" "${case_dir}/output" ||
        fail "${case_name}: expected SSH inspection failure diagnostic"
      if grep -Fq 'Missing runner image files on host' "${case_dir}/output"; then
        fail "${case_name}: SSH inspection failure must not report missing host image files"
      fi
    fi
    return
  fi
  if [ "$failure" = config-missing-snapshot ]; then
    [ "$status" -ne 0 ] || fail "${case_name}: runner config snapshot failure must fail deployment"
    [ ! -f "${case_dir}/${selected_host}/${service_ref}-${selected_index}" ] ||
      fail "${case_name}: failed config left selected service running"
    [ ! -s "${case_dir}/github-output" ] || fail "${case_name}: failed config published a receipt"
    grep -Fq '::error title=Missing runner image files on host::' "${case_dir}/output" ||
      fail "${case_name}: runner config snapshot error must emit rerun guidance"
    grep -Fq 'gh run rerun --job 9901 --repo okou-ai/okou' "${case_dir}/output" ||
      fail "${case_name}: runner config snapshot error must name targeted producer job"
    return
  fi
  if [ "$failure" != none ]; then
    [ "$status" -ne 0 ] || fail "${case_name}: ${failure} failure must fail deployment"
    if [ "$failure" = cancel ]; then
      [ "$status" -eq 143 ] || fail "${case_name}: cancellation must preserve the signal exit code"
    fi
    [ ! -f "${case_dir}/${selected_host}/${service_ref}-${selected_index}" ] ||
      fail "${case_name}: failed start left the selected service running"
    [ ! -s "${case_dir}/github-output" ] ||
      fail "${case_name}: failed start published a deployment receipt"
  else
    if [ "$status" -ne 0 ]; then
      cat "${case_dir}/output" >&2
      fail "${case_name}: deployment failed"
    fi
    grep -Fq -- "--name ${service_ref}-${selected_index}" "${case_dir}/${selected_host}/${service_ref}-${selected_index}" ||
      fail "${case_name}: selected service lost its original inventory index"
    if grep -Fq -e 'fixture-session=token' -e 'fixture-telemetry=token' "${case_dir}/service.log" "${case_dir}/output"; then
      fail "${case_name}: Axiom token appeared in command arguments or output"
    fi
    grep -Fq -- "--hostname ${selected_host}" "${case_dir}/${selected_host}/config" ||
      fail "${case_name}: config does not use the selected host"
    receipt=$(sed -n 's/^runner-receipt=//p' "${case_dir}/github-output" | tail -n1)
    jq -e --arg host "$selected_host" --arg service "${service_ref}-${selected_index}" '
      .host == $host and .service == $service and
      .runnerId == "550e8400-e29b-41d4-a716-446655440000" and .heartbeatGeneration == 7
    ' <<<"$receipt" >/dev/null || fail "${case_name}: invalid deployment receipt"
    if [ "$recovery" = true ]; then
      cmp "${tmp_dir}/cached-runner" "${case_dir}/x86-1/bin/runner" ||
        fail "${case_name}: missing binary was not restored from the cache reference"
    fi
  fi

  [ "$(awk '!/runner service stop / {print $1}' "${case_dir}/service.log" | sort -u)" = "$selected_host" ] ||
    fail "${case_name}: start or readiness operations reached an unselected host"
  [ "$(grep -c 'runner service start ' "${case_dir}/service.log")" -eq 1 ] ||
    fail "${case_name}: deployment must start exactly one service"
  grep -Fq -- "service wait-running --name ${service_ref}-${selected_index}" "${case_dir}/service.log" ||
    fail "${case_name}: readiness must use the selected service identity"
  host_index=0
  for host in arm-1 x86-1 x86-2; do
    host_index=$((host_index + 1))
    [ "$(cat "${case_dir}/${host}/pr-999-${host_index}")" = unrelated-service ] ||
      fail "${case_name}: deployment changed another PR's service"
    [ "$host" = "$selected_host" ] && continue
    # Cancellation can interrupt retirement, but must roll back the new service.
    [ "$failure" = cancel ] && continue
    if [ "$failure" = retire ] && [ "$host" = x86-2 ]; then
      [ -f "${case_dir}/${host}/${service_ref}-${host_index}" ] ||
        fail "${case_name}: fixture did not retain the failed retirement"
    else
      [ ! -f "${case_dir}/${host}/${service_ref}-${host_index}" ] ||
        fail "${case_name}: unselected replica still serves the current namespace"
    fi
  done
}

# The supplied host is authoritative, even when it differs from the old local selection.
run_case explicit-placement pr-1 x86-2 3 none
run_case invalid-placement pr-1 missing-host 0 placement
run_case x86 pr-1 x86-1 2 none
run_case x86 pr-1 x86-1 2 none
run_case arm pr-2 arm-1 1 none
run_case recovered-binary pr-1 x86-1 2 none true
run_case failed-health-check pr-9 x86-2 3 health
run_case invalid-identity pr-9 x86-2 3 identity
run_case failed-retirement pr-1 x86-1 2 retire
run_case cancelled-start pr-9 x86-2 3 cancel
run_case missing-host-image pr-1 x86-1 2 missing-image
# Restoring the missing host image allows a retry of the same deployment to pass.
run_case missing-host-image pr-1 x86-1 2 none
run_case inspect-ssh-failure pr-1 x86-1 2 inspect-ssh
run_case config-incomplete-snapshot pr-1 x86-1 2 config-missing-snapshot
# A new staging image ref can select another host while service names stay fixed.
run_case staging staging-000000000000 arm-1 1 none
run_case staging staging-222222222222 x86-1 2 none

echo "reconcile-and-start-runner-groups-test: ok"
