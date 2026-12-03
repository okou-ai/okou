use super::{CleanupDirectory, Readiness, State};
use rustix::event::{EventfdFlags, eventfd};
use rustix::fs::inotify::{self, CreateFlags, ReadFlags, WatchFlags};
use std::ffi::OsStr;
use std::fs::File;
use std::io::{self, Write};
use std::mem::MaybeUninit;
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::path::PathBuf;
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::Instant;

pub(super) struct Events {
    fd: OwnedFd,
    parent_watch: i32,
    directory_path: PathBuf,
}

impl Events {
    pub(super) fn arm_parent(
        parent: &CleanupDirectory,
        directory_path: PathBuf,
    ) -> io::Result<Self> {
        let fd = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK)?;
        // Removing an open directory may only notify its parent. Arm this
        // watch before opening the child so its removal cannot fall in a gap.
        let parent_watch = inotify::add_watch(
            &fd,
            parent.proc_path(),
            WatchFlags::DELETE | WatchFlags::MOVE | WatchFlags::DELETE_SELF | WatchFlags::MOVE_SELF,
        )?;
        Ok(Self {
            fd,
            parent_watch,
            directory_path,
        })
    }

    pub(super) fn watch_directory(&self, directory: &CleanupDirectory) -> io::Result<()> {
        inotify::add_watch(
            &self.fd,
            directory.proc_path(),
            WatchFlags::CREATE
                | WatchFlags::ATTRIB
                | WatchFlags::CLOSE_WRITE
                | WatchFlags::MOVE
                | WatchFlags::DELETE
                | WatchFlags::DELETE_SELF
                | WatchFlags::MOVE_SELF,
        )?;
        Ok(())
    }

    fn read_batch(&self, directory: &CleanupDirectory) -> io::Result<bool> {
        let mut buffer = [MaybeUninit::uninit(); 4096];
        let mut reader = inotify::Reader::new(&self.fd, &mut buffer);
        let mut rescan = false;
        loop {
            let event = reader.next()?;
            let flags = event.events();
            let on_parent = event.wd() == self.parent_watch;
            let changed_name = on_parent
                && event.file_name().is_some_and(|name| {
                    Some(OsStr::from_bytes(name.to_bytes())) == self.directory_path.file_name()
                });
            if changed_name
                || flags.intersects(
                    ReadFlags::DELETE_SELF
                        | ReadFlags::MOVE_SELF
                        | ReadFlags::UNMOUNT
                        | ReadFlags::IGNORED,
                )
            {
                return Err(io::Error::other("archive notification directory changed"));
            }
            if flags.contains(ReadFlags::QUEUE_OVERFLOW) {
                // A lost parent event could leave the open directory detached
                // from its name. Check the binding before rescanning markers.
                let watched = directory.metadata()?;
                let named = self.directory_path.symlink_metadata()?;
                if (watched.dev(), watched.ino()) != (named.dev(), named.ino()) {
                    return Err(io::Error::other("archive notification directory changed"));
                }
            }
            rescan |= !on_parent;
            if reader.is_buffer_empty() {
                return Ok(rescan);
            }
        }
    }
}

pub(crate) struct Watcher {
    stop: Arc<File>,
    state: Arc<State>,
    thread: Option<JoinHandle<io::Result<()>>>,
}

impl Readiness {
    pub(crate) fn watch(
        self,
        notify: impl Fn(io::Result<()>) + Send + 'static,
    ) -> io::Result<Watcher> {
        let stop = Arc::new(File::from(eventfd(0, EventfdFlags::CLOEXEC)?));
        let wake = stop.clone();
        let state = self.state.clone();
        let worker_state = state.clone();
        let worker = thread::Builder::new()
            .name("storage-ready".into())
            .spawn(move || {
                let result = monitor(self.events, &wake, &worker_state, self.deadline, &notify);
                match &result {
                    Ok(()) => {}
                    Err(error) => notify(Err(io::Error::new(error.kind(), error.to_string()))),
                }
                result
            })?;
        Ok(Watcher {
            stop,
            state,
            thread: Some(worker),
        })
    }
}

impl Watcher {
    pub(crate) fn finish(&mut self) -> io::Result<()> {
        let Some(worker) = self.thread.take() else {
            return Ok(());
        };
        let signalled = (&*self.stop).write_all(&1_u64.to_ne_bytes());
        let result = worker
            .join()
            .map_err(|_| io::Error::other("archive readiness worker panicked"))?;
        signalled?;
        result?;
        self.state.scan().map(|_| ())
    }
}

impl Drop for Watcher {
    fn drop(&mut self) {
        // The explicit finish reports errors. Drop still retires the owner on
        // every early return or unwind, including an archive-worker failure.
        let _ = self.finish();
    }
}

fn monitor(
    events: Events,
    stop: &File,
    state: &State,
    deadline: Instant,
    notify: &impl Fn(io::Result<()>),
) -> io::Result<()> {
    // Cleanup/target preparation can separate arming from thread startup. Drain
    // already-published state before considering a wait deadline or blocking.
    if state.scan()? {
        notify(Ok(()));
    }
    loop {
        let timeout = if state.pending() {
            let remaining = deadline
                .checked_duration_since(Instant::now())
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::TimedOut, "archive publication deadline")
                })?;
            i32::try_from(
                remaining
                    .as_millis()
                    .saturating_add(1)
                    .min(i32::MAX as u128),
            )
            .map_err(io::Error::other)?
        } else {
            -1
        };
        let mut descriptors = [
            libc::pollfd {
                fd: events.fd.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: stop.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        // SAFETY: the fixed writable descriptor array and both owned fds live through poll.
        let count = unsafe { libc::poll(descriptors.as_mut_ptr(), 2, timeout) };
        if count < 0 {
            let error = io::Error::last_os_error();
            if error.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(error);
        }
        if count == 0 {
            continue;
        } // Recompute the remaining one-shot deadline.
        let [source, stop] = descriptors;
        if (source.revents | stop.revents) & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
            return Err(io::Error::other("archive notification descriptor failed"));
        }
        if source.revents & libc::POLLIN != 0 {
            let rescan = match events.read_batch(&state.directory) {
                Ok(rescan) => rescan,
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    continue;
                }
                Err(error) => return Err(error),
            };
            // Monotonic source gates emit at most one wake per declared source;
            // repeated close/create notifications cannot grow the event queue.
            if rescan && state.scan()? {
                notify(Ok(()));
            }
        }
        if stop.revents & libc::POLLIN != 0 {
            return Ok(());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn parent_watch_detects_its_open_directory_removed_and_ignores_siblings() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join("operation");
        let sibling = root.path().join("sibling");
        fs::create_dir(&path).unwrap();
        fs::create_dir(&sibling).unwrap();
        let (parent, name) = CleanupDirectory::open_parent(&path).unwrap();
        // Watch only the parent to exercise removal without any child events.
        let events = Events::arm_parent(&parent, path.clone()).unwrap();
        let directory = parent.open_child(&name).unwrap();

        fs::remove_dir(sibling).unwrap();
        assert!(!events.read_batch(&directory).unwrap());

        fs::remove_dir(path).unwrap();
        let error = events.read_batch(&directory).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::Other);
    }
}
