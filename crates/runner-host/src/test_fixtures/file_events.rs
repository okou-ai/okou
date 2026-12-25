//! Strict observation of JSON filename accesses and async path changes through inotify.

use std::collections::BTreeSet;
use std::ffi::OsString;
use std::future::Future;
use std::io;
use std::path::Path;
use std::time::Duration;

use nix::errno::Errno;
use nix::sys::inotify::{AddWatchFlags, Inotify};

use crate::inotify::InotifySource;

/// Drain pending events from a nonblocking watch into distinct JSON filenames.
///
/// The caller owns watch creation, its event masks and descriptor lifetime.
/// Panics on queue overflow or an unexpected read error.
pub fn json_file_accesses(watcher: &Inotify) -> BTreeSet<OsString> {
    let mut names = BTreeSet::new();
    loop {
        match watcher.read_events() {
            Ok(events) => {
                for event in events {
                    assert!(!event.mask.contains(AddWatchFlags::IN_Q_OVERFLOW));
                    if let Some(name) = event.name
                        && Path::new(&name)
                            .extension()
                            .is_some_and(|ext| ext == "json")
                    {
                        names.insert(name);
                    }
                }
            }
            Err(Errno::EAGAIN) => return names,
            Err(error) => panic!("read payload access events: {error}"),
        }
    }
}

/// Wait until `check` returns `Some(value)` while watching `dir` for entry creation,
/// renames, or completed writes. Returns `Ok(None)` if `timeout` elapses first.
pub async fn wait_for_entry_change<T, F, Fut>(
    dir: &Path,
    timeout: Duration,
    check: F,
) -> io::Result<Option<T>>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = io::Result<Option<T>>>,
{
    wait_for_path_change(
        dir,
        AddWatchFlags::IN_CREATE | AddWatchFlags::IN_MOVED_TO | AddWatchFlags::IN_CLOSE_WRITE,
        timeout,
        check,
    )
    .await
}

/// Wait until `check` returns `Some(value)` while watching `path` for metadata changes
/// (such as `chmod`/`fchmod`). Returns `Ok(None)` if `timeout` elapses first.
pub async fn wait_for_attrib_change<T, F, Fut>(
    path: &Path,
    timeout: Duration,
    check: F,
) -> io::Result<Option<T>>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = io::Result<Option<T>>>,
{
    wait_for_path_change(path, AddWatchFlags::IN_ATTRIB, timeout, check).await
}

async fn wait_for_path_change<T, F, Fut>(
    watch_path: &Path,
    flags: AddWatchFlags,
    timeout: Duration,
    mut check: F,
) -> io::Result<Option<T>>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = io::Result<Option<T>>>,
{
    let source = InotifySource::initialize().map_err(io::Error::from)?;
    let _watch = source
        .add_watch(watch_path, flags)
        .map_err(io::Error::from)?;
    let inotify = source.register()?;

    match tokio::time::timeout(timeout, async {
        loop {
            if let Some(value) = check().await? {
                return Ok::<_, io::Error>(value);
            }
            let ready = inotify.readable().await?;
            InotifySource::drain_ready(ready, |_| {}).map_err(io::Error::from)?;
        }
    })
    .await
    {
        Ok(result) => result.map(Some),
        Err(_) => Ok(None),
    }
}
