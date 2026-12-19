use super::*;
use httpmock::prelude::*;
use runner_types::types::SubscriptionUsageIdentity;
use sandbox::Sandbox;
use sandbox_mock::MockSandbox;

fn assigned(server: &MockServer) -> Harness {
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
    runtime.telemetry = Some(
        crate::telemetry::Sink::new(&server.base_url(), "host-token", "dev", "session".into())
            .unwrap(),
    );
    let run = runtime.install(&sandbox, &context, &cancelled).unwrap();
    assert!(run.telemetry_enabled());
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    }
}

async fn submit(h: &Harness, params: Value) -> Vec<Value> {
    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        json!({"version":1, "method":"run.telemetry", "params":params, "remaining_ms":15000})
            .to_string()
            .as_bytes(),
    )
    .await;
    frames(guest).await
}

#[tokio::test]
async fn non_debug_assignment_stamps_identity_and_routes_only_known_fields() {
    let server = MockServer::start_async().await;
    let h = assigned(&server);
    let time = "2026-12-10T01:02:03Z";
    let metrics = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/datasets/vm0-sandbox-telemetry-metrics-dev/ingest")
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
        when.method(POST).path("/v1/datasets/vm0-sandbox-op-log-dev/ingest")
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
async fn partial_receipt_does_not_acknowledge_system_logs() {
    let server = MockServer::start_async().await;
    let h = assigned(&server);
    let logs = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/datasets/vm0-sandbox-telemetry-system-dev/ingest")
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

#[tokio::test]
async fn oom_evidence_requires_an_ack_for_snapshot_and_incident() {
    let server = MockServer::start_async().await;
    let h = assigned(&server);
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/datasets/vm0-sandbox-telemetry-metrics-dev/ingest")
                .body_includes("guest_memory_snapshot")
                .body_includes("guest_oom_incident")
                .body_includes("assigned-sandbox")
                .body_includes("11111111-1111-4111-8111-111111111111:1");
            then.status(200).json_body(json!({"ingested":2,"failed":0}));
        })
        .await;
    let mut evidence: Value = serde_json::from_str(include_str!(
        "../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json"
    ))
    .unwrap();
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
