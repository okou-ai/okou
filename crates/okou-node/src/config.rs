use std::fs::{self, DirBuilder, File, OpenOptions, TryLockError};
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use url::Url;
use uuid::Uuid;

pub const DEFAULT_API_URL: &str = "https://api.okou.ai";
pub const PROD_OAUTH_ISSUER: &str = "https://clerk.okou.ai";
pub const PROD_OAUTH_CLIENT_ID: &str = "FisY1lP8QRoJRT2H";
pub const DEV_OAUTH_ISSUER: &str = "https://informed-calf-6.clerk.accounts.dev";
pub const DEV_OAUTH_CLIENT_ID: &str = "RiFwZMIOtSyQVaC7";
// Used only once in memory during `okou-node login` to enroll this host and
// mint a per-host credential; no offline_access refresh token is requested or stored.
// Registered Clerk scope shared with installed clients.
pub const NODE_OAUTH_SCOPE: &str = "openid profile user:org:read okou:gateway:host";
pub const NODE_VERSION: &str = env!("CARGO_PKG_VERSION");

pub fn default_client_id_for_issuer(issuer: &str) -> Option<&'static str> {
    match issuer.trim_end_matches('/') {
        PROD_OAUTH_ISSUER => Some(PROD_OAUTH_CLIENT_ID),
        DEV_OAUTH_ISSUER => Some(DEV_OAUTH_CLIENT_ID),
        _ => None,
    }
}

pub fn is_loopback_host(url: &Url) -> bool {
    matches!(
        url.host_str(),
        Some("127.0.0.1" | "localhost" | "::1" | "[::1]")
    )
}

/// Require HTTPS for remote endpoints; permit plaintext HTTP only on loopback for local dev/tests.
pub fn validate_https_or_loopback(raw: &str, label: &str) -> Result<Url, String> {
    let parsed = Url::parse(raw).map_err(|err| format!("Invalid {label} URL: {err}"))?;
    match parsed.scheme() {
        "https" => Ok(parsed),
        "http" if is_loopback_host(&parsed) => Ok(parsed),
        scheme => Err(format!(
            "{label} URL must use https:// (got {scheme}:// for non-loopback host)"
        )),
    }
}

/// Require WSS for remote pipe relays; permit plaintext WS only on loopback for local dev/tests.
pub fn validate_wss_or_loopback(raw: &str) -> Result<Url, String> {
    let parsed = Url::parse(raw).map_err(|err| format!("Invalid pipe URL: {err}"))?;
    match parsed.scheme() {
        "wss" => Ok(parsed),
        "ws" if is_loopback_host(&parsed) => Ok(parsed),
        scheme => Err(format!(
            "Pipe relay URL must use wss:// (got {scheme}:// for non-loopback host)"
        )),
    }
}

/// Create a private (`0700`) directory without a world-readable race window and verify its mode.
pub fn ensure_private_dir(dir: &Path) -> io::Result<()> {
    if !dir.exists() {
        DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    }
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    let mode = fs::metadata(dir)?.permissions().mode() & 0o777;
    if mode & 0o077 != 0 {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            format!(
                "Refusing to use directory with unsafe permissions ({mode:o}): {}",
                dir.display()
            ),
        ));
    }
    Ok(())
}

/// Atomically create a new `0600` file so secrets are never world-readable, even briefly.
pub fn write_private_file_new(path: &Path, content: &[u8]) -> io::Result<()> {
    let mut file = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(path)?;
    file.write_all(content)?;
    file.sync_all()?;
    Ok(())
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct NodeConfig {
    pub api_url: String,
    pub installation_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_credential: Option<String>,
}

impl Default for NodeConfig {
    fn default() -> Self {
        Self {
            api_url: env_non_empty("OKOU_API_URL").unwrap_or_else(|| DEFAULT_API_URL.to_string()),
            installation_id: Uuid::new_v4().to_string(),
            host_id: None,
            host_name: None,
            host_credential: None,
        }
    }
}

impl NodeConfig {
    pub fn load_or_default(path: &Path) -> io::Result<Self> {
        // Status and a service under the old updater can still read the
        // pre-migration file. Validate the same descriptor we deserialize.
        if path.ends_with("gateway.json") && env_non_empty("OKOU_NODE_CONFIG").is_none() {
            return Ok(open_private_config(path)?
                .map(|(_, config)| config)
                .unwrap_or_default());
        }
        match fs::read_to_string(path) {
            Ok(raw) => serde_json::from_str(&raw).map_err(|err| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("Invalid node config at {}: {err}", path.display()),
                )
            }),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(Self::default()),
            Err(err) => Err(err),
        }
    }

    pub fn save(&self, path: &Path) -> io::Result<()> {
        if let Some(parent) = path.parent() {
            ensure_private_dir(parent)?;
        }
        let encoded = serde_json::to_vec_pretty(self).map_err(|err| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Failed to serialize node config: {err}"),
            )
        })?;
        let tmp_name = format!(
            ".{}.{}.tmp",
            path.file_name()
                .and_then(|name| name.to_str())
                .unwrap_or("node.json"),
            Uuid::new_v4()
        );
        let tmp_path = path.with_file_name(tmp_name);
        if let Err(err) = write_private_file_new(&tmp_path, &encoded) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        if let Err(err) = fs::rename(&tmp_path, path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        Ok(())
    }

    pub fn resolved_host_name(&self, override_name: Option<&str>) -> String {
        override_name
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .map(str::to_string)
            .or_else(|| {
                self.host_name
                    .as_deref()
                    .map(str::trim)
                    .filter(|name| !name.is_empty())
                    .map(str::to_string)
            })
            .unwrap_or_else(default_host_name)
    }

    pub fn resolved_credential(&self) -> Option<String> {
        env_non_empty("OKOU_NODE_TOKEN").or_else(|| {
            self.host_credential
                .as_deref()
                .map(str::trim)
                .filter(|t| !t.is_empty())
                .map(str::to_string)
        })
    }

    pub fn resolved_client_id(
        &self,
        override_client_id: Option<&str>,
        issuer: &str,
    ) -> Option<String> {
        override_client_id
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(str::to_string)
            .or_else(|| env_non_empty("OKOU_NODE_CLIENT_ID"))
            .or_else(|| default_client_id_for_issuer(issuer).map(str::to_string))
    }

    pub fn clear_credentials(&mut self) {
        self.host_id = None;
        self.host_credential = None;
    }
}

pub fn config_path() -> io::Result<PathBuf> {
    resolve_config_path(false)
}

pub fn migrate_config_path() -> io::Result<PathBuf> {
    resolve_config_path(true)
}

fn resolve_config_path(migrate: bool) -> io::Result<PathBuf> {
    use rustix::fs::{CWD, RenameFlags, renameat_with};
    use rustix::io::Errno;

    if let Some(override_path) = env_non_empty("OKOU_NODE_CONFIG") {
        return Ok(PathBuf::from(override_path));
    }
    let dir = match env_non_empty("XDG_CONFIG_HOME") {
        Some(xdg) => PathBuf::from(xdg),
        None => home_dir()?.join(".config"),
    }
    .join("okou");
    let current = dir.join("node.json");
    // Persisted enrollments can outlive the binary that wrote them. Retire
    // this migration only once supported upgrades cannot start with the old file alone.
    let previous = dir.join("gateway.json");
    if current.try_exists()? || !previous.try_exists()? {
        return Ok(current);
    }
    if !migrate {
        return Ok(previous);
    }
    let Some((file, _)) = open_private_config(&previous)? else {
        return Ok(current);
    };
    // The old updater waits for gateway.json.run while holding the lifecycle
    // lock. Keep that runtime path until the next independent start.
    let locks = [
        open_optional(&previous.with_added_extension("lifecycle.lock"))?,
        open_optional(&previous.with_added_extension("run.lock"))?,
    ];
    for lock in locks.iter().flatten() {
        match lock.try_lock_shared() {
            Ok(()) => (),
            Err(TryLockError::WouldBlock) => return Ok(previous),
            Err(TryLockError::Error(err)) => return Err(err),
        }
    }
    file.set_permissions(fs::Permissions::from_mode(0o600))?;
    // A concurrent login may have already published a new enrollment.
    match renameat_with(CWD, &previous, CWD, &current, RenameFlags::NOREPLACE) {
        Ok(()) | Err(Errno::EXIST) => Ok(current),
        Err(Errno::NOENT) if current.try_exists()? => Ok(current),
        Err(err) => Err(err.into()),
    }
}

fn open_optional(path: &Path) -> io::Result<Option<File>> {
    match File::options()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
    {
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
        result => result.map(Some),
    }
}

pub(crate) fn open_private_config(path: &Path) -> io::Result<Option<(File, NodeConfig)>> {
    let Some(file) = open_optional(path)? else {
        return Ok(None);
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != nix::unistd::getuid().as_raw() || meta.nlink() != 1 {
        return Err(io::Error::other(
            "Expected a private, user-owned configuration file without links",
        ));
    }
    let config = serde_json::from_reader(&file)
        .map_err(|_| io::Error::other("Invalid Node configuration. Check the JSON file."))?;
    Ok(Some((file, config)))
}

pub fn config_dir() -> io::Result<PathBuf> {
    let path = config_path()?;
    path.parent()
        .map(Path::to_path_buf)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Config path has no parent"))
}

#[cfg(target_os = "macos")]
const TARGET_OPEN_FILES: libc::rlim_t = 10_240;
#[cfg(not(target_os = "macos"))]
const TARGET_OPEN_FILES: libc::rlim_t = 65_536;

/// Raise this process's `RLIMIT_NOFILE` soft limit up to `min(rlim_max, cap)`
/// (`OPEN_MAX` = 10,240 on macOS, 65,536 on other Unix platforms) so concurrent
/// pipe streams and subprocesses do not exhaust a low default soft descriptor limit.
pub fn raise_open_file_limit() -> Option<libc::rlim_t> {
    let mut rl = libc::rlimit {
        rlim_cur: 0,
        rlim_max: 0,
    };
    // SAFETY: `rl` is a valid writable `libc::rlimit`.
    if unsafe { libc::getrlimit(libc::RLIMIT_NOFILE, &mut rl) } != 0 {
        return None;
    }
    let target = rl.rlim_max.min(TARGET_OPEN_FILES);
    if rl.rlim_cur >= target {
        return Some(rl.rlim_cur);
    }
    rl.rlim_cur = target;
    // SAFETY: `rl` is a valid initialized `libc::rlimit` with `rlim_cur <= rlim_max`.
    if unsafe { libc::setrlimit(libc::RLIMIT_NOFILE, &rl) } != 0 {
        return None;
    }
    Some(rl.rlim_cur)
}

pub fn home_dir() -> io::Result<PathBuf> {
    if let Some(home) = env_non_empty("HOME") {
        return Ok(PathBuf::from(home));
    }
    Err(io::Error::new(
        io::ErrorKind::NotFound,
        "HOME environment variable is not set",
    ))
}

pub fn default_host_name() -> String {
    let mut buf = [0u8; 256];
    // SAFETY: gethostname writes at most buf.len() bytes into buf.
    let rc = unsafe { libc::gethostname(buf.as_mut_ptr().cast::<libc::c_char>(), buf.len()) };
    if rc == 0 {
        let len = buf.iter().position(|&b| b == 0).unwrap_or(buf.len());
        if let Some(slice) = buf.get(..len)
            && let Ok(name) = std::str::from_utf8(slice)
        {
            let trimmed = name.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    "okou-node".to_string()
}

pub fn os_version_string() -> String {
    let arch = std::env::consts::ARCH;
    #[cfg(target_os = "linux")]
    {
        let kernel = uname_release().unwrap_or_else(|| "unknown".to_string());
        if let Some(distro) = linux_pretty_name() {
            return truncate_os_version(format!("Linux {kernel} ({distro}, {arch})"));
        }
        truncate_os_version(format!("Linux {kernel} ({arch})"))
    }
    #[cfg(target_os = "macos")]
    {
        let version = macos_product_version()
            .or_else(uname_release)
            .unwrap_or_else(|| "unknown".to_string());
        truncate_os_version(format!("macOS {version} ({arch})"))
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    {
        truncate_os_version(format!("{} ({arch})", std::env::consts::OS))
    }
}

fn truncate_os_version(value: String) -> String {
    if value.len() <= 128 {
        return value;
    }
    value.chars().take(128).collect()
}

fn uname_release() -> Option<String> {
    // SAFETY: utsname is a plain C struct initialized by libc::uname.
    let mut info: libc::utsname = unsafe { std::mem::zeroed() };
    // SAFETY: passing a valid mutable pointer to libc::uname.
    if unsafe { libc::uname(&mut info) } != 0 {
        return None;
    }
    let bytes: Vec<u8> = info
        .release
        .iter()
        .take_while(|&&c| c != 0)
        .map(|&c| c as u8)
        .collect();
    String::from_utf8(bytes)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

#[cfg(target_os = "linux")]
fn linux_pretty_name() -> Option<String> {
    let content = fs::read_to_string("/etc/os-release").ok()?;
    for line in content.lines() {
        if let Some(rest) = line.strip_prefix("PRETTY_NAME=") {
            let trimmed = rest.trim().trim_matches('"').trim_matches('\'');
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

#[cfg(target_os = "macos")]
fn macos_product_version() -> Option<String> {
    let output = std::process::Command::new("/usr/bin/sw_vers")
        .arg("-productVersion")
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    String::from_utf8(output.stdout)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn env_non_empty(name: &str) -> Option<String> {
    std::env::var(name)
        .ok()
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_round_trips_with_private_permissions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("okou").join("node.json");
        let original = NodeConfig {
            api_url: "https://api.example.test".to_string(),
            installation_id: Uuid::new_v4().to_string(),
            host_id: Some(Uuid::new_v4().to_string()),
            host_name: Some("dev-linux".to_string()),
            host_credential: Some("okou_gw_secret_credential".to_string()),
        };
        original.save(&path).unwrap();

        let loaded = NodeConfig::load_or_default(&path).unwrap();
        assert_eq!(loaded, original);

        let mode = fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        let dir_mode = fs::metadata(path.parent().unwrap())
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
    }

    #[test]
    fn rejects_plaintext_non_loopback_urls() {
        assert!(validate_https_or_loopback("https://api.okou.ai", "API").is_ok());
        assert!(validate_https_or_loopback("http://127.0.0.1:3000", "API").is_ok());
        assert!(validate_https_or_loopback("http://api.okou.ai", "API").is_err());

        assert!(validate_wss_or_loopback("wss://pipe.okou.site/v1/pipes/x").is_ok());
        assert!(validate_wss_or_loopback("ws://127.0.0.1:9999/v1/pipes/x").is_ok());
        let insecure_remote = format!("{}://pipe.okou.site/v1/pipes/x", "ws");
        assert!(validate_wss_or_loopback(&insecure_remote).is_err());
    }

    #[test]
    fn os_version_is_non_empty_and_bounded() {
        let value = os_version_string();
        assert!(!value.is_empty());
        assert!(value.len() <= 128);
    }
}
