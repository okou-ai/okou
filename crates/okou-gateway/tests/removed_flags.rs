//! Flags removed from the CLI fail with guidance instead of being ignored, so a
//! service unit installed with them stops rather than silently widening access.

use std::process::Command;

#[test]
fn rejects_the_removed_flags_with_reinstall_guidance() {
    let home = tempfile::tempdir().unwrap();
    let cases: [(&[&str], &str); 2] = [
        (&["--no-shell"], "`--no-shell` has been removed"),
        (
            &["--allow-dir", "/srv/app"],
            "`--allow-dir` has been removed",
        ),
    ];
    for (flag, message) in cases {
        for subcommand in ["run", "install"] {
            let output = Command::new(env!("CARGO_BIN_EXE_okou-gateway"))
                .arg(subcommand)
                .args(flag)
                .env("HOME", home.path())
                .output()
                .unwrap();
            assert!(!output.status.success(), "{subcommand} {flag:?} must fail");
            let stderr = String::from_utf8_lossy(&output.stderr);
            assert!(stderr.contains(message), "{subcommand} {flag:?}: {stderr}");
            assert_eq!(
                std::fs::read_dir(home.path()).unwrap().count(),
                0,
                "{subcommand} {flag:?} must not write anything"
            );
        }
    }
}
