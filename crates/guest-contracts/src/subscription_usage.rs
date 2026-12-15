//! Shared contract for standalone guest subscription-usage probes.
//!
//! Ordinary Runs invoke the guest-agent library directly, while EphemeralTask
//! runs invoke `/usr/local/bin/guest-agent subscription-usage <provider>` with
//! literal arguments and no Run environment or payload scripts. Both paths
//! act strictly as thin triggers that run the official provider CLI so the
//! Runner host MITM proxy observes and extracts the upstream response.

use serde::{Deserialize, Serialize};

/// Guest Agent helper subcommand name.
pub const SUBSCRIPTION_USAGE_COMMAND: &str = "subscription-usage";
/// CLI provider selector for ChatGPT/Codex subscriptions.
pub const SUBSCRIPTION_USAGE_CODEX_PROVIDER: &str = "codex";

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
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum SubscriptionUsageProvider {
    /// OpenAI Codex / ChatGPT subscription via official `codex app-server`.
    Codex,
}

impl SubscriptionUsageProvider {
    /// Stable CLI subcommand spelling for this provider.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Codex => SUBSCRIPTION_USAGE_CODEX_PROVIDER,
        }
    }

    /// Parse a CLI provider selector.
    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            SUBSCRIPTION_USAGE_CODEX_PROVIDER => Some(Self::Codex),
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

/// Typed CLI argument builder for invoking `guest-agent subscription-usage codex`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CodexSubscriptionUsageCliArgs {
    /// Optional selected ChatGPT workspace/account ID.
    pub account_id: Option<String>,
    /// Skip the separate reset-credit detail lookup when true.
    pub exclude_reset_credit_details: bool,
    /// Optional wall-clock timeout in milliseconds within the shared bounds.
    pub timeout_ms: Option<u64>,
}

impl CodexSubscriptionUsageCliArgs {
    /// Construct literal `argv` entries starting at the guest-agent executable path.
    #[must_use]
    pub fn to_argv(&self, guest_agent_binary: &str) -> Vec<String> {
        let mut argv = vec![
            guest_agent_binary.to_string(),
            SUBSCRIPTION_USAGE_COMMAND.to_string(),
            SUBSCRIPTION_USAGE_CODEX_PROVIDER.to_string(),
        ];
        if let Some(account_id) = &self.account_id {
            argv.push(SUBSCRIPTION_USAGE_FLAG_ACCOUNT_ID.to_string());
            argv.push(account_id.clone());
        }
        if self.exclude_reset_credit_details {
            argv.push(SUBSCRIPTION_USAGE_FLAG_EXCLUDE_RESET_CREDIT_DETAILS.to_string());
        }
        if let Some(timeout_ms) = self.timeout_ms {
            argv.push(SUBSCRIPTION_USAGE_FLAG_TIMEOUT_MS.to_string());
            argv.push(timeout_ms.to_string());
        }
        argv
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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

    #[test]
    fn builds_exact_codex_cli_argv() {
        let args = CodexSubscriptionUsageCliArgs {
            account_id: Some("acct_workspace_1".to_string()),
            exclude_reset_credit_details: true,
            timeout_ms: Some(12_000),
        };
        assert_eq!(
            args.to_argv("/usr/local/bin/guest-agent"),
            vec![
                "/usr/local/bin/guest-agent",
                "subscription-usage",
                "codex",
                "--account-id",
                "acct_workspace_1",
                "--exclude-reset-credit-details",
                "--timeout-ms",
                "12000",
            ]
        );
    }
}
