use guest_contracts::diagnostics::FailureReason;
use sandbox::{
    GuestProcessControlHandle, GuestProcessHandle, GuestProcessWaiter, ProcessControlAck,
    ProcessControlOutcome,
};
use serde_json::json;

use super::*;
use crate::executor::ExecutionFailure;

use super::network_snapshot::run_with_network_snapshot;

async fn run_discovery_failure(
    snapshot: Option<serde_json::Value>,
    framework: AgentFramework,
    reason: Option<FailureReason>,
    error: &str,
) -> ExecutionFailure {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let context = codex_oauth_context();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let (sender, receiver) = tokio::sync::mpsc::channel(1);
    drop(sender);
    // Codex also starts a catalog prefetch process. Bind the failed exit to
    // the Agent handle so concurrent helper waits cannot consume its result.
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
    .with_failure_detail_source(FailureDetailSource::CodexJsonl);
    diagnostic.failure_reason = reason;
    let report = guest_contracts::failure_report::GuestFailureReport::new(
        context.run_id.to_string(),
        Some(error),
        Some(diagnostic),
    )
    .unwrap();
    overrides.push_read_file_result(Ok(Some(report.encode().unwrap())));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    let outcome = run_with_network_snapshot(&factory, &context, &config, snapshot).await;

    let failure = outcome
        .failure
        .expect("discovery failure remains a failed Run");
    assert_eq!(failure.kind, ExecutionFailureKind::Generic);
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, error);
    failure
}

#[tokio::test]
async fn codex_reconnect_preserves_failed_run_and_restores_failure_reason() {
    let failure = run_discovery_failure(
        Some(json!({"state":"available","codex":"reconnect_required"})),
        AgentFramework::Codex,
        None,
        "workspace routing discovery failed",
    )
    .await;

    let diagnostic = failure.diagnostic.unwrap();
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ReconnectRequired)
    );
    assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(diagnostic.framework, AgentFramework::Codex);
    assert_eq!(diagnostic.cli_exit_code, Some(1));
    assert_eq!(diagnostic.failure_detail_source, None);
}

#[tokio::test]
async fn codex_discovery_requires_a_current_codex_failure() {
    for snapshot in [
        json!({"state":"unavailable"}),
        json!({"state":"available"}),
        json!({"state":"available", "antigravity":"reconnect_required"}),
    ] {
        let failure = run_discovery_failure(
            Some(snapshot),
            AgentFramework::Codex,
            None,
            "workspace routing discovery failed",
        )
        .await;
        assert_eq!(failure.diagnostic.unwrap().failure_reason, None);
    }
}

#[tokio::test]
async fn codex_reconnect_keeps_existing_failure_reasons_and_other_failures() {
    for (framework, reason, error) in [
        (
            AgentFramework::Codex,
            Some(FailureReason::ProviderServerError),
            "workspace routing discovery failed",
        ),
        (AgentFramework::Codex, None, "unrelated discovery failure"),
        (
            AgentFramework::ClaudeCode,
            None,
            "workspace routing discovery failed",
        ),
    ] {
        let failure = run_discovery_failure(None, framework, reason, error).await;
        let diagnostic = failure.diagnostic.unwrap();
        assert_eq!(diagnostic.failure_reason, reason);
        assert_eq!(
            diagnostic.failure_detail_source,
            Some(FailureDetailSource::CodexJsonl)
        );
    }
}

#[tokio::test]
async fn codex_deferred_completion_handoff_patches_reclassified_reason_and_preserves_outputs() {
    use api_contracts::generated::types::webhooks::agent::complete::{
        RequestCompletion, RequestFailureReason,
    };
    use guest_contracts::deferred_completion::{DeferredCompletion, GuestOutputs};
    use guest_contracts::stdout_framing::CompletionOwner;

    for (reason, expected_reason) in [
        (
            "reconnect_required",
            RequestFailureReason::ReconnectRequired,
        ),
        (
            "firewall_auth_failed",
            RequestFailureReason::FirewallAuthFailed,
        ),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config(dir.path()).await;
        let context = codex_oauth_context();
        let snapshot = Some(json!({"state":"available", "codex":reason}));
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let (sender, receiver) = tokio::sync::mpsc::channel(4);
        sender
            .send(ProcessOutputChunk {
                bytes: CompletionOwner::Runner.marker().to_vec(),
                truncated: false,
            })
            .await
            .unwrap();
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
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::Codex,
            PromptMetadata::from_prompt("continue"),
        )
        .with_cli_exit_code(1)
        .with_failure_detail_source(FailureDetailSource::CodexJsonl);
        let completion: RequestCompletion = serde_json::from_value(json!({})).unwrap();
        let staged = DeferredCompletion::Guest {
            exit_code: 1,
            failure_reason: Some(RequestFailureReason::Unknown),
            outputs: Box::new(GuestOutputs {
                completion: Some(completion),
                last_event_sequence: Some(29),
                diagnostics: None,
            }),
        }
        .encode(&context.run_id.to_string(), &context.sandbox_token)
        .unwrap();
        let report = guest_contracts::failure_report::GuestFailureReport::new(
            context.run_id.to_string(),
            Some("workspace routing discovery failed"),
            Some(diagnostic),
        )
        .unwrap();
        overrides.push_read_file_result(Ok(Some(report.encode().unwrap())));
        overrides.push_read_file_result(Ok(Some(staged)));
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

        let outcome = run_with_network_snapshot(&factory, &context, &config, snapshot).await;
        let Some(DeferredCompletion::Guest {
            exit_code: 1,
            failure_reason,
            outputs,
        }) = outcome.deferred_completion
        else {
            panic!("expected patched DeferredCompletion::Guest");
        };
        assert_eq!(failure_reason, Some(expected_reason));
        assert!(outputs.completion.is_some());
        assert_eq!(outputs.last_event_sequence, Some(29));
    }
}
