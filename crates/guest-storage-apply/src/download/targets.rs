//! Reuse a checked parent when preparing consecutive decoded mounts.

use super::{DownloadTask, PreparedDownloadTask};
use crate::error::DownloadError;
use rustix::fd::AsFd;
use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, mkdirat, openat, openat2};
use rustix::io::Errno;
use std::path::Path;

const DIRECTORY: OFlags = OFlags::PATH.union(OFlags::DIRECTORY).union(OFlags::CLOEXEC);

pub(super) fn prepare(
    tasks: Vec<DownloadTask<'_>>,
) -> Result<Vec<PreparedDownloadTask<'_>>, DownloadError> {
    let mut pending = tasks.into_iter().peekable();
    let mut prepared = Vec::with_capacity(pending.len());
    while let Some(task) = pending.next() {
        let shared_parent = canonical_parent(&task)
            .filter(|parent| pending.peek().and_then(canonical_parent) == Some(*parent))
            .map(Path::to_path_buf);
        // Keep the first target responsible for creating any missing ancestors.
        prepared.push(task.prepare()?);
        let Some(parent) = shared_parent else {
            continue;
        };
        let directory = openat2(
            CWD,
            &parent,
            DIRECTORY,
            Mode::empty(),
            ResolveFlags::NO_SYMLINKS,
        )
        .ok();
        while let Some(task) = pending.next_if(|next| canonical_parent(next) == Some(&parent)) {
            let target = match &directory {
                Some(directory) => prepare_sibling(task, directory)?,
                None => task.prepare()?,
            };
            prepared.push(target);
        }
    }
    Ok(prepared)
}

fn canonical_parent<'task>(task: &'task DownloadTask<'_>) -> Option<&'task Path> {
    task.files.as_ref()?;
    let path = Path::new(&task.mount_path);
    // Relative syscalls can reach leaves beyond the original full-path limit.
    if !path.is_absolute()
        || path.as_os_str() != task.normalized_mount_path.as_os_str()
        || path.as_os_str().as_encoded_bytes().len() >= libc::PATH_MAX as usize
    {
        return None;
    }
    path.parent()
}

fn prepare_sibling<'input>(
    task: DownloadTask<'input>,
    directory: impl AsFd,
) -> Result<PreparedDownloadTask<'input>, DownloadError> {
    let Some(name) = Path::new(&task.mount_path).file_name() else {
        return task.prepare();
    };
    let is_directory = match mkdirat(&directory, name, Mode::from_bits_retain(0o777)) {
        Ok(()) => true,
        Err(Errno::EXIST) => openat(
            &directory,
            name,
            DIRECTORY | OFlags::NOFOLLOW,
            Mode::empty(),
        )
        .is_ok(),
        Err(_) => false,
    };
    if !is_directory {
        return task.prepare();
    }
    // The parent had no symlink components and the leaf is a real directory.
    // Its effective path is the same one the scheduler already uses logically.
    Ok(PreparedDownloadTask {
        effective_mount_path: task.normalized_mount_path.clone(),
        task,
        source_ready: None,
    })
}

#[cfg(test)]
mod tests;
