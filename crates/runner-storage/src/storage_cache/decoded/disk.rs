//! Immutable extracted files in the existing storage-cache GC/lock domain.

use super::*;
use nix::errno::Errno;
use nix::fcntl::{AtFlags, OFlag, openat};
use nix::sys::stat::{Mode, fstatat};
use nix::unistd::{UnlinkatFlags, unlinkat};
use runner_host::error::HostResult;
use runner_host::host_file::{self, DirMode};
use runner_host::lock::{self, ExistingTryLock, TryLock};
use runner_host::paths::{HomePaths, short_digest};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::ffi::{CStr, CString};
use std::fs::{self, File, OpenOptions};
use std::io::{BufWriter, Write};
use std::os::unix::fs::MetadataExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, SystemTime};

#[cfg(test)]
mod tests;

const INDEX_LIMIT: usize = 1024 * 1024;
// Reuse one bounded read buffer across entries instead of allocating an 8 KiB
// BufReader per entry or pinning a storage-sized buffer.
const SCRATCH_RETAIN_LIMIT: usize = 64 * 1024;
// Production storage-cache GC protects entries younger than GC_MIN_AGE (10 min).
// Spread mtime refreshes deterministically across [4 min, 8 min] so active
// entries remain within GC_MIN_AGE while avoiding synchronized 235-entry
// futimens spikes when skills were warmed together.
const MTIME_TOUCH_MIN_INTERVAL: Duration = Duration::from_secs(4 * 60);
const MTIME_TOUCH_JITTER_SECS: u64 = 4 * 60;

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

#[derive(Clone, Copy, PartialEq, Eq)]
enum VerifyContent {
    Sha256,
    Skip,
}

#[derive(Debug)]
pub(super) struct ReadyEntry {
    pub(super) files: Vec<StorageFile>,
    pub(super) archive_retirement_candidate: bool,
}

#[derive(Debug)]
pub(super) enum SpeculativeLookup {
    Miss,
    Ready(ReadyEntry),
    /// Metadata was valid, but reserving the payload would exceed the parallel
    /// in-flight envelope. The ordered commit pass retries serially only if
    /// remaining batch budgets still allow it.
    DeferredForOrder {
        total: usize,
        file_count: usize,
    },
    /// Metadata was valid, but reading/validating `data.bin` failed during
    /// speculative I/O. Propagated only if remaining sequential batch budgets
    /// would have admitted the entry, preserving `read_batch_serial` semantics.
    BodyError {
        total: usize,
        file_count: usize,
        error: io::Error,
    },
}

pub(super) struct SpeculativeBudget {
    bytes_limit: usize,
    files_limit: usize,
    bytes_used: AtomicUsize,
    files_used: AtomicUsize,
}

impl SpeculativeBudget {
    pub(super) fn new(bytes_limit: usize, files_limit: usize) -> Self {
        Self {
            bytes_limit,
            files_limit,
            bytes_used: AtomicUsize::new(0),
            files_used: AtomicUsize::new(0),
        }
    }

    fn try_reserve(&self, bytes: usize, files: usize) -> Option<SpeculativeReservation<'_>> {
        if !try_add_bounded(&self.bytes_used, bytes, self.bytes_limit) {
            return None;
        }
        if !try_add_bounded(&self.files_used, files, self.files_limit) {
            self.bytes_used.fetch_sub(bytes, Ordering::AcqRel);
            return None;
        }
        Some(SpeculativeReservation {
            budget: self,
            bytes,
            files,
            armed: true,
        })
    }
}

struct SpeculativeReservation<'a> {
    budget: &'a SpeculativeBudget,
    bytes: usize,
    files: usize,
    armed: bool,
}

impl SpeculativeReservation<'_> {
    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for SpeculativeReservation<'_> {
    fn drop(&mut self) {
        if self.armed {
            self.budget
                .bytes_used
                .fetch_sub(self.bytes, Ordering::AcqRel);
            self.budget
                .files_used
                .fetch_sub(self.files, Ordering::AcqRel);
        }
    }
}

fn try_add_bounded(counter: &AtomicUsize, delta: usize, limit: usize) -> bool {
    let mut current = counter.load(Ordering::Acquire);
    loop {
        let Some(next) = current.checked_add(delta) else {
            return false;
        };
        if next > limit {
            return false;
        }
        match counter.compare_exchange_weak(current, next, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return true,
            Err(observed) => current = observed,
        }
    }
}

enum ReadBudget<'a> {
    Fixed { content: usize, files: usize },
    Speculative(&'a SpeculativeBudget),
}

fn version_key_from_hash(version_hash: &str, kind: EntryKind) -> String {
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
    version_hash: String,
    version_key: String,
}

impl<'a> EntryKey<'a> {
    fn new(name: &'a str, version: &'a str, kind: EntryKind) -> Self {
        // GC uses the same name/key lock and recursively accounts the entry's
        // files, including .tmp staging.
        let version_hash = short_digest(version);
        let version_key = version_key_from_hash(&version_hash, kind);
        Self {
            name,
            version,
            kind,
            name_hash: short_digest(name),
            version_hash,
            version_key,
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

    fn touch_interval(&self) -> Duration {
        let mut acc: u64 = 0;
        for byte in self.name_hash.bytes().chain(self.version_key.bytes()) {
            acc = acc.wrapping_mul(131).wrapping_add(u64::from(byte));
        }
        MTIME_TOUCH_MIN_INTERVAL + Duration::from_secs(acc % (MTIME_TOUCH_JITTER_SECS + 1))
    }

    fn touch(&self, home: &HomePaths, directory: &File) {
        self.touch_at(home, directory, SystemTime::now());
    }

    fn touch_at(&self, home: &HomePaths, directory: &File, now: SystemTime) {
        let interval = self.touch_interval();
        let should_touch = match directory.metadata().and_then(|meta| meta.modified()) {
            Ok(modified) => match now.duration_since(modified) {
                Ok(age) => age >= interval,
                // Future mtime (e.g., slight wall-clock step backward): cache_gc
                // already treats age as zero, so skip writing.
                Err(_) => false,
            },
            Err(_) => true,
        };
        if !should_touch {
            return;
        }
        // Refresh the entry that was validated under its lock.
        if let Err(error) = directory.set_modified(now) {
            tracing::warn!(
                "touch_mtime: set_times failed for {}: {error}",
                self.directory(home).display()
            );
        }
    }
}

fn with_rel_cstr<R>(first: &str, second: &str, f: impl FnOnce(&CStr) -> R) -> R {
    let mut stack = [0u8; 96];
    if let Some(total) = first
        .len()
        .checked_add(1)
        .and_then(|len| len.checked_add(second.len()))
        .and_then(|len| len.checked_add(1))
        && let Some(buf) = stack.get_mut(..total)
    {
        let mut cursor: &mut [u8] = buf;
        if cursor.write_all(first.as_bytes()).is_ok()
            && cursor.write_all(b"/").is_ok()
            && cursor.write_all(second.as_bytes()).is_ok()
            && cursor.write_all(b"\0").is_ok()
            && let Ok(cstr) = CStr::from_bytes_with_nul(buf)
        {
            return f(cstr);
        }
    }
    let mut owned = Vec::with_capacity(first.len() + second.len() + 2);
    owned.extend_from_slice(first.as_bytes());
    owned.push(b'/');
    owned.extend_from_slice(second.as_bytes());
    if let Ok(cstring) = CString::new(owned) {
        return f(cstring.as_c_str());
    }
    f(c"")
}

fn open_directory(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
}

fn open_optional_directory(path: &Path) -> io::Result<Option<File>> {
    match open_directory(path) {
        Ok(directory) => Ok(Some(directory)),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

fn open_version_at(
    storages_dir: &File,
    name_hash: &str,
    version_key: &str,
) -> io::Result<(File, File)> {
    let name_dir = File::from(
        openat(
            storages_dir,
            name_hash,
            OFlag::O_RDONLY | OFlag::O_DIRECTORY | OFlag::O_NOFOLLOW | OFlag::O_CLOEXEC,
            Mode::empty(),
        )
        .map_err(io::Error::from)?,
    );
    let version_dir = File::from(
        openat(
            &name_dir,
            version_key,
            OFlag::O_RDONLY | OFlag::O_DIRECTORY | OFlag::O_NOFOLLOW | OFlag::O_CLOEXEC,
            Mode::empty(),
        )
        .map_err(io::Error::from)?,
    );
    Ok((name_dir, version_dir))
}

fn open_version(home: &HomePaths, name_hash: &str, version_key: &str) -> io::Result<File> {
    let storages_dir = open_directory(&home.storages_dir())?;
    let (_name_dir, version_dir) = open_version_at(&storages_dir, name_hash, version_key)?;
    Ok(version_dir)
}

fn probe_entry_at(storages_dir: &File, name_hash: &str, version_key: &str) -> io::Result<bool> {
    // Most first uses have no extracted entry. A miss needs no flock or lock
    // namespace walk. Present data is still reopened and validated under its
    // lock below; publication racing this probe can safely wait for the next run.
    let result = with_rel_cstr(name_hash, version_key, |rel| {
        fstatat(storages_dir, rel, AtFlags::AT_SYMLINK_NOFOLLOW)
    });
    match result {
        Ok(stat) if (stat.st_mode & libc::S_IFMT) == libc::S_IFDIR => Ok(true),
        Ok(_) => Err(invalid("decoded cache target is not a directory")),
        Err(Errno::ENOENT) => Ok(false),
        Err(error) => Err(error.into()),
    }
}

fn has_archive_retirement_candidate(name_dir: &File, version_hash: &str) -> bool {
    // Only a scheduling hint, not authority to delete. An absent archive must
    // not repeatedly consume the bounded background queue. Errors are handled
    // by retirement, not allowed to break a valid extracted-file delivery.
    !matches!(
        with_rel_cstr(version_hash, "archive.tar.gz", |rel| {
            fstatat(name_dir, rel, AtFlags::AT_SYMLINK_NOFOLLOW)
        }),
        Err(Errno::ENOENT)
    )
}

fn read_index_into<'a>(root: &File, scratch: &'a mut Vec<u8>) -> io::Result<&'a [u8]> {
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
    let len = metadata.len() as usize;
    if scratch.len() < len {
        scratch.resize(len, 0);
    }
    let slice = scratch
        .get_mut(..len)
        .ok_or_else(|| io::Error::other("index scratch slice out of bounds"))?;
    file.read_exact(slice)?;
    if file.read(&mut [0])? != 0 {
        return Err(invalid("decoded cache file grew during read"));
    }
    scratch
        .get(..len)
        .ok_or_else(|| io::Error::other("index scratch slice out of bounds"))
}

struct ScratchReader<'a> {
    file: File,
    buf: &'a mut [u8],
    pos: usize,
    filled: usize,
}

impl<'a> ScratchReader<'a> {
    fn new(file: File, scratch: &'a mut Vec<u8>, total_bytes: usize) -> Self {
        let target = total_bytes.min(SCRATCH_RETAIN_LIMIT);
        if scratch.len() < target {
            scratch.resize(target, 0);
        }
        let buf = scratch.get_mut(..target).unwrap_or_default();
        Self {
            file,
            buf,
            pos: 0,
            filled: 0,
        }
    }

    fn read_exact_vec(&mut self, len: usize) -> io::Result<Vec<u8>> {
        if len == 0 {
            return Ok(Vec::new());
        }
        let mut out = Vec::with_capacity(len);
        while out.len() < len {
            let remaining = len - out.len();
            if self.pos < self.filled {
                let available = self.filled - self.pos;
                let take = remaining.min(available);
                let chunk = self
                    .buf
                    .get(self.pos..self.pos + take)
                    .ok_or_else(|| io::Error::other("scratch reader slice out of bounds"))?;
                out.extend_from_slice(chunk);
                self.pos += take;
                continue;
            }
            if remaining >= self.buf.len() {
                let start = out.len();
                out.resize(len, 0);
                let dst = out
                    .get_mut(start..len)
                    .ok_or_else(|| io::Error::other("output slice out of bounds"))?;
                self.file.read_exact(dst)?;
                break;
            }
            self.pos = 0;
            self.filled = loop {
                match self.file.read(self.buf) {
                    Ok(0) => {
                        return Err(io::Error::new(
                            io::ErrorKind::UnexpectedEof,
                            "failed to fill whole buffer",
                        ));
                    }
                    Ok(n) => break n,
                    Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                    Err(error) => return Err(error),
                }
            };
        }
        Ok(out)
    }

    fn is_at_eof(&mut self) -> io::Result<bool> {
        if self.pos < self.filled {
            return Ok(false);
        }
        let mut extra = [0u8; 1];
        loop {
            match self.file.read(&mut extra) {
                Ok(0) => return Ok(true),
                Ok(_) => return Ok(false),
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(error),
            }
        }
    }
}

struct CachedStoragesDir {
    path: PathBuf,
    directory: File,
    attributes: fs::Metadata,
}

impl CachedStoragesDir {
    fn open(path: PathBuf) -> io::Result<Option<Self>> {
        let Some(directory) = open_optional_directory(&path)? else {
            return Ok(None);
        };
        let attributes = directory.metadata()?;
        Ok(Some(Self {
            path,
            directory,
            attributes,
        }))
    }

    fn is_current(&self) -> bool {
        fs::symlink_metadata(&self.path).is_ok_and(|current| {
            current.dev() == self.attributes.dev()
                && current.ino() == self.attributes.ino()
                && current.uid() == self.attributes.uid()
                && current.mode() == self.attributes.mode()
        })
    }
}

/// Background lookup and integrity checks verify full per-file SHA-256 digests.
/// Admission rejections live in a separate version key, inspected only by background fill.
pub(super) fn read(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<Option<Vec<StorageFile>>> {
    check_cancel(cancel)?;
    let Some(storages_dir) = open_optional_directory(&home.storages_dir())? else {
        return Ok(None);
    };
    let mut scratch = Vec::new();
    match read_entry_at(
        home,
        &storages_dir,
        name,
        version,
        EntryKind::Positive,
        ReadBudget::Fixed {
            content: storage_files::MAX_STORAGE_BYTES,
            files: storage_files::MAX_FILES,
        },
        VerifyContent::Sha256,
        cancel,
        &mut scratch,
        lock::try_acquire_existing_shared_or_missing_blocking,
    )? {
        LookupOutcome::Miss => Ok(None),
        LookupOutcome::Ready(entry) => Ok(Some(entry.files)),
        LookupOutcome::Rejected
        | LookupOutcome::DeferredForOrder { .. }
        | LookupOutcome::BodyError { .. } => {
            Err(invalid("decoded cache identity or admission mismatch"))
        }
    }
}

pub(super) struct BatchReader<'a> {
    home: &'a HomePaths,
    cancel: &'a CancellationToken,
    locks: lock::ExistingSharedLockBatch,
    storages_dir: Option<CachedStoragesDir>,
    scratch: Vec<u8>,
}

impl<'a> BatchReader<'a> {
    pub(super) fn new(home: &'a HomePaths, cancel: &'a CancellationToken) -> Self {
        Self {
            home,
            cancel,
            locks: lock::ExistingSharedLockBatch::default(),
            storages_dir: None,
            scratch: Vec::new(),
        }
    }

    fn ensure_storages_dir(&mut self) -> io::Result<bool> {
        let reuse = self
            .storages_dir
            .as_ref()
            .is_some_and(CachedStoragesDir::is_current);
        if !reuse {
            self.storages_dir = None;
            self.storages_dir = CachedStoragesDir::open(self.home.storages_dir())?;
        }
        Ok(self.storages_dir.is_some())
    }

    pub(super) fn read(
        &mut self,
        name: &str,
        version: &str,
        content_budget: usize,
        file_budget: usize,
    ) -> io::Result<Option<ReadyEntry>> {
        check_cancel(self.cancel)?;
        if !self.ensure_storages_dir()? {
            return Ok(None);
        }
        let Some(storages) = self.storages_dir.as_ref() else {
            return Ok(None);
        };
        match read_entry_at(
            self.home,
            &storages.directory,
            name,
            version,
            EntryKind::Positive,
            ReadBudget::Fixed {
                content: content_budget,
                files: file_budget,
            },
            VerifyContent::Skip,
            self.cancel,
            &mut self.scratch,
            |path| self.locks.try_acquire_or_missing(path),
        )? {
            LookupOutcome::Miss => Ok(None),
            LookupOutcome::Ready(entry) => Ok(Some(entry)),
            LookupOutcome::Rejected
            | LookupOutcome::DeferredForOrder { .. }
            | LookupOutcome::BodyError { .. } => {
                Err(invalid("decoded cache identity or admission mismatch"))
            }
        }
    }

    pub(super) fn read_speculative(
        &mut self,
        name: &str,
        version: &str,
        budget: &SpeculativeBudget,
    ) -> io::Result<SpeculativeLookup> {
        check_cancel(self.cancel)?;
        if !self.ensure_storages_dir()? {
            return Ok(SpeculativeLookup::Miss);
        }
        let Some(storages) = self.storages_dir.as_ref() else {
            return Ok(SpeculativeLookup::Miss);
        };
        match read_entry_at(
            self.home,
            &storages.directory,
            name,
            version,
            EntryKind::Positive,
            ReadBudget::Speculative(budget),
            VerifyContent::Skip,
            self.cancel,
            &mut self.scratch,
            |path| self.locks.try_acquire_or_missing(path),
        )? {
            LookupOutcome::Miss => Ok(SpeculativeLookup::Miss),
            LookupOutcome::Ready(entry) => Ok(SpeculativeLookup::Ready(entry)),
            LookupOutcome::DeferredForOrder { total, file_count } => {
                Ok(SpeculativeLookup::DeferredForOrder { total, file_count })
            }
            LookupOutcome::BodyError {
                total,
                file_count,
                error,
            } => Ok(SpeculativeLookup::BodyError {
                total,
                file_count,
                error,
            }),
            LookupOutcome::Rejected => Err(invalid("decoded cache identity or admission mismatch")),
        }
    }
}

enum LookupOutcome {
    Miss,
    Rejected,
    Ready(ReadyEntry),
    DeferredForOrder {
        total: usize,
        file_count: usize,
    },
    BodyError {
        total: usize,
        file_count: usize,
        error: io::Error,
    },
}

pub(super) fn is_rejected(
    home: &HomePaths,
    name: &str,
    version: &str,
    cancel: &CancellationToken,
) -> io::Result<bool> {
    check_cancel(cancel)?;
    let Some(storages_dir) = open_optional_directory(&home.storages_dir())? else {
        return Ok(false);
    };
    let mut scratch = Vec::new();
    match read_entry_at(
        home,
        &storages_dir,
        name,
        version,
        EntryKind::Rejection,
        ReadBudget::Fixed {
            content: 0,
            files: 0,
        },
        VerifyContent::Sha256,
        cancel,
        &mut scratch,
        lock::try_acquire_existing_shared_or_missing_blocking,
    )? {
        LookupOutcome::Miss => Ok(false),
        LookupOutcome::Rejected => Ok(true),
        LookupOutcome::Ready(_)
        | LookupOutcome::DeferredForOrder { .. }
        | LookupOutcome::BodyError { .. } => {
            Err(invalid("decoded cache identity or admission mismatch"))
        }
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

#[allow(clippy::too_many_arguments)]
fn read_entry_at(
    home: &HomePaths,
    storages_dir: &File,
    name: &str,
    version: &str,
    kind: EntryKind,
    budget: ReadBudget<'_>,
    verify: VerifyContent,
    cancel: &CancellationToken,
    scratch: &mut Vec<u8>,
    acquire_lock: impl FnOnce(&Path) -> HostResult<ExistingTryLock>,
) -> io::Result<LookupOutcome> {
    check_cancel(cancel)?;
    let key = EntryKey::new(name, version, kind);
    if !probe_entry_at(storages_dir, &key.name_hash, &key.version_key)? {
        return Ok(LookupOutcome::Miss);
    }
    let lock_path = key.lock(home);
    let _lock = match acquire_lock(&lock_path).map_err(io::Error::other)? {
        ExistingTryLock::Acquired(lock) => lock,
        ExistingTryLock::Busy => return Ok(LookupOutcome::Miss),
        ExistingTryLock::Missing => {
            // Existing Runner GC removes free lock files independently from
            // their cached data. Recreate for the observed entry with a shared
            // flock so concurrent readers do not block one another, then reopen
            // the entry under the validated lock (GC may have removed it meanwhile).
            match lock::try_acquire_shared_or_busy_blocking(&lock_path).map_err(io::Error::other)? {
                TryLock::Acquired(lock) => lock,
                TryLock::Busy => return Ok(LookupOutcome::Miss),
            }
        }
    };
    read_locked_entry_at(home, storages_dir, &key, budget, verify, cancel, scratch)
}

/// Caller holds the entry lock throughout validation and any dependent action.
fn read_locked_entry_at(
    home: &HomePaths,
    storages_dir: &File,
    key: &EntryKey<'_>,
    budget: ReadBudget<'_>,
    verify: VerifyContent,
    cancel: &CancellationToken,
    scratch: &mut Vec<u8>,
) -> io::Result<LookupOutcome> {
    let (name_dir, root) = match open_version_at(storages_dir, &key.name_hash, &key.version_key) {
        Ok(dirs) => dirs,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(LookupOutcome::Miss),
        Err(error) => return Err(error),
    };
    let index_bytes = read_index_into(&root, scratch)?;
    let index: Index = serde_json::from_slice(index_bytes).map_err(io::Error::other)?;
    if scratch.capacity() > SCRATCH_RETAIN_LIMIT {
        scratch.truncate(SCRATCH_RETAIN_LIMIT);
        scratch.shrink_to(SCRATCH_RETAIN_LIMIT);
    }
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
            || !entry
                .sha256
                .bytes()
                .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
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
    let mut reservation = match budget {
        ReadBudget::Fixed {
            content: content_budget,
            files: file_budget,
        } => {
            if total > content_budget || files.len() > file_budget {
                // A valid optional entry can miss either batch budget without reading its
                // bodies. Later smaller entries may fit; malformed metadata remains an error.
                return Ok(LookupOutcome::Miss);
            }
            None
        }
        ReadBudget::Speculative(speculative) => match speculative.try_reserve(total, files.len()) {
            Some(guard) => Some(guard),
            None => {
                return Ok(LookupOutcome::DeferredForOrder {
                    total,
                    file_count: files.len(),
                });
            }
        },
    };
    if let Err(error) =
        read_entry_payload(&root, &mut files, metadata, total, verify, cancel, scratch)
    {
        if reservation.is_some()
            && !(error.kind() == io::ErrorKind::Interrupted && cancel.is_cancelled())
        {
            return Ok(LookupOutcome::BodyError {
                total,
                file_count: files.len(),
                error,
            });
        }
        return Err(error);
    }
    check_cancel(cancel)?;
    key.touch(home, &root);
    let archive_retirement_candidate =
        has_archive_retirement_candidate(&name_dir, &key.version_hash);
    if let Some(guard) = reservation.as_mut() {
        guard.disarm();
    }
    Ok(LookupOutcome::Ready(ReadyEntry {
        files,
        archive_retirement_candidate,
    }))
}

fn read_entry_payload(
    root: &File,
    files: &mut [StorageFile],
    metadata: Vec<FileInfo>,
    total: usize,
    verify: VerifyContent,
    cancel: &CancellationToken,
    scratch: &mut Vec<u8>,
) -> io::Result<()> {
    let data = File::from(
        openat(
            root,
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
    // Keep one bounded reusable read buffer, rather than a second storage-sized allocation.
    let mut data = ScratchReader::new(data, scratch, total);
    for (file, entry) in files.iter_mut().zip(metadata) {
        check_cancel(cancel)?;
        file.content = data.read_exact_vec(entry.size)?;
        if verify == VerifyContent::Sha256 {
            let mut digest = [0; 64];
            hex::encode_to_slice(Sha256::digest(&file.content), &mut digest)
                .map_err(io::Error::other)?;
            if digest != entry.sha256.as_bytes() {
                return Err(invalid("decoded cache content mismatch"));
            }
        }
    }
    if !data.is_at_eof()? {
        return Err(invalid("decoded cache payload grew during read"));
    }
    Ok(())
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
    let source_lock_path = home.storage_lock(name, version);
    let source = match lock::try_acquire_existing_or_missing_blocking(&source_lock_path)
        .map_err(io::Error::other)?
    {
        ExistingTryLock::Acquired(lock) => lock,
        ExistingTryLock::Busy => return Ok(false),
        ExistingTryLock::Missing => {
            // Orphan-lock GC can retain the archive while removing its
            // free lock. Recreate only for observed data, then reopen and
            // validate both entries under their locks below.
            match fs::symlink_metadata(home.storage_cache_dir(name, version).join("archive.tar.gz"))
            {
                Ok(_) => {}
                Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(false),
                Err(error) => return Err(error),
            }
            match lock::try_acquire_or_busy_blocking(&source_lock_path).map_err(io::Error::other)? {
                TryLock::Acquired(lock) => lock,
                TryLock::Busy => return Ok(false),
            }
        }
    };
    let Some(storages) = open_optional_directory(&home.storages_dir())? else {
        return Ok(false);
    };
    let name_hash = short_digest(name);
    let version_hash = short_digest(version);
    let (parent, archive_root) = match open_version_at(&storages, &name_hash, &version_hash) {
        Ok(dirs) => dirs,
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
        Err(Errno::ENOENT) => return Ok(false),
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
    let mut scratch = Vec::new();
    match read_locked_entry_at(
        home,
        &storages,
        &replacement_key,
        ReadBudget::Fixed {
            content: storage_files::MAX_STORAGE_BYTES,
            files: storage_files::MAX_FILES,
        },
        VerifyContent::Sha256,
        cancel,
        &mut scratch,
    )? {
        LookupOutcome::Ready(_) => {}
        LookupOutcome::Miss => return Ok(false),
        LookupOutcome::Rejected
        | LookupOutcome::DeferredForOrder { .. }
        | LookupOutcome::BodyError { .. } => {
            return Err(invalid("decoded cache identity or admission mismatch"));
        }
    }
    check_cancel(cancel)?;
    // The archive and decoded replacement stay protected until deletion completes.
    // Directory FDs prevent cache-parent symlinks redirecting the deletion.
    unlinkat(&archive_root, "archive.tar.gz", UnlinkatFlags::NoRemoveDir)
        .map_err(io::Error::from)?;
    match unlinkat(&parent, version_hash.as_str(), UnlinkatFlags::RemoveDir) {
        Ok(()) => {
            let lock_name = source_lock_path.to_string_lossy();
            runner_host::gc::remove_unused_lock_after_probe_blocking(
                &source_lock_path,
                source,
                &lock_name,
                false,
            );
            Ok(true)
        }
        Err(Errno::ENOTEMPTY) => Ok(true),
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
