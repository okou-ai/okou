# Runner Guest Process Lifecycle

This document is the provider-neutral map of every production child process in
the guest from sandbox boot through the Agent CLI and managed tools. It records
which boundary is allowed to select each process class, where the process runs,
and which owner proves completion and cleanup.

The four process classes are exhaustive:

- **sandbox service**: fixed image services that live for the sandbox lifetime;
- **bounded setup helper**: a fixed program selected by a typed guest handler;
- **contained workload**: user-influenced work in an operation-owned workload
  cgroup;
- **controlled Agent**: the Agent operation with authenticated runtime and tool
  placement capabilities.

Generic sandbox callers can request only contained workload or the one sealed
controlled Agent entry point. They cannot request guest-root execution,
bounded-helper placement, or an arbitrary containment policy.

## Process Map

The fixed home mount executable is `/sbin/guest-home-mount`. It validates
account identity, components, block-device and visible kernel-mount identity at
`/home/user`. Pristine homes receive only bounded public defaults and cwd;
existing files are never overwritten or recursively ownership-repaired. It
launches only `/usr/bin/mount -t ext4` when mounting is needed. The typed operation
requires `home-drive-v1` and rejects an empty request. Firecracker reports the
successful startup mount to the fresh Executor preparation for the same attachment.
The explicit mount step still handles recovery when Guest state restoration or
optional catalog process startup reports a sandbox error.
Blank, exact, and handoff reuse validate the Home at their own boundary.
Snapshot construction waits for prewarm completion and bounded home detachment
before pause/capture, so an old mounted home is not restored over a new image.
Its mount child inherits the existing owned process group; timeouts, disconnects,
output bounds and quiesce accounting are unchanged. The helper is part of the
guest binary inventory, so changing it invalidates the rootfs and snapshot hash.

On a reused Home, the existing Instructions check may also observe the
canonical Memory directory for a matching nonempty version. Runner can skip
Storage Apply when that directory is present and the plan has no other Guest
work. The observation is scoped to the current startup and attachment. An
unavailable directory still goes through Storage Apply with the captured archive.

| Process or operation                                                                                 | Class and selecting authority                                               | Input and trust boundary                                                                                                 | Placement and resource policy                                                                       | Completion and cleanup owner                                                                                                                                                        | Relationship to Agent start                                                                                                                 |
| ---------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| `guest-init` (PID 1)                                                                                 | Sandbox service selected by the guest image entry point                     | Fixed image program and boot configuration                                                                               | Guest root; sandbox-lifetime VM policy                                                              | VM lifetime; PID 1 owns guest shutdown                                                                                                                                              | Required and serial before guest readiness                                                                                                  |
| `guest-control-server`                                                                               | Sandbox service forked and supervised by `guest-init`                       | Fixed embedded binary and fixed service arguments                                                                        | Guest root; sandbox-lifetime VM policy                                                              | `guest-init` supervision and VM lifetime                                                                                                                                            | Required and serial before host operations                                                                                                  |
| DNS `getent ahostsv4`                                                                                | Bounded setup helper selected only by the typed DNS handler                 | Bounded hostname and deadline; no caller-selected program                                                                | Guest root in an owned process group                                                                | Single-active DNS worker, operation guard, kill, and reap                                                                                                                           | Required for a fresh sandbox; serial before Agent start                                                                                     |
| `guest-state-restore --restore-state`                                                                | Bounded setup helper selected only by the typed guest-state handler         | Typed time, entropy, and timezone request with a deadline                                                                | Guest root in an owned process group                                                                | Single-active restore worker, operation guard, kill, and reap                                                                                                                       | Required state preparation; serial before Agent start                                                                                       |
| `guest-write-file` single, batch, and private variants                                               | Bounded setup helper selected only by typed file handlers                   | Typed path/content request with handler validation and deadline                                                          | Guest root in an owned process group                                                                | File worker, operation guard, kill, and reap                                                                                                                                        | Required when its prepared input exists; serial before Agent start                                                                          |
| Home-drive mount and revalidation                                                                    | Bounded setup helper via provider startup or `Sandbox::mount_home_drive`    | Fixed `home-drive-v1` request; the Guest owns program, paths, device, account/mount identity, deadline and output policy | Guest root in an owned process group                                                                | Single-active mount worker, operation guard, output drains, kill, and reap                                                                                                          | Required for fresh and current blank/exact/handoff reuse; serial before Agent start                                                         |
| Generic one-shot shell operations, including timezone, cleanup fallbacks, and verification fallbacks | Contained workload selected by `Sandbox::exec`                              | Caller command and environment are untrusted workload input                                                              | Per-operation `workload` cgroup with the standard CPU, memory, PID, and OOM policy                  | Exec worker and `ExecProcessContainment`; terminal result or forced cleanup removes descendants and hierarchy                                                                       | Required or optional by caller; serial when part of preparation                                                                             |
| `guest-storage-apply --manifest-stdin`                                                               | Contained workload selected only by the typed storage-manifest handler      | User-influenced manifest, download, extraction, cache, and filesystem work                                               | Per-operation `workload` cgroup with the standard workload policy                                   | Storage worker, operation guard, output drains, and containment cleanup                                                                                                             | Required before Agent start; may overlap owned Host source delivery; deferred background fill starts only after Agent readiness             |
| Codex model-catalog prefetch                                                                         | Contained workload selected by ordinary `Sandbox::start_process`            | Fixed prefetch shell, but network response and process execution remain workload data                                    | Per-operation `workload` cgroup; no Agent control or placement capability                           | Prefetch task owns process wait/cancel; guest exec worker owns containment cleanup                                                                                                  | Optional and deferrable; may run concurrently with later preparation and Agent start                                                        |
| `guest-agent` (direct launch)                                                                        | Controlled Agent requested only by `Sandbox::start_agent_process`           | Guest selects the fixed executable; Runner supplies bootstrap environment; Agent handles user-controlled work            | Per-operation `control` cgroup; the outer containment owns the standard workload resource hierarchy | Runner owns the typed process handle, readiness timing, and mandatory control capability; guest control registry, placement brokers, exec worker, and containment own guest cleanup | Required final pre-spawn operation; `exec_started` records controlled-process launch and `exec_agent_ready` completes the typed Agent start |
| Agent CLI or Codex app server                                                                        | Controlled Agent child selected by the Guest Agent's typed CLI startup path | Framework-specific Agent input and user session data                                                                     | `workload/runtime`, entered through an authenticated pre-exec placement descriptor                  | Guest Agent CLI owner plus outer Agent containment                                                                                                                                  | Required after Guest Agent startup; serial with CLI launch, then concurrent with supervision                                                |
| `guest-tool-exec` and its requested shell command                                                    | Controlled Agent child selected by the managed tool envelope                | Tool request and shell command are user/Agent influenced                                                                 | A unique `workload/tools/tool-N` leaf obtained from the authenticated placement broker              | Tool wrapper/process group plus tool-placement broker and outer Agent containment                                                                                                   | Optional, concurrent after Agent readiness, and independently completed                                                                     |
| `guest-task-exec` and its arbitrary task runtime                                                     | Controlled Agent descendant selected by a managed caller                    | Target argv/env/cwd and application pipes are user input; placement is authenticated by the operation broker             | Independent `workload/tools/task-<opaque UUID>/runtime` with its own `tools/tool-N` leaves          | Operation task registry authenticates admission and fences explicit stop; outer operation teardown owns remaining tasks                                                             | Optional after Agent readiness; independent of the starting Bash lifetime                                                                   |

Read, copy, and other protocol handlers that do not spawn a process are
not child-process rows. They still participate in their normal sandbox
operation ownership and quiesce rules.

Fixed instruction check and application use `Sandbox::run_agent_instructions`
and the existing storage worker. The Guest chooses the canonical storage helper
and one of its two instruction flags, installs only the run/runtime environment,
and launches directly as the sandbox user in an ordinary Workload cgroup.
Both actions bound instruction metadata to 4 KiB and each output stream to
64 KiB. This bypasses shell/profile/env-script
setup without changing file permission, symlink, repair or publication semantics.
The same worker owns timeout/disconnect cleanup and releases admission and the
operation guard at the terminal-response boundary. Staging success is still
distinct from final instruction publication when deciding reuse after cancellation.

Storage application may overlap its owned Host source delivery. The accepted
preparation phase joins both results before Agent startup; a producer failure
does not permit dropping an accepted Guest operation. Failure to publish an
abort retains the bounded application wait and existing non-parkable transport,
tainted-input reconciliation, and terminal reuse/publication gates.

## Controlled Topology

```text
vm0-exec-<guest-pid>-<sequence>-<id>/
├── control/                    Guest Agent (direct launch)
└── workload/
    ├── runtime/                CLI or Codex app server
    └── tools/
        ├── tool-1/             one managed tool process tree
        ├── tool-2/
        ├── task-A/             separately launched runtime
        │   ├── runtime/
        │   └── tools/tool-N/   A's ordinary managed tools
        ├── task-B/             independent, even when launched by A
        │   ├── runtime/
        │   └── tools/tool-N/
        └── ...
```

The exec-start protocol carries the semantic role independently from
lifecycle and transport control. `Workload` selects ordinary workload
containment. `Agent` selects the controlled topology and requires supervised
lifecycle plus an enabled control sink. The bootstrap endpoint starts the
control and placement brokers; its presence is validated against the role but
does not select containment.

For the controlled Agent entry point, the Guest directly executes the fixed
`/usr/local/bin/guest-agent` program with Runner-provided bootstrap environment.
The sealed request cannot select an executable, arguments, sudo, or a shell
program; no wrapper shell is involved. Ordinary Workload operations and managed
tools retain their separate shell execution paths.

The Guest Agent remains in `control`. It authenticates to the workload placement
endpoint, receives and adopts the runtime `cgroup.procs` descriptor, and confirms
adoption. The broker revalidates the same UID and current `control` membership
before emitting Agent readiness. The Guest Agent places the CLI in `runtime`
immediately before exec. Each managed tool authenticates separately and receives
a fresh `tool-N` descriptor. Controlled processes deny process inspection across
the boundary.

The Claude Code and Codex Bash hooks and Grok terminal hook accept up to
64 KiB of UTF-8 per original command. This leaves room for base64url encoding
and provider shell setup within Linux's per-argument limit. Oversized commands
receive an explicit denial before launch. The reason gives the byte limit
without echoing the command. Recorded commands remain decodable regardless
of the launch limit.

After the broker acknowledges tool placement, `guest-tool-exec` sets its own
`oom_score_adj` to `1000` before replacing itself with the requested shell.
Ordinary descendants inherit this preference. The managed hooks and Pi's Bash
adapter share this placement boundary. Placement or score setup failure exits
before user code runs.

This favors eligible tool processes under workload-limit or Guest-wide OOM;
it does not guarantee runtime survival or choose the largest aggregate tool.
Existing per-tool `memory.oom.group=1` terminates the selected group, while
aggregate tools and workload keep `memory.oom.group=0`. No memory quota or
runtime reservation is added. Privileged or deliberately reconfigured tools,
restricted victim eligibility, and pressure after tools are gone can still
leave the runtime as a victim. A tool OOM remains distinct from genuine
agent-domain OOM failure.

### Operation-owned task runtimes

A managed runtime or its scoped tool may launch an arbitrary sandbox-user
program through `/usr/local/bin/guest-task-exec --report-fd <fd> -- <program>
[args...]`. The broker allocates a fresh opaque UUID domain directly below
the operation's `workload/tools`, separate from the starting Bash's populated
`tool-N` leaf. Each empty `task-<UUID>` contains `runtime` and an empty `tools`
distribution node; managed shell tools from that registered runtime enter only
its `tools/tool-N`. A task launched by A is an independent sibling:
`workload/tools/task-B/runtime`, never inside A. Authentication uses the peer UID,
current operation runtime/tool membership and active registry, not creator
ancestry. Callers cannot select cgroup paths, quotas, protection or root execution.
This is not a session, prompt, model, steering or child Run contract.

The Runner's `run_in_sandbox_with_process_cancel_timeouts` path starts one controlled Agent exec operation for
its current `context.run_id` via `Sandbox::start_agent_process`. All task launches
reuse that operation's broker and registry; they do not create another Run or
Agent operation. A Run also has separate setup/storage exec operations, so an
arbitrary Guest operation ID is not a Run ID. This containment lifetime ends
with the outer Agent operation, not the task's creator, session or prompt.

The selected report FD must be a writable private pipe/socket numbered at least 3. The launcher consumes it, sends one newline-delimited JSON `{handle,pid}`
record after broker placement ACK and OOM-priority setup, then closes it before
exec. Standard IO, argv, cwd, environment and other explicitly inherited
application pipes survive. Placement/socket descriptors do not. The PID remains
the launcher's PID; metadata proves containment, not successful exec/application
readiness. Invalid admission/reporting exits before target code; failed target
exec exits 126. Consumers own application readiness and normal child reaping.
When a background CLI returns after admission, Guest-init (PID 1) adopts and
reaps its orphaned runtime. Reaping an exited process does not clean its task
cgroup or kill its remaining ordinary processes/tools.

The existing `okou generate image-batch start` launches its worker through this
helper and returns after publishing PID state. Its log and completion files remain
the application boundary for `image-batch wait`. Failed startup publication stops
the opaque task and collects the owned child; failed native cleanup retains the
state directory and reports an error.

`guest-task-exec stop <handle>` is authenticated from the owning runtime/tools
domain. Any managed caller in the same operation may stop any task by handle,
including a sibling or its creator; callers from another operation cannot.
Handles are operation-owned identities, not subagent numbers or killable bare
PIDs. Stop fences only the target task's admission, waits for bounded pending
placement, sends graceful termination, then uses task-only `cgroup.kill` if
needed. It kills the runtime and its ordinary processes/tools, including detached
or reparented descendants, but never separately launched tasks. Success requires
an empty, recursively removed subtree. Failed cleanup remains closed/owned and
is never a successful stop. Unknown handles fail explicitly. Proven successful
cleanup retains an operation-local retirement record so repeated stop returns
success; a retired handle cannot address a replacement task.

Natural runtime exit, failed exec, crash and OOM do not implicitly stop its
ordinary processes/tools or separately launched tasks. Like a background curl
process, surviving work remains until explicit stop or outer operation teardown.
There is no runtime-exit task reaper, parent ownership, additional task manager
or completion drain. Admission retains a pidfd only across launcher placement,
not as a task lifetime owner. Operation teardown cancels and joins brokers before
its existing recursive cleanup empties and removes every task cgroup.

Task parent/tools aggregates use `memory.oom.group=0`; task runtime/tool leaves
use 1. Task runtime launch explicitly sets `oom_score_adj=1000`, including direct
main-runtime launches. Ordinary descendants and nested tasks retain tool priority;
managed shell tools also set 1000. Tasks receive no protected-memory floor or additional quota; the main
runtime's 384 MiB protection and inclusive workload limits are unchanged.
Nested task OOM paths remain evidence, never main agent-domain attribution.
Correlated kernel victims or reliable operation-local local kill counters can
prove a main-domain kill; the counters identify the domain, not a victim PID.
Incomplete kernel records alone never prove tool containment: current counters
must exclude main-domain kills and account for workload kills inside tools.
Placement does not move memory already charged to the starting tool.

When the native Codex app-server dies before a pending operation completes,
Guest preserves its naturally observed OS exit status before process-group
cleanup. The surviving Guest wrapper may still exit 1. Guest completion and
Runner resource attribution require both a consistent raw child SIGKILL
diagnostic and independent main-domain OOM proof for this nested-child case;
neither formatted error text nor aggregate workload counters suffice. The
wrapper's actual exit code remains unchanged. Explicit cancellation, deadline
and control failures remain authoritative, and normal numeric exit 137 is
distinct from an observed child signal 9.

For a naturally SIGKILLed CLI or Codex child, Guest combines the observed exit
with its existing trusted main-domain OOM capture before publishing the first
completion. Proven kills carry `guest_memory_oom_killed` in the public failure
reason. Runner's resource-diagnostic fallback emits the same token. For a
deferred Guest completion, Runner can fill in a proven agent OOM only when
Guest explicitly reported `unknown` and both exits have the same nonzero code.
Aggregate workload counters or an ordinary numeric exit 137 alone do not
establish this cause. Existing selected causes, initiated termination and heartbeat failures
retain precedence, and a successful run with a contained tool OOM stays successful.

When a failed control heartbeat wins termination, Guest reports
`heartbeat_failed` in its first completion and in the diagnostic used by
Runner fallback. Attempt details stay in the diagnostic. A recovered probe or
a heartbeat failure that loses to a terminal CLI result leaves that result intact.

When the stuck-tool watchdog terminates the CLI, Guest reports `tool_timeout`
in both completion paths. The diagnostic retains `stuck_tool_watchdog` and
the observed child exit. The Run exits with code 1. Only the Run execution
deadline maps to `execution_timeout` and exit 124.

The control heartbeat can also request a subscription usage read for the
personal account bound to the Run. The API grants at most one automatic
attempt per account every five minutes across Runs. Settings and CLI reads, including
manual refreshes, only return the stored snapshot. Claude Code and Codex send
`checkSubscriptionUsage: true` from the first heartbeat. Antigravity checks
quota at session startup, so the Guest waits until the second heartbeat to
request a check. Pi never requests one.

The API checks the account binding returned by the heartbeat update and
grants a read with `fetchSubscriptionUsage: true`. The Guest selects the
request using its launch framework. After a grant, the Guest omits the check
for five minutes even if the read fails. Heartbeats without a check skip the
account table. The API still enforces the shared interval across Runs.

The heartbeat loop owns a single background task for these reads. It sends
fixed HTTPS requests with placeholders through the host proxy, which injects
credentials and reports responses through the subscription usage webhook.
For a 429 with a Retry-After header, the proxy forwards the bounded header
without the error body. The API tracks that account deadline separately
from the one-hour cooldown for rejected credentials. A successful Codex
token rotation clears only the credential cooldown. Host reports can update
quota during a cooldown without shortening it. Each window stays visible
with its observation time until its reset. An account without a measurement
has unknown usage.

Codex sends parallel GETs to `/backend-api/wham/usage` and
`/backend-api/wham/rate-limit-reset-credits`. The second request has a
five-second deadline. The host reports the responses independently. The
API uses the first for quota and reset credit count and the second for the
earliest future expiry among available credits. A missing detail response
does not prevent an update to the count. Spending a reset credit clears
the stored measurements before and after the request, even if the outcome
is unknown. The account keeps its five-minute interval and any active
provider cooldown across both updates.
The whole read has an eight-second deadline, including both Antigravity
requests. All reads run in process. Failures leave the control heartbeat
result unchanged. Dropping the loop cancels the task.

The task protocol is a separate bounded version-one endpoint derived from the
existing canonical tool endpoint. Each task request/reply frame uses one overall
read deadline; partial input cannot renew the budget or hold the task broker
indefinitely. Runner and its bundled Guest share one deployment artifact, so
their internal task protocol needs no cross-version compatibility path. CLI
packages are selected separately; consumers require the task helper and active
operation and fail explicitly when unavailable, without unmanaged spawn or
protected-main-runtime fallback. Ordinary tools keep their separate placement
contract. The normal Guest inventory includes this helper in image/source
fingerprints. Real Guest behavior coverage uses ordinary Python/Bash processes and the packaged helper;
unit/fake-file tests do not prove native cgroup or sandbox-UID OOM behavior.

Guest-init mounts cgroup v2 with `favordynmods` before creating the containment
hierarchy. This guest-only policy reduces dynamic placement latency for CLI
children and managed tools. Linux documents a trade-off: fork/exit hot paths
can become more expensive. It does not change credentials, controller limits,
placement capabilities, or the CLI's before-exec migration boundary. See the
[kernel mount policy documentation](https://www.kernel.org/doc/html/latest/admin-guide/cgroup-v2.html#mounting).

The option is installed at boot, not toggled for individual runs or on the host.
Guest-init binary content participates in the rootfs hash and the derived
snapshot hash, so new artifacts build snapshots with this policy; draining old
sandboxes retain their existing mount. Mount failure remains fatal before guest
readiness. Reverting the policy requires a new image and sandbox lifetime, not
an inverse remount of a running guest.

## Ownership and Reuse

### Direct cgroup creation

Guest-control-server and managed host Firecracker launches share the
`process-launch` crate: explicit command inputs, private descriptors, one raw
clone3/exec implementation, error handshake, and exact-child wait ownership.
Guest identity lookup and operation policy remain in guest-control-server;
host delegation and vCPU weights remain in sandbox-firecracker.

Managed host launches await a process-wide asynchronous admission permit before
preparing the command and entering clone3. Dropping a launch future while it is
queued releases its resources without creating a child. One five-second host
launch budget covers admission, preparation and exec acknowledgement, with an
explicit deadline check before clone3. The parent releases admission after clone3
and signal-mask restoration. The host then awaits exec-pipe readiness without
blocking a runtime worker. Until acknowledgement, a pending owner kills and reaps
on cancellation, error or unwind before the caller releases its cgroup lease.
After acknowledgement, failed pidfd or pipe adoption also reaps before returning
or unwinding; only successful adoption transfers the child into Tokio ownership. Synchronous
preparation, clone and abnormal reap cannot be forcibly interrupted; this is not
a hard syscall-duration bound or a change to Runner callers that deliberately
drain work on cancellation.
Guest synchronous launches do not join this queue and retain their five-second
exec-handshake budget. Explicit unmanaged host/snapshot-creation modes also do not
join it and remain separate choices, never retries after managed launch failure.

Guest-control-server uses this launcher for typed storage and instruction operations,
ordinary Workload exec (including oversized storage fallback), and controlled
Agent startup. It prepares the operation hierarchy and resource policy, then
uses `clone3(CLONE_INTO_CGROUP)` to create the child in its target leaf:
`workload` for Workload, or `control` for Agent. It does not create an
uncontained child and migrate it afterward. The outer cgroup directory
descriptor remains private and close-on-exec; runtime/tool brokers retain
their separate authenticated, write-only placement capabilities.

The launcher prepares arguments, environment, credentials and descriptors in
the parent. Its copied child performs only the audited pre-exec setup, with
signals masked during that setup. Startup errors are reported through a
close-on-exec error pipe; a failed or timed-out handshake kills and reaps the
owned child before containment cleanup. Unsupported or denied syscalls fail
the launch instead of retrying without containment. Agent readiness observes
exit without reaping, so the terminal owner retains the PID through cleanup.

Managed Firecracker fresh boots and snapshot restores receive a private
directory descriptor for their weighted host Guest leaf. They are created in
that leaf instead of writing to `cgroup.procs` after fork. The shared launcher
preserves the owned process group, working directory, log pipes, null stdin,
and jailer-compatible soft/hard `RLIMIT_NOFILE=2048`.

The host enables the shared optional Tokio adapter. Normal direct-child waits
use pidfd readiness and exact-PID reaping without a dedicated waiting thread.
Cancelling a wait retains ownership; abnormal drop kills the owned group and
retains a reaper until the child is collected, including if spawning a cleanup
thread fails. The process monitor retains its pre-reap group cleanup and
termination acknowledgements, then releases the host cgroup lease. Explicitly
unmanaged local mode and snapshot generation use the standard backend; neither
is a retry after a managed launch failure. Guest-only builds do not enable the
Tokio adapter.

Direct placement requires cgroup v2 and Linux 5.7; the launcher's
`close_range(CLOSE_RANGE_CLOEXEC)` additionally requires Linux 5.11. The
committed guest kernel is 6.18.44. Fixed process-group-only helpers and explicit
local TestNoop backends still use standard process creation. Guest Agent's
internal CLI launcher and the managed tool's migrate-self/exec boundary are
unchanged. There is no persistent cgroup pool, resident launcher or cgroup
mount-policy change on the host; the guest mount policy is described above.

### Operation lifetime

All fixed helpers and workload operations hold operation guards. Agent
readiness keeps the exec operation, placement brokers, and containment owner
active, so reuse cannot quiesce or park during bootstrap. Reuse first fences
new operations, waits for active ownership to reach zero, and verifies that
the `vm0-exec` hierarchy is empty before parking. A terminal result does not
replace descendant cleanup: the operation's containment owner remains
responsible for graceful or forced cleanup and hierarchy removal.

Ordinary user cancellation stops admission of the next Agent preparation phase. An
accepted phase retains its guest operation until its result or existing deadline;
an accepted Agent start retains the process handle for controlled cancellation
and confirmed exit. The enclosing sandbox startup still settles required Home
mounting and ownership publication before finalization. Hard cancellation may
interrupt the accepted Agent preparation phase. A settled
pre-Agent cancellation may enter reuse preparation, but operation quiescence,
descendant cleanup and transport health must still be proved before parking.
Unfinished storage reconciliation retains tainted current and previous managed
paths, so the next Run reconciles them instead of treating requested versions as
already installed.

Output drains retain their 64 KiB read capacity but allocate the read buffer
uninitialized on the heap. This avoids faulting every page of a large stack
buffer when a short-lived helper emits little or no output. Only the bytes
initialized by a successful read are exposed to capture or streaming; output
limits, cancellation wakeups and terminal drain deadlines are unchanged.

Storage remains contained even though it has a typed entry point because its
download, extraction, cache, and filesystem work is user influenced. The DNS,
state, file, and fresh home-mount helpers use process groups at guest
root. Their typed handlers select fixed programs, validate bounded inputs before
containment selection, enforce deadlines, and own kill/reap. The home
mount accepts only the fixed paired layout and fixes its device, target, mount-info source, shell
helper, identity, output policy, and timeout; unlike storage, it cannot select
user-provided download or extraction work. That authority is not available
through generic exec APIs, and generic cleanup and storage operations retain
workload cgroups.

## Optional Codex Prefetch Start Failures

Codex model-catalog prefetch is best-effort only while the sandbox remains safe
for later work. A start deadline before the frame-write boundary, safe local
validation/admission failure, or explicit guest start rejection can skip the
prefetch on the same sandbox. An ordinary write failure is classified at the
serialized writer boundary, independently of the request deadline: a failed
`write_all` may have emitted a partial frame and poisons the connection.

Possible partial writes and start deadlines during/after writing stop further
workspace, storage, and Agent preparation on that sandbox. Fresh preparation
destroys it and may retry once with prefetch disabled, only after cleanup is
confirmed. This consumes the existing shared preparation retry budget; uncertain
cleanup or an already-consumed retry prevents another attempt.

Blank-pool runs inspect the same typed result before handing inputs to Agent
execution. An unusable blank drains its prepared storage, unregisters its proxy,
closes its network-log session and is destroyed before one fresh replacement
with prefetch disabled. The replacement keeps the run/sandbox identity and caller
budget ownership, acquires ordinary fresh pre-spawn admission, and cannot spend
another DNS, home image or prefetch retry. Run-scoped remote history work remains
owned across replacement and is drained on terminal failure or cancellation.
The retired blank's home lease is released without guest freeze or cache
publication; guest-log copying and session-ID discovery are also skipped on that
known-unusable connection. Cleanup uncertainty or cancellation suppresses creation.

Successful fresh and blank paths keep their existing prefetch deadline and guest
operations; already-prepared guest state is not restored twice. Exact reuse does
not prefetch or enter this replacement path. A direct Agent-lifecycle invocation
without the enclosing preparation owner still returns the typed start failure.
Recoverable unsafe-prefetch/retirement messages are informational; final failure
or uncertain cleanup remains a warning/error with unsuccessful telemetry.

Ordinary write failures retain `start_failed` prefetch telemetry; typed request
deadlines retain `start_timed_out`. The original write cause remains available
for diagnostics. Error text or an I/O timeout kind alone does not determine
whether this is a request deadline or whether the sandbox can be reused.

## Agent Start Timing

Required Agent bootstrap files are written in connector-context, user-environment,
then run-payload order through the existing bounded private-file operation.
`runner_required_private_files_write` measures this entire operation, including
serialization and oversized sequential/chunked fallback. It is not a transaction:
any failure prevents Agent start, but earlier entries may already have been written.
A fitting batch shares one 30-second guest-helper budget and one 60-second request
deadline; fallback retains the existing deadline per transmitted request.

The former `runner_connector_account_context_write` event is no longer emitted.
For historical comparisons, sum that old interval and the old
`runner_required_private_files_write` interval per run before aggregating. Do not
compare the old two-file interval alone against the new three-file interval or
infer independent per-file wall-clock durations from the batch.

API Run admission, execution-data preparation and dispatch precede Runner
acceptance. Runner acceptance completes after local resource checks and execution
input binding; activation and executor dispatch follow. The `runner_accepted_to_*`
intervals start at that acceptance-completion point, excluding receiver intake and
the checks before it. `api_to_spawn` and `api_to_agent_ready` keep the original API
start time and cover the complete path to their respective endpoints.

Pre-executor phase durations and bounded resource-selection outcomes use
`runner_pre_spawn_*`. These component measurements retain their own boundaries
within Runner acceptance and activation.

`runner_agent_start_process`, `runner_executor_start_to_spawn`,
`runner_accepted_to_spawn`, and `api_to_spawn` retain their process-launch boundary,
observed through `exec_started`. The historical `shell_started_at`, `shell_spawn`,
and `shell_spawn_us` field names and the `runner_agent_shell_spawn` series remain
for compatibility; they refer to controlled Agent launch even though no shell
is executed.

Agent readiness is recorded separately by `runner_agent_start_to_ready`,
`runner_executor_start_to_agent_ready`, `runner_accepted_to_agent_ready`, and
`api_to_agent_ready`. The bounded component series are
`runner_agent_containment_create`, `runner_agent_placement_broker_setup`,
`runner_agent_shell_spawn`, and `runner_agent_bootstrap_ready_wait`. The latter
measures the interval after controlled Agent launch until confirmed
runtime-descriptor adoption. Fresh pre-spawn admission remains held until the
ready event rather than process creation.

The manual production-path benchmark lives in
`crates/runner/tests/behavior/runner-behavior-agent-ready.sh`. It submits the
deterministic mock CLI through the same-metal runner and Guest Agent path, then
measures fresh sandbox, home-cache reuse, and exact sandbox reuse samples
under one service profile. It runs explicitly on a provisioned host reserved for
measurement; required per-PR CI does not assume uncontended optional home-cache
publication on a host shared by multiple PRs. The default is one sample per path,
using six local submissions without contention, including warmups and home-cache
eviction. Set `AGENT_READY_BENCHMARK_SAMPLES` (1..100) explicitly for repeated
measurements. The script retains bounded raw JSONL evidence and reports local
submission attempts, sample counts, failures, and observed min/nearest-rank
P50/max for process-launch (historically shell-named), ready, and component
timings. These observations have no performance-regression threshold; small
sample sets do not establish reliable tail latency.
