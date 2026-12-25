#![cfg(test)]

use okou_node::instance::{Identity, Instance, RunningNode};
use std::fs;
use std::os::unix::fs::{PermissionsExt, symlink};
use std::path::Path;
use std::process::Command;

fn cli(home: &Path) -> Command {
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_okou-node"));
    cmd.env_clear()
        .env("HOME", home)
        .env("PATH", home)
        .arg("doctor");
    cmd
}

fn config(home: &Path) -> std::path::PathBuf {
    let path = home.join(".config/okou/node.json");
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(&path,r#"{"apiUrl":"http://127.0.0.1:1","installationId":"example","hostCredential":"private-test-value"}"#).unwrap();
    path
}

#[test]
fn doctor_reports_missing_enrollment_without_installing_or_creating_state() {
    let home = tempfile::tempdir().unwrap();
    for fix in [false, true] {
        let mut doctor = cli(home.path());
        if fix {
            doctor.arg("--fix");
        }
        let out = doctor.output().unwrap();
        assert_eq!(out.status.code(), Some(1));
        assert!(
            String::from_utf8(out.stdout)
                .unwrap()
                .contains("okou-node login")
        );
        assert_eq!(fs::read_dir(home.path()).unwrap().count(), 0);
    }
}

#[test]
fn fix_repairs_only_private_config_mode_and_rechecks() {
    let home = tempfile::tempdir().unwrap();
    let path = config(home.path());
    fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
    let bytes = fs::read(&path).unwrap();
    for (args, expected, mode) in [
        (vec![], "Expected 0600", 0o644),
        (vec!["--fix"], "FIXED", 0o600),
        (vec!["--fix"], "OK ", 0o600),
    ] {
        let out = cli(home.path()).args(args).output().unwrap();
        assert_eq!(out.status.code(), Some(1), "service is still stopped");
        let stdout = String::from_utf8(out.stdout).unwrap();
        assert!(stdout.contains(expected), "{stdout}");
        assert!(!stdout.contains("private-test-value"));
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            mode
        );
        assert_eq!(fs::read(&path).unwrap(), bytes);
    }
}

#[test]
fn fix_rejects_redirected_configuration() {
    let home = tempfile::tempdir().unwrap();
    let path = config(home.path());
    let other = home.path().join("other");
    fs::rename(&path, &other).unwrap();
    fs::set_permissions(&other, fs::Permissions::from_mode(0o644)).unwrap();
    symlink(&other, path).unwrap();
    let out = cli(home.path()).arg("--fix").output().unwrap();
    assert_eq!(out.status.code(), Some(2));
    assert_eq!(
        fs::metadata(&other).unwrap().permissions().mode() & 0o777,
        0o644
    );
}

#[test]
fn fix_preserves_a_running_node_with_different_enrollment() {
    let home = tempfile::tempdir().unwrap();
    let path = config(home.path());
    let identity = Identity::new("http://127.0.0.1:1", "other", "other", "other".into());
    let node = RunningNode::acquire(&path, Instance::Service, &identity).unwrap();
    node.set_connected(true).unwrap();
    let out = cli(home.path()).arg("--fix").output().unwrap();
    assert_eq!(out.status.code(), Some(1));
    assert!(
        String::from_utf8(out.stdout)
            .unwrap()
            .contains("Different enrollment")
    );
    assert!(
        okou_node::instance::status(&path)
            .unwrap()
            .unwrap()
            .connected
    );
}

#[cfg(target_os = "linux")]
#[test]
fn failed_enabled_service_is_started_but_disabled_units_are_untouched() {
    let home = tempfile::tempdir().unwrap();
    config(home.path());
    let unit = okou_node::service::service_file(home.path()).unwrap();
    fs::create_dir_all(unit.path.parent().unwrap()).unwrap();
    fs::write(unit.path, "[Service]").unwrap();
    let ctl = home.path().join("systemctl");
    fs::write(
        &ctl,
        r#"#!/bin/sh
case "$2" in
is-enabled) echo "$MODE";;
is-failed) exit 0;;
start) echo "$3" > "$HOME/attempt"; exit 1;;
*) exit 2;;
esac"#,
    )
    .unwrap();
    fs::set_permissions(&ctl, fs::Permissions::from_mode(0o700)).unwrap();
    let marker = home.path().join("attempt");
    for mode in ["disabled", "enabled"] {
        let out = cli(home.path())
            .env("MODE", mode)
            .arg("--fix")
            .output()
            .unwrap();
        if mode == "disabled" {
            assert_eq!(out.status.code(), Some(1));
            assert!(!marker.exists());
        } else {
            assert_eq!(fs::read_to_string(&marker).unwrap().trim(), unit.name);
            assert_eq!(out.status.code(), Some(2));
        }
    }
}

#[test]
fn fix_does_not_modify_invalid_config_or_echo_its_contents() {
    let home = tempfile::tempdir().unwrap();
    let path = config(home.path());
    fs::write(&path, r#"{"installationId": "secret-in-invalid-config"}"#).unwrap();
    fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
    let result = cli(home.path()).arg("--fix").output().unwrap();
    assert_eq!(result.status.code(), Some(2));
    assert!(
        !String::from_utf8(result.stderr)
            .unwrap()
            .contains("secret-in-invalid-config")
    );
    assert_eq!(
        fs::metadata(path).unwrap().permissions().mode() & 0o777,
        0o644
    );
}

#[test]
fn online_plain_run_without_a_diagnostic_endpoint_needs_an_update_not_permission_changes() {
    let home = tempfile::tempdir().unwrap();
    let path = config(home.path());
    let identity = Identity::new(
        "http://127.0.0.1:1",
        "example",
        "private-test-value",
        "host".into(),
    );
    let node = RunningNode::acquire(&path, Instance::Foreground, &identity).unwrap();
    node.set_connected(true).unwrap();
    for flags in [vec![], vec!["--fix"]] {
        let result = cli(home.path()).args(flags).output().unwrap();
        assert_eq!(result.status.code(), Some(2));
        let stdout = String::from_utf8(result.stdout).unwrap();
        assert!(stdout.contains("Plain run"), "{stdout}");
        assert!(stdout.contains("Online"), "{stdout}");
        let stderr = String::from_utf8(result.stderr).unwrap();
        assert!(
            stderr.contains("Desktop permissions are unknown"),
            "{stderr}"
        );
        assert!(stderr.contains("Update the running Node"), "{stderr}");
        assert!(
            okou_node::instance::status(&path)
                .unwrap()
                .unwrap()
                .connected
        );
    }
}

#[cfg(any(target_os = "linux", target_os = "macos"))]
#[test]
fn hooks_subcommand_reports_installs_and_uninstalls_non_interactively() {
    let home = tempfile::tempdir().unwrap();
    let run_hooks = |args: &[&str]| {
        Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .env_clear()
            .env("HOME", home.path())
            .env("PATH", home.path())
            .arg("hooks")
            .args(args)
            .output()
            .unwrap()
    };

    // No CLIs installed yet -> all cli_not_found.
    let initial = run_hooks(&["status", "--json"]);
    assert!(initial.status.success(), "{:?}", initial);
    let initial_json: serde_json::Value = serde_json::from_slice(&initial.stdout).unwrap();
    assert_eq!(initial_json["claude"], "cli_not_found");
    assert_eq!(initial_json["codex"], "cli_not_found");
    assert_eq!(initial_json["antigravity"], "cli_not_found");

    // Simulate Claude Code present via ~/.claude directory.
    fs::create_dir_all(home.path().join(".claude")).unwrap();
    let missing = run_hooks(&["status", "--json"]);
    assert!(missing.status.success());
    let missing_json: serde_json::Value = serde_json::from_slice(&missing.stdout).unwrap();
    assert_eq!(missing_json["claude"], "missing");

    let installed = run_hooks(&["install", "--json"]);
    assert!(installed.status.success(), "{:?}", installed);
    let installed_json: serde_json::Value = serde_json::from_slice(&installed.stdout).unwrap();
    assert_eq!(installed_json["health"]["claude"], "ready");
    assert_eq!(installed_json["codexNeedsManualTrust"], false);

    let uninstalled = run_hooks(&["uninstall", "--json"]);
    assert!(uninstalled.status.success(), "{:?}", uninstalled);
    let uninstalled_json: serde_json::Value = serde_json::from_slice(&uninstalled.stdout).unwrap();
    assert_eq!(uninstalled_json["claude"], "missing");

    // A config Okou cannot parse fails visibly and keeps the user's content.
    let settings = home.path().join(".claude/settings.json");
    let commented = "{ // my notes\n}";
    fs::write(&settings, commented).unwrap();
    let rejected = run_hooks(&["install", "--json"]);
    assert!(!rejected.status.success());
    let stderr = String::from_utf8(rejected.stderr).unwrap();
    assert!(stderr.contains("not valid JSON"), "{stderr}");
    assert_eq!(fs::read_to_string(&settings).unwrap(), commented);
}

/// A Codex CLI that lists Okou's hook as untrusted and cannot save its config.
#[cfg(any(target_os = "linux", target_os = "macos"))]
#[test]
fn hooks_install_reports_codex_as_untrusted_when_trust_cannot_be_saved() {
    let home = tempfile::tempdir().unwrap();
    fs::create_dir_all(home.path().join(".codex")).unwrap();
    let codex = home.path().join("codex");
    fs::write(
        &codex,
        r#"#!/bin/sh
while read -r line; do
  id=${line#*\"id\":}
  id=${id%%[,\}]*}
  case "$line" in
    *hooks/list*) printf '{"id":%s,"result":{"data":[{"hooks":[{"command":"%s hook-relay --harness codex","key":"k","currentHash":"h","enabled":true,"trustStatus":"untrusted"}]}]}}\n' "$id" "$NODE" ;;
    *config/batchWrite*) printf '{"id":%s,"error":{"code":-32603,"message":"read-only config"}}\n' "$id" ;;
    *) printf '{"id":%s,"result":{}}\n' "$id" ;;
  esac
done
"#,
    )
    .unwrap();
    fs::set_permissions(&codex, fs::Permissions::from_mode(0o700)).unwrap();

    let node = env!("CARGO_BIN_EXE_okou-node");
    let out = Command::new(node)
        .env_clear()
        .env("HOME", home.path())
        .env("PATH", home.path())
        .env("NODE", node)
        .args(["hooks", "install", "--json"])
        .output()
        .unwrap();
    assert!(out.status.success(), "{out:?}");
    let result: serde_json::Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(result["health"]["codex"], "untrusted");
    assert_eq!(result["codexNeedsManualTrust"], true);
}
