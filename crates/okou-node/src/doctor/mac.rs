use super::{Report, Request, output};
use std::io;
use std::path::PathBuf;
use tokio::process::Command;
use tokio::sync::{mpsc, oneshot, watch};

pub(crate) type ScreenRequest = oneshot::Sender<io::Result<Screen>>;
pub(crate) type ScreenChecks = mpsc::Sender<ScreenRequest>;

pub(crate) async fn recheck(checks: &ScreenChecks) -> io::Result<Screen> {
    let (reply, response) = oneshot::channel();
    checks
        .send(reply)
        .await
        .map_err(|_| io::ErrorKind::BrokenPipe)?;
    response.await.map_err(|_| io::ErrorKind::BrokenPipe)?
}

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

    // Every open stream watches this sender. A lock transition must not
    // wake receivers or tear down a valid capture session.
    pub(crate) fn update(&self, enabled: &watch::Sender<bool>) {
        enabled.send_if_modified(|active| {
            let changed = *active != self.available();
            *active = self.available();
            changed
        });
    }

    fn describe(&self, report: &mut Report, enabled: bool) {
        if !self.console {
            report.issue(
                "Session",
                "No active login for this service. Run okou-node doctor --fix locally after graphical login.",
            );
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
                report.issue(name, "Missing.");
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
                report.issue(
                    "Remote Desktop",
                    "Not enabled by the host yet. Check registration and recheck after the permission refresh.",
                );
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
    if dir.ends_with("Contents/Helpers") {
        return Ok(dir.to_owned());
    }
    Err(io::Error::other("No application bundle"))
}

// launchd keeps the loaded program even after install rewrites the plist.
// Check the live job before suggesting another round of privacy prompts.
#[cfg(all(target_os = "macos", bundled_node_app))]
pub(super) async fn check_launch_agent(report: &mut Report) -> io::Result<()> {
    use crate::service::{LaunchdSession, service_file};
    let service = service_file(&super::home_dir()?)?;
    let session = LaunchdSession::current(service.name)?;
    let target = format!("{}/{}/{}", session.domain, super::uid(), service.name);
    let result = Command::new("/bin/launchctl")
        .args(["print", &target])
        .output()
        .await?;
    if result.status.success() {
        check_program(
            report,
            &String::from_utf8_lossy(&result.stdout),
            &std::env::current_exe()?,
        );
    }
    Ok(())
}

#[cfg(any(all(target_os = "macos", bundled_node_app), test))]
fn check_program(report: &mut Report, job: &str, cli: &std::path::Path) {
    let program = job
        .lines()
        .find_map(|line| line.trim().strip_prefix("program = "));
    if program.is_some_and(|p| std::path::Path::new(p) == cli) {
        report.guide = false;
        report.lines.retain(|line| !line.starts_with("NEXT "));
        report.issue(
            "LaunchAgent",
            "macOS attributes permissions to the CLI. When idle, run okou-node install with your original options to reload the LaunchAgent, then run okou-node doctor --fix.",
        );
    }
}

pub(crate) async fn register_host() -> io::Result<()> {
    output(Command::new(helpers()?.join("okou-screen")).arg("--register-host")).await?;
    Ok(())
}

/// The long-lived helper only forwards invalidations. Always read TCC grants
/// in a fresh signed process since the capture preflight can be cached.
#[cfg(target_os = "macos")]
pub(crate) async fn watch_screen() -> io::Result<tokio::process::Child> {
    use std::process::Stdio;
    use tokio::io::AsyncReadExt;

    let mut child = Command::new(helpers()?.join("okou-screen"))
        .arg("--watch-permissions")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let stdout = child.stdout.as_mut().ok_or(io::ErrorKind::BrokenPipe)?;
    tokio::time::timeout(std::time::Duration::from_secs(5), stdout.read_u8()).await??;
    Ok(child)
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

pub(super) async fn probe(
    report: &mut Report,
    request: Request,
    enabled: &watch::Sender<bool>,
    embedded: bool,
    checks: Option<&ScreenChecks>,
) {
    let Ok(dir) = helpers() else {
        report.issue(
            "Desktop",
            "No application bundle. Run okou-node install with the macOS release CLI.",
        );
        return;
    };
    report.line("INFO", "Helpers", &dir.display().to_string());
    // Only the live observer may grant capture. A doctor recheck goes
    // through that same reader so a stale probe cannot undo revocation.
    let result = if !embedded && request == Request::Recheck {
        let Some(checks) = checks.filter(|checks| !checks.is_closed()) else {
            report.issue(
                "Remote Desktop",
                "Cannot monitor macOS privacy changes. Restart Okou Node when idle.",
            );
            return;
        };
        recheck(checks).await
    } else {
        screen().await
    };
    let Ok(screen) = result else {
        report.issue(
            "okou-screen",
            "Cannot check screen permissions. Update the running host and verify the signed application.",
        );
        return;
    };
    screen.describe(report, *enabled.borrow());
    if !screen.console {
        return;
    }
    let agent = dir.join("agent-desktop");
    let details = output(Command::new(&agent).arg("permissions")).await;
    let value = details.ok().and_then(|out| serde_json::from_str(&out).ok());
    describe_agent(report, &screen, value.as_ref());
    if !embedded && report.guide {
        let registration = if request == Request::Recheck {
            register_host().await
        } else {
            output(Command::new(dir.join("okou-screen")).arg("--check-host"))
                .await
                .map(|_| ())
        };
        if registration.is_err() {
            report.guide = false;
            report.issue("Application location", "macOS cannot resolve this copy of Okou Node.app. Install the CLI outside temporary folders, restart the host when idle and run okou-node doctor --fix.");
            return;
        }
    }
    if report.guide {
        let app = if embedded {
            "Okou.app"
        } else {
            "Okou Node.app"
        };
        if request != Request::Guide {
            report.line(
                "NEXT",
                "Permission setup",
                &format!("Run okou-node doctor --fix in a local interactive terminal on this Mac. Review {app} in System Settings > Privacy & Security."),
            );
        }
        if !screen.recording {
            report.line(
                "NEXT",
                "Screen Recording",
                &format!("Enable {app} under Screen & System Audio Recording (upper section). System Audio Recording Only cannot capture the screen."),
            );
        }
    }
    if request == Request::Guide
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

fn describe_agent(report: &mut Report, screen: &Screen, details: Option<&serde_json::Value>) {
    let Some(value) = details else {
        if screen.locked {
            report.line(
                "LIMITED",
                "agent-desktop",
                "Permission probe unavailable while locked. Recheck after unlocking locally.",
            );
            return;
        }
        report.issue(
            "agent-desktop",
            "Permission probe failed. Check the bundled agent-desktop and macOS helper.",
        );
        return;
    };
    let (ax, recording) = agent_permissions(value);
    if (ax, recording) != (screen.accessibility, screen.recording) {
        if screen.locked {
            report.line(
                "LIMITED",
                "agent-desktop",
                "Recheck automation after unlocking locally.",
            );
            return;
        }
        report.issue(
            "agent-desktop",
            "Permissions differ from okou-screen. Check the responsible application in System Settings.",
        );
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
    fn loaded_cli_requires_a_reload_before_offering_app_permissions() {
        let cli = std::path::Path::new("/Users/test user/.local/bin/okou-node");
        let mut report = Report {
            guide: true,
            ..Report::default()
        };
        report.line("NEXT", "Permission setup", "Review Okou Node.app");
        let job = "program = /Users/test user/.local/bin/Okou Node.app/Contents/MacOS/okou-node\n";
        check_program(&mut report, job, cli);
        assert!(report.guide);
        check_program(
            &mut report,
            &format!("\tprogram = {}\n", cli.display()),
            cli,
        );
        assert!(!report.guide);
        assert_eq!(report.issues, 1);
        assert!(
            report
                .lines
                .iter()
                .any(|line| line.contains("reload the LaunchAgent"))
        );
    }

    #[test]
    fn lock_and_unlock_keep_screen_transport_and_change_only_automation() {
        let mut screen = Screen {
            accessibility: true,
            recording: true,
            console: true,
            locked: false,
        };
        let (enabled, mut stream) = watch::channel(false);
        screen.update(&enabled);
        assert!(*stream.borrow_and_update());
        for locked in [false, true, false] {
            screen.locked = locked;
            let mut report = Report::default();
            screen.update(&enabled);
            assert!(!stream.has_changed().unwrap());
            let reconnect = enabled.subscribe();
            assert!(*reconnect.borrow());
            screen.describe(&mut report, *reconnect.borrow());
            let granted = serde_json::json!({"accessibility":{"state":"granted"},"screen_recording":{"state":"granted"}});
            describe_agent(&mut report, &screen, (!locked).then_some(&granted));
            assert_eq!(report.issues, 0);
            assert!(report.lines.iter().any(|s| s.contains("node.screen.v2")));
            assert_eq!(
                report.lines.iter().any(|s| s.contains("Unlock locally")),
                locked
            );
            assert!(!report.guide);
        }
        screen.recording = false;
        screen.update(&enabled);
        assert!(stream.has_changed().unwrap());
        assert!(!*enabled.subscribe().borrow());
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
    #[test]
    fn guide_is_offered_only_for_missing_grants_on_an_unlocked_session() {
        for locked in [true, false] {
            let screen = Screen {
                console: true,
                locked,
                accessibility: true,
                recording: false,
            };
            let mut report = Report::default();
            screen.describe(&mut report, false);
            let partial = serde_json::json!({"accessibility":{"state":"granted"},"screen_recording":{"state":"denied"}});
            describe_agent(&mut report, &screen, Some(&partial));
            assert_eq!(report.guide, !locked);
            assert_eq!(report.issues, 1);
        }
    }

    #[tokio::test]
    async fn missing_helpers_do_not_trigger_a_permission_guide() {
        let mut report = Report::default();
        probe(
            &mut report,
            Request::Inspect,
            &watch::channel(false).0,
            false,
            None,
        )
        .await;
        assert!(report.issues > 0);
        assert!(!report.guide);
    }
    #[test]
    fn reads_the_agent_permission_envelope() {
        let data = serde_json::json!({"data":{"accessibility":{"state":"granted"},"screen_recording":{"state":"denied"}}});
        assert_eq!(agent_permissions(&data), (true, false));
    }
}
