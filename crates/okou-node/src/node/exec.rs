//! `svc:exec`: `POST /v1/exec` + `Upgrade: okou-exec/1`, then exec framing.
//! A `script` runs detached in the user's shell (`exec_job`); an `argv`
//! (rsync) stays attached to its stream and ends when the stream closes.

use std::collections::HashMap;
use std::io;
use std::process::Stdio;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use hyper::{StatusCode, Version};
use serde::Deserialize;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::process::{Child, Command};
use tokio::sync::{Notify, mpsc};

use crate::activity_log::{
    ActivityLabels, MAX_INLINE_PREVIEW_BYTES, PipeActivityRecord, append_activity_record,
    now_iso8601, parse_rsync_activity_meta,
};
use crate::config::home_dir;
use crate::node::context::NodeContext;
use crate::node::exec_codec::{self, Decoder, ErrorPayload, ExitPayload};
use crate::node::exec_job;
use crate::node::http::{self, Request, Response, UpgradeSlot};
use crate::node::ticket::TicketClaims;

pub const UPGRADE_PROTOCOL: &str = "okou-exec/1";
pub(crate) const KILL_GRACE: Duration = Duration::from_secs(2);
const MAX_REQUEST_BYTES: usize = 256 * 1024;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExecRequest {
    #[serde(default)]
    pub argv: Option<Vec<String>>,
    #[serde(default)]
    pub script: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub env: Option<HashMap<String, String>>,
    #[serde(default)]
    pub timeout_ms: Option<u64>,
    /// Script output relayed per stream; the rest stays in the output file.
    #[serde(default)]
    pub max_transfer_bytes: Option<u64>,
}

impl ExecRequest {
    fn argv_command(
        argv: &[String],
        cwd: &std::path::Path,
        env: Option<&HashMap<String, String>>,
    ) -> Option<Command> {
        let (program, args) = argv.split_first()?;
        let mut command = Command::new(program);
        command
            .args(args)
            .current_dir(cwd)
            .envs(env.cloned().unwrap_or_default())
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .process_group(0)
            .kill_on_drop(true);
        Some(command)
    }

    /// The working directory: the requested one, else the home directory.
    pub(crate) fn cwd(&self) -> std::path::PathBuf {
        self.cwd
            .clone()
            .map(std::path::PathBuf::from)
            .or_else(|| home_dir().ok())
            .unwrap_or_else(|| "/".into())
    }
}

fn signal_process_group(child: &Child, signal: libc::c_int) {
    if let Some(pid) = child.id().and_then(|pid| libc::pid_t::try_from(pid).ok()) {
        // SAFETY: killpg only sends a signal to the child's own process group.
        unsafe {
            libc::killpg(pid, signal);
        }
    }
}

pub(crate) fn parse_signal(name: &str) -> Option<libc::c_int> {
    match name {
        "INT" => Some(libc::SIGINT),
        "TERM" => Some(libc::SIGTERM),
        "KILL" => Some(libc::SIGKILL),
        _ => None,
    }
}

/// The start of one output stream, kept for the activity log preview.
#[derive(Default)]
struct OutputPreview {
    bytes: Vec<u8>,
    truncated: bool,
}

impl OutputPreview {
    fn push(&mut self, chunk: &[u8]) {
        let room = MAX_INLINE_PREVIEW_BYTES.saturating_sub(self.bytes.len());
        if chunk.len() > room {
            self.truncated = true;
        }
        self.bytes
            .extend_from_slice(chunk.get(..chunk.len().min(room)).unwrap_or_default());
    }

    fn text(&self) -> Option<String> {
        (!self.bytes.is_empty()).then(|| String::from_utf8_lossy(&self.bytes).into_owned())
    }
}

/// What the activity log keeps of an exec's streams: the start of its
/// output, or for an rsync transfer the bytes it moved, like the legacy log.
struct Output {
    transfer: bool,
    stdout: OutputPreview,
    stderr: OutputPreview,
    bytes_transferred: u64,
}

impl Output {
    fn new(transfer: bool) -> Self {
        Self {
            transfer,
            stdout: OutputPreview::default(),
            stderr: OutputPreview::default(),
            bytes_transferred: 0,
        }
    }

    fn stdin(&mut self, len: usize) {
        self.bytes_transferred += len as u64;
    }

    fn stdout(&mut self, chunk: &[u8]) {
        self.bytes_transferred += chunk.len() as u64;
        if !self.transfer {
            self.stdout.push(chunk);
        }
    }

    fn stderr(&mut self, chunk: &[u8]) {
        if !self.transfer {
            self.stderr.push(chunk);
        }
    }
}

/// Owns the final activity record of a running exec. `finish` writes it once
/// the child is reaped. If the exec future is dropped first (the session aborts
/// a service that outlives its cancel grace), the guard kills the whole process
/// group and records the exec as cancelled instead of leaving it running.
struct RunningExec {
    pgid: Option<libc::pid_t>,
    record: Option<PipeActivityRecord>,
    output: Output,
}

impl RunningExec {
    fn finish(mut self, status: &'static str, exit: Option<ExitPayload>) {
        if let Some(record) = self.record.take() {
            let mut record = self.completed(record, status);
            record.exit_code = exit.as_ref().and_then(|e| e.code);
            record.signal = exit.and_then(|e| e.signal);
            append_activity_record(&record);
        }
    }

    fn completed(
        &self,
        mut record: PipeActivityRecord,
        status: &'static str,
    ) -> PipeActivityRecord {
        record.status = status;
        record.finished_at = Some(now_iso8601());
        if self.output.transfer {
            record.bytes_transferred = Some(self.output.bytes_transferred);
        } else {
            record.stdout = self.output.stdout.text();
            record.stderr = self.output.stderr.text();
            record.stdout_truncated = Some(self.output.stdout.truncated);
            record.stderr_truncated = Some(self.output.stderr.truncated);
        }
        record
    }
}

impl Drop for RunningExec {
    fn drop(&mut self) {
        let Some(record) = self.record.take() else {
            return;
        };
        if let Some(pgid) = self.pgid {
            // SAFETY: SIGKILL to the exec's own process group, which is not reaped yet.
            unsafe {
                libc::killpg(pgid, libc::SIGKILL);
            }
        }
        append_activity_record(&self.completed(record, "cancelled"));
    }
}

async fn terminate(child: &mut Child, pgid: &mut Option<libc::pid_t>) {
    signal_process_group(child, libc::SIGTERM);
    if tokio::time::timeout(KILL_GRACE, child.wait())
        .await
        .is_err()
    {
        signal_process_group(child, libc::SIGKILL);
        let _ = child.wait().await;
    }
    *pgid = None;
}

pub(crate) async fn handle(
    mut req: Request,
    upgrade: UpgradeSlot,
    ctx: &NodeContext,
    _claims: &TicketClaims,
    labels: ActivityLabels,
) -> Response {
    if req.version() != Version::HTTP_11 || !http::has_upgrade(req.headers(), UPGRADE_PROTOCOL) {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "Upgrade: okou-exec/1 is required",
        );
    }
    let on_upgrade = hyper::upgrade::on(&mut req);
    let raw = match http::read_body_limited(req.into_body(), MAX_REQUEST_BYTES).await {
        Ok(raw) => raw,
        Err(err) => return http::body_error_response(err),
    };
    let Ok(mut exec_request) = serde_json::from_slice::<ExecRequest>(&raw) else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "Invalid exec request",
        );
    };
    match (exec_request.argv.take(), exec_request.script.take()) {
        (None, Some(script)) => {
            let shell = ctx.shell_env().await;
            let job = match exec_job::prepare(exec_request, script, labels, shell) {
                Ok(job) => job,
                Err(message) => {
                    return http::error_response(
                        StatusCode::INTERNAL_SERVER_ERROR,
                        "internal",
                        &message,
                    );
                }
            };
            upgrade.arm(on_upgrade, move |io| job.run(io));
            http::upgrade_response(UPGRADE_PROTOCOL, &[])
        }
        (Some(argv), None) => {
            let cwd = exec_request.cwd();
            let Some(command) = ExecRequest::argv_command(&argv, &cwd, exec_request.env.as_ref())
            else {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "argv must not be empty",
                );
            };
            upgrade.arm(on_upgrade, move |io| {
                run_argv(io, command, argv, cwd, exec_request.timeout_ms, labels)
            });
            http::upgrade_response(UPGRADE_PROTOCOL, &[])
        }
        _ => http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "Provide exactly one of argv or script",
        ),
    }
}

async fn run_argv<S>(
    mut io: S,
    mut command: Command,
    argv: Vec<String>,
    cwd: std::path::PathBuf,
    timeout_ms: Option<u64>,
    labels: ActivityLabels,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send,
{
    let rsync_meta = (argv.first().is_some_and(|p| p == "rsync")
        && argv.iter().any(|a| a == "--server"))
    .then(|| parse_rsync_activity_meta(argv.get(1..).unwrap_or_default()));
    let activity_id = uuid::Uuid::new_v4().to_string();
    let started_at = now_iso8601();
    let (activity_kind, target) = match &rsync_meta {
        Some((kind, target)) => (*kind, target.clone()),
        None => ("exec", None),
    };
    // A download reads the remote path and an upload writes it; Desktop Logs
    // looks for each under its own field, as the legacy host wrote them.
    let source = (activity_kind == "download")
        .then(|| target.clone())
        .flatten();
    let destination = (activity_kind == "upload").then_some(target).flatten();
    let display = argv.join(" ");
    let cwd = Some(cwd.display().to_string());
    let ActivityLabels {
        reason,
        thread_id,
        thread_title,
    } = labels;

    let mut child = match command.spawn() {
        Ok(child) => child,
        Err(err) => {
            let message = format!("Could not start command: {err}");
            append_activity_record(&PipeActivityRecord {
                id: activity_id,
                kind: activity_kind,
                status: "failed",
                reason,
                thread_id,
                thread_title,
                command: Some(display),
                cwd,
                source,
                destination,
                started_at,
                finished_at: Some(now_iso8601()),
                error: Some(message.clone()),
                ..Default::default()
            });
            let frame = exec_codec::encode_json(
                exec_codec::ERROR,
                &ErrorPayload {
                    code: "spawn_failed".to_string(),
                    message,
                },
            );
            io.write_all(&frame).await?;
            io.flush().await?;
            return io.shutdown().await;
        }
    };
    append_activity_record(&PipeActivityRecord {
        id: activity_id.clone(),
        kind: activity_kind,
        status: "running",
        reason: reason.clone(),
        thread_id: thread_id.clone(),
        thread_title: thread_title.clone(),
        command: Some(display.clone()),
        cwd: cwd.clone(),
        source: source.clone(),
        destination: destination.clone(),
        pid: child.id(),
        started_at: started_at.clone(),
        ..Default::default()
    });
    let mut running = RunningExec {
        pgid: child.id().and_then(|pid| libc::pid_t::try_from(pid).ok()),
        output: Output::new(rsync_meta.is_some()),
        record: Some(PipeActivityRecord {
            id: activity_id,
            kind: activity_kind,
            status: "running",
            reason,
            thread_id,
            thread_title,
            command: Some(display),
            cwd,
            source,
            destination,
            pid: child.id(),
            started_at,
            ..Default::default()
        }),
    };

    let outcome = run(
        &mut io,
        &mut child,
        timeout_ms,
        &mut running.pgid,
        &mut running.output,
    )
    .await;
    match outcome {
        RunOutcome::Exited(exit) => {
            let frame = exec_codec::encode_json(exec_codec::EXIT, &exit);
            let _ = io.write_all(&frame).await;
            let _ = io.flush().await;
            let _ = io.shutdown().await;
            let status = if exit.code == Some(0) {
                "succeeded"
            } else {
                "failed"
            };
            running.finish(status, Some(exit));
        }
        RunOutcome::Cancelled => {
            terminate(&mut child, &mut running.pgid).await;
            running.finish("cancelled", None);
        }
    }
    Ok(())
}

pub(crate) const STDIN_BUFFER_BYTES: usize = 1024 * 1024;

pub(crate) struct AbortOnDrop(pub(crate) tokio::task::JoinHandle<()>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
}

pub(crate) async fn write_stdin(
    mut stdin: tokio::process::ChildStdin,
    mut rx: mpsc::UnboundedReceiver<Option<Vec<u8>>>,
    pending: Arc<AtomicUsize>,
    drained: Arc<Notify>,
) {
    let mut broken = false;
    while let Some(Some(chunk)) = rx.recv().await {
        if !broken && stdin.write_all(&chunk).await.is_err() {
            broken = true;
        }
        pending.fetch_sub(chunk.len(), Ordering::AcqRel);
        drained.notify_waiters();
    }
    drop(stdin);
}

enum RunOutcome {
    Exited(ExitPayload),
    /// The client closed or reset the stream before EXIT.
    Cancelled,
}

pub(crate) fn signal_name(status: &std::process::ExitStatus) -> Option<String> {
    use std::os::unix::process::ExitStatusExt;
    status.signal().map(|signal| match signal {
        libc::SIGINT => "INT".to_string(),
        libc::SIGTERM => "TERM".to_string(),
        libc::SIGKILL => "KILL".to_string(),
        libc::SIGHUP => "HUP".to_string(),
        libc::SIGPIPE => "PIPE".to_string(),
        other => other.to_string(),
    })
}

async fn run<S>(
    io: &mut S,
    child: &mut Child,
    timeout_ms: Option<u64>,
    pgid: &mut Option<libc::pid_t>,
    output: &mut Output,
) -> RunOutcome
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (Some(stdin), Some(mut stdout), Some(mut stderr)) =
        (child.stdin.take(), child.stdout.take(), child.stderr.take())
    else {
        return RunOutcome::Cancelled;
    };
    // stdin is written by its own task so a child blocked on a full stdout
    // pipe cannot deadlock the loop; reads from the stream pause while more
    // than STDIN_BUFFER_BYTES are queued, which holds back the tunnel window.
    let pending = Arc::new(AtomicUsize::new(0));
    let drained = Arc::new(Notify::new());
    let (stdin_tx, stdin_rx) = mpsc::unbounded_channel::<Option<Vec<u8>>>();
    let writer = tokio::spawn(write_stdin(
        stdin,
        stdin_rx,
        pending.clone(),
        drained.clone(),
    ));
    let _abort_writer = AbortOnDrop(writer);
    let mut stdin_open = true;
    let deadline = timeout_ms.map(|ms| tokio::time::Instant::now() + Duration::from_millis(ms));
    let mut kill_deadline: Option<tokio::time::Instant> = None;
    let mut timed_out = false;
    let mut decoder = Decoder::default();
    let mut in_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let mut out_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let mut err_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let mut stdout_open = true;
    let mut stderr_open = true;
    let mut client_open = true;
    let mut status: Option<std::process::ExitStatus> = None;

    loop {
        if !stdout_open && !stderr_open && status.is_some() {
            break;
        }
        let sleep = async {
            if status.is_some() {
                return std::future::pending().await;
            }
            match (deadline, kill_deadline) {
                (Some(at), _) if !timed_out => tokio::time::sleep_until(at).await,
                (_, Some(at)) => tokio::time::sleep_until(at).await,
                _ => std::future::pending().await,
            }
        };
        let drained_notified = drained.notified();
        tokio::pin!(drained_notified);
        drained_notified.as_mut().enable();
        let stdin_full = pending.load(Ordering::Acquire) >= STDIN_BUFFER_BYTES;
        let mut wrote = false;
        tokio::select! {
            () = &mut drained_notified, if client_open && stdin_full => {}
            read = io.read(&mut in_buf), if client_open && !stdin_full => {
                let read = match read {
                    Ok(0) | Err(_) => return RunOutcome::Cancelled,
                    Ok(n) => n,
                };
                decoder.push(in_buf.get(..read).unwrap_or_default());
                loop {
                    match decoder.next_message() {
                        Ok(Some((exec_codec::STDIN, payload))) => {
                            if stdin_open {
                                output.stdin(payload.len());
                                pending.fetch_add(payload.len(), Ordering::AcqRel);
                                let _ = stdin_tx.send(Some(payload));
                            }
                        }
                        Ok(Some((exec_codec::STDIN_EOF, _))) => {
                            if stdin_open {
                                stdin_open = false;
                                let _ = stdin_tx.send(None);
                            }
                        }
                        Ok(Some((exec_codec::SIGNAL, payload))) => {
                            if let Some(signal) = parse_signal(&String::from_utf8_lossy(&payload)) {
                                signal_process_group(child, signal);
                            }
                        }
                        Ok(Some(_)) => {}
                        Ok(None) => break,
                        Err(_) => return RunOutcome::Cancelled,
                    }
                }
            }
            read = stdout.read(&mut out_buf), if stdout_open => {
                match read {
                    Ok(0) | Err(_) => stdout_open = false,
                    Ok(n) => {
                        let chunk = out_buf.get(..n).unwrap_or_default();
                        output.stdout(chunk);
                        let frame = exec_codec::encode(exec_codec::STDOUT, chunk);
                        if io.write_all(&frame).await.is_err() {
                            if status.is_some() {
                                break;
                            }
                            return RunOutcome::Cancelled;
                        }
                        wrote = true;
                    }
                }
            }
            read = stderr.read(&mut err_buf), if stderr_open => {
                match read {
                    Ok(0) | Err(_) => stderr_open = false,
                    Ok(n) => {
                        let chunk = err_buf.get(..n).unwrap_or_default();
                        output.stderr(chunk);
                        let frame = exec_codec::encode(exec_codec::STDERR, chunk);
                        if io.write_all(&frame).await.is_err() {
                            if status.is_some() {
                                break;
                            }
                            return RunOutcome::Cancelled;
                        }
                        wrote = true;
                    }
                }
            }
            waited = child.wait(), if status.is_none() => {
                kill_deadline = None;
                match waited {
                    Ok(exit) => {
                        *pgid = None;
                        status = Some(exit);
                    }
                    Err(_) => return RunOutcome::Cancelled,
                }
                // The client may not read further; stop waiting for its input.
                client_open = false;
            }
            () = sleep => {
                if !timed_out {
                    timed_out = true;
                    signal_process_group(child, libc::SIGTERM);
                    kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
                } else {
                    kill_deadline = None;
                    signal_process_group(child, libc::SIGKILL);
                }
            }
        }
        if wrote && let Err(err) = io.flush().await {
            tracing::warn!(error = %err, "Exec stream flush failed");
            if status.is_some() {
                break;
            }
            return RunOutcome::Cancelled;
        }
    }
    let status = status.unwrap_or_default();
    RunOutcome::Exited(ExitPayload {
        code: status.code(),
        signal: signal_name(&status),
        timed_out,
        stdout_bytes: None,
        stderr_bytes: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn run_clears_pgid_once_child_is_reaped() {
        let mut command = ExecRequest::argv_command(
            &["/bin/sh".into(), "-c".into(), "printf ok".into()],
            std::path::Path::new("/tmp"),
            None,
        )
        .unwrap();
        let mut child = command.spawn().unwrap();
        let mut pgid = child.id().and_then(|pid| libc::pid_t::try_from(pid).ok());
        assert!(pgid.is_some());

        let (mut server_io, mut client_io) = tokio::io::duplex(4096);
        let drain = tokio::spawn(async move {
            let mut buf = Vec::new();
            let _ = client_io.read_to_end(&mut buf).await;
            buf
        });
        let mut output = Output::new(false);
        let outcome = run(&mut server_io, &mut child, None, &mut pgid, &mut output).await;
        drop(server_io);
        let _ = drain.await;

        assert!(matches!(
            outcome,
            RunOutcome::Exited(ExitPayload { code: Some(0), .. })
        ));
        assert!(pgid.is_none(), "pgid must be cleared after child is reaped");
    }
}
