#!/usr/bin/env bash
# Offline process-boundary tests for rollback-pipe-worker-production.sh and rollback-production.yml.
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
script="$script_dir/../release/rollback-pipe-worker-production.sh"
bash -n "$script"

python3 - "$repo_root/.github/workflows/rollback-production.yml" <<'PY'
from pathlib import Path
import sys
import yaml

rollback = yaml.safe_load(Path(sys.argv[1]).read_text())
inputs = rollback[True]["workflow_dispatch"]["inputs"]
assert "pipe-worker" in inputs["component"]["options"]
jobs = rollback["jobs"]
assert jobs["resolve-target"]["if"] == "inputs.component == 'api-runner'"
job = jobs["rollback-pipe-worker"]
assert job["if"] == "inputs.component == 'pipe-worker'"
assert job["needs"] == "queue-production-deploy"
assert job["environment"] == "production"
step = next(s for s in job["steps"] if s.get("id") == "pipe-worker-rollback")
assert step["run"] == "bash .github/scripts/release/rollback-pipe-worker-production.sh"
assert step["env"]["TARGET_COMMIT"] == "${{ inputs.target_commit }}"
assert step["env"]["CONFIRMED_COMPATIBLE"] == "${{ inputs.confirmed_compatible }}"
assert step["env"]["CLOUDFLARE_ACCOUNT_ID"] == "${{ vars.CF_ACCOUNT_ID }}"
assert step["env"]["CLOUDFLARE_API_TOKEN"] == "${{ secrets.CF_API_WORKER_DEPLOY_API_TOKEN }}"
PY

work_dir=$(mktemp -d)
trap 'rm -rf "$work_dir"' EXIT
mkdir "$work_dir/bin"
export PATH="$work_dir/bin:$PATH"
export TARGET_COMMIT=4444444444444444444444444444444444444444
export CONFIRMED_COMPATIBLE=yes
export CLOUDFLARE_ACCOUNT_ID=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
export CLOUDFLARE_API_TOKEN=private-pipe-fixture-token
export FIXTURE_DIR="$work_dir"

cat > "$work_dir/bin/curl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
method=GET
body=
while [ "$#" -gt 0 ]; do
  case "$1" in
    --request) method=$2; shift 2 ;;
    --data-binary) body=${2#@}; shift 2 ;;
    -H)
      if [[ "$2" == @* ]]; then
        header=${2#@}
        [ "$(stat -c %a "$header")" = 600 ]
        grep -Fqx "Authorization: Bearer $CLOUDFLARE_API_TOKEN" "$header"
        printf '%s\n' "$header" > "$FIXTURE_DIR/header-path"
      fi
      shift 2 ;;
    --connect-timeout|--max-time) shift 2 ;;
    -*) shift ;;
    *) url=$1; shift ;;
  esac
done
printf '%s %s\n' "$method" "$url" >> "$FIXTURE_DIR/requests"
base="https://api.cloudflare.com/client/v4/accounts/$CLOUDFLARE_ACCOUNT_ID/workers/scripts/okou-pipe-production"
case "$method $url" in
  "GET $base/versions?deployable=true")
    if [ "$SCENARIO" = inventory-failure ]; then exit 22; fi
    jq -n --arg sha "$TARGET_COMMIT" --arg scenario "$SCENARIO" '
      {success:true, result:{items:
        (if $scenario == "missing-version" then
          [{id:"22222222-2222-2222-2222-222222222222", number:1, annotations:{}}]
         else
          [{id:"33333333-3333-3333-3333-333333333333", number:2, annotations:{"workers/tag":$sha}}] +
          (if $scenario == "ambiguous-version" then
            [{id:"22222222-2222-2222-2222-222222222222", number:1, annotations:{"workers/tag":$sha}}]
           else [] end)
         end)}}
    ' ;;
  "POST $base/deployments")
    jq -e --arg sha "$TARGET_COMMIT" '
      .strategy == "percentage" and
      .versions == [{version_id:"33333333-3333-3333-3333-333333333333", percentage:100}] and
      .annotations["workers/message"] == ("Pipe Worker rollback to " + $sha)
    ' "$body" > /dev/null
    cp "$body" "$FIXTURE_DIR/deployed.json"
    if [ "$SCENARIO" = lost-write-response ]; then
      echo "$CLOUDFLARE_API_TOKEN" >&2
      exit 52
    fi
    printf '%s\n' '{"success":true,"result":{"id":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"}}' ;;
  "GET $base/deployments")
    jq -n --arg scenario "$SCENARIO" '
      {success:true,result:{deployments:[{id:"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        versions:(if $scenario == "readback-mismatch" then
          [{version_id:"33333333-3333-3333-3333-333333333333", percentage:50}]
         else [{version_id:"33333333-3333-3333-3333-333333333333", percentage:100}] end)}]}}
    ' ;;
  'GET https://pipe.okou.site/healthz')
    reads=$(grep -c '/healthz$' "$FIXTURE_DIR/requests")
    if [ "$SCENARIO" = unhealthy ] || { [ "$SCENARIO" = propagation ] && [ "$reads" -eq 1 ]; }; then
      printf 'degraded'
    else
      printf 'ok'
    fi ;;
  *) echo "Unhandled fixture request: $method $url" >&2; exit 1 ;;
esac
SH
cat > "$work_dir/bin/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$FIXTURE_DIR/sleeps"
SH
chmod +x "$work_dir/bin/"*

run_case() {
  export SCENARIO=$1
  local expected_status=$2
  export GITHUB_OUTPUT="$work_dir/outputs"
  export GITHUB_STEP_SUMMARY="$work_dir/summary"
  rm -f "$work_dir/"{requests,outputs,summary,deployed.json,sleeps,header-path}
  local status=0
  bash "$script" > "$work_dir/log" 2>&1 || status=$?
  if [ "$expected_status" = success ]; then
    [ "$status" -eq 0 ]
  else
    [ "$status" -ne 0 ]
    grep -Fq '::error::Pipe Worker rollback:' "$work_dir/log"
  fi
  grep -Fqx "status=$expected_status" "$GITHUB_OUTPUT"
  grep -Fq "Pipe Worker production rollback: $expected_status" "$GITHUB_STEP_SUMMARY"
  if grep -Fq "$CLOUDFLARE_API_TOKEN" "$work_dir/log" "$GITHUB_OUTPUT" "$GITHUB_STEP_SUMMARY"; then
    echo 'Fixture credential leaked' >&2
    exit 1
  fi
  if [ -e "$work_dir/header-path" ]; then
    local header
    header=$(< "$work_dir/header-path")
    [ ! -e "$header" ]
  fi
}

run_case propagation success
grep -Fqx 'version-id=33333333-3333-3333-3333-333333333333' "$GITHUB_OUTPUT"
[ "$(grep -c '^POST ' "$work_dir/requests")" -eq 1 ]
[ "$(grep -c '/healthz$' "$work_dir/requests")" -eq 2 ]
[ "$(wc -l < "$work_dir/sleeps")" -eq 1 ]

run_case missing-version missing-version
[ ! -e "$work_dir/deployed.json" ]
run_case ambiguous-version ambiguous-version
[ ! -e "$work_dir/deployed.json" ]
run_case inventory-failure failed
[ ! -e "$work_dir/deployed.json" ]
run_case lost-write-response uncertain
[ "$(grep -c '^POST ' "$work_dir/requests")" -eq 1 ]
run_case readback-mismatch failed
run_case unhealthy failed
[ "$(grep -c '/healthz$' "$work_dir/requests")" -eq 6 ]

CONFIRMED_COMPATIBLE=no run_case propagation failed
[ ! -e "$work_dir/requests" ]

echo 'Pipe Worker production rollback tests passed'
