//! Prepare the bundled `agy` CLI's settings and synthetic login file.
//!
//! The native CLI checks its local login file before sending HTTP. The Guest
//! writes its placeholder fields, and the trusted firewall supplies a real
//! Google access token on admitted upstream requests.

use std::os::unix::fs::PermissionsExt;
use std::path::Path;

use api_contracts::generated::constants::model_provider_env::placeholders::ANTIGRAVITY_ACCESS_TOKEN;
use guest_contracts::runtime_paths::{PrivateFileReplacementTarget, replace_private_atomic};
use serde_json::{Map, Value, json};

use crate::error::AgentError;
use crate::paths::{ANTIGRAVITY_CREDENTIAL_FILE, antigravity_config_dir};

/// Legacy API field kept during the rollout to older Guests.
pub(super) const CREDENTIAL_ENV: &str = "OKOU_ANTIGRAVITY_OAUTH_TOKEN";

const SETTINGS_FILE: &str = "settings.json";

const CONFIG_DIR_MODE: u32 = 0o700;

/// Create (or validate) the `agy` config directory as a private `0700` real
/// directory, refusing to follow a symlink planted by a reused sandbox.
fn prepare_config_dir(config_dir: &Path) -> Result<(), AgentError> {
    let metadata = match std::fs::symlink_metadata(config_dir) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            std::fs::create_dir_all(config_dir)?;
            std::fs::symlink_metadata(config_dir)?
        }
        Err(error) => return Err(error.into()),
    };
    if metadata.file_type().is_symlink() {
        return Err(AgentError::Execution(format!(
            "refusing to write antigravity credential through symlinked directory {}",
            config_dir.display()
        )));
    }
    if !metadata.is_dir() {
        return Err(AgentError::Execution(format!(
            "antigravity config path is not a directory: {}",
            config_dir.display()
        )));
    }
    std::fs::set_permissions(config_dir, std::fs::Permissions::from_mode(CONFIG_DIR_MODE))?;
    Ok(())
}

/// Install the native login document before `agy` starts, replacing any stale file.
pub(super) fn write_placeholder_credential(home_dir: &str) -> Result<(), AgentError> {
    let token = Map::from_iter([
        ("access_token".into(), json!(ANTIGRAVITY_ACCESS_TOKEN)),
        (
            "refresh_token".into(),
            json!("okou-antigravity-local-refresh-placeholder"),
        ),
        ("token_type".into(), json!("Bearer")),
        ("expiry".into(), json!("2099-01-01T00:00:00Z")),
    ]);
    let mut credential = token.clone();
    credential.insert("token".into(), Value::Object(token));
    credential.insert("auth_method".into(), json!("consumer"));

    let token_path = antigravity_config_dir(home_dir).join(ANTIGRAVITY_CREDENTIAL_FILE);
    let bytes = serde_json::to_vec(&credential)?;
    replace_private_atomic(
        &token_path,
        &bytes,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )
    .map_err(|error| {
        AgentError::Execution(format!(
            "failed to install antigravity credential at {}: {error}",
            token_path.display()
        ))
    })
}

/// Write `settings.json` inside `~/.gemini/antigravity-cli` atomically before
/// launching `agy acp` (which does not accept a `--settings` CLI flag).
pub(super) fn write_settings(home_dir: &str, settings: &Value) -> Result<(), AgentError> {
    let config_dir = antigravity_config_dir(home_dir);
    prepare_config_dir(&config_dir)?;
    let settings_path = config_dir.join(SETTINGS_FILE);
    let bytes = serde_json::to_vec(settings)?;
    replace_private_atomic(
        &settings_path,
        &bytes,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )
    .map_err(|error| {
        AgentError::Execution(format!(
            "failed to write antigravity settings at {}: {error}",
            settings_path.display()
        ))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn token_path(home: &Path) -> std::path::PathBuf {
        home.join(".gemini/antigravity-cli/antigravity-oauth-token")
    }

    #[test]
    fn writes_native_placeholder_with_private_modes() {
        let home = tempfile::tempdir().unwrap();
        write_placeholder_credential(home.path().to_str().unwrap()).unwrap();

        let path = token_path(home.path());
        let written = std::fs::read_to_string(&path).unwrap();
        let value: Value = serde_json::from_str(&written).unwrap();
        assert_eq!(
            value,
            json!({
                "access_token": ANTIGRAVITY_ACCESS_TOKEN,
                "refresh_token": "okou-antigravity-local-refresh-placeholder",
                "token_type": "Bearer",
                "expiry": "2099-01-01T00:00:00Z",
                "token": {
                    "access_token": ANTIGRAVITY_ACCESS_TOKEN,
                    "refresh_token": "okou-antigravity-local-refresh-placeholder",
                    "token_type": "Bearer",
                    "expiry": "2099-01-01T00:00:00Z",
                },
                "auth_method": "consumer",
            })
        );
        let mode = std::fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600, "credential file must be private");
        let dir_mode = std::fs::metadata(path.parent().unwrap())
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
    }

    #[test]
    fn replaces_stale_credential() {
        let home = tempfile::tempdir().unwrap();
        let path = token_path(home.path());
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(&path, r#"{"access_token":"stale-access"}"#).unwrap();
        write_placeholder_credential(home.path().to_str().unwrap()).unwrap();

        let written = std::fs::read_to_string(&path).unwrap();
        let value: Value = serde_json::from_str(&written).unwrap();
        assert_eq!(value["access_token"], ANTIGRAVITY_ACCESS_TOKEN);
    }

    #[test]
    fn refuses_symlinked_config_directory() {
        let home = tempfile::tempdir().unwrap();
        let gemini = home.path().join(".gemini");
        std::fs::create_dir_all(&gemini).unwrap();
        let real_elsewhere = home.path().join("elsewhere");
        std::fs::create_dir_all(&real_elsewhere).unwrap();
        std::os::unix::fs::symlink(&real_elsewhere, gemini.join("antigravity-cli")).unwrap();

        let error = write_placeholder_credential(home.path().to_str().unwrap())
            .expect_err("symlinked config dir must be refused");
        assert!(error.to_string().contains("symlink"));
        assert!(std::fs::read_dir(&real_elsewhere).unwrap().next().is_none());
    }
}
