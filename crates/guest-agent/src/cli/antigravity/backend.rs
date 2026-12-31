//! Antigravity ACP execution backend with mid-turn steer support.

use std::collections::{BTreeMap, HashMap, VecDeque};
use std::future::Future;
use std::path::{Path, PathBuf};
use std::time::Duration;

use api_contracts::generated::constants::runners::NATIVE_CONTEXT_RECOVERY_PROMPT;
use guest_contracts::diagnostics::{CliObservedExitDiagnostic, FailureDetailSource};
use guest_telemetry::{log_info, log_warn};
use serde_json::{Map, Value, json};

use crate::active_input::{ActiveInputFrame, ActiveInputWriter};
use crate::cli::event_delivery::{EventDeliveryRuntime, EventDeliverySender};
use crate::cli::heartbeat_monitor::wait_for_native_heartbeat;
use crate::cli::jsonl_result::JsonlResultSummary;
use crate::cli::native_execution::{
    ANTIGRAVITY_ACP_LABEL, NativeRunError, NativeRunOutcome, NativeRunOutput,
    native_execution_result, run_with_execution_deadline,
};
use crate::cli::{
    CliEventIngestor, CliExecutionControls, CliExecutionResult, CliFailureDiagnostic,
    CliRuntimeConfig, CliStartupTiming, HeartbeatMonitor, LOG_TAG, ParsedEventAction, child_env,
    cli_exit_summary_from_status, session_output, user_env_value,
};
use crate::env::Framework;
use crate::error::AgentError;
use crate::http::HttpClient;
use crate::paths;

use super::acp::{
    AcpIncoming, AntigravityAcpClient, AntigravityAcpConfig, AntigravityAcpError, JsonRpcError,
};
use super::events::{EventProjector, PromptFailure, TurnActivity};
use super::{Launch, configure_env};

const ACP_EVENT_LABEL: &str = "antigravity acp session";
/// Exceeds `agy`'s internal 5-second `holdTurnWithMuHeld` / `FinishTurnAfter`
/// cancel release timers so timeout and user-cancellation paths can drain the
/// in-flight `session/prompt` response and run `session/close` + EOF SQLite
/// checkpointing, while staying within the Runner's 90-second supervision grace.
const CANCEL_GRACE: Duration = Duration::from_secs(8);
/// Bounds silence after a post-handoff recognized terminal error notice so
/// `agy 1.5.25` runs do not hang until the execution deadline when an
/// active-turn model error orphans the steered `session/prompt` response.
/// Exceeds `agy`'s 5-second internal turn timers and ordinary SSE streaming
/// pauses so quoted `"\n⚠ ..."` prose is not prematurely cancelled.
/// Removable once all deployed sandboxes run an upstream `agy` release that
/// settles handed-off steered prompts after active-turn executor errors.
const ORPHANED_TERMINAL_NOTICE_GRACE: Duration = Duration::from_secs(10);
const MAX_OPERATOR_STDERR_LINES: usize = 20;
const MAX_OPERATOR_STDERR_LINE_BYTES: usize = 4096;
const REDACTED_URL: &str = "[redacted-url]";

enum AcpRunEvent {
    Incoming(Result<AcpIncoming, AntigravityAcpError>),
    ActiveInput(Option<ActiveInputFrame>),
    OrphanedTerminalNoticeTimedOut,
}

struct EventSink<'a, 'startup> {
    ingestor: &'a mut CliEventIngestor<'startup>,
    should_send_events: bool,
    event_tx: &'a EventDeliverySender,
}

impl EventSink<'_, '_> {
    async fn ingest(&mut self, event: Value) -> Result<(), AgentError> {
        let action = self.ingestor.begin_event(&event, Framework::Antigravity);
        if matches!(action, ParsedEventAction::Forward) {
            self.ingestor
                .enqueue_event(event, self.should_send_events, self.event_tx)?;
        }
        Ok(())
    }

    async fn ingest_all(&mut self, events: Vec<Value>) -> Result<(), AgentError> {
        for event in events {
            self.ingest(event).await?;
        }
        Ok(())
    }

    async fn emit_terminal_events(
        &mut self,
        events: Vec<Value>,
    ) -> Result<Option<JsonlResultSummary>, AgentError> {
        let mut summary = None;
        for event in events {
            if event.get("type").and_then(Value::as_str) == Some("result") {
                summary = Some(JsonlResultSummary::from_event(&event));
                if let Some(result) = event.get("result").and_then(Value::as_str) {
                    println!("{result}");
                }
            }
            self.ingest(event).await?;
        }
        Ok(summary)
    }
}

pub(in crate::cli) async fn execute_antigravity_acp_for_runtime(
    mut heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    log_info!(LOG_TAG, "Starting antigravity acp execution...");

    let should_send_events = http.has_api();
    let event_delivery = EventDeliveryRuntime::start_with_options(
        http.clone(),
        &runtime.run_id,
        crate::cli::event_delivery::EventDeliveryOptions {
            debug_run: runtime.debug_run,
            activity_snapshot_path: Some(std::path::PathBuf::from(
                runtime.activity_snapshot_file.as_ref(),
            )),
        },
    )?;

    let run_result = run_antigravity_acp(
        &mut heartbeat_monitor,
        &http,
        should_send_events,
        event_delivery.sender(),
        controls,
        runtime,
    )
    .await;

    event_delivery.finish_execution(run_result).await
}

async fn run_antigravity_acp(
    heartbeat_monitor: &mut HeartbeatMonitor,
    http: &HttpClient,
    should_send_events: bool,
    event_tx: &EventDeliverySender,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    let CliExecutionControls {
        mut active_input,
        user_cancellation,
        codex_startup: _,
        pi_startup: _,
        workload_containment,
        node_shutdown: _,
        session_metadata,
        #[cfg(feature = "test-support")]
            codex_turn_start_gate: _,
    } = controls;

    let launch = Launch::prepare(runtime)?;
    let acp_config = build_acp_config(&launch, runtime, workload_containment.cloned())?;

    let mut ingestor = CliEventIngestor::new_with_session_metadata(
        runtime,
        CliStartupTiming::default(),
        session_metadata,
        0,
    );
    let session_output = session_output::start(
        runtime.skip_session_output || !http.has_api(),
        runtime.run_id.as_ref(),
        user_env_value(runtime.user_env, "OKOU_CHAT_THREAD_ID"),
        session_output::FirstSessionOutputTiming {
            api_start_time: runtime.api_start_time.to_string(),
            ..Default::default()
        },
    );
    let mut projector = EventProjector::new(&launch.model.slug, session_output);
    let mut client = AntigravityAcpClient::spawn(acp_config)?;
    let active_input_controller = active_input.controller();
    let mut sink = EventSink {
        ingestor: &mut ingestor,
        should_send_events,
        event_tx,
    };

    let mut active_session_id: Option<String> = None;
    let mut in_flight_prompts: VecDeque<i64> = VecDeque::new();
    let mut pending_steered: HashMap<i64, ActiveInputFrame> = HashMap::new();
    // Steers whose own `session/prompt` request ID settled early with `end_turn`
    // while another prompt ID remained in flight (`agy` bundles concurrent steers
    // into the active turn and hands off completion ownership to a single ID,
    // which can also resolve a newer concurrent steer ID ahead of an older one).
    let mut handed_off_steered: BTreeMap<i64, ActiveInputFrame> = BTreeMap::new();

    let run = async {
        // 1. Initialize and configure the session before accepting prompts.
        let init_res = race_with_heartbeat(
            client.request_value(
                "initialize",
                json!({
                    "protocolVersion": 1,
                    "clientCapabilities": {},
                    "clientInfo": {
                        "name": "okou-guest-agent",
                        "version": env!("CARGO_PKG_VERSION"),
                    },
                }),
            ),
            heartbeat_monitor,
        )
        .await?;
        if let Err(error) = init_res {
            return handle_acp_transport_or_rpc_error(error, &mut projector, &mut sink).await;
        }

        let (session_id, resumed) = match race_with_heartbeat(
            start_or_resume_session(&mut client, runtime),
            heartbeat_monitor,
        )
        .await?
        {
            Ok(session) => session,
            Err(error) => {
                return handle_acp_transport_or_rpc_error(error, &mut projector, &mut sink).await;
            }
        };
        active_session_id = Some(session_id.clone());
        let since_ms = resumed
            .then(|| {
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .ok()
                    .and_then(|duration| u64::try_from(duration.as_millis()).ok())
                    .filter(|&ms| ms > 0)
            })
            .flatten();
        projector.context = crate::cli::live_context::AcpContext::start(
            runtime,
            workload_containment,
            &session_id,
            since_ms,
        );
        sink.ingest(projector.begin_session(session_id.clone()))
            .await?;

        for (method, params) in [
            (
                "session/set_mode",
                json!({ "sessionId": &session_id, "modeId": "accept-edits" }),
            ),
            (
                "session/set_config_option",
                json!({
                    "sessionId": &session_id,
                    "configId": "model",
                    "value": &launch.model.family,
                }),
            ),
        ]
        .into_iter()
        .chain(runtime.reasoning_effort.map(|effort| {
            (
                "session/set_config_option",
                json!({
                    "sessionId": &session_id,
                    "configId": "thought_level",
                    "value": effort,
                }),
            )
        })) {
            let res = race_with_heartbeat(client.request_value(method, params), heartbeat_monitor)
                .await?;
            if let Err(error) = res {
                return handle_acp_transport_or_rpc_error(error, &mut projector, &mut sink).await;
            }
        }

        while let Some(notification) = client.pop_notification() {
            let events = projector.project_notification(&notification)?;
            sink.ingest_all(events).await?;
        }

        // 2. Send initial prompt.
        let initial_send = race_with_heartbeat(
            client.send_request(
                "session/prompt",
                prompt_params(&session_id, runtime.prompt.as_ref()),
            ),
            heartbeat_monitor,
        )
        .await?;
        let initial_id = match initial_send {
            Ok(id) => id,
            Err(error) => {
                return handle_acp_transport_or_rpc_error(error, &mut projector, &mut sink).await;
            }
        };
        in_flight_prompts.push_back(initial_id);

        let mut active_input_open = true;
        let mut turn_had_handoff = false;
        let mut orphaned_notice_deadline: Option<tokio::time::Instant> = None;

        // 3. Event and steer loop.
        loop {
            let event = next_acp_run_event(
                &mut client,
                &mut active_input,
                active_input_open,
                heartbeat_monitor,
                orphaned_notice_deadline,
            )
            .await?;
            match event {
                AcpRunEvent::OrphanedTerminalNoticeTimedOut => {
                    orphaned_notice_deadline = None;
                    let Some(latched) = projector.settle_terminal_notice() else {
                        continue;
                    };
                    log_warn!(
                        LOG_TAG,
                        "Antigravity ACP steered prompt did not settle within {}s after terminal notice; cancelling orphaned session",
                        ORPHANED_TERMINAL_NOTICE_GRACE.as_secs(),
                    );
                    sink.ingest_all(latched.events).await?;
                    fail_all_pending_steered(
                        &mut pending_steered,
                        &mut handed_off_steered,
                        &active_input,
                    );
                    active_input.close_terminal();
                    return settle_orphaned_terminal_notice(
                        &mut client,
                        &session_id,
                        &mut in_flight_prompts,
                        &mut projector,
                        &mut sink,
                        heartbeat_monitor,
                        latched.failure,
                    )
                    .await;
                }
                AcpRunEvent::ActiveInput(Some(frame)) => {
                    if let Some(early_result) = send_steered_prompt(
                        &mut client,
                        &active_input,
                        frame,
                        &session_id,
                        &mut in_flight_prompts,
                        &mut pending_steered,
                        &mut handed_off_steered,
                        &mut projector,
                        &mut sink,
                        heartbeat_monitor,
                    )
                    .await?
                    {
                        return Ok(early_result);
                    }
                    if orphaned_notice_deadline.is_some() {
                        orphaned_notice_deadline =
                            Some(tokio::time::Instant::now() + ORPHANED_TERMINAL_NOTICE_GRACE);
                    }
                }
                AcpRunEvent::ActiveInput(None) => {
                    active_input_open = false;
                }
                AcpRunEvent::Incoming(Err(error)) => {
                    fail_all_pending_steered(
                        &mut pending_steered,
                        &mut handed_off_steered,
                        &active_input,
                    );
                    active_input.close_terminal();
                    return handle_acp_transport_or_rpc_error(error, &mut projector, &mut sink)
                        .await;
                }
                AcpRunEvent::Incoming(Ok(AcpIncoming::Notification(notification))) => {
                    let projected = projector.project_notification_with_progress(&notification)?;
                    match projected.activity {
                        TurnActivity::Execution => {
                            orphaned_notice_deadline = None;
                            confirm_active_pending_steer(
                                initial_id,
                                &in_flight_prompts,
                                &mut pending_steered,
                                &mut handed_off_steered,
                                &active_input,
                            )?;
                        }
                        TurnActivity::TerminalNotice if turn_had_handoff => {
                            orphaned_notice_deadline =
                                Some(tokio::time::Instant::now() + ORPHANED_TERMINAL_NOTICE_GRACE);
                        }
                        TurnActivity::Text => orphaned_notice_deadline = None,
                        TurnActivity::Idle | TurnActivity::TerminalNotice => {}
                    }
                    sink.ingest_all(projected.events).await?;
                }
                AcpRunEvent::Incoming(Ok(AcpIncoming::Response {
                    id,
                    method,
                    outcome,
                })) => {
                    remove_in_flight_prompt(&mut in_flight_prompts, id);
                    orphaned_notice_deadline = None;
                    match outcome {
                        Ok(result) => {
                            turn_had_handoff = !in_flight_prompts.is_empty();
                            let flushed = projector.record_prompt_response(&result);
                            let failed_or_cancelled =
                                result.get("stopReason").and_then(Value::as_str)
                                    == Some("cancelled")
                                    || projector.has_terminal_prompt_failure();
                            if let Some(frame) = pending_steered.remove(&id) {
                                if failed_or_cancelled {
                                    active_input.mark_backend_failed(&frame);
                                } else {
                                    handed_off_steered.insert(id, frame);
                                }
                            }
                            if in_flight_prompts.is_empty() {
                                if failed_or_cancelled {
                                    fail_all_pending_steered(
                                        &mut pending_steered,
                                        &mut handed_off_steered,
                                        &active_input,
                                    );
                                } else {
                                    for (_, frame) in std::mem::take(&mut handed_off_steered) {
                                        active_input
                                            .mark_backend_accepted_without_replay(&frame)?;
                                    }
                                }
                            }
                            sink.ingest_all(flushed).await?;
                            if active_input_open && projector.has_terminal_prompt_failure() {
                                active_input.close_terminal();
                                active_input_open = false;
                            }
                            if in_flight_prompts.is_empty() {
                                if active_input_open
                                    && let Some(frame) = active_input.try_next_frame()
                                {
                                    if let Some(early_result) = send_steered_prompt(
                                        &mut client,
                                        &active_input,
                                        frame,
                                        &session_id,
                                        &mut in_flight_prompts,
                                        &mut pending_steered,
                                        &mut handed_off_steered,
                                        &mut projector,
                                        &mut sink,
                                        heartbeat_monitor,
                                    )
                                    .await?
                                    {
                                        return Ok(early_result);
                                    }
                                    continue;
                                }
                                active_input.close_terminal();
                                let (terminal, failure) = projector.finish_settled();
                                if let Some(diagnostic) = failure {
                                    return finish_failure_result(terminal, diagnostic, &mut sink)
                                        .await;
                                }
                                let jsonl_result = sink.emit_terminal_events(terminal).await?;
                                return Ok(acp_execution_result(
                                    0,
                                    None,
                                    jsonl_result,
                                    sink.ingestor.failure_diagnostic(),
                                ));
                            }
                        }
                        Err(rpc_error) => {
                            fail_all_pending_steered(
                                &mut pending_steered,
                                &mut handed_off_steered,
                                &active_input,
                            );
                            active_input.close_terminal();
                            return finish_rpc_error_result(
                                &method,
                                rpc_error,
                                &mut projector,
                                &mut sink,
                            )
                            .await;
                        }
                    }
                }
            }
        }
    };

    let mut run_outcome = run_with_execution_deadline(
        run,
        runtime.agent_execution_deadline,
        &user_cancellation,
        &active_input_controller,
    )
    .await;
    fail_all_pending_steered(&mut pending_steered, &mut handed_off_steered, &active_input);
    active_input.close_terminal();

    let cancelled_cleanly = if run_outcome.is_timeout_or_cancellation()
        && let Some(session_id) = active_session_id.as_deref()
        && !in_flight_prompts.is_empty()
    {
        match tokio::time::timeout(
            CANCEL_GRACE,
            cancel_active_session(
                &mut client,
                session_id,
                &mut in_flight_prompts,
                &mut projector,
                &mut sink,
            ),
        )
        .await
        {
            Ok(Ok(())) => true,
            Ok(Err(error)) => {
                log_warn!(
                    LOG_TAG,
                    "Antigravity ACP cancellation failed; terminating child: {error}"
                );
                false
            }
            Err(_) => {
                log_warn!(
                    LOG_TAG,
                    "Antigravity ACP cancellation timed out; terminating child"
                );
                false
            }
        }
    } else {
        false
    };

    if !cancelled_cleanly {
        let flushed = projector.flush_safe_text();
        if let Err(error) = sink.ingest_all(flushed).await {
            log_warn!(
                LOG_TAG,
                "Failed to flush buffered Antigravity assistant text before shutdown: {error}"
            );
        }
    }

    let shutdown_result = run_outcome
        .retire_child(
            &mut client,
            cancelled_cleanly,
            async |client| client.shutdown(active_session_id.as_deref()).await,
            AntigravityAcpClient::terminate,
            "Antigravity ACP shutdown failed after cancel; terminating",
        )
        .await;

    let succeeded_cleanly = shutdown_result.is_ok()
        && matches!(
            &run_outcome,
            NativeRunOutcome::Completed(result)
                if matches!(result.as_ref(), Ok(cli_result) if cli_result.exit_code == 0)
        );
    if !succeeded_cleanly {
        let raw_stderr = client.drain_stderr_tail().await;
        apply_stderr_disk_evidence(&mut run_outcome, &projector, raw_stderr);
        log_operator_stderr_tail(raw_stderr);
    }
    drop(client);

    // Keep the agent definition and hooks available until the child has exited.
    drop(launch);

    let active_input_result = run_outcome
        .finalize_active_input_after_shutdown(&active_input_controller, shutdown_result.is_ok())
        .await;

    run_outcome.finish(
        shutdown_result,
        active_input_result,
        NativeRunOutput::AntigravityAcp,
        || ingestor.failure_diagnostic(),
    )
}

#[allow(clippy::too_many_arguments)]
async fn send_steered_prompt(
    client: &mut AntigravityAcpClient,
    active_input: &ActiveInputWriter,
    frame: ActiveInputFrame,
    session_id: &str,
    in_flight_prompts: &mut VecDeque<i64>,
    pending_steered: &mut HashMap<i64, ActiveInputFrame>,
    handed_off_steered: &mut BTreeMap<i64, ActiveInputFrame>,
    projector: &mut EventProjector<'_>,
    sink: &mut EventSink<'_, '_>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<Option<CliExecutionResult>, NativeRunError> {
    log_info!(
        LOG_TAG,
        "Antigravity ACP active input steer: session_id={session_id} input_uuid={} in_flight={}",
        frame.uuid,
        in_flight_prompts.len(),
    );
    active_input.mark_writing(&frame.uuid);
    let send_res = race_with_heartbeat(
        client.send_request("session/prompt", prompt_params(session_id, &frame.text)),
        heartbeat_monitor,
    )
    .await;
    match send_res {
        Ok(Ok(req_id)) => {
            if let Some(context) = &mut projector.context {
                context.add_user(frame.text.len());
            }
            in_flight_prompts.push_back(req_id);
            active_input.mark_written_pending_confirmation(&frame.uuid);
            pending_steered.insert(req_id, frame);
            // Yield once after clearing `sink_in_flight` so a cancellation or
            // deadline firing mid-write settles immediately without polling
            // another ACP notification or response.
            tokio::task::yield_now().await;
            Ok(None)
        }
        Ok(Err(error)) => {
            active_input.mark_backend_failed(&frame);
            fail_all_pending_steered(pending_steered, handed_off_steered, active_input);
            active_input.close_terminal();
            handle_acp_transport_or_rpc_error(error, projector, sink)
                .await
                .map(Some)
        }
        Err(heartbeat_err) => {
            active_input.mark_backend_failed(&frame);
            fail_all_pending_steered(pending_steered, handed_off_steered, active_input);
            active_input.close_terminal();
            Err(heartbeat_err)
        }
    }
}

fn remove_in_flight_prompt(in_flight_prompts: &mut VecDeque<i64>, id: i64) {
    if let Some(index) = in_flight_prompts.iter().position(|&req_id| req_id == id) {
        in_flight_prompts.remove(index);
    }
}

fn confirm_active_pending_steer(
    initial_id: i64,
    in_flight_prompts: &VecDeque<i64>,
    pending_steered: &mut HashMap<i64, ActiveInputFrame>,
    handed_off_steered: &mut BTreeMap<i64, ActiveInputFrame>,
    active_input: &ActiveInputWriter,
) -> Result<(), AgentError> {
    let Some(&active_id) = in_flight_prompts.front() else {
        return Ok(());
    };
    if active_id == initial_id {
        return Ok(());
    }
    if let Some(active_frame) = pending_steered.remove(&active_id) {
        handed_off_steered.insert(active_id, active_frame);
    }
    for (_, frame) in std::mem::take(handed_off_steered) {
        active_input.mark_backend_accepted_without_replay(&frame)?;
    }
    Ok(())
}

fn fail_all_pending_steered(
    pending_steered: &mut HashMap<i64, ActiveInputFrame>,
    handed_off_steered: &mut BTreeMap<i64, ActiveInputFrame>,
    active_input: &ActiveInputWriter,
) {
    for (_, frame) in std::mem::take(handed_off_steered) {
        active_input.mark_backend_failed(&frame);
    }
    for (_, frame) in pending_steered.drain() {
        active_input.mark_backend_failed(&frame);
    }
}

#[allow(clippy::too_many_arguments)]
async fn settle_orphaned_terminal_notice(
    client: &mut AntigravityAcpClient,
    session_id: &str,
    in_flight_prompts: &mut VecDeque<i64>,
    projector: &mut EventProjector<'_>,
    sink: &mut EventSink<'_, '_>,
    heartbeat_monitor: &mut HeartbeatMonitor,
    failure: PromptFailure,
) -> Result<CliExecutionResult, NativeRunError> {
    if !in_flight_prompts.is_empty() {
        let cancel_outcome = tokio::select! {
            biased;
            timed = tokio::time::timeout(
                CANCEL_GRACE,
                cancel_active_session(
                    client,
                    session_id,
                    in_flight_prompts,
                    projector,
                    sink,
                ),
            ) => timed,
            heartbeat_result = wait_for_native_heartbeat(heartbeat_monitor), if heartbeat_monitor.is_some() => {
                return Err(NativeRunError::from_heartbeat(
                    heartbeat_result,
                    ANTIGRAVITY_ACP_LABEL,
                ));
            }
        };
        let cancel_failed = match cancel_outcome {
            Ok(Ok(())) => false,
            Ok(Err(error)) => {
                log_warn!(
                    LOG_TAG,
                    "Antigravity ACP orphaned-prompt cancellation failed; terminating child: {error}",
                );
                true
            }
            Err(_) => {
                log_warn!(
                    LOG_TAG,
                    "Antigravity ACP orphaned-prompt cancellation timed out; terminating child"
                );
                true
            }
        };
        if cancel_failed {
            client.terminate().await.map_err(AgentError::from)?;
        }
    }
    let (terminal, diagnostic) = projector.finish_failure(failure);
    finish_failure_result(terminal, diagnostic, sink).await
}

async fn cancel_active_session(
    client: &mut AntigravityAcpClient,
    session_id: &str,
    in_flight_prompts: &mut VecDeque<i64>,
    projector: &mut EventProjector<'_>,
    sink: &mut EventSink<'_, '_>,
) -> Result<(), AgentError> {
    client
        .notify("session/cancel", json!({ "sessionId": session_id }))
        .await?;
    let mut first_rpc_error: Option<AntigravityAcpError> = None;
    while !in_flight_prompts.is_empty() {
        let incoming = client.next_incoming("session/cancel drain").await?;
        match incoming {
            AcpIncoming::Notification(notification) => {
                let events = projector.project_notification(&notification)?;
                sink.ingest_all(events).await?;
            }
            AcpIncoming::Response {
                id,
                method,
                outcome,
            } => {
                remove_in_flight_prompt(in_flight_prompts, id);
                match outcome {
                    Ok(result) => {
                        let flushed = projector.record_prompt_response(&result);
                        sink.ingest_all(flushed).await?;
                    }
                    Err(rpc_error) => {
                        let flushed = projector.flush_safe_text();
                        sink.ingest_all(flushed).await?;
                        first_rpc_error.get_or_insert_with(|| AntigravityAcpError::Rpc {
                            method,
                            error: Box::new(rpc_error),
                        });
                    }
                }
            }
        }
    }
    if let Some(error) = first_rpc_error {
        return Err(error.into());
    }
    Ok(())
}

async fn handle_acp_transport_or_rpc_error(
    error: AntigravityAcpError,
    projector: &mut EventProjector<'_>,
    sink: &mut EventSink<'_, '_>,
) -> Result<CliExecutionResult, NativeRunError> {
    match error {
        AntigravityAcpError::Rpc { method, error } => {
            finish_rpc_error_result(&method, *error, projector, sink).await
        }
        AntigravityAcpError::ChildExited { status, .. } => {
            sink.ingest_all(projector.flush_safe_text()).await?;
            let (raw_exit_code, cli_observed_exit) = cli_exit_summary_from_status(&status);
            let exit_code = if raw_exit_code == 0 { 1 } else { raw_exit_code };
            let diagnostic = CliFailureDiagnostic {
                message: "Antigravity exited without a terminal result".into(),
                source: FailureDetailSource::FallbackExitCode,
                failure_reason: None,
                codex_failure: None,
                antigravity_failure: None,
            };
            Ok(acp_execution_result(
                exit_code,
                cli_observed_exit,
                None,
                Some(diagnostic),
            ))
        }
        AntigravityAcpError::Disconnected { .. } => {
            sink.ingest_all(projector.flush_safe_text()).await?;
            let diagnostic = CliFailureDiagnostic {
                message: "Antigravity exited without a terminal result".into(),
                source: FailureDetailSource::FallbackExitCode,
                failure_reason: None,
                codex_failure: None,
                antigravity_failure: None,
            };
            Ok(acp_execution_result(1, None, None, Some(diagnostic)))
        }
        other => Err(NativeRunError::Execution(other.into())),
    }
}

async fn finish_rpc_error_result(
    method: &str,
    rpc_error: JsonRpcError,
    projector: &mut EventProjector<'_>,
    sink: &mut EventSink<'_, '_>,
) -> Result<CliExecutionResult, NativeRunError> {
    let (events, diagnostic) = projector.finish_rpc_error(method, &rpc_error);
    finish_failure_result(events, diagnostic, sink).await
}

async fn finish_failure_result(
    events: Vec<Value>,
    diagnostic: CliFailureDiagnostic,
    sink: &mut EventSink<'_, '_>,
) -> Result<CliExecutionResult, NativeRunError> {
    sink.ingestor.replace_failure_diagnostic(diagnostic.clone());
    let jsonl_result = sink.emit_terminal_events(events).await?;
    Ok(acp_execution_result(
        1,
        None,
        jsonl_result,
        Some(diagnostic),
    ))
}

async fn next_acp_run_event(
    client: &mut AntigravityAcpClient,
    active_input: &mut ActiveInputWriter,
    active_input_open: bool,
    heartbeat_monitor: &mut HeartbeatMonitor,
    orphaned_notice_deadline: Option<tokio::time::Instant>,
) -> Result<AcpRunEvent, NativeRunError> {
    if active_input_open && let Some(frame) = active_input.try_next_frame() {
        return Ok(AcpRunEvent::ActiveInput(Some(frame)));
    }
    if let Some(notification) = client.pop_notification() {
        return Ok(AcpRunEvent::Incoming(Ok(AcpIncoming::Notification(
            notification,
        ))));
    }

    let orphaned_notice_sleep = async {
        match orphaned_notice_deadline {
            Some(deadline) => tokio::time::sleep_until(deadline).await,
            None => std::future::pending().await,
        }
    };
    tokio::pin!(orphaned_notice_sleep);

    tokio::select! {
        biased;
        frame = active_input.next_frame(), if active_input_open => {
            Ok(AcpRunEvent::ActiveInput(frame))
        }
        incoming = client.next_incoming(ACP_EVENT_LABEL) => {
            Ok(AcpRunEvent::Incoming(incoming))
        }
        heartbeat_result = wait_for_native_heartbeat(heartbeat_monitor), if heartbeat_monitor.is_some() => {
            Err(NativeRunError::from_heartbeat(heartbeat_result, ANTIGRAVITY_ACP_LABEL))
        }
        () = &mut orphaned_notice_sleep, if orphaned_notice_deadline.is_some() => {
            Ok(AcpRunEvent::OrphanedTerminalNoticeTimedOut)
        }
    }
}

fn build_acp_config(
    launch: &Launch,
    runtime: &CliRuntimeConfig<'_>,
    workload_containment: Option<crate::workload_containment::WorkloadContainment>,
) -> Result<AntigravityAcpConfig, AgentError> {
    let (binary, args) = launch
        .argv
        .split_first()
        .ok_or_else(|| AgentError::Execution("empty antigravity command".into()))?;
    let tool_placement_env = workload_containment
        .as_ref()
        .map(crate::workload_containment::WorkloadContainment::tool_placement_env);
    let child_env_values =
        build_child_env_values(child_env::values_for_runtime(runtime), tool_placement_env)?;
    Ok(AntigravityAcpConfig {
        binary: PathBuf::from(binary),
        args: args.to_vec(),
        child_env_values,
        current_dir: PathBuf::from(paths::CANONICAL_WORKING_DIR),
        workload_containment,
    })
}

pub(super) fn build_child_env_values(
    mut child_env_values: Vec<(String, String)>,
    tool_placement_env: Option<(&'static str, String)>,
) -> Result<Vec<(String, String)>, AgentError> {
    configure_env(&mut child_env_values);
    let prepend_tool_shim = if let Some((key, value)) = tool_placement_env {
        child_env_values.push((key.to_string(), value));
        true
    } else {
        false
    };
    let mut child_env_values = child_env::normalize_values(child_env_values);
    if prepend_tool_shim {
        prepend_tool_shim_to_path(&mut child_env_values)?;
    }
    Ok(child_env_values)
}

fn prepend_tool_shim_to_path(values: &mut [(String, String)]) -> Result<(), AgentError> {
    let shim_dir = guest_contracts::guest_binary::TOOL_EXEC_SHIM_DIR;
    let shim_path = Path::new(shim_dir);
    let Some((_, existing)) = values.iter_mut().find(|(key, _)| key == "PATH") else {
        return Err(AgentError::Execution(
            "Antigravity child environment is missing PATH".into(),
        ));
    };
    if existing.is_empty() {
        *existing = shim_dir.to_string();
    } else {
        let remaining: Vec<&str> = existing
            .split(':')
            .filter(|entry| Path::new(entry) != shim_path)
            .collect();
        *existing = if remaining.is_empty() {
            shim_dir.to_string()
        } else {
            format!("{shim_dir}:{}", remaining.join(":"))
        };
    }
    Ok(())
}

// agy returns sessions across directories and does not promise newest first.
async fn latest_session(
    client: &mut AntigravityAcpClient,
) -> Result<Option<String>, AntigravityAcpError> {
    let mut params = json!({"cwd": paths::CANONICAL_WORKING_DIR});
    let mut latest = None;
    loop {
        let page = client.request_value("session/list", params.clone()).await?;
        let sessions = page
            .get("sessions")
            .and_then(|v| v.as_array())
            .ok_or_else(|| AntigravityAcpError::Protocol("session/list omitted sessions".into()))?;
        for session in sessions {
            if session.get("cwd").and_then(|v| v.as_str()) != Some(paths::CANONICAL_WORKING_DIR) {
                continue;
            }
            let Some(updated) = session
                .get("updatedAt")
                .and_then(|v| v.as_str())
                .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
            else {
                continue;
            };
            if latest.as_ref().is_none_or(|(at, _)| updated > *at) {
                latest = Some((updated, session_id_from_response(session, None)?));
            }
        }
        let Some(cursor) = page
            .get("nextCursor")
            .and_then(|v| v.as_str())
            .filter(|s| !s.is_empty())
        else {
            break;
        };
        if params.get("cursor").and_then(|v| v.as_str()) == Some(cursor) {
            return Err(AntigravityAcpError::Protocol(
                "session/list repeated cursor".into(),
            ));
        }
        params = json!({"cwd": paths::CANONICAL_WORKING_DIR, "cursor": cursor});
    }
    Ok(latest.map(|(_, id)| id))
}

async fn start_or_resume_session(
    client: &mut AntigravityAcpClient,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<(String, bool), AntigravityAcpError> {
    let latest = if runtime.continue_session {
        latest_session(client).await?
    } else {
        None
    };
    let resume_session_id = latest
        .as_deref()
        .unwrap_or(runtime.resume_session_id.as_ref());
    if resume_session_id.is_empty() {
        return new_session(client, runtime).await.map(|id| (id, false));
    }
    // agy can restart an old executor with its previous Run's append. Attach it
    // before closing it; closing an unattached ID leaves that executor running.
    match resume_session(client, resume_session_id, "").await {
        Ok(_) => {
            client.close_session(resume_session_id).await?;
            resume_session(client, resume_session_id, &runtime.append_system_prompt)
                .await
                .map(|id| (id, true))
        }
        Err(AntigravityAcpError::Rpc { error, .. })
            if runtime.continue_session && is_missing_or_unreadable_session_error(&error) =>
        {
            new_session(client, runtime).await.map(|id| (id, false))
        }
        Err(error) => Err(error),
    }
}

async fn new_session(
    client: &mut AntigravityAcpClient,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<String, AntigravityAcpError> {
    // agy persists an append supplied at creation. Resume the new ID to apply
    // the Run's prompt in memory before the first turn.
    let response = client
        .request_value("session/new", session_params().into())
        .await?;
    let id = session_id_from_response(&response, None)?;
    let mut append = runtime.append_system_prompt.clone();
    if runtime.continue_session {
        if !append.is_empty() {
            append.to_mut().push_str("\n\n");
        }
        append.to_mut().push_str(NATIVE_CONTEXT_RECOVERY_PROMPT);
    }
    if append.is_empty() {
        return Ok(id);
    }
    resume_session(client, &id, &append).await
}

async fn resume_session(
    client: &mut AntigravityAcpClient,
    session_id: &str,
    append_system_prompt: &str,
) -> Result<String, AntigravityAcpError> {
    let mut params = session_params();
    params.insert("sessionId".into(), json!(session_id));
    if !append_system_prompt.is_empty() {
        params.insert(
            "_meta".into(),
            json!({ "antigravity": { "systemPrompt": { "append": append_system_prompt } } }),
        );
    }
    let response = client
        .request_value("session/resume", params.into())
        .await?;
    session_id_from_response(&response, Some(session_id))
}

fn session_params() -> Map<String, Value> {
    Map::from_iter([
        ("cwd".into(), json!(paths::CANONICAL_WORKING_DIR)),
        ("mcpServers".into(), json!([])),
    ])
}

pub(super) fn session_id_from_response(
    response: &Value,
    resumed_session_id: Option<&str>,
) -> Result<String, AntigravityAcpError> {
    let raw_id = match response.get("sessionId") {
        Some(value) => value.as_str(),
        None => resumed_session_id,
    }
    .filter(|id| uuid::Uuid::try_parse(id).is_ok())
    .ok_or_else(|| AntigravityAcpError::Protocol("Invalid Antigravity session ID".into()))?;
    if let Some(expected) = resumed_session_id
        && raw_id != expected
    {
        return Err(AntigravityAcpError::Protocol(
            "Antigravity session/resume returned a different session ID".into(),
        ));
    }
    Ok(raw_id.to_owned())
}

fn is_missing_or_unreadable_session_error(error: &JsonRpcError) -> bool {
    (error.code == -32603 && error.message.starts_with("Failed to read session "))
        || (error.code == -32002 && error.message.starts_with("Session not found"))
}

fn prompt_params(session_id: &str, text: &str) -> Value {
    json!({
        "sessionId": session_id,
        "prompt": [{
            "type": "text",
            "text": text,
        }],
    })
}

fn acp_execution_result(
    exit_code: i32,
    cli_observed_exit: Option<CliObservedExitDiagnostic>,
    jsonl_result: Option<JsonlResultSummary>,
    failure_diagnostic: Option<CliFailureDiagnostic>,
) -> CliExecutionResult {
    CliExecutionResult {
        cli_observed_exit,
        jsonl_result,
        ..native_execution_result(exit_code, failure_diagnostic)
    }
}

async fn race_with_heartbeat<T>(
    fut: impl Future<Output = Result<T, AntigravityAcpError>>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<Result<T, AntigravityAcpError>, NativeRunError> {
    tokio::select! {
        biased;
        result = fut => Ok(result),
        heartbeat_result = wait_for_native_heartbeat(heartbeat_monitor), if heartbeat_monitor.is_some() => {
            Err(NativeRunError::from_heartbeat(heartbeat_result, ANTIGRAVITY_ACP_LABEL))
        }
    }
}

fn apply_stderr_disk_evidence(
    outcome: &mut NativeRunOutcome,
    projector: &EventProjector<'_>,
    stderr: &[String],
) {
    let NativeRunOutcome::Completed(result) = outcome else {
        return;
    };
    match result.as_mut() {
        Ok(cli)
            if cli.exit_code != 0
                && cli.failure_diagnostic.as_ref().is_some_and(|failure| {
                    failure.source == FailureDetailSource::AntigravityResult
                }) =>
        {
            cli.disk_full_signal = projector.settled_disk_full_signal(stderr);
        }
        Err(NativeRunError::Execution(error)) => {
            error.apply_stderr_disk_evidence(stderr);
        }
        _ => {}
    }
}

fn log_operator_stderr_tail(raw_stderr: &[String]) {
    let lines = sanitize_operator_stderr_lines(raw_stderr);
    if lines.is_empty() {
        return;
    }
    log_warn!(
        LOG_TAG,
        "Captured {} Antigravity ACP stderr line(s)",
        raw_stderr.len()
    );
    for line in lines {
        log_warn!(LOG_TAG, "Antigravity ACP stderr: {line}");
    }
}

/// Redact URLs (including OAuth challenges), escape control characters, and
/// bound line count and byte length for operator logs.
pub(super) fn sanitize_operator_stderr_lines(raw_stderr: &[String]) -> Vec<String> {
    if raw_stderr.is_empty() {
        return Vec::new();
    }
    let total = raw_stderr.len();
    let omitted = total.saturating_sub(MAX_OPERATOR_STDERR_LINES);
    let mut lines =
        Vec::with_capacity(total.min(MAX_OPERATOR_STDERR_LINES) + usize::from(omitted > 0));
    if omitted > 0 {
        lines.push(format!("omitted {omitted} earlier line(s)"));
    }
    for line in raw_stderr.iter().skip(omitted) {
        lines.push(sanitize_operator_stderr_line(line));
    }
    lines
}

fn sanitize_operator_stderr_line(line: &str) -> String {
    let redacted = redact_urls(line);
    let mut sanitized = String::with_capacity(redacted.len().min(MAX_OPERATOR_STDERR_LINE_BYTES));
    let mut truncated = false;
    for ch in redacted.chars() {
        if ch.is_control() {
            let escaped = ch.escape_debug().to_string();
            if sanitized.len() + escaped.len() > MAX_OPERATOR_STDERR_LINE_BYTES {
                truncated = true;
                break;
            }
            sanitized.push_str(&escaped);
        } else {
            if sanitized.len() + ch.len_utf8() > MAX_OPERATOR_STDERR_LINE_BYTES {
                truncated = true;
                break;
            }
            sanitized.push(ch);
        }
    }
    if truncated {
        sanitized.push_str("...[truncated]");
    }
    sanitized
}

fn redact_urls(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut output = String::with_capacity(input.len());
    let mut cursor = 0;
    while let Some(rest) = input.get(cursor..)
        && let Some(rel_sep) = rest.find("://")
    {
        let sep = cursor + rel_sep;
        let mut scheme_start = sep;
        while scheme_start > cursor
            && bytes
                .get(scheme_start - 1)
                .is_some_and(|byte| is_uri_scheme_tail_byte(*byte))
        {
            scheme_start -= 1;
        }
        while scheme_start < sep
            && bytes
                .get(scheme_start)
                .is_some_and(|byte| !byte.is_ascii_alphabetic())
        {
            scheme_start += 1;
        }
        let valid_scheme = scheme_start < sep;
        let url_body_start = sep + 3;
        let mut url_end = url_body_start;
        while bytes
            .get(url_end)
            .is_some_and(|byte| !is_url_terminator(*byte))
        {
            url_end += 1;
        }
        let url_end = trim_unbalanced_url_closers(bytes, url_body_start, url_end);
        if valid_scheme && url_end > url_body_start {
            if let Some(prefix) = input.get(cursor..scheme_start) {
                output.push_str(prefix);
            }
            output.push_str(REDACTED_URL);
            cursor = url_end;
        } else {
            if let Some(prefix) = input.get(cursor..url_body_start) {
                output.push_str(prefix);
            }
            cursor = url_body_start;
        }
    }
    if let Some(tail) = input.get(cursor..) {
        output.push_str(tail);
    }
    output
}

fn is_uri_scheme_tail_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'+' | b'-' | b'.')
}

fn is_url_terminator(byte: u8) -> bool {
    byte.is_ascii_whitespace()
        || byte.is_ascii_control()
        || matches!(byte, b'"' | b'\'' | b'`' | b'<' | b'>')
}

fn trim_unbalanced_url_closers(bytes: &[u8], body_start: usize, mut url_end: usize) -> usize {
    while url_end > body_start {
        let Some(&last) = bytes.get(url_end - 1) else {
            break;
        };
        let opener = match last {
            b')' => b'(',
            b']' => b'[',
            b'}' => b'{',
            _ => break,
        };
        let Some(slice) = bytes.get(body_start..url_end) else {
            break;
        };
        let opens = slice.iter().filter(|&&b| b == opener).count();
        let closes = slice.iter().filter(|&&b| b == last).count();
        if closes > opens {
            url_end -= 1;
        } else {
            break;
        }
    }
    url_end
}
