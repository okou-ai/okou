//! Antigravity ACP (`agy acp`) stdio JSON-RPC 2.0 client.
//!
//! Unlike the single-request Codex app-server client, Antigravity ACP steers
//! an active turn by sending a concurrent `session/prompt` request while the
//! previous `session/prompt` is still in flight. This client therefore tracks
//! multiple concurrent in-flight request IDs and yields both notifications and
//! correlated responses through [`AntigravityAcpClient::next_incoming`].

use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::process::{ExitStatus, Stdio};
use std::time::Duration;

use guest_telemetry::log_warn;
use serde_json::{Value, json};
use tokio::runtime::Handle;
use tokio::task::JoinHandle;

use crate::cli::{
    LOG_TAG, child_env,
    child_exit_notifier::ChildExitNotifier,
    diagnostics, exec_boundary,
    line_reader::UnboundedLineError,
    native_child::{NativeChild, NativeChildExitError},
    native_json_rpc::{
        IncomingMessage, JsonRpcId, ParseError, ServerRequest, bounded_method_name, parse_message,
    },
    native_stdio::{NativeStdio, NativeStdioRead, encode_json_line},
};
use crate::error::AgentError;

pub(super) use crate::cli::native_json_rpc::{JsonRpcError, ServerNotification as AcpNotification};

const METHOD_NOT_FOUND: i64 = -32601;
const SHUTDOWN_EOF_GRACE: Duration = Duration::from_secs(2);
const SHUTDOWN_SIGKILL_GRACE: Duration = Duration::from_secs(2);
const STDERR_DRAIN_GRACE: Duration = Duration::from_secs(2);
const EOF_EXIT_OBSERVATION_GRACE: Duration = Duration::from_secs(1);

#[derive(Debug, Clone)]
pub(super) struct AntigravityAcpConfig {
    pub(super) binary: PathBuf,
    pub(super) args: Vec<String>,
    pub(super) child_env_values: Vec<(String, String)>,
    pub(super) current_dir: PathBuf,
    pub(super) workload_containment: Option<crate::workload_containment::WorkloadContainment>,
}

#[derive(Debug)]
pub(super) enum AcpIncoming {
    Notification(AcpNotification),
    Response {
        id: i64,
        method: String,
        outcome: Result<Value, JsonRpcError>,
    },
}

#[derive(Debug, thiserror::Error)]
pub(super) enum AntigravityAcpError {
    #[error("failed to spawn antigravity acp: {0}")]
    Spawn(#[source] std::io::Error),
    #[error("antigravity acp io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("antigravity acp JSON error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("antigravity acp RPC error for {method}: {error}")]
    Rpc {
        method: String,
        error: Box<JsonRpcError>,
    },
    #[error("antigravity acp protocol error: {0}")]
    Protocol(String),
    #[error("antigravity acp disconnected while waiting for {label}: stdout EOF")]
    Disconnected { label: String },
    #[error("antigravity acp child exited while waiting for {label}: {status}")]
    ChildExited { label: String, status: ExitStatus },
    #[error("antigravity acp did not exit after shutdown")]
    ShutdownTimeout,
}

impl From<AntigravityAcpError> for AgentError {
    fn from(value: AntigravityAcpError) -> Self {
        let message = value.to_string();
        match value {
            AntigravityAcpError::ChildExited { status, .. } => {
                AgentError::CliProcessExited { message, status }
            }
            _ => AgentError::Execution(message),
        }
    }
}

#[derive(PartialEq, Eq)]
enum ClientState {
    Running,
    ShuttingDown,
    Closed,
}

pub(super) struct AntigravityAcpClient {
    stdio: NativeStdio,
    child: NativeChild,
    stderr_handle: Option<JoinHandle<Vec<String>>>,
    stderr_tail: Vec<String>,
    next_request_id: i64,
    in_flight_requests: HashMap<i64, String>,
    notifications: VecDeque<AcpNotification>,
    state: ClientState,
}

impl AntigravityAcpClient {
    pub(super) fn spawn(config: AntigravityAcpConfig) -> Result<Self, AntigravityAcpError> {
        let runtime = Handle::try_current().map_err(|_| {
            AntigravityAcpError::Protocol(
                "antigravity acp client requires a Tokio runtime".to_string(),
            )
        })?;

        let binary = config.binary.to_string_lossy();
        exec_boundary::validate_process_argv_env(
            "antigravity acp argv/env too large",
            &binary,
            config.args.iter().map(String::as_str),
            &config.child_env_values,
        )
        .map_err(AntigravityAcpError::Protocol)?;

        let mut cmd = tokio::process::Command::new(&config.binary);
        child_env::apply_values_to_tokio_command(&mut cmd, &config.child_env_values);
        cmd.args(&config.args)
            .current_dir(&config.current_dir)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .process_group(0)
            .kill_on_drop(true);
        if let Some(containment) = config.workload_containment.as_ref() {
            containment
                .configure_command(&mut cmd)
                .map_err(AntigravityAcpError::Spawn)?;
        }

        let mut child = cmd.spawn().map_err(AntigravityAcpError::Spawn)?;
        let stdin = child.stdin.take().ok_or_else(|| {
            AntigravityAcpError::Protocol("antigravity acp stdin was not piped".to_string())
        })?;
        let stdout = child.stdout.take().ok_or_else(|| {
            AntigravityAcpError::Protocol("antigravity acp stdout was not piped".to_string())
        })?;
        let stderr = child.stderr.take().ok_or_else(|| {
            AntigravityAcpError::Protocol("antigravity acp stderr was not piped".to_string())
        })?;

        // Collect a bounded raw stderr tail for secret-masked, URL-redacted
        // operator logging on failed runs; never surface it to external callers.
        let stderr_handle =
            runtime.spawn(async move { diagnostics::collect_stderr_result_tail(stderr).await });

        let exit_notifier = match ChildExitNotifier::open(&child) {
            Ok(notifier) => Some(notifier),
            Err(error) => {
                log_warn!(
                    LOG_TAG,
                    "Antigravity ACP pidfd exit notification unavailable: {error}"
                );
                None
            }
        };

        Ok(Self {
            stdio: NativeStdio::new(stdin, stdout),
            child: NativeChild::new(child, exit_notifier),
            stderr_handle: Some(stderr_handle),
            stderr_tail: Vec::new(),
            next_request_id: 1,
            in_flight_requests: HashMap::new(),
            notifications: VecDeque::new(),
            state: ClientState::Running,
        })
    }

    pub(super) async fn drain_stderr_tail(&mut self) -> &[String] {
        self.drain_stderr().await;
        &self.stderr_tail
    }

    pub(super) fn pop_notification(&mut self) -> Option<AcpNotification> {
        self.notifications.pop_front()
    }

    /// Send a JSON-RPC 2.0 request without blocking for its response.
    /// Returns the assigned numeric request ID.
    pub(super) async fn send_request(
        &mut self,
        method: &str,
        params: Value,
    ) -> Result<i64, AntigravityAcpError> {
        self.ensure_stream_usable()?;
        let id = self.next_request_id;
        self.next_request_id = self.next_request_id.checked_add(1).ok_or_else(|| {
            AntigravityAcpError::Protocol("antigravity acp request id overflow".to_string())
        })?;
        self.in_flight_requests.insert(id, method.to_string());
        let message = json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });
        if let Err(error) = self.write_message(&message).await {
            self.in_flight_requests.remove(&id);
            return Err(error);
        }
        Ok(id)
    }

    /// Send a sequential JSON-RPC 2.0 request and wait for its matching response,
    /// buffering any notifications that arrive in between.
    pub(super) async fn request_value(
        &mut self,
        method: &str,
        params: Value,
    ) -> Result<Value, AntigravityAcpError> {
        let id = self.send_request(method, params).await?;
        loop {
            match self.read_next_incoming(method).await? {
                AcpIncoming::Notification(notification) => {
                    self.notifications.push_back(notification);
                }
                AcpIncoming::Response {
                    id: response_id,
                    method: response_method,
                    outcome,
                } if response_id == id => {
                    return outcome.map_err(|error| AntigravityAcpError::Rpc {
                        method: response_method,
                        error: Box::new(error),
                    });
                }
                AcpIncoming::Response { id: other_id, .. } => {
                    return Err(self.poison_stream(format!(
                        "received unexpected response id {other_id} while waiting for {method}"
                    )));
                }
            }
        }
    }

    /// Send a JSON-RPC 2.0 notification.
    pub(super) async fn notify(
        &mut self,
        method: &str,
        params: Value,
    ) -> Result<(), AntigravityAcpError> {
        self.ensure_outbound_stream_usable()?;
        let message = if params.is_null() {
            json!({
                "jsonrpc": "2.0",
                "method": method,
            })
        } else {
            json!({
                "jsonrpc": "2.0",
                "method": method,
                "params": params,
            })
        };
        self.write_message(&message).await
    }

    /// Read the next buffered notification or incoming stdout message (notification or response).
    pub(super) async fn next_incoming(
        &mut self,
        pending_label: &str,
    ) -> Result<AcpIncoming, AntigravityAcpError> {
        self.ensure_stream_usable()?;
        if let Some(notification) = self.notifications.pop_front() {
            return Ok(AcpIncoming::Notification(notification));
        }
        self.read_next_incoming(pending_label).await
    }

    async fn read_next_incoming(
        &mut self,
        pending_label: &str,
    ) -> Result<AcpIncoming, AntigravityAcpError> {
        loop {
            match self.read_raw_message(pending_label).await? {
                IncomingMessage::Notification(notification) => {
                    return Ok(AcpIncoming::Notification(notification));
                }
                IncomingMessage::Request(ServerRequest { id, method, params }) => {
                    drop(params);
                    self.handle_server_request(id, &method).await?;
                }
                IncomingMessage::Success { id, result } => {
                    let (numeric_id, method) = self.take_in_flight_request(&id, pending_label)?;
                    return Ok(AcpIncoming::Response {
                        id: numeric_id,
                        method,
                        outcome: Ok(result),
                    });
                }
                IncomingMessage::Error { id, error } => {
                    let (numeric_id, method) = self.take_in_flight_request(&id, pending_label)?;
                    return Ok(AcpIncoming::Response {
                        id: numeric_id,
                        method,
                        outcome: Err(error),
                    });
                }
            }
        }
    }

    fn take_in_flight_request(
        &mut self,
        id: &JsonRpcId,
        pending_label: &str,
    ) -> Result<(i64, String), AntigravityAcpError> {
        if let JsonRpcId::Number(numeric_id) = id
            && let Some(method) = self.in_flight_requests.remove(numeric_id)
        {
            return Ok((*numeric_id, method));
        }
        Err(self.poison_stream(format!(
            "received response for unknown id while waiting for {pending_label}"
        )))
    }

    async fn handle_server_request(
        &mut self,
        id: JsonRpcId,
        method: &str,
    ) -> Result<(), AntigravityAcpError> {
        let reply = if method == "session/request_permission" {
            // Headless runs cannot prompt a user; reply with ACP's cancelled outcome.
            json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "outcome": {
                        "outcome": "cancelled"
                    }
                }
            })
        } else {
            let method = bounded_method_name(method);
            json!({
                "jsonrpc": "2.0",
                "id": id,
                "error": {
                    "code": METHOD_NOT_FOUND,
                    "message": format!("unsupported server request method {method}")
                }
            })
        };
        self.write_message(&reply).await
    }

    pub(super) async fn close_session(&mut self, id: &str) -> Result<(), AntigravityAcpError> {
        self.request_value("session/close", json!({ "sessionId": id }))
            .await?;
        self.notifications.clear();
        Ok(())
    }

    pub(super) async fn shutdown(
        &mut self,
        session_id: Option<&str>,
    ) -> Result<(), AntigravityAcpError> {
        self.shutdown_with_eof_grace(session_id, SHUTDOWN_EOF_GRACE)
            .await
    }

    pub(super) async fn shutdown_with_eof_grace(
        &mut self,
        session_id: Option<&str>,
        eof_grace: Duration,
    ) -> Result<(), AntigravityAcpError> {
        if self.state == ClientState::Closed {
            return Ok(());
        }
        if self.state == ClientState::Running
            && self.stdio.is_open()
            && self.in_flight_requests.is_empty()
            && let Some(id) = session_id
        {
            // Close a settled session before EOF so agy does not revive it on a
            // later startup, then keep the full EOF grace for SQLite checkpointing.
            self.state = ClientState::ShuttingDown;
            let _ = tokio::time::timeout(eof_grace, self.close_session(id)).await;
        }
        if self.stdio.close()
            && self.child.is_owned()
            && !self.child.wait_with_timeout(eof_grace).await?
        {
            log_warn!(
                LOG_TAG,
                "Antigravity ACP did not exit within {}ms after stdin EOF; forcing termination",
                eof_grace.as_millis()
            );
        }
        self.finish_close().await
    }

    pub(super) async fn terminate(&mut self) -> Result<(), AntigravityAcpError> {
        if self.state == ClientState::Closed {
            return Ok(());
        }
        self.stdio.close();
        self.finish_close().await
    }

    async fn finish_close(&mut self) -> Result<(), AntigravityAcpError> {
        if !self.child.terminate(SHUTDOWN_SIGKILL_GRACE).await? {
            return Err(AntigravityAcpError::ShutdownTimeout);
        }
        self.state = ClientState::Closed;
        Ok(())
    }

    async fn drain_stderr(&mut self) {
        let Some(stderr_handle) = self.stderr_handle.as_ref() else {
            return;
        };
        if !stderr_handle.is_finished() {
            tokio::task::yield_now().await;
        }
        let Some(stderr_handle) = self.stderr_handle.as_mut() else {
            return;
        };
        match tokio::time::timeout(STDERR_DRAIN_GRACE, stderr_handle).await {
            Ok(Ok(lines)) => {
                self.stderr_tail = lines;
                self.stderr_handle = None;
            }
            Ok(Err(_join_error)) => {
                self.stderr_handle = None;
            }
            Err(_elapsed) => {
                if let Some(stderr_handle) = self.stderr_handle.take() {
                    stderr_handle.abort();
                    let _ = stderr_handle.await;
                }
            }
        }
    }

    async fn read_raw_message(
        &mut self,
        pending_label: &str,
    ) -> Result<IncomingMessage, AntigravityAcpError> {
        loop {
            match self.stdio.read_event(&self.child).await {
                NativeStdioRead::Line(line) => {
                    return parse_raw_incoming(&line).map_err(|error| self.poison_error(error));
                }
                NativeStdioRead::Eof => return Err(self.finish_stdout_eof(pending_label).await),
                NativeStdioRead::Closed => {
                    return Err(self.poison_stream("antigravity acp stdout is closed"));
                }
                NativeStdioRead::ReadError(UnboundedLineError::Io(error))
                | NativeStdioRead::Exit(Err(NativeChildExitError::Poll(error))) => {
                    return Err(self.poison_error(AntigravityAcpError::Io(error)));
                }
                NativeStdioRead::ReadError(error @ UnboundedLineError::InvalidUtf8 { .. }) => {
                    return Err(self.poison_stream(format!("antigravity acp {error}")));
                }
                NativeStdioRead::Exit(Ok(())) => {
                    return Err(self.finish_observed_child_exit(pending_label).await);
                }
                NativeStdioRead::Exit(Err(NativeChildExitError::MissingPid)) => {
                    return Err(self.poison_stream("antigravity acp child PID disappeared"));
                }
                NativeStdioRead::Exit(Err(NativeChildExitError::Notifier(error))) => {
                    log_warn!(
                        LOG_TAG,
                        "Antigravity ACP pidfd exit notification failed: {error}"
                    );
                    self.child.disable_exit_notifier();
                }
            }
        }
    }

    async fn finish_stdout_eof(&mut self, pending_label: &str) -> AntigravityAcpError {
        // Stdout EOF can arrive before the exiting child finishes kernel teardown
        // (or after a runtime closes stdout during exit). Wait briefly for the
        // child to enter the exited state so we preserve its real exit status
        // instead of racing ahead with SIGKILL and reporting Disconnected.
        match self.child.try_observe_exit() {
            Ok(Some(true)) => return self.finish_observed_child_exit(pending_label).await,
            Ok(Some(false)) if self.state != ClientState::ShuttingDown => loop {
                match tokio::time::timeout(EOF_EXIT_OBSERVATION_GRACE, self.child.observe_exit())
                    .await
                {
                    Ok(Ok(())) => return self.finish_observed_child_exit(pending_label).await,
                    Ok(Err(NativeChildExitError::Notifier(error))) => {
                        log_warn!(
                            LOG_TAG,
                            "Antigravity ACP pidfd exit notification failed after stdout EOF: {error}"
                        );
                        // The non-reaping poll gets its own grace after notifier failure.
                        self.child.disable_exit_notifier();
                    }
                    Ok(Err(NativeChildExitError::Poll(error))) => {
                        return self.poison_error(AntigravityAcpError::Io(error));
                    }
                    Ok(Err(NativeChildExitError::MissingPid)) | Err(_) => break,
                }
            },
            Ok(_) => {}
            Err(error) => return self.poison_error(AntigravityAcpError::Io(error)),
        }

        self.poison_error(AntigravityAcpError::Disconnected {
            label: pending_label.to_string(),
        })
    }

    async fn finish_observed_child_exit(&mut self, pending_label: &str) -> AntigravityAcpError {
        let status = match self.child.reap_observed_exit().await {
            Ok(Some(status)) => status,
            Ok(None) => return self.poison_stream("antigravity acp child disappeared"),
            Err(error) => return self.poison_error(AntigravityAcpError::Io(error)),
        };
        self.poison_error(AntigravityAcpError::ChildExited {
            label: pending_label.to_string(),
            status,
        })
    }

    async fn write_message(&mut self, message: &Value) -> Result<(), AntigravityAcpError> {
        self.ensure_outbound_stream_usable()?;
        let bytes = encode_json_line(message)?;
        let Some(writer) = self.stdio.writer() else {
            return Err(self.poison_stream("antigravity acp stdin is closed"));
        };
        writer
            .write(&bytes)
            .await
            .map_err(|error| self.poison_error(AntigravityAcpError::Io(error)))
    }

    fn ensure_stream_usable(&mut self) -> Result<(), AntigravityAcpError> {
        self.ensure_outbound_stream_usable()?;
        if !self.stdio.is_open() {
            return Err(self.poison_stream("antigravity acp stdin is closed"));
        }
        Ok(())
    }

    fn ensure_outbound_stream_usable(&mut self) -> Result<(), AntigravityAcpError> {
        self.stdio
            .check_outbound(
                &self.child,
                "previous antigravity acp write did not complete",
            )
            .map_err(AntigravityAcpError::Protocol)
    }

    fn poison_error(&mut self, error: AntigravityAcpError) -> AntigravityAcpError {
        // Shutdown owns the remaining pipes and must let the child checkpoint
        // at EOF even if its last ACP response is missing or malformed.
        if self.state == ClientState::ShuttingDown {
            return error;
        }
        let message = match &error {
            AntigravityAcpError::Protocol(message) => message.clone(),
            _ => error.to_string(),
        };
        self.stdio.poison(&self.child, message);
        error
    }

    fn poison_stream(&mut self, message: impl Into<String>) -> AntigravityAcpError {
        self.poison_error(AntigravityAcpError::Protocol(message.into()))
    }
}

impl Drop for AntigravityAcpClient {
    fn drop(&mut self) {
        if self.state != ClientState::Closed {
            self.stdio.close_and_kill(&self.child);
        }
        if let Some(handle) = self.stderr_handle.take() {
            handle.abort();
        }
    }
}

fn parse_raw_incoming(line: &str) -> Result<IncomingMessage, AntigravityAcpError> {
    parse_message(line).map_err(|error| {
        AntigravityAcpError::Protocol(match error {
            ParseError::Malformed(error) => {
                format!(
                    "Invalid Antigravity JSON record: {error}; line_bytes={}",
                    line.len()
                )
            }
            ParseError::NonObject => "Invalid Antigravity JSON record: expected object".into(),
            ParseError::InvalidId => "message id must be an integer, string, or null".into(),
            ParseError::Envelope(reason) => reason.into(),
        })
    })
}
