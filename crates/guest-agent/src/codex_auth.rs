//! Reconcile Codex `auth.json` in Okou's canonical Codex home before launching the CLI.
//!
//! The guest-agent owns the complete local Codex auth state because sandboxes
//! can be reused across runs. Each run must therefore write the desired auth
//! mode or remove stale auth from a previous run before Codex starts.
//!
//! Codex (`openai/codex`) decides between API-key mode and ChatGPT mode at
//! load time from `auth.json` contents. By writing an `auth.json` with
//! `auth_mode: "chatgpt"`, `OPENAI_API_KEY: null`, and a `tokens` object
//! whose access JWT has a far-future `exp` claim, we put the codex CLI into
//! ChatGPT mode without ever holding real OAuth credentials inside the
//! sandbox. Newer Codex versions compare the local account ID with workspace
//! discovery, so the selected workspace ID is copied into auth.json. The
//! bearer and refresh tokens remain placeholders. The mitm firewall injects
//! the real access token on ChatGPT API egress. Real OAuth refresh belongs to
//! the API lifecycle (`refreshAccessTokenForSource$` in
//! `turbo/apps/api/src/signals/services/agent-webhook-firewall-auth.service.ts`).
//! Guest refresh is blocked by `REFRESH_TOKEN_NOOP_URL` and the firewall's
//! deny policy for `auth.openai.com`.
//!
//! Codex `decode_jwt_payload` (`codex-rs/login/src/token_data.rs:117-128`)
//! base64url-decodes only the payload segment; the header and signature
//! segments must be non-empty but are not validated. So a syntactically
//! valid 3-segment JWT with a `https://api.openai.com/auth` claim
//! namespace and a far-future `exp` is sufficient for codex's local
//! parser.
//!
//! See issue #11877 and parent Epic #11872 for full context.

use std::path::Path;

#[cfg(test)]
use api_contracts::generated::constants::model_provider_env::placeholders::CHATGPT_ACCOUNT_ID as PLACEHOLDER_CHATGPT_ACCOUNT_ID;
use api_contracts::generated::constants::model_provider_env::placeholders::{
    CHATGPT_ACCESS_TOKEN as PLACEHOLDER_CHATGPT_ACCESS_TOKEN,
    CHATGPT_REFRESH_TOKEN as PLACEHOLDER_CHATGPT_REFRESH_TOKEN,
};
use base64::Engine;
use chrono::{DateTime, Utc};
use guest_contracts::runtime_paths::{self, PrivateFileReplacementTarget};
use serde_json::{Value, json};

use crate::error::AgentError;

// ---------------------------------------------------------------------------
// Placeholder constants
//
// The shared model-provider contract supplies the access and refresh markers.
// Pi uses the access marker directly and native Codex wraps it in a JWT.
// ---------------------------------------------------------------------------

/// Placeholder ChatGPT plan type. Must be a non-`free` plan name; codex
/// rejects `free`. The real plan type is enforced server-side at provider
/// creation; this string only needs to satisfy codex's local parser.
pub(crate) const PLACEHOLDER_PLAN_TYPE: &str = "plus";

/// 2200-01-01 UTC. A fixed far-future expiry keeps the synthetic Bearer
/// value stable across runs and keeps Codex's proactive refresh inactive.
const ACCESS_PLACEHOLDER_EXPIRY_TIMESTAMP: i64 = 7_258_118_400;
const ID_PLACEHOLDER_EXPIRY_OFFSET_SECS: i64 = 100 * 365 * 24 * 3600;

/// Localhost no-op URL for `CODEX_REFRESH_TOKEN_URL_OVERRIDE`. Defense
/// in depth: if codex tries to refresh despite the far-future `exp`,
/// the request hits a closed port and fails fast instead of escaping
/// to `auth.openai.com`. The firewall additionally denies that
/// hostname from inside the sandbox (Epic #11872 risk-mitigation row).
pub(crate) const REFRESH_TOKEN_NOOP_URL: &str = "http://127.0.0.1:1/blocked";
const CODEX_HOME_MODE: u32 = 0o700;
#[cfg(test)]
const AUTH_JSON_MODE: u32 = 0o600;

pub(crate) enum DesiredCodexAuth<'a> {
    ChatGpt {
        now: DateTime<Utc>,
        account_id: &'a str,
    },
    ApiKey {
        api_key: &'a str,
    },
    None,
}

// ---------------------------------------------------------------------------
// JWT builder
//
// Header is `{"alg":"HS256","typ":"JWT"}` (NOT `alg:none` — the latter
// is a known antipattern that strict JWT libraries reject by default).
// Signature segment is a fixed non-empty literal; codex doesn't validate
// signatures locally, so no real HMAC computation is needed.
// ---------------------------------------------------------------------------

fn make_placeholder_jwt(payload: &Value, signature: &str) -> Result<String, AgentError> {
    let header = json!({"alg": "HS256", "typ": "JWT"});
    let engine = base64::engine::general_purpose::URL_SAFE_NO_PAD;
    let header_b64 = engine.encode(serde_json::to_string(&header)?.as_bytes());
    let payload_b64 = engine.encode(serde_json::to_string(payload)?.as_bytes());
    Ok(format!("{header_b64}.{payload_b64}.{signature}"))
}

// ---------------------------------------------------------------------------
// Claim builders
// ---------------------------------------------------------------------------

/// id_token claims include `chatgpt_account_id`, `chatgpt_plan_type`,
/// `chatgpt_user_id`, and `chatgpt_account_is_fedramp` — parsed by
/// codex's `IdTokenInfo` struct (`codex-rs/login/src/token_data.rs:28-42`).
fn build_id_token_claims(now: DateTime<Utc>, account_id: &str) -> Value {
    let exp = now.timestamp() + ID_PLACEHOLDER_EXPIRY_OFFSET_SECS;
    json!({
        "https://api.openai.com/auth": {
            "chatgpt_account_id": account_id,
            "chatgpt_plan_type": PLACEHOLDER_PLAN_TYPE,
            "chatgpt_user_id": "placeholder",
            "chatgpt_account_is_fedramp": false,
        },
        "iat": now.timestamp(),
        "exp": exp,
    })
}

/// Build placeholder `id_token` claims for isolated subscription-usage probes.
///
/// Unlike ordinary Run sessions, the probe intentionally omits
/// `chatgpt_plan_type` so Codex can never infer or echo a synthetic plan from
/// the placeholder JWT when upstream omits or clears `plan_type`.
fn build_usage_probe_id_token_claims(now: DateTime<Utc>, account_id: Option<&str>) -> Value {
    let exp = now.timestamp() + ID_PLACEHOLDER_EXPIRY_OFFSET_SECS;
    let mut auth_claims = serde_json::Map::new();
    if let Some(account_id) = account_id {
        auth_claims.insert(
            "chatgpt_account_id".to_string(),
            Value::String(account_id.to_string()),
        );
    }
    auth_claims.insert(
        "chatgpt_user_id".to_string(),
        Value::String("placeholder".to_string()),
    );
    auth_claims.insert("chatgpt_account_is_fedramp".to_string(), Value::Bool(false));
    json!({
        "https://api.openai.com/auth": Value::Object(auth_claims),
        "iat": now.timestamp(),
        "exp": exp,
    })
}

// ---------------------------------------------------------------------------
// auth.json builder
//
// Three independent ChatGPT-mode signals (defense in depth against
// future codex refactors):
//   1. `auth_mode: "chatgpt"` (explicit; wins first in `resolved_mode()`)
//   2. `OPENAI_API_KEY: null` (defends against the unconditional fallback
//      being gated on `tokens.is_some()` in some future codex version)
//   3. `tokens` populated with valid placeholder JWTs
// ---------------------------------------------------------------------------

fn build_chatgpt_auth_json(now: DateTime<Utc>, account_id: &str) -> Result<Value, AgentError> {
    build_chatgpt_auth_json_with_claims(
        now,
        Some(account_id),
        &build_id_token_claims(now, account_id),
    )
}

fn build_chatgpt_usage_probe_auth_json(
    now: DateTime<Utc>,
    account_id: Option<&str>,
) -> Result<Value, AgentError> {
    build_chatgpt_auth_json_with_claims(
        now,
        account_id,
        &build_usage_probe_id_token_claims(now, account_id),
    )
}

fn build_chatgpt_auth_json_with_claims(
    now: DateTime<Utc>,
    account_id: Option<&str>,
    id_token_claims: &Value,
) -> Result<Value, AgentError> {
    // Codex sends the access JWT on the wire and obtains its selected
    // workspace from tokens.account_id and the matching ID token.
    let access_jwt = make_placeholder_jwt(
        &json!({ "exp": ACCESS_PLACEHOLDER_EXPIRY_TIMESTAMP }),
        PLACEHOLDER_CHATGPT_ACCESS_TOKEN,
    )?;
    let id_jwt = make_placeholder_jwt(id_token_claims, "OkouModelProviderCodexOauthIdToken")?;

    let mut tokens = serde_json::Map::new();
    tokens.insert("id_token".to_string(), Value::String(id_jwt));
    tokens.insert("access_token".to_string(), Value::String(access_jwt));
    // Non-empty placeholder per #12077 — an empty refresh_token caused
    // Codex to exit at boot before any HTTP egress. It only satisfies
    // local auth/bootstrap; guest refresh is blocked, and the API
    // refreshes real credentials (see the module documentation).
    tokens.insert(
        "refresh_token".to_string(),
        Value::String(PLACEHOLDER_CHATGPT_REFRESH_TOKEN.to_string()),
    );
    if let Some(account_id) = account_id {
        tokens.insert(
            "account_id".to_string(),
            Value::String(account_id.to_string()),
        );
    }

    Ok(json!({
        "auth_mode": "chatgpt",
        "OPENAI_API_KEY": Value::Null,
        "tokens": Value::Object(tokens),
        "last_refresh": now.to_rfc3339(),
    }))
}

fn build_api_key_auth_json(api_key: &str) -> Value {
    json!({
        "auth_mode": "apikey",
        "OPENAI_API_KEY": api_key,
    })
}

fn prepare_codex_home(codex_home: &Path) -> Result<(), AgentError> {
    use std::os::unix::fs::PermissionsExt;

    let metadata = match std::fs::symlink_metadata(codex_home) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            std::fs::create_dir_all(codex_home)?;
            std::fs::symlink_metadata(codex_home)?
        }
        Err(error) => return Err(error.into()),
    };
    if metadata.file_type().is_symlink() {
        return Err(AgentError::Execution(format!(
            "refusing to write codex auth through symlinked directory {}",
            codex_home.display()
        )));
    }
    if !metadata.is_dir() {
        return Err(AgentError::Execution(format!(
            "codex auth path is not a directory: {}",
            codex_home.display()
        )));
    }

    std::fs::set_permissions(codex_home, std::fs::Permissions::from_mode(CODEX_HOME_MODE))?;

    Ok(())
}

fn remove_auth_json(codex_home: &Path) -> Result<(), AgentError> {
    let auth_path = codex_home.join("auth.json");
    let metadata = match std::fs::symlink_metadata(&auth_path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(error.into()),
    };

    if metadata.is_dir() {
        return Err(AgentError::Execution(format!(
            "codex auth path is a directory: {}",
            auth_path.display()
        )));
    }

    std::fs::remove_file(&auth_path)?;
    Ok(())
}

fn write_auth_json_atomic(codex_home: &Path, serialized: &str) -> Result<(), AgentError> {
    let auth_path = codex_home.join("auth.json");
    runtime_paths::replace_private_atomic(
        auth_path,
        serialized,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Setup function
//
// Inputs are explicit so file-state transitions remain testable without
// touching env or the real clock. `cli::codex_setup` derives the desired auth
// state from the captured runtime config.
// ---------------------------------------------------------------------------

pub(crate) fn reconcile_codex_auth_state(
    codex_home: &Path,
    desired: DesiredCodexAuth<'_>,
) -> Result<(), AgentError> {
    prepare_codex_home(codex_home)?;

    match desired {
        DesiredCodexAuth::ChatGpt { now, account_id } => {
            let auth_json = build_chatgpt_auth_json(now, account_id)?;
            let serialized = serde_json::to_string(&auth_json)?;
            write_auth_json_atomic(codex_home, &serialized)
        }
        DesiredCodexAuth::ApiKey { api_key } => {
            let auth_json = build_api_key_auth_json(api_key);
            let serialized = serde_json::to_string(&auth_json)?;
            write_auth_json_atomic(codex_home, &serialized)
        }
        DesiredCodexAuth::None => remove_auth_json(codex_home),
    }
}

/// Write isolated placeholder ChatGPT auth for a standalone subscription-usage
/// probe, omitting any synthetic `chatgpt_plan_type` claim.
pub(crate) fn reconcile_codex_usage_probe_auth(
    codex_home: &Path,
    now: DateTime<Utc>,
    account_id: Option<&str>,
) -> Result<(), AgentError> {
    prepare_codex_home(codex_home)?;
    let auth_json = build_chatgpt_usage_probe_auth_json(now, account_id)?;
    let serialized = serde_json::to_string(&auth_json)?;
    write_auth_json_atomic(codex_home, &serialized)
}

#[cfg(test)]
mod tests;
