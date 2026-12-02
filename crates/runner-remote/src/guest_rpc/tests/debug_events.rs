use super::*;
use httpmock::prelude::*;
use runner_rpc_proto::debug_events::{METHOD, write_batch};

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

    let (incoming, receiver) = mpsc::channel(1);
    let cancelled = CancellationToken::new();
    let runtime = Runtime::new(None, None, None);
    let run = runtime.start_assigned(
        Arc::new(Acceptor(Mutex::new(receiver))),
        "assigned-sandbox".into(),
        actual_run,
        &cancelled,
        super::super::RunServices {
            debug_events: Some(sink),
            ..super::super::RunServices::default()
        },
    );
    assert!(run.direct_debug_events());
    let h = Harness {
        run_id: actual_run,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    };

    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        json!({"version": 1, "method": METHOD, "params": {}})
            .to_string()
            .as_bytes(),
    )
    .await;
    write_batch(&mut guest, format!("{event}\n").as_bytes())
        .await
        .unwrap();
    assert_eq!(
        frames(guest).await,
        [json!({"type": "result", "data": null})]
    );
    h.shutdown().await;
    guard.shutdown().await;
    ingest.assert_calls_async(1).await;
}
