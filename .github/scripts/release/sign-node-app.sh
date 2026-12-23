#!/usr/bin/env bash
set -euo pipefail
umask 077
work=$(mktemp -d "$RUNNER_TEMP/node-signing.XXXXXX")
keychain="$work/node.keychain-db"
cleanup() {
  security delete-keychain "$keychain" || true
  rm -rf "$work"
}
trap cleanup EXIT
printf '%s' "$MACOS_CERTIFICATE_P12_BASE64" | base64 -D > "$work/identity.p12"
security create-keychain -p "$MACOS_KEYCHAIN_PASSWORD" "$keychain"
security unlock-keychain -p "$MACOS_KEYCHAIN_PASSWORD" "$keychain"
security import "$work/identity.p12" -k "$keychain" -P "$MACOS_CERTIFICATE_PASSWORD" -T /usr/bin/codesign
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$MACOS_KEYCHAIN_PASSWORD" "$keychain"
security list-keychains -d user -s "$keychain"
export OKOU_DESKTOP_NOTARIZE_API_KEY_PATH="$work/AuthKey_${OKOU_DESKTOP_NOTARIZE_API_KEY_ID}.p8"
printf '%s' "$APP_STORE_CONNECT_API_KEY_BASE64" | base64 -D > "$OKOU_DESKTOP_NOTARIZE_API_KEY_PATH"
unset MACOS_CERTIFICATE_P12_BASE64 MACOS_CERTIFICATE_PASSWORD MACOS_KEYCHAIN_PASSWORD APP_STORE_CONNECT_API_KEY_BASE64
umask 022
identity='Developer ID Application: Max & Zoe, Inc. (C5UWSXYB67)'
python3 desktop/scripts/node_app.py "$TARGET_TRIPLE" "$RUNNER_TEMP/node.zip" --sign "$identity"

# The signed LaunchAgent consults the CLI to pick up a verified update at startup.
OKOU_NODE_APP_ZIP="$RUNNER_TEMP/node.zip" cargo build --release --locked \
  --manifest-path crates/Cargo.toml --target "$TARGET_TRIPLE" -p okou-node --features legacy-update-probe
cli="crates/target/$TARGET_TRIPLE/release/okou-node"
codesign --force --sign "$identity" --identifier ai.okou.node.cli --options runtime --timestamp "$cli"
codesign --verify --strict "$cli"
