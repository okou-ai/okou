//! Host-owned coordination for running-sandbox Codex subscription usage reads.
//!
//! Two decoupled paths keep guest privilege minimal and avoid cross-process leases:
//! - **Trigger plane**: Guest agents inside eligible Codex OAuth Runs call one
//!   narrow guest RPC (`subscription_usage.check` `{}`). Host checks
//!   `GET /api/runners/runs/:runId/subscription-usage` with a local cooldown and
//!   replies `collect { nextCheckAtMs }`, `skip { nextCheckAtMs }`, or `stop`.
//! - **Data plane**: [`Runtime::spawn_observation_forwarder`] passively receives
//!   trusted host MITM observations from the addon stderr pipe, gates them on
//!   active eligible Runs registered in the same [`Runtime`], coalesces bursts
//!   per `(run_id, account_id, http_status)` without dropping newer exhaustion
//!   observations, and forwards them to
//!   `POST /api/runners/runs/:runId/subscription-usage`.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use runner_provider::{
    PublishSubscriptionUsageRequest, SubscriptionUsageHandle, SubscriptionUsageStatusResponse,
};
use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::{
    ids::RunId,
    subscription_usage::MitmSubscriptionUsageObservation,
    types::{ExecutionContext, SecretConnectorMetadata},
};
use serde::{Deserialize, Serialize};
use tokio::sync::{Notify, mpsc};
use tokio::task::{JoinHandle, JoinSet};
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::guest_rpc;

const FEATURE_FLAG_KEY: &str = "_sandboxSubscriptionUsage";
const CODEX_CLI_AGENT_TYPE: &str = "codex";
const CODEX_PROVIDER_TYPE: &str = "codex-oauth-token";
const MODEL_PROVIDER_SOURCE_TYPE: &str = "model-provider";
const REQUIRED_SECRET_ALIASES: [&str; 2] = ["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"];

const COLLECT_COOLDOWN_MS: u64 = 60_000;
const IN_FLIGHT_RETRY_MS: u64 = 5_000;
const ERROR_RETRY_MS: u64 = 30_000;
const TERMINAL_RESERVE: Duration = Duration::from_secs(1);

const MAX_CONCURRENT_PUBLISHES: usize = 8;
const PUBLISH_COOLDOWN: Duration = Duration::from_secs(5);
const MAX_TRACKED_KEYS: usize = 256;
const ENDED_RUN_GRACE: Duration = Duration::from_secs(10);
const MAX_ELIGIBLE_RUN_ENTRIES: usize = 512;

type PublishKey = (RunId, Uuid, u16);

struct EligibleRunEntry {
    account_id: Uuid,
    token: u64,
    ended_at: Option<Instant>,
}

#[derive(Default)]
struct EligibleRuns {
    runs: Mutex<HashMap<RunId, EligibleRunEntry>>,
    next_token: AtomicU64,
    ended_notify: Notify,
}

impl EligibleRuns {
    fn register(&self, run_id: RunId, account_id: Uuid) -> u64 {
        let token = self.next_token.fetch_add(1, Ordering::Relaxed);
        let now = Instant::now();
        let mut runs = self.runs.lock().unwrap_or_else(|error| error.into_inner());
        if runs.len() >= MAX_ELIGIBLE_RUN_ENTRIES {
            runs.retain(|_, entry| {
                entry
                    .ended_at
                    .is_none_or(|ended| now.saturating_duration_since(ended) < ENDED_RUN_GRACE)
            });
        }
        runs.insert(
            run_id,
            EligibleRunEntry {
                account_id,
                token,
                ended_at: None,
            },
        );
        token
    }

    fn mark_ended(&self, run_id: RunId, token: u64) {
        let marked = {
            let mut runs = self.runs.lock().unwrap_or_else(|error| error.into_inner());
            if let Some(entry) = runs.get_mut(&run_id)
                && entry.token == token
            {
                entry.ended_at = Some(Instant::now());
                true
            } else {
                false
            }
        };
        if marked {
            self.ended_notify.notify_one();
        }
    }

    fn notified(&self) -> tokio::sync::futures::Notified<'_> {
        self.ended_notify.notified()
    }

    fn eligibility(&self, run_id: RunId, account_id: Uuid, now: Instant) -> Option<bool> {
        let mut runs = self.runs.lock().unwrap_or_else(|error| error.into_inner());
        let entry = runs.get(&run_id)?;
        if entry.account_id != account_id {
            return None;
        }
        match entry.ended_at {
            None => Some(false),
            Some(ended) if now.saturating_duration_since(ended) < ENDED_RUN_GRACE => Some(true),
            Some(_) => {
                runs.remove(&run_id);
                None
            }
        }
    }
}

#[derive(Clone)]
pub struct Runtime {
    api: SubscriptionUsageHandle,
    eligible_runs: Arc<EligibleRuns>,
}

impl Runtime {
    pub fn new(api: SubscriptionUsageHandle) -> Self {
        Self {
            api,
            eligible_runs: Arc::new(EligibleRuns::default()),
        }
    }

    /// Return a Run-bound coordinator only when local execution context proves
    /// the Run is an eligible Codex OAuth Run with `_sandboxSubscriptionUsage`
    /// enabled and unambiguous `CHATGPT_ACCESS_TOKEN` + `CHATGPT_ACCOUNT_ID`
    /// bindings for the exact `subscriptionUsageIdentity` account and user.
    pub(crate) fn for_context(&self, context: &ExecutionContext) -> Option<Arc<Run>> {
        let account_id = eligible_codex_account_id(context)?;
        let registration_token = self.eligible_runs.register(context.run_id, account_id);
        Some(Arc::new(Run {
            run_id: context.run_id,
            api: self.api.clone(),
            eligible_runs: Arc::clone(&self.eligible_runs),
            registration_token,
            state: Mutex::new(RunState::default()),
        }))
    }

    /// Passively forward trusted host MITM Codex subscription-usage observations
    /// for active eligible Runs with bounded concurrency and latest-observation
    /// coalescing.
    pub fn spawn_observation_forwarder(
        &self,
        rx: mpsc::Receiver<MitmSubscriptionUsageObservation>,
        cancel: CancellationToken,
    ) -> JoinHandle<()> {
        self.spawn_observation_forwarder_with_cooldown(rx, cancel, PUBLISH_COOLDOWN)
    }

    fn spawn_observation_forwarder_with_cooldown(
        &self,
        rx: mpsc::Receiver<MitmSubscriptionUsageObservation>,
        cancel: CancellationToken,
        cooldown: Duration,
    ) -> JoinHandle<()> {
        let api = self.api.clone();
        let eligible_runs = Arc::clone(&self.eligible_runs);
        tokio::spawn(async move {
            run_observation_forwarder(rx, api, eligible_runs, cancel, cooldown).await;
        })
    }
}

fn eligible_codex_account_id(context: &ExecutionContext) -> Option<Uuid> {
    if context
        .feature_flags
        .as_ref()
        .and_then(|flags| flags.get(FEATURE_FLAG_KEY))
        .copied()
        != Some(true)
    {
        return None;
    }
    if context.cli_agent_type != CODEX_CLI_AGENT_TYPE {
        return None;
    }

    let identity = context.subscription_usage_identity.as_ref()?;
    if identity.user_id.trim().is_empty() || identity.org_id.trim().is_empty() {
        return None;
    }
    if identity.provider_type.as_deref() != Some(CODEX_PROVIDER_TYPE) {
        return None;
    }
    let account_id_str = identity.account_id.as_deref()?;
    let account_id = Uuid::parse_str(account_id_str).ok()?;

    let metadata_map = context.secret_connector_metadata_map.as_ref()?;
    for alias in REQUIRED_SECRET_ALIASES {
        let meta = metadata_map.get(alias)?;
        if !matches_codex_account_binding(meta, account_id_str, &identity.user_id) {
            return None;
        }
    }

    // Fail closed if any other Codex OAuth binding exists for a different account/user.
    for meta in metadata_map.values() {
        if meta.source_type == MODEL_PROVIDER_SOURCE_TYPE
            && meta.metadata_key.as_deref() == Some(CODEX_PROVIDER_TYPE)
            && !matches_codex_account_binding(meta, account_id_str, &identity.user_id)
        {
            return None;
        }
    }

    Some(account_id)
}

fn matches_codex_account_binding(
    meta: &SecretConnectorMetadata,
    account_id: &str,
    user_id: &str,
) -> bool {
    meta.source_type == MODEL_PROVIDER_SOURCE_TYPE
        && meta.metadata_key.as_deref() == Some(CODEX_PROVIDER_TYPE)
        && meta.source_id.as_deref() == Some(account_id)
        && meta.source_user_id.as_deref() == Some(user_id)
}

#[derive(Default)]
struct RunState {
    stopped: bool,
    next_check_at_ms: u64,
    check_in_flight: bool,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct EmptyParams {}

#[derive(Serialize)]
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

struct CheckInFlightGuard<'a> {
    state: &'a Mutex<RunState>,
    armed: bool,
}

impl<'a> CheckInFlightGuard<'a> {
    fn new(state: &'a Mutex<RunState>) -> Self {
        Self { state, armed: true }
    }

    fn finish(&mut self, update: impl FnOnce(&mut RunState)) {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        state.check_in_flight = false;
        self.armed = false;
        update(&mut state);
    }
}

impl Drop for CheckInFlightGuard<'_> {
    fn drop(&mut self) {
        if self.armed {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            state.check_in_flight = false;
        }
    }
}

pub(crate) struct Run {
    run_id: RunId,
    api: SubscriptionUsageHandle,
    eligible_runs: Arc<EligibleRuns>,
    registration_token: u64,
    state: Mutex<RunState>,
}

impl Drop for Run {
    fn drop(&mut self) {
        self.eligible_runs
            .mark_ended(self.run_id, self.registration_token);
    }
}

impl Run {
    pub(crate) async fn dispatch(&self, request: guest_rpc::Request) {
        let guest_rpc::Request {
            input,
            lease,
            run: _,
            started,
            deadline,
            cancelled,
            sandbox_cancelled,
            request,
        } = request;
        let _lease = lease;
        let scope = guest_rpc::Scope {
            cancelled,
            sandbox_cancelled,
            deadline,
        };
        let Some(request_deadline) =
            guest_rpc::standard_request_deadline(request.remaining_ms, started, deadline)
        else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let scope = guest_rpc::Scope {
            deadline: request_deadline,
            ..scope
        };

        if request.method != "subscription_usage.check" {
            scope.error(input, ErrorCode::UnknownMethod).await;
            return;
        }
        if serde_json::from_str::<EmptyParams>(request.params.get()).is_err() {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
        self.handle_check(input, scope).await;
    }

    async fn handle_check(&self, input: Box<dyn sandbox::GuestRpcStream>, scope: guest_rpc::Scope) {
        let now_ms = current_time_ms();
        let immediate = {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            if state.stopped {
                Some(CheckRpcResponse::Stop {})
            } else if state.check_in_flight {
                Some(CheckRpcResponse::Skip {
                    next_check_at_ms: state
                        .next_check_at_ms
                        .max(now_ms.saturating_add(IN_FLIGHT_RETRY_MS)),
                })
            } else if now_ms < state.next_check_at_ms {
                Some(CheckRpcResponse::Skip {
                    next_check_at_ms: state.next_check_at_ms,
                })
            } else {
                state.check_in_flight = true;
                None
            }
        };
        if let Some(response) = immediate {
            write_json(input, &scope, &response).await;
            return;
        }

        let mut guard = CheckInFlightGuard::new(&self.state);
        let work_scope = guest_rpc::Scope {
            deadline: scope
                .deadline
                .checked_sub(TERMINAL_RESERVE)
                .unwrap_or(scope.deadline),
            cancelled: scope.cancelled.clone(),
            sandbox_cancelled: scope.sandbox_cancelled.clone(),
        };

        let response = match work_scope.wait(self.api.status(self.run_id)).await {
            Some(Ok(SubscriptionUsageStatusResponse::Collect {})) => {
                let next_check_at_ms = current_time_ms().saturating_add(COLLECT_COOLDOWN_MS);
                guard.finish(|state| {
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                });
                CheckRpcResponse::Collect { next_check_at_ms }
            }
            Some(Ok(SubscriptionUsageStatusResponse::Skip { next_check_at_ms })) => {
                guard.finish(|state| {
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                });
                CheckRpcResponse::Skip { next_check_at_ms }
            }
            Some(Ok(SubscriptionUsageStatusResponse::Stop {})) => {
                guard.finish(|state| {
                    state.stopped = true;
                });
                CheckRpcResponse::Stop {}
            }
            Some(Err(error)) => {
                tracing::warn!(
                    run_id = %self.run_id,
                    %error,
                    "subscription usage status check failed"
                );
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                guard.finish(|state| {
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                });
                CheckRpcResponse::Skip { next_check_at_ms }
            }
            None => {
                if scope.cancelled.is_cancelled() || scope.sandbox_cancelled.is_cancelled() {
                    return;
                }
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                guard.finish(|state| {
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                });
                CheckRpcResponse::Skip { next_check_at_ms }
            }
        };

        write_json(input, &scope, &response).await;
    }
}

struct ForwarderState {
    tasks: JoinSet<(PublishKey, u64, bool)>,
    in_flight: HashSet<PublishKey>,
    pending: HashMap<PublishKey, MitmSubscriptionUsageObservation>,
    cooldown_until: HashMap<PublishKey, Instant>,
    last_published_at_ms: HashMap<PublishKey, u64>,
}

impl ForwarderState {
    fn new() -> Self {
        Self {
            tasks: JoinSet::new(),
            in_flight: HashSet::new(),
            pending: HashMap::new(),
            cooldown_until: HashMap::new(),
            last_published_at_ms: HashMap::new(),
        }
    }

    fn enqueue(&mut self, obs: MitmSubscriptionUsageObservation) {
        let key = (obs.run_id, obs.account_id, obs.http_status);
        if self
            .last_published_at_ms
            .get(&key)
            .is_some_and(|published| obs.observed_at_ms <= *published)
        {
            return;
        }
        if let Some(existing) = self.pending.get_mut(&key) {
            if obs.observed_at_ms >= existing.observed_at_ms {
                *existing = obs;
            }
            return;
        }
        if self.pending.len() >= MAX_TRACKED_KEYS
            && let Some(oldest_key) = self
                .pending
                .iter()
                .min_by_key(|(_, entry)| entry.observed_at_ms)
                .map(|(k, _)| *k)
        {
            self.pending.remove(&oldest_key);
        }
        self.pending.insert(key, obs);
    }

    fn record_completion(
        &mut self,
        key: PublishKey,
        observed_at_ms: u64,
        succeeded: bool,
        cooldown: Duration,
    ) {
        self.in_flight.remove(&key);
        let now = Instant::now();
        if self.cooldown_until.len() >= MAX_TRACKED_KEYS {
            self.cooldown_until.retain(|_, until| *until > now);
            if self.cooldown_until.len() >= MAX_TRACKED_KEYS {
                self.cooldown_until.clear();
            }
        }
        self.cooldown_until.insert(key, now + cooldown);
        if succeeded {
            if self.last_published_at_ms.len() >= MAX_TRACKED_KEYS {
                self.last_published_at_ms.clear();
            }
            self.last_published_at_ms
                .entry(key)
                .and_modify(|prev| *prev = (*prev).max(observed_at_ms))
                .or_insert(observed_at_ms);
            if self
                .pending
                .get(&key)
                .is_some_and(|obs| obs.observed_at_ms <= observed_at_ms)
            {
                self.pending.remove(&key);
            }
        }
    }

    fn dispatch_ready(
        &mut self,
        api: &SubscriptionUsageHandle,
        eligible_runs: &EligibleRuns,
    ) -> Option<Instant> {
        let now = Instant::now();
        let mut ready_keys = Vec::new();
        let mut stale_keys = Vec::new();
        let mut next_wakeup: Option<Instant> = None;

        for (&key, obs) in &self.pending {
            let Some(run_ended) = eligible_runs.eligibility(obs.run_id, obs.account_id, now) else {
                stale_keys.push(key);
                continue;
            };
            if self.in_flight.contains(&key) {
                continue;
            }
            let ready_at = if run_ended {
                now
            } else {
                self.cooldown_until.get(&key).copied().unwrap_or(now)
            };
            if ready_at <= now {
                ready_keys.push((obs.observed_at_ms, key));
            } else {
                next_wakeup = Some(match next_wakeup {
                    Some(earliest) => earliest.min(ready_at),
                    None => ready_at,
                });
            }
        }

        for key in stale_keys {
            self.pending.remove(&key);
        }

        ready_keys.sort_unstable_by_key(|(observed_at_ms, _)| *observed_at_ms);
        for (_, key) in ready_keys {
            if self.tasks.len() >= MAX_CONCURRENT_PUBLISHES {
                break;
            }
            let Some(obs) = self.pending.remove(&key) else {
                continue;
            };
            self.in_flight.insert(key);
            let api = api.clone();
            self.tasks.spawn(async move {
                let request = PublishSubscriptionUsageRequest {
                    account_id: obs.account_id,
                    observed_at_ms: obs.observed_at_ms,
                    http_status: obs.http_status,
                    body: obs.body,
                };
                match api.publish(obs.run_id, &request).await {
                    Ok(_) => (key, obs.observed_at_ms, true),
                    Err(error) => {
                        tracing::warn!(
                            run_id = %obs.run_id,
                            account_id = %obs.account_id,
                            http_status = obs.http_status,
                            %error,
                            "failed to publish MITM subscription usage observation"
                        );
                        (key, obs.observed_at_ms, false)
                    }
                }
            });
        }

        if self.tasks.len() >= MAX_CONCURRENT_PUBLISHES {
            None
        } else {
            next_wakeup
        }
    }
}

async fn run_observation_forwarder(
    mut rx: mpsc::Receiver<MitmSubscriptionUsageObservation>,
    api: SubscriptionUsageHandle,
    eligible_runs: Arc<EligibleRuns>,
    cancel: CancellationToken,
    cooldown: Duration,
) {
    let mut state = ForwarderState::new();
    let mut rx_closed = false;

    loop {
        let next_wakeup = state.dispatch_ready(&api, &eligible_runs);
        if rx_closed && state.pending.is_empty() && state.tasks.is_empty() {
            break;
        }

        let sleep_wakeup = async {
            if let Some(deadline) = next_wakeup {
                tokio::time::sleep_until(deadline).await;
            } else {
                std::future::pending::<()>().await;
            }
        };

        tokio::select! {
            biased;
            () = cancel.cancelled() => break,
            Some(joined) = state.tasks.join_next(), if !state.tasks.is_empty() => {
                if let Ok((key, observed_at_ms, succeeded)) = joined {
                    state.record_completion(key, observed_at_ms, succeeded, cooldown);
                }
            }
            () = eligible_runs.notified(), if !state.pending.is_empty() => {}
            () = sleep_wakeup => {}
            maybe_obs = rx.recv(), if !rx_closed => {
                match maybe_obs {
                    Some(obs) => {
                        if eligible_runs
                            .eligibility(obs.run_id, obs.account_id, Instant::now())
                            .is_some()
                        {
                            state.enqueue(obs);
                        }
                    }
                    None => {
                        rx_closed = true;
                    }
                }
            }
        }
    }

    if cancel.is_cancelled() {
        state.tasks.abort_all();
    }
    while state.tasks.join_next().await.is_some() {}
}

async fn write_json<T: Serialize>(
    input: Box<dyn sandbox::GuestRpcStream>,
    scope: &guest_rpc::Scope,
    value: &T,
) {
    let Ok(data) = serde_json::value::to_raw_value(value) else {
        scope.error(input, ErrorCode::Protocol).await;
        return;
    };
    let mut writer = ResponseWriter::new(input);
    let _ = scope.wait(writer.send(&Response::Result { data })).await;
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
    use std::collections::HashMap;
    use std::pin::Pin;
    use std::task::{Context, Poll};

    use httpmock::prelude::{GET, MockServer, POST};
    use runner_provider::http::{HttpClient, HttpClientConfig};
    use runner_provider::{ApiClient, SubscriptionUsageHandle};
    use runner_rpc_proto::{Request as RpcRequest, ResponseReader};
    use runner_types::subscription_usage::{
        ObservedSubscriptionUsageBody, ObservedSubscriptionUsageCredits,
        ObservedSubscriptionUsageWindow,
    };
    use runner_types::types::{ExecutionContext, SubscriptionUsageIdentity};
    use sandbox::GuestRpcStream;
    use tokio::io::{AsyncRead, AsyncWrite, DuplexStream, ReadBuf};
    use tokio::sync::Semaphore;
    use tokio_util::sync::CancellationToken;

    use super::*;

    struct TestStream(DuplexStream);
    impl GuestRpcStream for TestStream {}
    impl AsyncRead for TestStream {
        fn poll_read(
            self: Pin<&mut Self>,
            cx: &mut Context<'_>,
            buf: &mut ReadBuf<'_>,
        ) -> Poll<std::io::Result<()>> {
            Pin::new(&mut self.get_mut().0).poll_read(cx, buf)
        }
    }
    impl AsyncWrite for TestStream {
        fn poll_write(
            self: Pin<&mut Self>,
            cx: &mut Context<'_>,
            bytes: &[u8],
        ) -> Poll<std::io::Result<usize>> {
            Pin::new(&mut self.get_mut().0).poll_write(cx, bytes)
        }
        fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
            Pin::new(&mut self.get_mut().0).poll_flush(cx)
        }
        fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
            Pin::new(&mut self.get_mut().0).poll_shutdown(cx)
        }
    }

    fn eligible_context(run_id: RunId, account_id: Uuid) -> ExecutionContext {
        let mut ctx = runner_types::test_fixtures::execution_context_for_test(run_id);
        ctx.cli_agent_type = "codex".to_string();
        ctx.feature_flags = Some(HashMap::from([(FEATURE_FLAG_KEY.to_string(), true)]));
        ctx.subscription_usage_identity = Some(SubscriptionUsageIdentity {
            user_id: "user-1".to_string(),
            org_id: "org-1".to_string(),
            provider_type: Some(CODEX_PROVIDER_TYPE.to_string()),
            account_id: Some(account_id.to_string()),
        });
        ctx.secret_connector_metadata_map = Some(HashMap::from([
            (
                "CHATGPT_ACCESS_TOKEN".to_string(),
                SecretConnectorMetadata {
                    source_type: MODEL_PROVIDER_SOURCE_TYPE.to_string(),
                    source_user_id: Some("user-1".to_string()),
                    source_id: Some(account_id.to_string()),
                    metadata_key: Some(CODEX_PROVIDER_TYPE.to_string()),
                },
            ),
            (
                "CHATGPT_ACCOUNT_ID".to_string(),
                SecretConnectorMetadata {
                    source_type: MODEL_PROVIDER_SOURCE_TYPE.to_string(),
                    source_user_id: Some("user-1".to_string()),
                    source_id: Some(account_id.to_string()),
                    metadata_key: Some(CODEX_PROVIDER_TYPE.to_string()),
                },
            ),
        ]));
        ctx
    }

    fn test_api_handle(server: &MockServer) -> SubscriptionUsageHandle {
        let http = HttpClient::new(HttpClientConfig {
            api_url: server.base_url(),
            vercel_bypass: None,
            client_session_id: "test-session".to_string(),
            runner_version: "0.0.0-test",
        })
        .unwrap();
        SubscriptionUsageHandle::new(ApiClient::new(http, "vm0_official_test".to_string()))
    }

    fn sample_200_observation(
        run_id: RunId,
        account_id: Uuid,
        observed_at_ms: u64,
        used_percent: f64,
    ) -> MitmSubscriptionUsageObservation {
        MitmSubscriptionUsageObservation {
            run_id,
            account_id,
            observed_at_ms,
            http_status: 200,
            body: Some(ObservedSubscriptionUsageBody {
                plan_type: Some("pro".to_string()),
                primary_window: Some(ObservedSubscriptionUsageWindow {
                    used_percent: Some(used_percent),
                    limit_window_seconds: Some(18_000),
                    reset_at_epoch_seconds: None,
                    reset_after_seconds: None,
                }),
                secondary_window: None,
                credits: Some(ObservedSubscriptionUsageCredits {
                    unlimited: false,
                    balance: Some(10.0),
                }),
                reset_credits_available_count: Some(1),
            }),
        }
    }

    async fn call_rpc(run: &Arc<Run>, method: &str, params: serde_json::Value) -> Response {
        let (host_stream, client_stream) = tokio::io::duplex(64 * 1024);
        let permits = Arc::new(Semaphore::new(1));
        let permit = Arc::new(permits.acquire_owned().await.unwrap());
        let raw_params = serde_json::value::to_raw_value(&params).unwrap();
        let req = guest_rpc::Request {
            input: Box::new(TestStream(host_stream)),
            lease: permit,
            run: run.run_id,
            started: Instant::now(),
            deadline: Instant::now() + Duration::from_secs(30),
            cancelled: CancellationToken::new(),
            sandbox_cancelled: CancellationToken::new(),
            request: RpcRequest {
                version: runner_rpc_proto::VERSION,
                method: method.to_string(),
                params: raw_params,
                remaining_ms: Some(15_000),
            },
        };
        let run_clone = Arc::clone(run);
        let handle = tokio::spawn(async move {
            run_clone.dispatch(req).await;
        });
        let mut reader = ResponseReader::new(client_stream);
        let response = reader.next().await.unwrap().unwrap();
        handle.await.unwrap();
        response
    }

    fn result_json(response: Response) -> serde_json::Value {
        let Response::Result { data } = response else {
            panic!("expected RPC result, got {response:?}");
        };
        serde_json::from_str(data.get()).unwrap()
    }

    #[tokio::test]
    async fn for_context_enforces_flag_codex_identity_and_unambiguous_bindings() {
        let server = MockServer::start_async().await;
        let runtime = Runtime::new(test_api_handle(&server));
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();

        assert!(
            runtime
                .for_context(&eligible_context(run_id, account_id))
                .is_some()
        );

        let mut flag_off = eligible_context(run_id, account_id);
        flag_off.feature_flags = Some(HashMap::from([(FEATURE_FLAG_KEY.to_string(), false)]));
        assert!(runtime.for_context(&flag_off).is_none());

        let mut wrong_agent = eligible_context(run_id, account_id);
        wrong_agent.cli_agent_type = "claude".to_string();
        assert!(runtime.for_context(&wrong_agent).is_none());

        let mut missing_alias = eligible_context(run_id, account_id);
        missing_alias
            .secret_connector_metadata_map
            .as_mut()
            .unwrap()
            .remove("CHATGPT_ACCOUNT_ID");
        assert!(runtime.for_context(&missing_alias).is_none());

        let mut ambiguous = eligible_context(run_id, account_id);
        ambiguous
            .secret_connector_metadata_map
            .as_mut()
            .unwrap()
            .insert(
                "OTHER_CODEX_SECRET".to_string(),
                SecretConnectorMetadata {
                    source_type: MODEL_PROVIDER_SOURCE_TYPE.to_string(),
                    source_user_id: Some("user-1".to_string()),
                    source_id: Some(Uuid::new_v4().to_string()),
                    metadata_key: Some(CODEX_PROVIDER_TYPE.to_string()),
                },
            );
        assert!(runtime.for_context(&ambiguous).is_none());
    }

    #[tokio::test]
    async fn check_enforces_host_cooldown_and_terminal_stop_without_extra_api_calls() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let status_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        let collect_mock = server
            .mock_async(|when, then| {
                when.method(GET).path(&status_path);
                then.status(200)
                    .json_body(serde_json::json!({ "action": "collect" }));
            })
            .await;

        let runtime = Runtime::new(test_api_handle(&server));
        let run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let first =
            result_json(call_rpc(&run, "subscription_usage.check", serde_json::json!({})).await);
        assert_eq!(first["action"], "collect");
        assert!(first["nextCheckAtMs"].as_u64().unwrap() > current_time_ms());

        // Immediate repeat is throttled locally by host cooldown without calling API.
        let second =
            result_json(call_rpc(&run, "subscription_usage.check", serde_json::json!({})).await);
        assert_eq!(second["action"], "skip");
        collect_mock.assert_calls_async(1).await;
        collect_mock.delete_async().await;

        // Once cooldown elapses, API `stop` latches permanently on host.
        run.state.lock().unwrap().next_check_at_ms = 0;
        let stop_mock = server
            .mock_async(|when, then| {
                when.method(GET).path(&status_path);
                then.status(200)
                    .json_body(serde_json::json!({ "action": "stop" }));
            })
            .await;
        assert_eq!(
            result_json(call_rpc(&run, "subscription_usage.check", serde_json::json!({})).await),
            serde_json::json!({ "action": "stop" })
        );
        assert_eq!(
            result_json(call_rpc(&run, "subscription_usage.check", serde_json::json!({})).await),
            serde_json::json!({ "action": "stop" })
        );
        stop_mock.assert_calls_async(1).await;
    }

    #[tokio::test]
    async fn check_defers_on_api_error_and_rejects_unknown_params() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let status_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        let error_mock = server
            .mock_async(|when, then| {
                when.method(GET).path(&status_path);
                then.status(500);
            })
            .await;

        let runtime = Runtime::new(test_api_handle(&server));
        let run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        assert!(matches!(
            call_rpc(
                &run,
                "subscription_usage.check",
                serde_json::json!({ "unexpected": true })
            )
            .await,
            Response::Error {
                code: ErrorCode::InvalidRequest,
                ..
            }
        ));

        let deferred =
            result_json(call_rpc(&run, "subscription_usage.check", serde_json::json!({})).await);
        assert_eq!(deferred["action"], "skip");
        error_mock.assert_calls_async(1).await;
    }

    #[tokio::test]
    async fn observation_forwarder_filters_ineligible_runs_coalesces_newer_updates_and_publishes_401()
     {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let ineligible_run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let publish_path = format!("/api/runners/runs/{run_id}/subscription-usage");
        let ineligible_path = format!("/api/runners/runs/{ineligible_run_id}/subscription-usage");

        let first_ok_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_000_000_u64,
                        "httpStatus": 200,
                        "body": {
                            "planType": "pro",
                            "primaryWindow": { "usedPercent": 98.0, "limitWindowSeconds": 18000 },
                            "credits": { "unlimited": false, "balance": 10.0 },
                            "resetCreditsAvailableCount": 1
                        }
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "published",
                    "nextCheckAtMs": 1_800_000_300_000_u64
                }));
            })
            .await;

        let latest_ok_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_002_000_u64,
                        "httpStatus": 200,
                        "body": {
                            "planType": "pro",
                            "primaryWindow": { "usedPercent": 100.0, "limitWindowSeconds": 18000 },
                            "credits": { "unlimited": false, "balance": 10.0 },
                            "resetCreditsAvailableCount": 1
                        }
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "published",
                    "nextCheckAtMs": 1_800_000_302_000_u64
                }));
            })
            .await;

        let auth_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_001_000_u64,
                        "httpStatus": 401
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "auth_rejected",
                    "nextCheckAtMs": 1_800_003_601_000_u64
                }));
            })
            .await;

        let ineligible_mock = server
            .mock_async(|when, then| {
                when.method(POST).path(&ineligible_path);
                then.status(200);
            })
            .await;

        let runtime = Runtime::new(test_api_handle(&server));
        let _active_run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let (tx, rx) = mpsc::channel(16);
        let cancel = CancellationToken::new();
        let task = runtime.spawn_observation_forwarder_with_cooldown(
            rx,
            cancel,
            Duration::from_millis(20),
        );

        // Ineligible run (flag off / unregistered) and mismatched account are dropped.
        tx.send(sample_200_observation(
            ineligible_run_id,
            account_id,
            1_800_000_000_000,
            50.0,
        ))
        .await
        .unwrap();
        tx.send(sample_200_observation(
            run_id,
            Uuid::new_v4(),
            1_800_000_000_000,
            50.0,
        ))
        .await
        .unwrap();

        // Send initial 98% observation, duplicate same-timestamp observation, intermediate 99%,
        // and final 100% exhaustion burst; duplicate & intermediate coalesce into the final 100%.
        let initial = sample_200_observation(run_id, account_id, 1_800_000_000_000, 98.0);
        tx.send(initial.clone()).await.unwrap();
        tokio::time::sleep(Duration::from_millis(5)).await;
        tx.send(initial).await.unwrap();
        tx.send(sample_200_observation(
            run_id,
            account_id,
            1_800_000_001_500,
            99.0,
        ))
        .await
        .unwrap();
        tx.send(sample_200_observation(
            run_id,
            account_id,
            1_800_000_002_000,
            100.0,
        ))
        .await
        .unwrap();
        // Distinct 401 status publishes independently without being overwritten by 200s.
        tx.send(MitmSubscriptionUsageObservation {
            run_id,
            account_id,
            observed_at_ms: 1_800_000_001_000,
            http_status: 401,
            body: None,
        })
        .await
        .unwrap();
        drop(tx);

        task.await.unwrap();
        first_ok_mock.assert_calls_async(1).await;
        latest_ok_mock.assert_calls_async(1).await;
        auth_mock.assert_calls_async(1).await;
        ineligible_mock.assert_calls_async(0).await;
    }

    #[tokio::test]
    async fn observation_forwarder_does_not_suppress_retry_after_transient_publish_error() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let publish_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        let failing_mock = server
            .mock_async(|when, then| {
                when.method(POST).path(&publish_path);
                then.status(503);
            })
            .await;

        let runtime = Runtime::new(test_api_handle(&server));
        let _active_run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let (tx, rx) = mpsc::channel(8);
        let cancel = CancellationToken::new();
        let task = runtime.spawn_observation_forwarder_with_cooldown(
            rx,
            cancel,
            Duration::from_millis(15),
        );

        let obs = sample_200_observation(run_id, account_id, 1_800_000_000_000, 75.0);
        tx.send(obs.clone()).await.unwrap();
        tokio::time::sleep(Duration::from_millis(10)).await;
        // Same timestamp arrives again after the first attempt fails; must retry once cooldown elapses.
        tx.send(obs).await.unwrap();
        drop(tx);

        task.await.unwrap();
        failing_mock.assert_calls_async(2).await;
    }

    #[tokio::test]
    async fn observation_forwarder_flushes_pending_observation_immediately_when_run_ends() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let publish_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        let first_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_000_000_u64,
                        "httpStatus": 200,
                        "body": {
                            "planType": "pro",
                            "primaryWindow": { "usedPercent": 98.0, "limitWindowSeconds": 18000 },
                            "credits": { "unlimited": false, "balance": 10.0 },
                            "resetCreditsAvailableCount": 1
                        }
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "published",
                    "nextCheckAtMs": 1_800_000_300_000_u64
                }));
            })
            .await;

        let final_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_001_000_u64,
                        "httpStatus": 200,
                        "body": {
                            "planType": "pro",
                            "primaryWindow": { "usedPercent": 100.0, "limitWindowSeconds": 18000 },
                            "credits": { "unlimited": false, "balance": 10.0 },
                            "resetCreditsAvailableCount": 1
                        }
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "published",
                    "nextCheckAtMs": 1_800_000_301_000_u64
                }));
            })
            .await;

        let runtime = Runtime::new(test_api_handle(&server));
        let active_run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let (tx, rx) = mpsc::channel(8);
        let cancel = CancellationToken::new();
        // Use a long cooldown so this test would time out unless dropping `active_run`
        // wakes the forwarder immediately.
        let task =
            runtime.spawn_observation_forwarder_with_cooldown(rx, cancel, Duration::from_secs(30));

        tx.send(sample_200_observation(
            run_id,
            account_id,
            1_800_000_000_000,
            98.0,
        ))
        .await
        .unwrap();
        // Wait for the initial publish to finish and arm the 30s cooldown.
        tokio::time::timeout(Duration::from_secs(2), async {
            while first_mock.calls_async().await < 1 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("initial observation should publish promptly");

        tx.send(sample_200_observation(
            run_id,
            account_id,
            1_800_000_001_000,
            100.0,
        ))
        .await
        .unwrap();
        // Yield briefly so the forwarder receives and parks the 100% observation on the 30s timer.
        tokio::time::sleep(Duration::from_millis(20)).await;
        assert_eq!(final_mock.calls_async().await, 0);

        drop(active_run);

        // Keep `tx` open (just like a live mitmdump pipe) to prove `drop(active_run)`
        // alone wakes the forwarder without waiting out the 30s cooldown.
        tokio::time::timeout(Duration::from_secs(2), async {
            while final_mock.calls_async().await < 1 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("dropping active_run should wake forwarder immediately instead of waiting 30s");

        drop(tx);
        task.await.unwrap();
        first_mock.assert_calls_async(1).await;
        final_mock.assert_calls_async(1).await;
    }
}
