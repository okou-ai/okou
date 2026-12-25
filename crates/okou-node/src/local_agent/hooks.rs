//! Detection, idempotent installation, and clean uninstallation of global
//! hooks for Claude Code, Codex CLI, and Antigravity (`agy`).
//! Never writes into project repositories.

use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Map, Value, json};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::time::timeout;

use super::{
    BLOCKING_HOLD_BUDGET_SECS, HOOK_TIMEOUT_SECS, Harness, HookInstallStatus, HooksHealth, Hub,
};

const OKOU_HOOK_MARKER: &str = "okou-node hook-relay";
const CODEX_RPC_TIMEOUT_SECS: u64 = 10;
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
    /// What the user has to resolve, when the status alone does not say.
    pub problems: Vec<(Harness, String)>,
}

/// Config locations, honoring the same overrides as the CLIs themselves.
struct HookPaths {
    claude: PathBuf,
    codex: PathBuf,
    gemini: PathBuf,
}

impl HookPaths {
    fn from_env(home: &Path) -> Self {
        let dir = |name: &str, default: &str| {
            std::env::var_os(name)
                .filter(|value| !value.is_empty())
                .map_or_else(|| home.join(default), PathBuf::from)
        };
        Self {
            claude: dir("CLAUDE_CONFIG_DIR", ".claude"),
            codex: dir("CODEX_HOME", ".codex"),
            gemini: home.join(".gemini"),
        }
    }

    fn claude_settings(&self) -> PathBuf {
        self.claude.join("settings.json")
    }

    fn codex_hooks(&self) -> PathBuf {
        self.codex.join("hooks.json")
    }

    fn agy_hooks(&self) -> PathBuf {
        self.gemini.join("config").join("hooks.json")
    }

    fn agy_settings(&self) -> PathBuf {
        self.gemini.join("antigravity-cli").join("settings.json")
    }

    fn agy_installed(&self) -> bool {
        cli_installed("agy", &self.gemini.join("antigravity-cli"))
            || self.gemini.join("config").exists()
    }
}

struct Inspection {
    status: HookInstallStatus,
    problem: Option<String>,
}

impl From<HookInstallStatus> for Inspection {
    fn from(status: HookInstallStatus) -> Self {
        Self {
            status,
            problem: None,
        }
    }
}

impl Inspection {
    /// The CLI cannot load hooks from a file it cannot parse either.
    fn unreadable(err: &io::Error) -> Self {
        Self {
            status: HookInstallStatus::Missing,
            problem: Some(err.to_string()),
        }
    }
}

pub async fn inspect_hooks(home: &Path) -> HookReport {
    report(&HookPaths::from_env(home), Vec::new(), false).await
}

/// Publish the current hook status in the background: it queries the Codex CLI,
/// which must not delay the node coming online or handling control messages.
pub fn refresh_health(hub: Arc<Hub>, home: PathBuf) {
    tokio::spawn(async move {
        hub.set_hooks_health(inspect_hooks(&home).await.health);
    });
}

/// Install hooks for every detected CLI. A config file that cannot be read or
/// parsed is reported and left untouched, without blocking the other CLIs.
pub async fn install_hooks(home: &Path) -> HookReport {
    let exe = resolve_relay_binary();
    let paths = HookPaths::from_env(home);
    let mut notes = Vec::new();
    let mut failures = Vec::new();
    let mut record = |harness, path: PathBuf, result: io::Result<()>| match result {
        Ok(()) => notes.push((harness, format!("Hooks installed in {}", path.display()))),
        Err(err) => failures.push((harness, err.to_string())),
    };

    if cli_installed("claude", &paths.claude) {
        record(
            Harness::Claude,
            paths.claude_settings(),
            install_claude(&paths, &exe),
        );
    }
    if cli_installed("codex", &paths.codex) {
        record(
            Harness::Codex,
            paths.codex_hooks(),
            install_codex(&paths, &exe),
        );
    }
    if paths.agy_installed() {
        record(
            Harness::Antigravity,
            paths.agy_hooks(),
            install_antigravity(&paths, &exe),
        );
    }

    let mut result = report(&paths, failures, true).await;
    result.notes = notes;
    result
}

/// Remove Okou's hooks from every config file that can be parsed.
pub async fn uninstall_hooks(home: &Path) -> HookReport {
    let paths = HookPaths::from_env(home);
    let failures = uninstall_all(&paths);
    report(&paths, failures, false).await
}

fn uninstall_all(paths: &HookPaths) -> Vec<(Harness, String)> {
    [
        (
            Harness::Claude,
            uninstall_matcher_hooks(&paths.claude_settings()),
        ),
        (
            Harness::Codex,
            uninstall_matcher_hooks(&paths.codex_hooks()),
        ),
        (Harness::Antigravity, uninstall_antigravity(paths)),
    ]
    .into_iter()
    .filter_map(|(harness, result)| Some((harness, result.err()?.to_string())))
    .collect()
}

async fn report(
    paths: &HookPaths,
    mut problems: Vec<(Harness, String)>,
    trust_codex: bool,
) -> HookReport {
    let exe = resolve_relay_binary();
    let mut codex = inspect_codex(paths, &exe);
    if codex.status == HookInstallStatus::Ready
        && let Some(effective) = codex_effective_status(&exe, trust_codex).await
    {
        codex = effective;
    }
    let mut status = |harness, inspection: Inspection| {
        if let Some(problem) = inspection.problem
            && !problems.iter().any(|(known, _)| *known == harness)
        {
            problems.push((harness, problem));
        }
        inspection.status
    };
    let health = HooksHealth {
        claude: status(Harness::Claude, inspect_claude(paths, &exe)),
        codex: status(Harness::Codex, codex),
        antigravity: status(Harness::Antigravity, inspect_antigravity(paths, &exe)),
    };
    HookReport {
        health,
        notes: Vec::new(),
        problems,
    }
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

fn inspect_claude(paths: &HookPaths, exe: &str) -> Inspection {
    if !cli_installed("claude", &paths.claude) {
        return HookInstallStatus::CliNotFound.into();
    }
    match read_json_object(&paths.claude_settings()) {
        Ok(doc) => inspect_matcher_events(
            &doc,
            CLAUDE_EVENTS.iter().copied(),
            &relay_command(exe, Harness::Claude, None),
        )
        .into(),
        Err(err) => Inspection::unreadable(&err),
    }
}

fn install_claude(paths: &HookPaths, exe: &str) -> io::Result<()> {
    let path = paths.claude_settings();
    let mut root = read_json_object(&path)?;
    let hooks = hooks_object(&mut root, &path)?;

    let cmd = relay_command(exe, Harness::Claude, None);
    for &event in CLAUDE_EVENTS {
        let handler = if event == "PermissionRequest" {
            json!({ "type": "command", "command": cmd, "timeout": HOOK_TIMEOUT_SECS })
        } else {
            json!({ "type": "command", "command": cmd, "async": true, "timeout": 15 })
        };
        upsert_matcher_entry(hooks, event, handler, &path)?;
    }
    write_json_atomic(&path, &Value::Object(root))
}

// ---------------- Codex CLI ----------------

fn inspect_codex(paths: &HookPaths, exe: &str) -> Inspection {
    if !cli_installed("codex", &paths.codex) {
        return HookInstallStatus::CliNotFound.into();
    }
    match read_json_object(&paths.codex_hooks()) {
        Ok(doc) => inspect_matcher_events(
            &doc,
            CODEX_EVENTS.iter().map(|&(event, _)| event),
            &relay_command(exe, Harness::Codex, None),
        )
        .into(),
        Err(err) => Inspection::unreadable(&err),
    }
}

fn install_codex(paths: &HookPaths, exe: &str) -> io::Result<()> {
    let path = paths.codex_hooks();
    let mut root = read_json_object(&path)?;
    let hooks = hooks_object(&mut root, &path)?;

    let cmd = relay_command(exe, Harness::Codex, None);
    for &(event, timeout_s) in CODEX_EVENTS {
        // Shown in the terminal while the hook runs.
        let status_message = if event == "PermissionRequest" {
            format!("Waiting up to {BLOCKING_HOLD_BUDGET_SECS}s for approval in Okou")
        } else {
            "Reporting status to Okou".to_string()
        };
        let handler = json!({
            "type": "command",
            "command": cmd,
            "timeout": timeout_s,
            "statusMessage": status_message
        });
        upsert_matcher_entry(hooks, event, handler, &path)?;
    }
    write_json_atomic(&path, &Value::Object(root))
}

/// Ask Codex itself which Okou hooks it would run: an installed hook stays
/// inactive while hooks are disabled or until its hash is trusted. With `trust`,
/// first trust Okou's own hooks and nothing else. Returns `None` when this Codex
/// cannot be queried, for example because it is not on the service's `PATH`.
async fn codex_effective_status(exe: &str, trust: bool) -> Option<Inspection> {
    let expected = relay_command(exe, Harness::Codex, None);
    let mut server = CodexAppServer::start().await?;
    let mut hooks = server.okou_hooks(&expected).await?;
    if trust {
        let state: Map<String, Value> = hooks
            .iter()
            .filter(|hook| !hook.trusted)
            .map(|hook| (hook.key.clone(), json!({ "trusted_hash": hook.hash })))
            .collect();
        if !state.is_empty() {
            // If trust cannot be saved, the hooks stay listed as untrusted.
            let saved = server
                .call(
                    "config/batchWrite",
                    json!({
                        "edits": [{
                            "keyPath": "hooks.state",
                            "value": state,
                            "mergeStrategy": "upsert"
                        }]
                    }),
                )
                .await;
            if saved.is_some()
                && let Some(updated) = server.okou_hooks(&expected).await
            {
                hooks = updated;
            }
        }
    }
    Some(
        if hooks.is_empty() || hooks.iter().any(|hook| !hook.enabled) {
            Inspection {
            status: HookInstallStatus::Missing,
            problem: Some(
                "Installed, but hooks are disabled in the Codex config. Enable them there to use Okou."
                    .to_string(),
            ),
        }
        } else if hooks.iter().any(|hook| !hook.trusted) {
            HookInstallStatus::Untrusted.into()
        } else {
            HookInstallStatus::Ready.into()
        },
    )
}

struct CodexHook {
    key: String,
    hash: String,
    enabled: bool,
    trusted: bool,
}

/// Short-lived `codex app-server`, killed on drop.
struct CodexAppServer {
    _child: tokio::process::Child,
    stdin: tokio::process::ChildStdin,
    stdout: BufReader<tokio::process::ChildStdout>,
    next_id: u64,
}

impl CodexAppServer {
    async fn start() -> Option<Self> {
        let mut child = Command::new("codex")
            .args(["app-server", "--listen", "stdio://"])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()
            .ok()?;
        let mut server = Self {
            stdin: child.stdin.take()?,
            stdout: BufReader::new(child.stdout.take()?),
            _child: child,
            next_id: 1,
        };
        server
            .call(
                "initialize",
                json!({ "clientInfo": { "name": "okou-node", "version": crate::config::NODE_VERSION } }),
            )
            .await?;
        Some(server)
    }

    async fn call(&mut self, method: &str, params: Value) -> Option<Value> {
        let id = self.next_id;
        self.next_id += 1;
        let request = json!({ "jsonrpc": "2.0", "id": id, "method": method, "params": params });
        self.stdin
            .write_all(format!("{request}\n").as_bytes())
            .await
            .ok()?;
        read_rpc_response(&mut self.stdout, id)
            .await?
            .get_mut("result")
            .map(Value::take)
    }

    async fn okou_hooks(&mut self, command: &str) -> Option<Vec<CodexHook>> {
        let result = self.call("hooks/list", json!({})).await?;
        Some(
            result
                .get("data")?
                .as_array()?
                .iter()
                .filter_map(|entry| entry.get("hooks")?.as_array())
                .flatten()
                .filter(|hook| hook.get("command").and_then(Value::as_str) == Some(command))
                .filter_map(|hook| {
                    let trust = hook.get("trustStatus")?.as_str()?;
                    Some(CodexHook {
                        key: hook.get("key")?.as_str()?.to_string(),
                        hash: hook.get("currentHash")?.as_str()?.to_string(),
                        enabled: hook.get("enabled")?.as_bool()?,
                        trusted: matches!(trust, "trusted" | "managed"),
                    })
                })
                .collect(),
        )
    }
}

async fn read_rpc_response(
    reader: &mut BufReader<tokio::process::ChildStdout>,
    id: u64,
) -> Option<Value> {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(CODEX_RPC_TIMEOUT_SECS);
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

fn agy_event_is_grouped(event: &str) -> bool {
    matches!(event, "PreToolUse" | "PostToolUse")
}

fn inspect_antigravity(paths: &HookPaths, exe: &str) -> Inspection {
    if !paths.agy_installed() {
        return HookInstallStatus::CliNotFound.into();
    }
    let doc = match read_json_object(&paths.agy_hooks()) {
        Ok(doc) => doc,
        Err(err) => return Inspection::unreadable(&err),
    };
    let Some(bundle) = doc.get(ANTIGRAVITY_BUNDLE_KEY).and_then(Value::as_object) else {
        return HookInstallStatus::Missing.into();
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
            return HookInstallStatus::Outdated.into();
        }
    }
    HookInstallStatus::Ready.into()
}

fn install_antigravity(paths: &HookPaths, exe: &str) -> io::Result<()> {
    let path = paths.agy_hooks();
    let settings_path = paths.agy_settings();
    let mut root = read_json_object(&path)?;
    let mut settings = read_json_object(&settings_path)?;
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

fn uninstall_antigravity(paths: &HookPaths) -> io::Result<()> {
    let path = paths.agy_hooks();
    let mut root = read_json_object(&path)?;
    if root.remove(ANTIGRAVITY_BUNDLE_KEY).is_some() {
        write_json_atomic(&path, &Value::Object(root))?;
    }
    let settings_path = paths.agy_settings();
    let mut settings = read_json_object(&settings_path)?;
    if settings.get("statusLine").is_some_and(is_okou_handler) {
        settings.remove("statusLine");
        write_json_atomic(&settings_path, &Value::Object(settings))?;
    }
    Ok(())
}

// ---------------- JSON helpers ----------------

fn uninstall_matcher_hooks(path: &Path) -> io::Result<()> {
    if !path.exists() {
        return Ok(());
    }
    let mut root = read_json_object(path)?;
    if let Some(hooks) = root.get_mut("hooks").and_then(Value::as_object_mut) {
        hooks.retain(|_, groups| {
            let Some(groups) = groups.as_array_mut() else {
                return true;
            };
            groups.retain_mut(|group| !strip_okou_handlers(group));
            !groups.is_empty()
        });
    }
    write_json_atomic(path, &Value::Object(root))
}

fn inspect_matcher_events(
    doc: &Map<String, Value>,
    events: impl Iterator<Item = &'static str>,
    expected: &str,
) -> HookInstallStatus {
    let mut current = 0;
    let mut missing = 0;
    for event in events {
        let installed = doc
            .get("hooks")
            .and_then(|hooks| hooks.get(event))
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .filter_map(|entry| entry.get("hooks")?.as_array())
            .flatten()
            .filter_map(|handler| handler.get("command")?.as_str())
            .find(|cmd| is_okou_hook_command(cmd));
        match installed {
            Some(cmd) if cmd == expected => current += 1,
            Some(_) => return HookInstallStatus::Outdated,
            None => missing += 1,
        }
    }
    match (current, missing) {
        (_, 0) => HookInstallStatus::Ready,
        (0, _) => HookInstallStatus::Missing,
        _ => HookInstallStatus::Outdated,
    }
}

fn hooks_object<'a>(
    root: &'a mut Map<String, Value>,
    path: &Path,
) -> io::Result<&'a mut Map<String, Value>> {
    root.entry("hooks")
        .or_insert_with(|| Value::Object(Map::new()))
        .as_object_mut()
        .ok_or_else(|| left_unchanged(path, "`hooks` is not an object"))
}

/// Put Okou's handler in its own matcher group, keeping its position when it
/// already has one: Codex tracks trust for the user's hooks by group index.
fn upsert_matcher_entry(
    hooks: &mut Map<String, Value>,
    event: &str,
    handler: Value,
    path: &Path,
) -> io::Result<()> {
    let groups = hooks
        .entry(event)
        .or_insert_with(|| Value::Array(Vec::new()))
        .as_array_mut()
        .ok_or_else(|| left_unchanged(path, &format!("`hooks.{event}` is not an array")))?;
    let position = groups
        .iter()
        .position(is_okou_only_group)
        .unwrap_or(groups.len());
    let mut index = 0;
    groups.retain_mut(|group| {
        let keep = index == position || !strip_okou_handlers(group);
        index += 1;
        keep
    });
    let group = json!({ "matcher": "*", "hooks": [handler] });
    match groups.get_mut(position) {
        Some(existing) => *existing = group,
        None => groups.push(group),
    }
    Ok(())
}

fn is_okou_handler(handler: &Value) -> bool {
    handler
        .get("command")
        .and_then(Value::as_str)
        .is_some_and(is_okou_hook_command)
}

fn is_okou_only_group(group: &Value) -> bool {
    group
        .get("hooks")
        .and_then(Value::as_array)
        .is_some_and(|handlers| !handlers.is_empty() && handlers.iter().all(is_okou_handler))
}

/// Remove Okou's handlers from a group the user may share with their own.
/// Returns whether that left the group empty.
fn strip_okou_handlers(group: &mut Value) -> bool {
    let Some(handlers) = group.get_mut("hooks").and_then(Value::as_array_mut) else {
        return false;
    };
    let before = handlers.len();
    handlers.retain(|handler| !is_okou_handler(handler));
    handlers.is_empty() && before > 0
}

fn left_unchanged(path: &Path, reason: &str) -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        format!(
            "{}: {reason}. File left unchanged; fix it, then run okou-node doctor --fix.",
            path.display()
        ),
    )
}

/// Reads a user config file. Only an absent or blank file counts as empty; any
/// other unreadable content is an error so callers never overwrite it.
fn read_json_object(path: &Path) -> io::Result<Map<String, Value>> {
    let raw = match fs::read_to_string(path) {
        Ok(raw) => raw,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(Map::new()),
        Err(err) => return Err(left_unchanged(path, &err.to_string())),
    };
    if raw.trim().is_empty() {
        return Ok(Map::new());
    }
    match serde_json::from_str(&raw) {
        Ok(Value::Object(map)) => Ok(map),
        Ok(_) => Err(left_unchanged(path, "not a JSON object")),
        Err(err) => Err(left_unchanged(path, &format!("not valid JSON ({err})"))),
    }
}

/// Replaces the file contents while keeping its permissions, and following a
/// symlink so dotfile-managed configs stay linked.
fn write_json_atomic(path: &Path, value: &Value) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let target = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let mut tmp = tempfile::Builder::new()
        .prefix(".okou-")
        .tempfile_in(target.parent().unwrap_or(Path::new(".")))?;
    let body = serde_json::to_string_pretty(value).map_err(|e| io::Error::other(e.to_string()))?;
    writeln!(tmp, "{body}")?;
    if let Ok(existing) = fs::metadata(&target) {
        tmp.as_file().set_permissions(existing.permissions())?;
    }
    tmp.persist(&target)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const EXE: &str = "/usr/local/bin/okou-node";

    /// Every CLI looks installed, with configs only under the temporary home.
    fn paths(home: &Path) -> HookPaths {
        let paths = HookPaths {
            claude: home.join(".claude"),
            codex: home.join(".codex"),
            gemini: home.join(".gemini"),
        };
        for dir in [
            paths.claude.clone(),
            paths.codex.clone(),
            paths.gemini.join("antigravity-cli"),
            paths.gemini.join("config"),
        ] {
            fs::create_dir_all(dir).unwrap();
        }
        paths
    }

    fn statuses(paths: &HookPaths) -> [HookInstallStatus; 3] {
        [
            inspect_claude(paths, EXE).status,
            inspect_codex(paths, EXE).status,
            inspect_antigravity(paths, EXE).status,
        ]
    }

    fn read(path: &Path) -> Value {
        serde_json::from_str(&fs::read_to_string(path).unwrap()).unwrap()
    }

    #[test]
    fn install_and_uninstall_preserve_existing_user_hooks() {
        let dir = tempfile::tempdir().unwrap();
        let paths = paths(dir.path());
        fs::write(
            paths.claude_settings(),
            r#"{"theme":"dark","hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"my-linter"}]}]}}"#,
        )
        .unwrap();

        // Reinstalling must be idempotent.
        for _ in 0..2 {
            install_claude(&paths, EXE).unwrap();
            install_codex(&paths, EXE).unwrap();
            install_antigravity(&paths, EXE).unwrap();
        }
        assert_eq!(statuses(&paths), [HookInstallStatus::Ready; 3]);

        // Antigravity lifecycle events must be flat handler arrays, while tool
        // events stay grouped under `{ matcher, hooks }`.
        let agy = read(&paths.agy_hooks());
        for event in ["SessionStart", "PreInvocation", "PostInvocation", "Stop"] {
            let first = &agy[ANTIGRAVITY_BUNDLE_KEY][event][0];
            assert_eq!(first["type"], "command");
            assert!(first["command"].is_string());
            assert!(first.get("hooks").is_none());
        }
        for event in ["PreToolUse", "PostToolUse"] {
            let first = &agy[ANTIGRAVITY_BUNDLE_KEY][event][0];
            assert_eq!(first["matcher"], ".*");
            assert!(first["hooks"][0]["command"].is_string());
        }

        let claude = read(&paths.claude_settings());
        assert_eq!(claude["theme"], "dark");
        assert_eq!(claude["hooks"]["PreToolUse"].as_array().unwrap().len(), 2);

        assert!(uninstall_all(&paths).is_empty());
        assert_eq!(
            read(&paths.claude_settings()),
            json!({"theme":"dark","hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"my-linter"}]}]}})
        );
        assert_eq!(statuses(&paths), [HookInstallStatus::Missing; 3]);
    }

    #[test]
    fn reinstall_keeps_user_handlers_sharing_a_group_with_okou() {
        let dir = tempfile::tempdir().unwrap();
        let paths = paths(dir.path());
        let stale = "/old/okou-node hook-relay --harness codex";
        fs::write(
            paths.codex_hooks(),
            json!({"hooks":{"Stop":[
                {"matcher":"a","hooks":[{"type":"command","command":"notify"},{"type":"command","command":stale}]},
                {"matcher":"*","hooks":[{"type":"command","command":stale}]},
                {"matcher":"b","hooks":[{"type":"command","command":"after"}]}
            ]}})
            .to_string(),
        )
        .unwrap();

        install_codex(&paths, EXE).unwrap();

        let doc = read(&paths.codex_hooks());
        let commands: Vec<Vec<&str>> = doc["hooks"]["Stop"]
            .as_array()
            .unwrap()
            .iter()
            .map(|group| {
                group["hooks"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|handler| handler["command"].as_str().unwrap())
                    .collect()
            })
            .collect();
        let okou = relay_command(EXE, Harness::Codex, None);
        assert_eq!(commands, [["notify"], [okou.as_str()], ["after"]]);
        assert_eq!(inspect_codex(&paths, EXE).status, HookInstallStatus::Ready);
    }

    #[test]
    fn unparsable_configs_are_reported_and_left_unchanged() {
        let dir = tempfile::tempdir().unwrap();
        let paths = paths(dir.path());
        let content = "{\n  // my notes\n  \"theme\": \"dark\"\n}\n";
        let files = [
            paths.claude_settings(),
            paths.codex_hooks(),
            paths.agy_hooks(),
            paths.agy_settings(),
        ];
        for file in &files {
            fs::write(file, content).unwrap();
        }

        for result in [
            install_claude(&paths, EXE),
            install_codex(&paths, EXE),
            install_antigravity(&paths, EXE),
        ] {
            let message = result.unwrap_err().to_string();
            assert!(message.contains("not valid JSON"), "{message}");
        }
        for file in &files {
            assert_eq!(fs::read_to_string(file).unwrap(), content);
        }
        let inspected = inspect_claude(&paths, EXE);
        assert_eq!(inspected.status, HookInstallStatus::Missing);
        assert!(inspected.problem.unwrap().contains("settings.json"));
    }

    #[test]
    fn install_keeps_config_permissions_and_symlinks() {
        use std::os::unix::fs::{PermissionsExt, symlink};

        let dir = tempfile::tempdir().unwrap();
        let paths = paths(dir.path());
        let dotfile = dir.path().join("dotfiles-settings.json");
        fs::write(&dotfile, r#"{"env":{"TOKEN":"example"}}"#).unwrap();
        fs::set_permissions(&dotfile, fs::Permissions::from_mode(0o600)).unwrap();
        symlink(&dotfile, paths.claude_settings()).unwrap();

        install_claude(&paths, EXE).unwrap();

        assert!(paths.claude_settings().is_symlink());
        assert_eq!(read(&dotfile)["env"]["TOKEN"], "example");
        assert_eq!(
            fs::metadata(&dotfile).unwrap().permissions().mode() & 0o777,
            0o600
        );
        assert_eq!(inspect_claude(&paths, EXE).status, HookInstallStatus::Ready);
    }

    #[test]
    fn legacy_grouped_antigravity_lifecycle_hooks_report_outdated() {
        let dir = tempfile::tempdir().unwrap();
        let paths = paths(dir.path());
        let mut bundle = Map::new();
        for &event in ANTIGRAVITY_EVENTS {
            let cmd = relay_command(EXE, Harness::Antigravity, Some(event));
            bundle.insert(
                event.into(),
                json!([{ "matcher": ".*", "hooks": [{ "type": "command", "command": cmd }] }]),
            );
        }
        fs::write(
            paths.agy_hooks(),
            json!({ ANTIGRAVITY_BUNDLE_KEY: bundle }).to_string(),
        )
        .unwrap();
        assert_eq!(
            inspect_antigravity(&paths, EXE).status,
            HookInstallStatus::Outdated
        );

        install_antigravity(&paths, EXE).unwrap();
        assert_eq!(
            inspect_antigravity(&paths, EXE).status,
            HookInstallStatus::Ready
        );
    }
}
