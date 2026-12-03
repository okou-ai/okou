use std::io;
use std::os::unix::process::ExitStatusExt;
use std::process::{Child as StandardChild, ChildStderr, ChildStdin, ChildStdout, ExitStatus};

use rustix::io::Errno;
use rustix::process::{Pid, Signal, WaitOptions, kill_process, kill_process_group, waitpid};

enum ChildBackend {
    Standard {
        child: StandardChild,
        reaped: bool,
    },
    Direct {
        pid: Pid,
        status: Option<ExitStatus>,
    },
}

/// Owns the direct child until the operation's common wait path reaps it.
pub struct Child {
    backend: ChildBackend,
    pub stdin: Option<ChildStdin>,
    pub stdout: Option<ChildStdout>,
    pub stderr: Option<ChildStderr>,
}

impl From<StandardChild> for Child {
    fn from(mut child: StandardChild) -> Self {
        Self {
            stdin: child.stdin.take(),
            stdout: child.stdout.take(),
            stderr: child.stderr.take(),
            backend: ChildBackend::Standard {
                child,
                reaped: false,
            },
        }
    }
}

impl Child {
    /// The caller transfers a freshly created, unreaped child PID.
    pub(crate) fn direct(pid: Pid) -> Self {
        Self {
            backend: ChildBackend::Direct { pid, status: None },
            stdin: None,
            stdout: None,
            stderr: None,
        }
    }

    pub fn id(&self) -> u32 {
        self.pid().as_raw_pid() as u32
    }

    fn pid(&self) -> Pid {
        match &self.backend {
            ChildBackend::Standard { child, .. } => Pid::from_child(child),
            ChildBackend::Direct { pid, .. } => *pid,
        }
    }

    pub fn kill(&mut self) -> io::Result<()> {
        match &mut self.backend {
            ChildBackend::Standard { child, .. } => child.kill(),
            ChildBackend::Direct {
                status: Some(_), ..
            } => Ok(()),
            ChildBackend::Direct { pid, status: None } => {
                kill_process(*pid, Signal::KILL).map_err(Into::into)
            }
        }
    }

    pub fn wait(&mut self) -> io::Result<ExitStatus> {
        // The wrapper owns stdin even for the standard backend.
        drop(self.stdin.take());
        match &mut self.backend {
            ChildBackend::Standard { child, reaped } => {
                let result = child.wait();
                *reaped |= result.is_ok();
                result
            }
            ChildBackend::Direct { pid, status } => {
                reap_direct(*pid, status, WaitOptions::empty())?.ok_or_else(|| {
                    io::Error::other("blocking child wait returned without exit status")
                })
            }
        }
    }

    pub fn is_reaped(&self) -> bool {
        match &self.backend {
            ChildBackend::Standard { reaped, .. } => *reaped,
            ChildBackend::Direct { status, .. } => status.is_some(),
        }
    }

    pub fn try_wait(&mut self) -> io::Result<Option<ExitStatus>> {
        match &mut self.backend {
            ChildBackend::Standard { child, reaped } => {
                let result = child.try_wait();
                *reaped |= matches!(&result, Ok(Some(_)));
                result
            }
            ChildBackend::Direct { pid, status } => reap_direct(*pid, status, WaitOptions::NOHANG),
        }
    }

    /// Signal a child and its intended process group while the PID is owned.
    /// Returns whether cleanup had an unreaped child to signal.
    pub(crate) fn request_owned_group_kill(&mut self) -> bool {
        if self.is_reaped() {
            return false;
        }
        let _ = kill_process_group(self.pid(), Signal::KILL);
        // A pending launch may still be establishing its own process group.
        let _ = self.kill();
        true
    }

    pub fn kill_and_reap(mut self) -> io::Result<ExitStatus> {
        self.request_owned_group_kill();
        self.wait()
    }
}

/// Owns a child until a successful handoff.
///
/// A failed handoff reaps synchronously before the caller can release resources
/// tied to the child, such as its placement cgroup.
pub(super) struct ChildReapGuard(Option<Child>);

impl ChildReapGuard {
    pub(super) fn new(child: Child) -> Self {
        Self(Some(child))
    }

    #[cfg(feature = "tokio")]
    pub(super) fn as_mut(&mut self) -> Option<&mut Child> {
        self.0.as_mut()
    }

    pub(super) fn take(&mut self) -> Option<Child> {
        self.0.take()
    }
}

impl Drop for ChildReapGuard {
    fn drop(&mut self) {
        if let Some(child) = self.take() {
            let _ = child.kill_and_reap();
        }
    }
}

fn reap_direct(
    pid: Pid,
    status: &mut Option<ExitStatus>,
    options: WaitOptions,
) -> io::Result<Option<ExitStatus>> {
    if status.is_some() {
        return Ok(*status);
    }
    loop {
        match waitpid(Some(pid), options) {
            Ok(Some((_, waited))) => {
                let exit = ExitStatus::from_raw(waited.as_raw());
                *status = Some(exit);
                return Ok(Some(exit));
            }
            Ok(None) => return Ok(None),
            Err(Errno::INTR) => {}
            Err(error) => return Err(error.into()),
        }
    }
}

#[cfg(test)]
mod tests;
