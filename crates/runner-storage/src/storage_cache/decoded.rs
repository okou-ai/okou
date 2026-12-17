//! Persistent extracted files with bounded in-flight memory and worker ownership.

#[cfg(test)]
use bytes::Bytes;
use guest_contracts::storage_files::{self, StorageFile};
use runner_host::paths::HomePaths;
use std::io::{self, Read};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio_util::{sync::CancellationToken, task::TaskTracker};

mod disk;

// Bump when deterministic admission limits, archive shapes or validation change.
// Ordinary Runner releases and transient worker/memory pressure do not change it.
const ADMISSION_POLICY_VERSION: u32 = 3;

const CAPACITY: usize = 64 * 1024 * 1024;
const MAX_COMPRESSED_BYTES: usize = 4 * 1024 * 1024;
pub(super) const MAX_ADMITTED_FILES: usize = 4096;
pub(super) const MAX_ADMITTED_STORAGE_BYTES: usize = 8 * 1024 * 1024;
const MAX_ADMITTED_COMPRESSED_BYTES: usize = 4 * 1024 * 1024;
pub(super) const MAX_ADMITTED_PATH_BYTES: usize = 512 * 1024;
pub(super) const MAX_ADMITTED_INDEX_BYTES: usize = 1024 * 1024;
// 4 MiB source + 8 MiB content + 4 MiB bounded metadata/decoder allowance.
// The semaphore covers optional cache work, not total Runner process RSS.
const FILL_RESERVATION: u32 = 16 * 1024 * 1024;
const READ_AHEAD_BYTES: usize = 16 * 1024 * 1024;
// Preserve the original 128-key/32-file ready-read-ahead envelope for tiny files.
const READ_AHEAD_FILES: usize = 128 * 32;
// A bounded lookup window avoids repeatedly pausing archive delivery for misses.
pub(super) const LOOKUP_BATCH_SIZE: usize = 128;
// Parallelize large batches across bounded scoped workers to overlap I/O and
// JSON/metadata parsing while leaving tiny lookups on the calling blocking thread.
const LOOKUP_PARALLEL_MIN_KEYS: usize = 8;
const MAX_LOOKUP_WORKERS: usize = 4;
// Retain the former 16-key worst-case string budget while batching typical keys.
const LOOKUP_KEY_BYTES: usize = 16 * 2 * 4096;
pub(super) const REJECTION_BATCH_SIZE: usize = 16;

#[derive(Debug)]
pub struct CachedFiles {
    pub files: Vec<StorageFile>,
    pub(crate) archive_retirement_candidate: bool,
    _memory: OwnedSemaphorePermit,
}

struct Inner {
    home: HomePaths,
    closed: Mutex<bool>,
    memory: Arc<Semaphore>,
    workers: Arc<Semaphore>,
    tasks: TaskTracker,
    cancel: CancellationToken,
}

#[derive(Clone)]
pub struct DecodedCache(Arc<Inner>);

impl DecodedCache {
    pub fn new(home: HomePaths) -> Self {
        Self(Arc::new(Inner {
            home,
            closed: Mutex::new(false),
            memory: Arc::new(Semaphore::new(CAPACITY)),
            workers: Arc::new(Semaphore::new(2)),
            tasks: TaskTracker::new(),
            cancel: CancellationToken::new(),
        }))
    }

    pub async fn shutdown(&self) {
        {
            let mut closed = self.0.closed.lock().unwrap_or_else(|e| e.into_inner());
            *closed = true;
            self.0.cancel.cancel();
            self.0.tasks.close();
        }
        self.0.tasks.wait().await;
    }

    // Optional cache work never queues behind its own memory/worker budget.
    // The token is registered under the shutdown lock, including blocking I/O.
    async fn work<T, F>(&self, work: F) -> io::Result<Option<T>>
    where
        T: Send + 'static,
        F: FnOnce(Arc<Inner>, OwnedSemaphorePermit) -> io::Result<T> + Send + 'static,
    {
        tokio::task::consume_budget().await;
        match self.try_work(work)? {
            Some(task) => task.await.map_err(io::Error::other)?.map(Some),
            None => Ok(None),
        }
    }

    fn try_work<T, F>(&self, work: F) -> io::Result<Option<tokio::task::JoinHandle<io::Result<T>>>>
    where
        T: Send + 'static,
        F: FnOnce(Arc<Inner>, OwnedSemaphorePermit) -> io::Result<T> + Send + 'static,
    {
        let (task, worker, memory) = {
            let closed = self
                .0
                .closed
                .lock()
                .map_err(|_| io::Error::other("decoded cache state poisoned"))?;
            if *closed {
                return Err(io::Error::new(
                    io::ErrorKind::Interrupted,
                    "decoded cache stopped",
                ));
            }
            let Ok(worker) = Arc::clone(&self.0.workers).try_acquire_owned() else {
                return Ok(None);
            };
            let Ok(memory) = Arc::clone(&self.0.memory).try_acquire_many_owned(FILL_RESERVATION)
            else {
                return Ok(None);
            };
            (self.0.tasks.token(), worker, memory)
        };
        let inner = Arc::clone(&self.0);
        Ok(Some(tokio::task::spawn_blocking(move || {
            let (_task, _worker) = (task, worker);
            work(inner, memory)
        })))
    }

    /// Optional post-spawn classification, sharing the existing decoded budget.
    /// The caller owns the returned task through completion, including errors.
    pub(super) fn try_rejected_archives(
        &self,
        keys: Vec<(String, String)>,
    ) -> io::Result<Option<tokio::task::JoinHandle<io::Result<Vec<bool>>>>> {
        if keys.len() > REJECTION_BATCH_SIZE
            || keys
                .iter()
                .any(|(name, version)| name.len() > 4096 || version.len() > 4096)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "rejection batch too large",
            ));
        }
        self.try_work(move |inner, _memory| {
            keys.into_iter()
                .map(|(name, version)| {
                    disk::rejected_archive(&inner.home, &name, &version, &inner.cancel)
                })
                .collect()
        })
    }

    /// Read already extracted files, without opening or decoding their archive.
    /// Missing/busy/ineligible entries retain ordinary archive delivery.
    #[cfg(any(test, feature = "test-support"))]
    pub async fn get_ready(
        &self,
        name: &str,
        version: &str,
    ) -> io::Result<Option<Arc<CachedFiles>>> {
        Ok(self
            .get_ready_batch(&[Some((name, version))])
            .await?
            .pop()
            .flatten())
    }

    /// Amortize blocking-task dispatch without retaining contents between runs.
    pub(crate) async fn get_ready_batch(
        &self,
        keys: &[Option<(&str, &str)>],
    ) -> io::Result<Vec<Option<Arc<CachedFiles>>>> {
        self.get_ready_batch_with_workers(keys, MAX_LOOKUP_WORKERS)
            .await
    }

    async fn get_ready_batch_with_workers(
        &self,
        keys: &[Option<(&str, &str)>],
        max_workers: usize,
    ) -> io::Result<Vec<Option<Arc<CachedFiles>>>> {
        if keys.len() > LOOKUP_BATCH_SIZE {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "decoded lookup batch too large",
            ));
        }
        let count = keys.len();
        let mut key_bytes = 0;
        let keys = keys
            .iter()
            .map(|key| {
                key.filter(|(name, version)| name.len() <= 4096 && version.len() <= 4096)
                    .filter(|(name, version)| {
                        let bytes = name.len() + version.len();
                        if key_bytes + bytes > LOOKUP_KEY_BYTES {
                            return false;
                        }
                        key_bytes += bytes;
                        true
                    })
                    .map(|(name, version)| (name.to_owned(), version.to_owned()))
            })
            .collect::<Vec<_>>();
        let selected_count = keys.iter().filter(|key| key.is_some()).count();
        if selected_count == 0 {
            return Ok(vec![None; count]);
        }
        let result = self
            .work(move |inner, memory| {
                let worker_count = max_workers.min(selected_count);
                if worker_count <= 1 || selected_count < LOOKUP_PARALLEL_MIN_KEYS {
                    read_batch_serial(&inner, &keys, memory)
                } else {
                    read_batch_parallel(&inner, &keys, memory, worker_count)
                }
            })
            .await?;
        Ok(result.unwrap_or_else(|| vec![None; count]))
    }

    /// Called by the background-fill owner.
    pub async fn warm_from_archive(&self, name: &str, version: &str) -> io::Result<()> {
        if name.len() > 4096 || version.len() > 4096 {
            return Ok(());
        }
        let (name, version) = (name.to_owned(), version.to_owned());
        self.work(move |inner, _memory| {
            use std::fs::OpenOptions;
            use std::os::unix::fs::OpenOptionsExt;
            if disk::read(&inner.home, &name, &version, &inner.cancel)?.is_some()
                || disk::is_rejected(&inner.home, &name, &version, &inner.cancel)?
            {
                return Ok(());
            }
            // Pin the archive against writers and GC while allowing foreground readers.
            let source_lock =
                match runner_host::lock::try_acquire_existing_shared_or_missing_blocking(
                    &inner.home.storage_lock(&name, &version),
                )
                .map_err(io::Error::other)?
                {
                    runner_host::lock::ExistingTryLock::Acquired(lock) => lock,
                    runner_host::lock::ExistingTryLock::Busy
                    | runner_host::lock::ExistingTryLock::Missing => return Ok(()),
                };
            let path = inner
                .home
                .storage_cache_dir(&name, &version)
                .join("archive.tar.gz");
            let mut source = match OpenOptions::new()
                .read(true)
                .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC)
                .open(path)
            {
                Ok(source) => source,
                Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
                Err(error) => return Err(error),
            };
            let metadata = source.metadata()?;
            if !metadata.is_file() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "storage archive is not a file",
                ));
            }
            if metadata.len() == 0 || metadata.len() > MAX_ADMITTED_COMPRESSED_BYTES as u64 {
                return Ok(());
            }
            let mut bytes = vec![0; metadata.len() as usize];
            source.read_exact(&mut bytes)?;
            if source.read(&mut [0])? != 0 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "storage archive changed during read",
                ));
            }
            drop(source);
            drop(source_lock);
            let files = decode(&bytes, &inner.cancel)?;
            disk::publish(
                &inner.home,
                &name,
                &version,
                bytes.len(),
                files.as_deref(),
                &inner.cancel,
            )
        })
        .await?;
        Ok(())
    }

    /// Optional post-spawn cleanup after the current plan used extracted files.
    /// Unlike warming, this never downloads or recreates the compressed source.
    pub(crate) async fn retire_archive(&self, name: &str, version: &str) -> io::Result<bool> {
        if name.len() > 4096 || version.len() > 4096 {
            return Ok(false);
        }
        let (name, version) = (name.to_owned(), version.to_owned());
        Ok(self
            .work(move |inner, _memory| {
                disk::retire_archive(&inner.home, &name, &version, &inner.cancel)
            })
            .await?
            .unwrap_or(false))
    }

    /// Seed ready entries from one fixture archive in an isolated test home.
    #[cfg(feature = "test-support")]
    pub fn seed_decoded_archive_fixture<'a>(
        &self,
        archive: &[u8],
        entries: impl IntoIterator<Item = (&'a str, &'a str)>,
    ) -> io::Result<()> {
        if archive.len() > MAX_ADMITTED_COMPRESSED_BYTES {
            return Err(io::Error::other(
                "fixture archive exceeds decoded admission",
            ));
        }
        let cancel = CancellationToken::new();
        let files = decode(archive, &cancel)?.ok_or_else(|| {
            io::Error::other("fixture archive is not eligible for decoded delivery")
        })?;
        for (name, version) in entries {
            disk::publish(
                &self.0.home,
                name,
                version,
                archive.len(),
                Some(&files),
                &cancel,
            )?;
        }
        Ok(())
    }

    #[cfg(test)]
    async fn resolve(
        &self,
        name: &str,
        version: &str,
        bytes: Bytes,
    ) -> io::Result<Option<Arc<CachedFiles>>> {
        if name.len() > 4096 || version.len() > 4096 || bytes.len() > MAX_ADMITTED_COMPRESSED_BYTES
        {
            return Ok(None);
        }
        let (name, version) = (name.to_owned(), version.to_owned());
        self.work(move |inner, memory| {
            let files = decode(&bytes, &inner.cancel)?;
            disk::publish(
                &inner.home,
                &name,
                &version,
                bytes.len(),
                files.as_deref(),
                &inner.cancel,
            )?;
            Ok(files.map(|files| cached_files(files, memory, false)))
        })
        .await
        .map(Option::flatten)
    }
}

fn read_batch_serial(
    inner: &Inner,
    keys: &[Option<(String, String)>],
    memory: OwnedSemaphorePermit,
) -> io::Result<Vec<Option<Arc<CachedFiles>>>> {
    let mut first_memory = Some(memory);
    let mut result = Vec::with_capacity(keys.len());
    let mut ready_bytes = 0;
    let mut ready_files = 0;
    let mut reader = disk::BatchReader::new(&inner.home, &inner.cancel);
    for key in keys {
        let Some((name, version)) = key.as_ref() else {
            result.push(None);
            continue;
        };
        // Keep the existing payload stop. Check remaining file capacity
        // only after metadata validation, even when its budget is full.
        if ready_bytes >= storage_files::MAX_PAYLOAD_BYTES {
            result.push(None);
            continue;
        }
        let memory = first_memory.take().or_else(|| {
            Arc::clone(&inner.memory)
                .try_acquire_many_owned(FILL_RESERVATION)
                .ok()
        });
        let Some(memory) = memory else {
            result.push(None);
            continue;
        };
        let entry = reader.read(
            name,
            version,
            READ_AHEAD_BYTES - ready_bytes,
            READ_AHEAD_FILES - ready_files,
        )?;
        if let Some(entry) = entry {
            ready_bytes += entry
                .files
                .iter()
                .map(|file| file.content.len())
                .sum::<usize>();
            ready_files += entry.files.len();
            result.push(Some(cached_files(
                entry.files,
                memory,
                entry.archive_retirement_candidate,
            )));
        } else {
            result.push(None);
        }
    }
    Ok(result)
}

fn read_batch_parallel(
    inner: &Inner,
    keys: &[Option<(String, String)>],
    memory: OwnedSemaphorePermit,
    worker_count: usize,
) -> io::Result<Vec<Option<Arc<CachedFiles>>>> {
    // Declare the permit pool before `slots` so speculative buffers in `slots`
    // always drop before unused permits return to `inner.memory` on any exit path.
    let mut pool = Some(memory);
    let next_index = AtomicUsize::new(0);
    let speculative = disk::SpeculativeBudget::new(READ_AHEAD_BYTES, READ_AHEAD_FILES);
    let mut slots: Vec<Mutex<Option<io::Result<disk::SpeculativeLookup>>>> =
        (0..keys.len()).map(|_| Mutex::new(None)).collect();

    let run_worker =
        |next_index: &AtomicUsize,
         speculative: &disk::SpeculativeBudget,
         slots: &[Mutex<Option<io::Result<disk::SpeculativeLookup>>>]| {
            let mut reader = disk::BatchReader::new(&inner.home, &inner.cancel);
            loop {
                if inner.cancel.is_cancelled() {
                    break;
                }
                let idx = next_index.fetch_add(1, Ordering::Relaxed);
                let Some(key) = keys.get(idx) else {
                    break;
                };
                let Some((name, version)) = key.as_ref() else {
                    continue;
                };
                let outcome = reader.read_speculative(name, version, speculative);
                if let Some(slot) = slots.get(idx) {
                    *slot.lock().unwrap_or_else(|e| e.into_inner()) = Some(outcome);
                }
            }
        };

    std::thread::scope(|scope| {
        let slots_ref = slots.as_slice();
        for _ in 1..worker_count {
            let spawn_result = std::thread::Builder::new().spawn_scoped(scope, || {
                run_worker(&next_index, &speculative, slots_ref);
            });
            if spawn_result.is_err() {
                // Under OS thread limits, finish remaining keys on active threads.
                break;
            }
        }
        run_worker(&next_index, &speculative, slots_ref);
    });

    // Deterministic ordered commit preserves exact sequential payload, file,
    // memory-permit, and earliest-error semantics while keeping `pool` covering
    // uncommitted speculative buffers in `slots` until they are committed or dropped.
    let mut result = Vec::with_capacity(keys.len());
    let mut ready_bytes = 0;
    let mut ready_files = 0;
    let mut fallback_reader: Option<disk::BatchReader<'_>> = None;
    let mut remaining_slots = slots.as_mut_slice();

    for key in keys {
        let Some((slot, tail_slots)) = remaining_slots.split_first_mut() else {
            break;
        };
        remaining_slots = tail_slots;
        let Some((name, version)) = key.as_ref() else {
            result.push(None);
            continue;
        };
        if ready_bytes >= storage_files::MAX_PAYLOAD_BYTES {
            *slot.get_mut().unwrap_or_else(|e| e.into_inner()) = None;
            result.push(None);
            continue;
        }
        let have = pool.as_ref().map_or(0, |permit| {
            u32::try_from(permit.num_permits()).unwrap_or(u32::MAX)
        });
        let need = FILL_RESERVATION.saturating_sub(have);
        if need > 0 {
            let Ok(extra) = Arc::clone(&inner.memory).try_acquire_many_owned(need) else {
                *slot.get_mut().unwrap_or_else(|e| e.into_inner()) = None;
                result.push(None);
                continue;
            };
            match pool.as_mut() {
                Some(current) => current.merge(extra),
                None => pool = Some(extra),
            }
        }
        let Some(outcome) = slot.get_mut().unwrap_or_else(|e| e.into_inner()).take() else {
            return Err(io::Error::new(
                io::ErrorKind::Interrupted,
                "decoded cache stopped",
            ));
        };
        match outcome? {
            disk::SpeculativeLookup::Miss => result.push(None),
            disk::SpeculativeLookup::Ready(entry) => {
                let entry_bytes: usize = entry.files.iter().map(|file| file.content.len()).sum();
                if entry_bytes <= READ_AHEAD_BYTES - ready_bytes
                    && entry.files.len() <= READ_AHEAD_FILES - ready_files
                    && let Some(memory) = pool.take()
                {
                    ready_bytes += entry_bytes;
                    ready_files += entry.files.len();
                    let (cached, excess) = commit_cached_files(
                        entry.files,
                        memory,
                        entry.archive_retirement_candidate,
                    );
                    pool = excess;
                    result.push(Some(cached));
                } else {
                    result.push(None);
                }
            }
            disk::SpeculativeLookup::DeferredForOrder { total, file_count } => {
                if total > READ_AHEAD_BYTES - ready_bytes
                    || file_count > READ_AHEAD_FILES - ready_files
                {
                    result.push(None);
                } else {
                    // Release tail speculative buffers that can no longer fit once
                    // this earlier entry is read so uncommitted RAM stays bounded.
                    trim_speculative_tail(
                        remaining_slots,
                        ready_bytes + total,
                        ready_files + file_count,
                    );
                    let reader = fallback_reader
                        .get_or_insert_with(|| disk::BatchReader::new(&inner.home, &inner.cancel));
                    let entry = reader.read(
                        name,
                        version,
                        READ_AHEAD_BYTES - ready_bytes,
                        READ_AHEAD_FILES - ready_files,
                    )?;
                    if let Some(entry) = entry
                        && let Some(memory) = pool.take()
                    {
                        ready_bytes += entry
                            .files
                            .iter()
                            .map(|file| file.content.len())
                            .sum::<usize>();
                        ready_files += entry.files.len();
                        let (cached, excess) = commit_cached_files(
                            entry.files,
                            memory,
                            entry.archive_retirement_candidate,
                        );
                        pool = excess;
                        result.push(Some(cached));
                    } else {
                        result.push(None);
                    }
                }
            }
            disk::SpeculativeLookup::BodyError {
                total,
                file_count,
                error,
            } => {
                if total > READ_AHEAD_BYTES - ready_bytes
                    || file_count > READ_AHEAD_FILES - ready_files
                {
                    result.push(None);
                } else {
                    return Err(error);
                }
            }
        }
    }
    Ok(result)
}

fn trim_speculative_tail(
    remaining_slots: &mut [Mutex<Option<io::Result<disk::SpeculativeLookup>>>],
    mut projected_bytes: usize,
    mut projected_files: usize,
) {
    for slot in remaining_slots {
        let slot_ref = slot.get_mut().unwrap_or_else(|e| e.into_inner());
        let Some(Ok(disk::SpeculativeLookup::Ready(entry))) = slot_ref.as_ref() else {
            continue;
        };
        let entry_bytes: usize = entry.files.iter().map(|file| file.content.len()).sum();
        let entry_files = entry.files.len();
        if projected_bytes < storage_files::MAX_PAYLOAD_BYTES
            && entry_bytes <= READ_AHEAD_BYTES.saturating_sub(projected_bytes)
            && entry_files <= READ_AHEAD_FILES.saturating_sub(projected_files)
        {
            projected_bytes += entry_bytes;
            projected_files += entry_files;
        } else {
            *slot_ref = Some(Ok(disk::SpeculativeLookup::DeferredForOrder {
                total: entry_bytes,
                file_count: entry_files,
            }));
        }
    }
}

fn commit_cached_files(
    files: Vec<StorageFile>,
    mut memory: OwnedSemaphorePermit,
    archive_retirement_candidate: bool,
) -> (Arc<CachedFiles>, Option<OwnedSemaphorePermit>) {
    let charged = files.capacity() * std::mem::size_of::<StorageFile>()
        + files
            .iter()
            .map(|file| file.path.capacity() + file.content.capacity())
            .sum::<usize>()
        + 256;
    let excess = memory.split(memory.num_permits().saturating_sub(charged));
    (
        Arc::new(CachedFiles {
            files,
            archive_retirement_candidate,
            _memory: memory,
        }),
        excess,
    )
}

fn cached_files(
    files: Vec<StorageFile>,
    memory: OwnedSemaphorePermit,
    archive_retirement_candidate: bool,
) -> Arc<CachedFiles> {
    commit_cached_files(files, memory, archive_retirement_candidate).0
}

fn decode(bytes: &[u8], cancel: &CancellationToken) -> io::Result<Option<Vec<StorageFile>>> {
    if bytes.is_empty() {
        return Ok(None);
    }
    let decoder = flate2::read::MultiGzDecoder::new(bytes);
    // Retain the producer's stream envelope independently of reader capability.
    let mut archive = tar::Archive::new(decoder.take((2 * MAX_ADMITTED_STORAGE_BYTES + 1) as u64));
    let mut files = Vec::new();
    let mut expanded = 0usize;
    let mut path_bytes = 0usize;
    let mut long_name = None;
    for entry in archive.entries()?.raw(true) {
        if cancel.is_cancelled() {
            return Err(io::Error::new(
                io::ErrorKind::Interrupted,
                "decoded fill cancelled",
            ));
        }
        let mut entry = entry?;
        if entry.header().entry_type().is_gnu_longname() {
            // Match Guest's locked tar parser before interpreting extension data.
            let header = entry.header();
            if header.as_gnu().is_none() && header.as_ustar().is_none() {
                return Ok(None);
            }
            let size = entry.size();
            if long_name.is_some() || size == 0 || size > (storage_files::MAX_PATH_BYTES + 1) as u64
            {
                return Ok(None);
            }
            let mut name = vec![0; size as usize];
            entry.read_exact(&mut name)?;
            if name.pop() != Some(0) || name.is_empty() || name.contains(&0) {
                return Ok(None);
            }
            let Ok(name) = String::from_utf8(name) else {
                return Ok(None);
            };
            long_name = Some(name);
            continue;
        }
        if !entry.header().entry_type().is_file() || files.len() >= MAX_ADMITTED_FILES {
            return Ok(None);
        }
        let size = entry.size();
        if size > storage_files::MAX_FILE_BYTES as u64 {
            return Ok(None);
        }
        expanded += size as usize;
        if expanded > MAX_ADMITTED_STORAGE_BYTES || expanded > bytes.len().saturating_mul(4) {
            return Ok(None);
        }
        let path = match long_name.take() {
            Some(path) => path,
            None => {
                let Some(path) = entry.path()?.to_str().map(str::to_owned) else {
                    return Ok(None);
                };
                path
            }
        };
        path_bytes = path_bytes
            .checked_add(path.len())
            .ok_or_else(|| io::Error::other("decoded path size overflow"))?;
        if path_bytes > MAX_ADMITTED_PATH_BYTES {
            return Ok(None);
        }
        let mode = entry.header().mode()?;
        let mtime = entry.header().mtime()?;
        let mut content = vec![0; size as usize];
        entry.read_exact(&mut content)?;
        files.push(StorageFile {
            path,
            mode,
            mtime,
            content,
        });
    }
    if long_name.is_some() {
        return Ok(None);
    }
    // Tar can end before gzip validates the final member's CRC and size.
    // Finish the same bounded reader before any decoded files can be cached.
    let mut reader = archive.into_inner();
    let mut buffer = [0; 8192];
    loop {
        if cancel.is_cancelled() {
            return Err(io::Error::new(
                io::ErrorKind::Interrupted,
                "decoded fill cancelled",
            ));
        }
        if reader.read(&mut buffer)? == 0 {
            break;
        }
    }
    if reader.limit() == 0 {
        // Reaching Take's limit is not proof of a validated gzip EOF. This
        // archive remains on the ordinary path, as with other ineligible input.
        return Ok(None);
    }
    if storage_files::validate_files(&files).is_err() || !disk::admitted_paths(&files) {
        return Ok(None);
    }
    Ok(Some(files))
}

#[cfg(test)]
pub(super) fn publish_rejection_fixture(
    home: &HomePaths,
    name: &str,
    version: &str,
    compressed_bytes: usize,
) {
    disk::publish(
        home,
        name,
        version,
        compressed_bytes,
        None,
        &CancellationToken::new(),
    )
    .unwrap();
}

#[cfg(test)]
mod tests;
