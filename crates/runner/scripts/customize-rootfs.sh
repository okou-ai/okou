#!/usr/bin/env bash
# customize-rootfs.sh — Customize a template into a bootable rootfs.
#
# This script is called by the Rust runner binary after obtaining a reusable
# template from either R2 or a local build. It mounts the rootfs, injects
# guest binaries, resolver/host environment files, and the host-local proxy CA,
# then rebuilds trust stores. The resulting image is the bootable rootfs.
# Runner stages the build-owned rootfs-environment data beside this script.
#
# Runs inside a private mount namespace so loopback/proc mounts are reclaimed
# by the kernel if the script is hard-killed before the EXIT trap runs.
#
# Usage:
#   bash customize-rootfs.sh \
#     --rootfs /path/to/rootfs.ext4.staging \
#     --ca-dir /path/to/ca \
#     --dns-nameserver 8.8.8.8 \
#     --guest /path/to/guest-agent /usr/local/bin/guest-agent \
#     [--guest SOURCE DESTINATION ...] \
#     [--okou-cli /path/to/package.tgz 9.353.0 /path/to/installed.json]
#
# `--okou-cli` installs one versioned Okou CLI bundle (the published npm pack
# tarball) under /usr/local/lib/okou-cli/<version>, records the installed
# manifest, and writes the /usr/local/bin/okou launcher. Local builds may omit
# the bundle; Pi execution requires the installed launcher.

set -euo pipefail

readonly UNSHARE_SENTINEL="--__runner_unshared__"
if [[ "${1:-}" != "$UNSHARE_SENTINEL" ]]; then
  for cmd in sudo unshare; do
    if ! command -v "$cmd" &>/dev/null; then
      echo "error: $cmd not found (sudo is required to enter a mount namespace; unshare from util-linux)" >&2
      exit 1
    fi
  done
  exec sudo unshare --mount --propagation private \
    -- bash "$0" "$UNSHARE_SENTINEL" "$@"
fi
shift

ROOTFS=""
CA_DIR=""
DNS_NAMESERVER=""
GUEST_SOURCES=()
GUEST_DESTINATIONS=()
OKOU_CLI_PACKAGE=""
OKOU_CLI_VERSION=""
OKOU_CLI_INSTALLED_MANIFEST=""
MOUNT_DIR=""
CHROOT_TMP=""
CHROOT_TMP_HOST=""
TMP_COUNTER=0

unmount_recursive_with_retries() {
  local target="$1"
  local attempt
  for attempt in 1 2 3; do
    if sudo umount -R "$target" 2>/dev/null; then
      return 0
    fi
    sleep 0.5
  done
  sudo umount -R "$target"
}

cleanup() {
  local status=$?
  local cleanup_failed=0

  if [[ -n "$CHROOT_TMP_HOST" ]]; then
    if ! sudo rm -rf --one-file-system "$CHROOT_TMP_HOST" 2>/dev/null; then
      cleanup_failed=1
    fi
  fi
  if [[ -n "$MOUNT_DIR" ]]; then
    # Unmount runtime bind mounts before the rootfs loop mount. /dev can bring
    # nested mounts such as pts/shm, so use recursive umount like build-template.sh.
    for target in "${MOUNT_DIR}/dev" "${MOUNT_DIR}/sys" "${MOUNT_DIR}/proc" "$MOUNT_DIR"; do
      if mountpoint -q "$target" 2>/dev/null; then
        if ! unmount_recursive_with_retries "$target"; then
          cleanup_failed=1
        fi
      fi
    done
    if ! rmdir "$MOUNT_DIR" 2>/dev/null; then
      cleanup_failed=1
    fi
  fi

  if [[ "$cleanup_failed" -ne 0 && "$status" -eq 0 ]]; then
    echo "error: rootfs cleanup failed" >&2
    status=1
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'echo "error: command failed at line ${LINENO}: ${BASH_COMMAND}" >&2' ERR

while [[ $# -gt 0 ]]; do
  case "$1" in
    --rootfs)             ROOTFS="$2";             shift 2 ;;
    --ca-dir)             CA_DIR="$2";             shift 2 ;;
    --dns-nameserver)     DNS_NAMESERVER="$2";     shift 2 ;;
    --guest)
      GUEST_SOURCES+=("$2")
      GUEST_DESTINATIONS+=("$3")
      shift 3
      ;;
    --okou-cli)
      if [[ -n "$OKOU_CLI_PACKAGE" ]]; then
        echo "error: --okou-cli may be given only once" >&2
        exit 1
      fi
      OKOU_CLI_PACKAGE="$2"
      OKOU_CLI_VERSION="$3"
      OKOU_CLI_INSTALLED_MANIFEST="$4"
      shift 4
      ;;
    *) echo "error: unknown argument: $1" >&2; exit 1 ;;
  esac
done

for var in ROOTFS CA_DIR DNS_NAMESERVER; do
  if [[ -z "${!var}" ]]; then
    echo "error: --$(echo "$var" | tr '_' '-' | tr '[:upper:]' '[:lower:]') is required" >&2
    exit 1
  fi
done
if [[ ${#GUEST_SOURCES[@]} -eq 0 ]]; then
  echo "error: at least one --guest SOURCE DESTINATION is required" >&2
  exit 1
fi

missing=()
for cmd in sudo unshare mount umount mountpoint chroot mktemp sed grep tar gzip; do
  if ! command -v "$cmd" &>/dev/null; then
    missing+=("$cmd")
  fi
done
if [[ ${#missing[@]} -gt 0 ]]; then
  echo "error: missing required dependencies: ${missing[*]}" >&2
  exit 1
fi

[[ -f "$ROOTFS" ]] || { echo "error: rootfs not found: $ROOTFS" >&2; exit 1; }
[[ -d "$CA_DIR" ]] || { echo "error: ca-dir not found: $CA_DIR" >&2; exit 1; }
if [[ -n "$OKOU_CLI_PACKAGE" ]]; then
  [[ -f "$OKOU_CLI_PACKAGE" ]] || { echo "error: Okou CLI package not found: $OKOU_CLI_PACKAGE" >&2; exit 1; }
  [[ -f "$OKOU_CLI_INSTALLED_MANIFEST" ]] || { echo "error: Okou CLI installed manifest not found: $OKOU_CLI_INSTALLED_MANIFEST" >&2; exit 1; }
  if [[ ! "$OKOU_CLI_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "error: Okou CLI version must be MAJOR.MINOR.PATCH: $OKOU_CLI_VERSION" >&2
    exit 1
  fi
fi

# [sync:ca-constants] Keep in sync with: crates/runner/scripts/verify-rootfs.sh.
# Enforced by the `ca_constants_in_sync_across_scripts` test in cmd/build.rs.
CA_CERT_FILE="mitmproxy-ca-cert.pem"
CA_ROOTFS_DEST="usr/local/share/ca-certificates/vm0-proxy-ca.crt"
# [sync:tool-shim-constants] Keep in sync with: crates/runner/scripts/verify-rootfs.sh
# and crates/guest-contracts/src/guest_binary.rs. Enforced by
# `rootfs_scripts_install_explicit_runtime_tool_hooks` in cmd/build/scripts/tests/mod.rs.
TOOL_EXEC_DEST="/usr/local/bin/guest-tool-exec"
TOOL_EXEC_SHIM_DIR="/usr/local/lib/okou-tool-shim"
TOOL_EXEC_BASH_SHIM_DEST="/usr/local/lib/okou-tool-shim/bash"
CLAUDE_TOOL_HOOK_DEST="/etc/claude-code/managed-settings.d/90-tool-containment.json"
CODEX_TOOL_HOOK_DEST="/etc/codex/requirements.toml"
# [sync:okou-cli-constants] Keep in sync with: crates/runner/scripts/verify-rootfs.sh
# and crates/guest-contracts/src/okou_cli.rs. Enforced by
# `okou_cli_constants_in_sync_across_scripts` in cmd/build/scripts.rs.
OKOU_CLI_LIB_ROOT="/usr/local/lib/okou-cli"
OKOU_CLI_INSTALLED_MANIFEST_DEST="/usr/local/lib/okou-cli/installed.json"
OKOU_CLI_LAUNCHER_DEST="/usr/local/bin/okou"
OKOU_CLI_NODE="/usr/bin/node"

ca_cert="${CA_DIR}/${CA_CERT_FILE}"
[[ -f "$ca_cert" ]] || { echo "error: CA cert not found: $ca_cert" >&2; exit 1; }

validate_chroot_dest() {
  local dest="$1"
  if [[ "$dest" != /* || "$dest" == "/" ]]; then
    echo "error: rootfs destination must be an absolute non-root path: $dest" >&2
    exit 1
  fi
  local rel="${dest#/}"
  local component
  IFS='/' read -ra components <<< "$rel"
  for component in "${components[@]}"; do
    if [[ -z "$component" || "$component" == "." || "$component" == ".." ]]; then
      echo "error: unsafe rootfs destination component in: $dest" >&2
      exit 1
    fi
  done
}

resolve_chroot_dest() {
  local dest="$1"
  validate_chroot_dest "$dest"

  local parent="${dest%/*}"
  local leaf="${dest##*/}"
  if [[ -z "$parent" || "$parent" == "$dest" ]]; then
    parent="/"
  fi
  if [[ -z "$leaf" || "$leaf" == "." || "$leaf" == ".." ]]; then
    echo "error: unsafe rootfs destination basename in: $dest" >&2
    exit 1
  fi

  local resolved_parent
  resolved_parent="$(sudo chroot "$MOUNT_DIR" realpath -m -- "$parent")"
  case "$resolved_parent" in
    /proc|/proc/*|/sys|/sys/*|/dev|/dev/*)
      echo "error: rootfs destination resolves under runtime mount: $dest -> ${resolved_parent}" >&2
      exit 1
      ;;
  esac

  if [[ "$resolved_parent" == "/" ]]; then
    printf '/%s' "$leaf"
  else
    printf '%s/%s' "$resolved_parent" "$leaf"
  fi
}

next_tmp_path() {
  TMP_COUNTER=$((TMP_COUNTER + 1))
  printf '%s/file-%04d' "$CHROOT_TMP" "$TMP_COUNTER"
}

copy_into_chroot_tmp() {
  local src="$1"
  local tmp_path
  tmp_path="$(next_tmp_path)"
  sudo cp "$src" "${MOUNT_DIR}${tmp_path}"
  printf '%s' "$tmp_path"
}

write_into_chroot_tmp() {
  local tmp_path
  tmp_path="$(next_tmp_path)"
  sudo tee "${MOUNT_DIR}${tmp_path}" >/dev/null
  printf '%s' "$tmp_path"
}

install_chroot_file() {
  local tmp_path="$1"
  local dest="$2"
  local mode="$3"
  local safe_dest
  safe_dest="$(resolve_chroot_dest "$dest")"
  # Resolve parent symlinks inside the chroot so valid usrmerge paths such as
  # /sbin -> /usr/sbin behave like they do when the VM boots. Do not resolve
  # the final basename: remove it first so an existing target symlink is
  # replaced instead of followed. /proc, /sys, and /dev are not mounted yet, and
  # destinations that resolve under runtime mounts are rejected above.
  sudo chroot "$MOUNT_DIR" rm -f -- "$safe_dest"
  sudo chroot "$MOUNT_DIR" install -D -m "$mode" "$tmp_path" "$safe_dest"
  sudo rm -f "${MOUNT_DIR}${tmp_path}"
}

install_host_file() {
  local src="$1"
  local dest="$2"
  local mode="$3"
  local tmp_path
  tmp_path="$(copy_into_chroot_tmp "$src")"
  install_chroot_file "$tmp_path" "$dest" "$mode"
}

install_inline_file() {
  local dest="$1"
  local mode="$2"
  local tmp_path
  tmp_path="$(write_into_chroot_tmp)"
  install_chroot_file "$tmp_path" "$dest" "$mode"
}

install_chroot_tool_shim() {
  local shim_dir="$1"
  local shim_path="$2"
  local target="$3"
  if [[ "${shim_path%/*}" != "$shim_dir" ]]; then
    echo "error: tool shim path ${shim_path} must live directly under ${shim_dir}" >&2
    exit 1
  fi
  local leaf="${shim_path##*/}"
  if [[ -z "$leaf" || "$leaf" == "." || "$leaf" == ".." ]]; then
    echo "error: unsafe tool shim basename in: ${shim_path}" >&2
    exit 1
  fi
  local safe_dir
  safe_dir="$(resolve_chroot_dest "$shim_dir")"
  # Replace any pre-existing directory or symlink at shim_dir so the shim
  # directory is always a fresh root-owned 0755 directory containing only the
  # immutable symlink to guest-tool-exec.
  sudo chroot "$MOUNT_DIR" rm -rf -- "$safe_dir"
  sudo chroot "$MOUNT_DIR" install -d -o 0 -g 0 -m 755 -- "$safe_dir"
  sudo chroot "$MOUNT_DIR" ln -s -- "$target" "${safe_dir}/${leaf}"
}

# Install one versioned Okou CLI bundle from its npm pack tarball.
#
# The Runner releases its embedded tarball into a private staging directory,
# just as it releases embedded Guest binaries, and passes that local file here.
# Older Runners can still pass an explicitly staged host artifact. Nothing is
# fetched from a registry and no install scripts run. Members are validated
# before extraction so a malformed tarball cannot write outside the versioned
# install directory.
install_okou_cli() {
  local package="$1"
  local version="$2"
  local installed_manifest="$3"
  local install_dir="${OKOU_CLI_LIB_ROOT}/${version}"
  local member
  while IFS= read -r member; do
    # Directory entries may carry a trailing slash; validate the path itself.
    member="${member%/}"
    case "$member" in
      package/*) ;;
      *)
        echo "error: Okou CLI package member outside package/: $member" >&2
        exit 1
        ;;
    esac
    case "/$member/" in
      */../*|*/./*|*//*)
        echo "error: unsafe Okou CLI package member: $member" >&2
        exit 1
        ;;
    esac
  done < <(tar -tzf "$package")

  local safe_install_dir
  safe_install_dir="$(resolve_chroot_dest "$install_dir")"
  sudo chroot "$MOUNT_DIR" rm -rf -- "$safe_install_dir"
  sudo chroot "$MOUNT_DIR" mkdir -p -- "$safe_install_dir"
  sudo tar -xzf "$package" \
    -C "${MOUNT_DIR}${safe_install_dir}" \
    --strip-components=1 \
    --no-same-owner \
    --no-same-permissions
  sudo chown -R 0:0 "${MOUNT_DIR}${safe_install_dir}"
  sudo chmod -R u=rwX,go=rX "${MOUNT_DIR}${safe_install_dir}"
  if ! sudo chroot "$MOUNT_DIR" test -f "${safe_install_dir}/okou.js"; then
    echo "error: Okou CLI package does not contain okou.js" >&2
    exit 1
  fi
  if ! sudo chroot "$MOUNT_DIR" test -x "$OKOU_CLI_NODE"; then
    echo "error: Okou CLI launcher requires ${OKOU_CLI_NODE} in the template" >&2
    exit 1
  fi

  install_host_file "$installed_manifest" "$OKOU_CLI_INSTALLED_MANIFEST_DEST" 644
  printf '%s\n' \
    '#!/bin/sh' \
    "# Installed by customize-rootfs.sh for Okou CLI ${version}." \
    "exec ${OKOU_CLI_NODE} \"${install_dir}/okou.js\" \"\$@\"" \
    | install_inline_file "$OKOU_CLI_LAUNCHER_DEST" 755
}

MOUNT_DIR="$(mktemp -d)"
sudo mount -o loop "$ROOTFS" "$MOUNT_DIR"

CHROOT_TMP_HOST="$(sudo mktemp -d -p "$MOUNT_DIR" ".vm0-rootfs-customize.XXXXXX")"
CHROOT_TMP="/${CHROOT_TMP_HOST##*/}"
sudo chmod 700 "$CHROOT_TMP_HOST"

# Rootfs resolv.conf for the VM (single nameserver — UDP 53 redirected to dnsmasq).
printf 'nameserver %s\n' "$DNS_NAMESERVER" | install_inline_file "/etc/resolv.conf" 644

# The VM has no mDNS and resolv.conf only lists external nameservers, so
# localhost would fail to resolve without this.
printf '%s\n' \
  "127.0.0.1 localhost" \
  "::1 localhost" \
  | install_inline_file "/etc/hosts" 644

for index in "${!GUEST_SOURCES[@]}"; do
  install_host_file "${GUEST_SOURCES[$index]}" "${GUEST_DESTINATIONS[$index]}" 755
done

if [[ -n "$OKOU_CLI_PACKAGE" ]]; then
  install_okou_cli "$OKOU_CLI_PACKAGE" "$OKOU_CLI_VERSION" "$OKOU_CLI_INSTALLED_MANIFEST"
fi

if ! sudo chroot "$MOUNT_DIR" test -x "$(resolve_chroot_dest "$TOOL_EXEC_DEST")"; then
  echo "error: tool executor guest destination is required: ${TOOL_EXEC_DEST}" >&2
  exit 1
fi

install_chroot_tool_shim "$TOOL_EXEC_SHIM_DIR" "$TOOL_EXEC_BASH_SHIM_DEST" "$TOOL_EXEC_DEST"

printf '%s\n' \
  '{' \
  '  "hooks": {' \
  '    "PreToolUse": [' \
  '      {' \
  '        "matcher": "Bash",' \
  '        "hooks": [' \
  '          {' \
  '            "type": "command",' \
  '            "command": "/usr/local/bin/guest-tool-exec hook",' \
  '            "timeout": 5' \
  '          }' \
  '        ]' \
  '      }' \
  '    ]' \
  '  }' \
  '}' \
  | install_inline_file "$CLAUDE_TOOL_HOOK_DEST" 644

printf '%s\n' \
  '[hooks]' \
  '' \
  '[[hooks.PreToolUse]]' \
  'matcher = "^Bash$"' \
  '' \
  '[[hooks.PreToolUse.hooks]]' \
  'type = "command"' \
  'command = "/usr/local/bin/guest-tool-exec hook"' \
  'timeout = 5' \
  '' \
  '[[hooks.PostToolUse]]' \
  '[[hooks.PostToolUse.hooks]]' \
  'type = "command"' \
  'command = "/usr/local/bin/guest-tool-exec inner-voice"' \
  'timeout = 1' \
  | install_inline_file "$CODEX_TOOL_HOOK_DEST" 644

install_host_file "$ca_cert" "/${CA_ROOTFS_DEST}" 644

# /etc/environment is read by PAM for all login sessions.
# Install the compiled catalog projection as data; never source a workload file.
install_host_file "$(dirname -- "${BASH_SOURCE[0]}")/rootfs-environment" "/etc/environment" 644

# Match the rootfs customization chroot environment for trust-store updates.
# Keytool runs through the JVM, which uses /proc/self/exe for $ORIGIN RPATH
# handling and may use /dev devices such as urandom while opening the keystore.
# Mount these only after all rootfs file writes so destination validation cannot
# accidentally write through runtime bind mounts.
sudo mount --bind /proc "${MOUNT_DIR}/proc"
sudo mount --bind /sys "${MOUNT_DIR}/sys"
sudo mount --bind /dev "${MOUNT_DIR}/dev"
sudo chroot "$MOUNT_DIR" update-ca-certificates

ca_line=$(sed -n '2p' "${MOUNT_DIR}/${CA_ROOTFS_DEST}")
if [[ -z "$ca_line" ]] \
    || [[ "$ca_line" == -----BEGIN* ]] \
    || [[ "$ca_line" == -----END* ]]; then
  echo "error: proxy CA file malformed (line 2 is empty or a PEM framing line)" >&2
  exit 1
fi
if ! grep -qF -- "$ca_line" "${MOUNT_DIR}/etc/ssl/certs/ca-certificates.crt"; then
  echo "error: proxy CA not found in system bundle after update-ca-certificates" >&2
  exit 1
fi

sudo chroot "$MOUNT_DIR" keytool -importcert -trustcacerts \
  -keystore /etc/ssl/certs/java/cacerts \
  -storepass changeit -noprompt \
  -alias vm0-proxy-ca \
  -file "/${CA_ROOTFS_DEST}"

sudo rm -rf --one-file-system "$CHROOT_TMP_HOST"
CHROOT_TMP=""
CHROOT_TMP_HOST=""

echo "[OK] rootfs customized"
