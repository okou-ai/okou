# iOS archive promotion

The iOS pipeline separates merge-group validation/builds from production signing,
export, and TestFlight publication. Main never resolves packages, compiles, or
runs simulator tests to recover a missing archive.

## CI and test evidence

`.github/workflows/ios.yml` runs simulator checks on ordinary PRs and dispatches.
Bot-authored release PR updates are checked on Ubuntu first. The validator uses
the exact PR head and complete Git diff, including renamed-away inputs. Only
recognized release metadata can reuse successful App and package test steps from
an ancestor of the PR's protected `main` base with identical normalized native
source inputs. The gate links that exact run and attempt; it does not claim to
have tested a new SDK. The merge group independently verifies its actual
toolchain before reusing simulator evidence. Missing proof or non-metadata
changes select full native validation. An existing dispatch for the same head
is retained instead of repeated; the two release-refresh callers serialize
validation scheduling. Failed or cancelled validation remains a
visible failure rather than being automatically retried. Discovery uses GitHub's
history at the pinned main ancestor: up to 32 iOS-changing commits and the latest
change to each other native input path. Partial Git fetches avoid downloading
unrelated historical blobs. No matching executed tests retains the full native
path.
A main merge group with changed iOS inputs also builds an **unsigned device
Release archive**, with locked Swift packages and no production credentials.
GitHub normally runs Swift package tests, simulator validation and device
compilation in separate parallel jobs. Eligible team PRs on main may
dispatch the [Mac worker](../ops/ios-simulator-runner/README.md).
The default offloads only simulator tests for a single PR. Full native mode
also accepts up to two verified predecessors under the
[queue policy](../ops/ios-simulator-runner/README.md#queue-verification).
The worker runs SwiftLint, builds test products, runs both packages and
creates the unsigned archive for the exact queue commit.
The parent grants one matching child on runner 21 up to 20 seconds to accept.
Missing pickup or verified infrastructure failure permits one hosted attempt.
Compiler, lint and test failures block publication. Release evidence resolution,
signing and release delivery stay on GitHub.
Hosted simulator build/tests retain a 30-minute limit. Package tests and device
compilation retain 15-minute limits. Measure the complete required iOS path,
including staging, publication,
and the final gate. The merge queue has a 30-minute check-response window. The
simulator checkout retains bounded queue ancestry (32 commits; the current squash queue
merges at most five entries); the
archive builder needs only its own commit. Only release-only groups install an
R2 client on macOS to resolve potential prior evidence.
Cheap change detection selects the native jobs while the existing script
regressions run independently on Linux. Both archive publication and the required
gate still require those script checks to succeed. Detection and gate checkouts
contain only their executed scripts; detection retains the bounded Git ancestry.
The hosted simulator job captures its actual toolchain once and checks historical
evidence before downloading build caches or source artifacts. A verified hit
skips those downloads, compilation, simulator startup, and App tests within the
same job. A miss continues normally in that job; package tests and device
archive builds retain their independent parallel paths. Native execution resolves
locked dependencies and compiles before booting the explicit simulator, waits
for `simctl bootstatus`, and then runs the built tests.

The Ubuntu publisher requires either a verified `build-native-mini` receipt
for lint, both test suites and the archive or successful Linux lint and the
separate native producers, including exactly one simulator result.
It verifies job and step success, exact producer attempts,
complete source and toolchain fingerprints, and the archive checksum.
The full worker importer also validates the unsigned archive in isolation
before exposing it to the publisher. The same provenance checks apply when
a later release consumes stored inputs.

A release-only merge group performs no native work when a published archive and
its test record already match its complete input fingerprint. A queued commit
titled as a release starts one macOS resolver. It captures the actual toolchain
and verifies readiness, the manifest, the archive checksum, and the test evidence
with their builder provenance. Only that verified decision leaves the lint,
package, simulator, archive, and publication jobs skipped, and the required gate
accepts those skips for no other reason. The title only selects the attempt: the
classifier still examines the **whole group's diff**, not its branch name or
last commit. Other merge groups never start the resolver or wait for it.

A missing record selects the complete native path in the same run, where
simulator tests can still reuse a matching test record. When the queue entry that
introduced these inputs is still validating ahead of the group, the resolver
waits for its publication instead of repeating its build and tests; the group
cannot merge before that entry. A failed or undecided resolver starts nothing.

The classifier's conservative allowlist accepts release manifest versions, configured package changelogs,
simple version files, package.json top-level versions, configured JSON extra-files
whose top-level `version` is the only changed value, Cargo package versions and
local Cargo.lock package versions, and the exact release-please version line in
`ios/Config/Shared.xcconfig`. Other changes, including mixed code changes outside
iOS, run tests normally. Unrecognized metadata changes also run tests.

The fingerprint covers Git blob contents **and modes** for all tracked iOS files
(except `ios/CHANGELOG.md`), the iOS/proof/release workflows, the CI base resolver,
and release-please configuration. It also includes actual Xcode build version,
device and simulator SDK build versions, architecture, and simulator destination.
The values in `ios/version.txt` and the marked `MARKETING_VERSION` line are
normalized, so the archive and its tests share one identity across release
versions. The marketing version reaches the product only as
`CFBundleShortVersionString` bundle metadata; compiled code, resources, and
symbols are identical across versions. Promotion stamps that metadata together
with the build number, so an archive compiled before a version bump is the
archive of the release that follows it.
Dirty or untracked promotion inputs and `Local.xcconfig` are rejected.

Test records preserve repository, builder commit, run ID, and **run attempt**.
Readers consult GitHub's exact run-attempt API. Both the selected simulator
job and `test-packages` must have succeeded in a main merge group, including
their actual test steps. Historical runs with only `build-test` remain valid.
Readers fetch the builder commit when necessary and recompute
its fingerprint; claimed JSON hashes alone are insufficient. Missing test evidence
selects full tests; corrupt evidence, permission errors, or unverifiable
provenance stop the pipeline rather than masquerading as a cache miss.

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

When the background Release writer needs a new compiler key, it starts with
an empty compiler cache if the previous compressed payload exceeds 768 MiB.
It checks the receipt before downloading and still restores matching SwiftPM
sources. This limit applies only to inherited history. Exact hits, diagnostic
builds and merge-group readers can still use larger verified payloads.

The R2 lifecycle rule for `ios-build-cache/` expires objects 14 days after
upload. Reads do not extend this period. When a main warmer finds an exact
hit at least seven days old, it downloads, verifies and republishes that
cache in the other slot without requiring a new compilation. Inactive caches
can expire. A missing object triggers the normal cold build and refill path.

Readers use the latest receipt. SwiftPM requires an exact toolchain, destination
and lockfile match. Xcode can reuse compatible entries from previous revisions
within the same target, Xcode/SDK builds and architecture. Staging selects an
exact seed using the lockfile and non-test Swift sources. Xcode validates each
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
okou-ios/tests/<test-input-sha256>/evidence.json
okou-ios/archives/<archive-input-sha256>/<builder-sha>/<run-id>/<attempt>/archive.tar.gz
okou-ios/archives/<archive-input-sha256>/<builder-sha>/<run-id>/<attempt>/manifest.json
okou-ios/inputs/<archive-input-sha256>/ready.json
okou-ios/releases/<release-target-sha>/mapping.json
```

The archive and manifest are uploaded first; readiness is written **last**. Each
builder has a unique namespace, so simultaneous builds cannot combine one run's
archive with another's manifest. The first completed exact-input readiness marker
wins and cannot be overwritten by a later successful run. A losing publisher
verifies the existing complete archive. Test evidence and readiness are separate:
a successful upload does not prove tests passed.

The manifest binds the archive SHA-256, full inputs/toolchain, app version,
builder identity, and exact prior/current test evidence. Readiness binds its
canonical manifest key and manifest SHA-256. Publication can fail if the installed
AWS CLI or R2 does not support conditional writes; there is no unconditional-write
fallback. Repository Actions read permission is required to verify provenance.

## Production consumption and release mapping

`publish-ios-testflight` remains behind the existing **production approval** and
checks out `release-please.outputs.release_target`. Before calling App Store
Connect, it computes that checkout's actual fingerprints, waits up to ten minutes
for the **exact** readiness key, checks provenance and both checksums, and safely
unpacks the device archive. It does not list archives, choose a latest successful
run, or assume the merge-group and main SHAs match. The archive is bound to the
release by that fingerprint, not by the version it was compiled under.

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

The standard TestFlight & App Store export is distributed automatically only to
the configured internal group. External testing and App Store review require
separate submissions in App Store Connect. Processing/group availability checks
and private symbol retention remain unchanged. Signing material and temporary
IPA files are deleted on exit. A missing mapping input, archive, checksum, source
identity, toolchain, or signing verification fails without rebuilding or
retesting. Recovery requires
restoring the exact immutable object or fixing the cause, not selecting another
build. Runner-image Xcode/SDK drift between build and consumption also fails
closed and requires matching merge-group inputs to be built again through CI.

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
first promoted build. The first merge group running this protocol has no
matching evidence, so it runs full tests and seeds the immutable records. No
pre-protocol proof artifacts are eligible for promotion.

## Verification without Apple access

```sh
python3 ios/scripts/archive-promotion.test.py
python3 ios/scripts/archive-proof.test.py
bash ios/scripts/test-ci.sh
node --test ios/scripts/testflight.test.mjs
```

Promotion tests invoke the real CLI with temporary Git repositories and files;
only external R2/GitHub commands are replaced. They cover differing builder/main
SHAs, release reuse of a prior archive and its tests, waiting for a queued
builder, missing evidence/full tests, mixed groups, input
invalidation, independent native-job provenance and input agreement, bounded
queue ancestry, immutable readiness, checksums, missing objects, and safe
extraction. Generated archive placeholders test the protocol, not native
compilation, signing, or TestFlight availability.
