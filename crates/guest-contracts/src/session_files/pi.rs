//! Check the native tree without keeping a Session-sized set of IDs in memory.

use super::invalid;
use super::jsonl::{Field, read_record};
use crate::cli_agent_session_id::is_valid_cli_agent_session_id;
use rusqlite::{Connection, OpenFlags, Statement};
use std::io::{self, BufRead};
use std::path::Path;
use struson::reader::ValueType;

// Pi skips lines that are empty after JavaScript trim(). Other than JSON
// whitespace, those characters are only legal on an entirely blank line.
fn has_record(input: &mut impl BufRead) -> io::Result<bool> {
    let mut blank_only = false;
    while let Some(&first) = input.fill_buf()?.first() {
        match first {
            b'\n' => blank_only = false,
            b'\r' | b' ' | b'\t' => {}
            b'\x0b' | b'\x0c' => blank_only = true,
            0xc2..=0xef => {
                // All non-ASCII trim characters fit in two or three bytes.
                let mut bytes = [0; 3];
                let len = if first < 0xe0 { 2 } else { 3 };
                let utf8 = bytes.get_mut(..len).ok_or_else(invalid)?;
                input.read_exact(utf8)?;
                let ch = std::str::from_utf8(utf8)
                    .map_err(|_| invalid())?
                    .chars()
                    .next()
                    .ok_or_else(invalid)?;
                if ch != '\u{feff}' && (!ch.is_whitespace() || ch == '\u{85}') {
                    return Err(invalid());
                }
                blank_only = true;
                continue;
            }
            _ if blank_only => return Err(invalid()),
            _ => return Ok(true),
        }
        input.consume(1);
    }
    Ok(false)
}

pub(super) fn read_session_id(mut input: impl BufRead) -> io::Result<String> {
    if !has_record(&mut input)? {
        return Err(invalid());
    }
    let header = read_record(&mut input, &["type", "id"])?;
    if header.get("type").and_then(Field::text) != Some("session") {
        return Err(invalid());
    }
    let id = header
        .get("id")
        .and_then(Field::text)
        .filter(|value| is_valid_cli_agent_session_id(value))
        .ok_or_else(invalid)?;
    Ok(id.to_owned())
}

pub(super) fn validate(mut input: impl BufRead, id: &str, staged: &Path) -> io::Result<()> {
    if !has_record(&mut input)? {
        return Err(invalid());
    }
    let header = read_record(&mut input, &["type", "id", "version"])?;
    if header.get("type").and_then(Field::text) != Some("session")
        || header.get("id").and_then(Field::text) != Some(id)
    {
        return Err(invalid());
    }
    match header.get("version") {
        // The SDK supplies both IDs during v1 migration.
        None | Some(Field::Kind(ValueType::Null) | Field::Number(1)) => entries(&mut input, None),
        Some(Field::Number(2 | 3)) => {
            let scratch = tempfile::NamedTempFile::new_in(staged)?;
            validate_tree(&mut input, scratch.path())?;
            scratch.close()
        }
        _ => Err(invalid()),
    }
}

fn entries(input: &mut impl BufRead, mut insert: Option<Statement<'_>>) -> io::Result<()> {
    let keys: &[&str] = if insert.is_some() {
        &["type", "id", "parentId"]
    } else {
        &["type"]
    };
    while has_record(input)? {
        let entry = read_record(input, keys)?;
        if matches!(
            entry.get("type").and_then(Field::text),
            None | Some("session")
        ) {
            return Err(invalid());
        }
        if let Some(statement) = &mut insert {
            let id = entry
                .get("id")
                .and_then(Field::text)
                .filter(|value| !value.is_empty())
                .ok_or_else(invalid)?;
            let parent = match entry.get("parentId") {
                Some(Field::Kind(ValueType::Null)) => None,
                Some(Field::Text(id)) => Some(id),
                _ => return Err(invalid()),
            };
            statement.execute((id, parent)).map_err(|_| invalid())?;
        }
    }
    Ok(())
}

fn validate_tree(input: &mut impl BufRead, path: &Path) -> io::Result<()> {
    let db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )
    .map_err(|_| invalid())?;
    db.execute_batch(
        "PRAGMA journal_mode=OFF;
         BEGIN;
         CREATE TABLE entries(id TEXT PRIMARY KEY, parent TEXT) WITHOUT ROWID;
         CREATE INDEX children ON entries(parent);",
    )
    .map_err(|_| invalid())?;
    let insert = db
        .prepare("INSERT INTO entries VALUES (?1, ?2)")
        .map_err(|_| invalid())?;
    entries(input, Some(insert))?;

    // A unique ID has one parent. Walking down from every null or missing
    // parent visits each rooted entry once. A cycle cannot be reached, even
    // when it is in an inactive branch. Forward references are valid.
    let rooted: bool = db
        .query_row(
            "WITH RECURSIVE reachable(id) AS (
             SELECT id FROM entries AS e
             WHERE NOT EXISTS (SELECT 1 FROM entries WHERE id = e.parent)
             UNION ALL
             SELECT e.id FROM entries AS e JOIN reachable ON e.parent = reachable.id
         )
         SELECT (SELECT count(*) FROM reachable) = (SELECT count(*) FROM entries)",
            [],
            |row| row.get(0),
        )
        .map_err(|_| invalid())?;
    rooted.then_some(()).ok_or_else(invalid)
}
