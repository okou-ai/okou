//! Shared contract for isolated guest subscription-usage probes.
//!
//! EphemeralTasks invoke `/usr/local/bin/guest-agent subscription-usage <provider>`
//! with literal arguments and no Run environment or payload scripts, running the
//! official provider CLI so the Runner host MITM proxy observes and forwards the
//! upstream response.

/// Guest Agent helper subcommand name.
pub const SUBSCRIPTION_USAGE_COMMAND: &str = "subscription-usage";
/// CLI provider selector for ChatGPT/Codex subscriptions.
pub const SUBSCRIPTION_USAGE_CODEX_PROVIDER: &str = "codex";
/// CLI provider selector for Google AI / Antigravity subscriptions.
pub const SUBSCRIPTION_USAGE_ANTIGRAVITY_PROVIDER: &str = "antigravity";
/// CLI provider selector for Anthropic Claude Code subscriptions.
pub const SUBSCRIPTION_USAGE_CLAUDE_PROVIDER: &str = "claude";

/// CLI flag supplying the selected workspace/account identifier.
pub const SUBSCRIPTION_USAGE_FLAG_ACCOUNT_ID: &str = "--account-id";
/// CLI flag requesting `excludeResetCreditDetails: true` on the Codex RPC.
pub const SUBSCRIPTION_USAGE_FLAG_EXCLUDE_RESET_CREDIT_DETAILS: &str =
    "--exclude-reset-credit-details";
/// CLI flag configuring the bounded wall-clock timeout in milliseconds.
pub const SUBSCRIPTION_USAGE_FLAG_TIMEOUT_MS: &str = "--timeout-ms";

/// Default wall-clock budget for one subscription-usage probe.
pub const SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS: u64 = 15_000;
/// Shortest accepted probe timeout.
pub const SUBSCRIPTION_USAGE_MIN_TIMEOUT_MS: u64 = 1_000;
/// Longest accepted probe timeout.
pub const SUBSCRIPTION_USAGE_MAX_TIMEOUT_MS: u64 = 60_000;
/// Maximum length accepted for a workspace/account identifier.
pub const SUBSCRIPTION_USAGE_MAX_ACCOUNT_ID_BYTES: usize = 256;

/// Exit code when the isolated provider CLI probe completed its read RPC.
pub const SUBSCRIPTION_USAGE_EXIT_SUCCESS: i32 = 0;
/// Exit code when probe setup, spawn, timeout, cancellation, protocol, or RPC failed.
pub const SUBSCRIPTION_USAGE_EXIT_FAILED: i32 = 1;
/// Exit code when CLI arguments failed validation before execution.
pub const SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST: i32 = 2;

/// Proxy CA environment variables inherited from the trusted guest environment
/// or defaulted from [`crate::runtime_environment::TRUSTED_ROOTFS_ENVIRONMENT`].
pub const SUBSCRIPTION_USAGE_PROXY_CA_ENV: [&str; 3] =
    ["SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS", "REQUESTS_CA_BUNDLE"];

/// Supported subscription-usage provider adapters.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SubscriptionUsageProvider {
    /// OpenAI Codex / ChatGPT subscription via official `codex app-server`.
    Codex,
    /// Google AI / Antigravity subscription via official `agy usage --json`.
    Antigravity,
    /// Anthropic Claude Code subscription via official `claude -p /usage`.
    Claude,
}

impl SubscriptionUsageProvider {
    /// Parse a CLI provider selector.
    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            SUBSCRIPTION_USAGE_CODEX_PROVIDER => Some(Self::Codex),
            SUBSCRIPTION_USAGE_ANTIGRAVITY_PROVIDER => Some(Self::Antigravity),
            SUBSCRIPTION_USAGE_CLAUDE_PROVIDER => Some(Self::Claude),
            _ => None,
        }
    }
}

/// Validate a caller-supplied workspace/account identifier.
#[must_use]
pub fn is_valid_account_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= SUBSCRIPTION_USAGE_MAX_ACCOUNT_ID_BYTES
        && value
            .bytes()
            .all(|byte| byte.is_ascii_graphic() && !byte.is_ascii_whitespace())
}

/// Validate a probe timeout in milliseconds against the shared bounds.
#[must_use]
pub const fn is_valid_timeout_ms(timeout_ms: u64) -> bool {
    timeout_ms >= SUBSCRIPTION_USAGE_MIN_TIMEOUT_MS
        && timeout_ms <= SUBSCRIPTION_USAGE_MAX_TIMEOUT_MS
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_supported_providers() {
        assert_eq!(
            SubscriptionUsageProvider::parse("codex"),
            Some(SubscriptionUsageProvider::Codex)
        );
        assert_eq!(
            SubscriptionUsageProvider::parse("antigravity"),
            Some(SubscriptionUsageProvider::Antigravity)
        );
        assert_eq!(
            SubscriptionUsageProvider::parse("claude"),
            Some(SubscriptionUsageProvider::Claude)
        );
        assert_eq!(SubscriptionUsageProvider::parse("unknown"), None);
    }

    #[test]
    fn validates_account_id_and_timeout_bounds() {
        assert!(is_valid_account_id("acct_123-abc"));
        assert!(!is_valid_account_id(""));
        assert!(!is_valid_account_id("acct with space"));
        assert!(!is_valid_account_id("acct\nnewline"));
        assert!(!is_valid_account_id(
            &"a".repeat(SUBSCRIPTION_USAGE_MAX_ACCOUNT_ID_BYTES + 1)
        ));

        assert!(!is_valid_timeout_ms(SUBSCRIPTION_USAGE_MIN_TIMEOUT_MS - 1));
        assert!(is_valid_timeout_ms(SUBSCRIPTION_USAGE_MIN_TIMEOUT_MS));
        assert!(is_valid_timeout_ms(SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS));
        assert!(is_valid_timeout_ms(SUBSCRIPTION_USAGE_MAX_TIMEOUT_MS));
        assert!(!is_valid_timeout_ms(SUBSCRIPTION_USAGE_MAX_TIMEOUT_MS + 1));
    }
}
