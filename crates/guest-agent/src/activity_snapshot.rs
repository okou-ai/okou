//! Local bounded activity snapshot maintained by the guest agent.
//!
//! Mirrors `turbo/apps/api/src/lib/run-activity.ts` so the Runner can serve live
//! run activity on demand over vsock. Every run uses the same allowlist for HTTP
//! event delivery. Debug runs also send diagnostic events to the Runner over RPC.

use std::collections::BTreeMap;
use std::path::PathBuf;

use guest_contracts::runtime_paths::{
    PrivateFileReplacementTarget, replace_private_atomic_ephemeral,
};
use guest_telemetry::log_warn;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};

const LOG_TAG: &str = "sandbox:guest-agent";

/// Maximum number of retained recent activity entries.
pub const ACTIVITY_ENTRY_LIMIT: usize = 16;
/// Maximum UTF-8 byte budget for the serialized activity entries array.
pub const ACTIVITY_BYTE_LIMIT: usize = 16 * 1024;
/// Maximum Unicode scalar value count for any excerpt string.
pub const ACTIVITY_EXCERPT_LIMIT: usize = 700;
/// Maximum Unicode scalar value count for an entry's tool/action name.
pub const ACTIVITY_NAME_LIMIT: usize = 100;
/// Maximum Unicode scalar value count for an entry's tool call id.
pub const ACTIVITY_CALL_ID_LIMIT: usize = 160;

/// Public activity entry classification.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ActivityEntryKind {
    Message,
    Tool,
    Result,
}

/// One bounded, normalized public activity entry.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityEntry {
    pub sequence: u32,
    pub index: usize,
    pub kind: ActivityEntryKind,
    pub name: String,
    pub call_id: String,
    pub excerpt: String,
}

/// Persisted snapshot written atomically to `<runtime_dir>/activity-snapshot.json`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivitySnapshot {
    pub revision: String,
    pub entries: Vec<ActivityEntry>,
}

/// Bound a projected string by Unicode scalar values, dropping NUL bytes
/// (`U+0000`) which PostgreSQL rejects in `jsonb`. Rust `char` values are
/// guaranteed to exclude UTF-16 surrogates.
pub fn bounded_text(value: &str, limit: usize) -> String {
    non_nul_chars(value).take(limit).collect()
}

fn non_nul_chars(value: &str) -> impl Iterator<Item = char> {
    value.chars().filter(|&ch| ch != '\0')
}

fn is_redacted_key(key: &str) -> bool {
    let lower = key.to_ascii_lowercase();
    lower.contains("secret")
        || lower.contains("token")
        || lower.contains("password")
        || lower.contains("authorization")
        || lower.contains("apikey")
        || lower.contains("api_key")
        || lower.contains("api-key")
        || lower.contains("cookie")
}

fn bounded_value(value: &Value, depth: usize) -> Value {
    match value {
        Value::String(text) => Value::String(bounded_text(text, ACTIVITY_EXCERPT_LIMIT)),
        Value::Number(_) | Value::Bool(_) | Value::Null => value.clone(),
        Value::Array(items) => {
            if depth >= 3 {
                return Value::String("[truncated]".to_string());
            }
            Value::Array(
                items
                    .iter()
                    .take(16)
                    .map(|item| bounded_value(item, depth + 1))
                    .collect(),
            )
        }
        Value::Object(map) => {
            if depth >= 3 {
                return Value::String("[truncated]".to_string());
            }
            let mut entries: Vec<(&String, &Value)> = map.iter().collect();
            entries.sort_by_key(|(left, _)| *left);
            let mut out = Map::new();
            for (key, item) in entries.into_iter().take(16) {
                let sanitized_key = bounded_text(key, ACTIVITY_EXCERPT_LIMIT);
                let sanitized_value = if is_redacted_key(key) {
                    Value::String("[redacted]".to_string())
                } else {
                    bounded_value(item, depth + 1)
                };
                out.insert(sanitized_key, sanitized_value);
            }
            Value::Object(out)
        }
    }
}

fn excerpt_value(value: Option<&Value>) -> String {
    match value {
        Some(Value::String(text)) => bounded_text(text, ACTIVITY_EXCERPT_LIMIT),
        Some(other) => {
            let serialized = serde_json::to_string(&bounded_value(other, 0)).unwrap_or_default();
            bounded_text(&serialized, ACTIVITY_EXCERPT_LIMIT)
        }
        None => "{}".to_string(),
    }
}

fn tool_result_excerpt(content: Option<&Value>) -> String {
    let Some(Value::Array(parts)) = content else {
        return text_field(content);
    };
    let texts = parts.iter().filter_map(|part| {
        if part.get("type")?.as_str()? != "text" {
            return None;
        }
        part.get("text")?.as_str()
    });
    let mut excerpt = String::new();
    let mut remaining = ACTIVITY_EXCERPT_LIMIT;
    // Prefix each text part, even an empty one, then skip the first separator.
    for chunk in texts.flat_map(|text| ["\n", text]).skip(1) {
        excerpt.reserve(chunk.len().min(remaining));
        for ch in non_nul_chars(chunk) {
            excerpt.push(ch);
            remaining -= 1;
            if remaining == 0 {
                return excerpt;
            }
        }
    }
    excerpt
}

fn text_field(value: Option<&Value>) -> String {
    match value.and_then(Value::as_str) {
        Some(text) => bounded_text(text, ACTIVITY_EXCERPT_LIMIT),
        None => String::new(),
    }
}

fn project_event(sequence: u32, event: &Value) -> Vec<ActivityEntry> {
    let mut entries = Vec::new();
    let mut add = |index: usize,
                   kind: ActivityEntryKind,
                   name: Option<&Value>,
                   call_id: Option<&Value>,
                   excerpt: String| {
        let name_is_str = name.and_then(Value::as_str).is_some();
        if !excerpt.is_empty() || name_is_str {
            entries.push(ActivityEntry {
                sequence,
                index,
                kind,
                name: bounded_text(&text_field(name), ACTIVITY_NAME_LIMIT),
                call_id: bounded_text(&text_field(call_id), ACTIVITY_CALL_ID_LIMIT),
                excerpt,
            });
            if entries.len() > ACTIVITY_ENTRY_LIMIT {
                entries.remove(0);
            }
        }
    };

    let Some(event_type) = event.get("type").and_then(Value::as_str) else {
        return entries;
    };

    if matches!(event_type, "assistant" | "user")
        && let Some(blocks) = event
            .get("message")
            .and_then(|message| message.get("content"))
            .and_then(Value::as_array)
    {
        for (index, block) in blocks.iter().enumerate() {
            let Some(block_type) = block.get("type").and_then(Value::as_str) else {
                continue;
            };
            if event_type == "assistant"
                && block_type == "text"
                && block
                    .get("text")
                    .and_then(Value::as_str)
                    .is_some_and(|text| !text.trim().is_empty())
            {
                add(
                    index,
                    ActivityEntryKind::Message,
                    None,
                    None,
                    excerpt_value(block.get("text")),
                );
            } else if event_type == "assistant" && block_type == "tool_use" {
                add(
                    index,
                    ActivityEntryKind::Tool,
                    block.get("name"),
                    block.get("id"),
                    excerpt_value(block.get("input")),
                );
            } else if block_type == "tool_result" {
                add(
                    index,
                    ActivityEntryKind::Result,
                    None,
                    block.get("tool_use_id"),
                    tool_result_excerpt(block.get("content")),
                );
            }
        }
    }

    if matches!(
        event_type,
        "item.started" | "item.updated" | "item.completed"
    ) && let Some(item) = event.get("item").and_then(Value::as_object)
    {
        let item_type = item.get("type").and_then(Value::as_str);
        match item_type {
            Some("agent_message") if item.get("text").and_then(Value::as_str).is_some() => {
                add(
                    0,
                    ActivityEntryKind::Message,
                    None,
                    None,
                    excerpt_value(item.get("text")),
                );
            }
            Some("command_execution") => {
                let name = Value::String("command".to_string());
                add(
                    0,
                    ActivityEntryKind::Tool,
                    Some(&name),
                    item.get("id"),
                    excerpt_value(item.get("command")),
                );
            }
            Some("mcp_tool_call" | "function_call") => {
                let name = item.get("tool").or_else(|| item.get("name"));
                add(
                    0,
                    ActivityEntryKind::Tool,
                    name,
                    item.get("id"),
                    excerpt_value(item.get("arguments")),
                );
            }
            Some("function_call_output") => {
                add(
                    0,
                    ActivityEntryKind::Result,
                    item.get("name"),
                    item.get("id"),
                    excerpt_value(item.get("output")),
                );
            }
            Some("web_search") => {
                let name = Value::String("search".to_string());
                add(
                    0,
                    ActivityEntryKind::Tool,
                    Some(&name),
                    item.get("id"),
                    excerpt_value(item.get("query")),
                );
            }
            _ => {}
        }
    }

    entries
}

/// Reserve whitespace expansion matching PostgreSQL's `jsonb::text` representation.
fn storage_bytes(entries: &[ActivityEntry]) -> usize {
    let formatter = serde_json::ser::PrettyFormatter::with_indent(b" ");
    let mut buffer = Vec::new();
    let mut serializer = serde_json::Serializer::with_formatter(&mut buffer, formatter);
    if entries.serialize(&mut serializer).is_ok() {
        buffer.len()
    } else {
        serde_json::to_vec(entries).map_or(usize::MAX, |bytes| bytes.len())
    }
}

/// Compute the deterministic revision hash for an ordered activity list.
pub fn compute_revision(entries: &[ActivityEntry]) -> String {
    if entries.is_empty() {
        return "empty".to_string();
    }
    let serialized = serde_json::to_string(entries).unwrap_or_default();
    hex::encode(Sha256::digest(serialized.as_bytes()))
}

/// In-memory ring buffer + best-effort atomic disk writer for run activity.
pub struct ActivitySnapshotStore {
    entries: BTreeMap<(u32, usize), ActivityEntry>,
    revision: String,
    path: Option<PathBuf>,
}

impl ActivitySnapshotStore {
    /// Create a new empty activity store optionally backed by an atomic file.
    pub fn new(path: Option<PathBuf>) -> Self {
        Self {
            entries: BTreeMap::new(),
            revision: "empty".to_string(),
            path,
        }
    }

    /// Project a canonical event into the ring buffer and persist
    /// atomically whenever the snapshot revision changes.
    pub fn record_event(&mut self, sequence: u32, event: &Value) {
        let projected = project_event(sequence, event);
        if projected.is_empty() {
            return;
        }
        for entry in projected {
            let key = (entry.sequence, entry.index);
            let replace = match self.entries.get(&key) {
                None => true,
                Some(prior) => {
                    let next_json = serde_json::to_string(&entry).unwrap_or_default();
                    let prior_json = serde_json::to_string(prior).unwrap_or_default();
                    next_json < prior_json
                }
            };
            if replace {
                self.entries.insert(key, entry);
            }
            while self.entries.len() > ACTIVITY_ENTRY_LIMIT {
                self.entries.pop_first();
            }
        }
        let mut merged: Vec<ActivityEntry> = self.entries.values().cloned().collect();
        while storage_bytes(&merged) > ACTIVITY_BYTE_LIMIT && !merged.is_empty() {
            let removed = merged.remove(0);
            self.entries.remove(&(removed.sequence, removed.index));
        }

        let next_revision = compute_revision(&merged);
        if next_revision == self.revision {
            return;
        }
        self.revision = next_revision;
        if let Some(path) = &self.path {
            let snapshot = ActivitySnapshot {
                revision: self.revision.clone(),
                entries: merged,
            };
            match serde_json::to_vec(&snapshot) {
                Ok(bytes) => {
                    // Readers need a complete snapshot while this VM is live.
                    if let Err(error) = replace_private_atomic_ephemeral(
                        path,
                        &bytes,
                        PrivateFileReplacementTarget::ReplaceFinalEntry,
                    ) {
                        log_warn!(
                            LOG_TAG,
                            "Failed to persist local activity snapshot: {error}"
                        );
                    }
                }
                Err(error) => {
                    log_warn!(
                        LOG_TAG,
                        "Failed to serialize local activity snapshot: {error}"
                    );
                }
            }
        }
    }

    /// Return the current snapshot in memory.
    pub fn snapshot(&self) -> ActivitySnapshot {
        ActivitySnapshot {
            revision: self.revision.clone(),
            entries: self.entries.values().cloned().collect(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn redacts_secret_keys_truncates_depth_and_strips_nul() {
        let mut store = ActivitySnapshotStore::new(None);
        store.record_event(
            1,
            &json!({
                "type": "assistant",
                "message": {
                    "content": [
                        { "type": "thinking", "thinking": "PRIVATE_REASONING" },
                        {
                            "type": "tool_use",
                            "id": "call-1\u{0000}tail",
                            "name": "search",
                            "input": {
                                "query": "launch\u{0000}checklist",
                                "api_key": "PRIVATE_KEY",
                                "Authorization": "Bearer secret",
                                "nested": { "a": { "b": { "c": "too-deep" } } }
                            }
                        }
                    ]
                }
            }),
        );
        let snap = store.snapshot();
        assert_ne!(snap.revision, "empty");
        assert_eq!(snap.entries.len(), 1);
        let entry = &snap.entries[0];
        assert_eq!(entry.kind, ActivityEntryKind::Tool);
        assert_eq!(entry.name, "search");
        assert_eq!(entry.call_id, "call-1tail");
        assert!(!entry.excerpt.contains('\0'));
        assert!(!entry.excerpt.contains("PRIVATE_"));
        assert!(entry.excerpt.contains("[redacted]"));
        assert!(entry.excerpt.contains("[truncated]"));
        assert!(entry.excerpt.contains("launchchecklist"));
    }

    #[test]
    fn enforces_entry_count_and_byte_bounds_and_writes_atomically() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("activity-snapshot.json");
        let mut store = ActivitySnapshotStore::new(Some(path.clone()));
        for seq in 0..30u32 {
            store.record_event(
                seq,
                &json!({
                    "type": "assistant",
                    "message": {
                        "content": [{
                            "type": "tool_use",
                            "id": format!("call-{seq}"),
                            "name": "bash",
                            "input": { "command": "界".repeat(1000) }
                        }]
                    }
                }),
            );
        }
        let snap = store.snapshot();
        assert!(snap.entries.len() <= ACTIVITY_ENTRY_LIMIT);
        assert!(storage_bytes(&snap.entries) <= ACTIVITY_BYTE_LIMIT);
        assert_eq!(snap.entries.last().unwrap().sequence, 29);
        assert!(
            snap.entries
                .iter()
                .all(|entry| entry.excerpt.chars().count() <= ACTIVITY_EXCERPT_LIMIT)
        );

        let disk_bytes = std::fs::read(&path).unwrap();
        let disk_snap: ActivitySnapshot = serde_json::from_slice(&disk_bytes).unwrap();
        assert_eq!(disk_snap, snap);
    }

    #[test]
    fn projects_codex_and_tool_results_excluding_images_and_reasoning() {
        let mut store = ActivitySnapshotStore::new(None);
        store.record_event(
            0,
            &json!({
                "type": "item.started",
                "item": { "id": "cmd-1", "type": "command_execution", "command": "ls -la" }
            }),
        );
        store.record_event(
            1,
            &json!({
                "type": "item.completed",
                "item": { "id": "r-1", "type": "reasoning", "text": "PRIVATE_REASONING" }
            }),
        );
        store.record_event(
            2,
            &json!({
                "type": "user",
                "message": {
                    "content": [{
                        "type": "tool_result",
                        "tool_use_id": "cmd-1",
                        "content": [
                            { "type": "text", "text": "README.md" },
                            { "type": "image", "source": { "data": "PRIVATE_IMAGE" } }
                        ]
                    }]
                }
            }),
        );
        let snap = store.snapshot();
        assert_eq!(snap.entries.len(), 2);
        assert_eq!(snap.entries[0].sequence, 0);
        assert_eq!(snap.entries[0].name, "command");
        assert_eq!(snap.entries[1].sequence, 2);
        assert_eq!(snap.entries[1].excerpt, "README.md");
        let serialized = serde_json::to_string(&snap).unwrap();
        assert!(!serialized.contains("PRIVATE_"));
    }

    #[test]
    fn tool_result_parts_match_the_same_text_at_the_excerpt_limit() {
        let snapshot = |content: Value| {
            let result = Value::from_iter([
                ("type", Value::from("tool_result")),
                ("tool_use_id", Value::from("call-1")),
                ("content", content),
            ]);
            let message = Value::from_iter([("content", Value::Array(vec![result]))]);
            let event = Value::from_iter([("type", Value::from("user")), ("message", message)]);
            let mut store = ActivitySnapshotStore::new(None);
            store.record_event(7, &event);
            store.snapshot()
        };
        let text = |value: String| Value::from_iter([("type", "text".to_owned()), ("text", value)]);
        let prefix = "界".repeat(ACTIVITY_EXCERPT_LIMIT - 3);
        let expected = format!("{prefix}\n\n🦀");
        let string = snapshot(Value::String(format!("{prefix}\n\n\0🦀tail")));
        let parts = snapshot(Value::Array(vec![
            text(prefix),
            json!({ "type": "image", "text": "ignored" }),
            text(String::new()),
            text("\0🦀tail".to_owned()),
            text("x".repeat(1024 * 1024)),
        ]));
        assert_eq!(parts.entries[0].excerpt, expected);
        assert_eq!(parts, string);
    }
}
