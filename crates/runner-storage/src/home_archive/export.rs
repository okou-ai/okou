//! Offline sanitized Home archive exporter for inactive ext4 images and clean directories.

use std::collections::{BTreeMap, BTreeSet};
use std::ffi::{CString, OsStr, OsString};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};

use guest_contracts::nofollow_fs::{Dir, file_identity};
use guest_contracts::session_files::{
    SessionCopy, codex_rollout_thread_id, discover_session_sources,
};
use guest_contracts::session_source::{SessionSource, pi_session_file_name};
use runner_types::ids::RunId;
use rustix::fs::{AtFlags, Timespec, Timestamps};
use sha2::{Digest, Sha256};

use super::HomeArchiveError;
use super::ext4::{
    Ext4Image, Ext4Inode, Ext4LiveEntry, Ext4LiveKind, PhysicalExtent, extents_to_sparse_segments,
    is_antigravity_transient_sidecar,
};
use super::format::{
    ArchiveEncoding, CanonicalEntryKind, CanonicalEntryRecord, CleanupTempDir, EntriesHasher,
    ExportExclusions, HOME_ARCHIVE_HEADER_ENTRY, HOME_ARCHIVE_HOME_FORMAT_VERSION,
    HOME_ARCHIVE_HOME_LAYOUT, HOME_ARCHIVE_MANIFEST_ENTRY, HOME_ARCHIVE_PAYLOAD_PREFIX,
    HOME_ARCHIVE_VERSION, HomeArchiveExport, HomeArchiveHeader, HomeArchiveManifest,
    HomeBackupKind, HomeOwnerPolicy, SessionProof,
};
use super::policy::{
    check_mode_and_owner, is_excluded_for_export, normalize_excluded_mounts,
    validate_home_relative_path, validate_symlink_target,
};
use super::sparse::{
    SparseSegment, begin_sparse_content_hasher, detect_file_sparse_segments, encode_pax_sparse_map,
};

const MAX_USTAR_OCTAL_SIZE: u64 = 0o77_777_777_777;
const MAX_USTAR_OCTAL_ID: u32 = 0o7_777_777;
const MAX_USTAR_OCTAL_MTIME: i64 = 0o77_777_777_777;
const STREAM_BUF_BYTES: usize = 64 * 1024;
const MAX_DIR_EXPORT_ENTRIES: usize = 250_000;
const MAX_DIR_EXPORT_DEPTH: usize = 128;

const CLAUDE_PROJECTS_REL: &str = ".claude/projects/-home-user-workspace";
const CODEX_SESSIONS_REL: &str = ".codex/sessions";
const PI_SESSIONS_REL: &str = ".pi/agent/sessions/--home-user-workspace--";
const ANTIGRAVITY_CONVERSATIONS_REL: &str = ".gemini/antigravity-cli/conversations";

/// Parameters controlling an offline sanitized Home archive export.
#[derive(Clone)]
pub struct HomeExportRequest {
    /// Producing Run UUID embedded in both `meta/header.json` and `meta/manifest.json`.
    pub source_run_id: RunId,
    /// Whether to export the complete sanitized Home (`Full`) or clean Session-only Home (`Session`).
    pub backup_kind: HomeBackupKind,
    /// Required for `Session` exports; optionally asserts a specific active Session exists in `Full` exports.
    pub selected_session: Option<SessionSource>,
    /// Required POSIX UID/GID enforced across all archived Home entries.
    pub owner_policy: HomeOwnerPolicy,
    /// Compression level and worker configuration (decoded output is independent of these settings).
    pub encoding: ArchiveEncoding,
    /// Optional additional mount paths excluded from export.
    pub exclusions: ExportExclusions,
    /// Logical ext4 image byte size when exporting from a directory fixture (ignored for ext4 exports).
    pub logical_image_size_bytes: Option<u64>,
    /// Local trusted scratch directory for bounded Session validation and SQLite WAL consolidation.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for HomeExportRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HomeExportRequest")
            .field("source_run_id", &self.source_run_id)
            .field("backup_kind", &self.backup_kind)
            .field(
                "selected_session_framework",
                &self
                    .selected_session
                    .as_ref()
                    .map(SessionSource::framework_name),
            )
            .field("owner_policy", &self.owner_policy)
            .field("encoding", &self.encoding)
            .field("logical_image_size_bytes", &self.logical_image_size_bytes)
            .finish_non_exhaustive()
    }
}

#[derive(Clone, Copy)]
struct EntryMeta {
    mode: u32,
    uid: u32,
    gid: u32,
    mtime_secs: i64,
    mtime_nanos: u32,
}

struct HashingCountingWriter<W> {
    inner: W,
    hasher: Sha256,
    written: u64,
}

impl<W> HashingCountingWriter<W> {
    fn new(inner: W) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            written: 0,
        }
    }

    fn finish(self) -> (W, u64, String) {
        (
            self.inner,
            self.written,
            hex::encode(self.hasher.finalize()),
        )
    }
}

impl<W: Write> Write for HashingCountingWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(buf)?;
        let written = buf
            .get(..n)
            .ok_or_else(|| io::Error::other("short write slice"))?;
        self.hasher.update(written);
        self.written = self
            .written
            .checked_add(n as u64)
            .ok_or_else(|| io::Error::other("compressed archive size overflow"))?;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

/// Export a sanitized offline Home archive directly from an inactive, isolated ext4 image.
///
/// The caller must own an isolated snapshot (CoW reflink clone or bounded frozen copy)
/// so concurrent writers cannot mutate the backing ext4 image while exporting.
pub fn export_ext4_home_archive<W: Write>(
    image_path: &Path,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(image_path)
        .map_err(|error| {
            HomeArchiveError::Io(format!(
                "open ext4 home image {}: {error}",
                image_path.display()
            ))
        })?;
    let image = Ext4Image::open(file)?;
    let logical_image_size_bytes = image.image_len();
    validate_logical_image_size(logical_image_size_bytes)?;

    let root = image.root_inode()?;
    check_mode_and_owner(
        Path::new("."),
        root.perm_bits(),
        root.uid,
        root.gid,
        request.owner_policy,
    )?;

    let excluded_mounts = normalize_excluded_mounts(&request.exclusions.excluded_mounts)?;
    let header = build_header(request, logical_image_size_bytes);

    match request.backup_kind {
        HomeBackupKind::Session => {
            let selected = request.selected_session.as_ref().ok_or_else(|| {
                HomeArchiveError::InvalidInput(
                    "session backup export requires selected_session".into(),
                )
            })?;
            export_ext4_session_only(&image, selected, request, &header, writer)
        }
        HomeBackupKind::Full => {
            export_ext4_full(&image, &excluded_mounts, request, &header, writer)
        }
    }
}

/// Export a sanitized offline Home archive from a quiescent directory fixture.
///
/// Uses no-follow directory traversal, skips excluded paths and unrelated mounts
/// (different device or Linux mount ID), validates Sessions with `#57033`, and
/// detects sparse holes via Linux `SEEK_DATA`/`SEEK_HOLE`.
pub fn export_directory_home_archive<W: Write>(
    home_dir: &Path,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let logical_image_size_bytes = request.logical_image_size_bytes.ok_or_else(|| {
        HomeArchiveError::InvalidInput(
            "directory home export requires explicit logical_image_size_bytes".into(),
        )
    })?;
    validate_logical_image_size(logical_image_size_bytes)?;

    let root = Dir::open(home_dir).map_err(|error| {
        HomeArchiveError::Io(format!(
            "open home directory {}: {error}",
            home_dir.display()
        ))
    })?;
    let root_meta = root
        .as_file()
        .metadata()
        .map_err(|error| HomeArchiveError::Io(format!("stat home directory: {error}")))?;
    check_mode_and_owner(
        Path::new("."),
        root_meta.mode() & 0o7777,
        root_meta.uid(),
        root_meta.gid(),
        request.owner_policy,
    )?;

    let excluded_mounts = normalize_excluded_mounts(&request.exclusions.excluded_mounts)?;
    let header = build_header(request, logical_image_size_bytes);

    match request.backup_kind {
        HomeBackupKind::Session => {
            let selected = request.selected_session.as_ref().ok_or_else(|| {
                HomeArchiveError::InvalidInput(
                    "session backup export requires selected_session".into(),
                )
            })?;
            export_directory_session_only(home_dir, &root, selected, request, &header, writer)
        }
        HomeBackupKind::Full => {
            export_directory_full(home_dir, &root, &excluded_mounts, request, &header, writer)
        }
    }
}

fn validate_logical_image_size(size: u64) -> Result<(), HomeArchiveError> {
    if size == 0 || !size.is_multiple_of(4096) {
        return Err(HomeArchiveError::InvalidInput(format!(
            "logical_image_size_bytes ({size}) must be a non-zero multiple of 4096"
        )));
    }
    Ok(())
}

fn build_header(request: &HomeExportRequest, logical_image_size_bytes: u64) -> HomeArchiveHeader {
    HomeArchiveHeader {
        archive_version: HOME_ARCHIVE_VERSION,
        home_layout: HOME_ARCHIVE_HOME_LAYOUT.to_owned(),
        home_format_version: HOME_ARCHIVE_HOME_FORMAT_VERSION,
        backup_kind: request.backup_kind,
        source_run_id: request.source_run_id,
        logical_image_size_bytes,
    }
}

struct ValidatedSessionSet {
    proofs: Vec<SessionProof>,
    /// Consolidated Antigravity standalone `.db` files ready to stream into the archive.
    antigravity_copies: BTreeMap<PathBuf, SessionCopy>,
    /// Stored `(bytes, sha256_hex)` for every validated non-Antigravity Session file.
    non_antigravity_digests: BTreeMap<PathBuf, (u64, String)>,
}

fn export_ext4_session_only<W: Write>(
    image: &Ext4Image,
    selected: &SessionSource,
    request: &HomeExportRequest,
    header: &HomeArchiveHeader,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let session_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create session stage dir: {error}")))?;
    let verify_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create verify stage dir: {error}")))?;

    stage_selected_session_from_ext4(image, selected, session_stage.path(), request.owner_policy)?;

    let copy = selected
        .copy_to(session_stage.path(), verify_stage.path())
        .map_err(|error| {
            HomeArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {error}",
                selected.framework_name()
            ))
        })?;

    let rel_path = validate_home_relative_path(&copy.relative_path)?;
    let orig_inode = image.lookup_path(&rel_path)?.ok_or_else(|| {
        HomeArchiveError::SessionValidation("validated session missing from ext4 image".into())
    })?;
    if !orig_inode.is_reg() || orig_inode.links_count != 1 {
        return Err(HomeArchiveError::SessionValidation(
            "selected session must be a non-hardlinked regular file".into(),
        ));
    }
    let file_mode = check_mode_and_owner(
        &rel_path,
        orig_inode.perm_bits(),
        orig_inode.uid,
        orig_inode.gid,
        request.owner_policy,
    )?;

    let ancestors = collect_ext4_ancestor_dirs(image, &rel_path, request.owner_policy)?;
    let proof = SessionProof {
        source: selected.clone(),
        relative_path: path_to_utf8(&rel_path)?,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        sha256: hex::encode(copy.sha256),
        sidecars: Vec::new(),
    };

    let (mut builder, mut entries_hasher) = start_archive(writer, request.encoding, header)?;

    for (dir_rel, dir_meta) in ancestors {
        write_directory_entry(&mut builder, &mut entries_hasher, &dir_rel, dir_meta)?;
    }

    let staged_file_path = copy.home.path().join(&copy.relative_path);
    let mut staged_file = File::open(&staged_file_path)
        .map_err(|error| HomeArchiveError::Io(format!("open validated session file: {error}")))?;
    let written_digest = write_plain_regular_from_reader(
        &mut builder,
        &mut entries_hasher,
        &rel_path,
        EntryMeta {
            mode: file_mode,
            uid: orig_inode.uid,
            gid: orig_inode.gid,
            mtime_secs: orig_inode.mtime_secs,
            mtime_nanos: orig_inode.mtime_nanos,
        },
        copy.bytes,
        &mut staged_file,
    )?;
    if written_digest != proof.sha256 {
        return Err(HomeArchiveError::SessionValidation(
            "session file digest changed while writing archive".into(),
        ));
    }

    finish_archive(builder, header, entries_hasher, vec![proof])
}

fn export_ext4_full<W: Write>(
    image: &Ext4Image,
    excluded_mounts: &BTreeSet<PathBuf>,
    request: &HomeExportRequest,
    header: &HomeArchiveHeader,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let entries = image.walk_live_entries(|rel| is_excluded_for_export(rel, excluded_mounts))?;

    let session_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create session stage dir: {error}")))?;
    let verify_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create verify stage dir: {error}")))?;

    // Stage all canonical session candidates from the ext4 walk so #57033 owns
    // discovery, format verification, Codex ambiguity checks, and WAL consolidation.
    stage_all_sessions_from_ext4(image, &entries, session_stage.path())?;
    let validated_sessions = validate_staged_sessions(
        session_stage.path(),
        verify_stage.path(),
        request.selected_session.as_ref(),
    )?;

    let (mut builder, mut entries_hasher) = start_archive(writer, request.encoding, header)?;

    for entry in &entries {
        let rel_path = validate_home_relative_path(&entry.relative_path)?;

        // Omit Antigravity transient WAL/SHM/empty-journal sidecars once their DB is consolidated.
        // Fail closed if a transient sidecar is hardlinked elsewhere in Home so we never emit
        // a dangling hardlink targeting a skipped entry.
        if let Some(parent_db) = is_antigravity_transient_sidecar(&rel_path) {
            if validated_sessions
                .antigravity_copies
                .contains_key(&parent_db)
            {
                let inode = image.read_inode(entry.ino)?;
                if !inode.is_reg() || inode.links_count != 1 {
                    return Err(HomeArchiveError::SessionValidation(format!(
                        "Antigravity transient sidecar {} must be a single-link regular file",
                        rel_path.display()
                    )));
                }
                continue;
            }
            // Reject non-empty orphan rollback journals.
            if rel_path
                .file_name()
                .and_then(OsStr::to_str)
                .is_some_and(|name| name.ends_with(".db-journal"))
                && matches!(entry.kind, Ext4LiveKind::Regular { size, .. } if size > 0)
            {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "non-empty Antigravity rollback journal at {}",
                    rel_path.display()
                )));
            }
        }

        let preserved_mode = check_mode_and_owner(
            &rel_path,
            entry.mode,
            entry.uid,
            entry.gid,
            request.owner_policy,
        )?;
        let meta = EntryMeta {
            mode: preserved_mode,
            uid: entry.uid,
            gid: entry.gid,
            mtime_secs: entry.mtime_secs,
            mtime_nanos: entry.mtime_nanos,
        };

        match &entry.kind {
            Ext4LiveKind::Directory => {
                write_directory_entry(&mut builder, &mut entries_hasher, &rel_path, meta)?;
            }
            Ext4LiveKind::Symlink { target } => {
                validate_symlink_target(&rel_path, target)?;
                write_symlink_entry(&mut builder, &mut entries_hasher, &rel_path, meta, target)?;
            }
            Ext4LiveKind::Hardlink {
                target_relative_path,
            } => {
                let target_rel = validate_home_relative_path(target_relative_path)?;
                write_hardlink_entry(
                    &mut builder,
                    &mut entries_hasher,
                    &rel_path,
                    meta,
                    &target_rel,
                )?;
            }
            Ext4LiveKind::Regular {
                size,
                extents,
                is_sparse,
            } => {
                if let Some(copy) = validated_sessions.antigravity_copies.get(&rel_path) {
                    let staged_file_path = copy.home.path().join(&copy.relative_path);
                    let mut file = File::open(&staged_file_path).map_err(|error| {
                        HomeArchiveError::Io(format!("open consolidated Antigravity DB: {error}"))
                    })?;
                    let digest = write_plain_regular_from_reader(
                        &mut builder,
                        &mut entries_hasher,
                        &rel_path,
                        meta,
                        copy.bytes,
                        &mut file,
                    )?;
                    if digest != hex::encode(copy.sha256) {
                        return Err(HomeArchiveError::SessionValidation(
                            "consolidated Antigravity DB digest mismatch".into(),
                        ));
                    }
                } else if let Some((expected_len, expected_sha)) =
                    validated_sessions.non_antigravity_digests.get(&rel_path)
                {
                    if size != expected_len {
                        return Err(HomeArchiveError::SessionValidation(
                            "session file length changed".into(),
                        ));
                    }
                    let mut reader = Ext4FileReader::new(image, *size, extents);
                    let digest = write_plain_regular_from_reader(
                        &mut builder,
                        &mut entries_hasher,
                        &rel_path,
                        meta,
                        *size,
                        &mut reader,
                    )?;
                    if &digest != expected_sha {
                        return Err(HomeArchiveError::SessionValidation(
                            "session file digest mismatch".into(),
                        ));
                    }
                } else if *is_sparse {
                    write_sparse_regular_from_ext4(
                        &mut builder,
                        &mut entries_hasher,
                        image,
                        &rel_path,
                        meta,
                        *size,
                        extents,
                    )?;
                } else {
                    let mut reader = Ext4FileReader::new(image, *size, extents);
                    write_plain_regular_from_reader(
                        &mut builder,
                        &mut entries_hasher,
                        &rel_path,
                        meta,
                        *size,
                        &mut reader,
                    )?;
                }
            }
        }
    }

    finish_archive(builder, header, entries_hasher, validated_sessions.proofs)
}

fn export_directory_session_only<W: Write>(
    home_dir: &Path,
    root: &Dir,
    selected: &SessionSource,
    request: &HomeExportRequest,
    header: &HomeArchiveHeader,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let verify_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create verify stage dir: {error}")))?;
    let copy = selected
        .copy_to(home_dir, verify_stage.path())
        .map_err(|error| {
            HomeArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {error}",
                selected.framework_name()
            ))
        })?;
    let rel_path = validate_home_relative_path(&copy.relative_path)?;
    let (ancestors, file_meta) =
        collect_dir_ancestors_and_file_meta(root, &rel_path, request.owner_policy)?;

    let proof = SessionProof {
        source: selected.clone(),
        relative_path: path_to_utf8(&rel_path)?,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        sha256: hex::encode(copy.sha256),
        sidecars: Vec::new(),
    };

    let (mut builder, mut entries_hasher) = start_archive(writer, request.encoding, header)?;

    for (dir_rel, dir_meta) in ancestors {
        write_directory_entry(&mut builder, &mut entries_hasher, &dir_rel, dir_meta)?;
    }

    let staged_file_path = copy.home.path().join(&copy.relative_path);
    let mut staged_file = File::open(&staged_file_path)
        .map_err(|error| HomeArchiveError::Io(format!("open validated session file: {error}")))?;
    let digest = write_plain_regular_from_reader(
        &mut builder,
        &mut entries_hasher,
        &rel_path,
        file_meta,
        copy.bytes,
        &mut staged_file,
    )?;
    if digest != proof.sha256 {
        return Err(HomeArchiveError::SessionValidation(
            "session file digest changed while writing archive".into(),
        ));
    }

    finish_archive(builder, header, entries_hasher, vec![proof])
}

fn export_directory_full<W: Write>(
    home_dir: &Path,
    root: &Dir,
    excluded_mounts: &BTreeSet<PathBuf>,
    request: &HomeExportRequest,
    header: &HomeArchiveHeader,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let verify_stage = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create verify stage dir: {error}")))?;
    let validated_sessions = validate_staged_sessions(
        home_dir,
        verify_stage.path(),
        request.selected_session.as_ref(),
    )?;

    let root_mount = root
        .identity()
        .map_err(|error| HomeArchiveError::Io(format!("stat home mount identity: {error}")))?;
    let (mut builder, mut entries_hasher) = start_archive(writer, request.encoding, header)?;

    let mut walk_ctx = DirWalkContext {
        root_mount,
        excluded_mounts,
        owner_policy: request.owner_policy,
        validated_sessions: &validated_sessions,
        seen_reg_inodes: BTreeMap::new(),
        visited_count: 0,
        builder: &mut builder,
        entries_hasher: &mut entries_hasher,
    };
    walk_and_export_dir(root, Path::new(""), 0, &mut walk_ctx)?;

    finish_archive(builder, header, entries_hasher, validated_sessions.proofs)
}

struct DirWalkContext<'a, W: Write> {
    root_mount: guest_contracts::nofollow_fs::FileIdentity,
    excluded_mounts: &'a BTreeSet<PathBuf>,
    owner_policy: HomeOwnerPolicy,
    validated_sessions: &'a ValidatedSessionSet,
    seen_reg_inodes: BTreeMap<(u64, u64), PathBuf>,
    visited_count: usize,
    builder: &'a mut ArchiveBuilder<W>,
    entries_hasher: &'a mut EntriesHasher,
}

fn walk_and_export_dir<W: Write>(
    dir: &Dir,
    rel_dir: &Path,
    depth: usize,
    ctx: &mut DirWalkContext<'_, W>,
) -> Result<(), HomeArchiveError> {
    if depth > MAX_DIR_EXPORT_DEPTH {
        return Err(HomeArchiveError::InvalidPath(
            "directory nesting exceeds maximum depth".into(),
        ));
    }

    let mut names: Vec<OsString> = Vec::new();
    for entry in dir
        .read_dir()
        .map_err(|error| HomeArchiveError::Io(format!("read directory: {error}")))?
    {
        let entry = entry
            .map_err(|error| HomeArchiveError::Io(format!("read directory entry: {error}")))?;
        names.push(entry.file_name());
    }
    names.sort_by(|left, right| left.as_bytes().cmp(right.as_bytes()));

    for name in names {
        let child_rel = if rel_dir.as_os_str().is_empty() {
            PathBuf::from(&name)
        } else {
            rel_dir.join(&name)
        };
        let child_rel = validate_home_relative_path(&child_rel)?;

        if is_excluded_for_export(&child_rel, ctx.excluded_mounts) {
            continue;
        }
        if let Some(parent_db) = is_antigravity_transient_sidecar(&child_rel)
            && ctx
                .validated_sessions
                .antigravity_copies
                .contains_key(&parent_db)
        {
            let name_cstr = CString::new(name.as_bytes()).map_err(|_| {
                HomeArchiveError::InvalidPath(format!("NUL byte in name {}", child_rel.display()))
            })?;
            let sidecar_stat = rustix::fs::statat(
                dir.as_file(),
                name_cstr.as_c_str(),
                AtFlags::SYMLINK_NOFOLLOW,
            )
            .map_err(|error| {
                HomeArchiveError::Io(format!("stat {}: {error}", child_rel.display()))
            })?;
            if (sidecar_stat.st_mode & libc::S_IFMT) != libc::S_IFREG || sidecar_stat.st_nlink != 1
            {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "Antigravity transient sidecar {} must be a single-link regular file",
                    child_rel.display()
                )));
            }
            continue;
        }

        let name_cstr = CString::new(name.as_bytes()).map_err(|_| {
            HomeArchiveError::InvalidPath(format!("NUL byte in name {}", child_rel.display()))
        })?;
        let stat = rustix::fs::statat(
            dir.as_file(),
            name_cstr.as_c_str(),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .map_err(|error| HomeArchiveError::Io(format!("stat {}: {error}", child_rel.display())))?;

        let file_type = stat.st_mode & libc::S_IFMT;
        if file_type == libc::S_IFDIR {
            let child_dir = dir.open_child_dir(&name).map_err(|error| {
                HomeArchiveError::Io(format!("open dir {}: {error}", child_rel.display()))
            })?;
            let child_identity = child_dir.identity().map_err(|error| {
                HomeArchiveError::Io(format!("identity of {}: {error}", child_rel.display()))
            })?;
            // Skip unrelated mounts inside the Home tree cleanly.
            if child_identity.ensure_same_mount(ctx.root_mount).is_err() {
                continue;
            }
            ctx.visited_count += 1;
            if ctx.visited_count > MAX_DIR_EXPORT_ENTRIES {
                return Err(HomeArchiveError::LimitExceeded(
                    "home directory exceeds maximum entry count".into(),
                ));
            }
            let child_meta = child_dir.as_file().metadata().map_err(|error| {
                HomeArchiveError::Io(format!("fstat dir {}: {error}", child_rel.display()))
            })?;
            let mode = check_mode_and_owner(
                &child_rel,
                child_meta.mode() & 0o7777,
                child_meta.uid(),
                child_meta.gid(),
                ctx.owner_policy,
            )?;
            let meta = EntryMeta {
                mode,
                uid: child_meta.uid(),
                gid: child_meta.gid(),
                mtime_secs: child_meta.mtime(),
                mtime_nanos: u32::try_from(child_meta.mtime_nsec()).unwrap_or(0),
            };
            write_directory_entry(ctx.builder, ctx.entries_hasher, &child_rel, meta)?;
            walk_and_export_dir(&child_dir, &child_rel, depth + 1, ctx)?;
        } else if file_type == libc::S_IFREG {
            let mut file = dir.open_child_file(&name).map_err(|error| {
                HomeArchiveError::Io(format!("open file {}: {error}", child_rel.display()))
            })?;
            let identity = file_identity(&file).map_err(|error| {
                HomeArchiveError::Io(format!("identity of {}: {error}", child_rel.display()))
            })?;
            // Skip bind-mounted files from unrelated mounts cleanly.
            if identity.ensure_same_mount(ctx.root_mount).is_err() {
                continue;
            }
            let file_meta = file.metadata().map_err(|error| {
                HomeArchiveError::Io(format!("fstat file {}: {error}", child_rel.display()))
            })?;
            if !file_meta.is_file() {
                return Err(HomeArchiveError::UnsupportedEntry(format!(
                    "non-regular file raced at {}",
                    child_rel.display()
                )));
            }
            ctx.visited_count += 1;
            if ctx.visited_count > MAX_DIR_EXPORT_ENTRIES {
                return Err(HomeArchiveError::LimitExceeded(
                    "home directory exceeds maximum entry count".into(),
                ));
            }
            let mode = check_mode_and_owner(
                &child_rel,
                file_meta.mode() & 0o7777,
                file_meta.uid(),
                file_meta.gid(),
                ctx.owner_policy,
            )?;
            let meta = EntryMeta {
                mode,
                uid: file_meta.uid(),
                gid: file_meta.gid(),
                mtime_secs: file_meta.mtime(),
                mtime_nanos: u32::try_from(file_meta.mtime_nsec()).unwrap_or(0),
            };

            let inode_key = (file_meta.dev(), file_meta.ino());
            if let Some(first_path) = ctx.seen_reg_inodes.get(&inode_key) {
                write_hardlink_entry(
                    ctx.builder,
                    ctx.entries_hasher,
                    &child_rel,
                    meta,
                    first_path,
                )?;
                continue;
            }
            ctx.seen_reg_inodes.insert(inode_key, child_rel.clone());

            if let Some(copy) = ctx.validated_sessions.antigravity_copies.get(&child_rel) {
                let staged_file_path = copy.home.path().join(&copy.relative_path);
                let mut consolidated = File::open(&staged_file_path).map_err(|error| {
                    HomeArchiveError::Io(format!("open consolidated Antigravity DB: {error}"))
                })?;
                let digest = write_plain_regular_from_reader(
                    ctx.builder,
                    ctx.entries_hasher,
                    &child_rel,
                    meta,
                    copy.bytes,
                    &mut consolidated,
                )?;
                if digest != hex::encode(copy.sha256) {
                    return Err(HomeArchiveError::SessionValidation(
                        "consolidated Antigravity DB digest mismatch".into(),
                    ));
                }
            } else if let Some((expected_len, expected_sha)) = ctx
                .validated_sessions
                .non_antigravity_digests
                .get(&child_rel)
            {
                let size = file_meta.len();
                if size != *expected_len {
                    return Err(HomeArchiveError::SessionValidation(
                        "session file length changed during export".into(),
                    ));
                }
                let digest = write_plain_regular_from_reader(
                    ctx.builder,
                    ctx.entries_hasher,
                    &child_rel,
                    meta,
                    size,
                    &mut file,
                )?;
                if &digest != expected_sha {
                    return Err(HomeArchiveError::SessionValidation(
                        "session file digest changed during export".into(),
                    ));
                }
            } else {
                let size = file_meta.len();
                let sparse_segments =
                    detect_file_sparse_segments(&file, size).map_err(|error| {
                        HomeArchiveError::Io(format!(
                            "probe sparse extents for {}: {error}",
                            child_rel.display()
                        ))
                    })?;
                if let Some(segments) = sparse_segments {
                    write_sparse_regular_from_file(
                        ctx.builder,
                        ctx.entries_hasher,
                        &mut file,
                        &child_rel,
                        meta,
                        size,
                        &segments,
                    )?;
                } else {
                    write_plain_regular_from_reader(
                        ctx.builder,
                        ctx.entries_hasher,
                        &child_rel,
                        meta,
                        size,
                        &mut file,
                    )?;
                }
            }
        } else if file_type == libc::S_IFLNK {
            ctx.visited_count += 1;
            if ctx.visited_count > MAX_DIR_EXPORT_ENTRIES {
                return Err(HomeArchiveError::LimitExceeded(
                    "home directory exceeds maximum entry count".into(),
                ));
            }
            let mode = check_mode_and_owner(
                &child_rel,
                stat.st_mode & 0o7777,
                stat.st_uid,
                stat.st_gid,
                ctx.owner_policy,
            )?;
            let target_cstr =
                rustix::fs::readlinkat(dir.as_file(), name_cstr.as_c_str(), Vec::new()).map_err(
                    |error| {
                        HomeArchiveError::Io(format!("readlink {}: {error}", child_rel.display()))
                    },
                )?;
            let target = OsStr::from_bytes(target_cstr.as_bytes());
            validate_symlink_target(&child_rel, target)?;
            let meta = EntryMeta {
                mode,
                uid: stat.st_uid,
                gid: stat.st_gid,
                mtime_secs: stat.st_mtime,
                mtime_nanos: u32::try_from(stat.st_mtime_nsec).unwrap_or(0),
            };
            write_symlink_entry(ctx.builder, ctx.entries_hasher, &child_rel, meta, target)?;
        } else {
            return Err(HomeArchiveError::UnsupportedEntry(format!(
                "unsupported file type {file_type:#06o} at {}",
                child_rel.display()
            )));
        }
    }

    Ok(())
}

fn validate_staged_sessions(
    session_home: &Path,
    verify_scratch: &Path,
    selected_session: Option<&SessionSource>,
) -> Result<ValidatedSessionSet, HomeArchiveError> {
    let discovered = discover_session_sources(session_home).map_err(|error| {
        HomeArchiveError::SessionValidation(format!("discover sessions failed: {error}"))
    })?;

    if let Some(selected) = selected_session
        && !discovered.iter().any(|item| &item.source == selected)
    {
        return Err(HomeArchiveError::SessionValidation(format!(
            "requested {} session not found in home snapshot",
            selected.framework_name()
        )));
    }

    let mut proofs = Vec::with_capacity(discovered.len());
    let mut antigravity_copies = BTreeMap::new();
    let mut non_antigravity_digests = BTreeMap::new();

    for item in discovered {
        let copy = item
            .source
            .copy_to(session_home, verify_scratch)
            .map_err(|error| {
                HomeArchiveError::SessionValidation(format!(
                    "{} session at {} failed validation: {error}",
                    item.source.framework_name(),
                    item.relative_path.display()
                ))
            })?;
        let rel_path = validate_home_relative_path(&copy.relative_path)?;
        let sha_hex = hex::encode(copy.sha256);
        proofs.push(SessionProof {
            source: item.source.clone(),
            relative_path: path_to_utf8(&rel_path)?,
            stored_bytes: copy.bytes,
            decoded_bytes: copy.decoded_bytes,
            sha256: sha_hex.clone(),
            sidecars: Vec::new(),
        });
        if matches!(item.source, SessionSource::Antigravity(_)) {
            antigravity_copies.insert(rel_path, copy);
        } else {
            non_antigravity_digests.insert(rel_path, (copy.bytes, sha_hex));
        }
    }

    proofs.sort_by(|a, b| a.relative_path.cmp(&b.relative_path));

    Ok(ValidatedSessionSet {
        proofs,
        antigravity_copies,
        non_antigravity_digests,
    })
}

fn stage_selected_session_from_ext4(
    image: &Ext4Image,
    selected: &SessionSource,
    stage_root: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<(), HomeArchiveError> {
    match selected {
        SessionSource::ClaudeCode(id) => {
            let rel = PathBuf::from(CLAUDE_PROJECTS_REL).join(format!("{id}.jsonl"));
            stage_single_ext4_session_file(image, &rel, stage_root, owner_policy, true)?;
        }
        SessionSource::Pi { file, .. } => {
            let leaf = pi_session_file_name(file).ok_or_else(|| {
                HomeArchiveError::SessionValidation("invalid Pi session filename".into())
            })?;
            let rel = PathBuf::from(PI_SESSIONS_REL).join(leaf);
            stage_single_ext4_session_file(image, &rel, stage_root, owner_policy, true)?;
        }
        SessionSource::Antigravity(id) => {
            let rel = PathBuf::from(ANTIGRAVITY_CONVERSATIONS_REL).join(format!("{id}.db"));
            stage_single_ext4_session_file(image, &rel, stage_root, owner_policy, true)?;
            for suffix in ["-wal", "-journal"] {
                let sidecar_rel =
                    PathBuf::from(ANTIGRAVITY_CONVERSATIONS_REL).join(format!("{id}.db{suffix}"));
                stage_single_ext4_session_file(
                    image,
                    &sidecar_rel,
                    stage_root,
                    owner_policy,
                    false,
                )?;
            }
        }
        SessionSource::Codex(id) => {
            let Some(base_inode) = image.lookup_path(Path::new(CODEX_SESSIONS_REL))? else {
                return Err(HomeArchiveError::SessionValidation(
                    "missing Codex sessions directory".into(),
                ));
            };
            if !base_inode.is_dir() {
                return Err(HomeArchiveError::SessionValidation(
                    "Codex sessions path is not a directory".into(),
                ));
            }
            let target_id = guest_contracts::codex_thread_id::CodexThreadId::parse(id)
                .ok_or_else(|| {
                    HomeArchiveError::SessionValidation("invalid Codex thread ID".into())
                })?
                .into_string();
            let mut matched = Vec::new();
            scan_ext4_codex_rollouts(
                image,
                &base_inode,
                Path::new(CODEX_SESSIONS_REL),
                0,
                &target_id,
                &mut matched,
            )?;
            if matched.is_empty() {
                return Err(HomeArchiveError::SessionValidation(
                    "selected Codex rollout not found in ext4 image".into(),
                ));
            }
            for rel in matched {
                stage_single_ext4_session_file(image, &rel, stage_root, owner_policy, true)?;
            }
        }
    }
    Ok(())
}

fn scan_ext4_codex_rollouts(
    image: &Ext4Image,
    dir_inode: &Ext4Inode,
    rel_dir: &Path,
    depth: usize,
    target_thread: &str,
    out: &mut Vec<PathBuf>,
) -> Result<(), HomeArchiveError> {
    for (name, ino) in image.list_dir(dir_inode)? {
        let Some(name_str) = name.to_str() else {
            continue;
        };
        if depth == 3 {
            if codex_rollout_thread_id(name_str).as_deref() == Some(target_thread) {
                out.push(rel_dir.join(name_str));
            }
            continue;
        }
        let valid_part = match depth {
            0 => name_str.len() == 4,
            1 => name_str.len() == 2 && ("01"..="12").contains(&name_str),
            _ => name_str.len() == 2 && ("01"..="31").contains(&name_str),
        } && name_str.bytes().all(|b| b.is_ascii_digit());
        if !valid_part {
            continue;
        }
        let child = image.read_inode(ino)?;
        if !child.is_dir() {
            return Err(HomeArchiveError::SessionValidation(format!(
                "non-directory component inside Codex sessions tree at {}",
                rel_dir.join(name_str).display()
            )));
        }
        scan_ext4_codex_rollouts(
            image,
            &child,
            &rel_dir.join(name_str),
            depth + 1,
            target_thread,
            out,
        )?;
    }
    Ok(())
}

fn stage_single_ext4_session_file(
    image: &Ext4Image,
    rel: &Path,
    stage_root: &Path,
    owner_policy: HomeOwnerPolicy,
    required: bool,
) -> Result<(), HomeArchiveError> {
    let Some(inode) = image.lookup_path(rel)? else {
        return if required {
            Err(HomeArchiveError::SessionValidation(format!(
                "required session file {} not found in ext4 image",
                rel.display()
            )))
        } else {
            Ok(())
        };
    };
    if !inode.is_reg() || inode.links_count != 1 {
        return Err(HomeArchiveError::SessionValidation(format!(
            "session file {} must be a single-link regular file",
            rel.display()
        )));
    }
    check_mode_and_owner(rel, inode.perm_bits(), inode.uid, inode.gid, owner_policy)?;
    let extents = image.read_inode_extents(&inode)?;
    stage_ext4_regular_to_path(
        image,
        stage_root,
        rel,
        inode.size,
        &extents,
        inode.mtime_secs,
        inode.mtime_nanos,
    )
}

fn stage_all_sessions_from_ext4(
    image: &Ext4Image,
    entries: &[Ext4LiveEntry],
    stage_root: &Path,
) -> Result<(), HomeArchiveError> {
    for entry in entries {
        if is_canonical_session_ancestor(&entry.relative_path)
            && !matches!(entry.kind, Ext4LiveKind::Directory)
        {
            return Err(HomeArchiveError::SessionValidation(format!(
                "canonical session ancestor {} must be a directory",
                entry.relative_path.display()
            )));
        }
        if !is_canonical_session_candidate(&entry.relative_path) {
            continue;
        }
        match &entry.kind {
            Ext4LiveKind::Regular { size, extents, .. } => {
                // Reject hardlinked session files by checking inode link count.
                let inode = image.read_inode(entry.ino)?;
                if inode.links_count != 1 {
                    return Err(HomeArchiveError::SessionValidation(format!(
                        "canonical session file {} has nlink={}",
                        entry.relative_path.display(),
                        inode.links_count
                    )));
                }
                stage_ext4_regular_to_path(
                    image,
                    stage_root,
                    &entry.relative_path,
                    *size,
                    extents,
                    entry.mtime_secs,
                    entry.mtime_nanos,
                )?;
            }
            Ext4LiveKind::Symlink { .. }
            | Ext4LiveKind::Hardlink { .. }
            | Ext4LiveKind::Directory => {
                return Err(HomeArchiveError::SessionValidation(format!(
                    "canonical session slot {} is not a single-link regular file",
                    entry.relative_path.display()
                )));
            }
        }
    }
    Ok(())
}

fn is_canonical_session_ancestor(rel: &Path) -> bool {
    const FIXED_ANCESTORS: &[&str] = &[
        ".claude",
        ".claude/projects",
        CLAUDE_PROJECTS_REL,
        ".codex",
        CODEX_SESSIONS_REL,
        ".pi",
        ".pi/agent",
        ".pi/agent/sessions",
        PI_SESSIONS_REL,
        ".gemini",
        ".gemini/antigravity-cli",
        ANTIGRAVITY_CONVERSATIONS_REL,
    ];
    if FIXED_ANCESTORS.iter().any(|p| rel == Path::new(p)) {
        return true;
    }
    if let Ok(rest) = rel.strip_prefix(CODEX_SESSIONS_REL) {
        let parts: Vec<&str> = rest
            .components()
            .filter_map(|c| match c {
                Component::Normal(p) => p.to_str(),
                _ => None,
            })
            .collect();
        return match parts.as_slice() {
            [year] => year.len() == 4 && year.bytes().all(|b| b.is_ascii_digit()),
            [year, month] => {
                year.len() == 4
                    && month.len() == 2
                    && ("01"..="12").contains(month)
                    && year.bytes().all(|b| b.is_ascii_digit())
                    && month.bytes().all(|b| b.is_ascii_digit())
            }
            [year, month, day] => {
                year.len() == 4
                    && month.len() == 2
                    && ("01"..="12").contains(month)
                    && day.len() == 2
                    && ("01"..="31").contains(day)
                    && year.bytes().all(|b| b.is_ascii_digit())
                    && month.bytes().all(|b| b.is_ascii_digit())
                    && day.bytes().all(|b| b.is_ascii_digit())
            }
            _ => false,
        };
    }
    false
}

fn is_canonical_session_candidate(rel: &Path) -> bool {
    let Some(parent) = rel.parent() else {
        return false;
    };
    let Some(name) = rel.file_name().and_then(OsStr::to_str) else {
        return false;
    };

    if parent == Path::new(CLAUDE_PROJECTS_REL) {
        return name
            .strip_suffix(".jsonl")
            .is_some_and(guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id);
    }
    if parent == Path::new(PI_SESSIONS_REL) {
        let canonical = Path::new("/home/user").join(rel);
        return pi_session_file_name(&canonical).is_some();
    }
    if parent == Path::new(ANTIGRAVITY_CONVERSATIONS_REL) {
        if let Some(stem) = name.strip_suffix(".db") {
            return uuid::Uuid::try_parse(stem).is_ok_and(|parsed| parsed.to_string() == stem);
        }
        for suffix in [".db-wal", ".db-journal"] {
            if let Some(stem) = name.strip_suffix(suffix) {
                return uuid::Uuid::try_parse(stem).is_ok_and(|parsed| parsed.to_string() == stem);
            }
        }
        return false;
    }
    if let Ok(rest) = rel.strip_prefix(CODEX_SESSIONS_REL) {
        let parts: Vec<&str> = rest
            .components()
            .filter_map(|c| match c {
                Component::Normal(p) => p.to_str(),
                _ => None,
            })
            .collect();
        if let [year, month, day, leaf] = parts.as_slice() {
            return year.len() == 4
                && month.len() == 2
                && ("01"..="12").contains(month)
                && day.len() == 2
                && ("01"..="31").contains(day)
                && year.bytes().all(|b| b.is_ascii_digit())
                && month.bytes().all(|b| b.is_ascii_digit())
                && day.bytes().all(|b| b.is_ascii_digit())
                && codex_rollout_thread_id(leaf).is_some();
        }
    }
    false
}

fn stage_ext4_regular_to_path(
    image: &Ext4Image,
    stage_root: &Path,
    rel: &Path,
    size: u64,
    extents: &[PhysicalExtent],
    mtime_secs: i64,
    mtime_nanos: u32,
) -> Result<(), HomeArchiveError> {
    let dest = stage_root.join(rel);
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|error| {
            HomeArchiveError::Io(format!(
                "create session stage parent {}: {error}",
                parent.display()
            ))
        })?;
    }
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&dest)
        .map_err(|error| {
            HomeArchiveError::Io(format!("create staged session {}: {error}", dest.display()))
        })?;
    let mut reader = Ext4FileReader::new(image, size, extents);
    io::copy(&mut reader, &mut file).map_err(|error| {
        HomeArchiveError::Io(format!("copy ext4 session {}: {error}", rel.display()))
    })?;
    set_file_mtime(&file, mtime_secs, mtime_nanos)?;
    Ok(())
}

fn collect_ext4_ancestor_dirs(
    image: &Ext4Image,
    rel: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<Vec<(PathBuf, EntryMeta)>, HomeArchiveError> {
    let mut out = Vec::new();
    let mut prefix = PathBuf::new();
    let Some(parent) = rel.parent() else {
        return Ok(out);
    };
    for component in parent.components() {
        let Component::Normal(part) = component else {
            return Err(HomeArchiveError::InvalidPath(
                "non-normal ancestor component".into(),
            ));
        };
        prefix.push(part);
        let inode = image.lookup_path(&prefix)?.ok_or_else(|| {
            HomeArchiveError::SessionValidation(format!(
                "missing ancestor directory {}",
                prefix.display()
            ))
        })?;
        if !inode.is_dir() {
            return Err(HomeArchiveError::SessionValidation(format!(
                "ancestor {} is not a directory",
                prefix.display()
            )));
        }
        let mode = check_mode_and_owner(
            &prefix,
            inode.perm_bits(),
            inode.uid,
            inode.gid,
            owner_policy,
        )?;
        out.push((
            prefix.clone(),
            EntryMeta {
                mode,
                uid: inode.uid,
                gid: inode.gid,
                mtime_secs: inode.mtime_secs,
                mtime_nanos: inode.mtime_nanos,
            },
        ));
    }
    Ok(out)
}

fn collect_dir_ancestors_and_file_meta(
    root: &Dir,
    rel: &Path,
    owner_policy: HomeOwnerPolicy,
) -> Result<(Vec<(PathBuf, EntryMeta)>, EntryMeta), HomeArchiveError> {
    let root_mount = root
        .identity()
        .map_err(|error| HomeArchiveError::Io(format!("home mount identity: {error}")))?;
    let mut current = root
        .try_clone()
        .map_err(|error| HomeArchiveError::Io(format!("clone home dir fd: {error}")))?;
    let mut ancestors = Vec::new();
    let mut prefix = PathBuf::new();
    if let Some(parent) = rel.parent() {
        for component in parent.components() {
            let Component::Normal(part) = component else {
                return Err(HomeArchiveError::InvalidPath(
                    "non-normal ancestor component".into(),
                ));
            };
            prefix.push(part);
            current = current.open_child_dir(part).map_err(|error| {
                HomeArchiveError::SessionValidation(format!(
                    "open ancestor {}: {error}",
                    prefix.display()
                ))
            })?;
            current
                .identity()
                .and_then(|id| id.ensure_same_mount(root_mount))
                .map_err(|error| {
                    HomeArchiveError::SessionValidation(format!(
                        "ancestor {} crossed mount boundary: {error}",
                        prefix.display()
                    ))
                })?;
            let meta = current.as_file().metadata().map_err(|error| {
                HomeArchiveError::Io(format!("stat ancestor {}: {error}", prefix.display()))
            })?;
            let mode = check_mode_and_owner(
                &prefix,
                meta.mode() & 0o7777,
                meta.uid(),
                meta.gid(),
                owner_policy,
            )?;
            ancestors.push((
                prefix.clone(),
                EntryMeta {
                    mode,
                    uid: meta.uid(),
                    gid: meta.gid(),
                    mtime_secs: meta.mtime(),
                    mtime_nanos: u32::try_from(meta.mtime_nsec()).unwrap_or(0),
                },
            ));
        }
    }
    let leaf = rel
        .file_name()
        .ok_or_else(|| HomeArchiveError::InvalidPath("missing session filename".into()))?;
    let file = current.open_child_file(leaf).map_err(|error| {
        HomeArchiveError::SessionValidation(format!("open session {}: {error}", rel.display()))
    })?;
    let meta = file.metadata().map_err(|error| {
        HomeArchiveError::Io(format!("stat session {}: {error}", rel.display()))
    })?;
    let mode = check_mode_and_owner(
        rel,
        meta.mode() & 0o7777,
        meta.uid(),
        meta.gid(),
        owner_policy,
    )?;
    let file_meta = EntryMeta {
        mode,
        uid: meta.uid(),
        gid: meta.gid(),
        mtime_secs: meta.mtime(),
        mtime_nanos: u32::try_from(meta.mtime_nsec()).unwrap_or(0),
    };
    Ok((ancestors, file_meta))
}

type ArchiveBuilder<W> =
    tar::Builder<zstd::stream::write::Encoder<'static, HashingCountingWriter<W>>>;

fn start_archive<W: Write>(
    writer: W,
    encoding: ArchiveEncoding,
    header: &HomeArchiveHeader,
) -> Result<(ArchiveBuilder<W>, EntriesHasher), HomeArchiveError> {
    let counting = HashingCountingWriter::new(writer);
    let mut encoder = zstd::stream::write::Encoder::new(counting, encoding.zstd_level)
        .map_err(|error| HomeArchiveError::Io(format!("init zstd encoder: {error}")))?;
    if encoding.zstd_workers > 1 {
        encoder
            .multithread(encoding.zstd_workers)
            .map_err(|error| HomeArchiveError::Io(format!("configure zstd threads: {error}")))?;
    }
    let mut builder = tar::Builder::new(encoder);

    let header_bytes = serde_json::to_vec(header)
        .map_err(|error| HomeArchiveError::Internal(format!("serialize header: {error}")))?;
    append_metadata_json_entry(&mut builder, HOME_ARCHIVE_HEADER_ENTRY, &header_bytes)?;

    Ok((builder, EntriesHasher::new()))
}

fn finish_archive<W: Write>(
    mut builder: ArchiveBuilder<W>,
    header: &HomeArchiveHeader,
    entries_hasher: EntriesHasher,
    sessions: Vec<SessionProof>,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let entry_count = entries_hasher.entry_count;
    let total_logical_bytes = entries_hasher.total_logical_bytes;
    let total_stored_bytes = entries_hasher.total_stored_bytes;
    let entries_sha256 = entries_hasher.finalize_hex();

    let manifest = HomeArchiveManifest {
        archive_version: header.archive_version,
        home_layout: header.home_layout.clone(),
        home_format_version: header.home_format_version,
        backup_kind: header.backup_kind,
        source_run_id: header.source_run_id,
        logical_image_size_bytes: header.logical_image_size_bytes,
        entry_count,
        total_logical_bytes,
        total_stored_bytes,
        entries_sha256,
        sessions,
    };

    let manifest_bytes = serde_json::to_vec(&manifest)
        .map_err(|error| HomeArchiveError::Internal(format!("serialize manifest: {error}")))?;
    append_metadata_json_entry(&mut builder, HOME_ARCHIVE_MANIFEST_ENTRY, &manifest_bytes)?;

    // Explicit finalization order: tar trailer first, then zstd frame footer.
    let encoder = builder
        .into_inner()
        .map_err(|error| HomeArchiveError::Io(format!("finish tar archive: {error}")))?;
    let counting = encoder
        .finish()
        .map_err(|error| HomeArchiveError::Io(format!("finish zstd frame: {error}")))?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer
        .flush()
        .map_err(|error| HomeArchiveError::Io(format!("flush archive output: {error}")))?;

    Ok(HomeArchiveExport {
        compressed_bytes,
        compressed_sha256,
        header: header.clone(),
        manifest,
    })
}

fn append_metadata_json_entry<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    tar_path: &str,
    bytes: &[u8],
) -> Result<(), HomeArchiveError> {
    let mut header = tar::Header::new_ustar();
    header.set_entry_type(tar::EntryType::Regular);
    header
        .set_path(tar_path)
        .map_err(|error| HomeArchiveError::Internal(format!("set metadata path: {error}")))?;
    header.set_mode(0o444);
    header.set_uid(0);
    header.set_gid(0);
    header.set_mtime(0);
    header.set_size(bytes.len() as u64);
    header.set_cksum();
    builder
        .append(&header, bytes)
        .map_err(|error| HomeArchiveError::Io(format!("append {tar_path}: {error}")))
}

fn write_directory_entry<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    rel_path: &Path,
    meta: EntryMeta,
) -> Result<(), HomeArchiveError> {
    let tar_path = payload_tar_path(rel_path);
    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Directory,
            meta,
            link_target: None,
            payload_size: 0,
            sparse_realsize: None,
        },
        io::empty(),
    )?;
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::Directory,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: 0,
            stored_size: 0,
            content_or_target: &[],
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))
}

fn write_symlink_entry<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    rel_path: &Path,
    meta: EntryMeta,
    target: &OsStr,
) -> Result<(), HomeArchiveError> {
    let tar_path = payload_tar_path(rel_path);
    let target_bytes = target.as_bytes();
    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Symlink,
            meta,
            link_target: Some(target_bytes),
            payload_size: 0,
            sparse_realsize: None,
        },
        io::empty(),
    )?;
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::Symlink,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: 0,
            stored_size: 0,
            content_or_target: target_bytes,
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))
}

fn write_hardlink_entry<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    rel_path: &Path,
    meta: EntryMeta,
    target_rel: &Path,
) -> Result<(), HomeArchiveError> {
    let tar_path = payload_tar_path(rel_path);
    let tar_target = payload_tar_path(target_rel);
    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Link,
            meta,
            link_target: Some(&tar_target),
            payload_size: 0,
            sparse_realsize: None,
        },
        io::empty(),
    )?;
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::Hardlink,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: 0,
            stored_size: 0,
            content_or_target: target_rel.as_os_str().as_bytes(),
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))
}

fn write_plain_regular_from_reader<W: Write, R: Read>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    rel_path: &Path,
    meta: EntryMeta,
    size: u64,
    reader: &mut R,
) -> Result<String, HomeArchiveError> {
    let tar_path = payload_tar_path(rel_path);
    let mut hashing = HashingRead::new(reader, size);
    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Regular,
            meta,
            link_target: None,
            payload_size: size,
            sparse_realsize: None,
        },
        &mut hashing,
    )?;
    let (read_bytes, digest) = hashing.finish();
    if read_bytes != size {
        return Err(HomeArchiveError::Io(format!(
            "short read while archiving {}: expected {size}, read {read_bytes}",
            rel_path.display()
        )));
    }
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::Regular,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: size,
            stored_size: size,
            content_or_target: &digest,
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))?;
    Ok(hex::encode(digest))
}

fn write_sparse_regular_from_ext4<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    image: &Ext4Image,
    rel_path: &Path,
    meta: EntryMeta,
    real_size: u64,
    extents: &[PhysicalExtent],
) -> Result<(), HomeArchiveError> {
    let segments = extents_to_sparse_segments(extents);
    let (map_bytes, data_bytes) = encode_pax_sparse_map(real_size, &segments)?;
    let payload_size = (map_bytes.len() as u64)
        .checked_add(data_bytes)
        .ok_or_else(|| HomeArchiveError::LimitExceeded("sparse tar payload overflow".into()))?;
    let tar_path = payload_tar_path(rel_path);

    let mut data_reader = HashingSparseDataReader::new(
        Ext4SparseDataReader::new(image, extents),
        begin_sparse_content_hasher(real_size, &segments),
        data_bytes,
    );
    let mut combined = io::Cursor::new(map_bytes).chain(&mut data_reader);

    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Regular,
            meta,
            link_target: None,
            payload_size,
            sparse_realsize: Some(real_size),
        },
        &mut combined,
    )?;

    let (read_bytes, digest) = data_reader.finish();
    if read_bytes != data_bytes {
        return Err(HomeArchiveError::Io(format!(
            "short read while archiving sparse {}: expected {data_bytes}, read {read_bytes}",
            rel_path.display()
        )));
    }
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::SparseRegular,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: real_size,
            stored_size: data_bytes,
            content_or_target: &digest,
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))
}

fn write_sparse_regular_from_file<W: Write>(
    builder: &mut ArchiveBuilder<W>,
    entries_hasher: &mut EntriesHasher,
    file: &mut File,
    rel_path: &Path,
    meta: EntryMeta,
    real_size: u64,
    segments: &[SparseSegment],
) -> Result<(), HomeArchiveError> {
    let (map_bytes, data_bytes) = encode_pax_sparse_map(real_size, segments)?;
    let payload_size = (map_bytes.len() as u64)
        .checked_add(data_bytes)
        .ok_or_else(|| HomeArchiveError::LimitExceeded("sparse tar payload overflow".into()))?;
    let tar_path = payload_tar_path(rel_path);

    let mut data_reader = HashingSparseDataReader::new(
        HostSparseDataReader::new(file, segments),
        begin_sparse_content_hasher(real_size, segments),
        data_bytes,
    );
    let mut combined = io::Cursor::new(map_bytes).chain(&mut data_reader);

    append_payload_entry(
        builder,
        PayloadEntrySpec {
            tar_path: &tar_path,
            entry_type: tar::EntryType::Regular,
            meta,
            link_target: None,
            payload_size,
            sparse_realsize: Some(real_size),
        },
        &mut combined,
    )?;

    let (read_bytes, digest) = data_reader.finish();
    if read_bytes != data_bytes {
        return Err(HomeArchiveError::Io(format!(
            "short read while archiving sparse {}: expected {data_bytes}, read {read_bytes}",
            rel_path.display()
        )));
    }
    entries_hasher
        .update(&CanonicalEntryRecord {
            path: rel_path.as_os_str().as_bytes(),
            kind: CanonicalEntryKind::SparseRegular,
            mode: meta.mode,
            uid: meta.uid,
            gid: meta.gid,
            mtime_secs: meta.mtime_secs,
            mtime_nanos: meta.mtime_nanos,
            logical_size: real_size,
            stored_size: data_bytes,
            content_or_target: &digest,
        })
        .map_err(|msg| HomeArchiveError::LimitExceeded(msg.into()))
}

struct PayloadEntrySpec<'a> {
    tar_path: &'a [u8],
    entry_type: tar::EntryType,
    meta: EntryMeta,
    link_target: Option<&'a [u8]>,
    payload_size: u64,
    sparse_realsize: Option<u64>,
}

fn append_payload_entry<W: Write, R: Read>(
    builder: &mut ArchiveBuilder<W>,
    spec: PayloadEntrySpec<'_>,
    reader: R,
) -> Result<(), HomeArchiveError> {
    let PayloadEntrySpec {
        tar_path,
        entry_type,
        meta,
        link_target,
        payload_size,
        sparse_realsize,
    } = spec;
    if payload_size > MAX_USTAR_OCTAL_SIZE {
        return Err(HomeArchiveError::LimitExceeded(
            "single archive entry payload exceeds 8 GiB ustar limit".into(),
        ));
    }

    let mut pax: Vec<(&'static str, Vec<u8>)> = Vec::new();
    let mut header = tar::Header::new_ustar();
    header.set_entry_type(entry_type);

    if let Some(real_size) = sparse_realsize {
        pax.push(("GNU.sparse.major", b"1".to_vec()));
        pax.push(("GNU.sparse.minor", b"0".to_vec()));
        pax.push(("GNU.sparse.realsize", real_size.to_string().into_bytes()));
        pax.push(("GNU.sparse.name", tar_path.to_vec()));
        pax.push(("path", tar_path.to_vec()));
        if header
            .set_path(Path::new(OsStr::from_bytes(tar_path)))
            .is_err()
        {
            header.set_path("home/pax-sparse").map_err(|error| {
                HomeArchiveError::Internal(format!("set fallback path: {error}"))
            })?;
        }
    } else if header
        .set_path(Path::new(OsStr::from_bytes(tar_path)))
        .is_err()
    {
        pax.push(("path", tar_path.to_vec()));
        header
            .set_path("home/pax-entry")
            .map_err(|error| HomeArchiveError::Internal(format!("set fallback path: {error}")))?;
    }

    if let Some(target) = link_target
        && header
            .set_link_name(Path::new(OsStr::from_bytes(target)))
            .is_err()
    {
        pax.push(("linkpath", target.to_vec()));
        header
            .set_link_name("pax-link")
            .map_err(|error| HomeArchiveError::Internal(format!("set fallback link: {error}")))?;
    }

    header.set_mode(meta.mode);
    if meta.uid <= MAX_USTAR_OCTAL_ID {
        header.set_uid(u64::from(meta.uid));
    } else {
        header.set_uid(0);
        pax.push(("uid", meta.uid.to_string().into_bytes()));
    }
    if meta.gid <= MAX_USTAR_OCTAL_ID {
        header.set_gid(u64::from(meta.gid));
    } else {
        header.set_gid(0);
        pax.push(("gid", meta.gid.to_string().into_bytes()));
    }

    if meta.mtime_nanos == 0 && (0..=MAX_USTAR_OCTAL_MTIME).contains(&meta.mtime_secs) {
        header.set_mtime(meta.mtime_secs as u64);
    } else {
        header.set_mtime(meta.mtime_secs.clamp(0, MAX_USTAR_OCTAL_MTIME) as u64);
        pax.push((
            "mtime",
            format_pax_mtime(meta.mtime_secs, meta.mtime_nanos).into_bytes(),
        ));
    }

    header.set_size(payload_size);
    header.set_cksum();

    if !pax.is_empty() {
        builder
            .append_pax_extensions(pax.iter().map(|(k, v)| (*k, v.as_slice())))
            .map_err(|error| HomeArchiveError::Io(format!("append PAX header: {error}")))?;
    }
    builder
        .append(&header, reader)
        .map_err(|error| HomeArchiveError::Io(format!("append tar entry: {error}")))
}

pub(crate) fn format_pax_mtime(secs: i64, nanos: u32) -> String {
    let nanos = nanos.min(999_999_999);
    if nanos == 0 {
        return secs.to_string();
    }
    if secs >= 0 {
        format!("{secs}.{nanos:09}")
    } else {
        // Unix timespec (-1, 500_000_000) == -0.500000000
        let abs_whole = secs
            .checked_add(1)
            .map(i64::unsigned_abs)
            .unwrap_or(u64::MAX);
        let abs_frac = 1_000_000_000u32 - nanos;
        format!("-{abs_whole}.{abs_frac:09}")
    }
}

fn payload_tar_path(rel_path: &Path) -> Vec<u8> {
    let rel_bytes = rel_path.as_os_str().as_bytes();
    let mut out = Vec::with_capacity(HOME_ARCHIVE_PAYLOAD_PREFIX.len() + rel_bytes.len());
    out.extend_from_slice(HOME_ARCHIVE_PAYLOAD_PREFIX.as_bytes());
    out.extend_from_slice(rel_bytes);
    out
}

fn path_to_utf8(path: &Path) -> Result<String, HomeArchiveError> {
    path.to_str()
        .map(ToOwned::to_owned)
        .ok_or_else(|| HomeArchiveError::InvalidPath("session path is not valid UTF-8".into()))
}

fn set_file_mtime(file: &File, secs: i64, nanos: u32) -> Result<(), HomeArchiveError> {
    let ts = Timespec {
        tv_sec: secs,
        tv_nsec: i64::from(nanos.min(999_999_999)),
    };
    let times = Timestamps {
        last_access: ts,
        last_modification: ts,
    };
    rustix::fs::futimens(file, &times)
        .map_err(|error| HomeArchiveError::Io(format!("set file mtime: {error}")))
}

struct HashingRead<'a, R> {
    inner: &'a mut R,
    hasher: Sha256,
    remaining: u64,
    read: u64,
}

impl<'a, R> HashingRead<'a, R> {
    fn new(inner: &'a mut R, expected: u64) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            remaining: expected,
            read: 0,
        }
    }

    fn finish(self) -> (u64, [u8; 32]) {
        (self.read, self.hasher.finalize().into())
    }
}

impl<R: Read> Read for HashingRead<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 || buf.is_empty() {
            return Ok(0);
        }
        let max_len = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..max_len)
            .ok_or_else(|| io::Error::other("hash reader slice"))?;
        let n = self.inner.read(slice)?;
        let chunk = slice
            .get(..n)
            .ok_or_else(|| io::Error::other("hash reader read slice"))?;
        self.hasher.update(chunk);
        self.remaining -= n as u64;
        self.read += n as u64;
        Ok(n)
    }
}

struct HashingSparseDataReader<R> {
    inner: R,
    hasher: Sha256,
    remaining: u64,
    read: u64,
}

impl<R> HashingSparseDataReader<R> {
    fn new(inner: R, hasher: Sha256, expected: u64) -> Self {
        Self {
            inner,
            hasher,
            remaining: expected,
            read: 0,
        }
    }

    fn finish(self) -> (u64, [u8; 32]) {
        (self.read, self.hasher.finalize().into())
    }
}

impl<R: Read> Read for HashingSparseDataReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 || buf.is_empty() {
            return Ok(0);
        }
        let max_len = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..max_len)
            .ok_or_else(|| io::Error::other("sparse hash reader slice"))?;
        let n = self.inner.read(slice)?;
        let chunk = slice
            .get(..n)
            .ok_or_else(|| io::Error::other("sparse hash reader read slice"))?;
        self.hasher.update(chunk);
        self.remaining -= n as u64;
        self.read += n as u64;
        Ok(n)
    }
}

/// Streams a regular ext4 file logically from `0..size`, emitting zero bytes for any hole.
struct Ext4FileReader<'a> {
    image: &'a Ext4Image,
    size: u64,
    extents: &'a [PhysicalExtent],
    pos: u64,
    ext_idx: usize,
}

impl<'a> Ext4FileReader<'a> {
    fn new(image: &'a Ext4Image, size: u64, extents: &'a [PhysicalExtent]) -> Self {
        Self {
            image,
            size,
            extents,
            pos: 0,
            ext_idx: 0,
        }
    }
}

impl Read for Ext4FileReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.pos >= self.size || buf.is_empty() {
            return Ok(0);
        }
        while let Some(ext) = self.extents.get(self.ext_idx) {
            if self.pos >= ext.logical_offset + ext.len {
                self.ext_idx += 1;
            } else {
                break;
            }
        }
        let remaining_file = self.size - self.pos;
        match self.extents.get(self.ext_idx) {
            Some(ext) if self.pos < ext.logical_offset => {
                // Hole before next extent.
                let hole_len = (ext.logical_offset - self.pos).min(remaining_file);
                let to_fill = usize::try_from(hole_len)
                    .unwrap_or(buf.len())
                    .min(buf.len())
                    .min(STREAM_BUF_BYTES);
                let slice = buf
                    .get_mut(..to_fill)
                    .ok_or_else(|| io::Error::other("ext4 hole fill slice"))?;
                slice.fill(0);
                self.pos += to_fill as u64;
                Ok(to_fill)
            }
            Some(ext) => {
                let within = self.pos - ext.logical_offset;
                let avail = (ext.len - within).min(remaining_file);
                let to_read = usize::try_from(avail)
                    .unwrap_or(buf.len())
                    .min(buf.len())
                    .min(STREAM_BUF_BYTES);
                let slice = buf
                    .get_mut(..to_read)
                    .ok_or_else(|| io::Error::other("ext4 extent read slice"))?;
                self.image
                    .read_exact_at(slice, ext.physical_offset + within)
                    .map_err(|error| io::Error::other(error.to_string()))?;
                self.pos += to_read as u64;
                Ok(to_read)
            }
            None => {
                // Trailing hole to EOF.
                let to_fill = usize::try_from(remaining_file)
                    .unwrap_or(buf.len())
                    .min(buf.len())
                    .min(STREAM_BUF_BYTES);
                let slice = buf
                    .get_mut(..to_fill)
                    .ok_or_else(|| io::Error::other("ext4 trailing hole slice"))?;
                slice.fill(0);
                self.pos += to_fill as u64;
                Ok(to_fill)
            }
        }
    }
}

/// Streams only the initialized physical extents of an ext4 sparse file (skipping holes).
struct Ext4SparseDataReader<'a> {
    image: &'a Ext4Image,
    extents: &'a [PhysicalExtent],
    ext_idx: usize,
    within: u64,
}

impl<'a> Ext4SparseDataReader<'a> {
    fn new(image: &'a Ext4Image, extents: &'a [PhysicalExtent]) -> Self {
        Self {
            image,
            extents,
            ext_idx: 0,
            within: 0,
        }
    }
}

impl Read for Ext4SparseDataReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            let Some(ext) = self.extents.get(self.ext_idx) else {
                return Ok(0);
            };
            if self.within >= ext.len {
                self.ext_idx += 1;
                self.within = 0;
                continue;
            }
            let avail = ext.len - self.within;
            let to_read = usize::try_from(avail)
                .unwrap_or(buf.len())
                .min(buf.len())
                .min(STREAM_BUF_BYTES);
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| io::Error::other("ext4 sparse read slice"))?;
            self.image
                .read_exact_at(slice, ext.physical_offset + self.within)
                .map_err(|error| io::Error::other(error.to_string()))?;
            self.within += to_read as u64;
            return Ok(to_read);
        }
    }
}

/// Streams only the non-hole segments of a real host file (skipping holes via `pread`).
struct HostSparseDataReader<'a> {
    file: &'a File,
    segments: &'a [SparseSegment],
    seg_idx: usize,
    within: u64,
}

impl<'a> HostSparseDataReader<'a> {
    fn new(file: &'a File, segments: &'a [SparseSegment]) -> Self {
        Self {
            file,
            segments,
            seg_idx: 0,
            within: 0,
        }
    }
}

impl Read for HostSparseDataReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        use std::os::unix::fs::FileExt;
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            let Some(seg) = self.segments.get(self.seg_idx) else {
                return Ok(0);
            };
            if self.within >= seg.len {
                self.seg_idx += 1;
                self.within = 0;
                continue;
            }
            let avail = seg.len - self.within;
            let to_read = usize::try_from(avail)
                .unwrap_or(buf.len())
                .min(buf.len())
                .min(STREAM_BUF_BYTES);
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| io::Error::other("host sparse read slice"))?;
            let n = self.file.read_at(slice, seg.offset + self.within)?;
            if n == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "unexpected EOF reading host sparse segment",
                ));
            }
            self.within += n as u64;
            return Ok(n);
        }
    }
}
