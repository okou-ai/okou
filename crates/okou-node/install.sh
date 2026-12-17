#!/bin/sh
# Install okou-node for Linux (x86_64, aarch64) or macOS (arm64, x86_64).
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh
#
# Environment overrides:
#   OKOU_NODE_VERSION            Pin a specific release version
#   OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
#   OKOU_NODE_BASE_URL           Override single-release asset base URL (disables fallback)
#   OKOU_NODE_MANIFEST_URL       Override .release-please-manifest.json URL
#   OKOU_NODE_RELEASE_URL_PREFIX Override GitHub release download URL prefix
#   OKOU_NODE_REFS_URL           Override GitHub tag refs API URL for 404 fallback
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
MANIFEST_URL="${OKOU_NODE_MANIFEST_URL:-https://raw.githubusercontent.com/${REPO}/main/.release-please-manifest.json}"
RELEASE_URL_PREFIX="${OKOU_NODE_RELEASE_URL_PREFIX:-https://github.com/${REPO}/releases/download}"
REFS_URL="${OKOU_NODE_REFS_URL:-https://api.github.com/repos/${REPO}/git/matching-refs/tags/okou-node-v}"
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
  curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh

Environment overrides:
  OKOU_NODE_VERSION            Pin a specific release version
  OKOU_NODE_INSTALL_DIR        Destination directory (default: $HOME/.local/bin)
  OKOU_NODE_BASE_URL           Override single-release asset base URL (disables fallback)
  OKOU_NODE_MANIFEST_URL       Override .release-please-manifest.json URL
  OKOU_NODE_RELEASE_URL_PREFIX Override GitHub release download URL prefix
  OKOU_NODE_REFS_URL           Override GitHub tag refs API URL for 404 fallback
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
if [ "$EXPLICIT_VERSION" = "0" ] && [ -z "${OKOU_NODE_BASE_URL:-}" ] && [ -z "${OKOU_NODE_MANIFEST_URL:-}" ] && [ -z "${OKOU_NODE_RELEASE_URL_PREFIX:-}" ] && [ -z "${OKOU_NODE_REFS_URL:-}" ]; then
  REQUIRED_UPDATES=1
fi

VERSION_FROM_MANIFEST=0
if [ "$EXPLICIT_VERSION" = "0" ]; then
  manifest_body=$(curl -fsSL --retry 3 "$MANIFEST_URL") || {
    echo "install.sh: failed to fetch release manifest from ${MANIFEST_URL}" >&2
    exit 1
  }
  VERSION=$(printf '%s\n' "$manifest_body" | sed -n 's/.*"crates\/okou-node"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)
  if [ -z "$VERSION" ]; then
    echo "install.sh: could not determine latest okou-node version from manifest" >&2
    exit 1
  fi
  VERSION_FROM_MANIFEST=1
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
  INITIAL_BASE_URL="$BASE_URL"
else
  INITIAL_BASE_URL="${RELEASE_URL_PREFIX}/okou-node-v${VERSION}"
fi

CAN_FALLBACK=0
if [ "$VERSION_FROM_MANIFEST" = "1" ] && [ -z "${OKOU_NODE_BASE_URL:-}" ]; then
  CAN_FALLBACK=1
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

# Download $1 into $2.
# Returns 0 on HTTP 200, 4 on HTTP 404, and 1 on transport or other HTTP errors.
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
  case "$_dl_code" in
    200)
      return 0
      ;;
    404)
      rm -f "$_dl_dest"
      return 4
      ;;
    *)
      rm -f "$_dl_dest"
      echo "install.sh: failed to download ${_dl_url} (HTTP ${_dl_code})" >&2
      return 1
      ;;
  esac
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

# Fetch SHA256SUMS first, confirm it lists $ASSET, then download $ASSET from $1.
# Returns 0 on success (sets EXPECTED_SHA), 4 on 404/missing asset (sets
# LAST_MISSING_REASON), and 1 on any non-404 HTTP or curl transport error.
try_release_assets() {
  _try_base="$1"
  EXPECTED_SHA=""
  LAST_MISSING_REASON=""

  _try_rc=0
  download_file "${_try_base}/SHA256SUMS" "${TMP_DIR}/SHA256SUMS" || _try_rc=$?
  if [ "$_try_rc" -eq 4 ]; then
    LAST_MISSING_REASON="install.sh: failed to download ${_try_base}/SHA256SUMS (HTTP 404)"
    return 4
  elif [ "$_try_rc" -ne 0 ]; then
    return 1
  fi

  EXPECTED_SHA=$(extract_expected_sha "$ASSET" "${TMP_DIR}/SHA256SUMS")
  if [ -z "$EXPECTED_SHA" ]; then
    LAST_MISSING_REASON="install.sh: ${ASSET} not found in SHA256SUMS"
    return 4
  fi

  _try_rc=0
  download_file "${_try_base}/${ASSET}" "${TMP_DIR}/${ASSET}" || _try_rc=$?
  if [ "$_try_rc" -eq 4 ]; then
    LAST_MISSING_REASON="install.sh: failed to download ${_try_base}/${ASSET} (HTTP 404)"
    return 4
  elif [ "$_try_rc" -ne 0 ]; then
    return 1
  fi

  return 0
}

# Query REFS_URL for stable semver okou-node-v<major>.<minor>.<patch> tags and
# write deduplicated versions sorted numerically descending to $1.
fetch_fallback_candidates() {
  _refs_out="$1"
  _refs_json="${TMP_DIR}/refs.json"
  rm -f "$_refs_json" "$_refs_out"

  _refs_rc=0
  _refs_code=$(curl -sSL --retry 3 -H "Accept: application/vnd.github+json" -o "$_refs_json" -w '%{http_code}' "$REFS_URL") || _refs_rc=$?
  if [ "$_refs_rc" -ne 0 ]; then
    rm -f "$_refs_json"
    echo "install.sh: okou-node v${MANIFEST_VERSION} release assets are not ready yet and fallback tag lookup failed (curl exit ${_refs_rc})" >&2
    echo "install.sh: retry later or pin a version with --version <ver> or OKOU_NODE_VERSION=<ver>" >&2
    return 1
  fi
  if [ "$_refs_code" != "200" ]; then
    rm -f "$_refs_json"
    echo "install.sh: okou-node v${MANIFEST_VERSION} release assets are not ready yet and fallback tag lookup failed (HTTP ${_refs_code} from ${REFS_URL})" >&2
    echo "install.sh: retry later or pin a version with --version <ver> or OKOU_NODE_VERSION=<ver>" >&2
    return 1
  fi

  awk '
    BEGIN { RS = "," }
    {
      if (match($0, /(^|[{ \t\r\n])"ref"[ \t\r\n]*:[ \t\r\n]*"refs\/tags\/okou-node-v[0-9]+\.[0-9]+\.[0-9]+"/)) {
        s = substr($0, RSTART, RLENGTH)
        if (match(s, /[0-9]+\.[0-9]+\.[0-9]+/)) {
          print substr(s, RSTART, RLENGTH)
        }
      }
    }
  ' "$_refs_json" | LC_ALL=C sort -t. -k1,1nr -k2,2nr -k3,3nr | uniq > "$_refs_out"
}

MANIFEST_VERSION="$VERSION"
echo "Downloading okou-node v${VERSION} (${OS}/${ARCH})..."
initial_rc=0
try_release_assets "$INITIAL_BASE_URL" || initial_rc=$?

if [ "$initial_rc" -eq 4 ]; then
  if [ "$CAN_FALLBACK" != "1" ]; then
    echo "$LAST_MISSING_REASON" >&2
    exit 1
  fi

  # Bounded fallback (surface: install.sh -> GitHub Releases asset publication):
  # release-please updates .release-please-manifest.json on main ~10-15 minutes
  # before publish-okou-node-release finishes uploading binaries and SHA256SUMS.
  # Unpinned default installs fall back on 404/missing platform asset only;
  # remove if okou-node adopts a publish-after-verify release manifest.
  MANIFEST_MISSING_REASON="$LAST_MISSING_REASON"
  CANDIDATES_FILE="${TMP_DIR}/candidates.txt"
  fetch_fallback_candidates "$CANDIDATES_FILE"

  RESOLVED=0
  PROBED=0
  while IFS= read -r candidate; do
    [ -n "$candidate" ] || continue
    if [ "$candidate" = "$MANIFEST_VERSION" ]; then
      continue
    fi
    if [ "$PROBED" -ge 10 ]; then
      break
    fi
    PROBED=$((PROBED + 1))

    probe_rc=0
    try_release_assets "${RELEASE_URL_PREFIX}/okou-node-v${candidate}" || probe_rc=$?
    if [ "$probe_rc" -eq 0 ]; then
      VERSION="$candidate"
      RESOLVED=1
      break
    elif [ "$probe_rc" -eq 4 ]; then
      continue
    else
      exit 1
    fi
  done < "$CANDIDATES_FILE"

  if [ "$RESOLVED" != "1" ]; then
    echo "install.sh: okou-node v${MANIFEST_VERSION} release assets are unavailable (${MANIFEST_MISSING_REASON#install.sh: }) and no fallback release had complete assets for ${ASSET}" >&2
    echo "install.sh: retry later or pin a version with --version <ver> or OKOU_NODE_VERSION=<ver>" >&2
    exit 1
  fi

  echo "okou-node v${MANIFEST_VERSION} release assets are not ready yet; falling back to v${VERSION}"
elif [ "$initial_rc" -ne 0 ]; then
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
elif [ -z "${OKOU_NODE_BASE_URL:-}" ] && [ -z "${OKOU_NODE_RELEASE_URL_PREFIX:-}" ] && command -v gh >/dev/null 2>&1; then
  if gh attestation verify "${TMP_DIR}/${ASSET}" --repo "${REPO}" >/dev/null 2>&1; then
    echo "Verified GitHub build provenance attestation."
  fi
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
