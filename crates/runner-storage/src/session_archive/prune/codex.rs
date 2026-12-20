use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::Path;

use guest_contracts::codex_thread_id::canonical_codex_thread_id;
use serde_json::Value;
use uuid::Uuid;

use super::{Result, scan, skip, text};

// The byte budget is for the native file, including its own zstd encoding.
// Reopen compressed rollouts for the selected range instead of staging a
// potentially much larger decoded file.
fn decode(file: File) -> io::Result<impl Read> {
    let mut decoder = zstd::stream::read::Decoder::new(file)?;
    decoder.window_log_max(27)?;
    Ok(decoder)
}

pub(super) fn select(path: &Path, id: &str, out: &mut File, limit: u64) -> Result<()> {
    let compressed = path.extension().is_some_and(|ext| ext == "zst");
    let file = File::open(path)?;
    let input: Box<dyn BufRead> = if compressed {
        Box::new(BufReader::new(decode(file)?))
    } else {
        Box::new(BufReader::new(file))
    };
    let mut header = Vec::new();
    let thread = canonical_codex_thread_id(id);
    let mut ordinal = None;
    let mut turn = None;
    let mut selected = None;

    scan(input, |offset, raw, record| {
        let kind = text(record, "type")?;
        let payload = record
            .get("payload")
            .ok_or_else(|| skip("missing_payload"))?;
        if offset == 0 {
            if kind != "session_meta" {
                return Err(skip("missing_metadata"));
            }
            // copy_to checked the canonical thread ID and self-contained header.
            if payload.get("history_mode").and_then(Value::as_str) == Some("paginated") {
                if record.get("ordinal").and_then(Value::as_u64) != Some(0) {
                    return Err(skip("invalid_ordinal"));
                }
                ordinal = Some(0);
            }
            header.extend_from_slice(raw);
            return Ok(());
        }
        if let Some(prev) = ordinal {
            ordinal = record.get("ordinal").and_then(Value::as_u64);
            if ordinal.is_none_or(|n| n <= prev) {
                return Err(skip("invalid_ordinal"));
            }
        }
        let event = if kind == "event_msg" {
            text(payload, "type")?
        } else {
            ""
        };
        match (kind, event) {
            ("session_meta", _) => return Err(skip("multiple_headers")),
            (_, "task_started" | "turn_started") => {
                // A new start also delimits a compacting turn without an
                // explicit completion in the native rollout.
                if selected.is_some()
                    && let Some(previous) = turn.take()
                {
                    finish(previous, None)?;
                }
                turn = Some(Turn {
                    start: offset,
                    id: text(payload, "turn_id")?.to_owned(),
                    user: false,
                    context: false,
                });
            }
            (_, "task_complete" | "turn_complete") => {
                let current = turn.take();
                if selected.is_some() {
                    finish(
                        current.ok_or_else(|| skip("unexpected_completion"))?,
                        Some(text(payload, "turn_id")?),
                    )?;
                }
            }
            (_, "turn_aborted" | "thread_rolled_back") => {
                // Discard this candidate. A later turn may establish a new
                // self-contained replacement history after the rollback.
                selected = None;
                turn = None;
            }
            ("compacted", _) => {
                validate_compaction(payload)?;
                selected = Some(
                    turn.as_ref()
                        .ok_or_else(|| skip("orphan_compaction"))?
                        .start,
                );
            }
            ("turn_context", _) | (_, "user_message" | "item_completed") => {
                let context = kind == "turn_context";
                if event == "item_completed"
                    && payload.pointer("/item/type").and_then(Value::as_str) != Some("UserMessage")
                {
                    return Ok(());
                }
                let Some(current) = turn.as_mut() else {
                    return Err(skip("orphan_turn_record"));
                };
                if payload
                    .get("turn_id")
                    .is_some_and(|v| v.as_str() != Some(&current.id))
                    || payload
                        .get("thread_id")
                        .is_some_and(|v| v.as_str().and_then(canonical_codex_thread_id) != thread)
                {
                    return Err(skip("mismatched_turn"));
                }
                if context {
                    text(payload, "cwd")?;
                    text(payload, "model")?;
                    current.context = true;
                } else {
                    current.user = true;
                }
            }
            _ => {}
        }
        Ok(())
    })?;
    let start = selected.ok_or_else(|| skip("no_compact_boundary"))?;
    if turn.is_some() {
        return Err(skip("unfinished_turn"));
    }
    let mut file = File::open(path)?;
    if compressed {
        let mut decoded = decode(file)?;
        io::copy(&mut decoded.by_ref().take(start), &mut io::sink())?;
        let selected = header.as_slice().chain(decoded);
        let encoded = zstd::stream::read::Encoder::new(selected, 3)?;
        io::copy(&mut encoded.take(limit + 1), out)?;
    } else {
        file.seek(SeekFrom::Start(start))?;
        io::copy(&mut header.as_slice().chain(file).take(limit + 1), out)?;
    }
    Ok(())
}

struct Turn {
    start: u64,
    id: String,
    user: bool,
    context: bool,
}

fn finish(turn: Turn, completion: Option<&str>) -> Result<()> {
    if !turn.user || !turn.context || completion.is_some_and(|id| id != turn.id) {
        return Err(skip("incomplete_turn"));
    }
    Ok(())
}

fn validate_compaction(payload: &Value) -> Result<()> {
    if !payload.get("message").is_some_and(Value::is_string)
        || payload.get("window_number").is_some_and(|n| !n.is_u64())
    {
        return Err(skip("invalid_compaction"));
    }
    for key in ["first_window_id", "previous_window_id", "window_id"] {
        if let Some(value) = payload.get(key).filter(|v| !v.is_null())
            && value
                .as_str()
                .and_then(|s| Uuid::parse_str(s).ok())
                .is_none()
        {
            return Err(skip("invalid_window"));
        }
    }
    let items = payload
        .get("replacement_history")
        .and_then(Value::as_array)
        .filter(|items| !items.is_empty())
        .ok_or_else(|| skip("missing_replacement_history"))?;
    for item in items {
        let valid = match text(item, "type")? {
            "message" => {
                text(item, "role").is_ok() && item.get("content").is_some_and(Value::is_array)
            }
            "agent_message" => {
                text(item, "author").is_ok()
                    && text(item, "recipient").is_ok()
                    && item.get("content").is_some_and(Value::is_array)
            }
            "reasoning" => item.get("summary").is_some_and(Value::is_array),
            kind @ ("function_call" | "custom_tool_call") => {
                let args = if kind == "function_call" {
                    "arguments"
                } else {
                    "input"
                };
                text(item, "call_id").is_ok()
                    && text(item, "name").is_ok()
                    && item.get(args).is_some_and(Value::is_string)
            }
            "function_call_output" | "custom_tool_call_output" => {
                text(item, "call_id").is_ok()
                    && item
                        .get("output")
                        .is_some_and(|v| v.is_string() || v.is_array())
            }
            "compaction" | "compaction_summary" => text(item, "encrypted_content").is_ok(),
            "additional_tools" => {
                text(item, "role").is_ok() && item.get("tools").is_some_and(Value::is_array)
            }
            "local_shell_call" => {
                text(item, "status").is_ok() && item.get("action").is_some_and(Value::is_object)
            }
            "tool_search_call" => {
                text(item, "execution").is_ok() && item.get("arguments").is_some()
            }
            "tool_search_output" => {
                text(item, "status").is_ok()
                    && text(item, "execution").is_ok()
                    && item.get("tools").is_some_and(Value::is_array)
            }
            "image_generation_call" => {
                text(item, "status").is_ok() && item.get("result").is_some_and(Value::is_string)
            }
            "web_search_call" | "compaction_trigger" | "context_compaction" => true,
            _ => false,
        };
        if !valid {
            return Err(skip("invalid_replacement_item"));
        }
    }
    Ok(())
}
