//! Grok keeps its login and indexes in the Run directory. Only the selected
//! session's identity and conversation survive in the thread's Home.

use super::jsonl::{Field, read_record};
use super::{Dir, SourceFile, invalid};
use crate::session_source::is_canonical_session_uuid;
use std::collections::BTreeSet;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use struson::reader::ValueType;

// One primary conversation per Home. Direct CLI commands use a separate Run-local store.
const TRANSCRIPT: &str = "okou-session.jsonl";

pub(super) fn relative_path() -> PathBuf {
    Path::new(".grok").join(TRANSCRIPT)
}

#[derive(serde::Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Header {
    session_id: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    partial: bool,
}

fn header(input: &mut impl BufRead) -> io::Result<Header> {
    let mut line = Vec::new();
    input.take(128).read_until(b'\n', &mut line)?;
    let header: Header = serde_json::from_slice(line.strip_suffix(b"\n").ok_or_else(invalid)?)
        .map_err(|_| invalid())?;
    if !is_canonical_session_uuid(&header.session_id) {
        return Err(invalid());
    }
    Ok(header)
}

/// Write the managed identity line. Only a shortened backup needs Thread recovery.
pub fn write_header(out: &mut impl Write, id: &str, partial: bool) -> io::Result<()> {
    let header = Header {
        session_id: id.into(),
        partial,
    };
    serde_json::to_writer(&mut *out, &header)?;
    out.write_all(b"\n")
}

pub(super) fn validate(mut input: impl BufRead, expected: Option<&str>) -> io::Result<()> {
    let header = header(&mut input)?;
    if expected.is_some_and(|expected| header.session_id != expected) {
        return Err(invalid());
    }
    conversation(&mut input, header.partial)
}

// The first indexed user prompt separates the conversation from Run-local context.
fn conversation(input: &mut impl BufRead, partial: bool) -> io::Result<()> {
    let mut started = false;
    let mut answered = false;
    let mut pending = BTreeSet::new();
    while !input.fill_buf()?.is_empty() {
        let mut record = read_record(
            input,
            &[
                "type",
                "content",
                "images",
                "model_id",
                "prompt_index",
                "tool_calls",
                "tool_call_id",
            ],
        )?;
        let content = record.remove("content");
        let kind = record.get("type").and_then(Field::text);
        match (kind, content) {
            (Some("user"), Some(Field::Kind(ValueType::Array))) => {
                if !started && !matches!(record.get("prompt_index"), Some(Field::Number(_))) {
                    return Err(invalid());
                }
                started = true;
                answered = false;
            }
            (Some("assistant"), Some(Field::StringLen(len))) if started && pending.is_empty() => {
                if !matches!(
                    record.get("model_id"),
                    None | Some(Field::Kind(ValueType::String))
                ) {
                    return Err(invalid());
                }
                if let Some(calls) = record.remove("tool_calls") {
                    let Field::ToolCalls(ids) = calls else {
                        return Err(invalid());
                    };
                    pending = ids;
                }
                if pending.is_empty() && len == 0 {
                    return Err(invalid());
                }
                answered = pending.is_empty();
            }
            // The saved format keeps image blocks alongside the string result.
            (Some("tool_result"), Some(Field::StringLen(_))) => {
                let id = record
                    .get("tool_call_id")
                    .and_then(Field::text)
                    .ok_or_else(invalid)?;
                if !pending.remove(id) {
                    return Err(invalid());
                }
            }
            _ => return Err(invalid()),
        }
    }
    (started && pending.is_empty() && (!partial || answered))
        .then_some(())
        .ok_or_else(invalid)
}

/// Locate the longest suffix of whole turns within `budget` conversation bytes
/// in a validated transcript. The input must be positioned at the header.
/// A prompt queued before the answer belongs to the same exchange, even if
/// its index repeats or it appears between a tool call and the result.
pub fn complete_suffix(file: &File, budget: u64) -> io::Result<Option<u64>> {
    let len = file.metadata()?.len();
    // Track the remaining bytes without seeking on every record.
    let mut input = BufReader::new(file).take(len);
    header(&mut input)?;
    let mut start = None;
    let mut in_turn = false;
    let mut answered = false;
    while !input.fill_buf()?.is_empty() {
        let remaining = input.limit();
        let record = read_record(&mut input, &["type", "prompt_index", "tool_calls"])?;
        answered = false;
        match record.get("type").and_then(Field::text) {
            Some("user") if matches!(record.get("prompt_index"), Some(Field::Number(_))) => {
                if !in_turn && remaining <= budget {
                    start.get_or_insert(len - remaining);
                }
                in_turn = true;
            }
            Some("assistant") => {
                in_turn = matches!(
                    record.get("tool_calls"),
                    Some(Field::ToolCalls(ids)) if !ids.is_empty()
                );
                answered = !in_turn;
            }
            _ => {}
        }
    }
    Ok(if answered { start } else { None })
}

/// Forget only the managed transcript, leaving the instructions and other Grok files alone.
pub fn clear(home: &Path) -> io::Result<bool> {
    let root = Dir::open_absolute(home)?;
    let remove = || {
        let dir = root.open_child_dir(".grok".as_ref())?;
        dir.identity()?.ensure_same_mount(root.identity()?)?;
        dir.unlink_child_file(TRANSCRIPT.as_ref())
    };
    match remove() {
        Ok(()) => Ok(true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

/// A validated Grok conversation ready to stage for resume.
pub struct History {
    /// The observed native session UUID.
    pub id: String,
    /// The archive omitted earlier turns. Request Thread recovery on resume.
    pub partial: bool,
    /// Open at the first prompt, excluding the identity header.
    pub file: File,
}

/// Open the pinned, validated history from Home.
pub fn open(home: &Path) -> io::Result<History> {
    let root = Dir::open_absolute(home)?;
    let parent = root.open_child_dir(".grok".as_ref())?;
    let source = SourceFile::open(&parent, TRANSCRIPT.as_ref(), root.identity()?)?;
    let mut input = BufReader::new(source.file);
    let header = header(&mut input)?;
    let start = input.stream_position()?;
    conversation(&mut input, header.partial)?;
    input.seek(SeekFrom::Start(start))?;
    Ok(History {
        id: header.session_id,
        partial: header.partial,
        file: input.into_inner(),
    })
}

/// Publish only the conversation after Grok has closed the observed session.
/// The system message, workspace context and startup reminders belong to the old Run.
pub fn publish(home: &Path, id: &str, history: File) -> io::Result<()> {
    let mut input = BufReader::new(history);
    let system = read_record(&mut input, &["type"])?;
    if system.get("type").and_then(Field::text) != Some("system") {
        return Err(invalid());
    }
    loop {
        let offset = input.stream_position()?;
        let record = read_record(&mut input, &["type", "prompt_index"])?;
        if record.get("type").and_then(Field::text) != Some("user") {
            return Err(invalid());
        }
        if matches!(record.get("prompt_index"), Some(Field::Number(_))) {
            input.seek(SeekFrom::Start(offset))?;
            break;
        }
    }
    let root = Dir::open_absolute(home)?;
    let parent = root.create_child_dir(".grok".as_ref())?;
    parent.identity()?.ensure_same_mount(root.identity()?)?;
    parent.replace_child_file(TRANSCRIPT.as_ref(), |file| {
        write_header(file, id, false)?;
        io::copy(&mut input, file)?;
        file.rewind()?;
        validate(BufReader::new(file), Some(id))
    })
}
