#!/usr/bin/env bash
# Publish verified okou-node release assets, installer, and manifest to R2.
#
# Usage:
#   publish-okou-node-r2.sh <r2-endpoint> <bucket> <cdn-base-url> <assets-dir> <publication-sha> <version>
#
# Required environment:
#   AWS_ACCESS_KEY_ID      R2 access key with write access to <bucket>
#   AWS_SECRET_ACCESS_KEY  R2 secret key
# Optional environment:
#   OKOU_NODE_PUB_DATE     ISO-8601 UTC timestamp for manifest pubDate
#
# Required files in <assets-dir>:
#   okou-node-linux-x86_64
#   okou-node-linux-aarch64
#   okou-node-darwin-arm64
#   okou-node-darwin-x86_64
#   SHA256SUMS
#   provenance.sigstore.json
#   install.sh
set -euo pipefail

if (($# != 6)); then
  echo "usage: $0 <r2-endpoint> <bucket> <cdn-base-url> <assets-dir> <publication-sha> <version>" >&2
  exit 2
fi

endpoint=$1
bucket=$2
cdn_base_url=${3%/}
assets_dir=$4
publication_sha=$5
version=$6

if [[ ! "$publication_sha" =~ ^[0-9a-f]{40}$ ]]; then
  echo "Invalid publication SHA: $publication_sha" >&2
  exit 2
fi
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "Invalid okou-node version: $version" >&2
  exit 2
fi
if [[ ! "$cdn_base_url" =~ ^https?://[^[:space:]]+$ ]]; then
  echo "Invalid CDN base URL: $cdn_base_url" >&2
  exit 2
fi
if [[ ! -d "$assets_dir" ]]; then
  echo "Assets directory does not exist: $assets_dir" >&2
  exit 2
fi

: "${AWS_ACCESS_KEY_ID:?R2 access key is required}"
: "${AWS_SECRET_ACCESS_KEY:?R2 secret key is required}"

for cmd in aws curl jq python3; do
  command -v "$cmd" >/dev/null 2>&1 || {
    echo "Required command not found: $cmd" >&2
    exit 2
  }
done

binaries=(
  okou-node-linux-x86_64
  okou-node-linux-aarch64
  okou-node-darwin-arm64
  okou-node-darwin-x86_64
)
release_files=(
  "${binaries[@]}"
  SHA256SUMS
  provenance.sigstore.json
  install.sh
)

for file in "${release_files[@]}"; do
  if [[ ! -s "${assets_dir}/${file}" ]]; then
    echo "Missing or empty release asset: ${assets_dir}/${file}" >&2
    exit 1
  fi
done

(
  cd "$assets_dir"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -c SHA256SUMS >/dev/null
  else
    shasum -a 256 -c SHA256SUMS >/dev/null
  fi
)

work_dir=$(mktemp -d)
aws_pid=
cleanup() {
  if [[ -n "$aws_pid" ]]; then
    kill "$aws_pid" 2>/dev/null || true
    wait "$aws_pid" 2>/dev/null || true
  fi
  rm -rf "$work_dir"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# A failed PUT may have committed. Never replay it automatically: read back the
# exact bytes instead. Per-request timeouts bound both reads and writes.
export AWS_MAX_ATTEMPTS=1 AWS_RETRY_MODE=standard AWS_CLI_ERROR_FORMAT=json
export AWS_PAGER='' AWS_CLI_AUTO_PROMPT=off
export AWS_DEFAULT_REGION=auto
export AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED
export AWS_RESPONSE_CHECKSUM_VALIDATION=WHEN_REQUIRED

s3_args=(
  --endpoint-url "$endpoint"
  --bucket "$bucket"
  --output json
  --cli-connect-timeout 5
  --cli-read-timeout 60
  --no-cli-pager
)

run_aws() {
  local status=0
  aws s3api "$@" "${s3_args[@]}" &
  aws_pid=$!
  wait "$aws_pid" || status=$?
  aws_pid=
  return "$status"
}

get_object() {
  local key=$1 dest=$2
  run_aws get-object --key "$key" "$dest" \
    >"$work_dir/read-metadata.json" 2>"$work_dir/read-error.json"
}

error_code() {
  jq -er '(.Error.Code // .Code) | select(type == "string" and test("^[A-Za-z0-9_]+$"))' \
    "$1" 2>/dev/null || printf 'unknown\n'
}

content_type_for() {
  case "$1" in
    SHA256SUMS | install.sh)
      printf 'text/plain; charset=utf-8\n'
      ;;
    provenance.sigstore.json)
      printf 'application/json\n'
      ;;
    *)
      printf 'application/octet-stream\n'
      ;;
  esac
}

verify_cdn_exact() {
  local key=$1 local_file=$2
  local url="${cdn_base_url}/${key}"
  local downloaded="$work_dir/cdn-download"
  local status
  rm -f "$downloaded"
  status=$(curl -sS --max-time 60 -o "$downloaded" -w '%{http_code}' "$url")
  if [[ "$status" != "200" ]] || ! cmp -s "$local_file" "$downloaded"; then
    printf 'CDN verification failed for %s (HTTP %s)\n' "$url" "$status" >&2
    return 1
  fi
}

prefix="node-updates/okou"
release_prefix="${prefix}/releases/v${version}"

for file in "${release_files[@]}"; do
  local_file="${assets_dir}/${file}"
  key="${release_prefix}/${file}"
  ctype=$(content_type_for "$file")
  # A retry or lost PUT response is safe only for identical bytes.
  if ! run_aws put-object --key "$key" --body "$local_file" --if-none-match '*' \
    --content-type "$ctype" --cache-control 'public, max-age=31536000, immutable' \
    >"$work_dir/put-metadata.json" 2>"$work_dir/put-error.json"; then
    if ! get_object "$key" "$work_dir/origin-file" || ! cmp -s "$local_file" "$work_dir/origin-file"; then
      printf 'Immutable release asset upload failed for %s: code=%s\n' \
        "$key" "$(error_code "$work_dir/put-error.json")" >&2
      exit 1
    fi
  fi
  verify_cdn_exact "$key" "$local_file"
done

installer_key="${prefix}/install.sh"
installer_local="${assets_dir}/install.sh"
installer_put_status=0
run_aws put-object --key "$installer_key" --body "$installer_local" \
  --content-type 'text/plain; charset=utf-8' --cache-control 'public, max-age=300' \
  >"$work_dir/put-metadata.json" 2>"$work_dir/put-error.json" || installer_put_status=$?
if ! get_object "$installer_key" "$work_dir/origin-installer" || ! cmp -s "$installer_local" "$work_dir/origin-installer"; then
  printf 'Installer R2 upload could not be verified: put_exit=%s code=%s\n' \
    "$installer_put_status" "$(error_code "$work_dir/put-error.json")" >&2
  exit 1
fi
installer_cdn_status=$(curl -sS --max-time 60 -o "$work_dir/cdn-installer" -w '%{http_code}' "${cdn_base_url}/${installer_key}")
if [[ "$installer_cdn_status" != "200" ]]; then
  printf 'Installer CDN check failed for %s (HTTP %s)\n' "${cdn_base_url}/${installer_key}" "$installer_cdn_status" >&2
  exit 1
fi

current_key="${prefix}/manifest.json"
manifest_exists=0
etag=""
current_version=""
current_pub_date=""

if get_object "$current_key" "$work_dir/current-manifest.json"; then
  manifest_exists=1
  etag=$(jq -er '.ETag | select(type == "string" and length > 0)' "$work_dir/read-metadata.json")
  jq -e '.schemaVersion == 1 and (.version | type == "string" and test("^[0-9]+\\.[0-9]+\\.[0-9]+$"))' \
    "$work_dir/current-manifest.json" >/dev/null
  current_version=$(jq -er '.version' "$work_dir/current-manifest.json")
  current_pub_date=$(jq -r '.pubDate // ""' "$work_dir/current-manifest.json")
else
  read_code=$(error_code "$work_dir/read-error.json")
  if [[ "$read_code" != "NoSuchKey" ]]; then
    printf 'Cannot read current okou-node manifest from R2: %s\n' "$read_code" >&2
    exit 1
  fi
fi

python3 - "$current_version" "$version" "$current_pub_date" "${OKOU_NODE_PUB_DATE:-}" "$work_dir/candidate.json" <<'PY'
import datetime
import json
import sys
from pathlib import Path

current_version, target_version, current_pub_date, explicit_pub_date, out_path = sys.argv[1:6]

def parse_semver(value: str) -> tuple[int, int, int]:
    parts = value.split(".")
    if len(parts) != 3 or not all(part.isdigit() for part in parts):
        raise ValueError(f"Invalid semver: {value}")
    return (int(parts[0]), int(parts[1]), int(parts[2]))

if current_version:
    if parse_semver(target_version) < parse_semver(current_version):
        print(
            f"Refusing to downgrade okou-node manifest from {current_version} to {target_version}",
            file=sys.stderr,
        )
        sys.exit(1)

if explicit_pub_date:
    pub_date = explicit_pub_date
elif current_version == target_version and current_pub_date:
    pub_date = current_pub_date
else:
    pub_date = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"

manifest = {
    "schemaVersion": 1,
    "version": target_version,
    "pubDate": pub_date,
}
Path(out_path).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
PY

digest=$(python3 - "$work_dir/candidate.json" <<'PY'
import hashlib
import sys
from pathlib import Path

print(hashlib.sha256(Path(sys.argv[1]).read_bytes()).hexdigest())
PY
)
snapshot_key="${prefix}/publications/${publication_sha}/${digest}.json"

put_verified_manifest() {
  local key=$1 cache_control=$2 status=0
  shift 2
  run_aws put-object --key "$key" --body "$work_dir/candidate.json" \
    --content-type application/json --cache-control "$cache_control" \
    --metadata "publication-sha=$publication_sha,manifest-sha256=$digest" "$@" \
    >"$work_dir/put-metadata.json" 2>"$work_dir/put-error.json" || status=$?
  if ! get_object "$key" "$work_dir/read-manifest.json" || ! cmp -s "$work_dir/candidate.json" "$work_dir/read-manifest.json"; then
    printf 'okou-node manifest R2 publication could not be verified: key=%s put_exit=%s code=%s\n' \
      "$key" "$status" "$(error_code "$work_dir/put-error.json")" >&2
    return 1
  fi
}

put_verified_manifest "$snapshot_key" 'public, max-age=31536000, immutable' --if-none-match '*'
if [[ "$manifest_exists" == "1" ]]; then
  put_verified_manifest "$current_key" 'no-store' --if-match "$etag"
else
  put_verified_manifest "$current_key" 'no-store' --if-none-match '*'
fi
verify_cdn_exact "$current_key" "$work_dir/candidate.json"

printf 'Verified okou-node R2 publication: version=%s publication=%s sha256=%s\n' \
  "$version" "$publication_sha" "$digest"
