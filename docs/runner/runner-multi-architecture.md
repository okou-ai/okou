# Runner Multi-Architecture Rollout

This document describes the operational contract for running Okou runners on
more than one host CPU architecture.

## Core Invariant

Runner host architecture determines every architecture-specific runner output:

- Rust target triple
- Runner image manifest target
- Release asset name
- Deploy, promote, and rollback asset
- Host-bound test target

Do not choose these values independently in workflows. Use the shared helper
scripts so CI, release, deploy, rollback, and local development keep the same
mapping.

## Supported Targets

`.github/scripts/runner/runner-image-target.sh` is the implementation source of truth
for supported runner targets and derived metadata.

| Host `uname -m` | Rust target triple           | Release asset suffix | Release asset                      |
| --------------- | ---------------------------- | -------------------- | ---------------------------------- |
| `aarch64`       | `aarch64-unknown-linux-musl` | `aarch64-linux`      | `runner-v${VERSION}-aarch64-linux` |
| `x86_64`        | `x86_64-unknown-linux-musl`  | `x86_64-linux`       | `runner-v${VERSION}-x86_64-linux`  |

Runner release tags use `runner-rs-v${VERSION}`. Runner release assets use
`runner-v${VERSION}-${assetSuffix}`.

## Host Inventory

`AWS_METAL_RUNNER_HOSTS` is the single metal runner inventory for this rollout.
There is no separate architecture-specific host secret.

`.github/scripts/runner/runner-host-architecture-groups.sh` derives architecture
groups by probing each host with SSH:

```bash
ssh "${METAL_USER}@${host}" uname -m
```

The helper accepts the configured host inventory and emits architecture groups
for the supported target triples. Unsupported host architectures fail early.

The full local contract includes host lists and is intended for same-job use:

- `id`
- `label`
- `hosts`
- `target`
- `unameM`
- `assetSuffix`

The cross-job matrix contract is sanitized and excludes host lists:

- `id`
- `label`
- `target`
- `unameM`
- `assetSuffix`

The deploy and rollback target matrix contains only:

- `id`
- `label`
- `target`

Host lists must not be passed through GitHub Actions job outputs or matrix JSON.
Jobs that need concrete hosts resolve them locally for the selected group:

```bash
.github/scripts/runner/runner-host-architecture-groups.sh hosts "$RUNNER_HOST_GROUP_ID"
```

Jobs that need one representative host use the deterministic selector:

```bash
.github/scripts/runner/runner-host-architecture-groups.sh select-host "$RUNNER_HOST_GROUP_ID" "$JOB_REF" "$HOSTS"
```

## Workflow Consumers

Runner image production resolves architecture groups, builds one runner image per
configured group, and validates the manifest under that group's target triple.

Image builds and native behavior tests use the immutable revision captured in the
workflow event's `github.sha`. For pull requests, CLI, Runner, and Guest builds
therefore use the synthetic merge commit, and previews represent main plus the
PR rather than the bare PR branch. Push and merge-group builds use their captured
event revision as well. CLI bundling, binary input planning, compilation, image
preparation, and asset publication share this build revision; they do not
resolve a newer mutable merge ref mid-run.

Actions producer provenance is a separate identity. A pull-request run's API
`head_sha` is the PR head, not its checkout merge commit. The image workflow keeps
that value as `producer-head-sha` for reusable-binary producer metadata, and image
waiters retain PR-head run lookup. Image manifests use the event build revision
as `headSha`. Do not replace producer provenance with the merge SHA: cache trust
still compares producer metadata with the Actions API response.

Runner binary cache reuse is target-specific. Prepare resolves small references
for the current build-input digest; each image-build job downloads its own
binary directly from the trusted R2 cache. GitHub cache metadata is a lookup
index, not a second source of provenance validation for R2 objects. Cached
binaries are not re-uploaded as a combined GitHub artifact.

The binary input key hashes the committed source/build inventory, target and
embedded CLI content, not the source commit identity. To prevent release-please
version and changelog bumps from invalidating CI Runner, Guest, CLI, rootfs,
snapshot, and compiler caches, `runner-binary-build/` normalizes local Cargo
workspace package versions in `crates/*/Cargo.toml` and `crates/Cargo.lock` to
the constant high CI version `999.0.0` (both when hashing `normalized-inventory`
and when materializing the workspace before `validate-workspace` and
compilation), and excludes non-compiled `crates/**/CHANGELOG.md` and
`crates/**/README.md`. `Runner Image` opts into the same `999.0.0` CI version
for its embedded CLI and `@okouai/pi-agent-runtime` via `build-runner-cli`'s
`ci-stable-version: "true"` input (which defaults to `"false"`). Production
releases (`release-please.yml`), host CLI E2E (`turbo.yml`), canonical Desktop
builds (`desktop.yml`), and committed WASM reproducibility checks
(`check-tunnel-wasm`) retain real committed versions. The CLI contribution is
its actual package SHA-256 plus a canonical projection of the validated
manifest fields consumed by `crates/runner/build.rs`: CLI/Pi versions.
Fixed manifest schema/path and package SHA/size
agreement remain validated before lookup, but are not hashed again. Commit
provenance, JSON formatting/key order and unused manifest fields do not affect
reuse. Manifest validation preserves JSON
integer types and rejects duplicate compilation fields using Python 3, which is
available in the pinned Rust toolchain. Invalid CLI inputs fail before cache
lookup; private CLI artifact source and producer provenance remain verified.
Input schema 7 intentionally starts a new key space, so the first
build of each input combination misses once without migrating old references.
The digest and version-stabilizer helpers are themselves part of the committed
build inventory; changing their recipes also rotates keys without changing the
cache artifact schema.

### Package-bound CLI identity and local rootfs keys

Runner Image owns the CLI build for its current image. Its private package,
manifest and readiness record are uploaded under a unique producer run/attempt
name. Both architecture jobs consume its exact immutable artifact ID.

Turbo independently builds its host E2E CLI with the same build, integrity and
smoke action. Its serial E2E consumes that workflow's immutable artifact ID and
verifies the package against the captured event source before installation. Host
E2E selection is independent of metal hosts and runner image selection. If a private CLI
input expires, rerun its producer in the owning workflow before its consumers.

Production prepares CLI only for a Runner release, using the same build,
integrity and smoke action once before both architecture consumers. API builds
and deployments do not need a CLI package or public package URL. Rebuild a local
Runner to update its embedded CLI; globally linking a CLI does not update an
existing Guest's installed runtime.

The CLI postbuild step writes `okouBuildIdentity` into the existing packed
`package.json`. Its mandatory schema version 1 contains `piAgentRuntime` and `piSdk`
(the upstream version plus first-party patch-set digest); the existing package `version` remains the CLI
version. The record contains neither commit provenance nor its own final SHA or
size. Artifact preparation reads identity from the actual packed file, rather
than independently rereading workspace metadata after packing.

Native verification and Rust compilation require one regular packed
`package/package.json`, at most 16 KiB, with valid consumed fields and no duplicate
consumed keys or metadata entries. The compressed package remains bounded at
64 MiB; both readers cap the complete decompressed stream at 256 MiB and never
extract or execute package code. Missing identity or disagreement with the
external identity fails directly; there is no legacy-format fallback.
Commit provenance, actual package SHA/size, ready checksums and canonical asset
checks remain mandatory. Retain immutable historical packages while captured
contexts can still reference them; current API contexts use the installed CLI.
CLI changes trigger a Runner release through the existing release dependency.

The build-only native module `crates/runner/cli_package/mod.rs` validates external
inputs inside the existing Runner package. Compilation snapshots the exact
verified package buffer and generates `installed.json` through `guest-contracts`
from that same buffer's identity, SHA and size. Both are embedded resources;
rustc does not reread the mutable external package after validation. Runtime
staging only writes those trusted compiled bytes, without archive parsing,
identity comparison, SHA/size self-checks or installed-manifest regeneration.
External disk state still needs installation verification and exact cached-sidecar
comparison. No separate CLI package crate or runtime decoder is needed.

Pi executes this rootfs-installed CLI. See
[CLI deployment compatibility](../deployment-compatibility.md#runner-guest-and-cli-artifacts)
for deployment overlap and package lifetime requirements.

The **local rootfs** CLI contribution is only the build-time SHA-256 computed from
the verified package. Packed identity uniquely determines the installed versions;
package size follows from bytes and installation paths follow
from the CLI version and fixed rules. Installed metadata and exact sidecar
checks remain, but they are not independent hash inputs. Changes to installed
schema, serialization or fixed installation paths must rotate the local rootfs
recipe version. Local rootfs cache version 4 starts a new namespace without old-cache fallback. Shared R2 template
cache version 1, snapshot cache version 3, guest binaries, customization, disk,
CA and DNS inputs are unchanged.
This makes the authority and hash contract simpler; it does not establish a
higher cache-hit rate or measured build acceleration.

Targets without an available cache reference use the normal compile job, which
uploads the binary directly to the existing content-addressed R2 cache. Only
after verifying that object does it publish a small R2 manifest scoped to the
workflow run and input digest. The same target's compiler job then runs the
existing fresh-output shadow comparison and optionally publishes its small
GitHub reuse manifest, without waiting for another architecture's compiler or a
separately scheduled index job. Retained R2 byte verification and proven conflict
rejection happen before index upload; the upload remains immutable and optional.
Image-build jobs independently download and validate their fresh R2 bytes.
Neither binary payloads nor combined architecture bundles pass through GitHub
artifacts, and image consumers do not upload the binary again.

Discovery and shadow comparison use bounded GitHub REST API reads, including
exact artifact-ID downloads; no GitHub CLI bootstrap is required. Artifact
storage redirects receive no GitHub authorization, and index archives must
contain one bounded regular manifest. GitHub remains only a discovery index; a successfully
published target can be reused while unrelated producer-workflow jobs are still
running. Completed-run/source eligibility remains specific to the separate
shadow audit, not ordinary trusted-R2 cache reuse. Image production calls
`runner-image-architecture.yml` at the caller's revision for each configured
group. Each image depends only on its own compiler: a cache-hit target proceeds
with an intentionally skipped compiler, and a miss requires successful target
compilation. The image job validates this prerequisite contract before byte
reads or host effects. A failed or unexpectedly skipped compiler fails that
architecture; the outer matrix retains every configured result with fail-fast
disabled.

Fresh publication and download are required: missing configuration, storage
failures, invalid manifests, or binary hash/size mismatches fail the job. Cache-hit
downloads remain required as well. Required runner-binary compilation stays in
the existing compile job. Its transfer step and compiler-cache startup step
receive R2 credentials; credentials are not exported through `GITHUB_ENV` or
added to the build step.

### Guest binary reuse

On a full Runner miss, the target's compile job looks up each entry in
`crates/runner/guest-binaries.json` directly under
`runner-binaries/<target>/guests/<binary>/<input-digest>.zst`. Full hits skip
the compile job. `RUNNER_BINARY_CACHE_FORCE_MISS=true` bypasses Guest reads
and writes as well. Release builds do not consume this cache.

The digest binds the package, binary, target, toolchain, build scripts,
workspace manifest, Cargo configuration and flags to the committed inputs of
the package's transitive dependencies, using the same `999.0.0`-normalized
workspace `Cargo.toml` and `Cargo.lock` entries as `digest.sh` so version-only
bumps do not invalidate cached Guests. The lock graph conservatively includes
optional, development and other-platform dependencies. Local packages live in
`crates/<package>/`. Account for inputs outside those directories explicitly,
such as the versions read from `runner/scripts/build-template.sh` by
`guest-agent/build.rs`. A CLI bundle change alone does not invalidate Guests.

The trusted CI bucket stores the uncompressed SHA-256 and size in each object's
metadata. Only verified downloads enter the job's restore directory. Missing
or invalid entries are built independently to preserve Cargo feature isolation.
Runner embeds all Guests and records their hashes in the same manifest as a
cold build. Conditional uploads leave existing keys intact until the normal
seven-day prefix expiration. A failed Guest transfer costs reuse and does
not relax the required Runner transport checks.

### Compiler cache

The compile job uses sccache's S3 backend against the existing R2 bucket, under
`runner-sccache/arm64/` or `runner-sccache/x86_64/` (and `runner-sccache/macos-arm64/`
for macOS Desktop `okou-node` builds). Within each prefix, sccache
derives keys from the compiler and compilation inputs. Crate names and CI job
names are not extra namespace layers, so compatible compilations in other jobs
can reuse the same cache when configured with the same prefix.
These compiler outputs are separate from runner binary objects and manifests.
PR, merge-group, and main builds with
the existing R2 access share this cache; forks without those secrets cannot
populate it. The sccache server retains the startup step's credentials for its
job-local lifetime. Missing R2 configuration fails cache startup explicitly.

### Shared R2 sccache action

Jobs that use the shared compiler cache call
`.github/actions/setup-r2-sccache` once after checkout. The published
`vm0-toolchain-rust:20261225` and `vm0-dev:20261225` images include sccache 0.18.0
for both native host architectures; macOS Desktop jobs install the same pinned
`sccache@0.18.0` binary before calling the action. The action checks executable
availability before credentialed startup, validates the architecture
and R2 configuration, starts the job-local server, and exports only the compiler
settings needed by later steps:

```yaml
- uses: actions/checkout@v7.0.1

- name: Setup R2 sccache
  id: sccache
  uses: ./.github/actions/setup-r2-sccache
  with:
    architecture: ${{ matrix.id }}
    r2-access-key-id: ${{ secrets.R2_ACCESS_KEY_ID }}
    r2-secret-access-key: ${{ secrets.R2_SECRET_ACCESS_KEY }}
    r2-account-id: ${{ vars.R2_ACCOUNT_ID }}
    r2-bucket-name: ${{ vars.R2_USER_STORAGES_BUCKET_NAME }}
```

The `architecture` input selects a fixed compiler-cache namespace, not an
arbitrary cache prefix:

| Architecture input | Rust target                                             | sccache prefix                |
| ------------------ | ------------------------------------------------------- | ----------------------------- |
| `arm64`            | `aarch64-unknown-linux-musl`                            | `runner-sccache/arm64/`       |
| `x86_64`           | `x86_64-unknown-linux-gnu`, `x86_64-unknown-linux-musl` | `runner-sccache/x86_64/`      |
| `macos-arm64`      | `aarch64-apple-darwin`                                  | `runner-sccache/macos-arm64/` |

The action emits `started: true` only after startup and compiler exports succeed.
After compilation, callers report full human and JSON statistics to logs and the
job summary, including when compilation fails:

```yaml
- name: Report sccache statistics
  if: always() && steps.sccache.outputs.started == 'true'
  run: .github/scripts/report-sccache-stats.sh
```

Reporting receives no R2 credentials and is skipped when setup fails or is skipped,
so it cannot start an unconfigured cache in those paths. A missing executable,
failed startup, or missing R2 configuration fails selected setup explicitly. All fixed
base/Rust/development image references and the runner binary's hashed toolchain
contract use the same published release; a contract change rotates binary inputs.

Callers pass the existing R2 configuration explicitly. They do not pass a raw
prefix or add job, crate, branch, or commit namespaces. Use the action only once
per job so the server keeps the startup credentials for the complete compiler
lifetime without exposing them to later build steps.

Crates and Desktop Rust build and test jobs consume this architecture-only R2
sccache namespace directly (using `x86_64`, `arm64`, or `macos-arm64` according
to the target architecture). Pushes, merge groups, and same-repository pull
requests start the shared action; fork and Dependabot pull requests skip the
credentialed setup and run the same Cargo commands without sccache. A trusted
run that selects the action still fails when its R2 configuration is missing
instead of silently falling back. Compilation units are shared across PR,
merge-group, and main builds through this R2 sccache backend without per-job
Cargo `target/` archive caches.

### Production release compilation

Production releases, CI images, native acceptance and development deployments
use Cargo's `release` profile, with settings owned by `profile.release` in
`crates/Cargo.toml`: `lto=false` (retaining thin local LTO), four codegen units
and stripping. Guest and Runner compiler outputs use `target/<triple>/release`.
This applies to all workspace release builds. Runtime Runner profiles such as
`vm0/default` remain independent of the Cargo build profile.

Sharing a Cargo profile does not make independently built release, image and
test artifacts interchangeable. Their source and embedded-input identities
still apply. Manifest and compiler-contract changes naturally invalidate
canonical binary-input keys for both targets.

`build-runner-release-assets` uses the same shared R2 sccache action. The
release matrix resolves its Rust target through
`runner_image_sccache_architecture`, then passes the repo-level R2 secrets and
variables shown above. The job intentionally has no `environment: production`,
so compiler caching uses the test/development R2 bucket shared with CI rather
than the production-scoped user-storage bucket.

The downstream `resolve-r2-cache-credentials` job serves production host
image builds and Android releases. It reads the repository settings outside
`production` and passes encrypted credentials to the protected jobs. Both
consumers mask the keys after decryption. Runner exports them for subsequent
deployment steps. Android passes them only to its dependency restore command.

The production release job retains its separate guest and embedded Runner
compilation phases together with the existing release creation, asset upload,
Slack notification, and deployment behavior. The guest phase compiles each
guest package from `crates/runner/guest-binaries.json` in its own `cargo build`
invocation so Cargo does not unify transitive features across independent guest
binaries.

All release Cargo builds use stable `--timings`. The guest phase clears
`target/cargo-timings` before starting and uploads every timestamped
`cargo-timing-*.html` report from the per-package guest builds before the
embedded Runner build runs; the embedded Runner phase then uploads its own
`cargo-timing.html` report. Download the
`runner-release-guest-build-timings-<target>-<attempt>` and
`runner-release-build-timings-<target>-<attempt>` artifacts from the release-please
run; they are retained for seven days. Uploads are attempted after success or
failure when that build ran, and missing reports or upload failures do not change
the compilation or publication result. The reports show compilation-unit timing
and concurrency, not a detailed LLVM or linker profile.

The shared R2 compiler cache avoids GitHub's branch-scoped storage and quota.
Cache backend statistics in the compile job report actual hits, misses, and
write errors; binary and image validation remain required.

### Runner binary transport and downloads

Required consumer GETs use `runner-binary-download.sh`: at most three complete
download attempts, with 1s/2s backoff and a new partial file each time. Cached
GETs retain their 60s attempt deadline and have a 198s total transfer budget.
Each fresh manifest/binary GET retains a 120s attempt ceiling and has a 240s
total budget. The helper reserves the 5s termination grace and shortens later
attempts to fit the remaining budget. Two fresh GETs therefore consume at most
480s of transfer time. They run in the per-architecture image `build` job in
[`runner-image-architecture.yml`](../../.github/workflows/runner-image-architecture.yml),
whose 20-minute timeout also covers setup, validation, provisioning, and image
preparation.

Required GETs and publication requests set `AWS_MAX_ATTEMPTS=1` and
`AWS_RETRY_MODE=standard`, so their helpers own retries without multiplying SDK
request attempts. Publication's shared deadline and verified write recovery are
documented in the [Runner tool owner](../../.github/scripts/runner/README.md).
Socket connect/read limits remain 5s/30s. Timeouts (exit 124), throttling,
temporary service failures and recognized transport interruptions are retried.
Authorization, configuration, missing artifacts, unknown errors and signal
exits fail without another attempt. Validation failures are outside the retry
loop. Exhaustion fails the required job; there is no compile fallback or
automatic workflow rerun. Cache lookup and reference identity policies are unchanged.

The shared R2 helper requests `AWS_CLI_ERROR_FORMAT=json` and classifies service errors
by code, never provider message text. AWS CLI's general transport exceptions
remain unstructured, so only known SDK-owned transport prefixes are recognized.
Unsupported or changed error formats remain unknown rather than guessed.
Logs contain only fixed operation/target labels, attempt count, elapsed time,
local/download byte counts, exit status and a safe category. Connection and read
timeouts have distinct categories; neither establishes an underlying network hop.
Raw provider output stays private
and is removed with temporary files. SIGINT/SIGTERM/SIGHUP interrupt both
downloads and backoff, terminate owned work and prevent retry/publication.

References: [AWS CLI retry ownership](https://docs.aws.amazon.com/cli/latest/userguide/cli-configure-retries.html),
[CLI error formatting](https://github.com/aws/aws-cli/blob/v2/awscli/errorhandler.py),
[post-call streaming output](https://github.com/aws/aws-cli/blob/v2/awscli/customizations/streamingoutputarg.py),
and [Botocore transport exceptions](https://github.com/boto/botocore/blob/develop/botocore/exceptions.py).

Fresh reference keys omit the attempt number so a consumer-only rerun can read
an earlier successful producer. The manifest retains the producer attempt.
References use `runner-binaries/transports/<run_id>/<binary_input_digest>.json`
and contain only metadata. This prefix serves this repository, and the input
digest already includes the target. The manifest still validates the repository,
run ID, target, and input digest. Producer and consumer jobs use the same checked-out
scripts, so older runs and their reruns keep using their original key format.
Binary objects keep their existing keys and cache schema. This workflow does not
delete the small run references or configure bucket expiration. Cache-Control is
not an object-retention policy. Small image manifests also continue to use GitHub
artifacts; this is a binary-transport change, not complete artifact-service removal.

Crates host-bound tests resolve the same sanitized matrix and run architecture
specific checks, including NBD COW tests, on matching metal. Jobs that need an
actual host resolve the host subset inside the job instead of reading hosts from
the matrix.

Crates plans its test target with `selection-plan KEY` using the same
deterministic host selection as `runner-test-prepare`. That job waits for the
shared Runner Image workflow's manifest and validates the entire selected
architecture group without compiling or building an image. The full matrix still
drives NBD COW and rootfs process tests. The Crates CI gate requires selected-target
image preparation when applicable, including on reruns. Turbo runner preparation
validates all configured architecture manifests before starting the runner.

Native host CPU placement and guest RPC tests compile after `runner-host-groups`
resolves the architecture inventory, in parallel with `runner-test-prepare`
waiting for its selected image. The `host-cpu-fairness-build` and
`guest-rpc-firecracker-build` jobs both use the `release` profile and the shared
R2 compiler cache (`host-cpu-fairness-build` derives its cache architecture from
the selected target; `guest-rpc-firecracker-build` uses its matrix leg's
architecture). Compilation does not use a metal host, rootfs, or snapshot.

The host CPU artifact compiles for the selected target and executes with the host
and immutable image hashes supplied by `runner-test-prepare`. The historically
named `host-cpu-fairness-test` job pins `HOST_CPU_TEST_MODE=placement` and runs only
the exact real-Guest cgroup placement, launch/cancellation, and cleanup case.
CPU saturation, service/borrowing ratios, and scheduling-gap measurements require
explicit execution on a reserved host, as described by the
[native driver](../../crates/sandbox-firecracker/tests/native/README.md) and
[shared-host testing guide](../testing.md#shared-native-ci-hosts). The compiled
artifact retains that ignored measurement case without executing it in shared CI.
Guest RPC filesystem acceptance builds and executes the full configured architecture matrix, requiring
both amd64 and ARM64. Each consumer selects a host from its matching architecture
group and waits for that target's validated Runner Image manifest to supply its
immutable rootfs and snapshot hashes. Its `runner-test-prepare` dependency remains
an image-preparation gate; that job's selected-target outputs do not supply the
other matrix legs. Execution requires both its compiled test and matching image.

Each producer uploads its compressed test binary and provenance to R2 under
`runner-binaries/<target>/<run_id>/<producer_attempt>/<test>.zst` and the matching
`.json` key. This follows the existing runner binary layout: the first directory
is the validated target triple (`aarch64-unknown-linux-musl` or
`x86_64-unknown-linux-musl`). These objects transfer a compiled test between jobs in the same
workflow run; they are not reused across runs or PRs. They use the existing
seven-day lifecycle policy for the `runner-binaries/` prefix.

Before contacting metal, the consumer validates the source SHA, repository,
workflow run, producer attempt, test identity, target, and binary hash. A
consumer-only rerun uses the earlier successful producer's attempt, even when its
own attempt has advanced. Matrix producers publish distinct architecture-named
attempt outputs, and each consumer selects its matching output. A partial producer
rerun can leave the two architectures on different attempts; a shared matrix
output would lose that provenance. Missing, expired, or invalid artifacts fail the job;
rerun the producer to publish a fresh artifact after expiration. There is no
fallback to another run or target.

The Crates gate requires both compilation and execution when a native test is
selected. A failed or skipped producer cannot turn its dependent execution into
an allowed skip. The existing selection rules still allow host CPU placement to be
omitted for unrelated changes and all native tests for release-only workflows.

Playwright uses the same metal inventory to bootstrap the runner exercised by
the deployed product chat flow. Architecture-specific runner behavior remains
in the host-bound crates checks instead of being duplicated in product E2E.

Release publishing builds runner assets for all supported target triples. The
asset names come from `.github/scripts/runner/runner-image-target.sh`.

Production build, promote, and rollback resolve the deploy/rollback target
matrix from the configured inventory. Each matrix leg downloads or uses the
runner binary matching that group's target and passes `runner_target` to Ansible.

Ansible deploy and rollback validate the remote host architecture before
installing, promoting, or rolling back a runner binary. A target and remote
architecture mismatch should fail before mutating the runner service.

## Local Development

`scripts/dev-runner.sh` derives the runner target from the remote host
architecture by default.

Set `RUNNER_TARGET_TRIPLE` only when you need to force a supported target. The
script validates that the forced target matches the remote host `uname -m` before
building and uploading the runner.

## Dispatch Boundary

Current runner dispatch is not architecture-aware. The mixed-architecture rollout
selects the correct binary and image artifacts for each runner host, but it does
not guarantee that a profile or run always lands on a fixed CPU architecture.

Workspace and sandbox reuse are runner-local, so a local workspace is not shared
across different runner machines. If the product needs fixed-architecture
scheduling semantics later, that should be handled as a separate control-plane
design.

## Validation Checklist

Record dated validation evidence in the rollout issue or PR, grouped by
architecture group. Do not mark an architecture as runtime-validated solely
because cross-compilation or release asset publication succeeded.

For each configured architecture group, record evidence for:

| Area                      | Evidence to record                                                                               |
| ------------------------- | ------------------------------------------------------------------------------------------------ |
| Runner image production   | The matrix leg built the image and uploaded a target-specific manifest.                          |
| Runner image consumption  | Consumers resolved the matching target-specific manifest.                                        |
| NBD COW tests             | Host-bound NBD COW tests ran on matching metal.                                                  |
| Runner setup              | `runner setup` downloaded and verified Firecracker, kernel, and mitmdump artifacts.              |
| Rootfs and snapshot       | `runner build --profile vm0/default` built the template, rootfs, and snapshot on matching metal. |
| Snapshot restore          | A sandbox restored from the snapshot successfully.                                               |
| Local runner smoke        | A local runner claimed and completed a smoke job.                                                |
| Guest CLIs                | Chromium, Claude Code, Codex, Node global packages, PostgreSQL, Go, and Rust work in the rootfs. |
| Release asset             | The expected `runner-v${VERSION}-${assetSuffix}` asset exists.                                   |
| Deploy, promote, rollback | The host used the matching asset and passed architecture preflight.                              |

If a host architecture is not configured in `AWS_METAL_RUNNER_HOSTS`, record that
state explicitly instead of marking the architecture complete.
