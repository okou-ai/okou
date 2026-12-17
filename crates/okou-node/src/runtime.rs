use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use tokio_util::sync::CancellationToken;

use crate::api::{
    ApiClient, ApiError, HostPermissions, HostRegisterBody, HostRegisterResponse, TokenManager,
};
use crate::config::{NODE_VERSION, os_version_string};
use crate::directories::DirectoryBrowser;
use crate::instance::{Identity, Instance, RunningNode};
use crate::node::NODE_TUNNEL_CAPABILITY;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::ticket::TicketKeys;
use crate::node::wake::WakeDispatcher;

const SHUTDOWN_DRAIN: Duration = Duration::from_secs(1);
/// Lets cancelled exec streams finish SIGTERM → SIGKILL before the process exits.
const EXEC_TERMINATION_GRACE: Duration = Duration::from_millis(2500);

pub struct NodeRuntimeOptions {
    pub config_path: PathBuf,
    pub shareable: bool,
    pub api_url: String,
    pub token_manager: Arc<TokenManager>,
    pub installation_id: String,
    pub host_name: String,
    pub home_dir: PathBuf,
}

pub async fn run_node(
    options: NodeRuntimeOptions,
    shutdown: CancellationToken,
) -> Result<(), String> {
    run_node_service(options, shutdown, None).await
}

pub async fn run_node_service(
    options: NodeRuntimeOptions,
    shutdown: CancellationToken,
    service: Option<PathBuf>,
) -> Result<(), String> {
    let instance = if service.is_some() {
        Instance::Service
    } else {
        Instance::Foreground
    };
    let identity = Identity::new(
        &options.api_url,
        &options.installation_id,
        &options
            .token_manager
            .bearer_token()
            .await
            .map_err(|err| err.to_string())?,
        options.host_name.clone(),
    );
    let running = RunningNode::acquire(&options.config_path, instance, &identity)
        .map_err(|err| format!("Cannot start node: {err}"))?;
    let api = ApiClient::with_token_manager(&options.api_url, options.token_manager.clone())
        .map_err(|err| err.to_string())?;

    let directories = Arc::new(DirectoryBrowser::new(options.home_dir.clone()));

    let node = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: TicketKeys::from_api(&options.api_url),
        directories: directories.clone(),
        node_id: None,
    });

    let mut capabilities = supported_capabilities();
    if let Some(exe) = &service
        && crate::update::supports_remote_update(&options.config_path, exe)
    {
        capabilities.push("node.update.v1".into());
    }
    #[cfg(target_os = "linux")]
    if crate::node::screen::greeter_socket().is_some() || crate::doctor::linux::session().is_some()
    {
        node.native_screen.send_replace(true);
        capabilities.push("node.screen.v2".to_string());
    }
    if options.shareable {
        capabilities.push("node.team.v1".to_string());
        capabilities.push("node.webrtc.managed.v1".to_string());
    }
    let os_version = os_version_string();
    #[cfg(not(target_os = "macos"))]
    let permissions = HostPermissions {
        accessibility: false,
        screen_recording: false,
    };

    #[cfg(target_os = "macos")]
    let permissions = {
        if let Err(error) = crate::doctor::mac::register_host().await {
            tracing::warn!(%error, "Cannot register Okou Node.app with Launch Services");
        }
        refresh_screen(&node, &mut capabilities).await
    };
    let diagnostics = match crate::doctor::listen(&options.config_path, node.clone()) {
        Ok(task) => Some(tokio_util::task::AbortOnDropHandle::new(task)),
        Err(err) => {
            tracing::warn!(%err, "Service diagnostics unavailable");
            None
        }
    };

    let register_body = HostRegisterBody {
        installation_id: options.installation_id.clone(),
        liveness_mode: "presence",
        presence_only: true,
        host_name: options.host_name.clone(),
        app_version: NODE_VERSION.to_string(),
        os_version: os_version.clone(),
        supported_capabilities: capabilities.clone(),
        permissions: permissions.clone(),
    };

    let registration =
        register_with_retry(&api, &register_body, &shutdown, service.as_deref()).await;
    let registration = match registration {
        Ok(registration) => registration,
        Err(err) => {
            node.shutdown();
            return Err(err);
        }
    };
    let Some(registration) = registration else {
        node.shutdown();
        return Ok(());
    };

    let host_id = registration.host_id.clone();
    node.update_state(|state| state.node_id = Some(host_id.clone()));
    let generation = registration.connection_generation;

    tracing::info!(
        host_id = %host_id,
        generation,
        host_name = %options.host_name,
        "okou-node registered"
    );

    let fatal_tx = Arc::new(tokio::sync::Mutex::new(Option::<String>::None));
    let runtime_cancel = shutdown.child_token();

    if !registration.rendezvous {
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Err("Registration did not enable Node rendezvous".into());
    }
    if shutdown.is_cancelled() {
        node.shutdown();
        let _ = api.stop_host(&host_id, generation).await;
        return Ok(());
    }

    // A request lives only as long as this registration. Foreground nodes
    // have no service manager to restart them and never advertise updates.
    let update_requested = Arc::new(tokio::sync::Notify::new());
    let updates = service.map(|exe| {
        let requests = update_requested.clone();
        let config = options.config_path.clone();
        let stop = runtime_cancel.clone();
        tokio::spawn(async move {
            tokio::select! {
                _ = stop.cancelled() => {}
                result = crate::update::supervise(exe, config, requests) => if let Err(error) = result {
                    tracing::warn!(%error, "Node updates unavailable");
                }
            }
        })
    });

    #[cfg(target_os = "macos")]
    let state_task = {
        use crate::api::HostRuntimeBody;
        let api = api.clone();
        let node = node.clone();
        let host_id = host_id.clone();
        let cancel = runtime_cancel.clone();
        let fatal = fatal_tx.clone();
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(15));
            let mut initial = capabilities.clone();
            initial.push("node.rendezvous.v1".into());
            let mut published = (initial, permissions);
            loop {
                tokio::select! {
                    _ = cancel.cancelled() => break,
                    _ = interval.tick() => {}
                }
                let mut caps = capabilities.clone();
                let permissions = refresh_screen(&node, &mut caps).await;
                caps.push("node.rendezvous.v1".into());
                if published.0 == caps && published.1 == permissions {
                    continue;
                }
                let body = HostRuntimeBody {
                    installation_id: options.installation_id.clone(),
                    connection_generation: generation,
                    host_name: options.host_name.clone(),
                    app_version: node.node_version(),
                    os_version: os_version.clone(),
                    supported_capabilities: caps,
                    permissions,
                };
                match api.publish_state(&host_id, &body).await {
                    Ok(_) => published = (body.supported_capabilities, body.permissions),
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal.lock().await = Some(err.to_string());
                        cancel.cancel();
                        break;
                    }
                    Err(err) => tracing::warn!(error = %err, "Publishing host state failed"),
                }
            }
        })
    };

    // A generation uses one control transport for both wakes and revocation.
    let mut wakes = WakeDispatcher::new(node.clone(), options.shareable);
    {
        let serve = async {
            let mut delay = 1;
            loop {
                match api.rendezvous(&host_id, generation).await {
                    Ok(credentials) => {
                        let mut connection =
                            crate::node::rendezvous::Connection::start(credentials);
                        loop {
                            match connection.next(&node, &mut wakes, true).await {
                                "ready" => {
                                    delay = 1;
                                    let _ = running.set_connected(true);
                                }
                                "updateRequested" => update_requested.notify_one(),
                                "disconnected" => {
                                    let _ = running.set_connected(false);
                                    break;
                                }
                                _ => {}
                            }
                        }
                    }
                    Err(err) if is_fatal_authority(&err) => {
                        *fatal_tx.lock().await = Some(err.to_string());
                        break;
                    }
                    Err(_) => {}
                }
                tokio::time::sleep(Duration::from_secs(delay)).await;
                delay = (delay * 2).min(30);
            }
        };
        tokio::select! {
            () = runtime_cancel.cancelled() => {},
            () = serve => {},
        }
        let _ = running.set_connected(false);
    }

    drop(diagnostics);
    runtime_cancel.cancel();
    if let Some(updates) = updates {
        let _ = updates.await;
    }
    // Graceful shutdown: drain active sessions, stop active pipes, and report host stop.
    node.send_goaway("shutdown");
    if node.has_active_sessions() {
        let deadline = tokio::time::Instant::now() + SHUTDOWN_DRAIN;
        while node.has_active_sessions() && tokio::time::Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    }
    node.shutdown();
    wakes.drain_and_abort(EXEC_TERMINATION_GRACE).await;
    #[cfg(target_os = "macos")]
    let _ = state_task.await;

    if let Err(err) = api.stop_host(&host_id, generation).await {
        tracing::warn!(error = %err, "Failed to report host stop");
    }

    if let Some(fatal) = fatal_tx.lock().await.take() {
        return Err(fatal);
    }
    Ok(())
}

#[cfg(target_os = "macos")]
async fn refresh_screen(node: &NodeContext, capabilities: &mut Vec<String>) -> HostPermissions {
    let state = crate::doctor::mac::screen().await.unwrap_or_default();
    state.update(&node.native_screen);
    capabilities.retain(|key| key != "node.screen.v2");
    if state.available() {
        capabilities.push("node.screen.v2".into());
    }
    HostPermissions {
        accessibility: state.accessibility,
        screen_recording: state.recording,
    }
}

pub fn supported_capabilities() -> Vec<String> {
    vec![
        NODE_TUNNEL_CAPABILITY.to_string(),
        "node.webrtc.v1".to_string(),
        "node.webrtc.trickle.v1".to_string(),
        "node.delegate.v1".to_string(),
        "node.terminal.v1".to_string(),
        "node.resources.v1".to_string(),
        "node.service.v1".to_string(),
    ]
}

async fn register_with_retry(
    api: &ApiClient,
    body: &HostRegisterBody,
    shutdown: &CancellationToken,
    service: Option<&std::path::Path>,
) -> Result<Option<HostRegisterResponse>, String> {
    let mut attempt: u32 = 0;
    loop {
        if shutdown.is_cancelled() {
            return Ok(None);
        }
        match api.register_host(body).await {
            Ok(resp) => return Ok(Some(resp)),
            Err(err) if is_fatal_authority(&err) => {
                if let (
                    Some(exe),
                    ApiError::UpgradeRequired {
                        minimum_supported_version,
                    },
                ) = (service, &err)
                    && let Err(error) =
                        crate::update::required(exe, minimum_supported_version).await
                {
                    tracing::warn!(%error, "Required node update failed");
                }
                return Err(err.to_string());
            }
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
