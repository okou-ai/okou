#!/usr/bin/env bash
set -euo pipefail

# Restore, install, verify, and publish the Claude Code, Codex, Antigravity and
# Grok CLIs pinned in crates/runner/scripts/build-template.sh for the
# loopback wire-parity E2E test, backed by immutable Cloudflare R2 archives.
#
# Usage:
#   .github/scripts/checks/install-subscription-usage-clis.sh restore <install-dir>
#   .github/scripts/checks/install-subscription-usage-clis.sh install <install-dir>
#   .github/scripts/checks/install-subscription-usage-clis.sh publish <install-dir>
#
# Optional environment (for restore/publish and testing):
#   R2_ACCOUNT_ID                                   Cloudflare R2 account ID.
#   R2_BUCKET_NAME                                  Private R2 bucket for CI caches.
#   AWS_ACCESS_KEY_ID                               R2 S3-compatible access key ID.
#   AWS_SECRET_ACCESS_KEY                           R2 S3-compatible secret access key.
#   RUNNER_TEMP                                     Temp root for staging/work directories.
#   GITHUB_OUTPUT                                   GitHub Actions step outputs file.
#   SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE           Override build-template.sh path.
#   SUBSCRIPTION_USAGE_CLI_MAX_ARCHIVE_BYTES        Max compressed archive bytes (default: 2147483648).
#   SUBSCRIPTION_USAGE_CLI_MAX_EXTRACTED_BYTES      Max extracted archive bytes (default: 4294967296).
#   SUBSCRIPTION_USAGE_CLI_TRANSFER_TIMEOUT_SECONDS Max R2 transfer seconds (default: 180).
#
# Dependencies:
#   install: bash, awk, sed, curl, jq, sha256sum, sha512sum, tar, install, npm, dpkg, timeout
#   restore/publish: additionally aws, zstd, python3 (3.12+)
#
# Outputs:
#   - <install-dir>/bin/{claude,codex,agy,grok}
#   - <install-dir>/codex-npm (isolated npm prefix for @openai/codex)
#   - <install-dir>/.installed-stamp
#   - GITHUB_OUTPUT: cache-key, cache-hit (restore), cache-status
#
# Exit codes:
#   0 - Completed (restore/publish fail-safe on R2 miss or transient errors)
#   1 - Upstream install, checksum verification, version parsing, or binary check failed
#   2 - Invalid arguments or configuration

usage_fail() {
  echo "install-subscription-usage-clis error: $*" >&2
  exit 2
}

warn() {
  if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
    echo "::warning::Subscription usage CLI cache: $*" >&2
  else
    echo "install-subscription-usage-clis warning: $*" >&2
  fi
}

info() {
  echo "install-subscription-usage-clis: $*" >&2
}

emit_output() {
  local key="$1"
  local value="$2"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$key" "$value" >> "$GITHUB_OUTPUT"
  fi
}

validate_positive_int() {
  local name="$1"
  local value="$2"
  [[ "$value" =~ ^[1-9][0-9]*$ ]] || usage_fail "${name} must be a positive integer"
}

if [ $# -ne 2 ] || [ -z "$1" ] || [ -z "$2" ]; then
  usage_fail "Usage: $0 restore|install|publish <install-dir>"
fi

SUBCOMMAND="$1"
case "$SUBCOMMAND" in
  restore|install|publish) ;;
  *) usage_fail "Unsupported subcommand: $SUBCOMMAND (expected restore|install|publish)" ;;
esac

INSTALL_DIR="$2"
while [ "$INSTALL_DIR" != "/" ] && [ "${INSTALL_DIR%/}" != "$INSTALL_DIR" ]; do
  INSTALL_DIR="${INSTALL_DIR%/}"
done
case "$INSTALL_DIR" in
  ""|"/"|"."|"..")
    usage_fail "Refusing unsafe install directory: $2"
    ;;
esac

MAX_ARCHIVE_BYTES="${SUBSCRIPTION_USAGE_CLI_MAX_ARCHIVE_BYTES:-2147483648}"
MAX_EXTRACTED_BYTES="${SUBSCRIPTION_USAGE_CLI_MAX_EXTRACTED_BYTES:-4294967296}"
TRANSFER_TIMEOUT_SECONDS="${SUBSCRIPTION_USAGE_CLI_TRANSFER_TIMEOUT_SECONDS:-180}"
validate_positive_int SUBSCRIPTION_USAGE_CLI_MAX_ARCHIVE_BYTES "$MAX_ARCHIVE_BYTES"
validate_positive_int SUBSCRIPTION_USAGE_CLI_MAX_EXTRACTED_BYTES "$MAX_EXTRACTED_BYTES"
validate_positive_int SUBSCRIPTION_USAGE_CLI_TRANSFER_TIMEOUT_SECONDS "$TRANSFER_TIMEOUT_SECONDS"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
BUILD_TEMPLATE="${SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE:-${REPO_ROOT}/crates/runner/scripts/build-template.sh}"
KEY_PREFIX_ROOT="subscription-usage-clis/v1"
ZSTD_COMPRESS_CMD="zstd -q -3 -T0"

[ -f "$BUILD_TEMPLATE" ] || {
  echo "Missing build-template.sh: ${BUILD_TEMPLATE}" >&2
  exit 1
}

extract_var() {
  local name="$1"
  local value
  value=$(sed -n "s/^${name}=\"\([^\"]*\)\"$/\1/p" "$BUILD_TEMPLATE" | head -n 1)
  if [ -z "$value" ]; then
    echo "Failed to parse ${name} from ${BUILD_TEMPLATE}" >&2
    exit 1
  fi
  printf '%s' "$value"
}

extract_agy_digest() {
  local arch="$1"
  local value
  value=$(awk -v arch="$arch" '
    /env AGY_VERSION=/ { in_agy = 1; in_arch = 0; next }
    in_agy && /^[[:space:]]*esac([[:space:]]|$)/ { in_agy = 0; in_arch = 0; next }
    in_agy && $0 ~ "^[[:space:]]*" arch "\\)" { in_arch = 1 }
    in_agy && in_arch && /^[[:space:]]*digest=/ {
      sub(/^[[:space:]]*digest=/, "")
      print
      exit
    }
    in_agy && in_arch && /;;/ { in_arch = 0 }
  ' "$BUILD_TEMPLATE")
  if [[ ! "$value" =~ ^[0-9a-fA-F]{128}$ ]]; then
    echo "Failed to parse Antigravity SHA-512 digest for ${arch} from ${BUILD_TEMPLATE}" >&2
    exit 1
  fi
  printf '%s' "$value"
}

CLAUDE_CODE_VERSION="$(extract_var CLAUDE_CODE_VERSION)"
CODEX_CLI_VERSION="$(extract_var CODEX_CLI_VERSION)"
AGY_VERSION="$(extract_var AGY_VERSION)"
AGY_BUILD="$(extract_var AGY_BUILD)"
GROK_VERSION="$(extract_var GROK_VERSION)"

ARCH="$(dpkg --print-architecture)"
case "$ARCH" in
  amd64)
    CLAUDE_PLATFORM="linux-x64"
    AGY_ASSET="linux-x64/cli_linux_x64.tar.gz"
    AGY_DIGEST="$(extract_agy_digest amd64)"
    GROK_ARCH=x86_64
    GROK_DIGEST="$(extract_var GROK_X64_SHA256)"
    ;;
  arm64)
    CLAUDE_PLATFORM="linux-arm64"
    AGY_ASSET="linux-arm/cli_linux_arm64.tar.gz"
    AGY_DIGEST="$(extract_agy_digest arm64)"
    GROK_ARCH=aarch64
    GROK_DIGEST="$(extract_var GROK_ARM64_SHA256)"
    ;;
  *)
    echo "Unsupported architecture: ${ARCH}" >&2
    exit 1
    ;;
esac

EXPECTED_STAMP="arch=${ARCH};claude=${CLAUDE_CODE_VERSION};codex=${CODEX_CLI_VERSION};agy=${AGY_VERSION}-${AGY_BUILD};agy_sha512=${AGY_DIGEST};grok=${GROK_VERSION};grok_sha256=${GROK_DIGEST}"
CACHE_KEY_HASH="$(printf '%s' "$EXPECTED_STAMP" | sha256sum | cut -d ' ' -f 1)"
R2_KEY="${KEY_PREFIX_ROOT}/${ARCH}/${CACHE_KEY_HASH}.tar.zst"

WORK_BASE="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
mkdir -p "$WORK_BASE"
WORK_DIR="$(mktemp -d "${WORK_BASE}/subscription-usage-clis.XXXXXX")"
cleanup() {
  rm -rf -- "$WORK_DIR"
}
trap cleanup EXIT

export AWS_DEFAULT_REGION=auto
export AWS_RETRY_MODE=standard
export AWS_CLI_ERROR_FORMAT=json
export AWS_PAGER=''
export AWS_CLI_AUTO_PROMPT=off
export AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED
export AWS_RESPONSE_CHECKSUM_VALIDATION=WHEN_REQUIRED

verify_stamp() {
  local stamp_file="${1}/.installed-stamp"
  [[ -f "$stamp_file" && ! -L "$stamp_file" ]] && [ "$(cat "$stamp_file")" = "$EXPECTED_STAMP" ]
}

run_cli_clean_env() {
  timeout --kill-after=5s 30s \
    env -u AWS_ACCESS_KEY_ID -u AWS_SECRET_ACCESS_KEY -u AWS_SESSION_TOKEN -u R2_ACCOUNT_ID -u R2_BUCKET_NAME \
    "$@"
}

verify_installed() {
  local dir="$1"
  local bin_dir="${dir}/bin"
  local codex_out claude_out agy_out grok_out
  [[ -f "${bin_dir}/claude" && ! -L "${bin_dir}/claude" && -x "${bin_dir}/claude" ]] || return 1
  [[ -f "${bin_dir}/agy" && ! -L "${bin_dir}/agy" && -x "${bin_dir}/agy" ]] || return 1
  [[ -f "${bin_dir}/grok" && ! -L "${bin_dir}/grok" && -x "${bin_dir}/grok" ]] || return 1
  [ -x "${bin_dir}/codex" ] || return 1

  codex_out="$(run_cli_clean_env "${bin_dir}/codex" --version)" || return 1
  [ "$codex_out" = "codex-cli ${CODEX_CLI_VERSION}" ] || return 1

  claude_out="$(run_cli_clean_env "${bin_dir}/claude" --version)" || return 1
  case "$claude_out" in
    "${CLAUDE_CODE_VERSION}"|"${CLAUDE_CODE_VERSION} "*) ;;
    *) return 1 ;;
  esac

  agy_out="$(run_cli_clean_env AGY_CLI_DISABLE_AUTO_UPDATE=true "${bin_dir}/agy" --version)" || return 1
  [ "$agy_out" = "$AGY_VERSION" ] || return 1

  grok_out="$(run_cli_clean_env GROK_DISABLE_AUTOUPDATER=1 "${bin_dir}/grok" --version)" || return 1
  [[ "$grok_out" == "grok $GROK_VERSION ("*")" ]] || return 1
}

r2_ready() {
  [ -n "${R2_ACCOUNT_ID:-}" ] &&
    [ -n "${R2_BUCKET_NAME:-}" ] &&
    [ -n "${AWS_ACCESS_KEY_ID:-}" ] &&
    [ -n "${AWS_SECRET_ACCESS_KEY:-}" ] &&
    [[ "$R2_ACCOUNT_ID" =~ ^[a-zA-Z0-9_-]+$ ]] &&
    command -v aws >/dev/null 2>&1 &&
    command -v zstd >/dev/null 2>&1 &&
    command -v jq >/dev/null 2>&1 &&
    command -v python3 >/dev/null 2>&1
}

r2_endpoint() {
  printf 'https://%s.r2.cloudflarestorage.com\n' "$R2_ACCOUNT_ID"
}

r2_get_object() {
  local key="$1"
  local dest="$2"
  # Request one extra byte beyond MAX_ARCHIVE_BYTES to detect oversized objects safely.
  AWS_MAX_ATTEMPTS=2 \
    timeout --kill-after=5s "${TRANSFER_TIMEOUT_SECONDS}s" aws s3api get-object \
      --endpoint-url "$(r2_endpoint)" \
      --bucket "$R2_BUCKET_NAME" \
      --key "$key" \
      --range "bytes=0-${MAX_ARCHIVE_BYTES}" \
      --cli-connect-timeout 5 --cli-read-timeout 60 \
      "$dest" \
      >"$WORK_DIR/get-object.out" 2>"$WORK_DIR/get-object.err"
}

r2_put_object() {
  local body="$1"
  local key="$2"
  AWS_MAX_ATTEMPTS=1 \
    timeout --kill-after=5s "${TRANSFER_TIMEOUT_SECONDS}s" aws s3api put-object \
      --endpoint-url "$(r2_endpoint)" \
      --bucket "$R2_BUCKET_NAME" \
      --key "$key" \
      --if-none-match '*' \
      --body "$body" \
      --content-type application/zstd \
      --cache-control 'private, no-store' \
      --cli-connect-timeout 5 --cli-read-timeout 60 \
      >"$WORK_DIR/put-object.out" 2>"$WORK_DIR/put-object.err"
}

extract_archive() {
  local archive="$1"
  local dest="$2"
  zstd -qdc -- "$archive" | python3 -I -c '
import os
import sys
import tarfile
from pathlib import PurePosixPath

dest = sys.argv[1]
max_bytes = int(sys.argv[2])
total_bytes = 0

def safe_cli_filter(member, destination):
    global total_bytes
    path = PurePosixPath(member.name)
    if path.is_absolute() or ".." in path.parts or member.type not in (
        tarfile.REGTYPE, tarfile.AREGTYPE, tarfile.DIRTYPE, tarfile.SYMTYPE
    ):
        raise tarfile.FilterError(f"unexpected member in CLI cache archive: {member.name}")
    if member.issym():
        link_path = PurePosixPath(member.linkname)
        if link_path.is_absolute():
            raise tarfile.FilterError(f"absolute symlink in CLI cache archive: {member.name}")
        seen_non_parent = False
        for part in link_path.parts:
            if part == "..":
                if seen_non_parent:
                    raise tarfile.FilterError(f"non-canonical symlink in CLI cache archive: {member.name}")
            elif part != ".":
                seen_non_parent = True
    if member.size < 0:
        raise tarfile.FilterError(f"negative member size: {member.name}")
    total_bytes += member.size
    if total_bytes > max_bytes:
        raise tarfile.FilterError("extracted CLI cache archive exceeds size limit")
    return tarfile.data_filter(member, destination)

with tarfile.open(fileobj=sys.stdin.buffer, mode="r|") as archive:
    archive.extractall(dest, filter=safe_cli_filter)

# Consume trailing tar padding so zstd verifies the frame checksum and exits cleanly.
drained = 0
while True:
    chunk = sys.stdin.buffer.read(65536)
    if not chunk:
        break
    drained += len(chunk)
    if drained > 1048576:
        raise RuntimeError("excess trailing data after tar EOF")

# Verify all extracted symlinks (including out-of-order chains) resolve inside dest.
dest_real = os.path.realpath(dest)
for root_dir, dirnames, filenames in os.walk(dest_real, followlinks=False):
    for entry in dirnames + filenames:
        full_path = os.path.join(root_dir, entry)
        if os.path.islink(full_path):
            resolved = os.path.realpath(full_path)
            if os.path.commonpath([dest_real, resolved]) != dest_real:
                raise RuntimeError(f"symlink escapes destination: {full_path}")
' "$dest" "$MAX_EXTRACTED_BYTES"
}

do_restore() {
  emit_output "cache-key" "$R2_KEY"

  if verify_stamp "$INSTALL_DIR" && verify_installed "$INSTALL_DIR"; then
    info "Reusing already-installed subscription usage CLIs (${EXPECTED_STAMP})."
    emit_output "cache-hit" "true"
    emit_output "cache-status" "local-hit"
    return 0
  fi

  if ! r2_ready; then
    info "R2 credentials or tools unavailable; falling back to upstream install."
    emit_output "cache-hit" "false"
    emit_output "cache-status" "unavailable"
    return 0
  fi

  local archive="${WORK_DIR}/clis.tar.zst"
  if ! r2_get_object "$R2_KEY" "$archive"; then
    if jq -e '(.Error.Code // .Code) | IN("NoSuchKey", "404", "NotFound")' \
      "$WORK_DIR/get-object.err" >/dev/null 2>&1; then
      info "R2 cache miss (${R2_KEY})."
      emit_output "cache-hit" "false"
      emit_output "cache-status" "miss"
      return 0
    fi
    warn "R2 download failed (${R2_KEY}); falling back to upstream install."
    emit_output "cache-hit" "false"
    emit_output "cache-status" "download-failed"
    return 0
  fi

  local actual_size
  actual_size="$(stat -c '%s' "$archive")"
  if [ "$actual_size" -le 0 ] || [ "$actual_size" -gt "$MAX_ARCHIVE_BYTES" ]; then
    warn "R2 cache archive size (${actual_size} bytes) exceeds limit (${MAX_ARCHIVE_BYTES}); falling back to upstream install."
    emit_output "cache-hit" "false"
    emit_output "cache-status" "size-exceeded"
    return 0
  fi

  local staging="${WORK_DIR}/staging"
  mkdir -p "$staging"
  if ! extract_archive "$archive" "$staging" 2>"$WORK_DIR/extract.err"; then
    warn "R2 cache archive could not be safely extracted (${R2_KEY}); falling back to upstream install."
    emit_output "cache-hit" "false"
    emit_output "cache-status" "unsafe-archive"
    return 0
  fi

  if ! verify_stamp "$staging" || ! verify_installed "$staging"; then
    warn "R2 cache archive failed version verification (${R2_KEY}); falling back to upstream install."
    emit_output "cache-hit" "false"
    emit_output "cache-status" "verification-failed"
    return 0
  fi

  rm -rf -- "$INSTALL_DIR"
  mkdir -p "$(dirname "$INSTALL_DIR")"
  mv "$staging" "$INSTALL_DIR"
  info "Restored subscription usage CLIs from R2 (${actual_size} bytes, key=${R2_KEY})."
  emit_output "cache-hit" "true"
  emit_output "cache-status" "hit"
}

do_install() {
  local bin_dir="${INSTALL_DIR}/bin"
  local stamp_file="${INSTALL_DIR}/.installed-stamp"

  if verify_stamp "$INSTALL_DIR" && verify_installed "$INSTALL_DIR"; then
    info "Reusing verified subscription usage CLIs (${EXPECTED_STAMP})."
    return 0
  fi

  rm -rf -- "$INSTALL_DIR"
  mkdir -p "$bin_dir"

  # 1. Claude Code CLI (verify SHA-256 against official release manifest)
  local claude_base_url="https://downloads.claude.ai/claude-code-releases/${CLAUDE_CODE_VERSION}"
  curl -fsSL --retry 3 "${claude_base_url}/${CLAUDE_PLATFORM}/claude" -o "${WORK_DIR}/claude"
  local claude_checksum
  claude_checksum="$(
    curl -fsSL --retry 3 "${claude_base_url}/manifest.json" \
      | jq -er ".platforms[\"${CLAUDE_PLATFORM}\"].checksum"
  )"
  printf '%s  %s\n' "$claude_checksum" "${WORK_DIR}/claude" | sha256sum -c -
  install -m 0755 "${WORK_DIR}/claude" "${bin_dir}/claude"

  # 2. Antigravity CLI (verify SHA-512 against digest pinned in build-template.sh)
  curl -fsSL --retry 3 \
    "https://storage.googleapis.com/antigravity-public/antigravity-cli/${AGY_VERSION}-${AGY_BUILD}/${AGY_ASSET}" \
    -o "${WORK_DIR}/agy.tar.gz"
  printf '%s  %s\n' "$AGY_DIGEST" "${WORK_DIR}/agy.tar.gz" | sha512sum -c -
  tar -xzf "${WORK_DIR}/agy.tar.gz" -C "$WORK_DIR" antigravity
  install -m 0755 "${WORK_DIR}/antigravity" "${bin_dir}/agy"

  # 3. Codex CLI (isolated npm prefix inside INSTALL_DIR so the R2 archive is self-contained)
  mkdir -p "${INSTALL_DIR}/codex-npm"
  npm_config_audit=false npm install --prefix "${INSTALL_DIR}/codex-npm" --no-save --no-audit --no-fund "@openai/codex@${CODEX_CLI_VERSION}"
  ln -sf "../codex-npm/node_modules/.bin/codex" "${bin_dir}/codex"

  # 4. Grok CLI (verify SHA-256 against the same digest as the Guest image)
  curl -fsSL --retry 3 "https://x.ai/cli/grok-${GROK_VERSION}-linux-${GROK_ARCH}" -o "${WORK_DIR}/grok"
  printf '%s  %s\n' "$GROK_DIGEST" "${WORK_DIR}/grok" | sha256sum -c -
  install -m 0755 "${WORK_DIR}/grok" "${bin_dir}/grok"

  verify_installed "$INSTALL_DIR"
  printf '%s\n' "$EXPECTED_STAMP" > "$stamp_file"
  info "Installed and verified subscription usage CLIs (${EXPECTED_STAMP})."
}

do_publish() {
  emit_output "cache-key" "$R2_KEY"

  if ! r2_ready; then
    warn "R2 credentials or tools unavailable; skipping cache publish."
    emit_output "cache-status" "unavailable"
    return 0
  fi

  if ! verify_stamp "$INSTALL_DIR" || ! verify_installed "$INSTALL_DIR"; then
    warn "Installed subscription usage CLIs failed verification; skipping R2 publish."
    emit_output "cache-status" "invalid-install"
    return 0
  fi

  local archive="${WORK_DIR}/clis.tar.zst"
  if ! tar --hard-dereference -I "$ZSTD_COMPRESS_CMD" -cf "$archive" -C "$INSTALL_DIR" .; then
    warn "Failed to archive subscription usage CLIs; skipping R2 publish."
    emit_output "cache-status" "archive-failed"
    return 0
  fi

  local archive_size
  archive_size="$(stat -c '%s' "$archive")"
  if [ "$archive_size" -le 0 ] || [ "$archive_size" -gt "$MAX_ARCHIVE_BYTES" ]; then
    warn "CLI cache archive size (${archive_size} bytes) exceeds limit (${MAX_ARCHIVE_BYTES}); skipping R2 publish."
    emit_output "cache-status" "size-exceeded"
    return 0
  fi

  if ! r2_put_object "$archive" "$R2_KEY"; then
    if jq -e '(.Error.Code // .Code) | IN("PreconditionFailed", "412", "ConditionalRequestConflict")' \
      "$WORK_DIR/put-object.err" >/dev/null 2>&1; then
      info "Subscription usage CLI cache already exists in R2 (${R2_KEY})."
      emit_output "cache-status" "already-exists"
      return 0
    fi
    warn "Failed to publish subscription usage CLIs to R2 (${R2_KEY}); continuing."
    emit_output "cache-status" "upload-failed"
    return 0
  fi

  info "Published subscription usage CLIs to R2 (${archive_size} bytes, key=${R2_KEY})."
  emit_output "cache-status" "published"
}

case "$SUBCOMMAND" in
  restore) do_restore ;;
  install) do_install ;;
  publish) do_publish ;;
esac
