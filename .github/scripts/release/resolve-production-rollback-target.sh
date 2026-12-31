#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

fail() {
  echo "::error::$*" >&2
  exit 1
}

require_env() {
  local name=$1
  if [ -z "${!name:-}" ]; then
    fail "Missing required environment variable: ${name}"
  fi
}

for name in \
  AWS_METAL_RUNNER_HOSTS \
  GH_TOKEN \
  GITHUB_OUTPUT \
  GITHUB_REPOSITORY \
  METAL_USER \
  TARGET_COMMIT; do
  require_env "$name"
done

if [[ ! "$TARGET_COMMIT" =~ ^[0-9a-f]{40}$ ]]; then
  fail "target_commit must be a full lowercase SHA-1: ${TARGET_COMMIT}"
fi

git fetch --force --tags origin +refs/heads/main:refs/remotes/origin/main
policy_main=$(git rev-parse origin/main)
git cat-file -e "${TARGET_COMMIT}^{commit}"
if ! git merge-base --is-ancestor "$TARGET_COMMIT" "$policy_main"; then
  fail "Target commit is not reachable from main: ${TARGET_COMMIT}"
fi
release_tags=$(git tag --points-at "$TARGET_COMMIT" | grep -E -- '-v[0-9]' || true)
if [ -z "$release_tags" ]; then
  fail "Target commit has no release tags: ${TARGET_COMMIT}"
fi

floor=$(git show "$policy_main:.github/rollback-floors/production") || fail "Cannot read the production rollback floor from main."
if [[ ! "$floor" =~ ^[0-9a-f]{40}$ ]] || [[ "$(git cat-file -t "$floor")" != commit ]]; then
  fail "Invalid production rollback floor."
fi
git merge-base --is-ancestor "$floor" "$TARGET_COMMIT" || fail "API target predates the production rollback floor ($floor)."

# A favorite written without its event is invisible to existing cursors.
artifact_floor=$(git show "$policy_main:.github/rollback-floors/user-artifact-api") || fail "Cannot read the UserArtifact API requirement from main."
if [[ ! "$artifact_floor" =~ ^[0-9a-f]{40}$ ]] || [[ "$(git cat-file -t "$artifact_floor")" != commit ]]; then
  fail "Invalid UserArtifact API requirement."
fi
git merge-base --is-ancestor "$artifact_floor" "$TARGET_COMMIT" || fail "API target predates UserArtifact event capture ($artifact_floor)."

# A newer API may still reference an older Runner release.
# shellcheck source=../runner/runner-image-target.sh
. "${script_dir}/../runner/runner-image-target.sh"
runner_version=$(git show "${TARGET_COMMIT}:crates/runner/Cargo.toml" \
  | sed -nE 's/^version = "([^"]+)"/\1/p' \
  | head -1)
if [ -z "$runner_version" ]; then
  fail "Could not resolve Runner version from ${TARGET_COMMIT}."
fi

runner_tag=$(runner_image_release_tag "$runner_version")
runner_tag_commit=$(git rev-parse --verify "refs/tags/$runner_tag^{commit}") || fail "Cannot resolve Runner release ${runner_tag}."
if ! git merge-base --is-ancestor "$runner_tag_commit" "$TARGET_COMMIT"; then
  fail "Runner release ${runner_tag} is not reachable from ${TARGET_COMMIT}."
fi
git merge-base --is-ancestor "$floor" "$runner_tag_commit" || fail "Runner release ${runner_tag} predates the production rollback floor ($floor)."

runner_matrix=$("${script_dir}/../runner/runner-host-architecture-groups.sh" target-matrix)
runner_group_count=$(jq -r 'length' <<<"$runner_matrix")
if [ "$runner_group_count" -lt 1 ]; then
  fail "No production Runner host groups found."
fi

# shellcheck source=../runner/runner-release-assets.sh
. "${script_dir}/../runner/runner-release-assets.sh"
runner_assets=$(runner_release_assets_read "$runner_tag")

runner_targets=$(jq -r '.[].target' <<<"$runner_matrix")
while IFS= read -r target; do
  asset_name=$(runner_image_release_asset_name "$runner_version" "$target")
  if ! asset_checksum=$(runner_release_asset_checksum "$asset_name" <<<"$runner_assets"); then
    fail "Runner release ${runner_tag} is missing ${asset_name} or has multiple matching assets."
  fi
  asset_url=$(runner_release_asset_url "$runner_tag" "$asset_name")
  runner_matrix=$(jq -c --arg target "$target" --arg url "$asset_url" --arg checksum "$asset_checksum" '
    map(if .target == $target then . + {asset_url: $url, asset_checksum: $checksum} else . end)
  ' <<<"$runner_matrix")
done <<<"$runner_targets"

{
  echo "runner_matrix=$runner_matrix"
  echo "runner_tag=$runner_tag"
  echo "runner_version=$runner_version"
  echo "target_commit=$TARGET_COMMIT"
} >>"$GITHUB_OUTPUT"

echo "Release target: ${TARGET_COMMIT}"
printf '%s\n' "$release_tags"
echo "Runner target: ${runner_tag}"
jq . <<<"$runner_matrix"
