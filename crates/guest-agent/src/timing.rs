//! Timing helpers for scheduled ticks and durations from API start time.

use guest_contracts::epoch_milliseconds::is_plausible_epoch_milliseconds;
use guest_telemetry::telemetry::record_sandbox_op;
use guest_telemetry::{log_info, log_warn};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, SystemTime};
use tokio::time::Instant;

const LOG_TAG: &str = "sandbox:guest-agent";
static INVALID_API_START_TIME_WARNED: AtomicBool = AtomicBool::new(false);

/// Observe whole milliseconds of lag from a Tokio interval's scheduled tick.
pub(crate) fn scheduled_tick_lag_ms(scheduled_at: Instant) -> u64 {
    u64::try_from(
        Instant::now()
            .saturating_duration_since(scheduled_at)
            .as_millis(),
    )
    .unwrap_or(u64::MAX)
}

/// Record an E2E duration from an already captured API start timestamp.
pub fn record_e2e_from_api_start(op_name: &str, api_start: &str) {
    record_e2e_from_api_start_at(op_name, api_start, current_epoch_ms());
}

/// Record an E2E duration ending at an observed Unix epoch timestamp.
pub fn record_e2e_from_api_start_at(op_name: &str, api_start: &str, observed_at_ms: u64) {
    if let Some(duration) = e2e_duration_from_api_start(api_start, observed_at_ms) {
        record_sandbox_op(op_name, duration, true, None);
        log_info!(LOG_TAG, "E2E {op_name}: {}ms", duration.as_millis());
    } else if !api_start.is_empty() {
        warn_invalid_api_start_time_once(op_name, api_start);
    }
}

fn warn_invalid_api_start_time_once(op_name: &str, api_start: &str) {
    if INVALID_API_START_TIME_WARNED.swap(true, Ordering::Relaxed) {
        return;
    }

    log_warn!(
        LOG_TAG,
        "Skipping E2E {op_name}: invalid OKOU_API_START_TIME={api_start:?}; expected Unix epoch milliseconds"
    );
}

pub fn current_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn e2e_duration_from_api_start(api_start: &str, now_ms: u64) -> Option<Duration> {
    let api_start_ms = parse_api_start_time_ms(api_start)?;
    Some(Duration::from_millis(now_ms.saturating_sub(api_start_ms)))
}

fn parse_api_start_time_ms(api_start: &str) -> Option<u64> {
    let api_start_ms = api_start.parse::<u64>().ok()?;
    if !is_plausible_epoch_milliseconds(api_start_ms) {
        return None;
    }

    Some(api_start_ms)
}

#[cfg(test)]
mod tests;
