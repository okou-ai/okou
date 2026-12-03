mod copy;
mod read;
mod write;

use std::collections::{BTreeSet, HashMap};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::{fmt, io};

use guest_control_proto::ExecTermination;
use shell_quote::quote_shell_arg;
use tokio::sync::{OwnedRwLockReadGuard, OwnedRwLockWriteGuard, RwLock};

use crate::exec_operation;

pub use copy::{COPY_FILE_STREAM_MAX_BYTES, CopyFileOptions, CopyFileResult};
pub use write::WriteFileEntry;

const MISSING_FILE_EXIT_CODE: i32 = 66;

#[derive(Default)]
pub(crate) struct FileWritePathLocks {
    entries: Mutex<HashMap<PathBuf, FileWritePathLockEntry>>,
}

struct FileWritePathLockEntry {
    lock: Arc<RwLock<()>>,
    // Includes operations waiting to acquire the lock as well as guard holders.
    reservations: usize,
}

struct FileWritePathLockReservation<'a> {
    owner: &'a FileWritePathLocks,
    path: PathBuf,
    lock: Arc<RwLock<()>>,
}

struct FileWritePathGuard<'a, LockGuard> {
    // Fields drop in declaration order. Release the lock before the last
    // reservation can retire the entry and admit a new lock for this path.
    _guard: LockGuard,
    _reservation: FileWritePathLockReservation<'a>,
}

impl FileWritePathLocks {
    async fn acquire_shared(&self, path: &str) -> FileWritePathGuard<'_, OwnedRwLockReadGuard<()>> {
        self.reserve(PathBuf::from(path)).acquire_shared().await
    }

    async fn acquire_shared_many<'a>(
        &self,
        paths: impl IntoIterator<Item = &'a str>,
    ) -> Vec<FileWritePathGuard<'_, OwnedRwLockReadGuard<()>>> {
        let reservations = self.reserve_many(paths);
        let mut guards = Vec::with_capacity(reservations.len());
        for reservation in reservations {
            let guard = reservation.acquire_shared().await;
            guards.push(guard);
        }
        guards
    }

    async fn acquire_exclusive(
        &self,
        path: &str,
    ) -> FileWritePathGuard<'_, OwnedRwLockWriteGuard<()>> {
        self.reserve(PathBuf::from(path)).acquire_exclusive().await
    }

    fn reserve_many<'a>(
        &self,
        paths: impl IntoIterator<Item = &'a str>,
    ) -> Vec<FileWritePathLockReservation<'_>> {
        // Reserve every unique path in one order before any lock await.
        paths
            .into_iter()
            .map(PathBuf::from)
            .collect::<BTreeSet<_>>()
            .into_iter()
            .map(|path| self.reserve(path))
            .collect()
    }

    fn reserve(&self, path: PathBuf) -> FileWritePathLockReservation<'_> {
        let mut entries = self.entries.lock().unwrap_or_else(|err| err.into_inner());
        let lock = if let Some(entry) = entries.get_mut(&path) {
            assert_ne!(entry.reservations, usize::MAX);
            entry.reservations += 1;
            Arc::clone(&entry.lock)
        } else {
            let lock = Arc::new(RwLock::new(()));
            entries.insert(
                path.clone(),
                FileWritePathLockEntry {
                    lock: Arc::clone(&lock),
                    reservations: 1,
                },
            );
            lock
        };
        FileWritePathLockReservation {
            owner: self,
            path,
            lock,
        }
    }
}

impl<'a> FileWritePathLockReservation<'a> {
    async fn acquire_shared(self) -> FileWritePathGuard<'a, OwnedRwLockReadGuard<()>> {
        let guard = Arc::clone(&self.lock).read_owned().await;
        FileWritePathGuard {
            _guard: guard,
            _reservation: self,
        }
    }

    async fn acquire_exclusive(self) -> FileWritePathGuard<'a, OwnedRwLockWriteGuard<()>> {
        let guard = Arc::clone(&self.lock).write_owned().await;
        FileWritePathGuard {
            _guard: guard,
            _reservation: self,
        }
    }
}

impl Drop for FileWritePathLockReservation<'_> {
    fn drop(&mut self) {
        let mut entries = self
            .owner
            .entries
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        let remove = if let Some(entry) = entries.get_mut(&self.path)
            && Arc::ptr_eq(&entry.lock, &self.lock)
        {
            assert!(entry.reservations > 0);
            entry.reservations -= 1;
            entry.reservations == 0
        } else {
            false
        };
        if remove {
            entries.remove(&self.path);
        }
    }
}

fn validate_guest_file_path(path: &str) -> io::Result<()> {
    if path.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "guest file path must not be empty",
        ));
    }
    if path.as_bytes().contains(&0) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "guest file path contains NUL bytes",
        ));
    }
    Ok(())
}

fn read_regular_file_command(
    path: &str,
    missing_file_exit_code: i32,
    capture_limit_bytes: Option<u32>,
) -> String {
    let path = quote_shell_arg(path);
    let reader = match capture_limit_bytes {
        // Read one extra byte so capture truncation distinguishes an exact fit
        // from an oversized file. Widen first to preserve the full u32 budget.
        Some(limit) => format!("head -c {}", u64::from(limit) + 1),
        None => "cat".to_owned(),
    };
    format!(
        "if test -f {path}; then {reader} 2>/dev/null < {path} || {{ test -f {path} || exit {missing_file_exit_code}; printf '%s\\n' 'failed to read file' >&2; exit 1; }}; else exit {missing_file_exit_code}; fi"
    )
}

fn normalize_file_exec_stderr(mut stderr: Vec<u8>, stderr_truncated: bool) -> Vec<u8> {
    if stderr_truncated {
        exec_operation::append_diagnostic(&mut stderr, "stderr truncated");
    }
    stderr
}

fn require_empty_file_result_stderr(result: fmt::Arguments<'_>, stderr: &[u8]) -> io::Result<()> {
    if stderr.is_empty() {
        return Ok(());
    }
    Err(io::Error::new(
        io::ErrorKind::InvalidData,
        format!(
            "{result} included stderr: {}",
            String::from_utf8_lossy(stderr)
        ),
    ))
}

// Callers validate their own output contract and normalize stderr first, then
// interpret exit codes locally. Only non-exit terminal diagnostics are shared.
fn file_exec_exit_code(
    termination: ExecTermination,
    operation: &str,
    context: impl fmt::Display,
    stderr: &[u8],
    diagnostic: &str,
) -> io::Result<i32> {
    let (kind, reason) = match termination {
        ExecTermination::Exited { exit_code } => return Ok(exit_code),
        ExecTermination::TimedOut => (io::ErrorKind::TimedOut, "timed out"),
        ExecTermination::Cancelled => (io::ErrorKind::Other, "was cancelled"),
        ExecTermination::StartFailed => (io::ErrorKind::Other, "exec start failed"),
        ExecTermination::WaitFailed => (io::ErrorKind::Other, "exec wait failed"),
    };
    let prefix = format!("{operation} {reason}{context}");
    let mut details = Vec::new();
    if !stderr.is_empty() {
        details.push(format!("stderr: {}", String::from_utf8_lossy(stderr)));
    }
    if !diagnostic.is_empty() {
        details.push(format!("diagnostic: {diagnostic}"));
    }
    let message = if details.is_empty() {
        prefix
    } else {
        format!("{prefix}: {}", details.join("; "))
    };
    Err(io::Error::new(kind, message))
}

#[cfg(test)]
pub(crate) mod test_support;
