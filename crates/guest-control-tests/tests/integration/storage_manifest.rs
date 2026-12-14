use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::time::Duration;

use guest_control_client::GuestControlClient;
use guest_control_proto::{ExecTermination, VSOCK_PORT};

use crate::support::{join_raw_guest_connection, wait_for_path};

#[tokio::test]
async fn decoded_files_cross_the_contained_bulk_input_boundary() {
    use guest_contracts::storage_files::{self, StorageFile};
    let directory = tempfile::tempdir().unwrap();
    let program = directory.path().join("helper");
    fs::write(
        &program,
        "#!/bin/sh\n[ \"$1\" = --storage-files-stdin ] || exit 42\ncat\n",
    )
    .unwrap();
    fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
    let vsock = directory.path().join("vsock");
    let listener = format!("{}_{VSOCK_PORT}", vsock.display());
    let resources = directory.path().to_owned();
    let host =
        GuestControlClient::wait_for_connection(vsock.to_str().unwrap(), Duration::from_secs(5));
    let guest = async {
        wait_for_path(std::path::Path::new(&listener), Duration::from_secs(5)).await;
        std::thread::spawn(move || {
            let stream = guest_control_server::connect_unix(&listener)?;
            guest_control_server::handle_connection_with_test_storage_resources(
                stream, program, resources,
            )
        })
    };
    let (host, guest) = tokio::join!(host, guest);
    let host = host.unwrap();
    let files = vec![StorageFile {
        path: "file".into(),
        mode: 0o644,
        mtime: 1,
        content: vec![42; 200_000],
    }];
    let vectored =
        storage_files::encode_vectored_input(br#"{"storageMounts":[]}"#, &[("/mount", &files)])
            .unwrap();
    let expected = vectored.to_vec();
    let result = host
        .guest_storage_manifest(
            sandbox::StorageManifestPayload::Binary(&vectored),
            "test-run",
            "/run",
            1000,
            Duration::from_secs(5),
        )
        .await
        .unwrap();
    assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
    assert_eq!(result.stdout, expected);
    assert!(result.stderr.is_empty());
    drop(host);
    join_raw_guest_connection(guest);
}

#[tokio::test]
async fn storage_resources_cross_the_real_client_server_boundary() {
    let directory = tempfile::tempdir().unwrap();
    let program = directory.path().join("helper");
    fs::write(
        &program,
        "#!/bin/sh\ncat >/dev/null\nprintf applied\nprintf warning >&2\n",
    )
    .unwrap();
    fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(
        directory.path().join("cpu.stat"),
        "usage_usec 5100000\nnr_throttled 27\n",
    )
    .unwrap();
    fs::write(directory.path().join("memory.peak"), "268435456\n").unwrap();
    fs::write(directory.path().join("memory.high"), "max\n").unwrap();
    let vsock = directory.path().join("vsock");
    let listener = format!("{}_{VSOCK_PORT}", vsock.display());
    let resources = directory.path().to_owned();
    let host =
        GuestControlClient::wait_for_connection(vsock.to_str().unwrap(), Duration::from_secs(5));
    let guest = async {
        wait_for_path(std::path::Path::new(&listener), Duration::from_secs(5)).await;
        std::thread::spawn(move || {
            let stream = guest_control_server::connect_unix(&listener)?;
            guest_control_server::handle_connection_with_test_storage_resources(
                stream, program, resources,
            )
        })
    };
    let (host, guest) = tokio::join!(host, guest);
    let host = host.unwrap();
    for index in 0..2 {
        if index == 1 {
            fs::write(directory.path().join("cpu.stat"), "usage_usec malformed\n").unwrap();
        }
        let result = host
            .guest_storage_manifest(
                sandbox::StorageManifestPayload::Json(b"{}"),
                "8d7a07c8-15b2-446f-9f47-36d32028baa6",
                "/run",
                1000,
                Duration::from_secs(5),
            )
            .await
            .unwrap();
        assert_eq!(result.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(result.stdout, b"applied");
        assert_eq!(result.stderr, b"warning");
        assert!(result.diagnostic.is_empty());
        let resources = result.resources.unwrap();
        assert_eq!(
            resources.cpu_usage_usec,
            if index == 0 { Some(5_100_000) } else { None }
        );
        assert_eq!(resources.memory_peak_bytes, Some(268_435_456));
        assert_eq!(resources.memory_current_bytes, None);
    }
    drop(host);
    join_raw_guest_connection(guest);
}

#[tokio::test]
async fn pipelined_storage_manifests_cross_real_client_server_boundary() {
    use guest_contracts::storage_files::{self, StorageFile};
    use guest_control_client::GuestStorageManifestPipelineRequest;
    use sandbox::{StorageManifestPayload, StorageManifestRequestTiming};

    let directory = tempfile::tempdir().unwrap();
    let order_log = directory.path().join("order.log");
    let b0_started = directory.path().join("b0.started");
    let b0_release = directory.path().join("b0.release");
    let program = directory.path().join("helper");
    fs::write(
        &program,
        format!(
            r#"#!/bin/sh
set -eu
printf '%s\n' "$OKOU_RUN_ID" >> '{order_log}'
cat >/dev/null
if [ "$OKOU_RUN_ID" = "pipe-0" ]; then
  touch '{b0_started}'
  while [ ! -f '{b0_release}' ]; do sleep 0.01; done
fi
printf 'done-%s' "$OKOU_RUN_ID"
"#,
            order_log = order_log.display(),
            b0_started = b0_started.display(),
            b0_release = b0_release.display(),
        ),
    )
    .unwrap();
    fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();

    let vsock = directory.path().join("vsock");
    let listener = format!("{}_{VSOCK_PORT}", vsock.display());
    let resources = directory.path().to_owned();
    let host =
        GuestControlClient::wait_for_connection(vsock.to_str().unwrap(), Duration::from_secs(5));
    let guest = async {
        wait_for_path(std::path::Path::new(&listener), Duration::from_secs(5)).await;
        std::thread::spawn(move || {
            let stream = guest_control_server::connect_unix(&listener)?;
            guest_control_server::handle_connection_with_test_storage_resources(
                stream, program, resources,
            )
        })
    };
    let (host, guest) = tokio::join!(host, guest);
    let host = host.unwrap();

    let files_1: Vec<_> = (0..5)
        .map(|index| StorageFile {
            path: format!("f-{index}"),
            mode: 0o644,
            mtime: 1,
            content: vec![index; storage_files::MAX_FILE_BYTES],
        })
        .collect();
    let vectored_1 =
        storage_files::encode_vectored_input(br#"{"storageMounts":[]}"#, &[("/m1", &files_1)])
            .unwrap();
    let files_2 = [StorageFile {
        path: "tail".into(),
        mode: 0o644,
        mtime: 2,
        content: b"tail-bytes".to_vec(),
    }];
    let vectored_2 =
        storage_files::encode_vectored_input(br#"{"storageMounts":[]}"#, &[("/m2", &files_2)])
            .unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(b"{}"),
            run_id: "pipe-0",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Binary(&vectored_1),
            run_id: "pipe-1",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Binary(&vectored_2),
            run_id: "pipe-2",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let release = async {
        wait_for_path(&b0_started, Duration::from_secs(5)).await;
        // A read-only control probe serializes behind batch 1 on the host
        // writer and guest reader, proving batch 1 is streamed and queued
        // before batch 0 is released.
        host.file_write_status(Duration::from_secs(5))
            .await
            .unwrap();
        fs::write(&b0_release, b"go").unwrap();
    };
    let (outcomes, ()) = tokio::join!(
        host.guest_storage_manifest_pipeline(&requests, &mut timings),
        release,
    );

    assert_eq!(outcomes.len(), 3);
    for (idx, (outcome, timing)) in outcomes.into_iter().zip(timings.iter()).enumerate() {
        let res = outcome.result.unwrap();
        assert_eq!(res.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(res.stdout, format!("done-pipe-{idx}").into_bytes());
        assert!(
            outcome.duration >= Duration::from_millis(u64::from(res.duration_ms)),
            "batch {idx} host duration {:?} must cover guest duration {}ms",
            outcome.duration,
            res.duration_ms
        );
        assert!(timing.host.frame_write.is_some());
        assert!(timing.host.response_wait.is_some());
        assert!(timing.guest.worker_wait_us.is_some());
    }
    assert!(
        timings[1].guest.worker_wait_us.unwrap() > 0,
        "batch 1 must have overlapped batch 0 on the real server"
    );
    assert_eq!(
        fs::read_to_string(&order_log).unwrap(),
        "pipe-0\npipe-1\npipe-2\n"
    );
    host.quiesce_operations(Duration::from_secs(5))
        .await
        .unwrap();
    drop(host);
    join_raw_guest_connection(guest);
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn concurrent_0x2b_storage_manifests_overlap_across_real_client_and_server() {
    use guest_contracts::storage_files::{self, StorageFile};
    use guest_control_client::GuestStorageManifestPipelineRequest;
    use sandbox::{StorageManifestPayload, StorageManifestRequestTiming};

    let directory = tempfile::tempdir().unwrap();
    let mount_a = directory.path().join("mount-a");
    let mount_b = directory.path().join("mount-b");
    fs::create_dir_all(&mount_a).unwrap();
    fs::create_dir_all(&mount_b).unwrap();
    let mount_a_str = mount_a.to_str().unwrap();
    let mount_b_str = mount_b.to_str().unwrap();

    let b0_started = directory.path().join("b0.started");
    let b0_release = directory.path().join("b0.release");
    let b1_finished = directory.path().join("b1.finished");
    let program = directory.path().join("helper");
    fs::write(
        &program,
        format!(
            r#"#!/bin/sh
set -eu
cat >/dev/null
case "$OKOU_RUN_ID" in
  conc-0)
    touch '{b0_started}'
    while [ ! -f '{b0_release}' ]; do sleep 0.01; done
    ;;
  conc-1)
    touch '{b1_finished}'
    ;;
esac
printf 'done-%s' "$OKOU_RUN_ID"
"#,
            b0_started = b0_started.display(),
            b0_release = b0_release.display(),
            b1_finished = b1_finished.display(),
        ),
    )
    .unwrap();
    fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();

    let vsock = directory.path().join("vsock");
    let listener = format!("{}_{VSOCK_PORT}", vsock.display());
    let resources = directory.path().to_owned();
    let host =
        GuestControlClient::wait_for_connection(vsock.to_str().unwrap(), Duration::from_secs(5));
    let guest = async {
        wait_for_path(std::path::Path::new(&listener), Duration::from_secs(5)).await;
        std::thread::spawn(move || {
            let stream = guest_control_server::connect_unix(&listener)?;
            guest_control_server::handle_connection_with_test_storage_resources(
                stream, program, resources,
            )
        })
    };
    let (host, guest) = tokio::join!(host, guest);
    let host = host.unwrap();

    let primary_manifest = format!(
        r#"{{"storageMounts":[{{"mountPath":{mount_a_str:?},"archiveUrl":"https://example.invalid/a.tar.gz","name":"a"}}],"cleanupPaths":[]}}"#
    )
    .into_bytes();
    let followup_manifest = format!(
        r#"{{"storageMounts":[{{"mountPath":{mount_b_str:?},"archiveUrl":"https://example.invalid/b.tar.gz","name":"b"}}],"cleanupPaths":[]}}"#
    )
    .into_bytes();
    let files_1: Vec<_> = (0..5)
        .map(|index| StorageFile {
            path: format!("f-{index}"),
            mode: 0o644,
            mtime: 1,
            content: vec![index; storage_files::MAX_FILE_BYTES],
        })
        .collect();
    let vectored_1 =
        storage_files::encode_vectored_input(&followup_manifest, &[(mount_b_str, &files_1)])
            .unwrap();

    let requests = [
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(&primary_manifest),
            run_id: "conc-0",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: false,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Binary(&vectored_1),
            run_id: "conc-1",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: true,
        },
        GuestStorageManifestPipelineRequest {
            payload: StorageManifestPayload::Json(&primary_manifest),
            run_id: "conc-2",
            runtime_dir: "/run",
            process_timeout_ms: 5_000,
            request_timeout: Duration::from_secs(10),
            allow_concurrent_with_predecessor: false,
        },
    ];
    let mut timings = [StorageManifestRequestTiming::default(); 3];
    let release = async {
        wait_for_path(&b0_started, Duration::from_secs(5)).await;
        // Wait for conc-1 to finish BEFORE releasing conc-0, proving genuine
        // concurrent execution across real client and server sockets.
        wait_for_path(&b1_finished, Duration::from_secs(5)).await;
        fs::write(&b0_release, b"go").unwrap();
    };
    let (outcomes, ()) = tokio::join!(
        host.guest_storage_manifest_pipeline(&requests, &mut timings),
        release,
    );

    assert_eq!(outcomes.len(), 3);
    for (idx, (outcome, timing)) in outcomes.into_iter().zip(timings.iter()).enumerate() {
        let res = outcome.result.unwrap();
        assert_eq!(res.termination, ExecTermination::Exited { exit_code: 0 });
        assert_eq!(res.stdout, format!("done-conc-{idx}").into_bytes());
        assert!(timing.host.frame_write.is_some());
        assert!(timing.host.response_wait.is_some());
        assert!(timing.guest.worker_wait_us.is_some());
    }
    host.quiesce_operations(Duration::from_secs(5))
        .await
        .unwrap();
    drop(host);
    join_raw_guest_connection(guest);
}
