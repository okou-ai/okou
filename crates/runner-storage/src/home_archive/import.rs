//! Offline Home archive validator, staging unpacker, and atomic ext4/directory publisher.

use std::cell::Cell;
use std::collections::{BTreeMap, BTreeSet};
use std::ffi::{CString, OsStr};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Component, Path, PathBuf};
use std::process::{Command, Stdio};
use std::rc::Rc;
use std::time::{Duration, Instant};

use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::discover_session_sources;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use rustix::fs::{AtFlags, Gid, Mode, RenameFlags, Timespec, Timestamps, Uid};
use sha2::{Digest, Sha256};

use super::HomeArchiveError;
use super::ext4::is_antigravity_transient_sidecar;
use super::format::{
    CanonicalEntryKind, CanonicalEntryRecord, CleanupTempDir, EntriesHasher,
    HOME_ARCHIVE_HEADER_ENTRY, HOME_ARCHIVE_HOME_FORMAT_VERSION, HOME_ARCHIVE_HOME_LAYOUT,
    HOME_ARCHIVE_MANIFEST_ENTRY, HOME_ARCHIVE_PAYLOAD_PREFIX, HOME_ARCHIVE_VERSION,
    HomeArchiveHeader, HomeArchiveManifest, HomeBackupKind, HomeImportLimits, HomeOwnerPolicy,
    MAX_HOME_ARCHIVE_HEADER_BYTES, MAX_HOME_ARCHIVE_MANIFEST_BYTES,
    MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG, ValidatedHomeImport,
};
use super::policy::{
    check_mode_and_owner, is_managed_excluded_path, validate_home_relative_path,
    validate_symlink_target,
};
use super::sparse::{
    PaxSparseHeader, parse_decimal_u64, read_pax_sparse_map, unpack_sparse_segments,
};

const TAR_BLOCK_BYTES: usize = 512;
const COPY_BUF_BYTES: usize = 64 * 1024;
const MKFS_TIMEOUT: Duration = Duration::from_secs(120);

/// Parameters controlling offline Home archive validation and import.
#[derive(Clone, Debug)]
pub struct HomeImportRequest {
    /// Expected predecessor Run UUID; must match the archive's embedded `sourceRunId`.
    pub expected_source_run_id: RunId,
    /// Optional required backup kind (`Full` or `Session`).
    pub expected_kind: Option<HomeBackupKind>,
    /// Required POSIX UID/GID enforced across all imported Home entries.
    pub owner_policy: HomeOwnerPolicy,
    /// Resource limits enforced while decoding and unpacking an untrusted archive.
    pub limits: HomeImportLimits,
    /// Local trusted scratch directory where the archive is staged and verified before publication.
    pub scratch_dir: PathBuf,
}

#[derive(Clone, Copy)]
enum LimitKind {
    Compressed,
    Decompressed,
}

struct CompressedLimitReader<R> {
    inner: R,
    remaining: u64,
    limit_hit: Rc<Cell<Option<LimitKind>>>,
}

impl<R> CompressedLimitReader<R> {
    fn new(inner: R, limit: u64, limit_hit: Rc<Cell<Option<LimitKind>>>) -> Self {
        Self {
            inner,
            remaining: limit,
            limit_hit,
        }
    }
}

impl<R: Read> Read for CompressedLimitReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.remaining == 0 {
            let mut extra = [0u8; 1];
            if self.inner.read(&mut extra)? == 0 {
                return Ok(0);
            }
            self.limit_hit.set(Some(LimitKind::Compressed));
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "home archive exceeds compressed byte limit",
            ));
        }
        let allowed = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..allowed)
            .ok_or_else(|| io::Error::other("compressed limit slice"))?;
        let n = self.inner.read(slice)?;
        self.remaining -= n as u64;
        Ok(n)
    }
}

struct DecompressedLimitReader<R> {
    inner: R,
    remaining: u64,
    limit_hit: Rc<Cell<Option<LimitKind>>>,
}

impl<R> DecompressedLimitReader<R> {
    fn new(inner: R, limit: u64, limit_hit: Rc<Cell<Option<LimitKind>>>) -> Self {
        Self {
            inner,
            remaining: limit,
            limit_hit,
        }
    }

    fn into_inner(self) -> R {
        self.inner
    }
}

impl<R: Read> Read for DecompressedLimitReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.remaining == 0 {
            let mut extra = [0u8; 1];
            if self.inner.read(&mut extra)? == 0 {
                return Ok(0);
            }
            self.limit_hit.set(Some(LimitKind::Decompressed));
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "home archive exceeds decompressed byte limit",
            ));
        }
        let allowed = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..allowed)
            .ok_or_else(|| io::Error::other("decompressed limit slice"))?;
        let n = self.inner.read(slice)?;
        self.remaining -= n as u64;
        Ok(n)
    }
}

struct PrefixReader<R> {
    prefix: io::Cursor<[u8; TAR_BLOCK_BYTES]>,
    inner: R,
}

impl<R> PrefixReader<R> {
    fn new(prefix: [u8; TAR_BLOCK_BYTES], inner: R) -> Self {
        Self {
            prefix: io::Cursor::new(prefix),
            inner,
        }
    }

    fn into_inner(self) -> R {
        self.inner
    }
}

impl<R: Read> Read for PrefixReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.prefix.read(buf)?;
        if n == 0 { self.inner.read(buf) } else { Ok(n) }
    }
}

#[derive(Default)]
struct ParsedPax {
    path: Option<Vec<u8>>,
    linkpath: Option<Vec<u8>>,
    size: Option<u64>,
    mtime: Option<(i64, u32)>,
    uid: Option<u32>,
    gid: Option<u32>,
    sparse: Option<PaxSparseHeader>,
}

/// Validate and unpack an untrusted offline Home archive into a private temporary directory.
///
/// Dropping the returned [`ValidatedHomeImport`] deletes the staged Home automatically.
/// Any validation failure removes the staging tree before returning.
pub fn import_home_archive_to_staged_home<R: Read>(
    reader: R,
    request: &HomeImportRequest,
) -> Result<ValidatedHomeImport, HomeArchiveError> {
    let limit_hit = Rc::new(Cell::new(None));
    let compressed = CompressedLimitReader::new(
        reader,
        request.limits.max_compressed_bytes,
        Rc::clone(&limit_hit),
    );
    let mut decoder = zstd::stream::read::Decoder::new(compressed)
        .map_err(|error| map_read_error(error, &limit_hit, "init zstd decoder"))?;
    decoder
        .window_log_max(MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG)
        .map_err(|error| map_read_error(error, &limit_hit, "configure zstd window limit"))?;
    let decoder = decoder.single_frame();
    let mut decompressed = DecompressedLimitReader::new(
        decoder,
        request.limits.max_decompressed_bytes,
        Rc::clone(&limit_hit),
    );

    // Inspect raw entry #0 before tar parses any extension headers (blocks leading PAX/GNU indirection).
    let mut first_block = [0u8; TAR_BLOCK_BYTES];
    decompressed
        .read_exact(&mut first_block)
        .map_err(|error| map_read_error(error, &limit_hit, "read leading tar header"))?;
    validate_first_header_block(&first_block)?;

    let mut archive = tar::Archive::new(PrefixReader::new(first_block, decompressed));
    let staged_home = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create import staging dir: {error}")))?;
    let staged_root_dir = Dir::open(staged_home.path())
        .map_err(|error| HomeArchiveError::Io(format!("open import staging dir: {error}")))?;

    let header: HomeArchiveHeader;
    let manifest: HomeArchiveManifest;
    let mut entries_hasher = EntriesHasher::new();
    let mut seen_paths: BTreeSet<PathBuf> = BTreeSet::new();
    let mut seen_dirs: BTreeSet<PathBuf> = BTreeSet::new();
    let mut extracted_regular_digests: BTreeMap<PathBuf, (u64, String)> = BTreeMap::new();
    let mut extracted_regular_or_sparse: BTreeSet<PathBuf> = BTreeSet::new();
    let mut extracted_sparse_files: BTreeSet<PathBuf> = BTreeSet::new();
    let mut pending_dir_attrs: Vec<(PathBuf, u32, i64, u32)> = Vec::new();

    {
        let mut entries = archive
            .entries()
            .map_err(|error| map_read_error(error, &limit_hit, "iterate tar entries"))?;

        // Entry #0: meta/header.json
        let mut header_entry = entries
            .next()
            .ok_or_else(|| HomeArchiveError::CorruptArchive("home archive is empty".into()))?
            .map_err(|error| map_read_error(error, &limit_hit, "read header entry"))?;
        reject_any_pax(&mut header_entry, "meta/header.json")?;
        if header_entry.header().entry_type() != tar::EntryType::Regular
            || header_entry.path_bytes().as_ref() != HOME_ARCHIVE_HEADER_ENTRY.as_bytes()
        {
            return Err(HomeArchiveError::CorruptArchive(
                "first entry must be meta/header.json".into(),
            ));
        }
        let header_size = header_entry.size();
        if header_size == 0 || header_size > MAX_HOME_ARCHIVE_HEADER_BYTES {
            return Err(HomeArchiveError::CorruptArchive(
                "meta/header.json size out of bounds".into(),
            ));
        }
        let mut header_bytes = vec![0u8; usize::try_from(header_size).unwrap_or(0)];
        header_entry
            .read_exact(&mut header_bytes)
            .map_err(|error| map_read_error(error, &limit_hit, "read meta/header.json"))?;
        header = serde_json::from_slice(&header_bytes).map_err(|error| {
            HomeArchiveError::CorruptArchive(format!("parse meta/header.json: {error}"))
        })?;
        validate_header(&header, request)?;

        // Payload entries followed by final meta/manifest.json
        let mut parsed_manifest: Option<HomeArchiveManifest> = None;

        for next_entry in &mut entries {
            let mut entry =
                next_entry.map_err(|error| map_read_error(error, &limit_hit, "read tar entry"))?;

            if parsed_manifest.is_some() {
                return Err(HomeArchiveError::CorruptArchive(
                    "unexpected tar entry after meta/manifest.json".into(),
                ));
            }

            let entry_type = entry.header().entry_type();
            if entry.path_bytes().as_ref() == HOME_ARCHIVE_MANIFEST_ENTRY.as_bytes() {
                reject_any_pax(&mut entry, "meta/manifest.json")?;
                if entry_type != tar::EntryType::Regular {
                    return Err(HomeArchiveError::CorruptArchive(
                        "meta/manifest.json must be a regular file".into(),
                    ));
                }
                let manifest_size = entry.size();
                if manifest_size == 0 || manifest_size > MAX_HOME_ARCHIVE_MANIFEST_BYTES {
                    return Err(HomeArchiveError::CorruptArchive(
                        "meta/manifest.json size out of bounds".into(),
                    ));
                }
                let mut manifest_bytes = vec![0u8; usize::try_from(manifest_size).unwrap_or(0)];
                entry.read_exact(&mut manifest_bytes).map_err(|error| {
                    map_read_error(error, &limit_hit, "read meta/manifest.json")
                })?;
                let decoded: HomeArchiveManifest = serde_json::from_slice(&manifest_bytes)
                    .map_err(|error| {
                        HomeArchiveError::CorruptArchive(format!(
                            "parse meta/manifest.json: {error}"
                        ))
                    })?;
                parsed_manifest = Some(decoded);
                continue;
            }

            if entries_hasher.entry_count >= request.limits.max_entries {
                return Err(HomeArchiveError::LimitExceeded(
                    "home archive exceeds maximum entry count".into(),
                ));
            }

            let pax = parse_entry_pax(&mut entry)?;
            let raw_tar_path = pax
                .path
                .clone()
                .unwrap_or_else(|| entry.path_bytes().into_owned());
            let rel_bytes = raw_tar_path
                .strip_prefix(HOME_ARCHIVE_PAYLOAD_PREFIX.as_bytes())
                .ok_or_else(|| {
                    HomeArchiveError::InvalidPath(format!(
                        "archive entry outside home/ prefix: {}",
                        Path::new(OsStr::from_bytes(&raw_tar_path)).display()
                    ))
                })?;
            let rel_path = validate_home_relative_path(Path::new(OsStr::from_bytes(rel_bytes)))?;

            if is_managed_excluded_path(&rel_path) {
                return Err(HomeArchiveError::ForbiddenPath(format!(
                    "archive contains forbidden managed path {}",
                    rel_path.display()
                )));
            }
            if !seen_paths.insert(rel_path.clone()) {
                return Err(HomeArchiveError::InvalidPath(format!(
                    "duplicate entry path {}",
                    rel_path.display()
                )));
            }

            // Require explicit parent directories to precede their children.
            if let Some(parent) = rel_path.parent()
                && !parent.as_os_str().is_empty()
                && !seen_dirs.contains(parent)
            {
                return Err(HomeArchiveError::InvalidPath(format!(
                    "entry {} missing preceding parent directory entry",
                    rel_path.display()
                )));
            }

            let raw_mode = entry
                .header()
                .mode()
                .map_err(|error| HomeArchiveError::CorruptArchive(format!("read mode: {error}")))?;
            let uid = match pax.uid {
                Some(v) => v,
                None => {
                    let raw = entry.header().uid().map_err(|error| {
                        HomeArchiveError::CorruptArchive(format!("read uid: {error}"))
                    })?;
                    u32::try_from(raw).map_err(|_| {
                        HomeArchiveError::CorruptArchive("tar uid exceeds u32".into())
                    })?
                }
            };
            let gid = match pax.gid {
                Some(v) => v,
                None => {
                    let raw = entry.header().gid().map_err(|error| {
                        HomeArchiveError::CorruptArchive(format!("read gid: {error}"))
                    })?;
                    u32::try_from(raw).map_err(|_| {
                        HomeArchiveError::CorruptArchive("tar gid exceeds u32".into())
                    })?
                }
            };
            let preserved_mode =
                check_mode_and_owner(&rel_path, raw_mode, uid, gid, request.owner_policy)?;

            let (mtime_secs, mtime_nanos) = match pax.mtime {
                Some(v) => v,
                None => {
                    let secs = entry.header().mtime().map_err(|error| {
                        HomeArchiveError::CorruptArchive(format!("read mtime: {error}"))
                    })?;
                    let secs = i64::try_from(secs).map_err(|_| {
                        HomeArchiveError::CorruptArchive("tar mtime exceeds i64".into())
                    })?;
                    (secs, 0)
                }
            };

            let parent_dir = open_staged_parent(&staged_root_dir, &rel_path)?;
            let leaf = rel_path
                .file_name()
                .ok_or_else(|| HomeArchiveError::InvalidPath("missing entry filename".into()))?;

            match entry_type {
                tar::EntryType::Directory => {
                    if pax.sparse.is_some() || pax.linkpath.is_some() || entry.size() != 0 {
                        return Err(HomeArchiveError::CorruptArchive(format!(
                            "directory {} has invalid sparse/link/size metadata",
                            rel_path.display()
                        )));
                    }
                    parent_dir.create_child_dir(leaf).map_err(|error| {
                        HomeArchiveError::Io(format!(
                            "create staged dir {}: {error}",
                            rel_path.display()
                        ))
                    })?;
                    seen_dirs.insert(rel_path.clone());
                    pending_dir_attrs.push((
                        rel_path.clone(),
                        preserved_mode,
                        mtime_secs,
                        mtime_nanos,
                    ));
                    entries_hasher
                        .update(&CanonicalEntryRecord {
                            path: rel_path.as_os_str().as_bytes(),
                            kind: CanonicalEntryKind::Directory,
                            mode: preserved_mode,
                            uid,
                            gid,
                            mtime_secs,
                            mtime_nanos,
                            logical_size: 0,
                            stored_size: 0,
                            content_or_target: &[],
                        })
                        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
                }
                tar::EntryType::Regular => {
                    if pax.linkpath.is_some() {
                        return Err(HomeArchiveError::CorruptArchive(format!(
                            "regular file {} has linkpath PAX attribute",
                            rel_path.display()
                        )));
                    }
                    let entry_payload_size = pax.size.unwrap_or_else(|| entry.size());
                    if entry_payload_size != entry.size() {
                        return Err(HomeArchiveError::CorruptArchive(format!(
                            "regular file {} PAX size mismatches header size",
                            rel_path.display()
                        )));
                    }

                    if let Some(sparse) = pax.sparse {
                        if header.backup_kind == HomeBackupKind::Session {
                            return Err(HomeArchiveError::UnsupportedEntry(
                                "sparse entries are forbidden in session-only archives".into(),
                            ));
                        }
                        if sparse.name != raw_tar_path {
                            return Err(HomeArchiveError::CorruptArchive(format!(
                                "GNU.sparse.name mismatch on {}",
                                rel_path.display()
                            )));
                        }
                        let (segments, _map_bytes, data_bytes) =
                            read_pax_sparse_map(&mut entry, sparse.real_size, entry_payload_size)
                                .map_err(|err| classify_limit_override(err, &limit_hit))?;
                        check_byte_budgets(
                            &entries_hasher,
                            sparse.real_size,
                            data_bytes,
                            request.limits,
                        )?;
                        let mut file = parent_dir.create_child_file(leaf).map_err(|error| {
                            HomeArchiveError::Io(format!(
                                "create staged sparse file {}: {error}",
                                rel_path.display()
                            ))
                        })?;
                        let digest = unpack_sparse_segments(
                            &mut entry,
                            &mut file,
                            sparse.real_size,
                            &segments,
                        )
                        .map_err(|err| classify_limit_override(err, &limit_hit))?;
                        apply_file_mode_and_mtime(&file, preserved_mode, mtime_secs, mtime_nanos)?;
                        extracted_sparse_files.insert(rel_path.clone());
                        extracted_regular_or_sparse.insert(rel_path.clone());
                        entries_hasher
                            .update(&CanonicalEntryRecord {
                                path: rel_path.as_os_str().as_bytes(),
                                kind: CanonicalEntryKind::SparseRegular,
                                mode: preserved_mode,
                                uid,
                                gid,
                                mtime_secs,
                                mtime_nanos,
                                logical_size: sparse.real_size,
                                stored_size: data_bytes,
                                content_or_target: &digest,
                            })
                            .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
                    } else {
                        check_byte_budgets(
                            &entries_hasher,
                            entry_payload_size,
                            entry_payload_size,
                            request.limits,
                        )?;
                        let mut file = parent_dir.create_child_file(leaf).map_err(|error| {
                            HomeArchiveError::Io(format!(
                                "create staged file {}: {error}",
                                rel_path.display()
                            ))
                        })?;
                        let digest = copy_exact_and_hash(
                            &mut entry,
                            &mut file,
                            entry_payload_size,
                            &limit_hit,
                        )?;
                        apply_file_mode_and_mtime(&file, preserved_mode, mtime_secs, mtime_nanos)?;
                        extracted_regular_digests
                            .insert(rel_path.clone(), (entry_payload_size, hex::encode(digest)));
                        extracted_regular_or_sparse.insert(rel_path.clone());
                        entries_hasher
                            .update(&CanonicalEntryRecord {
                                path: rel_path.as_os_str().as_bytes(),
                                kind: CanonicalEntryKind::Regular,
                                mode: preserved_mode,
                                uid,
                                gid,
                                mtime_secs,
                                mtime_nanos,
                                logical_size: entry_payload_size,
                                stored_size: entry_payload_size,
                                content_or_target: &digest,
                            })
                            .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
                    }
                }
                tar::EntryType::Symlink => {
                    if header.backup_kind == HomeBackupKind::Session {
                        return Err(HomeArchiveError::InvalidLink(format!(
                            "symlinks are forbidden in session-only archives ({})",
                            rel_path.display()
                        )));
                    }
                    if pax.sparse.is_some() || entry.size() != 0 {
                        return Err(HomeArchiveError::CorruptArchive(format!(
                            "symlink {} has non-zero payload or sparse metadata",
                            rel_path.display()
                        )));
                    }
                    let target_bytes = pax
                        .linkpath
                        .or_else(|| entry.link_name_bytes().map(|cow| cow.into_owned()))
                        .ok_or_else(|| {
                            HomeArchiveError::InvalidLink(format!(
                                "symlink {} missing link target",
                                rel_path.display()
                            ))
                        })?;
                    let target = OsStr::from_bytes(&target_bytes);
                    validate_symlink_target(&rel_path, target)?;
                    parent_dir
                        .create_child_symlink(leaf, target)
                        .map_err(|error| {
                            HomeArchiveError::Io(format!(
                                "create staged symlink {}: {error}",
                                rel_path.display()
                            ))
                        })?;
                    apply_symlink_mtime(&parent_dir, leaf, mtime_secs, mtime_nanos)?;
                    entries_hasher
                        .update(&CanonicalEntryRecord {
                            path: rel_path.as_os_str().as_bytes(),
                            kind: CanonicalEntryKind::Symlink,
                            mode: preserved_mode,
                            uid,
                            gid,
                            mtime_secs,
                            mtime_nanos,
                            logical_size: 0,
                            stored_size: 0,
                            content_or_target: &target_bytes,
                        })
                        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
                }
                tar::EntryType::Link => {
                    if header.backup_kind == HomeBackupKind::Session {
                        return Err(HomeArchiveError::InvalidLink(format!(
                            "hardlinks are forbidden in session-only archives ({})",
                            rel_path.display()
                        )));
                    }
                    if pax.sparse.is_some() || entry.size() != 0 {
                        return Err(HomeArchiveError::CorruptArchive(format!(
                            "hardlink {} has non-zero payload or sparse metadata",
                            rel_path.display()
                        )));
                    }
                    let raw_target = pax
                        .linkpath
                        .or_else(|| entry.link_name_bytes().map(|cow| cow.into_owned()))
                        .ok_or_else(|| {
                            HomeArchiveError::InvalidLink(format!(
                                "hardlink {} missing link target",
                                rel_path.display()
                            ))
                        })?;
                    let target_rel_bytes = raw_target
                        .strip_prefix(HOME_ARCHIVE_PAYLOAD_PREFIX.as_bytes())
                        .ok_or_else(|| {
                            HomeArchiveError::InvalidLink(format!(
                                "hardlink {} target outside home/ prefix",
                                rel_path.display()
                            ))
                        })?;
                    let target_rel = validate_home_relative_path(Path::new(OsStr::from_bytes(
                        target_rel_bytes,
                    )))?;
                    if is_managed_excluded_path(&target_rel) {
                        return Err(HomeArchiveError::ForbiddenPath(format!(
                            "hardlink {} targets forbidden managed path",
                            rel_path.display()
                        )));
                    }
                    if !extracted_regular_or_sparse.contains(&target_rel) {
                        return Err(HomeArchiveError::InvalidLink(format!(
                            "hardlink {} must target an earlier regular file ({})",
                            rel_path.display(),
                            target_rel.display()
                        )));
                    }
                    let target_parent = open_staged_parent(&staged_root_dir, &target_rel)?;
                    let target_leaf = target_rel.file_name().ok_or_else(|| {
                        HomeArchiveError::InvalidLink("missing hardlink target filename".into())
                    })?;
                    create_hardlink(&target_parent, target_leaf, &parent_dir, leaf)?;
                    entries_hasher
                        .update(&CanonicalEntryRecord {
                            path: rel_path.as_os_str().as_bytes(),
                            kind: CanonicalEntryKind::Hardlink,
                            mode: preserved_mode,
                            uid,
                            gid,
                            mtime_secs,
                            mtime_nanos,
                            logical_size: 0,
                            stored_size: 0,
                            content_or_target: target_rel.as_os_str().as_bytes(),
                        })
                        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
                }
                other => {
                    return Err(HomeArchiveError::UnsupportedEntry(format!(
                        "unsupported tar entry type {other:?} at {}",
                        rel_path.display()
                    )));
                }
            }
        }

        manifest = parsed_manifest.ok_or_else(|| {
            HomeArchiveError::CorruptArchive(
                "home archive missing closing meta/manifest.json".into(),
            )
        })?;
    }

    // Verify exact tar trailer (second 512-byte zero block), zero trailing decompressed bytes,
    // and zero trailing compressed bytes after the single zstd frame.
    let prefix_reader = archive.into_inner();
    let mut decompressed = prefix_reader.into_inner();
    let mut second_zero_block = [0u8; TAR_BLOCK_BYTES];
    decompressed
        .read_exact(&mut second_zero_block)
        .map_err(|error| map_read_error(error, &limit_hit, "read tar trailer"))?;
    if second_zero_block.iter().any(|&b| b != 0) {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive has non-zero tar trailer".into(),
        ));
    }
    let mut extra = [0u8; 1];
    if decompressed
        .read(&mut extra)
        .map_err(|error| map_read_error(error, &limit_hit, "check trailing decompressed data"))?
        != 0
    {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive has trailing decompressed bytes".into(),
        ));
    }
    let decoder = decompressed.into_inner();
    let buffered_compressed = decoder.finish();
    if !buffered_compressed.buffer().is_empty() {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive has trailing compressed bytes".into(),
        ));
    }
    let mut compressed = buffered_compressed.into_inner();
    if compressed
        .read(&mut extra)
        .map_err(|error| map_read_error(error, &limit_hit, "check trailing compressed data"))?
        != 0
    {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive has trailing compressed bytes".into(),
        ));
    }

    // Verify manifest identity, counts, totals, and canonical rolling digest.
    if !manifest.matches_header(&header) {
        return Err(HomeArchiveError::CorruptArchive(
            "meta/manifest.json identity does not match meta/header.json".into(),
        ));
    }
    let actual_entry_count = entries_hasher.entry_count;
    let actual_logical = entries_hasher.total_logical_bytes;
    let actual_stored = entries_hasher.total_stored_bytes;
    let actual_entries_sha = entries_hasher.finalize_hex();
    if manifest.entry_count != actual_entry_count
        || manifest.total_logical_bytes != actual_logical
        || manifest.total_stored_bytes != actual_stored
        || manifest.entries_sha256 != actual_entries_sha
    {
        return Err(HomeArchiveError::CorruptArchive(
            "meta/manifest.json totals or entriesSha256 do not match extracted entries".into(),
        ));
    }

    // Offline Session verification via shared #57033 handling (independent of destination framework).
    verify_manifest_sessions(
        staged_home.path(),
        &request.scratch_dir,
        &header,
        &manifest,
        &extracted_regular_digests,
        &extracted_sparse_files,
        &seen_dirs,
    )?;

    // Apply directory modes & mtimes bottom-up (deepest first) so child unpacks do not clobber them.
    pending_dir_attrs.sort_by(|left, right| {
        right
            .0
            .components()
            .count()
            .cmp(&left.0.components().count())
            .then_with(|| right.0.cmp(&left.0))
    });
    for (rel_path, mode, mtime_secs, mtime_nanos) in pending_dir_attrs {
        let dir = open_staged_dir(&staged_root_dir, &rel_path)?;
        apply_file_mode_and_mtime(dir.as_file(), mode, mtime_secs, mtime_nanos)?;
    }

    Ok(ValidatedHomeImport {
        staged_home,
        header,
        manifest,
    })
}

/// Publish a previously verified [`ValidatedHomeImport`] atomically to a fresh ext4 image
/// using unprivileged `mkfs.ext4 -d` without host loop mounts.
///
/// Any failure deletes the temporary sibling image and leaves `target_image` absent.
pub fn publish_staged_home_to_ext4_image(
    validated: &ValidatedHomeImport,
    target_image: &Path,
    image_size_bytes: u64,
    owner_policy: HomeOwnerPolicy,
) -> Result<(), HomeArchiveError> {
    if image_size_bytes == 0 || !image_size_bytes.is_multiple_of(4096) {
        return Err(HomeArchiveError::InvalidInput(format!(
            "target ext4 image size ({image_size_bytes}) must be a non-zero multiple of 4096"
        )));
    }
    let parent_path = target_image.parent().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target ext4 image path must have a parent directory".into())
    })?;
    let target_name = target_image.file_name().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target ext4 image path must have a filename".into())
    })?;
    let target_name_cstr = CString::new(target_name.as_bytes()).map_err(|_| {
        HomeArchiveError::InvalidInput("target ext4 image filename contains NUL".into())
    })?;

    ensure_staged_tree_ownership(validated.staged_root(), owner_policy)?;

    let parent_dir = Dir::open(parent_path).map_err(|error| {
        HomeArchiveError::Io(format!(
            "open target parent dir {}: {error}",
            parent_path.display()
        ))
    })?;
    let tmp_name = format!(".home-import-{}.ext4.tmp", uuid::Uuid::new_v4());
    let tmp_name_cstr = CString::new(tmp_name.as_bytes())
        .map_err(|_| HomeArchiveError::Internal("tmp ext4 filename contains NUL".into()))?;
    let tmp_path = parent_path.join(&tmp_name);

    {
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&tmp_path)
            .map_err(|error| {
                HomeArchiveError::Io(format!(
                    "create staging ext4 image {}: {error}",
                    tmp_path.display()
                ))
            })?;
        file.set_len(image_size_bytes).map_err(|error| {
            let _ = std::fs::remove_file(&tmp_path);
            HomeArchiveError::Io(format!(
                "size staging ext4 image to {image_size_bytes} bytes: {error}"
            ))
        })?;
    }

    let mut unlink_guard = UnlinkFileOnDrop::new(tmp_path.clone());

    let ext_opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        owner_policy.uid, owner_policy.gid
    );
    run_mkfs_ext4(validated.staged_root(), &ext_opts, &tmp_path)?;

    // Sync the freshly formatted image before atomic NOREPLACE publication.
    let synced_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&tmp_path)
        .map_err(|error| HomeArchiveError::Io(format!("reopen formatted ext4 image: {error}")))?;
    synced_file
        .sync_all()
        .map_err(|error| HomeArchiveError::Io(format!("fsync formatted ext4 image: {error}")))?;
    drop(synced_file);

    rustix::fs::renameat_with(
        parent_dir.as_file(),
        tmp_name_cstr.as_c_str(),
        parent_dir.as_file(),
        target_name_cstr.as_c_str(),
        RenameFlags::NOREPLACE,
    )
    .map_err(|error| {
        HomeArchiveError::Io(format!(
            "atomically publish ext4 image {}: {error}",
            target_image.display()
        ))
    })?;
    unlink_guard.disarm();

    parent_dir
        .as_file()
        .sync_all()
        .map_err(|error| HomeArchiveError::Io(format!("fsync parent dir: {error}")))?;
    Ok(())
}

/// Convenience helper: validate an archive and publish it atomically to a fresh ext4 image.
///
/// Uses `validated.header.logical_image_size_bytes` unless `target_image_size_bytes` overrides it.
pub fn import_home_archive_to_ext4_image<R: Read>(
    reader: R,
    target_image: &Path,
    target_image_size_bytes: Option<u64>,
    request: &HomeImportRequest,
) -> Result<(HomeArchiveHeader, HomeArchiveManifest), HomeArchiveError> {
    let validated = import_home_archive_to_staged_home(reader, request)?;
    let image_size = target_image_size_bytes.unwrap_or(validated.header.logical_image_size_bytes);
    publish_staged_home_to_ext4_image(&validated, target_image, image_size, request.owner_policy)?;
    Ok((validated.header, validated.manifest))
}

/// Publish a previously verified [`ValidatedHomeImport`] atomically to `target_dir`
/// (which must not already exist and must reside on the same filesystem as the staging dir).
pub fn publish_staged_home_to_clean_dir(
    mut validated: ValidatedHomeImport,
    target_dir: &Path,
) -> Result<(HomeArchiveHeader, HomeArchiveManifest), HomeArchiveError> {
    let target_parent = target_dir.parent().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target clean dir must have a parent directory".into())
    })?;
    let target_name = target_dir.file_name().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target clean dir must have a filename".into())
    })?;
    let staged_path = validated.staged_root().to_path_buf();
    let staged_parent = staged_path
        .parent()
        .ok_or_else(|| HomeArchiveError::Internal("staged home temp dir missing parent".into()))?;
    let staged_name = staged_path.file_name().ok_or_else(|| {
        HomeArchiveError::Internal("staged home temp dir missing filename".into())
    })?;

    let src_parent_dir = Dir::open(staged_parent)
        .map_err(|error| HomeArchiveError::Io(format!("open staging parent dir: {error}")))?;
    let dst_parent_dir = Dir::open(target_parent)
        .map_err(|error| HomeArchiveError::Io(format!("open target parent dir: {error}")))?;
    let src_cstr = CString::new(staged_name.as_bytes())
        .map_err(|_| HomeArchiveError::Internal("staging name contains NUL".into()))?;
    let dst_cstr = CString::new(target_name.as_bytes())
        .map_err(|_| HomeArchiveError::InvalidInput("target dir name contains NUL".into()))?;

    rustix::fs::renameat_with(
        src_parent_dir.as_file(),
        src_cstr.as_c_str(),
        dst_parent_dir.as_file(),
        dst_cstr.as_c_str(),
        RenameFlags::NOREPLACE,
    )
    .map_err(|error| {
        HomeArchiveError::Io(format!(
            "atomically publish clean dir {}: {error}",
            target_dir.display()
        ))
    })?;

    // Disarm CleanupTempDir after the atomic rename succeeded so Drop does not touch target_dir.
    validated.staged_home.disarm();
    dst_parent_dir
        .as_file()
        .sync_all()
        .map_err(|error| HomeArchiveError::Io(format!("fsync target parent dir: {error}")))?;

    Ok((validated.header, validated.manifest))
}

/// Convenience helper: validate an archive and publish it atomically to a fresh clean directory.
///
/// Stages inside `target_dir.parent()` so publication is always a same-filesystem atomic rename.
pub fn import_home_archive_to_clean_dir<R: Read>(
    reader: R,
    target_dir: &Path,
    request: &HomeImportRequest,
) -> Result<(HomeArchiveHeader, HomeArchiveManifest), HomeArchiveError> {
    let parent = target_dir.parent().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target clean dir must have a parent directory".into())
    })?;
    let mut local_request = request.clone();
    local_request.scratch_dir = parent.to_path_buf();
    let validated = import_home_archive_to_staged_home(reader, &local_request)?;
    publish_staged_home_to_clean_dir(validated, target_dir)
}

fn validate_first_header_block(block: &[u8; TAR_BLOCK_BYTES]) -> Result<(), HomeArchiveError> {
    if block.iter().all(|&b| b == 0) {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive is empty".into(),
        ));
    }
    let header = tar::Header::from_byte_slice(block);
    if header.entry_type() != tar::EntryType::Regular {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "archive must start with plain meta/header.json regular entry, got {:?}",
            header.entry_type()
        )));
    }
    if header.path_bytes().as_ref() != HOME_ARCHIVE_HEADER_ENTRY.as_bytes() {
        return Err(HomeArchiveError::CorruptArchive(
            "archive must start with meta/header.json".into(),
        ));
    }
    let size = header
        .size()
        .map_err(|error| HomeArchiveError::CorruptArchive(format!("read header size: {error}")))?;
    if size == 0 || size > MAX_HOME_ARCHIVE_HEADER_BYTES {
        return Err(HomeArchiveError::CorruptArchive(
            "meta/header.json size out of bounds".into(),
        ));
    }
    Ok(())
}

fn validate_header(
    header: &HomeArchiveHeader,
    request: &HomeImportRequest,
) -> Result<(), HomeArchiveError> {
    if header.archive_version != HOME_ARCHIVE_VERSION {
        return Err(HomeArchiveError::IncompatibleArchive(format!(
            "unsupported archiveVersion {} (expected {HOME_ARCHIVE_VERSION})",
            header.archive_version
        )));
    }
    if header.home_layout != HOME_ARCHIVE_HOME_LAYOUT {
        return Err(HomeArchiveError::IncompatibleArchive(format!(
            "unsupported homeLayout {:?} (expected {HOME_ARCHIVE_HOME_LAYOUT:?})",
            header.home_layout
        )));
    }
    if header.home_format_version != HOME_ARCHIVE_HOME_FORMAT_VERSION {
        return Err(HomeArchiveError::IncompatibleArchive(format!(
            "unsupported homeFormatVersion {} (expected {HOME_ARCHIVE_HOME_FORMAT_VERSION})",
            header.home_format_version
        )));
    }
    if header.source_run_id != request.expected_source_run_id {
        return Err(HomeArchiveError::SourceRunMismatch {
            expected: request.expected_source_run_id,
            actual: header.source_run_id,
        });
    }
    if let Some(expected_kind) = request.expected_kind
        && header.backup_kind != expected_kind
    {
        return Err(HomeArchiveError::BackupKindMismatch {
            expected: expected_kind,
            actual: header.backup_kind,
        });
    }
    if header.logical_image_size_bytes == 0 || !header.logical_image_size_bytes.is_multiple_of(4096)
    {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "invalid logicalImageSizeBytes {}",
            header.logical_image_size_bytes
        )));
    }
    Ok(())
}

fn reject_any_pax<R: Read>(
    entry: &mut tar::Entry<'_, R>,
    entry_name: &str,
) -> Result<(), HomeArchiveError> {
    let pax = entry.pax_extensions().map_err(|error| {
        HomeArchiveError::CorruptArchive(format!("read PAX headers on {entry_name}: {error}"))
    })?;
    if let Some(mut iter) = pax
        && iter.next().is_some()
    {
        return Err(HomeArchiveError::UnsupportedEntry(format!(
            "unexpected PAX extension on {entry_name}"
        )));
    }
    Ok(())
}

fn parse_entry_pax<R: Read>(entry: &mut tar::Entry<'_, R>) -> Result<ParsedPax, HomeArchiveError> {
    let mut parsed = ParsedPax::default();
    let Some(pax_iter) = entry
        .pax_extensions()
        .map_err(|error| HomeArchiveError::CorruptArchive(format!("read PAX headers: {error}")))?
    else {
        return Ok(parsed);
    };

    let mut seen_keys: BTreeSet<String> = BTreeSet::new();
    let mut sparse_major: Option<Vec<u8>> = None;
    let mut sparse_minor: Option<Vec<u8>> = None;
    let mut sparse_realsize: Option<u64> = None;
    let mut sparse_name: Option<Vec<u8>> = None;

    for ext in pax_iter {
        let ext = ext.map_err(|error| {
            HomeArchiveError::CorruptArchive(format!("malformed PAX extension: {error}"))
        })?;
        let key = ext.key().map_err(|error| {
            HomeArchiveError::CorruptArchive(format!("non-UTF-8 PAX key: {error}"))
        })?;
        if !seen_keys.insert(key.to_owned()) {
            return Err(HomeArchiveError::CorruptArchive(format!(
                "duplicate PAX extension key {key:?}"
            )));
        }
        let val = ext.value_bytes();
        match key {
            "path" => parsed.path = Some(val.to_vec()),
            "linkpath" => parsed.linkpath = Some(val.to_vec()),
            "size" => {
                let size = parse_decimal_u64(val).ok_or_else(|| {
                    HomeArchiveError::CorruptArchive("invalid PAX size value".into())
                })?;
                parsed.size = Some(size);
            }
            "mtime" => {
                parsed.mtime = Some(parse_pax_mtime(val)?);
            }
            "uid" => {
                let raw = parse_decimal_u64(val)
                    .and_then(|v| u32::try_from(v).ok())
                    .ok_or_else(|| {
                        HomeArchiveError::CorruptArchive("invalid PAX uid value".into())
                    })?;
                parsed.uid = Some(raw);
            }
            "gid" => {
                let raw = parse_decimal_u64(val)
                    .and_then(|v| u32::try_from(v).ok())
                    .ok_or_else(|| {
                        HomeArchiveError::CorruptArchive("invalid PAX gid value".into())
                    })?;
                parsed.gid = Some(raw);
            }
            "GNU.sparse.major" => sparse_major = Some(val.to_vec()),
            "GNU.sparse.minor" => sparse_minor = Some(val.to_vec()),
            "GNU.sparse.realsize" => {
                let size = parse_decimal_u64(val).ok_or_else(|| {
                    HomeArchiveError::CorruptArchive("invalid GNU.sparse.realsize".into())
                })?;
                sparse_realsize = Some(size);
            }
            "GNU.sparse.name" => sparse_name = Some(val.to_vec()),
            other => {
                return Err(HomeArchiveError::UnsupportedEntry(format!(
                    "unsupported PAX extension key {other:?}"
                )));
            }
        }
    }

    let any_sparse = sparse_major.is_some()
        || sparse_minor.is_some()
        || sparse_realsize.is_some()
        || sparse_name.is_some();
    if any_sparse {
        if sparse_major.as_deref() != Some(b"1") || sparse_minor.as_deref() != Some(b"0") {
            return Err(HomeArchiveError::UnsupportedEntry(
                "only POSIX PAX 1.0 sparse encoding is supported".into(),
            ));
        }
        let real_size = sparse_realsize.ok_or_else(|| {
            HomeArchiveError::CorruptArchive("missing GNU.sparse.realsize".into())
        })?;
        let name = sparse_name
            .ok_or_else(|| HomeArchiveError::CorruptArchive("missing GNU.sparse.name".into()))?;
        parsed.sparse = Some(PaxSparseHeader { real_size, name });
    }

    Ok(parsed)
}

pub(crate) fn parse_pax_mtime(bytes: &[u8]) -> Result<(i64, u32), HomeArchiveError> {
    let text = std::str::from_utf8(bytes)
        .map_err(|_| HomeArchiveError::CorruptArchive("non-UTF-8 PAX mtime".into()))?;
    if text.is_empty() || text.len() > 32 {
        return Err(HomeArchiveError::CorruptArchive(
            "invalid PAX mtime length".into(),
        ));
    }
    let (negative, rest) = match text.strip_prefix('-') {
        Some(stripped) => (true, stripped),
        None => (false, text),
    };
    let (whole_str, frac_str) = match rest.split_once('.') {
        Some((w, f)) => (w, Some(f)),
        None => (rest, None),
    };
    if whole_str.is_empty() || !whole_str.bytes().all(|b| b.is_ascii_digit()) {
        return Err(HomeArchiveError::CorruptArchive(
            "invalid PAX mtime seconds".into(),
        ));
    }
    let whole: i64 = whole_str
        .parse()
        .map_err(|_| HomeArchiveError::CorruptArchive("PAX mtime seconds overflow".into()))?;
    let frac_nanos: u32 = match frac_str {
        None => 0,
        Some(f) if !f.is_empty() && f.len() <= 9 && f.bytes().all(|b| b.is_ascii_digit()) => {
            let mut val: u32 = f
                .parse()
                .map_err(|_| HomeArchiveError::CorruptArchive("invalid PAX mtime nanos".into()))?;
            for _ in f.len()..9 {
                val *= 10;
            }
            val
        }
        Some(_) => {
            return Err(HomeArchiveError::CorruptArchive(
                "invalid PAX mtime fractional digits".into(),
            ));
        }
    };

    if !negative {
        Ok((whole, frac_nanos))
    } else if frac_nanos == 0 {
        let secs = whole.checked_neg().ok_or_else(|| {
            HomeArchiveError::CorruptArchive("negative PAX mtime overflow".into())
        })?;
        Ok((secs, 0))
    } else {
        // -0.5 => (-1, 500_000_000)
        let secs = whole
            .checked_add(1)
            .and_then(i64::checked_neg)
            .ok_or_else(|| {
                HomeArchiveError::CorruptArchive("negative PAX mtime overflow".into())
            })?;
        Ok((secs, 1_000_000_000 - frac_nanos))
    }
}

fn verify_manifest_sessions(
    staged_root: &Path,
    scratch_dir: &Path,
    header: &HomeArchiveHeader,
    manifest: &HomeArchiveManifest,
    extracted_regular_digests: &BTreeMap<PathBuf, (u64, String)>,
    extracted_sparse_files: &BTreeSet<PathBuf>,
    seen_dirs: &BTreeSet<PathBuf>,
) -> Result<(), HomeArchiveError> {
    if header.backup_kind == HomeBackupKind::Session && manifest.sessions.len() != 1 {
        return Err(HomeArchiveError::SessionValidation(format!(
            "session-only archive must contain exactly 1 session proof, got {}",
            manifest.sessions.len()
        )));
    }

    let verify_scratch = CleanupTempDir::new_in(scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create session verify dir: {error}")))?;

    let mut declared_paths: BTreeSet<PathBuf> = BTreeSet::new();
    let mut allowed_session_only_files: BTreeSet<PathBuf> = BTreeSet::new();
    let mut expected_discovered: BTreeMap<PathBuf, SessionSource> = BTreeMap::new();

    for proof in &manifest.sessions {
        let rel_path = validate_home_relative_path(Path::new(&proof.relative_path))?;
        if !declared_paths.insert(rel_path.clone()) {
            return Err(HomeArchiveError::SessionValidation(format!(
                "duplicate session proof for {}",
                rel_path.display()
            )));
        }
        let Some((actual_bytes, actual_sha)) = extracted_regular_digests.get(&rel_path) else {
            return Err(HomeArchiveError::SessionValidation(format!(
                "declared session file {} was not extracted as a plain regular file",
                rel_path.display()
            )));
        };
        if *actual_bytes != proof.stored_bytes || actual_sha != &proof.sha256 {
            return Err(HomeArchiveError::SessionValidation(format!(
                "session file {} stored length or SHA-256 does not match manifest proof",
                rel_path.display()
            )));
        }
        allowed_session_only_files.insert(rel_path.clone());

        let mut declared_sidecars: BTreeSet<PathBuf> = BTreeSet::new();
        for sidecar in &proof.sidecars {
            let sidecar_rel = validate_home_relative_path(Path::new(&sidecar.relative_path))?;
            if !declared_sidecars.insert(sidecar_rel.clone()) {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "duplicate sidecar proof {}",
                    sidecar_rel.display()
                )));
            }
            let Some((sc_bytes, sc_sha)) = extracted_regular_digests.get(&sidecar_rel) else {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "declared sidecar {} missing from archive",
                    sidecar_rel.display()
                )));
            };
            if *sc_bytes != sidecar.stored_bytes || sc_sha != &sidecar.sha256 {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "sidecar {} length or digest mismatch",
                    sidecar_rel.display()
                )));
            }
            allowed_session_only_files.insert(sidecar_rel);
        }

        // Reject any undeclared Antigravity transient sidecars alongside a declared DB.
        if matches!(proof.source, SessionSource::Antigravity(_)) {
            for candidate_path in extracted_regular_digests.keys() {
                if is_antigravity_transient_sidecar(candidate_path).as_ref() == Some(&rel_path)
                    && !declared_sidecars.contains(candidate_path)
                {
                    return Err(HomeArchiveError::SessionValidation(format!(
                        "undeclared Antigravity sidecar {} in archive",
                        candidate_path.display()
                    )));
                }
            }
        }

        // Validate source format offline via #57033 without relying on destination framework.
        let copy = proof
            .source
            .copy_to(staged_root, verify_scratch.path())
            .map_err(|error| {
                HomeArchiveError::SessionValidation(format!(
                    "offline {} session verification failed for {}: {error}",
                    proof.source.framework_name(),
                    rel_path.display()
                ))
            })?;
        if copy.relative_path != rel_path {
            return Err(HomeArchiveError::SessionValidation(format!(
                "verified session path {} does not match declared {}",
                copy.relative_path.display(),
                rel_path.display()
            )));
        }
        if copy.decoded_bytes != proof.decoded_bytes {
            return Err(HomeArchiveError::SessionValidation(format!(
                "session {} decodedBytes mismatch: expected {}, got {}",
                rel_path.display(),
                proof.decoded_bytes,
                copy.decoded_bytes
            )));
        }
        if proof.sidecars.is_empty()
            && (copy.bytes != proof.stored_bytes || hex::encode(copy.sha256) != proof.sha256)
        {
            return Err(HomeArchiveError::SessionValidation(format!(
                "session {} re-read storedBytes or SHA-256 mismatch",
                rel_path.display()
            )));
        }

        expected_discovered.insert(rel_path, proof.source.clone());
    }

    // For Session-only archives, reject any stray files or non-ancestor directories.
    if header.backup_kind == HomeBackupKind::Session {
        if !extracted_sparse_files.is_empty() {
            return Err(HomeArchiveError::SessionValidation(
                "session-only archive cannot contain sparse files".into(),
            ));
        }
        let actual_files: BTreeSet<PathBuf> = extracted_regular_digests.keys().cloned().collect();
        if actual_files != allowed_session_only_files {
            return Err(HomeArchiveError::SessionValidation(
                "session-only archive contains stray files outside declared session".into(),
            ));
        }
        let mut allowed_dirs: BTreeSet<PathBuf> = BTreeSet::new();
        for file_path in &allowed_session_only_files {
            let mut cursor = file_path.parent();
            while let Some(dir) = cursor {
                if dir.as_os_str().is_empty() {
                    break;
                }
                allowed_dirs.insert(dir.to_path_buf());
                cursor = dir.parent();
            }
        }
        if seen_dirs != &allowed_dirs {
            return Err(HomeArchiveError::SessionValidation(
                "session-only archive contains unexpected directories".into(),
            ));
        }
    }

    // Ensure every canonical Session present in the staged Home was declared and validated.
    let discovered = discover_session_sources(staged_root).map_err(|error| {
        HomeArchiveError::SessionValidation(format!(
            "staged home contains invalid or ambiguous canonical session: {error}"
        ))
    })?;
    if discovered.len() != expected_discovered.len() {
        return Err(HomeArchiveError::SessionValidation(format!(
            "archive contains {} canonical sessions on disk but manifest declared {}",
            discovered.len(),
            expected_discovered.len()
        )));
    }
    for item in discovered {
        let Some(expected_source) = expected_discovered.get(&item.relative_path) else {
            return Err(HomeArchiveError::SessionValidation(format!(
                "undeclared canonical session {} found in archive",
                item.relative_path.display()
            )));
        };
        if expected_source != &item.source {
            return Err(HomeArchiveError::SessionValidation(format!(
                "canonical session identity mismatch at {}",
                item.relative_path.display()
            )));
        }
    }

    Ok(())
}

fn check_byte_budgets(
    hasher: &EntriesHasher,
    add_logical: u64,
    add_stored: u64,
    limits: HomeImportLimits,
) -> Result<(), HomeArchiveError> {
    if hasher
        .total_logical_bytes
        .checked_add(add_logical)
        .is_none_or(|total| total > limits.max_logical_bytes)
    {
        return Err(HomeArchiveError::LimitExceeded(
            "home archive exceeds maximum logical byte budget".into(),
        ));
    }
    if hasher
        .total_stored_bytes
        .checked_add(add_stored)
        .is_none_or(|total| total > limits.max_stored_bytes)
    {
        return Err(HomeArchiveError::LimitExceeded(
            "home archive exceeds maximum stored byte budget".into(),
        ));
    }
    Ok(())
}

fn copy_exact_and_hash<R: Read>(
    reader: &mut R,
    target: &mut File,
    expected_len: u64,
    limit_hit: &Rc<Cell<Option<LimitKind>>>,
) -> Result<[u8; 32], HomeArchiveError> {
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; COPY_BUF_BYTES];
    let mut remaining = expected_len;
    while remaining > 0 {
        let to_read = usize::try_from(remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..to_read)
            .ok_or_else(|| HomeArchiveError::Internal("copy buffer slice".into()))?;
        let n = reader
            .read(slice)
            .map_err(|error| map_read_error(error, limit_hit, "read regular file payload"))?;
        if n == 0 {
            return Err(HomeArchiveError::CorruptArchive(
                "unexpected EOF inside regular file payload".into(),
            ));
        }
        let chunk = slice
            .get(..n)
            .ok_or_else(|| HomeArchiveError::Internal("copy read slice".into()))?;
        hasher.update(chunk);
        target
            .write_all(chunk)
            .map_err(|error| HomeArchiveError::Io(format!("write staged file: {error}")))?;
        remaining -= n as u64;
    }
    Ok(hasher.finalize().into())
}

fn open_staged_parent(root: &Dir, rel_path: &Path) -> Result<Dir, HomeArchiveError> {
    let Some(parent) = rel_path.parent() else {
        return root
            .try_clone()
            .map_err(|error| HomeArchiveError::Io(format!("clone staged root: {error}")));
    };
    if parent.as_os_str().is_empty() {
        return root
            .try_clone()
            .map_err(|error| HomeArchiveError::Io(format!("clone staged root: {error}")));
    }
    open_staged_dir(root, parent)
}

fn open_staged_dir(root: &Dir, rel_dir: &Path) -> Result<Dir, HomeArchiveError> {
    let mut current = root
        .try_clone()
        .map_err(|error| HomeArchiveError::Io(format!("clone staged root: {error}")))?;
    for component in rel_dir.components() {
        let Component::Normal(part) = component else {
            return Err(HomeArchiveError::InvalidPath(
                "non-normal path component while opening staged dir".into(),
            ));
        };
        current = current.open_child_dir(part).map_err(|error| {
            if matches!(error.raw_os_error(), Some(libc::ELOOP | libc::ENOTDIR)) {
                HomeArchiveError::InvalidPath(format!(
                    "non-directory or symlink component encountered at {}",
                    rel_dir.display()
                ))
            } else {
                HomeArchiveError::Io(format!("open staged dir {}: {error}", rel_dir.display()))
            }
        })?;
    }
    Ok(current)
}

fn create_hardlink(
    target_parent: &Dir,
    target_leaf: &OsStr,
    link_parent: &Dir,
    link_leaf: &OsStr,
) -> Result<(), HomeArchiveError> {
    let target_cstr = CString::new(target_leaf.as_bytes())
        .map_err(|_| HomeArchiveError::InvalidPath("hardlink target name contains NUL".into()))?;
    let link_cstr = CString::new(link_leaf.as_bytes())
        .map_err(|_| HomeArchiveError::InvalidPath("hardlink name contains NUL".into()))?;
    rustix::fs::linkat(
        target_parent.as_file(),
        target_cstr.as_c_str(),
        link_parent.as_file(),
        link_cstr.as_c_str(),
        AtFlags::empty(),
    )
    .map_err(|error| HomeArchiveError::Io(format!("create hardlink: {error}")))
}

fn apply_file_mode_and_mtime(
    file: &File,
    mode: u32,
    mtime_secs: i64,
    mtime_nanos: u32,
) -> Result<(), HomeArchiveError> {
    rustix::fs::fchmod(file, Mode::from_raw_mode(mode))
        .map_err(|error| HomeArchiveError::Io(format!("fchmod staged entry: {error}")))?;
    let ts = Timespec {
        tv_sec: mtime_secs,
        tv_nsec: i64::from(mtime_nanos.min(999_999_999)),
    };
    let times = Timestamps {
        last_access: ts,
        last_modification: ts,
    };
    rustix::fs::futimens(file, &times)
        .map_err(|error| HomeArchiveError::Io(format!("futimens staged entry: {error}")))
}

fn apply_symlink_mtime(
    parent: &Dir,
    leaf: &OsStr,
    mtime_secs: i64,
    mtime_nanos: u32,
) -> Result<(), HomeArchiveError> {
    let leaf_cstr = CString::new(leaf.as_bytes())
        .map_err(|_| HomeArchiveError::InvalidPath("symlink name contains NUL".into()))?;
    let ts = Timespec {
        tv_sec: mtime_secs,
        tv_nsec: i64::from(mtime_nanos.min(999_999_999)),
    };
    let times = Timestamps {
        last_access: ts,
        last_modification: ts,
    };
    rustix::fs::utimensat(
        parent.as_file(),
        leaf_cstr.as_c_str(),
        &times,
        AtFlags::SYMLINK_NOFOLLOW,
    )
    .map_err(|error| HomeArchiveError::Io(format!("utimensat staged symlink: {error}")))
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
        return Err(HomeArchiveError::OwnershipMismatch {
            path: ".".into(),
            expected_uid: owner_policy.uid,
            expected_gid: owner_policy.gid,
            actual_uid: current.uid,
            actual_gid: current.gid,
        });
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
    if depth > 128 {
        return Err(HomeArchiveError::InvalidPath(
            "staged tree exceeds maximum depth during chown".into(),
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

const MAX_MKFS_STDERR_BYTES: u64 = 16 * 1024;

fn run_mkfs_ext4(
    staged_root: &Path,
    ext_opts: &str,
    tmp_image: &Path,
) -> Result<(), HomeArchiveError> {
    let mut child = Command::new("mkfs.ext4")
        .arg("-F")
        .arg("-q")
        .arg("-d")
        .arg(staged_root)
        .arg("-E")
        .arg(ext_opts)
        .arg(tmp_image)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|error| HomeArchiveError::FormatTool(format!("spawn mkfs.ext4: {error}")))?;

    // Drain stderr concurrently so verbose mkfs.ext4 diagnostics (>64 KiB pipe buffer)
    // can never deadlock the child before try_wait() observes process exit.
    let stderr_reader = child.stderr.take().map(|mut err_pipe| {
        std::thread::spawn(move || {
            let mut captured = Vec::new();
            let _ = (&mut err_pipe)
                .take(MAX_MKFS_STDERR_BYTES)
                .read_to_end(&mut captured);
            let _ = io::copy(&mut err_pipe, &mut io::sink());
            String::from_utf8_lossy(&captured).into_owned()
        })
    });

    let deadline = Instant::now() + MKFS_TIMEOUT;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let stderr = stderr_reader
                    .and_then(|handle| handle.join().ok())
                    .unwrap_or_default();
                if status.success() {
                    return Ok(());
                }
                return Err(HomeArchiveError::FormatTool(format!(
                    "mkfs.ext4 exited with {status}: {}",
                    stderr.trim()
                )));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    if let Some(handle) = stderr_reader {
                        let _ = handle.join();
                    }
                    return Err(HomeArchiveError::FormatTool(format!(
                        "mkfs.ext4 timed out after {}s",
                        MKFS_TIMEOUT.as_secs()
                    )));
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                if let Some(handle) = stderr_reader {
                    let _ = handle.join();
                }
                return Err(HomeArchiveError::FormatTool(format!(
                    "wait for mkfs.ext4: {error}"
                )));
            }
        }
    }
}

fn map_read_error(
    error: io::Error,
    limit_hit: &Rc<Cell<Option<LimitKind>>>,
    context: &str,
) -> HomeArchiveError {
    classify_limit_override(
        HomeArchiveError::CorruptArchive(format!("{context}: {error}")),
        limit_hit,
    )
}

fn classify_limit_override(
    error: HomeArchiveError,
    limit_hit: &Rc<Cell<Option<LimitKind>>>,
) -> HomeArchiveError {
    match limit_hit.get() {
        Some(LimitKind::Compressed) => {
            HomeArchiveError::LimitExceeded("home archive exceeded compressed byte limit".into())
        }
        Some(LimitKind::Decompressed) => {
            HomeArchiveError::LimitExceeded("home archive exceeded decompressed byte limit".into())
        }
        None => error,
    }
}

struct UnlinkFileOnDrop(Option<PathBuf>);

impl UnlinkFileOnDrop {
    fn new(path: PathBuf) -> Self {
        Self(Some(path))
    }

    fn disarm(&mut self) {
        self.0 = None;
    }
}

impl Drop for UnlinkFileOnDrop {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}
