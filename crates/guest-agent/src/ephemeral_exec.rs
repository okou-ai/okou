//! Run a short workload without initializing the ordinary Run runtime.

use std::io::{self, Read, Write};
use std::pin::pin;
use std::process::{ExitStatus, Stdio};
use std::time::Duration;

use guest_contracts::ephemeral_exec::{
    EPHEMERAL_EXEC_MAX_REQUEST_BYTES, EPHEMERAL_EXEC_PROXY_CA_ENV, EphemeralExecRequest,
    EphemeralExecResponse, decode_ephemeral_exec_inputs,
};
use guest_contracts::runtime_environment::{SYSTEM_PATH, TRUSTED_ROOTFS_ENVIRONMENT};
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::{Child, Command};
use tokio::sync::oneshot;
use tokio::time::Instant;

use crate::cli::child_exit_notifier::ChildExitNotifier;
use crate::cli::process_group::ChildProcessGroup;

mod files;

const DRAIN_GRACE: Duration = Duration::from_millis(250);

/// A valid child outcome is returned as JSON. Helper failures use a separate
/// exit code and never print the request, arguments, environment, or files.
pub fn run_from_stdio() -> i32 {
    let request = match read_request(io::stdin().lock()) {
        Ok(request) => request,
        Err(_) => {
            eprintln!("invalid ephemeral exec request");
            return 2;
        }
    };
    let response = execute(request);
    match response {
        Ok(response) => {
            if serde_json::to_writer(io::stdout().lock(), &response).is_ok() {
                return 0;
            }
            eprintln!("write ephemeral exec result failed");
        }
        Err(_) => eprintln!("ephemeral exec failed to prepare, execute, or capture"),
    }
    1
}

fn invalid_request() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "invalid ephemeral exec request",
    )
}

fn read_request(input: impl Read) -> io::Result<EphemeralExecRequest> {
    let mut json = Vec::new();
    input
        .take((EPHEMERAL_EXEC_MAX_REQUEST_BYTES + 1) as u64)
        .read_to_end(&mut json)?;
    if json.len() > EPHEMERAL_EXEC_MAX_REQUEST_BYTES {
        return Err(invalid_request());
    }
    let request: EphemeralExecRequest =
        serde_json::from_slice(&json).map_err(|_| invalid_request())?;
    request.validate()?;
    Ok(request)
}

fn execute(request: EphemeralExecRequest) -> io::Result<EphemeralExecResponse> {
    let inputs = decode_ephemeral_exec_inputs(&request.files)?;
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let directory = files::TaskDirectory::create(request.task_id)?;
    let result = directory
        .write_inputs(request.files.iter().zip(inputs))
        .and_then(|()| runtime.block_on(run(&request, &directory)));
    if let Err(error) = directory.remove() {
        // The Supervisor tears down the disposable sandbox after execution.
        let _ = writeln!(
            io::stderr().lock(),
            "ephemeral exec cleanup failed ({})",
            error.kind()
        );
    }
    result
}

async fn run(
    request: &EphemeralExecRequest,
    directory: &files::TaskDirectory,
) -> io::Result<EphemeralExecResponse> {
    let (program, args) = request.argv.split_first().ok_or_else(invalid_request)?;
    let mut command = Command::new(program);
    command
        .args(args)
        .current_dir(directory.path())
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("HOME", directory.path())
        .env("TMPDIR", directory.path())
        .envs(&request.env)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        .kill_on_drop(true);
    for (name, default) in TRUSTED_ROOTFS_ENVIRONMENT {
        if EPHEMERAL_EXEC_PROXY_CA_ENV.contains(name) {
            let value = std::env::var_os(name)
                .filter(|value| !value.is_empty())
                .unwrap_or_else(|| (*default).into());
            command.env(name, value);
        }
    }

    let start = Instant::now();
    let deadline = start + Duration::from_millis(request.timeout_ms);
    let mut child = command.spawn()?;
    let group = ChildProcessGroup::from_group_leader_child(&child).ok_or_else(invalid_request)?;
    let child_stdout = child.stdout.take().ok_or_else(invalid_request)?;
    let child_stderr = child.stderr.take().ok_or_else(invalid_request)?;
    let mut stdout = Capture::new(request.capture.stdout_max_bytes);
    let mut stderr = Capture::new(request.capture.stderr_max_bytes);
    let (settled_tx, settled_rx) = oneshot::channel();
    let settle = async {
        let outcome = settle_child(&mut child, group, deadline).await;
        let _ = settled_tx.send(());
        outcome
    };
    let drain = async {
        let capture = pin!(async {
            tokio::try_join!(stdout.drain(child_stdout), stderr.drain(child_stderr))?;
            Ok::<(), io::Error>(())
        });
        let mut capture = capture;
        tokio::select! {
            result = &mut capture => result,
            _ = settled_rx => match tokio::time::timeout(DRAIN_GRACE, capture).await {
                Ok(result) => result,
                Err(_) => Ok(()), // An escaped writer cannot hold the helper open.
            },
        }
    };
    let (outcome, drain_result) = tokio::join!(settle, drain);
    let (status, timed_out) = outcome?;
    drain_result?;

    Ok(EphemeralExecResponse {
        exit_code: status.code(),
        timed_out,
        stdout: String::from_utf8_lossy(&stdout.bytes).into_owned(),
        stderr: String::from_utf8_lossy(&stderr.bytes).into_owned(),
        stdout_truncated: stdout.truncated || !stdout.eof,
        stderr_truncated: stderr.truncated || !stderr.eof,
        files: directory.capture(&request.capture.files)?,
        duration_ms: u64::try_from(start.elapsed().as_millis()).unwrap_or(u64::MAX),
    })
}

async fn settle_child(
    child: &mut Child,
    group: ChildProcessGroup,
    deadline: Instant,
) -> io::Result<(ExitStatus, bool)> {
    let observed = tokio::time::timeout_at(deadline, async {
        ChildExitNotifier::open(child)?.wait_for_exit().await
    })
    .await;

    // Keep the direct child unreaped while signaling its group, including
    // natural exit with descendants that still own stdout/stderr.
    group.sigkill();
    if observed.is_err() || matches!(observed, Ok(Err(_))) {
        // The direct child can move to another group. Retain its handle until
        // reap and terminate it explicitly on timeout or observer failure.
        let _ = child.start_kill();
    }
    let status = child.wait().await?;
    match observed {
        Ok(result) => result.map(|()| (status, false)),
        Err(_) => Ok((status, true)),
    }
}

struct Capture {
    bytes: Vec<u8>,
    limit: usize,
    truncated: bool,
    eof: bool,
}

impl Capture {
    fn new(limit: usize) -> Self {
        Self {
            bytes: Vec::new(),
            limit,
            truncated: false,
            eof: false,
        }
    }

    async fn drain(&mut self, mut reader: impl AsyncRead + Unpin) -> io::Result<()> {
        let mut buffer = [0; 8 * 1024];
        loop {
            let len = reader.read(&mut buffer).await?;
            if len == 0 {
                self.eof = true;
                return Ok(());
            }
            let retained = len.min(self.limit - self.bytes.len());
            if let Some(part) = buffer.get(..retained) {
                self.bytes.extend_from_slice(part);
            }
            self.truncated |= retained < len;
        }
    }
}
