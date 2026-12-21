use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::File;
use std::io::{BufReader, Seek, Write};
use std::os::unix::fs::FileExt;
use std::path::Path;

use serde_json::Value;
use serde_json::value::{RawValue, to_raw_value};

use super::{Result, scan, skip, text};

// Bound the index independently of the size of message bodies.
const MAX_ENTRIES: usize = 100_000;

struct Entry {
    offset: u64,
    len: usize,
    parent: Option<String>,
    kind: Kind,
}

enum Kind {
    Compaction(String),
    Model,
    Thinking,
    Title,
    Label(String),
    Edit(String),
    Extension,
    Other,
}

fn id(record: &Value, key: &str) -> Result<String> {
    let value = text(record, key)?;
    if value.len() > 256 {
        return Err(skip("oversized_entry_id"));
    }
    Ok(value.to_owned())
}

pub(super) fn select(path: &Path, out: &mut File, limit: u64) -> Result<()> {
    let file = File::open(path)?;
    let mut entries = HashMap::new();
    let mut header = true;
    let mut leaf = None;
    let mut title = None;
    scan(BufReader::new(&file), |offset, raw, record| {
        let kind = text(record, "type")?;
        if header {
            if kind != "session" || record.get("version").and_then(Value::as_u64) != Some(3) {
                return Err(skip("unsupported_pi_version"));
            }
            out.write_all(raw)?;
            header = false;
            return Ok(());
        }
        if entries.len() >= MAX_ENTRIES {
            return Err(skip("entry_index_limit"));
        }
        let key = id(record, "id")?;
        let parent = match record.get("parentId") {
            Some(Value::Null) => None,
            _ => Some(id(record, "parentId")?),
        };
        let kind = match kind {
            "compaction" => {
                text(record, "summary")?;
                Kind::Compaction(id(record, "firstKeptEntryId")?)
            }
            "model_change" => Kind::Model,
            "message"
                if record.pointer("/message/role").and_then(Value::as_str) == Some("assistant") =>
            {
                Kind::Model
            }
            "thinking_level_change" => {
                text(record, "thinkingLevel")?;
                Kind::Thinking
            }
            "session_info" => {
                if record.get("name").is_some_and(|name| !name.is_string()) {
                    return Err(skip("invalid_session_name"));
                }
                title = Some(key.clone());
                Kind::Title
            }
            "custom" | "custom_message" => Kind::Extension,
            "label" => Kind::Label(id(record, "targetId")?),
            "context_edit" => Kind::Edit(id(record, "targetId")?),
            "usage" | "branch_summary" | "message" => Kind::Other,
            _ => return Err(skip("unknown_entry")),
        };
        entries.insert(
            key.clone(),
            Entry {
                offset,
                len: raw.len(),
                parent,
                kind,
            },
        );
        leaf = Some(key);
        Ok(())
    })?;

    // copy_to already establishes unique IDs and an acyclic graph. Pi follows
    // the last entry's ancestry, which need not be a suffix of the file.
    let mut branch = Vec::new();
    let mut cursor = leaf.as_deref();
    while let Some(key) = cursor {
        let entry = entries.get(key).ok_or_else(|| skip("broken_branch"))?;
        branch.push((key, entry));
        cursor = entry.parent.as_deref();
    }
    branch.reverse();
    let (index, first) = branch
        .iter()
        .enumerate()
        .rev()
        .find_map(|(i, (_, entry))| {
            if let Kind::Compaction(first) = &entry.kind {
                Some((i, first))
            } else {
                None
            }
        })
        .ok_or_else(|| skip("no_compaction"))?;
    // A compaction can use its own ID when it kept no earlier messages.
    let cut = branch
        .iter()
        .take(index + 1)
        .position(|(key, _)| key == first)
        .ok_or_else(|| skip("broken_compaction"))?;
    let (prefix, kept) = branch.split_at(cut);
    let model = prefix
        .iter()
        .rev()
        .find(|(_, entry)| matches!(entry.kind, Kind::Model))
        .map(|e| e.0);
    let thinking = prefix
        .iter()
        .rev()
        .find(|(_, entry)| matches!(entry.kind, Kind::Thinking))
        .map(|e| e.0);
    let state = [model, thinking, title.as_deref()];
    let selected = prefix
        .iter()
        .filter(|(key, _)| state.contains(&Some(key)))
        .chain(kept);
    let ids: HashSet<_> = selected.clone().map(|(key, _)| *key).collect();

    // Names, labels and extensions have file-wide effects, even off branch.
    if title.as_deref().is_some_and(|key| !ids.contains(key))
        || entries.iter().any(|(key, e)| {
            matches!(e.kind, Kind::Label(_) | Kind::Extension) && !ids.contains(key.as_str())
        })
    {
        return Err(skip("lost_global_state"));
    }
    let mut parent = None;
    let mut raw = Vec::new();
    for &(key, entry) in selected {
        if let Kind::Label(target) | Kind::Edit(target) = &entry.kind
            && !ids.contains(target.as_str())
        {
            return Err(skip("lost_target"));
        }
        raw.resize(entry.len, 0);
        file.read_exact_at(&mut raw, entry.offset)?;
        if entry.parent.as_deref() == parent {
            out.write_all(&raw)?;
        } else {
            // Only the carried settings and first kept entry can change parents.
            // Keep opaque fields and numeric literals intact during reparenting.
            let mut record: BTreeMap<String, &RawValue> =
                serde_json::from_slice(&raw).map_err(|_| skip("invalid_entry"))?;
            let new_parent = to_raw_value(&parent).map_err(std::io::Error::from)?;
            record.insert("parentId".into(), &new_parent);
            serde_json::to_writer(&mut *out, &record).map_err(std::io::Error::from)?;
            out.write_all(b"\n")?;
        }
        if out.stream_position()? > limit {
            return Err(skip("still_oversized"));
        }
        parent = Some(key);
    }
    Ok(())
}
