use super::*;
use flate2::{Compression, write::GzEncoder};
use std::io::Write;
use std::os::unix::fs::PermissionsExt;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::UnixStream;
use uuid::Uuid;

use super::test_support::{HOST, RUNNER_VERSION, TOKEN};

fn identity(id: u128) -> RunnerProcessIdentity {
    RunnerProcessIdentity::new(Uuid::from_u128(id), 7).unwrap()
}

pub(super) fn namespace() -> (tempfile::TempDir, PathBuf) {
    let root = tempfile::tempdir().unwrap();
    let path = root.path().join("ingress");
    std::fs::create_dir(&path).unwrap();
    std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o710)).unwrap();
    (root, path)
}

pub(super) async fn request(path: &std::path::Path, request: &str) -> (u16, String, String) {
    request_bytes(path, request.as_bytes()).await
}

async fn request_bytes(path: &std::path::Path, request: &[u8]) -> (u16, String, String) {
    tokio::time::timeout(Duration::from_secs(5), async {
        let mut stream = UnixStream::connect(path).await.unwrap();
        stream.write_all(request).await.unwrap();
        let mut bytes = Vec::new();
        stream.read_to_end(&mut bytes).await.unwrap();
        let response = String::from_utf8(bytes).unwrap();
        let (head, body) = response.split_once("\r\n\r\n").unwrap();
        (
            head.split_whitespace().nth(1).unwrap().parse().unwrap(),
            body.to_owned(),
            head.to_owned(),
        )
    })
    .await
    .unwrap()
}

fn gzip_bytes(body: &[u8]) -> Vec<u8> {
    let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
    encoder.write_all(body).unwrap();
    encoder.finish().unwrap()
}

fn dispatch_timing(head: &str) -> Option<serde_json::Value> {
    head.lines()
        .find_map(|line| line.strip_prefix("x-okou-runner-dispatch-timing: "))
        .map(|header| serde_json::from_str(header).expect("dispatch timing JSON"))
}

fn health_request(id: RunnerProcessIdentity, credential: &str) -> String {
    format!(
        "GET /runners/{}/control/health HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {credential}\r\n\r\n",
        id.runner_id()
    )
}

pub(super) fn dispatch_request(
    id: RunnerProcessIdentity,
    run: runner_types::ids::RunId,
    body: &str,
) -> String {
    format!(
        "POST /runners/{}/control/runs/{run}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
        id.runner_id(),
        body.len()
    )
}

#[tokio::test]
async fn dispatch_rejects_untrusted_routing_auth_and_bounded_body_without_custody() {
    use serde_json::json;
    let (_root, directory) = namespace();
    let id = identity(1);
    let runtime = IngressRuntime::start(directory.clone(), id, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, mut receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(4)), None);
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", id.runner_id()));
    let run_id = runner_types::ids::RunId::new_v4();
    let valid = json!({
        "runnerId": id.runner_id(), "heartbeatGeneration": id.heartbeat_generation(),
        "profile": "vm0/default", "notAfter": dispatch::now_ms() + 60_000,
        "executionContext": {"runId": run_id, "sandboxToken": "run-token", "firewallToken": "firewall-token", "prompt": "hello", "debugRun": false, "cliAgentType": "", "platformEnvironment": {}, "connectorRuntimeTargets": [],
            "startupInputs": {
                "memory": null,
                "contentBundles": {
                    "format": "tar-gzip-v1",
                    "skills": [],
                    "instructions": {
                        "sha256": "a".repeat(64),
                        "archiveBytes": 128,
                        "downloadUrl": "https://storage.example/instructions.tar.gz"
                    }
                }
            }
        }
    });
    let base = dispatch_request(id, run_id, &valid.to_string());
    for (bad, status) in [
        (base.replace(TOKEN, "bad-token"), 401),
        (base.replace(HOST, "other.example.org"), 404),
        (base.replace("/control/runs/", "/sandbox/runs/"), 404),
        (base.replace("/control/runs/", "/control%2fruns/"), 404),
        (
            base.replace("/dispatch HTTP", "/dispatch?query=1 HTTP"),
            404,
        ),
        (
            base.replace("Content-Type: application/json", "Content-Type: text/plain"),
            400,
        ),
        (
            base.replace(
                "Content-Type: application/json",
                "Content-Type: application/json\r\nContent-Encoding: br",
            ),
            400,
        ),
        (
            base.replace(
                "Content-Type: application/json",
                "Content-Type: application/json\r\nContent-Encoding: identity",
            ),
            400,
        ),
        (
            base.replace(
                "Content-Type: application/json",
                "Content-Type: application/json\r\nUpgrade: websocket",
            ),
            400,
        ),
        (
            base.replace(
                &format!("Content-Length: {}", valid.to_string().len()),
                "Content-Length: 4194305",
            ),
            413,
        ),
    ] {
        let (actual_status, _, head) = request(&socket, &bad).await;
        assert_eq!(actual_status, status);
        let timing = dispatch_timing(&head);
        if matches!(status, 400 | 413) {
            assert_eq!(timing, Some(json!({"runnerVersion": RUNNER_VERSION})));
        } else {
            assert!(timing.is_none());
        }
    }
    let mut invalids = vec!["{".to_owned()];
    for (key, value) in [
        ("runnerId", json!(identity(2).runner_id())),
        ("heartbeatGeneration", json!(8)),
        ("notAfter", json!(1)),
        ("notAfter", json!(dispatch::now_ms() + 120_000)),
    ] {
        let mut body = valid.clone();
        body[key] = value;
        invalids.push(body.to_string());
    }
    for (key, value) in [
        ("runId", json!(runner_types::ids::RunId::new_v4())),
        ("sandboxToken", json!("")),
        ("firewallToken", json!("")),
        ("platformEnvironment", json!(null)),
        (
            "startupInputs",
            json!({"memory":null,"contentBundles":{"format":"unknown","skills":[]}}),
        ),
    ] {
        let mut body = valid.clone();
        body["executionContext"][key] = value;
        invalids.push(body.to_string());
    }
    for body in invalids {
        let response = request(&socket, &dispatch_request(id, run_id, &body)).await;
        assert_eq!(response.0, 200);
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(&response.1).unwrap()["disposition"],
            "unknown"
        );
        let timing = dispatch_timing(&response.2).unwrap();
        assert!(timing["bodyReadMs"].as_f64().is_some_and(|ms| ms >= 0.0));
        assert!(
            timing["envelopeParseMs"]
                .as_f64()
                .is_some_and(|ms| ms >= 0.0)
        );
        assert!(timing.get("acceptanceMs").is_none());
    }
    assert!(matches!(
        receiver.try_recv(),
        Err(tokio::sync::mpsc::error::TryRecvError::Empty)
    ));
    runtime.shutdown().await;

    // A replacement process cannot answer for the previous generation's custody.
    let restarted =
        RunnerProcessIdentity::new(id.runner_id(), id.heartbeat_generation() + 1).unwrap();
    let runtime = IngressRuntime::start(directory, restarted, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, mut receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(4)), None);
    runtime.enable_dispatch(intake);
    let response = request(
        &socket,
        &dispatch_request(restarted, run_id, &valid.to_string()),
    )
    .await;
    let body: serde_json::Value = serde_json::from_str(&response.1).unwrap();
    assert_eq!(body["disposition"], "unknown");
    assert_eq!(
        body["heartbeatGeneration"],
        restarted.heartbeat_generation()
    );
    assert!(matches!(
        receiver.try_recv(),
        Err(tokio::sync::mpsc::error::TryRecvError::Empty)
    ));
    runtime.shutdown().await;
}

#[tokio::test]
async fn expired_http_replay_is_unknown_and_new_runs_still_enter_intake() {
    let (_root, directory) = namespace();
    let id = identity(1);
    let runtime = IngressRuntime::start(directory.clone(), id, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, mut receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(4)), None);
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", id.runner_id()));
    let run_id = runner_types::ids::RunId::new_v4();
    let deadline = dispatch::now_ms() + 60_000;
    let mut input = serde_json::json!({
        "runnerId": id.runner_id(), "heartbeatGeneration": id.heartbeat_generation(),
        "profile": "vm0/default", "notAfter": deadline,
        "executionContext": {"runId":run_id,"prompt":"hello","sandboxToken":"run-token","firewallToken":"firewall-token","debugRun": false, "cliAgentType":"","platformEnvironment":{},"connectorRuntimeTargets":[],
            "startupInputs": {
                "memory": null,
                "contentBundles": {
                    "format": "tar-gzip-v1",
                    "skills": [],
                    "instructions": {
                        "sha256": "a".repeat(64),
                        "archiveBytes": 128,
                        "downloadUrl": "https://storage.example/instructions.tar.gz"
                    }
                }
            }
        }
    });
    let original = dispatch_request(id, run_id, &input.to_string());
    let compressed = gzip_bytes(input.to_string().as_bytes());
    let mut sent = format!(
        "POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\n\r\n",
        id.runner_id(),
        compressed.len()
    )
    .into_bytes();
    sent.extend_from_slice(&compressed);
    let peer_socket = socket.clone();
    let sending = tokio::spawn(async move { request_bytes(&peer_socket, &sent).await });
    let owned = tokio::time::timeout(Duration::from_secs(5), receiver.recv())
        .await
        .unwrap()
        .unwrap();
    owned.settle(dispatch::Disposition::Accepted(Instant::now()));
    let response = sending.await.unwrap();
    assert_eq!(response.0, 200);
    assert!(response.2.contains("content-type: application/json"));
    assert!(response.2.contains("cache-control: no-store"));
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&response.1).unwrap(),
        serde_json::json!({
            "runnerId": id.runner_id(),
            "heartbeatGeneration": id.heartbeat_generation(),
            "runId": run_id,
            "disposition": "accepted"
        })
    );
    let timing = dispatch_timing(&response.2).unwrap();
    assert_eq!(timing["runnerVersion"], RUNNER_VERSION);
    assert!(
        timing["bodyGzipDecodeMs"]
            .as_f64()
            .is_some_and(|ms| ms >= 0.0)
    );
    let body_read = timing["bodyReadMs"].as_f64().unwrap();
    let envelope_parse = timing["envelopeParseMs"].as_f64().unwrap();
    let context_decode = timing["contextDecodeMs"].as_f64().unwrap();
    assert!(body_read >= 0.0 && envelope_parse >= 0.0 && context_decode >= 0.0);
    assert!(timing["acceptanceMs"].as_f64().unwrap() >= body_read);

    // An HTTP retry can observe custody but contributes no new parse or acceptance.
    let (status, body, head) = request(&socket, &original).await;
    assert_eq!(status, 200);
    assert_eq!(body, response.1);
    let timing = dispatch_timing(&head).unwrap();
    assert_eq!(timing["runnerVersion"], RUNNER_VERSION);
    assert!(timing["bodyReadMs"].as_f64().is_some_and(|ms| ms >= 0.0));
    for unavailable in ["envelopeParseMs", "contextDecodeMs", "acceptanceMs"] {
        assert!(timing.get(unavailable).is_none());
    }
    assert!(receiver.try_recv().is_err());
    // Drive the same expiry action used by the listener's periodic sweep at
    // the original deadline, while retaining the independent work owner.
    runtime.handler.dispatch.get().unwrap().expire(deadline);
    let response = request(&socket, &original).await;
    assert_eq!(response.0, 200);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&response.1).unwrap()["disposition"],
        "unknown"
    );
    assert!(receiver.try_recv().is_err());
    let fresh = runner_types::ids::RunId::new_v4();
    input["executionContext"]["runId"] = serde_json::json!(fresh);
    input["notAfter"] = serde_json::json!(deadline + 60_000);
    let next = dispatch_request(id, fresh, &input.to_string());
    let peer_socket = socket.clone();
    let sending = tokio::spawn(async move { request(&peer_socket, &next).await });
    let work = tokio::time::timeout(Duration::from_secs(5), receiver.recv())
        .await
        .unwrap()
        .unwrap();
    work.settle(dispatch::Disposition::Accepted(Instant::now()));
    drop(work);
    let response = sending.await.unwrap();
    assert_eq!(response.0, 200);
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&response.1).unwrap()["disposition"],
        "accepted"
    );
    drop(owned);
    runtime.shutdown().await;
}

#[test]
fn dispatch_gzip_accepts_one_complete_member_within_the_decoded_limit() {
    let body = vec![b' '; dispatch::MAX_BODY];
    let gzip = gzip_bytes(&body);
    assert_eq!(decode_dispatch_gzip(&gzip).unwrap(), body);
    assert_eq!(
        decode_dispatch_gzip(&gzip[..gzip.len() - 1]),
        Err(StatusCode::BAD_REQUEST)
    );
    let mut extra = gzip;
    extra.extend_from_slice(&gzip_bytes(b""));
    assert_eq!(decode_dispatch_gzip(&extra), Err(StatusCode::BAD_REQUEST));
    assert_eq!(
        decode_dispatch_gzip(&gzip_bytes(&vec![b' '; dispatch::MAX_BODY + 1])),
        Err(StatusCode::PAYLOAD_TOO_LARGE)
    );
}

#[tokio::test]
async fn dispatch_bounds_chunked_bodies_even_without_content_length() {
    let (_root, directory) = namespace();
    let id = identity(1);
    let runtime = IngressRuntime::start(directory.clone(), id, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, mut receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(4)), None);
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", id.runner_id()));
    let run_id = runner_types::ids::RunId::new_v4();
    let mut stream = UnixStream::connect(&socket).await.unwrap();
    stream.write_all(format!("POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n{:x}\r\n", id.runner_id(), dispatch::MAX_BODY+1).as_bytes()).await.unwrap();
    let body = vec![b' '; dispatch::MAX_BODY + 1];
    // Early rejection may close the writer after the limit is crossed.
    let _ = stream.write_all(&body).await;
    let _ = stream.write_all(b"\r\n0\r\n\r\n").await;
    let mut response = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), stream.read_to_end(&mut response))
        .await
        .unwrap()
        .unwrap();
    assert!(
        String::from_utf8(response)
            .unwrap()
            .starts_with("HTTP/1.1 413")
    );
    assert!(matches!(
        receiver.try_recv(),
        Err(tokio::sync::mpsc::error::TryRecvError::Empty)
    ));
    runtime.shutdown().await;
}

#[tokio::test]
async fn dispatch_body_timing_distinguishes_one_and_multiple_data_frames() {
    let (_root, directory) = namespace();
    let id = identity(1);
    let runtime = IngressRuntime::start(directory.clone(), id, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, _receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(1)), None);
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", id.runner_id()));
    let run_id = runner_types::ids::RunId::new_v4();
    let head = format!(
        "POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n",
        id.runner_id()
    );
    for (wire_body, multiple) in [
        ("1\r\n{\r\n0\r\n\r\n", false),
        ("1\r\n{\r\n1\r\n \r\n0\r\n\r\n", true),
    ] {
        // The data frames carry deliberately invalid JSON so no work is queued.
        let (status, _, headers) = request(&socket, &format!("{head}{wire_body}")).await;
        assert_eq!(status, 200);
        let timing = dispatch_timing(&headers).unwrap();
        let total = timing["bodyReadMs"].as_f64().unwrap();
        let first = timing["bodyFirstFrameMs"].as_f64().unwrap();
        let remainder = timing["bodyFirstToLastFrameMs"].as_f64().unwrap();
        assert!(first >= 0.0 && total >= first && total >= remainder);
        if multiple {
            assert!(remainder > 0.0);
        } else {
            assert_eq!(remainder, 0.0);
        }
    }
    runtime.shutdown().await;
}

#[tokio::test]
async fn incomplete_dispatch_body_times_out_and_releases_its_transaction_slot() {
    let (_root, directory) = namespace();
    let id = identity(1);
    let runtime = IngressRuntime::start(directory.clone(), id, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    let (intake, _receiver) =
        dispatch::DispatchIntake::new(Arc::new(tokio::sync::Semaphore::new(1)), None);
    runtime.enable_dispatch(intake);
    let socket = directory.join(format!("{}.sock", id.runner_id()));
    let run_id = runner_types::ids::RunId::new_v4();
    let mut stream = UnixStream::connect(&socket).await.unwrap();
    stream.write_all(format!("POST /runners/{}/control/runs/{run_id}/dispatch HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Type: application/json\r\nContent-Length: 2\r\nExpect: 100-continue\r\n\r\n", id.runner_id()).as_bytes()).await.unwrap();
    let mut interim = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), async {
        while !interim.ends_with(b"\r\n\r\n") {
            interim.push(stream.read_u8().await.unwrap());
        }
    })
    .await
    .unwrap();
    assert!(
        String::from_utf8(interim)
            .unwrap()
            .starts_with("HTTP/1.1 100")
    );
    // 100 Continue proves the real body read is armed; only its timer phase uses virtual time.
    raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(6)).await;
    let mut response = Vec::new();
    tokio::time::timeout(Duration::from_secs(5), stream.read_to_end(&mut response))
        .await
        .unwrap()
        .unwrap();
    let response = String::from_utf8(response).unwrap();
    assert!(response.starts_with("HTTP/1.1 408"));
    let timing = dispatch_timing(&response).unwrap();
    assert!(timing["bodyReadMs"].is_number());
    assert!(timing.get("bodyFirstFrameMs").is_none());
    assert!(timing.get("bodyFirstToLastFrameMs").is_none());
    assert_eq!(
        request(&socket, &dispatch_request(id, run_id, "{")).await.0,
        200,
        "the sole shared slot must be available again"
    );
    runtime.shutdown().await;
}

#[tokio::test]
async fn unix_health_uses_official_service_auth_and_routes_are_disjoint() {
    let (_root, directory) = namespace();
    let first = IngressRuntime::start(
        directory.clone(),
        identity(1),
        HOST.into(),
        TOKEN,
        RUNNER_VERSION,
    )
    .await
    .unwrap();
    let second = IngressRuntime::start(
        directory.clone(),
        identity(2),
        HOST.into(),
        TOKEN,
        RUNNER_VERSION,
    )
    .await
    .unwrap();
    let first_path = directory.join(format!("{}.sock", identity(1).runner_id()));
    let second_path = directory.join(format!("{}.sock", identity(2).runner_id()));
    let token = TOKEN;
    let valid = health_request(identity(1), token);
    let sandbox = "sandbox/runs/00000000-0000-0000-0000-00000000abcd/app-state/00000000-0000-0000-0000-00000000cdef";
    let (status, body, _) = request(&first_path, &valid).await;
    assert_eq!(status, 200);
    assert_eq!(body, "ok");
    assert_eq!(
        request(&second_path, &health_request(identity(2), token))
            .await
            .0,
        200
    );
    for (bad, expected) in [
        (
            valid.replace(token, &format!("vm0_official_{}", "f".repeat(64))),
            401,
        ),
        (
            valid.replace(&format!("Authorization: Bearer {token}\r\n"), ""),
            401,
        ),
        (valid.replace(HOST, "other.example.org"), 404),
        (
            valid.replace("control/health", "sandbox/control/health"),
            404,
        ),
        (valid.replace("control/health", "control%2fhealth"), 404),
        (valid.replace("control/health", sandbox), 401),
        (
            valid.replace("control/health", &sandbox.replace("abcd", "ABCD")),
            404,
        ),
        (
            valid.replace("control/health", &sandbox.replace("cdef", "CDEF")),
            404,
        ),
        (
            valid
                .replace(
                    "control/health",
                    "control/runs/00000000-0000-0000-0000-00000000abcd/wss-ticket",
                )
                .replace(TOKEN, "wrong-token"),
            404,
        ),
        (
            valid.replace("control/health", "sandbox/../control/health"),
            404,
        ),
        (
            valid.replace(
                "control/health",
                "sandbox/runs/00000000-0000-0000-0000-000000000001/dispatch",
            ),
            404,
        ),
        (
            valid.replace("control/health", "control/health?query=1"),
            404,
        ),
        (valid.replacen("GET", "POST", 1), 405),
        (
            valid.replace("\r\n\r\n", "\r\nUpgrade: websocket\r\n\r\n"),
            400,
        ),
        (
            valid.replace("\r\n\r\n", "\r\nContent-Length: 1\r\n\r\nx"),
            400,
        ),
    ] {
        let (status, body, _) = request(&first_path, &bad).await;
        assert_eq!(status, expected, "{bad}");
        assert!(body.is_empty());
    }
    assert_eq!(
        request(&first_path, &health_request(identity(2), token))
            .await
            .0,
        404
    );
    first.shutdown().await;
    second.shutdown().await;
    assert_eq!(std::fs::read_dir(directory).unwrap().count(), 0);
}

#[tokio::test]
async fn shutdown_joins_connections_and_service_auth_survives_runner_restart() {
    let (_root, directory) = namespace();
    let first = IngressRuntime::start(
        directory.clone(),
        identity(1),
        HOST.into(),
        TOKEN,
        RUNNER_VERSION,
    )
    .await
    .unwrap();
    let path = directory.join(format!("{}.sock", identity(1).runner_id()));
    let mut slow = UnixStream::connect(&path).await.unwrap();
    slow.write_all(b"GET ").await.unwrap();
    first.shutdown().await;
    assert!(!path.exists());
    let mut buffer = [0u8; 32];
    let closed = tokio::time::timeout(Duration::from_secs(5), slow.read(&mut buffer))
        .await
        .unwrap();
    assert!(matches!(closed, Ok(0) | Err(_)));
    let restarted = RunnerProcessIdentity::new(identity(1).runner_id(), 8).unwrap();
    let second = IngressRuntime::start(directory, restarted, HOST.into(), TOKEN, RUNNER_VERSION)
        .await
        .unwrap();
    assert_eq!(
        request(&path, &health_request(restarted, TOKEN)).await.0,
        200
    );
    second.shutdown().await;
}

#[tokio::test]
async fn unsafe_namespace_or_noncanonical_host_fails_ingress_startup() {
    let (_root, directory) = namespace();
    std::fs::set_permissions(&directory, std::fs::Permissions::from_mode(0o777)).unwrap();
    assert!(
        IngressRuntime::start(
            directory.clone(),
            identity(1),
            HOST.into(),
            TOKEN,
            RUNNER_VERSION
        )
        .await
        .is_err()
    );
    assert_eq!(std::fs::read_dir(&directory).unwrap().count(), 0);
    std::fs::set_permissions(&directory, std::fs::Permissions::from_mode(0o710)).unwrap();
    for hostname in [
        "localhost",
        "127.0.0.1",
        "runner.internal",
        "Runner.example.org",
        "runner.example.org:443",
    ] {
        assert!(
            IngressRuntime::start(
                directory.clone(),
                identity(1),
                hostname.into(),
                TOKEN,
                RUNNER_VERSION
            )
            .await
            .is_err()
        );
        assert_eq!(std::fs::read_dir(&directory).unwrap().count(), 0);
    }
}

#[tokio::test]
async fn public_health_requires_successful_bounded_ok_response() {
    use httpmock::{Method::GET, MockServer};

    let server = MockServer::start_async().await;
    let client = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(HEALTH_TIMEOUT)
        .build()
        .unwrap();
    let health = IngressHandler::new(identity(1), HOST.into(), TOKEN, RUNNER_VERSION);
    let path = format!("/runners/{}/control/health", identity(1).runner_id());
    for (status, body, accepted) in [
        (200, "ok".into(), true),
        (401, String::new(), false),
        (302, "ok".into(), false),
        (200, "no".into(), false),
        (200, " ".repeat(MAX_HEALTH_RESPONSE_BYTES + 1), false),
    ] {
        let mock = server
            .mock_async(|when, then| {
                when.method(GET)
                    .path(&path)
                    .header("authorization", format!("Bearer {TOKEN}"));
                then.status(status).body(body);
            })
            .await;
        assert_eq!(
            health.check(&client, &server.url(&path)).await.is_ok(),
            accepted
        );
        mock.assert_async().await;
        mock.delete_async().await;
    }
}
