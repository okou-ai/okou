mod dialer;
mod setup;
use okou_node::terminal::{print_chat_hint, tr};
use setup::command;
use std::io::IsTerminal;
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
    NODE_OAUTH_SCOPE, NODE_VERSION, NodeConfig, config_path, home_dir, migrate_config_path,
    os_version_string, raise_open_file_limit,
};
use okou_node::instance::{self, Identity, Instance};
use okou_node::manager;
use okou_node::node::files::transfer::tree;
use okou_node::node::iroh::cli::IrohCommand;
use okou_node::runtime::{NodeRuntimeOptions, run_node_service, supported_capabilities};
use okou_node::service::{InstallOptions, install_user_service, service_file};

#[derive(Debug, Parser)]
#[command(
    name = "okou-node",
    version = NODE_VERSION,
    about = "Okou device host and outbound Agent client for Linux and macOS"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    /// Trust the public key displayed in Agent sessions for this computer.
    AgentPair {
        connection: uuid::Uuid,
        browser_key: String,
        /// Withdraw this browser's directory access.
        #[arg(long)]
        revoke: bool,
    },
    #[command(flatten)]
    Dialer(dialer::Command),
    #[command(name = "__fs", hide = true)]
    FileTransfer {
        socket: PathBuf,
        direction: tree::Direction,
        local: PathBuf,
        remote: String,
        reason: String,
        #[arg(long)]
        stats: bool,
    },
    #[cfg(all(target_os = "macos", bundled_node_app))]
    #[command(hide = true)]
    PrepareApp,
    #[command(hide = true)]
    ProbeUpdate,
    #[command(hide = true)]
    ApplyUpdate { generation: u64 },
    /// Install the latest verified release
    Update {
        /// Show installed and latest versions without updating
        #[arg(long)]
        check: bool,
    },
    /// Run a Guest-owned ephemeral node without enrolling a permanent host.
    #[command(hide = true)]
    Sandbox { run_id: uuid::Uuid },
    /// Connect this computer and choose how to run Okou
    Setup,
    /// Sign in and add this computer to your account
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
        /// Record local operations (chat details stay private on shareable nodes)
        #[arg(long)]
        activity_log: bool,
        /// Override Okou API base URL
        #[arg(long)]
        api_url: Option<String>,
        /// Override the displayed host name
        #[arg(long)]
        name: Option<String>,
    },
    /// Native `iroh` QUIC tunnel tools (`serve`, `dial`, `mux`)
    Iroh {
        #[command(subcommand)]
        command: IrohCommand,
    },
    /// Run agent-desktop on a connected device, or serve Okou Desktop
    Desktop {
        #[arg(
            required_unless_present = "app_version",
            conflicts_with = "app_version"
        )]
        device: Option<String>,
        /// Isolated agent-desktop session on the remote device
        #[arg(long, requires = "device", conflicts_with = "app_version")]
        session: Option<String>,
        #[arg(
            trailing_var_arg = true,
            allow_hyphen_values = true,
            requires = "device"
        )]
        args: Vec<String>,
        /// Okou API base URL used to fetch node ticket public keys
        #[arg(long)]
        api_url: Option<String>,
        /// Okou Desktop version reported by `/v1/meta`
        #[arg(long)]
        app_version: Option<String>,
        /// Optional Desktop installation ID for Tunnel v3 registration proofs
        #[arg(long)]
        installation_id: Option<String>,
        /// Ask the Desktop host to fetch ticket public keys for a protected preview.
        #[arg(long, conflicts_with_all = ["api_url", "dev_ticket_keys"])]
        host_ticket_keys: bool,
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
        /// Offer optional GDM X11 pre-login access on Linux (requires sudo)
        #[cfg(target_os = "linux")]
        #[arg(long, conflicts_with = "no_start")]
        login_screen: bool,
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
    Status {
        /// Include identifiers, configuration and service paths
        #[arg(long)]
        verbose: bool,
    },
    /// Revoke this host's credential on the server and clear local configuration
    Logout,
}

#[cfg(target_os = "macos")]
#[global_allocator]
static ALLOCATOR: okou_node::allocator::MmapThresholdAllocator =
    okou_node::allocator::MmapThresholdAllocator;

#[cfg(all(target_os = "linux", target_env = "gnu"))]
fn configure_allocator() {
    // Keep glibc from dynamically inflating M_MMAP_THRESHOLD up to 32 MiB after
    // transient multi-megabyte transfer buffers, which otherwise strands freed
    // blocks inside per-thread arenas across Tokio workers.
    const MMAP_THRESHOLD: libc::c_int = 128 * 1024;
    // SAFETY: mallopt is valid at process startup before spawning threads, and
    // setting M_MMAP_THRESHOLD disables glibc's dynamic threshold adjustment.
    unsafe {
        libc::mallopt(libc::M_MMAP_THRESHOLD, MMAP_THRESHOLD);
    }
}

fn main() -> ExitCode {
    #[cfg(all(target_os = "linux", target_env = "gnu"))]
    configure_allocator();
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    #[cfg(target_os = "macos")]
    if let Some(origin) = std::env::args()
        .nth(1)
        .filter(|arg| arg.starts_with("chrome-extension://"))
    {
        return match okou_node::node::chrome::relay(&origin) {
            Ok(()) => ExitCode::SUCCESS,
            Err(_) => ExitCode::FAILURE,
        };
    }
    let cli = Cli::parse();

    #[cfg(target_os = "macos")]
    if let Command::Run { service, .. } = &cli.command
        && let Err(err) = mac_bundle::start(*service)
    {
        eprintln!("Cannot start signed Okou Node.app: {err}");
        return ExitCode::FAILURE;
    }
    let _ = raise_open_file_limit();
    init_tracing(matches!(
        cli.command,
        Command::Run { service: false, .. } | Command::Setup | Command::Install { .. }
    ));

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

fn init_tracing(quiet: bool) {
    use tracing_subscriber::{filter::Targets, prelude::*};
    let filter = Targets::new().with_default(if quiet {
        tracing::Level::WARN
    } else {
        tracing::Level::INFO
    });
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
        Command::AgentPair {
            connection,
            browser_key,
            revoke,
        } => okou_node::node::pair_agent_browser(connection, &browser_key, revoke)
            .map_err(|err| err.to_string()),
        Command::Dialer(remote) => return dialer::run(remote).await,
        Command::FileTransfer {
            socket,
            direction,
            local,
            remote,
            reason,
            stats,
        } => {
            let start = Instant::now();
            // Drop private download stages on SIGINT/SIGTERM just as on an I/O error.
            let result = tokio::select! {
                () = wait_for_shutdown_signal() => return Err("Transfer cancelled. The destination may be partial.".into()),
                result = tree::via_daemon(&socket, direction, &local, &remote, &reason) => result
                    .map_err(|err| format!("Transfer failed. The destination may be partial. {err}"))?,
            };
            if stats {
                let elapsed = start.elapsed();
                println!(
                    "{}",
                    serde_json::json!({
                        "elapsedMs": elapsed.as_millis(),
                        "bytes": result.bytes,
                        "files": result.files,
                        "skipped": result.skipped,
                        "batches": result.batches,
                        "payloadBytes": result.payload_bytes,
                        "manifestFrames": result.manifest_frames,
                        "manifestWindows": result.manifest_windows,
                        "comparisonBatches": result.comparison_batches,
                        "controlBytes": result.control_bytes,
                        "bytesPerSecond": result.bytes as f64 / elapsed.as_secs_f64(),
                    })
                );
            }
            Ok(())
        }
        Command::ApplyUpdate { generation } => okou_node::update::apply(Some(generation))
            .await
            .map_err(|e| e.to_string()),
        Command::Update { check } => okou_node::update::command(check)
            .await
            .map_err(|e| e.to_string()),
        #[cfg(all(target_os = "macos", bundled_node_app))]
        Command::PrepareApp => mac_bundle::prepare().map(|_| ()).map_err(|e| e.to_string()),
        // Run through runtime initialization before the updater promotes this binary.
        Command::ProbeUpdate => {
            #[cfg(all(target_os = "macos", bundled_node_app))]
            tokio::task::spawn_blocking(mac_bundle::verify_bundled_app)
                .await
                .map_err(|e| e.to_string())?
                .map_err(|e| e.to_string())?;
            println!("{NODE_VERSION}");
            Ok(())
        }
        Command::Sandbox { run_id } => okou_node::node::sandbox::run(run_id).await,
        Command::Setup => setup::run().await,
        Command::Login {
            api_url,
            issuer,
            client_id,
            name,
        } => run_login(api_url, issuer, client_id, name, false).await,
        Command::Run {
            service,
            api_url,
            name,
            activity_log,
        } => {
            okou_node::configure_activity_log(activity_log, true);
            run_foreground(api_url, name, service).await
        }
        Command::Iroh { command } => okou_node::node::iroh::cli::run(command).await,
        Command::Desktop {
            device: Some(name),
            args,
            session,
            ..
        } => return dialer::desktop(name, session, args).await,
        Command::Desktop {
            device: None,
            session: _,
            args: _,
            api_url,
            app_version,
            installation_id,
            dev_node_id,
            dev_ticket_keys,
            host_ticket_keys,
        } => {
            okou_node::node::control::run_desktop_node(
                okou_node::node::control::NodeCommandOptions {
                    api_url,
                    app_version: app_version.ok_or("Missing --app-version")?,
                    home: home_dir().unwrap_or_else(|_| PathBuf::from("/")),
                    installation_id,
                    dev_node_id,
                    dev_ticket_keys,
                    host_ticket_keys,
                },
            )
            .await
        }
        Command::Install {
            name,
            no_start,
            #[cfg(target_os = "linux")]
            login_screen,
        } => {
            let mode = InstallMode::Manual { no_start };
            #[cfg(target_os = "linux")]
            let mode = if login_screen {
                InstallMode::LoginScreen
            } else {
                mode
            };
            run_install(name, mode).await
        }
        Command::Uninstall => run_uninstall(),
        Command::Doctor { fix } => {
            setup::check_path(fix);
            return Ok(match okou_node::doctor::run(fix).await {
                Ok(true) => ExitCode::SUCCESS,
                Ok(false) => ExitCode::FAILURE,
                Err(error) => {
                    eprintln!("Cannot complete diagnostics: {error}");
                    ExitCode::from(2)
                }
            });
        }
        Command::Status { verbose } => run_status(if verbose || !std::io::stdout().is_terminal() {
            StatusOutput::Detailed
        } else {
            StatusOutput::Summary
        }),
        Command::Logout => run_logout().await,
    }?;
    Ok(ExitCode::SUCCESS)
}

fn login_expired() -> String {
    format!(
        "{} {} login",
        tr(
            "Your code expired. To try again, run:",
            "验证码已过期，请重新运行："
        ),
        command()
    )
}

async fn run_login(
    api_url_override: Option<String>,
    issuer_override: Option<String>,
    client_id_override: Option<String>,
    name_override: Option<String>,
    guided: bool,
) -> Result<(), String> {
    let path = migrate_config_path().map_err(|err| err.to_string())?;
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
        .map_err(|err| {
            format!(
                "{} ({err})",
                tr(
                    "Couldn’t reach sign-in. Check your connection and try again.",
                    "无法连接登录服务，请检查网络后重试。"
                )
            )
        })?;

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
        .map_err(|err| {
            format!(
                "{} ({err})",
                tr(
                    "Couldn’t start sign-in. Please try again.",
                    "无法开始登录，请重试。"
                )
            )
        })?;

    let display_url = started
        .verification_uri_complete
        .as_deref()
        .unwrap_or(&started.verification_uri);
    let deadline = Instant::now() + Duration::from_secs(started.expires_in);
    println!("{}", tr("Connect this computer to Okou", "连接这台电脑"));
    println!(
        "{}",
        tr(
            "Only approve your own request. People you grant shell access can run commands and read files as this user.",
            "请只批准你本人发起的请求。获得终端权限的人可以用当前账号执行命令和读取文件。"
        )
    );
    setup::offer_browser(display_url);
    println!(
        "{}\n  {display_url}",
        tr("Open this link to sign in:", "请打开下方链接登录 Okou：")
    );
    println!("{} {}", tr("Your code:", "验证码："), started.user_code);
    println!("{}", tr("Waiting for approval…", "等待你确认连接…"));

    let mut poll_interval = Duration::from_secs(started.interval.unwrap_or(5).max(2));
    loop {
        if Instant::now() >= deadline {
            return Err(login_expired());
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
                    has_local_agent_session: None,
                    installation_id: cfg.installation_id.clone(),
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
                    .map_err(|err| {
                        format!(
                            "{} ({err})",
                            tr(
                                "Signed in, but couldn’t add this computer. Please try again.",
                                "已登录，但无法添加这台电脑，请重试。"
                            )
                        )
                    })?;
                cfg.connection_id = Some(enrolled.connection_id);
                cfg.host_credential = Some(enrolled.host_credential);
                cfg.save(&path).map_err(|err| err.to_string())?;
                println!("{}", tr("✓ Signed in", "✓ 登录成功"));
                println!(
                    "✓ {} {}",
                    enroll_body.host_name,
                    tr("added to your Okou account", "已添加到你的 Okou 账号")
                );
                if !guided {
                    println!(
                        "{} {} install",
                        tr("To run in the background:", "在后台运行，请执行："),
                        command()
                    );
                }
                return Ok(());
            }
            DeviceTokenPoll::Denied(_) => {
                return Err(tr(
                    "Connection canceled. This request was declined.",
                    "已拒绝授权，连接已取消。",
                )
                .into());
            }
            DeviceTokenPoll::Expired(_) => {
                return Err(login_expired());
            }
        }
    }
}

fn sign_in_first() -> String {
    format!(
        "{} {} login",
        tr("Sign in first. Run:", "请先登录，运行："),
        command()
    )
}

async fn run_foreground(
    api_url_override: Option<String>,
    name_override: Option<String>,
    service: bool,
) -> Result<(), String> {
    let path = migrate_config_path().map_err(|err| err.to_string())?;
    let mut cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let credential = cfg.resolved_credential().ok_or_else(sign_in_first)?;
    if let Some(api_url) = api_url_override {
        cfg.api_url = api_url;
    }
    let host_name = cfg.resolved_host_name(name_override.as_deref());
    start_node(path, cfg, credential, host_name, service).await
}

async fn start_node(
    path: PathBuf,
    cfg: NodeConfig,
    credential: String,
    host_name: String,
    service: bool,
) -> Result<(), String> {
    if !service {
        println!(
            "{}",
            tr(
                "Keep this terminal open. Press Ctrl+C to stop Okou.",
                "请保持终端开启，按 Ctrl+C 停止 Okou。"
            )
        );
    }
    let token_manager = Arc::new(if service && NodeConfig::credential_override().is_none() {
        TokenManager::saved_service_token(credential, path.clone())
    } else {
        TokenManager::static_token(credential).map_err(|err| err.to_string())?
    });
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
            api_url: cfg.api_url,
            token_manager,
            installation_id: cfg.installation_id,
            host_name,
            home_dir: home,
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
        return Err(tr(
            "A foreground node is running. Press Ctrl+C in its terminal before installing.",
            "Okou 正在另一个终端运行，请先在那里按 Ctrl+C。",
        )
        .into());
    }
    if &state.identity != expected {
        return Err("A service is running with a different enrollment or name. Stop the old service before reinstalling. Check `okou-node status`.".into());
    }
    Ok(Some(state))
}

enum InstallMode {
    Guided,
    Manual {
        no_start: bool,
    },
    #[cfg(target_os = "linux")]
    LoginScreen,
}

async fn run_install(name: Option<String>, mode: InstallMode) -> Result<(), String> {
    let home = home_dir().map_err(|err| err.to_string())?;
    let path = migrate_config_path().map_err(|e| e.to_string())?;
    let _change = okou_node::update::lifecycle_lock(&path).map_err(|e| e.to_string())?;
    let expected = if matches!(mode, InstallMode::Manual { no_start: true }) {
        None
    } else {
        // A user service does not inherit shell-only configuration overrides.
        if !okou_node::service::default_config(&home, &path) {
            return Err("Custom config path: use `okou-node run` or `install --no-start` and configure the service environment.".into());
        }
        let config = NodeConfig::load_or_default(&path).map_err(|e| e.to_string())?;
        let credential = config.saved_credential().ok_or_else(sign_in_first)?;
        let identity = Identity::new(
            &config.api_url,
            &config.installation_id,
            credential,
            config.resolved_host_name(name.as_deref()),
        );
        let previous = service_status(&path, &identity)?;

        #[cfg(not(target_os = "macos"))]
        if manager::preflight().map_err(|e| {
            if std::io::stdout().is_terminal() {
                format!(
                    "{} {} run",
                    tr(
                        "Background services are unavailable. To run in this terminal:",
                        "无法启动后台服务。如需在此终端运行，请执行："
                    ),
                    command()
                )
            } else {
                e
            }
        })? == Instance::Foreground
        {
            eprintln!(
                "{}",
                tr(
                    "This container has no background service manager. Starting in the foreground.",
                    "当前容器不支持后台服务，将在此终端中运行。"
                )
            );
            if matches!(mode, InstallMode::Guided) {
                setup::check_path(true);
            }
            okou_node::configure_activity_log(false, true);
            // Use the enrollment checked above, even if the shell overrides the run token.
            let credential = credential.to_owned();
            drop(_change);
            return start_node(path, config, credential, identity.name, false).await;
        }
        Some((identity, previous, config.api_url))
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

    let Some((expected, previous, api_url)) = expected else {
        println!("Installed service definition at {}", service.path.display());
        return Ok(());
    };
    println!("{}", tr("Connecting to Okou…", "正在连接 Okou…"));
    manager::start(
        &service,
        #[cfg(target_os = "linux")]
        matches!(mode, InstallMode::LoginScreen),
        #[cfg(target_os = "macos")]
        session,
    )
    .map_err(|e| {
        format!(
            "{} {} doctor. {e}. {}",
            tr(
                "Couldn’t start Okou in the background. Run:",
                "无法在后台启动 Okou，请运行："
            ),
            command(),
            manager::logs(&service)
        )
    })?;

    instance::wait_connected(&path, &expected, previous.as_ref(), NODE_VERSION)
        .await
        .map_err(|e| {
            format!(
                "{} {} status. {e}. {}",
                tr(
                    "Couldn’t confirm the connection. Check your network and run:",
                    "尚未确认连接，请检查网络并运行："
                ),
                command(),
                manager::logs(&service)
            )
        })?;
    drop(_change);
    println!("{}", tr("✓ Running in the background", "✓ 已在后台运行"));
    println!("✓ {} {}", expected.name, tr("is online", "已上线"));
    print_chat_hint(&expected.name, &api_url);
    let persists = manager::persistence_hint();
    setup::offer_desktop(&path).await;
    if matches!(mode, InstallMode::Guided) {
        setup::check_path(true);
    }
    if persists || !okou_node::terminal::remote_session() {
        println!(
            "{}",
            tr("You can close this terminal now.", "现在可以关闭终端了。")
        );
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

enum StatusOutput {
    Setup,
    Summary,
    Detailed,
}

fn run_status(output: StatusOutput) -> Result<(), String> {
    let path = config_path().map_err(|err| err.to_string())?;
    let home = home_dir().map_err(|err| err.to_string())?;
    let cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    let svc_path = service_file(&home).map_err(|err| err.to_string())?.path;

    let state = instance::status(&path).map_err(|e| e.to_string())?;
    let credential = cfg.resolved_credential();
    let active = state.as_ref().filter(|s| {
        credential.as_deref().is_some_and(|token| {
            s.identity.enrollment == Identity::enrollment(&cfg.api_url, &cfg.installation_id, token)
        })
    });
    let name = active.map_or_else(|| cfg.resolved_host_name(None), |s| s.identity.name.clone());
    if !matches!(output, StatusOutput::Detailed) {
        let connection = if state.is_some() && active.is_none() {
            tr(
                "Different account or configuration. Check status --verbose.",
                "账号或配置不匹配，请查看 status --verbose。",
            )
        } else if credential.is_none() {
            tr("Signed out", "未登录")
        } else if active.is_some_and(|s| s.connected) {
            tr("Online", "在线")
        } else {
            tr("Offline", "离线")
        };
        let mode = match state.as_ref().map(|s| s.instance) {
            Some(Instance::Service) => tr("Background", "后台运行"),
            Some(Instance::Foreground) => tr("Foreground", "前台运行"),
            None => tr("Stopped", "已停止"),
        };
        let version = state.as_ref().map_or(NODE_VERSION, |s| s.version.as_str());
        println!("{name} · {connection} · {mode} · v{version}");
        if credential.is_none() {
            println!("{}", sign_in_first());
        } else if active.is_none_or(|s| !s.connected) {
            println!("{} doctor", command());
        } else if matches!(output, StatusOutput::Setup) {
            print_chat_hint(&name, &cfg.api_url);
        }
        return Ok(());
    }
    println!("Version:         {NODE_VERSION}");
    println!("Config file:     {}", path.display());
    println!("API URL:         {}", cfg.api_url);
    println!("Host name:       {name}");
    println!("Installation ID: {}", cfg.installation_id);
    if let Some(ref connection_id) = cfg.connection_id {
        println!("Connection ID:   {connection_id}");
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
        println!("Runtime version: {}", s.version);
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
    let path = migrate_config_path().map_err(|err| err.to_string())?;
    let mut cfg = NodeConfig::load_or_default(&path).map_err(|err| err.to_string())?;
    if let (Some(connection_id), Some(credential)) =
        (cfg.connection_id.clone(), cfg.resolved_credential())
    {
        let tokens =
            Arc::new(TokenManager::static_token(credential).map_err(|err| err.to_string())?);
        if let Ok(api) = ApiClient::with_token_manager(&cfg.api_url, tokens) {
            if let Err(err) = api.revoke_host(&connection_id).await {
                eprintln!(
                    "Warning: failed to revoke host credential on server ({err}); clearing local config anyway"
                );
            } else {
                println!("Revoked host credential on server for connection {connection_id}");
            }
        }
    }
    cfg.clear_credentials();
    cfg.save(&path).map_err(|err| err.to_string())?;
    println!("Cleared saved credentials in {}", path.display());
    Ok(())
}
