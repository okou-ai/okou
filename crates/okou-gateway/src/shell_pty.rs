use std::ffi::CString;
use std::io;
use std::os::fd::RawFd;
use std::ptr;

pub const DEFAULT_SHELL_COLS: u16 = 120;
pub const DEFAULT_SHELL_ROWS: u16 = 40;

pub struct SpawnedPty {
    pub pid: libc::pid_t,
    pub terminal: RawFd,
    pub metadata: RawFd,
}

/// Spawn an interactive shell in a fresh PTY with a private metadata pipe on fd 3.
///
/// All heap allocations happen before `fork()` so the child only executes
/// async-signal-safe syscalls before `execve()`.
pub fn spawn_pty_shell(
    shell_path: &str,
    args: &[&str],
    cwd: &str,
    env: &[String],
) -> io::Result<SpawnedPty> {
    let c_shell = CString::new(shell_path)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "Shell path contains NUL byte"))?;
    let c_cwd = CString::new(cwd).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "Working directory contains NUL",
        )
    })?;

    let mut c_args: Vec<CString> = Vec::with_capacity(args.len() + 1);
    c_args.push(c_shell.clone());
    for arg in args {
        c_args.push(CString::new(*arg).map_err(|_| {
            io::Error::new(io::ErrorKind::InvalidInput, "Shell argument contains NUL")
        })?);
    }
    let mut arg_ptrs: Vec<*const libc::c_char> = c_args.iter().map(|s| s.as_ptr()).collect();
    arg_ptrs.push(ptr::null());

    let mut c_env: Vec<CString> = Vec::with_capacity(env.len());
    for entry in env {
        c_env.push(CString::new(entry.as_str()).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "Environment entry contains NUL",
            )
        })?);
    }
    let mut env_ptrs: Vec<*const libc::c_char> = c_env.iter().map(|s| s.as_ptr()).collect();
    env_ptrs.push(ptr::null());

    let mut events = [-1 as libc::c_int; 2];
    // SAFETY: valid 2-element array for pipe().
    if unsafe { libc::pipe(events.as_mut_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    set_cloexec(events[0]);
    set_cloexec(events[1]);

    let mut master: libc::c_int = -1;
    let mut slave: libc::c_int = -1;
    let mut winsize = libc::winsize {
        ws_row: DEFAULT_SHELL_ROWS,
        ws_col: DEFAULT_SHELL_COLS,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: valid pointers for openpty(); macOS expects `*mut winsize`, Linux `*const winsize`.
    if unsafe {
        libc::openpty(
            &mut master,
            &mut slave,
            ptr::null_mut(),
            ptr::null_mut(),
            ptr::from_mut(&mut winsize),
        )
    } != 0
    {
        let err = io::Error::last_os_error();
        close_fd(events[0]);
        close_fd(events[1]);
        return Err(err);
    }
    set_cloexec(master);
    set_cloexec(slave);

    // SAFETY: child only calls async-signal-safe libc functions until execve/_exit.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        let err = io::Error::last_os_error();
        close_fd(master);
        close_fd(slave);
        close_fd(events[0]);
        close_fd(events[1]);
        return Err(err);
    }

    if pid == 0 {
        // SAFETY: async-signal-safe child setup before execve.
        unsafe {
            libc::close(master);
            libc::close(events[0]);
            if libc::setsid() < 0 {
                libc::_exit(126);
            }
            #[cfg(target_os = "macos")]
            let tiocsctty: libc::c_ulong = libc::TIOCSCTTY as libc::c_ulong;
            #[cfg(not(target_os = "macos"))]
            let tiocsctty = libc::TIOCSCTTY;
            if libc::ioctl(slave, tiocsctty, 0) < 0 {
                libc::_exit(126);
            }
            if libc::dup2(slave, 0) < 0 || libc::dup2(slave, 1) < 0 || libc::dup2(slave, 2) < 0 {
                libc::_exit(126);
            }
            if slave > 2 {
                libc::close(slave);
            }
            if libc::dup2(events[1], 3) < 0 {
                libc::_exit(126);
            }
            if events[1] != 3 {
                libc::close(events[1]);
            }
            if libc::fcntl(3, libc::F_SETFD, 0) < 0 {
                libc::_exit(126);
            }
            if libc::chdir(c_cwd.as_ptr()) != 0 {
                libc::_exit(126);
            }
            let mut empty: libc::sigset_t = std::mem::zeroed();
            libc::sigemptyset(&mut empty);
            libc::sigprocmask(libc::SIG_SETMASK, &empty, ptr::null_mut());
            libc::execve(c_shell.as_ptr(), arg_ptrs.as_ptr(), env_ptrs.as_ptr());
            libc::_exit(127);
        }
    }

    close_fd(slave);
    close_fd(events[1]);
    set_nonblocking(master);
    set_nonblocking(events[0]);

    Ok(SpawnedPty {
        pid,
        terminal: master,
        metadata: events[0],
    })
}

pub enum ShellExitStatus {
    Running,
    Exited {
        code: Option<i32>,
        signal: Option<i32>,
    },
}

pub fn poll_shell_exit(pid: libc::pid_t) -> ShellExitStatus {
    let mut status: libc::c_int = 0;
    // SAFETY: waitpid with WNOHANG does not block.
    let result = unsafe { libc::waitpid(pid, &mut status, libc::WNOHANG) };
    if result == 0 {
        return ShellExitStatus::Running;
    }
    if result < 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::EINTR) {
            return ShellExitStatus::Running;
        }
        return ShellExitStatus::Exited {
            code: None,
            signal: None,
        };
    }
    let code = if libc::WIFEXITED(status) {
        Some(libc::WEXITSTATUS(status))
    } else {
        None
    };
    let signal = if libc::WIFSIGNALED(status) {
        Some(libc::WTERMSIG(status))
    } else {
        None
    };
    ShellExitStatus::Exited { code, signal }
}

/// Terminate all processes that still belong to this PTY session (`sid == pid`),
/// deliberately sparing detached descendants that called `setsid()` (such as `okou-gateway pipe-host`).
pub fn stop_shell_session(pid: libc::pid_t, terminal: Option<RawFd>, reaped: bool) {
    if pid > 0 {
        kill_session_members(pid);
    }
    if let Some(fd) = terminal {
        // SAFETY: tcgetpgrp on a valid PTY master fd.
        let foreground = unsafe { libc::tcgetpgrp(fd) };
        // SAFETY: getpgrp has no preconditions.
        let self_pgrp = unsafe { libc::getpgrp() };
        if foreground > 0 && foreground != self_pgrp {
            // SAFETY: send SIGKILL to foreground process group of the PTY.
            unsafe {
                libc::kill(-foreground, libc::SIGKILL);
            }
        }
    }
    if !reaped && pid > 0 {
        // SAFETY: terminate the shell leader and wait for it to be reaped.
        unsafe {
            libc::kill(-pid, libc::SIGHUP);
            libc::kill(pid, libc::SIGKILL);
            let mut status: libc::c_int = 0;
            while libc::waitpid(pid, &mut status, 0) < 0 {
                if io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
                    break;
                }
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn kill_session_members(session_id: libc::pid_t) {
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else {
            continue;
        };
        let Ok(candidate) = name_str.parse::<libc::pid_t>() else {
            continue;
        };
        if candidate <= 0 || candidate == session_id {
            continue;
        }
        let stat_path = format!("/proc/{candidate}/stat");
        let Ok(stat) = std::fs::read_to_string(&stat_path) else {
            continue;
        };
        if parse_linux_proc_sid(&stat) == Some(session_id) {
            // SAFETY: terminate member process belonging to this PTY session.
            unsafe {
                libc::kill(candidate, libc::SIGKILL);
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn parse_linux_proc_sid(stat: &str) -> Option<libc::pid_t> {
    // Format: `<pid> (<comm>) <state> <ppid> <pgrp> <session> ...`
    // `<comm>` may contain spaces and parentheses, so locate the last `)`.
    let after_comm = stat.rsplit_once(')')?.1;
    let mut fields = after_comm.split_whitespace();
    let _state = fields.next()?;
    let _ppid = fields.next()?;
    let _pgrp = fields.next()?;
    let sid = fields.next()?;
    sid.parse::<libc::pid_t>().ok()
}

#[cfg(target_os = "macos")]
fn kill_session_members(session_id: libc::pid_t) {
    unsafe extern "C" {
        fn proc_listallpids(buffer: *mut libc::c_void, buffersize: libc::c_int) -> libc::c_int;
    }
    // SAFETY: NULL buffer queries process count.
    let capacity = unsafe { proc_listallpids(ptr::null_mut(), 0) };
    if capacity <= 0 {
        return;
    }
    let len = (capacity as usize).saturating_add(128);
    let mut members = vec![0 as libc::pid_t; len];
    let byte_len = (members
        .len()
        .saturating_mul(std::mem::size_of::<libc::pid_t>()))
    .min(libc::c_int::MAX as usize) as libc::c_int;
    // SAFETY: buffer has `byte_len` bytes allocated.
    let count = unsafe { proc_listallpids(members.as_mut_ptr().cast(), byte_len) };
    if count <= 0 {
        return;
    }
    for &member in members.iter().take((count as usize).min(members.len())) {
        if member > 0 && member != session_id {
            // SAFETY: getsid queries session leader of `member`.
            let sid = unsafe { libc::getsid(member) };
            if sid == session_id {
                // SAFETY: terminate member process belonging to this PTY session.
                unsafe {
                    libc::kill(member, libc::SIGKILL);
                }
            }
        }
    }
}

#[cfg(not(any(target_os = "linux", target_os = "macos")))]
fn kill_session_members(_session_id: libc::pid_t) {}

pub fn read_nonblocking(fd: RawFd, buf: &mut [u8]) -> (usize, bool) {
    let mut total = 0usize;
    for _ in 0..32 {
        let Some(slice) = buf.get_mut(total..) else {
            break;
        };
        if slice.is_empty() {
            break;
        }
        // SAFETY: valid fd and writable buffer slice.
        let n = unsafe { libc::read(fd, slice.as_mut_ptr().cast(), slice.len()) };
        if n == 0 {
            return (total, true);
        }
        if n < 0 {
            let err = io::Error::last_os_error();
            match err.raw_os_error() {
                Some(libc::EINTR) => continue,
                Some(libc::EAGAIN) => return (total, false),
                _ => return (total, true),
            }
        }
        total = total.saturating_add(n as usize);
    }
    (total, false)
}

pub fn write_nonblocking(fd: RawFd, data: &[u8]) -> Result<usize, io::Error> {
    // SAFETY: valid fd and readable slice.
    let n = unsafe { libc::write(fd, data.as_ptr().cast(), data.len()) };
    if n >= 0 {
        Ok(n as usize)
    } else {
        Err(io::Error::last_os_error())
    }
}

pub fn close_fd(fd: RawFd) {
    if fd >= 0 {
        // SAFETY: closing a valid owned file descriptor.
        unsafe {
            libc::close(fd);
        }
    }
}

fn set_cloexec(fd: RawFd) {
    // SAFETY: valid fd for fcntl(F_SETFD).
    unsafe {
        libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC);
    }
}

fn set_nonblocking(fd: RawFd) {
    // SAFETY: valid fd for fcntl(F_GETFL/F_SETFL).
    unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        if flags >= 0 {
            libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::parse_linux_proc_sid;

    #[test]
    fn parses_proc_stat_with_spaces_and_parens_in_comm() {
        let stat = "12345 (my (weird) proc) S 100 200 300 0 -1 4194304";
        assert_eq!(parse_linux_proc_sid(stat), Some(300));
    }
}
