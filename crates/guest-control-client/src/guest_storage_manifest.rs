use guest_contracts::storage_files::INPUT_MAGIC;
use guest_contracts::storage_resources::{
    StorageControlTimingMetadata, StorageResourceAvailability, StorageResourceUsage,
};
use sandbox::{StorageManifestGuestTiming, StorageManifestRequestTiming, StorageManifestResources};
use std::io;
use std::time::{Duration, Instant};

use guest_control_proto::{
    ExecTermination, MSG_ERROR, MSG_GUEST_STORAGE_MANIFEST_RESULT, RawMessage,
    decode_guest_storage_manifest_result, encode_guest_storage_manifest_request_frame_into,
    encode_guest_storage_manifest_request_frame_prefix_into,
};

use crate::connection::OutboundFrame;
use crate::helper_output::owned_capture;
use crate::protocol_error;
use crate::{
    FrameWriteObserver, GuestControlClient, normal_request_on_shared_with_timing_frame_builder,
    normal_request_on_shared_with_write_observer_frame_builder, validate_fixed_helper_response,
};

const TERMINAL_MSG_TYPES: &[u8] = &[MSG_ERROR, MSG_GUEST_STORAGE_MANIFEST_RESULT];
const BORROWED_STORAGE_FRAME_MIN_BYTES: usize = 4 * 1024 * 1024;

/// Owned result of the fixed guest storage-manifest helper.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct GuestStorageManifestResult {
    /// Validated optional resource evidence, never helper output or an error.
    pub resources: Option<StorageResourceUsage>,
    /// Terminal process state.
    pub termination: ExecTermination,
    /// Original Guest-server execution and terminal cleanup duration in milliseconds.
    pub duration_ms: u32,
    /// Retained helper stdout bytes.
    pub stdout: Vec<u8>,
    /// Retained helper stderr bytes.
    pub stderr: Vec<u8>,
    /// Whether stdout exceeded its fixed capture bound.
    pub stdout_truncated: bool,
    /// Whether stderr exceeded its fixed capture bound.
    pub stderr_truncated: bool,
    /// Bounded process or internal diagnostic.
    pub diagnostic: String,
}

impl GuestStorageManifestResult {
    /// Record validated resource evidence with its host-owned sandbox identity.
    /// Missing terminal evidence produces no fabricated zero-usage event.
    pub fn log_resources(&self, sandbox_id: &str) {
        if let Some(resources) = &self.resources
            && let Ok(resources) = serde_json::to_string(resources)
        {
            tracing::info!(
                id = %sandbox_id,
                resources = %resources,
                "storage apply resources"
            );
        }
    }
}

impl GuestControlClient {
    /// Execute a fixed instruction action with the storage worker's owned lifetime.
    ///
    /// This tracked normal operation settles child IO and cleanup before its
    /// terminal result. Abandoning a transmitted request makes it non-parkable.
    pub async fn guest_agent_instructions(
        &self,
        request: &sandbox::AgentInstructionsRequest<'_>,
        request_timeout: Duration,
    ) -> io::Result<GuestStorageManifestResult> {
        use guest_control_proto::{
            MSG_GUEST_AGENT_INSTRUCTIONS_RESULT, decode_guest_agent_instructions_result,
            encode_guest_agent_instructions_request_frame_into,
        };
        let response = normal_request_on_shared_with_write_observer_frame_builder(
            &self.shared,
            &[MSG_ERROR, MSG_GUEST_AGENT_INSTRUCTIONS_RESULT],
            request_timeout,
            FrameWriteObserver::noop(),
            |seq, frame| {
                encode_guest_agent_instructions_request_frame_into(
                    frame,
                    seq,
                    request.operation,
                    request.timeout_ms(),
                    request.run_id,
                    request.runtime_dir,
                    request.metadata,
                )
                .map_err(protocol_error::invalid_input)
            },
        )
        .await?;
        if response.msg_type == MSG_ERROR {
            let message = guest_control_proto::decode_error(&response.payload)
                .map_err(protocol_error::invalid_data)?;
            return Err(io::Error::other(message.to_owned()));
        }
        if response.msg_type != MSG_GUEST_AGENT_INSTRUCTIONS_RESULT {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "unexpected instruction result type",
            ));
        }
        let decoded = decode_guest_agent_instructions_result(&response.payload)
            .map_err(protocol_error::invalid_data)?;
        let (stdout, stdout_truncated) =
            owned_capture(decoded.stdout, "guest storage manifest", "stdout")?;
        let (stderr, stderr_truncated) =
            owned_capture(decoded.stderr, "guest storage manifest", "stderr")?;
        Ok(GuestStorageManifestResult {
            resources: None,
            termination: decoded.termination,
            duration_ms: decoded.duration_ms,
            stdout,
            stderr,
            stdout_truncated,
            stderr_truncated,
            diagnostic: decoded.diagnostic.to_owned(),
        })
    }

    /// Apply canonical manifest bytes through the fixed guest storage helper.
    ///
    /// The guest chooses the executable, argument, identity, containment, and
    /// output bounds. `request_timeout` covers request encoding/write and the
    /// terminal-result wait. This is a tracked normal operation; abandoning it
    /// after the write boundary makes the connection non-parkable.
    pub async fn guest_storage_manifest(
        &self,
        manifest_json: &[u8],
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
    ) -> io::Result<GuestStorageManifestResult> {
        self.guest_storage_manifest_inner(
            manifest_json,
            run_id,
            runtime_dir,
            process_timeout_ms,
            request_timeout,
            None,
        )
        .await
    }

    /// Apply the same request while retaining fixed Host phases and optional
    /// content-free Guest timing/resource observations.
    ///
    /// The record is reset at entry. Completed attempts survive returned errors;
    /// unobserved phases remain absent. Observations do not change the deadline,
    /// normal-operation ownership, result, or partial-write cancellation policy.
    pub async fn guest_storage_manifest_with_timing(
        &self,
        manifest_json: &[u8],
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
        timing: &mut StorageManifestRequestTiming,
    ) -> io::Result<GuestStorageManifestResult> {
        *timing = StorageManifestRequestTiming::default();
        self.guest_storage_manifest_inner(
            manifest_json,
            run_id,
            runtime_dir,
            process_timeout_ms,
            request_timeout,
            Some(timing),
        )
        .await
    }

    async fn guest_storage_manifest_inner(
        &self,
        manifest_json: &[u8],
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
        mut timing: Option<&mut StorageManifestRequestTiming>,
    ) -> io::Result<GuestStorageManifestResult> {
        let response = normal_request_on_shared_with_timing_frame_builder(
            &self.shared,
            TERMINAL_MSG_TYPES,
            request_timeout,
            FrameWriteObserver::noop(),
            |seq| {
                let mut frame = Vec::new();
                let suffix = if manifest_json.len() >= BORROWED_STORAGE_FRAME_MIN_BYTES
                    && manifest_json.starts_with(INPUT_MAGIC)
                {
                    encode_guest_storage_manifest_request_frame_prefix_into(
                        &mut frame,
                        seq,
                        process_timeout_ms,
                        run_id,
                        runtime_dir,
                        manifest_json,
                    )
                    .map_err(protocol_error::invalid_input)?
                } else {
                    encode_guest_storage_manifest_request_frame_into(
                        &mut frame,
                        seq,
                        process_timeout_ms,
                        run_id,
                        runtime_dir,
                        manifest_json,
                    )
                    .map_err(protocol_error::invalid_input)?;
                    &[]
                };
                Ok(OutboundFrame::bytes(frame, suffix))
            },
            timing.as_deref_mut().map(|timing| &mut timing.host),
        )
        .await?;

        let decode_started = timing.as_ref().map(|_| Instant::now());
        let result = decode_storage_manifest_response(response, run_id, timing.as_deref_mut());
        if let (Some(timing), Some(started)) = (timing, decode_started) {
            timing.host.result_decode = Some(started.elapsed());
        }
        result
    }
}

fn decode_storage_manifest_response(
    response: RawMessage,
    run_id: &str,
    timing: Option<&mut StorageManifestRequestTiming>,
) -> io::Result<GuestStorageManifestResult> {
    validate_fixed_helper_response(
        &response,
        MSG_GUEST_STORAGE_MANIFEST_RESULT,
        "guest storage manifest",
    )?;

    let decoded = decode_guest_storage_manifest_result(&response.payload)
        .map_err(protocol_error::invalid_data)?;
    let resources = if decoded.resource_summary.is_empty() {
        None
    } else {
        let snapshot =
            serde_json::from_slice::<StorageResourceAvailability>(decoded.resource_summary)
                .and_then(|metadata| {
                    if metadata.storage_resource_available {
                        serde_json::from_slice::<StorageResourceUsage>(decoded.resource_summary)
                            .map(Some)
                    } else {
                        Ok(None)
                    }
                });
        match snapshot {
            Ok(Some(resources)) if resources.matches_request(run_id, response.seq) => {
                Some(resources)
            }
            Ok(None) => None,
            _ => {
                // Optional evidence cannot fail a valid core result. Never
                // log raw peer bytes or parser errors containing those bytes.
                tracing::warn!(
                    request_seq = response.seq,
                    "storage resource summary unavailable: invalid metadata"
                );
                None
            }
        }
    };
    if let Some(timing) = timing {
        // Parse optional timing independently: malformed timing cannot erase a
        // valid resource snapshot or the terminal result. No raw metadata leaves
        // this bounded decoder.
        if let Some(guest) =
            serde_json::from_slice::<StorageControlTimingMetadata>(decoded.resource_summary)
                .ok()
                .and_then(|metadata| metadata.storage_control_timing)
        {
            timing.guest = StorageManifestGuestTiming {
                request_ownership_us: guest.request_ownership_us,
                worker_wait_us: guest.worker_wait_us,
                response_prepare_us: guest.response_prepare_us,
            };
        }
        if let Some(resources) = &resources {
            timing.resources = StorageManifestResources {
                containment_wall_us: Some(resources.containment_wall_us),
                collection_us: Some(resources.collection_us),
                cpu_usage_us: resources.cpu_usage_usec,
                cpu_throttled_us: resources.cpu_throttled_usec,
                memory_peak_bytes: resources.memory_peak_bytes,
                memory_events_oom: resources.memory_events_oom,
                memory_events_oom_kill: resources.memory_events_oom_kill,
                memory_events_oom_group_kill: resources.memory_events_oom_group_kill,
                pids_events_max: resources.pids_events_max,
            };
        }
    }
    let decoded = decoded.result;
    let (stdout, stdout_truncated) =
        owned_capture(decoded.stdout, "guest storage manifest", "stdout")?;
    let (stderr, stderr_truncated) =
        owned_capture(decoded.stderr, "guest storage manifest", "stderr")?;
    Ok(GuestStorageManifestResult {
        resources,
        termination: decoded.termination,
        duration_ms: decoded.duration_ms,
        stdout,
        stderr,
        stdout_truncated,
        stderr_truncated,
        diagnostic: decoded.diagnostic.to_owned(),
    })
}
