//! Only the installed service follows the official release feed. A candidate
//! must prove its provenance and answer a real worker probe before promotion.
use crate::{
    config::{NODE_VERSION, config_path, home_dir},
    instance::{self, Instance, Status},
    node::worker::Worker,
    service::{ServiceFile, service_file},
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
        if fs::metadata(exe)?.ino() != self.installed {
            return Err(io::Error::other(
                "Node changed externally. Skipping rollback and restart",
            ));
        }
        fs::rename(self.dir.path().join("resident"), exe)
    }
}

fn try_lock(path: &Path) -> io::Result<Option<File>> {
    use std::os::unix::fs::OpenOptionsExt;
    let file = File::options()
        .create(true)
        .truncate(false)
        .write(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?;
    match file.try_lock() {
        Ok(()) => Ok(Some(file)),
        Err(fs::TryLockError::WouldBlock) => Ok(None),
        Err(fs::TryLockError::Error(err)) => Err(err),
    }
}

fn service_lock(exe: &Path) -> io::Result<Option<File>> {
    try_lock(&exe.with_file_name(".okou-node-service.lock"))
}

// Serialize the actual cutover with install/uninstall, never with the
// lifetime of the service or a potentially unbounded wait for idle.
pub fn lifecycle_lock(config: &Path) -> io::Result<File> {
    use std::os::unix::fs::DirBuilderExt;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(config.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
    try_lock(&config.with_added_extension("lifecycle.lock"))?
        .ok_or_else(|| io::Error::other("Another service change is in progress"))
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
    } else {
        // A command launched through this node shares its systemd cgroup.
        // Hand off before restart so the manager cannot kill the updater.
        #[cfg(target_os = "linux")]
        {
            let service = service_file(&home_dir()?)?;
            if fs::read_to_string("/proc/self/cgroup").is_ok_and(|text| {
                text.lines()
                    .any(|line| line.split('/').any(|part| part == service.name))
            }) && let Some(state) = managed(&config_path()?, &service, &exe)?
            {
                crate::manager::schedule_update(&exe, state.generation, false)?;
                println!(
                    "Update started outside this session. Check okou-node status after reconnecting."
                );
                return Ok(());
            }
        }
        apply(None, false).await?;
    }
    Ok(())
}

async fn candidate(exe: &Path, version: &Version) -> io::Result<(tempfile::TempPath, Arc<Worker>)> {
    let staged = stage(exe, version).await?;
    let worker = Worker::start(&staged, &version.to_string()).await?;
    Ok((staged, worker))
}

// Registration was refused before any work could start. The service
// manager already restarts the node when registration exits.
pub(crate) async fn required(exe: &Path, minimum: &str) -> io::Result<()> {
    if enabled(exe)
        && let Some(_lock) = service_lock(exe)?
    {
        let version = latest().await?;
        if minimum != "latest" && version < stable(minimum)? {
            return Err(io::Error::other(
                "Published node is below the required version",
            ));
        }
        if version > stable(NODE_VERSION)? {
            let inode = exe.metadata()?.ino();
            let (staged, _worker) = candidate(exe, &version).await?;
            let _change = lifecycle_lock(&config_path()?)?;
            if enabled(exe) && exe.metadata()?.ino() == inode {
                staged.persist(exe).map_err(|e| e.error)?;
            }
        }
    }
    Ok(())
}

pub(crate) fn supports_remote_update(config: &Path, exe: &Path) -> bool {
    home_dir()
        .and_then(|home| service_file(&home))
        .and_then(|service| managed(config, &service, exe))
        .is_ok_and(|state| state.is_some())
}

fn managed(config: &Path, service: &ServiceFile, exe: &Path) -> io::Result<Option<Status>> {
    if !crate::service::default_config(&home_dir()?, config) {
        return Ok(None);
    }
    let current = instance::status(config)?.filter(|s| s.instance == Instance::Service);
    if current.is_none() || !service.path.try_exists()? || !service.uses(exe)? {
        return Ok(None);
    }
    Ok(current)
}

async fn wait_idle(
    config: &Path,
    exe: &Path,
    generation: u64,
) -> io::Result<tokio::net::UnixStream> {
    loop {
        if !enabled(exe) || !instance::status(config)?.is_some_and(|s| s.generation == generation) {
            return Err(io::Error::other("Automatic update cancelled"));
        }
        if let Some(permit) = tokio::time::timeout(
            Duration::from_secs(25),
            crate::doctor::reserve_restart(config),
        )
        .await??
        {
            return Ok(permit);
        }
        sleep(POLL_INTERVAL).await;
    }
}

pub async fn apply(generation: Option<u64>, automatic: bool) -> io::Result<()> {
    let exe = std::env::current_exe()?;
    let inode = exe.metadata()?.ino();
    let config = config_path()?;
    let service = service_file(&home_dir()?)?;
    let previous = managed(&config, &service, &exe)?;
    let original = previous.as_ref().map(|s| s.generation);
    if (generation.is_some() && generation != original) || (automatic && !enabled(&exe)) {
        return Ok(());
    }
    let _auto_lock = if automatic {
        // A busy host can stay online across multiple polling intervals.
        let Some(lock) = try_lock(&config.with_added_extension("automatic.lock"))? else {
            return Ok(());
        };
        Some(lock)
    } else {
        None
    };
    let version = latest().await?;
    let newer = version > stable(NODE_VERSION)?;
    let target = if newer {
        version.to_string()
    } else {
        NODE_VERSION.to_owned()
    };
    if !newer
        && previous
            .as_ref()
            .is_none_or(|s| s.version.as_deref() == Some(NODE_VERSION))
    {
        println!("Already up to date");
        return Ok(());
    }
    let candidate = if newer {
        Some(candidate(&exe, &version).await?)
    } else {
        None
    };
    let _permit = if automatic {
        let generation = generation.ok_or(io::ErrorKind::InvalidInput)?;
        let idle = wait_idle(&config, &exe, generation);
        Some(match &candidate {
            Some((_, worker)) => worker
                .while_alive(idle)
                .await
                .ok_or_else(|| io::Error::other("Candidate exited while waiting for idle"))??,
            None => idle.await?,
        })
    } else {
        None
    };

    let _change = lifecycle_lock(&config)?;
    if exe.metadata()?.ino() != inode
        || managed(&config, &service, &exe)?.map(|s| s.generation) != original
    {
        return Err(io::Error::other("Node installation changed during update"));
    }
    if automatic && !enabled(&exe) {
        return Ok(());
    }
    let staged = candidate.map(|(file, _)| file);
    let Some(previous) = previous else {
        // Do not take over foreground, embedded or externally supervised nodes.
        let _lock = service_lock(&exe)?.ok_or_else(|| {
            io::Error::other("Cannot identify the running service. Run okou-node install first.")
        })?;
        if let Some(file) = staged {
            file.persist(&exe).map_err(|e| e.error)?;
        }
        println!("Installed Okou Node {target}. Restart any foreground node manually.");
        return Ok(());
    };
    activate(&exe, staged, &target, &config, &previous, || {
        crate::manager::restart(&service).map_err(io::Error::other)
    })
    .await?;
    println!("Connected to Okou with service version {target}");
    Ok(())
}

async fn activate(
    exe: &Path,
    staged: Option<tempfile::TempPath>,
    version: &str,
    config: &Path,
    previous: &Status,
    restart: impl Fn() -> io::Result<()>,
) -> io::Result<()> {
    let rollback = if let Some(file) = staged {
        let mut backup = Rollback::capture(exe)?;
        backup.installed = fs::metadata(&file)?.ino();
        file.persist(exe).map_err(|e| e.error)?;
        Some(backup)
    } else {
        // The installer or a previous live update already changed the CLI.
        None
    };
    let result = async {
        restart()?;
        instance::wait_connected(config, &previous.identity, Some(previous), version).await
    }
    .await;
    if let Err(error) = result {
        if let Some(backup) = rollback {
            backup.restore(exe)?;
            let before = instance::status(config)?;
            restart().map_err(|e| {
                io::Error::other(format!("{error}. Restored binary but restart failed: {e}"))
            })?;
            instance::wait_connected(config, &previous.identity, before.as_ref(), NODE_VERSION)
                .await
                .map_err(|e| {
                    io::Error::other(format!(
                        "{error}. Restored binary but reconnect failed: {e}"
                    ))
                })?;
            return Err(io::Error::other(format!(
                "{error}. Previous release restored and connected"
            )));
        }
        return Err(error);
    }
    Ok(())
}

pub(crate) async fn supervise(
    exe: PathBuf,
    config: PathBuf,
    requests: Arc<tokio::sync::Notify>,
) -> io::Result<()> {
    let _lock = loop {
        if let Some(lock) = service_lock(&exe)? {
            break lock;
        }
        sleep(POLL_INTERVAL).await;
    };
    let mut requested = false;
    let mut next = Instant::now();
    loop {
        // Accept requests left by older CLIs during a rolling upgrade.
        let manual = remove(exe.with_file_name(REQUEST))? || requested;
        if manual || (enabled(&exe) && Instant::now() >= next) {
            let jitter = uuid::Uuid::new_v4().as_u128() % 1800;
            next = Instant::now() + Duration::from_secs(6 * 3600 + jitter as u64);
            // During a rollback the previous service starts under the same
            // lifecycle lock. Avoid immediately retrying the failed release.
            if let Ok(_change) = lifecycle_lock(&config)
                && let Some(state) = managed(&config, &service_file(&home_dir()?)?, &exe)?
                && let Err(error) = crate::manager::schedule_update(&exe, state.generation, !manual)
            {
                tracing::warn!(%error, "Could not schedule service update");
            }
        }
        requested = tokio::select! {
            () = requests.notified() => true,
            () = sleep(POLL_INTERVAL) => false,
        };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use futures_util::poll;

    #[tokio::test(start_paused = true)]
    async fn supervisor_takes_over_after_manual_update_releases_lock() {
        let dir = tempfile::tempdir().unwrap();
        let exe = dir.path().join("okou-node");
        let manual = service_lock(&exe).unwrap().unwrap();
        let mut supervisor = Box::pin(supervise(
            exe.clone(),
            dir.path().join("config"),
            Arc::default(),
        ));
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
        let mut supervisor = Box::pin(supervise(
            exe.clone(),
            dir.path().join("config"),
            Arc::default(),
        ));
        assert!(poll!(&mut supervisor).is_pending());

        drop(supervisor);
        drop(manual);
        sleep(POLL_INTERVAL).await;
        assert!(service_lock(&exe).unwrap().is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn activation_requires_a_fresh_connected_service_and_rolls_back_on_failure() {
        use crate::instance::{Identity, RunningNode};
        use std::cell::{Cell, RefCell};
        for outcome in [
            "connected",
            "stale",
            "offline",
            "wrong-version",
            "restart-error",
        ] {
            let dir = tempfile::tempdir().unwrap();
            let config = dir.path().join("node.json");
            let exe = dir.path().join("okou-node");
            fs::write(&exe, "original").unwrap();
            let file = tempfile::NamedTempFile::new_in(dir.path()).unwrap();
            fs::write(file.path(), "candidate").unwrap();
            let identity = Identity::new("api", "device", "credential", "node".into());
            let start = |connected| {
                let node = RunningNode::acquire(&config, Instance::Service, &identity).unwrap();
                node.set_connected(connected).unwrap();
                node
            };
            let node = RefCell::new(Some(start(true)));
            let previous = instance::status(&config).unwrap().unwrap();
            let calls = Cell::new(0);
            let result = activate(
                &exe,
                Some(file.into_temp_path()),
                if outcome == "wrong-version" {
                    "9.99.99"
                } else {
                    NODE_VERSION
                },
                &config,
                &previous,
                || {
                    calls.set(calls.get() + 1);
                    let first = calls.get() == 1;
                    assert_eq!(
                        fs::read_to_string(&exe).unwrap(),
                        if first { "candidate" } else { "original" }
                    );
                    if first && outcome == "restart-error" {
                        return Err(io::Error::other("restart failed"));
                    }
                    if !first || outcome != "stale" {
                        node.take();
                        node.replace(Some(start(!first || outcome != "offline")));
                    }
                    Ok(())
                },
            )
            .await;
            if outcome == "connected" {
                result.unwrap();
                assert_eq!(calls.get(), 1);
            } else {
                assert!(
                    result
                        .unwrap_err()
                        .to_string()
                        .contains("restored and connected"),
                    "{outcome}"
                );
                assert_eq!(calls.get(), 2);
            }
            let state = instance::status(&config).unwrap().unwrap();
            assert!(state.connected);
            assert_ne!(state.generation, previous.generation);
        }
    }

    #[test]
    fn lifecycle_changes_are_exclusive() {
        let dir = tempfile::tempdir().unwrap();
        let config = dir.path().join("node.json");
        let guard = lifecycle_lock(&config).unwrap();
        assert!(lifecycle_lock(&config).is_err());
        drop(guard);
        assert!(lifecycle_lock(&config).is_ok());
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
            assert_eq!(rollback.restore(&exe).is_err(), external);
            let expected = if external { "manual" } else { "resident" };
            assert_eq!(fs::read_to_string(exe).unwrap(), expected);
        }
    }
}
