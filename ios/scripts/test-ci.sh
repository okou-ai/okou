#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
source_root=$(git -C "$script_dir" rev-parse --show-toplevel)
test_root=$(mktemp -d)
trap 'rm -rf "$test_root"' EXIT
repo="$test_root/repo"
git init --quiet --initial-branch=main "$repo"
git -C "$repo" config user.name "iOS CI Test"
git -C "$repo" config user.email "ios-ci@example.invalid"
git -C "$repo" config commit.gpgsign false
mkdir -p "$repo/.github/scripts/checks" "$repo/.github/workflows" "$repo/ios" "$repo/turbo"
cp "$source_root/.github/scripts/checks/changed-base-ref.sh" "$repo/.github/scripts/checks/"
cd "$repo"

commit() {
  git add --all
  git commit --quiet -m "$1"
}
detect() {
  env -u EVENT_NAME -u HEAD_REF -u CHECKOUT_REF -u PULL_REQUEST_BASE_SHA \
    -u MERGE_GROUP_BASE_SHA -u PUSH_BEFORE_SHA "$@" bash "$script_dir/ci-changed.sh"
}
expect() {
  local expected=$1
  shift
  local actual
  actual=$(detect "$@" | sed -n "s/^${selection:-needed}=//p")
  if [ "$actual" != "$expected" ]; then
    echo "Expected iOS check selection $expected, got $actual" >&2
    exit 1
  fi
}
reject() {
  if detect "$@" > "$test_root/rejected.log" 2>&1; then
    echo "Expected change detection to reject invalid input" >&2
    exit 1
  fi
}

echo original > ios/App.swift
echo original > turbo/app.ts
commit base
base=$(git rev-parse HEAD)

# A PR merge must exclude unrelated iOS changes that landed on main meanwhile.
git switch --quiet -c unrelated-pr
echo changed > turbo/app.ts
commit unrelated
pr_head=$(git rev-parse HEAD)
git switch --quiet main
echo main-change > ios/App.swift
commit main-advanced
git switch --quiet -c pull-merge
git merge --quiet --no-ff unrelated-pr -m merge
# A shallow PR merge ref has both parents even when its original base is absent.
git clone --quiet --depth=2 --branch pull-merge "file://$repo" "$test_root/shallow-pr"
cd "$test_root/shallow-pr"
if git cat-file -e "${base}^{commit}" 2>/dev/null; then
  echo "Expected the original PR base to be outside the shallow checkout" >&2
  exit 1
fi
expect false EVENT_NAME=pull_request CHECKOUT_REF=refs/pull/1/merge PULL_REQUEST_BASE_SHA="$base"
cd "$repo"

# A direct PR head still uses the supplied PR base and its merge base.
git switch --quiet --detach "$pr_head"
expect false EVENT_NAME=pull_request CHECKOUT_REF=refs/heads/unrelated-pr PULL_REQUEST_BASE_SHA="$base"
git switch --quiet -c ios-pr "$base"
echo ios-change > ios/App.swift
commit ios-change
expect true EVENT_NAME=pull_request CHECKOUT_REF=refs/heads/ios-pr PULL_REQUEST_BASE_SHA="$base"

# Only release PRs skip native checks, even when version metadata touches ios/.
expect false EVENT_NAME=pull_request HEAD_REF=release-please--branches--main CHECKOUT_REF=refs/heads/ios-pr PULL_REQUEST_BASE_SHA="$base"
expect true EVENT_NAME=pull_request HEAD_REF=fix/ios-build CHECKOUT_REF=refs/heads/ios-pr PULL_REQUEST_BASE_SHA="$base"
expect true EVENT_NAME=pull_request HEAD_REF=release-please-imitation CHECKOUT_REF=refs/heads/ios-pr PULL_REQUEST_BASE_SHA="$base"
expect true EVENT_NAME=merge_group HEAD_REF=release-please--branches--main MERGE_GROUP_BASE_SHA="$base"
expect true EVENT_NAME=push HEAD_REF=release-please--branches--main PUSH_BEFORE_SHA="$base"
expect true EVENT_NAME=workflow_dispatch HEAD_REF=release-please--branches--main

# An iOS change earlier in a multi-entry merge group/main push must not disappear.
echo later > turbo/app.ts
commit later-unrelated-change
# Preserve every entry's changes with only the group's bounded ancestry present.
git clone --quiet --depth=3 --branch ios-pr "file://$repo" "$test_root/shallow-group"
cd "$test_root/shallow-group"
expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$base"
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$base"
expect false EVENT_NAME=push PUSH_BEFORE_SHA="$(git rev-parse HEAD^)"
cd "$repo"
expect true EVENT_NAME=workflow_dispatch

# Deletions and renames across the iOS boundary also select checks.
before_delete=$(git rev-parse HEAD)
git rm --quiet ios/App.swift
commit delete-ios
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_delete"
mkdir -p ios
echo moved > ios/Move.swift
commit add-move-source
before_move=$(git rev-parse HEAD)
git mv ios/Move.swift turbo/Move.swift
commit move-outside-ios
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_move"
before_move=$(git rev-parse HEAD)
mkdir -p ios
git mv turbo/Move.swift ios/Move.swift
commit move-inside-ios
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_move"

before_workflow=$(git rev-parse HEAD)
echo workflow > .github/workflows/ios.yml
commit own-workflow
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_workflow"
before_worker=$(git rev-parse HEAD)
echo workflow > .github/workflows/ios-simulator.yml
commit simulator-worker
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_worker"
selection=scripts-needed expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_worker"
before_helper=$(git rev-parse HEAD)
echo '# Shared base detection changed.' >> .github/scripts/checks/changed-base-ref.sh
commit shared-helper
expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_helper"
for path in .github/workflows/ios-build-cache.yml .github/actions/setup-ios-build-cache/action.yml; do
  before_cache=$(git rev-parse HEAD)
  mkdir -p "$(dirname "$path")"
  echo cache > "$path"
  commit cache-configuration
  expect true EVENT_NAME=push PUSH_BEFORE_SHA="$before_cache"
done
before_hook=$(git rev-parse HEAD)
mkdir -p ops/ios-simulator-runner
echo hook > ops/ios-simulator-runner/job-started.sh
commit simulator-hook
selection=scripts-needed expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_hook"
expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_hook"
for path in mobile/design/principles.md docs/ios/mobile-design-system.md docs/docs.md REVIEW.md \
  scripts/check-mobile-design-docs.py scripts/check-mobile-design-docs.test.py; do
  before_design_doc=$(git rev-parse HEAD)
  mkdir -p "$(dirname "$path")"
  echo doc > "$path"
  commit "change-$path"
  selection=scripts-needed expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_design_doc"
  expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_design_doc"
done
before_ios_readme=$(git rev-parse HEAD)
echo readme > ios/README.md
commit change-ios-readme
selection=scripts-needed expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_ios_readme"
expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_ios_readme"
expect false EVENT_NAME=push PUSH_BEFORE_SHA="$(git rev-parse HEAD)"
reject EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA=missing-ref
reject EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$pr_head"
reject EVENT_NAME=merge_group
reject EVENT_NAME=push
reject EVENT_NAME=pull_request CHECKOUT_REF=refs/heads/ios-pr
reject EVENT_NAME=unexpected

# A release metadata change skips the script suite, but a script change in an
# earlier queue entry or a deleted input still selects it.
metadata_base=$(git rev-parse HEAD)
echo 1.2.3 > ios/version.txt
commit release-metadata
selection=scripts-needed expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$metadata_base"
selection=release expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$metadata_base"
# Only the entry creating an iOS release seals evidence, even when other entries
# changed native inputs before it or the next entry follows an iOS release.
before_release=$(git rev-parse HEAD)
echo 1.2.4 > ios/version.txt
commit 'chore: release main (#1)'
selection=release expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_release"
selection=release expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$base"
selection=release expect false EVENT_NAME=push PUSH_BEFORE_SHA="$before_release"
selection=release expect false EVENT_NAME=pull_request CHECKOUT_REF=refs/heads/ios-pr PULL_REQUEST_BASE_SHA="$before_release"
selection=release expect false EVENT_NAME=workflow_dispatch
echo another >> turbo/app.ts
commit 'chore: release main (#2)'
expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_release"
selection=release expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_release"
mkdir -p ios/scripts
touch ios/scripts/example.sh
commit add-script
selection=release expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$before_release"
script_head=$(git rev-parse HEAD)
echo later >> turbo/app.ts
commit later
selection=scripts-needed expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$metadata_base"
selection=scripts-needed expect false EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$script_head"
git rm --quiet ios/scripts/example.sh
commit remove-script
selection=scripts-needed expect true EVENT_NAME=pull_request HEAD_REF=release-please--branches--main PULL_REQUEST_BASE_SHA="$script_head"
selection=scripts-needed expect true EVENT_NAME=workflow_dispatch

# The installer regression suite exercises the builder even when no shell script changes.
builder_base=$(git rev-parse HEAD)
mkdir -p ios/Tools/SwiftLint
touch ios/Tools/SwiftLint/build.py
commit change-swiftlint-builder
selection=scripts-needed expect true EVENT_NAME=merge_group MERGE_GROUP_BASE_SHA="$builder_base"

export SCRIPTS_NEEDED=true IOS_RELEASE=false
gate() {
  local lint_result=success
  local preview_result=success
  if [[ "$2" == false ]]; then lint_result=skipped; fi
  if [[ "$2" == false ]]; then preview_result=skipped; fi
  EVENT_NAME=pull_request DETECT_RESULT=$1 SCRIPT_CHECKS_RESULT=${5-success} LINT_RESULT=${6-$lint_result} PREVIEW_RESULT=${7-$preview_result} IOS_NEEDED=$2 BUILD_RESULT=$3 PACKAGES_RESULT=${4-$3} bash "$script_dir/ci-gate.sh"
}
export MINI_RESULT=skipped NATIVE_MINI_RESULT=skipped
gate success true success
gate success false skipped
SCRIPTS_NEEDED=false gate success false skipped skipped skipped
for unexpected in success failure cancelled; do
  if SCRIPTS_NEEDED=false gate success false skipped skipped "$unexpected" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted unexpected script result $unexpected" >&2
    exit 1
  fi
done
for preview_result in failure cancelled skipped ''; do
  if gate success true success success success success "$preview_result" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted failed/missing staging device artifacts $preview_result" >&2
    exit 1
  fi
done
if gate success false skipped skipped success skipped success > "$test_root/rejected.log" 2>&1; then
  echo 'Gate accepted staging artifacts without an iOS change decision' >&2
  exit 1
fi
for build_result in failure cancelled skipped; do
  if gate success true "$build_result" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted required build result $build_result" >&2
    exit 1
  fi
done
for package_result in failure cancelled skipped ''; do
  if gate success true success "$package_result" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted required package result $package_result" >&2
    exit 1
  fi
done
for detect_result in failure cancelled skipped; do
  if gate "$detect_result" false skipped > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted failed detection $detect_result" >&2
    exit 1
  fi
done
for script_result in failure cancelled skipped ''; do
  if gate success false skipped skipped "$script_result" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted failed/missing script checks $script_result" >&2
    exit 1
  fi
done
if gate success "" skipped > "$test_root/rejected.log" 2>&1; then
  echo "Gate accepted a missing change decision" >&2
  exit 1
fi
for lint_result in failure cancelled skipped ''; do
  if gate success true success success success "$lint_result" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted failed/missing required lint $lint_result" >&2
    exit 1
  fi
done
if gate success false skipped skipped success success > "$test_root/rejected.log" 2>&1; then
  echo 'Gate accepted lint running without an iOS change decision' >&2
  exit 1
fi
export LINT_RESULT=success
export PREVIEW_RESULT=skipped
native_gate() {
  env EVENT_NAME=merge_group DETECT_RESULT=success SCRIPT_CHECKS_RESULT=success IOS_NEEDED=true \
    NATIVE_MINI_RESULT=success LINT_RESULT=skipped PACKAGES_RESULT=skipped BUILD_RESULT=skipped MINI_RESULT=skipped \
    "$@" bash "$script_dir/ci-gate.sh"
}
native_gate
for conflict in LINT_RESULT=success LINT_RESULT=failure LINT_RESULT=cancelled LINT_RESULT= \
  PACKAGES_RESULT=success BUILD_RESULT=success MINI_RESULT=success IOS_REUSED_TESTS=unexpected \
  BUILD_RESULT=failure NATIVE_MINI_RESULT=skipped NATIVE_MINI_RESULT=failure \
  IOS_RELEASE=true EVENT_NAME=pull_request EVENT_NAME=push; do
  if native_gate "$conflict" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted inconsistent full worker results: $conflict" >&2
    exit 1
  fi
done
simulator_gate() {
  EVENT_NAME=merge_group DETECT_RESULT=success SCRIPT_CHECKS_RESULT=success IOS_NEEDED=true \
    PACKAGES_RESULT=success BUILD_RESULT=$1 MINI_RESULT=$2 \
    bash "$script_dir/ci-gate.sh"
}
simulator_gate skipped success
simulator_gate success skipped
for lint in failure cancelled skipped ''; do
  if LINT_RESULT="$lint" simulator_gate skipped success > "$test_root/rejected.log" 2>&1 ||
    LINT_RESULT="$lint" simulator_gate success skipped > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted hosted native jobs without successful Linux lint: $lint" >&2
    exit 1
  fi
done
for hosted in success skipped failure cancelled; do
  for mini in success skipped failure cancelled ''; do
    if [[ "$hosted:$mini" == success:skipped || "$hosted:$mini" == skipped:success ]]; then continue; fi
    if simulator_gate "$hosted" "$mini" > "$test_root/rejected.log" 2>&1; then
      echo "Gate accepted unexpected simulator outcomes: $hosted/$mini" >&2
      exit 1
    fi
  done
done
if MINI_RESULT=success gate success true skipped success > "$test_root/rejected.log" 2>&1; then
  echo 'Gate accepted the mini on a pull request' >&2
  exit 1
fi
EVENT_NAME=push DETECT_RESULT=success SCRIPT_CHECKS_RESULT=success IOS_NEEDED=true PACKAGES_RESULT=skipped BUILD_RESULT=skipped bash "$script_dir/ci-gate.sh"

# Exercise the ordinary and release gates independently. Missing decisions,
# partial success and unexpected producers must all block the queue.
queue_gate() {
  env EVENT_NAME=merge_group DETECT_RESULT=success SCRIPT_CHECKS_RESULT=success IOS_NEEDED=true \
    PACKAGES_RESULT=success BUILD_RESULT=success IOS_RELEASE="$1" \
    "${@:2}" bash "$script_dir/ci-gate.sh"
}
reject_queue() {
  if queue_gate "$@" > "$test_root/rejected.log" 2>&1; then
    echo "Gate accepted inconsistent queue results: $*" >&2
    exit 1
  fi
}
queue_gate true
queue_gate false
reused=(SCRIPTS_NEEDED=false SCRIPT_CHECKS_RESULT=skipped IOS_REUSED_TESTS=verified
  LINT_RESULT=skipped PACKAGES_RESULT=skipped BUILD_RESULT=skipped)
queue_gate true "${reused[@]}"
for conflict in EVENT_NAME=pull_request EVENT_NAME=push IOS_RELEASE=false IOS_NEEDED=false IOS_REUSED_TESTS=; do
  reject_queue true "${reused[@]}" "$conflict"
done
reject_queue true "${reused[@]}" SCRIPTS_NEEDED=true SCRIPT_CHECKS_RESULT=success
for result in success failure cancelled ''; do
  for producer in LINT_RESULT PACKAGES_RESULT BUILD_RESULT MINI_RESULT NATIVE_MINI_RESULT PREVIEW_RESULT; do
    reject_queue true "${reused[@]}" "$producer=$result"
  done
done
for result in failure cancelled skipped ''; do
  for producer in LINT_RESULT BUILD_RESULT PACKAGES_RESULT SCRIPT_CHECKS_RESULT; do
    reject_queue true "$producer=$result"
    reject_queue false "$producer=$result"
  done
  reject_queue "$result"
done
reject_queue true EVENT_NAME=pull_request PREVIEW_RESULT=success
reject_queue true EVENT_NAME=push PACKAGES_RESULT=skipped BUILD_RESULT=skipped
reject_queue true EVENT_NAME=workflow_dispatch PREVIEW_RESULT=success
reject_queue true BUILD_RESULT=skipped MINI_RESULT=success
reject_queue true NATIVE_MINI_RESULT=success LINT_RESULT=skipped PACKAGES_RESULT=skipped BUILD_RESULT=skipped
reject_queue true IOS_NEEDED=false LINT_RESULT=skipped PACKAGES_RESULT=skipped BUILD_RESULT=skipped

# Ordinary merge-group runs may bypass iOS native checks only when all native producers are skipped.
bypass=(IOS_BYPASS_TEST=true LINT_RESULT=skipped PACKAGES_RESULT=skipped BUILD_RESULT=skipped MINI_RESULT=skipped NATIVE_MINI_RESULT=skipped)
queue_gate false "${bypass[@]}"
for conflict in EVENT_NAME=pull_request EVENT_NAME=push EVENT_NAME=workflow_dispatch \
  IOS_NEEDED=false IOS_REUSED_TESTS=verified \
  LINT_RESULT=success LINT_RESULT=failure PACKAGES_RESULT=success PACKAGES_RESULT=failure \
  BUILD_RESULT=success BUILD_RESULT=failure BUILD_RESULT=cancelled \
  MINI_RESULT=success NATIVE_MINI_RESULT=success PREVIEW_RESULT=success \
  SCRIPT_CHECKS_RESULT=failure; do
  reject_queue false "${bypass[@]}" "$conflict"
done
reject_queue true "${bypass[@]}"
reject_queue false IOS_BYPASS_TEST=invalid
echo "iOS CI change detection and gate tests passed."
