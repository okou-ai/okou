//! Integration tests against the single auth reconciliation entry point.
//! Read the resulting auth file to verify the synthetic JWTs and the
//! selected workspace that Codex consumes.
use super::*;

use std::os::unix::fs::{PermissionsExt, symlink};

use chrono::TimeZone;
use tempfile::TempDir;

fn fixed_now() -> DateTime<Utc> {
    // 2026-01-01T00:00:00Z — well after assistant knowledge cutoff
    // so any "exp must be > now" check is unambiguous.
    Utc.with_ymd_and_hms(2026, 1, 1, 0, 0, 0).unwrap()
}

fn decode_segment(segment: &str) -> Value {
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(segment)
        .expect("JWT segment must be base64url");
    serde_json::from_slice(&bytes).expect("JWT segment must be JSON")
}

fn reconcile_chatgpt_auth(
    codex_home: &std::path::Path,
    now: DateTime<Utc>,
) -> Result<(), AgentError> {
    reconcile_codex_auth_state(
        codex_home,
        DesiredCodexAuth::ChatGpt {
            now,
            account_id: PLACEHOLDER_CHATGPT_ACCOUNT_ID,
        },
    )
}

/// Reconcile ChatGPT auth against a temp dir and return the
/// parsed `auth.json` plus the path it was written to.
fn run_setup_and_parse(tmp: &TempDir, now: DateTime<Utc>) -> (Value, std::path::PathBuf) {
    let codex_home = tmp.path().join(".codex");
    reconcile_chatgpt_auth(&codex_home, now).unwrap();
    let auth_path = codex_home.join("auth.json");
    let body = std::fs::read_to_string(&auth_path).unwrap();
    let parsed: Value = serde_json::from_str(&body).unwrap();
    (parsed, auth_path)
}

fn read_auth_json(tmp: &TempDir) -> Value {
    let auth_path = tmp.path().join(".codex").join("auth.json");
    let body = std::fs::read_to_string(auth_path).unwrap();
    serde_json::from_str(&body).unwrap()
}

/// Asserts the three independent ChatGPT-mode signals, the placeholder
/// account ID, both JWT shapes with far-future expiry, the ID token
/// claims used by Codex, and the synthetic refresh token.
#[test]
fn reconcile_chatgpt_auth_writes_well_formed_chatgpt_auth_json() {
    let tmp = TempDir::new().unwrap();
    let now = fixed_now();
    let (auth, auth_path) = run_setup_and_parse(&tmp, now);

    // File created with mode 0o600 (mask off file-type bits).
    let mode = std::fs::metadata(&auth_path).unwrap().permissions().mode();
    assert_eq!(
        mode & 0o7777,
        0o600,
        "auth.json must be mode 0o600 (got {mode:o})"
    );

    // Three independent ChatGPT-mode signals.
    assert_eq!(auth["auth_mode"], "chatgpt");
    assert_eq!(auth["OPENAI_API_KEY"], Value::Null);
    assert!(auth["tokens"].is_object(), "tokens must be populated");

    // tokens.account_id and refresh_token shape.
    assert_eq!(auth["tokens"]["account_id"], PLACEHOLDER_CHATGPT_ACCOUNT_ID);
    // Non-empty placeholder (#12077): empty refresh_token caused codex
    // CLI to exit 1 at boot before reaching firewall egress.
    assert_eq!(
        auth["tokens"]["refresh_token"],
        PLACEHOLDER_CHATGPT_REFRESH_TOKEN
    );
    assert!(
        !PLACEHOLDER_CHATGPT_REFRESH_TOKEN.is_empty(),
        "refresh_token must not be empty",
    );

    // last_refresh is RFC3339-parseable.
    let last_refresh = auth["last_refresh"].as_str().unwrap();
    DateTime::parse_from_rfc3339(last_refresh).expect("last_refresh must be RFC3339");

    // Both JWTs have three non-empty segments and a far-future expiry.
    let fifty_years_secs = 50 * 365 * 24 * 3600;
    for token_field in ["access_token", "id_token"] {
        let jwt = auth["tokens"][token_field]
            .as_str()
            .unwrap_or_else(|| panic!("{token_field} must be a string"));
        let segments: Vec<&str> = jwt.split('.').collect();
        assert_eq!(segments.len(), 3, "{token_field} must be a 3-segment JWT");
        for (i, seg) in segments.iter().enumerate() {
            assert!(
                !seg.is_empty(),
                "{token_field} segment {i} must be non-empty"
            );
        }

        let header = decode_segment(segments[0]);
        assert_eq!(
            header["alg"], "HS256",
            "{token_field} header must use HS256"
        );
        assert_eq!(header["typ"], "JWT");

        let claims = decode_segment(segments[1]);
        let exp = claims["exp"].as_i64().expect("exp must be i64");
        assert!(
            exp > now.timestamp() + fifty_years_secs,
            "{token_field} exp must be at least 50 years in future"
        );
    }

    let id_jwt = auth["tokens"]["id_token"].as_str().unwrap();
    let id_claims = decode_segment(id_jwt.split('.').nth(1).unwrap());
    let id_ns = &id_claims["https://api.openai.com/auth"];
    assert_eq!(id_claims["iat"], now.timestamp());
    assert_eq!(id_ns["chatgpt_account_id"], PLACEHOLDER_CHATGPT_ACCOUNT_ID);
    assert_eq!(id_ns["chatgpt_plan_type"], "plus");
    assert!(
        id_ns["chatgpt_user_id"].is_string(),
        "id_token must include chatgpt_user_id"
    );
    assert_eq!(id_ns["chatgpt_account_is_fedramp"], false);
}

/// The serialized `auth.json` must never contain real OpenAI /
/// Anthropic / Google bearer-token shapes — guards against a future
/// refactor accidentally embedding live credentials in the
/// fabricated bootstrap file.
#[test]
fn reconcile_chatgpt_auth_writes_no_real_token_shapes() {
    let tmp = TempDir::new().unwrap();
    let (_, auth_path) = run_setup_and_parse(&tmp, fixed_now());
    let serialized = std::fs::read_to_string(&auth_path).unwrap();
    for needle in ["sk-proj-", "sk-ant-", "Bearer ya29.", "eyJhbGciOiJSUzI1NiI"] {
        assert!(
            !serialized.contains(needle),
            "fabricated auth.json must not contain real-token shape {needle:?}: {serialized}"
        );
    }
}

#[test]
fn reconcile_chatgpt_auth_keeps_the_bearer_stable_across_workspaces_and_runs() {
    let tmp = TempDir::new().unwrap();
    let (previous_auth, _) = run_setup_and_parse(&tmp, fixed_now());
    let account_id = "ws_selected_workspace";
    let codex_home = tmp.path().join(".codex");
    reconcile_codex_auth_state(
        &codex_home,
        DesiredCodexAuth::ChatGpt {
            now: fixed_now() + chrono::Duration::hours(1),
            account_id,
        },
    )
    .unwrap();

    let auth = read_auth_json(&tmp);
    assert_eq!(auth["tokens"]["account_id"], account_id);
    assert_eq!(
        auth["tokens"]["refresh_token"],
        PLACEHOLDER_CHATGPT_REFRESH_TOKEN,
    );
    let access_token = auth["tokens"]["access_token"].as_str().unwrap();
    assert_eq!(
        Some(access_token),
        previous_auth["tokens"]["access_token"].as_str()
    );
    assert_eq!(
        access_token.split('.').nth(2),
        Some(PLACEHOLDER_CHATGPT_ACCESS_TOKEN),
    );
    let claims = decode_segment(access_token.split('.').nth(1).unwrap());
    assert_eq!(
        claims,
        json!({ "exp": ACCESS_PLACEHOLDER_EXPIRY_TIMESTAMP })
    );

    let id_token = auth["tokens"]["id_token"].as_str().unwrap();
    let claims = decode_segment(id_token.split('.').nth(1).unwrap());
    assert_eq!(
        claims["https://api.openai.com/auth"]["chatgpt_account_id"],
        account_id,
    );
    assert_eq!(
        id_token.split('.').nth(2),
        Some("OkouModelProviderCodexOauthIdToken")
    );
}

#[test]
fn reconcile_chatgpt_auth_overwrites_existing_auth_json() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::create_dir_all(&codex_home).unwrap();
    let auth_path = codex_home.join("auth.json");
    std::fs::write(&auth_path, b"STALE_CONTENT_FROM_PRIOR_RUN").unwrap();

    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();

    let body = std::fs::read_to_string(&auth_path).unwrap();
    assert!(
        !body.contains("STALE_CONTENT_FROM_PRIOR_RUN"),
        "stale content must be replaced: {body}"
    );
    // And the new content must parse as our auth.json shape.
    serde_json::from_str::<Value>(&body).unwrap();
}

#[test]
fn reconcile_codex_auth_state_writes_api_key_auth_json() {
    let tmp = TempDir::new().unwrap();

    reconcile_codex_auth_state(
        &tmp.path().join(".codex"),
        DesiredCodexAuth::ApiKey {
            api_key: "sk-test-local",
        },
    )
    .unwrap();

    let auth = read_auth_json(&tmp);
    assert_eq!(auth["auth_mode"], "apikey");
    assert_eq!(auth["OPENAI_API_KEY"], "sk-test-local");
    assert!(
        auth.get("tokens").is_none(),
        "API-key auth.json must not retain ChatGPT tokens: {auth}"
    );
}

#[test]
fn reconcile_codex_auth_state_api_key_overwrites_chatgpt_auth_json() {
    let tmp = TempDir::new().unwrap();
    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();

    reconcile_codex_auth_state(
        &tmp.path().join(".codex"),
        DesiredCodexAuth::ApiKey {
            api_key: "sk-test-next-run",
        },
    )
    .unwrap();

    let auth = read_auth_json(&tmp);
    assert_eq!(auth["auth_mode"], "apikey");
    assert_eq!(auth["OPENAI_API_KEY"], "sk-test-next-run");
    assert!(
        auth.get("tokens").is_none(),
        "API-key reconciliation must remove stale ChatGPT tokens: {auth}"
    );
}

#[test]
fn reconcile_codex_auth_state_no_auth_removes_existing_auth_json() {
    let tmp = TempDir::new().unwrap();
    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();
    let auth_path = tmp.path().join(".codex").join("auth.json");

    reconcile_codex_auth_state(&tmp.path().join(".codex"), DesiredCodexAuth::None).unwrap();

    let err = std::fs::symlink_metadata(&auth_path).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::NotFound);
}

#[test]
fn reconcile_codex_auth_state_no_auth_removes_auth_json_symlink_without_touching_target() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::create_dir_all(&codex_home).unwrap();
    let auth_path = codex_home.join("auth.json");
    let symlink_target = tmp.path().join("target-auth.json");
    std::fs::write(&symlink_target, b"TARGET_CONTENT_MUST_SURVIVE").unwrap();
    symlink(&symlink_target, &auth_path).unwrap();

    reconcile_codex_auth_state(&tmp.path().join(".codex"), DesiredCodexAuth::None).unwrap();

    assert_eq!(
        std::fs::read_to_string(&symlink_target).unwrap(),
        "TARGET_CONTENT_MUST_SURVIVE",
        "no-auth reconciliation must not touch the old symlink target"
    );
    let err = std::fs::symlink_metadata(&auth_path).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::NotFound);
}

#[test]
fn reconcile_codex_auth_state_no_auth_succeeds_when_auth_json_missing() {
    let tmp = TempDir::new().unwrap();

    reconcile_codex_auth_state(&tmp.path().join(".codex"), DesiredCodexAuth::None).unwrap();

    let codex_home = tmp.path().join(".codex");
    assert!(
        codex_home.is_dir(),
        "no-auth reconciliation should still normalize .codex"
    );
    let mode = std::fs::metadata(&codex_home).unwrap().permissions().mode();
    assert_eq!(mode & 0o7777, CODEX_HOME_MODE);
}

#[test]
fn reconcile_codex_auth_state_no_auth_rejects_auth_json_directory() {
    let tmp = TempDir::new().unwrap();
    let auth_path = tmp.path().join(".codex").join("auth.json");
    std::fs::create_dir_all(&auth_path).unwrap();

    let err =
        reconcile_codex_auth_state(&tmp.path().join(".codex"), DesiredCodexAuth::None).unwrap_err();

    assert!(
        err.to_string().contains("auth.json"),
        "unexpected error: {err}"
    );
    assert!(auth_path.is_dir(), "auth.json directory must be preserved");
}

#[test]
fn reconcile_chatgpt_auth_replaces_permissive_auth_json_with_private_file() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::create_dir_all(&codex_home).unwrap();
    let auth_path = codex_home.join("auth.json");
    std::fs::write(&auth_path, b"STALE_CONTENT_FROM_PRIOR_RUN").unwrap();
    std::fs::set_permissions(&auth_path, std::fs::Permissions::from_mode(0o644)).unwrap();

    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();

    let mode = std::fs::metadata(&auth_path).unwrap().permissions().mode();
    assert_eq!(
        mode & 0o7777,
        AUTH_JSON_MODE,
        "auth.json must be replaced with mode 0o600 (got {mode:o})"
    );

    let body = std::fs::read_to_string(&auth_path).unwrap();
    assert!(
        !body.contains("STALE_CONTENT_FROM_PRIOR_RUN"),
        "stale content must be replaced: {body}"
    );
    serde_json::from_str::<Value>(&body).unwrap();
}

#[test]
fn reconcile_chatgpt_auth_replaces_auth_json_symlink_without_truncating_target() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::create_dir_all(&codex_home).unwrap();
    let auth_path = codex_home.join("auth.json");
    let symlink_target = tmp.path().join("target-auth.json");
    std::fs::write(&symlink_target, b"TARGET_CONTENT_MUST_SURVIVE").unwrap();
    symlink(&symlink_target, &auth_path).unwrap();

    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();

    assert_eq!(
        std::fs::read_to_string(&symlink_target).unwrap(),
        "TARGET_CONTENT_MUST_SURVIVE",
        "atomic replacement must not truncate the old symlink target"
    );
    assert!(
        !std::fs::symlink_metadata(&auth_path)
            .unwrap()
            .file_type()
            .is_symlink(),
        "auth.json should be a regular replacement file, not the old symlink"
    );

    let mode = std::fs::metadata(&auth_path).unwrap().permissions().mode();
    assert_eq!(mode & 0o7777, AUTH_JSON_MODE);
    let body = std::fs::read_to_string(&auth_path).unwrap();
    serde_json::from_str::<Value>(&body).unwrap();
}

#[test]
fn reconcile_chatgpt_auth_normalizes_existing_codex_home_permissions() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::create_dir_all(&codex_home).unwrap();
    std::fs::set_permissions(&codex_home, std::fs::Permissions::from_mode(0o755)).unwrap();

    reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap();

    let mode = std::fs::metadata(&codex_home).unwrap().permissions().mode();
    assert_eq!(
        mode & 0o7777,
        CODEX_HOME_MODE,
        ".codex must be mode 0o700 (got {mode:o})"
    );
}

#[test]
fn reconcile_chatgpt_auth_rejects_symlinked_codex_home() {
    let tmp = TempDir::new().unwrap();
    let target = tmp.path().join("real-codex-home");
    std::fs::create_dir_all(&target).unwrap();
    symlink(&target, tmp.path().join(".codex")).unwrap();

    let err = reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap_err();
    assert!(
        err.to_string().contains("symlinked directory"),
        "unexpected error: {err}"
    );
}

#[test]
fn reconcile_chatgpt_auth_rejects_file_at_codex_home_path() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    std::fs::write(&codex_home, b"not a directory").unwrap();

    let err = reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap_err();
    assert!(
        err.to_string().contains(".codex"),
        "unexpected error: {err}"
    );
    assert_eq!(
        std::fs::read_to_string(&codex_home).unwrap(),
        "not a directory",
        "setup must not replace a non-directory .codex path"
    );
}

#[test]
fn reconcile_chatgpt_auth_preserves_auth_json_directory_on_error() {
    let tmp = TempDir::new().unwrap();
    let codex_home = tmp.path().join(".codex");
    let auth_path = codex_home.join("auth.json");
    std::fs::create_dir_all(&auth_path).unwrap();

    let err = reconcile_chatgpt_auth(&tmp.path().join(".codex"), fixed_now()).unwrap_err();
    assert!(
        err.to_string().contains("auth.json"),
        "unexpected error: {err}"
    );
    assert!(
        auth_path.is_dir(),
        "failed atomic replacement must preserve an existing auth.json directory"
    );

    let entries = std::fs::read_dir(&codex_home)
        .unwrap()
        .map(|entry| entry.unwrap().file_name())
        .collect::<Vec<_>>();
    assert_eq!(
        entries,
        vec![std::ffi::OsString::from("auth.json")],
        "failed atomic replacement must not leave temp files behind"
    );
}

#[test]
fn reconcile_codex_usage_probe_auth_omits_plan_claim_and_handles_optional_account_id() {
    let now = fixed_now();

    // Without an account_id: omit both tokens.account_id and JWT chatgpt_account_id / chatgpt_plan_type.
    let tmp_no_acct = TempDir::new().unwrap();
    let codex_home_no_acct = tmp_no_acct.path().join(".codex");
    reconcile_codex_usage_probe_auth(&codex_home_no_acct, now, None).unwrap();

    let auth_path = codex_home_no_acct.join("auth.json");
    let mode = std::fs::metadata(&auth_path).unwrap().permissions().mode();
    assert_eq!(mode & 0o7777, AUTH_JSON_MODE);

    let auth = read_auth_json(&tmp_no_acct);
    assert_eq!(auth["auth_mode"], "chatgpt");
    assert_eq!(auth["OPENAI_API_KEY"], Value::Null);
    assert_eq!(
        auth["tokens"]["refresh_token"],
        PLACEHOLDER_CHATGPT_REFRESH_TOKEN
    );
    assert!(
        auth["tokens"].get("account_id").is_none(),
        "probe auth without account_id must omit tokens.account_id: {auth}"
    );

    let id_jwt = auth["tokens"]["id_token"].as_str().unwrap();
    let id_claims = decode_segment(id_jwt.split('.').nth(1).unwrap());
    assert!(id_claims["exp"].as_i64().unwrap() > now.timestamp() + 50 * 365 * 24 * 3600);
    let openai_auth = id_claims["https://api.openai.com/auth"]
        .as_object()
        .unwrap();
    assert!(
        !openai_auth.contains_key("chatgpt_plan_type"),
        "probe auth must never embed a synthetic chatgpt_plan_type: {id_claims}"
    );
    assert!(
        !openai_auth.contains_key("chatgpt_account_id"),
        "probe auth without account_id must omit chatgpt_account_id: {id_claims}"
    );

    // With an explicit account_id: carry it in both tokens.account_id and JWT claim, still omitting plan.
    let tmp_with_acct = TempDir::new().unwrap();
    let codex_home_with_acct = tmp_with_acct.path().join(".codex");
    reconcile_codex_usage_probe_auth(&codex_home_with_acct, now, Some("acct_workspace_123"))
        .unwrap();

    let auth_with = read_auth_json(&tmp_with_acct);
    assert_eq!(auth_with["tokens"]["account_id"], "acct_workspace_123");
    let id_jwt_with = auth_with["tokens"]["id_token"].as_str().unwrap();
    let id_claims_with = decode_segment(id_jwt_with.split('.').nth(1).unwrap());
    let openai_auth_with = id_claims_with["https://api.openai.com/auth"]
        .as_object()
        .unwrap();
    assert_eq!(
        openai_auth_with.get("chatgpt_account_id"),
        Some(&Value::String("acct_workspace_123".to_string()))
    );
    assert!(
        !openai_auth_with.contains_key("chatgpt_plan_type"),
        "probe auth with account_id must still never embed chatgpt_plan_type: {id_claims_with}"
    );
}
