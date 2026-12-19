//! Offline versionless Session `.tar.zst` validator and cold-Home ext4 image materializer.
//!
//! Decodes a bounded single-frame `.tar.zst` containing exactly one canonical Session file,
//! infers and validates its `SessionSource` via `SessionSource::copy_to`, seeds shared
//! `HOME_DEFAULTS` and an empty `workspace/`, formats a fresh sparse `home.ext4` via
//! `mkfs.ext4 -d` at any caller-chosen disk size, and atomically publishes the image to
//! `target_image`.

use std::cell::Cell;
use std::collections::BTreeSet;
use std::ffi::CString;
use std::fs::{File, OpenOptions};
use std::io::{self, BufReader, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Component, Path, PathBuf};
use std::rc::Rc;
use std::time::{Duration, UNIX_EPOCH};

use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CLAUDE_CONFIG_DIR, CANONICAL_CODEX_HOME_DIR, CANONICAL_PI_SESSION_DIR,
    CANONICAL_WORKING_DIR,
};
use guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id;
use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::{codex_rollout_thread_id, read_pi_session_id};
use guest_contracts::session_source::{SessionSource, pi_session_file_name};
use rustix::fs::RenameFlags;

use super::SessionArchiveError;
use super::format::{
    CleanupTempDir, HomeOwnerPolicy, MAX_SESSION_ARCHIVE_PAX_BYTES,
    MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG, SessionArchiveImport, SessionArchiveLimits,
    UnlinkFileOnDrop,
};
use super::tools::{
    ANTIGRAVITY_CONVERSATIONS_REL, canonical_home_relative, run_mkfs_ext4,
    seed_pristine_home_defaults, validate_absolute_dir_arg, validate_ext4_superblock,
};

const TAR_BLOCK_BYTES: usize = 512;
const STREAM_BUF_BYTES: usize = 64 * 1024;

/// Parameters controlling offline Session archive validation and fresh ext4 Home creation.
#[derive(Clone)]
pub struct SessionImportRequest {
    /// Target logical ext4 image byte size (non-zero multiple of 4096; decoupled from source Home size).
    pub target_image_size_bytes: u64,
    /// POSIX UID/GID applied inside the freshly formatted ext4 image (`1000:1000` in production).
    pub owner_policy: HomeOwnerPolicy,
    /// Resource limits enforced while decoding an untrusted `.tar.zst` stream.
    pub limits: SessionArchiveLimits,
    /// Local private scratch directory for extraction and Session validation staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for SessionImportRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionImportRequest")
            .field("target_image_size_bytes", &self.target_image_size_bytes)
            .field("owner_policy", &self.owner_policy)
            .field("limits", &self.limits)
            .finish_non_exhaustive()
    }
}

#[derive(Clone, Copy)]
enum LimitKind {
    Compressed,
    Decompressed,
}

struct LimitReader<R> {
    inner: R,
    remaining: u64,
    kind: LimitKind,
    limit_hit: Rc<Cell<Option<LimitKind>>>,
}

impl<R> LimitReader<R> {
    fn new(inner: R, limit: u64, kind: LimitKind, limit_hit: Rc<Cell<Option<LimitKind>>>) -> Self {
        Self {
            inner,
            remaining: limit,
            kind,
            limit_hit,
        }
    }

    fn into_inner(self) -> R {
        self.inner
    }
}

impl<R: Read> Read for LimitReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.remaining == 0 {
            let mut extra = [0u8; 1];
            if self.inner.read(&mut extra)? == 0 {
                return Ok(0);
            }
            self.limit_hit.set(Some(self.kind));
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "session archive exceeds byte limit",
            ));
        }
        let allowed = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..allowed)
            .ok_or_else(|| io::Error::other("limit reader slice"))?;
        let n = self.inner.read(slice)?;
        self.remaining -= n as u64;
        Ok(n)
    }
}

/// Validate an untrusted versionless single-Session `.tar.zst` archive, format a fresh
/// cold-equivalent sparse `home.ext4` image at `request.target_image_size_bytes`, and atomically
/// publish it to `target_image` (which must not already exist).
///
/// Any failure removes all staging files and leaves `target_image` absent.
pub fn import_session_archive_to_ext4_image<R: Read>(
    reader: R,
    target_image: &Path,
    request: &SessionImportRequest,
) -> Result<SessionArchiveImport, SessionArchiveError> {
    if request.target_image_size_bytes == 0 || !request.target_image_size_bytes.is_multiple_of(4096)
    {
        return Err(SessionArchiveError::InvalidInput(format!(
            "target_image_size_bytes ({}) must be a non-zero multiple of 4096",
            request.target_image_size_bytes
        )));
    }
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let parent_path = target_image
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .ok_or_else(|| {
            SessionArchiveError::InvalidInput(
                "target ext4 image path must have a parent directory".into(),
            )
        })?;
    let target_name = target_image.file_name().ok_or_else(|| {
        SessionArchiveError::InvalidInput("target ext4 image path must have a filename".into())
    })?;
    let target_name_cstr = CString::new(target_name.as_bytes()).map_err(|_| {
        SessionArchiveError::InvalidInput("target ext4 image filename contains NUL".into())
    })?;

    let limit_hit = Rc::new(Cell::new(None));
    let compressed = LimitReader::new(
        reader,
        request.limits.max_compressed_bytes,
        LimitKind::Compressed,
        Rc::clone(&limit_hit),
    );
    let mut decoder = zstd::stream::read::Decoder::new(compressed)
        .map_err(|error| map_read_error(error, &limit_hit, "init zstd decoder"))?;
    decoder
        .window_log_max(MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG)
        .map_err(|error| map_read_error(error, &limit_hit, "configure zstd window limit"))?;
    let decoder = decoder.single_frame();
    let mut decompressed = LimitReader::new(
        decoder,
        request.limits.max_decompressed_bytes,
        LimitKind::Decompressed,
        Rc::clone(&limit_hit),
    );

    // Optional single PAX extended header (`x`), strictly capped at `MAX_SESSION_ARCHIVE_PAX_BYTES`,
    // followed by the single regular Session file entry.
    let first_hdr = read_tar_header_block(&mut decompressed, &limit_hit, "first entry")?;
    let (pax, entry_hdr) = if first_hdr.entry_type() == tar::EntryType::XHeader {
        let pax_size = first_hdr.entry_size().map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("read PAX size: {error}"))
        })?;
        if pax_size == 0 || pax_size > MAX_SESSION_ARCHIVE_PAX_BYTES {
            return Err(SessionArchiveError::CorruptArchive(
                "PAX header size out of bounds".into(),
            ));
        }
        let pax_len = usize::try_from(pax_size)
            .map_err(|_| SessionArchiveError::CorruptArchive("PAX header size overflow".into()))?;
        let mut pax_bytes = vec![0u8; pax_len];
        decompressed
            .read_exact(&mut pax_bytes)
            .map_err(|error| map_read_error(error, &limit_hit, "read PAX extended header"))?;
        consume_tar_padding(&mut decompressed, pax_size, &limit_hit, "PAX header")?;
        let parsed = parse_session_pax_records(&pax_bytes)?;
        let next_hdr = read_tar_header_block(&mut decompressed, &limit_hit, "session entry")?;
        (Some(parsed), next_hdr)
    } else {
        (None, first_hdr)
    };

    if entry_hdr.entry_type() != tar::EntryType::Regular {
        return Err(SessionArchiveError::CorruptArchive(format!(
            "session archive must contain a single regular file entry, got {:?}",
            entry_hdr.entry_type()
        )));
    }

    let relative_path = match pax.as_ref().and_then(|p| p.path.as_deref()) {
        Some(path) => path.to_owned(),
        None => std::str::from_utf8(entry_hdr.path_bytes().as_ref())
            .map_err(|_| {
                SessionArchiveError::CorruptArchive(
                    "session archive path is not valid UTF-8".into(),
                )
            })?
            .to_owned(),
    };
    let canonical_kind = classify_canonical_session_path(&relative_path)?;

    let ustar_size = entry_hdr.entry_size().map_err(|error| {
        SessionArchiveError::CorruptArchive(format!("read session entry size: {error}"))
    })?;
    let entry_size = match pax.as_ref().and_then(|p| p.size) {
        Some(pax_size) => {
            if ustar_size != 0 && ustar_size != pax_size {
                return Err(SessionArchiveError::CorruptArchive(format!(
                    "PAX size ({pax_size}) mismatches ustar size ({ustar_size})"
                )));
            }
            pax_size
        }
        None => ustar_size,
    };
    if entry_size == 0 {
        return Err(SessionArchiveError::CorruptArchive(
            "session archive file entry must not be empty".into(),
        ));
    }
    if entry_size > request.limits.max_session_bytes {
        return Err(SessionArchiveError::LimitExceeded(format!(
            "session file size ({entry_size} bytes) exceeds max_session_bytes ({})",
            request.limits.max_session_bytes
        )));
    }

    let ustar_mtime = entry_hdr.mtime().map_err(|error| {
        SessionArchiveError::CorruptArchive(format!("read session entry mtime: {error}"))
    })?;
    let mtime_secs = pax.as_ref().and_then(|p| p.mtime).unwrap_or(ustar_mtime);

    let work_dir = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| SessionArchiveError::Io(format!("create import scratch dir: {error}")))?;
    let extract_dir = CleanupTempDir::new_in(work_dir.path())
        .map_err(|error| SessionArchiveError::Io(format!("create extract dir: {error}")))?;
    let extracted_path = extract_dir.path().join(&relative_path);
    if let Some(parent) = extracted_path.parent() {
        std::fs::create_dir_all(parent).map_err(|error| {
            SessionArchiveError::Io(format!("create extract parent dir: {error}"))
        })?;
    }

    {
        let mut out_file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&extracted_path)
            .map_err(|error| {
                SessionArchiveError::Io(format!("create extracted session file: {error}"))
            })?;
        copy_exact_bytes(&mut decompressed, &mut out_file, entry_size, &limit_hit)?;
        let modified = UNIX_EPOCH
            .checked_add(Duration::from_secs(mtime_secs))
            .ok_or_else(|| {
                SessionArchiveError::CorruptArchive("session entry mtime out of range".into())
            })?;
        out_file.set_modified(modified).map_err(|error| {
            SessionArchiveError::Io(format!("restore session file mtime: {error}"))
        })?;
    }

    consume_tar_padding(&mut decompressed, entry_size, &limit_hit, "session payload")?;
    consume_exact_tar_eof_and_verify_single_frame(decompressed, &limit_hit)?;

    // Infer the exact SessionSource from the canonical path (+ Pi header record) and re-validate
    // through `SessionSource::copy_to`.
    let source = match canonical_kind {
        CanonicalSessionPath::ClaudeCode(id) => SessionSource::ClaudeCode(id),
        CanonicalSessionPath::Codex(thread_id) => SessionSource::Codex(thread_id),
        CanonicalSessionPath::Antigravity(uuid) => SessionSource::Antigravity(uuid),
        CanonicalSessionPath::Pi { canonical_file } => {
            let id = read_pi_session_id(&extracted_path).map_err(|error| {
                SessionArchiveError::SessionValidation(format!(
                    "invalid Pi session header record: {error}"
                ))
            })?;
            SessionSource::Pi {
                id,
                file: canonical_file,
            }
        }
    };

    let verify_dir = CleanupTempDir::new_in(work_dir.path())
        .map_err(|error| SessionArchiveError::Io(format!("create verify dir: {error}")))?;
    let copy = source
        .copy_to(extract_dir.path(), verify_dir.path())
        .map_err(|error| {
            SessionArchiveError::SessionValidation(format!(
                "restored {} session failed validation: {error}",
                source.framework_name()
            ))
        })?;

    seed_pristine_home_defaults(copy.home.path())?;

    let parent_dir = Dir::open(parent_path).map_err(|error| {
        SessionArchiveError::Io(format!(
            "open target parent dir {}: {error}",
            parent_path.display()
        ))
    })?;
    let tmp_name = format!(".session-import-{}.ext4.tmp", uuid::Uuid::new_v4());
    let tmp_name_cstr = CString::new(tmp_name.as_bytes())
        .map_err(|_| SessionArchiveError::Internal("tmp ext4 filename contains NUL".into()))?;
    let tmp_path = parent_path.join(&tmp_name);
    let mut unlink_guard = UnlinkFileOnDrop::new(tmp_path.clone());

    run_mkfs_ext4(
        copy.home.path(),
        request.owner_policy,
        &tmp_path,
        request.target_image_size_bytes,
    )?;

    {
        let tmp_file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&tmp_path)
            .map_err(|error| {
                SessionArchiveError::Io(format!("open materialized ext4 image: {error}"))
            })?;
        let actual_len = validate_ext4_superblock(&tmp_file)?;
        if actual_len != request.target_image_size_bytes {
            return Err(SessionArchiveError::ToolError(format!(
                "mkfs.ext4 size mismatch: expected {}, got {actual_len}",
                request.target_image_size_bytes
            )));
        }
        tmp_file.sync_all().map_err(|error| {
            SessionArchiveError::Io(format!("fsync materialized ext4 image: {error}"))
        })?;
    }

    rustix::fs::renameat_with(
        parent_dir.as_file(),
        tmp_name_cstr.as_c_str(),
        parent_dir.as_file(),
        target_name_cstr.as_c_str(),
        RenameFlags::NOREPLACE,
    )
    .map_err(|error| {
        SessionArchiveError::Io(format!(
            "publish restored ext4 image {}: {error}",
            target_image.display()
        ))
    })?;
    unlink_guard.disarm();

    parent_dir.as_file().sync_all().map_err(|error| {
        SessionArchiveError::Io(format!(
            "fsync target parent dir {}: {error}",
            parent_path.display()
        ))
    })?;

    Ok(SessionArchiveImport {
        source,
        relative_path,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        session_sha256: hex::encode(copy.sha256),
        logical_image_size_bytes: request.target_image_size_bytes,
    })
}

enum CanonicalSessionPath {
    ClaudeCode(String),
    Codex(String),
    Antigravity(String),
    Pi { canonical_file: PathBuf },
}

fn classify_canonical_session_path(rel: &str) -> Result<CanonicalSessionPath, SessionArchiveError> {
    if rel.is_empty() || rel.starts_with('/') || rel.contains('\\') || rel.bytes().any(|b| b == 0) {
        return Err(SessionArchiveError::SessionValidation(
            "session archive path must be a normalized relative path".into(),
        ));
    }
    let path = Path::new(rel);
    let mut parts: Vec<&str> = Vec::new();
    for component in path.components() {
        match component {
            Component::Normal(part) => {
                let s = part.to_str().ok_or_else(|| {
                    SessionArchiveError::SessionValidation(
                        "session archive path contains non-UTF-8 component".into(),
                    )
                })?;
                parts.push(s);
            }
            _ => {
                return Err(SessionArchiveError::SessionValidation(
                    "session archive path contains unsafe traversal component".into(),
                ));
            }
        }
    }
    // Reject redundant slashes or trailing slash (for example `a//b` or `a/b/`).
    if parts.join("/") != rel {
        return Err(SessionArchiveError::SessionValidation(
            "session archive path is not canonically normalized".into(),
        ));
    }

    let claude_prefix = canonical_home_relative(CANONICAL_CLAUDE_CONFIG_DIR)?
        .join("projects")
        .join(CANONICAL_WORKING_DIR.replace('/', "-"));
    if let Ok(rest) = path.strip_prefix(&claude_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name().and_then(|n| n.to_str())
        && let Some(id) = leaf.strip_suffix(".jsonl")
        && is_valid_cli_agent_session_id(id)
    {
        return Ok(CanonicalSessionPath::ClaudeCode(id.to_owned()));
    }

    let codex_prefix = canonical_home_relative(CANONICAL_CODEX_HOME_DIR)?.join("sessions");
    if let Ok(rest) = path.strip_prefix(&codex_prefix) {
        let segs: Vec<&str> = rest
            .components()
            .filter_map(|c| match c {
                Component::Normal(p) => p.to_str(),
                _ => None,
            })
            .collect();
        if let [year, month, day, leaf] = segs.as_slice()
            && year.len() == 4
            && year.bytes().all(|b| b.is_ascii_digit())
            && month.len() == 2
            && month.bytes().all(|b| b.is_ascii_digit())
            && ("01"..="12").contains(month)
            && day.len() == 2
            && day.bytes().all(|b| b.is_ascii_digit())
            && ("01"..="31").contains(day)
            && let Some(thread_id) = codex_rollout_thread_id(leaf)
        {
            return Ok(CanonicalSessionPath::Codex(thread_id));
        }
    }

    let pi_prefix = canonical_home_relative(CANONICAL_PI_SESSION_DIR)?;
    if let Ok(rest) = path.strip_prefix(pi_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name()
    {
        let canonical_file = Path::new(CANONICAL_PI_SESSION_DIR).join(leaf);
        if pi_session_file_name(&canonical_file).is_some() {
            return Ok(CanonicalSessionPath::Pi { canonical_file });
        }
    }

    let agy_prefix = Path::new(ANTIGRAVITY_CONVERSATIONS_REL);
    if let Ok(rest) = path.strip_prefix(agy_prefix)
        && rest.components().count() == 1
        && let Some(leaf) = rest.file_name().and_then(|n| n.to_str())
        && let Some(id) = leaf.strip_suffix(".db")
        && uuid::Uuid::try_parse(id).is_ok_and(|u| u.to_string() == id)
    {
        return Ok(CanonicalSessionPath::Antigravity(id.to_owned()));
    }

    Err(SessionArchiveError::SessionValidation(
        "archive entry path does not match any supported canonical CLI session path".into(),
    ))
}

struct SessionPaxHeader {
    path: Option<String>,
    size: Option<u64>,
    mtime: Option<u64>,
}

fn parse_session_pax_records(bytes: &[u8]) -> Result<SessionPaxHeader, SessionArchiveError> {
    let mut rest = bytes;
    let mut seen_keys = BTreeSet::new();
    let mut path = None;
    let mut size = None;
    let mut mtime = None;

    while !rest.is_empty() {
        let Some(space_idx) = rest.iter().position(|&b| b == b' ') else {
            return Err(SessionArchiveError::CorruptArchive(
                "malformed PAX record length".into(),
            ));
        };
        let len_bytes = rest.get(..space_idx).ok_or_else(|| {
            SessionArchiveError::CorruptArchive("malformed PAX record length".into())
        })?;
        let len_str = std::str::from_utf8(len_bytes).map_err(|_| {
            SessionArchiveError::CorruptArchive("non-UTF-8 PAX record length".into())
        })?;
        let record_len = parse_decimal_u64(len_str).and_then(|v| {
            usize::try_from(v).map_err(|_| {
                SessionArchiveError::CorruptArchive("PAX record length overflow".into())
            })
        })?;
        if record_len <= space_idx + 1 || record_len > rest.len() {
            return Err(SessionArchiveError::CorruptArchive(
                "invalid PAX record length".into(),
            ));
        }
        let Some((record, next_rest)) = rest.split_at_checked(record_len) else {
            return Err(SessionArchiveError::CorruptArchive(
                "invalid PAX record length".into(),
            ));
        };
        if record.last() != Some(&b'\n') {
            return Err(SessionArchiveError::CorruptArchive(
                "PAX record missing trailing newline".into(),
            ));
        }
        let kv = record.get(space_idx + 1..record_len - 1).ok_or_else(|| {
            SessionArchiveError::CorruptArchive("invalid PAX key-value bounds".into())
        })?;
        let Some(eq_idx) = kv.iter().position(|&b| b == b'=') else {
            return Err(SessionArchiveError::CorruptArchive(
                "PAX record missing '=' delimiter".into(),
            ));
        };
        let key_bytes = kv
            .get(..eq_idx)
            .ok_or_else(|| SessionArchiveError::CorruptArchive("invalid PAX key slice".into()))?;
        let key = std::str::from_utf8(key_bytes)
            .map_err(|_| SessionArchiveError::CorruptArchive("non-UTF-8 PAX key".into()))?;
        let val = kv
            .get(eq_idx + 1..)
            .ok_or_else(|| SessionArchiveError::CorruptArchive("invalid PAX value slice".into()))?;

        if !seen_keys.insert(key.to_owned()) {
            return Err(SessionArchiveError::CorruptArchive(format!(
                "duplicate PAX key {key}"
            )));
        }

        match key {
            "path" => {
                let s = std::str::from_utf8(val).map_err(|_| {
                    SessionArchiveError::CorruptArchive("non-UTF-8 PAX path".into())
                })?;
                if s.is_empty() {
                    return Err(SessionArchiveError::CorruptArchive("empty PAX path".into()));
                }
                path = Some(s.to_owned());
            }
            "size" => {
                let s = std::str::from_utf8(val).map_err(|_| {
                    SessionArchiveError::CorruptArchive("non-UTF-8 PAX size".into())
                })?;
                size = Some(parse_decimal_u64(s)?);
            }
            "mtime" => {
                let s = std::str::from_utf8(val).map_err(|_| {
                    SessionArchiveError::CorruptArchive("non-UTF-8 PAX mtime".into())
                })?;
                let whole = match s.split_once('.') {
                    Some((whole, frac)) => {
                        if frac.is_empty() || !frac.bytes().all(|b| b.is_ascii_digit()) {
                            return Err(SessionArchiveError::CorruptArchive(
                                "invalid fractional PAX mtime".into(),
                            ));
                        }
                        whole
                    }
                    None => s,
                };
                let secs = parse_decimal_u64(whole)?;
                if secs > i64::MAX as u64 {
                    return Err(SessionArchiveError::CorruptArchive(
                        "PAX mtime exceeds supported timestamp range".into(),
                    ));
                }
                mtime = Some(secs);
            }
            _ => {
                return Err(SessionArchiveError::CorruptArchive(format!(
                    "unsupported PAX key {key}"
                )));
            }
        }
        rest = next_rest;
    }

    Ok(SessionPaxHeader { path, size, mtime })
}

fn parse_decimal_u64(s: &str) -> Result<u64, SessionArchiveError> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return Err(SessionArchiveError::CorruptArchive(
            "invalid decimal integer in PAX header".into(),
        ));
    }
    s.parse::<u64>()
        .map_err(|_| SessionArchiveError::CorruptArchive("PAX integer overflow".into()))
}

fn read_tar_header_block<R: Read>(
    reader: &mut R,
    limit_hit: &Cell<Option<LimitKind>>,
    context: &str,
) -> Result<tar::Header, SessionArchiveError> {
    let mut block = [0u8; TAR_BLOCK_BYTES];
    reader
        .read_exact(&mut block)
        .map_err(|error| map_read_error(error, limit_hit, &format!("read {context} tar header")))?;
    if block.iter().all(|&b| b == 0) {
        return Err(SessionArchiveError::CorruptArchive(format!(
            "unexpected zero tar EOF block before {context}"
        )));
    }
    verify_ustar_checksum(&block, context)?;
    Ok(tar::Header::from_byte_slice(&block).clone())
}

fn verify_ustar_checksum(
    block: &[u8; TAR_BLOCK_BYTES],
    context: &str,
) -> Result<(), SessionArchiveError> {
    let stored_field = &block[148..156];
    let stored_str = std::str::from_utf8(stored_field)
        .map_err(|_| SessionArchiveError::CorruptArchive(format!("invalid {context} checksum")))?
        .trim_matches(|c: char| c == '\0' || c == ' ');
    let stored = u32::from_str_radix(stored_str, 8).map_err(|_| {
        SessionArchiveError::CorruptArchive(format!("malformed {context} tar checksum"))
    })?;
    let mut computed: u32 = 0;
    for (idx, &byte) in block.iter().enumerate() {
        computed += u32::from(if (148..156).contains(&idx) {
            b' '
        } else {
            byte
        });
    }
    if computed != stored {
        return Err(SessionArchiveError::CorruptArchive(format!(
            "{context} tar header checksum mismatch"
        )));
    }
    Ok(())
}

fn copy_exact_bytes<R: Read>(
    reader: &mut R,
    out: &mut File,
    expected: u64,
    limit_hit: &Cell<Option<LimitKind>>,
) -> Result<(), SessionArchiveError> {
    let mut buf = vec![0u8; STREAM_BUF_BYTES];
    let mut remaining = expected;
    while remaining > 0 {
        let want = usize::try_from(remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let dst = buf
            .get_mut(..want)
            .ok_or_else(|| SessionArchiveError::Internal("copy_exact_bytes slice".into()))?;
        let n = reader
            .read(dst)
            .map_err(|error| map_read_error(error, limit_hit, "read session archive payload"))?;
        if n == 0 {
            return Err(SessionArchiveError::CorruptArchive(
                "unexpected EOF inside session archive payload".into(),
            ));
        }
        let chunk = buf
            .get(..n)
            .ok_or_else(|| SessionArchiveError::Internal("copy_exact_bytes write slice".into()))?;
        out.write_all(chunk).map_err(|error| {
            SessionArchiveError::Io(format!("write extracted session: {error}"))
        })?;
        remaining -= n as u64;
    }
    Ok(())
}

fn consume_tar_padding<R: Read>(
    reader: &mut R,
    payload_size: u64,
    limit_hit: &Cell<Option<LimitKind>>,
    context: &str,
) -> Result<(), SessionArchiveError> {
    let rem = usize::try_from(payload_size % (TAR_BLOCK_BYTES as u64)).unwrap_or(0);
    if rem == 0 {
        return Ok(());
    }
    let pad_len = TAR_BLOCK_BYTES - rem;
    let mut pad = [0u8; TAR_BLOCK_BYTES];
    let pad_slice = pad
        .get_mut(..pad_len)
        .ok_or_else(|| SessionArchiveError::Internal("tar padding slice".into()))?;
    reader
        .read_exact(pad_slice)
        .map_err(|error| map_read_error(error, limit_hit, &format!("read {context} padding")))?;
    if pad_slice.iter().any(|&b| b != 0) {
        return Err(SessionArchiveError::CorruptArchive(format!(
            "non-zero tar padding after {context}"
        )));
    }
    Ok(())
}

fn consume_exact_tar_eof_and_verify_single_frame<R: Read>(
    mut decompressed: LimitReader<zstd::stream::read::Decoder<'static, BufReader<LimitReader<R>>>>,
    limit_hit: &Cell<Option<LimitKind>>,
) -> Result<(), SessionArchiveError> {
    let mut eof_blocks = [0u8; TAR_BLOCK_BYTES * 2];
    decompressed
        .read_exact(&mut eof_blocks)
        .map_err(|error| map_read_error(error, limit_hit, "read tar EOF trailer"))?;
    if eof_blocks.iter().any(|&b| b != 0) {
        return Err(SessionArchiveError::CorruptArchive(
            "unexpected extra entry or non-zero tar EOF trailer".into(),
        ));
    }

    let mut trailing_tar = [0u8; 1];
    let extra = decompressed
        .read(&mut trailing_tar)
        .map_err(|error| map_read_error(error, limit_hit, "verify tar EOF"))?;
    if extra != 0 {
        return Err(SessionArchiveError::CorruptArchive(
            "trailing bytes after tar EOF trailer".into(),
        ));
    }

    let mut raw_buf_reader = decompressed.into_inner().finish();
    let mut trailing_compressed = [0u8; 1];
    let extra_raw = raw_buf_reader
        .read(&mut trailing_compressed)
        .map_err(|error| map_read_error(error, limit_hit, "verify single zstd frame EOF"))?;
    if extra_raw != 0 {
        return Err(SessionArchiveError::CorruptArchive(
            "trailing bytes or concatenated frame after single zstd frame".into(),
        ));
    }
    Ok(())
}

fn map_read_error(
    error: io::Error,
    limit_hit: &Cell<Option<LimitKind>>,
    context: &str,
) -> SessionArchiveError {
    match limit_hit.get() {
        Some(LimitKind::Compressed) => SessionArchiveError::LimitExceeded(
            "compressed session archive exceeds max_compressed_bytes".into(),
        ),
        Some(LimitKind::Decompressed) => SessionArchiveError::LimitExceeded(
            "decompressed session archive exceeds max_decompressed_bytes".into(),
        ),
        None => SessionArchiveError::CorruptArchive(format!("{context}: {error}")),
    }
}
