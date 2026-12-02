use super::*;

#[test]
fn cli_framework_projects_to_session_history_wire_values() {
    for (framework, expected, wire_value) in [
        (
            crate::env::CliFramework::ClaudeCode,
            SessionHistoryFramework::ClaudeCode,
            "claude-code",
        ),
        (
            crate::env::CliFramework::Codex,
            SessionHistoryFramework::Codex,
            "codex",
        ),
        (
            crate::env::CliFramework::Pi,
            SessionHistoryFramework::Pi,
            "pi",
        ),
        (
            crate::env::CliFramework::Antigravity,
            SessionHistoryFramework::Antigravity,
            "antigravity",
        ),
    ] {
        let projected = SessionHistoryFramework::try_from(framework).unwrap();

        assert_eq!(projected, expected);
        assert_eq!(serde_json::to_value(projected).unwrap(), wire_value);
        assert_eq!(
            serde_json::from_value::<SessionHistoryFramework>(serde_json::json!(wire_value))
                .unwrap(),
            expected
        );
    }
}

fn valid_source() -> SessionHistorySourceRef {
    SessionHistorySourceRef::ClaudeCode {
        config_dir: "/home/user/.claude".to_string(),
        working_dir: "/home/user/workspace".to_string(),
        session_id: "session".to_string(),
    }
}

fn valid_identity() -> SessionHistoryIdentity {
    SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        12,
        valid_source(),
    )
    .unwrap()
}

#[test]
fn final_identity_round_trips_json() {
    let identity = valid_identity();
    let bytes = identity.to_json_vec().unwrap();
    let value: serde_json::Value = serde_json::from_slice(&bytes).unwrap();

    assert_eq!(
        SessionHistoryIdentity::from_json_slice(&bytes).unwrap(),
        identity
    );
    assert_eq!(value["framework"], "claude-code");
    assert_eq!(value["historyRefKind"], "blob");
    assert!(value.get("version").is_none());
    assert!(value.get("historySource").is_some());
    assert!(value.get("historyMarkerPayload").is_none());
}

#[test]
fn final_identity_rejects_invalid_hashes() {
    let err = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "not-a-hash",
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        12,
        valid_source(),
    )
    .unwrap_err();
    assert_eq!(err, SessionHistoryIdentityError::InvalidSessionIdHash);

    let err = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "not-a-hash",
        12,
        valid_source(),
    )
    .unwrap_err();
    assert_eq!(err, SessionHistoryIdentityError::InvalidHistoryHash);
}

#[test]
fn final_identity_rejects_zero_history() {
    let err = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        0,
        valid_source(),
    )
    .unwrap_err();
    assert_eq!(err, SessionHistoryIdentityError::InvalidHistorySize);
}

#[test]
fn final_identity_accepts_large_history_size() {
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        u64::MAX,
        valid_source(),
    )
    .unwrap();

    assert_eq!(identity.history_size_bytes, u64::MAX);
    assert_eq!(
        SessionHistoryIdentity::from_json_slice(&identity.to_json_vec().unwrap()).unwrap(),
        identity
    );
}

#[test]
fn final_identity_rejects_invalid_history_source() {
    let err = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        12,
        SessionHistorySourceRef::ClaudeCode {
            config_dir: String::new(),
            working_dir: "/home/user/workspace".to_string(),
            session_id: "session".to_string(),
        },
    )
    .unwrap_err();
    assert_eq!(err, SessionHistoryIdentityError::InvalidHistorySource);
}

#[test]
fn final_identity_rejects_history_source_from_another_framework() {
    let err = SessionHistoryIdentity::new(
        SessionHistoryFramework::Codex,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        12,
        valid_source(),
    )
    .unwrap_err();

    assert_eq!(err, SessionHistoryIdentityError::InvalidHistorySource);
}

#[test]
fn final_identity_debug_redacts_sensitive_fields() {
    let identity = valid_identity();
    let debug = format!("{identity:?}");

    assert!(debug.contains("[redacted]"));
    assert!(!debug.contains(&identity.session_id_hash));
    assert!(!debug.contains(&identity.history_hash));
    assert!(!debug.contains("/home/user/.claude"));
    assert!(!debug.contains("/home/user/workspace"));
}

#[test]
fn final_identity_expectation_matches_identity_from_typed_json() {
    let mut identity = valid_identity();
    for (kind, wire_value) in [
        (SessionHistoryRefKind::Blob, "blob"),
        (SessionHistoryRefKind::LocalHome, "local-home"),
    ] {
        identity.history_ref_kind = kind;
        let expectation: SessionHistoryIdentityExpectation =
            serde_json::from_value(serde_json::json!({
                "framework": "claude-code",
                "sessionIdHash": identity.session_id_hash,
                "historyRefKind": wire_value,
                "historyHash": identity.history_hash,
                "historySizeBytes": identity.history_size_bytes,
            }))
            .unwrap();
        expectation.validate().unwrap();
        assert!(expectation.matches_identity(&identity));
    }
}

#[test]
fn final_identity_expectation_accepts_large_history_size() {
    let expectation = SessionHistoryIdentityExpectation::new(
        SessionHistoryFramework::ClaudeCode,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        u64::MAX,
    )
    .unwrap();

    assert_eq!(expectation.history_size_bytes, u64::MAX);
}

#[test]
fn final_identity_expectation_detects_mismatch() {
    let identity = valid_identity();
    let expectation = SessionHistoryIdentityExpectation::new(
        identity.framework,
        identity.session_id_hash.clone(),
        identity.history_ref_kind,
        "c".repeat(64),
        identity.history_size_bytes,
    )
    .unwrap();

    assert!(!expectation.matches_identity(&identity));
}

#[test]
fn final_identity_expectation_debug_redacts_sensitive_fields() {
    let identity = valid_identity();
    let expectation = SessionHistoryIdentityExpectation::new(
        identity.framework,
        identity.session_id_hash.clone(),
        identity.history_ref_kind,
        identity.history_hash.clone(),
        identity.history_size_bytes,
    )
    .unwrap();
    let debug = format!("{expectation:?}");

    assert!(debug.contains("[redacted]"));
    assert!(!debug.contains(&identity.session_id_hash));
    assert!(!debug.contains(&identity.history_hash));
}
