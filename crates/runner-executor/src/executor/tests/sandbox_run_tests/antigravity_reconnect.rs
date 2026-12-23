use guest_contracts::diagnostics::FailureReason;
use runner_provider::http::HttpClient;
use sandbox::{
    GuestProcessControlHandle, GuestProcessHandle, GuestProcessWaiter, ProcessControlAck,
    ProcessControlOutcome,
};
use serde_json::json;

use super::*;
use crate::executor::ExecutionFailure;
use crate::executor::tests::support::{
    sandbox_read_file_error, test_executor_config_with_http, test_executor_http_client,
};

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
async fn antigravity_late_retry_row_preserves_the_reconnect_from_the_next_attempt() {
    let http = test_executor_http_client();
    let url = "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent";
    let mut bytes = jsonl(&reconnect_entry("POST", url));
    // The first request can finish draining after AGY has already retried.
    bytes.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": url,
        "status": 401,
        "firewall_name": "model-provider:antigravity",
        "firewall_error": "antigravity_oauth_retry",
    })));
    let failure = run_antigravity_failure(
        &http,
        Some(&bytes),
        AgentFramework::Antigravity,
        None,
        "Antigravity reported an execution error",
    )
    .await;
    assert_eq!(
        failure.diagnostic.unwrap().failure_reason,
        Some(FailureReason::ReconnectRequired)
    );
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
            "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
            "status": 401,
            "firewall_name": "model-provider:antigravity",
        }),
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

fn local_firewall_auth_entry(
    method: &str,
    url: &str,
    status: u16,
    firewall_error: &str,
) -> serde_json::Value {
    json!({
        "type": "http",
        "action": "ALLOW",
        "method": method,
        "url": url,
        "status": status,
        "firewall_name": "model-provider:antigravity",
        "firewall_error": firewall_error,
    })
}

struct AntigravityRunScenario<'a> {
    network_log: Option<&'a [u8]>,
    reason: Option<FailureReason>,
    error: &'a str,
    cli_termination: Option<guest_contracts::diagnostics::CliTerminationReason>,
    stdout_owner: Option<guest_contracts::stdout_framing::CompletionOwner>,
    stream_overflowed: bool,
    reusable: bool,
    staged_completion: Option<std::io::Result<Option<Vec<u8>>>>,
    mitm_jsonl_flush: Option<runner_network::proxy::MitmJsonlFlushHandle>,
}

async fn run_antigravity_scenario(
    http: &HttpClient,
    scenario: AntigravityRunScenario<'_>,
) -> crate::executor::ExecuteOutcome {
    let dir = tempfile::tempdir().unwrap();
    let mut config = test_executor_config_with_http(dir.path(), http.clone()).await;
    config.mitm_jsonl_flush = scenario.mitm_jsonl_flush;
    let mut context = antigravity_oauth_context();
    if scenario.reusable {
        context.reuse_key = Some("thread:antigravity-test".into());
    }
    if let Some(bytes) = scenario.network_log {
        tokio::fs::write(config.log_paths.network_log(context.run_id), bytes)
            .await
            .unwrap();
    }
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let (sender, receiver) = tokio::sync::mpsc::channel(4);
    if let Some(owner) = scenario.stdout_owner {
        sender
            .send(ProcessOutputChunk {
                bytes: owner.marker().to_vec(),
                truncated: false,
            })
            .await
            .unwrap();
    }
    drop(sender);
    let stream_overflowed = scenario.stream_overflowed;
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
            Box::pin(async move {
                let mut exit = ProcessExit::new(42, 1, Vec::new(), Vec::new());
                exit.stream_overflowed = stream_overflowed;
                Ok(exit)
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
    diagnostic.failure_reason = scenario.reason;
    if let Some(termination) = scenario.cli_termination {
        diagnostic = diagnostic.with_cli_termination(
            guest_contracts::diagnostics::CliTerminationDiagnostic::new(termination),
        );
    }
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(Some(scenario.error.as_bytes().to_vec())));
    if let Some(staged) = scenario.staged_completion {
        overrides
            .push_read_file_result(staged.map_err(|err| sandbox_read_file_error(err.to_string())));
    }
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    run_new_sandbox_outcome(&factory, &context, &config, &default_params())
        .await
        .unwrap()
}

#[tokio::test]
async fn antigravity_local_firewall_auth_failures_classify_as_firewall_auth_failed() {
    let http = test_executor_http_client();
    for (method, url, status, firewall_error, initial_reason, error) in [
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
            502,
            "auth_failed",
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
            "GET",
            "https://www.googleapis.com/oauth2/v2/userinfo?alt=json",
            502,
            "invalid_resolved_auth_header",
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
        (
            "POST",
            "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
            503,
            "firewall_auth_fetch_saturated",
            Some(FailureReason::ProviderServerError),
            "Antigravity's model provider returned a server error",
        ),
        (
            "GET",
            "https://aicode.googleapis.com/v1alpha:fetchConfig",
            502,
            "auth_failed",
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
    ] {
        let failure = run_antigravity_failure(
            &http,
            Some(&jsonl(&local_firewall_auth_entry(
                method,
                url,
                status,
                firewall_error,
            ))),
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
}

#[tokio::test]
async fn antigravity_local_firewall_auth_enforces_allow_status_supersession_and_no_termination() {
    let http = test_executor_http_client();
    let base = local_firewall_auth_entry(
        "POST",
        "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        502,
        "auth_failed",
    );

    let mut missing_action = base.clone();
    missing_action.as_object_mut().unwrap().remove("action");
    let mut upstream_502 = base.clone();
    upstream_502
        .as_object_mut()
        .unwrap()
        .remove("firewall_error");
    let mut wrong_action_block = base.clone();
    wrong_action_block["action"] = json!("BLOCK");
    let mut wrong_action_deny = base.clone();
    wrong_action_deny["action"] = json!("DENY");
    let mut wrong_status_for_auth_failed = base.clone();
    wrong_status_for_auth_failed["status"] = json!(503);
    let wrong_status_for_saturated = local_firewall_auth_entry(
        "POST",
        "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        502,
        "firewall_auth_fetch_saturated",
    );
    let mut token_refresh_failed = base.clone();
    token_refresh_failed["firewall_error"] = json!("TOKEN_REFRESH_FAILED");
    let mut superseded_by_200 = jsonl(&base);
    superseded_by_200.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "ALLOW",
        "method": "POST",
        "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        "status": 200,
    })));

    for bytes in [
        jsonl(&missing_action),
        jsonl(&upstream_502),
        jsonl(&wrong_action_block),
        jsonl(&wrong_action_deny),
        jsonl(&wrong_status_for_auth_failed),
        jsonl(&wrong_status_for_saturated),
        jsonl(&token_refresh_failed),
        superseded_by_200,
    ] {
        let failure = run_antigravity_failure(
            &http,
            Some(&bytes),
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

    // A later denied token-refresh attempt does not supersede the earlier 502 auth_failed row.
    let mut followed_by_denied_refresh = jsonl(&base);
    followed_by_denied_refresh.extend_from_slice(&jsonl(&json!({
        "type": "http",
        "action": "DENY",
        "method": "POST",
        "url": "https://oauth2.googleapis.com/token",
        "status": 403,
        "firewall_name": "model-provider:antigravity",
    })));
    let failure = run_antigravity_failure(
        &http,
        Some(&followed_by_denied_refresh),
        AgentFramework::Antigravity,
        Some(FailureReason::UnsupportedModel),
        "Antigravity reported that the selected model is unavailable",
    )
    .await;
    assert_eq!(
        failure.diagnostic.unwrap().failure_reason,
        Some(FailureReason::FirewallAuthFailed)
    );

    // Guest-initiated terminations are not eligible for network-auth reclassification.
    for termination in [
        guest_contracts::diagnostics::CliTerminationReason::UserCancellation,
        guest_contracts::diagnostics::CliTerminationReason::StuckToolWatchdog,
    ] {
        let bytes = jsonl(&base);
        let outcome = run_antigravity_scenario(
            &http,
            AntigravityRunScenario {
                network_log: Some(&bytes),
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: Some(termination),
                stdout_owner: None,
                stream_overflowed: false,
                reusable: false,
                staged_completion: None,
                mitm_jsonl_flush: None,
            },
        )
        .await;
        let diagnostic = outcome.failure.unwrap().diagnostic.unwrap();
        assert_eq!(
            diagnostic.failure_reason,
            Some(FailureReason::UnsupportedModel)
        );
        assert_eq!(
            diagnostic.failure_detail_source,
            Some(FailureDetailSource::AntigravityResult)
        );
    }
}

#[tokio::test]
async fn antigravity_flushes_mitm_network_log_before_classifying_firewall_auth_failure() {
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::PermissionsExt;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::UnixListener;

    let http = test_executor_http_client();
    let control_dir = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let dir_fd = std::fs::File::open(control_dir.path()).unwrap();
    let listener =
        UnixListener::bind(format!("/proc/self/fd/{}/control.sock", dir_fd.as_raw_fd())).unwrap();
    let (mitm, _crash_rx) = runner_network::proxy::MitmProxy::noop();
    mitm.set_control_directory_for_test(control_dir.path().to_path_buf());
    let flush_handle = mitm.jsonl_flush_handle();

    let flush_row = jsonl(&local_firewall_auth_entry(
        "POST",
        "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        502,
        "auth_failed",
    ));
    let expected_run_id = antigravity_oauth_context().run_id;
    let flush_task = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let size = stream.read_u32().await.unwrap() as usize;
        let mut bytes = vec![0; size];
        stream.read_exact(&mut bytes).await.unwrap();
        let request: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "logs.flush");
        assert_eq!(request["generation"], "test-usage-state-id");
        assert_eq!(request["params"]["runId"], json!(expected_run_id));
        let log_path = request["params"]["path"].as_str().unwrap();
        // Write the network log row ONLY when logs.flush arrives so this test
        // fails if classification reads network.jsonl before flushing MITM.
        tokio::fs::write(log_path, &flush_row).await.unwrap();
        let response = serde_json::to_vec(&json!({
            "requestId": request["requestId"],
            "generation": request["generation"],
            "type": "result",
            "data": {
                "runId": request["params"]["runId"],
                "path": request["params"]["path"],
                "boundary": 1,
                "pending": 0,
                "state": "processed",
            }
        }))
        .unwrap();
        stream.write_u32(response.len() as u32).await.unwrap();
        stream.write_all(&response).await.unwrap();
    });

    let outcome = run_antigravity_scenario(
        &http,
        AntigravityRunScenario {
            network_log: None,
            reason: Some(FailureReason::UnsupportedModel),
            error: "Antigravity reported that the selected model is unavailable",
            cli_termination: None,
            stdout_owner: None,
            stream_overflowed: false,
            reusable: false,
            staged_completion: None,
            mitm_jsonl_flush: Some(flush_handle),
        },
    )
    .await;

    tokio::time::timeout(Duration::from_secs(5), flush_task)
        .await
        .unwrap()
        .unwrap();
    let diagnostic = outcome.failure.unwrap().diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::FirewallAuthFailed)
    );
    assert_eq!(diagnostic.failure_detail_source, None);
}

#[tokio::test]
async fn antigravity_deferred_completion_handoff_patches_reclassified_reason_and_preserves_outputs()
{
    use api_contracts::generated::types::webhooks::agent::complete::{
        RequestCompletion, RequestFailureReason,
    };
    use guest_contracts::deferred_completion::{DeferredCompletion, GuestOutputs};
    use guest_contracts::stdout_framing::CompletionOwner;

    let http = test_executor_http_client();
    let context = antigravity_oauth_context();
    let make_staged = |reason: Option<RequestFailureReason>| {
        let completion: RequestCompletion = serde_json::from_value(json!({})).unwrap();
        DeferredCompletion::Guest {
            exit_code: 1,
            failure_reason: reason,
            outputs: Box::new(GuestOutputs {
                completion: Some(completion),
                last_event_sequence: Some(17),
                diagnostics: Some(json!({"usage": {"input": 5}})),
            }),
        }
        .encode(&context.run_id.to_string(), &context.sandbox_token)
        .unwrap()
    };

    for (reusable, network_entry, expected_reason) in [
        (
            false,
            local_firewall_auth_entry(
                "POST",
                "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
                502,
                "auth_failed",
            ),
            RequestFailureReason::FirewallAuthFailed,
        ),
        (
            true,
            local_firewall_auth_entry(
                "POST",
                "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
                503,
                "firewall_auth_fetch_saturated",
            ),
            RequestFailureReason::FirewallAuthFailed,
        ),
        (
            false,
            load_code_assist_reconnect(),
            RequestFailureReason::ReconnectRequired,
        ),
        (
            false,
            json!({
                "type": "http",
                "action": "ALLOW",
                "method": "POST",
                "url": "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
                "status": 200,
            }),
            RequestFailureReason::UnsupportedModel,
        ),
    ] {
        let bytes = jsonl(&network_entry);
        let outcome = run_antigravity_scenario(
            &http,
            AntigravityRunScenario {
                network_log: Some(&bytes),
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: None,
                stdout_owner: Some(CompletionOwner::Runner),
                stream_overflowed: false,
                reusable,
                staged_completion: Some(Ok(Some(make_staged(Some(
                    RequestFailureReason::UnsupportedModel,
                ))))),
                mitm_jsonl_flush: None,
            },
        )
        .await;

        let Some(DeferredCompletion::Guest {
            exit_code,
            failure_reason,
            outputs,
        }) = outcome.deferred_completion
        else {
            panic!("expected DeferredCompletion::Guest for reusable={reusable}");
        };
        assert_eq!(exit_code, 1);
        assert_eq!(failure_reason, Some(expected_reason));
        assert!(outputs.completion.is_some());
        assert_eq!(outputs.last_event_sequence, Some(17));
        assert_eq!(outputs.diagnostics, Some(json!({"usage": {"input": 5}})));
    }
}

#[tokio::test]
async fn antigravity_deferred_completion_handoff_handles_overflow_missing_file_and_cancelled_guard()
{
    use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
    use guest_contracts::deferred_completion::{DeferredCompletion, GuestOutputs};
    use guest_contracts::stdout_framing::CompletionOwner;

    let http = test_executor_http_client();
    let context = antigravity_oauth_context();
    let auth_failed_log = jsonl(&local_firewall_auth_entry(
        "POST",
        "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
        502,
        "auth_failed",
    ));

    // Overflowed stdout wipes the owner trailer on a non-reusable run, but
    // network_auth_enrichment != Ineligible still reads and patches the staged file.
    let staged = DeferredCompletion::Guest {
        exit_code: 1,
        failure_reason: Some(RequestFailureReason::UnsupportedModel),
        outputs: Box::new(GuestOutputs {
            completion: None,
            last_event_sequence: Some(11),
            diagnostics: None,
        }),
    }
    .encode(&context.run_id.to_string(), &context.sandbox_token)
    .unwrap();
    let overflow_outcome = run_antigravity_scenario(
        &http,
        AntigravityRunScenario {
            network_log: Some(&auth_failed_log),
            reason: Some(FailureReason::UnsupportedModel),
            error: "Antigravity reported that the selected model is unavailable",
            cli_termination: None,
            stdout_owner: Some(CompletionOwner::Runner),
            stream_overflowed: true,
            reusable: false,
            staged_completion: Some(Ok(Some(staged))),
            mitm_jsonl_flush: None,
        },
    )
    .await;
    let Some(DeferredCompletion::Guest {
        exit_code: 1,
        failure_reason,
        outputs,
    }) = overflow_outcome.deferred_completion
    else {
        panic!("expected overflowed run to read and patch DeferredCompletion::Guest");
    };
    assert_eq!(
        failure_reason,
        Some(RequestFailureReason::FirewallAuthFailed)
    );
    assert_eq!(outputs.last_event_sequence, Some(11));

    // When Guest emitted CompletionOwner::Runner but the staged file is missing or invalid,
    // Runner falls back to DeferredCompletion::Runner with the reclassified diagnostic.
    for staged_result in [Ok(None), Ok(Some(b"corrupt".to_vec()))] {
        let missing_outcome = run_antigravity_scenario(
            &http,
            AntigravityRunScenario {
                network_log: Some(&auth_failed_log),
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: None,
                stdout_owner: Some(CompletionOwner::Runner),
                stream_overflowed: false,
                reusable: false,
                staged_completion: Some(staged_result),
                mitm_jsonl_flush: None,
            },
        )
        .await;
        assert!(matches!(
            missing_outcome.deferred_completion,
            Some(DeferredCompletion::Runner)
        ));
        assert_eq!(
            missing_outcome
                .failure
                .unwrap()
                .diagnostic
                .unwrap()
                .failure_reason,
            Some(FailureReason::FirewallAuthFailed)
        );
    }

    // A staged completion with failure_reason == None (e.g. cancelled) is never overwritten.
    let cancelled_staged = DeferredCompletion::Guest {
        exit_code: 1,
        failure_reason: None,
        outputs: Box::new(GuestOutputs {
            completion: None,
            last_event_sequence: None,
            diagnostics: None,
        }),
    }
    .encode(&context.run_id.to_string(), &context.sandbox_token)
    .unwrap();
    let cancelled_outcome = run_antigravity_scenario(
        &http,
        AntigravityRunScenario {
            network_log: Some(&auth_failed_log),
            reason: Some(FailureReason::UnsupportedModel),
            error: "Antigravity reported that the selected model is unavailable",
            cli_termination: None,
            stdout_owner: Some(CompletionOwner::Runner),
            stream_overflowed: false,
            reusable: false,
            staged_completion: Some(Ok(Some(cancelled_staged))),
            mitm_jsonl_flush: None,
        },
    )
    .await;
    let Some(DeferredCompletion::Guest { failure_reason, .. }) =
        cancelled_outcome.deferred_completion
    else {
        panic!("expected DeferredCompletion::Guest");
    };
    assert_eq!(failure_reason, None);
}
