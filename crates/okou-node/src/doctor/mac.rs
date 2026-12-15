use super::{Report, output};
use std::io;
use std::path::PathBuf;
use tokio::process::Command;

#[derive(Default, Debug, serde::Deserialize, PartialEq, Eq)]
pub(crate) struct Screen {
    pub accessibility: bool,
    pub recording: bool,
    pub console: bool,
    pub locked: bool,
}

impl Screen {
    pub fn available(&self) -> bool {
        self.console && self.recording && self.accessibility
    }

    fn describe(&self, report: &mut Report, enabled: bool) {
        if !self.console {
            report.issue("Session","Log in to the graphical desktop as the Node user. Run okou-node doctor --fix there.");
            return;
        }
        for (name, granted) in [
            ("Accessibility", self.accessibility),
            ("Screen Recording", self.recording),
        ] {
            if granted {
                report.line("OK", name, "Granted");
            } else if self.locked {
                report.issue(name, "Unavailable. Recheck after unlocking locally.");
            } else {
                report.issue(name, "Missing. Run okou-node doctor --fix on this Mac.");
            }
        }
        if self.recording {
            report.line(
                "OK",
                "Capture",
                "Screen Recording granted. No frames captured during diagnosis.",
            );
        }
        if self.available() {
            if enabled {
                report.line("OK", "Remote Desktop", "node.screen.v2 enabled locally");
            } else {
                report.issue("Remote Desktop","Not enabled by the host yet. Check registration and recheck after the permission refresh.");
            }
        } else {
            report.line("BLOCKED", "Remote Desktop", "Requires both permissions");
        }
        if self.locked {
            report.line(
                "LIMITED",
                "GUI automation",
                "Screen locked. Unlock locally to resume automation.",
            );
        } else if self.accessibility {
            report.line("OK", "GUI automation", "Unlocked with Accessibility");
        }
    }
}

pub(crate) fn helpers() -> io::Result<PathBuf> {
    let exe = std::env::current_exe()?;
    let dir = exe.parent().ok_or(io::ErrorKind::NotFound)?;
    if dir.ends_with("Contents/MacOS") {
        return Ok(dir.with_file_name("Helpers"));
    }
    Ok(dir.to_owned())
}

pub(crate) async fn screen() -> io::Result<Screen> {
    let probe = output(Command::new(helpers()?.join("okou-screen")).arg("--diagnose")).await?;
    Ok(serde_json::from_str(&probe)?)
}

fn agent_permissions(value: &serde_json::Value) -> (bool, bool) {
    let data = value.get("data").unwrap_or(value);
    let permissions = data.get("permissions").unwrap_or(data);
    let granted = |key| {
        permissions
            .get(key)
            .and_then(|v: &serde_json::Value| v.get("state"))
            .and_then(serde_json::Value::as_str)
            == Some("granted")
    };
    (granted("accessibility"), granted("screen_recording"))
}

pub(super) async fn probe(report: &mut Report, guide: bool, enabled: bool) {
    let Ok(dir) = helpers() else {
        report.issue("Desktop", "Cannot locate helper directory.");
        return;
    };
    report.line("INFO", "Helpers", &dir.display().to_string());
    let Ok(screen) = screen().await else {
        report.issue("okou-screen","Cannot check screen permissions. Update the running host and verify the signed application.");
        return;
    };
    screen.describe(report, enabled);
    if !screen.console {
        return;
    }
    let agent = dir.join("agent-desktop");
    let details = output(Command::new(&agent).arg("permissions")).await;
    let Some(value) = details.ok().and_then(|out| serde_json::from_str(&out).ok()) else {
        report.issue(
            "agent-desktop",
            "Permission probe failed. Check the bundled agent-desktop and macOS helper.",
        );
        return;
    };
    let (ax, recording) = agent_permissions(&value);
    if (ax, recording) != (screen.accessibility, screen.recording) {
        report.issue("agent-desktop","Permissions differ from okou-screen. Check the responsible application in System Settings.");
    }
    if ax && recording {
        report.line(
            "OK",
            "agent-desktop",
            "Accessibility and Screen Recording granted",
        );
    } else {
        report.line(
            "LIMITED",
            "agent-desktop",
            if ax {
                "Accessibility only"
            } else {
                "GUI control unavailable"
            },
        );
        report.guide = !screen.locked;
        if guide
            && report.guide
            && output(Command::new(&agent).args(["permissions", "--guide"]))
                .await
                .is_err()
        {
            report.issue(
                "Permission guide",
                "Open System Settings > Privacy & Security for the application above.",
            );
        }
    }
}

#[cfg(target_os = "macos")]
pub(super) async fn recover(service: &super::ServiceFile) -> io::Result<bool> {
    let session = crate::service::LaunchdSession::current(service.name)?;
    let target = format!("{}/{}/{}", session.domain, super::uid(), service.name);
    let Ok(state) = output(Command::new("/bin/launchctl").args(["print", &target])).await else {
        return Ok(false);
    };
    if !state
        .lines()
        .any(|line| line.trim() == "state = not running")
    {
        return Ok(false);
    }
    output(Command::new("/bin/launchctl").args(["kickstart", &target])).await?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lock_and_unlock_keep_screen_transport_and_change_only_automation() {
        let mut screen = Screen {
            accessibility: true,
            recording: true,
            console: true,
            locked: false,
        };
        for locked in [false, true, false] {
            screen.locked = locked;
            let mut report = Report::default();
            screen.describe(&mut report, screen.available());
            assert_eq!(report.issues, 0);
            assert!(report.lines.iter().any(|s| s.contains("node.screen.v2")));
            assert_eq!(
                report.lines.iter().any(|s| s.contains("Unlock locally")),
                locked
            );
            assert!(!report.guide);
        }
    }
    #[test]
    fn missing_permission_cannot_enable_remote_desktop() {
        for (accessibility, recording) in [(false, true), (true, false)] {
            let screen = Screen {
                console: true,
                locked: false,
                accessibility,
                recording,
            };
            let mut report = Report::default();
            screen.describe(&mut report, true);
            assert_eq!(report.issues, 1);
            assert!(!screen.available());
            assert!(report.lines.iter().any(|s| s.contains("BLOCKED")));
        }
    }
    #[tokio::test]
    async fn missing_helpers_do_not_trigger_a_permission_guide() {
        let mut report = Report::default();
        probe(&mut report, false, false).await;
        assert!(report.issues > 0);
        assert!(!report.guide);
    }
    #[test]
    fn reads_the_agent_permission_envelope() {
        let data = serde_json::json!({"data":{"accessibility":{"state":"granted"},"screen_recording":{"state":"denied"}}});
        assert_eq!(agent_permissions(&data), (true, false));
    }
}
