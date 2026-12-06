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
const TERMINAL_NOTICE_START: &str = "\n⚠ ";
const EXECUTOR_ERROR_PREFIX: &str = "agent executor error: ";
const EXECUTION_ERROR_MESSAGE: &str = "Antigravity reported an execution error";
const AUTHENTICATION_ERROR_MESSAGE: &str = "Antigravity requires a signed-in Google account";
const AUTH_EXPIRED_PREFIX_LOWER: &str = "authentication expired";
const OVERLOADED_ERROR_MESSAGE: &str = "Antigravity's model provider is overloaded";
const PRE_INVOCATION_HOOK_STOP_PREFIX: &str = "A pre-invocation hook stopped the run:";
const OUTPUT_RETRIES_EXHAUSTED_PREFIX: &str = "Output retries exhausted after ";
const MAX_FAILED_TO_ACTION_BYTES: usize = 64;
const PROMPT_ERROR_PREFIXES: &[&str] = &[
    EXECUTOR_ERROR_PREFIX,
    "building toolbox: ",
    "generating and executing: ",
    "pre-invocation hook: ",
    "A response attempt was discarded ",
    "A response attempt was blocked ",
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

pub(super) struct ProjectedNotification {
    pub(super) events: Vec<Value>,
    /// True when the notification carries active non-error turn progress
    /// (visible assistant text appended outside candidate error notices, or
    /// non-duplicate tool activity). Async session metadata updates stay false.
    pub(super) turn_progress: bool,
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
    /// Trailing candidate `"\n⚠ ..."` prompt error held back from live preview
    /// and durable text while waiting to see whether it ends the turn.
    pending_notice: String,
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
            pending_notice: String::new(),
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
            });
        }
        let Some(params) = notification.params.as_ref().and_then(Value::as_object) else {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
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
            });
        };
        let Some(kind) = update.get("sessionUpdate").and_then(Value::as_str) else {
            return Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
            });
        };

        match kind {
            "agent_message_chunk" => {
                let before_len = self.active_text.as_ref().map_or(0, |a| a.text.len());
                if let Some(delta) = extract_text_chunk(update) {
                    self.project_text_delta(delta)?;
                }
                let turn_progress = self.active_text.as_ref().is_some_and(|active| {
                    active.text.len() > before_len && !is_quota_notice_candidate(&active.text)
                });
                if turn_progress {
                    self.ends_with_quota_notice = false;
                }
                Ok(ProjectedNotification {
                    events: Vec::new(),
                    turn_progress,
                })
            }
            "tool_call" => {
                let (events, turn_progress) = self.handle_tool_call(update)?;
                Ok(ProjectedNotification {
                    events,
                    turn_progress,
                })
            }
            "tool_call_update" => {
                let (events, turn_progress) = self.handle_tool_call_update(update)?;
                Ok(ProjectedNotification {
                    events,
                    turn_progress,
                })
            }
            _ => Ok(ProjectedNotification {
                events: Vec::new(),
                turn_progress: false,
            }),
        }
    }

    pub(super) fn record_prompt_response(&mut self, result: &Value) -> Vec<Value> {
        let pending = std::mem::take(&mut self.pending_notice);
        if !pending.is_empty() {
            if result.get("stopReason").and_then(Value::as_str) == Some("end_turn")
                && let Some(detail) = terminal_notice_detail(&pending)
            {
                self.settled_executor_failure
                    .get_or_insert_with(|| classify_executor_error(detail));
            } else {
                self.append_text_delta(&pending);
            }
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

    pub(super) fn has_terminal_prompt_failure(&self) -> bool {
        self.settled_executor_failure.is_some() || self.ends_with_quota_notice
    }

    /// Finish after every prompt settled, accounting for failures that ACP
    /// reports as assistant text followed by a normal prompt response.
    pub(super) fn finish_settled(&mut self) -> (Vec<Value>, Option<CliFailureDiagnostic>) {
        self.release_pending_notice();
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

    /// Flush safe partial assistant text after a prompt JSON-RPC error, dropping
    /// any complete terminal notice so raw provider details do not leak.
    pub(super) fn flush_after_rpc_error(&mut self) -> Vec<Value> {
        if terminal_notice_detail(&self.pending_notice).is_some() {
            self.pending_notice.clear();
        } else {
            self.release_pending_notice();
        }
        self.flush_active_text().into_iter().collect()
    }

    pub(super) fn finish_rpc_error(
        &mut self,
        error: &JsonRpcError,
    ) -> (Vec<Value>, CliFailureDiagnostic) {
        let mut events = self.flush_after_rpc_error();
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
        let duplicate = self.completed_tools.contains(tool_call_id)
            || (!terminal && self.active_tools.contains(tool_call_id));
        if !duplicate || terminal_notice_detail(&self.pending_notice).is_none() {
            self.release_pending_notice();
        }
        let mut events = Vec::new();
        if let Some(text_event) = self.flush_active_text() {
            events.push(text_event);
        }
        if duplicate {
            return Ok((events, false));
        }
        // Fast tools can finish before ACP observes an in-progress snapshot, so
        // agy emits their first and only notification as a terminal `tool_call`.
        if !self.active_tools.remove(tool_call_id) {
            events.push(self.project_new_tool_use(tool_call_id, update)?);
        }
        if terminal {
            self.completed_tools.insert(tool_call_id.to_owned());
            events.push(project_tool_result(tool_call_id, status, update));
        } else {
            self.active_tools.insert(tool_call_id.to_owned());
        }
        self.ends_with_quota_notice = false;
        Ok((events, true))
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
        if self.completed_tools.contains(tool_call_id) {
            return Ok((Vec::new(), false));
        }
        let status = update.get("status").and_then(Value::as_str);
        if !is_terminal_tool_status(status) {
            return Ok((Vec::new(), true));
        }

        self.release_pending_notice();
        let mut events = Vec::new();
        if !self.active_tools.remove(tool_call_id) {
            if let Some(text_event) = self.flush_active_text() {
                events.push(text_event);
            }
            events.push(self.project_new_tool_use(tool_call_id, update)?);
        }
        self.completed_tools.insert(tool_call_id.to_owned());
        self.ends_with_quota_notice = false;
        events.push(project_tool_result(tool_call_id, status, update));
        Ok((events, true))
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

/// Match the complete notice, e.g. `⚠ Individual quota reached. Please upgrade
/// your subscription to increase your limits. Resets in 68h12m36s.`
fn is_quota_notice(text: &str) -> bool {
    text.trim()
        .strip_prefix(QUOTA_NOTICE_PREFIX)
        .and_then(|reset| reset.strip_suffix('.'))
        .is_some_and(is_reset_duration)
}

/// True while `text` can still end as Antigravity's standalone quota notice.
fn is_quota_notice_candidate(text: &str) -> bool {
    let trimmed = text.trim_start();
    if trimmed.is_empty() {
        return true;
    }
    if QUOTA_NOTICE_PREFIX.starts_with(trimmed) {
        return true;
    }
    let Some(rest) = trimmed.strip_prefix(QUOTA_NOTICE_PREFIX) else {
        return false;
    };
    let rest = rest.trim_end();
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

fn is_recognized_prompt_error(detail: &str) -> bool {
    if detail.is_empty() || detail.contains(TERMINAL_NOTICE_START) {
        return false;
    }
    if detail == "executor is not idle" {
        return true;
    }
    if let Some(rest) = detail.strip_prefix(PRE_INVOCATION_HOOK_STOP_PREFIX) {
        let rest = rest.strip_prefix('\n').unwrap_or(rest);
        return !rest.trim().is_empty() && !rest.contains('\n');
    }
    if PROMPT_ERROR_PREFIXES.iter().any(|prefix| {
        detail
            .strip_prefix(prefix)
            .is_some_and(is_valid_executor_error_body)
    }) {
        return true;
    }
    is_failed_to_prompt_error(detail)
        || is_http_error_detail(detail)
        || is_auth_expired_detail(detail)
}

fn is_valid_executor_error_body(body: &str) -> bool {
    if body.trim().is_empty() {
        return false;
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
    if "executor is not idle".starts_with(after_start) {
        return true;
    }
    if let Some(rest) = after_start.strip_prefix(PRE_INVOCATION_HOOK_STOP_PREFIX) {
        let rest = rest.strip_prefix('\n').unwrap_or(rest);
        return !rest.contains('\n');
    }
    if PRE_INVOCATION_HOOK_STOP_PREFIX.starts_with(after_start) {
        return true;
    }
    if PROMPT_ERROR_PREFIXES.iter().any(|prefix| {
        prefix.starts_with(after_start)
            || after_start
                .strip_prefix(prefix)
                .is_some_and(is_valid_executor_error_body_prefix)
    }) {
        return true;
    }
    if is_failed_to_prompt_error_prefix(after_start) {
        return true;
    }
    is_http_error_detail_prefix(after_start) || is_auth_expired_detail_prefix(after_start)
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
    if detail.contains('\n') {
        return false;
    }
    let Some(after_failed) = detail.strip_prefix("failed to ") else {
        return false;
    };
    let Some((action, rest)) = after_failed.split_once(": ") else {
        return false;
    };
    !rest.trim().is_empty() && is_valid_failed_to_action(action)
}

fn is_failed_to_prompt_error_prefix(after_start: &str) -> bool {
    if after_start.contains('\n') {
        return false;
    }
    if "failed to ".starts_with(after_start) {
        return true;
    }
    let Some(after_failed) = after_start.strip_prefix("failed to ") else {
        return false;
    };
    if let Some((action, _rest)) = after_failed.split_once(": ") {
        return is_valid_failed_to_action(action);
    }
    if let Some(action) = after_failed.strip_suffix(':') {
        return is_valid_failed_to_action(action);
    }
    after_failed.len() <= MAX_FAILED_TO_ACTION_BYTES
        && after_failed.bytes().all(is_failed_to_action_byte)
}

fn is_http_error_detail(detail: &str) -> bool {
    if detail.contains('\n') {
        return false;
    }
    let Some((status, message)) = detail
        .strip_prefix("Error ")
        .and_then(|http| http.split_once(", Message: "))
    else {
        return false;
    };
    status.len() == 3
        && status.bytes().all(|byte| byte.is_ascii_digit())
        && !message.trim().is_empty()
}

fn is_http_error_detail_prefix(after_start: &str) -> bool {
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
        return after_error.bytes().all(|byte| byte.is_ascii_digit());
    };
    if !status.bytes().all(|byte| byte.is_ascii_digit()) {
        return false;
    }
    ", Message: ".starts_with(rest) || rest.starts_with(", Message: ")
}

fn is_overload_503_message(message: &str) -> bool {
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

fn classify_executor_error(detail: &str) -> (Option<FailureReason>, &'static str) {
    let detail = detail.strip_prefix(EXECUTOR_ERROR_PREFIX).unwrap_or(detail);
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
            Some(529) => (
                Some(FailureReason::ProviderOverloaded),
                OVERLOADED_ERROR_MESSAGE,
            ),
            Some(503) if is_overload_503_message(message) => (
                Some(FailureReason::ProviderOverloaded),
                OVERLOADED_ERROR_MESSAGE,
            ),
            Some(500..=599) => (
                Some(FailureReason::ProviderServerError),
                "Antigravity's model provider returned a server error",
            ),
            _ => (None, EXECUTION_ERROR_MESSAGE),
        };
    }
    if starts_with_auth_expired(cause)
        || cause
            .strip_prefix("failed to ")
            .and_then(|after_failed| after_failed.split_once(": "))
            .is_some_and(|(action, rest)| {
                is_valid_failed_to_action(action) && starts_with_auth_expired(rest)
            })
    {
        (
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if cause.starts_with(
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
    if starts_with_auth_expired(&error.message) {
        (
            Some(FailureReason::ReconnectRequired),
            AUTHENTICATION_ERROR_MESSAGE,
        )
    } else if msg_lower.starts_with("authentication required")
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
