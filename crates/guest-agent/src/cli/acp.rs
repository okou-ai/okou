//! Guest delivery and process setup shared by native ACP agents.

mod client;

use std::collections::HashMap;
use std::path::Path;

use serde_json::{Map, Value, json};

use super::event_delivery::EventDeliverySender;
use super::{
    CliEventIngestor, CliEventPipeline, CliExecutionControls, CliExecutionResult, CliRuntimeConfig,
    HeartbeatMonitor, JsonlResultSummary, ParsedEventAction, antigravity, child_env, grok,
    session_output, user_env_value,
};
use crate::env::Framework;
use crate::error::AgentError;
use crate::http::HttpClient;

pub(super) use client::{
    AcpClient, AcpConfig, AcpError, AcpIncoming, AcpNotification, JsonRpcError,
};

pub(super) async fn execute(
    mut heartbeat: HeartbeatMonitor,
    http: HttpClient,
    controls: CliExecutionControls<'_>,
    runtime: &CliRuntimeConfig<'_>,
) -> Result<CliExecutionResult, AgentError> {
    let mut pipeline =
        CliEventPipeline::start(runtime, controls.session_metadata.clone(), &http, 0, None)?;
    let sink = EventSink {
        ingestor: &mut pipeline.ingestor,
        should_send_events: http.has_api(),
        event_tx: pipeline.delivery.sender(),
    };
    let output = session_output::start(
        runtime.skip_session_output || !http.has_api(),
        &runtime.run_id,
        user_env_value(runtime.user_env, "OKOU_CHAT_THREAD_ID"),
        session_output::FirstSessionOutputTiming {
            api_start_time: runtime.api_start_time.to_string(),
            ..Default::default()
        },
    );

    let result = if runtime.framework == Framework::Grok {
        grok::execute(&mut heartbeat, sink, output, controls, runtime).await
    } else {
        antigravity::execute(&mut heartbeat, sink, output, controls, runtime).await
    };
    pipeline.delivery.finish_execution(result).await
}

pub(super) struct EventSink<'a, 'startup> {
    pub(super) ingestor: &'a mut CliEventIngestor<'startup>,
    should_send_events: bool,
    event_tx: &'a EventDeliverySender,
}

impl EventSink<'_, '_> {
    pub(super) async fn ingest(&mut self, event: Value) -> Result<(), AgentError> {
        let action = self.ingestor.begin_event(&event, self.ingestor.framework);
        if matches!(action, ParsedEventAction::Forward) {
            self.ingestor
                .enqueue_event(event, self.should_send_events, self.event_tx)?;
        }
        Ok(())
    }

    pub(super) async fn ingest_all(&mut self, events: Vec<Value>) -> Result<(), AgentError> {
        for event in events {
            self.ingest(event).await?;
        }
        Ok(())
    }

    pub(super) async fn emit_terminal_events(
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

pub(super) fn child_env_values(
    mut child_env_values: Vec<(String, String)>,
    tool_placement_env: Option<(&'static str, String)>,
) -> Result<Vec<(String, String)>, AgentError> {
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
            "ACP child environment is missing PATH".into(),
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

pub(super) fn prompt_params(session_id: &str, text: &str) -> Value {
    json!({
        "sessionId": session_id,
        "prompt": [{
            "type": "text",
            "text": text,
        }],
    })
}

pub(super) fn extract_text_chunk(update: &Map<String, Value>) -> Option<&str> {
    let content = update.get("content")?.as_object()?;
    if content.get("type").and_then(Value::as_str) != Some("text") {
        return None;
    }
    content.get("text").and_then(Value::as_str)
}

const MAX_TOOL_CALLS: usize = 65_536;

#[derive(Default)]
pub(super) struct ToolCalls(HashMap<String, ToolState>);

#[derive(Clone, Copy, PartialEq, Eq)]
enum ToolState {
    PendingUse,
    Active,
    Completed,
}

#[derive(Default)]
pub(super) struct ToolEvents {
    pub(super) started: bool,
    pub(super) call: Option<Value>,
    pub(super) result: Option<Value>,
}

impl ToolCalls {
    /// A progress update may precede the call, or a fast tool may send
    /// completion first. Emit each use and result at most once per call ID.
    pub(super) fn project(
        &mut self,
        update: &Map<String, Value>,
        is_update: bool,
        name: Option<&str>,
    ) -> Result<ToolEvents, AgentError> {
        let id = update
            .get("toolCallId")
            .and_then(Value::as_str)
            .ok_or_else(|| AgentError::Execution("Missing ACP tool call ID".into()))?;
        let existing = self.0.get(id).copied();
        if existing == Some(ToolState::Completed) {
            return Ok(ToolEvents::default());
        }
        if existing.is_none() && self.0.len() >= MAX_TOOL_CALLS {
            return Err(AgentError::Execution(
                "ACP tool call count exceeded the guest limit".into(),
            ));
        }
        let mut events = ToolEvents {
            started: existing.is_none(),
            ..Default::default()
        };
        let status = update.get("status").and_then(Value::as_str);
        let terminal = matches!(status, Some("completed" | "failed"));
        let active = existing == Some(ToolState::Active);
        if !terminal && (is_update || active) {
            if events.started {
                self.0.insert(id.to_owned(), ToolState::PendingUse);
            }
            return Ok(events);
        }
        if !active {
            let name = name.ok_or_else(|| AgentError::Execution("Missing ACP tool name".into()))?;
            let input = update
                .get("rawInput")
                .or_else(|| update.get("args"))
                .cloned()
                .unwrap_or_else(|| json!({}));
            events.call = Some(json!({"type":"tool_use","id":id,"name":name,"input":input}));
        }
        let state = if terminal {
            events.result = Some(project_tool_result(id, status, update));
            ToolState::Completed
        } else {
            ToolState::Active
        };
        self.0.insert(id.to_owned(), state);
        Ok(events)
    }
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
        if let Some(output) = raw.pointer("/output/OkayOutput").and_then(Value::as_str) {
            return output.to_owned();
        }
        if let Some(error_msg) = raw.get("error").and_then(Value::as_str) {
            return error_msg.to_owned();
        }
        // Grok returns native search text in the WebSearch variant.
        if !is_error
            && raw.get("type").and_then(Value::as_str) == Some("WebSearch")
            && let Some(text) = raw.get("content").and_then(Value::as_str)
        {
            return text.to_owned();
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
