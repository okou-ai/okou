use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::time::{Duration, SystemTime};

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::process::Command;
use tokio::sync::{Notify, mpsc};
use uuid::Uuid;

use crate::activity_log::{
    MAX_INLINE_PREVIEW_BYTES, PipeActivityRecord, append_activity_record, now_iso8601,
    parse_rsync_activity_meta, read_bounded_preview,
};
use crate::config::{ensure_private_dir, home_dir};
use crate::pipe_host::{
    CONNECTION_WINDOW_BYTES, MAX_FRAME_PAYLOAD_BYTES, OutboundEvent, StreamCommand,
    WINDOW_UPDATE_THRESHOLD_BYTES,
};

const EXEC_MSG_STARTED: u8 = 0x01;
const EXEC_MSG_STDOUT: u8 = 0x02;
const EXEC_MSG_STDERR: u8 = 0x03;
const EXEC_MSG_TRUNCATED: u8 = 0x04;
const EXEC_MSG_EXITED: u8 = 0x05;
const EXEC_MSG_ERROR: u8 = 0x06;

const MAX_EXEC_REQUEST_BYTES: usize = 128 * 1024;
const FILE_TAIL_INTERVAL: Duration = Duration::from_millis(25);
const REMOTE_JOB_TTL: Duration = Duration::from_secs(60 * 60);
const STREAM_CHUNK_BYTES: usize = 32 * 1024;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RemoteExecRequest {
    job_id: String,
    command: String,
    #[serde(default)]
    cwd: Option<String>,
    #[serde(default)]
    reason: Option<String>,
    #[serde(default)]
    thread_id: Option<String>,
    #[serde(default)]
    thread_title: Option<String>,
    max_transfer_bytes: usize,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct RemoteExecStarted {
    pid: u32,
    remote_stdout_path: String,
    remote_stderr_path: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct RemoteExecTruncated {
    stream: &'static str,
    bytes_sent: usize,
    remote_path: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct RemoteExecExited {
    exit_code: Option<i32>,
    signal: Option<String>,
    stdout_bytes: u64,
    stderr_bytes: u64,
    stdout_truncated: bool,
    stderr_truncated: bool,
    remote_stdout_path: Option<String>,
    remote_stderr_path: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct RemoteExecError {
    message: String,
}

fn valid_job_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn remote_jobs_root() -> PathBuf {
    // SAFETY: getuid() has no failure modes or side effects.
    let uid = unsafe { libc::getuid() };
    std::env::temp_dir().join(format!("okou-remote-host-{uid}"))
}

fn cleanup_expired_job_dirs(root: &Path) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    let now = SystemTime::now();
    for entry in entries.flatten() {
        let path = entry.path();
        if let Ok(meta) = fs::metadata(&path)
            && let Ok(modified) = meta.modified()
            && let Ok(age) = now.duration_since(modified)
            && age >= REMOTE_JOB_TTL
        {
            let _ = fs::remove_dir_all(&path);
        }
    }
}

fn encode_exec_message(tag: u8, payload: &[u8]) -> Vec<u8> {
    let len = u32::try_from(payload.len()).unwrap_or(u32::MAX);
    let mut out = Vec::with_capacity(5 + payload.len());
    out.push(tag);
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

fn encode_exec_json<T: Serialize>(tag: u8, value: &T) -> Vec<u8> {
    let payload = serde_json::to_vec(value).unwrap_or_default();
    encode_exec_message(tag, &payload)
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn write_stream_bytes(
    stream_id: u32,
    data: &[u8],
    outbound_tx: &mpsc::UnboundedSender<OutboundEvent>,
    credit: &Arc<AtomicUsize>,
    credit_notify: &Arc<Notify>,
    stream_closed: &Arc<AtomicBool>,
    conn_replay_bytes: &Arc<AtomicUsize>,
    conn_window_notify: &Arc<Notify>,
    conn_closed: &Arc<AtomicBool>,
) -> bool {
    let mut offset = 0usize;
    while offset < data.len() {
        if stream_closed.load(Ordering::Acquire) || conn_closed.load(Ordering::Acquire) {
            return false;
        }
        let available = credit.load(Ordering::Acquire);
        if available == 0 {
            credit_notify.notified().await;
            continue;
        }
        if conn_replay_bytes.load(Ordering::Acquire) >= CONNECTION_WINDOW_BYTES {
            conn_window_notify.notified().await;
            continue;
        }
        let size = MAX_FRAME_PAYLOAD_BYTES
            .min(available)
            .min(data.len() - offset);
        credit.fetch_sub(size, Ordering::AcqRel);
        let payload = data.get(offset..offset + size).unwrap_or(&[]).to_vec();
        if outbound_tx
            .send(OutboundEvent::Data { stream_id, payload })
            .is_err()
        {
            return false;
        }
        offset = offset.saturating_add(size);
    }
    true
}

struct FileTail {
    kind: &'static str,
    tag: u8,
    path: PathBuf,
    file: File,
    offset: usize,
    truncated: bool,
}

impl FileTail {
    fn file_size(&self) -> u64 {
        fs::metadata(&self.path).map(|m| m.len()).unwrap_or(0)
    }

    #[allow(clippy::too_many_arguments)]
    async fn pump(
        &mut self,
        stream_id: u32,
        max_transfer_bytes: usize,
        outbound_tx: &mpsc::UnboundedSender<OutboundEvent>,
        credit: &Arc<AtomicUsize>,
        credit_notify: &Arc<Notify>,
        stream_closed: &Arc<AtomicBool>,
        conn_replay_bytes: &Arc<AtomicUsize>,
        conn_window_notify: &Arc<Notify>,
        conn_closed: &Arc<AtomicBool>,
    ) -> bool {
        if self.truncated
            || stream_closed.load(Ordering::Acquire)
            || conn_closed.load(Ordering::Acquire)
        {
            return !stream_closed.load(Ordering::Acquire) && !conn_closed.load(Ordering::Acquire);
        }
        let mut buf = vec![0u8; STREAM_CHUNK_BYTES];
        loop {
            if stream_closed.load(Ordering::Acquire) || conn_closed.load(Ordering::Acquire) {
                return false;
            }
            let remaining = max_transfer_bytes.saturating_sub(self.offset);
            if remaining == 0 {
                if self.file_size() > self.offset as u64 {
                    self.truncated = true;
                    let frame = encode_exec_json(
                        EXEC_MSG_TRUNCATED,
                        &RemoteExecTruncated {
                            stream: self.kind,
                            bytes_sent: self.offset,
                            remote_path: self.path.display().to_string(),
                        },
                    );
                    return write_stream_bytes(
                        stream_id,
                        &frame,
                        outbound_tx,
                        credit,
                        credit_notify,
                        stream_closed,
                        conn_replay_bytes,
                        conn_window_notify,
                        conn_closed,
                    )
                    .await;
                }
                return true;
            }
            let to_read = buf.len().min(remaining);
            if self.file.seek(SeekFrom::Start(self.offset as u64)).is_err() {
                return true;
            }
            let Some(slice) = buf.get_mut(..to_read) else {
                return true;
            };
            let read_len = match self.file.read(slice) {
                Ok(0) | Err(_) => return true,
                Ok(n) => n,
            };
            self.offset = self.offset.saturating_add(read_len);
            let frame = encode_exec_message(self.tag, buf.get(..read_len).unwrap_or(&[]));
            if !write_stream_bytes(
                stream_id,
                &frame,
                outbound_tx,
                credit,
                credit_notify,
                stream_closed,
                conn_replay_bytes,
                conn_window_notify,
                conn_closed,
            )
            .await
            {
                return false;
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn serve_exec_stream(
    stream_id: u32,
    mut to_local_rx: mpsc::Receiver<StreamCommand>,
    inbound_buffered: Arc<AtomicUsize>,
    outbound_tx: mpsc::UnboundedSender<OutboundEvent>,
    credit: Arc<AtomicUsize>,
    credit_notify: Arc<Notify>,
    stream_closed: Arc<AtomicBool>,
    conn_replay_bytes: Arc<AtomicUsize>,
    conn_window_notify: Arc<Notify>,
    conn_closed: Arc<AtomicBool>,
) {
    let _ = outbound_tx.send(OutboundEvent::Accept { stream_id });

    // Read single-line JSON request from client.
    let mut req_buf: Vec<u8> = Vec::new();
    let mut unacked: usize = 0;
    loop {
        match to_local_rx.recv().await {
            Some(StreamCommand::Data(chunk)) => {
                let len = chunk.len();
                inbound_buffered.fetch_sub(len, Ordering::AcqRel);
                unacked = unacked.saturating_add(len);
                if unacked >= WINDOW_UPDATE_THRESHOLD_BYTES {
                    let inc = u32::try_from(unacked).unwrap_or(u32::MAX);
                    unacked = 0;
                    let _ = outbound_tx.send(OutboundEvent::Window {
                        stream_id,
                        increment: inc,
                    });
                }
                req_buf.extend_from_slice(&chunk);
                if req_buf.len() > MAX_EXEC_REQUEST_BYTES {
                    let _ = outbound_tx.send(OutboundEvent::Reset {
                        stream_id,
                        message: "Remote exec request too large".to_string(),
                    });
                    return;
                }
                if req_buf.contains(&b'\n') {
                    break;
                }
            }
            Some(StreamCommand::End) | None => break,
            Some(StreamCommand::Reset) => return,
        }
    }

    let req: RemoteExecRequest = match serde_json::from_slice(&req_buf) {
        Ok(r) => r,
        Err(_) => {
            let _ = outbound_tx.send(OutboundEvent::Reset {
                stream_id,
                message: "Invalid remote exec request".to_string(),
            });
            return;
        }
    };
    if !valid_job_id(&req.job_id) || req.command.is_empty() {
        let _ = outbound_tx.send(OutboundEvent::Reset {
            stream_id,
            message: "Invalid remote exec request".to_string(),
        });
        return;
    }

    let root = remote_jobs_root();
    let _ = ensure_private_dir(&root);
    cleanup_expired_job_dirs(&root);
    let job_dir = root.join(&req.job_id);
    if let Err(err) = ensure_private_dir(&job_dir) {
        let frame = encode_exec_json(
            EXEC_MSG_ERROR,
            &RemoteExecError {
                message: format!("Could not prepare remote job directory: {err}"),
            },
        );
        let _ = write_stream_bytes(
            stream_id,
            &frame,
            &outbound_tx,
            &credit,
            &credit_notify,
            &stream_closed,
            &conn_replay_bytes,
            &conn_window_notify,
            &conn_closed,
        )
        .await;
        let _ = outbound_tx.send(OutboundEvent::End { stream_id });
        return;
    }

    let stdout_path = job_dir.join("stdout");
    let stderr_path = job_dir.join("stderr");
    let stdout_write = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .mode(0o600)
        .open(&stdout_path);
    let stderr_write = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .mode(0o600)
        .open(&stderr_path);
    let (stdout_write, stderr_write) = match (stdout_write, stderr_write) {
        (Ok(o), Ok(e)) => (o, e),
        (Err(err), _) | (_, Err(err)) => {
            let _ = fs::remove_dir_all(&job_dir);
            let frame = encode_exec_json(
                EXEC_MSG_ERROR,
                &RemoteExecError {
                    message: format!("Could not open remote job output files: {err}"),
                },
            );
            let _ = write_stream_bytes(
                stream_id,
                &frame,
                &outbound_tx,
                &credit,
                &credit_notify,
                &stream_closed,
                &conn_replay_bytes,
                &conn_window_notify,
                &conn_closed,
            )
            .await;
            let _ = outbound_tx.send(OutboundEvent::End { stream_id });
            return;
        }
    };
    let (stdout_read, stderr_read) = match (File::open(&stdout_path), File::open(&stderr_path)) {
        (Ok(o), Ok(e)) => (o, e),
        (Err(err), _) | (_, Err(err)) => {
            let _ = fs::remove_dir_all(&job_dir);
            let frame = encode_exec_json(
                EXEC_MSG_ERROR,
                &RemoteExecError {
                    message: format!("Could not read remote job output files: {err}"),
                },
            );
            let _ = write_stream_bytes(
                stream_id,
                &frame,
                &outbound_tx,
                &credit,
                &credit_notify,
                &stream_closed,
                &conn_replay_bytes,
                &conn_window_notify,
                &conn_closed,
            )
            .await;
            let _ = outbound_tx.send(OutboundEvent::End { stream_id });
            return;
        }
    };

    let cwd = req
        .cwd
        .map(PathBuf::from)
        .or_else(|| home_dir().ok())
        .unwrap_or_else(|| PathBuf::from("/"));
    let shell = if cfg!(target_os = "macos") {
        std::env::var("SHELL").unwrap_or_else(|_| "/bin/zsh".to_string())
    } else {
        "/bin/sh".to_string()
    };

    let mut std_cmd = std::process::Command::new(&shell);
    std_cmd
        .arg("-c")
        .arg(&req.command)
        .current_dir(&cwd)
        .stdin(Stdio::null())
        .stdout(Stdio::from(stdout_write))
        .stderr(Stdio::from(stderr_write));
    // Detach into its own session so the remote process keeps running if the
    // sandbox closes and the pipe disconnects.
    // SAFETY: setsid() is async-signal-safe between fork() and exec().
    unsafe {
        std_cmd.pre_exec(|| {
            libc::setsid();
            Ok(())
        });
    }

    let started_at = now_iso8601();
    let reason = req
        .reason
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let thread_id = req
        .thread_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let thread_title = req
        .thread_title
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let mut child = match Command::from(std_cmd).spawn() {
        Ok(child) => child,
        Err(err) => {
            let _ = fs::remove_dir_all(&job_dir);
            let msg = format!("Could not spawn command: {err}");
            append_activity_record(&PipeActivityRecord {
                id: req.job_id.clone(),
                kind: "exec",
                status: "failed",
                reason,
                thread_id,
                thread_title,
                command: Some(req.command.clone()),
                cwd: Some(cwd.display().to_string()),
                started_at,
                finished_at: Some(now_iso8601()),
                error: Some(msg.clone()),
                ..Default::default()
            });
            let frame = encode_exec_json(EXEC_MSG_ERROR, &RemoteExecError { message: msg });
            let _ = write_stream_bytes(
                stream_id,
                &frame,
                &outbound_tx,
                &credit,
                &credit_notify,
                &stream_closed,
                &conn_replay_bytes,
                &conn_window_notify,
                &conn_closed,
            )
            .await;
            let _ = outbound_tx.send(OutboundEvent::End { stream_id });
            return;
        }
    };

    append_activity_record(&PipeActivityRecord {
        id: req.job_id.clone(),
        kind: "exec",
        status: "running",
        reason,
        thread_id,
        thread_title,
        command: Some(req.command.clone()),
        cwd: Some(cwd.display().to_string()),
        pid: child.id(),
        started_at: started_at.clone(),
        remote_stdout_path: Some(stdout_path.display().to_string()),
        remote_stderr_path: Some(stderr_path.display().to_string()),
        ..Default::default()
    });

    if let Some(pid) = child.id() {
        let frame = encode_exec_json(
            EXEC_MSG_STARTED,
            &RemoteExecStarted {
                pid,
                remote_stdout_path: stdout_path.display().to_string(),
                remote_stderr_path: stderr_path.display().to_string(),
            },
        );
        if !write_stream_bytes(
            stream_id,
            &frame,
            &outbound_tx,
            &credit,
            &credit_notify,
            &stream_closed,
            &conn_replay_bytes,
            &conn_window_notify,
            &conn_closed,
        )
        .await
        {
            return;
        }
    }

    let mut stdout_tail = FileTail {
        kind: "stdout",
        tag: EXEC_MSG_STDOUT,
        path: stdout_path.clone(),
        file: stdout_read,
        offset: 0,
        truncated: false,
    };
    let mut stderr_tail = FileTail {
        kind: "stderr",
        tag: EXEC_MSG_STDERR,
        path: stderr_path.clone(),
        file: stderr_read,
        offset: 0,
        truncated: false,
    };

    let mut exit_status: Option<std::process::ExitStatus> = None;
    let mut tick = tokio::time::interval(FILE_TAIL_INTERVAL);
    loop {
        if stream_closed.load(Ordering::Acquire) || conn_closed.load(Ordering::Acquire) {
            // Stop streaming immediately; detached child continues running.
            return;
        }
        if !stdout_tail
            .pump(
                stream_id,
                req.max_transfer_bytes,
                &outbound_tx,
                &credit,
                &credit_notify,
                &stream_closed,
                &conn_replay_bytes,
                &conn_window_notify,
                &conn_closed,
            )
            .await
            || !stderr_tail
                .pump(
                    stream_id,
                    req.max_transfer_bytes,
                    &outbound_tx,
                    &credit,
                    &credit_notify,
                    &stream_closed,
                    &conn_replay_bytes,
                    &conn_window_notify,
                    &conn_closed,
                )
                .await
        {
            return;
        }
        if let Ok(Some(status)) = child.try_wait() {
            exit_status = Some(status);
            break;
        }
        tokio::select! {
            _ = tick.tick() => {}
            cmd = to_local_rx.recv() => {
                if matches!(cmd, Some(StreamCommand::Reset) | None) {
                    return;
                }
            }
            res = child.wait() => {
                if let Ok(status) = res {
                    exit_status = Some(status);
                }
                break;
            }
        }
    }

    // Final drain after exit.
    if !stdout_tail
        .pump(
            stream_id,
            req.max_transfer_bytes,
            &outbound_tx,
            &credit,
            &credit_notify,
            &stream_closed,
            &conn_replay_bytes,
            &conn_window_notify,
            &conn_closed,
        )
        .await
        || !stderr_tail
            .pump(
                stream_id,
                req.max_transfer_bytes,
                &outbound_tx,
                &credit,
                &credit_notify,
                &stream_closed,
                &conn_replay_bytes,
                &conn_window_notify,
                &conn_closed,
            )
            .await
    {
        return;
    }

    let total_stdout = stdout_tail.file_size();
    let total_stderr = stderr_tail.file_size();
    let keep_files = stdout_tail.truncated || stderr_tail.truncated;

    let exit_code = exit_status.and_then(|s| s.code());
    let signal = exit_status
        .and_then(|s| s.signal())
        .map(|sig| format!("SIG{sig}"));

    let stdout_preview = (!stdout_tail.truncated)
        .then(|| read_bounded_preview(&stdout_path, MAX_INLINE_PREVIEW_BYTES))
        .flatten();
    let stderr_preview = (!stderr_tail.truncated)
        .then(|| read_bounded_preview(&stderr_path, MAX_INLINE_PREVIEW_BYTES))
        .flatten();
    append_activity_record(&PipeActivityRecord {
        id: req.job_id.clone(),
        kind: "exec",
        status: "exited",
        exit_code,
        signal: signal.clone(),
        started_at,
        finished_at: Some(now_iso8601()),
        stdout: stdout_preview,
        stderr: stderr_preview,
        remote_stdout_path: stdout_tail
            .truncated
            .then(|| stdout_path.display().to_string()),
        remote_stderr_path: stderr_tail
            .truncated
            .then(|| stderr_path.display().to_string()),
        stdout_truncated: Some(stdout_tail.truncated),
        stderr_truncated: Some(stderr_tail.truncated),
        ..Default::default()
    });

    let summary = encode_exec_json(
        EXEC_MSG_EXITED,
        &RemoteExecExited {
            exit_code,
            signal,
            stdout_bytes: total_stdout,
            stderr_bytes: total_stderr,
            stdout_truncated: stdout_tail.truncated,
            stderr_truncated: stderr_tail.truncated,
            remote_stdout_path: stdout_tail
                .truncated
                .then(|| stdout_path.display().to_string()),
            remote_stderr_path: stderr_tail
                .truncated
                .then(|| stderr_path.display().to_string()),
        },
    );
    let _ = write_stream_bytes(
        stream_id,
        &summary,
        &outbound_tx,
        &credit,
        &credit_notify,
        &stream_closed,
        &conn_replay_bytes,
        &conn_window_notify,
        &conn_closed,
    )
    .await;
    let _ = outbound_tx.send(OutboundEvent::End { stream_id });

    if !keep_files {
        let _ = fs::remove_dir_all(&job_dir);
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn serve_rsync_stream(
    stream_id: u32,
    args: Vec<String>,
    reason: Option<String>,
    thread_id: Option<String>,
    thread_title: Option<String>,
    mut to_local_rx: mpsc::Receiver<StreamCommand>,
    inbound_buffered: Arc<AtomicUsize>,
    outbound_tx: mpsc::UnboundedSender<OutboundEvent>,
    credit: Arc<AtomicUsize>,
    credit_notify: Arc<Notify>,
    stream_closed: Arc<AtomicBool>,
    conn_replay_bytes: Arc<AtomicUsize>,
    conn_window_notify: Arc<Notify>,
    conn_closed: Arc<AtomicBool>,
) {
    if args.first().map(String::as_str) != Some("--server") {
        let _ = outbound_tx.send(OutboundEvent::Reset {
            stream_id,
            message: "Remote rsync stream requires --server arguments".to_string(),
        });
        return;
    }

    let activity_id = Uuid::new_v4().to_string();
    let started_at = now_iso8601();
    let clean_reason = reason
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let clean_thread_id = thread_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let clean_thread_title = thread_title
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let (kind, target_path) = parse_rsync_activity_meta(&args);
    let source = (kind == "download").then(|| target_path.clone()).flatten();
    let destination = (kind == "upload").then(|| target_path.clone()).flatten();

    append_activity_record(&PipeActivityRecord {
        id: activity_id.clone(),
        kind,
        status: "running",
        reason: clean_reason.clone(),
        thread_id: clean_thread_id.clone(),
        thread_title: clean_thread_title.clone(),
        source: source.clone(),
        destination: destination.clone(),
        started_at: started_at.clone(),
        ..Default::default()
    });

    let mut child = match Command::new("rsync")
        .args(&args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
    {
        Ok(child) => child,
        Err(err) => {
            let msg = format!("Could not start rsync: {err}");
            append_activity_record(&PipeActivityRecord {
                id: activity_id,
                kind,
                status: "failed",
                reason: clean_reason,
                thread_id: clean_thread_id,
                thread_title: clean_thread_title,
                source,
                destination,
                started_at,
                finished_at: Some(now_iso8601()),
                error: Some(msg.clone()),
                ..Default::default()
            });
            let _ = outbound_tx.send(OutboundEvent::Reset {
                stream_id,
                message: msg,
            });
            return;
        }
    };

    let (Some(mut child_stdin), Some(mut child_stdout)) = (child.stdin.take(), child.stdout.take())
    else {
        let _ = child.kill().await;
        append_activity_record(&PipeActivityRecord {
            id: activity_id,
            kind,
            status: "failed",
            reason: clean_reason,
            thread_id: clean_thread_id,
            thread_title: clean_thread_title,
            source,
            destination,
            started_at,
            finished_at: Some(now_iso8601()),
            error: Some("rsync stdio unavailable".to_string()),
            ..Default::default()
        });
        let _ = outbound_tx.send(OutboundEvent::Reset {
            stream_id,
            message: "rsync stdio unavailable".to_string(),
        });
        return;
    };

    let _ = outbound_tx.send(OutboundEvent::Accept { stream_id });

    let bytes_counter = Arc::new(AtomicU64::new(0));
    let bytes_counter_write = bytes_counter.clone();
    let count_upload = kind == "upload";
    let outbound_tx_write = outbound_tx.clone();
    let stream_closed_write = stream_closed.clone();
    let write_task = tokio::spawn(async move {
        let mut unacked: usize = 0;
        while let Some(cmd) = to_local_rx.recv().await {
            match cmd {
                StreamCommand::Data(chunk) => {
                    let len = chunk.len();
                    if count_upload {
                        bytes_counter_write.fetch_add(len as u64, Ordering::Relaxed);
                    }
                    let write_res = child_stdin.write_all(&chunk).await;
                    inbound_buffered.fetch_sub(len, Ordering::AcqRel);
                    if write_res.is_err() {
                        stream_closed_write.store(true, Ordering::Release);
                        return;
                    }
                    unacked = unacked.saturating_add(len);
                    if unacked >= WINDOW_UPDATE_THRESHOLD_BYTES {
                        let inc = u32::try_from(unacked).unwrap_or(u32::MAX);
                        unacked = 0;
                        let _ = outbound_tx_write.send(OutboundEvent::Window {
                            stream_id,
                            increment: inc,
                        });
                    }
                }
                StreamCommand::End => {
                    let _ = child_stdin.shutdown().await;
                    return;
                }
                StreamCommand::Reset => {
                    return;
                }
            }
        }
    });

    let mut read_error: Option<String> = None;
    let mut buf = vec![0u8; MAX_FRAME_PAYLOAD_BYTES];
    loop {
        match child_stdout.read(&mut buf).await {
            Ok(0) => {
                let _ = outbound_tx.send(OutboundEvent::End { stream_id });
                break;
            }
            Ok(n) => {
                if !count_upload {
                    bytes_counter.fetch_add(n as u64, Ordering::Relaxed);
                }
                if !write_stream_bytes(
                    stream_id,
                    buf.get(..n).unwrap_or(&[]),
                    &outbound_tx,
                    &credit,
                    &credit_notify,
                    &stream_closed,
                    &conn_replay_bytes,
                    &conn_window_notify,
                    &conn_closed,
                )
                .await
                {
                    let _ = child.kill().await;
                    read_error = Some("Stream closed".to_string());
                    break;
                }
            }
            Err(err) => {
                let msg = format!("rsync stdout closed: {err}");
                let _ = outbound_tx.send(OutboundEvent::Reset {
                    stream_id,
                    message: msg.clone(),
                });
                let _ = child.kill().await;
                read_error = Some(msg);
                break;
            }
        }
    }

    let _ = write_task.await;
    let status = child.wait().await.ok();
    let ok = read_error.is_none() && status.is_some_and(|s| s.success());
    let final_error = if ok {
        None
    } else {
        read_error.or_else(|| {
            status
                .and_then(|s| s.code())
                .map(|c| format!("rsync exited with code {c}"))
        })
    };
    append_activity_record(&PipeActivityRecord {
        id: activity_id,
        kind,
        status: if ok { "succeeded" } else { "failed" },
        reason: clean_reason,
        thread_id: clean_thread_id,
        thread_title: clean_thread_title,
        source,
        destination,
        bytes_transferred: Some(bytes_counter.load(Ordering::Relaxed)),
        started_at,
        finished_at: Some(now_iso8601()),
        error: final_error,
        ..Default::default()
    });
}

#[cfg(test)]
mod tests {
    use super::RemoteExecRequest;

    #[test]
    fn remote_exec_request_deserializes_camel_case_thread_metadata() {
        let req: RemoteExecRequest = serde_json::from_str(
            r#"{"jobId":"job-1","command":"echo hi","reason":"Run check","threadId":"thread-xyz","threadTitle":"PR verify","maxTransferBytes":1024}"#,
        )
        .expect("valid remote exec request");
        assert_eq!(req.thread_id.as_deref(), Some("thread-xyz"));
        assert_eq!(req.thread_title.as_deref(), Some("PR verify"));
    }
}
