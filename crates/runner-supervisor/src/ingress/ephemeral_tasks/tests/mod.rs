use std::{collections::BTreeMap, path::PathBuf};

use runner_host::runner_process_identity::RunnerProcessIdentity;
use serde_json::{Value, json};
use tokio::io::AsyncWriteExt;
use tokio::net::UnixStream;
use uuid::Uuid;

use super::*;
use crate::ingress::test_support::{HOST, RUNNER_VERSION, TOKEN};
use crate::ingress::{
    HEARTBEAT_GENERATION_HEADER, IngressRuntime,
    tests::{namespace, request},
};

const TASK_ID: &str = "550e8400-e29b-41d4-a716-446655440000";

fn payload() -> Value {
    json!({
        "taskId": TASK_ID, "limits": {"timeoutMs": 1000},
        "workload": {"argv": ["/usr/bin/true"]},
    })
}

struct Ingress {
    _root: tempfile::TempDir,
    runtime: IngressRuntime,
    identity: RunnerProcessIdentity,
    socket: PathBuf,
    rx: mpsc::Receiver<EphemeralSubmission>,
}

impl Ingress {
    async fn start() -> Self {
        let (root, directory) = namespace();
        let identity = RunnerProcessIdentity::new(Uuid::from_u128(8), 7).unwrap();
        let runtime = IngressRuntime::start(
            directory.clone(),
            identity,
            HOST.into(),
            TOKEN,
            RUNNER_VERSION,
        )
        .await
        .unwrap();
        let (intake, rx) = EphemeralTaskIntake::new();
        runtime.enable_ephemeral_tasks(intake);
        let socket = directory.join(format!("{}.sock", identity.runner_id()));
        Self {
            _root: root,
            runtime,
            identity,
            socket,
            rx,
        }
    }

    fn post(&self, body: &Value) -> String {
        let body = body.to_string();
        format!(
            "POST /runners/{}/control/ephemeral-tasks HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\n{HEARTBEAT_GENERATION_HEADER}: 7\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
            self.identity.runner_id(),
            body.len(),
        )
    }
}

#[tokio::test]
async fn enforces_framing_authority_generation_and_prefight_before_intake() {
    let mut ingress = Ingress::start().await;
    let valid = ingress.post(&payload());
    for (raw, status) in [
        (valid.replace(HOST, "other.example.org"), 404),
        (valid.replace(TOKEN, "wrong"), 401),
        (valid.replacen("POST ", "GET ", 1), 405),
        (
            valid.replace(
                &format!("{HEARTBEAT_GENERATION_HEADER}: 7"),
                &format!("{HEARTBEAT_GENERATION_HEADER}: 6"),
            ),
            409,
        ),
        (
            valid.replace("Content-Type:", "Content-Encoding: gzip\r\nContent-Type:"),
            400,
        ),
        (
            valid.replace(
                &format!("Content-Length: {}", payload().to_string().len()),
                &format!("Content-Length: {}", MAX_BODY + 1),
            ),
            413,
        ),
    ] {
        assert_eq!(request(&ingress.socket, &raw).await.0, status);
    }

    let mut invalid = payload();
    invalid["workload"]["argv"] = json!(["relative-program"]);
    assert_eq!(
        request(&ingress.socket, &ingress.post(&invalid)).await.0,
        400
    );

    for invalid_rule in [
        json!({"scheme": "https", "host": "chatgpt.com", "methods": ["GET"]}),
        json!({"scheme": "https", "host": "chatgpt.com", "methods": ["GET"], "pathPrefixes": []}),
        json!({"scheme": "https", "host": "chatgpt.com", "methods": ["GET"], "exactPaths": []}),
        json!({
            "scheme": "https", "host": "chatgpt.com", "methods": ["GET"],
            "exactPaths": ["/backend-api/wham/../usage"],
        }),
    ] {
        let mut bad_egress = payload();
        bad_egress["egress"] = json!({"rules": [invalid_rule]});
        assert_eq!(
            request(&ingress.socket, &ingress.post(&bad_egress)).await.0,
            400
        );
    }
    let mut exact_only = payload();
    exact_only["egress"] = json!({"rules": [{
        "scheme": "https",
        "host": "chatgpt.com",
        "methods": ["GET"],
        "exactPaths": ["/backend-api/wham/usage"],
        "injectHeaders": {"Authorization": "Bearer fixture", "ChatGPT-Account-Id": "acct-1"},
        "stripHeaders": ["cookie"],
    }]});
    let raw_exact = ingress.post(&exact_only);
    let exact_response = request(&ingress.socket, &raw_exact);
    tokio::pin!(exact_response);
    let exact_status = tokio::select! {
        (status, _, _) = &mut exact_response => status,
        submission = ingress.rx.recv() => {
            assert!(submission.unwrap().reply.send(TaskOutcome::Busy).is_ok());
            exact_response.await.0
        }
    };
    assert_eq!(exact_status, 429);

    let mut oversized = payload();
    oversized["workload"]["files"] = json!([{
        "path": "config", "contentBase64": "A".repeat(64 * 1024), "mode": 0o600,
    }]);
    assert_eq!(
        request(&ingress.socket, &ingress.post(&oversized)).await.0,
        413
    );

    let mut oversized_rules = payload();
    oversized_rules["egress"] = json!({"rules": [{
        "scheme": "https", "host": "api.example.com", "methods": ["GET"], "pathPrefixes": ["/"],
        "injectHeaders": (0..8).map(|i| (format!("X-Fixture-{i}"), "x".repeat(8192)))
            .collect::<BTreeMap<_, _>>(),
    }]});
    assert_eq!(
        request(&ingress.socket, &ingress.post(&oversized_rules))
            .await
            .0,
        413
    );
    assert!(matches!(
        ingress.rx.try_recv(),
        Err(mpsc::error::TryRecvError::Empty)
    ));
    ingress.runtime.shutdown().await;
}

#[tokio::test]
async fn validates_egress_hostnames_against_the_addon_contract() {
    #[derive(serde::Deserialize)]
    struct HostnameCases {
        accepted: BTreeMap<String, String>,
        rejected: BTreeMap<String, String>,
    }

    let cases: HostnameCases = serde_json::from_str(include_str!(
        "../../../../../runner/mitm-addon/tests/fixtures/ephemeral_egress_hostnames.json"
    ))
    .unwrap();
    let mut ingress = Ingress::start().await;
    for (expected_valid, hosts) in [(true, cases.accepted), (false, cases.rejected)] {
        for (name, host) in hosts {
            let mut task = payload();
            task["egress"] = json!({"rules": [{
                "scheme": "https", "host": host, "methods": ["GET"], "pathPrefixes": ["/"],
            }]});
            let raw = ingress.post(&task);
            let response = request(&ingress.socket, &raw);
            tokio::pin!(response);
            let status = tokio::select! {
                (status, _, _) = &mut response => status,
                submission = ingress.rx.recv() => {
                    assert!(expected_valid, "invalid hostname reached intake: {name}");
                    assert!(submission.unwrap().reply.send(TaskOutcome::Busy).is_ok());
                    response.await.0
                }
            };
            assert_eq!(status, if expected_valid { 429 } else { 400 }, "{name}");
        }
    }
    assert!(matches!(
        ingress.rx.try_recv(),
        Err(mpsc::error::TryRecvError::Empty)
    ));
    ingress.runtime.shutdown().await;
}

#[tokio::test]
async fn saturated_or_closed_intake_sheds_calls_and_http_disconnect_cancels() {
    let mut ingress = Ingress::start().await;
    let raw = ingress.post(&payload());
    let mut disconnected = UnixStream::connect(&ingress.socket).await.unwrap();
    disconnected.write_all(raw.as_bytes()).await.unwrap();
    let first = tokio::time::timeout(Duration::from_secs(2), ingress.rx.recv())
        .await
        .unwrap()
        .unwrap();
    drop(disconnected);
    let mut connections = Vec::new();
    for _ in 0..MAX_PENDING_REQUESTS {
        let mut stream = UnixStream::connect(&ingress.socket).await.unwrap();
        stream.write_all(raw.as_bytes()).await.unwrap();
        connections.push(stream);
    }
    tokio::time::timeout(Duration::from_secs(2), async {
        while ingress.rx.len() < MAX_PENDING_REQUESTS {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(request(&ingress.socket, &raw).await.0, 429);
    tokio::time::timeout(Duration::from_secs(2), first.cancel.cancelled())
        .await
        .unwrap();
    reject_queued(ingress.rx).await;
    assert_eq!(request(&ingress.socket, &raw).await.0, 503);
    drop(connections);
    ingress.runtime.shutdown().await;
}

#[tokio::test]
async fn reports_task_outcomes_with_no_store_for_results() {
    let mut ingress = Ingress::start().await;
    let raw = ingress.post(&payload());
    let completed = json!({
        "taskId": TASK_ID, "status": "timed_out", "exitCode": null,
        "stdout": "result", "stderr": "", "stdoutTruncated": false, "stderrTruncated": true,
        "files": [],
        "egress": {
            "requests": [{
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/rate-limit-reset-credits",
                "status": 429,
                "retryAfterSeconds": 120
            }],
            "requestsTruncated": false,
            "deniedCount": 0
        }
    });
    for (outcome, expected_status) in [
        (
            TaskOutcome::Completed(serde_json::from_value(completed.clone()).unwrap()),
            200,
        ),
        (TaskOutcome::Failed, 500),
        (TaskOutcome::Busy, 429),
        (TaskOutcome::Unavailable, 503),
    ] {
        let (response, ()) = tokio::join!(request(&ingress.socket, &raw), async {
            let admitted = tokio::time::timeout(Duration::from_secs(2), ingress.rx.recv())
                .await
                .unwrap()
                .unwrap();
            assert_eq!(admitted.request.task_id().to_string(), TASK_ID);
            assert!(admitted.reply.send(outcome).is_ok());
        },);
        let (status, body, head) = response;
        assert_eq!(status, expected_status);
        if status == 200 {
            assert!(head.contains("cache-control: no-store"));
            assert_eq!(serde_json::from_str::<Value>(&body).unwrap(), completed);
        }
    }
    ingress.runtime.shutdown().await;
}
