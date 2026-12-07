use super::*;
use crate::events::codex_failure_diagnostic;
use serde_json::json;

#[test]
fn owned_terminal_signature_reports_send_stage_without_inventing_cause() {
    for event in [
        json!({"type":"error", "message":REQUEST_SEND_MESSAGE, "error":{
            "message":REQUEST_SEND_MESSAGE
        }}),
        json!({"type":"error", "message":REQUEST_SEND_MESSAGE, "error":{
            "message":REQUEST_SEND_MESSAGE, "codex_error_info":null
        }}),
        json!({"type":"error", "message":REQUEST_SEND_MESSAGE, "error":{
            "message":REQUEST_SEND_MESSAGE, "codex_error_info":"other"
        }}),
        json!({"type":"turn.completed", "turn":{"status":"failed", "error":{
            "message":REQUEST_SEND_MESSAGE, "codex_error_info":"other"
        }}}),
    ] {
        let diagnostic = codex_failure_diagnostic(&event).unwrap();
        assert_eq!(diagnostic.message, REQUEST_SEND_MESSAGE);
        assert_eq!(diagnostic.failure_reason, None);
        let evidence = diagnostic.evidence.unwrap();
        assert_eq!(
            evidence.reported_stage,
            Some(CodexFailureStage::RequestSend)
        );
        assert_eq!(evidence.http_status, None);
    }
}

#[test]
fn native_details_do_not_become_telemetry() {
    let event = json!({"type":"error", "message":format!("{REQUEST_SEND_MESSAGE} (private-secret)"),
            "error":{"message":REQUEST_SEND_MESSAGE, "additional_details":"private-secret", "codex_error_info":"other"}});
    let diagnostic = codex_failure_diagnostic(&event).unwrap();
    assert!(diagnostic.message.starts_with(REQUEST_SEND_MESSAGE));
    let evidence = diagnostic.evidence.unwrap();
    assert_eq!(
        evidence.reported_stage,
        Some(CodexFailureStage::RequestSend)
    );
    assert!(
        !serde_json::to_string(&evidence)
            .unwrap()
            .contains("private")
    );
}

#[test]
fn native_transport_kind_and_status_belong_to_the_same_error() {
    for (variant, expected) in [
        (
            "httpConnectionFailed",
            Some(CodexFailureStage::HttpConnection),
        ),
        (
            "responseStreamConnectionFailed",
            Some(CodexFailureStage::ResponseConnection),
        ),
        (
            "responseStreamDisconnected",
            Some(CodexFailureStage::ResponseStream),
        ),
        ("responseTooManyFailedAttempts", None),
    ] {
        for status in [100, 200, 401, 429, 503, 599] {
            let error = json!({"message":REQUEST_SEND_MESSAGE, "codex_error_info":{
                variant:{"httpStatusCode":status}
            }});
            let evidence = terminal_evidence(&error).unwrap();
            assert_eq!(evidence.reported_stage, expected, "{variant}");
            assert_eq!(evidence.http_status, Some(status));
        }
    }
    let error = json!({"message":format!("{REMOTE_COMPACTION_PREFIX}{REQUEST_SEND_MESSAGE}"),
            "codex_error_info":{"responseStreamDisconnected":{"httpStatusCode":200}}});
    let evidence = terminal_evidence(&error).unwrap();
    assert_eq!(
        evidence.reported_stage,
        Some(CodexFailureStage::RemoteCompaction)
    );
    assert_eq!(
        evidence.native_kind,
        Some(CodexNativeFailureKind::ResponseStreamDisconnected)
    );
    assert_eq!(evidence.http_status, Some(200));
}

#[test]
fn arbitrary_metadata_and_invalid_status_are_not_exported() {
    for status in [
        json!(null),
        json!("private-status"),
        json!(-1),
        json!(99),
        json!(600),
        json!(65536),
        json!(503.5),
    ] {
        let error = json!({"message":"private body", "codex_error_info":{
            "httpConnectionFailed":{"httpStatusCode":status,"body":"private-body"}
        }});
        let evidence = terminal_evidence(&error).unwrap();
        assert_eq!(evidence.http_status, None);
        assert!(
            !serde_json::to_string(&evidence)
                .unwrap()
                .contains("private")
        );
    }
    for info in [
        json!("private-kind"),
        json!(7),
        json!({"httpConnectionFailed":null}),
        json!({"httpConnectionFailed":{"httpStatusCode":503},"other":{}}),
        json!({"private-kind":{"httpStatusCode":503}}),
    ] {
        let error = json!({"message":REQUEST_SEND_MESSAGE,"codex_error_info":info});
        assert_eq!(terminal_evidence(&error), None, "{info}");
    }
}

#[test]
fn nonterminal_output_and_near_matches_cannot_supply_send_evidence() {
    for event in [
        json!({"type":"warning","message":REQUEST_SEND_MESSAGE}),
        json!({"type":"error","will_retry":true,"message":REQUEST_SEND_MESSAGE}),
        json!({"type":"item.completed","item":{"type":"agent_message","text":REQUEST_SEND_MESSAGE}}),
        json!({"type":"item.completed","item":{"type":"command_execution","aggregated_output":REQUEST_SEND_MESSAGE}}),
        json!({"type":"turn.completed","turn":{"status":"completed","error":{"message":REQUEST_SEND_MESSAGE}}}),
    ] {
        assert!(codex_failure_diagnostic(&event).is_none());
    }
    for message in [
        format!("Tool output: {REQUEST_SEND_MESSAGE}"),
        format!("{REQUEST_SEND_MESSAGE}; additional output"),
        "stream disconnected before completion: connection reset by peer".to_string(),
        REMOTE_COMPACTION_PREFIX.to_string(),
    ] {
        assert_eq!(terminal_evidence(&json!({"message":message})), None);
    }
    let event = json!({"type":"error","message":REQUEST_SEND_MESSAGE,"error":{
        "message":REQUEST_SEND_MESSAGE,"codex_error_info":"unauthorized"
    }});
    let diagnostic = codex_failure_diagnostic(&event).unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(guest_contracts::diagnostics::FailureReason::InvalidCredentials)
    );
    assert_eq!(diagnostic.evidence, None);
}
