use super::*;

#[test]
fn payload_uses_the_generated_failure_reason_contract() {
    let payload = CompletePayload {
        run_id: "run-123",
        exit_code: 1,
        failure_reason: Some(FailureReason::InputTooLarge.into()),
        last_event_sequence: None,
        sandbox_id: None,
        diagnostics: None,
        completion: None,
    };

    let json = serde_json::to_value(&payload).unwrap();
    assert_eq!(json["failureReason"], "input_too_large");
}

#[tokio::test]
async fn completion_reads_the_snapshot_with_a_valid_runner_deadline() {
    use runner_rpc_proto::{Response, ResponseWriter, read_request};
    let (guest, mut host) = tokio::net::UnixStream::pair().unwrap();
    let snapshot = serde_json::json!({"usage":{"input":42,"output":7}});
    let runner = async {
        let request = read_request(&mut host).await.unwrap();
        assert_eq!(request.method, "run.diagnostics");
        assert!(request.remaining_ms.is_some_and(|ms| ms > 1_000));
        ResponseWriter::new(host)
            .send(&Response::Result {
                data: serde_json::value::to_raw_value(&snapshot).unwrap(),
            })
            .await
            .unwrap();
    };
    let (diagnostics, ()) = tokio::join!(read_diagnostics(|| async { Ok(guest) }), runner);
    assert_eq!(diagnostics, Some(snapshot));
}

#[tokio::test(start_paused = true)]
async fn completion_stops_waiting_for_a_stalled_diagnostics_rpc() {
    let start = tokio::time::Instant::now();
    let diagnostics = read_diagnostics(std::future::pending).await;
    assert!(diagnostics.is_none());
    assert_eq!(start.elapsed(), std::time::Duration::from_millis(500));
}

#[tokio::test]
async fn recovery_failure_reason_refines_eligible_antigravity_failure_from_host_rpc() {
    use guest_contracts::diagnostics::{AgentFramework, FailureClass, PromptMetadata};
    use runner_rpc_proto::{Response, ResponseWriter, read_request};

    for (host_value, expected) in [
        (
            serde_json::json!({"failureReason": "firewall_auth_failed"}),
            Some(FailureReason::FirewallAuthFailed),
        ),
        (
            serde_json::json!({"failureReason": "reconnect_required"}),
            Some(FailureReason::ReconnectRequired),
        ),
        (
            serde_json::json!({"failureReason": null}),
            Some(FailureReason::UnsupportedModel),
        ),
        // Non-auth reasons from RPC must never overwrite guest classification.
        (
            serde_json::json!({"failureReason": "usage_limit"}),
            Some(FailureReason::UnsupportedModel),
        ),
    ] {
        let mut diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::Antigravity,
            PromptMetadata::from_prompt("continue"),
        );
        diagnostic.failure_reason = Some(FailureReason::UnsupportedModel);
        let (guest, mut host) = tokio::net::UnixStream::pair().unwrap();
        let runner = async {
            let request = read_request(&mut host).await.unwrap();
            assert_eq!(request.method, PROVIDER_AUTH_FAILURE_METHOD);
            assert_eq!(request.params.get(), "{}");
            assert!(request.remaining_ms.is_some_and(|ms| ms > 1_000));
            ResponseWriter::new(host)
                .send(&Response::Result {
                    data: serde_json::value::to_raw_value(&host_value).unwrap(),
                })
                .await
                .unwrap();
        };
        let (resolved, ()) = tokio::join!(
            resolve_recovery_failure_reason_with(
                Some(&diagnostic),
                Some("Antigravity reported that the selected model is unavailable"),
                1,
                false,
                || async { Ok(guest) },
            ),
            runner
        );
        assert_eq!(resolved, expected, "host payload {host_value}");
    }
}

#[tokio::test]
async fn recovery_failure_reason_skips_rpc_for_ineligible_success_or_cancelled_runs() {
    use guest_contracts::diagnostics::{AgentFramework, FailureClass, PromptMetadata};

    let make = |framework, reason| {
        let mut diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            framework,
            PromptMetadata::from_prompt("continue"),
        );
        diagnostic.failure_reason = reason;
        diagnostic
    };

    let panic_connect = || -> std::future::Ready<std::io::Result<tokio::net::UnixStream>> {
        panic!("provider auth failure RPC should not be invoked");
    };

    assert_eq!(
        resolve_recovery_failure_reason_with(
            Some(&make(
                AgentFramework::Antigravity,
                Some(FailureReason::UnsupportedModel)
            )),
            None,
            0,
            false,
            panic_connect,
        )
        .await,
        Some(FailureReason::UnsupportedModel)
    );
    assert_eq!(
        resolve_recovery_failure_reason_with(
            Some(&make(
                AgentFramework::Antigravity,
                Some(FailureReason::UnsupportedModel)
            )),
            None,
            1,
            true,
            panic_connect,
        )
        .await,
        Some(FailureReason::UnsupportedModel)
    );
    assert_eq!(
        resolve_recovery_failure_reason_with(
            Some(&make(
                AgentFramework::Antigravity,
                Some(FailureReason::UsageLimit)
            )),
            None,
            1,
            false,
            panic_connect,
        )
        .await,
        Some(FailureReason::UsageLimit)
    );
    assert_eq!(
        resolve_recovery_failure_reason_with(
            Some(&make(AgentFramework::ClaudeCode, None)),
            None,
            1,
            false,
            panic_connect,
        )
        .await,
        None
    );
}

#[tokio::test(start_paused = true)]
async fn recovery_failure_reason_preserves_guest_reason_when_rpc_stalls() {
    use guest_contracts::diagnostics::{AgentFramework, FailureClass, PromptMetadata};

    let mut diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    );
    diagnostic.failure_reason = Some(FailureReason::UnsupportedModel);
    let start = tokio::time::Instant::now();
    let resolved = resolve_recovery_failure_reason_with(
        Some(&diagnostic),
        None,
        1,
        false,
        std::future::pending,
    )
    .await;
    assert_eq!(resolved, Some(FailureReason::UnsupportedModel));
    assert_eq!(start.elapsed(), PROVIDER_AUTH_FAILURE_RPC_TIMEOUT);
}
