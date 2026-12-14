use std::fs;
use std::process::Command;

use httpmock::prelude::*;
use sha2::{Digest, Sha256};

#[tokio::test]
async fn install_script_downloads_verifies_checksum_and_installs_binary() {
    let temp = tempfile::tempdir().unwrap();
    let binary_bytes = b"#!/bin/sh\necho 'okou-node 0.62.0'\n".to_vec();

    let arch = std::env::consts::ARCH;
    let os = match std::env::consts::OS {
        "linux" => "linux",
        "macos" => "darwin",
        other => other,
    };
    let asset_arch = if os == "darwin" && arch == "aarch64" {
        "arm64"
    } else {
        arch
    };
    let asset_name = format!("okou-node-{os}-{asset_arch}");

    let digest: String = Sha256::digest(&binary_bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let checksums = format!("{digest}  {asset_name}\n");

    let server = MockServer::start_async().await;
    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "0.62.0"}"#);
        })
        .await;

    let asset_path = format!("/releases/download/okou-node-v0.62.0/{asset_name}");
    let bin_clone = binary_bytes.clone();
    server
        .mock_async(move |when, then| {
            when.method(GET).path(asset_path.as_str());
            then.status(200).body(bin_clone.clone());
        })
        .await;

    let sums_clone = checksums.clone();
    server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v0.62.0/SHA256SUMS");
            then.status(200).body(sums_clone.clone());
        })
        .await;

    let install_dir = temp.path().join("bin");
    let script_path = format!("{}/install.sh", env!("CARGO_MANIFEST_DIR"));

    let mut installer = Command::new("sh");
    installer
        .arg(&script_path)
        .env("HOME", temp.path())
        .env("OKOU_NODE_INSTALL_DIR", &install_dir)
        .env(
            "OKOU_NODE_MANIFEST_URL",
            format!("{}/.release-please-manifest.json", server.base_url()),
        )
        .env(
            "OKOU_NODE_BASE_URL",
            format!("{}/releases/download/okou-node-v0.62.0", server.base_url()),
        );
    let output = installer.output().unwrap();

    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );

    let installed = install_dir.join("okou-node");
    assert!(installed.is_file());
    let version_out = Command::new(&installed).arg("--version").output().unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 0.62.0"
    );

    // An existing service still starts its original executable after upgrading.
    let previous = install_dir.join("okou-gateway");
    fs::rename(&installed, &previous).unwrap();
    fs::write(&previous, b"old version").unwrap();
    assert!(installer.output().unwrap().status.success());
    let upgraded = Command::new(&previous).arg("--version").output().unwrap();
    assert!(upgraded.status.success());
    assert_eq!(upgraded.stdout, version_out.stdout);

    // Tampered checksum must fail closed without writing the binary.
    let bad_server = MockServer::start_async().await;
    let bad_asset_path = format!("/releases/{asset_name}");
    let bad_bin = binary_bytes.clone();
    bad_server
        .mock_async(move |when, then| {
            when.method(GET).path(bad_asset_path.as_str());
            then.status(200).body(bad_bin.clone());
        })
        .await;
    bad_server
        .mock_async(move |when, then| {
            when.method(GET).path("/releases/SHA256SUMS");
            then.status(200)
                .body(format!("{}  {asset_name}\n", "0".repeat(64)));
        })
        .await;

    let bad_install_dir = temp.path().join("bad-bin");
    let bad_out = Command::new("sh")
        .arg(&script_path)
        .args(["--version", "0.62.0", "--dir"])
        .arg(&bad_install_dir)
        .env("HOME", temp.path())
        .env(
            "OKOU_NODE_BASE_URL",
            format!("{}/releases", bad_server.base_url()),
        )
        .output()
        .unwrap();
    assert!(!bad_out.status.success());
    assert!(
        String::from_utf8_lossy(&bad_out.stderr).contains("checksum mismatch"),
        "stderr: {}",
        String::from_utf8_lossy(&bad_out.stderr)
    );
    assert!(!bad_install_dir.join("okou-node").exists());

    // Confirm no tar dependency is needed: ensure the installed bytes match verbatim.
    assert_eq!(fs::read(&installed).unwrap(), binary_bytes);
}

#[test]
fn upgrade_reuses_the_enrolled_host_and_installed_service() {
    let home = tempfile::tempdir().unwrap();
    let config = home.path().join(".config/okou");
    fs::create_dir_all(&config).unwrap();
    fs::write(
        config.join("gateway.json"),
        r#"{"apiUrl":"https://api.okou.ai","installationId":"previous-installation","hostCredential":"local-test-credential"}"#,
    ).unwrap();
    #[cfg(target_os = "macos")]
    let service = home
        .path()
        .join("Library/LaunchAgents/ai.okou.gateway.plist");
    #[cfg(not(target_os = "macos"))]
    let service = home
        .path()
        .join(".config/systemd/user/okou-gateway.service");
    fs::create_dir_all(service.parent().unwrap()).unwrap();
    fs::write(&service, "previous service").unwrap();

    let run = |command| {
        let output = Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .env_clear()
            .env("HOME", home.path())
            .arg(command)
            .output()
            .unwrap();
        assert!(output.status.success(), "{output:?}");
        String::from_utf8(output.stdout).unwrap()
    };
    let status = run("status");
    assert!(status.contains("previous-installation"));
    assert!(
        status
            .lines()
            .any(|line| line.starts_with("Enrolled:") && line.ends_with("yes"))
    );
    run("install");
    assert!(fs::read_to_string(&service).unwrap().contains("okou-node"));
    run("uninstall");
    assert!(!service.exists());
}

#[test]
fn upgrade_stops_when_the_previous_service_cannot_be_inspected() {
    let home = tempfile::tempdir().unwrap();
    #[cfg(target_os = "macos")]
    let service = home
        .path()
        .join("Library/LaunchAgents/ai.okou.gateway.plist");
    #[cfg(not(target_os = "macos"))]
    let service = home
        .path()
        .join(".config/systemd/user/okou-gateway.service");
    fs::create_dir_all(service.parent().unwrap()).unwrap();
    std::os::unix::fs::symlink(&service, &service).unwrap();

    for command in ["install", "status", "uninstall"] {
        let output = Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .env_clear()
            .env("HOME", home.path())
            .arg(command)
            .output()
            .unwrap();
        assert!(!output.status.success(), "{command}: {output:?}");
    }
    assert_eq!(fs::read_dir(service.parent().unwrap()).unwrap().count(), 1);
}

#[test]
fn install_script_help_works_when_piped_via_stdin() {
    use std::io::Write;
    use std::process::Stdio;

    let script_path = format!("{}/install.sh", env!("CARGO_MANIFEST_DIR"));
    let script = fs::read(&script_path).unwrap();
    let mut child = Command::new("sh")
        .args(["-s", "--", "--help"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    child.stdin.take().unwrap().write_all(&script).unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "piped --help failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let stdout = String::from_utf8(output.stdout).expect("help output must be valid UTF-8");
    assert!(stdout.contains("Install okou-node"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_VERSION"), "{stdout}");
}

#[test]
fn service_update_preference_is_local_to_the_installation() {
    let temp = tempfile::tempdir().unwrap();
    let exe = temp.path().join("okou-node");
    fs::copy(env!("CARGO_BIN_EXE_okou-node"), &exe).unwrap();
    let run = |args: &[&str]| {
        let output = Command::new(&exe)
            .env("HOME", temp.path())
            .args(args)
            .output()
            .unwrap();
        assert!(output.status.success(), "{output:?}");
        String::from_utf8(output.stdout).unwrap()
    };
    for (option, state) in [("--enable", "true"), ("--disable", "false")] {
        run(&["update", option]);
        assert!(
            run(&["status"])
                .lines()
                .any(|line| line.starts_with("Auto update:") && line.ends_with(state))
        );
    }
}
