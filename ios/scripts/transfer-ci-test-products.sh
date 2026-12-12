#!/usr/bin/env bash
# Transfer the complete Xcode test products between the two existing native runners.
set -euo pipefail

root="${RUNNER_TEMP:?}/okou-ios-ci"
transfer="$RUNNER_TEMP/ios-native-products"
lock=ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
identity() {
  # Simulator test products depend on the Xcode/SDK toolchain compared below, not the host
  # macOS build. GitHub rolls out image revisions and macOS updates gradually, so both runners
  # can differ in them while sharing a toolchain; they are logged for diagnosis only.
  printf 'Runner image version: %s\n' "${ImageVersion:-unknown}" >&2
  printf 'Runner macOS build: %s\n' "$(sw_vers -buildVersion)" >&2
  printf '%s\n' "${GITHUB_RUN_ID:?}" "${GITHUB_RUN_ATTEMPT:?}" "${GITHUB_SHA:?}" "${ImageOS:-unknown}"
  uname -m
}

case "${1:-}" in
  pack)
    mkdir -p "$transfer"
    cmp "$lock" "$root/Package.resolved.before"
    identity > "$transfer/product-identity"
    cp "${IOS_PRODUCT_TOOLCHAIN:?}" "$transfer/product-toolchain.json"
    cp "$root/Package.resolved.before" "$transfer/"
    # Preserve all products, links, permissions, and symbols in one compressed stream.
    tar -cf - -C "$root" DerivedData/Build/Products |
      zstd -q --single-thread -5 --long=28 -o "$transfer/products.tar.zst"
    du -h "$transfer/products.tar.zst"
    ;;
  unpack)
    # Start the whole pipeline before boot saturates the simulator host.
    # Only the downloader gets the token. It verifies the ZIP and the local
    # inputs before handing the first compressed byte to the waiting decoder.
    token=${GH_TOKEN:?}
    unset GH_TOKEN
    mkdir -p "$root"
    identity > "$root/product-identity"
    cp "$lock" "$root/Package.resolved.before"
    GH_TOKEN="$token" python3 ios/scripts/wait-ci-test-artifact.py products --product-inputs "$root" |
      zstd -qdc --long=28 | tar -xf - -C "$root"
    ;;
  *)
    echo "usage: transfer-ci-test-products.sh pack|unpack" >&2
    exit 2
    ;;
esac
