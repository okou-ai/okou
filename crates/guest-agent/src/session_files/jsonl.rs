//! Validate JSONL without buffering a line, a tool result or an entire history.

use super::{SessionSource, invalid};
use guest_contracts::codex_thread_id::canonical_codex_thread_id;
use std::cell::Cell;
use std::io::{self, Read};
use struson::reader::{JsonReader, JsonStreamReader, ReaderSettings, ValueType};

// The parser skips arbitrary values in constant space, but materializes keys
// and selected strings. Bound just those reads, including parser read-ahead.
// Reset the allowance for every token, never for a whole record or Session.
const METADATA_READ_AHEAD: usize = 16 * 1024;

struct Input<'a, R> {
    source: R,
    allowance: &'a Cell<usize>,
}

impl<R: Read> Read for Input<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.source.read(buf)?;
        self.allowance
            .set(self.allowance.get().checked_sub(n).ok_or_else(invalid)?);
        Ok(n)
    }
}

#[derive(Default)]
struct Record {
    kind: Option<String>,
    id: Option<String>,
}

impl Record {
    fn read(
        reader: &mut impl JsonReader,
        allowance: &Cell<usize>,
        source: &SessionSource,
        payload: bool,
    ) -> io::Result<Self> {
        let mut row = Self::default();
        let mut saw_payload = false;
        reader.begin_object().map_err(|_| invalid())?;
        while reader.has_next().map_err(|_| invalid())? {
            allowance.set(METADATA_READ_AHEAD);
            let key = reader.next_name().map_err(|_| invalid())?;
            let field = match (source, key, payload) {
                (SessionSource::ClaudeCode(_), "sessionId", false)
                | (SessionSource::Pi { .. }, "id", false)
                | (SessionSource::Codex(_), "id", true) => &mut row.id,
                (SessionSource::Pi { .. } | SessionSource::Codex(_), "type", false) => {
                    &mut row.kind
                }
                (SessionSource::Codex(_), "payload", false) => {
                    if saw_payload {
                        return Err(invalid());
                    }
                    saw_payload = true;
                    allowance.set(usize::MAX);
                    row.id = Self::read(reader, allowance, source, true)?.id;
                    continue;
                }
                (SessionSource::Codex(_), "history_base", true) => {
                    // A non-null base points into another rollout. A single
                    // file cannot preserve that prefix in the new Home.
                    reader.next_null().map_err(|_| invalid())?;
                    allowance.set(usize::MAX);
                    continue;
                }
                _ => {
                    allowance.set(usize::MAX);
                    reader.skip_value().map_err(|_| invalid())?;
                    continue;
                }
            };
            if field.is_some() {
                return Err(invalid());
            }
            allowance.set(usize::MAX);
            // Optional IDs on ordinary response items may be null.
            if payload && reader.peek().map_err(|_| invalid())? == ValueType::Null {
                reader.next_null().map_err(|_| invalid())?;
                continue;
            }
            allowance.set(METADATA_READ_AHEAD);
            *field = Some(reader.next_string().map_err(|_| invalid())?);
            allowance.set(usize::MAX);
        }
        reader.end_object().map_err(|_| invalid())?;
        if matches!(source, SessionSource::Codex(_)) && !payload && !saw_payload {
            return Err(invalid());
        }
        Ok(row)
    }

    fn matches(&self, source: &SessionSource, first: bool) -> io::Result<bool> {
        match source {
            // File-history snapshots can precede messages in a Claude project.
            SessionSource::ClaudeCode(expected) => match &self.id {
                None => Ok(false),
                Some(id) if id == expected => Ok(true),
                _ => Err(invalid()),
            },
            SessionSource::Codex(expected) => {
                if self.kind.as_ref().ok_or_else(invalid)? != "session_meta" {
                    return Ok(false);
                }
                let id = self
                    .id
                    .as_deref()
                    .and_then(canonical_codex_thread_id)
                    .ok_or_else(invalid)?;
                if Some(id) != canonical_codex_thread_id(expected) {
                    return Err(invalid());
                }
                Ok(true)
            }
            SessionSource::Pi { id, .. } => {
                let header = self.kind.as_ref().ok_or_else(invalid)? == "session";
                if header != first || (header && self.id.as_ref() != Some(id)) {
                    return Err(invalid());
                }
                Ok(header)
            }
            SessionSource::Antigravity(_) => Err(invalid()),
        }
    }
}

fn line(reader: &impl JsonReader) -> io::Result<u64> {
    Ok(reader
        .current_position(false)
        .line_pos
        .ok_or_else(invalid)?
        .line)
}

pub(super) fn validate(input: impl Read, source: &SessionSource) -> io::Result<()> {
    let allowance = Cell::new(usize::MAX);
    let mut reader = JsonStreamReader::new_custom(
        Input {
            source: input,
            allowance: &allowance,
        },
        ReaderSettings {
            allow_empty_document: true,
            allow_multi_top_level_values: true,
            track_path: false,
            restrict_number_values: false,
            ..ReaderSettings::default()
        },
    );
    let mut index = 0;
    let mut matched = false;
    while reader.has_next().map_err(|_| invalid())? {
        if reader.peek().map_err(|_| invalid())? != ValueType::Object || line(&reader)? != index {
            return Err(invalid());
        }
        let record = Record::read(&mut reader, &allowance, source, false)?;
        if line(&reader)? != index {
            return Err(invalid());
        }
        matched |= record.matches(source, index == 0)?;
        index += 1;
    }
    matched.then_some(()).ok_or_else(invalid)
}
