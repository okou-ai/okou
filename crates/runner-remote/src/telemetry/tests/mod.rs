use super::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_network::network_logs::{NetworkLogUploadSessionOutcome, upload_network_logs};
use runner_types::types::SubscriptionUsageIdentity;
use serde_json::{Value, json};
use std::path::Path;

fn context() -> ExecutionContext {
    let mut context =
        crate::test_fixtures::execution_context::execution_context_for_test(RunId::new_v4());
    context.cli_agent_type = "pi".into();
    context.subscription_usage_identity = Some(SubscriptionUsageIdentity {
        user_id: "owner".into(),
        org_id: "org".into(),
        provider_type: Some("codex-oauth-token".into()),
        account_id: None,
    });
    context
}

fn accepted(n: usize) -> RawHttpAction {
    RawHttpAction::Respond(json_response(
        "200 OK",
        &json!({"ingested":n,"failed":0}).to_string(),
    ))
}

fn rows(request: &str, dataset: &str) -> Vec<Value> {
    assert!(request.starts_with(&format!("POST /v1/ingest/vm0-{dataset}-dev ")));
    assert!(request.contains("Bearer host-only"));
    serde_json::from_str(request.split_once("\r\n\r\n").unwrap().1).unwrap()
}

const LOG: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/src/telemetry/tests/network.jsonl"
);

#[tokio::test]
async fn only_a_debug_assignment_uploads_network_and_provider_requests() {
    let server = RawHttpTestServer::spawn(vec![accepted(5), accepted(2)]).await;
    let mut context = context();
    let (sink, _guard) = Sink::new(&server.url(), "host-only", "dev", "session".into()).unwrap();
    // Use the same populated file for both assignments. Only the opted-in
    // one can send the raw batch and its two derived provider operations.
    context.debug_run = false;
    let ordinary = sink.for_job(&context, "v1").unwrap();
    assert_eq!(
        upload_network_logs(&ordinary, context.run_id, Path::new(LOG)).await,
        NetworkLogUploadSessionOutcome::Excluded
    );
    context.debug_run = true;
    let direct = sink.for_job(&context, "v1").unwrap();
    let outcome = upload_network_logs(&direct, context.run_id, Path::new(LOG)).await;
    assert_eq!(outcome, NetworkLogUploadSessionOutcome::Success);
    let requests = server.assert_finished_with_requests().await;
    let [network, operations] = requests.as_slice() else {
        panic!("expected both datasets")
    };
    let logs = rows(network, "sandbox-telemetry-network");
    assert!(!network.contains("private"));
    assert!(!network.contains("spoofed"));
    let [_, http, _, interrupted_http, timeout] = logs.as_slice() else {
        panic!("expected DNS, HTTP, TCP, interrupted HTTP and timeout records")
    };
    assert_eq!(
        http,
        &json!({
            "_time": "2026-12-10T01:02:04Z",
            "type": "http",
            "runId": context.run_id,
            "userId": "owner",
            "firewall_name": "model-provider:example",
            "status": 200,
            "latency_ms": 24.5,
            "request_size": 5,
            "response_size": 7,
            "openrouter": {
                "model": "test",
                "attempts": [{"model": "test", "status": 200, "provider": "test"}],
            },
        })
    );
    assert_eq!(
        interrupted_http.get("error"),
        Some(&json!("connection error"))
    );
    assert_eq!(timeout.get("error"), Some(&json!("timed out")));
    assert!(!operations.contains("private"));
    let ops = rows(operations, "sandbox-op-log");
    let [request, interrupted] = ops.as_slice() else {
        panic!("expected the two model requests")
    };
    assert_eq!(
        request.get("op_type"),
        Some(&json!("model_provider_request"))
    );
    assert_eq!(request.get("duration_ms"), Some(&json!(24.5)));
    assert_eq!(request.get("success"), Some(&json!(true)));
    assert_eq!(interrupted.get("http_status"), Some(&json!(200)));
    assert_eq!(interrupted.get("success"), Some(&json!(false)));
    assert_eq!(
        request.get("subscription_provider_type"),
        Some(&json!("codex-oauth-token"))
    );
}

#[tokio::test]
async fn incomplete_network_receipt_cannot_confirm_a_batch() {
    let server = RawHttpTestServer::spawn(vec![accepted(4)]).await;
    let mut context = context();
    context.debug_run = true;
    let (sink, _guard) = Sink::new(&server.url(), "host-only", "dev", "session".into()).unwrap();
    let direct = sink.for_job(&context, "v1").unwrap();
    assert_eq!(
        upload_network_logs(&direct, context.run_id, Path::new(LOG)).await,
        NetworkLogUploadSessionOutcome::Excluded
    );
    let requests = server.assert_finished_with_requests().await;
    let [network] = requests.as_slice() else {
        panic!("expected a single network upload without derived operations")
    };
    assert_eq!(rows(network, "sandbox-telemetry-network").len(), 5);
}

#[tokio::test]
async fn attributed_and_runless_host_operations_preserve_their_dimensions() {
    let server = RawHttpTestServer::spawn(vec![accepted(1), accepted(1)]).await;
    let mut context = context();
    let (sink, _guard) = Sink::new(&server.url(), "host-only", "dev", "session".into()).unwrap();
    let direct = sink.for_job(&context, "v1").unwrap();
    context.subscription_usage_identity = None;
    assert!(sink.for_job(&context, "v1").is_none());
    let ops = [
        json!({"action_type":"stage","ts":"2026-12-10T01:02:03Z","duration_ms":4,"success":true,
        "storage_stage_write":{"file_count":3},"archive_connection_attempt":{"saturated":false},
        "runner_heartbeat_generation":123,"is_first_run":false,"run_id":"producer"}),
    ];
    assert!(direct.operations(&ops, Some("runner")).await);
    assert!(sink.for_runner("v1").operations(&ops, None).await);
    let requests = server.assert_finished_with_requests().await;
    let [run, host] = requests.as_slice() else {
        panic!("expected both operation uploads")
    };
    let run = rows(run, "sandbox-op-log").pop().unwrap();
    assert_eq!(run.get("run_id"), Some(&json!(context.run_id)));
    assert_eq!(run.get("framework"), Some(&json!("pi")));
    assert_eq!(run.get("runner_hostname"), Some(&json!("runner")));
    assert_eq!(run.get("storage_stage_file_count"), Some(&json!(3)));
    assert_eq!(
        run.get("archive_connection_attempt_saturated"),
        Some(&json!(false))
    );
    let host = rows(host, "sandbox-op-log").pop().unwrap();
    assert_eq!(host.get("runner_heartbeat_generation"), Some(&json!("123")));
    assert_eq!(host.get("source"), Some(&json!("runner")));
    assert_eq!(host.get("run_id"), Some(&json!("producer")));
    assert_eq!(
        host.get("runner_auth_type"),
        Some(&json!("official-runner"))
    );
    assert!(host.get("user_id").is_none());
}

#[tokio::test]
async fn host_memory_evidence_requires_a_complete_receipt() {
    let server = RawHttpTestServer::spawn(vec![accepted(1), accepted(2)]).await;
    let (sink, _guard) = Sink::new(&server.url(), "host-only", "dev", "session".into()).unwrap();
    let direct = sink.for_job(&context(), "v1").unwrap();
    let evidence = guest_contracts::oom_evidence::decode_evidence(include_bytes!(
        "../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json"
    ))
    .unwrap();
    assert!(!direct.evidence(&evidence, "sandbox").await);
    assert!(direct.evidence(&evidence, "sandbox").await);
    let requests = server.assert_finished_with_requests().await;
    for request in requests {
        let metrics = rows(&request, "sandbox-telemetry-metrics");
        assert_eq!(metrics.len(), 2);
        assert_eq!(
            metrics.first().unwrap().get("sandboxId"),
            Some(&json!("sandbox"))
        );
    }
}
