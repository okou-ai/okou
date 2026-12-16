//! Isolated subscription-usage trigger module and pre-init CLI helper.
//!
//! EphemeralTasks invoke the packaged rootfs entry point
//! `/usr/local/bin/guest-agent subscription-usage <provider>` (`codex`,
//! `antigravity`, or `claude`), dispatched before ordinary Guest Agent
//! initialization via [`run_from_args`], which runs the official provider CLI
//! in an isolated workspace so the host MITM proxy observes and forwards the
//! upstream response to the API.

mod antigravity;
mod claude;
mod codex;
mod workspace;

use std::ffi::OsString;
use std::io::{self, Write};
use std::time::Duration;

use guest_contracts::runtime_environment::TRUSTED_ROOTFS_ENVIRONMENT;
use guest_contracts::subscription_usage::{
    SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS, SUBSCRIPTION_USAGE_EXIT_FAILED,
    SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST, SUBSCRIPTION_USAGE_EXIT_SUCCESS,
    SUBSCRIPTION_USAGE_FLAG_ACCOUNT_ID, SUBSCRIPTION_USAGE_FLAG_EXCLUDE_RESET_CREDIT_DETAILS,
    SUBSCRIPTION_USAGE_FLAG_TIMEOUT_MS, SUBSCRIPTION_USAGE_PROXY_CA_ENV, SubscriptionUsageProvider,
    is_valid_account_id, is_valid_timeout_ms,
};
use tokio_util::sync::CancellationToken;

use crate::workload_containment::WorkloadContainment;

/// ExecutionContext feature flag requesting running-sandbox subscription-usage
/// collection (including one background Codex or Claude Code usage probe during
/// the turn).
pub(crate) const SANDBOX_SUBSCRIPTION_USAGE_FEATURE_FLAG: &str = "_sandboxSubscriptionUsage";

const RUNNING_SANDBOX_TRIGGER_TIMEOUT: Duration = Duration::from_secs(14);
const RUNNING_SANDBOX_CLEANUP_GRACE: Duration = Duration::from_secs(1);

pub(crate) fn has_test_codex_binary_override() -> bool {
    #[cfg(debug_assertions)]
    {
        codex::has_test_codex_binary_override()
    }
    #[cfg(not(debug_assertions))]
    {
        false
    }
}

pub(crate) fn has_test_claude_binary_override() -> bool {
    #[cfg(debug_assertions)]
    {
        claude::has_test_claude_binary_override()
    }
    #[cfg(not(debug_assertions))]
    {
        false
    }
}

/// Best-effort background Codex usage trigger scoped to one running sandbox turn.
///
/// Spawns the isolated probe once in the background and ignores its output so
/// the host MITM proxy observes the upstream `/wham/usage` response. Always
/// call [`Self::cancel_and_cleanup`] before exiting the turn; `Drop` remains a
/// synchronous cancellation safety net.
pub(crate) struct BackgroundCodexUsageTrigger {
    cancel: CancellationToken,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl BackgroundCodexUsageTrigger {
    pub(crate) fn start(containment: Option<WorkloadContainment>) -> Self {
        let cancel = CancellationToken::new();
        let task_cancel = cancel.clone();
        let request = CodexSubscriptionUsageRequest {
            account_id: None,
            exclude_reset_credit_details: true,
            timeout: RUNNING_SANDBOX_TRIGGER_TIMEOUT,
            proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
        };
        let task = tokio::spawn(async move {
            let _ = codex::trigger(&request, containment.as_ref(), task_cancel).await;
        });
        Self {
            cancel,
            task: Some(task),
        }
    }

    pub(crate) async fn cancel_and_cleanup(mut self) {
        self.cancel.cancel();
        if let Some(mut task) = self.task.take()
            && tokio::time::timeout(RUNNING_SANDBOX_CLEANUP_GRACE, &mut task)
                .await
                .is_err()
        {
            task.abort();
            let _ = task.await;
        }
    }
}

impl Drop for BackgroundCodexUsageTrigger {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

/// Best-effort background Claude Code usage trigger scoped to one running
/// sandbox turn.
///
/// Spawns the isolated `/usage` probe once in the background and ignores its
/// output so the host MITM proxy observes the upstream `/api/oauth/usage`
/// response. Always call [`Self::cancel_and_cleanup`] before exiting the turn;
/// `Drop` remains a synchronous cancellation safety net.
pub(crate) struct BackgroundClaudeUsageTrigger {
    cancel: CancellationToken,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl BackgroundClaudeUsageTrigger {
    pub(crate) fn start(containment: Option<WorkloadContainment>) -> Self {
        let cancel = CancellationToken::new();
        let task_cancel = cancel.clone();
        let request = ClaudeSubscriptionUsageRequest {
            timeout: RUNNING_SANDBOX_TRIGGER_TIMEOUT,
            proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
        };
        let task = tokio::spawn(async move {
            let _ = claude::trigger(&request, containment.as_ref(), task_cancel).await;
        });
        Self {
            cancel,
            task: Some(task),
        }
    }

    pub(crate) async fn cancel_and_cleanup(mut self) {
        self.cancel.cancel();
        if let Some(mut task) = self.task.take()
            && tokio::time::timeout(RUNNING_SANDBOX_CLEANUP_GRACE, &mut task)
                .await
                .is_err()
        {
            task.abort();
            let _ = task.await;
        }
    }
}

impl Drop for BackgroundClaudeUsageTrigger {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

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

    pub(crate) fn entries(&self) -> &[(&'static str, OsString)] {
        &self.entries
    }
}

/// Request options for an isolated Codex subscription-usage probe.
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
}

/// Request options for an isolated Antigravity subscription-usage probe.
#[derive(Debug, Clone)]
pub struct AntigravitySubscriptionUsageRequest {
    /// Wall-clock deadline for spawning and completing `agy usage --json`.
    pub timeout: Duration,
    /// Trusted proxy CA environment passed to the isolated `agy` child.
    pub proxy_ca_env: ProxyCaEnv,
}

/// Request options for an isolated Claude Code subscription-usage probe.
#[derive(Debug, Clone)]
pub struct ClaudeSubscriptionUsageRequest {
    /// Wall-clock deadline for spawning and completing `claude -p /usage`.
    pub timeout: Duration,
    /// Trusted proxy CA environment passed to the isolated `claude` child.
    pub proxy_ca_env: ProxyCaEnv,
}

/// Trigger an isolated, bounded Antigravity `agy usage --json` invocation so
/// the host MITM proxy observes the upstream Cloud Code responses.
pub async fn collect_antigravity(
    request: &AntigravitySubscriptionUsageRequest,
    cancel: CancellationToken,
) -> bool {
    let timeout_ms = u64::try_from(request.timeout.as_millis()).unwrap_or(u64::MAX);
    if !is_valid_timeout_ms(timeout_ms) {
        return false;
    }

    antigravity::trigger(request, cancel).await
}

/// Trigger an isolated, bounded Claude Code `claude -p /usage` invocation so
/// the host MITM proxy observes `GET https://api.anthropic.com/api/oauth/usage`.
pub async fn collect_claude(
    request: &ClaudeSubscriptionUsageRequest,
    cancel: CancellationToken,
) -> bool {
    let timeout_ms = u64::try_from(request.timeout.as_millis()).unwrap_or(u64::MAX);
    if !is_valid_timeout_ms(timeout_ms) {
        return false;
    }

    claude::trigger(request, None, cancel).await
}

/// Trigger an isolated, bounded Codex `account/rateLimits/read` in-process so
/// the host MITM proxy observes the upstream response.
///
/// Returns `true` when the app-server returned a well-formed JSON-RPC result,
/// or `false` on invalid inputs, setup/spawn error, timeout, cancellation,
/// protocol error, or RPC error.
pub async fn collect_codex(
    request: &CodexSubscriptionUsageRequest,
    cancel: CancellationToken,
) -> bool {
    let timeout_ms = u64::try_from(request.timeout.as_millis()).unwrap_or(u64::MAX);
    if !is_valid_timeout_ms(timeout_ms)
        || request
            .account_id
            .as_deref()
            .is_some_and(|account_id| !is_valid_account_id(account_id))
    {
        return false;
    }

    codex::trigger(request, None, cancel).await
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
                if provider != SubscriptionUsageProvider::Codex || account_id.is_some() {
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
                if provider != SubscriptionUsageProvider::Codex || exclude_reset_credit_details {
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
/// Dispatched before ordinary Guest Agent initialization. Emits nothing on
/// stdout and never echoes raw arguments or raw CLI output.
pub fn run_from_args(args: impl IntoIterator<Item = OsString>) -> i32 {
    let parsed = match parse_cli_args(args) {
        Ok(parsed) => parsed,
        Err(()) => {
            let _ = writeln!(io::stderr().lock(), "invalid subscription-usage arguments");
            return SUBSCRIPTION_USAGE_EXIT_INVALID_REQUEST;
        }
    };

    let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    else {
        return SUBSCRIPTION_USAGE_EXIT_FAILED;
    };

    let outcome = runtime.block_on(async move {
        let cancel = CancellationToken::new();
        install_signal_cancellation(cancel.clone());

        match parsed.provider {
            SubscriptionUsageProvider::Codex => {
                let request = CodexSubscriptionUsageRequest {
                    account_id: parsed.account_id,
                    exclude_reset_credit_details: parsed.exclude_reset_credit_details,
                    timeout: Duration::from_millis(parsed.timeout_ms),
                    proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
                };
                collect_codex(&request, cancel).await
            }
            SubscriptionUsageProvider::Antigravity => {
                let request = AntigravitySubscriptionUsageRequest {
                    timeout: Duration::from_millis(parsed.timeout_ms),
                    proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
                };
                collect_antigravity(&request, cancel).await
            }
            SubscriptionUsageProvider::Claude => {
                let request = ClaudeSubscriptionUsageRequest {
                    timeout: Duration::from_millis(parsed.timeout_ms),
                    proxy_ca_env: ProxyCaEnv::from_process_or_rootfs_defaults(),
                };
                collect_claude(&request, cancel).await
            }
        }
    });

    if outcome {
        SUBSCRIPTION_USAGE_EXIT_SUCCESS
    } else {
        SUBSCRIPTION_USAGE_EXIT_FAILED
    }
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
    fn parses_valid_antigravity_cli_arguments_and_rejects_codex_only_flags() {
        let minimal = parse_cli_args(os_args(&["antigravity"])).unwrap();
        assert_eq!(
            minimal,
            ParsedCliInvocation {
                provider: SubscriptionUsageProvider::Antigravity,
                account_id: None,
                exclude_reset_credit_details: false,
                timeout_ms: SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS,
            }
        );

        let timed = parse_cli_args(os_args(&["antigravity", "--timeout-ms", "2000"])).unwrap();
        assert_eq!(timed.provider, SubscriptionUsageProvider::Antigravity);
        assert_eq!(timed.timeout_ms, 2_000);

        assert!(parse_cli_args(os_args(&["antigravity", "--account-id", "acct_123"])).is_err());
        assert!(
            parse_cli_args(os_args(&["antigravity", "--exclude-reset-credit-details"])).is_err()
        );
    }

    #[test]
    fn parses_valid_claude_cli_arguments_and_rejects_codex_only_flags() {
        let minimal = parse_cli_args(os_args(&["claude"])).unwrap();
        assert_eq!(
            minimal,
            ParsedCliInvocation {
                provider: SubscriptionUsageProvider::Claude,
                account_id: None,
                exclude_reset_credit_details: false,
                timeout_ms: SUBSCRIPTION_USAGE_DEFAULT_TIMEOUT_MS,
            }
        );

        let timed = parse_cli_args(os_args(&["claude", "--timeout-ms", "2000"])).unwrap();
        assert_eq!(timed.provider, SubscriptionUsageProvider::Claude);
        assert_eq!(timed.timeout_ms, 2_000);

        assert!(parse_cli_args(os_args(&["claude", "--account-id", "acct_123"])).is_err());
        assert!(parse_cli_args(os_args(&["claude", "--exclude-reset-credit-details"])).is_err());
        assert!(parse_cli_args(os_args(&["claude", "--timeout-ms", "10"])).is_err());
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
}
