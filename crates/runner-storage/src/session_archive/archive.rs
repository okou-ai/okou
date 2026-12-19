//! Versionless single-Session `.tar.zst` streaming encoder and bounded `tar::Archive` importer.

use std::cell::Cell;
use std::collections::BTreeSet;
use std::ffi::CString;
use std::fs::OpenOptions;
use std::io::{self, Cursor, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::rc::Rc;
use std::time::{Duration, UNIX_EPOCH};

use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::parse_canonical_session_path;
use rustix::fs::RenameFlags;
use sha2::{Digest, Sha256};

use super::ext4::{
    extract_ext4_session_files, run_mkfs_ext4, seed_pristine_home_defaults,
    verify_materialized_ext4,
};
use super::{
    MAX_SESSION_ARCHIVE_COMPRESSED_BYTES, MAX_SESSION_ARCHIVE_PAX_BYTES,
    MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG, SessionArchiveError, SessionArchiveExport,
    SessionArchiveImport, SessionExportRequest, SessionImportRequest, UnlinkFileOnDrop,
    private_tempdir_in, validate_absolute_dir_arg,
};

const TAR_BLOCK_BYTES: usize = 512;
const MAX_TAR_METADATA_BYTES: u64 = 16 * 1024;
const MAX_USTAR_OCTAL_VALUE: u64 = 0o77_777_777_777;

/// Export one validated native Session directly from an inactive ext4 image into a
/// versionless single-file `.tar.zst` archive (preserving canonical Home-relative path & `mtime`).
pub fn export_ext4_session_archive<W: Write>(
    image_path: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let source_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(image_path)
        .map_err(|error| {
            SessionArchiveError::Io(format!(
                "open ext4 home image {}: {error}",
                image_path.display()
            ))
        })?;

    let extract_dir = private_tempdir_in(&request.scratch_dir, "export extract dir")?;
    extract_ext4_session_files(source_file, &request.selected_session, extract_dir.path())?;
    pack_extracted_session_archive(extract_dir.path(), request, writer)
}

/// Validate an already-extracted Session directory via `SessionSource::copy_to` and stream the
/// single regular Session file into a versionless `.tar.zst` archive.
pub fn pack_extracted_session_archive<W: Write>(
    extracted_home: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir_arg(extracted_home, "extracted_home")?;
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let verify_dir = private_tempdir_in(&request.scratch_dir, "export verify dir")?;
    let copy = request
        .selected_session
        .copy_to(extracted_home, verify_dir.path())
        .map_err(|error| {
            SessionArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {error}",
                request.selected_session.framework_name()
            ))
        })?;
    let relative_path = copy
        .relative_path
        .to_str()
        .ok_or_else(|| SessionArchiveError::SessionValidation("session path is not UTF-8".into()))?
        .to_owned();

    let staged_path = copy.home.path().join(&copy.relative_path);
    let staged_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&staged_path)
        .map_err(|error| SessionArchiveError::Io(format!("open staged session file: {error}")))?;
    let staged_meta = staged_file
        .metadata()
        .map_err(|error| SessionArchiveError::Io(format!("stat staged session file: {error}")))?;
    if !staged_meta.is_file() || staged_meta.len() != copy.bytes {
        return Err(SessionArchiveError::Io(
            "staged session file changed before archive streaming".into(),
        ));
    }
    let mtime_secs = staged_meta
        .modified()
        .ok()
        .and_then(|ts| ts.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs());

    let counting = BoundedHashingWriter::new(writer, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES);
    let mut encoder = zstd::stream::write::Encoder::new(counting, request.encoding.zstd_level)
        .map_err(|error| SessionArchiveError::Io(format!("init zstd encoder: {error}")))?;
    if request.encoding.zstd_workers > 1 {
        encoder
            .multithread(request.encoding.zstd_workers)
            .map_err(|error| SessionArchiveError::Io(format!("configure zstd threads: {error}")))?;
    }
    let mut builder = tar::Builder::new(encoder);

    let mut hdr = tar::Header::new_ustar();
    let needs_pax_path = hdr.set_path(&relative_path).is_err();
    if needs_pax_path {
        // `tar::Header::set_path` writes `prefix` before failing on >100-byte leaves;
        // reset to a clean ustar header so the fallback path is strictly `"session"`.
        hdr = tar::Header::new_ustar();
        hdr.set_path("session").map_err(|error| {
            SessionArchiveError::Io(format!("set fallback ustar path: {error}"))
        })?;
    }
    hdr.set_entry_type(tar::EntryType::Regular);
    hdr.set_mode(0o600);
    hdr.set_uid(0);
    hdr.set_gid(0);
    let needs_pax_size = copy.bytes > MAX_USTAR_OCTAL_VALUE;
    let needs_pax_mtime = mtime_secs > MAX_USTAR_OCTAL_VALUE;
    hdr.set_mtime(if needs_pax_mtime { 0 } else { mtime_secs });
    hdr.set_size(if needs_pax_size { 0 } else { copy.bytes });

    if needs_pax_path || needs_pax_size || needs_pax_mtime {
        let size_str = copy.bytes.to_string();
        let mtime_str = mtime_secs.to_string();
        let mut pax_items: Vec<(&str, &[u8])> = Vec::with_capacity(3);
        if needs_pax_path {
            pax_items.push(("path", relative_path.as_bytes()));
        }
        if needs_pax_size {
            pax_items.push(("size", size_str.as_bytes()));
        }
        if needs_pax_mtime {
            pax_items.push(("mtime", mtime_str.as_bytes()));
        }
        builder
            .append_pax_extensions(pax_items)
            .map_err(|error| map_write_error(error, "append session PAX header"))?;
    }
    hdr.set_cksum();

    let mut exact = staged_file.take(copy.bytes);
    builder
        .append(&hdr, &mut exact)
        .map_err(|error| map_write_error(error, "append session archive entry"))?;
    if exact.limit() != 0 {
        return Err(SessionArchiveError::Io(
            "staged session file byte count mismatch during archive streaming".into(),
        ));
    }

    let encoder = builder
        .into_inner()
        .map_err(|error| map_write_error(error, "finish tar archive"))?;
    let counting = encoder
        .finish()
        .map_err(|error| map_write_error(error, "finish zstd frame"))?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer.flush().map_err(|error| {
        SessionArchiveError::Io(format!("flush session archive output: {error}"))
    })?;

    Ok(SessionArchiveExport {
        compressed_bytes,
        compressed_sha256,
        relative_path,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        session_sha256: hex::encode(copy.sha256),
    })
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
    let phase = Rc::new(Cell::new(ReadPhase::Metadata));
    let compressed = LimitReader::new(
        reader,
        request.limits.max_compressed_bytes,
        None,
        LimitKind::Compressed,
        Rc::clone(&limit_hit),
        Rc::clone(&phase),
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
        Some(MAX_TAR_METADATA_BYTES),
        LimitKind::Decompressed,
        Rc::clone(&limit_hit),
        Rc::clone(&phase),
    );

    // Inspect the first raw 512-byte header before handing the stream to `tar::Archive`, so
    // non-ustar headers, non-file extension headers (GNU LongName/LongLink, PAX global), and
    // oversized PAX `x` payloads are rejected before `tar` allocates any extension buffer.
    let mut first_block = [0u8; TAR_BLOCK_BYTES];
    decompressed
        .read_exact(&mut first_block)
        .map_err(|error| map_read_error(error, &limit_hit, "read first tar header"))?;
    let expected_member_header_pos = validate_first_tar_block(&first_block)?;

    let work_dir = private_tempdir_in(&request.scratch_dir, "import scratch dir")?;
    let extract_dir = private_tempdir_in(work_dir.path(), "extract dir")?;

    let mut archive = tar::Archive::new(PrefixReader::new(first_block, decompressed));
    let (relative_path, parsed_path, extracted_path) = {
        let mut entries = archive
            .entries()
            .map_err(|error| map_read_error(error, &limit_hit, "iterate tar entries"))?;
        let mut entry = entries
            .next()
            .ok_or_else(|| SessionArchiveError::CorruptArchive("session archive is empty".into()))?
            .map_err(|error| map_read_error(error, &limit_hit, "read session tar entry"))?;

        if entry.raw_header_position() != expected_member_header_pos {
            return Err(SessionArchiveError::CorruptArchive(
                "unexpected extension header before session entry".into(),
            ));
        }
        if entry.header().as_ustar().is_none()
            || entry.header().entry_type() != tar::EntryType::Regular
            || entry.header().as_old().linkflag[0] != b'0'
        {
            return Err(SessionArchiveError::CorruptArchive(format!(
                "session archive must contain a single POSIX ustar regular file entry, got {:?}",
                entry.header().entry_type()
            )));
        }
        if entry.link_name_bytes().is_some() {
            return Err(SessionArchiveError::CorruptArchive(
                "regular session archive entry must not carry a linkname".into(),
            ));
        }
        if entry.header().as_old().size[0] & 0x80 != 0
            || entry.header().as_old().mtime[0] & 0x80 != 0
        {
            return Err(SessionArchiveError::CorruptArchive(
                "non-POSIX binary numeric field in ustar header".into(),
            ));
        }

        let pax = validate_pax_extensions(&mut entry)?;
        let header_path = entry.header().path_bytes();
        let effective_path = entry.path_bytes();
        match pax.path.as_deref() {
            Some(expected) if effective_path.as_ref() != expected.as_bytes() => {
                return Err(SessionArchiveError::CorruptArchive(
                    "unexpected tar path override outside PAX header".into(),
                ));
            }
            None if effective_path.as_ref() != header_path.as_ref() => {
                return Err(SessionArchiveError::CorruptArchive(
                    "unexpected GNU long-name override in session archive".into(),
                ));
            }
            _ => {}
        }

        let relative_path = std::str::from_utf8(effective_path.as_ref())
            .map_err(|_| {
                SessionArchiveError::CorruptArchive(
                    "session archive path is not valid UTF-8".into(),
                )
            })?
            .to_owned();
        let parsed_path = parse_canonical_session_path(&relative_path).map_err(|_| {
            SessionArchiveError::SessionValidation(
                "archive entry path does not match any supported canonical CLI session path".into(),
            )
        })?;

        let ustar_size = entry.header().entry_size().map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("read ustar entry size: {error}"))
        })?;
        if let Some(pax_size) = pax.size
            && ustar_size != 0
            && ustar_size != pax_size
        {
            return Err(SessionArchiveError::CorruptArchive(format!(
                "PAX size ({pax_size}) mismatches ustar size ({ustar_size})"
            )));
        }
        let entry_size = entry.size();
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

        let ustar_mtime = entry.header().mtime().map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("read session entry mtime: {error}"))
        })?;
        let mtime_secs = pax.mtime.unwrap_or(ustar_mtime);
        let modified = UNIX_EPOCH
            .checked_add(Duration::from_secs(mtime_secs))
            .ok_or_else(|| {
                SessionArchiveError::CorruptArchive("session entry mtime out of range".into())
            })?;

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
            phase.set(ReadPhase::Payload);
            let copied = io::copy(&mut entry, &mut out_file).map_err(|error| {
                map_read_error(error, &limit_hit, "extract session archive payload")
            })?;
            phase.set(ReadPhase::Metadata);
            if copied != entry_size {
                return Err(SessionArchiveError::CorruptArchive(
                    "unexpected EOF inside session archive payload".into(),
                ));
            }
            out_file.set_modified(modified).map_err(|error| {
                SessionArchiveError::Io(format!("restore session file mtime: {error}"))
            })?;
        }

        if entries
            .next()
            .transpose()
            .map_err(|error| map_read_error(error, &limit_hit, "verify single tar member"))?
            .is_some()
        {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive contains more than one entry".into(),
            ));
        }

        (relative_path, parsed_path, extracted_path)
    };

    // `tar::Archive` stops after the first zero EOF block. Require the second zero block,
    // zero trailing decompressed bytes, and zero trailing compressed bytes after the single zstd frame.
    let mut decompressed = archive.into_inner().into_inner();
    let mut second_eof = [0u8; TAR_BLOCK_BYTES];
    decompressed
        .read_exact(&mut second_eof)
        .map_err(|error| map_read_error(error, &limit_hit, "read second tar EOF block"))?;
    if second_eof.iter().any(|&b| b != 0) {
        return Err(SessionArchiveError::CorruptArchive(
            "non-zero second tar EOF block".into(),
        ));
    }
    let mut extra = [0u8; 1];
    if decompressed
        .read(&mut extra)
        .map_err(|error| map_read_error(error, &limit_hit, "verify tar EOF"))?
        != 0
    {
        return Err(SessionArchiveError::CorruptArchive(
            "trailing bytes after tar EOF trailer".into(),
        ));
    }
    let buffered_compressed = decompressed.into_inner().finish();
    if !buffered_compressed.buffer().is_empty() {
        return Err(SessionArchiveError::CorruptArchive(
            "trailing bytes or concatenated frame after single zstd frame".into(),
        ));
    }
    let mut raw_compressed = buffered_compressed.into_inner();
    if raw_compressed
        .read(&mut extra)
        .map_err(|error| map_read_error(error, &limit_hit, "verify single zstd frame EOF"))?
        != 0
    {
        return Err(SessionArchiveError::CorruptArchive(
            "trailing bytes or concatenated frame after single zstd frame".into(),
        ));
    }

    let source = parsed_path.into_source(&extracted_path).map_err(|error| {
        SessionArchiveError::SessionValidation(format!("resolve session identity: {error}"))
    })?;
    let verify_dir = private_tempdir_in(work_dir.path(), "verify dir")?;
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
        .map_err(|_| SessionArchiveError::Io("tmp ext4 filename contains NUL".into()))?;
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
        verify_materialized_ext4(&tmp_file, request.target_image_size_bytes)?;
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

fn validate_first_tar_block(block: &[u8; TAR_BLOCK_BYTES]) -> Result<u64, SessionArchiveError> {
    if block.iter().all(|&b| b == 0) {
        return Err(SessionArchiveError::CorruptArchive(
            "session archive is empty".into(),
        ));
    }
    let header = tar::Header::from_byte_slice(block);
    if header.as_ustar().is_none() {
        return Err(SessionArchiveError::CorruptArchive(
            "session archive must use POSIX ustar headers".into(),
        ));
    }
    match header.as_old().linkflag[0] {
        b'0' => Ok(0),
        b'x' => {
            if header.as_old().size[0] & 0x80 != 0 {
                return Err(SessionArchiveError::CorruptArchive(
                    "non-POSIX binary size in PAX header".into(),
                ));
            }
            let pax_size = header.entry_size().map_err(|error| {
                SessionArchiveError::CorruptArchive(format!("read PAX header size: {error}"))
            })?;
            if pax_size == 0 || pax_size > MAX_SESSION_ARCHIVE_PAX_BYTES {
                return Err(SessionArchiveError::CorruptArchive(
                    "PAX header size out of bounds".into(),
                ));
            }
            let pax_blocks = pax_size.div_ceil(TAR_BLOCK_BYTES as u64);
            Ok((1 + pax_blocks) * TAR_BLOCK_BYTES as u64)
        }
        other => Err(SessionArchiveError::CorruptArchive(format!(
            "unsupported initial tar entry type {other:#04x}"
        ))),
    }
}

#[derive(Default)]
struct ValidatedPax {
    path: Option<String>,
    size: Option<u64>,
    mtime: Option<u64>,
}

fn validate_pax_extensions<R: Read>(
    entry: &mut tar::Entry<'_, R>,
) -> Result<ValidatedPax, SessionArchiveError> {
    let Some(extensions) = entry.pax_extensions().map_err(|error| {
        SessionArchiveError::CorruptArchive(format!("read PAX headers: {error}"))
    })?
    else {
        return Ok(ValidatedPax::default());
    };

    let mut seen = BTreeSet::new();
    let mut parsed = ValidatedPax::default();
    for ext in extensions {
        let ext = ext.map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("malformed PAX extension: {error}"))
        })?;
        let key = ext
            .key()
            .map_err(|_| SessionArchiveError::CorruptArchive("non-UTF-8 PAX key".into()))?;
        let val = ext
            .value()
            .map_err(|_| SessionArchiveError::CorruptArchive("non-UTF-8 PAX value".into()))?;
        if !seen.insert(key.to_owned()) {
            return Err(SessionArchiveError::CorruptArchive(format!(
                "duplicate PAX key {key}"
            )));
        }
        match key {
            "path" => {
                if val.is_empty() {
                    return Err(SessionArchiveError::CorruptArchive("empty PAX path".into()));
                }
                parsed.path = Some(val.to_owned());
            }
            "size" => {
                parsed.size = Some(parse_decimal_u64(val)?);
            }
            "mtime" => {
                let whole = match val.split_once('.') {
                    Some((whole, frac)) => {
                        if frac.is_empty() || !frac.bytes().all(|b| b.is_ascii_digit()) {
                            return Err(SessionArchiveError::CorruptArchive(
                                "invalid fractional PAX mtime".into(),
                            ));
                        }
                        whole
                    }
                    None => val,
                };
                let secs = parse_decimal_u64(whole)?;
                if secs > i64::MAX as u64 {
                    return Err(SessionArchiveError::CorruptArchive(
                        "PAX mtime exceeds supported timestamp range".into(),
                    ));
                }
                parsed.mtime = Some(secs);
            }
            _ => {
                return Err(SessionArchiveError::CorruptArchive(format!(
                    "unsupported PAX key {key}"
                )));
            }
        }
    }
    Ok(parsed)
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

#[derive(Clone, Copy, PartialEq, Eq)]
enum ReadPhase {
    Metadata,
    Payload,
}

#[derive(Clone, Copy)]
enum LimitKind {
    Compressed,
    Decompressed,
    Metadata,
}

struct LimitReader<R> {
    inner: R,
    remaining_total: u64,
    remaining_metadata: Option<u64>,
    kind: LimitKind,
    limit_hit: Rc<Cell<Option<LimitKind>>>,
    phase: Rc<Cell<ReadPhase>>,
}

impl<R> LimitReader<R> {
    fn new(
        inner: R,
        limit: u64,
        metadata_limit: Option<u64>,
        kind: LimitKind,
        limit_hit: Rc<Cell<Option<LimitKind>>>,
        phase: Rc<Cell<ReadPhase>>,
    ) -> Self {
        Self {
            inner,
            remaining_total: limit,
            remaining_metadata: metadata_limit,
            kind,
            limit_hit,
            phase,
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
        let metadata_active =
            self.phase.get() == ReadPhase::Metadata && self.remaining_metadata.is_some();
        let remaining = match self.remaining_metadata {
            Some(meta) if metadata_active => self.remaining_total.min(meta),
            _ => self.remaining_total,
        };
        if remaining == 0 {
            let mut extra = [0u8; 1];
            if self.inner.read(&mut extra)? == 0 {
                return Ok(0);
            }
            let hit = if self.remaining_total == 0 {
                self.kind
            } else {
                LimitKind::Metadata
            };
            self.limit_hit.set(Some(hit));
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "session archive exceeds byte limit",
            ));
        }
        let allowed = usize::try_from(remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..allowed)
            .ok_or_else(|| io::Error::other("limit reader slice"))?;
        let n = self.inner.read(slice)?;
        self.remaining_total -= n as u64;
        if let Some(meta) = self.remaining_metadata.as_mut()
            && metadata_active
        {
            *meta -= n as u64;
        }
        Ok(n)
    }
}

struct PrefixReader<R> {
    prefix: Cursor<[u8; TAR_BLOCK_BYTES]>,
    inner: R,
}

impl<R> PrefixReader<R> {
    fn new(prefix: [u8; TAR_BLOCK_BYTES], inner: R) -> Self {
        Self {
            prefix: Cursor::new(prefix),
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

struct BoundedHashingWriter<W> {
    inner: W,
    hasher: Sha256,
    written: u64,
    max_bytes: u64,
}

impl<W> BoundedHashingWriter<W> {
    fn new(inner: W, max_bytes: u64) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            written: 0,
            max_bytes,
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

impl<W: Write> Write for BoundedHashingWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let next = self
            .written
            .checked_add(buf.len() as u64)
            .ok_or_else(|| io::Error::from(io::ErrorKind::FileTooLarge))?;
        if next > self.max_bytes {
            return Err(io::Error::from(io::ErrorKind::FileTooLarge));
        }
        let n = self.inner.write(buf)?;
        let written = buf
            .get(..n)
            .ok_or_else(|| io::Error::other("short write slice"))?;
        self.hasher.update(written);
        self.written += n as u64;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

fn map_write_error(error: io::Error, context: &str) -> SessionArchiveError {
    if error.kind() == io::ErrorKind::FileTooLarge {
        SessionArchiveError::LimitExceeded(format!(
            "compressed session archive exceeds max {} bytes",
            MAX_SESSION_ARCHIVE_COMPRESSED_BYTES
        ))
    } else {
        SessionArchiveError::Io(format!("{context}: {error}"))
    }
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
        Some(LimitKind::Metadata) => SessionArchiveError::CorruptArchive(
            "session archive tar metadata exceeds safety bound".into(),
        ),
        None => SessionArchiveError::CorruptArchive(format!("{context}: {error}")),
    }
}
