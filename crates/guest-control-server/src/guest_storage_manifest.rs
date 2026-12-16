mod concurrency;

use self::concurrency::{BatchConcurrencyMeta, can_execute_concurrently, extract_concurrency_meta};
use bytes::Bytes;
use guest_contracts::agent_instructions::InstructionOperation;
use guest_contracts::storage_files;
use guest_contracts::storage_resources::StorageResourceUsage;
use serde::{Serialize, Serializer};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use guest_control_proto::{ExecTermination, GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES, MSG_ERROR};

use crate::contained_command::{
    CommandStdio, ContainedChild as Child, ContainedCommand as Command, ContainedCommandExt,
};
use crate::drain::{BoundedDrainHandle, DrainCancellation};
use crate::error::to_io_error;
use crate::helper_input::FixedInputWriter;
use crate::helper_output::{CapturedHelperOutput, captured_or_empty};
use crate::helper_program::TestHelperProgram;
use crate::log::log;
use crate::process::kill_and_reap_child;
use crate::process_containment::{
    ExecProcessContainment, ProcessContainmentCleanupMode, ProcessContainmentError,
    ProcessContainmentMode,
};
use crate::quiesce::{AcquireOperationError, OperationGuard, OperationState};
use crate::wait::{WaitOutcome, collect_bounded_output, wait_for_helper_with_group_cleanup};
use crate::worker_ownership::ShutdownConnectionOnDrop;
use crate::writer::GuestWriter;

pub(crate) const PREDECESSOR_STORAGE_MANIFEST_FAILED: &str = "predecessor storage manifest failed";

pub(crate) enum GuestStorageManifestSubmitError {
    Quiescing,
    Busy,
    PredecessorFailed,
    InvalidPredecessor,
    Disconnected,
    Start(io::Error),
}

const THREAD_WORKER: &str = "gctl-store";
const THREAD_CONCURRENT_WORKER: &str = "gctl-store-2";
const THREAD_STDIN: &str = "gctl-store-in";
const THREAD_STDOUT: &str = "gctl-store-out";
const THREAD_STDERR: &str = "gctl-store-err";
// Run concurrent decoded follow-up batches (`0x2B`) at the minimum Linux cgroup v2
// `cpu.weight` (1 vs the primary batch's default 100). CFS remains work-conserving so
// the follow-up still saturates idle vCPUs while yielding immediately whenever the
// critical-path primary batch needs CPU.
const CONCURRENT_STORAGE_CPU_WEIGHT: u64 = 1;
#[cfg(target_os = "linux")]
pub(crate) const SEALED_STORAGE_MIN_BYTES: usize = 256 * 1024;
// Bound the copy from owned bytes into the helper's sealed stdin.
#[cfg(target_os = "linux")]
const SEALED_STORAGE_MAX_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone)]
pub(crate) enum GuestStorageManifestProgram {
    Production,
    Test(TestHelperProgram),
    TestResources {
        program: TestHelperProgram,
        resource_path: PathBuf,
    },
}

impl GuestStorageManifestProgram {
    pub(crate) fn production() -> Self {
        Self::Production
    }

    #[cfg(target_os = "linux")]
    pub(crate) fn is_production(&self) -> bool {
        matches!(self, Self::Production)
    }

    pub(crate) fn for_test(path: PathBuf) -> Self {
        Self::Test(TestHelperProgram::new(path))
    }

    pub(crate) fn for_test_resources(program: PathBuf, resource_path: PathBuf) -> Self {
        Self::TestResources {
            program: TestHelperProgram::new(program),
            resource_path,
        }
    }

    pub(crate) fn for_test_timeout(
        program: PathBuf,
        resource_path: Option<PathBuf>,
        timeout_gate: mpsc::SyncSender<u32>,
    ) -> Self {
        let program = TestHelperProgram::with_timeout_gate(program, timeout_gate);
        match resource_path {
            Some(resource_path) => Self::TestResources {
                program,
                resource_path,
            },
            None => Self::Test(program),
        }
    }

    fn path(&self) -> &Path {
        match self {
            Self::Production => Path::new(guest_contracts::guest_binary::STORAGE_APPLY_PATH),
            Self::Test(program) | Self::TestResources { program, .. } => program.path(),
        }
    }

    fn await_test_timeout_gate(&self, child_id: u32) {
        match self {
            Self::Production => {}
            Self::Test(program) | Self::TestResources { program, .. } => {
                program.await_timeout_gate(child_id);
            }
        }
    }

    fn create_containment(
        &self,
        seq: u32,
        mode: ProcessContainmentMode,
        run_id: &str,
        collect_resources: bool,
        cpu_weight: Option<u64>,
    ) -> Result<ExecProcessContainment, ProcessContainmentError> {
        if let Self::TestResources { resource_path, .. } = self {
            return Ok(ExecProcessContainment::for_test_storage_resources(
                resource_path.clone(),
                run_id,
                seq,
            ));
        }
        ExecProcessContainment::create_with_cpu_weight(
            seq,
            mode,
            guest_control_proto::ExecProcessRole::Workload,
            cpu_weight,
        )
        .map(|containment| {
            if collect_resources {
                containment.with_storage_resources(run_id, seq)
            } else {
                containment
            }
        })
    }
}

pub(crate) enum StorageInput {
    Bytes(Bytes),
    #[cfg(target_os = "linux")]
    Sealed(std::fs::File),
}

struct GuestStorageManifestRequest {
    instruction_operation: Option<InstructionOperation>,
    seq: u32,
    timeout_ms: u32,
    run_id: String,
    runtime_dir: String,
    input: StorageInput,
    concurrency_meta: Option<Arc<BatchConcurrencyMeta>>,
    request_ownership_us: Option<u64>,
    enqueue_ready: Instant,
    operation_guard: OperationGuard,
}

impl GuestStorageManifestRequest {
    fn allow_pipeline(&self) -> bool {
        self.instruction_operation.is_none()
    }
}

enum ActiveState {
    Pending(GuestStorageManifestRequest),
    Running {
        seq: u32,
        allow_pipeline: bool,
        concurrency_meta: Option<Arc<BatchConcurrencyMeta>>,
    },
    Aborting {
        seq: u32,
    },
}

enum ConcurrentState {
    Pending(GuestStorageManifestRequest),
    Running,
    Aborting,
}

enum ConcurrentWork {
    Run(GuestStorageManifestRequest),
    Abort(GuestStorageManifestRequest),
}

#[derive(Clone, Copy)]
struct CompletedSlot {
    seq: u32,
    succeeded: bool,
}

#[derive(Default)]
struct StoragePipelineState {
    active: Option<ActiveState>,
    queued: Option<GuestStorageManifestRequest>,
    concurrent: Option<ConcurrentState>,
    finished_primary: Option<bool>,
    finished_concurrent: Option<CompletedSlot>,
    last_completed: Option<CompletedSlot>,
    closed: bool,
}

impl StoragePipelineState {
    fn has_in_flight_work(&self) -> bool {
        self.active.is_some()
            || self.queued.is_some()
            || self.concurrent.is_some()
            || self.finished_primary.is_some()
            || self.finished_concurrent.is_some()
    }
}

#[derive(Default)]
struct StoragePipelineShared {
    state: Mutex<StoragePipelineState>,
    condvar: Condvar,
    concurrent_condvar: Condvar,
}

impl StoragePipelineShared {
    fn take_pending_request(&self) -> Option<GuestStorageManifestRequest> {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        loop {
            if state.closed {
                return None;
            }
            if let Some(active) = state.active.take() {
                match active {
                    ActiveState::Pending(request) => {
                        state.active = Some(ActiveState::Running {
                            seq: request.seq,
                            allow_pipeline: request.allow_pipeline(),
                            concurrency_meta: request.concurrency_meta.clone(),
                        });
                        return Some(request);
                    }
                    other => {
                        state.active = Some(other);
                    }
                }
            }
            state = self
                .condvar
                .wait(state)
                .unwrap_or_else(|error| error.into_inner());
        }
    }

    fn take_pending_concurrent(&self) -> Option<ConcurrentWork> {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        loop {
            if state.closed {
                return None;
            }
            if let Some(concurrent) = state.concurrent.take() {
                match concurrent {
                    ConcurrentState::Pending(request) => {
                        if state.finished_primary == Some(false) {
                            state.concurrent = Some(ConcurrentState::Aborting);
                            return Some(ConcurrentWork::Abort(request));
                        }
                        state.concurrent = Some(ConcurrentState::Running);
                        return Some(ConcurrentWork::Run(request));
                    }
                    other => {
                        state.concurrent = Some(other);
                    }
                }
            }
            state = self
                .concurrent_condvar
                .wait(state)
                .unwrap_or_else(|error| error.into_inner());
        }
    }

    fn close_and_clear(&self) {
        let (pending_active, pending_queued, pending_concurrent) = {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            state.closed = true;
            state.last_completed = None;
            state.finished_primary = None;
            state.finished_concurrent = None;
            let pending_active = match state.active.take() {
                Some(ActiveState::Pending(request)) => Some(request),
                Some(ActiveState::Running { .. } | ActiveState::Aborting { .. }) | None => None,
            };
            let pending_queued = state.queued.take();
            let pending_concurrent = match state.concurrent.take() {
                Some(ConcurrentState::Pending(request)) => Some(request),
                Some(ConcurrentState::Running | ConcurrentState::Aborting) | None => None,
            };
            self.condvar.notify_all();
            self.concurrent_condvar.notify_all();
            (pending_active, pending_queued, pending_concurrent)
        };
        drop(pending_active);
        drop(pending_queued);
        drop(pending_concurrent);
    }
}

#[derive(Clone)]
struct GuestStorageManifestWorkerContext {
    program: GuestStorageManifestProgram,
    process_containment_mode: ProcessContainmentMode,
    drain_deadline: Duration,
}

/// Bounded 2-worker storage manifest executor (primary + lazy concurrent decoded worker).
///
/// Lock order is strictly acyclic:
/// `worker_thread > concurrent_worker_thread > writer.stream > pipeline.state > operation_state.inner`.
pub(crate) struct GuestStorageManifestWorker {
    shared: Arc<StoragePipelineShared>,
    worker_thread: Mutex<Option<JoinHandle<()>>>,
    concurrent_worker_thread: Mutex<Option<JoinHandle<()>>>,
    writer: GuestWriter,
    connection_cancel: Arc<AtomicBool>,
    context: GuestStorageManifestWorkerContext,
}

impl GuestStorageManifestWorker {
    pub(crate) fn start(
        writer: GuestWriter,
        connection_cancel: Arc<AtomicBool>,
        program: GuestStorageManifestProgram,
        process_containment_mode: ProcessContainmentMode,
        drain_deadline: Duration,
    ) -> Self {
        Self {
            shared: Arc::new(StoragePipelineShared::default()),
            worker_thread: Mutex::new(None),
            concurrent_worker_thread: Mutex::new(None),
            writer,
            connection_cancel,
            context: GuestStorageManifestWorkerContext {
                program,
                process_containment_mode,
                drain_deadline,
            },
        }
    }

    pub(crate) fn submit_primary(
        &self,
        submission: GuestStorageManifestSubmission<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
        operation_state: &OperationState,
    ) -> Result<(), GuestStorageManifestSubmitError> {
        {
            let state = self
                .shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            if state.closed {
                return Err(GuestStorageManifestSubmitError::Disconnected);
            }
            if state.has_in_flight_work() {
                return Err(GuestStorageManifestSubmitError::Busy);
            }
        }

        let ownership_started = Instant::now();
        self.ensure_worker_started()?;
        let concurrency_meta = if submission.instruction_operation.is_none() {
            extract_concurrency_meta(submission.manifest_json, false).map(Arc::new)
        } else {
            None
        };
        let prepared = prepare_request_fields(
            submission,
            retain_manifest,
            concurrency_meta,
            ownership_started,
        );

        let mut state = self
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if state.closed {
            return Err(GuestStorageManifestSubmitError::Disconnected);
        }
        if state.has_in_flight_work() {
            return Err(GuestStorageManifestSubmitError::Busy);
        }
        let operation_guard =
            operation_state
                .acquire()
                .map_err(|AcquireOperationError::Quiescing| {
                    GuestStorageManifestSubmitError::Quiescing
                })?;
        state.last_completed = None;
        state.active = Some(ActiveState::Pending(prepared.into_request(operation_guard)));
        self.shared.condvar.notify_one();
        Ok(())
    }

    pub(crate) fn submit_next(
        &self,
        after_seq: u32,
        submission: GuestStorageManifestSubmission<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
        operation_state: &OperationState,
    ) -> Result<(), GuestStorageManifestSubmitError> {
        if submission.seq == after_seq {
            return Err(GuestStorageManifestSubmitError::InvalidPredecessor);
        }
        {
            let state = self
                .shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            check_next_admission(&state, after_seq)?;
        }

        let ownership_started = Instant::now();
        self.ensure_worker_started()?;
        let concurrency_meta =
            extract_concurrency_meta(submission.manifest_json, false).map(Arc::new);
        let prepared = prepare_request_fields(
            submission,
            retain_manifest,
            concurrency_meta,
            ownership_started,
        );

        let mut state = self
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let placement = check_next_admission(&state, after_seq)?;
        let operation_guard =
            operation_state
                .acquire()
                .map_err(|AcquireOperationError::Quiescing| {
                    GuestStorageManifestSubmitError::Quiescing
                })?;
        let request = prepared.into_request(operation_guard);
        match placement {
            NextPlacement::QueueBehindActive { .. } => {
                state.queued = Some(request);
            }
            NextPlacement::StartAfterCompleted => {
                state.last_completed = None;
                state.active = Some(ActiveState::Pending(request));
                self.shared.condvar.notify_one();
            }
        }
        Ok(())
    }

    pub(crate) fn submit_concurrent(
        &self,
        after_seq: u32,
        submission: GuestStorageManifestSubmission<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
        operation_state: &OperationState,
    ) -> Result<(), GuestStorageManifestSubmitError> {
        if submission.seq == after_seq {
            return Err(GuestStorageManifestSubmitError::InvalidPredecessor);
        }
        let precheck = {
            let state = self
                .shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            check_next_admission(&state, after_seq)?
        };

        let ownership_started = Instant::now();
        self.ensure_worker_started()?;
        let followup_meta = extract_concurrency_meta(submission.manifest_json, true).map(Arc::new);
        let mut concurrent_approved = match &precheck {
            NextPlacement::QueueBehindActive {
                primary_meta: Some(primary_meta),
            } => followup_meta
                .as_ref()
                .is_some_and(|followup| can_execute_concurrently(primary_meta, followup)),
            _ => false,
        };
        if concurrent_approved && let Err(error) = self.ensure_concurrent_worker_started() {
            log(
                "WARN",
                &format!(
                    "failed to start concurrent storage worker; falling back to serial: {error}"
                ),
            );
            concurrent_approved = false;
        }
        let prepared = prepare_request_fields(
            submission,
            retain_manifest,
            followup_meta,
            ownership_started,
        );

        let mut state = self
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let placement = check_next_admission(&state, after_seq)?;
        let operation_guard =
            operation_state
                .acquire()
                .map_err(|AcquireOperationError::Quiescing| {
                    GuestStorageManifestSubmitError::Quiescing
                })?;
        let request = prepared.into_request(operation_guard);
        match placement {
            NextPlacement::QueueBehindActive { .. } if concurrent_approved => {
                state.concurrent = Some(ConcurrentState::Pending(request));
                self.shared.concurrent_condvar.notify_one();
            }
            NextPlacement::QueueBehindActive { .. } => {
                state.queued = Some(request);
            }
            NextPlacement::StartAfterCompleted => {
                state.last_completed = None;
                state.active = Some(ActiveState::Pending(request));
                self.shared.condvar.notify_one();
            }
        }
        Ok(())
    }

    fn ensure_worker_started(&self) -> Result<(), GuestStorageManifestSubmitError> {
        let mut worker_slot = self
            .worker_thread
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if worker_slot.is_some() {
            return Ok(());
        }
        let shared = Arc::clone(&self.shared);
        let writer = self.writer.clone();
        let connection_cancel = Arc::clone(&self.connection_cancel);
        let context = self.context.clone();
        let handle = thread::Builder::new()
            .name(THREAD_WORKER.to_string())
            .spawn(move || worker_loop(shared, writer, connection_cancel, context))
            .map_err(GuestStorageManifestSubmitError::Start)?;
        *worker_slot = Some(handle);
        Ok(())
    }

    fn ensure_concurrent_worker_started(&self) -> io::Result<()> {
        let mut worker_slot = self
            .concurrent_worker_thread
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if worker_slot.is_some() {
            return Ok(());
        }
        let shared = Arc::clone(&self.shared);
        let writer = self.writer.clone();
        let connection_cancel = Arc::clone(&self.connection_cancel);
        let context = self.context.clone();
        let handle = thread::Builder::new()
            .name(THREAD_CONCURRENT_WORKER.to_string())
            .spawn(move || concurrent_worker_loop(shared, writer, connection_cancel, context))?;
        *worker_slot = Some(handle);
        Ok(())
    }
}

impl Drop for GuestStorageManifestWorker {
    fn drop(&mut self) {
        // Signal first so active helper waits can stop before closing the
        // pipeline and joining the connection-owned worker threads.
        self.connection_cancel.store(true, Ordering::Release);
        self.shared.close_and_clear();
        let worker_thread = self
            .worker_thread
            .get_mut()
            .unwrap_or_else(|error| error.into_inner());
        if let Some(handle) = worker_thread.take()
            && handle.join().is_err()
        {
            log("ERROR", "guest storage manifest worker panicked");
        }
        let concurrent_worker_thread = self
            .concurrent_worker_thread
            .get_mut()
            .unwrap_or_else(|error| error.into_inner());
        if let Some(handle) = concurrent_worker_thread.take()
            && handle.join().is_err()
        {
            log("ERROR", "guest storage manifest concurrent worker panicked");
        }
    }
}

enum NextPlacement {
    QueueBehindActive {
        primary_meta: Option<Arc<BatchConcurrencyMeta>>,
    },
    StartAfterCompleted,
}

fn check_next_admission(
    state: &StoragePipelineState,
    after_seq: u32,
) -> Result<NextPlacement, GuestStorageManifestSubmitError> {
    if state.closed {
        return Err(GuestStorageManifestSubmitError::Disconnected);
    }
    if state.queued.is_some()
        || state.concurrent.is_some()
        || state.finished_primary.is_some()
        || state.finished_concurrent.is_some()
    {
        return Err(GuestStorageManifestSubmitError::Busy);
    }
    match &state.active {
        Some(ActiveState::Pending(request)) => {
            if request.allow_pipeline() && request.seq == after_seq {
                Ok(NextPlacement::QueueBehindActive {
                    primary_meta: request.concurrency_meta.clone(),
                })
            } else {
                Err(GuestStorageManifestSubmitError::InvalidPredecessor)
            }
        }
        Some(ActiveState::Running {
            seq,
            allow_pipeline,
            concurrency_meta,
        }) => {
            if *allow_pipeline && *seq == after_seq {
                Ok(NextPlacement::QueueBehindActive {
                    primary_meta: concurrency_meta.clone(),
                })
            } else {
                Err(GuestStorageManifestSubmitError::InvalidPredecessor)
            }
        }
        Some(ActiveState::Aborting { seq }) => {
            if *seq == after_seq {
                Err(GuestStorageManifestSubmitError::PredecessorFailed)
            } else {
                Err(GuestStorageManifestSubmitError::InvalidPredecessor)
            }
        }
        None => match state.last_completed {
            Some(CompletedSlot {
                seq,
                succeeded: true,
            }) if seq == after_seq => Ok(NextPlacement::StartAfterCompleted),
            Some(CompletedSlot {
                seq,
                succeeded: false,
            }) if seq == after_seq => Err(GuestStorageManifestSubmitError::PredecessorFailed),
            _ => Err(GuestStorageManifestSubmitError::InvalidPredecessor),
        },
    }
}

struct PreparedRequestFields {
    instruction_operation: Option<InstructionOperation>,
    seq: u32,
    timeout_ms: u32,
    run_id: String,
    runtime_dir: String,
    input: StorageInput,
    concurrency_meta: Option<Arc<BatchConcurrencyMeta>>,
    request_ownership_us: Option<u64>,
    enqueue_ready: Instant,
}

impl PreparedRequestFields {
    fn into_request(self, operation_guard: OperationGuard) -> GuestStorageManifestRequest {
        GuestStorageManifestRequest {
            instruction_operation: self.instruction_operation,
            seq: self.seq,
            timeout_ms: self.timeout_ms,
            run_id: self.run_id,
            runtime_dir: self.runtime_dir,
            input: self.input,
            concurrency_meta: self.concurrency_meta,
            request_ownership_us: self.request_ownership_us,
            enqueue_ready: self.enqueue_ready,
            operation_guard,
        }
    }
}

fn prepare_request_fields(
    submission: GuestStorageManifestSubmission<'_>,
    retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
    concurrency_meta: Option<Arc<BatchConcurrencyMeta>>,
    ownership_started: Instant,
) -> PreparedRequestFields {
    let run_id = submission.run_id.to_owned();
    let runtime_dir = submission.runtime_dir.to_owned();
    let input = retain_manifest(submission.manifest_json);
    // Install both observations before enqueue: the worker can run immediately
    // after the lock is released. Lazy thread acquisition is included;
    // receive/decoding and lock handoff itself are not ownership work.
    let enqueue_ready = Instant::now();
    PreparedRequestFields {
        instruction_operation: submission.instruction_operation,
        seq: submission.seq,
        timeout_ms: submission.timeout_ms,
        run_id,
        runtime_dir,
        input,
        concurrency_meta,
        request_ownership_us: microseconds(enqueue_ready - ownership_started),
        enqueue_ready,
    }
}

pub(crate) struct GuestStorageManifestSubmission<'a> {
    pub(crate) instruction_operation: Option<InstructionOperation>,
    pub(crate) seq: u32,
    pub(crate) timeout_ms: u32,
    pub(crate) run_id: &'a str,
    pub(crate) runtime_dir: &'a str,
    pub(crate) manifest_json: &'a [u8],
}

fn worker_loop(
    shared: Arc<StoragePipelineShared>,
    writer: GuestWriter,
    connection_cancel: Arc<AtomicBool>,
    context: GuestStorageManifestWorkerContext,
) {
    // Each lazy worker belongs to one connection. Any thread exit closes it so
    // no host request can lose its response producer.
    let _shutdown_on_exit = ShutdownConnectionOnDrop::new(writer.clone());
    let mut current: Option<GuestStorageManifestRequest> = None;

    loop {
        let request = match current.take() {
            Some(request) => request,
            None => match shared.take_pending_request() {
                Some(request) => request,
                None => break,
            },
        };
        match execute_and_handoff(request, &shared, &writer, &connection_cancel, &context) {
            Ok(next) => current = next,
            Err(error) => {
                log(
                    "ERROR",
                    &format!("guest storage manifest worker failed: {error}"),
                );
                connection_cancel.store(true, Ordering::Release);
                shared.close_and_clear();
                break;
            }
        }
    }
}

fn concurrent_worker_loop(
    shared: Arc<StoragePipelineShared>,
    writer: GuestWriter,
    connection_cancel: Arc<AtomicBool>,
    context: GuestStorageManifestWorkerContext,
) {
    let _shutdown_on_exit = ShutdownConnectionOnDrop::new(writer.clone());

    while let Some(work) = shared.take_pending_concurrent() {
        let result = match work {
            ConcurrentWork::Run(request) => {
                execute_concurrent(request, &shared, &writer, &connection_cancel, &context)
            }
            ConcurrentWork::Abort(request) => {
                abort_concurrent_request(request, &shared, &writer, &connection_cancel)
            }
        };
        if let Err(error) = result {
            log(
                "ERROR",
                &format!("guest storage manifest concurrent worker failed: {error}"),
            );
            connection_cancel.store(true, Ordering::Release);
            shared.close_and_clear();
            break;
        }
    }
}

struct ExecutedRequest {
    seq: u32,
    allow_pipeline: bool,
    succeeded: bool,
    frame: Vec<u8>,
    operation_guard: OperationGuard,
}

fn run_and_encode_request(
    request: GuestStorageManifestRequest,
    connection_cancel: &AtomicBool,
    context: &GuestStorageManifestWorkerContext,
    cpu_weight: Option<u64>,
) -> io::Result<ExecutedRequest> {
    let worker_wait_us = microseconds(request.enqueue_ready.elapsed());
    let GuestStorageManifestRequest {
        instruction_operation,
        seq,
        timeout_ms,
        run_id,
        runtime_dir,
        input,
        concurrency_meta: _,
        operation_guard,
        request_ownership_us,
        enqueue_ready: _,
    } = request;
    let allow_pipeline = instruction_operation.is_none();
    let mut resources = None;
    let output = run_manifest(RunManifestInput {
        instruction_operation,
        seq,
        program: &context.program,
        timeout_ms,
        run_id: &run_id,
        runtime_dir: &runtime_dir,
        input,
        connection_cancel,
        process_containment_mode: context.process_containment_mode,
        drain_deadline: context.drain_deadline,
        cpu_weight,
        resources: &mut resources,
    });
    let succeeded = matches!(output.termination, ExecTermination::Exited { exit_code: 0 });
    let response_prepare_started = Instant::now();
    let stdout = captured_or_empty(&output.stdout);
    let stderr = captured_or_empty(&output.stderr);
    let resource_summary = if allow_pipeline {
        serde_json::to_vec(&TerminalEvidence {
            resources: resources.as_ref(),
            storage_resource_available: resources.is_some(),
            storage_control_timing: ResponseTiming {
                request_ownership_us,
                worker_wait_us,
                response_prepare_us: PreparationElapsed(response_prepare_started),
            },
        })
        .ok()
        .filter(|value| {
            value.len() <= guest_control_proto::GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES
        })
        .unwrap_or_default()
    } else {
        Vec::new()
    };
    let mut frame = Vec::new();
    let result = guest_control_proto::DecodedExecResult {
        termination: output.termination,
        duration_ms: output.duration_ms,
        stdout,
        stderr,
        diagnostic: &output.diagnostic,
    };
    if instruction_operation.is_some() {
        guest_control_proto::encode_guest_agent_instructions_result_frame_into(
            &mut frame, seq, result,
        )
    } else {
        guest_control_proto::encode_guest_storage_manifest_result_frame_into(
            &mut frame,
            seq,
            result,
            &resource_summary,
        )
    }
    .map_err(to_io_error)?;
    Ok(ExecutedRequest {
        seq,
        allow_pipeline,
        succeeded,
        frame,
        operation_guard,
    })
}

fn execute_and_handoff(
    request: GuestStorageManifestRequest,
    shared: &StoragePipelineShared,
    writer: &GuestWriter,
    connection_cancel: &AtomicBool,
    context: &GuestStorageManifestWorkerContext,
) -> io::Result<Option<GuestStorageManifestRequest>> {
    let ExecutedRequest {
        seq,
        allow_pipeline,
        succeeded,
        frame,
        operation_guard,
    } = run_and_encode_request(request, connection_cancel, context, None)?;

    let mut next_to_run: Option<GuestStorageManifestRequest> = None;
    let mut aborted_next: Option<GuestStorageManifestRequest> = None;
    let written =
        writer.write_frame_after_lock_unless_cancelled(&frame, connection_cancel, || {
            let mut state = shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            operation_guard.release();
            let effective_succeeded =
                succeeded && !state.closed && !connection_cancel.load(Ordering::Acquire);
            if let Some(queued) = state.queued.take() {
                state.last_completed = None;
                if effective_succeeded {
                    state.active = Some(ActiveState::Running {
                        seq: queued.seq,
                        allow_pipeline: true,
                        concurrency_meta: queued.concurrency_meta.clone(),
                    });
                    next_to_run = Some(queued);
                } else {
                    // Keep the aborted successor represented in `active` until its
                    // terminal MSG_ERROR is serialized under the writer lock.
                    state.active = Some(ActiveState::Aborting { seq: queued.seq });
                    aborted_next = Some(queued);
                }
            } else if state.concurrent.is_some() {
                state.active = None;
                state.last_completed = None;
                state.finished_primary = Some(effective_succeeded);
            } else if let Some(concurrent_done) = state.finished_concurrent.take() {
                state.active = None;
                state.last_completed = Some(CompletedSlot {
                    seq: concurrent_done.seq,
                    succeeded: effective_succeeded && concurrent_done.succeeded,
                });
            } else {
                state.last_completed = if allow_pipeline {
                    Some(CompletedSlot {
                        seq,
                        succeeded: effective_succeeded,
                    })
                } else {
                    None
                };
                state.active = None;
            }
        })?;

    if !written {
        drop(next_to_run);
        drop(aborted_next);
        connection_cancel.store(true, Ordering::Release);
        shared.close_and_clear();
        return Ok(None);
    }

    if let Some(aborted) = aborted_next {
        abort_queued_request(aborted, shared, writer, connection_cancel)?;
        return Ok(None);
    }

    Ok(next_to_run)
}

fn execute_concurrent(
    request: GuestStorageManifestRequest,
    shared: &StoragePipelineShared,
    writer: &GuestWriter,
    connection_cancel: &AtomicBool,
    context: &GuestStorageManifestWorkerContext,
) -> io::Result<()> {
    let ExecutedRequest {
        seq,
        allow_pipeline: _,
        succeeded,
        frame,
        operation_guard,
    } = run_and_encode_request(
        request,
        connection_cancel,
        context,
        Some(CONCURRENT_STORAGE_CPU_WEIGHT),
    )?;

    let written =
        writer.write_frame_after_lock_unless_cancelled(&frame, connection_cancel, || {
            let mut state = shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            operation_guard.release();
            let effective_succeeded =
                succeeded && !state.closed && !connection_cancel.load(Ordering::Acquire);
            state.concurrent = None;
            if let Some(primary_succeeded) = state.finished_primary.take() {
                state.last_completed = Some(CompletedSlot {
                    seq,
                    succeeded: primary_succeeded && effective_succeeded,
                });
            } else {
                state.finished_concurrent = Some(CompletedSlot {
                    seq,
                    succeeded: effective_succeeded,
                });
            }
        })?;

    if !written {
        connection_cancel.store(true, Ordering::Release);
        shared.close_and_clear();
    }
    Ok(())
}

fn abort_concurrent_request(
    aborted: GuestStorageManifestRequest,
    shared: &StoragePipelineShared,
    writer: &GuestWriter,
    connection_cancel: &AtomicBool,
) -> io::Result<()> {
    let GuestStorageManifestRequest {
        seq,
        input,
        operation_guard,
        ..
    } = aborted;
    drop(input);
    let payload = guest_control_proto::encode_error(PREDECESSOR_STORAGE_MANIFEST_FAILED);
    let frame = guest_control_proto::encode(MSG_ERROR, seq, &payload).map_err(to_io_error)?;
    let written =
        writer.write_frame_after_lock_unless_cancelled(&frame, connection_cancel, || {
            let mut state = shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            operation_guard.release();
            state.concurrent = None;
            state.finished_primary = None;
            state.last_completed = Some(CompletedSlot {
                seq,
                succeeded: false,
            });
        })?;
    if !written {
        connection_cancel.store(true, Ordering::Release);
        shared.close_and_clear();
    }
    Ok(())
}

fn abort_queued_request(
    aborted: GuestStorageManifestRequest,
    shared: &StoragePipelineShared,
    writer: &GuestWriter,
    connection_cancel: &AtomicBool,
) -> io::Result<()> {
    let GuestStorageManifestRequest {
        seq,
        input,
        operation_guard,
        ..
    } = aborted;
    // Drop the queued payload / sealed memfd immediately before writing the error reply.
    drop(input);
    let payload = guest_control_proto::encode_error(PREDECESSOR_STORAGE_MANIFEST_FAILED);
    let frame = guest_control_proto::encode(MSG_ERROR, seq, &payload).map_err(to_io_error)?;
    let written =
        writer.write_frame_after_lock_unless_cancelled(&frame, connection_cancel, || {
            let mut state = shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            operation_guard.release();
            state.active = None;
            state.last_completed = Some(CompletedSlot {
                seq,
                succeeded: false,
            });
        })?;
    if !written {
        connection_cancel.store(true, Ordering::Release);
        shared.close_and_clear();
    }
    Ok(())
}

#[derive(Serialize)]
struct TerminalEvidence<'a> {
    // Field order deliberately serializes the existing resource snapshot before
    // sampling preparation. Legacy resource readers ignore the additive fields.
    #[serde(flatten)]
    resources: Option<&'a StorageResourceUsage>,
    storage_resource_available: bool,
    storage_control_timing: ResponseTiming,
}

#[derive(Serialize)]
struct ResponseTiming {
    request_ownership_us: Option<u64>,
    worker_wait_us: Option<u64>,
    response_prepare_us: PreparationElapsed,
}

struct PreparationElapsed(Instant);

impl Serialize for PreparationElapsed {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        // The measurement ends here. It cannot include its own encoded value,
        // JSON closing bytes, final frame encoding, writer wait/write, or Host
        // receive/wakeup work that has not happened yet.
        microseconds(self.0.elapsed()).serialize(serializer)
    }
}

fn microseconds(duration: Duration) -> Option<u64> {
    u64::try_from(duration.as_micros()).ok()
}

struct RunManifestInput<'a> {
    instruction_operation: Option<InstructionOperation>,
    resources: &'a mut Option<StorageResourceUsage>,
    seq: u32,
    program: &'a GuestStorageManifestProgram,
    timeout_ms: u32,
    run_id: &'a str,
    runtime_dir: &'a str,
    input: StorageInput,
    connection_cancel: &'a AtomicBool,
    process_containment_mode: ProcessContainmentMode,
    drain_deadline: Duration,
    cpu_weight: Option<u64>,
}

fn configure_helper_stdin(
    command: &mut Command,
    instruction_operation: Option<InstructionOperation>,
    input: StorageInput,
) -> Option<Bytes> {
    let input = match input {
        StorageInput::Bytes(bytes) => bytes,
        #[cfg(target_os = "linux")]
        StorageInput::Sealed(file) => {
            command
                .arg(storage_files::SEALED_STDIN_ARGUMENT)
                .stdin(CommandStdio::Owned(file.into()));
            return None;
        }
    };
    let argument = match instruction_operation {
        Some(operation) => operation.helper_argument(),
        None if input.starts_with(storage_files::INPUT_MAGIC) => storage_files::STDIN_ARGUMENT,
        None => "--manifest-stdin",
    };
    #[cfg(target_os = "linux")]
    if argument == storage_files::STDIN_ARGUMENT
        && (SEALED_STORAGE_MIN_BYTES..=SEALED_STORAGE_MAX_BYTES).contains(&input.len())
    {
        use std::os::unix::fs::FileExt;

        let file = crate::sealed_input::create(c"guest-storage-files").and_then(|file| {
            // Keep the inherited stdin offset at zero.
            file.write_all_at(&input, 0)?;
            crate::sealed_input::seal(&file)?;
            Ok(file)
        });
        match file {
            Ok(file) => {
                command
                    .arg(storage_files::SEALED_STDIN_ARGUMENT)
                    .stdin(CommandStdio::Owned(file.into()));
                return None;
            }
            Err(error) => log(
                "WARN",
                &format!("Failed to prepare sealed Storage input: {error}"),
            ),
        }
    }
    command.arg(argument).stdin(CommandStdio::Piped);
    Some(input)
}

fn run_manifest(input: RunManifestInput<'_>) -> CapturedHelperOutput {
    let RunManifestInput {
        instruction_operation,
        seq,
        program,
        timeout_ms,
        run_id,
        runtime_dir,
        input,
        connection_cancel,
        process_containment_mode,
        drain_deadline,
        cpu_weight,
        resources,
    } = input;
    let started = Instant::now();
    let drain_cancel = match DrainCancellation::new() {
        Ok(cancel) => Arc::new(cancel),
        Err(error) => {
            return CapturedHelperOutput::failed(
                ExecTermination::StartFailed,
                started,
                format!("Failed to initialize storage output drain cancellation: {error}"),
            );
        }
    };
    let process_containment = match program.create_containment(
        seq,
        process_containment_mode,
        run_id,
        instruction_operation.is_none(),
        cpu_weight,
    ) {
        Ok(process_containment) => process_containment,
        Err(error) => {
            return CapturedHelperOutput::failed(
                ExecTermination::StartFailed,
                started,
                format!("Failed to initialize storage helper process containment: {error}"),
            );
        }
    };
    let mut command = Command::new(program.path());
    let stdin_payload = configure_helper_stdin(&mut command, instruction_operation, input);
    let output_limit = if instruction_operation.is_some() {
        guest_control_proto::GUEST_AGENT_INSTRUCTIONS_OUTPUT_LIMIT_BYTES
    } else {
        GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES
    };
    command
        .env(guest_contracts::env::RUN_ID_ENV, run_id)
        .env(
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            runtime_dir,
        )
        .stdout(CommandStdio::Piped)
        .stderr(CommandStdio::Piped);
    let mut child = match command.spawn(false, &process_containment) {
        Ok(child) => child,
        Err(error) => {
            let _ = process_containment
                .cleanup_with_storage_resources(ProcessContainmentCleanupMode::Forced, resources);
            return CapturedHelperOutput::failed(
                ExecTermination::StartFailed,
                started,
                format!("Failed to start storage helper: {error}"),
            );
        }
    };

    let stdin = match (stdin_payload, child.stdin.take()) {
        (Some(input), Some(stdin)) => Some((stdin, input)),
        (None, None) => None,
        _ => {
            return abort_spawned(
                child,
                process_containment,
                resources,
                started,
                "unexpected storage helper stdin pipe",
            );
        }
    };
    let Some(stdout) = child.stdout.take() else {
        drop(stdin);
        return abort_spawned(
            child,
            process_containment,
            resources,
            started,
            "storage helper stdout pipe missing",
        );
    };
    let Some(stderr) = child.stderr.take() else {
        drop(stdin);
        drop(stdout);
        return abort_spawned(
            child,
            process_containment,
            resources,
            started,
            "storage helper stderr pipe missing",
        );
    };

    let (drain_done_tx, drain_done_rx) = mpsc::channel();
    let stdout_drain = match BoundedDrainHandle::spawn(
        stdout,
        output_limit,
        Arc::clone(&drain_cancel),
        drain_done_tx.clone(),
        THREAD_STDOUT,
    ) {
        Ok(drain) => drain,
        Err(error) => {
            drop(stdin);
            drop(stderr);
            kill_and_reap_child(child);
            let cleanup = process_containment
                .cleanup_with_storage_resources(ProcessContainmentCleanupMode::Forced, resources);
            return CapturedHelperOutput::failed(
                ExecTermination::WaitFailed,
                started,
                append_cleanup_failure(
                    format!("Failed to start storage helper stdout drain: {error}"),
                    cleanup.err().as_ref(),
                ),
            );
        }
    };
    let stderr_drain = match BoundedDrainHandle::spawn(
        stderr,
        output_limit,
        Arc::clone(&drain_cancel),
        drain_done_tx.clone(),
        THREAD_STDERR,
    ) {
        Ok(drain) => drain,
        Err(error) => {
            drain_cancel.cancel();
            drop(stdin);
            kill_and_reap_child(child);
            let cleanup = process_containment
                .cleanup_with_storage_resources(ProcessContainmentCleanupMode::Forced, resources);
            drop(drain_done_tx);
            let _ = stdout_drain.join();
            return CapturedHelperOutput::failed(
                ExecTermination::WaitFailed,
                started,
                append_cleanup_failure(
                    format!("Failed to start storage helper stderr drain: {error}"),
                    cleanup.err().as_ref(),
                ),
            );
        }
    };
    let stdin_writer =
        stdin.map(|(stdin, input)| FixedInputWriter::spawn(stdin, input, THREAD_STDIN));
    let stdin_writer = match stdin_writer.transpose() {
        Ok(writer) => writer,
        Err(error) => {
            drain_cancel.cancel();
            kill_and_reap_child(child);
            let cleanup = process_containment
                .cleanup_with_storage_resources(ProcessContainmentCleanupMode::Forced, resources);
            drop(drain_done_tx);
            let _ = stdout_drain.join();
            let _ = stderr_drain.join();
            return CapturedHelperOutput::failed(
                ExecTermination::WaitFailed,
                started,
                append_cleanup_failure(
                    format!("Failed to start storage helper stdin writer: {error}"),
                    cleanup.err().as_ref(),
                ),
            );
        }
    };
    drop(drain_done_tx);

    program.await_test_timeout_gate(child.id());
    let outcome = wait_for_helper_with_group_cleanup(child, timeout_ms, connection_cancel);
    let cancellation_observed = connection_cancel.load(Ordering::Acquire);
    let cleanup_mode =
        ProcessContainmentCleanupMode::for_wait_outcome(&outcome, cancellation_observed);
    let containment_result =
        process_containment.cleanup_with_storage_resources(cleanup_mode, resources);
    let stdin_result = stdin_writer.map_or(Ok(()), FixedInputWriter::join);
    if !matches!(outcome, WaitOutcome::Exited(_))
        || cancellation_observed
        || containment_result.is_err()
    {
        drain_cancel.cancel();
    }
    let [stdout, stderr] = collect_bounded_output(
        [stdout_drain, stderr_drain],
        &drain_done_rx,
        &drain_cancel,
        drain_deadline,
    );

    let (mut termination, mut diagnostic) =
        outcome.into_exec_result("Failed to wait for storage helper");
    if let Err(error) = stdin_result
        && matches!(termination, ExecTermination::Exited { .. })
    {
        log(
            "WARN",
            &format!("storage helper stdin writer finished with error: {error}"),
        );
    }
    if let Err(error) = containment_result {
        termination = ExecTermination::WaitFailed;
        diagnostic = append_cleanup_failure(diagnostic, Some(&error));
    }

    CapturedHelperOutput::new(termination, started, stdout, stderr, diagnostic)
}

fn abort_spawned(
    child: Child,
    process_containment: ExecProcessContainment,
    resources: &mut Option<StorageResourceUsage>,
    started: Instant,
    diagnostic: &str,
) -> CapturedHelperOutput {
    kill_and_reap_child(child);
    let cleanup = process_containment
        .cleanup_with_storage_resources(ProcessContainmentCleanupMode::Forced, resources);
    CapturedHelperOutput::failed(
        ExecTermination::WaitFailed,
        started,
        append_cleanup_failure(diagnostic.to_string(), cleanup.err().as_ref()),
    )
}

fn append_cleanup_failure(diagnostic: String, error: Option<&ProcessContainmentError>) -> String {
    let Some(error) = error else {
        return diagnostic;
    };
    if diagnostic.is_empty() {
        format!("Failed to clean storage helper process containment: {error}")
    } else {
        format!("{diagnostic}; failed to clean storage helper process containment: {error}")
    }
}
