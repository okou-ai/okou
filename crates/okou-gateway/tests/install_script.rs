use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::process::Command;

use httpmock::prelude::*;
use sha2::{Digest, Sha256};

#[tokio::test]
async fn install_script_downloads_verifies_checksum_and_installs_binary() {
    let temp = tempfile::tempdir().unwrap();
    let stage = temp.path().join("stage");
    fs::create_dir_all(&stage).unwrap();

    // Build a tiny executable stand-in binary and pack it as okou-gateway-linux-<arch>.tar.gz.
    let fake_bin = stage.join("okou-gateway");
    fs::write(&fake_bin, "#!/bin/sh\necho 'okou-gateway 0.62.0'\n").unwrap();
    fs::set_permissions(&fake_bin, fs::Permissions::from_mode(0o755)).unwrap();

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
    let asset_name = format!("okou-gateway-{os}-{asset_arch}.tar.gz");
    let archive_path = temp.path().join(&asset_name);

    let tar_status = Command::new("tar")
        .args(["-czf"])
        .arg(&archive_path)
        .arg("-C")
        .arg(&stage)
        .arg("okou-gateway")
        .status()
        .unwrap();
    assert!(tar_status.success());

    let archive_bytes = fs::read(&archive_path).unwrap();
    let digest: String = Sha256::digest(&archive_bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let checksums = format!("{digest}  {asset_name}\n");

    let server = MockServer::start_async().await;
    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200)
                .body(r#"{"crates/okou-gateway": "0.62.0"}"#);
        })
        .await;

    let asset_path = format!("/releases/download/okou-gateway-v0.62.0/{asset_name}");
    let archive_clone = archive_bytes.clone();
    server
        .mock_async(move |when, then| {
            when.method(GET).path(asset_path.as_str());
            then.status(200).body(archive_clone.clone());
        })
        .await;

    let sums_clone = checksums.clone();
    server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/releases/download/okou-gateway-v0.62.0/SHA256SUMS");
            then.status(200).body(sums_clone.clone());
        })
        .await;

    let install_dir = temp.path().join("bin");
    let script_path = format!("{}/install.sh", env!("CARGO_MANIFEST_DIR"));

    let output = Command::new("sh")
        .arg(&script_path)
        .env("HOME", temp.path())
        .env("OKOU_GATEWAY_INSTALL_DIR", &install_dir)
        .env(
            "OKOU_GATEWAY_MANIFEST_URL",
            format!("{}/.release-please-manifest.json", server.base_url()),
        )
        .env(
            "OKOU_GATEWAY_BASE_URL",
            format!(
                "{}/releases/download/okou-gateway-v0.62.0",
                server.base_url()
            ),
        )
        .output()
        .unwrap();

    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );

    let installed = install_dir.join("okou-gateway");
    assert!(installed.is_file());
    let version_out = Command::new(&installed).arg("--version").output().unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-gateway 0.62.0"
    );

    // Tampered checksum must fail closed without overwriting binary.
    let bad_server = MockServer::start_async().await;
    let bad_asset_path = format!("/releases/{asset_name}");
    let bad_archive = archive_bytes.clone();
    bad_server
        .mock_async(move |when, then| {
            when.method(GET).path(bad_asset_path.as_str());
            then.status(200).body(bad_archive.clone());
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
            "OKOU_GATEWAY_BASE_URL",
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
    assert!(!bad_install_dir.join("okou-gateway").exists());
}
