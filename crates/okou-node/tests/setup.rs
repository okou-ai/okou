#![cfg(test)]

use httpmock::prelude::*;
use serde_json::json;
use std::fs;
use std::io::Write;
use std::path::Path;
use std::process::{Command, Stdio};

fn cli(home: &Path) -> Command {
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_okou-node"));
    cmd.env_clear()
        .env("HOME", home)
        .env("PATH", "/usr/bin:/bin");
    cmd
}

fn terminal(cmd: &mut Command, answers: &str) -> std::process::ExitStatus {
    let tty = nix::pty::openpty(None, None).unwrap();
    let mut input = fs::File::from(tty.master);
    writeln!(input, "{answers}\x04").unwrap();
    cmd.stdin(Stdio::from(tty.slave.try_clone().unwrap()))
        .stdout(Stdio::from(tty.slave))
        .status()
        .unwrap()
}

#[test]
fn path_repair_needs_an_interactive_yes_and_preserves_the_profile() {
    let dir = tempfile::tempdir().unwrap();
    let canonical = dir.path().canonicalize().unwrap();
    let home = canonical.as_path();
    let bin = home.join(".local/bin");
    fs::create_dir_all(&bin).unwrap();
    let exe = bin.join("okou-node");
    fs::copy(env!("CARGO_BIN_EXE_okou-node"), &exe).unwrap();
    let profile = home.join(".zshrc");
    fs::write(&profile, "# local configuration").unwrap();
    let doctor = || {
        let mut cmd = Command::new(&exe);
        cmd.env_clear()
            .env("HOME", home)
            .env("PATH", "/usr/bin:/bin")
            .env("SHELL", "/bin/zsh")
            .arg("doctor");
        cmd
    };
    let check = doctor().output().unwrap();
    assert!(
        String::from_utf8(check.stdout)
            .unwrap()
            .contains("~/.local/bin/okou-node doctor --fix")
    );
    doctor().arg("--fix").output().unwrap();
    terminal(doctor().arg("--fix"), "n\n");
    assert_eq!(
        fs::read_to_string(&profile).unwrap(),
        "# local configuration"
    );
    for _ in 0..2 {
        terminal(doctor().arg("--fix"), "y\n");
    }
    let text = fs::read_to_string(&profile).unwrap();
    assert!(text.starts_with("# local configuration\n"));
    assert_eq!(text.matches("# Okou Node").count(), 1);
    let check = Command::new("sh")
        .env_clear()
        .env("HOME", home)
        .env("PATH", "/usr/bin:/bin")
        .args(["-c", r#". "$HOME/.zshrc" && command -v okou-node"#])
        .output()
        .unwrap();
    assert_eq!(
        String::from_utf8(check.stdout).unwrap().trim(),
        exe.to_str().unwrap()
    );
    let shadow = home.join("okou-node");
    fs::write(&shadow, "another install").unwrap();
    terminal(
        doctor()
            .arg("--fix")
            .env("PATH", home)
            .env("SHELL", "/bin/bash"),
        "yes\n",
    );
    assert!(!home.join(".bashrc").exists());
    assert!(!home.join(".bash_profile").exists());

    let target = home.join("other");
    fs::rename(&profile, &target).unwrap();
    fs::write(&target, "unrelated").unwrap();
    std::os::unix::fs::symlink(&target, &profile).unwrap();
    terminal(doctor().arg("--fix").stderr(Stdio::null()), "y\n");
    assert_eq!(fs::read_to_string(target).unwrap(), "unrelated");
}

#[test]
fn guided_sign_in_saves_only_the_host_credential_and_respects_foreground_choice() {
    let home = tempfile::tempdir().unwrap();
    let server = MockServer::start();
    let base = server.base_url();
    server.mock(|when, then| {
        when.path("/.well-known/oauth-protected-resource/mcp");
        then.json_body(json!({"resource":format!("{base}/mcp"),"authorization_servers":[base]}));
    });
    server.mock(|when, then| {
        when.path("/.well-known/oauth-authorization-server");
        then.json_body(json!({
            "issuer": base,
            "device_authorization_endpoint": format!("{base}/device"),
            "token_endpoint": format!("{base}/token")
        }));
    });
    let start = server.mock(|when, then| {
        when.method(POST).path("/device");
        then.json_body(json!({
            "device_code": "private",
            "user_code": "ABCD-EFGH",
            "verification_uri": "https://example.test/login",
            "expires_in": 120,
            "interval": 2
        }));
    });
    server.mock(|when, then| {
        when.method(POST).path("/token");
        then.json_body(json!({"access_token":"transient","expires_in":600}));
    });
    let device_id = uuid::Uuid::new_v4();
    let enroll = server.mock(|when, then| {
        when.method(POST)
            .path("/api/computer-use/hosts/enroll")
            .header("authorization", "Bearer transient");
        then.json_body(json!({"hostId":device_id,"hostCredential":"saved"}));
    });
    let setup = || {
        let mut cmd = cli(home.path());
        cmd.arg("setup")
            .env("OKOU_API_URL", &base)
            .env("OKOU_NODE_CLIENT_ID", "test")
            .env("SSH_TTY", "/dev/pts/1");
        cmd
    };
    assert!(!setup().output().unwrap().status.success());
    start.assert_calls(0);
    for _ in 0..2 {
        assert!(terminal(&mut setup(), "n\n").success());
    }
    start.assert_calls(1);
    enroll.assert_calls(1);
    let file = fs::read_to_string(home.path().join(".config/okou/node.json")).unwrap();
    assert!(file.contains("saved") && !file.contains("transient"));
    let config: serde_json::Value = serde_json::from_str(&file).unwrap();
    assert_eq!(config["hostId"], device_id.to_string());
    assert!(config.get("connectionId").is_none());
    let status = cli(home.path())
        .args(["status", "--verbose"])
        .output()
        .unwrap();
    assert!(status.status.success());
    let stdout = String::from_utf8(status.stdout).unwrap();
    let id = stdout
        .lines()
        .find_map(|line| line.strip_prefix("Device ID:"));
    assert_eq!(id.unwrap().trim(), device_id.to_string());
    assert!(!stdout.contains("Host ID:"));
    assert!(
        !okou_node::service::service_file(home.path())
            .unwrap()
            .path
            .exists()
    );
}

#[test]
fn signed_out_install_and_service_give_a_localized_recovery_command() {
    for args in [&["install"][..], &["run", "--service"]] {
        let home = tempfile::tempdir().unwrap();
        let out = cli(home.path())
            .env("LANG", "en_US.UTF-8")
            .env("LC_MESSAGES", "zh_CN.UTF-8")
            .args(args)
            .output()
            .unwrap();
        assert!(!out.status.success(), "{args:?}");
        let error = String::from_utf8(out.stderr).unwrap();
        assert!(
            error.contains("请先登录") && error.contains(" login"),
            "{args:?}: {error}"
        );
    }
}

#[tokio::test]
async fn setup_shows_the_production_link_for_an_already_connected_host() {
    use okou_node::config::{DEFAULT_API_URL, NodeConfig};
    use okou_node::instance::{Identity, Instance, RunningNode};
    use rustix::fs::{OFlags, fcntl_setfl};
    use std::io::{ErrorKind, Read};
    use std::time::Duration;

    let home = tempfile::tempdir().unwrap();
    let path = home.path().join(".config/okou/node.json");
    let config = NodeConfig {
        api_url: DEFAULT_API_URL.into(),
        installation_id: "local-test".into(),
        host_credential: Some("test".into()),
        host_name: Some("test-box".into()),
        device_id: None,
    };
    config.save(&path).unwrap();
    let identity = Identity::new(DEFAULT_API_URL, "local-test", "test", "test-box".into());
    let node = RunningNode::acquire(&path, Instance::Foreground, &identity).unwrap();
    node.set_connected(true).unwrap();

    // macOS discards unread output when the last slave closes. Keep ours through the read.
    let tty = nix::pty::openpty(None, None).unwrap();
    let status = tokio::time::timeout(
        Duration::from_secs(10),
        tokio::process::Command::from(cli(home.path()))
            .arg("setup")
            .stdin(tty.slave.try_clone().unwrap())
            .stdout(tty.slave.try_clone().unwrap())
            .kill_on_drop(true)
            .status(),
    )
    .await
    .expect("connected setup timed out")
    .unwrap();
    assert!(status.success(), "{status}");

    // With the slave open, an empty queue signals WouldBlock instead of EOF.
    fcntl_setfl(&tty.master, OFlags::NONBLOCK).unwrap();
    let mut bytes = Vec::new();
    if let Err(err) = fs::File::from(tty.master).read_to_end(&mut bytes) {
        assert_eq!(err.kind(), ErrorKind::WouldBlock, "{err}");
    }
    let output = String::from_utf8(bytes).unwrap().replace("\r\n", "\n");
    assert!(output.contains("Online · Foreground"), "{output}");
    assert!(
        output.contains("Open https://app.okou.ai\nType @test-box in a chat"),
        "{output}"
    );
}
