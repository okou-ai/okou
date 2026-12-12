#!/usr/bin/env bash

# The caller can reserve time for a subsequent cleanup within its own deadline.
cloudflare_ssh_kill_after_seconds() {
  local seconds=${OKOU_CLOUDFLARE_SSH_KILL_AFTER_SECONDS:-5}
  if [[ ! "$seconds" =~ ^[2-5]$ ]]; then
    echo "Cloudflare SSH termination grace must be 2 to 5 seconds" >&2
    return 2
  fi
  printf '%s\n' "$seconds"
}

# A setup command is either a GNU timeout group or the preconnect script,
# which owns its own timeouts. Retire it before releasing the transport lock.
cloudflare_ssh_cancel_setup() {
  trap '' HUP INT TERM
  local pid=$setup_pid
  # The signal can arrive between launch and assigning $!. Setup is serial.
  if [ -z "$pid" ]; then
    pid=$(jobs -pr)
  fi
  if [ -n "$pid" ]; then
    kill -TERM -- "-$pid" 2>/dev/null || kill -TERM "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    kill -KILL -- "-$pid" 2>/dev/null || true
  fi
  exit "$1"
}

cloudflare_ssh_run_setup() {
  local setup_pid="" status=0
  trap 'cloudflare_ssh_cancel_setup 129' HUP
  trap 'cloudflare_ssh_cancel_setup 130' INT
  trap 'cloudflare_ssh_cancel_setup 143' TERM
  (umask 077; exec "$@" </dev/null) &
  setup_pid=$!
  wait "$setup_pid" || status=$?
  trap - HUP INT TERM
  return "$status"
}
