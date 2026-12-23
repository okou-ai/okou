//! The node always runs in the caller's user domain.
#[cfg(target_os = "linux")]
mod gdm;
#[cfg(any(target_os = "macos", test))]
mod launchd;
use std::process::Command;

use crate::service::ServiceFile;

fn user_id() -> String {
    // SAFETY: getuid has no preconditions.
    unsafe { libc::getuid() }.to_string()
}

fn checked(cmd: &mut Command) -> Result<String, String> {
    let output = cmd.output().map_err(|e| format!("{cmd:?}: {e}"))?;
    if !output.status.success() {
        return Err(format!(
            "{cmd:?} ({}): {}",
            output.status,
            String::from_utf8_lossy(&output.stderr).trim()
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_owned())
}

#[cfg(not(target_os = "macos"))]
mod platform {
    use super::*;
    use crate::instance::Instance;

    #[cfg(target_os = "linux")]
    fn in_container() -> bool {
        if ["container", "KUBERNETES_SERVICE_HOST"]
            .iter()
            .any(|key| std::env::var_os(key).is_some_and(|value| !value.is_empty()))
        {
            return true;
        }

        // Minimal container images often ship neither systemctl nor systemd-detect-virt.
        match Command::new("systemd-detect-virt")
            .arg("--container")
            .output()
        {
            // systemd also classifies WSL as a container.
            Ok(output) => output.status.success() && output.stdout.trim_ascii() != b"wsl",
            Err(_) => [
                "/.dockerenv",
                "/run/.containerenv",
                "/run/systemd/container",
            ]
            .iter()
            .any(|path| std::path::Path::new(path).exists()),
        }
    }

    fn systemctl(args: &[&str]) -> Result<String, String> {
        checked(Command::new("systemctl").arg("--user").args(args))
    }

    pub fn preflight() -> Result<Instance, String> {
        match systemctl(&["show", "--property=Version", "--value"]) {
            Ok(_) => Ok(Instance::Service),
            #[cfg(target_os = "linux")]
            Err(_) if in_container() => Ok(Instance::Foreground),
            Err(e) => Err(format!(
                "No usable systemd user manager: {e}. Run `okou-node run` in the foreground or use your process supervisor."
            )),
        }
    }

    pub fn start(
        service: &ServiceFile,
        #[cfg(target_os = "linux")] login_screen: bool,
    ) -> Result<(), String> {
        systemctl(&["daemon-reload"])?;
        #[cfg(target_os = "linux")]
        let greeter = login_screen && super::gdm::offer();
        systemctl(&["enable", service.name])?;
        restart(service)?;
        #[cfg(target_os = "linux")]
        if greeter {
            println!("✓ X11 login screen enabled");
        }
        Ok(())
    }

    pub fn restart(service: &ServiceFile) -> Result<(), String> {
        systemctl(&["restart", service.name])?;
        Ok(())
    }

    pub fn uninstall(service: &ServiceFile) -> Result<(), String> {
        if !service.path.try_exists().map_err(|e| e.to_string())? {
            // A manually removed file can leave a loaded unit behind.
            let state = systemctl(&["show", service.name, "--property=ActiveState", "--value"])?;
            if state != "inactive" && state != "failed" {
                systemctl(&["stop", service.name])?;
            }
        } else {
            systemctl(&["disable", "--now", service.name])?;
        }
        super::remove_definition(service)?;
        systemctl(&["daemon-reload"])?;
        Ok(())
    }

    // The updater must outlive the service cgroup it restarts.
    pub(super) fn schedule(exe: &std::path::Path, args: &[&str]) -> Result<(), String> {
        checked(
            Command::new("systemd-run")
                .args(["--user", "--collect", "--quiet", "--"])
                .arg(exe)
                .args(args),
        )?;
        Ok(())
    }

    pub fn persistence_hint() -> bool {
        match checked(Command::new("loginctl").args([
            "show-user",
            &user_id(),
            "--property=Linger",
            "--value",
        ]))
        .as_deref()
        {
            Ok("yes") => return true,
            #[cfg(target_os = "linux")]
            Ok("no") if crate::terminal::interactive() => eprintln!(
                "{}",
                crate::terminal::tr(
                    "Okou may stop when you sign out of Linux. Closing this terminal may also end an SSH session.",
                    "退出 Linux 账号后，Okou 可能会停止。关闭终端也可能结束 SSH 会话。"
                )
            ),
            #[cfg(target_os = "linux")]
            _ if crate::terminal::interactive() => eprintln!(
                "{}",
                crate::terminal::tr(
                    "Couldn’t confirm whether Okou will stay online after you sign out.",
                    "尚未确认退出账号后 Okou 能否保持在线。"
                )
            ),
            Ok("no") => eprintln!(
                "Okou may stop when you sign out of Linux. If allowed, run `loginctl enable-linger \"$USER\"`."
            ),
            _ => eprintln!(
                "Could not verify persistence after logout. Check `loginctl show-user \"$USER\" -p Linger`."
            ),
        }
        false
    }

    pub fn logs(service: &ServiceFile) -> String {
        format!("journalctl --user -u {} -n 30", service.name)
    }
}

#[cfg(target_os = "macos")]
mod platform {
    use super::*;
    use crate::service::LaunchdSession;

    fn target(service: &ServiceFile, session: LaunchdSession) -> String {
        format!("{}/{}/{}", session.domain, user_id(), service.name)
    }

    pub fn start(service: &ServiceFile, session: LaunchdSession) -> Result<(), String> {
        let domain = format!("{}/{}", session.domain, user_id());
        let target = target(service, session);
        // kickstart reuses launchd's cached executable and arguments.
        launchd::unload("/bin/launchctl".as_ref(), &target)?;
        checked(
            Command::new("/bin/launchctl")
                .args(["bootstrap", &domain])
                .arg(&service.path),
        )
        .map_err(|e| format!("{e}. If disabled, run `launchctl enable {target}` and retry"))?;
        Ok(())
    }

    pub fn restart(service: &ServiceFile) -> Result<(), String> {
        let session = LaunchdSession::current(service.name).map_err(|e| e.to_string())?;
        checked(Command::new("/bin/launchctl").args([
            "kickstart",
            "-k",
            &target(service, session),
        ]))?;
        Ok(())
    }

    pub fn uninstall(service: &ServiceFile) -> Result<(), String> {
        let session = LaunchdSession::current(service.name).map_err(|e| e.to_string())?;
        launchd::unload("/bin/launchctl".as_ref(), &target(service, session))?;
        super::remove_definition(service)
    }

    pub(super) fn schedule(exe: &std::path::Path, args: &[&str]) -> Result<(), String> {
        use crate::service::{service_file, xml_escape};
        let service = service_file(&crate::config::home_dir().map_err(|e| e.to_string())?)
            .map_err(|e| e.to_string())?;
        let session = LaunchdSession::current(service.name).map_err(|e| e.to_string())?;
        let domain = format!("{}/{}", session.domain, user_id());
        let id = uuid::Uuid::new_v4();
        let args: String = std::iter::once(exe.to_str().ok_or("Invalid install path")?)
            .chain(args.iter().copied())
            .map(|arg| format!("<string>{}</string>", xml_escape(arg)))
            .collect();
        let xml = format!(
            r#"<plist version="1.0"><dict>
            <key>Label</key><string>ai.okou.node.update.{id}</string>
            <key>ProgramArguments</key><array>{args}</array>
            <key>LimitLoadToSessionType</key><string>{}</string>
            <key>RunAtLoad</key><true/>
            <key>LaunchOnlyOnce</key><true/>
        </dict></plist>"#,
            session.session_type
        );
        let mut plist = tempfile::Builder::new()
            .suffix(".plist")
            .tempfile()
            .map_err(|e| e.to_string())?;
        std::io::Write::write_all(&mut plist, xml.as_bytes()).map_err(|e| e.to_string())?;
        checked(
            Command::new("/bin/launchctl")
                .args(["bootstrap", &domain])
                .arg(plist.path()),
        )?;
        Ok(())
    }

    pub fn persistence_hint() -> bool {
        true
    }

    pub fn logs(_: &ServiceFile) -> String {
        "tail -n 30 ~/Library/Logs/Okou/node.stderr.log".to_owned()
    }
}

fn remove_definition(service: &ServiceFile) -> Result<(), String> {
    match std::fs::remove_file(&service.path) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(err.to_string()),
    }
}

pub(crate) fn schedule_update(exe: &std::path::Path, generation: u64) -> std::io::Result<()> {
    platform::schedule(exe, &["apply-update", &generation.to_string()])
        .map_err(std::io::Error::other)
}

pub use platform::*;
