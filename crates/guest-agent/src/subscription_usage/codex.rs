//! Isolated Codex app-server subscription-usage probe.
//!
//! Spawns a fresh `/usr/bin/codex app-server --listen stdio://` child with its
//! own pipes, isolated `HOME`/`CODEX_HOME`/`TMPDIR`/cwd, hardened config,
//! proxy CA environment, and placeholder auth omitting `chatgpt_plan_type`.
//! Runs `account/rateLimits/read` so official CLI traffic flows through the
//! host MITM proxy, enforces strict runtime and output bounds, and guarantees
//! process-group termination and workspace removal on every exit.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use chrono::Utc;
use guest_contracts::runtime_environment::SYSTEM_PATH;
use guest_contracts::runtime_paths;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::task::JoinHandle;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::line_reader::{BoundedLineError, read_bounded_utf8_line};
use crate::cli::process_group::ChildProcessGroup;
use crate::codex_auth::{REFRESH_TOKEN_NOOP_URL, reconcile_codex_usage_probe_auth};
use crate::workload_containment::WorkloadContainment;

use super::CodexSubscriptionUsageRequest;
use super::workspace::IsolatedWorkspace;

const TRUSTED_CODEX_BINARY: &str = "/usr/bin/codex";
const DEFAULT_TEMP_PARENT: &str = "/tmp";

const MAX_STDOUT_LINE_BYTES: usize = 64 * 1024;
const MAX_STDOUT_TOTAL_BYTES: usize = 256 * 1024;
const MAX_NON_RESPONSE_MESSAGES: usize = 64;
const STDERR_DRAIN_CHUNK_BYTES: usize = 4 * 1024;
const CHILD_REAP_GRACE: Duration = Duration::from_secs(2);
const STDERR_DRAIN_GRACE: Duration = Duration::from_millis(250);

const INITIALIZE_REQUEST_ID: i64 = 1;
const RATE_LIMITS_REQUEST_ID: i64 = 2;
const METHOD_NOT_FOUND_CODE: i64 = -32601;

#[cfg(debug_assertions)]
const TEST_CODEX_BIN_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CODEX_BIN";
#[cfg(debug_assertions)]
const TEST_CHATGPT_BASE_URL_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CHATGPT_BASE_URL";
#[cfg(debug_assertions)]
const TEST_TEMP_PARENT_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT";

struct ManagedCodexChild {
    child: Child,
    group: Option<ChildProcessGroup>,
    stderr_task: Option<JoinHandle<()>>,
    reaped: bool,
}

impl ManagedCodexChild {
    async fn shutdown(mut self) {
        self.terminate_group();
        if !self.reaped {
            let _ = tokio::time::timeout(CHILD_REAP_GRACE, self.child.wait()).await;
            self.reaped = true;
        }
        if let Some(mut task) = self.stderr_task.take()
            && tokio::time::timeout(STDERR_DRAIN_GRACE, &mut task)
                .await
                .is_err()
        {
            task.abort();
            let _ = task.await;
        }
    }

    fn terminate_group(&mut self) {
        if let Some(group) = self.group {
            group.sigkill();
        }
        let _ = self.child.start_kill();
    }
}

impl Drop for ManagedCodexChild {
    fn drop(&mut self) {
        if !self.reaped {
            self.terminate_group();
        }
        if let Some(task) = self.stderr_task.take() {
            task.abort();
        }
    }
}

pub(super) async fn trigger(
    request: &CodexSubscriptionUsageRequest,
    containment: Option<&WorkloadContainment>,
    cancel: CancellationToken,
) -> bool {
    if cancel.is_cancelled() {
        return false;
    }

    let now = Utc::now();
    let temp_parent = resolve_temp_parent();
    let Ok(workspace) = IsolatedWorkspace::create(&temp_parent) else {
        return false;
    };

    if prepare_codex_files(&workspace, now, request.account_id.as_deref()).is_err()
        || cancel.is_cancelled()
    {
        let _ = workspace.remove();
        return false;
    }

    let deadline = Instant::now() + request.timeout;
    let outcome = run_isolated_probe(&workspace, request, containment, deadline, &cancel).await;
    let _ = workspace.remove();
    outcome.is_ok()
}

fn prepare_codex_files(
    workspace: &IsolatedWorkspace,
    now: chrono::DateTime<Utc>,
    account_id: Option<&str>,
) -> Result<(), ()> {
    reconcile_codex_usage_probe_auth(workspace.codex_home_dir(), now, account_id)
        .map_err(|_| ())?;
    let config_toml = build_config_toml(resolve_test_chatgpt_base_url().as_deref());
    let config_path = workspace.codex_home_dir().join("config.toml");
    runtime_paths::write_private_new(&config_path, config_toml).map_err(|_| ())?;
    Ok(())
}

fn build_config_toml(chatgpt_base_url_override: Option<&str>) -> String {
    let mut config = String::new();
    if let Some(base_url) = chatgpt_base_url_override {
        config.push_str("chatgpt_base_url = ");
        config.push_str(&quote_toml_basic_string(base_url));
        config.push('\n');
    }
    config.push_str(
        "check_for_update_on_startup = false\n\
         mcp_servers = {}\n\
         \n\
         [history]\n\
         persistence = \"none\"\n\
         \n\
         [analytics]\n\
         enabled = false\n\
         \n\
         [features]\n\
         plugins = false\n\
         hooks = false\n\
         apps = false\n\
         goals = false\n\
         memories = false\n",
    );
    config
}

fn quote_toml_basic_string(value: &str) -> String {
    let mut quoted = String::with_capacity(value.len() + 2);
    quoted.push('"');
    for ch in value.chars() {
        match ch {
            '"' => quoted.push_str("\\\""),
            '\\' => quoted.push_str("\\\\"),
            '\n' => quoted.push_str("\\n"),
            '\t' => quoted.push_str("\\t"),
            '\u{08}' => quoted.push_str("\\b"),
            '\u{0C}' => quoted.push_str("\\f"),
            '\r' => quoted.push_str("\\r"),
            ch if ch.is_control() => quoted.push_str(&format!("\\u{:04X}", u32::from(ch))),
            ch => quoted.push(ch),
        }
    }
    quoted.push('"');
    quoted
}

#[cfg(debug_assertions)]
pub(super) fn has_test_codex_binary_override() -> bool {
    std::env::var_os(TEST_CODEX_BIN_ENV).is_some_and(|v| !v.is_empty())
}

fn resolve_codex_binary() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_CODEX_BIN_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    PathBuf::from(TRUSTED_CODEX_BINARY)
}

fn resolve_test_chatgpt_base_url() -> Option<String> {
    #[cfg(debug_assertions)]
    {
        std::env::var(TEST_CHATGPT_BASE_URL_ENV)
            .ok()
            .filter(|value| !value.trim().is_empty())
    }
    #[cfg(not(debug_assertions))]
    {
        None
    }
}

fn resolve_temp_parent() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_TEMP_PARENT_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    Path::new(DEFAULT_TEMP_PARENT).to_path_buf()
}

async fn run_isolated_probe(
    workspace: &IsolatedWorkspace,
    request: &CodexSubscriptionUsageRequest,
    containment: Option<&WorkloadContainment>,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<(), ()> {
    let binary = resolve_codex_binary();
    let mut command = Command::new(&binary);
    command
        .args(["app-server", "--listen", "stdio://"])
        .current_dir(workspace.cwd_dir())
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("HOME", workspace.home_dir())
        .env("CODEX_HOME", workspace.codex_home_dir())
        .env("TMPDIR", workspace.tmp_dir())
        .env("LANG", "C.UTF-8")
        .env("CODEX_REFRESH_TOKEN_URL_OVERRIDE", REFRESH_TOKEN_NOOP_URL)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        .kill_on_drop(true);
    for (name, value) in request.proxy_ca_env.entries() {
        command.env(name, value);
    }
    if let Some(containment) = containment {
        containment
            .configure_command(&mut command)
            .map_err(|_| ())?;
    }

    let mut child = command.spawn().map_err(|_| ())?;
    let group = ChildProcessGroup::from_group_leader_child(&child);
    let mut stdin = child.stdin.take().ok_or(())?;
    let stdout = child.stdout.take().ok_or(())?;
    let stderr = child.stderr.take().ok_or(())?;

    let stderr_task = tokio::spawn(drain_discard(stderr));
    let managed_child = ManagedCodexChild {
        child,
        group,
        stderr_task: Some(stderr_task),
        reaped: false,
    };

    let rpc_outcome = execute_rpc_exchange(
        &mut stdin,
        stdout,
        request.exclude_reset_credit_details,
        deadline,
        cancel,
    )
    .await;

    drop(stdin);
    managed_child.shutdown().await;
    rpc_outcome
}

async fn drain_discard(mut reader: impl AsyncRead + Unpin) {
    let mut buf = [0u8; STDERR_DRAIN_CHUNK_BYTES];
    loop {
        match reader.read(&mut buf).await {
            Ok(0) | Err(_) => return,
            Ok(_) => {}
        }
    }
}

async fn execute_rpc_exchange(
    stdin: &mut ChildStdin,
    stdout: ChildStdout,
    exclude_reset_credit_details: bool,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<(), ()> {
    let mut reader = BufReader::new(stdout);
    let mut partial_line = Vec::new();
    let mut total_stdout_bytes = 0usize;

    let init_request = json!({
        "jsonrpc": "2.0",
        "id": INITIALIZE_REQUEST_ID,
        "method": "initialize",
        "params": {
            "clientInfo": {
                "name": "okou-subscription-usage",
                "version": env!("CARGO_PKG_VERSION"),
            },
            "capabilities": {
                "experimentalApi": true,
            },
        },
    });
    write_json_line(stdin, &init_request, deadline, cancel).await?;
    let _init_response = wait_for_response(
        stdin,
        &mut reader,
        &mut partial_line,
        &mut total_stdout_bytes,
        INITIALIZE_REQUEST_ID,
        deadline,
        cancel,
    )
    .await?;

    let initialized = json!({
        "jsonrpc": "2.0",
        "method": "initialized",
    });
    write_json_line(stdin, &initialized, deadline, cancel).await?;

    let read_params = if exclude_reset_credit_details {
        json!({ "excludeResetCreditDetails": true })
    } else {
        json!({})
    };
    let read_request = json!({
        "jsonrpc": "2.0",
        "id": RATE_LIMITS_REQUEST_ID,
        "method": "account/rateLimits/read",
        "params": read_params,
    });
    write_json_line(stdin, &read_request, deadline, cancel).await?;

    let rate_limits_value = wait_for_response(
        stdin,
        &mut reader,
        &mut partial_line,
        &mut total_stdout_bytes,
        RATE_LIMITS_REQUEST_ID,
        deadline,
        cancel,
    )
    .await?;

    if rate_limits_value
        .get("rateLimits")
        .is_some_and(Value::is_object)
    {
        Ok(())
    } else {
        Err(())
    }
}

async fn write_json_line(
    stdin: &mut ChildStdin,
    payload: &Value,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<(), ()> {
    let mut encoded = serde_json::to_vec(payload).map_err(|_| ())?;
    encoded.push(b'\n');

    tokio::select! {
        biased;
        () = cancel.cancelled() => Err(()),
        () = tokio::time::sleep_until(deadline) => Err(()),
        result = async {
            stdin.write_all(&encoded).await?;
            stdin.flush().await
        } => result.map_err(|_| ()),
    }
}

async fn wait_for_response(
    stdin: &mut ChildStdin,
    reader: &mut BufReader<ChildStdout>,
    partial_line: &mut Vec<u8>,
    total_stdout_bytes: &mut usize,
    expected_id: i64,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<Value, ()> {
    let mut non_response_messages = 0usize;

    loop {
        let next_line = tokio::select! {
            biased;
            () = cancel.cancelled() => return Err(()),
            () = tokio::time::sleep_until(deadline) => return Err(()),
            result = read_bounded_utf8_line(reader, partial_line, MAX_STDOUT_LINE_BYTES) => result,
        };

        let line = match next_line {
            Ok(Some(line)) => line,
            Ok(None)
            | Err(
                BoundedLineError::TooLong
                | BoundedLineError::InvalidUtf8 { .. }
                | BoundedLineError::Io(_),
            ) => return Err(()),
        };

        *total_stdout_bytes = total_stdout_bytes.saturating_add(line.len().saturating_add(1));
        if *total_stdout_bytes > MAX_STDOUT_TOTAL_BYTES {
            return Err(());
        }

        if line.trim().is_empty() {
            continue;
        }

        let value: Value = serde_json::from_str(&line).map_err(|_| ())?;
        let object = value.as_object().ok_or(())?;

        let has_method = object.get("method").and_then(Value::as_str).is_some();
        let id = object.get("id");

        match (has_method, id) {
            // Interleaved server request: reject cleanly so server never stalls.
            (true, Some(request_id)) => {
                non_response_messages += 1;
                if non_response_messages > MAX_NON_RESPONSE_MESSAGES {
                    return Err(());
                }
                let rejection = json!({
                    "jsonrpc": "2.0",
                    "id": request_id,
                    "error": {
                        "code": METHOD_NOT_FOUND_CODE,
                        "message": "unsupported server request",
                    },
                });
                write_json_line(stdin, &rejection, deadline, cancel).await?;
            }
            // Interleaved server notification: ignore up to cap.
            (true, None) => {
                non_response_messages += 1;
                if non_response_messages > MAX_NON_RESPONSE_MESSAGES {
                    return Err(());
                }
            }
            // JSON-RPC response.
            (false, Some(response_id)) => {
                if response_id.as_i64() != Some(expected_id) {
                    return Err(());
                }
                if object.get("error").is_some_and(|v| !v.is_null()) {
                    return Err(());
                }
                return object.get("result").cloned().ok_or(());
            }
            (false, None) => return Err(()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_hardened_config_toml_without_base_url_override() {
        let config = build_config_toml(None);
        assert!(!config.contains("chatgpt_base_url"));
        assert!(config.contains("check_for_update_on_startup = false"));
        assert!(config.contains("mcp_servers = {}"));
        assert!(config.contains("persistence = \"none\""));
        assert!(config.contains("plugins = false"));
        assert!(config.contains("hooks = false"));
        assert!(config.contains("apps = false"));
        assert!(config.contains("goals = false"));
        assert!(config.contains("memories = false"));
    }

    #[test]
    fn quotes_base_url_safely_in_toml() {
        let config = build_config_toml(Some("https://127.0.0.1:4443/backend-api"));
        assert!(config.starts_with("chatgpt_base_url = \"https://127.0.0.1:4443/backend-api\"\n"));
    }
}
