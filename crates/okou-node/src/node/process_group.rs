//! Shared POSIX process-group lifecycle guard for `okou-node`.
//!
//! Encapsulates `setsid(2)` (and optional `TIOCSCTTY`) session setup, atomic
//! PGID tracking that clears immediately once the child is reaped, signal
//! delivery via the crate's single audited `libc::killpg` call site, and
//! bounded `SIGTERM -> grace -> SIGKILL` (or `SIGHUP -> grace -> SIGKILL`)
//! teardown.

use std::io;
use std::os::unix::process::CommandExt;
use std::process::ExitStatus;
use std::sync::Arc;
use std::sync::atomic::{AtomicI32, Ordering};
use std::time::Duration;

use tokio::process::{Child, ChildStderr, ChildStdin, ChildStdout, Command};

const _: () = assert!(std::mem::size_of::<libc::pid_t>() == std::mem::size_of::<i32>());

/// Signals that `okou-node` may deliver to a managed process group.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ProcessSignal {
    Int,
    Term,
    Kill,
    Hup,
}

impl ProcessSignal {
    /// Parses a `svc:exec` `SIGNAL` frame payload (`INT`, `TERM`, or `KILL`).
    pub(crate) fn parse_exec(name: &str) -> Option<Self> {
        match name {
            "INT" => Some(Self::Int),
            "TERM" => Some(Self::Term),
            "KILL" => Some(Self::Kill),
            _ => None,
        }
    }

    fn as_raw(self) -> libc::c_int {
        match self {
            Self::Int => libc::SIGINT,
            Self::Term => libc::SIGTERM,
            Self::Kill => libc::SIGKILL,
            Self::Hup => libc::SIGHUP,
        }
    }
}

/// POSIX session setup applied between `fork(2)` and `exec(3)`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SessionSetup {
    /// Starts a new session and process group (`setsid(2)`).
    NewSession,
    /// Starts a new session (`setsid(2)`) and attaches stdin (fd 0) as the
    /// controlling terminal (`ioctl(0, TIOCSCTTY, 0)`).
    ControllingTerminal,
}

/// Teardown behavior when a [`ManagedProcessGroup`] is dropped before its
/// child has been reaped.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum DropPolicy {
    /// Sends `SIGKILL` to the active process group on drop and lets Tokio reap
    /// the orphaned child (`kill_on_drop(true)`).
    KillGroup,
    /// Leaves the child and its process group running on drop (detached jobs).
    Detach,
}

/// Shared handle to a spawned child's process group ID.
///
/// The stored PGID is cleared to `0` as soon as the owning
/// [`ManagedProcessGroup`] reaps the child or is dropped, turning late signals
/// from concurrent tasks into safe no-ops rather than targeting a reused PID.
#[derive(Debug, Clone)]
pub(crate) struct ProcessGroupHandle {
    pgid: Arc<AtomicI32>,
}

impl ProcessGroupHandle {
    fn from_raw_pgid(pgid: libc::pid_t) -> Self {
        let stored = if pgid > 0 { pgid } else { 0 };
        Self {
            pgid: Arc::new(AtomicI32::new(stored)),
        }
    }

    fn from_child_id(id: Option<u32>) -> Self {
        let pgid = id
            .and_then(|pid| libc::pid_t::try_from(pid).ok())
            .unwrap_or(0);
        Self::from_raw_pgid(pgid)
    }

    /// Returns the active positive process group ID, or `None` once cleared or
    /// when invalid.
    pub(crate) fn pgid(&self) -> Option<libc::pid_t> {
        let raw = self.pgid.load(Ordering::Acquire);
        (raw > 0).then_some(raw)
    }

    /// Sends `signal` to the active process group if it has not been reaped.
    ///
    /// Returns `true` when `killpg(2)` succeeds (`0`) and `false` when the
    /// PGID has already been cleared/rejected or `killpg(2)` fails.
    pub(crate) fn signal(&self, signal: ProcessSignal) -> bool {
        let Some(pgid) = self.pgid() else {
            return false;
        };
        // SAFETY: `pgid` is strictly positive (never `0` or `-1`) and belongs
        // to a child session created with `setsid(2)`; `ManagedProcessGroup`
        // clears it immediately on reap or drop to prevent post-reap reuse.
        unsafe { libc::killpg(pgid, signal.as_raw()) == 0 }
    }

    fn clear(&self) {
        self.pgid.store(0, Ordering::Release);
    }
}

/// Owns a spawned child process and its POSIX process group lifecycle.
pub(crate) struct ManagedProcessGroup {
    child: Child,
    handle: ProcessGroupHandle,
    drop_policy: DropPolicy,
}

impl ManagedProcessGroup {
    /// Configures POSIX session isolation and spawns `command`.
    ///
    /// Callers must not configure [`CommandExt::process_group`] on `command`:
    /// calling `setpgid(0, 0)` before `pre_exec` causes `setsid(2)` to fail
    /// with `EPERM`.
    pub(crate) fn spawn(
        mut command: std::process::Command,
        session: SessionSetup,
        drop_policy: DropPolicy,
    ) -> io::Result<Self> {
        // SAFETY: This closure runs between `fork(2)` and `exec(3)` and calls
        // only async-signal-safe syscalls (`setsid(2)` and, for
        // `ControllingTerminal`, `ioctl(2)` with `TIOCSCTTY`) plus `errno`
        // lookup via `io::Error::last_os_error()`.
        unsafe {
            command.pre_exec(move || {
                if libc::setsid() < 0 {
                    return Err(io::Error::last_os_error());
                }
                if matches!(session, SessionSetup::ControllingTerminal)
                    && libc::ioctl(0, libc::TIOCSCTTY as _, 0) < 0
                {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let mut command = Command::from(command);
        command.kill_on_drop(matches!(drop_policy, DropPolicy::KillGroup));
        let child = command.spawn()?;
        let handle = ProcessGroupHandle::from_child_id(child.id());
        Ok(Self {
            child,
            handle,
            drop_policy,
        })
    }

    /// Returns the OS process ID of the session leader while unreaped.
    pub(crate) fn id(&self) -> Option<u32> {
        self.child.id()
    }

    /// Returns a cloneable handle for signaling the active process group.
    pub(crate) fn handle(&self) -> ProcessGroupHandle {
        self.handle.clone()
    }

    pub(crate) fn take_stdin(&mut self) -> Option<ChildStdin> {
        self.child.stdin.take()
    }

    pub(crate) fn take_stdout(&mut self) -> Option<ChildStdout> {
        self.child.stdout.take()
    }

    pub(crate) fn take_stderr(&mut self) -> Option<ChildStderr> {
        self.child.stderr.take()
    }

    /// Sends `signal` to the active process group if it has not been reaped.
    pub(crate) fn signal(&self, signal: ProcessSignal) -> bool {
        self.handle.signal(signal)
    }

    /// Waits for the session leader to exit and clears the stored PGID
    /// immediately upon reaping. Cancellation-safe for use in `tokio::select!`.
    pub(crate) async fn wait(&mut self) -> io::Result<ExitStatus> {
        let result = self.child.wait().await;
        if result.is_ok() || self.child.id().is_none() {
            self.handle.clear();
        }
        result
    }

    /// Immediately sends `SIGKILL` to the active process group and waits for
    /// the session leader to be reaped, clearing the stored PGID.
    pub(crate) async fn kill_and_wait(&mut self) -> io::Result<ExitStatus> {
        let signaled = self.signal(ProcessSignal::Kill);
        if !signaled && self.handle.pgid().is_some() {
            let _ = self.child.start_kill();
        }
        self.wait().await
    }

    /// Sends `initial` to the active process group, waits up to `grace` for
    /// the leader to exit, and escalates to `SIGKILL` before reaping.
    pub(crate) async fn terminate_with(
        &mut self,
        initial: ProcessSignal,
        grace: Duration,
    ) -> io::Result<ExitStatus> {
        self.signal(initial);
        match tokio::time::timeout(grace, self.wait()).await {
            Ok(result) => result,
            Err(_) => self.kill_and_wait().await,
        }
    }

    /// Gracefully stops the process group with `SIGTERM`, escalating to
    /// `SIGKILL` after `grace`, and waits until the leader is reaped.
    pub(crate) async fn terminate(&mut self, grace: Duration) -> io::Result<ExitStatus> {
        self.terminate_with(ProcessSignal::Term, grace).await
    }
}

impl Drop for ManagedProcessGroup {
    fn drop(&mut self) {
        if matches!(self.drop_policy, DropPolicy::KillGroup) {
            self.signal(ProcessSignal::Kill);
        }
        self.handle.clear();
    }
}

#[cfg(test)]
mod tests {
    use std::os::unix::process::ExitStatusExt;
    use std::process::Stdio;
    use std::time::Duration;

    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

    use super::{DropPolicy, ManagedProcessGroup, ProcessGroupHandle, ProcessSignal, SessionSetup};

    fn process_alive(pid: libc::pid_t) -> bool {
        // SAFETY: signal 0 only probes whether the process exists.
        if unsafe { libc::kill(pid, 0) } != 0 {
            return false;
        }
        std::fs::read_to_string(format!("/proc/{pid}/stat")).map_or(true, |stat| {
            !stat
                .rsplit(')')
                .next()
                .is_some_and(|rest| rest.trim_start().starts_with('Z'))
        })
    }

    async fn wait_for_exit(pid: libc::pid_t) -> bool {
        for _ in 0..60 {
            if !process_alive(pid) {
                return true;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        !process_alive(pid)
    }

    /// Best-effort cleanup for a test process if an assertion panics before
    /// exit is observed. Disarmed once `wait_for_exit` succeeds so it never
    /// signals an already-exited (potentially reused) PID.
    struct KillOnUnwind(Option<libc::pid_t>);

    impl KillOnUnwind {
        fn new(pid: libc::pid_t) -> Self {
            Self((pid > 0).then_some(pid))
        }

        fn disarm(&mut self) {
            self.0 = None;
        }
    }

    impl Drop for KillOnUnwind {
        fn drop(&mut self) {
            if let Some(pid) = self.0.take() {
                // SAFETY: armed only while `pid` has not yet been confirmed exited.
                unsafe {
                    libc::kill(pid, libc::SIGKILL);
                }
            }
        }
    }

    #[test]
    fn parse_exec_accepts_only_exec_signals() {
        assert_eq!(ProcessSignal::parse_exec("INT"), Some(ProcessSignal::Int));
        assert_eq!(ProcessSignal::parse_exec("TERM"), Some(ProcessSignal::Term));
        assert_eq!(ProcessSignal::parse_exec("KILL"), Some(ProcessSignal::Kill));
        assert_eq!(ProcessSignal::parse_exec("HUP"), None);
        assert_eq!(ProcessSignal::parse_exec("term"), None);
        assert_eq!(ProcessSignal::parse_exec(""), None);
        assert_eq!(ProcessSignal::parse_exec("9"), None);
    }

    #[test]
    fn handle_rejects_non_positive_pgids_and_treats_signal_as_noop() {
        for invalid in [0, -1, -42, libc::pid_t::MIN] {
            let handle = ProcessGroupHandle::from_raw_pgid(invalid);
            assert_eq!(handle.pgid(), None, "pgid {invalid} must be rejected");
            assert!(!handle.signal(ProcessSignal::Term));
            assert!(!handle.signal(ProcessSignal::Kill));
        }

        let missing = ProcessGroupHandle::from_child_id(None);
        assert_eq!(missing.pgid(), None);
        assert!(!missing.signal(ProcessSignal::Int));

        let overflow = ProcessGroupHandle::from_child_id(Some(u32::MAX));
        assert_eq!(overflow.pgid(), None);
        assert!(!overflow.signal(ProcessSignal::Term));

        let valid = ProcessGroupHandle::from_raw_pgid(12345);
        assert_eq!(valid.pgid(), Some(12345));
        valid.clear();
        assert_eq!(valid.pgid(), None);
        assert!(!valid.signal(ProcessSignal::Term));
    }

    #[tokio::test]
    async fn wait_clears_pgid_immediately_and_post_reap_signal_is_noop() {
        let mut command = std::process::Command::new("/bin/sh");
        command
            .args(["-c", "exit 0"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let pid = group.id().unwrap();
        let handle = group.handle();
        assert_eq!(handle.pgid(), libc::pid_t::try_from(pid).ok());

        let status = group.wait().await.unwrap();
        assert!(status.success());

        // `group` is still alive here, verifying `wait()` (not `Drop`) cleared
        // the stored PGID.
        assert_eq!(handle.pgid(), None);
        assert_eq!(group.handle().pgid(), None);
        assert!(!group.signal(ProcessSignal::Term));
        assert!(!handle.signal(ProcessSignal::Kill));
    }

    #[tokio::test]
    async fn terminate_escalates_sigterm_to_sigkill_and_cleans_up_background_child_holding_stdout()
    {
        let mut command = std::process::Command::new("/bin/sh");
        // Both leader and background child inherit `SIGTERM = SIG_IGN` and keep
        // stdout open; `terminate` must escalate after the grace period, kill
        // the whole process group, close stdout, and clear the stored PGID.
        command
            .args([
                "-c",
                "trap '' TERM; sleep 30 & bg=$!; printf 'READY %s\\n' \"$bg\"; while :; do sleep 1; done",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let handle = group.handle();
        let mut stdout = BufReader::new(group.take_stdout().unwrap());
        let mut line = String::new();
        tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line))
            .await
            .expect("timed out waiting for READY line")
            .unwrap();
        let bg_pid: libc::pid_t = line
            .trim()
            .strip_prefix("READY ")
            .expect("missing READY prefix")
            .parse()
            .unwrap();
        let mut bg_cleanup = KillOnUnwind::new(bg_pid);
        assert!(process_alive(bg_pid));

        let status = tokio::time::timeout(
            Duration::from_secs(5),
            group.terminate(Duration::from_millis(150)),
        )
        .await
        .expect("terminate should escalate and return promptly")
        .unwrap();
        assert_eq!(status.signal(), Some(libc::SIGKILL));
        assert_eq!(handle.pgid(), None);
        assert!(!handle.signal(ProcessSignal::Term));

        // Background child held stdout open; EOF proves it was killed too.
        let mut remaining = Vec::new();
        tokio::time::timeout(Duration::from_secs(3), stdout.read_to_end(&mut remaining))
            .await
            .expect("stdout should reach EOF once background child is killed")
            .unwrap();
        let bg_exited = wait_for_exit(bg_pid).await;
        if bg_exited {
            bg_cleanup.disarm();
        }
        assert!(
            bg_exited,
            "background descendant {bg_pid} survived SIGKILL escalation"
        );
    }

    #[tokio::test]
    async fn terminate_with_sighup_stops_process_group_and_clears_pgid() {
        let mut command = std::process::Command::new("/bin/sh");
        command
            .args(["-c", "printf 'READY\\n'; exec sleep 30"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        // The test runner may inherit `SIGHUP = SIG_IGN` from a background
        // supervisor, which non-interactive POSIX shells cannot reset; restore
        // `SIG_DFL` in the child so this test deterministically verifies
        // `SIGHUP` delivery before the grace deadline.
        // SAFETY: `signal(2)` is async-signal-safe between `fork(2)` and `exec(3)`.
        unsafe {
            std::os::unix::process::CommandExt::pre_exec(&mut command, || {
                libc::signal(libc::SIGHUP, libc::SIG_DFL);
                Ok(())
            });
        }
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let handle = group.handle();
        let mut stdout = BufReader::new(group.take_stdout().unwrap());
        let mut line = String::new();
        tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line))
            .await
            .expect("timed out waiting for READY line")
            .unwrap();
        assert_eq!(line.trim(), "READY");

        let status = tokio::time::timeout(
            Duration::from_secs(5),
            group.terminate_with(ProcessSignal::Hup, Duration::from_secs(2)),
        )
        .await
        .expect("SIGHUP teardown should complete before grace deadline")
        .unwrap();
        assert_eq!(status.signal(), Some(libc::SIGHUP));
        assert_eq!(handle.pgid(), None);
        assert!(!handle.signal(ProcessSignal::Hup));
    }

    #[tokio::test]
    async fn kill_group_drop_policy_kills_process_group_and_background_child() {
        let mut command = std::process::Command::new("/bin/sh");
        command
            .args(["-c", "sleep 30 & bg=$!; printf 'READY %s\\n' \"$bg\"; wait"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let handle = group.handle();
        let leader_pgid = handle.pgid().unwrap();
        let mut stdout = BufReader::new(group.take_stdout().unwrap());
        let mut line = String::new();
        tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line))
            .await
            .expect("timed out waiting for READY line")
            .unwrap();
        let bg_pid: libc::pid_t = line
            .trim()
            .strip_prefix("READY ")
            .expect("missing READY prefix")
            .parse()
            .unwrap();
        let mut bg_cleanup = KillOnUnwind::new(bg_pid);

        drop(group);
        assert_eq!(handle.pgid(), None);

        let mut remaining = Vec::new();
        tokio::time::timeout(Duration::from_secs(3), stdout.read_to_end(&mut remaining))
            .await
            .expect("stdout should reach EOF after KillGroup drop")
            .unwrap();
        assert!(
            wait_for_exit(leader_pgid).await,
            "session leader {leader_pgid} survived KillGroup drop"
        );
        let bg_exited = wait_for_exit(bg_pid).await;
        if bg_exited {
            bg_cleanup.disarm();
        }
        assert!(
            bg_exited,
            "background descendant {bg_pid} survived KillGroup drop"
        );
    }

    #[tokio::test]
    async fn detach_drop_policy_leaves_process_running_on_drop() {
        let mut command = std::process::Command::new("/bin/sh");
        command
            .args([
                "-c",
                "printf 'READY\\n'; IFS= read -r token && printf 'ALIVE %s\\n' \"$token\"",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::Detach)
                .unwrap();
        let handle = group.handle();
        let pgid = handle.pgid().unwrap();
        let mut cleanup = KillOnUnwind::new(pgid);
        let mut stdin = group.take_stdin().unwrap();
        let mut stdout = BufReader::new(group.take_stdout().unwrap());
        let mut line = String::new();
        tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line))
            .await
            .expect("timed out waiting for READY line")
            .unwrap();
        assert_eq!(line.trim(), "READY");

        drop(group);
        assert_eq!(handle.pgid(), None);

        // Drive an observable round-trip over stdin/stdout to prove the
        // detached process is still alive after drop without a fixed sleep or
        // `/proc`-only zombie checks.
        stdin.write_all(b"ping\n").await.unwrap();
        stdin.flush().await.unwrap();
        line.clear();
        tokio::time::timeout(Duration::from_secs(5), stdout.read_line(&mut line))
            .await
            .expect("detached process should respond after DropPolicy::Detach")
            .unwrap();
        assert_eq!(line.trim(), "ALIVE ping");

        // Let the detached shell exit cleanly and be reaped by Tokio's orphan queue.
        let mut remaining = Vec::new();
        tokio::time::timeout(Duration::from_secs(3), stdout.read_to_end(&mut remaining))
            .await
            .expect("detached shell should exit after responding")
            .unwrap();
        let exited = wait_for_exit(pgid).await;
        if exited {
            cleanup.disarm();
        }
        assert!(exited, "detached shell {pgid} did not exit cleanly");
    }
}
