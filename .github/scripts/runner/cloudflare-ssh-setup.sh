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

# The only active child is a GNU timeout group or the preconnect script,
# which owns its own timeouts. Let timeout enforce --kill-after and stop
# any remaining group members if its immediate client exits first.
cloudflare_ssh_retire_child() {
  local pid=$1
  # The signal can arrive between launch and assigning $!.
  if [ -z "$pid" ]; then
    pid=$(jobs -pr)
  fi
  if [ -n "$pid" ]; then
    kill -TERM -- "-$pid" 2>/dev/null || kill -TERM "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    kill -KILL -- "-$pid" 2>/dev/null || true
  fi
}

cloudflare_ssh_cancel_setup() {
  trap '' HUP INT TERM
  cloudflare_ssh_retire_child "$setup_pid"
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
