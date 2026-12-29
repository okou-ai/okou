//! Pure-Rust read-only ext4 Session extraction (`ext4-view`).

use std::fs::{File, OpenOptions};
use std::io;
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, UNIX_EPOCH};

use ext4_view::{Ext4, Ext4Error, File as Ext4File};
use guest_contracts::codex_thread_id::CodexThreadId;
use guest_contracts::session_files::{
    canonical_session_relative_path, codex_rollout_thread_id, codex_sessions_relative_dir,
    is_valid_codex_date_segment,
};
use guest_contracts::session_source::SessionSource;

use super::{SessionArchiveError, SessionExtractionError, SessionOpenFailure, SessionOpenReason};

const SUPERBLOCK_OFFSET: u64 = 1024;
const SUPERBLOCK_SIZE: usize = 1024;
const EXT4_ERROR_FS: u16 = 0x0002;
const INCOMPAT_RECOVER: u32 = 0x0004;
const MAX_EXT4_LOG_BLOCK_SIZE: u32 = 6;
/// Caps `ext4-view`'s eager `Vec::with_capacity(num_block_groups)` allocation to ~1 MiB
/// while supporting standard 4 KiB-block filesystems up to 8 TiB.
const MAX_EXT4_BLOCK_GROUPS: u64 = 65_536;
const MAX_CODEX_SCAN_ENTRIES: usize = 16_384;
/// Safety ceiling for a single extracted Session file (`4 GiB`).
pub const MAX_EXTRACTED_SESSION_BYTES: u64 = 4 * 1024 * 1024 * 1024;

fn map_superblock_read_error(error: io::Error) -> SessionArchiveError {
    if error.kind() == io::ErrorKind::UnexpectedEof {
        SessionArchiveError::Invalid(format!("truncated ext4 superblock: {error}"))
    } else {
        SessionArchiveError::Io(error)
    }
}

fn read_u16_le(bytes: &[u8], offset: usize) -> Result<u16, SessionArchiveError> {
    let slice: [u8; 2] = bytes
        .get(offset..offset + 2)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| SessionArchiveError::Invalid("truncated ext4 superblock".into()))?;
    Ok(u16::from_le_bytes(slice))
}

fn read_u32_le(bytes: &[u8], offset: usize) -> Result<u32, SessionArchiveError> {
    let slice: [u8; 4] = bytes
        .get(offset..offset + 4)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| SessionArchiveError::Invalid("truncated ext4 superblock".into()))?;
    Ok(u32::from_le_bytes(slice))
}

/// Reject superblock flags and unbounded geometry `ext4-view` does not guard before allocating
/// (`EXT4_ERROR_FS`, `INCOMPAT_RECOVER`, oversized block sizes/counts, and excessive block groups);
/// magic, features, and metadata checksums are validated by `Ext4::load`.
fn validate_ext4_superblock_clean(file: &File) -> Result<u64, SessionArchiveError> {
    let image_len = file.metadata()?.len();
    let mut sb = [0u8; SUPERBLOCK_SIZE];
    file.read_exact_at(&mut sb, SUPERBLOCK_OFFSET)
        .map_err(map_superblock_read_error)?;
    if read_u16_le(&sb, 0x3A)? & EXT4_ERROR_FS != 0 {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock has EXT4_ERROR_FS set".into(),
        ));
    }
    if read_u32_le(&sb, 0x60)? & INCOMPAT_RECOVER != 0 {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock has INCOMPAT_RECOVER set".into(),
        ));
    }

    let log_block_size = read_u32_le(&sb, 0x18)?;
    if log_block_size > MAX_EXT4_LOG_BLOCK_SIZE {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock has unsupported block size".into(),
        ));
    }
    let block_size = 1024u64 << log_block_size;
    let blocks_count =
        (u64::from(read_u32_le(&sb, 0x150)?) << 32) | u64::from(read_u32_le(&sb, 0x04)?);
    let first_data_block = u64::from(read_u32_le(&sb, 0x14)?);
    let blocks_per_group = u64::from(read_u32_le(&sb, 0x20)?);
    let Some(fs_bytes) = blocks_count.checked_mul(block_size) else {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock filesystem size overflows".into(),
        ));
    };
    if blocks_per_group == 0 || fs_bytes > image_len {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock geometry exceeds image bounds".into(),
        ));
    }
    let Some(num_data_blocks) = blocks_count.checked_sub(first_data_block) else {
        return Err(SessionArchiveError::Invalid(
            "ext4 superblock first_data_block exceeds blocks_count".into(),
        ));
    };
    let num_block_groups = num_data_blocks.div_ceil(blocks_per_group);
    if num_block_groups == 0 || num_block_groups > MAX_EXT4_BLOCK_GROUPS {
        return Err(SessionArchiveError::Invalid(format!(
            "ext4 superblock block group count ({num_block_groups}) out of bounds"
        )));
    }
    Ok(image_len)
}

/// Extract only the selected canonical Session file (plus optional Antigravity `-wal`) from an
/// inactive ext4 image descriptor into `dest_root` using pure-Rust `ext4-view`.
/// Charge both files to the caller's remaining staging budget before copying.
/// Returns the total native bytes copied, including any WAL.
pub fn extract_ext4_session_files(
    image_file: File,
    selected: &SessionSource,
    dest_root: &Path,
    staging_bytes: u64,
) -> Result<u64, SessionExtractionError> {
    let at = |step| {
        move |source| SessionExtractionError {
            step,
            open_failure: None,
            source,
        }
    };
    let image_len = validate_ext4_superblock_clean(&image_file).map_err(at("superblock"))?;
    let max_extract_bytes = image_len.min(MAX_EXTRACTED_SESSION_BYTES);
    let fs = Ext4::load(Box::new(image_file))
        .map_err(map_ext4_read_error)
        .map_err(at("load_ext4"))?;
    let (rel, sidecar) = session_paths(&fs, selected).map_err(at("locate_session"))?;

    // Check the combined footprint before copying a potentially large
    // database. A transient lack of slots does not invalidate the Session.
    let mut files = Vec::with_capacity(2);
    let mut bytes = 0;
    for (index, path) in std::iter::once(rel).chain(sidecar).enumerate() {
        if let Some(file) = open_verified_ext4_file(&fs, &path, index == 0, max_extract_bytes)? {
            bytes += file.metadata().len();
            files.push((path, file));
        }
    }
    if bytes > staging_bytes {
        return Err(at("capacity")(SessionArchiveError::StagingFull));
    }
    for (path, file) in files {
        copy_verified_ext4_regular_file(file, &path, dest_root).map_err(at("copy_session"))?;
    }
    Ok(bytes)
}

fn session_paths(
    fs: &Ext4,
    selected: &SessionSource,
) -> Result<(PathBuf, Option<PathBuf>), SessionArchiveError> {
    let rel = match selected {
        SessionSource::Codex(id) => find_ext4_codex_rollout(fs, id)?,
        _ => {
            let rel = canonical_session_relative_path(selected)
                .map_err(|e| SessionArchiveError::Invalid(e.to_string()))?
                .ok_or_else(|| {
                    SessionArchiveError::Invalid("missing canonical session path".into())
                })?;
            verify_ext4_ancestors_are_dirs(fs, &rel)?;
            rel
        }
    };

    let mut sidecar = None;
    if matches!(selected, SessionSource::Antigravity(_)) {
        let mut journal = rel.as_os_str().to_owned();
        journal.push("-journal");
        let abs_journal = ext4_abs_path(Path::new(&journal))?;
        match fs.symlink_metadata(abs_journal.as_str()) {
            Err(Ext4Error::NotFound) => {}
            Ok(meta) if meta.file_type().is_regular_file() && meta.len() == 0 => {}
            Ok(_) => {
                return Err(SessionArchiveError::Invalid(
                    "pending or non-regular Antigravity rollback journal".into(),
                ));
            }
            Err(error) => return Err(map_ext4_read_error(error)),
        }

        let mut wal = rel.as_os_str().to_owned();
        wal.push("-wal");
        sidecar = Some(PathBuf::from(wal));
    }

    Ok((rel, sidecar))
}

fn find_ext4_codex_rollout(fs: &Ext4, id: &str) -> Result<PathBuf, SessionArchiveError> {
    let target_thread = CodexThreadId::parse(id)
        .ok_or_else(|| SessionArchiveError::Invalid("invalid Codex thread ID".into()))?;
    let sessions_rel =
        codex_sessions_relative_dir().map_err(|e| SessionArchiveError::Invalid(e.to_string()))?;
    verify_ext4_ancestors_are_dirs(fs, &sessions_rel)?;
    verify_ext4_dir(fs, &sessions_rel)?;
    let mut matched = None;
    let mut remaining = MAX_CODEX_SCAN_ENTRIES;
    scan_ext4_codex_rollouts(
        fs,
        &sessions_rel,
        0,
        &target_thread,
        &mut remaining,
        &mut matched,
    )?;
    matched.ok_or_else(|| {
        SessionArchiveError::Invalid("selected Codex rollout not found in ext4 image".into())
    })
}

fn ext4_abs_path(rel: &Path) -> Result<String, SessionArchiveError> {
    let mut joined = String::from("/");
    for (idx, component) in rel.components().enumerate() {
        let Component::Normal(part) = component else {
            return Err(SessionArchiveError::Invalid("invalid ext4 path".into()));
        };
        let s = part
            .to_str()
            .ok_or_else(|| SessionArchiveError::Invalid("non-UTF-8 ext4 path".into()))?;
        if idx > 0 {
            joined.push('/');
        }
        joined.push_str(s);
    }
    Ok(joined)
}

fn verify_ext4_dir(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    match fs.symlink_metadata(ext4_abs_path(rel)?.as_str()) {
        Ok(meta) if meta.is_dir() => Ok(()),
        Ok(_) | Err(Ext4Error::NotFound) => Err(SessionArchiveError::Invalid(
            "missing or non-directory session ancestor".into(),
        )),
        Err(error) => Err(map_ext4_read_error(error)),
    }
}

fn verify_ext4_ancestors_are_dirs(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    let Some(parent) = rel.parent() else {
        return Err(SessionArchiveError::Invalid("empty session path".into()));
    };
    let mut prefix = PathBuf::new();
    for component in parent.components() {
        let Component::Normal(part) = component else {
            return Err(SessionArchiveError::Invalid("invalid session path".into()));
        };
        prefix.push(part);
        verify_ext4_dir(fs, &prefix)?;
    }
    Ok(())
}

fn scan_ext4_codex_rollouts(
    fs: &Ext4,
    rel_dir: &Path,
    depth: usize,
    target_thread: &CodexThreadId,
    remaining: &mut usize,
    matched: &mut Option<PathBuf>,
) -> Result<(), SessionArchiveError> {
    for entry in fs
        .read_dir(ext4_abs_path(rel_dir)?.as_str())
        .map_err(map_ext4_read_error)?
    {
        let entry = entry.map_err(map_ext4_read_error)?;
        *remaining = remaining.checked_sub(1).ok_or_else(|| {
            SessionArchiveError::Invalid("Codex session scan limit exceeded".into())
        })?;
        let Ok(name) = entry.file_name().as_str() else {
            continue;
        };
        if name == "." || name == ".." {
            continue;
        }
        if depth == 3 {
            if codex_rollout_thread_id(name).as_ref() == Some(target_thread) {
                if matched.is_some() {
                    return Err(SessionArchiveError::Invalid(
                        "ambiguous Codex rollouts for thread".into(),
                    ));
                }
                *matched = Some(rel_dir.join(name));
            }
            continue;
        }
        if !is_valid_codex_date_segment(depth, name) {
            continue;
        }
        let child_rel = rel_dir.join(name);
        verify_ext4_dir(fs, &child_rel)?;
        scan_ext4_codex_rollouts(fs, &child_rel, depth + 1, target_thread, remaining, matched)?;
    }
    Ok(())
}

fn open_verified_ext4_file(
    fs: &Ext4,
    rel: &Path,
    required: bool,
    max_extract_bytes: u64,
) -> Result<Option<Ext4File>, SessionExtractionError> {
    let (file_role, label) = if required {
        ("main", "selected session file")
    } else {
        ("wal", "optional session sidecar")
    };
    let failure = |reason, source| SessionExtractionError {
        step: "open_session",
        open_failure: Some(SessionOpenFailure { file_role, reason }),
        source,
    };
    let invalid = |reason, detail: &str| {
        failure(
            reason,
            SessionArchiveError::Invalid(format!("{label} {detail}")),
        )
    };
    let abs = ext4_abs_path(rel).map_err(|e| failure(SessionOpenReason::InvalidPath, e))?;
    let meta = match fs.symlink_metadata(abs.as_str()) {
        Ok(meta) => meta,
        Err(Ext4Error::NotFound) if !required => return Ok(None),
        Err(Ext4Error::NotFound) => {
            return Err(invalid(SessionOpenReason::Missing, "not found"));
        }
        Err(error) => {
            return Err(failure(
                SessionOpenReason::LookupFailed,
                map_ext4_read_error(error),
            ));
        }
    };
    if !meta.file_type().is_regular_file() {
        return Err(invalid(
            SessionOpenReason::NotRegular,
            "must be a regular file",
        ));
    }
    if required && meta.len() == 0 {
        return Err(invalid(SessionOpenReason::Empty, "must be non-empty"));
    }
    if meta.len() > max_extract_bytes {
        return Err(failure(
            SessionOpenReason::TooLarge,
            SessionArchiveError::LimitExceeded(format!(
                "{label} ({} bytes) exceeds limit ({max_extract_bytes})",
                meta.len()
            )),
        ));
    }

    let file = fs
        .open(abs.as_str())
        .map_err(|e| failure(SessionOpenReason::OpenFailed, map_ext4_read_error(e)))?;
    if file.metadata() != &meta {
        return Err(invalid(
            SessionOpenReason::MetadataChanged,
            "changed during selection",
        ));
    }
    Ok(Some(file))
}

fn copy_verified_ext4_regular_file(
    mut src: Ext4File,
    rel: &Path,
    dest_root: &Path,
) -> Result<(), SessionArchiveError> {
    let dest = dest_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut dst = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&dest)?;
    let copied = io::copy(&mut src, &mut dst).map_err(|error| {
        error
            .downcast::<Ext4Error>()
            .map_or_else(SessionArchiveError::Io, map_ext4_read_error)
    })?;
    let meta = src.metadata();
    if copied != meta.len() {
        return Err(SessionArchiveError::Invalid(format!(
            "session file size mismatch: expected {}, read {copied}",
            meta.len()
        )));
    }
    let mtime = meta.modified();
    let secs = u64::try_from(mtime.seconds()).unwrap_or(0);
    if let Some(modified) = UNIX_EPOCH.checked_add(Duration::new(secs, mtime.nanoseconds())) {
        dst.set_modified(modified)?;
    }
    Ok(())
}

fn map_ext4_read_error(error: Ext4Error) -> SessionArchiveError {
    match error {
        Ext4Error::Io(io_err) => {
            let err = match io_err.downcast::<io::Error>() {
                Ok(err) => *err,
                Err(io_err) => match io_err.downcast::<Box<io::Error>>() {
                    Ok(err) => **err,
                    Err(other) => io::Error::other(other),
                },
            };
            if err.kind() == io::ErrorKind::UnexpectedEof {
                SessionArchiveError::Invalid(format!("truncated ext4 image: {err}"))
            } else {
                SessionArchiveError::Io(err)
            }
        }
        other => SessionArchiveError::Invalid(format!("ext4 read error: {other}")),
    }
}
