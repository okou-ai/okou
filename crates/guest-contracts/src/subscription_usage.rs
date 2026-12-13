//! Shared contract for standalone guest subscription-usage collection.
//!
//! Ordinary Runs invoke the guest-agent library directly, while EphemeralTask
//! runs invoke `/usr/local/bin/guest-agent subscription-usage <provider>` with
//! literal arguments and no Run environment or payload scripts. Both paths
//! produce the same bounded, versioned JSON envelope.

use serde::{Deserialize, Serialize};

/// Guest Agent helper subcommand name.
pub const SUBSCRIPTION_USAGE_COMMAND: &str = "subscription-usage";
/// Current wire schema version for [`SubscriptionUsageResult`].
pub const SUBSCRIPTION_USAGE_SCHEMA_VERSION: u32 = 1;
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
/// Maximum serialized JSON output size emitted by the helper.
pub const SUBSCRIPTION_USAGE_MAX_OUTPUT_BYTES: usize = 64 * 1024;
/// Maximum length accepted for a workspace/account identifier.
pub const SUBSCRIPTION_USAGE_MAX_ACCOUNT_ID_BYTES: usize = 256;

/// Exit code when the helper emitted a successful (`status: "ok"`) result.
pub const SUBSCRIPTION_USAGE_EXIT_SUCCESS: i32 = 0;
/// Exit code when the helper emitted a classified failure (`status: "error"`)
/// or could not serialize its output.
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

/// Top-level outcome status of one subscription-usage probe.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SubscriptionUsageStatus {
    /// Usage data was collected and normalized into `snapshot`.
    Ok,
    /// Collection failed; `failure` carries a classified code without raw CLI output.
    Error,
}

/// Machine-readable failure classification without raw CLI stdout/stderr text.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SubscriptionUsageFailureCode {
    /// Caller-supplied request options failed validation.
    InvalidRequest,
    /// Isolated workspace, config, or placeholder auth preparation failed.
    SetupFailed,
    /// The trusted provider CLI binary could not be spawned.
    SpawnFailed,
    /// The probe exceeded its wall-clock deadline.
    Timeout,
    /// The probe was cancelled by token or termination signal.
    Cancelled,
    /// Child output exceeded bounded line, total-byte, or message limits.
    OutputLimitExceeded,
    /// Child output was malformed, truncated, non-UTF-8, or failed schema decoding.
    ProtocolError,
    /// The child process exited before returning a response.
    ChildExited,
    /// Upstream rejected credentials or access (HTTP 401/403).
    UpstreamAuth,
    /// Upstream rate-limited the usage request (HTTP 429).
    UpstreamRateLimited,
    /// Upstream was unavailable or unreachable (HTTP 5xx or transport failure).
    UpstreamUnavailable,
    /// Upstream returned another non-2xx HTTP error (e.g. 4xx).
    UpstreamError,
    /// The provider app-server returned an unclassified JSON-RPC error.
    RpcError,
}

/// Structured failure metadata emitted when `status` is [`SubscriptionUsageStatus::Error`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageFailure {
    /// Stable failure category.
    pub code: SubscriptionUsageFailureCode,
    /// Optional upstream HTTP status code when observed by the adapter.
    pub upstream_status: Option<u16>,
}

/// Normalized quota window observation.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageWindow {
    /// Percentage of the window consumed, clamped to `0.0..=100.0`.
    /// `None` indicates a missing field; `Some(0.0)` indicates 0% used.
    pub used_percent: Option<f64>,
    /// Remaining percentage (`100.0 - used_percent`), or `None` when `used_percent` is missing.
    pub remaining_percent: Option<f64>,
    /// Window reset timestamp formatted as RFC 3339 UTC (`YYYY-MM-DDTHH:MM:SSZ`).
    pub reset_at: Option<String>,
    /// Window length in seconds (for example `18000` for 5 hours, `604800` for weekly).
    pub window_seconds: Option<i64>,
}

/// Mapped five-hour and weekly quota slots.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageWindows {
    /// Five-hour window (or positional primary fallback for non-standard durations).
    pub five_hour: Option<SubscriptionUsageWindow>,
    /// Weekly window (or positional secondary fallback for non-standard durations).
    pub weekly: Option<SubscriptionUsageWindow>,
}

/// Credit balance snapshot reported alongside subscription quotas.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageCredits {
    /// Parsed finite non-negative credit balance. `None` indicates missing/unparseable;
    /// `Some(0.0)` indicates an explicit zero balance.
    pub balance: Option<f64>,
    /// Whether the account has unlimited credits.
    pub unlimited: bool,
}

/// Outcome of the optional reset-credit expiry detail lookup.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ResetCreditDetailsStatus {
    /// Detailed reset-credit entries were fetched and parsed.
    Fetched,
    /// Detailed lookup was intentionally skipped via `excludeResetCreditDetails`.
    Excluded,
    /// Detailed lookup was requested but unavailable, denied, or unparseable.
    Unavailable,
}

/// Rate-limit reset credit count and optional earliest future expiry.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageResetCredits {
    /// Number of available reset credits (`None` when missing; `Some(0)` when zero).
    pub available_count: Option<u64>,
    /// Earliest strictly-future expiry among `available` reset credits (RFC 3339 UTC).
    pub next_expires_at: Option<String>,
    /// Whether detailed expiry entries were fetched, excluded, or unavailable.
    pub details_status: ResetCreditDetailsStatus,
}

/// Normalized subscription usage snapshot emitted on success.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageSnapshot {
    /// Upstream-observed plan tier (never inferred from the placeholder JWT;
    /// missing or unrecognized values map to `None`).
    pub plan_type: Option<String>,
    /// Mapped quota windows (`None` when neither window was present).
    pub usage: Option<SubscriptionUsageWindows>,
    /// Credit balance metadata (`None` when omitted by upstream).
    pub credits: Option<SubscriptionUsageCredits>,
    /// Reset credit summary and optional expiry (`None` when omitted by upstream).
    pub reset_credits: Option<SubscriptionUsageResetCredits>,
}

/// Single bounded, versioned JSON envelope returned by the subscription-usage helper.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SubscriptionUsageResult {
    /// Contract version; currently [`SUBSCRIPTION_USAGE_SCHEMA_VERSION`] (`1`).
    pub schema_version: u32,
    /// Provider adapter that produced this result.
    pub provider: SubscriptionUsageProvider,
    /// High-level outcome status.
    pub status: SubscriptionUsageStatus,
    /// Populated when `status` is [`SubscriptionUsageStatus::Ok`].
    pub snapshot: Option<SubscriptionUsageSnapshot>,
    /// Populated when `status` is [`SubscriptionUsageStatus::Error`].
    pub failure: Option<SubscriptionUsageFailure>,
}

impl SubscriptionUsageResult {
    /// Build a successful versioned result.
    #[must_use]
    pub const fn ok(
        provider: SubscriptionUsageProvider,
        snapshot: SubscriptionUsageSnapshot,
    ) -> Self {
        Self {
            schema_version: SUBSCRIPTION_USAGE_SCHEMA_VERSION,
            provider,
            status: SubscriptionUsageStatus::Ok,
            snapshot: Some(snapshot),
            failure: None,
        }
    }

    /// Build a classified failure result without raw CLI output.
    #[must_use]
    pub const fn error(
        provider: SubscriptionUsageProvider,
        code: SubscriptionUsageFailureCode,
        upstream_status: Option<u16>,
    ) -> Self {
        Self {
            schema_version: SUBSCRIPTION_USAGE_SCHEMA_VERSION,
            provider,
            status: SubscriptionUsageStatus::Error,
            snapshot: None,
            failure: Some(SubscriptionUsageFailure {
                code,
                upstream_status,
            }),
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
    fn round_trips_ok_result_distinguishing_zero_from_missing() {
        let result = SubscriptionUsageResult::ok(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageSnapshot {
                plan_type: Some("pro".to_string()),
                usage: Some(SubscriptionUsageWindows {
                    five_hour: Some(SubscriptionUsageWindow {
                        used_percent: Some(0.0),
                        remaining_percent: Some(100.0),
                        reset_at: Some("2027-01-15T12:00:00Z".to_string()),
                        window_seconds: Some(18_000),
                    }),
                    weekly: None,
                }),
                credits: Some(SubscriptionUsageCredits {
                    balance: Some(0.0),
                    unlimited: false,
                }),
                reset_credits: Some(SubscriptionUsageResetCredits {
                    available_count: Some(0),
                    next_expires_at: None,
                    details_status: ResetCreditDetailsStatus::Fetched,
                }),
            },
        );

        let json = serde_json::to_string(&result).unwrap();
        assert!(json.len() <= SUBSCRIPTION_USAGE_MAX_OUTPUT_BYTES);
        let parsed: SubscriptionUsageResult = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed, result);
        assert_eq!(parsed.schema_version, SUBSCRIPTION_USAGE_SCHEMA_VERSION);
    }

    #[test]
    fn round_trips_classified_failure_without_free_form_fields() {
        let result = SubscriptionUsageResult::error(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageFailureCode::UpstreamAuth,
            Some(401),
        );

        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["schemaVersion"], 1);
        assert_eq!(value["provider"], "codex");
        assert_eq!(value["status"], "error");
        assert_eq!(value["snapshot"], serde_json::Value::Null);
        assert_eq!(value["failure"]["code"], "upstream_auth");
        assert_eq!(value["failure"]["upstreamStatus"], 401);

        let parsed: SubscriptionUsageResult = serde_json::from_value(value).unwrap();
        assert_eq!(parsed, result);
    }

    #[test]
    fn rejects_unknown_fields_and_validates_inputs() {
        let with_extra = r#"{"schemaVersion":1,"provider":"codex","status":"error","snapshot":null,"failure":{"code":"timeout","upstreamStatus":null},"extra":true}"#;
        assert!(serde_json::from_str::<SubscriptionUsageResult>(with_extra).is_err());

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
