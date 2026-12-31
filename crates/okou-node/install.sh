#!/bin/sh
# Install okou-node for Linux (x86_64, aarch64) or macOS (arm64, x86_64).
#
# Usage:
#   curl -fsSL https://node.okou.ai | sh
#
# Environment overrides:
#   OKOU_NODE_VERSION            Select a version for this installation
#   OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
#   OKOU_NODE_BASE_URL           Override single-release asset base URL
#   OKOU_NODE_MANIFEST_URL       Override release manifest.json URL
#   OKOU_NODE_RELEASE_URL_PREFIX Override release download URL prefix
#   OKOU_NODE_VERIFY_ATTESTATION Set to 1 to require `gh attestation verify`
set -eu

REPO="okou-ai/okou"
VERSION="${OKOU_NODE_VERSION:-}"
INSTALL_ONLY=0
case "${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}" in
  zh*) CHINESE=1 ;;
  *) CHINESE=0 ;;
esac
say() {
  if [ "$CHINESE" = 1 ]; then printf '%s\n' "$2"; else printf '%s\n' "$1"; fi
}
EXPLICIT_VERSION=0
if [ -n "$VERSION" ]; then
  EXPLICIT_VERSION=1
fi
INSTALL_DIR="${OKOU_NODE_INSTALL_DIR:-${HOME}/.local/bin}"
BASE_URL="${OKOU_NODE_BASE_URL:-}"
MANIFEST_URL="${OKOU_NODE_MANIFEST_URL:-https://static.okou.io/node-updates/okou/manifest.json}"
RELEASE_URL_PREFIX="${OKOU_NODE_RELEASE_URL_PREFIX:-https://static.okou.io/node-updates/okou/releases}"
VERIFY_ATTESTATION="${OKOU_NODE_VERIFY_ATTESTATION:-0}"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --install-only) INSTALL_ONLY=1; shift ;;
    --version)
      [ "$#" -ge 2 ] || { echo "install.sh: --version requires a value" >&2; exit 2; }
      VERSION="$2"
      EXPLICIT_VERSION=1
      shift 2
      ;;
    --dir)
      [ "$#" -ge 2 ] || { echo "install.sh: --dir requires a value" >&2; exit 2; }
      INSTALL_DIR="$2"
      shift 2
      ;;
    --verify-attestation)
      VERIFY_ATTESTATION=1
      shift 1
      ;;
    -h|--help)
      cat <<'EOF'
Install okou-node for Linux (x86_64, aarch64) or macOS (arm64, x86_64).

Usage:
  curl -fsSL https://node.okou.ai | sh
  curl -fsSL https://node.okou.ai | sh -s -- --install-only

Environment overrides:
  OKOU_NODE_VERSION            Select a version for this installation
  OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
  OKOU_NODE_BASE_URL           Override single-release asset base URL
  OKOU_NODE_MANIFEST_URL       Override release manifest.json URL
  OKOU_NODE_RELEASE_URL_PREFIX Override release download URL prefix
  OKOU_NODE_VERIFY_ATTESTATION Set to 1 to require `gh attestation verify`

Version and URL overrides apply only to this installation.
Later updates use the official release feed.
EOF
      exit 0
      ;;
    *)
      echo "install.sh: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || {
    echo "install.sh: required command not found: $1" >&2
    exit 1
  }
}

require_cmd curl

OS_RAW=$(uname -s)
ARCH_RAW=$(uname -m)

case "$OS_RAW" in
  Linux)
    OS="linux"
    case "$ARCH_RAW" in
      x86_64|amd64) ARCH="x86_64" ;;
      aarch64|arm64) ARCH="aarch64" ;;
      *)
        say "Unsupported processor: $ARCH_RAW. Use ARM64 or x86_64." "暂不支持 $ARCH_RAW 处理器，请使用 ARM64 或 x86_64。" >&2
        exit 1
        ;;
    esac
    ;;
  Darwin)
    OS="darwin"
    case "$ARCH_RAW" in
      arm64|aarch64) ARCH="arm64" ;;
      x86_64|amd64) ARCH="x86_64" ;;
      *)
        say "Unsupported processor: $ARCH_RAW. Use ARM64 or x86_64." "暂不支持 $ARCH_RAW 处理器，请使用 ARM64 或 x86_64。" >&2
        exit 1
        ;;
    esac
    ;;
  *)
    say "Okou Node requires macOS or Linux." "Okou Node 仅支持 macOS 或 Linux。" >&2
    exit 1
    ;;
esac

parse_manifest_version() {
  _manifest_one_line=$(printf '%s' "$1" | tr '\r\n' '  ')
  if ! printf '%s\n' "$_manifest_one_line" | grep -Eq '"schemaVersion"[[:space:]]*:[[:space:]]*1([[:space:]]*[,}])'; then
    return 1
  fi
  printf '%s\n' "$_manifest_one_line" | sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\)".*/\1/p' | head -n 1
}
if [ "$EXPLICIT_VERSION" = "0" ]; then
  manifest_body=$(curl -fsSL --retry 3 "$MANIFEST_URL") || {
    say "Could not check for updates. Check your connection and try again." "无法获取最新版本，请检查网络后重试。" >&2
    exit 1
  }
  VERSION=$(parse_manifest_version "$manifest_body" || true)
  if [ -z "$VERSION" ]; then
    echo "install.sh: could not determine latest okou-node version from manifest" >&2
    exit 1
  fi
fi

# Strip optional leading "v" and validate semver format.
VERSION=$(printf '%s' "$VERSION" | sed 's/^v//')
case "$VERSION" in
  *[!0-9.a-zA-Z-]*|"")
    echo "install.sh: invalid version: ${VERSION}" >&2
    exit 1
    ;;
esac

ASSET="okou-node-${OS}-${ARCH}"
RELEASE_URL_PREFIX=$(printf '%s' "$RELEASE_URL_PREFIX" | sed 's:/*$::')
if [ -n "$BASE_URL" ]; then
  BASE_URL=$(printf '%s' "$BASE_URL" | sed 's:/*$::')
  RELEASE_BASE_URL="$BASE_URL"
else
  RELEASE_BASE_URL="${RELEASE_URL_PREFIX}/v${VERSION}"
fi

TMP_DIR=$(mktemp -d)
STAGED_BIN=""
cleanup() {
  rm -rf "$TMP_DIR"
  if [ -n "$STAGED_BIN" ]; then
    rm -f "$STAGED_BIN"
  fi
}
trap cleanup EXIT INT TERM

# Download $1 into $2 and require HTTP 200.
download_file() {
  _dl_url="$1"
  _dl_dest="$2"
  rm -f "$_dl_dest"
  _dl_rc=0
  _dl_code=$(curl -sSL --retry 3 -o "$_dl_dest" -w '%{http_code}' "$_dl_url") || _dl_rc=$?
  if [ "$_dl_rc" -ne 0 ]; then
    rm -f "$_dl_dest"
    say "Download failed (curl $_dl_rc). Check your connection and try again." "下载失败（curl ${_dl_rc}），请检查网络后重试。" >&2
    return 1
  fi
  if [ "$_dl_code" != "200" ]; then
    rm -f "$_dl_dest"
    say "Download failed (HTTP $_dl_code). Please try again." "下载失败（HTTP ${_dl_code}），请重试。" >&2
    return 1
  fi
  return 0
}

extract_expected_sha() {
  awk -v target="$1" '
    {
      name = $2
      sub(/^\*/, "", name)
      if (name == target) {
        print $1
        exit
      }
    }
  ' "$2"
}

say "Downloading Okou Node ${VERSION}…" "正在下载 Okou Node ${VERSION}…"
download_file "${RELEASE_BASE_URL}/SHA256SUMS" "${TMP_DIR}/SHA256SUMS"
EXPECTED_SHA=$(extract_expected_sha "$ASSET" "${TMP_DIR}/SHA256SUMS")
if [ -z "$EXPECTED_SHA" ]; then
  echo "install.sh: ${ASSET} not found in SHA256SUMS" >&2
  exit 1
fi
download_file "${RELEASE_BASE_URL}/${ASSET}" "${TMP_DIR}/${ASSET}"

if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL_SHA=$(sha256sum "${TMP_DIR}/${ASSET}" | awk '{print $1}')
elif command -v shasum >/dev/null 2>&1; then
  ACTUAL_SHA=$(shasum -a 256 "${TMP_DIR}/${ASSET}" | awk '{print $1}')
else
  echo "install.sh: neither sha256sum nor shasum is available to verify checksum" >&2
  exit 1
fi

if [ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]; then
  say "Verification failed (checksum mismatch). Installation stopped. Download again." "文件校验失败，安装已停止。请重新下载。" >&2
  echo "  expected: ${EXPECTED_SHA}" >&2
  echo "  actual:   ${ACTUAL_SHA}" >&2
  exit 1
fi

if [ "$VERIFY_ATTESTATION" = "1" ]; then
  require_cmd gh
  echo "Verifying GitHub build provenance attestation..."
  gh attestation verify "${TMP_DIR}/${ASSET}" --repo "${REPO}"
fi

mkdir -p "$INSTALL_DIR"
STAGED_BIN=$(mktemp "${INSTALL_DIR}/.okou-node.tmp.XXXXXX")
cp "${TMP_DIR}/${ASSET}" "$STAGED_BIN"
chmod 755 "$STAGED_BIN"
# Check the verified executable before replacing a working installation.
# The selected release advertises the commands it supports through top-level help.
commands=$("$STAGED_BIN" --help </dev/null) || {
  say "Okou Node could not start. Check system compatibility and try again." "Okou Node 无法启动，请检查系统兼容性后重试。" >&2
  exit 1
}
mv -f "$STAGED_BIN" "${INSTALL_DIR}/okou-node"
STAGED_BIN=""

node="$INSTALL_DIR/okou-node"
say "✓ Installed Okou Node $VERSION" "✓ Okou Node $VERSION 安装成功"

# Keep stdin for sh until EOF. Only offer an advertised setup command.
if [ "$INSTALL_ONLY" = 0 ] && [ -z "${CI:-}" ] && [ -t 1 ] && [ -t 2 ] &&
   ( : </dev/tty ) 2>/dev/null &&
   printf '%s\n' "$commands" | grep -Eq '^[[:space:]]+setup([[:space:]]|$)'; then
  "$node" setup </dev/tty
else
  if [ "$(command -v okou-node || true)" = "$node" ]; then
    command_name=okou-node
  else
    command_name=$(printf "'%s'" "$(printf '%s' "$node" | sed "s/'/'\\\\''/g")")
  fi
  say "To connect this computer, run:" "连接这台电脑，请依次运行："
  printf '  %s login\n  %s install\n' "$command_name" "$command_name"
fi
