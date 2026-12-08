use std::fs;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

pub const DEFAULT_API_URL: &str = "https://api.okou.ai";
pub const PROD_OAUTH_ISSUER: &str = "https://clerk.okou.ai";
pub const PROD_OAUTH_CLIENT_ID: &str = "FisY1lP8QRoJRT2H";
pub const DEV_OAUTH_ISSUER: &str = "https://informed-calf-6.clerk.accounts.dev";
pub const DEV_OAUTH_CLIENT_ID: &str = "RiFwZMIOtSyQVaC7";
pub const GATEWAY_OAUTH_SCOPE: &str =
    "openid profile offline_access user:org:read okou:gateway:host";
pub const GATEWAY_VERSION: &str = env!("CARGO_PKG_VERSION");

pub fn default_client_id_for_issuer(issuer: &str) -> Option<&'static str> {
    match issuer.trim_end_matches('/') {
        PROD_OAUTH_ISSUER => Some(PROD_OAUTH_CLIENT_ID),
        DEV_OAUTH_ISSUER => Some(DEV_OAUTH_CLIENT_ID),
        _ => None,
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GatewayConfig {
    pub api_url: String,
    pub installation_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub refresh_token: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expires_at: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub oauth_issuer: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub oauth_token_endpoint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub oauth_client_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub oauth_resource: Option<String>,
}

impl Default for GatewayConfig {
    fn default() -> Self {
        Self {
            api_url: env_non_empty("OKOU_API_URL").unwrap_or_else(|| DEFAULT_API_URL.to_string()),
            installation_id: Uuid::new_v4().to_string(),
            host_name: None,
            token: None,
            refresh_token: None,
            expires_at: None,
            oauth_issuer: None,
            oauth_token_endpoint: None,
            oauth_client_id: None,
            oauth_resource: None,
        }
    }
}

impl GatewayConfig {
    pub fn load_or_default(path: &Path) -> io::Result<Self> {
        match fs::read_to_string(path) {
            Ok(raw) => serde_json::from_str(&raw).map_err(|err| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("Invalid gateway config at {}: {err}", path.display()),
                )
            }),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(Self::default()),
            Err(err) => Err(err),
        }
    }

    pub fn save(&self, path: &Path) -> io::Result<()> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
            let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
        }
        let encoded = serde_json::to_vec_pretty(self).map_err(|err| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Failed to serialize gateway config: {err}"),
            )
        })?;
        let tmp_name = format!(
            ".{}.{}.tmp",
            path.file_name()
                .and_then(|name| name.to_str())
                .unwrap_or("gateway.json"),
            Uuid::new_v4()
        );
        let tmp_path = path.with_file_name(tmp_name);
        fs::write(&tmp_path, encoded)?;
        fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600))?;
        fs::rename(&tmp_path, path)?;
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

    pub fn resolved_token(&self) -> Option<String> {
        env_non_empty("OKOU_GATEWAY_TOKEN").or_else(|| {
            self.token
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
            .or_else(|| env_non_empty("OKOU_GATEWAY_CLIENT_ID"))
            .or_else(|| {
                self.oauth_client_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|v| !v.is_empty())
                    .map(str::to_string)
            })
            .or_else(|| default_client_id_for_issuer(issuer).map(str::to_string))
    }

    pub fn clear_credentials(&mut self) {
        self.token = None;
        self.refresh_token = None;
        self.expires_at = None;
        self.oauth_issuer = None;
        self.oauth_token_endpoint = None;
        self.oauth_client_id = None;
        self.oauth_resource = None;
    }
}

pub fn config_path() -> io::Result<PathBuf> {
    if let Some(override_path) = env_non_empty("OKOU_GATEWAY_CONFIG") {
        return Ok(PathBuf::from(override_path));
    }
    if let Some(xdg) = env_non_empty("XDG_CONFIG_HOME") {
        return Ok(PathBuf::from(xdg).join("okou").join("gateway.json"));
    }
    Ok(home_dir()?
        .join(".config")
        .join("okou")
        .join("gateway.json"))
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
    "okou-gateway".to_string()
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
        let path = dir.path().join("okou").join("gateway.json");
        let original = GatewayConfig {
            api_url: "https://api.example.test".to_string(),
            installation_id: Uuid::new_v4().to_string(),
            host_name: Some("dev-linux".to_string()),
            token: Some("eyJ.access.token".to_string()),
            refresh_token: Some("rt_secret".to_string()),
            expires_at: Some(1_800_000_000),
            oauth_issuer: Some(PROD_OAUTH_ISSUER.to_string()),
            oauth_token_endpoint: Some("https://clerk.okou.ai/oauth/token".to_string()),
            oauth_client_id: Some(PROD_OAUTH_CLIENT_ID.to_string()),
            oauth_resource: Some("https://api.okou.ai/mcp".to_string()),
        };
        original.save(&path).unwrap();

        let loaded = GatewayConfig::load_or_default(&path).unwrap();
        assert_eq!(loaded, original);

        let mode = fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
    }

    #[test]
    fn os_version_is_non_empty_and_bounded() {
        let value = os_version_string();
        assert!(!value.is_empty());
        assert!(value.len() <= 128);
    }
}
