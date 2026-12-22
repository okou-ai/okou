#!/usr/bin/env bash
# Run from the repository root with installed turbo dependencies. Each build
# manifest must sit beside its frozen <commit>.json.gz iOS snapshot.
set -euo pipefail

if [[ $# -ne 3 ]]; then
  echo "Usage: $0 <current-build.json> <submitted-build.json> <output-directory>" >&2
  exit 2
fi
current=$(realpath "$1")
submitted=$(realpath "$2")
out=$(realpath -m "$3")
sources=$(mktemp -d)
trap 'rm -rf "$sources"' EXIT

# Read Swift as data. Never execute a script from the submitted revision.
for manifest in "$current" "$submitted"; do
  commit=$(jq -er '.commit | select(test("^[0-9a-f]{40}$"))' "$manifest")
  if [[ -d "$sources/$commit" ]]; then
    continue
  fi
  if ! git cat-file -e "$commit^{commit}" 2>/dev/null; then
    git fetch --no-tags --depth=1 origin "$commit"
  fi
  mkdir "$sources/$commit"
  git archive "$commit" ios | tar -x -C "$sources/$commit"
done

cd turbo/packages/api-contracts
pnpm exec tsx src/runtime-api-schema/cli.ts report-ios-usage \
  --root "$sources" --current "$current" --against "$submitted" --out "$out"
cat "$out/summary.md"
