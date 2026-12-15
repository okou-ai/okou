#![cfg(test)]

use std::fs;
use std::path::Path;
use std::process::Command;

use okou_node::instance::{self, Identity, Instance, RunningNode};

fn cli(home: &Path) -> Command {
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_okou-node"));
    cmd.env_clear().env("HOME", home).env("PATH", home);
    cmd
}

fn identity() -> Identity {
    Identity::new(
        "http://127.0.0.1:1",
        "local-test",
        "test",
        "test-box".into(),
    )
}

fn enrolled(home: &Path) -> std::path::PathBuf {
    let path = home.join(".config/okou/node.json");
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(&path, r#"{"apiUrl":"http://127.0.0.1:1","installationId":"local-test","hostCredential":"test","hostName":"test-box"}"#).unwrap();
    path
}

#[test]
fn foreground_blocks_install_and_stale_connection_state_does_not_survive_exit() {
    let home = tempfile::tempdir().unwrap();
    let path = enrolled(home.path());
    let node = RunningNode::acquire(&path, Instance::Foreground, &identity()).unwrap();
    node.set_connected(true).unwrap();
    let duplicate = cli(home.path()).arg("install").output().unwrap();
    assert!(!duplicate.status.success());
    assert!(String::from_utf8_lossy(&duplicate.stderr).contains("foreground node"));
    assert!(RunningNode::acquire(&path, Instance::Service, &identity()).is_err());
    assert!(instance::status(&path).unwrap().unwrap().connected);
    drop(node);
    assert!(instance::status(&path).unwrap().is_none());
    let service = RunningNode::acquire(&path, Instance::Service, &identity()).unwrap();
    assert!(!instance::status(&path).unwrap().unwrap().connected);
    service.set_connected(true).unwrap();
    service.set_connected(false).unwrap();
    let status = cli(home.path()).arg("status").output().unwrap();
    let output = String::from_utf8(status.stdout).unwrap();
    assert!(output.contains("background service"), "{output}");
    assert!(
        output
            .lines()
            .any(|s| s.starts_with("Connected:") && s.ends_with("no"))
    );
}

#[cfg(target_os = "linux")]
mod linux {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn command(home: &Path, name: &str, script: &str) {
        let path = home.join(name);
        fs::write(&path, format!("#!/bin/sh\n{script}\n")).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    }

    #[test]
    fn registration_offers_native_screen_only_for_graphical_sessions() {
        for (key, value, graphical) in [
            ("DISPLAY", ":1", true),
            ("WAYLAND_DISPLAY", "wayland-0", true),
            ("XDG_SESSION_TYPE", "wayland", true),
            ("DISPLAY", "", false),
            ("XDG_SESSION_TYPE", "tty", false),
        ] {
            let home = tempfile::tempdir().unwrap();
            enrolled(home.path());
            let api = httpmock::MockServer::start();
            // A terminal response ends the foreground process after registration.
            let screen = api.mock(|when, then| {
                when.path("/api/computer-use/hosts/register")
                    .body_includes("node.screen.v2");
                then.status(403);
            });
            let headless = api.mock(|when, then| {
                when.path("/api/computer-use/hosts/register")
                    .body_excludes("node.screen.v2");
                then.status(403);
            });
            cli(home.path())
                .env(key, value)
                .args(["run", "--api-url", &api.base_url()])
                .output()
                .unwrap();
            screen.assert_calls(usize::from(graphical));
            headless.assert_calls(usize::from(!graphical));
        }
    }

    #[test]
    fn missing_manager_and_unreachable_user_bus_offer_foreground_mode() {
        let home = tempfile::tempdir().unwrap();
        enrolled(home.path());
        // Model a non-container host even when the test runner is a container.
        command(home.path(), "systemd-detect-virt", "exit 1");
        for with_systemctl in [false, true] {
            if with_systemctl {
                command(
                    home.path(),
                    "systemctl",
                    "echo 'No medium found' >&2; exit 1",
                );
            }
            let out = cli(home.path()).arg("install").output().unwrap();
            assert!(!out.status.success());
            assert!(String::from_utf8_lossy(&out.stderr).contains("okou-node run"));
            assert!(
                !home
                    .path()
                    .join(".config/systemd/user/okou-node.service")
                    .exists()
            );
        }
    }

    #[test]
    fn container_without_a_user_manager_runs_the_named_node_in_the_foreground() {
        for with_systemctl in [false, true] {
            let home = tempfile::tempdir().unwrap();
            let path = enrolled(home.path());
            let api = httpmock::MockServer::start();
            let mut config = okou_node::config::NodeConfig::load_or_default(&path).unwrap();
            config.api_url = api.base_url();
            config.save(&path).unwrap();
            let registration = api.mock(|when, then| {
                when.path("/api/computer-use/hosts/register")
                    .header("authorization", "Bearer test")
                    .body_includes("container-node");
                then.status(403);
            });
            // A mismatched registration must also terminate instead of retrying a 404.
            api.mock(|_, then| {
                then.status(403);
            });
            let mut install = cli(home.path());
            if with_systemctl {
                command(
                    home.path(),
                    "systemctl",
                    "echo 'No medium found' >&2; exit 1",
                );
                command(home.path(), "systemd-detect-virt", "echo docker");
            } else {
                install.env("container", "docker");
            }
            let out = install
                .env("OKOU_NODE_TOKEN", "other")
                .args(["install", "--name", "container-node"])
                .output()
                .unwrap();
            registration.assert_calls(1);
            assert!(!out.status.success(), "registration was denied");
            assert!(String::from_utf8_lossy(&out.stderr).contains("foreground"));
            assert!(
                !home
                    .path()
                    .join(".config/systemd/user/okou-node.service")
                    .exists()
            );
        }
    }

    #[test]
    fn enabled_service_is_verified_and_linger_is_only_queried() {
        let home = tempfile::tempdir().unwrap();
        let home = home.path();
        let path = enrolled(home);
        command(home, "systemctl", r#"echo "$*" >> "$HOME/calls""#);
        command(home, "loginctl", r#"echo "$*" >> "$HOME/calls"; echo no"#);
        let node = RunningNode::acquire(&path, Instance::Service, &identity()).unwrap();
        node.set_connected(true).unwrap();
        let output = cli(home)
            .env("container", "docker")
            .arg("install")
            .output()
            .unwrap();
        assert!(output.status.success(), "{output:?}");
        let stdout = String::from_utf8(output.stdout).unwrap();
        assert!(stdout.contains("Device enrolled: test-box"));
        assert!(stdout.contains("Connected to Okou"));
        assert!(String::from_utf8_lossy(&output.stderr).contains("loginctl enable-linger"));
        let calls = fs::read_to_string(home.join("calls")).unwrap();
        assert!(calls.contains("--user daemon-reload\n--user enable --now okou-node.service"));
        assert!(calls.lines().last().unwrap().starts_with("show-user "));
        assert!(!calls.contains("enable-linger"));
    }

    #[test]
    fn reinstall_cannot_claim_a_previous_services_connection() {
        let home = tempfile::tempdir().unwrap();
        let home = home.path();
        let path = enrolled(home);
        command(home, "systemctl", "exit 0");
        let node = RunningNode::acquire(&path, Instance::Service, &identity()).unwrap();
        node.set_connected(true).unwrap();

        let rename = cli(home)
            .args(["install", "--name", "replacement"])
            .output()
            .unwrap();
        assert!(!rename.status.success());
        assert!(String::from_utf8_lossy(&rename.stderr).contains("Stop the old service"));
        assert!(!home.join(".config/systemd/user/okou-node.service").exists());

        let mut config = okou_node::config::NodeConfig::load_or_default(&path).unwrap();
        config.host_credential = Some("replacement-credential".into());
        config.save(&path).unwrap();
        let status = cli(home).arg("status").output().unwrap();
        let text = String::from_utf8(status.stdout).unwrap();
        assert!(text.contains("different enrollment"));
        assert!(
            text.lines()
                .any(|line| line.starts_with("Connected:") && line.ends_with("no"))
        );
        let reinstall = cli(home).arg("install").output().unwrap();
        assert!(!reinstall.status.success());
        assert!(String::from_utf8_lossy(&reinstall.stderr).contains("Stop the old service"));
    }

    #[test]
    fn service_manager_failure_does_not_report_a_successful_connection() {
        let home = tempfile::tempdir().unwrap();
        enrolled(home.path());
        command(
            home.path(),
            "systemctl",
            r#"if [ "$2" = enable ]; then echo "Unit masked" >&2; exit 1; fi"#,
        );
        let out = cli(home.path()).arg("install").output().unwrap();
        assert!(!out.status.success());
        let message = String::from_utf8_lossy(&out.stderr);
        assert!(message.contains("Unit masked") && message.contains("journalctl"));
        assert!(!String::from_utf8_lossy(&out.stdout).contains("Connected to Okou"));
    }
}
