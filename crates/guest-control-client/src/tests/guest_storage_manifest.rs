use std::io;
use std::sync::Arc;
use std::time::Duration;

use guest_contracts::storage_files::{self, StorageFile};
use guest_control_proto::{
    ExecCapturedOutput, ExecTermination, FileWriteStage, FileWriteStatus, MSG_ERROR,
    MSG_FILE_WRITE_STATUS, MSG_FILE_WRITE_STATUS_RESULT, MSG_GUEST_STORAGE_MANIFEST,
    MSG_GUEST_STORAGE_MANIFEST_CONCURRENT, MSG_GUEST_STORAGE_MANIFEST_NEXT,
    MSG_GUEST_STORAGE_MANIFEST_RESULT,
};
use nix::sys::socket::{setsockopt, sockopt};
use sandbox::{StorageManifestPayload, StorageManifestRequestTiming};
use tokio::io::AsyncReadExt;
use tokio::sync::oneshot;

use crate::operation_tracker::NormalOperationReadiness;
use crate::tests::support::{
    MockGuest, host_from_stream, make_pair, normal_operation_readiness, pending_request_count,
    wait_for_pending_request_count,
};
use crate::{GuestControlClient, GuestStorageManifestPipelineRequest};

const LARGE_STORAGE_REQUEST_TIMEOUT: Duration = Duration::from_secs(5);

fn large_storage_files() -> Vec<StorageFile> {
    (0..16)
        .map(|index| StorageFile {
            path: format!("file-{index}"),
            content: vec![index; storage_files::MAX_FILE_BYTES],
            mode: 0o644,
            mtime: 1,
        })
        .collect()
}

fn large_vectored_storage_input(files: &[StorageFile]) -> storage_files::VectoredStorageInput<'_> {
    storage_files::encode_vectored_input(
        br#"{"storageMounts":[{"mountPath":"/home/user/data","archiveUrl":null}]}"#,
        &[("/home/user/data", files)],
    )
    .unwrap()
}

async fn setup_storage_pair_with_backpressure() -> (GuestControlClient, MockGuest) {
    let (host, guest) = make_pair();
    setsockopt(&host, sockopt::SndBuf, &4096usize).unwrap();
    let host = tokio::spawn(host_from_stream(host));
    let mut guest = MockGuest::new(guest);
    guest.complete_handshake().await;
    (host.await.unwrap().unwrap(), guest)
}

fn success_payload() -> Vec<u8> {
    guest_control_proto::encode_guest_storage_manifest_result(
        guest_control_proto::DecodedExecResult {
            termination: ExecTermination::Exited { exit_code: 0 },
            duration_ms: 17,
            stdout: ExecCapturedOutput::Captured {
                bytes: b"out",
                truncated: false,
            },
            stderr: ExecCapturedOutput::Captured {
                bytes: b"err",
                truncated: true,
            },
            diagnostic: "",
        },
        &[],
    )
    .unwrap()
}

#[tokio::test]
async fn storage_timing_retains_only_observed_phases_when_input_validation_fails() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();
    let mut timing = StorageManifestRequestTiming {
        host: sandbox::RequestTiming {
            frame_write: Some(Duration::from_secs(9)),
            response_wait: Some(Duration::from_secs(9)),
            result_decode: Some(Duration::from_secs(9)),
            ..sandbox::RequestTiming::default()
        },
        ..StorageManifestRequestTiming::default()
    };
    let error = host
        .guest_storage_manifest_with_timing(
            StorageManifestPayload::Json(b"{}"),
            "",
            "/run",
            1,
            Duration::from_secs(1),
            &mut timing,
        )
        .await
        .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::InvalidInput);
    assert!(timing.host.setup.is_some());
    assert!(timing.host.frame_builder_wait.is_some());
    assert!(timing.host.frame_encode.is_some());
    assert!(timing.host.writer_wait.is_none());
    assert!(timing.host.frame_write.is_none());
    assert!(timing.host.response_wait.is_none());
    assert!(timing.host.result_decode.is_none());
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_timing_observes_frame_builder_contention_with_the_original_request() {
    use std::future::Future;
    use std::task::{Context, Poll, Waker};

    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                request.seq,
                &success_payload(),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();
    let gate = host.shared.frame_builder.lock().await;
    let mut timing = StorageManifestRequestTiming::default();
    {
        // Complete real handshake I/O before pausing only this blocked phase.
        tokio::time::pause();
        let request = host.guest_storage_manifest_with_timing(
            StorageManifestPayload::Json(b"{}"),
            "run",
            "/run",
            1,
            Duration::from_secs(1),
            &mut timing,
        );
        tokio::pin!(request);
        assert!(matches!(
            request
                .as_mut()
                .poll(&mut Context::from_waker(Waker::noop())),
            Poll::Pending
        ));
        tokio::time::advance(Duration::from_millis(25)).await;
        tokio::time::resume();
        drop(gate);
        let result = request.await.unwrap();
        assert_eq!(result.stdout, b"out");
    }
    assert!(timing.host.frame_builder_wait.unwrap() >= Duration::from_millis(25));
    assert!(timing.host.frame_write.is_some());
    assert!(timing.host.result_decode.is_some());
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn guest_storage_manifest_sends_request_and_decodes_result() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let decoded =
            guest_control_proto::decode_guest_storage_manifest_request(&request.payload).unwrap();
        assert_eq!(decoded.timeout_ms, 300_000);
        assert_eq!(decoded.run_id, "run-1");
        assert_eq!(decoded.runtime_dir, "/run/vm0/runs/run-1");
        assert_eq!(decoded.manifest_json, b"{}");
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                request.seq,
                &success_payload(),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let mut timing = StorageManifestRequestTiming::default();
    let result = host
        .guest_storage_manifest_with_timing(
            StorageManifestPayload::Json(b"{}"),
            "run-1",
            "/run/vm0/runs/run-1",
            300_000,
            Duration::from_secs(1),
            &mut timing,
        )
        .await
        .unwrap();

    assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(result.duration_ms, 17);
    assert_eq!(result.stdout, b"out");
    assert_eq!(result.stderr, b"err");
    assert!(!result.stdout_truncated);
    assert!(result.stderr_truncated);
    assert!(result.resources.is_none());
    assert!(timing.host.setup.is_some());
    assert!(timing.host.frame_builder_wait.is_some());
    assert!(timing.host.frame_encode.is_some());
    assert!(timing.host.writer_wait.is_some());
    assert!(timing.host.frame_write.is_some());
    assert!(timing.host.response_wait.is_some());
    assert!(timing.host.result_decode.is_some());
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn large_storage_payload_finishes_before_a_queued_control_frame() {
    use std::future::{Future, poll_fn};
    use std::task::Poll;

    let (host, mut guest) = setup_storage_pair_with_backpressure().await;
    let files = large_storage_files();
    let vectored = large_vectored_storage_input(&files);
    let expected = vectored.to_vec();
    let status = FileWriteStatus {
        sequence: 0,
        stage: FileWriteStage::Idle,
    };
    let peer = async {
        let message = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let request =
            guest_control_proto::decode_guest_storage_manifest_request(&message.payload).unwrap();
        assert_eq!(request.run_id, "run");
        assert_eq!(request.runtime_dir, "/run");
        assert_eq!(request.timeout_ms, 100);
        assert!(
            request.manifest_json == expected,
            "changed large storage input"
        );
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                message.seq,
                &success_payload(),
            )
            .await;
        let control = guest.expect_message(MSG_FILE_WRITE_STATUS).await;
        guest
            .send_response(
                MSG_FILE_WRITE_STATUS_RESULT,
                control.seq,
                &status.encode_payload(),
            )
            .await;
    };

    let writer = host.shared.writer.lock().await;
    let storage = host.guest_storage_manifest(
        StorageManifestPayload::Binary(&vectored),
        "run",
        "/run",
        100,
        LARGE_STORAGE_REQUEST_TIMEOUT,
    );
    let control = host.file_write_status(LARGE_STORAGE_REQUEST_TIMEOUT);
    tokio::pin!(storage, control);
    // Queue the control query behind storage before any bytes are sent. If
    // storage unlocks after its prefix, the queued query can cut into the frame.
    poll_fn(|cx| {
        assert!(storage.as_mut().poll(cx).is_pending());
        assert!(control.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    drop(writer);
    let (storage, control, ()) = tokio::join!(storage, control, peer);
    assert_eq!(
        storage.unwrap().termination,
        ExecTermination::Exited { exit_code: 0 }
    );
    assert_eq!(control.unwrap(), status);
}

#[tokio::test]
async fn vectored_storage_payload_exceeding_iov_max_streams_completely_under_backpressure() {
    let (host, mut guest) = setup_storage_pair_with_backpressure().await;
    let files: Vec<_> = (0..1500)
        .map(|index| StorageFile {
            path: format!("nested/file-{index:04}.txt"),
            content: vec![(index % 251) as u8; 1024],
            mode: 0o644,
            mtime: index as u64,
        })
        .collect();
    let vectored = storage_files::encode_vectored_input(
        br#"{"storageMounts":[{"mountPath":"/home/user/many","archiveUrl":null}]}"#,
        &[("/home/user/many", &files)],
    )
    .unwrap();
    assert!(
        vectored.slices().len() > 2048,
        "expected > 2048 slices to exercise IOV_MAX chunking, got {}",
        vectored.slices().len()
    );
    let expected = vectored.to_vec();

    let peer = async {
        let message = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let request =
            guest_control_proto::decode_guest_storage_manifest_request(&message.payload).unwrap();
        assert_eq!(request.run_id, "run-iov");
        assert_eq!(request.runtime_dir, "/run");
        assert_eq!(request.timeout_ms, 100);
        assert!(
            request.manifest_json == expected,
            "high-slice-count vectored storage input corrupted across IOV_MAX boundary"
        );
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                message.seq,
                &success_payload(),
            )
            .await;
    };

    let mut timing = StorageManifestRequestTiming::default();
    let (result, ()) = tokio::join!(
        host.guest_storage_manifest_with_timing(
            StorageManifestPayload::Binary(&vectored),
            "run-iov",
            "/run",
            100,
            LARGE_STORAGE_REQUEST_TIMEOUT,
            &mut timing,
        ),
        peer
    );
    assert_eq!(
        result.unwrap().termination,
        ExecTermination::Exited { exit_code: 0 }
    );
    assert!(timing.host.setup.is_some());
    assert!(timing.host.frame_builder_wait.is_some());
    assert!(timing.host.frame_encode.is_some());
    assert!(timing.host.writer_wait.is_some());
    assert!(timing.host.frame_write.is_some());
    assert!(timing.host.response_wait.is_some());
    assert!(timing.host.result_decode.is_some());
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
}

#[tokio::test]
async fn cancelling_during_a_large_storage_payload_closes_the_connection() {
    let (host, mut guest) = setup_storage_pair_with_backpressure().await;
    let files = large_storage_files();
    let vectored = large_vectored_storage_input(&files);
    let expected = vectored.to_vec();
    let prefix_len = guest_control_proto::encode_guest_storage_manifest_request_frame_parts(
        1, 100, "run", "/run", &vectored,
    )
    .unwrap()
    .slices()
    .next()
    .unwrap()
    .len();
    let mut received = vec![0; prefix_len + storage_files::INPUT_MAGIC.len()];
    let mut request = Box::pin(host.guest_storage_manifest(
        StorageManifestPayload::Binary(&vectored),
        "run",
        "/run",
        100,
        LARGE_STORAGE_REQUEST_TIMEOUT,
    ));
    tokio::select! {
        result = request.as_mut() => panic!("request completed before the peer could drain it: {result:?}"),
        result = tokio::time::timeout(LARGE_STORAGE_REQUEST_TIMEOUT, guest.stream_mut().read_exact(&mut received)) => {
            result.expect("peer did not observe the start of the payload").unwrap();
        }
    }
    assert_eq!(&received[prefix_len..], storage_files::INPUT_MAGIC);
    drop(request);

    tokio::time::timeout(
        LARGE_STORAGE_REQUEST_TIMEOUT,
        guest.stream_mut().read_to_end(&mut received),
    )
    .await
    .expect("peer did not observe connection closure")
    .unwrap();
    assert!(received.len() < prefix_len + expected.len());
    assert!(expected.starts_with(&received[prefix_len..]));
    let error = host
        .file_write_status(LARGE_STORAGE_REQUEST_TIMEOUT)
        .await
        .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::ConnectionReset);
}

#[tokio::test]
async fn storage_resources_are_bound_to_the_request_without_changing_core_results() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        for case in 0..7 {
            let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let mut resource = serde_json::json!({
                "run_id": "8d7a07c8-15b2-446f-9f47-36d32028baa6",
                "request_seq": request.seq,
                "group": format!("exec-7-{}-1", request.seq),
                "cleanup_mode": "Graceful",
                "containment_wall_us": 1000,
                "collection_us": 170,
                "storage_resource_available": case != 5,
                "cpu_usage_usec": 0,
                "unknown_peer_field": "never logged"
            });
            match case {
                1 => resource["run_id"] = serde_json::json!("ffffffff-ffff-ffff-ffff-ffffffffffff"),
                2 => resource["request_seq"] = serde_json::json!(request.seq + 1),
                3 => resource["group"] = serde_json::json!("secret-group\nforged"),
                4 => resource["cpu_usage_usec"] = serde_json::json!(-1),
                _ => {}
            }
            let resources = if case == 6 {
                vec![0xff]
            } else {
                serde_json::to_vec(&resource).unwrap()
            };
            let original = success_payload();
            let result = guest_control_proto::decode_guest_storage_manifest_result(&original)
                .unwrap()
                .result;
            let payload =
                guest_control_proto::encode_guest_storage_manifest_result(result, &resources)
                    .unwrap();
            guest
                .send_response(MSG_GUEST_STORAGE_MANIFEST_RESULT, request.seq, &payload)
                .await;
        }
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();
    for case in 0..7 {
        let result = host
            .guest_storage_manifest(
                StorageManifestPayload::Json(b"{}"),
                "8d7a07c8-15b2-446f-9f47-36d32028baa6",
                "/run",
                1000,
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(result.stdout, b"out");
        assert_eq!(result.stderr, b"err");
        assert!(result.stderr_truncated);
        assert!(result.diagnostic.is_empty());
        if case == 0 {
            let resources = result.resources.unwrap();
            assert_eq!(resources.cpu_usage_usec, Some(0));
            assert_eq!(resources.memory_peak_bytes, None);
            assert!(
                !serde_json::to_string(&resources)
                    .unwrap()
                    .contains("never logged")
            );
        } else {
            assert!(result.resources.is_none());
        }
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
    }
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_terminal_timing_and_resources_are_independently_optional() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        for case in 0..8 {
            let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let mut metadata = serde_json::json!({
                "run_id": "8d7a07c8-15b2-446f-9f47-36d32028baa6",
                "request_seq": request.seq,
                "group": format!("exec-7-{}-1", request.seq),
                "cleanup_mode": "Graceful",
                "containment_wall_us": 1000,
                "collection_us": 0,
                "cpu_usage_usec": 0,
                "storage_resource_available": true,
                "storage_control_timing": {
                    "request_ownership_us": 0,
                    "worker_wait_us": 7,
                    "response_prepare_us": 11
                }
            });
            match case {
                1 => {
                    metadata
                        .as_object_mut()
                        .unwrap()
                        .remove("storage_control_timing");
                }
                2 => metadata["storage_control_timing"]["worker_wait_us"] = serde_json::json!(-1),
                3 => {
                    metadata["storage_control_timing"] = serde_json::json!({ "worker_wait_us": 0 })
                }
                4 => {
                    metadata = serde_json::json!({
                        "storage_resource_available": false,
                        "storage_control_timing": {
                            "request_ownership_us": 0, "worker_wait_us": 7, "response_prepare_us": 11
                        }
                    })
                }
                5 => metadata["request_seq"] = serde_json::json!(request.seq + 1),
                _ => {}
            }
            let bytes = match case {
                6 => vec![0xff],
                7 => Vec::new(),
                _ => serde_json::to_vec(&metadata).unwrap(),
            };
            let original = success_payload();
            let mut result = guest_control_proto::decode_guest_storage_manifest_result(&original)
                .unwrap()
                .result;
            if case == 4 {
                result.termination = ExecTermination::StartFailed;
            }
            let payload =
                guest_control_proto::encode_guest_storage_manifest_result(result, &bytes).unwrap();
            guest
                .send_response(MSG_GUEST_STORAGE_MANIFEST_RESULT, request.seq, &payload)
                .await;
        }
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();
    let mut timing = StorageManifestRequestTiming::default();
    for case in 0..8 {
        let result = host
            .guest_storage_manifest_with_timing(
                StorageManifestPayload::Json(b"{}"),
                "8d7a07c8-15b2-446f-9f47-36d32028baa6",
                "/run",
                1000,
                Duration::from_secs(5),
                &mut timing,
            )
            .await
            .unwrap();
        assert_eq!(result.stdout, b"out");
        assert_eq!(result.duration_ms, 17);
        assert_eq!(
            result.termination,
            if case == 4 {
                ExecTermination::StartFailed
            } else {
                ExecTermination::Exited { exit_code: 0 }
            }
        );
        assert_eq!(result.resources.is_some(), case < 4);
        if case < 4 {
            assert_eq!(timing.resources.cpu_usage_us, Some(0));
            assert_eq!(timing.resources.collection_us, Some(0));
        } else {
            assert_eq!(
                timing.resources,
                sandbox::StorageManifestResources::default()
            );
        }
        match case {
            0 | 4 | 5 => {
                assert_eq!(timing.guest.request_ownership_us, Some(0));
                assert_eq!(timing.guest.worker_wait_us, Some(7));
                assert_eq!(timing.guest.response_prepare_us, Some(11));
            }
            3 => {
                assert_eq!(timing.guest.request_ownership_us, None);
                assert_eq!(timing.guest.worker_wait_us, Some(0));
                assert_eq!(timing.guest.response_prepare_us, None);
            }
            _ => assert_eq!(timing.guest, sandbox::StorageManifestGuestTiming::default()),
        }
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
    }
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn guest_storage_manifest_surfaces_guest_error_and_completes_operation() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        guest
            .send_error_response(request.seq, "guest operations are quiescing")
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let error = host
        .guest_storage_manifest(
            StorageManifestPayload::Json(b"{}"),
            "run",
            "/run",
            1,
            Duration::from_secs(1),
        )
        .await
        .unwrap_err();

    assert!(error.to_string().contains("guest operations are quiescing"));
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn guest_storage_manifest_rejects_malformed_terminal_payload_after_completion() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        guest
            .send_response(MSG_GUEST_STORAGE_MANIFEST_RESULT, request.seq, &[0xFF])
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let error = host
        .guest_storage_manifest(
            StorageManifestPayload::Json(b"{}"),
            "run",
            "/run",
            1,
            Duration::from_secs(1),
        )
        .await
        .unwrap_err();

    assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn guest_storage_manifest_timeout_abandons_connection_and_ignores_late_result() {
    let (host_stream, guest_stream) = make_pair();
    let (request_tx, request_rx) = oneshot::channel();
    let (late_tx, late_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        request_tx.send(request.seq).unwrap();
        late_rx.await.unwrap();
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                request.seq,
                &success_payload(),
            )
            .await;
        tokio::task::yield_now().await;
    });
    let host = Arc::new(host_from_stream(host_stream).await.unwrap());
    let request_host = Arc::clone(&host);
    let request = tokio::spawn(async move {
        let mut timing = StorageManifestRequestTiming {
            host: sandbox::RequestTiming {
                result_decode: Some(Duration::from_secs(9)),
                ..sandbox::RequestTiming::default()
            },
            ..StorageManifestRequestTiming::default()
        };
        let result = request_host
            .guest_storage_manifest_with_timing(
                StorageManifestPayload::Json(b"{}"),
                "run",
                "/run",
                1,
                Duration::from_millis(20),
                &mut timing,
            )
            .await;
        (result, timing)
    });
    request_rx.await.unwrap();

    let (result, timing) = request.await.unwrap();
    let error = result.unwrap_err();

    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert!(timing.host.frame_write.is_some());
    assert!(timing.host.response_wait.is_some());
    assert!(timing.host.result_decode.is_none());
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::NotParkable
    );
    late_tx.send(()).unwrap();
    guest.await.unwrap();
    assert_eq!(pending_request_count(&host), 0);
}

#[tokio::test]
async fn dropping_guest_storage_manifest_after_write_abandons_connection_for_parking() {
    let (host_stream, guest_stream) = make_pair();
    let (request_tx, request_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let _request = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        request_tx.send(()).unwrap();
        release_rx.await.unwrap();
    });
    let host = Arc::new(host_from_stream(host_stream).await.unwrap());
    let request_host = Arc::clone(&host);
    let request = tokio::spawn(async move {
        let mut timing = StorageManifestRequestTiming::default();
        request_host
            .guest_storage_manifest_with_timing(
                StorageManifestPayload::Json(b"{}"),
                "run",
                "/run",
                1,
                Duration::from_secs(1),
                &mut timing,
            )
            .await
    });
    request_rx.await.unwrap();

    request.abort();
    assert!(request.await.unwrap_err().is_cancelled());
    tokio::task::yield_now().await;

    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::NotParkable
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

fn exit_payload(exit_code: i32, stdout: &[u8]) -> Vec<u8> {
    guest_control_proto::encode_guest_storage_manifest_result(
        guest_control_proto::DecodedExecResult {
            termination: ExecTermination::Exited { exit_code },
            duration_ms: 5,
            stdout: ExecCapturedOutput::Captured {
                bytes: stdout,
                truncated: false,
            },
            stderr: ExecCapturedOutput::Captured {
                bytes: b"",
                truncated: false,
            },
            diagnostic: "",
        },
        &[],
    )
    .unwrap()
}

#[tokio::test]
async fn storage_manifest_pipeline_writes_next_before_predecessor_completes_and_records_timing() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let files = [StorageFile {
        path: "a.txt".into(),
        content: b"pipelined-binary".to_vec(),
        mode: 0o644,
        mtime: 1,
    }];
    let vectored =
        storage_files::encode_vectored_input(br#"{"storageMounts":[]}"#, &[("/m", &files)])
            .unwrap();
    let expected_binary = vectored.to_vec();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;

        // Read BOTH batch 0 (0x18) AND batch 1 (0x2A) BEFORE replying to batch 0,
        // proving host overlapped batch 1's write with batch 0's response wait.
        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let dec0 =
            guest_control_proto::decode_guest_storage_manifest_request(&req0.payload).unwrap();
        assert_eq!(dec0.run_id, "run-0");
        assert_eq!(dec0.manifest_json, b"{\"b\":0}");

        let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        let dec1 =
            guest_control_proto::decode_guest_storage_manifest_next_request(&req1.payload).unwrap();
        assert_eq!(dec1.after_seq, req0.seq);
        assert_eq!(dec1.request.run_id, "run-1");
        assert_eq!(dec1.request.manifest_json, expected_binary);

        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"out-0"),
            )
            .await;

        // Read batch 2 (0x2A with after_seq = req1.seq) BEFORE replying to batch 1.
        let req2 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        let dec2 =
            guest_control_proto::decode_guest_storage_manifest_next_request(&req2.payload).unwrap();
        assert_eq!(dec2.after_seq, req1.seq);
        assert_eq!(dec2.request.run_id, "run-2");
        assert_eq!(dec2.request.manifest_json, b"{\"b\":2}");

        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req1.seq,
                &exit_payload(0, b"out-1"),
            )
            .await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req2.seq,
                &exit_payload(0, b"out-2"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":0}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Binary(&vectored),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":2}"),
            run_id: "run-2",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let outcomes = host
        .guest_storage_manifest_pipeline(&requests, &mut timings)
        .await;

    assert_eq!(outcomes.len(), 3);
    for (idx, (outcome, timing)) in outcomes.into_iter().zip(timings.iter()).enumerate() {
        let result = outcome.result.unwrap();
        assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(result.stdout, format!("out-{idx}").into_bytes());
        assert!(timing.host.setup.is_some());
        assert!(timing.host.frame_encode.is_some());
        assert!(timing.host.frame_write.is_some());
        assert!(timing.host.response_wait.is_some());
        assert!(timing.host.result_decode.is_some());
    }
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_manifest_pipeline_drains_queued_error_after_predecessor_failure_keeping_idle() {
    for guest_wire_error in [false, true] {
        let (host_stream, guest_stream) = make_pair();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
            if guest_wire_error {
                guest
                    .send_response(
                        MSG_ERROR,
                        req0.seq,
                        &guest_control_proto::encode_error("storage busy"),
                    )
                    .await;
            } else {
                guest
                    .send_response(
                        MSG_GUEST_STORAGE_MANIFEST_RESULT,
                        req0.seq,
                        &exit_payload(7, b"boom"),
                    )
                    .await;
            }
            guest
                .send_response(
                    MSG_ERROR,
                    req1.seq,
                    &guest_control_proto::encode_error("predecessor storage manifest failed"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();

        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let outcomes = host
            .guest_storage_manifest_pipeline(&requests, &mut timings)
            .await;

        assert_eq!(outcomes.len(), 1);
        if guest_wire_error {
            assert!(
                outcomes[0]
                    .result
                    .as_ref()
                    .unwrap_err()
                    .to_string()
                    .contains("storage busy")
            );
        } else {
            assert_eq!(
                outcomes[0].result.as_ref().unwrap().termination,
                ExecTermination::Exited { exit_code: 7 }
            );
        }
        assert_eq!(pending_request_count(&host), 0);
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}

#[tokio::test]
async fn storage_manifest_pipeline_awaits_active_batch_when_successor_fails_before_write() {
    use std::future::Future;
    use std::task::Poll;

    let (host_stream, guest_stream) = make_pair();
    let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
    let (allow_reply_tx, allow_reply_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        req0_seen_tx.send(()).unwrap();
        allow_reply_rx.await.unwrap();
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"first-ok"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "", // invalid before frame write
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 2];
    let pipeline = host.guest_storage_manifest_pipeline(&requests, &mut timings);
    tokio::pin!(pipeline);

    tokio::select! {
        outcomes = &mut pipeline => panic!("pipeline finished before req0 replied: {}", outcomes.len()),
        seen = &mut req0_seen_rx => seen.unwrap(),
    }
    // Drive the pipeline through batch 1's synchronous pre-write rejection so
    // it is already awaiting batch 0 before the guest replies.
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    assert_eq!(pending_request_count(&host), 1);

    allow_reply_tx.send(()).unwrap();
    let outcomes = pipeline.await;

    assert_eq!(outcomes.len(), 2);
    assert_eq!(outcomes[0].result.as_ref().unwrap().stdout, b"first-ok");
    assert_eq!(
        outcomes[1].result.as_ref().unwrap_err().kind(),
        io::ErrorKind::InvalidInput
    );
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_manifest_pipeline_gives_promoted_batch_full_timeout_budget() {
    use std::future::Future;
    use std::task::Poll;

    let (host_stream, guest_stream) = make_pair();
    let (both_seen_tx, mut both_seen_rx) = oneshot::channel();
    let (reply0_tx, reply0_rx) = oneshot::channel();
    let (reply1_tx, reply1_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        both_seen_tx.send(()).unwrap();
        reply0_rx.await.unwrap();
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"slow-0"),
            )
            .await;
        reply1_rx.await.unwrap();
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req1.seq,
                &exit_payload(0, b"slow-1"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    // Each batch waits 1.5s under a 2.0s budget: combined 3.0s exceeds one 2.0s
    // budget, proving batch 1 gets a fresh 2.0s budget upon promotion.
    let budget = Duration::from_secs(2);
    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_500,
            request_timeout: budget,
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 1_500,
            request_timeout: budget,
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 2];
    let pipeline = host.guest_storage_manifest_pipeline(&requests, &mut timings);
    tokio::pin!(pipeline);

    // Complete real socket I/O on running time before pausing only the timer phase.
    tokio::select! {
        outcomes = &mut pipeline => panic!("pipeline finished before req0 replied: {}", outcomes.len()),
        seen = &mut both_seen_rx => seen.unwrap(),
    }
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    assert_eq!(pending_request_count(&host), 2);

    tokio::time::pause();
    tokio::time::advance(Duration::from_millis(1_500)).await;
    tokio::time::resume();

    reply0_tx.send(()).unwrap();
    // Wait on running time until req0's reply is routed by the reader and req1
    // has been promoted with its refreshed response-wait budget.
    while pending_request_count(&host) > 1 {
        tokio::task::yield_now().await;
    }
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;

    tokio::time::pause();
    tokio::time::advance(Duration::from_millis(1_500)).await;
    tokio::time::resume();

    reply1_tx.send(()).unwrap();
    let outcomes = pipeline.await;

    assert_eq!(outcomes.len(), 2);
    assert_eq!(outcomes[0].result.as_ref().unwrap().stdout, b"slow-0");
    assert_eq!(outcomes[1].result.as_ref().unwrap().stdout, b"slow-1");
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_manifest_pipeline_bounds_stalled_abort_drain_and_marks_non_parkable() {
    use std::future::Future;
    use std::task::Poll;

    let (host_stream, guest_stream) = make_pair();
    let (reply0_sent_tx, mut reply0_sent_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;
        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let _req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(7, b"boom"),
            )
            .await;
        reply0_sent_tx.send(()).unwrap();
        // Intentionally stall req1's abort reply to verify the 5s drain cap.
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 55_000,
            request_timeout: Duration::from_secs(60),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 55_000,
            request_timeout: Duration::from_secs(60),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 2];
    let pipeline = host.guest_storage_manifest_pipeline(&requests, &mut timings);
    tokio::pin!(pipeline);

    tokio::select! {
        outcomes = &mut pipeline => panic!("pipeline exited before stalled drain: {}", outcomes.len()),
        sent = &mut reply0_sent_rx => sent.unwrap(),
    }
    while pending_request_count(&host) > 1 {
        tokio::task::yield_now().await;
    }

    // Pause before arming the abort-drain timer so the 5s deadline is measured
    // solely on paused time, well below the 60s request_timeout.
    tokio::time::pause();
    let drain_started = tokio::time::Instant::now();
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    tokio::time::advance(Duration::from_secs(5)).await;
    assert_eq!(drain_started.elapsed(), Duration::from_secs(5));
    tokio::time::resume();

    let outcomes = pipeline.await;
    assert_eq!(outcomes.len(), 1);
    assert_eq!(
        outcomes[0].result.as_ref().unwrap().termination,
        ExecTermination::Exited { exit_code: 7 }
    );
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::NotParkable
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn gated_pipeline_overlaps_0x2a_when_gate_opens_while_active_and_chains_tail() {
    use std::future::Future;
    use std::task::Poll;

    let (host_stream, guest_stream) = make_pair();
    let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;

        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        req0_seen_tx.send(()).unwrap();

        // Wait for gated batch 1 (0x2A with after_seq = req0.seq) BEFORE replying to req0,
        // proving batch 1 overlapped with req0 as soon as the gate opened.
        let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        let dec1 =
            guest_control_proto::decode_guest_storage_manifest_next_request(&req1.payload).unwrap();
        assert_eq!(dec1.after_seq, req0.seq);
        assert_eq!(dec1.request.manifest_json, b"{\"b\":1}");

        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"out-0"),
            )
            .await;

        // Multi-batch tail: batch 2 chains via 0x2A before batch 1 replies.
        let req2 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        let dec2 =
            guest_control_proto::decode_guest_storage_manifest_next_request(&req2.payload).unwrap();
        assert_eq!(dec2.after_seq, req1.seq);
        assert_eq!(dec2.request.manifest_json, b"{\"b\":2}");

        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req1.seq,
                &exit_payload(0, b"out-1"),
            )
            .await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req2.seq,
                &exit_payload(0, b"out-2"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let (gate_tx, gate_rx) = oneshot::channel();
    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":0}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":1}"),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":2}"),
            run_id: "run-2",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let pipeline = host.guest_storage_manifest_pipeline_with_gate(
        &requests,
        Some(sandbox::StorageManifestPipelineGate {
            batch_index: 1,
            ready: gate_rx,
        }),
        &mut timings,
    );
    tokio::pin!(pipeline);

    tokio::select! {
        res = &mut pipeline => panic!("pipeline finished before req0 replied: {}", res.outcomes.len()),
        seen = &mut req0_seen_rx => seen.unwrap(),
    }
    // Before gate opens, only req0 is in flight.
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    assert_eq!(pending_request_count(&host), 1);

    gate_tx.send(true).unwrap();
    let result = pipeline.await;

    assert_eq!(
        result.continuation,
        sandbox::StorageManifestPipelineContinuation::Completed
    );
    assert_eq!(result.outcomes.len(), 3);
    for (idx, outcome) in result.outcomes.iter().enumerate() {
        assert_eq!(
            outcome.result.as_ref().unwrap().stdout,
            format!("out-{idx}").into_bytes()
        );
    }
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn gated_pipeline_sends_fresh_0x18_when_gate_opens_after_active_succeeds() {
    use std::future::Future;
    use std::task::Poll;

    let (host_stream, guest_stream) = make_pair();
    let (reply0_sent_tx, mut reply0_sent_rx) = oneshot::channel();
    let (release_tx, release_rx) = oneshot::channel();
    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;

        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"out-0"),
            )
            .await;
        reply0_sent_tx.send(()).unwrap();

        // After req0 completed before gate opened, req1 starts fresh (0x18) and
        // req2 overlaps req1 via 0x2A before req1 replies.
        let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let req2 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
        let dec2 =
            guest_control_proto::decode_guest_storage_manifest_next_request(&req2.payload).unwrap();
        assert_eq!(dec2.after_seq, req1.seq);
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req1.seq,
                &exit_payload(0, b"out-1"),
            )
            .await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req2.seq,
                &exit_payload(0, b"out-2"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let (gate_tx, gate_rx) = oneshot::channel();
    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":0}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":1}"),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":2}"),
            run_id: "run-2",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let pipeline = host.guest_storage_manifest_pipeline_with_gate(
        &requests,
        Some(sandbox::StorageManifestPipelineGate {
            batch_index: 1,
            ready: gate_rx,
        }),
        &mut timings,
    );
    tokio::pin!(pipeline);

    tokio::select! {
        res = &mut pipeline => panic!("pipeline finished before gate resolved: {}", res.outcomes.len()),
        sent = &mut reply0_sent_rx => sent.unwrap(),
    }
    wait_for_pending_request_count(&host, 0).await;
    std::future::poll_fn(|cx| {
        assert!(pipeline.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );

    gate_tx.send(true).unwrap();
    let result = pipeline.await;

    assert_eq!(
        result.continuation,
        sandbox::StorageManifestPipelineContinuation::Completed
    );
    assert_eq!(result.outcomes.len(), 3);
    assert_eq!(result.outcomes[0].result.as_ref().unwrap().stdout, b"out-0");
    assert_eq!(result.outcomes[1].result.as_ref().unwrap().stdout, b"out-1");
    assert_eq!(result.outcomes[2].result.as_ref().unwrap().stdout, b"out-2");
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn gated_pipeline_declined_or_dropped_while_active_awaits_active_without_sending_tail() {
    use std::future::Future;
    use std::task::Poll;

    for drop_sender in [false, true] {
        let (host_stream, guest_stream) = make_pair();
        let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
        let (allow_reply0_tx, allow_reply0_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            req0_seen_tx.send(()).unwrap();
            allow_reply0_rx.await.unwrap();
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"first-only"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();

        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":0}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":1}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let result = {
            let pipeline = host.guest_storage_manifest_pipeline_with_gate(
                &requests,
                Some(sandbox::StorageManifestPipelineGate {
                    batch_index: 1,
                    ready: gate_rx,
                }),
                &mut timings,
            );
            tokio::pin!(pipeline);

            tokio::select! {
                res = &mut pipeline => panic!("pipeline returned before req0 replied: {}", res.outcomes.len()),
                seen = &mut req0_seen_rx => seen.unwrap(),
            }

            if drop_sender {
                drop(gate_tx);
            } else {
                gate_tx.send(false).unwrap();
            }
            // Must still await req0 rather than abandoning it when gate declines/drops.
            std::future::poll_fn(|cx| {
                assert!(pipeline.as_mut().poll(cx).is_pending());
                Poll::Ready(())
            })
            .await;
            assert_eq!(pending_request_count(&host), 1);

            allow_reply0_tx.send(()).unwrap();
            pipeline.await
        };

        assert_eq!(result.outcomes.len(), 1);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap().stdout,
            b"first-only"
        );
        assert_eq!(
            result.continuation,
            if drop_sender {
                sandbox::StorageManifestPipelineContinuation::Lost
            } else {
                sandbox::StorageManifestPipelineContinuation::Declined
            }
        );
        assert!(timings[1].host.frame_write.is_none());
        assert_eq!(pending_request_count(&host), 0);
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}

#[tokio::test]
async fn gated_pipeline_handles_declined_after_active_and_active_failure_before_or_after_gate() {
    // 1. Active succeeds before gate declines or drops -> skips tail cleanly.
    for drop_sender in [false, true] {
        let (host_stream, guest_stream) = make_pair();
        let (reply0_sent_tx, mut reply0_sent_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"ok-0"),
                )
                .await;
            reply0_sent_tx.send(()).unwrap();
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline_with_gate(
            &requests,
            Some(sandbox::StorageManifestPipelineGate {
                batch_index: 1,
                ready: gate_rx,
            }),
            &mut timings,
        );
        tokio::pin!(pipeline);
        tokio::select! {
            res = &mut pipeline => panic!("finished before gate: {}", res.outcomes.len()),
            sent = &mut reply0_sent_rx => sent.unwrap(),
        }
        wait_for_pending_request_count(&host, 0).await;
        if drop_sender {
            drop(gate_tx);
        } else {
            gate_tx.send(false).unwrap();
        }
        let result = pipeline.await;
        assert_eq!(result.outcomes.len(), 1);
        assert_eq!(
            result.continuation,
            if drop_sender {
                sandbox::StorageManifestPipelineContinuation::Lost
            } else {
                sandbox::StorageManifestPipelineContinuation::Declined
            }
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 2. Active fails before gate opens -> returns immediately without waiting on gate.
    {
        let (host_stream, guest_stream) = make_pair();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(1, b"fail-0"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (_gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let result = host
            .guest_storage_manifest_pipeline_with_gate(
                &requests,
                Some(sandbox::StorageManifestPipelineGate {
                    batch_index: 1,
                    ready: gate_rx,
                }),
                &mut timings,
            )
            .await;
        assert_eq!(result.outcomes.len(), 1);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap().termination,
            ExecTermination::Exited { exit_code: 1 }
        );
        assert_eq!(
            result.continuation,
            sandbox::StorageManifestPipelineContinuation::Completed
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 3. Active fails AFTER gated 0x2A was transmitted -> drains abort error, stays Idle.
    {
        let (host_stream, guest_stream) = make_pair();
        let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            req0_seen_tx.send(()).unwrap();
            let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(7, b"boom"),
                )
                .await;
            guest
                .send_response(
                    MSG_ERROR,
                    req1.seq,
                    &guest_control_proto::encode_error("predecessor storage manifest failed"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline_with_gate(
            &requests,
            Some(sandbox::StorageManifestPipelineGate {
                batch_index: 1,
                ready: gate_rx,
            }),
            &mut timings,
        );
        tokio::pin!(pipeline);
        tokio::select! {
            res = &mut pipeline => panic!("finished early: {}", res.outcomes.len()),
            seen = &mut req0_seen_rx => seen.unwrap(),
        }
        gate_tx.send(true).unwrap();
        let result = pipeline.await;
        assert_eq!(result.outcomes.len(), 1);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap().termination,
            ExecTermination::Exited { exit_code: 7 }
        );
        assert_eq!(
            result.continuation,
            sandbox::StorageManifestPipelineContinuation::Completed
        );
        assert_eq!(pending_request_count(&host), 0);
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}

#[tokio::test]
async fn gated_pipeline_write_error_awaits_active_and_invalid_gate_index_fails_before_send() {
    // 1. Write error on gated 0x2A still awaits active batch 0.
    {
        let (host_stream, guest_stream) = make_pair();
        let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
        let (allow_reply0_tx, allow_reply0_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            req0_seen_tx.send(()).unwrap();
            allow_reply0_rx.await.unwrap();
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"first-ok"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline_with_gate(
            &requests,
            Some(sandbox::StorageManifestPipelineGate {
                batch_index: 1,
                ready: gate_rx,
            }),
            &mut timings,
        );
        tokio::pin!(pipeline);
        tokio::select! {
            res = &mut pipeline => panic!("finished early: {}", res.outcomes.len()),
            seen = &mut req0_seen_rx => seen.unwrap(),
        }
        gate_tx.send(true).unwrap();
        // Poll once before releasing req0 reply so the gated 0x2A write error definitely
        // happens while batch 0 is active and must still await batch 0.
        std::future::poll_fn(|cx| {
            use std::future::Future;
            use std::task::Poll;
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        assert_eq!(pending_request_count(&host), 1);
        allow_reply0_tx.send(()).unwrap();
        let result = pipeline.await;
        assert_eq!(result.outcomes.len(), 2);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap().stdout,
            b"first-ok"
        );
        assert_eq!(
            result.outcomes[1].result.as_ref().unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 2. Invalid gate indices (0 and >= requests.len()) fail before sending batch 0.
    for bad_index in [0usize, 2usize] {
        let (host_stream, guest_stream) = make_pair();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (_gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let result = host
            .guest_storage_manifest_pipeline_with_gate(
                &requests,
                Some(sandbox::StorageManifestPipelineGate {
                    batch_index: bad_index,
                    ready: gate_rx,
                }),
                &mut timings,
            )
            .await;
        assert_eq!(result.outcomes.len(), 1);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert!(timings[0].host.frame_write.is_none());
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 3. Gate at batch_index == 2 pipelines batch 0 -> batch 1 ungated, then gates batch 2.
    {
        use std::future::Future;
        use std::task::Poll;

        let (host_stream, guest_stream) = make_pair();
        let (req1_active_tx, mut req1_active_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;

            // Batch 0 and batch 1 pipeline ungated before batch 0 replies.
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let req1 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
            let dec1 =
                guest_control_proto::decode_guest_storage_manifest_next_request(&req1.payload)
                    .unwrap();
            assert_eq!(dec1.after_seq, req0.seq);
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"b0"),
                )
                .await;
            req1_active_tx.send(()).unwrap();

            // Batch 2 arrives via 0x2A behind req1 only after gate opens.
            let req2 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST_NEXT).await;
            let dec2 =
                guest_control_proto::decode_guest_storage_manifest_next_request(&req2.payload)
                    .unwrap();
            assert_eq!(dec2.after_seq, req1.seq);
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req1.seq,
                    &exit_payload(0, b"b1"),
                )
                .await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req2.seq,
                    &exit_payload(0, b"b2"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":0}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":1}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":2}"),
                run_id: "run-2",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 3];
        let pipeline = host.guest_storage_manifest_pipeline_with_gate(
            &requests,
            Some(sandbox::StorageManifestPipelineGate {
                batch_index: 2,
                ready: gate_rx,
            }),
            &mut timings,
        );
        tokio::pin!(pipeline);
        tokio::select! {
            res = &mut pipeline => panic!("finished before gate: {}", res.outcomes.len()),
            active = &mut req1_active_rx => active.unwrap(),
        }
        wait_for_pending_request_count(&host, 1).await;
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        assert_eq!(pending_request_count(&host), 1);

        gate_tx.send(true).unwrap();
        let result = pipeline.await;
        assert_eq!(
            result.continuation,
            sandbox::StorageManifestPipelineContinuation::Completed
        );
        assert_eq!(result.outcomes.len(), 3);
        assert_eq!(result.outcomes[0].result.as_ref().unwrap().stdout, b"b0");
        assert_eq!(result.outcomes[1].result.as_ref().unwrap().stdout, b"b1");
        assert_eq!(result.outcomes[2].result.as_ref().unwrap().stdout, b"b2");
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}

#[tokio::test]
async fn storage_manifest_pipeline_emits_0x2b_and_handles_concurrent_completing_before_primary() {
    let (host_stream, guest_stream) = make_pair();
    let (release_tx, release_rx) = oneshot::channel();
    let files = [StorageFile {
        path: "a.txt".into(),
        content: b"hello".to_vec(),
        mode: 0o644,
        mtime: 1,
    }];
    let vectored = storage_files::encode_vectored_input(
        br#"{"storageMounts":[{"mountPath":"/m1","archiveUrl":"decoded://batch"}]}"#,
        &[("/m1", &files)],
    )
    .unwrap();
    let expected_b1 = vectored.to_vec();

    let guest = tokio::spawn(async move {
        let mut guest = MockGuest::new(guest_stream);
        guest.complete_handshake().await;

        let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let req1 = guest
            .expect_message(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT)
            .await;
        let dec1 =
            guest_control_proto::decode_guest_storage_manifest_concurrent_request(&req1.payload)
                .unwrap();
        assert_eq!(dec1.after_seq, req0.seq);
        assert_eq!(dec1.request.manifest_json, expected_b1.as_slice());

        // Complete concurrent req1 BEFORE primary req0 (out-of-order reply).
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req1.seq,
                &exit_payload(0, b"conc-1"),
            )
            .await;
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req0.seq,
                &exit_payload(0, b"prim-0"),
            )
            .await;

        // Batch 2 must start via fresh 0x18 after both halves of the concurrent pair finish.
        let req2 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
        let dec2 =
            guest_control_proto::decode_guest_storage_manifest_request(&req2.payload).unwrap();
        assert_eq!(dec2.manifest_json, b"{\"b\":2}");
        guest
            .send_response(
                MSG_GUEST_STORAGE_MANIFEST_RESULT,
                req2.seq,
                &exit_payload(0, b"tail-2"),
            )
            .await;
        release_rx.await.unwrap();
    });
    let host = host_from_stream(host_stream).await.unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":0}"),
            run_id: "run-0",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: true, // ignored on index 0
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Binary(&vectored),
            run_id: "run-1",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: true,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{\"b\":2}"),
            run_id: "run-2",
            runtime_dir: "/run",
            process_timeout_ms: 1_000,
            request_timeout: Duration::from_secs(2),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let outcomes = host
        .guest_storage_manifest_pipeline(&requests, &mut timings)
        .await;

    assert_eq!(outcomes.len(), 3);
    assert_eq!(outcomes[0].result.as_ref().unwrap().stdout, b"prim-0");
    assert_eq!(outcomes[1].result.as_ref().unwrap().stdout, b"conc-1");
    assert_eq!(outcomes[2].result.as_ref().unwrap().stdout, b"tail-2");
    for timing in &timings {
        assert!(timing.host.frame_write.is_some());
        assert!(timing.host.response_wait.is_some());
        assert!(timing.host.result_decode.is_some());
    }
    assert_eq!(pending_request_count(&host), 0);
    assert_eq!(
        normal_operation_readiness(&host),
        NormalOperationReadiness::Idle
    );
    release_tx.send(()).unwrap();
    guest.await.unwrap();
}

#[tokio::test]
async fn storage_manifest_pipeline_0x2b_promotes_budget_on_primary_first_and_drains_on_failure() {
    use std::future::Future;
    use std::task::Poll;

    // 1. Primary finishes first (e.g. Guest fell back to serial for 0x2B):
    //    concurrent batch gets its full promoted timeout budget.
    {
        let (host_stream, guest_stream) = make_pair();
        let (both_seen_tx, mut both_seen_rx) = oneshot::channel();
        let (reply0_tx, reply0_rx) = oneshot::channel();
        let (reply1_tx, reply1_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let req1 = guest
                .expect_message(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT)
                .await;
            both_seen_tx.send(()).unwrap();
            reply0_rx.await.unwrap();
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"prim-slow"),
                )
                .await;
            reply1_rx.await.unwrap();
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req1.seq,
                    &exit_payload(0, b"conc-serial-fallback"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();

        let budget = Duration::from_secs(2);
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_500,
                request_timeout: budget,
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_500,
                request_timeout: budget,
                allow_concurrent_with_predecessor: true,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline(&requests, &mut timings);
        tokio::pin!(pipeline);

        tokio::select! {
            outcomes = &mut pipeline => panic!("finished early: {}", outcomes.len()),
            seen = &mut both_seen_rx => seen.unwrap(),
        }
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        assert_eq!(pending_request_count(&host), 2);

        tokio::time::pause();
        tokio::time::advance(Duration::from_millis(1_500)).await;
        tokio::time::resume();

        reply0_tx.send(()).unwrap();
        while pending_request_count(&host) > 1 {
            tokio::task::yield_now().await;
        }
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;

        tokio::time::pause();
        tokio::time::advance(Duration::from_millis(1_500)).await;
        tokio::time::resume();

        reply1_tx.send(()).unwrap();
        let outcomes = pipeline.await;
        assert_eq!(outcomes.len(), 2);
        assert_eq!(outcomes[0].result.as_ref().unwrap().stdout, b"prim-slow");
        assert_eq!(
            outcomes[1].result.as_ref().unwrap().stdout,
            b"conc-serial-fallback"
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 2. Primary fails while 0x2B is running: drain uses concurrent request_timeout
    //    (beyond the 5s serial abort cap) so an actively running helper finishes cleanly
    //    and leaves the connection Idle.
    {
        let (host_stream, guest_stream) = make_pair();
        let (reply0_sent_tx, mut reply0_sent_rx) = oneshot::channel();
        let (reply1_tx, reply1_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let req1 = guest
                .expect_message(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT)
                .await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(7, b"prim-fail"),
                )
                .await;
            reply0_sent_tx.send(()).unwrap();
            reply1_rx.await.unwrap();
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req1.seq,
                    &exit_payload(0, b"conc-finished-later"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();

        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 10_000,
                request_timeout: Duration::from_secs(15),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 10_000,
                request_timeout: Duration::from_secs(15),
                allow_concurrent_with_predecessor: true,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline(&requests, &mut timings);
        tokio::pin!(pipeline);

        tokio::select! {
            outcomes = &mut pipeline => panic!("exited before draining concurrent: {}", outcomes.len()),
            sent = &mut reply0_sent_rx => sent.unwrap(),
        }
        while pending_request_count(&host) > 1 {
            tokio::task::yield_now().await;
        }

        // Advance 8s (> 5s serial abort cap, < 15s concurrent timeout) — must still be draining.
        tokio::time::pause();
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        tokio::time::advance(Duration::from_secs(8)).await;
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        tokio::time::resume();

        reply1_tx.send(()).unwrap();
        let outcomes = pipeline.await;
        assert_eq!(outcomes.len(), 1);
        assert_eq!(
            outcomes[0].result.as_ref().unwrap().termination,
            ExecTermination::Exited { exit_code: 7 }
        );
        assert_eq!(pending_request_count(&host), 0);
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}

#[tokio::test]
async fn gated_pipeline_supports_0x2b_concurrent_and_gate_after_concurrent_pair() {
    use std::future::Future;
    use std::task::Poll;

    // 1. Gate at index 1 opens while batch 0 is active -> sends 0x2B, accepts out-of-order reply.
    {
        let (host_stream, guest_stream) = make_pair();
        let (req0_seen_tx, mut req0_seen_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            req0_seen_tx.send(()).unwrap();
            let req1 = guest
                .expect_message(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT)
                .await;
            let dec1 = guest_control_proto::decode_guest_storage_manifest_concurrent_request(
                &req1.payload,
            )
            .unwrap();
            assert_eq!(dec1.after_seq, req0.seq);
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req1.seq,
                    &exit_payload(0, b"gated-conc-1"),
                )
                .await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"gated-prim-0"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":0}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":1}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: true,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 2];
        let pipeline = host.guest_storage_manifest_pipeline_with_gate(
            &requests,
            Some(sandbox::StorageManifestPipelineGate {
                batch_index: 1,
                ready: gate_rx,
            }),
            &mut timings,
        );
        tokio::pin!(pipeline);
        tokio::select! {
            res = &mut pipeline => panic!("finished early: {}", res.outcomes.len()),
            seen = &mut req0_seen_rx => seen.unwrap(),
        }
        std::future::poll_fn(|cx| {
            assert!(pipeline.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        gate_tx.send(true).unwrap();
        let result = pipeline.await;
        assert_eq!(
            result.continuation,
            sandbox::StorageManifestPipelineContinuation::Completed
        );
        assert_eq!(result.outcomes.len(), 2);
        assert_eq!(
            result.outcomes[0].result.as_ref().unwrap().stdout,
            b"gated-prim-0"
        );
        assert_eq!(
            result.outcomes[1].result.as_ref().unwrap().stdout,
            b"gated-conc-1"
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }

    // 2. Gate at index 2 after [0, 1] concurrent pair respects Declined after pair settles.
    {
        let (host_stream, guest_stream) = make_pair();
        let (release_tx, release_rx) = oneshot::channel();
        let guest = tokio::spawn(async move {
            let mut guest = MockGuest::new(guest_stream);
            guest.complete_handshake().await;
            let req0 = guest.expect_message(MSG_GUEST_STORAGE_MANIFEST).await;
            let req1 = guest
                .expect_message(MSG_GUEST_STORAGE_MANIFEST_CONCURRENT)
                .await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req1.seq,
                    &exit_payload(0, b"pair-1"),
                )
                .await;
            guest
                .send_response(
                    MSG_GUEST_STORAGE_MANIFEST_RESULT,
                    req0.seq,
                    &exit_payload(0, b"pair-0"),
                )
                .await;
            release_rx.await.unwrap();
        });
        let host = host_from_stream(host_stream).await.unwrap();
        let (gate_tx, gate_rx) = oneshot::channel();
        gate_tx.send(false).unwrap();
        let requests = [
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":0}"),
                run_id: "run-0",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":1}"),
                run_id: "run-1",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: true,
            },
            GuestStorageManifestPipelineRequest {
                payload: StorageManifestPayload::Json(b"{\"b\":2}"),
                run_id: "run-2",
                runtime_dir: "/run",
                process_timeout_ms: 1_000,
                request_timeout: Duration::from_secs(2),
                allow_concurrent_with_predecessor: false,
            },
        ];
        let mut timings = [StorageManifestRequestTiming::default(); 3];
        let result = host
            .guest_storage_manifest_pipeline_with_gate(
                &requests,
                Some(sandbox::StorageManifestPipelineGate {
                    batch_index: 2,
                    ready: gate_rx,
                }),
                &mut timings,
            )
            .await;
        assert_eq!(result.outcomes.len(), 2);
        assert_eq!(
            result.continuation,
            sandbox::StorageManifestPipelineContinuation::Declined
        );
        assert_eq!(
            normal_operation_readiness(&host),
            NormalOperationReadiness::Idle
        );
        release_tx.send(()).unwrap();
        guest.await.unwrap();
    }
}
