use std::io;

use tracing::warn;

use crate::cmd::service::RunnerServiceUnit;
use crate::error::{RunnerError, RunnerResult};
use runner_host::paths::{HomePaths, home_image_cache_routine_gc_lock_path};

use super::lock_file::{
    ExistingLockProbe, probe_existing_lock, remove_unused_lock_after_probe_blocking,
};
use super::report::GcReport;
use runner_host::gc::workspaces::is_base_dir_lock_name;

/// Remove unused lock files.
///
/// Most lock files that can be exclusively locked are safe to delete:
/// `open_lock_file` will recreate them on next use, and the inode recheck in
/// `lock.rs` prevents stale-fd races. Service locks are retained because
/// version-service lock GC owns stale service lock cleanup after version GC.
/// The systemd reload lock is retained because non-runner lifecycle owners use
/// the same stable path with plain `flock`. The global GC lock remains stable
/// so old external holders and runner-owned locking coordinate on the same
/// inode. Base-dir locks carry dead-runner workspace metadata for workspace GC,
/// and the home-image-cache routine GC lock carries its cooldown completion
/// marker (`len() > 0` / mtime).
pub(super) async fn gc_orphaned_locks(home: &HomePaths, dry_run: bool) -> RunnerResult<GcReport> {
    let locks_dir = home.locks_dir();
    let reload_lock = home.systemd_daemon_reload_lock();
    let gc_lock = home.gc_lock();
    let routine_gc_lock = home_image_cache_routine_gc_lock_path(&locks_dir);
    let dispatcher = tracing::dispatcher::get_default(Clone::clone);
    let span = tracing::Span::current();

    let result = tokio::task::spawn_blocking(move || {
        tracing::dispatcher::with_default(&dispatcher, || {
            span.in_scope(|| {
                let entries = match std::fs::read_dir(&locks_dir) {
                    Ok(rd) => rd,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => {
                        return Ok(GcReport::default());
                    }
                    Err(e) => {
                        return Err(RunnerError::Internal(format!(
                            "read {}: {e}",
                            locks_dir.display()
                        )));
                    }
                };

                let mut removed = 0u64;

                for entry in entries {
                    let entry = match entry {
                        Ok(entry) => entry,
                        Err(e) => {
                            warn!(
                                "gc_orphaned_locks: read entry in {}: {e}",
                                locks_dir.display()
                            );
                            break;
                        }
                    };
                    let name = entry.file_name();
                    let Some(name) = name.to_str() else { continue };
                    if !name.ends_with(".lock") {
                        continue;
                    }
                    let lock_path = entry.path();
                    if RunnerServiceUnit::from_lock_file_name(name).is_some()
                        || lock_path == reload_lock
                        || lock_path == gc_lock
                        || lock_path == routine_gc_lock
                        || is_base_dir_lock_name(name)
                    {
                        continue;
                    }

                    match probe_existing_lock(&lock_path) {
                        ExistingLockProbe::Free(lock) => {
                            if remove_unused_lock_after_probe_blocking(
                                &lock_path, lock, name, dry_run,
                            ) {
                                removed += 1;
                            }
                        }
                        ExistingLockProbe::Held
                        | ExistingLockProbe::Missing
                        | ExistingLockProbe::Error(_) => {}
                    }
                }

                Ok(GcReport::cleanup(removed, 0))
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
