#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
fixture="$root/repo"
mkdir -p "$fixture/.github/scripts/release" "$fixture/.github/rollback-floors" "$root/bin"
cp "$repo_root/.github/scripts/release/verify-registry-publisher-cutover.sh" \
  "$fixture/.github/scripts/release/"
git init -q -b main "$fixture"
git -C "$fixture" config user.name "Registry fixture"
git -C "$fixture" config user.email "registry-fixture@example.test"
git -C "$fixture" -c commit.gpgsign=false commit -q --allow-empty -m "legacy reader"
old_commit=$(git -C "$fixture" rev-parse HEAD)
git -C "$fixture" -c commit.gpgsign=false commit -q --allow-empty -m "independent reader"
reader_commit=$(git -C "$fixture" rev-parse HEAD)
printf '%s\n' "$reader_commit" >"$fixture/.github/rollback-floors/registry-archive-reader"
git -C "$fixture" add .
git -C "$fixture" -c commit.gpgsign=false commit -q -m "reader rollback floor"
git -C "$fixture" -c commit.gpgsign=false commit -q --allow-empty -m "native presentation reader"
native_commit=$(git -C "$fixture" rev-parse HEAD)
printf '{"readerPreparationCommit":"%s"}\n' "$native_commit" > \
  "$fixture/.github/scripts/release/presentation-template-release-pptx.json"
git -C "$fixture" add .
git -C "$fixture" -c commit.gpgsign=false commit -q -m "native reader requirement"
git -C "$fixture" update-ref refs/remotes/origin/main HEAD

cat >"$root/bin/curl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ "${!#}" == https://api.okou.ai/api/build-info ]]
printf '{"commitSha":"%s"}\n' "$MOCK_READER_COMMIT"
SH
chmod +x "$root/bin/curl"

run_gate() {
  env PATH="$root/bin:$PATH" MOCK_READER_COMMIT="$2" PRESENTATION_OUTPUT_FORMAT="$1" \
    bash "$fixture/.github/scripts/release/verify-registry-publisher-cutover.sh"
}

expect_rejection() {
  if run_gate "$1" "$2" >"$root/failed.out" 2>"$root/failed.err"; then
    echo "FAIL: publication accepted $1 with reader $2" >&2
    exit 1
  fi
  grep -Fq "$3" "$root/failed.err"
}

for format in html website; do
  run_gate "$format" "$reader_commit"
  expect_rejection "$format" "$old_commit" "does not serve the independent Registry reader"
done
run_gate pptx "$native_commit"
expect_rejection pptx "$reader_commit" "does not serve the native presentation reader"
expect_rejection pdf "$reader_commit" "Unsupported presentation output format"
echo "PASS Registry publication verifies the serving reader for each supported format"
