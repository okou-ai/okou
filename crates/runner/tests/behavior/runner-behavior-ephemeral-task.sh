#!/usr/bin/env bash
set -euo pipefail

# Run one native task on the preview Runner before the E2E shards start.
# The deployment receipt identifies the Runner process that passed readiness.
: "${RUNNER_RECEIPT:?preview Runner deployment receipt is required}"
: "${SELECTED_HOST:?selected preview Runner host is required}"
: "${OFFICIAL_RUNNER_SECRET:?Runner service credential is required}"

identity=$(jq -er --arg host "$SELECTED_HOST" '
  select(.host == $host and (.host | test("^[a-z0-9][a-z0-9.-]*$"))) |
  select(.runnerId | test("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")) |
  select(.heartbeatGeneration | type == "number" and . > 0 and
    . <= 9007199254740991 and . == floor) |
  [.runnerId, .heartbeatGeneration] | @tsv
' <<<"$RUNNER_RECEIPT")
IFS=$'\t' read -r runner_id generation <<<"$identity"

task_id=$(cat /proc/sys/kernel/random/uuid)
encoded_input=$(printf '%s' "$task_id" | base64)
guest_command='cp input.txt output.txt
cat output.txt
printf "%s" "ephemeral smoke stderr" >&2'
request=$(jq -nc --arg id "$task_id" --arg input "$encoded_input" --arg command "$guest_command" '{
  taskId: $id,
  limits: {timeoutMs: 10000},
  workload: {
    argv: ["/bin/sh", "-ec", $command],
    files: [{path: "input.txt", contentBase64: $input, mode: 384}]
  },
  capture: {files: ["output.txt"]}
}')

# Pass the service credential on stdin and submit the task only once.
response=$(
  printf 'Authorization: Bearer vm0_official_%s\n' "$OFFICIAL_RUNNER_SECRET" |
    curl --disable --silent --show-error --connect-timeout 10 --max-time 90 \
      --header @- --header "X-Okou-Runner-Heartbeat-Generation: $generation" \
      --json "$request" --write-out '\n%{http_code}' \
      "https://${SELECTED_HOST}/runners/${runner_id}/control/ephemeral-tasks"
)
status=${response##*$'\n'}
if [[ "$status" != 200 ]]; then
  echo "Ephemeral task $task_id returned HTTP $status" >&2
  exit 1
fi

jq -e --arg id "$task_id" --arg input "$encoded_input" '
  if .taskId != $id or .status != "completed" or .exitCode != 0 then
    error("Runner did not complete the submitted ephemeral task")
  elif .stdout != $id or .stderr != "ephemeral smoke stderr" or
    .stdoutTruncated != false or .stderrTruncated != false then
    error("Guest output did not match the ephemeral workload")
  elif .files != [{path: "output.txt", contentBase64: $input, truncated: false}] then
    error("Guest captured file did not match the supplied input")
  elif .egress != {requests: [], requestsTruncated: false, deniedCount: 0} then
    error("Runner did not return the proxy unregister summary")
  else true end
' <<<"${response%$'\n'*}" >/dev/null

echo "Ephemeral task $task_id completed with Guest output, captured file and proxy unregister receipt"
