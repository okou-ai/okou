#!/usr/bin/env bash

# Shared host-side runner image presence check and rerun diagnostics.
# Sourced by wait-runner-image.sh and reconcile-and-start-runner-groups.sh.

runner_image_architecture_label() {
  local target_triple=${1:-}
  case "$target_triple" in
    aarch64-unknown-linux-musl) printf '%s\n' "arm64" ;;
    x86_64-unknown-linux-musl) printf '%s\n' "x86_64" ;;
    *) return 2 ;;
  esac
}

runner_image_validate_hash_segment() {
  local label=$1 value=${2:-}
  if [ -z "$value" ] || [ "$value" = "." ] || [ "$value" = ".." ] ||
    [[ ! "$value" =~ ^[A-Za-z0-9._-]+$ ]]; then
    echo "invalid runner image ${label}: ${value}" >&2
    return 2
  fi
}

# Inspects the required rootfs and Firecracker snapshot files on one metal host
# without modifying host state. Returns:
#   0: all expected regular non-symlink files are present
#   1: one or more expected files are missing (prints missing summary on stdout)
#   2: invalid inputs, SSH transport failure, or unexpected output (stderr)
runner_image_check_host_files() {
  local remote=$1 rootfs_hash=$2 snapshot_hash=$3
  if [[ "$remote" != *@* ]]; then
    echo "invalid runner host SSH destination: ${remote}" >&2
    return 2
  fi
  local user=${remote%@*}
  local host=${remote#*@}
  if [[ ! "$user" =~ ^[A-Za-z_][A-Za-z0-9_-]*$ ]] ||
    [[ ! "$host" =~ ^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$ ]]; then
    echo "invalid runner host SSH destination: ${remote}" >&2
    return 2
  fi
  runner_image_validate_hash_segment "rootfs hash" "$rootfs_hash" || return 2
  runner_image_validate_hash_segment "snapshot hash" "$snapshot_hash" || return 2

  local output
  if ! output=$(ssh "$remote" bash -s -- "$rootfs_hash" "$snapshot_hash" <<'REMOTE_SCRIPT'
set -euo pipefail
rootfs_hash=$1
snapshot_hash=$2
rootfs_dir="/var/lib/vm0-runner/images/${rootfs_hash}"
snapshot_dir="${rootfs_dir}/snapshots/${snapshot_hash}"
missing=()

check_regular() {
  local label=$1 path=$2
  if ! sudo test -f "$path" || sudo test -L "$path"; then
    missing+=("${label} (${path})")
  fi
}

check_regular "rootfs" "${rootfs_dir}/rootfs.ext4"
check_regular "snapshot completion marker" "${snapshot_dir}/.snapshot-complete"
check_regular "snapshot state" "${snapshot_dir}/snapshot.bin"
check_regular "snapshot memory" "${snapshot_dir}/memory.bin"
check_regular "snapshot cow" "${snapshot_dir}/cow.img"
check_regular "snapshot cow bitmap" "${snapshot_dir}/cow.img.bitmap"

if [ "${#missing[@]}" -eq 0 ]; then
  printf 'present\n'
else
  joined=""
  for item in "${missing[@]}"; do
    if [ -n "$joined" ]; then
      joined+=", ${item}"
    else
      joined="$item"
    fi
  done
  printf 'missing\t%s\n' "$joined"
fi
REMOTE_SCRIPT
  ); then
    echo "failed to inspect runner image files on ${host}" >&2
    return 2
  fi

  local status_line
  status_line=$(printf '%s\n' "$output" | tail -n1 | tr -d '\r')
  if [ "$status_line" = "present" ]; then
    return 0
  fi
  if [[ "$status_line" == $'missing\t'* ]]; then
    printf '%s\n' "${status_line#$'missing\t'}"
    return 1
  fi

  echo "unexpected runner image inspection result from ${host}: ${status_line}" >&2
  return 2
}

# Best-effort error-path lookup of the matching Runner Image build job ID/URL.
runner_image_lookup_producer_job() {
  local repository=$1 producer_run_id=$2 arch_label=$3
  if [ -z "$repository" ] || [[ ! "$producer_run_id" =~ ^[1-9][0-9]*$ ]] || [ -z "$arch_label" ]; then
    return 1
  fi
  if ! command -v gh >/dev/null 2>&1; then
    return 1
  fi

  local job_name="Runner image (${arch_label}) / Build runner image (${arch_label})"
  local jobs_json match
  if ! jobs_json=$(timeout 15s gh api "repos/${repository}/actions/runs/${producer_run_id}/jobs?per_page=100" 2>/dev/null); then
    return 1
  fi
  match=$(jq -r --arg name "$job_name" '
    [ .jobs[]? | select(.name == $name) ]
    | max_by(.id) // empty
    | select((.id | type == "number") and (.html_url | type == "string" and length > 0))
    | "\(.id)\t\(.html_url)"
  ' <<<"$jobs_json" 2>/dev/null || true)
  [ -n "$match" ] || return 1
  printf '%s\n' "$match"
}

runner_image_report_missing_host_files() {
  local host=$1 target_triple=$2 rootfs_hash=$3 snapshot_hash=$4
  local repository=$5 producer_run_id=$6 producer_run_url=$7 missing_detail=$8
  local consumer_run_id=${9:-}

  local arch_label=""
  arch_label=$(runner_image_architecture_label "$target_triple" 2>/dev/null || true)
  local arch_display="${arch_label:-unknown}"
  local job_label="Runner image (${arch_display}) / Build runner image (${arch_display})"

  if [ -z "$producer_run_url" ] && [ -n "$repository" ] && [[ "$producer_run_id" =~ ^[1-9][0-9]*$ ]]; then
    producer_run_url="${GITHUB_SERVER_URL:-https://github.com}/${repository}/actions/runs/${producer_run_id}"
  fi

  local producer_job_match="" producer_job_id="" producer_job_url=""
  if [ -n "$arch_label" ]; then
    producer_job_match=$(runner_image_lookup_producer_job "$repository" "$producer_run_id" "$arch_label" || true)
    if [ -n "$producer_job_match" ]; then
      producer_job_id=${producer_job_match%%$'\t'*}
      producer_job_url=${producer_job_match#*$'\t'}
    fi
  fi

  local summary="Runner image files referenced by the retained manifest are missing on ${host} (${arch_display}, ${target_triple}): ${missing_detail}. Rerun the ${arch_display} Runner Image CI first, then rerun this workflow."
  if [ -n "$producer_run_url" ]; then
    summary+=" Producer run: ${producer_run_url}"
  fi

  {
    printf '::error title=Missing runner image files on host::%s\n' "$summary"
    printf 'Missing runner image files on %s (%s, %s):\n' "$host" "$arch_display" "$target_triple"
    printf '  rootfs:   %s\n' "$rootfs_hash"
    printf '  snapshot: %s\n' "$snapshot_hash"
    printf '  missing:  %s\n' "$missing_detail"
    printf 'Retrying this workflow alone reuses the same manifest and will fail again until the host image is rebuilt.\n'
    printf 'Recovery order:\n'
    if [ -n "$producer_job_id" ] && [ -n "$repository" ]; then
      printf '  1. Rerun the %s Runner Image build job (%s):\n' "$arch_display" "$job_label"
      printf '     Job URL:  %s\n' "$producer_job_url"
      printf '     Command:  gh run rerun --job %s --repo %s\n' "$producer_job_id" "$repository"
      printf '     Full run (if the 1-day CLI artifact expired): gh run rerun %s --repo %s\n' "$producer_run_id" "$repository"
    elif [ -n "$producer_run_url" ] && [ -n "$repository" ] && [[ "$producer_run_id" =~ ^[1-9][0-9]*$ ]]; then
      printf '  1. Rerun the %s Runner Image build job (%s) in:\n' "$arch_display" "$job_label"
      printf '     Run URL:  %s\n' "$producer_run_url"
      printf '     Command:  gh run rerun %s --repo %s\n' "$producer_run_id" "$repository"
    else
      printf '  1. Rerun the matching Runner Image workflow (%s) to rebuild the host image.\n' "$job_label"
    fi
    if [[ "$consumer_run_id" =~ ^[1-9][0-9]*$ ]] && [ -n "$repository" ]; then
      printf '  2. After the Runner Image build completes, rerun the failed jobs in this workflow:\n'
      printf '     Command:  gh run rerun %s --failed --repo %s\n' "$consumer_run_id" "$repository"
    else
      printf '  2. After the Runner Image build completes, rerun this workflow.\n'
    fi
  } >&2
}
