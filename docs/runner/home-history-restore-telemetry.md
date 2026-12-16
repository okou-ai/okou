# Home reuse and native session continuity

S1–S3 compare the selected model on the preceding admitted input with the
current selection. Queued settings can already describe a later turn. For the
same model family the Guest asks the CLI to continue its most recent session.
When families change the API prepends instructions to read the thread with
`okou chat messages` and starts a fresh session.

The Runner retains the whole writable Home across completed, failed and
cancelled runs when reuse or publication succeeds. Cleanup removes managed
private inputs and credentials. It preserves Claude projects, Codex rollouts,
Antigravity conversations, Pi sessions and their modification times. Codex lists
one thread for the workspace ordered by updated time descending. Antigravity
requires a client-side cwd filter and comparison of updatedAt across pages.
Claude uses --continue and Pi uses SessionManager.continueRecent.

When a requested continuation starts fresh, the Guest supplies the same thread
recovery instructions before the first model request. Codex injects a developer
message after thread creation. Antigravity adds the instructions to the new
session’s run-specific system prompt. Claude uses a SessionStart hook matching
`startup` on `--continue`. Pi checks the messages projected by `continueRecent`.
First turns and successful continuations receive no extra instruction.

This asks the model to read thread history. There is no remote native session
backup or per-session verification. Use run_id to correlate startup
path, Home cache outcomes and terminal publication. A cache hit describes image
availability only. Keep session IDs, paths, hashes and contents out of labels.

## Member memory and rolling upgrades

The real mount, fingerprint and writeback root is `/home/user/.agents/memory`.
Claude receives autoMemoryDirectory, Codex uses a managed symlink from
`~/.codex/memories`, and Antigravity and Pi read the directory directly.
Archive keys and mounted version IDs remain unchanged. Home format 4 rejects
older layouts. A rollback also discards incompatible cache entries.

The API renders the profile instruction against the shared mount and always
publishes `continueSession`. A local submission can still name an explicit
session. A finalizing Home is selected by reuse key, profile and its unique
producer independently of the CLI continuation decision.

Pi uses `piSessionId` to correlate RPC events with the thread or proactive Run.
The SDK selects its own session in Home. The Guest reports writeback versions
in `completion.storageOutputs`. A Guest with no outputs sends an empty
completion object. A Runner reporting a terminal outcome without Guest
finalization omits the object. Preserve this distinction during
[deployment and rollback](../deployment-compatibility.md).

## Terminal publication

The Guest cleans up private inputs and checks the space reserve before freezing
Home. Below the reserve it tries one allowlisted package-cache reclamation.
Insufficient space, uncertain cleanup, failed freeze or unconfirmed sandbox
termination prevents publication. Frozen sandboxes cannot return to idle or
handoff. The Runner synchronizes the image, staging metadata and directories
before committing the generation. Cache publication is optional and does not
change an already completed Run.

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
| `terminal_preparation`       | Terminal helper cleanup and reserve check                                              |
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
