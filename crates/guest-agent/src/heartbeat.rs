//! Heartbeat loop — periodic POST to the heartbeat endpoint.
//!
//! The first heartbeat is critical: if it fails, the returned future
//! resolves with an error, which the caller races against CLI execution
//! via `tokio::select!`.

use crate::constants;
use crate::error::AgentError;
use crate::http::{HttpAttemptFinished, HttpAttemptObserver, HttpAttemptStarted, HttpClient};
use api_contracts::generated::types::runners::runs::IntegrationHeartbeatConfig;
use guest_contracts::diagnostics::{
    HeartbeatFailedCycleDiagnostic, HeartbeatFailureDiagnostic, HttpCompletedAttemptDiagnostic,
};
use guest_telemetry::{log_error, log_info, log_warn};
use serde_json::{Value, json};
use std::sync::Mutex;
use std::time::Duration;
use tokio::time::{Instant, MissedTickBehavior};
use tokio_util::sync::CancellationToken;

/// Static per-run options controlling main and integration typing heartbeats.
#[derive(Clone, Debug, Default)]
pub struct HeartbeatOptions {
    /// Static per-run debug flag (`None` when the API omitted `debugRun`,
    /// indicating a Release 1 rollback against an older API).
    pub debug_run: Option<bool>,
    /// Static external-channel typing heartbeat schedule derived at run startup.
    pub integration_heartbeat: Option<IntegrationHeartbeatConfig>,
}

const LOG_TAG: &str = "sandbox:guest-agent";

/// Terminal heartbeat control-path failure and its bounded HTTP evidence.
#[derive(Debug)]
pub struct HeartbeatFailure {
    pub error: AgentError,
    pub diagnostic: HeartbeatFailureDiagnostic,
}

impl std::fmt::Display for HeartbeatFailure {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        self.error.fmt(formatter)
    }
}

impl std::error::Error for HeartbeatFailure {}

#[derive(Default)]
struct HeartbeatAttemptCollector {
    attempts: Mutex<Vec<HttpCompletedAttemptDiagnostic>>,
}

impl HeartbeatAttemptCollector {
    fn into_attempts(self) -> Vec<HttpCompletedAttemptDiagnostic> {
        self.attempts
            .into_inner()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }
}

impl HttpAttemptObserver for HeartbeatAttemptCollector {
    fn attempt_started(&self, _attempt: HttpAttemptStarted) -> Result<(), AgentError> {
        Ok(())
    }

    fn attempt_finished(&self, attempt: HttpAttemptFinished) -> Result<(), AgentError> {
        let Some(diagnostic) = attempt.into_failure_diagnostic() else {
            return Ok(());
        };
        self.attempts
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .push(diagnostic);
        Ok(())
    }
}

fn elapsed_ms_since(scheduled_at: Instant) -> u64 {
    u64::try_from(
        Instant::now()
            .saturating_duration_since(scheduled_at)
            .as_millis(),
    )
    .unwrap_or(u64::MAX)
}

/// Run the heartbeat loop. Returns when:
/// - The first heartbeat fails (returns `Err`)
/// - Consecutive heartbeat failures reach `MAX_CONSECUTIVE_HEARTBEAT_FAILURES` (returns `Err`)
/// - The shutdown token is cancelled (returns `Ok(())`)
///
/// The caller should race this against CLI execution so that a network
/// failure terminates the run early.
/// Run the heartbeat loop for an explicitly supplied run id.
pub async fn heartbeat_loop_for_run(
    run_id: String,
    http: HttpClient,
    shutdown: CancellationToken,
) -> Result<(), HeartbeatFailure> {
    heartbeat_loop_for_run_with_options(
        run_id,
        http,
        shutdown,
        Duration::from_secs(constants::HEARTBEAT_INTERVAL_SECS),
        HeartbeatOptions::default(),
    )
    .await
}

/// Run the heartbeat loop with explicit per-run options.
pub async fn heartbeat_loop_for_run_with_config(
    run_id: String,
    http: HttpClient,
    shutdown: CancellationToken,
    options: HeartbeatOptions,
) -> Result<(), HeartbeatFailure> {
    heartbeat_loop_for_run_with_options(
        run_id,
        http,
        shutdown,
        Duration::from_secs(constants::HEARTBEAT_INTERVAL_SECS),
        options,
    )
    .await
}

/// Like [`heartbeat_loop_for_run`] but with a configurable interval.
///
/// When `http` has API configuration, `interval` must be non-zero. Tokio's
/// first interval tick is immediately ready, so the first heartbeat is
/// attempted when the loop starts rather than after one full interval.
///
/// The timer uses [`MissedTickBehavior::Delay`]. If an HTTP cycle takes longer
/// than `interval`, one overdue heartbeat may run after the cycle completes,
/// but accumulated overdue ticks are not replayed as a burst. The next
/// heartbeat then waits one full interval after that overdue tick completes.
///
/// # Panics
///
/// Panics if `http` has API configuration and `interval` is zero, because the
/// underlying Tokio interval requires a non-zero duration. When no API is
/// configured, the function returns after shutdown without constructing a
/// timer.
pub async fn heartbeat_loop_for_run_with_interval(
    run_id: String,
    http: HttpClient,
    shutdown: CancellationToken,
    interval: Duration,
) -> Result<(), HeartbeatFailure> {
    heartbeat_loop_for_run_with_options(
        run_id,
        http,
        shutdown,
        interval,
        HeartbeatOptions::default(),
    )
    .await
}

/// Like [`heartbeat_loop_for_run_with_interval`] with explicit per-run
/// integration typing heartbeat options.
pub async fn heartbeat_loop_for_run_with_options(
    run_id: String,
    http: HttpClient,
    shutdown: CancellationToken,
    interval: Duration,
    options: HeartbeatOptions,
) -> Result<(), HeartbeatFailure> {
    // No API token → local/test mode; heartbeat has no server to reach.
    if !http.has_api() {
        shutdown.cancelled().await;
        return Ok(());
    }

    let heartbeat_url = http.heartbeat_url().map_err(|error| HeartbeatFailure {
        error,
        diagnostic: HeartbeatFailureDiagnostic {
            failed_cycles: Vec::new(),
        },
    })?;

    let integration_typing = options
        .integration_heartbeat
        .filter(|cfg| (3..=10).contains(&cfg.interval_seconds))
        .and_then(|cfg| {
            let url = http.integration_heartbeat_url(cfg.type_).ok()?;
            Some((url, Duration::from_secs(cfg.interval_seconds)))
        });

    // Release 1 -> Release 2 rollback compatibility (surface: guest-agent heartbeat loop,
    // gate: OKOU_INTEGRATION_HEARTBEAT and OKOU_DEBUG_RUN are both absent, meaning an
    // older pre-Release 1 API launched this run without static heartbeat configuration).
    // Remove in Release 2 once Release 1 API is permanently deployed and old Runners drained >= 2h.
    let allow_legacy_typing_hint = integration_typing.is_none() && options.debug_run.is_none();
    let payload = json!({ "runId": run_id });
    let control = control_heartbeat_loop(
        &http,
        heartbeat_url,
        &payload,
        interval,
        allow_legacy_typing_hint,
    );

    tokio::select! {
        biased;
        () = shutdown.cancelled() => Ok(()),
        result = async {
            let Some((url, period)) = integration_typing else {
                return control.await;
            };
            // Drive both HTTP cycles concurrently. A terminal control result
            // drops any in-flight typing request, while active=false only stops typing.
            tokio::pin!(control);
            tokio::select! {
                result = &mut control => result,
                () = integration_typing_loop(&http, &url, &payload, period) => control.await,
            }
        } => result,
    }
}

async fn integration_typing_loop(http: &HttpClient, url: &str, payload: &Value, period: Duration) {
    let mut interval = tokio::time::interval_at(Instant::now() + period, period);
    interval.set_missed_tick_behavior(MissedTickBehavior::Delay);
    loop {
        interval.tick().await;
        if let Ok(Some(value)) = http.post_json(url, payload, 1).await
            && value.get("active").and_then(Value::as_bool) == Some(false)
        {
            log_info!(
                LOG_TAG,
                "Integration typing heartbeat stopped (active=false)"
            );
            return;
        }
    }
}

async fn control_heartbeat_loop(
    http: &HttpClient,
    heartbeat_url: &str,
    payload: &Value,
    interval: Duration,
    allow_legacy_typing_hint: bool,
) -> Result<(), HeartbeatFailure> {
    let mut interval = tokio::time::interval(interval);
    // Drop timer debt after slow HTTP cycles and restore a full-period cadence.
    interval.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let mut legacy_typing_interval: Option<tokio::time::Interval> = None;
    let mut is_first = true;
    let mut consecutive_failures: u32 = 0;
    let mut failed_cycles = Vec::new();

    loop {
        tokio::select! {
            _ = async {
                if let Some(timer) = legacy_typing_interval.as_mut() {
                    let _ = timer.tick().await;
                } else {
                    std::future::pending::<()>().await;
                }
            } => {
                let _ = http.post_json(heartbeat_url, payload, 1).await;
            }
            scheduled_at = interval.tick() => {
                let scheduled_lag_ms = elapsed_ms_since(scheduled_at);
                let collector = HeartbeatAttemptCollector::default();
                let heartbeat_result = http
                    .post_json_observed(
                        heartbeat_url,
                        payload,
                        constants::HTTP_MAX_ATTEMPTS,
                        &collector,
                    )
                    .await;
                let attempts = collector.into_attempts();
                match heartbeat_result {
                    Ok(response) => {
                        if allow_legacy_typing_hint && legacy_typing_interval.is_none() {
                            let refresh_seconds = response.as_ref()
                                .and_then(|value| value.get("typingRefreshIntervalSeconds"))
                                    .and_then(Value::as_u64)
                                .filter(|seconds| (3..=10).contains(seconds));
                            if let Some(seconds) = refresh_seconds {
                                let duration = Duration::from_secs(seconds);
                                let mut timer = tokio::time::interval_at(
                                    Instant::now() + duration,
                                    duration,
                                );
                                timer.set_missed_tick_behavior(MissedTickBehavior::Delay);
                                legacy_typing_interval = Some(timer);
                            }
                        }
                        if is_first {
                            log_info!(LOG_TAG, "Heartbeat sent (initial)");
                        } else if consecutive_failures > 0 {
                            log_info!(LOG_TAG, "Heartbeat recovered after {consecutive_failures} failure(s)");
                        } else {
                            log_info!(LOG_TAG, "Heartbeat sent");
                        }
                        is_first = false;
                        consecutive_failures = 0;
                        failed_cycles.clear();
                    }
                    Err(e) if is_first => {
                        failed_cycles.push(HeartbeatFailedCycleDiagnostic {
                            scheduled_lag_ms,
                            attempts,
                        });
                        log_error!(LOG_TAG, "Network connectivity check failed: {e}");
                        return Err(HeartbeatFailure {
                            error: AgentError::Execution(format!(
                                "Network connectivity check failed - cannot reach API at {}",
                                heartbeat_url
                            )),
                            diagnostic: HeartbeatFailureDiagnostic { failed_cycles },
                        });
                    }
                    Err(e) => {
                        consecutive_failures += 1;
                        failed_cycles.push(HeartbeatFailedCycleDiagnostic {
                            scheduled_lag_ms,
                            attempts,
                        });
                        log_warn!(
                            LOG_TAG,
                            "Heartbeat failed ({consecutive_failures}/{}): {e}",
                            constants::MAX_CONSECUTIVE_HEARTBEAT_FAILURES,
                        );
                        if consecutive_failures >= constants::MAX_CONSECUTIVE_HEARTBEAT_FAILURES {
                            return Err(HeartbeatFailure {
                                error: AgentError::Execution(format!(
                                    "Heartbeat failed {consecutive_failures} consecutive times, terminating",
                                )),
                                diagnostic: HeartbeatFailureDiagnostic { failed_cycles },
                            });
                        }
                    }
                }
            }
        }
    }
}
