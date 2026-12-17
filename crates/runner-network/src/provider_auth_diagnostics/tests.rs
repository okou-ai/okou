use std::os::fd::AsRawFd;
use std::os::unix::fs::PermissionsExt;

use guest_contracts::diagnostics::{AgentFramework, FailureReason};
use runner_types::ids::RunId;
use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::UnixListener;

use super::*;
use crate::proxy::MitmJsonlFlushHandle;

fn jsonl(entry: &serde_json::Value) -> Vec<u8> {
    let mut bytes = serde_json::to_vec(entry).unwrap();
    bytes.push(b'\n');
    bytes
}

fn antigravity_entry(status: u16, action: &str, firewall_error: Option<&str>) -> serde_json::Value {
    let mut value = json!({
        "type": "http",
        "action": action,
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
        "status": status,
        "firewall_name": "model-provider:antigravity",
    });
    if let Some(code) = firewall_error {
        value["firewall_error"] = json!(code);
    }
    value
}

#[test]
fn kind_maps_supported_frameworks_and_cli_agent_types() {
    assert_eq!(
        ProviderNetworkAuthKind::from_framework(AgentFramework::Antigravity),
        Some(ProviderNetworkAuthKind::Antigravity)
    );
    assert_eq!(
        ProviderNetworkAuthKind::from_framework(AgentFramework::Codex),
        Some(ProviderNetworkAuthKind::Codex)
    );
    assert_eq!(
        ProviderNetworkAuthKind::from_framework(AgentFramework::ClaudeCode),
        None
    );
    assert_eq!(
        ProviderNetworkAuthKind::from_framework(AgentFramework::Pi),
        None
    );

    assert_eq!(
        ProviderNetworkAuthKind::from_cli_agent_type("antigravity"),
        Some(ProviderNetworkAuthKind::Antigravity)
    );
    assert_eq!(
        ProviderNetworkAuthKind::from_cli_agent_type("codex"),
        Some(ProviderNetworkAuthKind::Codex)
    );
    assert_eq!(
        ProviderNetworkAuthKind::from_cli_agent_type("claude-code"),
        None
    );
    assert_eq!(ProviderNetworkAuthKind::from_cli_agent_type("pi"), None);
    assert_eq!(ProviderNetworkAuthKind::from_cli_agent_type(""), None);
}

#[tokio::test]
async fn classifies_antigravity_local_firewall_auth_failures_and_reconnect() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("network.jsonl");

    for (status, code, expected) in [
        (
            502,
            "antigravity_oauth_reconnect_required",
            FailureReason::ReconnectRequired,
        ),
        (502, "auth_failed", FailureReason::FirewallAuthFailed),
        (
            502,
            "invalid_auth_expiry",
            FailureReason::FirewallAuthFailed,
        ),
        (
            502,
            "invalid_resolved_auth_header",
            FailureReason::FirewallAuthFailed,
        ),
        (
            503,
            "firewall_auth_fetch_saturated",
            FailureReason::FirewallAuthFailed,
        ),
    ] {
        let entry = antigravity_entry(status, "ALLOW", Some(code));
        tokio::fs::write(&path, jsonl(&entry)).await.unwrap();
        assert_eq!(
            classify_provider_network_auth_failure(
                &path,
                None,
                ProviderNetworkAuthKind::Antigravity
            )
            .await,
            Some(expected),
            "status={status} code={code}"
        );
    }
}

#[tokio::test]
async fn rejects_non_local_auth_errors_and_wrong_status_or_action() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("network.jsonl");

    for entry in [
        // Upstream OAuth refresh failure (non-reconnect)
        antigravity_entry(502, "ALLOW", Some("TOKEN_REFRESH_FAILED")),
        antigravity_entry(502, "ALLOW", Some("TOKEN_ACCESS_RESOLUTION_FAILED")),
        // Upstream Google 502 without firewall_error
        antigravity_entry(502, "ALLOW", None),
        // Business blocks
        antigravity_entry(424, "BLOCK", Some("connector_not_configured")),
        antigravity_entry(402, "BLOCK", Some("insufficient_credits")),
        // Wrong status for auth_failed or saturated
        antigravity_entry(503, "ALLOW", Some("auth_failed")),
        antigravity_entry(502, "ALLOW", Some("firewall_auth_fetch_saturated")),
        // Wrong action
        antigravity_entry(502, "BLOCK", Some("auth_failed")),
        antigravity_entry(502, "DENY", Some("auth_failed")),
        // Successful response
        antigravity_entry(200, "ALLOW", None),
    ] {
        tokio::fs::write(&path, jsonl(&entry)).await.unwrap();
        assert_eq!(
            classify_provider_network_auth_failure(
                &path,
                None,
                ProviderNetworkAuthKind::Antigravity
            )
            .await,
            None,
            "unexpected classification for {entry}"
        );
    }
}

#[tokio::test]
async fn classifies_codex_workspace_discovery_local_firewall_auth_failure() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("network.jsonl");
    let entry = json!({
        "type": "http",
        "action": "ALLOW",
        "method": "GET",
        "url": "https://chatgpt.com/backend-api/wham/accounts/check?workspace=default",
        "status": 502,
        "firewall_name": "model-provider:codex-oauth-token",
        "firewall_error": "auth_failed",
    });
    tokio::fs::write(&path, jsonl(&entry)).await.unwrap();
    assert_eq!(
        classify_provider_network_auth_failure(&path, None, ProviderNetworkAuthKind::Codex).await,
        Some(FailureReason::FirewallAuthFailed)
    );
}

#[tokio::test]
async fn flushes_mitm_jsonl_before_reading_network_log() {
    let directory = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let run_id = RunId::new_v4();
    let network_log_path = directory.path().join(format!("network-{run_id}.jsonl"));
    let dir_fd = std::fs::File::open(directory.path()).unwrap();
    let listener =
        UnixListener::bind(format!("/proc/self/fd/{}/control.sock", dir_fd.as_raw_fd())).unwrap();
    let write_path = network_log_path.clone();
    let server = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let size = stream.read_u32().await.unwrap() as usize;
        let mut bytes = vec![0; size];
        stream.read_exact(&mut bytes).await.unwrap();
        let request: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "logs.flush");
        assert_eq!(request["params"]["runId"], json!(run_id));
        assert_eq!(request["params"]["path"], json!(write_path));

        // Simulate MITM's async writer flushing the failing 502 row only when
        // `logs.flush` is requested.
        let row = antigravity_entry(502, "ALLOW", Some("auth_failed"));
        tokio::fs::write(&write_path, jsonl(&row)).await.unwrap();

        let response = serde_json::to_vec(&json!({
            "requestId": request["requestId"],
            "generation": request["generation"],
            "type": "result",
            "data": {
                "runId": run_id,
                "path": write_path,
                "boundary": 1,
                "pending": 0,
                "state": "processed",
            }
        }))
        .unwrap();
        stream.write_u32(response.len() as u32).await.unwrap();
        stream.write_all(&response).await.unwrap();
    });

    let flush_handle =
        MitmJsonlFlushHandle::for_test_control(directory.path().to_path_buf(), "gen-1");
    let run_flush = flush_handle.for_run(run_id, network_log_path.clone());
    let classified = classify_provider_network_auth_failure(
        &network_log_path,
        Some(&run_flush),
        ProviderNetworkAuthKind::Antigravity,
    )
    .await;
    server.await.unwrap();

    assert_eq!(classified, Some(FailureReason::FirewallAuthFailed));
}

#[tokio::test]
async fn ignores_trailing_unterminated_rows_and_respects_tail_window() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("network.jsonl");

    // Trailing unterminated row must reject evidence.
    let mut unterminated = jsonl(&antigravity_entry(502, "ALLOW", Some("auth_failed")));
    unterminated.extend_from_slice(br#"{"type":"http","status":200"#);
    tokio::fs::write(&path, &unterminated).await.unwrap();
    assert_eq!(
        classify_provider_network_auth_failure(&path, None, ProviderNetworkAuthKind::Antigravity)
            .await,
        None
    );

    // Log larger than 128 KiB still reads the latest row in the tail window.
    let padding_line = jsonl(&json!({"type": "dns", "domain": "example.com"}));
    let mut large = Vec::with_capacity(140 * 1024);
    while large.len() < 135 * 1024 {
        large.extend_from_slice(&padding_line);
    }
    large.extend_from_slice(&jsonl(&antigravity_entry(
        502,
        "ALLOW",
        Some("auth_failed"),
    )));
    tokio::fs::write(&path, &large).await.unwrap();
    assert_eq!(
        classify_provider_network_auth_failure(&path, None, ProviderNetworkAuthKind::Antigravity)
            .await,
        Some(FailureReason::FirewallAuthFailed)
    );
}
