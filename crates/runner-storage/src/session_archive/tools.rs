//! Offline ext4 superblock validation and bounded `e2fsprogs` (`debugfs`, `mkfs.ext4`) wrappers.

use std::ffi::{CString, OsStr};
use std::fs::{File, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{FileExt, OpenOptionsExt, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR,
    CANONICAL_PI_SESSION_DIR, CANONICAL_WORKING_DIR,
};
use guest_contracts::codex_thread_id::CodexThreadId;
use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::codex_rollout_thread_id;
use guest_contracts::session_source::{SessionSource, pi_session_file_name};
use rustix::fs::{AtFlags, Gid, Uid};

use super::SessionArchiveError;
use super::format::HomeOwnerPolicy;

const SUPERBLOCK_OFFSET: u64 = 1024;
const SUPERBLOCK_LEN: usize = 1024;
const EXT4_SUPER_MAGIC: u16 = 0xEF53;
const EXT4_ERROR_FS: u16 = 0x0002;
const INCOMPAT_RECOVER: u32 = 0x0004;
const INCOMPAT_64BIT: u32 = 0x0080;
const RO_COMPAT_METADATA_CSUM: u32 = 0x0400;

const TOOL_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_TOOL_OUTPUT_BYTES: u64 = 512 * 1024;
const MAX_TOOL_STDERR_BYTES: u64 = 16 * 1024;
const MAX_CODEX_SCAN_ENTRIES: usize = 16_384;

pub(crate) const ANTIGRAVITY_CONVERSATIONS_REL: &str = ".gemini/antigravity-cli/conversations";

pub(crate) fn canonical_home_relative(path: &str) -> Result<&Path, SessionArchiveError> {
    Path::new(path)
        .strip_prefix(CANONICAL_GUEST_HOME_DIR)
        .map_err(|_| SessionArchiveError::Internal(format!("non-home canonical path: {path}")))
}

pub(crate) fn validate_absolute_dir_arg(
    path: &Path,
    label: &str,
) -> Result<(), SessionArchiveError> {
    if !path.is_absolute()
        || !path
            .components()
            .all(|c| matches!(c, Component::RootDir | Component::Normal(_)))
    {
        return Err(SessionArchiveError::InvalidInput(format!(
            "{label} must be an absolute normalized directory path"
        )));
    }
    Ok(())
}

/// Validate the 1 KiB ext4 superblock on an inactive image without parsing the filesystem tree.
///
/// Returns the logical image byte length after verifying regular-file type, ext4 magic,
/// block geometry, clean error/recovery flags, and Castagnoli CRC32C checksum (when enabled).
pub(crate) fn validate_ext4_superblock(file: &File) -> Result<u64, SessionArchiveError> {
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

    let s_state = le_u16(&sb, 0x3A)?;
    if s_state & EXT4_ERROR_FS != 0 {
        return Err(SessionArchiveError::CorruptExt4(
            "ext4 superblock marks filesystem with errors (EXT4_ERROR_FS)".into(),
        ));
    }

    let feature_incompat = le_u32(&sb, 0x60)?;
    let feature_ro_compat = le_u32(&sb, 0x64)?;
    if feature_incompat & INCOMPAT_RECOVER != 0 {
        return Err(SessionArchiveError::DirtyExt4Journal(
            "ext4 superblock has INCOMPAT_RECOVER set (needs journal recovery)".into(),
        ));
    }

    if feature_ro_compat & RO_COMPAT_METADATA_CSUM != 0 {
        let stored = le_u32(&sb, 0x3FC)?;
        let prefix = sb
            .get(..0x3FC)
            .ok_or_else(|| SessionArchiveError::Internal("superblock checksum slice".into()))?;
        let computed = crc32c_raw(0xFFFF_FFFF, prefix);
        if stored != computed {
            return Err(SessionArchiveError::CorruptExt4(
                "ext4 superblock CRC32C checksum mismatch".into(),
            ));
        }
    }

    let blocks_count_lo = le_u32(&sb, 0x04)?;
    let blocks_count_hi = if feature_incompat & INCOMPAT_64BIT != 0 {
        le_u32(&sb, 0x150)?
    } else {
        0
    };
    let total_blocks = u64::from(blocks_count_lo) | (u64::from(blocks_count_hi) << 32);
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

/// Seed the same public initial shell defaults and empty `workspace` directory that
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
    let out = run_tool_bounded("mkfs.ext4", &args, false, TOOL_TIMEOUT)?;
    if !out.success {
        return Err(SessionArchiveError::ToolError(format!(
            "mkfs.ext4 exited with {}: {}",
            out.status_desc,
            out.stderr.trim()
        )));
    }
    Ok(())
}

/// Extract only the selected canonical Session file (plus optional Antigravity `-wal`/`-journal`)
/// from an inactive ext4 image into `dest_root` using strictly read-only `debugfs`.
pub(crate) fn extract_selected_session_from_ext4(
    ext4_img: &Path,
    selected: &SessionSource,
    dest_root: &Path,
) -> Result<(), SessionArchiveError> {
    match selected {
        SessionSource::ClaudeCode(id) => {
            if !guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id(id) {
                return Err(SessionArchiveError::SessionValidation(
                    "invalid Claude session ID".into(),
                ));
            }
            let rel = canonical_home_relative(CANONICAL_CLAUDE_CONFIG_DIR)?
                .join("projects")
                .join(CANONICAL_WORKING_DIR.replace('/', "-"))
                .join(format!("{id}.jsonl"));
            dump_verified_ext4_session_file(ext4_img, &rel, dest_root, true)?;
        }
        SessionSource::Pi { file, .. } => {
            let leaf = pi_session_file_name(file).ok_or_else(|| {
                SessionArchiveError::SessionValidation("invalid Pi session filename".into())
            })?;
            let rel = canonical_home_relative(CANONICAL_PI_SESSION_DIR)?.join(leaf);
            dump_verified_ext4_session_file(ext4_img, &rel, dest_root, true)?;
        }
        SessionSource::Antigravity(id) => {
            if !uuid::Uuid::try_parse(id).is_ok_and(|parsed| parsed.to_string() == *id) {
                return Err(SessionArchiveError::SessionValidation(
                    "invalid Antigravity conversation UUID".into(),
                ));
            }
            let rel = PathBuf::from(ANTIGRAVITY_CONVERSATIONS_REL).join(format!("{id}.db"));
            verify_ext4_ancestors_are_dirs(ext4_img, &rel)?;
            dump_verified_ext4_session_file_checked_ancestors(ext4_img, &rel, dest_root, true)?;
            for suffix in ["-wal", "-journal"] {
                let sidecar =
                    PathBuf::from(ANTIGRAVITY_CONVERSATIONS_REL).join(format!("{id}.db{suffix}"));
                dump_verified_ext4_session_file_checked_ancestors(
                    ext4_img, &sidecar, dest_root, false,
                )?;
            }
        }
        SessionSource::Codex(id) => {
            let target_id = CodexThreadId::parse(id)
                .ok_or_else(|| {
                    SessionArchiveError::SessionValidation("invalid Codex thread ID".into())
                })?
                .into_string();
            let codex_sessions_rel =
                canonical_home_relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions");
            verify_ext4_ancestors_are_dirs(ext4_img, &codex_sessions_rel)?;
            if debugfs_stat(ext4_img, &codex_sessions_rel)? != Some(DebugfsEntryKind::Dir) {
                return Err(SessionArchiveError::SessionValidation(
                    "missing Codex sessions directory in ext4 image".into(),
                ));
            }
            let mut matched = Vec::new();
            let mut remaining = MAX_CODEX_SCAN_ENTRIES;
            scan_debugfs_codex_rollouts(
                ext4_img,
                &codex_sessions_rel,
                0,
                &target_id,
                &mut remaining,
                &mut matched,
            )?;
            let Some(rel) = matched.pop() else {
                return Err(SessionArchiveError::SessionValidation(
                    "selected Codex rollout not found in ext4 image".into(),
                ));
            };
            dump_verified_ext4_session_file(ext4_img, &rel, dest_root, true)?;
        }
    }
    Ok(())
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum DebugfsEntryKind {
    Dir,
    SingleLinkRegular(u64),
    Other,
}

fn scan_debugfs_codex_rollouts(
    ext4_img: &Path,
    rel_dir: &Path,
    depth: usize,
    target_thread: &str,
    remaining: &mut usize,
    out: &mut Vec<PathBuf>,
) -> Result<(), SessionArchiveError> {
    let entries = debugfs_ls_dir(ext4_img, rel_dir)?;
    for (name, is_dir) in entries {
        *remaining = remaining.checked_sub(1).ok_or_else(|| {
            SessionArchiveError::SessionValidation(
                "Codex session directory scan limit exceeded".into(),
            )
        })?;
        if depth == 3 {
            if codex_rollout_thread_id(&name).as_deref() == Some(target_thread) {
                if !out.is_empty() {
                    return Err(SessionArchiveError::SessionValidation(
                        "ambiguous Codex rollouts for thread in ext4 image".into(),
                    ));
                }
                out.push(rel_dir.join(&name));
            }
            continue;
        }
        let valid_part = match depth {
            0 => name.len() == 4,
            1 => name.len() == 2 && ("01"..="12").contains(&name.as_str()),
            _ => name.len() == 2 && ("01"..="31").contains(&name.as_str()),
        } && name.bytes().all(|b| b.is_ascii_digit());
        if !valid_part {
            continue;
        }
        if !is_dir {
            return Err(SessionArchiveError::SessionValidation(format!(
                "non-directory component inside Codex sessions tree at {}",
                rel_dir.join(&name).display()
            )));
        }
        scan_debugfs_codex_rollouts(
            ext4_img,
            &rel_dir.join(&name),
            depth + 1,
            target_thread,
            remaining,
            out,
        )?;
    }
    Ok(())
}

fn dump_verified_ext4_session_file(
    ext4_img: &Path,
    rel: &Path,
    dest_root: &Path,
    required: bool,
) -> Result<(), SessionArchiveError> {
    verify_ext4_ancestors_are_dirs(ext4_img, rel)?;
    dump_verified_ext4_session_file_checked_ancestors(ext4_img, rel, dest_root, required)
}

fn dump_verified_ext4_session_file_checked_ancestors(
    ext4_img: &Path,
    rel: &Path,
    dest_root: &Path,
    required: bool,
) -> Result<(), SessionArchiveError> {
    let expected_size = match debugfs_stat(ext4_img, rel)? {
        None if !required => return Ok(()),
        None => {
            return Err(SessionArchiveError::SessionValidation(format!(
                "required session file {} not found in ext4 image",
                rel.display()
            )));
        }
        Some(DebugfsEntryKind::SingleLinkRegular(size)) => size,
        Some(DebugfsEntryKind::Dir | DebugfsEntryKind::Other) => {
            return Err(SessionArchiveError::SessionValidation(format!(
                "session path {} must be a single-link regular file",
                rel.display()
            )));
        }
    };

    let dest = dest_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|error| {
            SessionArchiveError::Io(format!(
                "create session extract parent {}: {error}",
                parent.display()
            ))
        })?;
    }
    let fs_path = debugfs_quoted_ext4_path(rel)?;
    let dst_path = debugfs_quoted_host_path(&dest)?;
    let cmd = format!("dump -p {fs_path} {dst_path}");
    let out = run_tool_bounded(
        "debugfs",
        &[
            OsStr::new("-R"),
            OsStr::new(&cmd),
            OsStr::new("--"),
            ext4_img.as_os_str(),
        ],
        false,
        TOOL_TIMEOUT,
    )?;
    if !out.success {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs dump failed ({}): {}",
            out.status_desc,
            out.stderr.trim()
        )));
    }
    if let Some(err_line) = first_debugfs_error_line(&out.stderr) {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs dump failed: {err_line}"
        )));
    }
    let dest_meta = std::fs::symlink_metadata(&dest).map_err(|error| {
        SessionArchiveError::SessionValidation(format!(
            "debugfs dump did not materialize {}: {error}",
            rel.display()
        ))
    })?;
    if !dest_meta.file_type().is_file() {
        return Err(SessionArchiveError::SessionValidation(format!(
            "debugfs dump did not materialize regular file {}",
            rel.display()
        )));
    }
    if dest_meta.len() != expected_size {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs dump size mismatch for {}: expected {expected_size} bytes, got {}",
            rel.display(),
            dest_meta.len()
        )));
    }
    std::fs::set_permissions(&dest, std::fs::Permissions::from_mode(0o600)).map_err(|error| {
        SessionArchiveError::Io(format!(
            "restrict extracted session file permissions {}: {error}",
            dest.display()
        ))
    })?;
    Ok(())
}

fn verify_ext4_ancestors_are_dirs(ext4_img: &Path, rel: &Path) -> Result<(), SessionArchiveError> {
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
        match debugfs_stat(ext4_img, &prefix)? {
            Some(DebugfsEntryKind::Dir) => {}
            Some(_) => {
                return Err(SessionArchiveError::SessionValidation(format!(
                    "session ancestor {} is not a directory",
                    prefix.display()
                )));
            }
            None => {
                return Err(SessionArchiveError::SessionValidation(format!(
                    "session ancestor {} not found in ext4 image",
                    prefix.display()
                )));
            }
        }
    }
    Ok(())
}

fn debugfs_stat(
    ext4_img: &Path,
    rel: &Path,
) -> Result<Option<DebugfsEntryKind>, SessionArchiveError> {
    let fs_path = debugfs_quoted_ext4_path(rel)?;
    let cmd = format!("stat {fs_path}");
    let out = run_tool_bounded(
        "debugfs",
        &[
            OsStr::new("-R"),
            OsStr::new(&cmd),
            OsStr::new("--"),
            ext4_img.as_os_str(),
        ],
        true,
        TOOL_TIMEOUT,
    )?;
    if !out.success {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs stat failed ({}): {}",
            out.status_desc,
            out.stderr.trim()
        )));
    }
    let stderr_err = first_debugfs_error_line(&out.stderr);
    if out.stdout.trim().is_empty() {
        if let Some(err_line) = stderr_err {
            if is_debugfs_not_found_error(err_line) {
                return Ok(None);
            }
            return Err(SessionArchiveError::ToolError(format!(
                "debugfs stat failed: {err_line}"
            )));
        }
        return Err(SessionArchiveError::ToolError(
            "debugfs stat produced neither inode details nor a File not found diagnostic".into(),
        ));
    }
    if let Some(err_line) = stderr_err {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs stat reported error: {err_line}"
        )));
    }

    // Parse only the fixed column-0 inode header prefix before guest-controlled sections
    // (`Extended attributes:`, `Fast link dest:`) or extent listings (`EXTENTS:`, `BLOCKS:`),
    // so guest-set `user.*` xattrs can never spoof `Type:`, `Size:`, or `Links:` and large
    // fragmented extent tables truncated after `MAX_TOOL_OUTPUT_BYTES` remain supported.
    let mut is_dir = false;
    let mut is_regular = false;
    let mut links: Option<u64> = None;
    let mut size: Option<u64> = None;
    for line in out.stdout.lines() {
        if line == "Extended attributes:"
            || line == "EXTENTS:"
            || line == "BLOCKS:"
            || line.starts_with("Fast link dest:")
        {
            break;
        }
        if !is_dir && !is_regular && line.starts_with("Inode:") {
            if let Some(rest) = line.split("Type:").nth(1) {
                let ty = rest.split_whitespace().next().unwrap_or("");
                match ty {
                    "directory" => is_dir = true,
                    "regular" => is_regular = true,
                    _ => return Ok(Some(DebugfsEntryKind::Other)),
                }
            }
        } else if size.is_none() && line.starts_with("User:") {
            if let Some(rest) = line.split("Size:").nth(1) {
                let raw = rest.split_whitespace().next().unwrap_or("");
                size = raw.parse::<u64>().ok();
            }
        } else if links.is_none()
            && line.starts_with("Links:")
            && let Some(rest) = line.split("Links:").nth(1)
        {
            let count = rest.split_whitespace().next().unwrap_or("");
            links = count.parse::<u64>().ok();
        }
    }
    if is_dir {
        Ok(Some(DebugfsEntryKind::Dir))
    } else if is_regular && links == Some(1) {
        let byte_len = size.ok_or_else(|| {
            SessionArchiveError::ToolError(
                "debugfs stat output missing regular file Size field".into(),
            )
        })?;
        Ok(Some(DebugfsEntryKind::SingleLinkRegular(byte_len)))
    } else if is_regular {
        Ok(Some(DebugfsEntryKind::Other))
    } else {
        Err(SessionArchiveError::ToolError(
            "unrecognized debugfs stat output".into(),
        ))
    }
}

fn debugfs_ls_dir(ext4_img: &Path, rel: &Path) -> Result<Vec<(String, bool)>, SessionArchiveError> {
    let fs_path = debugfs_quoted_ext4_path(rel)?;
    let cmd = format!("ls -p {fs_path}");
    let out = run_tool_bounded(
        "debugfs",
        &[
            OsStr::new("-R"),
            OsStr::new(&cmd),
            OsStr::new("--"),
            ext4_img.as_os_str(),
        ],
        true,
        TOOL_TIMEOUT,
    )?;
    if !out.success {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs ls failed ({}): {}",
            out.status_desc,
            out.stderr.trim()
        )));
    }
    if out.stdout_truncated {
        return Err(SessionArchiveError::LimitExceeded(
            "debugfs directory listing exceeded safety output limit".into(),
        ));
    }
    if let Some(err_line) = first_debugfs_error_line(&out.stderr) {
        return Err(SessionArchiveError::ToolError(format!(
            "debugfs ls failed: {err_line}"
        )));
    }

    let mut result = Vec::new();
    for line in out.stdout.lines() {
        let trimmed = line.trim();
        if !trimmed.starts_with('/') {
            continue;
        }
        let parts: Vec<&str> = trimmed.split('/').collect();
        let [_, ino, mode_oct, _, _, name, ..] = parts.as_slice() else {
            continue;
        };
        if ino.is_empty() || *ino == "0" {
            continue;
        }
        let mode = u32::from_str_radix(mode_oct, 8).unwrap_or(0);
        if name.is_empty() || *name == "." || *name == ".." {
            continue;
        }
        let is_dir = (mode & 0o170000) == 0o040000;
        result.push(((*name).to_owned(), is_dir));
    }
    Ok(result)
}

fn first_debugfs_error_line(stderr: &str) -> Option<&str> {
    stderr
        .lines()
        .map(str::trim)
        .find(|line| !line.is_empty() && !line.starts_with("debugfs "))
}

fn is_debugfs_not_found_error(line: &str) -> bool {
    line.contains("File not found by ext2_lookup")
}

fn debugfs_quoted_ext4_path(rel: &Path) -> Result<String, SessionArchiveError> {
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
        validate_debugfs_safe_str(s)?;
        if idx > 0 {
            joined.push('/');
        }
        joined.push_str(s);
    }
    Ok(format!("\"{joined}\""))
}

fn debugfs_quoted_host_path(path: &Path) -> Result<String, SessionArchiveError> {
    let s = path
        .to_str()
        .ok_or_else(|| SessionArchiveError::Io("non-UTF-8 host staging path".into()))?;
    validate_debugfs_safe_str(s)?;
    Ok(format!("\"{s}\""))
}

fn validate_debugfs_safe_str(s: &str) -> Result<(), SessionArchiveError> {
    if s.is_empty()
        || s.bytes()
            .any(|b| b == b'"' || b == b'\\' || b == b'\n' || b == b'\r' || b == 0)
    {
        return Err(SessionArchiveError::SessionValidation(
            "unsafe character in debugfs path".into(),
        ));
    }
    Ok(())
}

struct ToolOutput {
    success: bool,
    status_desc: String,
    stdout: String,
    stdout_truncated: bool,
    stderr: String,
}

fn read_bounded_stream<R: Read>(mut reader: R, cap: u64) -> (String, bool) {
    let mut buf = Vec::new();
    let _ = (&mut reader).take(cap).read_to_end(&mut buf);
    let mut extra = [0u8; 4096];
    let mut truncated = false;
    while let Ok(n) = reader.read(&mut extra) {
        if n == 0 {
            break;
        }
        truncated = true;
    }
    (String::from_utf8_lossy(&buf).into_owned(), truncated)
}

fn run_tool_bounded(
    program: &str,
    args: &[&OsStr],
    capture_stdout: bool,
    timeout: Duration,
) -> Result<ToolOutput, SessionArchiveError> {
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(if capture_stdout {
            Stdio::piped()
        } else {
            Stdio::null()
        })
        .stderr(Stdio::piped());

    let mut child = cmd
        .spawn()
        .map_err(|error| SessionArchiveError::ToolError(format!("spawn {program}: {error}")))?;

    let stdout_reader = child
        .stdout
        .take()
        .map(|out| std::thread::spawn(move || read_bounded_stream(out, MAX_TOOL_OUTPUT_BYTES)));
    let stderr_reader = child
        .stderr
        .take()
        .map(|err| std::thread::spawn(move || read_bounded_stream(err, MAX_TOOL_STDERR_BYTES)));

    let deadline = Instant::now() + timeout;
    let mut poll_sleep = Duration::from_millis(1);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let (stdout, stdout_truncated) = stdout_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                let (stderr, _) = stderr_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                return Ok(ToolOutput {
                    success: status.success(),
                    status_desc: status.to_string(),
                    stdout,
                    stdout_truncated,
                    stderr,
                });
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    if let Some(h) = stdout_reader {
                        let _ = h.join();
                    }
                    if let Some(h) = stderr_reader {
                        let _ = h.join();
                    }
                    return Err(SessionArchiveError::ToolError(format!(
                        "{program} timed out after {}s",
                        timeout.as_secs()
                    )));
                }
                std::thread::sleep(poll_sleep);
                poll_sleep = (poll_sleep * 2).min(Duration::from_millis(10));
            }
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                if let Some(h) = stdout_reader {
                    let _ = h.join();
                }
                if let Some(h) = stderr_reader {
                    let _ = h.join();
                }
                return Err(SessionArchiveError::ToolError(format!(
                    "wait for {program}: {error}"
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
        return Err(SessionArchiveError::Internal(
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
            .map_err(|_| SessionArchiveError::Internal("staged filename contains NUL".into()))?;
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
            .ok_or_else(|| SessionArchiveError::Internal("read_exact_at advance".into()))?;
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

/// Raw Castagnoli CRC32C without final XOR (matching Linux `ext4_chksum`).
fn crc32c_raw(mut crc: u32, data: &[u8]) -> u32 {
    for &byte in data {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ 0x82F6_3B78;
            } else {
                crc >>= 1;
            }
        }
    }
    crc
}
