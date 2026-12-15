#!/usr/bin/env bash
# Run from any directory with Bash and OpenSSL. All modes require PASSPHRASE.
# resolve writes the repository account, bucket and encrypted keys to GITHUB_OUTPUT.
# export writes masked keys to GITHUB_ENV for subsequent Runner steps.
# run COMMAND... supplies AWS credentials only to COMMAND and returns its status.
set -euo pipefail

: "${PASSPHRASE:?missing R2 cache passphrase}"
case "${1:-}" in
  resolve)
    : "${R2_ACCOUNT_ID:?missing R2 account}"
    if [[ "${R2_BUCKET_NAME:-}" != *-dev ]]; then
      echo "::error::Expected the repository development cache bucket (-dev)" >&2
      exit 1
    fi
    : "${R2_ACCESS_KEY_ID:?missing R2 access key}" "${R2_SECRET_ACCESS_KEY:?missing R2 secret key}"
    # GitHub redacts secret values and their base64 forms in job outputs.
    encrypt() {
      openssl enc -aes-128-cbc -pbkdf2 -pass env:PASSPHRASE -a -A
    }
    access=$(printf '%s' "$R2_ACCESS_KEY_ID" | encrypt)
    secret=$(printf '%s' "$R2_SECRET_ACCESS_KEY" | encrypt)
    {
      printf 'r2-account-id=%s\nr2-bucket=%s\n' "$R2_ACCOUNT_ID" "$R2_BUCKET_NAME"
      printf 'r2-access-key-id=%s\nr2-secret-access-key=%s\n' "$access" "$secret"
    } >> "$GITHUB_OUTPUT"
    ;;
  export | run)
    decrypt() {
      openssl enc -aes-128-cbc -pbkdf2 -pass env:PASSPHRASE -d -a -A
    }
    access=$(printf '%s' "$ENCRYPTED_ACCESS_KEY_ID" | decrypt)
    secret=$(printf '%s' "$ENCRYPTED_SECRET_ACCESS_KEY" | decrypt)
    unset PASSPHRASE ENCRYPTED_ACCESS_KEY_ID ENCRYPTED_SECRET_ACCESS_KEY
    if [[ -z "$access" || -z "$secret" || "$access$secret" == *[$'\r\n']* ]]; then
      echo "::error::Invalid decrypted R2 cache credentials" >&2
      exit 1
    fi
    # The consuming job does not automatically mask decrypted values.
    printf '::add-mask::%s\n' "$access" "$secret"
    if [[ "$1" == export ]]; then
      printf 'R2_ACCESS_KEY_ID=%s\nR2_SECRET_ACCESS_KEY=%s\n' "$access" "$secret" >> "$GITHUB_ENV"
    else
      shift
      : "${1:?missing cache command}"
      export AWS_ACCESS_KEY_ID="$access" AWS_SECRET_ACCESS_KEY="$secret"
      exec "$@"
    fi
    ;;
  *)
    echo "Usage: $0 resolve | export | run COMMAND..." >&2
    exit 2
    ;;
esac
