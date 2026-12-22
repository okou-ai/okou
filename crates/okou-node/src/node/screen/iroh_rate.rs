//! Video admission for the existing OKS2 stream. The shared iroh connection
//! owns transport delivery, congestion control and path selection.
use super::MAX_PENDING;
use std::time::Duration;

use iroh::endpoint::{Connection, PathId, PathStats};
use tokio::time::Instant;

const FPS: u32 = 60;
const FLOOR: u32 = 300_000;

pub(super) struct IrohRate {
    connection: Connection,
    budget: Budget,
    last_grant: Instant,
    awaiting_grant: bool,
}

impl IrohRate {
    pub(super) fn new(connection: Connection, size: super::Size) -> Self {
        let mut rate = Self {
            connection,
            budget: Budget::new(size),
            last_grant: Instant::now(),
            awaiting_grant: false,
        };
        rate.sample();
        rate
    }

    pub(super) fn reset(&mut self, size: super::Size) {
        *self = Self::new(self.connection.clone(), size);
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
        }
    }

    fn window(&self) -> usize {
        if !self.first_decoded || self.path.is_none() {
            return 1;
        }
        let frames = (self.base.as_micros() * u128::from(self.fps)).div_ceil(1_000_000);
        (frames + 1).min(MAX_PENDING as u128) as usize
    }

    fn observe(&mut self, id: PathId, stats: PathStats) {
        let rtt = stats.rtt;
        if rtt.is_zero() {
            return;
        }
        if self.path != Some(id) {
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
        let usable = limit.min(window) as u32;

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
