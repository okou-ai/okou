//! The node always runs in the caller's user domain.
#[cfg(target_os = "linux")]
mod gdm;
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

    pub fn start(service: &ServiceFile) -> Result<(), String> {
        systemctl(&["daemon-reload"])?;
        #[cfg(target_os = "linux")]
        if super::gdm::offer() {
            systemctl(&["enable", service.name])?;
            systemctl(&["restart", service.name])?;
            println!("✓ X11 login screen enabled");
            return Ok(());
        }
        systemctl(&["enable", "--now", service.name])?;
        Ok(())
    }

    pub fn persistence_hint() {
        match checked(Command::new("loginctl").args([
            "show-user",
            &user_id(),
            "--property=Linger",
            "--value",
        ]))
        .as_deref()
        {
            Ok("yes") => {}
            Ok("no") => eprintln!(
                "Linger is off. The service may stop after logout. If allowed, run `loginctl enable-linger \"$USER\"`."
            ),
            _ => eprintln!(
                "Could not verify persistence after logout. Check `loginctl show-user \"$USER\" -p Linger`."
            ),
        }
    }

    pub fn logs(service: &ServiceFile) -> String {
        format!("journalctl --user -u {} -n 30", service.name)
    }
}

#[cfg(target_os = "macos")]
mod platform {
    use super::*;
    use crate::service::LaunchdSession;

    pub fn start(service: &ServiceFile, session: LaunchdSession) -> Result<(), String> {
        let domain = format!("{}/{}", session.domain, user_id());
        let target = format!("{domain}/{}", service.name);
        let ctl = || Command::new("/bin/launchctl");
        if ctl()
            .args(["print", &target])
            .output()
            .map_err(|e| e.to_string())?
            .status
            .success()
        {
            // Never restart a live node or tear down the connection running install.
            checked(ctl().args(["kickstart", &target]))?;
        } else {
            checked(ctl().args(["bootstrap", &domain]).arg(&service.path)).map_err(|e| {
                format!("{e}. If disabled, run `launchctl enable {target}` and retry")
            })?;
        }
        Ok(())
    }

    pub fn persistence_hint() {}

    pub fn logs(_: &ServiceFile) -> String {
        "tail -n 30 ~/Library/Logs/Okou/node.stderr.log".to_owned()
    }
}

pub use platform::*;
