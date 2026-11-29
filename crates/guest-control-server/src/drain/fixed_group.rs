//! Own bounded capture for a standard child that leads its process group.

use std::io;
use std::os::fd::OwnedFd;
use std::process::Child;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::time::Duration;

use super::{BoundedDrainHandle, BoundedDrainResult, DrainCancellation};
use crate::process::kill_and_reap_child;
use crate::wait::{WaitOutcome, collect_bounded_output, wait_for_helper_with_group_cleanup};

pub(crate) enum FixedGroupOutputError {
    MissingStdout,
    MissingStderr,
    StartStdout(io::Error),
    StartStderr(io::Error),
}

/// Controls drain cancellation when the child wait reports an exit.
pub(crate) enum FixedGroupDrainPolicy {
    /// Allow the bounded collector to finish reading.
    DrainAfterExit,
    /// Cancel readers early if the connection has closed by the end of the wait.
    CancelOnDisconnect,
}

pub(crate) struct FixedGroupOutput {
    child: Child,
    drains: [BoundedDrainHandle; 2],
    done_rx: mpsc::Receiver<()>,
    cancel: Arc<DrainCancellation>,
}

impl FixedGroupOutput {
    /// Start capture for an unreaped child that leads its own process group.
    /// On failure, reap the child group and retire any drain that started.
    pub(crate) fn start(
        child: Child,
        cancel: Arc<DrainCancellation>,
        specs: [(usize, &'static str); 2],
    ) -> Result<Self, FixedGroupOutputError> {
        Self::start_with(child, cancel, specs, BoundedDrainHandle::spawn)
    }

    fn start_with(
        mut child: Child,
        cancel: Arc<DrainCancellation>,
        [(stdout_limit, stdout_name), (stderr_limit, stderr_name)]: [(usize, &'static str); 2],
        mut spawn: impl FnMut(
            OwnedFd,
            usize,
            Arc<DrainCancellation>,
            mpsc::Sender<()>,
            &'static str,
        ) -> io::Result<BoundedDrainHandle>,
    ) -> Result<Self, FixedGroupOutputError> {
        let Some(stdout) = child.stdout.take() else {
            kill_and_reap_child(child);
            return Err(FixedGroupOutputError::MissingStdout);
        };
        let Some(stderr) = child.stderr.take() else {
            drop(stdout);
            kill_and_reap_child(child);
            return Err(FixedGroupOutputError::MissingStderr);
        };

        let (done_tx, done_rx) = mpsc::channel();
        let stdout_drain = match spawn(
            stdout.into(),
            stdout_limit,
            Arc::clone(&cancel),
            done_tx.clone(),
            stdout_name,
        ) {
            Ok(drain) => drain,
            Err(error) => {
                drop(stderr);
                kill_and_reap_child(child);
                return Err(FixedGroupOutputError::StartStdout(error));
            }
        };
        let stderr_drain = match spawn(
            stderr.into(),
            stderr_limit,
            Arc::clone(&cancel),
            done_tx.clone(),
            stderr_name,
        ) {
            Ok(drain) => drain,
            Err(error) => {
                cancel.cancel();
                kill_and_reap_child(child);
                drop(done_tx);
                let _ = stdout_drain.join();
                return Err(FixedGroupOutputError::StartStderr(error));
            }
        };
        drop(done_tx);
        Ok(Self {
            child,
            drains: [stdout_drain, stderr_drain],
            done_rx,
            cancel,
        })
    }

    pub(crate) fn child_id(&self) -> u32 {
        self.child.id()
    }

    /// Reap the child and join both readers before returning their output.
    pub(crate) fn wait_and_collect(
        self,
        timeout_ms: u32,
        connection_cancel: &AtomicBool,
        drain_deadline: Duration,
        policy: FixedGroupDrainPolicy,
    ) -> (WaitOutcome, [BoundedDrainResult; 2]) {
        let Self {
            child,
            drains,
            done_rx,
            cancel,
        } = self;
        let outcome = wait_for_helper_with_group_cleanup(child, timeout_ms, connection_cancel);
        let disconnected = matches!(policy, FixedGroupDrainPolicy::CancelOnDisconnect)
            && connection_cancel.load(Ordering::Acquire);
        if !matches!(outcome, WaitOutcome::Exited(_)) || disconnected {
            cancel.cancel();
        }
        let output = collect_bounded_output(drains, &done_rx, &cancel, drain_deadline);
        (outcome, output)
    }
}

#[cfg(test)]
mod tests;
