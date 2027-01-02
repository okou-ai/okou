//! Prepare the official Grok CLI for direct use in the current Run.

use std::collections::HashMap;
use std::path::Path;

use api_contracts::generated::constants::model_provider_env::placeholders::GROK_ACCESS_TOKEN;
use guest_contracts::runtime_paths::{
    PrivateFileReplacementTarget, replace_private_atomic_ephemeral,
};
use serde_json::json;

use crate::error::AgentError;
use crate::paths::GROK_RUNTIME_SUBDIR;

const ISSUER: &str = "https://auth.x.ai";
const CLIENT_ID: &str = concat!("okou-", env!("GROK_VERSION"));

pub(crate) fn prepare(
    user_env: &mut HashMap<String, String>,
    runtime_dir: &Path,
) -> Result<(), AgentError> {
    let Some(model) = user_env.remove("OKOU_GROK_MODEL") else {
        return Ok(());
    };
    if user_env.remove("OKOU_GROK_VERSION").as_deref() != Some(env!("GROK_VERSION")) {
        return Err(AgentError::Execution(
            "Incompatible Grok CLI version".into(),
        ));
    }

    // Even "grok models" requires a local login. The CLI updates this file
    // with profile data, so isolate it together with its model and settings caches.
    let home = runtime_dir.join(GROK_RUNTIME_SUBDIR);
    let login = json!({
        (format!("{ISSUER}::{CLIENT_ID}")): {
            "key": GROK_ACCESS_TOKEN,
            "auth_mode": "oidc",
            "user_id": "",
            "create_time": "1970-01-01T00:00:00Z",
            "oidc_issuer": ISSUER,
            "oidc_client_id": CLIENT_ID,
            "expires_at": "2099-01-01T00:00:00Z"
        }
    });
    replace_private_atomic_ephemeral(
        home.join("auth.json"),
        serde_json::to_vec(&login)?,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )?;
    user_env.insert("GROK_HOME".into(), home.to_string_lossy().into_owned());
    user_env.insert("GROK_OIDC_ISSUER".into(), ISSUER.into());
    user_env.insert("GROK_OIDC_CLIENT_ID".into(), CLIENT_ID.into());
    // A default alone lets Grok silently select a different available model.
    user_env.insert(
        "GROK_CONFIG".into(),
        json!({"models": {"default": model, "allowed_models": [model]}}).to_string(),
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn inputs() -> HashMap<String, String> {
        HashMap::from([
            ("OKOU_GROK_MODEL".into(), "grok-4.7".into()),
            ("OKOU_GROK_VERSION".into(), env!("GROK_VERSION").into()),
        ])
    }

    #[test]
    fn ordinary_cli_variables_do_not_activate_managed_login() {
        let runtime = tempfile::tempdir().unwrap();
        let mut env = HashMap::from([("GROK_HOME".into(), "custom".into())]);
        prepare(&mut env, runtime.path()).unwrap();
        assert_eq!(env["GROK_HOME"], "custom");
        assert!(!runtime.path().join("grok").exists());
    }

    #[test]
    fn mismatched_image_fails_before_writing_login() {
        let runtime = tempfile::tempdir().unwrap();
        let mut env = inputs();
        env.insert("OKOU_GROK_VERSION".into(), "incompatible".into());
        assert!(prepare(&mut env, runtime.path()).is_err());
        assert!(!runtime.path().join("grok").exists());
    }

    #[test]
    fn replaces_stale_login_without_following_links() {
        let runtime = tempfile::tempdir().unwrap();
        let stale = runtime.path().join("old-auth");
        fs::write(&stale, "previous account").unwrap();
        let home = runtime.path().join("grok");
        fs::create_dir(&home).unwrap();
        let auth = home.join("auth.json");
        std::os::unix::fs::symlink(&stale, &auth).unwrap();
        let mut env = inputs();
        prepare(&mut env, runtime.path()).unwrap();
        assert_eq!(fs::read_to_string(stale).unwrap(), "previous account");
        let login: serde_json::Value = serde_json::from_slice(&fs::read(auth).unwrap()).unwrap();
        let session = &login[format!(
            "{}::{}",
            env["GROK_OIDC_ISSUER"], env["GROK_OIDC_CLIENT_ID"]
        )];
        assert_eq!(session["key"], GROK_ACCESS_TOKEN);
        assert!(session.get("refresh_token").is_none());
    }

    #[test]
    fn refuses_a_redirected_home() {
        let runtime = tempfile::tempdir().unwrap();
        let other = tempfile::tempdir().unwrap();
        std::os::unix::fs::symlink(other.path(), runtime.path().join("grok")).unwrap();
        assert!(prepare(&mut inputs(), runtime.path()).is_err());
        assert!(!other.path().join("auth.json").exists());
    }
}
