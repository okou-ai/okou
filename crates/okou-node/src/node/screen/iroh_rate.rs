//! Video admission for the existing OKS2 stream. The shared iroh connection
//! owns transport delivery, congestion control and path selection.
use super::MAX_PENDING;
use std::time::Duration;

use iroh::endpoint::{Connection, PathId, PathStats};
use tokio::sync::watch;
use tokio::time::Instant;

const FPS: u32 = 60;
const FLOOR: u32 = 300_000;
const PROBE_INTERVAL: Duration = Duration::from_millis(1350);
const RETEST: Duration = Duration::from_millis(130);
const CONFIRM: Duration = Duration::from_millis(950);

pub(super) struct IrohRate {
    connection: Connection,
    budget: Budget,
    last_grant: Instant,
    awaiting_grant: bool,
    probes: Option<watch::Sender<Instant>>,
}

impl IrohRate {
    pub(super) fn new(connection: Connection, size: super::Size) -> Self {
        let mut rate = Self {
            connection,
            budget: Budget::new(size),
            last_grant: Instant::now(),
            awaiting_grant: false,
            probes: None,
        };
        rate.sample();
        rate
    }

    pub(super) fn reset(&mut self, size: super::Size) {
        self.budget = Budget::new(size);
        self.last_grant = Instant::now();
        self.awaiting_grant = false;
        self.sample();
        if let Some(probes) = &self.probes {
            probes.send_replace(self.last_grant + PROBE_INTERVAL);
        }
    }

    pub(super) fn enable_probes(&mut self) -> watch::Receiver<Instant> {
        let (tx, mut rx) = watch::channel(Instant::now() + PROBE_INTERVAL);
        rx.mark_changed();
        self.probes = Some(tx);
        rx
    }

    pub(super) fn measured(&mut self, bytes: u32, micros: u32) {
        let now = Instant::now();
        let delay = self.budget.delivery(bytes, micros, now);
        if let Some(probes) = &self.probes {
            probes.send_replace(now + delay);
        }
    }

    fn sample(&mut self) {
        let paths = self.connection.paths();
        if let Some(path) = paths.iter().find(|path| path.is_selected()) {
            self.budget.observe(path.id(), path.stats());
        }
    }

    pub(super) fn decoded(&mut self) -> Option<u32> {
        // A large startup key frame is not representative of ordinary traffic.
        let previous = self.budget.bitrate;
        self.sample();
        self.budget.first_decoded = true;
        (previous != self.budget.bitrate).then_some(self.budget.bitrate)
    }

    pub(super) fn frame_sent(&mut self) {
        self.awaiting_grant = true;
    }

    pub(super) async fn grant(&mut self, pending: usize) {
        if !self.awaiting_grant || pending >= self.budget.window() {
            return std::future::pending().await;
        }
        // The capture source already runs at display cadence on a clear path.
        if self.budget.fps < FPS {
            let interval = Duration::from_secs(1) / self.budget.fps;
            tokio::time::sleep_until(self.last_grant + interval).await;
        }
        self.awaiting_grant = false;
        self.last_grant = Instant::now();
    }
}

struct Budget {
    path: Option<PathId>,
    base: Duration,
    min: u32,
    peak: u32,
    bitrate: u32,
    fps: u32,
    first_decoded: bool,
    low: Option<(Instant, u32)>,
    ceiling: Option<(Instant, u32)>,
}

impl Budget {
    fn new((width, height): super::Size) -> Self {
        let (min, peak) = if u32::from(width) * u32::from(height) > 1920 * 1080 {
            (6_400_000, 15_200_000)
        } else {
            (3_000_000, 7_125_000)
        };
        Self {
            path: None,
            base: Duration::MAX,
            min,
            peak,
            bitrate: 6_000_000,
            fps: FPS,
            first_decoded: false,
            low: None,
            ceiling: None,
        }
    }

    fn window(&self) -> usize {
        if !self.first_decoded || self.path.is_none() {
            return 1;
        }
        let frames = (self.base.as_micros() * u128::from(self.fps)).div_ceil(1_000_000);
        (frames + 1).min(MAX_PENDING as u128) as usize
    }

    // Buffered reads are not link speed. Require two independent low
    // samples before temporarily narrowing the transport-derived budget.
    fn delivery(&mut self, bytes: u32, micros: u32, now: Instant) -> Duration {
        let previous = self.low.take();
        if micros == 0 {
            return PROBE_INTERVAL;
        }
        let rate = u64::from(bytes) * 8_000_000 / u64::from(micros);
        if rate >= 90_000_000 {
            return PROBE_INTERVAL;
        }
        let rate = rate as u32;
        if rate >= self.peak {
            self.ceiling = None;
            return PROBE_INTERVAL;
        }
        if let Some((time, first)) = previous
            && now.duration_since(time) <= CONFIRM
        {
            self.ceiling = Some((now + 2 * PROBE_INTERVAL, first.max(rate)));
            return PROBE_INTERVAL;
        }
        self.low = Some((now, rate));
        RETEST
    }

    fn observe(&mut self, id: PathId, stats: PathStats) {
        let rtt = stats.rtt;
        if rtt.is_zero() {
            return;
        }
        if self.path != Some(id) {
            self.low = None;
            self.ceiling = None;
            self.path = Some(id);
            self.base = rtt;
        }
        self.base = self.base.min(rtt);
        if !self.first_decoded {
            return;
        }

        // Allow at most one shared Cubic window per RTT. Charge excess RTT
        // to the time spent delivering a picture at the source frame rate.
        let window = u128::from(stats.cwnd) * 8_000_000 / rtt.as_micros().max(1);
        let extra = (rtt - self.base).as_micros();
        let limit = u128::from(self.peak) * 1_000_000 / (1_000_000 + extra * u128::from(FPS));
        let mut usable = limit.min(window) as u32;
        if let Some((expiry, rate)) = self.ceiling
            && Instant::now() < expiry
        {
            usable = usable.min(rate);
        }

        // Below the preferred range, reduce both the encoder target and
        // cadence by one picture per period, at most one in two.
        let capacity = usable.max(FLOOR);
        let demand = capacity.clamp(self.min, self.peak).min(2 * capacity);
        let cut = demand.saturating_sub(usable).min(demand - FLOOR);
        let target = if cut * 100 > demand {
            let period = (demand / cut).max(2);
            self.fps = (FPS * (period - 1) + period / 2) / period;
            demand - demand / period
        } else {
            self.fps = FPS;
            demand
        };
        if target * 100 <= self.bitrate * 95 || target * 100 >= self.bitrate * 110 {
            self.bitrate = target;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stats(ms: u64, bytes: u64) -> PathStats {
        let mut stats = PathStats::default();
        stats.rtt = Duration::from_millis(ms);
        stats.cwnd = bytes;
        stats
    }

    #[test]
    fn only_confirmed_delivery_samples_narrow_the_paths_budget() {
        let mut budget = Budget::new((1920, 1080));
        budget.first_decoded = true;
        budget.observe(PathId::ZERO, stats(20, 100_000));
        let now = Instant::now();
        // 25 kB in 50 ms is 4 Mbps. A delayed or buffered read cannot confirm it.
        assert_eq!(budget.delivery(25_000, 50_000, now), RETEST);
        assert_eq!(
            budget.delivery(25_000, 50_000, now + PROBE_INTERVAL),
            RETEST
        );
        assert_eq!(
            budget.delivery(25_000, 0, now + PROBE_INTERVAL + RETEST),
            PROBE_INTERVAL
        );
        assert!(budget.ceiling.is_none());
        let later = now + 2 * PROBE_INTERVAL;
        assert_eq!(budget.delivery(25_000, 50_000, later), RETEST);
        assert_eq!(
            budget.delivery(25_000, 40_000, later + RETEST),
            PROBE_INTERVAL
        );
        budget.observe(PathId::ZERO, stats(20, 100_000));
        assert_eq!(budget.bitrate, 5_000_000);
        budget.observe(PathId::MAX, stats(20, 100_000));
        assert_eq!(budget.bitrate, budget.peak);
    }

    #[test]
    fn startup_and_path_changes_use_the_selected_paths_own_latency() {
        let mut budget = Budget::new((2560, 1440));
        budget.observe(PathId::ZERO, stats(2, 1_000_000));
        assert_eq!(budget.window(), 1);
        assert_eq!(budget.bitrate, 6_000_000);
        budget.first_decoded = true;
        assert_eq!(budget.window(), 2);
        budget.observe(PathId::MAX, stats(120, 1_000_000));
        assert_eq!(budget.window(), MAX_PENDING);
        assert_eq!(budget.bitrate, 15_200_000);
        assert_eq!(budget.fps, 60);
    }

    #[test]
    fn queue_growth_reduces_work_before_encoding_and_recovers() {
        let mut budget = Budget::new((1920, 1080));
        budget.observe(PathId::ZERO, stats(40, 100_000));
        budget.first_decoded = true;
        budget.observe(PathId::ZERO, stats(40, 100_000));
        assert_eq!(
            (budget.bitrate, budget.fps, budget.window()),
            (7_125_000, 60, 4)
        );
        budget.observe(PathId::ZERO, stats(90, 100_000));
        assert_eq!(
            (budget.bitrate, budget.fps, budget.window()),
            (1_500_000, 30, 3)
        );
        budget.observe(PathId::ZERO, stats(40, 100_000));
        assert_eq!(
            (budget.bitrate, budget.fps, budget.window()),
            (7_125_000, 60, 4)
        );
    }

    #[test]
    fn window_limits_bitrate_and_small_estimate_changes_do_not_retune() {
        let mut budget = Budget::new((1920, 1080));
        budget.first_decoded = true;
        for (bytes, target) in [
            (50_000, 5_000_000),
            (48_000, 5_000_000),
            (54_000, 5_000_000),
            (55_000, 5_500_000),
            (1_000, 300_000),
        ] {
            budget.observe(PathId::ZERO, stats(80, bytes));
            assert_eq!(budget.bitrate, target);
        }
    }
}
