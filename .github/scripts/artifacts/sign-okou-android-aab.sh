#!/usr/bin/env bash
# Sign the verified Play bundle with the production PKCS12 using JDK 21.
# The output directory must exist. Publish only after verification succeeds.
set +x
set -euo pipefail
umask 077

if [[ $# != 2 ]]; then
  echo 'Usage: sign-okou-android-aab.sh <unsigned-aab> <output-aab>' >&2
  exit 2
fi
: "${ANDROID_RELEASE_KEYSTORE_BASE64:?Release keystore is required}"
: "${ANDROID_RELEASE_KEYSTORE_PASSWORD:?Release keystore password is required}"
: "${ANDROID_RELEASE_KEY_ALIAS:?Release key alias is required}"

work=$(mktemp -d "$(dirname "$2")/android-signing.XXXXXX")
trap 'rm -rf "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

printf '%s' "$ANDROID_RELEASE_KEYSTORE_BASE64" | tr -d '[:space:]' | base64 --decode > "$work/release.p12"
unset ANDROID_RELEASE_KEYSTORE_BASE64
store=(-storetype PKCS12 -keystore "$work/release.p12" -storepass:env ANDROID_RELEASE_KEYSTORE_PASSWORD)
if ! jarsigner "${store[@]}" -keypass:env ANDROID_RELEASE_KEYSTORE_PASSWORD \
    -signedjar "$work/signed.aab" "$1" "$ANDROID_RELEASE_KEY_ALIAS" > "$work/sign.log" 2>&1; then
  echo 'Play bundle signing failed. Check the PKCS12, password and alias.' >&2
  exit 1
fi
if ! jarsigner -verify -strict "${store[@]}" "$work/signed.aab" "$ANDROID_RELEASE_KEY_ALIAS" \
    > "$work/verify.log" 2>&1; then
  echo 'Play bundle signature verification failed' >&2
  exit 1
fi
certificate=$(keytool -exportcert "${store[@]}" -alias "$ANDROID_RELEASE_KEY_ALIAS" | sha256sum)
echo "Verified Play upload certificate SHA-256: ${certificate%% *}"
ln "$work/signed.aab" "$2"
