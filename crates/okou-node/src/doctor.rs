//! Local diagnostics. Desktop probes must run in the service session, never
//! under the terminal's privacy grants or display environment.
use crate::terminal::{ask, local_desktop, tr};
use std::fs::{self, File};
use std::io;
use std::os::unix::fs::{FileTypeExt, MetadataExt, PermissionsExt};
use std::path::Path;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{UnixListener, UnixStream};
use tokio::process::Command;
use tokio::time::timeout;

use crate::config::{
    NODE_VERSION, NodeConfig, config_path, home_dir, migrate_config_path, open_private_config,
};
use crate::instance::{self, Identity, Instance};
use crate::node::context::NodeContext;
use crate::service::{ServiceFile, service_file};

#[cfg(target_os = "linux")]
pub(crate) mod linux;
#[cfg(any(target_os = "macos", test))]
pub(crate) mod mac;

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
enum Request {
    Inspect = 0,
    Guide = 1,
    Recheck = 2,
}

#[derive(Default, Serialize, Deserialize)]
pub(crate) struct Report {
    lines: Vec<String>,
    issues: usize,
    guide: bool,
    headless: bool,
}

impl Report {
    fn line(&mut self, state: &str, item: &str, detail: &str) {
        self.lines.push(format!("{state:7} {item:20} {detail}"));
    }

    fn issue(&mut self, item: &str, detail: &str) {
        self.issues += 1;
        self.line("ACTION", item, detail);
    }

    fn print(&self) {
        for line in &self.lines {
            println!("{line}");
        }
    }
}

async fn output(command: &mut Command) -> io::Result<String> {
    let result = timeout(
        Duration::from_secs(6),
        command.stdin(Stdio::null()).kill_on_drop(true).output(),
    )
    .await??;
    if !result.status.success() {
        return Err(io::Error::other("probe failed"));
    }
    Ok(String::from_utf8_lossy(&result.stdout).trim().to_owned())
}

fn uid() -> u32 {
    // SAFETY: getuid has no arguments or preconditions.
    unsafe { libc::getuid() }
}

async fn serve(mut client: UnixStream, node: &NodeContext) -> io::Result<()> {
    if client.peer_cred()?.uid() != uid() {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    let request = match timeout(Duration::from_secs(1), client.read_u8()).await?? {
        0 => Request::Inspect,
        1 => Request::Guide,
        2 => Request::Recheck,
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    let mut report = Report::default();
    report.line("OK", "Runtime", NODE_VERSION);
    report.line(
        "INFO",
        "Host",
        if node.desktop_version.is_some() {
            "Okou.app (embedded)"
        } else {
            "Standalone okou-node"
        },
    );
    #[cfg(target_os = "linux")]
    {
        if request == Request::Guide {
            return Err(io::ErrorKind::Unsupported.into());
        }
        linux::probe(&mut report).await;
    }
    #[cfg(target_os = "macos")]
    {
        mac::probe(
            &mut report,
            request,
            &node.native_screen,
            node.desktop_version.is_some(),
            node.screen_check.get(),
        )
        .await;
    }
    client.write_all(&serde_json::to_vec(&report)?).await
}

// Avoid replacing an active endpoint or an unrelated file.
pub(crate) fn listen(
    config: &Path,
    node: Arc<NodeContext>,
) -> io::Result<tokio::task::JoinHandle<()>> {
    let path = config.with_added_extension("doctor");
    if let Ok(meta) = fs::symlink_metadata(&path) {
        if !meta.file_type().is_socket() || meta.uid() != uid() {
            return Err(io::ErrorKind::AlreadyExists.into());
        }
        match std::os::unix::net::UnixStream::connect(&path) {
            Ok(_) => return Err(io::ErrorKind::AddrInUse.into()),
            Err(error) if error.kind() == io::ErrorKind::ConnectionRefused => (),
            Err(error) => return Err(error),
        }
        fs::remove_file(&path)?;
    }
    let listener = UnixListener::bind(&path)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    Ok(tokio::spawn(async move {
        while let Ok((client, _)) = listener.accept().await {
            let _ = timeout(Duration::from_secs(20), serve(client, &node)).await;
        }
    }))
}

async fn query(path: &Path, request: Request) -> io::Result<Report> {
    let mut client = UnixStream::connect(path.with_added_extension("doctor")).await?;
    if client.peer_cred()?.uid() != uid() {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    client.write_u8(request as u8).await?;
    let mut bytes = Vec::new();
    client.take(32768).read_to_end(&mut bytes).await?;
    Ok(serde_json::from_slice(&bytes)?)
}

pub async fn desktop(path: &Path, fix: bool, verbose: bool) -> io::Result<bool> {
    let request = if fix && cfg!(target_os = "macos") {
        Request::Recheck
    } else {
        Request::Inspect
    };
    let mut report = timeout(Duration::from_secs(22), query(path, request)).await??;
    #[cfg(all(target_os = "macos", bundled_node_app))]
    if report.guide
        && path != embedded_path(&home_dir()?)
        && instance::status(path)?.is_some_and(|state| state.instance == Instance::Service)
    {
        mac::check_launch_agent(&mut report).await?;
    }
    #[cfg(target_os = "linux")]
    if report.headless && linux::session().is_some() {
        report.issue(
            "Service display",
            "The service has no display. Start okou-node run from the graphical session or refresh the systemd user service environment.",
        );
    }
    if verbose {
        report.print();
    }
    if fix
        && report.guide
        && local_desktop()
        && ask(
            tr(
                "Allow Okou Node to guide Accessibility and Screen Recording setup? This enables desktop access for authorized users.",
                "要为 Okou Node 开启辅助功能和屏幕录制吗？获得桌面权限的人将能查看和操作这台 Mac。",
            ),
            false,
        )?
    {
        let guided = timeout(Duration::from_secs(22), query(path, Request::Guide)).await??;
        if verbose {
            guided.print();
        }
        if guided.issues == 0 {
            return Ok(true);
        }
        if verbose {
            println!(
                "{}",
                tr(
                    "After reviewing System Settings press Return to recheck, or Ctrl-D to skip.",
                    "检查完系统设置后按回车重新检查，或按 Ctrl-D 跳过。"
                )
            );
        } else {
            println!(
                "{}",
                tr(
                    "In System Settings, enable Accessibility and Screen Recording for Okou Node.app, then press Return to recheck or Ctrl-D to skip.",
                    "请在系统设置中为 Okou Node.app 开启辅助功能和屏幕录制，按回车重新检查，或按 Ctrl-D 跳过。"
                )
            );
        }
        if io::stdin().read_line(&mut String::new())? > 0 {
            report = timeout(Duration::from_secs(22), query(path, Request::Recheck)).await??;
            if verbose {
                report.print();
            }
        }
    }
    Ok(report.issues == 0)
}

fn check_mode(file: &File, fix: bool, report: &mut Report) -> io::Result<()> {
    let meta = file.metadata()?;
    if meta.mode() & 0o777 != 0o600 {
        if !fix {
            report.issue(
                "Config permissions",
                "Expected 0600. Run okou-node doctor --fix.",
            );
            return Ok(());
        }
        file.set_permissions(fs::Permissions::from_mode(0o600))?;
        if file.metadata()?.mode() & 0o777 != 0o600 {
            return Err(io::Error::other("Could not verify config permissions"));
        }
        report.line("FIXED", "Config permissions", "0600");
    } else {
        report.line("OK", "Config permissions", "0600");
    }
    Ok(())
}

async fn recover(service: &ServiceFile) -> io::Result<bool> {
    #[cfg(target_os = "linux")]
    return linux::recover(service).await;
    #[cfg(target_os = "macos")]
    return mac::recover(service).await;
}

async fn connectivity(api: &str, report: &mut Report) {
    let Ok(url) = crate::config::validate_https_or_loopback(api, "API") else {
        report.issue("API", "Invalid URL. Check the configured API endpoint.");
        return;
    };
    let Ok(client) = reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    else {
        report.issue("Network", "Cannot initialize TLS.");
        return;
    };
    match client.head(url).send().await {
        Ok(response) if response.status().is_server_error() => {
            report.issue("API", "Server error. Check the API service.")
        }
        Ok(_) => report.line(
            "OK",
            "API transport",
            "Reachable. Check realtime connectivity and service logs.",
        ),
        Err(_) => report.issue(
            "API transport",
            "Check DNS, TLS certificates and proxy settings.",
        ),
    }
}

#[cfg(target_os = "macos")]
pub(crate) fn embedded_path(home: &Path) -> std::path::PathBuf {
    home.join("Library/Caches/ai.okou.desktop")
}

pub async fn run(fix: bool) -> io::Result<bool> {
    let hooks_ok = check_local_agent_hooks(fix).await?;
    #[cfg(target_os = "macos")]
    {
        let embedded = embedded_path(&home_dir()?);
        if embedded.with_added_extension("doctor").exists() {
            match desktop(&embedded, fix, true).await {
                Ok(ready) => {
                    if !config_path()?.exists() && instance::status(&config_path()?)?.is_none() {
                        return Ok(ready && hooks_ok);
                    }
                    return Ok(standalone(fix).await? && ready && hooks_ok);
                }
                Err(err) if err.kind() == io::ErrorKind::ConnectionRefused => (),
                Err(err) => return Err(err),
            }
        }
    }
    Ok(standalone(fix).await? && hooks_ok)
}

async fn check_local_agent_hooks(fix: bool) -> io::Result<bool> {
    use crate::local_agent::{Harness, HookInstallStatus, hooks};

    let home = home_dir()?;
    let mut report = Report::default();
    let hooks = if fix {
        hooks::install_hooks(&home).await
    } else {
        hooks::inspect_hooks(&home).await
    };
    for (harness, note) in &hooks.notes {
        report.line("FIXED", harness.as_str(), note);
    }

    for (harness, label, status) in [
        (Harness::Claude, "Claude hooks", hooks.health.claude),
        (Harness::Codex, "Codex hooks", hooks.health.codex),
        (
            Harness::Antigravity,
            "Antigravity hooks",
            hooks.health.antigravity,
        ),
    ] {
        if let Some((_, problem)) = hooks.problems.iter().find(|(known, _)| *known == harness) {
            report.issue(label, problem);
            continue;
        }
        match status {
            HookInstallStatus::Ready => report.line("OK", label, "Installed"),
            HookInstallStatus::CliNotFound => report.line("SKIP", label, "CLI not installed"),
            HookInstallStatus::Missing => report.issue(
                label,
                "Not installed. Run okou-node doctor --fix to enable Local panel status and approvals.",
            ),
            HookInstallStatus::Outdated => report.issue(
                label,
                "Outdated command path. Run okou-node doctor --fix to update.",
            ),
            HookInstallStatus::Untrusted => report.issue(
                label,
                "Not yet trusted by Codex. Run okou-node doctor --fix or approve on next codex start.",
            ),
        }
    }
    report.print();
    Ok(report.issues == 0)
}

async fn standalone(fix: bool) -> io::Result<bool> {
    let path = if fix {
        migrate_config_path()?
    } else {
        config_path()?
    };
    let mut report = Report::default();
    println!("Okou Node {NODE_VERSION}");
    let config = if let Some((file, config)) = open_private_config(&path)? {
        check_mode(&file, fix, &mut report)?;
        config
    } else {
        NodeConfig::default()
    };
    let home = home_dir()?;
    let service = service_file(&home)?;
    let installed = service.path.is_file();
    let mut active = instance::status(&path)?;
    let credential = config.resolved_credential();
    if credential.is_none() {
        report.issue("Enrollment", "Run okou-node login.");
    } else {
        report.line("OK", "Enrollment", "Credential present");
    }
    let standard = crate::service::default_config(&home, &path);
    if fix
        && installed
        && standard
        && active.is_none()
        && credential.is_some()
        && credential == config.host_credential
        && recover(&service).await?
    {
        let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
        loop {
            active = instance::status(&path)?;
            if active.as_ref().is_some_and(|s| s.connected)
                || tokio::time::Instant::now() >= deadline
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
    }
    let Some(state) = active else {
        report.issue(
            "Runtime",
            if installed {
                "Stopped. Check the user service or run okou-node doctor --fix."
            } else {
                "After login run okou-node install or okou-node run."
            },
        );
        report.line("SKIP", "Desktop", "No live service session to check.");
        report.print();
        return Ok(false);
    };
    if !credential.is_some_and(|c| {
        state.identity.enrollment
            == Identity::enrollment(&config.api_url, &config.installation_id, &c)
    }) {
        report.issue(
            "Runtime",
            "Different enrollment. Check okou-node status before changing the service.",
        );
        report.print();
        return Ok(false);
    }
    match state.instance {
        Instance::Foreground => report.line(
            "OK",
            "Process",
            "Plain run (foreground or externally supervised)",
        ),
        Instance::Service if installed => report.line("OK", "Process", "Background service"),
        Instance::Service => report.issue(
            "Service",
            "Running without a service definition. Check okou-node install.",
        ),
    }
    if state.connected {
        report.line("OK", "Connection", "Online");
    } else {
        report.issue(
            "Connection",
            &format!("Offline. Check {}", crate::manager::logs(&service)),
        );
        connectivity(&config.api_url, &mut report).await;
    }
    report.print();
    match desktop(&path, fix, true).await {
        Ok(ready) => Ok(ready && report.issues == 0),
        Err(err)
            if matches!(
                err.kind(),
                io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
            ) =>
        {
            Err(io::Error::new(
                err.kind(),
                "No live diagnostic endpoint. Desktop permissions are unknown. Update the running Node and restart it when idle, then run okou-node doctor.",
            ))
        }
        Err(err) => Err(io::Error::new(
            err.kind(),
            format!(
                "Cannot inspect the running Node ({err}). Check its version and restart it after updating."
            ),
        )),
    }
}
