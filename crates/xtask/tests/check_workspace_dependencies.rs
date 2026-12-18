use std::error::Error;
use std::fs;
use std::io;
use std::path::Path;
use std::process::{Command, Output};

use tempfile::TempDir;

#[test]
fn accepts_valid_workspace_and_member_manifests() -> Result<(), Box<dyn Error>> {
    let repository = repository_with_manifests(
        r#"[workspace]
members = ["lib-a", "lib-default", "app"]

[workspace.dependencies]
lib-a = { path = "lib-a" }
lib-default = { path = "lib-default", default-features = false }
alpha = { version = "1", default-features = false }
beta.version = "2"
beta.default-features = false

[workspace.dependencies.gamma]
version = "3"
default-features = false
"#,
        &[
            (
                "lib-a",
                r#"[package]
name = "lib-a"
version = "0.1.0"

[features]
default = []
extra = []
"#,
            ),
            (
                "lib-default",
                r#"[package]
name = "lib-default"
version = "0.1.0"

[features]
default = ["extra"]
extra = []
"#,
            ),
            (
                "app",
                r#"[package]
name = "app"
version = "0.1.0"

[dependencies]
lib-a.workspace = true
lib-default = { workspace = true, features = ["extra"] }
alpha = { workspace = true, features = ["std"], optional = true }

[dependencies.gamma]
workspace = true
features = ["alloc"]

[dev-dependencies]
beta = { workspace = true }

[build-dependencies]
alpha = { workspace = true }

[target.'cfg(unix)'.dependencies]
beta = { workspace = true, features = ["unix"] }
"#,
            ),
        ],
    )?;

    let output = run_check(repository.path())?;

    assert!(
        output.status.success(),
        "check failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    Ok(())
}

#[test]
fn rejects_root_workspace_dependency_violations_with_line_numbers() -> Result<(), Box<dyn Error>> {
    let repository = repository_with_manifests(
        r#"[workspace]
members = ["lib-a", "with-default"]

[workspace.dependencies]
shorthand = "1"
missing-df = { version = "1" }
enabled-df = { version = "1", default-features = true }
with-features = { version = "1", default-features = false, features = ["std"] }
internal-features = { path = "lib-a", features = ["extra"] }
internal-df = { path = "lib-a", default-features = true }
legacy-df = { version = "1", default_features = false }
with-default = { path = "with-default" }
outside = { path = "../outside" }
"#,
        &[
            (
                "lib-a",
                r#"[package]
name = "lib-a"
version = "0.1.0"

[features]
extra = []
"#,
            ),
            (
                "with-default",
                r#"[package]
name = "with-default"
version = "0.1.0"

[features]
default = ["extra"]
extra = []
"#,
            ),
        ],
    )?;

    let output = run_check(repository.path())?;
    let stderr = String::from_utf8(output.stderr)?;

    assert!(!output.status.success());
    assert!(stderr.contains("crates/Cargo.toml:5:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:6:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:7:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:8:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:9:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:10:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:11:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:12:"), "{stderr}");
    assert!(stderr.contains("crates/Cargo.toml:13:"), "{stderr}");

    Ok(())
}

#[test]
fn rejects_member_dependency_violations_across_sections() -> Result<(), Box<dyn Error>> {
    let repository = repository_with_manifests(
        r#"[workspace]
members = ["app"]

[workspace.dependencies]
alpha = { version = "1", default-features = false }
beta = { version = "1", default-features = false }
"#,
        &[(
            "app",
            r#"[package]
name = "app"
version = "0.1.0"

[dependencies]
inline-str = "1"
inline-table = { version = "1", default-features = false }
ws-false = { workspace = false, version = "1" }
alpha = { workspace = true, default-features = true }
beta.workspace = true
beta.default-features = false

[dev-dependencies]
dev-inline = "0.1"
alpha = { workspace = true, default_features = false }

[build-dependencies.sub]
version = "1"
default-features = false

[target.'cfg(unix)'.dependencies]
target-inline = { version = "0.2", default-features = false }

[dev_dependencies]
legacy-dev = "0.3"

[target.'cfg(unix)'.build_dependencies]
legacy-build = { workspace = true, default-features = true }
"#,
        )],
    )?;

    let output = run_check(repository.path())?;
    let stderr = String::from_utf8(output.stderr)?;

    assert!(!output.status.success());
    assert!(stderr.contains("crates/app/Cargo.toml:6:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:7:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:8:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:9:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:11:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:14:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:15:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:17:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:19:"), "{stderr}");
    assert!(stderr.contains("crates/app/Cargo.toml:22:"), "{stderr}");
    assert!(
        stderr.contains("crates/app/Cargo.toml:24:")
            && stderr.contains("deprecated `dev_dependencies`"),
        "{stderr}"
    );
    assert!(stderr.contains("crates/app/Cargo.toml:25:"), "{stderr}");
    assert!(
        stderr.contains("crates/app/Cargo.toml:27:")
            && stderr.contains("deprecated `build_dependencies`"),
        "{stderr}"
    );
    assert!(stderr.contains("crates/app/Cargo.toml:28:"), "{stderr}");

    Ok(())
}

#[test]
fn rejects_missing_or_unsupported_workspace_member() -> Result<(), Box<dyn Error>> {
    let missing_repo = repository_with_manifests(
        r#"[workspace]
members = ["missing-crate"]

[workspace.dependencies]
"#,
        &[],
    )?;
    let missing_output = run_check(missing_repo.path())?;
    let missing_stderr = String::from_utf8(missing_output.stderr)?;
    assert!(!missing_output.status.success());
    assert!(
        missing_stderr.contains("crates/missing-crate/Cargo.toml"),
        "{missing_stderr}"
    );

    let glob_repo = repository_with_manifests(
        r#"[workspace]
members = ["*"]

[workspace.dependencies]
"#,
        &[],
    )?;
    let glob_output = run_check(glob_repo.path())?;
    let glob_stderr = String::from_utf8(glob_output.stderr)?;
    assert!(!glob_output.status.success());
    assert!(
        glob_stderr.contains("unsupported or unsafe [workspace].members entry"),
        "{glob_stderr}"
    );

    Ok(())
}

fn repository_with_manifests(
    root_manifest: &str,
    members: &[(&str, &str)],
) -> Result<TempDir, Box<dyn Error>> {
    let repository = tempfile::tempdir()?;
    let crates_dir = repository.path().join("crates");
    fs::create_dir_all(&crates_dir)?;
    fs::write(crates_dir.join("Cargo.toml"), root_manifest)?;

    for (member, manifest) in members {
        let member_dir = crates_dir.join(member);
        fs::create_dir_all(&member_dir)?;
        fs::write(member_dir.join("Cargo.toml"), manifest)?;
    }

    let status = Command::new("git")
        .args(["init", "--quiet"])
        .current_dir(repository.path())
        .status()?;
    assert!(status.success());

    Ok(repository)
}

fn run_check(repository: &Path) -> io::Result<Output> {
    Command::new(env!("CARGO_BIN_EXE_xtask"))
        .arg("check-workspace-dependencies")
        .current_dir(repository)
        .output()
}
