#!/usr/bin/env bash
# Build a non-publishing, unsigned staging device IPA for BrowserStack.
# Requires Xcode, IOS_ARCHIVE_DIR, and the public CLERK_PUBLISHABLE_KEY_PREVIEW
# repository variable in OKOU_STAGING_CLERK_PUBLISHABLE_KEY. Outputs are private
# Actions artifacts; no signing credentials or preview bypass values are used.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
: "${IOS_ARCHIVE_DIR:?IOS_ARCHIVE_DIR is required}"
: "${OKOU_STAGING_CLERK_PUBLISHABLE_KEY:?CLERK_PUBLISHABLE_KEY_PREVIEW is required}"
case "$OKOU_STAGING_CLERK_PUBLISHABLE_KEY" in
  pk_test_*) ;;
  *) echo 'Staging requires a Clerk TEST publishable key.' >&2; exit 1 ;;
esac
if [[ -e ios/Config/Local.xcconfig ]]; then
  echo 'Remove ios/Config/Local.xcconfig before a staging archive.' >&2
  exit 1
fi

work="$IOS_ARCHIVE_DIR"
mkdir -p "$work/preview"
version=$(<ios/version.txt)
resolved=ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
cp "$resolved" "$work/Package.resolved.before"
xcode_args=(
  -project ios/Okou.xcodeproj -scheme Okou -configuration Staging
  -destination 'generic/platform=iOS'
  -derivedDataPath "$work/DerivedData" -clonedSourcePackagesDirPath "$work/SourcePackages"
  -onlyUsePackageVersionsFromResolvedFile -disableAutomaticPackageResolution -skipPackageUpdates
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY= DEVELOPMENT_TEAM=
  MARKETING_VERSION="$version" CURRENT_PROJECT_VERSION=1
  OKOU_STAGING_CLERK_PUBLISHABLE_KEY="$OKOU_STAGING_CLERK_PUBLISHABLE_KEY"
  COMPILER_INDEX_STORE_ENABLE=NO
  COMPILATION_CACHE_ENABLE_CACHING=YES COMPILATION_CACHE_ENABLE_DIAGNOSTIC_REMARKS=YES
)
xcodebuild -version
phase=$SECONDS
if [[ -n "${IOS_PACKAGE_SOURCES_DIR:-}" ]]; then
  python3 ios/scripts/prepare-package-sources.py "$resolved" "$work" "$IOS_PACKAGE_SOURCES_DIR"
elif [[ "${GITHUB_ACTIONS:-}" == true ]]; then
  # The trusted main warmer and partial reruns fetch their own pinned revisions.
  python3 ios/scripts/prepare-package-sources.py "$resolved" "$work"
fi
if [[ -f "$work/package-sources.gitconfig" ]]; then
  xcode_args+=(-scmProvider system -disablePackageRepositoryCache)
fi
xcodebuild "${xcode_args[@]}" -resolvePackageDependencies
cmp "$resolved" "$work/Package.resolved.before"
echo "iOS Staging dependency preparation: $((SECONDS - phase)) seconds"
phase=$SECONDS
xcodebuild "${xcode_args[@]}" -archivePath "$work/Staging.xcarchive" -showBuildTimingSummary archive
cmp "$resolved" "$work/Package.resolved.before"
echo "iOS Staging compilation: $((SECONDS - phase)) seconds"
phase=$SECONDS
python3 ios/scripts/preview-artifact.py "$work/Staging.xcarchive" "$work/preview" --version "$version"
echo "iOS Staging validation and packaging: $((SECONDS - phase)) seconds"
