use std::io::Write;
use std::process::{Command, Stdio};

use rustix::process::{WaitId, WaitIdOptions, waitid};

use super::*;

#[test]
fn direct_child_wait_modes_reuse_the_reaped_status() {
    for poll in [false, true] {
        let mut process = Command::new("/bin/sh")
            .args([
                "-c",
                r#"read -r line && test "$line" = go && exit 23; exit 42"#,
            ])
            .stdin(Stdio::piped())
            .spawn()
            .unwrap();
        let pid = Pid::from_child(&process);
        let mut child = Child::direct(pid);
        child.stdin = process.stdin.take();
        // Dropping the standard wrapper transfers wait custody to the direct owner.
        drop(process);

        let before_exit = child.try_wait();
        let reaped_before_exit = child.is_reaped();
        child.stdin.as_mut().unwrap().write_all(b"go\n").unwrap();
        let status = if poll {
            let observed = waitid(
                WaitId::Pid(pid),
                WaitIdOptions::EXITED | WaitIdOptions::NOWAIT,
            );
            let first_poll = child.try_wait();
            assert!(observed.unwrap().is_some());
            first_poll.unwrap().unwrap()
        } else {
            child.wait().unwrap()
        };

        assert!(before_exit.unwrap().is_none());
        assert!(!reaped_before_exit);
        assert_eq!(status.code(), Some(23));
        assert!(child.is_reaped());
        assert_eq!(child.stdin.is_some(), poll);
        assert!(matches!(
            waitpid(Some(pid), WaitOptions::NOHANG),
            Err(Errno::CHILD)
        ));
        assert_eq!(child.wait().unwrap(), status);
        assert_eq!(child.try_wait().unwrap(), Some(status));
    }
}
