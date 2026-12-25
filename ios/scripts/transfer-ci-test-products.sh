#!/usr/bin/env bash
# Transfer the Xcode test specification and linked products between native runners.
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
    # Only the producer links the app. Exclude exact top-level link inputs
    # so tar never filters matching names inside a signed bundle.
    (
      cd "$root"
      products=DerivedData/Build/Products
      debug="$products/Debug-iphonesimulator"
      shopt -s nullglob dotglob
      args=(-cf -)
      for input in "$debug"/*.o "$debug"/*.swiftmodule \
        "$debug/libiroh_ffi.a" "$debug/libghostty.a"; do
        args+=("--exclude=$input")
      done
      tar "${args[@]}" "$products"
    ) | zstd -q --single-thread -5 --long=26 -o "$transfer/products.tar.zst"
    du -h "$transfer/products.tar.zst"
    ;;
  unpack)
    mkdir -p "$root"
    # Verify provenance and the resolved lock before installing any executable products.
    cmp "$transfer/product-identity" <(identity)
    cmp "$transfer/product-toolchain.json" "${IOS_PRODUCT_TOOLCHAIN:?}"
    cmp "$transfer/Package.resolved.before" "$lock"
    zstd -qdc --long=26 "$transfer/products.tar.zst" | tar -xf - -C "$root"
    cp "$transfer/Package.resolved.before" "$root/"
    ;;
  *)
    echo "usage: transfer-ci-test-products.sh pack|unpack" >&2
    exit 2
    ;;
esac
