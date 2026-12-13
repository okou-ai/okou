//! Normalization from Codex `account/rateLimits/read` responses and RPC errors
//! into the versioned [`guest_contracts::subscription_usage`] schema.

use chrono::{DateTime, SecondsFormat, Utc};
use guest_contracts::subscription_usage::{
    ResetCreditDetailsStatus, SubscriptionUsageCredits, SubscriptionUsageFailureCode,
    SubscriptionUsageResetCredits, SubscriptionUsageSnapshot, SubscriptionUsageWindow,
    SubscriptionUsageWindows,
};
use serde::Deserialize;

const FIVE_HOUR_SECONDS: i64 = 5 * 60 * 60;
const WEEK_SECONDS: i64 = 7 * 24 * 60 * 60;
const MAX_PLAN_TYPE_BYTES: usize = 64;
/// `9999-12-31T23:59:59Z` — ensures 4-digit UTC RFC 3339 timestamps.
const MAX_RFC3339_EPOCH_SECONDS: i64 = 253_402_300_799;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawRateLimitsResponse {
    pub(super) rate_limits: RawRateLimitSnapshot,
    #[serde(default)]
    pub(super) rate_limit_reset_credits: Option<RawResetCreditsSummary>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawRateLimitSnapshot {
    #[serde(default)]
    pub(super) primary: Option<RawRateLimitWindow>,
    #[serde(default)]
    pub(super) secondary: Option<RawRateLimitWindow>,
    #[serde(default)]
    pub(super) credits: Option<RawCreditsSnapshot>,
    #[serde(default)]
    pub(super) plan_type: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawRateLimitWindow {
    #[serde(default)]
    pub(super) used_percent: Option<f64>,
    #[serde(default)]
    pub(super) window_duration_mins: Option<i64>,
    #[serde(default)]
    pub(super) resets_at: Option<i64>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawCreditsSnapshot {
    #[serde(default)]
    pub(super) unlimited: Option<bool>,
    #[serde(default)]
    pub(super) balance: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawResetCreditsSummary {
    #[serde(default)]
    pub(super) available_count: Option<i64>,
    #[serde(default)]
    pub(super) credits: Option<Vec<RawResetCreditEntry>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RawResetCreditEntry {
    #[serde(default)]
    pub(super) status: Option<String>,
    #[serde(default)]
    pub(super) expires_at: Option<i64>,
}

#[derive(Debug, Clone)]
struct MappedWindow {
    window: SubscriptionUsageWindow,
    reset_at_epoch_seconds: Option<i64>,
}

pub(super) fn map_rate_limits_response(
    raw: RawRateLimitsResponse,
    exclude_reset_credit_details: bool,
    now_epoch_seconds: i64,
) -> SubscriptionUsageSnapshot {
    let snapshot = raw.rate_limits;
    let plan_type = snapshot.plan_type.as_deref().and_then(normalize_plan_type);
    let primary = snapshot.primary.and_then(map_window);
    let secondary = snapshot.secondary.and_then(map_window);
    let usage = map_windows(primary.as_ref(), secondary.as_ref(), now_epoch_seconds);
    let credits = snapshot.credits.and_then(map_credits);

    let reset_credits = raw
        .rate_limit_reset_credits
        .map(|summary| map_reset_credits(summary, exclude_reset_credit_details, now_epoch_seconds));

    SubscriptionUsageSnapshot {
        plan_type,
        usage,
        credits,
        reset_credits,
    }
}

fn normalize_plan_type(value: &str) -> Option<String> {
    let trimmed = value.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_PLAN_TYPE_BYTES
        || trimmed.eq_ignore_ascii_case("unknown")
        || !trimmed
            .bytes()
            .all(|byte| byte.is_ascii_graphic() && !byte.is_ascii_whitespace())
    {
        return None;
    }
    Some(trimmed.to_string())
}

fn format_utc_epoch_seconds(epoch_seconds: i64) -> Option<String> {
    if !(0..=MAX_RFC3339_EPOCH_SECONDS).contains(&epoch_seconds) {
        return None;
    }
    DateTime::<Utc>::from_timestamp(epoch_seconds, 0)
        .map(|dt| dt.to_rfc3339_opts(SecondsFormat::Secs, true))
}

fn map_window(raw: RawRateLimitWindow) -> Option<MappedWindow> {
    let used_percent = raw
        .used_percent
        .filter(|value| value.is_finite())
        .map(|value| value.clamp(0.0, 100.0) + 0.0);
    let remaining_percent = used_percent.map(|used| 100.0 - used);
    let reset_at_epoch_seconds = raw
        .resets_at
        .filter(|secs| (0..=MAX_RFC3339_EPOCH_SECONDS).contains(secs));
    let reset_at = reset_at_epoch_seconds.and_then(format_utc_epoch_seconds);
    if used_percent.is_none() && reset_at.is_none() {
        return None;
    }
    let window_seconds = raw
        .window_duration_mins
        .filter(|mins| *mins > 0)
        .and_then(|mins| mins.checked_mul(60));
    Some(MappedWindow {
        window: SubscriptionUsageWindow {
            used_percent,
            remaining_percent,
            reset_at,
            window_seconds,
        },
        reset_at_epoch_seconds,
    })
}

fn map_windows(
    primary: Option<&MappedWindow>,
    secondary: Option<&MappedWindow>,
    now_epoch_seconds: i64,
) -> Option<SubscriptionUsageWindows> {
    // Known durations identify their slot regardless of primary/secondary order.
    // Other or missing durations follow positional primary/secondary order.
    let five_hour = select_slot(
        FIVE_HOUR_SECONDS,
        primary,
        primary,
        secondary,
        now_epoch_seconds,
    );
    let weekly = select_slot(
        WEEK_SECONDS,
        secondary,
        primary,
        secondary,
        now_epoch_seconds,
    );
    if five_hour.is_none() && weekly.is_none() {
        return None;
    }
    Some(SubscriptionUsageWindows { five_hour, weekly })
}

fn select_slot(
    target_seconds: i64,
    positional: Option<&MappedWindow>,
    primary: Option<&MappedWindow>,
    secondary: Option<&MappedWindow>,
    now_epoch_seconds: i64,
) -> Option<SubscriptionUsageWindow> {
    let mut candidates = Vec::with_capacity(2);
    for candidate in [primary, secondary].into_iter().flatten() {
        if candidate.window.window_seconds == Some(target_seconds) {
            candidates.push(candidate);
        }
    }
    if candidates.is_empty()
        && let Some(positional) = positional
        && positional.window.window_seconds != Some(FIVE_HOUR_SECONDS)
        && positional.window.window_seconds != Some(WEEK_SECONDS)
    {
        candidates.push(positional);
    }
    pick_best_candidate(&candidates, now_epoch_seconds)
}

fn pick_best_candidate(
    candidates: &[&MappedWindow],
    now_epoch_seconds: i64,
) -> Option<SubscriptionUsageWindow> {
    let is_live = |candidate: &&MappedWindow| {
        candidate
            .reset_at_epoch_seconds
            .is_none_or(|reset_at| reset_at > now_epoch_seconds)
    };
    let has_percent = |candidate: &&MappedWindow| candidate.window.used_percent.is_some();

    candidates
        .iter()
        .find(|candidate| is_live(candidate) && has_percent(candidate))
        .or_else(|| candidates.iter().find(|candidate| is_live(candidate)))
        .or_else(|| candidates.iter().find(|candidate| has_percent(candidate)))
        .or_else(|| candidates.first())
        .map(|candidate| candidate.window.clone())
}

fn map_credits(raw: RawCreditsSnapshot) -> Option<SubscriptionUsageCredits> {
    let unlimited = raw.unlimited?;
    let balance = raw.balance.as_deref().and_then(parse_non_negative_decimal);
    Some(SubscriptionUsageCredits { balance, unlimited })
}

fn parse_non_negative_decimal(value: &str) -> Option<f64> {
    let trimmed = value.trim();
    if trimmed.is_empty() {
        return None;
    }
    let valid_shape = match trimmed.split_once('.') {
        Some((whole, frac)) => {
            !whole.is_empty()
                && !frac.is_empty()
                && whole.bytes().all(|b| b.is_ascii_digit())
                && frac.bytes().all(|b| b.is_ascii_digit())
        }
        None => trimmed.bytes().all(|b| b.is_ascii_digit()),
    };
    if !valid_shape {
        return None;
    }
    trimmed
        .parse::<f64>()
        .ok()
        .filter(|number| number.is_finite() && *number >= 0.0)
}

fn map_reset_credits(
    raw: RawResetCreditsSummary,
    exclude_reset_credit_details: bool,
    now_epoch_seconds: i64,
) -> SubscriptionUsageResetCredits {
    let available_count = raw
        .available_count
        .and_then(|count| u64::try_from(count).ok());

    let (details_status, next_expires_at) = if exclude_reset_credit_details {
        (ResetCreditDetailsStatus::Excluded, None)
    } else if let Some(entries) = raw.credits {
        let earliest = entries
            .into_iter()
            .filter(|entry| entry.status.as_deref() == Some("available"))
            .filter_map(|entry| entry.expires_at)
            .filter(|expires_at| {
                *expires_at > now_epoch_seconds && *expires_at <= MAX_RFC3339_EPOCH_SECONDS
            })
            .min()
            .and_then(format_utc_epoch_seconds);
        (ResetCreditDetailsStatus::Fetched, earliest)
    } else {
        (ResetCreditDetailsStatus::Unavailable, None)
    };

    SubscriptionUsageResetCredits {
        available_count,
        next_expires_at,
        details_status,
    }
}

/// Classify a Codex app-server JSON-RPC error message without returning any
/// raw CLI output, URL, or upstream response body.
pub(super) fn classify_rpc_error(message: &str) -> (SubscriptionUsageFailureCode, Option<u16>) {
    // Strip untrusted trailing metadata/body segments before classification so
    // upstream response payloads cannot spoof HTTP statuses or error classes.
    let without_body = message.split("; body=").next().unwrap_or(message);
    let header = without_body
        .split("; content-type=")
        .next()
        .unwrap_or(without_body);

    // Check decode errors before HTTP status scanning because serde diagnostics
    // can quote untrusted JSON string values (e.g. `"failed: 401"`) inside the
    // decode message itself.
    let lower = header.to_ascii_lowercase();
    if lower.contains("decode error") {
        return (SubscriptionUsageFailureCode::ProtocolError, None);
    }

    if let Some(status) = extract_http_status(header) {
        let code = match status {
            401 | 403 => SubscriptionUsageFailureCode::UpstreamAuth,
            429 => SubscriptionUsageFailureCode::UpstreamRateLimited,
            500..=599 => SubscriptionUsageFailureCode::UpstreamUnavailable,
            400..=499 => SubscriptionUsageFailureCode::UpstreamError,
            _ => SubscriptionUsageFailureCode::RpcError,
        };
        return (code, Some(status));
    }

    if lower.contains("error sending request")
        || lower.contains("timed out")
        || lower.contains("connection")
    {
        return (SubscriptionUsageFailureCode::UpstreamUnavailable, None);
    }
    (SubscriptionUsageFailureCode::RpcError, None)
}

fn extract_http_status(message: &str) -> Option<u16> {
    let marker = "failed: ";
    let mut rest = message;
    while let Some(pos) = rest.find(marker) {
        let after = rest.get(pos + marker.len()..)?;
        let digits: String = after
            .bytes()
            .take_while(u8::is_ascii_digit)
            .map(char::from)
            .collect();
        if digits.len() == 3 {
            let boundary_ok = after
                .as_bytes()
                .get(3)
                .is_none_or(|next| !next.is_ascii_alphanumeric());
            if boundary_ok
                && let Ok(status) = digits.parse::<u16>()
                && (100..=599).contains(&status)
            {
                return Some(status);
            }
        }
        rest = after;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_swapped_durations_and_preserves_zero_values() {
        let raw = RawRateLimitsResponse {
            rate_limits: RawRateLimitSnapshot {
                primary: Some(RawRateLimitWindow {
                    used_percent: Some(40.0),
                    window_duration_mins: Some(10_080),
                    resets_at: Some(1_800_500_000),
                }),
                secondary: Some(RawRateLimitWindow {
                    used_percent: Some(0.0),
                    window_duration_mins: Some(300),
                    resets_at: Some(1_800_000_000),
                }),
                credits: Some(RawCreditsSnapshot {
                    unlimited: Some(false),
                    balance: Some("0".to_string()),
                }),
                plan_type: Some("pro".to_string()),
            },
            rate_limit_reset_credits: Some(RawResetCreditsSummary {
                available_count: Some(0),
                credits: Some(Vec::new()),
            }),
        };

        let snapshot = map_rate_limits_response(raw, false, 1_799_000_000);
        assert_eq!(snapshot.plan_type.as_deref(), Some("pro"));
        let usage = snapshot.usage.unwrap();
        let five_hour = usage.five_hour.unwrap();
        assert_eq!(five_hour.used_percent, Some(0.0));
        assert_eq!(five_hour.remaining_percent, Some(100.0));
        assert_eq!(five_hour.window_seconds, Some(FIVE_HOUR_SECONDS));
        let weekly = usage.weekly.unwrap();
        assert_eq!(weekly.used_percent, Some(40.0));
        assert_eq!(weekly.remaining_percent, Some(60.0));
        assert_eq!(weekly.window_seconds, Some(WEEK_SECONDS));

        let credits = snapshot.credits.unwrap();
        assert_eq!(credits.balance, Some(0.0));
        assert!(!credits.unlimited);

        let reset_credits = snapshot.reset_credits.unwrap();
        assert_eq!(reset_credits.available_count, Some(0));
        assert_eq!(reset_credits.next_expires_at, None);
        assert_eq!(
            reset_credits.details_status,
            ResetCreditDetailsStatus::Fetched
        );
    }

    #[test]
    fn normalizes_unknown_plan_and_picks_earliest_future_available_expiry() {
        let raw = RawRateLimitsResponse {
            rate_limits: RawRateLimitSnapshot {
                primary: Some(RawRateLimitWindow {
                    used_percent: Some(120.0),
                    window_duration_mins: Some(1440),
                    resets_at: Some(1_800_000_000),
                }),
                secondary: None,
                credits: Some(RawCreditsSnapshot {
                    unlimited: Some(true),
                    balance: Some("not-a-number".to_string()),
                }),
                plan_type: Some("unknown".to_string()),
            },
            rate_limit_reset_credits: Some(RawResetCreditsSummary {
                available_count: Some(2),
                credits: Some(vec![
                    RawResetCreditEntry {
                        status: Some("available".to_string()),
                        expires_at: Some(1_798_000_000), // past
                    },
                    RawResetCreditEntry {
                        status: Some("redeemed".to_string()),
                        expires_at: Some(1_799_100_000), // not available
                    },
                    RawResetCreditEntry {
                        status: Some("available".to_string()),
                        expires_at: Some(1_800_900_000),
                    },
                    RawResetCreditEntry {
                        status: Some("available".to_string()),
                        expires_at: Some(1_800_200_000), // earliest future available
                    },
                ]),
            }),
        };

        let snapshot = map_rate_limits_response(raw, false, 1_799_000_000);
        assert_eq!(snapshot.plan_type, None);
        let usage = snapshot.usage.unwrap();
        let five_hour = usage.five_hour.unwrap();
        assert_eq!(five_hour.used_percent, Some(100.0));
        assert_eq!(five_hour.remaining_percent, Some(0.0));
        assert_eq!(five_hour.window_seconds, Some(86_400));
        assert!(usage.weekly.is_none());

        let credits = snapshot.credits.unwrap();
        assert_eq!(credits.balance, None);
        assert!(credits.unlimited);

        let reset_credits = snapshot.reset_credits.unwrap();
        assert_eq!(reset_credits.available_count, Some(2));
        assert_eq!(
            reset_credits.next_expires_at.as_deref(),
            Some("2027-01-17T15:33:20Z")
        );
        assert_eq!(
            reset_credits.details_status,
            ResetCreditDetailsStatus::Fetched
        );
    }

    #[test]
    fn distinguishes_excluded_and_unavailable_reset_credit_details() {
        let raw_excluded = RawRateLimitsResponse {
            rate_limits: RawRateLimitSnapshot::default(),
            rate_limit_reset_credits: Some(RawResetCreditsSummary {
                available_count: Some(3),
                credits: None,
            }),
        };
        let excluded = map_rate_limits_response(raw_excluded, true, 1_799_000_000);
        let rc = excluded.reset_credits.unwrap();
        assert_eq!(rc.available_count, Some(3));
        assert_eq!(rc.details_status, ResetCreditDetailsStatus::Excluded);

        let raw_unavailable = RawRateLimitsResponse {
            rate_limits: RawRateLimitSnapshot::default(),
            rate_limit_reset_credits: Some(RawResetCreditsSummary {
                available_count: Some(3),
                credits: None,
            }),
        };
        let unavailable = map_rate_limits_response(raw_unavailable, false, 1_799_000_000);
        let rc = unavailable.reset_credits.unwrap();
        assert_eq!(rc.available_count, Some(3));
        assert_eq!(rc.details_status, ResetCreditDetailsStatus::Unavailable);
    }

    #[test]
    fn classifies_rpc_errors_by_http_status_or_category() {
        assert_eq!(
            classify_rpc_error(
                "failed to fetch codex rate limits: GET https://chatgpt.com/backend-api/wham/usage failed: 401 Unauthorized; body=secret"
            ),
            (SubscriptionUsageFailureCode::UpstreamAuth, Some(401))
        );
        assert_eq!(
            classify_rpc_error("GET https://127.0.0.1:443/wham/usage failed: 403 Forbidden"),
            (SubscriptionUsageFailureCode::UpstreamAuth, Some(403))
        );
        assert_eq!(
            classify_rpc_error("GET https://chatgpt.com/wham/usage failed: 429 Too Many Requests"),
            (SubscriptionUsageFailureCode::UpstreamRateLimited, Some(429))
        );
        assert_eq!(
            classify_rpc_error(
                "GET https://chatgpt.com/wham/usage failed: 503 Service Unavailable"
            ),
            (SubscriptionUsageFailureCode::UpstreamUnavailable, Some(503))
        );
        assert_eq!(
            classify_rpc_error("Decode error for https://chatgpt.com/wham/usage: missing field"),
            (SubscriptionUsageFailureCode::ProtocolError, None)
        );
        assert_eq!(
            classify_rpc_error("error sending request for url (https://chatgpt.com/wham/usage)"),
            (SubscriptionUsageFailureCode::UpstreamUnavailable, None)
        );
        assert_eq!(
            classify_rpc_error("Connection refused while contacting upstream"),
            (SubscriptionUsageFailureCode::UpstreamUnavailable, None)
        );
        assert_eq!(
            classify_rpc_error("something else entirely"),
            (SubscriptionUsageFailureCode::RpcError, None)
        );
        // Untrusted response bodies and serde decode diagnostics must never spoof
        // HTTP status codes or transport error categories.
        assert_eq!(
            classify_rpc_error(
                "failed to fetch codex rate limits: Decode error for https://chatgpt.com/backend-api/wham/usage: expected value at line 1 column 1; content-type=text/html; body=login failed: 401"
            ),
            (SubscriptionUsageFailureCode::ProtocolError, None)
        );
        assert_eq!(
            classify_rpc_error(
                "failed to fetch codex rate limits: Decode error for https://chatgpt.com/backend-api/wham/usage: invalid type: string \"failed: 401\", expected struct RateLimitStatusDetails; content-type=application/json; body={\"rate_limit\":\"failed: 401\"}"
            ),
            (SubscriptionUsageFailureCode::ProtocolError, None)
        );
        assert_eq!(
            classify_rpc_error(
                "unclassified rpc failure; content-type=text/plain; body=failed: 429 timed out connection"
            ),
            (SubscriptionUsageFailureCode::RpcError, None)
        );
    }

    #[test]
    fn exact_duration_match_takes_precedence_over_live_positional_non_standard_window() {
        let raw = RawRateLimitsResponse {
            rate_limits: RawRateLimitSnapshot {
                primary: Some(RawRateLimitWindow {
                    used_percent: Some(50.0),
                    window_duration_mins: Some(1440), // non-standard 24h, live
                    resets_at: Some(1_800_500_000),
                }),
                secondary: Some(RawRateLimitWindow {
                    used_percent: Some(25.0),
                    window_duration_mins: Some(300), // exact 5h, expired
                    resets_at: Some(1_798_000_000),
                }),
                credits: None,
                plan_type: Some("pro".to_string()),
            },
            rate_limit_reset_credits: None,
        };

        let snapshot = map_rate_limits_response(raw, true, 1_799_000_000);
        let usage = snapshot.usage.unwrap();
        let five_hour = usage.five_hour.unwrap();
        assert_eq!(five_hour.window_seconds, Some(FIVE_HOUR_SECONDS));
        assert_eq!(five_hour.used_percent, Some(25.0));
        assert!(usage.weekly.is_none());
    }

    #[test]
    fn normalizes_negative_zero_used_percent_and_rejects_null_rate_limits() {
        let mapped = map_window(RawRateLimitWindow {
            used_percent: Some(-0.0),
            window_duration_mins: Some(300),
            resets_at: Some(1_800_000_000),
        })
        .unwrap();
        let used = mapped.window.used_percent.unwrap();
        assert_eq!(used, 0.0);
        assert!(!used.is_sign_negative());
        assert_eq!(mapped.window.remaining_percent, Some(100.0));

        assert!(serde_json::from_str::<RawRateLimitsResponse>(r#"{"rateLimits":null}"#).is_err());
        assert!(serde_json::from_str::<RawRateLimitsResponse>(r#"{}"#).is_err());
    }
}
