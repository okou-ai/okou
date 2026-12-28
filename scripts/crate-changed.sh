#!/bin/bash
# Check if a crate or any of its workspace dependencies have changed.
# Requires Git. Diffs with Rust inputs also need Cargo and jq.
#
# Usage: crate-changed.sh <crate-name> <base-ref>
# Exit code: 0 if changed, 1 if not changed, 2 on error
# Example: crate-changed.sh ably-subscriber origin/main

set -euo pipefail

CRATE_NAME=${1:?Usage: crate-changed.sh <crate-name> <base-ref>}
BASE_REF=${2:-HEAD^}

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

# Count removals even when a file is renamed out of a crate.
CHANGED_FILES=$(git -C "$REPO_ROOT" diff --no-renames --name-only "$BASE_REF" HEAD -- crates/ rust-toolchain.toml) || exit 2
if [[ -z "$CHANGED_FILES" ]]; then
  exit 1
fi

# Resolve internal dependencies from the Cargo workspace.
DEPS_JSON=$(cd "$REPO_ROOT/crates" && cargo metadata --no-deps --format-version 1 2>/dev/null | \
  jq '[.packages[] | {name: .name, deps: [.dependencies[] | select(has("path")) | .name]}]') || {
  echo "Error: failed to resolve crate dependencies" >&2
  exit 2
}

# Resolve transitive internal dependencies using BFS
AFFECTED_CRATES=$(echo "$DEPS_JSON" | jq -r --arg crate "$CRATE_NAME" '
  . as $pkgs |
  {queue: [$crate], visited: [$crate]} |
  until(.queue | length == 0;
    .queue[0] as $current |
    ($pkgs | map(select(.name == $current)) | .[0].deps // []) as $deps |
    reduce $deps[] as $dep (.;
      if (.visited | index($dep)) then .
      else .queue += [$dep] | .visited += [$dep]
      end
    ) |
    .queue = .queue[1:]
  ) |
  .visited[]
')

echo "Crate '$CRATE_NAME' depends on: $AFFECTED_CRATES" >&2

# Workspace-level Cargo and tool configuration affects all crates
if grep -qE "^(rust-toolchain\.toml|crates/(Cargo\.lock|[^/]+\.toml|\.cargo/.*))$" <<< "$CHANGED_FILES"; then
  echo "Workspace-level file changed, all crates affected" >&2
  exit 0
fi

# Check if any of the affected crate directories have changes
for crate in $AFFECTED_CRATES; do
  if grep -q "^crates/${crate}/" <<< "$CHANGED_FILES"; then
    echo "Changed: crates/${crate}/" >&2
    exit 0
  fi
done

echo "No changes detected for '$CRATE_NAME' or its dependencies" >&2
exit 1
