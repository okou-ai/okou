//! App-server outgoing message shapes and inbound protocol diagnostics.

use serde_json::{Value, json};

use crate::cli::native_json_rpc::{IncomingMessage, JsonRpcId, ParseError, parse_message};

use super::CodexAppServerError;

pub(super) fn outgoing_request(id: &JsonRpcId, method: &str, params: Value) -> Value {
    json!({
        "id": id,
        "method": method,
        "params": params,
    })
}

pub(super) fn outgoing_notification(method: &str, params: Value) -> Value {
    if params.is_null() {
        json!({ "method": method })
    } else {
        json!({
            "method": method,
            "params": params,
        })
    }
}

pub(super) fn parse_incoming_message(line: &str) -> Result<IncomingMessage, CodexAppServerError> {
    parse_message(line).map_err(|error| {
        CodexAppServerError::Protocol(match error {
            ParseError::Malformed(error) => {
                format!(
                    "malformed app-server stdout JSON: {error}; line_bytes={}",
                    line.len()
                )
            }
            ParseError::NonObject => "message has neither id nor method".into(),
            ParseError::InvalidId => {
                "app-server message id must be an integer, string, or null".into()
            }
            ParseError::Envelope(reason) => reason.into(),
        })
    })
}
