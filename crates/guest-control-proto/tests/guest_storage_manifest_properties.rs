use std::path::Path;

use guest_control_proto::{
    DecodedExecResult, DecodedGuestStorageManifestNextRequest, DecodedGuestStorageManifestRequest,
    ExecCapturedOutput, ExecTermination, GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES,
    GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES, GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES,
    MAX_EXEC_STDIN_BYTES, MSG_GUEST_STORAGE_MANIFEST, MSG_GUEST_STORAGE_MANIFEST_CONCURRENT,
    MSG_GUEST_STORAGE_MANIFEST_NEXT, MSG_GUEST_STORAGE_MANIFEST_RESULT, ProtocolError,
    decode_guest_storage_manifest_concurrent_request, decode_guest_storage_manifest_next_request,
    decode_guest_storage_manifest_request, decode_guest_storage_manifest_result, encode,
    encode_exec_result, encode_guest_storage_manifest_concurrent_request,
    encode_guest_storage_manifest_concurrent_request_frame_into,
    encode_guest_storage_manifest_concurrent_request_frame_parts,
    encode_guest_storage_manifest_next_request,
    encode_guest_storage_manifest_next_request_frame_into,
    encode_guest_storage_manifest_next_request_frame_parts, encode_guest_storage_manifest_request,
    encode_guest_storage_manifest_request_frame_into,
    encode_guest_storage_manifest_request_frame_parts, encode_guest_storage_manifest_result,
    encode_guest_storage_manifest_result_frame_into,
};
use proptest::prelude::*;
use proptest::test_runner::{Config as ProptestConfig, RngSeed, TestCaseError, TestCaseResult};

const PROPERTY_CASES: u32 = 128;
const PROPERTY_SEED: u64 = 0x570A_6E57_2026_0828;
const MAX_GENERATED_TEXT_CHARS: usize = 12;
const MAX_GENERATED_MANIFEST_BYTES: usize = 64;
const MAX_GENERATED_OUTPUT_BYTES: usize = 64;
const MAX_ARBITRARY_PAYLOAD_BYTES: usize = 512;

#[test]
fn request_has_stable_utf8_context_bytes() {
    let payload = b"\0\0\0\x17\0\x04r\xc3\xban\0\x07/run/\xc3\xa9\0\0\0\x02{}";
    assert_eq!(
        encode_guest_storage_manifest_request(23, "rún", "/run/é", b"{}").unwrap(),
        payload
    );
    assert_eq!(
        decode_guest_storage_manifest_request(payload).unwrap(),
        DecodedGuestStorageManifestRequest {
            timeout_ms: 23,
            run_id: "rún",
            runtime_dir: "/run/é",
            manifest_json: b"{}",
        }
    );
    assert!(matches!(
        decode_guest_storage_manifest_request(&payload[..9]),
        Err(ProtocolError::InvalidPayload(
            "guest_storage_manifest run_id truncated"
        ))
    ));
}

#[test]
fn vectored_storage_frame_parts_match_contiguous_frame_bytes_and_validation() {
    use guest_contracts::storage_files::{
        self, MAX_FILE_BYTES, MAX_INPUT_BYTES, MAX_MANIFEST_BYTES, MAX_PAYLOAD_BYTES,
        STAGED_ARCHIVE_DIR, StorageFile,
    };

    let collect_frame = |frame: &guest_control_proto::StorageManifestFrame<'_>| {
        let mut out = Vec::new();
        for slice in frame.slices() {
            assert!(!slice.is_empty(), "frame slices must be non-empty");
            out.extend_from_slice(slice);
        }
        out
    };

    // 1. Ordered archive + decoded batch exceeding 1,024 slices (borrowing payloads in place).
    let files: Vec<_> = (0..1200)
        .map(|index| StorageFile {
            path: format!("f-{index:04}"),
            mode: 0o644,
            mtime: 42,
            content: format!("body-{index:04}").into_bytes(),
        })
        .collect();
    let prepared =
        storage_files::PreparedInput::new(b"{\"decoded\":true}".to_vec(), vec![("/m", &files)])
            .unwrap();
    let archive_path = format!("{STAGED_ARCHIVE_DIR}/a.tar.gz");
    let archive_bytes = b"archive-body";
    let vectored_ordered = storage_files::inline_archives::encode_vectored_ordered_input(
        b"{\"outer\":true}",
        &[(archive_path.as_str(), archive_bytes.as_slice())],
        &prepared,
    )
    .unwrap();
    let contiguous_ordered = vectored_ordered.to_vec();

    let mut expected_frame = Vec::new();
    encode_guest_storage_manifest_request_frame_into(
        &mut expected_frame,
        11,
        5_000,
        "run-11",
        "/run/vm0/runs/run-11",
        &contiguous_ordered,
    )
    .unwrap();
    let vectored_frame = encode_guest_storage_manifest_request_frame_parts(
        11,
        5_000,
        "run-11",
        "/run/vm0/runs/run-11",
        &vectored_ordered,
    )
    .unwrap();
    assert!(vectored_frame.slices().count() > 2048);
    assert!(
        vectored_frame
            .slices()
            .any(|s| std::ptr::eq(s, archive_bytes.as_slice()))
    );
    assert_eq!(collect_frame(&vectored_frame), expected_frame);

    // 2. Exact MAX_INPUT_BYTES boundary parity.
    let cap_mounts: Vec<_> = (0..15).map(|i| format!("/cap-{i}")).collect();
    let mut cap_files: Vec<Vec<StorageFile>> = (0..15)
        .map(|_| {
            (0..4)
                .map(|index| StorageFile {
                    path: format!("f-{index}"),
                    mode: 0o644,
                    mtime: 1,
                    content: vec![0xA5; MAX_FILE_BYTES],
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
    let rem = MAX_PAYLOAD_BYTES - storage_files::encoded_payload_len(&cap_groups).unwrap();
    cap_files[14][3].content.resize(rem, 0xA5);
    let cap_groups: Vec<_> = cap_mounts
        .iter()
        .zip(&cap_files)
        .map(|(m, f)| (m.as_str(), f.as_slice()))
        .collect();
    let cap_manifest = vec![b' '; MAX_MANIFEST_BYTES];
    let cap_vectored = storage_files::encode_vectored_input(&cap_manifest, &cap_groups).unwrap();
    assert_eq!(cap_vectored.total_len(), MAX_INPUT_BYTES);
    let cap_contiguous = cap_vectored.to_vec();
    let mut expected_cap = Vec::new();
    encode_guest_storage_manifest_request_frame_into(
        &mut expected_cap,
        7,
        100,
        "run",
        "/run",
        &cap_contiguous,
    )
    .unwrap();
    let cap_frame =
        encode_guest_storage_manifest_request_frame_parts(7, 100, "run", "/run", &cap_vectored)
            .unwrap();
    assert_eq!(collect_frame(&cap_frame), expected_cap);

    // 3. Validation error parity.
    assert!(
        encode_guest_storage_manifest_request_frame_parts(
            11,
            0,
            "run-11",
            "/run",
            &vectored_ordered
        )
        .is_err()
    );
    assert!(
        encode_guest_storage_manifest_request_frame_parts(11, 1, "", "/run", &vectored_ordered)
            .is_err()
    );
    assert!(
        encode_guest_storage_manifest_request_frame_parts(
            11,
            1,
            "run-11",
            "relative",
            &vectored_ordered,
        )
        .is_err()
    );
}

#[test]
fn storage_manifest_next_round_trips_and_rejects_zero_after_seq() {
    use guest_contracts::storage_files::{self, StorageFile};

    let payload = encode_guest_storage_manifest_next_request(
        42,
        1_500,
        "run-next",
        "/run/vm0/runs/run-next",
        br#"{"storages":[]}"#,
    )
    .unwrap();
    assert_eq!(
        decode_guest_storage_manifest_next_request(&payload).unwrap(),
        DecodedGuestStorageManifestNextRequest {
            after_seq: 42,
            request: DecodedGuestStorageManifestRequest {
                timeout_ms: 1_500,
                run_id: "run-next",
                runtime_dir: "/run/vm0/runs/run-next",
                manifest_json: br#"{"storages":[]}"#,
            },
        }
    );

    // Frame-into matches encode(MSG_GUEST_STORAGE_MANIFEST_NEXT, seq, payload).
    let expected_json_frame = encode(MSG_GUEST_STORAGE_MANIFEST_NEXT, 43, &payload).unwrap();
    let mut json_frame = Vec::new();
    encode_guest_storage_manifest_next_request_frame_into(
        &mut json_frame,
        43,
        42,
        1_500,
        "run-next",
        "/run/vm0/runs/run-next",
        br#"{"storages":[]}"#,
    )
    .unwrap();
    assert_eq!(json_frame, expected_json_frame);

    // Vectored 0x2A frame parts match contiguous 0x2A frame bytes and borrow payloads.
    let files = [StorageFile {
        path: "alpha.txt".into(),
        mode: 0o644,
        mtime: 7,
        content: b"pipelined-body".to_vec(),
    }];
    let vectored = storage_files::encode_vectored_input(b"{}", &[("/m", &files)]).unwrap();
    let contiguous = vectored.to_vec();
    let mut expected_binary_frame = Vec::new();
    encode_guest_storage_manifest_next_request_frame_into(
        &mut expected_binary_frame,
        44,
        43,
        2_000,
        "run-next",
        "/run/vm0/runs/run-next",
        &contiguous,
    )
    .unwrap();
    let parts = encode_guest_storage_manifest_next_request_frame_parts(
        44,
        43,
        2_000,
        "run-next",
        "/run/vm0/runs/run-next",
        &vectored,
    )
    .unwrap();
    assert!(
        parts
            .slices()
            .any(|s| std::ptr::eq(s, files[0].content.as_slice()))
    );
    let collected: Vec<u8> = parts.slices().flatten().copied().collect();
    assert_eq!(collected, expected_binary_frame);

    // Round-trip wire decode through Decoder.
    let mut decoder = guest_control_proto::Decoder::new();
    let msgs = decoder.decode(&collected).unwrap();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].msg_type, MSG_GUEST_STORAGE_MANIFEST_NEXT);
    assert_eq!(msgs[0].seq, 44);
    let decoded = decode_guest_storage_manifest_next_request(&msgs[0].payload).unwrap();
    assert_eq!(decoded.after_seq, 43);
    assert_eq!(decoded.request.timeout_ms, 2_000);
    assert_eq!(decoded.request.manifest_json, contiguous);

    // Zero after_seq rejected across all encode/decode APIs.
    assert!(encode_guest_storage_manifest_next_request(0, 100, "run", "/run", b"{}").is_err());
    let mut untouched = b"keep".to_vec();
    assert!(
        encode_guest_storage_manifest_next_request_frame_into(
            &mut untouched,
            2,
            0,
            100,
            "run",
            "/run",
            b"{}",
        )
        .is_err()
    );
    assert_eq!(untouched, b"keep");
    assert!(
        encode_guest_storage_manifest_next_request_frame_parts(2, 0, 100, "run", "/run", &vectored)
            .is_err()
    );
    let mut bad_payload = 0u32.to_be_bytes().to_vec();
    bad_payload.extend_from_slice(
        &encode_guest_storage_manifest_request(100, "run", "/run", b"{}").unwrap(),
    );
    assert!(decode_guest_storage_manifest_next_request(&bad_payload).is_err());
    assert!(decode_guest_storage_manifest_next_request(&[0, 0, 1]).is_err());

    // > 1,024-slice ordered vectored 0x2A frame matches contiguous frame byte-for-byte.
    let many_files: Vec<_> = (0..1200)
        .map(|index| StorageFile {
            path: format!("p-{index:04}"),
            mode: 0o644,
            mtime: 99,
            content: format!("payload-{index:04}").into_bytes(),
        })
        .collect();
    let prepared = storage_files::PreparedInput::new(
        b"{\"decoded\":true}".to_vec(),
        vec![("/m", &many_files)],
    )
    .unwrap();
    let archive_path = format!("{}/a.tar.gz", storage_files::STAGED_ARCHIVE_DIR);
    let archive_bytes = b"archive-next";
    let vectored_many = storage_files::inline_archives::encode_vectored_ordered_input(
        b"{\"outer\":true}",
        &[(archive_path.as_str(), archive_bytes.as_slice())],
        &prepared,
    )
    .unwrap();
    let contiguous_many = vectored_many.to_vec();
    let mut expected_many = Vec::new();
    encode_guest_storage_manifest_next_request_frame_into(
        &mut expected_many,
        45,
        44,
        5_000,
        "run-many",
        "/run/vm0/runs/run-many",
        &contiguous_many,
    )
    .unwrap();
    let parts_many = encode_guest_storage_manifest_next_request_frame_parts(
        45,
        44,
        5_000,
        "run-many",
        "/run/vm0/runs/run-many",
        &vectored_many,
    )
    .unwrap();
    assert!(parts_many.slices().count() > 2048);
    assert!(
        parts_many
            .slices()
            .any(|s| std::ptr::eq(s, archive_bytes.as_slice()))
    );
    let collected_many: Vec<u8> = parts_many.slices().flatten().copied().collect();
    assert_eq!(collected_many, expected_many);

    // 4-byte after_seq is accounted for with max context and binary payload.
    let max_run_id = "r".repeat(GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES);
    let max_runtime_dir = format!(
        "/{}",
        "d".repeat(GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES - 1)
    );
    let cap_manifest = vec![b' '; storage_files::MAX_MANIFEST_BYTES];
    let cap_vectored =
        storage_files::encode_vectored_input(&cap_manifest, &[("/m", &files)]).unwrap();
    assert!(
        encode_guest_storage_manifest_next_request_frame_parts(
            46,
            45,
            1_000,
            &max_run_id,
            &max_runtime_dir,
            &cap_vectored,
        )
        .is_ok()
    );
}

#[test]
fn storage_manifest_concurrent_round_trips_and_rejects_zero_after_seq() {
    use guest_contracts::storage_files::{self, StorageFile};

    let payload = encode_guest_storage_manifest_concurrent_request(
        60,
        1_500,
        "run-concurrent",
        "/run/vm0/runs/run-concurrent",
        br#"{"storages":[]}"#,
    )
    .unwrap();
    assert_eq!(
        decode_guest_storage_manifest_concurrent_request(&payload).unwrap(),
        DecodedGuestStorageManifestNextRequest {
            after_seq: 60,
            request: DecodedGuestStorageManifestRequest {
                timeout_ms: 1_500,
                run_id: "run-concurrent",
                runtime_dir: "/run/vm0/runs/run-concurrent",
                manifest_json: br#"{"storages":[]}"#,
            },
        }
    );

    let expected_json_frame = encode(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT, 61, &payload).unwrap();
    let mut json_frame = Vec::new();
    encode_guest_storage_manifest_concurrent_request_frame_into(
        &mut json_frame,
        61,
        60,
        1_500,
        "run-concurrent",
        "/run/vm0/runs/run-concurrent",
        br#"{"storages":[]}"#,
    )
    .unwrap();
    assert_eq!(json_frame, expected_json_frame);

    let files = [StorageFile {
        path: "beta.txt".into(),
        mode: 0o644,
        mtime: 9,
        content: b"concurrent-body".to_vec(),
    }];
    let vectored = storage_files::encode_vectored_input(b"{}", &[("/m2", &files)]).unwrap();
    let contiguous = vectored.to_vec();
    let mut expected_binary_frame = Vec::new();
    encode_guest_storage_manifest_concurrent_request_frame_into(
        &mut expected_binary_frame,
        62,
        61,
        2_000,
        "run-concurrent",
        "/run/vm0/runs/run-concurrent",
        &contiguous,
    )
    .unwrap();
    let parts = encode_guest_storage_manifest_concurrent_request_frame_parts(
        62,
        61,
        2_000,
        "run-concurrent",
        "/run/vm0/runs/run-concurrent",
        &vectored,
    )
    .unwrap();
    assert!(
        parts
            .slices()
            .any(|s| std::ptr::eq(s, files[0].content.as_slice()))
    );
    let collected: Vec<u8> = parts.slices().flatten().copied().collect();
    assert_eq!(collected, expected_binary_frame);

    let mut decoder = guest_control_proto::Decoder::new();
    let msgs = decoder.decode(&collected).unwrap();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].msg_type, MSG_GUEST_STORAGE_MANIFEST_CONCURRENT);
    assert_eq!(msgs[0].seq, 62);
    let decoded = decode_guest_storage_manifest_concurrent_request(&msgs[0].payload).unwrap();
    assert_eq!(decoded.after_seq, 61);
    assert_eq!(decoded.request.timeout_ms, 2_000);
    assert_eq!(decoded.request.manifest_json, contiguous);

    assert!(
        encode_guest_storage_manifest_concurrent_request(0, 100, "run", "/run", b"{}").is_err()
    );
    let mut untouched = b"keep".to_vec();
    assert!(
        encode_guest_storage_manifest_concurrent_request_frame_into(
            &mut untouched,
            2,
            0,
            100,
            "run",
            "/run",
            b"{}",
        )
        .is_err()
    );
    assert_eq!(untouched, b"keep");
    assert!(
        encode_guest_storage_manifest_concurrent_request_frame_parts(
            2, 0, 100, "run", "/run", &vectored
        )
        .is_err()
    );
    let mut bad_payload = 0u32.to_be_bytes().to_vec();
    bad_payload.extend_from_slice(
        &encode_guest_storage_manifest_request(100, "run", "/run", b"{}").unwrap(),
    );
    assert!(decode_guest_storage_manifest_concurrent_request(&bad_payload).is_err());
    assert!(decode_guest_storage_manifest_concurrent_request(&[0, 0, 1]).is_err());
}

#[test]
fn resource_field_is_bounded_and_independent_of_terminal_metadata() {
    let result = DecodedExecResult {
        termination: ExecTermination::TimedOut,
        duration_ms: 17,
        stdout: ExecCapturedOutput::Captured {
            bytes: b"out",
            truncated: true,
        },
        stderr: ExecCapturedOutput::Captured {
            bytes: b"err",
            truncated: false,
        },
        diagnostic: "original diagnostic",
    };
    for resources in [
        &[][..],
        b"{}",
        &[0xff],
        &vec![b'x'; guest_control_proto::GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES],
    ] {
        let payload = encode_guest_storage_manifest_result(result, resources).unwrap();
        let decoded = decode_guest_storage_manifest_result(&payload).unwrap();
        assert_eq!(decoded.result, result);
        assert_eq!(decoded.resource_summary, resources);
        let mut frame = Vec::new();
        encode_guest_storage_manifest_result_frame_into(&mut frame, 7, result, resources).unwrap();
        assert_eq!(
            frame,
            encode(MSG_GUEST_STORAGE_MANIFEST_RESULT, 7, &payload).unwrap()
        );
    }
    let oversized = vec![0; guest_control_proto::GUEST_STORAGE_RESOURCE_SUMMARY_LIMIT_BYTES + 1];
    assert!(encode_guest_storage_manifest_result(result, &oversized).is_err());
    let mut frame = b"unchanged".to_vec();
    assert!(
        encode_guest_storage_manifest_result_frame_into(&mut frame, 7, result, &oversized).is_err()
    );
    assert_eq!(frame, b"unchanged");
    // Bypass the resource encoder's size guard while keeping the terminal result valid.
    let mut invalid = u16::try_from(oversized.len())
        .unwrap()
        .to_be_bytes()
        .to_vec();
    invalid.extend_from_slice(&oversized);
    invalid.extend_from_slice(
        &encode_exec_result(
            result.termination,
            result.duration_ms,
            result.stdout,
            result.stderr,
            result.diagnostic,
        )
        .unwrap(),
    );
    assert!(matches!(
        decode_guest_storage_manifest_result(&invalid),
        Err(ProtocolError::PayloadTooLarge("storage resources", size))
            if size == oversized.len()
    ));
    for invalid in [&[][..], &[0], &[0, 1], &[0, 0], &[0, 1, 0xff]] {
        assert!(decode_guest_storage_manifest_result(invalid).is_err());
    }
}

#[derive(Clone, Debug)]
struct OwnedRequest {
    timeout_ms: u32,
    run_id: String,
    runtime_dir: String,
    manifest_json: Vec<u8>,
}

impl OwnedRequest {
    fn encode(&self) -> Result<Vec<u8>, ProtocolError> {
        encode_guest_storage_manifest_request(
            self.timeout_ms,
            &self.run_id,
            &self.runtime_dir,
            &self.manifest_json,
        )
    }

    fn assert_decoded(&self, decoded: &DecodedGuestStorageManifestRequest<'_>) -> TestCaseResult {
        prop_assert_eq!(decoded.timeout_ms, self.timeout_ms);
        prop_assert_eq!(decoded.run_id, self.run_id.as_str());
        prop_assert_eq!(decoded.runtime_dir, self.runtime_dir.as_str());
        prop_assert_eq!(decoded.manifest_json, self.manifest_json.as_slice());
        Ok(())
    }

    fn layout(&self) -> RequestLayout {
        let run_id_len_offset = 4;
        let run_id_offset = run_id_len_offset + 2;
        let runtime_dir_len_offset = run_id_offset + self.run_id.len();
        let runtime_dir_offset = runtime_dir_len_offset + 2;
        let manifest_len_offset = runtime_dir_offset + self.runtime_dir.len();
        RequestLayout {
            run_id_len_offset,
            run_id_offset,
            runtime_dir_len_offset,
            runtime_dir_offset,
            manifest_len_offset,
        }
    }

    fn invalid_mutations(
        &self,
        payload: &[u8],
    ) -> Result<Vec<(&'static str, Vec<u8>)>, TestCaseError> {
        let layout = self.layout();
        let mut trailing = payload.to_vec();
        trailing.push(0);

        Ok(vec![
            ("zero timeout", with_u32(payload, 0, 0)?),
            (
                "run_id length beyond remaining payload",
                with_u16(payload, layout.run_id_len_offset, u16::MAX)?,
            ),
            (
                "runtime_dir length beyond remaining payload",
                with_u16(payload, layout.runtime_dir_len_offset, u16::MAX)?,
            ),
            (
                "manifest length beyond remaining payload",
                with_u32(payload, layout.manifest_len_offset, u32::MAX)?,
            ),
            (
                "invalid run_id UTF-8",
                with_byte(payload, layout.run_id_offset, u8::MAX)?,
            ),
            (
                "invalid runtime_dir UTF-8",
                with_byte(payload, layout.runtime_dir_offset + 1, u8::MAX)?,
            ),
            (
                "run_id embedded NUL",
                with_byte(payload, layout.run_id_offset, 0)?,
            ),
            (
                "runtime_dir embedded NUL",
                with_byte(payload, layout.runtime_dir_offset + 1, 0)?,
            ),
            ("trailing byte", trailing),
        ])
    }
}

#[derive(Clone, Copy)]
struct RequestLayout {
    run_id_len_offset: usize,
    run_id_offset: usize,
    runtime_dir_len_offset: usize,
    runtime_dir_offset: usize,
    manifest_len_offset: usize,
}

#[derive(Clone, Debug)]
struct OwnedResult {
    termination: ExecTermination,
    duration_ms: u32,
    stdout: Vec<u8>,
    stdout_truncated: bool,
    stderr: Vec<u8>,
    stderr_truncated: bool,
    diagnostic: String,
}

impl OwnedResult {
    fn stdout(&self) -> ExecCapturedOutput<'_> {
        ExecCapturedOutput::Captured {
            bytes: &self.stdout,
            truncated: self.stdout_truncated,
        }
    }

    fn stderr(&self) -> ExecCapturedOutput<'_> {
        ExecCapturedOutput::Captured {
            bytes: &self.stderr,
            truncated: self.stderr_truncated,
        }
    }

    fn encode(&self) -> Result<Vec<u8>, ProtocolError> {
        encode_guest_storage_manifest_result(
            guest_control_proto::DecodedExecResult {
                termination: self.termination,
                duration_ms: self.duration_ms,
                stdout: self.stdout(),
                stderr: self.stderr(),
                diagnostic: &self.diagnostic,
            },
            &[],
        )
    }

    fn assert_decoded(&self, decoded: &DecodedExecResult<'_>) -> TestCaseResult {
        prop_assert_eq!(decoded.termination, self.termination);
        prop_assert_eq!(decoded.duration_ms, self.duration_ms);
        prop_assert_eq!(decoded.stdout, self.stdout());
        prop_assert_eq!(decoded.stderr, self.stderr());
        prop_assert_eq!(decoded.diagnostic, self.diagnostic.as_str());
        Ok(())
    }
}

#[derive(Clone, Copy, Debug)]
enum OutputStream {
    Stdout,
    Stderr,
}

impl OutputStream {
    fn name(self) -> &'static str {
        match self {
            Self::Stdout => "stdout",
            Self::Stderr => "stderr",
        }
    }
}

fn property_config() -> ProptestConfig {
    ProptestConfig {
        cases: PROPERTY_CASES,
        rng_seed: RngSeed::Fixed(PROPERTY_SEED),
        ..ProptestConfig::default()
    }
}

fn text_char_strategy() -> impl Strategy<Value = char> {
    prop_oneof![
        5 => proptest::char::range('a', 'z'),
        1 => Just('-'),
        1 => Just('界'),
        1 => Just('🧪'),
    ]
}

fn nonempty_text_strategy() -> impl Strategy<Value = String> {
    proptest::collection::vec(text_char_strategy(), 1..=MAX_GENERATED_TEXT_CHARS)
        .prop_map(|characters| characters.into_iter().collect())
}

fn text_strategy() -> impl Strategy<Value = String> {
    proptest::collection::vec(text_char_strategy(), 0..=MAX_GENERATED_TEXT_CHARS)
        .prop_map(|characters| characters.into_iter().collect())
}

fn request_strategy() -> impl Strategy<Value = OwnedRequest> {
    (
        prop_oneof![Just(1), Just(u32::MAX), 1..=u32::MAX],
        nonempty_text_strategy(),
        nonempty_text_strategy(),
        proptest::collection::vec(any::<u8>(), 0..=MAX_GENERATED_MANIFEST_BYTES),
    )
        .prop_map(
            |(timeout_ms, run_id, runtime_suffix, manifest_json)| OwnedRequest {
                timeout_ms,
                run_id,
                runtime_dir: format!("/{runtime_suffix}"),
                manifest_json,
            },
        )
}

fn arbitrary_or_valid_request_payload_strategy()
-> impl Strategy<Value = Result<Vec<u8>, ProtocolError>> {
    prop_oneof![
        3 => proptest::collection::vec(any::<u8>(), 0..=MAX_ARBITRARY_PAYLOAD_BYTES)
            .prop_map(Ok),
        1 => request_strategy().prop_map(|request| request.encode()),
    ]
}

fn termination_strategy() -> impl Strategy<Value = ExecTermination> {
    prop_oneof![
        any::<i32>().prop_map(|exit_code| ExecTermination::Exited { exit_code }),
        Just(ExecTermination::TimedOut),
        Just(ExecTermination::Cancelled),
        Just(ExecTermination::StartFailed),
        Just(ExecTermination::WaitFailed),
    ]
}

fn result_strategy() -> impl Strategy<Value = OwnedResult> {
    (
        termination_strategy(),
        any::<u32>(),
        proptest::collection::vec(any::<u8>(), 0..=MAX_GENERATED_OUTPUT_BYTES),
        any::<bool>(),
        proptest::collection::vec(any::<u8>(), 0..=MAX_GENERATED_OUTPUT_BYTES),
        any::<bool>(),
        text_strategy(),
    )
        .prop_map(
            |(
                termination,
                duration_ms,
                stdout,
                stdout_truncated,
                stderr,
                stderr_truncated,
                diagnostic,
            )| OwnedResult {
                termination,
                duration_ms,
                stdout,
                stdout_truncated,
                stderr,
                stderr_truncated,
                diagnostic,
            },
        )
}

fn with_byte(payload: &[u8], offset: usize, value: u8) -> Result<Vec<u8>, TestCaseError> {
    let mut mutation = payload.to_vec();
    let byte = mutation.get_mut(offset).ok_or_else(|| {
        TestCaseError::fail(format!(
            "failed to read mutation byte at {offset} of {} bytes",
            payload.len(),
        ))
    })?;
    *byte = value;
    Ok(mutation)
}

fn with_u16(payload: &[u8], offset: usize, value: u16) -> Result<Vec<u8>, TestCaseError> {
    let mut mutation = payload.to_vec();
    let end = offset
        .checked_add(2)
        .ok_or_else(|| TestCaseError::fail("u16 mutation offset overflow"))?;
    let field = mutation.get_mut(offset..end).ok_or_else(|| {
        TestCaseError::fail(format!(
            "failed to read u16 mutation at {offset} of {} bytes",
            payload.len(),
        ))
    })?;
    field.copy_from_slice(&value.to_be_bytes());
    Ok(mutation)
}

fn with_u32(payload: &[u8], offset: usize, value: u32) -> Result<Vec<u8>, TestCaseError> {
    let mut mutation = payload.to_vec();
    let end = offset
        .checked_add(4)
        .ok_or_else(|| TestCaseError::fail("u32 mutation offset overflow"))?;
    let field = mutation.get_mut(offset..end).ok_or_else(|| {
        TestCaseError::fail(format!(
            "failed to read u32 mutation at {offset} of {} bytes",
            payload.len(),
        ))
    })?;
    field.copy_from_slice(&value.to_be_bytes());
    Ok(mutation)
}

fn assert_strict_prefixes_rejected(payload: &[u8]) -> TestCaseResult {
    for prefix_len in 0..payload.len() {
        let prefix = payload.get(..prefix_len).ok_or_else(|| {
            TestCaseError::fail(format!(
                "failed to read strict prefix ending at {prefix_len} of {} bytes",
                payload.len(),
            ))
        })?;
        prop_assert!(
            decode_guest_storage_manifest_request(prefix).is_err(),
            "accepted strict prefix ending at {prefix_len} of {} bytes",
            payload.len(),
        );
    }
    Ok(())
}

fn with_selected_output(
    stream: OutputStream,
    selected: ExecCapturedOutput<'_>,
) -> (ExecCapturedOutput<'_>, ExecCapturedOutput<'_>) {
    let empty = ExecCapturedOutput::Captured {
        bytes: b"",
        truncated: false,
    };
    match stream {
        OutputStream::Stdout => (selected, empty),
        OutputStream::Stderr => (empty, selected),
    }
}

proptest! {
    #![proptest_config(property_config())]

    #[test]
    fn generated_requests_roundtrip_reject_prefixes_and_match_frames(
        request in request_strategy(),
        seq in any::<u32>(),
    ) {
        let payload = request.encode();
        prop_assert!(payload.is_ok(), "generated request failed to encode: {payload:?}");
        let payload = payload.unwrap();

        let decoded = decode_guest_storage_manifest_request(&payload);
        prop_assert!(decoded.is_ok(), "encoded request failed to decode: {decoded:?}");
        let decoded = decoded.unwrap();
        request.assert_decoded(&decoded)?;

        let reencoded = encode_guest_storage_manifest_request(
            decoded.timeout_ms,
            decoded.run_id,
            decoded.runtime_dir,
            decoded.manifest_json,
        );
        prop_assert!(reencoded.is_ok(), "decoded request failed to re-encode: {reencoded:?}");
        prop_assert_eq!(reencoded.unwrap(), payload.as_slice());

        assert_strict_prefixes_rejected(&payload)?;

        let expected_frame = encode(MSG_GUEST_STORAGE_MANIFEST, seq, &payload);
        prop_assert!(expected_frame.is_ok(), "generic request frame failed: {expected_frame:?}");
        let mut direct_frame = Vec::new();
        let direct_result = encode_guest_storage_manifest_request_frame_into(
            &mut direct_frame,
            seq,
            request.timeout_ms,
            &request.run_id,
            &request.runtime_dir,
            &request.manifest_json,
        );
        prop_assert!(direct_result.is_ok(), "direct request frame failed: {direct_result:?}");
        prop_assert_eq!(direct_frame, expected_frame.unwrap());
    }

    #[test]
    fn arbitrary_request_payloads_never_panic_and_reencode_canonically(
        payload_result in arbitrary_or_valid_request_payload_strategy(),
    ) {
        let payload = payload_result.map_err(|error| {
            TestCaseError::fail(format!("generated request failed to encode: {error}"))
        })?;
        if let Ok(decoded) = decode_guest_storage_manifest_request(&payload) {
            prop_assert!(decoded.timeout_ms > 0);
            prop_assert!(!decoded.run_id.is_empty());
            prop_assert!(decoded.run_id.len() <= GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES);
            prop_assert!(!decoded.run_id.as_bytes().contains(&0));
            prop_assert!(Path::new(decoded.runtime_dir).is_absolute());
            prop_assert!(decoded.runtime_dir.len() <= GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES);
            prop_assert!(!decoded.runtime_dir.as_bytes().contains(&0));
            prop_assert!(decoded.manifest_json.len() <= MAX_EXEC_STDIN_BYTES);

            let reencoded = encode_guest_storage_manifest_request(
                decoded.timeout_ms,
                decoded.run_id,
                decoded.runtime_dir,
                decoded.manifest_json,
            );
            prop_assert!(reencoded.is_ok(), "decoded request failed to re-encode: {reencoded:?}");
            prop_assert_eq!(reencoded.unwrap(), payload);
        }
    }

    #[test]
    fn generated_invalid_request_mutations_are_rejected(request in request_strategy()) {
        let payload = request.encode();
        prop_assert!(payload.is_ok(), "generated request failed to encode: {payload:?}");
        let payload = payload.unwrap();

        for (name, mutation) in request.invalid_mutations(&payload)? {
            prop_assert!(
                decode_guest_storage_manifest_request(&mutation).is_err(),
                "accepted {name} mutation: {mutation:?}",
            );
        }
    }

    #[test]
    fn generated_results_roundtrip_canonically_and_match_frames(
        result in result_strategy(),
        seq in any::<u32>(),
    ) {
        let payload = result.encode();
        prop_assert!(payload.is_ok(), "generated result failed to encode: {payload:?}");
        let payload = payload.unwrap();

        let decoded = decode_guest_storage_manifest_result(&payload).map(|value| value.result);
        prop_assert!(decoded.is_ok(), "encoded result failed to decode: {decoded:?}");
        let decoded = decoded.unwrap();
        result.assert_decoded(&decoded)?;

        let reencoded = encode_guest_storage_manifest_result(guest_control_proto::DecodedExecResult { termination: decoded.termination, duration_ms: decoded.duration_ms, stdout: decoded.stdout, stderr: decoded.stderr, diagnostic: decoded.diagnostic }, &[]);
        prop_assert!(reencoded.is_ok(), "decoded result failed to re-encode: {reencoded:?}");
        prop_assert_eq!(reencoded.unwrap(), payload.as_slice());

        let expected_frame = encode(MSG_GUEST_STORAGE_MANIFEST_RESULT, seq, &payload);
        prop_assert!(expected_frame.is_ok(), "generic result frame failed: {expected_frame:?}");
        let mut direct_frame = Vec::new();
        let direct_result = encode_guest_storage_manifest_result_frame_into(&mut direct_frame, seq, guest_control_proto::DecodedExecResult { termination: result.termination, duration_ms: result.duration_ms, stdout: result.stdout(), stderr: result.stderr(), diagnostic: &result.diagnostic }, &[]);
        prop_assert!(direct_result.is_ok(), "direct result frame failed: {direct_result:?}");
        prop_assert_eq!(direct_frame, expected_frame.unwrap());
    }
}

#[test]
fn request_enforces_context_and_size_boundaries() {
    assert!(encode_guest_storage_manifest_request(0, "run", "/run", b"{}").is_err());
    assert!(matches!(
        encode_guest_storage_manifest_request(1, "", "/run", b"{}"),
        Err(ProtocolError::InvalidPayload(
            "guest_storage_manifest run_id must not be empty"
        ))
    ));
    assert!(encode_guest_storage_manifest_request(1, "run\0id", "/run", b"{}").is_err());
    assert!(encode_guest_storage_manifest_request(1, "run", "", b"{}").is_err());
    assert!(encode_guest_storage_manifest_request(1, "run", "relative", b"{}").is_err());
    assert!(encode_guest_storage_manifest_request(1, "run", "/run\0directory", b"{}").is_err());

    let max_run_id = "r".repeat(GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES);
    let payload = encode_guest_storage_manifest_request(1, &max_run_id, "/run", b"{}").unwrap();
    assert_eq!(
        decode_guest_storage_manifest_request(&payload)
            .unwrap()
            .run_id,
        max_run_id,
    );
    let oversized_run_id = format!("{max_run_id}r");
    assert!(matches!(
        encode_guest_storage_manifest_request(1, &oversized_run_id, "/run", b"{}"),
        Err(ProtocolError::PayloadTooLarge("run_id", size))
            if size == GUEST_STORAGE_MANIFEST_MAX_RUN_ID_BYTES + 1
    ));

    let max_runtime_dir = format!(
        "/{}",
        "r".repeat(GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES - 1)
    );
    let payload = encode_guest_storage_manifest_request(1, "run", &max_runtime_dir, b"{}").unwrap();
    assert_eq!(
        decode_guest_storage_manifest_request(&payload)
            .unwrap()
            .runtime_dir,
        max_runtime_dir,
    );
    let oversized_runtime_dir = format!("{max_runtime_dir}r");
    assert!(matches!(
        encode_guest_storage_manifest_request(1, "run", &oversized_runtime_dir, b"{}"),
        Err(ProtocolError::PayloadTooLarge("runtime_dir", size))
            if size == GUEST_STORAGE_MANIFEST_MAX_RUNTIME_DIR_BYTES + 1
    ));

    let max_manifest = vec![0xA5; MAX_EXEC_STDIN_BYTES];
    let payload = encode_guest_storage_manifest_request(1, "run", "/run", &max_manifest).unwrap();
    assert_eq!(
        decode_guest_storage_manifest_request(&payload)
            .unwrap()
            .manifest_json,
        max_manifest,
    );
    let oversized_manifest = vec![0xA5; MAX_EXEC_STDIN_BYTES + 1];
    assert!(matches!(
        encode_guest_storage_manifest_request(1, "run", "/run", &oversized_manifest),
        Err(ProtocolError::PayloadTooLarge("manifest_json", size))
            if size == MAX_EXEC_STDIN_BYTES + 1
    ));
}

#[test]
fn result_enforces_capture_contract_for_each_stream() {
    for stream in [OutputStream::Stdout, OutputStream::Stderr] {
        let max_output = vec![0xA5; GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES];
        let selected = ExecCapturedOutput::Captured {
            bytes: &max_output,
            truncated: true,
        };
        let (stdout, stderr) = with_selected_output(stream, selected);
        let payload = encode_guest_storage_manifest_result(
            guest_control_proto::DecodedExecResult {
                termination: ExecTermination::Exited { exit_code: 7 },
                duration_ms: u32::MAX,
                stdout,
                stderr,
                diagnostic: "boundary",
            },
            &[],
        )
        .unwrap();
        let decoded = decode_guest_storage_manifest_result(&payload)
            .unwrap()
            .result;
        assert_eq!(decoded.stdout, stdout);
        assert_eq!(decoded.stderr, stderr);
        let expected_frame = encode(MSG_GUEST_STORAGE_MANIFEST_RESULT, 42, &payload).unwrap();
        let mut frame = b"stale frame bytes".to_vec();
        encode_guest_storage_manifest_result_frame_into(
            &mut frame,
            42,
            guest_control_proto::DecodedExecResult {
                termination: ExecTermination::Exited { exit_code: 7 },
                duration_ms: u32::MAX,
                stdout,
                stderr,
                diagnostic: "boundary",
            },
            &[],
        )
        .unwrap();
        assert_eq!(frame, expected_frame);

        let oversized_output = vec![0xA5; GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES + 1];
        let selected = ExecCapturedOutput::Captured {
            bytes: &oversized_output,
            truncated: false,
        };
        let (stdout, stderr) = with_selected_output(stream, selected);
        let encode_error = encode_guest_storage_manifest_result(
            guest_control_proto::DecodedExecResult {
                termination: ExecTermination::WaitFailed,
                duration_ms: 0,
                stdout,
                stderr,
                diagnostic: "",
            },
            &[],
        )
        .unwrap_err();
        assert!(matches!(
            encode_error,
            ProtocolError::PayloadTooLarge(field, size)
                if field == stream.name()
                    && size == GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES + 1
        ));
        let mut frame = b"stale frame bytes".to_vec();
        let frame_error = encode_guest_storage_manifest_result_frame_into(
            &mut frame,
            42,
            guest_control_proto::DecodedExecResult {
                termination: ExecTermination::WaitFailed,
                duration_ms: 0,
                stdout,
                stderr,
                diagnostic: "",
            },
            &[],
        )
        .unwrap_err();
        assert!(matches!(
            frame_error,
            ProtocolError::PayloadTooLarge(field, size)
                if field == stream.name()
                    && size == GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES + 1
        ));
        assert_eq!(frame, b"stale frame bytes");
        let generic_payload =
            encode_exec_result(ExecTermination::WaitFailed, 0, stdout, stderr, "").unwrap();
        let decode_error =
            decode_guest_storage_manifest_result(&[&[0, 0][..], &generic_payload].concat())
                .unwrap_err();
        assert!(matches!(
            decode_error,
            ProtocolError::PayloadTooLarge(field, size)
                if field == stream.name()
                    && size == GUEST_STORAGE_MANIFEST_OUTPUT_LIMIT_BYTES + 1
        ));

        let (stdout, stderr) = with_selected_output(stream, ExecCapturedOutput::Discarded);
        assert!(matches!(
            encode_guest_storage_manifest_result(
                guest_control_proto::DecodedExecResult {
                    termination: ExecTermination::Cancelled,
                    duration_ms: 0,
                    stdout,
                    stderr,
                    diagnostic: ""
                },
                &[]
            ),
            Err(ProtocolError::InvalidPayload(
                "guest_storage_manifest_result output must be captured"
            ))
        ));
        let mut frame = b"stale frame bytes".to_vec();
        assert!(matches!(
            encode_guest_storage_manifest_result_frame_into(
                &mut frame,
                42,
                guest_control_proto::DecodedExecResult {
                    termination: ExecTermination::Cancelled,
                    duration_ms: 0,
                    stdout,
                    stderr,
                    diagnostic: ""
                },
                &[]
            ),
            Err(ProtocolError::InvalidPayload(
                "guest_storage_manifest_result output must be captured"
            ))
        ));
        assert_eq!(frame, b"stale frame bytes");
        let generic_payload =
            encode_exec_result(ExecTermination::Cancelled, 0, stdout, stderr, "").unwrap();
        assert!(matches!(
            decode_guest_storage_manifest_result(&[&[0, 0][..], &generic_payload].concat()),
            Err(ProtocolError::InvalidPayload(
                "guest_storage_manifest_result output must be captured"
            ))
        ));
    }
}

#[test]
fn result_frame_enforces_diagnostic_boundary() {
    let stdout = ExecCapturedOutput::Captured {
        bytes: b"stdout",
        truncated: true,
    };
    let stderr = ExecCapturedOutput::Captured {
        bytes: b"stderr",
        truncated: false,
    };
    let max_diagnostic = "x".repeat(u16::MAX as usize);
    let payload = encode_guest_storage_manifest_result(
        guest_control_proto::DecodedExecResult {
            termination: ExecTermination::TimedOut,
            duration_ms: u32::MAX,
            stdout,
            stderr,
            diagnostic: &max_diagnostic,
        },
        &[],
    )
    .unwrap();
    let expected_frame = encode(MSG_GUEST_STORAGE_MANIFEST_RESULT, 42, &payload).unwrap();
    let mut frame = b"stale frame bytes".to_vec();
    encode_guest_storage_manifest_result_frame_into(
        &mut frame,
        42,
        guest_control_proto::DecodedExecResult {
            termination: ExecTermination::TimedOut,
            duration_ms: u32::MAX,
            stdout,
            stderr,
            diagnostic: &max_diagnostic,
        },
        &[],
    )
    .unwrap();
    assert_eq!(frame, expected_frame);

    let oversized_diagnostic = format!("{max_diagnostic}x");
    let mut frame = b"stale frame bytes".to_vec();
    let error = encode_guest_storage_manifest_result_frame_into(
        &mut frame,
        42,
        guest_control_proto::DecodedExecResult {
            termination: ExecTermination::TimedOut,
            duration_ms: u32::MAX,
            stdout,
            stderr,
            diagnostic: &oversized_diagnostic,
        },
        &[],
    )
    .unwrap_err();
    assert!(matches!(
        error,
        ProtocolError::PayloadTooLarge("diagnostic", size)
            if size == oversized_diagnostic.len()
    ));
    assert_eq!(frame, b"stale frame bytes");
}
