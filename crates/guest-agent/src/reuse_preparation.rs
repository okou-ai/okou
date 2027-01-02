//! Reclaims runner-owned runtime state before idle reuse or terminal image publication.
//!
//! Idle preparation protects current/retained runtime readers. Terminal cache preparation instead
//! validates existing anchors under the canonical managed runtime parent and removes all its
//! children. A terminal Run can fail before creating its current runtime or the managed parent.
//! The terminal caller must finish finalization, identity, diagnostic and log readers first; it must
//! terminate the sandbox after cleanup rather than return it to idle or handoff.
//!
//! This module is the guest-side safety boundary for idle admission. The runner invokes the helper
//! as part of the final guest exec before parking a sandbox and admits the sandbox to the idle pool
//! only after the helper report passes runner-side validation.
//!
//! Preparation proceeds in this order:
//!
//! 1. Validate the current runtime directory and the optional retained runtime directory.
//! 2. Prove that the helper is in the `workload` leaf of the sole live
//!    supervised-exec operation. The canonical cgroup v2 base and empty
//!    operation parent must distribute the required controllers, expose the
//!    exact `control`/`workload` shape, contain no stale operation, and be
//!    recursively populated only by the helper's workload leaf.
//! 3. Open the runtime parent and every protected runtime directory, require them to share a mount,
//!    and record their identities before deletion.
//! 4. Remove managed logins, Run-local Grok state and the consumed result without following symlinks.
//! 5. Measure rootfs capacity, recursively remove every unprotected direct child of the runtime
//!    parent, revalidate each protected identity, and measure capacity again.
//! 6. Inspect home and, only below its byte/inode reserve, reclaim the fixed disposable package
//!    caches once. Native session files stay in Home across both preparation modes.
//! 7. For idle reuse only, reclaim temporary files in `/dev/shm` on a best-effort basis.
//!
//! The next Run can use a different CLI framework and skip the previous framework's startup
//! reconciliation, so preparation clears managed logins even when readers retain Run logs.
//!
//! Runtime paths are opened component by component without following symlinks, and child opens and
//! deletions are descriptor-relative. Recursive removal refuses to cross filesystem or mount
//! boundaries, and protected entries are checked by both name and identity so replacement races
//! cannot redirect deletion through protected state. Cleanup copies bounded chunks from each live
//! directory descriptor and verifies every mutating pass with a fresh pass from offset zero; one
//! shared raw buffer, bounded copied chunks, and fixed traversal depth cap aggregate memory use. A
//! symlinked stale entry is unlinked without following its target. Unsafe path, identity, mount, or
//! cleanup resource-limit changes fail closed.
//!
//! Request validation and process-containment checks finish before filesystem mutation. Cleanup
//! itself is not a rollback transaction: once deletion starts, a failure on a later entry,
//! protected-identity revalidation, or the final capacity inspection can follow successful removal
//! of earlier entries. Any helper or report failure, or insufficient capacity reported afterward,
//! rejects the sandbox from reuse without changing the already completed run's outcome.

use std::ffi::{CString, OsStr, OsString};
use std::io::{self, Read};
use std::os::unix::ffi::OsStrExt;
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, Instant};

use guest_contracts::disk_cleanup::DiskCleanupFilesystem;
use guest_contracts::process_containment::{
    AGENT_MEMORY_MIN_BYTES, CGROUP_V2_MOUNT_PATH, CONTROL_CGROUP_NAME, EXEC_CGROUP_BASE_PATH,
    EXEC_CGROUP_NAME_PREFIX, WORKLOAD_CGROUP_NAME, WorkloadResourcePolicy,
    missing_required_cgroup_controllers, parse_populated,
};
use guest_contracts::reuse_preparation::{
    FilesystemCapacity, REUSE_PREPARATION_EXIT_CLEANUP_FAILED,
    REUSE_PREPARATION_EXIT_CONTAINMENT_FAILED, REUSE_PREPARATION_EXIT_INSPECTION_FAILED,
    REUSE_PREPARATION_EXIT_INVALID_REQUEST, ReusePreparationReport, ReusePreparationRequest,
    ShmCleanupReport,
};

use crate::nofollow_fs::{Dir, FileIdentity};
use crate::paths::{ANTIGRAVITY_CREDENTIAL_FILE, GROK_RUNTIME_SUBDIR, antigravity_config_dir};

const MAX_REQUEST_BYTES: u64 = 64 * 1024;
// Direct handoff waits for this helper. Stop between filesystem operations.
const SHM_CLEANUP_BUDGET: Duration = Duration::from_millis(50);
const CGROUP_EVENTS_FILE: &str = "cgroup.events";
const CGROUP_CONTROLLERS_FILE: &str = "cgroup.controllers";
const CGROUP_KILL_FILE: &str = "cgroup.kill";
const CGROUP_PROCS_FILE: &str = "cgroup.procs";
const CGROUP_SUBTREE_CONTROL_FILE: &str = "cgroup.subtree_control";
const CPU_MAX_FILE: &str = "cpu.max";
const MEMORY_HIGH_FILE: &str = "memory.high";
const MEMORY_MAX_FILE: &str = "memory.max";
const MEMORY_MIN_FILE: &str = "memory.min";
const MEMORY_OOM_GROUP_FILE: &str = "memory.oom.group";
const PIDS_MAX_FILE: &str = "pids.max";
const CODEX_AUTH_FILENAME: &str = "auth.json";
#[cfg(debug_assertions)]
const TEST_CONTAINMENT_ROOT_ENV: &str = "OKOU_TEST_PROCESS_CONTAINMENT_ROOT";
#[cfg(debug_assertions)]
const TEST_CONTAINMENT_CURRENT_GROUP_ENV: &str = "OKOU_TEST_PROCESS_CONTAINMENT_CURRENT_GROUP";
#[cfg(debug_assertions)]
const TEST_CODEX_HOME_DIR_ENV: &str = "OKOU_TEST_CODEX_HOME_DIR";
#[cfg(debug_assertions)]
const TEST_CACHE_RUNTIME_PARENT_ENV: &str = "OKOU_TEST_CACHE_RUNTIME_PARENT";
#[cfg(debug_assertions)]
const TEST_HOME_CAPACITY_ROOT_ENV: &str = "OKOU_TEST_HOME_CAPACITY_ROOT";

#[derive(Clone, Copy, PartialEq, Eq)]
enum RuntimeRetention {
    IdleReaders,
    TerminalCache,
}
const PROC_SELF_CGROUP: &str = "/proc/self/cgroup";

/// Failure returned by the reuse-preparation helper.
#[derive(Debug)]
pub enum ReusePreparationError {
    /// The typed request or protected runtime paths were invalid.
    InvalidRequest(io::Error),
    /// Rootfs capacity could not be inspected.
    Inspection(io::Error),
    /// Runner-owned runtime state could not be safely removed.
    Cleanup(io::Error),
    /// Exec process containment could not be proven ready for reuse.
    Containment(io::Error),
}

impl ReusePreparationError {
    /// Return the stable process exit code for this failure category.
    #[must_use]
    pub fn exit_code(&self) -> i32 {
        match self {
            Self::InvalidRequest(_) => REUSE_PREPARATION_EXIT_INVALID_REQUEST,
            Self::Inspection(_) => REUSE_PREPARATION_EXIT_INSPECTION_FAILED,
            Self::Cleanup(_) => REUSE_PREPARATION_EXIT_CLEANUP_FAILED,
            Self::Containment(_) => REUSE_PREPARATION_EXIT_CONTAINMENT_FAILED,
        }
    }
}

impl std::fmt::Display for ReusePreparationError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidRequest(error) => write!(f, "invalid reuse-preparation request: {error}"),
            Self::Inspection(error) => write!(f, "rootfs capacity inspection failed: {error}"),
            Self::Cleanup(error) => write!(f, "runtime cleanup failed: {error}"),
            Self::Containment(error) => write!(f, "process containment check failed: {error}"),
        }
    }
}

impl std::error::Error for ReusePreparationError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::InvalidRequest(error)
            | Self::Inspection(error)
            | Self::Cleanup(error)
            | Self::Containment(error) => Some(error),
        }
    }
}

struct ProtectedRuntime {
    directory: Dir,
    name: OsString,
    identity: FileIdentity,
}

/// Read a bounded JSON request from stdin and prepare the guest for reuse.
///
/// # Input
///
/// The input is a serialized [`ReusePreparationRequest`] no larger than 64 KiB. Its current runtime
/// directory must be absolute and have a non-root parent. The optional retained runtime directory
/// must meet the same requirements and share that parent. Both protected paths must name
/// directories that can be opened before cleanup and that reside on the parent's mount.
///
/// # Cleanup
///
/// After proving process containment, this function clears managed Codex and Antigravity auth
/// and the private Grok homes in the current and optional retained runtimes. It removes every
/// other direct child of their common parent. Traversal does not follow symlinks or cross mount
/// boundaries, and the protected directory identities are revalidated after cleanup.
///
/// # Returns
///
/// On success, returns a [`ReusePreparationReport`] containing rootfs capacity observed before and
/// after cleanup, the number of unprotected direct children removed and the
/// outcome of the optional shared memory sweep.
///
/// # Errors
///
/// Returns [`ReusePreparationError::InvalidRequest`] for stdin, size, JSON, or protected-path
/// validation failures; [`ReusePreparationError::Containment`] when the supervised-exec invariant
/// cannot be proven; [`ReusePreparationError::Cleanup`] when managed authentication or protected
/// runtime state cannot be opened, removed, or revalidated; and
/// [`ReusePreparationError::Inspection`] when rootfs capacity cannot be read.
///
/// Cleanup is not transactional. After removal begins, an error can be returned even though
/// earlier stale entries were already removed.
pub fn prepare_from_stdin() -> Result<ReusePreparationReport, ReusePreparationError> {
    prepare_from_stdin_with_retention(RuntimeRetention::IdleReaders)
}

/// Remove completed managed-private state before terminal cache publication.
///
/// The bounded request/report and safety checks are shared with idle preparation, but no runtime
/// child is protected. The current runtime and canonical managed parent may not have been created
/// before an early execution failure. Any supplied retained anchor must still exist, and existing
/// directories must pass the same path, mount and identity checks as idle preparation.
/// Required readers must finish before invoking this helper. Any error rejects publication;
/// partial deletion is not rolled back and unlink does not establish forensic block erasure.
///
/// # Errors
///
/// Returns the same request, containment, cleanup and inspection failures as [`prepare_from_stdin`].
pub fn prepare_for_cache_from_stdin() -> Result<
    guest_contracts::home_cache_history::TerminalHomeCachePreparationReport,
    ReusePreparationError,
> {
    let mut bytes = Vec::new();
    io::stdin()
        .take(MAX_REQUEST_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(ReusePreparationError::InvalidRequest)?;
    if bytes.len() as u64 > MAX_REQUEST_BYTES {
        return Err(invalid_path("terminal request exceeds size limit"));
    }
    let request: guest_contracts::home_cache_history::TerminalHomeCachePreparationRequest =
        serde_json::from_slice(&bytes).map_err(|_| invalid_path("invalid terminal request"))?;
    prepare(
        &ReusePreparationRequest {
            current_runtime_dir: request.current_runtime_dir,
            retained_runtime_dir: request.retained_runtime_dir,
        },
        RuntimeRetention::TerminalCache,
    )
}

fn prepare_from_stdin_with_retention(
    retention: RuntimeRetention,
) -> Result<ReusePreparationReport, ReusePreparationError> {
    let mut bytes = Vec::new();
    io::stdin()
        .take(MAX_REQUEST_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(ReusePreparationError::InvalidRequest)?;
    if bytes.len() as u64 > MAX_REQUEST_BYTES {
        return Err(ReusePreparationError::InvalidRequest(io::Error::new(
            io::ErrorKind::InvalidInput,
            "request exceeds size limit",
        )));
    }
    let request = serde_json::from_slice(&bytes).map_err(|error| {
        ReusePreparationError::InvalidRequest(io::Error::new(io::ErrorKind::InvalidData, error))
    })?;
    prepare(&request, retention).map(|report| report.cleanup)
}

fn prepare(
    request: &ReusePreparationRequest,
    retention: RuntimeRetention,
) -> Result<
    guest_contracts::home_cache_history::TerminalHomeCachePreparationReport,
    ReusePreparationError,
> {
    let current_path = Path::new(&request.current_runtime_dir);
    let (runtime_parent, current_name) = split_runtime_path(current_path)?;
    if retention == RuntimeRetention::TerminalCache && runtime_parent != cache_runtime_parent() {
        return Err(invalid_path(
            "terminal cleanup requires the canonical managed runtime parent",
        ));
    }
    let retained_name = request
        .retained_runtime_dir
        .as_deref()
        .map(Path::new)
        .map(|path| split_retained_runtime_path(path, &runtime_parent))
        .transpose()?;
    verify_process_containment().map_err(ReusePreparationError::Containment)?;

    let parent = open_runtime_parent(&runtime_parent, retention)?;
    let mut protected: Vec<ProtectedRuntime> = Vec::new();
    if let Some((parent, parent_identity)) = &parent {
        let anchors = std::iter::once((current_name, retention == RuntimeRetention::IdleReaders))
            .chain(retained_name.map(|name| (name, true)));
        for (name, required) in anchors {
            let directory = match parent.open_child_dir(name) {
                Ok(directory) => directory,
                Err(error) if !required && error.kind() == io::ErrorKind::NotFound => continue,
                Err(error) => return Err(ReusePreparationError::Cleanup(error)),
            };
            let identity = directory
                .identity()
                .map_err(ReusePreparationError::Cleanup)?;
            identity
                .ensure_same_mount(*parent_identity)
                .map_err(ReusePreparationError::Cleanup)?;
            if !protected.iter().any(|entry| entry.identity == identity) {
                protected.push(ProtectedRuntime {
                    directory,
                    name: name.to_os_string(),
                    identity,
                });
            }
        }
    } else if retained_name.is_some() {
        return Err(ReusePreparationError::Cleanup(io::Error::new(
            io::ErrorKind::NotFound,
            "retained runtime parent is missing",
        )));
    }

    if retention == RuntimeRetention::TerminalCache {
        protected.clear();
    }
    remove_managed_file(
        &crate::complete::completion_dir(),
        guest_contracts::deferred_completion::RESULT_FILE,
    )
    .map_err(ReusePreparationError::Cleanup)?;
    remove_managed_file(
        &crate::complete::completion_dir(),
        guest_contracts::failure_report::FAILURE_REPORT_FILE,
    )
    .map_err(ReusePreparationError::Cleanup)?;
    remove_managed_file(&managed_codex_home_path(), CODEX_AUTH_FILENAME)
        .map_err(ReusePreparationError::Cleanup)?;
    remove_managed_file(
        &antigravity_config_dir(home_path()),
        ANTIGRAVITY_CREDENTIAL_FILE,
    )
    .map_err(ReusePreparationError::Cleanup)?;

    // Idle readers still need these runtimes, but not the profile and caches
    // written by Grok. Terminal cleanup removes the entire runtime instead.
    for entry in &protected {
        entry
            .directory
            .remove_child_entry_if_present(OsStr::new(GROK_RUNTIME_SUBDIR), entry.identity)
            .map_err(ReusePreparationError::Cleanup)?;
    }

    let before = rootfs_capacity().map_err(ReusePreparationError::Inspection)?;
    let removed_entries = if let Some((parent, parent_identity)) = &parent {
        let protected_identities = protected
            .iter()
            .map(|entry| entry.identity)
            .collect::<Vec<_>>();
        let protected_names = protected
            .iter()
            .map(|entry| entry.name.clone())
            .collect::<Vec<_>>();
        let removed_entries = parent
            .remove_children_except(&protected_names, *parent_identity, &protected_identities)
            .map_err(ReusePreparationError::Cleanup)?;

        for entry in &protected {
            let identity = parent
                .open_child_dir(&entry.name)
                .and_then(|directory| directory.identity())
                .map_err(ReusePreparationError::Cleanup)?;
            if identity != entry.identity {
                return Err(ReusePreparationError::Cleanup(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "protected runtime directory identity changed during cleanup",
                )));
            }
        }
        removed_entries
    } else {
        0
    };

    if retention == RuntimeRetention::TerminalCache {
        let identity =
            open_runtime_parent(&runtime_parent, retention)?.map(|(_, identity)| identity);
        if identity != parent.as_ref().map(|(_, identity)| *identity) {
            return Err(ReusePreparationError::Cleanup(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "managed runtime parent identity changed during terminal cleanup",
            )));
        }
    }
    let (home, home_cleanup_attempted) = prepare_home_capacity(current_name)?;
    let after = rootfs_capacity().map_err(ReusePreparationError::Inspection)?;
    let shm_cleanup = (retention == RuntimeRetention::IdleReaders).then(|| {
        let root = crate::disk_cleanup::filesystem_root(DiskCleanupFilesystem::Rootfs);
        // A failed open or mount check leaves the sweep incomplete with no measurements.
        cleanup_shm(&root.join("dev/shm"), SHM_CLEANUP_BUDGET).unwrap_or_default()
    });
    #[cfg(target_os = "linux")]
    let session_source = if retention == RuntimeRetention::TerminalCache {
        let home = home_path();
        current_name
            .to_str()
            .and_then(crate::session_recovery::current_source)
            .filter(|source| source.has_present_files(&home))
    } else {
        None
    };
    #[cfg(not(target_os = "linux"))]
    let session_source = None;
    Ok(
        guest_contracts::home_cache_history::TerminalHomeCachePreparationReport {
            session_source,
            cleanup: ReusePreparationReport {
                before,
                after,
                home,
                home_cleanup_attempted,
                removed_entries,
                shm_cleanup,
            },
        },
    )
}

// The Session observation can still be needed after a rejected park. Only the
// dedicated completion cleanup above owns the consumed result's lifetime.
fn cleanup_shm(path: &Path, budget: Duration) -> io::Result<ShmCleanupReport> {
    let deadline = Instant::now() + budget;
    let dir = Dir::open_absolute(path)?;
    let before = dir.tmpfs_used_bytes()?;
    let reserved = [
        OsString::from(crate::session_recovery::OBSERVATION),
        OsString::from(guest_contracts::deferred_completion::RESULT_FILE),
        OsString::from(guest_contracts::failure_report::FAILURE_REPORT_FILE),
    ];
    let outcome = dir.remove_children_except_while(&reserved, dir.identity()?, &[], &mut || {
        if Instant::now() >= deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
        Ok(true)
    });
    Ok(ShmCleanupReport {
        before_used_bytes: Some(before),
        after_used_bytes: dir.tmpfs_used_bytes().ok(),
        removed_entries: outcome.removed_entries,
        complete: outcome.error.is_none(),
    })
}

fn prepare_home_capacity(
    run_id: &OsStr,
) -> Result<(FilesystemCapacity, bool), ReusePreparationError> {
    use guest_contracts::runtime_paths::{
        PrivateFileReplacementTarget, read_private_bounded, replace_private_atomic_ephemeral,
    };

    let home = home_capacity().map_err(ReusePreparationError::Inspection)?;
    if home.home_rejection_reason().is_none() {
        return Ok((home, false));
    }
    // Idle and terminal helpers share one Run marker. Guest boot mounts
    // devtmpfs at /dev. Its root is private to privileged writers and needs
    // no free blocks or inodes on either rootfs or Home.
    let marker = crate::disk_cleanup::filesystem_root(DiskCleanupFilesystem::Rootfs)
        .join("dev/.okou-home-cleanup/attempt");
    if read_private_bounded(&marker, 255)
        .map_err(ReusePreparationError::Inspection)?
        .as_deref()
        == Some(run_id.as_bytes())
    {
        return Ok((home, false));
    }
    replace_private_atomic_ephemeral(
        &marker,
        run_id.as_bytes(),
        PrivateFileReplacementTarget::PrivateFileOrMissing,
    )
    .map_err(ReusePreparationError::Cleanup)?;
    let report = crate::disk_cleanup::recover(DiskCleanupFilesystem::Home)
        .map_err(ReusePreparationError::Cleanup)?;
    Ok((
        FilesystemCapacity {
            available_bytes: report.available_bytes_after,
            available_inodes: report.available_inodes_after,
        },
        true,
    ))
}

fn cache_runtime_parent() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) =
        std::env::var_os(TEST_CACHE_RUNTIME_PARENT_ENV).filter(|path| !path.is_empty())
    {
        return PathBuf::from(path);
    }
    guest_contracts::runtime_paths::runtime_parent_for_home(
        api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR,
    )
}

fn remove_managed_file(parent_path: &Path, filename: &str) -> io::Result<()> {
    let parent = match Dir::open_absolute(parent_path) {
        Ok(directory) => directory,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(io::Error::new(
                error.kind(),
                format!(
                    "cannot open managed private directory {}: {error}",
                    parent_path.display()
                ),
            ));
        }
    };
    let name = OsStr::new(filename);
    let file = match parent.open_child_file(name) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(io::Error::new(
                error.kind(),
                format!("cannot open managed private file {filename}: {error}"),
            ));
        }
    };
    if !file.metadata()?.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("managed private entry {filename} is not a regular file"),
        ));
    }
    parent.unlink_child_file(name)
}

fn managed_codex_home_path() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_CODEX_HOME_DIR_ENV).filter(|path| !path.is_empty()) {
        return PathBuf::from(path);
    }

    PathBuf::from(api_contracts::generated::constants::runners::paths::CANONICAL_CODEX_HOME_DIR)
}

struct ProcessContainmentPaths {
    mount: PathBuf,
    base: PathBuf,
    require_cgroup2_filesystem: bool,
}

pub(crate) fn verify_process_containment() -> io::Result<()> {
    let paths = process_containment_paths();
    let current_operation = current_process_cgroup_name()?;
    if paths.require_cgroup2_filesystem && !is_cgroup2_filesystem(&paths.mount)? {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "canonical cgroup mount is not cgroup v2",
        ));
    }

    let base_metadata = std::fs::symlink_metadata(&paths.base)?;
    if !base_metadata.is_dir() || base_metadata.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "exec cgroup base is not a directory",
        ));
    }
    if paths.require_cgroup2_filesystem && !is_cgroup2_filesystem(&paths.base)? {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "exec cgroup base is not on cgroup v2",
        ));
    }
    for filename in [
        CGROUP_CONTROLLERS_FILE,
        CGROUP_PROCS_FILE,
        CGROUP_EVENTS_FILE,
        CGROUP_KILL_FILE,
        CGROUP_SUBTREE_CONTROL_FILE,
        MEMORY_MIN_FILE,
    ] {
        if !std::fs::metadata(paths.base.join(filename))?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("exec cgroup core file is invalid: {filename}"),
            ));
        }
    }

    verify_required_controllers(
        &std::fs::read_to_string(paths.base.join(CGROUP_SUBTREE_CONTROL_FILE))?,
        "exec cgroup base",
    )?;
    if std::fs::read_to_string(paths.base.join(MEMORY_MIN_FILE))?.trim()
        != AGENT_MEMORY_MIN_BYTES.to_string()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "exec cgroup base does not preserve control and runtime memory",
        ));
    }

    let base_procs = std::fs::read_to_string(paths.base.join(CGROUP_PROCS_FILE))?;
    if !base_procs.trim().is_empty() {
        return Err(io::Error::other(
            "exec cgroup base contains direct processes",
        ));
    }

    let mut current_group_found = false;
    for entry in std::fs::read_dir(&paths.base)? {
        let entry = entry?;
        let file_type = entry.file_type()?;
        if entry.file_name() == current_operation {
            if !file_type.is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "current exec operation cgroup is not a directory",
                ));
            }
            current_group_found = true;
        } else if file_type.is_dir() {
            return Err(io::Error::other("stale exec operation cgroup remains"));
        }
    }
    if !current_group_found {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            "current exec operation cgroup is missing",
        ));
    }

    let operation_path = paths.base.join(&current_operation);
    for filename in [
        CGROUP_CONTROLLERS_FILE,
        CGROUP_PROCS_FILE,
        CGROUP_EVENTS_FILE,
        CGROUP_KILL_FILE,
        CGROUP_SUBTREE_CONTROL_FILE,
    ] {
        if !std::fs::metadata(operation_path.join(filename))?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("operation cgroup core file is invalid: {filename}"),
            ));
        }
    }
    verify_required_controllers(
        &std::fs::read_to_string(operation_path.join(CGROUP_SUBTREE_CONTROL_FILE))?,
        "operation cgroup",
    )?;
    if !std::fs::read_to_string(operation_path.join(CGROUP_PROCS_FILE))?
        .trim()
        .is_empty()
    {
        return Err(io::Error::other(
            "operation cgroup contains direct processes",
        ));
    }

    let control_path = operation_path.join(CONTROL_CGROUP_NAME);
    let workload_path = operation_path.join(WORKLOAD_CGROUP_NAME);
    let mut leaf_names = std::fs::read_dir(&operation_path)?
        .filter_map(|entry| match entry {
            Ok(entry) => match entry.file_type() {
                Ok(file_type) if file_type.is_dir() => Some(Ok(entry.file_name())),
                Ok(_) => None,
                Err(error) => Some(Err(error)),
            },
            Err(error) => Some(Err(error)),
        })
        .collect::<io::Result<Vec<_>>>()?;
    leaf_names.sort();
    let mut expected_leaf_names = vec![
        OsString::from(CONTROL_CGROUP_NAME),
        OsString::from(WORKLOAD_CGROUP_NAME),
    ];
    expected_leaf_names.sort();
    if leaf_names != expected_leaf_names {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "operation cgroup does not contain exactly control and workload leaves",
        ));
    }
    verify_leaf_core_files(&control_path)?;
    verify_leaf_core_files(&workload_path)?;
    verify_workload_policy(&workload_path)?;
    if parse_populated(&std::fs::read_to_string(
        control_path.join(CGROUP_EVENTS_FILE),
    )?) != Some(false)
    {
        return Err(io::Error::other(
            "reuse helper operation control leaf is populated",
        ));
    }
    if parse_populated(&std::fs::read_to_string(
        workload_path.join(CGROUP_EVENTS_FILE),
    )?) != Some(true)
    {
        return Err(io::Error::other(
            "reuse helper is not contained in its workload leaf",
        ));
    }

    let events = std::fs::read_to_string(paths.base.join(CGROUP_EVENTS_FILE))?;
    match parse_populated(&events) {
        Some(true) => Ok(()),
        Some(false) => Err(io::Error::other(
            "exec cgroup does not contain the current operation",
        )),
        None => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "cgroup.events is missing valid populated state",
        )),
    }
}

fn verify_required_controllers(content: &str, location: &str) -> io::Result<()> {
    let missing =
        missing_required_cgroup_controllers(content.split_ascii_whitespace()).collect::<Vec<_>>();
    if missing.is_empty() {
        return Ok(());
    }
    Err(io::Error::new(
        io::ErrorKind::InvalidData,
        format!(
            "{location} is missing required controllers: {}",
            missing.join(",")
        ),
    ))
}

fn verify_leaf_core_files(leaf_path: &Path) -> io::Result<()> {
    let metadata = std::fs::symlink_metadata(leaf_path)?;
    if !metadata.is_dir() || metadata.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "operation cgroup leaf is not a directory",
        ));
    }
    for filename in [
        CGROUP_PROCS_FILE,
        CGROUP_EVENTS_FILE,
        CGROUP_KILL_FILE,
        CGROUP_SUBTREE_CONTROL_FILE,
    ] {
        if !std::fs::metadata(leaf_path.join(filename))?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("operation cgroup leaf file is invalid: {filename}"),
            ));
        }
    }
    if !std::fs::read_to_string(leaf_path.join(CGROUP_SUBTREE_CONTROL_FILE))?
        .trim()
        .is_empty()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "operation cgroup leaf distributes controllers",
        ));
    }
    for entry in std::fs::read_dir(leaf_path)? {
        if entry?.file_type()?.is_dir() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "operation cgroup leaf contains a nested cgroup",
            ));
        }
    }
    Ok(())
}

fn verify_workload_policy(workload_path: &Path) -> io::Result<()> {
    let policy =
        WorkloadResourcePolicy::for_current_guest_capacity(false).map_err(io::Error::other)?;
    for (filename, expected) in [
        (
            CPU_MAX_FILE,
            format!("{} {}", policy.cpu_quota_us, policy.cpu_period_us),
        ),
        (MEMORY_HIGH_FILE, policy.memory_high.to_string()),
        (MEMORY_MAX_FILE, policy.memory_max_bytes.to_string()),
        (MEMORY_OOM_GROUP_FILE, policy.memory_oom_group.to_string()),
        (PIDS_MAX_FILE, policy.pids_max.to_string()),
    ] {
        let actual = std::fs::read_to_string(workload_path.join(filename))?;
        if actual.trim() != expected {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("workload cgroup policy mismatch for {filename}"),
            ));
        }
    }
    Ok(())
}

fn current_process_cgroup_name() -> io::Result<OsString> {
    #[cfg(debug_assertions)]
    if let Some(cgroup_path) = std::env::var_os(TEST_CONTAINMENT_CURRENT_GROUP_ENV) {
        return current_group_name_from_path(Path::new(&cgroup_path));
    }

    let content = std::fs::read_to_string(PROC_SELF_CGROUP)?;
    let cgroup_path = content
        .lines()
        .find_map(|line| line.strip_prefix("0::"))
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "current unified cgroup path is missing",
            )
        })?;
    current_group_name_from_path(Path::new(cgroup_path))
}

fn current_group_name_from_path(cgroup_path: &Path) -> io::Result<OsString> {
    let relative_base = Path::new(EXEC_CGROUP_BASE_PATH)
        .strip_prefix(CGROUP_V2_MOUNT_PATH)
        .map_err(|_| io::Error::other("exec cgroup base is outside the cgroup v2 mount"))?;
    let relative_path = cgroup_path.strip_prefix(Path::new("/")).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            "current unified cgroup path is not absolute",
        )
    })?;
    let group_path = relative_path.strip_prefix(relative_base).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            "current process is outside the exec cgroup base",
        )
    })?;
    let mut components = group_path.components();
    let group = match (components.next(), components.next(), components.next()) {
        (Some(Component::Normal(group)), Some(Component::Normal(leaf)), None)
            if group
                .as_bytes()
                .starts_with(EXEC_CGROUP_NAME_PREFIX.as_bytes())
                && leaf == WORKLOAD_CGROUP_NAME =>
        {
            group.to_os_string()
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "current process is not in an exec operation workload leaf",
            ));
        }
    };
    Ok(group)
}

fn process_containment_paths() -> ProcessContainmentPaths {
    #[cfg(debug_assertions)]
    if let Some(root) = std::env::var_os(TEST_CONTAINMENT_ROOT_ENV) {
        let mount = PathBuf::from(root);
        let base = mount.join("vm0-exec");
        return ProcessContainmentPaths {
            mount,
            base,
            require_cgroup2_filesystem: false,
        };
    }

    ProcessContainmentPaths {
        mount: PathBuf::from(CGROUP_V2_MOUNT_PATH),
        base: PathBuf::from(EXEC_CGROUP_BASE_PATH),
        require_cgroup2_filesystem: true,
    }
}

fn is_cgroup2_filesystem(path: &Path) -> io::Result<bool> {
    let path = CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "path contains NUL byte"))?;
    let stats = rustix::fs::statfs(path.as_c_str())?;
    Ok(stats.f_type == 0x6367_7270)
}

fn split_runtime_path(path: &Path) -> Result<(PathBuf, &OsStr), ReusePreparationError> {
    if !path.is_absolute() {
        return Err(invalid_path("current runtime directory must be absolute"));
    }
    let parent = path
        .parent()
        .filter(|parent| *parent != Path::new("/"))
        .ok_or_else(|| invalid_path("current runtime directory must have a non-root parent"))?;
    let name = path
        .file_name()
        .ok_or_else(|| invalid_path("current runtime directory must have a basename"))?;
    Ok((parent.to_path_buf(), name))
}

fn split_retained_runtime_path<'a>(
    path: &'a Path,
    expected_parent: &Path,
) -> Result<&'a OsStr, ReusePreparationError> {
    let (parent, name) = split_runtime_path(path)?;
    if parent != expected_parent {
        return Err(invalid_path(
            "retained runtime directory must share the current runtime parent",
        ));
    }
    Ok(name)
}

fn open_runtime_parent(
    path: &Path,
    retention: RuntimeRetention,
) -> Result<Option<(Dir, FileIdentity)>, ReusePreparationError> {
    let directory = match Dir::open_absolute(path) {
        Ok(directory) => directory,
        Err(error)
            if retention == RuntimeRetention::TerminalCache
                && error.kind() == io::ErrorKind::NotFound =>
        {
            return Ok(None);
        }
        Err(error) => return Err(ReusePreparationError::Cleanup(error)),
    };
    let identity = directory
        .identity()
        .map_err(ReusePreparationError::Cleanup)?;
    Ok(Some((directory, identity)))
}

fn invalid_path(message: &'static str) -> ReusePreparationError {
    ReusePreparationError::InvalidRequest(io::Error::new(io::ErrorKind::InvalidInput, message))
}

fn rootfs_capacity() -> io::Result<FilesystemCapacity> {
    let stats = rustix::fs::statvfs(c"/")?;
    Ok(FilesystemCapacity {
        available_bytes: stats.f_bavail.saturating_mul(stats.f_frsize),
        available_inodes: stats.f_favail,
    })
}

pub(crate) fn home_capacity() -> io::Result<FilesystemCapacity> {
    let home = Dir::open_absolute(&home_path())?;
    let (available_bytes, available_inodes) = home.available_capacity()?;
    Ok(FilesystemCapacity {
        available_bytes,
        available_inodes,
    })
}

pub(crate) fn home_path() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(home) =
        std::env::var_os(TEST_HOME_CAPACITY_ROOT_ENV).filter(|path| !path.is_empty())
    {
        return PathBuf::from(home);
    }
    PathBuf::from(api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR)
}

#[cfg(test)]
mod tests;
