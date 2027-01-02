use super::{
    SessionSource, canonical_session_relative_path, codex_rollout_thread_id,
    codex_sessions_relative_dir, invalid, is_valid_codex_date_segment, jsonl, pi, sqlite,
};
use crate::nofollow_fs::Dir;
use crate::session_backup::RestoreReport;
use crate::session_source::pi_session_file_name;
use crate::session_source::{
    SESSION_BACKUP_MAX_COMPRESSED_BYTES, SESSION_BACKUP_MAX_EXTRACTED_BYTES,
};
use api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::time::{Duration, UNIX_EPOCH};

/// Stream one pinned R2 object into a fresh, exclusively owned Guest Home.
/// A clean miss leaves no staged file. Cleanup can fail after atomic installation.
pub fn restore_session_archive(
    input: impl Read,
    length: u64,
    framework: &str,
    home: &Path,
) -> io::Result<RestoreReport> {
    let mut report = RestoreReport {
        restored: false,
        downloaded_bytes: 0,
    };
    if !(1..=SESSION_BACKUP_MAX_COMPRESSED_BYTES).contains(&length) {
        return Ok(report);
    }
    let Ok(scratch) = super::private_staging(home) else {
        return Ok(report);
    };
    let mut body = input.take(length + 1);
    report.restored = install(&mut body, framework, home, scratch.path()).is_ok();
    report.downloaded_bytes = length + 1 - body.limit();
    scratch.close()?;
    Ok(report)
}

fn install(
    body: &mut io::Take<impl Read>,
    framework: &str,
    home: &Path,
    scratch: &Path,
) -> io::Result<()> {
    let staged = scratch.join("session");
    let mut file = File::options()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&staged)?;
    let (path, mtime) = extract(&mut *body, &mut file)?;
    if body.limit() != 1 {
        return Err(invalid());
    }
    validate_archived_session(framework, &path, &staged)?;
    file.set_modified(
        UNIX_EPOCH
            .checked_add(Duration::from_secs(mtime))
            .ok_or_else(invalid)?,
    )?;
    file.set_permissions(std::fs::Permissions::from_mode(0o600))?;
    let mut parent = Dir::open_absolute(home)?;
    for component in path.parent().ok_or_else(invalid)? {
        parent = parent.create_child_dir(component)?;
    }
    parent.install_child_file(&staged, path.file_name().ok_or_else(invalid)?)
}

fn extract(input: impl Read, file: &mut File) -> io::Result<(PathBuf, u64)> {
    let mut decoder = zstd::stream::read::Decoder::new(input)?.single_frame();
    decoder.window_log_max(27)?;
    let mut archive = tar::Archive::new(decoder);
    // Raw iteration keeps tar from buffering arbitrary long-name or sparse headers.
    let mut entries = archive.entries()?.raw(true);
    let mut entry = entries.next().ok_or_else(invalid)??;
    let path = if entry.header().entry_type().is_pax_local_extensions() {
        if entry.size() > 1024 {
            return Err(invalid());
        }
        let mut extensions = entry.pax_extensions()?.ok_or_else(invalid)?;
        let path = extensions.next().ok_or_else(invalid)??;
        if path.key_bytes() != b"path" || extensions.next().is_some() {
            return Err(invalid());
        }
        let path = PathBuf::from(path.value().map_err(|_| invalid())?);
        entry = entries.next().ok_or_else(invalid)??;
        path
    } else {
        entry.path()?.into_owned()
    };
    let header = entry.header();
    if header.as_ustar().is_none()
        || !header.entry_type().is_file()
        || header.mode()? != 0o600
        || !(1..=SESSION_BACKUP_MAX_EXTRACTED_BYTES).contains(&entry.size())
    {
        return Err(invalid());
    }
    let mtime = header.mtime()?;
    if io::copy(&mut entry, file)? != entry.size() || entries.next().is_some() {
        return Err(invalid());
    }
    // The iterator consumes the first tar end block. Require the exporter's
    // second block, a complete frame and no bytes after it, including read-ahead.
    let mut decoder = archive.into_inner();
    let mut end = [0; 512];
    decoder.read_exact(&mut end)?;
    if end != [0; 512] || decoder.read(&mut [0])? != 0 || !decoder.finish().fill_buf()?.is_empty() {
        return Err(invalid());
    }
    Ok((path, mtime))
}

/// Validate a single privately staged native file before using its archive path.
/// The exporter has already consolidated any WAL. No filesystem lookup uses the
/// archive path here, and no second copy of a large Session is needed.
fn validate_archived_session(framework: &str, relative: &Path, staged: &Path) -> io::Result<()> {
    let name = relative
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or_else(invalid)?;
    let id = relative
        .file_stem()
        .and_then(|s| s.to_str())
        .ok_or_else(invalid)?;
    let file = File::open(staged)?;
    if framework == "codex" {
        let thread = codex_rollout_thread_id(name).ok_or_else(invalid)?;
        let base = codex_sessions_relative_dir()?;
        let mut canonical = base.clone();
        let mut parts = relative.strip_prefix(base).map_err(|_| invalid())?.iter();
        for depth in 0..3 {
            let date = parts.next().and_then(|s| s.to_str()).ok_or_else(invalid)?;
            if !is_valid_codex_date_segment(depth, date) {
                return Err(invalid());
            }
            canonical.push(date);
        }
        canonical.push(name);
        if relative.as_os_str() != canonical.as_os_str() {
            return Err(invalid());
        }
        return if name.ends_with(".zst") {
            let decoded = zstd::stream::read::Decoder::new(file)?;
            jsonl::validate_codex(BufReader::new(decoded), thread.as_str())
        } else {
            jsonl::validate_codex(BufReader::new(file), thread.as_str())
        };
    }

    let check_path = |source| {
        let canonical = canonical_session_relative_path(&source)?.ok_or_else(invalid)?;
        (relative.as_os_str() == canonical.as_os_str())
            .then_some(())
            .ok_or_else(invalid)
    };
    match framework {
        "claude-code" => {
            check_path(SessionSource::ClaudeCode(id.to_owned()))?;
            jsonl::validate_claude(BufReader::new(file), id)
        }
        "antigravity" => {
            check_path(SessionSource::Antigravity(id.to_owned()))?;
            sqlite::consolidate(staged, None)
        }
        "grok" if relative.as_os_str() == super::grok::relative_path().as_os_str() => {
            super::grok::validate(BufReader::new(file), None).map(|_| ())
        }
        "pi" if relative.is_relative() => {
            pi_session_file_name(&Path::new(CANONICAL_GUEST_HOME_DIR).join(relative))
                .ok_or_else(invalid)?;
            pi::validate(
                BufReader::new(file),
                None,
                staged.parent().ok_or_else(invalid)?,
            )
        }
        _ => Err(invalid()),
    }
}
