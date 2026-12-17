#!/usr/bin/env bash

# Sourced by required Runner binary consumers. Publication and validation stay
# with the caller; only complete, read-only GET attempts are retried here.
. "$(dirname "${BASH_SOURCE[0]}")/runner-binary-r2.sh"

runner_binary_download_cancel() {
  local status=$1
  trap '' INT TERM HUP
  if [ -n "$download_pid" ]; then
    # GNU timeout owns a separate process group. Killing that group also stops
    # a CLI ignoring TERM; a backoff sleep is a single directly owned process.
    if [ "$download_group" = true ]; then
      # Retire both the timeout process group and leader, then sweep the group
      # again after wait in case timeout called setpgid and forked in flight.
      kill -KILL -- "-$download_pid" 2>/dev/null || true
      kill -KILL "$download_pid" 2>/dev/null || true
      wait "$download_pid" 2>/dev/null || true
      kill -KILL -- "-$download_pid" 2>/dev/null || true
    else
      kill -KILL "$download_pid" 2>/dev/null || true
      wait "$download_pid" 2>/dev/null || true
    fi
  fi
  rm -rf "$download_tmp"
  printf 'R2 GET operation=%s target=%s category=cancelled exit=%s\n' \
    "$operation" "$EXPECTED_TARGET" "$status" >&2
  exit "$status"
}

runner_binary_download() {
  local operation=$1 object_key=$2 range=$3 destination=$4 attempt_limit=$5 budget=$6
  local download_tmp download_pid='' download_group=false cancel_status=0
  local previous_int previous_term previous_hup
  local started=$SECONDS attempt=0 deadline status=1 category=unknown bytes partial errors
  download_tmp=$(mktemp -d "$(dirname "$destination")/runner-r2-get.XXXXXX")
  previous_int=$(trap -p INT)
  previous_term=$(trap -p TERM)
  previous_hup=$(trap -p HUP)
  # Defer cancellation until download_pid is captured (or wait is interrupted)
  # so a signal arriving right after fork cannot orphan the supervised child.
  trap 'cancel_status=130' INT
  trap 'cancel_status=143' TERM
  trap 'cancel_status=129' HUP
  if [ "$cancel_status" -ne 0 ]; then
    runner_binary_download_cancel "$cancel_status"
  fi

  while [ "$attempt" -lt 3 ]; do
    # Include GNU timeout's termination grace in the total transfer budget.
    deadline=$((budget - (SECONDS - started) - 5))
    if [ "$deadline" -le 0 ]; then
      category=budget
      status=124
      break
    fi
    [ "$deadline" -le "$attempt_limit" ] || deadline=$attempt_limit
    if [ "$cancel_status" -ne 0 ]; then
      runner_binary_download_cancel "$cancel_status"
    fi
    attempt=$((attempt + 1))
    partial="${download_tmp}/attempt-${attempt}.partial"
    errors="${download_tmp}/attempt-${attempt}.err"
    download_group=true
    AWS_MAX_ATTEMPTS=1 AWS_RETRY_MODE=standard AWS_CLI_ERROR_FORMAT=json \
      AWS_PAGER='' AWS_CLI_AUTO_PROMPT=off \
      timeout --kill-after=5s "${deadline}s" aws s3api get-object \
      --endpoint-url "https://${R2_ACCOUNT_ID}.r2.cloudflarestorage.com" \
      --bucket "$R2_BUCKET_NAME" --key "$object_key" --range "$range" \
      --cli-connect-timeout 5 --cli-read-timeout 30 \
      "$partial" >/dev/null 2>"$errors" &
    download_pid=$!
    status=0
    if [ "$cancel_status" -eq 0 ]; then
      wait "$download_pid" 2>/dev/null || status=$?
    fi
    if [ "$cancel_status" -ne 0 ]; then
      runner_binary_download_cancel "$cancel_status"
    fi
    download_pid=
    bytes=0
    [ ! -f "$partial" ] || bytes=$(stat -c '%s' "$partial")
    if [ "$status" -eq 0 ]; then
      category=success
    else
      category=$(runner_binary_r2_category "$status" "$errors")
    fi
    printf 'R2 GET operation=%s target=%s attempt=%s/3 elapsed=%ss bytes=%s exit=%s category=%s\n' \
      "$operation" "$EXPECTED_TARGET" "$attempt" "$((SECONDS - started))" \
      "$bytes" "$status" "$category" >&2
    if [ "$status" -eq 0 ]; then
      if [ "$cancel_status" -ne 0 ]; then
        runner_binary_download_cancel "$cancel_status"
      fi
      mv "$partial" "$destination"
      break
    fi
    rm -f "$partial" "$errors"
    runner_binary_r2_retryable "$category" || break
    [ "$attempt" -lt 3 ] || break
    if [ "$((SECONDS - started + attempt + 5))" -ge "$budget" ]; then
      category=budget
      break
    fi
    if [ "$cancel_status" -ne 0 ]; then
      runner_binary_download_cancel "$cancel_status"
    fi
    download_group=false
    sleep "$attempt" &
    download_pid=$!
    if [ "$cancel_status" -eq 0 ]; then
      wait "$download_pid" 2>/dev/null || true
    fi
    if [ "$cancel_status" -ne 0 ]; then
      runner_binary_download_cancel "$cancel_status"
    fi
    download_pid=
  done

  rm -rf "$download_tmp"
  eval "${previous_int:-trap - INT}"
  eval "${previous_term:-trap - TERM}"
  eval "${previous_hup:-trap - HUP}"
  if [ "$cancel_status" -ne 0 ]; then
    runner_binary_download_cancel "$cancel_status"
  fi
  if [ "$status" -ne 0 ]; then
    printf 'R2 GET failed operation=%s target=%s attempts=%s/3 elapsed=%ss category=%s exit=%s\n' \
      "$operation" "$EXPECTED_TARGET" "$attempt" "$((SECONDS - started))" "$category" "$status" >&2
  fi
  return "$status"
}
