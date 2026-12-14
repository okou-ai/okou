//! Host-owned coordination for running-sandbox Codex subscription usage reads.
//!
//! Guest agents inside eligible Codex OAuth Runs issue two narrow guest RPCs:
//! - `subscription_usage.claim` (`{}`)
//! - `subscription_usage.report` (`{ attemptId, outcome, guestResult? }`)
//!
//! The host Runner exclusively owns feature-flag and credential-binding
//! eligibility checks, host-enforced throttle intervals, MITM sequence
//! baselining and corroboration reads, opaque `attemptId -> readId` mapping,
//! Official-Runner API publication, and detached `2s`-bounded lease
//! cancellation on Run shutdown or drop.

use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use chrono::DateTime;
use guest_contracts::subscription_usage::{
    SubscriptionUsageCredits, SubscriptionUsageProvider, SubscriptionUsageResult,
    SubscriptionUsageSnapshot, SubscriptionUsageStatus, SubscriptionUsageWindow,
};
use runner_network::proxy::{
    CorroboratedUsageBody, CorroboratedUsageCredits, CorroboratedUsageWindow,
    MitmRunSubscriptionUsage, MitmSubscriptionUsageHandle, MitmSubscriptionUsageObservation,
    SubscriptionUsageObservations,
};
use runner_provider::{
    ClaimSubscriptionUsageRequest, ClaimSubscriptionUsageResponse, HostObservationCorroboratedBody,
    HostObservationCorroboratedCredits, HostObservationCorroboratedWindow, HostObservationPayload,
    PublishSubscriptionUsageOutcome, PublishSubscriptionUsageRequest, SubscriptionUsageHandle,
    SubscriptionUsageProviderType,
};
use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::{
    ids::RunId,
    types::{ExecutionContext, SecretConnectorMetadata},
};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::guest_rpc;

const FEATURE_FLAG_KEY: &str = "_sandboxSubscriptionUsage";
const CODEX_CLI_AGENT_TYPE: &str = "codex";
const CODEX_PROVIDER_TYPE: &str = "codex-oauth-token";
const MODEL_PROVIDER_SOURCE_TYPE: &str = "model-provider";
const REQUIRED_SECRET_ALIASES: [&str; 2] = ["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"];

const MIN_GUEST_TIMEOUT_MS: u64 = 1_000;
const MAX_GUEST_TIMEOUT_MS: u64 = 20_000;
const IN_FLIGHT_RETRY_MS: u64 = 5_000;
const ERROR_RETRY_MS: u64 = 30_000;
const TERMINAL_RESERVE: Duration = Duration::from_secs(1);

const FIVE_HOUR_SECONDS: u64 = 18_000;
const WEEK_SECONDS: u64 = 604_800;
const USED_PERCENT_TOLERANCE: f64 = 0.5;
const ABSOLUTE_RESET_TOLERANCE_MS: i64 = 2_000;
const RELATIVE_RESET_TOLERANCE_MS: i64 = 30_000;
const CREDIT_BALANCE_TOLERANCE: f64 = 1e-6;
const MAX_RFC3339_EPOCH_SECONDS: u64 = 253_402_300_799;

#[derive(Clone)]
pub struct Runtime {
    api: SubscriptionUsageHandle,
    mitm: MitmSubscriptionUsageHandle,
}

impl Runtime {
    pub fn new(api: SubscriptionUsageHandle, mitm: MitmSubscriptionUsageHandle) -> Self {
        Self { api, mitm }
    }

    /// Return a Run-bound coordinator only when local execution context proves
    /// the Run is an eligible Codex OAuth Run with `_sandboxSubscriptionUsage`
    /// enabled and unambiguous `CHATGPT_ACCESS_TOKEN` + `CHATGPT_ACCOUNT_ID`
    /// bindings for the exact `subscriptionUsageIdentity` account and user.
    pub(crate) fn for_context(&self, context: &ExecutionContext) -> Option<Arc<Run>> {
        let account_id = resolve_eligible_codex_account_id(context)?;
        Some(Arc::new(Run {
            run_id: context.run_id,
            account_id,
            api: self.api.clone(),
            mitm: self.mitm.for_run(context.run_id),
            state: Mutex::new(RunState::default()),
        }))
    }
}

fn resolve_eligible_codex_account_id(context: &ExecutionContext) -> Option<Uuid> {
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
    claim_in_flight: bool,
    active_attempt: Option<ActiveAttempt>,
}

struct ActiveAttempt {
    attempt_id: Uuid,
    read_id: Uuid,
    baseline_seq: u64,
    expires_at_ms: u64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct EmptyParams {}

#[derive(Serialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum ClaimRpcResponse {
    #[serde(rename_all = "camelCase")]
    Collect {
        attempt_id: Uuid,
        exclude_reset_credit_details: bool,
        timeout_ms: u64,
    },
    #[serde(rename_all = "camelCase")]
    Skip {
        reason: String,
        next_check_at_ms: u64,
    },
    Stop {
        reason: String,
    },
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ReportRpcParams {
    attempt_id: Uuid,
    outcome: PublishSubscriptionUsageOutcome,
    #[serde(default)]
    guest_result: Option<SubscriptionUsageResult>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ReportRpcResponse {
    published: bool,
    reason: String,
    next_check_at_ms: u64,
}

struct ClaimInFlightGuard<'a> {
    state: &'a Mutex<RunState>,
    armed: bool,
}

impl<'a> ClaimInFlightGuard<'a> {
    fn new(state: &'a Mutex<RunState>) -> Self {
        Self { state, armed: true }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for ClaimInFlightGuard<'_> {
    fn drop(&mut self) {
        if self.armed {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            state.claim_in_flight = false;
        }
    }
}

pub(crate) struct Run {
    run_id: RunId,
    account_id: Uuid,
    api: SubscriptionUsageHandle,
    mitm: MitmRunSubscriptionUsage,
    state: Mutex<RunState>,
}

impl Run {
    /// Mark this Run stopped and release any unreported claimed read via a
    /// detached 2s-bounded cancellation call. Never blocks shutdown.
    pub(crate) fn close(&self) {
        let active_read_id = {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            state.stopped = true;
            state.active_attempt.take().map(|attempt| attempt.read_id)
        };
        if let Some(read_id) = active_read_id {
            spawn_detached_cancel(self.api.clone(), self.run_id, self.account_id, read_id);
        }
    }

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

        match request.method.as_str() {
            "subscription_usage.claim" => {
                if serde_json::from_str::<EmptyParams>(request.params.get()).is_err() {
                    scope.error(input, ErrorCode::InvalidRequest).await;
                    return;
                }
                self.handle_claim(input, scope).await;
            }
            "subscription_usage.report" => {
                let Ok(params) = serde_json::from_str::<ReportRpcParams>(request.params.get())
                else {
                    scope.error(input, ErrorCode::InvalidRequest).await;
                    return;
                };
                self.handle_report(input, scope, params).await;
            }
            _ => {
                scope.error(input, ErrorCode::UnknownMethod).await;
            }
        }
    }

    async fn handle_claim(&self, input: Box<dyn sandbox::GuestRpcStream>, scope: guest_rpc::Scope) {
        let now_ms = current_time_ms();
        let immediate_response = {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            if state.stopped {
                Some(ClaimRpcResponse::Stop {
                    reason: "stopped".to_string(),
                })
            } else {
                if state
                    .active_attempt
                    .as_ref()
                    .is_some_and(|attempt| now_ms >= attempt.expires_at_ms)
                {
                    state.active_attempt = None;
                }
                if state.claim_in_flight || state.active_attempt.is_some() {
                    Some(ClaimRpcResponse::Skip {
                        reason: "in_flight".to_string(),
                        next_check_at_ms: state
                            .next_check_at_ms
                            .max(now_ms.saturating_add(IN_FLIGHT_RETRY_MS)),
                    })
                } else if now_ms < state.next_check_at_ms {
                    Some(ClaimRpcResponse::Skip {
                        reason: "throttled".to_string(),
                        next_check_at_ms: state.next_check_at_ms,
                    })
                } else {
                    state.claim_in_flight = true;
                    None
                }
            }
        };

        if let Some(response) = immediate_response {
            send_result(input, &scope, &response).await;
            return;
        }

        let mut claim_guard = ClaimInFlightGuard::new(&self.state);
        let work_scope = guest_rpc::Scope {
            cancelled: scope.cancelled.clone(),
            sandbox_cancelled: scope.sandbox_cancelled.clone(),
            deadline: scope.deadline - TERMINAL_RESERVE,
        };

        let baseline_seq = match work_scope.wait(self.mitm.observations(0)).await {
            Some(Ok(SubscriptionUsageObservations::Available { latest_seq, .. })) => latest_seq,
            Some(Ok(SubscriptionUsageObservations::Unavailable { .. })) => {
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                {
                    let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                    state.claim_in_flight = false;
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                    claim_guard.disarm();
                }
                send_result(
                    input,
                    &scope,
                    &ClaimRpcResponse::Skip {
                        reason: "mitm_unavailable".to_string(),
                        next_check_at_ms,
                    },
                )
                .await;
                return;
            }
            Some(Err(error)) => {
                tracing::warn!(
                    run_id = %self.run_id,
                    %error,
                    "MITM subscription usage baseline read unavailable; deferring claim"
                );
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                {
                    let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                    state.claim_in_flight = false;
                    state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                    claim_guard.disarm();
                }
                send_result(
                    input,
                    &scope,
                    &ClaimRpcResponse::Skip {
                        reason: "mitm_unavailable".to_string(),
                        next_check_at_ms,
                    },
                )
                .await;
                return;
            }
            None => return,
        };

        let claim_request = ClaimSubscriptionUsageRequest {
            provider_type: SubscriptionUsageProviderType::CodexOauthToken,
            account_id: self.account_id,
        };
        let Some(claim_result) = work_scope
            .wait(self.api.claim(self.run_id, &claim_request))
            .await
        else {
            return;
        };

        let mut installed_attempt_id: Option<Uuid> = None;
        let response = match claim_result {
            Ok(ClaimSubscriptionUsageResponse::Collect {
                read_id,
                provider_type: _,
                exclude_reset_credit_details,
                timeout_ms,
                expires_at_ms,
            }) => {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.claim_in_flight = false;
                claim_guard.disarm();
                if state.stopped {
                    drop(state);
                    spawn_detached_cancel(self.api.clone(), self.run_id, self.account_id, read_id);
                    ClaimRpcResponse::Stop {
                        reason: "stopped".to_string(),
                    }
                } else {
                    let attempt_id = Uuid::new_v4();
                    state.active_attempt = Some(ActiveAttempt {
                        attempt_id,
                        read_id,
                        baseline_seq,
                        expires_at_ms,
                    });
                    installed_attempt_id = Some(attempt_id);
                    ClaimRpcResponse::Collect {
                        attempt_id,
                        exclude_reset_credit_details,
                        timeout_ms: timeout_ms.clamp(MIN_GUEST_TIMEOUT_MS, MAX_GUEST_TIMEOUT_MS),
                    }
                }
            }
            Ok(ClaimSubscriptionUsageResponse::Skip {
                reason,
                next_check_at_ms,
            }) => {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.claim_in_flight = false;
                state.next_check_at_ms = next_check_at_ms;
                claim_guard.disarm();
                ClaimRpcResponse::Skip {
                    reason,
                    next_check_at_ms,
                }
            }
            Ok(ClaimSubscriptionUsageResponse::Stop { reason }) => {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.claim_in_flight = false;
                state.stopped = true;
                claim_guard.disarm();
                ClaimRpcResponse::Stop { reason }
            }
            Err(error) => {
                tracing::warn!(
                    run_id = %self.run_id,
                    %error,
                    "subscription usage claim request failed"
                );
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.claim_in_flight = false;
                state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                claim_guard.disarm();
                ClaimRpcResponse::Skip {
                    reason: "claim_error".to_string(),
                    next_check_at_ms,
                }
            }
        };

        let delivered = send_result(input, &scope, &response).await;
        if !delivered && let Some(attempt_id) = installed_attempt_id {
            let orphaned_read_id = {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                if state
                    .active_attempt
                    .as_ref()
                    .is_some_and(|attempt| attempt.attempt_id == attempt_id)
                {
                    state.active_attempt.take().map(|attempt| attempt.read_id)
                } else {
                    None
                }
            };
            if let Some(read_id) = orphaned_read_id {
                spawn_detached_cancel(self.api.clone(), self.run_id, self.account_id, read_id);
            }
        }
    }

    async fn handle_report(
        &self,
        input: Box<dyn sandbox::GuestRpcStream>,
        scope: guest_rpc::Scope,
        params: ReportRpcParams,
    ) {
        let active = {
            let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
            if state
                .active_attempt
                .as_ref()
                .is_some_and(|attempt| attempt.attempt_id == params.attempt_id)
            {
                state.active_attempt.take()
            } else {
                None
            }
        };
        let Some(active) = active else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };

        let work_scope = guest_rpc::Scope {
            cancelled: scope.cancelled.clone(),
            sandbox_cancelled: scope.sandbox_cancelled.clone(),
            deadline: scope.deadline - TERMINAL_RESERVE,
        };

        let (guest_result, host_observation) =
            if params.outcome == PublishSubscriptionUsageOutcome::Cancelled {
                (None, None)
            } else {
                let observation = match work_scope
                    .wait(self.mitm.observations(active.baseline_seq))
                    .await
                {
                    Some(Ok(SubscriptionUsageObservations::Available { observations, .. })) => {
                        select_host_observation(
                            params.outcome,
                            params.guest_result.as_ref(),
                            observations,
                        )
                        .map(to_host_observation_payload)
                    }
                    Some(Ok(SubscriptionUsageObservations::Unavailable { .. })) => None,
                    Some(Err(error)) => {
                        tracing::warn!(
                            run_id = %self.run_id,
                            %error,
                            "MITM subscription usage corroboration read failed"
                        );
                        None
                    }
                    None => {
                        spawn_detached_cancel(
                            self.api.clone(),
                            self.run_id,
                            self.account_id,
                            active.read_id,
                        );
                        return;
                    }
                };
                (params.guest_result, observation)
            };

        let publish_request = PublishSubscriptionUsageRequest {
            read_id: active.read_id,
            provider_type: SubscriptionUsageProviderType::CodexOauthToken,
            account_id: self.account_id,
            outcome: params.outcome,
            guest_result,
            host_observation,
        };

        let Some(publish_result) = work_scope
            .wait(self.api.publish(self.run_id, &publish_request))
            .await
        else {
            spawn_detached_cancel(
                self.api.clone(),
                self.run_id,
                self.account_id,
                active.read_id,
            );
            return;
        };

        let response = match publish_result {
            Ok(resp) => {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.next_check_at_ms = resp.next_check_at_ms;
                ReportRpcResponse {
                    published: resp.published,
                    reason: resp.reason,
                    next_check_at_ms: resp.next_check_at_ms,
                }
            }
            Err(error) => {
                tracing::warn!(
                    run_id = %self.run_id,
                    %error,
                    "subscription usage publish request failed"
                );
                let next_check_at_ms = current_time_ms().saturating_add(ERROR_RETRY_MS);
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                state.next_check_at_ms = state.next_check_at_ms.max(next_check_at_ms);
                ReportRpcResponse {
                    published: false,
                    reason: "publish_error".to_string(),
                    next_check_at_ms,
                }
            }
        };

        send_result(input, &scope, &response).await;
    }
}

impl Drop for Run {
    fn drop(&mut self) {
        self.close();
    }
}

fn spawn_detached_cancel(
    api: SubscriptionUsageHandle,
    run_id: RunId,
    account_id: Uuid,
    read_id: Uuid,
) {
    let Ok(handle) = tokio::runtime::Handle::try_current() else {
        return;
    };
    handle.spawn(async move {
        let request = PublishSubscriptionUsageRequest {
            read_id,
            provider_type: SubscriptionUsageProviderType::CodexOauthToken,
            account_id,
            outcome: PublishSubscriptionUsageOutcome::Cancelled,
            guest_result: None,
            host_observation: None,
        };
        if let Err(error) = api.cancel(run_id, &request).await {
            tracing::warn!(
                %run_id,
                %read_id,
                %error,
                "detached subscription usage lease cancellation failed"
            );
        }
    });
}

#[derive(Clone, Copy)]
struct CorroboratedSlotWindow {
    used_percent: Option<f64>,
    window_seconds: Option<u64>,
    reset_at_ms: Option<i64>,
    reset_at_is_relative: bool,
}

/// Select the single MITM observation after `baseline_seq` that corresponds to
/// this probe attempt.
///
/// Main `codex` runs concurrently in the same sandbox and also calls
/// `GET /backend-api/wham/usage`, so `observations` may contain both the probe's
/// response and concurrent main-session responses. Every entry in `observations`
/// has already passed host MITM firewall/account verification for this Run after
/// `baseline_seq`:
/// - For `Collected` with an `Ok` Codex snapshot, scan newest-to-oldest for a
///   verified HTTP 200 observation that corroborates the snapshot, stopping if a
///   newer HTTP 401 was observed (so revocation is never masked by an older 200).
/// - If any verified HTTP 200 was observed without matching, never downgrade to
///   an unverified HTTP 200 (preserving API `forged_mismatch` enforcement).
/// - For `Failed` (or non-Ok results), surface the newest HTTP 401 when no newer
///   HTTP 200 succeeded after it, even if a trailing concurrent 429/5xx arrived.
fn select_host_observation(
    outcome: PublishSubscriptionUsageOutcome,
    guest_result: Option<&SubscriptionUsageResult>,
    mut observations: Vec<MitmSubscriptionUsageObservation>,
) -> Option<MitmSubscriptionUsageObservation> {
    if observations.is_empty() {
        return None;
    }

    let guest_snapshot = (outcome == PublishSubscriptionUsageOutcome::Collected)
        .then_some(guest_result)
        .flatten()
        .filter(|result| {
            result.provider == SubscriptionUsageProvider::Codex
                && result.status == SubscriptionUsageStatus::Ok
                && result.failure.is_none()
        })
        .and_then(|result| result.snapshot.as_ref());

    if let Some(snapshot) = guest_snapshot {
        let mut newest_401: Option<usize> = None;
        let mut newest_verified_200: Option<usize> = None;
        let mut newest_unverified_200: Option<usize> = None;

        for (index, observation) in observations.iter().enumerate().rev() {
            if observation.http_status == 401 {
                if newest_401.is_none() {
                    newest_401 = Some(index);
                }
            } else if observation.http_status == 200 && observation.body_verified {
                if newest_verified_200.is_none() {
                    newest_verified_200 = Some(index);
                }
                if newest_401.is_none() && observation_corroborates_snapshot(snapshot, observation)
                {
                    return Some(observations.swap_remove(index));
                }
            } else if observation.http_status == 200 && newest_unverified_200.is_none() {
                newest_unverified_200 = Some(index);
            }
        }

        if let Some(idx_401) = newest_401
            && newest_verified_200.is_none_or(|idx_v| idx_401 > idx_v)
            && newest_unverified_200.is_none_or(|idx_u| idx_401 > idx_u)
        {
            return Some(observations.swap_remove(idx_401));
        }
        if let Some(idx_v) = newest_verified_200 {
            return Some(observations.swap_remove(idx_v));
        }
        if let Some(idx_u) = newest_unverified_200 {
            return Some(observations.swap_remove(idx_u));
        }
        return observations.pop();
    }

    for (index, observation) in observations.iter().enumerate().rev() {
        if observation.http_status == 200 {
            break;
        }
        if observation.http_status == 401 {
            return Some(observations.swap_remove(index));
        }
    }
    observations.pop()
}

fn observation_corroborates_snapshot(
    snapshot: &SubscriptionUsageSnapshot,
    observation: &MitmSubscriptionUsageObservation,
) -> bool {
    let Some(host_body) = &observation.body else {
        return false;
    };
    let Ok(observed_at_ms) = i64::try_from(observation.observed_at_ms) else {
        return false;
    };
    let primary = host_body
        .primary_window
        .as_ref()
        .and_then(|window| normalize_corroborated_window(window, observed_at_ms));
    let secondary = host_body
        .secondary_window
        .as_ref()
        .and_then(|window| normalize_corroborated_window(window, observed_at_ms));
    let host_five_hour = select_corroborated_slot(
        FIVE_HOUR_SECONDS,
        primary,
        primary,
        secondary,
        observed_at_ms,
    );
    let host_weekly =
        select_corroborated_slot(WEEK_SECONDS, secondary, primary, secondary, observed_at_ms);

    let guest_five_hour = snapshot
        .usage
        .as_ref()
        .and_then(|usage| usage.five_hour.as_ref());
    let guest_weekly = snapshot
        .usage
        .as_ref()
        .and_then(|usage| usage.weekly.as_ref());

    windows_corroborate(guest_five_hour, host_five_hour, observed_at_ms)
        && windows_corroborate(guest_weekly, host_weekly, observed_at_ms)
        && plan_type_corroborates(
            normalize_plan_type(host_body.plan_type.as_deref()),
            normalize_plan_type(snapshot.plan_type.as_deref()),
        )
        && credits_corroborate(host_body.credits.as_ref(), snapshot.credits.as_ref())
        && reset_credits_corroborate(
            host_body.reset_credits_available_count,
            snapshot
                .reset_credits
                .as_ref()
                .and_then(|credits| credits.available_count),
        )
}

fn normalize_corroborated_window(
    raw: &CorroboratedUsageWindow,
    observed_at_ms: i64,
) -> Option<CorroboratedSlotWindow> {
    let used_percent = raw
        .used_percent
        .filter(|value| value.is_finite())
        .map(|value| value.clamp(0.0, 100.0));
    let (reset_at_ms, reset_at_is_relative) = if let Some(epoch_seconds) =
        raw.reset_at_epoch_seconds
        && epoch_seconds <= MAX_RFC3339_EPOCH_SECONDS
    {
        (i64::try_from(epoch_seconds).ok()?.checked_mul(1000), false)
    } else if let Some(reset_after) = raw.reset_after_seconds {
        let delta_ms = i64::try_from(reset_after).ok()?.checked_mul(1000)?;
        (observed_at_ms.checked_add(delta_ms), true)
    } else {
        (None, false)
    };
    if used_percent.is_none() && reset_at_ms.is_none() {
        return None;
    }
    let window_seconds = raw.limit_window_seconds.filter(|seconds| *seconds > 0);
    Some(CorroboratedSlotWindow {
        used_percent,
        window_seconds,
        reset_at_ms,
        reset_at_is_relative,
    })
}

fn window_duration_matches_slot(window_seconds: Option<u64>, target_seconds: u64) -> bool {
    let Some(seconds) = window_seconds else {
        return false;
    };
    seconds == target_seconds || (seconds % 60 != 0 && (seconds / 60) * 60 == target_seconds)
}

fn select_corroborated_slot(
    target_seconds: u64,
    positional: Option<CorroboratedSlotWindow>,
    primary: Option<CorroboratedSlotWindow>,
    secondary: Option<CorroboratedSlotWindow>,
    observed_at_ms: i64,
) -> Option<CorroboratedSlotWindow> {
    let mut candidates = Vec::with_capacity(2);
    for candidate in [primary, secondary].into_iter().flatten() {
        if window_duration_matches_slot(candidate.window_seconds, target_seconds) {
            candidates.push(candidate);
        }
    }
    if candidates.is_empty()
        && let Some(positional) = positional
        && !window_duration_matches_slot(positional.window_seconds, FIVE_HOUR_SECONDS)
        && !window_duration_matches_slot(positional.window_seconds, WEEK_SECONDS)
    {
        candidates.push(positional);
    }
    if candidates.is_empty() {
        return None;
    }
    let is_live = |candidate: &CorroboratedSlotWindow| {
        candidate
            .reset_at_ms
            .is_none_or(|reset_ms| reset_ms > observed_at_ms)
    };
    let has_percent = |candidate: &CorroboratedSlotWindow| candidate.used_percent.is_some();

    candidates
        .iter()
        .copied()
        .find(|candidate| is_live(candidate) && has_percent(candidate))
        .or_else(|| candidates.iter().copied().find(is_live))
        .or_else(|| candidates.iter().copied().find(has_percent))
        .or_else(|| candidates.first().copied())
}

fn windows_corroborate(
    guest: Option<&SubscriptionUsageWindow>,
    host: Option<CorroboratedSlotWindow>,
    observed_at_ms: i64,
) -> bool {
    let Some(guest) = guest else {
        let host_has_live_measured = host.is_some_and(|window| {
            window.used_percent.is_some()
                && window
                    .reset_at_ms
                    .is_none_or(|reset_ms| reset_ms > observed_at_ms)
        });
        return !host_has_live_measured;
    };
    let Some(host) = host else {
        return false;
    };
    let guest_seconds = match guest.window_seconds {
        None => None,
        Some(seconds) => match u64::try_from(seconds) {
            Ok(seconds) => Some(seconds),
            Err(_) => return false,
        },
    };
    let guest_reset_ms = match guest.reset_at.as_deref() {
        None => None,
        Some(raw) => match DateTime::parse_from_rfc3339(raw) {
            Ok(parsed) => Some(parsed.timestamp_millis()),
            Err(_) => return false,
        },
    };
    used_percent_corroborates(guest.used_percent, host.used_percent)
        && window_seconds_corroborates(guest_seconds, host.window_seconds)
        && reset_at_corroborates(guest_reset_ms, host)
}

fn used_percent_corroborates(guest_used: Option<f64>, host_used: Option<f64>) -> bool {
    match (guest_used, host_used) {
        (None, None) => true,
        (Some(guest), Some(host)) => (guest - host).abs() <= USED_PERCENT_TOLERANCE,
        _ => false,
    }
}

fn window_seconds_corroborates(guest_seconds: Option<u64>, host_seconds: Option<u64>) -> bool {
    match (guest_seconds, host_seconds) {
        (None, None) => true,
        (Some(guest), Some(host)) if guest == host => true,
        (Some(guest), Some(host)) => host % 60 != 0 && guest.abs_diff(host) < 60,
        _ => false,
    }
}

fn reset_at_corroborates(guest_reset_ms: Option<i64>, host: CorroboratedSlotWindow) -> bool {
    match (guest_reset_ms, host.reset_at_ms) {
        (None, None) => true,
        (Some(guest), Some(host_ms)) => {
            let tolerance = if host.reset_at_is_relative {
                RELATIVE_RESET_TOLERANCE_MS
            } else {
                ABSOLUTE_RESET_TOLERANCE_MS
            };
            guest.abs_diff(host_ms) <= tolerance.unsigned_abs()
        }
        _ => false,
    }
}

fn normalize_plan_type(value: Option<&str>) -> Option<&str> {
    let trimmed = value?.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("unknown") {
        return None;
    }
    Some(trimmed)
}

fn plan_type_corroborates(host_plan: Option<&str>, guest_plan: Option<&str>) -> bool {
    match (host_plan, guest_plan) {
        (Some(host), Some(guest)) => host.eq_ignore_ascii_case(guest),
        _ => true,
    }
}

fn credits_corroborate(
    host_credits: Option<&CorroboratedUsageCredits>,
    guest_credits: Option<&SubscriptionUsageCredits>,
) -> bool {
    let (Some(host), Some(guest)) = (host_credits, guest_credits) else {
        return true;
    };
    if host.unlimited != guest.unlimited {
        return false;
    }
    match (host.balance, guest.balance) {
        (None, None) => true,
        (Some(h), Some(g)) => (h - g).abs() <= CREDIT_BALANCE_TOLERANCE,
        _ => false,
    }
}

fn reset_credits_corroborate(host_count: Option<u64>, guest_count: Option<u64>) -> bool {
    match (host_count, guest_count) {
        (Some(host), Some(guest)) => host == guest,
        _ => true,
    }
}

fn to_host_observation_payload(
    observation: MitmSubscriptionUsageObservation,
) -> HostObservationPayload {
    HostObservationPayload {
        observed_at_ms: observation.observed_at_ms,
        http_status: observation.http_status,
        body_verified: observation.body_verified,
        body: observation.body.map(to_host_corroborated_body),
    }
}

fn to_host_corroborated_body(body: CorroboratedUsageBody) -> HostObservationCorroboratedBody {
    HostObservationCorroboratedBody {
        plan_type: body.plan_type,
        primary_window: body.primary_window.map(to_host_corroborated_window),
        secondary_window: body.secondary_window.map(to_host_corroborated_window),
        credits: body.credits.map(to_host_corroborated_credits),
        reset_credits_available_count: body.reset_credits_available_count,
    }
}

fn to_host_corroborated_window(
    window: CorroboratedUsageWindow,
) -> HostObservationCorroboratedWindow {
    HostObservationCorroboratedWindow {
        used_percent: window.used_percent,
        limit_window_seconds: window.limit_window_seconds,
        reset_at_epoch_seconds: window.reset_at_epoch_seconds,
        reset_after_seconds: window.reset_after_seconds,
    }
}

fn to_host_corroborated_credits(
    credits: CorroboratedUsageCredits,
) -> HostObservationCorroboratedCredits {
    HostObservationCorroboratedCredits {
        unlimited: credits.unlimited,
        balance: credits.balance,
    }
}

async fn send_result<T: Serialize>(
    input: Box<dyn sandbox::GuestRpcStream>,
    scope: &guest_rpc::Scope,
    value: &T,
) -> bool {
    let Ok(data) = serde_json::value::to_raw_value(value) else {
        return false;
    };
    let mut writer = ResponseWriter::new(input);
    matches!(
        scope.wait(writer.send(&Response::Result { data })).await,
        Some(Ok(()))
    )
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
    use std::os::unix::fs::PermissionsExt;
    use std::pin::Pin;
    use std::task::{Context, Poll};

    use guest_contracts::subscription_usage::{
        ResetCreditDetailsStatus, SubscriptionUsageCredits, SubscriptionUsageProvider,
        SubscriptionUsageResetCredits, SubscriptionUsageSnapshot, SubscriptionUsageWindow,
        SubscriptionUsageWindows,
    };
    use httpmock::prelude::{MockServer, POST};
    use runner_network::proxy::MitmProxy;
    use runner_provider::http::{HttpClient, HttpClientConfig};
    use runner_provider::{ApiClient, SubscriptionUsageHandle};
    use runner_rpc_proto::{Request as RpcRequest, ResponseReader};
    use runner_types::types::{ExecutionContext, SubscriptionUsageIdentity};
    use sandbox::GuestRpcStream;
    use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream, ReadBuf};
    use tokio::net::UnixListener;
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

    async fn call_rpc(run: &Arc<Run>, method: &str, params: serde_json::Value) -> Response {
        let (host_stream, client_stream) = tokio::io::duplex(64 * 1024);
        let permits = Arc::new(Semaphore::new(1));
        let permit = Arc::new(permits.acquire_owned().await.unwrap());
        let raw_params = serde_json::value::to_raw_value(&params).unwrap();
        let req = guest_rpc::Request {
            input: Box::new(TestStream(host_stream)),
            lease: permit,
            run: run.run_id,
            started: tokio::time::Instant::now(),
            deadline: tokio::time::Instant::now() + Duration::from_secs(30),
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

    fn spawn_mock_mitm_control(
        responses: Vec<serde_json::Value>,
    ) -> (tempfile::TempDir, MitmProxy, tokio::task::JoinHandle<()>) {
        let directory = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir()
            .unwrap();
        let listener = UnixListener::bind(directory.path().join("control.sock")).unwrap();
        let (proxy, _crash_rx) = MitmProxy::noop();
        proxy.set_control_directory_for_test(directory.path().into());
        let task = tokio::spawn(async move {
            for payload in responses {
                let (mut stream, _) = listener.accept().await.unwrap();
                let len = stream.read_u32().await.unwrap();
                let mut buf = vec![0; len as usize];
                stream.read_exact(&mut buf).await.unwrap();
                let req: serde_json::Value = serde_json::from_slice(&buf).unwrap();
                assert_eq!(req["method"], "subscription_usage.observations");
                let reply = serde_json::to_vec(&serde_json::json!({
                    "type": "result",
                    "requestId": req["requestId"],
                    "generation": req["generation"],
                    "data": payload
                }))
                .unwrap();
                stream.write_u32(reply.len() as u32).await.unwrap();
                stream.write_all(&reply).await.unwrap();
                stream.shutdown().await.unwrap();
            }
        });
        (directory, proxy, task)
    }

    #[test]
    fn eligibility_fails_closed_on_missing_flag_wrong_agent_or_ambiguous_bindings() {
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        assert_eq!(
            resolve_eligible_codex_account_id(&eligible_context(run_id, account_id)),
            Some(account_id)
        );

        let mut flag_off = eligible_context(run_id, account_id);
        flag_off.feature_flags = Some(HashMap::from([(FEATURE_FLAG_KEY.to_string(), false)]));
        assert_eq!(resolve_eligible_codex_account_id(&flag_off), None);

        let mut wrong_agent = eligible_context(run_id, account_id);
        wrong_agent.cli_agent_type = "claude-code".to_string();
        assert_eq!(resolve_eligible_codex_account_id(&wrong_agent), None);

        let mut missing_alias = eligible_context(run_id, account_id);
        missing_alias
            .secret_connector_metadata_map
            .as_mut()
            .unwrap()
            .remove("CHATGPT_ACCOUNT_ID");
        assert_eq!(resolve_eligible_codex_account_id(&missing_alias), None);

        let mut ambiguous = eligible_context(run_id, account_id);
        ambiguous
            .secret_connector_metadata_map
            .as_mut()
            .unwrap()
            .insert(
                "EXTRA_TOKEN".to_string(),
                SecretConnectorMetadata {
                    source_type: MODEL_PROVIDER_SOURCE_TYPE.to_string(),
                    source_user_id: Some("user-1".to_string()),
                    source_id: Some(Uuid::new_v4().to_string()),
                    metadata_key: Some(CODEX_PROVIDER_TYPE.to_string()),
                },
            );
        assert_eq!(resolve_eligible_codex_account_id(&ambiguous), None);
    }

    #[tokio::test]
    async fn claim_report_correlates_mitm_enforces_throttle_and_rejects_replay() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let read_id = Uuid::new_v4();
        let now_ms = current_time_ms();
        let future_check_ms = now_ms + 300_000;

        let (_dir, proxy, mitm_task) = spawn_mock_mitm_control(vec![
            serde_json::json!({
                "state": "available",
                "runId": run_id,
                "latestSeq": 1,
                "observations": []
            }),
            serde_json::json!({
                "state": "available",
                "runId": run_id,
                "latestSeq": 2,
                "observations": [{
                    "seq": 2,
                    "observedAtMs": now_ms,
                    "httpStatus": 200,
                    "bodyVerified": true,
                    "body": {
                        "planType": "pro",
                        "primaryWindow": {
                            "usedPercent": 20.0,
                            "limitWindowSeconds": 18000,
                            "resetAtEpochSeconds": 1_800_000_000_u64,
                            "resetAfterSeconds": 9000
                        },
                        "credits": { "unlimited": false, "balance": 10.0 },
                        "resetCreditsAvailableCount": 2
                    }
                }]
            }),
        ]);

        let claim_mock = server
            .mock_async(|when, then| {
                when.method(POST).path(format!(
                    "/api/runners/runs/{run_id}/subscription-usage/claim"
                ));
                then.status(200).json_body(serde_json::json!({
                    "action": "collect",
                    "readId": read_id,
                    "providerType": "codex-oauth-token",
                    "excludeResetCreditDetails": true,
                    "timeoutMs": 15000,
                    "expiresAtMs": now_ms + 60_000
                }));
            })
            .await;

        let publish_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(format!(
                        "/api/runners/runs/{run_id}/subscription-usage/publish"
                    ))
                    .json_body_includes(
                        serde_json::json!({
                            "readId": read_id,
                            "providerType": "codex-oauth-token",
                            "accountId": account_id,
                            "outcome": "collected",
                            "hostObservation": {
                                "httpStatus": 200,
                                "bodyVerified": true,
                                "body": {
                                    "planType": "pro",
                                    "resetCreditsAvailableCount": 2
                                }
                            }
                        })
                        .to_string(),
                    );
                then.status(200).json_body(serde_json::json!({
                    "published": true,
                    "reason": "published",
                    "nextCheckAtMs": future_check_ms
                }));
            })
            .await;

        let runtime = Runtime::new(
            test_api_handle(&server),
            MitmSubscriptionUsageHandle::from(&proxy),
        );
        let run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        // 1. First claim succeeds and issues opaque attemptId.
        let Response::Result { data } =
            call_rpc(&run, "subscription_usage.claim", serde_json::json!({})).await
        else {
            panic!("expected collect response");
        };
        let claim_json: serde_json::Value = serde_json::from_str(data.get()).unwrap();
        assert_eq!(claim_json["action"], "collect");
        let attempt_id = claim_json["attemptId"].as_str().unwrap().to_string();
        assert_ne!(attempt_id, read_id.to_string());

        // 2. Concurrent second claim while active returns in_flight skip without hitting API.
        let Response::Result { data } =
            call_rpc(&run, "subscription_usage.claim", serde_json::json!({})).await
        else {
            panic!("expected skip response");
        };
        let second_claim: serde_json::Value = serde_json::from_str(data.get()).unwrap();
        assert_eq!(second_claim["action"], "skip");
        assert_eq!(second_claim["reason"], "in_flight");

        // 3. Wrong attemptId is rejected.
        let wrong = call_rpc(
            &run,
            "subscription_usage.report",
            serde_json::json!({
                "attemptId": Uuid::new_v4(),
                "outcome": "cancelled"
            }),
        )
        .await;
        assert!(matches!(
            wrong,
            Response::Error {
                code: ErrorCode::InvalidRequest,
                ..
            }
        ));

        // 4. Report with matching attemptId correlates MITM observation and publishes.
        let guest_result = SubscriptionUsageResult::ok(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageSnapshot {
                plan_type: Some("pro".to_string()),
                usage: Some(SubscriptionUsageWindows {
                    five_hour: Some(SubscriptionUsageWindow {
                        used_percent: Some(20.0),
                        remaining_percent: Some(80.0),
                        reset_at: Some("2027-01-15T08:00:00Z".to_string()),
                        window_seconds: Some(18_000),
                    }),
                    weekly: None,
                }),
                credits: Some(SubscriptionUsageCredits {
                    balance: Some(10.0),
                    unlimited: false,
                }),
                reset_credits: Some(SubscriptionUsageResetCredits {
                    available_count: Some(2),
                    next_expires_at: None,
                    details_status: ResetCreditDetailsStatus::Excluded,
                }),
            },
        );
        let Response::Result { data } = call_rpc(
            &run,
            "subscription_usage.report",
            serde_json::json!({
                "attemptId": attempt_id,
                "outcome": "collected",
                "guestResult": guest_result
            }),
        )
        .await
        else {
            panic!("expected publish result");
        };
        let report_json: serde_json::Value = serde_json::from_str(data.get()).unwrap();
        assert_eq!(report_json["published"], true);
        assert_eq!(report_json["reason"], "published");

        // 5. Replaying the same attemptId is rejected.
        let replay = call_rpc(
            &run,
            "subscription_usage.report",
            serde_json::json!({
                "attemptId": attempt_id,
                "outcome": "cancelled"
            }),
        )
        .await;
        assert!(matches!(
            replay,
            Response::Error {
                code: ErrorCode::InvalidRequest,
                ..
            }
        ));

        // 6. Claim before host-enforced nextCheckAtMs is throttled locally with 0 API calls.
        let Response::Result { data } =
            call_rpc(&run, "subscription_usage.claim", serde_json::json!({})).await
        else {
            panic!("expected throttled skip");
        };
        let throttled: serde_json::Value = serde_json::from_str(data.get()).unwrap();
        assert_eq!(throttled["action"], "skip");
        assert_eq!(throttled["reason"], "throttled");
        assert_eq!(throttled["nextCheckAtMs"], future_check_ms);

        claim_mock.assert_calls_async(1).await;
        publish_mock.assert_calls_async(1).await;
        mitm_task.await.unwrap();
    }

    #[tokio::test]
    async fn close_spawns_detached_cancel_for_unreported_attempt_without_blocking() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let read_id = Uuid::new_v4();
        let now_ms = current_time_ms();

        let (_dir, proxy, mitm_task) = spawn_mock_mitm_control(vec![serde_json::json!({
            "state": "available",
            "runId": run_id,
            "latestSeq": 0,
            "observations": []
        })]);

        let claim_mock = server
            .mock_async(|when, then| {
                when.method(POST).path(format!(
                    "/api/runners/runs/{run_id}/subscription-usage/claim"
                ));
                then.status(200).json_body(serde_json::json!({
                    "action": "collect",
                    "readId": read_id,
                    "providerType": "codex-oauth-token",
                    "excludeResetCreditDetails": true,
                    "timeoutMs": 15000,
                    "expiresAtMs": now_ms + 60_000
                }));
            })
            .await;

        let cancel_mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(format!(
                        "/api/runners/runs/{run_id}/subscription-usage/publish"
                    ))
                    .json_body(serde_json::json!({
                        "readId": read_id,
                        "providerType": "codex-oauth-token",
                        "accountId": account_id,
                        "outcome": "cancelled"
                    }));
                then.status(200).json_body(serde_json::json!({
                    "published": false,
                    "reason": "cancelled",
                    "nextCheckAtMs": now_ms + 60_000
                }));
            })
            .await;

        let runtime = Runtime::new(
            test_api_handle(&server),
            MitmSubscriptionUsageHandle::from(&proxy),
        );
        let run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let Response::Result { .. } =
            call_rpc(&run, "subscription_usage.claim", serde_json::json!({})).await
        else {
            panic!("expected collect response");
        };

        // Close must return immediately and trigger exactly one detached cancel even if called twice.
        run.close();
        run.close();

        tokio::time::timeout(Duration::from_secs(2), async {
            while cancel_mock.calls_async().await == 0 {
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("detached cancel should reach API");

        claim_mock.assert_calls_async(1).await;
        cancel_mock.assert_calls_async(1).await;
        mitm_task.await.unwrap();
    }

    #[tokio::test]
    async fn unavailable_mitm_run_defers_claim_without_calling_api() {
        let server = MockServer::start_async().await;
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();

        let (_dir, proxy, mitm_task) = spawn_mock_mitm_control(vec![serde_json::json!({
            "state": "unavailable",
            "runId": run_id
        })]);

        let claim_mock = server
            .mock_async(|when, then| {
                when.method(POST).path(format!(
                    "/api/runners/runs/{run_id}/subscription-usage/claim"
                ));
                then.status(500);
            })
            .await;

        let runtime = Runtime::new(
            test_api_handle(&server),
            MitmSubscriptionUsageHandle::from(&proxy),
        );
        let run = runtime
            .for_context(&eligible_context(run_id, account_id))
            .unwrap();

        let Response::Result { data } =
            call_rpc(&run, "subscription_usage.claim", serde_json::json!({})).await
        else {
            panic!("expected skip response");
        };
        let skip_json: serde_json::Value = serde_json::from_str(data.get()).unwrap();
        assert_eq!(skip_json["action"], "skip");
        assert_eq!(skip_json["reason"], "mitm_unavailable");

        claim_mock.assert_calls_async(0).await;
        mitm_task.await.unwrap();
    }

    fn verified_observation(seq: u64, used_percent: f64) -> MitmSubscriptionUsageObservation {
        MitmSubscriptionUsageObservation {
            seq,
            observed_at_ms: 1_799_990_000_000,
            http_status: 200,
            body_verified: true,
            body: Some(CorroboratedUsageBody {
                plan_type: Some("pro".to_string()),
                primary_window: Some(CorroboratedUsageWindow {
                    used_percent: Some(used_percent),
                    limit_window_seconds: Some(18_000),
                    reset_at_epoch_seconds: Some(1_800_000_000),
                    reset_after_seconds: Some(10_000),
                }),
                secondary_window: None,
                credits: Some(CorroboratedUsageCredits {
                    unlimited: false,
                    balance: Some(10.0),
                }),
                reset_credits_available_count: Some(2),
            }),
        }
    }

    fn status_observation(seq: u64, http_status: u16) -> MitmSubscriptionUsageObservation {
        MitmSubscriptionUsageObservation {
            seq,
            observed_at_ms: 1_799_990_000_000 + seq * 1_000,
            http_status,
            body_verified: false,
            body: None,
        }
    }

    fn sample_guest_result(used_percent: f64) -> SubscriptionUsageResult {
        SubscriptionUsageResult::ok(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageSnapshot {
                plan_type: Some("pro".to_string()),
                usage: Some(SubscriptionUsageWindows {
                    five_hour: Some(SubscriptionUsageWindow {
                        used_percent: Some(used_percent),
                        remaining_percent: Some(100.0 - used_percent),
                        reset_at: Some("2027-01-15T08:00:00Z".to_string()),
                        window_seconds: Some(18_000),
                    }),
                    weekly: None,
                }),
                credits: Some(SubscriptionUsageCredits {
                    balance: Some(10.0),
                    unlimited: false,
                }),
                reset_credits: Some(SubscriptionUsageResetCredits {
                    available_count: Some(2),
                    next_expires_at: None,
                    details_status: ResetCreditDetailsStatus::Excluded,
                }),
            },
        )
    }

    #[test]
    fn select_host_observation_handles_concurrent_main_codex_traffic_safely() {
        let guest_20 = sample_guest_result(20.0);

        // Concurrent main-codex shift (>0.5%) after probe: match the probe's verified 200.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![verified_observation(2, 20.0), verified_observation(3, 22.0)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);

        // Trailing transient 429 or unverified 200 does not shadow the probe's verified 200.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![verified_observation(2, 20.0), status_observation(3, 429)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![verified_observation(2, 20.0), status_observation(3, 200)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);

        // Newer 401 after verified 200 is never masked by the older 200.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![verified_observation(2, 20.0), status_observation(3, 401)],
        )
        .unwrap();
        assert_eq!(picked.seq, 3);
        assert_eq!(picked.http_status, 401);

        // Newer verified 200 after an earlier 401 (post-refresh recovery) wins.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![status_observation(2, 401), verified_observation(3, 20.0)],
        )
        .unwrap();
        assert_eq!(picked.seq, 3);

        // Security invariant: a forged guest payload never downgrades to an unverified 200
        // when a verified 200 was observed in the claim window.
        let forged_99 = sample_guest_result(99.0);
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&forged_99),
            vec![verified_observation(2, 20.0), status_observation(3, 200)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);
        assert!(picked.body_verified);

        // Unverified probe 200 survives a trailing concurrent 503.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Collected,
            Some(&guest_20),
            vec![status_observation(2, 200), status_observation(3, 503)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);

        // Failed outcome surfaces 401 even when followed by a trailing concurrent 503,
        // unless a newer 200 succeeded after the 401.
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Failed,
            None,
            vec![status_observation(2, 401), status_observation(3, 503)],
        )
        .unwrap();
        assert_eq!(picked.seq, 2);
        let picked = select_host_observation(
            PublishSubscriptionUsageOutcome::Failed,
            None,
            vec![status_observation(2, 401), verified_observation(3, 20.0)],
        )
        .unwrap();
        assert_eq!(picked.seq, 3);
    }
}
