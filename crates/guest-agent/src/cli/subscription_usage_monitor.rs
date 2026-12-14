//! Background Codex subscription-usage monitor attached to active Codex OAuth turns.
//!
//! Starts strictly after `turn.started` is observed so `api_to_spawn` and
//! time-to-first-token stay untouched, asks the host Runner via
//! `subscription_usage.check` whether quota needs refreshing, triggers an
//! isolated probe child via [`crate::subscription_usage::collect_codex`] when
//! told `collect` (discarding the probe return value because host MITM observes
//! and publishes the upstream response passively), and aborts immediately on drop.

use std::future::Future;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use guest_contracts::subscription_usage::is_valid_account_id;
use runner_rpc_proto::{ErrorCode, Response};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

use crate::subscription_usage::{CodexSubscriptionUsageRequest, ProxyCaEnv, collect_codex};

use super::CliRuntimeConfig;

const CHECK_METHOD: &str = "subscription_usage.check";

const COLLECT_TIMEOUT: Duration = Duration::from_secs(20);
const MIN_SLEEP: Duration = Duration::from_secs(1);
const MAX_SLEEP: Duration = Duration::from_secs(10 * 60);
const ERROR_RETRY_DELAY: Duration = Duration::from_secs(30);

/// Owns the detached background monitor task for one Codex turn.
///
/// Dropping this guard cancels its token and aborts the task immediately;
/// isolated probe workspaces and child process groups clean up synchronously on
/// drop.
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
        .filter(|value| is_valid_account_id(value))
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
    runtime.codex_oauth_mode && !runtime.use_mock_codex
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum CheckRpcResponse {
    #[serde(rename_all = "camelCase")]
    Collect {
        next_check_at_ms: u64,
    },
    #[serde(rename_all = "camelCase")]
    Skip {
        next_check_at_ms: u64,
    },
    Stop {},
}

trait MonitorRpcClient: Send + Sync {
    fn call(&self, method: &'static str, params: Value) -> impl Future<Output = Response> + Send;
}

trait MonitorCollector: Send + Sync {
    fn collect(
        &self,
        request: &CodexSubscriptionUsageRequest,
        cancel: CancellationToken,
    ) -> impl Future<Output = ()> + Send;
}

struct VsockMonitorRpc;

impl MonitorRpcClient for VsockMonitorRpc {
    async fn call(&self, method: &'static str, params: Value) -> Response {
        runner_rpc_client::call(method, params, runner_rpc_client::connect_vsock).await
    }
}

struct RealCodexCollector;

impl MonitorCollector for RealCodexCollector {
    async fn collect(&self, request: &CodexSubscriptionUsageRequest, cancel: CancellationToken) {
        let _ = collect_codex(request, cancel).await;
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

        let check_response = tokio::select! {
            biased;
            () = cancel.cancelled() => break,
            response = rpc.call(CHECK_METHOD, json!({})) => response,
        };

        let check = match check_response {
            Response::Result { data } => {
                match serde_json::from_str::<CheckRpcResponse>(data.get()) {
                    Ok(check) => check,
                    Err(_) => break,
                }
            }
            // Local/ineligible sandboxes do not install the host handler and
            // respond with Unavailable.
            // Rollout compatibility fallback: older Runners deployed before this
            // guest-agent release do not recognize `subscription_usage.check`
            // and respond with UnknownMethod; exit silently instead of looping
            // every 30s until all pre-feature Runners finish draining (#55793).
            Response::Error {
                code: ErrorCode::Unavailable | ErrorCode::UnknownMethod | ErrorCode::InvalidRequest,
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

        let next_check_at_ms = match check {
            CheckRpcResponse::Stop {} => break,
            CheckRpcResponse::Skip { next_check_at_ms } => next_check_at_ms,
            CheckRpcResponse::Collect { next_check_at_ms } => {
                let request = CodexSubscriptionUsageRequest {
                    account_id: account_id.clone(),
                    // Running-sandbox reads never touch `/reset_credits`.
                    exclude_reset_credit_details: true,
                    timeout: COLLECT_TIMEOUT,
                    proxy_ca_env: proxy_ca_env.clone(),
                    now: None,
                };
                let collect_cancel = cancel.child_token();
                tokio::select! {
                    biased;
                    () = cancel.cancelled() => break,
                    () = collector.collect(&request, collect_cancel) => {}
                }
                next_check_at_ms
            }
        };

        let delay = compute_sleep_duration(now_ms(), next_check_at_ms);
        if !sleep_cancellable(&cancel, delay).await {
            break;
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
        async fn call(&self, method: &'static str, params: Value) -> Response {
            self.calls.lock().unwrap().push((method, params));
            self.responses
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or_else(|| Response::error(ErrorCode::Unavailable, Delivery::NotDispatched))
        }
    }

    fn json_result(value: Value) -> Response {
        Response::Result {
            data: serde_json::value::to_raw_value(&value).unwrap(),
        }
    }

    struct RecordingCollector {
        requests: Mutex<Vec<CodexSubscriptionUsageRequest>>,
    }

    impl RecordingCollector {
        fn new() -> Arc<Self> {
            Arc::new(Self {
                requests: Mutex::new(Vec::new()),
            })
        }
    }

    impl MonitorCollector for Arc<RecordingCollector> {
        async fn collect(
            &self,
            request: &CodexSubscriptionUsageRequest,
            _cancel: CancellationToken,
        ) {
            self.requests.lock().unwrap().push(request.clone());
        }
    }

    #[tokio::test]
    async fn exits_silently_on_unavailable_or_stop() {
        for response in [
            Response::error(ErrorCode::Unavailable, Delivery::NotDispatched),
            Response::error(ErrorCode::UnknownMethod, Delivery::NotDispatched),
            Response::error(ErrorCode::InvalidRequest, Delivery::NotDispatched),
            json_result(json!({ "action": "stop" })),
        ] {
            let rpc = ScriptedRpc::new(vec![response]);
            let collector = RecordingCollector::new();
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
            assert_eq!(rpc.recorded_calls()[0].0, CHECK_METHOD);
            assert!(collector.requests.lock().unwrap().is_empty());
        }
    }

    #[tokio::test(start_paused = true)]
    async fn collects_with_excluded_reset_credit_details_then_sleeps_until_next_check() {
        let rpc = ScriptedRpc::new(vec![
            json_result(json!({
                "action": "collect",
                "nextCheckAtMs": 1_002_000
            })),
            json_result(json!({
                "action": "skip",
                "nextCheckAtMs": 1_005_000
            })),
            json_result(json!({ "action": "stop" })),
        ]);
        let collector = RecordingCollector::new();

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
        assert_eq!(requests[0].timeout, COLLECT_TIMEOUT);

        let calls = rpc.recorded_calls();
        assert_eq!(calls.len(), 3);
        assert!(calls.iter().all(|(method, _)| *method == CHECK_METHOD));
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
        async fn collect(
            &self,
            _request: &CodexSubscriptionUsageRequest,
            cancel: CancellationToken,
        ) {
            let _guard = DropNotify(Arc::clone(&self.dropped));
            self.started.notify_one();
            cancel.cancelled().await;
        }
    }

    #[tokio::test]
    async fn dropping_guard_cancels_and_aborts_in_flight_collection_immediately() {
        let rpc = ScriptedRpc::new(vec![json_result(json!({
            "action": "collect",
            "nextCheckAtMs": 1_060_000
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
        assert_eq!(rpc.recorded_calls().len(), 1);
    }
}
