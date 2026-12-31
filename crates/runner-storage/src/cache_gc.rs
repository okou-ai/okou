//! Best-effort collection of the host storage archive and decoded-cache entries.

use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use nix::fcntl::Flock;
use tracing::{info, warn};

use crate::StorageResult;
use runner_host::byte_size::human_bytes;
use runner_host::gc::{
    ExistingLockProbe, GcDirStatus, LockProbe, collect_dir_stats, dir_stats, gc_entry_is_real_dir,
    gc_path_dir_status, next_entry_warn_or_stop, probe_existing_lock, probe_lock,
    read_dir_or_missing, remove_dir_all_with_lock, remove_unused_lock_after_probe,
};
use runner_host::paths::HomePaths;

/// Caller-owned best-effort targets, not unconditional post-collection caps.
#[derive(Clone, Copy, Debug)]
pub struct CacheGcLimits {
    pub max_bytes: u64,
    pub max_entries: u64,
    pub min_age: Duration,
}

/// Cache-domain accounting without command, version, or service state.
#[derive(Debug, Default, Eq, PartialEq)]
pub struct CacheGcReport {
    pub activity_count: u64,
    pub freed_bytes: u64,
}

impl CacheGcReport {
    fn cleanup(activity_count: u64, freed_bytes: u64) -> Self {
        Self {
            activity_count,
            freed_bytes,
        }
    }
}

#[cfg(test)]
const GC_MIN_AGE: Duration = Duration::from_secs(10 * 60);
#[cfg(test)]
const STORAGE_CACHE_MAX_BYTES: u64 = 1 << 30;
#[cfg(test)]
const STORAGE_CACHE_MAX_ENTRIES: u64 = 5_000;

/// Eligible `<version>` directory discovered during the scan phase.
///
/// The scan-time size is reused only when deletion reacquires the per-version
/// lock and finds the same directory identity and mtime.
struct StorageCandidate {
    path: PathBuf,
    name: String,
    version: String,
    size: u64,
    mtime: SystemTime,
    identity: Option<StorageDirectoryIdentity>,
}

enum StorageGcLock {
    Live(Flock<std::fs::File>),
    DryRun(Option<Flock<std::fs::File>>),
}

enum StorageGcLockProbe {
    Acquired(StorageGcLock),
    Held,
    Error(String),
}

fn probe_storage_gc_lock(lock_path: &Path, dry_run: bool) -> StorageGcLockProbe {
    if dry_run {
        match probe_existing_lock(lock_path) {
            ExistingLockProbe::Free(lock) => {
                StorageGcLockProbe::Acquired(StorageGcLock::DryRun(Some(lock)))
            }
            ExistingLockProbe::Missing => StorageGcLockProbe::Acquired(StorageGcLock::DryRun(None)),
            ExistingLockProbe::Held => StorageGcLockProbe::Held,
            ExistingLockProbe::Error(error) => StorageGcLockProbe::Error(error),
        }
    } else {
        match probe_lock(lock_path) {
            LockProbe::Free(lock) => StorageGcLockProbe::Acquired(StorageGcLock::Live(lock)),
            LockProbe::Held => StorageGcLockProbe::Held,
            LockProbe::Error(error) => StorageGcLockProbe::Error(error),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct StorageDirectoryIdentity {
    device: u64,
    inode: u64,
}

impl From<&std::fs::Metadata> for StorageDirectoryIdentity {
    fn from(metadata: &std::fs::Metadata) -> Self {
        Self {
            device: metadata.dev(),
            inode: metadata.ino(),
        }
    }
}

#[derive(Debug, Eq, PartialEq)]
enum StorageEvictionOutcome {
    /// One entry remains with this contribution to measured byte accounting.
    Retained { accounted_bytes: u64 },
    /// One entry remains, but its bytes could not be safely measured.
    Unmeasured,
    /// The path no longer represents a cache entry; a file or symlink may remain.
    NoLongerEntry,
    /// A real deletion, or its dry-run projection, including zero-byte entries.
    Evicted { freed_bytes: u64 },
}

/// Best-effort eviction for `/var/lib/vm0-runner/storages/` using storage
/// cache byte and entry targets, evicting least-recently-used `<version>`
/// directories first. The targets are not unconditional post-GC caps: a pass
/// may finish above either target when recent, held-lock, or lock-probe-error
/// entries cannot be safely evicted.
///
/// Entries younger than [`CacheGcLimits::min_age`] or whose per-version flock is held
/// are always protected — the former prevents races with a writer's
/// atomic rename-in, the latter protects an in-flight cache read. Stale
/// `<version>.tmp/` staging directories are removed under the final
/// version's flock so crashed writers do not leak disk indefinitely.
/// Entries whose locks are held or whose lock probes fail are not safely
/// measured for byte accounting. Consequently, `remaining_bytes` in the
/// storage-cache GC log is a lower bound on cache disk usage when such entries
/// exist. A candidate can also become locked or recent during deletion
/// revalidation and remain on disk after that pass.
///
/// A missing `storages_dir` is a no-op: a host without a populated storage
/// cache has nothing to collect.
pub async fn gc_storage_cache(
    home: &HomePaths,
    limits: CacheGcLimits,
    dry_run: bool,
) -> StorageResult<CacheGcReport> {
    let CacheGcLimits {
        max_bytes,
        max_entries,
        min_age,
    } = limits;
    let storages_dir = home.storages_dir();
    let Some(mut name_entries) = read_dir_or_missing(&storages_dir).await? else {
        return Ok(CacheGcReport::default());
    };

    let now = SystemTime::now();
    let mut candidates: Vec<StorageCandidate> = Vec::new();
    // Measured bytes considered for this pass. Recent (age-protected) entries
    // count toward this total but are not eviction candidates; entries whose
    // locks are held or whose lock probes fail deliberately do NOT count
    // because they cannot be safely measured without racing the writer.
    // Therefore this total is a lower bound on cache disk usage when any
    // entry is unmeasured.
    let mut total_size: u64 = 0;
    // Entry cardinality is independent from byte accounting: locked or
    // probe-error entries still contribute to filesystem pressure even when
    // they cannot be safely evicted in this pass.
    let mut total_entries: u64 = 0;
    let mut freed: u64 = 0;
    let mut activity_count: u64 = 0;
    let mut scanned_entries: u64 = 0;
    let mut eligible_entries: u64 = 0;
    let mut skipped_recent: u64 = 0;
    let mut skipped_locked: u64 = 0;
    let mut lock_probe_errors: u64 = 0;
    let mut evicted_entries: u64 = 0;

    while let Some(name_entry) =
        next_entry_warn_or_stop(&mut name_entries, "gc_storage_cache", &storages_dir).await
    {
        let name_path = name_entry.path();
        let Some(name_str) = name_path.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        match gc_entry_is_real_dir(&name_entry).await {
            Ok(true) => {}
            Ok(false) => continue,
            Err(e) => {
                warn!("storages/{name_str}: cannot read file type ({e}), skipping");
                continue;
            }
        }

        let mut version_entries = match tokio::fs::read_dir(&name_path).await {
            Ok(rd) => rd,
            Err(e) => {
                warn!("storages/{name_str}: read failed ({e}), skipping");
                continue;
            }
        };

        while let Some(version_entry) =
            next_entry_warn_or_stop(&mut version_entries, "gc_storage_cache", &name_path).await
        {
            let version_path = version_entry.path();
            let Some(version_str) = version_path.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            match gc_entry_is_real_dir(&version_entry).await {
                Ok(true) => {}
                Ok(false) => continue,
                Err(e) => {
                    warn!(
                        "storages/{name_str}/{version_str}: cannot read file type ({e}), skipping"
                    );
                    continue;
                }
            }
            if let Some(final_version_hash) = version_str.strip_suffix(".tmp") {
                if let Some(staging_freed) = gc_storage_staging_dir(
                    home,
                    name_str,
                    final_version_hash,
                    &version_path,
                    now,
                    dry_run,
                    min_age,
                )
                .await
                {
                    freed = freed.saturating_add(staging_freed);
                    activity_count = activity_count.saturating_add(1);
                }
                continue;
            }

            scanned_entries = scanned_entries.saturating_add(1);
            total_entries = total_entries.saturating_add(1);

            let lock_path = home.storage_lock_for_cache_key(name_str, version_str);
            let lock = match probe_existing_lock(&lock_path) {
                ExistingLockProbe::Free(l) => Some(l),
                ExistingLockProbe::Missing => None,
                ExistingLockProbe::Held => {
                    skipped_locked = skipped_locked.saturating_add(1);
                    continue;
                }
                ExistingLockProbe::Error(_) => {
                    lock_probe_errors = lock_probe_errors.saturating_add(1);
                    continue;
                }
            };

            let stats = collect_dir_stats(&version_path).await;
            let size = stats.size;
            let mtime = stats.mtime;
            let identity = stats
                .root_metadata
                .as_ref()
                .map(StorageDirectoryIdentity::from);
            let age = now.duration_since(mtime).unwrap_or_default();
            total_size = total_size.saturating_add(size);
            drop(lock);
            if age < min_age {
                skipped_recent = skipped_recent.saturating_add(1);
                continue;
            }

            let name = name_str.to_owned();
            let version = version_str.to_owned();
            eligible_entries = eligible_entries.saturating_add(1);
            candidates.push(StorageCandidate {
                path: version_path,
                name,
                version,
                size,
                mtime,
                identity,
            });
        }
    }

    if total_size <= max_bytes && total_entries <= max_entries {
        return Ok(CacheGcReport::cleanup(activity_count, freed));
    }

    // LRU: evict oldest first while the measured accounting model exceeds a
    // target. Protected or unmeasured entries can prevent the target from
    // being reached in this pass.
    candidates.sort_by_key(|c| c.mtime);

    for c in candidates {
        if total_size <= max_bytes && total_entries <= max_entries {
            break;
        }
        let result = evict_storage_candidate_with_age(home, &c, now, dry_run, min_age).await;
        total_size = total_size.saturating_sub(c.size);
        total_entries = total_entries.saturating_sub(1);
        match result {
            StorageEvictionOutcome::Retained { accounted_bytes } => {
                total_size = total_size.saturating_add(accounted_bytes);
                total_entries = total_entries.saturating_add(1);
            }
            StorageEvictionOutcome::Unmeasured => {
                total_entries = total_entries.saturating_add(1);
            }
            StorageEvictionOutcome::NoLongerEntry => {}
            StorageEvictionOutcome::Evicted { freed_bytes } => {
                freed = freed.saturating_add(freed_bytes);
                evicted_entries = evicted_entries.saturating_add(1);
                activity_count = activity_count.saturating_add(1);
            }
        }
    }

    let eviction_action = if dry_run { "would_evict" } else { "evicted" };
    // `total_size` is measured accounting, not a complete filesystem
    // inventory. Entries skipped because their locks were held or their lock
    // probes failed are absent from it. A candidate that becomes locked or
    // recent during revalidation remains on disk and contributes according to
    // what could be safely observed, so `remaining_bytes` can be only a lower
    // bound when unmeasured entries exist.
    info!(
        "storage cache gc: scanned={scanned_entries}, eligible={eligible_entries}, skipped_recent={skipped_recent}, skipped_locked={skipped_locked}, lock_probe_errors={lock_probe_errors}, eviction_action={eviction_action}, evicted_entries={evicted_entries}, freed={}, remaining_bytes={}, remaining_entries={total_entries}, limits=({}, {max_entries} entries)",
        human_bytes(freed),
        human_bytes(total_size),
        human_bytes(max_bytes)
    );

    Ok(CacheGcReport::cleanup(activity_count, freed))
}

async fn evict_storage_candidate_with_age(
    home: &HomePaths,
    candidate: &StorageCandidate,
    now: SystemTime,
    dry_run: bool,
    min_age: Duration,
) -> StorageEvictionOutcome {
    let lock_path = home.storage_lock_for_cache_key(&candidate.name, &candidate.version);
    let lock = match probe_storage_gc_lock(&lock_path, dry_run) {
        StorageGcLockProbe::Acquired(lock) => lock,
        StorageGcLockProbe::Held => {
            if dry_run {
                info!(
                    "storages/{}/{}: in use, skipping",
                    candidate.name, candidate.version
                );
            }
            return StorageEvictionOutcome::Unmeasured;
        }
        StorageGcLockProbe::Error(e) => {
            warn!(
                "storages/{}/{}: lock probe failed ({e}), skipping",
                candidate.name, candidate.version
            );
            return StorageEvictionOutcome::Unmeasured;
        }
    };

    let metadata = match gc_path_dir_status(&candidate.path).await {
        Ok(GcDirStatus::RealDir(metadata)) => metadata,
        Ok(GcDirStatus::NotDirectory) => {
            warn!(
                "storages/{}/{}: no longer a directory, skipping",
                candidate.name, candidate.version
            );
            return StorageEvictionOutcome::NoLongerEntry;
        }
        Ok(GcDirStatus::Missing) => {
            return StorageEvictionOutcome::NoLongerEntry;
        }
        Err(e) => {
            warn!(
                "storages/{}/{}: stat failed ({e}), skipping",
                candidate.name, candidate.version
            );
            return StorageEvictionOutcome::Retained {
                accounted_bytes: candidate.size,
            };
        }
    };

    let current_mtime = metadata.modified().unwrap_or(SystemTime::UNIX_EPOCH);
    let current_identity = StorageDirectoryIdentity::from(&metadata);
    let (size, mtime) =
        if candidate.identity == Some(current_identity) && candidate.mtime == current_mtime {
            (candidate.size, current_mtime)
        } else {
            dir_stats(&candidate.path).await
        };
    let age = now.duration_since(mtime).unwrap_or_default();
    if age < min_age {
        if dry_run {
            info!(
                "storages/{}/{}: too recent ({}s), keeping",
                candidate.name,
                candidate.version,
                age.as_secs()
            );
        }
        return StorageEvictionOutcome::Retained {
            accounted_bytes: size,
        };
    }

    let lock = match lock {
        StorageGcLock::DryRun(_lock) => {
            return StorageEvictionOutcome::Evicted { freed_bytes: size };
        }
        StorageGcLock::Live(lock) => lock,
    };
    let (lock, result) = remove_dir_all_with_lock(&candidate.path, lock).await;
    match result {
        Ok(()) => {
            let lock_name = lock_path.to_string_lossy();
            remove_unused_lock_after_probe(&lock_path, lock, &lock_name, false).await;
            remove_empty_storage_name_dir_after_eviction(&candidate.path, &candidate.name).await;
            StorageEvictionOutcome::Evicted { freed_bytes: size }
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => StorageEvictionOutcome::NoLongerEntry,
        Err(e) => {
            warn!(
                "failed to remove storages/{}/{}: {e}",
                candidate.name, candidate.version
            );
            StorageEvictionOutcome::Retained {
                accounted_bytes: size,
            }
        }
    }
}

async fn remove_empty_storage_name_dir_after_eviction(version_path: &Path, name_hash: &str) {
    let Some(name_path) = version_path.parent() else {
        return;
    };

    match tokio::fs::remove_dir(name_path).await {
        Ok(()) => {}
        Err(e)
            if matches!(
                e.kind(),
                std::io::ErrorKind::NotFound | std::io::ErrorKind::DirectoryNotEmpty
            ) => {}
        Err(e) => {
            warn!(
                "storages/{name_hash}: failed to remove empty storage directory {}: {e}",
                name_path.display()
            );
        }
    }
}

async fn gc_storage_staging_dir(
    home: &HomePaths,
    name_hash: &str,
    version_hash: &str,
    path: &Path,
    now: SystemTime,
    dry_run: bool,
    min_age: Duration,
) -> Option<u64> {
    let lock_path = home.storage_lock_for_cache_key(name_hash, version_hash);
    let lock = match probe_storage_gc_lock(&lock_path, dry_run) {
        StorageGcLockProbe::Acquired(lock) => lock,
        StorageGcLockProbe::Held => {
            if dry_run {
                info!("storages/{name_hash}/{version_hash}.tmp: in use, skipping");
            }
            return None;
        }
        StorageGcLockProbe::Error(e) => {
            warn!("storages/{name_hash}/{version_hash}.tmp: lock probe failed ({e}), skipping");
            return None;
        }
    };

    match gc_path_dir_status(path).await {
        Ok(GcDirStatus::RealDir(_)) => {}
        Ok(GcDirStatus::Missing | GcDirStatus::NotDirectory) => return None,
        Err(e) => {
            warn!("storages/{name_hash}/{version_hash}.tmp: stat failed ({e}), skipping");
            return None;
        }
    }

    let (size, mtime) = dir_stats(path).await;
    let age = now.duration_since(mtime).unwrap_or_default();
    if age < min_age {
        if dry_run {
            info!(
                "storages/{name_hash}/{version_hash}.tmp: too recent ({}s), keeping",
                age.as_secs()
            );
        }
        return None;
    }

    match lock {
        StorageGcLock::DryRun(_lock) => {
            info!(
                "[dry-run] would remove stale storage staging storages/{name_hash}/{version_hash}.tmp ({})",
                human_bytes(size)
            );
        }
        StorageGcLock::Live(lock) => {
            let (lock, result) = remove_dir_all_with_lock(path, lock).await;
            if let Err(e) = result {
                warn!(
                    "failed to remove stale storage staging storages/{name_hash}/{version_hash}.tmp: {e}"
                );
                return None;
            }
            let lock_name = lock_path.to_string_lossy();
            remove_unused_lock_after_probe(&lock_path, lock, &lock_name, false).await;
        }
    }

    Some(size)
}

#[cfg(test)]
async fn gc_storage_cache_with_cap(
    home: &HomePaths,
    max_bytes: u64,
    dry_run: bool,
) -> StorageResult<u64> {
    gc_storage_cache_with_limits(home, max_bytes, u64::MAX, dry_run).await
}

#[cfg(test)]
async fn gc_storage_cache_with_limits(
    home: &HomePaths,
    max_bytes: u64,
    max_entries: u64,
    dry_run: bool,
) -> StorageResult<u64> {
    let report = gc_storage_cache(
        home,
        CacheGcLimits {
            max_bytes,
            max_entries,
            min_age: GC_MIN_AGE,
        },
        dry_run,
    )
    .await?;
    Ok(report.freed_bytes)
}

#[cfg(test)]
async fn evict_storage_candidate(
    home: &HomePaths,
    candidate: &StorageCandidate,
    now: SystemTime,
    dry_run: bool,
) -> StorageEvictionOutcome {
    evict_storage_candidate_with_age(home, candidate, now, dry_run, GC_MIN_AGE).await
}

#[cfg(test)]
mod tests;
