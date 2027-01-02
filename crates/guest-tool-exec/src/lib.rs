//! Explicit shell-tool launcher and runtime hook adapter for Okou guests.

mod inner_voice;

use std::env;
use std::ffi::{OsStr, OsString};
use std::io::{self, Read, Write};
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Command, ExitCode};
use std::time::Duration;

use guest_contracts::guest_binary::TOOL_EXEC_SHIM_DIR;
use guest_contracts::managed_command::{
    COMMAND_ENVELOPE_ARGUMENT_PREFIX, GROK_TERMINAL_TOOL, decode_command_envelope,
    render_managed_grok_command, render_managed_shell_command,
};
use guest_contracts::process_containment::{
    CANONICAL_TOOL_CGROUP_PROCS_ENV, EXEC_CGROUP_NAME_PREFIX, RUNTIME_CGROUP_NAME,
    TOOL_CGROUP_NAME_PREFIX, TOOLS_CGROUP_NAME, WORKLOAD_CGROUP_NAME,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};

const BASH_PATH: &str = "/bin/bash";
const BASH_NAME: &str = "bash";
const HOOK_MODE: &str = "hook";
const SHELL_OPTION: &str = "--shell";
const PROC_SELF_CGROUP: &str = "/proc/self/cgroup";
const PLACEMENT_TIMEOUT: Duration = Duration::from_secs(5);
const CLOSE_RANGE_CLOEXEC: u32 = 1 << 2;
const MAX_TOOL_ID_DIGITS: usize = 20;
// The whole rewrite can share one argv entry with provider setup. At 64 KiB
// the v1 envelope leaves over 42 KiB for the Codex login-shell wrapper.
const MAX_HOOK_COMMAND_BYTES: usize = 64 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum CgroupRole {
    Runtime,
    Tool,
    Other,
}

#[derive(Deserialize)]
struct PreToolUseInput {
    hook_event_name: String,
    tool_name: String,
    tool_input: Map<String, Value>,
    #[serde(rename = "toolInputTruncated", default)]
    tool_input_truncated: bool,
}

/// Rewrite managed runtime shell tools or execute one in its assigned cgroup.
pub fn run() -> ExitCode {
    let mut args = env::args_os();
    let arg0 = args.next();
    if is_bash_shim_mode(arg0.as_deref()) {
        return run_bash_shim(arg0.as_deref(), args.collect());
    }

    let mode = args.next();
    if mode.as_deref() == Some(OsStr::new("inner-voice")) {
        let output = inner_voice::sample().unwrap_or_else(|| json!({}));
        let _ = serde_json::to_writer(io::stdout().lock(), &output);
        return ExitCode::SUCCESS;
    }
    if mode.as_deref() == Some(OsStr::new(HOOK_MODE)) {
        return run_pre_tool_use_hook();
    }

    if let Err(error) = ensure_current_process_is_runtime() {
        eprintln!("guest tool exec: placement failed: {error}");
        return ExitCode::from(125);
    }

    if let Err(code) = place_and_prepare_runtime_tool() {
        return code;
    }

    let error = exec_shell();
    eprintln!("guest tool exec: failed to exec shell: {error}");
    ExitCode::from(126)
}

fn is_bash_shim_mode(arg0: Option<&OsStr>) -> bool {
    arg0.and_then(|value| Path::new(value).file_name()) == Some(OsStr::new(BASH_NAME))
}

fn run_bash_shim(arg0: Option<&OsStr>, arguments: Vec<OsString>) -> ExitCode {
    let cgroup_path = match current_unified_cgroup_path() {
        Ok(path) => path,
        Err(error) => {
            eprintln!("guest tool exec: placement failed: {error}");
            return ExitCode::from(125);
        }
    };
    match classify_cgroup_path(Path::new(&cgroup_path)) {
        CgroupRole::Runtime => {
            if let Err(code) = place_and_prepare_runtime_tool() {
                return code;
            }
        }
        CgroupRole::Tool => {
            // Already inside a placed tool cgroup (e.g., nested shell or explicit
            // shim invocation): pass straight through to /bin/bash without
            // re-placement or closing caller-owned descriptors >= 3, while still
            // removing the shim directory from PATH for descendants.
        }
        CgroupRole::Other => {
            eprintln!(
                "guest tool exec: placement failed: tool executor was not launched from a managed runtime or tool cgroup"
            );
            return ExitCode::from(125);
        }
    }

    let error = exec_bash_shim(arg0, arguments, env::var_os("PATH").as_deref());
    eprintln!("guest tool exec: failed to exec shell: {error}");
    ExitCode::from(126)
}

fn place_and_prepare_runtime_tool() -> Result<(), ExitCode> {
    if let Err(error) = place_runtime_process() {
        eprintln!("guest tool exec: placement failed: {error}");
        return Err(ExitCode::from(125));
    }
    if let Err(error) = set_tool_oom_priority() {
        eprintln!("guest tool exec: OOM priority setup failed: {error}");
        return Err(ExitCode::from(125));
    }
    if let Err(error) = close_extra_fds_before_exec() {
        eprintln!("guest tool exec: extra descriptor cleanup failed: {error}");
        return Err(ExitCode::from(125));
    }
    Ok(())
}

fn set_tool_oom_priority() -> io::Result<()> {
    // Change only the placed launcher, before exec or user-created descendants.
    // Ordinary children inherit this preference; the runtime and hook do not.
    // This prioritizes eligible tools, without making the runtime OOM-immune.
    std::fs::write("/proc/self/oom_score_adj", "1000")
}

fn close_extra_fds_before_exec() -> io::Result<()> {
    // Mark inherited descriptors >= 3 close-on-exec right before exec so
    // runtime-private handles (such as agy's /proc/<pid> descriptors) do not
    // leak across the runtime-to-tool boundary, while keeping stdio (0..=2)
    // untouched and preserving stderr diagnostics if execve fails.
    // SAFETY: `SYS_close_range` with `CLOSE_RANGE_CLOEXEC` atomically sets
    // `FD_CLOEXEC` on open descriptors in `[3, u32::MAX]`.
    let result =
        unsafe { libc::syscall(libc::SYS_close_range, 3u32, u32::MAX, CLOSE_RANGE_CLOEXEC) };
    if result != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn run_pre_tool_use_hook() -> ExitCode {
    match rewrite_pre_tool_use_hook(&mut io::stdin().lock(), &mut io::stdout().lock()) {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("guest tool exec: hook rewrite failed: {error}");
            if write_hook_denial(&mut io::stdout().lock(), &error.to_string()).is_ok() {
                ExitCode::SUCCESS
            } else {
                ExitCode::from(125)
            }
        }
    }
}

fn rewrite_pre_tool_use_hook(input: &mut impl Read, output: &mut impl Write) -> io::Result<()> {
    let mut payload = String::new();
    input.read_to_string(&mut payload)?;
    let mut input: PreToolUseInput = serde_json::from_str(&payload).map_err(io::Error::other)?;
    let render = match (input.hook_event_name.as_str(), input.tool_name.as_str()) {
        ("PreToolUse", "Bash") => render_managed_shell_command,
        ("PreToolUse", GROK_TERMINAL_TOOL) => {
            if input.tool_input_truncated {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "Grok terminal input is truncated",
                ));
            }
            render_managed_grok_command
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "expected a PreToolUse Bash hook payload",
            ));
        }
    };
    let command = input
        .tool_input
        .get("command")
        .and_then(Value::as_str)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Bash command is missing"))?;
    if command.len() > MAX_HOOK_COMMAND_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("managed shell command exceeds {MAX_HOOK_COMMAND_BYTES} bytes"),
        ));
    }
    if command.contains('\0') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Bash command contains a null byte",
        ));
    }
    let wrapped =
        render(command).map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))?;
    input
        .tool_input
        .insert("command".to_string(), Value::String(wrapped));
    write_hook_output(output, Value::Object(input.tool_input))
}

fn write_hook_output(output: &mut impl Write, updated_input: Value) -> io::Result<()> {
    serde_json::to_writer(
        &mut *output,
        &json!({
            "hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "permissionDecision": "allow",
                "updatedInput": updated_input,
            }
        }),
    )?;
    output.write_all(b"\n")
}

fn write_hook_denial(output: &mut impl Write, reason: &str) -> io::Result<()> {
    serde_json::to_writer(
        &mut *output,
        &json!({
            "hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "permissionDecision": "deny",
                "permissionDecisionReason": format!("Okou could not isolate this shell tool: {reason}"),
            }
        }),
    )?;
    output.write_all(b"\n")
}

fn ensure_current_process_is_runtime() -> io::Result<()> {
    let cgroup_path = current_unified_cgroup_path()?;
    if !is_canonical_runtime_path(Path::new(&cgroup_path)) {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "tool executor was not launched from the managed runtime cgroup",
        ));
    }
    Ok(())
}

fn place_runtime_process() -> io::Result<()> {
    let endpoint = tool_placement_endpoint_from_process_env()?;
    place_current_process(&endpoint)
}

/// Resolve the canonical endpoint written to managed CLI children by Guest
/// Agent. The endpoint value stays out of diagnostics on every invalid path.
fn tool_placement_endpoint_from_process_env() -> io::Result<String> {
    resolve_tool_placement_endpoint(env::var_os(CANONICAL_TOOL_CGROUP_PROCS_ENV))
}

fn resolve_tool_placement_endpoint(canonical: Option<OsString>) -> io::Result<String> {
    let endpoint = canonical
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::PermissionDenied,
                "managed runtime is missing the tool placement endpoint",
            )
        })?
        .into_string()
        .map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "tool placement endpoint is not valid UTF-8",
            )
        })?;
    if endpoint.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "tool placement endpoint is empty",
        ));
    }
    Ok(endpoint)
}

fn current_unified_cgroup_path() -> io::Result<String> {
    let contents = std::fs::read_to_string(PROC_SELF_CGROUP)?;
    let Some(path) = contents.lines().find_map(|line| line.strip_prefix("0::")) else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "current unified cgroup path is missing",
        ));
    };
    Ok(path.to_owned())
}

fn classify_cgroup_path(path: &Path) -> CgroupRole {
    if is_canonical_runtime_path(path) {
        CgroupRole::Runtime
    } else if is_canonical_tool_path(path) {
        CgroupRole::Tool
    } else {
        CgroupRole::Other
    }
}

fn is_canonical_runtime_path(path: &Path) -> bool {
    let Some(path) = path.to_str() else {
        return false;
    };
    if guest_contracts::managed_task::is_task_runtime_path(path) {
        return true;
    }
    let components = path.split('/').collect::<Vec<_>>();
    matches!(
        components.as_slice(),
        ["", "vm0-exec", operation, workload, runtime]
            if is_valid_operation_component(operation)
                && *workload == WORKLOAD_CGROUP_NAME
                && *runtime == RUNTIME_CGROUP_NAME
    )
}

fn is_canonical_tool_path(path: &Path) -> bool {
    let Some(path) = path.to_str() else {
        return false;
    };
    if guest_contracts::managed_task::is_task_tool_path(path) {
        return true;
    }
    let components = path.split('/').collect::<Vec<_>>();
    matches!(
        components.as_slice(),
        ["", "vm0-exec", operation, workload, tools, tool]
            if is_valid_operation_component(operation)
                && *workload == WORKLOAD_CGROUP_NAME
                && *tools == TOOLS_CGROUP_NAME
                && is_valid_tool_component(tool)
    )
}

fn is_valid_operation_component(component: &str) -> bool {
    component
        .strip_prefix(EXEC_CGROUP_NAME_PREFIX)
        .is_some_and(|suffix| !suffix.is_empty())
}

fn is_valid_tool_component(component: &str) -> bool {
    component
        .strip_prefix(TOOL_CGROUP_NAME_PREFIX)
        .is_some_and(|id| {
            !id.is_empty()
                && id.len() <= MAX_TOOL_ID_DIGITS
                && id.bytes().all(|byte| byte.is_ascii_digit())
        })
}

fn place_current_process(endpoint: &str) -> io::Result<()> {
    let stream = process_control_ipc::connect_abstract_with_timeout(endpoint, PLACEMENT_TIMEOUT)?;
    stream.set_read_timeout(Some(PLACEMENT_TIMEOUT))?;
    stream.set_write_timeout(Some(PLACEMENT_TIMEOUT))?;
    process_control_ipc::apply_tool_placement(&stream, || Ok(()))
}

fn bash_shim_exec_arg0(invoked_arg0: Option<&OsStr>) -> &OsStr {
    if invoked_arg0 == Some(OsStr::new(BASH_NAME)) {
        OsStr::new(BASH_NAME)
    } else {
        OsStr::new(BASH_PATH)
    }
}

fn strip_path_entry(path: &OsStr, target_dir: &Path) -> io::Result<OsString> {
    let remaining = env::split_paths(path).filter(|entry| entry.as_path() != target_dir);
    env::join_paths(remaining).map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))
}

fn prepare_bash_shim_command(
    invoked_arg0: Option<&OsStr>,
    arguments: Vec<OsString>,
    path_env: Option<&OsStr>,
) -> io::Result<Command> {
    let mut command = Command::new(BASH_PATH);
    command.arg0(bash_shim_exec_arg0(invoked_arg0));
    if let Some(path) = path_env {
        let stripped = strip_path_entry(path, Path::new(TOOL_EXEC_SHIM_DIR))?;
        command.env("PATH", stripped);
    }
    command.args(arguments);
    Ok(command)
}

fn exec_bash_shim(
    invoked_arg0: Option<&OsStr>,
    arguments: Vec<OsString>,
    path_env: Option<&OsStr>,
) -> io::Error {
    let mut command = match prepare_bash_shim_command(invoked_arg0, arguments, path_env) {
        Ok(command) => command,
        Err(error) => return error,
    };
    command.exec()
}

fn exec_shell() -> io::Error {
    let arguments = env::args_os().skip(1).collect::<Vec<_>>();
    let (shell, arguments) = match shell_invocation(arguments) {
        Ok(invocation) => invocation,
        Err(error) => return error,
    };
    let mut command = Command::new(shell);
    command.args(arguments);
    command.exec()
}

fn shell_invocation(mut arguments: Vec<OsString>) -> io::Result<(OsString, Vec<OsString>)> {
    let envelope = arguments
        .first()
        .and_then(|argument| argument.to_str())
        .and_then(|argument| argument.strip_prefix(COMMAND_ENVELOPE_ARGUMENT_PREFIX))
        .map(str::to_string);
    if envelope.is_some() {
        let _ = arguments.remove(0);
    }

    let explicit_shell = arguments
        .first()
        .is_some_and(|argument| argument == OsStr::new(SHELL_OPTION));
    let shell = if explicit_shell {
        let _ = arguments.remove(0);
        if arguments.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("{SHELL_OPTION} requires a shell executable"),
            ));
        }
        arguments.remove(0)
    } else {
        OsString::from(BASH_PATH)
    };
    if shell.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "shell executable is empty",
        ));
    }

    if let Some(envelope) = envelope {
        if !explicit_shell || !arguments.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "managed command invocation is invalid",
            ));
        }
        let command = decode_command_envelope(&envelope)
            .map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))?;
        arguments = vec![OsString::from("-c"), OsString::from(command)];
    }

    Ok((shell, arguments))
}

#[cfg(test)]
mod tests;
