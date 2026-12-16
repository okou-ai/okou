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
    let sums_path = format!("/releases/download/okou-node-v{version}/SHA256SUMS");
    let asset_path = format!("/releases/download/okou-node-v{version}/{asset_name}");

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
            format!("{}/.release-please-manifest.json", server.base_url()),
        )
        .env(
            "OKOU_NODE_RELEASE_URL_PREFIX",
            format!("{}/releases/download", server.base_url()),
        )
        .env(
            "OKOU_NODE_REFS_URL",
            format!(
                "{}/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v",
                server.base_url()
            ),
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
    let script = script_path();

    let mut installer = Command::new("sh");
    installer
        .arg(&script)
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
async fn install_script_manifest_fast_path_skips_refs_api() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();
    let server = MockServer::start_async().await;

    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;
    let (sums_mock, asset_mock) = mock_complete_release(&server, "1.16.0", &asset_name).await;
    let refs_mock = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200).body("[]");
        })
        .await;

    let install_dir = temp.path().join("bin");
    let output = installer_command(temp.path(), &install_dir, &server)
        .output()
        .unwrap();

    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    assert!(
        !String::from_utf8_lossy(&output.stdout).contains("falling back"),
        "stdout: {}",
        String::from_utf8_lossy(&output.stdout)
    );

    sums_mock.assert_calls_async(1).await;
    asset_mock.assert_calls_async(1).await;
    refs_mock.assert_calls_async(0).await;

    let version_out = Command::new(install_dir.join("okou-node"))
        .arg("--version")
        .output()
        .unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 1.16.0"
    );
}

#[tokio::test]
async fn install_script_falls_back_on_manifest_404_with_numeric_semver_sort() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();
    let server = MockServer::start_async().await;

    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;

    let manifest_sums = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
            then.status(404).body("Not Found");
        })
        .await;

    // Mix compact and pretty-printed JSON, include lexicographically higher 1.9.0,
    // prerelease tag, duplicate 1.10.0, and url fields containing refs/tags/...
    let refs_body = r#"[{"ref":"refs/tags/okou-node-v1.9.0","url":"https://api.github.com/repos/okou-ai/okou/git/refs/tags/okou-node-v9.9.9"},{"ref":"refs/tags/okou-node-v1.10.0","url":"https://api.github.com/repos/okou-ai/okou/git/refs/tags/okou-node-v1.10.0"},{"ref":"refs/tags/okou-node-v1.17.0-rc.1"},
  {
    "ref": "refs/tags/okou-node-v1.16.0",
    "url": "https://api.github.com/repos/okou-ai/okou/git/refs/tags/okou-node-v1.16.0"
  },
  {
    "ref" : "refs/tags/okou-node-v1.10.0"
  }
]"#;
    let refs_mock = server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200).body(refs_body);
        })
        .await;

    let (v10_sums, v10_asset) = mock_complete_release(&server, "1.10.0", &asset_name).await;
    let (v9_sums, v9_asset) = mock_complete_release(&server, "1.9.0", &asset_name).await;
    let prerelease_sums = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.17.0-rc.1/SHA256SUMS");
            then.status(200).body("should not be requested");
        })
        .await;
    let url_fake_sums = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v9.9.9/SHA256SUMS");
            then.status(200).body("should not be requested");
        })
        .await;

    let install_dir = temp.path().join("bin");
    let output = installer_command(temp.path(), &install_dir, &server)
        .output()
        .unwrap();

    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {stdout}\nstderr: {stderr}"
    );
    assert!(
        stdout.contains(
            "okou-node v1.16.0 release assets are not ready yet; falling back to v1.10.0"
        ),
        "stdout: {stdout}"
    );

    // Manifest version was tried once and skipped during fallback probing.
    manifest_sums.assert_calls_async(1).await;
    refs_mock.assert_calls_async(1).await;
    v10_sums.assert_calls_async(1).await;
    v10_asset.assert_calls_async(1).await;
    v9_sums.assert_calls_async(0).await;
    v9_asset.assert_calls_async(0).await;
    prerelease_sums.assert_calls_async(0).await;
    url_fake_sums.assert_calls_async(0).await;

    let version_out = Command::new(install_dir.join("okou-node"))
        .arg("--version")
        .output()
        .unwrap();
    assert!(version_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 1.10.0"
    );
}

#[tokio::test]
async fn install_script_skips_incomplete_candidates_and_caps_fallback_probes() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();

    // Case 1: skip candidate with 404 SHA256SUMS, candidate missing $ASSET in SHA256SUMS,
    // and candidate whose binary asset 404s, then install the next complete release.
    let server = MockServer::start_async().await;
    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;
    server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
            then.status(404);
        })
        .await;
    server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200).body(
                r#"[{"ref":"refs/tags/okou-node-v1.15.0"},{"ref":"refs/tags/okou-node-v1.15.1"},{"ref":"refs/tags/okou-node-v1.15.2"},{"ref":"refs/tags/okou-node-v1.15.3"},{"ref":"refs/tags/okou-node-v1.16.0"}]"#,
            );
        })
        .await;

    // 1.15.3: SHA256SUMS 404
    let v153_sums = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.15.3/SHA256SUMS");
            then.status(404);
        })
        .await;

    // 1.15.2: SHA256SUMS present but lacks current platform asset
    let other_asset = if asset_name == "okou-node-linux-x86_64" {
        "okou-node-darwin-arm64"
    } else {
        "okou-node-linux-x86_64"
    };
    let v152_sums = server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.15.2/SHA256SUMS");
            then.status(200)
                .body(format!("{}  {other_asset}\n", "a".repeat(64)));
        })
        .await;
    let v152_asset_path = format!("/releases/download/okou-node-v1.15.2/{asset_name}");
    let v152_asset = server
        .mock_async(move |when, then| {
            when.method(GET).path(v152_asset_path.as_str());
            then.status(200).body("should not be downloaded");
        })
        .await;

    // 1.15.1: SHA256SUMS lists $ASSET, but binary asset returns 404
    let v151_sums_body = format!("{}  {asset_name}\n", "b".repeat(64));
    let v151_sums = server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.15.1/SHA256SUMS");
            then.status(200).body(v151_sums_body.clone());
        })
        .await;
    let v151_asset_path = format!("/releases/download/okou-node-v1.15.1/{asset_name}");
    let v151_asset = server
        .mock_async(move |when, then| {
            when.method(GET).path(v151_asset_path.as_str());
            then.status(404);
        })
        .await;

    // 1.15.0: complete
    let (v150_sums, v150_asset) = mock_complete_release(&server, "1.15.0", &asset_name).await;

    let install_dir = temp.path().join("bin");
    let output = installer_command(temp.path(), &install_dir, &server)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "install.sh failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    v153_sums.assert_calls_async(1).await;
    v152_sums.assert_calls_async(1).await;
    v152_asset.assert_calls_async(0).await;
    v151_sums.assert_calls_async(1).await;
    v151_asset.assert_calls_async(1).await;
    v150_sums.assert_calls_async(1).await;
    v150_asset.assert_calls_async(1).await;

    let version_out = Command::new(install_dir.join("okou-node"))
        .arg("--version")
        .output()
        .unwrap();
    assert_eq!(
        String::from_utf8_lossy(&version_out.stdout).trim(),
        "okou-node 1.15.0"
    );

    // Case 2: cap fallback probing at top 10 non-manifest candidates and fail with guidance.
    let cap_server = MockServer::start_async().await;
    cap_server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "2.0.0"}"#);
        })
        .await;
    cap_server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v2.0.0/SHA256SUMS");
            then.status(404);
        })
        .await;

    let mut refs_entries = vec![r#"{"ref":"refs/tags/okou-node-v2.0.0"}"#.to_string()];
    for minor in 1..=12 {
        refs_entries.push(format!(r#"{{"ref":"refs/tags/okou-node-v1.{minor}.0"}}"#));
    }
    let cap_refs_body = format!("[{}]", refs_entries.join(","));
    cap_server
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200).body(cap_refs_body.clone());
        })
        .await;

    // Top 10 remaining candidates (1.12.0 down to 1.3.0) return 404.
    for minor in 3..=12 {
        let path = format!("/releases/download/okou-node-v1.{minor}.0/SHA256SUMS");
        cap_server
            .mock_async(move |when, then| {
                when.method(GET).path(path.as_str());
                then.status(404);
            })
            .await;
    }
    // 11th candidate (1.2.0) has complete assets and must NOT be probed.
    let (eleventh_sums, eleventh_asset) =
        mock_complete_release(&cap_server, "1.2.0", &asset_name).await;

    let cap_install_dir = temp.path().join("cap-bin");
    let cap_out = installer_command(temp.path(), &cap_install_dir, &cap_server)
        .output()
        .unwrap();
    assert!(!cap_out.status.success());
    let cap_stderr = String::from_utf8_lossy(&cap_out.stderr);
    assert!(cap_stderr.contains("--version"), "stderr: {cap_stderr}");
    assert!(
        cap_stderr.contains("OKOU_NODE_VERSION"),
        "stderr: {cap_stderr}"
    );
    eleventh_sums.assert_calls_async(0).await;
    eleventh_asset.assert_calls_async(0).await;
    assert!(!cap_install_dir.join("okou-node").exists());
}

#[tokio::test]
async fn install_script_pinned_or_base_url_404_fails_closed() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();
    let server = MockServer::start_async().await;

    server
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;
    server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
            then.status(404);
        })
        .await;
    let refs_mock = server
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200)
                .body(r#"[{"ref":"refs/tags/okou-node-v1.15.1"}]"#);
        })
        .await;
    let (fallback_sums, fallback_asset) =
        mock_complete_release(&server, "1.15.1", &asset_name).await;

    // 1. Explicit --version flag -> fail closed
    let flag_dir = temp.path().join("flag-bin");
    let flag_out = installer_command(temp.path(), &flag_dir, &server)
        .args(["--version", "1.16.0"])
        .output()
        .unwrap();
    assert!(!flag_out.status.success());
    assert!(!flag_dir.join("okou-node").exists());

    // 2. Explicit OKOU_NODE_VERSION env var -> fail closed
    let env_dir = temp.path().join("env-bin");
    let env_out = installer_command(temp.path(), &env_dir, &server)
        .env("OKOU_NODE_VERSION", "1.16.0")
        .output()
        .unwrap();
    assert!(!env_out.status.success());
    assert!(!env_dir.join("okou-node").exists());

    // 3. Explicit OKOU_NODE_BASE_URL (even with unpinned manifest) -> fail closed
    let base_dir = temp.path().join("base-bin");
    let base_out = installer_command(temp.path(), &base_dir, &server)
        .env(
            "OKOU_NODE_BASE_URL",
            format!("{}/releases/download/okou-node-v1.16.0", server.base_url()),
        )
        .output()
        .unwrap();
    assert!(!base_out.status.success());
    assert!(!base_dir.join("okou-node").exists());

    refs_mock.assert_calls_async(0).await;
    fallback_sums.assert_calls_async(0).await;
    fallback_asset.assert_calls_async(0).await;
}

#[tokio::test]
async fn install_script_non_404_and_checksum_errors_fail_closed() {
    let temp = tempfile::tempdir().unwrap();
    let asset_name = current_asset_name();

    // 1. Manifest version returning HTTP 500 -> fail closed without fallback
    let s500 = MockServer::start_async().await;
    s500.mock_async(|when, then| {
        when.method(GET).path("/.release-please-manifest.json");
        then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
    })
    .await;
    s500.mock_async(|when, then| {
        when.method(GET)
            .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
        then.status(500).body("Internal Server Error");
    })
    .await;
    let s500_refs = s500
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200)
                .body(r#"[{"ref":"refs/tags/okou-node-v1.15.1"}]"#);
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
    s500_refs.assert_calls_async(0).await;
    assert!(!dir_500.join("okou-node").exists());

    // 2. Fallback candidate returning non-404 (HTTP 403) -> stop probing and fail closed
    let s403 = MockServer::start_async().await;
    s403.mock_async(|when, then| {
        when.method(GET).path("/.release-please-manifest.json");
        then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
    })
    .await;
    s403.mock_async(|when, then| {
        when.method(GET)
            .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
        then.status(404);
    })
    .await;
    s403.mock_async(|when, then| {
        when.method(GET)
            .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
        then.status(200).body(
            r#"[{"ref":"refs/tags/okou-node-v1.15.1"},{"ref":"refs/tags/okou-node-v1.15.0"}]"#,
        );
    })
    .await;
    s403.mock_async(|when, then| {
        when.method(GET)
            .path("/releases/download/okou-node-v1.15.1/SHA256SUMS");
        then.status(403).body("Forbidden");
    })
    .await;
    let (v150_sums, _) = mock_complete_release(&s403, "1.15.0", &asset_name).await;
    let dir_403 = temp.path().join("bin-403");
    let out_403 = installer_command(temp.path(), &dir_403, &s403)
        .output()
        .unwrap();
    assert!(!out_403.status.success());
    v150_sums.assert_calls_async(0).await;
    assert!(!dir_403.join("okou-node").exists());

    // 3. matching-refs API returning HTTP 403 rate limit -> fail closed with guidance
    let s_refs_err = MockServer::start_async().await;
    s_refs_err
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;
    s_refs_err
        .mock_async(|when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
            then.status(404);
        })
        .await;
    s_refs_err
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(403).body("API rate limit exceeded");
        })
        .await;
    let dir_refs_err = temp.path().join("bin-refs-err");
    let out_refs_err = installer_command(temp.path(), &dir_refs_err, &s_refs_err)
        .output()
        .unwrap();
    assert!(!out_refs_err.status.success());
    let refs_stderr = String::from_utf8_lossy(&out_refs_err.stderr);
    assert!(refs_stderr.contains("HTTP 403"), "stderr: {refs_stderr}");
    assert!(refs_stderr.contains("--version"), "stderr: {refs_stderr}");
    assert!(
        refs_stderr.contains("OKOU_NODE_VERSION"),
        "stderr: {refs_stderr}"
    );
    assert!(!dir_refs_err.join("okou-node").exists());

    // 4. SHA256 mismatch on unpinned manifest install -> fail closed without fallback
    let s_bad_sha = MockServer::start_async().await;
    s_bad_sha
        .mock_async(|when, then| {
            when.method(GET).path("/.release-please-manifest.json");
            then.status(200).body(r#"{"crates/okou-node": "1.16.0"}"#);
        })
        .await;
    let bad_sums_body = format!("{}  {asset_name}\n", "0".repeat(64));
    s_bad_sha
        .mock_async(move |when, then| {
            when.method(GET)
                .path("/releases/download/okou-node-v1.16.0/SHA256SUMS");
            then.status(200).body(bad_sums_body.clone());
        })
        .await;
    let bad_asset_path = format!("/releases/download/okou-node-v1.16.0/{asset_name}");
    s_bad_sha
        .mock_async(move |when, then| {
            when.method(GET).path(bad_asset_path.as_str());
            then.status(200).body("tampered binary");
        })
        .await;
    let bad_sha_refs = s_bad_sha
        .mock_async(|when, then| {
            when.method(GET)
                .path("/repos/okou-ai/okou/git/matching-refs/tags/okou-node-v");
            then.status(200)
                .body(r#"[{"ref":"refs/tags/okou-node-v1.15.1"}]"#);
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
    bad_sha_refs.assert_calls_async(0).await;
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
    assert!(stdout.contains("OKOU_NODE_VERSION"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_RELEASE_URL_PREFIX"), "{stdout}");
    assert!(stdout.contains("OKOU_NODE_REFS_URL"), "{stdout}");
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
