#!/usr/bin/env bash
set -euo pipefail

# Install and verify the exact Claude Code, Codex, and Antigravity CLIs pinned
# in crates/runner/scripts/build-template.sh for the loopback wire-parity E2E test.
#
# Usage:
#   .github/scripts/checks/install-subscription-usage-clis.sh <install-dir>
#
# Dependencies:
#   bash, awk, sed, curl, jq, sha256sum, sha512sum, tar, install, npm, dpkg
#
# Outputs:
#   - <install-dir>/bin/{claude,codex,agy}
#   - <install-dir>/codex-npm (isolated npm prefix for @openai/codex)
#   - <install-dir>/.installed-stamp
#
# Exit codes:
#   0 - CLIs installed (or valid cache reused) and verified against pinned versions
#   1 - Download, checksum verification, version parsing, or binary check failed
#   2 - Missing or unsafe <install-dir> argument
if [ $# -ne 1 ] || [ -z "$1" ]; then
  echo "Usage: $0 <install-dir>" >&2
  exit 2
fi

INSTALL_DIR="$1"
while [ "$INSTALL_DIR" != "/" ] && [ "${INSTALL_DIR%/}" != "$INSTALL_DIR" ]; do
  INSTALL_DIR="${INSTALL_DIR%/}"
done
case "$INSTALL_DIR" in
  ""|"/"|"."|"..")
    echo "Refusing unsafe install directory: $1" >&2
    exit 2
    ;;
esac
BIN_DIR="${INSTALL_DIR}/bin"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
BUILD_TEMPLATE="${REPO_ROOT}/crates/runner/scripts/build-template.sh"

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
    $0 ~ "^[[:space:]]*" arch "\\)" { in_block = 1; next }
    in_block && /^[[:space:]]*digest=/ {
      sub(/^[[:space:]]*digest=/, "")
      print
      exit
    }
    in_block && /;;/ { in_block = 0 }
  ' "$BUILD_TEMPLATE")
  if [ -z "$value" ]; then
    echo "Failed to parse Antigravity SHA-512 digest for ${arch} from ${BUILD_TEMPLATE}" >&2
    exit 1
  fi
  printf '%s' "$value"
}

CLAUDE_CODE_VERSION="$(extract_var CLAUDE_CODE_VERSION)"
CODEX_CLI_VERSION="$(extract_var CODEX_CLI_VERSION)"
AGY_VERSION="$(extract_var AGY_VERSION)"
AGY_BUILD="$(extract_var AGY_BUILD)"

ARCH="$(dpkg --print-architecture)"
case "$ARCH" in
  amd64)
    CLAUDE_PLATFORM="linux-x64"
    AGY_ASSET="linux-x64/cli_linux_x64.tar.gz"
    AGY_DIGEST="$(extract_agy_digest amd64)"
    ;;
  arm64)
    CLAUDE_PLATFORM="linux-arm64"
    AGY_ASSET="linux-arm/cli_linux_arm64.tar.gz"
    AGY_DIGEST="$(extract_agy_digest arm64)"
    ;;
  *)
    echo "Unsupported architecture: ${ARCH}" >&2
    exit 1
    ;;
esac

STAMP_FILE="${INSTALL_DIR}/.installed-stamp"
EXPECTED_STAMP="arch=${ARCH};claude=${CLAUDE_CODE_VERSION};codex=${CODEX_CLI_VERSION};agy=${AGY_VERSION}-${AGY_BUILD}"

verify_installed() {
  local codex_out claude_out agy_out
  [ -x "${BIN_DIR}/claude" ] || return 1
  [ -x "${BIN_DIR}/codex" ] || return 1
  [ -x "${BIN_DIR}/agy" ] || return 1

  codex_out="$("${BIN_DIR}/codex" --version)"
  [ "$codex_out" = "codex-cli ${CODEX_CLI_VERSION}" ] || return 1

  claude_out="$("${BIN_DIR}/claude" --version)"
  case "$claude_out" in
    "${CLAUDE_CODE_VERSION}"|"${CLAUDE_CODE_VERSION} "*) ;;
    *) return 1 ;;
  esac

  agy_out="$(AGY_CLI_DISABLE_AUTO_UPDATE=true "${BIN_DIR}/agy" --version)"
  [ "$agy_out" = "$AGY_VERSION" ] || return 1
}

if [ -f "$STAMP_FILE" ] && [ "$(cat "$STAMP_FILE")" = "$EXPECTED_STAMP" ] && verify_installed; then
  echo "Reusing cached subscription usage CLIs (${EXPECTED_STAMP})"
  exit 0
fi

rm -rf "$INSTALL_DIR"
mkdir -p "$BIN_DIR"

WORK_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

# 1. Claude Code CLI (verify SHA-256 against official release manifest)
CLAUDE_BASE_URL="https://downloads.claude.ai/claude-code-releases/${CLAUDE_CODE_VERSION}"
curl -fsSL --retry 3 "${CLAUDE_BASE_URL}/${CLAUDE_PLATFORM}/claude" -o "${WORK_DIR}/claude"
CLAUDE_CHECKSUM="$(
  curl -fsSL --retry 3 "${CLAUDE_BASE_URL}/manifest.json" \
    | jq -er ".platforms[\"${CLAUDE_PLATFORM}\"].checksum"
)"
printf '%s  %s\n' "$CLAUDE_CHECKSUM" "${WORK_DIR}/claude" | sha256sum -c -
install -m 0755 "${WORK_DIR}/claude" "${BIN_DIR}/claude"

# 2. Antigravity CLI (verify SHA-512 against digest pinned in build-template.sh)
curl -fsSL --retry 3 \
  "https://storage.googleapis.com/antigravity-public/antigravity-cli/${AGY_VERSION}-${AGY_BUILD}/${AGY_ASSET}" \
  -o "${WORK_DIR}/agy.tar.gz"
printf '%s  %s\n' "$AGY_DIGEST" "${WORK_DIR}/agy.tar.gz" | sha512sum -c -
tar -xzf "${WORK_DIR}/agy.tar.gz" -C "$WORK_DIR" antigravity
install -m 0755 "${WORK_DIR}/antigravity" "${BIN_DIR}/agy"

# 3. Codex CLI (isolated npm prefix inside INSTALL_DIR so actions/cache keeps it self-contained)
mkdir -p "${INSTALL_DIR}/codex-npm"
npm_config_audit=false npm install --prefix "${INSTALL_DIR}/codex-npm" --no-save --no-audit --no-fund "@openai/codex@${CODEX_CLI_VERSION}"
ln -sf "../codex-npm/node_modules/.bin/codex" "${BIN_DIR}/codex"

verify_installed
printf '%s\n' "$EXPECTED_STAMP" > "$STAMP_FILE"
echo "Installed and verified subscription usage CLIs (${EXPECTED_STAMP})"
