use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};
use std::path::Path;

use serde_json::Value;
use uuid::Uuid;

use super::{Result, scan, scan_until, skip, text};

pub(super) fn select(path: &Path, out: &mut File, limit: u64) -> Result<()> {
    let mut reader = BufReader::new(File::open(path)?);
    let (prefix_start, boundary) = latest_boundary(&mut reader, limit)?;
    let start = boundary.validated_start(&mut reader, prefix_start)?;
    reader.seek(SeekFrom::Start(start))?;
    io::copy(&mut reader, out)?;
    Ok(())
}

fn latest_boundary(reader: &mut BufReader<File>, limit: u64) -> Result<(u64, Boundary)> {
    // Start one byte early to include a retained record exactly at the limit.
    let before = reader.get_ref().metadata()?.len() - limit - 1;
    reader.seek(SeekFrom::Start(before))?;
    let base = before + reader.skip_until(b'\n')? as u64;
    let mut prefix_start = base;
    let mut latest = Err(skip("no_compact_boundary"));
    scan(reader, |offset, line, record| {
        if record.get("subtype").and_then(Value::as_str) == Some("compact_boundary") {
            let offset = base + offset;
            let len = line.len() as u64;
            latest = Boundary::parse(offset, len, record).map(|boundary| (prefix_start, boundary));
            // Even a boundary without a UUID can reset Claude's history.
            // Never resolve the next generation's references across it.
            prefix_start = offset + len;
        }
        Ok(())
    })?;
    latest
}

struct Boundary {
    offset: u64,
    end: u64,
    id: Uuid,
    preserved: Option<Preserved>,
}

struct Preserved {
    anchor: Uuid,
    tail: Uuid,
    records: PreservedRecords,
}

enum PreservedRecords {
    Messages(HashMap<Uuid, usize>),
    Segment { head: Uuid },
}

fn uuid(record: &Value, key: &str) -> Result<Uuid> {
    parse_uuid(text(record, key)?)
}

fn parse_uuid(value: &str) -> Result<Uuid> {
    let id = Uuid::parse_str(value).map_err(|_| skip("invalid_uuid"))?;
    // Claude looks up the literal UUID string when relinking messages.
    if id.hyphenated().encode_lower(&mut Uuid::encode_buffer()) != value {
        return Err(skip("invalid_uuid"));
    }
    Ok(id)
}

impl Boundary {
    fn validated_start(self, reader: &mut BufReader<File>, base: u64) -> Result<u64> {
        let mut history = History::default();
        let start = if let Some(preserved) = &self.preserved {
            let len = self.offset - base;
            let mut legacy_path = Vec::new();
            let order = match &preserved.records {
                PreservedRecords::Messages(order) => order,
                PreservedRecords::Segment { head } => {
                    reader.seek(SeekFrom::Start(base))?;
                    legacy_path = segment_path(reader.by_ref().take(len), *head, preserved.tail)?;
                    &legacy_path
                        .iter()
                        .enumerate()
                        .map(|(i, &id)| (id, i))
                        .collect()
                }
            };
            reader.seek(SeekFrom::Start(base))?;
            base + history.validate_prefix(reader.by_ref().take(len), order, &legacy_path)?
        } else {
            self.offset
        };

        reader.seek(SeekFrom::Start(self.end))?;
        let summary = history.read_summary(reader, self.id)?;
        // The text summary adds no tool blocks. Only a summary anchor lets
        // Claude resume directly from the preserved tail, with the same ancestry.
        let tail = history.parents.len();
        let mut roots = HashMap::from([(summary, tail)]);
        if let Some(preserved) = self.preserved {
            if preserved.anchor == summary {
                roots.insert(preserved.tail, tail);
            } else if preserved.anchor != self.id {
                return Err(skip("invalid_preserved_anchor"));
            }
        }
        history.validate_turns(reader, roots)?;
        history.validate_tools()?;
        Ok(start)
    }

    fn parse(offset: u64, len: u64, record: &Value) -> Result<Self> {
        if text(record, "type")? != "system"
            || record.get("parentUuid") != Some(&Value::Null)
            || record.get("isSidechain") != Some(&Value::Bool(false))
        {
            return Err(skip("unsupported_boundary"));
        }
        // copy_to has already checked all present session IDs against the source.
        text(record, "sessionId")?;
        text(record, "version")?;
        uuid(record, "logicalParentUuid")?;
        let preserved = if let Some(list) = record
            .pointer("/compactMetadata/preservedMessages")
            .filter(|v| !v.is_null())
        {
            let ids = list
                .get("uuids")
                .and_then(Value::as_array)
                .ok_or_else(|| skip("invalid_preserved_messages"))?;
            let mut order = HashMap::new();
            let mut tail = None;
            for (index, raw) in ids.iter().enumerate() {
                let id = parse_uuid(raw.as_str().ok_or_else(|| skip("invalid_uuid"))?)?;
                if order.insert(id, index).is_some() {
                    return Err(skip("invalid_preserved_messages"));
                }
                tail = Some(id);
            }
            Some(Preserved {
                anchor: uuid(list, "anchorUuid")?,
                tail: tail.ok_or_else(|| skip("invalid_preserved_messages"))?,
                records: PreservedRecords::Messages(order),
            })
        } else if let Some(segment) = record
            .pointer("/compactMetadata/preservedSegment")
            .filter(|v| !v.is_null())
        {
            Some(Preserved {
                anchor: uuid(segment, "anchorUuid")?,
                tail: uuid(segment, "tailUuid")?,
                records: PreservedRecords::Segment {
                    head: uuid(segment, "headUuid")?,
                },
            })
        } else {
            None
        };
        Ok(Self {
            offset,
            end: offset + len,
            id: uuid(record, "uuid")?,
            preserved,
        })
    }
}

// Legacy segments can span unrelated branches and out-of-order writes.
// Index only parent links here. validate_prefix checks the selected records
// and rejects duplicate UUIDs before any bytes are exported.
fn segment_path(prefix: impl BufRead, head: Uuid, tail: Uuid) -> Result<Vec<Uuid>> {
    let mut parents = HashMap::new();
    scan(prefix, |_, _, record| {
        if record.get("uuid").is_some()
            && let (Ok(id), Ok(parent)) = (uuid(record, "uuid"), uuid(record, "parentUuid"))
        {
            parents.insert(id, parent);
        }
        Ok(())
    })?;
    let mut path = vec![tail];
    let mut id = tail;
    while id != head {
        // Removing each link also stops a cycle on the first repeated UUID.
        id = parents.remove(&id).ok_or_else(|| skip("broken_ancestry"))?;
        path.push(id);
    }
    path.reverse();
    Ok(path)
}

fn is_message(kind: &str) -> bool {
    matches!(kind, "assistant" | "user" | "attachment" | "system")
}

// Session metadata without a UUID or parent does not participate in the chain.
fn link(record: &Value) -> Result<Option<(&str, Uuid, Uuid)>> {
    let kind = text(record, "type")?;
    if !is_message(kind) && record.get("uuid").is_none() && record.get("parentUuid").is_none() {
        return Ok(None);
    }
    Ok(Some((
        kind,
        uuid(record, "uuid")?,
        uuid(record, "parentUuid")?,
    )))
}

#[derive(Default)]
struct History {
    prefix_ids: HashSet<Uuid>,
    // Node zero is the root. Each entry is the parent of node index + 1.
    parents: Vec<usize>,
    tools: HashMap<String, ToolPair>,
}

#[derive(Default)]
struct ToolPair {
    call: Option<usize>,
    result: Option<usize>,
}

impl History {
    fn validate_prefix(
        &mut self,
        prefix: impl BufRead,
        order: &HashMap<Uuid, usize>,
        legacy_path: &[Uuid],
    ) -> Result<u64> {
        let mut start = None;
        let mut matched = 0;
        scan(prefix, |offset, _, record| {
            if record.get("uuid").is_none() {
                return Ok(());
            }
            // Unrelated history before the cut need not use today's UUID format.
            let id = match uuid(record, "uuid") {
                Err(_) if start.is_none() => return Ok(()),
                result => result?,
            };
            let position = order.get(&id).copied();
            if position.is_some() {
                start.get_or_insert(offset);
            }
            if start.is_some() && !self.prefix_ids.insert(id) {
                return Err(skip("invalid_preserved_messages"));
            }
            let Some(position) = position else {
                return Ok(());
            };
            let kind = text(record, "type")?;
            // Claude resolves progress links as it reads the child's parent.
            // They can bridge legacy messages, but cannot be named as messages.
            let progress_link = kind == "progress"
                && position > 0
                && legacy_path
                    .get(position + 1)
                    .is_some_and(|child| !self.prefix_ids.contains(child));
            if !(is_message(kind) || progress_link)
                || record.get("isSidechain") == Some(&Value::Bool(true))
            {
                return Err(skip("invalid_preserved_messages"));
            }
            matched += 1;
            self.check_message(record, kind, position + 1)
        })?;
        let start = start
            .filter(|_| matched == order.len())
            .ok_or_else(|| skip("incomplete_preserved_messages"))?;
        // Claude joins the retained messages into one chain in resume order.
        self.parents.extend(0..matched);
        Ok(start)
    }

    // Follow attachments from the boundary up to and including the summary.
    fn read_summary(&mut self, input: &mut impl BufRead, boundary: Uuid) -> Result<Uuid> {
        let mut previous = boundary;
        if !self.prefix_ids.insert(previous) {
            return Err(skip("broken_ancestry"));
        }
        scan_until(input, |_, _, record| {
            let Some((kind, id, parent)) = link(record)? else {
                return Ok(None);
            };
            if parent != previous
                || record.get("isSidechain") == Some(&Value::Bool(true))
                || !self.prefix_ids.insert(id)
            {
                return Err(skip("broken_ancestry"));
            }
            if kind == "attachment" {
                previous = id;
                return Ok(None);
            }
            if kind != "user" || record.get("isCompactSummary") != Some(&Value::Bool(true)) {
                return Err(skip("missing_summary"));
            }
            text(record, "sessionId")?;
            let message = record
                .get("message")
                .ok_or_else(|| skip("missing_summary"))?;
            text(message, "content")?;
            if message.get("role").and_then(Value::as_str) != Some("user") {
                return Err(skip("invalid_message"));
            }
            Ok(Some(id))
        })?
        .ok_or_else(|| skip("incomplete_generation"))
    }

    fn validate_turns(
        &mut self,
        input: impl BufRead,
        mut nodes: HashMap<Uuid, usize>,
    ) -> Result<()> {
        scan(input, |_, _, record| {
            let Some((kind, id, parent)) = link(record)? else {
                return Ok(());
            };
            let parent = *nodes.get(&parent).ok_or_else(|| skip("broken_ancestry"))?;
            let position = self.parents.len() + 1;
            if self.prefix_ids.contains(&id) || nodes.insert(id, position).is_some() {
                return Err(skip("broken_ancestry"));
            }
            self.parents.push(parent);
            self.check_message(record, kind, position)
        })
    }

    fn validate_tools(&self) -> Result<()> {
        if self.tools.is_empty() {
            return Ok(());
        }
        // Parallel calls can have results on separate branches. A result
        // must be in its call's subtree. Compute subtree sizes bottom up,
        // then assign contiguous preorder ranges instead of walking the
        // entire parent chain again for each result.
        let incomplete = || skip("incomplete_generation");
        let mut sizes = vec![1usize; self.parents.len() + 1];
        for (index, &parent) in self.parents.iter().enumerate().rev() {
            let size = *sizes.get(index + 1).ok_or_else(incomplete)?;
            *sizes.get_mut(parent).ok_or_else(incomplete)? += size;
        }
        let mut ranges = Vec::with_capacity(sizes.len());
        ranges.push(0..1);
        for (&parent, size) in self.parents.iter().zip(sizes.into_iter().skip(1)) {
            let branch = ranges.get_mut(parent).ok_or_else(incomplete)?;
            let start = branch.end;
            branch.end += size;
            ranges.push(start..start + 1);
        }
        for pair in self.tools.values() {
            let call = pair
                .call
                .and_then(|i| ranges.get(i))
                .ok_or_else(incomplete)?;
            let result = pair
                .result
                .and_then(|i| ranges.get(i))
                .ok_or_else(incomplete)?;
            if !call.contains(&result.start) {
                return Err(incomplete());
            }
        }
        Ok(())
    }

    fn check_message(&mut self, record: &Value, kind: &str, position: usize) -> Result<()> {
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
            let slot = match text(block, "type")? {
                "tool_use" if kind == "assistant" => {
                    let id = text(block, "id")?;
                    &mut self.tools.entry(id.to_owned()).or_default().call
                }
                "tool_result" if kind == "user" => {
                    let id = text(block, "tool_use_id")?;
                    &mut self.tools.entry(id.to_owned()).or_default().result
                }
                "tool_use" | "tool_result" => return Err(skip("invalid_tool_role")),
                _ => continue,
            };
            if slot.replace(position).is_some() {
                return Err(skip("duplicate_tool_block"));
            }
        }
        Ok(())
    }
}
