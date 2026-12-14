//! Translate Antigravity ACP notifications and prompt results into the Guest
//! message/event contract.

use std::collections::HashMap;

use guest_contracts::diagnostics::{FailureDetailSource, FailureReason};
use guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES;
use serde_json::{Map, Value, json};

use crate::cli::CliFailureDiagnostic;
use crate::cli::session_output::{AssistantTextStream, SessionOutputSender};
use crate::error::AgentError;
use crate::failure_diagnostics::{is_explicit_disk_full_message, stderr_reports_disk_full};

use super::acp::{AcpNotification, JsonRpcError};

const MAX_TOOL_CALLS: usize = 65_536;
const QUOTA_NOTICE_PREFIX: &str = "Individual quota reached. Please upgrade your subscription to increase your limits. Resets in ";
const MODEL_QUOTA_EXHAUSTED_PREFIX: &str = "You have exhausted your quota on this model.";
const FIVE_HOUR_LIMIT_PREFIX: &str = "5-hour usage limit reached";
const FIVE_HOUR_THIRD_PARTY_LIMIT_PREFIX: &str = "5-hour third-party usage limit reached";
const USAGE_LIMIT_REACHED_PREFIX: &str = "Usage limit reached";
const AI_CREDITS_LOW_NOTICE: &str = "Your AI credits balance is too low to continue.";
const PREPAID_BALANCE_INSUFFICIENT_NOTICE: &str =
    "Your organization's prepaid balance is insufficient. Contact your administrator to add funds.";
const HIGH_TRAFFIC_PREFIX: &str =
    "Our servers are experiencing high traffic right now, please try again in a minute.";
const REQUEST_FAILED_CODE_PREFIX: &str = "request failed (code ";
const STANDALONE_WARNING_PREFIX: &str = "⚠ ";
const USAGE_LIMIT_MESSAGE: &str = "Google reported an Antigravity usage limit";
const RATE_LIMITED_MESSAGE: &str = "Google rate-limited Antigravity";
const INSUFFICIENT_CREDITS_MESSAGE: &str = "Google reported insufficient Antigravity credits";
const TERMINAL_NOTICE_START: &str = "\n⚠ ";
const EXECUTOR_ERROR_PREFIX: &str = "agent executor error: ";
const EXECUTION_ERROR_MESSAGE: &str = "Antigravity reported an execution error";
const AUTHENTICATION_ERROR_MESSAGE: &str = "Antigravity requires a signed-in Google account";
const AUTH_EXPIRED_PREFIX_LOWER: &str = "authentication expired";
const VERIFICATION_REQUIRED_NOTICE: &str = "Verification Required";
const OVERLOADED_ERROR_MESSAGE: &str = "Antigravity's model provider is overloaded";
const BAD_REQUEST_ERROR_MESSAGE: &str = "Antigravity's model provider rejected the request";
const PRE_INVOCATION_HOOK_STOP_PREFIX: &str = "A pre-invocation hook stopped the run:";
const OUTPUT_RETRIES_EXHAUSTED_PREFIX: &str = "Output retries exhausted after ";
const GENERATION_ERROR_NOTICE_PREFIX: &str =
    "A response attempt was discarded due to a generation error";
const UNSPECIFIED_STOP_REASON_NOTICE_PREFIX: &str =
    "A response attempt was discarded due to an unspecified provider stop reason";
const MAX_FAILED_TO_ACTION_BYTES: usize = 64;
const EXECUTOR_WRAPPER_PREFIXES: &[&str] = &[
    EXECUTOR_ERROR_PREFIX,
    "building toolbox: ",
    "generating and executing: ",
    "pre-invocation hook: ",
];
const EXECUTOR_LEAF_PREFIXES: &[&str] = &[
    "A response attempt was discarded ",
    "A response attempt was blocked ",
];
const GRPC_HTTP_STATUS_NAMES: &[&str] = &[
    "CANCELLED",
    "UNKNOWN",
    "INVALID_ARGUMENT",
    "DEADLINE_EXCEEDED",
    "NOT_FOUND",
    "ALREADY_EXISTS",
    "PERMISSION_DENIED",
    "RESOURCE_EXHAUSTED",
    "FAILED_PRECONDITION",
    "ABORTED",
    "OUT_OF_RANGE",
    "UNIMPLEMENTED",
    "INTERNAL",
    "UNAVAILABLE",
    "DATA_LOSS",
    "UNAUTHENTICATED",
    "OVERLOADED",
];

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(super) struct UsageTotals {
    pub(super) input_tokens: u64,
    pub(super) output_tokens: u64,
    pub(super) thinking_tokens: u64,
    pub(super) cache_read_tokens: u64,
    pub(super) total_tokens: u64,
    pub(super) has_any: bool,
}

impl UsageTotals {
    pub(super) fn accumulate(&mut self, usage: &Value) {
        let Some(obj) = usage.as_object() else {
            return;
        };
        let mut observed = false;
        if let Some(v) = obj.get("inputTokens").and_then(Value::as_u64) {
            self.input_tokens = self.input_tokens.saturating_add(v);
            observed = true;
        }
        if let Some(v) = obj.get("outputTokens").and_then(Value::as_u64) {
            self.output_tokens = self.output_tokens.saturating_add(v);
            observed = true;
        }
        if let Some(v) = obj.get("thoughtTokens").and_then(Value::as_u64) {
            self.thinking_tokens = self.thinking_tokens.saturating_add(v);
            observed = true;
        }
        if let Some(v) = obj.get("cachedReadTokens").and_then(Value::as_u64) {
            self.cache_read_tokens = self.cache_read_tokens.saturating_add(v);
            observed = true;
        }
        if let Some(v) = obj.get("totalTokens").and_then(Value::as_u64) {
            self.total_tokens = self.total_tokens.saturating_add(v);
            observed = true;
        }
        if observed {
            self.has_any = true;
        }
    }

    pub(super) fn to_json(&self) -> Option<Value> {
        if !self.has_any {
            return None;
        }
        Some(json!({
            "input_tokens": self.input_tokens,
            "output_tokens": self.output_tokens,
            "thinking_tokens": self.thinking_tokens,
            "cache_read_tokens": self.cache_read_tokens,
            "total_tokens": self.total_tokens,
        }))
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum PromptFailure {
    Reported(Option<FailureReason>, &'static str),
    Opaque { disk_full: bool },
}

impl PromptFailure {
    pub(super) fn details(self) -> (Option<FailureReason>, &'static str) {
        match self {
            Self::Reported(reason, message) => (reason, message),
            Self::Opaque { .. } => (None, EXECUTION_ERROR_MESSAGE),
        }
    }

    fn from_pair((reason, message): (Option<FailureReason>, &'static str)) -> Self {
        Self::Reported(reason, message)
    }

    pub(super) fn disk_full_signal(self, stderr: &[String]) -> bool {
        match self {
            Self::Reported(..) => false,
            Self::Opaque { disk_full } => disk_full || stderr_reports_disk_full(stderr),
        }
    }

    pub(super) fn disk_probe_policy(self) -> crate::error::CliDiskProbe {
        use crate::error::CliDiskProbe;
        match self {
            Self::Reported(..) => CliDiskProbe::Never,
            Self::Opaque { disk_full: true } => CliDiskProbe::Always,
            Self::Opaque { disk_full: false } => CliDiskProbe::IfStderrExplicit,
        }
    }
}

pub(super) fn rpc_disk_probe_policy(error: &JsonRpcError) -> crate::error::CliDiskProbe {
    classify_rpc_error(error).disk_probe_policy()
}

pub(super) struct LatchedOrphanedNotice {
    pub(super) events: Vec<Value>,
    pub(super) failure: PromptFailure,
}

pub(super) struct ProjectedNotification {
    pub(super) events: Vec<Value>,
    /// True when the notification carries active non-error turn progress for
    /// the current prompt (reasoning/thought chunks, visible assistant text
    /// appended outside candidate error notices, or non-duplicate activity on
    /// a tool call started in the current prompt). Async session metadata and
    /// updates for tool calls inherited from already-settled prompts stay false.
    pub(super) turn_progress: bool,
    /// True when a non-empty `agent_message_chunk` delta leaves a complete,
    /// recognized terminal prompt notice buffered in the projector.
    pub(super) notice_text_appended: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ToolState {
    /// Observed via non-terminal `tool_call_update` before `tool_use` emission.
    PendingUse { started_at_prompt: u64 },
    /// `tool_use` emitted; awaiting a terminal status to emit `tool_result`.
    Active { started_at_prompt: u64 },
    /// Both `tool_use` and `tool_result` emitted.
    Completed,
}

impl ToolState {
    fn started_at_prompt(self) -> Option<u64> {
        match self {
            Self::PendingUse { started_at_prompt } | Self::Active { started_at_prompt } => {
                Some(started_at_prompt)
            }
            Self::Completed => None,
        }
    }
}

struct ActiveText {
    text: String,
    preview: Option<AssistantTextStream>,
    standalone_notice_disarmed: bool,
}

pub(super) struct EventProjector<'a> {
    model: &'a str,
    session_id: Option<String>,
    output: Option<SessionOutputSender>,
    active_text: Option<ActiveText>,
    next_message_seq: u64,
    tools: HashMap<String, ToolState>,
    last_text: String,
    /// Trailing candidate `"\n⚠ ..."` prompt error held back from live preview
    /// and durable text while waiting to see whether it ends the turn.
    pending_notice: String,
    /// Selected terminal RPC failure, or a prompt failure latched from a settled `"\n⚠ ..."` prompt error
    /// or a flushed standalone `"⚠ ..."` quota/credit notice, cleared only when
    /// subsequent non-error progress or a non-error settled reply proves the
    /// session recovered.
    settled_prompt_failure: Option<PromptFailure>,
    usage: UsageTotals,
    completed_prompts: u64,
    pub(super) context: Option<crate::cli::live_context::AcpContext>,
}

impl<'a> EventProjector<'a> {
    pub(super) fn new(model: &'a str, output: Option<SessionOutputSender>) -> Self {
        Self {
            model,
            session_id: None,
            output,
            active_text: None,
            next_message_seq: 0,
            tools: HashMap::new(),
            last_text: String::new(),
            pending_notice: String::new(),
            settled_prompt_failure: None,
            usage: UsageTotals::default(),
            completed_prompts: 0,
            context: None,
        }
    }

    pub(super) fn begin_session(&mut self, session_id: String) -> Value {
        self.session_id = Some(session_id.clone());
        json!({
            "type": "system",
            "subtype": "init",
            "session_id": session_id,
            "model": self.model,
        })
    }

    pub(super) fn project_notification(
        &mut self,
        notification: &AcpNotification,
    ) -> Result<Vec<Value>, AgentError> {
        self.project_notification_with_progress(notification)
            .map(|projected| projected.events)
    }

    pub(super) fn project_notification_with_progress(
        &mut self,
        notification: &AcpNotification,
    ) -> Result<ProjectedNotification, AgentError> {
        if notification.method != "session/update" {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
                notice_text_appended: false,
            });
        }
        let Some(params) = notification.params.as_ref().and_then(Value::as_object) else {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
                notice_text_appended: false,
            });
        };
        if let Some(expected) = self.session_id.as_deref()
            && let Some(actual) = params.get("sessionId").and_then(Value::as_str)
            && actual != expected
        {
            return Err(AgentError::Execution(
                "Antigravity changed sessions during the Run".into(),
            ));
        }
        let Some(update) = params.get("update").and_then(Value::as_object) else {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
                notice_text_appended: false,
            });
        };
        let Some(kind) = update.get("sessionUpdate").and_then(Value::as_str) else {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
                notice_text_appended: false,
            });
        };

        let projected = match kind {
            "agent_message_chunk" => {
                let before_len = self.active_text.as_ref().map_or(0, |a| a.text.len());
                let mut non_empty_delta = false;
                if let Some(delta) = extract_text_chunk(update) {
                    non_empty_delta = !delta.is_empty();
                    self.project_text_delta(delta)?;
                }
                let turn_progress = self.active_text.as_ref().is_some_and(|active| {
                    active.text.len() > before_len && !is_standalone_notice_candidate(&active.text)
                });
                let notice_text_appended = non_empty_delta && self.has_pending_terminal_notice();
                ProjectedNotification {
                    events: Vec::new(),
                    turn_progress,
                    notice_text_appended,
                }
            }
            "agent_thought_chunk" => {
                let turn_progress =
                    extract_text_chunk(update).is_some_and(|text| !text.trim().is_empty());
                if turn_progress {
                    self.release_pending_notice();
                }
                ProjectedNotification {
                    events: Vec::new(),
                    turn_progress,
                    notice_text_appended: false,
                }
            }
            "tool_call" => {
                let (events, turn_progress) = self.handle_tool_call(update)?;
                ProjectedNotification {
                    events,
                    turn_progress,
                    notice_text_appended: false,
                }
            }
            "tool_call_update" => {
                let (events, turn_progress) = self.handle_tool_call_update(update)?;
                ProjectedNotification {
                    events,
                    turn_progress,
                    notice_text_appended: false,
                }
            }
            _ => ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
                notice_text_appended: false,
            },
        };
        if let Some(context) = &mut self.context {
            context.observe(kind, update, &projected.events);
        }
        if projected.turn_progress {
            self.clear_terminal_prompt_failure();
        }
        Ok(projected)
    }

    pub(super) fn record_prompt_response(&mut self, result: &Value) -> Vec<Value> {
        let stop_reason = result.get("stopReason").and_then(Value::as_str);
        let mut settled_with_terminal_notice = false;
        let pending = std::mem::take(&mut self.pending_notice);
        if !pending.is_empty() {
            if stop_reason == Some("end_turn")
                && let Some(detail) = terminal_notice_detail(&pending)
            {
                self.settled_prompt_failure
                    .get_or_insert_with(|| classify_executor_error(detail));
                settled_with_terminal_notice = true;
            } else if stop_reason == Some("cancelled") && pending.starts_with("\n⚠") {
                // Drop complete or truncated error notices racing with cancellation
                // while preserving ordinary trailing `\n` prose.
            } else {
                self.append_text_delta(&pending);
            }
        }
        let mut events = Vec::new();
        if let Some((text_event, non_error_prose)) = self.flush_active_text_with_status() {
            if stop_reason == Some("end_turn") && !settled_with_terminal_notice && non_error_prose {
                self.settled_prompt_failure = None;
            }
            events.push(text_event);
        }
        if let Some(usage) = result.get("usage") {
            self.usage.accumulate(usage);
        }
        self.completed_prompts = self.completed_prompts.saturating_add(1);
        events
    }

    pub(super) fn has_terminal_prompt_failure(&self) -> bool {
        self.settled_prompt_failure.is_some()
    }

    pub(super) fn settled_disk_full_signal(&self, stderr: &[String]) -> bool {
        self.settled_prompt_failure
            .is_some_and(|failure| failure.disk_full_signal(stderr))
    }

    pub(super) fn has_pending_notice_candidate(&self) -> bool {
        self.pending_notice.starts_with("\n⚠") || self.has_standalone_quota_or_credit_notice()
    }

    /// Recognize a complete notice without classifying it before the prompt settles.
    pub(super) fn has_pending_terminal_notice(&self) -> bool {
        terminal_notice_detail(&self.pending_notice).is_some()
            || self.has_standalone_quota_or_credit_notice()
    }

    fn has_standalone_quota_or_credit_notice(&self) -> bool {
        (self.pending_notice.is_empty() || self.pending_notice == "\n")
            && self.active_text.as_ref().is_some_and(|active| {
                !active.standalone_notice_disarmed
                    && standalone_quota_or_credit_failure(&active.text).is_some()
            })
    }

    /// Latch a buffered complete terminal notice when an orphaned steered
    /// `session/prompt` did not receive its JSON-RPC response, dropping raw
    /// `"\n⚠ ..."` notice text while flushing any safe preceding prose (or a
    /// standalone quota/credit notice) and preserving any earlier unrecovered
    /// prompt failure.
    pub(super) fn latch_orphaned_terminal_notice(&mut self) -> Option<LatchedOrphanedNotice> {
        if let Some(detail) = terminal_notice_detail(&self.pending_notice) {
            let failure = *self
                .settled_prompt_failure
                .get_or_insert_with(|| classify_executor_error(detail));
            self.pending_notice.clear();
            let events = self.flush_active_text().into_iter().collect();
            return Some(LatchedOrphanedNotice { events, failure });
        }
        if self.has_standalone_quota_or_credit_notice() {
            self.release_pending_notice();
            let events = self.flush_active_text().into_iter().collect();
            let failure = self.settled_prompt_failure?;
            return Some(LatchedOrphanedNotice { events, failure });
        }
        None
    }

    fn clear_terminal_prompt_failure(&mut self) {
        self.settled_prompt_failure = None;
        if let Some(active) = self.active_text.as_mut() {
            active.standalone_notice_disarmed = true;
        }
    }

    /// Finish after every prompt settled, accounting for failures that ACP
    /// reports as assistant text followed by a normal prompt response.
    pub(super) fn finish_settled(&mut self) -> (Vec<Value>, Option<CliFailureDiagnostic>) {
        self.release_pending_notice();
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        if let Some(failure) = self.settled_prompt_failure {
            let (reason, message) = failure.details();
            let (result, diagnostic) = self.error_result(reason, message);
            events.push(result);
            return (events, Some(diagnostic));
        }
        let mut fields = Map::from_iter([
            ("type".into(), json!("result")),
            ("subtype".into(), json!("success")),
            ("is_error".into(), json!(false)),
            ("result".into(), json!(self.last_text)),
            ("num_turns".into(), json!(self.completed_prompts)),
            ("session_id".into(), json!(self.session_id)),
        ]);
        if let Some(usage) = self.usage.to_json() {
            fields.insert("usage".into(), usage);
        }
        events.push(Value::Object(fields));
        (events, None)
    }

    /// Flush safe partial assistant text after a prompt JSON-RPC error, cancel
    /// timeout, or unexpected transport disconnect, dropping any complete or
    /// truncated `"\n⚠ ..."` terminal notice so raw provider details do not leak.
    pub(super) fn flush_after_rpc_error(&mut self) -> Vec<Value> {
        if self.pending_notice.starts_with("\n⚠") {
            self.pending_notice.clear();
        } else {
            self.release_pending_notice();
        }
        self.flush_active_text().into_iter().collect()
    }

    pub(super) fn finish_failure(
        &mut self,
        failure: PromptFailure,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        let mut events = self.flush_after_rpc_error();
        self.settled_prompt_failure = Some(failure);
        let (reason, message) = failure.details();
        let (result, diagnostic) = self.error_result(reason, message);
        events.push(result);
        (events, diagnostic)
    }

    pub(super) fn finish_rpc_error(
        &mut self,
        error: &JsonRpcError,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        self.finish_failure(classify_rpc_error(error))
    }

    fn error_result(
        &self,
        reason: Option<FailureReason>,
        safe_message: &'static str,
    ) -> (Value, CliFailureDiagnostic) {
        let mut fields = Map::from_iter([
            ("type".into(), json!("result")),
            ("subtype".into(), json!("error")),
            ("is_error".into(), json!(true)),
            ("result".into(), json!(safe_message)),
            ("num_turns".into(), json!(self.completed_prompts)),
            ("session_id".into(), json!(self.session_id)),
        ]);
        if let Some(reason) = reason {
            fields.insert("failureReason".into(), json!(reason));
        }
        if let Some(usage) = self.usage.to_json() {
            fields.insert("usage".into(), usage);
        }
        let diagnostic = CliFailureDiagnostic {
            message: safe_message.to_string(),
            source: FailureDetailSource::AntigravityResult,
            failure_reason: reason,
            codex_failure: None,
        };
        (Value::Object(fields), diagnostic)
    }

    fn flush_active_text(&mut self) -> Option<Value> {
        self.flush_active_text_with_status()
            .map(|(event, _non_error_prose)| event)
    }

    fn flush_active_text_with_status(&mut self) -> Option<(Value, bool)> {
        let active = self.active_text.take()?;
        if active.text.is_empty() {
            return None;
        }
        let non_error_prose = if !active.standalone_notice_disarmed
            && let Some(failure) = standalone_quota_or_credit_failure(&active.text)
        {
            self.settled_prompt_failure
                .get_or_insert_with(|| PromptFailure::from_pair(failure));
            false
        } else {
            !active.text.trim().is_empty()
        };
        self.last_text = active.text.clone();
        let mut event = self.assistant_event(json!({"type": "text", "text": active.text}));
        if let (Some(preview), Some(fields)) = (active.preview, event.as_object_mut()) {
            fields.insert(
                "runEventId".into(),
                json!(format!("{}:0", preview.finish())),
            );
        }
        Some((event, non_error_prose))
    }

    fn project_text_delta(&mut self, delta: &str) -> Result<(), AgentError> {
        if delta.is_empty() {
            return Ok(());
        }
        let current_len = self
            .active_text
            .as_ref()
            .map_or(0, |a| a.text.len())
            .saturating_add(self.pending_notice.len());
        if current_len.saturating_add(delta.len()) > ORDINARY_CLI_STDOUT_MAX_LINE_BYTES {
            return Err(AgentError::Execution(
                "Antigravity response exceeded the guest message limit".into(),
            ));
        }
        if self.pending_notice.is_empty() && !delta.contains('\n') {
            self.append_text_delta(delta);
            return Ok(());
        }
        let mut buf = std::mem::take(&mut self.pending_notice);
        buf.push_str(delta);
        if let Some(split_at) = find_potential_terminal_notice_start(&buf)
            && let Some((prefix, pending)) = buf.split_at_checked(split_at)
        {
            if !prefix.is_empty() {
                self.append_text_delta(prefix);
            }
            self.pending_notice = pending.to_owned();
        } else {
            self.append_text_delta(&buf);
        }
        Ok(())
    }

    fn release_pending_notice(&mut self) {
        if !self.pending_notice.is_empty() {
            let notice = std::mem::take(&mut self.pending_notice);
            self.append_text_delta(&notice);
        }
    }

    fn append_text_delta(&mut self, delta: &str) {
        let active = self.active_text.get_or_insert_with(|| ActiveText {
            text: String::new(),
            preview: self.output.clone().map(AssistantTextStream::new),
            standalone_notice_disarmed: false,
        });
        active.text.push_str(delta);
        if let Some(preview) = active.preview.as_mut() {
            preview.push(0, delta);
        }
    }

    fn flush_text_before_tool(&mut self, turn_progress: bool) -> Option<Value> {
        if turn_progress {
            self.release_pending_notice();
        } else if !self.pending_notice.is_empty() || self.has_standalone_quota_or_credit_notice() {
            // Duplicate and earlier-prompt tools can interrupt a split notice
            // even just after its leading newline. Keep the text block intact.
            return None;
        }
        self.flush_active_text()
    }

    fn handle_tool_call(
        &mut self,
        update: &Map<String, Value>,
    ) -> Result<(Vec<Value>, bool), AgentError> {
        let Some(tool_call_id) = update.get("toolCallId").and_then(Value::as_str) else {
            return Err(AgentError::Execution(
                "Missing Antigravity toolCallId".into(),
            ));
        };
        let status = update.get("status").and_then(Value::as_str);
        let terminal = is_terminal_tool_status(status);
        let existing = self.tools.get(tool_call_id).copied();
        let duplicate = matches!(existing, Some(ToolState::Completed))
            || (!terminal && matches!(existing, Some(ToolState::Active { .. })));
        let started_at_prompt = existing
            .and_then(ToolState::started_at_prompt)
            .unwrap_or(self.completed_prompts);
        let inherited = started_at_prompt < self.completed_prompts;
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_text_before_tool(!duplicate && !inherited) {
            events.push(text_event);
        }
        if duplicate {
            return Ok((events, false));
        }
        // Fast tools can finish before ACP observes an in-progress snapshot, so
        // agy emits their first and only notification as a terminal `tool_call`.
        if !matches!(existing, Some(ToolState::Active { .. })) {
            events.push(self.project_new_tool_use(tool_call_id, existing.is_some(), update)?);
        }
        if terminal {
            self.set_tool_state(tool_call_id, ToolState::Completed)?;
            events.push(project_tool_result(tool_call_id, status, update));
        } else {
            self.set_tool_state(tool_call_id, ToolState::Active { started_at_prompt })?;
        }
        Ok((events, !inherited))
    }

    fn handle_tool_call_update(
        &mut self,
        update: &Map<String, Value>,
    ) -> Result<(Vec<Value>, bool), AgentError> {
        let Some(tool_call_id) = update.get("toolCallId").and_then(Value::as_str) else {
            return Err(AgentError::Execution(
                "Missing Antigravity toolCallId".into(),
            ));
        };
        let existing = self.tools.get(tool_call_id).copied();
        if matches!(existing, Some(ToolState::Completed)) {
            return Ok((Vec::new(), false));
        }
        let started_at_prompt = existing
            .and_then(ToolState::started_at_prompt)
            .unwrap_or(self.completed_prompts);
        let inherited = started_at_prompt < self.completed_prompts;
        let status = update.get("status").and_then(Value::as_str);
        if !is_terminal_tool_status(status) {
            if !inherited {
                self.release_pending_notice();
            }
            if existing.is_none() {
                self.set_tool_state(tool_call_id, ToolState::PendingUse { started_at_prompt })?;
            }
            return Ok((Vec::new(), !inherited));
        }

        let mut events = Vec::new();
        if !matches!(existing, Some(ToolState::Active { .. })) {
            if let Some(text_event) = self.flush_text_before_tool(!inherited) {
                events.push(text_event);
            }
            events.push(self.project_new_tool_use(tool_call_id, existing.is_some(), update)?);
        } else if !inherited {
            self.release_pending_notice();
        }
        self.set_tool_state(tool_call_id, ToolState::Completed)?;
        events.push(project_tool_result(tool_call_id, status, update));
        Ok((events, !inherited))
    }

    fn set_tool_state(&mut self, tool_call_id: &str, state: ToolState) -> Result<(), AgentError> {
        if let Some(existing) = self.tools.get_mut(tool_call_id) {
            *existing = state;
            return Ok(());
        }
        if self.tools.len() >= MAX_TOOL_CALLS {
            return Err(AgentError::Execution(
                "Antigravity tool call count exceeded the guest limit".into(),
            ));
        }
        self.tools.insert(tool_call_id.to_owned(), state);
        Ok(())
    }

    fn project_new_tool_use(
        &mut self,
        tool_call_id: &str,
        already_tracked: bool,
        update: &Map<String, Value>,
    ) -> Result<Value, AgentError> {
        if !already_tracked && self.tools.len() >= MAX_TOOL_CALLS {
            return Err(AgentError::Execution(
                "Antigravity tool call count exceeded the guest limit".into(),
            ));
        }
        let name = update
            .get("name")
            .and_then(Value::as_str)
            .ok_or_else(|| AgentError::Execution("Missing Antigravity tool name".into()))?;
        let input = update
            .get("rawInput")
            .or_else(|| update.get("args"))
            .cloned()
            .unwrap_or_else(|| json!({}));
        Ok(self.assistant_event(json!({
            "type": "tool_use",
            "id": tool_call_id,
            "name": name,
            "input": input,
        })))
    }

    fn assistant_event(&mut self, content: Value) -> Value {
        let seq = self.next_message_seq;
        self.next_message_seq = self.next_message_seq.saturating_add(1);
        json!({
            "type": "assistant",
            "message": {
                "id": format!("agy-{}-{seq}", self.session_id.as_deref().unwrap_or_default()),
                "role": "assistant",
                "model": self.model,
                "content": [content],
            }
        })
    }
}

fn extract_text_chunk(update: &Map<String, Value>) -> Option<&str> {
    let content = update.get("content")?.as_object()?;
    if content.get("type").and_then(Value::as_str) != Some("text") {
        return None;
    }
    content.get("text").and_then(Value::as_str)
}

fn is_terminal_tool_status(status: Option<&str>) -> bool {
    matches!(status, Some("completed" | "failed"))
}

fn project_tool_result(
    tool_call_id: &str,
    status: Option<&str>,
    update: &Map<String, Value>,
) -> Value {
    let is_error = status == Some("failed")
        || update
            .get("rawOutput")
            .and_then(|raw| raw.get("exit_code"))
            .and_then(Value::as_i64)
            .is_some_and(|code| code != 0);
    let content = extract_tool_output(update, is_error);
    json!({
        "type": "user",
        "message": {
            "role": "user",
            "content": [{
                "type": "tool_result",
                "tool_use_id": tool_call_id,
                "content": content,
                "is_error": is_error,
            }]
        }
    })
}

fn extract_tool_output(update: &Map<String, Value>, is_error: bool) -> String {
    if let Some(raw) = update.get("rawOutput") {
        if let Some(output) = raw.get("output").and_then(Value::as_str) {
            return output.to_owned();
        }
        if let Some(error_msg) = raw.get("error").and_then(Value::as_str) {
            return error_msg.to_owned();
        }
    }
    if let Some(items) = update.get("content").and_then(Value::as_array) {
        let mut combined = String::new();
        for item in items {
            if let Some(text) = item
                .pointer("/content/text")
                .and_then(Value::as_str)
                .or_else(|| item.get("text").and_then(Value::as_str))
            {
                combined.push_str(text);
            }
        }
        if !combined.is_empty() {
            return combined;
        }
    }
    if is_error {
        "Tool failed".to_owned()
    } else {
        String::new()
    }
}

/// Match a standalone `⚠ <quota or credit notice>` emitted without a leading
/// newline.
fn standalone_quota_or_credit_failure(text: &str) -> Option<(Option<FailureReason>, &'static str)> {
    text.trim_start()
        .strip_prefix(STANDALONE_WARNING_PREFIX)
        .map(str::trim_end)
        .and_then(classify_quota_or_credit_detail)
}

/// True while `text` can still end as Antigravity's standalone quota/credit notice.
fn is_standalone_notice_candidate(text: &str) -> bool {
    let trimmed = text.trim_start();
    if trimmed.is_empty() || STANDALONE_WARNING_PREFIX.starts_with(trimmed) {
        return true;
    }
    let Some(rest) = trimmed.strip_prefix(STANDALONE_WARNING_PREFIX) else {
        return false;
    };
    let rest = rest.trim_end();
    rest.is_empty() || is_quota_or_credit_detail_prefix(rest)
}

fn classify_quota_or_credit_detail(detail: &str) -> Option<(Option<FailureReason>, &'static str)> {
    if detail.contains('\n') {
        return None;
    }
    let detail = detail.trim();
    if detail
        .strip_prefix(QUOTA_NOTICE_PREFIX)
        .and_then(|reset| reset.strip_suffix('.'))
        .is_some_and(is_reset_duration)
    {
        return Some((Some(FailureReason::UsageLimit), USAGE_LIMIT_MESSAGE));
    }
    if detail == MODEL_QUOTA_EXHAUSTED_PREFIX
        || detail
            .strip_prefix(MODEL_QUOTA_EXHAUSTED_PREFIX)
            .and_then(|rest| rest.strip_prefix(' '))
            .is_some_and(is_reset_sentence)
    {
        return Some((Some(FailureReason::UsageLimit), USAGE_LIMIT_MESSAGE));
    }
    if [FIVE_HOUR_LIMIT_PREFIX, FIVE_HOUR_THIRD_PARTY_LIMIT_PREFIX]
        .iter()
        .any(|prefix| {
            detail
                .strip_prefix(prefix)
                .is_some_and(is_valid_five_hour_limit_tail)
        })
    {
        return Some((Some(FailureReason::UsageLimit), USAGE_LIMIT_MESSAGE));
    }
    if detail == USAGE_LIMIT_REACHED_PREFIX
        || detail
            .strip_prefix(USAGE_LIMIT_REACHED_PREFIX)
            .is_some_and(|rest| {
                rest == "." || rest.strip_prefix(". ").is_some_and(is_reset_sentence)
            })
    {
        return Some((Some(FailureReason::UsageLimit), USAGE_LIMIT_MESSAGE));
    }
    if detail == AI_CREDITS_LOW_NOTICE || detail == PREPAID_BALANCE_INSUFFICIENT_NOTICE {
        return Some((
            Some(FailureReason::ProviderInsufficientCredits),
            INSUFFICIENT_CREDITS_MESSAGE,
        ));
    }
    None
}

fn is_quota_or_credit_detail_prefix(after_start: &str) -> bool {
    if after_start.contains('\n') {
        return false;
    }
    if QUOTA_NOTICE_PREFIX.starts_with(after_start) {
        return true;
    }
    if let Some(rest) = after_start.strip_prefix(QUOTA_NOTICE_PREFIX) {
        return is_reset_duration_with_period_prefix(rest);
    }
    if MODEL_QUOTA_EXHAUSTED_PREFIX.starts_with(after_start) {
        return true;
    }
    if let Some(rest) = after_start.strip_prefix(MODEL_QUOTA_EXHAUSTED_PREFIX) {
        return rest.is_empty() || rest.strip_prefix(' ').is_some_and(is_reset_sentence_prefix);
    }
    for prefix in [FIVE_HOUR_LIMIT_PREFIX, FIVE_HOUR_THIRD_PARTY_LIMIT_PREFIX] {
        if prefix.starts_with(after_start) {
            return true;
        }
        if let Some(rest) = after_start.strip_prefix(prefix) {
            return is_valid_five_hour_limit_tail_prefix(rest);
        }
    }
    if USAGE_LIMIT_REACHED_PREFIX.starts_with(after_start) {
        return true;
    }
    if let Some(rest) = after_start.strip_prefix(USAGE_LIMIT_REACHED_PREFIX) {
        return rest.is_empty()
            || rest == "."
            || rest
                .strip_prefix(". ")
                .is_some_and(is_reset_sentence_prefix);
    }
    AI_CREDITS_LOW_NOTICE.starts_with(after_start)
        || PREPAID_BALANCE_INSUFFICIENT_NOTICE.starts_with(after_start)
}

fn is_valid_five_hour_limit_tail(rest: &str) -> bool {
    rest.is_empty()
        || rest == "."
        || rest
            .strip_prefix(". ")
            .or_else(|| rest.strip_prefix(" — "))
            .or_else(|| rest.strip_prefix(" - "))
            .is_some_and(|tail| !tail.trim().is_empty())
        || rest
            .strip_prefix(" (")
            .and_then(|tail| tail.strip_suffix(')'))
            .is_some_and(|tail| !tail.trim().is_empty())
}

fn is_valid_five_hour_limit_tail_prefix(rest: &str) -> bool {
    if rest.is_empty()
        || ". ".starts_with(rest)
        || " — ".starts_with(rest)
        || " - ".starts_with(rest)
        || " (".starts_with(rest)
    {
        return true;
    }
    rest.starts_with(". ")
        || rest.starts_with(" — ")
        || rest.starts_with(" - ")
        || rest.starts_with(" (")
}

fn is_reset_sentence(sentence: &str) -> bool {
    ["Resets in ", "Your quota will reset after "]
        .iter()
        .any(|prefix| {
            sentence
                .strip_prefix(prefix)
                .and_then(|reset| reset.strip_suffix('.'))
                .is_some_and(is_reset_duration)
        })
}

fn is_reset_sentence_prefix(sentence: &str) -> bool {
    ["Resets in ", "Your quota will reset after "]
        .iter()
        .any(|prefix| {
            prefix.starts_with(sentence)
                || sentence
                    .strip_prefix(prefix)
                    .is_some_and(is_reset_duration_with_period_prefix)
        })
}

fn is_reset_duration_with_period_prefix(rest: &str) -> bool {
    if rest.is_empty() {
        return true;
    }
    if let Some(duration) = rest.strip_suffix('.') {
        return is_reset_duration(duration);
    }
    rest.len() <= 32
        && rest
            .bytes()
            .all(|byte| byte.is_ascii_digit() || matches!(byte, b'h' | b'm' | b's'))
}

/// Descending whole hour, minute and second fields such as `68h12m36s`.
fn is_reset_duration(duration: &str) -> bool {
    let mut rest = duration;
    let mut fields = 0;
    for unit in ['h', 'm', 's'] {
        if let Some((value, tail)) = rest.split_once(unit)
            && !value.is_empty()
            && value.bytes().all(|byte| byte.is_ascii_digit())
        {
            rest = tail;
            fields += 1;
        }
    }
    fields > 0 && rest.is_empty()
}

fn terminal_notice_detail(candidate: &str) -> Option<&str> {
    let detail = candidate
        .strip_prefix(TERMINAL_NOTICE_START)?
        .strip_suffix('\n')?;
    is_recognized_prompt_error(detail).then_some(detail)
}

fn find_potential_terminal_notice_start(buf: &str) -> Option<usize> {
    buf.match_indices('\n')
        .map(|(idx, _)| idx)
        .find(|&idx| buf.get(idx..).is_some_and(is_potential_terminal_notice))
}

fn is_potential_terminal_notice(buf: &str) -> bool {
    if buf.is_empty() {
        return false;
    }
    if TERMINAL_NOTICE_START.starts_with(buf) {
        return true;
    }
    let Some(after_start) = buf.strip_prefix(TERMINAL_NOTICE_START) else {
        return false;
    };
    if after_start.contains(TERMINAL_NOTICE_START) {
        return false;
    }
    if buf.ends_with('\n') && terminal_notice_detail(buf).is_some() {
        return true;
    }
    is_recognized_prompt_error_prefix(after_start)
}

fn unwrap_executor_wrappers(mut text: &str) -> (&str, bool) {
    let mut unwrapped = false;
    while let Some(rest) = EXECUTOR_WRAPPER_PREFIXES
        .iter()
        .find_map(|prefix| text.strip_prefix(prefix))
    {
        text = rest;
        unwrapped = true;
    }
    (text, unwrapped)
}

fn is_recognized_prompt_error(detail: &str) -> bool {
    if detail.is_empty() || detail.contains(TERMINAL_NOTICE_START) {
        return false;
    }
    if detail == "executor is not idle" || detail == VERIFICATION_REQUIRED_NOTICE {
        return true;
    }
    if let Some(rest) = detail.strip_prefix(PRE_INVOCATION_HOOK_STOP_PREFIX) {
        let rest = rest.strip_prefix('\n').unwrap_or(rest);
        return !rest.trim().is_empty() && !rest.contains('\n');
    }
    let (inner, unwrapped) = unwrap_executor_wrappers(detail);
    if unwrapped && is_valid_executor_error_body(inner) {
        return true;
    }
    if EXECUTOR_LEAF_PREFIXES.iter().any(|prefix| {
        inner
            .strip_prefix(prefix)
            .is_some_and(is_valid_executor_error_body)
    }) {
        return true;
    }
    is_failed_to_prompt_error(inner)
        || is_http_error_detail(inner)
        || is_auth_expired_detail(inner)
        || classify_quota_or_credit_detail(inner).is_some()
}

fn is_valid_executor_error_body(body: &str) -> bool {
    if body.trim().is_empty() {
        return false;
    }
    if !body.contains('\n') {
        return true;
    }
    if is_http_error_detail(body) {
        return true;
    }
    match body.split_once('\n') {
        None => true,
        Some((first, second)) => {
            !first.trim().is_empty()
                && !second.contains('\n')
                && (second
                    .strip_prefix(OUTPUT_RETRIES_EXHAUSTED_PREFIX)
                    .is_some_and(|rest| !rest.trim().is_empty())
                    || (first.ends_with(PRE_INVOCATION_HOOK_STOP_PREFIX)
                        && !second.trim().is_empty()))
        }
    }
}

fn is_valid_executor_error_body_prefix(body: &str) -> bool {
    if !body.contains('\n') {
        return true;
    }
    if is_http_error_detail_prefix(body) {
        return true;
    }
    match body.split_once('\n') {
        None => true,
        Some((first, second)) => {
            !first.trim().is_empty()
                && !second.contains('\n')
                && (OUTPUT_RETRIES_EXHAUSTED_PREFIX.starts_with(second)
                    || second.starts_with(OUTPUT_RETRIES_EXHAUSTED_PREFIX)
                    || first.ends_with(PRE_INVOCATION_HOOK_STOP_PREFIX))
        }
    }
}

fn is_recognized_prompt_error_prefix(after_start: &str) -> bool {
    if "executor is not idle".starts_with(after_start)
        || VERIFICATION_REQUIRED_NOTICE.starts_with(after_start)
    {
        return true;
    }
    if let Some(rest) = after_start.strip_prefix(PRE_INVOCATION_HOOK_STOP_PREFIX) {
        let rest = rest.strip_prefix('\n').unwrap_or(rest);
        return !rest.contains('\n');
    }
    if PRE_INVOCATION_HOOK_STOP_PREFIX.starts_with(after_start) {
        return true;
    }
    let (inner, unwrapped) = unwrap_executor_wrappers(after_start);
    if unwrapped && is_valid_executor_error_body_prefix(inner) {
        return true;
    }
    if EXECUTOR_WRAPPER_PREFIXES
        .iter()
        .any(|prefix| prefix.starts_with(inner))
    {
        return true;
    }
    if EXECUTOR_LEAF_PREFIXES.iter().any(|prefix| {
        prefix.starts_with(inner)
            || inner
                .strip_prefix(prefix)
                .is_some_and(is_valid_executor_error_body_prefix)
    }) {
        return true;
    }
    is_failed_to_prompt_error_prefix(inner)
        || is_http_error_detail_prefix(inner)
        || is_auth_expired_detail_prefix(inner)
        || is_quota_or_credit_detail_prefix(inner)
}

fn starts_with_auth_expired(value: &str) -> bool {
    value
        .get(..AUTH_EXPIRED_PREFIX_LOWER.len())
        .is_some_and(|head| head.eq_ignore_ascii_case(AUTH_EXPIRED_PREFIX_LOWER))
        && value
            .as_bytes()
            .get(AUTH_EXPIRED_PREFIX_LOWER.len())
            .is_none_or(|byte| !byte.is_ascii_alphanumeric() && *byte != b'_')
}

fn is_auth_expired_detail(detail: &str) -> bool {
    !detail.contains('\n') && starts_with_auth_expired(detail)
}

fn is_auth_expired_detail_prefix(after_start: &str) -> bool {
    if after_start.contains('\n') {
        return false;
    }
    if after_start.len() < AUTH_EXPIRED_PREFIX_LOWER.len() {
        return AUTH_EXPIRED_PREFIX_LOWER
            .get(..after_start.len())
            .is_some_and(|expected| after_start.eq_ignore_ascii_case(expected));
    }
    is_auth_expired_detail(after_start)
}

fn is_failed_to_action_byte(byte: u8) -> bool {
    byte.is_ascii_lowercase() || byte.is_ascii_digit() || matches!(byte, b' ' | b'_' | b'-')
}

fn is_valid_failed_to_action(action: &str) -> bool {
    !action.is_empty()
        && action.len() <= MAX_FAILED_TO_ACTION_BYTES
        && action.bytes().all(is_failed_to_action_byte)
        && action.bytes().any(|byte| byte.is_ascii_lowercase())
}

fn is_failed_to_prompt_error(detail: &str) -> bool {
    let Some(after_failed) = detail.strip_prefix("failed to ") else {
        return false;
    };
    let Some((action, rest)) = after_failed.split_once(": ") else {
        return false;
    };
    is_valid_failed_to_action(action)
        && !rest.trim().is_empty()
        && (!rest.contains('\n') || is_http_error_detail(rest))
}

fn is_failed_to_prompt_error_prefix(after_start: &str) -> bool {
    if "failed to ".starts_with(after_start) {
        return true;
    }
    let Some(after_failed) = after_start.strip_prefix("failed to ") else {
        return false;
    };
    if let Some((action, rest)) = after_failed.split_once(": ") {
        return is_valid_failed_to_action(action)
            && (!rest.contains('\n') || is_http_error_detail_prefix(rest));
    }
    if after_failed.contains('\n') {
        return false;
    }
    if let Some(action) = after_failed.strip_suffix(':') {
        return is_valid_failed_to_action(action);
    }
    after_failed.len() <= MAX_FAILED_TO_ACTION_BYTES
        && after_failed.bytes().all(is_failed_to_action_byte)
}

fn parse_http_error_status_code(code_str: &str) -> Option<u16> {
    if code_str.len() != 3 || !code_str.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let code = code_str.parse::<u16>().ok()?;
    (400..=599).contains(&code).then_some(code)
}

fn contains_markdown_code_fence(text: &str) -> bool {
    text.split('\n')
        .any(|line| line.trim_start().starts_with("```"))
}

fn is_http_code_suffix_prefix(rest: &str) -> bool {
    if let Some((code_str, message)) = rest.split_once("): ") {
        return parse_http_error_status_code(code_str).is_some()
            && !contains_markdown_code_fence(message);
    }
    if rest.contains('\n') {
        return false;
    }
    if rest.len() <= 3 {
        return rest.bytes().all(|byte| byte.is_ascii_digit())
            && rest
                .as_bytes()
                .first()
                .is_none_or(|byte| matches!(byte, b'4' | b'5'));
    }
    let Some((code_str, tail)) = rest.split_at_checked(3) else {
        return false;
    };
    parse_http_error_status_code(code_str).is_some() && "): ".starts_with(tail)
}

fn is_genai_status_details_trailer(line: &str) -> bool {
    let Some((_, after_status)) = line.split_once(", Status: ") else {
        return false;
    };
    let Some((status_name, details)) = after_status.split_once(", Details: ") else {
        return false;
    };
    !status_name.trim().is_empty() && !details.trim().is_empty()
}

struct ParsedHttpError<'a> {
    status: u16,
    status_name: Option<&'a str>,
    message: &'a str,
    raw_message: &'a str,
}

fn parse_genai_http_error(detail: &str) -> Option<ParsedHttpError<'_>> {
    let (status_str, message) = detail
        .strip_prefix("Error ")
        .and_then(|http| http.split_once(", Message: "))?;
    let status = parse_http_error_status_code(status_str)?;
    if message.trim().is_empty() || contains_markdown_code_fence(message) {
        return None;
    }
    if let Some((before_last_nl, last_line)) = message.rsplit_once('\n')
        && (before_last_nl
            .split('\n')
            .any(is_genai_status_details_trailer)
            || !is_genai_status_details_trailer(last_line))
    {
        return None;
    }
    let (body, status_name) = strip_genai_status_trailer(message);
    Some(ParsedHttpError {
        status,
        status_name,
        message: body,
        raw_message: message,
    })
}

fn is_genai_http_error_detail_prefix(after_start: &str) -> bool {
    if let Some((status_str, message)) = after_start
        .strip_prefix("Error ")
        .and_then(|http| http.split_once(", Message: "))
    {
        if parse_http_error_status_code(status_str).is_none()
            || contains_markdown_code_fence(message)
        {
            return false;
        }
        // Once a completed `, Status: ..., Details: ...` line is followed by
        // another line, treat the buffered block as normal prose.
        if let Some((before_last_nl, _)) = message.rsplit_once('\n') {
            return !before_last_nl
                .split('\n')
                .any(is_genai_status_details_trailer);
        }
        return true;
    }
    if after_start.contains('\n') {
        return false;
    }
    if "Error ".starts_with(after_start) {
        return true;
    }
    let Some(after_error) = after_start.strip_prefix("Error ") else {
        return false;
    };
    let Some((status, rest)) = after_error.split_at_checked(3) else {
        return after_error.bytes().all(|byte| byte.is_ascii_digit())
            && after_error
                .as_bytes()
                .first()
                .is_none_or(|byte| matches!(byte, b'4' | b'5'));
    };
    parse_http_error_status_code(status).is_some() && ", Message: ".starts_with(rest)
}

fn parse_codeassist_grpc_http_error(detail: &str) -> Option<ParsedHttpError<'_>> {
    let (status_name, rest) = detail.split_once(" (code ")?;
    if !GRPC_HTTP_STATUS_NAMES.contains(&status_name) {
        return None;
    }
    let (code_str, message) = rest.split_once("): ")?;
    let status = parse_http_error_status_code(code_str)?;
    (!message.trim().is_empty() && !contains_markdown_code_fence(message)).then_some(
        ParsedHttpError {
            status,
            status_name: Some(status_name),
            message,
            raw_message: message,
        },
    )
}

fn is_codeassist_grpc_http_error_prefix(after_start: &str) -> bool {
    if let Some((status_name, rest)) = after_start.split_once(" (code ") {
        return GRPC_HTTP_STATUS_NAMES.contains(&status_name) && is_http_code_suffix_prefix(rest);
    }
    if after_start.contains('\n') {
        return false;
    }
    GRPC_HTTP_STATUS_NAMES.iter().any(|name| {
        name.starts_with(after_start)
            || after_start
                .strip_prefix(name)
                .is_some_and(|rest| " (code ".starts_with(rest))
    })
}

fn parse_request_failed_http_error(detail: &str) -> Option<ParsedHttpError<'_>> {
    let rest = detail.strip_prefix(REQUEST_FAILED_CODE_PREFIX)?;
    let (code_str, message) = rest.split_once("): ")?;
    let status = parse_http_error_status_code(code_str)?;
    (!message.trim().is_empty() && !contains_markdown_code_fence(message)).then_some(
        ParsedHttpError {
            status,
            status_name: None,
            message,
            raw_message: message,
        },
    )
}

fn is_request_failed_http_error_prefix(after_start: &str) -> bool {
    if REQUEST_FAILED_CODE_PREFIX.starts_with(after_start) {
        return true;
    }
    let Some(rest) = after_start.strip_prefix(REQUEST_FAILED_CODE_PREFIX) else {
        return false;
    };
    is_http_code_suffix_prefix(rest)
}

fn parse_high_traffic_error(detail: &str) -> Option<Option<&str>> {
    let rest = detail.strip_prefix(HIGH_TRAFFIC_PREFIX)?;
    if rest.is_empty() {
        return Some(None);
    }
    let inner = rest.strip_prefix(" (")?.strip_suffix(')')?;
    if inner.trim().is_empty() || inner.contains(")\n") {
        return None;
    }
    if inner.contains('\n') && extract_http_error(inner).is_none() {
        return None;
    }
    Some(Some(inner))
}

fn is_high_traffic_error_prefix(after_start: &str) -> bool {
    if HIGH_TRAFFIC_PREFIX.starts_with(after_start) {
        return true;
    }
    let Some(rest) = after_start.strip_prefix(HIGH_TRAFFIC_PREFIX) else {
        return false;
    };
    if rest.is_empty() || " (".starts_with(rest) {
        return true;
    }
    let Some(after_open) = rest.strip_prefix(" (") else {
        return false;
    };
    if after_open.contains(")\n") {
        return false;
    }
    !after_open.contains('\n')
        || is_codeassist_grpc_http_error_prefix(after_open)
        || is_request_failed_http_error_prefix(after_open)
        || is_genai_http_error_detail_prefix(after_open)
}

fn extract_http_error(detail: &str) -> Option<ParsedHttpError<'_>> {
    parse_genai_http_error(detail)
        .or_else(|| parse_codeassist_grpc_http_error(detail))
        .or_else(|| parse_request_failed_http_error(detail))
}

fn is_http_error_detail(detail: &str) -> bool {
    extract_http_error(detail).is_some() || parse_high_traffic_error(detail).is_some()
}

fn is_http_error_detail_prefix(after_start: &str) -> bool {
    is_genai_http_error_detail_prefix(after_start)
        || is_codeassist_grpc_http_error_prefix(after_start)
        || is_request_failed_http_error_prefix(after_start)
        || is_high_traffic_error_prefix(after_start)
}

fn is_overload_message(message: &str) -> bool {
    let lower = message.to_ascii_lowercase();
    [
        "model_capacity_exhausted",
        "prefill_queue_overloaded",
        "overloaded_too_many_retries",
        "server_overloaded",
        "overloaded_error",
        "status: overloaded",
        "no capacity available",
        "at capacity",
        "high demand",
    ]
    .iter()
    .any(|token| lower.contains(token))
        || contains_ascii_word(&lower, "overloaded")
}

fn contains_ascii_word(haystack: &str, word: &str) -> bool {
    let bytes = haystack.as_bytes();
    let is_word_byte = |byte: &u8| byte.is_ascii_alphanumeric() || *byte == b'_';
    haystack.match_indices(word).any(|(start, _)| {
        let before_ok = start
            .checked_sub(1)
            .and_then(|idx| bytes.get(idx))
            .is_none_or(|byte| !is_word_byte(byte));
        let after_ok = bytes
            .get(start + word.len())
            .is_none_or(|byte| !is_word_byte(byte));
        before_ok && after_ok
    })
}

fn strip_genai_status_trailer(message: &str) -> (&str, Option<&str>) {
    message
        .rsplit_once(", Status: ")
        .and_then(|(head, tail)| {
            let (status_name, _details) = tail.split_once(", Details: ")?;
            let status_name = status_name.trim();
            Some((head, (!status_name.is_empty()).then_some(status_name)))
        })
        .unwrap_or((message, None))
}

fn is_opaque_not_found_message(status_name: Option<&str>, message: &str) -> bool {
    if status_name.is_some_and(|status| {
        !status.eq_ignore_ascii_case("NOT_FOUND") && !status.eq_ignore_ascii_case("404 Not Found")
    }) {
        return false;
    }
    let normalized = message.trim();
    let normalized = normalized.strip_suffix('.').unwrap_or(normalized);
    normalized.eq_ignore_ascii_case("Requested entity was not found")
}

fn classify_http_error(error: ParsedHttpError<'_>) -> (Option<FailureReason>, &'static str) {
    match error.status {
        400 if error.message.starts_with("The input token count ")
            && error
                .message
                .contains("exceeds the maximum number of tokens allowed") =>
        {
            (
                Some(FailureReason::ContextWindowExceeded),
                "Antigravity exceeded the model context window",
            )
        }
        401 if starts_with_auth_expired(error.message) => (
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
        ),
        401 => (
            Some(FailureReason::InvalidCredentials),
            AUTHENTICATION_ERROR_MESSAGE,
        ),
        404 if is_opaque_not_found_message(error.status_name, error.message) => (
            Some(FailureReason::ProviderBadRequest),
            BAD_REQUEST_ERROR_MESSAGE,
        ),
        429 => {
            if let Some(classified) = classify_quota_or_credit_detail(error.message) {
                return classified;
            }
            if is_overload_message(error.raw_message) {
                return (
                    Some(FailureReason::ProviderOverloaded),
                    OVERLOADED_ERROR_MESSAGE,
                );
            }
            (
                Some(FailureReason::ProviderRateLimited),
                RATE_LIMITED_MESSAGE,
            )
        }
        529 => (
            Some(FailureReason::ProviderOverloaded),
            OVERLOADED_ERROR_MESSAGE,
        ),
        503 if is_overload_message(error.raw_message) => (
            Some(FailureReason::ProviderOverloaded),
            OVERLOADED_ERROR_MESSAGE,
        ),
        500..=599 => (
            Some(FailureReason::ProviderServerError),
            "Antigravity's model provider returned a server error",
        ),
        _ => (None, EXECUTION_ERROR_MESSAGE),
    }
}

fn starts_with_notice_phrase(value: &str, prefix: &str) -> bool {
    value.strip_prefix(prefix).is_some_and(|rest| {
        rest.as_bytes()
            .first()
            .is_none_or(|byte| !byte.is_ascii_alphanumeric() && *byte != b'_')
    })
}

fn classify_executor_error(detail: &str) -> PromptFailure {
    // Only the standalone title identifies Google's challenge. A hook or tool
    // can report the same words for an unrelated verification step.
    if detail == VERIFICATION_REQUIRED_NOTICE {
        return PromptFailure::Reported(
            Some(FailureReason::GoogleAccountVerificationRequired),
            "Google requires account verification in Antigravity",
        );
    }
    let (cause, _) = unwrap_executor_wrappers(detail);
    let cause = cause
        .strip_prefix("failed to ")
        .and_then(|after_failed| after_failed.split_once(": "))
        .filter(|(action, _)| is_valid_failed_to_action(action))
        .map_or(cause, |(_, rest)| rest);

    if let Some(inner) = parse_high_traffic_error(cause) {
        if let Some(http) = inner.and_then(extract_http_error)
            && http.status == 429
        {
            return PromptFailure::from_pair(classify_http_error(http));
        }
        return PromptFailure::Reported(
            Some(FailureReason::ProviderOverloaded),
            OVERLOADED_ERROR_MESSAGE,
        );
    }
    if let Some(http) = extract_http_error(cause) {
        return PromptFailure::from_pair(classify_http_error(http));
    }
    if let Some(classified) = classify_quota_or_credit_detail(cause) {
        return PromptFailure::from_pair(classified);
    }
    if starts_with_auth_expired(cause) {
        PromptFailure::Reported(
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if cause.starts_with(
        "A response attempt was discarded because its combined reasoning and output exceeded the output token limit",
    ) {
        PromptFailure::Reported(
            Some(FailureReason::OutputTokenLimit),
            "Antigravity exceeded the model output token limit",
        )
    } else if cause.starts_with("A response attempt was blocked by content safety filters") {
        PromptFailure::Reported(
            Some(FailureReason::SafetyPolicyRefusal),
            "Antigravity's model provider blocked the response under its safety policy",
        )
    } else if starts_with_notice_phrase(cause, GENERATION_ERROR_NOTICE_PREFIX)
        || starts_with_notice_phrase(cause, UNSPECIFIED_STOP_REASON_NOTICE_PREFIX)
    {
        PromptFailure::Reported(
            Some(FailureReason::ProviderStreamError),
            "Antigravity's model provider reported a stream error",
        )
    } else {
        PromptFailure::Opaque { disk_full: is_explicit_disk_full_message(detail) }
    }
}

fn classify_rpc_error(error: &JsonRpcError) -> PromptFailure {
    let msg_lower = error.message.to_ascii_lowercase();
    if starts_with_auth_expired(&error.message) {
        PromptFailure::Reported(
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if msg_lower.starts_with("authentication required")
        || msg_lower.starts_with("authentication failed")
    {
        PromptFailure::Reported(
            Some(FailureReason::InvalidCredentials),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if let Some(rest) = error
        .message
        .strip_prefix("RESOURCE_EXHAUSTED")
        .or_else(|| error.message.strip_prefix("429 Too Many Requests"))
        .filter(|rest| rest.is_empty() || rest.starts_with(':') || rest.starts_with(' '))
    {
        let tail = rest
            .trim_start()
            .strip_prefix("(code 429)")
            .unwrap_or(rest)
            .trim_start_matches(|c: char| c == ':' || c.is_ascii_whitespace());
        PromptFailure::from_pair(classify_http_error(ParsedHttpError {
            status: 429,
            status_name: None,
            message: tail,
            raw_message: tail,
        }))
    } else if let Some(classified) = classify_quota_or_credit_detail(&error.message) {
        PromptFailure::from_pair(classified)
    } else if error.is_request_rejection() || extract_http_error(&error.message).is_some() {
        // Parse, request, method and parameter rejections are explained by the peer.
        PromptFailure::Reported(None, EXECUTION_ERROR_MESSAGE)
    } else {
        PromptFailure::Opaque {
            disk_full: error.has_explicit_disk_full_signal(),
        }
    }
}
