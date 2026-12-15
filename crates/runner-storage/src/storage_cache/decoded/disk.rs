//! Immutable extracted files in the existing storage-cache GC/lock domain.

use super::*;
use nix::fcntl::{OFlag, openat};
use nix::sys::stat::Mode;
use nix::unistd::{UnlinkatFlags, unlinkat};
use runner_host::error::HostResult;
use runner_host::host_file::{self, DirMode};
use runner_host::lock::{self, ExistingTryLock, TryLock};
use runner_host::paths::{HomePaths, short_digest};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::{BufReader, BufWriter, Write};
use std::os::unix::fs::MetadataExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

#[cfg(test)]
mod tests;

const INDEX_LIMIT: usize = 1024 * 1024;

struct IndexWriter(Vec<u8>);

impl IndexWriter {
    fn new() -> Self {
        // Preallocate the fixed envelope: incremental Vec growth could otherwise
        // double a non-power-of-two capacity beyond the index limit.
        Self(Vec::with_capacity(MAX_ADMITTED_INDEX_BYTES))
    }
}

impl Write for IndexWriter {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > MAX_ADMITTED_INDEX_BYTES.saturating_sub(self.0.len()) {
            return Err(invalid("decoded cache index too large"));
        }
        self.0.extend_from_slice(bytes);
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

// Bound directory inodes as well as file count. Ordinary extraction remains
// available for deeper or unusually wide trees.
pub(super) fn admitted_paths(files: &[StorageFile]) -> bool {
    let mut parents = std::collections::HashSet::new();
    for file in files {
        let path = Path::new(&file.path);
        if path.components().any(|part| part.as_os_str().len() > 255) {
            return false;
        }
        for parent in path
            .ancestors()
            .skip(1)
            .filter(|path| !path.as_os_str().is_empty())
        {
            parents.insert(parent);
            if parents.len() > 64 {
                return false;
            }
        }
    }
    true
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Index {
    name: String,
    version: String,
    compressed_bytes: usize,
    files: Option<Vec<FileInfo>>,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct FileInfo {
    path: String,
    mode: u32,
    mtime: u64,
    size: usize,
    sha256: String,
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn check_cancel(cancel: &CancellationToken) -> io::Result<()> {
    if cancel.is_cancelled() {
        Err(io::Error::new(
            io::ErrorKind::Interrupted,
            "decoded cache stopped",
        ))
    } else {
        Ok(())
    }
}

#[cfg(test)]
pub(super) fn paths(home: &HomePaths, name: &str, version: &str) -> (PathBuf, PathBuf) {
    entry_paths(home, name, version, EntryKind::Positive)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum EntryKind {
    Positive,
    Rejection,
}

fn version_key(version: &str, kind: EntryKind) -> String {
    let version_hash = short_digest(version);
    match kind {
        // A v2 index can describe only the first gzip member, even when all
        // its file hashes match. Rebuild from the archive on a cache miss.
        EntryKind::Positive => format!("decoded-v3-{version_hash}"),
        EntryKind::Rejection => {
            format!("decoded-rejected-p{ADMISSION_POLICY_VERSION}-{version_hash}")
        }
    }
}

fn entry_paths(home: &HomePaths, name: &str, version: &str, kind: EntryKind) -> (PathBuf, PathBuf) {
    let key = EntryKey::new(name, version, kind);
    (key.directory(home), key.lock(home))
}

struct EntryKey<'a> {
    name: &'a str,
    version: &'a str,
    kind: EntryKind,
    name_hash: String,
    version_key: String,
}

impl<'a> EntryKey<'a> {
    fn new(name: &'a str, version: &'a str, kind: EntryKind) -> Self {
        // GC uses the same name/key lock and recursively accounts the entry's
        // files, including .tmp staging.
        Self {
            name,
            version,
            kind,
            name_hash: short_digest(name),
            version_key: version_key(version, kind),
        }
    }

    fn directory(&self, home: &HomePaths) -> PathBuf {
        let mut path = home.storages_dir();
        path.reserve(self.name_hash.len() + self.version_key.len() + 2);
        path.push(&self.name_hash);
        path.push(&self.version_key);
        path
    }

    fn lock(&self, home: &HomePaths) -> PathBuf {
        home.storage_lock_for_cache_key(&self.name_hash, &self.version_key)
    }

    fn open(&self, home: &HomePaths) -> io::Result<File> {
        open_version(home, &self.name_hash, &self.version_key)
    }

    fn touch(&self, home: &HomePaths, directory: &File) {
        // Refresh the entry that was validated under its lock.
        if let Err(error) = directory.set_modified(std::time::SystemTime::now()) {
            tracing::warn!(
                "touch_mtime: set_times failed for {}: {error}",
                self.directory(home).display()
            );
        }
    }
}

fn open_directory(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
}

fn open_version(home: &HomePaths, name_hash: &str, version_key: &str) -> io::Result<File> {
    let mut directory = open_directory(&home.storages_dir())?;
    for component in [name_hash, version_key] {
        directory = File::from(
            openat(
                &directory,
                component,
                OFlag::O_RDONLY | OFlag::O_DIRECTORY | OFlag::O_NOFOLLOW | OFlag::O_CLOEXEC,
                Mode::empty(),
            )
            .map_err(io::Error::from)?,
        );
    }
    Ok(directory)
}

fn read_index(root: &File) -> io::Result<Vec<u8>> {
    let mut file = File::from(
        openat(
            root,
            "index.json",
            OFlag::O_RDONLY | OFlag::O_NOFOLLOW | OFlag::O_NONBLOCK | OFlag::O_CLOEXEC,
            Mode::empty(),
        )
        .map_err(io::Error::from)?,
    );
    let metadata = file.metadata()?;
    if !metadata.is_file() || metadata.nlink() != 1 || metadata.len() > INDEX_LIMIT as u64 {
        return Err(invalid("invalid decoded cache file type or size"));
    }
    let mut bytes = vec![0; metadata.len() as usize];
    file.read_exact(&mut bytes)?;
    if file.read(&mut [0])? != 0 {
        return Err(invalid("decoded cache file grew during read"));
    }
    Ok(bytes)
}

/// Foreground lookup only opens positive extracted-file entries. Admission
/// rejections live in a separate version key, inspected only by background fill.
pub(super) fn read(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<Option<Vec<StorageFile>>> {
    read_entry(
        home,
        name,
        version,
        EntryKind::Positive,
        (storage_files::MAX_STORAGE_BYTES, storage_files::MAX_FILES),
        cancel,
        lock::try_acquire_existing_shared_or_missing_blocking,
    )?
    .into_ready_files()
}

pub(super) struct BatchReader<'a> {
    home: &'a HomePaths,
    cancel: &'a CancellationToken,
    locks: lock::ExistingSharedLockBatch,
}

impl<'a> BatchReader<'a> {
    pub(super) fn new(home: &'a HomePaths, cancel: &'a CancellationToken) -> Self {
        Self {
            home,
            cancel,
            locks: lock::ExistingSharedLockBatch::default(),
        }
    }

    pub(super) fn read(
        &mut self,
        name: &str,
        version: &str,
        content_budget: usize,
        file_budget: usize,
    ) -> io::Result<Option<Vec<StorageFile>>> {
        read_entry(
            self.home,
            name,
            version,
            EntryKind::Positive,
            (content_budget, file_budget),
            self.cancel,
            |path| self.locks.try_acquire_or_missing(path),
        )?
        .into_ready_files()
    }
}

enum LookupOutcome {
    Miss,
    Rejected,
    Ready(Vec<StorageFile>),
}

impl LookupOutcome {
    fn into_ready_files(self) -> io::Result<Option<Vec<StorageFile>>> {
        match self {
            Self::Miss => Ok(None),
            Self::Ready(files) => Ok(Some(files)),
            Self::Rejected => Err(invalid("decoded cache identity or admission mismatch")),
        }
    }
}

pub(super) fn is_rejected(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<bool> {
    match read_entry(
        home,
        name,
        version,
        EntryKind::Rejection,
        (0, 0),
        cancel,
        lock::try_acquire_existing_shared_or_missing_blocking,
    )? {
        LookupOutcome::Miss => Ok(false),
        LookupOutcome::Rejected => Ok(true),
        LookupOutcome::Ready(_) => Err(invalid("decoded cache identity or admission mismatch")),
    }
}

/// A fresh rejection can omit only optional warming of a still-present source.
/// Missing or busy source locks retain normal admission, which owns any refill.
pub(super) fn rejected_archive(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<bool> {
    check_cancel(cancel)?;
    let _source_lock = match lock::try_acquire_existing_shared_or_missing_blocking(
        &home.storage_lock(name, version),
    )
    .map_err(io::Error::other)?
    {
        ExistingTryLock::Acquired(lock) => lock,
        ExistingTryLock::Busy | ExistingTryLock::Missing => return Ok(false),
    };
    let source =
        match open_version(home, &short_digest(name), &short_digest(version)).and_then(|root| {
            openat(
                &root,
                "archive.tar.gz",
                OFlag::O_RDONLY | OFlag::O_NOFOLLOW | OFlag::O_NONBLOCK | OFlag::O_CLOEXEC,
                Mode::empty(),
            )
            .map(File::from)
            .map_err(io::Error::from)
        }) {
            Ok(source) => source,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
            Err(error) => return Err(error),
        };
    let metadata = source.metadata()?;
    if !metadata.is_file()
        || metadata.nlink() != 1
        || metadata.len() == 0
        || metadata.len() > crate::storage_cache::CACHE_MAX_SIZE
    {
        return Ok(false);
    }
    is_rejected(home, name, version, cancel)
}

fn read_entry(
    home: &HomePaths,
    name: &str,
    version: &str,
    kind: EntryKind,
    budget: (usize, usize),
    cancel: &CancellationToken,
    acquire_lock: impl FnOnce(&Path) -> HostResult<ExistingTryLock>,
) -> io::Result<LookupOutcome> {
    check_cancel(cancel)?;
    let key = EntryKey::new(name, version, kind);
    let path = key.directory(home);
    // Most first uses have no extracted entry. A miss needs no flock or lock
    // namespace walk. Present data is still reopened and validated under its
    // lock below; publication racing this probe can safely wait for the next run.
    match fs::symlink_metadata(&path) {
        Ok(metadata) if metadata.is_dir() => {}
        Ok(_) => return Err(invalid("decoded cache target is not a directory")),
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(LookupOutcome::Miss),
        Err(error) => return Err(error),
    }
    let lock_path = key.lock(home);
    let _lock = match acquire_lock(&lock_path).map_err(io::Error::other)? {
        ExistingTryLock::Acquired(lock) => lock,
        ExistingTryLock::Busy => return Ok(LookupOutcome::Miss),
        ExistingTryLock::Missing => {
            // Existing Runner GC removes free lock files independently from
            // their cached data. Recreate for the observed entry, then reopen
            // it under the validated lock (GC may have removed it meanwhile).
            match lock::try_acquire_or_busy_blocking(&lock_path).map_err(io::Error::other)? {
                TryLock::Acquired(lock) => lock,
                TryLock::Busy => return Ok(LookupOutcome::Miss),
            }
        }
    };
    read_locked_entry(home, &key, budget, cancel)
}

/// Caller holds the entry lock throughout validation and any dependent action.
fn read_locked_entry(
    home: &HomePaths,
    key: &EntryKey<'_>,
    (content_budget, file_budget): (usize, usize),
    cancel: &CancellationToken,
) -> io::Result<LookupOutcome> {
    let root = match key.open(home) {
        Ok(root) => root,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(LookupOutcome::Miss),
        Err(error) => return Err(error),
    };
    let encoded_index = read_index(&root)?;
    let index: Index = serde_json::from_slice(&encoded_index).map_err(io::Error::other)?;
    drop(encoded_index);
    if index.name != key.name
        || index.version != key.version
        || index.compressed_bytes > MAX_COMPRESSED_BYTES
        || index.files.is_none() != (key.kind == EntryKind::Rejection)
    {
        return Err(invalid("decoded cache identity or admission mismatch"));
    }
    let Some(metadata) = index.files else {
        key.touch(home, &root);
        return Ok(LookupOutcome::Rejected);
    };
    if index.compressed_bytes == 0
        || metadata.is_empty()
        || metadata.len() > storage_files::MAX_FILES
    {
        return Err(invalid("invalid decoded cache file count"));
    }
    let mut files = metadata
        .iter()
        .map(|entry| StorageFile {
            path: entry.path.clone(),
            mode: entry.mode,
            mtime: entry.mtime,
            content: Vec::new(),
        })
        .collect::<Vec<_>>();
    storage_files::validate_files(&files)?;
    if !admitted_paths(&files) {
        return Err(invalid("decoded cache directory limit exceeded"));
    }
    let mut total = 0usize;
    for entry in &metadata {
        if entry.size > storage_files::MAX_FILE_BYTES
            || entry.sha256.len() != 64
            || !entry.sha256.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(invalid("invalid decoded cache file metadata"));
        }
        total = total
            .checked_add(entry.size)
            .ok_or_else(|| invalid("decoded size overflow"))?;
    }
    if total > storage_files::MAX_STORAGE_BYTES || total > index.compressed_bytes.saturating_mul(4)
    {
        return Err(invalid("decoded cache expansion exceeds admission"));
    }
    if total > content_budget || files.len() > file_budget {
        // A valid optional entry can miss either batch budget without reading its
        // bodies. Later smaller entries may fit; malformed metadata remains an error.
        return Ok(LookupOutcome::Miss);
    }
    let data = File::from(
        openat(
            &root,
            "data.bin",
            OFlag::O_RDONLY | OFlag::O_NOFOLLOW | OFlag::O_CLOEXEC | OFlag::O_NONBLOCK,
            Mode::empty(),
        )
        .map_err(io::Error::from)?,
    );
    let attributes = data.metadata()?;
    if !attributes.is_file() || attributes.nlink() != 1 || attributes.len() != total as u64 {
        return Err(invalid("invalid decoded cache payload type or size"));
    }
    // Keep one small read buffer, rather than a second storage-sized allocation.
    let mut data = BufReader::new(data);
    for (file, entry) in files.iter_mut().zip(metadata) {
        check_cancel(cancel)?;
        file.content = vec![0; entry.size];
        data.read_exact(&mut file.content)?;
        let mut digest = [0; 64];
        hex::encode_to_slice(Sha256::digest(&file.content), &mut digest)
            .map_err(io::Error::other)?;
        if digest != entry.sha256.as_bytes() {
            return Err(invalid("decoded cache content mismatch"));
        }
    }
    if data.read(&mut [0])? != 0 {
        return Err(invalid("decoded cache payload grew during read"));
    }
    check_cancel(cancel)?;
    key.touch(home, &root);
    Ok(LookupOutcome::Ready(files))
}

pub(super) fn retire_archive(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<bool> {
    check_cancel(cancel)?;
    // Take the archive's exclusive lock first, without waiting on readers.
    // Warming drops this source lock before publishing its extracted entry.
    let _source =
        match lock::try_acquire_existing_or_missing_blocking(&home.storage_lock(name, version))
            .map_err(io::Error::other)?
        {
            ExistingTryLock::Acquired(lock) => lock,
            ExistingTryLock::Busy => return Ok(false),
            ExistingTryLock::Missing => {
                // Orphan-lock GC can retain the archive while removing its
                // free lock. Recreate only for observed data, then reopen and
                // validate both entries under their locks below.
                match fs::symlink_metadata(
                    home.storage_cache_dir(name, version).join("archive.tar.gz"),
                ) {
                    Ok(_) => {}
                    Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
                    Err(error) => return Err(error),
                }
                match lock::try_acquire_or_busy_blocking(&home.storage_lock(name, version))
                    .map_err(io::Error::other)?
                {
                    TryLock::Acquired(lock) => lock,
                    TryLock::Busy => return Ok(false),
                }
            }
        };
    let archive_root = match open_version(home, &short_digest(name), &short_digest(version)) {
        Ok(root) => root,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(error),
    };
    let archive = match openat(
        &archive_root,
        "archive.tar.gz",
        OFlag::O_RDONLY | OFlag::O_NOFOLLOW | OFlag::O_NONBLOCK | OFlag::O_CLOEXEC,
        Mode::empty(),
    ) {
        Ok(file) => File::from(file),
        Err(nix::errno::Errno::ENOENT) => return Ok(false),
        Err(error) => return Err(error.into()),
    };
    let metadata = archive.metadata()?;
    if !metadata.is_file() || metadata.nlink() != 1 {
        return Err(invalid(
            "retired storage archive is not a regular private file",
        ));
    }
    let replacement_key = EntryKey::new(name, version, EntryKind::Positive);
    let replacement_lock = replacement_key.lock(home);
    let _replacement =
        match lock::try_acquire_existing_shared_or_missing_blocking(&replacement_lock)
            .map_err(io::Error::other)?
        {
            ExistingTryLock::Acquired(lock) => lock,
            ExistingTryLock::Busy | ExistingTryLock::Missing => return Ok(false),
        };
    if read_locked_entry(
        home,
        &replacement_key,
        (storage_files::MAX_STORAGE_BYTES, storage_files::MAX_FILES),
        cancel,
    )?
    .into_ready_files()?
    .is_none()
    {
        return Ok(false);
    }
    check_cancel(cancel)?;
    // The archive and decoded replacement stay protected until deletion completes.
    // Directory FDs prevent cache-parent symlinks redirecting the deletion.
    unlinkat(&archive_root, "archive.tar.gz", UnlinkatFlags::NoRemoveDir)
        .map_err(io::Error::from)?;
    let storages = open_directory(&home.storages_dir())?;
    let parent = openat(
        &storages,
        short_digest(name).as_str(),
        OFlag::O_RDONLY | OFlag::O_DIRECTORY | OFlag::O_NOFOLLOW | OFlag::O_CLOEXEC,
        Mode::empty(),
    )
    .map_err(io::Error::from)?;
    match unlinkat(
        &parent,
        short_digest(version).as_str(),
        UnlinkatFlags::RemoveDir,
    ) {
        Ok(()) | Err(nix::errno::Errno::ENOTEMPTY) => Ok(true),
        Err(error) => Err(error.into()),
    }
}

pub(super) fn encode_index(
    name: &str,
    version: &str,
    compressed_bytes: usize,
    files: Option<&[StorageFile]>,
) -> io::Result<Vec<u8>> {
    let metadata = files.map(|files| {
        files
            .iter()
            .map(|file| FileInfo {
                path: file.path.clone(),
                mode: file.mode,
                mtime: file.mtime,
                size: file.content.len(),
                sha256: hex::encode(Sha256::digest(&file.content)),
            })
            .collect()
    });
    let mut writer = IndexWriter::new();
    serde_json::to_writer(
        &mut writer,
        &Index {
            name: name.to_owned(),
            version: version.to_owned(),
            compressed_bytes,
            files: metadata,
        },
    )
    .map_err(|error| {
        io::Error::new(error.io_error_kind().unwrap_or(io::ErrorKind::Other), error)
    })?;
    Ok(writer.0)
}

pub(super) fn publish(
    home: &HomePaths,
    name: &str,
    version: &str,
    compressed_bytes: usize,
    files: Option<&[StorageFile]>,
    cancel: &CancellationToken,
) -> io::Result<()> {
    check_cancel(cancel)?;
    let kind = if files.is_some() {
        EntryKind::Positive
    } else {
        EntryKind::Rejection
    };
    let (path, lock_path) = entry_paths(home, name, version, kind);
    let _lock = match lock::try_acquire_or_busy_blocking(&lock_path).map_err(io::Error::other)? {
        TryLock::Acquired(lock) => lock,
        TryLock::Busy => return Ok(()),
    };
    match fs::symlink_metadata(&path) {
        Ok(metadata) if metadata.is_dir() => return Ok(()),
        Ok(_) => return Err(invalid("decoded cache target is not a directory")),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    let parent = path
        .parent()
        .ok_or_else(|| invalid("missing decoded cache parent"))?;
    host_file::ensure_dir(parent, DirMode::TrustedParent, "decoded cache parent")?;
    let staging = path.with_extension("tmp");
    match fs::symlink_metadata(&staging) {
        Ok(metadata) if metadata.is_dir() => fs::remove_dir_all(&staging)?,
        Ok(_) => return Err(invalid("decoded staging is not a directory")),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    host_file::ensure_dir(&staging, DirMode::Private, "decoded cache staging")?;
    // The exact .tmp path shares the final entry's lock with existing GC.
    let operation = (|| {
        if let Some(files) = files {
            storage_files::validate_files(files)?;
            if files.iter().map(|file| file.path.len()).sum::<usize>() > MAX_ADMITTED_PATH_BYTES {
                return Err(invalid("decoded cache paths exceed publication admission"));
            }
            if !admitted_paths(files) {
                return Err(invalid("decoded cache directory limit exceeded"));
            }
        }
        let index = encode_index(name, version, compressed_bytes, files)?;
        if let Some(files) = files {
            let output = OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
                .open(staging.join("data.bin"))?;
            let mut output = BufWriter::new(output);
            for file in files {
                check_cancel(cancel)?;
                output.write_all(&file.content)?;
            }
            output.flush()?;
            output.get_ref().sync_all()?;
        }
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(staging.join("index.json"))?;
        output.write_all(&index)?;
        output.sync_all()?;
        check_cancel(cancel)?;
        open_directory(&staging)?.sync_all()?;
        fs::rename(&staging, &path)?;
        open_directory(parent)?.sync_all()?;
        Ok(())
    })();
    // A failed optional fill must not leave live work after its lock drops.
    if operation.is_err()
        && let Err(error) = fs::remove_dir_all(&staging)
        && error.kind() != io::ErrorKind::NotFound
    {
        tracing::warn!(%error, "failed to clean extracted cache staging; storage GC will retry");
    }
    operation
}
