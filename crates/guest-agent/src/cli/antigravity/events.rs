//! Translate Antigravity ACP notifications and prompt results into the Guest
//! message/event contract.

use std::collections::HashSet;

use guest_contracts::diagnostics::{FailureDetailSource, FailureReason};
use guest_contracts::stdout_framing::ORDINARY_CLI_STDOUT_MAX_LINE_BYTES;
use serde_json::{Map, Value, json};

use crate::cli::CliFailureDiagnostic;
use crate::cli::session_output::{AssistantTextStream, SessionOutputSender};
use crate::error::AgentError;
use crate::masker::SecretMasker;

use super::acp::{AcpNotification, JsonRpcError};

const MAX_TOOL_CALLS: usize = 65_536;
const QUOTA_NOTICE_PREFIX: &str = "⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in ";
const USAGE_LIMIT_MESSAGE: &str = "Google reported an Antigravity usage limit";
const EXECUTOR_NOTICE_PREFIX: &str = "\n⚠ agent executor error: ";
const EXECUTION_ERROR_MESSAGE: &str = "Antigravity reported an execution error";
const AUTHENTICATION_ERROR_MESSAGE: &str = "Antigravity requires a signed-in Google account";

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

struct ActiveText<'a> {
    text: String,
    preview: Option<AssistantTextStream<'a>>,
}

pub(super) struct EventProjector<'a> {
    model: &'a str,
    session_id: Option<String>,
    output: Option<SessionOutputSender>,
    masker: &'a SecretMasker,
    active_text: Option<ActiveText<'a>>,
    next_message_seq: u64,
    active_tools: HashSet<String>,
    completed_tools: HashSet<String>,
    last_text: String,
    /// Whether the latest projected output is Antigravity's quota notice.
    ends_with_quota_notice: bool,
    pending_executor_notice: Option<String>,
    settled_executor_failure: Option<(Option<FailureReason>, &'static str)>,
    usage: UsageTotals,
    completed_prompts: u64,
}

impl<'a> EventProjector<'a> {
    pub(super) fn new(
        model: &'a str,
        output: Option<SessionOutputSender>,
        masker: &'a SecretMasker,
    ) -> Self {
        Self {
            model,
            session_id: None,
            output,
            masker,
            active_text: None,
            next_message_seq: 0,
            active_tools: HashSet::new(),
            completed_tools: HashSet::new(),
            last_text: String::new(),
            ends_with_quota_notice: false,
            pending_executor_notice: None,
            settled_executor_failure: None,
            usage: UsageTotals::default(),
            completed_prompts: 0,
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
        if notification.method != "session/update" {
            return Ok(Vec::new());
        }
        let Some(params) = notification.params.as_ref().and_then(Value::as_object) else {
            return Ok(Vec::new());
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
            return Ok(Vec::new());
        };
        let Some(kind) = update.get("sessionUpdate").and_then(Value::as_str) else {
            return Ok(Vec::new());
        };

        match kind {
            "agent_message_chunk" => {
                if let Some(delta) = extract_text_chunk(update) {
                    self.project_text_delta(delta)?;
                }
                Ok(Vec::new())
            }
            "tool_call" => self.handle_tool_call(update),
            "tool_call_update" => self.handle_tool_call_update(update),
            _ => Ok(Vec::new()),
        }
    }

    pub(super) fn record_prompt_response(&mut self, result: &Value) -> Vec<Value> {
        if let Some(notice) = self.pending_executor_notice.take()
            && result.get("stopReason").and_then(Value::as_str) == Some("end_turn")
            && let Some(detail) = executor_notice_detail(&notice)
        {
            self.settled_executor_failure
                .get_or_insert_with(|| classify_executor_error(detail));
        }
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        if let Some(usage) = result.get("usage") {
            self.usage.accumulate(usage);
        }
        self.completed_prompts = self.completed_prompts.saturating_add(1);
        events
    }

    pub(super) fn has_executor_failure(&self) -> bool {
        self.settled_executor_failure.is_some()
    }

    /// Finish after every prompt settled, accounting for failures that ACP
    /// reports as assistant text followed by a normal prompt response.
    pub(super) fn finish_settled(&mut self) -> (Vec<Value>, Option<CliFailureDiagnostic>) {
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        let failure = self.settled_executor_failure.or(self
            .ends_with_quota_notice
            .then_some((Some(FailureReason::UsageLimit), USAGE_LIMIT_MESSAGE)));
        if let Some((reason, message)) = failure {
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

    pub(super) fn finish_rpc_error(
        &mut self,
        error: &JsonRpcError,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        let (reason, safe_message) = classify_rpc_error(error);
        let (result, diagnostic) = self.error_result(reason, safe_message);
        events.push(result);
        (events, diagnostic)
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

    pub(super) fn flush_active_text(&mut self) -> Option<Value> {
        let active = self.active_text.take()?;
        if active.text.is_empty() {
            return None;
        }
        self.ends_with_quota_notice = is_quota_notice(&active.text);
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

    fn project_text_delta(&mut self, delta: &str) -> Result<(), AgentError> {
        if delta.is_empty() {
            return Ok(());
        }
        self.release_pending_executor_notice();
        let current_len = self.active_text.as_ref().map_or(0, |a| a.text.len());
        if current_len.saturating_add(delta.len()) > ORDINARY_CLI_STDOUT_MAX_LINE_BYTES {
            return Err(AgentError::Execution(
                "Antigravity response exceeded the guest message limit".into(),
            ));
        }
        if executor_notice_detail(delta).is_some() {
            // agy sends the full warning in one chunk immediately before
            // end_turn. Keep its provider detail out of preview and events
            // while we wait to see whether this is the terminal chunk.
            self.pending_executor_notice = Some(delta.to_owned());
        } else {
            self.append_text_delta(delta);
        }
        Ok(())
    }

    fn release_pending_executor_notice(&mut self) {
        if let Some(notice) = self.pending_executor_notice.take() {
            self.append_text_delta(&notice);
        }
    }

    fn append_text_delta(&mut self, delta: &str) {
        let active = self.active_text.get_or_insert_with(|| ActiveText {
            text: String::new(),
            preview: self
                .output
                .clone()
                .map(|sender| AssistantTextStream::new(sender, self.masker)),
        });
        active.text.push_str(delta);
        if let Some(preview) = active.preview.as_mut() {
            preview.push(0, delta);
        }
    }

    fn handle_tool_call(&mut self, update: &Map<String, Value>) -> Result<Vec<Value>, AgentError> {
        let Some(tool_call_id) = update.get("toolCallId").and_then(Value::as_str) else {
            return Err(AgentError::Execution(
                "Missing Antigravity toolCallId".into(),
            ));
        };
        let duplicate =
            self.completed_tools.contains(tool_call_id) || self.active_tools.contains(tool_call_id);
        if !duplicate {
            self.release_pending_executor_notice();
        }
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        if duplicate {
            return Ok(events);
        }
        let tool_use = self.project_new_tool_use(tool_call_id, update)?;
        self.active_tools.insert(tool_call_id.to_owned());
        self.ends_with_quota_notice = false;
        events.push(tool_use);
        Ok(events)
    }

    fn handle_tool_call_update(
        &mut self,
        update: &Map<String, Value>,
    ) -> Result<Vec<Value>, AgentError> {
        let Some(tool_call_id) = update.get("toolCallId").and_then(Value::as_str) else {
            return Err(AgentError::Execution(
                "Missing Antigravity toolCallId".into(),
            ));
        };
        let status = update.get("status").and_then(Value::as_str);
        if !matches!(status, Some("completed" | "failed")) {
            return Ok(Vec::new());
        }
        if self.completed_tools.contains(tool_call_id) {
            return Ok(Vec::new());
        }

        self.release_pending_executor_notice();
        let mut events = Vec::new();
        if !self.active_tools.remove(tool_call_id) {
            if let Some(text_event) = self.flush_active_text() {
                events.push(text_event);
            }
            events.push(self.project_new_tool_use(tool_call_id, update)?);
        }
        self.completed_tools.insert(tool_call_id.to_owned());
        self.ends_with_quota_notice = false;

        let is_error = status == Some("failed")
            || update
                .get("rawOutput")
                .and_then(|raw| raw.get("exit_code"))
                .and_then(Value::as_i64)
                .is_some_and(|code| code != 0);
        let content = extract_tool_output(update, is_error);
        events.push(json!({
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
        }));
        Ok(events)
    }

    fn project_new_tool_use(
        &mut self,
        tool_call_id: &str,
        update: &Map<String, Value>,
    ) -> Result<Value, AgentError> {
        if self.active_tools.len() + self.completed_tools.len() >= MAX_TOOL_CALLS {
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

/// Match the complete notice, e.g. `⚠ Individual quota reached. Please upgrade
/// your subscription to increase your limits. Resets in 68h12m36s.`
fn is_quota_notice(text: &str) -> bool {
    text.trim()
        .strip_prefix(QUOTA_NOTICE_PREFIX)
        .and_then(|reset| reset.strip_suffix('.'))
        .is_some_and(is_reset_duration)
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

fn executor_notice_detail(chunk: &str) -> Option<&str> {
    let detail = chunk
        .strip_prefix(EXECUTOR_NOTICE_PREFIX)?
        .strip_suffix('\n')?;
    (!detail.is_empty()).then_some(detail)
}

fn classify_executor_error(detail: &str) -> (Option<FailureReason>, &'static str) {
    let cause = detail
        .strip_prefix("generating and executing: ")
        .unwrap_or(detail);
    if let Some((status, message)) = cause
        .strip_prefix("Error ")
        .and_then(|http| http.split_once(", Message: "))
    {
        return match status.parse::<u16>().ok() {
            Some(400)
                if message.starts_with("The input token count ")
                    && message.contains("exceeds the maximum number of tokens allowed") =>
            {
                (
                    Some(FailureReason::ContextWindowExceeded),
                    "Antigravity exceeded the model context window",
                )
            }
            Some(401) => (
                Some(FailureReason::InvalidCredentials),
                AUTHENTICATION_ERROR_MESSAGE,
            ),
            Some(429) => (
                Some(FailureReason::ProviderRateLimited),
                "Google rate-limited Antigravity",
            ),
            Some(500..=599) => (
                Some(FailureReason::ProviderServerError),
                "Antigravity's model provider returned a server error",
            ),
            _ => (None, EXECUTION_ERROR_MESSAGE),
        };
    }
    if cause.starts_with(
        "A response attempt was discarded because its combined reasoning and output exceeded the output token limit",
    ) {
        (
            Some(FailureReason::OutputTokenLimit),
            "Antigravity exceeded the model output token limit",
        )
    } else if cause.starts_with("A response attempt was blocked by content safety filters") {
        (
            Some(FailureReason::SafetyPolicyRefusal),
            "Antigravity's model provider blocked the response under its safety policy",
        )
    } else {
        (None, EXECUTION_ERROR_MESSAGE)
    }
}

fn classify_rpc_error(error: &JsonRpcError) -> (Option<FailureReason>, &'static str) {
    let msg_lower = error.message.to_ascii_lowercase();
    if msg_lower.starts_with("authentication required")
        || msg_lower.starts_with("authentication failed")
    {
        (
            Some(FailureReason::InvalidCredentials),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if error.message.starts_with("RESOURCE_EXHAUSTED")
        || error.message.starts_with("429 Too Many Requests")
    {
        (
            Some(FailureReason::ProviderRateLimited),
            USAGE_LIMIT_MESSAGE,
        )
    } else {
        (None, EXECUTION_ERROR_MESSAGE)
    }
}
