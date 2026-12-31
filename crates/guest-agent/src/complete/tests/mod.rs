use super::*;
use crate::cli::SandboxNodeShutdown;
use rustix::process::{Pid, WaitOptions, waitpid};
use std::time::Duration;
use tokio::io::AsyncReadExt;

/// A real child acknowledges EOF and then stalls until the Guest reaps it.
struct StalledNode {
    shutdown: SandboxNodeShutdown,
    pid: Pid,
    stdout: tokio::process::ChildStdout,
    socket: String,
}

impl StalledNode {
    async fn reap(self, acknowledged: bool) {
        tokio::time::timeout(Duration::from_secs(1), self.shutdown.reap(acknowledged))
            .await
            .expect("the Runner must not wait for the remaining drain budget");
        assert!(!std::path::Path::new(&self.socket).exists());
        assert!(matches!(
            waitpid(Some(self.pid), WaitOptions::NOHANG),
            Err(rustix::io::Errno::CHILD)
        ));
    }
}

async fn stalled_node() -> StalledNode {
    use std::process::Stdio;
    use tokio_util::task::AbortOnDropHandle;

    let mut child = tokio::process::Command::new("/bin/sh")
        .args(["-c", "read -r line || { printf x; kill -STOP $$; }"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let pid = Pid::from_raw(child.id().unwrap().try_into().unwrap()).unwrap();
    let mut stdout = child.stdout.take().unwrap();
    let diagnostic = AbortOnDropHandle::new(tokio::spawn(std::future::pending()));
    let run_id = uuid::Uuid::new_v4();
    let socket = format!("/tmp/okou-node-{run_id}.sock");
    let _listener = std::os::unix::net::UnixListener::bind(&socket).unwrap();
    let mut node = Some(crate::cli::SandboxNode {
        child,
        diagnostic,
        run_id,
    });
    let mut shutdown = SandboxNodeShutdown::default();
    crate::cli::stop_node(&mut node, Some(&mut shutdown)).await;
    let ack = tokio::time::timeout(Duration::from_secs(5), stdout.read_u8()).await;
    assert_eq!(ack.unwrap().unwrap(), b'x');
    StalledNode {
        shutdown,
        pid,
        stdout,
        socket,
    }
}

#[tokio::test]
async fn stalled_node_is_reaped_even_if_finalization_is_still_running() {
    let mut node = stalled_node().await;
    raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(2)).await;
    // The child has to exit before we signal that the Guest is ready to leave.
    let eof = tokio::time::timeout(Duration::from_secs(1), node.stdout.read(&mut [0]))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(eof, 0);
    node.reap(false).await;
}

async fn finish_while_node_drains(
    runtime: &GuestRuntime,
    completion: RunCompletion,
    dir: &std::path::Path,
) -> (Option<CompletionOwner>, Result<(), AgentError>) {
    let node = stalled_node().await;
    let prepared = crate::finalization::prepare_recovery_finalization_for_runtime(runtime).await;
    let result = finish_run_in_dir(runtime, completion, prepared, dir).await;
    assert!(
        waitpid(Some(node.pid), WaitOptions::NOHANG)
            .unwrap()
            .is_none()
    );
    let acknowledged = result.0 != Some(CompletionOwner::Runner) && result.1.is_ok();
    if acknowledged {
        raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(2)).await;
    }
    node.reap(acknowledged).await;
    result
}

#[test]
fn payload_uses_the_generated_failure_reason_contract() {
    let payload = CompletePayload {
        run_id: "run-123",
        exit_code: 1,
        failure_reason: Some(FailureReason::InputTooLarge.into()),
        last_event_sequence: None,
        sandbox_id: None,
        diagnostics: None,
        final_activity_follows: None,
        completion: None,
    };

    let json = serde_json::to_value(&payload).unwrap();
    assert_eq!(json["failureReason"], "input_too_large");
}

#[tokio::test]
async fn completion_reads_the_snapshot_with_a_valid_runner_deadline() {
    use runner_rpc_proto::{Response, ResponseWriter, read_request};
    let (guest, mut host) = tokio::net::UnixStream::pair().unwrap();
    let snapshot = serde_json::json!({"usage":{"input":42,"output":7}});
    let runner = async {
        let request = read_request(&mut host).await.unwrap();
        assert_eq!(request.method, "run.diagnostics");
        assert!(request.remaining_ms.is_some_and(|ms| ms > 1_000));
        ResponseWriter::new(host)
            .send(&Response::Result {
                data: serde_json::value::to_raw_value(&snapshot).unwrap(),
            })
            .await
            .unwrap();
    };
    let (diagnostics, ()) = tokio::join!(read_diagnostics(|| async { Ok(guest) }), runner);
    assert_eq!(diagnostics, Some(snapshot));
}

#[tokio::test(start_paused = true)]
async fn completion_stops_waiting_for_a_stalled_diagnostics_rpc() {
    let start = tokio::time::Instant::now();
    let diagnostics = read_diagnostics(std::future::pending).await;
    assert!(diagnostics.is_none());
    assert_eq!(start.elapsed(), std::time::Duration::from_millis(500));
}

#[tokio::test]
async fn finish_run_defers_to_runner_for_host_classification_while_node_drains() {
    use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
    use httpmock::prelude::*;
    use std::time::Duration;

    let server = MockServer::start();
    let complete_mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/complete");
        then.status(200);
    });

    for defer_on_home_pressure in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let runtime_dir = dir.path().join("runtime");
        let payload_dir = runtime_dir.join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
        std::fs::create_dir_all(&payload_dir).unwrap();
        let payload_path = payload_dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
        std::fs::write(
            &payload_path,
            serde_json::to_vec(&guest_contracts::env::RunPayload::default()).unwrap(),
        )
        .unwrap();
        let mut config = crate::env::GuestConfig::from_raw(crate::env::GuestConfigRaw {
            run_id: format!("host-classify-{defer_on_home_pressure}"),
            api_url: server.base_url(),
            api_token: "test-token".to_string(),
            home: Some(dir.path().to_string_lossy().into_owned()),
            run_payload_file: payload_path.to_string_lossy().into_owned(),
            guest_runtime_dir: Some(runtime_dir.clone()),
            ..crate::env::GuestConfigRaw::default()
        })
        .unwrap();
        config.defer_on_home_pressure = defer_on_home_pressure;
        let http = crate::http::HttpClient::with_api_config(
            server.base_url(),
            "test-token",
            &config.run_id,
            Duration::ZERO,
        )
        .unwrap();
        let runtime = GuestRuntime {
            config,
            paths: crate::paths::GuestPaths::from_runtime_dir(&runtime_dir),
            http,
            workload_containment: None,
            process_control_endpoint: None,
        };
        let stage_dir = dir.path().join("shm");
        std::fs::create_dir_all(&stage_dir).unwrap();

        let (owner, result) = finish_while_node_drains(
            &runtime,
            RunCompletion {
                exit_code: 1,
                failure_reason: Some(FailureReason::UnsupportedModel),
                cancelled: false,
                last_event_sequence: Some(17),
                defer_for_host_classification: true,
            },
            &stage_dir,
        )
        .await;

        assert!(
            result.is_ok(),
            "defer_on_home_pressure={defer_on_home_pressure}: {result:?}"
        );
        assert_eq!(owner, Some(CompletionOwner::Runner));
        let staged_bytes = std::fs::read(stage_dir.join(RESULT_FILE)).unwrap();
        let Some(DeferredCompletion::Guest {
            exit_code,
            failure_reason,
            outputs,
        }) = DeferredCompletion::decode(
            &staged_bytes,
            &runtime.config.run_id,
            &runtime.config.api_token,
        )
        else {
            panic!("expected staged DeferredCompletion::Guest");
        };
        assert_eq!(exit_code, 1);
        assert_eq!(failure_reason, Some(RequestFailureReason::UnsupportedModel));
        assert!(outputs.completion.is_some());
        assert_eq!(outputs.last_event_sequence, Some(17));
    }

    complete_mock.assert_calls_async(0).await;
}

#[tokio::test]
async fn finish_run_defers_for_host_classification_even_when_recovery_finalization_fails() {
    use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
    use httpmock::prelude::*;
    use std::time::Duration;

    let server = MockServer::start();
    let complete_mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/complete");
        then.status(200);
    });

    let dir = tempfile::tempdir().unwrap();
    let runtime_dir = dir.path().join("runtime");
    let payload_dir = runtime_dir.join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
    std::fs::create_dir_all(&payload_dir).unwrap();
    let payload_path = payload_dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    std::fs::write(
        &payload_path,
        serde_json::to_vec(&guest_contracts::env::RunPayload::default()).unwrap(),
    )
    .unwrap();
    let config = crate::env::GuestConfig::from_raw(crate::env::GuestConfigRaw {
        run_id: "host-classify-recovery-err".to_string(),
        api_url: server.base_url(),
        api_token: "test-token".to_string(),
        home: Some(dir.path().to_string_lossy().into_owned()),
        run_payload_file: payload_path.to_string_lossy().into_owned(),
        guest_runtime_dir: Some(runtime_dir.clone()),
        ..crate::env::GuestConfigRaw::default()
    })
    .unwrap();
    let http = crate::http::HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        &config.run_id,
        Duration::ZERO,
    )
    .unwrap();
    let runtime = GuestRuntime {
        config,
        paths: crate::paths::GuestPaths::from_runtime_dir(&runtime_dir),
        http,
        workload_containment: None,
        process_control_endpoint: None,
    };
    let stage_dir = dir.path().join("shm");
    std::fs::create_dir_all(&stage_dir).unwrap();

    let (owner, result) = finish_run_in_dir(
        &runtime,
        RunCompletion {
            exit_code: 1,
            failure_reason: None,
            cancelled: false,
            last_event_sequence: Some(9),
            defer_for_host_classification: true,
        },
        Err(AgentError::Http("recovery upload failed".to_string())),
        &stage_dir,
    )
    .await;

    assert!(result.is_err());
    assert_eq!(owner, Some(CompletionOwner::Runner));
    let staged_bytes = std::fs::read(stage_dir.join(RESULT_FILE)).unwrap();
    let Some(DeferredCompletion::Guest {
        exit_code,
        failure_reason,
        outputs,
    }) = DeferredCompletion::decode(
        &staged_bytes,
        &runtime.config.run_id,
        &runtime.config.api_token,
    )
    else {
        panic!("expected staged DeferredCompletion::Guest");
    };
    assert_eq!(exit_code, 1);
    assert_eq!(failure_reason, Some(RequestFailureReason::Unknown));
    assert!(outputs.completion.is_none());
    assert_eq!(outputs.last_event_sequence, Some(9));
    complete_mock.assert_calls_async(0).await;
}

#[tokio::test]
async fn finish_run_posts_complete_directly_while_node_drains() {
    use httpmock::prelude::*;
    use std::time::Duration;

    let server = MockServer::start();
    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(r#"{"exitCode":1,"failureReason":"usage_limit","completion":{},"finalActivityFollows":true}"#);
        then.status(200).json_body(serde_json::json!({
            "provisionalActivity":{"panel":{"tasks":[],"connections":[],"connectors":["github"]}}
        }));
    });

    let dir = tempfile::tempdir().unwrap();
    let runtime_dir = dir.path().join("runtime");
    let payload_dir = runtime_dir.join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
    std::fs::create_dir_all(&payload_dir).unwrap();
    let payload_path = payload_dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    std::fs::write(
        &payload_path,
        serde_json::to_vec(&guest_contracts::env::RunPayload::default()).unwrap(),
    )
    .unwrap();
    let mut config = crate::env::GuestConfig::from_raw(crate::env::GuestConfigRaw {
        run_id: "host-classify-direct".to_string(),
        api_url: server.base_url(),
        api_token: "test-token".to_string(),
        home: Some(dir.path().to_string_lossy().into_owned()),
        run_payload_file: payload_path.to_string_lossy().into_owned(),
        guest_runtime_dir: Some(runtime_dir.clone()),
        ..crate::env::GuestConfigRaw::default()
    })
    .unwrap();
    config
        .user_env
        .insert("OKOU_RUN_ACTIVITY".to_string(), "1".to_string());
    let http = crate::http::HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        &config.run_id,
        Duration::ZERO,
    )
    .unwrap();
    let runtime = GuestRuntime {
        config,
        paths: crate::paths::GuestPaths::from_runtime_dir(&runtime_dir),
        http,
        workload_containment: None,
        process_control_endpoint: None,
    };
    let mut evidence = crate::activity_snapshot::ActivitySnapshotStore::new(Some(
        runtime.paths.activity_snapshot_file().into(),
    ));
    evidence.record_event(1, &serde_json::json!({
        "type": "assistant", "message": {"content": [{"type": "text", "text": "Checked release"}]}
    }));
    let received = std::sync::Arc::new(tokio::sync::Notify::new());
    let notify = received.clone();
    let activity = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/activity")
            .header("authorization", "Bearer test-token")
            .json_body_includes(
                r#"{"runId":"host-classify-direct","entries":[{"excerpt":"Checked release"}],"provisionalActivity":{"panel":{"connectors":["github"]}}}"#,
            );
        then.respond_with(move |_| {
            notify.notify_one();
            HttpMockResponse::builder().status(503).build()
        });
    });
    let stage_dir = dir.path().join("shm");
    std::fs::create_dir_all(&stage_dir).unwrap();

    let (owner, result) = finish_while_node_drains(
        &runtime,
        RunCompletion {
            exit_code: 1,
            failure_reason: Some(FailureReason::UsageLimit),
            cancelled: false,
            last_event_sequence: Some(5),
            defer_for_host_classification: false,
        },
        &stage_dir,
    )
    .await;

    assert!(result.is_ok(), "{result:?}");
    assert_eq!(owner, None);
    assert!(!stage_dir.join(RESULT_FILE).exists());
    complete_mock.assert_calls_async(1).await;
    tokio::time::timeout(Duration::from_secs(3), received.notified())
        .await
        .unwrap();
    activity.assert_calls_async(1).await;
}
