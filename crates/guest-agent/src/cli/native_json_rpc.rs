//! Incoming JSON-RPC wire models and validation for the native stdio clients.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Identifier on a native JSON-RPC message.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum JsonRpcId {
    /// Signed integer JSON-RPC ID.
    Number(i64),
    /// String JSON-RPC ID.
    String(String),
    /// Null JSON-RPC ID.
    Null,
}

/// Raw JSON-RPC error object.
#[derive(Debug, Clone, PartialEq)]
pub struct JsonRpcError {
    /// Integer error code.
    pub code: i64,
    /// Error message from the peer.
    pub message: String,
    /// Optional error data as received.
    pub data: Option<Value>,
}

impl JsonRpcError {
    /// Standard JSON-RPC rejections for a malformed request, unknown method or invalid params.
    pub(super) fn is_request_rejection(&self) -> bool {
        matches!(self.code, -32700 | -32602..=-32600)
    }

    /// Whether an unclassified RPC error carries explicit disk-exhaustion evidence
    /// in its message or diagnostic data fields (excluding echoed request params).
    pub(super) fn has_explicit_disk_full_signal(&self) -> bool {
        crate::failure_diagnostics::is_explicit_disk_full_message(&self.message)
            || self
                .data
                .as_ref()
                .is_some_and(json_value_contains_explicit_disk_full)
    }

    pub(super) fn disk_probe_policy(&self) -> crate::error::CliDiskProbe {
        use crate::error::CliDiskProbe;
        if self.is_request_rejection()
            || crate::failure_diagnostics::is_upstream_http_error_message(&self.message)
        {
            CliDiskProbe::Never
        } else if self.has_explicit_disk_full_signal() {
            CliDiskProbe::Always
        } else {
            CliDiskProbe::IfStderrExplicit
        }
    }
}

fn json_value_contains_explicit_disk_full(value: &Value) -> bool {
    match value {
        Value::String(text) => crate::failure_diagnostics::is_explicit_disk_full_message(text),
        Value::Array(items) => items.iter().any(json_value_contains_explicit_disk_full),
        // RPC data may echo request parameters, prompts, or tool output alongside
        // the error. Only follow diagnostic fields when descending into an object.
        Value::Object(entries) => [
            "error", "errors", "cause", "message", "detail", "details", "code", "errno", "reason",
        ]
        .iter()
        .filter_map(|key| entries.get(*key))
        .any(json_value_contains_explicit_disk_full),
        Value::Null | Value::Bool(_) | Value::Number(_) => false,
    }
}

impl std::fmt::Display for JsonRpcError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            formatter,
            "code={} message={}",
            self.code,
            bounded_text(&self.message, 240)
        )
    }
}

/// Raw JSON-RPC notification received from the peer.
#[derive(Debug, Clone, PartialEq)]
pub struct ServerNotification {
    /// Notification method.
    pub method: String,
    /// Optional notification params as received.
    pub params: Option<Value>,
}

/// Raw JSON-RPC request received from the peer.
#[derive(Debug, Clone, PartialEq)]
pub struct ServerRequest {
    /// Incoming request ID.
    pub id: JsonRpcId,
    /// Incoming request method.
    pub method: String,
    /// Optional request params as received.
    pub params: Option<Value>,
}

pub(super) enum IncomingMessage {
    Success { id: JsonRpcId, result: Value },
    Error { id: JsonRpcId, error: JsonRpcError },
    Notification(ServerNotification),
    Request(ServerRequest),
}

pub(super) enum ParseError {
    Malformed(serde_json::Error),
    NonObject,
    InvalidId,
    Envelope(&'static str),
}

pub(super) fn parse_message(line: &str) -> Result<IncomingMessage, ParseError> {
    let value: Value = serde_json::from_str(line).map_err(ParseError::Malformed)?;
    let Value::Object(mut fields) = value else {
        return Err(ParseError::NonObject);
    };

    if fields.contains_key("method") {
        if fields.contains_key("result") || fields.contains_key("error") {
            return Err(ParseError::Envelope(
                "request or notification contains response fields",
            ));
        }
        let Some(Value::String(method)) = fields.remove("method") else {
            return Err(ParseError::Envelope("method must be a string"));
        };
        let params = fields.remove("params");
        if let Some(id_value) = fields.remove("id") {
            return Ok(IncomingMessage::Request(ServerRequest {
                id: parse_id(id_value)?,
                method,
                params,
            }));
        }
        return Ok(IncomingMessage::Notification(ServerNotification {
            method,
            params,
        }));
    }

    let id = parse_id(
        fields
            .remove("id")
            .ok_or(ParseError::Envelope("message has neither id nor method"))?,
    )?;
    match (fields.remove("result"), fields.remove("error")) {
        (Some(result), None) => Ok(IncomingMessage::Success { id, result }),
        (None, Some(error)) => Ok(IncomingMessage::Error {
            id,
            error: parse_error_object(error)?,
        }),
        (Some(_), Some(_)) => Err(ParseError::Envelope(
            "response contains both result and error",
        )),
        (None, None) => Err(ParseError::Envelope(
            "response contains neither result nor error",
        )),
    }
}

fn parse_id(value: Value) -> Result<JsonRpcId, ParseError> {
    match value {
        Value::Number(number) => number
            .as_i64()
            .map(JsonRpcId::Number)
            .ok_or(ParseError::InvalidId),
        Value::String(value) => Ok(JsonRpcId::String(value)),
        Value::Null => Ok(JsonRpcId::Null),
        _ => Err(ParseError::InvalidId),
    }
}

fn parse_error_object(value: Value) -> Result<JsonRpcError, ParseError> {
    let Value::Object(mut fields) = value else {
        return Err(ParseError::Envelope("error response must be an object"));
    };
    let code = fields
        .remove("code")
        .and_then(|value| value.as_i64())
        .ok_or(ParseError::Envelope(
            "error response must contain an integer code",
        ))?;
    let Some(Value::String(message)) = fields.remove("message") else {
        return Err(ParseError::Envelope(
            "error response must contain a string message",
        ));
    };
    Ok(JsonRpcError {
        code,
        message,
        data: fields.remove("data"),
    })
}

pub(super) fn bounded_method_name(method: &str) -> String {
    bounded_text(method, 120)
}

fn bounded_text(text: &str, max_chars: usize) -> String {
    let mut chars = text.chars();
    let bounded = chars.by_ref().take(max_chars).collect::<String>();
    if chars.next().is_some() {
        format!("{bounded}...")
    } else {
        bounded
    }
}
