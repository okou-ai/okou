//! Claude terminal result failures should be visible as bounded CLI diagnostics.
//!
//! This test lives in its own binary to isolate process env, working directory,
//! and guest runtime path overrides used during setup.

use guest_agent_tests as common;

use common::SystemLogOverrideGuard;
use guest_contracts::diagnostics::{FailureDetailSource, FailureReason};
use shell_quote::quote_shell_arg;
use std::time::Duration;

#[tokio::test]
async fn claude_error_result_is_written_to_system_log() -> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let system_log_path = tmp.path().join("system.log");
    unsafe {
        common::setup_env(&mock, tmp.path(), "", 3, 1)?;
    }

    let mut runtime = common::guest_runtime_from_process_env()?;

    let _system_log = SystemLogOverrideGuard::set(&system_log_path);
    for (failure_message, expected_reason) in [
        (
            "Credit balance is too low",
            Some(FailureReason::ProviderInsufficientCredits),
        ),
        (
            "You've hit your org's monthly spend limit · ask your admin to raise it at claude.ai/settings/usage",
            Some(FailureReason::UsageLimit),
        ),
        (
            "You've hit your org's monthly spend limit · ask your admin to raise it at claude.ai/admin-settings/usage · resets Dec 1 at 12am (UTC). Switch to another model to continue.",
            Some(FailureReason::UsageLimit),
        ),
        (
            "You've hit your Fable limit · resets 6am (Asia/Shanghai). Switch to another model to continue.",
            Some(FailureReason::UsageLimit),
        ),
        (
            "API Error: Your account can't receive replies from Claude right now. You can find the next step in the Anthropic Verification Portal: https://example.invalid/verification?token=private-verification-token",
            Some(FailureReason::AccountVerificationRequired),
        ),
        (
            "Failed to authenticate. API Error: 401 OAuth access token is invalid.",
            Some(FailureReason::ReconnectRequired),
        ),
        (
            "Failed to authenticate. API Error: 401 OAuth access token has been revoked.",
            Some(FailureReason::ReconnectRequired),
        ),
        (
            "Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator.",
            Some(FailureReason::ReconnectRequired),
        ),
        (
            "Failed to authenticate: OAuth token revoked. Set CLAUDE_CODE_OAUTH_TOKEN to a new token from `claude setup-token`, or unset it and run `claude auth login`.",
            Some(FailureReason::ReconnectRequired),
        ),
        (
            "Failed to authenticate. API Error: 4010 OAuth access token is invalid.",
            None,
        ),
        (
            "Failed to authenticate. API Error: 401 OAuth access token is invalidated.",
            None,
        ),
        (
            "Failed to authenticate. API Error: 401 OAuth access token validation is invalid.",
            None,
        ),
    ] {
        runtime.config.prompt = format!("printf '%s' {}; exit 2", quote_shell_arg(failure_message));
        let cli_result = tokio::time::timeout(
            Duration::from_secs(5),
            common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
        )
        .await
        .expect("execute_cli should return promptly")?;

        assert_eq!(cli_result.exit_code, 2);
        assert!(cli_result.stderr_lines.is_empty());
        assert_eq!(
            cli_result
                .failure_diagnostic
                .as_ref()
                .map(|diagnostic| diagnostic.message.as_str()),
            Some(failure_message)
        );
        assert_eq!(
            cli_result
                .failure_diagnostic
                .as_ref()
                .map(|diagnostic| diagnostic.source),
            Some(FailureDetailSource::ClaudeResult)
        );
        let terminal_failure = guest_agent::failure_diagnostics::cli_nonzero_failure_for_config(
            &runtime.config,
            None,
            &cli_result,
        );
        let expected_message = if expected_reason
            == Some(FailureReason::AccountVerificationRequired)
        {
            "Your Claude account can't receive replies right now. Check the Anthropic Verification Portal for the next step."
        } else {
            failure_message
        };
        assert_eq!(terminal_failure.message, expected_message);
        assert_eq!(terminal_failure.diagnostic.cli_exit_code, Some(2));
        assert_eq!(
            terminal_failure.diagnostic.failure_reason, expected_reason,
            "unexpected classification for {failure_message}"
        );

        let system_log = std::fs::read_to_string(&system_log_path)?;
        assert!(
            system_log.contains(&format!(
                "Claude JSONL failure result seq=4 subtype=error: {failure_message}"
            )),
            "system log should include Claude JSONL failure reason: {system_log}"
        );
    }

    runtime.config.prompt = "printf 'Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator.'".to_string();
    let successful = tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await??;
    assert_eq!(successful.exit_code, 0);
    assert!(successful.failure_diagnostic.is_none());

    Ok(())
}
