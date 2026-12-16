use guest_contracts::diagnostics::{
    AgentFramework, EventDeliveryDiagnostic, EventDeliveryFailedBatchDiagnostic,
    EventDeliveryResponseState, FailureClass, FailureDetailSource, FailureDiagnostic,
    FailureReason, HttpAttemptFailureKind, HttpCompletedAttemptDiagnostic, PromptMetadata,
    SessionHistoryStatus,
};
use sandbox_mock::MockSandbox;

use super::super::super::diagnostics::{read_guest_error_file, read_guest_failure_diagnostic_file};
use super::super::super::{SMALL_GUEST_FILE_MAX_BYTES, guest_runtime_path};
use super::super::support::sandbox_read_file_error;
use runner_types::ids::RunId;

#[tokio::test]
async fn read_guest_error_file_returns_content() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(Some(b"transcript error: disk full".to_vec())));
    let msg = read_guest_error_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;
    assert_eq!(msg.as_deref(), Some("transcript error: disk full"));
    let calls = sandbox.read_file_calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(
        calls[0].path,
        guest_runtime_path(
            RunId::from(uuid::Uuid::nil()),
            guest_contracts::runtime_paths::finalization_error_file
        )
        .unwrap()
    );
    assert_eq!(calls[0].max_bytes, SMALL_GUEST_FILE_MAX_BYTES);
}

#[tokio::test]
async fn read_guest_error_file_returns_none_on_missing_file() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(None));
    let msg = read_guest_error_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;
    assert!(msg.is_none());
}

#[tokio::test]
async fn read_guest_error_file_returns_none_on_empty_content() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(Some(b"   \n  ".to_vec())));
    let msg = read_guest_error_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;
    assert!(msg.is_none());
}

#[tokio::test]
async fn read_guest_error_file_returns_none_on_read_error() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Err(sandbox_read_file_error("guest read failed")));
    let msg = read_guest_error_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;
    assert!(msg.is_none());
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_valid_diagnostic() {
    let sandbox = MockSandbox::new("test");
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::ClaudeResult)
    .with_failure_reason(FailureReason::ProviderOverloaded)
    .with_session_history_status(SessionHistoryStatus::Present);
    sandbox.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));

    let read = read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert_eq!(read, Some(diagnostic));
    let calls = sandbox.read_file_calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(
        calls[0].path,
        guest_runtime_path(
            RunId::from(uuid::Uuid::nil()),
            guest_contracts::runtime_paths::failure_diagnostic_file
        )
        .unwrap()
    );
    assert_eq!(calls[0].max_bytes, SMALL_GUEST_FILE_MAX_BYTES);
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_accepts_unknown_schema_field() {
    let sandbox = MockSandbox::new("test");
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    );
    let mut json = serde_json::to_value(&diagnostic).unwrap();
    json["schemaVersion"] = serde_json::json!(999);
    sandbox.push_read_file_result(Ok(Some(serde_json::to_vec(&json).unwrap())));

    let read = read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert_eq!(read, Some(diagnostic));
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_accepts_unknown_event_attempt_field() {
    let sandbox = MockSandbox::new("test");
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_event_delivery(EventDeliveryDiagnostic {
        total_events: 1,
        total_batches: 1,
        failed_batches: 1,
        last_acknowledged_sequence: None,
        first_failed_batch: Some(EventDeliveryFailedBatchDiagnostic {
            first_sequence: 0,
            last_sequence: 0,
            event_count: 1,
            conservative_bytes: 128,
            response_state: EventDeliveryResponseState::Incomplete,
            attempts: vec![HttpCompletedAttemptDiagnostic {
                attempt: 1,
                client_request_id: "11111111-1111-4111-8111-111111111111".to_string(),
                elapsed_ms: 10_000,
                failure_kind: HttpAttemptFailureKind::Timeout,
                http_status: None,
                timeout_observed: None,
                connect_observed: None,
            }],
        }),
        drain_timeout: None,
    });
    let mut json = serde_json::to_value(&diagnostic).unwrap();
    json["eventDelivery"]["firstFailedBatch"]["attempts"][0]["futureTransportObservation"] =
        serde_json::json!(true);
    sandbox.push_read_file_result(Ok(Some(serde_json::to_vec(&json).unwrap())));

    let read = read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert_eq!(read, Some(diagnostic));
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_none_on_missing_file() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(None));

    let diagnostic =
        read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(diagnostic.is_none());
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_none_on_empty_content() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(Some(b" \n\t".to_vec())));

    let diagnostic =
        read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(diagnostic.is_none());
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_none_on_malformed_json() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(Some(b"{not-json".to_vec())));

    let diagnostic =
        read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(diagnostic.is_none());
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_none_on_read_error() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Err(sandbox_read_file_error("guest read failed")));

    let diagnostic =
        read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(diagnostic.is_none());
}

#[tokio::test]
async fn read_guest_failure_diagnostic_file_returns_none_on_oversized_content() {
    let sandbox = MockSandbox::new("test");
    sandbox.push_read_file_result(Ok(Some(vec![
        b' ';
        SMALL_GUEST_FILE_MAX_BYTES as usize + 1
    ])));

    let diagnostic =
        read_guest_failure_diagnostic_file(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(diagnostic.is_none());
}
