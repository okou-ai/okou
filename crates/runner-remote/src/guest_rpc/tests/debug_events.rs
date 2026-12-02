use super::*;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer};
use runner_rpc_proto::debug_events::{MAX_BATCH_EVENTS, METHOD, write_batch};

fn debug_run(run_id: runner_types::ids::RunId, sink: crate::debug_events::Sink) -> Harness {
    let (incoming, receiver) = mpsc::channel(1);
    let cancelled = CancellationToken::new();
    let runtime = Runtime::new(None, None, None);
    let run = runtime.start_assigned(
        Arc::new(Acceptor(Mutex::new(receiver))),
        "assigned-sandbox".into(),
        run_id,
        &cancelled,
        super::super::RunServices {
            debug_events: Some(sink),
            usage: Some(crate::run_usage::test_run(run_id)),
            ..super::super::RunServices::default()
        },
    );
    assert!(run.direct_debug_events());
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
async fn debug_events_reach_axiom_with_host_run_id_after_rpc_cleanup() {
    let server = MockServer::start_async().await;
    let actual_run = runner_types::ids::RunId::new_v4();
    let event = json!({
        "type": "item.completed", "sequenceNumber": 8, "runId": "guest-supplied",
        "item": {"type": "command_execution", "aggregated_output": "[REDACTED]"}
    });
    let ingest = server
        .mock_async(|when, then| {
            when.method(POST)
                .path("/v1/datasets/vm0-agent-run-events-dev/ingest")
                .header("authorization", "Bearer example-axiom-token")
                .json_body(json!([{
                    "runId": actual_run,
                    "sequenceNumber": 8,
                    "eventType": "item.completed",
                    "eventData": event,
                }]));
            then.status(200);
        })
        .await;
    let (sink, guard) = crate::debug_events::Sink::start(
        server.url("/v1/datasets/vm0-agent-run-events-dev/ingest"),
        "example-axiom-token".into(),
    )
    .unwrap();
    let h = debug_run(actual_run, sink);

    assert_eq!(
        submit_debug_batch(&h, format!("{event}\n").as_bytes()).await,
        [json!({"type": "result", "data": null})]
    );
    h.shutdown().await;
    guard.shutdown().await;
    ingest.assert_calls_async(1).await;
}

#[tokio::test]
async fn stalled_axiom_ingest_drops_excess_debug_batches_and_allows_run_cleanup() {
    let mut axiom = RawHttpTestServer::spawn(vec![RawHttpAction::Stall]).await;
    let (sink, guard) =
        crate::debug_events::Sink::start(axiom.url(), "example-axiom-token".into()).unwrap();
    let run_id = runner_types::ids::RunId::new_v4();
    let h = debug_run(run_id, sink);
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
