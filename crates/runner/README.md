# Runner operations

Use this guide for host-local configuration and effective-value checks. The
[host configuration guide](../../docs/runner/runner-host-configuration.md) owns
the shared parsing, resource-budget, failure and rollback contracts. Read it
before changing host tuning or promotion behavior.

For control-plane URL and authentication options, use `runner config --help`
and `runner start --help`.

## Execution transports

Official remote Runners receive complete execution publications through direct
HTTP dispatch. The API sends cancellation, active input, Browser invalidation
and connector sync requests to the assigned process over HTTP, including while
it drains. Session output and client realtime subscriptions use Ably.

Remote execution requires an official Runner configuration. Independent
`runner start --local` submissions use the local filesystem queue, acceptance
and executor.

The `sessionRestore` feature switch controls [Session backup downloads](../../docs/runner/session-archive-format.md#6-cold-start-restore)
on official Runners. It defaults to on for staff workspaces and off elsewhere.
Lab overrides apply to newly admitted Runs without a Runner restart. With the
switch on, a continuation can request a backup only after both local reuse
paths miss.

Deploy the Runner with its paired Guest image. Older Runners, Runs from
older APIs and local queues skip reads. If the backup is missing or the
Guest cannot confirm the restore, startup continues on the same Sandbox
and Home without another download.

### Session backup operations

Every official Runner automatically backs up eligible Sessions during
[pressure eviction](../../docs/runner/session-archive-format.md#7-pressure-eviction),
even when `sessionRestore` is off. Home image publication records the native
Session identity from the existing Guest cache preparation report. Parking
or handing off a Sandbox needs no extra RPC. Local queues have no upload
authority. GC can delete the Home once the selected Session has been staged
and the deletion checks pass. Validation, compression and upload follow in
the background. An immediate continuation may miss a pending upload. A
rejected copy, delivery failure or host loss can lose the latest Session.

Before deployment, verify that compatible readers are available and the
user-storage bucket is private. Confirm its 90-day expiry rule for
`session-backups/`.
On a test Thread, verify a signed create, conditional replacement, stale
condition rejection and pinned GET against real R2. Verify cross-Runner
continuation for Claude Code, Codex, Pi and Antigravity. Verify that a
superseded Run or a deleted Thread cannot authorize a readable backup,
including after a late PUT. Keep URLs and native identifiers out of logs.

During a pressure burst, track `staged_bytes`, `occupied_slots`, `archive_bytes`,
`grant_requests`, `put_requests`, `elapsed_ms` and the outcome on
`home cache session backup completed`. Compare these with process CPU,
peak RSS, peak allocation under the cache's `.session-backup` directory,
actual free space, and time to recover headroom. Track staging skips separately
from transfer failures. Alert on `evicted home session backup was not confirmed`
and `home cache pressure eviction without a confirmed session backup`.

For `home cache session staging skipped`, group failures by the hashed
`cache_key`, `framework`, extraction `step` and `error_kind`. For
`step=open_session`, inspect `file_role` (`main` or `wal`) and `open_reason`.
`Missing` and `Empty` apply only to the required file. These and `NotRegular`
suppress retries for the same producer, image identity and Session source
while the failure remains in the collector's 128-entry in-memory history.
Other failures use a 60-second producer backoff. Ordinary GC keeps the
Home available for checkout. A busy scratch lock, occupied snapshot slots
and concurrent checkout do not emit this warning.

Count only `result=Committed` as a confirmed backup. `Obsolete` means the
API confirmed that the Thread disappeared or the producer changed. It ends
publication without an alert. Investigate `PackFailed`, `GrantFailed`,
`OpenFailed`, `PutFailed` and `Expired` separately. Grant and PUT failures
include a bounded cause or HTTP status. A generic grant 404 and a conditional
PUT 412 still alert. Keep response bodies, signed URLs and Session paths out
of diagnostics.

To stop uploads, drain the Runners and roll back to a version without the
writer. Drain stops new work. The API can still issue grants while the
Runner is `draining`. Once it observes `stopping`, it rejects new grants.
Teardown waits for pending jobs to finish and records any delivery failures.
Keep Thread deletion, access checks and expiry active. Disable
`sessionRestore` separately if downloads also need to stop.

### Deferred Run heartbeats

During slow finalization the Runner refreshes the held slot until finalization
ends or the refresh limit is reached. The API can update the slot and still
return 404 after user cancellation. The Runner suppresses the warning only
when it has observed cooperative cancellation for the same Run and receives 404.

For `deferred Run heartbeat failed`, use `run_id` to check the Run timeline.
`failure_kind=http_status` includes the HTTP `status`. A 404 alone does not
establish lease loss. Transport failures include `failure_cause`, and
`failure_kind=local` indicates request preparation failed.

## Direct Run Intake

Official Runner ingress uses Caddy on HTTPS 443 and the process-owned
`/var/lib/vm0-runner/ingress/<runnerId>.sock`. Both health and dispatch require
the existing official service Bearer credential and canonical host. Control
and reserved sandbox routes share the socket, with disjoint namespaces.

Send complete execution inputs to
`POST /runners/<runnerId>/control/runs/<runId>/dispatch` as `application/json`.
The envelope contains `runnerId`, `heartbeatGeneration`, `profile`, `notAfter`
(Unix milliseconds), and `executionContext`. The latter is the existing complete
API execution publication, including `runId` and `contentBundles`; it is
normalized by the same input validator used by the current API provider.
Initial receipt must be before `notAfter` and at most 60 seconds ahead of the
receiver's clock. The body limit is 4 MiB, with five seconds to read it.
This is an explicit intake limit, not a bound inferred from the existing
publication schema. The sender must check the final encoded size and fail an
oversized API-admitted Run through its ordinary terminal lifecycle.

Responses contain the exact `runnerId`, `heartbeatGeneration`, `runId`, and
`disposition`. HTTP 200 carries `accepted`, `rejected`, `pending`, `unknown`, or
`conflict`. Acceptance transfers custody to the retained execution lifecycle;
later activation/execution failure uses ordinary Run completion. Rejection
releases local reservations and cannot later become acceptance for that input.
Pending/unknown/conflict never prove an earlier attempt was rejected.

Four preparation transactions are shared by direct intake and local filesystem work. These slots
release at executor handoff rather than Run completion. When full, intake returns
HTTP 429 and `busy` immediately, before reading the body. The sender owns waiting
and bounded same-process retries for a preferred Runner. No fixed `Retry-After`
hint is sent; an initial jittered 100–200 ms backoff, increasing under sustained
pressure within the sender's invocation budget, is the initial policy to validate
against actual busy/retry outcomes. This attempt acquired no custody; the response
says nothing about earlier attempts. A possibly accepted earlier attempt must
remain pinned to that owner even if a retry gets 429.

Retry an existing request with identical bytes, including its original deadline.
Within that window, identical delivery shares its recorded verdict and changed
input returns conflict. At or after the original deadline, retries return unknown,
including formerly accepted or rejected input. Expired records are reclaimed
periodically; cumulative traffic does not impose a process-lifetime intake limit.
Existing Run registration guards execution independently of this short history.
The sender must never renew a Run's deadline or reopen completed work. Once the
window closes, stop resending and reconcile ordinary Run status, completion or
timeout against the pinned owner. A new process or generation cannot settle the
previous process's custody: generation mismatch, expired history, connection loss
or a missing route never authorizes blind reassignment.
Caller disconnect and Caddy restart do not cancel accepted execution.

## Batched Run control

Send an uncompressed JSON POST to `/runners/<runnerId>/control/runs/<action>`
with the same canonical host and service credential as dispatch. Set
`x-okou-runner-heartbeat-generation` to the assigned process generation.
The [wire schemas](../../turbo/packages/api-contracts/src/contracts/runner-control.ts)
require 1–128 distinct canonical UUIDs in `runIds`, even for one Run. The
entire body must fit in 64 KiB.

| Action | Additional fields | Local effect |
| --- | --- | --- |
| `cancel` | `mode` of `cooperative` or `hard` | Retain the strongest intent for each captured registration. |
| `active-input` | None | Wake the input readers. |
| `browser/invalidate` | Required `instanceId`, optional `primaryWindowId` | Revoke matching bindings or record the scope during pending lookup. An explicit null instance selects all bindings for the listed Runs. Only a concrete instance can include a window. |
| `connector-runtime/wake` | 1–256 unique `targets`, up to 1,024 Run and target pairs | Schedule registered targets through the existing sync worker. |

A 200 response reports local admission in `{"unresolvedRunIds":[]}`.
Retry only the listed IDs when that array is nonempty. Missing local work
requires no retry. Cancellation and sync can finish later. Invalid batches
fail before any effect. A 409 indicates a generation mismatch and a 503
indicates unavailable admission.

The API groups identical parameters per process within one operation. Each
action sends up to two batches concurrently. First attempts take priority
over a single retry within the same two-second HTTP budget. A changed
generation never redirects work to a new owner. Inspect the API's
`Runner control delivery incomplete` warnings for residual failures.
HTTP admission does not confirm execution.

The Runner registers each Run once. Its cancellation handle and any input
reader share that registration until the Run is unregistered.

- Cancellation uses the owner captured at the committed transition, even when
  it released the active slot. The Runner still checks cancellation every 30 s.
  Chat deletion and access revocation independently invalidate Browser bindings
  with a null instance. A slow cancellation cannot hold up that request.
- Input requests carry only Run IDs. Only the named readers wake. Repeated
  requests before a reader resumes share one pending wake. Startup, steering
  follow-up and the minute job recover missed wakes. The job revisits unrevoked
  prompts and Run-specific reminders, including those outside the time warning
  window.
  Each minute it starts with a different pair of batches so slow owners cannot
  repeatedly block the same recipients. A reader can decline to steer the
  queue head even after repeated wakes.
- Connector wakes carry only the targets selected for that user or workspace.
  The registered sync worker performs the refresh. Persistent delivery failure
  can leave its view stale.
- Browser retirement sends the exact instance and primary window before release,
  including on closing retries. Whole-instance stops omit the window. Residual
  failures count toward reconciliation errors without preventing provider
  cleanup. A binding may persist until reopen or teardown.

The [production rollback workflow](../../.github/workflows/rollback-production.yml)
can roll back Runner and API in parallel. The
[Runner target](../../.github/rollback-floors/runner-batched-control) must
handle all four actions using only the serving API's HTTP requests. The
[API target](../../.github/rollback-floors/runner-http-control-api) must
deliver them to both running and draining Runners.

## Recover an incomplete mount in a retained Home

A successful Home can carry forward a partial restore even after upgrading
Runner. Older readers could stop after the first gzip member of a tar stream.
A matching mount path, storage name and version allow reuse without opening the
archive. Neither the rootfs nor the latest Home publication date proves which
reader originally extracted those files. There is no fixed expiry for a valid
Home, and reuse can carry the same files into another generation.

1. Identify the affected Run and mount. Only Runs launched with `debugRun`
   enabled publish `runner-storage-mounts` to `vm0-run-context-{suffix}`.
   For these Runs, check the entry under `storageMounts` for
   `mountPath`, `version`, `writeback` and `outcome` against the captured input.
   These best-effort records cannot confirm file contents. With the owner's
   permission, compare the retained files with the exact immutable source.
   Verify the archive digest for a bundle or the version manifest for Memory.
   Confirm that the full tar stream contains entries missing from the first
   gzip member and rule out intentional deletions. If the source is damaged or
   intent is unclear, stop and resolve it with the owner.
2. Before retiring an ordinary bundle, identify all consumers of the reference
   being updated. Pause affected work and let outstanding Runs and writebacks
   finish. Have each owner record deliberate deletions and back up local edits,
   additions and pending writebacks from every managed mount in the affected
   Home. Store backups outside that Home.
   **A version change cleans the managed mount.**
   Proceed only for an isolated mount with owner approval and recoverable edits.
   Leave unrelated Home files, cache metadata and other mounts alone.
3. Rebuild from the verified complete source through the owning publisher.
   For example, saving an editable workflow rebuilds its skill bundle from
   the definition and attachments. Verify the replacement contains all expected
   files in one gzip member and has a different compressed SHA-256. Stop if
   the digest is unchanged. A refreshed download URL cannot retire a version.
   Keep old immutable objects available for already captured inputs.
4. Confirm the next Run captured the replacement version. Check both the
   original prefix and the previously missing files, reconcile saved changes
   with the owner, then verify reuse on the following Run. A cold cache can
   require a download of the new bundle on each host. Matching healthy inputs
   need no forced download.

**Stop after a failed or cancelled Run.** Cleanup and extraction are not
transactional. If Runner publishes that Home after a nonzero exit or
cancellation, it marks both previous and current managed paths as tainted.
Reusing that Home can clean and reload even unchanged mounts, including
Memory. Before retrying, verify the source, keep the backups and check with
each owner for any new edits or pending writes that still need saving.

**Writeback requires separate recovery.** An existing Memory directory can
pass a root check with files missing. Preserve pending changes and compare
the captured base, current head and local tree before any further writeback.
Have the owner resolve deletions and conflicts through the normal Memory
write path. Verify the resulting head and restored contents. Recompressing
the same files does not change a file-derived Memory version. Never reset
Memory from a historical archive or treat a missing file as proof of damage.

Use a Runner with multi-member support and verify older owners have finished
finalization. A rollback to a single-member reader can reintroduce partial
restores from split inputs. Keep the replacement reference in use, check for
Runs still carrying the old input, and repeat verification after rolling forward.
Do not invalidate the entire Home or rely on cache GC for recovery.

## Configure Host I/O Capacity

Host-local overrides live in `/etc/vm0-runner/host.env`. The file is parsed by
Runner, not sourced by a shell. Follow the canonical
[file format](../../docs/runner/runner-host-configuration.md#file-format) and
[accepted keys](../../docs/runner/runner-host-configuration.md#canonical-host-tuning-contract).

The concurrency override is optional. The four I/O keys are one atomic
configuration: either omit all four or provide all four. Measure sustainable
aggregate capacity for the actual host; these example values are illustrative:

```text
# Optional host-local concurrency override
OKOU_RUNNER_CONCURRENCY_FACTOR = 1.5

# Example sustainable aggregate host capacity; measure values for this host.
OKOU_RUNNER_DISK_BANDWIDTH_MIB_PER_SEC=2000
OKOU_RUNNER_DISK_IOPS=200000
OKOU_RUNNER_NET_RX_MIB_PER_SEC=1250
OKOU_RUNNER_NET_TX_MIB_PER_SEC=1000
```

Use host totals rather than desired per-sandbox rates. Runner applies the
[host reserve and admission denominator](../../docs/runner/runner-host-configuration.md#how-the-runner-derives-limits)
before assigning each sandbox's limits.

Apply file changes through the normal Runner drain and restart workflow. A
running process does not reload this file. Respect the existing
[rollback floor and promotion contract](../../docs/runner/runner-host-configuration.md#rollback-floor-and-promotion);
normal promotion does not mutate `host.env`.

## Verify The Effective Configuration

After applying the file through the normal restart workflow, inspect the Runner
startup logs. For a named systemd service, use:

```bash
runner service logs --name <service-suffix> --lines 100
```

First find `resource budget initialized` and verify:

- `concurrency_factor` and `concurrency_factor_source`
- `max_concurrent`
- `effective_vcpu` and `effective_memory_mb`
- `profiles`

Then verify exactly one I/O resolution message:

- `I/O limiters disabled` when no capacity is configured;
- `I/O limiter host env config invalid; disabling I/O limiter capacity` and
  its `reason` when the I/O group is unusable; or
- `I/O limiter capacity configured; applying limiters to all jobs` when the
  group is active.

The configured message includes:

- `denominator`
- `disk_bandwidth_bytes_per_sec`
- `disk_ops_per_sec`
- `net_rx_bytes_per_sec`
- `net_tx_bytes_per_sec`

These are effective sandbox-level limits. The disk fields are logged before
the per-drive split. For parsing errors, partial configurations and insufficient
capacity, use the canonical
[failure behavior](../../docs/runner/runner-host-configuration.md#failure-behavior)
to interpret the result.
