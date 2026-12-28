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

use super::network_snapshot::{run_with_network_snapshot, run_with_network_snapshot_and_telemetry};

async fn run_antigravity_failure(
    http: &HttpClient,
    snapshot: Option<serde_json::Value>,
    framework: AgentFramework,
    reason: Option<FailureReason>,
    error: &str,
) -> ExecutionFailure {
    let outcome = run_antigravity_scenario(
        http,
        AntigravityRunScenario {
            snapshot,
            framework,
            reason,
            error,
            cli_termination: None,
            stdout_owner: None,
            stream_overflowed: false,
            reusable: false,
            staged_completion: None,
        },
    )
    .await;
    let failure = outcome
        .failure
        .expect("Antigravity failure remains a failed Run");
    assert_eq!(failure.kind, ExecutionFailureKind::Generic);
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, error);
    failure
}

#[tokio::test]
async fn antigravity_classifies_bootstrap_credential_and_mid_run_failures() {
    let http = test_executor_http_client();
    for (initial_reason, error) in [
        (None, "Antigravity reported an execution error"),
        (
            Some(FailureReason::InvalidCredentials),
            "Antigravity requires a signed-in Google account",
        ),
        (
            Some(FailureReason::UnsupportedModel),
            "Antigravity reported that the selected model is unavailable",
        ),
        (
            Some(FailureReason::ProviderServerError),
            "Antigravity's model provider returned a server error",
        ),
    ] {
        for (observed, expected) in [
            ("reconnect_required", FailureReason::ReconnectRequired),
            ("firewall_auth_failed", FailureReason::FirewallAuthFailed),
        ] {
            let failure = run_antigravity_failure(
                &http,
                Some(json!({"state":"available", "antigravity":observed})),
                AgentFramework::Antigravity,
                initial_reason,
                error,
            )
            .await;
            let diagnostic = failure.diagnostic.unwrap();
            assert_eq!(diagnostic.failure_reason, Some(expected));
            assert_eq!(diagnostic.failure_detail_source, None);
        }
    }
}

#[tokio::test]
async fn antigravity_preserves_unrelated_reasons_and_other_frameworks_without_lookup() {
    let http = test_executor_http_client();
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
            None,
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
async fn antigravity_preserves_guest_diagnosis_without_matching_evidence() {
    let http = test_executor_http_client();
    for snapshot in [
        json!({"state":"unavailable"}),
        json!({"state":"available","codex":"firewall_auth_failed"}),
        json!({"state":"available","antigravity":"unknown_reason"}),
    ] {
        let failure = run_antigravity_failure(
            &http,
            Some(snapshot),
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
}

struct AntigravityRunScenario<'a> {
    snapshot: Option<serde_json::Value>,
    framework: AgentFramework,
    reason: Option<FailureReason>,
    error: &'a str,
    cli_termination: Option<guest_contracts::diagnostics::CliTerminationReason>,
    stdout_owner: Option<guest_contracts::stdout_framing::CompletionOwner>,
    stream_overflowed: bool,
    reusable: bool,
    staged_completion: Option<std::io::Result<Option<Vec<u8>>>>,
}

async fn run_antigravity_scenario(
    http: &HttpClient,
    scenario: AntigravityRunScenario<'_>,
) -> crate::executor::ExecuteOutcome {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config_with_http(dir.path(), http.clone()).await;
    let mut context = antigravity_oauth_context();
    if scenario.reusable {
        context.reuse_key = Some("thread:antigravity-test".into());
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
        scenario.framework,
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
    let report = guest_contracts::failure_report::GuestFailureReport::new(
        context.run_id.to_string(),
        Some(scenario.error),
        Some(diagnostic),
    )
    .unwrap();
    overrides.push_read_file_result(Ok(Some(report.encode().unwrap())));
    if let Some(staged) = scenario.staged_completion {
        overrides
            .push_read_file_result(staged.map_err(|err| sandbox_read_file_error(err.to_string())));
    }
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    run_with_network_snapshot(&factory, &context, &config, scenario.snapshot).await
}

#[tokio::test]
async fn agent_execute_pairs_the_final_reason_with_the_selected_antigravity_evidence() {
    use guest_contracts::antigravity_failure::{
        AntigravityFailureEvidence, AntigravityFailureSourceKind, AntigravityNoticeKind,
        AntigravityRpcMethod,
    };
    use guest_contracts::failure_report::GuestFailureReport;

    let notice = |status| AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::FramedNotice,
        notice_kind: Some(AntigravityNoticeKind::HttpError),
        http_status: Some(status),
        rpc_method: None,
        rpc_code: None,
    };
    let model_selection = AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::RpcError,
        notice_kind: None,
        http_status: None,
        rpc_method: Some(AntigravityRpcMethod::SessionSetConfigOption),
        rpc_code: Some(-32602),
    };
    let http = test_executor_http_client();
    for (evidence, reason, snapshot, expected) in [
        (
            notice(404),
            Some(FailureReason::ProviderBadRequest),
            None,
            json!({
                "failure_reason": "provider_bad_request",
                "antigravity_failure_source_kind": "framed_notice",
                "antigravity_notice_kind": "http_error",
                "antigravity_http_status": 404,
            }),
        ),
        (
            notice(400),
            None,
            Some(json!({"state": "available"})),
            json!({
                "antigravity_failure_source_kind": "framed_notice",
                "antigravity_notice_kind": "http_error",
                "antigravity_http_status": 400,
            }),
        ),
        (
            model_selection,
            Some(FailureReason::UnsupportedModel),
            Some(json!({"state": "available"})),
            json!({
                "failure_reason": "unsupported_model",
                "antigravity_failure_source_kind": "rpc_error",
                "antigravity_rpc_method": "session_set_config_option",
                "antigravity_rpc_code": -32602,
            }),
        ),
        (
            model_selection,
            Some(FailureReason::UnsupportedModel),
            Some(json!({"state": "available", "antigravity": "reconnect_required"})),
            json!({
                "failure_reason": "reconnect_required",
                "antigravity_failure_source_kind": "rpc_error",
                "antigravity_rpc_method": "session_set_config_option",
                "antigravity_rpc_code": -32602,
            }),
        ),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let context = antigravity_oauth_context();
        let mut diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::Antigravity,
            PromptMetadata::from_prompt("private prompt"),
        )
        .with_cli_exit_code(1)
        .with_failure_detail_source(FailureDetailSource::AntigravityResult);
        diagnostic.failure_reason = reason;
        diagnostic.antigravity_failure = Some(evidence);
        let report = GuestFailureReport::new(
            context.run_id.to_string(),
            Some("safe failure message"),
            Some(diagnostic),
        )
        .unwrap();
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_code(
            1,
        ));
        overrides.push_read_file_result(Ok(Some(report.encode().unwrap())));
        let factory = MockSandboxFactory::with_overrides(overrides);
        let mut telemetry = test_telemetry(&config, &context);
        let outcome = run_with_network_snapshot_and_telemetry(
            &factory,
            &context,
            &config,
            snapshot,
            &mut telemetry,
        )
        .await;
        assert_eq!(outcome.exit_code(), 1);
        let mut rows = telemetry.pending_rows();
        let mut operations = rows
            .as_array_mut()
            .unwrap()
            .iter_mut()
            .filter(|row| row["action_type"] == "agent_execute");
        let row = operations.next().unwrap();
        assert!(operations.next().is_none());
        assert_eq!(row["success"], false);
        assert_eq!(row["error"], "safe failure message");
        assert!(row["duration_ms"].is_u64());
        row.as_object_mut().unwrap().retain(|key, _| {
            !matches!(
                key.as_str(),
                "ts" | "action_type" | "success" | "duration_ms" | "error" | "runner_startup_path"
            )
        });
        assert_eq!(*row, expected);
    }
}

#[tokio::test]
async fn antigravity_terminations_skip_reclassification() {
    let http = test_executor_http_client();
    for termination in [
        guest_contracts::diagnostics::CliTerminationReason::UserCancellation,
        guest_contracts::diagnostics::CliTerminationReason::StuckToolWatchdog,
    ] {
        let outcome = run_antigravity_scenario(
            &http,
            AntigravityRunScenario {
                snapshot: None,
                framework: AgentFramework::Antigravity,
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: Some(termination),
                stdout_owner: None,
                stream_overflowed: false,
                reusable: false,
                staged_completion: None,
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

    for (reusable, snapshot, expected_reason) in [
        (
            false,
            json!({"state":"available","antigravity":"firewall_auth_failed"}),
            RequestFailureReason::FirewallAuthFailed,
        ),
        (
            true,
            json!({"state":"available","antigravity":"firewall_auth_failed"}),
            RequestFailureReason::FirewallAuthFailed,
        ),
        (
            false,
            json!({"state":"available","antigravity":"reconnect_required"}),
            RequestFailureReason::ReconnectRequired,
        ),
        (
            false,
            json!({"state":"available"}),
            RequestFailureReason::UnsupportedModel,
        ),
        (
            false,
            json!({"state":"unavailable"}),
            RequestFailureReason::UnsupportedModel,
        ),
    ] {
        let outcome = run_antigravity_scenario(
            &http,
            AntigravityRunScenario {
                snapshot: Some(snapshot),
                framework: AgentFramework::Antigravity,
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: None,
                // Without a trailer or home reuse, eligibility alone must
                // still recover the Guest output, even with no auth evidence.
                stdout_owner: reusable.then_some(CompletionOwner::Runner),
                stream_overflowed: false,
                reusable,
                staged_completion: Some(Ok(Some(make_staged(Some(
                    RequestFailureReason::UnsupportedModel,
                ))))),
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
    let auth_failure = json!({"state":"available","antigravity":"firewall_auth_failed"});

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
            snapshot: Some(auth_failure.clone()),
            framework: AgentFramework::Antigravity,
            reason: Some(FailureReason::UnsupportedModel),
            error: "Antigravity reported that the selected model is unavailable",
            cli_termination: None,
            stdout_owner: Some(CompletionOwner::Runner),
            stream_overflowed: true,
            reusable: false,
            staged_completion: Some(Ok(Some(staged))),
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
                snapshot: Some(auth_failure.clone()),
                framework: AgentFramework::Antigravity,
                reason: Some(FailureReason::UnsupportedModel),
                error: "Antigravity reported that the selected model is unavailable",
                cli_termination: None,
                stdout_owner: Some(CompletionOwner::Runner),
                stream_overflowed: false,
                reusable: false,
                staged_completion: Some(staged_result),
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
            snapshot: Some(auth_failure.clone()),
            framework: AgentFramework::Antigravity,
            reason: Some(FailureReason::UnsupportedModel),
            error: "Antigravity reported that the selected model is unavailable",
            cli_termination: None,
            stdout_owner: Some(CompletionOwner::Runner),
            stream_overflowed: false,
            reusable: false,
            staged_completion: Some(Ok(Some(cancelled_staged))),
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
