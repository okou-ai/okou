use std::future::Future;
use std::io;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use guest_contracts::home_mount::HOME_DRIVE_MOUNT_REQUEST_DEADLINE;
use guest_control_client::{
    ConnectionClosedAtAdmission, FencedExecError, FrameWriteObserver, GuestControlClient,
    GuestStateRestoreResult, GuestStorageManifestResult, HomeDriveMountResult,
    NormalOperationFence, NormalOperationFenceRejection, SupervisedExecControl,
    SupervisedExecRequest, SupervisedExecStartTiming,
};
use guest_control_proto::{ExecOutputPolicy, ExecProcessRole, ExecTimeoutPolicy};
use sandbox::{
    CopyFileOptions, CopyFileResult, DEFAULT_PROCESS_START_TIMEOUT, ExecRequest, ExecResult,
    GuestAgentProcessHandle, GuestAgentStartTiming, GuestProcessCancelHandle,
    GuestProcessControlHandle, GuestProcessHandle, GuestProcessWaiter, GuestStateRestoreRequest,
    ProcessControlFailureKind, ProcessControlGuestStatus, ProcessControlOutcome,
    ProcessControlWriteState, ProcessExit, ProcessOutputMode, Sandbox, SandboxConfig, SandboxError,
    SandboxFinalExecParkHandoff, SandboxFinalExecParkHandoffPoint, SandboxFinalExecParkObserver,
    SandboxFinalExecParkOutcome, SandboxFinalExecParkStage, SandboxFinalExecParkSubstage,
    SandboxFinalExecParkSubstageOutcome, SandboxFinalExecParkTransitionOutcome,
    SandboxIdleAdmission, SandboxIdleTransition, SandboxInvalidStateContext, SandboxOperation,
    SandboxOperationReason, SandboxParkNonReusableReason, SandboxParkOutcome, SandboxStartObserver,
    SandboxStartOutcome, SandboxStartStage, SandboxUnparkObserver, SandboxUnparkStage,
    SandboxUnparkStageOutcome, StartAgentProcessRequest, StartProcessRequest,
    StorageManifestRequest, WriteFileEntry, validate_exec_env_keys,
};
use tokio::io::AsyncRead;
use tokio::sync::{mpsc, watch};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

#[cfg(test)]
use crate::api::BalloonStatistics;
use crate::duration::duration_ms;
use nbd_cow::PooledNbdCowDevice;
#[cfg(test)]
use sandbox::SevereMemoryRetentionDiagnostics;

use crate::api::ApiClient;
use crate::balloon;
use crate::boot_config::{BootConfigInput, FirecrackerBootConfig};
use crate::config::{FirecrackerConfig, FirecrackerDeviceRateLimits};
use crate::control;
use crate::exec_operation_result::{
    captured_exec_result, exec_termination_from_vsock_termination, validate_exec_capture_timeout,
};
use crate::factory::InvariantConfig;
use crate::firecracker_process::spawn_firecracker;
use crate::guest_connection::{
    GuestConnectionTarget, abort_and_join_guest_connection, spawn_guest_connection,
};
use crate::guest_dns_failure_diagnostics::{
    GuestDnsFailureDiagnosticContext, capture_guest_dns_failure_diagnostics,
};
use crate::guest_operations::{GuestOperationStartError, GuestOperationStartGate};
use crate::host_cpu_cgroup::{GuestCpuCgroupLease, HostCpuCgroupManager};
use crate::leaked_resources::LeakedResources;
use crate::network::{NetnsInfo, NetnsLease};
use crate::park_coordinator::{
    CoordinatorState, DirtyReason, OperationStartRejection, ParkAttempt, ParkCoordinator,
    PrepareParkError, PrepareParkEvidence, RunControlBindError,
};
use crate::paths::{SandboxPaths, SockPaths};
use crate::process::{ChildExitNotifier, ProcessExitCompletion, kill_process_group};
use crate::process_log::{
    PROCESS_LOG_RECORD_MAX_BYTES, PROCESS_LOG_RECORD_TRUNCATED, ProcessLogRecord,
    read_process_log_records,
};
use crate::runtime_dirs::{prepare_private_runtime_vsock_dir, set_private_runtime_socket_mode};
use crate::snapshot_mount_namespace::{BindMount, SnapshotMountMode, build_command};

mod balloon_settle;
mod guest_connection_timing;
mod guest_readiness;
mod home_rebind;
mod park_attempt;
mod snapshot_restore;
mod state;
mod unpark_attempt;

#[cfg(test)]
use balloon_settle::{
    BALLOON_SETTLE_FAST_POLL_INTERVALS, BALLOON_SETTLE_INITIAL_TIMEOUT, BALLOON_SETTLE_MAX_TIMEOUT,
    BALLOON_SETTLE_PROGRESS_GRACE, BYTES_PER_MIB, BalloonProgressExtensionDecision,
    BalloonSettleSummary, FreshGuestMemorySnapshotResult, GUEST_MEMORY_SNAPSHOT_TIMEOUT,
    balloon_settle_tolerance_mib, fresh_guest_memory_snapshot_for_progress,
    wait_for_balloon_with_outcome,
};
use balloon_settle::{
    BalloonSettleResult, BalloonSettleWaitResult, terminal_guest_memory_snapshot,
    wait_for_balloon_with_optional_handoff,
};
use guest_readiness::{GuestReadinessError, wait_for_guest_readiness};
use snapshot_restore::{ensure_snapshot_drive_bind_target, load_snapshot_and_apply_rate_limits};
pub(crate) use state::SandboxState;
use state::{
    publish_process_state, publish_watch_state, state_publish_guard, transition_process_state,
    wait_for_backend_crash, wait_for_process_exit,
};

/// Timeout for graceful shutdown via vsock.
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(5);

/// Timeout for Firecracker API socket readiness after process spawn.
const API_READY_TIMEOUT: Duration = Duration::from_secs(5);

/// Short grace period for Firecracker stdout/stderr log readers after child exit.
const PROCESS_LOG_READER_DRAIN_TIMEOUT: Duration = Duration::from_millis(100);

/// Timeout for guest lifecycle acknowledgements during same-session park/unpark.
const GUEST_PARK_LIFECYCLE_TIMEOUT: Duration = Duration::from_secs(5);

/// Elevated-latency signal below the production-equivalent 750 ms bound.
const PROCESS_CONTROL_LATENCY_INFO_THRESHOLD: Duration = Duration::from_millis(250);
/// Firecracker-calibrated upper bound for process-control delivery under load.
const PROCESS_CONTROL_LATENCY_WARN_THRESHOLD: Duration = Duration::from_millis(750);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ProcessControlLatencyLevel {
    Info,
    Warn,
}

fn process_control_latency_level(elapsed: Duration) -> Option<ProcessControlLatencyLevel> {
    if elapsed >= PROCESS_CONTROL_LATENCY_WARN_THRESHOLD {
        Some(ProcessControlLatencyLevel::Warn)
    } else if elapsed >= PROCESS_CONTROL_LATENCY_INFO_THRESHOLD {
        Some(ProcessControlLatencyLevel::Info)
    } else {
        None
    }
}

fn process_control_outcome_label(outcome: &ProcessControlOutcome) -> &'static str {
    match outcome {
        ProcessControlOutcome::Delivered(_) => "delivered",
        ProcessControlOutcome::GuestStatus { status, .. } => match status {
            ProcessControlGuestStatus::Inactive => "guest_inactive",
            ProcessControlGuestStatus::NonceMismatch => "guest_nonce_mismatch",
            ProcessControlGuestStatus::Unsupported => "guest_unsupported",
            ProcessControlGuestStatus::Rejected => "guest_rejected",
            ProcessControlGuestStatus::SinkUnavailable => "guest_sink_unavailable",
            ProcessControlGuestStatus::SinkTimeout => "guest_sink_timeout",
            ProcessControlGuestStatus::QueueFull => "guest_queue_full",
            ProcessControlGuestStatus::SinkError => "guest_sink_error",
            ProcessControlGuestStatus::SinkClosed => "guest_sink_closed",
        },
        ProcessControlOutcome::GuestError(_) => "guest_error",
        ProcessControlOutcome::Failed {
            kind: ProcessControlFailureKind::Operation,
            ..
        } => "operation_failed",
        ProcessControlOutcome::Failed {
            kind: ProcessControlFailureKind::BackendCrashed,
            ..
        } => "backend_crashed",
    }
}

fn log_process_control_latency(
    elapsed: Duration,
    timeout: Duration,
    outcome: &ProcessControlOutcome,
) {
    let Some(level) = process_control_latency_level(elapsed) else {
        return;
    };
    let elapsed_ms = duration_ms(elapsed);
    let timeout_ms = duration_ms(timeout);
    let outcome = process_control_outcome_label(outcome);
    match level {
        ProcessControlLatencyLevel::Info => info!(
            elapsed_ms,
            timeout_ms, outcome, "process control latency elevated"
        ),
        ProcessControlLatencyLevel::Warn => warn!(
            elapsed_ms,
            timeout_ms, outcome, "process control latency exceeded calibrated bound"
        ),
    }
}

struct SandboxStartTiming<'a> {
    observer: Option<&'a mut dyn SandboxStartObserver>,
}

impl<'a> SandboxStartTiming<'a> {
    fn new(observer: Option<&'a mut dyn SandboxStartObserver>) -> Self {
        Self { observer }
    }

    fn record(&mut self, stage: SandboxStartStage, started: Instant, success: bool) {
        if let Some(observer) = self.observer.as_deref_mut() {
            observer.record_stage(stage, started.elapsed(), success);
        }
    }
}

impl SandboxStartObserver for SandboxStartTiming<'_> {
    fn record_stage(&mut self, stage: SandboxStartStage, duration: Duration, success: bool) {
        if let Some(observer) = self.observer.as_deref_mut() {
            observer.record_stage(stage, duration, success);
        }
    }

    fn record_dns_readiness_attempt(&mut self, attempt: sandbox::SandboxDnsReadinessAttempt) {
        if let Some(observer) = self.observer.as_deref_mut() {
            observer.record_dns_readiness_attempt(attempt);
        }
    }
}

struct SandboxFinalExecParkTiming<'a> {
    observer: Option<&'a mut dyn SandboxFinalExecParkObserver>,
}

impl<'a> SandboxFinalExecParkTiming<'a> {
    fn new(observer: Option<&'a mut dyn SandboxFinalExecParkObserver>) -> Self {
        Self { observer }
    }

    fn record(&mut self, stage: SandboxFinalExecParkStage, started: Instant, success: bool) {
        if let Some(observer) = self.observer.as_deref_mut() {
            observer.record_stage(stage, started.elapsed(), success);
        }
    }
}

struct SandboxFinalExecParkSubstageEvents<'a> {
    observer: Option<&'a mut dyn SandboxFinalExecParkObserver>,
}

impl<'a> SandboxFinalExecParkSubstageEvents<'a> {
    fn new(observer: Option<&'a mut dyn SandboxFinalExecParkObserver>) -> Self {
        Self { observer }
    }

    fn record(
        &mut self,
        substage: SandboxFinalExecParkSubstage,
        duration: Duration,
        success: bool,
        outcome: Option<SandboxFinalExecParkSubstageOutcome>,
    ) {
        if let Some(observer) = self.observer.as_deref_mut() {
            observer.record_substage(substage, duration, success, outcome);
        }
    }

    fn into_observer(self) -> Option<&'a mut dyn SandboxFinalExecParkObserver> {
        self.observer
    }
}

struct SnapshotLoadPaths {
    snapshot: String,
    memory: String,
}

pub(crate) fn build_fresh_boot_firecracker_config(
    invariant: &InvariantConfig,
    resources: &sandbox::ResourceLimits,
    kernel_path: String,
    cow_device_path: String,
    home_device_path: Option<String>,
    vsock_path: String,
    device_rate_limits: Option<&FirecrackerDeviceRateLimits>,
) -> sandbox::Result<FirecrackerBootConfig> {
    let config = FirecrackerBootConfig::new(BootConfigInput {
        invariant,
        vcpu_count: resources.cpu_count,
        memory_mb: resources.memory_mb,
        kernel_path,
        rootfs_path: cow_device_path,
        home_path: home_device_path,
        vsock_path,
    });
    match device_rate_limits {
        Some(rate_limits) => config
            .with_device_rate_limits(rate_limits)
            .map_err(|error| SandboxError::Start {
                message: format!("build drive rate limiter: {error}"),
            }),
        None => Ok(config),
    }
}

struct ProcessMonitorHandle {
    kill_tx: mpsc::Sender<control::ProcessTerminationRequest>,
    task: tokio::task::JoinHandle<()>,
    exit: ProcessExitCompletion,
}

impl ProcessMonitorHandle {
    fn kill(&self) {
        let _ = self
            .kill_tx
            .try_send(control::ProcessTerminationRequest::fire_and_forget());
    }

    fn termination_handle(
        &self,
        park_coordinator: ParkCoordinator,
    ) -> control::ProcessTerminationHandle {
        control::ProcessTerminationHandle::with_park_coordinator(
            self.kill_tx.clone(),
            park_coordinator,
        )
    }

    async fn wait(self) {
        let _ = self.task.await;
    }
}

#[derive(Default)]
struct SandboxRuntimeHandles {
    process: Option<ProcessMonitorHandle>,
    // Retained even when kill_process's consuming monitor wait is cancelled.
    process_exit: Option<ProcessExitCompletion>,
    control: Option<control::ControlServerHandle>,
}

impl SandboxRuntimeHandles {
    fn set_process(&mut self, process: ProcessMonitorHandle) {
        self.process_exit = Some(process.exit.clone());
        self.process = Some(process);
    }

    fn set_control(&mut self, control: control::ControlServerHandle) {
        self.control = Some(control);
    }

    fn process_termination_handle(
        &self,
        park_coordinator: ParkCoordinator,
    ) -> Option<control::ProcessTerminationHandle> {
        self.process
            .as_ref()
            .map(|process| process.termination_handle(park_coordinator))
    }

    async fn shutdown_services(&mut self) {
        if let Some(mut control) = self.control.take() {
            control.shutdown().await;
        }
    }

    async fn kill_process(&mut self) {
        if let Some(process) = self.process.take() {
            process.kill();
            process.wait().await;
        }
    }

    fn abort_for_drop(&mut self) {
        if let Some(mut control) = self.control.take() {
            control.abort();
        }
        if let Some(process) = self.process.take() {
            // Ask the monitor to kill the process group before it reaps the
            // child. This avoids signalling by a cached PID after the child
            // could have exited and been reused by the OS.
            process.kill();
        }
    }
}

enum TerminationMode {
    Graceful,
    Immediate,
}

#[derive(Clone, Copy)]
enum ProcessLogStream {
    Stdout,
    Stderr,
}

impl ProcessLogStream {
    fn name(self) -> &'static str {
        match self {
            Self::Stdout => "stdout",
            Self::Stderr => "stderr",
        }
    }

    fn log(self, id: &str, record: ProcessLogRecord<'_>) {
        match (self, record) {
            (Self::Stdout, ProcessLogRecord::Line(line)) => info!(id = %id, "{line}"),
            (Self::Stderr, ProcessLogRecord::Line(line)) => warn!(id = %id, "stderr: {line}"),
            (_, ProcessLogRecord::Truncated) => warn!(
                id = %id,
                stream = self.name(),
                limit_bytes = PROCESS_LOG_RECORD_MAX_BYTES,
                PROCESS_LOG_RECORD_TRUNCATED
            ),
        }
    }
}

struct ProcessLogReaders {
    stdout: Option<tokio::task::JoinHandle<()>>,
    stderr: Option<tokio::task::JoinHandle<()>>,
}

impl ProcessLogReaders {
    fn from_child(id: &str, child: &mut process_launch::asynchronous::Child) -> Self {
        Self {
            stdout: child
                .stdout
                .take()
                .map(|stdout| process_log_reader(id, ProcessLogStream::Stdout, stdout)),
            stderr: child
                .stderr
                .take()
                .map(|stderr| process_log_reader(id, ProcessLogStream::Stderr, stderr)),
        }
    }

    #[cfg(test)]
    fn new_for_test(
        stdout: Option<tokio::task::JoinHandle<()>>,
        stderr: Option<tokio::task::JoinHandle<()>>,
    ) -> Self {
        Self { stdout, stderr }
    }

    async fn drain_or_abort(mut self) {
        let stdout =
            drain_or_abort_process_log_reader(ProcessLogStream::Stdout, self.stdout.take());
        let stderr =
            drain_or_abort_process_log_reader(ProcessLogStream::Stderr, self.stderr.take());
        let _ = tokio::join!(stdout, stderr);
    }
}

fn process_log_reader<R>(
    id: &str,
    stream: ProcessLogStream,
    reader: R,
) -> tokio::task::JoinHandle<()>
where
    R: AsyncRead + Unpin + Send + 'static,
{
    let id = id.to_owned();
    tokio::spawn(async move {
        let _ = read_process_log_records(reader, |record| stream.log(&id, record)).await;
    })
}

async fn drain_or_abort_process_log_reader(
    stream: ProcessLogStream,
    handle: Option<tokio::task::JoinHandle<()>>,
) {
    let Some(mut handle) = handle else {
        return;
    };

    match tokio::time::timeout(PROCESS_LOG_READER_DRAIN_TIMEOUT, &mut handle).await {
        Ok(result) => log_process_log_reader_join(stream, result, false),
        Err(_) => {
            info!(
                stream = stream.name(),
                timeout_ms = PROCESS_LOG_READER_DRAIN_TIMEOUT.as_millis() as u64,
                "process log reader did not drain before timeout; aborting"
            );
            handle.abort();
            log_process_log_reader_join(stream, handle.await, true);
        }
    }
}

fn log_process_log_reader_join(
    stream: ProcessLogStream,
    result: Result<(), tokio::task::JoinError>,
    after_abort: bool,
) {
    if let Err(e) = result
        && !(after_abort && e.is_cancelled())
    {
        warn!(
            stream = stream.name(),
            error = %e,
            "process log reader task exited unexpectedly"
        );
    }
}

struct ProcessMonitorContext {
    state: Arc<AtomicU8>,
    state_publish_lock: Arc<Mutex<()>>,
    state_tx: watch::Sender<SandboxState>,
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    runtime_cancel: CancellationToken,
    guest_cpu_cgroup: Option<GuestCpuCgroupLease>,
}

enum ProcessMonitorExit {
    NaturalPreReap,
    Reaped(io::Result<std::process::ExitStatus>),
}

/// Firecracker-backed implementation of [`sandbox::Sandbox`].
///
/// A `FirecrackerSandbox` owns the host-side resources for one Firecracker
/// sandbox lifecycle, including the VM process once started. Callers normally
/// obtain instances through [`crate::FirecrackerRuntime`] and
/// [`sandbox::SandboxFactory::create`] rather than constructing this type
/// directly.
///
/// Use the [`sandbox::Sandbox`] trait methods for sandbox operations and release
/// instances through [`sandbox::SandboxFactory::destroy`]. `Drop` only provides
/// best-effort emergency leak cleanup if explicit destruction is missed; it is
/// not a substitute for successful factory destruction.
struct FirecrackerActivityReader {
    expected_run_id: String,
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    park_coordinator: ParkCoordinator,
    state: Arc<AtomicU8>,
}

#[async_trait]
impl sandbox::GuestActivityReader for FirecrackerActivityReader {
    async fn read_activity_snapshot(
        &self,
        runtime_dir: &str,
        timeout: Duration,
    ) -> io::Result<Vec<u8>> {
        if SandboxState::from_u8(self.state.load(Ordering::Acquire)) != SandboxState::Running
            || self.park_coordinator.state() != CoordinatorState::Open
            || self
                .park_coordinator
                .ensure_run_control_matches(&self.expected_run_id)
                .is_err()
        {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                "sandbox assignment is no longer active",
            ));
        }
        let guest = {
            let guard = self.guest.lock().await;
            guard.clone()
        };
        let Some(guest) = guest else {
            return Err(io::Error::new(
                io::ErrorKind::NotConnected,
                "guest control connection unavailable",
            ));
        };
        guest
            .run_activity_snapshot(&self.expected_run_id, runtime_dir, timeout)
            .await
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StartHomeMountPolicy {
    MountAtStart,
    DeferIfSnapshot,
}

pub struct FirecrackerSandbox {
    pub(crate) config: SandboxConfig,
    factory_config: FirecrackerConfig,
    /// Cached `config.id.to_string()`.
    pub(crate) id: String,
    /// Workspace paths (config, COW — persistent data).
    pub(crate) sandbox_paths: SandboxPaths,
    /// Runtime socket paths (api.sock, vsock).
    pub(crate) sock_paths: SockPaths,
    /// Pooled network namespace metadata plus cleanup ownership.
    pub(crate) network: SandboxNetwork,
    /// NBD COW device (torn down on destroy).
    pub(crate) cow_device: Option<PooledNbdCowDevice>,
    /// Firecracker-local device rate limiters for this sandbox lifecycle.
    device_rate_limits: Option<FirecrackerDeviceRateLimits>,
    /// Per-sandbox runtime task handles.
    runtime: SandboxRuntimeHandles,
    /// Process-group leader PID for the spawned Firecracker wrapper.
    /// Captured at spawn time for cleanup and best-effort host-side OOM
    /// correlation.
    process_group_pid: Option<u32>,
    /// Lifecycle state, shared with the process monitor for crash detection.
    state: Arc<AtomicU8>,
    /// Serializes updates to `state` and `state_tx` so the durable watch state
    /// cannot be overwritten by an older lifecycle transition after the process
    /// monitor publishes a terminal state.
    state_publish_lock: Arc<Mutex<()>>,
    /// Durable lifecycle state stream. Unlike `Notify`, late subscribers see
    /// the latest value, which keeps crash/startup-exit classification
    /// deterministic after the process monitor has already observed exit.
    state_tx: watch::Sender<SandboxState>,
    /// Guest control connection, shared with the process monitor so it can
    /// drop the connection immediately when the process exits unexpectedly.
    /// Wrapped in `Arc` so operations can clone the handle and release the
    /// mutex immediately, allowing concurrent vsock operations.
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    /// Host-side park coordinator for same-session idle park safety.
    park_coordinator: ParkCoordinator,
    /// Sender for leaked resource cleanup. When Drop fires without prior
    /// `factory.destroy()`, pool resources are sent here for async cleanup.
    leak_tx: Option<tokio::sync::mpsc::UnboundedSender<LeakedResources>>,
    delete_workspace_on_leak_cleanup: bool,
    /// Set to `true` by `factory.destroy()` to suppress Drop-based leak recovery.
    pub(crate) destroyed: bool,
    /// Tracks whether the sandbox has completed the park transition into the
    /// idle/parked lifecycle state. A successful park pauses vCPUs, but this
    /// flag does not prove that a large VM's balloon reached its target:
    /// reclaim may be partial, skipped, or interrupted by an exact-successor
    /// handoff. The separate `park_outcome` records reuse eligibility, so a
    /// sandbox can be parked but non-reusable after severe memory retention.
    /// Set by `park()` after the pause succeeds and cleared by a completed
    /// `unpark()`. Used to make both methods idempotent, to let `unpark()` know
    /// whether it should resume vCPUs, and to let `stop()`
    /// skip vsock graceful shutdown (a paused guest cannot respond).
    is_parked: bool,
    /// Eligibility returned by the completed park that set `is_parked`.
    /// Retained so an idempotent repeated park cannot upgrade a non-reusable
    /// sandbox to reusable. Reusable also proves unpark needs no balloon work.
    park_outcome: Option<SandboxParkOutcome>,
    /// Host-side normal-operation fence held while this sandbox is parked.
    park_fence: Option<NormalOperationFence>,
    /// Original operation fence and actual physical pause survive borrowed park.
    park_attempt: Option<park_attempt::Attempt<NormalOperationFence>>,
    /// Accepted readiness producers survive cancellation of borrowed unpark.
    unpark_attempt: Option<unpark_attempt::Attempt>,
    /// True only when a snapshot-restored blank started with `/home/user`
    /// intentionally left unmounted (snapshots detach `/home/user` before pause).
    /// Cleared fail-safe before any mount or Home replacement so fresh-boot and
    /// already-mounted VMs always unmount before `PATCH /drives/home`.
    pub(super) home_mount_deferred: AtomicBool,
    /// Only terminal data operations may use a positively joined cancelled attempt.
    terminal_unpark: Option<uuid::Uuid>,
    guest_rpc_endpoint: Option<crate::guest_rpc::GuestRpcEndpoint>,
    browser_cdp_endpoint: crate::guest_rpc::LazyBrowserCdpSlot,
    runtime_cancel: CancellationToken,
    /// Optional managed host CPU placement for the Firecracker process.
    host_cpu_cgroup: Option<Arc<HostCpuCgroupManager>>,
    snapshot_memory: Option<crate::snapshot_memory::SnapshotMemoryHandle>,
    #[cfg(feature = "test-support")]
    pub(crate) preparation_checkpoint: Option<crate::GuestPreparationCheckpoint>,
}

pub(crate) struct FirecrackerSandboxInit {
    pub(crate) config: SandboxConfig,
    pub(crate) factory_config: FirecrackerConfig,
    pub(crate) sandbox_paths: SandboxPaths,
    pub(crate) sock_paths: SockPaths,
    pub(crate) network: NetnsLease,
    pub(crate) cow_device: PooledNbdCowDevice,
    pub(crate) device_rate_limits: Option<FirecrackerDeviceRateLimits>,
    pub(crate) leak_tx: Option<tokio::sync::mpsc::UnboundedSender<LeakedResources>>,
    pub(crate) host_cpu_cgroup: Option<Arc<HostCpuCgroupManager>>,
    pub(crate) snapshot_memory: Option<crate::snapshot_memory::SnapshotMemoryHandle>,
}

pub(crate) struct SandboxNetwork {
    info: NetnsInfo,
    lease: Option<NetnsLease>,
}

impl SandboxNetwork {
    fn from_lease(lease: NetnsLease) -> Self {
        Self {
            info: lease.info().clone(),
            lease: Some(lease),
        }
    }

    fn name(&self) -> &str {
        self.info.name()
    }

    fn peer_ip(&self) -> &str {
        self.info.peer_ip()
    }

    fn host_device(&self) -> &str {
        self.info.host_device()
    }

    fn mark_non_reusable(&mut self) -> sandbox::Result<()> {
        let lease = self.lease.as_mut().ok_or_else(|| SandboxError::Start {
            message: "network lease missing while marking attachment non-reusable".into(),
        })?;
        lease.mark_non_reusable();
        Ok(())
    }

    fn mark_reusable(&mut self) -> sandbox::Result<()> {
        let lease = self.lease.as_mut().ok_or_else(|| SandboxError::Start {
            message: "network lease missing while marking attachment reusable".into(),
        })?;
        lease.mark_reusable();
        Ok(())
    }

    pub(crate) fn lease_mut(&mut self) -> &mut Option<NetnsLease> {
        &mut self.lease
    }

    pub(crate) fn take_lease(&mut self) -> Option<NetnsLease> {
        self.lease.take()
    }

    pub(crate) fn has_lease(&self) -> bool {
        self.lease.is_some()
    }
}

struct ProcessStartContractRequest<'a> {
    command: &'a str,
    timeout_ms: u32,
    timeout_is_expected: bool,
    start_timeout: Duration,
    env: &'a [(&'a str, &'a str)],
    sudo: bool,
    output: ProcessOutputMode,
    label: &'a str,
}

impl FirecrackerSandbox {
    pub(crate) fn new(init: FirecrackerSandboxInit) -> Self {
        let FirecrackerSandboxInit {
            config,
            factory_config,
            sandbox_paths,
            sock_paths,
            network,
            cow_device,
            device_rate_limits,
            leak_tx,
            host_cpu_cgroup,
            snapshot_memory,
        } = init;
        let id = config.id.to_string();
        Self {
            config,
            factory_config,
            id,
            sandbox_paths,
            sock_paths,
            network: SandboxNetwork::from_lease(network),
            cow_device: Some(cow_device),
            device_rate_limits,
            runtime: SandboxRuntimeHandles::default(),
            process_group_pid: None,
            snapshot_memory,
            state: Arc::new(AtomicU8::new(SandboxState::Created as u8)),
            state_publish_lock: Arc::new(Mutex::new(())),
            state_tx: watch::channel(SandboxState::Created).0,
            guest: Arc::new(tokio::sync::Mutex::new(None::<Arc<GuestControlClient>>)),
            park_coordinator: ParkCoordinator::new(),
            leak_tx,
            delete_workspace_on_leak_cleanup: true,
            destroyed: false,
            is_parked: false,
            park_outcome: None,
            park_fence: None,
            park_attempt: None,
            unpark_attempt: None,
            home_mount_deferred: AtomicBool::new(false),
            terminal_unpark: None,
            guest_rpc_endpoint: None,
            browser_cdp_endpoint: crate::guest_rpc::LazyBrowserCdpSlot::default(),
            runtime_cancel: CancellationToken::new(),
            host_cpu_cgroup,
            #[cfg(feature = "test-support")]
            preparation_checkpoint: None,
        }
    }

    pub(crate) fn cow_device(&self) -> sandbox::Result<&PooledNbdCowDevice> {
        self.cow_device.as_ref().ok_or_else(|| SandboxError::Start {
            message: "COW device missing before sandbox start".into(),
        })
    }

    pub(crate) fn preserve_workspace_on_leak_cleanup(&mut self) {
        self.delete_workspace_on_leak_cleanup = false;
    }

    pub(crate) async fn terminate_process_for_cleanup(&mut self) -> bool {
        if self.join_retained_park().await.is_err() {
            return false;
        }
        if self.join_retained_unpark().await.is_err() {
            return false;
        }
        // A cancelled stop may leave Stopping with a live monitor. Cleanup
        // must still request termination when the public kill transition skips it.
        self.runtime.kill_process().await;
        self.process_exit_confirmed().await
    }

    async fn process_exit_confirmed(&self) -> bool {
        match &self.runtime.process_exit {
            Some(exit) => exit.confirmed().await,
            None => true, // No process was launched.
        }
    }

    pub(crate) fn allow_workspace_delete_on_leak_cleanup(&mut self) {
        self.delete_workspace_on_leak_cleanup = true;
    }

    fn current_state(&self) -> SandboxState {
        SandboxState::from_u8(self.state.load(Ordering::Acquire))
    }

    fn not_running_error(&self, operation: SandboxOperation) -> SandboxError {
        Self::operation_unavailable_error(operation, self.current_state())
    }

    fn operation_unavailable_error(
        operation: SandboxOperation,
        state: SandboxState,
    ) -> SandboxError {
        if state == SandboxState::Crashed {
            return Self::backend_crashed_error(operation);
        }

        SandboxError::InvalidState {
            context: SandboxInvalidStateContext::Operation(operation),
            state: state.to_string(),
            message: "sandbox not running".into(),
        }
    }

    fn backend_crashed_error(operation: SandboxOperation) -> SandboxError {
        SandboxError::Operation {
            operation,
            reason: SandboxOperationReason::BackendCrashed,
            message: "firecracker process crashed".into(),
        }
    }

    fn operation_error(
        operation: SandboxOperation,
        error: io::Error,
        backend_crashed: bool,
    ) -> SandboxError {
        if let Some(write) = error
            .get_ref()
            .and_then(|source| source.downcast_ref::<guest_control_client::RequestWriteError>())
        {
            let stage = match write.stage() {
                guest_control_client::RequestWriteStage::BeforeFrameWrite => {
                    if backend_crashed {
                        return Self::backend_crashed_error(operation);
                    }
                    sandbox::SandboxOperationWriteStage::BeforeFrameWrite
                }
                guest_control_client::RequestWriteStage::FrameWrite => {
                    sandbox::SandboxOperationWriteStage::FrameWrite
                }
            };
            // A coincident backend crash must not hide a possibly partial frame.
            return SandboxError::OperationWrite {
                operation,
                stage,
                source: error,
            };
        }
        if backend_crashed {
            return Self::backend_crashed_error(operation);
        }
        if let Some(timeout) = error
            .get_ref()
            .and_then(|source| source.downcast_ref::<guest_control_client::RequestTimeoutError>())
        {
            let stage = match timeout.stage() {
                guest_control_client::RequestTimeoutStage::BeforeFrameWrite => {
                    sandbox::SandboxOperationTimeoutStage::BeforeFrameWrite
                }
                guest_control_client::RequestTimeoutStage::FrameWrite => {
                    sandbox::SandboxOperationTimeoutStage::FrameWrite
                }
                guest_control_client::RequestTimeoutStage::AwaitingTerminalResponse => {
                    sandbox::SandboxOperationTimeoutStage::AwaitingTerminalResponse
                }
            };
            return SandboxError::OperationTimeout {
                operation,
                stage,
                timeout_ms: u64::try_from(timeout.timeout().as_millis()).unwrap_or(u64::MAX),
            };
        }
        let admission_rejection = error.get_ref().and_then(|source| {
            source.downcast_ref::<guest_control_client::NormalOperationRejection>()
        });
        let reason = if matches!(
            admission_rejection,
            Some(
                guest_control_client::NormalOperationRejection::NotParkable
                    | guest_control_client::NormalOperationRejection::Closed
            )
        ) {
            SandboxOperationReason::GuestConnectionUnavailable
        } else if error.kind() == io::ErrorKind::TimedOut {
            SandboxOperationReason::Timeout
        } else {
            SandboxOperationReason::Guest
        };
        SandboxError::Operation {
            operation,
            reason,
            message: error.to_string(),
        }
    }

    fn operation_gate_closed_error(
        operation: SandboxOperation,
        state: crate::park_coordinator::CoordinatorState,
    ) -> SandboxError {
        SandboxError::InvalidState {
            context: SandboxInvalidStateContext::Operation(operation),
            state: format!("{state:?}"),
            message: "sandbox operation gate closed".into(),
        }
    }

    fn operation_start_error(
        &self,
        operation: SandboxOperation,
        error: GuestOperationStartError,
    ) -> SandboxError {
        match error {
            GuestOperationStartError::BackendCrashed => Self::backend_crashed_error(operation),
            GuestOperationStartError::NotRunning { state } => {
                Self::operation_unavailable_error(operation, state)
            }
            GuestOperationStartError::NoGuest => self.not_running_error(operation),
            GuestOperationStartError::GateClosed { state } => {
                Self::operation_gate_closed_error(operation, state)
            }
        }
    }

    fn has_backend_crashed(&self) -> bool {
        self.current_state() == SandboxState::Crashed
    }

    fn publish_state(&self, state: SandboxState) {
        publish_process_state(&self.state, &self.state_publish_lock, &self.state_tx, state);
    }

    fn guest_operation_start_gate(&self) -> GuestOperationStartGate {
        let gate =
            GuestOperationStartGate::new(Arc::clone(&self.guest), self.park_coordinator.clone());
        match self.terminal_unpark {
            Some(attempt) => gate.for_terminal_unpark(attempt),
            None => gate,
        }
    }

    async fn begin_guest_operation(
        &self,
        operation: SandboxOperation,
    ) -> sandbox::Result<Arc<GuestControlClient>> {
        self.guest_operation_start_gate()
            .begin_sandbox_operation(|| self.current_state())
            .await
            .map_err(|error| self.operation_start_error(operation, error))
    }

    async fn apply_storage_manifest_observed(
        &self,
        request: &StorageManifestRequest<'_>,
        mut timing: Option<&mut sandbox::StorageManifestTiming>,
    ) -> sandbox::Result<ExecResult> {
        let operation = SandboxOperation::Exec;
        let timeout_ms = request.timeout_ms();
        let admission_started = timing.as_ref().map(|_| Instant::now());
        self.run_bounded_guest_operation(operation, |guest| async move {
            if let (Some(timing), Some(started)) = (timing.as_deref_mut(), admission_started) {
                timing.admission = Some(started.elapsed());
            }
            validate_exec_capture_timeout(timeout_ms)?;
            let timeout = Duration::from_millis(u64::from(timeout_ms) + 5_000);
            let result = if let Some(timing) = timing.as_deref_mut() {
                guest
                    .guest_storage_manifest_with_timing(
                        request.payload,
                        request.run_id,
                        request.runtime_dir,
                        timeout_ms,
                        timeout,
                        &mut timing.request,
                    )
                    .await
            } else {
                guest
                    .guest_storage_manifest(
                        request.payload,
                        request.run_id,
                        request.runtime_dir,
                        timeout_ms,
                        timeout,
                    )
                    .await
            };
            result.map(|result| {
                let log_started = timing.as_ref().map(|_| Instant::now());
                result.log_resources(&self.id);
                if let (Some(timing), Some(started)) = (timing, log_started) {
                    timing.resource_log = Some(started.elapsed());
                }
                storage_manifest_exec_result(result)
            })
        })
        .await
    }

    async fn apply_storage_manifest_gated_pipeline_observed(
        &self,
        requests: &[StorageManifestRequest<'_>],
        gate: Option<sandbox::StorageManifestPipelineGate>,
        timings: &mut [sandbox::StorageManifestTiming],
    ) -> sandbox::StorageManifestGatedPipelineResult {
        for timing in timings.iter_mut() {
            *timing = sandbox::StorageManifestTiming::default();
        }
        let gate_batch_index = gate.as_ref().map(|active_gate| active_gate.batch_index);
        if requests.is_empty() && gate_batch_index.is_none() {
            return sandbox::StorageManifestGatedPipelineResult {
                outcomes: Vec::new(),
                continuation: sandbox::StorageManifestPipelineContinuation::Completed,
            };
        }
        let operation = SandboxOperation::Exec;
        let pipeline_started = Instant::now();
        let mut request_timings =
            vec![sandbox::StorageManifestRequestTiming::default(); requests.len()];
        let mut admission: Option<Duration> = None;
        let pipeline_result = self
            .run_bounded_guest_operation_with_validation(
                operation,
                Some(&mut admission),
                || {
                    if let Some(batch_index) = gate_batch_index
                        && (batch_index == 0 || batch_index >= requests.len())
                    {
                        return Err(SandboxError::Operation {
                            operation,
                            reason: SandboxOperationReason::Other,
                            message: format!(
                                "invalid storage manifest pipeline gate index {batch_index} for {} batches",
                                requests.len()
                            ),
                        });
                    }
                    for request in requests {
                        validate_exec_capture_timeout(request.timeout_ms())
                            .map_err(|error| Self::operation_error(operation, error, false))?;
                    }
                    Ok(())
                },
                |guest| {
                    let request_timings = &mut request_timings;
                    async move {
                        let pipeline_requests: Vec<_> = requests
                            .iter()
                            .map(|request| {
                                let timeout_ms = request.timeout_ms();
                                guest_control_client::GuestStorageManifestPipelineRequest {
                                    payload: request.payload,
                                    run_id: request.run_id,
                                    runtime_dir: request.runtime_dir,
                                    process_timeout_ms: timeout_ms,
                                    request_timeout: Duration::from_millis(
                                        u64::from(timeout_ms) + 5_000,
                                    ),
                                    allow_concurrent_with_predecessor: request
                                        .allow_concurrent_with_predecessor,
                                }
                            })
                            .collect();
                        Ok(guest
                            .guest_storage_manifest_pipeline_with_gate(
                                &pipeline_requests,
                                gate,
                                request_timings,
                            )
                            .await)
                    }
                },
            )
            .await;

        if let Some(first_timing) = timings.first_mut() {
            first_timing.admission = admission;
        }

        let raw_result = match pipeline_result {
            Ok(result) => result,
            Err(error) => {
                return sandbox::StorageManifestGatedPipelineResult {
                    outcomes: vec![sandbox::StorageManifestPipelineOutcome {
                        result: Err(error),
                        duration: pipeline_started.elapsed(),
                    }],
                    continuation: sandbox::StorageManifestPipelineContinuation::Completed,
                };
            }
        };

        let mut outcomes = Vec::with_capacity(raw_result.outcomes.len());
        for (idx, raw) in raw_result.outcomes.into_iter().enumerate() {
            if let (Some(timing), Some(req_timing)) =
                (timings.get_mut(idx), request_timings.get(idx))
            {
                timing.request = *req_timing;
            }
            let result = match raw.result {
                Ok(result) => {
                    let log_started = timings.get(idx).map(|_| Instant::now());
                    result.log_resources(&self.id);
                    if let (Some(timing), Some(started)) = (timings.get_mut(idx), log_started) {
                        timing.resource_log = Some(started.elapsed());
                    }
                    Ok(storage_manifest_exec_result(result))
                }
                Err(error) => {
                    let backend_crashed = self.has_backend_crashed();
                    Err(Self::operation_error(operation, error, backend_crashed))
                }
            };
            outcomes.push(sandbox::StorageManifestPipelineOutcome {
                result,
                duration: raw.duration,
            });
        }
        sandbox::StorageManifestGatedPipelineResult {
            outcomes,
            continuation: raw_result.continuation,
        }
    }

    async fn write_files_observed(
        &self,
        files: &[WriteFileEntry<'_>],
        timing: Option<&mut sandbox::FileWriteTiming>,
    ) -> sandbox::Result<()> {
        let files = files
            .iter()
            .map(|file| guest_control_client::WriteFileEntry {
                path: file.path,
                content: file.content,
            })
            .collect::<Vec<_>>();
        let (admission, request) = match timing {
            Some(timing) => (Some(&mut timing.admission), Some(&mut timing.request)),
            None => (None, None),
        };
        self.run_bounded_guest_operation_with_validation(
            SandboxOperation::WriteFile,
            admission,
            || Ok(()),
            |guest| async move {
                match request {
                    Some(timing) => guest.write_files_with_timing(&files, timing).await,
                    None => guest.write_files(&files).await,
                }
            },
        )
        .await
    }

    async fn run_bounded_guest_operation<T, Fut>(
        &self,
        operation: SandboxOperation,
        call: impl FnOnce(Arc<GuestControlClient>) -> Fut,
    ) -> sandbox::Result<T>
    where
        Fut: Future<Output = io::Result<T>>,
    {
        self.run_bounded_guest_operation_with_validation(operation, None, || Ok(()), call)
            .await
    }

    async fn run_bounded_guest_operation_with_validation<T, Fut>(
        &self,
        operation: SandboxOperation,
        admission: Option<&mut Option<Duration>>,
        validate: impl FnOnce() -> sandbox::Result<()>,
        call: impl FnOnce(Arc<GuestControlClient>) -> Fut,
    ) -> sandbox::Result<T>
    where
        Fut: Future<Output = io::Result<T>>,
    {
        enum GuestCallOutcome<T> {
            Returned(io::Result<T>),
            BackendCrashed,
        }

        let admission_started = admission.as_ref().map(|_| Instant::now());
        let admitted = self.begin_guest_operation(operation).await;
        if let (Some(admission), Some(started)) = (admission, admission_started) {
            *admission = Some(started.elapsed());
        }
        let vsock = admitted?;
        validate()?;

        let outcome = tokio::select! {
            result = call(Arc::clone(&vsock)) => {
                GuestCallOutcome::Returned(result)
            }
            () = wait_for_backend_crash(self.state_tx.subscribe()) => {
                GuestCallOutcome::BackendCrashed
            }
        };

        match outcome {
            GuestCallOutcome::Returned(Ok(value)) => Ok(value),
            GuestCallOutcome::Returned(Err(error)) => {
                let backend_crashed = self.has_backend_crashed();
                self.log_private_write_timeout_diagnostic(&vsock, &error)
                    .await;
                Err(Self::operation_error(operation, error, backend_crashed))
            }
            GuestCallOutcome::BackendCrashed => Err(Self::backend_crashed_error(operation)),
        }
    }

    async fn log_private_write_timeout_diagnostic(
        &self,
        guest: &GuestControlClient,
        error: &io::Error,
    ) {
        let Some(sequence) = error
            .get_ref()
            .and_then(|source| source.downcast_ref::<guest_control_client::RequestTimeoutError>())
            .and_then(guest_control_client::RequestTimeoutError::private_write_sequence)
        else {
            return;
        };
        // The write has already expired and normal operations remain fenced.
        // This independent, read-only control probe must never replace the
        // initiating error or extend the write's original 60-second budget.
        match guest.file_write_status(Duration::from_secs(1)).await {
            Ok(status) => warn!(
                id = %self.id,
                write_sequence = sequence,
                observed_write_sequence = status.sequence,
                guest_write_stage = status.stage.label(),
                diagnostic_outcome = if status.sequence == sequence { "matched" } else { "different_request" },
                "private file-write timeout guest diagnostic"
            ),
            Err(diagnostic_error) => warn!(
                id = %self.id,
                write_sequence = sequence,
                diagnostic_outcome = "unavailable",
                diagnostic_error_kind = ?diagnostic_error.kind(),
                "private file-write timeout guest diagnostic"
            ),
        }
    }

    fn current_state_from(state: &AtomicU8) -> SandboxState {
        SandboxState::from_u8(state.load(Ordering::Acquire))
    }

    fn begin_process_control(
        coordinator: &ParkCoordinator,
        current_state: impl Fn() -> SandboxState,
    ) -> Result<(), GuestOperationStartError> {
        match current_state() {
            SandboxState::Running => {}
            SandboxState::Crashed => return Err(GuestOperationStartError::BackendCrashed),
            state => return Err(GuestOperationStartError::NotRunning { state }),
        }

        coordinator
            .ensure_operation_start_allowed()
            .map_err(|error| match error {
                OperationStartRejection::GateClosed { state } => {
                    GuestOperationStartError::GateClosed { state }
                }
            })?;

        match current_state() {
            SandboxState::Running => {}
            SandboxState::Crashed => return Err(GuestOperationStartError::BackendCrashed),
            state => return Err(GuestOperationStartError::NotRunning { state }),
        }

        Ok(())
    }

    fn operation_start_io_error(
        operation: SandboxOperation,
        error: GuestOperationStartError,
        current_state: SandboxState,
    ) -> io::Error {
        let error = match error {
            GuestOperationStartError::BackendCrashed => Self::backend_crashed_error(operation),
            GuestOperationStartError::NotRunning { state } => {
                Self::operation_unavailable_error(operation, state)
            }
            GuestOperationStartError::NoGuest => {
                Self::operation_unavailable_error(operation, current_state)
            }
            GuestOperationStartError::GateClosed { state } => {
                Self::operation_gate_closed_error(operation, state)
            }
        };
        io::Error::other(error)
    }

    fn process_control_write_state(write_started: &AtomicBool) -> ProcessControlWriteState {
        if write_started.load(Ordering::Acquire) {
            ProcessControlWriteState::PossiblyWritten
        } else {
            ProcessControlWriteState::NotWritten
        }
    }

    fn process_control_failure(
        kind: ProcessControlFailureKind,
        write_started: &AtomicBool,
        error: io::Error,
    ) -> ProcessControlOutcome {
        ProcessControlOutcome::Failed {
            kind,
            write_state: Self::process_control_write_state(write_started),
            error,
        }
    }

    async fn exec_process_control(
        coordinator: ParkCoordinator,
        state: Arc<AtomicU8>,
        state_rx: watch::Receiver<SandboxState>,
        control: guest_control_client::ExecControlHandle,
        message_id: String,
        payload: Vec<u8>,
        timeout: Duration,
    ) -> ProcessControlOutcome {
        enum ControlOutcome {
            Returned(io::Result<guest_control_client::ExecControlOutcome>),
            BackendCrashed,
        }

        let started = Instant::now();
        let operation = SandboxOperation::ProcessControl;
        let write_started = Arc::new(AtomicBool::new(false));
        if let Err(error) =
            Self::begin_process_control(&coordinator, || Self::current_state_from(&state))
        {
            let kind = if matches!(&error, GuestOperationStartError::BackendCrashed) {
                ProcessControlFailureKind::BackendCrashed
            } else {
                ProcessControlFailureKind::Operation
            };
            let outcome = Self::process_control_failure(
                kind,
                &write_started,
                Self::operation_start_io_error(operation, error, Self::current_state_from(&state)),
            );
            log_process_control_latency(started.elapsed(), timeout, &outcome);
            return outcome;
        }

        let write_observer = FrameWriteObserver::new({
            let write_started = Arc::clone(&write_started);
            move || {
                write_started.store(true, Ordering::Release);
                Ok(())
            }
        });

        let outcome = tokio::select! {
            result = control.control_owned_with_write_observer(
                message_id,
                payload,
                timeout,
                write_observer,
            ) => ControlOutcome::Returned(result),
            () = wait_for_backend_crash(state_rx) => ControlOutcome::BackendCrashed,
        };

        let outcome = match outcome {
            ControlOutcome::Returned(Ok(reply)) => ProcessControlOutcome::try_from(reply)
                .unwrap_or_else(|error| {
                    Self::process_control_failure(
                        ProcessControlFailureKind::Operation,
                        &write_started,
                        error,
                    )
                }),
            ControlOutcome::Returned(Err(error)) => {
                if Self::current_state_from(&state) == SandboxState::Crashed {
                    Self::process_control_failure(
                        ProcessControlFailureKind::BackendCrashed,
                        &write_started,
                        io::Error::other(Self::backend_crashed_error(operation)),
                    )
                } else {
                    Self::process_control_failure(
                        ProcessControlFailureKind::Operation,
                        &write_started,
                        error,
                    )
                }
            }
            ControlOutcome::BackendCrashed => Self::process_control_failure(
                ProcessControlFailureKind::BackendCrashed,
                &write_started,
                io::Error::other(Self::backend_crashed_error(operation)),
            ),
        };
        log_process_control_latency(started.elapsed(), timeout, &outcome);
        outcome
    }

    /// Atomically transition between states using CAS. Returns `true` if the
    /// transition succeeded, `false` if the current state did not match `from`.
    fn transition(&self, from: SandboxState, to: SandboxState) -> bool {
        transition_process_state(
            &self.state,
            &self.state_publish_lock,
            &self.state_tx,
            from,
            to,
        )
    }

    /// Build the Firecracker JSON configuration for fresh boot.
    fn build_config(&self) -> sandbox::Result<FirecrackerBootConfig> {
        let invariant = InvariantConfig::new();
        let kernel_path = self.factory_config.kernel_path.display().to_string();
        let cow_device_path = self.cow_device()?.device_path().display().to_string();
        let home_device_path = self
            .config
            .home_drive
            .as_ref()
            .map(|_| self.sandbox_paths.home_image().display().to_string());
        let vsock_path = self.sock_paths.vsock().display().to_string();

        build_fresh_boot_firecracker_config(
            &invariant,
            &self.config.resources,
            kernel_path,
            cow_device_path,
            home_device_path,
            vsock_path,
            self.device_rate_limits.as_ref(),
        )
    }

    /// Spawn a prepared Firecracker command and adopt it into the sandbox runtime.
    ///
    /// Callers retain boot-mode-specific command arguments. Once spawning succeeds,
    /// this method installs runtime ownership before any later fallible operation;
    /// [`Sandbox::start`] remains responsible for cleanup when startup fails.
    async fn spawn_and_wait_for_api(
        &mut self,
        command: process_launch::Command,
        api_sock: &Path,
        runtime_cancel: CancellationToken,
        boot_mode: &str,
    ) -> sandbox::Result<ApiClient> {
        let guest_cpu_cgroup = self
            .host_cpu_cgroup
            .as_ref()
            .map(|manager| manager.acquire(self.config.id, self.config.resources.cpu_count))
            .transpose()?;
        let placement_directory = guest_cpu_cgroup
            .as_ref()
            .map(GuestCpuCgroupLease::clone_placement_directory)
            .transpose()
            .map_err(|e| SandboxError::Start {
                message: format!("clone Guest CPU cgroup placement descriptor: {e}"),
            })?;
        let child = spawn_firecracker(command, self.sandbox_paths.workspace(), placement_directory)
            .await
            .map_err(|e| SandboxError::Start {
                message: format!(
                    "spawn firecracker: {e} (boot_mode={boot_mode}, api_sock={})",
                    api_sock.display()
                ),
            })?;

        self.process_group_pid = child.id();
        let context = ProcessMonitorContext {
            state: Arc::clone(&self.state),
            state_publish_lock: Arc::clone(&self.state_publish_lock),
            state_tx: self.state_tx.clone(),
            guest: Arc::clone(&self.guest),
            runtime_cancel,
            guest_cpu_cgroup,
        };
        self.runtime
            .set_process(monitor_process_with_context(&self.id, child, context));

        let client = ApiClient::new(api_sock).map_err(|e| SandboxError::Start {
            message: format!(
                "create API client: {e} (boot_mode={boot_mode}, api_sock={})",
                api_sock.display()
            ),
        })?;
        tokio::select! {
            result = client.wait_for_ready(API_READY_TIMEOUT) => {
                result.map_err(|e| {
                    let sock_dir_exists_after = api_sock.parent().is_some_and(Path::exists);
                    SandboxError::Start {
                        message: format!(
                            "API not ready: {e} (boot_mode={boot_mode}, api_sock={}, sock_dir_exists_after={sock_dir_exists_after})",
                            api_sock.display()
                        ),
                    }
                })?;
                set_private_runtime_socket_mode(api_sock).map_err(|e| SandboxError::Start {
                    message: format!(
                        "restrict API socket permissions: {e} (boot_mode={boot_mode}, api_sock={})",
                        api_sock.display()
                    ),
                })?;
            }
            state = wait_for_process_exit(self.state_tx.subscribe()) => {
                return Err(SandboxError::Start {
                    message: format!(
                        "firecracker process exited before API became ready (boot_mode={boot_mode}, state={state}, api_sock={})",
                        api_sock.display()
                    ),
                });
            }
        }

        Ok(client)
    }

    /// Start using a fresh boot with `--config-file --api-sock`.
    async fn start_fresh(
        &mut self,
        runtime_cancel: CancellationToken,
    ) -> sandbox::Result<ApiClient> {
        let config = self.build_config()?;
        let config_json =
            serde_json::to_string_pretty(&config).map_err(|e| SandboxError::Start {
                message: format!("serialize config: {e}"),
            })?;

        tokio::fs::write(self.sandbox_paths.config(), config_json.as_bytes())
            .await
            .map_err(|e| SandboxError::Start {
                message: format!("write config: {e}"),
            })?;

        let api_sock = self.sock_paths.api_sock();

        let mut command = process_launch::Command::new("ip");
        command
            .args(["netns", "exec"])
            .arg(self.network.name())
            .arg(&self.factory_config.binary_path)
            .args(["--config-file"])
            .arg(self.sandbox_paths.config())
            .args(["--api-sock"])
            .arg(&api_sock);

        let client = self
            .spawn_and_wait_for_api(command, &api_sock, runtime_cancel, "fresh boot")
            .await?;

        info!(id = %self.id, "firecracker started (fresh boot)");
        Ok(client)
    }

    /// Launch from a snapshot using `--api-sock` and bind mounts.
    async fn launch_from_snapshot(
        &mut self,
        runtime_cancel: CancellationToken,
    ) -> sandbox::Result<(ApiClient, SnapshotLoadPaths)> {
        let snapshot =
            self.factory_config
                .snapshot
                .as_ref()
                .ok_or_else(|| SandboxError::Start {
                    message: "missing snapshot config".into(),
                })?;
        if self.config.home_drive.is_none() {
            return Err(SandboxError::Start {
                message: "snapshot restore requires a home drive".into(),
            });
        }

        // Ensure bind mount target directories exist.
        prepare_private_runtime_vsock_dir(&snapshot.vsock_bind_dir).map_err(|e| {
            SandboxError::Start {
                message: format!("prepare snapshot vsock dir: {e}"),
            }
        })?;

        ensure_snapshot_drive_bind_target(&snapshot.drive_bind_path).await?;
        ensure_snapshot_drive_bind_target(&snapshot.home_drive_bind_path).await?;

        // Verify sock dir exists before spawning — if this fails, we know
        // the directory was never created or was removed before spawn.
        let api_sock = self.sock_paths.api_sock();
        let sock_dir = self.sock_paths.dir();
        let sock_dir_exists = tokio::fs::try_exists(sock_dir).await.unwrap_or(false);
        if !sock_dir_exists {
            return Err(SandboxError::Start {
                message: format!("sock dir missing before spawn: {}", sock_dir.display()),
            });
        }
        let cow_device_path = self.cow_device()?.device_path();
        let home_image_path = self.sandbox_paths.home_image();
        info!(
            id = %self.id,
            api_sock = %api_sock.display(),
            sock_dir = %sock_dir.display(),
            cow_device = %cow_device_path.display(),
            home_image = %home_image_path.display(),
            netns = %self.network.name(),
            binary = %self.factory_config.binary_path.display(),
            "spawning firecracker (snapshot restore)"
        );

        // Bind mount targets are snapshot-level paths shared by all sandboxes.
        // Each sandbox gets a private mount namespace before exec, so binds are
        // per-namespace and don't conflict.
        //
        // IMPORTANT: we must NOT `rm -f` the bind mount target.  The target
        // file is shared across all mount namespaces via the underlying
        // filesystem.  Deleting it would orphan bind mounts in other
        // namespaces (their mount is on the old dentry, but the directory
        // now points to a replacement dentry), causing Firecracker to
        // see an empty file instead of the dm device → Permission denied.
        //
        // `umount` clears any stale mount inherited from the parent
        // namespace (e.g. from a crashed snapshot creation).
        let snapshot_str = snapshot.snapshot_path.display().to_string();
        let memory_str = snapshot.memory_path.display().to_string();
        let command = build_command(
            SnapshotMountMode::Restore {
                vsock: BindMount::new(&self.sock_paths.vsock_dir(), &snapshot.vsock_bind_dir),
                rootfs: BindMount::new(cow_device_path, &snapshot.drive_bind_path),
                home: BindMount::new(&home_image_path, &snapshot.home_drive_bind_path),
            },
            self.network.name(),
            &self.factory_config.binary_path,
            &api_sock,
        )
        .map_err(|e| SandboxError::Start {
            message: format!("prepare snapshot mount namespace: {e}"),
        })?;

        let client = self
            .spawn_and_wait_for_api(command, &api_sock, runtime_cancel, "snapshot restore")
            .await?;

        Ok((
            client,
            SnapshotLoadPaths {
                snapshot: snapshot_str,
                memory: memory_str,
            },
        ))
    }

    async fn start_with_optional_observer(
        &mut self,
        observer: Option<&mut dyn SandboxStartObserver>,
        home_mount_policy: StartHomeMountPolicy,
    ) -> sandbox::Result<SandboxStartOutcome> {
        if self.current_state() != SandboxState::Created {
            return Err(SandboxError::InvalidState {
                context: SandboxInvalidStateContext::Sandbox,
                state: self.current_state().to_string(),
                message: "sandbox already started".into(),
            });
        }

        let mut timing = SandboxStartTiming::new(observer);
        let backend_started = Instant::now();
        if self.factory_config.dns_port.is_some()
            && let Err(error) = self.network.mark_non_reusable()
        {
            timing.record(SandboxStartStage::BackendLaunch, backend_started, false);
            return Err(error);
        }

        let runtime_cancel = self.runtime_cancel.clone();
        // Synchronous bind precedes BOTH fresh guest boot and snapshot resume.
        // Until successful startup, this local owner covers all error/cancel paths.
        let guest_rpc_endpoint =
            self.bind_guest_rpc_endpoint()
                .map_err(|error| SandboxError::Start {
                    message: format!("bind guest RPC transport: {error}"),
                })?;

        // Submit the vsock listener before launching Firecracker. The task
        // overlaps backend startup; submission is not a listener-bind barrier.
        let vsock_path = self.sock_paths.vsock().display().to_string();
        let target = GuestConnectionTarget::Sandbox {
            id: self.id.clone(),
            observe: timing.observer.is_some(),
        };
        let connection_submitted = Instant::now();
        let mut vsock_task = spawn_guest_connection(vsock_path, target);

        let launch_result = if self.factory_config.snapshot.is_some() {
            self.launch_from_snapshot(runtime_cancel.clone())
                .await
                .map(|(client, paths)| (client, Some(paths)))
        } else {
            self.start_fresh(runtime_cancel.clone())
                .await
                .map(|client| (client, None))
        };

        let (client, snapshot_paths) = match launch_result {
            Ok(result) => {
                timing.record(SandboxStartStage::BackendLaunch, backend_started, true);
                result
            }
            Err(error) => {
                timing.record(SandboxStartStage::BackendLaunch, backend_started, false);
                abort_and_join_guest_connection(vsock_task).await;
                self.runtime.kill_process().await;
                return Err(error);
            }
        };

        if let Some(paths) = snapshot_paths {
            let snapshot_started = Instant::now();
            let snapshot_result = load_snapshot_and_apply_rate_limits(
                &client,
                &paths.snapshot,
                &paths.memory,
                self.device_rate_limits.as_ref(),
            )
            .await;
            match snapshot_result {
                Ok(()) => {
                    info!(id = %self.id, "snapshot loaded and resumed");
                    timing.record(
                        SandboxStartStage::SnapshotLoadResume,
                        snapshot_started,
                        true,
                    );
                }
                Err(error) => {
                    timing.record(
                        SandboxStartStage::SnapshotLoadResume,
                        snapshot_started,
                        false,
                    );
                    abort_and_join_guest_connection(vsock_task).await;
                    self.runtime.kill_process().await;
                    return Err(error);
                }
            }
        }

        // The listener overlaps backend startup. Measure only the remaining
        // critical-path wait after launch and optional snapshot restore.
        let guest_connection_started = Instant::now();
        let mut connection_timing = None;
        let (guest_connection_result, abort_vsock_on_failure) = tokio::select! {
            result = &mut vsock_task => {
                let result = match result {
                    Ok((result, observed_timing)) => {
                        connection_timing = observed_timing;
                        result.map_err(|error| SandboxError::Start {
                            message: format!("vsock connection: {error}"),
                        })
                    },
                    Err(error) => Err(SandboxError::Start {
                        message: format!("vsock task: {error}"),
                    }),
                };
                (result, false)
            }
            state = wait_for_process_exit(self.state_tx.subscribe()) => {
                (
                    Err(SandboxError::Start {
                        message: format!("process exited before vsock connected (state={state})"),
                    }),
                    true,
                )
            }
        };
        let connection_observed = Instant::now();
        timing.record(
            SandboxStartStage::GuestConnectionWait,
            guest_connection_started,
            guest_connection_result.is_ok(),
        );
        if let Some(connection_timing) = connection_timing
            && let Some(observer) = timing.observer.as_deref_mut()
        {
            guest_connection_timing::record_guest_connection_timing(
                observer,
                connection_timing,
                connection_submitted,
                guest_connection_started,
                connection_observed,
            );
        }
        let guest_control_client = match guest_connection_result {
            Ok(guest) => guest,
            Err(error) => {
                if abort_vsock_on_failure {
                    abort_and_join_guest_connection(vsock_task).await;
                }
                self.runtime.kill_process().await;
                return Err(error);
            }
        };

        let guest_control_client = Arc::new(guest_control_client);

        // Fresh boots auto-mount `/home/user` in guest-init; snapshot restores
        // start with `/home/user` detached. Blank-pool starts from a snapshot
        // defer mount until allocation so Home reuse skips an unnecessary
        // unmount round-trip.
        let has_home_drive = self.config.home_drive.is_some();
        let defer_home_mount = self.should_defer_home_mount(home_mount_policy);
        let validate_home_at_start = has_home_drive && !defer_home_mount;
        match wait_for_guest_readiness(
            &guest_control_client,
            validate_home_at_start,
            self.factory_config.dns_port,
            &mut timing,
        )
        .await
        {
            Ok(()) => {}
            Err(GuestReadinessError::Home(error)) => {
                self.runtime.kill_process().await;
                return Err(SandboxError::Start {
                    message: format!("validate attached home drive: {error}"),
                });
            }
            Err(GuestReadinessError::Dns {
                port: dns_port,
                error,
            }) => {
                capture_guest_dns_failure_diagnostics(
                    guest_control_client.as_ref(),
                    GuestDnsFailureDiagnosticContext {
                        sandbox_id: &self.id,
                        profile: &self.factory_config.profile,
                        namespace: self.network.name(),
                        host_device: self.network.host_device(),
                        peer_ip: self.network.peer_ip(),
                        dns_port,
                        readiness_attempts: error.attempts,
                        startup_mode: if self.factory_config.snapshot.is_some() {
                            "snapshot_restore"
                        } else {
                            "fresh"
                        },
                    },
                )
                .await;
                warn!(
                    id = %self.id,
                    profile = %self.factory_config.profile,
                    namespace = %self.network.name(),
                    peer_ip = %self.network.peer_ip(),
                    stage = "guest_dns_readiness",
                    outcome = %error.last_failure,
                    attempts = error.attempts,
                    elapsed_ms = duration_ms(error.elapsed),
                    "guest DNS readiness probe failed"
                );
                self.runtime.kill_process().await;
                return Err(SandboxError::GuestDnsReadiness {
                    reason: error.last_failure.sandbox_reason(),
                    message: format!(
                        "guest DNS readiness for namespace {}: {error}",
                        self.network.name(),
                    ),
                });
            }
        }

        let finalize_started = Instant::now();
        if self.factory_config.dns_port.is_some()
            && let Err(error) = self.network.mark_reusable()
        {
            timing.record(SandboxStartStage::RuntimeFinalize, finalize_started, false);
            self.runtime.kill_process().await;
            return Err(error);
        }

        *self.guest.lock().await = Some(guest_control_client);

        let control_sock_path = self.sock_paths.control_sock();
        let Some(termination_handle) = self
            .runtime
            .process_termination_handle(self.park_coordinator.clone())
        else {
            timing.record(SandboxStartStage::RuntimeFinalize, finalize_started, false);
            self.guest.lock().await.take();
            self.runtime.kill_process().await;
            return Err(SandboxError::Start {
                message: "process monitor missing before control socket bind".into(),
            });
        };
        let control_server = match control::bind_server(
            control_sock_path.clone(),
            self.guest_operation_start_gate(),
            termination_handle,
        ) {
            Ok(server) => server,
            Err(error) => {
                timing.record(SandboxStartStage::RuntimeFinalize, finalize_started, false);
                self.guest.lock().await.take();
                self.runtime.kill_process().await;
                return Err(SandboxError::Start {
                    message: format!(
                        "control socket bind {}: {error}",
                        control_sock_path.display()
                    ),
                });
            }
        };

        // Use CAS to avoid overwriting Stopped if the process crashed between
        // spawn and vsock connect (the process monitor may have already
        // recorded process exit).
        if !self.transition(SandboxState::Created, SandboxState::Running) {
            timing.record(SandboxStartStage::RuntimeFinalize, finalize_started, false);
            self.guest.lock().await.take();
            control_server.close();
            self.runtime.kill_process().await;
            return Err(SandboxError::Start {
                message: "process exited during startup".into(),
            });
        }

        // Start control socket server for `runner exec` and host-side
        // termination requests.
        self.runtime
            .set_control(control_server.spawn(runtime_cancel));

        self.guest_rpc_endpoint = Some(guest_rpc_endpoint);
        self.home_mount_deferred
            .store(defer_home_mount, Ordering::Release);

        info!(id = %self.id, "sandbox started");
        timing.record(SandboxStartStage::RuntimeFinalize, finalize_started, true);
        Ok(if validate_home_at_start {
            SandboxStartOutcome::HomeMounted
        } else {
            SandboxStartOutcome::HomeUnverified
        })
    }

    fn should_defer_home_mount(&self, home_mount_policy: StartHomeMountPolicy) -> bool {
        home_mount_policy == StartHomeMountPolicy::DeferIfSnapshot
            && self.factory_config.snapshot.is_some()
            && self.config.home_drive.is_some()
    }

    fn guest_endpoint_context(&self) -> crate::guest_endpoint_operations::GuestEndpointContext {
        crate::guest_endpoint_operations::GuestEndpointContext {
            sandbox_id: self.id.clone(),
            state: Arc::clone(&self.state),
            guest: Arc::clone(&self.guest),
            coordinator: self.park_coordinator.clone(),
        }
    }

    fn bind_guest_rpc_endpoint(&self) -> io::Result<crate::guest_rpc::GuestRpcEndpoint> {
        crate::guest_rpc::GuestRpcEndpoint::bind(
            self.sock_paths.guest_rpc(),
            self.guest_endpoint_context(),
            self.runtime_cancel.clone(),
        )
    }

    fn close_guest_listeners(&mut self) {
        self.browser_cdp_endpoint.clear();
        drop(self.guest_rpc_endpoint.take());
    }
}

impl Drop for FirecrackerSandbox {
    fn drop(&mut self) {
        self.close_guest_listeners();
        self.runtime_cancel.cancel();
        // Drop cannot await async teardown, so fall back to synchronous
        // runtime aborts and ask the monitor to kill the process group.
        self.runtime.abort_for_drop();
        // Dropping the task handle detaches it; the monitor still owns and
        // reaps the `Child` while the runtime is alive.

        // If factory.destroy() was not called, send pool resources to the
        // async cleanup channel so they can be released without blocking.
        // The owned pooled COW device carries the pool lease; copied device
        // indices are diagnostics only and are not release authority.
        if !self.destroyed
            && let Some(tx) = self.leak_tx.take()
        {
            let resources = LeakedResources {
                sandbox_id: self.id.clone(),
                create_custody: None,
                process_exit: self.runtime.process_exit.take(),
                cow_device: self.cow_device.take(),
                network: self.network.take_lease(),
                sock_dir: self.sock_paths.dir().to_owned(),
                workspace: self.sandbox_paths.workspace().to_owned(),
                delete_workspace: self.delete_workspace_on_leak_cleanup,
            };
            if tx.send(resources).is_err() {
                tracing::warn!(
                    id = %self.id,
                    "leak cleanup channel closed — resources will require runner gc"
                );
            }
        }
    }
}

/// Monitor the child process for exit and forward logs.
///
/// The process monitor owns the `Child`, so process exit is classified from
/// `wait()` rather than from stdout/stderr pipe EOF. Stdout and stderr readers
/// are only log forwarders.
#[cfg(test)]
fn monitor_process(
    id: &str,
    child: process_launch::asynchronous::Child,
    state: Arc<AtomicU8>,
    state_publish_lock: Arc<Mutex<()>>,
    state_tx: watch::Sender<SandboxState>,
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    runtime_cancel: CancellationToken,
) -> ProcessMonitorHandle {
    let context = ProcessMonitorContext {
        state,
        state_publish_lock,
        state_tx,
        guest,
        runtime_cancel,
        guest_cpu_cgroup: None,
    };
    monitor_process_with_context(id, child, context)
}

fn monitor_process_with_context(
    id: &str,
    mut child: process_launch::asynchronous::Child,
    context: ProcessMonitorContext,
) -> ProcessMonitorHandle {
    let readers = ProcessLogReaders::from_child(id, &mut child);
    monitor_process_with_log_readers(id, child, context, readers)
}

fn monitor_process_with_log_readers(
    id: &str,
    child: process_launch::asynchronous::Child,
    context: ProcessMonitorContext,
    readers: ProcessLogReaders,
) -> ProcessMonitorHandle {
    // Direct children already own pre-reap readiness; only standard children
    // need the separate best-effort notifier.
    let exit_notifier = child
        .exit_notification()
        .is_none()
        .then(|| ChildExitNotifier::open(child.id()));
    monitor_process_with_log_readers_and_exit_notifier(id, child, context, readers, exit_notifier)
}

fn monitor_process_with_log_readers_and_exit_notifier(
    id: &str,
    mut child: process_launch::asynchronous::Child,
    mut context: ProcessMonitorContext,
    readers: ProcessLogReaders,
    exit_notifier: Option<ChildExitNotifier>,
) -> ProcessMonitorHandle {
    let guest_cpu_cgroup = context.guest_cpu_cgroup.take();
    if let Some(reason) = exit_notifier
        .as_ref()
        .and_then(ChildExitNotifier::unavailable_reason)
    {
        warn!(
            id = %id,
            reason = %reason,
            "pidfd child exit notification unavailable; natural exit cleanup will not signal by cached PID after reap"
        );
    }
    let id = id.to_owned();
    let (kill_tx, mut kill_rx) = mpsc::channel::<control::ProcessTerminationRequest>(1);
    let (exit_tx, exit) = ProcessExitCompletion::channel();
    let task = tokio::spawn(async move {
        let exit =
            wait_for_process_monitor_exit(&mut child, exit_notifier.as_ref(), &mut kill_rx).await;
        let (prev, status) = match exit {
            ProcessMonitorExit::NaturalPreReap => {
                let prev = publish_process_monitor_exit(&context);
                if prev == SandboxState::Running {
                    let _ = kill_process_group(child.id());
                }
                (prev, child.wait().await)
            }
            ProcessMonitorExit::Reaped(status) => (publish_process_monitor_exit(&context), status),
        };
        let _ = exit_tx.send(status.is_ok());

        if let Err(error) = &status {
            warn!(id = %id, %error, "process monitor failed to wait for child");
        }
        if let Some(guest_cpu_cgroup) = guest_cpu_cgroup
            && let Err(error) = guest_cpu_cgroup.release()
        {
            warn!(id = %id, %error, "failed to release Guest CPU cgroup after process reap");
        }
        context.runtime_cancel.cancel();

        match prev {
            SandboxState::Running => {
                match status {
                    Ok(status) => warn!(id = %id, %status, "process exited unexpectedly"),
                    Err(error) => warn!(id = %id, %error, "process wait failed unexpectedly"),
                }
                context.guest.lock().await.take();
            }
            SandboxState::Created | SandboxState::Stopping | SandboxState::Stopped => {}
            SandboxState::Crashed => {}
        }
        readers.drain_or_abort().await;
    });

    ProcessMonitorHandle {
        kill_tx,
        task,
        exit,
    }
}

async fn wait_for_process_monitor_exit(
    child: &mut process_launch::asynchronous::Child,
    exit_notifier: Option<&ChildExitNotifier>,
    kill_rx: &mut mpsc::Receiver<control::ProcessTerminationRequest>,
) -> ProcessMonitorExit {
    let natural_exit = async {
        let observed = match child.exit_notification() {
            Some(notification) => Some(notification.await),
            None => match exit_notifier {
                Some(notifier) if notifier.is_available() => Some(notifier.wait_for_exit().await),
                _ => None,
            },
        };
        match observed {
            Some(Ok(())) => ProcessMonitorExit::NaturalPreReap,
            result => {
                if let Some(Err(error)) = result {
                    warn!(%error, "pidfd child exit notification failed; falling back to wait-only cleanup");
                }
                ProcessMonitorExit::Reaped(child.wait().await)
            }
        }
    };
    tokio::select! {
        exit = natural_exit => exit,
        request = kill_rx.recv() => {
            ProcessMonitorExit::Reaped(wait_after_process_termination_request(child, kill_rx, request).await)
        }
    }
}

async fn wait_after_process_termination_request(
    child: &mut process_launch::asynchronous::Child,
    kill_rx: &mut mpsc::Receiver<control::ProcessTerminationRequest>,
    request: Option<control::ProcessTerminationRequest>,
) -> io::Result<std::process::ExitStatus> {
    if let Some(request) = request {
        let _ = kill_process_group(child.id());
        request.acknowledge();
        kill_rx.close();
        // Closed receivers can still observe sends that already reserved
        // capacity, so drain through `None` before wait.
        while let Some(request) = kill_rx.recv().await {
            request.acknowledge();
        }
    }
    child.wait().await
}

fn publish_process_monitor_exit(context: &ProcessMonitorContext) -> SandboxState {
    let _guard = state_publish_guard(&context.state_publish_lock);
    match context.state.compare_exchange(
        SandboxState::Running as u8,
        SandboxState::Crashed as u8,
        Ordering::AcqRel,
        Ordering::Acquire,
    ) {
        Ok(v) => {
            publish_watch_state(&context.state_tx, SandboxState::Crashed);
            SandboxState::from_u8(v)
        }
        Err(v) => {
            let prev = SandboxState::from_u8(v);
            if matches!(
                prev,
                SandboxState::Created | SandboxState::Stopping | SandboxState::Stopped
            ) {
                context
                    .state
                    .store(SandboxState::Stopped as u8, Ordering::Release);
                publish_watch_state(&context.state_tx, SandboxState::Stopped);
            }
            prev
        }
    }
}

fn process_timeout_policy(timeout_ms: u32) -> ExecTimeoutPolicy {
    if timeout_ms == 0 {
        ExecTimeoutPolicy::None
    } else {
        ExecTimeoutPolicy::Duration { timeout_ms }
    }
}

fn process_stdout_policy(output: ProcessOutputMode) -> ExecOutputPolicy {
    match output {
        ProcessOutputMode::Buffered { output_limits } => ExecOutputPolicy::Capture {
            limit_bytes: output_limits.stdout_limit_bytes,
        },
        ProcessOutputMode::Stream {
            stream_limit_bytes,
            chunk_limit_bytes,
            ..
        } => ExecOutputPolicy::Stream {
            limit_bytes: stream_limit_bytes,
            chunk_limit_bytes,
        },
    }
}

fn process_stderr_policy(output: ProcessOutputMode) -> ExecOutputPolicy {
    match output {
        ProcessOutputMode::Buffered { output_limits } => ExecOutputPolicy::Capture {
            limit_bytes: output_limits.stderr_limit_bytes,
        },
        ProcessOutputMode::Stream { .. } => ExecOutputPolicy::Discard,
    }
}

fn process_stream_queue_capacity(output: ProcessOutputMode) -> Option<usize> {
    match output {
        ProcessOutputMode::Buffered { .. } => None,
        ProcessOutputMode::Stream { queue_capacity, .. } => Some(queue_capacity),
    }
}

fn exec_result_from_operation_result(
    result: guest_control_client::ExecOperationResult,
) -> io::Result<ExecResult> {
    let result = captured_exec_result(result)?;

    Ok(ExecResult {
        termination: exec_termination_from_vsock_termination(result.termination),
        guest_duration_ms: Some(result.duration_ms),
        stdout: result.stdout,
        stderr: result.stderr,
        diagnostic: result.diagnostic,
        stdout_truncated: result.stdout_truncated,
        stderr_truncated: result.stderr_truncated,
    })
}

fn supervised_exec_result_to_process_exit(
    guest_pid: u32,
    result: guest_control_client::ExecOperationResult,
) -> ProcessExit {
    let (stdout, stdout_truncated) = result.stdout.into_captured().unwrap_or_default();
    let (stderr, stderr_truncated) = result.stderr.into_captured().unwrap_or_default();

    ProcessExit {
        guest_pid,
        termination: exec_termination_from_vsock_termination(result.termination),
        guest_duration_ms: Some(result.duration_ms),
        stdout,
        stderr,
        stdout_truncated,
        stderr_truncated,
        diagnostic: result.diagnostic,
        stream_overflowed: result.stream_overflowed,
    }
}

fn exec_capture_request<'a>(
    request: &ExecRequest<'a>,
    timeout_ms: u32,
    label: &'a str,
) -> guest_control_client::ExecCaptureRequest<'a> {
    let limits = request.output_limits;
    guest_control_client::ExecCaptureRequest {
        command: request.cmd,
        timeout_ms,
        env: request.env,
        sudo: request.sudo,
        label,
        stdout_limit_bytes: limits.stdout_limit_bytes,
        stderr_limit_bytes: limits.stderr_limit_bytes,
        expected_exit_codes: request.expected_exit_codes,
        stdin_bytes: request.stdin_bytes,
        wait_timeout: Duration::from_millis(timeout_ms as u64 + 5000),
    }
}

impl FirecrackerSandbox {
    async fn start_process_with_contract(
        &self,
        request: ProcessStartContractRequest<'_>,
        operation: SandboxOperation,
        role: ExecProcessRole,
        control: SupervisedExecControl,
    ) -> sandbox::Result<(GuestProcessHandle, SupervisedExecStartTiming)> {
        let vsock = self.begin_guest_operation(operation).await?;
        validate_exec_env_keys(operation, request.env)?;
        request.output.validate(operation)?;

        let start_future = async move {
            vsock
                .start_supervised_process(SupervisedExecRequest {
                    role,
                    timeout: process_timeout_policy(request.timeout_ms),
                    timeout_is_expected: request.timeout_is_expected,
                    command: request.command,
                    env: request.env,
                    sudo: request.sudo,
                    label: request.label,
                    stdout: process_stdout_policy(request.output),
                    stderr: process_stderr_policy(request.output),
                    expected_exit_codes: &[],
                    stdin_bytes: None,
                    control,
                    stream_queue_capacity: process_stream_queue_capacity(request.output),
                    start_timeout: request.start_timeout,
                })
                .await
        };

        tokio::select! {
            result = start_future => {
                let mut handle = match result {
                    Ok(handle) => handle,
                    Err(error) => {
                        let backend_crashed = self.has_backend_crashed();
                        return Err(Self::operation_error(operation, error, backend_crashed));
                    }
                };
                let guest_pid = handle.pid();
                let start_timing = handle.start_timing();
                let process_control = handle.control_handle().map(|control| {
                    let coordinator = self.park_coordinator.clone();
                    let state = Arc::clone(&self.state);
                    let state_rx = self.state_tx.subscribe();
                    GuestProcessControlHandle::new_with_outcome(
                        move |message_id, payload, timeout| {
                            let control = control.clone();
                            let coordinator = coordinator.clone();
                            let state = Arc::clone(&state);
                            let state_rx = state_rx.clone();
                            Box::pin(async move {
                                Self::exec_process_control(
                                    coordinator, state, state_rx, control, message_id, payload, timeout,
                                )
                                .await
                            })
                        },
                    )
                });
                let stdout_rx = if request.output.streams_stdout() {
                    handle.take_process_output_receiver()
                } else {
                    None
                };
                let process_cancel = handle.take_cancel_handle().map(|cancel| {
                    GuestProcessCancelHandle::new(move |timeout| {
                        Box::pin(async move { cancel.cancel(timeout).await })
                    })
                });
                let wait = GuestProcessWaiter::new(move |timeout| {
                    Box::pin(async move {
                        let result = handle.wait(timeout).await?;
                        Ok(supervised_exec_result_to_process_exit(guest_pid, result))
                    })
                });
                let mut public_handle =
                    GuestProcessHandle::new(guest_pid, stdout_rx, process_control, wait);
                if let Some(process_cancel) = process_cancel {
                    public_handle = public_handle.with_cancel_handle(process_cancel);
                }
                Ok((public_handle, start_timing))
            }
            () = wait_for_backend_crash(self.state_tx.subscribe()) => {
                Err(Self::backend_crashed_error(operation))
            }
        }
    }

    async fn final_exec_and_park_with_optional_observer(
        &mut self,
        request: &ExecRequest<'_>,
        diagnostic_label: &'static str,
        handoff: Option<&SandboxFinalExecParkHandoff>,
        admission: Option<&dyn SandboxIdleAdmission>,
        observer: Option<&mut dyn SandboxFinalExecParkObserver>,
    ) -> sandbox::Result<SandboxFinalExecParkTransitionOutcome> {
        if self.is_parked {
            return Err(idle_transition_error(
                SandboxIdleTransition::Park,
                "final guest exec cannot run on an already parked sandbox",
            ));
        }

        let operation = SandboxOperation::Exec;
        validate_exec_env_keys(operation, request.env)?;
        let timeout_ms = request.timeout_ms();
        validate_exec_capture_timeout(timeout_ms)
            .map_err(|error| Self::operation_error(operation, error, self.has_backend_crashed()))?;

        let coordinator = self.park_coordinator.clone();
        let guest = Arc::clone(&self.guest);
        let final_exec_guest = Arc::clone(&guest);
        let custody = self
            .park_attempt
            .get_or_insert_with(|| park_attempt::Attempt::new(coordinator.clone()))
            .clone();
        let pause_custody = custody.clone();
        let physical_park_guest = Arc::clone(&guest);
        let id = self.id.clone();
        let park_id = id.clone();
        let is_parked = &mut self.is_parked;
        let memory_mb = self.config.resources.memory_mb;
        let api_sock = self.sock_paths.api_sock();
        let state_rx = self.state_tx.subscribe();
        let final_exec_request = exec_capture_request(request, timeout_ms, diagnostic_label);
        let (normal_operations_fence, physical_outcome, exec_result) =
            park_with_ready_for_park_and_preparation_with_observer(
                &id,
                ParkContext {
                    coordinator: &coordinator,
                    custody: Some(custody),
                },
                observer,
                PhysicalParkOutcome::completion,
                || async move {
                    let guest =
                        final_exec_guest
                            .lock()
                            .await
                            .as_ref()
                            .cloned()
                            .ok_or_else(|| {
                                ParkNormalOperationFenceError::GuestUnavailable(io::Error::new(
                                    io::ErrorKind::NotConnected,
                                    "guest connection missing during final park operation",
                                ))
                            })?;
                    let (result, fence) = guest
                        .exec_operation_capture_with_fence(final_exec_request)
                        .await
                        .map_err(|error| match error {
                            FencedExecError::FenceRejected(error) => {
                                ParkNormalOperationFenceError::Rejected(error)
                            }
                            FencedExecError::Operation(error) => {
                                ParkNormalOperationFenceError::FinalOperation(error)
                            }
                        })?;
                    let result = exec_result_from_operation_result(result)
                        .map_err(ParkNormalOperationFenceError::FinalOperation)?;
                    Ok((fence, result))
                },
                || async move {
                    let guest = guest.lock().await.as_ref().cloned().ok_or_else(|| {
                        io::Error::new(
                            io::ErrorKind::NotConnected,
                            "guest connection missing during park quiesce",
                        )
                    })?;
                    guest.quiesce_operations(GUEST_PARK_LIFECYCLE_TIMEOUT).await
                },
                |timing, events| async move {
                    let (events, result) = park_inner_with_guest_and_handoff(
                        is_parked,
                        memory_mb,
                        &api_sock,
                        &park_id,
                        PhysicalParkRequest {
                            guest: physical_park_guest,
                            handoff,
                            admission,
                            pause_custody: Some(&pause_custody),
                            memory_policy: ParkMemoryPolicy::Reclaim,
                            state_rx,
                        },
                        events,
                    )
                    .await;
                    (timing, events, result)
                },
            )
            .await?;
        self.park_fence = Some(normal_operations_fence);
        self.park_attempt = None;
        self.close_guest_listeners();
        match physical_outcome {
            PhysicalParkOutcome::Idle(park_outcome) => {
                self.park_outcome = Some(park_outcome.clone());
                Ok(SandboxFinalExecParkTransitionOutcome::Parked(
                    SandboxFinalExecParkOutcome {
                        exec_result,
                        park_outcome,
                    },
                ))
            }
            PhysicalParkOutcome::Terminal => {
                self.park_outcome = None;
                Ok(SandboxFinalExecParkTransitionOutcome::Terminal { exec_result })
            }
            PhysicalParkOutcome::Handoff(point) => {
                self.park_outcome = None;
                Ok(SandboxFinalExecParkTransitionOutcome::Handoff { exec_result, point })
            }
        }
    }

    async fn park_with_memory_policy(
        &mut self,
        memory_policy: ParkMemoryPolicy,
    ) -> sandbox::Result<SandboxParkOutcome> {
        if self.is_parked {
            if self.park_fence.is_none() {
                let message = "sandbox is parked without a normal-operation fence";
                self.park_coordinator.mark_dirty(DirtyReason::new(message));
                return Err(idle_transition_error(SandboxIdleTransition::Park, message));
            }
            let Some(outcome) = self.park_outcome.clone() else {
                let message = "sandbox is parked without a recorded park outcome";
                self.park_coordinator.mark_dirty(DirtyReason::new(message));
                return Err(idle_transition_error(SandboxIdleTransition::Park, message));
            };
            ensure_park_noop_state(&self.park_coordinator)?;
            return Ok(outcome);
        }

        let coordinator = self.park_coordinator.clone();
        let guest = Arc::clone(&self.guest);
        let fence_guest = Arc::clone(&guest);
        let physical_park_guest = Arc::clone(&guest);
        let custody = self
            .park_attempt
            .get_or_insert_with(|| park_attempt::Attempt::new(coordinator.clone()))
            .clone();
        let pause_custody = custody.clone();
        let id = self.id.clone();
        let api_sock = self.sock_paths.api_sock();
        let state_rx = self.state_tx.subscribe();
        let (normal_operations_fence, outcome) = park_with_ready_for_park(
            &id,
            ParkContext {
                coordinator: &coordinator,
                custody: Some(custody),
            },
            || async move {
                let guest = fence_guest.lock().await.as_ref().cloned().ok_or_else(|| {
                    ParkNormalOperationFenceError::GuestUnavailable(io::Error::new(
                        io::ErrorKind::NotConnected,
                        "guest connection missing during park fence",
                    ))
                })?;
                guest
                    .try_fence_normal_operations()
                    .map_err(ParkNormalOperationFenceError::Rejected)
            },
            || async move {
                let guest = guest.lock().await.as_ref().cloned().ok_or_else(|| {
                    io::Error::new(
                        io::ErrorKind::NotConnected,
                        "guest connection missing during park quiesce",
                    )
                })?;
                guest.quiesce_operations(GUEST_PARK_LIFECYCLE_TIMEOUT).await
            },
            || async {
                let (_, result) = park_inner_with_guest(
                    &mut self.is_parked,
                    self.config.resources.memory_mb,
                    &api_sock,
                    &id,
                    PhysicalParkRequest {
                        guest: physical_park_guest,
                        handoff: None,
                        admission: None,
                        pause_custody: Some(&pause_custody),
                        memory_policy,
                        state_rx,
                    },
                    SandboxFinalExecParkSubstageEvents::new(None),
                )
                .await;
                result
            },
        )
        .await?;
        self.park_fence = Some(normal_operations_fence);
        self.park_attempt = None;
        self.park_outcome = Some(outcome.clone());
        self.close_guest_listeners();
        Ok(outcome)
    }

    async fn unpark_ready_for_operations(
        &mut self,
        mut observer: Option<&mut dyn SandboxUnparkObserver>,
    ) -> sandbox::Result<()> {
        let (fenced_running, memory_ready) = match self.park_coordinator.state() {
            CoordinatorState::FencedRunning { memory_ready } => (true, memory_ready),
            _ => (false, false),
        };
        if fenced_running && (self.is_parked || self.park_outcome.is_some()) {
            let message = "fenced running sandbox has inconsistent physical park state";
            self.park_coordinator.mark_dirty(DirtyReason::new(message));
            return Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                message,
            ));
        }
        if !self.is_parked && !fenced_running {
            if self.park_fence.is_some() {
                let message = "sandbox has a normal-operation fence while unpark is a no-op";
                self.park_coordinator.mark_dirty(DirtyReason::new(message));
                return Err(idle_transition_error(
                    SandboxIdleTransition::Unpark,
                    message,
                ));
            }
            if self.park_outcome.is_some() {
                let message = "sandbox has a recorded park outcome while unpark is a no-op";
                self.park_coordinator.mark_dirty(DirtyReason::new(message));
                return Err(idle_transition_error(
                    SandboxIdleTransition::Unpark,
                    message,
                ));
            }
            return ensure_unpark_noop_state(&self.park_coordinator);
        }
        if self.park_fence.is_none() {
            let message = "sandbox activation is missing its normal-operation fence";
            self.park_coordinator.mark_dirty(DirtyReason::new(message));
            return Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                message,
            ));
        }

        ensure_parked_before_unpark(&self.park_coordinator)?;
        let rpc_bind_started = Instant::now();
        let guest_rpc_endpoint = match self.bind_guest_rpc_endpoint() {
            Ok(endpoint) => {
                if let Some(observer) = observer.as_deref_mut() {
                    observer.record_stage(
                        SandboxUnparkStage::GuestRpcBind,
                        rpc_bind_started.elapsed(),
                        true,
                        None,
                    );
                }
                endpoint
            }
            Err(error) => {
                if let Some(observer) = observer {
                    observer.record_stage(
                        SandboxUnparkStage::GuestRpcBind,
                        rpc_bind_started.elapsed(),
                        false,
                        Some(SandboxUnparkStageOutcome::Failed),
                    );
                }
                return Err(idle_transition_error(
                    SandboxIdleTransition::Unpark,
                    format!("bind guest RPC transport: {error}"),
                ));
            }
        };
        if self.unpark_attempt.is_none() {
            self.unpark_attempt =
                Some(self.make_unpark_attempt(uuid::Uuid::new_v4(), fenced_running, memory_ready));
        }

        let coordinator = self.park_coordinator.clone();
        let id = self.id.clone();
        let attempt = self.unpark_attempt.as_ref().ok_or_else(|| {
            idle_transition_error(SandboxIdleTransition::Unpark, "unpark custody missing")
        })?;
        let park_fence = &mut self.park_fence;
        let result = unpark_with_ready_for_operations(
            &id,
            &coordinator,
            || async {
                attempt.native.join().await.map_err(|error| {
                    coordinator.mark_dirty(DirtyReason::new(error.to_string()));
                    idle_transition_error(SandboxIdleTransition::Unpark, error.to_string())
                })
            },
            || attempt.guest.join(),
            || {
                drop(park_fence.take());
            },
            Some(attempt.id),
        )
        .await;
        if let Some(observer) = observer {
            attempt.report_stages(observer);
        }
        result?;
        self.is_parked = false;
        self.park_outcome = None;
        self.unpark_attempt = None;
        self.guest_rpc_endpoint = Some(guest_rpc_endpoint);
        Ok(())
    }

    fn make_unpark_attempt(
        &self,
        attempt: uuid::Uuid,
        fenced_running: bool,
        memory_ready: bool,
    ) -> unpark_attempt::Attempt {
        let guest = Arc::clone(&self.guest);
        let id = self.id.clone();
        let api_sock = self.sock_paths.api_sock();
        let memory_mb = self.config.resources.memory_mb;
        let park_outcome = self.park_outcome.clone();
        let state_rx = self.state_tx.subscribe();
        let mut is_parked = self.is_parked;
        let native_stages = Arc::new(Mutex::new(Vec::with_capacity(2)));
        let guest_stage = Arc::new(Mutex::new(None));
        let native_stages_producer = Arc::clone(&native_stages);
        let guest_stage_producer = Arc::clone(&guest_stage);
        unpark_attempt::Attempt::with_stages(
            attempt,
            async move {
                // The same lifecycle writer already completed memory readiness.
                // Nothing wrote the balloon target or paused vCPUs afterward.
                if memory_ready {
                    let vmm_outcome = if fenced_running {
                        SandboxUnparkStageOutcome::FencedRunning
                    } else {
                        SandboxUnparkStageOutcome::Skipped
                    };
                    record_native_unpark_stage(
                        &native_stages_producer,
                        SandboxUnparkStage::VmmResume,
                        Duration::ZERO,
                        true,
                        Some(vmm_outcome),
                    );
                    record_native_unpark_stage(
                        &native_stages_producer,
                        SandboxUnparkStage::BalloonDeflate,
                        Duration::ZERO,
                        true,
                        Some(SandboxUnparkStageOutcome::Skipped),
                    );
                    return Ok(());
                }
                unpark_inner_observed(
                    &mut is_parked,
                    UnparkNativeRequest {
                        fenced_running,
                        memory_mb,
                        park_outcome: park_outcome.as_ref(),
                        api_sock: &api_sock,
                        state_rx,
                        log_id: &id,
                    },
                    &native_stages_producer,
                )
                .await
                .map_err(|error| match error {
                    SandboxError::IdleTransition { message, .. } => io::Error::other(message),
                    error => io::Error::other(error.to_string()),
                })
            },
            async move {
                let started = Instant::now();
                let result = async {
                    let guest = guest.lock().await.as_ref().cloned().ok_or_else(|| {
                        io::Error::new(
                            io::ErrorKind::NotConnected,
                            "guest connection missing during unpark resume",
                        )
                    })?;
                    guest.resume_operations(GUEST_PARK_LIFECYCLE_TIMEOUT).await
                }
                .await;
                let timing = unpark_attempt::UnparkStageTiming {
                    stage: SandboxUnparkStage::GuestResume,
                    duration: started.elapsed(),
                    success: result.is_ok(),
                    outcome: result.is_err().then_some(SandboxUnparkStageOutcome::Failed),
                };
                *guest_stage_producer
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(timing);
                result
            },
            native_stages,
            guest_stage,
        )
    }

    async fn terminate(&mut self, mode: TerminationMode) -> sandbox::Result<()> {
        self.join_retained_park().await?;
        self.join_retained_unpark().await?;
        self.close_guest_listeners();

        let entered_stopping = self.transition(SandboxState::Running, SandboxState::Stopping);
        if matches!(mode, TerminationMode::Graceful)
            && !entered_stopping
            && self.current_state() != SandboxState::Crashed
        {
            return Ok(());
        }

        // Await the control server so its socket path is undiscoverable
        // before teardown continues.
        self.runtime.shutdown_services().await;
        let was_parked = self.is_parked;
        let guest = {
            let mut slot = self.guest.lock().await;
            let guest = slot.take();
            if entered_stopping && matches!(mode, TerminationMode::Graceful) {
                guest
            } else {
                drop(guest);
                None
            }
        };

        // Parked vCPUs cannot process a graceful shutdown request. A partial
        // unpark can leave running vCPUs marked as parked. That guest is still
        // idle and can proceed directly to process termination.
        if !was_parked && let Some(guest) = guest {
            let started_at = tokio::time::Instant::now();
            if let Err(error) = guest.shutdown(SHUTDOWN_TIMEOUT).await {
                let closed = ConnectionClosedAtAdmission::from_error(&error)
                    .map(ConnectionClosedAtAdmission::close_info);
                if let Some(close) = closed
                    && let Some(owner) = close.cancelled_owner()
                {
                    info!(
                        sandbox_id = %self.id,
                        connection_id = %close.connection_id(),
                        run_id = owner.run_id(),
                        owner_phase = owner.phase(),
                        close_origin = close.reason().as_str(),
                        outcome = "already_closed_after_owner_cancellation",
                        "graceful shutdown skipped for cancelled guest connection"
                    );
                } else {
                    let failure_kind = if closed.is_some() {
                        "already_closed_at_admission"
                    } else {
                        match error.kind() {
                            io::ErrorKind::TimedOut => "timeout",
                            io::ErrorKind::InvalidData => "unexpected_response",
                            _ => "request_failure",
                        }
                    };
                    warn!(
                        sandbox_id = %self.id,
                        connection_id = %guest.connection_id(),
                        close_origin = closed.map(|close| close.reason().as_str()),
                        timeout_ms = duration_ms(SHUTDOWN_TIMEOUT),
                        elapsed_ms = duration_ms(started_at.elapsed()),
                        failure_kind,
                        error = %error,
                        "graceful shutdown failed"
                    );
                }
            }
        }
        release_park_state_for_termination(
            &mut self.is_parked,
            &mut self.park_outcome,
            &mut self.park_fence,
        );
        // Immediate termination also covers a process adopted before startup
        // publishes Running, or a monitor whose stopping waiter was dropped.
        self.runtime.kill_process().await;
        if matches!(mode, TerminationMode::Immediate) && !self.process_exit_confirmed().await {
            return Err(io::Error::other("Firecracker exit unconfirmed").into());
        }

        if entered_stopping {
            self.publish_state(SandboxState::Stopped);
            match mode {
                TerminationMode::Graceful => info!(id = %self.id, "sandbox stopped"),
                TerminationMode::Immediate => info!(id = %self.id, "sandbox killed"),
            }
        }
        Ok(())
    }

    async fn join_retained_park(&mut self) -> sandbox::Result<()> {
        let Some(custody) = &self.park_attempt else {
            return Ok(());
        };
        match custody.join().await {
            Ok(Some(outcome)) => {
                self.is_parked = true;
                self.park_outcome = Some(outcome);
                Ok(())
            }
            Ok(None) => Ok(()),
            Err(error) => {
                self.park_coordinator
                    .mark_dirty(DirtyReason::new(error.to_string()));
                Err(idle_transition_error(
                    SandboxIdleTransition::Park,
                    error.to_string(),
                ))
            }
        }
    }

    async fn join_retained_unpark(&mut self) -> sandbox::Result<()> {
        let Some(attempt) = &self.unpark_attempt else {
            return Ok(());
        };
        let result = async {
            attempt.native.join().await?;
            attempt.guest.join().await
        }
        .await;
        if let Err(error) = result {
            self.park_coordinator
                .mark_dirty(DirtyReason::new(error.to_string()));
            return Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                error.to_string(),
            ));
        }
        self.is_parked = false;
        Ok(())
    }

    fn check_terminal_unpark(&self, attempt: uuid::Uuid) -> sandbox::Result<()> {
        if self.current_state() != SandboxState::Running {
            return Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                "terminal unpark backing is not running",
            ));
        }
        self.park_coordinator
            .ensure_terminal_unpark_allowed(attempt)
            .map_err(|error| {
                idle_transition_error(SandboxIdleTransition::Unpark, format!("{error:?}"))
            })
    }
}

#[async_trait]
impl Sandbox for FirecrackerSandbox {
    async fn run_agent_instructions(
        &self,
        request: &sandbox::AgentInstructionsRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        self.run_bounded_guest_operation(SandboxOperation::Exec, |guest| async move {
            let timeout_ms = request.timeout_ms();
            validate_exec_capture_timeout(timeout_ms)?;
            guest
                .guest_agent_instructions(
                    request,
                    Duration::from_millis(u64::from(timeout_ms) + 5_000),
                )
                .await
                .map(storage_manifest_exec_result)
        })
        .await
    }

    // -- identity --

    fn id(&self) -> &str {
        &self.id
    }

    fn guest_rpc(&self, expected_run_id: &str) -> Option<Arc<dyn sandbox::GuestRpcAcceptor>> {
        self.guest_rpc_endpoint
            .as_ref()
            .map(|endpoint| endpoint.acceptor(expected_run_id))
    }

    fn browser_cdp(&self, expected_run_id: &str) -> Option<Arc<dyn sandbox::LazyGuestRpcEndpoint>> {
        if expected_run_id.is_empty()
            || self.guest_rpc_endpoint.is_none()
            || self.runtime_cancel.is_cancelled()
            || self.current_state() != SandboxState::Running
            || !self
                .park_coordinator
                .has_open_guest_assignment(expected_run_id)
        {
            return None;
        }
        Some(self.browser_cdp_endpoint.handle(
            expected_run_id,
            self.sock_paths.browser_cdp(),
            self.guest_endpoint_context(),
            self.runtime_cancel.clone(),
        ))
    }

    fn activity_reader(
        &self,
        expected_run_id: &str,
    ) -> Option<Arc<dyn sandbox::GuestActivityReader>> {
        if expected_run_id.is_empty() {
            return None;
        }
        Some(Arc::new(FirecrackerActivityReader {
            expected_run_id: expected_run_id.to_owned(),
            guest: Arc::clone(&self.guest),
            park_coordinator: self.park_coordinator.clone(),
            state: Arc::clone(&self.state),
        }))
    }

    fn source_ip(&self) -> &str {
        self.network.peer_ip()
    }

    fn host_process_pid(&self) -> Option<u32> {
        self.process_group_pid
    }

    fn backing_process(&self) -> Option<Arc<dyn sandbox::SandboxBackingProcess>> {
        self.runtime.process_exit.as_ref().map(|exit| {
            let retained: Arc<dyn sandbox::SandboxBackingProcess> = Arc::new(exit.clone());
            retained
        })
    }

    fn bind_run_control(&mut self, run_id: &str) -> sandbox::Result<()> {
        if run_id.is_empty() {
            return Err(SandboxError::Configuration {
                message: "run control identity must not be empty".into(),
            });
        }

        let sandbox_state = self.current_state();
        let valid_boundary = (sandbox_state == SandboxState::Created && !self.is_parked)
            || (sandbox_state == SandboxState::Running
                && (self.is_parked
                    || matches!(
                        self.park_coordinator.state(),
                        CoordinatorState::FencedRunning { .. }
                    )));
        if !valid_boundary {
            return Err(SandboxError::InvalidState {
                context: SandboxInvalidStateContext::Sandbox,
                state: sandbox_state.to_string(),
                message: "run control identity must be bound before start, while parked, or at running handoff".into(),
            });
        }

        self.park_coordinator
            .bind_run_control(run_id)
            .map_err(|error| match error {
                RunControlBindError::AlreadyBound => SandboxError::InvalidState {
                    context: SandboxInvalidStateContext::Sandbox,
                    state: format!("{:?}", self.park_coordinator.state()),
                    message: "run control identity is already bound".into(),
                },
                RunControlBindError::InvalidState { state } => SandboxError::InvalidState {
                    context: SandboxInvalidStateContext::Sandbox,
                    state: format!("{state:?}"),
                    message: "run control identity cannot be bound at this lifecycle state".into(),
                },
            })
    }

    // -- lifecycle --

    async fn start(&mut self) -> sandbox::Result<()> {
        let result = self
            .start_with_optional_observer(None, StartHomeMountPolicy::MountAtStart)
            .await
            .map(|_| ());
        #[cfg(feature = "test-support")]
        if result.is_ok() {
            self.run_preparation_checkpoint(crate::GuestPreparationStage::Start)
                .await?;
        }
        result
    }

    async fn start_for_blank_pool(&mut self) -> sandbox::Result<()> {
        let result = self
            .start_with_optional_observer(None, StartHomeMountPolicy::DeferIfSnapshot)
            .await
            .map(|_| ());
        #[cfg(feature = "test-support")]
        if result.is_ok() {
            self.run_preparation_checkpoint(crate::GuestPreparationStage::Start)
                .await?;
        }
        result
    }

    async fn start_with_observer(
        &mut self,
        observer: &mut dyn SandboxStartObserver,
    ) -> sandbox::Result<SandboxStartOutcome> {
        self.start_with_optional_observer(Some(observer), StartHomeMountPolicy::MountAtStart)
            .await
    }

    async fn stop(&mut self) -> sandbox::Result<()> {
        self.terminate(TerminationMode::Graceful).await
    }

    async fn kill(&mut self) -> sandbox::Result<()> {
        self.terminate(TerminationMode::Immediate).await
    }

    // -- idle transitions --
    //
    // `park()` is called by the runner when a sandbox is handed off to the
    // idle pool. For large VMs, it
    // requests balloon inflation to reclaim guest memory. It makes a bounded
    // settle attempt before pausing vCPUs to eliminate idle CPU overhead
    // (timer ticks, kernel scheduling). Settling may finish at the target,
    // within tolerance, under guest memory pressure, at the deadline, or after
    // a non-fatal stats error. The initial five-second wait may receive repeated
    // five-second progress extensions when a severe deficit shows recent
    // progress at the current target with sufficient guest memory reserve,
    // capped by `BALLOON_SETTLE_MAX_TIMEOUT` (30 seconds). This bounds inflation
    // settling only, not preparation, deflation, or pause. Reusable outcomes
    // then request target zero and wait for physical deflation before pausing.
    // Severe memory retention is instead reported as paused but non-reusable
    // for destruction. An exact-successor handoff
    // may skip inflation or interrupt settling/deflation: it completes the
    // target-zero request and transfers the still-running, fenced sandbox
    // without pausing. The guest balloon driver needs running vCPUs throughout
    // inflation and deflation.
    //
    // Blank preparation uses the same park fences and vCPU pause, but skips
    // aggressive idle inflation while its caller retains the full budget.
    //
    // `unpark()` is called when the runner pulls the sandbox back out of
    // the idle pool. Completed reusable parks only need vCPU and Guest resume:
    // their balloon is already deflated or was never inflated. Running
    // handoffs skip vCPU resume; they and non-reusable cleanup request target
    // zero and wait for any remaining deflation before reopening operations.
    // Active workloads retain their full configured capacity.
    // Terminal operations share the same readiness sequence.
    //
    // Park first closes the sandbox policy gate, then acquires a host-side
    // vsock normal-operation fence before guest lifecycle quiesce. Unpark
    // resumes the guest, releases the vsock fence, then reopens the policy
    // gate. Both methods propagate guest lifecycle, operation-gate, fence, and
    // Firecracker PATCH failures as `IdleTransition(Park|Unpark)` errors. On
    // failure the caller (runner) destroys the sandbox and falls through to
    // fresh-create. Firecracker accepts repeated target-state requests, so
    // partial retries do not require suppressing API errors.
    //
    // For profiles where `memory_mb <= MIN_GUEST_MIB` there is no memory
    // to reclaim (balloon is skipped), but vCPUs are still paused — timer
    // ticks waste CPU regardless of memory size.
    //
    // The `is_parked` flag handles healthy idempotent calls and lets unpark
    // skip the physical transition when park was a no-op. The operation
    // coordinator is still checked on no-op paths so Dirty/desynchronised gates
    // cannot be silently reused.

    async fn park(&mut self) -> sandbox::Result<SandboxParkOutcome> {
        self.park_with_memory_policy(ParkMemoryPolicy::Reclaim)
            .await
    }

    async fn park_for_blank_pool(&mut self) -> sandbox::Result<SandboxParkOutcome> {
        let result = self
            .park_with_memory_policy(ParkMemoryPolicy::Preserve)
            .await;
        #[cfg(feature = "test-support")]
        if matches!(result, Ok(SandboxParkOutcome::Reusable)) {
            self.run_preparation_checkpoint(crate::GuestPreparationStage::Park)
                .await?;
        }
        result
    }

    async fn final_exec_and_park(
        &mut self,
        request: &ExecRequest<'_>,
        diagnostic_label: &'static str,
    ) -> sandbox::Result<SandboxFinalExecParkOutcome> {
        self.final_exec_and_park_with_optional_observer(request, diagnostic_label, None, None, None)
            .await?
            .into_parked("provider accepted a handoff without a handoff signal")
    }

    async fn final_exec_and_park_with_observer(
        &mut self,
        request: &ExecRequest<'_>,
        diagnostic_label: &'static str,
        observer: &mut dyn SandboxFinalExecParkObserver,
    ) -> sandbox::Result<SandboxFinalExecParkOutcome> {
        self.final_exec_and_park_with_optional_observer(
            request,
            diagnostic_label,
            None,
            None,
            Some(observer),
        )
        .await?
        .into_parked("provider accepted a handoff without a handoff signal")
    }

    async fn final_exec_and_park_for_handoff(
        &mut self,
        request: &ExecRequest<'_>,
        diagnostic_label: &'static str,
        handoff: &SandboxFinalExecParkHandoff,
        observer: &mut dyn SandboxFinalExecParkObserver,
    ) -> sandbox::Result<SandboxFinalExecParkTransitionOutcome> {
        self.final_exec_and_park_with_optional_observer(
            request,
            diagnostic_label,
            Some(handoff),
            None,
            Some(observer),
        )
        .await
    }

    async fn final_exec_and_park_with_admission(
        &mut self,
        request: &ExecRequest<'_>,
        diagnostic_label: &'static str,
        handoff: Option<&SandboxFinalExecParkHandoff>,
        admission: &dyn SandboxIdleAdmission,
        observer: &mut dyn SandboxFinalExecParkObserver,
    ) -> sandbox::Result<SandboxFinalExecParkTransitionOutcome> {
        self.final_exec_and_park_with_optional_observer(
            request,
            diagnostic_label,
            handoff,
            Some(admission),
            Some(observer),
        )
        .await
    }

    async fn unpark(&mut self) -> sandbox::Result<()> {
        self.unpark_ready_for_operations(None).await
    }

    async fn unpark_with_observer(
        &mut self,
        observer: &mut dyn SandboxUnparkObserver,
    ) -> sandbox::Result<()> {
        self.unpark_ready_for_operations(Some(observer)).await
    }

    async fn unpark_for_terminal_operations(&mut self) -> sandbox::Result<()> {
        if let Some(attempt) = self.terminal_unpark {
            return self.check_terminal_unpark(attempt);
        }
        if self.unpark_attempt.is_none()
            && let Some(custody) = self
                .park_attempt
                .as_ref()
                .filter(|attempt| attempt.has_pause())
                .cloned()
        {
            self.check_terminal_unpark(custody.id)?;
            self.join_retained_park().await?;
            self.check_terminal_unpark(custody.id)?;
            if self.park_fence.is_some() {
                self.park_coordinator.mark_dirty(DirtyReason::new(
                    "cancelled pause found another operation fence",
                ));
                return Err(idle_transition_error(
                    SandboxIdleTransition::Unpark,
                    "cancelled pause found another operation fence",
                ));
            }
            self.park_fence = Some(custody.take_fence().ok_or_else(|| {
                idle_transition_error(
                    SandboxIdleTransition::Unpark,
                    "cancelled pause lost its original operation fence",
                )
            })?);
            self.unpark_attempt = Some(self.make_unpark_attempt(custody.id, false, false));
            self.park_attempt = None;
            self.close_guest_listeners();
        }
        let Some(attempt) = self.unpark_attempt.as_ref().map(|attempt| attempt.id) else {
            return self.unpark_ready_for_operations(None).await;
        };
        self.check_terminal_unpark(attempt)?;
        if self.park_fence.is_none() {
            return Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                "cancelled unpark lost its original operation fence",
            ));
        }
        self.join_retained_unpark().await?;
        self.check_terminal_unpark(attempt)?;
        // The ordinary coordinator stays Dirty. Only this Sandbox's bounded
        // terminal data operations receive the positively joined capability.
        self.terminal_unpark = Some(attempt);
        self.park_outcome = None;
        drop(self.park_fence.take());
        self.unpark_attempt = None;
        Ok(())
    }

    // -- operations --
    //
    // Each operation races the vsock call against the durable lifecycle stream.
    // Late subscribers observe `Crashed` immediately, so crash classification
    // does not depend on catching a one-shot notification while select! is
    // already polling.

    async fn exec(&self, request: &ExecRequest<'_>) -> sandbox::Result<ExecResult> {
        self.exec_with_diagnostic_label(request, "sandbox-exec")
            .await
    }

    async fn exec_with_diagnostic_label(
        &self,
        request: &ExecRequest<'_>,
        label: &'static str,
    ) -> sandbox::Result<ExecResult> {
        let operation = SandboxOperation::Exec;
        let timeout_ms = request.timeout_ms();

        self.run_bounded_guest_operation_with_validation(
            operation,
            None,
            || validate_exec_env_keys(operation, request.env),
            |guest| async move {
                validate_exec_capture_timeout(timeout_ms)?;
                guest
                    .exec_operation_capture(exec_capture_request(request, timeout_ms, label))
                    .await
                    .and_then(exec_result_from_operation_result)
            },
        )
        .await
    }

    async fn apply_storage_manifest(
        &self,
        request: &StorageManifestRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        self.apply_storage_manifest_observed(request, None).await
    }

    async fn apply_storage_manifest_with_timing(
        &self,
        request: &StorageManifestRequest<'_>,
        timing: &mut sandbox::StorageManifestTiming,
    ) -> sandbox::Result<ExecResult> {
        *timing = sandbox::StorageManifestTiming::default();
        self.apply_storage_manifest_observed(request, Some(timing))
            .await
    }

    async fn apply_storage_manifest_pipeline_with_timing(
        &self,
        requests: &[StorageManifestRequest<'_>],
        timings: &mut [sandbox::StorageManifestTiming],
    ) -> Vec<sandbox::StorageManifestPipelineOutcome> {
        self.apply_storage_manifest_gated_pipeline_observed(requests, None, timings)
            .await
            .outcomes
    }

    async fn apply_storage_manifest_gated_pipeline_with_timing(
        &self,
        requests: &[StorageManifestRequest<'_>],
        gate: Option<sandbox::StorageManifestPipelineGate>,
        timings: &mut [sandbox::StorageManifestTiming],
    ) -> sandbox::StorageManifestGatedPipelineResult {
        self.apply_storage_manifest_gated_pipeline_observed(requests, gate, timings)
            .await
    }

    async fn replace_home_drive(
        &mut self,
        config: &sandbox::HomeDriveConfig,
    ) -> sandbox::Result<()> {
        self.replace_blank_home(config).await
    }

    async fn mount_home_drive(&self) -> sandbox::Result<ExecResult> {
        let operation = SandboxOperation::MountHomeDrive;
        // Clear deferred-mount proof before issuing the Guest RPC so even a
        // timed-out or cancelled mount cannot cause a later rebind to skip unmount.
        self.home_mount_deferred.store(false, Ordering::Release);

        let result = self
            .run_bounded_guest_operation(operation, |guest| async move {
                guest
                    .mount_home_drive(HOME_DRIVE_MOUNT_REQUEST_DEADLINE)
                    .await
                    .map(home_drive_mount_exec_result)
            })
            .await;
        #[cfg(feature = "test-support")]
        if result
            .as_ref()
            .is_ok_and(sandbox::helper_exec::helper_exec_succeeded)
        {
            self.run_preparation_checkpoint(crate::GuestPreparationStage::Mount)
                .await?;
        }
        result
    }

    async fn restore_guest_state(
        &self,
        request: &GuestStateRestoreRequest<'_>,
    ) -> sandbox::Result<ExecResult> {
        let operation = SandboxOperation::Exec;
        let timeout_ms = request.timeout_ms();

        let result = self
            .run_bounded_guest_operation(operation, |guest| async move {
                validate_exec_capture_timeout(timeout_ms)?;
                guest
                    .guest_state_restore_request(
                        guest_control_proto::DecodedGuestStateRestoreRequest {
                            unix_seconds: request.unix_seconds,
                            unix_nanoseconds: request.unix_nanoseconds,
                            entropy: request.entropy,
                            timezone: request.timezone,
                            timeout_ms,
                            instruction_check: request.instruction_check,
                        },
                        Duration::from_millis(u64::from(timeout_ms) + 5_000),
                    )
                    .await
                    .map(guest_state_restore_exec_result)
            })
            .await;
        #[cfg(feature = "test-support")]
        if result.as_ref().is_ok_and(|result| {
            sandbox::helper_exec::helper_exec_succeeded(result)
                || request.instruction_check.is_some()
                    && matches!(result.termination, sandbox::ExecTermination::Exited { exit_code }
                        if guest_contracts::agent_instructions::RestoredInstructionCheck::from_exit_code(exit_code).is_some())
        })
        {
            self.run_preparation_checkpoint(crate::GuestPreparationStage::Restore)
                .await?;
        }
        result
    }

    async fn read_file(&self, path: &str, max_bytes: u64) -> sandbox::Result<Option<Vec<u8>>> {
        let operation = SandboxOperation::ReadFile;

        self.run_bounded_guest_operation(operation, |guest| async move {
            guest.read_file(path, max_bytes, 5000).await
        })
        .await
    }

    async fn copy_file(
        &self,
        path: &str,
        host_path: &Path,
        options: CopyFileOptions,
    ) -> sandbox::Result<CopyFileResult> {
        let operation = SandboxOperation::CopyFile;
        let timeout_ms = options.timeout_ms();

        self.run_bounded_guest_operation(operation, |guest| async move {
            guest
                .copy_file(
                    path,
                    host_path,
                    guest_control_client::CopyFileOptions {
                        max_bytes: options.max_bytes,
                        timeout_ms,
                        missing_ok: options.missing_ok,
                    },
                )
                .await
                .map(|result| CopyFileResult {
                    bytes_copied: result.bytes_copied,
                })
        })
        .await
    }

    async fn write_file(&self, path: &str, content: &[u8]) -> sandbox::Result<()> {
        let operation = SandboxOperation::WriteFile;

        self.run_bounded_guest_operation(operation, |guest| async move {
            guest.write_file(path, content, false).await
        })
        .await
    }

    async fn write_files(&self, files: &[WriteFileEntry<'_>]) -> sandbox::Result<()> {
        self.write_files_observed(files, None).await
    }

    async fn write_files_with_timing(
        &self,
        files: &[WriteFileEntry<'_>],
        timing: &mut sandbox::FileWriteTiming,
    ) -> sandbox::Result<()> {
        *timing = sandbox::FileWriteTiming::default();
        self.write_files_observed(files, Some(timing)).await
    }

    async fn write_private_file(&self, path: &str, content: &[u8]) -> sandbox::Result<()> {
        let operation = SandboxOperation::WriteFile;

        self.run_bounded_guest_operation(operation, |guest| async move {
            guest.write_private_file(path, content).await
        })
        .await
    }

    async fn write_private_files(&self, files: &[WriteFileEntry<'_>]) -> sandbox::Result<()> {
        let operation = SandboxOperation::WriteFile;
        let files = files
            .iter()
            .map(|file| guest_control_client::WriteFileEntry {
                path: file.path,
                content: file.content,
            })
            .collect::<Vec<_>>();

        self.run_bounded_guest_operation(operation, |guest| async move {
            guest.write_private_files(&files).await
        })
        .await
    }

    async fn start_process(
        &self,
        request: &StartProcessRequest<'_>,
    ) -> sandbox::Result<GuestProcessHandle> {
        let (process, _) = self
            .start_process_with_contract(
                ProcessStartContractRequest {
                    command: request.cmd,
                    timeout_ms: request.timeout_ms(),
                    start_timeout: request.start_timeout,
                    timeout_is_expected: request.timeout_is_expected,
                    env: request.env,
                    sudo: request.sudo,
                    output: request.output,
                    label: request.cmd,
                },
                SandboxOperation::StartProcess,
                ExecProcessRole::Workload,
                SupervisedExecControl::Disabled,
            )
            .await?;
        Ok(process)
    }

    async fn start_agent_process(
        &self,
        request: &StartAgentProcessRequest<'_>,
    ) -> sandbox::Result<GuestAgentProcessHandle> {
        let (process, timing) = self
            .start_process_with_contract(
                ProcessStartContractRequest {
                    command: "",
                    timeout_ms: request.timeout_ms(),
                    start_timeout: DEFAULT_PROCESS_START_TIMEOUT,
                    timeout_is_expected: false,
                    env: request.env,
                    sudo: false,
                    output: request.output,
                    label: "guest-agent",
                },
                SandboxOperation::StartAgentProcess,
                ExecProcessRole::Agent,
                SupervisedExecControl::Enabled { sink: true },
            )
            .await?;
        let ready_at = timing.agent_ready_at.ok_or_else(|| {
            Self::operation_error(
                SandboxOperation::StartAgentProcess,
                io::Error::other("guest Agent start completed without readiness timestamp"),
                self.has_backend_crashed(),
            )
        })?;
        let ready = timing.agent_ready.ok_or_else(|| {
            Self::operation_error(
                SandboxOperation::StartAgentProcess,
                io::Error::other("guest Agent start completed without readiness timing"),
                self.has_backend_crashed(),
            )
        })?;
        let handle = GuestAgentProcessHandle::try_from_process(
            process,
            GuestAgentStartTiming {
                shell_started_at: timing.shell_started_at,
                ready_at,
                containment_create: Duration::from_micros(u64::from(ready.containment_create_us)),
                placement_broker_setup: Duration::from_micros(u64::from(
                    ready.placement_broker_setup_us,
                )),
                shell_spawn: Duration::from_micros(u64::from(ready.shell_spawn_us)),
                bootstrap_ready_wait: Duration::from_micros(u64::from(
                    ready.bootstrap_ready_wait_us,
                )),
            },
        )?;
        if let Some(memory) = self.snapshot_memory.as_ref() {
            memory.learn();
        }
        Ok(handle)
    }

    async fn wait_process(
        &self,
        mut handle: GuestProcessHandle,
        timeout: Duration,
    ) -> sandbox::Result<ProcessExit> {
        let operation = SandboxOperation::WaitProcess;
        let waiter = handle.take_waiter().ok_or_else(|| {
            Self::operation_error(
                operation,
                std::io::Error::new(
                    std::io::ErrorKind::ConnectionReset,
                    "start_process handle already consumed",
                ),
                self.has_backend_crashed(),
            )
        })?;
        // `wait_process` consumes the handle; an unclaimed stream receiver can no
        // longer be observed by the caller and would otherwise buffer forever.
        handle.drop_unclaimed_stdout();
        let mut wait = waiter.wait(timeout);

        tokio::select! {
            biased;
            result = &mut wait => {
                result.map_err(|e| Self::operation_error(operation, e, self.has_backend_crashed()))
            }
            () = wait_for_backend_crash(self.state_tx.subscribe()) => {
                Err(Self::backend_crashed_error(operation))
            }
        }
    }
}

fn storage_manifest_exec_result(result: GuestStorageManifestResult) -> ExecResult {
    ExecResult {
        termination: exec_termination_from_vsock_termination(result.termination),
        guest_duration_ms: Some(result.duration_ms),
        stdout: result.stdout,
        stderr: result.stderr,
        diagnostic: result.diagnostic,
        stdout_truncated: result.stdout_truncated,
        stderr_truncated: result.stderr_truncated,
    }
}

pub(crate) async fn validate_guest_home_drive(guest: &GuestControlClient) -> io::Result<()> {
    let result = guest
        .mount_home_drive(HOME_DRIVE_MOUNT_REQUEST_DEADLINE)
        .await?;
    if result.termination != (guest_control_proto::ExecTermination::Exited { exit_code: 0 }) {
        return Err(io::Error::other(format!(
            "home mount failed ({:?}): {} {}",
            result.termination,
            String::from_utf8_lossy(&result.stderr),
            result.diagnostic,
        )));
    }
    if result.stdout_truncated || result.stderr_truncated {
        return Err(io::Error::other(
            "home mount output exceeded the fixed capture bound",
        ));
    }
    Ok(())
}

fn home_drive_mount_exec_result(result: HomeDriveMountResult) -> ExecResult {
    ExecResult {
        termination: exec_termination_from_vsock_termination(result.termination),
        guest_duration_ms: Some(result.duration_ms),
        stdout: result.stdout,
        stderr: result.stderr,
        diagnostic: result.diagnostic,
        stdout_truncated: result.stdout_truncated,
        stderr_truncated: result.stderr_truncated,
    }
}

fn guest_state_restore_exec_result(result: GuestStateRestoreResult) -> ExecResult {
    ExecResult {
        termination: exec_termination_from_vsock_termination(result.termination),
        guest_duration_ms: Some(result.duration_ms),
        stdout: Vec::new(),
        stderr: result.stderr,
        diagnostic: result.diagnostic,
        stdout_truncated: false,
        stderr_truncated: result.stderr_truncated,
    }
}

enum ParkBoundaryGuardState {
    Closing,
    NormalOperationsFenced,
    GuestQuiesceStarted,
    ReadyForPark,
    Disarmed,
}

enum ParkNormalOperationFenceError {
    GuestUnavailable(io::Error),
    Rejected(NormalOperationFenceRejection),
    FinalOperation(io::Error),
}

struct ParkContext<'a, Fence> {
    coordinator: &'a ParkCoordinator,
    custody: Option<park_attempt::Attempt<Fence>>,
}

impl<'a, Fence> From<&'a ParkCoordinator> for ParkContext<'a, Fence> {
    fn from(coordinator: &'a ParkCoordinator) -> Self {
        Self {
            coordinator,
            custody: None,
        }
    }
}

struct ParkBoundaryGuard<Fence> {
    coordinator: ParkCoordinator,
    attempt: ParkAttempt,
    state: ParkBoundaryGuardState,
    normal_operations_fence: Option<Fence>,
    custody: Option<park_attempt::Attempt<Fence>>,
}

impl<Fence> ParkBoundaryGuard<Fence> {
    fn new(
        coordinator: ParkCoordinator,
        attempt: ParkAttempt,
        custody: Option<park_attempt::Attempt<Fence>>,
    ) -> Self {
        Self {
            coordinator,
            attempt,
            state: ParkBoundaryGuardState::Closing,
            normal_operations_fence: None,
            custody,
        }
    }

    fn mark_normal_operations_fenced(&mut self, fence: Fence) {
        if let Some(custody) = &self.custody {
            custody.retain_fence(fence);
        } else {
            self.normal_operations_fence = Some(fence);
        }
        self.state = ParkBoundaryGuardState::NormalOperationsFenced;
    }

    fn take_fence(&mut self) -> Option<Fence> {
        match &self.custody {
            Some(custody) => custody.take_fence(),
            None => self.normal_operations_fence.take(),
        }
    }

    fn mark_guest_quiesce_started(&mut self) {
        self.state = ParkBoundaryGuardState::GuestQuiesceStarted;
    }

    fn complete_prepare(&mut self) -> Result<(), PrepareParkError> {
        self.coordinator
            .complete_prepare_park(&self.attempt, PrepareParkEvidence::AgentQuiesced)?;
        self.state = ParkBoundaryGuardState::ReadyForPark;
        Ok(())
    }

    fn mark_dirty(mut self, reason: impl Into<String>) {
        self.coordinator.mark_dirty(DirtyReason::new(reason));
        self.state = ParkBoundaryGuardState::Disarmed;
    }

    fn mark_completed(mut self, completion: ParkCompletion) -> Result<Fence, PrepareParkError> {
        let result = match completion {
            ParkCompletion::FencedRunning { memory_ready } => self
                .coordinator
                .mark_fenced_running(&self.attempt, memory_ready),
            ParkCompletion::Parked => self.coordinator.mark_parked(&self.attempt),
        };
        match result {
            Ok(()) => {
                self.state = ParkBoundaryGuardState::Disarmed;
                match self.take_fence() {
                    Some(fence) => Ok(fence),
                    None => {
                        let reason =
                            DirtyReason::new("park completed without a normal-operation fence");
                        self.coordinator.mark_dirty(reason.clone());
                        Err(PrepareParkError::Dirty { reason })
                    }
                }
            }
            Err(error) => {
                let message = format!(
                    "park policy failed to mark parked after Firecracker park: {}",
                    prepare_park_error_message(&error)
                );
                self.coordinator
                    .mark_dirty(DirtyReason::new(message.clone()));
                self.state = ParkBoundaryGuardState::Disarmed;
                Err(error)
            }
        }
    }
}

impl<Fence> Drop for ParkBoundaryGuard<Fence> {
    fn drop(&mut self) {
        match self.state {
            ParkBoundaryGuardState::Closing => {
                let _ = self.coordinator.abort_prepare_park(&self.attempt);
            }
            ParkBoundaryGuardState::NormalOperationsFenced => {
                drop(self.take_fence());
                let _ = self.coordinator.abort_prepare_park(&self.attempt);
            }
            ParkBoundaryGuardState::GuestQuiesceStarted => {
                self.coordinator.mark_dirty(DirtyReason::new(
                    "park attempt dropped after guest quiesce started",
                ));
            }
            ParkBoundaryGuardState::ReadyForPark => {
                let message = "park attempt dropped after ReadyForPark";
                let reason = self.custody.as_ref().map_or_else(
                    || DirtyReason::new(message),
                    |custody| custody.cancellation_reason(message),
                );
                self.coordinator.mark_dirty(reason);
            }
            ParkBoundaryGuardState::Disarmed => {}
        }
    }
}

enum UnparkBoundaryGuardState {
    FirecrackerResumeStarted,
    FirecrackerResumed,
    Disarmed,
}

struct UnparkBoundaryGuard {
    coordinator: ParkCoordinator,
    state: UnparkBoundaryGuardState,
    attempt: Option<uuid::Uuid>,
}

impl UnparkBoundaryGuard {
    fn new(coordinator: ParkCoordinator, attempt: Option<uuid::Uuid>) -> Self {
        Self {
            coordinator,
            state: UnparkBoundaryGuardState::FirecrackerResumeStarted,
            attempt,
        }
    }

    fn mark_firecracker_resumed(&mut self) {
        self.state = UnparkBoundaryGuardState::FirecrackerResumed;
    }

    fn mark_dirty(mut self, reason: impl Into<String>) {
        self.coordinator.mark_dirty(DirtyReason::new(reason));
        self.state = UnparkBoundaryGuardState::Disarmed;
    }

    fn disarm(&mut self) {
        self.state = UnparkBoundaryGuardState::Disarmed;
    }
}

impl Drop for UnparkBoundaryGuard {
    fn drop(&mut self) {
        match self.state {
            UnparkBoundaryGuardState::FirecrackerResumeStarted => {
                self.coordinator.mark_dirty(DirtyReason::abandoned_native_transition(
                    "unpark attempt dropped during Firecracker resume before guest operations reopened",
                    self.attempt,
                ));
            }
            UnparkBoundaryGuardState::FirecrackerResumed => {
                self.coordinator.mark_dirty(DirtyReason::abandoned_native_transition(
                    "unpark attempt dropped after Firecracker resume before guest operations reopened",
                    self.attempt,
                ));
            }
            UnparkBoundaryGuardState::Disarmed => {}
        }
    }
}

fn release_park_state_for_termination<Fence>(
    is_parked: &mut bool,
    park_outcome: &mut Option<SandboxParkOutcome>,
    park_fence: &mut Option<Fence>,
) {
    *is_parked = false;
    *park_outcome = None;
    drop(park_fence.take());
}

async fn park_with_ready_for_park<Fence, Outcome, F, FF, Q, QF, P, PF>(
    log_id: &str,
    context: ParkContext<'_, Fence>,
    fence_normal_operations: F,
    quiesce_guest: Q,
    park_firecracker: P,
) -> sandbox::Result<(Fence, Outcome)>
where
    F: FnOnce() -> FF,
    FF: Future<Output = Result<Fence, ParkNormalOperationFenceError>>,
    Q: FnOnce() -> QF,
    QF: Future<Output = io::Result<()>>,
    P: FnOnce() -> PF,
    PF: Future<Output = sandbox::Result<Outcome>>,
{
    let (fence, outcome, ()) = park_with_ready_for_park_and_preparation(
        log_id,
        context,
        || async move { fence_normal_operations().await.map(|fence| (fence, ())) },
        quiesce_guest,
        park_firecracker,
    )
    .await?;
    Ok((fence, outcome))
}

async fn park_with_ready_for_park_and_preparation<
    Fence,
    Outcome,
    Preparation,
    F,
    FF,
    Q,
    QF,
    P,
    PF,
>(
    log_id: &str,
    context: ParkContext<'_, Fence>,
    fence_and_prepare: F,
    quiesce_guest: Q,
    park_firecracker: P,
) -> sandbox::Result<(Fence, Outcome, Preparation)>
where
    F: FnOnce() -> FF,
    FF: Future<Output = Result<(Fence, Preparation), ParkNormalOperationFenceError>>,
    Q: FnOnce() -> QF,
    QF: Future<Output = io::Result<()>>,
    P: FnOnce() -> PF,
    PF: Future<Output = sandbox::Result<Outcome>>,
{
    park_with_ready_for_park_and_preparation_with_observer(
        log_id,
        context,
        None,
        |_| ParkCompletion::Parked,
        fence_and_prepare,
        quiesce_guest,
        |timing, events| async move {
            let result = park_firecracker().await;
            (timing, events, result)
        },
    )
    .await
}

async fn park_with_ready_for_park_and_preparation_with_observer<
    'observer,
    Fence,
    Outcome,
    Preparation,
    F,
    FF,
    Q,
    QF,
    P,
    PF,
>(
    log_id: &str,
    context: ParkContext<'_, Fence>,
    observer: Option<&'observer mut dyn SandboxFinalExecParkObserver>,
    park_completion: fn(&Outcome) -> ParkCompletion,
    fence_and_prepare: F,
    quiesce_guest: Q,
    park_firecracker: P,
) -> sandbox::Result<(Fence, Outcome, Preparation)>
where
    F: FnOnce() -> FF,
    FF: Future<Output = Result<(Fence, Preparation), ParkNormalOperationFenceError>>,
    Q: FnOnce() -> QF,
    QF: Future<Output = io::Result<()>>,
    P: FnOnce(
        SandboxFinalExecParkTiming<'observer>,
        SandboxFinalExecParkSubstageEvents<'observer>,
    ) -> PF,
    PF: Future<
        Output = (
            SandboxFinalExecParkTiming<'observer>,
            SandboxFinalExecParkSubstageEvents<'observer>,
            sandbox::Result<Outcome>,
        ),
    >,
{
    let ParkContext {
        coordinator,
        custody,
    } = context;
    let mut timing = SandboxFinalExecParkTiming::new(observer);
    let preparation_started = Instant::now();
    info!(
        id = %log_id,
        transition = "park",
        phase = "prepare",
        "sandbox park lifecycle prepare started"
    );
    let attempt = match coordinator.begin_prepare_park() {
        Ok(attempt) => attempt,
        Err(error) => {
            let reason_kind = prepare_park_error_reason_kind(&error);
            let error_message = prepare_park_error_message(&error);
            if matches!(
                error,
                PrepareParkError::InvalidState { .. } | PrepareParkError::StaleAttempt { .. }
            ) {
                coordinator.mark_dirty(DirtyReason::new(format!(
                    "park policy failed to start park prepare: {}",
                    error_message
                )));
            }
            warn!(
                id = %log_id,
                transition = "park",
                phase = "prepare",
                reason_kind = reason_kind,
                error = %error_message,
                "sandbox park lifecycle prepare rejected"
            );
            timing.record(
                SandboxFinalExecParkStage::ReusePreparation,
                preparation_started,
                false,
            );
            return Err(prepare_park_error(SandboxIdleTransition::Park, error));
        }
    };
    let mut guard = ParkBoundaryGuard::new(coordinator.clone(), attempt, custody);

    info!(
        id = %log_id,
        transition = "park",
        phase = "normal_operations_fence",
        "sandbox park lifecycle normal-operation fence started"
    );
    let preparation = match fence_and_prepare().await {
        Ok((fence, preparation)) => {
            guard.mark_normal_operations_fenced(fence);
            preparation
        }
        Err(ParkNormalOperationFenceError::Rejected(NormalOperationFenceRejection::Busy)) => {
            warn!(
                id = %log_id,
                transition = "park",
                phase = "normal_operations_fence",
                reason_kind = "busy",
                "sandbox park lifecycle normal-operation fence rejected"
            );
            timing.record(
                SandboxFinalExecParkStage::ReusePreparation,
                preparation_started,
                false,
            );
            return Err(idle_transition_error(
                SandboxIdleTransition::Park,
                "normal operations busy while preparing park",
            ));
        }
        Err(ParkNormalOperationFenceError::Rejected(error)) => {
            let message = format!(
                "normal operation fence failed while preparing park: {}",
                normal_operation_fence_rejection_message(error)
            );
            warn!(
                id = %log_id,
                transition = "park",
                phase = "normal_operations_fence",
                reason_kind = normal_operation_fence_rejection_reason_kind(error),
                error = %message,
                "sandbox park lifecycle normal-operation fence failed"
            );
            guard.mark_dirty(message.clone());
            timing.record(
                SandboxFinalExecParkStage::ReusePreparation,
                preparation_started,
                false,
            );
            return Err(idle_transition_error(SandboxIdleTransition::Park, message));
        }
        Err(ParkNormalOperationFenceError::GuestUnavailable(error)) => {
            let message = format!("guest connection unavailable while fencing park: {error}");
            warn!(
                id = %log_id,
                transition = "park",
                phase = "normal_operations_fence",
                reason_kind = "protocol_or_transport",
                error = %error,
                "sandbox park lifecycle normal-operation fence failed"
            );
            guard.mark_dirty(message.clone());
            timing.record(
                SandboxFinalExecParkStage::ReusePreparation,
                preparation_started,
                false,
            );
            return Err(idle_transition_error(SandboxIdleTransition::Park, message));
        }
        Err(ParkNormalOperationFenceError::FinalOperation(error)) => {
            let message = format!("final guest operation failed while preparing park: {error}");
            warn!(
                id = %log_id,
                transition = "park",
                phase = "final_guest_operation",
                reason_kind = "protocol_or_transport",
                error = %error,
                "sandbox park lifecycle final guest operation failed"
            );
            guard.mark_dirty(message.clone());
            timing.record(
                SandboxFinalExecParkStage::ReusePreparation,
                preparation_started,
                false,
            );
            return Err(idle_transition_error(SandboxIdleTransition::Park, message));
        }
    };

    info!(
        id = %log_id,
        transition = "park",
        phase = "guest_quiesce",
        "sandbox park lifecycle guest quiesce started"
    );
    guard.mark_guest_quiesce_started();
    if let Err(error) = quiesce_guest().await {
        let message = format!("guest quiesce failed during park: {error}");
        warn!(
            id = %log_id,
            transition = "park",
            phase = "guest_quiesce",
            reason_kind = "protocol_or_transport",
            error = %error,
            "sandbox park lifecycle guest quiesce failed"
        );
        guard.mark_dirty(message.clone());
        timing.record(
            SandboxFinalExecParkStage::ReusePreparation,
            preparation_started,
            false,
        );
        return Err(idle_transition_error(SandboxIdleTransition::Park, message));
    }

    if let Err(error) = guard.complete_prepare() {
        let reason_kind = prepare_park_error_reason_kind(&error);
        let error_message = prepare_park_error_message(&error);
        let message = format!(
            "park policy failed to enter ReadyForPark: {}",
            error_message
        );
        warn!(
            id = %log_id,
            transition = "park",
            phase = "ready_for_park",
            reason_kind = reason_kind,
            error = %error_message,
            "sandbox park lifecycle failed to enter ReadyForPark"
        );
        guard.mark_dirty(message.clone());
        timing.record(
            SandboxFinalExecParkStage::ReusePreparation,
            preparation_started,
            false,
        );
        return Err(idle_transition_error(SandboxIdleTransition::Park, message));
    }

    timing.record(
        SandboxFinalExecParkStage::ReusePreparation,
        preparation_started,
        true,
    );
    info!(
        id = %log_id,
        transition = "park",
        phase = "ready_for_park",
        "sandbox park lifecycle ReadyForPark reached"
    );
    let physical_park_started = Instant::now();
    let observer = timing.observer.take();
    let events = SandboxFinalExecParkSubstageEvents::new(observer);
    let (mut timing, events, park_result) = park_firecracker(timing, events).await;
    timing.observer = events.into_observer();
    let outcome = match park_result {
        Ok(outcome) => {
            timing.record(
                SandboxFinalExecParkStage::PhysicalPark,
                physical_park_started,
                true,
            );
            outcome
        }
        Err(error) => {
            warn!(
                id = %log_id,
                transition = "park",
                phase = "firecracker_park",
                reason_kind = "firecracker",
                error = %error,
                "sandbox park lifecycle Firecracker park failed after ReadyForPark"
            );
            guard.mark_dirty(format!(
                "Firecracker park failed after ReadyForPark: {error}"
            ));
            timing.record(
                SandboxFinalExecParkStage::PhysicalPark,
                physical_park_started,
                false,
            );
            return Err(error);
        }
    };

    let completion = park_completion(&outcome);
    let fenced_running = matches!(completion, ParkCompletion::FencedRunning { .. });
    let normal_operations_fence = match guard.mark_completed(completion) {
        Ok(fence) => fence,
        Err(error) => {
            let reason_kind = prepare_park_error_reason_kind(&error);
            let error_message = prepare_park_error_message(&error);
            let message = format!(
                "park policy failed to mark parked after Firecracker park: {}",
                error_message
            );
            warn!(
                id = %log_id,
                transition = "park",
                phase = "parked",
                reason_kind = reason_kind,
                error = %error_message,
                "sandbox park lifecycle failed to mark parked"
            );
            return Err(idle_transition_error(SandboxIdleTransition::Park, message));
        }
    };

    info!(
        id = %log_id,
        transition = "park",
        phase = if fenced_running { "fenced_running" } else { "parked" },
        "sandbox park lifecycle transferred ownership"
    );
    Ok((normal_operations_fence, outcome, preparation))
}

async fn unpark_with_ready_for_operations<U, UF, R, RF, F>(
    log_id: &str,
    coordinator: &ParkCoordinator,
    unpark_firecracker: U,
    resume_guest: R,
    release_normal_operations_fence: F,
    attempt: Option<uuid::Uuid>,
) -> sandbox::Result<()>
where
    U: FnOnce() -> UF,
    UF: Future<Output = sandbox::Result<()>>,
    R: FnOnce() -> RF,
    RF: Future<Output = io::Result<()>>,
    F: FnOnce(),
{
    info!(
        id = %log_id,
        transition = "unpark",
        phase = "start",
        "sandbox unpark lifecycle started"
    );
    let pre_unpark_state = coordinator.state();
    if let Err(error) = ensure_parked_before_unpark(coordinator) {
        let reason_kind = match pre_unpark_state {
            CoordinatorState::Dirty { .. } => "dirty",
            _ => "invalid_state",
        };
        warn!(
            id = %log_id,
            transition = "unpark",
            phase = "start",
            reason_kind = reason_kind,
            error = %error,
            "sandbox unpark lifecycle rejected before Firecracker resume"
        );
        return Err(error);
    }

    let mut guard = UnparkBoundaryGuard::new(coordinator.clone(), attempt);
    if let Err(error) = unpark_firecracker().await {
        warn!(
            id = %log_id,
            transition = "unpark",
            phase = "firecracker_unpark",
            reason_kind = "firecracker",
            error = %error,
            "sandbox unpark lifecycle Firecracker unpark failed"
        );
        guard.disarm();
        return Err(error);
    }
    guard.mark_firecracker_resumed();

    info!(
        id = %log_id,
        transition = "unpark",
        phase = "firecracker_resumed",
        "sandbox unpark lifecycle Firecracker resumed"
    );
    if let Err(error) = resume_guest().await {
        let message = format!("guest resume failed during unpark: {error}");
        warn!(
            id = %log_id,
            transition = "unpark",
            phase = "guest_resume",
            reason_kind = "protocol_or_transport",
            error = %error,
            "sandbox unpark lifecycle guest resume failed"
        );
        guard.mark_dirty(message.clone());
        return Err(idle_transition_error(
            SandboxIdleTransition::Unpark,
            message,
        ));
    }

    release_normal_operations_fence();

    if let Err(error) = coordinator.reopen_after_unpark() {
        let reason_kind = prepare_park_error_reason_kind(&error);
        let error_message = prepare_park_error_message(&error);
        let message = format!(
            "park policy failed to reopen after unpark: {}",
            error_message
        );
        warn!(
            id = %log_id,
            transition = "unpark",
            phase = "ready_for_operations",
            reason_kind = reason_kind,
            error = %error_message,
            "sandbox unpark lifecycle failed to enter ReadyForOperations"
        );
        guard.mark_dirty(message.clone());
        return Err(idle_transition_error(
            SandboxIdleTransition::Unpark,
            message,
        ));
    }

    guard.disarm();
    info!(
        id = %log_id,
        transition = "unpark",
        phase = "ready_for_operations",
        "sandbox unpark lifecycle ReadyForOperations reached"
    );
    Ok(())
}

fn ensure_parked_before_unpark(coordinator: &ParkCoordinator) -> sandbox::Result<()> {
    match coordinator.state() {
        CoordinatorState::Parked | CoordinatorState::FencedRunning { .. } => Ok(()),
        CoordinatorState::Dirty { reason } => Err(idle_transition_error(
            SandboxIdleTransition::Unpark,
            format!("park policy dirty while unpark is starting: {reason}"),
        )),
        state => {
            let message = format!("park policy is {state:?} while unpark is starting");
            coordinator.mark_dirty(DirtyReason::new(message.clone()));
            Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                message,
            ))
        }
    }
}

fn ensure_park_noop_state(coordinator: &ParkCoordinator) -> sandbox::Result<()> {
    match coordinator.state() {
        CoordinatorState::Parked => Ok(()),
        CoordinatorState::Dirty { reason } => Err(idle_transition_error(
            SandboxIdleTransition::Park,
            format!("park policy dirty while park is a no-op: {reason}"),
        )),
        state => {
            let message = format!("park policy is {state:?} while park is a no-op");
            coordinator.mark_dirty(DirtyReason::new(message.clone()));
            Err(idle_transition_error(SandboxIdleTransition::Park, message))
        }
    }
}

fn ensure_unpark_noop_state(coordinator: &ParkCoordinator) -> sandbox::Result<()> {
    match coordinator.state() {
        CoordinatorState::Open => Ok(()),
        CoordinatorState::Dirty { reason } => Err(idle_transition_error(
            SandboxIdleTransition::Unpark,
            format!("park policy dirty while unpark is a no-op: {reason}"),
        )),
        state => {
            let message = format!("park policy is {state:?} while unpark is a no-op");
            coordinator.mark_dirty(DirtyReason::new(message.clone()));
            Err(idle_transition_error(
                SandboxIdleTransition::Unpark,
                message,
            ))
        }
    }
}

fn prepare_park_error(transition: SandboxIdleTransition, error: PrepareParkError) -> SandboxError {
    idle_transition_error(transition, prepare_park_error_message(&error))
}

fn prepare_park_error_message(error: &PrepareParkError) -> String {
    match error {
        PrepareParkError::Dirty { reason } => format!("park policy dirty: {reason}"),
        PrepareParkError::InvalidState { state } => {
            format!("park policy state {state:?} cannot continue park lifecycle")
        }
        PrepareParkError::StaleAttempt { attempt_id, state } => {
            format!("stale park attempt {attempt_id:?} while park policy is {state:?}")
        }
    }
}

fn prepare_park_error_reason_kind(error: &PrepareParkError) -> &'static str {
    match error {
        PrepareParkError::Dirty { .. } => "dirty",
        PrepareParkError::InvalidState { .. } => "invalid_state",
        PrepareParkError::StaleAttempt { .. } => "stale_attempt",
    }
}

fn normal_operation_fence_rejection_message(error: NormalOperationFenceRejection) -> &'static str {
    match error {
        NormalOperationFenceRejection::Busy => "normal operations busy",
        NormalOperationFenceRejection::AlreadyFenced => "normal operations already fenced",
        NormalOperationFenceRejection::NotParkable => "normal operations not parkable",
        NormalOperationFenceRejection::Closed => "guest connection closed",
    }
}

fn normal_operation_fence_rejection_reason_kind(
    error: NormalOperationFenceRejection,
) -> &'static str {
    match error {
        NormalOperationFenceRejection::Busy => "busy",
        NormalOperationFenceRejection::AlreadyFenced => "already_fenced",
        NormalOperationFenceRejection::NotParkable => "not_parkable",
        NormalOperationFenceRejection::Closed => "closed",
    }
}

fn idle_transition_error(
    transition: SandboxIdleTransition,
    message: impl Into<String>,
) -> SandboxError {
    SandboxError::IdleTransition {
        transition,
        message: message.into(),
    }
}

// -- idle transition helpers --
//
// Extracted from `impl Sandbox for FirecrackerSandbox` as free functions so
// that tests can drive them against a mock Unix-domain API socket without
// building a fully-initialised `FirecrackerSandbox` (which pulls in the
// network pool, NBD COW device, firecracker child process, etc.).

fn park_admission_action(outcome: &SandboxParkOutcome) -> &'static str {
    match outcome {
        SandboxParkOutcome::Reusable => "reuse",
        SandboxParkOutcome::NonReusable(_) => "reject_and_destroy",
    }
}

#[derive(Clone, Copy)]
enum ParkCompletion {
    Parked,
    FencedRunning { memory_ready: bool },
}

enum PhysicalParkOutcome {
    Terminal,
    Idle(SandboxParkOutcome),
    Handoff(SandboxFinalExecParkHandoffPoint),
}

impl PhysicalParkOutcome {
    fn completion(&self) -> ParkCompletion {
        match self {
            Self::Idle(_) => ParkCompletion::Parked,
            Self::Handoff(_) => ParkCompletion::FencedRunning {
                memory_ready: false,
            },
            Self::Terminal => ParkCompletion::FencedRunning { memory_ready: true },
        }
    }

    fn is_fenced_running(&self) -> bool {
        matches!(self, Self::Handoff(_) | Self::Terminal)
    }

    fn interruption_outcome(&self) -> Option<SandboxFinalExecParkSubstageOutcome> {
        match self {
            Self::Terminal => Some(SandboxFinalExecParkSubstageOutcome::AdmissionClosed),
            Self::Handoff(_) => Some(SandboxFinalExecParkSubstageOutcome::HandoffRequested),
            Self::Idle(_) => None,
        }
    }
}

fn park_exit_before_pause(
    handoff: Option<&SandboxFinalExecParkHandoff>,
    admission: Option<&dyn SandboxIdleAdmission>,
    point: SandboxFinalExecParkHandoffPoint,
) -> Option<PhysicalParkOutcome> {
    // Only an actual accepted successor can win over local idle closure.
    if handoff.is_some_and(SandboxFinalExecParkHandoff::accept_if_requested) {
        Some(PhysicalParkOutcome::Handoff(point))
    } else if admission.is_some_and(|gate| !gate.is_open()) {
        Some(PhysicalParkOutcome::Terminal)
    } else {
        None
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ParkMemoryPolicy {
    Reclaim,
    Preserve,
}

struct PhysicalParkRequest<'handoff> {
    guest: Arc<tokio::sync::Mutex<Option<Arc<GuestControlClient>>>>,
    handoff: Option<&'handoff SandboxFinalExecParkHandoff>,
    admission: Option<&'handoff dyn SandboxIdleAdmission>,
    pause_custody: Option<&'handoff park_attempt::Attempt<NormalOperationFence>>,
    memory_policy: ParkMemoryPolicy,
    state_rx: watch::Receiver<SandboxState>,
}

async fn park_inner_with_guest_and_handoff<'observer>(
    is_parked: &mut bool,
    memory_mb: u32,
    api_sock: &std::path::Path,
    log_id: &str,
    request: PhysicalParkRequest<'_>,
    mut events: SandboxFinalExecParkSubstageEvents<'observer>,
) -> (
    SandboxFinalExecParkSubstageEvents<'observer>,
    sandbox::Result<PhysicalParkOutcome>,
) {
    let PhysicalParkRequest {
        guest,
        handoff,
        admission,
        pause_custody,
        memory_policy,
        state_rx,
    } = request;
    if *is_parked {
        return (
            events,
            Ok(PhysicalParkOutcome::Idle(SandboxParkOutcome::Reusable)),
        );
    }

    let target = memory_mb.saturating_sub(balloon::MIN_GUEST_MIB);
    let client = match ApiClient::new(api_sock) {
        Ok(client) => client,
        Err(e) => {
            events.record(
                SandboxFinalExecParkSubstage::BalloonSetup,
                Duration::ZERO,
                false,
                Some(SandboxFinalExecParkSubstageOutcome::Failed),
            );
            return (
                events,
                Err(SandboxError::IdleTransition {
                    transition: SandboxIdleTransition::Park,
                    message: format!("create API client: {e}"),
                }),
            );
        }
    };

    let reclaim_memory = target > 0 && memory_policy == ParkMemoryPolicy::Reclaim;
    let mut outcome = if reclaim_memory {
        // Lifecycle code is the sole balloon writer. A failed inflate/pause
        // leaves is_parked false; the caller destroys the incomplete sandbox.
        let balloon_setup_started = Instant::now();

        if let Some(outcome) = park_exit_before_pause(
            handoff,
            admission,
            SandboxFinalExecParkHandoffPoint::BeforeBalloon,
        ) {
            events.record(
                SandboxFinalExecParkSubstage::BalloonSetup,
                balloon_setup_started.elapsed(),
                true,
                outcome.interruption_outcome(),
            );
            events.record(
                SandboxFinalExecParkSubstage::BalloonSettle,
                Duration::ZERO,
                true,
                Some(SandboxFinalExecParkSubstageOutcome::Skipped),
            );
            outcome
        } else {
            if let Err(e) = client.patch_balloon(target).await {
                events.record(
                    SandboxFinalExecParkSubstage::BalloonSetup,
                    balloon_setup_started.elapsed(),
                    false,
                    Some(SandboxFinalExecParkSubstageOutcome::Failed),
                );
                return (
                    events,
                    Err(SandboxError::IdleTransition {
                        transition: SandboxIdleTransition::Park,
                        message: format!("balloon inflate: {e}"),
                    }),
                );
            }
            events.record(
                SandboxFinalExecParkSubstage::BalloonSetup,
                balloon_setup_started.elapsed(),
                true,
                None,
            );

            // Wait for the guest to inflate the balloon close enough before
            // pausing vCPUs. The guest balloon driver needs running vCPUs to
            // process the inflate — pausing immediately would negate the memory
            // savings.
            let balloon_settle_started = Instant::now();
            let settle_result = wait_for_balloon_with_optional_handoff(
                &client,
                target,
                log_id,
                Some(&guest),
                handoff,
                admission,
            )
            .await;
            match settle_result {
                BalloonSettleWaitResult::AdmissionClosed => {
                    events.record(
                        SandboxFinalExecParkSubstage::BalloonSettle,
                        balloon_settle_started.elapsed(),
                        true,
                        Some(SandboxFinalExecParkSubstageOutcome::AdmissionClosed),
                    );
                    PhysicalParkOutcome::Terminal
                }
                BalloonSettleWaitResult::Handoff => {
                    events.record(
                        SandboxFinalExecParkSubstage::BalloonSettle,
                        balloon_settle_started.elapsed(),
                        true,
                        Some(SandboxFinalExecParkSubstageOutcome::HandoffRequested),
                    );
                    PhysicalParkOutcome::Handoff(
                        SandboxFinalExecParkHandoffPoint::DuringBalloonSettle,
                    )
                }
                BalloonSettleWaitResult::Settled(BalloonSettleResult {
                    mut park_outcome,
                    telemetry_outcome,
                }) => {
                    match &mut park_outcome {
                        SandboxParkOutcome::NonReusable(
                            SandboxParkNonReusableReason::SevereMemoryRetention(diagnostics),
                        ) => {
                            if diagnostics.guest_memory_snapshot.is_none() {
                                diagnostics.guest_memory_snapshot_attempted = true;
                                diagnostics.guest_memory_snapshot =
                                    terminal_guest_memory_snapshot(&guest, log_id).await;
                            }
                        }
                        SandboxParkOutcome::Reusable => {}
                    }
                    events.record(
                        SandboxFinalExecParkSubstage::BalloonSettle,
                        balloon_settle_started.elapsed(),
                        true,
                        Some(telemetry_outcome),
                    );
                    PhysicalParkOutcome::Idle(park_outcome)
                }
            }
        }
    } else {
        let outcome = park_exit_before_pause(
            handoff,
            admission,
            SandboxFinalExecParkHandoffPoint::BeforeBalloon,
        )
        .unwrap_or(PhysicalParkOutcome::Idle(SandboxParkOutcome::Reusable));
        events.record(
            SandboxFinalExecParkSubstage::BalloonSetup,
            Duration::ZERO,
            true,
            outcome
                .interruption_outcome()
                .or(Some(SandboxFinalExecParkSubstageOutcome::Skipped)),
        );
        events.record(
            SandboxFinalExecParkSubstage::BalloonSettle,
            Duration::ZERO,
            true,
            Some(SandboxFinalExecParkSubstageOutcome::Skipped),
        );
        outcome
    };

    // Target writes remain owned by this future. Never drop a mutating PATCH
    // when demand arrives: finish reversing the target before transferring.
    // Preserve rejection diagnostics from the positive-target settle boundary.
    let reusable = matches!(
        outcome,
        PhysicalParkOutcome::Idle(SandboxParkOutcome::Reusable)
    );
    if memory_mb > balloon::MIN_GUEST_MIB
        && ((reclaim_memory && reusable) || outcome.is_fenced_running())
    {
        let deflate_started = Instant::now();
        if let Err(error) = client.patch_balloon(0).await {
            events.record(
                SandboxFinalExecParkSubstage::BalloonDeflate,
                deflate_started.elapsed(),
                false,
                Some(SandboxFinalExecParkSubstageOutcome::Failed),
            );
            return (
                events,
                Err(idle_transition_error(
                    SandboxIdleTransition::Park,
                    format!("balloon deflate before park: {error}"),
                )),
            );
        }
        // Terminal cleanup still needs the existing exact-zero observation.
        // Keep its original park deadline and owner; do not repeat target
        // reversal or shorten this to the foreground activation deadline.
        if reusable || matches!(outcome, PhysicalParkOutcome::Terminal) {
            let wait =
                balloon::wait_for_deflation(&client, state_rx, log_id, SandboxIdleTransition::Park);
            tokio::pin!(wait);
            let result = if reusable && let Some(handoff) = handoff {
                tokio::select! {
                    biased;
                    accepted = handoff.wait_and_accept() => {
                        if accepted {
                            outcome = PhysicalParkOutcome::Handoff(SandboxFinalExecParkHandoffPoint::DuringDeflation);
                            None
                        } else {
                            Some(wait.await)
                        }
                    }
                    result = &mut wait => Some(result),
                }
            } else {
                Some(wait.await)
            };
            match result {
                Some(Err(error)) => {
                    events.record(
                        SandboxFinalExecParkSubstage::BalloonDeflate,
                        deflate_started.elapsed(),
                        false,
                        Some(SandboxFinalExecParkSubstageOutcome::Failed),
                    );
                    return (events, Err(error));
                }
                Some(Ok(())) => {}
                None => {}
            }
        }
        events.record(
            SandboxFinalExecParkSubstage::BalloonDeflate,
            deflate_started.elapsed(),
            true,
            outcome.interruption_outcome(),
        );
    }
    // This is the last demand check before committing pause. A later request
    // receives the fully parked candidate through the existing delivery path.
    if matches!(
        outcome,
        PhysicalParkOutcome::Idle(SandboxParkOutcome::Reusable)
    ) && let Some(exit) = park_exit_before_pause(
        handoff,
        admission,
        SandboxFinalExecParkHandoffPoint::DuringDeflation,
    ) {
        outcome = exit;
    }
    if outcome.is_fenced_running() {
        events.record(
            SandboxFinalExecParkSubstage::VcpuPause,
            Duration::ZERO,
            true,
            Some(SandboxFinalExecParkSubstageOutcome::Skipped),
        );
        info!(id = %log_id, outcome = ?outcome.interruption_outcome(), "sandbox retained running and fenced after idle park");
        return (events, Ok(outcome));
    }

    // Pause vCPUs to eliminate idle CPU overhead (timer ticks, kernel
    // scheduling). Small VMs and blank preparation skip idle inflation
    // but still pause — timer ticks waste CPU regardless of memory size.
    let vcpu_pause_started = Instant::now();
    let pause_result = match (&outcome, pause_custody) {
        (PhysicalParkOutcome::Idle(outcome), Some(custody)) => {
            custody.pause(client, outcome.clone()).await
        }
        _ => client.pause().await.map_err(io::Error::other),
    };
    if let Err(e) = pause_result {
        events.record(
            SandboxFinalExecParkSubstage::VcpuPause,
            vcpu_pause_started.elapsed(),
            false,
            Some(SandboxFinalExecParkSubstageOutcome::Failed),
        );
        return (
            events,
            Err(SandboxError::IdleTransition {
                transition: SandboxIdleTransition::Park,
                message: format!("vm pause: {e}"),
            }),
        );
    }
    events.record(
        SandboxFinalExecParkSubstage::VcpuPause,
        vcpu_pause_started.elapsed(),
        true,
        None,
    );

    *is_parked = true;
    match &outcome {
        PhysicalParkOutcome::Handoff(_) | PhysicalParkOutcome::Terminal => {
            info!(id = %log_id, "sandbox park transition completed");
        }
        PhysicalParkOutcome::Idle(_) if reclaim_memory => {
            info!(
                id = %log_id,
                target_mib = target,
                admission_action = physical_park_admission_action(&outcome),
                "sandbox parked (balloon settled, vCPUs paused)"
            );
        }
        PhysicalParkOutcome::Idle(_) => {
            info!(
                id = %log_id,
                admission_action = physical_park_admission_action(&outcome),
                "sandbox parked (vCPUs paused, balloon skipped)"
            );
        }
    }
    (events, Ok(outcome))
}

fn physical_park_admission_action(outcome: &PhysicalParkOutcome) -> &'static str {
    match outcome {
        PhysicalParkOutcome::Idle(outcome) => park_admission_action(outcome),
        PhysicalParkOutcome::Handoff(_) => "exact_handoff",
        PhysicalParkOutcome::Terminal => "terminal_cleanup",
    }
}

async fn park_inner_with_guest<'observer>(
    is_parked: &mut bool,
    memory_mb: u32,
    api_sock: &std::path::Path,
    log_id: &str,
    request: PhysicalParkRequest<'_>,
    events: SandboxFinalExecParkSubstageEvents<'observer>,
) -> (
    SandboxFinalExecParkSubstageEvents<'observer>,
    sandbox::Result<SandboxParkOutcome>,
) {
    let (events, result) =
        park_inner_with_guest_and_handoff(is_parked, memory_mb, api_sock, log_id, request, events)
            .await;
    let result = result.and_then(|outcome| match outcome {
        PhysicalParkOutcome::Idle(outcome) => Ok(outcome),
        PhysicalParkOutcome::Handoff(_) | PhysicalParkOutcome::Terminal => {
            Err(idle_transition_error(
                SandboxIdleTransition::Park,
                "provider accepted a handoff without a handoff signal",
            ))
        }
    });
    (events, result)
}

#[cfg(test)]
async fn park_inner(
    is_parked: &mut bool,
    memory_mb: u32,
    api_sock: &std::path::Path,
    log_id: &str,
) -> sandbox::Result<SandboxParkOutcome> {
    let (_state_tx, state_rx) = watch::channel(SandboxState::Running);
    let (_, result) = park_inner_with_guest(
        is_parked,
        memory_mb,
        api_sock,
        log_id,
        PhysicalParkRequest {
            guest: Arc::new(tokio::sync::Mutex::new(None)),
            handoff: None,
            admission: None,
            pause_custody: None,
            memory_policy: ParkMemoryPolicy::Reclaim,
            state_rx,
        },
        SandboxFinalExecParkSubstageEvents::new(None),
    )
    .await;
    result
}

fn record_native_unpark_stage(
    stages: &Mutex<Vec<unpark_attempt::UnparkStageTiming>>,
    stage: SandboxUnparkStage,
    duration: Duration,
    success: bool,
    outcome: Option<SandboxUnparkStageOutcome>,
) {
    stages
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .push(unpark_attempt::UnparkStageTiming {
            stage,
            duration,
            success,
            outcome,
        });
}

struct UnparkNativeRequest<'a> {
    fenced_running: bool,
    memory_mb: u32,
    park_outcome: Option<&'a SandboxParkOutcome>,
    api_sock: &'a std::path::Path,
    state_rx: watch::Receiver<SandboxState>,
    log_id: &'a str,
}

#[cfg(test)]
async fn unpark_inner(
    is_parked: &mut bool,
    memory_mb: u32,
    park_outcome: Option<&SandboxParkOutcome>,
    api_sock: &std::path::Path,
    state_rx: watch::Receiver<SandboxState>,
    log_id: &str,
) -> sandbox::Result<()> {
    let native_stages = Mutex::new(Vec::new());
    unpark_inner_observed(
        is_parked,
        UnparkNativeRequest {
            fenced_running: false,
            memory_mb,
            park_outcome,
            api_sock,
            state_rx,
            log_id,
        },
        &native_stages,
    )
    .await
}

async fn unpark_inner_observed(
    is_parked: &mut bool,
    request: UnparkNativeRequest<'_>,
    native_stages: &Mutex<Vec<unpark_attempt::UnparkStageTiming>>,
) -> sandbox::Result<()> {
    let UnparkNativeRequest {
        fenced_running,
        memory_mb,
        park_outcome,
        api_sock,
        state_rx,
        log_id,
    } = request;
    // Resume vCPUs before any balloon work — the guest needs running
    // vCPUs to process the deflate PATCH.
    let mut client = None;
    if *is_parked {
        let started = Instant::now();
        let api_client = match ApiClient::new(api_sock) {
            Ok(api_client) => api_client,
            Err(e) => {
                record_native_unpark_stage(
                    native_stages,
                    SandboxUnparkStage::VmmResume,
                    started.elapsed(),
                    false,
                    Some(SandboxUnparkStageOutcome::Failed),
                );
                return Err(SandboxError::IdleTransition {
                    transition: SandboxIdleTransition::Unpark,
                    message: format!("create API client: {e}"),
                });
            }
        };
        if let Err(e) = api_client.resume().await {
            record_native_unpark_stage(
                native_stages,
                SandboxUnparkStage::VmmResume,
                started.elapsed(),
                false,
                Some(SandboxUnparkStageOutcome::Failed),
            );
            return Err(SandboxError::IdleTransition {
                transition: SandboxIdleTransition::Unpark,
                message: format!("vm resume: {e}"),
            });
        }
        record_native_unpark_stage(
            native_stages,
            SandboxUnparkStage::VmmResume,
            started.elapsed(),
            true,
            None,
        );
        client = Some(api_client);
    } else {
        let outcome = if fenced_running {
            SandboxUnparkStageOutcome::FencedRunning
        } else {
            SandboxUnparkStageOutcome::Skipped
        };
        record_native_unpark_stage(
            native_stages,
            SandboxUnparkStage::VmmResume,
            Duration::ZERO,
            true,
            Some(outcome),
        );
    }

    // Reusable park already completed deflation before pausing, or never
    // inflated for blank preparation. Nothing changes the target while idle.
    // Running handoffs and non-reusable cleanup still need physical readiness.
    if memory_mb > balloon::MIN_GUEST_MIB
        && !matches!(park_outcome, Some(SandboxParkOutcome::Reusable))
    {
        let started = Instant::now();
        let api_client = match client {
            Some(api_client) => api_client,
            None => match ApiClient::new(api_sock) {
                Ok(api_client) => api_client,
                Err(e) => {
                    record_native_unpark_stage(
                        native_stages,
                        SandboxUnparkStage::BalloonDeflate,
                        started.elapsed(),
                        false,
                        Some(SandboxUnparkStageOutcome::Failed),
                    );
                    return Err(SandboxError::IdleTransition {
                        transition: SandboxIdleTransition::Unpark,
                        message: format!("create API client: {e}"),
                    });
                }
            },
        };
        // Propagate deflate failure rather than swallow it. On a healthy
        // Firecracker, PATCH /balloon doesn't return transient errors —
        // any failure here (Connect / Http / Other) strongly suggests FC
        // is dead or unhealthy. Symmetric with park's failure mode: the
        // caller (runner take-site) destroys the sandbox and falls
        // through to fresh-create. Leaving is_parked=true
        // is safe: the sandbox is about to be dropped; a hypothetical retry
        // would re-enter this branch and attempt deflate again.
        if let Err(e) = api_client.patch_balloon(0).await {
            record_native_unpark_stage(
                native_stages,
                SandboxUnparkStage::BalloonDeflate,
                started.elapsed(),
                false,
                Some(SandboxUnparkStageOutcome::Failed),
            );
            return Err(SandboxError::IdleTransition {
                transition: SandboxIdleTransition::Unpark,
                message: format!("balloon deflate: {e}"),
            });
        }

        // A successful target PATCH alone does not return physical memory.
        // Keep operations fenced until the Guest reports zero held pages.
        if let Err(e) = balloon::wait_for_unpark_deflation(&api_client, state_rx, log_id).await {
            record_native_unpark_stage(
                native_stages,
                SandboxUnparkStage::BalloonDeflate,
                started.elapsed(),
                false,
                Some(SandboxUnparkStageOutcome::Failed),
            );
            return Err(e);
        }
        record_native_unpark_stage(
            native_stages,
            SandboxUnparkStage::BalloonDeflate,
            started.elapsed(),
            true,
            None,
        );
    } else {
        record_native_unpark_stage(
            native_stages,
            SandboxUnparkStage::BalloonDeflate,
            Duration::ZERO,
            true,
            Some(SandboxUnparkStageOutcome::Skipped),
        );
    }

    *is_parked = false;
    info!(id = %log_id, "sandbox unparked (vCPUs resumed)");
    Ok(())
}

#[cfg(test)]
mod tests;
