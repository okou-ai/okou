use std::io::Write;
use std::os::unix::fs::symlink;
use std::os::unix::process::CommandExt;
use std::process::{Command, Stdio};

use guest_contracts::guest_binary::TOOL_EXEC_SHIM_DIR;
use guest_contracts::process_containment::CANONICAL_TOOL_CGROUP_PROCS_ENV;

fn current_process_is_in_canonical_tool_cgroup() -> bool {
    let Ok(contents) = std::fs::read_to_string("/proc/self/cgroup") else {
        return false;
    };
    let Some(path) = contents.lines().find_map(|line| line.strip_prefix("0::")) else {
        return false;
    };
    if guest_contracts::managed_task::is_task_tool_path(path) {
        return true;
    }
    let parts: Vec<&str> = path.split('/').collect();
    matches!(
        parts.as_slice(),
        ["", "vm0-exec", operation, "workload", "tools", tool]
            if operation.starts_with("exec-")
                && operation.len() > "exec-".len()
                && tool
                    .strip_prefix("tool-")
                    .is_some_and(|id| {
                        !id.is_empty()
                            && id.len() <= 20
                            && id.bytes().all(|b| b.is_ascii_digit())
                    })
    )
}

#[test]
fn bash_shim_binary_never_enters_hook_mode_and_fails_closed_without_tool_context() {
    let dir = tempfile::tempdir().expect("create temp shim dir");
    let shim = dir.path().join("bash");
    symlink(env!("CARGO_BIN_EXE_guest-tool-exec"), &shim).expect("symlink bash shim");

    // Passing `hook` as argv[1] with a valid PreToolUse JSON payload on stdin
    // must never invoke the Claude/Codex hook rewriter when launched as `bash`.
    let mut child = Command::new(&shim);
    child
        .arg0("bash")
        .arg("hook")
        .env_remove(CANONICAL_TOOL_CGROUP_PROCS_ENV)
        .current_dir(dir.path())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut spawned = child.spawn().expect("spawn bash shim");
    let _ = spawned.stdin.take().expect("piped stdin").write_all(
        br#"{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"true"}}"#,
    );
    let output = spawned.wait_with_output().expect("wait for bash shim");

    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        !stdout.contains("hookSpecificOutput"),
        "bash shim unexpectedly entered hook mode: stdout={stdout} stderr={stderr}"
    );

    if current_process_is_in_canonical_tool_cgroup() {
        // Inside an already-placed tool cgroup, bash-shim mode passes straight
        // through to /bin/bash (missing script `hook` exits 127) and strips
        // TOOL_EXEC_SHIM_DIR from PATH.
        assert_eq!(output.status.code(), Some(127), "stderr={stderr}");

        let path_with_shim = format!("{TOOL_EXEC_SHIM_DIR}:/usr/bin:/bin");
        let pass_through = Command::new(&shim)
            .arg0("bash")
            .args(["-c", "printf '%s|%s' \"$0\" \"$PATH\""])
            .env("PATH", &path_with_shim)
            .env_remove(CANONICAL_TOOL_CGROUP_PROCS_ENV)
            .output()
            .expect("run bash shim pass-through");
        assert!(pass_through.status.success());
        assert_eq!(
            String::from_utf8_lossy(&pass_through.stdout),
            "bash|/usr/bin:/bin"
        );
    } else {
        // Outside a managed tool cgroup (including runtime cgroups without a
        // placement endpoint or unmanaged host cgroups), bash-shim mode fails
        // closed with exit code 125.
        assert_eq!(output.status.code(), Some(125), "stderr={stderr}");
        assert!(
            stderr.contains("guest tool exec: placement failed:"),
            "unexpected stderr: {stderr}"
        );
    }
}
