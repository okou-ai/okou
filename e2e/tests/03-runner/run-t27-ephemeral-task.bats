#!/usr/bin/env bats

load "../../helpers/setup"

@test "preview runner executes an ephemeral task and returns its captured output" {
    local identity runner_id generation task_id encoded_input guest_command request
    local response http_status deadline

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

    # Other shards share this Runner. HTTP 429 confirms rejection before admission.
    deadline=$((SECONDS + 40))
    while true; do
      response=$(
        printf 'Authorization: Bearer vm0_official_%s\n' "$OFFICIAL_RUNNER_SECRET" |
          curl --disable --silent --show-error --connect-timeout 10 --max-time 90 \
            --header @- --header "X-Okou-Runner-Heartbeat-Generation: $generation" \
            --json "$request" --write-out '\n%{http_code}' \
            "https://${SELECTED_HOST}/runners/${runner_id}/control/ephemeral-tasks"
      ) || fail "Transport failed for ephemeral task $task_id"
      http_status=${response##*$'\n'}
      if [[ "$http_status" != 429 ]] || (( SECONDS >= deadline )); then
        break
      fi
      sleep 2
    done
    [[ "$http_status" == 200 ]] || fail "Ephemeral task $task_id returned HTTP $http_status"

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
}
