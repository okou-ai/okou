#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$PKG_DIR/../../.." && pwd)"
OUT_TMP="${TMPDIR:-/tmp}/okou-tunnel-wasm-bindgen"

rm -rf "$OUT_TMP"
mkdir -p "$OUT_TMP" "$PKG_DIR/dist"

(
  cd "$REPO_ROOT/crates"
  RUSTFLAGS="${RUSTFLAGS:-} --cfg getrandom_backend=\"wasm_js\"" \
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
  --enable-bulk-memory \
  --enable-sign-ext \
  --enable-mutable-globals \
  --enable-nontrapping-float-to-int \
  "$OUT_TMP/okou_tunnel_wasm_bg.wasm" \
  -o "$OUT_TMP/okou_tunnel_wasm_bg.opt.wasm"

gzip -9 -n -c "$OUT_TMP/okou_tunnel_wasm_bg.opt.wasm" > "$PKG_DIR/dist/okou_tunnel_wasm_bg.wasm.gz"
cp "$OUT_TMP/okou_tunnel_wasm.js" "$PKG_DIR/dist/okou_tunnel_wasm.js"
cp "$OUT_TMP/okou_tunnel_wasm.d.ts" "$PKG_DIR/dist/okou_tunnel_wasm.d.ts"
rm -rf "$OUT_TMP"

ls -lh "$PKG_DIR/dist"
