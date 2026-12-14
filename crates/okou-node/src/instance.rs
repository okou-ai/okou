//! One standalone runtime per config. A leftover file is never proof of life.
use std::fs::{self, File, TryLockError};
use std::io;
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::Path;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Instance {
    Foreground,
    Service,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Status {
    pub instance: Instance,
    pub connected: bool,
}

pub struct RunningNode {
    file: File,
    _owner: File,
    instance: Instance,
}

impl RunningNode {
    pub fn acquire(config: &Path, instance: Instance) -> io::Result<Self> {
        let parent = config
            .parent()
            .ok_or_else(|| io::Error::other("Missing config directory"))?;
        fs::create_dir_all(parent)?;
        let owner = File::options()
            .create(true)
            .write(true)
            .truncate(false)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(config.with_added_extension("run.lock"))?;
        match owner.try_lock() {
            Ok(()) => {}
            Err(TryLockError::WouldBlock) => {
                return Err(io::Error::other(
                    "A node is already running for this configuration. Check `okou-node status`.",
                ));
            }
            Err(TryLockError::Error(e)) => return Err(e),
        }
        // Publish a fresh locked inode. Readers never contend with startup or
        // mistake a previous process's last connected state for this one.
        let pending = tempfile::NamedTempFile::new_in(parent)?;
        pending.as_file().try_lock().map_err(io::Error::from)?;
        let file = pending.persist(config.with_added_extension("run"))?;
        let node = Self {
            file,
            _owner: owner,
            instance,
        };
        node.set_connected(false)?;
        Ok(node)
    }

    // Publish both fields in one byte so a reader cannot mix two updates.
    pub fn set_connected(&self, connected: bool) -> io::Result<()> {
        let state = match (self.instance, connected) {
            (Instance::Foreground, false) => b'f',
            (Instance::Foreground, true) => b'F',
            (Instance::Service, false) => b's',
            (Instance::Service, true) => b'S',
        };
        self.file.write_all_at(&[state], 0)
    }
}

pub fn status(config: &Path) -> io::Result<Option<Status>> {
    let file = match File::options()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(config.with_added_extension("run"))
    {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        result => result?,
    };
    match file.try_lock_shared() {
        Ok(()) => return Ok(None),
        Err(TryLockError::WouldBlock) => {}
        Err(TryLockError::Error(e)) => return Err(e),
    }
    let mut byte = [0];
    if file.read_at(&mut byte, 0)? == 0 {
        return Ok(None);
    }
    let [state] = byte;
    let instance = match state {
        b'f' | b'F' => Instance::Foreground,
        b's' | b'S' => Instance::Service,
        _ => return Err(io::Error::other("Invalid node runtime status")),
    };
    Ok(Some(Status {
        instance,
        connected: state.is_ascii_uppercase(),
    }))
}
