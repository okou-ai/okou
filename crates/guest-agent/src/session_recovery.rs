//! Guest-local Session observation for Home publication and drive replacement.
//!
//! Only the small observation lives in shared memory. Treat it as untrusted
//! Guest input. The privileged helpers own the copy on the private root drive.
//! Recovery keeps the Session bytes and digest inside the VM.

use crate::nofollow_fs::Dir;
use crate::reuse_preparation::{home_capacity, home_path, verify_process_containment};
use crate::session_metadata::SessionSource;
use guest_contracts::disk_cleanup::DiskCleanupFilesystem;
use guest_contracts::home_cache_history::SessionRecoveryReport;
use guest_contracts::home_mount::HOME_DIR;
use guest_contracts::runtime_paths::{read_private_bounded, run_dir_for_home, write_private_new};
use rustix::fs::{CWD, RenameFlags, renameat_with};
use serde::{Deserialize, Serialize};
use std::fs::{self, DirBuilder};
use std::io::{self, Read};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, chown};
use std::path::Path;

const MEMORY: &str = "dev/shm";
pub(crate) const OBSERVATION: &str = ".okou-current-session";
const RECOVERY: &str = "run/okou-home-recovery";
const MAX_FACTS_BYTES: usize = 4096;

fn unavailable() -> io::Error {
    io::Error::other("Session recovery unavailable")
}

/// Hand off the native facts even when finalization cannot write in Home.
/// One atomic slot per VM, overwritten by each Run that observes a source.
pub fn remember(run_id: &str, runtime: &Path, source: &SessionSource) -> io::Result<()> {
    if run_dir_for_home(HOME_DIR, run_id).as_deref() != Ok(runtime) {
        return Ok(());
    }
    let root = crate::disk_cleanup::filesystem_root(DiskCleanupFilesystem::Rootfs);
    save_source(&root.join(MEMORY), run_id, source)
}

fn save_source(memory: &Path, run_id: &str, source: &SessionSource) -> io::Result<()> {
    let mut file = tempfile::NamedTempFile::new_in(memory)?;
    serde_json::to_writer(&mut file, &(run_id, source))?;
    file.persist(memory.join(OBSERVATION))?;
    Ok(())
}

/// The last observation can outlive its Run when a Sandbox is reused.
pub(crate) fn current_source(run_id: &str) -> Option<SessionSource> {
    let root = crate::disk_cleanup::filesystem_root(DiskCleanupFilesystem::Rootfs);
    load_source(&root.join(MEMORY), run_id).ok()
}

fn load_source(memory: &Path, run_id: &str) -> io::Result<SessionSource> {
    let file = Dir::open_absolute(memory)?.open_child_file(OBSERVATION.as_ref())?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > MAX_FACTS_BYTES as u64 || meta.nlink() != 1 {
        return Err(unavailable());
    }
    let mut bytes = Vec::new();
    file.take(MAX_FACTS_BYTES as u64 + 1)
        .read_to_end(&mut bytes)?;
    let (producer, source): (String, SessionSource) = serde_json::from_slice(&bytes)?;
    if bytes.len() > MAX_FACTS_BYTES || producer != run_id || !source.is_valid() {
        return Err(unavailable());
    }
    Ok(source)
}

#[derive(Serialize, Deserialize)]
struct Snapshot {
    run_id: String,
    source: SessionSource,
    bytes: u64,
    sha256: [u8; 32],
}

fn check_scratch(home: &Path, recovery: &Path) -> io::Result<()> {
    // The scratch parent must be on another volume before even creating a directory.
    let parent = recovery.parent().ok_or_else(unavailable)?;
    Dir::open_absolute(parent)?;
    if parent.metadata()?.dev() == home.metadata()?.dev() {
        return Err(unavailable());
    }
    Ok(())
}

fn stage(home: &Path, recovery: &Path, run_id: &str, source: SessionSource) -> io::Result<()> {
    DirBuilder::new().mode(0o700).create(recovery)?;
    let copy = source.copy_to(home, recovery)?;
    let snapshot = Snapshot {
        run_id: run_id.to_owned(),
        source,
        bytes: copy.bytes,
        sha256: copy.sha256,
    };
    fs::rename(copy.home.path(), recovery.join("home"))?;
    write_private_new(recovery.join("snapshot"), serde_json::to_vec(&snapshot)?)
}

fn install(home: &Path, recovery: &Path, run_id: &str) -> io::Result<()> {
    let facts = read_private_bounded(recovery.join("snapshot"), MAX_FACTS_BYTES)?
        .ok_or_else(unavailable)?;
    let snapshot: Snapshot = serde_json::from_slice(&facts)?;
    if snapshot.run_id != run_id {
        return Err(unavailable());
    }
    let copy = snapshot.source.copy_to(&recovery.join("home"), home)?;
    if copy.bytes != snapshot.bytes || copy.sha256 != snapshot.sha256 {
        return Err(unavailable());
    }
    // The mount helper has established the account owner. Transfer only the
    // selected file and its ancestors, while the temporary root is private.
    let owner = home.metadata()?;
    let root = copy.home.path();
    let mut path = root.to_owned();
    for component in &copy.relative_path {
        path.push(component);
        chown(&path, Some(owner.uid()), Some(owner.gid()))?;
    }
    let top = copy.relative_path.iter().next().ok_or_else(unavailable)?;
    renameat_with(
        CWD,
        root.join(top),
        CWD,
        home.join(top),
        RenameFlags::NOREPLACE,
    )?;
    Ok(())
}

/// Run a fixed helper under exclusive terminal ownership with no live writers.
pub fn run_helper(action: &str) -> io::Result<String> {
    let mut run_id = String::new();
    io::stdin().take(37).read_to_string(&mut run_id)?;
    uuid::Uuid::parse_str(&run_id).map_err(|_| unavailable())?;
    verify_process_containment()?;
    let home = home_path();
    let root = crate::disk_cleanup::filesystem_root(DiskCleanupFilesystem::Rootfs);
    let recovery = &root.join(RECOVERY);
    let report = match action {
        "stage-home-session" => {
            check_scratch(&home, recovery)?;
            let source = load_source(&root.join(MEMORY), &run_id)?;
            stage(&home, recovery, &run_id, source)?;
            SessionRecoveryReport::Staged
        }
        "install-home-session" => {
            install(&home, recovery, &run_id)?;
            SessionRecoveryReport::Installed(home_capacity()?)
        }
        _ => return Err(unavailable()),
    };
    Ok(serde_json::to_string(&report)?)
}

#[cfg(test)]
mod tests;
