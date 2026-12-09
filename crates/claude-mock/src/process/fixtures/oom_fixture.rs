//! Disposable-Guest tool and task programs used by the registered OOM fixture.

use std::fs::{File, OpenOptions};
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use guest_contracts::managed_task::{TaskHandle, TaskStartup, is_task_runtime_path};

use super::{read_trimmed, validate_tool_cgroup};

pub(super) const STARTUP: &str = "/tmp/vm0-task-oom.startup";
pub(super) const ALLOCATOR_STARTUP: &str = "/tmp/vm0-task-oom-allocator.startup";
pub(super) const RELEASE: &str = "/tmp/vm0-task-oom.release";
pub(super) const READY: &str = "/tmp/vm0-task-oom.ready";
pub(super) const TOOL_ARMED: &str = "/tmp/vm0-tool-oom.armed";
pub(super) const DIAGNOSTICS: &str = "/tmp/vm0-oom-fixture.stderr";
const DIAGNOSTIC_TAIL_BYTES: u64 = 8192;

pub(super) const OFFENDER_SCRIPT: &str = r#"
set -eu
test "$(cat /proc/self/oom_score_adj)" = 1000
exec python3 -u -c "$VM0_TEST_TASK_CONTROLLER"
"#;

pub(super) const LAUNCH_SUPPORT: &str = r#"
import json, math, os, select, subprocess, sys, time

def task_stage(stage):
    # Forked workers share stderr; publish each short stage as one write.
    os.write(sys.stderr.fileno(), ("task OOM stage: " + stage + "\n").encode())

def task_remaining(stage):
    deadline = float(os.environ["VM0_TEST_TASK_DEADLINE"])
    remaining = deadline - time.monotonic()
    if not math.isfinite(deadline) or remaining <= 0:
        raise TimeoutError(stage + ": task fixture deadline expired")
    return remaining

def wait_readable(fd, wakeup_fd=None, stage=None):
    readers = [fd] if wakeup_fd is None else [fd, wakeup_fd]
    while True:
        timeout = None if stage is None else task_remaining(stage)
        readable = select.select(readers, [], [], timeout)[0]
        if not readable:
            return False
        if wakeup_fd is not None and wakeup_fd in readable:
            while True:
                try:
                    if not os.read(wakeup_fd, 64):
                        break
                except BlockingIOError:
                    break
            continue
        return True

def wait_for_allocators(fd, count, wakeup_fd=None):
    task_stage("await all resident allocators")
    with os.fdopen(fd, "rb", buffering=0) as reports:
        pending = count
        while pending:
            if not wait_readable(reports, wakeup_fd, "allocator readiness"):
                raise TimeoutError("allocator readiness: missing worker report")
            ready = os.read(reports.fileno(), pending)
            if not ready:
                raise RuntimeError("allocator readiness: pipe closed with " + str(pending) + " missing reports")
            if ready != b"R" * len(ready):
                raise RuntimeError("allocator readiness: invalid worker report")
            pending -= len(ready)
            task_stage("resident allocators: " + str(count - pending) + "/" + str(count))

def launch(program, stdin=subprocess.DEVNULL):
    read_fd, report_fd = os.pipe()
    child = subprocess.Popen(
        ["/usr/local/bin/guest-task-exec", "--report-fd", str(report_fd),
         "--", "python3", "-u", "-c", program],
        pass_fds=(report_fd,), stdin=stdin,
        stdout=subprocess.DEVNULL)
    os.close(report_fd)
    try:
        with os.fdopen(read_fd) as report:
            assert select.select([report], [], [], task_remaining("task admission"))[0], "task admission timed out"
            startup = json.loads(report.readline(4097))
        assert startup["pid"] == child.pid
        return child, startup
    except BaseException:
        child.kill()
        child.wait(timeout=5)
        raise
"#;

pub(super) const CONTROLLER_PROGRAM: &str = r#"
import os, pathlib
exec(os.environ["VM0_TEST_TASK_SUPPORT"])
task_remaining("controller start")
assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
task_stage("controller launch")
child, startup = launch(os.environ["VM0_TEST_TASK_RUNTIME"], stdin=subprocess.PIPE)
pathlib.Path("/tmp/vm0-task-oom.startup").write_text(json.dumps(startup))
# Publish identity before permitting the runtime to expose its nested marker.
child.stdin.write(b"ready\n")
child.stdin.close()
task_stage("controller await task runtime exit")
status = child.wait(timeout=task_remaining("task runtime exit"))
assert status == 0, "task did not recover from its nested OOM: " + str(status)
subprocess.run(["/usr/local/bin/guest-task-exec", "stop", startup["handle"]],
               check=True, timeout=task_remaining("runtime task cleanup"))
task_stage("controller completed")
"#;

pub(super) const INJECTED_TOOL_PROGRAM: &str = r#"
import os, pathlib, signal, traceback
# The launcher may inherit SIG_IGN; this owner uses SIGINT to unwind cleanup.
signal.signal(signal.SIGINT, signal.default_int_handler)
exec(os.environ["VM0_TEST_TASK_SUPPORT"])
task_remaining("tool controller start")
assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
relative = pathlib.Path("/proc/self/cgroup").read_text().strip().removeprefix("0::")
worker_bytes = int(os.environ["VM0_TEST_OOM_ALLOCATOR_BYTES"]) // 4
ready_read, ready_write = os.pipe()
wakeup_read = wakeup_write = None
children = set()
try:
    for _ in range(4):
        task_remaining("tool allocator launch")
        # SIGINT raises in Python. Register the new child before an interruption
        # can unwind the controller's owner; the child restores its own mask.
        old_mask = signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGINT})
        try:
            pid = os.fork()
        except BaseException:
            signal.pthread_sigmask(signal.SIG_SETMASK, old_mask)
            raise
        if pid == 0:
            try:
                children.clear()
                signal.pthread_sigmask(signal.SIG_SETMASK, old_mask)
                os.close(ready_read)
                task_stage("tool worker allocating pid=" + str(os.getpid()) + " bytes=" + str(worker_bytes))
                assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
                memory = bytearray(worker_bytes)
                memory[::4096] = b"\x01" * ((len(memory) + 4095) // 4096)
                task_stage("tool worker resident pid=" + str(os.getpid()) + " bytes=" + str(len(memory)))
                os.write(ready_write, b"R")
                os.close(ready_write)
                while True:
                    signal.pause()
            except BaseException:
                traceback.print_exc()
            finally:
                os._exit(1)
        children.add(pid)
        signal.pthread_sigmask(signal.SIG_SETMASK, old_mask)
    os.close(ready_write)
    ready_write = None
    # Register a non-blocking signal wakeup pipe after forking so workers never
    # inherit it. Entering wait_for_allocators checks any earlier SIGINT.
    wakeup_read, wakeup_write = os.pipe()
    os.set_blocking(wakeup_read, False)
    os.set_blocking(wakeup_write, False)
    signal.set_wakeup_fd(wakeup_write, warn_on_full_buffer=False)
    wait_for_allocators(ready_read, 4, wakeup_read)
    task_remaining("tool resident marker")
    pathlib.Path(os.environ["VM0_TEST_TOOL_OOM_CGROUP_MARKER"]).write_text(relative)
    task_stage("all four tool allocators resident; awaiting injection handoff")
    if not wait_readable(sys.stdin, wakeup_read, "tool OOM arm"):
        raise TimeoutError("tool OOM arm: missing injection handoff")
    if os.read(sys.stdin.fileno(), 1) != b"I":
        raise RuntimeError("tool OOM arm: invalid injection handoff")
    # Observe without reaping so SIGINT cannot leave a recycled cleanup PID.
    # The shell's sentinel is also our child after exec; its early exit fails
    # preparation just like an allocator exit.
    exited = os.waitid(os.P_ALL, 0, os.WEXITED | os.WNOWAIT | os.WNOHANG)
    if exited is not None:
        children.add(exited.si_pid)
        raise RuntimeError("tool child exited before OOM: pid=" + str(exited.si_pid) + " status=" + str(exited.si_status))
    task_remaining("tool armed marker")
    pathlib.Path(os.environ["VM0_TEST_TOOL_OOM_ARMED_MARKER"]).write_text(relative)
    task_stage("tool controller armed for Guest OOM injection")
    # Linux kills the selected victim before sweeping its OOM group. A worker
    # exit is expected after this handoff; retain the remaining payload until
    # the kernel kills us too. The Rust owner holds the pipe through injection
    # and enforces the original deadline. EOF releases cleanup if it disappears.
    wait_readable(sys.stdin, wakeup_read)
    request = os.read(sys.stdin.fileno(), 1)
    raise RuntimeError("OOM control pipe closed before group termination" if not request
        else "unexpected OOM control input after injection handoff")
finally:
    if wakeup_write is not None:
        signal.set_wakeup_fd(-1)
        os.close(wakeup_write)
    if wakeup_read is not None:
        os.close(wakeup_read)
    if ready_write is not None:
        os.close(ready_write)
    # Every recorded child is still unreaped, including the observed exit, so
    # none of these PIDs can refer to a recycled process during group cleanup.
    for pid in children:
        os.kill(pid, signal.SIGKILL)
    for pid in children:
        os.waitpid(pid, 0)
"#;

pub(super) const RUNTIME_PROGRAM: &str = r#"
import os, pathlib, signal, sys
exec(os.environ["VM0_TEST_TASK_SUPPORT"])
assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
assert sys.stdin.readline() == "ready\n", "task identity was not published"
child, startup = launch(os.environ["VM0_TEST_TASK_ALLOCATOR"])
pathlib.Path("/tmp/vm0-task-oom-allocator.startup").write_text(json.dumps(startup))
task_stage("runtime await nested allocator OOM")
status = child.wait(timeout=task_remaining("nested allocator OOM exit"))
assert status == -signal.SIGKILL, "nested task was not OOM-killed: " + str(status)
subprocess.run(["/usr/local/bin/guest-task-exec", "stop", startup["handle"]],
               check=True, timeout=task_remaining("allocator task cleanup"))
task_stage("nested allocator group exited")
"#;

pub(super) const ALLOCATOR_PROGRAM: &str = r#"
import os, pathlib, signal, subprocess, time
exec(os.environ["VM0_TEST_TASK_SUPPORT"])

assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
relative = pathlib.Path("/proc/self/cgroup").read_text().strip().removeprefix("0::")
assert relative.endswith("/runtime") and relative.count("/tools/task-") == 1
subprocess.Popen(["setsid", "python3", "-c",
                  "import signal,time; signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(3600)"],
                 stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
pathlib.Path("/tmp/vm0-tool-oom-offender.cgroup").write_text(relative)
limit = int(os.environ["VM0_TEST_OOM_ALLOCATOR_BYTES"])
injected = os.environ["VM0_TEST_TASK_INJECTED"] == "1"
if injected:
    ready_read, ready_write = os.pipe()
for _ in range(4):
    if os.fork() == 0:
        if injected:
            os.close(ready_read)
        assert pathlib.Path("/proc/self/oom_score_adj").read_text().strip() == "1000"
        while not pathlib.Path("/tmp/vm0-task-oom.release").exists():
            task_remaining("allocator release")
            time.sleep(0.01)
        chunks = []
        allocated = 0
        while allocated < limit:
            chunk = bytearray(min(4 * 1024 * 1024, limit - allocated))
            chunk[::4096] = b"\x01" * ((len(chunk) + 4095) // 4096)
            allocated += len(chunk)
            chunks.append(chunk)
            if not injected:
                time.sleep(0.01)
        if injected:
            os.write(ready_write, b"R")
            os.close(ready_write)
        while True:
            time.sleep(1)
if injected:
    os.close(ready_write)
    wait_for_allocators(ready_read, 4)
    task_stage("all four allocators resident; awaiting Guest OOM injection")
    pathlib.Path("/tmp/vm0-task-oom.ready").write_text(relative)
while True:
    os.wait()
"#;

pub(super) fn monotonic_deadline(deadline: Instant) -> Result<String, String> {
    let now = rustix::time::clock_gettime_dynamic(rustix::time::DynamicClockId::Known(
        rustix::time::ClockId::Monotonic,
    ))
    .map_err(|error| format!("read task monotonic clock: {}", std::io::Error::from(error)))?;
    let seconds =
        u64::try_from(now.tv_sec).map_err(|error| format!("task monotonic seconds: {error}"))?;
    let nanoseconds = u32::try_from(now.tv_nsec)
        .map_err(|error| format!("task monotonic nanoseconds: {error}"))?;
    // Sample remaining time after CLOCK_MONOTONIC so the handoff cannot add
    // time. Python inherits this absolute bound, including process-start delay.
    let absolute = Duration::new(seconds, nanoseconds)
        .checked_add(deadline.saturating_duration_since(Instant::now()))
        .ok_or("task monotonic deadline overflowed")?;
    Ok(absolute.as_secs_f64().to_string())
}

pub(super) fn diagnostics_file() -> Result<File, String> {
    OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(DIAGNOSTICS)
        .map_err(|error| format!("create private task diagnostics: {error}"))
}

pub(super) fn diagnostics_tail(file: &File) -> Result<String, String> {
    let length = file
        .metadata()
        .map_err(|error| format!("stat task diagnostics: {error}"))?
        .len();
    let start = length.saturating_sub(DIAGNOSTIC_TAIL_BYTES);
    let mut bytes = vec![0; (length - start) as usize];
    // Cleanup can fail while a descendant still owns stderr. A positional read
    // must not move the shared writer's offset or overwrite its later error.
    file.read_exact_at(&mut bytes, start)
        .map_err(|error| format!("read task diagnostics: {error}"))?;
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

fn startup(path: &str) -> Result<TaskStartup, String> {
    let raw = read_trimmed(Path::new(path))?;
    let startup: TaskStartup =
        serde_json::from_str(&raw).map_err(|error| format!("task startup metadata: {error}"))?;
    TaskHandle::parse(startup.handle.as_str().to_string())
        .map_err(|error| format!("task startup handle: {error}"))?;
    Ok(startup)
}

pub(super) fn root_path(tools_relative: &str) -> Result<PathBuf, String> {
    let handle = startup(STARTUP)?.handle;
    Ok(Path::new("/sys/fs/cgroup")
        .join(tools_relative.trim_start_matches('/'))
        .join(format!("task-{}", handle.as_str())))
}

pub(super) fn validate_runtime(relative: &str, tools_relative: &str) -> Result<(), String> {
    let prefix = format!("{tools_relative}/task-");
    if !relative.starts_with(&prefix)
        || !is_task_runtime_path(relative)
        || relative.matches("/tools/task-").count() != 1
    {
        return Err(format!("unexpected nested task runtime: {relative}"));
    }
    let path = Path::new("/sys/fs/cgroup").join(relative.trim_start_matches('/'));
    if read_trimmed(&path.join("memory.oom.group"))? != "1"
        || read_trimmed(&path.join("memory.max"))? != "max"
    {
        return Err("task runtime changed group OOM policy or received a private limit".into());
    }
    Ok(())
}

pub(super) fn stop_tasks() {
    for path in [ALLOCATOR_STARTUP, STARTUP] {
        if let Ok(startup) = startup(path) {
            // Each opaque handle is operation-owned, not a creator's child.
            let _ = Command::new("/usr/local/bin/guest-task-exec")
                .args(["stop", startup.handle.as_str()])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        }
    }
}

pub(super) fn validate_controller(child_pid: u32, tools_relative: &str) -> Result<(), String> {
    let relative = super::unified_cgroup_path(child_pid)?;
    validate_tool_cgroup(&relative, tools_relative)
}

#[cfg(test)]
mod tests;
