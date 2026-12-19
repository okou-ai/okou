//! Pure-Rust read-only ext4 Session extraction (`ext4-view`) and cold-Home `mkfs.ext4 -d` builder.

use std::ffi::{CString, OsStr};
use std::fs::{File, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{FileExt, OpenOptionsExt, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant, UNIX_EPOCH};

use ext4_view::{Ext4, Ext4Error};
use guest_contracts::codex_thread_id::CodexThreadId;
use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::{
    canonical_session_relative_path, codex_rollout_thread_id, codex_sessions_relative_dir,
    is_valid_codex_date_segment,
};
use guest_contracts::session_source::SessionSource;
use rustix::fs::{AtFlags, Gid, Uid};

use super::{DEFAULT_MAX_SESSION_BYTES, HomeOwnerPolicy, SessionArchiveError};

const SUPERBLOCK_OFFSET: u64 = 1024;
const SUPERBLOCK_LEN: usize = 1024;
const EXT4_SUPER_MAGIC: u16 = 0xEF53;
const EXT4_ERROR_FS: u16 = 0x0002;
const INCOMPAT_RECOVER: u32 = 0x0004;
const INCOMPAT_64BIT: u32 = 0x0080;

const MKFS_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_MKFS_STDERR_BYTES: u64 = 16 * 1024;
const MAX_CODEX_SCAN_ENTRIES: usize = 16_384;

/// Validate the 1 KiB ext4 superblock before opening with `ext4-view`.
///
/// Rejects non-regular files, unaligned lengths, bad magic, `EXT4_ERROR_FS`, dirty journals
/// (`INCOMPAT_RECOVER`, which `ext4-view` would otherwise replay), and backing-file geometry
/// mismatches. Full metadata CRC32C checksums are validated by `Ext4::load`.
pub(crate) fn validate_ext4_superblock_clean(file: &File) -> Result<u64, SessionArchiveError> {
    let meta = file
        .metadata()
        .map_err(|error| SessionArchiveError::Io(format!("stat ext4 image: {error}")))?;
    if !meta.is_file() {
        return Err(SessionArchiveError::CorruptExt4(
            "ext4 source is not a regular file".into(),
        ));
    }
    let image_len = meta.len();
    if image_len < SUPERBLOCK_OFFSET + SUPERBLOCK_LEN as u64 || !image_len.is_multiple_of(4096) {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "invalid ext4 image length {image_len}"
        )));
    }

    let mut sb = [0u8; SUPERBLOCK_LEN];
    read_exact_at(file, &mut sb, SUPERBLOCK_OFFSET)?;

    let magic = le_u16(&sb, 0x38)?;
    if magic != EXT4_SUPER_MAGIC {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "invalid ext4 superblock magic {magic:#06x}"
        )));
    }
    let log_block_size = le_u32(&sb, 0x18)?;
    if log_block_size > 6 {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "unsupported ext4 log block size {log_block_size}"
        )));
    }
    let block_size = 1024u64 << log_block_size;

    if le_u16(&sb, 0x3A)? & EXT4_ERROR_FS != 0 {
        return Err(SessionArchiveError::CorruptExt4(
            "ext4 superblock marks filesystem with errors (EXT4_ERROR_FS)".into(),
        ));
    }
    let feature_incompat = le_u32(&sb, 0x60)?;
    if feature_incompat & INCOMPAT_RECOVER != 0 {
        return Err(SessionArchiveError::DirtyExt4Journal(
            "ext4 superblock has INCOMPAT_RECOVER set (needs journal recovery)".into(),
        ));
    }

    let blocks_lo = le_u32(&sb, 0x04)?;
    let blocks_hi = if feature_incompat & INCOMPAT_64BIT != 0 {
        le_u32(&sb, 0x150)?
    } else {
        0
    };
    let total_blocks = u64::from(blocks_lo) | (u64::from(blocks_hi) << 32);
    let expected_fs_bytes = total_blocks
        .checked_mul(block_size)
        .ok_or_else(|| SessionArchiveError::CorruptExt4("ext4 block count overflow".into()))?;
    if total_blocks == 0 || expected_fs_bytes != image_len {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "ext4 superblock geometry ({expected_fs_bytes} bytes) does not match backing image length ({image_len} bytes)"
        )));
    }

    Ok(image_len)
}

/// Extract only the selected canonical Session file (plus optional Antigravity `-wal`/`-journal`
/// sidecars) from an inactive ext4 image descriptor into `dest_root` using pure-Rust `ext4-view`.
pub fn extract_ext4_session_files(
    image_file: File,
    selected: &SessionSource,
    dest_root: &Path,
) -> Result<(), SessionArchiveError> {
    let image_len = validate_ext4_superblock_clean(&image_file)?;
    let max_extract_bytes = image_len.min(DEFAULT_MAX_SESSION_BYTES);
    let fs = Ext4::load(Box::new(image_file)).map_err(map_ext4_load_error)?;

    let rel = match canonical_session_relative_path(selected).map_err(|error| {
        SessionArchiveError::SessionValidation(format!("invalid session source: {error}"))
    })? {
        Some(rel) => rel,
        None => {
            let SessionSource::Codex(id) = selected else {
                return Err(SessionArchiveError::SessionValidation(
                    "missing canonical session path".into(),
                ));
            };
            let target_id = CodexThreadId::parse(id)
                .ok_or_else(|| {
                    SessionArchiveError::SessionValidation("invalid Codex thread ID".into())
                })?
                .into_string();
            let sessions_rel = codex_sessions_relative_dir().map_err(|error| {
                SessionArchiveError::SessionValidation(format!("codex sessions dir: {error}"))
            })?;
            verify_ext4_ancestors_are_dirs(&fs, &sessions_rel)?;
            verify_ext4_dir(&fs, &sessions_rel)?;
            let mut matched = None;
            let mut remaining = MAX_CODEX_SCAN_ENTRIES;
            scan_ext4_codex_rollouts(
                &fs,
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
            })?
        }
    };

    verify_ext4_ancestors_are_dirs(&fs, &rel)?;
    copy_verified_ext4_regular_file(&fs, &rel, dest_root, true, max_extract_bytes)?;

    if matches!(selected, SessionSource::Antigravity(_)) {
        let mut journal = rel.as_os_str().to_owned();
        journal.push("-journal");
        ensure_no_pending_ext4_journal(&fs, Path::new(&journal))?;

        let mut wal = rel.as_os_str().to_owned();
        wal.push("-wal");
        copy_verified_ext4_regular_file(&fs, Path::new(&wal), dest_root, false, max_extract_bytes)?;
    }

    Ok(())
}

/// Seed the shared public initial shell defaults and empty `workspace` directory that
/// `guest-home-mount` initializes on a pristine cold-sandbox Home drive.
pub(crate) fn seed_pristine_home_defaults(staged_root: &Path) -> Result<(), SessionArchiveError> {
    let workspace = staged_root.join("workspace");
    std::fs::create_dir(&workspace).map_err(|error| {
        SessionArchiveError::Io(format!("create session home workspace dir: {error}"))
    })?;
    std::fs::set_permissions(&workspace, std::fs::Permissions::from_mode(0o755)).map_err(
        |error| SessionArchiveError::Io(format!("chmod session home workspace dir: {error}")),
    )?;

    for (name, content) in HOME_DEFAULTS {
        let target = staged_root.join(name);
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o644)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&target)
            .map_err(|error| {
                SessionArchiveError::Io(format!("create session home default {name}: {error}"))
            })?;
        file.set_permissions(std::fs::Permissions::from_mode(0o644))
            .map_err(|error| {
                SessionArchiveError::Io(format!("chmod session home default {name}: {error}"))
            })?;
        file.write_all(content).map_err(|error| {
            SessionArchiveError::Io(format!("write session home default {name}: {error}"))
        })?;
    }
    Ok(())
}

/// Format a clean sparse ext4 Home image from `staged_root` using unprivileged `mkfs.ext4 -d`.
pub(crate) fn run_mkfs_ext4(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
    target_image: &Path,
    image_size_bytes: u64,
) -> Result<(), SessionArchiveError> {
    if image_size_bytes == 0 || !image_size_bytes.is_multiple_of(4096) {
        return Err(SessionArchiveError::InvalidInput(format!(
            "target ext4 image size ({image_size_bytes}) must be a non-zero multiple of 4096"
        )));
    }
    ensure_staged_tree_ownership(staged_root, owner_policy)?;

    {
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(target_image)
            .map_err(|error| {
                SessionArchiveError::Io(format!(
                    "create staging ext4 image {}: {error}",
                    target_image.display()
                ))
            })?;
        file.set_len(image_size_bytes).map_err(|error| {
            let _ = std::fs::remove_file(target_image);
            SessionArchiveError::Io(format!(
                "size staging ext4 image to {image_size_bytes} bytes: {error}"
            ))
        })?;
    }

    let ext_opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        owner_policy.uid, owner_policy.gid
    );
    let args = [
        OsStr::new("-F"),
        OsStr::new("-q"),
        OsStr::new("-d"),
        staged_root.as_os_str(),
        OsStr::new("-E"),
        OsStr::new(&ext_opts),
        OsStr::new("--"),
        target_image.as_os_str(),
    ];
    run_mkfs_bounded(&args, MKFS_TIMEOUT)
}

/// Verify a freshly formatted ext4 image passes both clean superblock geometry checks and `Ext4::load`.
pub(crate) fn verify_materialized_ext4(
    file: &File,
    expected_size_bytes: u64,
) -> Result<(), SessionArchiveError> {
    let actual_len = validate_ext4_superblock_clean(file)?;
    if actual_len != expected_size_bytes {
        return Err(SessionArchiveError::ToolError(format!(
            "mkfs.ext4 size mismatch: expected {expected_size_bytes}, got {actual_len}"
        )));
    }
    let cloned = file
        .try_clone()
        .map_err(|error| SessionArchiveError::Io(format!("clone ext4 image fd: {error}")))?;
    let _ = Ext4::load(Box::new(cloned)).map_err(map_ext4_load_error)?;
    Ok(())
}

fn ext4_abs_path(rel: &Path) -> Result<String, SessionArchiveError> {
    let mut joined = String::from("/");
    for (idx, component) in rel.components().enumerate() {
        let Component::Normal(part) = component else {
            return Err(SessionArchiveError::SessionValidation(
                "invalid relative ext4 path component".into(),
            ));
        };
        let s = part.to_str().ok_or_else(|| {
            SessionArchiveError::SessionValidation("non-UTF-8 ext4 path component".into())
        })?;
        if idx > 0 {
            joined.push('/');
        }
        joined.push_str(s);
    }
    Ok(joined)
}

fn verify_ext4_dir(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    let abs = ext4_abs_path(rel)?;
    match fs.symlink_metadata(abs.as_str()) {
        Ok(meta) if meta.is_dir() => Ok(()),
        Ok(_) => Err(SessionArchiveError::SessionValidation(format!(
            "session ancestor {} is not a directory",
            rel.display()
        ))),
        Err(Ext4Error::NotFound) => Err(SessionArchiveError::SessionValidation(format!(
            "session directory {} not found in ext4 image",
            rel.display()
        ))),
        Err(error) => Err(map_ext4_read_error(error)),
    }
}

fn verify_ext4_ancestors_are_dirs(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    let mut prefix = PathBuf::new();
    let components: Vec<_> = rel.components().collect();
    if components.is_empty() {
        return Err(SessionArchiveError::SessionValidation(
            "empty session path".into(),
        ));
    }
    for component in components.iter().take(components.len().saturating_sub(1)) {
        match component {
            Component::Normal(part) => prefix.push(part),
            _ => {
                return Err(SessionArchiveError::SessionValidation(
                    "invalid component in session path".into(),
                ));
            }
        }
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
    let abs_dir = ext4_abs_path(rel_dir)?;
    let entries = fs.read_dir(abs_dir.as_str()).map_err(map_ext4_read_error)?;
    for entry in entries {
        let entry = entry.map_err(map_ext4_read_error)?;
        let Ok(name) = entry.file_name().as_str() else {
            continue;
        };
        if name == "." || name == ".." {
            continue;
        }
        *remaining = remaining.checked_sub(1).ok_or_else(|| {
            SessionArchiveError::SessionValidation(
                "Codex session directory scan limit exceeded".into(),
            )
        })?;
        if depth == 3 {
            if codex_rollout_thread_id(name).as_deref() == Some(target_thread) {
                if matched.is_some() {
                    return Err(SessionArchiveError::SessionValidation(
                        "ambiguous Codex rollouts for thread in ext4 image".into(),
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

fn ensure_no_pending_ext4_journal(fs: &Ext4, rel: &Path) -> Result<(), SessionArchiveError> {
    let abs = ext4_abs_path(rel)?;
    match fs.symlink_metadata(abs.as_str()) {
        Err(Ext4Error::NotFound) => Ok(()),
        Ok(meta) if !meta.file_type().is_regular_file() => {
            Err(SessionArchiveError::SessionValidation(format!(
                "session path {} must be a regular file",
                rel.display()
            )))
        }
        Ok(meta) if meta.len() != 0 => Err(SessionArchiveError::SessionValidation(format!(
            "pending Antigravity rollback journal {} in ext4 image",
            rel.display()
        ))),
        Ok(_) => Ok(()),
        Err(error) => Err(map_ext4_read_error(error)),
    }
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
                "required session file {} not found in ext4 image",
                rel.display()
            )));
        }
        Err(error) => return Err(map_ext4_read_error(error)),
    };
    if !meta.file_type().is_regular_file() {
        return Err(SessionArchiveError::SessionValidation(format!(
            "session path {} must be a regular file",
            rel.display()
        )));
    }
    if required && meta.len() == 0 {
        return Err(SessionArchiveError::SessionValidation(format!(
            "required session file {} is empty in ext4 image",
            rel.display()
        )));
    }
    if meta.len() > max_extract_bytes {
        return Err(SessionArchiveError::LimitExceeded(format!(
            "ext4 session file {} size ({} bytes) exceeds extraction limit ({max_extract_bytes} bytes)",
            rel.display(),
            meta.len()
        )));
    }

    let dest = dest_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|error| {
            SessionArchiveError::Io(format!(
                "create session extract parent {}: {error}",
                parent.display()
            ))
        })?;
    }
    let mut src = fs.open(abs.as_str()).map_err(map_ext4_read_error)?;
    let mut dst = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&dest)
        .map_err(|error| {
            SessionArchiveError::Io(format!(
                "create extracted session file {}: {error}",
                dest.display()
            ))
        })?;
    let mut buf = vec![0u8; 64 * 1024];
    let mut copied = 0u64;
    loop {
        let n = src.read_bytes(&mut buf).map_err(map_ext4_read_error)?;
        if n == 0 {
            break;
        }
        let chunk = buf
            .get(..n)
            .ok_or_else(|| SessionArchiveError::Io("ext4 read slice".into()))?;
        dst.write_all(chunk).map_err(|error| {
            SessionArchiveError::Io(format!(
                "write extracted session file {}: {error}",
                dest.display()
            ))
        })?;
        copied = copied.saturating_add(n as u64);
    }
    if copied != meta.len() {
        return Err(SessionArchiveError::CorruptExt4(format!(
            "ext4 session file {} size mismatch: expected {} bytes, read {copied}",
            rel.display(),
            meta.len()
        )));
    }
    let mtime = meta.modified();
    let secs = u64::try_from(mtime.seconds()).unwrap_or(0);
    let nanos = mtime.nanoseconds();
    if let Some(modified) = UNIX_EPOCH.checked_add(Duration::new(secs, nanos)) {
        dst.set_modified(modified).map_err(|error| {
            SessionArchiveError::Io(format!(
                "preserve extracted session mtime {}: {error}",
                dest.display()
            ))
        })?;
    }
    Ok(())
}

fn map_ext4_load_error(error: Ext4Error) -> SessionArchiveError {
    match error {
        Ext4Error::Io(io_err) => SessionArchiveError::Io(format!("read ext4 image: {io_err}")),
        other => SessionArchiveError::CorruptExt4(format!("load ext4 image: {other}")),
    }
}

fn map_ext4_read_error(error: Ext4Error) -> SessionArchiveError {
    match error {
        Ext4Error::Io(io_err) => SessionArchiveError::Io(format!("read ext4 image: {io_err}")),
        Ext4Error::NotFound
        | Ext4Error::NotADirectory
        | Ext4Error::IsADirectory
        | Ext4Error::IsASpecialFile => {
            SessionArchiveError::SessionValidation(format!("invalid session path in ext4: {error}"))
        }
        other => SessionArchiveError::CorruptExt4(format!("corrupt ext4 image: {other}")),
    }
}

fn run_mkfs_bounded(args: &[&OsStr], timeout: Duration) -> Result<(), SessionArchiveError> {
    let mut child = Command::new("mkfs.ext4")
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|error| SessionArchiveError::ToolError(format!("spawn mkfs.ext4: {error}")))?;

    let stderr_reader = child.stderr.take().map(|mut err| {
        std::thread::spawn(move || {
            let mut buf = Vec::new();
            let _ = (&mut err).take(MAX_MKFS_STDERR_BYTES).read_to_end(&mut buf);
            let mut drain = [0u8; 4096];
            while matches!(err.read(&mut drain), Ok(n) if n > 0) {}
            String::from_utf8_lossy(&buf).into_owned()
        })
    });

    let deadline = Instant::now() + timeout;
    let mut poll = Duration::from_millis(1);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let stderr = stderr_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                if status.success() {
                    return Ok(());
                }
                return Err(SessionArchiveError::ToolError(format!(
                    "mkfs.ext4 exited with {status}: {}",
                    stderr.trim()
                )));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    if let Some(h) = stderr_reader {
                        let _ = h.join();
                    }
                    return Err(SessionArchiveError::ToolError(format!(
                        "mkfs.ext4 timed out after {}s",
                        timeout.as_secs()
                    )));
                }
                std::thread::sleep(poll);
                poll = (poll * 2).min(Duration::from_millis(10));
            }
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                if let Some(h) = stderr_reader {
                    let _ = h.join();
                }
                return Err(SessionArchiveError::ToolError(format!(
                    "wait for mkfs.ext4: {error}"
                )));
            }
        }
    }
}

fn ensure_staged_tree_ownership(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<(), SessionArchiveError> {
    let current = HomeOwnerPolicy::current_process();
    if current == owner_policy {
        return Ok(());
    }
    if !nix::unistd::geteuid().is_root() {
        return Err(SessionArchiveError::InvalidInput(format!(
            "cannot chown staged session tree from {}:{} to {}:{} without root",
            current.uid, current.gid, owner_policy.uid, owner_policy.gid
        )));
    }
    let root = Dir::open(staged_root)
        .map_err(|error| SessionArchiveError::Io(format!("open staged root for chown: {error}")))?;
    let uid = Some(Uid::from_raw(owner_policy.uid));
    let gid = Some(Gid::from_raw(owner_policy.gid));
    rustix::fs::fchown(root.as_file(), uid, gid)
        .map_err(|error| SessionArchiveError::Io(format!("chown staged root: {error}")))?;
    chown_dir_recursive(&root, uid, gid, 0)
}

fn chown_dir_recursive(
    dir: &Dir,
    uid: Option<Uid>,
    gid: Option<Gid>,
    depth: usize,
) -> Result<(), SessionArchiveError> {
    if depth > 32 {
        return Err(SessionArchiveError::Io(
            "staged session tree exceeds maximum depth during chown".into(),
        ));
    }
    for entry in dir
        .read_dir()
        .map_err(|error| SessionArchiveError::Io(format!("read staged dir for chown: {error}")))?
    {
        let entry =
            entry.map_err(|error| SessionArchiveError::Io(format!("staged dir entry: {error}")))?;
        let name = entry.file_name();
        let name_cstr = CString::new(name.as_bytes())
            .map_err(|_| SessionArchiveError::Io("staged filename contains NUL".into()))?;
        rustix::fs::chownat(
            dir.as_file(),
            name_cstr.as_c_str(),
            uid,
            gid,
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .map_err(|error| SessionArchiveError::Io(format!("chown staged entry: {error}")))?;

        match dir.open_child_dir(&name) {
            Ok(child) => chown_dir_recursive(&child, uid, gid, depth + 1)?,
            Err(error) if matches!(error.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP)) => {}
            Err(error) => {
                return Err(SessionArchiveError::Io(format!(
                    "open staged child dir for chown: {error}"
                )));
            }
        }
    }
    Ok(())
}

fn read_exact_at(
    file: &File,
    mut buf: &mut [u8],
    mut offset: u64,
) -> Result<(), SessionArchiveError> {
    while !buf.is_empty() {
        let n = file.read_at(buf, offset).map_err(|error| {
            SessionArchiveError::CorruptExt4(format!("read ext4 superblock at {offset}: {error}"))
        })?;
        if n == 0 {
            return Err(SessionArchiveError::CorruptExt4(
                "unexpected EOF reading ext4 superblock".into(),
            ));
        }
        offset += n as u64;
        buf = buf
            .get_mut(n..)
            .ok_or_else(|| SessionArchiveError::Io("read_exact_at advance".into()))?;
    }
    Ok(())
}

fn le_u16(buf: &[u8], offset: usize) -> Result<u16, SessionArchiveError> {
    let bytes: [u8; 2] = buf
        .get(offset..offset + 2)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| SessionArchiveError::CorruptExt4("truncated u16 in superblock".into()))?;
    Ok(u16::from_le_bytes(bytes))
}

fn le_u32(buf: &[u8], offset: usize) -> Result<u32, SessionArchiveError> {
    let bytes: [u8; 4] = buf
        .get(offset..offset + 4)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| SessionArchiveError::CorruptExt4("truncated u32 in superblock".into()))?;
    Ok(u32::from_le_bytes(bytes))
}
