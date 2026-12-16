use crate::support::*;
use httpmock::prelude::*;
use serde_json::json;

async fn send_shared_event(
    event: serde_json::Value,
    seq: u32,
) -> Result<(), guest_agent::error::AgentError> {
    let config = shared_guest_config().map_err(guest_agent::error::AgentError::Execution)?;
    let paths = shared_guest_paths();
    guest_agent::events::send_event_for_config(&http_client!(), event, seq, &config, &paths).await
}

// =========================================================================
// Events
// =========================================================================

#[tokio::test]
async fn send_event_correct_payload() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/events")
            .json_body_includes(r#"{"runId": "test-run-001"}"#)
            .body_includes(r#""sequenceNumber":42"#);
        then.status(200);
    });

    let event = json!({"type": "test", "data": "hello"});
    let result = send_shared_event(event, 42).await;

    assert!(result.is_ok());
    mock.assert_calls_async(1).await;
}

#[tokio::test]
async fn send_event_failure_returns_error() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let _mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(500);
    });

    let payload = json!({
        "runId": "test-run-001",
        "events": [{"type": "test", "sequenceNumber": 1}]
    });
    let result = guest_agent::events::post_event(&http_client!(), &payload).await;

    assert!(result.is_err());
}

#[tokio::test]
async fn send_event_accepts_success_without_parsing_response_body() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let mock = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(204).body("not valid JSON");
    });

    let payload = json!({
        "runId": "test-run-001",
        "events": [{"type": "test", "sequenceNumber": 1}]
    });
    let result = guest_agent::events::post_event(&http_client!(), &payload).await;

    assert!(result.is_ok());
    mock.assert_calls_async(1).await;
}
