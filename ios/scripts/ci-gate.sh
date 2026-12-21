#!/usr/bin/env bash
set -euo pipefail

if [ "${DETECT_RESULT:?DETECT_RESULT is required}" != success ]; then
  echo "::error::iOS change detection must succeed; got $DETECT_RESULT"
  exit 1
fi

case "${SCRIPTS_NEEDED:?SCRIPTS_NEEDED is required}:${SCRIPT_CHECKS_RESULT:?SCRIPT_CHECKS_RESULT is required}" in
  true:success | false:skipped) ;;
  *)
    echo "::error::Unexpected iOS script checks: needed=$SCRIPTS_NEEDED, result=$SCRIPT_CHECKS_RESULT"
    exit 1
    ;;
esac

# Only a main merge group whose resolver verified a published archive and its
# tests may omit native jobs. A skipped resolver selects the ordinary path.
case "${EVENT_NAME:?EVENT_NAME is required}:${IOS_NEEDED:-}:${RELEASE_RESULT:?RELEASE_RESULT is required}:${RELEASE_REUSE:-}" in
  merge_group:true:success:true) release_reuse=true ;;
  merge_group:true:success:false | *:*:skipped:) release_reuse=false ;;
  *)
    echo "::error::Unexpected release resolution: event=$EVENT_NAME, needed=${IOS_NEEDED:-missing}, result=$RELEASE_RESULT, reuse=${RELEASE_REUSE:-missing}"
    exit 1
    ;;
esac

# A selected check needs exactly one producer. Only the full importer verifies lint.
case "${IOS_NEEDED:-}:$release_reuse:${NATIVE_MINI_RESULT:-}:${LINT_RESULT:-}" in
  true:false:skipped:success | true:false:success:skipped) ;;
  true:true:skipped:skipped | false:false:skipped:skipped) ;;
  *)
    echo "::error::Unexpected SwiftLint result: needed=${IOS_NEEDED:-missing}, native=${NATIVE_MINI_RESULT:-missing}, lint=${LINT_RESULT:-missing}"
    exit 1
    ;;
esac

case "$EVENT_NAME:${IOS_NEEDED:-}:${PREVIEW_RESULT:-}" in
  pull_request:true:success | workflow_dispatch:true:success | merge_group:true:skipped | push:true:skipped | *:false:skipped) ;;
  *)
    echo "::error::Unexpected staging device build: event=$EVENT_NAME, needed=${IOS_NEEDED:-missing}, preview=${PREVIEW_RESULT:-missing}"
    exit 1
    ;;
esac

# A full worker receipt covers lint, both test suites and the archive together.
case "${NATIVE_MINI_RESULT:?NATIVE_MINI_RESULT is required}" in
  success)
    if [[ "$EVENT_NAME:$IOS_NEEDED:$RELEASE_RESULT:$PACKAGES_RESULT:$BUILD_RESULT:$MINI_RESULT:$ARCHIVE_RESULT:$PUBLISH_RESULT" != merge_group:true:skipped:skipped:skipped:skipped:skipped:success ]]; then
      echo "::error::Unexpected producers or missing publication with native worker"
      exit 1
    fi
    echo 'Verified native worker lint, tests, device archive and immutable publication passed.'
    exit 0
    ;;
  skipped) ;;
  *) echo "::error::Unexpected native worker result: $NATIVE_MINI_RESULT"; exit 1 ;;
esac

# Exactly one simulator producer may run. Never hide a failed test behind the other host.
case "$EVENT_NAME:${BUILD_RESULT:?BUILD_RESULT is required}:${MINI_RESULT:?MINI_RESULT is required}" in
  merge_group:skipped:success) BUILD_RESULT=success ;;
  *:*:skipped) ;;
  *)
    echo "::error::Unexpected simulator results: event=$EVENT_NAME, hosted=$BUILD_RESULT, mini=$MINI_RESULT"
    exit 1
    ;;
esac

case "$EVENT_NAME:${IOS_NEEDED:-}:$release_reuse:${PACKAGES_RESULT:-}:${BUILD_RESULT:-}:${ARCHIVE_RESULT:-}:${PUBLISH_RESULT:-}" in
  merge_group:true:false:success:success:success:success)
    echo 'Swift package tests, simulator tests or exact-input evidence, device archive, and immutable publication passed.'
    ;;
  merge_group:true:true:skipped:skipped:skipped:skipped)
    echo 'Release metadata reused exact-input test evidence and the published device archive.'
    ;;
  pull_request:true:false:success:success:skipped:skipped | workflow_dispatch:true:false:success:success:skipped:skipped)
    echo 'Swift package tests, iOS app build, simulator tests, and staging device artifacts passed.'
    ;;
  push:true:false:skipped:skipped:skipped:skipped)
    echo 'Main consumes canonical archives; native build and tests are intentionally absent.'
    ;;
  *:false:false:skipped:skipped:skipped:skipped)
    echo 'iOS native checks were not needed for this event.'
    ;;
  *)
    echo "::error::Unexpected iOS CI results: event=$EVENT_NAME, needed=${IOS_NEEDED:-missing}, packages=${PACKAGES_RESULT:-missing}, build=${BUILD_RESULT:-missing}, archive=${ARCHIVE_RESULT:-missing}, publish=${PUBLISH_RESULT:-missing}"
    exit 1
    ;;
esac
