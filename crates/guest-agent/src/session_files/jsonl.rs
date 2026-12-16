//! Validate JSONL without buffering a line, a tool result or an entire history.

use super::{SessionSource, invalid};
use guest_contracts::codex_thread_id::canonical_codex_thread_id;
use std::cell::Cell;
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

#[derive(Clone, Copy)]
pub(super) enum Fields {
    Claude,
    Codex,
    Payload,
    PiHeader,
    PiEntry,
    PiLegacy,
}

#[derive(Default)]
pub(super) struct Record {
    pub(super) kind: Option<String>,
    pub(super) id: Option<String>,
    pub(super) version: Option<u32>,
    // Missing and explicit null have different meanings in Pi.
    pub(super) parent_id: Option<Option<String>>,
    forked_from_id: Option<String>,
    history_mode: Option<String>,
}

impl Record {
    fn read(
        &mut self,
        reader: &mut impl JsonReader,
        allowance: &Cell<usize>,
        fields: Fields,
    ) -> io::Result<()> {
        let mut saw_payload = false;
        reader.begin_object().map_err(|_| invalid())?;
        while reader.has_next().map_err(|_| invalid())? {
            allowance.set(METADATA_READ_AHEAD);
            let key = reader.next_name().map_err(|_| invalid())?;
            let nullable_id =
                matches!(fields, Fields::Payload) && matches!(key, "id" | "forked_from_id");
            let field = match (fields, key) {
                (Fields::Claude, "sessionId")
                | (Fields::PiHeader | Fields::PiEntry | Fields::Payload, "id") => &mut self.id,
                (Fields::Payload, "forked_from_id") => &mut self.forked_from_id,
                (Fields::Payload, "history_mode") => &mut self.history_mode,
                (Fields::PiHeader | Fields::PiEntry | Fields::PiLegacy | Fields::Codex, "type") => {
                    &mut self.kind
                }
                (Fields::PiHeader, "version") => {
                    if self.version.is_some() {
                        return Err(invalid());
                    }
                    self.version = Some(
                        if reader.peek().map_err(|_| invalid())? == ValueType::Null {
                            reader.next_null().map_err(|_| invalid())?;
                            1
                        } else {
                            reader.next_number_int().map_err(|_| invalid())?
                        },
                    );
                    allowance.set(usize::MAX);
                    continue;
                }
                (Fields::PiEntry, "parentId") => {
                    if self.parent_id.is_some() {
                        return Err(invalid());
                    }
                    self.parent_id = Some(
                        if reader.peek().map_err(|_| invalid())? == ValueType::Null {
                            reader.next_null().map_err(|_| invalid())?;
                            None
                        } else {
                            Some(reader.next_string().map_err(|_| invalid())?)
                        },
                    );
                    allowance.set(usize::MAX);
                    continue;
                }
                (Fields::Codex, "payload") => {
                    if saw_payload {
                        return Err(invalid());
                    }
                    saw_payload = true;
                    allowance.set(usize::MAX);
                    self.read(reader, allowance, Fields::Payload)?;
                    continue;
                }
                (Fields::Payload, "history_base") => {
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
            // Optional IDs on ordinary response items or fork metadata may be null.
            if nullable_id && reader.peek().map_err(|_| invalid())? == ValueType::Null {
                reader.next_null().map_err(|_| invalid())?;
                continue;
            }
            allowance.set(METADATA_READ_AHEAD);
            *field = Some(reader.next_string().map_err(|_| invalid())?);
            allowance.set(usize::MAX);
        }
        reader.end_object().map_err(|_| invalid())?;
        if matches!(fields, Fields::Codex) && !saw_payload {
            return Err(invalid());
        }
        Ok(())
    }

    fn check_identity(
        &self,
        source: &SessionSource,
        codex_parent: &mut Option<String>,
    ) -> io::Result<bool> {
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
                // A legacy fork can embed its parent's metadata after its own.
                // Only follow the declared ancestry within this same file.
                let owner = codex_parent
                    .take()
                    .or_else(|| canonical_codex_thread_id(expected));
                if Some(id) != owner
                    || !matches!(
                        self.history_mode.as_deref(),
                        None | Some("legacy" | "paginated")
                    )
                {
                    return Err(invalid());
                }
                *codex_parent = self
                    .forked_from_id
                    .as_deref()
                    .map(|id| canonical_codex_thread_id(id).ok_or_else(invalid))
                    .transpose()?;
                Ok(true)
            }
            SessionSource::Pi { .. } | SessionSource::Antigravity(_) => Err(invalid()),
        }
    }
}

pub(super) fn read_record(input: &mut impl BufRead, fields: Fields) -> io::Result<Record> {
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
    let mut record = Record::default();
    record.read(&mut reader, &allowance, fields)?;
    reader
        .consume_trailing_whitespace()
        .map_err(|_| invalid())?;
    Ok(record)
}

pub(super) fn validate(mut input: impl BufRead, source: &SessionSource) -> io::Result<()> {
    let fields = match source {
        SessionSource::ClaudeCode(_) => Fields::Claude,
        SessionSource::Codex(_) => Fields::Codex,
        _ => return Err(invalid()),
    };
    let mut matched = false;
    let mut codex_parent = None;
    while !input.fill_buf()?.is_empty() {
        let record = read_record(&mut input, fields)?;
        matched |= record.check_identity(source, &mut codex_parent)?;
    }
    matched.then_some(()).ok_or_else(invalid)
}
