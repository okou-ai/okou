use guest_contracts::diagnostics::{
    AgentFramework, EventDeliveryDiagnostic, EventDeliveryFailedBatchDiagnostic,
    EventDeliveryResponseState, FailureClass, FailureDetailSource, FailureDiagnostic,
    FailureReason, HttpAttemptFailureKind, HttpCompletedAttemptDiagnostic, PromptMetadata,
    SessionHistoryStatus,
};
use guest_contracts::failure_report::{
    GuestFailureReport, MAX_FAILURE_REPORT_BYTES, failure_report_path,
};
use sandbox_mock::MockSandbox;

use super::super::super::diagnostics::read_guest_failure_report;
use super::super::support::sandbox_read_file_error;
use runner_types::ids::RunId;

#[tokio::test]
async fn read_guest_failure_report_returns_valid_report_from_dev_shm() {
    let sandbox = MockSandbox::new("test");
    let run_id = RunId::from(uuid::Uuid::nil());
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::ClaudeResult)
    .with_failure_reason(FailureReason::ProviderOverloaded)
    .with_session_history_status(SessionHistoryStatus::Present);
    let report = GuestFailureReport::new(
        run_id.to_string(),
        Some("transcript error: disk full"),
        Some(diagnostic.clone()),
    )
    .unwrap();
    sandbox.push_read_file_result(Ok(Some(report.encode().unwrap())));

    let read = read_guest_failure_report(&sandbox, run_id).await;

    assert_eq!(read, Some(report));
    let calls = sandbox.read_file_calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].path, failure_report_path());
    assert_eq!(calls[0].max_bytes, MAX_FAILURE_REPORT_BYTES as u64);
}

#[tokio::test]
async fn read_guest_failure_report_rejects_mismatched_run_id() {
    let sandbox = MockSandbox::new("test");
    let report = GuestFailureReport::new(
        RunId::new_v4().to_string(),
        Some("stale error from prior run"),
        None,
    )
    .unwrap();
    sandbox.push_read_file_result(Ok(Some(report.encode().unwrap())));

    let read = read_guest_failure_report(&sandbox, RunId::from(uuid::Uuid::nil())).await;

    assert!(read.is_none());
}

#[tokio::test]
async fn read_guest_failure_report_accepts_unknown_schema_and_event_attempt_fields() {
    let sandbox = MockSandbox::new("test");
    let run_id = RunId::from(uuid::Uuid::nil());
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
    let report = GuestFailureReport::new(run_id.to_string(), None, Some(diagnostic)).unwrap();
    let mut json = serde_json::to_value(&report).unwrap();
    json["schemaVersion"] = serde_json::json!(999);
    json["diagnostic"]["schemaVersion"] = serde_json::json!(999);
    json["diagnostic"]["eventDelivery"]["firstFailedBatch"]["attempts"][0]["futureTransportObservation"] =
        serde_json::json!(true);
    sandbox.push_read_file_result(Ok(Some(serde_json::to_vec(&json).unwrap())));

    let read = read_guest_failure_report(&sandbox, run_id).await;

    assert_eq!(read, Some(report));
}

#[tokio::test]
async fn read_guest_failure_report_returns_none_on_missing_empty_malformed_oversized_or_error() {
    let run_id = RunId::from(uuid::Uuid::nil());
    for response in [
        Ok(None),
        Ok(Some(b" \n\t".to_vec())),
        Ok(Some(b"{not-json".to_vec())),
        Ok(Some(
            br#"{"runId":"00000000-0000-0000-0000-000000000000","errorMessage":"  "}"#.to_vec(),
        )),
        Ok(Some(vec![b' '; MAX_FAILURE_REPORT_BYTES + 1])),
        Err(sandbox_read_file_error("guest read failed")),
    ] {
        let sandbox = MockSandbox::new("test");
        sandbox.push_read_file_result(response);
        assert_eq!(read_guest_failure_report(&sandbox, run_id).await, None);
    }
}
