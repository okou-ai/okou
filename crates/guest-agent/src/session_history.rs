//! Descriptor-safe session-history resolution for typed framework sources.
//!
//! The codex sessions layout is `${CODEX_HOME}/sessions/YYYY/MM/DD/<file>.jsonl[.zst]`.
//! Filenames are not stably keyed to thread_id in the real codex CLI
//! (the `rollout-` prefix mangles dashes), so we match by dash-stripped
//! UUID substring. Lookup only scans the expected `YYYY/MM/DD` layout and is
//! budgeted so user-controlled session trees cannot make finalization perform an
//! unbounded filesystem walk. If no filename matches, we fail fast — silently
//! picking "the most recent file in the tree" would risk uploading an unrelated
//! session as the resume context, which is a multi-tenant correctness hazard.
//! Resolution fails when there is no unique bounded match; it never selects a
//! newest or otherwise unrelated fallback.

use crate::error::AgentError;
#[cfg(target_os = "linux")]
use crate::nofollow_fs::Dir;
use guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id;
use guest_contracts::codex_thread_id::codex_thread_id_filename_key;
use guest_contracts::session_history_identity::SessionHistorySourceRef;
use sha2::{Digest, Sha256};
use std::ffi::{OsStr, OsString};
use std::fs::File;
use std::io::{self, BufReader, Read, Seek};
use std::path::{Path, PathBuf};

// Finalization must resolve Codex history from user-controlled guest-home state.
// Keep the budget comfortably above normal date-partitioned histories while
// preventing layout-shaped trees from turning session lookup into an
// unbounded synchronous walk.
const CODEX_SESSION_LOOKUP_SCAN_BUDGET: usize = 16_384;

// Keep encoded work independent of decoded output: skippable and empty frames
// produce no output. Allow normal frame overhead even for tiny/empty histories,
// but reject excessively padded or fragmented encodings.
const SESSION_HISTORY_ENCODED_OVERHEAD_BYTES: u64 = 1024 * 1024;

pub(crate) fn session_history_exceeds_max_error(max_bytes: u64) -> AgentError {
    AgentError::SessionHistoryTooLarge { max_bytes }
}

pub(crate) struct SessionHistoryDigest {
    pub(crate) size_bytes: u64,
    pub(crate) sha256_hex: String,
}

pub(crate) enum SessionHistoryContent {
    Decoded(Vec<u8>),
    CodexZstd { encoded: Vec<u8> },
}

pub(crate) struct SessionHistoryLocation {
    #[cfg(target_os = "linux")]
    parent: Dir,
    parent_path: PathBuf,
    leaf_name: OsString,
}

pub(crate) struct ResolvedSessionHistory {
    path: PathBuf,
    file: File,
    is_zstd: bool,
    is_sqlite: bool,
    location: SessionHistoryLocation,
}

const SQLITE_HEADER_MAGIC: &[u8; 16] = b"SQLite format 3\0";
const SQLITE_MIN_DATABASE_BYTES: u64 = 100;
#[cfg(target_os = "linux")]
const SQLITE_WAL_HEADER_BYTES: usize = 32;
#[cfg(target_os = "linux")]
const SQLITE_WAL_MAGIC_LE: u32 = 0x377f_0682;
#[cfg(target_os = "linux")]
const SQLITE_WAL_MAGIC_BE: u32 = 0x377f_0683;
#[cfg(target_os = "linux")]
const SQLITE_WAL_FORMAT_VERSION: u32 = 3_007_000;
#[cfg(target_os = "linux")]
const SQLITE_RETAINED_DIGEST_DOMAIN: &[u8] = b"okou-sqlite-retained-v1\0";

fn read_sqlite_db_header(file: &mut File) -> Option<u32> {
    let metadata = file.metadata().ok()?;
    if metadata.len() < SQLITE_MIN_DATABASE_BYTES {
        return None;
    }
    file.rewind().ok()?;
    let mut header = [0u8; SQLITE_MIN_DATABASE_BYTES as usize];
    file.read_exact(&mut header).ok()?;
    file.rewind().ok()?;
    if header.get(..SQLITE_HEADER_MAGIC.len()) != Some(SQLITE_HEADER_MAGIC.as_slice()) {
        return None;
    }
    let page_size_bytes: [u8; 2] = header.get(16..18)?.try_into().ok()?;
    match u16::from_be_bytes(page_size_bytes) {
        0 => Some(0),
        1 => Some(65_536),
        page_size if page_size >= 512 && page_size.is_power_of_two() => Some(u32::from(page_size)),
        _ => None,
    }
}

#[cfg(target_os = "linux")]
fn is_valid_sqlite_wal_header(file: &mut File, db_page_size: u32) -> bool {
    let Ok(metadata) = file.metadata() else {
        return false;
    };
    if metadata.len() == 0 {
        return true;
    }
    if metadata.len() < SQLITE_WAL_HEADER_BYTES as u64 {
        return false;
    }
    if file.rewind().is_err() {
        return false;
    }
    let mut header = [0u8; SQLITE_WAL_HEADER_BYTES];
    if file.read_exact(&mut header).is_err() || file.rewind().is_err() {
        return false;
    }
    let [
        m0,
        m1,
        m2,
        m3,
        v0,
        v1,
        v2,
        v3,
        p0,
        p1,
        p2,
        p3,
        c0,
        c1,
        c2,
        c3,
        s1_0,
        s1_1,
        s1_2,
        s1_3,
        s2_0,
        s2_1,
        s2_2,
        s2_3,
        k0_0,
        k0_1,
        k0_2,
        k0_3,
        k1_0,
        k1_1,
        k1_2,
        k1_3,
    ] = header;
    let magic = u32::from_be_bytes([m0, m1, m2, m3]);
    let little_endian = match magic {
        SQLITE_WAL_MAGIC_LE => true,
        SQLITE_WAL_MAGIC_BE => false,
        _ => return false,
    };
    let format_version = u32::from_be_bytes([v0, v1, v2, v3]);
    if format_version != SQLITE_WAL_FORMAT_VERSION {
        return false;
    }
    let wal_page_size = u32::from_be_bytes([p0, p1, p2, p3]);
    if !(512..=65_536).contains(&wal_page_size) || !wal_page_size.is_power_of_two() {
        return false;
    }
    if db_page_size == 0 || wal_page_size != db_page_size {
        return false;
    }
    let words = [
        ([m0, m1, m2, m3], [v0, v1, v2, v3]),
        ([p0, p1, p2, p3], [c0, c1, c2, c3]),
        ([s1_0, s1_1, s1_2, s1_3], [s2_0, s2_1, s2_2, s2_3]),
    ];
    let (mut s0, mut s1) = (0u32, 0u32);
    for (w0, w1) in words {
        let (x0, x1) = if little_endian {
            (u32::from_le_bytes(w0), u32::from_le_bytes(w1))
        } else {
            (u32::from_be_bytes(w0), u32::from_be_bytes(w1))
        };
        s0 = s0.wrapping_add(x0).wrapping_add(s1);
        s1 = s1.wrapping_add(x1).wrapping_add(s0);
    }
    let expected_s0 = u32::from_be_bytes([k0_0, k0_1, k0_2, k0_3]);
    let expected_s1 = u32::from_be_bytes([k1_0, k1_1, k1_2, k1_3]);
    s0 == expected_s0 && s1 == expected_s1
}

#[cfg(target_os = "linux")]
struct OpenedSqliteSidecar {
    file: File,
    identity: crate::nofollow_fs::FileIdentity,
    metadata: std::fs::Metadata,
}

#[cfg(target_os = "linux")]
fn sqlite_sidecar_leaf_name(leaf_name: &OsStr, suffix: &str) -> OsString {
    let mut name = leaf_name.to_os_string();
    name.push(suffix);
    name
}

#[cfg(target_os = "linux")]
fn open_optional_sqlite_sidecar(
    parent: &Dir,
    leaf_name: &OsStr,
    suffix: &str,
    expected_mount: crate::nofollow_fs::FileIdentity,
    db_path: &Path,
) -> Result<Option<OpenedSqliteSidecar>, AgentError> {
    use crate::nofollow_fs::file_identity;

    let name = sqlite_sidecar_leaf_name(leaf_name, suffix);
    let sidecar_path = db_path
        .parent()
        .map_or_else(|| PathBuf::from(&name), |dir| dir.join(&name));
    let file = match parent.open_child_file(&name) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(read_history_error(&sidecar_path, error)),
    };
    let metadata = file
        .metadata()
        .map_err(|error| read_history_error(&sidecar_path, error))?;
    if !metadata.file_type().is_file() {
        return Err(AgentError::SessionHistoryNotRegular { path: sidecar_path });
    }
    let identity =
        file_identity(&file).map_err(|error| read_history_error(&sidecar_path, error))?;
    identity
        .ensure_same_mount(expected_mount)
        .map_err(|error| read_history_error(&sidecar_path, error))?;
    Ok(Some(OpenedSqliteSidecar {
        file,
        identity,
        metadata,
    }))
}

#[cfg(target_os = "linux")]
fn metadata_matches_snapshot(before: &std::fs::Metadata, after: &std::fs::Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;

    before.len() == after.len()
        && before.mtime() == after.mtime()
        && before.mtime_nsec() == after.mtime_nsec()
        && before.ctime() == after.ctime()
        && before.ctime_nsec() == after.ctime_nsec()
}

#[cfg(target_os = "linux")]
fn verify_sqlite_sidecar_unchanged(
    current_parent: &Dir,
    leaf_name: &OsStr,
    suffix: &str,
    before: Option<&OpenedSqliteSidecar>,
    db_path: &Path,
) -> Result<(), SessionHistoryDigestError> {
    use crate::nofollow_fs::file_identity;

    let name = sqlite_sidecar_leaf_name(leaf_name, suffix);
    let current = match current_parent.open_child_file(&name) {
        Ok(file) => Some(file),
        Err(error) if error.kind() == io::ErrorKind::NotFound => None,
        Err(error) => return Err(read_history_error(db_path, error).into()),
    };
    match (before, current) {
        (None, None) => Ok(()),
        (Some(before), Some(after_file)) => {
            let after_meta = after_file
                .metadata()
                .map_err(|error| read_history_error(db_path, error))?;
            let after_identity =
                file_identity(&after_file).map_err(|error| read_history_error(db_path, error))?;
            if !after_meta.file_type().is_file()
                || after_identity != before.identity
                || !metadata_matches_snapshot(&before.metadata, &after_meta)
            {
                return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                    "retained home history changed during verification".into(),
                )));
            }
            Ok(())
        }
        _ => Err(SessionHistoryDigestError::Read(AgentError::Finalization(
            "retained home history changed during verification".into(),
        ))),
    }
}

#[cfg(target_os = "linux")]
fn hash_exact_file(
    file: &mut File,
    expected_len: u64,
    path: &Path,
    hasher: &mut Sha256,
) -> Result<(), SessionHistoryDigestError> {
    file.rewind()
        .map_err(|error| read_history_error(path, error))?;
    let mut read_total = 0u64;
    let mut buffer = [0u8; 8192];
    loop {
        let bytes_read = file
            .read(&mut buffer)
            .map_err(|error| SessionHistoryDigestError::Read(read_history_error(path, error)))?;
        if bytes_read == 0 {
            break;
        }
        read_total = read_total
            .checked_add(bytes_read as u64)
            .ok_or(SessionHistoryDigestError::ExceedsMaxBytes)?;
        if read_total > expected_len {
            return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                "retained home history changed during verification".into(),
            )));
        }
        let chunk = buffer.get(..bytes_read).ok_or_else(|| {
            SessionHistoryDigestError::Read(read_history_error(
                path,
                io::Error::other(
                    "session history reader returned more bytes than the provided buffer",
                ),
            ))
        })?;
        hasher.update(chunk);
    }
    if read_total != expected_len {
        return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
            "retained home history changed during verification".into(),
        )));
    }
    Ok(())
}

impl ResolvedSessionHistory {
    pub(crate) fn is_valid_sqlite_database(&mut self, max_bytes: u64) -> bool {
        let Some(db_page_size) = read_sqlite_db_header(&mut self.file) else {
            return false;
        };
        let Ok(db_meta) = self.file.metadata() else {
            return false;
        };
        #[cfg(target_os = "linux")]
        {
            let Ok(parent_identity) = self.location.parent.identity() else {
                return false;
            };
            let Ok(mut wal) = open_optional_sqlite_sidecar(
                &self.location.parent,
                &self.location.leaf_name,
                "-wal",
                parent_identity,
                &self.path,
            ) else {
                return false;
            };
            let Ok(journal) = open_optional_sqlite_sidecar(
                &self.location.parent,
                &self.location.leaf_name,
                "-journal",
                parent_identity,
                &self.path,
            ) else {
                return false;
            };
            if open_optional_sqlite_sidecar(
                &self.location.parent,
                &self.location.leaf_name,
                "-shm",
                parent_identity,
                &self.path,
            )
            .is_err()
            {
                return false;
            }
            let wal_len = wal.as_ref().map_or(0, |sidecar| sidecar.metadata.len());
            let journal_len = journal.as_ref().map_or(0, |sidecar| sidecar.metadata.len());
            let Some(total_len) = db_meta
                .len()
                .checked_add(wal_len)
                .and_then(|total| total.checked_add(journal_len))
            else {
                return false;
            };
            if total_len > max_bytes {
                return false;
            }
            if let Some(ref mut wal_sidecar) = wal
                && !is_valid_sqlite_wal_header(&mut wal_sidecar.file, db_page_size)
            {
                return false;
            }
            self.file.rewind().is_ok()
        }
        #[cfg(not(target_os = "linux"))]
        {
            let _ = db_page_size;
            db_meta.len() <= max_bytes && self.file.rewind().is_ok()
        }
    }

    pub(crate) fn into_content_bounded(
        self,
        max_bytes: u64,
    ) -> Result<SessionHistoryContent, AgentError> {
        read_open_codex_content_bounded(self.path, self.file, self.is_zstd, max_bytes)
    }

    /// Digest the actual named source only while it remains on the retained home mount.
    pub(crate) fn digest_retained_home(
        self,
        max_bytes: u64,
    ) -> Result<SessionHistoryDigest, SessionHistoryDigestError> {
        #[cfg(target_os = "linux")]
        {
            use crate::nofollow_fs::file_identity;
            let mut this = self;
            let home = Dir::open_absolute(Path::new("/home/user"))
                .map_err(|error| read_history_error(&this.path, error))?;
            let home_identity = home
                .identity()
                .map_err(|error| read_history_error(&this.path, error))?;
            let identity =
                file_identity(&this.file).map_err(|error| read_history_error(&this.path, error))?;
            identity
                .ensure_same_mount(home_identity)
                .map_err(|error| read_history_error(&this.path, error))?;
            let parent_identity = this
                .location
                .parent
                .identity()
                .map_err(|error| read_history_error(&this.path, error))?;
            parent_identity
                .ensure_same_mount(home_identity)
                .map_err(|error| read_history_error(&this.path, error))?;
            let before = this
                .file
                .metadata()
                .map_err(|error| read_history_error(&this.path, error))?;

            let (digest, sqlite_sidecars) = if this.is_sqlite {
                let Some(db_page_size) = read_sqlite_db_header(&mut this.file) else {
                    return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                        "retained Antigravity SQLite session history header is invalid".into(),
                    )));
                };
                let mut wal = open_optional_sqlite_sidecar(
                    &this.location.parent,
                    &this.location.leaf_name,
                    "-wal",
                    home_identity,
                    &this.path,
                )?;
                let mut journal = open_optional_sqlite_sidecar(
                    &this.location.parent,
                    &this.location.leaf_name,
                    "-journal",
                    home_identity,
                    &this.path,
                )?;
                let shm = open_optional_sqlite_sidecar(
                    &this.location.parent,
                    &this.location.leaf_name,
                    "-shm",
                    home_identity,
                    &this.path,
                )?;
                if let Some(ref mut wal_sidecar) = wal
                    && !is_valid_sqlite_wal_header(&mut wal_sidecar.file, db_page_size)
                {
                    return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                        "retained Antigravity SQLite WAL header is invalid".into(),
                    )));
                }
                let db_len = before.len();
                let wal_len = wal.as_ref().map_or(0, |sidecar| sidecar.metadata.len());
                let journal_len = journal.as_ref().map_or(0, |sidecar| sidecar.metadata.len());
                let total_len = db_len
                    .checked_add(wal_len)
                    .and_then(|total| total.checked_add(journal_len))
                    .ok_or(SessionHistoryDigestError::ExceedsMaxBytes)?;
                if total_len > max_bytes {
                    return Err(SessionHistoryDigestError::ExceedsMaxBytes);
                }
                let digest = if wal_len == 0 && journal_len == 0 {
                    let file = this
                        .file
                        .try_clone()
                        .map_err(|error| read_history_error(&this.path, error))?;
                    DecodedSessionHistoryReader::open(this.path.clone(), file, max_bytes)?
                        .digest(max_bytes)?
                } else {
                    let mut hasher = Sha256::new();
                    hasher.update(SQLITE_RETAINED_DIGEST_DOMAIN);
                    hasher.update(db_len.to_le_bytes());
                    hash_exact_file(&mut this.file, db_len, &this.path, &mut hasher)?;
                    hasher.update(b"-wal\0");
                    hasher.update(wal_len.to_le_bytes());
                    if let Some(ref mut wal_sidecar) = wal
                        && wal_len > 0
                    {
                        hash_exact_file(&mut wal_sidecar.file, wal_len, &this.path, &mut hasher)?;
                    }
                    hasher.update(b"-journal\0");
                    hasher.update(journal_len.to_le_bytes());
                    if let Some(ref mut journal_sidecar) = journal
                        && journal_len > 0
                    {
                        hash_exact_file(
                            &mut journal_sidecar.file,
                            journal_len,
                            &this.path,
                            &mut hasher,
                        )?;
                    }
                    SessionHistoryDigest {
                        size_bytes: total_len,
                        sha256_hex: hex::encode(hasher.finalize()),
                    }
                };
                (digest, Some((wal, journal, shm)))
            } else {
                let file = this
                    .file
                    .try_clone()
                    .map_err(|error| read_history_error(&this.path, error))?;
                let digest = DecodedSessionHistoryReader::open(this.path.clone(), file, max_bytes)?
                    .digest(max_bytes)?;
                (digest, None)
            };

            let current_parent = Dir::open_absolute(&this.location.parent_path)
                .map_err(|error| read_history_error(&this.path, error))?;
            let named = current_parent
                .open_child_file(&this.location.leaf_name)
                .map_err(|error| read_history_error(&this.path, error))?;
            let after = named
                .metadata()
                .map_err(|error| read_history_error(&this.path, error))?;
            if current_parent
                .identity()
                .map_err(|error| read_history_error(&this.path, error))?
                != parent_identity
                || file_identity(&named).map_err(|error| read_history_error(&this.path, error))?
                    != identity
                || !metadata_matches_snapshot(&before, &after)
            {
                return Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                    "retained home history changed during verification".into(),
                )));
            }
            if let Some((wal, journal, shm)) = sqlite_sidecars {
                verify_sqlite_sidecar_unchanged(
                    &current_parent,
                    &this.location.leaf_name,
                    "-wal",
                    wal.as_ref(),
                    &this.path,
                )?;
                verify_sqlite_sidecar_unchanged(
                    &current_parent,
                    &this.location.leaf_name,
                    "-journal",
                    journal.as_ref(),
                    &this.path,
                )?;
                verify_sqlite_sidecar_unchanged(
                    &current_parent,
                    &this.location.leaf_name,
                    "-shm",
                    shm.as_ref(),
                    &this.path,
                )?;
            }
            Ok(digest)
        }
        #[cfg(not(target_os = "linux"))]
        {
            let _ = max_bytes;
            Err(SessionHistoryDigestError::Read(AgentError::Finalization(
                "retained home verification requires descriptor identity".into(),
            )))
        }
    }

    pub(crate) fn encoded_len(&self) -> Result<u64, AgentError> {
        self.file
            .metadata()
            .map(|metadata| metadata.len())
            .map_err(|error| read_history_error(&self.path, error))
    }
}

/// Resolve one canonical framework source and return its already-open regular file.
pub(crate) fn resolve_session_history_from_source(
    source: &SessionHistorySourceRef,
) -> Result<ResolvedSessionHistory, AgentError> {
    match source {
        SessionHistorySourceRef::ClaudeCode {
            config_dir,
            working_dir,
            session_id,
        } => {
            if !is_valid_cli_agent_session_id(session_id) {
                return Err(AgentError::Finalization(
                    "Invalid Claude session history source".to_string(),
                ));
            }
            let config_dir = validated_absolute_source_path(config_dir)?;
            let working_dir = validated_absolute_source_path(working_dir)?;
            let project_name = working_dir
                .strip_prefix("/")
                .map_err(|_| {
                    AgentError::Finalization(
                        "Invalid Claude session history working directory".to_string(),
                    )
                })?
                .to_string_lossy()
                .replace('/', "-");
            let project_dir = format!("-{project_name}");
            let leaf = format!("{session_id}.jsonl");
            open_exact_session_history(&config_dir, &["projects", &project_dir], OsStr::new(&leaf))
        }
        SessionHistorySourceRef::Codex {
            sessions_dir,
            thread_id,
        } => {
            let sessions_dir = validated_absolute_source_path(sessions_dir)?;
            let Some(session) = resolve_codex_session_history(&sessions_dir, thread_id)? else {
                return Err(codex_session_not_found_error(&sessions_dir));
            };
            #[cfg(target_os = "linux")]
            {
                Ok(session.into_resolved())
            }
            #[cfg(not(target_os = "linux"))]
            {
                let _ = session;
                Err(AgentError::Finalization(
                    "Safe session history resolution is unsupported on this platform".to_string(),
                ))
            }
        }
        SessionHistorySourceRef::Pi {
            session_path,
            session_id,
        } => {
            if !crate::session_metadata::is_pi_session_history_path(session_path, session_id) {
                return Err(AgentError::Finalization(
                    "Invalid Pi session history source".to_string(),
                ));
            }
            let path = Path::new(session_path);
            let parent = path.parent().ok_or_else(|| {
                AgentError::Finalization("Invalid Pi session history source".to_string())
            })?;
            let leaf = path.file_name().ok_or_else(|| {
                AgentError::Finalization("Invalid Pi session history source".to_string())
            })?;
            open_exact_session_history(parent, &[], leaf)
        }
        SessionHistorySourceRef::Antigravity {
            conversations_dir,
            session_id,
        } => {
            if !is_valid_cli_agent_session_id(session_id) {
                return Err(AgentError::Finalization(
                    "Invalid Antigravity session history source".to_string(),
                ));
            }
            let conversations_dir = validated_absolute_source_path(conversations_dir)?;
            let leaf = format!("{session_id}.db");
            let mut resolved =
                open_exact_session_history(&conversations_dir, &[], OsStr::new(&leaf))?;
            resolved.is_sqlite = true;
            Ok(resolved)
        }
    }
}

fn validated_absolute_source_path(value: &str) -> Result<PathBuf, AgentError> {
    let path = Path::new(value);
    if !path.is_absolute()
        || path.components().any(|component| {
            !matches!(
                component,
                std::path::Component::RootDir | std::path::Component::Normal(_)
            )
        })
    {
        return Err(AgentError::Finalization(
            "Session history source path is not canonical absolute path".to_string(),
        ));
    }
    Ok(path.to_path_buf())
}

#[cfg(target_os = "linux")]
fn open_exact_session_history(
    root: &Path,
    directories: &[&str],
    leaf_name: &OsStr,
) -> Result<ResolvedSessionHistory, AgentError> {
    let mut parent = Dir::open_absolute(root).map_err(|error| read_history_error(root, error))?;
    let mut path = root.to_path_buf();
    for directory in directories {
        path.push(directory);
        parent = parent
            .open_child_dir(OsStr::new(directory))
            .map_err(|error| read_history_error(&path, error))?;
    }
    path.push(leaf_name);
    let file = parent
        .open_child_file(leaf_name)
        .map_err(|error| read_history_error(&path, error))?;
    let metadata = file
        .metadata()
        .map_err(|error| read_history_error(&path, error))?;
    if !metadata.file_type().is_file() {
        return Err(AgentError::SessionHistoryNotRegular { path });
    }
    Ok(ResolvedSessionHistory {
        location: SessionHistoryLocation {
            parent,
            parent_path: path.parent().unwrap_or(root).to_path_buf(),
            leaf_name: leaf_name.to_os_string(),
        },
        path,
        file,
        is_zstd: false,
        is_sqlite: false,
    })
}

#[cfg(not(target_os = "linux"))]
fn open_exact_session_history(
    root: &Path,
    _directories: &[&str],
    _leaf_name: &OsStr,
) -> Result<ResolvedSessionHistory, AgentError> {
    Err(AgentError::Finalization(format!(
        "Safe session history resolution is unsupported on this platform: {}",
        root.display()
    )))
}

#[derive(Debug)]
pub(crate) enum SessionHistoryDigestError {
    Read(AgentError),
    ExceedsMaxBytes,
}

impl From<AgentError> for SessionHistoryDigestError {
    fn from(error: AgentError) -> Self {
        Self::Read(error)
    }
}

fn read_open_codex_content_bounded(
    path: PathBuf,
    mut file: File,
    is_zstd: bool,
    max_bytes: u64,
) -> Result<SessionHistoryContent, AgentError> {
    file.rewind()
        .map_err(|error| read_history_error(&path, error))?;
    let source_len = file
        .metadata()
        .map_err(|error| read_history_error(&path, error))?
        .len();
    if is_zstd {
        if source_len <= max_bytes {
            let encoded = read_zstd_encoded_session_history(file, &path, max_bytes)?;
            return Ok(SessionHistoryContent::CodexZstd { encoded });
        }
    } else if source_len > max_bytes {
        return Err(session_history_exceeds_max_error(max_bytes));
    }

    DecodedSessionHistoryReader::open(path, file, max_bytes)?
        .read(Some(max_bytes))
        .map(SessionHistoryContent::Decoded)
}

fn resolve_codex_session_history(
    sessions_dir: &Path,
    thread_id: &str,
) -> Result<Option<ResolvedCodexSession>, AgentError> {
    let Some(id_norm) = codex_thread_id_filename_key(thread_id) else {
        return Ok(None);
    };
    if !codex_sessions_parent_is_usable(sessions_dir)? {
        return Ok(None);
    }
    resolve_codex_session_history_impl(sessions_dir, &id_norm)
}

fn codex_sessions_parent_is_usable(sessions_dir: &Path) -> Result<bool, AgentError> {
    let Some(parent) = sessions_dir.parent() else {
        return Ok(true);
    };
    if parent.as_os_str().is_empty() {
        return Ok(true);
    }
    match std::fs::symlink_metadata(parent) {
        Ok(metadata) => Ok(metadata.file_type().is_dir()),
        Err(err) if should_skip_unusable_codex_entry(&err) => Ok(false),
        Err(err) => Err(read_history_error(parent, err)),
    }
}

fn resolve_codex_session_history_impl(
    sessions_dir: &Path,
    id_norm: &str,
) -> Result<Option<ResolvedCodexSession>, AgentError> {
    let Some(root) = CodexSessionDir::open_root(sessions_dir)? else {
        return Ok(None);
    };
    let mut found = None;
    let mut budget = CodexSessionLookupBudget::new();
    scan_codex_session_entries(
        &root,
        root.path(),
        Some(CodexSessionDateLevel::Year),
        id_norm,
        &mut found,
        &mut budget,
    )?;
    Ok(found)
}

fn codex_session_not_found_error(sessions_dir: &Path) -> AgentError {
    AgentError::SessionHistoryMissing {
        root: sessions_dir.to_path_buf(),
    }
}

fn scan_codex_session_entries(
    dir: &CodexSessionDir,
    root_path: &Path,
    date_level: Option<CodexSessionDateLevel>,
    id_norm: &str,
    found: &mut Option<ResolvedCodexSession>,
    budget: &mut CodexSessionLookupBudget,
) -> Result<(), AgentError> {
    let entries = match dir.read_dir() {
        Ok(entries) => entries,
        Err(err) if should_skip_unusable_codex_entry(&err) => return Ok(()),
        Err(err) => return Err(read_history_error(dir.path(), err)),
    };

    for entry in entries {
        let entry = match entry {
            Ok(entry) => entry,
            Err(err) if should_skip_unusable_codex_entry(&err) => continue,
            Err(err) => return Err(read_history_error(dir.path(), err)),
        };
        budget.inspect_entry()?;

        let name = entry.file_name();
        let path = dir.child_path(&name);
        let file_type = match entry.file_type() {
            Ok(file_type) => file_type,
            Err(err) if should_skip_unusable_codex_entry(&err) => continue,
            Err(err) => return Err(read_history_error(&path, err)),
        };
        // No date level remains only inside an already validated day directory.
        match date_level {
            Some(level) if file_type.is_dir() && level.matches(&name) => {
                let child = match dir.open_child_dir(&name) {
                    Ok(child) => child,
                    Err(err) if should_skip_unusable_codex_entry(&err) => continue,
                    Err(err) => return Err(read_history_error(&path, err)),
                };
                scan_codex_session_entries(
                    &child,
                    root_path,
                    level.next(),
                    id_norm,
                    found,
                    budget,
                )?;
            }
            None if file_type.is_file() && codex_session_filename_matches(&name, id_norm) => {
                let Some(session) = dir.resolve_leaf_file(&name, path)? else {
                    continue;
                };
                if found.is_some() {
                    return Err(duplicate_codex_session_error(root_path));
                }
                *found = Some(session);
            }
            _ => {}
        }
    }

    Ok(())
}

struct CodexSessionDir {
    path: PathBuf,
    #[cfg(target_os = "linux")]
    dir: Dir,
}

impl CodexSessionDir {
    fn open_root(path: &Path) -> Result<Option<Self>, AgentError> {
        Self::open_root_impl(path)
    }

    #[cfg(target_os = "linux")]
    fn open_root_impl(path: &Path) -> Result<Option<Self>, AgentError> {
        match Dir::open_absolute(path) {
            Ok(dir) => Ok(Some(Self {
                path: path.to_path_buf(),
                dir,
            })),
            Err(err) if should_skip_unusable_codex_entry(&err) => Ok(None),
            Err(err) => Err(read_history_error(path, err)),
        }
    }

    #[cfg(not(target_os = "linux"))]
    fn open_root_impl(path: &Path) -> Result<Option<Self>, AgentError> {
        Err(AgentError::Finalization(format!(
            "Safe session history resolution is unsupported on this platform: {}",
            path.display()
        )))
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn child_path(&self, name: &OsStr) -> PathBuf {
        self.path.join(Path::new(name))
    }

    #[cfg(target_os = "linux")]
    fn read_dir(&self) -> io::Result<std::fs::ReadDir> {
        self.dir.read_dir()
    }

    #[cfg(not(target_os = "linux"))]
    fn read_dir(&self) -> io::Result<std::fs::ReadDir> {
        std::fs::read_dir(&self.path)
    }

    #[cfg(target_os = "linux")]
    fn open_child_dir(&self, name: &OsStr) -> io::Result<Self> {
        let dir = self.dir.open_child_dir(name)?;
        Ok(Self {
            path: self.child_path(name),
            dir,
        })
    }

    #[cfg(not(target_os = "linux"))]
    fn open_child_dir(&self, name: &OsStr) -> io::Result<Self> {
        Ok(Self {
            path: self.child_path(name),
        })
    }

    #[cfg(target_os = "linux")]
    fn resolve_leaf_file(
        &self,
        name: &OsStr,
        path: PathBuf,
    ) -> Result<Option<ResolvedCodexSession>, AgentError> {
        let file = match self.dir.open_child_file(name) {
            Ok(file) => file,
            Err(err) if should_skip_unusable_codex_entry(&err) => return Ok(None),
            Err(err) => return Err(read_history_error(&path, err)),
        };
        let metadata = file
            .metadata()
            .map_err(|err| read_history_error(&path, err))?;
        if !metadata.file_type().is_file() {
            return Ok(None);
        }
        let parent = self
            .dir
            .try_clone()
            .map_err(|err| read_history_error(&path, err))?;
        Ok(Some(ResolvedCodexSession {
            path,
            file,
            parent,
            leaf_name: name.to_os_string(),
        }))
    }

    #[cfg(not(target_os = "linux"))]
    fn resolve_leaf_file(
        &self,
        _name: &OsStr,
        path: PathBuf,
    ) -> Result<Option<ResolvedCodexSession>, AgentError> {
        Ok(Some(ResolvedCodexSession { path }))
    }
}

#[derive(Clone, Copy)]
enum CodexSessionDateLevel {
    Year,
    Month,
    Day,
}

impl CodexSessionDateLevel {
    fn matches(self, name: &OsStr) -> bool {
        match self {
            Self::Year => is_codex_session_year_dir_name(name),
            Self::Month => is_codex_session_month_dir_name(name),
            Self::Day => is_codex_session_day_dir_name(name),
        }
    }

    fn next(self) -> Option<Self> {
        match self {
            Self::Year => Some(Self::Month),
            Self::Month => Some(Self::Day),
            Self::Day => None,
        }
    }
}

struct ResolvedCodexSession {
    path: PathBuf,
    #[cfg(target_os = "linux")]
    file: File,
    #[cfg(target_os = "linux")]
    parent: Dir,
    #[cfg(target_os = "linux")]
    leaf_name: OsString,
}

impl ResolvedCodexSession {
    fn is_zstd(&self) -> bool {
        is_zstd_session_history(&self.path)
    }

    #[cfg(target_os = "linux")]
    fn into_resolved(self) -> ResolvedSessionHistory {
        let is_zstd = self.is_zstd();
        let Self {
            path,
            file,
            parent,
            leaf_name,
        } = self;
        ResolvedSessionHistory {
            location: SessionHistoryLocation {
                parent,
                parent_path: path
                    .parent()
                    .map(Path::to_path_buf)
                    .unwrap_or_else(|| path.clone()),
                leaf_name,
            },
            path,
            file,
            is_zstd,
            is_sqlite: false,
        }
    }
}

fn read_zstd_encoded_session_history(
    file: File,
    path: &Path,
    max_encoded_bytes: u64,
) -> Result<Vec<u8>, AgentError> {
    let mut bytes = Vec::new();
    file.take(max_encoded_bytes.saturating_add(1))
        .read_to_end(&mut bytes)
        .map_err(|error| read_history_error(path, error))?;
    if bytes.len() as u64 > max_encoded_bytes {
        return Err(session_history_exceeds_max_error(max_encoded_bytes));
    }
    Ok(bytes)
}

struct CodexSessionLookupBudget {
    inspected_entries: usize,
}

impl CodexSessionLookupBudget {
    fn new() -> Self {
        Self {
            inspected_entries: 0,
        }
    }

    fn inspect_entry(&mut self) -> Result<(), AgentError> {
        self.inspected_entries += 1;
        if self.inspected_entries > CODEX_SESSION_LOOKUP_SCAN_BUDGET {
            return Err(AgentError::SessionHistoryLookupBudgetExceeded { framework: "Codex" });
        }
        Ok(())
    }
}

fn duplicate_codex_session_error(root: &Path) -> AgentError {
    AgentError::SessionHistoryAmbiguous {
        root: root.to_path_buf(),
    }
}

fn codex_session_filename_matches(name: &OsStr, id_norm: &str) -> bool {
    let name = name.to_string_lossy();
    if !(name.ends_with(".jsonl") || name.ends_with(".jsonl.zst")) {
        return false;
    }

    let name_norm = name.replace('-', "").to_ascii_lowercase();
    name_norm.contains(id_norm)
}

fn is_codex_session_year_dir_name(name: &OsStr) -> bool {
    let Some(name) = name.to_str() else {
        return false;
    };
    name.len() == 4 && name.bytes().all(|byte| byte.is_ascii_digit())
}

fn is_codex_session_month_dir_name(name: &OsStr) -> bool {
    is_numeric_codex_session_date_component(name, 2, 1, 12)
}

fn is_codex_session_day_dir_name(name: &OsStr) -> bool {
    is_numeric_codex_session_date_component(name, 2, 1, 31)
}

fn is_numeric_codex_session_date_component(name: &OsStr, len: usize, min: u8, max: u8) -> bool {
    let Some(name) = name.to_str() else {
        return false;
    };
    if name.len() != len || !name.bytes().all(|byte| byte.is_ascii_digit()) {
        return false;
    }
    let Ok(value) = name.parse::<u8>() else {
        return false;
    };
    (min..=max).contains(&value)
}

fn should_skip_unusable_codex_entry(err: &io::Error) -> bool {
    matches!(
        err.kind(),
        io::ErrorKind::NotFound | io::ErrorKind::NotADirectory
    ) || is_filesystem_loop_error(err)
}

#[cfg(target_os = "linux")]
fn is_filesystem_loop_error(err: &io::Error) -> bool {
    err.raw_os_error() == Some(libc::ELOOP)
}

#[cfg(not(target_os = "linux"))]
fn is_filesystem_loop_error(_: &io::Error) -> bool {
    false
}

fn read_history_error(_path: &Path, source: io::Error) -> AgentError {
    AgentError::SessionHistoryRead(source)
}

struct EncodedSessionHistoryReader {
    reader: io::Take<File>,
    max_bytes: u64,
}

impl Read for EncodedSessionHistoryReader {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        if buffer.is_empty() {
            return Ok(0);
        }
        if self.reader.limit() > 0 {
            return self.reader.read(buffer);
        }
        // Take alone would fabricate EOF and could accept a complete frame with
        // trailing skippable data. Probe real EOF without traversing that tail.
        if self.reader.get_mut().read(&mut [0])? == 0 {
            Ok(0)
        } else {
            Err(io::Error::other(
                AgentError::SessionHistoryEncodedTooLarge {
                    max_bytes: self.max_bytes,
                },
            ))
        }
    }
}

enum DecodedSessionHistoryReader {
    Plain { path: PathBuf, reader: File },
    Zstd(zstd::stream::read::Decoder<'static, BufReader<EncodedSessionHistoryReader>>),
}

impl DecodedSessionHistoryReader {
    fn open(path: PathBuf, file: File, max_bytes: u64) -> Result<Self, AgentError> {
        if is_zstd_session_history(&path) {
            let max_encoded_bytes =
                max_bytes.saturating_add(SESSION_HISTORY_ENCODED_OVERHEAD_BYTES);
            let source_len = file
                .metadata()
                .map_err(|error| read_history_error(&path, error))?
                .len();
            if source_len > max_encoded_bytes {
                return Err(AgentError::SessionHistoryEncodedTooLarge {
                    max_bytes: max_encoded_bytes,
                });
            }
            let reader = EncodedSessionHistoryReader {
                reader: file.take(max_encoded_bytes),
                max_bytes: max_encoded_bytes,
            };
            let decoder =
                zstd::stream::read::Decoder::new(reader).map_err(zstd_session_history_error)?;
            return Ok(Self::Zstd(decoder));
        }

        Ok(Self::Plain { path, reader: file })
    }

    fn read(self, max_bytes: Option<u64>) -> Result<Vec<u8>, AgentError> {
        match self {
            Self::Plain { path, reader } => {
                read_history_reader(reader, max_bytes, |e| read_history_error(&path, e))
            }
            Self::Zstd(reader) => {
                read_history_reader(reader, max_bytes, zstd_session_history_error)
            }
        }
    }

    fn digest(self, max_bytes: u64) -> Result<SessionHistoryDigest, SessionHistoryDigestError> {
        match self {
            Self::Plain { path, reader } => {
                digest_history_reader(reader, max_bytes, |e| read_history_error(&path, e))
            }
            Self::Zstd(reader) => {
                digest_history_reader(reader, max_bytes, zstd_session_history_error)
            }
        }
    }
}

fn zstd_session_history_error(source: io::Error) -> AgentError {
    if let Some(AgentError::SessionHistoryEncodedTooLarge { max_bytes }) = source
        .get_ref()
        .and_then(|error| error.downcast_ref::<AgentError>())
    {
        return AgentError::SessionHistoryEncodedTooLarge {
            max_bytes: *max_bytes,
        };
    }
    AgentError::Finalization(format!(
        "Failed to decompress zstd session history: {source}"
    ))
}

fn is_zstd_session_history(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("zst"))
}

fn read_history_reader(
    mut reader: impl Read,
    max_bytes: Option<u64>,
    map_error: impl Fn(io::Error) -> AgentError,
) -> Result<Vec<u8>, AgentError> {
    let mut bytes = Vec::new();
    match decoded_read_limit(max_bytes) {
        Some(limit) => reader.by_ref().take(limit).read_to_end(&mut bytes),
        None => reader.read_to_end(&mut bytes),
    }
    .map_err(map_error)?;
    if let Some(max_bytes) = max_bytes
        && bytes.len() as u64 > max_bytes
    {
        return Err(session_history_exceeds_max_error(max_bytes));
    }
    Ok(bytes)
}

fn decoded_read_limit(max_bytes: Option<u64>) -> Option<u64> {
    // `u64::MAX` cannot be exceeded by an in-memory Vec on supported targets,
    // so there is no extra probe byte to read for that cap.
    max_bytes.and_then(|max_bytes| max_bytes.checked_add(1))
}

fn digest_history_reader(
    mut reader: impl Read,
    max_bytes: u64,
    map_error: impl Fn(io::Error) -> AgentError,
) -> Result<SessionHistoryDigest, SessionHistoryDigestError> {
    let mut hasher = Sha256::new();
    let mut size_bytes = 0u64;
    let mut buffer = [0u8; 8192];

    loop {
        let bytes_read = reader
            .read(&mut buffer)
            .map_err(|error| SessionHistoryDigestError::Read(map_error(error)))?;
        if bytes_read == 0 {
            break;
        }
        size_bytes = size_bytes
            .checked_add(bytes_read as u64)
            .ok_or(SessionHistoryDigestError::ExceedsMaxBytes)?;
        if size_bytes > max_bytes {
            return Err(SessionHistoryDigestError::ExceedsMaxBytes);
        }
        let chunk = buffer.get(..bytes_read).ok_or_else(|| {
            SessionHistoryDigestError::Read(map_error(io::Error::other(
                "session history reader returned more bytes than the provided buffer",
            )))
        })?;
        hasher.update(chunk);
    }

    Ok(SessionHistoryDigest {
        size_bytes,
        sha256_hex: hex::encode(hasher.finalize()),
    })
}

#[cfg(test)]
mod tests;

#[cfg(all(test, target_os = "linux"))]
pub(crate) use tests::{test_sqlite_db_bytes, test_sqlite_wal_bytes};
