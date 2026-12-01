//! Passive procfs checks for physical retirement of an owned child.

use std::io;

use crate::process::{ProcessStatRead, read_process_stat_checked};

/// The recorded child generation's relationship to the PID's current stat.
#[derive(Debug, Eq, PartialEq)]
pub enum ChildReapObservation {
    Missing,
    Reused,
    Original { state: char },
}

impl ChildReapObservation {
    /// Return whether the original generation disappeared from procfs.
    pub fn is_reaped(&self) -> bool {
        matches!(self, Self::Missing | Self::Reused)
    }
}

/// Read the recorded PID once. A matching zombie still belongs to its reaper.
pub async fn observe_child_reap(pid: u32, starttime: u64) -> io::Result<ChildReapObservation> {
    classify_child_reap(pid, starttime, read_process_stat_checked(pid).await)
}

/// Assert physical reaping at a boundary that already joined child cleanup.
pub async fn assert_child_reaped(component: &str, pid: u32, starttime: u64) {
    let observation = observe_child_reap(pid, starttime)
        .await
        .unwrap_or_else(|error| panic!("{component} child cleanup: {error}"));
    assert!(
        observation.is_reaped(),
        "{component} child pid {pid} with start time {starttime} was not reaped: {observation:?}"
    );
}

fn classify_child_reap(
    pid: u32,
    starttime: u64,
    observation: ProcessStatRead,
) -> io::Result<ChildReapObservation> {
    match observation {
        ProcessStatRead::Missing => Ok(ChildReapObservation::Missing),
        ProcessStatRead::Found(stat) if stat.starttime != starttime => {
            Ok(ChildReapObservation::Reused)
        }
        ProcessStatRead::Found(stat) => Ok(ChildReapObservation::Original { state: stat.state }),
        // Linux may lose the task between opening stat and reading it.
        ProcessStatRead::Unreadable(error) if error.raw_os_error() == Some(libc::ESRCH) => {
            Ok(ChildReapObservation::Missing)
        }
        ProcessStatRead::Unreadable(error) => Err(io::Error::new(
            error.kind(),
            format!("failed to read /proc/{pid}/stat: {error}"),
        )),
        ProcessStatRead::Invalid => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("failed to parse /proc/{pid}/stat"),
        )),
    }
}

#[cfg(test)]
mod tests;
