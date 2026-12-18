//! Offline ext4 superblock validation and bounded `e2fsprogs` (`e2image`, `debugfs`, `mkfs.ext4`) wrappers.

use std::ffi::{CString, OsStr};
use std::fs::{File, OpenOptions};
use std::io::{self, Read};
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
use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::codex_rollout_thread_id;
use guest_contracts::session_source::{SessionSource, pi_session_file_name};
use rustix::fs::{AtFlags, Gid, Uid};

use super::HomeArchiveError;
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

const ANTIGRAVITY_CONVERSATIONS_REL: &str = ".gemini/antigravity-cli/conversations";

fn canonical_home_relative(path: &str) -> Result<&Path, HomeArchiveError> {
    Path::new(path)
        .strip_prefix(CANONICAL_GUEST_HOME_DIR)
        .map_err(|_| HomeArchiveError::Internal(format!("non-home canonical path: {path}")))
}

/// Validate the 1 KiB ext4 superblock on an inactive image without parsing the filesystem tree.
///
/// Returns the logical image byte length after verifying regular-file type, ext4 magic,
/// block geometry, clean error/recovery flags, and Castagnoli CRC32C checksum (when enabled).
pub(crate) fn validate_ext4_superblock(file: &File) -> Result<u64, HomeArchiveError> {
    let meta = file
        .metadata()
        .map_err(|error| HomeArchiveError::Io(format!("stat ext4 image: {error}")))?;
    if !meta.is_file() {
        return Err(HomeArchiveError::CorruptExt4(
            "ext4 source is not a regular file".into(),
        ));
    }
    let image_len = meta.len();
    if image_len < SUPERBLOCK_OFFSET + SUPERBLOCK_LEN as u64 || !image_len.is_multiple_of(4096) {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "invalid ext4 image length {image_len}"
        )));
    }

    let mut sb = [0u8; SUPERBLOCK_LEN];
    read_exact_at(file, &mut sb, SUPERBLOCK_OFFSET)?;

    let magic = le_u16(&sb, 0x38)?;
    if magic != EXT4_SUPER_MAGIC {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "invalid ext4 superblock magic {magic:#06x}"
        )));
    }

    let log_block_size = le_u32(&sb, 0x18)?;
    if log_block_size > 6 {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "unsupported ext4 log block size {log_block_size}"
        )));
    }
    let block_size = 1024u64 << log_block_size;

    let s_state = le_u16(&sb, 0x3A)?;
    if s_state & EXT4_ERROR_FS != 0 {
        return Err(HomeArchiveError::CorruptExt4(
            "ext4 superblock marks filesystem with errors (EXT4_ERROR_FS)".into(),
        ));
    }

    let feature_incompat = le_u32(&sb, 0x60)?;
    let feature_ro_compat = le_u32(&sb, 0x64)?;
    if feature_incompat & INCOMPAT_RECOVER != 0 {
        return Err(HomeArchiveError::DirtyExt4Journal(
            "ext4 superblock has INCOMPAT_RECOVER set (needs journal recovery)".into(),
        ));
    }

    if feature_ro_compat & RO_COMPAT_METADATA_CSUM != 0 {
        let stored = le_u32(&sb, 0x3FC)?;
        let prefix = sb
            .get(..0x3FC)
            .ok_or_else(|| HomeArchiveError::Internal("superblock checksum slice".into()))?;
        let computed = crc32c_raw(0xFFFF_FFFF, prefix);
        if stored != computed {
            return Err(HomeArchiveError::CorruptExt4(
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
        .ok_or_else(|| HomeArchiveError::CorruptExt4("ext4 block count overflow".into()))?;
    if total_blocks == 0 || expected_fs_bytes != image_len {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "ext4 superblock geometry ({expected_fs_bytes} bytes) does not match backing image length ({image_len} bytes)"
        )));
    }

    Ok(image_len)
}

/// Compact an inactive ext4 image via unprivileged read-only `e2image -ra`.
///
/// Only blocks marked allocated in the ext4 block bitmap are copied; deleted and
/// unallocated blocks become sparse zero holes in `dst_img`.
pub(crate) fn run_e2image_compact(src_img: &Path, dst_img: &Path) -> Result<(), HomeArchiveError> {
    let args = [OsStr::new("-ra"), src_img.as_os_str(), dst_img.as_os_str()];
    let out = run_tool_bounded("e2image", &args, false, TOOL_TIMEOUT)?;
    if !out.success {
        return Err(HomeArchiveError::ToolError(format!(
            "e2image -ra failed ({}): {}",
            out.status_desc,
            out.stderr.trim()
        )));
    }
    Ok(())
}

/// Format a clean sparse ext4 Home image from `staged_root` using unprivileged `mkfs.ext4 -d`.
pub(crate) fn run_mkfs_ext4(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
    target_image: &Path,
    image_size_bytes: u64,
) -> Result<(), HomeArchiveError> {
    if image_size_bytes == 0 || !image_size_bytes.is_multiple_of(4096) {
        return Err(HomeArchiveError::InvalidInput(format!(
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
                HomeArchiveError::Io(format!(
                    "create staging ext4 image {}: {error}",
                    target_image.display()
                ))
            })?;
        file.set_len(image_size_bytes).map_err(|error| {
            let _ = std::fs::remove_file(target_image);
            HomeArchiveError::Io(format!(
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
        target_image.as_os_str(),
    ];
    let out = run_tool_bounded("mkfs.ext4", &args, false, TOOL_TIMEOUT)?;
    if !out.success {
        return Err(HomeArchiveError::ToolError(format!(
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
) -> Result<(), HomeArchiveError> {
    match selected {
        SessionSource::ClaudeCode(id) => {
            if !guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id(id) {
                return Err(HomeArchiveError::SessionValidation(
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
                HomeArchiveError::SessionValidation("invalid Pi session filename".into())
            })?;
            let rel = canonical_home_relative(CANONICAL_PI_SESSION_DIR)?.join(leaf);
            dump_verified_ext4_session_file(ext4_img, &rel, dest_root, true)?;
        }
        SessionSource::Antigravity(id) => {
            if !uuid::Uuid::try_parse(id).is_ok_and(|parsed| parsed.to_string() == *id) {
                return Err(HomeArchiveError::SessionValidation(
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
                    HomeArchiveError::SessionValidation("invalid Codex thread ID".into())
                })?
                .into_string();
            let codex_sessions_rel =
                canonical_home_relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions");
            verify_ext4_ancestors_are_dirs(ext4_img, &codex_sessions_rel)?;
            if debugfs_stat(ext4_img, &codex_sessions_rel)? != Some(DebugfsEntryKind::Dir) {
                return Err(HomeArchiveError::SessionValidation(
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
                return Err(HomeArchiveError::SessionValidation(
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
    SingleLinkRegular,
    Other,
}

fn scan_debugfs_codex_rollouts(
    ext4_img: &Path,
    rel_dir: &Path,
    depth: usize,
    target_thread: &str,
    remaining: &mut usize,
    out: &mut Vec<PathBuf>,
) -> Result<(), HomeArchiveError> {
    let entries = debugfs_ls_dir(ext4_img, rel_dir)?;
    for (name, is_dir) in entries {
        *remaining = remaining.checked_sub(1).ok_or_else(|| {
            HomeArchiveError::SessionValidation(
                "Codex session directory scan limit exceeded".into(),
            )
        })?;
        if depth == 3 {
            if codex_rollout_thread_id(&name).as_deref() == Some(target_thread) {
                if !out.is_empty() {
                    return Err(HomeArchiveError::SessionValidation(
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
            return Err(HomeArchiveError::SessionValidation(format!(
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
) -> Result<(), HomeArchiveError> {
    verify_ext4_ancestors_are_dirs(ext4_img, rel)?;
    dump_verified_ext4_session_file_checked_ancestors(ext4_img, rel, dest_root, required)
}

fn dump_verified_ext4_session_file_checked_ancestors(
    ext4_img: &Path,
    rel: &Path,
    dest_root: &Path,
    required: bool,
) -> Result<(), HomeArchiveError> {
    match debugfs_stat(ext4_img, rel)? {
        None if !required => return Ok(()),
        None => {
            return Err(HomeArchiveError::SessionValidation(format!(
                "required session file {} not found in ext4 image",
                rel.display()
            )));
        }
        Some(DebugfsEntryKind::SingleLinkRegular) => {}
        Some(DebugfsEntryKind::Dir | DebugfsEntryKind::Other) => {
            return Err(HomeArchiveError::SessionValidation(format!(
                "session path {} must be a single-link regular file",
                rel.display()
            )));
        }
    }

    let dest = dest_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|error| {
            HomeArchiveError::Io(format!(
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
        &[OsStr::new("-R"), OsStr::new(&cmd), ext4_img.as_os_str()],
        false,
        TOOL_TIMEOUT,
    )?;
    let err_lines = debugfs_non_banner_stderr(&out.stderr);
    if !out.success || !err_lines.is_empty() || !dest.is_file() {
        return Err(HomeArchiveError::SessionValidation(format!(
            "debugfs dump {} failed: {}",
            rel.display(),
            err_lines.join("; ")
        )));
    }
    // `dump -p` preserves source mtime; ensure owner read/write mode without altering mtime.
    std::fs::set_permissions(&dest, std::fs::Permissions::from_mode(0o600)).map_err(|error| {
        HomeArchiveError::Io(format!(
            "set permissions on extracted session file {}: {error}",
            dest.display()
        ))
    })?;
    Ok(())
}

fn verify_ext4_ancestors_are_dirs(ext4_img: &Path, rel: &Path) -> Result<(), HomeArchiveError> {
    let Some(parent) = rel.parent() else {
        return Ok(());
    };
    let mut prefix = PathBuf::new();
    for component in parent.components() {
        let Component::Normal(part) = component else {
            return Err(HomeArchiveError::SessionValidation(
                "non-normal session path component".into(),
            ));
        };
        prefix.push(part);
        if debugfs_stat(ext4_img, &prefix)? != Some(DebugfsEntryKind::Dir) {
            return Err(HomeArchiveError::SessionValidation(format!(
                "session ancestor {} is missing or not a directory",
                prefix.display()
            )));
        }
    }
    Ok(())
}

fn debugfs_non_banner_stderr(stderr: &str) -> Vec<&str> {
    stderr
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with("debugfs "))
        .collect()
}

fn debugfs_stat(ext4_img: &Path, rel: &Path) -> Result<Option<DebugfsEntryKind>, HomeArchiveError> {
    let fs_path = debugfs_quoted_ext4_path(rel)?;
    let cmd = format!("stat {fs_path}");
    let out = run_tool_bounded(
        "debugfs",
        &[OsStr::new("-R"), OsStr::new(&cmd), ext4_img.as_os_str()],
        true,
        TOOL_TIMEOUT,
    )?;
    if !out.success {
        return Err(HomeArchiveError::ToolError(format!(
            "debugfs stat {} failed ({}): {}",
            rel.display(),
            out.status_desc,
            out.stderr.trim()
        )));
    }
    if out.stdout_truncated {
        return Err(HomeArchiveError::LimitExceeded(format!(
            "debugfs stat {} output exceeded limit",
            rel.display()
        )));
    }
    let err_lines = debugfs_non_banner_stderr(&out.stderr);
    if out.stdout.trim().is_empty() {
        if err_lines.len() == 1
            && err_lines
                .first()
                .is_some_and(|line| line.contains("File not found by ext2_lookup"))
        {
            return Ok(None);
        }
        return Err(HomeArchiveError::CorruptExt4(format!(
            "debugfs stat {} failed: {}",
            rel.display(),
            err_lines.join("; ")
        )));
    }
    if !err_lines.is_empty() {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "debugfs stat {} reported ext4 error: {}",
            rel.display(),
            err_lines.join("; ")
        )));
    }
    let first_line = out.stdout.lines().next().ok_or_else(|| {
        HomeArchiveError::CorruptExt4(format!(
            "debugfs stat {} returned empty output",
            rel.display()
        ))
    })?;
    if !first_line.starts_with("Inode:") {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "unexpected debugfs stat output for {}: {first_line}",
            rel.display()
        )));
    }
    if first_line.contains("Type: directory") {
        return Ok(Some(DebugfsEntryKind::Dir));
    }
    if first_line.contains("Type: regular") {
        let links_one = out.stdout.lines().any(|line| {
            line.split("Links:")
                .nth(1)
                .and_then(|rest| rest.split_whitespace().next())
                == Some("1")
        });
        return Ok(Some(if links_one {
            DebugfsEntryKind::SingleLinkRegular
        } else {
            DebugfsEntryKind::Other
        }));
    }
    Ok(Some(DebugfsEntryKind::Other))
}

fn debugfs_ls_dir(
    ext4_img: &Path,
    rel_dir: &Path,
) -> Result<Vec<(String, bool)>, HomeArchiveError> {
    let fs_path = debugfs_quoted_ext4_path(rel_dir)?;
    let cmd = format!("ls -p {fs_path}");
    let out = run_tool_bounded(
        "debugfs",
        &[OsStr::new("-R"), OsStr::new(&cmd), ext4_img.as_os_str()],
        true,
        TOOL_TIMEOUT,
    )?;
    if !out.success {
        return Err(HomeArchiveError::ToolError(format!(
            "debugfs ls {} failed ({}): {}",
            rel_dir.display(),
            out.status_desc,
            out.stderr.trim()
        )));
    }
    if out.stdout_truncated {
        return Err(HomeArchiveError::LimitExceeded(format!(
            "debugfs ls {} output exceeded limit",
            rel_dir.display()
        )));
    }
    let err_lines = debugfs_non_banner_stderr(&out.stderr);
    if !err_lines.is_empty() {
        return Err(HomeArchiveError::CorruptExt4(format!(
            "debugfs ls {} reported ext4 error: {}",
            rel_dir.display(),
            err_lines.join("; ")
        )));
    }
    let mut entries = Vec::new();
    for line in out.stdout.lines() {
        // Format: `/<ino>/<octal-mode>/<uid>/<gid>/<name>/<size>/`
        let Some(inner) = line.strip_prefix('/').and_then(|s| s.strip_suffix('/')) else {
            continue;
        };
        let mut parts = inner.splitn(5, '/');
        let Some(_ino) = parts.next() else { continue };
        let Some(mode_str) = parts.next() else {
            continue;
        };
        let Some(_uid) = parts.next() else { continue };
        let Some(_gid) = parts.next() else { continue };
        let Some(rest) = parts.next() else { continue };
        let Some((name, _size)) = rest.rsplit_once('/') else {
            continue;
        };
        if name.is_empty() || name == "." || name == ".." {
            continue;
        }
        let is_dir =
            u32::from_str_radix(mode_str, 8).is_ok_and(|mode| (mode & 0o170000) == 0o040000);
        entries.push((name.to_owned(), is_dir));
    }
    entries.sort_by(|a, b| a.0.cmp(&b.0));
    Ok(entries)
}

fn debugfs_quoted_ext4_path(rel: &Path) -> Result<String, HomeArchiveError> {
    let text = rel.to_str().ok_or_else(|| {
        HomeArchiveError::SessionValidation("session path is not valid UTF-8".into())
    })?;
    if text.is_empty() || text.starts_with('/') || text.contains(['"', '\\', '\n', '\r', '\0']) {
        return Err(HomeArchiveError::SessionValidation(format!(
            "unsafe characters in session path {}",
            rel.display()
        )));
    }
    Ok(format!("\"/{text}\""))
}

fn debugfs_quoted_host_path(path: &Path) -> Result<String, HomeArchiveError> {
    let text = path
        .to_str()
        .ok_or_else(|| HomeArchiveError::InvalidInput("staging path is not valid UTF-8".into()))?;
    if text.is_empty() || text.contains(['"', '\\', '\n', '\r', '\0']) {
        return Err(HomeArchiveError::InvalidInput(
            "staging path contains unsupported characters".into(),
        ));
    }
    Ok(format!("\"{text}\""))
}

struct ToolOutput {
    success: bool,
    status_desc: String,
    stdout: String,
    stdout_truncated: bool,
    stderr: String,
}

fn run_tool_bounded(
    program: &str,
    args: &[&OsStr],
    capture_stdout: bool,
    timeout: Duration,
) -> Result<ToolOutput, HomeArchiveError> {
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
        .map_err(|error| HomeArchiveError::ToolError(format!("spawn {program}: {error}")))?;

    let stdout_reader = child.stdout.take().map(|mut pipe| {
        std::thread::spawn(move || {
            let mut captured = Vec::new();
            let _ = (&mut pipe)
                .take(MAX_TOOL_OUTPUT_BYTES + 1)
                .read_to_end(&mut captured);
            let truncated = captured.len() as u64 > MAX_TOOL_OUTPUT_BYTES;
            if truncated {
                captured.truncate(MAX_TOOL_OUTPUT_BYTES as usize);
            }
            let _ = io::copy(&mut pipe, &mut io::sink());
            (String::from_utf8_lossy(&captured).into_owned(), truncated)
        })
    });
    let stderr_reader = child.stderr.take().map(|mut pipe| {
        std::thread::spawn(move || {
            let mut captured = Vec::new();
            let _ = (&mut pipe)
                .take(MAX_TOOL_STDERR_BYTES)
                .read_to_end(&mut captured);
            let _ = io::copy(&mut pipe, &mut io::sink());
            String::from_utf8_lossy(&captured).into_owned()
        })
    });

    let deadline = Instant::now() + timeout;
    let mut poll_sleep = Duration::from_millis(1);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let (stdout, stdout_truncated) = stdout_reader
                    .and_then(|h| h.join().ok())
                    .unwrap_or_default();
                let stderr = stderr_reader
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
                    return Err(HomeArchiveError::ToolError(format!(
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
                return Err(HomeArchiveError::ToolError(format!(
                    "wait for {program}: {error}"
                )));
            }
        }
    }
}

fn ensure_staged_tree_ownership(
    staged_root: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<(), HomeArchiveError> {
    let current = HomeOwnerPolicy::current_process();
    if current == owner_policy {
        return Ok(());
    }
    if !nix::unistd::geteuid().is_root() {
        return Err(HomeArchiveError::InvalidInput(format!(
            "cannot chown staged session tree from {}:{} to {}:{} without root",
            current.uid, current.gid, owner_policy.uid, owner_policy.gid
        )));
    }
    let root = Dir::open(staged_root)
        .map_err(|error| HomeArchiveError::Io(format!("open staged root for chown: {error}")))?;
    let uid = Some(Uid::from_raw(owner_policy.uid));
    let gid = Some(Gid::from_raw(owner_policy.gid));
    rustix::fs::fchown(root.as_file(), uid, gid)
        .map_err(|error| HomeArchiveError::Io(format!("chown staged root: {error}")))?;
    chown_dir_recursive(&root, uid, gid, 0)
}

fn chown_dir_recursive(
    dir: &Dir,
    uid: Option<Uid>,
    gid: Option<Gid>,
    depth: usize,
) -> Result<(), HomeArchiveError> {
    if depth > 32 {
        return Err(HomeArchiveError::Internal(
            "staged session tree exceeds maximum depth during chown".into(),
        ));
    }
    for entry in dir
        .read_dir()
        .map_err(|error| HomeArchiveError::Io(format!("read staged dir for chown: {error}")))?
    {
        let entry =
            entry.map_err(|error| HomeArchiveError::Io(format!("staged dir entry: {error}")))?;
        let name = entry.file_name();
        let name_cstr = CString::new(name.as_bytes())
            .map_err(|_| HomeArchiveError::Internal("staged filename contains NUL".into()))?;
        rustix::fs::chownat(
            dir.as_file(),
            name_cstr.as_c_str(),
            uid,
            gid,
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .map_err(|error| HomeArchiveError::Io(format!("chown staged entry: {error}")))?;

        match dir.open_child_dir(&name) {
            Ok(child) => chown_dir_recursive(&child, uid, gid, depth + 1)?,
            Err(error) if matches!(error.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP)) => {}
            Err(error) => {
                return Err(HomeArchiveError::Io(format!(
                    "open staged child dir for chown: {error}"
                )));
            }
        }
    }
    Ok(())
}

fn read_exact_at(file: &File, mut buf: &mut [u8], mut offset: u64) -> Result<(), HomeArchiveError> {
    while !buf.is_empty() {
        let n = file.read_at(buf, offset).map_err(|error| {
            HomeArchiveError::CorruptExt4(format!("read ext4 superblock at {offset}: {error}"))
        })?;
        if n == 0 {
            return Err(HomeArchiveError::CorruptExt4(
                "unexpected EOF reading ext4 superblock".into(),
            ));
        }
        offset += n as u64;
        buf = buf
            .get_mut(n..)
            .ok_or_else(|| HomeArchiveError::Internal("read_exact_at advance".into()))?;
    }
    Ok(())
}

fn le_u16(buf: &[u8], offset: usize) -> Result<u16, HomeArchiveError> {
    let bytes: [u8; 2] = buf
        .get(offset..offset + 2)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| HomeArchiveError::CorruptExt4("truncated u16 in superblock".into()))?;
    Ok(u16::from_le_bytes(bytes))
}

fn le_u32(buf: &[u8], offset: usize) -> Result<u32, HomeArchiveError> {
    let bytes: [u8; 4] = buf
        .get(offset..offset + 4)
        .and_then(|s| s.try_into().ok())
        .ok_or_else(|| HomeArchiveError::CorruptExt4("truncated u32 in superblock".into()))?;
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
