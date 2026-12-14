//! One standalone runtime per config. A leftover file is never proof of life.
use std::fs::{self, File, TryLockError};
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::Path;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Instance {
    Foreground,
    Service,
}

#[derive(Serialize, Deserialize, PartialEq, Eq)]
pub struct Identity {
    pub name: String,
    pub enrollment: [u8; 32],
}

impl Identity {
    pub fn new(api: &str, installation: &str, credential: &str, name: String) -> Self {
        Self {
            name,
            enrollment: Self::enrollment(api, installation, credential),
        }
    }

    pub fn enrollment(api: &str, installation: &str, credential: &str) -> [u8; 32] {
        // Compare the actual login without copying the bearer token to the status file.
        let mut digest = Sha256::new();
        for field in [api, installation, credential] {
            digest.update((field.len() as u64).to_be_bytes());
            digest.update(field.as_bytes());
        }
        digest.finalize().into()
    }
}

pub struct Status {
    pub identity: Identity,
    pub instance: Instance,
    pub connected: bool,
}

pub struct RunningNode {
    file: File,
    _owner: File,
    instance: Instance,
}

impl RunningNode {
    pub fn acquire(config: &Path, instance: Instance, identity: &Identity) -> io::Result<Self> {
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
        let mut pending = tempfile::NamedTempFile::new_in(parent)?;
        // Only the first byte changes after publication.
        pending.write_all(&[instance.state(false)])?;
        serde_json::to_writer(&mut pending, identity)?;
        pending.as_file().try_lock().map_err(io::Error::from)?;
        let file = pending.persist(config.with_added_extension("run"))?;
        Ok(Self {
            file,
            _owner: owner,
            instance,
        })
    }

    // Publish both fields in one byte so a reader cannot mix two updates.
    pub fn set_connected(&self, connected: bool) -> io::Result<()> {
        self.file.write_all_at(&[self.instance.state(connected)], 0)
    }
}

impl Instance {
    fn state(self, connected: bool) -> u8 {
        match (self, connected) {
            (Instance::Foreground, false) => b'f',
            (Instance::Foreground, true) => b'F',
            (Instance::Service, false) => b's',
            (Instance::Service, true) => b'S',
        }
    }
}

pub fn status(config: &Path) -> io::Result<Option<Status>> {
    let mut file = match File::options()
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
    file.read_exact(&mut byte)?;
    let [state] = byte;
    let instance = match state {
        b'f' | b'F' => Instance::Foreground,
        b's' | b'S' => Instance::Service,
        _ => return Err(io::Error::other("Invalid node runtime status")),
    };
    Ok(Some(Status {
        identity: serde_json::from_reader(file)?,
        instance,
        connected: state.is_ascii_uppercase(),
    }))
}
