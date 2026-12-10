//! Shared strict envelope for assignment-bound authority invalidation events.

use runner_types::ids::RunId;
use serde_json::Value;
use uuid::Uuid;

pub(crate) struct Notification {
    pub(crate) run: RunId,
    pub(crate) connection: Option<Uuid>,
}

pub(crate) fn parse(data: &Value) -> Option<Notification> {
    let (run, connection) = parse_scope(data, "connectionId")?;
    Some(Notification { run, connection })
}

pub(crate) fn parse_scope(data: &Value, scope_key: &str) -> Option<(RunId, Option<Uuid>)> {
    let data = data.as_object()?;
    if data.len() != 2 {
        return None;
    }
    let run = data.get("runId")?.as_str()?.parse().ok()?;
    // Only an explicit null in the exact event envelope selects the whole Run.
    let scope = match data.get(scope_key)? {
        Value::Null => None,
        Value::String(value) => Some(value.parse().ok()?),
        _ => return None,
    };
    Some((run, scope))
}
