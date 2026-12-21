use super::{ToolOomMode, allocate_runtime_memory, wait_for_offender_exit};
use std::fs;
use std::process::{Command, Stdio};
use std::time::Instant;

#[test]
fn workload_oom_prepares_the_full_competing_allocation() -> Result<(), String> {
    let bytes = 128 * 1024;
    let allocation = allocate_runtime_memory(ToolOomMode::WorkloadLimit, bytes)?;
    for buffer in allocation {
        assert_eq!(buffer.len(), bytes / 2);
        assert!(buffer.iter().all(|&byte| byte == 1));
    }
    Ok(())
}

#[test]
fn workload_oom_timeout_reports_both_groups() -> Result<(), Box<dyn std::error::Error>> {
    let dir = tempfile::tempdir()?;
    let workload = dir.path();
    let offender = workload.join("tools/tool-2");
    fs::create_dir_all(&offender)?;
    fs::write(workload.join("memory.max"), "337367040\n")?;
    fs::write(workload.join("memory.current"), "322555904\n")?;
    fs::write(workload.join("memory.peak"), "330854400\n")?;
    fs::write(workload.join("memory.events"), "max 0\noom 0\noom_kill 0\n")?;
    fs::write(offender.join("memory.max"), "max\n")?;
    fs::write(offender.join("memory.current"), "138412032\n")?;
    fs::write(offender.join("memory.peak"), "146800640\n")?;
    fs::write(offender.join("memory.events"), "oom_group_kill 0\n")?;

    // The open pipe keeps the child alive until the expired wait returns.
    let mut child = Command::new("cat").stdin(Stdio::piped()).spawn()?;
    let result = wait_for_offender_exit(
        ToolOomMode::WorkloadLimit,
        &mut child,
        Instant::now(),
        workload,
        &offender,
    );
    assert!(child.wait()?.success());
    let error = result.unwrap_err();
    for field in [
        "offender Bash tool did not exit",
        "wait_budget_ms=0",
        "wait_ms=",
        "workload_max=337367040",
        "workload_current=322555904",
        "workload_peak=330854400",
        "workload_events=",
        "\"oom_kill\": 0",
        "offender_current=138412032",
        "offender_peak=146800640",
        "offender_max=max",
        "offender_events=",
        "\"oom_group_kill\": 0",
    ] {
        assert!(error.contains(field), "missing {field} in {error}");
    }
    Ok(())
}
