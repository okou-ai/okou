//! Prepare the bundled `agy` CLI's settings and synthetic login file.
//!
//! The native CLI checks its local login file before sending HTTP. The Guest
//! writes its placeholder fields, and the trusted firewall supplies a real
//! Google access token on admitted upstream requests.

use std::path::Path;

use api_contracts::generated::constants::model_provider_env::placeholders::ANTIGRAVITY_ACCESS_TOKEN;
use guest_contracts::runtime_paths::{PrivateFileReplacementTarget, replace_private_atomic};
use serde_json::{Map, Value, json};

use crate::error::AgentError;
use crate::paths::{ANTIGRAVITY_CREDENTIAL_FILE, antigravity_config_dir};

const SETTINGS_FILE: &str = "settings.json";

/// Install the files read by `agy acp` before launching it.
pub(super) fn write_launch_config(home_dir: &str, settings: &Value) -> Result<(), AgentError> {
    let config_dir = antigravity_config_dir(home_dir);
    write_config_file(&config_dir.join(SETTINGS_FILE), settings)?;
    write_config_file(
        &config_dir.join(ANTIGRAVITY_CREDENTIAL_FILE),
        &placeholder_credential(),
    )
}

fn placeholder_credential() -> Value {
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

    Value::Object(credential)
}

fn write_config_file(path: &Path, document: &Value) -> Result<(), AgentError> {
    let bytes = serde_json::to_vec(document)?;
    replace_private_atomic(
        path,
        &bytes,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )
    .map_err(|error| {
        AgentError::Execution(format!(
            "failed to write antigravity configuration at {}: {error}",
            path.display()
        ))
    })
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::PermissionsExt;

    use super::*;

    fn token_path(home: &Path) -> std::path::PathBuf {
        home.join(".gemini/antigravity-cli/antigravity-oauth-token")
    }

    #[test]
    fn writes_launch_config_with_private_modes() {
        let home = tempfile::tempdir().unwrap();
        let settings = json!({"toolPermission": "always-proceed"});
        write_launch_config(home.path().to_str().unwrap(), &settings).unwrap();

        let path = token_path(home.path());
        let settings_path = path.with_file_name("settings.json");
        let written_settings: Value =
            serde_json::from_slice(&std::fs::read(&settings_path).unwrap()).unwrap();
        assert_eq!(written_settings, settings);
        assert_eq!(
            std::fs::metadata(settings_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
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
        write_launch_config(home.path().to_str().unwrap(), &json!({})).unwrap();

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

        let error = write_launch_config(home.path().to_str().unwrap(), &json!({}))
            .expect_err("symlinked config dir must be refused");
        assert!(error.to_string().contains("symlink"));
        assert!(std::fs::read_dir(&real_elsewhere).unwrap().next().is_none());
    }
}
