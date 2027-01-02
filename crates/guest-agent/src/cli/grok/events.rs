//! Map only the selected session's ACP updates to Guest messages.

use guest_contracts::diagnostics::{FailureDetailSource, FailureReason};
use serde_json::{Value, json};

use crate::cli::CliFailureDiagnostic;
use crate::cli::acp::{AcpNotification, JsonRpcError, ToolCalls, extract_text_chunk};
use crate::cli::session_output::{AssistantTextStream, SessionOutputSender};
use crate::error::AgentError;

pub(super) struct Messages<'a> {
    model: &'a str,
    run_id: &'a str,
    pub(super) session: String,
    output: Option<SessionOutputSender>,
    preview: Option<AssistantTextStream>,
    text: String,
    last_text: String,
    next_message: u64,
    last_text_sequence: Option<u64>,
    defer_preview: bool,
    tools: ToolCalls,
}

impl<'a> Messages<'a> {
    pub(super) fn new(
        model: &'a str,
        run_id: &'a str,
        output: Option<SessionOutputSender>,
    ) -> Self {
        Self {
            model,
            run_id,
            session: String::new(),
            output,
            preview: None,
            text: String::new(),
            last_text: String::new(),
            next_message: 0,
            last_text_sequence: None,
            defer_preview: false,
            tools: ToolCalls::default(),
        }
    }

    pub(super) fn start(&mut self, session: String) -> Value {
        self.session = session;
        json!({"type":"system", "subtype":"init", "session_id":self.session, "model":self.model})
    }

    pub(super) fn project(
        &mut self,
        notification: AcpNotification,
    ) -> Result<Vec<Value>, AgentError> {
        let mut events = Vec::new();
        let Some(params) = notification.params else {
            return Ok(events);
        };
        // Grok mirrors turn completion, tool deltas and queue entries on
        // extension methods. They are not another source of assistant text.
        if params.get("sessionId").and_then(Value::as_str) != Some(&self.session) {
            return Ok(events);
        }
        let Some(update) = params.get("update").and_then(Value::as_object) else {
            return Ok(events);
        };
        let kind = update.get("sessionUpdate").and_then(Value::as_str);
        let method = notification.method.as_str();
        match (method, kind) {
            ("_x.ai/session_notification", Some("retry_state"))
                if update.get("type").and_then(Value::as_str) == Some("retrying")
                    && self.accept_text_event(&params)? =>
            {
                // The previous attempt never committed a message. Retain the
                // preview ID so the eventual durable text reconciles it.
                self.defer_preview = self.preview.is_some();
                self.text.clear();
            }
            ("session/update", Some("agent_message_chunk"))
                if self.accept_text_event(&params)? =>
            {
                if let Some(delta) = extract_text_chunk(update).filter(|text| !text.is_empty()) {
                    self.text.push_str(delta);
                    if !self.defer_preview
                        && let Some(output) = &self.output
                    {
                        self.preview
                            .get_or_insert_with(|| AssistantTextStream::new(output.clone()))
                            .push(0, delta);
                    }
                }
            }
            ("session/update", Some("tool_call" | "tool_call_update")) => {
                let name = update.get("title").and_then(Value::as_str);
                let tool = self
                    .tools
                    .project(update, kind == Some("tool_call_update"), name)?;
                if tool.started {
                    events.extend(self.flush());
                }
                if let Some(call) = tool.call {
                    events.push(self.assistant(call));
                }
                events.extend(tool.result);
            }
            _ => {}
        }
        Ok(events)
    }

    // The pinned CLI numbers both methods as <sessionId>-<sequence>. A retry
    // can overtake buffered text from the failed attempt on stdout. Reject
    // that late text as well as replays of either kind, even across prompts.
    fn accept_text_event(&mut self, params: &Value) -> Result<bool, AgentError> {
        let sequence = params
            .pointer("/_meta/eventId")
            .and_then(Value::as_str)
            .and_then(|id| id.strip_prefix(self.session.as_str())?.strip_prefix('-'))
            .and_then(|value| value.parse::<u64>().ok())
            .ok_or_else(|| AgentError::Execution("Invalid Grok text event ID".into()))?;
        if self.last_text_sequence.is_some_and(|last| sequence <= last) {
            return Ok(false);
        }
        self.last_text_sequence = Some(sequence);
        Ok(true)
    }

    fn assistant(&mut self, block: Value) -> Value {
        self.next_message += 1;
        json!({"type":"assistant","message":{
            "id":format!("grok-{}-{}", self.run_id, self.next_message),
            "role":"assistant","model":self.model,"content":[block]
        }})
    }

    pub(super) fn flush(&mut self) -> Option<Value> {
        self.defer_preview = false;
        let preview = self.preview.take();
        if self.text.is_empty() {
            return None;
        }
        self.last_text = std::mem::take(&mut self.text);
        let block = json!({"type":"text","text":self.last_text});
        let mut event = self.assistant(block);
        if let (Some(preview), Some(fields)) = (preview, event.as_object_mut()) {
            fields.insert(
                "runEventId".into(),
                json!(format!("{}:0", preview.finish())),
            );
        }
        Some(event)
    }

    pub(super) fn result(&self, failure: Option<&CliFailureDiagnostic>) -> Value {
        let mut event = json!({
            "type":"result",
            "subtype": if failure.is_some() {"error"} else {"success"},
            "is_error":failure.is_some(),
            "result":failure.map_or(&self.last_text, |f| &f.message),
            "session_id":self.session,
        });
        if let Some(reason) = failure.and_then(|f| f.failure_reason)
            && let Some(fields) = event.as_object_mut()
        {
            fields.insert("failureReason".into(), json!(reason));
        }
        event
    }
}

pub(super) fn failure(message: &str, reason: Option<FailureReason>) -> CliFailureDiagnostic {
    CliFailureDiagnostic {
        message: message.into(),
        source: FailureDetailSource::GrokResult,
        failure_reason: reason,
        codex_failure: None,
        antigravity_failure: None,
    }
}

// Grok flattens provider codes and private text into the same message. Only
// translate a known final WKE marker to a static hint. It cannot drive recovery.
fn forbidden_message(method: &str, error: &JsonRpcError) -> &'static str {
    const FORBIDDEN: &str = "Grok rejected the request (HTTP 403)";
    if method != "session/prompt" || error.code != -32603 {
        return FORBIDDEN;
    }
    let marker = error
        .data
        .as_ref()
        .and_then(|data| data.get("message"))
        .and_then(Value::as_str)
        .and_then(|message| message.strip_prefix("API error (status 403 Forbidden): "))
        .and_then(|detail| detail.split_once("[WKE="))
        .filter(|(prefix, _)| prefix.is_empty() || prefix.ends_with(' '))
        .and_then(|(_, marker)| marker.strip_suffix(']'));
    match marker {
        Some("unauthorized:oauth2-auth-required") => {
            "Grok rejected the request (HTTP 403, OAuth2 required)"
        }
        Some("permissions:team-member-missing-acl") => {
            "Grok rejected the request (HTTP 403, missing team permission)"
        }
        Some("subscription:free-usage-exhausted") => {
            "Grok rejected the request (HTTP 403, free usage exhausted)"
        }
        _ => FORBIDDEN,
    }
}

// The CLI can return -32603 with an upstream status even on process exit 0.
// Never expose its message or data, which can contain user and account details.
pub(super) fn rpc_failure(method: &str, error: &JsonRpcError) -> CliFailureDiagnostic {
    let data = error.data.as_ref();
    let status = data
        .and_then(|d| d.get("http_status"))
        .and_then(Value::as_u64);
    let code = data.and_then(|d| d.get("code")).and_then(Value::as_str);
    let (message, reason) = match status {
        Some(401) => (
            "Grok authentication failed",
            FailureReason::InvalidCredentials,
        ),
        _ if error.code == -32000 => (
            "Grok requires authentication",
            FailureReason::InvalidCredentials,
        ),
        _ if matches!(
            code,
            Some("quota_exceeded" | "insufficient_quota" | "usage_limit_exceeded")
        ) =>
        {
            ("Grok usage limit reached", FailureReason::UsageLimit)
        }
        Some(402) => (
            "Grok reported insufficient credits",
            FailureReason::ProviderInsufficientCredits,
        ),
        Some(403) => (
            forbidden_message(method, error),
            FailureReason::ProviderBadRequest,
        ),
        Some(429) => (
            "Grok rate limited the request",
            FailureReason::ProviderRateLimited,
        ),
        _ if error.code == -32003 => (
            "Grok rate limited the request",
            FailureReason::ProviderRateLimited,
        ),
        Some(500..=599) => ("Grok service error", FailureReason::ProviderServerError),
        Some(400..=499) => (
            "Grok rejected the request",
            FailureReason::ProviderBadRequest,
        ),
        _ => return failure("Grok reported an execution error", None),
    };
    failure(message, Some(reason))
}
