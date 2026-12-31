//! Heartbeat loop — periodic POST to the heartbeat endpoint.
//!
//! The first heartbeat is critical: if it fails, the returned future
//! resolves with an error, which the caller races against CLI execution
//! via `tokio::select!`.

mod subscription_usage;

use crate::constants;
use crate::env::Framework;
use crate::error::AgentError;
use crate::http::{HttpAttemptFinished, HttpAttemptObserver, HttpAttemptStarted, HttpClient};
use crate::timing::scheduled_tick_lag_ms;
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
use tokio_util::task::AbortOnDropHandle;

/// Static per-run options controlling main and integration typing heartbeats.
#[derive(Clone, Debug, Default)]
pub struct HeartbeatOptions {
    integration_heartbeat: Option<IntegrationHeartbeatConfig>,
    subscription_framework: Option<Framework>,
}

impl HeartbeatOptions {
    /// Derive the control heartbeat policy from the CLI launched for this Run.
    pub fn new(
        framework: Framework,
        use_mock_codex: bool,
        integration_heartbeat: Option<IntegrationHeartbeatConfig>,
    ) -> Self {
        Self {
            integration_heartbeat,
            subscription_framework: match framework {
                Framework::Codex if use_mock_codex => None,
                _ => Some(framework),
            },
        }
    }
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
/// control and integration typing heartbeat options.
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

    let control = control_heartbeat_loop(
        &http,
        heartbeat_url,
        &run_id,
        interval,
        options.subscription_framework,
        subscription_usage::fetch,
    );

    tokio::select! {
        biased;
        () = shutdown.cancelled() => Ok(()),
        result = async {
            let Some((url, period)) = integration_typing else {
                return control.await;
            };
            let payload = json!({ "runId": run_id });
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

async fn control_heartbeat_loop<F: Future<Output = ()> + Send + 'static>(
    http: &HttpClient,
    heartbeat_url: &str,
    run_id: &str,
    interval: Duration,
    framework: Option<Framework>,
    fetch_usage: impl Fn(Framework) -> F,
) -> Result<(), HeartbeatFailure> {
    let mut interval = tokio::time::interval(interval);
    // Drop timer debt after slow HTTP cycles and restore a full-period cadence.
    interval.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let mut is_first = true;
    let mut consecutive_failures: u32 = 0;
    let mut failed_cycles = Vec::new();
    // A probe belongs to this loop. Dropping the loop on shutdown, a terminal
    // heartbeat failure or CLI completion cancels any outstanding I/O.
    let mut usage: Option<(Instant, AbortOnDropHandle<()>)> = None;

    loop {
        let scheduled_at = interval.tick().await;
        let scheduled_lag_ms = scheduled_tick_lag_ms(scheduled_at);
        // AGY asks for quota at session startup. Give passive reporting one
        // heartbeat before asking for a slot. Pi has no personal subscription.
        let check = framework.filter(|&framework| {
            framework != Framework::Pi
                && (!is_first || framework != Framework::Antigravity)
                && usage
                    .as_ref()
                    .is_none_or(|(next, task)| scheduled_at >= *next && task.is_finished())
        });
        let payload = if check.is_some() {
            json!({ "runId": run_id, "checkSubscriptionUsage": true })
        } else {
            json!({ "runId": run_id })
        };
        let collector = HeartbeatAttemptCollector::default();
        let heartbeat_result = http
            .post_json_observed(
                heartbeat_url,
                &payload,
                constants::HTTP_MAX_ATTEMPTS,
                &collector,
            )
            .await;
        let attempts = collector.into_attempts();
        match heartbeat_result {
            Ok(response) => {
                if let Some(framework) = check
                    && response
                        .as_ref()
                        .and_then(|body| body.get("fetchSubscriptionUsage"))
                        == Some(&Value::Bool(true))
                {
                    // A grant reserves the account even if the read fails.
                    // Avoid another account query until that window expires.
                    usage = Some((
                        scheduled_at + subscription_usage::REFRESH_INTERVAL,
                        AbortOnDropHandle::new(tokio::spawn(fetch_usage(framework))),
                    ));
                }
                if is_first {
                    log_info!(LOG_TAG, "Heartbeat sent (initial)");
                } else if consecutive_failures > 0 {
                    log_info!(
                        LOG_TAG,
                        "Heartbeat recovered after {consecutive_failures} failure(s)"
                    );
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
