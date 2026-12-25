use super::*;
use guest_contracts::diagnostics::{CliTerminationReason, CliTerminationSignal};

#[test]
fn provider_failure_contract_is_consistent_across_terminal_frameworks() {
    #[derive(serde::Deserialize)]
    struct Case {
        message: String,
        reason: Option<FailureReason>,
    }
    let cases: Vec<Case> = serde_json::from_str(include_str!(
        "../../../../../turbo/packages/pi-agent-runtime/src/test/fixtures/provider-failures.json"
    ))
    .unwrap();
    for case in cases {
        for (framework, source) in [
            (AgentFramework::Pi, FailureDetailSource::PiResult),
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, &case.message),
                case.reason,
                "framework={framework:?}, message={}",
                case.message
            );
        }
    }
}

#[test]
fn new_provider_classification_does_not_match_unowned_output() {
    let cyber_refusal: Value = serde_json::from_str(include_str!(
        "../../../../../turbo/packages/pi-agent-runtime/src/test/fixtures/provider-cyber-safety-refusal.json"
    ))
    .unwrap();
    for framework in [
        AgentFramework::Pi,
        AgentFramework::Codex,
        AgentFramework::ClaudeCode,
    ] {
        for message in [
            "Provider finish_reason: content_filter",
            r#"{"error":{"message":"Provider finish_reason: error"},"native_finish_reason":"SAFETY"}"#,
            r#"{"error":{"code":403,"message":"Output data may contain inappropriate content."}}"#,
            r#"{"error":{"code":403,"message":"SAFETY"}}"#,
            r#"{"error":{"code":403,"message":"Gemini blocked the request: SAFETY. The prompt is blocked due to safety"}}"#,
            r#"{"error":{"code":403,"message":"Blocked","metadata":{"error_type":"content_policy_violation"}}}"#,
            r#"{"error":{"code":403,"message":"Refused","metadata":{"error_type":"refusal"}}}"#,
            "Downloaded image content cannot exceed 30MB",
            r#"413: {"message":"Downloaded image content cannot exceed 30MB","code":413,"metadata":{"provider_name":null}}"#,
            "Codex error: An error occurred while processing your request. You can retry your request, or contact us through our help center at help.openai.com if the error persists. Please include the request ID req_synthetic in your message.",
            "Codex error: Unable to verify model access right now. Please retry.",
            "Our servers are currently overloaded. Please try again later.",
            "This content was flagged for possible biological risk. If this seems wrong, try rephrasing your request. We are continuously refining our work in detecting biological risk, and you can read more about our approach in our blog post: https://example.invalid/policy",
            "Codex error: Invalid prompt: your prompt was flagged as potentially violating our usage policy. Please try again with a different prompt: https://example.invalid/policy",
            r#"{"error":{"code":"rate_limit_exceeded"}}"#,
            r#"404: {"code":404,"metadata":{"input_endpoint_count":5,"ineligibility_reasons":[{"reason":"model-ignored-by-guardrail","endpoint_count":5}]}}"#,
            "API Error: 503 Service unavailable",
            cyber_refusal["errorMessage"].as_str().unwrap(),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, FailureDetailSource::Stderr, message),
                None
            );
        }
    }
}

#[test]
fn terminal_provider_status_preserves_quota_precedence() {
    for (framework, source) in [
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
        ),
    ] {
        for (message, reason) in [
            (
                "API Error: 429 Too many requests",
                FailureReason::ProviderRateLimited,
            ),
            (
                "API Error: 529 Service unavailable",
                FailureReason::ProviderOverloaded,
            ),
            (
                "unexpected status 503 Service unavailable",
                FailureReason::ProviderServerError,
            ),
            (
                r#"API Error: 429 {"error":{"code":"insufficient_quota"}}"#,
                FailureReason::ProviderInsufficientCredits,
            ),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, message),
                Some(reason),
                "{framework:?}: {message}"
            );
        }
    }
}

struct SystemLogOverrideGuard {
    _override: guest_telemetry::test_support::SystemLogOverrideGuard,
}

impl SystemLogOverrideGuard {
    fn set(path: &std::path::Path) -> Self {
        Self {
            _override: guest_telemetry::test_support::SystemLogOverrideGuard::set(
                path.to_string_lossy().as_ref(),
            ),
        }
    }
}

fn cli_diagnostic(message: &str, source: FailureDetailSource) -> cli::CliFailureDiagnostic {
    cli::CliFailureDiagnostic {
        message: message.to_string(),
        source,
        failure_reason: None,
        codex_failure: None,
        antigravity_failure: None,
    }
}

fn selected_failure_message(
    message: &str,
    source: FailureDetailSource,
    failure_reason: Option<FailureReason>,
) -> CliFailureMessage {
    CliFailureMessage {
        message: message.to_string(),
        source,
        failure_reason,
        stderr_disk_full: false,
    }
}

fn classify_cli_failure_reason(
    framework: AgentFramework,
    failure_message: &str,
) -> Option<FailureReason> {
    // Existing direct classifier tests model messages selected from stderr.
    super::classify_cli_failure_reason(framework, FailureDetailSource::Stderr, failure_message)
}

const CLAUDE_PROVIDER_SERVER_ERROR_MESSAGE: &str = "API Error: 500 Internal server error. This is a server-side issue, usually temporary - try again in a moment. If it persists, check https://status.claude.com.";
const CLAUDE_MID_RESPONSE_SERVER_ERROR_MESSAGE: &str =
    "API Error: Server error mid-response. The response above may be incomplete.";
const CLAUDE_MID_RESPONSE_CONNECTION_LOST_MESSAGE: &str =
    "API Error: Connection lost mid-response. The response above may be incomplete.";

#[test]
fn cli_failure_message_logs_stderr_to_system_log() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    let long_line = format!("{}tail", "x".repeat(MAX_LOGGED_CLI_STDERR_LINE_BYTES + 1));
    let stderr_lines = ["prefix line 0".to_string(), "prefix line 1".to_string()]
        .into_iter()
        .chain(std::iter::once("codex stderr diagnostic".to_string()))
        .chain(std::iter::once(long_line.clone()))
        .chain((0..(MAX_LOGGED_CLI_STDERR_LINES - 2)).map(|i| format!("extra line {i}")))
        .collect::<Vec<_>>();
    let msg = cli_failure_message(1, &stderr_lines, None);
    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert!(
        !msg.message.contains("prefix line"),
        "returned error message should omit older stderr lines"
    );
    assert!(
        msg.message.contains("codex stderr diagnostic"),
        "returned error message should preserve stderr"
    );
    assert!(
        msg.message.contains("...[truncated]"),
        "returned error message should truncate long stderr lines"
    );
    assert!(
        !msg.message.contains("tail"),
        "returned error message should not include bytes after the truncation boundary"
    );
    assert!(
        msg.message
            .contains("...[omitted 2 earlier stderr line(s)]"),
        "returned error message should report omitted earlier stderr lines"
    );

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(
        system_log.contains("Captured 22 stderr lines"),
        "system log should include stderr count, got: {system_log}"
    );
    assert!(
        !system_log.contains("prefix line"),
        "system log should omit older stderr lines"
    );
    assert!(
        system_log.contains("CLI stderr: codex stderr diagnostic"),
        "system log should include CLI stderr, got: {system_log}"
    );
    assert!(
        system_log.contains("...[truncated]"),
        "system log should truncate long stderr lines, got: {system_log}"
    );
    assert!(
        !system_log.contains("tail"),
        "system log should not include bytes after the truncation boundary"
    );
    assert!(
        system_log.contains("CLI stderr: omitted 2 earlier line(s)"),
        "system log should report omitted earlier stderr lines, got: {system_log}"
    );
}

#[test]
fn cli_failure_message_preserves_exact_limits_without_omission() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    let exact_limit_line = "x".repeat(MAX_LOGGED_CLI_STDERR_LINE_BYTES);
    let stderr_lines = std::iter::once(exact_limit_line.clone())
        .chain((1..MAX_LOGGED_CLI_STDERR_LINES).map(|i| format!("line {i}")))
        .collect::<Vec<_>>();

    let msg = cli_failure_message(1, &stderr_lines, None);
    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert!(
        msg.message.contains(&exact_limit_line),
        "returned error message should preserve line at exact size limit"
    );
    assert!(
        !msg.message.contains("...[truncated]"),
        "returned error message should not truncate line at exact size limit"
    );
    assert!(
        !msg.message.contains("omitted"),
        "returned error message should not report omitted lines at exact line limit"
    );

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(
        system_log.contains("Captured 20 stderr lines"),
        "system log should include stderr count, got: {system_log}"
    );
    assert!(
        !system_log.contains("omitted"),
        "system log should not report omitted lines at exact line limit"
    );
}

#[test]
fn cli_failure_message_truncates_on_utf8_boundary() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    let prefix = "x".repeat(MAX_LOGGED_CLI_STDERR_LINE_BYTES - 1);
    let stderr_line = format!("{prefix}é-tail");
    let msg = cli_failure_message(1, &[stderr_line], None);
    assert_eq!(msg.source, FailureDetailSource::Stderr);

    assert!(
        msg.message.contains(&prefix),
        "returned error message should preserve bytes before the truncation boundary"
    );
    assert!(
        msg.message.contains("...[truncated]"),
        "returned error message should indicate truncation"
    );
    assert!(
        !msg.message.contains("é-tail"),
        "returned error message should not split or include the over-boundary character"
    );

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(
        system_log.contains("...[truncated]"),
        "system log should indicate truncation, got: {system_log}"
    );
    assert!(
        !system_log.contains("é-tail"),
        "system log should not split or include the over-boundary character"
    );
}

#[test]
fn cli_failure_message_prefers_codex_failure_diagnostic() {
    let stderr_lines = vec!["background task noise".to_string()];
    let msg = cli_failure_message(
        1,
        &stderr_lines,
        Some(&cli_diagnostic(
            "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage to purchase more credits.",
            FailureDetailSource::CodexJsonl,
        )),
    );

    assert_eq!(msg.source, FailureDetailSource::CodexJsonl);
    assert_eq!(
        msg.message,
        "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage to purchase more credits."
    );
}

#[test]
fn cli_failure_message_uses_stderr_over_generic_codex_failure_diagnostic() {
    let stderr_lines = vec!["specific stderr failure".to_string()];
    for diagnostic_message in [
        "turn failed",
        "Turn failed.",
        "Unknown error",
        "codex error",
    ] {
        let diagnostic = cli_diagnostic(diagnostic_message, FailureDetailSource::CodexJsonl);
        let msg = cli_failure_message(1, &stderr_lines, Some(&diagnostic));

        assert_eq!(
            msg.source,
            FailureDetailSource::Stderr,
            "diagnostic message: {diagnostic_message}"
        );
        assert_eq!(msg.message, "specific stderr failure");
    }
}

#[test]
fn cli_failure_message_preserves_structured_reason_with_stderr_message() {
    let stderr_lines = vec!["specific stderr failure".to_string()];
    let diagnostic = cli::CliFailureDiagnostic {
        message: "turn failed".to_string(),
        source: FailureDetailSource::CodexJsonl,
        failure_reason: Some(FailureReason::InvalidApiKey),
        codex_failure: None,
        antigravity_failure: None,
    };
    let msg = cli_failure_message(1, &stderr_lines, Some(&diagnostic));

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(msg.message, "specific stderr failure");
    assert_eq!(msg.failure_reason, Some(FailureReason::InvalidApiKey));
}

#[test]
fn cli_failure_reason_uses_selected_stderr_over_generic_diagnostic() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);
    let stderr_lines = vec![
        "API Error: 402 This request requires more credits, or fewer max_tokens. You requested up to 64000 tokens, but can only afford 1600. To increase, visit https://openrouter.ai/settings/credits and upgrade to a paid account"
            .to_string(),
    ];
    let generic_diagnostic = cli_diagnostic("turn failed", FailureDetailSource::CodexJsonl);
    let msg = cli_failure_message(1, &stderr_lines, Some(&generic_diagnostic));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderInsufficientCredits)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::Stderr)
    );
}

#[test]
fn cli_failure_message_uses_generic_codex_failure_diagnostic_without_stderr() {
    let diagnostic = cli_diagnostic("turn failed", FailureDetailSource::CodexJsonl);
    let msg = cli_failure_message(1, &[], Some(&diagnostic));

    assert_eq!(msg.source, FailureDetailSource::CodexJsonl);
    assert_eq!(msg.message, "turn failed");
}

#[test]
fn cli_failure_message_prefers_claude_result_diagnostic() {
    let stderr_lines = vec!["background task noise".to_string()];
    let diagnostic = cli_diagnostic(
        "permission denied while running command",
        FailureDetailSource::ClaudeResult,
    );
    let msg = cli_failure_message(1, &stderr_lines, Some(&diagnostic));

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(msg.message, "permission denied while running command");
}

#[test]
fn cli_failure_message_uses_stderr_over_generic_claude_result() {
    let stderr_lines = vec!["specific stderr failure".to_string()];
    let diagnostic = cli_diagnostic("error", FailureDetailSource::ClaudeResult);
    let msg = cli_failure_message(1, &stderr_lines, Some(&diagnostic));

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(msg.message, "specific stderr failure");
}

#[test]
fn cli_failure_message_does_not_apply_codex_generic_messages_to_claude_result() {
    let stderr_lines = vec!["background task noise".to_string()];
    let diagnostic = cli_diagnostic("Unknown error", FailureDetailSource::ClaudeResult);
    let msg = cli_failure_message(1, &stderr_lines, Some(&diagnostic));

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(msg.message, "Unknown error");
}

#[test]
fn cli_failure_message_marks_exit_code_fallback_source() {
    let msg = cli_failure_message(7, &[], None);

    assert_eq!(msg.source, FailureDetailSource::FallbackExitCode);
    assert_eq!(msg.message, "Agent exited with code 7");
}

#[test]
fn cli_failure_reason_classifies_provider_credit_affordability_error() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 402 This request requires more credits, or fewer max_tokens. You requested up to 64000 tokens, but can only afford 1600. To increase, visit https://openrouter.ai/settings/credits and upgrade to a paid account",
    );

    assert_eq!(reason, Some(FailureReason::ProviderInsufficientCredits));
}

#[test]
fn cli_failure_reason_classifies_claude_result_credit_affordability_diagnostic() {
    let message = "API Error: 402 This request requires more credits, or fewer max_tokens. You requested up to 64000 tokens, but can only afford 1600. To increase, visit https://openrouter.ai/settings/credits and upgrade to a paid account";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderInsufficientCredits)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn claude_balance_message_requires_exact_failed_result_source() {
    for (framework, source, message, expected) in [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "Credit balance is too low",
            Some(FailureReason::ProviderInsufficientCredits),
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            "Credit balance is too low",
            None,
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            "Credit balance is too low",
            None,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "The tool printed Credit balance is too low",
            None,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "Credit balance is too low to explain this different error",
            None,
        ),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, message),
            expected
        );
    }
}

#[test]
fn provider_billing_envelopes_require_terminal_api_error_evidence() {
    let bodies = [
        r#"{"error":{"type":"invalid_request_error","message":"Your credit balance is too low to access the Anthropic API. Please purchase credits."}}"#,
        r#"{"error":{"code":"insufficient_quota"}}"#,
        r#"{"error":{"code":402,"message":"Payment required"}}"#,
    ];
    for body in bodies {
        let message = format!("API Error: 400 {body}");
        for (framework, source) in [
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (AgentFramework::Pi, FailureDetailSource::PiResult),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, &message),
                Some(FailureReason::ProviderInsufficientCredits),
            );
        }
        for (source, text) in [
            (FailureDetailSource::Stderr, message.clone()),
            (
                FailureDetailSource::ClaudeResult,
                format!("The tool printed: {message}"),
            ),
            (FailureDetailSource::ClaudeResult, body.to_owned()),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(AgentFramework::ClaudeCode, source, &text),
                None
            );
        }
    }
}

#[test]
fn cli_failure_reason_classifies_firewall_insufficient_credits_envelope() {
    let message = r#"unexpected status 402 Payment Required: {"error": "insufficient_credits", "message": "Insufficient credits. Add credits or connect a personal Codex or Claude subscription to continue.", "permission": "model-provider:openrouter-codex", "base": "https://openrouter.ai/api/v1"}, url: https://openrouter.ai/api/v1/responses"#;
    let failure_message = selected_failure_message(message, FailureDetailSource::CodexJsonl, None);
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(failure_message.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(failure_message.message, message);
    assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::InsufficientCredits)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::CodexJsonl)
    );
}

#[test]
fn cli_failure_reason_ignores_generic_402_error() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 402 Payment Required",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_unverified_insufficient_credits_envelopes() {
    for message in [
        r#"unexpected status 402 Payment Required: {"error":"payment_required","message":"insufficient_credits"}"#,
        r#"unexpected status 402 Payment Required: {"debug":{"error":"insufficient_credits"}}"#,
        r#"provider response: {"error":"insufficient_credits"}"#,
        r#"provider response: {"error":"insufficient_credits"}; later request returned 402 Payment Required"#,
        r#"unexpected status 402 Payment Required: {"error":"payment_required"}; trailing {"error":"insufficient_credits"}"#,
        r#"unexpected status 402 Payment Required: {invalid {"error":"insufficient_credits"}"#,
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::Codex, message);

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_classifies_claude_invalid_credentials() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "Failed to authenticate. API Error: 401 Invalid authentication credentials",
    );

    assert_eq!(reason, Some(FailureReason::InvalidCredentials));
}

const CLAUDE_OAUTH_REVOCATION_WITH_SETUP: &str = "Failed to authenticate: OAuth token revoked. Set CLAUDE_CODE_OAUTH_TOKEN to a new token from `claude setup-token`, or unset it and run `claude auth login`.";

#[test]
fn claude_oauth_revocation_requires_the_claude_result_boundary() {
    for (framework, source, expected) in [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            Some(FailureReason::ReconnectRequired),
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            None,
        ),
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl, None),
        (AgentFramework::Pi, FailureDetailSource::PiResult, None),
    ] {
        for message in [
            "Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator.",
            CLAUDE_OAUTH_REVOCATION_WITH_SETUP,
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, message),
                expected,
                "framework={framework:?}, source={source:?}, message={message}"
            );
        }
    }
}

#[test]
fn claude_oauth_revocation_does_not_classify_quoted_or_incomplete_messages() {
    for message in [
        "The tool printed: Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator.",
        "Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator. This is quoted tool output.",
        &format!("The tool printed: {CLAUDE_OAUTH_REVOCATION_WITH_SETUP}"),
        &format!("{CLAUDE_OAUTH_REVOCATION_WITH_SETUP} This is quoted tool output."),
        "Failed to authenticate: OAuth token revoked.",
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
                message,
            ),
            None,
            "message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_expired_authentication_tokens_at_model_boundaries() {
    for message in [
        "Your authentication token has expired. Please try refreshing it.",
        "Provided authentication token is expired.",
        "Codex error: Your authentication token has expired. Please try refreshing it.",
        r#"401 {"error":{"code":"token_expired","message":"Provided authentication token is expired."}}"#,
        r#"unexpected status 401 Unauthorized: {"error":{"message":"Your authentication token has expired. Please try refreshing it."}}"#,
    ] {
        for (framework, source) in [
            (AgentFramework::Pi, FailureDetailSource::PiResult),
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, message),
                Some(FailureReason::InvalidCredentials),
                "{framework:?}: {message}",
            );
            assert_eq!(
                super::classify_cli_failure_reason(framework, FailureDetailSource::Stderr, message),
                None,
                "stderr must not classify token expiry: {message}",
            );
        }
    }
}

#[test]
fn cli_failure_reason_requires_explicit_terminal_authentication_token_expiry() {
    for message in [
        "401 unauthorized",
        "API Error: 401 Unauthorized",
        r#"unexpected status 401 Unauthorized: {"error":{"message":"Unauthorized"}}"#,
        "Your token has expired.",
        "The tool printed: Provided authentication token is expired.",
        "Provided authentication token is expired. This is quoted tool output.",
        r#"{"debug":{"error":{"message":"Provided authentication token is expired."}}}"#,
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(
                AgentFramework::Pi,
                FailureDetailSource::PiResult,
                message,
            ),
            None,
            "message: {message}",
        );
    }
}

#[test]
fn cli_failure_reason_ignores_generic_claude_401() {
    let reason = classify_cli_failure_reason(AgentFramework::ClaudeCode, "401 unauthorized");

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_claude_terms_acceptance_required() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 400 We've updated our Consumer Terms and Privacy Policy. You'll need to accept them in claude.ai with the email in /status to continue.",
    );

    assert_eq!(reason, Some(FailureReason::TermsAcceptanceRequired));
}

#[test]
fn cli_failure_reason_classifies_only_claude_terminal_account_verification() {
    let message = "API Error: Your account can't receive replies from Claude right now. You can find the next step in the Anthropic Verification Portal: https://example.invalid/verification?token=private-verification-token";
    for (framework, source, expected) in [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            Some(FailureReason::AccountVerificationRequired),
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            None,
        ),
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl, None),
        (AgentFramework::Pi, FailureDetailSource::PiResult, None),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, message),
            expected,
            "framework={framework:?}, source={source:?}",
        );
    }
}

#[test]
fn cli_failure_reason_keeps_ambiguous_account_verification_unclassified() {
    for message in [
        "Your account can't receive replies from Claude right now.",
        "API Error: Your account can't receive replies from Claude right now.",
        "API Error: Visit the Anthropic Verification Portal: https://example.invalid/verification",
        "Tool output: API Error: Your account can't receive replies from Claude right now. You can find the next step in the Anthropic Verification Portal: https://example.invalid/verification",
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
                message,
            ),
            None,
            "message={message}",
        );
    }
}

#[test]
fn cli_failure_reason_classifies_claude_terms_acceptance_wording_variant() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "api error: 400 PLEASE ACCEPT the updated PRIVACY POLICY and CONSUMER TERMS at CLAUDE.AI before continuing.",
    );

    assert_eq!(reason, Some(FailureReason::TermsAcceptanceRequired));
}

#[test]
fn cli_failure_reason_ignores_claude_terms_message_for_other_frameworks() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "API Error: 400 We've updated our Consumer Terms and Privacy Policy. Accept them in claude.ai to continue.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_incomplete_claude_terms_messages() {
    for message in [
        "We've updated our Consumer Terms and Privacy Policy. Accept them in claude.ai.",
        "API Error: 400 We've updated our Service Terms and Privacy Policy. Accept them in claude.ai.",
        "API Error: 400 We've updated our Consumer Terms. Accept them in claude.ai.",
        "API Error: 400 We've updated our Consumer Terms and Privacy Policy. Review them in claude.ai.",
        "API Error: 400 We've updated our Consumer Terms and Privacy Policy. Accept them to continue.",
        "API Error: 400 request rejected by the provider",
        "API Error: 400-error Consumer Terms and Privacy Policy must be accepted at claude.ai.",
        "API Error: 4000 Consumer Terms and Privacy Policy must be accepted at claude.ai.",
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::ClaudeCode, message);

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_classifies_claude_result_terms_acceptance_diagnostic() {
    let message = "API Error: 400 We've updated our Consumer Terms and Privacy Policy. You'll need to accept them in claude.ai with the email in /status to continue.";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::TermsAcceptanceRequired)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_classifies_claude_provider_overloaded() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 529 Overloaded. This is a server-side issue, usually temporary - try again in a moment.",
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_classifies_claude_repeated_529_provider_overloaded() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: Repeated 529 Overloaded errors. The API is at capacity - this is usually temporary.",
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_classifies_claude_result_provider_overloaded_diagnostic() {
    let message = "API Error: 529 Overloaded. This is a server-side issue, usually temporary - try again in a moment.";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_classifies_claude_result_repeated_529_provider_overloaded_diagnostic() {
    let message = "API Error: Repeated 529 Overloaded errors. The API is at capacity - this is usually temporary.";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_classifies_claude_result_simple_provider_overloaded_diagnostic() {
    let message = "API Error: Overloaded";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_ignores_simple_claude_overloaded_from_stderr() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        FailureDetailSource::Stderr,
        "API Error: Overloaded",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_claude_result_stream_timeout_diagnostics() {
    for message in [
        "API Error: Stream idle timeout - partial response received",
        "API Error: Stream idle timeout - no chunks received",
        "API Error: Response stalled mid-stream. The response above may be incomplete.",
    ] {
        let msg = cli_failure_message(
            1,
            &["background stderr noise".to_string()],
            Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
        );
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::ClaudeCode,
            PromptMetadata::from_prompt("plain prompt"),
        )
        .with_cli_exit_code(1)
        .with_failure_detail_source(msg.source);
        let diagnostic = with_cli_failure_reason(diagnostic, &msg);

        assert_eq!(
            msg.source,
            FailureDetailSource::ClaudeResult,
            "message: {message}"
        );
        assert_eq!(
            diagnostic.failure_reason,
            Some(FailureReason::ProviderStreamTimeout),
            "message: {message}"
        );
        assert_eq!(
            diagnostic.failure_detail_source,
            Some(FailureDetailSource::ClaudeResult),
            "message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_ignores_claude_result_stream_timeout_messages_from_stderr() {
    for message in [
        "API Error: Stream idle timeout - partial response received",
        "API Error: Stream idle timeout - no chunks received",
        "API Error: Response stalled mid-stream. The response above may be incomplete.",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_non_claude_stream_timeout_messages() {
    for message in [
        "API Error: Stream idle timeout - partial response received",
        "API Error: Stream idle timeout - no chunks received",
        "API Error: Response stalled mid-stream. The response above may be incomplete.",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Codex,
            FailureDetailSource::ClaudeResult,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_unrecognized_claude_timeouts() {
    for message in [
        "API Error: request timed out",
        "API Error: Stream idle timeout - connection reset",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_explanatory_stream_timeout_text() {
    for message in [
        "Observed API Error: Stream idle timeout - partial response received in an earlier run",
        "Observed API Error: Stream idle timeout - no chunks received in an earlier run",
        "Observed API Error: Response stalled mid-stream. The response above may be incomplete in an earlier run",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_claude_provider_server_error_from_stderr() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        FailureDetailSource::Stderr,
        CLAUDE_PROVIDER_SERVER_ERROR_MESSAGE,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_claude_provider_server_error_status_prefix() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        FailureDetailSource::ClaudeResult,
        "API Error: 5000 Internal server error. This is a server-side issue, usually temporary - try again in a moment.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_claude_result_provider_server_error_diagnostic() {
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(
            CLAUDE_PROVIDER_SERVER_ERROR_MESSAGE,
            FailureDetailSource::ClaudeResult,
        )),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderServerError)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_classifies_claude_result_mid_response_diagnostics() {
    for (message, expected_reason) in [
        (
            CLAUDE_MID_RESPONSE_SERVER_ERROR_MESSAGE,
            FailureReason::ProviderServerError,
        ),
        (
            CLAUDE_MID_RESPONSE_CONNECTION_LOST_MESSAGE,
            FailureReason::ResponseConnectionLost,
        ),
    ] {
        let msg = cli_failure_message(
            1,
            &["background stderr noise".to_string()],
            Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
        );
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::ClaudeCode,
            PromptMetadata::from_prompt("plain prompt"),
        )
        .with_cli_exit_code(1)
        .with_failure_detail_source(msg.source);
        let diagnostic = with_cli_failure_reason(diagnostic, &msg);

        assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
        assert_eq!(diagnostic.failure_reason, Some(expected_reason));
        assert_eq!(
            diagnostic.failure_detail_source,
            Some(FailureDetailSource::ClaudeResult)
        );
    }
}

#[test]
fn cli_failure_reason_rejects_untrusted_mid_response_failure_contexts() {
    for message in [
        CLAUDE_MID_RESPONSE_SERVER_ERROR_MESSAGE,
        CLAUDE_MID_RESPONSE_CONNECTION_LOST_MESSAGE,
    ] {
        for (framework, source) in [
            (AgentFramework::ClaudeCode, FailureDetailSource::Stderr),
            (AgentFramework::Codex, FailureDetailSource::ClaudeResult),
            (AgentFramework::Pi, FailureDetailSource::PiResult),
        ] {
            let reason = super::classify_cli_failure_reason(framework, source, message);

            assert_eq!(reason, None, "message: {message}");
        }

        let explanatory_message = format!("Observed {message} in an earlier run");
        let reason = super::classify_cli_failure_reason(
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            &explanatory_message,
        );

        assert_eq!(reason, None, "message: {explanatory_message}");
    }
}

#[test]
fn cli_failure_reason_classifies_pi_provider_http_unavailability() {
    for (message, expected_reason) in [
        (
            "provider HTTP 503: no healthy upstream",
            FailureReason::ProviderServerError,
        ),
        (
            "provider HTTP 502: Service Unavailable",
            FailureReason::ProviderServerError,
        ),
        ("provider HTTP 500", FailureReason::ProviderServerError),
        (
            "provider HTTP 504: upstream request timeout",
            FailureReason::ProviderServerError,
        ),
        (
            "provider HTTP 529: overloaded",
            FailureReason::ProviderOverloaded,
        ),
        // The public Responses route prefixes the SDK status before the marker.
        (
            "503 provider HTTP 503: no healthy upstream",
            FailureReason::ProviderServerError,
        ),
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            message,
        );

        assert_eq!(reason, Some(expected_reason), "message: {message}");
    }
}

#[test]
fn cli_failure_reason_classifies_pi_upstream_non_api_response_by_observed_status() {
    for (status, expected_reason) in [
        (429, Some(FailureReason::ProviderRateLimited)),
        (500, Some(FailureReason::ProviderServerError)),
        (502, Some(FailureReason::ProviderServerError)),
        (529, Some(FailureReason::ProviderOverloaded)),
        // A client-side status is not an expected upstream condition, so it
        // stays unclassified and keeps its error-level report.
        (403, None),
        (404, None),
    ] {
        let message = format!(
            "upstream_non_api_response status={status} content_type=html bytes=4711 digest=1a2b3c4d"
        );

        let reason = super::classify_cli_failure_reason(
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            &message,
        );

        assert_eq!(reason, expected_reason, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_rejects_untrusted_pi_provider_http_contexts() {
    const MESSAGE: &str = "provider HTTP 503: no healthy upstream";

    for (framework, source) in [
        (AgentFramework::Pi, FailureDetailSource::Stderr),
        (AgentFramework::ClaudeCode, FailureDetailSource::PiResult),
        (AgentFramework::Codex, FailureDetailSource::PiResult),
    ] {
        let reason = super::classify_cli_failure_reason(framework, source, MESSAGE);

        assert_eq!(reason, None, "framework: {framework:?} source: {source:?}");
    }

    for message in [
        // A status this boundary deliberately leaves to message-shaped rules.
        "provider HTTP 401: unauthorized",
        "provider HTTP 402: payment required",
        "provider HTTP 429: slow down",
        // Malformed or embedded markers must not be read as a status.
        "provider HTTP 5031: no healthy upstream",
        "provider HTTP 503_beta: no healthy upstream",
        "provider HTTP : no healthy upstream",
        "the tool printed provider HTTP",
        "xprovider HTTP 503: no healthy upstream",
        "no healthy upstream",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_rejects_pi_upstream_status_without_runtime_evidence() {
    for message in [
        // The guest-side fallback never observed the transport.
        "upstream_non_api_response status=unknown content_type=unknown bytes=4711 digest=1a2b3c4d",
        // Model prose must never be read as a transport status.
        "The upstream returned status=502 to my request",
        "API Error: Overloaded",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }

    // Only the Pi result boundary produces this marker.
    let marker =
        "upstream_non_api_response status=502 content_type=html bytes=4711 digest=1a2b3c4d";
    for (framework, source) in [
        (AgentFramework::Pi, FailureDetailSource::Stderr),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
        ),
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, marker),
            None
        );
    }
}

#[test]
fn cli_failure_reason_keeps_quota_wording_authoritative_over_pi_provider_http() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::Pi,
        FailureDetailSource::PiResult,
        "provider HTTP 503: You have hit your ChatGPT usage limit.",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn pi_provider_http_failure_reaches_the_structured_diagnostic() {
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(
            "provider HTTP 503: no healthy upstream",
            FailureDetailSource::PiResult,
        )),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Pi,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::PiResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderServerError)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::PiResult)
    );
}

#[test]
fn cli_failure_reason_classifies_claude_output_token_limit() {
    for message in [
        "API Error: Claude's response exceeded the 32000 output token maximum. To configure this behavior, set the CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable.",
        "API Error: Claude's response exceeded the 64000 output token maximum. To configure this behavior, set the CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable.",
        "API Error: Claude's response exceeded the maximum output tokens for this model.",
        "API Error: Claude's response exceeded the maximum output token limit for this model.",
        "API Error: Claude's response exceeds the output token limit for this model.",
        "API Error: Claude's response has exceeded the max output token budget.",
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::ClaudeCode, message);

        assert_eq!(
            reason,
            Some(FailureReason::OutputTokenLimit),
            "message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_claude_result_output_token_limit_diagnostic() {
    let message = "API Error: Claude's response exceeded the 64000 output token maximum. To configure this behavior, set the CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable.";
    let msg = cli_failure_message(
        1,
        &["background stderr noise".to_string()],
        Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    let diagnostic = with_cli_failure_reason(diagnostic, &msg);

    assert_eq!(msg.source, FailureDetailSource::ClaudeResult);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::OutputTokenLimit)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn codex_output_limit_requires_selected_native_failure_provenance() {
    let message = "Incomplete response returned, reason: max_output_tokens";
    for framework in [
        AgentFramework::Codex,
        AgentFramework::ClaudeCode,
        AgentFramework::Pi,
    ] {
        for source in [
            FailureDetailSource::CodexJsonl,
            FailureDetailSource::Stderr,
            FailureDetailSource::ClaudeResult,
            FailureDetailSource::PiResult,
        ] {
            let diagnostic = FailureDiagnostic::new(
                FailureClass::CliNonzero,
                framework,
                PromptMetadata::from_prompt("plain prompt"),
            )
            .with_cli_exit_code(1)
            .with_failure_detail_source(source);
            let msg = cli_failure_message(1, &[], Some(&cli_diagnostic(message, source)));
            let diagnostic = with_cli_failure_reason(diagnostic, &msg);
            let expected = (framework == AgentFramework::Codex
                && source == FailureDetailSource::CodexJsonl)
                .then_some(FailureReason::OutputTokenLimit);
            assert_eq!(
                diagnostic.failure_reason, expected,
                "{framework:?}/{source:?}"
            );
        }
    }
}

#[test]
fn codex_output_limit_text_keeps_selected_structured_reason() {
    let message = "stream disconnected before completion: Incomplete response returned, reason: max_output_tokens";
    let mut native = cli_diagnostic(message, FailureDetailSource::CodexJsonl);
    native.failure_reason = Some(FailureReason::ResponseConnectionLost);
    let msg = cli_failure_message(1, &[], Some(&native));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(msg.source);
    assert_eq!(
        with_cli_failure_reason(diagnostic, &msg).failure_reason,
        Some(FailureReason::ResponseConnectionLost)
    );
}

#[test]
fn cli_failure_reason_ignores_non_claude_output_token_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "API Error: Claude's response exceeded the 32000 output token maximum. To configure this behavior, set the CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_unrelated_claude_output_token_limit_text() {
    for message in [
        "API Error: Claude's context window exceeded the available token budget.",
        "API Error: Claude's response used 32000 tokens before the request completed.",
        "Set the CLAUDE_CODE_MAX_OUTPUT_TOKENS environment variable to configure responses.",
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::ClaudeCode, message);

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_codex_provider_overloaded_text() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "API Error: 529 Overloaded. This is a server-side issue, usually temporary - try again in a moment.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_trusted_codex_rate_limit_retry_exhaustion() {
    for message in [
        "exceeded retry limit, last status: 429 Too Many Requests",
        "Codex failed: exceeded retry limit, last status: 429 Too Many Requests, request id: req_123",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            message,
        );

        assert_eq!(
            reason,
            Some(FailureReason::ProviderRateLimited),
            "message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_rejects_untrusted_codex_rate_limit_retry_exhaustion() {
    let signature = "exceeded retry limit, last status: 429 Too Many Requests";

    for (framework, source) in [
        (AgentFramework::Codex, FailureDetailSource::Stderr),
        (AgentFramework::ClaudeCode, FailureDetailSource::CodexJsonl),
    ] {
        let reason = super::classify_cli_failure_reason(framework, source, signature);

        assert_eq!(reason, None, "framework: {framework:?}, source: {source:?}");
    }
}

#[test]
fn codex_rate_limit_reason_is_attached_without_changing_failure_class() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::CodexJsonl);
    let failure_message = selected_failure_message(
        "exceeded retry limit, last status: 429 Too Many Requests, request id: req_123",
        FailureDetailSource::CodexJsonl,
        None,
    );

    let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::CodexJsonl)
    );
}

#[test]
fn codex_upstream_stream_reason_requires_selected_native_failure_provenance() {
    const MESSAGE: &str = "stream disconnected before completion: An error occurred while processing your request. You can retry your request, or contact us through our help center at help.openai.com if the error persists. Please include the request ID req_native in your message.";
    for prefix in ["", "Error running remote compact task: "] {
        let message = format!("{prefix}{MESSAGE}");
        for framework in [
            AgentFramework::Codex,
            AgentFramework::ClaudeCode,
            AgentFramework::Pi,
        ] {
            for source in [
                FailureDetailSource::CodexJsonl,
                FailureDetailSource::Stderr,
                FailureDetailSource::ClaudeResult,
                FailureDetailSource::PiResult,
            ] {
                let diagnostic = FailureDiagnostic::new(
                    FailureClass::CliNonzero,
                    framework,
                    PromptMetadata::from_prompt("plain prompt"),
                )
                .with_cli_exit_code(1)
                .with_failure_detail_source(source);
                let failure_message = selected_failure_message(&message, source, None);
                let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);
                let expected = (framework == AgentFramework::Codex
                    && source == FailureDetailSource::CodexJsonl)
                    .then_some(FailureReason::ProviderServerError);
                assert_eq!(
                    diagnostic.failure_reason, expected,
                    "{framework:?}/{source:?}"
                );
                assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
                assert_eq!(diagnostic.cli_exit_code, Some(1));
                assert_eq!(diagnostic.failure_detail_source, Some(source));
                assert_eq!(failure_message.message, message);
            }
        }
    }
}

#[test]
fn cli_failure_reason_classifies_exact_codex_unsupported_model_envelope() {
    let message = r#"Codex failed: {"type":"error","status":400,"error":{"type":"invalid_request_error","message":"The 'gpt-5.6-sol' model is not supported when using Codex with a ChatGPT account."}}"#;

    assert_eq!(
        super::classify_cli_failure_reason(
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            message,
        ),
        Some(FailureReason::UnsupportedModel)
    );
}

#[test]
fn cli_failure_reason_rejects_untrusted_or_near_miss_unsupported_model_envelopes() {
    const EXACT_MESSAGE: &str =
        "The 'gpt-5.6-sol' model is not supported when using Codex with a ChatGPT account.";
    let cases = [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            format!(
                r#"{{"type":"error","status":400,"error":{{"type":"invalid_request_error","message":"{EXACT_MESSAGE}"}}}}"#
            ),
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            format!(
                r#"{{"type":"error","status":401,"error":{{"type":"invalid_request_error","message":"{EXACT_MESSAGE}"}}}}"#
            ),
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            format!(
                r#"{{"type":"error","status":400,"error":{{"type":"unsupported_model","message":"{EXACT_MESSAGE}"}}}}"#
            ),
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            r#"{"type":"error","status":400,"error":{"type":"invalid_request_error","message":"The 'gpt-5.6-sol' model is not supported when using Codex with a ChatGPT account"}}"#.to_string(),
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            EXACT_MESSAGE.to_string(),
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            "{malformed".to_string(),
        ),
    ];

    for (framework, source, message) in cases {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, &message),
            None,
            "framework: {framework:?}, source: {source:?}, message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_does_not_classify_access_program_message_from_stderr() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::Codex,
        FailureDetailSource::Stderr,
        "The access_programs parameter is not enabled for this organization.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_codex_model_capacity() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "Selected model is at capacity. Please try a different model.",
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_classifies_wrapped_codex_model_capacity() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "Codex failed: Selected model is at capacity. Please try a different model.",
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_ignores_non_codex_model_capacity() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "Selected model is at capacity. Please try a different model.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_codex_context_window_exceeded() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "Codex ran out of room in the model's context window. Start a new thread or clear earlier history before retrying.",
    );

    assert_eq!(reason, Some(FailureReason::ContextWindowExceeded));
}

#[test]
fn cli_failure_reason_ignores_non_codex_context_window_exceeded() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "Codex ran out of room in the model's context window. Start a new thread or clear earlier history before retrying.",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_generic_claude_529() {
    let reason =
        classify_cli_failure_reason(AgentFramework::ClaudeCode, "API Error: 529 upstream failed");

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_later_claude_provider_overloaded() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 529 upstream failed. Background retry failed: API Error: 529 Overloaded.",
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_classifies_claude_provider_overloaded_error_type() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        r#"API Error: 529 {"type":"error","error":{"type":"overloaded_error","message":"The service is overloaded"}}"#,
    );

    assert_eq!(reason, Some(FailureReason::ProviderOverloaded));
}

#[test]
fn cli_failure_reason_ignores_negated_claude_overloaded_text() {
    let reason =
        classify_cli_failure_reason(AgentFramework::ClaudeCode, "API Error: 529 not overloaded");

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_prefixed_claude_overloaded_error_type() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        r#"API Error: 529 {"type":"error","error":{"type":"not_overloaded_error"}}"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_claude_overloaded_prefix_word() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "API Error: 529 overloadedness check failed",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_repeated_claude_529_false_overloaded_text() {
    for message in [
        "API Error: Repeated 529 not overloaded errors.",
        "API Error: Repeated 529 overloadedness check failed.",
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::ClaudeCode, message);

        assert_eq!(reason, None, "message: {message}");
    }
}

#[test]
fn cli_failure_reason_ignores_claude_overloaded_without_529() {
    let reason =
        classify_cli_failure_reason(AgentFramework::ClaudeCode, "API Error: 503 Overloaded");

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_codex_usage_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage to purchase more credits.",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_codex_quota_exceeded_as_usage_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "Quota exceeded. Check your plan and billing details.",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_codex_session_limit() {
    for message in [
        "You've hit your session limit. Visit https://chatgpt.com/codex/settings/usage to purchase more credits. Resets 12:50pm (Asia/Shanghai).",
        "SESSION LIMIT reached. Please try again after the reset window.",
    ] {
        let reason = classify_cli_failure_reason(AgentFramework::Codex, message);

        assert_eq!(
            reason,
            Some(FailureReason::UsageLimit),
            "message: {message}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_codex_invalid_api_key_code() {
    for source in [FailureDetailSource::Stderr, FailureDetailSource::CodexJsonl] {
        for message in [
            "OpenAI API request failed: invalid_api_key",
            "API Error: 500 invalid_api_key",
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(AgentFramework::Codex, source, message),
                Some(FailureReason::InvalidApiKey),
                "source={source:?}, message={message}"
            );
        }
    }
}

#[test]
fn codex_cyber_refusal_credential_link_preserves_unowned_source_rules() {
    let cyber_refusal: Value = serde_json::from_str(include_str!(
        "../../../../../turbo/packages/pi-agent-runtime/src/test/fixtures/provider-cyber-safety-refusal.json"
    ))
    .unwrap();
    let message = cyber_refusal["errorMessage"].as_str().unwrap().replace(
        "https://example.invalid/policy",
        "https://example.invalid/invalid_api_key",
    );
    for (source, reason) in [
        (
            FailureDetailSource::CodexJsonl,
            FailureReason::SafetyPolicyRefusal,
        ),
        // Only the native credential heuristic may inspect stderr, not the refusal format.
        (FailureDetailSource::Stderr, FailureReason::InvalidApiKey),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(AgentFramework::Codex, source, &message),
            Some(reason),
            "source={source:?}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_codex_incorrect_api_key_message() {
    let reason =
        classify_cli_failure_reason(AgentFramework::Codex, "Incorrect API key provided: sk-...");

    assert_eq!(reason, Some(FailureReason::InvalidApiKey));
}

#[test]
fn cli_failure_reason_ignores_generic_codex_401() {
    let reason = classify_cli_failure_reason(AgentFramework::Codex, "401 unauthorized");

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_exact_codex_safety_policy_refusal() {
    let reason = super::classify_cli_failure_reason(
        AgentFramework::Codex,
        FailureDetailSource::CodexJsonl,
        CODEX_SAFETY_POLICY_REFUSAL_MESSAGE,
    );

    assert_eq!(reason, Some(FailureReason::SafetyPolicyRefusal));
}

#[test]
fn cli_failure_reason_does_not_broadly_classify_safety_policy_text() {
    for message in [
        "policy violation",
        "security risk",
        "This content was flagged for possible cybersecurity risk.",
        "This request was refused by a content policy.",
    ] {
        let reason = super::classify_cli_failure_reason(
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            message,
        );

        assert_eq!(reason, None, "message: {message}");
    }

    assert_eq!(
        super::classify_cli_failure_reason(
            AgentFramework::Codex,
            FailureDetailSource::Stderr,
            CODEX_SAFETY_POLICY_REFUSAL_MESSAGE,
        ),
        None
    );
    assert_eq!(
        super::classify_cli_failure_reason(
            AgentFramework::ClaudeCode,
            FailureDetailSource::CodexJsonl,
            CODEX_SAFETY_POLICY_REFUSAL_MESSAGE,
        ),
        None
    );
}

#[test]
fn content_policy_rejection_is_consistent_across_terminal_frameworks() {
    for message in [
        r#"{"error":{"message":"Content Exists Risk","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}"#,
        r#"unexpected status 400 Bad Request: {"error":{"message":"Content Exists Risk","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}, url: https://api.example.com/responses"#,
        r#"{"error":{"message":"  Content Exists Risk  ","type":"invalid_request_error","code":"invalid_request_error"}}"#,
        r#"API Error: 400 {"error":{"message":"\tContent Exists Risk\n","type":"invalid_request_error","code":"invalid_request_error"}}"#,
    ] {
        for (framework, source) in [
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (AgentFramework::Pi, FailureDetailSource::PiResult),
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
        ] {
            let diagnostic = FailureDiagnostic::new(
                FailureClass::CliNonzero,
                framework,
                PromptMetadata::from_prompt("plain prompt"),
            )
            .with_failure_detail_source(source);
            let failure_message = selected_failure_message(message, source, None);

            assert_eq!(
                with_cli_failure_reason(diagnostic, &failure_message).failure_reason,
                Some(FailureReason::SafetyPolicyRefusal),
                "{framework:?}: {message}"
            );
        }
    }
}

#[test]
fn content_policy_text_classification_does_not_guess_other_request_causes() {
    for message in [
        // Text alone cannot establish the native `other` required for generic
        // Codex request classification; selected native events own that reason.
        r#"{"error":{"message":"Invalid Format","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}"#,
        r#"{"error":{"message":"Input token length too long","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}"#,
        // Same phrase, different envelope shape or missing fields.
        r#"{"error":{"message":"Content Exists Risk","type":"invalid_request_error"}}"#,
        r#"{"error":{"message":"Content Exists Risk","code":"invalid_request_error"}}"#,
        r#"{"error":{"message":"Content Exists Risk","type":"content_filter","code":"content_filter"}}"#,
        r#"{"error":{"message":"Content Exists Risk","type":"other_error","code":"invalid_request_error"}}"#,
        r#"{"error":{"message":"Content Exists Risk","type":"invalid_request_error","code":"other_error"}}"#,
        r#"{"error":{"message":"Content Exists Risk detected in input","type":"invalid_request_error","code":"invalid_request_error"}}"#,
        r#"{"detail":"Content Exists Risk"}"#,
        r#"{"error":{"message":"Content Exists Risk","type":"invalid_request_error","code":"invalid_request_error"}"#,
        "Content Exists Risk",
        "the provider reported Content Exists Risk for this request",
    ] {
        for (framework, source) in [
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (AgentFramework::Pi, FailureDetailSource::PiResult),
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, message),
                None,
                "{framework:?}: {message}"
            );
        }
    }
}

#[test]
fn content_policy_rejection_requires_matching_terminal_source() {
    const ENVELOPE: &str = r#"{"error":{"message":"Content Exists Risk","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}"#;

    for framework in [
        AgentFramework::Codex,
        AgentFramework::Pi,
        AgentFramework::ClaudeCode,
    ] {
        for source in [
            FailureDetailSource::Stderr,
            FailureDetailSource::FallbackExitCode,
            FailureDetailSource::CodexJsonl,
            FailureDetailSource::PiResult,
            FailureDetailSource::ClaudeResult,
        ] {
            if matches!(
                (framework, source),
                (AgentFramework::Codex, FailureDetailSource::CodexJsonl)
                    | (AgentFramework::Pi, FailureDetailSource::PiResult)
                    | (
                        AgentFramework::ClaudeCode,
                        FailureDetailSource::ClaudeResult
                    )
            ) {
                continue;
            }
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, ENVELOPE),
                None,
                "{framework:?}/{source:?}"
            );
        }
    }
}

#[test]
fn content_policy_rejection_preserves_caller_owned_envelope_discovery() {
    const ENVELOPE: &str = r#"{"error":{"message":"  Content Exists Risk  ","type":"invalid_request_error","code":"invalid_request_error"}}"#;
    for message in [
        format!("provider reported: {ENVELOPE}"),
        format!(r#"{{"metadata":"first object"}} {ENVELOPE}"#),
    ] {
        for (framework, source) in [
            (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
            (AgentFramework::Pi, FailureDetailSource::PiResult),
            (
                AgentFramework::ClaudeCode,
                FailureDetailSource::ClaudeResult,
            ),
        ] {
            assert_eq!(
                super::classify_cli_failure_reason(framework, source, &message),
                (framework == AgentFramework::Codex).then_some(FailureReason::SafetyPolicyRefusal),
                "{framework:?}: {message}"
            );
        }
    }
}

#[test]
fn content_policy_rejection_text_keeps_selected_structured_reason() {
    const ENVELOPE: &str = r#"{"error":{"message":"  Content Exists Risk  ","type":"invalid_request_error","code":"invalid_request_error"}}"#;
    for (framework, source) in [
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
        (AgentFramework::Pi, FailureDetailSource::PiResult),
    ] {
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            framework,
            PromptMetadata::from_prompt("plain prompt"),
        );
        let failure_message =
            selected_failure_message(ENVELOPE, source, Some(FailureReason::ProviderRateLimited));
        assert_eq!(
            with_cli_failure_reason(diagnostic, &failure_message).failure_reason,
            Some(FailureReason::ProviderRateLimited),
            "{framework:?}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_codex_oauth_reconnect_required() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: codex-oauth-token. The connector may need to be reconnected.","permission":"model-provider:codex-oauth-token","base":"https://chatgpt.com/backend-api/codex","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, Some(FailureReason::ReconnectRequired));
}

#[test]
fn cli_failure_reason_classifies_codex_oauth_reconnect_required_envelope() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":{"message":"Access token expired and refresh failed for: codex-oauth-token.","code":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}}"#,
    );

    assert_eq!(reason, Some(FailureReason::ReconnectRequired));
}

#[test]
fn cli_failure_reason_classifies_codex_oauth_reconnect_required_after_metadata() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"request metadata {"traceId":"abc","status":502}: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, Some(FailureReason::ReconnectRequired));
}

#[test]
fn cli_failure_reason_classifies_codex_oauth_reconnect_required_after_template_brace() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"request template {response_id: {"error":"TOKEN_REFRESH_FAILED","message":"Refresh failed for {codex} token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, Some(FailureReason::ReconnectRequired));
}

#[test]
fn cli_failure_reason_ignores_codex_oauth_upstream_provider() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token refresh failed for: codex-oauth-token after reconnect_required state.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"upstream_provider"}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_codex_oauth_refresh_without_failure_reason() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token refresh failed for: codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"]}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_non_codex_oauth_reconnect_required() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: test-subdomain.","permission":"connector:test-subdomain","connectors":["test-subdomain"],"failureReason":"reconnect_required"}, url: https://example.example.com/api/v2/tickets"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_codex_oauth_multi_connector_reconnect_required() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: notion, codex-oauth-token.","connectors":["notion","codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_ignores_nested_codex_oauth_reconnect_required_payload() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        r#"unexpected status 502 Bad Gateway: {"debug":{"error":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}}"#,
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_prefers_message_classification_over_carried_reason() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("debug failure"),
    )
    .with_cli_exit_code(1);
    let failure_message = selected_failure_message(
        "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage.",
        FailureDetailSource::Stderr,
        Some(FailureReason::InvalidApiKey),
    );
    let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(diagnostic.failure_reason, Some(FailureReason::UsageLimit));
}

#[test]
fn selected_terminal_evidence_overrides_rewritten_quota_text() {
    for (framework, source) in [
        (AgentFramework::Pi, FailureDetailSource::PiResult),
        (AgentFramework::Codex, FailureDetailSource::CodexJsonl),
    ] {
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            framework,
            PromptMetadata::from_prompt("hello"),
        );
        let failure_message = selected_failure_message(
            "You have hit your ChatGPT usage limit.",
            source,
            Some(FailureReason::ProviderRateLimited),
        );
        assert_eq!(
            with_cli_failure_reason(diagnostic, &failure_message).failure_reason,
            Some(FailureReason::ProviderRateLimited)
        );
    }
}

#[test]
fn cli_failure_reason_preserves_structured_safety_policy_refusal() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("debug failure"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::CodexJsonl);
    let failure_message = selected_failure_message(
        "This request was refused by the provider.",
        FailureDetailSource::CodexJsonl,
        Some(FailureReason::SafetyPolicyRefusal),
    );
    let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::SafetyPolicyRefusal)
    );
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::CodexJsonl)
    );
}

#[test]
fn cli_failure_reason_ignores_non_codex_invalid_api_key_text() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "OpenAI API request failed: invalid_api_key",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_classifies_claude_usage_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "Claude usage limit reached. Visit https://claude.ai/settings/usage.",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_claude_subscription_access_disabled_as_usage_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "Your organization has disabled Claude subscription access for Claude Code · Use an Anthropic API key instead, or ask your admin to enable access",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_claude_session_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "You've hit your session limit · resets 12:50pm (Asia/Shanghai)",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_claude_weekly_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "You've hit your weekly limit · resets 10am (Asia/Shanghai)",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_claude_five_hour_limit_results() {
    for message in [
        "You've hit your 5-hour limit · resets 1:50am (Asia/Shanghai)",
        "You've hit your five-hour limit · resets 1:50am (Asia/Shanghai)",
    ] {
        let failure_message = cli_failure_message(
            1,
            &[],
            Some(&cli_diagnostic(message, FailureDetailSource::ClaudeResult)),
        );
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::ClaudeCode,
            PromptMetadata::from_prompt("plain prompt"),
        )
        .with_cli_exit_code(1)
        .with_cli_observed_exit(CliObservedExitDiagnostic::from_exit_code(1))
        .with_failure_detail_source(failure_message.source);

        let classified = with_cli_failure_reason(diagnostic.clone(), &failure_message);

        assert_eq!(failure_message.message, message);
        assert_eq!(
            classified,
            diagnostic.with_failure_reason(FailureReason::UsageLimit),
            "{message}"
        );
    }
}

#[test]
fn cli_failure_reason_keeps_unowned_claude_limit_text_unclassified() {
    let five_hour_limit = "You've hit your 5-hour limit · resets 1:50am (Asia/Shanghai)";
    let fable_limit = "You've hit your Fable limit · resets 6am (Asia/Shanghai). Switch to another model to continue.";
    for (framework, source, message) in [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            five_hour_limit,
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            five_hour_limit,
        ),
        (
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            five_hour_limit,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            fable_limit,
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            fable_limit,
        ),
        (
            AgentFramework::Pi,
            FailureDetailSource::PiResult,
            fable_limit,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "Tool output: You've hit your 5-hour limit · resets 1:50am (Asia/Shanghai)",
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "You've hit your 5-hour limit while loading a local file.",
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "You've hit your Fable limit while loading a local file.",
        ),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, message),
            None,
            "framework={framework:?}, source={source:?}, message={message}"
        );
    }
}

#[test]
fn cli_failure_reason_classifies_claude_monthly_spend_limit() {
    let reason = classify_cli_failure_reason(
        AgentFramework::ClaudeCode,
        "You've hit your org's monthly spend limit · ask your admin to raise it at claude.ai/settings/usage",
    );

    assert_eq!(reason, Some(FailureReason::UsageLimit));
}

#[test]
fn cli_failure_reason_classifies_claude_personal_monthly_spend_limit_result() {
    let message = "You've hit your monthly spend limit. Switch to another model to continue.";
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::ClaudeResult);
    let failure_message =
        selected_failure_message(message, FailureDetailSource::ClaudeResult, None);

    let classified = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(classified.failure_class, FailureClass::CliNonzero);
    assert_eq!(classified.failure_reason, Some(FailureReason::UsageLimit));
    assert_eq!(
        classified.failure_detail_source,
        Some(FailureDetailSource::ClaudeResult)
    );
}

#[test]
fn cli_failure_reason_keeps_other_personal_spend_limit_text_unclassified() {
    let exact_message = "You've hit your monthly spend limit. Switch to another model to continue.";
    for (framework, source, message) in [
        (
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            exact_message,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            exact_message,
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "You've hit your monthly spend limit while loading a local file.",
        ),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, message),
            None,
            "framework={framework:?}, source={source:?}, message={message}"
        );
    }
}

#[test]
fn cli_failure_reason_ignores_codex_monthly_spend_limit_text() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "You've hit your org's monthly spend limit · ask your admin to raise it at claude.ai/settings/usage",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_keeps_unowned_org_spend_limit_text_unclassified() {
    let message = "You've hit your org's monthly spend limit · ask your admin to raise it at claude.ai/admin-settings/usage";
    for (framework, source, message) in [
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::Stderr,
            message,
        ),
        (
            AgentFramework::Codex,
            FailureDetailSource::CodexJsonl,
            message,
        ),
        (AgentFramework::Pi, FailureDetailSource::PiResult, message),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "You've hit your org's monthly spend limit · ask your admin to raise it at example.invalid/settings/usage",
        ),
        (
            AgentFramework::ClaudeCode,
            FailureDetailSource::ClaudeResult,
            "Failed to load a local file · see claude.ai/admin-settings/usage",
        ),
    ] {
        assert_eq!(
            super::classify_cli_failure_reason(framework, source, message),
            None,
            "framework={framework:?}, source={source:?}, message={message}"
        );
    }
}

#[test]
fn cli_failure_reason_ignores_unrelated_failures() {
    let reason = classify_cli_failure_reason(
        AgentFramework::Codex,
        "permission denied while running command",
    );

    assert_eq!(reason, None);
}

#[test]
fn cli_failure_reason_leaves_unrelated_diagnostic_unchanged() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(2)
    .with_failure_detail_source(FailureDetailSource::Stderr);
    let failure_message = selected_failure_message(
        "permission denied while running command",
        FailureDetailSource::Stderr,
        None,
    );
    let unchanged = with_cli_failure_reason(diagnostic.clone(), &failure_message);

    assert_eq!(unchanged, diagnostic);
}

#[test]
fn cli_failure_reason_is_attached_without_changing_failure_class() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::CodexJsonl);
    let failure_message = selected_failure_message(
        "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage.",
        FailureDetailSource::CodexJsonl,
        None,
    );
    let diagnostic = with_cli_failure_reason(diagnostic, &failure_message);

    assert_eq!(diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(diagnostic.failure_reason, Some(FailureReason::UsageLimit));
    assert_eq!(
        diagnostic.failure_detail_source,
        Some(FailureDetailSource::CodexJsonl)
    );
}

#[test]
fn cli_termination_is_attached_without_changing_failure_reason() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(143)
    .with_failure_reason(FailureReason::ProviderOverloaded);
    let termination = CliTerminationDiagnostic::new(CliTerminationReason::PostResultReap)
        .record_signal(CliTerminationSignal::Sigterm, Some(1401), Some(10_000))
        .with_observed_exit_code(143);

    let with_termination = with_cli_termination(diagnostic.clone(), Some(termination));
    let unchanged = with_cli_termination(diagnostic.clone(), None);

    assert_eq!(with_termination.failure_class, FailureClass::CliNonzero);
    assert_eq!(
        with_termination.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(with_termination.cli_termination, Some(termination));
    assert_eq!(unchanged, diagnostic);
}

#[test]
fn execution_timeout_termination_sets_authoritative_failure_reason() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(124)
    .with_failure_reason(FailureReason::ProviderOverloaded);
    let termination = CliTerminationDiagnostic::new(CliTerminationReason::ExecutionTimeout);

    let with_termination = with_cli_termination(diagnostic, Some(termination));

    assert_eq!(
        with_termination.failure_class,
        FailureClass::CliExecutionError
    );
    assert_eq!(
        with_termination.failure_reason,
        Some(FailureReason::ExecutionTimeout)
    );
    assert_eq!(with_termination.cli_termination, Some(termination));
}

#[test]
fn cli_observed_exit_is_attached_without_changing_failure_reason() {
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(137)
    .with_failure_reason(FailureReason::ProviderOverloaded);
    let observed_exit = CliObservedExitDiagnostic::from_signal(libc::SIGKILL);

    let with_observed_exit =
        with_cli_observed_exit(diagnostic.clone(), Some(observed_exit.clone()));
    let unchanged = with_cli_observed_exit(diagnostic.clone(), None);

    assert_eq!(with_observed_exit.failure_class, FailureClass::CliNonzero);
    assert_eq!(
        with_observed_exit.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(with_observed_exit.cli_observed_exit, Some(observed_exit));
    assert_eq!(unchanged, diagnostic);
}

#[test]
fn cli_terminal_diagnostics_survive_guest_error_persistence() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);
    let fixtures: Vec<String> = serde_json::from_str(include_str!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/cli-terminal-stderr.json"
    )))
    .unwrap();
    for fixture in fixtures {
        let stderr = fixture.as_str();
        let failure = cli_failure_message(1, &[stderr.to_owned()], None);
        assert_eq!(failure.message, stderr);
        assert_eq!(failure.source, FailureDetailSource::Stderr);
        assert_eq!(
            classify_cli_failure_reason(AgentFramework::Pi, &failure.message),
            None
        );
        let diagnostic = with_cli_failure_reason(
            FailureDiagnostic::new(
                FailureClass::CliNonzero,
                AgentFramework::Pi,
                PromptMetadata::from_prompt(""),
            )
            .with_cli_exit_code(1)
            .with_failure_detail_source(failure.source),
            &failure,
        );
        let encoded = serde_json::to_string(&diagnostic).unwrap();
        let decoded: FailureDiagnostic = serde_json::from_str(&encoded).unwrap();
        assert_eq!(decoded.failure_class, FailureClass::CliNonzero);
        assert_eq!(decoded.failure_reason, None);
        let report_path = tmp.path().join(".okou-run-failure");
        write_guest_failure_report(
            report_path.to_str().unwrap(),
            "run-1",
            Some(&failure.message),
            Some(diagnostic.clone()),
        );
        let report = guest_contracts::failure_report::GuestFailureReport::decode(
            &std::fs::read(&report_path).unwrap(),
            "run-1",
        )
        .unwrap();
        assert_eq!(report.error_message.as_deref(), Some(stderr));
        assert_eq!(report.diagnostic, Some(diagnostic));
        let log = std::fs::read_to_string(&system_log_path).unwrap();
        assert!(log.contains(stderr));
        assert!(!log.contains("PRIVATE_"));
    }
}

const PI_PREPARATION_DIAGNOSTIC_LINE: &str = concat!(
    r#"{"type":"pi_preparation_timing","phase":"model_runtime","#,
    r#""durationMs":1,"outcome":"success"}"#
);

#[test]
fn disk_probe_uses_evidence_from_the_selected_failure_source() {
    use FailureDetailSource::*;
    for (source, message, private_signal, expected) in [
        (
            FallbackExitCode,
            "Agent exited with code 2",
            false,
            DiskEvidence::UnexplainedExit,
        ),
        (
            ClaudeResult,
            "database or disk is full",
            false,
            DiskEvidence::LocalErrorOrDisconnect,
        ),
        (
            ClaudeResult,
            "write failed:\\nENOSPC",
            false,
            DiskEvidence::LocalErrorOrDisconnect,
        ),
        (
            ClaudeResult,
            r#"API Error: 400 {"type":"error","error":{"type":"invalid_request_error","message":"SQLITE_FULL"}}"#,
            false,
            DiskEvidence::None,
        ),
        (
            ClaudeResult,
            "unknown upstream failure",
            false,
            DiskEvidence::None,
        ),
        (
            CodexJsonl,
            "persist turn: SQLITE_FULL",
            false,
            DiskEvidence::LocalErrorOrDisconnect,
        ),
        (
            CodexJsonl,
            "Unexpected status 400 Bad Request: SQLITE_FULL",
            false,
            DiskEvidence::None,
        ),
        (
            CodexJsonl,
            "OpenAI API error (400): SQLITE_FULL",
            false,
            DiskEvidence::None,
        ),
        (CodexJsonl, "stream disconnected", false, DiskEvidence::None),
        (PiResult, "SQLITE_FULL", false, DiskEvidence::None),
        (
            PiResult,
            "SQLITE_FULL",
            true,
            DiskEvidence::LocalErrorOrDisconnect,
        ),
        (
            AntigravityResult,
            "Antigravity reported an execution error",
            true,
            DiskEvidence::LocalErrorOrDisconnect,
        ),
        (
            AntigravityResult,
            "Antigravity reported an execution error",
            false,
            DiskEvidence::None,
        ),
    ] {
        let failure = CliFailureMessage {
            message: message.into(),
            source,
            failure_reason: None,
            stderr_disk_full: false,
        };
        assert_eq!(
            failure.disk_evidence(private_signal),
            expected,
            "{source:?}: {message}"
        );
    }

    let tmp = tempfile::tempdir().unwrap();
    let payload_path = tmp
        .path()
        .join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME)
        .join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    paths::ensure_parent_dir(payload_path.to_str().unwrap()).unwrap();
    paths::write_private(
        &payload_path,
        serde_json::to_vec(&guest_contracts::env::RunPayload::default()).unwrap(),
    )
    .unwrap();
    let config = env::GuestConfig::from_raw(env::GuestConfigRaw {
        run_id: "codex-probe-test".into(),
        cli_agent_type: "codex".into(),
        home: Some("/home/user".into()),
        run_payload_file: payload_path.to_string_lossy().into_owned(),
        guest_runtime_dir: Some(tmp.path().to_path_buf()),
        ..env::GuestConfigRaw::default()
    })
    .unwrap();
    let make_codex_result =
        |message: &str, evidence: guest_contracts::codex_failure::CodexFailureEvidence| {
            cli::CliExecutionResult {
                exit_code: 1,
                cli_observed_exit: None,
                stderr_lines: Vec::new(),
                last_event_sequence: None,
                event_delivery: None,
                heartbeat: None,
                jsonl_result: None,
                post_result_cleanup_jsonl_result: None,
                failure_diagnostic: Some(cli::CliFailureDiagnostic {
                    message: message.into(),
                    source: FailureDetailSource::CodexJsonl,
                    failure_reason: None,
                    codex_failure: Some(evidence),
                    antigravity_failure: None,
                }),
                control_error: None,
                cli_termination: None,
                disk_full_signal: false,
            }
        };
    let remote_compaction = cli_nonzero_failure_for_config(
        &config,
        None,
        &make_codex_result(
            "Error running remote compact task: unexpected status 400 Bad Request: SQLITE_FULL",
            guest_contracts::codex_failure::CodexFailureEvidence {
                reported_stage: Some(
                    guest_contracts::codex_failure::CodexFailureStage::RemoteCompaction,
                ),
                native_kind: Some(guest_contracts::codex_failure::CodexNativeFailureKind::Other),
                http_status: None,
            },
        ),
    );
    assert_eq!(remote_compaction.disk_evidence, DiskEvidence::None);

    let local_other = cli_nonzero_failure_for_config(
        &config,
        None,
        &make_codex_result(
            "persist turn: SQLITE_FULL",
            guest_contracts::codex_failure::CodexFailureEvidence {
                reported_stage: None,
                native_kind: Some(guest_contracts::codex_failure::CodexNativeFailureKind::Other),
                http_status: None,
            },
        ),
    );
    assert_eq!(
        local_other.disk_evidence,
        DiskEvidence::LocalErrorOrDisconnect
    );
}

#[test]
fn stderr_disk_evidence_excludes_upstream_http_responses() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    for (lines, expected) in [
        (&["write failed: ENOSPC"][..], true),
        (&["network error"][..], false),
        (
            &[
                "retry failed",
                "API Error: 400",
                "  Invalid parameter: SQLITE_FULL",
            ][..],
            false,
        ),
    ] {
        let stderr = lines
            .iter()
            .map(|line| (*line).to_owned())
            .collect::<Vec<_>>();
        let failure = cli_failure_message(1, &stderr, None);
        assert_eq!(failure.source, FailureDetailSource::Stderr);
        assert_eq!(
            failure.disk_evidence(true) == DiskEvidence::LocalErrorOrDisconnect,
            expected,
            "{lines:?}"
        );
    }
    let mut stderr = vec!["API Error: 400".to_owned()];
    stderr.extend((0..MAX_LOGGED_CLI_STDERR_LINES).map(|_| "provider response body".to_owned()));
    stderr.push("Invalid parameter SQLITE_FULL".into());
    let failure = cli_failure_message(1, &stderr, None);
    assert!(failure.message.contains("SQLITE_FULL"));
    assert_eq!(failure.disk_evidence(false), DiskEvidence::None);
}

#[test]
fn cli_failure_message_reports_the_termination_line_without_preparation_diagnostics() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    let stderr_lines = vec![
        PI_PREPARATION_DIAGNOSTIC_LINE.to_string(),
        "Killed".to_string(),
    ];
    let msg = cli_failure_message(137, &stderr_lines, None);

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(msg.message, "Killed");
    assert!(!msg.message.contains("pi_preparation_timing"));

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(
        system_log.contains("pi_preparation_timing"),
        "the structured diagnostic must stay in the guest log"
    );
}

#[test]
fn cli_failure_message_keeps_a_real_error_alongside_preparation_diagnostics() {
    let stderr_lines = vec![
        PI_PREPARATION_DIAGNOSTIC_LINE.to_string(),
        "TypeError: cannot read properties of undefined".to_string(),
    ];
    let msg = cli_failure_message(1, &stderr_lines, None);

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(
        msg.message,
        "TypeError: cannot read properties of undefined"
    );
}

#[test]
fn cli_failure_message_falls_back_when_only_preparation_diagnostics_remain() {
    let _system_log_state_guard = crate::lock_system_log_test_state();
    let tmp = tempfile::tempdir().unwrap();
    let system_log_path = tmp.path().join("system.log");
    let _system_log_guard = SystemLogOverrideGuard::set(&system_log_path);

    let stderr_lines = vec![
        PI_PREPARATION_DIAGNOSTIC_LINE.to_string(),
        r#"{"type":"pi_preparation_timing","phase":"session_services","durationMs":2,"outcome":"success"}"#.to_string(),
    ];
    let msg = cli_failure_message(137, &stderr_lines, None);

    assert_eq!(msg.source, FailureDetailSource::FallbackExitCode);
    assert_eq!(msg.message, "Agent exited with code 137");

    let system_log = std::fs::read_to_string(&system_log_path).unwrap();
    assert!(system_log.contains("session_services"));
}

#[test]
fn cli_failure_message_preserves_agent_output_that_is_not_a_known_diagnostic() {
    for line in [
        r#"{"type":"user_output","message":"build failed"}"#,
        r#"{"error":"boom"}"#,
        r#"{"type":42}"#,
        "{not json}",
        r#"["pi_preparation_timing"]"#,
        r#"prefix {"type":"pi_preparation_timing"}"#,
    ] {
        let stderr_lines = vec![line.to_string()];
        let msg = cli_failure_message(1, &stderr_lines, None);

        assert_eq!(
            msg.source,
            FailureDetailSource::Stderr,
            "line must stay user visible: {line}"
        );
        assert_eq!(msg.message, line);
    }
}

#[test]
fn cli_failure_message_keeps_an_incomplete_diagnostic_envelope_visible() {
    // A cut-off envelope is no longer parseable. It must stay visible rather
    // than silently removing the only failure detail the user would see.
    let incomplete = r#"{"type":"pi_preparation_timing","phase":"model_runtime""#;
    let stderr_lines = vec![incomplete.to_string()];
    let msg = cli_failure_message(137, &stderr_lines, None);

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(msg.message, incomplete);
}

#[test]
fn cli_failure_message_drops_a_long_diagnostic_envelope_before_display_truncation() {
    let long_diagnostic = format!(
        r#"{{"type":"pi_preparation_timing","phase":"{}"}}"#,
        "x".repeat(MAX_LOGGED_CLI_STDERR_LINE_BYTES)
    );
    let stderr_lines = vec![long_diagnostic, "Killed".to_string()];
    let msg = cli_failure_message(137, &stderr_lines, None);

    assert_eq!(msg.source, FailureDetailSource::Stderr);
    assert_eq!(msg.message, "Killed");
}

#[test]
fn antigravity_result_preserves_event_owned_failure_reason_over_text_classification() {
    let base = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::AntigravityResult);

    // Even when display prose contains `"usage limit"`, an AntigravityResult
    // event-owned `ProviderRateLimited` must not be clobbered into `UsageLimit`.
    let rate_limited = with_cli_failure_reason(
        base.clone(),
        &selected_failure_message(
            "Google reported an Antigravity usage limit",
            FailureDetailSource::AntigravityResult,
            Some(FailureReason::ProviderRateLimited),
        ),
    );
    assert_eq!(
        rate_limited.failure_reason,
        Some(FailureReason::ProviderRateLimited)
    );

    let insufficient_credits = with_cli_failure_reason(
        base.clone(),
        &selected_failure_message(
            "Google reported insufficient Antigravity credits",
            FailureDetailSource::AntigravityResult,
            Some(FailureReason::ProviderInsufficientCredits),
        ),
    );
    assert_eq!(
        insufficient_credits.failure_reason,
        Some(FailureReason::ProviderInsufficientCredits)
    );

    let generic_error = with_cli_failure_reason(
        base,
        &selected_failure_message(
            "Antigravity reported an execution error",
            FailureDetailSource::AntigravityResult,
            None,
        ),
    );
    assert_eq!(generic_error.failure_reason, None);
}

#[test]
fn antigravity_failure_evidence_propagates_only_for_antigravity_result() {
    use guest_contracts::antigravity_failure::{
        AntigravityFailureEvidence, AntigravityFailureSourceKind, AntigravityRpcMethod,
    };

    let make_config = |run_id: &str, cli_agent_type: &str| {
        let tmp = tempfile::tempdir().unwrap();
        let payload_path = tmp
            .path()
            .join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME)
            .join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
        paths::ensure_parent_dir(payload_path.to_str().unwrap()).unwrap();
        paths::write_private(
            &payload_path,
            serde_json::to_vec(&guest_contracts::env::RunPayload {
                prompt: "continue".into(),
                ..Default::default()
            })
            .unwrap(),
        )
        .unwrap();
        let config = env::GuestConfig::from_raw(env::GuestConfigRaw {
            run_id: run_id.into(),
            cli_agent_type: cli_agent_type.into(),
            home: Some("/home/user".into()),
            run_payload_file: payload_path.to_string_lossy().into_owned(),
            guest_runtime_dir: Some(tmp.path().to_path_buf()),
            ..env::GuestConfigRaw::default()
        })
        .unwrap();
        (tmp, config)
    };
    let (_ag_tmp, antigravity_config) = make_config("ag-evidence-test", "antigravity");
    let (_codex_tmp, codex_config) = make_config("codex-evidence-test", "codex");

    let evidence = AntigravityFailureEvidence {
        source_kind: AntigravityFailureSourceKind::RpcError,
        rpc_method: Some(AntigravityRpcMethod::SessionSetConfigOption),
        rpc_code: Some(-32602),
        notice_kind: None,
        http_status: None,
    };

    let make_result = |source: FailureDetailSource, message: &str, stderr_lines: Vec<String>| {
        cli::CliExecutionResult {
            exit_code: 1,
            cli_observed_exit: None,
            stderr_lines,
            last_event_sequence: None,
            event_delivery: None,
            heartbeat: None,
            jsonl_result: None,
            post_result_cleanup_jsonl_result: None,
            failure_diagnostic: Some(cli::CliFailureDiagnostic {
                message: message.into(),
                source,
                failure_reason: Some(FailureReason::UnsupportedModel),
                codex_failure: None,
                antigravity_failure: Some(evidence),
            }),
            control_error: None,
            cli_termination: None,
            disk_full_signal: false,
        }
    };

    let propagated = cli_nonzero_failure_for_config(
        &antigravity_config,
        None,
        &make_result(
            FailureDetailSource::AntigravityResult,
            "Antigravity reported that the selected model is unavailable",
            Vec::new(),
        ),
    );
    assert_eq!(propagated.diagnostic.antigravity_failure, Some(evidence));
    assert_eq!(
        propagated.diagnostic.failure_reason,
        Some(FailureReason::UnsupportedModel)
    );

    // Non-AntigravityResult sources (such as FallbackExitCode) must not propagate
    // Antigravity failure evidence.
    let fallback_exit = cli_nonzero_failure_for_config(
        &antigravity_config,
        None,
        &make_result(
            FailureDetailSource::FallbackExitCode,
            "Antigravity exited without a terminal result",
            Vec::new(),
        ),
    );
    assert_eq!(fallback_exit.diagnostic.antigravity_failure, None);

    // If stderr replaced a generic stdout message, failure_message.source is Stderr
    // rather than AntigravityResult, so stale Antigravity evidence is not copied.
    let stderr_selected = cli_nonzero_failure_for_config(
        &antigravity_config,
        None,
        &make_result(
            FailureDetailSource::AntigravityResult,
            "error",
            vec!["explicit stderr failure".into()],
        ),
    );
    assert_eq!(
        stderr_selected.diagnostic.failure_detail_source,
        Some(FailureDetailSource::Stderr)
    );
    assert_eq!(stderr_selected.diagnostic.antigravity_failure, None);

    // Non-Antigravity frameworks must never copy antigravity_failure.
    let wrong_framework = cli_nonzero_failure_for_config(
        &codex_config,
        None,
        &make_result(
            FailureDetailSource::AntigravityResult,
            "Antigravity reported that the selected model is unavailable",
            Vec::new(),
        ),
    );
    assert_eq!(wrong_framework.diagnostic.antigravity_failure, None);
}
