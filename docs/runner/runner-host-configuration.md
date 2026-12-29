# Runner Host Configuration

This guide owns shared host configuration and resource contracts. For local
configuration examples and startup-log checks, use the component's
[operating instructions](../../crates/runner/README.md).

## Diagnostic Host Attribution

`runner.yaml` may contain an optional `hostname` used to identify the physical
runner in execution inputs, sandbox telemetry, and Runner Axiom warning/error events.
Production automation writes the exact Ansible `inventory_hostname`; it does
not derive the value from DNS or the operating system at runtime.

The value must be non-empty and no longer than 255 JavaScript string units
(UTF-16 code units). `runner config --hostname <value>` validates and preserves
the raw value. Existing configuration files without `hostname` continue to
load and omit the canonical hostname fields.

Hostname does not select a Runner process, local service, directory, release,
or rollback target.

Systemd service suffixes are opaque local instance names. Production currently
passes its explicit `runner_release` value as the service name and Runner
directory name, but version logic uses `runner_release` directly and does not
interpret a runner name as a version. Live processes are selected by their
exact config path and process identity, and rolling log files use the release
compiled into the Runner binary. Current Runner binaries send optional
canonical `runnerHostname` from configuration and canonical `runnerVersion`
compiled into the binary. They no longer send legacy `runnerName` in
heartbeats or sandbox telemetry. Current API revisions no longer declare,
persist, or map that field. During deployment overlap, an extra `runnerName`
from an older Runner payload is tolerated but discarded before request
handling.

Current `runner.yaml` has no legacy `name` field. Repository automation writes
`hostname` through `runner config`, while `--runner-dirname` and systemd service
`--name` remain opaque local lifecycle inputs. Live-runner records contain exact
config/process metadata and no legacy runner name. Readiness and doctor select
live processes by the unit's exact config path.

Operational queries and alerts should use `runner_hostname` and
`runner_version`. A bounded historical fallback may use `runner_name` only for
records that lack the canonical dimensions from before the cutover. Never
interpret `runner_name` as a hostname.

Runner Axiom warning/error events similarly include optional
`runner_hostname` and required `runner_version`. Changes to attribution follow
[deployment compatibility](../deployment-compatibility.md): deploy compatible
readers before writer changes, keep outgoing SQL legal, and remove retired
columns only after incompatible serving readers have drained and incompatible
rollback targets have been retired.
Verify execution inputs, telemetry/Axiom dimensions, and distinct hostnames on
hosts running the same version. Remove a historical query fallback only after
its bounded observation window expires.

## Direct telemetry delivery

A non-local Runner with `AXIOM_TOKEN_TELEMETRY` and `AXIOM_DATASET_SUFFIX`
(`prod` or `dev`) shares one set of ingest clients across
[Guest RPC](runner-rpc-transport.md#receipt-confirmed-guest-telemetry) and
host telemetry. Only the host holds the credential. Run-scoped uploads use
the user and framework published with the assignment. Host operations without
a current Run retain the official Runner attribution.

Only a Debug Run records network details. The API captures the Debug Run
window at launch. The Runner uses that decision throughout the assignment,
including retries and deferred upload. No additional membership check applies.
For ordinary Runs it skips file delivery even if an older file exists at the
same path. For Debug Runs the file, batch and time limits apply after completion.
The field allowlist excludes HTTP headers and bodies. After Axiom confirms a
raw batch, the Runner emits the corresponding `model_provider_request`
operations on a best-effort basis. These rows represent the opted-in sample.

Sandbox IPs can be reused while DNS replies and kernel messages are in flight.
Each Debug Run source registration keeps the last 256 dnsmasq query serials
in memory. Only replies matching those serials can enter its file, including
multiple answers to one query. Late answers outside that window are omitted.
If a registration ends without a confirmed DNS drain, even a queued query
can belong to the previous Run. DNS detail capture on that IP resumes with
the first registration after a successful drain. DNS forwarding and readiness
observations continue throughout.
Before counting or logging a non-TCP packet, the Runner checks that the raw
kernel timestamp is present and no earlier than the current IP registration.

At final job flush the Runner emits at most one `sandbox_network_summary`
for a Run with observed traffic, independently of the network file, batch
boundaries and receipts. The [private addon snapshot](mitm-addon-contracts.md#per-run-network-observations)
supplies request and response bytes for finished HTTP requests and TCP flows,
including interruptions. Each contributes one to `conn_count`. Both
`duration_ms` and `max_conn_duration_ms` report the longest observation.
Rate-limited outbound non-TCP packets from the kernel add only to
`net_tx_bytes`. DNS log rows contribute nothing. Sampling and proxy-level
accounting limit coverage of bytes on the wire. The host firewall's rate-limited
LOG target feeds the kernel log before Runner attribution. The Debug Run
decision controls the Runner's copy. Check kernel journal retention and
forwarding separately on each host.

If the addon snapshot is unavailable or the kernel reader fails to acknowledge
the drain, the Runner marks surviving observations with `success=false` and
`outcome=partial`. It emits no summary without evidence. Delivery is best
effort. While older Runners still emit per-batch summaries, group by Run,
sum `net_tx_bytes`, `net_rx_bytes` and `conn_count`, and take the maximum
of `max_conn_duration_ms`. Counting summary rows does not count Runs.

Missing or invalid Axiom configuration disables remote delivery. Missing
assignment identity disables run-scoped delivery. Neither condition nor an
ingest failure sends data through the API. Local OOM evidence remains
available. Check for disabled delivery and ingest warnings, then compare
Run IDs across all four datasets.

## Active and Parked Sandbox Memory

Active Guests keep a traditional balloon target of zero. Stable free-page
reporting returns pages the Guest has already freed; it does not evict live
file cache. OOM deflation remains enabled. There is no periodic active
inflation policy or available-memory threshold that a workload must cross
before regaining its configured capacity.

This can increase active Firecracker RSS, particularly for file-cache-heavy
workloads. Run admission accounts for profile memory and applies
`concurrency_factor`; it does not measure RSS or reserve host memory overhead.
Overcommit therefore has no worst-case resident-memory safety guarantee.
Size concurrency against the full active profile working set plus host/Runner
overhead, and measure host headroom and parked residency as well as latency.
Free-page reporting and parked reclamation are not substitutes for that budget.

Tenant-free sandboxes prepared for the blank pool retain their full profile
resource budget. Firecracker pauses vCPUs without requesting aggressive idle
balloon inflation. Guest quiesce and operation fencing still complete before pause. This avoids a
large idle-only inflate/deflate cycle when a prepared sandbox is activated.

Reusable exact/session park inflates the balloon under the existing bounded
reclamation policy, then requests target zero and completes deflation before
pausing vCPUs. Inflation first settles for five seconds. A severe residual can
receive fixed five-second extensions, up to a 30-second absolute settle limit,
only while Firecracker reports the current target and progress between the two
latest samples. Cached `MemFree` and `MemAvailable` can authorize an extension
when they cover the residual and the additional 192 MiB reserve. When only
cached `MemFree` is insufficient, every extension boundary instead requires a
new quiesced Guest `/proc/meminfo` snapshot whose `MemAvailable` covers the same
residual and reserve. A missing, failed, timed-out, or insufficient snapshot
does not grant grace. Snapshot latency consumes the fixed schedule and absolute
limit, and an exact-successor handoff can interrupt the request.

Deflation returns capacity to the Guest allocator without eagerly repopulating
backing discarded by Firecracker; subsequent Guest accesses can fault that
backing in again. Reclamation diagnostics and severe-retention rejection are
decided against the original positive target before deflation. Background park
allows up to 30 seconds for deflation convergence, including in-flight
statistics requests, to tolerate slow deflation without discarding a reusable
sandbox at the foreground deadline. This wait remains interruptible by an
exact-successor handoff. The deadline starts after the target-zero PATCH
completes; it does not bound the whole park operation. A stalled sandbox retains
its full resource budget until recovery destroys it. A longer park can delay
hard-cancellation cleanup and local-provider completion, which wait for
finalization.

Unpark of a completed reusable park resumes vCPUs and Guest operations without
another balloon request or statistics query. Park already completed deflation,
and no other owner changes the target while idle; blank preparation never
inflated. Running handoffs and non-reusable cleanup still request target zero
and wait for exact target/actual page counts to reach zero before reopening Guest
operations. Their convergence wait, including in-flight statistics requests, is
bounded at five seconds; failures keep operations fenced and use the existing
destroy/fresh-create recovery. An accepted handoff starts this foreground wait
instead of inheriting the remaining background deadline. No background balloon
controller or Agent-readiness reclamation gate remains. The full profile budget stays reserved
throughout. Minimum profiles never inflate and skip this balloon recovery.

Zero page counts describe the currently reported state, not a target-generation
acknowledgement: an interrupted Guest inflation batch may update its actual count
after an earlier zero sample. Reporting itself also temporarily isolates free
pages. This policy prevents sustained active inflation; it does not promise
literally invariant `MemFree`/`MemAvailable` at every instant.

An exact successor can take over the still-running sandbox before inflation,
during reclamation or deflation, or before pause commits. The park owner reverses
the target to zero, retires the predecessor assignment and transfers the fenced
resource without pausing it. The successor completes deflation and Guest lifecycle
resume before opening operations; it does not issue a vCPU resume for this running
handoff. A request after pause has started receives the completed parked resource.
Running handoffs remain bound to the exact successor and cannot enter ordinary
idle inventory. Cancelled or rejected transfers retain their full resource lease
through destruction. This policy also applies after an activated blank completes its
first run; the initial tenant-free blank preparation still skips reclamation.

The API carries the known terminal Run ID in `completedPredecessorRunId` or in
`preferredHomeCheckout.predecessorRunId` for a timed disk checkout. A direct
successor waits up to 3 seconds for host finalization to start if that ID
matches its local predecessor, or 600 ms if the ID is missing or mismatched.
Both waits end earlier on cancellation or at the original dispatch deadline.
The ID alone grants no Home or sandbox access.

A replacement process on the same host can receive `preferredHomeCheckout`
when the old process is draining or has just rejected the dispatch. The API
bounds `waitUntil` by the original one-second Home window and the remaining
delivery budget. After acceptance the Runner tries the entry lock immediately.
Only contention can spend the remaining window. Disk checkout and eligible
Session restore still require the expected source after the window expires.

The handoff acceptance grace remains 1.5 seconds, starting from the later of
predecessor finalization and successor wait initiation so late demand gets an
acceptance window. An already accepted handoff does not expire at that boundary.

Pool sizing, full-profile admission, exact-first reuse and blank-first pressure
eviction are unchanged. Preserving blank memory can increase physical idle
memory usage; the profile budget is not a measurement of resident memory.

## Home layout, identity and retention

The paired Guest/Runner layout mounts writable `/dev/vdb` at fixed `/home/user`;
rootfs remains `/dev/vda`. Profiles use `home_disk_mb: 24576` (24 GiB) and
`rootfs_disk_mb: 12288` (12 GiB). Execution cwd remains
`/home/user/workspace`. Home initialization creates only the bounded intended
non-private skeleton where missing/pristine, without copying a previously used
rootfs home over hit-owned files. Fresh, snapshot, blank, exact-reuse and handoff
paths retain mount/device/no-symlink and user UID/GID validation.

`HomeImageCache` uses `home-image-cache`, `home-drive-v1` and canonical metadata.
Eligibility binds the group, profile, reuse key, layout and exact home image
bytes. Changing rootfs does not invalidate a compatible Home by itself; cache
metadata does not record rootfs identity. The fixed home scope is independent
of cwd.
New build/snapshot identities require a supported Guest/Runner pair.
For metadata schema evolution and incompatible Home ext4 layout upgrades
(`formatVersion`), follow the
[Home cache format version upgrade SOP](home-cache-format-version-upgrade.md).

Exact VM reuse remains preferred. An available compatible blank can also host a
selected cached Home: the cache lease revokes discovery before handing over the
image, and the provider fences normal operations through normal unmount, backend
replacement and validated remount. An incomplete transition makes the VM unusable
for execution or pooling. The active image keeps its canonical workspace path,
with the selected Home's storage fingerprints. Startup path
`home` covers both fresh allocation and this combination;
`runner_blank_home_rebind` measures the latter's cache handoff and replacement.

Home captures ordinary tools/framework files, `/home/user/.npm` and user files
outside cwd. Current captured instructions, skills, memory, storage, account,
model, auth, permissions and proxy state remain authoritative over stale managed
state. Canonical known/tainted fingerprints retain unknown versus known-empty
and the union of current/previous taint; storage and artifact ownership remain
separate. Home persistence does not widen user artifact export: collection stays
within the declared/cwd artifact boundary, not a full-home export. Explicit npm
cache settings remain honored, without an out-of-home persistence promise.

Code-defined retention uses the receiving filesystem's actual free-space
watermarks and an independent entry-count limit. `home-image-cache info` reports
the reserve, low/high watermarks and feasibility for the current host. Background
reclamation starts below the low watermark and aims for the high watermark;
foreground growth checks the reserve plus its additional peak. There are no
host-budget YAML, environment or CLI overrides; inode observations do not change
this byte-based GC policy.
Individual eligibility uses the exact configured profile shape, not an unrelated
percentage-of-host single-image cap. Fresh accounting includes image generations,
metadata, candidate/orphan staging and cross-device sparse-copy peak headroom.
Locked or unavailable observations are not zero. Entry/reference/age
locks and routine single-flight GC remain authoritative. Unlink in the Guest is
not proof that host allocation was reclaimed. Retention controls must not resize
configured disks or widen thread isolation. These defaults are safety policy,
not measured fleet sizing.

### Filesystem observation and operator monitoring

Guest periodic telemetry reports independent optional `rootfs` and `home`
objects with used/total/available bytes and inodes. Missing, unsafe or unmounted
home is omitted, not substituted with rootfs or a zero measurement. The API
discards malformed optional observations without dropping the otherwise valid
batch. Flat telemetry dimensions use `rootfs_*` and `home_*`.

Failure diagnostics probe `/` and `/home/user` separately. Byte exhaustion or
zero available inodes on home yields `guest_home_filesystem_full`; rootfs uses
`guest_root_filesystem_full`, with rootfs precedence when both are full. Missing
evidence cannot establish either classification. The rootfs usage sampler
excludes the entire home mount even when it appears on the same device.

`runner home-image-cache info --json` and `list --limit 1024 --json` expose
canonical `fsStats`, fixed `budget`, and `measurementsComplete` alongside the
existing summary. `list` also exposes `entriesComplete`: a display limit does
not truncate summary totals. Locked entry placeholders are unavailable;
aggregate size/status totals then remain lower bounds, including when the
locked entry falls outside the displayed list. This non-blocking snapshot is
best-effort, not an atomic whole-host capacity reservation. Retained/staging
allocation excludes active/idle home, rootfs COW, shared images/snapshots,
archives, logs and other consumers; filesystem availability includes their use.

The independent Ansible collector scans the home cache directory directly;
it does not depend on a Runner executable or release. Provisioning retains its
Ansible-content hash. The read-only scan counts allocated blocks across each
cache entry, including retained generations, staging files, metadata and
directories, without following symlinks or counting hard-linked inodes twice.
It does not interpret cache metadata, classify reuse eligibility or enforce the
cache budget. Use the CLI for those details.

The collector atomically replaces `home-image-cache.prom` with fixed-label
`vm0_home_image_cache_*` metrics. Check `snapshot_available`,
`measurements_complete`, `entries_complete`, `bucket_measurements_complete` and
`allocation_lower_bound` before using allocation totals or size buckets.
The non-atomic scan is bounded to 1,024 entries, 32,768 paths, depth 32 and
15 seconds; partial totals are lower bounds and buckets include only fully
measured entries. An absent or unreadable cache
replaces stale success with availability/completeness signals only, not zero
allocation. Require a recent `collection_timestamp_seconds` (or exporter
textfile mtime) and a healthy collector unit: filesystem/publishing failures can
prevent replacement, and the last textfile must not then imply fresh success.
No key, profile, project path,
environment value or file content is published. Current provisioning does not
remove retired workspace collector units, installed scripts, or textfiles. Their
one-time cleanup follows
[deployment compatibility](../deployment-compatibility.md#runner-guest-and-cli-artifacts)
and never deletes cache entries. Update external dashboards/alerts to this
namespace and treat absent gauges as
unavailable; rolling the collector back does not make old-layout metrics valid
for home generations. No historical query translation is performed.

## Idle Home Reclamation Concurrency

### One-shot CI idle reclamation

`runner service prune-idle --name <service-suffix> --expected-runner-id <uuid>
--expected-heartbeat-generation <generation> --timeout-secs 120` reclaims only
the exact idle inventory owned by that Runner when the request is accepted.
Blank sandboxes, active/reserved sandboxes, admission and later parking remain
unchanged. This is not service drain, a no-idle mode, or host-wide GC.

CI captures the Runner UUID and heartbeat generation at deployment readiness.
`cli-e2e-03-runner-cleanup` waits for BATS and shared Playwright consumers, then
uses that receipt even when failed-test accounts are retained. The command
resolves the service's exact config/live process and uses a private,
generation-scoped local socket. Missing services, old binaries without the
command, generation changes and control failures fail visibly without signals
or a fallback to another process.

Selected/completed/uncertain counts are returned only after selected reclamation
attempts finish; uncertain destruction fails the command. A client disconnect
or timeout does not cancel admitted destruction. Normal shutdown joins these
tasks. Home promotion and ordinary history/download/storage caches are preserved,
subject to the pressure-only Guest package-cache reclamation described below.
Later Runs can lose hot VM reuse but retain blank/home-cache paths. Released
profile budget is not an RSS savings measurement.

### Reclamation admission and publication

Home reclamation uses one runner-process-local admission gate sized as
`(host_cpus / 2).clamp(1, 4)`, shared by cache clones. Acquire it **before unpark**
and retain it through terminal unpark, namespace/auth
cleanup, home freeze and immediate termination. Waiting jobs remain parked.
Terminal unpark keeps the normal physical-deflation readiness boundary. Direct
and parked terminal callers use the same cleanup/promotion helper after required
artifact and log readers finish. Idle and direct handoff preparation preserve
the runtime directories needed by current and retained readers.

The fixed `guest-agent prepare-for-cache` receives typed current/retained runtime
anchors. It validates containment and canonical
`/home/user/.vm0/guest-agent/runs` ownership using no-follow, mount and file-identity
checks. It removes completed managed
runtime children and the managed Codex and Antigravity login files, then inspects
home capacity. A home below the byte or inode reserve gets one reclamation attempt
using the same fixed npm/pip cache allowlist as bootstrap disk recovery. Healthy homes retain
package caches. Reclamation leaves ordinary user files, histories, catalogs and
installed environments intact. If either reserve still fails, only the current
Session can carry over through [terminal Home replacement](home-history-restore-telemetry.md#terminal-publication).
Idle preparation shares this pressure-only reclamation
within its fenced final exec while retaining its current/retained runtime readers.
It does not widen deletion to a custom runtime parent or invoke an internal Codex
auth RPC. Cleanup establishes namespace absence, not forensic block erasure.

A missing helper, unsafe anchor, remaining writer, failed cleanup, malformed or
truncated report, uncertain freeze or unsuccessful stop rejects optional
publication without failing an already completed Run. A prepared/frozen sandbox
must never be thawed or returned to idle/handoff. After successful termination,
publication and factory destruction release idle admission; a stop failure or
panic abandons publication and retains admission through destruction.

Publication stages an immutable generation-owned stopped image. Synchronize the
image, metadata staging and affected directories before the one atomic metadata
commit exposes its image/fingerprint/taint tuple. The cache retains entry ownership through bounded local IO admission. Failed/uncertain
commits can leave owned orphan allocation, not authority for mixed-generation
bytes. Normal startup/reuse and active completion do not take idle reclamation
admission. This bounds concurrent resumed guests, not team Run concurrency;
capacity-pressure reclamation can therefore take longer. Four is an initial
policy, not a measured optimum or a latency promise.

### Temporary files in Guest shared memory

Workload files in `/dev/shm` are temporary for one Run. Use Home for files
needed by a later Run. After verifying workload containment and completing
required cleanup, `guest-agent prepare-for-reuse` sweeps the Guest tmpfs before
parking or direct handoff. Terminal `prepare-for-cache` skips the sweep.
The sweep reserves three names at the mount root. `.okou-current-session` remains
available for [Session recovery](session-archive-format.md#7-pressure-eviction).
The existing [completion flow](home-history-restore-telemetry.md#terminal-publication)
removes the consumed `.okou-home-completion` and `.okou-run-failure` records
fail-closed during both `prepare-for-reuse` and `prepare-for-cache`. `.okou-run-failure`
carries the bounded, run-ID-bound JSON failure handoff (`GuestFailureReport`) off
both `/` and `/home/user` so exhausted disks do not drop structured failure
diagnostics or error text; executor diagnostics finish reading it before finalization.

The sweep unlinks symlinks without following them and stops at nested mounts
or errors. It checks a 50 ms budget between filesystem operations. Removing
one large file can exceed that budget and leave no time for a final scan.
Partial cleanup does not change admission. The preparation event records
`shm_removed_entries` for direct children, `shm_cleanup_complete`, and, when
measurable, `shm_before_used_bytes` and `shm_after_used_bytes`. These bytes cover
the mount. Open unlinked files can still occupy pages, and Linux `Shmem` also
includes memory outside that mount.

### Managed terminal private-state inventory

These paths are relative to `/home/user/.vm0/guest-agent/runs/<run-id>` except
the framework login files. The inventory covers first-party
managed state. The Guest derives these paths from the [runtime paths](../../crates/guest-contracts/src/runtime_paths.rs),
[private-input contracts](../../crates/guest-contracts/src/env.rs) and
[Guest paths](../../crates/guest-agent/src/paths.rs).

| Managed state / destination                                     | Writer and required reader lifetime                                                                                                           |
| --------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| `user-env/env.json`                                             | Runner current captured values; Guest configuration consumes/removes at startup; terminal cleanup removes any remainder after the workload    |
| `run-payload/payload.json`                                      | Runner typed payload, including mask inputs; Guest config and CLI/finalization readers finish before cleanup                                  |
| `connector-account-context/context.json`                        | Runner account projection; CLI readers finish before deletion                                                                                 |
| `claude-append-system-prompt`, `pi-launch-payload/payload.json` | Guest CLI launch; CLI and Pi finalization finish before cleanup                                                                               |
| `logs/`, `telemetry/`                                           | Guest producers/final uploader, executor stdout drain and post-job copying finish before cleanup; host logs have independent lifetimes        |
| `/home/user/.codex/auth.json`                                   | Current Guest auth reconciliation and CLI readers; terminal cleanup scrubs after containment excludes other workloads                         |
| `/home/user/.gemini/antigravity-cli/antigravity-oauth-token`    | Guest writes the firewall placeholder for the native CLI. Idle and terminal preparation remove it after containment excludes other workloads. |

Direct [supervisor finalization](../../crates/runner-supervisor/src/sandbox_finalization.rs)
and parked [idle destruction](../../crates/runner-lifecycle/src/idle_pool/entry.rs)
share the terminal helper. They do not return a terminally prepared sandbox to
idle or handoff. A missing or unsafe current/retained anchor rejects publication;
it does not broaden deletion authority to a captured custom runtime parent.
See [Home reuse and native session continuity](home-history-restore-telemetry.md)
for selection, cache misses and rolling upgrades.

## Host-Local Overrides

The runner reads host-local overrides from `/etc/vm0-runner/host.env` once
during startup. A missing file is equivalent to an empty file: the runner uses
`runner.yaml` for its concurrency factor and leaves I/O limiters disabled.
A running process does not reload this file.

## File Format

`host.env` is a runner-specific `KEY=VALUE` file. It is not sourced by a shell.
Blank lines and full-line comments are allowed, and whitespace around keys and
values is ignored.

Do not use `export`, shell interpolation, quoted numeric values, or inline
comments. The parser accepts only the keys listed below. An unreadable file, a
line without `=`, an unsupported key, or a duplicate key is a configuration
error that prevents the runner from starting.

## Canonical Host-Tuning Contract

The runner accepts only these five host-tuning keys:

| Key                                      | Unit                   | Valid values                               | Behavior                                                                                             |
| ---------------------------------------- | ---------------------- | ------------------------------------------ | ---------------------------------------------------------------------------------------------------- |
| `OKOU_RUNNER_CONCURRENCY_FACTOR`         | Dimensionless multiple | Positive finite number                     | Optional; overrides `sandbox.concurrency_factor` from `runner.yaml`. An invalid value fails startup. |
| `OKOU_RUNNER_DISK_BANDWIDTH_MIB_PER_SEC` | MiB/s                  | Positive finite decimal in the `u64` range | Required with the other three I/O keys.                                                              |
| `OKOU_RUNNER_DISK_IOPS`                  | Operations/s           | Integer in `1..=u64::MAX`                  | Required with the other three I/O keys.                                                              |
| `OKOU_RUNNER_NET_RX_MIB_PER_SEC`         | MiB/s                  | Positive finite decimal in the `u64` range | Required with the other three I/O keys.                                                              |
| `OKOU_RUNNER_NET_TX_MIB_PER_SEC`         | MiB/s                  | Positive finite decimal in the `u64` range | Required with the other three I/O keys.                                                              |

Each key may appear at most once. Retired host-tuning names and every other
unlisted key are unsupported and cannot select or override a value. The four
I/O keys form one all-or-none group.

I/O values describe sustainable total host capacity, not desired per-sandbox
rates and not short benchmark peaks. Every valid capacity is reduced by the
host reserve and divided among the maximum number of sandboxes the runner can
admit. Supplying per-sandbox targets here would reduce them again and could
throttle every sandbox below the intended rate.

A complete valid I/O configuration applies to every job on the runner. There
is no per-job feature switch.

Bandwidth values may be fractional. After conversion from MiB/s, the byte/s
value must be at least `1`, must fit in a `u64`, and is rounded down to an
integer. Disk IOPS must parse directly as a nonzero `u64`.

The concurrency override is independent of the I/O group, but it changes the
resource budget used to calculate the I/O limits.

## Rollback Floor and Promotion

Runner `0.178.4` is the rollback floor for hosts using this contract. Do not add an
earlier rollback target unless its compatibility with the canonical host file
has been established separately.

Normal Runner promotion does not mutate `host.env`. It installs, starts, and
health-checks the target before draining old services. If target installation,
readiness, or health fails, promotion stops the failed target and leaves the
already-running old services available.

## Configure Host I/O Capacity

Configuration examples and application instructions live with
[Runner operations](../../crates/runner/README.md#configure-host-io-capacity).

## How The Runner Derives Limits

At startup, the runner:

1. Subtracts the host CPU reservation `R(P)` from the logical CPU capacity `P`
   visible to Runner, then applies the resolved concurrency factor `F`. The
   fractional CPU admission limit is `(P - R(P)) * F`; the I/O denominator uses
   its floored value, `floor((P - R(P)) * F)`. The reservation curve is defined in
   [ResourceBudget](../../crates/runner-lifecycle/src/resource_budget.rs).
   Memory separately uses `floor(host_memory_mb * F)`, with no host-memory
   reservation.
2. Finds the maximum sandbox count that budget can admit across any mixture of
   configured profile CPU and memory shapes. A nonzero `max_concurrent` is an
   additional cap; `0` means there is no explicit job-count cap.
3. Uses that count as the denominator. For an unusually large calculation, it
   may use a conservative safe upper bound instead. The denominator is always
   at least one.
4. Reserves 20% of each configured host I/O capacity, then divides the remaining
   80% by the denominator using integer division.

The CPU host reservation in step 1 is separate from the 20% I/O reserve in step 4.

For each capacity:

```text
usable host capacity = floor(host capacity * 80 / 100)
sandbox limit = floor(usable host capacity / denominator)
```

Bandwidth values are converted from MiB/s to bytes/s before this calculation.
The disk result is an aggregate sandbox-level block budget. Firecracker uses
per-drive limiters, so it divides that block budget evenly across the writable
drives attached to the sandbox. Network receive and transmit limits apply to
the sandbox network interface without another drive split.

If the calculated block budget cannot provide at least one byte/s and one
operation/s to each of two writable drives, or either network direction cannot
provide at least one byte/s, the entire I/O configuration is insufficient and
all I/O limiters are disabled.

### Worked Example

Consider a host with 8 visible logical CPUs, 16,384 MiB memory, concurrency
factor `1.0`, `max_concurrent = 4`, and a single configured profile requiring
2 vCPUs and 4,096 MiB:

- The CPU reservation is `R(8) = 0.09`, so fractional CPU admission capacity is
  `(8 - 0.09) * 1.0 = 7.91`. The I/O calculation uses `floor(7.91) = 7` vCPUs.
- Effective memory is `floor(16384 * 1.0) = 16384` MiB.
- CPU fits `floor(7 / 2) = 3` sandboxes; memory fits `floor(16384 / 4096) = 4`.
  With the count cap of 4, the denominator is `min(3, 4, 4) = 3`.

After the separate 20% I/O reserve and integer division by `3`, the host inputs
below produce these sandbox-level limits:

| Capacity       | Host input     | Sandbox limit after reserve and division | Structured log field           |
| -------------- | -------------- | ---------------------------------------- | ------------------------------ |
| Disk bandwidth | `2000 MiB/s`   | `559240533 bytes/s`                      | `disk_bandwidth_bytes_per_sec` |
| Disk IOPS      | `200000 ops/s` | `53333 ops/s`                            | `disk_ops_per_sec`             |
| Network RX     | `1250 MiB/s`   | `349525333 bytes/s`                      | `net_rx_bytes_per_sec`         |
| Network TX     | `1000 MiB/s`   | `279620266 bytes/s`                      | `net_tx_bytes_per_sec`         |

If a sandbox has two writable drives, Firecracker further splits the logged
disk budget using integer division into `279620266 bytes/s` and `26666 ops/s`
for each drive.

## Failure Behavior

Host-file parsing and I/O resolution have different failure boundaries:

| Configuration state                                                       | Runner behavior                                                                                                                                  |
| ------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------ |
| File missing, or none of the four I/O keys present                        | Starts with I/O limiters disabled and logs `I/O limiters disabled`.                                                                              |
| All four I/O fields present and usable                                    | Starts with all jobs limited and logs `I/O limiter capacity configured; applying limiters to all jobs`.                                          |
| I/O fields partial, numerically invalid, or insufficient after division   | Starts, logs `I/O limiter host env config invalid; disabling I/O limiter capacity` with a `reason`, and disables every disk and network limiter. |
| File unreadable, line malformed, key unsupported, or exact key duplicated | Fails startup with a runner configuration error.                                                                                                 |
| `OKOU_RUNNER_CONCURRENCY_FACTOR` present but invalid                      | Fails startup with a runner configuration error naming the key and `host.env`.                                                                   |

The non-fatal I/O warning is all-or-nothing. A valid disk pair does not stay
enabled when the network pair is missing or invalid, and vice versa.

## Verify The Effective Configuration

Use the component's
[startup-log checks](../../crates/runner/README.md#verify-the-effective-configuration)
to inspect the effective resource budget and I/O limiter state.

## Implementation Sources

- [`crates/runner-host/src/host_env.rs`](../../crates/runner-host/src/host_env.rs) defines
  the file path, allowed keys, and file parser.
- [`crates/runner/src/runtime_overrides.rs`](../../crates/runner/src/runtime_overrides.rs)
  resolves the concurrency-factor override.
- [`crates/runner-lifecycle/src/resource_budget.rs`](../../crates/runner-lifecycle/src/resource_budget.rs)
  defines the effective CPU and memory budget.
- [`crates/runner/src/io_limits.rs`](../../crates/runner/src/io_limits.rs) validates
  host capacity and derives sandbox-level limits.
- [`crates/runner/src/cmd/start/mod.rs`](../../crates/runner/src/cmd/start/mod.rs)
  emits the startup state and effective-limit logs.
- [`crates/sandbox-firecracker/src/config.rs`](../../crates/sandbox-firecracker/src/config.rs) splits
  the sandbox block budget across Firecracker drives.
