//! Background Codex subscription-usage monitor attached to active Codex OAuth turns.
//!
//! Starts strictly after `turn.started` is observed so `api_to_spawn` and
//! time-to-first-token stay untouched, runs an isolated probe child via
//! [`crate::subscription_usage::collect_codex`] when authorized by the host
//! Runner (`subscription_usage.claim`), reports results back via
//! `subscription_usage.report`, and aborts immediately on drop without waiting
//! for final telemetry flush.

use std::future::Future;
use std::pin::Pin;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use guest_contracts::subscription_usage::{
    SubscriptionUsageFailureCode, SubscriptionUsageResult, SubscriptionUsageStatus,
    is_valid_account_id,
};
use runner_rpc_proto::{ErrorCode, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::subscription_usage::{CodexSubscriptionUsageRequest, ProxyCaEnv, collect_codex};

use super::CliRuntimeConfig;

const CLAIM_METHOD: &str = "subscription_usage.claim";
const REPORT_METHOD: &str = "subscription_usage.report";

const MIN_SLEEP: Duration = Duration::from_secs(1);
const MAX_SLEEP: Duration = Duration::from_secs(10 * 60);
const ERROR_RETRY_DELAY: Duration = Duration::from_secs(30);
const MIN_COLLECT_TIMEOUT_MS: u64 = 1_000;
const MAX_COLLECT_TIMEOUT_MS: u64 = 20_000;

#[cfg(debug_assertions)]
const TEST_MONITOR_OVERRIDE_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_MONITOR";

/// Owns the detached background monitor task for one Codex turn.
///
/// Dropping this guard cancels its token and aborts the task immediately;
/// isolated probe workspaces and child process groups clean up synchronously on
/// drop, and the host Runner cancels any unreported claimed lease independently.
pub(super) struct SubscriptionUsageMonitorGuard {
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

impl Drop for SubscriptionUsageMonitorGuard {
    fn drop(&mut self) {
        self.cancel.cancel();
        self.task.abort();
    }
}

/// Lazily start the background subscription-usage monitor for eligible Codex OAuth turns.
pub(super) fn maybe_start(runtime: &CliRuntimeConfig<'_>) -> Option<SubscriptionUsageMonitorGuard> {
    if !is_monitor_eligible(runtime) {
        return None;
    }

    let account_id = runtime
        .user_env
        .get("CODEX_OAUTH_ACCOUNT_ID")
        .map(String::as_str)
        .filter(|value| !value.trim().is_empty() && is_valid_account_id(value))
        .map(ToOwned::to_owned);
    let proxy_ca_env = ProxyCaEnv::from_process_or_rootfs_defaults();
    let cancel = CancellationToken::new();
    let task_cancel = cancel.clone();
    let task = tokio::spawn(async move {
        run_monitor_loop(
            task_cancel,
            account_id,
            proxy_ca_env,
            VsockMonitorRpc,
            RealCodexCollector,
            current_time_ms,
        )
        .await;
    });

    Some(SubscriptionUsageMonitorGuard { cancel, task })
}

fn is_monitor_eligible(runtime: &CliRuntimeConfig<'_>) -> bool {
    if !runtime.codex_oauth_mode {
        return false;
    }
    if runtime.use_mock_codex {
        #[cfg(debug_assertions)]
        {
            return std::env::var(TEST_MONITOR_OVERRIDE_ENV).as_deref() == Ok("1");
        }
        #[cfg(not(debug_assertions))]
        {
            return false;
        }
    }
    true
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum ClaimRpcResponse {
    #[serde(rename_all = "camelCase")]
    Collect { attempt_id: Uuid, timeout_ms: u64 },
    #[serde(rename_all = "camelCase")]
    Skip {
        #[serde(rename = "reason")]
        _reason: String,
        next_check_at_ms: u64,
    },
    Stop {
        #[serde(rename = "reason")]
        _reason: String,
    },
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ReportRpcParams {
    attempt_id: Uuid,
    outcome: &'static str,
    guest_result: SubscriptionUsageResult,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReportRpcResponse {
    next_check_at_ms: u64,
}

trait MonitorRpcClient: Send + Sync {
    fn call<'a>(
        &'a self,
        method: &'static str,
        params: Value,
    ) -> Pin<Box<dyn Future<Output = Response> + Send + 'a>>;
}

trait MonitorCollector: Send + Sync {
    fn collect<'a>(
        &'a self,
        request: &'a CodexSubscriptionUsageRequest,
        cancel: CancellationToken,
    ) -> Pin<Box<dyn Future<Output = SubscriptionUsageResult> + Send + 'a>>;
}

struct VsockMonitorRpc;

impl MonitorRpcClient for VsockMonitorRpc {
    fn call<'a>(
        &'a self,
        method: &'static str,
        params: Value,
    ) -> Pin<Box<dyn Future<Output = Response> + Send + 'a>> {
        Box::pin(async move {
            runner_rpc_client::call(method, params, runner_rpc_client::connect_vsock).await
        })
    }
}

struct RealCodexCollector;

impl MonitorCollector for RealCodexCollector {
    fn collect<'a>(
        &'a self,
        request: &'a CodexSubscriptionUsageRequest,
        cancel: CancellationToken,
    ) -> Pin<Box<dyn Future<Output = SubscriptionUsageResult> + Send + 'a>> {
        Box::pin(collect_codex(request, cancel))
    }
}

async fn run_monitor_loop<R, C, F>(
    cancel: CancellationToken,
    account_id: Option<String>,
    proxy_ca_env: ProxyCaEnv,
    rpc: R,
    collector: C,
    now_ms: F,
) where
    R: MonitorRpcClient,
    C: MonitorCollector,
    F: Fn() -> u64 + Send + Sync,
{
    loop {
        if cancel.is_cancelled() {
            break;
        }

        let claim_response = tokio::select! {
            biased;
            () = cancel.cancelled() => break,
            response = rpc.call(CLAIM_METHOD, json!({})) => response,
        };

        let claim = match claim_response {
            Response::Result { data } => {
                match serde_json::from_str::<ClaimRpcResponse>(data.get()) {
                    Ok(claim) => claim,
                    Err(_) => break,
                }
            }
            // Rollout compatibility fallback (docs/fallback.md):
            // - Surface: new guest-agent -> old runner during rolling deployment
            //   (`UnknownMethod`), plus local/ineligible sandboxes (`Unavailable`).
            // - Why acceptable: exits the background monitor silently without
            //   affecting user Codex execution; EphemeralTask reads remain active.
            // - Removal gate: `UnknownMethod` may be removed after all production
            //   runners serve `subscription_usage.*` (tracked under #55793);
            //   `Unavailable` remains permanent for ineligible/local runs.
            Response::Error {
                code: ErrorCode::UnknownMethod | ErrorCode::Unavailable,
                ..
            }
            | Response::Event { .. } => break,
            Response::Error { .. } => {
                if !sleep_cancellable(&cancel, ERROR_RETRY_DELAY).await {
                    break;
                }
                continue;
            }
        };

        match claim {
            ClaimRpcResponse::Stop { .. } => break,
            ClaimRpcResponse::Skip {
                next_check_at_ms, ..
            } => {
                let delay = compute_sleep_duration(now_ms(), next_check_at_ms);
                if !sleep_cancellable(&cancel, delay).await {
                    break;
                }
            }
            ClaimRpcResponse::Collect {
                attempt_id,
                timeout_ms,
            } => {
                let request = CodexSubscriptionUsageRequest {
                    account_id: account_id.clone(),
                    // Running-sandbox reads never touch `/reset_credits`.
                    exclude_reset_credit_details: true,
                    timeout: Duration::from_millis(
                        timeout_ms.clamp(MIN_COLLECT_TIMEOUT_MS, MAX_COLLECT_TIMEOUT_MS),
                    ),
                    proxy_ca_env: proxy_ca_env.clone(),
                    now: None,
                };
                let collect_cancel = cancel.child_token();
                let result = tokio::select! {
                    biased;
                    () = cancel.cancelled() => break,
                    result = collector.collect(&request, collect_cancel) => result,
                };
                if cancel.is_cancelled() {
                    break;
                }

                let outcome = outcome_for_result(&result);
                let Ok(params) = serde_json::to_value(ReportRpcParams {
                    attempt_id,
                    outcome,
                    guest_result: result,
                }) else {
                    break;
                };

                let report_response = tokio::select! {
                    biased;
                    () = cancel.cancelled() => break,
                    response = rpc.call(REPORT_METHOD, params) => response,
                };

                let delay = match report_response {
                    Response::Result { data } => {
                        match serde_json::from_str::<ReportRpcResponse>(data.get()) {
                            Ok(report) => compute_sleep_duration(now_ms(), report.next_check_at_ms),
                            Err(_) => ERROR_RETRY_DELAY,
                        }
                    }
                    Response::Error {
                        code: ErrorCode::UnknownMethod | ErrorCode::Unavailable,
                        ..
                    }
                    | Response::Event { .. } => break,
                    Response::Error { .. } => ERROR_RETRY_DELAY,
                };
                if !sleep_cancellable(&cancel, delay).await {
                    break;
                }
            }
        }
    }
}

fn outcome_for_result(result: &SubscriptionUsageResult) -> &'static str {
    match result.status {
        SubscriptionUsageStatus::Ok => "collected",
        SubscriptionUsageStatus::Error => {
            if result
                .failure
                .as_ref()
                .is_some_and(|failure| failure.code == SubscriptionUsageFailureCode::Cancelled)
            {
                "cancelled"
            } else {
                "failed"
            }
        }
    }
}

fn compute_sleep_duration(now_ms: u64, next_check_at_ms: u64) -> Duration {
    let delta_ms = next_check_at_ms.saturating_sub(now_ms);
    Duration::from_millis(delta_ms).clamp(MIN_SLEEP, MAX_SLEEP)
}

async fn sleep_cancellable(cancel: &CancellationToken, delay: Duration) -> bool {
    tokio::select! {
        biased;
        () = cancel.cancelled() => false,
        () = tokio::time::sleep(delay) => true,
    }
}

fn current_time_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|duration| u64::try_from(duration.as_millis()).ok())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use std::collections::VecDeque;
    use std::sync::{Arc, Mutex};

    use guest_contracts::subscription_usage::{
        ResetCreditDetailsStatus, SubscriptionUsageProvider, SubscriptionUsageResetCredits,
        SubscriptionUsageSnapshot,
    };
    use runner_rpc_proto::Delivery;
    use tokio::sync::Notify;

    use super::*;

    struct ScriptedRpc {
        calls: Mutex<Vec<(&'static str, Value)>>,
        responses: Mutex<VecDeque<Response>>,
    }

    impl ScriptedRpc {
        fn new(responses: Vec<Response>) -> Arc<Self> {
            Arc::new(Self {
                calls: Mutex::new(Vec::new()),
                responses: Mutex::new(responses.into()),
            })
        }

        fn recorded_calls(&self) -> Vec<(&'static str, Value)> {
            self.calls.lock().unwrap().clone()
        }
    }

    impl MonitorRpcClient for Arc<ScriptedRpc> {
        fn call<'a>(
            &'a self,
            method: &'static str,
            params: Value,
        ) -> Pin<Box<dyn Future<Output = Response> + Send + 'a>> {
            self.calls.lock().unwrap().push((method, params));
            let response = self
                .responses
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| {
                    Response::error(ErrorCode::Unavailable, Delivery::NotDispatched)
                });
            Box::pin(async move { response })
        }
    }

    fn json_result(value: Value) -> Response {
        Response::Result {
            data: serde_json::value::to_raw_value(&value).unwrap(),
        }
    }

    struct StubCollector {
        requests: Mutex<Vec<CodexSubscriptionUsageRequest>>,
        result: SubscriptionUsageResult,
    }

    impl StubCollector {
        fn new(result: SubscriptionUsageResult) -> Arc<Self> {
            Arc::new(Self {
                requests: Mutex::new(Vec::new()),
                result,
            })
        }
    }

    impl MonitorCollector for Arc<StubCollector> {
        fn collect<'a>(
            &'a self,
            request: &'a CodexSubscriptionUsageRequest,
            _cancel: CancellationToken,
        ) -> Pin<Box<dyn Future<Output = SubscriptionUsageResult> + Send + 'a>> {
            self.requests.lock().unwrap().push(request.clone());
            let result = self.result.clone();
            Box::pin(async move { result })
        }
    }

    #[tokio::test]
    async fn exits_silently_on_unknown_method_unavailable_or_stop() {
        for response in [
            Response::error(ErrorCode::UnknownMethod, Delivery::NotDispatched),
            Response::error(ErrorCode::Unavailable, Delivery::NotDispatched),
            json_result(json!({ "action": "stop", "reason": "feature_disabled" })),
        ] {
            let rpc = ScriptedRpc::new(vec![response]);
            let collector = StubCollector::new(SubscriptionUsageResult::error(
                SubscriptionUsageProvider::Codex,
                SubscriptionUsageFailureCode::Timeout,
                None,
            ));
            run_monitor_loop(
                CancellationToken::new(),
                Some("ws_123".to_string()),
                ProxyCaEnv::from_process_or_rootfs_defaults(),
                Arc::clone(&rpc),
                Arc::clone(&collector),
                || 1_000_000,
            )
            .await;
            assert_eq!(rpc.recorded_calls().len(), 1);
            assert_eq!(rpc.recorded_calls()[0].0, CLAIM_METHOD);
            assert!(collector.requests.lock().unwrap().is_empty());
        }
    }

    #[tokio::test(start_paused = true)]
    async fn collects_with_excluded_reset_credit_details_and_reports_until_stopped() {
        let attempt_id = Uuid::new_v4();
        let rpc = ScriptedRpc::new(vec![
            json_result(json!({
                "action": "collect",
                "attemptId": attempt_id,
                "excludeResetCreditDetails": false,
                "timeoutMs": 60_000
            })),
            json_result(json!({
                "published": true,
                "reason": "published",
                "nextCheckAtMs": 1_002_000
            })),
            json_result(json!({
                "action": "stop",
                "reason": "run_inactive"
            })),
        ]);
        let collector = StubCollector::new(SubscriptionUsageResult::ok(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageSnapshot {
                plan_type: Some("pro".to_string()),
                usage: None,
                credits: None,
                reset_credits: Some(SubscriptionUsageResetCredits {
                    available_count: Some(2),
                    next_expires_at: None,
                    details_status: ResetCreditDetailsStatus::Excluded,
                }),
            },
        ));

        run_monitor_loop(
            CancellationToken::new(),
            Some("ws_account_1".to_string()),
            ProxyCaEnv::from_process_or_rootfs_defaults(),
            Arc::clone(&rpc),
            Arc::clone(&collector),
            || 1_000_000,
        )
        .await;

        let requests = collector.requests.lock().unwrap();
        assert_eq!(requests.len(), 1);
        assert!(requests[0].exclude_reset_credit_details);
        assert_eq!(requests[0].account_id.as_deref(), Some("ws_account_1"));
        assert_eq!(
            requests[0].timeout,
            Duration::from_millis(MAX_COLLECT_TIMEOUT_MS)
        );

        let calls = rpc.recorded_calls();
        assert_eq!(calls.len(), 3);
        assert_eq!(calls[0].0, CLAIM_METHOD);
        assert_eq!(calls[1].0, REPORT_METHOD);
        assert_eq!(calls[1].1["attemptId"], attempt_id.to_string());
        assert_eq!(calls[1].1["outcome"], "collected");
        assert_eq!(calls[2].0, CLAIM_METHOD);
    }

    struct BlockingCollector {
        started: Arc<Notify>,
        dropped: Arc<Notify>,
    }

    struct DropNotify(Arc<Notify>);
    impl Drop for DropNotify {
        fn drop(&mut self) {
            self.0.notify_one();
        }
    }

    impl MonitorCollector for Arc<BlockingCollector> {
        fn collect<'a>(
            &'a self,
            _request: &'a CodexSubscriptionUsageRequest,
            cancel: CancellationToken,
        ) -> Pin<Box<dyn Future<Output = SubscriptionUsageResult> + Send + 'a>> {
            let started = Arc::clone(&self.started);
            let dropped = Arc::clone(&self.dropped);
            Box::pin(async move {
                let _guard = DropNotify(dropped);
                started.notify_one();
                cancel.cancelled().await;
                SubscriptionUsageResult::error(
                    SubscriptionUsageProvider::Codex,
                    SubscriptionUsageFailureCode::Cancelled,
                    None,
                )
            })
        }
    }

    #[tokio::test]
    async fn dropping_guard_cancels_and_aborts_in_flight_collection_immediately() {
        let attempt_id = Uuid::new_v4();
        let rpc = ScriptedRpc::new(vec![json_result(json!({
            "action": "collect",
            "attemptId": attempt_id,
            "excludeResetCreditDetails": true,
            "timeoutMs": 15_000
        }))]);
        let started = Arc::new(Notify::new());
        let dropped = Arc::new(Notify::new());
        let collector = Arc::new(BlockingCollector {
            started: Arc::clone(&started),
            dropped: Arc::clone(&dropped),
        });
        let cancel = CancellationToken::new();
        let task_cancel = cancel.clone();
        let task = tokio::spawn(run_monitor_loop(
            task_cancel,
            None,
            ProxyCaEnv::from_process_or_rootfs_defaults(),
            Arc::clone(&rpc),
            collector,
            || 1_000_000,
        ));
        let guard = SubscriptionUsageMonitorGuard { cancel, task };

        started.notified().await;
        drop(guard);
        tokio::time::timeout(Duration::from_secs(1), dropped.notified())
            .await
            .expect("in-flight collection should drop immediately when monitor guard drops");

        // Guard drop must not block on sending a final report.
        assert_eq!(rpc.recorded_calls().len(), 1);
    }
}
