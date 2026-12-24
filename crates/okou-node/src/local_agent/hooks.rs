//! Detection, idempotent installation, and clean uninstallation of global
//! hooks for Claude Code, Codex CLI, and Antigravity (`agy`).
//! Never writes into project repositories.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use serde_json::{Map, Value, json};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::time::timeout;

use super::{HOOK_TIMEOUT_SECS, Harness, HookInstallStatus, HooksHealth};

const OKOU_HOOK_MARKER: &str = "okou-node hook-relay";
const ANTIGRAVITY_BUNDLE_KEY: &str = "okou-local-agent";

const CLAUDE_EVENTS: &[&str] = &[
    "SessionStart",
    "UserPromptSubmit",
    "PreToolUse",
    "PostToolUse",
    "PostToolUseFailure",
    "PostToolBatch",
    "PermissionRequest",
    "SubagentStart",
    "SubagentStop",
    "Stop",
    "StopFailure",
    "SessionEnd",
];

const CODEX_EVENTS: &[(&str, u64)] = &[
    ("SessionStart", 15),
    ("UserPromptSubmit", 15),
    ("PreToolUse", 15),
    ("PermissionRequest", HOOK_TIMEOUT_SECS),
    ("PostToolUse", 15),
    ("SubagentStart", 15),
    ("SubagentStop", 15),
    ("Stop", 15),
    ("Interrupt", 3),
];

const ANTIGRAVITY_EVENTS: &[&str] = &[
    "SessionStart",
    "PreInvocation",
    "PostInvocation",
    "PreToolUse",
    "PostToolUse",
    "Stop",
];

#[derive(Debug, Clone)]
pub struct HookReport {
    pub health: HooksHealth,
    pub notes: Vec<(Harness, String)>,
}

pub fn inspect_hooks(home: &Path) -> HooksHealth {
    let exe = resolve_relay_binary();
    HooksHealth {
        claude: inspect_claude(home, &exe),
        codex: inspect_codex(home, &exe),
        antigravity: inspect_antigravity(home, &exe),
    }
}

pub async fn install_hooks(home: &Path) -> io::Result<HookReport> {
    let exe = resolve_relay_binary();
    let mut notes = Vec::new();

    if cli_installed("claude", &home.join(".claude")) {
        install_claude(home, &exe)?;
        notes.push((
            Harness::Claude,
            "Hooks installed in ~/.claude/settings.json".into(),
        ));
    }

    if cli_installed("codex", &home.join(".codex")) {
        install_codex(home, &exe)?;
        if trust_codex_hooks().await {
            notes.push((
                Harness::Codex,
                "Hooks installed and trusted in ~/.codex/hooks.json".into(),
            ));
        } else {
            notes.push((
                Harness::Codex,
                "Hooks installed in ~/.codex/hooks.json (approve once on next codex start if prompted)".into(),
            ));
        }
    }

    if cli_installed("agy", &home.join(".gemini/antigravity-cli"))
        || home.join(".gemini/config").exists()
    {
        install_antigravity(home, &exe)?;
        notes.push((
            Harness::Antigravity,
            "Hooks installed in ~/.gemini/config/hooks.json".into(),
        ));
    }

    Ok(HookReport {
        health: inspect_hooks(home),
        notes,
    })
}

pub fn uninstall_hooks(home: &Path) -> io::Result<HooksHealth> {
    let _ = uninstall_claude(home);
    let _ = uninstall_codex(home);
    let _ = uninstall_antigravity(home);
    Ok(inspect_hooks(home))
}

fn resolve_relay_binary() -> String {
    if let Ok(path) = std::env::current_exe()
        && let Some(s) = path.to_str()
    {
        return s.to_string();
    }
    "okou-node".to_string()
}

fn cli_installed(bin: &str, config_dir: &Path) -> bool {
    if config_dir.exists() {
        return true;
    }
    which_exists(bin)
}

fn which_exists(bin: &str) -> bool {
    let Some(paths) = std::env::var_os("PATH") else {
        return false;
    };
    for dir in std::env::split_paths(&paths) {
        let candidate = dir.join(bin);
        if candidate.is_file() {
            return true;
        }
    }
    false
}

fn relay_command(exe: &str, harness: Harness, event: Option<&str>) -> String {
    let quoted = shell_quote(exe);
    match event {
        Some(ev) => format!(
            "{quoted} hook-relay --harness {} --event {ev}",
            harness.as_str()
        ),
        None => format!("{quoted} hook-relay --harness {}", harness.as_str()),
    }
}

fn shell_quote(raw: &str) -> String {
    if raw
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'.' | b'-' | b'_'))
    {
        raw.to_string()
    } else {
        format!("'{}'", raw.replace('\'', "'\\''"))
    }
}

fn is_okou_hook_command(cmd: &str) -> bool {
    cmd.contains(OKOU_HOOK_MARKER) || cmd.contains("hook-relay --harness")
}

// ---------------- Claude Code ----------------

fn claude_settings_path(home: &Path) -> PathBuf {
    home.join(".claude").join("settings.json")
}

fn inspect_claude(home: &Path, exe: &str) -> HookInstallStatus {
    if !cli_installed("claude", &home.join(".claude")) {
        return HookInstallStatus::CliNotFound;
    }
    let expected = relay_command(exe, Harness::Claude, None);
    let Ok(doc) = read_json_object(&claude_settings_path(home)) else {
        return HookInstallStatus::Missing;
    };
    let Some(hooks) = doc.get("hooks").and_then(Value::as_object) else {
        return HookInstallStatus::Missing;
    };
    let mut found_any = false;
    for &event in CLAUDE_EVENTS {
        let Some(entries) = hooks.get(event).and_then(Value::as_array) else {
            return if found_any {
                HookInstallStatus::Outdated
            } else {
                HookInstallStatus::Missing
            };
        };
        let matching = entries.iter().find_map(|entry| {
            entry
                .get("hooks")
                .and_then(Value::as_array)?
                .iter()
                .filter_map(|h| h.get("command").and_then(Value::as_str))
                .find(|cmd| is_okou_hook_command(cmd))
        });
        match matching {
            Some(cmd) if cmd == expected => found_any = true,
            Some(_) => return HookInstallStatus::Outdated,
            None => {
                return if found_any {
                    HookInstallStatus::Outdated
                } else {
                    HookInstallStatus::Missing
                };
            }
        }
    }
    HookInstallStatus::Ready
}

pub fn install_claude(home: &Path, exe: &str) -> io::Result<()> {
    let path = claude_settings_path(home);
    let mut root = read_json_object(&path).unwrap_or_default();
    let hooks = root
        .entry("hooks")
        .or_insert_with(|| Value::Object(Map::new()))
        .as_object_mut()
        .ok_or_else(|| io::Error::other("~/.claude/settings.json hooks is not an object"))?;

    let cmd = relay_command(exe, Harness::Claude, None);
    for &event in CLAUDE_EVENTS {
        let timeout_s = if event == "PermissionRequest" {
            HOOK_TIMEOUT_SECS
        } else {
            15
        };
        let async_flag = event != "PermissionRequest";
        let okou_entry = if async_flag {
            json!({
                "matcher": "*",
                "hooks": [{ "type": "command", "command": cmd, "async": true, "timeout": timeout_s }]
            })
        } else {
            json!({
                "matcher": "*",
                "hooks": [{ "type": "command", "command": cmd, "timeout": timeout_s }]
            })
        };
        upsert_matcher_entry(hooks, event, okou_entry);
    }
    write_json_atomic(&path, &Value::Object(root))
}

fn uninstall_claude(home: &Path) -> io::Result<()> {
    let path = claude_settings_path(home);
    let Ok(mut root) = read_json_object(&path) else {
        return Ok(());
    };
    if let Some(hooks) = root.get_mut("hooks").and_then(Value::as_object_mut) {
        remove_okou_matcher_entries(hooks);
    }
    write_json_atomic(&path, &Value::Object(root))
}

// ---------------- Codex CLI ----------------

fn codex_hooks_path(home: &Path) -> PathBuf {
    home.join(".codex").join("hooks.json")
}

fn inspect_codex(home: &Path, exe: &str) -> HookInstallStatus {
    if !cli_installed("codex", &home.join(".codex")) {
        return HookInstallStatus::CliNotFound;
    }
    let expected = relay_command(exe, Harness::Codex, None);
    let Ok(doc) = read_json_object(&codex_hooks_path(home)) else {
        return HookInstallStatus::Missing;
    };
    let Some(hooks) = doc.get("hooks").and_then(Value::as_object) else {
        return HookInstallStatus::Missing;
    };
    let mut found_any = false;
    for &(event, _) in CODEX_EVENTS {
        let Some(entries) = hooks.get(event).and_then(Value::as_array) else {
            return if found_any {
                HookInstallStatus::Outdated
            } else {
                HookInstallStatus::Missing
            };
        };
        let matching = entries.iter().find_map(|entry| {
            entry
                .get("hooks")
                .and_then(Value::as_array)?
                .iter()
                .filter_map(|h| h.get("command").and_then(Value::as_str))
                .find(|cmd| is_okou_hook_command(cmd))
        });
        match matching {
            Some(cmd) if cmd == expected => found_any = true,
            Some(_) => return HookInstallStatus::Outdated,
            None => {
                return if found_any {
                    HookInstallStatus::Outdated
                } else {
                    HookInstallStatus::Missing
                };
            }
        }
    }
    HookInstallStatus::Ready
}

pub fn install_codex(home: &Path, exe: &str) -> io::Result<()> {
    let path = codex_hooks_path(home);
    let mut root = read_json_object(&path).unwrap_or_default();
    let hooks = root
        .entry("hooks")
        .or_insert_with(|| Value::Object(Map::new()))
        .as_object_mut()
        .ok_or_else(|| io::Error::other("~/.codex/hooks.json hooks is not an object"))?;

    let cmd = relay_command(exe, Harness::Codex, None);
    for &(event, timeout_s) in CODEX_EVENTS {
        let okou_entry = json!({
            "matcher": "*",
            "hooks": [{
                "type": "command",
                "command": cmd,
                "timeout": timeout_s,
                "statusMessage": "Reporting status to Okou"
            }]
        });
        upsert_matcher_entry(hooks, event, okou_entry);
    }
    // Codex rejects unknown top-level keys; write only { hooks }.
    let mut clean = Map::new();
    clean.insert("hooks".into(), Value::Object(hooks.clone()));
    write_json_atomic(&path, &Value::Object(clean))
}

fn uninstall_codex(home: &Path) -> io::Result<()> {
    let path = codex_hooks_path(home);
    let Ok(mut root) = read_json_object(&path) else {
        return Ok(());
    };
    if let Some(hooks) = root.get_mut("hooks").and_then(Value::as_object_mut) {
        remove_okou_matcher_entries(hooks);
    }
    write_json_atomic(&path, &Value::Object(root))
}

/// Best-effort short-lived `codex app-server` handshake to trust only Okou's managed hooks.
async fn trust_codex_hooks() -> bool {
    if !which_exists("codex") {
        return false;
    }
    let Ok(mut child) = Command::new("codex")
        .args(["app-server", "--listen", "stdio://"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
    else {
        return false;
    };
    let (Some(mut stdin), Some(stdout)) = (child.stdin.take(), child.stdout.take()) else {
        return false;
    };
    let mut reader = BufReader::new(stdout);
    let init = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": { "clientInfo": { "name": "okou-node", "version": crate::config::NODE_VERSION } }
    });
    if stdin
        .write_all(format!("{init}\n").as_bytes())
        .await
        .is_err()
    {
        return false;
    }
    let _ = read_rpc_response(&mut reader, 1).await;

    let list = json!({ "jsonrpc": "2.0", "id": 2, "method": "hooks/list", "params": {} });
    if stdin
        .write_all(format!("{list}\n").as_bytes())
        .await
        .is_err()
    {
        return false;
    }
    let Some(resp) = read_rpc_response(&mut reader, 2).await else {
        return false;
    };
    let mut trusted_any = false;
    let items = resp
        .get("result")
        .and_then(|r| r.get("hooks").or(Some(r)))
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut rpc_id = 3_u64;
    for item in items {
        let cmd = item.get("command").and_then(Value::as_str).unwrap_or("");
        if !is_okou_hook_command(cmd) {
            continue;
        }
        if let Some(hash) = item.get("hash").and_then(Value::as_str) {
            let trust = json!({
                "jsonrpc": "2.0",
                "id": rpc_id,
                "method": "hooks/trust",
                "params": { "hash": hash }
            });
            if stdin
                .write_all(format!("{trust}\n").as_bytes())
                .await
                .is_ok()
                && read_rpc_response(&mut reader, rpc_id).await.is_some()
            {
                trusted_any = true;
            }
            rpc_id += 1;
        }
    }
    drop(stdin);
    let _ = child.kill().await;
    trusted_any
}

async fn read_rpc_response(
    reader: &mut BufReader<tokio::process::ChildStdout>,
    id: u64,
) -> Option<Value> {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(4);
    let mut line = String::new();
    while tokio::time::Instant::now() < deadline {
        line.clear();
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        let Ok(Ok(n)) = timeout(remaining, reader.read_line(&mut line)).await else {
            return None;
        };
        if n == 0 {
            return None;
        }
        if let Ok(val) = serde_json::from_str::<Value>(line.trim())
            && val.get("id").and_then(Value::as_u64) == Some(id)
        {
            return Some(val);
        }
    }
    None
}

// ---------------- Antigravity (`agy`) ----------------

fn agy_hooks_path(home: &Path) -> PathBuf {
    home.join(".gemini").join("config").join("hooks.json")
}

fn agy_settings_path(home: &Path) -> PathBuf {
    home.join(".gemini")
        .join("antigravity-cli")
        .join("settings.json")
}

fn agy_event_is_grouped(event: &str) -> bool {
    matches!(event, "PreToolUse" | "PostToolUse")
}

fn inspect_antigravity(home: &Path, exe: &str) -> HookInstallStatus {
    if !cli_installed("agy", &home.join(".gemini/antigravity-cli"))
        && !home.join(".gemini/config").exists()
    {
        return HookInstallStatus::CliNotFound;
    }
    let Ok(doc) = read_json_object(&agy_hooks_path(home)) else {
        return HookInstallStatus::Missing;
    };
    let Some(bundle) = doc.get(ANTIGRAVITY_BUNDLE_KEY).and_then(Value::as_object) else {
        return HookInstallStatus::Missing;
    };
    for &event in ANTIGRAVITY_EVENTS {
        let expected = relay_command(exe, Harness::Antigravity, Some(event));
        let found = bundle
            .get(event)
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(|first| {
                if agy_event_is_grouped(event) {
                    first
                        .get("hooks")
                        .and_then(Value::as_array)
                        .and_then(|hs| hs.first())
                } else {
                    Some(first)
                }
            })
            .and_then(|h| h.get("command"))
            .and_then(Value::as_str);
        if found != Some(expected.as_str()) {
            return HookInstallStatus::Outdated;
        }
    }
    HookInstallStatus::Ready
}

pub fn install_antigravity(home: &Path, exe: &str) -> io::Result<()> {
    let path = agy_hooks_path(home);
    let mut root = read_json_object(&path).unwrap_or_default();
    let mut bundle = Map::new();
    bundle.insert("enabled".into(), Value::Bool(true));
    for &event in ANTIGRAVITY_EVENTS {
        let cmd = relay_command(exe, Harness::Antigravity, Some(event));
        // Antigravity requires grouped `{ matcher, hooks }` entries for tool
        // events and flat handler arrays for lifecycle events; wrapping
        // lifecycle events in `{ hooks: [...] }` causes agy to reject the whole
        // hooks.json file.
        let entry = if agy_event_is_grouped(event) {
            json!([{ "matcher": ".*", "hooks": [{ "type": "command", "command": cmd, "timeout": 10 }] }])
        } else {
            json!([{ "type": "command", "command": cmd, "timeout": 10 }])
        };
        bundle.insert(event.into(), entry);
    }
    root.insert(ANTIGRAVITY_BUNDLE_KEY.into(), Value::Object(bundle));
    write_json_atomic(&path, &Value::Object(root))?;

    // Only attach statusLine when unset or already owned by Okou.
    let settings_path = agy_settings_path(home);
    let mut settings = read_json_object(&settings_path).unwrap_or_default();
    let existing_cmd = settings
        .get("statusLine")
        .and_then(|s| s.get("command"))
        .and_then(Value::as_str);
    if existing_cmd.is_none() || existing_cmd.is_some_and(is_okou_hook_command) {
        let cmd = relay_command(exe, Harness::Antigravity, Some("StatusLine"));
        settings.insert(
            "statusLine".into(),
            json!({ "type": "command", "command": cmd }),
        );
        write_json_atomic(&settings_path, &Value::Object(settings))?;
    }
    Ok(())
}

fn uninstall_antigravity(home: &Path) -> io::Result<()> {
    let path = agy_hooks_path(home);
    if let Ok(mut root) = read_json_object(&path) {
        root.remove(ANTIGRAVITY_BUNDLE_KEY);
        write_json_atomic(&path, &Value::Object(root))?;
    }
    let settings_path = agy_settings_path(home);
    if let Ok(mut settings) = read_json_object(&settings_path)
        && settings
            .get("statusLine")
            .and_then(|s| s.get("command"))
            .and_then(Value::as_str)
            .is_some_and(is_okou_hook_command)
    {
        settings.remove("statusLine");
        write_json_atomic(&settings_path, &Value::Object(settings))?;
    }
    Ok(())
}

// ---------------- JSON helpers ----------------

fn upsert_matcher_entry(hooks: &mut Map<String, Value>, event: &str, okou_entry: Value) {
    let arr = hooks
        .entry(event)
        .or_insert_with(|| Value::Array(Vec::new()))
        .as_array_mut();
    let Some(arr) = arr else {
        hooks.insert(event.into(), Value::Array(vec![okou_entry]));
        return;
    };
    arr.retain(|entry| !entry_has_okou_hook(entry));
    arr.push(okou_entry);
}

fn remove_okou_matcher_entries(hooks: &mut Map<String, Value>) {
    let keys: Vec<String> = hooks.keys().cloned().collect();
    for key in keys {
        if let Some(arr) = hooks.get_mut(&key).and_then(Value::as_array_mut) {
            arr.retain(|entry| !entry_has_okou_hook(entry));
            if arr.is_empty() {
                hooks.remove(&key);
            }
        }
    }
}

fn entry_has_okou_hook(entry: &Value) -> bool {
    entry
        .get("hooks")
        .and_then(Value::as_array)
        .is_some_and(|hs| {
            hs.iter()
                .filter_map(|h| h.get("command").and_then(Value::as_str))
                .any(is_okou_hook_command)
        })
}

fn read_json_object(path: &Path) -> io::Result<Map<String, Value>> {
    let raw = fs::read_to_string(path)?;
    let val: Value =
        serde_json::from_str(&raw).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    match val {
        Value::Object(map) => Ok(map),
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "JSON root is not an object",
        )),
    }
}

fn write_json_atomic(path: &Path, value: &Value) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_added_extension("okou.tmp");
    let body = serde_json::to_string_pretty(value).map_err(|e| io::Error::other(e.to_string()))?;
    fs::write(&tmp, format!("{body}\n"))?;
    fs::rename(&tmp, path)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn install_and_uninstall_preserve_existing_user_hooks() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path();

        // Seed existing user Claude hook.
        let claude_path = claude_settings_path(home);
        fs::create_dir_all(claude_path.parent().unwrap()).unwrap();
        fs::write(
            &claude_path,
            r#"{"theme":"dark","hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"my-linter"}]}]}}"#,
        )
        .unwrap();

        // Seed existing Codex and Antigravity dirs so inspection detects them.
        fs::create_dir_all(home.join(".codex")).unwrap();
        fs::create_dir_all(home.join(".gemini/antigravity-cli")).unwrap();

        let exe = "/usr/local/bin/okou-node";
        install_claude(home, exe).unwrap();
        install_codex(home, exe).unwrap();
        install_antigravity(home, exe).unwrap();

        assert_eq!(inspect_claude(home, exe), HookInstallStatus::Ready);
        assert_eq!(inspect_codex(home, exe), HookInstallStatus::Ready);
        assert_eq!(inspect_antigravity(home, exe), HookInstallStatus::Ready);

        // Antigravity lifecycle events must be flat handler arrays, while tool
        // events stay grouped under `{ matcher, hooks }`.
        let agy_doc = read_json_object(&agy_hooks_path(home)).unwrap();
        let agy_bundle = agy_doc[ANTIGRAVITY_BUNDLE_KEY].as_object().unwrap();
        for event in ["SessionStart", "PreInvocation", "PostInvocation", "Stop"] {
            let first = &agy_bundle[event].as_array().unwrap()[0];
            assert_eq!(first["type"], "command");
            assert!(first["command"].as_str().is_some());
            assert!(first.get("hooks").is_none());
        }
        for event in ["PreToolUse", "PostToolUse"] {
            let first = &agy_bundle[event].as_array().unwrap()[0];
            assert_eq!(first["matcher"], ".*");
            assert!(first["hooks"][0]["command"].as_str().is_some());
        }

        // User's custom Claude hook and theme must survive.
        let claude_doc = read_json_object(&claude_path).unwrap();
        assert_eq!(claude_doc["theme"], "dark");
        let pre = claude_doc["hooks"]["PreToolUse"].as_array().unwrap();
        assert_eq!(pre.len(), 2);

        uninstall_hooks(home).unwrap();
        let claude_after = read_json_object(&claude_path).unwrap();
        let pre_after = claude_after["hooks"]["PreToolUse"].as_array().unwrap();
        assert_eq!(pre_after.len(), 1);
        assert_eq!(pre_after[0]["hooks"][0]["command"], "my-linter");
        assert_eq!(inspect_claude(home, exe), HookInstallStatus::Missing);
        assert_eq!(inspect_codex(home, exe), HookInstallStatus::Missing);
        assert_eq!(inspect_antigravity(home, exe), HookInstallStatus::Missing);
    }

    #[test]
    fn legacy_grouped_antigravity_lifecycle_hooks_report_outdated() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path();
        fs::create_dir_all(home.join(".gemini/antigravity-cli")).unwrap();
        let exe = "/usr/local/bin/okou-node";
        let path = agy_hooks_path(home);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut bundle = Map::new();
        bundle.insert("enabled".into(), Value::Bool(true));
        for &event in ANTIGRAVITY_EVENTS {
            let cmd = relay_command(exe, Harness::Antigravity, Some(event));
            let entry = if agy_event_is_grouped(event) {
                json!([{ "matcher": ".*", "hooks": [{ "type": "command", "command": cmd, "timeout": 10 }] }])
            } else {
                json!([{ "hooks": [{ "type": "command", "command": cmd, "timeout": 10 }] }])
            };
            bundle.insert(event.into(), entry);
        }
        let mut root = Map::new();
        root.insert(ANTIGRAVITY_BUNDLE_KEY.into(), Value::Object(bundle));
        write_json_atomic(&path, &Value::Object(root)).unwrap();

        assert_eq!(inspect_antigravity(home, exe), HookInstallStatus::Outdated);

        install_antigravity(home, exe).unwrap();
        assert_eq!(inspect_antigravity(home, exe), HookInstallStatus::Ready);
    }
}
