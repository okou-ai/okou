//! Shared subscription-usage collection module and pre-init CLI helper.
//!
//! Ordinary Runs can call [`collect_codex`] directly in-process with a
//! [`CancellationToken`]. EphemeralTasks invoke the packaged rootfs entry point
//! `/usr/local/bin/guest-agent subscription-usage codex`, dispatched before
//! ordinary Guest Agent initialization via [`run_from_args`].

mod codex;
mod mapping;
mod workspace;

use std::ffi::OsString;
use std::io::{self, Write};
use std::time::Duration;

use chrono::{DateTime, Utc};
use guest_contracts::runtime_environment::TRUSTED_ROOTFS_ENVIRONMENT;
use guest_contracts::subscription_usage::{
    SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS, SUBSCRIPTION_USAGE_EXIT_FAILED,
    SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST, SUBSCRIPTION_USAGE_EXIT_SUCCESS,
    SUBSCRIPTION_USAGE_FLAG_ACCOUNT_ID, SUBSCRIPTION_USAGE_FLAG_EXCLUDE_RESET_CREDIT_DETAILS,
    SUBSCRIPTION_USAGE_FLAG_TIMEOUT_MS, SUBSCRIPTION_USAGE_MAX_OUTPUT_BYTES,
    SUBSCRIPTION_USAGE_PROXY_CA_ENV, SubscriptionUsageFailureCode, SubscriptionUsageProvider,
    SubscriptionUsageResult, SubscriptionUsageStatus, is_valid_account_id, is_valid_timeout_ms,
};
use tokio_util::sync::CancellationToken;

/// Trusted proxy CA environment variables forwarded to the isolated probe child.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProxyCaEnv {
    entries: Vec<(&'static str, OsString)>,
}

impl ProxyCaEnv {
    /// Inherit non-empty proxy CA variables from the current trusted process
    /// environment, falling back to [`TRUSTED_ROOTFS_ENVIRONMENT`] defaults.
    #[must_use]
    pub fn from_process_or_rootfs_defaults() -> Self {
        let mut entries = Vec::with_capacity(SUBSCRIPTION_USAGE_PROXY_CA_ENV.len());
        for (name, default) in TRUSTED_ROOTFS_ENVIRONMENT {
            if SUBSCRIPTION_USAGE_PROXY_CA_ENV.contains(name) {
                let value = std::env::var_os(name)
                    .filter(|value| !value.is_empty())
                    .unwrap_or_else(|| OsString::from(*default));
                entries.push((*name, value));
            }
        }
        Self { entries }
    }

    /// Construct explicit proxy CA environment overrides (used by callers with
    /// an already-captured runtime environment or tests).
    #[must_use]
    pub fn from_overrides(
        ssl_cert_file: Option<OsString>,
        node_extra_ca_certs: Option<OsString>,
        requests_ca_bundle: Option<OsString>,
    ) -> Self {
        let overrides = [
            ("SSL_CERT_FILE", ssl_cert_file),
            ("NODE_EXTRA_CA_CERTS", node_extra_ca_certs),
            ("REQUESTS_CA_BUNDLE", requests_ca_bundle),
        ];
        let mut entries = Vec::with_capacity(SUBSCRIPTION_USAGE_PROXY_CA_ENV.len());
        for (name, default) in TRUSTED_ROOTFS_ENVIRONMENT {
            if let Some((_, value)) = overrides.iter().find(|(key, _)| key == name) {
                let resolved = value
                    .as_ref()
                    .filter(|v| !v.is_empty())
                    .cloned()
                    .unwrap_or_else(|| OsString::from(*default));
                entries.push((*name, resolved));
            }
        }
        Self { entries }
    }

    pub(crate) fn entries(&self) -> &[(&'static str, OsString)] {
        &self.entries
    }
}

/// Request options for a standalone Codex subscription-usage read.
#[derive(Debug, Clone)]
pub struct CodexSubscriptionUsageRequest {
    /// Optional selected ChatGPT workspace/account ID.
    pub account_id: Option<String>,
    /// When true, sets `excludeResetCreditDetails: true` on `account/rateLimits/read`.
    pub exclude_reset_credit_details: bool,
    /// Wall-clock deadline for spawning and completing the read.
    pub timeout: Duration,
    /// Trusted proxy CA environment passed to the isolated Codex child.
    pub proxy_ca_env: ProxyCaEnv,
    /// Optional clock override for deterministic timestamp mapping in tests.
    pub now: Option<DateTime<Utc>>,
}

impl Default for CodexSubscriptionUsageRequest {
    fn default() -> Self {
        Self {
            account_id: None,
            exclude_reset_credit_details: false,
            timeout: Duration::from_millis(SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS),
            proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
            now: None,
        }
    }
}

/// Run an isolated, bounded Codex subscription-usage probe in-process.
///
/// Always returns a versioned [`SubscriptionUsageResult`] without raw CLI output.
pub async fn collect_codex(
    request: &CodexSubscriptionUsageRequest,
    cancel: CancellationToken,
) -> SubscriptionUsageResult {
    let timeout_ms = u64::try_from(request.timeout.as_millis()).unwrap_or(u64::MAX);
    if !is_valid_timeout_ms(timeout_ms)
        || request
            .account_id
            .as_deref()
            .is_some_and(|account_id| !is_valid_account_id(account_id))
    {
        return SubscriptionUsageResult::error(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageFailureCode::InvalidRequest,
            None,
        );
    }

    codex::collect(request, cancel).await
}

#[derive(Debug, PartialEq, Eq)]
struct ParsedCliInvocation {
    provider: SubscriptionUsageProvider,
    account_id: Option<String>,
    exclude_reset_credit_details: bool,
    timeout_ms: u64,
}

fn parse_cli_args(args: impl IntoIterator<Item = OsString>) -> Result<ParsedCliInvocation, ()> {
    let mut iter = args.into_iter();
    let provider_arg = iter.next().ok_or(())?;
    let provider = provider_arg
        .to_str()
        .and_then(SubscriptionUsageProvider::parse)
        .ok_or(())?;

    let mut account_id: Option<String> = None;
    let mut exclude_reset_credit_details = false;
    let mut timeout_ms: Option<u64> = None;

    while let Some(arg) = iter.next() {
        let flag = arg.to_str().ok_or(())?;
        match flag {
            SUBSCRIPTION_USAGE_FLAG_ACCOUNT_ID => {
                if account_id.is_some() {
                    return Err(());
                }
                let raw = iter.next().ok_or(())?;
                let value = raw.to_str().ok_or(())?;
                if !is_valid_account_id(value) {
                    return Err(());
                }
                account_id = Some(value.to_string());
            }
            SUBSCRIPTION_USAGE_FLAG_EXCLUDE_RESET_CREDIT_DETAILS => {
                if exclude_reset_credit_details {
                    return Err(());
                }
                exclude_reset_credit_details = true;
            }
            SUBSCRIPTION_USAGE_FLAG_TIMEOUT_MS => {
                if timeout_ms.is_some() {
                    return Err(());
                }
                let raw = iter.next().ok_or(())?;
                let parsed = raw.to_str().ok_or(())?.parse::<u64>().map_err(|_| ())?;
                if !is_valid_timeout_ms(parsed) {
                    return Err(());
                }
                timeout_ms = Some(parsed);
            }
            _ => return Err(()),
        }
    }

    Ok(ParsedCliInvocation {
        provider,
        account_id,
        exclude_reset_credit_details,
        timeout_ms: timeout_ms.unwrap_or(SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS),
    })
}

/// CLI entrypoint for `guest-agent subscription-usage <provider> [OPTIONS]`.
///
/// Dispatched before ordinary Guest Agent initialization. Never echoes raw
/// arguments or raw CLI output.
pub fn run_from_args(args: impl IntoIterator<Item = OsString>) -> i32 {
    let parsed = match parse_cli_args(args) {
        Ok(parsed) => parsed,
        Err(()) => {
            let _ = writeln!(io::stderr().lock(), "invalid subscription-usage arguments");
            return SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST;
        }
    };

    let runtime = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(_) => {
            return emit_result(&SubscriptionUsageResult::error(
                parsed.provider,
                SubscriptionUsageFailureCode::SetupFailed,
                None,
            ));
        }
    };

    let result = runtime.block_on(async move {
        let cancel = CancellationToken::new();
        install_signal_cancellation(cancel.clone());

        match parsed.provider {
            SubscriptionUsageProvider::Codex => {
                let request = CodexSubscriptionUsageRequest {
                    account_id: parsed.account_id,
                    exclude_reset_credit_details: parsed.exclude_reset_credit_details,
                    timeout: Duration::from_millis(parsed.timeout_ms),
                    proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
                    now: None,
                };
                collect_codex(&request, cancel).await
            }
        }
    });

    emit_result(&result)
}

fn install_signal_cancellation(cancel: CancellationToken) {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        let mut sigterm = signal(SignalKind::terminate()).ok();
        let mut sigint = signal(SignalKind::interrupt()).ok();
        if sigterm.is_some() || sigint.is_some() {
            tokio::spawn(async move {
                tokio::select! {
                    _ = async {
                        match sigterm.as_mut() {
                            Some(stream) => { let _ = stream.recv().await; }
                            None => std::future::pending::<()>().await,
                        }
                    } => { cancel.cancel(); }
                    _ = async {
                        match sigint.as_mut() {
                            Some(stream) => { let _ = stream.recv().await; }
                            None => std::future::pending::<()>().await,
                        }
                    } => { cancel.cancel(); }
                }
            });
        }
    }
    #[cfg(not(unix))]
    {
        let _ = cancel;
    }
}

fn emit_result(result: &SubscriptionUsageResult) -> i32 {
    let Some((encoded, exit_code)) =
        encode_bounded_result(result, SUBSCRIPTION_USAGE_MAX_OUTPUT_BYTES)
    else {
        return SUBSCRIPTION_USAGE_EXIT_FAILED;
    };

    let mut stdout = io::stdout().lock();
    if stdout.write_all(&encoded).is_err() || stdout.flush().is_err() {
        return SUBSCRIPTION_USAGE_EXIT_FAILED;
    }

    exit_code
}

fn encode_bounded_result(
    result: &SubscriptionUsageResult,
    max_output_bytes: usize,
) -> Option<(Vec<u8>, i32)> {
    let (mut encoded, emitted_status) = match serde_json::to_vec(result) {
        Ok(bytes) if bytes.len().saturating_add(1) <= max_output_bytes => (bytes, result.status),
        _ => {
            let fallback = SubscriptionUsageResult::error(
                result.provider,
                SubscriptionUsageFailureCode::OutputLimitExceeded,
                None,
            );
            let bytes = serde_json::to_vec(&fallback).ok()?;
            (bytes, SubscriptionUsageStatus::Error)
        }
    };
    encoded.push(b'\n');

    let exit_code = match emitted_status {
        SubscriptionUsageStatus::Ok => SUBSCRIPTION_USAGE_EXIT_SUCCESS,
        SubscriptionUsageStatus::Error => SUBSCRIPTION_USAGE_EXIT_FAILED,
    };
    Some((encoded, exit_code))
}

/// Helper for tests converting string slices into `OsString` arguments.
#[cfg(test)]
fn os_args(values: &[&str]) -> Vec<OsString> {
    values.iter().map(OsString::from).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_valid_codex_cli_arguments() {
        let parsed = parse_cli_args(os_args(&[
            "codex",
            "--account-id",
            "acct_123",
            "--exclude-reset-credit-details",
            "--timeout-ms",
            "5000",
        ]))
        .unwrap();
        assert_eq!(
            parsed,
            ParsedCliInvocation {
                provider: SubscriptionUsageProvider::Codex,
                account_id: Some("acct_123".to_string()),
                exclude_reset_credit_details: true,
                timeout_ms: 5_000,
            }
        );

        let minimal = parse_cli_args(os_args(&["codex"])).unwrap();
        assert_eq!(minimal.account_id, None);
        assert!(!minimal.exclude_reset_credit_details);
        assert_eq!(minimal.timeout_ms, SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS);
    }

    #[test]
    fn rejects_invalid_or_duplicate_cli_arguments() {
        assert!(parse_cli_args(os_args(&[])).is_err());
        assert!(parse_cli_args(os_args(&["unknown"])).is_err());
        assert!(parse_cli_args(os_args(&["codex", "--unknown-flag"])).is_err());
        assert!(parse_cli_args(os_args(&["codex", "--account-id"])).is_err());
        assert!(parse_cli_args(os_args(&["codex", "--account-id", ""])).is_err());
        assert!(
            parse_cli_args(os_args(&[
                "codex",
                "--account-id",
                "a",
                "--account-id",
                "b"
            ]))
            .is_err()
        );
        assert!(
            parse_cli_args(os_args(&[
                "codex",
                "--exclude-reset-credit-details",
                "--exclude-reset-credit-details"
            ]))
            .is_err()
        );
        assert!(parse_cli_args(os_args(&["codex", "--timeout-ms", "500"])).is_err());
        assert!(parse_cli_args(os_args(&["codex", "--timeout-ms", "999999"])).is_err());
        assert!(parse_cli_args(os_args(&["codex", "--timeout-ms", "abc"])).is_err());
    }

    #[test]
    fn encode_bounded_result_enforces_newline_inclusive_cap_and_error_exit_code() {
        let ok = SubscriptionUsageResult::ok(
            SubscriptionUsageProvider::Codex,
            guest_contracts::subscription_usage::SubscriptionUsageSnapshot {
                plan_type: Some("pro".to_string()),
                usage: None,
                credits: None,
                reset_credits: None,
            },
        );
        let serialized_len = serde_json::to_vec(&ok).unwrap().len();

        // Exact cap including trailing newline succeeds with exit 0.
        let (exact_bytes, exact_code) = encode_bounded_result(&ok, serialized_len + 1).unwrap();
        assert_eq!(exact_code, SUBSCRIPTION_USAGE_EXIT_SUCCESS);
        assert_eq!(exact_bytes.len(), serialized_len + 1);
        assert!(exact_bytes.ends_with(b"\n"));

        // One byte smaller triggers bounded fallback error AND exit 1 (never exit 0).
        let (fallback_bytes, fallback_code) = encode_bounded_result(&ok, serialized_len).unwrap();
        assert_eq!(fallback_code, SUBSCRIPTION_USAGE_EXIT_FAILED);
        assert!(fallback_bytes.ends_with(b"\n"));
        let decoded: SubscriptionUsageResult = serde_json::from_slice(&fallback_bytes).unwrap();
        assert_eq!(decoded.status, SubscriptionUsageStatus::Error);
        assert_eq!(
            decoded.failure.map(|f| f.code),
            Some(SubscriptionUsageFailureCode::OutputLimitExceeded)
        );
    }
}
