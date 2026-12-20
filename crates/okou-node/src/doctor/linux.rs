use super::{Command, Report, ServiceFile, io, output};
use std::env;

pub(crate) fn session() -> Option<&'static str> {
    let set = |key| env::var_os(key).is_some_and(|value| !value.is_empty());
    if set("WAYLAND_DISPLAY") || env::var("XDG_SESSION_TYPE").as_deref() == Ok("wayland") {
        Some("Wayland")
    } else if set("DISPLAY") {
        Some("X11")
    } else {
        None
    }
}

pub(super) async fn probe(report: &mut Report) {
    let seat = crate::node::screen::greeter_socket().is_some();
    let Some(session) = (if seat { Some("seat0") } else { session() }) else {
        report.headless = true;
        report.line(
            "SKIP",
            "Desktop",
            "No graphical session. Shell and file access do not require one.",
        );
        return;
    };
    report.line("OK", "Session", session);
    // Use the same logind owner and active-session checks as an interactive stream.
    // Import helper definitions without calling its capture entry point.
    let script = if seat {
        concat!(
            "__name__ = 'okou_screen'\n",
            include_str!("../node/screen.py"),
            "\n",
            include_str!("linux.py")
        )
    } else {
        include_str!("linux.py")
    };
    let result =
        output(Command::new("/usr/bin/python3").args(["-IB", "-c", script, session])).await;
    let Ok(result) = result else {
        report.issue(
            "Desktop",
            "Check /usr/bin/python3, PyGObject, GStreamer, session bus and display access.",
        );
        return;
    };
    let mut screen = true;
    let mut wayland = session == "Wayland";
    for line in result.lines() {
        if line == "PORTAL" {
            wayland = true;
        } else if let Some(detail) = line.strip_prefix("DEFER ") {
            report.line("SKIP", "Desktop", detail);
            return;
        } else if let Some(detail) = line.strip_prefix("INFO ") {
            report.line("INFO", "Desktop", detail);
        } else if let Some(detail) = line.strip_prefix("AGENT ") {
            report.issue("agent-desktop", detail);
        } else {
            screen = false;
            report.issue("Desktop", line);
        }
    }
    if screen {
        report.line(
            "OK",
            "Remote Desktop",
            if wayland {
                "Portal available. Approve screen, keyboard and pointer access when connecting."
            } else {
                "X11 prerequisites available"
            },
        );
    }
}

pub(super) async fn recover(service: &ServiceFile) -> io::Result<bool> {
    let systemctl = || {
        let mut cmd = Command::new("systemctl");
        cmd.arg("--user");
        cmd
    };
    if output(systemctl().args(["is-enabled", service.name]))
        .await
        .ok()
        .as_deref()
        != Some("enabled")
        || output(systemctl().args(["is-failed", service.name]))
            .await
            .is_err()
    {
        return Ok(false);
    }
    output(systemctl().args(["start", service.name])).await?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn x11_probe_does_not_accept_an_unreachable_display() {
        let result = output(
            Command::new("/usr/bin/python3")
                .args(["-IB", "-c", include_str!("linux.py"), "X11"])
                .env_clear()
                .env("DISPLAY", "invalid-display"),
        )
        .await
        .unwrap();
        assert!(
            result.contains("Cannot open DISPLAY") || result.contains("Install libX11"),
            "{result}"
        );
    }
}
