#!/usr/bin/env bash
# Full native worker, from a clean queue checkout. Pass the private tool cache.
# Emit matching inputs only after every check passes. ci-native.py publishes
# the staged tool after the other native producers also succeed.
set -euo pipefail
: "${RUNNER_TEMP:?RUNNER_TEMP is required}"
cache=${1:?SwiftLint cache is required}
[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]]

# Build exclusively from the dispatcher's protected main, independently of
# the queued checkout and the bounded ancestry of the Xcode build cache.
source_dir="$RUNNER_TEMP/swiftlint-main"
mkdir "$source_dir"
git archive "$GITHUB_SHA" -- ios/.swiftlint-version ios/Tools/SwiftLint/build.py \
  ios/Tools/SwiftLint/Rules ios/scripts/install-swiftlint.sh | tar -xf - -C "$source_dir"
installer="$source_dir/ios/scripts/install-swiftlint.sh"
identity=$(bash "$installer" --identity)
tools=$(shasum -a 256 "$RUNNER_TEMP/toolchain.json")
key="$identity-${tools%% *}"
entry="$cache/$key"
if [[ ! -d "$entry" ]]; then
  binary=$(cd "$source_dir" && bash "$installer")
  entry="$RUNNER_TEMP/next-swiftlint-cache/$key"
  mkdir -p "$entry"
  mv "${binary%/*}"/{swiftlint,receipt.json,LICENSE} "$entry/"
fi

# Verify the tool against the queue's version, builder and rule sources before
# the CLI tests can execute it. Never reuse a prior scan or its result.
[[ ! -L "$entry" && ! -L "$entry/swiftlint" && ! -L "$entry/receipt.json" ]]
export SWIFTLINT_BIN="$entry/swiftlint"
python3 ios/Tools/SwiftLint/build.py --verify "$SWIFTLINT_BIN"
xcrun swift-format lint --strict --recursive ios/Tools/SwiftLint/Rules
python3 -B ios/Tools/SwiftLint/Tests/rules.test.py
bash ios/scripts/test-lint.sh
bash ios/scripts/lint.sh
python3 ios/scripts/archive-promotion.py inputs \
  --toolchain "$RUNNER_TEMP/toolchain.json" --output "$RUNNER_TEMP/lint-inputs.json"
echo "iOS SwiftLint checks: $SECONDS seconds"
