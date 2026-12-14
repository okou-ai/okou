//! Connection-local message policy and operation owners.
//!
//! Transport, cancellation scope and reconnect/session policy remain in the parent.

use std::fmt::Display;
use std::fs::File;
use std::io::{self, Read};
use std::path::{Component, Path};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use bytes::Bytes;
use guest_control_proto::{
    self, BorrowedRawMessage, MSG_EXEC_CANCEL, MSG_EXEC_CONTROL, MSG_EXEC_START,
    MSG_FILE_WRITE_STATUS, MSG_FILE_WRITE_STATUS_RESULT, MSG_GUEST_DNS_READINESS,
    MSG_GUEST_STATE_RESTORE, MSG_GUEST_STORAGE_MANIFEST, MSG_GUEST_STORAGE_MANIFEST_CONCURRENT,
    MSG_GUEST_STORAGE_MANIFEST_NEXT, MSG_HOME_DRIVE_MOUNT, MSG_MEMORY_SNAPSHOT,
    MSG_MEMORY_SNAPSHOT_RESULT, MSG_OPERATIONS_QUIESCED, MSG_OPERATIONS_RESUMED,
    MSG_QUIESCE_OPERATIONS, MSG_RESUME_OPERATIONS, MSG_RUN_ACTIVITY_SNAPSHOT,
    MSG_RUN_ACTIVITY_SNAPSHOT_RESULT, MSG_WRITE_FILE, MSG_WRITE_FILES, MSG_WRITE_PRIVATE_FILES,
    RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES,
};

use super::ConnectionPrograms;
use crate::agent_command::GuestAgentProgram;
use crate::error::to_io_error;
use crate::exec_control::{ExecControlRegistry, handle_decoded_exec_control as route_exec_control};
use crate::exec_operation::{
    ExecOperationRegistry, ExecOperationWorkerRequest, cancel_exec_operation, send_error_response,
    start_exec_operation,
};
use crate::file_write_worker::{
    FileWriteKind, FileWritePayload, FileWriteSubmitError, FileWriteWorker,
};
use crate::guest_dns_readiness::{GuestDnsReadinessSubmitError, GuestDnsReadinessWorker};
use crate::guest_state_restore::{
    GuestStateRestoreSubmission, GuestStateRestoreSubmitError, GuestStateRestoreWorker,
};
use crate::guest_storage_manifest::{
    GuestStorageManifestSubmission, GuestStorageManifestSubmitError, GuestStorageManifestWorker,
    PREDECESSOR_STORAGE_MANIFEST_FAILED, StorageInput,
};
use crate::handlers::{MessageOutcome, handle_basic_message};
use crate::home_drive_mount::{HomeDriveMountSubmitError, HomeDriveMountWorker};
use crate::log::log;
use crate::memory_snapshot::MeminfoSource;
use crate::process_containment::{ProcessContainmentMode, verify_exec_process_containment_empty};
use crate::quiesce::{AcquireOperationError, OperationGuard, OperationState, QuiesceResult};
use crate::worker_ownership::SingleActivePermit;
use crate::writer::GuestWriter;

const FILE_WRITE_BUSY: &str = "guest file write already active";
const DNS_READINESS_BUSY: &str = "guest DNS readiness operation already active";
const STORAGE_MANIFEST_BUSY: &str = "guest storage manifest operation already active";
const STORAGE_MANIFEST_INVALID_PREDECESSOR: &str =
    "guest storage manifest predecessor does not match active or last completed batch";
const STATE_RESTORE_BUSY: &str = "guest state restore operation already active";
const HOME_DRIVE_MOUNT_BUSY: &str = "home drive mount operation already active";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum DispatchOutcome {
    Continue,
    Shutdown,
}

fn acquire_operation_guard(
    operation_state: &OperationState,
    seq: u32,
    writer: &GuestWriter,
) -> io::Result<Option<OperationGuard>> {
    match operation_state.acquire() {
        Ok(guard) => Ok(Some(guard)),
        Err(AcquireOperationError::Quiescing) => {
            send_error_response(seq, "guest operations are quiescing", writer)?;
            Ok(None)
        }
    }
}

fn reject_operation_if_quiescing(
    operation_state: &OperationState,
    seq: u32,
    writer: &GuestWriter,
) -> io::Result<bool> {
    if operation_state.is_quiescing() {
        send_error_response(seq, "guest operations are quiescing", writer)?;
        Ok(true)
    } else {
        Ok(false)
    }
}

fn require_non_zero_sequence(
    seq: u32,
    operation_name: &'static str,
    writer: &GuestWriter,
) -> io::Result<bool> {
    if seq == 0 {
        send_error_response(
            0,
            &format!("{operation_name} requires non-zero sequence"),
            writer,
        )?;
        Ok(false)
    } else {
        Ok(true)
    }
}

fn send_empty_response(msg_type: u8, seq: u32, writer: &GuestWriter) -> io::Result<()> {
    let response = guest_control_proto::encode(msg_type, seq, &[]).map_err(to_io_error)?;
    writer.write_frame(&response)
}

fn validate_empty_control_payload(
    seq: u32,
    payload_name: &'static str,
    payload: &[u8],
    writer: &GuestWriter,
) -> io::Result<bool> {
    match guest_control_proto::decode_empty_payload(payload_name, payload) {
        Ok(()) => Ok(true),
        Err(error) => {
            send_error_response(seq, &error.to_string(), writer)?;
            Ok(false)
        }
    }
}

fn handle_quiesce_operations(
    seq: u32,
    payload: &[u8],
    operation_state: &OperationState,
    process_containment_mode: ProcessContainmentMode,
    writer: &GuestWriter,
) -> io::Result<()> {
    if !validate_empty_control_payload(
        seq,
        "quiesce_operations payload must be empty",
        payload,
        writer,
    )? {
        return Ok(());
    }

    match operation_state.enter_quiescing() {
        // Quiescing atomically fences new guest operations. Once pending is
        // zero, this is the final race-free boundary before the sandbox is parked.
        QuiesceResult::Quiesced => {
            match verify_exec_process_containment_empty(process_containment_mode) {
                Ok(()) => send_empty_response(MSG_OPERATIONS_QUIESCED, seq, writer),
                Err(error) => send_error_response(
                    seq,
                    &format!("guest process containment is not empty: {error}"),
                    writer,
                ),
            }
        }
        QuiesceResult::Busy { pending } => send_error_response(
            seq,
            &format!("guest operations still pending: {pending}"),
            writer,
        ),
    }
}

fn handle_memory_snapshot(
    seq: u32,
    payload: &[u8],
    operation_state: &OperationState,
    meminfo_source: &MeminfoSource,
    writer: &GuestWriter,
) -> io::Result<()> {
    if !validate_empty_control_payload(
        seq,
        "memory_snapshot payload must be empty",
        payload,
        writer,
    )? {
        return Ok(());
    }
    if !operation_state.is_quiesced() {
        return send_error_response(seq, "guest operations are not fully quiesced", writer);
    }
    match meminfo_source.read_memory_snapshot() {
        Ok(snapshot) => {
            let payload = snapshot.encode_payload();
            let response = guest_control_proto::encode(MSG_MEMORY_SNAPSHOT_RESULT, seq, &payload)
                .map_err(to_io_error)?;
            writer.write_frame(&response)
        }
        Err(error) => send_error_response(
            seq,
            &format!("failed to read guest memory snapshot: {error}"),
            writer,
        ),
    }
}

fn handle_resume_operations(
    seq: u32,
    payload: &[u8],
    operation_state: &OperationState,
    writer: &GuestWriter,
) -> io::Result<()> {
    if !validate_empty_control_payload(
        seq,
        "resume_operations payload must be empty",
        payload,
        writer,
    )? {
        return Ok(());
    }

    operation_state.resume();
    send_empty_response(MSG_OPERATIONS_RESUMED, seq, writer)
}

pub(super) struct ConnectionDispatcher {
    writer: GuestWriter,
    connection_cancel: Arc<AtomicBool>,
    file_write_worker: FileWriteWorker,
    guest_dns_readiness_worker: GuestDnsReadinessWorker,
    guest_state_restore_worker: GuestStateRestoreWorker,
    guest_storage_manifest_worker: GuestStorageManifestWorker,
    home_drive_mount_worker: HomeDriveMountWorker,
    exec_operation_registry: ExecOperationRegistry,
    exec_control_registry: ExecControlRegistry,
    operation_state: OperationState,
    guest_agent_program: GuestAgentProgram,
    meminfo_source: MeminfoSource,
    process_containment_mode: ProcessContainmentMode,
    exec_drain_deadline: Duration,
}

impl ConnectionDispatcher {
    pub(super) fn new(
        writer: GuestWriter,
        connection_cancel: Arc<AtomicBool>,
        process_containment_mode: ProcessContainmentMode,
        exec_drain_deadline: Duration,
        programs: ConnectionPrograms,
        meminfo_source: MeminfoSource,
    ) -> io::Result<Self> {
        let file_write_worker =
            FileWriteWorker::start(writer.clone(), Arc::clone(&connection_cancel))?;
        let guest_dns_readiness_worker = GuestDnsReadinessWorker::start(
            writer.clone(),
            Arc::clone(&connection_cancel),
            programs.guest_dns_readiness,
        );
        let guest_storage_manifest_worker = GuestStorageManifestWorker::start(
            writer.clone(),
            Arc::clone(&connection_cancel),
            programs.guest_storage_manifest,
            process_containment_mode,
            exec_drain_deadline,
        );
        let guest_state_restore_worker = GuestStateRestoreWorker::start(
            writer.clone(),
            Arc::clone(&connection_cancel),
            programs.guest_state_restore,
            exec_drain_deadline,
        );
        let home_drive_mount_worker = HomeDriveMountWorker::start(
            writer.clone(),
            Arc::clone(&connection_cancel),
            programs.home_drive_mount,
            exec_drain_deadline,
        );
        Ok(Self {
            writer,
            connection_cancel,
            file_write_worker,
            guest_dns_readiness_worker,
            guest_state_restore_worker,
            guest_storage_manifest_worker,
            home_drive_mount_worker,
            exec_operation_registry: ExecOperationRegistry::default(),
            exec_control_registry: ExecControlRegistry::default(),
            operation_state: OperationState::default(),
            guest_agent_program: programs.guest_agent,
            meminfo_source,
            process_containment_mode,
            exec_drain_deadline,
        })
    }

    pub(super) fn dispatch(&self, msg: BorrowedRawMessage<'_>) -> io::Result<DispatchOutcome> {
        match msg.msg_type {
            MSG_EXEC_START => self.handle_exec_start(msg)?,
            MSG_EXEC_CANCEL => self.handle_exec_cancel(msg)?,
            MSG_EXEC_CONTROL => self.handle_exec_control(msg)?,
            MSG_WRITE_FILE => self.handle_file_write(msg, FileWriteKind::File)?,
            MSG_WRITE_FILES => self.handle_file_write(msg, FileWriteKind::Files)?,
            MSG_WRITE_PRIVATE_FILES => self.handle_file_write(msg, FileWriteKind::PrivateFiles)?,
            MSG_GUEST_DNS_READINESS => self.handle_guest_dns_readiness(msg)?,
            MSG_GUEST_STATE_RESTORE => self.handle_guest_state_restore(msg)?,
            MSG_GUEST_STORAGE_MANIFEST | guest_control_proto::MSG_GUEST_AGENT_INSTRUCTIONS => self
                .handle_guest_storage_manifest(msg, |manifest| {
                    StorageInput::Bytes(Bytes::copy_from_slice(manifest))
                })?,
            MSG_GUEST_STORAGE_MANIFEST_NEXT => self
                .handle_guest_storage_manifest_next(msg, |manifest| {
                    StorageInput::Bytes(Bytes::copy_from_slice(manifest))
                })?,
            MSG_GUEST_STORAGE_MANIFEST_CONCURRENT => self
                .handle_guest_storage_manifest_concurrent(msg, |manifest| {
                    StorageInput::Bytes(Bytes::copy_from_slice(manifest))
                })?,
            MSG_HOME_DRIVE_MOUNT => self.handle_home_drive_mount(msg)?,
            MSG_QUIESCE_OPERATIONS => self.handle_quiesce_operations(msg)?,
            MSG_RESUME_OPERATIONS => self.handle_resume_operations(msg)?,
            MSG_MEMORY_SNAPSHOT => self.handle_memory_snapshot(msg)?,
            MSG_FILE_WRITE_STATUS => self.handle_file_write_status(msg)?,
            MSG_RUN_ACTIVITY_SNAPSHOT => self.handle_run_activity_snapshot(msg)?,
            _ => return self.handle_basic_message(msg),
        }

        Ok(DispatchOutcome::Continue)
    }

    fn handle_run_activity_snapshot(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "run activity snapshot", &self.writer)? {
            return Ok(());
        }
        let decoded = match guest_control_proto::decode_run_activity_snapshot_request(msg.payload) {
            Ok(decoded) => decoded,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        if let Err(error) = guest_contracts::runtime_paths::validate_run_id(decoded.run_id) {
            send_error_response(msg.seq, &error.to_string(), &self.writer)?;
            return Ok(());
        }
        // Read-only control query: does not acquire operation guard or alter
        // the quiesce fence, and never creates/chmods guest runtime directories.
        let snapshot_path =
            guest_contracts::runtime_paths::activity_snapshot_file(decoded.runtime_dir);
        let json_bytes = match read_activity_snapshot_readonly(&snapshot_path) {
            Ok(Some(bytes)) => bytes,
            Ok(None) => br#"{"revision":"empty","entries":[]}"#.to_vec(),
            Err(error) => {
                send_error_response(
                    msg.seq,
                    &format!("failed to read run activity snapshot: {error}"),
                    &self.writer,
                )?;
                return Ok(());
            }
        };
        let payload = match guest_control_proto::encode_run_activity_snapshot_result(&json_bytes) {
            Ok(payload) => payload,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        let response =
            guest_control_proto::encode(MSG_RUN_ACTIVITY_SNAPSHOT_RESULT, msg.seq, &payload)
                .map_err(to_io_error)?;
        self.writer.write_frame(&response)
    }

    fn handle_file_write_status(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "file-write status", &self.writer)?
            || !validate_empty_control_payload(
                msg.seq,
                "file-write status payload must be empty",
                msg.payload,
                &self.writer,
            )?
        {
            return Ok(());
        }
        // This read-only control query neither acquires normal-operation
        // ownership nor changes the quiesce fence. Release the snapshot lock
        // before acquiring the response writer.
        let payload = self.file_write_worker.status().encode_payload();
        let response = guest_control_proto::encode(MSG_FILE_WRITE_STATUS_RESULT, msg.seq, &payload)
            .map_err(to_io_error)?;
        self.writer.write_frame(&response)
    }

    fn handle_exec_start(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "exec start", &self.writer)? {
            return Ok(());
        }
        if reject_operation_if_quiescing(&self.operation_state, msg.seq, &self.writer)? {
            return Ok(());
        }
        let decoded = match guest_control_proto::decode_exec_start(msg.payload) {
            Ok(decoded) => decoded,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        let mut request = match ExecOperationWorkerRequest::from_decoded(
            msg.seq,
            decoded,
            self.process_containment_mode,
            self.exec_drain_deadline,
            self.guest_agent_program.clone(),
        ) {
            Ok(request) => request,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        let Some(operation_guard) =
            acquire_operation_guard(&self.operation_state, msg.seq, &self.writer)?
        else {
            return Ok(());
        };
        if let Some((control_nonce, control_sink)) = request.exec_control_registration() {
            let registration =
                match self
                    .exec_control_registry
                    .register(msg.seq, control_nonce, control_sink)
                {
                    Ok(registration) => registration,
                    Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {
                        operation_guard.release();
                        send_error_response(
                            msg.seq,
                            "exec operation already active",
                            &self.writer,
                        )?;
                        return Ok(());
                    }
                    Err(error) => {
                        operation_guard.release();
                        send_error_response(
                            msg.seq,
                            &format!("exec control setup failed: {error}"),
                            &self.writer,
                        )?;
                        return Ok(());
                    }
                };
            request.attach_exec_control(registration.guard, registration.bootstrap_endpoint);
        }
        if let Err(error) = request.validate_control_attachment() {
            operation_guard.release();
            send_error_response(msg.seq, &error.to_string(), &self.writer)?;
            return Ok(());
        }
        start_exec_operation(
            request,
            operation_guard,
            self.writer.clone(),
            self.connection_cancel.clone(),
            self.exec_operation_registry.clone(),
        )
    }

    fn handle_exec_cancel(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "exec cancel", &self.writer)? {
            return Ok(());
        }
        if let Err(error) = guest_control_proto::decode_exec_cancel(msg.payload) {
            log(
                "WARN",
                &format!(
                    "exec cancel: ignoring malformed payload seq={} error={error}",
                    msg.seq
                ),
            );
        }
        cancel_exec_operation(&self.exec_operation_registry, msg.seq);
        Ok(())
    }

    fn handle_exec_control(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "exec control", &self.writer)? {
            return Ok(());
        }
        let decoded = match guest_control_proto::decode_exec_control(msg.payload) {
            Ok(decoded) => decoded,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        route_exec_control(msg.seq, decoded, &self.exec_control_registry, &self.writer)
    }

    fn handle_file_write(
        &self,
        msg: BorrowedRawMessage<'_>,
        kind: FileWriteKind,
    ) -> io::Result<()> {
        let Some((operation_guard, admission, ())) = self.admit_single_active_operation(
            msg.seq,
            kind.operation_label(),
            FILE_WRITE_BUSY,
            || kind.validate_payload(msg.payload),
            || self.file_write_worker.try_admit(),
        )?
        else {
            return Ok(());
        };
        self.submit_file_write(
            msg.seq,
            FileWritePayload::Buffered {
                kind,
                bytes: msg.payload.to_vec(),
            },
            operation_guard,
            admission,
        )
    }

    #[cfg(target_os = "linux")]
    pub(super) fn dispatch_sealed_write(&self, seq: u32, input: std::fs::File) -> io::Result<()> {
        let Some((operation_guard, admission, stats)) = self.admit_single_active_operation(
            seq,
            FileWriteKind::Files.operation_label(),
            FILE_WRITE_BUSY,
            || crate::handlers::seal_and_validate_batch_input(&input),
            || self.file_write_worker.try_admit(),
        )?
        else {
            return Ok(());
        };
        self.submit_file_write(
            seq,
            FileWritePayload::Sealed { input, stats },
            operation_guard,
            admission,
        )
    }

    fn admit_single_active_operation<T, E: Display>(
        &self,
        seq: u32,
        operation_name: &'static str,
        busy_message: &str,
        validate: impl FnOnce() -> Result<T, E>,
        try_admit: impl FnOnce() -> Option<SingleActivePermit>,
    ) -> io::Result<Option<(OperationGuard, SingleActivePermit, T)>> {
        if !require_non_zero_sequence(seq, operation_name, &self.writer)?
            || reject_operation_if_quiescing(&self.operation_state, seq, &self.writer)?
        {
            return Ok(None);
        }
        let validated = match validate() {
            Ok(value) => value,
            Err(error) => {
                send_error_response(seq, &error.to_string(), &self.writer)?;
                return Ok(None);
            }
        };
        let Some(admission) = try_admit() else {
            send_error_response(seq, busy_message, &self.writer)?;
            return Ok(None);
        };
        let operation_guard = acquire_operation_guard(&self.operation_state, seq, &self.writer)?;
        Ok(operation_guard.map(|guard| (guard, admission, validated)))
    }

    fn submit_file_write(
        &self,
        seq: u32,
        payload: FileWritePayload,
        operation_guard: OperationGuard,
        admission: SingleActivePermit,
    ) -> io::Result<()> {
        match self
            .file_write_worker
            .submit(seq, payload, operation_guard, admission)
        {
            Ok(()) => Ok(()),
            Err(FileWriteSubmitError::Busy) => {
                send_error_response(seq, FILE_WRITE_BUSY, &self.writer)
            }
            Err(FileWriteSubmitError::Disconnected) => Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "guest file-write worker stopped",
            )),
        }
    }

    fn handle_guest_dns_readiness(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        let Some((operation_guard, admission, decoded)) = self.admit_single_active_operation(
            msg.seq,
            "guest DNS readiness",
            DNS_READINESS_BUSY,
            || guest_control_proto::decode_guest_dns_readiness_request(msg.payload),
            || self.guest_dns_readiness_worker.try_admit(),
        )?
        else {
            return Ok(());
        };
        match self.guest_dns_readiness_worker.submit(
            msg.seq,
            decoded.timeout_ms,
            decoded.hostname,
            operation_guard,
            admission,
        ) {
            Ok(()) => Ok(()),
            Err(GuestDnsReadinessSubmitError::Busy) => {
                send_error_response(msg.seq, DNS_READINESS_BUSY, &self.writer)
            }
            Err(GuestDnsReadinessSubmitError::Disconnected) => Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "guest DNS readiness worker stopped",
            )),
            Err(GuestDnsReadinessSubmitError::Start(error)) => send_error_response(
                msg.seq,
                &format!("failed to start guest DNS readiness worker: {error}"),
                &self.writer,
            ),
        }
    }

    #[cfg(target_os = "linux")]
    pub(super) fn dispatch_owned_storage(
        &self,
        msg_type: u8,
        seq: u32,
        payload: Bytes,
    ) -> io::Result<()> {
        let msg = BorrowedRawMessage {
            msg_type,
            seq,
            payload: &payload,
        };
        // The decoded manifest input is a subslice of this same payload.
        let retain = |manifest: &[u8]| StorageInput::Bytes(payload.slice_ref(manifest));
        if msg_type == MSG_GUEST_STORAGE_MANIFEST_NEXT {
            self.handle_guest_storage_manifest_next(msg, retain)
        } else if msg_type == MSG_GUEST_STORAGE_MANIFEST_CONCURRENT {
            self.handle_guest_storage_manifest_concurrent(msg, retain)
        } else {
            self.handle_guest_storage_manifest(msg, retain)
        }
    }

    #[cfg(target_os = "linux")]
    pub(super) fn dispatch_streamed_storage(
        &self,
        msg_type: u8,
        seq: u32,
        mut file: std::fs::File,
        mapping: guest_contracts::sealed_input::SealedInput,
    ) -> io::Result<()> {
        use std::io::{Seek, SeekFrom};

        let payload = mapping.as_bytes();
        let msg = BorrowedRawMessage {
            msg_type,
            seq,
            payload,
        };
        // The decoded input is a subslice of the sealed frame. The valid
        // JSON limit is below the streamed frame window.
        let retain = |manifest: &[u8]| {
            let offset = manifest.as_ptr().addr() - payload.as_ptr().addr();
            match file.seek(SeekFrom::Start(offset as u64)) {
                Ok(_) => StorageInput::Sealed(file),
                Err(error) => {
                    crate::log::log(
                        "WARN",
                        &format!("Could not position streamed Storage input: {error}"),
                    );
                    StorageInput::Bytes(Bytes::copy_from_slice(manifest))
                }
            }
        };
        if msg_type == MSG_GUEST_STORAGE_MANIFEST_NEXT {
            self.handle_guest_storage_manifest_next(msg, retain)
        } else if msg_type == MSG_GUEST_STORAGE_MANIFEST_CONCURRENT {
            self.handle_guest_storage_manifest_concurrent(msg, retain)
        } else {
            self.handle_guest_storage_manifest(msg, retain)
        }
    }

    fn handle_guest_storage_manifest(
        &self,
        msg: BorrowedRawMessage<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
    ) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, "guest storage manifest", &self.writer)?
            || reject_operation_if_quiescing(&self.operation_state, msg.seq, &self.writer)?
        {
            return Ok(());
        }
        let (decoded, instruction_operation) =
            match if msg.msg_type == guest_control_proto::MSG_GUEST_AGENT_INSTRUCTIONS {
                guest_control_proto::decode_guest_agent_instructions_request(msg.payload)
                    .map(|decoded| (decoded.input, Some(decoded.operation)))
            } else {
                guest_control_proto::decode_guest_storage_manifest_request(msg.payload)
                    .map(|decoded| (decoded, None))
            } {
                Ok(decoded) => decoded,
                Err(error) => {
                    send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                    return Ok(());
                }
            };
        self.finish_storage_manifest_submit(
            msg.seq,
            self.guest_storage_manifest_worker.submit_primary(
                GuestStorageManifestSubmission {
                    instruction_operation,
                    seq: msg.seq,
                    timeout_ms: decoded.timeout_ms,
                    run_id: decoded.run_id,
                    runtime_dir: decoded.runtime_dir,
                    manifest_json: decoded.manifest_json,
                },
                retain_manifest,
                &self.operation_state,
            ),
        )
    }

    fn handle_guest_storage_manifest_next(
        &self,
        msg: BorrowedRawMessage<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
    ) -> io::Result<()> {
        self.handle_guest_storage_manifest_followup(
            msg,
            "guest storage manifest next",
            false,
            retain_manifest,
        )
    }

    fn handle_guest_storage_manifest_concurrent(
        &self,
        msg: BorrowedRawMessage<'_>,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
    ) -> io::Result<()> {
        self.handle_guest_storage_manifest_followup(
            msg,
            "guest storage manifest concurrent",
            true,
            retain_manifest,
        )
    }

    fn handle_guest_storage_manifest_followup(
        &self,
        msg: BorrowedRawMessage<'_>,
        operation_name: &'static str,
        allow_concurrent: bool,
        retain_manifest: impl FnOnce(&[u8]) -> StorageInput,
    ) -> io::Result<()> {
        if !require_non_zero_sequence(msg.seq, operation_name, &self.writer)?
            || reject_operation_if_quiescing(&self.operation_state, msg.seq, &self.writer)?
        {
            return Ok(());
        }
        let decoded = match if allow_concurrent {
            guest_control_proto::decode_guest_storage_manifest_concurrent_request(msg.payload)
        } else {
            guest_control_proto::decode_guest_storage_manifest_next_request(msg.payload)
        } {
            Ok(decoded) => decoded,
            Err(error) => {
                send_error_response(msg.seq, &error.to_string(), &self.writer)?;
                return Ok(());
            }
        };
        let submission = GuestStorageManifestSubmission {
            instruction_operation: None,
            seq: msg.seq,
            timeout_ms: decoded.request.timeout_ms,
            run_id: decoded.request.run_id,
            runtime_dir: decoded.request.runtime_dir,
            manifest_json: decoded.request.manifest_json,
        };
        let result = if allow_concurrent {
            self.guest_storage_manifest_worker.submit_concurrent(
                decoded.after_seq,
                submission,
                retain_manifest,
                &self.operation_state,
            )
        } else {
            self.guest_storage_manifest_worker.submit_next(
                decoded.after_seq,
                submission,
                retain_manifest,
                &self.operation_state,
            )
        };
        self.finish_storage_manifest_submit(msg.seq, result)
    }

    fn finish_storage_manifest_submit(
        &self,
        seq: u32,
        result: Result<(), GuestStorageManifestSubmitError>,
    ) -> io::Result<()> {
        match result {
            Ok(()) => Ok(()),
            Err(GuestStorageManifestSubmitError::Quiescing) => {
                send_error_response(seq, "guest operations are quiescing", &self.writer)
            }
            Err(GuestStorageManifestSubmitError::Busy) => {
                send_error_response(seq, STORAGE_MANIFEST_BUSY, &self.writer)
            }
            Err(GuestStorageManifestSubmitError::PredecessorFailed) => {
                send_error_response(seq, PREDECESSOR_STORAGE_MANIFEST_FAILED, &self.writer)
            }
            Err(GuestStorageManifestSubmitError::InvalidPredecessor) => {
                send_error_response(seq, STORAGE_MANIFEST_INVALID_PREDECESSOR, &self.writer)
            }
            Err(GuestStorageManifestSubmitError::Disconnected) => Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "guest storage manifest worker stopped",
            )),
            Err(GuestStorageManifestSubmitError::Start(error)) => send_error_response(
                seq,
                &format!("failed to start guest storage manifest worker: {error}"),
                &self.writer,
            ),
        }
    }

    fn handle_guest_state_restore(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        let Some((operation_guard, admission, decoded)) = self.admit_single_active_operation(
            msg.seq,
            "guest state restore",
            STATE_RESTORE_BUSY,
            || guest_control_proto::decode_guest_state_restore_request(msg.payload),
            || self.guest_state_restore_worker.try_admit(),
        )?
        else {
            return Ok(());
        };
        match self.guest_state_restore_worker.submit(
            GuestStateRestoreSubmission {
                seq: msg.seq,
                timeout_ms: decoded.timeout_ms,
                unix_seconds: decoded.unix_seconds,
                unix_nanoseconds: decoded.unix_nanoseconds,
                entropy: decoded.entropy,
                timezone: decoded.timezone,
                instruction_check: decoded.instruction_check,
            },
            operation_guard,
            admission,
        ) {
            Ok(()) => Ok(()),
            Err(GuestStateRestoreSubmitError::Busy) => {
                send_error_response(msg.seq, STATE_RESTORE_BUSY, &self.writer)
            }
            Err(GuestStateRestoreSubmitError::Disconnected) => Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "guest state restore worker stopped",
            )),
            Err(GuestStateRestoreSubmitError::Start(error)) => send_error_response(
                msg.seq,
                &format!("failed to start guest state restore worker: {error}"),
                &self.writer,
            ),
        }
    }

    fn handle_home_drive_mount(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        let Some((operation_guard, admission, operation)) = self.admit_single_active_operation(
            msg.seq,
            "home drive mount",
            HOME_DRIVE_MOUNT_BUSY,
            || guest_control_proto::decode_home_drive_mount_request(msg.payload),
            || self.home_drive_mount_worker.try_admit(),
        )?
        else {
            return Ok(());
        };
        match self
            .home_drive_mount_worker
            .submit(msg.seq, operation, operation_guard, admission)
        {
            Ok(()) => Ok(()),
            Err(HomeDriveMountSubmitError::Busy) => {
                send_error_response(msg.seq, HOME_DRIVE_MOUNT_BUSY, &self.writer)
            }
            Err(HomeDriveMountSubmitError::Disconnected) => Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "home drive mount worker stopped",
            )),
            Err(HomeDriveMountSubmitError::Start(error)) => send_error_response(
                msg.seq,
                &format!("failed to start home drive mount worker: {error}"),
                &self.writer,
            ),
        }
    }

    fn handle_quiesce_operations(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        handle_quiesce_operations(
            msg.seq,
            msg.payload,
            &self.operation_state,
            self.process_containment_mode,
            &self.writer,
        )
    }

    fn handle_resume_operations(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        handle_resume_operations(msg.seq, msg.payload, &self.operation_state, &self.writer)
    }

    fn handle_memory_snapshot(&self, msg: BorrowedRawMessage<'_>) -> io::Result<()> {
        handle_memory_snapshot(
            msg.seq,
            msg.payload,
            &self.operation_state,
            &self.meminfo_source,
            &self.writer,
        )
    }

    fn handle_basic_message(&self, msg: BorrowedRawMessage<'_>) -> io::Result<DispatchOutcome> {
        match handle_basic_message(msg)? {
            MessageOutcome::Response(response) => {
                self.writer.write_frame(&response)?;
                Ok(DispatchOutcome::Continue)
            }
            MessageOutcome::Shutdown(response) => {
                if let Err(e) = self.writer.write_frame_after_lock(&response, || {
                    self.connection_cancel.store(true, Ordering::Release);
                }) {
                    log("WARN", &format!("Failed to send shutdown_ack: {e}"));
                }
                Ok(DispatchOutcome::Shutdown)
            }
        }
    }
}

/// Pure read-only bounded file reader that never creates or chmods directories
/// and refuses symlinks and parent-directory traversal.
fn read_activity_snapshot_readonly(path: &Path) -> io::Result<Option<Vec<u8>>> {
    if !path.is_absolute() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "activity snapshot path must be absolute",
        ));
    }
    #[cfg(unix)]
    let file = {
        use std::ffi::CString;
        use std::os::fd::OwnedFd;
        use std::os::unix::ffi::OsStrExt;

        let parent = path.parent().ok_or_else(|| {
            io::Error::new(io::ErrorKind::InvalidInput, "snapshot path has no parent")
        })?;
        let file_name = path.file_name().ok_or_else(|| {
            io::Error::new(io::ErrorKind::InvalidInput, "snapshot path has no filename")
        })?;
        let root_c = CString::new("/").map_err(io::Error::other)?;
        let mut dir_fd: OwnedFd = nix::fcntl::open(
            root_c.as_c_str(),
            nix::fcntl::OFlag::from_bits_retain(
                libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
            ),
            nix::sys::stat::Mode::empty(),
        )
        .map_err(io::Error::from)?;

        for component in parent.components() {
            match component {
                Component::RootDir | Component::CurDir => {}
                Component::ParentDir | Component::Prefix(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::PermissionDenied,
                        "snapshot path contains disallowed component",
                    ));
                }
                Component::Normal(name) => {
                    let name_c = CString::new(name.as_bytes()).map_err(|_| {
                        io::Error::new(io::ErrorKind::InvalidInput, "path component contains NUL")
                    })?;
                    match nix::fcntl::openat(
                        &dir_fd,
                        name_c.as_c_str(),
                        nix::fcntl::OFlag::from_bits_retain(
                            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
                        ),
                        nix::sys::stat::Mode::empty(),
                    ) {
                        Ok(next_fd) => dir_fd = next_fd,
                        Err(nix::errno::Errno::ENOENT) => return Ok(None),
                        Err(nix::errno::Errno::ELOOP) => {
                            return Err(io::Error::new(
                                io::ErrorKind::PermissionDenied,
                                "snapshot parent contains symlink",
                            ));
                        }
                        Err(error) => return Err(io::Error::from(error)),
                    }
                }
            }
        }

        let file_name_c = CString::new(file_name.as_bytes()).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "snapshot filename contains NUL",
            )
        })?;
        let fd = match nix::fcntl::openat(
            &dir_fd,
            file_name_c.as_c_str(),
            nix::fcntl::OFlag::from_bits_retain(
                libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK,
            ),
            nix::sys::stat::Mode::empty(),
        ) {
            Ok(fd) => fd,
            Err(nix::errno::Errno::ENOENT) => return Ok(None),
            Err(nix::errno::Errno::ELOOP) => {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "snapshot file is a symlink",
                ));
            }
            Err(error) => return Err(io::Error::from(error)),
        };
        let file = File::from(fd);
        let metadata = file.metadata()?;
        if !metadata.is_file() || metadata.file_type().is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "snapshot path is not a regular file",
            ));
        }
        if metadata.len() > RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES as u64 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "activity snapshot exceeds byte limit",
            ));
        }
        file
    };
    #[cfg(not(unix))]
    let file = match File::open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error),
    };

    let limit = (RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES as u64).saturating_add(1);
    let mut bytes = Vec::with_capacity(4096);
    file.take(limit).read_to_end(&mut bytes)?;
    if bytes.is_empty() {
        return Ok(None);
    }
    if bytes.len() > RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "activity snapshot exceeds byte limit",
        ));
    }
    if std::str::from_utf8(&bytes).is_err() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "activity snapshot is not valid UTF-8",
        ));
    }
    Ok(Some(bytes))
}

#[cfg(test)]
mod activity_snapshot_tests {
    use super::*;

    #[test]
    fn readonly_reader_handles_missing_valid_symlink_and_oversized() {
        let dir = tempfile::tempdir().unwrap();
        let missing = dir
            .path()
            .join("missing-run")
            .join("activity-snapshot.json");
        assert_eq!(read_activity_snapshot_readonly(&missing).unwrap(), None);
        // Must not create missing parent directories.
        assert!(!dir.path().join("missing-run").exists());

        let snapshot = dir.path().join("activity-snapshot.json");
        std::fs::write(&snapshot, br#"{"revision":"r1","entries":[]}"#).unwrap();
        assert_eq!(
            read_activity_snapshot_readonly(&snapshot).unwrap(),
            Some(br#"{"revision":"r1","entries":[]}"#.to_vec())
        );

        let oversized = dir.path().join("oversized.json");
        std::fs::write(
            &oversized,
            vec![b'x'; RUN_ACTIVITY_SNAPSHOT_MAX_JSON_BYTES + 1],
        )
        .unwrap();
        assert_eq!(
            read_activity_snapshot_readonly(&oversized)
                .unwrap_err()
                .kind(),
            io::ErrorKind::InvalidData
        );

        #[cfg(unix)]
        {
            let link = dir.path().join("link.json");
            std::os::unix::fs::symlink(&snapshot, &link).unwrap();
            assert_eq!(
                read_activity_snapshot_readonly(&link).unwrap_err().kind(),
                io::ErrorKind::PermissionDenied
            );
        }
    }
}
