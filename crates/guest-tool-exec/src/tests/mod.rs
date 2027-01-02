use super::*;
use std::os::fd::{AsFd, OwnedFd};
use std::os::unix::ffi::OsStringExt;

mod oom_priority;
mod placement;

#[test]
fn recognizes_only_canonical_runtime_leaf() {
    let task = "/vm0-exec/exec-12-34/workload/tools/task-00000000-0000-0000-0000-000000000001";
    assert!(is_canonical_runtime_path(Path::new(&format!(
        "{task}/runtime"
    ))));
    assert!(is_canonical_runtime_path(Path::new(&format!(
        "{task}/tools/task-00000000-0000-0000-0000-000000000002/runtime"
    ))));
    for suffix in [
        "/tools",
        "/tools/tool-1",
        "/runtime/nested",
        "/tools/tool-1/../runtime",
    ] {
        assert!(!is_canonical_runtime_path(Path::new(&format!(
            "{task}{suffix}"
        ))));
    }
    assert!(is_canonical_runtime_path(Path::new(
        "/vm0-exec/exec-12-34/workload/runtime"
    )));
    assert!(!is_canonical_runtime_path(Path::new(
        "/vm0-exec/exec-12-34/workload/tools/tool-1"
    )));
    assert!(!is_canonical_runtime_path(Path::new(
        "/vm0-exec/not-an-operation/workload/runtime"
    )));
    assert!(!is_canonical_runtime_path(Path::new(
        "/vm0-exec/exec-/workload/runtime"
    )));
    assert!(!is_canonical_runtime_path(Path::new(
        "/vm0-exec/exec-12-34/workload/runtime/"
    )));
    assert!(!is_canonical_runtime_path(Path::new("/workload/runtime")));
}

#[test]
fn recognizes_only_canonical_tool_leaf_and_classifies_cgroup_roles() {
    let task = "/vm0-exec/exec-12-34/workload/tools/task-00000000-0000-0000-0000-000000000001";
    let nested_task = format!("{task}/tools/task-00000000-0000-0000-0000-000000000002");

    for runtime_path in [
        "/vm0-exec/exec-12-34/workload/runtime".to_string(),
        format!("{task}/runtime"),
        format!("{nested_task}/runtime"),
    ] {
        assert_eq!(
            classify_cgroup_path(Path::new(&runtime_path)),
            CgroupRole::Runtime,
            "{runtime_path}"
        );
    }

    for tool_path in [
        "/vm0-exec/exec-12-34/workload/tools/tool-1".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-18446744073709551615".to_string(),
        format!("{task}/tools/tool-1"),
        format!("{nested_task}/tools/tool-42"),
    ] {
        assert_eq!(
            classify_cgroup_path(Path::new(&tool_path)),
            CgroupRole::Tool,
            "{tool_path}"
        );
    }

    for other_path in [
        "/".to_string(),
        "/vm0-exec/exec-12-34/control".to_string(),
        "/vm0-exec/exec-12-34/workload".to_string(),
        "/vm0-exec/exec-12-34/workload/tools".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-abc".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-1-2".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-123456789012345678901".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-1/".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-1/.".to_string(),
        "/vm0-exec/exec-12-34/workload/./tools/tool-1".to_string(),
        "//vm0-exec/exec-12-34/workload/tools/tool-1".to_string(),
        "/vm0-exec/exec-12-34/workload/./runtime".to_string(),
        "//vm0-exec/exec-12-34/workload/runtime".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-1/nested".to_string(),
        "/vm0-exec/exec-12-34/workload/tools/tool-1/../runtime".to_string(),
        "/vm0-exec/exec-/workload/tools/tool-1".to_string(),
        "/other/exec-12-34/workload/tools/tool-1".to_string(),
        task.to_string(),
        format!("{task}/tools"),
        format!("{task}/tools/tool-1/nested"),
    ] {
        assert_eq!(
            classify_cgroup_path(Path::new(&other_path)),
            CgroupRole::Other,
            "{other_path}"
        );
    }
}

#[test]
fn detects_bash_shim_mode_from_arg0_basename() {
    for shim_arg0 in [
        "bash",
        "/usr/local/lib/okou-tool-shim/bash",
        "/tmp/custom/bash",
    ] {
        assert!(
            is_bash_shim_mode(Some(OsStr::new(shim_arg0))),
            "{shim_arg0}"
        );
    }
    for explicit_arg0 in [
        "guest-tool-exec",
        "/usr/local/bin/guest-tool-exec",
        "-bash",
        "bash-custom",
        "",
    ] {
        assert!(
            !is_bash_shim_mode(Some(OsStr::new(explicit_arg0))),
            "{explicit_arg0}"
        );
    }
    assert!(!is_bash_shim_mode(None));
    assert_eq!(
        bash_shim_exec_arg0(Some(OsStr::new("bash"))),
        OsStr::new("bash")
    );
    assert_eq!(
        bash_shim_exec_arg0(Some(OsStr::new("/usr/local/lib/okou-tool-shim/bash"))),
        OsStr::new(BASH_PATH)
    );
}

#[test]
fn strips_only_target_shim_directory_from_path() {
    let shim = Path::new(TOOL_EXEC_SHIM_DIR);
    let cases = [
        (
            format!("{TOOL_EXEC_SHIM_DIR}:/usr/bin:/bin"),
            "/usr/bin:/bin",
        ),
        (
            format!(
                "/home/user/.gemini/antigravity-cli/bin:{TOOL_EXEC_SHIM_DIR}:/usr/local/bin:/usr/bin"
            ),
            "/home/user/.gemini/antigravity-cli/bin:/usr/local/bin:/usr/bin",
        ),
        (
            format!("{TOOL_EXEC_SHIM_DIR}/:/usr/bin:{TOOL_EXEC_SHIM_DIR}"),
            "/usr/bin",
        ),
        (TOOL_EXEC_SHIM_DIR.to_string(), ""),
        (format!(":{TOOL_EXEC_SHIM_DIR}:/usr/bin"), ":/usr/bin"),
        (
            "/usr/local/bin:/usr/bin".to_string(),
            "/usr/local/bin:/usr/bin",
        ),
    ];
    for (input, expected) in cases {
        assert_eq!(
            strip_path_entry(OsStr::new(&input), shim).unwrap(),
            OsStr::new(expected),
            "{input}"
        );
    }

    let mut non_utf8 = TOOL_EXEC_SHIM_DIR.as_bytes().to_vec();
    non_utf8.extend_from_slice(b":/tmp/\xff/bin");
    let stripped = strip_path_entry(&OsString::from_vec(non_utf8), shim).unwrap();
    assert_eq!(stripped, OsString::from_vec(b"/tmp/\xff/bin".to_vec()));
}

#[test]
fn bash_shim_command_forwards_arguments_verbatim_and_strips_shim_path() {
    let path_value =
        format!("/home/user/.gemini/antigravity-cli/bin:{TOOL_EXEC_SHIM_DIR}:/usr/bin:/bin");
    // Without an explicit command_name after `-c`, bash sets `$0` from `argv[0]`.
    let output = prepare_bash_shim_command(
        Some(OsStr::new("bash")),
        vec![
            OsString::from("-c"),
            OsString::from("printf '%s|%s' \"$0\" \"$PATH\""),
        ],
        Some(OsStr::new(&path_value)),
    )
    .unwrap()
    .output()
    .unwrap();
    assert!(output.status.success());
    assert_eq!(
        String::from_utf8_lossy(&output.stdout),
        "bash|/home/user/.gemini/antigravity-cli/bin:/usr/bin:/bin"
    );

    // Positional arguments after `-c` are also forwarded verbatim.
    let positional = prepare_bash_shim_command(
        Some(OsStr::new("bash")),
        vec![
            OsString::from("-c"),
            OsString::from("printf '%s|%s' \"$0\" \"$1\""),
            OsString::from("cmd-name"),
            OsString::from("payload"),
        ],
        Some(OsStr::new(&path_value)),
    )
    .unwrap()
    .output()
    .unwrap();
    assert!(positional.status.success());
    assert_eq!(
        String::from_utf8_lossy(&positional.stdout),
        "cmd-name|payload"
    );

    let full_path_output = prepare_bash_shim_command(
        Some(OsStr::new("/usr/local/lib/okou-tool-shim/bash")),
        vec![OsString::from("-c"), OsString::from("printf '%s' \"$0\"")],
        Some(OsStr::new(&path_value)),
    )
    .unwrap()
    .output()
    .unwrap();
    assert!(full_path_output.status.success());
    assert_eq!(String::from_utf8_lossy(&full_path_output.stdout), BASH_PATH);

    // `bash hook` must execute a script named `hook`, not enter PreToolUse hook mode.
    let dir = tempfile::tempdir().unwrap();
    std::fs::write(dir.path().join("hook"), "printf 'script-hook-ran'\n").unwrap();
    let hook_script_output = prepare_bash_shim_command(
        Some(OsStr::new("bash")),
        vec![OsString::from("hook")],
        Some(OsStr::new(&path_value)),
    )
    .unwrap()
    .current_dir(dir.path())
    .output()
    .unwrap();
    assert!(hook_script_output.status.success());
    assert_eq!(
        String::from_utf8_lossy(&hook_script_output.stdout),
        "script-hook-ran"
    );

    // `--shell` and `--command-envelope=` are forwarded to /bin/bash unchanged.
    for flag in ["--shell", "--command-envelope=invalid"] {
        let output = prepare_bash_shim_command(
            Some(OsStr::new("bash")),
            vec![OsString::from(flag)],
            Some(OsStr::new(&path_value)),
        )
        .unwrap()
        .output()
        .unwrap();
        assert_eq!(output.status.code(), Some(2), "{flag}");
        assert!(
            String::from_utf8_lossy(&output.stderr).contains("invalid option"),
            "{flag}: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }
}

#[test]
fn close_extra_fds_before_exec_closes_inherited_descriptors_while_keeping_stdio() {
    use std::os::fd::AsRawFd;

    const FD_TEST_MODE_ENV: &str = "VM0_TEST_CLOSE_EXTRA_FDS_MODE";
    const FD_TEST_OUT_ENV: &str = "VM0_TEST_CLOSE_EXTRA_FDS_OUT";
    if let Some(mode) = env::var_os(FD_TEST_MODE_ENV) {
        let out_path = env::var_os(FD_TEST_OUT_ENV).expect("fd test output path");
        let leaked = tempfile::tempfile().unwrap();
        let leaked_fd = leaked.as_raw_fd();
        assert!(leaked_fd >= 3, "expected descriptor >= 3, got {leaked_fd}");
        // SAFETY: clearing FD_CLOEXEC on our owned test file simulates a
        // runtime-leaked descriptor inherited across execve.
        assert_eq!(unsafe { libc::fcntl(leaked_fd, libc::F_SETFD, 0) }, 0);
        if mode == OsStr::new("close") {
            close_extra_fds_before_exec().unwrap();
        }
        let script = format!(
            "test -e /proc/self/fd/0 && test -e /proc/self/fd/1 && test -e /proc/self/fd/2; \
             if [ -e /proc/self/fd/{leaked_fd} ]; then printf open > \"$1\"; else printf closed > \"$1\"; fi"
        );
        let error = Command::new(BASH_PATH)
            .args([
                OsStr::new("-c"),
                OsStr::new(&script),
                OsStr::new("bash"),
                out_path.as_os_str(),
            ])
            .exec();
        panic!("failed to exec bash in FD test helper: {error}");
    }

    let dir = tempfile::tempdir().unwrap();
    for (mode, expected) in [("close", "closed"), ("preserve", "open")] {
        let out_path = dir.path().join(format!("fd-{mode}.txt"));
        let output = Command::new(env::current_exe().unwrap())
            .args([
                "--exact",
                "tests::close_extra_fds_before_exec_closes_inherited_descriptors_while_keeping_stdio",
                "--nocapture",
            ])
            .env(FD_TEST_MODE_ENV, mode)
            .env(FD_TEST_OUT_ENV, &out_path)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "mode={mode} failed: stderr={}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(
            std::fs::read_to_string(&out_path).unwrap(),
            expected,
            "mode={mode}"
        );
    }
}

#[test]
fn self_placement_writes_kernel_self_selector() {
    use std::io::{Read, Seek, SeekFrom};

    let mut file = tempfile::tempfile().unwrap();
    let placement: OwnedFd = file.try_clone().unwrap().into();
    process_control_ipc::write_self_to_cgroup(placement.as_fd()).unwrap();
    file.seek(SeekFrom::Start(0)).unwrap();
    let mut contents = String::new();
    file.read_to_string(&mut contents).unwrap();
    assert_eq!(contents, "0");
}

#[test]
fn resolves_canonical_tool_placement_endpoint() {
    let endpoint =
        resolve_tool_placement_endpoint(Some(OsString::from("canonical-endpoint"))).unwrap();

    assert_eq!(endpoint, "canonical-endpoint");
}

#[test]
fn rejects_missing_empty_and_non_unicode_canonical_endpoint_without_values() {
    let missing = resolve_tool_placement_endpoint(None).unwrap_err();
    assert_eq!(missing.kind(), io::ErrorKind::PermissionDenied);
    assert_eq!(
        missing.to_string(),
        "managed runtime is missing the tool placement endpoint"
    );

    let empty = resolve_tool_placement_endpoint(Some(OsString::new())).unwrap_err();
    assert_eq!(empty.kind(), io::ErrorKind::InvalidInput);
    assert_eq!(empty.to_string(), "tool placement endpoint is empty");

    let non_unicode = resolve_tool_placement_endpoint(Some(OsString::from_vec(
        b"canonical-must-not-leak\xff".to_vec(),
    )))
    .unwrap_err();
    assert_eq!(non_unicode.kind(), io::ErrorKind::InvalidInput);
    assert_eq!(
        non_unicode.to_string(),
        "tool placement endpoint is not valid UTF-8"
    );
    assert!(!non_unicode.to_string().contains("must-not-leak"));
}

#[test]
fn hook_wraps_commands_losslessly_and_preserves_other_bash_fields() {
    let commands = [
        "printf '%s\\n' \"$HOME\"",
        "printf '$LITERAL' `date`; echo one | sed 's/one/two/'",
        "  leading and trailing  ",
        "printf first\nprintf second",
        "printf '你好，世界 🌍'",
        &"x".repeat(1024 * 1024),
    ];
    for command in commands {
        let payload = json!({
            "hook_event_name": "PreToolUse",
            "tool_name": "Bash",
            "tool_input": {
                "command": command,
                "description": "run command",
                "timeout": 120000,
                "run_in_background": false
            }
        });
        let mut output = Vec::new();
        rewrite_pre_tool_use_hook(
            &mut serde_json::to_vec(&payload).unwrap().as_slice(),
            &mut output,
        )
        .unwrap();

        let output: Value = serde_json::from_slice(&output).unwrap();
        let updated = &output["hookSpecificOutput"]["updatedInput"];
        let wrapped = updated["command"].as_str().unwrap();
        assert_eq!(
            guest_contracts::managed_command::decode_managed_shell_command(wrapped).unwrap(),
            Some(command.to_string())
        );
        assert_eq!(updated["description"], "run command");
        assert_eq!(updated["timeout"], 120000);
        assert_eq!(updated["run_in_background"], false);
        assert_eq!(output["hookSpecificOutput"]["permissionDecision"], "allow");
    }
}

#[test]
fn grok_hook_preserves_command_and_background_policy_with_explicit_bash() {
    let command = "printf '%s\\n' \"$PWD\"\nexit 23";
    let mut payload = json!({
        "hook_event_name": "PreToolUse",
        "tool_name": "run_terminal_command",
        "tool_input": {"command": command, "description": "probe", "block_until_ms": 0},
        "toolInputTruncated": false,
    });
    let mut output = Vec::new();
    rewrite_pre_tool_use_hook(&mut payload.to_string().as_bytes(), &mut output).unwrap();
    let output: Value = serde_json::from_slice(&output).unwrap();
    let updated = &output["hookSpecificOutput"]["updatedInput"];
    let wrapped = updated["command"].as_str().unwrap();
    assert!(wrapped.ends_with(" --shell /bin/bash"));
    assert_eq!(
        guest_contracts::managed_command::decode_managed_shell_command(wrapped).unwrap(),
        Some(command.to_string())
    );
    assert_eq!(updated["description"], "probe");
    assert_eq!(updated["block_until_ms"], 0);

    payload["toolInputTruncated"] = json!(true);
    assert!(
        rewrite_pre_tool_use_hook(&mut payload.to_string().as_bytes(), &mut Vec::new()).is_err()
    );
}

#[test]
fn managed_invocation_restores_shell_argv_without_changing_legacy_execution() {
    let command = "  printf '%s\\n' \"$HOME\"; echo `date` | cat\n你好  ";
    let envelope = guest_contracts::managed_command::encode_command_envelope(command).unwrap();
    let (shell, arguments) = shell_invocation(vec![
        OsString::from(format!("{COMMAND_ENVELOPE_ARGUMENT_PREFIX}{envelope}")),
        OsString::from(SHELL_OPTION),
        OsString::from("/bin/custom-bash"),
    ])
    .unwrap();
    assert_eq!(shell, "/bin/custom-bash");
    assert_eq!(arguments, [OsString::from("-c"), OsString::from(command)]);

    let legacy_arguments = vec![
        OsString::from(SHELL_OPTION),
        OsString::from("/bin/custom-bash"),
        OsString::from("-c"),
        OsString::from("printf legacy"),
    ];
    let (shell, arguments) = shell_invocation(legacy_arguments.clone()).unwrap();
    assert_eq!(shell, "/bin/custom-bash");
    assert_eq!(arguments, legacy_arguments[2..]);
}

#[test]
fn malformed_managed_invocations_fail_before_shell_execution() {
    for arguments in [
        vec![OsString::from(format!(
            "{COMMAND_ENVELOPE_ARGUMENT_PREFIX}vm0.command.v2.4.c2FmZQ"
        ))],
        vec![
            OsString::from(format!(
                "{COMMAND_ENVELOPE_ARGUMENT_PREFIX}vm0.command.v1.4.c2Fm"
            )),
            OsString::from(SHELL_OPTION),
            OsString::from(BASH_PATH),
        ],
        vec![
            OsString::from(format!(
                "{COMMAND_ENVELOPE_ARGUMENT_PREFIX}vm0.command.v1.4.c2FmZQ"
            )),
            OsString::from(SHELL_OPTION),
            OsString::from(BASH_PATH),
            OsString::from("unexpected"),
        ],
    ] {
        assert_eq!(
            shell_invocation(arguments).unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
    }
}

#[test]
fn hook_rejects_nul_with_existing_denial_behavior() {
    let payload = br#"{
            "hook_event_name":"PreToolUse",
            "tool_name":"Bash",
            "tool_input":{"command":"before\u0000after"}
        }"#;
    let error = rewrite_pre_tool_use_hook(&mut payload.as_slice(), &mut Vec::new()).unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::InvalidInput);
    assert_eq!(error.to_string(), "Bash command contains a null byte");
}
