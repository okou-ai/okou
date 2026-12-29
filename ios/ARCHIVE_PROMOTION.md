# iOS archive promotion

The merge queue validates iOS and records test evidence. A push to main builds
the unsigned Release archive from the merged release commit. Production signing,
export and TestFlight publication use a verified archive without rebuilding.

## CI and test evidence

`.github/workflows/ios.yml` runs simulator checks on ordinary PRs and dispatches.
Bot-authored release PR updates are checked on Ubuntu first. The validator uses
the exact PR head and complete Git diff, including renamed-away inputs. Only
recognized release metadata can reuse successful App and package test steps from
an ancestor of the PR's protected `main` base with identical normalized native
source inputs. The gate links that exact run and attempt; it does not claim to
have tested a new SDK. The merge group independently verifies
lint and both test suites against the pinned toolchain. Missing proof or non-metadata
changes select full native validation. An existing dispatch for the same head
is retained instead of repeated; the two release-refresh callers serialize
validation scheduling. Failed or cancelled validation remains a
visible failure rather than being automatically retried. Discovery uses GitHub's
history at the pinned main ancestor: up to 32 iOS-changing commits and the latest
change to each other native input path. Partial Git fetches avoid downloading
unrelated historical blobs. No matching executed tests retains the full native
path.

Change detection selects tests from the **whole merge group**. Each squash entry
has a required check. Only the entry whose subject starts with `chore: release`
and whose own diff changes `ios/version.txt` must transfer its check selection.
No entry waits for a Release device build.

Eligible ordinary PRs on main can use the
[Mac worker](../ops/ios-simulator-runner/README.md). The default offloads
simulator tests for a single PR. Full native mode runs SwiftLint and both
test suites and accepts up to five verified queue predecessors. Linux checks
the worker identity, toolchain and input fingerprints. The parent grants one
matching child on runner 21 up to 20 seconds to accept. Missing pickup or
verified infrastructure failure permits one hosted attempt. Compiler, lint
and test failures block the required check.

After an ordinary first-attempt merge group passes its required checks,
`ci-gate-ios` compares the simulator and Swift package inputs. It uploads
one unzipped JSON receipt to GitHub Actions for seven days. The receipt
binds the repository, queue commit, run, attempt, normalized test fingerprint
and actual toolchain. Ordinary entries need no publication credentials.
Ordinary reruns may include producers from earlier attempts and do not issue receipts.

For an iOS release, `detect` checks the entire group against the metadata
allowlist below. Linux computes the normalized fingerprint with the same
Xcode, SDK, architecture and simulator pins used to verify the Mac worker.
It looks up an ordinary receipt by fingerprint, reconstructs the raw JSON
and verifies its digest. The original run must be a successful iOS merge
group on main, its commit must have landed, and its SwiftLint, package and
App test steps must have passed. A verified worker import counts for the
checks it covers. The fingerprint is recomputed at the original commit.

Only a complete match skips SwiftLint, package preparation and both native
jobs. A mixed group, missing or expired receipt, toolchain change, invalid
proof or lookup timeout runs the full hosted checks. Script checks still
run whenever selected. The required `ci-gate-ios` rejects any unexpected
producer on the reuse path and requires all three checks on the hosted path.

For either path, the gate transfers a small raw JSON file in GitHub Actions
for seven days. It records the exact source selected during detection, or
the matching hosted inputs with each successful producer attempt. A partial
rerun may keep earlier successful jobs. The gate uses the current attempt
for its own transfer and needs no publication credentials. No R2 write or
separate test publication job runs in the queue.

Hosted simulator build/tests retain a 30-minute limit. Package tests and
device compilation retain 15-minute limits. Measure the complete required
iOS path through the final gate. The merge queue has a 30-minute check
window. Detection and release validation use 32 commits of queue ancestry
for up to five squash entries. The archive builder needs only its own commit.

The classifier's conservative allowlist accepts release manifest versions, configured package changelogs,
simple version files, package.json top-level versions, configured JSON extra-files
whose top-level `version` is the only changed value, Cargo package versions and
local Cargo.lock package versions, and the exact release-please version line in
`ios/Config/Shared.xcconfig`. Other changes, including mixed code changes outside
iOS, run tests normally. Unrecognized metadata changes also run tests.

The fingerprint covers Git blob contents **and modes** for all tracked iOS files
(except `ios/**/*.md` documentation), the iOS/proof/release workflows, the CI base resolver,
and release-please configuration. It also includes actual Xcode build version,
device and simulator SDK build versions, architecture, and simulator destination.
The values in `ios/version.txt` and the marked `MARKETING_VERSION` line are
normalized, so the archive and its tests share one identity across release
versions. The marketing version reaches the product only as
`CFBundleShortVersionString` bundle metadata; compiled code, resources, and
symbols are identical across versions. Promotion stamps that metadata together
with the build number. An earlier release with identical normalized inputs
can already own the immutable readiness record.
Dirty or untracked promotion inputs and `Local.xcconfig` are rejected.

Test records preserve repository, builder commit, run ID, and **run attempt**.
Readers consult GitHub's exact run-attempt API. A job's overall success
cannot stand in for the required step. A release that reused checks cannot
become an ordinary source of evidence for a later release.

## Building after merge

On a release push to main, `release-please.yml` starts `select-ios-archive`
alongside the production deployment queue. It walks the push's first-parent
history and selects the one release commit changing `ios/version.txt`. A later
PR in the push cannot change the checkout. A push with no iOS version change
skips the native build. Unknown history or ambiguous version changes fail closed.

`build-archive` compiles that commit on macOS without signing credentials.
The Ubuntu `publish-archive` job waits for release-please to confirm the same
release target. It downloads the artifact from this run using the successful
build attempt, verifies the exact main push and build step, recomputes the
inputs and checksum, and retrieves the gate's selection from a successful
queue run for the exact release commit. It checks the raw artifact digest,
gate step, original checks and inputs against the archive's **actual**
toolchain. Reuse also requires a fresh check of the metadata allowlist
and the source commit's presence on main. A discrepancy blocks publication.

The publisher writes the verified selection once to the release's
`validation.json` in R2. Retries can revalidate this binding after the
GitHub transfer expires. TestFlight requires this job and starts in parallel
with server deployments. Other products have no dependency on the iOS archive.

A failed selection or build alerts the configured release channel without
waiting for the production queue. A failed publication also sends an alert.
After fixing a transient failure, rerun the failed job in the original
`release-please` run. A publisher retry uses the original producer attempt
and a fresh publication namespace. If the gate transfer expires before
the first binding, rerun the original iOS merge-group workflow for that
release SHA. If the unsigned archive transfer expires, rerun `build-archive`
and its dependent jobs for the original release.
Never rerun successful signing or upload jobs to recover a missing input.

## Native build cache

The independent `iOS Build Cache` workflow can be dispatched on `main` to seed
SwiftPM sources and Xcode's official compilation cache for Xcode 27.1. Its
main-only warming job has a separate 30-minute cold-seeding limit. Cache warming
does not publish archives, run acceptance tests, or produce test evidence. No
required gate or release job waits for this independent workflow, so it is outside
the required iOS admission path.

The shared development R2 bucket (`R2_USER_STORAGES_BUCKET_NAME`) holds five
caches under `ios-build-cache/v1/`. Simulator and Release each have locked
SwiftPM sources and an Xcode compilation cache. Staging only stores compilations.
The compiler payload contains `DerivedData/CompilationCache.noindex` alone.
Signing inputs, applications, test results and promotion evidence stay separate.

Each serialized main writer alternates between two objects per cache. It uploads
to the inactive slot, checks the object identity and size, then publishes a small
receipt in GitHub Actions Cache under `ios-r2-v1-`. The receipt records the
input key, slot, upload time, size, ETag and SHA-256. The last published slot
stays available while its replacement uploads. Warmers probe exact objects
before skipping work. A new publication replaces the previous selection, so
reverting a lockfile or toolchain can require a cold build.

When the background Release or Staging writer needs a new compiler key, it starts with
an empty compiler cache if the previous compressed payload exceeds 768 MiB.
The writer checks the receipt before downloading. Release still restores
matching SwiftPM sources. This limit applies only to inherited history.
Exact hits, PR previews, diagnostic builds and release builders can still
use larger verified payloads.

The R2 lifecycle rule for `ios-build-cache/` expires objects 14 days after
upload. Reads do not extend this period. When a main warmer finds an exact
hit at least seven days old, it downloads, verifies and republishes that
cache in the other slot without requiring a new compilation. Inactive caches
can expire. A missing object triggers the normal cold build and refill path.

Readers use the latest receipt. SwiftPM requires an exact toolchain, destination
and lockfile match. Xcode can reuse compatible entries from previous revisions
within the same target, Xcode/SDK builds and architecture. Staging selects an
exact seed using the lockfile, `Config/Staging.xcconfig` and non-test Swift
sources. Staging uses per-file compilation with the Release optimization level
(`-O`). Release archives retain whole-module optimization. Xcode validates each
compilation's inputs on replay. `IOS_BUILD_CACHE_ENABLED=true` enables the
official compiler cache for both simulator validation and warming.

The workflows use `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID` and `R2_SECRET_ACCESS_KEY`
for cache access. Eligible CI readers authorize short-lived GETs before checkout.
They verify the archive size and SHA-256 before unpacking into a temporary
directory. Missing credentials, missing receipts and rejected downloads leave
the build cold. Required builds, tests and archive validation still run. Run
the persistent Release cache experiment on `main` so the seed shares the
Release writer's concurrency group. The uncached baseline needs no R2 access.

## Immutable shared artifact storage

Unsigned applications, dSYMs, evidence, and release mappings use the same static
artifact bucket as App and Desktop, configured by `R2_STATIC_BUCKET_NAME`
(currently `vm0-static-prod`). CI and the production consumer use repository-level
`R2_STATIC_ACCESS_KEY_ID` / `R2_STATIC_SECRET_ACCESS_KEY` secrets and the
`R2_ACCOUNT_ID` variable. Keep this artifact configuration shared across
environments: production must not override it with credentials for another bucket.
The old private-artifact `_DEV` secret names are also defined in the production
environment and therefore do not reliably select the repository's development
bucket credentials.

This bucket is publicly readable. Archives contain the open-source application,
public client configuration, and debug symbols, never signing material or server
credentials. The native builder rejects `Local.xcconfig` and receives no signing
secrets; signing and App Store Connect credentials remain in the approved
production job. Do not add non-public build configuration to these artifacts.
The separately retained workflow artifacts remain private.

No new credentials or infrastructure are required. Protect the `okou-ios/`
prefix from independent overwrite or retention cleanup while releases reference
it; deleting an object makes promotion fail closed. Existing private-bucket
objects are not copied or used as a fallback. Storage workflow changes invalidate
the input fingerprints, so CI must publish fresh matching artifacts to the static
bucket before production can consume them.

Objects use conditional `PutObject` with `If-None-Match: *`:

```text
okou-ios/releases/<release-target-sha>/validation.json
okou-ios/archives/<archive-input-sha256>/<builder-sha>/<run-id>/<attempt>/archive.tar.gz
okou-ios/archives/<archive-input-sha256>/<builder-sha>/<run-id>/<attempt>/manifest.json
okou-ios/inputs/<archive-input-sha256>/ready.json
okou-ios/releases/<release-target-sha>/mapping.json
```

The verified selection, archive and manifest precede **readiness**. Each
builder has a unique namespace, so simultaneous builds cannot combine one run's
archive with another's manifest. The first completed exact-input readiness marker
wins and cannot be overwritten by a later successful run. A losing publisher
verifies the existing complete archive. Test evidence and readiness are separate:
a successful upload does not prove tests passed.

The manifest binds the archive SHA-256, full inputs/toolchain, app version,
push SHA, build and publication attempts, and exact test evidence. Readiness binds its
canonical manifest key and manifest SHA-256. Publication can fail if the installed
AWS CLI or R2 does not support conditional writes; there is no unconditional-write
fallback. Repository Actions read permission is required to verify provenance.

## Production consumption and release mapping

`publish-ios-testflight` remains behind the existing **production approval** and
checks out `release-please.outputs.release_target`. Before calling App Store
Connect, it computes that checkout's actual fingerprints, waits up to ten minutes
for the **exact** readiness key, checks provenance and both checksums, and safely
unpacks the device archive. It does not list archives, choose a latest successful
run, or sign unverified input. A previous main build can own the same immutable
fingerprint when only release metadata changed.

After verification it writes an immutable `release-target → archive` mapping,
including the release version, the version the archive was compiled under, the
original builder SHA/run/attempt, manifest key/hash, archive hash, and test
evidence. A conflicting mapping for the same release target fails.
The same record is retained as a private workflow artifact for 90 days.

The existing App Store Connect preparation obtains the next build number and
internal group. `release-testflight.sh --archive <Original.xcarchive>` copies the
archive and stamps the release version and build number into the archive,
application, and extension Info.plist files before signing. Package resource
bundles that inherited the compiled version receive the release version. No
other file may change, and the stamped bundle versions must agree.
It expands each bundle's source entitlements for production, embeds its validated
distribution profile in that private copy, and signs the extension before the
containing app with a disposable keychain. Both profiles must authorize the
shared App Group and existing app Keychain group. Runtime Keychain identity is
fixed in each Info.plist, because `AppIdentifierPrefix` is empty while producing
the unsigned archive; validation checks it before promotion. It then calls
`xcodebuild -exportArchive`, never `archive`, `test`, or package resolution.
Before uploading, it verifies compiled Mach-O sections against the original,
release version/build number, `codesign --verify --deep --strict`, and the expected
team/bundle identities, both shared storage entitlements, production APNs and
Sign in with Apple on the main app, and disabled `get-task-allow`. The extension's
compiled sections and symbols have the same immutable archive contract as the
main executable.

The publisher records a successful upload of the verified TestFlight & App Store
export and retains private symbols. Apple processes the build asynchronously.
Configure [internal distribution](TESTFLIGHT.md#one-time-setup) in App Store
Connect. External testing and App Store review require separate submissions.
The script deletes signing material and temporary IPA files on exit.
A missing mapping input, archive, checksum, source
identity, toolchain, or signing verification fails without rebuilding or
retesting. Restore the exact immutable object or fix the cause. Runner-image
Xcode/SDK drift between validation, build and consumption requires a matching
toolchain or a new release through CI.

## Export-only proof and rollout boundary

`iOS Archive Promotion Proof` remains available for native validation. Its PR job
builds an unsigned device archive and proves metadata-only build-number changes.
It also promotes that real archive under a later version and requires that no
application bundle keeps the version it was compiled under.
On main, an explicit dispatch with `signing_export=true` uses production approval
and calls `--verify-archive`; it verifies distribution export/signing and never
accesses the App Store Connect API or uploads a build. The production script no
longer accepts a no-argument build-and-upload invocation.

The main signing/export prerequisite passed in
[run 37862058239](https://github.com/okou-ai/okou/actions/runs/37862058239) at commit
`3e0f689475709a63a8ed534d11f34e583e8ac3f6`. That proves the local distribution
export path, not App Store Connect acceptance or installation of this pipeline's
first promoted build. Only the main release workflow publishes canonical
archives. Proof artifacts are ineligible for promotion.

## Verification without Apple access

```sh
python3 ios/scripts/archive-promotion.test.py
python3 ios/scripts/archive-proof.test.py
bash ios/scripts/test-ci.sh
node --test ios/scripts/testflight.test.mjs
```

Promotion tests invoke the real CLI with temporary Git repositories and files;
only external R2/GitHub commands are replaced. They cover differing builder/main
SHAs, test-only predecessors, release builds, verified evidence reuse,
missing evidence, mixed groups, input
invalidation, independent native-job provenance and input agreement, bounded
queue ancestry, immutable readiness, checksums, missing objects, and safe
extraction. Generated archive placeholders test the protocol, not native
compilation, signing, or TestFlight availability.
