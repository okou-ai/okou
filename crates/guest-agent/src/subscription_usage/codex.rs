//! Isolated Codex app-server subscription-usage collector.
//!
//! Spawns a fresh `/usr/bin/codex app-server --listen stdio://` child with its
//! own pipes, isolated `HOME`/`CODEX_HOME`/`TMPDIR`/cwd, hardened config,
//! proxy CA environment, and placeholder auth omitting `chatgpt_plan_type`.
//! Enforces strict runtime, line, total-byte, and notification bounds, and
//! guarantees process-group termination and workspace removal on every exit.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use chrono::Utc;
use guest_contracts::runtime_environment::SYSTEM_PATH;
use guest_contracts::runtime_paths;
use guest_contracts::subscription_usage::{
    SubscriptionUsageFailureCode, SubscriptionUsageProvider, SubscriptionUsageResult,
};
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::task::JoinHandle;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::line_reader::{BoundedLineError, read_bounded_utf8_line};
use crate::cli::process_group::ChildProcessGroup;
use crate::codex_auth::{REFRESH_TOKEN_NOOP_URL, reconcile_codex_usage_probe_auth};

use super::CodexSubscriptionUsageRequest;
use super::mapping::{RawRateLimitsResponse, classify_rpc_error, map_rate_limits_response};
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

enum ProbeError {
    Classified(SubscriptionUsageFailureCode, Option<u16>),
}

impl ProbeError {
    const fn simple(code: SubscriptionUsageFailureCode) -> Self {
        Self::Classified(code, None)
    }

    const fn into_result(self) -> SubscriptionUsageResult {
        match self {
            Self::Classified(code, upstream_status) => SubscriptionUsageResult::error(
                SubscriptionUsageProvider::Codex,
                code,
                upstream_status,
            ),
        }
    }
}

pub(super) async fn collect(
    request: &CodexSubscriptionUsageRequest,
    cancel: CancellationToken,
) -> SubscriptionUsageResult {
    if cancel.is_cancelled() {
        return SubscriptionUsageResult::error(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageFailureCode::Cancelled,
            None,
        );
    }

    let now = request.now.unwrap_or_else(Utc::now);
    let temp_parent = resolve_temp_parent();
    let workspace = match IsolatedWorkspace::create(&temp_parent) {
        Ok(workspace) => workspace,
        Err(_) => {
            return SubscriptionUsageResult::error(
                SubscriptionUsageProvider::Codex,
                SubscriptionUsageFailureCode::SetupFailed,
                None,
            );
        }
    };

    if prepare_codex_files(&workspace, now, request.account_id.as_deref()).is_err() {
        let _ = workspace.remove();
        return SubscriptionUsageResult::error(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageFailureCode::SetupFailed,
            None,
        );
    }

    if cancel.is_cancelled() {
        let _ = workspace.remove();
        return SubscriptionUsageResult::error(
            SubscriptionUsageProvider::Codex,
            SubscriptionUsageFailureCode::Cancelled,
            None,
        );
    }

    let deadline = Instant::now() + request.timeout;
    let outcome = run_isolated_probe(&workspace, request, now.timestamp(), deadline, &cancel).await;
    let _ = workspace.remove();

    match outcome {
        Ok(snapshot) => SubscriptionUsageResult::ok(SubscriptionUsageProvider::Codex, snapshot),
        Err(error) => error.into_result(),
    }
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
         codex_hooks = false\n\
         apps = false\n",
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
    now_epoch_seconds: i64,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<guest_contracts::subscription_usage::SubscriptionUsageSnapshot, ProbeError> {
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

    let mut child = command
        .spawn()
        .map_err(|_| ProbeError::simple(SubscriptionUsageFailureCode::SpawnFailed))?;
    let group = ChildProcessGroup::from_group_leader_child(&child);
    let mut stdin = child
        .stdin
        .take()
        .ok_or_else(|| ProbeError::simple(SubscriptionUsageFailureCode::SpawnFailed))?;
    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| ProbeError::simple(SubscriptionUsageFailureCode::SpawnFailed))?;
    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| ProbeError::simple(SubscriptionUsageFailureCode::SpawnFailed))?;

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
        now_epoch_seconds,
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
    now_epoch_seconds: i64,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<guest_contracts::subscription_usage::SubscriptionUsageSnapshot, ProbeError> {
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

    if !rate_limits_value
        .as_object()
        .is_some_and(|obj| obj.contains_key("rateLimits"))
    {
        return Err(ProbeError::simple(
            SubscriptionUsageFailureCode::ProtocolError,
        ));
    }

    let raw: RawRateLimitsResponse = serde_json::from_value(rate_limits_value)
        .map_err(|_| ProbeError::simple(SubscriptionUsageFailureCode::ProtocolError))?;
    Ok(map_rate_limits_response(
        raw,
        exclude_reset_credit_details,
        now_epoch_seconds,
    ))
}

async fn write_json_line(
    stdin: &mut ChildStdin,
    payload: &Value,
    deadline: Instant,
    cancel: &CancellationToken,
) -> Result<(), ProbeError> {
    let mut encoded = serde_json::to_vec(payload)
        .map_err(|_| ProbeError::simple(SubscriptionUsageFailureCode::ProtocolError))?;
    encoded.push(b'\n');

    tokio::select! {
        biased;
        () = cancel.cancelled() => Err(ProbeError::simple(SubscriptionUsageFailureCode::Cancelled)),
        () = tokio::time::sleep_until(deadline) => Err(ProbeError::simple(SubscriptionUsageFailureCode::Timeout)),
        result = async {
            stdin.write_all(&encoded).await?;
            stdin.flush().await
        } => result.map_err(|_| ProbeError::simple(SubscriptionUsageFailureCode::ChildExited)),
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
) -> Result<Value, ProbeError> {
    let mut non_response_messages = 0usize;

    loop {
        let next_line = tokio::select! {
            biased;
            () = cancel.cancelled() => return Err(ProbeError::simple(SubscriptionUsageFailureCode::Cancelled)),
            () = tokio::time::sleep_until(deadline) => return Err(ProbeError::simple(SubscriptionUsageFailureCode::Timeout)),
            result = read_bounded_utf8_line(reader, partial_line, MAX_STDOUT_LINE_BYTES) => result,
        };

        let line = match next_line {
            Ok(Some(line)) => line,
            Ok(None) => {
                return Err(ProbeError::simple(
                    SubscriptionUsageFailureCode::ChildExited,
                ));
            }
            Err(BoundedLineError::TooLong) => {
                return Err(ProbeError::simple(
                    SubscriptionUsageFailureCode::OutputLimitExceeded,
                ));
            }
            Err(BoundedLineError::InvalidUtf8 { .. } | BoundedLineError::Io(_)) => {
                return Err(ProbeError::simple(
                    SubscriptionUsageFailureCode::ProtocolError,
                ));
            }
        };

        *total_stdout_bytes = total_stdout_bytes.saturating_add(line.len().saturating_add(1));
        if *total_stdout_bytes > MAX_STDOUT_TOTAL_BYTES {
            return Err(ProbeError::simple(
                SubscriptionUsageFailureCode::OutputLimitExceeded,
            ));
        }

        if line.trim().is_empty() {
            continue;
        }

        let value: Value = serde_json::from_str(&line)
            .map_err(|_| ProbeError::simple(SubscriptionUsageFailureCode::ProtocolError))?;
        let Some(object) = value.as_object() else {
            return Err(ProbeError::simple(
                SubscriptionUsageFailureCode::ProtocolError,
            ));
        };

        let has_method = object.get("method").and_then(Value::as_str).is_some();
        let id = object.get("id");

        match (has_method, id) {
            // Interleaved server request: reject cleanly so server never stalls.
            (true, Some(request_id)) => {
                non_response_messages += 1;
                if non_response_messages > MAX_NON_RESPONSE_MESSAGES {
                    return Err(ProbeError::simple(
                        SubscriptionUsageFailureCode::OutputLimitExceeded,
                    ));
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
                    return Err(ProbeError::simple(
                        SubscriptionUsageFailureCode::OutputLimitExceeded,
                    ));
                }
            }
            // JSON-RPC response.
            (false, Some(response_id)) => {
                if response_id.as_i64() != Some(expected_id) {
                    return Err(ProbeError::simple(
                        SubscriptionUsageFailureCode::ProtocolError,
                    ));
                }
                if let Some(error) = object.get("error").filter(|v| !v.is_null()) {
                    let message = error
                        .get("message")
                        .and_then(Value::as_str)
                        .unwrap_or_default();
                    let (code, upstream_status) = classify_rpc_error(message);
                    return Err(ProbeError::Classified(code, upstream_status));
                }
                if let Some(result) = object.get("result") {
                    return Ok(result.clone());
                }
                return Err(ProbeError::simple(
                    SubscriptionUsageFailureCode::ProtocolError,
                ));
            }
            (false, None) => {
                return Err(ProbeError::simple(
                    SubscriptionUsageFailureCode::ProtocolError,
                ));
            }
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
        assert!(config.contains("codex_hooks = false"));
        assert!(config.contains("apps = false"));
    }

    #[test]
    fn quotes_base_url_safely_in_toml() {
        let config = build_config_toml(Some("https://127.0.0.1:4443/backend-api"));
        assert!(config.starts_with("chatgpt_base_url = \"https://127.0.0.1:4443/backend-api\"\n"));
    }
}
