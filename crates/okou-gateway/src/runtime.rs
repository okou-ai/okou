use std::collections::{HashSet, VecDeque};
use std::fs::OpenOptions;
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use ably_subscriber::{Event as AblyEvent, SubscribeConfig};
use chrono::{DateTime, Utc};
use serde_json::{Value, json};
use tokio::sync::{Mutex, Notify, RwLock};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::api::{
    ApiClient, ApiError, ClaimedCommand, CommandErrorPayload, CompleteCommandBody, HostPermissions,
    HostRegisterBody, HostRegisterResponse, HostRuntimeBody, TokenManager,
};
use crate::config::{GATEWAY_VERSION, ensure_private_dir, os_version_string};
use crate::directories::{
    DIRECTORIES_LIST_CAPABILITY, DIRECTORIES_PIPE_CAPABILITY, DirectoryBrowser,
};
use crate::pipe_host::{
    PIPE_DIRECT_CAPABILITY, PipeHostConfig, PipeHostMode, parse_pipe_wake_payload,
    run_pipe_host_with_config, terminate_active_pipe_hosts,
};
use crate::shell::{SHELL_CAPABILITIES, ShellSessions};

pub const ACCESS_REVOKED_EVENT: &str = "accessRevoked";
pub const PIPE_WAKE_EVENT: &str = "pipeWake";
const MAX_RECENT_PIPE_IDS: usize = 256;

struct DirectPipeRegistry {
    active: HashSet<String>,
    recent_order: VecDeque<String>,
    recent_set: HashSet<String>,
    cancel: CancellationToken,
}

impl DirectPipeRegistry {
    fn new(parent: &CancellationToken) -> Self {
        Self {
            active: HashSet::new(),
            recent_order: VecDeque::new(),
            recent_set: HashSet::new(),
            cancel: parent.child_token(),
        }
    }

    fn try_claim(&mut self, pipe_id: &str) -> Option<CancellationToken> {
        if self.active.contains(pipe_id) || self.recent_set.contains(pipe_id) {
            return None;
        }
        self.active.insert(pipe_id.to_string());
        Some(self.cancel.child_token())
    }

    fn finish(&mut self, pipe_id: &str) {
        self.active.remove(pipe_id);
        if self.recent_set.insert(pipe_id.to_string()) {
            self.recent_order.push_back(pipe_id.to_string());
            while self.recent_order.len() > MAX_RECENT_PIPE_IDS {
                if let Some(evicted) = self.recent_order.pop_front() {
                    self.recent_set.remove(&evicted);
                }
            }
        }
    }

    fn revoke_all(&mut self, parent: &CancellationToken) {
        self.cancel.cancel();
        self.cancel = parent.child_token();
    }
}

pub struct GatewayRuntimeOptions {
    pub api_url: String,
    pub token_manager: Arc<TokenManager>,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
    pub allowed_dir: Option<PathBuf>,
    pub audit_log_path: Option<PathBuf>,
    pub pipe_pids_dir: Option<PathBuf>,
    pub gateway_bin: Option<PathBuf>,
    pub enable_shell: bool,
    pub ably_host: Option<String>,
    pub ably_rest_host: Option<String>,
}

fn append_audit_entry(path: &Path, entry: &Value) {
    if let Some(parent) = path.parent()
        && ensure_private_dir(parent).is_err()
    {
        return;
    }
    if let Ok(mut file) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(path)
        && let Ok(line) = serde_json::to_string(entry)
    {
        let _ = writeln!(file, "{line}");
    }
}

pub async fn run_gateway(
    options: GatewayRuntimeOptions,
    shutdown: CancellationToken,
) -> Result<(), String> {
    let api = ApiClient::with_token_manager(&options.api_url, options.token_manager.clone())
        .map_err(|err| err.to_string())?;
    let shell_permission_id = if options.enable_shell {
        Some(Uuid::new_v4().to_string())
    } else {
        None
    };

    // When `--no-shell` is enabled, confine directory browsing to `$HOME` by default
    // unless an explicit `--allow-dir` root is supplied.
    let dir_boundary = options
        .allowed_dir
        .clone()
        .or_else(|| (!options.enable_shell).then(|| options.home_dir.clone()));
    let directories = Arc::new(DirectoryBrowser::new(
        options.home_dir.clone(),
        dir_boundary,
    ));
    let shells = ShellSessions::new(
        options.home_dir.clone(),
        options.gateway_bin.clone(),
        shell_permission_id.clone(),
    );

    let capabilities = Arc::new(RwLock::new(supported_capabilities(
        shell_permission_id.as_deref(),
    )));
    let os_version = os_version_string();
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };

    let register_body = HostRegisterBody {
        installation_id: options.installation_id.clone(),
        liveness_mode: "presence",
        presence_only: true,
        host_name: options.host_name.clone(),
        app_version: GATEWAY_VERSION.to_string(),
        os_version: os_version.clone(),
        supported_capabilities: capabilities.read().await.clone(),
        permissions: permissions.clone(),
    };

    let registration = register_with_retry(&api, &register_body, &shutdown).await?;
    let Some(registration) = registration else {
        shells.retire_all("host_stopped").await;
        if let Some(ref pids_dir) = options.pipe_pids_dir {
            terminate_active_pipe_hosts(pids_dir);
        }
        return Ok(());
    };

    let host_id = registration.host_id.clone();
    let generation = registration.connection_generation;
    let uses_presence = registration.liveness_mode.as_deref() == Some("presence");
    let channel_name = registration.command_notifications.channel_name.clone();
    let event_name = registration.command_notifications.event_name.clone();

    tracing::info!(
        host_id = %host_id,
        generation,
        uses_presence,
        shell_enabled = options.enable_shell,
        host_name = %options.host_name,
        "okou-gateway registered"
    );

    let drain_notify = Arc::new(Notify::new());
    let fatal_tx = Arc::new(tokio::sync::Mutex::new(Option::<String>::None));
    let runtime_cancel = shutdown.child_token();
    let direct_pipes = Arc::new(Mutex::new(DirectPipeRegistry::new(&runtime_cancel)));

    // Start Ably presence + command notification subscription.
    let mut ably_sub = {
        let api_for_token = api.clone();
        let host_id_for_ably = host_id.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let api = api_for_token.clone();
                let host_id = host_id_for_ably.clone();
                Box::pin(async move {
                    api.fetch_realtime_token(&host_id, generation)
                        .await
                        .map_err(|err| Box::new(err) as ably_subscriber::BoxError)
                })
            }),
            channel_name.clone(),
        );
        config.enter_presence = uses_presence;
        config.host = options.ably_host.clone();
        config.rest_host = options.ably_rest_host.clone();

        match tokio::select! {
            _ = shutdown.cancelled() => None,
            res = ably_subscriber::subscribe(config) => Some(res),
        } {
            Some(Ok(sub)) => Some(sub),
            Some(Err(err)) => {
                tracing::warn!(error = %err, "Initial Ably connection failed; continuing with fallback polling");
                None
            }
            None => None,
        }
    };

    if shutdown.is_cancelled() {
        if let Some(sub) = ably_sub.take() {
            let _ = sub.close_and_wait().await;
        }
        shells.retire_all("host_stopped").await;
        if let Some(ref pids_dir) = options.pipe_pids_dir {
            terminate_active_pipe_hosts(pids_dir);
        }
        let _ = api.stop_host(&host_id, generation).await;
        return Ok(());
    }

    // Trigger an initial drain so commands queued before attach are claimed promptly.
    drain_notify.notify_one();

    // Optional heartbeat fallback when server is not in presence mode, or when
    // Ably failed to connect initially.
    let heartbeat_handle = if !uses_presence || ably_sub.is_none() {
        let api_hb = api.clone();
        let host_id_hb = host_id.clone();
        let installation_id_hb = options.installation_id.clone();
        let host_name_hb = options.host_name.clone();
        let os_version_hb = os_version.clone();
        let caps_hb = capabilities.clone();
        let perms_hb = permissions.clone();
        let drain_hb = drain_notify.clone();
        let cancel_hb = runtime_cancel.clone();
        let fatal_hb = fatal_tx.clone();
        Some(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            loop {
                tokio::select! {
                    _ = cancel_hb.cancelled() => break,
                    _ = interval.tick() => {
                        let runtime_body = HostRuntimeBody {
                            installation_id: installation_id_hb.clone(),
                            connection_generation: generation,
                            host_name: host_name_hb.clone(),
                            app_version: GATEWAY_VERSION.to_string(),
                            os_version: os_version_hb.clone(),
                            supported_capabilities: caps_hb.read().await.clone(),
                            permissions: perms_hb.clone(),
                        };
                        match api_hb.heartbeat_host(&host_id_hb, &runtime_body).await {
                            Ok(resp) => {
                                if resp.has_pending_commands {
                                    drain_hb.notify_one();
                                }
                            }
                            Err(err) if is_fatal_authority(&err) => {
                                *fatal_hb.lock().await = Some(err.to_string());
                                cancel_hb.cancel();
                                break;
                            }
                            Err(err) => {
                                tracing::warn!(error = %err, "Host heartbeat failed");
                            }
                        }
                    }
                }
            }
        }))
    } else {
        None
    };

    // Command drain worker: serializes command claims and completions (at most one running per host).
    let drain_handle = {
        let api_drain = api.clone();
        let host_id_drain = host_id.clone();
        let caps_drain = capabilities.clone();
        let dirs_drain = directories.clone();
        let shells_drain = shells.clone();
        let audit_path_drain = options.audit_log_path.clone();
        let notify_drain = drain_notify.clone();
        let cancel_drain = runtime_cancel.clone();
        let fatal_drain = fatal_tx.clone();

        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = cancel_drain.cancelled() => break,
                    _ = notify_drain.notified() => {}
                }
                while !cancel_drain.is_cancelled() {
                    let claim_started = Instant::now();
                    let current_caps = caps_drain.read().await.clone();
                    match api_drain
                        .claim_next_command(&host_id_drain, generation, &current_caps)
                        .await
                    {
                        Ok(resp) if resp.status == "idle" => break,
                        Ok(resp) => {
                            let Some(cmd) = resp.command else {
                                break;
                            };
                            let exec_started = Instant::now();
                            let outcome =
                                execute_command(&cmd, claim_started, &dirs_drain, &shells_drain)
                                    .await;
                            let duration_ms = exec_started.elapsed().as_millis();
                            if let Some(ref audit_path) = audit_path_drain {
                                record_command_audit(audit_path, &cmd, &outcome, duration_ms);
                            }
                            let complete_body = match outcome {
                                Ok(result) => CompleteCommandBody {
                                    connection_generation: generation,
                                    status: "succeeded",
                                    result: Some(result),
                                    error: None,
                                },
                                Err(err) => CompleteCommandBody {
                                    connection_generation: generation,
                                    status: "failed",
                                    result: None,
                                    error: Some(err),
                                },
                            };
                            if let Err(err) = api_drain
                                .complete_command(&host_id_drain, &cmd.id, &complete_body)
                                .await
                            {
                                if matches!(err, ApiError::Conflict) {
                                    tracing::info!(command_id = %cmd.id, "Command already completed");
                                } else if is_fatal_authority(&err) {
                                    *fatal_drain.lock().await = Some(err.to_string());
                                    cancel_drain.cancel();
                                    break;
                                } else {
                                    tracing::warn!(command_id = %cmd.id, error = %err, "Failed to report command completion");
                                }
                            }
                        }
                        Err(err) if is_fatal_authority(&err) => {
                            *fatal_drain.lock().await = Some(err.to_string());
                            cancel_drain.cancel();
                            break;
                        }
                        Err(err) => {
                            tracing::warn!(error = %err, "Failed to claim next command");
                            tokio::select! {
                                _ = cancel_drain.cancelled() => break,
                                _ = tokio::time::sleep(Duration::from_secs(2)) => {}
                            }
                        }
                    }
                }
            }
        })
    };

    // Main event loop: forward Ably notifications into `drain_notify`, enforce
    // immediate revocation signals, and report transitions.
    if let Some(mut sub) = ably_sub {
        loop {
            tokio::select! {
                _ = runtime_cancel.cancelled() => break,
                event = sub.next() => {
                    match event {
                        Some(AblyEvent::Connected) => {
                            tracing::info!("Ably presence active and subscribed");
                            let _ = api
                                .report_connection_event(&host_id, generation, "ready", None)
                                .await;
                            drain_notify.notify_one();
                        }
                        Some(AblyEvent::Message(msg)) => {
                            if msg.name.as_deref() == Some(ACCESS_REVOKED_EVENT) {
                                tracing::warn!("Access revoked by server; retiring active shells and pipes");
                                let new_perm = shells.retire_active_sessions("access_revoked").await;
                                direct_pipes.lock().await.revoke_all(&runtime_cancel);
                                if let Some(ref pids_dir) = options.pipe_pids_dir {
                                    terminate_active_pipe_hosts(pids_dir);
                                }
                                let updated_caps = supported_capabilities(new_perm.as_deref());
                                *capabilities.write().await = updated_caps.clone();
                                let sync_body = HostRuntimeBody {
                                    installation_id: options.installation_id.clone(),
                                    connection_generation: generation,
                                    host_name: options.host_name.clone(),
                                    app_version: GATEWAY_VERSION.to_string(),
                                    os_version: os_version.clone(),
                                    supported_capabilities: updated_caps,
                                    permissions: permissions.clone(),
                                };
                                if let Err(err) = api.sync_host_state(&host_id, &sync_body).await
                                    && is_fatal_authority(&err)
                                {
                                    *fatal_tx.lock().await = Some(err.to_string());
                                    runtime_cancel.cancel();
                                    break;
                                }
                            } else if msg.name.as_deref() == Some(PIPE_WAKE_EVENT) {
                                match parse_pipe_wake_payload(&msg.data) {
                                    Ok(req) => {
                                        if req.mode != PipeHostMode::Directories && !options.enable_shell {
                                            tracing::warn!(
                                                mode = ?req.mode,
                                                "Rejecting pipeWake because shell execution is disabled"
                                            );
                                            continue;
                                        }
                                        let Some(pipe_cancel) =
                                            direct_pipes.lock().await.try_claim(&req.pipe_id)
                                        else {
                                            continue;
                                        };
                                        let pipes_ref = direct_pipes.clone();
                                        let dirs_ref = directories.clone();
                                        let pipe_id = req.pipe_id.clone();
                                        let mode = req.mode;
                                        tracing::info!(?mode, "Starting direct pipe host");
                                        tokio::spawn(async move {
                                            let outcome = run_pipe_host_with_config(
                                                &req.host_url,
                                                PipeHostConfig {
                                                    mode,
                                                    directories: Some(dirs_ref),
                                                    cancel: pipe_cancel,
                                                    register_pid: false,
                                                },
                                            )
                                            .await;
                                            if let Err(err) = outcome {
                                                tracing::warn!(?mode, error = %err, "Direct pipe host exited with error");
                                            }
                                            pipes_ref.lock().await.finish(&pipe_id);
                                        });
                                    }
                                    Err(err) => {
                                        tracing::warn!(error = %err, "Ignoring invalid pipeWake payload");
                                    }
                                }
                            } else if msg.name.as_deref().is_none()
                                || msg.name.as_deref() == Some(event_name.as_str())
                            {
                                drain_notify.notify_one();
                            }
                        }
                        Some(AblyEvent::Disconnected { reason }) => {
                            tracing::warn!(?reason, "Ably disconnected; waiting for reconnect");
                            let _ = api
                                .report_connection_event(&host_id, generation, "unavailable", None)
                                .await;
                        }
                        Some(AblyEvent::Error { code, message }) => {
                            tracing::error!(code, %message, "Ably terminal error");
                            let _ = api
                                .report_connection_event(&host_id, generation, "unavailable", Some(code))
                                .await;
                            *fatal_tx.lock().await = Some(format!("Realtime error ({code}): {message}"));
                            runtime_cancel.cancel();
                            break;
                        }
                        None => {
                            runtime_cancel.cancel();
                            break;
                        }
                    }
                }
            }
        }
        let _ = sub.close_and_wait().await;
    } else {
        runtime_cancel.cancelled().await;
    }

    // Graceful shutdown: retire shell sessions, stop active pipes, let in-flight command finish, then stop host.
    shells.retire_all("host_stopped").await;
    if let Some(ref pids_dir) = options.pipe_pids_dir {
        terminate_active_pipe_hosts(pids_dir);
    }
    runtime_cancel.cancel();
    if let Some(handle) = heartbeat_handle {
        let _ = handle.await;
    }
    let _ = drain_handle.await;

    if let Err(err) = api.stop_host(&host_id, generation).await {
        tracing::warn!(error = %err, "Failed to report host stop");
    }

    if let Some(fatal) = fatal_tx.lock().await.take() {
        return Err(fatal);
    }
    Ok(())
}

fn record_command_audit(
    audit_path: &Path,
    cmd: &ClaimedCommand,
    outcome: &Result<Value, CommandErrorPayload>,
    duration_ms: u128,
) {
    let ts = Utc::now().to_rfc3339();
    let entry = match outcome {
        Ok(result) => {
            let session = result.get("session");
            json!({
                "ts": ts,
                "commandId": cmd.id,
                "kind": cmd.kind,
                "status": "succeeded",
                "durationMs": duration_ms,
                "sessionId": session.and_then(|s| s.get("id")).and_then(Value::as_str),
                "cwd": session.and_then(|s| s.get("cwd")).and_then(Value::as_str),
                "exitCode": session.and_then(|s| s.get("exitCode")).and_then(Value::as_i64),
                "reason": result.get("reason").and_then(Value::as_str),
            })
        }
        Err(err) => {
            json!({
                "ts": ts,
                "commandId": cmd.id,
                "kind": cmd.kind,
                "status": "failed",
                "durationMs": duration_ms,
                "errorCode": err.code,
            })
        }
    };
    append_audit_entry(audit_path, &entry);
}

pub fn supported_capabilities(shell_permission_id: Option<&str>) -> Vec<String> {
    let mut caps = vec![
        DIRECTORIES_LIST_CAPABILITY.to_string(),
        DIRECTORIES_PIPE_CAPABILITY.to_string(),
    ];
    if let Some(perm_id) = shell_permission_id {
        caps.push(PIPE_DIRECT_CAPABILITY.to_string());
        for &cap in SHELL_CAPABILITIES {
            caps.push(cap.to_string());
        }
        caps.push(format!("shell.permission:{perm_id}"));
    }
    caps
}

async fn register_with_retry(
    api: &ApiClient,
    body: &HostRegisterBody,
    shutdown: &CancellationToken,
) -> Result<Option<HostRegisterResponse>, String> {
    let mut attempt: u32 = 0;
    loop {
        if shutdown.is_cancelled() {
            return Ok(None);
        }
        match api.register_host(body).await {
            Ok(resp) => return Ok(Some(resp)),
            Err(err) if is_fatal_authority(&err) => return Err(err.to_string()),
            Err(err) => {
                attempt = attempt.saturating_add(1);
                let delay_secs = (2u64.saturating_pow(attempt.saturating_sub(1).min(5))).min(60);
                tracing::warn!(attempt, delay_secs, error = %err, "Host registration failed; retrying");
                tokio::select! {
                    _ = shutdown.cancelled() => return Ok(None),
                    _ = tokio::time::sleep(Duration::from_secs(delay_secs)) => {}
                }
            }
        }
    }
}

fn is_fatal_authority(err: &ApiError) -> bool {
    matches!(
        err,
        ApiError::Unauthorized
            | ApiError::Forbidden
            | ApiError::ConnectionInvalid
            | ApiError::UpgradeRequired { .. }
    )
}

async fn execute_command(
    command: &ClaimedCommand,
    claim_started: Instant,
    directories: &DirectoryBrowser,
    shells: &ShellSessions,
) -> Result<Value, CommandErrorPayload> {
    let budget = compute_command_budget(command, claim_started)?;
    if budget.is_zero() {
        return Err(CommandErrorPayload {
            code: "command_timeout".to_string(),
            message: "Operation expired before dispatch".to_string(),
        });
    }

    if command.kind == DIRECTORIES_LIST_CAPABILITY {
        let path = command
            .payload
            .get("path")
            .and_then(Value::as_str)
            .map(str::to_string);
        let dirs = directories.list(path.as_deref());
        return dirs;
    }

    if SHELL_CAPABILITIES.contains(&command.kind.as_str()) {
        return shells
            .execute(&command.kind, command.payload.clone(), budget)
            .await;
    }

    Err(CommandErrorPayload {
        code: "unsupported_command".to_string(),
        message: format!("Unsupported command: {}", command.kind),
    })
}

fn compute_command_budget(
    command: &ClaimedCommand,
    claim_started: Instant,
) -> Result<Duration, CommandErrorPayload> {
    let timeout_ms = command.timeout_ms.unwrap_or(120_000);
    if !(1_000..=120_000).contains(&timeout_ms) {
        return Err(CommandErrorPayload {
            code: "command_timeout".to_string(),
            message: "Claim lacks a valid execution deadline; no action was dispatched".to_string(),
        });
    }
    let created = DateTime::parse_from_rfc3339(&command.created_at)
        .map(|dt| dt.with_timezone(&Utc))
        .map_err(|_| CommandErrorPayload {
            code: "command_timeout".to_string(),
            message: "Claim lacks a valid execution deadline; no action was dispatched".to_string(),
        })?;
    let claimed = command
        .claimed_at
        .as_deref()
        .and_then(|raw| DateTime::parse_from_rfc3339(raw).ok())
        .map(|dt| dt.with_timezone(&Utc))
        .unwrap_or(created);
    if claimed < created {
        return Err(CommandErrorPayload {
            code: "command_timeout".to_string(),
            message: "Claim lacks a valid execution deadline; no action was dispatched".to_string(),
        });
    }
    let elapsed_before_claim = (claimed - created).to_std().unwrap_or(Duration::ZERO);
    let transport = claim_started.elapsed();
    let total = Duration::from_millis(timeout_ms);
    let remaining = total
        .saturating_sub(elapsed_before_claim)
        .saturating_sub(transport);
    let safety_margin = Duration::from_secs(1).min(remaining / 10);
    Ok(remaining.saturating_sub(safety_margin))
}
