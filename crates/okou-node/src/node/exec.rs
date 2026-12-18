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
use crate::node::process_group::{DropPolicy, ManagedProcessGroup, ProcessSignal, SessionSetup};

pub(super) enum Peer {
    Yamux,
    Quic(std::pin::Pin<Box<dyn Future<Output = ()> + Send>>),
}

impl Peer {
    async fn stopped(&mut self) {
        match self {
            Self::Quic(stopped) => stopped.await,
            Self::Yamux => std::future::pending().await,
        }
    }
}

pub const UPGRADE_PROTOCOL: &str = "okou-exec/1";
pub(crate) const KILL_GRACE: Duration = Duration::from_secs(2);
const EXIT_DRAIN_TIMEOUT: Duration = Duration::from_millis(200);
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
    /// Optional combined completion preview for script stdout and stderr.
    #[serde(default)]
    pub preview_bytes: Option<u64>,
}

impl ExecRequest {
    fn argv_command(
        argv: &[String],
        cwd: &std::path::Path,
        env: Option<&HashMap<String, String>>,
    ) -> Option<std::process::Command> {
        let (program, args) = argv.split_first()?;
        let mut command = std::process::Command::new(program);
        command
            .args(args)
            .current_dir(cwd)
            .envs(env.cloned().unwrap_or_default())
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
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
/// a service that outlives its cancel grace), [`ActiveExec`] drops its
/// [`ManagedProcessGroup`] first to kill the whole process group and then this
/// guard records the exec as cancelled.
struct RunningExec {
    record: Option<PipeActivityRecord>,
    output: Output,
}

/// Pairs the managed process group with its activity-log guard.
///
/// Field order is load-bearing: Rust drops struct fields in declaration order,
/// so dropping an in-flight `ActiveExec` kills the unreaped process group
/// before `RunningExec::drop` appends the `"cancelled"` activity record.
struct ActiveExec {
    group: ManagedProcessGroup,
    running: RunningExec,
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
        append_activity_record(&self.completed(record, "cancelled"));
    }
}

pub(super) async fn handle(
    mut req: Request,
    upgrade: UpgradeSlot,
    ctx: &NodeContext,
    peer: Peer,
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
                run_argv(
                    io,
                    command,
                    argv,
                    cwd,
                    exec_request.timeout_ms,
                    labels,
                    peer,
                )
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
    command: std::process::Command,
    argv: Vec<String>,
    cwd: std::path::PathBuf,
    timeout_ms: Option<u64>,
    labels: ActivityLabels,
    peer: Peer,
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

    let group = match ManagedProcessGroup::spawn(
        command,
        SessionSetup::NewSession,
        DropPolicy::KillGroup,
    ) {
        Ok(group) => group,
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
    let pid = group.id();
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
        pid,
        started_at: started_at.clone(),
        ..Default::default()
    });
    let mut active = ActiveExec {
        group,
        running: RunningExec {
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
                pid,
                started_at,
                ..Default::default()
            }),
        },
    };

    let outcome = run(
        &mut io,
        &mut active.group,
        timeout_ms,
        &mut active.running.output,
        peer,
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
            active.running.finish(status, Some(exit));
        }
        RunOutcome::Cancelled => {
            let _ = active.group.terminate(KILL_GRACE).await;
            active.running.finish("cancelled", None);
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
    /// The stream or command failed before we observed the leader's exit.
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
    group: &mut ManagedProcessGroup,
    timeout_ms: Option<u64>,
    output: &mut Output,
    mut peer: Peer,
) -> RunOutcome
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (Some(stdin), Some(mut stdout), Some(mut stderr)) =
        (group.take_stdin(), group.take_stdout(), group.take_stderr())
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
    let mut deadline = timeout_ms.map(|ms| tokio::time::Instant::now() + Duration::from_millis(ms));
    let mut timed_out = false;
    let mut decoder = Decoder::default();
    let mut in_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let mut out_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let mut err_buf = vec![0u8; exec_codec::MAX_PAYLOAD_BYTES];
    let (mut reader, mut writer) = tokio::io::split(io);
    // Keep one frame through flush. write_all_buf advances its cursor even
    // when a deadline or child exit wins the select during a partial write.
    let mut pending_frame: Option<io::Cursor<Vec<u8>>> = None;
    let mut stdout_open = true;
    let mut stderr_open = true;
    let mut status: Option<std::process::ExitStatus> = None;

    loop {
        let writing = pending_frame.is_some();
        if status.is_some() && !stdout_open && !stderr_open && !writing {
            break;
        }
        let sleep = async {
            match deadline {
                Some(at) => tokio::time::sleep_until(at).await,
                None => std::future::pending().await,
            }
        };
        let drained_notified = drained.notified();
        tokio::pin!(drained_notified);
        drained_notified.as_mut().enable();
        let stdin_full = status.is_none() && pending.load(Ordering::Acquire) >= STDIN_BUFFER_BYTES;
        // Yamux 0.14.1 registers a reader for FIN/RST even with zero
        // capacity and unread data. By 1 MiB the HTTP upgrade prefix is
        // exhausted. Generic AsyncRead does not guarantee this behavior.
        let input: &mut [u8] = if stdin_full { &mut [] } else { &mut in_buf };
        // After reap, finish an in-flight frame before a client EOF can end the drain.
        let read_client =
            (status.is_none() || !writing) && (!stdin_full || matches!(peer, Peer::Yamux));
        tokio::select! {
            () = peer.stopped() => return RunOutcome::Cancelled,
            () = &mut drained_notified, if stdin_full => {}
            read = reader.read(input), if read_client => {
                // After reap only a disconnect matters. Keep the leader's result.
                let read = match read {
                    Ok(0) | Err(_) if status.is_some() => break,
                    Ok(0) | Err(_) => return RunOutcome::Cancelled,
                    Ok(_) if status.is_some() => continue,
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
                            if let Some(signal) =
                                ProcessSignal::parse_exec(&String::from_utf8_lossy(&payload))
                            {
                                group.signal(signal);
                            }
                        }
                        Ok(Some(_)) => {}
                        Ok(None) => break,
                        Err(_) => return RunOutcome::Cancelled,
                    }
                }
            }
            read = stdout.read(&mut out_buf), if stdout_open && !writing => {
                match read {
                    Ok(0) | Err(_) => stdout_open = false,
                    Ok(n) => {
                        let chunk = out_buf.get(..n).unwrap_or_default();
                        output.stdout(chunk);
                        let frame = exec_codec::encode(exec_codec::STDOUT, chunk);
                        pending_frame = Some(io::Cursor::new(frame));
                    }
                }
            }
            read = stderr.read(&mut err_buf), if stderr_open && !writing => {
                match read {
                    Ok(0) | Err(_) => stderr_open = false,
                    Ok(n) => {
                        let chunk = err_buf.get(..n).unwrap_or_default();
                        output.stderr(chunk);
                        let frame = exec_codec::encode(exec_codec::STDERR, chunk);
                        pending_frame = Some(io::Cursor::new(frame));
                    }
                }
            }
            result = async {
                if let Some(frame) = &mut pending_frame {
                    writer.write_all_buf(frame).await?;
                }
                writer.flush().await.inspect_err(|err| {
                    tracing::warn!(error = %err, "Exec stream flush failed");
                })
            }, if writing => {
                if result.is_err() {
                    if status.is_some() {
                        break;
                    }
                    return RunOutcome::Cancelled;
                }
                pending_frame = None;
            }
            waited = group.wait(), if status.is_none() => {
                match waited {
                    Ok(exit) => {
                        status = Some(exit);
                    }
                    Err(_) => return RunOutcome::Cancelled,
                }
                // Descendants can keep either pipe open. Replace any command
                // or escalation deadline with one fixed window for trailing output.
                deadline = Some(tokio::time::Instant::now() + EXIT_DRAIN_TIMEOUT);
            }
            () = sleep => {
                if status.is_some() {
                    // Stop reading pipes, but never splice EXIT into a partial frame.
                    stdout_open = false;
                    stderr_open = false;
                    deadline = None;
                } else if !timed_out {
                    timed_out = true;
                    group.signal(ProcessSignal::Term);
                    deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
                } else {
                    deadline = None;
                    group.signal(ProcessSignal::Kill);
                }
            }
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
    async fn timeout_reaps_child_during_partial_stdout_write() {
        check_blocked_output("printf ready; exec sleep 30", 0, exec_codec::STDOUT, "TERM").await;
    }

    #[tokio::test]
    async fn timeout_escalates_during_stderr_flush() {
        check_blocked_output(
            "trap '' TERM; printf ready >&2; exec sleep 30",
            64,
            exec_codec::STDERR,
            "KILL",
        )
        .await;
    }

    async fn check_blocked_output(script: &str, capacity: usize, stream: u8, signal: &str) {
        let command = ExecRequest::argv_command(
            &["/bin/sh".into(), "-c".into(), script.into()],
            std::path::Path::new("/tmp"),
            None,
        )
        .unwrap();
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let pid = group.handle().pgid().unwrap();
        // The one-byte stream stalls either the write itself (no buffering)
        // or the flush (the entire frame fits in the buffer).
        let (server, mut client) = tokio::io::duplex(1);
        let mut server = tokio::io::BufWriter::with_capacity(capacity, server);
        let task = tokio::spawn(async move {
            run(
                &mut server,
                &mut group,
                Some(500),
                &mut Output::new(false),
                super::Peer::Yamux,
            )
            .await
        });
        tokio::time::timeout(Duration::from_secs(5), async {
            let mut frame = vec![client.read_u8().await.unwrap()];
            // SAFETY: signal 0 only probes the session leader's existence.
            while unsafe { libc::kill(pid, 0) } == 0 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            // A pipe drain deadline must not truncate a frame already in flight.
            tokio::time::pause();
            tokio::time::sleep(EXIT_DRAIN_TIMEOUT * 2).await;
            tokio::time::resume();
            client.read_to_end(&mut frame).await.unwrap();
            assert_eq!(frame, exec_codec::encode(stream, b"ready"));
            let RunOutcome::Exited(exit) = task.await.unwrap() else {
                panic!("expected a timeout, got cancellation");
            };
            assert!(exit.timed_out);
            assert_eq!(exit.signal.as_deref(), Some(signal));
        })
        .await
        .expect("the child must be reaped before the reader resumes");
    }

    #[tokio::test]
    async fn client_close_ends_the_pipe_drain_after_reap() {
        use std::task::Poll;

        let command = ExecRequest::argv_command(
            &["/bin/sh".into(), "-c".into(), "sleep 3 &".into()],
            std::path::Path::new("/tmp"),
            None,
        )
        .unwrap();
        let mut group =
            ManagedProcessGroup::spawn(command, SessionSetup::NewSession, DropPolicy::KillGroup)
                .unwrap();
        let handle = group.handle();
        assert!(handle.pgid().is_some());

        let (mut server_io, client_io) = tokio::io::duplex(4096);
        let mut output = Output::new(false);
        let mut running = std::pin::pin!(run(
            &mut server_io,
            &mut group,
            None,
            &mut output,
            super::Peer::Yamux
        ));
        // Drive the loop up to the first wait for inherited pipes, without
        // racing a wall-clock sleep against the drain deadline.
        std::future::poll_fn(|cx| {
            assert!(running.as_mut().poll(cx).is_pending());
            if handle.pgid().is_none() {
                Poll::Ready(())
            } else {
                Poll::Pending
            }
        })
        .await;

        drop(client_io);
        assert!(matches!(
            futures_util::poll!(running),
            Poll::Ready(RunOutcome::Exited(ExitPayload { code: Some(0), .. }))
        ));
        assert!(handle.pgid().is_none());
    }
}
