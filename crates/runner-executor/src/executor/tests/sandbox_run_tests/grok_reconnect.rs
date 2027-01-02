use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
use guest_contracts::deferred_completion::{DeferredCompletion, GuestOutputs};
use guest_contracts::diagnostics::FailureReason;
use guest_contracts::failure_report::GuestFailureReport;
use serde_json::json;

use super::network_snapshot::run_with_network_snapshot;
use super::*;

#[tokio::test]
async fn grok_recovery_matches_the_failed_stage_and_preserves_guest_outputs() {
    let mut context = minimal_context();
    context.cli_agent_type = "grok".into();
    context.platform_environment.extend([
        ("OKOU_GROK_MODEL".into(), "grok-4.7".into()),
        ("OKOU_GROK_VERSION".into(), "1.0.122".into()),
    ]);
    let discovery = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Grok,
        PromptMetadata::from_prompt("continue"),
    );
    let inference = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Grok,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::GrokResult)
    .with_failure_reason(FailureReason::ProviderServerError);

    for (diagnostic, snapshot, replacement) in [
        (
            &discovery,
            json!({"grokModels":"reconnect_required"}),
            Some(FailureReason::ReconnectRequired),
        ),
        (
            &discovery,
            json!({"grokModels":"upstream_provider"}),
            Some(FailureReason::ProviderServerError),
        ),
        (&discovery, json!({"grok":"reconnect_required"}), None),
        (
            &inference,
            json!({"grok":"reconnect_required"}),
            Some(FailureReason::ReconnectRequired),
        ),
        (
            &inference,
            json!({"grok":"firewall_auth_failed"}),
            Some(FailureReason::FirewallAuthFailed),
        ),
        (&inference, json!({"grokModels":"reconnect_required"}), None),
        (
            &inference,
            json!({"antigravity":"reconnect_required"}),
            None,
        ),
        (&inference, json!({}), None),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config(dir.path()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        overrides.push_wait_process_exit(ProcessExit::new(1, 1, Vec::new(), Vec::new()));
        let message = if diagnostic.failure_class == FailureClass::CliExecutionError {
            "execution: ACP protocol error: Grok did not select the requested model"
        } else {
            "Grok service error"
        };
        let report = GuestFailureReport::new(
            context.run_id.to_string(),
            Some(message),
            Some(diagnostic.clone()),
        )
        .unwrap();
        overrides.push_read_file_result(Ok(Some(report.encode().unwrap())));
        let original = diagnostic
            .failure_reason
            .map(Into::into)
            .unwrap_or(RequestFailureReason::Unknown);
        let staged = DeferredCompletion::Guest {
            exit_code: 1,
            failure_reason: Some(original),
            outputs: Box::new(GuestOutputs {
                completion: Some(serde_json::from_value(json!({})).unwrap()),
                last_event_sequence: Some(12),
                diagnostics: Some(json!({"usage": {"input": 3}})),
            }),
        };
        overrides.push_read_file_result(Ok(Some(
            staged
                .encode(&context.run_id.to_string(), &context.sandbox_token)
                .unwrap(),
        )));
        let factory = MockSandboxFactory::with_overrides(overrides);
        let mut snapshot = snapshot;
        snapshot["state"] = json!("available");
        let outcome = run_with_network_snapshot(&factory, &context, &config, Some(snapshot)).await;
        let observed = outcome.failure.unwrap().diagnostic.unwrap();
        let mut expected = diagnostic.clone();
        if let Some(reason) = replacement {
            expected.failure_reason = Some(reason);
            expected.failure_detail_source = None;
        }
        assert_eq!(observed, expected);
        let Some(DeferredCompletion::Guest {
            failure_reason,
            outputs,
            ..
        }) = outcome.deferred_completion
        else {
            panic!("missing Grok completion");
        };
        assert_eq!(
            failure_reason,
            Some(replacement.map(Into::into).unwrap_or(original))
        );
        assert!(outputs.completion.is_some());
        assert_eq!(outputs.last_event_sequence, Some(12));
        assert_eq!(outputs.diagnostics, Some(json!({"usage": {"input": 3}})));
    }
}
