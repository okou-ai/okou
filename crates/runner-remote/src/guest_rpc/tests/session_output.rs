use super::*;
use crate::guest_rpc::{RunServices, session_output::Publisher};
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_types::types::SessionOutputPublisher;

const RUN_ID: &str = "00000000-0000-4000-8000-000000000001";
const THREAD_ID: &str = "00000000-0000-4000-8000-000000000002";

fn assigned(origin: &str) -> Harness {
    let (incoming, receiver) = mpsc::channel(4);
    let cancelled = CancellationToken::new();
    let run_id = RUN_ID.parse().unwrap();
    let grant = SessionOutputPublisher {
        channel: format!("run-output:user:org:{RUN_ID}"),
        token: "run-only-grant".into(),
        thread_id: THREAD_ID.parse().unwrap(),
    };
    let run = Runtime::new(None).start_assigned(
        Arc::new(Acceptor(Mutex::new(receiver))),
        "assigned-sandbox".into(),
        run_id,
        &cancelled,
        &CancellationToken::new(),
        RunServices {
            output: Publisher::new(run_id, &grant, origin.parse().unwrap()),
            ..RunServices::default()
        },
    );
    Harness {
        run_id,
        run: Some(run),
        incoming,
        cancelled,
        lifecycle: CancellationToken::new(),
    }
}

async fn submit(h: &Harness, params: Value) -> DuplexStream {
    let mut guest = h.open("assigned-sandbox").await;
    send(
        &mut guest,
        json!({"version":1, "method":"session.output", "params":params})
            .to_string()
            .as_bytes(),
    )
    .await;
    guest
}

fn chunk() -> Value {
    json!({"runEventId": "sandbox:example:0", "chunkIndex": 0, "delta":"Hello 世界"})
}

#[tokio::test]
async fn assignment_owns_routing_and_preserves_durable_event_identity() {
    let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(json_response(
        "201 Created",
        "{}",
    ))])
    .await;
    let h = assigned(&server.url());
    for (key, value) in [
        ("channel", json!("other")),
        ("threadId", json!(RUN_ID)),
        ("runId", json!(THREAD_ID)),
        ("delta", json!("x".repeat(4097))),
        ("runEventId", json!("")),
    ] {
        let mut invalid = chunk();
        invalid[key] = value;
        assert_eq!(
            frames(submit(&h, invalid).await).await,
            error("invalid_request")
        );
    }
    assert_eq!(
        frames(submit(&h, chunk()).await).await,
        vec![json!({"type":"result","data":null})]
    );
    let requests = server.assert_finished_with_requests().await;
    let (headers, body) = requests[0].split_once("\r\n\r\n").unwrap();
    assert!(headers.starts_with(&format!(
        "POST /channels/run-output:user:org:{RUN_ID}/messages "
    )));
    assert!(headers.contains("authorization: Bearer run-only-grant"));
    let message: Value = serde_json::from_str(body).unwrap();
    assert_eq!(message["name"], RUN_ID);
    assert_eq!(message["encoding"], "json");
    let data: Value = serde_json::from_str(message["data"].as_str().unwrap()).unwrap();
    assert_eq!(data["runId"], RUN_ID);
    assert_eq!(data["threadId"], THREAD_ID);
    assert_eq!(data["eventId"], "96adb081-22d5-5586-a049-066f17f1ac9b");
    assert_eq!(data["chunkIndex"], 0);
    assert_eq!(data["delta"], "Hello 世界");
    assert_eq!(data["runEventId"], "sandbox:example:0");
    chrono::DateTime::parse_from_rfc3339(data["createdAt"].as_str().unwrap()).unwrap();
    h.shutdown().await;
}

#[tokio::test]
async fn rejects_concurrent_publication_and_does_not_replay_uncertain_delivery() {
    let (release, wait) = tokio::sync::oneshot::channel();
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::WaitThenRespond {
            release: wait,
            response: json_response("503 Service Unavailable", "{}"),
        },
        RawHttpAction::Respond(json_response("201 Created", "{}")),
    ])
    .await;
    let h = assigned(&server.url());
    let pending = submit(&h, chunk()).await;
    server.next_request("first publish").await;
    assert_eq!(
        frames(submit(&h, chunk()).await).await,
        error("resource_exhausted")
    );
    release.send(()).unwrap();
    assert_eq!(
        frames(pending).await,
        vec![json!({"type":"error","code":"unavailable","delivery":"unknown"})]
    );
    let mut next = chunk();
    next["runEventId"] = json!("next-block");
    assert_eq!(
        frames(submit(&h, next).await).await,
        vec![json!({"type":"result","data":null})]
    );
    assert!(
        server
            .next_request("new block")
            .await
            .contains("next-block")
    );
    server.assert_finished().await;
    h.shutdown().await;
}

#[tokio::test]
async fn cooperative_cancel_aborts_the_active_preview_and_rejects_new_ones() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::WaitForDisconnect]).await;
    let h = assigned(&server.url());
    let pending = submit(&h, chunk()).await;
    server.next_request("preview before cancellation").await;
    h.cancelled.cancel();
    closed(pending).await;
    server.assert_finished().await;
    assert_eq!(
        frames(submit(&h, chunk()).await).await,
        error("unavailable")
    );
    h.shutdown().await;
}

#[tokio::test]
async fn releasing_assignment_aborts_an_in_flight_preview() {
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::WaitForDisconnect]).await;
    let h = assigned(&server.url());
    let pending = submit(&h, chunk()).await;
    server.next_request("preview before shutdown").await;
    h.shutdown().await;
    closed(pending).await;
    server.assert_finished().await;
}
