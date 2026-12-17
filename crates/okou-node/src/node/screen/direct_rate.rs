//! Direct video has no frame ACKs. Use half-second receiver samples to
//! adjust the encoder within the capture mode's original bitrate budget.
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::time::{Duration, Instant};

const UNKNOWN: u16 = u16::MAX;
const FLOOR: u64 = 1_000_000;

pub(super) struct Sample {
    loss_per_mille: u16,
    jitter_ms: u16,
    buffer_ms: u16,
    decode_ms: u16,
}

impl Sample {
    pub(super) async fn read(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<Self> {
        let sample = Self {
            loss_per_mille: reader.read_u16().await?,
            jitter_ms: reader.read_u16().await?,
            buffer_ms: reader.read_u16().await?,
            decode_ms: reader.read_u16().await?,
        };
        if sample.loss_per_mille > 1000 && sample.loss_per_mille != UNKNOWN {
            return Err(super::invalid());
        }
        Ok(sample)
    }

    fn pressure(&self) -> bool {
        // Decode time by itself can be high on a slow client even on a
        // healthy path. Only use it when pictures also spend time queued.
        (20..UNKNOWN).contains(&self.loss_per_mille)
            || (25..UNKNOWN).contains(&self.jitter_ms)
            || (60..UNKNOWN).contains(&self.buffer_ms)
            || ((25..UNKNOWN).contains(&self.buffer_ms) && (20..UNKNOWN).contains(&self.decode_ms))
    }

    fn healthy(&self) -> bool {
        self.loss_per_mille < 5
            && self.buffer_ms < 25
            && (self.jitter_ms == UNKNOWN || self.jitter_ms < 10)
            && (self.decode_ms == UNKNOWN || self.decode_ms < 16)
    }
}

pub(super) struct DirectRate {
    ceiling: u64,
    target: u64,
    last: Option<Instant>,
    congested: u8,
    healthy: u8,
}

impl DirectRate {
    pub(super) fn new((width, height): super::Size) -> Self {
        let ceiling = if u32::from(width) * u32::from(height) > 1920 * 1080 {
            50_000_000
        } else {
            16_000_000
        };
        Self {
            ceiling,
            target: ceiling,
            last: None,
            congested: 0,
            healthy: 0,
        }
    }

    pub(super) fn observe(&mut self, sample: Sample, now: Instant) -> Option<u64> {
        if let Some(last) = self.last {
            let elapsed = now.duration_since(last);
            if elapsed < Duration::from_millis(400) {
                return None;
            }
            // A static desktop can go silent. Don't join streaks across a pause.
            if elapsed > Duration::from_secs(2) {
                self.congested = 0;
                self.healthy = 0;
            }
        }
        self.last = Some(now);
        self.congested = if sample.pressure() {
            self.congested + 1
        } else {
            0
        };
        self.healthy = if sample.healthy() {
            self.healthy + 1
        } else {
            0
        };
        let next = if self.congested >= 2 {
            self.congested = 0;
            (self.target * 7 / 10).max(FLOOR)
        } else if self.healthy >= 5 {
            self.healthy = 0;
            (self.target + self.target / 10 + 250_000).min(self.ceiling)
        } else {
            return None;
        };
        let previous = std::mem::replace(&mut self.target, next);
        (next != previous).then_some(next)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn report(loss_per_mille: u16, buffer_ms: u16) -> Sample {
        Sample {
            loss_per_mille,
            jitter_ms: 2,
            buffer_ms,
            decode_ms: 3,
        }
    }

    #[test]
    fn requires_sustained_pressure_and_recovers_more_slowly_than_it_cuts() {
        let mut rate = DirectRate::new((1920, 1080));
        let start = Instant::now();
        let mut sample = |ms, loss, buffer| {
            rate.observe(report(loss, buffer), start + Duration::from_millis(ms))
        };
        assert_eq!(sample(0, 30, 10), None);
        assert_eq!(sample(5, 30, 10), None);
        assert_eq!(sample(500, 0, 8), None);
        assert_eq!(sample(1000, 0, 80), None);
        assert_eq!(sample(1500, 30, 40), Some(11_200_000));
        for n in 1..5 {
            assert_eq!(sample(1500 + n * 500, 0, 8), None);
        }
        assert_eq!(sample(4000, 0, 8), Some(12_570_000));
        assert_eq!(sample(4500, 0, 65), None);
        assert_eq!(sample(9000, 0, 65), None);
        for n in 1..10 {
            assert_eq!(sample(9000 + n * 500, UNKNOWN, UNKNOWN), None);
        }
    }

    #[test]
    fn bounds_encoder_targets_during_prolonged_loss_and_recovery() {
        let mut rate = DirectRate::new((3840, 2160));
        let mut now = Instant::now();
        for (loss, target) in [(120, FLOOR), (0, 50_000_000)] {
            for _ in 0..250 {
                now += Duration::from_millis(500);
                if let Some(bps) = rate.observe(report(loss, 5), now) {
                    assert!((FLOOR..=50_000_000).contains(&bps));
                }
            }
            assert_eq!(rate.target, target);
        }
    }
}
