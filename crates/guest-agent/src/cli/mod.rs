//! Public facade for CLI setup and execution.
//!
//! This module keeps the external `guest_agent::cli` boundary stable while
//! private submodules own focused execution policies:
//!
//! - `codex_app_server_events`: Codex app-server notification compatibility mapping.
//! - `codex_setup`: pre-exec Codex auth/bootstrap.
//! - `command`: Claude Code command construction.
//! - `diagnostics`: bounded stderr tail collection.
//! - `event_delivery`: event sender watermark state.
//! - `provider_event_normalization`: provider semantic arrays before sequencing.
//! - `claude`: Claude Code tool tracking.
//! - `claude_input`: Claude stream-json stdin and replay-aware input delivery.
//! - `claude_live_progress`: Claude Code subagent snapshots for live diagnostics.
//! - `jsonl_result`: shared terminal result parsing for JSONL CLI backends.
//! - `termination`: process-group termination FSM.
//!
//! [`execute_cli_with_controls_for_config_started_at`] enters the shared Claude
//! Code/Pi JSONL subprocess orchestration implemented by the private
//! `execute_cli_inner`, while `codex_app_server_backend` owns the Codex JSON-RPC
//! lifecycle. Each path retains ownership of its process, event delivery,
//! heartbeat races, and child reaping until completion.

pub(crate) mod antigravity;
mod bounded_event_delivery;
mod child_env;
pub(crate) mod child_exit_notifier;
mod claude;
mod claude_input;
mod claude_live_progress;
mod claude_stream_preview;
#[doc(hidden)]
pub mod codex_app_server;
mod codex_app_server_backend;
mod codex_app_server_events;
mod codex_event_delivery;
mod codex_runtime_config;
mod codex_setup;
mod codex_startup;
mod codex_voice;
mod command;
mod debug_events;
mod diagnostics;
mod event_delivery;
#[cfg(test)]
mod event_delivery_budget_tests;
mod exec_boundary;
mod heartbeat_monitor;
mod jsonl_result;
pub(crate) mod line_reader;
mod live_context;
mod message_event_delivery;
mod native_child;
mod native_execution;
mod native_json_rpc;
mod native_stdio;
mod pi_preparation_timing;
mod pi_rpc;
mod pi_startup;
pub(crate) mod process_group;
mod provider_event_normalization;
mod reasoning_effort;
mod record_labels;
mod session_output;
mod startup_timing;
mod termination;
#[cfg(feature = "test-support")]
#[doc(hidden)]
pub mod test_support;

pub use codex_setup::setup_codex_for_config;
pub use codex_startup::CodexStartupTiming;
pub use jsonl_result::{JsonlResultStatus, JsonlResultSummary};
pub use pi_startup::PiStartupTiming;

#[cfg(test)]
use claude_input::claude_initial_prompt_frame;
use claude_input::write_claude_stream_json_to_stdin;

use crate::active_input::{ActiveInputController, ActiveInputWriter, ReplayUserEventAction};
use crate::constants;
use crate::env;
use crate::error::AgentError;
use crate::events;
use crate::failure_patterns;
use crate::heartbeat::HeartbeatFailure;
use crate::http::HttpClient;
use crate::paths;
use crate::session_metadata::{SessionHistoryLaunchSource, SessionMetadataStore};
use crate::timing;
use api_contracts::generated::constants::paid_tools::{
    ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR, ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
};
use api_contracts::generated::types::runners::runs::CodexRuntimeConfig;
use event_delivery::{EventDeliveryReport, EventDeliveryRuntime, EventDeliverySender};
use guest_contracts::diagnostics::{
    CliObservedExitDiagnostic, CliTerminationDiagnostic, EventDeliveryDiagnostic,
    FailureDetailSource, FailureReason, HeartbeatFailureDiagnostic,
};
use guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES;
use guest_telemetry::telemetry::record_sandbox_op;
use guest_telemetry::{log_info, log_warn};
use heartbeat_monitor::wait_for_heartbeat;
use process_group::ChildProcessGroup;
use std::borrow::Cow;
use std::collections::HashMap;
use std::ops::ControlFlow;
use std::path::Path;
use std::pin::Pin;
use std::process::{ExitStatus, Stdio};
use std::time::{Duration, Instant};
use termination::{CliTerminationRuntime, ControlFailure, PostResultCleanupPolicy};
use tokio::sync::oneshot;
use tokio::time::Sleep;
use tokio_util::sync::CancellationToken;
use tokio_util::task::AbortOnDropHandle;

const LOG_TAG: &str = "sandbox:guest-agent";
const OPENAI_BASE_URL_ENV_KEY: &str = "OPENAI_BASE_URL";
const CODEX_SERVICE_TIER_CANONICAL_ENV: &str = "OKOU_CODEX_SERVICE_TIER";
const WEB_SEARCH_TOOL_NAME: &str = "WebSearch";
const MAX_EVENT_SEQUENCE_NUMBER: u32 = i32::MAX as u32;
const CODEX_FIXED_STARTUP_CONFIGS: [&str; 4] = [
    "analytics.enabled=false",
    "features.plugins=false",
    "features.apps=false",
    "features.goals=false",
];
const CODEX_FAST_MODE_STARTUP_CONFIGS: [&str; 2] =
    ["features.fast_mode=true", r#"service_tier="fast""#];
const CODEX_WEB_SEARCH_DISABLED_CONFIG: &str = r#"web_search="disabled""#;

/// Bounded terminal failure detail extracted from a CLI event stream.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CliFailureDiagnostic {
    /// Terminal failure message selected from a CLI event.
    ///
    /// When produced by [`execute_cli_with_active_input_for_config`], this
    /// message has already been line-break escaped and bounded before exposure.
    pub message: String,

    /// High-level source of the event-derived failure detail.
    ///
    /// Values produced by [`execute_cli_with_active_input_for_config`] use
    /// `ClaudeResult` for Claude Code terminal result events, `PiResult` for Pi
    /// terminal result events, and `CodexJsonl` for Codex compatibility JSONL
    /// failure events. The final run diagnostic may select stderr for a generic
    /// event message or use an exit-code fallback when no detail is available.
    pub source: FailureDetailSource,

    /// Optional structured failure reason parsed from supported CLI payloads.
    ///
    /// `None` means no supported structured reason was observed. A reason may
    /// be carried independently from the selected display message, including
    /// when a generic stdout message is replaced by a more specific message or
    /// stderr fallback.
    pub failure_reason: Option<FailureReason>,
    /// Content-free native evidence belonging to the selected Codex error.
    pub codex_failure: Option<guest_contracts::codex_failure::CodexFailureEvidence>,
    /// Content-free evidence belonging to the selected Antigravity failure.
    pub antigravity_failure:
        Option<guest_contracts::antigravity_failure::AntigravityFailureEvidence>,
}

/// Result returned after the configured CLI process exits.
///
/// The guest agent uses this summary to report final run status and to persist
/// the event-drain watermark consumed by host/API clients.
#[derive(Debug)]
pub struct CliExecutionResult {
    /// Terminal outcome code for the configured CLI backend.
    ///
    /// For Claude Code, a failed user command maps a clean process exit to
    /// `1`. Nonzero process exits are preserved, including Unix signals mapped
    /// to `128 + signal`. The raw exit remains in `cli_observed_exit`.
    ///
    /// For Pi RPC execution, this starts with the mapped CLI process exit code.
    /// A terminal JSONL `Error` result overrides it to `1`, even when the child
    /// process exits with `0`; `cli_observed_exit` retains the raw process exit
    /// observation.
    ///
    /// For Codex app-server execution, completed turns map to `0`, while failed
    /// or interrupted turns and terminal non-retry errors map to `1`. These are
    /// protocol-level outcomes, not the child process wait status.
    pub exit_code: i32,

    /// Raw CLI process exit observation before signal exits are flattened, when
    /// available.
    ///
    /// `None` means raw process-exit attribution is unavailable. Codex
    /// app-server execution leaves this unset because its outcome is derived
    /// from terminal protocol events, not the child process wait status.
    pub cli_observed_exit: Option<CliObservedExitDiagnostic>,

    /// Best-effort stderr tail captured from the CLI.
    ///
    /// The guest agent keeps at most the last 200 stderr lines for failure
    /// diagnostics. Stderr lines longer than 16 KiB after CRLF normalization,
    /// or after lossy UTF-8 decoding, are replaced with an omission marker
    /// rather than partially returned. Invalid UTF-8 is decoded lossily into a
    /// valid string when the decoded diagnostic still fits the limit. It may be empty if the
    /// CLI wrote no stderr or stderr draining timed out after process exit, and
    /// it may be incomplete if stderr reading fails.
    pub stderr_lines: Vec<String>,

    /// Highest agent event sequence whose webhook POST succeeded, allowing gaps.
    ///
    /// This is a terminal event-drain watermark, not merely the last event read
    /// from stdout. `None` means no event was acknowledged,
    /// such as no-API mode, no emitted events, or failure before the first event
    /// was successfully posted.
    pub last_event_sequence: Option<u32>,

    /// Bounded event-delivery failure details, when delivery was terminally incomplete.
    pub event_delivery: Option<EventDeliveryDiagnostic>,

    /// Bounded heartbeat failure details, when the control path stopped making progress.
    pub heartbeat: Option<HeartbeatFailureDiagnostic>,

    /// Final JSONL result metadata, when a terminal result event was observed.
    /// Codex uses its own event schema and leaves this unset.
    pub jsonl_result: Option<JsonlResultSummary>,

    /// JSONL result that armed post-result cleanup, when cleanup was armed.
    /// This is intentionally separate from `jsonl_result` because late drained
    /// stdout may contain another result event after cleanup starts.
    pub post_result_cleanup_jsonl_result: Option<JsonlResultSummary>,

    /// Best-effort terminal failure diagnostic parsed from the
    /// framework event stream.
    ///
    /// Frameworks can report terminal failures as structured events rather
    /// than stderr. Keeping the diagnostic here lets the guest-agent surface
    /// the actual failure reason in its final run error.
    pub failure_diagnostic: Option<CliFailureDiagnostic>,

    /// Guest-agent control-path failure or cancellation retained alongside the
    /// execution summary.
    ///
    /// Pi protocol cancellation can populate this even when the child exits
    /// normally after an `abort` request.
    pub control_error: Option<AgentError>,

    /// Initiator and reason for CLI termination requested by the guest agent,
    /// including protocol-level cancellation.
    ///
    /// Presence alone does not establish that the process group was signaled or
    /// that group cleanup completed. [`CliTerminationDiagnostic::signal_sent`]
    /// and its related optional metadata record signal attempts, while
    /// [`Self::cli_observed_exit`] separately records the raw child exit when
    /// available. Missing signal metadata does not prove that no signal was
    /// attempted.
    pub cli_termination: Option<CliTerminationDiagnostic>,

    /// Disk evidence from the selected Pi or Antigravity error, independent of
    /// the public result text (which can be assistant prose or sanitized).
    pub disk_full_signal: bool,
}

/// One-shot outcome reported by the heartbeat loop or task while CLI execution is in progress.
///
/// Heartbeat completion signal observed by CLI execution.
///
/// The top-level guest-agent owns the heartbeat task handle so shutdown can
/// stop it before final telemetry. CLI execution only needs this one-shot
/// status while the CLI process is running.
pub enum HeartbeatStatus {
    /// The heartbeat loop returned an error while CLI execution was running.
    ///
    /// CLI execution treats this as a guest-agent control-path failure and may
    /// terminate the CLI process group so final diagnostics can report the
    /// heartbeat failure.
    Failed(HeartbeatFailure),

    /// The heartbeat task completed successfully, not necessarily the CLI execution.
    ///
    /// If observed before execution completes, the Codex app-server and
    /// Antigravity ACP backends treat this as an execution error and terminate
    /// the child. The shared Claude Code/Pi JSONL path ends its event loop
    /// and settles the actual process exit.
    /// See [`HeartbeatMonitor`] for the required heartbeat lifetime.
    Stopped,

    /// The heartbeat task itself failed, such as a task panic or join error.
    ///
    /// The shared [`execute_cli_with_controls_for_config_started_at`] execution
    /// path surfaces this as a guest-agent execution error and may terminate
    /// the CLI process group if no earlier control-path termination is already
    /// in progress.
    TaskFailed(String),
}

/// Optional heartbeat completion receiver for a CLI execution.
///
/// `Some(receiver)` races CLI execution against heartbeat completion. `None`
/// disables heartbeat monitoring for that run, which is useful for tests and
/// callers that do not own a heartbeat task.
///
/// Keep the monitored heartbeat task alive throughout active CLI execution.
/// Sending [`HeartbeatStatus::Stopped`] is not equivalent to disabling
/// monitoring with `None`; its execution outcome depends on the backend.
pub type HeartbeatMonitor = Option<oneshot::Receiver<HeartbeatStatus>>;

#[derive(Clone, Copy)]
struct AgentExecutionDeadline {
    at: Instant,
    timeout_secs: u64,
}

#[derive(Clone)]
pub(super) struct CliRuntimeConfig<'a> {
    framework: env::Framework,
    run_id: Cow<'a, str>,
    prompt: Cow<'a, str>,
    voice: Option<&'a guest_contracts::env::VoiceInput>,
    resume_session_id: Cow<'a, str>,
    append_system_prompt: Cow<'a, str>,
    native_continuation: Option<&'a guest_contracts::env::NativeContinuation>,
    disallowed_tools: Cow<'a, str>,
    use_mock_claude: bool,
    mock_claude_path: Cow<'a, str>,
    use_mock_codex: bool,
    mock_codex_path: Cow<'a, str>,
    home_dir: Cow<'a, str>,
    claude_config_dir: Cow<'a, str>,
    codex_home_dir: Cow<'a, str>,
    api_url: Cow<'a, str>,
    api_start_time: Cow<'a, str>,
    anthropic_model: Cow<'a, str>,
    openai_model: Cow<'a, str>,
    codex_runtime_config: Option<CodexRuntimeConfig>,
    codex_oauth_mode: bool,
    claude_oauth_mode: bool,
    sandbox_subscription_usage: bool,
    claude_todo_list: bool,
    codex_fast_mode: bool,
    codex_ultrafast_mode: bool,
    reasoning_effort: Option<&'a str>,
    disable_builtin_web_search: bool,
    agent_execution_deadline: Option<AgentExecutionDeadline>,
    stuck_tool_timeout_secs: u64,
    post_result_cleanup_policy: PostResultCleanupPolicy,
    session_id_file: Cow<'a, str>,
    activity_snapshot_file: Cow<'a, str>,
    debug_run: bool,
    session_history_launch_source: SessionHistoryLaunchSource,
    claude_append_system_prompt_file: Cow<'a, str>,
    pi_session_id: Cow<'a, str>,
    pi_launch_config: Cow<'a, str>,
    pi_launch_payload_file: Cow<'a, str>,
    pi_model_config: Cow<'a, str>,
    #[cfg(debug_assertions)]
    test_pi_cli_path: Option<&'a str>,
    #[cfg(feature = "test-support")]
    test_antigravity_cli_path: Option<&'a str>,
    user_env: &'a HashMap<String, String>,
}

impl<'a> CliRuntimeConfig<'a> {
    fn enable_native_recovery(&mut self) {
        if let Some(prompt) = self
            .native_continuation
            .and_then(|native| native.recovery_prompt.as_deref())
        {
            self.append_system_prompt(prompt);
        }
    }

    fn append_system_prompt(&mut self, prompt: &str) {
        self.append_system_prompt = Cow::Owned(if self.append_system_prompt.is_empty() {
            prompt.to_owned()
        } else {
            [self.append_system_prompt.as_ref(), "\n\n", prompt].concat()
        });
    }

    fn from_config(
        config: &'a env::GuestConfig,
        paths: &'a paths::GuestPaths,
        execution_started_at: Instant,
    ) -> Result<Self, AgentError> {
        let codex_runtime_config = if matches!(config.framework, env::Framework::Codex) {
            codex_runtime_config::parse_raw(&config.codex_runtime_config)?
        } else {
            None
        };
        let disable_builtin_web_search =
            user_env_value(&config.user_env, ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR) != "true";
        let disallowed_tools = disallowed_tools_with_builtin_web_search_disabled(
            &config.disallowed_tools,
            disable_builtin_web_search,
        );
        let agent_execution_deadline = config
            .agent_execution_timeout
            .map(|timeout| {
                execution_started_at
                    .checked_add(timeout)
                    .map(|at| AgentExecutionDeadline {
                        at,
                        timeout_secs: timeout.as_secs(),
                    })
                    .ok_or_else(|| {
                        AgentError::Execution(format!(
                            "{} is too large",
                            env::AGENT_EXECUTION_TIMEOUT_DIAGNOSTIC
                        ))
                    })
            })
            .transpose()?;
        Ok(Self {
            framework: config.framework,
            run_id: Cow::Borrowed(&config.run_id),
            prompt: Cow::Borrowed(&config.prompt),
            voice: config.voice.as_ref(),
            resume_session_id: Cow::Borrowed(&config.resume_session_id),
            append_system_prompt: Cow::Borrowed(&config.append_system_prompt),
            native_continuation: config.native_continuation.as_ref(),
            disallowed_tools,
            use_mock_claude: config.use_mock_claude,
            mock_claude_path: Cow::Borrowed(&config.mock_claude_path),
            use_mock_codex: config.use_mock_codex,
            mock_codex_path: Cow::Borrowed(&config.mock_codex_path),
            home_dir: Cow::Borrowed(&config.home_dir),
            claude_config_dir: Cow::Borrowed(&config.claude_config_dir),
            codex_home_dir: Cow::Borrowed(&config.codex_home_dir),
            api_url: Cow::Borrowed(&config.api_url),
            api_start_time: Cow::Borrowed(&config.api_start_time),
            anthropic_model: Cow::Borrowed(user_env_value(&config.user_env, "ANTHROPIC_MODEL")),
            openai_model: Cow::Borrowed(user_env_value(&config.user_env, "OPENAI_MODEL")),
            codex_runtime_config,
            codex_oauth_mode: !user_env_value(&config.user_env, "CHATGPT_ACCOUNT_ID").is_empty(),
            claude_oauth_mode: !user_env_value(&config.user_env, "CLAUDE_CODE_OAUTH_TOKEN")
                .is_empty(),
            sandbox_subscription_usage: config
                .feature_flags
                .get(crate::subscription_usage::SANDBOX_SUBSCRIPTION_USAGE_FEATURE_FLAG)
                .copied()
                == Some(true),
            claude_todo_list: matches!(config.framework, env::Framework::ClaudeCode)
                && config
                    .feature_flags
                    .get(claude_live_progress::LIVE_PROGRESS_FEATURE_FLAG)
                    .copied()
                    == Some(true),
            codex_fast_mode: matches!(config.framework, env::Framework::Codex)
                && user_env_value(&config.user_env, CODEX_SERVICE_TIER_CANONICAL_ENV) == "fast",
            codex_ultrafast_mode: matches!(config.framework, env::Framework::Codex)
                && user_env_value(&config.user_env, CODEX_SERVICE_TIER_CANONICAL_ENV)
                    == "ultrafast",
            reasoning_effort: reasoning_effort::resolve(config.framework, &config.user_env)?,
            disable_builtin_web_search,
            agent_execution_deadline,
            stuck_tool_timeout_secs: config.stuck_tool_timeout_secs,
            post_result_cleanup_policy: PostResultCleanupPolicy::new(
                config.post_result_sigterm_grace,
                config.post_result_total_cap,
                config.post_result_sigkill_grace,
            ),
            session_id_file: Cow::Borrowed(paths.session_id_file()),
            activity_snapshot_file: Cow::Borrowed(paths.activity_snapshot_file()),
            debug_run: config.debug_run,
            session_history_launch_source: SessionHistoryLaunchSource::for_config(config),
            claude_append_system_prompt_file: Cow::Borrowed(
                paths.claude_append_system_prompt_file(),
            ),
            pi_session_id: Cow::Borrowed(&config.pi_session_id),
            pi_launch_config: Cow::Borrowed(&config.pi_launch_config),
            pi_launch_payload_file: Cow::Borrowed(paths.pi_launch_payload_file()),
            pi_model_config: Cow::Borrowed(&config.pi_model_config),
            #[cfg(debug_assertions)]
            test_pi_cli_path: config.test_pi_cli_path.as_deref(),
            #[cfg(feature = "test-support")]
            test_antigravity_cli_path: config.test_antigravity_cli_path.as_deref(),
            user_env: &config.user_env,
        })
    }

    fn codex_home(&self) -> &str {
        self.codex_home_dir.as_ref()
    }

    pub(super) fn should_trigger_codex_subscription_usage(&self) -> bool {
        self.codex_oauth_mode
            && self.sandbox_subscription_usage
            && (!self.use_mock_codex || crate::subscription_usage::has_test_codex_binary_override())
    }

    pub(super) fn should_trigger_claude_subscription_usage(&self) -> bool {
        matches!(self.framework, env::Framework::ClaudeCode)
            && self.claude_oauth_mode
            && self.sandbox_subscription_usage
            && (!self.use_mock_claude
                || crate::subscription_usage::has_test_claude_binary_override())
    }

    fn codex_startup_config_overrides(&self) -> Vec<String> {
        let codex_home = self.codex_home();
        let mut overrides = codex_runtime_config::startup_config_overrides(
            self.codex_runtime_config.as_ref(),
            Path::new(codex_home),
        );
        if self.disable_builtin_web_search {
            overrides.push(CODEX_WEB_SEARCH_DISABLED_CONFIG.to_string());
        }
        overrides.extend(CODEX_FIXED_STARTUP_CONFIGS.map(str::to_string));
        overrides.push(format!(
            "features.image_generation={}",
            user_env_value(self.user_env, ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR) == "true"
        ));
        if self.codex_fast_mode {
            overrides.extend(CODEX_FAST_MODE_STARTUP_CONFIGS.map(str::to_string));
        }
        if self.codex_ultrafast_mode {
            overrides.push(r#"service_tier="ultrafast""#.to_string());
        }
        overrides
    }

    fn codex_model_provider_id(&self) -> Option<&str> {
        self.codex_runtime_config
            .as_ref()
            .map(|config| config.provider_id.as_str())
    }

    fn child_user_env(&self) -> Cow<'_, HashMap<String, String>> {
        let remove_base_url = self.codex_runtime_config.is_some()
            && self.user_env.contains_key(OPENAI_BASE_URL_ENV_KEY);
        let remove_claude_effort = matches!(self.framework, env::Framework::ClaudeCode)
            && self.reasoning_effort.is_some()
            && self.user_env.contains_key("CLAUDE_CODE_EFFORT_LEVEL");
        if !remove_base_url && !remove_claude_effort {
            return Cow::Borrowed(self.user_env);
        }
        // Structured Codex runtime config is authoritative; do not let stale
        // provider env leak a conflicting base URL into the child process.
        let mut user_env = self.user_env.clone();
        if remove_base_url {
            user_env.remove(OPENAI_BASE_URL_ENV_KEY);
        }
        // Claude's env override takes precedence over --effort, including
        // ultracode. An explicit chat choice must win over restored user env.
        if remove_claude_effort {
            user_env.remove("CLAUDE_CODE_EFFORT_LEVEL");
        }
        Cow::Owned(user_env)
    }

    fn pi_cli_path(&self) -> &str {
        #[cfg(debug_assertions)]
        if let Some(path) = self.test_pi_cli_path {
            return path;
        }
        guest_contracts::okou_cli::OKOU_CLI_LAUNCHER_PATH
    }
}

fn user_env_value<'a>(user_env: &'a HashMap<String, String>, key: &str) -> &'a str {
    user_env.get(key).map(String::as_str).unwrap_or("")
}

fn build_pi_command_for_runtime(runtime: &CliRuntimeConfig<'_>) -> Result<Vec<String>, AgentError> {
    for (name, value) in [
        ("Pi session id", runtime.pi_session_id.as_ref()),
        ("Pi launch config", runtime.pi_launch_config.as_ref()),
        ("Pi model config", runtime.pi_model_config.as_ref()),
    ] {
        if value.is_empty() {
            return Err(AgentError::Execution(format!(
                "{name} is required for Pi execution"
            )));
        }
    }
    Ok(vec![
        runtime.pi_cli_path().to_string(),
        "__agent-loop".to_string(),
    ])
}

/// Write the private launch payload the Pi CLI child reads at startup.
///
/// Prompt-sized launch inputs travel through this file so the child's argv and
/// environment stay small. The file is created 0600 inside the run's 0700
/// private runtime directory.
fn write_pi_launch_payload_file(runtime: &CliRuntimeConfig<'_>) -> Result<(), AgentError> {
    let launch_config: serde_json::Value = serde_json::from_str(runtime.pi_launch_config.as_ref())
        .map_err(|e| AgentError::Execution(format!("parse Pi launch config: {e}")))?;
    let append_system_prompt = if runtime.append_system_prompt.is_empty() {
        serde_json::Value::Null
    } else {
        serde_json::Value::String(runtime.append_system_prompt.to_string())
    };
    let payload = serde_json::json!({
        "schemaVersion": 1,
        "appendSystemPrompt": append_system_prompt,
        "launchConfig": launch_config,
    });
    let path = runtime.pi_launch_payload_file.as_ref();
    paths::ensure_parent_dir(path)?;
    paths::write_private(path, serde_json::to_vec(&payload)?)?;
    Ok(())
}

fn write_claude_append_system_prompt_file(
    runtime: &CliRuntimeConfig<'_>,
) -> Result<(), AgentError> {
    if runtime.append_system_prompt.is_empty() {
        return Ok(());
    }

    let path = runtime.claude_append_system_prompt_file.as_ref();
    paths::ensure_parent_dir(path)?;
    paths::write_private(path, runtime.append_system_prompt.as_bytes())?;
    Ok(())
}

fn pi_child_env_values(runtime: &CliRuntimeConfig<'_>) -> [(String, String); 5] {
    [
        (
            guest_contracts::env::RUN_ID_ENV.to_string(),
            runtime.run_id.to_string(),
        ),
        // This guest recognizes the preparation-timing stderr envelope, so the
        // child may report its phases. A child that does not see this stays
        // silent against an older guest that would treat the envelope as
        // user-visible failure output.
        (
            guest_contracts::env::PI_PREPARATION_TIMING_ENV.to_string(),
            guest_contracts::env::PI_PREPARATION_TIMING_ENABLED.to_string(),
        ),
        (
            guest_contracts::env::PI_SESSION_ID_ENV.to_string(),
            runtime.pi_session_id.to_string(),
        ),
        (
            guest_contracts::env::PI_LAUNCH_PAYLOAD_FILE_ENV.to_string(),
            runtime.pi_launch_payload_file.to_string(),
        ),
        (
            guest_contracts::env::PI_MODEL_CONFIG_ENV.to_string(),
            runtime.pi_model_config.to_string(),
        ),
    ]
}

fn disallowed_tools_with_builtin_web_search_disabled(
    disallowed_tools: &str,
    disable_builtin_web_search: bool,
) -> Cow<'_, str> {
    if !disable_builtin_web_search
        || disallowed_tools
            .split(',')
            .any(|tool| tool.trim() == WEB_SEARCH_TOOL_NAME)
    {
        return Cow::Borrowed(disallowed_tools);
    }
    if disallowed_tools.is_empty() {
        return Cow::Borrowed(WEB_SEARCH_TOOL_NAME);
    }
    Cow::Owned(format!("{disallowed_tools},{WEB_SEARCH_TOOL_NAME}"))
}

enum ParsedEventAction {
    Forward,
    Skip,
}

/// Framework startup observations completed from the shared event stream.
///
/// Each framework completes at most one of these, at the record that proves
/// its CLI reached turn readiness. Both are optional so a framework that has no
/// startup observation, or a caller that does not own one, stays uninstrumented.
#[derive(Clone, Copy, Default)]
struct CliStartupTiming<'a> {
    codex: Option<&'a CodexStartupTiming>,
    pi: Option<&'a PiStartupTiming>,
}

struct CliEventIngestor<'a> {
    framework: env::Framework,
    seq: u32,
    api_start_time: String,
    last_read_event_at: Option<Instant>,
    first_event_seen: bool,
    session_metadata_capture: events::SessionMetadataCapture,
    failure_diagnostic: Option<CliFailureDiagnostic>,
    startup: CliStartupTiming<'a>,
}

impl<'a> CliEventIngestor<'a> {
    fn new_with_session_metadata(
        runtime: &CliRuntimeConfig<'_>,
        startup: CliStartupTiming<'a>,
        session_metadata: SessionMetadataStore,
        initial_sequence: u32,
    ) -> Self {
        Self {
            framework: runtime.framework,
            seq: initial_sequence,
            api_start_time: runtime.api_start_time.to_string(),
            last_read_event_at: None,
            first_event_seen: false,
            session_metadata_capture: events::SessionMetadataCapture::new(
                runtime.session_history_launch_source.clone(),
                session_metadata,
                runtime.session_id_file.as_ref(),
            ),
            failure_diagnostic: None,
            startup,
        }
    }

    fn record_e2e_from_api_start_at(&self, op_name: &str, observed_at_ms: u64) {
        timing::record_e2e_from_api_start_at(op_name, &self.api_start_time, observed_at_ms);
    }

    fn begin_event(
        &mut self,
        event: &serde_json::Value,
        framework: env::Framework,
    ) -> ParsedEventAction {
        let is_stream_event =
            event.get("type").and_then(serde_json::Value::as_str) == Some("stream_event");
        if !is_stream_event
            && matches!(framework, env::Framework::Codex)
            && event.get("type").and_then(serde_json::Value::as_str) == Some("turn.started")
            && let Some(codex_startup) = self.startup.codex
        {
            codex_startup.record_success_at(Instant::now());
        }
        // Pi has no turn-start notification. Its first projected record is the
        // `system/init` built from the host's `get_state` answer, which is the
        // first proof that the sandbox-owned session runtime is serving.
        if matches!(framework, env::Framework::Pi)
            && let Some(pi_startup) = self.startup.pi
        {
            pi_startup.record_success_at(Instant::now());
        }
        if is_stream_event {
            return ParsedEventAction::Skip;
        }
        self.last_read_event_at = Some(Instant::now());
        if !self.first_event_seen {
            timing::record_e2e_from_api_start("api_to_cli_init", &self.api_start_time);
            self.first_event_seen = true;
        }
        self.session_metadata_capture.capture_event(event);

        if matches!(framework, env::Framework::Codex)
            && let Some(diagnostic) = events::codex_failure_diagnostic(event)
        {
            let candidate = CliFailureDiagnostic {
                message: diagnostic.message,
                source: FailureDetailSource::CodexJsonl,
                failure_reason: diagnostic.failure_reason,
                codex_failure: diagnostic.evidence,
                antigravity_failure: None,
            };
            log_warn!(
                LOG_TAG,
                "Codex JSONL failure event seq={} type={}: {}",
                self.seq,
                diagnostic.event_type,
                candidate.message
            );
            if let Some(selected) =
                select_failure_diagnostic(self.failure_diagnostic.as_ref(), candidate)
            {
                self.failure_diagnostic = Some(selected);
            }
        }

        ParsedEventAction::Forward
    }

    fn replace_failure_diagnostic(&mut self, diagnostic: CliFailureDiagnostic) {
        self.failure_diagnostic = Some(diagnostic);
    }

    fn current_sequence(&self) -> u32 {
        self.seq
    }

    fn enqueue_event(
        &mut self,
        event: serde_json::Value,
        should_send_events: bool,
        event_tx: &EventDeliverySender,
    ) -> Result<(), AgentError> {
        for event in provider_event_normalization::normalize_for_sequencing(self.framework, event) {
            let sequence = self.seq;
            if sequence > MAX_EVENT_SEQUENCE_NUMBER {
                return Err(AgentError::Execution(
                    "CLI event sequence exceeds the supported maximum".to_string(),
                ));
            }
            self.seq = sequence.checked_add(1).ok_or_else(|| {
                AgentError::Execution(
                    "CLI event sequence exceeds the supported maximum".to_string(),
                )
            })?;
            if should_send_events {
                event_tx.try_send_for_framework(sequence, event, self.framework)?;
            }
        }
        Ok(())
    }

    fn last_read_event_at(&self) -> Option<Instant> {
        self.last_read_event_at
    }

    fn failure_diagnostic(&self) -> Option<CliFailureDiagnostic> {
        self.failure_diagnostic.clone()
    }
}

struct CliEventPipeline<'a> {
    ingestor: CliEventIngestor<'a>,
    delivery: EventDeliveryRuntime,
}

impl<'a> CliEventPipeline<'a> {
    fn start(
        runtime: &CliRuntimeConfig<'_>,
        session_metadata: SessionMetadataStore,
        http: &HttpClient,
        initial_sequence: u32,
        pi_startup: Option<&'a PiStartupTiming>,
    ) -> Result<Self, AgentError> {
        let delivery = EventDeliveryRuntime::start_with_options(
            http.clone(),
            &runtime.run_id,
            event_delivery::EventDeliveryOptions {
                debug_run: runtime.debug_run,
                activity_snapshot_path: Some(std::path::PathBuf::from(
                    runtime.activity_snapshot_file.as_ref(),
                )),
            },
        )?;
        let ingestor = CliEventIngestor::new_with_session_metadata(
            runtime,
            CliStartupTiming {
                pi: pi_startup,
                ..CliStartupTiming::default()
            },
            session_metadata,
            initial_sequence,
        );
        Ok(Self { ingestor, delivery })
    }
}

/// Execute the CLI process using values captured in a [`env::GuestConfig`] and
/// [`paths::GuestPaths`].
pub async fn execute_cli_with_active_input_for_config(
    heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    active_input: ActiveInputWriter,
    config: &env::GuestConfig,
    paths: &paths::GuestPaths,
) -> Result<CliExecutionResult, AgentError> {
    execute_cli_with_active_input_for_config_started_at(
        heartbeat_monitor,
        http,
        active_input,
        config,
        paths,
        Instant::now(),
    )
    .await
}

/// Execute the CLI against an execution budget that started before guest
/// initialization.
///
/// Production guest-agent bootstrap uses this entry point so setup time counts
/// against the runner-owned execution budget.
pub async fn execute_cli_with_active_input_for_config_started_at(
    heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    active_input: ActiveInputWriter,
    config: &env::GuestConfig,
    paths: &paths::GuestPaths,
    execution_started_at: Instant,
) -> Result<CliExecutionResult, AgentError> {
    execute_cli_with_controls_for_config_started_at(
        heartbeat_monitor,
        http,
        CliExecutionControls::new(active_input, CancellationToken::new(), None),
        config,
        paths,
        execution_started_at,
    )
    .await
}

/// Run-scoped controls observed while the inner CLI is executing.
pub struct CliExecutionControls<'a> {
    active_input: ActiveInputWriter,
    user_cancellation: CancellationToken,
    codex_startup: Option<&'a CodexStartupTiming>,
    pi_startup: Option<&'a PiStartupTiming>,
    workload_containment: Option<&'a crate::workload_containment::WorkloadContainment>,
    session_metadata: SessionMetadataStore,
    #[cfg(feature = "test-support")]
    codex_turn_start_gate: Option<test_support::CodexTurnStartGate>,
}

impl<'a> CliExecutionControls<'a> {
    /// Create controls for active input, cancellation, and optional Codex startup timing.
    #[must_use]
    pub fn new(
        active_input: ActiveInputWriter,
        user_cancellation: CancellationToken,
        codex_startup: Option<&'a CodexStartupTiming>,
    ) -> Self {
        Self {
            active_input,
            user_cancellation,
            codex_startup,
            pi_startup: None,
            workload_containment: None,
            session_metadata: SessionMetadataStore::default(),
            #[cfg(feature = "test-support")]
            codex_turn_start_gate: None,
        }
    }

    /// Supply the run-scoped Pi startup observation completed from CLI output.
    #[must_use]
    pub fn with_pi_startup(mut self, pi_startup: Option<&'a PiStartupTiming>) -> Self {
        self.pi_startup = pi_startup;
        self
    }
    /// Supply the production workload placement capability for CLI children.
    #[must_use]
    pub fn with_workload_containment(
        mut self,
        containment: Option<&'a crate::workload_containment::WorkloadContainment>,
    ) -> Self {
        self.workload_containment = containment;
        self
    }

    /// Supply the guest-owned store used to retain first-event session metadata.
    #[must_use]
    pub fn with_session_metadata_store(mut self, store: SessionMetadataStore) -> Self {
        self.session_metadata = store;
        self
    }

    /// Pause before Codex event arbitration to coordinate native test peers.
    #[cfg(feature = "test-support")]
    #[must_use]
    pub fn with_codex_turn_start_gate(mut self, gate: test_support::CodexTurnStartGate) -> Self {
        self.codex_turn_start_gate = Some(gate);
        self
    }
}

/// Execute the CLI while observing run-scoped controls.
///
pub async fn execute_cli_with_controls_for_config_started_at(
    heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    controls: CliExecutionControls<'_>,
    config: &env::GuestConfig,
    paths: &paths::GuestPaths,
    execution_started_at: Instant,
) -> Result<CliExecutionResult, AgentError> {
    let mut runtime = CliRuntimeConfig::from_config(config, paths, execution_started_at)?;
    #[cfg(target_os = "linux")]
    if runtime.framework == env::Framework::Antigravity
        && let Some(recall) = antigravity::recall_prompt(&config.artifacts)
    {
        runtime.append_system_prompt(&recall);
    }
    if let Some(native) = runtime.native_continuation {
        if native.session_id.is_some() != native.generation_run_id.is_some() {
            return Err(AgentError::Execution(
                "native continuation provenance is incomplete".into(),
            ));
        }
        let requested = native.session_id.clone();
        let framework = runtime.framework;
        let pi_session_id = runtime.pi_session_id.to_string();
        let claude_dir = runtime.claude_config_dir.to_string();
        let codex_home = runtime.codex_home_dir.to_string();
        let home_dir = runtime.home_dir.to_string();
        let retained = tokio::task::spawn_blocking(move || {
            let Some(id) = requested else { return Ok(None) };
            if framework == env::Framework::Pi && id != pi_session_id {
                return Ok(None);
            }
            crate::native_continuation::retained_session_is_usable(
                framework,
                &id,
                &claude_dir,
                &codex_home,
                &home_dir,
            )
            .map(|usable| usable.then_some(id))
        })
        .await
        .map_err(|error| {
            AgentError::Execution(format!("native continuation preparation failed: {error}"))
        })??;
        let resumed = retained.is_some();
        runtime.resume_session_id = Cow::Owned(retained.unwrap_or_default());
        if !resumed {
            if framework == env::Framework::Pi {
                crate::native_continuation::prepare_fresh_pi_session(
                    runtime.pi_session_id.as_ref(),
                    runtime.run_id.as_ref(),
                )?;
            }
            runtime.enable_native_recovery();
        }
    }
    let mut node = live_context::start_node(&runtime, controls.workload_containment).await;
    let result = execute_cli_inner(heartbeat_monitor, http, controls, &runtime).await;
    if let Some(child) = node.as_mut() {
        // Close the control pipe even when the CLI failed or was cancelled.
        drop(child.stdin.take());
        if tokio::time::timeout(Duration::from_secs(2), child.wait())
            .await
            .is_err()
        {
            let _ = child.kill().await;
        }
    }
    result
}

async fn execute_cli_inner(
    mut heartbeat_monitor: HeartbeatMonitor,
    http: HttpClient,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    if matches!(runtime.framework, env::Framework::Codex) {
        return codex_app_server_backend::execute_codex_app_server_for_runtime(
            heartbeat_monitor,
            http,
            controls,
            runtime,
        )
        .await;
    }
    if matches!(runtime.framework, env::Framework::Antigravity) {
        return antigravity::execute_antigravity_acp_for_runtime(
            heartbeat_monitor,
            http,
            controls,
            runtime,
        )
        .await;
    }

    let CliExecutionControls {
        active_input,
        user_cancellation,
        codex_startup: _,
        pi_startup,
        workload_containment,
        session_metadata,
        #[cfg(feature = "test-support")]
            codex_turn_start_gate: _,
    } = controls;

    let replay_user_messages = matches!(runtime.framework, env::Framework::ClaudeCode);
    log_info!(
        LOG_TAG,
        "Starting {} execution...",
        runtime.framework.agent_type()
    );

    // Keep the discovery directory alive until Claude exits, including resumed sessions.
    let (cmd, _claude_skills) = if matches!(runtime.framework, env::Framework::Pi) {
        (build_pi_command_for_runtime(runtime)?, None)
    } else {
        write_claude_append_system_prompt_file(runtime)?;
        let mut cmd = command::build_claude_command_for_runtime(runtime);
        let skills = claude::attach_skills(&mut cmd, Path::new(runtime.home_dir.as_ref()))?;
        (cmd, skills)
    };
    let (bin, args) = cmd
        .split_first()
        .ok_or_else(|| AgentError::Execution("empty command".into()))?;

    let mut cmd = tokio::process::Command::new(bin);
    cmd.args(args)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        // If a future setup step fails after spawn, dropping `Child` must not
        // leave a CLI process running in the VM.
        .kill_on_drop(true);

    let active_input_controller = active_input.controller();
    if matches!(runtime.framework, env::Framework::Pi) {
        // Counterpart of `codex_model_catalog_prepare`: the guest-owned private
        // runtime file the CLI child must read before it can start.
        let payload_start = Instant::now();
        let result = write_pi_launch_payload_file(runtime);
        record_sandbox_op(
            "pi_launch_payload_prepare",
            payload_start.elapsed(),
            result.is_ok(),
            None,
        );
        result?;
    }
    let mut child_env_values = child_env::values_for_runtime(runtime);
    match runtime.framework {
        env::Framework::ClaudeCode => {
            child_env_values.push((
                "CLAUDE_CONFIG_DIR".to_string(),
                runtime.claude_config_dir.to_string(),
            ));
            // Print mode loads no todo tool. TodoWrite sends the whole list on
            // every call, which the live plan replaces as a single snapshot.
            if runtime.claude_todo_list {
                child_env_values.extend([
                    ("CLAUDE_CODE_ENABLE_TODO_TOOLS".to_string(), "1".to_string()),
                    ("CLAUDE_CODE_ENABLE_TASKS".to_string(), "0".to_string()),
                ]);
            }
        }
        env::Framework::Pi => {
            child_env_values.extend(pi_child_env_values(runtime));
        }
        env::Framework::Codex | env::Framework::Antigravity => {}
    }
    // Suppress Claude CLI features that are unnecessary or harmful in a
    // sandbox: startup network calls (statsig, Datadog, Segment, GCS update
    // check, GitHub) add ~2s latency, telemetry has no receiver, and the CLI
    // version is baked into the rootfs image.
    child_env_values.extend([
        (
            if runtime.framework == env::Framework::ClaudeCode {
                "CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS"
            } else {
                "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS"
            }
            .to_string(),
            "1".to_string(),
        ),
        (
            "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC".to_string(),
            "1".to_string(),
        ),
        (
            "CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY".to_string(),
            "1".to_string(),
        ),
        (
            "CLAUDE_CODE_DISABLE_TERMINAL_TITLE".to_string(),
            "1".to_string(),
        ),
        ("DISABLE_AUTOUPDATER".to_string(), "1".to_string()),
        ("DISABLE_ERROR_REPORTING".to_string(), "1".to_string()),
        ("DISABLE_INSTALLATION_CHECKS".to_string(), "1".to_string()),
        ("DISABLE_TELEMETRY".to_string(), "1".to_string()),
    ]);
    if let Some(workload_containment) = workload_containment {
        let (key, value) = workload_containment.tool_placement_env();
        child_env_values.push((key.to_string(), value));
    }
    let child_env_values = child_env::normalize_values(child_env_values);
    exec_boundary::validate_process_argv_env(
        "CLI child argv/env too large",
        bin,
        args.iter().map(String::as_str),
        &child_env_values,
    )
    .map_err(AgentError::Execution)?;
    cmd.stdin(Stdio::piped());
    child_env::apply_values_to_tokio_command(&mut cmd, &child_env_values);
    // Set the child cwd explicitly at spawn time so the CLI observes the
    // current canonical working directory instead of relying on inherited cwd.
    set_cli_current_dir(&mut cmd, paths::CANONICAL_WORKING_DIR)?;
    if let Some(workload_containment) = workload_containment {
        workload_containment.configure_command(&mut cmd)?;
    }

    if let Some(timing) = pi_startup {
        timing.before_spawn();
    }
    let mut child = cmd.spawn()?;
    let mut claude_publisher = None;
    if let Some(timing) = pi_startup {
        timing.after_spawn();
    }

    let Some(cli_stdin) = child.stdin.take() else {
        let _ = child.start_kill();
        return Err(AgentError::Execution("no stdin".into()));
    };

    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| AgentError::Execution("no stdout".into()))?;
    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| AgentError::Execution("no stderr".into()))?;

    let pi_execution = matches!(runtime.framework, env::Framework::Pi);

    // Stderr collector. Pi additionally carries session-preparation timings on
    // stderr; those are recorded as they arrive so their timestamps match the
    // phase, not the retained failure tail.
    let stderr_observer = if pi_execution {
        diagnostics::CliStderrLineObserver::PiPreparationTiming
    } else {
        diagnostics::CliStderrLineObserver::None
    };
    let startup_segments = pi_startup.map(PiStartupTiming::segment_observer);
    // Keep both pipe workers owned if the execution future is abandoned.
    let mut stderr_handle = AbortOnDropHandle::new(tokio::spawn(async move {
        diagnostics::collect_stderr_result_tail_observed(stderr, stderr_observer, startup_segments)
            .await
    }));

    let (pi_rpc_response_tx, pi_rpc_response_rx) = pi_rpc::response_channel();
    let (pi_rpc_startup_tx, pi_rpc_startup_rx) = tokio::sync::oneshot::channel();
    let mut pi_rpc_startup_tx = pi_execution.then_some(pi_rpc_startup_tx);
    let pi_rpc_cancellation = CancellationToken::new();
    let claude_session_output = matches!(runtime.framework, env::Framework::ClaudeCode)
        .then(|| {
            session_output::start(
                http.clone(),
                runtime.run_id.as_ref(),
                user_env_value(runtime.user_env, "OKOU_CHAT_THREAD_ID"),
                session_output::FirstSessionOutputTiming {
                    api_start_time: runtime.api_start_time.to_string(),
                    ..Default::default()
                },
            )
        })
        .flatten();
    let mut claude_text_preview =
        claude_session_output.map(claude_stream_preview::ClaudeTextPreview::new);
    let pi_session_output = pi_execution
        .then(|| {
            session_output::start(
                http.clone(),
                runtime.run_id.as_ref(),
                runtime.pi_session_id.as_ref(),
                session_output::FirstSessionOutputTiming {
                    pi_startup_succeeded_at: pi_startup.map(PiStartupTiming::success_boundary),
                    api_start_time: runtime.api_start_time.to_string(),
                },
            )
        })
        .flatten();
    let mut pi_rpc_projection = pi_execution.then(|| {
        let projection =
            pi_rpc::PiRpcProjection::new(runtime.run_id.as_ref(), runtime.pi_session_id.as_ref())
                .with_active_input(active_input_controller.clone());
        match pi_session_output {
            Some(output) => projection.with_session_output(output),
            None => projection,
        }
    });
    let mut pi_rpc_startup_boundary = pi_execution.then(pi_rpc::PiRpcStartupBoundary::default);
    let mut stdin_write_handle = Some({
        let run_id = runtime.run_id.to_string();
        let prompt = runtime.prompt.to_string();
        let pi_rpc_cancellation = pi_rpc_cancellation.clone();
        AbortOnDropHandle::new(tokio::spawn(async move {
            if pi_execution {
                pi_rpc::write_commands(
                    cli_stdin,
                    &run_id,
                    &prompt,
                    active_input,
                    pi_rpc_response_rx,
                    pi_rpc_startup_rx,
                    pi_rpc_cancellation,
                )
                .await
            } else {
                drop(pi_rpc_response_rx);
                write_claude_stream_json_to_stdin(cli_stdin, &run_id, &prompt, active_input).await
            }
        }))
    });

    // Stream CLI stdout JSONL, racing against heartbeat and process exit.
    //
    // Event sending is decoupled from stdout reading via an mpsc channel
    // to prevent a deadlock: Bun (Claude CLI runtime) uses blocking stdout
    // writes, so if the agent's HTTP POSTs are slow and the pipe buffer
    // fills, the CLI's entire event loop blocks — including TCP I/O.
    // See: https://github.com/vm0-ai/vm0/issues/3645
    let mut reader = tokio::io::BufReader::new(stdout);
    let mut stdout_partial_line = Vec::new();
    let mut stdout_discarding_record = false;

    // Capture the process group ID before wait() reaps the child, since
    // child.id() returns None after the process has been reaped.
    let process_group = ChildProcessGroup::from_group_leader_child_id(child.id());

    // Drain deadline: after child.wait() fires, allow up to N seconds for
    // stdout EOF before breaking the loop.  Prevents indefinite hangs when
    // orphaned child processes hold the stdout fd open.
    let drain_deadline = tokio::time::sleep(Duration::MAX);
    tokio::pin!(drain_deadline);
    let mut exit_state = CliExitState::new(drain_deadline);

    // Forced termination: some conditions require reaping the CLI process
    // group before returning. For Claude Code --print mode, post-result
    // reap arms a delayed SIGTERM after `type=result`; fatal watchdog /
    // heartbeat paths send SIGTERM immediately. Both paths share the same
    // SIGKILL escalation deadline so no forced termination can fall through
    // to an unbounded child.wait().
    // See: https://github.com/vm0-ai/vm0/issues/10879
    // See: https://github.com/vm0-ai/vm0/issues/11667
    let termination_deadline = tokio::time::sleep(Duration::MAX);
    tokio::pin!(termination_deadline);
    let mut termination_runtime =
        CliTerminationRuntime::new(process_group, runtime.post_result_cleanup_policy);

    let agent_execution_deadline = tokio::time::sleep(Duration::MAX);
    tokio::pin!(agent_execution_deadline);
    let mut agent_execution_deadline_armed = false;
    let mut agent_execution_timeout_secs = 0;
    if let Some(deadline) = runtime.agent_execution_deadline {
        agent_execution_deadline
            .as_mut()
            .reset(tokio::time::Instant::from_std(deadline.at));
        agent_execution_deadline_armed = true;
        agent_execution_timeout_secs = deadline.timeout_secs;
    }

    // Stuck-tool watchdog: workaround for Claude Code bug where
    // WebSearch/WebFetch hang indefinitely. Track bounded in-flight network
    // tool calls; if one exceeds STUCK_TOOL_TIMEOUT_SECS without producing a
    // tool_result, kill the process. Keyed by tool_use_id to handle parallel
    // tool calls correctly. Tracker admission is best-effort: an oversized ID
    // or a full tracker is ignored without affecting the run.
    // See: https://github.com/anthropics/claude-code/issues/11650
    let mut stuck_tool_tracker = claude::StuckToolTracker::new();
    let stuck_tool_interval = Duration::from_secs(constants::STUCK_TOOL_CHECK_INTERVAL_SECS);
    let mut stuck_tool_check = tokio::time::interval_at(
        tokio::time::Instant::now() + stuck_tool_interval,
        stuck_tool_interval,
    );

    // Background event sender: HTTP POSTs happen here, never in the stdout
    // reading loop. Admission is non-blocking and bounded by count and bytes;
    // the serial worker greedily batches only existing FIFO backlog. There is
    // no collection delay or concurrent POST path. Overload enters controlled
    // CLI termination rather than blocking stdout.
    let mut should_send_events = http.has_api();
    let mut event_pipeline = if pi_execution {
        None
    } else {
        Some(CliEventPipeline::start(
            runtime,
            session_metadata.clone(),
            &http,
            0,
            None,
        )?)
    };

    let claude_subscription_usage_trigger =
        runtime.should_trigger_claude_subscription_usage().then(|| {
            crate::subscription_usage::BackgroundUsageTrigger::start_claude(
                workload_containment.cloned(),
            )
        });

    let mut heartbeat_failure = None;
    let mut user_cancellation_handled = false;
    let mut pi_user_cancelled = false;
    let mut jsonl_result = None;
    let mut post_result_cleanup_jsonl_result: Option<JsonlResultSummary> = None;
    let mut claude_background_agents_running = false;
    // Keep the event loop inside an async block so early `?` returns from
    // process-exit probes still await background usage probe cleanup.
    let loop_result: Result<Result<(), AgentError>, AgentError> = async {
        let event_result: Result<(), AgentError> = loop {
        tokio::select! {
            () = user_cancellation.cancelled(), if !user_cancellation_handled && exit_state.observed.is_none() => {
                match exit_state.try_observe(
                    &mut child,
                    &active_input_controller,
                    &mut termination_runtime,
                )? {
                    CliExitObservation::NoNewExit => {}
                    CliExitObservation::ExitedDrainingStdout => {
                        user_cancellation_handled = true;
                        continue;
                    }
                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                }
                user_cancellation_handled = true;
                if pi_execution {
                    pi_user_cancelled = true;
                    active_input_controller.close_terminal();
                    pi_rpc_cancellation.cancel();
                    continue;
                }
                active_input_controller.close_terminal();
                termination_runtime.begin_control_failure(
                    AgentError::Execution("Run cancelled by user".to_string()),
                    ControlFailure::UserCancellation,
                    termination_deadline.as_mut(),
                );
            }
            () = &mut agent_execution_deadline, if agent_execution_deadline_armed && exit_state.observed.is_none() => {
                match exit_state.try_observe(
                    &mut child,
                    &active_input_controller,
                    &mut termination_runtime,
                )? {
                    CliExitObservation::NoNewExit => {}
                    CliExitObservation::ExitedDrainingStdout => {
                        agent_execution_deadline_armed = false;
                        continue;
                    }
                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                }
                agent_execution_deadline_armed = false;
                if termination_runtime
                    .preserve_post_result_cleanup_at_execution_deadline(
                        termination_deadline.as_mut(),
                    )
                {
                    // A terminal result already ended semantic execution.
                    // Preserve its classification and, when SIGTERM has not
                    // already been sent, advance its bounded reaper.
                    continue;
                }
                active_input_controller.close_terminal();
                let timeout_error = AgentError::Execution(format!(
                    "Agent execution timed out after {agent_execution_timeout_secs} seconds"
                ));
                termination_runtime.begin_control_failure(
                    timeout_error,
                    ControlFailure::ExecutionTimeout {
                        timeout_secs: agent_execution_timeout_secs,
                    },
                    termination_deadline.as_mut(),
                );
            }
            stdin_write_result = async {
                match stdin_write_handle.as_mut() {
                    Some(handle) => Some(handle.await),
                    None => std::future::pending().await,
                }
            }, if stdin_write_handle.is_some() => {
                stdin_write_handle = None;
                match exit_state.try_observe(
                    &mut child,
                    &active_input_controller,
                    &mut termination_runtime,
                )? {
                    CliExitObservation::NoNewExit => {}
                    CliExitObservation::ExitedDrainingStdout => continue,
                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                }
                let can_terminate_for_stdin_error = termination_runtime
                    .can_begin_initial_prompt_stdin_control_failure(exit_state.observed.is_some());
                match stdin_write_result {
                    Some(Ok(Ok(()))) => {}
                    Some(Ok(Err(error))) if can_terminate_for_stdin_error => {
                        active_input_controller.close_terminal();
                        let error_log = error.to_string();
                        termination_runtime.begin_control_failure(
                            error,
                            ControlFailure::StdinWriterFailed { error: error_log },
                            termination_deadline.as_mut(),
                        );
                    }
                    Some(Ok(Err(_))) => {
                        active_input_controller.close_terminal();
                    }
                    Some(Err(error)) if can_terminate_for_stdin_error => {
                        active_input_controller.close_terminal();
                        let error_log = error.to_string();
                        let control_error =
                            AgentError::Execution(format!("CLI stdin writer task failed: {error_log}"));
                        termination_runtime.begin_control_failure(
                            control_error,
                            ControlFailure::StdinWriterTaskFailed { error: error_log },
                            termination_deadline.as_mut(),
                        );
                    }
                    Some(Err(_)) => {
                        active_input_controller.close_terminal();
                    }
                    None => {}
                }
            }
            line_result = async {
                if stdout_discarding_record {
                    // Keep draining inside the control race. The flag survives
                    // cancellation so a record tail cannot become a new line.
                    line_reader::skip_to_line_end(&mut reader)
                        .await
                        .map_err(line_reader::BoundedLineError::Io)?;
                    stdout_discarding_record = false;
                }
                line_reader::read_bounded_utf8_line(
                    &mut reader,
                    &mut stdout_partial_line,
                    ORDINARY_CLI_STDOUT_MAX_LINE_BYTES,
                )
                .await
            }, if !exit_state.stdout_closed => {
                match line_result {
                    Ok(Some(line)) => {
                        if line.trim().is_empty() {
                            continue;
                        }
                        let event: Option<serde_json::Value> =
                            serde_json::from_str(line.trim()).ok();

                        if let Some(mut event) = event {
                            if let Some(startup_boundary) = pi_rpc_startup_boundary.as_mut() {
                                match startup_boundary.admit() {
                                    pi_rpc::PiRpcRecordAdmission::Start => {
                                        match CliEventPipeline::start(
                                            runtime,
                                            session_metadata.clone(),
                                            &http,
                                            pi_rpc::PI_RPC_FIRST_EVENT_SEQUENCE,
                                            pi_startup,
                                        ) {
                                            Ok(pipeline) => {
                                                event_pipeline = Some(pipeline);
                                                if let Some(sender) = pi_rpc_startup_tx.take() {
                                                    let _ = sender.send(());
                                                }
                                            }
                                            Err(error) => {
                                                pi_rpc_startup_tx.take();
                                                startup_boundary.discard_remaining();
                                                active_input_controller.close_terminal();
                                                if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                                    &mut child,
                                                    &active_input_controller,
                                                    &mut termination_runtime,
                                                    error,
                                                    termination_deadline.as_mut(),
                                                )? {
                                                    break Err(error);
                                                }
                                                continue;
                                            }
                                        }
                                    }
                                    pi_rpc::PiRpcRecordAdmission::Project => {
                                        if event_pipeline.is_none() {
                                            startup_boundary.discard_remaining();
                                            let error = AgentError::Execution(
                                                "CLI event pipeline was not initialized before Pi RPC projection"
                                                    .to_string(),
                                            );
                                            active_input_controller.close_terminal();
                                            if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                                &mut child,
                                                &active_input_controller,
                                                &mut termination_runtime,
                                                error,
                                                termination_deadline.as_mut(),
                                            )? {
                                                break Err(error);
                                            }
                                            continue;
                                        }
                                    }
                                    pi_rpc::PiRpcRecordAdmission::Discard => continue,
                                }
                            }
                            if let Some(projection) = pi_rpc_projection.as_mut() {
                                match projection.project(event, &pi_rpc_response_tx, line.len()) {
                                    Ok(projected) => {
                                        let Some(projected) = projected else {
                                            continue;
                                        };
                                        event = projected;
                                    },
                                    Err(error) => {
                                        active_input_controller.close_terminal();
                                        if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                            &mut child,
                                            &active_input_controller,
                                            &mut termination_runtime,
                                            error,
                                            termination_deadline.as_mut(),
                                        )? {
                                            break Err(error);
                                        }
                                        continue;
                                    }
                                }
                            }
                            let claude_system_subtype = if runtime.framework == env::Framework::ClaudeCode
                                && event.get("type").and_then(serde_json::Value::as_str) == Some("system")
                            {
                                event.get("subtype").and_then(serde_json::Value::as_str)
                            } else {
                                None
                            };
                            if claude_system_subtype == Some("session_state_changed") {
                                // With CLAUDE_CODE_BG_TASKS_REPORT_RUNNING=0 the parent can
                                // report idle while its background agents are still running.
                                if !claude_background_agents_running
                                    && event.get("state").and_then(serde_json::Value::as_str) == Some("idle")
                                {
                                    termination_runtime.resume_quiet_timeout(termination_deadline.as_mut());
                                }
                                continue;
                            }
                            if claude_system_subtype == Some("background_tasks_changed") {
                                // An empty list precedes the notification turn. Wait for
                                // the next idle event before resuming quiet cleanup.
                                claude_background_agents_running = claude::has_background_agents(&event);
                                if claude_background_agents_running
                                    && post_result_cleanup_jsonl_result
                                        .is_none_or(|result| result.status == JsonlResultStatus::Success)
                                {
                                    termination_runtime.wait_for_idle();
                                }
                            }
                            if claude_system_subtype == Some("init")
                                && claude_publisher.is_none()
                                && let Some(id) = event.get("session_id").and_then(serde_json::Value::as_str)
                                && guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id(id)
                            {
                                claude_publisher = live_context::start(
                                    runtime,
                                    workload_containment,
                                    &["publish-context", runtime.claude_config_dir.as_ref(), id, "--claude"],
                                    Stdio::piped(),
                                )
                                .and_then(claude_live_progress::ClaudeLiveProgress::new);
                            }
                            if let Some(progress) = claude_publisher.as_mut() {
                                progress.observe(&event);
                            }
                            if replay_user_messages {
                                match active_input_controller.replay_user_event_action(&event) {
                                    ReplayUserEventAction::External => {}
                                    ReplayUserEventAction::InternalInitialPrompt
                                    | ReplayUserEventAction::InternalActiveInput => continue,
                                    ReplayUserEventAction::UnknownPromptUser => {
                                        log_warn!(
                                            LOG_TAG,
                                            "Filtered unknown top-level Claude user replay event"
                                        );
                                        continue;
                                    }
                                }
                            }

                            let Some(event_pipeline) = event_pipeline.as_mut() else {
                                let error = AgentError::Execution(
                                    "CLI event pipeline was not initialized before projection"
                                        .to_string(),
                                );
                                active_input_controller.close_terminal();
                                if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                    &mut child,
                                    &active_input_controller,
                                    &mut termination_runtime,
                                    error,
                                    termination_deadline.as_mut(),
                                )? {
                                    break Err(error);
                                }
                                continue;
                            };

                            let post_result_cleanup_was_armed =
                                termination_runtime.has_post_result_cleanup();
                            let event_action = event_pipeline
                                .ingestor
                                .begin_event(&event, runtime.framework);
                            match event_action {
                                ParsedEventAction::Forward => {}
                                ParsedEventAction::Skip => {
                                    if let Some(preview) = claude_text_preview.as_mut() {
                                        preview.observe_stream_event(&event);
                                    }
                                    continue;
                                }
                            }
                            let is_terminal_result_event = event
                                .get("type")
                                .and_then(serde_json::Value::as_str)
                                == Some("result")
                                && event
                                    .pointer("/origin/kind")
                                    .and_then(serde_json::Value::as_str)
                                    != Some("task-notification");
                            if post_result_cleanup_was_armed || is_terminal_result_event {
                                match exit_state.try_observe(
                                    &mut child,
                                    &active_input_controller,
                                    &mut termination_runtime,
                                )? {
                                    CliExitObservation::NoNewExit
                                    | CliExitObservation::ExitedDrainingStdout => {}
                                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                                }
                            }
                            // Print the terminal JSONL result to stdout if applicable.
                            if is_terminal_result_event {
                                let result_summary = JsonlResultSummary::from_event(&event);
                                jsonl_result = Some(result_summary);
                                if let Some(diagnostic) =
                                    events::jsonl_result_failure_diagnostic(&event)
                                {
                                    let subtype = diagnostic.subtype.unwrap_or("unknown");
                                    let (source, result_owner) = match runtime.framework {
                                        env::Framework::ClaudeCode => {
                                            (FailureDetailSource::ClaudeResult, "Claude")
                                        }
                                        env::Framework::Antigravity => {
                                            (FailureDetailSource::AntigravityResult, "Antigravity")
                                        }
                                        env::Framework::Pi => {
                                            (FailureDetailSource::PiResult, "Pi")
                                        }
                                        env::Framework::Codex => {
                                            (FailureDetailSource::CodexJsonl, "Codex")
                                        }
                                    };
                                    let candidate = CliFailureDiagnostic {
                                        message: diagnostic.message,
                                        source,
                                        failure_reason: matches!(source, FailureDetailSource::PiResult | FailureDetailSource::AntigravityResult)
                                            .then(|| event.get("failureReason"))
                                            .flatten()
                                            .and_then(|reason| serde_json::from_value(reason.clone()).ok()),
                                        codex_failure: None,
                                        antigravity_failure: None,
                                    };
                                    log_warn!(
                                        LOG_TAG,
                                        "{result_owner} JSONL failure result seq={} subtype={subtype}: {}",
                                        event_pipeline.ingestor.current_sequence(),
                                        candidate.message
                                    );
                                    event_pipeline
                                        .ingestor
                                        .replace_failure_diagnostic(candidate);
                                }
                                if let Some(result) = event.get("result").and_then(|v| v.as_str())
                                {
                                    println!("{result}");
                                }
                                let active_input_idle =
                                    active_input_controller.close_for_result_if_idle();
                                if active_input_idle && result_summary.status != JsonlResultStatus::Success {
                                    termination_runtime.resume_quiet_timeout(termination_deadline.as_mut());
                                }
                                if pi_execution && active_input_idle {
                                    active_input_controller.close_terminal();
                                }
                                // Arm the post-result reap deadline once per
                                // run when no active follow-up input is still
                                // pending.
                                if active_input_idle
                                    && termination_runtime.arm_post_result_cleanup(
                                        exit_state.observed.is_some(),
                                        termination_deadline.as_mut(),
                                    )
                                {
                                    post_result_cleanup_jsonl_result = Some(result_summary);
                                }
                            }
                            // Watchdog tracking is auxiliary state and must never make the
                            // ordinary event stream or the run fail.
                            if matches!(runtime.framework, env::Framework::ClaudeCode) {
                                claude::track_claude_tool_events(&event, &mut stuck_tool_tracker);
                            }
                            termination_runtime.record_post_result_activity(
                                post_result_cleanup_was_armed,
                                termination_deadline.as_mut(),
                            );
                            if let Some(preview) = claude_text_preview.as_mut() {
                                preview.attach_run_event_ids(&mut event);
                            }
                            // Prepare event payload (add seq) and enqueue
                            // for background sending. Network I/O stays off the reading loop.
                            if let Err(error) = event_pipeline.ingestor.enqueue_event(
                                event,
                                should_send_events,
                                event_pipeline.delivery.sender(),
                            ) {
                                should_send_events = false;
                                if exit_state.observed.is_some() {
                                    break Err(error);
                                }
                                let error_log = error.to_string();
                                termination_runtime.begin_control_failure(
                                    error,
                                    ControlFailure::EventDeliveryFailed { error: error_log },
                                    termination_deadline.as_mut(),
                                );
                            }
                        } else if pi_rpc_startup_boundary
                            .as_ref()
                            .is_some_and(pi_rpc::PiRpcStartupBoundary::requires_boundary)
                        {
                            if let Some(boundary) = pi_rpc_startup_boundary.as_mut() {
                                boundary.discard_remaining();
                            }
                            pi_rpc_startup_tx.take();
                            let error = pi_rpc::PiRpcStartupBoundary::malformed_record_error();
                            active_input_controller.close_terminal();
                            if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                &mut child,
                                &active_input_controller,
                                &mut termination_runtime,
                                error,
                                termination_deadline.as_mut(),
                            )? {
                                break Err(error);
                            }
                        }
                    }
                    Ok(None) => {
                        exit_state.mark_stdout_closed(&active_input_controller);
                        if pi_rpc_startup_boundary
                            .as_ref()
                            .is_some_and(pi_rpc::PiRpcStartupBoundary::requires_boundary)
                        {
                            if let Some(boundary) = pi_rpc_startup_boundary.as_mut() {
                                boundary.discard_remaining();
                            }
                            pi_rpc_startup_tx.take();
                            let error = pi_rpc::PiRpcStartupBoundary::missing_error();
                            if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                                &mut child,
                                &active_input_controller,
                                &mut termination_runtime,
                                error,
                                termination_deadline.as_mut(),
                            )? {
                                break Err(error);
                            }
                            continue;
                        }
                        if exit_state.observed.is_some() {
                            break Ok(());
                        }
                    }
                    Err(error) => {
                        // An over-limit record whose type the framework's
                        // projector ignores cannot lose public output, so it is
                        // discarded instead of ending the run. The reader
                        // reports `TooLong` without consuming the record, so
                        // the remainder must be drained before reading again.
                        if matches!(error, line_reader::BoundedLineError::TooLong)
                            && matches!(runtime.framework, env::Framework::Pi)
                        {
                            let labels = record_labels::prefix_labels(&stdout_partial_line);
                            if pi_rpc::oversized_record_is_discardable(labels.event_type) {
                                log_warn!(
                                    LOG_TAG,
                                    "Discarded oversized ignorable CLI stdout record: event_type={} item_type={} size_bucket={} limit_bytes={}",
                                    labels.event_type,
                                    labels.item_type,
                                    record_labels::size_bucket(stdout_partial_line.len()),
                                    ORDINARY_CLI_STDOUT_MAX_LINE_BYTES,
                                );
                                stdout_partial_line.clear();
                                stdout_discarding_record = true;
                                continue;
                            }
                        }
                        exit_state.mark_stdout_closed(&active_input_controller);
                        let error = match error {
                            line_reader::BoundedLineError::Io(error) => AgentError::Io(error),
                            line_reader::BoundedLineError::TooLong => {
                                // The retained prefix is one record truncated
                                // mid-serialisation, so its type is recovered
                                // from a bounded leading window, never parsed.
                                let labels = record_labels::prefix_labels(&stdout_partial_line);
                                AgentError::NativeCliFailure {
                                    message: format!(
                                        "CLI stdout line exceeded {ORDINARY_CLI_STDOUT_MAX_LINE_BYTES} bytes: event_type={} item_type={} size_bucket={}",
                                        labels.event_type,
                                        labels.item_type,
                                        record_labels::size_bucket(stdout_partial_line.len()),
                                    ),
                                    disk_probe: crate::error::CliDiskProbe::IfStderrExplicit,
                                }
                            }
                            line_reader::BoundedLineError::InvalidUtf8 {
                                valid_up_to,
                                error_len,
                                line_bytes,
                            } => {
                                let utf8_error = match error_len {
                                    Some(error_len) => format!(
                                        "invalid utf-8 sequence of {error_len} bytes from index {valid_up_to}"
                                    ),
                                    None => format!(
                                        "incomplete utf-8 byte sequence from index {valid_up_to}"
                                    ),
                                };
                                AgentError::NativeCliFailure {
                                    message: format!(
                                        "CLI stdout line is not UTF-8: {utf8_error}; line_bytes={line_bytes}"
                                    ),
                                    disk_probe: crate::error::CliDiskProbe::IfStderrExplicit,
                                }
                            }
                        };

                        if let ControlFlow::Break(error) = exit_state.handle_stdout_ingestion_failure(
                            &mut child,
                            &active_input_controller,
                            &mut termination_runtime,
                            error,
                            termination_deadline.as_mut(),
                        )? {
                            break Err(error);
                        }
                    }
                }
            }
            status = child.wait(), if exit_state.observed.is_none() => {
                match status {
                    Ok(s) => {
                        if matches!(
                            exit_state.record(
                                s,
                                &active_input_controller,
                                &mut termination_runtime,
                            ),
                            CliExitObservation::ExitedAndStdoutClosed
                        ) {
                            break Ok(());
                        }
                    }
                    Err(e) => break Err(AgentError::Io(e)),
                }
            }
            () = &mut termination_deadline, if termination_runtime.has_pending_deadline() && exit_state.observed.is_none() => {
                match exit_state.try_observe(
                    &mut child,
                    &active_input_controller,
                    &mut termination_runtime,
                )? {
                    CliExitObservation::NoNewExit => {}
                    CliExitObservation::ExitedDrainingStdout => continue,
                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                }
                termination_runtime.handle_deadline(termination_deadline.as_mut());
            }
            () = &mut exit_state.drain_deadline, if exit_state.observed.is_some() => {
                log_warn!(
                    LOG_TAG,
                    "Stdout drain deadline reached after {}s, possible orphaned child process",
                    constants::STDOUT_DRAIN_DEADLINE_SECS,
                );
                break Ok(());
            }
            _ = stuck_tool_check.tick(), if exit_state.observed.is_none() => {
                let timeout_secs = runtime.stuck_tool_timeout_secs;
                // Find the oldest network tool that has exceeded the timeout.
                let stuck = stuck_tool_tracker.oldest_expired(timeout_secs);
                if let Some((name, elapsed)) = stuck
                {
                    match exit_state.try_observe(
                        &mut child,
                        &active_input_controller,
                        &mut termination_runtime,
                    )? {
                        CliExitObservation::NoNewExit => {}
                        CliExitObservation::ExitedDrainingStdout => continue,
                        CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                    }
                    let timeout_error = AgentError::Execution(format!(
                        "Tool timeout: {} exceeded {timeout_secs}s without returning a result",
                        name.as_str()
                    ));
                    termination_runtime.begin_control_failure(
                        timeout_error,
                        ControlFailure::StuckTool {
                            name: name.as_str().to_owned(),
                            elapsed,
                        },
                        termination_deadline.as_mut(),
                    );
                }
            }
            heartbeat_result = wait_for_heartbeat(&mut heartbeat_monitor), if heartbeat_monitor.is_some() && exit_state.observed.is_none() => {
                match exit_state.try_observe(
                    &mut child,
                    &active_input_controller,
                    &mut termination_runtime,
                )? {
                    CliExitObservation::NoNewExit => {}
                    CliExitObservation::ExitedDrainingStdout => continue,
                    CliExitObservation::ExitedAndStdoutClosed => break Ok(()),
                }
                match heartbeat_result {
                    Ok(HeartbeatStatus::Failed(failure)) => {
                        // Heartbeat failed — kill process group
                        heartbeat_failure = Some(failure.diagnostic);
                        termination_runtime.begin_control_failure(
                            failure.error,
                            ControlFailure::HeartbeatFailed,
                            termination_deadline.as_mut(),
                        );
                    }
                    Ok(HeartbeatStatus::Stopped) => {
                        // Heartbeat shutdown (should not happen before CLI exits)
                        break Ok(());
                    }
                    Ok(HeartbeatStatus::TaskFailed(message)) => {
                        let error = AgentError::Execution(format!("heartbeat task panicked: {message}"));
                        termination_runtime.begin_control_failure(
                            error,
                            ControlFailure::HeartbeatTaskPanicked,
                            termination_deadline.as_mut(),
                        );
                    }
                    Err(e) => {
                        let error = AgentError::Execution(format!("heartbeat task stopped before reporting status: {e}"));
                        termination_runtime.begin_control_failure(
                            error,
                            ControlFailure::HeartbeatStoppedBeforeStatus,
                            termination_deadline.as_mut(),
                        );
                    }
                }
            }
        }
    };
        Ok(event_result)
    }
    .await;

    if let Some(trigger) = claude_subscription_usage_trigger {
        trigger.cancel_and_cleanup().await;
    }
    let event_result = loop_result?;
    drop(pi_rpc_response_tx);
    drop(pi_rpc_startup_tx);
    active_input_controller.close_terminal();
    let has_control_error = termination_runtime.has_control_error();
    let has_control_termination = has_control_error || pi_user_cancelled;
    let mut active_input_error = None;
    let mut record_writer_error = |error: AgentError| {
        if has_control_termination {
            log_warn!(
                LOG_TAG,
                "CLI stdin writer stopped after control termination: {error}"
            );
        } else {
            active_input_error = Some(error);
        }
    };
    if let Some(handle) = stdin_write_handle.take() {
        if handle.is_finished() {
            match handle.await {
                Ok(Ok(())) => {}
                Ok(Err(error)) => {
                    log_warn!(
                        LOG_TAG,
                        "CLI stdin writer finished after CLI loop with error: {error}"
                    );
                    if active_input_controller.has_activity() {
                        record_writer_error(error);
                    }
                }
                Err(error) => {
                    log_warn!(LOG_TAG, "CLI stdin writer failed after CLI loop: {error}");
                    if active_input_controller.has_activity() {
                        record_writer_error(AgentError::Execution(format!(
                            "CLI stdin writer task failed during active-input quiescence: {error}"
                        )));
                    }
                }
            }
        } else if active_input_controller.has_activity() {
            let mut handle = handle;
            match tokio::time::timeout(
                Duration::from_secs(constants::ACTIVE_INPUT_SINK_QUIESCENCE_TIMEOUT_SECS),
                &mut handle,
            )
            .await
            {
                Ok(Ok(Ok(()))) => {}
                Ok(Ok(Err(error))) => record_writer_error(error),
                Ok(Err(error)) => {
                    record_writer_error(AgentError::Execution(format!(
                        "CLI stdin writer task failed during active-input quiescence: {error}"
                    )));
                }
                Err(_) => {
                    handle.abort();
                    let _ = handle.await;
                    record_writer_error(AgentError::Execution(
                        "CLI stdin writer did not quiesce after terminal close".to_string(),
                    ));
                }
            }
        } else {
            handle.abort();
            let _ = handle.await;
            log_info!(LOG_TAG, "Stopped CLI stdin writer after CLI loop");
        }
    }

    if has_control_termination && active_input_controller.sink_in_flight() {
        active_input_controller.mark_sink_stopped_after_consumer_exit();
    }
    if let Err(error) = active_input_controller
        .finalize_steered_declarations()
        .await
        && active_input_error.is_none()
    {
        if has_control_termination {
            log_warn!(
                LOG_TAG,
                "Active-input cleanup failed after control termination: {error}"
            );
        } else {
            active_input_error = Some(error);
        }
    }

    let event_error = if active_input_error.is_some() {
        active_input_error
    } else if has_control_termination {
        None
    } else {
        event_result.err()
    };
    let last_read_event_at = event_pipeline
        .as_ref()
        .and_then(|pipeline| pipeline.ingestor.last_read_event_at());
    let failure_diagnostic = event_pipeline
        .as_ref()
        .and_then(|pipeline| pipeline.ingestor.failure_diagnostic());

    // On success, boundedly drain accepted events. On any execution or
    // control error, abort unsent delivery rather than stalling on retries.
    let delivery_report = match event_pipeline {
        Some(pipeline) if event_error.is_none() && !has_control_error => {
            pipeline.delivery.finish().await?
        }
        Some(pipeline) => pipeline.delivery.abort().await,
        None => EventDeliveryReport {
            last_acknowledged_sequence: None,
            diagnostic: None,
        },
    };
    let ObservedChildExit {
        status,
        observed_at,
    } = match exit_state.observed {
        Some(exit) => exit,
        None => {
            let status = child.wait().await?;
            ObservedChildExit {
                status,
                observed_at: Instant::now(),
            }
        }
    };
    if let Some(last_read_event_at) = last_read_event_at {
        record_sandbox_op(
            "last_read_event_to_cli_exit",
            observed_at
                .checked_duration_since(last_read_event_at)
                .unwrap_or(Duration::ZERO),
            true,
            None,
        );
    }
    let (mut exit_code, cli_observed_exit) = cli_exit_summary_from_status(&status);
    let result_failed =
        jsonl_result.is_some_and(|result| result.status == JsonlResultStatus::Error);
    if pi_execution && result_failed {
        exit_code = 1;
    }

    // Apply the same drain deadline to stderr — orphaned child processes
    // may hold the stderr fd open just like stdout.
    let stderr_timeout =
        tokio::time::sleep(Duration::from_secs(constants::STDOUT_DRAIN_DEADLINE_SECS));
    tokio::pin!(stderr_timeout);
    let stderr_lines = tokio::select! {
        result = &mut stderr_handle => match result {
            Ok(lines) => lines,
            Err(e) => {
                log_warn!(LOG_TAG, "stderr collector panicked: {e}");
                Vec::new()
            }
        },
        () = &mut stderr_timeout => {
            log_warn!(
                LOG_TAG,
                "stderr drain timeout, possible orphaned child process"
            );
            stderr_handle.abort();
            let _ = stderr_handle.await;
            Vec::new()
        },
    };
    let (mut control_error, mut cli_termination) = termination_runtime.finish(exit_code);
    if pi_user_cancelled {
        control_error = Some(AgentError::Execution("Run cancelled by user".to_string()));
        cli_termination = Some(CliTerminationDiagnostic::new(
            guest_contracts::diagnostics::CliTerminationReason::UserCancellation,
        ));
    }

    if let Some(mut err) = event_error {
        err.apply_stderr_disk_evidence(&stderr_lines);
        return Err(err);
    }

    // A successful task notification can make Claude exit zero after a
    // failed user command. Keep the observed process exit in diagnostics.
    if exit_code == 0 && result_failed && control_error.is_none() {
        exit_code = 1;
    }
    Ok(CliExecutionResult {
        exit_code,
        cli_observed_exit,
        stderr_lines,
        last_event_sequence: delivery_report.last_acknowledged_sequence,
        event_delivery: delivery_report.diagnostic,
        heartbeat: heartbeat_failure,
        jsonl_result,
        post_result_cleanup_jsonl_result,
        failure_diagnostic,
        control_error,
        cli_termination,
        disk_full_signal: pi_rpc_projection
            .is_some_and(|projection| projection.settled_disk_full_signal),
    })
}

pub(crate) fn cli_exit_summary_from_status(
    status: &ExitStatus,
) -> (i32, Option<CliObservedExitDiagnostic>) {
    if let Some(code) = status.code() {
        return (code, Some(CliObservedExitDiagnostic::from_exit_code(code)));
    }

    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(sig) = status.signal() {
            log_warn!(LOG_TAG, "Process killed by signal {sig}");
            let observed_exit = CliObservedExitDiagnostic::from_signal(sig);
            return (observed_exit.mapped_exit_code, Some(observed_exit));
        }
    }

    (1, None)
}

struct ObservedChildExit {
    status: ExitStatus,
    observed_at: Instant,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CliExitObservation {
    NoNewExit,
    ExitedDrainingStdout,
    ExitedAndStdoutClosed,
}

struct CliExitState<'a> {
    observed: Option<ObservedChildExit>,
    stdout_closed: bool,
    drain_deadline: Pin<&'a mut Sleep>,
}

impl<'a> CliExitState<'a> {
    fn new(drain_deadline: Pin<&'a mut Sleep>) -> Self {
        Self {
            observed: None,
            stdout_closed: false,
            drain_deadline,
        }
    }

    fn mark_stdout_closed(&mut self, active_input_controller: &ActiveInputController) {
        self.stdout_closed = true;
        active_input_controller.close_terminal();
    }

    fn try_observe(
        &mut self,
        child: &mut tokio::process::Child,
        active_input_controller: &ActiveInputController,
        termination_runtime: &mut CliTerminationRuntime,
    ) -> Result<CliExitObservation, AgentError> {
        if self.observed.is_some() {
            return Ok(CliExitObservation::NoNewExit);
        }

        let Some(status) = child.try_wait().map_err(AgentError::Io)? else {
            return Ok(CliExitObservation::NoNewExit);
        };

        Ok(self.record(status, active_input_controller, termination_runtime))
    }

    // A probe error propagates out of execution. A break goes through loop teardown.
    fn handle_stdout_ingestion_failure(
        &mut self,
        child: &mut tokio::process::Child,
        active_input_controller: &ActiveInputController,
        termination_runtime: &mut CliTerminationRuntime,
        error: AgentError,
        termination_deadline: Pin<&mut Sleep>,
    ) -> Result<ControlFlow<AgentError>, AgentError> {
        self.try_observe(child, active_input_controller, termination_runtime)?;
        if self.observed.is_some() {
            return Ok(ControlFlow::Break(error));
        }

        let error_log = error.to_string();
        termination_runtime.begin_control_failure(
            error,
            ControlFailure::StdoutIngestionFailed { error: error_log },
            termination_deadline,
        );
        Ok(ControlFlow::Continue(()))
    }

    fn record(
        &mut self,
        status: ExitStatus,
        active_input_controller: &ActiveInputController,
        termination_runtime: &mut CliTerminationRuntime,
    ) -> CliExitObservation {
        debug_assert!(self.observed.is_none(), "CLI exit recorded more than once");
        let observed_at = Instant::now();
        log_info!(
            LOG_TAG,
            "CLI process exited (status: {status}), draining stdout"
        );
        self.observed = Some(ObservedChildExit {
            status,
            observed_at,
        });
        active_input_controller.close_terminal();
        // CLI exited on its own (possibly in response to our SIGTERM). Park the
        // termination FSM so it can't re-arm on late result/control events while
        // stdout is draining.
        termination_runtime.mark_child_exited();
        if self.stdout_closed {
            return CliExitObservation::ExitedAndStdoutClosed;
        }

        self.drain_deadline.as_mut().reset(
            tokio::time::Instant::now()
                + Duration::from_secs(constants::STDOUT_DRAIN_DEADLINE_SECS),
        );
        CliExitObservation::ExitedDrainingStdout
    }
}

fn set_cli_current_dir(cmd: &mut tokio::process::Command, path: &str) -> Result<(), AgentError> {
    let path = Path::new(path);
    let metadata = std::fs::metadata(path).map_err(|e| {
        AgentError::Execution(format!(
            "canonical working directory unavailable before CLI spawn: {}: {e}",
            path.display()
        ))
    })?;
    if !metadata.is_dir() {
        return Err(AgentError::Execution(format!(
            "canonical working directory is not a directory before CLI spawn: {}",
            path.display()
        )));
    }
    cmd.current_dir(path);
    Ok(())
}

fn select_failure_diagnostic(
    existing: Option<&CliFailureDiagnostic>,
    candidate: CliFailureDiagnostic,
) -> Option<CliFailureDiagnostic> {
    if candidate.source != FailureDetailSource::CodexJsonl {
        return Some(candidate);
    }

    match existing {
        None => Some(candidate),
        Some(existing) => {
            if has_specific_failure_message(&candidate) {
                return Some(with_carried_failure_reason(Some(existing), candidate));
            }
            if candidate.failure_reason.is_some() {
                let mut selected = existing.clone();
                selected.failure_reason = candidate.failure_reason;
                selected.codex_failure = candidate.codex_failure;
                return Some(selected);
            }
            if existing.source == FailureDetailSource::CodexJsonl
                && !has_specific_failure_diagnostic(existing)
            {
                return Some(candidate);
            }
            None
        }
    }
}

fn has_specific_failure_diagnostic(diagnostic: &CliFailureDiagnostic) -> bool {
    diagnostic.failure_reason.is_some()
        || diagnostic.codex_failure.is_some_and(|evidence| {
            evidence.reported_stage.is_some()
                || evidence.http_status.is_some()
                || evidence.native_kind.is_some_and(|kind| {
                    kind != guest_contracts::codex_failure::CodexNativeFailureKind::Other
                })
        })
        || has_specific_failure_message(diagnostic)
}

fn has_specific_failure_message(diagnostic: &CliFailureDiagnostic) -> bool {
    !failure_patterns::is_generic_codex_failure_diagnostic(&diagnostic.message)
}

fn with_carried_failure_reason(
    existing: Option<&CliFailureDiagnostic>,
    mut candidate: CliFailureDiagnostic,
) -> CliFailureDiagnostic {
    if candidate.failure_reason.is_none() {
        candidate.failure_reason = existing.and_then(|diagnostic| diagnostic.failure_reason);
    }
    candidate
}

#[cfg(test)]
mod tests;
