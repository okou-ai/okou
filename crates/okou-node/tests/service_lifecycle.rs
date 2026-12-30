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
fn registration_uses_a_bounded_name_without_changing_enrollment() {
    let home = tempfile::tempdir().unwrap();
    let path = enrolled(home.path());
    let api = httpmock::MockServer::start();
    let mut config = okou_node::config::NodeConfig::load_or_default(&path).unwrap();
    config.api_url = api.base_url();
    let saved = "机".repeat(253);
    config.host_name = Some(format!("  {saved}x  "));
    config.save(&path).unwrap();

    let run = |name: &str, expected: &str| {
        let registration = api.mock(|when, then| {
            when.path("/api/node-tunnel/v3/register")
                .json_body_includes(
                    serde_json::json!({
                        "hostName": expected,
                        "installationId": "local-test",
                    })
                    .to_string(),
                );
            then.status(403);
        });
        let out = cli(home.path())
            .args(["run", "--name", name])
            .output()
            .unwrap();
        assert!(!out.status.success(), "registration was denied");
        registration.assert_calls(1);
    };
    run(" \u{feff} ", &saved);
    let boundary = format!("{}🚀", "a".repeat(251));
    run(&format!(" \u{feff}{boundary} "), &boundary);
    let prefix = "b".repeat(252);
    run(&format!("{prefix}🚀x"), &prefix);
    run(&format!("\u{feff}{}desk", " ".repeat(252)), "desk");
    assert_eq!(
        okou_node::config::NodeConfig::load_or_default(&path).unwrap(),
        config
    );
}

#[test]
fn status_rejects_redirected_legacy_enrollment() {
    let home = tempfile::tempdir().unwrap();
    let path = enrolled(home.path());
    let other = home.path().join("other.json");
    fs::rename(&path, &other).unwrap();
    std::os::unix::fs::symlink(&other, path.with_file_name("gateway.json")).unwrap();

    let status = cli(home.path()).arg("status").output().unwrap();
    assert!(!status.status.success(), "{status:?}");
    assert!(!String::from_utf8_lossy(&status.stdout).contains("local-test"));
}

#[test]
fn upgrade_moves_enrollment_once_and_logout_clears_the_migrated_credential() {
    use std::os::unix::fs::PermissionsExt;

    let home = tempfile::tempdir().unwrap();
    let path = enrolled(home.path());
    let legacy = path.with_file_name("gateway.json");
    let original = fs::read(&path).unwrap();
    fs::rename(&path, &legacy).unwrap();

    let run = |args: &[&str]| {
        let result = cli(home.path()).args(args).output().unwrap();
        assert!(result.status.success(), "{result:?}");
        String::from_utf8(result.stdout).unwrap()
    };
    assert!(run(&["status"]).contains("local-test"));
    assert!(legacy.exists());
    run(&["install", "--no-start"]);
    assert_eq!(fs::read(&path).unwrap(), original);
    assert_eq!(
        fs::metadata(&path).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert!(!legacy.exists());

    run(&["logout"]);
    // A stale gateway file must never re-enroll a logged-out node.
    fs::write(&legacy, original).unwrap();
    run(&["install", "--no-start"]);
    let result = run(&["status"]);
    assert!(result.contains("local-test"));
    assert!(
        result
            .lines()
            .any(|line| line.starts_with("Enrolled:") && line.ends_with("no")),
        "{result}"
    );
}

#[cfg(target_os = "linux")]
fn run_service_until_called(
    cmd: &mut Command,
    calls: impl Fn() -> usize,
    expected: usize,
) -> std::process::Output {
    use std::process::Stdio;
    use std::time::{Duration, Instant};

    let mut child = cmd
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    let mut deadline = Instant::now() + Duration::from_secs(10);
    let mut signalled = false;
    loop {
        if let Some(status) = child.try_wait().unwrap() {
            assert!(signalled, "service exited before SIGTERM: {status}");
            return child.wait_with_output().unwrap();
        }
        if !signalled && calls() >= expected {
            let pid: libc::pid_t = child.id().try_into().unwrap();
            // SAFETY: the spawned child has not been reaped.
            let rc = unsafe { libc::kill(pid, libc::SIGTERM) };
            assert_eq!(rc, 0, "failed to signal service child with SIGTERM");
            signalled = true;
            deadline = Instant::now() + Duration::from_secs(10);
        }
        if Instant::now() >= deadline {
            // A service keeps retrying even when no registration matches.
            let _ = child.kill();
            let output = child.wait_with_output().unwrap();
            panic!(
                "service timed out (expected {expected}, saw {}, SIGTERM sent {signalled}): {output:?}",
                calls()
            );
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[cfg(target_os = "linux")]
#[test]
fn service_uses_the_explicit_token_even_with_a_different_saved_credential() {
    let home = tempfile::tempdir().unwrap();
    enrolled(home.path());
    let api = httpmock::MockServer::start();
    let register = api.mock(|when, then| {
        when.path("/api/node-tunnel/v3/register")
            .header("authorization", "Bearer override");
        then.status(401);
    });
    let mut cmd = cli(home.path());
    cmd.env("OKOU_NODE_TOKEN", "override")
        .args(["run", "--service", "--api-url", &api.base_url()]);
    let output = run_service_until_called(&mut cmd, || register.calls(), 1);
    assert!(output.status.success(), "{output:?}");
    register.assert_calls(1);
}

#[cfg(target_os = "linux")]
#[test]
fn upgrade_keeps_the_runtime_path_while_the_previous_updater_waits_for_reconnect() {
    let home = tempfile::tempdir().unwrap();
    let path = enrolled(home.path());
    let legacy = path.with_file_name("gateway.json");
    fs::rename(&path, &legacy).unwrap();
    let updater = okou_node::update::lifecycle_lock(&legacy).unwrap();
    let api = httpmock::MockServer::start();
    let register = api.mock(|when, then| {
        when.path("/api/node-tunnel/v3/register")
            .header("authorization", "Bearer test")
            .body_includes("local-test");
        then.status(403);
    });
    api.mock(|_, then| {
        then.status(403);
    });
    let run = |expected| {
        let mut cmd = cli(home.path());
        cmd.args(["run", "--service", "--api-url", &api.base_url()]);
        run_service_until_called(&mut cmd, || register.calls(), expected)
    };
    let first = run(1);
    assert!(first.status.success(), "{first:?}");
    register.assert_calls(1);
    assert!(legacy.with_added_extension("run").exists(), "{first:?}");
    drop(updater);
    let second = run(2);
    assert!(second.status.success(), "{second:?}");
    register.assert_calls(2);
    assert!(path.with_added_extension("run").exists(), "{second:?}");
    assert!(path.exists());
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
    fn only_a_restartable_service_advertises_remote_updates() {
        let home = tempfile::tempdir().unwrap();
        enrolled(home.path());
        let api = httpmock::MockServer::start();
        let remote = api.mock(|when, then| {
            when.path("/api/node-tunnel/v3/register")
                .body_includes("node.update.v1");
            then.status(403);
        });
        let local = api.mock(|when, then| {
            when.path("/api/node-tunnel/v3/register")
                .body_excludes("node.update.v1");
            then.status(403);
        });
        let mut first = cli(home.path());
        first.args(["run", "--api-url", &api.base_url(), "--service"]);
        assert!(
            run_service_until_called(&mut first, || local.calls(), 1)
                .status
                .success()
        );
        local.assert_calls(1);
        assert!(
            cli(home.path())
                .args(["install", "--no-start"])
                .output()
                .unwrap()
                .status
                .success()
        );
        cli(home.path())
            .args(["run", "--api-url", &api.base_url()])
            .output()
            .unwrap();
        local.assert_calls(2);
        let mut third = cli(home.path());
        third.args(["run", "--api-url", &api.base_url(), "--service"]);
        assert!(
            run_service_until_called(&mut third, || remote.calls(), 1)
                .status
                .success()
        );
        remote.assert_calls(1);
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
                when.path("/api/node-tunnel/v3/register")
                    .body_includes("node.screen.v2");
                then.status(403);
            });
            let headless = api.mock(|when, then| {
                when.path("/api/node-tunnel/v3/register")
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
                when.path("/api/node-tunnel/v3/register")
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

    fn reinstall(home: &Path, cmd: &mut Command, old: RunningNode) -> std::process::Output {
        use std::time::{Duration, Instant};
        let mut child = cmd.stdout(std::process::Stdio::piped()).spawn().unwrap();
        let start = Instant::now();
        while !fs::read_to_string(home.join("calls"))
            .unwrap_or_default()
            .contains("--user restart okou-node.service")
        {
            assert!(
                child.try_wait().unwrap().is_none() && start.elapsed() < Duration::from_secs(10)
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        drop(old);
        let new = RunningNode::acquire(
            &home.join(".config/okou/node.json"),
            Instance::Service,
            &identity(),
        )
        .unwrap();
        new.set_connected(true).unwrap();
        child.wait_with_output().unwrap()
    }

    #[test]
    fn uninstall_stops_the_unit_before_removal_and_preserves_enrollment() {
        for (missing, failed) in [(false, false), (true, false), (false, true)] {
            let dir = tempfile::tempdir().unwrap();
            let home = dir.path();
            let config = enrolled(home);
            let credentials = fs::read(&config).unwrap();
            let unit = home.join(".config/systemd/user/okou-node.service");
            if !missing {
                assert!(
                    cli(home)
                        .args(["install", "--no-start"])
                        .output()
                        .unwrap()
                        .status
                        .success()
                );
            }
            command(
                home,
                "systemctl",
                r#"echo "$*" >> "$HOME/calls"
case "$2" in
show) echo active;;
disable) [ -f "$HOME/.config/systemd/user/okou-node.service" ] && [ "$FAIL" = no ] || exit 1;;
daemon-reload) [ ! -e "$HOME/.config/systemd/user/okou-node.service" ] || exit 1;;
esac"#,
            );
            let output = cli(home)
                .env("FAIL", if failed { "yes" } else { "no" })
                .arg("uninstall")
                .output()
                .unwrap();
            assert_eq!(output.status.success(), !failed, "{output:?}");
            assert_eq!(unit.exists(), failed);
            assert_eq!(fs::read(config).unwrap(), credentials);
            let calls = fs::read_to_string(home.join("calls")).unwrap();
            assert_eq!(
                calls,
                if missing {
                    "--user show okou-node.service --property=ActiveState --value\n--user stop okou-node.service\n--user daemon-reload\n"
                } else if failed {
                    "--user disable --now okou-node.service\n"
                } else {
                    "--user disable --now okou-node.service\n--user daemon-reload\n"
                }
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
        let output = reinstall(
            home,
            cli(home)
                .env("container", "docker")
                .arg("install")
                .stderr(std::process::Stdio::piped()),
            node,
        );
        assert!(output.status.success(), "{output:?}");
        let stdout = String::from_utf8(output.stdout).unwrap();
        assert!(stdout.contains(
            "test-box is online\nOpen Okou in the same environment.\nType @test-box in a chat"
        ));
        assert!(stdout.contains("You can close this terminal now."));
        assert!(String::from_utf8_lossy(&output.stderr).contains("loginctl enable-linger"));
        let calls = fs::read_to_string(home.join("calls")).unwrap();
        assert!(calls.contains("--user daemon-reload\n--user enable okou-node.service\n--user restart okou-node.service"));
        assert!(calls.lines().last().unwrap().starts_with("show-user "));
        assert!(!calls.contains("enable-linger"));
    }

    #[test]
    fn login_screen_requires_an_explicit_yes_on_a_supported_terminal() {
        use std::io::Write;
        use std::process::Stdio;

        for (session, answer, sudo, enabled) in [
            ("default", "yes", Some(0), false),
            ("greeter", "yes", Some(0), true),
            ("user", "y", Some(0), true),
            ("greeter", "", Some(0), false),
            ("greeter", "n", Some(0), false),
            ("greeter", "yes", Some(1), false),
            ("greeter", "yes", None, false),
            ("wayland-greeter", "yes", Some(0), false),
            ("noninteractive", "yes", Some(0), false),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let home = dir.path();
            let path = enrolled(home);
            let node = RunningNode::acquire(&path, Instance::Service, &identity()).unwrap();
            node.set_connected(true).unwrap();
            command(
                home,
                "systemctl",
                r#"echo "$*" >> "$HOME/calls"
case "$1" in show) echo gdm.service;; esac"#,
            );
            command(home, "id", "echo 126");
            command(
                home,
                "loginctl",
                r#"case "$1" in
show-seat) echo c1;;
show-session) echo Class="$CLASS"; echo Type="$DISPLAY_TYPE";;
show-user) echo yes;;
esac"#,
            );
            if let Some(status) = sudo {
                command(
                    home,
                    "sudo",
                    &format!(r#"/bin/cat > "$HOME/bundle"; exit {status}"#),
                );
            }
            let tty = nix::pty::openpty(None, None).unwrap();
            let mut terminal = fs::File::from(tty.master);
            writeln!(terminal, "{answer}").unwrap();
            let mut install = cli(home);
            install.arg("install");
            if session != "default" {
                install.arg("--login-screen");
            }
            install
                .env(
                    "CLASS",
                    if matches!(session, "user" | "default") {
                        "user"
                    } else {
                        "greeter"
                    },
                )
                .env(
                    "DISPLAY_TYPE",
                    if session == "wayland-greeter" {
                        "wayland"
                    } else {
                        "x11"
                    },
                )
                .stdin(Stdio::from(tty.slave.try_clone().unwrap()));
            if session != "noninteractive" {
                install.stderr(Stdio::from(tty.slave));
            }
            let out = reinstall(home, &mut install, node);
            assert!(out.status.success(), "{out:?}");
            assert!(String::from_utf8_lossy(&out.stdout).contains("is online"));
            let bundle = home.join("bundle");
            assert_eq!(bundle.exists(), enabled || sudo == Some(1), "{session}");
            let calls = fs::read_to_string(home.join("calls")).unwrap();
            if enabled {
                let files: [String; 3] =
                    serde_json::from_slice(&fs::read(bundle).unwrap()).unwrap();
                assert_eq!(files[0], include_str!("../src/node/screen.py"));
                assert_eq!(files[1], include_str!("../linux/okou-gdm-screen@.service"));
                assert_eq!(files[2], include_str!("../linux/okou-gdm-screen.socket"));
                assert!(calls.contains("--user restart okou-node.service"));
            } else {
                assert!(
                    calls.contains(
                        "--user enable okou-node.service\n--user restart okou-node.service"
                    )
                );
            }
        }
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
        let stdout = String::from_utf8_lossy(&out.stdout);
        assert!(!stdout.contains("is online"));
        assert!(!stdout.contains("https://app.okou.ai"));
    }
}

#[tokio::test]
async fn update_supervisor_verifies_the_candidate_binary() {
    let binary = std::path::Path::new(env!("CARGO_BIN_EXE_okou-node"));
    okou_node::update::check_candidate(binary, env!("CARGO_PKG_VERSION"))
        .await
        .unwrap();
    assert!(
        okou_node::update::check_candidate(binary, "wrong-version")
            .await
            .is_err()
    );
}
