# Home reuse and native session continuity

S1–S3 compare the framework and account on the preceding admitted input with
the current selection. Queued settings can already describe a later turn.
For a match the Guest asks the CLI to continue the thread's session.
When either changes the API prepends instructions to read the thread with
`okou chat messages` and starts a fresh session.

The Runner normally retains the whole writable Home across completed, failed
and cancelled Runs. [Terminal recovery](#terminal-publication) preserves just
the current Session if the volume stays full. Cleanup removes managed
private inputs and credentials. It preserves Claude projects, Codex rollouts,
Antigravity conversations, Grok transcripts, Pi sessions and their modification times. Codex lists
one thread for the workspace ordered by updated time descending. Antigravity
requires a client-side cwd filter and comparison of updatedAt across pages.
Claude uses --continue and Pi uses SessionManager.continueRecent.

Grok retains one primary transcript per Home. After a successful Run, the Guest
checks the native ID, workspace and record format before atomic publication.
The saved conversation may end with a user prompt or a tool result. If the CLI
omits a reply or an entire turn, the next Run can resume the history on disk
without recovering the missing messages. If publication fails, the Guest clears
the stale transcript so the next automatic continuation uses thread recovery.

The login, hooks, native `summary.json` and system context stay in the
disposable CLI home.
On continuation the Guest uses the current Run's prompt-free session to supply
the new prefix and summary, resumes the saved UUID and verifies the model and
ID before sending the prompt.
An explicit local request must match the retained UUID. Failed or cancelled
turns leave the last saved transcript available for a retry.

When a requested continuation starts fresh, the Guest supplies the same thread
recovery instructions before the first model request. Codex injects a developer
message after thread creation. Antigravity adds the instructions to the new
session’s run-specific system prompt. Claude uses a SessionStart hook matching
`startup` on `--continue`. Pi checks the messages projected by `continueRecent`.
Grok adds the instruction to fresh rules on missing or invalid history. When
the saved Grok header has `"partial":true`, the Guest resumes the same UUID
with its recent turns and also asks the agent to read earlier Thread messages.
The next successful publication omits the flag. First turns and continuations
with full history receive no extra instruction.

On a local miss with `sessionRestore` enabled, an eligible Runner first tries a
[committed Session backup](session-archive-format.md#6-cold-start-restore).
The CLI still decides whether to continue. Keep session IDs, paths, signed
URLs, hashes and contents out of labels.

## Home handoff across Runner processes

For a follow-up with a known terminal predecessor, disk checkout must verify
the image generation under the entry lock. An older image can still be valid
on disk when the intervening Run could not publish. Treat a different generation
as a miss and apply the same source requirement to an eligible Session restore.
This check is independent of routing preference and survives its expiry.

The replacement accepts the dispatch before checking out Home. This lets the
predecessor's completion request return so the Guest can exit and the old
Runner can stop the sandbox and publish the image. Only a contended checkout
uses the remaining time in the original one-second window. Cancellation ends
that wait. An expired deadline still allows an immediate generation check.
HTTP 429 `busy` describes dispatch admission and does not measure Home lock
contention.

## Measuring startup reuse

For each Run with a reuse key, keep the last `runner_sandbox_startup` by
event time for that `run_id`. Count `sandboxReused`, `reused` and
`sessionRestored` in `home_reuse_result` as reuse. All other final sources
are misses. A discarded attempt contributes no startup. Never add cache
checkout or download events to this denominator. Join one `api_to_spawn`
observation per Run and report the sample count and P50/P95 of `duration_ms`
by physical `runner_startup_path` and final source. The timer starts at the
original API pending boundary and includes restore work.

Count `runner_session_restore` once per Run for signing attempts. Sum
`session_backup_get_attempts` and `session_backup_downloaded_bytes` for
acknowledged transfers, including partial reads. Both `no_grant` and
`cancelled` during authorization mean zero GET attempts.
`uncertain` means the Guest did not confirm the restore. Leave the GET count
and bytes unknown. Startup keeps `cacheMiss` even if the CLI finds a file
installed before the report was lost. An `installed` attempt can still be
discarded before the Agent starts. Use object-store counters for exact HEAD
requests since authorization may stop before HEAD.

## Copying an observed Session

On Linux, `SessionSource::copy_to` extracts the observed Session. It checks
file identity, framing and references needed for a self-contained copy.
The CLI still decides which Session to list and resume. A copy preserves
a history even if the CLI omits it from the current workspace listing.
Callers must not treat a successful copy as evidence of continuation.

Use the in-memory source captured from CLI events or the equivalent facts for
an isolated Home. No final identity file is required. Stop writers first,
keep the source generation pinned until publication and supply a separate,
trusted destination directory. Both roots must be absolute. The operation
blocks while copying, so run it outside the async executor.

| Framework   | Files selected relative to Home                                                        | Checks                                                                                                                                                                                                   |
| ----------- | -------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Claude Code | `.claude/projects/-home-user-workspace/<id>.jsonl`                                     | At least one record carries the observed `sessionId`. All such IDs must agree.                                                                                                                           |
| Codex       | One matching `.jsonl` or `.jsonl.zst` rollout under `.codex/sessions/YYYY/MM/DD/`      | Normalize the thread UUID and match `session_meta.payload.id`. Reject duplicate candidates, invalid compressed streams and searches exceeding 16,384 directory entries. Preserve the original encoding.  |
| Pi          | The exact file reported by the SDK under `.pi/agent/sessions/--home-user-workspace--/` | The session header must match the SDK ID. The init event keeps its separate correlation ID.                                                                                                              |
| Antigravity | `.gemini/antigravity-cli/conversations/<uuid>.db` and its WAL when present             | Rebuild the transient shared memory index on the private copy. Check the database and checkpoint committed frames into one standalone file. Reject nonempty rollback journals and unverifiable WAL data. |
| Grok        | `.grok/okou-session.jsonl`                                                             | Match the canonical ACP UUID in the identity header. Validate the native record format, first indexed prompt and tool call/result pairs.                                                                 |

Codex identifies a thread by the first UUID in
`rollout-<timestamp>-<thread>[_<rollout>].jsonl[.zst]`. A separate rollout
UUID can follow a revert. Each record needs a type, a string timestamp and
an object payload. An optional ordinal must be null or an unsigned integer.
The first `session_meta` must identify the observed thread. Its payload needs
string fields `timestamp`, `cwd`, `originator` and `cli_version`. A non-null
`model_provider` must be a string. Older histories can omit `session_id`.
When present, it identifies the root thread and can differ from `id`.
The copier leaves workspace filtering, previews and message interpretation
to Codex.

A fork can include its parent's metadata from another directory in the same
file. Follow only the declared `forked_from_id` chain. An absent `history_mode` means
`legacy`. Accept `legacy` and `paginated`, and reject an unknown mode or a
non-null `history_base` that would require a separate history file.

For Pi, require the exact path reported by the SDK. Reject extra separators
and `.` or `..` components. Check the first nonblank record regardless of
the SDK's discovery window. The SDK assigns links when
migrating v1. In v2 and v3 each entry needs a
unique nonempty ID and a string or null `parentId`. Forward references and
missing targets are valid. Reject cycles in any branch and unsupported
versions. The copier indexes IDs and parent links in a temporary SQLite
file under the private destination and removes it before returning. Allow
scratch space for these links in addition to the original JSONL.

JSONL validation limits allocations for field names and identity metadata
while streaming message bodies of any length. Separate records with LF or
CRLF, as the native readers split on LF. Reject malformed records, unsafe
links, non-regular files, mount crossings and changes to the selected files
during extraction.

For Antigravity, SQLite determines the last committed transaction. The copier
runs `integrity_check` on the private copy before checkpointing to detect
missing or inconsistent index entries.

A rollback can leave complete, uncommitted frames after the last commit.
A restarted WAL can also retain frames from a previous checkpoint cycle.
Leave both out of the snapshot. Reject torn frames or evidence of a skipped
current commit. An empty WAL contributes no frames and stays out of the copy.

A successful copy returns a private temporary Home and the stored file’s
length and SHA-256. Dropping it discards the copy. Keep the result and
errors containing private file details out of telemetry.

The Guest invokes this operation only during terminal recovery after package
cleanup leaves too little space. The copy has no Session size cutoff or pruning
pass. Offline Session archive export reuses the same `SessionSource` validation
contract; see [Offline Session archive format](./session-archive-format.md).

## Member memory and rolling upgrades

The real mount, fingerprint and writeback root is `/home/user/.agents/memory`.
Claude receives `autoMemoryDirectory`, Codex uses a managed symlink from
`~/.codex/memories`, and Pi reads the directory directly. For Antigravity and
Grok, the Guest reads `memory_summary.md` from the current Run's selected
mount at startup and on resume. It adds a bounded excerpt to the prompt
when available.
Archive keys and mounted version IDs remain unchanged. Home format 4 rejects
older layouts. A rollback also discards incompatible cache entries.

The API renders the profile instruction against the shared mount and always
publishes `continueSession`. A local submission can name an explicit
session. A finalizing Home is selected by reuse key, profile and its unique
producer independently of the CLI continuation decision.

Pi uses `piSessionId` to correlate RPC events with the thread or proactive Run.
The SDK selects its own session in Home. The Guest reports writeback versions
in `completion.storageOutputs`. A Guest with no outputs sends an empty
completion object. A Runner reporting a terminal outcome without Guest
finalization omits the object. Preserve this distinction during
[deployment and rollback](../deployment-compatibility.md).

## Terminal publication

For API Runs with a reuse key, the Runner enables a single Home capacity
check after the Guest tries to prepare outputs. A healthy Guest sends its
usual webhook. Under byte or inode pressure, or if the check fails, the
Guest leaves the report to the Runner. This decision applies to success,
failure and cooperative cancellation, including failed writeback. It does
not depend on a Guest RPC connection or acknowledgement.

The Guest atomically writes a [terminal result](../../crates/guest-contracts/src/deferred_completion.rs)
to a private file in `/dev/shm`, outside both disks. It signs the Run ID and
result with the sandbox token. The token stays out of the file and logs.
After Guest exit the Runner reads at most 400 KiB and verifies the result
before using it. A terminal stdout hint lets it skip the read on ordinary
Runs. A missing or truncated hint still triggers the read. Reuse preparation
removes the file before another assignment can use the VM.

The Runner supplies the Run and sandbox IDs and sends the verified outcome
and outputs together after Home publication or abandonment. If writeback
failed, the report omits `completion` but retains the CLI failure or
cancellation and the last delivered event sequence. A successful CLI with
failed writeback reports a finalization failure. An empty `completion`
object means writeback succeeded with no changes. A cancelled Run can
already appear cancelled while the API holds its thread slot. Its final
report still waits. Only an unavailable or invalid deferred result requires
the Runner to fall back to its own diagnostics without Guest outputs.

After five seconds of delayed finalization, the Runner refreshes the Run
heartbeat every 30 seconds for at most ten attempts. Finalization cancels
an in-flight refresh. A continuation dispatched by completion can select a
published Home immediately on that Runner.

After private cleanup, Home needs at least 64 MiB and 128 available inodes.
If either is low the Guest tries npm's cache and logs and the pip cache once,
then checks both reserves again. A private Run marker on the Guest's devtmpfs
prevents a second pass when idle admission fails, even if the root volume is
also full. A recovered Home stays intact.

Only the exclusive terminal owner can replace an exhausted Home. If a
successor requests a direct handoff before the VM pauses, a valid capacity
rejection keeps the running VM and its active lease with the original owner.
The Runner waits for Guest readiness before terminal cleanup. It never hands
the rejected VM to the successor. Invalid preparation evidence on that path
prevents publication.

1. The agent saves the observed native source and Run ID in a private tmpfs
   file at CLI exit. The helper treats those facts as untrusted, checks the Run
   binding and validates the selected files with writers stopped. It builds a
   private Session-only tree on the separate Guest root volume. This works
   even when Home cannot accept a final identity file.
2. After the copy succeeds, the provider fences competing operations, formats
   a same-size fresh drive under the existing host reserve, detaches the old
   mount and rebinds the drive. The mount helper establishes account ownership.
3. The Guest installs the native path and modification time, verifies format,
   stored length and SHA-256 and returns the available bytes and inodes. The
   Runner requires both reserves and drops old storage and artifact fingerprints
   so the next Run populates its own mounts.

Staging, drive replacement and installation share a single 10-second
deadline. On timeout the Runner abandons the image and retires the VM.
Preparation, freeze, shutdown and publication have separate lifetimes.

Missing facts, insufficient scratch space, a failed transfer, uncertain cleanup,
failed freeze or unconfirmed termination prevents publication. Required
retirement retains custody on failure. Frozen sandboxes cannot return to idle
or handoff. The Runner synchronizes the image, staging metadata and directories
before committing the generation. A cache miss leaves the completed Run
unchanged. Logs report cleanup attempts, capacity and migration outcomes
without Session content, native IDs or file paths.

The migration log and skipped `runner_home_image_publication` share one
`reason`. For a known [helper exit](../../crates/guest-contracts/src/home_cache_history.rs),
`session_stage_*` identifies work on the original Home and scratch volume.
`session_install_*` identifies work on the replacement Home. For example,
`session_stage_source_missing` means the Run observation was absent, while
`session_stage_file_missing` means a file or directory was missing during
copy. `storage_full` requires a storage or quota error from the operation.
Low Home capacity alone cannot establish that staging ran out of space.
An unrecognized exit or unusable success report keeps the phase's generic
failure reason. Only a complete, expected report with exit zero can advance
recovery.

### Host cleanup before Home handoff

`runner_host_cleanup` measures one executor attempt from the return of Guest
execution through post-job cleanup. It includes activity reader teardown and
any pre-process failure diagnostics. The supervisor records
`runner_host_finalization_started` later. For the full exit-to-finalization
interval, compare that marker with `agent_execute` on the same host and Run.
Separate retries, which can produce multiple attempts before finalization.
Sandbox preparation rollback does not emit these cleanup timings.

| Operation                                | Interval                                                         |
| ---------------------------------------- | ---------------------------------------------------------------- |
| `runner_host_cleanup_guest_rpc_shutdown` | Shutdown and join of the installed Guest RPC owner               |
| `runner_host_cleanup_guest_logs`         | Parallel best-effort copies and appending stream diagnostics     |
| `runner_proxy_unregister`                | Registry lock acquisition through removal and locked publication |
| `runner_host_cleanup_connector_runtime`  | Connector unregistration, even after a registry error            |

Cleanup success requires RPC shutdown and registry publication to succeed.
The logs operation measures completion of the attempt. After registry
publication and connector cleanup, the proxy observes the addon receipt in
the background. The receipt logs include `observation_ms` for the exchange.
A missing receipt leaves application unconfirmed and does not fail cleanup.
Older Runners include the receipt wait in host cleanup.

The `runner_proxy_unregister_*` timings are children of the registry interval.
`publish` itself contains `publish_queue` and `publish_write`. Avoid adding
parents to children. The zero-duration `registry_bytes` and `registry_entries`
operations bucket the locked input **before** removal using the registration
thresholds. Entry count describes registry occupancy and can differ from the
number of running agents. Older Runners omit these operations.

### Host Home lifecycle timings

Host-owned `runner_home_lifecycle_timing` operations use the existing telemetry
batch and fields: `duration_ms`, `outcome`, `reason`, `cache_key` and known
`run_id`/`is_first_run`. They contain no Guest content or filesystem paths. The
bounded `reason` labels identify these existing boundaries:

| Reason                       | Observed interval                                                                      |
| ---------------------------- | -------------------------------------------------------------------------------------- |
| `entry_lock_lifetime`        | Receipt of a physical entry-lock guard through its last custody drop                   |
| `idle_reclamation_admission` | An ordinary or required idle Home reclamation permit request                           |
| `terminal_unpark`            | Resume of a parked Guest for terminal operations                                       |
| `terminal_mount`             | Verification/restoration of the actual Home mount                                      |
| `terminal_preparation`       | Terminal cleanup, reserve checks and any Session migration                             |
| `terminal_freeze`            | The existing Home freeze operation                                                     |
| `sandbox_stop`               | Existing termination; guarded cleanup includes its backing-exit confirmation           |
| `publication`                | Accepted publication work in the retained I/O task, including admission and retirement |
| `publication_admission`      | One existing publication I/O-admission attempt                                         |
| `durable_commit`             | Image/directory synchronization and generation metadata commit/reconciliation          |

`completed` means that phase's completion boundary was observed; `released`
is emitted only after the final physical flock drop and existing selection
notification. Neither means a current reusable generation exists. Failed or
skipped branches retain their outcome. `incomplete` is unsuccessful and means
the observer did not reach an explicit completion boundary, including early
error propagation, cancellation or unwinding; it does not prove that accepted
underlying work stopped. In particular, publication observers stay inside the
existing retained task when its initiating waiter disappears.

A lock lifetime is attributed to its **acquiring Run**, even when native idle
reactivation lets later Runs retain the same custody. Join on physical cache
key and Runner/host cohort; do not treat the acquiring Run as the latest image
generation. The interval begins when Host returns the guard, not at a separately
instrumented kernel acquisition instant. Event time is recording time after the
boundary. Batch upload retains recording time rather than reconstructing a
separate kernel-release timestamp.

Phases overlap: do not add publication and durable-commit durations. Retries can
produce several admission/commit attempts; preserve each outcome. A missing or
dropped event is unknown, not zero time, an absent lock or available Home.
Older Runner writers omit these events and the existing API string fields accept
the new labels without a persistent/cache/schema migration.

Instrumentation adds scalar clocks, diagnostic construction and existing
synchronous buffering at phase boundaries, never per lock poll. It adds no
duplicate local phase logs to Runner's synchronous stderr output.
It adds no awaited delivery, worker, filesystem operation or ownership transfer.
This has finite CPU and telemetry-volume cost; these records alone are not a
production performance benchmark or evidence that longer waits improve startup.
