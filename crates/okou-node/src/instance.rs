//! One standalone runtime per config. A leftover file is never proof of life.
use std::fs::{self, File, TryLockError};
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileExt, MetadataExt, OpenOptionsExt};
use std::path::Path;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Instance {
    Foreground,
    Service,
}

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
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

#[derive(Serialize, Deserialize)]
struct Runtime {
    #[serde(flatten)]
    identity: Identity,
    version: String,
}

pub struct Status {
    // Keep this inode allocated for the entire restart check, including
    // when a service manager launches several short-lived processes.
    _record: File,
    pub generation: u64,
    pub version: String,
    pub identity: Identity,
    pub instance: Instance,
    pub connected: bool,
}

pub struct RunningNode {
    file: File,
    owner: File,
    instance: Instance,
}

impl Drop for RunningNode {
    fn drop(&mut self) {
        // A child between fork and exec can keep both locks alive after close.
        // Retire the status record before allowing a new owner to start.
        let _ = self.file.unlock();
        let _ = self.owner.unlock();
    }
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
        serde_json::to_writer(
            &mut pending,
            &Runtime {
                identity: identity.clone(),
                version: crate::config::NODE_VERSION.to_owned(),
            },
        )?;
        pending.as_file().try_lock().map_err(io::Error::from)?;
        let file = pending.persist(config.with_added_extension("run"))?;
        Ok(Self {
            file,
            owner,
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
    let generation = file.metadata()?.ino();
    let runtime: Runtime = serde_json::from_reader(&file)?;
    Ok(Some(Status {
        _record: file,
        generation,
        version: runtime.version,
        identity: runtime.identity,
        instance,
        connected: state.is_ascii_uppercase(),
    }))
}

/// A restart can return before the previous process has released its lock.
pub async fn wait_connected(
    config: &Path,
    identity: &Identity,
    previous: Option<&Status>,
    version: &str,
) -> io::Result<()> {
    use tokio::time::{Duration, Instant, sleep};
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        let state =
            status(config)?.filter(|s| previous.is_none_or(|old| old.generation != s.generation));
        if let Some(s) = &state {
            if s.instance != Instance::Service || s.identity != *identity {
                return Err(io::Error::other(
                    "Unexpected node identity after service restart",
                ));
            }
            if s.version != version {
                return Err(io::Error::other(format!(
                    "Expected service version {version}, found {}",
                    s.version
                )));
            }
            if s.connected {
                return Ok(());
            }
        }
        if Instant::now() >= deadline {
            return Err(io::Error::other(if state.is_some() {
                "Service running but not connected after 30s"
            } else {
                "New service did not report running after 30s"
            }));
        }
        sleep(Duration::from_millis(200)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dropping_a_node_releases_its_locks_even_with_inherited_descriptors() {
        let dir = tempfile::tempdir().unwrap();
        let config = dir.path().join("node.json");
        let identity = Identity::new("api", "device", "credential", "node".into());
        let node = RunningNode::acquire(&config, Instance::Service, &identity).unwrap();
        node.set_connected(true).unwrap();

        // Keep the same file descriptions open as a child would between fork and exec.
        let _record = node.file.try_clone().unwrap();
        let _owner = node.owner.try_clone().unwrap();
        let previous = status(&config).unwrap().unwrap();
        assert!(previous.connected);
        assert!(RunningNode::acquire(&config, Instance::Service, &identity).is_err());

        drop(node);
        assert!(status(&config).unwrap().is_none());
        let _replacement = RunningNode::acquire(&config, Instance::Service, &identity).unwrap();
        let current = status(&config).unwrap().unwrap();
        assert_ne!(current.generation, previous.generation);
        assert!(!current.connected);
    }
}
