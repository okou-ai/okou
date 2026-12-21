use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufRead, BufReader, Seek, SeekFrom};
use std::path::Path;

use serde_json::Value;
use uuid::Uuid;

use super::{Result, scan, skip, text};

pub(super) fn select(path: &Path, out: &mut File, limit: u64) -> Result<()> {
    // Only a boundary in the last 'limit' bytes could fit. Start one byte
    // earlier so a boundary exactly at the limit is included.
    let mut reader = BufReader::new(File::open(path)?);
    let before = reader.get_ref().metadata()?.len() - limit - 1;
    reader.seek(SeekFrom::Start(before))?;
    let base = before + reader.skip_until(b'\n')? as u64;
    let mut latest = Err(skip("no_compact_boundary"));
    scan(&mut reader, |offset, _, record| {
        if record.get("subtype").and_then(Value::as_str) == Some("compact_boundary") {
            latest = Generation::start(base + offset, record);
        } else if let Ok(generation) = &mut latest
            && let Err(error) = generation.append(record)
        {
            latest = Err(error);
        }
        Ok(())
    })?;
    let generation = latest?;
    if generation.needs_summary || generation.tools.values().any(|completed| !completed) {
        return Err(skip("incomplete_generation"));
    }
    reader.seek(SeekFrom::Start(generation.offset))?;
    io::copy(&mut reader, out)?;
    Ok(())
}

struct Generation {
    offset: u64,
    needs_summary: bool,
    seen: HashSet<Uuid>,
    tools: HashMap<String, bool>,
}

fn uuid(record: &Value, key: &str) -> Result<Uuid> {
    Uuid::parse_str(text(record, key)?).map_err(|_| skip("invalid_uuid"))
}

impl Generation {
    fn start(offset: u64, record: &Value) -> Result<Self> {
        if text(record, "type")? != "system"
            || record.get("parentUuid") != Some(&Value::Null)
            || record.get("isSidechain") != Some(&Value::Bool(false))
            || record
                .pointer("/compactMetadata/preservedSegment")
                .is_some_and(|v| !v.is_null())
        {
            return Err(skip("unsupported_boundary"));
        }
        // copy_to has already checked all present session IDs against the source.
        text(record, "sessionId")?;
        text(record, "version")?;
        uuid(record, "logicalParentUuid")?;
        Ok(Self {
            offset,
            needs_summary: true,
            seen: HashSet::from([uuid(record, "uuid")?]),
            tools: HashMap::new(),
        })
    }

    fn append(&mut self, record: &Value) -> Result<()> {
        let kind = text(record, "type")?;
        if self.needs_summary {
            if kind != "user" || record.get("isCompactSummary") != Some(&Value::Bool(true)) {
                return Err(skip("missing_summary"));
            }
            text(record, "sessionId")?;
            text(
                record
                    .get("message")
                    .ok_or_else(|| skip("missing_summary"))?,
                "content",
            )?;
            self.needs_summary = false;
        }
        if (matches!(kind, "assistant" | "user" | "attachment" | "system")
            || record.get("uuid").is_some()
            || record.get("parentUuid").is_some())
            && (!self.seen.contains(&uuid(record, "parentUuid")?)
                || !self.seen.insert(uuid(record, "uuid")?))
        {
            return Err(skip("broken_ancestry"));
        }
        if !matches!(kind, "assistant" | "user") {
            return Ok(());
        }
        if record.pointer("/message/role").and_then(Value::as_str) != Some(kind) {
            return Err(skip("invalid_message"));
        }
        let blocks = match record.pointer("/message/content") {
            Some(Value::String(_)) => return Ok(()),
            Some(Value::Array(blocks)) => blocks,
            _ => return Err(skip("invalid_message")),
        };
        for block in blocks {
            match text(block, "type")? {
                "tool_use" if kind == "assistant" => {
                    if self
                        .tools
                        .insert(text(block, "id")?.to_owned(), false)
                        .is_some()
                    {
                        return Err(skip("duplicate_tool_use"));
                    }
                }
                "tool_result" if kind == "user" => {
                    let completed = self
                        .tools
                        .get_mut(text(block, "tool_use_id")?)
                        .filter(|done| !**done)
                        .ok_or_else(|| skip("unpaired_tool_result"))?;
                    *completed = true;
                }
                "tool_use" | "tool_result" => return Err(skip("invalid_tool_role")),
                _ => {}
            }
        }
        Ok(())
    }
}
