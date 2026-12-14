#!/bin/sh
# Install okou-node for Linux (x86_64, aarch64) or macOS (arm64, x86_64).
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh
#
# Environment overrides:
#   OKOU_NODE_VERSION      Pin a specific release version
#   OKOU_NODE_INSTALL_DIR  Destination directory (default: $HOME/.local/bin)
#   OKOU_NODE_BASE_URL     Override release asset base URL
#   OKOU_NODE_MANIFEST_URL Override .release-please-manifest.json URL
#   OKOU_NODE_VERIFY_ATTESTATION Set to 1 to require `gh attestation verify`
set -eu

REPO="okou-ai/okou"
VERSION="${OKOU_NODE_VERSION:-}"
INSTALL_DIR="${OKOU_NODE_INSTALL_DIR:-${HOME}/.local/bin}"
BASE_URL="${OKOU_NODE_BASE_URL:-}"
MANIFEST_URL="${OKOU_NODE_MANIFEST_URL:-https://raw.githubusercontent.com/${REPO}/main/.release-please-manifest.json}"
VERIFY_ATTESTATION="${OKOU_NODE_VERIFY_ATTESTATION:-0}"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --version)
      [ "$#" -ge 2 ] || { echo "install.sh: --version requires a value" >&2; exit 2; }
      VERSION="$2"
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
  curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh

Environment overrides:
  OKOU_NODE_VERSION      Pin a specific release version
  OKOU_NODE_INSTALL_DIR  Destination directory (default: $HOME/.local/bin)
  OKOU_NODE_BASE_URL     Override release asset base URL
  OKOU_NODE_MANIFEST_URL Override .release-please-manifest.json URL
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

AUTO_UPDATE=0
if [ -z "$VERSION" ] && [ -z "$BASE_URL" ] && [ -z "${OKOU_NODE_MANIFEST_URL:-}" ]; then
  AUTO_UPDATE=1
fi

if [ -z "$VERSION" ]; then
  manifest_body=$(curl -fsSL --retry 3 "$MANIFEST_URL") || {
    echo "install.sh: failed to fetch release manifest from ${MANIFEST_URL}" >&2
    exit 1
  }
  VERSION=$(printf '%s\n' "$manifest_body" | sed -n 's/.*"crates\/okou-node"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)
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
if [ -z "$BASE_URL" ]; then
  BASE_URL="https://github.com/${REPO}/releases/download/okou-node-v${VERSION}"
fi
BASE_URL=$(printf '%s' "$BASE_URL" | sed 's:/*$::')

TMP_DIR=$(mktemp -d)
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT INT TERM

echo "Downloading okou-node v${VERSION} (${OS}/${ARCH})..."
curl -fsSL --retry 3 "${BASE_URL}/${ASSET}" -o "${TMP_DIR}/${ASSET}"
curl -fsSL --retry 3 "${BASE_URL}/SHA256SUMS" -o "${TMP_DIR}/SHA256SUMS"

EXPECTED_SHA=$(awk -v target="$ASSET" '
  {
    name = $2
    sub(/^\*/, "", name)
    if (name == target) {
      print $1
      exit
    }
  }
' "${TMP_DIR}/SHA256SUMS")

if [ -z "$EXPECTED_SHA" ]; then
  echo "install.sh: ${ASSET} not found in SHA256SUMS" >&2
  exit 1
fi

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
elif [ -z "${OKOU_NODE_BASE_URL:-}" ] && command -v gh >/dev/null 2>&1; then
  if gh attestation verify "${TMP_DIR}/${ASSET}" --repo "${REPO}" >/dev/null 2>&1; then
    echo "Verified GitHub build provenance attestation."
  fi
fi

mkdir -p "$INSTALL_DIR"
chmod 755 "${TMP_DIR}/${ASSET}"
mv -f "${TMP_DIR}/${ASSET}" "${INSTALL_DIR}/okou-node"
if [ "$AUTO_UPDATE" = 1 ]; then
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
echo "  okou-node login    # authorize this host in your browser"
echo "  okou-node run      # run in the foreground"
echo "  okou-node install  # install user background service (systemd / launchd)"
