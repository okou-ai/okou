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

if [[ "${IOS_BYPASS_TEST:-false}" == true ]]; then
  if [[ "${EVENT_NAME:?EVENT_NAME is required}:${IOS_NEEDED:-}:${IOS_RELEASE:?IOS_RELEASE is required}" != merge_group:true:false ||
        -n "${IOS_REUSED_TESTS:-}" ||
        "${LINT_RESULT:-}:${PACKAGES_RESULT:-}:${BUILD_RESULT:-}:${MINI_RESULT:-}:${NATIVE_MINI_RESULT:-}:${PREVIEW_RESULT:-}" != skipped:skipped:skipped:skipped:skipped:skipped ]]; then
    echo "::error::Invalid iOS test bypass: event=$EVENT_NAME, needed=${IOS_NEEDED:-missing}, release=$IOS_RELEASE, lint=${LINT_RESULT:-missing}, packages=${PACKAGES_RESULT:-missing}, build=${BUILD_RESULT:-missing}, mini=${MINI_RESULT:-missing}, native=${NATIVE_MINI_RESULT:-missing}, preview=${PREVIEW_RESULT:-missing}"
    exit 1
  fi
  echo '::warning::CI_BYPASS_IOS_TEST is enabled; bypassed iOS native checks (swiftlint, test-packages, build-test) in merge_group.'
  exit 0
elif [[ "${IOS_BYPASS_TEST:-false}" != false ]]; then
  echo "::error::Invalid IOS_BYPASS_TEST value: ${IOS_BYPASS_TEST}"
  exit 1
fi

# A complete, verified result is the only release path without native jobs.
# The gate must never cover up an unexpected or failed producer.
if [[ -n "${IOS_REUSED_TESTS:-}" ]]; then
  if [[ "$EVENT_NAME:$IOS_NEEDED:$IOS_RELEASE:$SCRIPTS_NEEDED" != merge_group:true:true:false ||
        "$LINT_RESULT:$PACKAGES_RESULT:$BUILD_RESULT:$MINI_RESULT:$NATIVE_MINI_RESULT:$PREVIEW_RESULT" != skipped:skipped:skipped:skipped:skipped:skipped ]]; then
    echo "::error::Unexpected producers or event for reused iOS checks"
    exit 1
  fi
  echo 'Verified prior SwiftLint, Swift package and simulator checks.'
  exit 0
fi

case "${EVENT_NAME:?EVENT_NAME is required}:${IOS_NEEDED:-}:${IOS_RELEASE:?IOS_RELEASE is required}" in
  merge_group:true:true)
    if [[ "${NATIVE_MINI_RESULT:-}:${MINI_RESULT:-}" != skipped:skipped ]]; then
      echo "::error::A release without prior checks requires hosted validation"
      exit 1
    fi
    ;;
  *:*:false) ;;
  *) echo "::error::Unexpected iOS release: $EVENT_NAME:$IOS_NEEDED:$IOS_RELEASE"; exit 1 ;;
esac

# A selected check needs exactly one producer. Only the full importer verifies lint.
case "${IOS_NEEDED:-}:${NATIVE_MINI_RESULT:-}:${LINT_RESULT:-}" in
  true:skipped:success | true:success:skipped | false:skipped:skipped) ;;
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

# The native worker covers lint and both test suites on ordinary queue entries.
case "${NATIVE_MINI_RESULT:?NATIVE_MINI_RESULT is required}" in
  success)
    if [[ "$EVENT_NAME:$IOS_NEEDED:$PACKAGES_RESULT:$BUILD_RESULT:$MINI_RESULT" != merge_group:true:skipped:skipped:skipped ]]; then
      echo "::error::Unexpected producers with native worker"
      exit 1
    fi
    echo 'Verified native worker lint and both test suites passed.'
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

case "$EVENT_NAME:${IOS_NEEDED:-}:${PACKAGES_RESULT:-}:${BUILD_RESULT:-}" in
  merge_group:true:success:success)
    echo "Swift package and simulator checks passed."
    ;;
  pull_request:true:success:success | workflow_dispatch:true:success:success)
    echo 'Swift package tests, iOS app build, simulator tests, and staging device artifacts passed.'
    ;;
  push:true:skipped:skipped)
    echo 'Main push validation does not repeat native tests.'
    ;;
  *:false:skipped:skipped)
    echo 'iOS native checks were not needed for this event.'
    ;;
  *)
    echo "::error::Unexpected iOS CI results: event=$EVENT_NAME, needed=${IOS_NEEDED:-missing}, packages=${PACKAGES_RESULT:-missing}, build=${BUILD_RESULT:-missing}"
    exit 1
    ;;
esac
