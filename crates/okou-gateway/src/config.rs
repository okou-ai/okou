use std::fs;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

pub const DEFAULT_API_URL: &str = "https://api.okou.ai";
pub const DEFAULT_APP_URL: &str = "https://app.okou.ai";
pub const GATEWAY_VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GatewayConfig {
    pub api_url: String,
    pub app_url: String,
    pub installation_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
}

impl Default for GatewayConfig {
    fn default() -> Self {
        Self {
            api_url: env_non_empty("OKOU_API_URL").unwrap_or_else(|| DEFAULT_API_URL.to_string()),
            app_url: env_non_empty("OKOU_APP_URL").unwrap_or_else(|| DEFAULT_APP_URL.to_string()),
            installation_id: Uuid::new_v4().to_string(),
            host_name: None,
            token: None,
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
            app_url: "https://app.example.test".to_string(),
            installation_id: Uuid::new_v4().to_string(),
            host_name: Some("dev-linux".to_string()),
            token: Some("vm0_host_secret".to_string()),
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
