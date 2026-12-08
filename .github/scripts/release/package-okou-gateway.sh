#!/usr/bin/env bash
# Package a built okou-gateway binary for one Rust target triple into a release
# tarball and matching .sha256 checksum file.
#
# Usage:
#   bash .github/scripts/release/package-okou-gateway.sh <target-triple> <output-dir>
#
# Expects:
#   crates/target/<target-triple>/release/okou-gateway
#
# Writes:
#   <output-dir>/okou-gateway-<os>-<arch>.tar.gz
#   <output-dir>/okou-gateway-<os>-<arch>.tar.gz.sha256
set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 <target-triple> <output-dir>" >&2
  exit 2
fi

target_triple=$1
output_dir=$2

case "$target_triple" in
  x86_64-unknown-linux-musl)
    asset_name="okou-gateway-linux-x86_64.tar.gz"
    ;;
  aarch64-unknown-linux-musl)
    asset_name="okou-gateway-linux-aarch64.tar.gz"
    ;;
  aarch64-apple-darwin)
    asset_name="okou-gateway-darwin-arm64.tar.gz"
    ;;
  x86_64-apple-darwin)
    asset_name="okou-gateway-darwin-x86_64.tar.gz"
    ;;
  *)
    echo "Unsupported okou-gateway target triple: ${target_triple}" >&2
    exit 1
    ;;
esac

binary_path="crates/target/${target_triple}/release/okou-gateway"
if [ ! -f "$binary_path" ] || [ ! -s "$binary_path" ]; then
  echo "Missing or empty built binary: ${binary_path}" >&2
  exit 1
fi

mkdir -p "$output_dir"
stage_dir=$(mktemp -d)
trap 'rm -rf "$stage_dir"' EXIT

install -m 755 "$binary_path" "${stage_dir}/okou-gateway"
archive_path="${output_dir}/${asset_name}"
tar -czf "$archive_path" -C "$stage_dir" okou-gateway

if command -v sha256sum >/dev/null 2>&1; then
  digest=$(sha256sum "$archive_path" | awk '{print $1}')
elif command -v shasum >/dev/null 2>&1; then
  digest=$(shasum -a 256 "$archive_path" | awk '{print $1}')
else
  echo "Neither sha256sum nor shasum is available" >&2
  exit 1
fi

printf '%s  %s\n' "$digest" "$asset_name" > "${archive_path}.sha256"
echo "Packaged ${archive_path} (sha256=${digest})"
