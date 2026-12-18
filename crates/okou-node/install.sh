#!/bin/sh
# Install okou-node for Linux (x86_64, aarch64) or macOS (arm64, x86_64).
#
# Usage:
#   curl -fsSL https://node.okou.ai | sh
#
# Environment overrides:
#   OKOU_NODE_VERSION            Pin a specific release version
#   OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
#   OKOU_NODE_BASE_URL           Override single-release asset base URL
#   OKOU_NODE_MANIFEST_URL       Override release manifest.json URL
#   OKOU_NODE_RELEASE_URL_PREFIX Override release download URL prefix
#   OKOU_NODE_VERIFY_ATTESTATION Set to 1 to require `gh attestation verify`
set -eu

REPO="okou-ai/okou"
VERSION="${OKOU_NODE_VERSION:-}"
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

Environment overrides:
  OKOU_NODE_VERSION            Pin a specific release version
  OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
  OKOU_NODE_BASE_URL           Override single-release asset base URL
  OKOU_NODE_MANIFEST_URL       Override release manifest.json URL
  OKOU_NODE_RELEASE_URL_PREFIX Override release download URL prefix
  OKOU_NODE_VERIFY_ATTESTATION Set to 1 to require `gh attestation verify`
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
        echo "install.sh: unsupported Linux architecture: ${ARCH_RAW}" >&2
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
        echo "install.sh: unsupported macOS architecture: ${ARCH_RAW}" >&2
        exit 1
        ;;
    esac
    ;;
  *)
    echo "install.sh: unsupported operating system: ${OS_RAW}" >&2
    exit 1
    ;;
esac

# Only official unpinned installs may replace themselves when registration requires it.
REQUIRED_UPDATES=0
if [ "$EXPLICIT_VERSION" = "0" ] && [ -z "${OKOU_NODE_BASE_URL:-}" ] && [ -z "${OKOU_NODE_MANIFEST_URL:-}" ] && [ -z "${OKOU_NODE_RELEASE_URL_PREFIX:-}" ]; then
  REQUIRED_UPDATES=1
fi

parse_manifest_version() {
  _manifest_one_line=$(printf '%s' "$1" | tr '\r\n' '  ')
  if ! printf '%s\n' "$_manifest_one_line" | grep -Eq '"schemaVersion"[[:space:]]*:[[:space:]]*1([[:space:]]*[,}])'; then
    return 1
  fi
  printf '%s\n' "$_manifest_one_line" | sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\)".*/\1/p' | head -n 1
}

if [ "$EXPLICIT_VERSION" = "0" ]; then
  manifest_body=$(curl -fsSL --retry 3 "$MANIFEST_URL") || {
    echo "install.sh: failed to fetch release manifest from ${MANIFEST_URL}" >&2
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
    echo "install.sh: failed to download ${_dl_url} (curl exit ${_dl_rc})" >&2
    return 1
  fi
  if [ "$_dl_code" != "200" ]; then
    rm -f "$_dl_dest"
    echo "install.sh: failed to download ${_dl_url} (HTTP ${_dl_code})" >&2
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

echo "Downloading okou-node v${VERSION} (${OS}/${ARCH})..."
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
  echo "install.sh: checksum mismatch for ${ASSET}" >&2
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
mv -f "$STAGED_BIN" "${INSTALL_DIR}/okou-node"
STAGED_BIN=""
if [ "$REQUIRED_UPDATES" = 1 ]; then
  touch "${INSTALL_DIR}/.okou-node-auto-update"
else
  rm -f "${INSTALL_DIR}/.okou-node-auto-update"
fi

# Existing services and scripts may still start the previous executable path.
if [ -f "${INSTALL_DIR}/okou-gateway" ]; then
  ln -sf okou-node "${INSTALL_DIR}/okou-gateway"
fi

echo "Installed okou-node to ${INSTALL_DIR}/okou-node"
"${INSTALL_DIR}/okou-node" --version 2>/dev/null || true

case ":${PATH}:" in
  *":${INSTALL_DIR}:"*) ;;
  *)
    echo ""
    echo "Add ${INSTALL_DIR} to your PATH to run okou-node directly:"
    echo "  export PATH=\"${INSTALL_DIR}:\$PATH\""
    ;;
esac

echo ""
echo "Next steps:"
echo "  \"${INSTALL_DIR}/okou-node\" login    # authorize this host in your browser"
echo "  \"${INSTALL_DIR}/okou-node\" install  # start the user service and verify connectivity"
echo "For foreground use instead of install: \"${INSTALL_DIR}/okou-node\" run"
