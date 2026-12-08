use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use ably_subscriber::{Event as AblyEvent, SubscribeConfig};
use chrono::{DateTime, Utc};
use serde_json::Value;
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::api::{
    ApiClient, ApiError, ClaimedCommand, CommandErrorPayload, CompleteCommandBody, HostPermissions,
    HostRegisterBody, HostRegisterResponse, HostRuntimeBody,
};
use crate::config::{GATEWAY_VERSION, os_version_string};
use crate::directories::{DIRECTORIES_LIST_CAPABILITY, DirectoryBrowser};
use crate::shell::{SHELL_CAPABILITIES, ShellSessions};

pub struct GatewayRuntimeOptions {
    pub api_url: String,
    pub token: String,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
    pub gateway_bin: Option<PathBuf>,
    pub enable_shell: bool,
    pub ably_host: Option<String>,
    pub ably_rest_host: Option<String>,
}

pub async fn run_gateway(
    options: GatewayRuntimeOptions,
    shutdown: CancellationToken,
) -> Result<(), String> {
    let api = ApiClient::new(&options.api_url).map_err(|err| err.to_string())?;
    let shell_permission_id = if options.enable_shell {
        Some(Uuid::new_v4().to_string())
    } else {
        None
    };

    let directories = Arc::new(DirectoryBrowser::new(options.home_dir.clone()));
    let shells = ShellSessions::new(
        options.home_dir.clone(),
        options.gateway_bin.clone(),
        shell_permission_id.clone(),
    );

    let capabilities = supported_capabilities(shell_permission_id.as_deref());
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
        supported_capabilities: capabilities.clone(),
        permissions: permissions.clone(),
    };

    let registration = register_with_retry(&api, &options.token, &register_body, &shutdown).await?;
    let Some(registration) = registration else {
        shells.retire_all("host_stopped").await;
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

    // Start Ably presence + command notification subscription.
    let mut ably_sub = {
        let api_for_token = api.clone();
        let token_for_ably = options.token.clone();
        let host_id_for_ably = host_id.clone();
        let mut config = SubscribeConfig::new(
            Box::new(move || {
                let api = api_for_token.clone();
                let token = token_for_ably.clone();
                let host_id = host_id_for_ably.clone();
                Box::pin(async move {
                    api.fetch_realtime_token(&token, &host_id, generation)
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
        let _ = api.stop_host(&options.token, &host_id, generation).await;
        return Ok(());
    }

    // Trigger an initial drain so commands queued before attach are claimed promptly.
    drain_notify.notify_one();

    // Optional heartbeat fallback when server is not in presence mode, or when
    // Ably failed to connect initially.
    let heartbeat_handle = if !uses_presence || ably_sub.is_none() {
        let api_hb = api.clone();
        let token_hb = options.token.clone();
        let host_id_hb = host_id.clone();
        let runtime_body = HostRuntimeBody {
            installation_id: options.installation_id.clone(),
            connection_generation: generation,
            host_name: options.host_name.clone(),
            app_version: GATEWAY_VERSION.to_string(),
            os_version: os_version.clone(),
            supported_capabilities: capabilities.clone(),
            permissions: permissions.clone(),
        };
        let drain_hb = drain_notify.clone();
        let cancel_hb = runtime_cancel.clone();
        let fatal_hb = fatal_tx.clone();
        Some(tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            loop {
                tokio::select! {
                    _ = cancel_hb.cancelled() => break,
                    _ = interval.tick() => {
                        match api_hb.heartbeat_host(&token_hb, &host_id_hb, &runtime_body).await {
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
        let token_drain = options.token.clone();
        let host_id_drain = host_id.clone();
        let caps_drain = capabilities.clone();
        let dirs_drain = directories.clone();
        let shells_drain = shells.clone();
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
                    match api_drain
                        .claim_next_command(&token_drain, &host_id_drain, generation, &caps_drain)
                        .await
                    {
                        Ok(resp) if resp.status == "idle" => break,
                        Ok(resp) => {
                            let Some(cmd) = resp.command else {
                                break;
                            };
                            let outcome =
                                execute_command(&cmd, claim_started, &dirs_drain, &shells_drain)
                                    .await;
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
                                .complete_command(
                                    &token_drain,
                                    &host_id_drain,
                                    &cmd.id,
                                    &complete_body,
                                )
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

    // Main event loop: forward Ably notifications into `drain_notify` and report transitions.
    if let Some(mut sub) = ably_sub {
        loop {
            tokio::select! {
                _ = runtime_cancel.cancelled() => break,
                event = sub.next() => {
                    match event {
                        Some(AblyEvent::Connected) => {
                            tracing::info!("Ably presence active and subscribed");
                            let _ = api
                                .report_connection_event(&options.token, &host_id, generation, "ready", None)
                                .await;
                            drain_notify.notify_one();
                        }
                        Some(AblyEvent::Message(msg)) => {
                            if msg.name.as_deref().is_none()
                                || msg.name.as_deref() == Some(event_name.as_str())
                            {
                                drain_notify.notify_one();
                            }
                        }
                        Some(AblyEvent::Disconnected { reason }) => {
                            tracing::warn!(?reason, "Ably disconnected; waiting for reconnect");
                            let _ = api
                                .report_connection_event(&options.token, &host_id, generation, "unavailable", None)
                                .await;
                        }
                        Some(AblyEvent::Error { code, message }) => {
                            tracing::error!(code, %message, "Ably terminal error");
                            let _ = api
                                .report_connection_event(&options.token, &host_id, generation, "unavailable", Some(code))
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

    // Graceful shutdown: retire shell sessions, let any in-flight command finish, then stop host.
    shells.retire_all("host_stopped").await;
    runtime_cancel.cancel();
    if let Some(handle) = heartbeat_handle {
        let _ = handle.await;
    }
    let _ = drain_handle.await;

    if let Err(err) = api.stop_host(&options.token, &host_id, generation).await {
        tracing::warn!(error = %err, "Failed to report host stop");
    }

    if let Some(fatal) = fatal_tx.lock().await.take() {
        return Err(fatal);
    }
    Ok(())
}

pub fn supported_capabilities(shell_permission_id: Option<&str>) -> Vec<String> {
    let mut caps = vec![DIRECTORIES_LIST_CAPABILITY.to_string()];
    if let Some(perm_id) = shell_permission_id {
        for &cap in SHELL_CAPABILITIES {
            caps.push(cap.to_string());
        }
        caps.push(format!("shell.permission:{perm_id}"));
    }
    caps
}

async fn register_with_retry(
    api: &ApiClient,
    token: &str,
    body: &HostRegisterBody,
    shutdown: &CancellationToken,
) -> Result<Option<HostRegisterResponse>, String> {
    let mut attempt: u32 = 0;
    loop {
        if shutdown.is_cancelled() {
            return Ok(None);
        }
        match api.register_host(token, body).await {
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
