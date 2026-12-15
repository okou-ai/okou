//! Only the installed service follows the official release feed. A candidate
//! must prove its provenance and answer a real worker probe before promotion.
use crate::{
    config::NODE_VERSION,
    node::{context::NodeContext, worker::Worker},
};
use semver::Version;
use sha2::{Digest, Sha256};
use sigstore_verify::{
    VerificationPolicy,
    trust_root::{SIGSTORE_PRODUCTION_TRUSTED_ROOT, TrustedRoot},
    types::Bundle,
};
use std::{
    fs::{self, File},
    io::{self, Write},
    os::unix::fs::{MetadataExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::time::{Instant, sleep};

const MANIFEST: &str =
    "https://raw.githubusercontent.com/okou-ai/okou/main/.release-please-manifest.json";
const RELEASES: &str = "https://github.com/okou-ai/okou/releases/download";
const WORKFLOW: &str =
    "https://github.com/okou-ai/okou/.github/workflows/release-please.yml@refs/heads/main";
const AUTO: &str = ".okou-node-auto-update";
const REQUEST: &str = ".okou-node-update-request";
const POLL_INTERVAL: Duration = Duration::from_secs(5);
const METADATA_LIMIT: usize = 1024 * 1024;

fn stable(raw: &str) -> io::Result<Version> {
    let v = Version::parse(raw).map_err(io::Error::other)?;
    if !v.pre.is_empty() || !v.build.is_empty() {
        return Err(io::Error::other("Expected a stable Okou Node release"));
    }
    Ok(v)
}

fn asset() -> String {
    let (os, arch) = match (std::env::consts::OS, std::env::consts::ARCH) {
        ("macos", "aarch64") => ("darwin", "arm64"),
        ("macos", arch) => ("darwin", arch),
        other => other,
    };
    format!("okou-node-{os}-{arch}")
}

async fn fetch(url: &str, limit: usize) -> io::Result<Vec<u8>> {
    let mut response = reqwest::Client::builder()
        .https_only(true)
        .timeout(Duration::from_secs(180))
        .build()
        .map_err(io::Error::other)?
        .get(url)
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(io::Error::other)?;
    let mut data = Vec::new();
    while let Some(bytes) = response.chunk().await.map_err(io::Error::other)? {
        if data.len() + bytes.len() > limit {
            return Err(io::Error::other("Release asset too large"));
        }
        data.extend_from_slice(&bytes);
    }
    Ok(data)
}

async fn latest() -> io::Result<Version> {
    let manifest: serde_json::Value =
        serde_json::from_slice(&fetch(MANIFEST, METADATA_LIMIT).await?)?;
    stable(
        manifest
            .get("crates/okou-node")
            .and_then(|value| value.as_str())
            .unwrap_or_default(),
    )
}

fn verify(sums: &[u8], bundle: &[u8], binary: &[u8]) -> io::Result<()> {
    let root =
        TrustedRoot::from_json(SIGSTORE_PRODUCTION_TRUSTED_ROOT).map_err(io::Error::other)?;
    let bundle = Bundle::from_json(std::str::from_utf8(bundle).map_err(io::Error::other)?)
        .map_err(io::Error::other)?;
    let policy = VerificationPolicy::new(WORKFLOW, "https://token.actions.githubusercontent.com");
    sigstore_verify::verify(sums, &bundle, &policy, &root).map_err(io::Error::other)?;
    let digest: String = Sha256::digest(binary)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let line = format!("{digest}  {}", asset());
    if !std::str::from_utf8(sums)
        .map_err(io::Error::other)?
        .lines()
        .any(|entry| entry == line)
    {
        return Err(io::Error::other(
            "Node binary does not match signed checksums",
        ));
    }
    Ok(())
}

async fn stage(exe: &Path, version: &Version) -> io::Result<tempfile::TempPath> {
    let base = format!("{RELEASES}/okou-node-v{version}");
    let sums = fetch(&format!("{base}/SHA256SUMS"), METADATA_LIMIT).await?;
    let bundle = fetch(&format!("{base}/provenance.sigstore.json"), METADATA_LIMIT).await?;
    let bytes = fetch(&format!("{base}/{}", asset()), 128 * 1024 * 1024).await?;
    let dir = exe
        .parent()
        .ok_or_else(|| io::Error::other("Invalid node location"))?
        .to_owned();
    tokio::task::spawn_blocking(move || {
        verify(&sums, &bundle, &bytes)?;
        let mut file = tempfile::NamedTempFile::new_in(dir)?;
        file.write_all(&bytes)?;
        file.as_file()
            .set_permissions(fs::Permissions::from_mode(0o755))?;
        file.as_file().sync_all()?;
        Ok(file.into_temp_path())
    })
    .await?
}

pub fn enabled(exe: &Path) -> bool {
    exe.with_file_name(AUTO).is_file()
}

fn touch(path: PathBuf) -> io::Result<()> {
    match File::create_new(path) {
        Ok(_) => Ok(()),
        Err(err) if err.kind() == io::ErrorKind::AlreadyExists => Ok(()),
        Err(err) => Err(err),
    }
}

fn remove(path: PathBuf) -> io::Result<bool> {
    match fs::remove_file(path) {
        Ok(()) => Ok(true),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err),
    }
}

// Keep the resident executable available for rollback without copying it.
// Never overwrite a separate manual installation made while a worker ran.
struct Rollback {
    dir: tempfile::TempDir,
    installed: u64,
}

impl Rollback {
    fn capture(exe: &Path) -> io::Result<Self> {
        let dir = tempfile::tempdir_in(
            exe.parent()
                .ok_or_else(|| io::Error::other("Invalid node location"))?,
        )?;
        fs::hard_link(exe, dir.path().join("resident"))?;
        Ok(Self {
            dir,
            installed: fs::metadata(exe)?.ino(),
        })
    }
    fn restore(self, exe: &Path) -> io::Result<()> {
        if fs::metadata(exe)?.ino() == self.installed {
            fs::rename(self.dir.path().join("resident"), exe)?;
        }
        Ok(())
    }
}

async fn install(
    exe: &Path,
    current: &str,
    automatic: bool,
    minimum: Option<&str>,
    rollback: Option<&mut Option<Rollback>>,
) -> io::Result<Option<Arc<Worker>>> {
    let version = latest().await?;
    if let Some(floor) = minimum
        && floor != "latest"
        && version < stable(floor)?
    {
        return Err(io::Error::other(
            "Published node is below the required version",
        ));
    }
    if version <= stable(current)? {
        return Ok(None);
    }
    let staged = stage(exe, &version).await?;
    let worker = Worker::start(&staged, &version.to_string()).await?;
    if automatic && !enabled(exe) {
        return Ok(None);
    }
    let target = if let Some(slot) = rollback {
        if slot.is_none() {
            *slot = Some(Rollback::capture(exe)?);
        }
        slot.as_mut()
    } else {
        None
    };
    let inode = fs::metadata(&staged)?.ino();
    if let Some(previous) = target.as_ref()
        && fs::metadata(exe)?.ino() != previous.installed
    {
        return Err(io::Error::other(
            "Node installation changed outside this service",
        ));
    }
    staged.persist(exe).map_err(|err| err.error)?;
    if let Some(previous) = target {
        previous.installed = inode;
    }
    Ok(Some(worker))
}

fn service_lock(exe: &Path) -> io::Result<Option<File>> {
    let file = File::options()
        .create(true)
        .truncate(false)
        .write(true)
        .open(exe.with_file_name(".okou-node-service.lock"))?;
    match file.try_lock() {
        Ok(()) => Ok(Some(file)),
        Err(fs::TryLockError::WouldBlock) => Ok(None),
        Err(fs::TryLockError::Error(err)) => Err(err),
    }
}

pub async fn command(check: bool, enable: bool, disable: bool) -> io::Result<()> {
    let exe = std::env::current_exe()?;
    if enable || disable {
        let marker = exe.with_file_name(AUTO);
        if enable {
            touch(marker)?;
        } else {
            remove(marker)?;
        }
        println!("Automatic service updates: {}", enabled(&exe));
    } else if check {
        println!("Installed: {NODE_VERSION}, latest: {}", latest().await?);
    } else if let Some(_lock) = service_lock(&exe)? {
        if let Some(worker) = install(&exe, NODE_VERSION, false, None, None).await? {
            println!("Installed Okou Node {}", worker.version);
        } else {
            println!("Already up to date");
        }
    } else {
        touch(exe.with_file_name(REQUEST))?;
        println!("Requested live update from the running service");
    }
    Ok(())
}

pub(crate) async fn required(exe: &Path, minimum: &str) -> io::Result<()> {
    if enabled(exe)
        && let Some(_lock) = service_lock(exe)?
    {
        install(exe, NODE_VERSION, true, Some(minimum), None).await?;
    }
    Ok(())
}

pub(crate) async fn supervise(exe: PathBuf, node: Arc<NodeContext>) -> io::Result<()> {
    // A manual update can already be running when the service starts.
    let _lock = loop {
        if let Some(lock) = service_lock(&exe)? {
            break lock;
        }
        sleep(POLL_INTERVAL).await;
    };
    let mut next = Instant::now();
    let mut rollback = None;
    let mut active: Option<Arc<Worker>> = None;
    loop {
        let candidate = next_worker(&exe, node.node_version(), &mut next, &mut rollback);
        active = match &active {
            Some(worker) => worker.replacement(candidate).await,
            None => Some(candidate.await),
        };
        node.set_worker(active.clone());
        if let Some(worker) = &active {
            tracing::info!(version = %worker.version, "Activated node worker");
        } else {
            tracing::error!("Worker exited, restoring resident services");
            if let Some(previous) = rollback.take() {
                previous.restore(&exe)?;
            }
        }
    }
}

// Keep the entire check (including slow downloads and the readiness probe)
// interruptible until the synchronous rename and handoff.
async fn next_worker(
    exe: &Path,
    current: String,
    next: &mut Instant,
    rollback: &mut Option<Rollback>,
) -> Arc<Worker> {
    loop {
        let manual = match remove(exe.with_file_name(REQUEST)) {
            Ok(requested) => requested,
            Err(error) => {
                tracing::warn!(%error, "Unable to consume manual update request");
                false
            }
        };
        if manual || (enabled(exe) && Instant::now() >= *next) {
            let jitter = uuid::Uuid::new_v4().as_u128() % 1800;
            *next = Instant::now() + Duration::from_secs(6 * 3600 + jitter as u64);
            match install(exe, &current, !manual, None, Some(rollback)).await {
                Ok(Some(worker)) => return worker,
                Ok(None) => {}
                Err(error) => tracing::warn!(%error, "Update failed, keeping current node"),
            }
        }
        sleep(POLL_INTERVAL).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::directories::DirectoryBrowser;
    use crate::node::context::{NodeContextOptions, NodeKind};
    use crate::node::ticket::TicketKeys;
    use futures_util::poll;

    fn test_node(home: &Path) -> Arc<NodeContext> {
        NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: TicketKeys::from_static(Default::default()),
            directories: Arc::new(DirectoryBrowser::new(home.to_owned())),
            node_id: None,
        })
    }

    #[tokio::test(start_paused = true)]
    async fn supervisor_takes_over_after_manual_update_releases_lock() {
        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("okou-node");
        let manual = service_lock(&exe).unwrap().unwrap();
        let mut supervisor = Box::pin(supervise(exe.clone(), test_node(dir.path())));
        assert!(poll!(&mut supervisor).is_pending());

        drop(manual);
        sleep(POLL_INTERVAL).await;
        assert!(poll!(&mut supervisor).is_pending());
        // Even with automatic updates disabled, the service owns live requests.
        assert!(service_lock(&exe).unwrap().is_none());
        drop(supervisor);
        assert!(service_lock(&exe).unwrap().is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn cancelling_a_waiting_supervisor_leaves_the_lock_available() {
        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("okou-node");
        let manual = service_lock(&exe).unwrap().unwrap();
        let mut supervisor = Box::pin(supervise(exe.clone(), test_node(dir.path())));
        assert!(poll!(&mut supervisor).is_pending());

        drop(supervisor);
        drop(manual);
        sleep(POLL_INTERVAL).await;
        assert!(service_lock(&exe).unwrap().is_some());
    }

    #[test]
    fn restore_only_replaces_the_failed_release() {
        for external in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let exe = dir.path().join("okou-node");
            fs::write(&exe, b"resident").unwrap();
            let mut rollback = Rollback::capture(&exe).unwrap();
            let replace = |data: &[u8]| {
                let mut file = tempfile::NamedTempFile::new_in(dir.path()).unwrap();
                file.write_all(data).unwrap();
                file.persist(&exe).unwrap();
            };
            replace(b"failed");
            rollback.installed = fs::metadata(&exe).unwrap().ino();
            if external {
                replace(b"manual");
            }
            rollback.restore(&exe).unwrap();
            let expected = if external { "manual" } else { "resident" };
            assert_eq!(fs::read_to_string(exe).unwrap(), expected);
        }
    }
}
