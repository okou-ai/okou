//! File growth is a wakeup, not a byte count. Both tails are always drained
//! from their own offsets, including after an overflow or coalesced events.

use super::Tail;
use std::io;
use tokio::io::{Interest, unix::AsyncFd};

pub(super) struct Changes(AsyncFd<platform::Queue>);

impl Changes {
    pub fn new(tails: &[Tail; 2]) -> io::Result<Self> {
        let queue = platform::open(tails)?;
        // SAFETY: the queue owns its descriptor for the whole registration.
        Ok(Self(unsafe {
            AsyncFd::register_with_interest(queue, Interest::READABLE)?
        }))
    }

    pub async fn wait(&self) -> io::Result<()> {
        self.0.async_io(Interest::READABLE, platform::consume).await
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod platform {
    use super::*;
    use rustix::fs::inotify::{self, CreateFlags, WatchFlags};

    pub type Queue = std::os::fd::OwnedFd;

    pub fn open(tails: &[Tail; 2]) -> io::Result<Queue> {
        let queue = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK)?;
        for tail in tails {
            inotify::add_watch(&queue, &tail.path, WatchFlags::MODIFY)?;
        }
        Ok(queue)
    }

    pub fn consume(queue: &Queue) -> io::Result<()> {
        rustix::io::read(queue, &mut [0_u8; 4096])?;
        Ok(())
    }
}

#[cfg(target_os = "macos")]
mod platform {
    use super::*;
    use nix::sys::event::{EvFlags, EventFilter, FilterFlag, KEvent, Kqueue};
    use std::os::fd::{AsFd, AsRawFd, RawFd};

    pub struct Queue(Kqueue);

    impl AsRawFd for Queue {
        fn as_raw_fd(&self) -> RawFd {
            self.0.as_fd().as_raw_fd()
        }
    }

    fn event(fd: RawFd) -> KEvent {
        KEvent::new(
            fd as usize,
            EventFilter::EVFILT_VNODE,
            EvFlags::EV_ADD | EvFlags::EV_CLEAR,
            FilterFlag::NOTE_WRITE | FilterFlag::NOTE_EXTEND,
            0,
            0,
        )
    }

    pub fn open(tails: &[Tail; 2]) -> io::Result<Queue> {
        let queue = Kqueue::new()?;
        rustix::io::fcntl_setfd(&queue, rustix::io::FdFlags::CLOEXEC)?;
        let events = tails.each_ref().map(|tail| event(tail.file.as_raw_fd()));
        queue.kevent(&events, &mut [], None)?;
        Ok(Queue(queue))
    }

    pub fn consume(queue: &Queue) -> io::Result<()> {
        let timeout = libc::timespec {
            tv_sec: 0,
            tv_nsec: 0,
        };
        if queue.0.kevent(&[], &mut [event(0); 2], Some(timeout))? == 0 {
            return Err(io::ErrorKind::WouldBlock.into());
        }
        Ok(())
    }
}
