#!/usr/bin/env bash
# Usage: bash crates-coverage-needed.sh <base-ref>
# Compare the supplied commit with HEAD from any working directory. Requires
# Git; prints true/false on success and exits nonzero on invalid input/diff.
# Keep generic CI/native selection separate from full workspace coverage.
set -euo pipefail

if [[ $# != 1 ]]; then
  echo "usage: crates-coverage-needed.sh <base-ref>" >&2
  exit 2
fi

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
base=$(git -C "$repo_root" rev-parse --verify --end-of-options "${1}^{commit}")
changed_files=$(mktemp)
trap 'rm -f "$changed_files"' EXIT
# Include both sides of renames; retain whitespace/newlines in Git paths.
git -C "$repo_root" diff --no-renames --name-only -z "$base" HEAD -- > "$changed_files"

coverage_needed=false
while IFS= read -r -d '' path; do
  case "$path" in
    # Rust tests read these Turbo-owned corpora directly. The firewall base
    # URL corpus also exercises runner-provider's catalog cache.
    turbo/packages/pi-agent-runtime/src/test/fixtures/*.json | \
    turbo/packages/api-contracts/src/contracts/__tests__/fixtures/storage-content-hash.json | \
    turbo/packages/api-contracts/src/contracts/__tests__/fixtures/runner-control.json | \
    turbo/packages/api-contracts/src/contracts/__tests__/fixtures/runner-execution-context.json | \
    turbo/packages/api-contracts/src/contracts/__tests__/fixtures/runner-home-startup-telemetry.json | \
    turbo/packages/connectors/src/__tests__/firewall-base-url-validation-contract.json | \
    turbo/packages/connectors/src/__tests__/public-destination-policy-contract.json | \
    crates/* | rust-toolchain | rust-toolchain.toml | .cargo/* | \
    docker/toolchain/* | scripts/crate-changed.sh)
      coverage_needed=true
      break
      ;;
  esac
done < "$changed_files"

if [[ "$coverage_needed" != "true" ]]; then
  coverage_needed=$("$repo_root/.github/scripts/runner/runner-image-context.sh" ci-changed crates "$base")
fi

printf '%s\n' "$coverage_needed"
