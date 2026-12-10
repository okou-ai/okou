use guest_contracts::storage_resources::{
    StorageControlTimingMetadata, StorageResourceAvailability, StorageResourceUsage,
};
use sandbox::{
    StorageManifestGuestTiming, StorageManifestPayload, StorageManifestPipelineContinuation,
    StorageManifestPipelineGate, StorageManifestRequestTiming, StorageManifestResources,
};
use std::io;
use std::sync::Arc;
use std::time::{Duration, Instant};

use guest_control_proto::{
    ExecTermination, MSG_ERROR, MSG_GUEST_STORAGE_MANIFEST_RESULT, RawMessage,
    decode_guest_storage_manifest_result, encode_guest_storage_manifest_next_request_frame_into,
    encode_guest_storage_manifest_next_request_frame_parts,
    encode_guest_storage_manifest_request_frame_into,
    encode_guest_storage_manifest_request_frame_parts,
};
use tokio::sync::oneshot;
use tokio::time;

use crate::connection::{
    OutboundFrame, PendingRequestGuard, RequestBudget, Shared, await_pending_response,
    mark_pending_normal_operation_possible_guest_write, register_pending_normal_response,
    request_timeout_error, write_request_frame_with_builder_and_progress,
};
use crate::helper_output::owned_capture;
use crate::protocol_error;
use crate::request_progress::RequestWriteProgress;
use crate::{
    FrameWriteObserver, GuestControlClient, normal_request_on_shared_with_timing_frame_builder,
    normal_request_on_shared_with_write_observer_frame_builder, validate_fixed_helper_response,
};

const TERMINAL_MSG_TYPES: &[u8] = &[MSG_ERROR, MSG_GUEST_STORAGE_MANIFEST_RESULT];
const PIPELINE_ABORT_DRAIN_TIMEOUT: Duration = Duration::from_secs(5);

/// One batch in a bounded 1-deep pipelined guest storage-manifest sequence.
pub struct GuestStorageManifestPipelineRequest<'a> {
    /// Canonical JSON or validated vectored binary storage-files input.
    pub payload: StorageManifestPayload<'a>,
    /// Run identity exposed to the guest helper.
    pub run_id: &'a str,
    /// Absolute guest runtime directory exposed to the guest helper.
    pub runtime_dir: &'a str,
    /// Guest-side helper timeout in milliseconds.
    pub process_timeout_ms: u32,
    /// Host end-to-end budget covering frame write and terminal response wait.
    pub request_timeout: Duration,
}

/// Terminal outcome and host-measured duration for one pipelined batch.
pub struct GuestStorageManifestPipelineOutcome {
    /// Decoded helper result or transport/protocol error.
    pub result: io::Result<GuestStorageManifestResult>,
    /// Elapsed wall time anchored right before this batch's request write
    /// through result decode (at least `guest_duration_ms` when available).
    pub duration: Duration,
}

/// Batch outcomes and continuation status returned by
/// [`GuestControlClient::guest_storage_manifest_pipeline_with_gate`].
pub struct GuestStorageManifestGatedPipelineResult {
    /// Completed or failed batch outcomes in request order.
    pub outcomes: Vec<GuestStorageManifestPipelineOutcome>,
    /// Readiness-gate continuation status when prefix batches succeeded.
    pub continuation: StorageManifestPipelineContinuation,
}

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
            return Err(protocol_error::guest_error(&response.payload));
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

    /// Apply a bounded canonical manifest or vectored binary payload through the fixed guest storage helper.
    ///
    /// The guest chooses the executable, argument, identity, containment, and
    /// output bounds. `request_timeout` covers request encoding/write and the
    /// terminal-result wait. This is a tracked normal operation; abandoning it
    /// after the write boundary makes the connection non-parkable.
    pub async fn guest_storage_manifest(
        &self,
        payload: StorageManifestPayload<'_>,
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
    ) -> io::Result<GuestStorageManifestResult> {
        self.guest_storage_manifest_inner(
            payload,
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
        payload: StorageManifestPayload<'_>,
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
        timing: &mut StorageManifestRequestTiming,
    ) -> io::Result<GuestStorageManifestResult> {
        *timing = StorageManifestRequestTiming::default();
        self.guest_storage_manifest_inner(
            payload,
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
        payload: StorageManifestPayload<'_>,
        run_id: &str,
        runtime_dir: &str,
        process_timeout_ms: u32,
        request_timeout: Duration,
        mut timing: Option<&mut StorageManifestRequestTiming>,
    ) -> io::Result<GuestStorageManifestResult> {
        let request = GuestStorageManifestPipelineRequest {
            payload,
            run_id,
            runtime_dir,
            process_timeout_ms,
            request_timeout,
        };
        let response = normal_request_on_shared_with_timing_frame_builder(
            &self.shared,
            TERMINAL_MSG_TYPES,
            request_timeout,
            FrameWriteObserver::noop(),
            |seq| build_storage_manifest_frame(seq, None, &request),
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

    /// Apply a sequence of bounded storage manifests in order using bounded
    /// 1-deep pipelining (`0x18` for the first batch, `0x2A` for each successor).
    ///
    /// At most two batches are in flight at any time (`active = i`,
    /// `prefetched = i + 1`). Each returned outcome anchors `duration` right
    /// before that batch's request write through result decode so
    /// `duration >= guest_duration_ms`.
    ///
    /// Stops at the first transport/protocol error or non-zero helper exit.
    /// If a predecessor receives a terminal failure reply while its successor
    /// was already sent, the successor's terminal reply is drained so the
    /// normal-operation tracker returns to `Idle` and the connection remains
    /// parkable. If writing a successor fails, the already-transmitted
    /// predecessor is still awaited before returning.
    pub async fn guest_storage_manifest_pipeline(
        &self,
        requests: &[GuestStorageManifestPipelineRequest<'_>],
        timings: &mut [StorageManifestRequestTiming],
    ) -> Vec<GuestStorageManifestPipelineOutcome> {
        self.guest_storage_manifest_pipeline_with_gate(requests, None, timings)
            .await
            .outcomes
    }

    /// Apply a sequence of bounded storage manifests with an optional
    /// readiness gate before transmitting `gate.batch_index`.
    ///
    /// When `gate.ready` resolves to `true` while batch `gate.batch_index - 1`
    /// is still in flight, batch `gate.batch_index` is transmitted immediately
    /// over `0x2A` (`after_seq = predecessor.seq`). If `gate.ready` resolves to
    /// `false` or drops while the predecessor is in flight, the predecessor is
    /// still awaited to completion and no gated batch is transmitted. If the
    /// predecessor finishes before `gate.ready`, a failed predecessor returns
    /// immediately while a succeeded predecessor awaits `gate.ready` and starts
    /// batch `gate.batch_index` with a fresh `0x18` frame on `Ok(true)`.
    pub async fn guest_storage_manifest_pipeline_with_gate(
        &self,
        requests: &[GuestStorageManifestPipelineRequest<'_>],
        mut gate: Option<StorageManifestPipelineGate>,
        timings: &mut [StorageManifestRequestTiming],
    ) -> GuestStorageManifestGatedPipelineResult {
        for timing in timings.iter_mut() {
            *timing = StorageManifestRequestTiming::default();
        }
        if let Some(active_gate) = &gate
            && (active_gate.batch_index == 0 || active_gate.batch_index >= requests.len())
        {
            return GuestStorageManifestGatedPipelineResult {
                outcomes: vec![GuestStorageManifestPipelineOutcome {
                    result: Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        format!(
                            "invalid storage manifest pipeline gate index {} for {} batches",
                            active_gate.batch_index,
                            requests.len()
                        ),
                    )),
                    duration: Duration::ZERO,
                }],
                continuation: StorageManifestPipelineContinuation::Completed,
            };
        }
        let Some(first_request) = requests.first() else {
            return GuestStorageManifestGatedPipelineResult {
                outcomes: Vec::new(),
                continuation: StorageManifestPipelineContinuation::Completed,
            };
        };

        let mut outcomes = Vec::with_capacity(requests.len());
        let first =
            match send_pipeline_batch(&self.shared, 0, first_request, None, timings.first_mut())
                .await
            {
                Ok(inflight) => inflight,
                Err((error, duration)) => {
                    outcomes.push(GuestStorageManifestPipelineOutcome {
                        result: Err(error),
                        duration,
                    });
                    return GuestStorageManifestGatedPipelineResult {
                        outcomes,
                        continuation: StorageManifestPipelineContinuation::Completed,
                    };
                }
            };

        let mut active = Some(first);
        let mut prefetched: Option<InFlightStorageBatch> = None;
        let mut continuation = StorageManifestPipelineContinuation::Completed;

        while let Some(current) = active.take() {
            let current_idx = current.index;
            let Some(current_req) = requests.get(current_idx) else {
                break;
            };
            let next_idx = current_idx + 1;

            if prefetched.is_none()
                && let Some(mut active_gate) =
                    gate.take_if(|active_gate| active_gate.batch_index == next_idx)
            {
                let Some(next_req) = requests.get(next_idx) else {
                    break;
                };
                let InFlightStorageBatch {
                    index: _,
                    seq: current_seq,
                    request_timeout: _,
                    budget: current_budget,
                    rx: current_rx,
                    _pending_guard,
                    write_started: current_write_started,
                    response_wait_started: current_response_wait_started,
                } = current;
                let current_response = await_pending_response(current_rx, &current_budget);
                tokio::pin!(current_response);

                enum GateRace {
                    CurrentFinished(io::Result<RawMessage>),
                    GateResolved(Result<bool, oneshot::error::RecvError>),
                }

                let race = tokio::select! {
                    biased;
                    response = &mut current_response => GateRace::CurrentFinished(response),
                    ready = &mut active_gate.ready => GateRace::GateResolved(ready),
                };

                match race {
                    GateRace::CurrentFinished(response) => {
                        let (outcome, _received_wire_reply) = decode_pipeline_response(
                            response,
                            current_req.run_id,
                            current_write_started,
                            current_response_wait_started,
                            timings.get_mut(current_idx),
                        );
                        drop(_pending_guard);
                        let succeeded = pipeline_outcome_succeeded(&outcome);
                        outcomes.push(outcome);
                        if !succeeded {
                            break;
                        }
                        match active_gate.ready.await {
                            Ok(true) => {
                                match send_pipeline_batch(
                                    &self.shared,
                                    next_idx,
                                    next_req,
                                    None,
                                    timings.get_mut(next_idx),
                                )
                                .await
                                {
                                    Ok(next_inflight) => active = Some(next_inflight),
                                    Err((error, duration)) => {
                                        outcomes.push(GuestStorageManifestPipelineOutcome {
                                            result: Err(error),
                                            duration,
                                        });
                                        break;
                                    }
                                }
                            }
                            Ok(false) => {
                                continuation = StorageManifestPipelineContinuation::Declined;
                                break;
                            }
                            Err(_) => {
                                continuation = StorageManifestPipelineContinuation::Lost;
                                break;
                            }
                        }
                        continue;
                    }
                    GateRace::GateResolved(gate_result) => {
                        let mut prefetch_write_error: Option<(io::Error, Duration)> = None;
                        let mut gate_stop: Option<StorageManifestPipelineContinuation> = None;
                        match gate_result {
                            Ok(true) => {
                                match send_pipeline_batch(
                                    &self.shared,
                                    next_idx,
                                    next_req,
                                    Some(current_seq),
                                    timings.get_mut(next_idx),
                                )
                                .await
                                {
                                    Ok(next_inflight) => prefetched = Some(next_inflight),
                                    Err(error) => prefetch_write_error = Some(error),
                                }
                            }
                            Ok(false) => {
                                gate_stop = Some(StorageManifestPipelineContinuation::Declined);
                            }
                            Err(_) => {
                                gate_stop = Some(StorageManifestPipelineContinuation::Lost);
                            }
                        }

                        let response = current_response.await;
                        let (outcome, received_wire_reply) = decode_pipeline_response(
                            response,
                            current_req.run_id,
                            current_write_started,
                            current_response_wait_started,
                            timings.get_mut(current_idx),
                        );
                        drop(_pending_guard);
                        let succeeded = pipeline_outcome_succeeded(&outcome);
                        outcomes.push(outcome);

                        if !succeeded {
                            drain_aborted_prefetch(received_wire_reply, prefetched.take()).await;
                            break;
                        }
                        if let Some(stop) = gate_stop {
                            continuation = stop;
                            break;
                        }
                        if let Some((error, duration)) = prefetch_write_error {
                            outcomes.push(GuestStorageManifestPipelineOutcome {
                                result: Err(error),
                                duration,
                            });
                            break;
                        }
                        if let Some(next) = prefetched.take() {
                            match promote_prefetched_batch(next) {
                                Ok(promoted) => active = Some(promoted),
                                Err((error, duration)) => {
                                    outcomes.push(GuestStorageManifestPipelineOutcome {
                                        result: Err(error),
                                        duration,
                                    });
                                    break;
                                }
                            }
                        }
                        continue;
                    }
                }
            }

            let mut prefetch_write_error: Option<(io::Error, Duration)> = None;
            if prefetched.is_none()
                && let Some(next_req) = requests.get(next_idx)
            {
                match send_pipeline_batch(
                    &self.shared,
                    next_idx,
                    next_req,
                    Some(current.seq),
                    timings.get_mut(next_idx),
                )
                .await
                {
                    Ok(next_inflight) => prefetched = Some(next_inflight),
                    Err(error) => prefetch_write_error = Some(error),
                }
            }

            let (outcome, received_wire_reply) =
                finish_pipeline_batch(current, current_req.run_id, timings.get_mut(current_idx))
                    .await;
            let succeeded = pipeline_outcome_succeeded(&outcome);
            outcomes.push(outcome);

            if !succeeded {
                drain_aborted_prefetch(received_wire_reply, prefetched.take()).await;
                break;
            }

            if let Some((error, duration)) = prefetch_write_error {
                outcomes.push(GuestStorageManifestPipelineOutcome {
                    result: Err(error),
                    duration,
                });
                break;
            }

            if let Some(next) = prefetched.take() {
                match promote_prefetched_batch(next) {
                    Ok(promoted) => active = Some(promoted),
                    Err((error, duration)) => {
                        outcomes.push(GuestStorageManifestPipelineOutcome {
                            result: Err(error),
                            duration,
                        });
                        break;
                    }
                }
            }
        }

        GuestStorageManifestGatedPipelineResult {
            outcomes,
            continuation,
        }
    }
}

struct InFlightStorageBatch {
    index: usize,
    seq: u32,
    request_timeout: Duration,
    budget: RequestBudget,
    rx: oneshot::Receiver<RawMessage>,
    _pending_guard: PendingRequestGuard,
    write_started: Instant,
    response_wait_started: Instant,
}

fn build_storage_manifest_frame<'a>(
    seq: u32,
    after_seq: Option<u32>,
    request: &GuestStorageManifestPipelineRequest<'a>,
) -> io::Result<OutboundFrame<'a>> {
    match (after_seq, request.payload) {
        (None, StorageManifestPayload::Json(manifest_json)) => {
            let mut frame = Vec::new();
            encode_guest_storage_manifest_request_frame_into(
                &mut frame,
                seq,
                request.process_timeout_ms,
                request.run_id,
                request.runtime_dir,
                manifest_json,
            )
            .map_err(protocol_error::invalid_input)?;
            Ok(OutboundFrame::bytes(frame))
        }
        (None, StorageManifestPayload::Binary(input)) => {
            encode_guest_storage_manifest_request_frame_parts(
                seq,
                request.process_timeout_ms,
                request.run_id,
                request.runtime_dir,
                input,
            )
            .map(OutboundFrame::StorageManifest)
            .map_err(protocol_error::invalid_input)
        }
        (Some(after_seq), StorageManifestPayload::Json(manifest_json)) => {
            let mut frame = Vec::new();
            encode_guest_storage_manifest_next_request_frame_into(
                &mut frame,
                seq,
                after_seq,
                request.process_timeout_ms,
                request.run_id,
                request.runtime_dir,
                manifest_json,
            )
            .map_err(protocol_error::invalid_input)?;
            Ok(OutboundFrame::bytes(frame))
        }
        (Some(after_seq), StorageManifestPayload::Binary(input)) => {
            encode_guest_storage_manifest_next_request_frame_parts(
                seq,
                after_seq,
                request.process_timeout_ms,
                request.run_id,
                request.runtime_dir,
                input,
            )
            .map(OutboundFrame::StorageManifest)
            .map_err(protocol_error::invalid_input)
        }
    }
}

async fn send_pipeline_batch<'a>(
    shared: &Arc<Shared>,
    index: usize,
    request: &GuestStorageManifestPipelineRequest<'a>,
    after_seq: Option<u32>,
    mut timing: Option<&mut StorageManifestRequestTiming>,
) -> Result<InFlightStorageBatch, (io::Error, Duration)> {
    let write_started = Instant::now();
    let budget = match RequestBudget::new(request.request_timeout) {
        Ok(budget) => budget,
        Err(error) => return Err((error, write_started.elapsed())),
    };
    let setup_started = timing.as_ref().map(|_| Instant::now());
    let registration = register_pending_normal_response(shared, TERMINAL_MSG_TYPES);
    if let (Some(timing), Some(started)) = (timing.as_deref_mut(), setup_started) {
        timing.host.setup = Some(started.elapsed());
    }
    let (rx, pending_guard) = match registration {
        Ok(registered) => registered,
        Err(error) => return Err((error, write_started.elapsed())),
    };

    let route_id = pending_guard.route_id();
    let seq = route_id.wire_seq();
    let progress = RequestWriteProgress::default();
    let write_result = time::timeout_at(
        budget.deadline(),
        write_request_frame_with_builder_and_progress(
            shared,
            seq,
            |seq| build_storage_manifest_frame(seq, after_seq, request),
            &budget,
            || mark_pending_normal_operation_possible_guest_write(shared, route_id),
            &progress,
            timing.map(|timing| &mut timing.host),
        ),
    )
    .await
    .map_err(|_| request_timeout_error(progress.timeout_stage(), budget.timeout()))
    .and_then(|res| res);

    if let Err(error) = write_result {
        return Err((error, write_started.elapsed()));
    }

    let response_wait_started = Instant::now();
    Ok(InFlightStorageBatch {
        index,
        seq,
        request_timeout: request.request_timeout,
        budget,
        rx,
        _pending_guard: pending_guard,
        write_started,
        response_wait_started,
    })
}

fn pipeline_outcome_succeeded(outcome: &GuestStorageManifestPipelineOutcome) -> bool {
    matches!(
        &outcome.result,
        Ok(result) if result.termination == ExecTermination::Exited { exit_code: 0 }
    )
}

async fn drain_aborted_prefetch(
    received_wire_reply: bool,
    prefetched: Option<InFlightStorageBatch>,
) {
    if received_wire_reply
        && let Some(next) = prefetched
        && let Ok(drain_budget) =
            RequestBudget::new(next.request_timeout.min(PIPELINE_ABORT_DRAIN_TIMEOUT))
    {
        // Guest aborts the already-queued successor without spawning a helper;
        // draining that MSG_ERROR completes NormalOperationToken[i+1] so the
        // connection returns to Idle while bounding any stalled-peer wait to 5s.
        let _ = await_pending_response(next.rx, &drain_budget).await;
    }
}

fn promote_prefetched_batch(
    mut next: InFlightStorageBatch,
) -> Result<InFlightStorageBatch, (io::Error, Duration)> {
    // Batch `next` only starts its Guest execution timer when predecessor
    // `current` finishes, so give `next` its full response-wait budget from
    // promotion rather than prefetch time.
    match RequestBudget::new(next.request_timeout) {
        Ok(promoted_budget) => {
            next.budget = promoted_budget;
            Ok(next)
        }
        Err(error) => Err((error, next.write_started.elapsed())),
    }
}

async fn finish_pipeline_batch(
    inflight: InFlightStorageBatch,
    run_id: &str,
    timing: Option<&mut StorageManifestRequestTiming>,
) -> (GuestStorageManifestPipelineOutcome, bool) {
    let response = await_pending_response(inflight.rx, &inflight.budget).await;
    decode_pipeline_response(
        response,
        run_id,
        inflight.write_started,
        inflight.response_wait_started,
        timing,
    )
}

fn decode_pipeline_response(
    response: io::Result<RawMessage>,
    run_id: &str,
    write_started: Instant,
    response_wait_started: Instant,
    mut timing: Option<&mut StorageManifestRequestTiming>,
) -> (GuestStorageManifestPipelineOutcome, bool) {
    if let Some(timing) = timing.as_deref_mut() {
        timing.host.response_wait = Some(response_wait_started.elapsed());
    }
    match response {
        Ok(response) => {
            let decode_started = timing.as_ref().map(|_| Instant::now());
            let result = decode_storage_manifest_response(response, run_id, timing.as_deref_mut());
            if let (Some(timing), Some(started)) = (timing, decode_started) {
                timing.host.result_decode = Some(started.elapsed());
            }
            (
                GuestStorageManifestPipelineOutcome {
                    result,
                    duration: write_started.elapsed(),
                },
                true,
            )
        }
        Err(error) => (
            GuestStorageManifestPipelineOutcome {
                result: Err(error),
                duration: write_started.elapsed(),
            },
            false,
        ),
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
