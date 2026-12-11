use std::collections::{HashMap, VecDeque};
use std::fs::{self, OpenOptions};
use std::io;
use std::os::fd::AsRawFd;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{Notify, mpsc};
use tokio_tungstenite::tungstenite::Message as WsMessage;
use url::Url;

use crate::activity_log::{PipeActivityRecord, append_activity_record, now_iso8601};
use crate::config::{
    ensure_private_dir, pipe_pids_dir, validate_wss_or_loopback, write_private_file_new,
};

const PIPE_PROTOCOL_VERSION: u32 = 1;
const FRAME_HEADER_BYTES: usize = 9;
pub(crate) const MAX_FRAME_PAYLOAD_BYTES: usize = 64 * 1024;
const STREAM_WINDOW_BYTES: usize = 4 * 1024 * 1024;
pub(crate) const WINDOW_UPDATE_THRESHOLD_BYTES: usize = 256 * 1024;
pub(crate) const CONNECTION_WINDOW_BYTES: usize = 4 * 1024 * 1024;
const ACK_THRESHOLD_BYTES: usize = 256 * 1024;
const MAX_STREAMS: usize = 128;
const STREAM_INBOUND_CHANNEL_CAPACITY: usize = 128;

const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(10);
const RELAY_SILENCE_TIMEOUT: Duration = Duration::from_secs(30);
const RECONNECT_TIMEOUT: Duration = Duration::from_secs(60);
const PEER_SILENCE_TIMEOUT: Duration = Duration::from_secs(120);
const PIPE_PAIR_TIMEOUT: Duration = Duration::from_secs(90);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

const FRAME_OPEN: u8 = 0x01;
const FRAME_OPEN_OK: u8 = 0x02;
const FRAME_DATA: u8 = 0x03;
const FRAME_WINDOW: u8 = 0x04;
const FRAME_END: u8 = 0x05;
const FRAME_RST: u8 = 0x06;
const FRAME_ACK: u8 = 0x07;
const FRAME_RESUME: u8 = 0x08;

const RECONNECT_DELAYS_MS: &[u64] = &[100, 250, 500, 1000, 2000];

#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub frame_type: u8,
    pub stream_id: u32,
    pub seq: u32,
    pub payload: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum PipeHostMode {
    #[default]
    Forward,
    Remote,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct OpenRequest {
    v: u32,
    port: u16,
    #[serde(default)]
    service: Option<String>,
    #[serde(default)]
    args: Option<Vec<String>>,
    #[serde(default)]
    reason: Option<String>,
    #[serde(default)]
    thread_id: Option<String>,
    #[serde(default)]
    thread_title: Option<String>,
}

#[derive(Debug, Deserialize)]
struct RelayControlMessage {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    reason: Option<String>,
}

pub fn encode_frame(frame_type: u8, stream_id: u32, seq: u32, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(FRAME_HEADER_BYTES + payload.len());
    out.push(frame_type);
    out.extend_from_slice(&stream_id.to_be_bytes());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn decode_frame(data: &[u8]) -> Option<DecodedFrame> {
    if data.len() < FRAME_HEADER_BYTES {
        return None;
    }
    let frame_type = *data.first()?;
    let stream_id =
        u32::from_be_bytes([*data.get(1)?, *data.get(2)?, *data.get(3)?, *data.get(4)?]);
    let seq = u32::from_be_bytes([*data.get(5)?, *data.get(6)?, *data.get(7)?, *data.get(8)?]);
    let payload = data.get(FRAME_HEADER_BYTES..)?.to_vec();
    Some(DecodedFrame {
        frame_type,
        stream_id,
        seq,
        payload,
    })
}

fn decode_u32(payload: &[u8]) -> Option<u32> {
    if payload.len() < 4 {
        return None;
    }
    Some(u32::from_be_bytes([
        *payload.first()?,
        *payload.get(1)?,
        *payload.get(2)?,
        *payload.get(3)?,
    ]))
}

fn encode_u32(val: u32) -> [u8; 4] {
    val.to_be_bytes()
}

fn decode_reset(payload: &[u8]) -> String {
    let text = String::from_utf8_lossy(payload).into_owned();
    if text.is_empty() {
        "Stream reset by peer".to_string()
    } else {
        text
    }
}

fn encode_reset(message: &str) -> Vec<u8> {
    message.chars().take(512).collect::<String>().into_bytes()
}

fn is_terminal_close(code: u16) -> bool {
    (4400..=4499).contains(&code)
}

/// Wrapping u32 comparison (`a < b` in modular sequence space).
fn seq_lt(a: u32, b: u32) -> bool {
    let diff = b.wrapping_sub(a);
    diff > 0 && diff < (u32::MAX / 2)
}

fn seq_gt(a: u32, b: u32) -> bool {
    seq_lt(b, a)
}

fn seq_le(a: u32, b: u32) -> bool {
    a == b || seq_lt(a, b)
}

fn parse_allowed_port(url: &Url) -> Result<u16, String> {
    let raw = url
        .query_pairs()
        .find_map(|(k, v)| (k == "port").then(|| v.into_owned()))
        .ok_or_else(|| "Pipe URL is missing required `port` parameter".to_string())?;
    let port = raw
        .parse::<u16>()
        .map_err(|_| "Pipe URL contains invalid `port` parameter".to_string())?;
    if port == 0 {
        return Err("Pipe URL `port` must be between 1 and 65535".to_string());
    }
    Ok(port)
}

fn close_fds_from_3() {
    #[cfg(target_os = "linux")]
    let fd_dir = "/proc/self/fd";
    #[cfg(target_os = "macos")]
    let fd_dir = "/dev/fd";

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    if let Ok(entries) = fs::read_dir(fd_dir) {
        let mut to_close: Vec<libc::c_int> = Vec::new();
        for entry in entries.flatten() {
            if let Some(name) = entry.file_name().to_str()
                && let Ok(fd) = name.parse::<libc::c_int>()
                && fd >= 3
            {
                to_close.push(fd);
            }
        }
        for fd in to_close {
            // SAFETY: closing inherited file descriptors after fork.
            unsafe {
                libc::close(fd);
            }
        }
        return;
    }

    // Fallback when /proc/self/fd or /dev/fd is unavailable.
    for fd in 3..=1024 {
        // SAFETY: closing inherited file descriptors after fork.
        unsafe {
            libc::close(fd);
        }
    }
}

struct PipePidGuard {
    path: Option<PathBuf>,
}

impl PipePidGuard {
    fn register() -> Self {
        let Ok(dir) = pipe_pids_dir() else {
            return Self { path: None };
        };
        if ensure_private_dir(&dir).is_err() {
            return Self { path: None };
        }
        let pid = std::process::id();
        let path = dir.join(format!("{pid}.pid"));
        let _ = fs::remove_file(&path);
        if write_private_file_new(&path, format!("{pid}\n").as_bytes()).is_ok() {
            Self { path: Some(path) }
        } else {
            Self { path: None }
        }
    }
}

impl Drop for PipePidGuard {
    fn drop(&mut self) {
        if let Some(ref path) = self.path {
            let _ = fs::remove_file(path);
        }
    }
}

/// Terminate all tracked `okou-gateway pipe-host` processes belonging to this user
/// (called when server access is revoked or the gateway daemon shuts down).
pub fn terminate_active_pipe_hosts(pids_dir: &Path) {
    let Ok(entries) = fs::read_dir(pids_dir) else {
        return;
    };
    let self_pid = std::process::id();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("pid") {
            continue;
        }
        if let Ok(raw) = fs::read_to_string(&path)
            && let Ok(pid) = raw.trim().parse::<u32>()
            && pid > 0
            && pid != self_pid
        {
            // SAFETY: signaling a pipe-host process owned by the same user.
            unsafe {
                libc::kill(pid as libc::pid_t, libc::SIGTERM);
            }
        }
        let _ = fs::remove_file(&path);
    }
}

/// Detach the current process into its own session (`setsid`), redirect stdio to
/// `log_path` (or `/dev/null`), and close inherited extra file descriptors so a
/// parent Desktop Shell session never keeps its metadata pipe open.
///
/// Must be called **before** starting the Tokio runtime!
pub fn daemonize_before_runtime(log_path: Option<&Path>) -> io::Result<bool> {
    if let Some(path) = log_path
        && let Some(parent) = path.parent()
    {
        ensure_private_dir(parent)?;
    }

    // SAFETY: called single-threaded before Tokio runtime initialization.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err(io::Error::last_os_error());
    }
    if pid > 0 {
        // Parent returns `true` so caller exits immediately with status 0.
        return Ok(true);
    }

    // SAFETY: child establishes a new session independent of the shell PTY.
    if unsafe { libc::setsid() } < 0 {
        return Err(io::Error::last_os_error());
    }

    let devnull = OpenOptions::new()
        .read(true)
        .write(true)
        .open("/dev/null")?;
    let log_file = match log_path {
        Some(path) => OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o600)
            .open(path)?,
        None => devnull.try_clone()?,
    };

    let devnull_fd = devnull.as_raw_fd();
    let log_fd = log_file.as_raw_fd();
    // SAFETY: redirecting stdin/stdout/stderr and closing inherited fds.
    unsafe {
        libc::dup2(devnull_fd, 0);
        libc::dup2(log_fd, 1);
        libc::dup2(log_fd, 2);
    }
    drop(devnull);
    drop(log_file);
    close_fds_from_3();

    Ok(false)
}

pub(crate) enum StreamCommand {
    Data(Vec<u8>),
    End,
    Reset,
}

pub(crate) enum OutboundEvent {
    Accept { stream_id: u32 },
    Data { stream_id: u32, payload: Vec<u8> },
    Window { stream_id: u32, increment: u32 },
    End { stream_id: u32 },
    Reset { stream_id: u32, message: String },
}

struct StreamSlot {
    to_local_tx: mpsc::Sender<StreamCommand>,
    inbound_buffered: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    credit: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    credit_notify: std::sync::Arc<Notify>,
    closed: std::sync::Arc<std::sync::atomic::AtomicBool>,
}

impl StreamSlot {
    fn add_credit(&self, increment: usize) {
        self.credit
            .fetch_add(increment, std::sync::atomic::Ordering::AcqRel);
        self.credit_notify.notify_waiters();
    }

    fn close_with_reset(&self) {
        self.closed
            .store(true, std::sync::atomic::Ordering::Release);
        self.credit_notify.notify_waiters();
        let _ = self.to_local_tx.try_send(StreamCommand::Reset);
    }
}

struct ReplayEntry {
    seq: u32,
    frame: Vec<u8>,
}

struct ForwardActivity {
    id: String,
    started_at: String,
    reason: Option<String>,
    thread_id: Option<String>,
    thread_title: Option<String>,
}

/// Connect to the pipe relay as `role=host` and serve loopback TCP streams for
/// the single port authorized by the signed pipe URL until the pipe closes.
pub async fn run_pipe_host(pipe_url: &str) -> Result<String, String> {
    run_pipe_host_with_mode(pipe_url, PipeHostMode::Forward).await
}

/// Connect to the pipe relay as `role=host` in either port-forward or remote-service mode.
pub async fn run_pipe_host_with_mode(pipe_url: &str, mode: PipeHostMode) -> Result<String, String> {
    let mut target = validate_wss_or_loopback(pipe_url)?;
    let allowed_port = parse_allowed_port(&target)?;
    let has_role = target.query_pairs().any(|(k, _)| k == "role");
    if !has_role {
        let mut pairs = target.query_pairs_mut();
        pairs.append_pair("role", "host");
    }
    let dial_url = target.to_string();
    let _pid_guard = PipePidGuard::register();

    let (outbound_tx, mut outbound_rx) = mpsc::unbounded_channel::<OutboundEvent>();
    let conn_window_notify = std::sync::Arc::new(Notify::new());
    let conn_replay_bytes = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let conn_closed = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));

    let mut next_seq: u32 = 0;
    let mut acknowledged: u32 = 0;
    let mut received: u32 = 0;
    let mut unacked_bytes: usize = 0;
    let mut replay: VecDeque<ReplayEntry> = VecDeque::new();
    let mut streams: HashMap<u32, StreamSlot> = HashMap::new();

    let mut paired = false;
    let mut forward_activity = None;
    let mut live = false;
    let pair_deadline = Instant::now() + PIPE_PAIR_TIMEOUT;
    let mut last_peer_heard = Instant::now();
    let mut down_since: Option<Instant> = None;
    let mut reconnect_attempts: usize = 0;

    let mut ws = dial_relay(&dial_url, CONNECT_TIMEOUT).await?;
    let mut last_relay_heard = Instant::now();
    let _ = ws.send(WsMessage::Text("ping".into())).await;

    let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
    heartbeat.tick().await; // consume immediate tick

    let close_reason: String = loop {
        if !paired && Instant::now() >= pair_deadline {
            let _ = ws
                .send(WsMessage::Text(
                    serde_json::json!({
                        "type": "close",
                        "reason": "The other end of the pipe did not connect within 90 s",
                    })
                    .to_string()
                    .into(),
                ))
                .await;
            break "The other end of the pipe did not connect within 90 s".to_string();
        }

        tokio::select! {
            _ = heartbeat.tick() => {
                if paired && last_peer_heard.elapsed() > PEER_SILENCE_TIMEOUT {
                    let reason = "The other end of the pipe stopped responding";
                    let _ = ws.send(WsMessage::Text(
                        serde_json::json!({ "type": "close", "reason": reason }).to_string().into()
                    )).await;
                    break reason.to_string();
                }
                if last_relay_heard.elapsed() > RELAY_SILENCE_TIMEOUT {
                    tracing::warn!("Pipe relay silent; reconnecting");
                    live = false;
                    let _ = ws.close(None).await;
                    match reconnect_relay(&dial_url, &mut down_since, &mut reconnect_attempts).await {
                        Ok(new_ws) => {
                            ws = new_ws;
                            last_relay_heard = Instant::now();
                            let _ = ws.send(WsMessage::Text("ping".into())).await;
                        }
                        Err(reason) => break reason,
                    }
                    continue;
                }
                if ws.send(WsMessage::Text("ping".into())).await.is_err() {
                    live = false;
                    match reconnect_relay(&dial_url, &mut down_since, &mut reconnect_attempts).await {
                        Ok(new_ws) => {
                            ws = new_ws;
                            last_relay_heard = Instant::now();
                            let _ = ws.send(WsMessage::Text("ping".into())).await;
                        }
                        Err(reason) => break reason,
                    }
                    continue;
                }
                if live {
                    unacked_bytes = 0;
                    let ack = encode_frame(FRAME_ACK, 0, 0, &encode_u32(received));
                    let _ = ws.send(WsMessage::Binary(ack.into())).await;
                }
            }

            Some(event) = outbound_rx.recv() => {
                let frame = match event {
                    OutboundEvent::Accept { stream_id } => {
                        encode_frame(FRAME_OPEN_OK, stream_id, next_seq, &[])
                    }
                    OutboundEvent::Data { stream_id, payload } => {
                        encode_frame(FRAME_DATA, stream_id, next_seq, &payload)
                    }
                    OutboundEvent::Window { stream_id, increment } => {
                        encode_frame(FRAME_WINDOW, stream_id, next_seq, &encode_u32(increment))
                    }
                    OutboundEvent::End { stream_id } => {
                        encode_frame(FRAME_END, stream_id, next_seq, &[])
                    }
                    OutboundEvent::Reset { stream_id, message } => {
                        streams.remove(&stream_id);
                        encode_frame(FRAME_RST, stream_id, next_seq, &encode_reset(&message))
                    }
                };
                let seq = next_seq;
                next_seq = next_seq.wrapping_add(1);
                conn_replay_bytes.fetch_add(frame.len(), std::sync::atomic::Ordering::AcqRel);
                replay.push_back(ReplayEntry {
                    seq,
                    frame: frame.clone(),
                });
                if live {
                    let _ = ws.send(WsMessage::Binary(frame.into())).await;
                }
            }

            incoming = ws.next() => {
                match incoming {
                    Some(Ok(WsMessage::Text(text))) => {
                        last_relay_heard = Instant::now();
                        if let Some(down) = down_since.take() {
                            tracing::info!(
                                elapsed_ms = down.elapsed().as_millis(),
                                "Pipe relay connection restored"
                            );
                            reconnect_attempts = 0;
                        }
                        let text_str = text.as_str();
                        if text_str == "pong" {
                            continue;
                        }
                        if let Ok(ctrl) = serde_json::from_str::<RelayControlMessage>(text_str) {
                            match ctrl.kind.as_str() {
                                "paired" => {
                                    live = false;
                                    unacked_bytes = 0;
                                    let resume = encode_frame(FRAME_RESUME, 0, 0, &encode_u32(received));
                                    let _ = ws.send(WsMessage::Binary(resume.into())).await;
                                    if !paired {
                                        paired = true;
                                        last_peer_heard = Instant::now();
                                        if mode == PipeHostMode::Forward {
                                            let id = uuid::Uuid::new_v4().to_string();
                                            let started_at = now_iso8601();
                                            append_activity_record(&PipeActivityRecord {
                                                id: id.clone(),
                                                kind: "pipe",
                                                status: "running",
                                                host: Some("localhost".to_string()),
                                                port: Some(allowed_port),
                                                started_at: started_at.clone(),
                                                ..Default::default()
                                            });
                                            forward_activity = Some(ForwardActivity {
                                                id,
                                                started_at,
                                                reason: None,
                                                thread_id: None,
                                                thread_title: None,
                                            });
                                        }
                                    }
                                }
                                "closed" => {
                                    break ctrl.reason.unwrap_or_else(|| "Pipe closed".to_string());
                                }
                                _ => {}
                            }
                        }
                    }
                    Some(Ok(WsMessage::Binary(bytes))) => {
                        last_relay_heard = Instant::now();
                        last_peer_heard = Instant::now();
                        if let Some(down) = down_since.take() {
                            tracing::info!(
                                elapsed_ms = down.elapsed().as_millis(),
                                "Pipe relay connection restored"
                            );
                            reconnect_attempts = 0;
                        }
                        let Some(frame) = decode_frame(&bytes) else {
                            let reason = "Malformed pipe frame";
                            let _ = ws.send(WsMessage::Text(
                                serde_json::json!({ "type": "close", "reason": reason }).to_string().into()
                            )).await;
                            break reason.to_string();
                        };
                        if frame.frame_type == FRAME_ACK {
                            match acknowledge_frames(
                                decode_u32(&frame.payload),
                                next_seq,
                                &mut acknowledged,
                                &mut replay,
                                &conn_replay_bytes,
                                &conn_window_notify,
                            ) {
                                Ok(()) => continue,
                                Err(reason) => {
                                    let _ = ws.send(WsMessage::Text(
                                        serde_json::json!({ "type": "close", "reason": reason }).to_string().into()
                                    )).await;
                                    break reason;
                                }
                            }
                        }
                        if frame.frame_type == FRAME_RESUME {
                            let Some(count) = decode_u32(&frame.payload) else {
                                break "Pipe peer lost data it had acknowledged".to_string();
                            };
                            if seq_lt(count, acknowledged) {
                                let reason = "Pipe peer lost data it had acknowledged";
                                let _ = ws.send(WsMessage::Text(
                                    serde_json::json!({ "type": "close", "reason": reason }).to_string().into()
                                )).await;
                                break reason.to_string();
                            }
                            if let Err(reason) = acknowledge_frames(
                                Some(count),
                                next_seq,
                                &mut acknowledged,
                                &mut replay,
                                &conn_replay_bytes,
                                &conn_window_notify,
                            ) {
                                break reason;
                            }
                            for entry in &replay {
                                let _ = ws.send(WsMessage::Binary(entry.frame.clone().into())).await;
                            }
                            live = true;
                            continue;
                        }
                        if frame.seq != received {
                            continue;
                        }
                        received = received.wrapping_add(1);
                        unacked_bytes = unacked_bytes.saturating_add(bytes.len());
                        if unacked_bytes >= ACK_THRESHOLD_BYTES {
                            unacked_bytes = 0;
                            let ack = encode_frame(FRAME_ACK, 0, 0, &encode_u32(received));
                            let _ = ws.send(WsMessage::Binary(ack.into())).await;
                        }

                        match frame.frame_type {
                            FRAME_OPEN => {
                                // Client always opens odd stream IDs.
                                if frame.stream_id % 2 != 1 || streams.contains_key(&frame.stream_id) {
                                    break "Pipe peer opened an invalid stream".to_string();
                                }
                                if streams.len() >= MAX_STREAMS {
                                    let _ = outbound_tx.send(OutboundEvent::Reset {
                                        stream_id: frame.stream_id,
                                        message: format!("At most {MAX_STREAMS} pipe streams can be open"),
                                    });
                                    continue;
                                }
                                let request = serde_json::from_slice::<OpenRequest>(&frame.payload).ok();
                                match (mode, request) {
                                    (PipeHostMode::Remote, Some(req)) if req.v == PIPE_PROTOCOL_VERSION => {
                                        let service = req.service.as_deref();
                                        if matches!(service, Some("exec") | Some("rsync")) {
                                            let (to_local_tx, to_local_rx) =
                                                mpsc::channel(STREAM_INBOUND_CHANNEL_CAPACITY);
                                            let inbound_buffered =
                                                std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
                                            let credit = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(STREAM_WINDOW_BYTES));
                                            let credit_notify = std::sync::Arc::new(Notify::new());
                                            let closed = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
                                            streams.insert(
                                                frame.stream_id,
                                                StreamSlot {
                                                    to_local_tx,
                                                    inbound_buffered: inbound_buffered.clone(),
                                                    credit: credit.clone(),
                                                    credit_notify: credit_notify.clone(),
                                                    closed: closed.clone(),
                                                },
                                            );
                                            if service == Some("exec") {
                                                tokio::spawn(crate::remote_exec::serve_exec_stream(
                                                    frame.stream_id,
                                                    to_local_rx,
                                                    inbound_buffered,
                                                    outbound_tx.clone(),
                                                    credit,
                                                    credit_notify,
                                                    closed,
                                                    conn_replay_bytes.clone(),
                                                    conn_window_notify.clone(),
                                                    conn_closed.clone(),
                                                ));
                                            } else {
                                                tokio::spawn(crate::remote_exec::serve_rsync_stream(
                                                    frame.stream_id,
                                                    req.args.unwrap_or_default(),
                                                    req.reason,
                                                    req.thread_id,
                                                    req.thread_title,
                                                    to_local_rx,
                                                    inbound_buffered,
                                                    outbound_tx.clone(),
                                                    credit,
                                                    credit_notify,
                                                    closed,
                                                    conn_replay_bytes.clone(),
                                                    conn_window_notify.clone(),
                                                    conn_closed.clone(),
                                                ));
                                            }
                                        } else {
                                            let _ = outbound_tx.send(OutboundEvent::Reset {
                                                stream_id: frame.stream_id,
                                                message: "Unsupported remote service request".to_string(),
                                            });
                                        }
                                    }
                                    (PipeHostMode::Forward, Some(req))
                                        if req.v == PIPE_PROTOCOL_VERSION
                                            && req.service.is_none()
                                            && req.port == allowed_port =>
                                    {
                                        if let Some(activity) = forward_activity.as_mut() {
                                            let next_reason = req
                                                .reason
                                                .as_deref()
                                                .map(str::trim)
                                                .filter(|s| !s.is_empty());
                                            let next_thread_id = req
                                                .thread_id
                                                .as_deref()
                                                .map(str::trim)
                                                .filter(|s| !s.is_empty());
                                            let next_thread_title = req
                                                .thread_title
                                                .as_deref()
                                                .map(str::trim)
                                                .filter(|s| !s.is_empty());
                                            let mut updated = false;
                                            if activity.reason.is_none()
                                                && let Some(reason) = next_reason
                                            {
                                                activity.reason = Some(reason.to_string());
                                                updated = true;
                                            }
                                            if activity.thread_id.is_none()
                                                && let Some(tid) = next_thread_id
                                            {
                                                activity.thread_id = Some(tid.to_string());
                                                updated = true;
                                            }
                                            if activity.thread_title.is_none()
                                                && let Some(title) = next_thread_title
                                            {
                                                activity.thread_title = Some(title.to_string());
                                                updated = true;
                                            }
                                            if updated {
                                                append_activity_record(&PipeActivityRecord {
                                                    id: activity.id.clone(),
                                                    kind: "pipe",
                                                    status: "running",
                                                    reason: activity.reason.clone(),
                                                    thread_id: activity.thread_id.clone(),
                                                    thread_title: activity.thread_title.clone(),
                                                    host: Some("localhost".to_string()),
                                                    port: Some(allowed_port),
                                                    started_at: activity.started_at.clone(),
                                                    ..Default::default()
                                                });
                                            }
                                        }
                                        let (to_local_tx, to_local_rx) =
                                            mpsc::channel(STREAM_INBOUND_CHANNEL_CAPACITY);
                                        let inbound_buffered =
                                            std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
                                        let credit = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(STREAM_WINDOW_BYTES));
                                        let credit_notify = std::sync::Arc::new(Notify::new());
                                        let closed = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
                                        streams.insert(
                                            frame.stream_id,
                                            StreamSlot {
                                                to_local_tx,
                                                inbound_buffered: inbound_buffered.clone(),
                                                credit: credit.clone(),
                                                credit_notify: credit_notify.clone(),
                                                closed: closed.clone(),
                                            },
                                        );
                                        tokio::spawn(serve_loopback_stream(
                                            frame.stream_id,
                                            req.port,
                                            to_local_rx,
                                            inbound_buffered,
                                            outbound_tx.clone(),
                                            credit,
                                            credit_notify,
                                            closed,
                                            conn_replay_bytes.clone(),
                                            conn_window_notify.clone(),
                                            conn_closed.clone(),
                                        ));
                                    }
                                    (PipeHostMode::Forward, Some(req))
                                        if req.v == PIPE_PROTOCOL_VERSION && req.service.is_some() =>
                                    {
                                        let _ = outbound_tx.send(OutboundEvent::Reset {
                                            stream_id: frame.stream_id,
                                            message: "Remote services require a remote-mode pipe host".to_string(),
                                        });
                                    }
                                    (PipeHostMode::Forward, Some(req)) if req.v == PIPE_PROTOCOL_VERSION => {
                                        let _ = outbound_tx.send(OutboundEvent::Reset {
                                            stream_id: frame.stream_id,
                                            message: "Port not authorized by pipe grant".to_string(),
                                        });
                                    }
                                    _ => {
                                        let _ = outbound_tx.send(OutboundEvent::Reset {
                                            stream_id: frame.stream_id,
                                            message: "Unsupported okou pipe request".to_string(),
                                        });
                                    }
                                }
                            }
                            FRAME_DATA => {
                                let payload_len = frame.payload.len();
                                let overflow = if let Some(slot) = streams.get(&frame.stream_id) {
                                    let new_buffered = slot
                                        .inbound_buffered
                                        .fetch_add(payload_len, std::sync::atomic::Ordering::AcqRel)
                                        .saturating_add(payload_len);
                                    new_buffered > STREAM_WINDOW_BYTES
                                        || slot
                                            .to_local_tx
                                            .try_send(StreamCommand::Data(frame.payload))
                                            .is_err()
                                } else {
                                    false
                                };
                                if overflow {
                                    if let Some(slot) = streams.remove(&frame.stream_id) {
                                        slot.close_with_reset();
                                    }
                                    let _ = outbound_tx.send(OutboundEvent::Reset {
                                        stream_id: frame.stream_id,
                                        message: "Flow control window exceeded".to_string(),
                                    });
                                }
                            }
                            FRAME_WINDOW => {
                                if let Some(inc) = decode_u32(&frame.payload)
                                    && inc > 0
                                    && let Some(slot) = streams.get(&frame.stream_id)
                                {
                                    slot.add_credit(inc as usize);
                                }
                            }
                            FRAME_END => {
                                if let Some(slot) = streams.get(&frame.stream_id) {
                                    let _ = slot.to_local_tx.try_send(StreamCommand::End);
                                }
                            }
                            FRAME_RST => {
                                if let Some(slot) = streams.remove(&frame.stream_id) {
                                    let reason = decode_reset(&frame.payload);
                                    tracing::info!(stream_id = frame.stream_id, %reason, "Pipe stream reset by peer");
                                    slot.close_with_reset();
                                }
                            }
                            _ => {}
                        }
                    }
                    Some(Ok(WsMessage::Ping(payload))) => {
                        last_relay_heard = Instant::now();
                        let _ = ws.send(WsMessage::Pong(payload)).await;
                    }
                    Some(Ok(WsMessage::Pong(_))) => {
                        last_relay_heard = Instant::now();
                    }
                    Some(Ok(WsMessage::Close(frame))) => {
                        live = false;
                        if let Some(cf) = frame
                            && is_terminal_close(cf.code.into())
                        {
                            let reason = if cf.reason.is_empty() {
                                "Pipe closed".to_string()
                            } else {
                                cf.reason.to_string()
                            };
                            break reason;
                        }
                        match reconnect_relay(&dial_url, &mut down_since, &mut reconnect_attempts).await {
                            Ok(new_ws) => {
                                ws = new_ws;
                                last_relay_heard = Instant::now();
                                let _ = ws.send(WsMessage::Text("ping".into())).await;
                            }
                            Err(reason) => break reason,
                        }
                    }
                    Some(Ok(WsMessage::Frame(_))) => {}
                    Some(Err(_)) | None => {
                        live = false;
                        match reconnect_relay(&dial_url, &mut down_since, &mut reconnect_attempts).await {
                            Ok(new_ws) => {
                                ws = new_ws;
                                last_relay_heard = Instant::now();
                                let _ = ws.send(WsMessage::Text("ping".into())).await;
                            }
                            Err(reason) => break reason,
                        }
                    }
                }
            }
        }
    };

    conn_closed.store(true, std::sync::atomic::Ordering::Release);
    conn_window_notify.notify_waiters();
    for (_, slot) in streams {
        slot.close_with_reset();
    }
    if let Some(activity) = forward_activity {
        append_activity_record(&PipeActivityRecord {
            id: activity.id,
            kind: "pipe",
            status: "succeeded",
            reason: activity.reason,
            thread_id: activity.thread_id,
            thread_title: activity.thread_title,
            host: Some("localhost".to_string()),
            port: Some(allowed_port),
            started_at: activity.started_at,
            finished_at: Some(now_iso8601()),
            ..Default::default()
        });
    }
    Ok(close_reason)
}

fn acknowledge_frames(
    count: Option<u32>,
    next_seq: u32,
    acknowledged: &mut u32,
    replay: &mut VecDeque<ReplayEntry>,
    conn_replay_bytes: &std::sync::atomic::AtomicUsize,
    conn_window_notify: &Notify,
) -> Result<(), String> {
    let Some(count) = count else {
        return Err("Pipe peer acknowledged frames that were never sent".to_string());
    };
    if seq_gt(count, next_seq) {
        return Err("Pipe peer acknowledged frames that were never sent".to_string());
    }
    if seq_le(count, *acknowledged) {
        return Ok(());
    }
    *acknowledged = count;
    while let Some(front) = replay.front() {
        if !seq_lt(front.seq, count) {
            break;
        }
        if let Some(dropped) = replay.pop_front() {
            conn_replay_bytes.fetch_sub(dropped.frame.len(), std::sync::atomic::Ordering::AcqRel);
        }
    }
    if conn_replay_bytes.load(std::sync::atomic::Ordering::Acquire) < CONNECTION_WINDOW_BYTES {
        conn_window_notify.notify_waiters();
    }
    Ok(())
}

async fn dial_relay(
    url: &str,
    timeout: Duration,
) -> Result<tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<TcpStream>>, String>
{
    let (stream, _) = tokio::time::timeout(timeout, tokio_tungstenite::connect_async(url))
        .await
        .map_err(|_| "Timed out connecting to the pipe relay".to_string())?
        .map_err(|err| format!("Could not connect to the pipe relay: {err}"))?;
    Ok(stream)
}

async fn reconnect_relay(
    url: &str,
    down_since: &mut Option<Instant>,
    attempts: &mut usize,
) -> Result<tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<TcpStream>>, String>
{
    let started = *down_since.get_or_insert_with(Instant::now);
    let deadline = started + RECONNECT_TIMEOUT;
    loop {
        if Instant::now() >= deadline {
            return Err("Lost the pipe relay connection".to_string());
        }
        let delay_idx = (*attempts).min(RECONNECT_DELAYS_MS.len().saturating_sub(1));
        let delay_ms = RECONNECT_DELAYS_MS.get(delay_idx).copied().unwrap_or(2000);
        *attempts = attempts.saturating_add(1);
        tokio::time::sleep(Duration::from_millis(delay_ms)).await;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err("Lost the pipe relay connection".to_string());
        }
        if let Ok(ws) = dial_relay(url, CONNECT_TIMEOUT.min(remaining)).await {
            return Ok(ws);
        }
    }
}

/// Strictly connect to loopback (`127.0.0.1` then `::1`) so device-mode pipes
/// never become a LAN pivot.
async fn connect_loopback(port: u16) -> io::Result<TcpStream> {
    let mut last_err = None;
    for host in ["127.0.0.1", "::1"] {
        match TcpStream::connect((host, port)).await {
            Ok(stream) => return Ok(stream),
            Err(err) => last_err = Some(err),
        }
    }
    Err(last_err.unwrap_or_else(|| {
        io::Error::new(
            io::ErrorKind::ConnectionRefused,
            format!("Could not connect to localhost:{port}"),
        )
    }))
}

#[allow(clippy::too_many_arguments)]
async fn serve_loopback_stream(
    stream_id: u32,
    port: u16,
    mut to_local_rx: mpsc::Receiver<StreamCommand>,
    inbound_buffered: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    outbound_tx: mpsc::UnboundedSender<OutboundEvent>,
    credit: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    credit_notify: std::sync::Arc<Notify>,
    stream_closed: std::sync::Arc<std::sync::atomic::AtomicBool>,
    conn_replay_bytes: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    conn_window_notify: std::sync::Arc<Notify>,
    conn_closed: std::sync::Arc<std::sync::atomic::AtomicBool>,
) {
    let socket = match connect_loopback(port).await {
        Ok(socket) => socket,
        Err(err) => {
            let _ = outbound_tx.send(OutboundEvent::Reset {
                stream_id,
                message: format!("Could not connect to localhost:{port}: {err}"),
            });
            return;
        }
    };
    if stream_closed.load(std::sync::atomic::Ordering::Acquire) {
        return;
    }

    let _ = outbound_tx.send(OutboundEvent::Accept { stream_id });
    let (mut reader, mut writer) = socket.into_split();

    let outbound_tx_write = outbound_tx.clone();
    let stream_closed_write = stream_closed.clone();
    let write_task = tokio::spawn(async move {
        let mut unacked: usize = 0;
        while let Some(cmd) = to_local_rx.recv().await {
            match cmd {
                StreamCommand::Data(chunk) => {
                    let len = chunk.len();
                    if let Err(err) = writer.write_all(&chunk).await {
                        inbound_buffered.fetch_sub(len, std::sync::atomic::Ordering::AcqRel);
                        let _ = outbound_tx_write.send(OutboundEvent::Reset {
                            stream_id,
                            message: format!("localhost:{port} failed: {err}"),
                        });
                        stream_closed_write.store(true, std::sync::atomic::Ordering::Release);
                        return;
                    }
                    inbound_buffered.fetch_sub(len, std::sync::atomic::Ordering::AcqRel);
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
                    let _ = writer.shutdown().await;
                    return;
                }
                StreamCommand::Reset => {
                    return;
                }
            }
        }
    });

    let mut buf = vec![0u8; MAX_FRAME_PAYLOAD_BYTES];
    loop {
        match reader.read(&mut buf).await {
            Ok(0) => {
                let _ = outbound_tx.send(OutboundEvent::End { stream_id });
                break;
            }
            Ok(n) => {
                let mut offset = 0usize;
                while offset < n {
                    if stream_closed.load(std::sync::atomic::Ordering::Acquire)
                        || conn_closed.load(std::sync::atomic::Ordering::Acquire)
                    {
                        break;
                    }
                    let available = credit.load(std::sync::atomic::Ordering::Acquire);
                    if available == 0 {
                        credit_notify.notified().await;
                        continue;
                    }
                    if conn_replay_bytes.load(std::sync::atomic::Ordering::Acquire)
                        >= CONNECTION_WINDOW_BYTES
                    {
                        conn_window_notify.notified().await;
                        continue;
                    }
                    let size = MAX_FRAME_PAYLOAD_BYTES.min(available).min(n - offset);
                    credit.fetch_sub(size, std::sync::atomic::Ordering::AcqRel);
                    let payload = buf.get(offset..offset + size).unwrap_or(&[]).to_vec();
                    let _ = outbound_tx.send(OutboundEvent::Data { stream_id, payload });
                    offset = offset.saturating_add(size);
                }
            }
            Err(err) => {
                let _ = outbound_tx.send(OutboundEvent::Reset {
                    stream_id,
                    message: format!("localhost:{port} closed: {err}"),
                });
                break;
            }
        }
    }

    let _ = write_task.await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[test]
    fn frame_encode_decode_round_trip() {
        let raw = encode_frame(FRAME_DATA, 7, 42, b"hello pipe");
        let decoded = decode_frame(&raw).unwrap();
        assert_eq!(decoded.frame_type, FRAME_DATA);
        assert_eq!(decoded.stream_id, 7);
        assert_eq!(decoded.seq, 42);
        assert_eq!(decoded.payload, b"hello pipe");
    }

    #[tokio::test]
    async fn forwards_loopback_tcp_stream_over_websocket_relay() {
        // 1. Start a local TCP echo server on loopback.
        let echo_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let echo_port = echo_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            if let Ok((mut stream, _)) = echo_listener.accept().await {
                let mut buf = [0u8; 1024];
                if let Ok(n) = stream.read(&mut buf).await
                    && n > 0
                {
                    let _ = stream.write_all(buf.get(..n).unwrap_or(&[])).await;
                }
                let _ = stream.shutdown().await;
            }
        });

        // 2. Start a minimal mock pipe relay speaking the client side of the binary protocol.
        let relay_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let relay_port = relay_listener.local_addr().unwrap().port();

        let relay_task = tokio::spawn(async move {
            let (tcp, _) = relay_listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();

            // Expect initial ping or pair immediately.
            ws.send(WsMessage::Text(r#"{"type":"paired"}"#.into()))
                .await
                .unwrap();

            // Wait for host RESUME(0), then reply with client RESUME(0) + OPEN(port) + DATA + END.
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                    && frame.frame_type == FRAME_RESUME
                {
                    assert_eq!(decode_u32(&frame.payload), Some(0));
                    break;
                }
            }

            let resume = encode_frame(FRAME_RESUME, 0, 0, &encode_u32(0));
            ws.send(WsMessage::Binary(resume.into())).await.unwrap();

            let open_payload = serde_json::json!({ "v": 1, "port": echo_port })
                .to_string()
                .into_bytes();
            let open = encode_frame(FRAME_OPEN, 1, 0, &open_payload);
            ws.send(WsMessage::Binary(open.into())).await.unwrap();

            let data = encode_frame(FRAME_DATA, 1, 1, b"ping-over-pipe");
            ws.send(WsMessage::Binary(data.into())).await.unwrap();

            let end = encode_frame(FRAME_END, 1, 2, &[]);
            ws.send(WsMessage::Binary(end.into())).await.unwrap();

            let mut received_data = Vec::new();
            let mut saw_open_ok = false;
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                {
                    match frame.frame_type {
                        FRAME_OPEN_OK if frame.stream_id == 1 => saw_open_ok = true,
                        FRAME_DATA if frame.stream_id == 1 => {
                            received_data.extend_from_slice(&frame.payload);
                        }
                        FRAME_END if frame.stream_id == 1 => break,
                        _ => {}
                    }
                }
            }

            ws.send(WsMessage::Text(
                r#"{"type":"closed","reason":"test done"}"#.into(),
            ))
            .await
            .unwrap();
            (saw_open_ok, received_data)
        });

        let url = format!(
            "ws://127.0.0.1:{relay_port}/v1/pipes/test-pipe?role=host&port={echo_port}&exp=9999999999&sig=abc"
        );
        let close_reason = run_pipe_host(&url).await.unwrap();
        assert_eq!(close_reason, "test done");

        let (saw_open_ok, echoed) = relay_task.await.unwrap();
        assert!(saw_open_ok);
        assert_eq!(echoed, b"ping-over-pipe");
    }

    #[tokio::test]
    async fn rejects_unauthorized_port_and_plaintext_remote_ws() {
        let insecure_remote = format!(
            "{}://pipe.example.com/v1/pipes/x?port=3000&exp=9999999999&sig=a",
            "ws"
        );
        let err = run_pipe_host(&insecure_remote).await.unwrap_err();
        assert!(err.contains("wss://"), "unexpected error: {err}");

        let relay_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let relay_port = relay_listener.local_addr().unwrap().port();
        let relay_task = tokio::spawn(async move {
            let (tcp, _) = relay_listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();
            ws.send(WsMessage::Text(r#"{"type":"paired"}"#.into()))
                .await
                .unwrap();
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                    && frame.frame_type == FRAME_RESUME
                {
                    break;
                }
            }
            ws.send(WsMessage::Binary(
                encode_frame(FRAME_RESUME, 0, 0, &encode_u32(0)).into(),
            ))
            .await
            .unwrap();
            // Request a different port (9999) than the granted port (3000).
            let open_payload = serde_json::json!({ "v": 1, "port": 9999 })
                .to_string()
                .into_bytes();
            ws.send(WsMessage::Binary(
                encode_frame(FRAME_OPEN, 1, 0, &open_payload).into(),
            ))
            .await
            .unwrap();
            let mut rst_msg = None;
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                    && frame.frame_type == FRAME_RST
                    && frame.stream_id == 1
                {
                    rst_msg = Some(decode_reset(&frame.payload));
                    break;
                }
            }
            ws.send(WsMessage::Text(
                r#"{"type":"closed","reason":"done"}"#.into(),
            ))
            .await
            .unwrap();
            rst_msg
        });

        let url = format!(
            "ws://127.0.0.1:{relay_port}/v1/pipes/test-pipe?role=host&port=3000&exp=9999999999&sig=abc"
        );
        let _ = run_pipe_host(&url).await.unwrap();
        let rst = relay_task.await.unwrap();
        assert_eq!(rst.as_deref(), Some("Port not authorized by pipe grant"));
    }

    #[tokio::test]
    async fn remote_mode_exec_streams_and_enforces_transfer_truncation() {
        let relay_listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let relay_port = relay_listener.local_addr().unwrap().port();
        let relay_task = tokio::spawn(async move {
            let (tcp, _) = relay_listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_async(tcp).await.unwrap();
            ws.send(WsMessage::Text(r#"{"type":"paired"}"#.into()))
                .await
                .unwrap();
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                    && frame.frame_type == FRAME_RESUME
                {
                    break;
                }
            }
            ws.send(WsMessage::Binary(
                encode_frame(FRAME_RESUME, 0, 0, &encode_u32(0)).into(),
            ))
            .await
            .unwrap();

            let open_payload = serde_json::json!({ "v": 1, "port": 1, "service": "exec" })
                .to_string()
                .into_bytes();
            ws.send(WsMessage::Binary(
                encode_frame(FRAME_OPEN, 1, 0, &open_payload).into(),
            ))
            .await
            .unwrap();

            let req = format!(
                "{}\n",
                serde_json::json!({
                    "jobId": "rust-test-job-1",
                    "command": "printf '0123456789abcdef0123456789abcdef'",
                    "maxTransferBytes": 16
                })
            );
            ws.send(WsMessage::Binary(
                encode_frame(FRAME_DATA, 1, 1, req.as_bytes()).into(),
            ))
            .await
            .unwrap();
            ws.send(WsMessage::Binary(encode_frame(FRAME_END, 1, 2, &[]).into()))
                .await
                .unwrap();

            let mut received_bytes = Vec::new();
            while let Some(Ok(msg)) = ws.next().await {
                if let WsMessage::Binary(bin) = msg
                    && let Some(frame) = decode_frame(&bin)
                {
                    match frame.frame_type {
                        FRAME_DATA if frame.stream_id == 1 => {
                            received_bytes.extend_from_slice(&frame.payload);
                        }
                        FRAME_END if frame.stream_id == 1 => break,
                        _ => {}
                    }
                }
            }
            ws.send(WsMessage::Text(
                r#"{"type":"closed","reason":"remote test done"}"#.into(),
            ))
            .await
            .unwrap();
            received_bytes
        });

        let url = format!(
            "ws://127.0.0.1:{relay_port}/v1/pipes/test-remote?role=host&port=1&exp=9999999999&sig=abc"
        );
        let reason = run_pipe_host_with_mode(&url, PipeHostMode::Remote)
            .await
            .unwrap();
        assert_eq!(reason, "remote test done");

        let raw = relay_task.await.unwrap();
        let mut offset = 0usize;
        let mut stdout = Vec::new();
        let mut saw_started = false;
        let mut saw_truncated = false;
        let mut remote_stdout_path: Option<String> = None;
        let mut exit_code: Option<i64> = None;
        while let Some(header) = raw.get(offset..offset + 5) {
            let tag = header.first().copied().unwrap_or(0);
            let len = u32::from_be_bytes([
                header.get(1).copied().unwrap_or(0),
                header.get(2).copied().unwrap_or(0),
                header.get(3).copied().unwrap_or(0),
                header.get(4).copied().unwrap_or(0),
            ]) as usize;
            let Some(payload) = raw.get(offset + 5..offset + 5 + len) else {
                break;
            };
            offset += 5 + len;
            match tag {
                0x01 => saw_started = true,
                0x02 => stdout.extend_from_slice(payload),
                0x04 => {
                    saw_truncated = true;
                    let v: serde_json::Value = serde_json::from_slice(payload).unwrap();
                    remote_stdout_path = v
                        .get("remotePath")
                        .and_then(|val| val.as_str())
                        .map(ToOwned::to_owned);
                }
                0x05 => {
                    let v: serde_json::Value = serde_json::from_slice(payload).unwrap();
                    exit_code = v.get("exitCode").and_then(|val| val.as_i64());
                }
                _ => {}
            }
        }
        assert!(saw_started);
        assert!(saw_truncated);
        assert_eq!(stdout, b"0123456789abcdef");
        assert_eq!(exit_code, Some(0));
        let path = remote_stdout_path.expect("remoteStdoutPath must be set");
        let full = fs::read_to_string(&path).unwrap();
        assert_eq!(full, "0123456789abcdef0123456789abcdef");
        if let Some(parent) = Path::new(&path).parent() {
            let _ = fs::remove_dir_all(parent);
        }
    }

    #[test]
    fn open_request_deserializes_camel_case_thread_metadata() {
        let req: OpenRequest = serde_json::from_str(
            r#"{"v":1,"port":3000,"service":"rsync","reason":"Sync","threadId":"thread-abc","threadTitle":"Build logs"}"#,
        )
        .expect("valid open request");
        assert_eq!(req.reason.as_deref(), Some("Sync"));
        assert_eq!(req.thread_id.as_deref(), Some("thread-abc"));
        assert_eq!(req.thread_title.as_deref(), Some("Build logs"));
    }
}
// Temporary comment for the gateway-only CI verification.
