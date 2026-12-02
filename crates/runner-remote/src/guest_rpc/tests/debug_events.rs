use super::*;
use base64::Engine;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer};
use runner_network::proxy::{MitmProxy, MitmUsageHandle};
use runner_rpc_proto::debug_events::{MAX_BATCH_EVENTS, METHOD, write_batch};
use sandbox::Sandbox;
use sandbox_mock::MockSandbox;
use tracing_subscriber::prelude::*;
use tracing_test_support::CapturedEvents;

fn assigned_run(
    run_id: runner_types::ids::RunId,
    debug_run: Option<bool>,
    sink: crate::debug_events::Sink,
) -> Harness {
    let (incoming, receiver) = mpsc::channel(1);
    let cancelled = CancellationToken::new();
    let mut sandbox = MockSandbox::new("assigned-sandbox")
        .with_guest_rpc(Arc::new(Acceptor(Mutex::new(receiver))));
    sandbox.bind_run_control(&run_id.to_string()).unwrap();
    let mut context = crate::test_fixtures::execution_context::execution_context_for_test(run_id);
    context.debug_run = debug_run;
    let claims = json!({"scope": "sandbox", "runId": run_id, "userId": "user-assigned"});
    context.sandbox_token = format!(
        "vm0_sandbox_e30.{}.signature",
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(claims.to_string())
    );

    let (proxy, _crash_rx) = MitmProxy::noop();
    let usage = crate::run_usage::Runtime::new(MitmUsageHandle::from(&proxy));
    let mut runtime = Runtime::new(None, None, Some(usage));
    runtime.debug_events = Some(sink);
    let run = runtime.install(&sandbox, &context, &cancelled).unwrap();
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    }
}

async fn submit_debug_batch(h: &Harness, batch: &[u8]) -> Vec<Value> {
    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        json!({"version": 1, "method": METHOD, "params": {}})
            .to_string()
            .as_bytes(),
    )
    .await;
    write_batch(&mut guest, batch).await.unwrap();
    frames(guest).await
}

#[tokio::test]
async fn configured_debug_sink_requires_an_explicit_debug_assignment() {
    let server = MockServer::start_async().await;
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST).path("/ingest");
            then.status(200);
        })
        .await;
    let (sink, guard) =
        crate::debug_events::Sink::start(server.url("/ingest"), "test-token".into()).unwrap();
    for debug_run in [None, Some(false)] {
        let h = assigned_run(runner_types::ids::RunId::new_v4(), debug_run, sink.clone());
        let batch = b"{\"type\":\"item.completed\",\"sequenceNumber\":1}\n";
        assert_eq!(submit_debug_batch(&h, batch).await, error("unavailable"));
        h.shutdown().await;
    }
    guard.shutdown().await;
    ingest.assert_calls_async(0).await;
}

#[tokio::test]
async fn debug_events_reach_axiom_with_host_run_id_and_valid_sequences_after_rpc_cleanup() {
    let server = MockServer::start_async().await;
    let actual_run = runner_types::ids::RunId::new_v4();
    let max_sequence = i32::MAX as u32;
    let event = json!({
        "type": "item.completed", "sequenceNumber": max_sequence, "runId": "guest-supplied",
        "userId": "guest-supplied",
        "item": {"type": "command_execution", "aggregated_output": "[REDACTED]"}
    });
    let invalid_event = json!({
        "type": "item.completed", "sequenceNumber": max_sequence + 1,
    });
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/datasets/vm0-agent-run-events-dev/ingest")
                .header("authorization", "Bearer example-axiom-token")
                .json_body(json!([{
                    "runId": actual_run,
                    "userId": "user-assigned",
                    "sequenceNumber": max_sequence,
                    "eventType": "item.completed",
                    "eventData": event,
                }]));
            then.status(200).json_body(json!({
                "ingested": 1, "failed": 0, "processedBytes": 200,
            }));
        })
        .await;
    let (sink, guard) = crate::debug_events::Sink::start(
        server.url("/v1/datasets/vm0-agent-run-events-dev/ingest"),
        "example-axiom-token".into(),
    )
    .unwrap();
    let h = assigned_run(actual_run, Some(true), sink);

    let batch = format!("{event}\n{invalid_event}\n");
    assert_eq!(
        submit_debug_batch(&h, batch.as_bytes()).await,
        [json!({"type": "result", "data": null})]
    );
    h.shutdown().await;
    guard.shutdown().await;
    ingest.assert_calls_async(1).await;
}

#[tokio::test]
async fn debug_ingest_reports_partial_acceptance_without_logging_failure_details() {
    let captured = CapturedEvents::default();
    let subscriber = tracing_subscriber::registry()
        .with(tracing_subscriber::filter::filter_fn(|metadata| {
            metadata.target() == "runner_remote::debug_events"
        }))
        .with(captured.clone());
    let _subscriber = tracing::subscriber::set_default(subscriber);
    let server = MockServer::start_async().await;
    let private_detail = "private-ingest-failure-detail";
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST).path("/ingest");
            then.status(200).json_body(json!({
                "ingested": 1,
                "failed": 1,
                "processedBytes": 200,
                "failures": [{"timestamp": "2026-12-02T00:00:00Z", "error": private_detail}],
            }));
        })
        .await;
    let (sink, guard) =
        crate::debug_events::Sink::start(server.url("/ingest"), "test-token".into()).unwrap();
    let h = assigned_run(runner_types::ids::RunId::new_v4(), Some(true), sink);
    let batch = concat!(
        "{\"type\":\"item.completed\",\"sequenceNumber\":1}\n",
        "{\"type\":\"item.completed\",\"sequenceNumber\":2}\n",
    );

    assert_eq!(
        submit_debug_batch(&h, batch.as_bytes()).await,
        [json!({"type": "result", "data": null})]
    );
    h.shutdown().await;
    guard.shutdown().await;
    ingest.assert_calls_async(1).await;

    let records = captured.entries();
    let warning = records
        .iter()
        .find(|event| {
            event.fields.get("message").map(String::as_str)
                == Some("debug event Axiom ingest receipt reported incomplete delivery")
        })
        .unwrap();
    assert_eq!(warning.level, tracing::Level::WARN);
    for (field, value) in [("expected", "2"), ("ingested", "1"), ("failed", "1")] {
        assert_eq!(warning.fields.get(field).map(String::as_str), Some(value));
    }
    assert!(records.iter().all(|event| {
        event
            .fields
            .values()
            .all(|value| !value.contains(private_detail))
    }));
}

#[tokio::test]
async fn stalled_axiom_ingest_drops_excess_debug_batches_and_allows_run_cleanup() {
    let mut axiom = RawHttpTestServer::spawn(vec![RawHttpAction::Stall]).await;
    let (sink, guard) =
        crate::debug_events::Sink::start(axiom.url(), "example-axiom-token".into()).unwrap();
    let run_id = runner_types::ids::RunId::new_v4();
    let h = assigned_run(run_id, Some(true), sink);
    let event = b"{\"type\":\"item.completed\",\"sequenceNumber\":1}\n";
    let full_batch = event.repeat(MAX_BATCH_EVENTS);
    let admitted = vec![json!({"type": "result", "data": null})];
    for _ in 0..2 {
        assert_eq!(submit_debug_batch(&h, &full_batch).await, admitted);
    }
    axiom.next_request("the stalled debug event ingest").await;

    tokio::time::timeout(Duration::from_secs(5), async {
        let exhausted = error("resource_exhausted");
        let mut rejected = false;
        for _ in 0..256 {
            let response = submit_debug_batch(&h, event).await;
            if response == exhausted {
                rejected = true;
                break;
            }
            assert_eq!(response, admitted);
        }
        assert!(rejected, "a stalled ingest should fill the debug queue");

        let mut usage = h.open("assigned-sandbox").await;
        send(
            &mut usage,
            br#"{"version":1,"method":"run.usage","remaining_ms":60000,"params":{}}"#,
        )
        .await;
        let response = frames(usage).await;
        assert_eq!(response.len(), 1);
        assert_eq!(response[0]["type"], "result");
        assert_eq!(response[0]["data"]["runId"], run_id.to_string());
        h.shutdown().await;
    })
    .await
    .expect("ordinary RPC and Run cleanup should complete during an Axiom stall");

    axiom.cancel_and_reap().await;
    guard.shutdown().await;
}
