#![cfg(target_os = "linux")]

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::os::unix::fs::{PermissionsExt, chown, symlink};
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Command, Output, Stdio};
use std::time::Duration;

use base64::{Engine, engine::general_purpose::STANDARD};
use guest_contracts::ephemeral_exec::{
    EPHEMERAL_EXEC_COMMAND, EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES, EphemeralExecCapture,
    EphemeralExecInputFile, EphemeralExecRequest, EphemeralExecResponse,
};
use rustix::event::{PollFd, PollFlags, Timespec, poll};
use rustix::process::{Pid, PidfdFlags, pidfd_open};
use uuid::Uuid;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error>>;

const UNPRIVILEGED_ID: u32 = 65_534;

fn request() -> EphemeralExecRequest {
    EphemeralExecRequest {
        task_id: Uuid::new_v4(),
        argv: vec!["/bin/true".into()],
        env: BTreeMap::new(),
        files: Vec::new(),
        timeout_ms: 5_000,
        capture: EphemeralExecCapture::default(),
    }
}

fn task_directory(request: &EphemeralExecRequest) -> PathBuf {
    PathBuf::from(format!("/tmp/okou-ephemeral-{}", request.task_id))
}

fn exec(request: &EphemeralExecRequest) -> TestResult<Output> {
    let input = serde_json::to_vec(request)?;
    let mut command = Command::new(env!("CARGO_BIN_EXE_guest-agent"));
    if rustix::process::geteuid().is_root() {
        command.uid(UNPRIVILEGED_ID).gid(UNPRIVILEGED_ID);
    }
    let mut child = command
        .arg(EPHEMERAL_EXEC_COMMAND)
        .env("SSL_CERT_FILE", "/fixture/proxy-ca.pem")
        .env_remove("NODE_EXTRA_CA_CERTS")
        .env_remove("REQUESTS_CA_BUNDLE")
        .env("UNRELATED_ENV", "host-fixture")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()?;
    child
        .stdin
        .take()
        .ok_or("missing helper stdin")?
        .write_all(&input)?;
    Ok(child.wait_with_output()?)
}

fn script(request: &mut EphemeralExecRequest, content: &str) {
    let path = task_directory(request).join("run");
    request.argv = vec![path.display().to_string()];
    request.files.push(EphemeralExecInputFile {
        path: "run".into(),
        content_base64: STANDARD.encode(content),
        mode: 0o700,
    });
}

fn successful_response(output: Output) -> TestResult<EphemeralExecResponse> {
    assert!(
        output.status.success(),
        "{:?}",
        String::from_utf8_lossy(&output.stderr)
    );
    Ok(serde_json::from_slice(&output.stdout)?)
}

fn assert_captured_cleanup_fixture(output: Output) -> TestResult {
    let response = successful_response(output)?;
    assert_eq!(response.exit_code, Some(0));
    assert_eq!(response.stdout, "stdout");
    assert_eq!(response.stderr, "stderr");
    let [file] = response.files.as_slice() else {
        return Err("expected one capture entry".into());
    };
    assert_eq!(file.path, "result");
    assert_eq!(file.content_base64.as_deref(), Some("cmVzdWx0"));
    Ok(())
}

#[test]
fn executes_literal_arguments_and_preserves_task_environment() -> TestResult {
    let mut request = request();
    script(
        &mut request,
        r#"#!/bin/sh
set -eu
[ "$(stat -c %a .)" = 700 ]
[ "$(stat -c %a input/value)" = 600 ]
[ "$HOME" = "$PWD" ]
[ "$TMPDIR" = "$PWD" ]
[ "${UNRELATED_ENV-unset}" = unset ]
[ "$SSL_CERT_FILE" = /fixture/proxy-ca.pem ]
[ "$NODE_EXTRA_CA_CERTS" = /usr/local/share/ca-certificates/vm0-proxy-ca.crt ]
[ "$REQUESTS_CA_BUNDLE" = /etc/ssl/certs/ca-certificates.crt ]
printf '%s\n' "$1" "$CALLER_VALUE"
cat input/value > result
printf 'child-stderr' >&2
exit 17
"#,
    );
    request.argv.push("literal argument ; $HOME".into());
    request.env.insert("CALLER_VALUE".into(), "caller".into());
    request.files.push(EphemeralExecInputFile {
        path: "input/value".into(),
        content_base64: STANDARD.encode([0, 1, 2, 255]),
        mode: 0o600,
    });
    request.capture.files = vec!["result".into(), "missing".into()];
    let response = successful_response(exec(&request)?)?;
    assert_eq!(response.exit_code, Some(17));
    assert!(!response.timed_out);
    assert_eq!(response.stdout, "literal argument ; $HOME\ncaller\n");
    assert_eq!(response.stderr, "child-stderr");
    let [file, missing] = response.files.as_slice() else {
        panic!("expected two capture entries");
    };
    assert_eq!(file.content_base64.as_deref(), Some("AAEC/w=="));
    assert_eq!(missing.content_base64, None);
    assert!(!task_directory(&request).exists());
    Ok(())
}

#[test]
fn drains_both_pipes_and_bounds_captured_file_bytes() -> TestResult {
    let mut request = request();
    script(
        &mut request,
        r#"#!/bin/sh
set -eu
head -c 131072 /dev/zero &
head -c 131072 /dev/zero >&2 &
wait
head -c 262145 /dev/zero > big
printf extra > later
"#,
    );
    request.capture = EphemeralExecCapture {
        stdout_max_bytes: 10,
        stderr_max_bytes: 12,
        files: vec!["big".into(), "later".into()],
    };
    let response = successful_response(exec(&request)?)?;
    assert_eq!(response.exit_code, Some(0));
    assert_eq!(response.stdout.as_bytes(), [0; 10]);
    assert_eq!(response.stderr.as_bytes(), [0; 12]);
    assert!(response.stdout_truncated && response.stderr_truncated);
    let [big, later] = response.files.as_slice() else {
        panic!("expected two captured files");
    };
    assert!(big.truncated && later.truncated);
    assert_eq!(
        STANDARD
            .decode(big.content_base64.as_ref().unwrap())
            .unwrap()
            .len(),
        EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES
    );
    assert_eq!(later.content_base64.as_deref(), Some(""));
    assert!(!task_directory(&request).exists());
    Ok(())
}

fn wait_for_descendant_exit(pid: Pid) -> TestResult<bool> {
    let pidfd = match pidfd_open(pid, PidfdFlags::empty()) {
        Ok(fd) => fd,
        Err(rustix::io::Errno::SRCH) => return Ok(true), // Already reaped.
        Err(error) => return Err(error.into()),
    };
    let mut events = [PollFd::new(&pidfd, PollFlags::IN)];
    let timeout = Timespec::try_from(Duration::from_secs(1))?;
    poll(&mut events, Some(&timeout))?;
    Ok(events[0].revents().contains(PollFlags::IN))
}

#[test]
fn deadline_and_natural_exit_both_terminate_descendants_before_return() -> TestResult {
    for timeout in [false, true] {
        let mut request = request();
        script(
            &mut request,
            if timeout {
                "#!/bin/sh\nsleep 60 &\nprintf '%s' \"$!\"\nwait\n"
            } else {
                "#!/bin/sh\nsleep 60 &\nprintf '%s' \"$!\"\n"
            },
        );
        request.timeout_ms = 1_000;
        let response = successful_response(exec(&request)?)?;
        assert_eq!(response.timed_out, timeout);
        assert_eq!(response.exit_code, if timeout { None } else { Some(0) });
        // The sleeper holds both writers until exit. Require EOF at return,
        // even though Linux can close the pipes before publishing zombie state.
        assert!(
            !response.stdout_truncated && !response.stderr_truncated,
            "incomplete pipe drain (timeout={timeout})"
        );
        assert!(!task_directory(&request).exists(), "timeout={timeout}");
        let pid = Pid::from_raw(response.stdout.parse()?).ok_or("invalid descendant PID")?;
        assert!(
            wait_for_descendant_exit(pid)?,
            "workload descendant {pid} survived (timeout={timeout})"
        );
    }
    Ok(())
}

#[test]
fn rejects_path_and_environment_overrides_before_execution() -> TestResult {
    let mut request = request();
    request.capture.files = vec!["nested/../outside".into()];
    let rejected = exec(&request)?;
    assert_eq!(rejected.status.code(), Some(2));
    assert!(rejected.stdout.is_empty());
    request.capture.files.clear();
    request
        .env
        .insert("NODE_EXTRA_CA_CERTS".into(), "invalid".into());
    assert_eq!(exec(&request)?.status.code(), Some(2));
    assert!(!task_directory(&request).exists());
    Ok(())
}

#[test]
fn removes_restricted_task_directories_without_following_links() -> TestResult {
    let outside = tempfile::tempdir()?;
    let marker = outside.path().join("marker");
    fs::write(&marker, "keep")?;
    if rustix::process::geteuid().is_root() {
        chown(outside.path(), Some(UNPRIVILEGED_ID), Some(UNPRIVILEGED_ID))?;
    }
    fs::set_permissions(outside.path(), fs::Permissions::from_mode(0o500))?;

    let mut request = request();
    script(
        &mut request,
        r#"#!/bin/sh
set -eu
[ "$(id -u)" -ne 0 ]
mkdir -p "$HOME/cache/locked" "$TMPDIR/read-only"
printf data > "$HOME/cache/entry"
printf data > "$HOME/cache/locked/entry"
printf data > "$TMPDIR/read-only/entry"
ln -s "$1" "$HOME/cache/link"
printf result > result
chmod 000 "$HOME/cache/locked"
chmod 0500 "$HOME/cache"
chmod 0555 "$TMPDIR/read-only"
chmod 0500 "$HOME"
printf stdout
printf stderr >&2
"#,
    );
    request.argv.push(outside.path().display().to_string());
    request.capture.files = vec!["result".into()];

    let output = exec(&request)?;
    let outside_contents = fs::read_to_string(&marker);
    let outside_mode = fs::metadata(outside.path())?.permissions().mode();
    fs::set_permissions(outside.path(), fs::Permissions::from_mode(0o700))?;
    assert_captured_cleanup_fixture(output)?;
    assert!(!task_directory(&request).exists());
    assert_eq!(outside_contents?, "keep");
    assert_eq!(outside_mode & 0o777, 0o500);
    Ok(())
}

#[test]
fn preserves_captured_result_when_cleanup_cannot_unlink_task_root() -> TestResult {
    let mut request = request();
    script(
        &mut request,
        r#"#!/bin/sh
set -eu
printf stdout
printf stderr >&2
printf result > result
mv "$HOME" "$HOME.moved"
"#,
    );
    request.capture.files = vec!["result".into()];

    let output = exec(&request)?;
    // The pinned directory was emptied, but its original name disappeared.
    fs::remove_dir(task_directory(&request).with_extension("moved"))?;
    assert!(String::from_utf8_lossy(&output.stderr).starts_with("ephemeral exec cleanup failed"));
    assert_captured_cleanup_fixture(output)
}

#[test]
fn refuses_preexisting_directory_links_and_cleans_up_capture_errors() -> TestResult {
    let mut request = request();
    let unrelated = tempfile::tempdir().unwrap();
    let path = task_directory(&request);
    symlink(unrelated.path(), &path).unwrap();
    assert_eq!(exec(&request)?.status.code(), Some(1));
    assert!(path.is_symlink());
    assert_eq!(unrelated.path().read_dir().unwrap().count(), 0);
    fs::remove_file(&path).unwrap();

    script(
        &mut request,
        r#"#!/bin/sh
set -eu
mkdir locked
printf data > locked/entry
chmod 000 locked
ln -s run output
"#,
    );
    request.capture.files = vec!["output".into()];
    let output = exec(&request)?;
    assert_eq!(output.status.code(), Some(1));
    assert!(output.stdout.is_empty());
    assert!(!path.exists());
    Ok(())
}
