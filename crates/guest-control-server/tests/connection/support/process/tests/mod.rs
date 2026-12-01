use super::*;

#[test]
fn pid_alive_detects_live_group_after_leader_is_reaped() {
    use std::os::unix::process::CommandExt;

    let pid_path = unique_pid_path("reaped-leader-live-group");
    let mut group_guard = ProcessGroupFileGuard::new(pid_path.as_str());
    let mut child = std::process::Command::new("sh")
        .arg("-c")
        .arg(format!(
            "printf '%s' \"$$\" > '{}'; sleep 30 & exit 0",
            pid_path.as_str()
        ))
        .process_group(0)
        .spawn()
        .unwrap();
    let pid = group_guard.read_pid();

    child.wait().unwrap();

    assert!(
        pid_alive(pid),
        "live process group should remain visible after leader is reaped"
    );
    kill_pid_group(pid);
    wait_for_pid_exit(pid, "test cleanup for reaped leader live group");
    group_guard.disarm();
}
