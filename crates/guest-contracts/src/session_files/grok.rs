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
}

fn header(input: &mut impl BufRead) -> io::Result<String> {
    let mut line = Vec::new();
    input.take(128).read_until(b'\n', &mut line)?;
    let header: Header = serde_json::from_slice(line.strip_suffix(b"\n").ok_or_else(invalid)?)
        .map_err(|_| invalid())?;
    if !is_canonical_session_uuid(&header.session_id) {
        return Err(invalid());
    }
    Ok(header.session_id)
}

pub(super) fn validate(mut input: impl BufRead, expected: Option<&str>) -> io::Result<usize> {
    let id = header(&mut input)?;
    if expected.is_some_and(|expected| id != expected) {
        return Err(invalid());
    }
    conversation(&mut input)
}

// Grok queues concurrent prompts, but records each one after the previous
// final reply. The index can restart on resume, so only its presence matters.
fn conversation(input: &mut impl BufRead) -> io::Result<usize> {
    let mut prompts = 0;
    let mut expecting_prompt = true;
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
        expecting_prompt = match (kind, content) {
            (Some("user"), Some(Field::Kind(ValueType::Array))) => {
                // Unindexed reminders belong inside a turn and cannot start one.
                let indexed = matches!(record.get("prompt_index"), Some(Field::Number(_)));
                if indexed != expecting_prompt {
                    return Err(invalid());
                }
                if indexed {
                    prompts += 1;
                }
                false
            }
            (Some("assistant"), Some(Field::StringLen(len)))
                if !expecting_prompt && pending.is_empty() =>
            {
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
                pending.is_empty()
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
                false
            }
            _ => return Err(invalid()),
        };
    }
    (prompts > 0 && expecting_prompt)
        .then_some(prompts)
        .ok_or_else(invalid)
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
    /// Open at the first prompt, excluding the identity header.
    pub file: File,
    /// Number of indexed prompts, including repeated indexes after resume.
    pub prompts: usize,
}

/// Open the pinned, validated history from Home.
pub fn open(home: &Path) -> io::Result<History> {
    let root = Dir::open_absolute(home)?;
    let parent = root.open_child_dir(".grok".as_ref())?;
    let source = SourceFile::open(&parent, TRANSCRIPT.as_ref(), root.identity()?)?;
    let mut input = BufReader::new(source.file);
    let id = header(&mut input)?;
    let start = input.stream_position()?;
    let prompts = conversation(&mut input)?;
    input.seek(SeekFrom::Start(start))?;
    Ok(History {
        id,
        file: input.into_inner(),
        prompts,
    })
}

/// Publish only the conversation after Grok has closed the observed session.
/// The system message, workspace context and startup reminders belong to the old Run.
pub fn publish(home: &Path, id: &str, history: File, expected_prompts: usize) -> io::Result<()> {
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
        serde_json::to_writer(
            &mut *file,
            &Header {
                session_id: id.into(),
            },
        )?;
        file.write_all(b"\n")?;
        io::copy(&mut input, file)?;
        file.rewind()?;
        // Grok can report end_turn even if it persisted none of the new turn.
        if validate(BufReader::new(file), Some(id))? != expected_prompts {
            return Err(invalid());
        }
        Ok(())
    })
}
