use std::fs;
use std::path::Path;
use std::process::Command;

use httpmock::prelude::*;
use sha2::{Digest, Sha256};

fn current_asset_name() -> String {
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
    format!("okou-node-{os}-{asset_arch}")
}

fn script_path() -> String {
    format!("{}/install.sh", env!("CARGO_MANIFEST_DIR"))
}

fn fake_binary_and_checksums(version: &str, asset_name: &str) -> (Vec<u8>, String) {
    let binary_bytes = format!("#!/bin/sh\necho 'okou-node {version}'\n").into_bytes();
    let digest: String = Sha256::digest(&binary_bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let checksums = format!("{digest}  {asset_name}\n");
    (binary_bytes, checksums)
}

async fn mock_complete_release<'a>(
    server: &'a MockServer,
    version: &str,
    asset_name: &str,
) -> (httpmock::Mock<'a>, httpmock::Mock<'a>) {
    let (binary_bytes, checksums) = fake_binary_and_checksums(version, asset_name);
    let sums_path = format!("/releases/v{version}/SHA256SUMS");
    let asset_path = format!("/releases/v{version}/{asset_name}");

    let sums_mock = server
        .mock_async(move |when, then| {
            when.method(GET).path(sums_path.as_str());
            then.status(200).body(checksums.clone());
        })
        .await;
    let asset_mock = server
        .mock_async(move |when, then| {
            when.method(GET).path(asset_path.as_str());
            then.status(200).body(binary_bytes.clone());
        })
        .await;
    (sums_mock, asset_mock)
}

fn installer_command(home: &Path, install_dir: &Path, server: &MockServer) -> Command {
    let mut cmd = Command::new("sh");
    cmd.arg(script_path())
        .env("HOME", home)
        .env("OKOU_NODE_INSTALL_DIR", install_dir)
        .env(
            "OKOU_NODE_MANIFEST_URL",
            format!("{}/manifest.json", server.base_url()),
        )
        .env(
            "OKOU_NODE_RELEASE_URL_PREFIX",
            format!("{}/releases", server.base_url()),
        )
        .env_remove("OKOU_NODE_VERSION")
        .env_remove("OKOU_NODE_BASE_URL")
        .env_remove("OKOU_NODE_VERIFY_ATTESTATION");
    cmd
}

#[tokio::test]
async fn install_script_downloads_verifies_checksum_and_installs_binary() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();
    let (binary_bytes, checksums) = fake_binary_and_checksums("0.62.0", &asset_name);

    let server = MockServer::start_async().await;
    server
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200).body(
                r#"{"schemaVersion": 1, "version": "0.62.0", "pubDate": "2026-12-18T00:00:00.000Z"}"#,
            );
        })
        .await;

    let asset_path = format!("/releases/v0.62.0/{asset_name}");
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
            when.method(GET).path("/releases/v0.62.0/SHA256SUMS");
            then.status(200).body(sums_clone.clone());
        })
        .await;

    let install_dir = temp.path().join("bin");
    let script = script_path();

    let mut installer = Command::new("sh");
    installer
        .arg(&script)
        .env("HOME", temp.path())
        .env("OKOU_NODE_INSTALL_DIR", &install_dir)
        .env(
            "OKOU_NODE_MANIFEST_URL",
            format!("{}/manifest.json", server.base_url()),
        )
        .env(
            "OKOU_NODE_BASE_URL",
            format!("{}/releases/v0.62.0", server.base_url()),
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
        .arg(&script)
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

#[tokio::test]
async fn install_script_resolves_latest_version_from_r2_manifest_and_releases_prefix() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();

    // Pretty-printed manifest (as written by publish-okou-node-r2.sh).
    let pretty_server = MockServer::start_async().await;
    pretty_server
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200).body(
                "{\n  \"schemaVersion\": 1,\n  \"version\": \"1.28.0\",\n  \"pubDate\": \"2026-12-18T00:00:00.000Z\"\n}\n",
            );
        })
        .await;
    let (sums_mock, asset_mock) =
        mock_complete_release(&pretty_server, "1.28.0", &asset_name).await;

    let install_dir = temp.path().join("pretty-bin");
    let output = installer_command(temp.path(), &install_dir, &pretty_server)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    sums_mock.assert_calls_async(1).await;
    asset_mock.assert_calls_async(1).await;
    let version_out = Command::new(install_dir.join("okou-node"))
        .arg("--version")
        .output()
        .unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 1.28.0"
    );

    // Compact single-line manifest (as returned by node-install-worker /manifest.json).
    let compact_server = MockServer::start_async().await;
    compact_server
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200).body(
                r#"{"schemaVersion":1,"version":"1.29.0","pubDate":"2026-12-19T00:00:00.000Z"}"#,
            );
        })
        .await;
    let (compact_sums, compact_asset) =
        mock_complete_release(&compact_server, "1.29.0", &asset_name).await;

    let compact_dir = temp.path().join("compact-bin");
    let compact_out = installer_command(temp.path(), &compact_dir, &compact_server)
        .output()
        .unwrap();
    assert!(
        compact_out.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&compact_out.stdout),
        String::from_utf8_lossy(&compact_out.stderr)
    );
    compact_sums.assert_calls_async(1).await;
    compact_asset.assert_calls_async(1).await;
    let compact_version = Command::new(compact_dir.join("okou-node"))
        .arg("--version")
        .output()
        .unwrap();
    assert_eq!(
        String::from_utf8_lossy(&compact_version.stdout).trim(),
        "okou-node 1.29.0"
    );
}

#[tokio::test]
async fn install_script_fails_closed_on_invalid_manifest_missing_assets_and_http_errors() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();

    // 1. Unsupported schemaVersion -> fail closed
    let s_bad_schema = MockServer::start_async().await;
    s_bad_schema
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200)
                .body(r#"{"schemaVersion": 2, "version": "1.28.0"}"#);
        })
        .await;
    let dir_bad_schema = temp.path().join("bin-bad-schema");
    let out_bad_schema = installer_command(temp.path(), &dir_bad_schema, &s_bad_schema)
        .output()
        .unwrap();
    assert!(!out_bad_schema.status.success());
    assert!(!dir_bad_schema.join("okou-node").exists());

    // 2. Prerelease version in manifest -> fail closed
    let s_prerelease = MockServer::start_async().await;
    s_prerelease
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200)
                .body(r#"{"schemaVersion": 1, "version": "1.28.0-beta.1"}"#);
        })
        .await;
    let dir_prerelease = temp.path().join("bin-prerelease");
    let out_prerelease = installer_command(temp.path(), &dir_prerelease, &s_prerelease)
        .output()
        .unwrap();
    assert!(!out_prerelease.status.success());
    assert!(!dir_prerelease.join("okou-node").exists());

    // 3. HTTP 404 on SHA256SUMS -> fail closed for unpinned, --version, OKOU_NODE_VERSION, and OKOU_NODE_BASE_URL
    let s404 = MockServer::start_async().await;
    s404.mock_async(|when, then| {
        when.method(GET).path("/manifest.json");
        then.status(200)
            .body(r#"{"schemaVersion": 1, "version": "1.28.0"}"#);
    })
    .await;
    s404.mock_async(|when, then| {
        when.method(GET).path("/releases/v1.28.0/SHA256SUMS");
        then.status(404).body("Not Found");
    })
    .await;
    let dir_404 = temp.path().join("bin-404");
    let out_404 = installer_command(temp.path(), &dir_404, &s404)
        .output()
        .unwrap();
    assert!(!out_404.status.success());
    assert!(
        String::from_utf8_lossy(&out_404.stderr).contains("HTTP 404"),
        "stderr: {}",
        String::from_utf8_lossy(&out_404.stderr)
    );
    assert!(!dir_404.join("okou-node").exists());

    let flag_dir = temp.path().join("flag-bin");
    let flag_out = installer_command(temp.path(), &flag_dir, &s404)
        .args(["--version", "1.28.0"])
        .output()
        .unwrap();
    assert!(!flag_out.status.success());
    assert!(!flag_dir.join("okou-node").exists());

    let env_dir = temp.path().join("env-bin");
    let env_out = installer_command(temp.path(), &env_dir, &s404)
        .env("OKOU_NODE_VERSION", "1.28.0")
        .output()
        .unwrap();
    assert!(!env_out.status.success());
    assert!(!env_dir.join("okou-node").exists());

    let base_dir = temp.path().join("base-bin");
    let base_out = installer_command(temp.path(), &base_dir, &s404)
        .env(
            "OKOU_NODE_BASE_URL",
            format!("{}/releases/v1.28.0", s404.base_url()),
        )
        .output()
        .unwrap();
    assert!(!base_out.status.success());
    assert!(!base_dir.join("okou-node").exists());

    // 4. Missing current platform asset in SHA256SUMS -> fail closed without downloading binary
    let s_missing_asset = MockServer::start_async().await;
    s_missing_asset
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200)
                .body(r#"{"schemaVersion": 1, "version": "1.28.0"}"#);
        })
        .await;
    let other_asset = if asset_name == "okou-node-linux-x86_64" {
        "okou-node-darwin-arm64"
    } else {
        "okou-node-linux-x86_64"
    };
    s_missing_asset
        .mock_async(move |when, then| {
            when.method(GET).path("/releases/v1.28.0/SHA256SUMS");
            then.status(200)
                .body(format!("{}  {other_asset}\n", "a".repeat(64)));
        })
        .await;
    let missing_asset_path = format!("/releases/v1.28.0/{asset_name}");
    let missing_asset_mock = s_missing_asset
        .mock_async(move |when, then| {
            when.method(GET).path(missing_asset_path.as_str());
            then.status(200).body("should not be downloaded");
        })
        .await;
    let dir_missing = temp.path().join("bin-missing-asset");
    let out_missing = installer_command(temp.path(), &dir_missing, &s_missing_asset)
        .output()
        .unwrap();
    assert!(!out_missing.status.success());
    assert!(
        String::from_utf8_lossy(&out_missing.stderr).contains("not found in SHA256SUMS"),
        "stderr: {}",
        String::from_utf8_lossy(&out_missing.stderr)
    );
    missing_asset_mock.assert_calls_async(0).await;
    assert!(!dir_missing.join("okou-node").exists());

    // 5. HTTP 500 on SHA256SUMS -> fail closed
    let s500 = MockServer::start_async().await;
    s500.mock_async(|when, then| {
        when.method(GET).path("/manifest.json");
        then.status(200)
            .body(r#"{"schemaVersion": 1, "version": "1.28.0"}"#);
    })
    .await;
    s500.mock_async(|when, then| {
        when.method(GET).path("/releases/v1.28.0/SHA256SUMS");
        then.status(500).body("Internal Server Error");
    })
    .await;
    let dir_500 = temp.path().join("bin-500");
    let out_500 = installer_command(temp.path(), &dir_500, &s500)
        .output()
        .unwrap();
    assert!(!out_500.status.success());
    assert!(
        String::from_utf8_lossy(&out_500.stderr).contains("HTTP 500"),
        "stderr: {}",
        String::from_utf8_lossy(&out_500.stderr)
    );
    assert!(!dir_500.join("okou-node").exists());

    // 6. SHA256 mismatch on unpinned manifest install -> fail closed
    let s_bad_sha = MockServer::start_async().await;
    s_bad_sha
        .mock_async(|when, then| {
            when.method(GET).path("/manifest.json");
            then.status(200)
                .body(r#"{"schemaVersion": 1, "version": "1.28.0"}"#);
        })
        .await;
    let bad_sums_body = format!("{}  {asset_name}\n", "0".repeat(64));
    s_bad_sha
        .mock_async(move |when, then| {
            when.method(GET).path("/releases/v1.28.0/SHA256SUMS");
            then.status(200).body(bad_sums_body.clone());
        })
        .await;
    let bad_asset_path = format!("/releases/v1.28.0/{asset_name}");
    s_bad_sha
        .mock_async(move |when, then| {
            when.method(GET).path(bad_asset_path.as_str());
            then.status(200).body("tampered binary");
        })
        .await;
    let dir_bad_sha = temp.path().join("bin-bad-sha");
    let out_bad_sha = installer_command(temp.path(), &dir_bad_sha, &s_bad_sha)
        .output()
        .unwrap();
    assert!(!out_bad_sha.status.success());
    assert!(
        String::from_utf8_lossy(&out_bad_sha.stderr).contains("checksum mismatch"),
        "stderr: {}",
        String::from_utf8_lossy(&out_bad_sha.stderr)
    );
    assert!(!dir_bad_sha.join("okou-node").exists());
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

    let run = |command: &str| {
        let output = Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .env_clear()
            .env("PATH", home.path())
            .env("HOME", home.path())
            .args(command.split_whitespace())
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
    run("install --no-start");
    assert!(fs::read_to_string(&service).unwrap().contains("okou-node"));
    // Never address a developer's actual launchd domain from a temp HOME.
    #[cfg(target_os = "linux")]
    {
        use std::os::unix::fs::PermissionsExt;
        let ctl = home.path().join("systemctl");
        fs::write(&ctl, "#!/bin/sh\necho \"$*\" >> \"$HOME/calls\"\n").unwrap();
        fs::set_permissions(&ctl, fs::Permissions::from_mode(0o700)).unwrap();
        run("uninstall");
        assert_eq!(
            fs::read_to_string(home.path().join("calls")).unwrap(),
            "--user disable --now okou-gateway.service\n--user daemon-reload\n"
        );
        assert!(!service.exists());
    }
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

    for command in ["install --no-start", "status", "uninstall"] {
        let output = Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .env_clear()
            .env("HOME", home.path())
            .args(command.split_whitespace())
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
    assert!(stdout.contains("https://node.okou.ai"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_VERSION"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_MANIFEST_URL"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_RELEASE_URL_PREFIX"), "{stdout}");
}

#[tokio::test]
async fn install_script_replaces_existing_binary_atomically_without_leaving_temp_files() {
    use std::io::Read;
    use std::os::unix::fs::MetadataExt;

    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();
    let server = MockServer::start_async().await;

    let (old_bin, _) = fake_binary_and_checksums("1.15.0", &asset_name);
    mock_complete_release(&server, "1.15.0", &asset_name).await;
    mock_complete_release(&server, "1.16.0", &asset_name).await;

    let install_dir = temp.path().join("bin");
    let first = installer_command(temp.path(), &install_dir, &server)
        .args(["--version", "1.15.0"])
        .output()
        .unwrap();
    assert!(
        first.status.success(),
        "initial install failed: {}",
        String::from_utf8_lossy(&first.stderr)
    );

    let installed = install_dir.join("okou-node");
    let old_ino = fs::metadata(&installed).unwrap().ino();
    let mut old_handle = fs::File::open(&installed).unwrap();

    let upgrade = installer_command(temp.path(), &install_dir, &server)
        .args(["--version", "1.16.0"])
        .output()
        .unwrap();
    assert!(
        upgrade.status.success(),
        "upgrade failed: {}",
        String::from_utf8_lossy(&upgrade.stderr)
    );

    let new_ino = fs::metadata(&installed).unwrap().ino();
    assert_ne!(old_ino, new_ino, "upgrade should replace binary via rename");

    let mut old_bytes = Vec::new();
    old_handle.read_to_end(&mut old_bytes).unwrap();
    assert_eq!(old_bytes, old_bin);

    let version_out = Command::new(&installed).arg("--version").output().unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 1.16.0"
    );

    let leftover_temps: Vec<_> = fs::read_dir(&install_dir)
        .unwrap()
        .filter_map(|e| e.ok())
        .filter(|e| {
            e.file_name()
                .to_string_lossy()
                .starts_with(".okou-node.tmp.")
        })
        .collect();
    assert!(
        leftover_temps.is_empty(),
        "leftover staging files: {leftover_temps:?}"
    );
}
