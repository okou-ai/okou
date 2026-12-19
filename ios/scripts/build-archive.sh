#!/usr/bin/env bash
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
: "${IOS_ARCHIVE_DIR:?IOS_ARCHIVE_DIR is required}"
if [ -e ios/Config/Local.xcconfig ]; then
  echo 'Remove ios/Config/Local.xcconfig before a release archive' >&2
  exit 1
fi
work="$IOS_ARCHIVE_DIR"
mkdir -p "$work"
phase=${1:-all}
case "$phase" in
  all | prepare | compile) ;;
  *) echo "usage: build-archive.sh [all|prepare|compile]" >&2; exit 2 ;;
esac
version=$(<ios/version.txt)
resolved=ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
xcode_args=(
  -project ios/Okou.xcodeproj -scheme Okou -configuration Release
  -destination 'generic/platform=iOS' -derivedDataPath "$work/DerivedData"
  -clonedSourcePackagesDirPath "$work/SourcePackages"
  -onlyUsePackageVersionsFromResolvedFile -disableAutomaticPackageResolution -skipPackageUpdates
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY= DEVELOPMENT_TEAM=
  MARKETING_VERSION="$version" CURRENT_PROJECT_VERSION=1
)
if [[ -n "${IOS_PACKAGE_SOURCES_DIR:-}" ]]; then
  xcode_args+=(-scmProvider system -disablePackageRepositoryCache)
fi
if [[ "${IOS_ARCHIVE_CACHE_ENABLED:-false}" == true ]]; then
  xcode_args+=(
    COMPILATION_CACHE_ENABLE_CACHING=YES
    COMPILATION_CACHE_ENABLE_DIAGNOSTIC_REMARKS=YES
  )
fi
# The cache writer can publish locked sources before the expensive archive.
# Normal archive and proof callers run both phases in the same invocation.
if [[ "$phase" != compile ]]; then
  cp "$resolved" "$work/Package.resolved.before"
  xcodebuild -version
  ios_archive_phase_started=$SECONDS
  xcodebuild "${xcode_args[@]}" -resolvePackageDependencies
  cmp "$resolved" "$work/Package.resolved.before"
  echo "iOS archive dependency preparation: $((SECONDS - ios_archive_phase_started)) seconds"
  if [[ "$phase" == prepare ]]; then
    exit 0
  fi
else
  # Check the snapshot from preparation before consuming its workspace.
  cmp "$resolved" "$work/Package.resolved.before"
fi
ios_archive_phase_started=$SECONDS
xcodebuild "${xcode_args[@]}" -archivePath "$work/Original.xcarchive" -showBuildTimingSummary archive
cmp "$resolved" "$work/Package.resolved.before"
echo "iOS archive compilation: $((SECONDS - ios_archive_phase_started)) seconds"
ios_archive_phase_started=$SECONDS
python3 ios/scripts/archive-proof.py validate "$work/Original.xcarchive" --version "$version"
tar -czf "$work/archive.tar.gz" -C "$work" Original.xcarchive
python3 - "$work" <<'PY'
import hashlib, pathlib, sys
work = pathlib.Path(sys.argv[1])
with (work / 'archive.tar.gz').open('rb') as archive:
    checksum = hashlib.file_digest(archive, 'sha256').hexdigest()
(work / 'archive-sha256.txt').write_text(checksum + '\n')
PY
echo "iOS archive validation and packaging: $((SECONDS - ios_archive_phase_started)) seconds"
