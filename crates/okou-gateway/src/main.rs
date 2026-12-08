use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::Arc;
use std::time::{Duration, Instant};

use clap::{Parser, Subcommand};
use tokio_util::sync::CancellationToken;

use okou_gateway::api::{
    ApiClient, DeviceTokenPoll, OAuthRefreshConfig, TokenManager, now_unix_secs,
};
use okou_gateway::config::{
    GATEWAY_OAUTH_SCOPE, GATEWAY_VERSION, GatewayConfig, config_path, home_dir,
};
use okou_gateway::pipe_host::{daemonize_before_runtime, run_pipe_host};
use okou_gateway::runtime::{GatewayRuntimeOptions, run_gateway};
use okou_gateway::service::{
    InstallOptions, install_user_service, service_file_path, uninstall_user_service,
};

#[derive(Debug, Parser)]
#[command(
    name = "okou-gateway",
    version = GATEWAY_VERSION,
    about = "Okou device host daemon for Linux and macOS (Desktop Shell, directories, and built-in pipe host)"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    /// Sign in using Clerk OAuth Device Authorization Grant and save scoped host credentials
    Login {
        /// Override Okou API base URL (default: https://api.okou.ai)
        #[arg(long)]
        api_url: Option<String>,
        /// Override OAuth issuer URL (discovered automatically from API metadata by default)
        #[arg(long)]
        issuer: Option<String>,
        /// Override OAuth client ID (also configurable via OKOU_GATEWAY_CLIENT_ID)
        #[arg(long)]
        client_id: Option<String>,
        /// Optional friendly name shown for this host in Okou
        #[arg(long)]
        name: Option<String>,
    },
    /// Run the gateway daemon in the foreground
    Run {
        /// Override Okou API base URL
        #[arg(long)]
        api_url: Option<String>,
        /// Override the displayed host name
        #[arg(long)]
        name: Option<String>,
        /// Disable Desktop Shell commands (advertise only directory listing)
        #[arg(long)]
        no_shell: bool,
    },
    /// Serve the host end of an `okou pipe` relay connection (loopback targets only)
    PipeHost {
        /// Presigned WebSocket URL issued by Okou API
        pipe_url: String,
        /// Detach into a background session (`setsid`) before connecting
        #[arg(long)]
        daemonize: bool,
        /// Log file path used when `--daemonize` is set
        #[arg(long)]
        log: Option<PathBuf>,
    },
    /// Install a user background service (systemd on Linux, launchd on macOS)
    Install {
        /// Optional friendly name shown for this host in Okou
        #[arg(long)]
        name: Option<String>,
        /// Disable Desktop Shell commands in the installed service
        #[arg(long)]
        no_shell: bool,
    },
    /// Remove the installed user background service definition
    Uninstall,
    /// Show current login, configuration, and service status
    Status,
    /// Remove saved desktop-host credentials from local configuration
    Logout,
}

fn main() -> ExitCode {
    let cli = Cli::parse();

    // Handle `--daemonize` before creating the Tokio runtime because `fork()`
    // must run while the process is single-threaded.
    if let Command::PipeHost {
        daemonize: true,
        ref log,
        ..
    } = cli.command
    {
        match daemonize_before_runtime(log.as_deref()) {
            Ok(true) => return ExitCode::SUCCESS,
            Ok(false) => {}
            Err(err) => {
                eprintln!("okou-gateway pipe-host: failed to daemonize: {err}");
                return ExitCode::FAILURE;
            }
        }
    }

    init_tracing();

    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(err) => {
            eprintln!("okou-gateway: failed to start async runtime: {err}");
            return ExitCode::FAILURE;
        }
    };

    match runtime.block_on(dispatch(cli.command)) {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("okou-gateway: {message}");
            ExitCode::FAILURE
        }
    }
}

fn init_tracing() {
    let max_level = std::env::var("RUST_LOG")
        .ok()
        .and_then(|val| val.trim().parse::<tracing::Level>().ok())
        .unwrap_or(tracing::Level::INFO);
    let _ = tracing_subscriber::fmt()
        .with_max_level(max_level)
        .with_writer(std::io::stderr)
        .try_init();
}

async fn dispatch(command: Command) -> Result<(), String> {
    match command {
        Command::Login {
            api_url,
            issuer,
            client_id,
            name,
        } => run_login(api_url, issuer, client_id, name).await,
        Command::Run {
            api_url,
            name,
            no_shell,
        } => run_foreground(api_url, name, no_shell).await,
        Command::PipeHost { pipe_url, .. } => {
            let reason = run_pipe_host(&pipe_url).await?;
            tracing::info!(%reason, "Pipe host exited");
            Ok(())
        }
        Command::Install { name, no_shell } => run_install(name, no_shell),
        Command::Uninstall => run_uninstall(),
        Command::Status => run_status(),
        Command::Logout => run_logout(),
    }
}

async fn run_login(
    api_url_override: Option<String>,
    issuer_override: Option<String>,
    client_id_override: Option<String>,
    name_override: Option<String>,
) -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let mut cfg = GatewayConfig::load_or_default(&path).map_err(|err| err.to_string())?;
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
                "No default OAuth client ID is registered for issuer {}. Pass --client-id or set OKOU_GATEWAY_CLIENT_ID.",
                discovered.issuer
            )
        })?;

    let started = api
        .start_device_auth(
            &discovered.device_authorization_endpoint,
            &client_id,
            GATEWAY_OAUTH_SCOPE,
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
                cfg.token = Some(issued.access_token);
                cfg.refresh_token = issued.refresh_token;
                cfg.expires_at = issued
                    .expires_in
                    .map(|secs| now_unix_secs().saturating_add(secs));
                cfg.oauth_issuer = Some(discovered.issuer);
                cfg.oauth_token_endpoint = Some(discovered.token_endpoint);
                cfg.oauth_client_id = Some(client_id);
                cfg.oauth_resource = Some(discovered.resource);
                cfg.save(&path).map_err(|err| err.to_string())?;
                println!(
                    "Signed in successfully. Credentials saved to {}",
                    path.display()
                );
                println!(
                    "Run `okou-gateway run` to start in the foreground, or `okou-gateway install` to configure a background service."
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
    no_shell: bool,
) -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let cfg = GatewayConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let env_token = std::env::var("OKOU_GATEWAY_TOKEN")
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty());
    let token_manager = if let Some(static_tok) = env_token {
        Arc::new(TokenManager::static_token(static_tok).map_err(|err| err.to_string())?)
    } else {
        let token = cfg.resolved_token().ok_or_else(|| {
            "Not signed in. Run `okou-gateway login` (or set OKOU_GATEWAY_TOKEN).".to_string()
        })?;
        let refresh_config = match (
            cfg.oauth_token_endpoint.clone(),
            cfg.oauth_client_id.clone(),
        ) {
            (Some(token_endpoint), Some(client_id)) => Some(OAuthRefreshConfig {
                token_endpoint,
                client_id,
                resource: cfg.oauth_resource.clone(),
            }),
            _ => None,
        };
        Arc::new(
            TokenManager::from_config(
                token,
                cfg.refresh_token.clone(),
                cfg.expires_at,
                refresh_config,
                Some(path.clone()),
            )
            .map_err(|err| err.to_string())?,
        )
    };
    let api_url = api_url_override.unwrap_or_else(|| cfg.api_url.clone());
    let host_name = cfg.resolved_host_name(name_override.as_deref());
    let home = home_dir().map_err(|err| err.to_string())?;
    let gateway_bin = std::env::current_exe().ok();

    let shutdown = CancellationToken::new();
    let shutdown_for_signals = shutdown.clone();
    tokio::spawn(async move {
        wait_for_shutdown_signal().await;
        tracing::info!("Shutdown signal received; stopping okou-gateway");
        shutdown_for_signals.cancel();
    });

    run_gateway(
        GatewayRuntimeOptions {
            api_url,
            token_manager,
            installation_id: cfg.installation_id,
            host_name,
            home_dir: home,
            gateway_bin,
            enable_shell: !no_shell,
            ably_host: None,
            ably_rest_host: None,
        },
        shutdown,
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

fn run_install(name: Option<String>, no_shell: bool) -> Result<(), String> {
    let home = home_dir().map_err(|err| err.to_string())?;
    let executable = std::env::current_exe()
        .map_err(|err| format!("Failed to locate okou-gateway binary: {err}"))?;
    let path = install_user_service(
        &home,
        &InstallOptions {
            executable,
            host_name: name,
            no_shell,
        },
    )
    .map_err(|err| err.to_string())?;

    println!("Installed service definition at {}", path.display());
    #[cfg(target_os = "macos")]
    {
        println!("Start it with:");
        println!("  launchctl load -w {}", path.display());
    }
    #[cfg(not(target_os = "macos"))]
    {
        println!("Enable and start it with:");
        println!("  systemctl --user daemon-reload");
        println!("  systemctl --user enable --now okou-gateway");
        println!("Optional (keep running after logout on headless servers):");
        println!("  loginctl enable-linger \"$USER\"");
    }
    Ok(())
}

fn run_uninstall() -> Result<(), String> {
    let home = home_dir().map_err(|err| err.to_string())?;
    match uninstall_user_service(&home).map_err(|err| err.to_string())? {
        Some(path) => {
            println!("Removed {}", path.display());
            #[cfg(not(target_os = "macos"))]
            println!("Run `systemctl --user daemon-reload` to refresh systemd.");
        }
        None => {
            println!("No user service definition found.");
        }
    }
    Ok(())
}

fn run_status() -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let home = home_dir().map_err(|err| err.to_string())?;
    let cfg = GatewayConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let svc_path = service_file_path(&home);

    println!("Version:         {GATEWAY_VERSION}");
    println!("Config file:     {}", path.display());
    println!("API URL:         {}", cfg.api_url);
    println!("Host name:       {}", cfg.resolved_host_name(None));
    println!("Installation ID: {}", cfg.installation_id);
    println!(
        "Signed in:       {}",
        if cfg.resolved_token().is_some() {
            "yes"
        } else {
            "no"
        }
    );
    println!(
        "Service file:    {} ({})",
        svc_path.display(),
        if svc_path.exists() {
            "installed"
        } else {
            "not installed"
        }
    );
    Ok(())
}

fn run_logout() -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let mut cfg = GatewayConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    cfg.clear_credentials();
    cfg.save(&path).map_err(|err| err.to_string())?;
    println!("Cleared saved credentials in {}", path.display());
    Ok(())
}
