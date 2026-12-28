use super::*;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_types::types::SubscriptionUsageIdentity;
use sandbox::Sandbox;
use sandbox_mock::MockSandbox;

fn assigned(server: &MockServer) -> Harness {
    assigned_at(&server.base_url(), &CancellationToken::new())
}

fn assigned_at(origin: &str, hard_cancel: &CancellationToken) -> Harness {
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
    runtime.telemetry =
        Some(crate::telemetry::Sink::new(origin, "host-token", "dev", "session".into()).unwrap());
    let run = runtime
        .install(&sandbox, &context, &cancelled, hard_cancel)
        .unwrap();
    assert!(run.telemetry_enabled());
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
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

#[tokio::test]
async fn non_debug_assignment_stamps_identity_and_routes_only_known_fields() {
    let server = MockServer::start_async().await;
    let h = assigned(&server);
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
    metrics.assert_calls_async(1).await;
    operations.assert_calls_async(1).await;
    h.shutdown().await;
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
    let h = assigned_at(&server.url(), &CancellationToken::new());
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
    assert!(
        server
            .next_request("final log upload")
            .await
            .contains("final log")
    );
    server.assert_finished().await;
    h.shutdown().await;
}

#[tokio::test]
async fn hard_cancel_interrupts_an_upload_during_cooperative_shutdown() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::WaitForDisconnect]).await;
    let (post, events) = tracing_test_support::capture_current_thread_events(async {
        let hard_cancel = CancellationToken::new();
        let h = assigned_at(&server.url(), &hard_cancel);
        h.cancelled.cancel();
        let pending = request(&h, json!({"systemLog":"pending"})).await;
        let post = server.next_request("final log upload").await;
        hard_cancel.cancel();
        closed(pending).await;
        h.shutdown().await;
        post
    })
    .await;
    server.assert_finished().await;
    let body = post.split_once("\r\n\r\n").unwrap().1;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-telemetry-system");
    assert_eq!(fields["failure"], "Interrupted");
    assert_eq!(fields["outcome"], "unconfirmed");
    assert_eq!(fields["event_count"], "1");
    assert_eq!(fields["body_bytes"], body.len().to_string());
}

#[tokio::test]
async fn missing_http_reply_reports_one_unconfirmed_operation_batch() {
    assert_unconfirmed_batch(15_000, 11_000, "unavailable", "timeout: true").await;
}

#[tokio::test]
async fn rpc_deadline_before_http_timeout_also_accounts_for_the_batch() {
    // The Runner reserves the final second of this RPC for the terminal frame.
    assert_unconfirmed_batch(5_000, 4_100, "timed_out", "DeadlineExceeded").await;
}

async fn assert_unconfirmed_batch(budget_ms: u64, wait_ms: u64, code: &str, failure: &str) {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::Stall]).await;
    let (body_bytes, events) = tracing_test_support::capture_current_thread_events(async {
        let h = assigned_at(&server.url(), &CancellationToken::new());
        let row = json!({"ts":"2026-12-10T01:02:03Z","action_type":"cli_execution","duration_ms":37,"success":true});
        let pending = request_with_budget(&h, json!({"sandboxOperations":[row,row]}), budget_ms).await;
        let post = server.next_request("operation batch").await;
        assert!(post.starts_with("POST /v1/ingest/vm0-sandbox-op-log-dev "));
        let body = post.split_once("\r\n\r\n").unwrap().1;
        assert_eq!(serde_json::from_str::<Vec<Value>>(body).unwrap().len(), 2);
        raw_http_test_support::clock::advance_timer_phase(Duration::from_millis(wait_ms)).await;
        assert_eq!(
            frames(pending).await,
            [json!({"type":"error","code":code,"delivery":"unknown"})]
        );
        h.shutdown().await;
        body.len()
    }).await;
    server.cancel_and_reap().await;
    let fields = &only_failed_batch(&events).fields;
    assert_eq!(fields["sink"], "sandbox-op-log");
    assert_eq!(fields["delivery_mode"], "receipt_required");
    assert_eq!(fields["outcome"], "unconfirmed");
    assert_eq!(fields["event_count"], "2");
    assert_eq!(fields["body_bytes"], body_bytes.to_string());
    assert!(fields["elapsed_ms"].parse::<u64>().unwrap() >= wait_ms - 1_000);
    assert!(fields["failure"].contains(failure));
    for private in [
        "host-token",
        "assigned-user",
        "cli_execution",
        "/v1/ingest/",
    ] {
        assert!(fields.values().all(|field| !field.contains(private)));
    }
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

#[tokio::test]
async fn partial_receipt_does_not_acknowledge_system_logs() {
    let server = MockServer::start_async().await;
    let h = assigned(&server);
    let logs = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/ingest/vm0-sandbox-telemetry-system-dev")
                .body_includes("hello");
            then.status(200).json_body(json!({"ingested":0,"failed":1}));
        })
        .await;
    assert_eq!(
        submit(&h, json!({"systemLog":"hello"})).await,
        [json!({"type":"error","code":"unavailable","delivery":"unknown"})]
    );
    logs.assert_calls_async(1).await;
    h.shutdown().await;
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
    let h = assigned(&server);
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
}
