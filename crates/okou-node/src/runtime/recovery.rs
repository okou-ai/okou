use std::time::Duration;

use semver::Version;
use tokio::time::Instant;

use crate::api::ApiError;
use crate::update::RecoveryUpdate;

pub(super) const FIRST_BACKOFF: Duration = Duration::from_secs(5);
pub(super) const MAX_BACKOFF: Duration = Duration::from_secs(300);
pub(super) const STABLE_WINDOW: Duration = Duration::from_secs(60);
pub(super) const OFFLINE_WATCHDOG: Duration = Duration::from_secs(300);
pub(super) const UNHEALTHY_UPDATE_THRESHOLD: Duration = Duration::from_secs(300);
pub(super) const MIN_COOLDOWN: Duration = Duration::from_secs(900);
pub(super) const MAX_COOLDOWN: Duration = Duration::from_secs(1800);
pub(super) const MIN_AUTH_BACKOFF: Duration = Duration::from_secs(900);
pub(super) const MAX_AUTH_BACKOFF: Duration = Duration::from_secs(1800);

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) enum FailureKind {
    UpgradeRequired(String),
    AccessConflict,
    AuthorityRejected,
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Failure {
    pub kind: FailureKind,
    pub message: String,
}

impl Failure {
    pub(super) fn from_host(err: ApiError) -> Self {
        let message = err.to_string();
        match err {
            ApiError::UpgradeRequired {
                minimum_supported_version,
            } => Self::upgrade_required(minimum_supported_version, message),
            ApiError::Unauthorized
            | ApiError::ServiceEnrollmentUnavailable
            | ApiError::ConnectionInvalid
            | ApiError::Http { status: 409, .. } => Self::authority_rejected(message),
            _ => Self::other(message),
        }
    }

    pub(super) fn from_access(err: ApiError) -> Option<Self> {
        match err {
            ApiError::ConnectionInvalid | ApiError::Http { status: 409, .. } => {
                Some(Self::access_conflict(err.to_string()))
            }
            ApiError::Forbidden => Some(Self::authority_rejected(err.to_string())),
            ApiError::Unauthorized | ApiError::UpgradeRequired { .. } => Some(Self::from_host(err)),
            _ => None,
        }
    }

    pub(super) fn upgrade_required(minimum: String, message: impl Into<String>) -> Self {
        Self {
            kind: FailureKind::UpgradeRequired(minimum),
            message: message.into(),
        }
    }

    pub(super) fn access_conflict(message: impl Into<String>) -> Self {
        Self {
            kind: FailureKind::AccessConflict,
            message: message.into(),
        }
    }

    pub(super) fn authority_rejected(message: impl Into<String>) -> Self {
        Self {
            kind: FailureKind::AuthorityRejected,
            message: message.into(),
        }
    }

    pub(super) fn other(message: impl Into<String>) -> Self {
        Self {
            kind: FailureKind::Other,
            message: message.into(),
        }
    }
}

pub(super) fn record_withdrawal_error(failure: Option<&mut Failure>, err: ApiError) {
    let unauthorized = matches!(err, ApiError::Unauthorized);
    let withdrawal = Failure::from_host(err);
    let replace = failure.filter(|previous| match previous.kind {
        FailureKind::Other => withdrawal.kind == FailureKind::AuthorityRejected,
        // A second 409 can refer to the same stale endpoint. Only a 401
        // rules out re-registering to discover a required upgrade.
        FailureKind::AccessConflict => unauthorized,
        FailureKind::UpgradeRequired(_) | FailureKind::AuthorityRejected => false,
    });
    if let Some(previous) = replace {
        *previous = withdrawal;
    } else {
        tracing::warn!(error = %withdrawal.message, "Failed to report host stop");
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct UpdateCheck {
    pub minimum: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Decision {
    pub update_check: Option<UpdateCheck>,
    pub delay: Duration,
}

pub(super) struct RecoveryState {
    unhealthy_since: Option<Instant>,
    next_backoff: Duration,
    next_update_check: Option<Instant>,
    failed_version: Option<Version>,
    access_conflict_retried: bool,
}

impl RecoveryState {
    pub(super) fn new(now: Instant) -> Self {
        Self {
            unhealthy_since: Some(now),
            next_backoff: FIRST_BACKOFF,
            next_update_check: None,
            failed_version: None,
            access_conflict_retried: false,
        }
    }

    /// Reset unhealthy tracking and retry backoff only after sustained online attachment.
    pub(super) fn mark_stable(&mut self) {
        self.unhealthy_since = None;
        self.next_backoff = FIRST_BACKOFF;
        self.access_conflict_retried = false;
    }

    /// Record the start of an unhealthy/offline window if not already unhealthy.
    pub(super) fn mark_unhealthy(&mut self, now: Instant) {
        self.unhealthy_since.get_or_insert(now);
    }

    pub(super) fn failed_version(&self) -> Option<&Version> {
        self.failed_version.as_ref()
    }

    pub(super) fn on_failure(&mut self, now: Instant, kind: FailureKind) -> Decision {
        let since = *self.unhealthy_since.get_or_insert(now);
        let sustained_unhealthy =
            now.saturating_duration_since(since) >= UNHEALTHY_UPDATE_THRESHOLD;
        let cooldown_elapsed = self.next_update_check.is_none_or(|next| now >= next);

        match kind {
            FailureKind::UpgradeRequired(minimum) => Decision {
                update_check: Some(UpdateCheck {
                    minimum: Some(minimum),
                }),
                delay: self.advance_normal_backoff(),
            },
            FailureKind::AccessConflict if !self.access_conflict_retried => {
                self.access_conflict_retried = true;
                Decision {
                    update_check: None,
                    delay: Duration::ZERO,
                }
            }
            FailureKind::AccessConflict | FailureKind::AuthorityRejected => Decision {
                update_check: (sustained_unhealthy && cooldown_elapsed)
                    .then_some(UpdateCheck { minimum: None }),
                delay: jitter_range(MIN_AUTH_BACKOFF, MAX_AUTH_BACKOFF),
            },
            FailureKind::Other => Decision {
                update_check: (sustained_unhealthy && cooldown_elapsed)
                    .then_some(UpdateCheck { minimum: None }),
                delay: self.advance_normal_backoff(),
            },
        }
    }

    pub(super) fn record_update_result(&mut self, now: Instant, result: &RecoveryUpdate) {
        match result {
            RecoveryUpdate::Installed | RecoveryUpdate::Cancelled => {}
            RecoveryUpdate::Failed(Some(version)) => {
                self.failed_version = Some(version.clone());
                self.next_update_check = Some(now + jitter_range(MIN_COOLDOWN, MAX_COOLDOWN));
            }
            RecoveryUpdate::Failed(None)
            | RecoveryUpdate::UpToDate
            | RecoveryUpdate::AlreadyFailed
            | RecoveryUpdate::Unmanaged => {
                self.next_update_check = Some(now + jitter_range(MIN_COOLDOWN, MAX_COOLDOWN));
            }
        }
    }

    fn advance_normal_backoff(&mut self) -> Duration {
        let base = self.next_backoff;
        self.next_backoff = base.saturating_mul(2).min(MAX_BACKOFF);
        jitter_backoff(base)
    }
}

fn random_unit() -> f64 {
    let (value, _) = uuid::Uuid::new_v4().as_u64_pair();
    (value >> 11) as f64 / ((1u64 << 53) as f64)
}

fn jitter_backoff(base: Duration) -> Duration {
    let factor = 0.8 + 0.2 * random_unit();
    base.mul_f64(factor)
}

fn jitter_range(min: Duration, max: Duration) -> Duration {
    let span = max.saturating_sub(min);
    min + span.mul_f64(random_unit())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn single_transient_failure_does_not_check_for_updates() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        let decision = state.on_failure(start + Duration::from_secs(1), FailureKind::Other);
        assert_eq!(decision.update_check, None);
        assert!(decision.delay >= FIRST_BACKOFF.mul_f64(0.8));
        assert!(decision.delay <= FIRST_BACKOFF);
    }

    #[tokio::test(start_paused = true)]
    async fn short_lived_connections_do_not_reset_unhealthy_timer_or_backoff() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);

        let mut now = start;
        let expected_bases = [5u64, 10, 20, 40, 80, 160, 300, 300];
        let mut saw_update_check = false;
        for base in expected_bases {
            let decision = state.on_failure(now, FailureKind::Other);
            let min = Duration::from_secs(base).mul_f64(0.8);
            let max = Duration::from_secs(base);
            assert!(
                decision.delay >= min && decision.delay <= max,
                "delay {:?} outside [{min:?}, {max:?}]",
                decision.delay
            );
            if now.saturating_duration_since(start) < UNHEALTHY_UPDATE_THRESHOLD {
                assert_eq!(decision.update_check, None);
            } else {
                assert_eq!(decision.update_check, Some(UpdateCheck { minimum: None }));
                saw_update_check = true;
                break;
            }
            // Simulate reconnecting for 30s (< STABLE_WINDOW) without calling mark_stable.
            now += decision.delay + Duration::from_secs(30);
        }
        assert!(saw_update_check);
    }

    #[tokio::test(start_paused = true)]
    async fn stable_window_resets_backoff_unhealthy_timer_and_access_conflict() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        let _ = state.on_failure(start, FailureKind::Other);
        let _ = state.on_failure(start + Duration::from_secs(10), FailureKind::AccessConflict);

        state.mark_stable();

        let later = start + Duration::from_secs(600);
        let decision = state.on_failure(later, FailureKind::Other);
        assert_eq!(decision.update_check, None);
        assert!(decision.delay >= FIRST_BACKOFF.mul_f64(0.8));
        assert!(decision.delay <= FIRST_BACKOFF);

        // First AccessConflict after stability gets one prompt retry again.
        let conflict =
            state.on_failure(later + Duration::from_secs(5), FailureKind::AccessConflict);
        assert_eq!(conflict.delay, Duration::ZERO);
        assert_eq!(conflict.update_check, None);
    }

    #[tokio::test(start_paused = true)]
    async fn access_conflict_retries_promptly_once_then_enters_long_backoff() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        state.mark_stable();

        let mut conflict = Failure::from_access(ApiError::ConnectionInvalid).unwrap();
        record_withdrawal_error(Some(&mut conflict), ApiError::ConnectionInvalid);
        let first = state.on_failure(start, conflict.kind);
        assert_eq!(first.delay, Duration::ZERO);
        assert_eq!(first.update_check, None);

        // If the prompt retry surfaces HTTP 426, it checks for an update immediately.
        let upgrade = state.on_failure(
            start + Duration::from_secs(1),
            FailureKind::UpgradeRequired("2.0.0".into()),
        );
        assert_eq!(
            upgrade.update_check,
            Some(UpdateCheck {
                minimum: Some("2.0.0".into())
            })
        );
        assert!(upgrade.delay >= FIRST_BACKOFF.mul_f64(0.8));
        assert!(upgrade.delay <= FIRST_BACKOFF);

        // A second AccessConflict without stability enters 15-30m long backoff.
        let second = state.on_failure(start + Duration::from_secs(2), FailureKind::AccessConflict);
        assert!(second.delay >= MIN_AUTH_BACKOFF && second.delay <= MAX_AUTH_BACKOFF);
        assert_eq!(second.update_check, None);
    }

    #[test]
    fn withdrawal_401_preserves_a_required_upgrade() {
        let mut failure = Failure::from_host(ApiError::UpgradeRequired {
            minimum_supported_version: "2.5.0".into(),
        });
        record_withdrawal_error(Some(&mut failure), ApiError::Unauthorized);
        let now = Instant::now();
        let decision = RecoveryState::new(now).on_failure(now, failure.kind);
        assert_eq!(
            decision.update_check.unwrap().minimum.as_deref(),
            Some("2.5.0")
        );
    }

    #[tokio::test(start_paused = true)]
    async fn authority_rejected_uses_long_backoff_and_checks_update_after_threshold() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        state.mark_stable();

        let first = state.on_failure(start, FailureKind::AuthorityRejected);
        assert_eq!(first.update_check, None);
        assert!(first.delay >= MIN_AUTH_BACKOFF && first.delay <= MAX_AUTH_BACKOFF);

        let after_threshold = start + UNHEALTHY_UPDATE_THRESHOLD;
        let second = state.on_failure(after_threshold, FailureKind::AuthorityRejected);
        assert_eq!(second.update_check, Some(UpdateCheck { minimum: None }));
        assert!(second.delay >= MIN_AUTH_BACKOFF && second.delay <= MAX_AUTH_BACKOFF);
    }

    #[tokio::test(start_paused = true)]
    async fn update_cooldown_and_failed_version_deduplication_work() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        let at_threshold = start + UNHEALTHY_UPDATE_THRESHOLD;

        let first = state.on_failure(at_threshold, FailureKind::Other);
        assert_eq!(first.update_check, Some(UpdateCheck { minimum: None }));

        let bad = Version::new(9, 0, 0);
        state.record_update_result(at_threshold, &RecoveryUpdate::Failed(Some(bad.clone())));
        assert_eq!(state.failed_version(), Some(&bad));

        // Within MIN_COOLDOWN, non-426 failures skip manifest checks.
        let during_cooldown = state.on_failure(
            at_threshold + MIN_COOLDOWN - Duration::from_secs(1),
            FailureKind::Other,
        );
        assert_eq!(during_cooldown.update_check, None);

        // After MAX_COOLDOWN, manifest checks resume while failed_version stays tracked.
        let after_cooldown = state.on_failure(at_threshold + MAX_COOLDOWN, FailureKind::Other);
        assert_eq!(
            after_cooldown.update_check,
            Some(UpdateCheck { minimum: None })
        );
        assert_eq!(state.failed_version(), Some(&bad));

        // A subsequent higher failing version replaces failed_version.
        let higher = Version::new(9, 0, 1);
        state.record_update_result(
            at_threshold + MAX_COOLDOWN,
            &RecoveryUpdate::Failed(Some(higher.clone())),
        );
        assert_eq!(state.failed_version(), Some(&higher));
    }

    #[tokio::test(start_paused = true)]
    async fn offline_window_started_before_watchdog_counts_toward_update_threshold() {
        let start = Instant::now();
        let mut state = RecoveryState::new(start);
        state.mark_stable();

        let disconnected_at = start + Duration::from_secs(120);
        state.mark_unhealthy(disconnected_at);

        let watchdog_at = disconnected_at + OFFLINE_WATCHDOG;
        let decision = state.on_failure(watchdog_at, FailureKind::Other);
        assert_eq!(decision.update_check, Some(UpdateCheck { minimum: None }));
    }
}
