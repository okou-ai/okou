#!/usr/bin/env bats

load "../../helpers/setup"

submit_ephemeral_task() {
    local task_id=$1 request=$2
    local identity runner_id generation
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
    ' <<<"$RUNNER_RECEIPT") || return 1
    IFS=$'\t' read -r runner_id generation <<<"$identity"

    # Other shards share this Runner. HTTP 429 confirms rejection before admission.
    deadline=$((SECONDS + 40))
    while true; do
      if ! response=$(
        printf 'Authorization: Bearer vm0_official_%s\n' "$OFFICIAL_RUNNER_SECRET" |
          curl --disable --silent --show-error --connect-timeout 10 --max-time 90 \
            --header @- --header "X-Okou-Runner-Heartbeat-Generation: $generation" \
            --json "$request" --write-out '\n%{http_code}' \
            "https://${SELECTED_HOST}/runners/${runner_id}/control/ephemeral-tasks"
      ); then
        fail "Transport failed for ephemeral task $task_id"
        return 1
      fi
      http_status=${response##*$'\n'}
      if [[ "$http_status" != 429 ]] || (( SECONDS >= deadline )); then
        break
      fi
      sleep 2
    done
    if [[ "$http_status" != 200 ]]; then
      fail "Ephemeral task $task_id returned HTTP $http_status"
      return 1
    fi
    printf '%s\n' "${response%$'\n'*}"
}

@test "preview runner executes an ephemeral task and returns its captured output" {
    local task_id encoded_input guest_command request response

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
    response=$(submit_ephemeral_task "$task_id" "$request")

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
    ' <<<"$response" >/dev/null
}

@test "preview runner applies ephemeral HTTPS egress rules and reports allowed and denied requests" {
    local host=postman-echo.com
    local task_id injected_value guest_command request response

    task_id=$(cat /proc/sys/kernel/random/uuid)
    # Postman Echo reflects both test headers. The injected marker is synthetic
    # and is sent only to Runner policy, outside the Guest workload.
    injected_value="proxy-$(cat /proc/sys/kernel/random/uuid)"
    guest_command=$(cat <<'SH'
probe() {
    reply=$(curl --disable --silent --show-error --http1.1 --max-time 6 \
      --cacert "${SSL_CERT_FILE:?Guest CA bundle is required}" \
      --header "X-Okou-E2E-Rewrite: guest-value" \
      --header "X-Okou-E2E-Strip: strip-me" \
      --write-out '\n%{http_code}' "$@")
    printf '%s\n' "$reply" | jq -cs '{
      status: .[1],
      headers: (.[0].headers // {} | with_entries(
        .key |= ascii_downcase | select(.key == "x-okou-e2e-rewrite" or .key == "x-okou-e2e-strip")
      )),
      error: .[0].error
    }'
}

origin=$1
probe "$origin/get"
probe "$origin/headers"
# Keep TLS on the allowed host so each miss reaches the HTTP rule check.
probe "$origin/status/200"
probe --request POST "$origin/headers"
SH
)
    request=$(jq -nc --arg id "$task_id" --arg host "$host" \
      --arg injected "$injected_value" --arg command "$guest_command" '
      def get_rule($path): {scheme: "https", host: $host, port: 443, methods: ["GET"], pathPrefixes: [$path]};
      {
        taskId: $id,
        limits: {timeoutMs: 30000},
        workload: {argv: ["/bin/sh", "-ec", $command, "egress-probes", "https://" + $host]},
        egress: {rules: [
          get_rule("/get"),
          get_rule("/headers") + {
            injectHeaders: {"x-okou-e2e-rewrite": $injected},
            stripHeaders: ["x-okou-e2e-strip"]
          }
        ]}
      }')
    response=$(submit_ephemeral_task "$task_id" "$request")

    jq -e --arg id "$task_id" --arg host "$host" --arg injected "$injected_value" '
      if .taskId != $id or .status != "completed" or .exitCode != 0 or .stdoutTruncated != false then
        error("Guest HTTPS probes failed: status=\(.status), exitCode=\(.exitCode), stderr=\(.stderr | @json)")
      else . end |
      (.stdout | split("\n") | map(select(length > 0) | fromjson)) as $probes |
      if ($probes | length) != 4 then
        error("Expected four Guest HTTPS probe results")
      elif [$probes[0].status, $probes[1].status] != [200, 200] then
        error("Unexpected upstream HTTP statuses: \([$probes[0].status, $probes[1].status])")
      elif $probes[0].headers != {"x-okou-e2e-rewrite": "guest-value", "x-okou-e2e-strip": "strip-me"} then
        error("The pass-through request did not echo both Guest headers")
      elif $probes[1].headers != {"x-okou-e2e-rewrite": $injected} then
        error("Upstream did not receive the overwritten header with the stripped header absent")
      elif ($probes[2:] | map({status, error})) != [
        {status: 403, error: "ephemeral_denied"}, {status: 403, error: "ephemeral_denied"}
      ] then
        error("Guest path and method misses must receive proxy 403 responses: \($probes[2:] | map({status, error}))")
      elif .egress != {
        requests: [
          {host: $host, method: "GET", path: "/get", status: $probes[0].status},
          {host: $host, method: "GET", path: "/headers", status: $probes[1].status}
        ],
        requestsTruncated: false,
        deniedCount: 2
      } then
        error("Unexpected Runner egress summary: \(.egress)")
      else true end
    ' <<<"$response" >/dev/null
}

@test "preview runner enforces exactPaths ephemeral egress rules without prefix matching" {
    local host=postman-echo.com
    local task_id guest_command request response

    task_id=$(cat /proc/sys/kernel/random/uuid)
    guest_command=$(cat <<'SH'
probe() {
    reply=$(curl --disable --silent --show-error --http1.1 --max-time 6 \
      --cacert "${SSL_CERT_FILE:?Guest CA bundle is required}" \
      --write-out '\n%{http_code}' "$@")
    printf '%s\n' "$reply" | jq -cs '{status: .[1], error: (.[0].error // null)}'
}

origin=$1
probe "$origin/get?exact=1"
probe "$origin/get/child"
probe "$origin/get:child"
SH
)
    request=$(jq -nc --arg id "$task_id" --arg host "$host" --arg command "$guest_command" '{
      taskId: $id,
      limits: {timeoutMs: 30000},
      workload: {argv: ["/bin/sh", "-ec", $command, "exact-path-probes", "https://" + $host]},
      egress: {rules: [{
        scheme: "https",
        host: $host,
        port: 443,
        methods: ["GET"],
        exactPaths: ["/get"]
      }]}
    }')
    response=$(submit_ephemeral_task "$task_id" "$request")

    jq -e --arg id "$task_id" --arg host "$host" '
      if .taskId != $id or .status != "completed" or .exitCode != 0 or .stdoutTruncated != false then
        error("Guest exact-path probes failed: status=\(.status), exitCode=\(.exitCode), stderr=\(.stderr | @json)")
      else . end |
      (.stdout | split("\n") | map(select(length > 0) | fromjson)) as $probes |
      if ($probes | length) != 3 then
        error("Expected three exact-path probe results")
      elif $probes[0].status != 200 then
        error("Exact path /get should have succeeded, got: \($probes[0])")
      elif ($probes[1:] | map({status, error})) != [
        {status: 403, error: "ephemeral_denied"},
        {status: 403, error: "ephemeral_denied"}
      ] then
        error("Subpath and colon-suffixed paths must be denied by exactPaths: \($probes[1:])")
      elif .egress != {
        requests: [{host: $host, method: "GET", path: "/get", status: 200}],
        requestsTruncated: false,
        deniedCount: 2
      } then
        error("Unexpected Runner exact-path egress summary: \(.egress)")
      else true end
    ' <<<"$response" >/dev/null
}

@test "preview runner executes guest-agent subscription-usage codex inside an ephemeral task" {
    local task_id request response

    task_id=$(cat /proc/sys/kernel/random/uuid)
    request=$(jq -nc --arg id "$task_id" '{
      taskId: $id,
      limits: {timeoutMs: 18000},
      workload: {
        argv: [
          "/usr/local/bin/guest-agent",
          "subscription-usage",
          "codex",
          "--account-id",
          "acct-preview-e2e",
          "--exclude-reset-credit-details",
          "--timeout-ms",
          "10000"
        ]
      },
      egress: {rules: []},
      capture: {stdoutMaxBytes: 65536, stderrMaxBytes: 4096}
    }')
    response=$(submit_ephemeral_task "$task_id" "$request")

    jq -e --arg id "$task_id" '
      if .taskId != $id or .status != "completed" or .exitCode != 1 or
        .stdoutTruncated != false or .stderrTruncated != false then
        error("Unexpected ephemeral task envelope for guest-agent probe: status=\(.status), exitCode=\(.exitCode)")
      elif .egress == null or .egress.requests != [] or .egress.requestsTruncated != false then
        error("Unexpected egress summary when egress rules are empty: \(.egress)")
      else . end |
      (.stdout | fromjson) as $guest |
      if ($guest | keys | sort) != ["failure", "provider", "snapshot", "status"] then
        error("Guest subscription-usage JSON keys must match strict contract without schemaVersion: \($guest | keys)")
      elif $guest.provider != "codex" or $guest.status != "error" or $guest.snapshot != null then
        error("Expected classified error envelope from blocked preview probe: \($guest)")
      elif ($guest.failure.code | type) != "string" or ($guest.failure.code | length) == 0 then
        error("Expected non-empty failure code: \($guest.failure)")
      else true end
    ' <<<"$response" >/dev/null
}
