use super::*;
use flate2::Compression;
use flate2::write::GzEncoder;
use std::fs::{self, File};
use std::io::Seek;
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};
use tempfile::TempDir;

fn gzip_archive(path: &str, content: &[u8]) -> Vec<u8> {
    archive_with_compression(path, content, Compression::fast())
}

fn archive_with_compression(path: &str, content: &[u8], compression: Compression) -> Vec<u8> {
    let mut builder = tar::Builder::new(GzEncoder::new(Vec::new(), compression));
    let mut header = tar::Header::new_gnu();
    header.set_entry_type(tar::EntryType::Regular);
    header.set_mode(0o640);
    header.set_mtime(1_730_000_000);
    header.set_size(content.len() as u64);
    builder.append_data(&mut header, path, content).unwrap();
    builder.into_inner().unwrap().finish().unwrap()
}

#[test]
fn skill_output_budget_is_shared_and_released_after_success_and_tar_failure() {
    let dir = tempfile::tempdir().unwrap();
    let content = vec![42; MIN_COMPRESSED_BYTES as usize];
    let bytes = archive_with_compression("data/file", &content, Compression::none());
    let occupied = 8 * 1024 * 1024 - inline_expanded_bytes(&bytes).unwrap() as usize;
    let used = AtomicUsize::new(occupied + 1);
    let attempt = || skill::try_extract(&bytes, dir.path(), 2, &used);
    assert!(attempt().is_none());
    assert!(!dir.path().join("data").exists());
    used.store(occupied, Relaxed);
    attempt().unwrap().unwrap();
    assert_eq!(used.load(Relaxed), occupied);
    let path = dir.path().join("data/file");
    let metadata = fs::metadata(&path).unwrap();
    assert_eq!(metadata.permissions().mode() & 0o777, 0o640);
    assert_eq!(metadata.mtime(), 1_730_000_000);
    assert_eq!(metadata.atime(), metadata.mtime());
    assert_eq!(fs::read(&path).unwrap(), content);

    fs::remove_file(&path).unwrap();
    fs::create_dir(&path).unwrap();
    assert!(attempt().unwrap().is_err());
    assert_eq!(used.load(Relaxed), occupied);
}

#[test]
fn skill_gzip_matches_streaming_validation_of_dynamic_block_headers() {
    let content = vec![7; MIN_COMPRESSED_BYTES as usize];
    let mut bytes = archive_with_compression("file", &content, Compression::none());
    // Prepend an empty dynamic block and an empty stored block for byte alignment.
    // Only symbols 0, 256 (end of block) and the last distance have code length 1.
    // The 286 literal/length and 2 distance codes are valid. No output changes,
    // so the gzip CRC and size still describe the original tar.
    let prefix = [
        0xec, 0xc1, 0x81, 0, 0, 0, 0, 0, 0x10, 0xff, 0xd5, 0x4e, 4, 0, 0, 0xff, 0xff,
    ];
    bytes.splice(10..10, prefix);
    let used = AtomicUsize::new(0);
    let valid = tempfile::tempdir().unwrap();
    skill::try_extract(&bytes, valid.path(), 1, &used)
        .unwrap()
        .unwrap();
    assert_eq!(fs::read(valid.path().join("file")).unwrap(), content);

    // Change only the split to 287/1 or 257/31. A free output budget must
    // never turn a stream rejected by the normal extractor into a success.
    for header in [[0xf4, 0xc0], [0x04, 0xde]] {
        bytes.splice(10..12, header);
        let dir = tempfile::tempdir().unwrap();
        assert!(
            crate::archive::extract_tar_gz(
                crate::source::ArchiveSource::inline(&bytes),
                dir.path(),
                1,
            )
            .is_err()
        );
        assert!(skill::try_extract(&bytes, dir.path(), 1, &used).is_none());
        assert_eq!(used.load(Relaxed), 0);
        assert!(skill::extract(&bytes, dir.path(), 1).is_err());
        assert!(!dir.path().join("file").exists());
    }
}

#[test]
fn invalid_skill_gzip_preserves_streamed_partial_output_and_retry() {
    let content = vec![7; MIN_COMPRESSED_BYTES as usize];
    let bytes = archive_with_compression("file", &content, Compression::none());
    let mut corrupt = bytes.clone();
    *corrupt.last_chunk_mut::<8>().unwrap().first_mut().unwrap() ^= 1;
    // Filling the entire hinted buffer does not mean the member ended.
    let mut short_hint = bytes.clone();
    let size = inline_expanded_bytes(&bytes).unwrap();
    *short_hint.last_chunk_mut::<4>().unwrap() = (size - 1).to_le_bytes();
    let used = AtomicUsize::new(0);
    for invalid in [
        corrupt.as_slice(),
        short_hint.as_slice(),
        bytes.split_at(bytes.len() - 3).0,
    ] {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("file");
        assert!(skill::try_extract(invalid, dir.path(), 1, &used).is_none());
        assert_eq!(used.load(Relaxed), 0);
        assert!(!path.exists());
        assert!(skill::extract(invalid, dir.path(), 1).is_err());
        assert_eq!(fs::read(&path).unwrap(), content);
        skill::extract(&bytes, dir.path(), 1).unwrap();
        assert_eq!(fs::read(&path).unwrap(), content);
    }
}

#[test]
fn skill_fast_path_skips_small_inputs_optional_headers_and_oversized_hints() {
    let dir = tempfile::tempdir().unwrap();
    let used = AtomicUsize::new(0);
    let skip = |bytes: &[u8]| {
        assert!(skill::try_extract(bytes, dir.path(), 1, &used).is_none());
        assert_eq!(used.load(Relaxed), 0);
    };
    skip(&gzip_archive("file", b"small"));
    let mut bytes = archive_with_compression(
        "file",
        &vec![7; MIN_COMPRESSED_BYTES as usize],
        Compression::none(),
    );
    // Keep the deflate stream valid and insert an incorrect header CRC.
    let mut header_crc = bytes.clone();
    *header_crc.get_mut(3).unwrap() = 2;
    header_crc.splice(10..10, [0, 0]);
    skip(&header_crc);
    assert!(skill::extract(&header_crc, dir.path(), 1).is_err());
    *bytes.last_chunk_mut::<4>().unwrap() = (4 * 1024 * 1024 + 1u32).to_le_bytes();
    skip(&bytes);
    assert!(!dir.path().join("file").exists());
}

fn extract(dir: &TempDir, bytes: &[u8], inline: bool) -> Result<(), DownloadError> {
    if inline {
        try_extract(bytes, dir.path(), 1, None).expect("the test inflater starts")
    } else {
        let source = dir.path().join("archive.tar.gz");
        fs::write(&source, bytes).unwrap();
        let file = File::open(source).unwrap();
        try_extract(file, dir.path(), 1, None).expect("the test inflater starts")
    }
}

#[test]
fn inline_worker_size_hint_stays_within_the_measured_bands() {
    const MIB: usize = 1024 * 1024;
    let mut input = vec![0; 4 * MIB];
    for (compressed, expanded, eligible) in [
        (MIB - 1, 12 * MIB, false),
        (MIB, 8 * MIB, true),
        (4 * MIB - 1, 16 * MIB - 1, true),
        (4 * MIB, 12 * MIB, false),
        (2 * MIB, 8 * MIB - 1, false),
        (2 * MIB, 16 * MIB, false),
    ] {
        let archive = input.get_mut(..compressed).unwrap();
        *archive.last_chunk_mut::<4>().unwrap() = (expanded as u32).to_le_bytes();
        assert_eq!(inline_artifact_size_is_eligible(archive), eligible);
    }
}

#[test]
fn inline_companion_size_hint_must_be_below_the_artifact_range() {
    let limit = 8 * 1024 * 1024u32;
    assert_eq!(
        small_companion_expanded_bytes(&(limit - 1).to_le_bytes()),
        Some(limit - 1)
    );
    assert_eq!(small_companion_expanded_bytes(&limit.to_le_bytes()), None);
    assert_eq!(small_companion_expanded_bytes(&[0; 3]), None);
}

#[test]
fn wide_read_ahead_samples_a_prefix_of_small_regular_files() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("archive.tar.gz");
    let content = vec![b'a'; TAR_PREFIX_BYTES as usize + 1];

    for (file_count, large_file, wide, inline) in [
        (16, None, true, true),
        (15, None, false, true),
        (16, Some((4, 32 * 1024)), false, false),
        (16, Some((10, 32 * 1024)), false, true),
        (16, Some((10, content.len())), false, false),
    ] {
        let encoder = GzEncoder::new(fs::File::create(&source).unwrap(), Compression::none());
        let mut archive = tar::Builder::new(encoder);
        for index in 0..file_count {
            let size = large_file
                .filter(|(position, _)| *position == index)
                .map_or(128, |(_, size)| size);
            let mut header = tar::Header::new_gnu();
            header.set_entry_type(tar::EntryType::Regular);
            header.set_size(size as u64);
            archive
                .append_data(&mut header, format!("file-{index}"), &content[..size])
                .unwrap();
        }
        archive.into_inner().unwrap().finish().unwrap();

        let mut staged = File::open(&source).unwrap();
        let bytes = fs::read(&source).unwrap();
        assert_eq!(
            has_small_file_prefix(
                |output, offset| staged.read_exact_at(output, offset),
                16,
                8 * 1024,
                None,
            ),
            wide
        );
        assert_eq!(staged.stream_position().unwrap(), 0);
        assert_eq!(has_small_inline_file_prefix(&bytes), inline);
    }
}

#[test]
fn extracts_across_recycled_blocks_with_tar_metadata() {
    let line = b"bounded archive extraction\n";
    let content = line.repeat((3 * BLOCK_BYTES).div_ceil(line.len()));
    let archive = gzip_archive("package/notes.txt", &content);

    for inline in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let result = extract(&dir, &archive, inline);
        result.unwrap_or_else(|error| panic!("{error}"));

        let path = dir.path().join("package/notes.txt");
        let metadata = fs::metadata(&path).unwrap();
        assert_eq!(metadata.permissions().mode() & 0o777, 0o640);
        assert_eq!(metadata.mtime(), 1_730_000_000);
        assert_eq!(metadata.atime(), 1_730_000_000);
        assert_eq!(fs::read(path).unwrap(), content);
    }
}

#[test]
fn rejects_a_corrupt_gzip_trailer() {
    let content = b"archive data\n".repeat(24_000);
    let mut archive = gzip_archive("notes.txt", &content);
    let crc = archive.len() - 8;
    archive[crc] ^= 1;

    for inline in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let result = extract(&dir, &archive, inline);
        assert!(result.is_err());
    }
}

#[test]
fn settles_the_inflater_after_an_early_write_error() {
    let content = vec![b'x'; 3 * BLOCK_BYTES];
    let archive = gzip_archive("blocked/notes.txt", &content);

    for inline in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let blocker = dir.path().join("blocked");
        fs::write(&blocker, b"existing file").unwrap();
        let result = extract(&dir, &archive, inline);
        assert!(result.is_err());
        assert_eq!(fs::read(blocker).unwrap(), b"existing file");
    }
}
