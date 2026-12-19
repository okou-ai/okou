//! Codex app-server execution backend.

mod live_progress;

use std::collections::HashMap;
use std::future::Future;
use std::path::PathBuf;
use std::time::Duration;

use api_contracts::generated::constants::runners::NATIVE_CONTEXT_RECOVERY_PROMPT;
use serde_json::{Map, Value, json};

use crate::env::Framework;
use crate::error::AgentError;
use crate::http::HttpClient;
use crate::paths;

use super::codex_app_server::{
    CodexAppServerClient, CodexAppServerConfig, CodexAppServerError, ServerNotification,
};
use super::codex_app_server_events::{
    CodexAgentMessageDelta, CodexOutputItemKind, CodexOutputItemStart, CodexTurnUsageTracker,
    IGNORED_NOTIFICATION_METHODS, codex_agent_message_delta, codex_output_item_start,
    codex_token_usage_update, notification_thread_id, notification_to_codex_event,
};
use super::event_delivery::{EventDeliveryRuntime, EventDeliverySender};
use super::heartbeat_monitor::wait_for_native_heartbeat;
use super::native_execution::{
    CODEX_APP_SERVER_LABEL, NativeRunError, NativeRunOutput, native_execution_result,
    run_with_execution_deadline,
};
use super::session_output::{self, AssistantTextStream, SessionOutputSender};
use super::{
    CliEventIngestor, CliExecutionControls, CliExecutionResult, CliRuntimeConfig, CliStartupTiming,
    HeartbeatMonitor, LOG_TAG, ParsedEventAction, codex_runtime_config, user_env_value,
};
use crate::active_input::{ActiveInputFrame, ActiveInputWriter};
use guest_telemetry::{log_info, log_warn};

const TURN_NOTIFICATION_LABEL: &str = "turn notification";
const TURN_INTERRUPT_GRACE: Duration = Duration::from_secs(5);
const REJECTED_STEER_COMPLETION_GRACE: Duration = Duration::from_secs(5);
const API_TO_CODEX_OUTPUT_ITEM_STARTED: &str = "api_to_codex_output_item_started";
const API_TO_CODEX_AGENT_MESSAGE_ITEM_STARTED: &str = "api_to_codex_agent_message_item_started";
const INVALID_PARAMS_RPC_CODE: i64 = -32602;
const INPUT_TOO_LARGE_ERROR_CODE: &str = "input_too_large";
const MAX_ACTIVE_PREVIEW_STREAMS: usize = 64;

struct NotificationIngestResult {
    emitted_thread_started: bool,
    active_input_ready: bool,
    terminal_exit_code: Option<i32>,
}

#[derive(Default)]
struct PreparedNotificationIngest {
    events: Vec<Value>,
    output_item_start: Option<CodexOutputItemStart>,
    agent_message_delta: Option<CodexAgentMessageDelta>,
    emitted_thread_started: bool,
    active_input_ready: bool,
    terminal_exit_code: Option<i32>,
}

// The native tool tells Codex its images are already visible. Okou Web needs
// artifact links, so remind the model once per turn, including multi-image runs.
const WEB_IMAGE_UPLOAD_REMINDER: &str = "Okou Web delivery reminder: The user cannot see native Codex images, even if the tool reports that they are already displayed. For each generated image you intend to deliver this turn, use its saved path from the tool output with `okou web upload-file -f <savedPath> --json` unless already uploaded. Choose the appropriate returned presentation for your reply: inlineMarkdownLink or previewMarkdownBlock.";

#[derive(Default, PartialEq, Eq)]
enum ImageUploadReminder {
    #[default]
    Off,
    AwaitingImage,
    Pending,
}

impl ImageUploadReminder {
    fn for_turn(runtime: &CliRuntimeConfig<'_>) -> Self {
        if runtime.framework_image_generation_enabled()
            && user_env_value(runtime.user_env, "OKOU_CURRENT_INTEGRATION") == "web"
        {
            Self::AwaitingImage
        } else {
            Self::Off
        }
    }
}

#[derive(Default)]
struct CodexNotificationState {
    image_upload: ImageUploadReminder,
    thread_started_emitted: bool,
    secondary_thread_notification_logged: bool,
    progress: Option<live_progress::LiveProgress>,
    turn_usage: CodexTurnUsageTracker,
    allow_historical_usage: bool,
}

struct ThreadIdentity {
    wire_id: String,
    canonical_id: String,
}

struct ActiveTurnIdentity {
    wire_thread_id: String,
    canonical_thread_id: String,
    turn_id: String,
}

struct CodexMessagePreview {
    output: Option<SessionOutputSender>,
    streams: HashMap<(String, String), AssistantTextStream>,
}

impl CodexMessagePreview {
    fn new(output: Option<SessionOutputSender>) -> Self {
        Self {
            output,
            streams: HashMap::new(),
        }
    }

    fn reset_item(&mut self, turn_id: &str, item_id: &str) {
        self.streams
            .remove(&(turn_id.to_string(), item_id.to_string()));
    }

    fn push(&mut self, turn_id: &str, item_id: &str, delta: &str) {
        let Some(output) = self.output.as_ref() else {
            return;
        };
        if delta.is_empty() {
            return;
        }
        let key = (turn_id.to_string(), item_id.to_string());
        if !self.streams.contains_key(&key) {
            if self.streams.len() >= MAX_ACTIVE_PREVIEW_STREAMS {
                return;
            }
            self.streams
                .insert(key.clone(), AssistantTextStream::new(output.clone()));
        }
        if let Some(stream) = self.streams.get_mut(&key) {
            stream.push(0, delta);
        }
    }

    fn finish_item(&mut self, turn_id: &str, item_id: &str) -> Option<String> {
        let stream = self
            .streams
            .remove(&(turn_id.to_string(), item_id.to_string()))?;
        Some(format!("{}:0", stream.finish()))
    }
}

struct EventIngestSink<'a, 'startup> {
    ingestor: &'a mut CliEventIngestor<'startup>,
    output_timing: &'a mut CodexOutputTiming,
    message_preview: &'a mut CodexMessagePreview,
    should_send_events: bool,
    event_tx: &'a EventDeliverySender,
}

#[derive(Default)]
struct CodexOutputTiming {
    output_item_started: bool,
    agent_message_item_started: bool,
}

impl CodexOutputTiming {
    fn record(&mut self, start: &CodexOutputItemStart, ingestor: &CliEventIngestor) {
        if !self.output_item_started {
            self.output_item_started = true;
            ingestor.record_e2e_from_api_start_at(
                API_TO_CODEX_OUTPUT_ITEM_STARTED,
                start.started_at_ms,
            );
        }
        if start.kind == CodexOutputItemKind::AgentMessage && !self.agent_message_item_started {
            self.agent_message_item_started = true;
            ingestor.record_e2e_from_api_start_at(
                API_TO_CODEX_AGENT_MESSAGE_ITEM_STARTED,
                start.started_at_ms,
            );
        }
    }
}

struct CodexTurnScope<'a> {
    thread_id: &'a str,
    turn_id: &'a str,
}

enum CodexRunEvent {
    Notification(ServerNotification),
    ActiveInput(Option<ActiveInputFrame>),
}

enum CodexSteerOutcome {
    Accepted,
    RejectedInactiveTurn(AgentError),
}

async fn interrupt_active_turn(
    client: &mut CodexAppServerClient,
    active_turn: &ActiveTurnIdentity,
    sink: &mut EventIngestSink<'_, '_>,
    active_input: &ActiveInputWriter,
    notification_state: &mut CodexNotificationState,
) -> Result<(), AgentError> {
    match client
        .request_value(
            "turn/interrupt",
            json!({
                "threadId": active_turn.wire_thread_id,
                "turnId": active_turn.turn_id,
            }),
        )
        .await
    {
        Ok(_) | Err(CodexAppServerError::Rpc { .. }) => {}
        Err(error) => return Err(app_server_error(error)),
    }

    let notification_scope = CodexTurnScope {
        thread_id: &active_turn.canonical_thread_id,
        turn_id: &active_turn.turn_id,
    };
    loop {
        let notification = client
            .next_notification(TURN_NOTIFICATION_LABEL)
            .await
            .map_err(app_server_error)?;
        let is_turn_completed = notification.method == "turn/completed";
        let ingest_result = ingest_notification(
            notification,
            sink,
            notification_scope.thread_id,
            notification_scope.turn_id,
            Some(active_input),
            notification_state,
        )
        .await?;
        if is_turn_completed && ingest_result.terminal_exit_code.is_some() {
            return Ok(());
        }
    }
}

pub(super) async fn execute_codex_app_server_for_runtime(
    mut heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    log_info!(LOG_TAG, "Starting codex app-server execution...");

    let should_send_events = http.has_api();
    let event_delivery = EventDeliveryRuntime::start_with_options(
        http.clone(),
        &runtime.run_id,
        super::event_delivery::EventDeliveryOptions {
            debug_run: runtime.debug_run,
            activity_snapshot_path: Some(std::path::PathBuf::from(
                runtime.activity_snapshot_file.as_ref(),
            )),
        },
    )?;

    let session_output = session_output::start(
        http,
        runtime.run_id.as_ref(),
        user_env_value(runtime.user_env, "OKOU_CHAT_THREAD_ID"),
        session_output::FirstSessionOutputTiming {
            api_start_time: runtime.api_start_time.to_string(),
            ..Default::default()
        },
    );

    let run_result = run_codex_app_server(
        &mut heartbeat_monitor,
        should_send_events,
        event_delivery.sender(),
        session_output,
        controls,
        runtime,
    )
    .await;

    event_delivery.finish_execution(run_result).await
}

async fn run_codex_app_server(
    heartbeat_monitor: &mut HeartbeatMonitor,
    should_send_events: bool,
    event_tx: &EventDeliverySender,
    session_output: Option<SessionOutputSender>,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    let CliExecutionControls {
        mut active_input,
        user_cancellation,
        codex_startup,
        pi_startup: _,
        workload_containment,
        session_metadata,
        #[cfg(feature = "test-support")]
        codex_turn_start_gate,
    } = controls;
    let mut ingestor = CliEventIngestor::new_with_session_metadata(
        runtime,
        CliStartupTiming {
            codex: codex_startup,
            ..CliStartupTiming::default()
        },
        session_metadata,
        0,
    );
    let mut output_timing = CodexOutputTiming::default();
    let mut message_preview = CodexMessagePreview::new(session_output);

    // Local submissions may still explicitly request a thread. Reject malformed
    // input before starting a child, independently of API-led continuation.
    let local_thread_id = resume_thread_id_from_runtime(runtime)?;
    let mut notification_state = CodexNotificationState::default();
    let mut active_turn = None;
    let mut inputs = super::codex_voice::CodexInputs::new(runtime, workload_containment);
    let mut client = CodexAppServerClient::spawn(codex_app_server_config(
        runtime,
        workload_containment.cloned(),
    ))
    .map_err(app_server_error)?;
    let active_input_controller = active_input.controller();
    let mut sink = EventIngestSink {
        ingestor: &mut ingestor,
        output_timing: &mut output_timing,
        message_preview: &mut message_preview,
        should_send_events,
        event_tx,
    };

    let run = async {
        let startup = async {
            client.initialize().await?;
            let resume_thread_id = if runtime.continue_session {
                let listed = client
                    .request_value(
                        "thread/list",
                        json!({
                            "cwd": paths::CANONICAL_WORKING_DIR, "sortKey": "updated_at",
                            "sortDirection": "desc", "limit": 1
                        }),
                    )
                    .await?;
                listed
                    .get("data")
                    .and_then(|v| v.as_array())
                    .ok_or_else(|| AgentError::Execution("thread/list omitted data".into()))?
                    .first()
                    .map(|entry| non_empty_string_at(entry, "/id", "thread/list omitted thread id"))
                    .transpose()?
            } else {
                local_thread_id
            };
            let (thread_response, native_resumed) =
                start_or_resume_thread(&mut client, resume_thread_id.as_deref(), runtime).await?;
            let thread_identity = thread_identity_from_response(&thread_response)?;
            validate_resumed_thread_id(
                &thread_identity.canonical_id,
                if native_resumed {
                    resume_thread_id.as_deref()
                } else {
                    None
                },
            )?;
            notification_state.allow_historical_usage = native_resumed;
            while let Some(notification) = client.pop_notification() {
                ingest_notification(
                    notification,
                    &mut sink,
                    &thread_identity.canonical_id,
                    "",
                    None,
                    &mut notification_state,
                )
                .await?;
            }

            if !notification_state.thread_started_emitted {
                ingest_event(
                    synthesize_thread_started_event(&thread_identity.canonical_id),
                    &mut sink,
                )
                .await?;
                notification_state.thread_started_emitted = true;
            }

            let instruction = if runtime.continue_session && !native_resumed {
                Some(NATIVE_CONTEXT_RECOVERY_PROMPT.to_owned())
            } else if native_resumed
                && user_env_value(runtime.user_env, "OKOU_CODEX_IMAGE_MODEL_CHANGED") == "1"
                && let Some(model) = runtime.user_env.get("OKOU_RUN_IMAGE_MODEL")
            {
                Some(format!(
                    "The built-in image model changed to `{model}` for this run. Read `printenv OKOU_RUN_IMAGE_MODEL` for the current selection."
                ))
            } else {
                None
            };
            if let Some(text) = instruction {
                client
                    .request_value(
                        "thread/inject_items",
                        json!({
                            "threadId": thread_identity.wire_id,
                            "items": [{
                                "type": "message",
                                "role": "developer",
                                "content": [{ "type": "input_text", "text": text }],
                            }],
                        }),
                    )
                    .await?;
            }
            Ok(thread_identity)
        };
        let (thread_identity, input) = prepare_initial_turn(
            startup,
            inputs.prepare(&runtime.prompt, runtime.voice),
            heartbeat_monitor,
        )
        .await?;
        let turn_response = app_server_with_heartbeat(
            client.request_value(
                "turn/start",
                turn_start_params(&thread_identity.wire_id, runtime, input),
            ),
            heartbeat_monitor,
        )
        .await?;
        let turn_id = turn_id_from_response(&turn_response)?;
        active_turn = Some(ActiveTurnIdentity {
            wire_thread_id: thread_identity.wire_id.clone(),
            canonical_thread_id: thread_identity.canonical_id.clone(),
            turn_id: turn_id.clone(),
        });
        // The publisher belongs to this turn, including cancellation and early returns.
        notification_state.progress = super::live_context::start(
            runtime,
            workload_containment,
            &[
                "publish-context",
                runtime.codex_home(),
                &thread_identity.canonical_id,
            ],
            std::process::Stdio::piped(),
        )
        .and_then(live_progress::LiveProgress::new);
        notification_state.image_upload = ImageUploadReminder::for_turn(runtime);
        let mut active_input_open = true;
        let mut turn_started_observed = false;

        #[cfg(feature = "test-support")]
        if let Some(gate) = codex_turn_start_gate {
            let terminal_buffered = client.buffered_notifications().any(|notification| {
                notification_to_codex_event(notification).is_ok_and(|event| {
                    event.is_some_and(|event| {
                        terminal_exit_code(&event, &thread_identity.canonical_id, &turn_id)
                            == Some(0)
                    })
                })
            });
            gate.wait(terminal_buffered, heartbeat_monitor).await?;
        }

        let exit_code = loop {
            // Both normal ingestion and the queue drained during a user steer
            // reach this point only while the turn is still active.
            if notification_state.image_upload == ImageUploadReminder::Pending {
                notification_state.image_upload = ImageUploadReminder::Off;
                let input = inputs.prepare(WEB_IMAGE_UPLOAD_REMINDER, None).await;
                steer_internal_input(
                    &mut client,
                    &thread_identity.wire_id,
                    &turn_id,
                    input,
                    heartbeat_monitor,
                )
                .await?;
            }
            let event = next_codex_run_event(
                &mut client,
                &mut active_input,
                active_input_open,
                turn_started_observed,
                heartbeat_monitor,
            )
            .await?;
            match event {
                CodexRunEvent::Notification(notification) => {
                    let notification_scope = CodexTurnScope {
                        thread_id: &thread_identity.canonical_id,
                        turn_id: &turn_id,
                    };
                    let ingest_result = ingest_notification(
                        notification,
                        &mut sink,
                        notification_scope.thread_id,
                        notification_scope.turn_id,
                        Some(&active_input),
                        &mut notification_state,
                    )
                    .await?;
                    turn_started_observed =
                        turn_started_observed || ingest_result.active_input_ready;
                    if let Some(exit_code) = ingest_result.terminal_exit_code {
                        active_input.close_terminal();
                        break exit_code;
                    }
                }
                CodexRunEvent::ActiveInput(Some(frame)) if frame.is_ephemeral() => {
                    let input = inputs.prepare(&frame.text, None).await;
                    steer_internal_input(
                        &mut client,
                        &thread_identity.wire_id,
                        &turn_id,
                        input,
                        heartbeat_monitor,
                    )
                    .await?;
                }
                CodexRunEvent::ActiveInput(Some(frame)) => {
                    let steer_scope = CodexTurnScope {
                        thread_id: &thread_identity.wire_id,
                        turn_id: &turn_id,
                    };
                    let steer_outcome = steer_active_input(
                        &mut client,
                        &active_input,
                        prepare_input(
                            inputs.prepare(&frame.text, frame.voice.as_ref()),
                            heartbeat_monitor,
                        )
                        .await?,
                        frame,
                        &steer_scope,
                        heartbeat_monitor,
                    )
                    .await?;
                    let notification_scope = CodexTurnScope {
                        thread_id: &thread_identity.canonical_id,
                        turn_id: &turn_id,
                    };
                    if let CodexSteerOutcome::RejectedInactiveTurn(error) = steer_outcome {
                        // Non-submission does not prove that the turn succeeded.
                        // Keep the captured turn's real terminal result, with no
                        // retry or declaration for the rejected/queued inputs.
                        break tokio::time::timeout(
                            REJECTED_STEER_COMPLETION_GRACE,
                            wait_for_rejected_steer_completion(
                                &mut client,
                                &mut sink,
                                &notification_scope,
                                &mut notification_state,
                                heartbeat_monitor,
                            ),
                        )
                        .await
                        .map_err(|_| error)??;
                    }
                    if let Some(exit_code) = drain_queued_notifications(
                        &mut client,
                        &mut sink,
                        &active_input,
                        &notification_scope,
                        &mut notification_state,
                    )
                    .await?
                    {
                        active_input.close_terminal();
                        break exit_code;
                    }
                }
                CodexRunEvent::ActiveInput(None) => {
                    active_input_open = false;
                }
            }
        };

        Ok::<CliExecutionResult, NativeRunError>(native_execution_result(
            exit_code,
            sink.ingestor.failure_diagnostic(),
        ))
    };
    let run_outcome = run_with_execution_deadline(
        run,
        runtime.agent_execution_deadline,
        &user_cancellation,
        &active_input_controller,
    )
    .await;
    active_input.close_terminal();

    let interrupted_terminal = if run_outcome.is_timeout_or_cancellation()
        && let Some(active_turn) = active_turn.as_ref()
    {
        match tokio::time::timeout(
            TURN_INTERRUPT_GRACE,
            interrupt_active_turn(
                &mut client,
                active_turn,
                &mut sink,
                &active_input,
                &mut notification_state,
            ),
        )
        .await
        {
            Ok(Ok(())) => true,
            Ok(Err(error)) => {
                log_warn!(
                    LOG_TAG,
                    "Codex active turn interruption failed; terminating app-server: {error}"
                );
                false
            }
            Err(_) => {
                log_warn!(
                    LOG_TAG,
                    "Codex active turn interruption timed out; terminating app-server"
                );
                false
            }
        }
    } else {
        false
    };

    let shutdown_result = run_outcome
        .retire_child(
            &mut client,
            interrupted_terminal,
            CodexAppServerClient::shutdown,
            CodexAppServerClient::terminate,
            "Codex app-server shutdown failed after turn interruption; terminating",
        )
        .await;
    let active_input_result = run_outcome
        .finalize_active_input_after_shutdown(&active_input_controller, shutdown_result.is_ok())
        .await;
    let stderr = client.stderr_tail().to_vec();

    run_outcome.finish(
        shutdown_result,
        active_input_result,
        NativeRunOutput::CodexAppServer { stderr },
        || ingestor.failure_diagnostic(),
    )
}

fn codex_app_server_config(
    runtime: &CliRuntimeConfig<'_>,
    workload_containment: Option<crate::workload_containment::WorkloadContainment>,
) -> CodexAppServerConfig {
    let binary = if runtime.use_mock_codex {
        log_info!(LOG_TAG, "Using mock-codex app-server for testing");
        PathBuf::from(runtime.mock_codex_path.as_ref())
    } else {
        PathBuf::from("codex")
    };
    let codex_home = PathBuf::from(runtime.codex_home());
    let child_user_env = runtime.child_user_env();
    let config_overrides = runtime.codex_startup_config_overrides();
    let mut config = CodexAppServerConfig::new(binary, codex_home)
        .with_child_env(
            runtime.home_dir.as_ref(),
            child_user_env.as_ref(),
            runtime.api_url.as_ref(),
        )
        .with_config_overrides(config_overrides)
        .with_current_dir(paths::CANONICAL_WORKING_DIR)
        .with_workload_containment(workload_containment)
        .with_opt_out_notification_methods(IGNORED_NOTIFICATION_METHODS.iter().copied());
    if runtime.use_mock_codex {
        let scenario = child_user_env
            .get("MOCK_CODEX_APP_SERVER_SCENARIO")
            .cloned()
            .or_else(|| std::env::var("MOCK_CODEX_APP_SERVER_SCENARIO").ok())
            .unwrap_or_else(|| "runtime-turn-complete".to_string());
        config = config.with_env("MOCK_CODEX_APP_SERVER_SCENARIO", scenario);
    }
    if runtime.codex_oauth_mode {
        config = config.with_env(
            "CODEX_REFRESH_TOKEN_URL_OVERRIDE",
            crate::codex_auth::REFRESH_TOKEN_NOOP_URL,
        );
    }
    config
}

async fn start_or_resume_thread(
    client: &mut CodexAppServerClient,
    resume_thread_id: Option<&str>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<(Value, bool), CodexAppServerError> {
    match resume_thread_id {
        Some(resume_thread_id) => {
            let mut params = thread_param_fields(runtime);
            params.insert(
                "threadId".to_string(),
                Value::String(resume_thread_id.to_string()),
            );
            params.insert("excludeTurns".to_string(), Value::Bool(true));
            let resumed = client
                .request_value("thread/resume", Value::Object(params))
                .await;
            match resumed {
                Ok(thread) => Ok((thread, true)),
                Err(CodexAppServerError::Rpc { method, error, .. })
                    if runtime.continue_session
                        && method == "thread/resume"
                        && error.code == -32602
                        && (error.message.starts_with("no rollout found for thread id")
                            || error.message.starts_with("thread not found")) =>
                {
                    client
                        .request_value("thread/start", thread_params(runtime))
                        .await
                        .map(|thread| (thread, false))
                }
                Err(error) => Err(error),
            }
        }
        None => client
            .request_value("thread/start", thread_params(runtime))
            .await
            .map(|thread| (thread, false)),
    }
}

fn thread_params(runtime: &CliRuntimeConfig<'_>) -> Value {
    Value::Object(thread_param_fields(runtime))
}

fn execution_param_fields(runtime: &CliRuntimeConfig<'_>) -> Map<String, Value> {
    let mut params = Map::new();
    params.insert(
        "cwd".to_string(),
        Value::String(paths::CANONICAL_WORKING_DIR.to_string()),
    );
    params.insert(
        "approvalPolicy".to_string(),
        Value::String("never".to_string()),
    );
    params.insert(
        "approvalsReviewer".to_string(),
        Value::String("user".to_string()),
    );
    if !runtime.openai_model.is_empty() {
        params.insert(
            "model".to_string(),
            Value::String(runtime.openai_model.to_string()),
        );
    }
    params
}

fn thread_param_fields(runtime: &CliRuntimeConfig<'_>) -> Map<String, Value> {
    let mut params = execution_param_fields(runtime);
    params.insert(
        "sandbox".to_string(),
        Value::String("danger-full-access".to_string()),
    );
    params.insert(
        "config".to_string(),
        json!({
            "features.memories": true,
        }),
    );
    if let Some(provider_id) = runtime.codex_model_provider_id() {
        params.insert(
            "modelProvider".to_string(),
            Value::String(provider_id.to_string()),
        );
    }
    if !runtime.append_system_prompt.is_empty() {
        params.insert(
            "developerInstructions".to_string(),
            Value::String(runtime.append_system_prompt.to_string()),
        );
    }
    params
}

fn turn_start_params(thread_id: &str, runtime: &CliRuntimeConfig<'_>, input: Value) -> Value {
    let mut params = execution_param_fields(runtime);
    params.insert("threadId".to_string(), Value::String(thread_id.to_string()));
    params.insert("input".to_string(), input);
    params.insert(
        "sandboxPolicy".to_string(),
        json!({ "type": "dangerFullAccess" }),
    );
    if let Some(effort) = runtime.reasoning_effort.or_else(|| {
        codex_runtime_config::default_reasoning_effort_for_model(runtime.openai_model.as_ref())
    }) {
        params.insert("effort".to_string(), Value::String(effort.to_string()));
    }
    Value::Object(params)
}

async fn next_codex_run_event(
    client: &mut CodexAppServerClient,
    active_input: &mut ActiveInputWriter,
    active_input_open: bool,
    active_input_ready: bool,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<CodexRunEvent, NativeRunError> {
    let active_input_can_be_read = can_read_active_input(active_input_open, active_input_ready);
    // Do not let buffered terminal notifications overtake input the control
    // path already accepted.
    if active_input_can_be_read && let Some(frame) = active_input.try_next_frame() {
        return Ok(CodexRunEvent::ActiveInput(Some(frame)));
    }
    if let Some(notification) = client.pop_notification() {
        return Ok(CodexRunEvent::Notification(notification));
    }

    tokio::select! {
        biased;
        frame = active_input.next_frame(), if active_input_can_be_read => {
            Ok(CodexRunEvent::ActiveInput(frame))
        }
        notification = client.next_notification(TURN_NOTIFICATION_LABEL) => {
            notification
                .map(CodexRunEvent::Notification)
                .map_err(|error| NativeRunError::Execution(app_server_error(error)))
        }
        heartbeat_result = wait_for_native_heartbeat(heartbeat_monitor), if heartbeat_monitor.is_some() => {
            Err(NativeRunError::from_heartbeat(heartbeat_result, CODEX_APP_SERVER_LABEL))
        }
    }
}

fn can_read_active_input(active_input_open: bool, active_input_ready: bool) -> bool {
    active_input_open && active_input_ready
}

// Internal reminders target the current turn without a clientUserMessageId.
async fn steer_internal_input(
    client: &mut CodexAppServerClient,
    thread_id: &str,
    turn_id: &str,
    input: Value,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<(), NativeRunError> {
    let params = turn_steer_params(thread_id, turn_id, None, input);
    app_server_with_heartbeat(
        async {
            match client.request_value("turn/steer", params).await {
                Ok(_) => Ok(()),
                // Completion may already be in flight. Consume it normally.
                Err(error) if is_inactive_turn_steer_rejection(&error) => Ok(()),
                Err(error) => Err(error),
            }
        },
        heartbeat_monitor,
    )
    .await
}

async fn steer_active_input(
    client: &mut CodexAppServerClient,
    active_input: &ActiveInputWriter,
    input: Value,
    frame: ActiveInputFrame,
    target: &CodexTurnScope<'_>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<CodexSteerOutcome, NativeRunError> {
    let thread_id = target.thread_id;
    let turn_id = target.turn_id;
    let params = turn_steer_params(thread_id, turn_id, frame.client_user_message_id(), input);
    log_info!(
        LOG_TAG,
        "Codex active input steer: target_thread_id={thread_id} captured_active_turn_id={turn_id} expected_turn_id={turn_id} input_uuid={} outcome=attempt",
        frame.uuid
    );
    active_input.mark_writing(&frame.uuid);
    let request = async {
        match client.request_value("turn/steer", params).await {
            Ok(_) => Ok(CodexSteerOutcome::Accepted),
            Err(error) if is_inactive_turn_steer_rejection(&error) => Ok(
                CodexSteerOutcome::RejectedInactiveTurn(app_server_error(error)),
            ),
            Err(error) => Err(error),
        }
    };
    let result = app_server_with_heartbeat(request, heartbeat_monitor).await;
    match result {
        Ok(CodexSteerOutcome::Accepted) => {
            active_input.mark_backend_accepted_without_replay(&frame)?;
            log_info!(
                LOG_TAG,
                "Codex active input steer: target_thread_id={thread_id} captured_active_turn_id={turn_id} expected_turn_id={turn_id} input_uuid={} outcome=active_turn_advanced",
                frame.uuid
            );
            Ok(CodexSteerOutcome::Accepted)
        }
        Ok(CodexSteerOutcome::RejectedInactiveTurn(error)) => {
            active_input.mark_backend_failed(&frame);
            active_input.close_terminal();
            log_info!(
                LOG_TAG,
                "Codex active input steer: target_thread_id={thread_id} captured_active_turn_id={turn_id} expected_turn_id={turn_id} input_uuid={} outcome=not_submitted_inactive_turn",
                frame.uuid
            );
            Ok(CodexSteerOutcome::RejectedInactiveTurn(
                AgentError::NativeCliFailure {
                    message: format!(
                        "codex app-server active input steer failed for input {}: {error}",
                        frame.uuid
                    ),
                    disk_probe: crate::error::CliDiskProbe::Never,
                },
            ))
        }
        Err(error) => {
            active_input.mark_backend_failed(&frame);
            active_input.close_terminal();
            log_warn!(
                LOG_TAG,
                "Codex active input steer: target_thread_id={thread_id} captured_active_turn_id={turn_id} expected_turn_id={turn_id} input_uuid={} outcome=failed error={error}",
                frame.uuid
            );
            match error {
                NativeRunError::Execution(error) => {
                    let message = format!(
                        "codex app-server active input steer failed for input {}: {error}",
                        frame.uuid
                    );
                    let error = match error {
                        AgentError::CliProcessExited { status, .. } => {
                            AgentError::CliProcessExited { message, status }
                        }
                        AgentError::NativeCliFailure { disk_probe, .. } => {
                            AgentError::NativeCliFailure {
                                message,
                                disk_probe,
                            }
                        }
                        _ => AgentError::Execution(message),
                    };
                    Err(NativeRunError::Execution(error))
                }
                NativeRunError::Heartbeat(failure) => Err(NativeRunError::Heartbeat(failure)),
            }
        }
    }
}

fn is_inactive_turn_steer_rejection(error: &CodexAppServerError) -> bool {
    matches!(
        error,
        CodexAppServerError::Rpc { method, error, .. }
            if method == "turn/steer"
                && error.code == -32600
                && error.message == "no active turn to steer"
    )
}

async fn wait_for_rejected_steer_completion(
    client: &mut CodexAppServerClient,
    sink: &mut EventIngestSink<'_, '_>,
    scope: &CodexTurnScope<'_>,
    notification_state: &mut CodexNotificationState,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<i32, NativeRunError> {
    loop {
        let notification = app_server_with_heartbeat(
            client.next_notification(TURN_NOTIFICATION_LABEL),
            heartbeat_monitor,
        )
        .await?;
        let result = ingest_notification(
            notification,
            sink,
            scope.thread_id,
            scope.turn_id,
            None,
            notification_state,
        )
        .await?;
        if let Some(exit_code) = result.terminal_exit_code {
            return Ok(exit_code);
        }
    }
}

fn turn_steer_params(
    thread_id: &str,
    turn_id: &str,
    client_user_message_id: Option<&str>,
    input: Value,
) -> Value {
    let mut params = Map::new();
    params.insert("threadId".to_string(), Value::String(thread_id.to_string()));
    params.insert(
        "expectedTurnId".to_string(),
        Value::String(turn_id.to_string()),
    );
    params.insert("input".to_string(), input);
    if let Some(id) = client_user_message_id {
        params.insert(
            "clientUserMessageId".to_string(),
            Value::String(id.to_string()),
        );
    }
    Value::Object(params)
}

// Keep both futures scoped to this run so startup failure, cancellation or
// heartbeat loss drops any in-flight recording downloads before turn/start.
async fn prepare_initial_turn(
    startup: impl Future<Output = Result<ThreadIdentity, AgentError>>,
    input: impl Future<Output = Value>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<(ThreadIdentity, Value), NativeRunError> {
    let ready = async { tokio::try_join!(startup, async { Ok(input.await) }) };
    with_heartbeat(ready, heartbeat_monitor).await
}

async fn prepare_input(
    prepare: impl Future<Output = Value>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<Value, NativeRunError> {
    with_heartbeat(async { Ok(prepare.await) }, heartbeat_monitor).await
}

async fn app_server_with_heartbeat<T>(
    app_server_wait: impl Future<Output = Result<T, CodexAppServerError>>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<T, NativeRunError> {
    with_heartbeat(
        async { app_server_wait.await.map_err(app_server_error) },
        heartbeat_monitor,
    )
    .await
}

async fn with_heartbeat<T>(
    operation: impl Future<Output = Result<T, AgentError>>,
    heartbeat_monitor: &mut HeartbeatMonitor,
) -> Result<T, NativeRunError> {
    // If heartbeat wins, the caller exits the run and shuts the app-server
    // down. We intentionally do not try to reuse a possibly half-read JSON-RPC
    // stream after cancelling the operation.
    tokio::select! {
        biased;
        result = operation => result.map_err(NativeRunError::Execution),
        heartbeat_result = wait_for_native_heartbeat(heartbeat_monitor), if heartbeat_monitor.is_some() => {
            Err(NativeRunError::from_heartbeat(heartbeat_result, CODEX_APP_SERVER_LABEL))
        }
    }
}

async fn drain_queued_notifications(
    client: &mut CodexAppServerClient,
    sink: &mut EventIngestSink<'_, '_>,
    active_input: &ActiveInputWriter,
    scope: &CodexTurnScope<'_>,
    notification_state: &mut CodexNotificationState,
) -> Result<Option<i32>, AgentError> {
    let mut prepared_notifications = Vec::new();
    let mut prepared_thread_started_emitted = notification_state.thread_started_emitted;
    while let Some(notification) = client.pop_notification() {
        let prepared = prepare_notification_ingest(
            notification,
            prepared_thread_started_emitted,
            scope.thread_id,
            scope.turn_id,
            notification_state,
        )?;
        prepared_thread_started_emitted =
            prepared_thread_started_emitted || prepared.emitted_thread_started;
        let is_terminal = prepared.terminal_exit_code.is_some();
        prepared_notifications.push(prepared);
        if is_terminal {
            active_input.close_terminal();
            break;
        }
    }
    for prepared in prepared_notifications {
        let result = prepared.ingest(sink, None, notification_state).await?;
        if let Some(exit_code) = result.terminal_exit_code {
            return Ok(Some(exit_code));
        }
    }
    Ok(None)
}

fn app_server_error(error: CodexAppServerError) -> AgentError {
    if let Some((actual_chars, max_chars)) = codex_input_too_large_counts(&error) {
        return AgentError::CodexInputTooLarge {
            actual_chars,
            max_chars,
        };
    }
    error.into()
}

fn codex_input_too_large_counts(error: &CodexAppServerError) -> Option<(u64, u64)> {
    let CodexAppServerError::Rpc {
        method,
        error: rpc_error,
        ..
    } = error
    else {
        return None;
    };
    if method != "turn/start" || rpc_error.code != INVALID_PARAMS_RPC_CODE {
        return None;
    }
    let data = rpc_error.data.as_ref()?.as_object()?;
    if data.get("input_error_code")?.as_str()? != INPUT_TOO_LARGE_ERROR_CODE {
        return None;
    }
    let actual_chars = data.get("actual_chars")?.as_u64()?;
    let max_chars = data.get("max_chars")?.as_u64()?;
    (max_chars > 0 && actual_chars > max_chars).then_some((actual_chars, max_chars))
}

impl PreparedNotificationIngest {
    async fn ingest(
        self,
        sink: &mut EventIngestSink<'_, '_>,
        terminal_active_input: Option<&ActiveInputWriter>,
        notification_state: &mut CodexNotificationState,
    ) -> Result<NotificationIngestResult, AgentError> {
        record_output_item_start(self.output_item_start.as_ref(), sink);
        if let Some(start) = self.output_item_start.as_ref()
            && start.kind == CodexOutputItemKind::AgentMessage
            && let Some(item_id) = start.item_id.as_deref()
        {
            sink.message_preview.reset_item(&start.turn_id, item_id);
        }
        if let Some(delta) = self.agent_message_delta {
            sink.message_preview
                .push(&delta.turn_id, &delta.item_id, &delta.delta);
        }
        // Close before any ingest await so the control path cannot accept input
        // after this run has already observed a terminal turn event.
        if self.terminal_exit_code.is_some()
            && let Some(active_input) = terminal_active_input
        {
            active_input.close_terminal();
        }
        let result = NotificationIngestResult {
            emitted_thread_started: self.emitted_thread_started,
            active_input_ready: self.active_input_ready,
            terminal_exit_code: self.terminal_exit_code,
        };
        for mut event in self.events {
            if let Some((turn_id, item_id)) = codex_completed_agent_message_key(&event)
                && let Some(run_event_id) = sink.message_preview.finish_item(turn_id, item_id)
                && let Some(fields) = event.as_object_mut()
            {
                fields.insert("runEventId".to_string(), Value::String(run_event_id));
            }
            ingest_event(event, sink).await?;
        }
        notification_state.thread_started_emitted =
            notification_state.thread_started_emitted || result.emitted_thread_started;
        Ok(result)
    }
}

async fn ingest_notification(
    notification: ServerNotification,
    sink: &mut EventIngestSink<'_, '_>,
    expected_thread_id: &str,
    active_turn_id: &str,
    terminal_active_input: Option<&ActiveInputWriter>,
    notification_state: &mut CodexNotificationState,
) -> Result<NotificationIngestResult, AgentError> {
    let prepared = prepare_notification_ingest(
        notification,
        notification_state.thread_started_emitted,
        expected_thread_id,
        active_turn_id,
        notification_state,
    )?;
    prepared
        .ingest(sink, terminal_active_input, notification_state)
        .await
}

fn prepare_notification_ingest(
    notification: ServerNotification,
    thread_started_emitted: bool,
    expected_thread_id: &str,
    active_turn_id: &str,
    notification_state: &mut CodexNotificationState,
) -> Result<PreparedNotificationIngest, AgentError> {
    if let Some(secondary_thread_id) =
        secondary_notification_thread_id(&notification, expected_thread_id)
    {
        if let Some(live) = &mut notification_state.progress {
            live.observe(&notification, &secondary_thread_id, expected_thread_id);
        }
        if !notification_state.secondary_thread_notification_logged {
            log_info!(
                LOG_TAG,
                "Ignoring codex app-server notification for secondary thread: method={} thread_id={secondary_thread_id}",
                notification.method
            );
            notification_state.secondary_thread_notification_logged = true;
        }
        return Ok(PreparedNotificationIngest::default());
    }

    if let Some(update) = codex_token_usage_update(&notification)
        .map_err(|error| AgentError::Execution(error.to_string()))?
    {
        if notification_state.allow_historical_usage
            && (active_turn_id.is_empty() || update.turn_id != active_turn_id)
        {
            validate_scope(
                Some(&update.thread_id),
                None,
                expected_thread_id,
                active_turn_id,
            )?;
            notification_state.turn_usage.observe_replay(update);
        } else {
            validate_scope(
                Some(&update.thread_id),
                Some(&update.turn_id),
                expected_thread_id,
                active_turn_id,
            )?;
            notification_state
                .turn_usage
                .observe_current(update)
                .map_err(|error| AgentError::Execution(error.to_string()))?;
            notification_state.allow_historical_usage = false;
        }
        return Ok(PreparedNotificationIngest::default());
    }

    if notification.method == "item/agentMessage/delta" {
        let agent_message_delta = codex_agent_message_delta(&notification).filter(|delta| {
            !active_turn_id.is_empty()
                && delta.turn_id == active_turn_id
                && thread_id_matches_canonical(&delta.thread_id, expected_thread_id)
        });
        return Ok(PreparedNotificationIngest {
            agent_message_delta,
            ..PreparedNotificationIngest::default()
        });
    }

    let output_item_start = codex_output_item_start(&notification)
        .map_err(|error| AgentError::Execution(error.to_string()))?;
    if let Some(start) = &output_item_start {
        validate_scope(
            Some(&start.thread_id),
            Some(&start.turn_id),
            expected_thread_id,
            active_turn_id,
        )?;
    }
    let Some(mut event) = notification_to_codex_event(&notification)
        .map_err(|error| AgentError::Execution(error.to_string()))?
    else {
        return Ok(PreparedNotificationIngest {
            output_item_start,
            ..PreparedNotificationIngest::default()
        });
    };
    validate_event_scope(&event, expected_thread_id, active_turn_id)?;
    if notification_state.image_upload == ImageUploadReminder::AwaitingImage
        && event.get("type").and_then(Value::as_str) == Some("item.completed")
        && let Some(item) = event.get("item")
        && item.get("type").and_then(Value::as_str) == Some("image_generation")
        && item.get("status").and_then(Value::as_str) == Some("completed")
        && item
            .get("saved_path")
            .and_then(Value::as_str)
            .is_some_and(|path| !path.trim().is_empty())
    {
        notification_state.image_upload = ImageUploadReminder::Pending;
    }
    if let Some(live) = &mut notification_state.progress
        && event.pointer("/item/type").and_then(Value::as_str) == Some("sub_agent_activity")
    {
        live.observe(&notification, expected_thread_id, expected_thread_id);
    }
    if !active_turn_id.is_empty() && event_turn_id(&event).is_some() {
        notification_state.allow_historical_usage = false;
    }
    if event.get("type").and_then(Value::as_str) == Some("turn.completed")
        && let Some(usage) = notification_state
            .turn_usage
            .usage()
            .map_err(|error| AgentError::Execution(error.to_string()))?
    {
        let event = event.as_object_mut().ok_or_else(|| {
            AgentError::Execution("normalized codex event is not an object".to_string())
        })?;
        event.insert("usage".to_string(), usage);
    }
    if is_duplicate_thread_started(&event, thread_started_emitted, expected_thread_id) {
        return Ok(PreparedNotificationIngest {
            output_item_start,
            ..PreparedNotificationIngest::default()
        });
    }
    let emitted_thread_started = is_thread_started_event(&event, expected_thread_id);
    let active_input_ready = is_turn_started_event(&event);
    let terminal_exit_code = terminal_exit_code(&event, expected_thread_id, active_turn_id);
    Ok(PreparedNotificationIngest {
        events: vec![event],
        output_item_start,
        agent_message_delta: None,
        emitted_thread_started,
        active_input_ready,
        terminal_exit_code,
    })
}

fn secondary_notification_thread_id(
    notification: &ServerNotification,
    expected_canonical_thread_id: &str,
) -> Option<String> {
    let canonical_thread_id = guest_contracts::codex_thread_id::canonical_codex_thread_id(
        notification_thread_id(notification)?,
    )?;
    (canonical_thread_id != expected_canonical_thread_id).then_some(canonical_thread_id)
}

fn validate_event_scope(
    event: &Value,
    expected_canonical_thread_id: &str,
    active_turn_id: &str,
) -> Result<(), AgentError> {
    validate_scope(
        event_thread_id(event),
        event_turn_id(event),
        expected_canonical_thread_id,
        active_turn_id,
    )
}

fn validate_scope(
    thread_id: Option<&str>,
    turn_id: Option<&str>,
    expected_canonical_thread_id: &str,
    active_turn_id: &str,
) -> Result<(), AgentError> {
    if let Some(thread_id) = thread_id
        && !thread_id_matches_canonical(thread_id, expected_canonical_thread_id)
    {
        return Err(AgentError::Execution(
            "codex app-server reported unexpected thread id in event".to_string(),
        ));
    }
    if let Some(turn_id) = turn_id {
        if active_turn_id.is_empty() {
            return Err(AgentError::Execution(
                "codex app-server reported turn-scoped event before turn/start".to_string(),
            ));
        }
        if turn_id != active_turn_id {
            return Err(AgentError::Execution(
                "codex app-server reported unexpected turn id in event".to_string(),
            ));
        }
    }
    Ok(())
}

fn record_output_item_start(
    start: Option<&CodexOutputItemStart>,
    sink: &mut EventIngestSink<'_, '_>,
) {
    if let Some(start) = start {
        sink.output_timing.record(start, sink.ingestor);
    }
}

fn event_thread_id(event: &Value) -> Option<&str> {
    event.get("thread_id").and_then(Value::as_str)
}

fn event_turn_id(event: &Value) -> Option<&str> {
    event
        .get("turn_id")
        .and_then(Value::as_str)
        .or_else(|| event.pointer("/turn/id").and_then(Value::as_str))
}

async fn ingest_event(event: Value, sink: &mut EventIngestSink<'_, '_>) -> Result<(), AgentError> {
    match sink.ingestor.begin_event(&event, Framework::Codex) {
        ParsedEventAction::Forward => {
            if let Some(text) = codex_agent_message_text(&event) {
                let text = text.to_owned();
                let _ = tokio::task::spawn_blocking(move || {
                    use std::io::Write as _;
                    let mut stdout = std::io::stdout().lock();
                    let _ = writeln!(stdout, "{text}");
                    let _ = stdout.flush();
                })
                .await;
            }
            sink.ingestor
                .enqueue_event(event, sink.should_send_events, sink.event_tx)?;
        }
        ParsedEventAction::Skip => {}
    }
    Ok(())
}

fn codex_completed_agent_message_key(event: &Value) -> Option<(&str, &str)> {
    if event.get("type").and_then(Value::as_str) != Some("item.completed") {
        return None;
    }
    let item = event.get("item")?;
    if item.get("type").and_then(Value::as_str) != Some("agent_message") {
        return None;
    }
    let turn_id = event
        .get("turn_id")
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())?;
    let item_id = item
        .get("id")
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())?;
    Some((turn_id, item_id))
}

fn codex_agent_message_text(event: &Value) -> Option<&str> {
    if event.get("type").and_then(Value::as_str) != Some("item.completed") {
        return None;
    }
    let item = event.get("item")?;
    if item.get("type").and_then(Value::as_str) != Some("agent_message") {
        return None;
    }
    item.get("text").and_then(Value::as_str)
}

fn is_duplicate_thread_started(
    event: &Value,
    thread_started_emitted: bool,
    expected_canonical_thread_id: &str,
) -> bool {
    thread_started_emitted && is_thread_started_event(event, expected_canonical_thread_id)
}

fn is_thread_started_event(event: &Value, expected_canonical_thread_id: &str) -> bool {
    event.get("type").and_then(Value::as_str) == Some("thread.started")
        && event
            .get("thread_id")
            .and_then(Value::as_str)
            .is_some_and(|thread_id| {
                thread_id_matches_canonical(thread_id, expected_canonical_thread_id)
            })
}

fn is_turn_started_event(event: &Value) -> bool {
    event.get("type").and_then(Value::as_str) == Some("turn.started")
}

fn terminal_exit_code(
    event: &Value,
    expected_canonical_thread_id: &str,
    active_turn_id: &str,
) -> Option<i32> {
    match event.get("type").and_then(Value::as_str)? {
        "turn.completed" => {
            if !event
                .get("thread_id")
                .and_then(Value::as_str)
                .is_some_and(|thread_id| {
                    thread_id_matches_canonical(thread_id, expected_canonical_thread_id)
                })
            {
                return None;
            }
            let turn_id = event.pointer("/turn/id").and_then(Value::as_str)?;
            if turn_id != active_turn_id {
                return None;
            }
            match event.pointer("/turn/status").and_then(Value::as_str) {
                Some("completed") => Some(0),
                Some("failed" | "interrupted") => Some(1),
                _ => None,
            }
        }
        "error" => {
            if event
                .get("thread_id")
                .and_then(Value::as_str)
                .is_some_and(|thread_id| {
                    thread_id_matches_canonical(thread_id, expected_canonical_thread_id)
                })
                && event.get("turn_id").and_then(Value::as_str) == Some(active_turn_id)
                && event.get("will_retry").and_then(Value::as_bool) == Some(false)
            {
                Some(1)
            } else {
                None
            }
        }
        _ => None,
    }
}

fn synthesize_thread_started_event(thread_id: &str) -> Value {
    json!({
        "type": "thread.started",
        "thread_id": thread_id,
    })
}

fn thread_identity_from_response(response: &Value) -> Result<ThreadIdentity, AgentError> {
    let wire_id = non_empty_string_at(response, "/thread/id", "thread response missing thread.id")?;
    let canonical_id = canonical_codex_thread_id(
        &wire_id,
        "thread response returned an invalid Codex thread id",
    )?;
    Ok(ThreadIdentity {
        wire_id,
        canonical_id,
    })
}

fn resume_thread_id_from_runtime(
    runtime: &CliRuntimeConfig<'_>,
) -> Result<Option<String>, AgentError> {
    let resume_id = runtime.resume_session_id.as_ref();
    if resume_id.is_empty() {
        return Ok(None);
    }
    canonical_codex_thread_id(
        resume_id,
        "resume session id is not a valid Codex thread id",
    )
    .map(Some)
}

fn validate_resumed_thread_id(
    canonical_thread_id: &str,
    resume_thread_id: Option<&str>,
) -> Result<(), AgentError> {
    if let Some(resume_thread_id) = resume_thread_id
        && canonical_thread_id != resume_thread_id
    {
        return Err(AgentError::Execution(
            "thread/resume returned a different thread id".to_string(),
        ));
    }
    Ok(())
}

fn turn_id_from_response(response: &Value) -> Result<String, AgentError> {
    non_empty_string_at(response, "/turn/id", "turn/start response missing turn.id")
}

fn thread_id_matches_canonical(thread_id: &str, expected_canonical_thread_id: &str) -> bool {
    guest_contracts::codex_thread_id::canonical_codex_thread_id(thread_id).as_deref()
        == Some(expected_canonical_thread_id)
}

fn canonical_codex_thread_id(thread_id: &str, message: &'static str) -> Result<String, AgentError> {
    guest_contracts::codex_thread_id::canonical_codex_thread_id(thread_id)
        .ok_or_else(|| AgentError::Execution(message.to_string()))
}

fn non_empty_string_at(
    value: &Value,
    pointer: &'static str,
    message: &'static str,
) -> Result<String, AgentError> {
    value
        .pointer(pointer)
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())
        .map(ToString::to_string)
        .ok_or_else(|| AgentError::Execution(message.to_string()))
}

#[cfg(test)]
mod tests;
