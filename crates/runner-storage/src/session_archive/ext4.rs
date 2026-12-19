//! Pure-Rust read-only ext4 Session extraction (`ext4-view`) and cold-Home `mkfs.ext4 -d` builder.

use std::fs::{File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{FileExt, OpenOptionsExt, PermissionsExt, lchown};
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, UNIX_EPOCH};

use ext4_view::{Ext4, Ext4Error};
use guest_contracts::codex_thread_id::CodexThreadId;
use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_files::{
    canonical_session_relative_path, codex_rollout_thread_id, codex_sessions_relative_dir,
    is_valid_codex_date_segment,
};
use guest_contracts::session_source::SessionSource;
use runner_host::bounded_command::{
    BoundedCommandOutcome, CommandOutputPolicy, run_output_bounded,
};

use super::{DEFAULT_MAX_SESSION_BYTES, HomeOwnerPolicy, SessionArchiveError, UnlinkFileOnDrop};

const SUPERBLOCK_OFFSET: u64 = 1024;
const EXT4_SUPER_MAGIC: u16 = 0xEF53;
const EXT4_ERROR_FS: u16 = 0x0002;
const INCOMPAT_RECOVER: u32 = 0x0004;
const INCOMPAT_64BIT: u32 = 0x0080;
const MKFS_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_CODEX_SCAN_ENTRIES: usize = 16_384;

/// Reject conditions `ext4-view` does not reject on its own (`EXT4_ERROR_FS`, `INCOMPAT_RECOVER`
/// journal replay, and backing-file geometry mismatch); full metadata checksums run in `Ext4::load`.
fn validate_ext4_superblock_clean(file: &File) -> Result<u64, SessionArchiveError> {
    let meta = file.metadata()?;
    let image_len = meta.len();
    if !meta.is_file() || image_len < 2048 || !image_len.is_multiple_of(4096) {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "invalid ext4 source image length {image_len}"
        )));
    }
    let mut sb = [0u8; 1024];
    file.read_exact_at(&mut sb, SUPERBLOCK_OFFSET)
        .map_err(|e| SessionArchiveError::CorruptExt4(format!("read superblock: {e}")))?;

    let read_u16 = |o: usize| -> Result<u16, SessionArchiveError> {
        sb.get(o..o + 2)
            .and_then(|s| s.try_into().ok())
            .map(u16::from_le_bytes)
            .ok_or_else(|| SessionArchiveError::CorruptExt4("truncated superblock".into()))
    };
    let read_u32 = |o: usize| -> Result<u32, SessionArchiveError> {
        sb.get(o..o + 4)
            .and_then(|s| s.try_into().ok())
            .map(u32::from_le_bytes)
            .ok_or_else(|| SessionArchiveError::CorruptExt4("truncated superblock".into()))
    };

    if read_u16(0x38)? != EXT4_SUPER_MAGIC {
        return Err(SessionArchiveError::CorruptExt4(
            "invalid ext4 superblock magic".into(),
        ));
    }
    if read_u16(0x3A)? & EXT4_ERROR_FS != 0 {
        return Err(SessionArchiveError::CorruptExt4(
            "ext4 superblock has EXT4_ERROR_FS set".into(),
        ));
    }
    let incompat = read_u32(0x60)?;
    if incompat & INCOMPAT_RECOVER != 0 {
        return Err(SessionArchiveError::DirtyExt4Journal(
            "ext4 superblock has INCOMPAT_RECOVER set".into(),
        ));
    }
    let log_block_size = read_u32(0x18)?;
    let blocks_hi = if incompat & INCOMPAT_64BIT != 0 {
        read_u32(0x150)?
    } else {
        0
    };
    let total_blocks = u64::from(read_u32(0x04)?) | (u64::from(blocks_hi) << 32);
    let expected = (log_block_size <= 6)
        .then(|| total_blocks.checked_mul(1024u64 << log_block_size))
        .flatten();
    if total_blocks == 0 || expected != Some(image_len) {
        return Err(SessionArchiveError::CorruptExt4(
            "ext4 superblock geometry does not match image length".into(),
        ));
    }
    Ok(image_len)
}

/// Extract only the selected canonical Session file (plus optional Antigravity `-wal`) from an
/// inactive ext4 image descriptor into `dest_root` using pure-Rust `ext4-view`.
pub fn extract_ext4_session_files(
    image_file: File,
    selected: &SessionSource,
    dest_root: &Path,
) -> Result<(), SessionArchiveError> {
    let image_len = validate_ext4_superblock_clean(&image_file)?;
    let max_extract_bytes = image_len.min(DEFAULT_MAX_SESSION_BYTES);
    let fs = Ext4::load(Box::new(image_file)).map_err(|e| match e {
        Ext4Error::Io(io_err) => SessionArchiveError::Io(io::Error::other(io_err)),
        other => SessionArchiveError::CorruptExt4(format!("load ext4 image: {other}")),
    })?;

    let rel = match canonical_session_relative_path(selected)
        .map_err(|e| SessionArchiveError::SessionValidation(e.to_string()))?
    {
        Some(rel) => rel,
        None => find_ext4_codex_rollout(&fs, selected)?,
    };

    verify_ext4_ancestors_are_dirs(&fs, &rel)?;
    copy_verified_ext4_regular_file(&fs, &rel, dest_root, true, max_extract_bytes)?;

    if matches!(selected, SessionSource::Antigravity(_)) {
        let mut journal = rel.as_os_str().to_owned();
        journal.push("-journal");
        let abs_journal = ext4_abs_path(Path::new(&journal))?;
        match fs.symlink_metadata(abs_journal.as_str()) {
            Err(Ext4Error::NotFound) => {}
            Ok(meta) if meta.file_type().is_regular_file() && meta.len() == 0 => {}
            Ok(_) => {
                return Err(SessionArchiveError::SessionValidation(
                    "pending or non-regular Antigravity rollback journal".into(),
                ));
            }
            Err(error) => return Err(map_ext4_read_error(error)),
        }

        let mut wal = rel.as_os_str().to_owned();
        wal.push("-wal");
        copy_verified_ext4_regular_file(&fs, Path::new(&wal), dest_root, false, max_extract_bytes)?;
    }

    Ok(())
}

pub(crate) fn seed_pristine_home_defaults(staged_root: &Path) -> Result<(), SessionArchiveError> {
    let workspace = staged_root.join("workspace");
    std::fs::create_dir(&workspace)?;
    std::fs::set_permissions(&workspace, std::fs::Permissions::from_mode(0o755))?;
    for (name, content) in HOME_DEFAULTS {
        let target = staged_root.join(name);
        std::fs::write(&target, content)?;
        std::fs::set_permissions(&target, std::fs::Permissions::from_mode(0o644))?;
    }
    Ok(())
}

pub(crate) fn ensure_owner_policy_supported(
    owner_policy: HomeOwnerPolicy,
) -> Result<(), SessionArchiveError> {
    let current = HomeOwnerPolicy::current_process();
    if current != owner_policy && !nix::unistd::geteuid().is_root() {
        return Err(SessionArchiveError::InvalidInput(format!(
            "cannot chown staged tree from {}:{} to {}:{} without root",
            current.uid, current.gid, owner_policy.uid, owner_policy.gid
        )));
    }
    Ok(())
}

pub(crate) fn ensure_staged_tree_ownership(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<(), SessionArchiveError> {
    if HomeOwnerPolicy::current_process() == owner_policy {
        return Ok(());
    }
    ensure_owner_policy_supported(owner_policy)?;
    let (uid, gid) = (Some(owner_policy.uid), Some(owner_policy.gid));
    let mut stack = vec![staged_root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        lchown(&dir, uid, gid)?;
        for entry in std::fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            if entry.file_type()?.is_dir() {
                stack.push(path);
            } else {
                lchown(&path, uid, gid)?;
            }
        }
    }
    Ok(())
}

/// Format a clean sparse ext4 Home image via `runner_host::bounded_command::run_output_bounded`.
pub(crate) async fn run_mkfs_ext4(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
    target_image: &Path,
    image_size_bytes: u64,
) -> Result<(), SessionArchiveError> {
    let file = tokio::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(target_image)
        .await?;
    let mut unlink_guard = UnlinkFileOnDrop::new(target_image.to_path_buf());
    file.set_len(image_size_bytes).await?;
    drop(file);

    let ext_opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        owner_policy.uid, owner_policy.gid
    );
    let mut cmd = tokio::process::Command::new("mkfs.ext4");
    cmd.args(["-F", "-q", "-d"])
        .arg(staged_root)
        .args(["-E", &ext_opts, "--"])
        .arg(target_image);
    match run_output_bounded(
        cmd,
        "mkfs.ext4",
        CommandOutputPolicy::diagnostic_stderr(),
        MKFS_TIMEOUT,
    )
    .await
    .map_err(|e| SessionArchiveError::ToolError(format!("run mkfs.ext4: {e:?}")))?
    {
        BoundedCommandOutcome::Exited(out) if out.status.success() => {}
        BoundedCommandOutcome::Exited(out) => {
            return Err(SessionArchiveError::ToolError(format!(
                "mkfs.ext4 exited with {}: {}",
                out.status,
                String::from_utf8_lossy(&out.stderr).trim()
            )));
        }
        BoundedCommandOutcome::TimedOut => {
            return Err(SessionArchiveError::ToolError(format!(
                "mkfs.ext4 timed out after {}s",
                MKFS_TIMEOUT.as_secs()
            )));
        }
    }

    let built = tokio::fs::File::open(target_image).await?;
    let actual_len = built.metadata().await?.len();
    if actual_len != image_size_bytes {
        return Err(SessionArchiveError::ToolError(format!(
            "mkfs.ext4 size mismatch: expected {image_size_bytes}, got {actual_len}"
        )));
    }
    built.sync_all().await?;
    unlink_guard.disarm();
    Ok(())
}

fn find_ext4_codex_rollout(
    fs: &Ext4,
    selected: &SessionSource,
) -> Result<PathBuf, SessionArchiveError> {
    let SessionSource::Codex(id) = selected else {
        return Err(SessionArchiveError::SessionValidation(
            "missing canonical session path".into(),
        ));
    };
    let target_id = CodexThreadId::parse(id)
        .ok_or_else(|| SessionArchiveError::SessionValidation("invalid Codex thread ID".into()))?
        .into_string();
    let sessions_rel = codex_sessions_relative_dir()
        .map_err(|e| SessionArchiveError::SessionValidation(e.to_string()))?;
    verify_ext4_ancestors_are_dirs(fs, &sessions_rel)?;
    verify_ext4_dir(fs, &sessions_rel)?;
    let mut matched = None;
    let mut remaining = MAX_CODEX_SCAN_ENTRIES;
    scan_ext4_codex_rollouts(
        fs,
        &sessions_rel,
        0,
        &target_id,
        &mut remaining,
        &mut matched,
    )?;
    matched.ok_or_else(|| {
        SessionArchiveError::SessionValidation(
            "selected Codex rollout not found in ext4 image".into(),
        )
    })
}

fn ext4_abs_path(rel: &Path) -> Result<String, SessionArchiveError> {
    let mut joined = String::from("/");
    for (idx, component) in rel.components().enumerate() {
        let Component::Normal(part) = component else {
            return Err(SessionArchiveError::SessionValidation(
                "invalid ext4 path".into(),
            ));
        };
        let s = part
            .to_str()
            .ok_or_else(|| SessionArchiveError::SessionValidation("non-UTF-8 ext4 path".into()))?;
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
        Ok(_) | Err(Ext4Error::NotFound) => Err(SessionArchiveError::SessionValidation(format!(
            "missing or non-directory session ancestor {}",
            rel.display()
        ))),
        Err(error) => Err(map_ext4_read_error(error)),
    }
}

fn verify_ext4_ancestors_are_dirs(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    let Some(parent) = rel.parent() else {
        return Err(SessionArchiveError::SessionValidation(
            "empty session path".into(),
        ));
    };
    let mut prefix = PathBuf::new();
    for component in parent.components() {
        let Component::Normal(part) = component else {
            return Err(SessionArchiveError::SessionValidation(
                "invalid session path".into(),
            ));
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
    target_thread: &str,
    remaining: &mut usize,
    matched: &mut Option<PathBuf>,
) -> Result<(), SessionArchiveError> {
    for entry in fs
        .read_dir(ext4_abs_path(rel_dir)?.as_str())
        .map_err(map_ext4_read_error)?
    {
        let entry = entry.map_err(map_ext4_read_error)?;
        let Ok(name) = entry.file_name().as_str() else {
            continue;
        };
        if name == "." || name == ".." {
            continue;
        }
        *remaining = remaining.checked_sub(1).ok_or_else(|| {
            SessionArchiveError::SessionValidation("Codex session scan limit exceeded".into())
        })?;
        if depth == 3 {
            if codex_rollout_thread_id(name).as_deref() == Some(target_thread) {
                if matched.is_some() {
                    return Err(SessionArchiveError::SessionValidation(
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

fn copy_verified_ext4_regular_file(
    fs: &Ext4,
    rel: &Path,
    dest_root: &Path,
    required: bool,
    max_extract_bytes: u64,
) -> Result<(), SessionArchiveError> {
    let abs = ext4_abs_path(rel)?;
    let meta = match fs.symlink_metadata(abs.as_str()) {
        Ok(meta) => meta,
        Err(Ext4Error::NotFound) if !required => return Ok(()),
        Err(Ext4Error::NotFound) => {
            return Err(SessionArchiveError::SessionValidation(format!(
                "required session file {} not found",
                rel.display()
            )));
        }
        Err(error) => return Err(map_ext4_read_error(error)),
    };
    if !meta.file_type().is_regular_file() || (required && meta.len() == 0) {
        return Err(SessionArchiveError::SessionValidation(format!(
            "session path {} must be a non-empty regular file",
            rel.display()
        )));
    }
    if meta.len() > max_extract_bytes {
        return Err(SessionArchiveError::LimitExceeded(format!(
            "ext4 session file {} ({} bytes) exceeds limit ({max_extract_bytes})",
            rel.display(),
            meta.len()
        )));
    }

    let dest = dest_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut src = fs.open(abs.as_str()).map_err(map_ext4_read_error)?;
    let mut dst = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&dest)?;
    let mut buf = vec![0u8; 64 * 1024];
    let mut copied = 0u64;
    loop {
        let n = src.read_bytes(&mut buf).map_err(map_ext4_read_error)?;
        if n == 0 {
            break;
        }
        let chunk = buf
            .get(..n)
            .ok_or_else(|| io::Error::other("ext4 read slice"))?;
        dst.write_all(chunk)?;
        copied = copied.saturating_add(n as u64);
    }
    if copied != meta.len() {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "ext4 session file {} size mismatch: expected {}, read {copied}",
            rel.display(),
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
        Ext4Error::Io(io_err) => SessionArchiveError::Io(io::Error::other(io_err)),
        Ext4Error::NotFound
        | Ext4Error::NotADirectory
        | Ext4Error::IsADirectory
        | Ext4Error::IsASpecialFile => {
            SessionArchiveError::SessionValidation(format!("invalid session path in ext4: {error}"))
        }
        other => SessionArchiveError::CorruptExt4(format!("corrupt ext4 image: {other}")),
    }
}
