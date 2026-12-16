//! Validate JSONL without buffering a line, a tool result or an entire history.

use super::{SessionSource, invalid};
use api_contracts::generated::constants::runners::paths::CANONICAL_WORKING_DIR;
use guest_contracts::codex_thread_id::canonical_codex_thread_id;
use std::cell::Cell;
use std::io::{self, BufRead, Read};
use std::path::Path;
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
    codex: Option<CodexMeta>,
}

// Codex may skip an unreadable session_meta and take an embedded parent's
// identity instead. Only retain the fields needed to identify this rollout.
struct CodexMeta {
    id: String,
    cwd: String,
    forked_from_id: Option<String>,
    session_id: Option<String>,
    history_mode: Option<String>,
}

impl CodexMeta {
    // Payload can precede type. A payload without the native header shape
    // is fine for an ordinary item, but cannot establish session identity.
    fn read(reader: &mut impl JsonReader, allowance: &Cell<usize>) -> io::Result<Option<Self>> {
        let mut id = None;
        let mut cwd = None;
        let mut forked_from_id = None;
        let mut session_id = None;
        let mut history_mode = None;
        let mut timestamp = false;
        let mut originator = false;
        let mut cli_version = false;
        let mut valid = true;
        reader.begin_object().map_err(|_| invalid())?;
        while reader.has_next().map_err(|_| invalid())? {
            allowance.set(METADATA_READ_AHEAD);
            let key = reader.next_name().map_err(|_| invalid())?;
            allowance.set(usize::MAX);
            let field = match key {
                "id" => &mut id,
                "cwd" => &mut cwd,
                "forked_from_id" => &mut forked_from_id,
                "session_id" => &mut session_id,
                "history_mode" => &mut history_mode,
                "timestamp" | "originator" | "cli_version" => {
                    let seen = match key {
                        "timestamp" => &mut timestamp,
                        "originator" => &mut originator,
                        _ => &mut cli_version,
                    };
                    valid &= !*seen && reader.peek().map_err(|_| invalid())? == ValueType::String;
                    *seen = true;
                    reader.skip_value().map_err(|_| invalid())?;
                    continue;
                }
                "history_base" => {
                    // A non-null base requires another file to recover the prefix.
                    valid &= reader.peek().map_err(|_| invalid())? == ValueType::Null;
                    reader.skip_value().map_err(|_| invalid())?;
                    continue;
                }
                _ => {
                    reader.skip_value().map_err(|_| invalid())?;
                    continue;
                }
            };
            let nullable = key == "forked_from_id";
            match reader.peek().map_err(|_| invalid())? {
                ValueType::String if field.is_none() => {
                    allowance.set(METADATA_READ_AHEAD);
                    *field = Some(reader.next_string().map_err(|_| invalid())?);
                    allowance.set(usize::MAX);
                }
                ValueType::Null if nullable && field.is_none() => {
                    reader.next_null().map_err(|_| invalid())?;
                }
                _ => {
                    valid = false;
                    reader.skip_value().map_err(|_| invalid())?;
                }
            }
        }
        reader.end_object().map_err(|_| invalid())?;
        let (Some(id), Some(cwd)) = (id, cwd) else {
            return Ok(None);
        };
        if !valid || !timestamp || !originator || !cli_version {
            return Ok(None);
        }
        Ok(Some(Self {
            id,
            cwd,
            forked_from_id,
            session_id,
            history_mode,
        }))
    }

    fn check(&self, expected: &str, parent: &mut Option<String>) -> io::Result<()> {
        // Only the first header owns the rollout. The Guest lists the current
        // workspace, but the embedded history may come from a different one.
        if (parent.is_none() && Path::new(&self.cwd) != Path::new(CANONICAL_WORKING_DIR))
            || !matches!(
                self.history_mode.as_deref(),
                None | Some("legacy" | "paginated")
            )
        {
            return Err(invalid());
        }
        // session_id is the root thread. Old rollouts omit it.
        if self
            .session_id
            .as_deref()
            .is_some_and(|id| canonical_codex_thread_id(id).is_none())
        {
            return Err(invalid());
        }
        let id = canonical_codex_thread_id(&self.id).ok_or_else(invalid)?;
        let owner = parent
            .take()
            .or_else(|| canonical_codex_thread_id(expected));
        if Some(id) != owner {
            return Err(invalid());
        }
        *parent = self
            .forked_from_id
            .as_deref()
            .map(|id| canonical_codex_thread_id(id).ok_or_else(invalid))
            .transpose()?;
        Ok(())
    }
}

impl Record {
    fn read(
        &mut self,
        reader: &mut impl JsonReader,
        allowance: &Cell<usize>,
        fields: Fields,
    ) -> io::Result<()> {
        let mut timestamp = false;
        let mut saw_payload = false;
        reader.begin_object().map_err(|_| invalid())?;
        while reader.has_next().map_err(|_| invalid())? {
            allowance.set(METADATA_READ_AHEAD);
            let key = reader.next_name().map_err(|_| invalid())?;
            let field = match (fields, key) {
                (Fields::Claude, "sessionId") | (Fields::PiHeader | Fields::PiEntry, "id") => {
                    &mut self.id
                }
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
                (Fields::Codex, "timestamp") => {
                    if timestamp || reader.peek().map_err(|_| invalid())? != ValueType::String {
                        return Err(invalid());
                    }
                    timestamp = true;
                    allowance.set(usize::MAX);
                    reader.skip_value().map_err(|_| invalid())?;
                    continue;
                }
                (Fields::Codex, "ordinal") => {
                    if reader.peek().map_err(|_| invalid())? == ValueType::Null {
                        reader.next_null().map_err(|_| invalid())?;
                    } else {
                        reader.next_number_int::<u64>().map_err(|_| invalid())?;
                    }
                    allowance.set(usize::MAX);
                    continue;
                }
                (Fields::Codex, "payload") => {
                    if saw_payload {
                        return Err(invalid());
                    }
                    allowance.set(usize::MAX);
                    saw_payload = true;
                    self.codex = CodexMeta::read(reader, allowance)?;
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
            allowance.set(METADATA_READ_AHEAD);
            *field = Some(reader.next_string().map_err(|_| invalid())?);
            allowance.set(usize::MAX);
        }
        reader.end_object().map_err(|_| invalid())?;
        if matches!(fields, Fields::Codex) && (!timestamp || !saw_payload) {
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
                self.codex
                    .as_ref()
                    .ok_or_else(invalid)?
                    .check(expected, codex_parent)?;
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
