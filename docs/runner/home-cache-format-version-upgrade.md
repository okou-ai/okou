# Home Image Cache Format Version Upgrade SOP

Home image cache entries (`metadata.json` and generation-owned ext4 images)
outlive individual Runner processes and deployments. This document defines when
a change requires bumping `CACHE_FORMAT_VERSION` (`formatVersion`), how
on-demand in-Guest upgrades work, and the two-release gates required to retire
temporary upgrade code.

This SOP specializes
[Deployment Compatibility](../deployment-compatibility.md#runner-guest-and-cli-artifacts)
and [Fallbacks to Avoid](../fallback.md) for the Runner Home cache described in
[Runner Host Configuration](runner-host-configuration.md#home-layout-identity-and-retention).

## Change Classification (When to Bump `formatVersion`)

`HomeCacheMetadata`
([`crates/runner-lifecycle/src/home_image_cache/metadata.rs`](../../crates/runner-lifecycle/src/home_image_cache/metadata.rs))
stores seven core cache-mechanism fields (`formatVersion`, `cacheScope`,
`profileName`, `reuseKey`, `imageGeneration`, `lastCompletedAt`, `currentImage`)
and one optional [`business` object](#optional-business-data). The seven core
fields alone determine whether the metadata can identify a reusable image.
Classify each change before modifying `CACHE_FORMAT_VERSION`.

| Change type                                                             | Bump `formatVersion`? | Required transition pattern                                                                                                                                    |
| ----------------------------------------------------------------------- | --------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Optional `business` hints or their schemas                              | **No**                | Tolerate missing or invalid hints. Deploy readers first if a degraded re-sync is unacceptable.                                                                 |
| Non-business `metadata.json` field addition/removal (ext4 unchanged)    | **No**                | Two-release metadata cutover: Release 1 tolerant reader (legacy write preserved) -> drain + `.github/rollback-floors/` -> Release 2 writer cutover/clean.      |
| Incompatible Home ext4 filesystem layout, path, symlink, or permissions | **Yes (`N -> N+1`)**  | Follow the [On-Demand In-Guest Upgrade Contract](#on-demand-in-guest-upgrade-contract) and [Two-Release Rollout SOP](#two-release-rollout-and-retirement-sop). |

### Optional business data

Store all business-specific Home cache metadata under `business`, including
any new fields. Reserve other top-level fields for cache identity and
lifecycle. Each feature defines how to interpret its own hints and what
to do when they are unavailable.

Within a valid, size-bounded `metadata.json`, both `business` and every
field inside it are optional. If the object is missing, null or cannot be
decoded, proceed without business hints. Decode known fields independently
and ignore unknown keys. If one field is missing or invalid, treat only that
hint as absent and retain its valid siblings.

Losing business data must never invalidate an otherwise reusable Home or
prevent physical garbage collection. The usual core metadata and image
checks still apply.

- `business.storageFingerprints` tracks the last known mount versions.
  Missing, malformed or out-of-scope fingerprints yield an empty set.
- [`business.sessionSource`](session-archive-format.md#7-pressure-eviction)
  identifies the native Session for pressure eviction. Missing or invalid
  identity skips automatic backup for this generation.

Readers and writers use a single v4 shape. Across a rollout or rollback
between the top-level and nested fingerprint layouts, each reader can
reuse the other's Home with empty fingerprints. Publication records the
new mount state in the writer's layout.

### `storageFingerprints` Changes

When the first pass encounters missing hints, inventory and inspection scans
log one INFO summary with `reason="missing"` and the affected entry `count`.
Watcher classification, refill, startup reconciliation and GC rechecks do
not repeat the summary. Direct reads log the metadata path at INFO when the
fingerprints or the entire `business` object are missing.
Decode errors and unsafe paths still produce per-file WARN events on every read.

Keep two semantic boundaries in mind when changing `storageFingerprints`
([`crates/runner-types/src/storage_fingerprints.rs`](../../crates/runner-types/src/storage_fingerprints.rs)):

- At `build_storage_plan`
  ([`crates/runner-storage/src/storage_plan.rs`](../../crates/runner-storage/src/storage_plan.rs)),
  `Some(empty)` schedules cleanup and re-sync for all current mounts, even
  when their versions are unchanged.
- Because `Some(empty)` carries no record of previously mounted paths,
  `record_removed_mounts` cannot identify paths removed from the manifest.
  Files at those paths can remain in the Home after the next publication
  records the current mounts. When a mixed fleet requires uninterrupted
  removed-mount tracking, deploy a tolerant reader before switching writers.

### Metadata-Only Schema Changes

Top-level `RawHomeCacheMetadata` intentionally omits `deny_unknown_fields`, and
`GcMetadata`
([`crates/runner-lifecycle/src/home_image_cache/gc_metadata.rs`](../../crates/runner-lifecycle/src/home_image_cache/gc_metadata.rs))
reads only `{ imageGeneration, currentImage, lastCompletedAt }`. Metadata-only
changes do not require a `formatVersion` bump or image migration. The following
two-release procedure applies to core field changes. Optional fields under
`business` follow the [business data rules](#optional-business-data) above.

1. **Release 1:** accept the target metadata shape on read while keeping writes
   compatible with still-draining and rollback-eligible Runners.
2. **Gate:** verify old Runners have drained and exited, then pin Release 1 in
   `.github/rollback-floors/`.
3. **Release 2:** switch writers to the slim/new shape and delete temporary
   compatibility code.

Do not change `HomeImageCacheKey` digest inputs in
[`crates/runner-host/src/paths.rs`](../../crates/runner-host/src/paths.rs)
(including `HOME_DRIVE_LAYOUT`) as part of a metadata cleanup unless directory
relocation is an explicit goal.

## Architectural and Security Invariants

### Rejected Alternatives

- **Never mutate untrusted `home.img` on the host.** Cached Home images are
  guest-writable ext4 filesystems produced by untrusted workloads. Host
  `mount -o loop` exposes the bare-metal host kernel ext4 driver to untrusted
  filesystem metadata. `debugfs -w` still parses untrusted ext4 structures on
  the host, does not replay ext4 journals, and is error-prone for directory,
  symlink, and ownership transformations. Production Runner runs `mkfs.ext4`
  only when creating pristine fresh images
  ([`crates/sandbox-firecracker/src/home_drive_image.rs`](../../crates/sandbox-firecracker/src/home_drive_image.rs))
  and never mounts cached Home images on the host.
- **No background VM-rebind migration by default.** Migrating cold idle cache
  entries in the background requires Firecracker VM lifecycles. Reusing one VM
  across different tenants violates single-tenant Guest kernel isolation, while
  creating and destroying a VM plus copying blocks per cold LRU entry wastes
  host capacity across up to `MAX_HELD_HOME_STATES` entries. Eagerly rewriting
  untouched cold `vN` entries to `vN+1` before a rollback floor is in place also
  reduces rollback cache survival because pre-Release-1 Runners reject
  `formatVersion > N`.

### Core Invariants

1. **Adjacent window only (`N -> N+1`).** Accept at most one previous format
   version during an active transition. Do not build multi-hop migration chains
   or permanent legacy readers.
2. **Single Guest mount/upgrade chokepoint.** Route every cached Home startup
   path through the paired `MSG_HOME_DRIVE_MOUNT` / `/sbin/guest-home-mount`
   boundary.
3. **Confined Guest execution.** Never allow untrusted symlinks or mount tricks
   inside `/home/user` to affect Guest rootfs while upgrading.
4. **Source preservation and fail-closed isolation.** Never expose half-migrated
   bytes to the cache or idle pool, and keep the original `vN` cache entry
   intact on disk until a migrated `vN+1` generation commits atomically.
5. **Rollback safety.** Untouched cold `vN` entries remain readable by
   pre-Release-1 Runners; already-promoted `vN+1` entries fail closed on older
   Runners rather than being misinterpreted.

## On-Demand In-Guest Upgrade Contract

### 1. Metadata Version Window, Checkout Classification, and Discovery

- In
  [`crates/runner-lifecycle/src/home_image_cache/mod.rs`](../../crates/runner-lifecycle/src/home_image_cache/mod.rs),
  bump `CACHE_FORMAT_VERSION` from `N` to `N + 1` and add a temporary
  `MIN_MIGRATABLE_FORMAT_VERSION = N`.
- Update `validate_metadata_structure` in
  [`crates/runner-lifecycle/src/home_image_cache/metadata.rs`](../../crates/runner-lifecycle/src/home_image_cache/metadata.rs)
  to accept `MIN_MIGRATABLE_FORMAT_VERSION..=CACHE_FORMAT_VERSION` on read,
  while keeping `write_metadata_bytes_with_progress` strict
  (`metadata.format_version == CACHE_FORMAT_VERSION`) so Release 1 never writes
  a `vN` commit.
- Split checkout metadata error handling in
  [`crates/runner-lifecycle/src/home_image_cache/lifecycle.rs`](../../crates/runner-lifecycle/src/home_image_cache/lifecycle.rs)
  (which currently deletes the entry directory on any `read_valid_metadata`
  error) into explicit outcomes:
  - `formatVersion == N + 1`: normal current hit (standard `Move` handoff).
  - `formatVersion == N`: migratable hit (copy-on-upgrade handoff routed to the
    Guest `N -> N + 1` migrator).
  - Transient non-`NotFound` `LifecycleError::Io`: treat as a checkout miss
    without deleting the cache entry directory, releasing `entry_lock` and
    disabling publication (for example, `entry_lock = None` and
    `cache_key = None` so `promotion_target()` returns `None` and
    `HomeImagePromotionContext::promote` cannot acquire a late entry lock to
    overwrite the unreadable `vN`/`vN+1` entry with an empty fresh Home).
  - Corrupt or structurally invalid metadata, or a `formatVersion` outside the
    supported window: fail closed without mounting or misinterpreting the image
    layout, and purge the incompatible disposable entry so a fresh Home can be
    built.
- Update `metadata_is_publishable_held_home_state` in
  [`crates/runner-lifecycle/src/home_image_cache/lifecycle.rs`](../../crates/runner-lifecycle/src/home_image_cache/lifecycle.rs)
  to accept `MIN_MIGRATABLE_FORMAT_VERSION..=CACHE_FORMAT_VERSION`. Heartbeat
  `HeldHomeState` inventory must keep publishing `vN` entries so API affinity
  continues routing returning sessions to hosts that hold them; otherwise
  on-demand upgrades will not trigger.
- `GcMetadata`
  ([`crates/runner-lifecycle/src/home_image_cache/gc_metadata.rs`](../../crates/runner-lifecycle/src/home_image_cache/gc_metadata.rs))
  is independent of `formatVersion`, so `vN` and `vN+1` entries coexist under
  routine and pressure GC without GC metadata changes.

### 2. Copy-on-Upgrade Handoff and Atomic Replacement

- Record `source_format_version` on `HomeImageLease` and propagate
  `migrate_from_version: Option<u32>` through `sandbox::HomeDriveConfig`
  ([`crates/sandbox/src/config.rs`](../../crates/sandbox/src/config.rs)).
- Decouple **seed handoff acceptance** from **on-disk commit revocation
  (`consumed_cache_hit`)** on `HomeImageLease`
  ([`crates/runner-lifecycle/src/home_image_cache/lifecycle.rs`](../../crates/runner-lifecycle/src/home_image_cache/lifecycle.rs),
  [`handoff.rs`](../../crates/runner-lifecycle/src/home_image_cache/lifecycle/handoff.rs)):
  - Currently `promotion_target()` rejects any hit where `!consumed_cache_hit`,
    while `HomeImageLease::invalidate`, `HomeImagePromotionContext::abandon_unpublished`,
    and `invalidate_current` guard entry deletion with `consumed_cache_hit`.
  - When `source_format_version < CACHE_FORMAT_VERSION`, `home_drive_config()`
    marks handoff accepted (so `promotion_target()` allows terminal `vN+1`
    publication) without revoking `metadata.json` (`consumed_cache_hit = false`)
    while keeping `entry_lock` held. Because no `metadata.json` unlink fires
    inotify, handoff must still notify the watcher for `cache_key` (via
    `record_selection_release` or an equivalent dirty-key notification while
    `entry_lock` is held) so `revalidate_home_cache_keys` observes `TryLock::Busy`
    and withdraws the locked `vN` entry from `HomeCacheStateSnapshot` while the
    sandbox runs or sits parked in the Exact idle pool. This reuses the existing
    `HomeDriveSeedImage::Copy(source)` path in
    [`crates/sandbox-firecracker/src/home_drive_image.rs`](../../crates/sandbox-firecracker/src/home_drive_image.rs)
    (`cp --sparse=always` with `ensure_home_image_headroom`). Steady-state
    `vN+1` hits continue revoking `metadata.json` (`consumed_cache_hit = true`)
    and using zero-copy `HomeDriveSeedImage::Move(source)`.
  - Keeping `entry_lock.unused_selection = true` until `promote_locked` commits
    (and clearing it on commit) lets `record_selection_release`
    ([`crates/runner-lifecycle/src/home_image_cache/watcher.rs`](../../crates/runner-lifecycle/src/home_image_cache/watcher.rs))
    re-advertise `vN` immediately if an unpromoted lease drops on failure.
- While the sandbox runs (including if parked in the owning Runner's
  process-local Exact idle pool), `HomeImageLease` retains `entry_lock` so no
  concurrent checkout or GC modifies the untouched `vN` entry on disk.
- At terminal promotion, `promote_locked`
  ([`crates/runner-lifecycle/src/home_image_cache/lifecycle/publication.rs`](../../crates/runner-lifecycle/src/home_image_cache/lifecycle/publication.rs))
  must apply the `current.last_completed_at >= input.completed_at`
  `HomeImagePromotionOutcome::PreservedExisting` guard only when
  `current.format_version == CACHE_FORMAT_VERSION` (an unrevoked `vN` commit
  must be superseded even under backward wall-clock skew or equal timestamps).
  It then captures the unrevoked `vN` metadata in `progress.previous`, stages
  and syncs the upgraded `vN+1` generation image, atomically renames
  `metadata.json` with `formatVersion = N + 1`, and calls
  `retire_publication_sources` to delete the superseded `vN` generation image.
- If the sandbox or Runner crashes before durable publication commits, the
  original `vN` commit and generation image remain intact on disk.

### 3. Single Guest Chokepoint and Confinement

- Extend `HomeDriveOperation` in
  [`crates/guest-control-proto/src/payloads/home_drive_mount.rs`](../../crates/guest-control-proto/src/payloads/home_drive_mount.rs)
  (`MSG_HOME_DRIVE_MOUNT` / `MSG_HOME_DRIVE_MOUNT_RESULT`) with a typed adjacent
  upgrade operation (for example, `MountAndMigrate { from_version: u32 }`). Keep
  steady-state `Mount` and `Unmount` wire encodings unchanged.
- Forward the operation through
  [`crates/guest-control-server/src/home_drive_mount.rs`](../../crates/guest-control-server/src/home_drive_mount.rs)
  to the paired `/sbin/guest-home-mount` helper
  ([`crates/guest-home-mount/src/lib.rs`](../../crates/guest-home-mount/src/lib.rs),
  bundled with the Runner per
  [`crates/runner/guest-binaries.json`](../../crates/runner/guest-binaries.json)),
  preserving owned process-group timeouts and `HOME_DRIVE_MOUNT_OUTPUT_LIMIT_BYTES`
  capture bounds.
- Every cached Home startup path passes through this single chokepoint:
  1. **Fresh boot and snapshot restore:**
     [`crates/sandbox-firecracker/src/sandbox.rs`](../../crates/sandbox-firecracker/src/sandbox.rs)
     (`wait_for_guest_readiness`) ->
     [`crates/sandbox-firecracker/src/sandbox/guest_readiness.rs`](../../crates/sandbox-firecracker/src/sandbox/guest_readiness.rs)
     -> `validate_guest_home_drive`. Snapshot creation
     ([`crates/sandbox-firecracker/src/snapshot/runtime.rs`](../../crates/sandbox-firecracker/src/snapshot/runtime.rs))
     uses a pristine blank Home and detaches before snapshotting.
  2. **Blank VM rebind:**
     [`crates/sandbox-firecracker/src/sandbox/home_rebind.rs`](../../crates/sandbox-firecracker/src/sandbox/home_rebind.rs)
     (`replace_blank_home`) fences normal operations, stages the seed via
     `prepare_home_drive_image`, sends `HomeDriveOperation::Unmount`, swaps the
     Firecracker drive backend with `patch_drive_path`, and mounts with the
     upgrade operation when `migrate_from_version.is_some()`. Propagate
     `home_drive_pressure` from `FirecrackerFactory`
     ([`crates/sandbox-firecracker/src/factory/mod.rs`](../../crates/sandbox-firecracker/src/factory/mod.rs))
     into `FirecrackerSandbox` (`FirecrackerSandboxInit`) and pass it to
     `prepare_home_drive_image` in `replace_blank_home` (which currently passes
     `None`) so `vN` copy-on-upgrade staging triggers
     `HomeDrivePressurePolicy::reclaim` under disk pressure just like fresh and
     snapshot creation.
  3. **`Exact` idle reuse:** sandboxes in the Exact idle pool live strictly
     within their owning Runner process lifetime and already upgraded their Home
     during initial mount or blank rebind.
- **Guest confinement rules:**
  - Complete `/dev/vdb` block-device, `/proc/self/mountinfo`, and `statx`
    `MNT_ID` verification before touching `/home/user`.
  - Because `/sbin/guest-home-mount` starts as `root` to execute `mount(2)`, run
    the migration either after dropping privileges (`setgid`/`setuid` to the
    validated `user:user` account) or strictly through pinned directory file
    descriptors (`openat` with `O_NOFOLLOW | O_CLOEXEC`) rooted at the verified
    `/home/user` mount fd, checking `user:user` ownership and re-verifying
    `statx` `MNT_ID` afterward. Untrusted symlinks inside `/home/user` must
    never escape into Guest rootfs.
  - Keep migrations idempotent, bounded by `HOME_DRIVE_MOUNT_TIMEOUT_MS` and
    `HOME_DRIVE_MOUNT_REQUEST_DEADLINE`
    ([`crates/guest-contracts/src/home_mount.rs`](../../crates/guest-contracts/src/home_mount.rs)),
    and fail-closed on unexpected layout conflicts.

### 4. Failure Isolation, Retry Parity, and Storage Fingerprint Alignment

- **Preserve `vN` on upgrade failure:** when Guest migration fails (or
  copy-on-upgrade headroom preparation fails before VM boot), destroy the dirty
  VM and its copied active image and release `entry_lock` without deleting the
  untouched `vN` entry. Because `consumed_cache_hit` stays `false` for
  copy-on-upgrade leases, `HomeImageLease::invalidate` (invoked by
  `invalidate_home_cache_hit` in
  [`crates/runner-executor/src/executor/sandbox_run.rs`](../../crates/runner-executor/src/executor/sandbox_run.rs)),
  `abandon_unpublished`, and `invalidate_current` automatically leave the
  untouched `vN` entry intact on disk.
- **Fresh-Home fallback without clobbering `vN`:** retry the Run on a fresh
  pristine Home (`home_image = None`, so fallback completion holds no cache
  lease and does not overwrite the preserved `vN` entry). Emit structured
  failure telemetry so a systematic migrator bug surfaces immediately and
  operators can roll back cleanly with user `vN` Homes intact.
- **Blank VM rebind retry parity:** fresh and snapshot starts already fall back
  to a pristine Home via `SandboxPrepareRetry::WithoutHomeImage` in
  [`crates/runner-executor/src/executor/sandbox_run.rs`](../../crates/runner-executor/src/executor/sandbox_run.rs),
  whereas `ReboundHomeError::Replacement` in
  [`crates/runner-executor/src/executor/reused_sandbox.rs`](../../crates/runner-executor/src/executor/reused_sandbox.rs)
  currently returns `ExecuteOutcome::reused_sandbox_failure`. Release 1 must:
  - return `unregister_completed` from `retire_abandoned_reused_registration`
    on `ReboundHomeError::Replacement` (treating never-registered or failed
    proxy registration as already clean), cancel/drain `storage.delivery`, and
    destroy the dirty blank VM via `destroy_sandbox_panic_safe`;
  - clear stale `telemetry.set_home_startup_source(None)` (set earlier in
    [`crates/runner-executor/src/executor/mod.rs`](../../crates/runner-executor/src/executor/mod.rs)
    for `combined_home`), record `HomeObservationOutcome::Failed`, and call
    `invalidate_home_cache_hit` before dropping `run.home_image` (cleaning up
    revoked `vN+1` entries where `consumed_cache_hit == true` while preserving
    untouched `vN` where `consumed_cache_hit == false`);
  - if `!(unregister_completed && destroy_completed)`, notify
    `sandbox_recovery.uncertain` unconditionally (unlike
    `replace_unusable_blank`, which gates `uncertain` on
    `inputs.controls.disk_recovery`) and suppress retry by returning
    `ExecuteOutcome::preparation_failure`, and likewise suppress retry on
    cancellation;
  - otherwise call `sandbox_recovery.retired(context.run_id, run.sandbox_id)`
    so `StatusTracker` transitions the retired blank from `Running` back to
    `Preparing`, record `telemetry.set_home_non_reuse_reason` and
    `HomeObservationOutcome::Fallback`, and retry via
    `execute_new_sandbox_with_prepared_notifier` with
    `inputs.controls.with_guest_state_prepared(false)`,
    `sandbox_prepared: prepared_notifier.as_ref()`, and a dedicated
    `FreshPreparation` variant (rather than `WithoutCodexPrefetchReplacement`)
    that skips `prepare_home_image` (`home_image = None`,
    `previous_storage = None`) and sets `used_home_fallback = true` (reporting
    `HomeReuseResult::SandboxPrepareFallback` and `SandboxStartupPath::Cold`)
    so the fallback neither skips guest-state preparation on the new VM, nor
    re-selects the preserved `vN` entry, nor misclassifies the fallback as a
    plain cache miss.
- **Storage fingerprint alignment:** if the `N -> N + 1` layout migration moves
  or reshapes managed Storage or Artifact mount paths:
  - Clear affected mount keys (or reset `previous_storage` on upgraded `vN`
    leases to `Some(StorageFingerprints::default())`) so `build_storage_plan`
    cleans and re-syncs those mounts cleanly before the workload starts.
  - Remove or relocate obsolete managed paths directly inside the Guest migrator
    so stale files are not left behind when degraded `Some(empty)` fingerprints
    cannot supply removed paths to `record_removed_mounts`.

### 5. Per-Version Observability Prerequisites

- Extend `HomeImageCacheInspectionEntry` and `HomeImageCacheInspectionSummary`
  ([`crates/runner-lifecycle/src/home_image_cache/types.rs`](../../crates/runner-lifecycle/src/home_image_cache/types.rs),
  [`inspection.rs`](../../crates/runner-lifecycle/src/home_image_cache/inspection.rs))
  to expose each entry's `formatVersion` and per-version entry counts through
  `runner home-image-cache info --json` and `list --json`.
- Emit structured telemetry for on-demand upgrade attempts and outcomes
  (`from_version`, `to_version`, startup path, outcome/failure reason). Keep
  reuse keys, filesystem paths, hashes, and user file contents out of labels and
  logs.

## Two-Release Rollout and Retirement SOP

### Release 1: Expand and Enable On-Demand Upgrade

1. Ship a paired Runner + Guest release implementing:
   - `CACHE_FORMAT_VERSION = N + 1` and `MIN_MIGRATABLE_FORMAT_VERSION = N`,
   - `N..=N + 1` metadata validation and `metadata_is_publishable_held_home_state`
     heartbeat discovery parity,
   - copy-on-upgrade handoff (`HomeDriveSeedImage::Copy`) and `vN` source
     preservation on migration failure,
   - `HomeDriveOperation` adjacent upgrade support and confined Guest migration
     in `/sbin/guest-home-mount`,
   - blank-rebind fresh-Home fallback parity and storage fingerprint alignment,
   - per-version `home-image-cache` inspection counts and upgrade telemetry.
2. Declare all temporary compatibility paths in the PR summary `Fallbacks`
   section (file/symbol, protected interaction, surface/gate, removal condition,
   and linked Release 2 cleanup issue) per
   [Fallbacks to Avoid](../fallback.md#9-declare-new-fallbacks-in-the-pr-summary-and-the-review).

### Rollback Behavior (Release 1 -> Pre-Release-1)

- Untouched cold `vN` entries and entries that failed migration remain valid
  `vN` commits on disk and remain reusable immediately after rolling back to
  pre-Release-1 Runners.
- Hot entries that already completed and promoted as `vN+1` fail
  `validate_metadata_structure` on pre-Release-1 Runners, are purged as
  incompatible disposable entries rather than misinterpreted under the `vN`
  layout, and fall back to a fresh `vN` Home.

### Convergence and Gate Verification (Before Merging Release 2)

All three gates must pass before merging Release 2:

1. **Runner drain:** confirm every pre-Release-1 Runner process across all
   production hosts has finished claimed runs and bounded finalization and
   exited (see
   [Drain and Rollback Gates](../deployment-compatibility.md#drain-and-rollback-gates)).
2. **Rollback floor:** add a floor record under
   [`.github/rollback-floors/`](../../.github/rollback-floors) pinning
   production rollback to Release 1 or newer so pre-Release-1 Runners cannot be
   re-promoted.
3. **Version convergence:** confirm via `home-image-cache` inspection across
   production hosts and upgrade telemetry that `formatVersion == N` entries have
   converged to zero (through on-demand upgrades and routine/pressure LRU
   eviction) or reached an explicitly accepted cold-tail threshold documented in
   the Release 2 PR.

### Release 2: Contract and Remove Upgrade Scaffolding

1. Remove `MIN_MIGRATABLE_FORMAT_VERSION`, copy-on-upgrade special-casing in
   `handoff.rs`, the `HomeDriveOperation` migration variant, the Guest migration
   branch in `guest-home-mount`, and migration-specific fallback tests together.
2. Do not keep tombstone tests asserting that `vN` migration stays absent (see
   [Fallbacks to Avoid](../fallback.md#1-do-not-write-negative-tests-against-old-code));
   keep only fail-closed validation proving unsupported versions are rejected.
3. Include drain, rollback-floor, and convergence evidence in the Release 2 PR
   summary per
   [Evidence Required When Removing a Fallback](../fallback.md#10-evidence-required-when-removing-a-fallback).
   Any rare unmigrated cold straggler fails closed rather than being interpreted
   as `vN+1`.

## Verification Checklist

### Release 1

- **Metadata and cache lifecycle tests:**
  - `vN` metadata passes read validation and is included in `HeldHomeState`
    discovery, while `write_metadata_bytes_with_progress` rejects non-`vN+1`
    writes; `vN+1` hits use `Move`; `vN` hits accept handoff via `Copy` without
    revoking `metadata.json` (`consumed_cache_hit = false`) while still passing
    `promotion_target()`.
  - Transient non-`NotFound` `LifecycleError::Io` errors return a miss with
    `entry_lock` released and `promotion_target()` returning `None` (without
    deleting or later overwriting the entry directory); corrupt metadata and
    versions outside `N..=N+1` fail closed and purge the incompatible entry.
  - Successful promotion replaces `vN` `metadata.json` with `vN+1` (even when
    `vN.last_completed_at >= input.completed_at`, while still returning
    `PreservedExisting` for a newer `vN+1` commit), clears `unused_selection`,
    and retires the superseded `vN` generation image; while the upgraded
    sandbox runs or sits parked in the Exact idle pool, the locked `vN` entry
    is withdrawn from `HomeCacheStateSnapshot` / `held_home_states`; crashed,
    abandoned, invalidated, or failed runs before publication leave the
    unrevoked `vN` commit intact and re-advertise via
    `record_selection_release`.
  - `GcMetadata` and `home-image-cache` inspection handle mixed `vN`/`vN+1`
    caches and report per-version counts accurately.
- **Protocol and Guest helper tests:**
  - `HomeDriveOperation` encode/decode round-trips cover `Mount`, `Unmount`, and
    the adjacent upgrade variant, rejecting malformed or non-adjacent versions.
  - `guest-home-mount` migration tests verify idempotency, ownership
    preservation (`user:user`), symlink-escape rejection, mount-identity
    verification, and fail-closed behavior on layout conflicts.
- **Startup, retry, and storage alignment tests:**
  - Fresh boot, snapshot restore, and blank VM rebind all pass the upgrade
    operation on `vN` hits and standard `Mount` on `vN+1` hits, and blank VM
    copy-on-upgrade staging triggers `HomeDrivePressurePolicy::reclaim` under
    disk pressure.
  - Migration failure on fresh boot, snapshot restore, and blank VM rebind
    destroys the dirty VM (suppressing retry and calling
    `sandbox_recovery.uncertain` on uncertain proxy unregistration or destroy,
    and suppressing retry on cancellation), clears `home_startup_source`, runs
    `invalidate_home_cache_hit` (preserving untouched `vN` while cleaning up
    revoked `vN+1`), transitions blank replacement status via
    `sandbox_recovery.retired` + `sandbox_prepared` and resets
    `with_guest_state_prepared(false)`, records
    `HomeObservationOutcome::Fallback` / `SandboxPrepareFallback`, and retries
    cleanly on a fresh pristine Home (`home_image = None`,
    `used_home_fallback = true`, without re-selecting `vN` or overwriting it on
    completion).
  - Managed mount paths relocated by the migration reconcile cleanly through
    `build_storage_plan`.
- **Native and rollback verification:**
  - Exercise a real seeded `vN` ext4 image through Firecracker fresh/snapshot
    boot and blank VM rebind to `vN+1` publication, and verify rollback behavior
    against a pre-Release-1 reader.

### Release 2

- Verify strict `formatVersion == N + 1` validation rejects unsupported versions
  fail-closed.
- Confirm all temporary `vN` migration code, protocol variants, and fallback
  tests are removed together with no leftover compatibility branches.
