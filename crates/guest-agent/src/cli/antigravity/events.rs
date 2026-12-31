//! Translate Antigravity ACP notifications and prompt results into the Guest
//! message/event contract.

use std::collections::HashMap;

use guest_contracts::antigravity_failure::{
    AntigravityFailureEvidence, AntigravityFailureSourceKind, AntigravityNoticeKind,
    AntigravityRpcMethod,
};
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
const OVERLOADED_ERROR_MESSAGE: &str = "Antigravity's model provider is overloaded";
const BAD_REQUEST_ERROR_MESSAGE: &str = "Antigravity's model provider rejected the request";
const UNSUPPORTED_MODEL_MESSAGE: &str =
    "Antigravity reported that the selected model is unavailable";
const UNKNOWN_MODEL_ID_PREFIX: &str = "Unknown model ID: ";
const INVALID_PARAMS_CODE: i64 = -32602;
const PRE_INVOCATION_HOOK_STOP_PREFIX: &str = "A pre-invocation hook stopped the run:";
const OUTPUT_RETRIES_EXHAUSTED_PREFIX: &str = "Output retries exhausted after ";
const GENERATION_ERROR_NOTICE_PREFIX: &str =
    "A response attempt was discarded due to a generation error";
const UNSPECIFIED_STOP_REASON_NOTICE_PREFIX: &str =
    "A response attempt was discarded due to an unspecified provider stop reason";
const RESPONSE_DISCARDED_PREFIX: &str = "A response attempt was discarded ";
const RESPONSE_BLOCKED_PREFIX: &str = "A response attempt was blocked ";
const MAX_FAILED_TO_ACTION_BYTES: usize = 64;
const EXECUTOR_WRAPPER_PREFIXES: &[&str] = &[
    EXECUTOR_ERROR_PREFIX,
    "building toolbox: ",
    "generating and executing: ",
    "pre-invocation hook: ",
];
const EXECUTOR_LEAF_PREFIXES: &[&str] = &[RESPONSE_DISCARDED_PREFIX, RESPONSE_BLOCKED_PREFIX];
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
enum PromptFailureKind {
    Reported(Option<FailureReason>, &'static str),
    Opaque { disk_full: bool },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct PromptFailure {
    kind: PromptFailureKind,
    evidence: AntigravityFailureEvidence,
}

impl PromptFailure {
    const fn reported(
        reason: Option<FailureReason>,
        message: &'static str,
        evidence: AntigravityFailureEvidence,
    ) -> Self {
        Self {
            kind: PromptFailureKind::Reported(reason, message),
            evidence,
        }
    }

    const fn opaque(disk_full: bool, evidence: AntigravityFailureEvidence) -> Self {
        Self {
            kind: PromptFailureKind::Opaque { disk_full },
            evidence,
        }
    }

    const fn from_pair(
        (reason, message): (Option<FailureReason>, &'static str),
        evidence: AntigravityFailureEvidence,
    ) -> Self {
        Self::reported(reason, message, evidence)
    }

    pub(super) fn details(self) -> (Option<FailureReason>, &'static str) {
        match self.kind {
            PromptFailureKind::Reported(reason, message) => (reason, message),
            PromptFailureKind::Opaque { .. } => (None, EXECUTION_ERROR_MESSAGE),
        }
    }

    pub(super) const fn evidence(self) -> AntigravityFailureEvidence {
        self.evidence
    }

    pub(super) fn disk_full_signal(self, stderr: &[String]) -> bool {
        match self.kind {
            PromptFailureKind::Reported(..) => false,
            PromptFailureKind::Opaque { disk_full } => {
                disk_full || stderr_reports_disk_full(stderr)
            }
        }
    }

    pub(super) fn disk_probe_policy(self) -> crate::error::CliDiskProbe {
        use crate::error::CliDiskProbe;
        match self.kind {
            PromptFailureKind::Reported(..) => CliDiskProbe::Never,
            PromptFailureKind::Opaque { disk_full: true } => CliDiskProbe::Always,
            PromptFailureKind::Opaque { disk_full: false } => CliDiskProbe::IfStderrExplicit,
        }
    }
}

const fn notice_evidence(
    source_kind: AntigravityFailureSourceKind,
    notice_kind: AntigravityNoticeKind,
    http_status: Option<u16>,
) -> AntigravityFailureEvidence {
    AntigravityFailureEvidence {
        source_kind,
        rpc_method: None,
        rpc_code: None,
        notice_kind: Some(notice_kind),
        http_status,
    }
}

fn rpc_evidence(method: &str, code: i64, http_status: Option<u16>) -> AntigravityFailureEvidence {
    AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::RpcError,
        rpc_method: Some(AntigravityRpcMethod::from_method(method)),
        rpc_code: Some(code),
        notice_kind: None,
        http_status,
    }
}

pub(super) fn rpc_disk_probe_policy(
    method: &str,
    error: &JsonRpcError,
) -> crate::error::CliDiskProbe {
    classify_rpc_error(method, error).disk_probe_policy()
}

pub(super) struct SettledNotice {
    pub(super) events: Vec<Value>,
    pub(super) failure: PromptFailure,
}

#[derive(Default)]
pub(super) struct ProjectedNotification {
    pub(super) events: Vec<Value>,
    pub(super) activity: TurnActivity,
}

/// ACP text can end in a provider error, even after some ordinary prose.
/// Only reasoning or the start of a new tool proves execution before settlement.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) enum TurnActivity {
    #[default]
    Idle,
    Text,
    Execution,
    TerminalNotice,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ToolState {
    /// Observed via non-terminal `tool_call_update` before `tool_use` emission.
    PendingUse,
    /// `tool_use` emitted; awaiting a terminal status to emit `tool_result`.
    Active,
    /// Both `tool_use` and `tool_result` emitted.
    Completed,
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
    agent_message_id: Option<String>,
    /// An ID can arrive before its text. Wait for text before releasing a possible terminal error.
    text_boundary_pending: bool,
    active_text: Option<ActiveText>,
    next_message_seq: u64,
    tools: HashMap<String, ToolState>,
    last_text: String,
    /// Trailing candidate `"\n⚠ ..."` prompt error held back from live preview
    /// and durable text while waiting to see whether it ends the turn.
    pending_notice: PendingNotice,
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
            agent_message_id: None,
            text_boundary_pending: false,
            active_text: None,
            next_message_seq: 0,
            tools: HashMap::new(),
            last_text: String::new(),
            pending_notice: PendingNotice::default(),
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
            return Ok(ProjectedNotification::default());
        }
        let Some(params) = notification.params.as_ref().and_then(Value::as_object) else {
            return Ok(ProjectedNotification::default());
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
            return Ok(ProjectedNotification::default());
        };
        let Some(kind) = update.get("sessionUpdate").and_then(Value::as_str) else {
            return Ok(ProjectedNotification::default());
        };

        let mut projected = ProjectedNotification::default();
        match kind {
            "agent_message_chunk" => {
                if let Some(id) = update.get("messageId").and_then(Value::as_str)
                    && self.agent_message_id.as_deref() != Some(id)
                {
                    self.text_boundary_pending = self.agent_message_id.is_some();
                    self.agent_message_id = Some(id.to_owned());
                }
                if let Some(delta) = extract_text_chunk(update).filter(|text| !text.is_empty()) {
                    projected = self.project_text_delta(delta)?;
                }
            }
            "agent_thought_chunk"
                if extract_text_chunk(update).is_some_and(|text| !text.trim().is_empty()) =>
            {
                self.record_execution();
                projected.activity = TurnActivity::Execution;
            }
            "tool_call" | "tool_call_update" => {
                projected = self.project_tool(update, kind == "tool_call_update")?;
            }
            _ => {}
        }
        if let Some(context) = &mut self.context {
            context.observe(kind, update, &projected.events);
        }
        Ok(projected)
    }

    pub(super) fn record_prompt_response(&mut self, result: &Value) -> Vec<Value> {
        if let Some(usage) = result.get("usage") {
            self.usage.accumulate(usage);
        }
        self.completed_prompts = self.completed_prompts.saturating_add(1);
        let stop_reason = result.get("stopReason").and_then(Value::as_str);
        if stop_reason == Some("cancelled") {
            return self.flush_safe_text();
        }
        if stop_reason == Some("end_turn")
            && let Some(notice) = self.settle_terminal_notice()
        {
            return notice.events;
        }
        // A prefix left at end_turn was ordinary prose.
        self.release_pending_notice();
        if stop_reason == Some("end_turn")
            && self
                .active_text
                .as_ref()
                .is_some_and(|active| !active.text.trim().is_empty())
        {
            self.settled_prompt_failure = None;
        }
        self.flush_active_text().into_iter().collect()
    }

    pub(super) fn has_terminal_prompt_failure(&self) -> bool {
        self.settled_prompt_failure.is_some()
    }

    pub(super) fn settled_disk_full_signal(&self, stderr: &[String]) -> bool {
        self.settled_prompt_failure
            .is_some_and(|failure| failure.disk_full_signal(stderr))
    }

    /// Both end_turn and an orphaned prompt commit the same classified notice.
    /// The first unrecovered failure wins until the model makes progress.
    pub(super) fn settle_terminal_notice(&mut self) -> Option<SettledNotice> {
        let failure = *self
            .settled_prompt_failure
            .get_or_insert(self.pending_notice.failure?);
        Some(SettledNotice {
            events: self.flush_safe_text(),
            failure,
        })
    }

    fn record_execution(&mut self) {
        self.release_pending_notice();
        self.clear_terminal_prompt_failure();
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
            let (result, diagnostic) = self.error_result(failure);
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

    /// Suppress framed provider details, including truncated notices on cancellation
    /// or disconnect. A lone trailing newline and public quota messages stay visible.
    pub(super) fn flush_safe_text(&mut self) -> Vec<Value> {
        if self.pending_notice.is_framed() {
            self.pending_notice = PendingNotice::default();
        } else {
            self.release_pending_notice();
        }
        self.flush_active_text().into_iter().collect()
    }

    pub(super) fn finish_failure(
        &mut self,
        failure: PromptFailure,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        let mut events = self.flush_safe_text();
        self.settled_prompt_failure = Some(failure);
        let (result, diagnostic) = self.error_result(failure);
        events.push(result);
        (events, diagnostic)
    }

    pub(super) fn finish_rpc_error(
        &mut self,
        method: &str,
        error: &JsonRpcError,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        self.finish_failure(classify_rpc_error(method, error))
    }

    fn error_result(&self, failure: PromptFailure) -> (Value, CliFailureDiagnostic) {
        let (reason, safe_message) = failure.details();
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
            antigravity_failure: Some(failure.evidence()),
        };
        (Value::Object(fields), diagnostic)
    }

    fn flush_active_text(&mut self) -> Option<Value> {
        self.agent_message_id = None;
        self.text_boundary_pending = false;
        self.take_text_event()
    }

    fn take_text_event(&mut self) -> Option<Value> {
        let active = self.active_text.take()?;
        self.last_text = active.text.clone();
        let mut event = self.assistant_event(json!({"type": "text", "text": active.text}));
        if let (Some(preview), Some(fields)) = (active.preview, event.as_object_mut()) {
            fields.insert(
                "runEventId".into(),
                json!(format!("{}:0", preview.finish())),
            );
        }
        Some(event)
    }

    fn project_text_delta(&mut self, delta: &str) -> Result<ProjectedNotification, AgentError> {
        // On error, shutdown still needs the previous text for flush_safe_text().
        let current_len = if self.text_boundary_pending {
            0
        } else {
            self.active_text
                .as_ref()
                .map_or(0, |a| a.text.len())
                .saturating_add(self.pending_notice.text.len())
        };
        if current_len.saturating_add(delta.len()) > ORDINARY_CLI_STDOUT_MAX_LINE_BYTES {
            return Err(AgentError::Execution(
                "Antigravity response exceeded the guest message limit".into(),
            ));
        }
        let mut projected = ProjectedNotification::default();
        if self.text_boundary_pending {
            self.release_pending_notice();
            projected.events.extend(self.take_text_event());
            self.text_boundary_pending = false;
        }
        let mut buffer = std::mem::take(&mut self.pending_notice).text;
        let text = if buffer.is_empty() {
            delta
        } else {
            buffer.push_str(delta);
            &buffer
        };
        let (prose, mut pending) = PendingNotice::split(text);
        self.append_text_delta(prose);
        // Some agy versions emit an unframed quota or credit notice as the entire
        // answer. Its public text streams normally and shares the same settlement.
        if let Some(active) = self.active_text.as_ref()
            && !active.standalone_notice_disarmed
        {
            if !is_standalone_notice_candidate(&active.text) {
                self.clear_terminal_prompt_failure();
            } else if !pending.is_framed() {
                pending.failure = standalone_quota_or_credit_failure(&active.text).map(|pair| {
                    PromptFailure::from_pair(
                        pair,
                        notice_evidence(
                            AntigravityFailureSourceKind::StandaloneNotice,
                            AntigravityNoticeKind::QuotaOrCredit,
                            None,
                        ),
                    )
                });
            }
        }
        self.pending_notice = pending;
        projected.activity = if self.pending_notice.failure.is_some() {
            TurnActivity::TerminalNotice
        } else {
            TurnActivity::Text
        };
        Ok(projected)
    }

    fn release_pending_notice(&mut self) {
        let pending = std::mem::take(&mut self.pending_notice);
        self.append_text_delta(&pending.text);
    }

    fn append_text_delta(&mut self, delta: &str) {
        if delta.is_empty() {
            return;
        }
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

    fn project_tool(
        &mut self,
        update: &Map<String, Value>,
        is_update: bool,
    ) -> Result<ProjectedNotification, AgentError> {
        let tool_call_id = update
            .get("toolCallId")
            .and_then(Value::as_str)
            .ok_or_else(|| AgentError::Execution("Missing Antigravity toolCallId".into()))?;
        let status = update.get("status").and_then(Value::as_str);
        let terminal = is_terminal_tool_status(status);
        let existing = self.tools.get(tool_call_id).copied();
        let active = existing == Some(ToolState::Active);
        let mut projected = ProjectedNotification::default();
        if existing == Some(ToolState::Completed) {
            return Ok(projected);
        }
        // A tool can finish while the model is reporting an error. Only its
        // first notification starts work, even when the update arrives first.
        if existing.is_none() {
            self.record_execution();
            projected.activity = TurnActivity::Execution;
            projected.events.extend(self.flush_active_text());
        }
        if !terminal && (is_update || active) {
            if existing.is_none() {
                self.set_tool_state(tool_call_id, ToolState::PendingUse)?;
            }
            return Ok(projected);
        }
        // Fast tools can report completion before a tool_use was observed.
        if !active {
            projected.events.push(self.project_new_tool_use(
                tool_call_id,
                existing.is_some(),
                update,
            )?);
        }
        if terminal {
            self.set_tool_state(tool_call_id, ToolState::Completed)?;
            projected
                .events
                .push(project_tool_result(tool_call_id, status, update));
        } else {
            self.set_tool_state(tool_call_id, ToolState::Active)?;
        }
        Ok(projected)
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

/// The suffix held out of preview and the failure to commit if the turn ends now.
#[derive(Default)]
struct PendingNotice {
    text: String,
    failure: Option<PromptFailure>,
}

/// A quoted block can contain many plausible HTTP headers. Locate the last
/// terminator for each multiline format once, instead of searching the rest
/// of the answer from every header.
#[derive(Default)]
struct NoticeBoundaries {
    fence: usize,
    genai: usize,
    high_traffic: usize,
}

impl NoticeBoundaries {
    fn scan(text: &str) -> Self {
        let mut boundaries = Self::default();
        let mut offset = 0;
        for line in text
            .strip_suffix('\n')
            .unwrap_or(text)
            .split_inclusive('\n')
        {
            if line.trim_start().starts_with("```") {
                boundaries.fence = offset;
            }
            if let Some(line) = line.strip_suffix('\n') {
                if is_genai_status_details_trailer(line) {
                    boundaries.genai = offset;
                }
                if line.ends_with(')') {
                    boundaries.high_traffic = offset;
                }
            }
            offset += line.len();
        }
        boundaries
    }

    fn allows(&self, index: usize, prefix: &str) -> bool {
        if index < self.fence || !is_recognized_prompt_error_prefix(prefix) {
            return false;
        }
        let cause = executor_cause(prefix);
        let mut http = EXECUTOR_LEAF_PREFIXES
            .iter()
            .find_map(|leaf| cause.strip_prefix(leaf))
            .unwrap_or(cause);
        if let Some(inner) = http.strip_prefix(HIGH_TRAFFIC_PREFIX) {
            if index < self.high_traffic {
                return false;
            }
            http = inner.strip_prefix(" (").unwrap_or(inner);
        }
        index >= self.genai || !http.starts_with("Error ")
    }
}

impl PendingNotice {
    fn is_framed(&self) -> bool {
        self.text.starts_with("\n⚠")
    }

    fn split(text: &str) -> (&str, Self) {
        let mut start = text.len();
        let mut failure = None;
        let mut boundaries: Option<NoticeBoundaries> = None;
        for (index, _) in text.match_indices('\n') {
            let suffix = &text[index..];
            if TERMINAL_NOTICE_START.starts_with(suffix) {
                start = index;
                break;
            }
            let Some(body) = suffix.strip_prefix(TERMINAL_NOTICE_START) else {
                continue;
            };
            // Only HTTP errors can span three warning lines. Try the outer
            // notice directly before indexing a block of quoted examples.
            let nested = body.match_indices(TERMINAL_NOTICE_START).nth(1);
            if let (Some(bounds), Some((next, marker))) = (&boundaries, nested)
                && !bounds.allows(index, &body[..next + marker.len()])
            {
                continue;
            }
            failure = Self::classify(body);
            if failure.is_none() {
                if !is_recognized_prompt_error_prefix(body) {
                    if nested.is_some() {
                        boundaries.get_or_insert_with(|| NoticeBoundaries::scan(text));
                    }
                    continue;
                }
                // A complete hook or HTTP error owns its warning lines. An
                // unfinished prefix can precede a real notice. Keep both out
                // of preview until the prompt settles or more text arrives.
                failure = body
                    .rsplit_once(TERMINAL_NOTICE_START)
                    .and_then(|(_, tail)| Self::classify(tail));
            }
            start = index;
            break;
        }
        let (prose, suffix) = text.split_at(start);
        (
            prose,
            Self {
                text: suffix.to_owned(),
                failure,
            },
        )
    }

    fn classify(body: &str) -> Option<PromptFailure> {
        let detail = body.strip_suffix('\n')?;
        if let Some(&(_, cause)) = EXACT_NOTICES.iter().find(|(title, _)| *title == detail) {
            return Some(cause);
        }
        is_recognized_prompt_error(detail).then(|| classify_executor_error(detail))
    }
}

const SAFETY_REFUSAL: PromptFailure = PromptFailure::reported(
    Some(FailureReason::SafetyPolicyRefusal),
    "Antigravity's model provider blocked the response under its safety policy",
    notice_evidence(
        AntigravityFailureSourceKind::FramedNotice,
        AntigravityNoticeKind::ResponseBlocked,
        None,
    ),
);

const EXACT_NOTICES: &[(&str, PromptFailure)] = &[
    (
        "The response was blocked by content safety filters.",
        SAFETY_REFUSAL,
    ),
    (
        "Verification Required",
        PromptFailure::reported(
            Some(FailureReason::GoogleAccountVerificationRequired),
            "Google requires account verification in Antigravity",
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::VerificationRequired,
                None,
            ),
        ),
    ),
    (
        "executor is not idle",
        PromptFailure::opaque(
            false,
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::ExecutorNotIdle,
                None,
            ),
        ),
    ),
];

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

fn is_hook_detail(line: &str) -> bool {
    !line.contains('\n') && !matches!(line.trim(), "" | "```")
}

fn is_recognized_prompt_error(detail: &str) -> bool {
    if let Some(rest) = detail.strip_prefix(PRE_INVOCATION_HOOK_STOP_PREFIX) {
        return is_hook_detail(rest.strip_prefix('\n').unwrap_or(rest));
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
                    || (first.ends_with(PRE_INVOCATION_HOOK_STOP_PREFIX) && is_hook_detail(second)))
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
    if EXACT_NOTICES
        .iter()
        .any(|(title, _)| title.starts_with(after_start))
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

fn split_executor_cause(detail: &str) -> (&str, bool) {
    let (cause, _) = unwrap_executor_wrappers(detail);
    cause
        .strip_prefix("failed to ")
        .and_then(|after_failed| after_failed.split_once(": "))
        .filter(|(action, _)| is_valid_failed_to_action(action))
        .map_or((cause, false), |(_, rest)| (rest, true))
}

fn executor_cause(detail: &str) -> &str {
    split_executor_cause(detail).0
}

fn is_pre_invocation_hook_stop(detail: &str, cause: &str) -> bool {
    detail.starts_with(PRE_INVOCATION_HOOK_STOP_PREFIX)
        || cause.starts_with(PRE_INVOCATION_HOOK_STOP_PREFIX)
        || cause
            .split_once('\n')
            .is_some_and(|(first, _)| first.ends_with(PRE_INVOCATION_HOOK_STOP_PREFIX))
}

fn classify_executor_error(detail: &str) -> PromptFailure {
    let (cause, has_failed_to) = split_executor_cause(detail);
    if let Some(inner) = parse_high_traffic_error(cause) {
        let inner_http = inner.and_then(extract_http_error);
        let evidence = notice_evidence(
            AntigravityFailureSourceKind::FramedNotice,
            AntigravityNoticeKind::HighTraffic,
            inner_http.as_ref().map(|http| http.status),
        );
        if let Some(http) = inner_http
            && http.status == 429
        {
            return PromptFailure::from_pair(classify_http_error(http), evidence);
        }
        return PromptFailure::reported(
            Some(FailureReason::ProviderOverloaded),
            OVERLOADED_ERROR_MESSAGE,
            evidence,
        );
    }
    if let Some(http) = extract_http_error(cause) {
        let evidence = notice_evidence(
            AntigravityFailureSourceKind::FramedNotice,
            AntigravityNoticeKind::HttpError,
            Some(http.status),
        );
        return PromptFailure::from_pair(classify_http_error(http), evidence);
    }
    if let Some(classified) = classify_quota_or_credit_detail(cause) {
        return PromptFailure::from_pair(
            classified,
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::QuotaOrCredit,
                None,
            ),
        );
    }
    if starts_with_auth_expired(cause) {
        PromptFailure::reported(
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::AuthExpired,
                None,
            ),
        )
    } else if cause.starts_with(
        "A response attempt was discarded because its combined reasoning and output exceeded the output token limit",
    ) {
        PromptFailure::reported(
            Some(FailureReason::OutputTokenLimit),
            "Antigravity exceeded the model output token limit",
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::ResponseDiscarded,
                None,
            ),
        )
    } else if cause.starts_with("A response attempt was blocked by content safety filters") {
        SAFETY_REFUSAL
    } else if starts_with_notice_phrase(cause, GENERATION_ERROR_NOTICE_PREFIX)
        || starts_with_notice_phrase(cause, UNSPECIFIED_STOP_REASON_NOTICE_PREFIX)
    {
        PromptFailure::reported(
            Some(FailureReason::ProviderStreamError),
            "Antigravity's model provider reported a stream error",
            notice_evidence(
                AntigravityFailureSourceKind::FramedNotice,
                AntigravityNoticeKind::ResponseDiscarded,
                None,
            ),
        )
    } else {
        let notice_kind = if is_pre_invocation_hook_stop(detail, cause) {
            AntigravityNoticeKind::PreInvocationHook
        } else if cause.starts_with(RESPONSE_DISCARDED_PREFIX) {
            AntigravityNoticeKind::ResponseDiscarded
        } else if cause.starts_with(RESPONSE_BLOCKED_PREFIX) {
            AntigravityNoticeKind::ResponseBlocked
        } else if has_failed_to {
            AntigravityNoticeKind::FailedTo
        } else {
            AntigravityNoticeKind::ExecutorError
        };
        PromptFailure::opaque(
            is_explicit_disk_full_message(detail),
            notice_evidence(AntigravityFailureSourceKind::FramedNotice, notice_kind, None),
        )
    }
}

fn is_unknown_model_config_error(method: &str, error: &JsonRpcError) -> bool {
    method == "session/set_config_option"
        && error.code == INVALID_PARAMS_CODE
        && error
            .message
            .strip_prefix(UNKNOWN_MODEL_ID_PREFIX)
            .is_some_and(|model_id| {
                !model_id.contains('\n') && !model_id.contains('\r') && !model_id.trim().is_empty()
            })
}

fn classify_rpc_error(method: &str, error: &JsonRpcError) -> PromptFailure {
    let msg_lower = error.message.to_ascii_lowercase();
    if starts_with_auth_expired(&error.message) {
        PromptFailure::reported(
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
            rpc_evidence(method, error.code, None),
        )
    } else if msg_lower.starts_with("authentication required")
        || msg_lower.starts_with("authentication failed")
    {
        PromptFailure::reported(
            Some(FailureReason::InvalidCredentials),
            AUTHENTICATION_ERROR_MESSAGE,
            rpc_evidence(method, error.code, None),
        )
    } else if let Some(rest) = error
        .message
        .strip_prefix("RESOURCE_EXHAUSTED")
        .or_else(|| error.message.strip_prefix("429 Too Many Requests"))
        .filter(|rest| rest.is_empty() || rest.starts_with(':') || rest.starts_with(' '))
    {
        let trimmed_rest = rest.trim_start();
        let has_explicit_429 = error.message.starts_with("429 Too Many Requests")
            || trimmed_rest.starts_with("(code 429)");
        let tail = trimmed_rest
            .strip_prefix("(code 429)")
            .unwrap_or(rest)
            .trim_start_matches(|c: char| c == ':' || c.is_ascii_whitespace());
        PromptFailure::from_pair(
            classify_http_error(ParsedHttpError {
                status: 429,
                status_name: None,
                message: tail,
                raw_message: tail,
            }),
            rpc_evidence(method, error.code, has_explicit_429.then_some(429)),
        )
    } else if let Some(classified) = classify_quota_or_credit_detail(&error.message) {
        PromptFailure::from_pair(classified, rpc_evidence(method, error.code, None))
    } else if is_unknown_model_config_error(method, error) {
        PromptFailure::reported(
            Some(FailureReason::UnsupportedModel),
            UNSUPPORTED_MODEL_MESSAGE,
            rpc_evidence(method, error.code, None),
        )
    } else if error.is_request_rejection() {
        // Parse, request, method and parameter rejections are explained by the peer.
        // Keep them ahead of HTTP extraction so echoed parameter text cannot be
        // misclassified as an upstream provider HTTP error.
        PromptFailure::reported(
            None,
            EXECUTION_ERROR_MESSAGE,
            rpc_evidence(method, error.code, None),
        )
    } else if let Some(http) = extract_http_error(&error.message) {
        let status = http.status;
        PromptFailure::from_pair(
            classify_http_error(http),
            rpc_evidence(method, error.code, Some(status)),
        )
    } else {
        PromptFailure::opaque(
            error.has_explicit_disk_full_signal(),
            rpc_evidence(method, error.code, None),
        )
    }
}
