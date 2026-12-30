//! Only the installed service follows the official release feed. A candidate
//! must prove its provenance, start its runtime and report the expected version
//! before promotion.

use crate::{
    api::TokenManager,
    config::{NODE_VERSION, config_path, home_dir},
    instance::{self, Instance, Status},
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
use tokio::time::sleep;
use tokio_util::sync::CancellationToken;

const MANIFEST: &str = "https://static.okou.io/node-updates/okou/manifest.json";
const RELEASES: &str = "https://static.okou.io/node-updates/okou/releases";
const WORKFLOW: &str =
    "https://github.com/okou-ai/okou/.github/workflows/release-please.yml@refs/heads/main";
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

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReleaseManifest {
    schema_version: u32,
    version: String,
}

fn parse_manifest(bytes: &[u8]) -> io::Result<Version> {
    let manifest: ReleaseManifest = serde_json::from_slice(bytes)?;
    if manifest.schema_version != 1 {
        return Err(io::Error::other("Unsupported Okou Node release manifest"));
    }
    stable(&manifest.version)
}

fn release_base_url(version: &Version) -> String {
    format!("{RELEASES}/v{version}")
}

async fn latest() -> io::Result<Version> {
    parse_manifest(&fetch(MANIFEST, METADATA_LIMIT).await?)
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

#[derive(Debug)]
enum CandidateError {
    Retryable(io::Error),
    Invalid(io::Error),
}

impl From<io::Error> for CandidateError {
    fn from(error: io::Error) -> Self {
        Self::Retryable(error)
    }
}

impl CandidateError {
    fn probe(error: io::Error) -> Self {
        // A busy executable or exhausted process resources can prevent the
        // probe from starting at all. They say nothing about the release.
        match error.raw_os_error() {
            Some(libc::ETXTBSY | libc::EAGAIN | libc::ENOMEM | libc::EMFILE | libc::ENFILE) => {
                Self::Retryable(error)
            }
            _ => Self::Invalid(error),
        }
    }

    fn into_io(self) -> io::Error {
        match self {
            Self::Retryable(err) | Self::Invalid(err) => err,
        }
    }
}

async fn stage(exe: &Path, version: &Version) -> Result<tempfile::TempPath, CandidateError> {
    let base = release_base_url(version);
    let sums = fetch(&format!("{base}/SHA256SUMS"), METADATA_LIMIT).await?;
    let bundle = fetch(&format!("{base}/provenance.sigstore.json"), METADATA_LIMIT).await?;
    let bytes = fetch(&format!("{base}/{}", asset()), 128 * 1024 * 1024).await?;
    let dir = exe
        .parent()
        .ok_or_else(|| io::Error::other("Invalid node location"))?
        .to_owned();
    tokio::task::spawn_blocking(move || {
        verify(&sums, &bundle, &bytes).map_err(CandidateError::Invalid)?;
        let mut file = tempfile::NamedTempFile::new_in(dir)?;
        file.write_all(&bytes)?;
        file.as_file()
            .set_permissions(fs::Permissions::from_mode(0o755))?;
        file.as_file().sync_all()?;
        Ok(file.into_temp_path())
    })
    .await
    .map_err(io::Error::other)?
}

// Keep the resident executable available for rollback without copying it.
// Never overwrite a separate manual installation made during an update.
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
// lifetime of the service or the download.
pub fn lifecycle_lock(config: &Path) -> io::Result<File> {
    use std::os::unix::fs::DirBuilderExt;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(config.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
    try_lock(&config.with_added_extension("lifecycle.lock"))?
        .ok_or_else(|| io::Error::other("Another service change is in progress"))
}

pub async fn command(check: bool) -> io::Result<()> {
    if check {
        println!("Installed: {NODE_VERSION}, latest: {}", latest().await?);
    } else {
        // A command launched through this node shares its systemd cgroup.
        // Hand off before restart so the manager cannot kill the updater.
        #[cfg(target_os = "linux")]
        {
            let exe = std::env::current_exe()?;
            let service = service_file(&home_dir()?)?;
            if fs::read_to_string("/proc/self/cgroup").is_ok_and(|text| {
                text.lines()
                    .any(|line| line.split('/').any(|part| part == service.name))
            }) && let Some(state) = managed(&config_path()?, &service, &exe)?
            {
                crate::manager::schedule_update(&exe, state.generation)?;
                println!(
                    "Update started outside this session. Check okou-node status after reconnecting."
                );
                return Ok(());
            }
        }
        apply(None).await?;
    }
    Ok(())
}

#[cfg(target_os = "macos")]
fn signature_requirement(identifier: &str) -> String {
    format!(
        r#"-R=anchor apple generic and identifier "{identifier}" and certificate leaf[subject.OU] = "C5UWSXYB67""#
    )
}

#[cfg(target_os = "macos")]
pub fn verify_signature(path: &Path, identifier: &str, name: &str) -> io::Result<()> {
    let requirement = signature_requirement(identifier);
    let status = std::process::Command::new("/usr/bin/codesign")
        .args(["--verify", "--deep", "--strict", &requirement])
        .arg(path)
        .stdout(std::process::Stdio::null())
        .status()?;
    if !status.success() {
        return Err(io::Error::other(format!("Invalid {name} signature")));
    }
    Ok(())
}

#[cfg(target_os = "macos")]
pub fn verify_cli(cli: &Path) -> io::Result<()> {
    verify_signature(cli, "ai.okou.node.cli", "Okou Node CLI")
}

#[cfg(target_os = "macos")]
async fn verify_staged_cli(path: &Path) -> io::Result<()> {
    let requirement = signature_requirement("ai.okou.node.cli");
    let status = tokio::time::timeout(
        Duration::from_secs(30),
        tokio::process::Command::new("/usr/bin/codesign")
            .args(["--verify", "--deep", "--strict", &requirement])
            .arg(path)
            .stdout(std::process::Stdio::null())
            .kill_on_drop(true)
            .status(),
    )
    .await??;
    if !status.success() {
        return Err(io::Error::other("Invalid Okou Node CLI signature"));
    }
    Ok(())
}

pub async fn check_candidate(path: &Path, expected: &str) -> io::Result<()> {
    let output = tokio::time::timeout(
        Duration::from_secs(30),
        tokio::process::Command::new(path)
            .arg("probe-update")
            .env_remove("OKOU_NODE_TOKEN")
            .kill_on_drop(true)
            .output(),
    )
    .await??;
    if !output.status.success() || output.stdout.trim_ascii() != expected.as_bytes() {
        return Err(io::Error::other("Node update probe failed"));
    }
    Ok(())
}

async fn candidate(exe: &Path, version: &Version) -> Result<tempfile::TempPath, CandidateError> {
    let staged = stage(exe, version).await?;
    #[cfg(target_os = "macos")]
    verify_staged_cli(&staged)
        .await
        .map_err(CandidateError::probe)?;
    check_candidate(&staged, &version.to_string())
        .await
        .map_err(CandidateError::probe)?;
    Ok(staged)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum RecoveryUpdate {
    Installed,
    UpToDate,
    AlreadyFailed,
    Unmanaged,
    Cancelled,
    Failed(Option<Version>),
}

/// Check the release feed for a managed service after an abnormal failure or HTTP 426.
/// Only promotes a verified candidate strictly newer than `NODE_VERSION`.
pub(crate) async fn self_update_for_recovery(
    home: &Path,
    config: &Path,
    exe: &Path,
    tokens: &TokenManager,
    minimum: Option<&str>,
    skip_version: Option<&Version>,
    shutdown: &CancellationToken,
) -> RecoveryUpdate {
    recover_with(
        Installation {
            home,
            config,
            exe,
            tokens,
        },
        minimum,
        skip_version,
        shutdown,
        latest,
        |exe, version| async move { candidate(&exe, &version).await },
    )
    .await
}

#[derive(Clone, Copy)]
struct Installation<'a> {
    home: &'a Path,
    config: &'a Path,
    exe: &'a Path,
    tokens: &'a TokenManager,
}

async fn recover_with<LF, LFut, CF, CFut>(
    Installation {
        home,
        config,
        exe,
        tokens,
    }: Installation<'_>,
    minimum: Option<&str>,
    skip_version: Option<&Version>,
    shutdown: &CancellationToken,
    fetch_latest: LF,
    prepare_candidate: CF,
) -> RecoveryUpdate
where
    LF: FnOnce() -> LFut,
    LFut: std::future::Future<Output = io::Result<Version>>,
    CF: FnOnce(PathBuf, Version) -> CFut,
    CFut: std::future::Future<Output = Result<tempfile::TempPath, CandidateError>>,
{
    if shutdown.is_cancelled() {
        return RecoveryUpdate::Cancelled;
    }
    if tokens.check_enrollment().is_err() {
        return RecoveryUpdate::Unmanaged;
    }
    let Ok(service) = service_file(home) else {
        return RecoveryUpdate::Unmanaged;
    };
    let managed_state = match managed_in(home, config, &service, exe) {
        Ok(Some(state)) => state,
        Ok(None) => return RecoveryUpdate::Unmanaged,
        Err(error) => {
            tracing::warn!(%error, "Cannot inspect managed service state for recovery update");
            return RecoveryUpdate::Unmanaged;
        }
    };
    let _lock = match service_lock(exe) {
        Ok(Some(lock)) => lock,
        Ok(None) => {
            tracing::info!("Skipping recovery update while another update holds the service lock");
            return RecoveryUpdate::Failed(None);
        }
        Err(error) => {
            tracing::warn!(%error, "Cannot acquire service lock for recovery update");
            return RecoveryUpdate::Failed(None);
        }
    };
    let inode = match exe.metadata() {
        Ok(meta) => meta.ino(),
        Err(error) => {
            tracing::warn!(%error, "Cannot inspect current executable before recovery update");
            return RecoveryUpdate::Failed(None);
        }
    };
    let Some(latest_result) = shutdown.run_until_cancelled(fetch_latest()).await else {
        return RecoveryUpdate::Cancelled;
    };
    let version = match latest_result {
        Ok(version) => version,
        Err(error) => {
            tracing::warn!(%error, "Failed to check release manifest for recovery update");
            return RecoveryUpdate::Failed(None);
        }
    };
    if let Some(min) = minimum
        && min != "latest"
    {
        match stable(min) {
            Ok(required) if version < required => {
                tracing::warn!(
                    latest = %version,
                    minimum = %required,
                    "Published node is below the required version"
                );
                return RecoveryUpdate::Failed(None);
            }
            Ok(_) => {}
            Err(error) => {
                tracing::warn!(%error, minimum = min, "Invalid minimum required node version");
                return RecoveryUpdate::Failed(None);
            }
        }
    }
    let current = match stable(NODE_VERSION) {
        Ok(v) => v,
        Err(error) => {
            tracing::warn!(%error, "Current node version is not a stable semver release");
            return RecoveryUpdate::UpToDate;
        }
    };
    if version <= current {
        return RecoveryUpdate::UpToDate;
    }
    if skip_version == Some(&version) {
        return RecoveryUpdate::AlreadyFailed;
    }
    let Some(candidate_result) = shutdown
        .run_until_cancelled(prepare_candidate(exe.to_path_buf(), version.clone()))
        .await
    else {
        return RecoveryUpdate::Cancelled;
    };
    let staged = match candidate_result {
        Ok(staged) => staged,
        Err(CandidateError::Invalid(error)) => {
            tracing::warn!(%error, version = %version, "Recovery update candidate verification failed");
            return RecoveryUpdate::Failed(Some(version));
        }
        Err(CandidateError::Retryable(error)) => {
            tracing::warn!(%error, version = %version, "Recovery update preparation failed");
            return RecoveryUpdate::Failed(None);
        }
    };
    if shutdown.is_cancelled() {
        return RecoveryUpdate::Cancelled;
    }
    let _change = match lifecycle_lock(config) {
        Ok(lock) => lock,
        Err(error) => {
            tracing::warn!(%error, "Skipping recovery update promotion while lifecycle change is active");
            return RecoveryUpdate::Failed(None);
        }
    };
    let still_same_service = tokens.check_enrollment().is_ok()
        && exe.metadata().is_ok_and(|meta| meta.ino() == inode)
        && managed_in(home, config, &service, exe)
            .ok()
            .flatten()
            .is_some_and(|state| state.generation == managed_state.generation);
    if !still_same_service {
        tracing::warn!("Node installation changed during recovery update; skipping promotion");
        return RecoveryUpdate::Failed(None);
    }
    if let Err(error) = staged.persist(exe) {
        tracing::warn!(error = %error.error, version = %version, "Failed to persist recovery update binary");
        return RecoveryUpdate::Failed(None);
    }
    tracing::info!(from = NODE_VERSION, to = %version, "Installed recovery update; exiting for service restart");
    RecoveryUpdate::Installed
}

pub(crate) fn supports_remote_update(home: &Path, config: &Path, exe: &Path) -> bool {
    service_file(home)
        .and_then(|service| managed_in(home, config, &service, exe))
        .is_ok_and(|state| state.is_some())
}

fn managed(config: &Path, service: &ServiceFile, exe: &Path) -> io::Result<Option<Status>> {
    managed_in(&home_dir()?, config, service, exe)
}

fn managed_in(
    home: &Path,
    config: &Path,
    service: &ServiceFile,
    exe: &Path,
) -> io::Result<Option<Status>> {
    if !crate::service::default_config(home, config) {
        return Ok(None);
    }
    let current = instance::status(config)?.filter(|s| s.instance == Instance::Service);
    if current.is_none() || !service.path.try_exists()? || !service.uses(exe)? {
        return Ok(None);
    }
    Ok(current)
}

pub async fn apply(generation: Option<u64>) -> io::Result<()> {
    let exe = std::env::current_exe()?;
    let inode = exe.metadata()?.ino();
    let config = config_path()?;
    let service = service_file(&home_dir()?)?;
    let previous = managed(&config, &service, &exe)?;
    let original = previous.as_ref().map(|s| s.generation);
    if generation.is_some() && generation != original {
        return Ok(());
    }
    let version = latest().await?;
    let newer = version > stable(NODE_VERSION)?;
    let target = if newer {
        version.to_string()
    } else {
        NODE_VERSION.to_owned()
    };
    if !newer && previous.as_ref().is_none_or(|s| s.version == NODE_VERSION) {
        println!("Already up to date");
        return Ok(());
    }
    let candidate = if newer {
        Some(
            candidate(&exe, &version)
                .await
                .map_err(CandidateError::into_io)?,
        )
    } else {
        None
    };
    let _change = lifecycle_lock(&config)?;
    if exe.metadata()?.ino() != inode
        || managed(&config, &service, &exe)?.map(|s| s.generation) != original
    {
        return Err(io::Error::other("Node installation changed during update"));
    }
    let staged = candidate;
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
    home: PathBuf,
    config: PathBuf,
    requests: Arc<tokio::sync::Notify>,
) -> io::Result<()> {
    let _lock = loop {
        if let Some(lock) = service_lock(&exe)? {
            break lock;
        }
        sleep(POLL_INTERVAL).await;
    };
    loop {
        requests.notified().await;
        // During a rollback the previous service starts under the same
        // lifecycle lock. Avoid immediately retrying the failed release.
        if let Ok(_change) = lifecycle_lock(&config)
            && let Some(state) = managed_in(&home, &config, &service_file(&home)?, &exe)?
            && let Err(error) = crate::manager::schedule_update(&exe, state.generation)
        {
            tracing::warn!(%error, "Could not schedule service update");
        }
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
            dir.path().to_path_buf(),
            dir.path().join("config"),
            Arc::default(),
        ));
        assert!(poll!(&mut supervisor).is_pending());

        drop(manual);
        sleep(POLL_INTERVAL).await;
        assert!(poll!(&mut supervisor).is_pending());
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
            dir.path().to_path_buf(),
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
    fn parses_static_r2_release_manifest_and_release_url() {
        let version = parse_manifest(
            br#"{"schemaVersion":1,"version":"1.28.0","pubDate":"2026-12-18T00:00:00.000Z"}"#,
        )
        .unwrap();
        assert_eq!(version, Version::new(1, 28, 0));
        assert_eq!(
            release_base_url(&version),
            "https://static.okou.io/node-updates/okou/releases/v1.28.0"
        );

        assert!(parse_manifest(br#"{"schemaVersion":2,"version":"1.28.0"}"#).is_err());
        assert!(parse_manifest(br#"{"schemaVersion":1,"version":"1.28.0-beta.1"}"#).is_err());
        assert!(parse_manifest(br#"{"schemaVersion":1}"#).is_err());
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

    struct ManagedFixture {
        home: tempfile::TempDir,
        config: PathBuf,
        exe: PathBuf,
        tokens: TokenManager,
        _running: instance::RunningNode,
    }

    impl ManagedFixture {
        fn installation(&self) -> Installation<'_> {
            Installation {
                home: self.home.path(),
                config: &self.config,
                exe: &self.exe,
                tokens: &self.tokens,
            }
        }
    }

    fn managed_fixture() -> ManagedFixture {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path();
        let config = home.join(".config/okou/node.json");
        let exe = home.join("bin/okou-node");
        fs::create_dir_all(exe.parent().unwrap()).unwrap();
        fs::write(&exe, b"resident-binary").unwrap();
        let service = service_file(home).unwrap();
        let install_opts = crate::service::InstallOptions {
            executable: exe.clone(),
            host_name: None,
        };
        #[cfg(target_os = "macos")]
        crate::service::install_user_service(
            &service,
            home,
            &install_opts,
            crate::service::LaunchdSession::from_manager_name("Background").unwrap(),
        )
        .unwrap();
        #[cfg(not(target_os = "macos"))]
        crate::service::install_user_service(&service, &install_opts).unwrap();
        let running = instance::RunningNode::acquire(
            &config,
            Instance::Service,
            &instance::Identity::new("https://api.example.test", "inst", "cred", "host".into()),
        )
        .unwrap();
        crate::config::NodeConfig {
            api_url: "https://api.example.test".into(),
            installation_id: "inst".into(),
            host_credential: Some("cred".into()),
            ..Default::default()
        }
        .save(&config)
        .unwrap();
        let tokens = TokenManager::saved_service_token("cred".into(), config.clone());
        ManagedFixture {
            home: temp,
            config,
            exe,
            tokens,
            _running: running,
        }
    }

    #[tokio::test]
    async fn recovery_update_skips_unmanaged_service_and_custom_config() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let shutdown = CancellationToken::new();

        // Custom config path is unmanaged and must not fetch manifest.
        let custom_config = install.home.join("custom/node.json");
        let outcome = recover_with(
            Installation {
                config: &custom_config,
                ..install
            },
            None,
            None,
            &shutdown,
            || async { panic!("unmanaged config must not fetch manifest") },
            |_, _| async { panic!("unmanaged config must not stage candidate") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::Unmanaged);

        // Unmanaged binary path (not referenced by service file) is skipped.
        let other_exe = install.home.join("other/okou-node");
        fs::create_dir_all(other_exe.parent().unwrap()).unwrap();
        fs::write(&other_exe, b"custom").unwrap();
        let outcome = recover_with(
            Installation {
                exe: &other_exe,
                ..install
            },
            None,
            None,
            &shutdown,
            || async { panic!("unmanaged binary must not fetch manifest") },
            |_, _| async { panic!("unmanaged binary must not stage candidate") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::Unmanaged);
        assert_eq!(fs::read(install.exe).unwrap(), b"resident-binary");
    }

    #[tokio::test]
    async fn recovery_update_respects_up_to_date_minimum_and_skip_version() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let shutdown = CancellationToken::new();
        let current = stable(NODE_VERSION).unwrap();
        let newer = Version::new(current.major + 1, 0, 0);

        // Latest == current -> UpToDate.
        let outcome = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async { Ok(current.clone()) },
            |_, _| async { panic!("up-to-date must not stage candidate") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::UpToDate);

        // Latest below 426 minimum -> Failed(None), no download.
        let required_min = format!("{}.0.0", current.major + 2);
        let outcome = recover_with(
            install,
            Some(&required_min),
            None,
            &shutdown,
            || async { Ok(newer.clone()) },
            |_, _| async { panic!("below-minimum version must not stage candidate") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::Failed(None));

        // Latest matches skip_version -> AlreadyFailed, no re-download.
        let outcome = recover_with(
            install,
            None,
            Some(&newer),
            &shutdown,
            || async { Ok(newer.clone()) },
            |_, _| async { panic!("skipped version must not re-download") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::AlreadyFailed);
    }

    #[tokio::test]
    async fn recovery_update_distinguishes_invalid_candidate_from_transport_failure() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let shutdown = CancellationToken::new();
        let current = stable(NODE_VERSION).unwrap();
        let newer = Version::new(current.major + 1, 0, 0);

        let invalid = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async { Ok(newer.clone()) },
            |_, _| async { Err(CandidateError::Invalid(io::Error::other("bad signature"))) },
        )
        .await;
        assert_eq!(invalid, RecoveryUpdate::Failed(Some(newer.clone())));

        let transport = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async { Ok(newer.clone()) },
            |_, _| async { Err(CandidateError::Retryable(io::Error::other("reset"))) },
        )
        .await;
        assert_eq!(transport, RecoveryUpdate::Failed(None));
        assert_eq!(fs::read(install.exe).unwrap(), b"resident-binary");
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn busy_probe_executable_does_not_disqualify_a_release() {
        let mut staged = tempfile::NamedTempFile::new().unwrap();
        staged.write_all(b"#!/bin/sh\necho 2.0.0\n").unwrap();
        fs::set_permissions(staged.path(), fs::Permissions::from_mode(0o755)).unwrap();
        // Linux refuses exec while a writable descriptor is still open.
        let error = check_candidate(staged.path(), "2.0.0").await.unwrap_err();
        assert_eq!(error.raw_os_error(), Some(libc::ETXTBSY));
        assert!(matches!(
            CandidateError::probe(error),
            CandidateError::Retryable(_)
        ));

        let path = staged.into_temp_path();
        check_candidate(&path, "2.0.0").await.unwrap();
        let mismatch = check_candidate(&path, "3.0.0").await.unwrap_err();
        assert!(matches!(
            CandidateError::probe(mismatch),
            CandidateError::Invalid(_)
        ));
    }

    #[tokio::test]
    async fn recovery_update_promotes_verified_newer_candidate_and_checks_inode() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let shutdown = CancellationToken::new();
        let current = stable(NODE_VERSION).unwrap();
        let newer = Version::new(current.major + 1, 0, 0);

        // A manual installation can happen during the manifest fetch, before staging.
        let raced = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async {
                let mut manual =
                    tempfile::NamedTempFile::new_in(install.exe.parent().unwrap()).unwrap();
                manual.write_all(b"manual-install").unwrap();
                manual.persist(install.exe).unwrap();
                Ok(newer.clone())
            },
            |target, _| async move {
                let mut staged = tempfile::NamedTempFile::new_in(target.parent().unwrap()).unwrap();
                staged.write_all(b"stale-candidate").unwrap();
                Ok(staged.into_temp_path())
            },
        )
        .await;
        assert_eq!(raced, RecoveryUpdate::Failed(None));
        assert_eq!(fs::read(install.exe).unwrap(), b"manual-install");

        // Clean promotion persists the staged binary atomically.
        let installed = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async { Ok(newer.clone()) },
            |target, _| {
                let dir = target.parent().unwrap().to_path_buf();
                async move {
                    let mut staged = tempfile::NamedTempFile::new_in(&dir).unwrap();
                    staged.write_all(b"promoted-binary").unwrap();
                    Ok(staged.into_temp_path())
                }
            },
        )
        .await;
        assert_eq!(installed, RecoveryUpdate::Installed);
        assert_eq!(fs::read(install.exe).unwrap(), b"promoted-binary");
    }

    #[tokio::test]
    async fn logout_during_staging_prevents_recovery_restart() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let mut saved = crate::config::NodeConfig::load_or_default(install.config).unwrap();
        let newer = Version::new(stable(NODE_VERSION).unwrap().major + 1, 0, 0);
        let outcome = recover_with(
            install,
            None,
            None,
            &CancellationToken::new(),
            || async { Ok(newer) },
            |target, _| async move {
                saved.clear_credentials();
                saved.save(install.config).unwrap();
                Ok(tempfile::NamedTempFile::new_in(target.parent().unwrap())
                    .unwrap()
                    .into_temp_path())
            },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::Failed(None));
        assert_eq!(fs::read(install.exe).unwrap(), b"resident-binary");

        let outcome = recover_with(
            install,
            Some("latest"),
            None,
            &CancellationToken::new(),
            || async { panic!("a signed-out service must not fetch a manifest") },
            |_, _| async { panic!("a signed-out service must not stage an update") },
        )
        .await;
        assert_eq!(outcome, RecoveryUpdate::Unmanaged);
    }

    #[tokio::test]
    async fn recovery_update_cancels_immediately_during_fetch_and_staging() {
        let fixture = managed_fixture();
        let install = fixture.installation();
        let current = stable(NODE_VERSION).unwrap();
        let newer = Version::new(current.major + 1, 0, 0);

        // Cancel during manifest fetch.
        let shutdown = CancellationToken::new();
        let cancel_fetch = shutdown.clone();
        let fetch_started = Arc::new(tokio::sync::Notify::new());
        let fetch_started_clone = fetch_started.clone();
        let fetch_cancel = tokio::spawn(async move {
            fetch_started_clone.notified().await;
            cancel_fetch.cancel();
        });
        let outcome = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async move {
                fetch_started.notify_one();
                std::future::pending::<io::Result<Version>>().await
            },
            |_, _| async { panic!("cancelled fetch must not stage candidate") },
        )
        .await;
        fetch_cancel.await.unwrap();
        assert_eq!(outcome, RecoveryUpdate::Cancelled);

        // Cancel during candidate download/probing.
        let shutdown = CancellationToken::new();
        let cancel_stage = shutdown.clone();
        let stage_started = Arc::new(tokio::sync::Notify::new());
        let stage_started_clone = stage_started.clone();
        let stage_cancel = tokio::spawn(async move {
            stage_started_clone.notified().await;
            cancel_stage.cancel();
        });
        let outcome = recover_with(
            install,
            None,
            None,
            &shutdown,
            || async { Ok(newer.clone()) },
            |_, _| {
                let stage_started = stage_started.clone();
                async move {
                    stage_started.notify_one();
                    std::future::pending::<Result<tempfile::TempPath, CandidateError>>().await
                }
            },
        )
        .await;
        stage_cancel.await.unwrap();
        assert_eq!(outcome, RecoveryUpdate::Cancelled);
        assert_eq!(fs::read(install.exe).unwrap(), b"resident-binary");
    }
}
