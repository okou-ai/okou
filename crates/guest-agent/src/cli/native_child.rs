//! Ownership of the native stdio child, its group identity, and exit notifier.

use std::io;
use std::process::ExitStatus;
use std::time::Duration;

use tokio::process::Child;

use super::child_exit_notifier::{
    ChildExitNotifier, child_exited_without_reaping, wait_for_child_exit_without_reaping,
};
use super::process_group::ChildProcessGroup;

pub(super) struct NativeChild {
    child: Option<Child>,
    exit_notifier: Option<ChildExitNotifier>,
}

#[derive(Debug)]
pub(super) enum NativeChildExitError {
    MissingPid,
    Notifier(io::Error),
    Poll(io::Error),
}

impl NativeChild {
    /// The child must be spawned as the leader of its own process group.
    pub(super) fn new(child: Child, exit_notifier: Option<ChildExitNotifier>) -> Self {
        Self {
            child: Some(child),
            exit_notifier,
        }
    }

    pub(super) fn is_owned(&self) -> bool {
        self.child.is_some()
    }

    pub(super) fn id(&self) -> Option<u32> {
        self.child.as_ref().and_then(Child::id)
    }

    /// Check for exit without reaping. None means there is no owned child PID.
    pub(super) fn try_observe_exit(&self) -> io::Result<Option<bool>> {
        self.id().map(child_exited_without_reaping).transpose()
    }

    /// Wait for exit without reaping. Report a notifier error so the caller
    /// can choose when to retry with the non-reaping poll.
    pub(super) async fn observe_exit(&self) -> Result<(), NativeChildExitError> {
        if let Some(notifier) = &self.exit_notifier {
            return notifier
                .wait_for_exit()
                .await
                .map_err(NativeChildExitError::Notifier);
        }
        let child_id = self.id().ok_or(NativeChildExitError::MissingPid)?;
        wait_for_child_exit_without_reaping(child_id)
            .await
            .map_err(NativeChildExitError::Poll)
    }

    pub(super) fn disable_exit_notifier(&mut self) {
        self.exit_notifier = None;
    }

    pub(super) fn kill_group(&self) {
        if let Some(group) = self.process_group() {
            group.sigkill();
        }
    }

    /// Signal the group while its leader is still owned and wait for retirement.
    pub(super) async fn terminate(&mut self, timeout: Duration) -> io::Result<bool> {
        if let Some(group) = self.process_group() {
            group.sigterm();
            group.sigkill();
        }
        self.wait_with_timeout(timeout).await
    }

    pub(super) async fn wait_with_timeout(&mut self, timeout: Duration) -> io::Result<bool> {
        if !self.is_owned() {
            return Ok(true);
        }
        match tokio::time::timeout(timeout, self.wait()).await {
            Ok(result) => result.map(|_| true),
            Err(_) => Ok(false),
        }
    }

    /// Kill descendants before reaping the already observed group leader.
    pub(super) async fn reap_observed_exit(&mut self) -> io::Result<Option<ExitStatus>> {
        self.kill_group();
        self.wait().await
    }

    // Cancelling the wait retains the handles. Only a returned wait result
    // retires them, after attempting group cleanup on error.
    async fn wait(&mut self) -> io::Result<Option<ExitStatus>> {
        let Some(child) = self.child.as_mut() else {
            return Ok(None);
        };
        let result = child.wait().await;
        if result.is_err() {
            self.kill_group();
        }
        self.exit_notifier = None;
        self.child = None;
        result.map(Some)
    }

    fn process_group(&self) -> Option<ChildProcessGroup> {
        self.child
            .as_ref()
            .and_then(ChildProcessGroup::from_group_leader_child)
    }
}

#[cfg(test)]
mod tests {
    use std::future::ready;
    use std::process::Stdio;

    use tokio::process::Command;

    use super::*;

    #[tokio::test]
    async fn interrupted_wait_retains_child_until_reap() {
        let mut child = Command::new("/bin/sh")
            .args(["-c", "IFS= read -r line"])
            .stdin(Stdio::piped())
            .process_group(0)
            .kill_on_drop(true)
            .spawn()
            .expect("spawn a child waiting for stdin");
        let stdin = child.stdin.take().expect("piped stdin");
        let pid = child.id().expect("running child");
        let notifier = ChildExitNotifier::open(&child).ok();
        let had_notifier = notifier.is_some();
        let mut child = NativeChild::new(child, notifier);

        // The open pipe keeps the child alive while the wait is cancelled.
        let timeout = Duration::from_secs(5);
        tokio::select! {
            biased;
            result = child.wait_with_timeout(timeout) => panic!("live child wait returned {result:?}"),
            () = ready(()) => {}
        }
        assert_eq!(child.id(), Some(pid));
        assert!(!child.wait_with_timeout(Duration::ZERO).await.unwrap());
        assert_eq!(child.id(), Some(pid));
        assert_eq!(child.exit_notifier.is_some(), had_notifier);

        drop(stdin);
        assert!(child.wait_with_timeout(timeout).await.unwrap());
        assert!(!child.is_owned());
        assert!(child.exit_notifier.is_none());
    }
}
