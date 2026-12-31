use super::*;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_types::types::SubscriptionUsageIdentity;
use sandbox::Sandbox;
use sandbox_mock::MockSandbox;
use std::collections::HashMap;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio_util::task::AbortOnDropHandle;

struct Assigned {
    harness: Harness,
    guard: crate::telemetry::Guard,
}

fn assigned(server: &MockServer) -> Assigned {
    assigned_at(&server.base_url(), &CancellationToken::new())
}

fn assigned_at(origin: &str, hard_cancel: &CancellationToken) -> Assigned {
    let (incoming, receiver) = mpsc::channel(1);
    let cancelled = CancellationToken::new();
    let run_id = runner_types::ids::RunId::new_v4();
    let mut sandbox = MockSandbox::new("assigned-sandbox")
        .with_guest_rpc(Arc::new(Acceptor(Mutex::new(receiver))));
    sandbox.bind_run_control(&run_id.to_string()).unwrap();
    let mut context = crate::test_fixtures::execution_context::execution_context_for_test(run_id);
    context.cli_agent_type = "pi".into();
    context.subscription_usage_identity = Some(SubscriptionUsageIdentity {
        user_id: "assigned-user".into(),
        org_id: "org".into(),
        provider_type: Some("codex-oauth-token".into()),
        account_id: None,
    });
    let mut runtime = Runtime::new(None);
    let (sink, guard) =
        crate::telemetry::Sink::new(origin, "host-token", "dev", "session".into()).unwrap();
    runtime.telemetry = Some(sink);
    let run = runtime
        .install(&sandbox, &context, &cancelled, hard_cancel)
        .unwrap();
    assert!(run.telemetry_enabled());
    Assigned {
        harness: Harness {
            run_id,
            run: Some(run),
            incoming,
            cancelled,
            lifecycle: CancellationToken::new(),
        },
        guard,
    }
}

async fn request(h: &Harness, params: Value) -> DuplexStream {
    request_with_budget(h, params, 15_000).await
}

async fn request_with_budget(h: &Harness, params: Value, remaining_ms: u64) -> DuplexStream {
    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        json!({"version":1, "method":"run.telemetry", "params":params, "remaining_ms":remaining_ms})
            .to_string()
            .as_bytes(),
    )
    .await;
    guest
}

async fn submit(h: &Harness, params: Value) -> Vec<Value> {
    frames(request(h, params).await).await
}

/// Minimal path-aware loopback Axiom ingest server that can gate the first POST
/// to `gated_path` on a oneshot channel while answering all other POSTs immediately.
struct GatedAxiomServer {
    origin: String,
    delivered: Arc<std::sync::Mutex<HashMap<String, Vec<Vec<Value>>>>>,
    shutdown: CancellationToken,
    task: AbortOnDropHandle<()>,
}

impl GatedAxiomServer {
    async fn spawn(
        gated_path: &'static str,
    ) -> (Self, oneshot::Receiver<Vec<Value>>, oneshot::Sender<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin = format!("http://{}", listener.local_addr().unwrap());
        let delivered: Arc<std::sync::Mutex<HashMap<String, Vec<Vec<Value>>>>> =
            Arc::new(std::sync::Mutex::new(HashMap::new()));
        let (first_seen_tx, first_seen_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let shutdown = CancellationToken::new();
        let task_shutdown = shutdown.clone();
        let task_delivered = Arc::clone(&delivered);
        let task = tokio::spawn(async move {
            let mut first_seen = Some(first_seen_tx);
            let mut release = Some(release_rx);
            let mut handlers = tokio::task::JoinSet::new();
            loop {
                let accept = tokio::select! {
                    () = task_shutdown.cancelled() => break,
                    accepted = listener.accept() => accepted,
                };
                let Ok((mut stream, _)) = accept else {
                    break;
                };
                let (path, rows) = match read_http_post(&mut stream).await {
                    Some(parsed) => parsed,
                    None => continue,
                };
                let is_gated = path == gated_path && first_seen.is_some();
                let seen_tx = if is_gated { first_seen.take() } else { None };
                let wait_rx = if is_gated { release.take() } else { None };
                let store = Arc::clone(&task_delivered);
                handlers.spawn(async move {
                    if let Some(tx) = seen_tx {
                        let _ = tx.send(rows.clone());
                    }
                    if let Some(rx) = wait_rx {
                        let _ = rx.await;
                    }
                    let count = rows.len();
                    store.lock().unwrap().entry(path).or_default().push(rows);
                    let body = json!({"ingested": count, "failed": 0}).to_string();
                    let response = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(response.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
            while handlers.join_next().await.is_some() {}
        });
        (
            Self {
                origin,
                delivered,
                shutdown,
                task: AbortOnDropHandle::new(task),
            },
            first_seen_rx,
            release_tx,
        )
    }

    async fn stop(self) -> HashMap<String, Vec<Vec<Value>>> {
        self.shutdown.cancel();
        let _ = self.task.await;
        std::mem::take(&mut *self.delivered.lock().unwrap())
    }
}

async fn read_http_post(stream: &mut tokio::net::TcpStream) -> Option<(String, Vec<Value>)> {
    let mut raw = Vec::new();
    let mut buf = [0u8; 8192];
    let header_end = loop {
        let n = stream.read(&mut buf).await.ok()?;
        if n == 0 {
            return None;
        }
        raw.extend_from_slice(&buf[..n]);
        if let Some(pos) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
    };
    let headers = String::from_utf8_lossy(&raw[..header_end]);
    let mut lines = headers.lines();
    let path = lines.next()?.split_whitespace().nth(1)?.to_owned();
    let content_len = lines
        .find_map(|line| {
            let (name, value) = line.split_once(':')?;
            name.eq_ignore_ascii_case("content-length")
                .then(|| value.trim().parse::<usize>().ok())
                .flatten()
        })
        .unwrap_or(0);
    let body_start = header_end + 4;
    while raw.len() < body_start + content_len {
        let n = stream.read(&mut buf).await.ok()?;
        if n == 0 {
            return None;
        }
        raw.extend_from_slice(&buf[..n]);
    }
    let rows: Vec<Value> =
        serde_json::from_slice(&raw[body_start..body_start + content_len]).ok()?;
    Some((path, rows))
}

#[tokio::test]
async fn non_debug_assignment_stamps_identity_and_routes_only_known_fields() {
    let server = MockServer::start_async().await;
    let Assigned { harness: h, guard } = assigned(&server);
    let time = "2026-12-10T01:02:03Z";
    let metrics = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/ingest/vm0-sandbox-telemetry-metrics-dev")
                .header("authorization", "Bearer host-token")
                .json_body(json!([{
                    "_time":time, "cpu":2.5, "mem_used":101, "mem_total":1024,
                    "rootfs_available_bytes":0, "rootfs_used_bytes":40, "rootfs_total_bytes":40,
                    "rootfs_total_inodes":10, "rootfs_available_inodes":4, "rootfs_used_inodes":6, "userId":"assigned-user", "runId":h.run_id
                }]));
            then.status(200).json_body(json!({"ingested":1,"failed":0}));
        })
        .await;
    let operations = server.mock_async(|when, then| {
        when.method(POST).path("/v1/ingest/vm0-sandbox-op-log-dev")
            .json_body(json!([{
                "_time":time, "source":"sandbox", "sandbox_type":"runner", "framework":"pi",
                "user_id":"assigned-user", "run_id":h.run_id, "subscription_provider_type":"codex-oauth-token",
                "op_type":"init_total","duration_ms":10,"success":true,"runner_startup_path":"cold"
            }]));
        then.status(200).json_body(json!({"ingested":1,"failed":0}));
    }).await;
    let ack = vec![json!({"type":"result","data":{"ingested":true}})];
    assert_eq!(
        submit(
            &h,
            json!({"metrics":[{
                "ts":time,"cpu":2.5,"mem_used":101,"mem_total":1024,
                "rootfs":{"available_bytes":0,"used_bytes":40,"total_bytes":40,
                          "used_inodes":6,"available_inodes":4,"total_inodes":10,"other":1},
                "home":{"used_bytes":42},"userId":"spoof","runId":"other"
            }]})
        )
        .await,
        ack
    );
    assert_eq!(
        submit(
            &h,
            json!({"sandboxOperations":[{
                "ts":time,"action_type":"init_total","duration_ms":10,"success":true,
                "runner_startup_path":"cold","source":"spoof","user_id":"other"
            }]})
        )
        .await,
        ack
    );
    // Shutting down the per-Run RPC dispatcher must not drop already-enqueued batches.
    h.shutdown().await;
    guard.shutdown().await;
    metrics.assert_calls_async(1).await;
    operations.assert_calls_async(1).await;
}

#[tokio::test]
async fn ordinary_batches_acknowledge_while_axiom_stalls_and_coalesce_on_drain() {
    let (server, first_seen, release) =
        GatedAxiomServer::spawn("/v1/ingest/vm0-sandbox-telemetry-system-dev").await;
    let Assigned { harness: h, guard } = assigned_at(&server.origin, &CancellationToken::new());
    let ack = vec![json!({"type":"result","data":{"ingested":true}})];

    assert_eq!(submit(&h, json!({"systemLog":"first"})).await, ack);
    // Let the spawned ingest worker dequeue the batch before advancing its 1 s flush timer.
    tokio::task::yield_now().await;
    raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(1)).await;
    let first_batch = first_seen.await.unwrap();
    assert_eq!(first_batch.len(), 1);
    assert_eq!(first_batch[0]["log"], "first");

    // While the first systemLog HTTP POST is blocked in flight, subsequent ordinary RPCs
    // across all three destinations must acknowledge immediately without waiting on Axiom.
    assert_eq!(submit(&h, json!({"systemLog":"second"})).await, ack);
    assert_eq!(submit(&h, json!({"systemLog":"third"})).await, ack);
    assert_eq!(
        submit(
            &h,
            json!({"metrics":[{"ts":"2026-12-10T01:02:03Z","cpu":1.0,"mem_used":10,"mem_total":100}]})
        )
        .await,
        ack
    );
    assert_eq!(
        submit(
            &h,
            json!({"sandboxOperations":[{"ts":"2026-12-10T01:02:03Z","action_type":"completion_api_call","duration_ms":42,"success":true}]})
        )
        .await,
        ack
    );

    // Guest exit and per-Run RPC teardown complete before Axiom responds.
    h.shutdown().await;
    release.send(()).unwrap();
    guard.shutdown().await;

    let delivered = server.stop().await;
    let system_batches = &delivered["/v1/ingest/vm0-sandbox-telemetry-system-dev"];
    assert_eq!(system_batches.len(), 2);
    assert_eq!(system_batches[1].len(), 2);
    assert_eq!(system_batches[1][0]["log"], "second");
    assert_eq!(system_batches[1][1]["log"], "third");
    assert_eq!(
        delivered["/v1/ingest/vm0-sandbox-telemetry-metrics-dev"]
            .iter()
            .flatten()
            .count(),
        1
    );
    assert_eq!(
        delivered["/v1/ingest/vm0-sandbox-op-log-dev"]
            .iter()
            .flatten()
            .count(),
        1
    );
}

#[tokio::test]
async fn cooperative_cancel_preserves_in_flight_evidence_and_final_logs() {
    let (release, wait) = tokio::sync::oneshot::channel();
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::WaitThenRespond {
            release: wait,
            response: json_response("200 OK", r#"{"ingested":2,"failed":0}"#),
        },
        RawHttpAction::Respond(json_response("200 OK", r#"{"ingested":1,"failed":0}"#)),
    ])
    .await;
    let Assigned { harness: h, guard } = assigned_at(&server.url(), &CancellationToken::new());
    let pending = request(&h, json!({"oomEvidence":evidence()})).await;
    server.next_request("evidence upload").await;
    h.cancelled.cancel();
    release.send(()).unwrap();
    assert_eq!(
        frames(pending).await,
        [json!({"type":"result","data":{"oomEvidenceVersion":1}})]
    );
    assert_eq!(
        submit(&h, json!({"systemLog":"final log"})).await,
        [json!({"type":"result","data":{"ingested":true}})]
    );
    h.shutdown().await;
    guard.shutdown().await;
    assert!(
        server
            .next_request("final log upload")
            .await
            .contains("final log")
    );
    server.assert_finished().await;
}

#[tokio::test]
async fn hard_cancel_interrupts_an_oom_evidence_upload_during_cooperative_shutdown() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::WaitForDisconnect]).await;
    let (post, events) = tracing_test_support::capture_current_thread_events(async {
        let hard_cancel = CancellationToken::new();
        let Assigned { harness: h, guard } = assigned_at(&server.url(), &hard_cancel);
        h.cancelled.cancel();
        let pending = request(&h, json!({"oomEvidence":evidence()})).await;
        let post = server.next_request("evidence upload").await;
        hard_cancel.cancel();
        closed(pending).await;
        h.shutdown().await;
        guard.shutdown().await;
        post
    })
    .await;
    server.assert_finished().await;
    let body = post.split_once("\r\n\r\n").unwrap().1;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-telemetry-metrics");
    assert_eq!(fields["delivery_mode"], "receipt_required");
    assert_eq!(fields["failure"], "Interrupted");
    assert_eq!(fields["outcome"], "unconfirmed");
    assert_eq!(fields["event_count"], "2");
    assert_eq!(fields["body_bytes"], body.len().to_string());
}

#[tokio::test]
async fn queued_http_timeout_reports_one_unconfirmed_batch_without_blocking_guest() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::Stall]).await;
    let (body_bytes, events) = tracing_test_support::capture_current_thread_events(async {
        let Assigned { harness: h, guard } = assigned_at(&server.url(), &CancellationToken::new());
        let row = json!({"ts":"2026-12-10T01:02:03Z","action_type":"cli_execution","duration_ms":37,"success":true});
        assert_eq!(
            submit(&h, json!({"sandboxOperations":[row,row]})).await,
            [json!({"type":"result","data":{"ingested":true}})]
        );
        // Let the spawned ingest worker dequeue the batch, trigger the 1 s flush,
        // observe the POST, then expire Axiom's 10 s HTTP timeout.
        tokio::task::yield_now().await;
        raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(1)).await;
        let post = server.next_request("operation batch").await;
        assert!(post.starts_with("POST /v1/ingest/vm0-sandbox-op-log-dev "));
        let body = post.split_once("\r\n\r\n").unwrap().1;
        assert_eq!(serde_json::from_str::<Vec<Value>>(body).unwrap().len(), 2);
        raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(11)).await;
        h.shutdown().await;
        guard.shutdown().await;
        body.len()
    })
    .await;
    server.cancel_and_reap().await;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-op-log");
    assert_eq!(fields["delivery_mode"], "queued");
    assert_eq!(fields["outcome"], "unconfirmed");
    assert_eq!(fields["event_count"], "2");
    assert_eq!(fields["body_bytes"], body_bytes.to_string());
    assert!(fields["failure"].contains("timeout: true"));
    for private in [
        "host-token",
        "assigned-user",
        "cli_execution",
        "/v1/ingest/",
    ] {
        assert!(fields.values().all(|field| !field.contains(private)));
    }
}

#[tokio::test]
async fn oom_evidence_deadline_accounts_for_interrupted_batch() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::Stall]).await;
    let (body_bytes, events) = tracing_test_support::capture_current_thread_events(async {
        let Assigned { harness: h, guard } = assigned_at(&server.url(), &CancellationToken::new());
        let pending = request_with_budget(&h, json!({"oomEvidence":evidence()}), 3_000).await;
        let post = server.next_request("evidence batch").await;
        assert!(post.starts_with("POST /v1/ingest/vm0-sandbox-telemetry-metrics-dev "));
        let body = post.split_once("\r\n\r\n").unwrap().1;
        assert_eq!(serde_json::from_str::<Vec<Value>>(body).unwrap().len(), 2);
        raw_http_test_support::clock::advance_timer_phase(Duration::from_millis(2_100)).await;
        assert_eq!(
            frames(pending).await,
            [json!({"type":"error","code":"timed_out","delivery":"unknown"})]
        );
        h.shutdown().await;
        guard.shutdown().await;
        body.len()
    })
    .await;
    server.cancel_and_reap().await;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-telemetry-metrics");
    assert_eq!(fields["delivery_mode"], "receipt_required");
    assert_eq!(fields["outcome"], "unconfirmed");
    assert_eq!(fields["event_count"], "2");
    assert_eq!(fields["body_bytes"], body_bytes.to_string());
    assert!(fields["failure"].contains("DeadlineExceeded"));
    for private in [
        "host-token",
        "assigned-user",
        "assigned-sandbox",
        "/v1/ingest/",
    ] {
        assert!(fields.values().all(|field| !field.contains(private)));
    }
}

#[tokio::test]
async fn partial_receipt_reports_queued_failure_without_blocking_system_logs() {
    let server = MockServer::start_async().await;
    let logs = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/ingest/vm0-sandbox-telemetry-system-dev")
                .body_includes("hello");
            then.status(200).json_body(json!({"ingested":0,"failed":1}));
        })
        .await;
    let ((), events) = tracing_test_support::capture_current_thread_events(async {
        let Assigned { harness: h, guard } = assigned(&server);
        assert_eq!(
            submit(&h, json!({"systemLog":"hello"})).await,
            [json!({"type":"result","data":{"ingested":true}})]
        );
        h.shutdown().await;
        guard.shutdown().await;
    })
    .await;
    logs.assert_calls_async(1).await;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-telemetry-system");
    assert_eq!(fields["delivery_mode"], "queued");
    assert_eq!(fields["outcome"], "incomplete_receipt");
    assert!(fields["failure"].contains("IncompleteReceipt"));
}

#[tokio::test]
async fn saturated_system_queue_rejects_without_starving_other_destinations() {
    let (server, first_seen, release) =
        GatedAxiomServer::spawn("/v1/ingest/vm0-sandbox-telemetry-system-dev").await;
    let Assigned { harness: h, guard } = assigned_at(&server.origin, &CancellationToken::new());
    let ack = vec![json!({"type":"result","data":{"ingested":true}})];
    let exhausted = vec![json!({
        "type": "error",
        "code": "resource_exhausted",
        "delivery": "not_dispatched"
    })];

    // Hold the systemLog worker inside its first Axiom flush so subsequent systemLog batches queue up.
    assert_eq!(submit(&h, json!({"systemLog":"seed"})).await, ack);
    tokio::task::yield_now().await;
    raw_http_test_support::clock::advance_timer_phase(Duration::from_secs(1)).await;
    let _ = first_seen.await.unwrap();

    // Fill the 4 MiB systemLog byte budget using valid <400 KiB RPC payloads.
    let chunk = "x".repeat(380 * 1024);
    let mut rejected = false;
    let mut admitted = 0usize;
    for _ in 0..16 {
        let reply = submit(&h, json!({"systemLog": chunk})).await;
        if reply == exhausted {
            rejected = true;
            break;
        }
        assert_eq!(reply, ack);
        admitted += 1;
    }
    assert!(rejected, "expected systemLog queue backpressure rejection");
    assert!(admitted > 0);

    // Other ordinary destinations stay isolated and continue admitting batches.
    assert_eq!(
        submit(
            &h,
            json!({"metrics":[{"ts":"2026-12-10T01:02:03Z","cpu":2.0,"mem_used":10,"mem_total":100}]})
        )
        .await,
        ack
    );
    assert_eq!(
        submit(
            &h,
            json!({"sandboxOperations":[{"ts":"2026-12-10T01:02:03Z","action_type":"init_total","duration_ms":5,"success":true}]})
        )
        .await,
        ack
    );

    // Drain queues via Guard::shutdown(), then verify closed queues reject with NotDispatched.
    release.send(()).unwrap();
    guard.shutdown().await;
    assert_eq!(
        submit(&h, json!({"systemLog":"after-shutdown"})).await,
        exhausted
    );
    h.shutdown().await;

    let delivered = server.stop().await;
    let system_rows: usize = delivered["/v1/ingest/vm0-sandbox-telemetry-system-dev"]
        .iter()
        .map(Vec::len)
        .sum();
    assert_eq!(system_rows, admitted + 1);
    assert_eq!(
        delivered["/v1/ingest/vm0-sandbox-telemetry-metrics-dev"]
            .iter()
            .flatten()
            .count(),
        1
    );
    assert_eq!(
        delivered["/v1/ingest/vm0-sandbox-op-log-dev"]
            .iter()
            .flatten()
            .count(),
        1
    );
}

fn only_failed_batch(
    events: &[tracing_test_support::CapturedEvent],
) -> &tracing_test_support::CapturedEvent {
    let mut failures = events.iter().filter(|event| {
        event
            .fields
            .get("message")
            .is_some_and(|message| message == "telemetry ingest failed")
    });
    let failure = failures.next().expect("failed batch");
    assert!(failures.next().is_none());
    failure
}

fn evidence() -> Value {
    serde_json::from_str(include_str!(
        "../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json"
    ))
    .unwrap()
}

#[tokio::test]
async fn oom_evidence_requires_an_ack_for_snapshot_and_incident() {
    let server = MockServer::start_async().await;
    let Assigned { harness: h, guard } = assigned(&server);
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/ingest/vm0-sandbox-telemetry-metrics-dev")
                .body_includes("guest_memory_snapshot")
                .body_includes("guest_oom_incident")
                .body_includes("assigned-sandbox")
                .body_includes("11111111-1111-4111-8111-111111111111:1");
            then.status(200).json_body(json!({"ingested":2,"failed":0}));
        })
        .await;
    let mut evidence = evidence();
    assert_eq!(
        submit(&h, json!({"oomEvidence":evidence})).await,
        [json!({"type":"result","data":{"oomEvidenceVersion":1}})]
    );
    *evidence
        .pointer_mut("/incidents/0/groups/1/cgroup")
        .unwrap() = json!("/vm0-exec/exec-914-11-1/workload/runtime");
    assert_eq!(
        submit(&h, json!({"oomEvidence":evidence})).await,
        error("invalid_request")
    );
    ingest.assert_calls_async(1).await;
    h.shutdown().await;
    guard.shutdown().await;
}
