use super::*;
use crate::diagnostics::{AgentFramework, FailureClass, FailureDiagnostic, PromptMetadata};
use serde_json::json;

#[test]
fn optional_antigravity_evidence_round_trips_without_changing_legacy_diagnostics() {
    let mut diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("test"),
    );
    let legacy = serde_json::to_value(&diagnostic).unwrap();
    assert!(legacy.get("antigravityFailure").is_none());
    assert_eq!(
        serde_json::from_value::<FailureDiagnostic>(legacy.clone()).unwrap(),
        diagnostic
    );

    diagnostic.antigravity_failure = Some(AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::RpcError,
        rpc_method: Some(AntigravityRpcMethod::SessionSetConfigOption),
        rpc_code: Some(-32602),
        notice_kind: None,
        http_status: None,
    });
    let mut extended = serde_json::to_value(&diagnostic).unwrap();
    assert_eq!(
        extended["antigravityFailure"],
        json!({
            "sourceKind": "rpc_error",
            "rpcMethod": "session_set_config_option",
            "rpcCode": -32602,
        })
    );
    assert_eq!(
        serde_json::from_value::<FailureDiagnostic>(extended.clone()).unwrap(),
        diagnostic
    );
    extended
        .as_object_mut()
        .unwrap()
        .remove("antigravityFailure");
    assert_eq!(extended, legacy);

    diagnostic.antigravity_failure = Some(AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::FramedNotice,
        rpc_method: None,
        rpc_code: None,
        notice_kind: Some(AntigravityNoticeKind::HttpError),
        http_status: Some(403),
    });
    let notice_json = serde_json::to_value(&diagnostic).unwrap();
    assert_eq!(
        notice_json["antigravityFailure"],
        json!({
            "sourceKind": "framed_notice",
            "noticeKind": "http_error",
            "httpStatus": 403,
        })
    );
    assert_eq!(
        serde_json::from_value::<FailureDiagnostic>(notice_json).unwrap(),
        diagnostic
    );
}

#[test]
fn rpc_method_allowlist_maps_known_and_unknown_methods() {
    for (raw, expected, wire) in [
        ("initialize", AntigravityRpcMethod::Initialize, "initialize"),
        (
            "session/new",
            AntigravityRpcMethod::SessionNew,
            "session_new",
        ),
        (
            "session/resume",
            AntigravityRpcMethod::SessionResume,
            "session_resume",
        ),
        (
            "session/set_mode",
            AntigravityRpcMethod::SessionSetMode,
            "session_set_mode",
        ),
        (
            "session/set_config_option",
            AntigravityRpcMethod::SessionSetConfigOption,
            "session_set_config_option",
        ),
        (
            "session/prompt",
            AntigravityRpcMethod::SessionPrompt,
            "session_prompt",
        ),
        (
            "session/close",
            AntigravityRpcMethod::SessionClose,
            "session_close",
        ),
        ("session/cancel", AntigravityRpcMethod::Other, "other"),
        (
            "vendor/private-secret",
            AntigravityRpcMethod::Other,
            "other",
        ),
    ] {
        let parsed = AntigravityRpcMethod::from_method(raw);
        assert_eq!(parsed, expected, "{raw}");
        assert_eq!(parsed.as_str(), wire, "{raw}");
    }
}
