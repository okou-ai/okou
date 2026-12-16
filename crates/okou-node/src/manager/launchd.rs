//! Address a loaded job by label even if a previous uninstall removed its plist.
use std::path::Path;
use std::process::Command;
use std::time::{Duration, Instant};

pub(super) fn inspect(ctl: &Path, target: &str) -> Result<Option<String>, String> {
    let output = Command::new(ctl)
        .args(["print", target])
        .output()
        .map_err(|e| e.to_string())?;
    if output.status.success() {
        return Ok(Some(String::from_utf8_lossy(&output.stdout).into_owned()));
    }
    let error = String::from_utf8_lossy(&output.stderr);
    if output.status.code() == Some(113) || error.contains("Could not find service") {
        return Ok(None);
    }
    Err(format!("Cannot inspect {target}: {error}"))
}

pub(super) fn unload(ctl: &Path, target: &str) -> Result<(), String> {
    if inspect(ctl, target)?.is_none() {
        return Ok(());
    }
    super::checked(Command::new(ctl).args(["bootout", target]))?;
    // Older launchctl versions have no bootout --wait.
    let deadline = Instant::now() + Duration::from_secs(30);
    while inspect(ctl, target)?.is_some() {
        if Instant::now() >= deadline {
            return Err(format!("Timed out unloading {target}"));
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    Ok(())
}

// Early launch agents invoked plain run, sometimes through a handover shell.
// Require the exact installed path and command in the loaded job's argv.
pub(super) fn legacy_run(job: &str, exe: &Path) -> bool {
    let mut lines = job.lines().map(str::trim);
    if !job.lines().any(|l| l.trim() == "state = running") || !lines.any(|l| l == "arguments = {") {
        return false;
    }
    let args: Vec<_> = lines.take_while(|l| *l != "}").collect();
    matches!(args.as_slice(), [cli, "run"] | ["/bin/sh", "-c", _, "handover", cli, "run"] if Path::new(cli) == exe)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn bootout_requires_a_loaded_job_and_verifies_removal_without_a_plist() {
        let dir = tempfile::tempdir().unwrap();
        let ctl = dir.path().join("launchctl");
        fs::write(
            &ctl,
            r#"#!/bin/sh
[ "$2" = user/501/ai.okou.node ] || exit 1
case "$1" in
print) [ ! -e "$0.denied" ] || exit 5
       [ -f "$0.loaded" ] || exit 113
       echo running;;
bootout) mv "$0.loaded" "$0.stopped";;
esac
"#,
        )
        .unwrap();
        fs::set_permissions(&ctl, fs::Permissions::from_mode(0o700)).unwrap();
        let label = "user/501/ai.okou.node";
        fs::write(ctl.with_extension("loaded"), "").unwrap();
        unload(&ctl, label).unwrap();
        assert!(ctl.with_extension("stopped").exists());
        unload(&ctl, label).unwrap();
        fs::write(ctl.with_extension("denied"), "").unwrap();
        assert!(unload(&ctl, label).is_err());
    }

    #[test]
    fn legacy_handover_must_run_this_installation() {
        let job = "state = running\n arguments = {\n/bin/sh\n-c\nexec \"$@\"\nhandover\n/dir/okou-node\nrun\n}";
        let cli = Path::new("/dir/okou-node");
        assert!(legacy_run(job, cli));
        assert!(!legacy_run(job, Path::new("/test/okou-node")));
        assert!(!legacy_run(
            &job.replace("run\n}", "run\n--service\n}"),
            cli
        ));
    }
}
