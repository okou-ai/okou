use runner_provider::AblySideMessageHandler;
use runner_rpc_proto::{
    Response,
    stream::{Frame, Reader, Writer},
};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    os::unix::fs::{PermissionsExt, symlink},
    path::Path,
    sync::atomic::Ordering,
    time::Duration,
};
use tokio::io::{AsyncWriteExt, DuplexStream};

use super::{
    harness::{CONNECTION, Harness, PASSWORD, Reply},
    wait_for,
};

async fn open(h: &Harness, method: &str, params: Value, remaining: u64) -> DuplexStream {
    let mut guest = h.open().await;
    let request = json!({"version":1,"method":format!("ssh.file.{method}"),"remaining_ms":remaining,"params":params}).to_string();
    guest.write_u32(request.len() as u32).await.unwrap();
    guest.write_all(request.as_bytes()).await.unwrap();
    guest
}

fn upload_params(path: &Path, size: usize, overwrite: bool) -> Value {
    json!({"sshConnectionId":CONNECTION,"remotePath":path,"size":size,"overwrite":overwrite})
}

async fn response(guest: impl tokio::io::AsyncRead + Unpin) -> (Value, Vec<u8>) {
    let mut data = Vec::new();
    // Keep ownership of each frame for callers that collect the complete response.
    let outcome = response_with_data(guest, |bytes| data.extend(bytes)).await;
    (outcome, data)
}

async fn response_with_data(
    guest: impl tokio::io::AsyncRead + Unpin,
    mut on_data: impl FnMut(Vec<u8>),
) -> Value {
    tokio::time::timeout(Duration::from_secs(30), async {
        let mut reader = Reader::responses(guest);
        let mut outcome = Value::Null;
        while let Some(frame) = reader.next().await.unwrap() {
            match frame {
                Frame::Data(bytes) => on_data(bytes),
                Frame::End => {}
                Frame::Control(Response::Result { data }) => {
                    outcome = serde_json::from_str(data.get()).unwrap()
                }
                Frame::Control(other) => outcome = serde_json::to_value(other).unwrap(),
            }
        }
        outcome
    })
    .await
    .unwrap()
}

#[tokio::test]
async fn direct_file_transfer_completes_without_a_subscription() {
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    upload_without_subscription(&h).await;
    h.shutdown().await;
}

#[tokio::test]
async fn active_binary_upload_and_followup_download_survive_vnc_only_invalidation() {
    use crate::{
        guest_rpc::Runtime,
        test_fixtures::http::{HttpClientConfig, http_client},
        vnc::VncRuntime,
    };
    use std::sync::Arc;
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let vnc = VncRuntime::official(
        http_client(HttpClientConfig {
            api_url: h.api.base_url(),
            vercel_bypass: None,
            client_session_id: "vnc-file-isolation".into(),
        }),
        super::harness::TOKEN,
        h.identity,
    )
    .unwrap()
    .unwrap();
    h.restart_with_vnc(Arc::clone(&vnc)).await;
    let runtime = Runtime::new(Some(Arc::clone(&h.runtime)), Some(vnc), None);
    let resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("binary-file");
    let data = b"independent SSH\0\xff\xfe";
    let guest = open(
        &h,
        "upload",
        upload_params(&path, data.len(), false),
        900_000,
    )
    .await;
    let (read, write) = tokio::io::split(guest);
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 1).await;
    for connection in [json!(CONNECTION), json!(uuid::Uuid::new_v4()), Value::Null] {
        assert!(runtime.handle(&ably_subscriber::Message {
            name: Some("vnc-authority-invalidated".into()),
            data: json!({"runId":h.run,"connectionId":connection}),
            id: None,
            client_id: None,
            timestamp: None,
        }));
    }
    assert!(!h.cancel.is_cancelled());
    let mut writer = Writer::input(write);
    writer.send(&Frame::Data(data.to_vec())).await.unwrap();
    writer.send(&Frame::End).await.unwrap();
    let (outcome, _) = response(read).await;
    assert_eq!(outcome["type"], "completed");
    assert_eq!(std::fs::read(&path).unwrap(), data);
    let (downloaded, received) = download(&h, &path).await;
    assert_eq!(downloaded["type"], "completed");
    assert_eq!(received, data);
    resolve.assert_calls_async(1).await;
    h.shutdown().await;
}

#[tokio::test]
async fn active_upload_outlives_the_common_rpc_setup_deadline() {
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let data = b"transfer after the setup deadline";
    let guest = open(
        &h,
        "upload",
        upload_params(&path, data.len(), false),
        900_000,
    )
    .await;
    let (read, write) = tokio::io::split(guest);
    // Remote staging proves setup finished before crossing its deadline.
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 1).await;
    tokio::time::pause();
    tokio::time::advance(Duration::from_secs(61)).await;
    tokio::time::resume();
    let mut writer = Writer::input(write);
    writer.send(&Frame::Data(data.to_vec())).await.unwrap();
    writer.send(&Frame::End).await.unwrap();
    let (outcome, _) = response(read).await;
    assert_eq!(outcome["type"], "completed");
    assert_eq!(outcome["sha256"], hex::encode(Sha256::digest(data)));
    assert_eq!(std::fs::read(&path).unwrap(), data);
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    h.shutdown().await;
}

pub(super) async fn upload_without_subscription(h: &Harness) {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let data = b"bytes without a notification subscription";
    let guest = open(
        h,
        "upload",
        upload_params(&path, data.len(), false),
        900_000,
    )
    .await;
    let (read, write) = tokio::io::split(guest);
    // Actual remote staging proves SFTP has started before sending the body.
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 1).await;
    let mut writer = Writer::input(write);
    writer.send(&Frame::Data(data.to_vec())).await.unwrap();
    writer.send(&Frame::End).await.unwrap();
    let (outcome, _) = response(read).await;
    assert_eq!(outcome["type"], "completed");
    assert_eq!(outcome["sha256"], hex::encode(Sha256::digest(data)));
    assert_eq!(std::fs::read(&path).unwrap(), data);
    // A new transfer is also authorized without notification readiness.
    let (outcome, received) = download(h, &path).await;
    assert_eq!(outcome["type"], "completed");
    assert_eq!(received, data);
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
}

pub(crate) async fn upload(h: &Harness, path: &Path, bytes: &[u8], overwrite: bool) -> Value {
    let guest = open(
        h,
        "upload",
        upload_params(path, bytes.len(), overwrite),
        900_000,
    )
    .await;
    let (read, write) = tokio::io::split(guest);
    let send = async {
        let mut writer = Writer::input(write);
        for chunk in bytes.chunks(32768) {
            if writer.send(&Frame::Data(chunk.to_vec())).await.is_err() {
                return;
            }
        }
        let _ = writer.send(&Frame::End).await;
    };
    let ((outcome, data), ()) = tokio::join!(response(read), send);
    assert!(data.is_empty());
    outcome
}

pub(crate) async fn download(h: &Harness, path: &Path) -> (Value, Vec<u8>) {
    let mut data = Vec::new();
    let outcome = download_with_data(h, path, |bytes| data.extend(bytes)).await;
    (outcome, data)
}

pub(super) async fn download_exact(h: &Harness, path: &Path, expected: &[u8]) -> Value {
    let mut offset = 0;
    let mut matched = true;
    let outcome = download_with_data(h, path, |chunk| {
        let end = offset + chunk.len();
        matched &= expected.get(offset..end) == Some(chunk.as_slice());
        offset = end;
    })
    .await;
    // Check the bytes after draining the terminal response and transport EOF.
    assert_eq!(offset, expected.len(), "downloaded byte count changed");
    assert!(matched, "downloaded bytes changed");
    outcome
}

async fn download_with_data(h: &Harness, path: &Path, on_data: impl FnMut(Vec<u8>)) -> Value {
    response_with_data(
        open(
            h,
            "download",
            json!({"sshConnectionId":CONNECTION,"remotePath":path}),
            900_000,
        )
        .await,
        on_data,
    )
    .await
}

pub(super) fn repeated_file_bytes<const PERIOD: usize>(size: usize) -> Vec<u8> {
    let period: [u8; PERIOD] = std::array::from_fn(|index| index as u8);
    let mut bytes = period.repeat(size.div_ceil(period.len()));
    bytes.truncate(size);
    bytes
}

fn assert_file_bytes(path: &Path, expected: &[u8]) {
    use std::io::Read;

    let mut file = std::fs::File::open(path).unwrap();
    let mut buffer = [0; 64 * 1024];
    for chunk in expected.chunks(buffer.len()) {
        let actual = &mut buffer[..chunk.len()];
        file.read_exact(actual).unwrap();
        assert_eq!(&*actual, chunk, "uploaded file bytes changed");
    }
    let eof = file.read_exact(&mut [0]).unwrap_err();
    assert_eq!(eof.kind(), std::io::ErrorKind::UnexpectedEof);
}

async fn roundtrip(mode: &'static str) {
    let mut h = Harness::new(Reply::Sftp(mode)).await;
    let mut credential = h.credential(true);
    credential.as_object_mut().unwrap().remove("privateKey");
    credential.as_object_mut().unwrap().remove("passphrase");
    credential["outcome"] = json!("resolved_password");
    credential["password"] = json!(PASSWORD);
    let _resolve = h.resolve(credential).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("literal $(touch nope); ☃ file");
    for size in [0, 258, 4 * 1024 * 1024 + 19] {
        let bytes = repeated_file_bytes::<256>(size);
        let outcome = upload(&h, &path, &bytes, size != 0).await;
        assert_eq!(outcome["type"], "completed", "{outcome}");
        assert_eq!(outcome["effects"], "completed");
        let expected_sha256 = hex::encode(Sha256::digest(&bytes));
        assert_eq!(outcome["sha256"], expected_sha256);
        assert!(outcome["residue"].is_null());
        assert_file_bytes(&path, &bytes);
        assert_eq!(
            std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let outcome = download_exact(&h, &path, &bytes).await;
        assert_eq!(outcome["type"], "completed", "{outcome}");
        assert_eq!(outcome["sha256"], expected_sha256);
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }
    wait_for(|| h.observed.reservations.load(Ordering::SeqCst) == 0).await;
    assert!(h.observed.commands.lock().unwrap().is_empty());
    h.shutdown().await;
}

#[tokio::test]
async fn binary_empty_and_large_files_roundtrip_with_password_and_opaque_handles() {
    roundtrip("normal").await;
}

#[tokio::test]
async fn sftp_upload_and_download_progress_with_withheld_out_of_order_replies() {
    let mut h = Harness::new(Reply::Sftp("reordered")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("pipelined");
    let bytes = repeated_file_bytes::<251>(4 * 32768);

    let outcome = tokio::time::timeout(Duration::from_secs(5), upload(&h, &path, &bytes, false))
        .await
        .expect("two writes must be sent before the first reply");
    assert_eq!(outcome["type"], "completed", "{outcome}");
    let expected_sha256 = hex::encode(Sha256::digest(&bytes));
    assert_eq!(outcome["sha256"], expected_sha256);
    assert_eq!(std::fs::read(&path).unwrap(), bytes);

    let outcome = tokio::time::timeout(Duration::from_secs(5), download_exact(&h, &path, &bytes))
        .await
        .expect("two reads must be sent before the first reply");
    assert_eq!(outcome["type"], "completed", "{outcome}");
    assert_eq!(outcome["sha256"], expected_sha256);
    h.shutdown().await;
}

#[tokio::test]
async fn sftp_short_reads_fill_missing_tails_without_reordering_output() {
    let h = Harness::new(Reply::Sftp("short-read")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("short-read");
    let bytes = repeated_file_bytes::<251>(2 * 32768 + 13);
    std::fs::write(&path, &bytes).unwrap();

    let outcome = download_exact(&h, &path, &bytes).await;
    assert_eq!(outcome["type"], "completed", "{outcome}");
    assert_eq!(outcome["sha256"], hex::encode(Sha256::digest(&bytes)));
}

#[tokio::test]
async fn sftp_failed_pipelined_write_does_not_publish_or_claim_later_acks() {
    let h = Harness::new(Reply::Sftp("write-denied")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("failed");
    let outcome = upload(&h, &path, &vec![42; 4 * 32768], false).await;
    assert_eq!(outcome["failure_reason"], "permission_denied", "{outcome}");
    assert_eq!(outcome["bytes"], 32768);
    assert_eq!(outcome["effects"], "not_started");
    assert!(outcome["residue"].is_null());
    assert!(!path.exists());
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
}

#[tokio::test]
async fn sftp_lost_or_unknown_write_reply_keeps_effects_and_residue_uncertain() {
    for (mode, reason, acknowledged) in [
        ("lost-write", "disconnected", 32768),
        ("mismatched-file", "protocol", 0),
    ] {
        let h = Harness::new(Reply::Sftp(mode)).await;
        let _resolve = h.resolve(h.credential(true)).await;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("unpublished");
        let outcome = upload(&h, &path, &vec![42; 2 * 32768], false).await;
        assert_eq!(outcome["failure_reason"], reason, "{mode}: {outcome}");
        assert_eq!(outcome["bytes"], acknowledged, "{mode}: {outcome}");
        assert_eq!(outcome["effects"], "not_started");
        assert!(Path::new(outcome["residue"].as_str().unwrap()).is_dir());
        assert!(!path.exists());
    }
}

#[tokio::test]
async fn sftp_cancellation_with_pending_writes_preserves_private_residue() {
    let mut h = Harness::new(Reply::Sftp("hold-write")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("cancelled");
    let guest = open(
        &h,
        "upload",
        upload_params(&path, 2 * 32768, false),
        900_000,
    )
    .await;
    let (read, write) = tokio::io::split(guest);
    let sender = tokio::spawn(async move {
        let mut writer = Writer::input(write);
        for _ in 0..2 {
            if writer.send(&Frame::Data(vec![7; 32768])).await.is_err() {
                return;
            }
        }
        let _ = writer.send(&Frame::End).await;
    });
    wait_for(|| {
        std::fs::read_dir(dir.path())
            .unwrap()
            .filter_map(Result::ok)
            .any(|entry| {
                std::fs::metadata(entry.path().join("data"))
                    .is_ok_and(|metadata| metadata.len() >= 32768)
            })
    })
    .await;
    h.cancel.cancel();
    let outcome = response(read).await.0;
    assert_eq!(outcome["failure_reason"], "cancelled", "{outcome}");
    assert_eq!(outcome["effects"], "not_started");
    assert!(Path::new(outcome["residue"].as_str().unwrap()).is_dir());
    assert!(!path.exists());
    sender.await.unwrap();
    h.shutdown().await;
}

#[tokio::test]
#[ignore = "explicit interoperability lane requires the OpenSSH sftp-server executable"]
async fn openssh_server_interoperability() {
    roundtrip("openssh").await;
}

#[tokio::test]
async fn no_clobber_symlinks_and_non_regular_paths_never_modify_destinations() {
    let h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("original");
    std::fs::write(&path, b"original").unwrap();
    let link = dir.path().join("link");
    symlink(&path, &link).unwrap();
    for (path, overwrite, reason) in [
        (&path, false, "destination_exists"),
        (&link, false, "not_regular_file"),
        (&link, true, "not_regular_file"),
    ] {
        let outcome = upload(&h, path, b"replacement", overwrite).await;
        assert_eq!(outcome["failure_reason"], reason, "{outcome}");
        assert_eq!(outcome["effects"], "not_started");
    }
    for path in [&link, &dir.path().to_path_buf()] {
        assert_eq!(
            download(&h, path).await.0["failure_reason"],
            "not_regular_file"
        );
    }
    assert_eq!(std::fs::read(&path).unwrap(), b"original");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 2);
}

#[tokio::test]
async fn native_stream_helper_preserves_early_file_rejection_during_upload() {
    let h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("original");
    std::fs::write(&path, b"keep").unwrap();
    let mut input = Vec::new();
    let request = runner_rpc_proto::parse_request(
        json!({"version":1,"method":"ssh.file.upload","params":upload_params(&path, 4 * 1024 * 1024, false)})
            .to_string()
            .as_bytes(),
    )
    .unwrap();
    runner_rpc_proto::write_request(&mut input, &request)
        .await
        .unwrap();
    let mut writer = Writer::input(&mut input);
    for _ in 0..128 {
        writer.send(&Frame::Data(vec![255; 32768])).await.unwrap();
    }
    writer.send(&Frame::End).await.unwrap();
    let mut output = Vec::new();
    assert!(
        runner_rpc_client::stream::run_with_io(input.as_slice(), &mut output, || async {
            Ok(h.open().await)
        })
        .await
        .unwrap()
    );
    let outcome = response(output.as_slice()).await.0;
    assert_eq!(outcome["failure_reason"], "destination_exists", "{outcome}");
    assert_eq!(outcome["effects"], "not_started");
    assert_eq!(std::fs::read(&path).unwrap(), b"keep");
    wait_for(|| h.observed.reservations.load(Ordering::SeqCst) == 0).await;
}

#[tokio::test]
async fn sftp_failures_are_typed_and_never_publish_partial_files() {
    for (mode, reason) in [
        ("unsupported", "unsupported_operation"),
        ("denied", "permission_denied"),
        ("oversized", "protocol"),
        ("mismatched", "protocol"),
    ] {
        let h = Harness::new(Reply::Sftp(mode)).await;
        let _resolve = h.resolve(h.credential(true)).await;
        let dir = tempfile::tempdir().unwrap();
        let outcome = upload(&h, &dir.path().join("file"), b"content canary", false).await;
        assert_eq!(outcome["failure_reason"], reason, "{mode}: {outcome}");
        assert!(!outcome.to_string().contains("diagnostic canary"));
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
    }
}

#[tokio::test]
async fn lost_acknowledgements_and_cleanup_failure_preserve_honest_effects_and_residue() {
    for (mode, overwrite, effects, completed, published, staged_file) in [
        ("lost-create", false, "not_started", false, false, false),
        ("lost-publish", false, "unknown", false, true, true),
        ("lost-publish", true, "unknown", false, true, false),
        ("cleanup-denied", false, "completed", true, true, true),
        ("cleanup-denied", true, "completed", true, true, false),
    ] {
        let h = Harness::new(Reply::Sftp(mode)).await;
        let _resolve = h.resolve(h.credential(true)).await;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("file");
        let outcome = upload(&h, &path, b"bytes", overwrite).await;
        assert_eq!(outcome["effects"], effects, "{mode}: {outcome}");
        assert_eq!(outcome["type"] == "completed", completed);
        assert_eq!(path.exists(), published);
        let residue = Path::new(outcome["residue"].as_str().unwrap());
        assert!(residue.is_dir());
        assert_eq!(residue.join("data").is_file(), staged_file);
        if published {
            assert_eq!(std::fs::read(path).unwrap(), b"bytes");
        }
    }
}

#[tokio::test]
async fn unacknowledged_sftp_open_and_close_never_publish_or_clear_uncertain_residue() {
    for (mode, reason, acknowledged, remaining) in [
        ("open-denied", "permission_denied", 0, None),
        ("lost-open", "disconnected", 0, Some(b"".as_slice())),
        ("lost-close", "disconnected", 5, Some(b"bytes".as_slice())),
        (
            "close-denied",
            "permission_denied",
            5,
            Some(b"bytes".as_slice()),
        ),
    ] {
        let mut h = Harness::new(Reply::Sftp(mode)).await;
        let _resolve = h.resolve(h.credential(true)).await;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("file");
        let sentinel = dir.path().join("unrelated");
        std::fs::write(&sentinel, b"keep").unwrap();

        let outcome = upload(&h, &path, b"bytes", false).await;
        assert_eq!(outcome["type"], "failed", "{mode}: {outcome}");
        assert_eq!(outcome["failure_reason"], reason, "{mode}: {outcome}");
        assert_eq!(outcome["effects"], "not_started");
        assert_eq!(outcome["bytes"], acknowledged);
        assert!(outcome["sha256"].is_null());
        assert!(!path.exists());
        assert_eq!(std::fs::read(&sentinel).unwrap(), b"keep");
        if let Some(bytes) = remaining {
            let residue = Path::new(outcome["residue"].as_str().unwrap());
            assert_eq!(residue.parent(), Some(dir.path()));
            assert_eq!(std::fs::read(residue.join("data")).unwrap(), bytes);
            assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 2);
        } else {
            assert!(outcome["residue"].is_null(), "{mode}: {outcome}");
            assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
        }
        h.shutdown().await;
        assert_eq!(h.observed.attempts.lock().unwrap().len(), 1);
    }
}

#[tokio::test]
async fn failed_sftp_cleanup_close_preserves_primary_failure_and_residue() {
    for mode in ["close-denied", "lost-close"] {
        let mut h = Harness::new(Reply::Sftp(mode)).await;
        let _resolve = h.resolve(h.credential(true)).await;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("file");
        let guest = open(&h, "upload", upload_params(&path, 6, false), 900_000).await;
        let (read, write) = tokio::io::split(guest);
        let mut writer = Writer::input(write);
        writer.send(&Frame::Data(b"bytes".to_vec())).await.unwrap();
        writer.send(&Frame::End).await.unwrap();

        let outcome = response(read).await.0;
        assert_eq!(outcome["type"], "failed", "{mode}: {outcome}");
        assert_eq!(outcome["failure_reason"], "source_changed");
        assert_eq!(outcome["effects"], "not_started");
        assert_eq!(outcome["bytes"], 5);
        assert!(outcome["sha256"].is_null());
        assert!(!path.exists());
        let residue = Path::new(outcome["residue"].as_str().unwrap());
        assert_eq!(std::fs::read(residue.join("data")).unwrap(), b"bytes");
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
        h.shutdown().await;
        assert_eq!(h.observed.attempts.lock().unwrap().len(), 1);
    }
}

#[tokio::test]
async fn missing_mutated_and_oversized_sources_fail_without_success() {
    let h = Harness::new(Reply::Sftp("mutate")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    assert_eq!(
        download(&h, &path).await.0["failure_reason"],
        "path_not_found"
    );
    std::fs::write(&path, b"data").unwrap();
    assert_eq!(
        download(&h, &path).await.0["failure_reason"],
        "source_changed"
    );
    std::fs::File::create(&path)
        .unwrap()
        .set_len(1_073_741_825)
        .unwrap();
    let outcome = download(&h, &path).await.0;
    assert_eq!(outcome["failure_reason"], "file_too_large");
    assert_eq!(outcome["actual_bytes"], 1_073_741_825_u64);
    assert_eq!(outcome["limits"]["max_file_bytes"], 1_073_741_824_u64);
}

#[tokio::test]
async fn transfer_capacity_and_invalidation_apply_without_subscription_readiness() {
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let first = open(&h, "upload", upload_params(&path, 5, false), 900_000).await;
    let second = open(&h, "upload", upload_params(&path, 5, false), 900_000).await;
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 2).await;
    assert_eq!(
        download(&h, &path).await.0["failure_reason"],
        "transfer_limit"
    );
    resolve.assert_calls_async(1).await;
    assert!(h.runtime.handle(&ably_subscriber::Message {
        name: Some("ssh-authority-invalidated".into()),
        data: json!({"runId":h.run,"connectionId":CONNECTION}),
        id: None,
        client_id: None,
        timestamp: None,
    }));
    for stream in [first, second] {
        let outcome = response(stream).await.0;
        assert_eq!(outcome["failure_reason"], "configuration_changed");
        assert_eq!(outcome["effects"], "not_started");
    }
    assert!(!path.exists());
    wait_for(|| h.observed.reservations.load(Ordering::SeqCst) == 0).await;
    h.shutdown().await;
}

#[tokio::test]
async fn size_and_request_validation_precede_credential_resolution() {
    let h = Harness::new(Reply::Sftp("normal")).await;
    let resolve = h.resolve(h.credential(true)).await;
    let outcome = response(
        open(
            &h,
            "upload",
            upload_params(Path::new("/unused"), 1_073_741_825, false),
            900_000,
        )
        .await,
    )
    .await
    .0;
    assert_eq!(outcome["failure_reason"], "file_too_large");
    for path in ["", "/", "/file/", "/file/..", "a\0b"] {
        let outcome = download(&h, Path::new(path)).await.0;
        assert_eq!(outcome["code"], "invalid_request");
    }
    resolve.assert_calls_async(0).await;
}

#[tokio::test]
async fn incomplete_and_expired_uploads_clean_only_owned_staging_and_never_publish() {
    let h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let sentinel = dir.path().join("unrelated");
    std::fs::write(&sentinel, b"keep").unwrap();
    const EXPIRING_UPLOAD_MS: u64 = 4_000;
    for expired in [false, true] {
        let started = tokio::time::Instant::now();
        let guest = open(
            &h,
            "upload",
            upload_params(&path, 5, false),
            if expired { EXPIRING_UPLOAD_MS } else { 900_000 },
        )
        .await;
        let (read, write) = tokio::io::split(guest);
        let mut writer = Writer::input(write);
        writer.send(&Frame::Data(b"few".to_vec())).await.unwrap();
        if expired {
            // Observe the real SFTP write before advancing the transfer work timer.
            wait_for(|| {
                std::fs::read_dir(dir.path()).unwrap().any(|entry| {
                    std::fs::read(entry.unwrap().path().join("data"))
                        .is_ok_and(|bytes| bytes == b"few")
                })
            })
            .await;
            let work_budget = Duration::from_millis(EXPIRING_UPLOAD_MS) - Duration::from_secs(2);
            raw_http_test_support::clock::advance_timer_phase(
                work_budget.saturating_sub(started.elapsed()),
            )
            .await;
        } else {
            writer.send(&Frame::End).await.unwrap();
        }
        let outcome = response(read).await.0;
        assert_eq!(
            outcome["failure_reason"],
            if expired {
                "timed_out"
            } else {
                "source_changed"
            },
            "{outcome}"
        );
        assert_eq!(outcome["effects"], "not_started");
        assert!(outcome["residue"].is_null(), "{outcome}");
        assert!(!path.exists());
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
        assert_eq!(std::fs::read(&sentinel).unwrap(), b"keep");
    }
}

#[tokio::test]
async fn subsystem_refusal_records_authenticated_connection_not_a_connectivity_warning() {
    let mut h = Harness::new(Reply::Reject).await;
    let dispatcher = h.take_dispatcher();
    let _resolve = h.resolve(h.credential(true)).await;
    let observed = h
        .api
        .mock_async(|when, then| {
            when.method("POST")
                .path(format!("/api/runners/runs/{}/ssh/observations", h.run))
                .json_body_includes(
                    json!({"expectedGeneration":7,"failureReason":null}).to_string(),
                );
            then.status(200).json_body(json!({"outcome":"recorded"}));
        })
        .await;
    assert_eq!(
        download(&h, Path::new("/unused")).await.0["failure_reason"],
        "subsystem_unavailable"
    );
    dispatcher.shutdown().await.unwrap();
    observed.assert_calls_async(1).await;
    assert!(h.observed.commands.lock().unwrap().is_empty());
}

#[tokio::test(flavor = "current_thread")]
async fn rpc_owner_drop_reports_cancellation_when_authority_is_also_invalidated() {
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let guest = open(&h, "upload", upload_params(&path, 5, false), 900_000).await;
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 1).await;

    // The public RPC owner synchronously cancels the Run and closes its SSH
    // authority. On this current-thread executor, both are ready before the
    // active transfer can resume; no private token or cache mutation is needed.
    drop(h.take_dispatcher());

    let outcome = response(guest).await.0;
    assert_eq!(outcome["type"], "failed", "{outcome}");
    assert_eq!(outcome["failure_reason"], "cancelled", "{outcome}");
    assert_eq!(outcome["effects"], "not_started");
    assert_eq!(outcome["bytes"], 0);
    assert!(outcome["sha256"].is_null());
    let residue = Path::new(outcome["residue"].as_str().unwrap());
    assert!(residue.is_dir());
    assert_eq!(
        std::fs::metadata(residue).unwrap().permissions().mode() & 0o777,
        0o700
    );
    assert!(!path.exists());
    wait_for(|| h.observed.reservations.load(Ordering::SeqCst) == 0).await;
    wait_for(|| h.observed.closed.load(Ordering::SeqCst) == 1).await;
    assert_eq!(h.observed.attempts.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn run_cancellation_releases_the_reservation_and_does_not_reconnect_for_cleanup() {
    let mut h = Harness::new(Reply::Sftp("normal")).await;
    let _resolve = h.resolve(h.credential(true)).await;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let guest = open(&h, "upload", upload_params(&path, 5, false), 900_000).await;
    wait_for(|| std::fs::read_dir(dir.path()).unwrap().count() == 1).await;
    h.cancel.cancel();
    let outcome = response(guest).await.0;
    assert_eq!(outcome["failure_reason"], "cancelled");
    assert_eq!(outcome["effects"], "not_started");
    assert!(outcome["residue"].is_string());
    assert!(!path.exists());
    wait_for(|| h.observed.reservations.load(Ordering::SeqCst) == 0).await;
    h.shutdown().await;
    assert_eq!(h.observed.attempts.lock().unwrap().len(), 1);
}
