#![cfg(target_os = "linux")]

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::os::unix::fs::symlink;
use std::path::PathBuf;
use std::process::{Command, Output, Stdio};

use base64::{Engine, engine::general_purpose::STANDARD};
use guest_contracts::ephemeral_exec::{
    EPHEMERAL_EXEC_COMMAND, EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES, EphemeralExecCapture,
    EphemeralExecInputFile, EphemeralExecRequest, EphemeralExecResponse,
};
use uuid::Uuid;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error>>;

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
    let mut child = Command::new(env!("CARGO_BIN_EXE_guest-agent"))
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
        assert!(!response.stdout_truncated);
        let pid = response.stdout.parse::<u32>().unwrap();
        if let Ok(stat) = fs::read_to_string(format!("/proc/{pid}/stat")) {
            assert!(
                stat.rsplit_once(") ")
                    .is_some_and(|(_, fields)| fields.starts_with('Z')),
                "workload descendant survived: {stat}"
            );
        }
        assert!(!task_directory(&request).exists());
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
fn refuses_preexisting_directory_links_and_cleans_up_capture_errors() -> TestResult {
    let mut request = request();
    let unrelated = tempfile::tempdir().unwrap();
    let path = task_directory(&request);
    symlink(unrelated.path(), &path).unwrap();
    assert_eq!(exec(&request)?.status.code(), Some(1));
    assert!(path.is_symlink());
    assert_eq!(unrelated.path().read_dir().unwrap().count(), 0);
    fs::remove_file(&path).unwrap();

    script(&mut request, "#!/bin/sh\nln -s run output\n");
    request.capture.files = vec!["output".into()];
    let output = exec(&request)?;
    assert_eq!(output.status.code(), Some(1));
    assert!(output.stdout.is_empty());
    assert!(!path.exists());
    Ok(())
}
