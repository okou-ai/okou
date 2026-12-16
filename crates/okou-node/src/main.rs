#[cfg(target_os = "macos")]
mod mac_bundle;

use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::Arc;
use std::time::{Duration, Instant};

use clap::{Parser, Subcommand};
use tokio_util::sync::CancellationToken;

use okou_node::api::{ApiClient, DeviceTokenPoll, HostPermissions, HostRegisterBody, TokenManager};
use okou_node::config::{
    NODE_OAUTH_SCOPE, NODE_VERSION, NodeConfig, config_path, home_dir, os_version_string,
    raise_open_file_limit,
};
use okou_node::instance::{self, Identity, Instance};
use okou_node::manager;
use okou_node::node::iroh::cli::IrohCommand;
use okou_node::runtime::{
    NodeIrohOptions, NodeRuntimeOptions, run_node_service, supported_capabilities,
};
use okou_node::service::{InstallOptions, install_user_service, service_file};

#[derive(Debug, Parser)]
#[command(
    name = "okou-node",
    version = NODE_VERSION,
    about = "Okou device host daemon for Linux and macOS (remote execution, directories, and TCP forwarding)"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    #[cfg(all(target_os = "macos", bundled_node_app))]
    #[command(hide = true)]
    PrepareApp,
    #[command(hide = true)]
    Worker,
    #[command(hide = true)]
    ApplyUpdate { generation: u64 },
    /// Install the latest verified release
    Update {
        /// Show installed and latest versions without updating
        #[arg(long)]
        check: bool,
    },
    /// Forward a local port to one authorized target. Reads the delegation JWT from stdin.
    Pipe {
        #[arg(long)]
        connection_id: uuid::Uuid,
        /// Local port on 127.0.0.1.
        port: u16,
        /// tcp://127.0.0.1:PORT or a service such as svc:fs.
        #[arg(long)]
        target: String,
        /// Trusted issuer to use for ticket verification.
        #[arg(long,default_value=okou_node::config::DEFAULT_API_URL)]
        api_url: String,
    },
    /// Run a Guest-owned ephemeral node without enrolling a permanent host.
    #[command(hide = true)]
    Sandbox { run_id: uuid::Uuid },
    /// Sign in using Clerk OAuth Device Authorization Grant and enroll a per-host credential
    Login {
        /// Override Okou API base URL (default: https://api.okou.ai)
        #[arg(long)]
        api_url: Option<String>,
        /// Override OAuth issuer URL (discovered automatically from API metadata by default)
        #[arg(long)]
        issuer: Option<String>,
        /// Override OAuth client ID (also configurable via OKOU_NODE_CLIENT_ID)
        #[arg(long)]
        client_id: Option<String>,
        /// Optional friendly name shown for this host in Okou
        #[arg(long)]
        name: Option<String>,
    },
    /// Run the node daemon in the foreground
    Run {
        #[arg(long, hide = true)]
        service: bool,
        /// Keep this node private and do not offer team sharing
        #[arg(long)]
        no_shareable: bool,
        /// Record local operations (chat details stay private on shareable nodes)
        #[arg(long)]
        activity_log: bool,
        /// Override Okou API base URL
        #[arg(long)]
        api_url: Option<String>,
        /// Override the displayed host name
        #[arg(long)]
        name: Option<String>,
        /// Opt in to Okou Tunnel v3 (`iroh` QUIC + local `127.0.0.1` bridge; also `OKOU_TUNNEL_V3=1`)
        #[arg(long)]
        enable_tunnel_v3: bool,
        /// Self-hosted `iroh-relay` URLs for Tunnel v3 (repeatable)
        #[arg(long = "iroh-relay")]
        iroh_relays: Vec<String>,
        /// Force Tunnel v3 traffic over configured `iroh-relay` servers only
        #[arg(long)]
        iroh_relay_only: bool,
        /// Additional allowed browser Origins for the local `127.0.0.1` bridge (repeatable)
        #[arg(long = "bridge-origin")]
        bridge_origins: Vec<String>,
        /// Disable the local `127.0.0.1` WebTransport/WebSocket bridge
        #[arg(long)]
        no_bridge: bool,
    },
    /// Native `iroh` QUIC tunnel tools (`serve`, `dial`, `mux`)
    Iroh {
        #[command(subcommand)]
        command: IrohCommand,
    },
    /// Run the resident node as a child of Okou Desktop (NDJSON control on stdin)
    Desktop {
        /// Okou API base URL used to fetch node ticket public keys
        #[arg(long)]
        api_url: Option<String>,
        /// Okou Desktop version reported by `/v1/meta`
        #[arg(long)]
        app_version: String,
        /// Optional Desktop installation ID for Tunnel v3 registration proofs
        #[arg(long)]
        installation_id: Option<String>,
        /// Opt in to Okou Tunnel v3 (`iroh` QUIC + local `127.0.0.1` bridge; also `OKOU_TUNNEL_V3=1`)
        #[arg(long)]
        enable_tunnel_v3: bool,
        /// Self-hosted `iroh-relay` URLs for Tunnel v3 (repeatable)
        #[arg(long = "iroh-relay")]
        iroh_relays: Vec<String>,
        /// Force Tunnel v3 traffic over configured `iroh-relay` servers only
        #[arg(long)]
        iroh_relay_only: bool,
        /// Additional allowed browser Origins for the local `127.0.0.1` bridge (repeatable)
        #[arg(long = "bridge-origin")]
        bridge_origins: Vec<String>,
        /// Disable the local `127.0.0.1` WebTransport/WebSocket bridge
        #[arg(long)]
        no_bridge: bool,
        /// Development and interop tests only: fixed node ID
        #[arg(long, hide = true)]
        dev_node_id: Option<String>,
        /// Development and interop tests only: `{"keys":[{"kid","publicKey"}]}` file
        #[arg(long, hide = true)]
        dev_ticket_keys: Option<PathBuf>,
    },
    /// Install and start a user background service, then verify the connection
    ///
    /// Interactive Linux installs can enable the GDM X11 login screen with sudo.
    /// In Linux containers without a systemd user manager, run in the foreground instead.
    Install {
        /// Write the service definition without enabling or starting it
        #[arg(long)]
        no_start: bool,
        /// Optional friendly name shown for this host in Okou
        #[arg(long)]
        name: Option<String>,
    },
    /// Stop and uninstall the user service, keeping this device enrolled
    Uninstall,
    /// Check the running node and desktop prerequisites
    Doctor {
        /// Repair safe local issues and guide interactive permission setup
        #[arg(long)]
        fix: bool,
    },
    /// Show current login, configuration, and service status
    Status,
    /// Revoke this host's credential on the server and clear local configuration
    Logout,
}

fn main() -> ExitCode {
    // WebRTC enables ring alongside the existing AWS-LC TLS provider.
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let cli = Cli::parse();

    #[cfg(target_os = "macos")]
    if let Command::Run { service, .. } = &cli.command
        && let Err(err) = mac_bundle::start(*service)
    {
        eprintln!("Cannot start signed Okou Node.app: {err}");
        return ExitCode::FAILURE;
    }
    let _ = raise_open_file_limit();
    init_tracing();

    // `desktop` is launched by Okou Desktop and inherits the app's
    // crash reporter exception ports; drop them before spawning any command.
    #[cfg(target_os = "macos")]
    if matches!(cli.command, Command::Desktop { .. })
        && let Err(kern_return) = okou_node::exception_ports::reset_inherited_exception_ports()
    {
        tracing::warn!(
            kern_return,
            "Failed to reset inherited Mach exception ports"
        );
    }

    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(err) => {
            eprintln!("okou-node: failed to start async runtime: {err}");
            return ExitCode::FAILURE;
        }
    };

    match runtime.block_on(dispatch(cli.command)) {
        Ok(code) => code,
        Err(message) => {
            eprintln!("okou-node: {message}");
            ExitCode::FAILURE
        }
    }
}

fn init_tracing() {
    let max_level = std::env::var("RUST_LOG")
        .ok()
        .and_then(|val| val.trim().parse::<tracing::Level>().ok())
        .unwrap_or(tracing::Level::INFO);
    // ICE diagnostics can contain private and public candidate addresses.
    use tracing_subscriber::{filter::Targets, prelude::*};
    let filter = Targets::new()
        .with_default(max_level)
        .with_target("webrtc", tracing::level_filters::LevelFilter::OFF)
        .with_target("dtls", tracing::level_filters::LevelFilter::OFF);
    let _ = tracing_subscriber::registry()
        .with(
            tracing_subscriber::fmt::layer()
                .with_writer(std::io::stderr)
                .with_filter(filter),
        )
        .try_init();
}

async fn dispatch(command: Command) -> Result<ExitCode, String> {
    match command {
        Command::ApplyUpdate { generation } => okou_node::update::apply(Some(generation))
            .await
            .map_err(|e| e.to_string()),
        Command::Update { check } => okou_node::update::command(check)
            .await
            .map_err(|e| e.to_string()),
        #[cfg(all(target_os = "macos", bundled_node_app))]
        Command::PrepareApp => mac_bundle::prepare().map(|_| ()).map_err(|e| e.to_string()),
        Command::Worker => okou_node::node::worker::run()
            .await
            .map_err(|e| e.to_string()),
        Command::Pipe {
            connection_id,
            port,
            target,
            api_url,
        } => okou_node::node::pipe::run(connection_id, port, target, &api_url).await,
        Command::Sandbox { run_id } => okou_node::node::sandbox::run(run_id).await,
        Command::Login {
            api_url,
            issuer,
            client_id,
            name,
        } => run_login(api_url, issuer, client_id, name).await,
        Command::Run {
            service,
            api_url,
            name,
            no_shareable,
            activity_log,
            enable_tunnel_v3,
            iroh_relays,
            iroh_relay_only,
            bridge_origins,
            no_bridge,
        } => {
            okou_node::configure_activity_log(activity_log, !no_shareable);
            let iroh = NodeIrohOptions {
                enabled: enable_tunnel_v3 || NodeIrohOptions::env_enabled(),
                relay_urls: iroh_relays,
                relay_only: iroh_relay_only,
                bridge_origins,
                enable_bridge: !no_bridge,
            };
            run_foreground(api_url, name, !no_shareable, service, iroh).await
        }
        Command::Iroh { command } => okou_node::node::iroh::cli::run(command).await,
        Command::Desktop {
            api_url,
            app_version,
            installation_id,
            enable_tunnel_v3,
            iroh_relays,
            iroh_relay_only,
            bridge_origins,
            no_bridge,
            dev_node_id,
            dev_ticket_keys,
        } => {
            okou_node::node::control::run_desktop_node(
                okou_node::node::control::NodeCommandOptions {
                    api_url,
                    app_version,
                    home: home_dir().unwrap_or_else(|_| PathBuf::from("/")),
                    installation_id,
                    iroh: NodeIrohOptions {
                        enabled: enable_tunnel_v3 || NodeIrohOptions::env_enabled(),
                        relay_urls: iroh_relays,
                        relay_only: iroh_relay_only,
                        bridge_origins,
                        enable_bridge: !no_bridge,
                    },
                    dev_node_id,
                    dev_ticket_keys,
                },
            )
            .await
        }
        Command::Install { name, no_start } => run_install(name, no_start).await,
        Command::Uninstall => run_uninstall(),
        Command::Doctor { fix } => {
            return Ok(match okou_node::doctor::run(fix).await {
                Ok(true) => ExitCode::SUCCESS,
                Ok(false) => ExitCode::FAILURE,
                Err(error) => {
                    eprintln!("Cannot complete diagnostics: {error}");
                    ExitCode::from(2)
                }
            });
        }
        Command::Status => run_status(),
        Command::Logout => run_logout().await,
    }?;
    Ok(ExitCode::SUCCESS)
}

async fn run_login(
    api_url_override: Option<String>,
    issuer_override: Option<String>,
    client_id_override: Option<String>,
    name_override: Option<String>,
) -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let mut cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    if let Some(url) = api_url_override {
        cfg.api_url = url;
    }
    if let Some(name) = name_override {
        cfg.host_name = Some(name);
    }

    let api = ApiClient::new(&cfg.api_url).map_err(|err| err.to_string())?;
    let discovered = api
        .discover_oauth(issuer_override.as_deref(), None)
        .await
        .map_err(|err| format!("Failed to discover OAuth configuration: {err}"))?;

    let client_id = cfg
        .resolved_client_id(client_id_override.as_deref(), &discovered.issuer)
        .ok_or_else(|| {
            format!(
                "No default OAuth client ID is registered for issuer {}. Pass --client-id or set OKOU_NODE_CLIENT_ID.",
                discovered.issuer
            )
        })?;

    let started = api
        .start_device_auth(
            &discovered.device_authorization_endpoint,
            &client_id,
            NODE_OAUTH_SCOPE,
            &discovered.resource,
        )
        .await
        .map_err(|err| format!("Failed to start device login: {err}"))?;

    let display_url = started
        .verification_uri_complete
        .as_deref()
        .unwrap_or(&started.verification_uri);
    println!("Open this URL in your browser to authorize this host:");
    println!("  {display_url}");
    println!("User code: {}", started.user_code);
    println!("Waiting for approval...");

    let mut poll_interval = Duration::from_secs(started.interval.unwrap_or(5).max(2));
    let deadline = Instant::now() + Duration::from_secs(started.expires_in);

    loop {
        if Instant::now() >= deadline {
            return Err("Device login timed out before approval".to_string());
        }
        tokio::time::sleep(poll_interval).await;
        match api
            .poll_device_token(&discovered.token_endpoint, &client_id, &started.device_code)
            .await
            .map_err(|err| err.to_string())?
        {
            DeviceTokenPoll::Pending => continue,
            DeviceTokenPoll::SlowDown => {
                poll_interval += Duration::from_secs(5);
                continue;
            }
            DeviceTokenPoll::Issued(issued) => {
                // Use the short-lived OAuth access token strictly in memory to enroll
                // this host and mint a per-host credential; never write OAuth tokens to disk.
                let enroll_body = HostRegisterBody {
                    installation_id: cfg.installation_id.clone(),
                    liveness_mode: "presence",
                    presence_only: true,
                    host_name: cfg.resolved_host_name(None),
                    app_version: NODE_VERSION.to_string(),
                    os_version: os_version_string(),
                    supported_capabilities: supported_capabilities(),
                    permissions: HostPermissions {
                        accessibility: false,
                        screen_recording: false,
                    },
                    iroh_transport: None,
                };
                let enrolled = api
                    .enroll_host(&issued.access_token, &enroll_body)
                    .await
                    .map_err(|err| format!("Failed to enroll host: {err}"))?;
                cfg.host_id = Some(enrolled.host_id);
                cfg.host_credential = Some(enrolled.host_credential);
                cfg.save(&path).map_err(|err| err.to_string())?;
                println!(
                    "Enrolled host successfully. Per-host credential saved to {}",
                    path.display()
                );
                println!(
                    "Run `okou-node run` to start in the foreground, or `okou-node install` to install and start a background service."
                );
                return Ok(());
            }
            DeviceTokenPoll::Denied(msg) => {
                return Err(format!("Authorization denied: {msg}"));
            }
            DeviceTokenPoll::Expired(msg) => {
                return Err(format!("Device code expired: {msg}"));
            }
        }
    }
}

async fn run_foreground(
    api_url_override: Option<String>,
    name_override: Option<String>,
    shareable: bool,
    service: bool,
    iroh: NodeIrohOptions,
) -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let mut cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let credential = cfg.resolved_credential().ok_or_else(|| {
        "Not enrolled. Run `okou-node login` (or set OKOU_NODE_TOKEN).".to_string()
    })?;
    if let Some(api_url) = api_url_override {
        cfg.api_url = api_url;
    }
    let host_name = cfg.resolved_host_name(name_override.as_deref());
    start_node(path, cfg, credential, host_name, shareable, service, iroh).await
}

async fn start_node(
    path: PathBuf,
    cfg: NodeConfig,
    credential: String,
    host_name: String,
    shareable: bool,
    service: bool,
    iroh: NodeIrohOptions,
) -> Result<(), String> {
    let token_manager =
        Arc::new(TokenManager::static_token(credential).map_err(|err| err.to_string())?);
    let home = home_dir().map_err(|err| err.to_string())?;

    let shutdown = CancellationToken::new();
    let shutdown_for_signals = shutdown.clone();
    tokio::spawn(async move {
        wait_for_shutdown_signal().await;
        tracing::info!("Shutdown signal received; stopping okou-node");
        shutdown_for_signals.cancel();
    });

    #[cfg(target_os = "macos")]
    let exe = mac_bundle::service_executable().map_err(|e| e.to_string())?;
    #[cfg(not(target_os = "macos"))]
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    run_node_service(
        NodeRuntimeOptions {
            config_path: path,
            shareable,
            api_url: cfg.api_url,
            token_manager,
            installation_id: cfg.installation_id,
            host_name,
            home_dir: home,
            ably_host: None,
            ably_rest_host: None,
            iroh,
        },
        shutdown,
        service.then_some(exe),
    )
    .await
}

async fn wait_for_shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sigterm) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sigterm.recv().await;
        } else {
            std::future::pending::<()>().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        () = ctrl_c => {},
        () = terminate => {},
    }
}

fn service_status(
    path: &std::path::Path,
    expected: &Identity,
) -> Result<Option<instance::Status>, String> {
    let Some(state) = instance::status(path).map_err(|e| e.to_string())? else {
        return Ok(None);
    };
    if state.instance == Instance::Foreground {
        return Err("A foreground node is running. Stop it before installing the service.".into());
    }
    if &state.identity != expected {
        return Err("A service is running with a different enrollment or name. Stop the old service before reinstalling. Check `okou-node status`.".into());
    }
    Ok(Some(state))
}

async fn run_install(name: Option<String>, no_start: bool) -> Result<(), String> {
    let home = home_dir().map_err(|err| err.to_string())?;
    let path = config_path().map_err(|e| e.to_string())?;
    let _change = okou_node::update::lifecycle_lock(&path).map_err(|e| e.to_string())?;
    let expected = if no_start {
        None
    } else {
        // A user service does not inherit shell-only configuration overrides.
        if !okou_node::service::default_config(&home, &path) {
            return Err("Custom config path: use `okou-node run` or `install --no-start` and configure the service environment.".into());
        }
        let config = NodeConfig::load_or_default(&path).map_err(|e| e.to_string())?;
        let credential = config
            .host_credential
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or(
                "Run `okou-node login` first. Use `install --no-start` for configuration only.",
            )?;
        let identity = Identity::new(
            &config.api_url,
            &config.installation_id,
            credential,
            config.resolved_host_name(name.as_deref()),
        );
        let previous = service_status(&path, &identity)?;
        println!("✓ Device enrolled: {}", identity.name);
        #[cfg(not(target_os = "macos"))]
        if manager::preflight()? == Instance::Foreground {
            eprintln!(
                "Container detected without a systemd user manager. Starting in the foreground. Keep this terminal open or supervise `okou-node run`."
            );
            okou_node::configure_activity_log(false, true);
            // Use the enrollment checked above, even if the shell overrides the run token.
            let credential = credential.to_owned();
            drop(_change);
            return start_node(
                path,
                config,
                credential,
                identity.name,
                true,
                false,
                NodeIrohOptions::default(),
            )
            .await;
        }
        Some((identity, previous))
    };
    #[cfg(all(target_os = "macos", bundled_node_app))]
    let executable = mac_bundle::install_host().map_err(|e| e.to_string())?;
    #[cfg(not(all(target_os = "macos", bundled_node_app)))]
    let executable = std::env::current_exe()
        .map_err(|err| format!("Failed to locate okou-node binary: {err}"))?;
    let service = service_file(&home).map_err(|e| e.to_string())?;
    #[cfg(target_os = "macos")]
    let session = okou_node::service::LaunchdSession::current(service.name)
        .map_err(|err| format!("Cannot select the launchd session: {err}"))?;
    install_user_service(
        &service,
        #[cfg(target_os = "macos")]
        &home,
        &InstallOptions {
            executable,
            host_name: name,
        },
        #[cfg(target_os = "macos")]
        session,
    )
    .map_err(|err| err.to_string())?;

    let Some((expected, previous)) = expected else {
        println!("Installed service definition at {}", service.path.display());
        return Ok(());
    };
    println!("✓ Background service installed");
    manager::start(
        &service,
        #[cfg(target_os = "macos")]
        session,
    )
    .map_err(|e| {
        format!(
            "Could not start the user service: {e}. Check `{}`.",
            manager::logs(&service)
        )
    })?;
    manager::persistence_hint();

    instance::wait_connected(&path, &expected, previous.as_ref(), NODE_VERSION)
        .await
        .map_err(|e| {
            format!(
                "{e}. Check `okou-node status` and `{}`.",
                manager::logs(&service)
            )
        })?;
    drop(_change);
    println!("✓ Background service running");
    println!("✓ Connected to Okou");
    if !matches!(okou_node::doctor::desktop(&path, true).await, Ok(true)) {
        eprintln!("Desktop setup incomplete. Run okou-node doctor --fix from the local desktop.");
    }
    Ok(())
}

fn run_uninstall() -> Result<(), String> {
    let home = home_dir().map_err(|err| err.to_string())?;
    let service = service_file(&home).map_err(|e| e.to_string())?;
    let _change = okou_node::update::lifecycle_lock(&config_path().map_err(|e| e.to_string())?)
        .map_err(|e| e.to_string())?;
    manager::uninstall(&service)?;
    println!("Uninstalled {}. Device enrollment preserved.", service.name);
    Ok(())
}

fn run_status() -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let home = home_dir().map_err(|err| err.to_string())?;
    let cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let svc_path = service_file(&home).map_err(|err| err.to_string())?.path;

    println!("Version:         {NODE_VERSION}");
    println!(
        "Required updates: {}",
        okou_node::update::allows_required_updates(
            &std::env::current_exe().map_err(|e| e.to_string())?
        )
    );
    println!("Config file:     {}", path.display());
    println!("API URL:         {}", cfg.api_url);
    let state = instance::status(&path).map_err(|e| e.to_string())?;
    let credential = cfg.resolved_credential();
    let active = state.as_ref().filter(|s| {
        credential.as_deref().is_some_and(|token| {
            s.identity.enrollment == Identity::enrollment(&cfg.api_url, &cfg.installation_id, token)
        })
    });
    let name = active.map_or_else(|| cfg.resolved_host_name(None), |s| s.identity.name.clone());
    println!("Host name:       {name}");
    println!("Installation ID: {}", cfg.installation_id);
    if let Some(ref host_id) = cfg.host_id {
        println!("Host ID:         {host_id}");
    }
    println!(
        "Enrolled:        {}",
        if credential.is_some() { "yes" } else { "no" }
    );
    println!(
        "Service file:    {} ({})",
        svc_path.display(),
        if svc_path.try_exists().map_err(|err| err.to_string())? {
            "installed"
        } else {
            "not installed"
        }
    );
    if state.is_some() && active.is_none() {
        println!("Running:         different enrollment (stop the old node and reinstall)");
        println!("Connected:       no");
        return Ok(());
    }
    if let Some(s) = active {
        println!(
            "Runtime version: {}",
            s.version.as_deref().unwrap_or("unknown")
        );
    }
    let mode = match active.map(|s| s.instance) {
        Some(Instance::Foreground) => "foreground",
        Some(Instance::Service) => "background service",
        None => "not detected",
    };
    println!("Running:         {mode}");
    println!(
        "Connected:       {}",
        if active.is_some_and(|s| s.connected) {
            "yes"
        } else {
            "no"
        }
    );
    Ok(())
}

async fn run_logout() -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let mut cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    if let (Some(host_id), Some(credential)) = (cfg.host_id.clone(), cfg.resolved_credential()) {
        let tokens =
            Arc::new(TokenManager::static_token(credential).map_err(|err| err.to_string())?);
        if let Ok(api) = ApiClient::with_token_manager(&cfg.api_url, tokens) {
            if let Err(err) = api.revoke_host(&host_id).await {
                eprintln!(
                    "Warning: failed to revoke host credential on server ({err}); clearing local config anyway"
                );
            } else {
                println!("Revoked host credential on server for host {host_id}");
            }
        }
    }
    cfg.clear_credentials();
    cfg.save(&path).map_err(|err| err.to_string())?;
    println!("Cleared saved credentials in {}", path.display());
    Ok(())
}
