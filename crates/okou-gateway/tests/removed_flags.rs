//! Flags removed from the CLI fail with guidance instead of being ignored, so a
//! service unit installed with them stops rather than silently widening access.

use std::process::Command;

#[test]
fn rejects_the_removed_no_shell_flag_with_reinstall_guidance() {
    let home = tempfile::tempdir().unwrap();
    for subcommand in ["run", "install"] {
        let output = Command::new(env!("CARGO_BIN_EXE_okou-gateway"))
            .args([subcommand, "--no-shell"])
            .env("HOME", home.path())
            .output()
            .unwrap();
        assert!(
            !output.status.success(),
            "{subcommand} --no-shell must fail"
        );
        let stderr = String::from_utf8_lossy(&output.stderr);
        assert!(
            stderr.contains("`--no-shell` has been removed"),
            "{subcommand}: {stderr}"
        );
        assert_eq!(
            std::fs::read_dir(home.path()).unwrap().count(),
            0,
            "{subcommand} --no-shell must not write anything"
        );
    }
}
