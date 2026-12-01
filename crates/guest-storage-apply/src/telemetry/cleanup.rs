//! Bounded attribution for synchronous stale-path cleanup before downloads.
//!
//! `reason` buckets requested plan entries, not removed files. Wall rows expose
//! CPU-clock availability in `outcome`; CPU rows exist only for measured samples
//! and their `duration_ms` is thread CPU time, not wall latency. Zero is a valid
//! measured duration. Missing/backwards clock samples never fabricate a zero.
//!
//! Capture the observation before recording the overall cleanup measurement.
//! This keeps diagnostic writes out of both cleanup timers.

use guest_telemetry::telemetry::{SandboxOpDimensions, record_sandbox_op_with_dimensions};
use std::io;
use std::time::{Duration, Instant};

pub(super) const WALL_ACTION: &str = "guest_storage_apply_stale_cleanup";
pub(super) const CPU_ACTION: &str = "guest_storage_apply_stale_cleanup_cpu";

pub(crate) struct CleanupObservation {
    wall: Duration,
    cpu: Option<Duration>,
    requested: usize,
    success: bool,
}

impl CleanupObservation {
    pub(crate) fn measure(
        requested: usize,
        cleanup: impl FnOnce() -> io::Result<()>,
    ) -> (Self, io::Result<()>) {
        let started = Instant::now();
        let cpu_started = thread_cpu_time();
        let result = cleanup();
        let cpu = cpu_elapsed(cpu_started, thread_cpu_time());
        let observation = Self {
            wall: started.elapsed(),
            cpu,
            requested,
            success: result.is_ok(),
        };
        (observation, result)
    }

    pub(crate) fn record(&self) {
        let reason = Some(requested_bucket(self.requested));
        record_sandbox_op_with_dimensions(
            WALL_ACTION,
            self.wall,
            self.success,
            None,
            SandboxOpDimensions {
                outcome: Some(if self.cpu.is_some() {
                    "cpu_measured"
                } else {
                    "cpu_unavailable"
                }),
                reason,
            },
        );
        if let Some(cpu) = self.cpu {
            record_sandbox_op_with_dimensions(
                CPU_ACTION,
                cpu,
                self.success,
                None,
                SandboxOpDimensions {
                    outcome: None,
                    reason,
                },
            );
        }
    }
}

fn requested_bucket(count: usize) -> &'static str {
    match count {
        0 => "requested_0",
        1 => "requested_1",
        2 => "requested_2",
        3 | 4 => "requested_3_4",
        5..=8 => "requested_5_8",
        9..=16 => "requested_9_16",
        _ => "requested_17_plus",
    }
}

fn cpu_elapsed(start: Option<Duration>, end: Option<Duration>) -> Option<Duration> {
    end?.checked_sub(start?)
}

fn thread_cpu_time() -> Option<Duration> {
    // Cleanup is synchronous and has not started download workers, so measure
    // only the calling thread.
    let time = nix::time::clock_gettime(nix::time::ClockId::CLOCK_THREAD_CPUTIME_ID).ok()?;
    Some(Duration::new(
        time.tv_sec().try_into().ok()?,
        time.tv_nsec().try_into().ok()?,
    ))
}

#[cfg(test)]
mod tests;
