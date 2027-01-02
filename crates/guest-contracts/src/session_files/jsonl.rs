//! Validate JSONL without buffering a line, a tool result or an entire history.

use super::invalid;
use crate::codex_thread_id::canonical_codex_thread_id;
use std::cell::Cell;
use std::collections::{BTreeMap, BTreeSet};
use std::io::{self, BufRead, Read};
use struson::reader::{JsonReader, JsonStreamReader, ReaderSettings, ValueType};

// The parser skips arbitrary values in constant space, but materializes keys
// and selected strings. Bound just those reads, including parser read-ahead.
// Reset the allowance for every token, never for a whole record or Session.
const METADATA_READ_AHEAD: usize = 16 * 1024;

// Give the parser exactly one physical line, including when a record is
// larger than the buffer. A bare CR is JSON whitespace, never a separator.
struct Line<'a, R> {
    source: &'a mut R,
    allowance: &'a Cell<usize>,
    ended: bool,
}

impl<R: BufRead> Read for Line<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.ended {
            return Ok(0);
        }
        let available = self.source.fill_buf()?;
        let mut chunk = available
            .get(..buf.len())
            .unwrap_or(available)
            .split_inclusive(|&b| b == b'\n')
            .next()
            .unwrap_or_default();
        self.ended = chunk.ends_with(b"\n");
        let n = chunk.read(buf)?;
        self.allowance
            .set(self.allowance.get().checked_sub(n).ok_or_else(invalid)?);
        self.source.consume(n);
        Ok(n)
    }
}

// Keep only the named metadata, independent of the number or size of the
// other fields. For some fields even the value is unnecessary.
pub(super) enum Field {
    Text(String),
    Number(u64),
    StringLen(u64),
    Kind(ValueType),
    Payload(Record),
    ToolCalls(BTreeSet<String>),
}

type Record = BTreeMap<&'static str, Field>;

impl Field {
    pub(super) fn text(&self) -> Option<&str> {
        match self {
            Self::Text(s) => Some(s),
            _ => None,
        }
    }
}

pub(super) fn read_record(input: &mut impl BufRead, keys: &[&'static str]) -> io::Result<Record> {
    let allowance = Cell::new(usize::MAX);
    let mut reader = JsonStreamReader::new_custom(
        Line {
            source: input,
            allowance: &allowance,
            ended: false,
        },
        ReaderSettings {
            track_path: false,
            restrict_number_values: false,
            ..ReaderSettings::default()
        },
    );
    let record = project(&mut reader, &allowance, keys)?;
    reader
        .consume_trailing_whitespace()
        .map_err(|_| invalid())?;
    Ok(record)
}

const CODEX_HEADER: &[&str] = &[
    "id",
    "session_id",
    "forked_from_id",
    "history_mode",
    "history_base",
    "timestamp",
    "cwd",
    "originator",
    "cli_version",
    "model_provider",
];

// An ID seen before the record type might belong to a message. Consume
// oversized strings without retaining them. Only an identity field needs
// the text, so a large message ID cannot invalidate the entire file.
fn read_id(reader: &mut impl JsonReader) -> io::Result<Field> {
    let mut input = reader.next_string_reader().map_err(|_| invalid())?;
    let mut bytes = Vec::new();
    input
        .by_ref()
        .take(METADATA_READ_AHEAD as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| invalid())?;
    if bytes.len() > METADATA_READ_AHEAD {
        io::copy(&mut input, &mut io::sink()).map_err(|_| invalid())?;
        return Ok(Field::Kind(ValueType::String));
    }
    Ok(Field::Text(
        String::from_utf8(bytes).map_err(|_| invalid())?,
    ))
}

// Grok can silently skip an invalid message or substitute a cancellation
// for a malformed tool result. Stream both prompt text and image data.
fn grok_blocks(
    reader: &mut impl JsonReader,
    allowance: &Cell<usize>,
    kind: &str,
    data: &'static str,
) -> io::Result<Field> {
    reader.begin_array().map_err(|_| invalid())?;
    if kind == "text" && !reader.has_next().map_err(|_| invalid())? {
        return Err(invalid());
    }
    while reader.has_next().map_err(|_| invalid())? {
        let block = project(reader, allowance, &["type", data])?;
        if block.get("type").and_then(Field::text) != Some(kind)
            || !matches!(block.get(data), Some(Field::StringLen(1..)))
        {
            return Err(invalid());
        }
    }
    reader.end_array().map_err(|_| invalid())?;
    Ok(Field::Kind(ValueType::Array))
}

// One Grok assistant record can issue several tools. Retain only their IDs
// until the matching results, bounding the whole batch like other metadata.
fn tool_calls(reader: &mut impl JsonReader, allowance: &Cell<usize>) -> io::Result<Field> {
    let mut ids = BTreeSet::new();
    let mut remaining = METADATA_READ_AHEAD;
    reader.begin_array().map_err(|_| invalid())?;
    while reader.has_next().map_err(|_| invalid())? {
        let mut call = project(reader, allowance, &["id", "name", "arguments"])?;
        let Some(Field::Text(id)) = call.remove("id") else {
            return Err(invalid());
        };
        remaining = remaining.checked_sub(id.len()).ok_or_else(invalid)?;
        if id.is_empty()
            || !ids.insert(id)
            || !matches!(call.get("name"), Some(Field::Kind(ValueType::String)))
            || !matches!(call.get("arguments"), Some(Field::Kind(ValueType::String)))
        {
            return Err(invalid());
        }
    }
    reader.end_array().map_err(|_| invalid())?;
    Ok(Field::ToolCalls(ids))
}

fn project(
    reader: &mut impl JsonReader,
    allowance: &Cell<usize>,
    keys: &[&'static str],
) -> io::Result<Record> {
    let mut fields = Record::new();
    reader.begin_object().map_err(|_| invalid())?;
    while reader.has_next().map_err(|_| invalid())? {
        allowance.set(METADATA_READ_AHEAD);
        let name = reader.next_name().map_err(|_| invalid())?;
        allowance.set(usize::MAX);
        let Some(&key) = keys.iter().find(|&&k| k == name) else {
            reader.skip_value().map_err(|_| invalid())?;
            continue;
        };
        let kind = reader.peek().map_err(|_| invalid())?;
        let value = match (key, kind) {
            // Payload can precede type. Only session_meta needs header checks.
            ("payload", ValueType::Object) => {
                Field::Payload(project(reader, allowance, CODEX_HEADER)?)
            }
            ("tool_calls", ValueType::Array) => tool_calls(reader, allowance)?,
            ("content", ValueType::Array) => grok_blocks(reader, allowance, "text", "text")?,
            ("images", ValueType::Array) => grok_blocks(reader, allowance, "image", "url")?,
            ("images", _) => return Err(invalid()),
            ("content" | "text" | "url", ValueType::String) => {
                let mut text = reader.next_string_reader().map_err(|_| invalid())?;
                Field::StringLen(io::copy(&mut text, &mut io::sink()).map_err(|_| invalid())?)
            }
            ("ordinal" | "version" | "prompt_index", ValueType::Number) => {
                Field::Number(reader.next_number_int().map_err(|_| invalid())?)
            }
            ("prompt_index", _) if kind != ValueType::Null => return Err(invalid()),
            ("id" | "session_id" | "forked_from_id" | "history_mode", ValueType::String) => {
                read_id(reader)?
            }
            ("type" | "sessionId" | "parentId" | "tool_call_id", ValueType::String) => {
                allowance.set(METADATA_READ_AHEAD);
                Field::Text(reader.next_string().map_err(|_| invalid())?)
            }
            _ => {
                reader.skip_value().map_err(|_| invalid())?;
                Field::Kind(kind)
            }
        };
        allowance.set(usize::MAX);
        if fields.insert(key, value).is_some() {
            return Err(invalid());
        }
    }
    reader.end_object().map_err(|_| invalid())?;
    Ok(fields)
}

fn thread_id(field: &Field) -> io::Result<String> {
    field
        .text()
        .and_then(canonical_codex_thread_id)
        .ok_or_else(invalid)
}

// Only check the file envelope and the identity chain. The CLI owns workspace
// filtering, message previews and continuation.
fn check_header(header: &Record, owner: Option<&str>) -> io::Result<Option<String>> {
    let id = header.get("id").ok_or_else(invalid)?;
    if Some(thread_id(id)?.as_str()) != owner {
        return Err(invalid());
    }
    for name in ["timestamp", "cwd", "originator", "cli_version"] {
        if !matches!(header.get(name), Some(Field::Kind(ValueType::String))) {
            return Err(invalid());
        }
    }
    if !matches!(
        header.get("model_provider"),
        None | Some(Field::Kind(ValueType::Null | ValueType::String))
    ) {
        return Err(invalid());
    }
    // The root ID can differ from the thread ID. Old rollouts omit it.
    if let Some(root) = header.get("session_id") {
        thread_id(root)?;
    }
    // Follow only embedded ancestry. An external history_base needs more files.
    if !matches!(
        header.get("history_base"),
        None | Some(Field::Kind(ValueType::Null))
    ) || header
        .get("history_mode")
        .is_some_and(|v| !matches!(v.text(), Some("legacy" | "paginated")))
    {
        return Err(invalid());
    }
    match header.get("forked_from_id") {
        None | Some(Field::Kind(ValueType::Null)) => Ok(None),
        Some(parent) => thread_id(parent).map(Some),
    }
}

pub(super) fn validate_codex(mut input: impl BufRead, expected: &str) -> io::Result<()> {
    let mut owner = canonical_codex_thread_id(expected);
    let mut matched = false;
    while !input.fill_buf()?.is_empty() {
        let record = read_record(&mut input, &["type", "timestamp", "ordinal", "payload"])?;
        let kind = record
            .get("type")
            .and_then(Field::text)
            .ok_or_else(invalid)?;
        let Some(Field::Payload(header)) = record.get("payload") else {
            return Err(invalid());
        };
        if !matches!(
            record.get("timestamp"),
            Some(Field::Kind(ValueType::String))
        ) || !matches!(
            record.get("ordinal"),
            None | Some(Field::Kind(ValueType::Null) | Field::Number(_))
        ) {
            return Err(invalid());
        }
        if kind == "session_meta" {
            owner = check_header(header, owner.as_deref())?;
            matched = true;
        }
    }
    matched.then_some(()).ok_or_else(invalid)
}

pub(super) fn validate_claude(mut input: impl BufRead, expected: &str) -> io::Result<()> {
    let mut matched = false;
    while !input.fill_buf()?.is_empty() {
        let record = read_record(&mut input, &["sessionId"])?;
        // File-history snapshots can precede messages.
        if let Some(id) = record.get("sessionId") {
            if id.text() != Some(expected) {
                return Err(invalid());
            }
            matched = true;
        }
    }
    matched.then_some(()).ok_or_else(invalid)
}
