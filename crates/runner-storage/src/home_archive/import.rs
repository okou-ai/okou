//! Unified offline sparse-ext4 Home archive validator and atomic importer.
//!
//! Treats `full` and `session` archives identically: validates framing, header compatibility,
//! predecessor `sourceRunId`, bounded PAX 1.0 sparse metadata, canonical `imageSha256`, and ext4
//! superblock, then atomically publishes the ready-to-use sparse ext4 image without running
//! `mkfs.ext4`.

use std::cell::Cell;
use std::collections::BTreeSet;
use std::ffi::CString;
use std::fs::OpenOptions;
use std::io::{self, Read};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::rc::Rc;

use guest_contracts::nofollow_fs::Dir;
use runner_types::ids::RunId;
use rustix::fs::RenameFlags;

use super::HomeArchiveError;
use super::format::{
    HOME_ARCHIVE_HEADER_ENTRY, HOME_ARCHIVE_HOME_FORMAT_VERSION, HOME_ARCHIVE_HOME_LAYOUT,
    HOME_ARCHIVE_IMAGE_ENTRY, HOME_ARCHIVE_VERSION, HomeArchiveHeader, HomeImportLimits,
    MAX_HOME_ARCHIVE_HEADER_BYTES, MAX_HOME_ARCHIVE_PAX_BYTES, MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG,
    UnlinkFileOnDrop,
};
use super::sparse::{
    PaxSparseHeader, parse_decimal_u64, read_pax_sparse_map, unpack_sparse_segments,
};
use super::tools::validate_ext4_superblock;

const TAR_BLOCK_BYTES: usize = 512;

/// Parameters controlling unified offline Home archive import.
///
/// Callers do not distinguish between `full` and `session` backups on download/import;
/// both decode directly into a usable sparse ext4 Home image.
#[derive(Clone, Debug)]
pub struct HomeImportRequest {
    /// Expected predecessor Run UUID; must match the archive's embedded `sourceRunId`.
    pub expected_source_run_id: RunId,
    /// Required logical ext4 image byte size matching the destination cache/profile.
    pub expected_image_size_bytes: u64,
    /// Resource limits enforced while decoding and unpacking an untrusted archive.
    pub limits: HomeImportLimits,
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
                "home archive exceeds byte limit",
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

/// Validate an untrusted sparse-ext4 Home archive and atomically publish `home.ext4`
/// to `target_image` (which must not already exist).
///
/// Any failure removes the temporary sibling file and leaves `target_image` absent.
pub fn import_home_archive_to_ext4_image<R: Read>(
    reader: R,
    target_image: &Path,
    request: &HomeImportRequest,
) -> Result<HomeArchiveHeader, HomeArchiveError> {
    if request.expected_image_size_bytes == 0
        || !request.expected_image_size_bytes.is_multiple_of(4096)
    {
        return Err(HomeArchiveError::InvalidInput(format!(
            "expected_image_size_bytes ({}) must be a non-zero multiple of 4096",
            request.expected_image_size_bytes
        )));
    }
    let parent_path = target_image
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .ok_or_else(|| {
            HomeArchiveError::InvalidInput(
                "target ext4 image path must have a parent directory".into(),
            )
        })?;
    let target_name = target_image.file_name().ok_or_else(|| {
        HomeArchiveError::InvalidInput("target ext4 image path must have a filename".into())
    })?;
    let target_name_cstr = CString::new(target_name.as_bytes()).map_err(|_| {
        HomeArchiveError::InvalidInput("target ext4 image filename contains NUL".into())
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
        .window_log_max(MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG)
        .map_err(|error| map_read_error(error, &limit_hit, "configure zstd window limit"))?;
    let decoder = decoder.single_frame();
    let mut decompressed = LimitReader::new(
        decoder,
        request.limits.max_decompressed_bytes,
        LimitKind::Decompressed,
        Rc::clone(&limit_hit),
    );

    // Entry #0: plain ustar `meta/header.json` (no PAX extensions).
    let meta_tar_hdr = read_tar_header_block(&mut decompressed, &limit_hit, "meta/header.json")?;
    if meta_tar_hdr.entry_type() != tar::EntryType::Regular {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "archive must start with plain meta/header.json regular entry, got {:?}",
            meta_tar_hdr.entry_type()
        )));
    }
    if meta_tar_hdr.path_bytes().as_ref() != HOME_ARCHIVE_HEADER_ENTRY.as_bytes() {
        return Err(HomeArchiveError::CorruptArchive(
            "archive must start with meta/header.json".into(),
        ));
    }
    let header_size = meta_tar_hdr
        .entry_size()
        .map_err(|error| HomeArchiveError::CorruptArchive(format!("read header size: {error}")))?;
    if header_size == 0 || header_size > MAX_HOME_ARCHIVE_HEADER_BYTES {
        return Err(HomeArchiveError::CorruptArchive(
            "meta/header.json size out of bounds".into(),
        ));
    }
    let header_len = usize::try_from(header_size)
        .map_err(|_| HomeArchiveError::CorruptArchive("meta/header.json size overflow".into()))?;
    let mut header_bytes = vec![0u8; header_len];
    decompressed
        .read_exact(&mut header_bytes)
        .map_err(|error| map_read_error(error, &limit_hit, "read meta/header.json"))?;
    consume_tar_padding(
        &mut decompressed,
        header_size,
        &limit_hit,
        "meta/header.json",
    )?;
    let header: HomeArchiveHeader = serde_json::from_slice(&header_bytes).map_err(|error| {
        HomeArchiveError::CorruptArchive(format!("parse meta/header.json: {error}"))
    })?;
    validate_header(&header, request)?;

    // Entry #1 PAX extended header (`x`), strictly capped at `MAX_HOME_ARCHIVE_PAX_BYTES` so an
    // untrusted archive cannot trigger an unbounded heap allocation before streaming `home.ext4`.
    let pax_tar_hdr = read_tar_header_block(&mut decompressed, &limit_hit, "home.ext4 PAX")?;
    if pax_tar_hdr.entry_type() != tar::EntryType::XHeader {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "home.ext4 entry must carry POSIX PAX 1.0 sparse header, got {:?}",
            pax_tar_hdr.entry_type()
        )));
    }
    let pax_size = pax_tar_hdr
        .entry_size()
        .map_err(|error| HomeArchiveError::CorruptArchive(format!("read PAX size: {error}")))?;
    if pax_size == 0 || pax_size > MAX_HOME_ARCHIVE_PAX_BYTES {
        return Err(HomeArchiveError::CorruptArchive(
            "home.ext4 PAX header size out of bounds".into(),
        ));
    }
    let pax_len = usize::try_from(pax_size)
        .map_err(|_| HomeArchiveError::CorruptArchive("PAX header size overflow".into()))?;
    let mut pax_bytes = vec![0u8; pax_len];
    decompressed
        .read_exact(&mut pax_bytes)
        .map_err(|error| map_read_error(error, &limit_hit, "read home.ext4 PAX header"))?;
    consume_tar_padding(&mut decompressed, pax_size, &limit_hit, "home.ext4 PAX")?;
    let sparse = parse_image_pax_records(&pax_bytes)?;
    if sparse.name != HOME_ARCHIVE_IMAGE_ENTRY.as_bytes() {
        return Err(HomeArchiveError::CorruptArchive(
            "home.ext4 entry name mismatch".into(),
        ));
    }
    if sparse.real_size != header.logical_image_size_bytes {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "home.ext4 realsize ({}) mismatches header logicalImageSizeBytes ({})",
            sparse.real_size, header.logical_image_size_bytes
        )));
    }

    // Entry #1 ustar header for `home.ext4`.
    let img_tar_hdr = read_tar_header_block(&mut decompressed, &limit_hit, "home.ext4")?;
    if img_tar_hdr.entry_type() != tar::EntryType::Regular {
        return Err(HomeArchiveError::CorruptArchive(
            "home.ext4 must be a regular sparse entry".into(),
        ));
    }
    if img_tar_hdr.path_bytes().as_ref() != HOME_ARCHIVE_IMAGE_ENTRY.as_bytes() {
        return Err(HomeArchiveError::CorruptArchive(
            "home.ext4 tar header path mismatch".into(),
        ));
    }
    let ustar_payload_size = img_tar_hdr.entry_size().map_err(|error| {
        HomeArchiveError::CorruptArchive(format!("read home.ext4 tar size: {error}"))
    })?;
    let entry_payload_size = match sparse.payload_size {
        Some(pax_payload_size) => {
            if ustar_payload_size != 0 && ustar_payload_size != pax_payload_size {
                return Err(HomeArchiveError::CorruptArchive(format!(
                    "home.ext4 PAX size ({pax_payload_size}) mismatches tar header size ({ustar_payload_size})"
                )));
            }
            pax_payload_size
        }
        None => ustar_payload_size,
    };

    let (segments, _map_bytes, data_bytes) =
        read_pax_sparse_map(&mut decompressed, sparse.real_size, entry_payload_size)
            .map_err(|err| classify_limit_override(err, &limit_hit))?;
    if data_bytes > request.limits.max_stored_bytes {
        return Err(HomeArchiveError::LimitExceeded(
            "home.ext4 stored bytes exceed max_stored_bytes".into(),
        ));
    }
    if data_bytes != header.stored_image_bytes {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "home.ext4 stored bytes ({data_bytes}) mismatch header ({})",
            header.stored_image_bytes
        )));
    }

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
    let mut unlink_guard = UnlinkFileOnDrop::new(tmp_path.clone());

    {
        let mut tmp_file = OpenOptions::new()
            .read(true)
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

        let digest = unpack_sparse_segments(
            &mut decompressed,
            &mut tmp_file,
            sparse.real_size,
            &segments,
        )
        .map_err(|err| classify_limit_override(err, &limit_hit))?;
        if hex::encode(digest) != header.image_sha256 {
            return Err(HomeArchiveError::CorruptArchive(
                "home.ext4 SHA-256 does not match meta/header.json".into(),
            ));
        }

        consume_tar_padding(
            &mut decompressed,
            entry_payload_size,
            &limit_hit,
            "home.ext4 payload",
        )?;

        // Verify the restored sparse file is a valid ext4 image with matching logical size.
        let restored_len = validate_ext4_superblock(&tmp_file)?;
        if restored_len != header.logical_image_size_bytes {
            return Err(HomeArchiveError::CorruptArchive(
                "restored ext4 length mismatch".into(),
            ));
        }

        tmp_file
            .sync_all()
            .map_err(|error| HomeArchiveError::Io(format!("fsync restored ext4 image: {error}")))?;
    }

    // Verify exact 2-block zero tar trailer (rejects any 3rd entry or extension header without
    // allocating), zero trailing decompressed bytes, and zero trailing compressed bytes.
    let mut trailer = [0u8; TAR_BLOCK_BYTES * 2];
    decompressed
        .read_exact(&mut trailer)
        .map_err(|error| map_read_error(error, &limit_hit, "read tar trailer"))?;
    if trailer.iter().any(|&b| b != 0) {
        return Err(HomeArchiveError::CorruptArchive(
            "home archive has unexpected entry or non-zero tar trailer".into(),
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

    Ok(header)
}

fn read_tar_header_block<R: Read>(
    reader: &mut R,
    limit_hit: &Rc<Cell<Option<LimitKind>>>,
    context: &str,
) -> Result<tar::Header, HomeArchiveError> {
    let mut block = [0u8; TAR_BLOCK_BYTES];
    reader
        .read_exact(&mut block)
        .map_err(|error| map_read_error(error, limit_hit, &format!("read {context} tar header")))?;
    if block.iter().all(|&b| b == 0) {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "unexpected end of tar archive before {context}"
        )));
    }
    let hdr = tar::Header::from_byte_slice(&block).clone();
    let stored_cksum = hdr.cksum().map_err(|error| {
        HomeArchiveError::CorruptArchive(format!("bad {context} tar header checksum: {error}"))
    })?;
    let head_part = block
        .get(..148)
        .ok_or_else(|| HomeArchiveError::Internal("tar checksum head slice".into()))?;
    let tail_part = block
        .get(156..)
        .ok_or_else(|| HomeArchiveError::Internal("tar checksum tail slice".into()))?;
    let computed_cksum: u32 = head_part
        .iter()
        .chain(tail_part)
        .map(|&b| u32::from(b))
        .sum::<u32>()
        + 8 * u32::from(b' ');
    if stored_cksum != computed_cksum {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "{context} tar header checksum mismatch"
        )));
    }
    Ok(hdr)
}

fn consume_tar_padding<R: Read>(
    reader: &mut R,
    payload_bytes: u64,
    limit_hit: &Rc<Cell<Option<LimitKind>>>,
    context: &str,
) -> Result<(), HomeArchiveError> {
    let rem = (payload_bytes % TAR_BLOCK_BYTES as u64) as usize;
    if rem == 0 {
        return Ok(());
    }
    let pad_len = TAR_BLOCK_BYTES - rem;
    let mut pad = [0u8; TAR_BLOCK_BYTES];
    let slice = pad
        .get_mut(..pad_len)
        .ok_or_else(|| HomeArchiveError::Internal("tar padding slice".into()))?;
    reader
        .read_exact(slice)
        .map_err(|error| map_read_error(error, limit_hit, &format!("read {context} padding")))?;
    if slice.iter().any(|&b| b != 0) {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "non-zero tar block padding after {context}"
        )));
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
    if header.logical_image_size_bytes == 0 || !header.logical_image_size_bytes.is_multiple_of(4096)
    {
        return Err(HomeArchiveError::CorruptArchive(format!(
            "invalid logicalImageSizeBytes {}",
            header.logical_image_size_bytes
        )));
    }
    if header.logical_image_size_bytes != request.expected_image_size_bytes {
        return Err(HomeArchiveError::ImageSizeMismatch {
            expected: request.expected_image_size_bytes,
            actual: header.logical_image_size_bytes,
        });
    }
    if header.logical_image_size_bytes > request.limits.max_logical_bytes {
        return Err(HomeArchiveError::LimitExceeded(
            "home archive logicalImageSizeBytes exceeds max_logical_bytes".into(),
        ));
    }
    if header.stored_image_bytes > request.limits.max_stored_bytes {
        return Err(HomeArchiveError::LimitExceeded(
            "home archive storedImageBytes exceeds max_stored_bytes".into(),
        ));
    }
    if header.image_sha256.len() != 64
        || !header
            .image_sha256
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return Err(HomeArchiveError::CorruptArchive(
            "invalid imageSha256 format in meta/header.json".into(),
        ));
    }
    Ok(())
}

/// Strictly parse POSIX PAX extended header records (`<len> <key>=<value>\n`) for `home.ext4`.
fn parse_image_pax_records(mut remaining: &[u8]) -> Result<PaxSparseHeader, HomeArchiveError> {
    let mut seen_keys: BTreeSet<String> = BTreeSet::new();
    let mut sparse_major: Option<Vec<u8>> = None;
    let mut sparse_minor: Option<Vec<u8>> = None;
    let mut sparse_realsize: Option<u64> = None;
    let mut sparse_name: Option<Vec<u8>> = None;
    let mut payload_size: Option<u64> = None;

    while !remaining.is_empty() {
        let space_pos = remaining.iter().position(|&b| b == b' ').ok_or_else(|| {
            HomeArchiveError::CorruptArchive("malformed PAX record length".into())
        })?;
        let len_bytes = remaining
            .get(..space_pos)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX length slice".into()))?;
        let rec_len = parse_decimal_u64(len_bytes)
            .and_then(|v| usize::try_from(v).ok())
            .ok_or_else(|| HomeArchiveError::CorruptArchive("invalid PAX record length".into()))?;
        if rec_len <= space_pos + 2 || rec_len > remaining.len() {
            return Err(HomeArchiveError::CorruptArchive(
                "PAX record length out of bounds".into(),
            ));
        }
        let record = remaining
            .get(..rec_len)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX record slice".into()))?;
        remaining = remaining
            .get(rec_len..)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX remaining slice".into()))?;
        if record.last() != Some(&b'\n') {
            return Err(HomeArchiveError::CorruptArchive(
                "PAX record missing trailing newline".into(),
            ));
        }
        let body = record
            .get(space_pos + 1..rec_len - 1)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX body slice".into()))?;
        let eq_pos = body
            .iter()
            .position(|&b| b == b'=')
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX record missing '='".into()))?;
        let key_bytes = body
            .get(..eq_pos)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX key slice".into()))?;
        let val = body
            .get(eq_pos + 1..)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX value slice".into()))?;
        let key = std::str::from_utf8(key_bytes)
            .map_err(|_| HomeArchiveError::CorruptArchive("non-UTF-8 PAX key".into()))?;
        if !seen_keys.insert(key.to_owned()) {
            return Err(HomeArchiveError::CorruptArchive(format!(
                "duplicate PAX extension key {key:?}"
            )));
        }
        match key {
            "GNU.sparse.major" => sparse_major = Some(val.to_vec()),
            "GNU.sparse.minor" => sparse_minor = Some(val.to_vec()),
            "GNU.sparse.realsize" => {
                let size = parse_decimal_u64(val).ok_or_else(|| {
                    HomeArchiveError::CorruptArchive("invalid GNU.sparse.realsize".into())
                })?;
                sparse_realsize = Some(size);
            }
            "GNU.sparse.name" => sparse_name = Some(val.to_vec()),
            "size" => {
                let size = parse_decimal_u64(val).ok_or_else(|| {
                    HomeArchiveError::CorruptArchive("invalid PAX size extension".into())
                })?;
                payload_size = Some(size);
            }
            other => {
                return Err(HomeArchiveError::CorruptArchive(format!(
                    "unsupported PAX extension key {other:?} on home.ext4"
                )));
            }
        }
    }

    if sparse_major.as_deref() != Some(b"1") || sparse_minor.as_deref() != Some(b"0") {
        return Err(HomeArchiveError::CorruptArchive(
            "only POSIX PAX 1.0 sparse encoding is supported".into(),
        ));
    }
    let real_size = sparse_realsize
        .ok_or_else(|| HomeArchiveError::CorruptArchive("missing GNU.sparse.realsize".into()))?;
    let name = sparse_name
        .ok_or_else(|| HomeArchiveError::CorruptArchive("missing GNU.sparse.name".into()))?;

    Ok(PaxSparseHeader {
        real_size,
        name,
        payload_size,
    })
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
