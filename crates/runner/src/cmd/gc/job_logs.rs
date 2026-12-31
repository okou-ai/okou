use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::time::{Duration, SystemTime};

use tracing::{info, warn};

use crate::error::{RunnerError, RunnerResult};
use runner_host::byte_size::human_bytes;
use runner_host::paths::{HomePaths, LogPaths};

use super::report::GcReport;

/// Per-job log files older than this are eligible for GC.
const JOB_LOG_MAX_AGE: Duration = Duration::from_secs(7 * 24 * 3600);

/// Delete stale log files (older than [`JOB_LOG_MAX_AGE`]).
///
/// Covers log names matched by [`LogPaths::is_gc_eligible_log`], including
/// per-job logs and runner instance logs. Skips directories in both modes.
/// Returns the successfully removed or predicted files and their freed bytes.
pub(super) async fn gc_job_logs(home: &HomePaths, dry_run: bool) -> RunnerResult<GcReport> {
    gc_job_logs_with_clock_and_remove(home, dry_run, SystemTime::now, |path| {
        std::fs::remove_file(path)
    })
    .await
}

async fn gc_job_logs_with_clock_and_remove(
    home: &HomePaths,
    dry_run: bool,
    clock: impl FnOnce() -> SystemTime + Send + 'static,
    mut remove_file: impl FnMut(&Path) -> io::Result<()> + Send + 'static,
) -> RunnerResult<GcReport> {
    let logs_dir = home.logs_dir();
    let dispatcher = tracing::dispatcher::get_default(Clone::clone);
    let span = tracing::Span::current();

    let result = tokio::task::spawn_blocking(move || {
        tracing::dispatcher::with_default(&dispatcher, || {
            span.in_scope(|| {
                let entries = match std::fs::read_dir(&logs_dir) {
                    Ok(rd) => rd,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => {
                        return Ok(GcReport::default());
                    }
                    Err(e) => {
                        return Err(RunnerError::Internal(format!(
                            "read {}: {e}",
                            logs_dir.display()
                        )));
                    }
                };

                let now = clock();
                let mut removed = 0u64;
                let mut freed = 0u64;

                for entry in entries {
                    let entry = match entry {
                        Ok(entry) => entry,
                        Err(e) => {
                            warn!("gc_job_logs: read entry in {}: {e}", logs_dir.display());
                            break;
                        }
                    };
                    let name = entry.file_name();
                    let Some(name) = name.to_str() else { continue };

                    if !LogPaths::is_gc_eligible_log(name) {
                        continue;
                    }

                    // `DirEntry::metadata` uses `lstat` on Unix (does not follow symlinks).
                    let Ok(meta) = entry.metadata() else {
                        continue;
                    };
                    if meta.is_dir() {
                        continue;
                    }

                    let age = meta
                        .modified()
                        .ok()
                        .and_then(|mtime| now.duration_since(mtime).ok())
                        .unwrap_or_default();

                    if age <= JOB_LOG_MAX_AGE {
                        continue;
                    }

                    let size = meta.blocks() * 512;
                    if dry_run {
                        info!(
                            "[dry-run] would delete job log {name} ({})",
                            human_bytes(size)
                        );
                    } else {
                        let path = entry.path();
                        match remove_file(&path) {
                            Ok(()) => {}
                            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                            Err(e) => {
                                warn!("cannot remove {}: {e}", path.display());
                                continue;
                            }
                        }
                    }
                    removed += 1;
                    freed += size;
                }

                Ok(GcReport::cleanup(removed, freed))
            })
        })
    })
    .await;

    match result {
        Ok(report) => report,
        Err(error) => std::panic::resume_unwind(error.into_panic()),
    }
}

#[cfg(test)]
mod tests;
