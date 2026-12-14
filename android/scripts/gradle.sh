#!/usr/bin/env bash
set -euo pipefail

# Run Android Gradle with memory-adaptive daemon heap sizing and local daemon reuse.
# Precedence for org.gradle.jvmargs:
#   1. Explicit CLI -Dorg.gradle.jvmargs=...
#   2. OKOU_ANDROID_GRADLE_HEAP (e.g. 2304m, 3072m, 4g)
#   3. Existing -Dorg.gradle.jvmargs= in GRADLE_OPTS or JAVA_OPTS (used by CI)
#   4. Host / cgroup effective memory tier (< 6 GiB -> 2304m, 6..12 GiB -> 3072m, >= 12 GiB -> 4g)

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}

heap_pattern='^[1-9][0-9]*[mMgG]$'
opts_jvmargs_pattern="(^|[[:space:]'\"])-Dorg\\.gradle\\.jvmargs="
positive_int_pattern='^[1-9][0-9]*$'

validate_heap_override() {
  local value="$1"
  if [[ ! "$value" =~ $heap_pattern ]]; then
    printf 'Invalid OKOU_ANDROID_GRADLE_HEAP: "%s" (expected e.g. 2304m, 3072m, or 4g)\n' "$value" >&2
    exit 2
  fi
}

clamp_limit_file() {
  local current="$1"
  local file="$2"
  local raw=""
  if [[ -f "$file" && -r "$file" ]]; then
    IFS= read -r raw <"$file" || true
    # Ignore "max", non-numeric values, and >18-digit sentinels (e.g. cgroup v1 UINT64_MAX)
    # that would overflow Bash signed 64-bit arithmetic.
    if [[ "$raw" =~ $positive_int_pattern && ${#raw} -le 18 ]]; then
      if ((raw < current)); then
        current=$raw
      fi
    fi
  fi
  printf '%s\n' "$current"
}

walk_cgroup_limit() {
  local current="$1"
  local base="$2"
  local relpath="$3"
  local filename="$4"
  local dir="$base"
  if [[ "$relpath" == /* ]]; then
    relpath=${relpath%/}
    if [[ -n "$relpath" ]]; then
      dir="${base}${relpath}"
    fi
  fi
  while :; do
    current=$(clamp_limit_file "$current" "${dir}/${filename}")
    if [[ "$dir" == "$base" || "$dir" != "$base"/* ]]; then
      break
    fi
    dir=${dir%/*}
  done
  printf '%s\n' "$current"
}

detect_linux_memory_bytes() {
  local meminfo="/proc/meminfo"
  local mem_kb=""
  local line=""
  if [[ ! -r "$meminfo" ]]; then
    printf 'Cannot read %s to determine available memory\n' "$meminfo" >&2
    exit 2
  fi
  while IFS= read -r line || [[ -n "$line" ]]; do
    if [[ "$line" == MemTotal:*kB* ]]; then
      mem_kb=${line#MemTotal:}
      mem_kb=${mem_kb%kB*}
      mem_kb=${mem_kb//[[:space:]]/}
      break
    fi
  done <"$meminfo"
  if [[ ! "$mem_kb" =~ $positive_int_pattern || ${#mem_kb} -gt 15 ]]; then
    printf 'Cannot parse MemTotal from %s\n' "$meminfo" >&2
    exit 2
  fi

  local mem_bytes
  mem_bytes=$((mem_kb * 1024))
  local cgroup_file="/proc/self/cgroup"
  if [[ -r "$cgroup_file" ]]; then
    local id=""
    local controllers=""
    local relpath=""
    while IFS=: read -r id controllers relpath || [[ -n "$id" || -n "$controllers" || -n "$relpath" ]]; do
      if [[ "$id" == "0" && -z "$controllers" ]]; then
        mem_bytes=$(walk_cgroup_limit "$mem_bytes" "/sys/fs/cgroup" "$relpath" "memory.max")
      elif [[ ",${controllers}," == *",memory,"* ]]; then
        mem_bytes=$(walk_cgroup_limit "$mem_bytes" "/sys/fs/cgroup/memory" "$relpath" "memory.limit_in_bytes")
      fi
    done <"$cgroup_file"
  fi

  printf '%s\n' "$mem_bytes"
}

detect_memory_bytes() {
  local os=""
  os=$(uname -s)
  case "$os" in
    Linux)
      detect_linux_memory_bytes
      ;;
    Darwin)
      local mem_bytes=""
      if ! mem_bytes=$(sysctl -n hw.memsize); then
        printf 'Failed to read macOS memory size via sysctl -n hw.memsize\n' >&2
        exit 2
      fi
      if [[ ! "$mem_bytes" =~ $positive_int_pattern || ${#mem_bytes} -gt 18 ]]; then
        printf 'Cannot parse macOS memory size from sysctl hw.memsize: "%s"\n' "$mem_bytes" >&2
        exit 2
      fi
      printf '%s\n' "$mem_bytes"
      ;;
    *)
      printf 'Unsupported OS "%s" for android/scripts/gradle.sh; run ./gradlew or gradlew.bat directly\n' "$os" >&2
      exit 2
      ;;
  esac
}

select_heap_for_memory_bytes() {
  local mem_bytes="$1"
  local six_gib
  local twelve_gib
  six_gib=$((6 * 1024 * 1024 * 1024))
  twelve_gib=$((12 * 1024 * 1024 * 1024))
  if ((mem_bytes < six_gib)); then
    printf '2304m\n'
  elif ((mem_bytes < twelve_gib)); then
    printf '3072m\n'
  else
    printf '4g\n'
  fi
}

if [[ -n "${OKOU_ANDROID_GRADLE_HEAP+x}" ]]; then
  validate_heap_override "$OKOU_ANDROID_GRADLE_HEAP"
fi

has_cli_jvmargs=false
for arg in "$@"; do
  case "$arg" in
    -Dorg.gradle.jvmargs=*)
      has_cli_jvmargs=true
      break
      ;;
  esac
done

jvmargs_arg=""
if [[ "$has_cli_jvmargs" == false ]]; then
  if [[ -n "${OKOU_ANDROID_GRADLE_HEAP+x}" ]]; then
    jvmargs_arg="-Dorg.gradle.jvmargs=-Xmx${OKOU_ANDROID_GRADLE_HEAP} -Dfile.encoding=UTF-8"
  elif [[ ! "${GRADLE_OPTS:-}" =~ $opts_jvmargs_pattern && ! "${JAVA_OPTS:-}" =~ $opts_jvmargs_pattern ]]; then
    mem_bytes=$(detect_memory_bytes)
    heap=$(select_heap_for_memory_bytes "$mem_bytes")
    jvmargs_arg="-Dorg.gradle.jvmargs=-Xmx${heap} -Dfile.encoding=UTF-8"
  fi
fi

if [[ -n "$jvmargs_arg" ]]; then
  exec ./gradlew "$jvmargs_arg" "$@"
fi
exec ./gradlew "$@"
