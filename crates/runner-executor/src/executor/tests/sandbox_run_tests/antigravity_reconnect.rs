use guest_contracts::diagnostics::FailureReason;
use runner_provider::http::HttpClient;
use sandbox::{
    GuestProcessControlHandle, GuestProcessHandle, GuestProcessWaiter, ProcessControlAck,
    ProcessControlOutcome,
};
use serde_json::json;

use super::*;
use crate::executor::ExecutionFailure;
use crate::executor::tests::support::{test_executor_config_with_http, test_executor_http_client};

fn reconnect_entry(method: &str, url: &str) -> serde_json::Value {
    json!({
        "type": "http",
        "action": "ALLOW",
        "method": method,
        "url": url,
        "status": 502,
        "firewall_name": "model-provider:antigravity",
        "firewall_error": "antigravity_oauth_reconnect_required",
    })
}

fn load_code_assist_reconnect() -> serde_json::Value {
    reconnect_entry(
        "POST",
        "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
    )
}

fn jsonl(entry: &serde_json::Value) -> Vec<u8> {
    let mut bytes = serde_json::to_vec(entry).unwrap();
    bytes.push(b'\n');
    bytes
}

async fn run_antigravity_failure(
    http: &HttpClient,
    network_log: Option<&[u8]>,
    framework: AgentFramework,
    reason: Option<FailureReason>,
    error: &str,
) -> ExecutionFailure {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config_with_http(dir.path(), http.clone()).await;
    let context = antigravity_oauth_context();
    if let Some(bytes) = network_log {
        tokio::fs::write(config.log_paths.network_log(context.run_id), bytes)
            .await
            .unwrap();
    }
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let (sender, receiver) = tokio::sync::mpsc::channel(1);
    drop(sender);
    overrides.push_start_agent_process_handle(GuestProcessHandle::new(
        42,
        Some(receiver),
        Some(GuestProcessControlHandle::new_with_outcome(
            |message_id, _, _| {
                Box::pin(async move {
                    ProcessControlOutcome::Delivered(ProcessControlAck { message_id })
                })
            },
        )),
        GuestProcessWaiter::new(|_| {
            Box::pin(async { Ok(ProcessExit::new(42, 1, Vec::new(), Vec::new())) })
        }),
    ));
    let mut diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        framework,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::AntigravityResult);
    diagnostic.failure_reason = reason;
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(Some(error.as_bytes().to_vec())));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    let outcome = run_new_sandbox_outcome(&factory, &context, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome
        .failure
        .expect("Antigravity failure remains a failed Run");
    assert_eq!(failure.kind, ExecutionFailureKind::Generic);
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, error);
    failure
}

#[tokio::test]
async fn antigravity_reconnect_enriches_bootstrap_credential_and_mid_run_502_failures() {
    let http = test_executor_http_client();
    for (method, url, initial_reason, error) in [
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            None,
            "Antigravity reported an execution error",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
            None,
            "Antigravity reported an execution error",
        ),
        (
            "GET",
            "https://www.googleapis.com/oauth2/v2/userinfo?alt=json",
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
        (
            "GET",
            "https://aicode.googleapis.com/v1alpha:fetchConfig",
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            Some(FailureReason::UnsupportedModel),
            "Antigravity reported that the selected model is unavailable",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
            Some(FailureReason::UnsupportedModel),
            "Antigravity reported that the selected model is unavailable",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
            Some(FailureReason::ProviderServerError),
            "Antigravity's model provider returned a server error",
        ),
    ] {
        let failure = run_antigravity_failure(
            &http,
            Some(&jsonl(&reconnect_entry(method, url))),
            AgentFramework::Antigravity,
            initial_reason,
            error,
        )
        .await;

        let diagnostic = failure.diagnostic.unwrap();
        assert_eq!(
            diagnostic.failure_reason,
            Some(FailureReason::ReconnectRequired),
            "{method} {url}"
        );
        assert_eq!(diagnostic.failure_detail_source, None);
    }
}

#[tokio::test]
async fn antigravity_reconnect_ignores_subsequent_denied_refresh_and_unlisted_paths() {
    let http = test_executor_http_client();
    let mut bytes = jsonl(&load_code_assist_reconnect());
    bytes.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "DENY",
        "method": "POST",
        "url": "https://oauth2.googleapis.com/token",
        "status": 403,
        "firewall_name": "model-provider:antigravity",
    })));
    bytes.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "DENY",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:unlistedMethod",
        "status": 403,
        "firewall_name": "model-provider:antigravity",
    })));

    let failure = run_antigravity_failure(
        &http,
        Some(&bytes),
        AgentFramework::Antigravity,
        None,
        "Antigravity reported an execution error",
    )
    .await;

    let diagnostic = failure.diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ReconnectRequired)
    );
    assert_eq!(diagnostic.failure_detail_source, None);
}

#[tokio::test]
async fn antigravity_reconnect_requires_managed_auth_evidence() {
    let http = test_executor_http_client();
    let original = load_code_assist_reconnect();
    let mut cases = Vec::new();
    for (field, value) in [
        ("type", json!("tcp")),
        ("method", json!("GET")),
        ("status", json!(401)),
        ("action", json!("DENY")),
        ("firewall_name", json!("model-provider:codex-oauth-token")),
        ("firewall_error", json!("TOKEN_REFRESH_FAILED")),
        (
            "url",
            json!("https://example.com/v1internal:loadCodeAssist"),
        ),
        ("url", json!("https://oauth2.googleapis.com/token")),
        (
            "url",
            json!("http://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist"),
        ),
        (
            "url",
            json!("https://daily-cloudcode-pa.googleapis.com:8443/v1internal:loadCodeAssist"),
        ),
    ] {
        let mut entry = original.clone();
        entry[field] = value;
        cases.push(jsonl(&entry));
    }
    cases.push(jsonl(&json!({"response_body": original})));
    cases.push(serde_json::to_vec(&load_code_assist_reconnect()).unwrap());
    cases.push(b"malformed JSON\n".to_vec());

    for bytes in &cases {
        let failure = run_antigravity_failure(
            &http,
            Some(bytes),
            AgentFramework::Antigravity,
            None,
            "Antigravity reported an execution error",
        )
        .await;
        assert_eq!(failure.diagnostic.unwrap().failure_reason, None);
    }
}

#[tokio::test]
async fn antigravity_reconnect_preserves_unrelated_confirmed_reasons_and_other_frameworks() {
    let http = test_executor_http_client();
    let bytes = jsonl(&load_code_assist_reconnect());
    for (framework, reason) in [
        (AgentFramework::Antigravity, Some(FailureReason::UsageLimit)),
        (
            AgentFramework::Antigravity,
            Some(FailureReason::ContextWindowExceeded),
        ),
        (AgentFramework::ClaudeCode, None),
        (AgentFramework::Codex, None),
    ] {
        let failure = run_antigravity_failure(
            &http,
            Some(&bytes),
            framework,
            reason,
            "Antigravity reported an execution error",
        )
        .await;
        let diagnostic = failure.diagnostic.unwrap();
        assert_eq!(diagnostic.failure_reason, reason);
        assert_eq!(
            diagnostic.failure_detail_source,
            Some(FailureDetailSource::AntigravityResult)
        );
    }
}

#[tokio::test]
async fn antigravity_reconnect_discards_evidence_superseded_by_later_provider_response() {
    let http = test_executor_http_client();
    for latest in [
        json!({
            "type": "http",
            "action": "ALLOW",
            "method": "POST",
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            "status": 200,
        }),
        json!({
            "type": "http",
            "action": "ALLOW",
            "method": "POST",
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
            "status": 502,
            "firewall_name": "model-provider:antigravity",
            "firewall_error": "TOKEN_REFRESH_FAILED",
        }),
        json!({
            "type": "http",
            "action": "BLOCK",
            "method": "POST",
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            "status": 424,
            "firewall_name": "model-provider:antigravity",
            "firewall_error": "connector_not_configured",
        }),
    ] {
        let mut bytes = jsonl(&load_code_assist_reconnect());
        bytes.extend_from_slice(&jsonl(&latest));
        let failure = run_antigravity_failure(
            &http,
            Some(&bytes),
            AgentFramework::Antigravity,
            None,
            "Antigravity reported an execution error",
        )
        .await;
        assert_eq!(failure.diagnostic.unwrap().failure_reason, None);
    }

    // When fetchAvailableModels succeeds with HTTP 200 (no reconnect failure),
    // the Guest's UnsupportedModel classification and detail source are preserved.
    let ok_models = jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        "status": 200,
    }));
    let failure = run_antigravity_failure(
        &http,
        Some(&ok_models),
        AgentFramework::Antigravity,
        Some(FailureReason::UnsupportedModel),
        "Antigravity reported that the selected model is unavailable",
    )
    .await;
    let diagnostic = failure.diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::UnsupportedModel)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::AntigravityResult)
    );
}

#[tokio::test]
async fn antigravity_local_firewall_auth_failures_override_misclassified_bootstrap_and_mid_run_errors()
 {
    let http = test_executor_http_client();
    for (method, url, status, firewall_error, initial_reason, error) in [
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            502,
            "auth_failed",
            Some(FailureReason::UnsupportedModel),
            "Antigravity reported that the selected model is unavailable",
        ),
        (
            "GET",
            "https://www.googleapis.com/oauth2/v2/userinfo?alt=json",
            502,
            "auth_failed",
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
            503,
            "firewall_auth_fetch_saturated",
            Some(FailureReason::UnsupportedModel),
            "Antigravity reported that the selected model is unavailable",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            502,
            "invalid_auth_expiry",
            None,
            "Antigravity reported an execution error",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
            502,
            "invalid_resolved_auth_header",
            Some(FailureReason::ProviderServerError),
            "Antigravity's model provider returned a server error",
        ),
    ] {
        let entry = json!({
            "type": "http",
            "action": "ALLOW",
            "method": method,
            "url": url,
            "status": status,
            "firewall_name": "model-provider:antigravity",
            "firewall_error": firewall_error,
        });
        let failure = run_antigravity_failure(
            &http,
            Some(&jsonl(&entry)),
            AgentFramework::Antigravity,
            initial_reason,
            error,
        )
        .await;

        let diagnostic = failure.diagnostic.unwrap();
        assert_eq!(
            diagnostic.failure_reason,
            Some(FailureReason::FirewallAuthFailed),
            "{method} {url} {status} {firewall_error}"
        );
        assert_eq!(diagnostic.failure_detail_source, None);
    }

    // Earlier auth_failed followed by a later successful fetchAvailableModels 200
    // must preserve genuine UnsupportedModel.
    let mut recovered = jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
        "status": 502,
        "firewall_name": "model-provider:antigravity",
        "firewall_error": "auth_failed",
    }));
    recovered.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        "status": 200,
        "firewall_name": "model-provider:antigravity",
    })));
    let failure = run_antigravity_failure(
        &http,
        Some(&recovered),
        AgentFramework::Antigravity,
        Some(FailureReason::UnsupportedModel),
        "Antigravity reported that the selected model is unavailable",
    )
    .await;
    let diagnostic = failure.diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::UnsupportedModel)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::AntigravityResult)
    );

    // Upstream 502 without firewall_error must preserve ProviderServerError.
    let upstream_502 = jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
        "status": 502,
        "firewall_name": "model-provider:antigravity",
    }));
    let failure = run_antigravity_failure(
        &http,
        Some(&upstream_502),
        AgentFramework::Antigravity,
        Some(FailureReason::ProviderServerError),
        "Antigravity's model provider returned a server error",
    )
    .await;
    assert_eq!(
        failure.diagnostic.unwrap().failure_reason,
        Some(FailureReason::ProviderServerError)
    );
}

#[tokio::test]
async fn antigravity_enrichment_flushes_mitm_jsonl_before_reading_network_log() {
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::PermissionsExt;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::UnixListener;

    let http = test_executor_http_client();
    let dir = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let mut config = test_executor_config_with_http(dir.path(), http).await;
    let context = antigravity_oauth_context();
    let network_log_path = config.log_paths.network_log(context.run_id);

    let control_dir = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let dir_fd = std::fs::File::open(control_dir.path()).unwrap();
    let listener =
        UnixListener::bind(format!("/proc/self/fd/{}/control.sock", dir_fd.as_raw_fd())).unwrap();
    let expected_run_id = context.run_id;
    let write_path = network_log_path.clone();
    let flush_server = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let size = stream.read_u32().await.unwrap() as usize;
        let mut bytes = vec![0; size];
        stream.read_exact(&mut bytes).await.unwrap();
        let request: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "logs.flush");
        assert_eq!(request["generation"], "gen-1");
        assert_eq!(request["params"]["runId"], json!(expected_run_id));

        let row = json!({
            "type": "http",
            "action": "ALLOW",
            "method": "POST",
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
            "status": 502,
            "firewall_name": "model-provider:antigravity",
            "firewall_error": "auth_failed",
        });
        tokio::fs::write(&write_path, jsonl(&row)).await.unwrap();

        let response = serde_json::to_vec(&json!({
            "requestId": request["requestId"],
            "generation": request["generation"],
            "type": "result",
            "data": {
                "runId": expected_run_id,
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

    let flush_handle = runner_network::proxy::MitmJsonlFlushHandle::for_test_control(
        control_dir.path().to_path_buf(),
        "gen-1",
    );
    let flush_handle_for_waiter = flush_handle.clone();
    config.mitm_jsonl_flush = Some(flush_handle);

    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let (sender, receiver) = tokio::sync::mpsc::channel(1);
    drop(sender);
    overrides.push_start_agent_process_handle(GuestProcessHandle::new(
        42,
        Some(receiver),
        Some(GuestProcessControlHandle::new_with_outcome(
            |message_id, _, _| {
                Box::pin(async move {
                    ProcessControlOutcome::Delivered(ProcessControlAck { message_id })
                })
            },
        )),
        GuestProcessWaiter::new(move |_| {
            let flush_handle = flush_handle_for_waiter.clone();
            Box::pin(async move {
                // Simulate a mid-run MITM restart/transition after execution
                // started; post-exit enrichment must still flush the generation
                // frozen before execution.
                flush_handle.set_test_control(None);
                Ok(ProcessExit::new(42, 1, Vec::new(), Vec::new()))
            })
        }),
    ));
    let mut diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::AntigravityResult);
    diagnostic.failure_reason = Some(FailureReason::UnsupportedModel);
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(Some(
        b"Antigravity reported that the selected model is unavailable".to_vec(),
    )));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    let outcome = run_new_sandbox_outcome(&factory, &context, &config, &default_params())
        .await
        .unwrap();
    flush_server.await.unwrap();

    let diagnostic = outcome.failure.unwrap().diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::FirewallAuthFailed)
    );
    assert_eq!(diagnostic.failure_detail_source, None);
}
