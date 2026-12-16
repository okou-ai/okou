#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$PKG_DIR/../../.." && pwd)"

EXPECTED_WASM_BINDGEN_VERSION="$(
  awk '
    $0 == "name = \"wasm-bindgen\"" { found = 1; next }
    found && $1 == "version" { gsub(/"/, "", $3); print $3; exit }
  ' "$REPO_ROOT/crates/Cargo.lock"
)"
EXPECTED_WASM_OPT_VERSION="123"

if [[ -z "$EXPECTED_WASM_BINDGEN_VERSION" ]]; then
  echo "Failed to determine pinned wasm-bindgen version from crates/Cargo.lock" >&2
  exit 1
fi

ACTUAL_WASM_BINDGEN_VERSION="$(wasm-bindgen --version | awk '{print $2}')"
if [[ "$ACTUAL_WASM_BINDGEN_VERSION" != "$EXPECTED_WASM_BINDGEN_VERSION" ]]; then
  echo "wasm-bindgen version mismatch: expected $EXPECTED_WASM_BINDGEN_VERSION (from crates/Cargo.lock), got $ACTUAL_WASM_BINDGEN_VERSION" >&2
  exit 1
fi

ACTUAL_WASM_OPT_VERSION="$(wasm-opt --version | awk '{print $3}')"
if [[ "$ACTUAL_WASM_OPT_VERSION" != "$EXPECTED_WASM_OPT_VERSION" ]]; then
  echo "wasm-opt version mismatch: expected $EXPECTED_WASM_OPT_VERSION, got $ACTUAL_WASM_OPT_VERSION" >&2
  exit 1
fi

OUT_TMP="$(mktemp -d "${TMPDIR:-/tmp}/okou-tunnel-wasm-bindgen.XXXXXX")"
trap 'rm -rf "$OUT_TMP"' EXIT
mkdir -p "$PKG_DIR/dist"

CARGO_HOME_DIR="${CARGO_HOME:-$HOME/.cargo}"
SYSROOT_DIR="${WASM_SYSROOT:-$(rustc --print sysroot)}"

# rustc evaluates --remap-path-prefix in reverse order (last match wins), so
# list the broadest prefix ($HOME) first and the specific prefixes last.
WASM_RUSTFLAGS="--cfg getrandom_backend=\"wasm_js\""
if [[ -n "${HOME:-}" ]]; then
  WASM_RUSTFLAGS+=" --remap-path-prefix=${HOME}=/home"
fi
WASM_RUSTFLAGS+=" --remap-path-prefix=${SYSROOT_DIR}=/rustup"
WASM_RUSTFLAGS+=" --remap-path-prefix=${CARGO_HOME_DIR}=/cargo"
WASM_RUSTFLAGS+=" --remap-path-prefix=${REPO_ROOT}=/workspace"
if [[ -n "${WASM_SYSROOT:-}" ]]; then
  WASM_RUSTFLAGS+=" --sysroot ${WASM_SYSROOT}"
fi

WASM_CFLAGS="-ffile-prefix-map=${CARGO_HOME_DIR}=/cargo -ffile-prefix-map=${REPO_ROOT}=/workspace"

(
  cd "$REPO_ROOT/crates"
  CARGO_INCREMENTAL=0 \
  SOURCE_DATE_EPOCH=0 \
  CFLAGS_wasm32_unknown_unknown="$WASM_CFLAGS" \
  RUSTFLAGS="$WASM_RUSTFLAGS" \
    cargo build --locked -p okou-tunnel-wasm --release --target wasm32-unknown-unknown \
      --config 'profile.release.opt-level="z"' \
      --config 'profile.release.lto=true' \
      --config 'profile.release.codegen-units=1' \
      --config 'profile.release.panic="abort"'
)

WASM_INPUT="$REPO_ROOT/crates/target/wasm32-unknown-unknown/release/okou_tunnel_wasm.wasm"
wasm-bindgen \
  --target web \
  --omit-default-module-path \
  --out-dir "$OUT_TMP" \
  "$WASM_INPUT"

wasm-opt -Oz \
  --strip-debug \
  --strip-producers \
  --enable-bulk-memory \
  --enable-sign-ext \
  --enable-mutable-globals \
  --enable-nontrapping-float-to-int \
  "$OUT_TMP/okou_tunnel_wasm_bg.wasm" \
  -o "$OUT_TMP/okou_tunnel_wasm_bg.opt.wasm"

gzip -9 -n -c "$OUT_TMP/okou_tunnel_wasm_bg.opt.wasm" > "$PKG_DIR/dist/okou_tunnel_wasm_bg.wasm.gz"
cp "$OUT_TMP/okou_tunnel_wasm.js" "$PKG_DIR/dist/okou_tunnel_wasm.js"
cp "$OUT_TMP/okou_tunnel_wasm.d.ts" "$PKG_DIR/dist/okou_tunnel_wasm.d.ts"

ls -lh "$PKG_DIR/dist"
sha256sum \
  "$PKG_DIR/dist/okou_tunnel_wasm_bg.wasm.gz" \
  "$PKG_DIR/dist/okou_tunnel_wasm.js" \
  "$PKG_DIR/dist/okou_tunnel_wasm.d.ts"
