use super::*;
use crate::storage_manifest::{ArtifactEntry, Manifest, StorageEntry};

fn assert_files(actual: &[StorageFile<&[u8]>], expected: &[StorageFile]) {
    assert_eq!(actual.len(), expected.len());
    for (actual, expected) in actual.iter().zip(expected) {
        assert_eq!(
            (&actual.path, actual.mode, actual.mtime, actual.content),
            (
                &expected.path,
                expected.mode,
                expected.mtime,
                expected.content.as_slice()
            )
        );
    }
}

fn storage_entry(mount_path: &str) -> StorageEntry {
    StorageEntry {
        template_guidance: None,
        mount_path: mount_path.into(),
        archive_url: Some("file:///storage.tar.gz".into()),
        cached: false,
        vas_storage_name: Some("storage".into()),
        vas_version_id: Some("v1".into()),
    }
}

fn artifact_entry(mount_path: &str) -> ArtifactEntry {
    ArtifactEntry {
        mount_path: mount_path.into(),
        archive_url: Some("file:///artifact.tar.gz".into()),
        empty: false,
        cached: false,
        vas_storage_name: Some("artifact".into()),
        vas_storage_id: Some("artifact-id".into()),
        vas_version_id: Some("v1".into()),
        missing_root_policy: Some("preserveParentVersion".into()),
    }
}

fn manifest(storages: Vec<StorageEntry>, artifacts: Vec<ArtifactEntry>) -> Manifest {
    Manifest {
        archive_readiness: None,
        storages,
        artifacts,
        cleanup_paths: Vec::new(),
    }
}

#[test]
fn validates_sizes_before_encoding_and_rejects_truncated_and_extra_input() {
    let mut files = vec![StorageFile {
        path: "file".into(),
        mode: 0o644,
        mtime: 1,
        content: vec![0; MAX_FILE_BYTES],
    }];
    let encoded = encode_input(b"{}", &[("/mount", &files)]).unwrap();
    let (manifest, payload) = split_input(&encoded).unwrap();
    assert_eq!(manifest, b"{}");
    let decoded = decode(payload).unwrap();
    assert_files(&decoded[0].files, &files);
    files[0].content.push(0);
    assert!(encode_input(b"{}", &[("/mount", &files)]).is_err());
    assert!(PreparedInput::new(b"{}".to_vec(), vec![("/mount", &files)]).is_err());
    for end in [0, 7, 8, 12, encoded.len() - 1] {
        assert!(split_input(&encoded[..end]).is_err());
    }
    let mut trailing = encoded.clone();
    trailing.push(0);
    assert!(split_input(&trailing).is_err());
    let mut payload = payload.to_vec();
    payload[0..4].copy_from_slice(&u32::MAX.to_be_bytes());
    assert!(decode(&payload).is_err());
}

#[test]
fn final_input_matches_existing_payload_framing_for_multiple_groups() {
    let first = [StorageFile {
        path: "a".into(),
        mode: 0o644,
        mtime: 7,
        content: vec![42],
    }];
    let second = [StorageFile {
        path: "b".into(),
        mode: 0o755,
        mtime: 8,
        content: vec![1, 2],
    }];
    let groups = [("/first", first.as_slice()), ("/second", second.as_slice())];
    let payload = encode(&groups).unwrap();
    let mut expected = Vec::new();
    expected.extend_from_slice(INPUT_MAGIC);
    expected.extend_from_slice(&2_u32.to_be_bytes());
    expected.extend_from_slice(b"{}");
    expected.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    expected.extend_from_slice(&payload);
    assert_eq!(encode_input(b"{}", &groups).unwrap(), expected);
    assert_eq!(split_input(&expected).unwrap().1, payload);

    // Pin a simple wire fixture independently of either payload writer.
    let one = [("/m", first.as_slice())];
    let mut fixture = Vec::new();
    fixture.extend_from_slice(INPUT_MAGIC);
    fixture.extend_from_slice(&2_u32.to_be_bytes());
    fixture.extend_from_slice(b"{}");
    fixture.extend_from_slice(&36_u32.to_be_bytes());
    fixture.extend_from_slice(&1_u32.to_be_bytes());
    fixture.extend_from_slice(&2_u32.to_be_bytes());
    fixture.extend_from_slice(b"/m");
    fixture.extend_from_slice(&1_u32.to_be_bytes());
    fixture.extend_from_slice(&1_u32.to_be_bytes());
    fixture.extend_from_slice(b"a");
    fixture.extend_from_slice(&0o644_u32.to_be_bytes());
    fixture.extend_from_slice(&7_u64.to_be_bytes());
    fixture.extend_from_slice(&1_u32.to_be_bytes());
    fixture.push(42);
    assert_eq!(encode_input(b"{}", &one).unwrap(), fixture);
    let prepared = PreparedInput::new(b"{}".to_vec(), one.to_vec()).unwrap();
    assert_eq!(prepared.manifest_len(), 2);
    assert_eq!(prepared.payload_len(), 36);
    assert_eq!(prepared.into_bytes(), fixture);
}

#[test]
fn mixed_input_carries_both_source_kinds_within_one_payload_budget() {
    let path = format!("{STAGED_ARCHIVE_DIR}/mixed.tar.gz");
    let files = [StorageFile {
        path: "file".into(),
        mode: 0o644,
        mtime: 5,
        content: b"data".to_vec(),
    }];
    let prepared =
        PreparedInput::new(b"mixed manifest".to_vec(), vec![("/mount", &files)]).unwrap();
    let encode = |body: &[u8]| inline_archives::encode_mixed_input(&[(&path, body)], &prepared);
    let input = encode(b"archive").unwrap();
    let (manifest, payload) = split_input(&input).unwrap();
    assert_eq!(manifest, b"mixed manifest");
    let mixed = inline_archives::split_mixed_payload(payload)
        .unwrap()
        .unwrap();
    assert_eq!(
        inline_archives::decode(mixed.archives).unwrap()[path.as_str()],
        b"archive"
    );
    assert_files(&decode(mixed.decoded_files).unwrap()[0].files, &files);
    assert!(inline_archives::split_mixed_payload(&payload[..7]).is_err());
    let capacity = MAX_PAYLOAD_BYTES - payload.len() + b"archive".len();
    let body = vec![0; capacity + 1];
    assert_eq!(
        split_input(&encode(&body[..capacity]).unwrap())
            .unwrap()
            .1
            .len(),
        MAX_PAYLOAD_BYTES
    );
    assert!(encode(&body).is_none());
}

#[test]
fn ordered_input_retains_both_codecs_and_the_existing_payload_cap() {
    use inline_archives::{encode_ordered_input, split_ordered_payload};

    let source = format!("{STAGED_ARCHIVE_DIR}/ordered.tar.gz");
    let files = [StorageFile {
        path: "file".into(),
        mode: 0o644,
        mtime: 1,
        content: b"decoded".to_vec(),
    }];
    let decoded =
        PreparedInput::new(b"decoded manifest".to_vec(), vec![("/mount", &files)]).unwrap();
    let encode =
        |archive: &[u8]| encode_ordered_input(b"archive manifest", &[(&source, archive)], &decoded);
    let input = encode(b"archive").unwrap();
    let (manifest, payload) = split_input(&input).unwrap();
    assert_eq!(manifest, b"archive manifest");
    let pair = split_ordered_payload(payload).unwrap().unwrap();
    assert_eq!(pair.decoded_manifest, b"decoded manifest");
    assert_files(&decode(pair.decoded_files).unwrap()[0].files, &files);
    assert_eq!(
        inline_archives::decode(pair.archives).unwrap()[source.as_str()],
        b"archive"
    );
    assert!(split_ordered_payload(pair.archives).unwrap().is_none());
    assert!(split_ordered_payload(pair.decoded_files).unwrap().is_none());
    assert!(split_ordered_payload(&payload[..7]).is_err());
    let mut nested = payload.to_vec();
    let decoded_start = payload.len() - pair.decoded_files.len();
    nested[decoded_start..decoded_start + 4].copy_from_slice(&payload[..4]);
    assert!(split_ordered_payload(&nested).is_err());

    let limit = MAX_PAYLOAD_BYTES - payload.len() + b"archive".len();
    let archive = vec![0; limit + 1];
    let full = encode(&archive[..limit]).unwrap();
    assert_eq!(split_input(&full).unwrap().1.len(), MAX_PAYLOAD_BYTES);
    assert!(encode(&archive).is_none());
    assert!(inline_archives::encode_input(b"archive manifest", &[(&source, &archive)]).is_some());
}

#[test]
fn final_input_accepts_exact_payload_cap_and_rejects_one_extra_byte() {
    let mounts: Vec<_> = (0..15).map(|i| format!("/mount-{i}")).collect();
    let mut files: Vec<Vec<StorageFile>> = (0..15)
        .map(|_| {
            (0..4)
                .map(|index| StorageFile {
                    path: format!("file-{index}"),
                    mode: 0o644,
                    mtime: 1,
                    content: vec![0; MAX_FILE_BYTES],
                })
                .collect()
        })
        .collect();
    files[14][3].content.clear();
    let groups: Vec<_> = mounts
        .iter()
        .zip(&files)
        .map(|(mount, files)| (mount.as_str(), files.as_slice()))
        .collect();
    let remaining = MAX_PAYLOAD_BYTES - encoded_payload_len(&groups).unwrap();
    assert!(remaining < MAX_FILE_BYTES);
    files[14][3].content.resize(remaining, 0);
    let groups: Vec<_> = mounts
        .iter()
        .zip(&files)
        .map(|(mount, files)| (mount.as_str(), files.as_slice()))
        .collect();
    assert_eq!(encoded_payload_len(&groups).unwrap(), MAX_PAYLOAD_BYTES);
    let prepared = PreparedInput::new(vec![b' '; MAX_MANIFEST_BYTES], groups).unwrap();
    assert_eq!(prepared.manifest_len(), MAX_MANIFEST_BYTES);
    assert_eq!(prepared.payload_len(), MAX_PAYLOAD_BYTES);
    let encoded = prepared.into_bytes();
    assert_eq!(encoded.len(), MAX_INPUT_BYTES);
    let (manifest, payload) = split_input(&encoded).unwrap();
    assert_eq!(manifest.len(), MAX_MANIFEST_BYTES);
    assert_eq!(payload.len(), MAX_PAYLOAD_BYTES);

    files[14][3].content.push(0);
    let groups: Vec<_> = mounts
        .iter()
        .zip(&files)
        .map(|(mount, files)| (mount.as_str(), files.as_slice()))
        .collect();
    assert!(PreparedInput::new(b"{}".to_vec(), groups).is_err());
    assert_eq!(files[14][3].content.len(), remaining + 1);
}

#[test]
fn enforces_storage_count_path_metadata_and_manifest_bounds() {
    let mut files: Vec<_> = (0..MAX_FILES)
        .map(|index| StorageFile {
            path: format!("file-{index}"),
            mode: 0o777,
            mtime: i64::MAX as u64,
            content: vec![0; MAX_STORAGE_BYTES / MAX_FILES],
        })
        .collect();
    assert!(validate_files(&files).is_ok());
    files[0].content.push(0);
    assert!(validate_files(&files).is_err());
    files[0].content.pop();
    files.push(StorageFile {
        path: "extra".into(),
        mode: 0o644,
        mtime: 0,
        content: vec![],
    });
    assert!(validate_files(&files).is_err());
    files.pop();
    files[0].path = "a".repeat(MAX_PATH_BYTES);
    assert!(validate_files(&files).is_ok());
    files[0].path.push('a');
    assert!(validate_files(&files).is_err());
    files[0].path = "file-0".into();
    files[0].mode = 0o4755;
    assert!(validate_files(&files).is_err());
    files[0].mode = 0o644;
    files[0].mtime = i64::MAX as u64 + 1;
    assert!(validate_files(&files).is_err());
    files[0].mtime = 1;
    assert!(encode_input(&vec![b' '; MAX_MANIFEST_BYTES], &[("/mount", &files)]).is_ok());
    assert!(encode_input(&vec![b' '; MAX_MANIFEST_BYTES + 1], &[("/mount", &files)]).is_err());
    assert!(
        PreparedInput::new(vec![b' '; MAX_MANIFEST_BYTES + 1], vec![("/mount", &files)]).is_err()
    );
}

#[test]
fn aggregate_paths_remain_bounded_and_sorted_checks_preserve_order() {
    let make = |path: String| StorageFile {
        path,
        mode: 0o640,
        mtime: 1,
        content: Vec::new(),
    };
    let mut files: Vec<_> = (0..MAX_FILES)
        .map(|index| make(format!("{index:04}-{}", "a".repeat(123))))
        .collect();
    assert_eq!(
        files.iter().map(|f| f.path.len()).sum::<usize>(),
        MAX_TOTAL_PATH_BYTES
    );
    validate_files(&files).unwrap();
    files[0].path.push('a');
    assert!(validate_files(&files).is_err());

    for paths in [
        vec!["a/b", "a-b", "a"],
        vec!["a", "a-b", "a/b"],
        vec!["a/b", "a/b"],
    ] {
        let entries: Vec<_> = paths.iter().map(|path| make((*path).into())).collect();
        assert!(validate_files(&entries).is_err(), "{paths:?}");
    }
    let entries: Vec<_> = ["z", "a/b", "a-b"]
        .into_iter()
        .map(|p| make(p.into()))
        .collect();
    validate_files(&entries).unwrap();
    assert_eq!(
        entries.iter().map(|f| f.path.as_str()).collect::<Vec<_>>(),
        ["z", "a/b", "a-b"]
    );
}

#[test]
fn whole_input_file_count_retains_original_allocation_envelope() {
    let files: Vec<_> = (0..MAX_FILES)
        .map(|index| StorageFile {
            path: format!("file-{index}"),
            mode: 0o640,
            mtime: 1,
            content: Vec::new(),
        })
        .collect();
    let fitting_groups = MAX_TOTAL_FILES / MAX_FILES;
    let mounts: Vec<_> = (0..=fitting_groups)
        .map(|index| format!("/mount-{index}"))
        .collect();
    let groups: Vec<_> = mounts
        .iter()
        .map(|mount| (mount.as_str(), files.as_slice()))
        .collect();
    let encoded = encode(&groups[..fitting_groups]).unwrap();
    assert_eq!(
        decode(&encoded)
            .unwrap()
            .iter()
            .map(|g| g.files.len())
            .sum::<usize>(),
        MAX_TOTAL_FILES
    );
    assert!(encoded_payload_len(&groups).is_err());
    let mut unchecked = Vec::new();
    encode_groups_into(&mut unchecked, &groups);
    assert!(unchecked.len() < MAX_PAYLOAD_BYTES);
    assert!(decode(&unchecked).is_err());
}

#[test]
fn decoding_enforces_each_groups_content_and_path_envelopes() {
    let mut files: Vec<_> = (0..MAX_STORAGE_BYTES / MAX_FILE_BYTES)
        .map(|index| StorageFile {
            path: format!("file-{index}"),
            mode: 0o640,
            mtime: 1,
            content: vec![0; MAX_FILE_BYTES],
        })
        .collect();
    let encoded = encode(&[("/mount", &files)]).unwrap();
    assert_files(&decode(&encoded).unwrap().remove(0).files, &files);
    files.push(StorageFile {
        path: "overflow".into(),
        mode: 0o640,
        mtime: 1,
        content: vec![0],
    });
    let mut unchecked = Vec::new();
    encode_groups_into(&mut unchecked, &[("/mount", &files)]);
    assert!(unchecked.len() < MAX_PAYLOAD_BYTES);
    assert_eq!(
        decode(&unchecked).unwrap_err().kind(),
        io::ErrorKind::InvalidData
    );

    let mut files: Vec<_> = (0..MAX_FILES)
        .map(|index| StorageFile {
            path: format!("{index:04}-{}", "a".repeat(123)),
            mode: 0o640,
            mtime: 1,
            content: Vec::new(),
        })
        .collect();
    let encoded = encode(&[("/mount", &files)]).unwrap();
    assert_files(&decode(&encoded).unwrap().remove(0).files, &files);
    files[0].path.push('a');
    let mut unchecked = Vec::new();
    encode_groups_into(&mut unchecked, &[("/mount", &files)]);
    assert!(unchecked.len() < MAX_PAYLOAD_BYTES);
    assert_eq!(
        decode(&unchecked).unwrap_err().kind(),
        io::ErrorKind::InvalidData
    );
}

#[test]
fn aggregate_payload_limit_counts_content_and_framing() {
    let files: Vec<_> = (0..4)
        .map(|index| StorageFile {
            path: format!("file-{index}"),
            mode: 0o644,
            mtime: 1,
            content: vec![0; MAX_FILE_BYTES],
        })
        .collect();
    let mounts: Vec<_> = (0..15).map(|index| format!("/mount-{index}")).collect();
    let groups: Vec<_> = mounts
        .iter()
        .map(|mount| (mount.as_str(), files.as_slice()))
        .collect();
    let size = encoded_payload_len(&groups[..14]).unwrap();
    assert_eq!(encode(&groups[..14]).unwrap().len(), size);
    assert!(encoded_payload_len(&groups).is_err());
    assert!(encode(&groups).is_err());
    let duplicate = [("/mount", files.as_slice()), ("/mount", files.as_slice())];
    assert!(encoded_payload_len(&duplicate).is_err());
    assert!(encode_input(b"{}", &duplicate).is_err());
    assert!(encode_input(b"{}", &[]).is_err());
}

#[test]
fn bindings_accept_complete_fresh_artifacts_and_reject_other_artifact_states() {
    let valid = manifest(Vec::new(), vec![artifact_entry("/artifact")]);
    validate_bindings(&valid, ["/artifact"]).unwrap();

    for invalid in ["empty", "cached", "source", "name", "storage-id", "version"] {
        let mut entry = artifact_entry("/artifact");
        if invalid == "empty" {
            entry.empty = true;
        } else if invalid == "cached" {
            entry.cached = true;
        } else if invalid == "source" {
            entry.archive_url = None;
        } else if invalid == "name" {
            entry.vas_storage_name = None;
        } else if invalid == "storage-id" {
            entry.vas_storage_id = Some(String::new());
        } else {
            entry.vas_version_id = None;
        }
        assert!(
            validate_bindings(&manifest(Vec::new(), vec![entry]), ["/artifact"]).is_err(),
            "{invalid}"
        );
    }
}

#[test]
fn bindings_reject_artifact_overlap_before_transport_splitting() {
    for other in ["/artifact", "/artifact/child", "/"] {
        let source = manifest(
            vec![storage_entry(other)],
            vec![artifact_entry("/artifact")],
        );
        assert!(
            validate_bindings(&source, ["/artifact"]).is_err(),
            "{other}"
        );
    }
}

fn collect_vectored(input: &VectoredStorageInput<'_>) -> Vec<u8> {
    let mut slices_iter = input.slices();
    let expected_len = slices_iter.len();
    let mut observed = 0;
    let mut out = Vec::new();
    for slice in &mut slices_iter {
        assert!(!slice.is_empty(), "vectored slices must be non-empty");
        observed += 1;
        out.extend_from_slice(slice);
    }
    assert_eq!(observed, expected_len);
    assert_eq!(slices_iter.next(), None);
    assert_eq!(out.len(), input.total_len());
    assert_eq!(input.to_vec(), out);
    out
}

#[test]
fn vectored_encoders_match_contiguous_bytes_across_all_formats_and_high_slice_counts() {
    let first = [
        StorageFile {
            path: "empty".into(),
            mode: 0o644,
            mtime: 1,
            content: Vec::new(),
        },
        StorageFile {
            path: "alpha".into(),
            mode: 0o755,
            mtime: 7,
            content: b"payload-alpha".to_vec(),
        },
    ];
    let second = [StorageFile {
        path: "beta".into(),
        mode: 0o600,
        mtime: 9,
        content: b"payload-beta-12345".to_vec(),
    }];
    let groups = [("/first", first.as_slice()), ("/second", second.as_slice())];

    // 1. Direct & PreparedInput decoded files (borrowing file slices in place).
    let expected_files = encode_input(b"{\"m\":1}", &groups).unwrap();
    let direct_vectored = encode_vectored_input(b"{\"m\":1}", &groups).unwrap();
    assert_eq!(direct_vectored.manifest_len(), 7);
    assert_eq!(direct_vectored.payload_len(), expected_files.len() - 16 - 7);
    assert_eq!(collect_vectored(&direct_vectored), expected_files);
    assert!(
        direct_vectored
            .slices()
            .any(|s| std::ptr::eq(s, first[1].content.as_slice()))
    );
    assert!(
        direct_vectored
            .slices()
            .any(|s| std::ptr::eq(s, second[0].content.as_slice()))
    );

    let prepared = PreparedInput::new(b"{\"m\":1}".to_vec(), groups.to_vec()).unwrap();
    let prepared_vectored = prepared.into_vectored();
    assert_eq!(collect_vectored(&prepared_vectored), expected_files);

    // All-empty files batch (borrowed_slices == 0) emits one coalesced inline slice.
    let empty_only = [StorageFile {
        path: "zero".into(),
        mode: 0o644,
        mtime: 3,
        content: Vec::new(),
    }];
    let empty_groups = [("/empty", empty_only.as_slice())];
    let empty_vectored = encode_vectored_input(b"{}", &empty_groups).unwrap();
    assert_eq!(empty_vectored.slices().len(), 1);
    assert_eq!(
        collect_vectored(&empty_vectored),
        encode_input(b"{}", &empty_groups).unwrap()
    );

    // 2. Inline archives, mixed, and ordered inputs (borrowing archive & file slices).
    let archive_a_path = format!("{STAGED_ARCHIVE_DIR}/a.tar.gz");
    let archive_b_path = format!("{STAGED_ARCHIVE_DIR}/b.tar.gz");
    let archive_a = b"gzip-bytes-a";
    let archive_b = b"gzip-bytes-bb";
    let sources = [
        (archive_a_path.as_str(), archive_a.as_slice()),
        (archive_b_path.as_str(), archive_b.as_slice()),
    ];

    let expected_archives = inline_archives::encode_input(b"archive-manifest", &sources).unwrap();
    let vectored_archives =
        inline_archives::encode_vectored_input(b"archive-manifest", &sources).unwrap();
    assert_eq!(collect_vectored(&vectored_archives), expected_archives);
    assert!(
        vectored_archives
            .slices()
            .any(|s| std::ptr::eq(s, archive_a.as_slice()))
    );
    assert!(
        vectored_archives
            .slices()
            .any(|s| std::ptr::eq(s, archive_b.as_slice()))
    );

    let prepared_for_mixed =
        PreparedInput::new(b"mixed-manifest".to_vec(), groups.to_vec()).unwrap();
    let expected_mixed =
        inline_archives::encode_mixed_input(&sources, &prepared_for_mixed).unwrap();
    let vectored_mixed =
        inline_archives::encode_vectored_mixed_input(&sources, &prepared_for_mixed).unwrap();
    assert_eq!(collect_vectored(&vectored_mixed), expected_mixed);
    assert!(
        vectored_mixed
            .slices()
            .any(|s| std::ptr::eq(s, archive_a.as_slice()))
    );
    assert!(
        vectored_mixed
            .slices()
            .any(|s| std::ptr::eq(s, second[0].content.as_slice()))
    );

    let expected_ordered =
        inline_archives::encode_ordered_input(b"outer-manifest", &sources, &prepared_for_mixed)
            .unwrap();
    let vectored_ordered = inline_archives::encode_vectored_ordered_input(
        b"outer-manifest",
        &sources,
        &prepared_for_mixed,
    )
    .unwrap();
    assert_eq!(collect_vectored(&vectored_ordered), expected_ordered);
    assert!(
        vectored_ordered
            .slices()
            .any(|s| std::ptr::eq(s, archive_b.as_slice()))
    );
    assert!(
        vectored_ordered
            .slices()
            .any(|s| std::ptr::eq(s, first[1].content.as_slice()))
    );

    // 3. High slice count (> 1,024 Linux IOV_MAX) decoded batch.
    let many_files: Vec<_> = (0..1500)
        .map(|index| StorageFile {
            path: format!("dir/file-{index:04}.txt"),
            mode: 0o644,
            mtime: index as u64,
            content: format!("content-{index:04}").into_bytes(),
        })
        .collect();
    let many_groups = [("/many", many_files.as_slice())];
    let expected_many = encode_input(b"{}", &many_groups).unwrap();
    let vectored_many = encode_vectored_input(b"{}", &many_groups).unwrap();
    assert!(
        vectored_many.slices().len() > 2048,
        "expected > 2048 slices for 1500 non-empty files, got {}",
        vectored_many.slices().len()
    );
    assert_eq!(collect_vectored(&vectored_many), expected_many);

    // 4. Exact MAX_INPUT_BYTES cap parity.
    let cap_mounts: Vec<_> = (0..15).map(|i| format!("/cap-{i}")).collect();
    let mut cap_files: Vec<Vec<StorageFile>> = (0..15)
        .map(|_| {
            (0..4)
                .map(|index| StorageFile {
                    path: format!("f-{index}"),
                    mode: 0o644,
                    mtime: 1,
                    content: vec![0x5a; MAX_FILE_BYTES],
                })
                .collect()
        })
        .collect();
    cap_files[14][3].content.clear();
    let cap_groups: Vec<_> = cap_mounts
        .iter()
        .zip(&cap_files)
        .map(|(m, f)| (m.as_str(), f.as_slice()))
        .collect();
    let rem = MAX_PAYLOAD_BYTES - encoded_payload_len(&cap_groups).unwrap();
    cap_files[14][3].content.resize(rem, 0x5a);
    let cap_groups: Vec<_> = cap_mounts
        .iter()
        .zip(&cap_files)
        .map(|(m, f)| (m.as_str(), f.as_slice()))
        .collect();
    let cap_manifest = vec![b' '; MAX_MANIFEST_BYTES];
    let cap_vectored = PreparedInput::new(cap_manifest.clone(), cap_groups.clone())
        .unwrap()
        .into_vectored();
    assert_eq!(cap_vectored.total_len(), MAX_INPUT_BYTES);
    assert_eq!(
        collect_vectored(&cap_vectored),
        encode_input(&cap_manifest, &cap_groups).unwrap()
    );

    // 5. Validation error parity.
    let oversized_manifest = vec![b' '; MAX_MANIFEST_BYTES + 1];
    assert!(encode_vectored_input(&oversized_manifest, &groups).is_err());
    assert!(encode_vectored_input(b"{}", &[]).is_err());
    assert!(inline_archives::encode_vectored_input(&oversized_manifest, &sources).is_none());
    assert!(inline_archives::encode_vectored_input(b"{}", &[]).is_none());
    assert!(inline_archives::encode_vectored_input(b"{}", &[(&archive_a_path, b"")]).is_none());
    assert!(inline_archives::encode_vectored_input(b"{}", &[("/bad/path.tar.gz", b"x")]).is_none());
    assert!(
        inline_archives::encode_vectored_ordered_input(
            &oversized_manifest,
            &sources,
            &prepared_for_mixed
        )
        .is_none()
    );
    let max_plus_one = vec![0u8; MAX_PAYLOAD_BYTES];
    assert!(
        inline_archives::encode_vectored_mixed_input(
            &[(archive_a_path.as_str(), max_plus_one.as_slice())],
            &prepared_for_mixed
        )
        .is_none()
    );
}

#[test]
fn decoded_mount_paths_scans_mounts_without_copying_and_rejects_malformed_payloads() {
    let first = [StorageFile {
        path: "a/file.txt".into(),
        mode: 0o644,
        mtime: 10,
        content: vec![0xAA; 1024],
    }];
    let second = [
        StorageFile {
            path: "b/one".into(),
            mode: 0o600,
            mtime: 20,
            content: Vec::new(),
        },
        StorageFile {
            path: "b/two".into(),
            mode: 0o755,
            mtime: 30,
            content: b"payload".to_vec(),
        },
    ];
    let payload = encode(&[
        ("/home/user/first", first.as_slice()),
        ("/home/user/second", second.as_slice()),
    ])
    .unwrap();
    let mounts = decoded_mount_paths(&payload).unwrap();
    assert_eq!(mounts, vec!["/home/user/first", "/home/user/second"]);
    // Returned mount strings borrow directly from the payload buffer.
    let base = payload.as_ptr() as usize;
    let end = base + payload.len();
    for mount in &mounts {
        let ptr = mount.as_ptr() as usize;
        assert!(ptr >= base && ptr + mount.len() <= end);
    }

    // Zero groups rejected.
    assert!(decoded_mount_paths(&0u32.to_be_bytes()).is_err());

    // Truncated payloads rejected at every prefix length.
    for cut in [0, 3, 4, 8, payload.len() - 1] {
        assert!(decoded_mount_paths(&payload[..cut]).is_err(), "cut={cut}");
    }

    // Trailing bytes rejected.
    let mut trailing = payload.clone();
    trailing.push(0);
    assert!(decoded_mount_paths(&trailing).is_err());

    // Duplicate mounts rejected.
    let mut duplicate = Vec::new();
    encode_groups_into(
        &mut duplicate,
        &[
            ("/home/user/dup", first.as_slice()),
            ("/home/user/dup", second.as_slice()),
        ],
    );
    assert!(decoded_mount_paths(&duplicate).is_err());

    // Relative mount rejected.
    let mut relative = Vec::new();
    encode_groups_into(&mut relative, &[("relative/mount", first.as_slice())]);
    assert!(decoded_mount_paths(&relative).is_err());

    // Non-UTF-8 mount rejected.
    let mut invalid_utf8 = payload.clone();
    // [4B group_count=2][4B mount_len=16]["/home/user/first"...]
    invalid_utf8[8] = 0xFF;
    assert!(decoded_mount_paths(&invalid_utf8).is_err());

    // Group with zero files rejected.
    let mut zero_files = Vec::new();
    zero_files.extend_from_slice(&1u32.to_be_bytes());
    put_bytes(&mut zero_files, b"/home/user/empty");
    zero_files.extend_from_slice(&0u32.to_be_bytes());
    assert!(decoded_mount_paths(&zero_files).is_err());

    // Group exceeding MAX_STORAGE_BYTES rejected.
    let mut oversized_files: Vec<_> = (0..MAX_STORAGE_BYTES / MAX_FILE_BYTES)
        .map(|index| StorageFile {
            path: format!("f-{index}"),
            mode: 0o644,
            mtime: 1,
            content: vec![0; MAX_FILE_BYTES],
        })
        .collect();
    oversized_files.push(StorageFile {
        path: "overflow".into(),
        mode: 0o644,
        mtime: 1,
        content: vec![0],
    });
    let mut oversized = Vec::new();
    encode_groups_into(&mut oversized, &[("/mount", &oversized_files)]);
    assert!(oversized.len() < MAX_PAYLOAD_BYTES);
    assert!(decoded_mount_paths(&oversized).is_err());

    // Archive/mixed/ordered payloads fail closed.
    let archive_path = format!("{STAGED_ARCHIVE_DIR}/a.tar.gz");
    let archive_input =
        inline_archives::encode_input(b"{}", &[(&archive_path, b"archive")]).unwrap();
    let (_, archive_payload) = split_input(&archive_input).unwrap();
    assert!(decoded_mount_paths(archive_payload).is_err());
}
