#!/usr/bin/env bash

runner_api_token() {
    if [[ -z "${E2E_API_TOKEN:-}" ]]; then
        echo "E2E_API_TOKEN is required" >&2
        return 1
    fi
    printf '%s' "$E2E_API_TOKEN"
}

runner_api_url() {
    if [[ -z "${E2E_API_URL:-}" ]]; then
        echo "E2E_API_URL is required" >&2
        return 1
    fi
    printf '%s' "${E2E_API_URL%/}"
}

require_runner_api_credentials() {
    runner_api_token >/dev/null && runner_api_url >/dev/null
}

# Returns the Vercel log search for one host and path without a status term,
# so callers decide whether to narrow the search by response status.
_runner_api_vercel_logs_url_prefix() {
    local base="$1"
    local path="$2"
    local request_host request_path request_host_search request_path_search

    request_host="${base#*://}"
    request_host="${request_host%%/*}"
    request_path="${path%%\?*}"
    request_host_search="${request_host//%/%25}"
    request_host_search="${request_host_search//:/%3A}"
    request_path_search="${request_path//%/%25}"
    request_path_search="${request_path_search//\//%2F}"
    request_path_search="${request_path_search//:/%3A}"
    printf 'https://vercel.com/okou/vm0-api/logs?search=requestHost%%3A%s+requestPath%%3A%s' \
        "$request_host_search" "$request_path_search"
}

# The general helper retries only a plain GET: the API may already have applied
# a write whose response never arrived. Only reads can be repeated.
_runner_api_request_is_repeatable() {
    local arg
    for arg in "$@"; do
        case "$arg" in
            -X* | --request | --request=* | \
                -d* | --data | --data=* | --data-* | \
                -F* | --form | --form=* | \
                -T* | --upload-file | --upload-file=*)
                return 1
                ;;
        esac
    done
    return 0
}

runner_api_curl() {
    local max_attempts=1
    if _runner_api_request_is_repeatable "${@:2}"; then
        max_attempts=2
    fi
    local path="$1"
    shift

    local token base request_url diagnostic_url vercel_logs_url_prefix
    local vercel_logs_url_prefix_write_out vercel_log_write_out
    token="$(runner_api_token)" || return 1
    base="$(runner_api_url)" || return 1
    request_url="$base$path"
    diagnostic_url="${request_url%%\?*}"
    vercel_logs_url_prefix="$(_runner_api_vercel_logs_url_prefix \
        "$base" "$path")"
    vercel_logs_url_prefix_write_out="${vercel_logs_url_prefix//%/%%}"
    vercel_log_write_out="%{onerror}%{stderr}Vercel logs: ${vercel_logs_url_prefix_write_out}+status%%3A%{http_code}&timeline=past12Hours\n"

    local -a headers=(
        -H "Authorization: Bearer $token"
        -H "Content-Type: application/json"
    )
    if [[ -n "${VERCEL_AUTOMATION_BYPASS_SECRET:-}" ]]; then
        headers+=(
            -H "x-vercel-protection-bypass: $VERCEL_AUTOMATION_BYPASS_SECRET"
        )
    fi

    # Retry eligible timeouts, not served HTTP errors (curl status 22).
    # Buffer each attempt so a partial body is replaced, not concatenated.
    local timeout_status=28
    local connect_timeout=10 attempt_timeout=30
    if ((max_attempts > 1)); then
        connect_timeout=5
        attempt_timeout=5
    fi
    connect_timeout="${E2E_CURL_CONNECT_TIMEOUT_SECONDS:-$connect_timeout}"
    attempt_timeout="${E2E_CURL_MAX_TIME_SECONDS:-$attempt_timeout}"

    # Command substitution strips trailing newlines, so the exit status is
    # appended behind a marker and read back from the last occurrence. That
    # keeps the emitted response byte-for-byte identical to an unbuffered curl.
    local exit_marker=$'\nRUNNER_API_CURL_EXIT:'

    # Bats combines both streams in `$output`. Hold transient diagnostics until
    # the overall request fails so a recovered response remains machine-readable.
    local diagnostics_file
    diagnostics_file="$(mktemp "${BATS_TEST_TMPDIR:-/tmp}/runner-api-curl-stderr.XXXXXX")" || return

    local body="" curl_status=0 attempt
    for ((attempt = 1; attempt <= max_attempts; attempt += 1)); do
        body="$(
            curl --fail-with-body --silent --show-error \
                --write-out "$vercel_log_write_out" \
                --connect-timeout "$connect_timeout" \
                --max-time "$attempt_timeout" \
                "${headers[@]}" \
                "$@" \
                "$request_url" \
                2>>"$diagnostics_file"
            printf '%s%d' "$exit_marker" "$?"
        )"
        curl_status="${body##*"$exit_marker"}"
        body="${body%"$exit_marker"*}"

        if ((curl_status != timeout_status)) ||
            ((attempt == max_attempts)); then
            break
        fi
        printf 'runner_api_curl retrying %s after timeout (attempt %d of %d)\n' \
            "$diagnostic_url" "$attempt" "$max_attempts" >>"$diagnostics_file"
    done

    printf '%s' "$body"

    if ((curl_status != 0)); then
        cat "$diagnostics_file" >&2
        printf 'runner_api_curl failed: url=%s curl_status=%d\n' \
            "$diagnostic_url" "$curl_status" >&2
        if ((curl_status == timeout_status)); then
            # A timeout can occur before headers or during a partial response.
            # Search without status so late server completions remain visible.
            printf 'runner_api_curl timed out waiting for a complete response from %s with a %ss per-attempt deadline across %d attempt(s); the API may have answered after the client gave up: %s&timeline=past12Hours\n' \
                "$diagnostic_url" "$attempt_timeout" \
                "$attempt" "$vercel_logs_url_prefix" >&2
        fi
    fi
    rm -f "$diagnostics_file"
    return "$curl_status"
}

runner_chat_event_rows() {
    local thread_id="$1"
    local accumulated='[]'
    local since_seq_id=0
    local since_event_id=''
    local response rows row_count next_seq_id next_event_id request_path
    local page_number

    for ((page_number = 1; page_number <= 100; page_number += 1)); do
        request_path="/api/chat-threads/${thread_id}/event-rows?sinceSeqId=${since_seq_id}&limit=50"
        if ((since_seq_id > 0)); then
            request_path+="&sinceEventId=${since_event_id}"
        fi
        response="$(runner_api_curl \
            "$request_path" \
            -H "X-Chat-Event-Schema-Version: 7")" || return
        rows="$(jq -ce \
            '.rows | if type == "array" then . else error("invalid rows") end' \
            <<<"$response")" || {
            echo "Chat event rows returned an invalid page: $response" >&2
            return 1
        }
        accumulated="$(jq -cn \
            --argjson accumulated "$accumulated" \
            --argjson rows "$rows" \
            '$accumulated + $rows')" || return
        row_count="$(jq -r 'length' <<<"$rows")" || return
        if ((row_count < 50)); then
            jq -cn --argjson rows "$accumulated" '{rows: $rows}'
            return
        fi
        next_seq_id="$(jq -er \
            '.[-1].seqId | select(type == "number" and . >= 0)' \
            <<<"$rows")" || {
            echo "Chat event rows page is missing its final sequence ID: $response" >&2
            return 1
        }
        next_event_id="$(jq -er \
            '.[-1].id | select(type == "string" and length > 0)' \
            <<<"$rows")" || {
            echo "Chat event rows page is missing its final event ID: $response" >&2
            return 1
        }
        if ((next_seq_id <= since_seq_id)); then
            echo "Chat event rows cursor did not advance: $response" >&2
            return 1
        fi
        since_seq_id="$next_seq_id"
        since_event_id="$next_event_id"
    done

    echo "Chat event rows exceeded 100 pages for thread ${thread_id}" >&2
    return 1
}

_runner_uuid() {
    tr -d '\n' < /proc/sys/kernel/random/uuid
}

runner_chat_send() {
    local prompt="$1"
    local thread_id="$2"
    local selected_model="$3"
    local client_event_id="${4:-}"
    local capture_network_bodies="${5:-false}"
    local parts

    parts="$(jq -nc --arg prompt "$prompt" '[{type: "text", text: $prompt}]')"
    runner_chat_send_parts \
        "$prompt" \
        "$parts" \
        "$thread_id" \
        "$selected_model" \
        "$client_event_id" \
        "$capture_network_bodies"
}

# Sends one chat input and waits for the background pick to launch it. The send
# only enqueues the input; the launched run appears as an `input.prompt`
# that revokes the sent input and carries its `runId`.
# Prints the send response with that `runId` added.
runner_chat_send_parts() {
    local prompt="$1"
    local parts="$2"
    local thread_id="$3"
    local selected_model="$4"
    local client_event_id="${5:-}"
    local capture_network_bodies="${6:-false}"
    local send_response resolved_thread_id run_id

    if [[ -z "$client_event_id" ]]; then
        client_event_id="$(_runner_uuid)"
    fi
    send_response="$(_runner_chat_post_parts \
        "$prompt" \
        "$parts" \
        "$thread_id" \
        "$selected_model" \
        "$client_event_id" \
        "$capture_network_bodies")" || return 1
    resolved_thread_id="$(jq -er '.threadId | select(type == "string" and length > 0)' \
        <<< "$send_response")" || {
        echo "# Chat send response is missing its thread id: $send_response" >&2
        return 1
    }
    # Test teardown can recover the owned thread even when launch fails inside
    # a Bats run subshell. Thread deletion cancels any run attached to it.
    if [[ -z "$thread_id" && -n "${RUNNER_CHAT_THREAD_RECORD:-}" ]]; then
        printf '%s\n' "$resolved_thread_id" >"$RUNNER_CHAT_THREAD_RECORD" || return 1
    fi
    run_id="$(_runner_chat_wait_for_input_run \
        "$resolved_thread_id" \
        "$client_event_id")" || return 1
    _runner_record_run_thread "$run_id" "$resolved_thread_id"
    jq -c --arg runId "$run_id" '.runId = $runId' <<< "$send_response"
}

# Waits until the queued input `client_event_id` is launched into a run and
# prints that run's id. Fails as soon as the input is rejected instead.
_runner_chat_wait_for_input_run() {
    local thread_id="$1"
    local client_event_id="$2"
    local timeout="${3:-${RUNNER_CHAT_LAUNCH_TIMEOUT_SECONDS:-90}}"
    local interval="${RUNNER_CHAT_EVENT_POLL_INTERVAL_SECONDS:-2}"
    local start=$SECONDS
    local response="" rejection="" run_id=""

    while (( SECONDS - start < timeout )); do
        if response="$(runner_chat_event_rows "$thread_id" 2>&1)"; then
            if rejection="$(jq -ce --arg eventId "$client_event_id" '
                first(.rows[]?
                    | select(
                        .eventType == "input.rejected" and
                        .revokesEventId == $eventId
                    ))
            ' <<< "$response")"; then
                echo "# Chat input $client_event_id was rejected instead of starting a run: $rejection" >&2
                echo "# Chat events: $response" >&2
                return 1
            fi
            if run_id="$(jq -er --arg eventId "$client_event_id" '
                first(.rows[]?
                    | select(
                        .eventType == "input.prompt" and
                        .revokesEventId == $eventId
                    )
                    | .runId
                    | select(type == "string" and length > 0))
            ' <<< "$response")"; then
                printf '%s\n' "$run_id"
                return 0
            fi
        fi
        sleep "$interval"
    done

    echo "# Timed out (${timeout}s) waiting for chat input $client_event_id to start a run" >&2
    echo "# Last chat event response: $response" >&2
    return 1
}

# Posts one chat input and prints the raw send response without waiting for a
# run. `client_event_id` is required so callers can follow the input.
_runner_chat_post_parts() {
    local prompt="$1"
    local parts="$2"
    local thread_id="$3"
    local selected_model="$4"
    local client_event_id="$5"
    local capture_network_bodies="${6:-false}"
    local payload

    # Mock Codex probes select their model through the profile; explicit real
    # model probes pass a model directly rather than inheriting this default.
    # The selection `auto` is sent as `model: null`, the only Auto selection.
    if [[ -z "$thread_id" && -z "$selected_model" ]]; then
        selected_model="${E2E_MOCK_CODEX_MODEL:-}"
    fi

    if [[ -n "$thread_id" ]]; then
        payload="$(jq -nc \
            --arg prompt "$prompt" \
            --arg threadId "$thread_id" \
            --arg clientEventId "$client_event_id" \
            --argjson parts "$parts" \
            --argjson captureNetworkBodies "$capture_network_bodies" \
            '{
                prompt: $prompt,
                threadId: $threadId,
                clientEventId: $clientEventId,
                userMessage: {version: 1, parts: $parts},
                hasTextContent: true
            } + if $captureNetworkBodies then {captureNetworkBodies: true} else {} end')"
    else
        payload="$(jq -nc \
            --arg prompt "$prompt" \
            --arg model "$selected_model" \
            --arg clientEventId "$client_event_id" \
            --argjson parts "$parts" \
            --argjson captureNetworkBodies "$capture_network_bodies" \
            '{
                prompt: $prompt,
                clientEventId: $clientEventId,
                userMessage: {version: 1, parts: $parts},
                hasTextContent: true
            } + (if $model == "" then {}
                 elif $model == "auto" then {model: null}
                 else {model: $model} end)
              + if $captureNetworkBodies then {captureNetworkBodies: true} else {} end')"
    fi

    local response
    response="$(runner_api_curl "/api/chat/events" -X POST -d "$payload")" || return
    _runner_record_run_thread_from_response "$response"
    printf '%s' "$response"
}

_runner_run_threads_file() {
    printf '%s/runner-run-threads.tsv' "${BATS_TEST_TMPDIR:-/tmp}"
}

_runner_record_run_thread() {
    local run_id="$1"
    local thread_id="$2"
    if [[ -n "$run_id" && -n "$thread_id" ]]; then
        printf '%s\t%s\n' "$run_id" "$thread_id" >> "$(_runner_run_threads_file)"
    fi
}

_runner_record_run_thread_from_response() {
    local response="$1"
    local run_id thread_id
    run_id="$(jq -r '.runId // empty' <<< "$response" 2>/dev/null || true)"
    thread_id="$(jq -r '.threadId // empty' <<< "$response" 2>/dev/null || true)"
    _runner_record_run_thread "$run_id" "$thread_id"
}

_runner_thread_id_for_run() {
    local run_id="$1"
    local map_file thread_id=""
    map_file="$(_runner_run_threads_file)"
    if [[ -f "$map_file" ]]; then
        thread_id="$(awk -F'\t' -v id="$run_id" '$1 == id { t = $2 } END { print t }' "$map_file")"
    fi
    if [[ -n "$thread_id" ]]; then
        printf '%s' "$thread_id"
        return 0
    fi
    if [[ -n "${THREAD_ID:-}" ]]; then
        printf '%s' "$THREAD_ID"
        return 0
    fi
    return 1
}

_runner_axiom_dataset_name() {
    local base="$1"
    printf 'vm0-%s-%s' "$base" "${AXIOM_DATASET_SUFFIX:-dev}"
}

_runner_axiom_query() {
    local apl="$1"
    local max_time="${2:-30}"
    if [[ -z "${AXIOM_TOKEN_TELEMETRY:-}" ]]; then
        echo "AXIOM_TOKEN_TELEMETRY is required for Axiom telemetry queries" >&2
        return 1
    fi
    local start_time end_time body response
    start_time="$(date -u -d '1 hour ago' '+%Y-%m-%dT%H:%M:%SZ')"
    end_time="$(date -u -d '5 minutes' '+%Y-%m-%dT%H:%M:%SZ')"
    body="$(jq -nc \
        --arg apl "$apl" \
        --arg startTime "$start_time" \
        --arg endTime "$end_time" \
        '{apl: $apl, startTime: $startTime, endTime: $endTime}')"
    response="$(curl --fail-with-body --silent --show-error \
        --connect-timeout 10 \
        --max-time "$((max_time < 30 ? max_time : 30))" \
        -X POST \
        -H "Authorization: Bearer ${AXIOM_TOKEN_TELEMETRY}" \
        -H "Content-Type: application/json" \
        -H "Accept: application/json" \
        -d "$body" \
        "https://us-east-1.aws.edge.axiom.co/v1/query/_apl?format=legacy&nocache=true")" || return
    # Legacy filter queries can omit matches for zero rows. An unreadable
    # or partial response must not count as evidence that an event is absent.
    jq -cse '
        select(length == 1) | .[0]
        | select(.status.isPartial != true)
        | if .matches == null and .status.rowsMatched == 0 then [] else .matches end
        | select(type == "array" and all(.[]; (.data | type) == "object"))
        | map(.data + {timestamp: ._time})
    ' <<< "$response"
}

runner_e2e_run_completion_summary() {
    local run_id="$1"
    local timeout_seconds="${2:-30}"
    local dataset start_time apl matches summary
    dataset="$(_runner_axiom_dataset_name "run-context")"
    local started_at=$SECONDS

    while (( SECONDS - started_at < timeout_seconds )); do
        start_time="$(date -u -d '1 hour ago' '+%Y-%m-%dT%H:%M:%SZ')"
        apl="['${dataset}'] | where _time >= datetime(\"${start_time}\") | where runId == \"${run_id}\" and recordType == \"run-completion\" | order by _time desc | limit 1"
        if matches="$(_runner_axiom_query "$apl" 2>&1)" &&
            summary="$(jq -ce --arg runId "$run_id" '
                .[0] // empty | {
                    id: $runId,
                    status: .status,
                    sessionId: (.sessionId // null),
                    modelProvider: (.modelProvider // null),
                    modelRuntimeProvider: (.modelRuntimeProvider // null),
                    selectedModel: (.selectedModel // null)
                }
            ' <<< "$matches" 2>/dev/null)"; then
            printf '%s\n' "$summary"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for Axiom run-completion summary for run ${run_id}" >&2
    return 1
}

runner_e2e_run_is_running() {
    local run_id="$1"
    local queue
    queue="$(runner_api_curl "/api/runs/queue")" || return 1
    jq -e --arg runId "$run_id" 'any(.runningTasks[]?; .runId == $runId)' <<< "$queue" >/dev/null
}

_runner_terminal_status_from_events() {
    local events_json="$1"
    local run_id="$2"
    jq -r --arg runId "$run_id" '
        [
            .rows[]?
            | select(
                .runId == $runId and
                (.eventType == "run.completed" or .eventType == "run.failed" or .eventType == "run.cancelled")
            )
            | .eventType
        ]
        | last // empty
        | sub("^run\\."; "")
    ' <<< "$events_json"
}

runner_wait_for_run() {
    local run_id="$1"
    local timeout="${2:-100}"
    local interval="${RUNNER_RUN_POLL_INTERVAL_SECONDS:-2}"
    local start=$SECONDS
    local thread_id="" response="" run_status=""
    thread_id="$(_runner_thread_id_for_run "$run_id")" || {
        echo "# Cannot resolve threadId for run $run_id" >&2
        return 1
    }

    while (( SECONDS - start < timeout )); do
        if response="$(runner_chat_event_rows "$thread_id" 2>&1)"; then
            run_status="$(_runner_terminal_status_from_events "$response" "$run_id")"
            case "$run_status" in
                completed)
                    if [[ -n "${AXIOM_TOKEN_TELEMETRY:-}" ]]; then
                        runner_e2e_run_completion_summary "$run_id" 30 && return 0
                    fi
                    jq -cn --arg runId "$run_id" '{id: $runId, status: "completed"}'
                    return 0
                    ;;
                failed|timeout|cancelled)
                    echo "# Run $run_id reached terminal status: $run_status" >&2
                    echo "# Chat events response: $response" >&2
                    return 1
                    ;;
            esac
        fi
        sleep "$interval"
    done

    echo "# Timed out (${timeout}s) waiting for run $run_id" >&2
    echo "# Last chat events response: $response" >&2
    return 1
}

runner_wait_for_run_running() {
    local run_id="$1"
    local timeout="${2:-60}"
    local interval="${RUNNER_RUN_POLL_INTERVAL_SECONDS:-2}"
    local start=$SECONDS
    local thread_id="" queue="" events="" run_status=""
    thread_id="$(_runner_thread_id_for_run "$run_id" || true)"

    while (( SECONDS - start < timeout )); do
        if queue="$(runner_api_curl "/api/runs/queue" 2>&1)" &&
            jq -e --arg runId "$run_id" 'any(.runningTasks[]?; .runId == $runId)' <<< "$queue" >/dev/null; then
            jq -cn --arg runId "$run_id" '{id: $runId, status: "running"}'
            return 0
        fi
        if [[ -n "$thread_id" ]] && events="$(runner_chat_event_rows "$thread_id" 2>&1)"; then
            run_status="$(_runner_terminal_status_from_events "$events" "$run_id")"
            case "$run_status" in
                completed|failed|timeout|cancelled)
                    echo "# Run $run_id reached terminal status before steer: $run_status" >&2
                    echo "# Chat events response: $events" >&2
                    return 1
                    ;;
            esac
        fi
        sleep "$interval"
    done

    echo "# Timed out (${timeout}s) waiting for run $run_id to start" >&2
    echo "# Last queue response: $queue" >&2
    return 1
}

_wait_for_runner_chat_output() {
    local thread_id="$1"
    local run_id="$2"
    local expected_output="$3"
    local timeout="${4:-30}"
    local chat_output

    # Once completion and output are visible, report wrong content immediately.
    chat_output="$(_wait_for_runner_chat_completion \
        "$thread_id" "$run_id" "$timeout")" || return 1
    if [[ "$chat_output" != *"$expected_output"* ]]; then
        echo "# Completed chat output for run $run_id did not contain ${expected_output@Q}: $chat_output" >&2
        return 1
    fi
}

_wait_for_runner_chat_completion() {
    local thread_id="$1"
    local run_id="$2"
    local timeout="${3:-30}"
    local interval="${RUNNER_CHAT_EVENT_POLL_INTERVAL_SECONDS:-2}"
    local start=$SECONDS
    local response=""
    local output_message=""

    while (( SECONDS - start < timeout )); do
        if response="$(runner_chat_event_rows "$thread_id" 2>&1)" &&
            output_message="$(jq -er --arg runId "$run_id" '
                [
                    .rows[]?
                    | select(
                        .eventType == "output.message" and
                        .runId == $runId
                    )
                    | .payload.content
                    | select(type == "string" and test("\\S"))
                ]
                | last // empty
            ' <<< "$response")" &&
            jq -e --arg runId "$run_id" '
                any(.rows[]?;
                    .eventType == "run.completed" and .runId == $runId
                )
            ' <<< "$response" >/dev/null; then
            printf '%s\n' "$output_message"
            return 0
        fi
        sleep "$interval"
    done

    echo "# Timed out (${timeout}s) waiting for completed chat output for run $run_id" >&2
    echo "# Last chat event response: $response" >&2
    return 1
}

_wait_for_runner_chat_steer_consumed() {
    local thread_id="$1"
    local run_id="$2"
    local steer_event_id="$3"
    local steer_prompt="$4"
    local expected_output="$5"
    local timeout="${6:-45}"
    local interval="${RUNNER_CHAT_EVENT_POLL_INTERVAL_SECONDS:-2}"
    local start=$SECONDS
    local response="" chat_output

    while (( SECONDS - start < timeout )); do
        if response="$(runner_chat_event_rows "$thread_id" 2>&1)"; then
            if jq -e \
                --arg runId "$run_id" \
                --arg steerEventId "$steer_event_id" \
                --arg steerPrompt "$steer_prompt" '
                any(.rows[]?;
                    .eventType == "input.prompt" and
                    .runId == $runId and
                    .revokesEventId == $steerEventId and
                    any(.payload.userMessage.parts[]?;
                        .type == "text" and .text == $steerPrompt
                    )
                ) and
                any(.rows[]?;
                    .eventType == "output.message" and
                    .runId == $runId and
                    (.payload.content | type == "string" and test("\\S"))
                ) and
                any(.rows[]?;
                    .eventType == "run.completed" and .runId == $runId
                ) and
                all(.rows[]?;
                    (.runId == null or .runId == $runId)
                )
            ' <<< "$response" >/dev/null; then
                chat_output="$(jq -er --arg runId "$run_id" '
                    [.rows[]? |
                        select(.eventType == "output.message" and .runId == $runId) |
                        .payload.content | select(type == "string" and test("\\S"))
                    ] | last
                ' <<< "$response")" || return 1
                if [[ "$chat_output" != *"$expected_output"* ]]; then
                    echo "# Completed steered chat output for run $run_id did not contain ${expected_output@Q}: $chat_output" >&2
                    return 1
                fi
                return 0
            fi
        fi
        sleep "$interval"
    done

    echo "# Timed out (${timeout}s) waiting for steer $steer_event_id to be consumed by run $run_id" >&2
    echo "# Last chat event response: $response" >&2
    return 1
}

runner_chat_steer() {
    local initial_prompt="$1"
    local steer_prompt="$2"
    local selected_model="$3"
    local expected_output="$4"
    local run_timeout="${5:-180}"
    local send_response run_id thread_id steer_event_id steer_response run_response

    send_response="$(runner_chat_send \
        "$initial_prompt" \
        "" \
        "$selected_model")" || return 1
    run_id="$(jq -er '.runId | select(type == "string" and length > 0)' \
        <<< "$send_response")" || return 1
    thread_id="$(jq -er '.threadId | select(type == "string" and length > 0)' \
        <<< "$send_response")" || return 1

    runner_wait_for_run_running "$run_id" 60 >/dev/null || return 1

    # A steer is delivered to the running run rather than launched as a new
    # one, so it is posted without waiting for a run of its own.
    steer_event_id="$(_runner_uuid)"
    steer_response="$(_runner_chat_post_parts \
        "$steer_prompt" \
        "$(jq -nc --arg prompt "$steer_prompt" '[{type: "text", text: $prompt}]')" \
        "$thread_id" \
        "" \
        "$steer_event_id")" || return 1
    if ! jq -e --arg threadId "$thread_id" '
        .threadId == $threadId
    ' <<< "$steer_response" >/dev/null; then
        echo "# Steer returned a different thread: $steer_response" >&2
        return 1
    fi

    run_response="$(runner_wait_for_run "$run_id" "$run_timeout")" || return 1
    if ! jq -e '
        .status == "completed" and
        (.sessionId | type == "string" and length > 0)
    ' <<< "$run_response" >/dev/null; then
        echo "# Completed steered run did not contain a session id: $run_response" >&2
        return 1
    fi

    _wait_for_runner_chat_steer_consumed \
        "$thread_id" \
        "$run_id" \
        "$steer_event_id" \
        "$steer_prompt" \
        "$expected_output" \
        45 || return 1

    jq -cn \
        --arg runId "$run_id" \
        --arg threadId "$thread_id" \
        --arg steerEventId "$steer_event_id" \
        --arg sessionId "$(jq -er '.sessionId' <<< "$run_response")" \
        '{
            runId: $runId,
            threadId: $threadId,
            steerEventId: $steerEventId,
            sessionId: $sessionId,
            status: "completed"
        }'
}

runner_chat_send_after_completion() {
    local thread_id="$1"
    local completed_run_id="$2"
    local prompt="$3"
    local expected_output="$4"
    local run_timeout="${5:-180}"
    local send_response run_id run_response

    send_response="$(runner_chat_send \
        "$prompt" \
        "$thread_id" \
        "")" || return 1
    if ! jq -e \
        --arg threadId "$thread_id" \
        --arg completedRunId "$completed_run_id" '
        .threadId == $threadId and
        (.runId | type == "string" and length > 0) and
        .runId != $completedRunId
    ' <<< "$send_response" >/dev/null; then
        echo "# Post-completion message did not create a successor run: $send_response" >&2
        return 1
    fi
    run_id="$(jq -er '.runId' <<< "$send_response")" || return 1

    run_response="$(runner_wait_for_run "$run_id" "$run_timeout")" || return 1
    if ! jq -e '
        .status == "completed" and
        (.sessionId | type == "string" and length > 0)
    ' <<< "$run_response" >/dev/null; then
        echo "# Completed successor run did not contain a session id: $run_response" >&2
        return 1
    fi

    _wait_for_runner_chat_output \
        "$thread_id" \
        "$run_id" \
        "$expected_output" \
        45 || return 1

    jq -cn \
        --arg runId "$run_id" \
        --arg threadId "$thread_id" \
        --arg sessionId "$(jq -er '.sessionId' <<< "$run_response")" \
        '{
            runId: $runId,
            threadId: $threadId,
            sessionId: $sessionId,
            status: "completed"
        }'
}

_runner_chat_execute() {
    local prompt="$1"
    local thread_id="$2"
    local selected_model="$3"
    local send_response run_id resolved_thread_id run_response chat_output

    send_response="$(runner_chat_send \
        "$prompt" \
        "$thread_id" \
        "$selected_model")" || return 1
    run_id="$(jq -er '.runId | select(type == "string" and length > 0)' <<< "$send_response")" || return 1
    resolved_thread_id="$(jq -er '.threadId | select(type == "string" and length > 0)' <<< "$send_response")" || return 1

    run_response="$(runner_wait_for_run "$run_id")" || return 1
    if ! jq -e '
        .status == "completed" and
        (.sessionId | type == "string" and length > 0)
    ' <<< "$run_response" >/dev/null; then
        echo "# Completed run did not contain a session id: $run_response" >&2
        return 1
    fi

    chat_output="$(_wait_for_runner_chat_completion \
        "$resolved_thread_id" \
        "$run_id")" || return 1
    if [[ "$chat_output" != *"$prompt"* ]]; then
        echo "# Completed chat output did not contain ${prompt@Q}: $chat_output" >&2
        return 1
    fi

    jq -cn \
        --arg runId "$run_id" \
        --arg threadId "$resolved_thread_id" \
        --arg sessionId "$(jq -er '.sessionId' <<< "$run_response")" \
        '{
            runId: $runId,
            threadId: $threadId,
            sessionId: $sessionId,
            status: "completed"
        }'
    printf '%s\n' "$chat_output"
}

runner_e2e_require_mock_codex_profile() {
    if [[ "${E2E_RUNNER_PROFILE:-}" != "mock-codex" || "${E2E_MOCK_CODEX_MODEL:-}" != "gpt-6-astra" ]]; then
        echo "Select the mock Codex profile with runner_e2e_use_mock_codex_profile before starting a chat run" >&2
        return 1
    fi
}

runner_chat_start_mock_codex() {
    local prompt="$1"
    runner_e2e_require_mock_codex_profile || return 1
    _runner_chat_execute "$prompt" "" "$E2E_MOCK_CODEX_MODEL"
}

runner_chat_continue() {
    local thread_id="$1"
    local prompt="$2"
    _runner_chat_execute "$prompt" "$thread_id" ""
}

runner_chat_field() {
    local captured_output="$1"
    local filter="$2"
    sed -n '1p' <<< "$captured_output" | jq -er "$filter"
}
