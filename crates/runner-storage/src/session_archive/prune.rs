//! Select native history only on an oversized private backup copy.

mod antigravity;
mod claude;
mod codex;
mod grok;
mod pi;

use std::fs::File;
use std::io::{BufRead, Read};
use std::path::Path;
use std::time::Instant;

use guest_contracts::session_files::SessionCopy;
use guest_contracts::session_source::SessionSource;
use serde_json::Value;

use super::SessionArchiveError;

type Result<T> = std::result::Result<T, SessionArchiveError>;

// As in the native selectors, bound individual records independently of the
// archive budget. Small Sessions never pass through this parser.
const MAX_RECORD_BYTES: u64 = 16 * 1024 * 1024;

fn skip(reason: &'static str) -> SessionArchiveError {
    SessionArchiveError::LimitExceeded(reason.into())
}

pub(super) fn prune(
    session: &SessionSource,
    copy: SessionCopy,
    scratch: &Path,
    limit: u64,
) -> Result<SessionCopy> {
    let start = Instant::now();
    let path = copy.home.path().join(&copy.relative_path);
    let result = prune_staged(session, &path, limit).and_then(|()| {
        let checked = session.copy_to(copy.home.path(), scratch)?;
        if checked.bytes > limit {
            return Err(skip("still_oversized"));
        }
        Ok(checked)
    });
    let (outcome, reason) = match &result {
        Ok(_) => ("pruned", "within_limit"),
        Err(SessionArchiveError::LimitExceeded(reason)) => ("skipped", reason.as_str()),
        Err(_) => ("error", "io_or_validation"),
    };
    tracing::info!(
        framework = session.framework_name(),
        original_bytes = copy.bytes,
        pruned_bytes = result.as_ref().ok().map(|checked| checked.bytes),
        duration_ms = start.elapsed().as_millis() as u64,
        outcome,
        reason,
        "Offline session backup pruning"
    );
    result
}

fn prune_staged(session: &SessionSource, path: &Path, limit: u64) -> Result<()> {
    let modified = path.metadata()?.modified()?;
    match session {
        SessionSource::ClaudeCode(_) => rewrite(path, |out| claude::select(path, out, limit))?,
        SessionSource::Codex(id) => rewrite(path, |out| codex::select(path, id, out, limit))?,
        SessionSource::Pi { .. } => rewrite(path, |out| pi::select(path, out, limit))?,
        SessionSource::Antigravity(_) => antigravity::prune(path, limit)?,
        SessionSource::Grok(id) => rewrite(path, |out| grok::select(path, id, out, limit))?,
    }
    let file = File::open(path)?;
    if file.metadata()?.len() > limit {
        return Err(skip("still_oversized"));
    }
    file.set_modified(modified)?;
    Ok(())
}

fn rewrite(path: &Path, select: impl FnOnce(&mut File) -> Result<()>) -> Result<()> {
    let mut output = tempfile::NamedTempFile::new_in(path.parent().ok_or_else(|| skip("path"))?)?;
    select(output.as_file_mut())?;
    output.persist(path).map_err(|e| e.error)?;
    Ok(())
}

fn text<'a>(record: &'a Value, key: &str) -> Result<&'a str> {
    record
        .get(key)
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| skip("invalid_record"))
}

// Keep byte offsets into the immutable snapshot instead of accumulating a
// generation in RAM. The callback sees each complete, newline-delimited record.
fn scan(
    input: impl BufRead,
    mut visit: impl FnMut(u64, &[u8], &Value) -> Result<()>,
) -> Result<()> {
    scan_until(input, |offset, line, record| {
        visit(offset, line, record)?;
        Ok(None::<()>)
    })?;
    Ok(())
}

// Stop immediately after the selected record, leaving the reader positioned
// for the next part of the same history.
fn scan_until<T>(
    mut input: impl BufRead,
    mut visit: impl FnMut(u64, &[u8], &Value) -> Result<Option<T>>,
) -> Result<Option<T>> {
    let mut offset = 0;
    let mut line = Vec::new();
    loop {
        line.clear();
        let len = input
            .by_ref()
            .take(MAX_RECORD_BYTES + 1)
            .read_until(b'\n', &mut line)? as u64;
        if len == 0 {
            return Ok(None);
        }
        if len > MAX_RECORD_BYTES {
            return Err(skip("record_too_large"));
        }
        // Pi permits blank lines, including a standalone byte order mark.
        if !line
            .strip_prefix(b"\xef\xbb\xbf")
            .unwrap_or(&line)
            .iter()
            .all(u8::is_ascii_whitespace)
        {
            let record = serde_json::from_slice(&line).map_err(|_| skip("invalid_record"))?;
            if let Some(found) = visit(offset, &line, &record)? {
                return Ok(Some(found));
            }
        }
        offset += len;
    }
}
