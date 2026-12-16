//! Optional system-wide login screen for an explicitly consenting local account.
use std::io::{self, IsTerminal, Write};
use std::process::{Command, Stdio};

use crate::node::screen::greeter_socket;

fn available() -> bool {
    if !io::stdin().is_terminal() || !io::stderr().is_terminal() || greeter_socket().is_some() {
        return false;
    }
    let manager = super::checked(Command::new("systemctl").args([
        "show",
        "display-manager.service",
        "--property=Id",
        "--value",
    ]));
    if !matches!(manager.as_deref(), Ok("gdm.service" | "gdm3.service"))
        || super::checked(Command::new("id").args(["-u", "gdm"])).is_err()
        || !std::env::var_os("PATH")
            .is_some_and(|path| std::env::split_paths(&path).any(|dir| dir.join("sudo").is_file()))
    {
        return false;
    }
    let Ok(active) = super::checked(Command::new("loginctl").args([
        "show-seat",
        "seat0",
        "--property=ActiveSession",
        "--value",
    ])) else {
        return false;
    };
    if active.is_empty() {
        return false;
    }
    // While a user is signed in, the next greeter is not running yet.
    super::checked(Command::new("loginctl").args([
        "show-session",
        &active,
        "--property=Class",
        "--property=Type",
    ]))
    .is_ok_and(|details| {
        let has = |field| details.lines().any(|line| line == field);
        has("Class=user") || (has("Class=greeter") && has("Type=x11"))
    })
}

fn install() -> io::Result<bool> {
    if !available() {
        return Ok(false);
    }
    eprint!(
        "Enable remote login before sign-in on this dedicated GDM X11 machine?\n\
         Desktop viewers and anyone with shell access to this account can control the login screen.\n\
         This installs a system socket and helper with sudo, enables lingering and restarts the node. [y/N] "
    );
    io::stderr().flush()?;
    let mut answer = String::new();
    io::stdin().read_line(&mut answer)?;
    if !matches!(answer.trim().to_ascii_lowercase().as_str(), "y" | "yes") {
        return Ok(false);
    }

    // sudo owns its terminal prompt. Only bundled public files go through stdin.
    let mut child = Command::new("sudo")
        .args([
            "--",
            "/usr/bin/python3",
            "-I",
            "-c",
            include_str!("../../linux/install.py"),
        ])
        .stdin(Stdio::piped())
        .spawn()?;
    let files = [
        include_str!("../node/screen.py"),
        include_str!("../../linux/okou-gdm-screen@.service"),
        include_str!("../../linux/okou-gdm-screen.socket"),
    ];
    let sent = child
        .stdin
        .take()
        .ok_or_else(|| io::Error::other("Missing installer pipe"))?
        .write_all(serde_json::to_string(&files)?.as_bytes());
    if !child.wait()?.success() {
        return Err(io::Error::other("sudo or login screen setup failed"));
    }
    sent?;
    Ok(true)
}

pub(super) fn offer() -> bool {
    match install() {
        Ok(enabled) => enabled,
        Err(error) => {
            eprintln!("Login screen setup incomplete ({error}). Continuing with the user service.");
            false
        }
    }
}
