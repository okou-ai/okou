//! Grok queues concurrent ACP prompts. Each prompt owns its own reply.

use std::collections::HashMap;
use std::path::Path;
use std::time::Duration;

use api_contracts::generated::constants::runners::NATIVE_CONTEXT_RECOVERY_PROMPT;
use guest_contracts::diagnostics::FailureReason;
use guest_contracts::session_source::is_canonical_session_uuid;
use guest_telemetry::log_warn;
use serde_json::{Value, json};

use super::events::{Messages, failure, rpc_failure};
use super::skills::SkillCommands;
use crate::active_input::{ActiveInputFrame, ActiveInputWriter};
use crate::cli::acp::{
    self, AcpClient, AcpConfig, AcpError, AcpIncoming, EventSink, prompt_params,
};
use crate::cli::heartbeat_monitor::wait_for_native_heartbeat;
use crate::cli::native_execution::{
    NativeRunError, NativeRunOutput, native_execution_result, run_with_execution_deadline,
};
use crate::cli::passive_voice::PassiveVoice;
use crate::cli::{
    CliExecutionControls, CliExecutionResult, CliFailureDiagnostic, CliRuntimeConfig,
    HeartbeatMonitor, LOG_TAG, child_env, cli_exit_summary_from_status,
    session_output::SessionOutputSender, user_env_value,
};
use crate::error::AgentError;
use crate::paths::CANONICAL_WORKING_DIR;
use crate::workload_containment::WorkloadContainment;

const NO_ALLOWED_MODELS: &str = "None of your models are allowed by allowed_models. \
    Broaden it or remove it from your config, then restart.";

fn launch(
    runtime: &CliRuntimeConfig<'_>,
    model: &str,
    containment: Option<&WorkloadContainment>,
) -> Result<(AcpConfig, SkillCommands), AgentError> {
    let home = user_env_value(runtime.user_env, "GROK_HOME");
    if home.is_empty() || model.trim().is_empty() {
        return Err(AgentError::Execution(
            "Missing managed Grok login or model".into(),
        ));
    }
    super::write_tool_policy(runtime, Path::new(home), containment.is_some())?;
    let skills = SkillCommands::prepare(Path::new(runtime.home_dir.as_ref()), Path::new(home))?;
    let binary = "/usr/local/bin/grok";
    #[cfg(feature = "test-support")]
    let binary = runtime.test_acp_cli_path.unwrap_or(binary);

    let mut args = vec![
        "agent".into(),
        "--no-leader".into(),
        "--always-approve".into(),
        format!("--model={model}"),
    ];
    if let Some(effort) = runtime.reasoning_effort {
        args.push(format!("--reasoning-effort={effort}"));
    }
    args.push("stdio".into());
    let mut values = child_env::values_for_runtime(runtime);
    values.push(("GROK_MEMORY".into(), "0".into()));
    let config = AcpConfig {
        binary: binary.into(),
        args,
        child_env_values: acp::child_env_values(
            values,
            containment.map(WorkloadContainment::tool_placement_env),
        )?,
        current_dir: CANONICAL_WORKING_DIR.into(),
        workload_containment: containment.cloned(),
    };
    Ok((config, skills))
}

pub(in crate::cli) async fn execute(
    heartbeat: &mut HeartbeatMonitor,
    mut sink: EventSink<'_, '_>,
    output: Option<SessionOutputSender>,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    let model = user_env_value(runtime.user_env, "OKOU_GROK_MODEL");
    let (config, skills) = launch(runtime, model, controls.workload_containment)?;
    let mut rules = super::rules(runtime, &config.current_dir)?;
    #[cfg(target_os = "linux")]
    let previous = super::history::load(runtime).await?;
    #[cfg(not(target_os = "linux"))]
    let previous: Option<()> = None;
    if previous.is_none() {
        if !runtime.resume_session_id.is_empty() {
            return Err(AgentError::Execution(
                "Requested Grok session is unavailable".into(),
            ));
        }
        if runtime.continue_session {
            rules.push_str("\n\n");
            rules.push_str(NATIVE_CONTEXT_RECOVERY_PROMPT);
        }
    }
    let mut session = Session {
        client: AcpClient::spawn(config)?,
        skills,
        passive_voice: runtime.passive_voice,
        messages: Messages::new(model, &runtime.run_id, output),
        #[cfg(target_os = "linux")]
        previous,
        pending: HashMap::new(),
    };
    let mut input = controls.active_input;
    let controller = input.controller();

    let run = async {
        tokio::select! {
            biased;
            stop = wait_for_native_heartbeat(heartbeat) => Err(NativeRunError::from_heartbeat(stop, "grok acp")),
            result = session.run(model, rules, &runtime.prompt, &mut input, &mut sink) => result.map_err(NativeRunError::from),
        }
    };
    let outcome = run_with_execution_deadline(
        run,
        runtime.agent_execution_deadline,
        &controls.user_cancellation,
        &controller,
    )
    .await;
    input.close_terminal();
    for frame in session.pending.values() {
        input.mark_backend_failed(frame);
    }
    let cancelled = outcome.is_timeout_or_cancellation()
        && !session.messages.session.is_empty()
        && matches!(
            tokio::time::timeout(Duration::from_secs(2), session.cancel(&mut sink)).await,
            Ok(Ok(()))
        );
    if let Some(text) = session.messages.flush()
        && let Err(error) = sink.ingest(text).await
    {
        log_warn!(LOG_TAG, "Failed to deliver interrupted Grok text: {error}");
    }
    let shutdown = outcome
        .retire_child(
            &mut session.client,
            cancelled,
            async |client| {
                // A failed turn may still have queued prompts. Never run them
                // while waiting for an otherwise graceful EOF.
                if client.has_pending_requests() {
                    client.terminate().await
                } else {
                    let id = session.messages.session.as_str();
                    client.shutdown((!id.is_empty()).then_some(id)).await
                }
            },
            AcpClient::terminate,
            "Grok shutdown failed after cancellation",
        )
        .await;
    let declarations = outcome
        .finalize_active_input_after_shutdown(&controller, shutdown.is_ok())
        .await;
    let result = outcome.finish(shutdown, declarations, NativeRunOutput::GrokAcp, || {
        sink.ingestor.failure_diagnostic()
    })?;
    #[cfg(target_os = "linux")]
    if result.exit_code == 0 {
        super::history::save(runtime, session.messages.session).await?;
    }
    Ok(result)
}

struct Session<'a> {
    client: AcpClient,
    skills: SkillCommands,
    passive_voice: Option<&'a PassiveVoice>,
    messages: Messages<'a>,
    #[cfg(target_os = "linux")]
    previous: Option<super::history::Previous>,
    pending: HashMap<i64, ActiveInputFrame>,
}

impl Session<'_> {
    async fn start(&mut self, model: &str, rules: String) -> Result<String, AcpError> {
        let init = self.client.initialize().await?;
        if init.get("protocolVersion").and_then(Value::as_u64) != Some(1)
            || init.pointer("/_meta/agentVersion").and_then(Value::as_str)
                != Some(env!("GROK_VERSION"))
        {
            return Err(AcpError::Protocol("Unsupported Grok ACP version".into()));
        }
        if !init
            .get("authMethods")
            .and_then(Value::as_array)
            .is_some_and(|methods| {
                methods
                    .iter()
                    .any(|method| method.get("id").and_then(Value::as_str) == Some("cached_token"))
            })
        {
            return Err(AcpError::Protocol("Grok has no cached login".into()));
        }
        self.client
            .request_value(
                "authenticate",
                json!({
                    "methodId":"cached_token", "_meta":{"headless":true}
                }),
            )
            .await?;
        let session = self
            .client
            .request_value("session/new", new_session_params(rules, self.passive_voice))
            .await?;
        check_model(&session, model)?;
        let id = session
            .get("sessionId")
            .and_then(Value::as_str)
            .filter(|id| is_canonical_session_uuid(id))
            .map(str::to_owned)
            .ok_or_else(|| AcpError::Protocol("Invalid Grok session ID".into()))?;
        #[cfg(target_os = "linux")]
        if let Some(previous) = self.previous.take() {
            // session/resume ignores _meta.rules. Use the current, prompt-free
            // native context and summary, never the previous Run's prefix.
            self.client.close_session(&id).await?;
            let selected = previous.stage(&id).await?;
            let resumed = self
                .client
                .request_value(
                    "session/resume",
                    json!({
                        "sessionId": selected, "cwd": CANONICAL_WORKING_DIR, "mcpServers": []
                    }),
                )
                .await?;
            check_model(&resumed, model)?;
            if resumed.pointer("/_meta/sessionId").and_then(Value::as_str) != Some(&selected) {
                return Err(AcpError::Protocol(
                    "Grok resumed a different session".into(),
                ));
            }
            // Setup updates describe old messages, never new output.
            while self.client.pop_notification().is_some() {}
            return Ok(selected);
        }
        Ok(id)
    }

    async fn run(
        &mut self,
        model: &str,
        rules: String,
        prompt: &str,
        input: &mut ActiveInputWriter,
        sink: &mut EventSink<'_, '_>,
    ) -> Result<CliExecutionResult, AgentError> {
        let outcome = self.turns(model, rules, prompt, input, sink).await;
        let mut observed = None;
        let diagnostic = match outcome {
            Ok(failure) => failure,
            Err(TurnError::Guest(error)) => return Err(error),
            Err(TurnError::Acp(AcpError::Rpc { error, .. })) => Some(rpc_failure(&error)),
            Err(TurnError::Acp(AcpError::ChildExited { status, .. })) => {
                observed = cli_exit_summary_from_status(&status).1;
                // Nonfatal config reload logs can quote the same error inline.
                if self.messages.session.is_empty()
                    && status.code().is_some_and(|code| code != 0)
                    && self
                        .client
                        .drain_stderr_tail()
                        .await
                        .iter()
                        .any(|line| line.trim() == NO_ALLOWED_MODELS)
                {
                    Some(failure(
                        "The selected Grok model is unavailable",
                        Some(FailureReason::UnsupportedModel),
                    ))
                } else {
                    Some(failure("Grok exited without a terminal result", None))
                }
            }
            Err(TurnError::Acp(error)) => return Err(error.into()),
        };
        input.close_terminal();
        let mut events: Vec<_> = self.messages.flush().into_iter().collect();
        events.push(self.messages.result(diagnostic.as_ref()));
        let summary = sink.emit_terminal_events(events).await?;
        Ok(CliExecutionResult {
            cli_observed_exit: observed,
            jsonl_result: summary,
            ..native_execution_result(i32::from(diagnostic.is_some()), diagnostic)
        })
    }

    async fn send_prompt(&mut self, text: &str) -> Result<i64, AcpError> {
        let prompt = self.skills.resolve(text);
        self.client
            .send_request(
                "session/prompt",
                prompt_params(&self.messages.session, &prompt),
            )
            .await
    }

    async fn turns(
        &mut self,
        model: &str,
        rules: String,
        prompt: &str,
        input: &mut ActiveInputWriter,
        sink: &mut EventSink<'_, '_>,
    ) -> Result<Option<CliFailureDiagnostic>, TurnError> {
        let id = self.start(model, rules).await?;
        sink.ingest(self.messages.start(id)).await?;
        self.send_prompt(prompt).await?;
        let mut accepting = true;
        loop {
            let frame = if !self.client.has_pending_requests() {
                // Check the queue and close admission under the controller's
                // lock so a follow-up cannot race the final reply.
                if input.controller().close_for_result_if_idle() {
                    return Ok(None);
                }
                let Some(frame) = input.try_next_frame() else {
                    return Ok(None);
                };
                frame
            } else {
                tokio::select! {
                    frame = input.next_frame(), if accepting => match frame {
                        Some(frame) => frame,
                        None => { accepting = false; continue; }
                    },
                    incoming = self.client.next_incoming("Grok prompt") => {
                        match incoming? {
                            AcpIncoming::Notification(notification) => {
                                sink.ingest_all(self.messages.project(notification)?).await?;
                            }
                            AcpIncoming::Response {id, method, outcome} => {
                                let result = outcome.map_err(|error| AcpError::Rpc { method, error:Box::new(error) })?;
                                if let Some(error) = prompt_failure(&result, model) {
                                    return Ok(Some(error));
                                }
                                if let Some(frame) = self.pending.remove(&id) {
                                    input.mark_backend_accepted_without_replay(&frame)?;
                                }
                                if let Some(text) = self.messages.flush() {
                                    sink.ingest(text).await?;
                                }
                            }
                        }
                        continue;
                    }
                }
            };
            input.mark_writing(&frame.uuid);
            let id = match self.send_prompt(&frame.text).await {
                Ok(id) => id,
                Err(error) => {
                    input.mark_backend_failed(&frame);
                    return Err(error.into());
                }
            };
            input.mark_written_pending_confirmation(&frame.uuid);
            self.pending.insert(id, frame);
            tokio::task::yield_now().await;
        }
    }

    async fn cancel(&mut self, sink: &mut EventSink<'_, '_>) -> Result<(), TurnError> {
        self.client
            .notify("session/cancel", json!({"sessionId":self.messages.session}))
            .await?;
        while self.client.has_pending_requests() {
            match self.client.next_incoming("Grok cancellation").await? {
                AcpIncoming::Notification(notification) => {
                    sink.ingest_all(self.messages.project(notification)?)
                        .await?;
                }
                AcpIncoming::Response { .. } => break,
            }
        }
        Ok(())
    }
}

enum TurnError {
    Acp(AcpError),
    Guest(AgentError),
}

impl From<AcpError> for TurnError {
    fn from(error: AcpError) -> Self {
        Self::Acp(error)
    }
}

impl From<AgentError> for TurnError {
    fn from(error: AgentError) -> Self {
        Self::Guest(error)
    }
}

fn check_model(session: &Value, model: &str) -> Result<(), AcpError> {
    if session
        .pointer("/models/currentModelId")
        .and_then(Value::as_str)
        != Some(model)
    {
        return Err(AcpError::Protocol(
            "Grok did not select the requested model".into(),
        ));
    }
    Ok(())
}

fn new_session_params(mut rules: String, voice: Option<&PassiveVoice>) -> Value {
    // Grok discards context from UserPromptSubmit. Sample once just
    // before session/new, leaving late hints for PostToolUse.
    if let Some(hint) = voice.and_then(PassiveVoice::take) {
        rules.push_str("\n\n");
        rules.push_str(&hint);
    }
    json!({"cwd": CANONICAL_WORKING_DIR, "mcpServers": [], "_meta": {"rules": rules}})
}

fn prompt_failure(result: &Value, model: &str) -> Option<CliFailureDiagnostic> {
    if result
        .pointer("/_meta/modelId")
        .and_then(Value::as_str)
        .is_some_and(|id| id != model)
    {
        return Some(failure(
            "Grok changed models during the Run",
            Some(FailureReason::UnsupportedModel),
        ));
    }
    match result.get("stopReason").and_then(Value::as_str) {
        Some("end_turn") => None,
        Some("cancelled")
            if result
                .pointer("/_meta/cancellationCategory")
                .and_then(Value::as_str)
                == Some("PermissionRejected") =>
        {
            Some(failure("Grok tool permission was rejected", None))
        }
        Some("cancelled") => Some(failure("Grok cancelled the turn", None)),
        Some("max_tokens") => Some(failure(
            "Grok reached the output limit",
            Some(FailureReason::OutputTokenLimit),
        )),
        Some("refusal") => Some(failure(
            "Grok refused the request",
            Some(FailureReason::SafetyPolicyRefusal),
        )),
        _ => Some(failure("Grok stopped without completing the turn", None)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn ready_hint_is_delivered_once_as_context_before_the_first_prompt() {
        let mut voice = PassiveVoice::start([async { Some("Use GitHub.".into()) }]).unwrap();
        voice.finish_lookup().await;
        let params = new_session_params("Run rules".into(), Some(&voice));
        assert_eq!(params["_meta"]["rules"], "Run rules\n\nUse GitHub.");
        assert_eq!(voice.take(), None);
    }
}
