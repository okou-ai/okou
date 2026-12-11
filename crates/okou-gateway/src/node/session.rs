//! L3/L4 tunnel session: handshake, tickets, multiplexing, flow control,
//! GOAWAY, and target dispatch. Link-agnostic: loopback and relay links both
//! hand the session encoded frames over channels.

use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{Notify, mpsc};
use tokio_util::sync::CancellationToken;

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::NodeContext;
use crate::node::frame::{
    self, ClientInfo, Control, Frame, GoawayPayload, Limits, OpenPayload, decode_u32, encode_u32,
    rst_frame,
};
use crate::node::services::{self, Via};
use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_TCP, TicketClaims, now_unix};

pub const PROTOCOL_VERSION: u32 = 1;
pub const MAX_STREAMS: usize = 128;
pub const STREAM_WINDOW_BYTES: usize = 4 * 1024 * 1024;
pub const CONNECTION_WINDOW_BYTES: usize = 4 * 1024 * 1024;
pub const WINDOW_UPDATE_THRESHOLD_BYTES: usize = 256 * 1024;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const TARGET_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const GOAWAY_DRAIN_TIMEOUT: Duration = Duration::from_secs(30);
const OUTBOUND_CAPACITY: usize = 32;
const SERVICE_PIPE_BYTES: usize = 64 * 1024;
const SERVICE_CANCEL_GRACE: Duration = Duration::from_secs(5);

/// The link a session runs on. Loopback-only tickets are refused on relays.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LinkKind {
    Loopback,
    Relay,
}

const LOOPBACK_ONLY_MESSAGE: &str = "Ticket is valid only on a loopback connection";

/// Encoded frames flowing between a session and its link.
pub struct LinkIo {
    pub tx: mpsc::Sender<Vec<u8>>,
    pub rx: mpsc::UnboundedReceiver<Vec<u8>>,
}

struct Credit {
    available: AtomicUsize,
    notify: Notify,
}

impl Credit {
    fn new(initial: usize) -> Arc<Self> {
        Arc::new(Self {
            available: AtomicUsize::new(initial),
            notify: Notify::new(),
        })
    }

    fn add(&self, amount: usize) {
        self.available.fetch_add(amount, Ordering::AcqRel);
        self.notify.notify_waiters();
    }

    fn take_up_to(&self, want: usize) -> usize {
        let mut current = self.available.load(Ordering::Acquire);
        loop {
            let take = current.min(want);
            if take == 0 {
                return 0;
            }
            match self.available.compare_exchange(
                current,
                current - take,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => return take,
                Err(actual) => current = actual,
            }
        }
    }

    fn give_back(&self, amount: usize) {
        if amount > 0 {
            self.add(amount);
        }
    }
}

/// Connection-level receive accounting. Received bytes hold the peer's
/// connection window until a stream writes or discards them. Credit is returned
/// in batches shared by every stream, so streams shorter than the batch never
/// strand it; the session loop sends the WINDOW when `flush` fires.
struct ConnRecv {
    pending: AtomicUsize,
    unacked: AtomicUsize,
    flush: Notify,
}

impl ConnRecv {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            pending: AtomicUsize::new(0),
            unacked: AtomicUsize::new(0),
            flush: Notify::new(),
        })
    }

    /// Records buffered bytes; false once the connection window is exceeded.
    fn buffer(&self, len: usize) -> bool {
        self.pending.fetch_add(len, Ordering::AcqRel) + len <= CONNECTION_WINDOW_BYTES
    }

    /// Releases buffered bytes that were written to the target or discarded.
    fn release(&self, len: usize) {
        self.pending.fetch_sub(len, Ordering::AcqRel);
        self.acknowledge(len);
    }

    /// Credits bytes that consumed the peer's window, buffered or not.
    fn acknowledge(&self, len: usize) {
        if len > 0
            && self.unacked.fetch_add(len, Ordering::AcqRel) + len >= WINDOW_UPDATE_THRESHOLD_BYTES
        {
            self.flush.notify_one();
        }
    }

    fn take_unacked(&self) -> u32 {
        u32::try_from(self.unacked.swap(0, Ordering::AcqRel)).unwrap_or(u32::MAX)
    }
}

enum Inbound {
    Data(Vec<u8>),
    End,
}

/// A stream's inbound queue. Whatever is still queued when the stream task
/// lets go of it is released, so an early end never leaks connection credit.
struct InboundQueue {
    rx: mpsc::UnboundedReceiver<Inbound>,
    conn_recv: Arc<ConnRecv>,
}

impl InboundQueue {
    async fn recv(&mut self) -> Option<Inbound> {
        self.rx.recv().await
    }
}

impl Drop for InboundQueue {
    fn drop(&mut self) {
        self.rx.close();
        let mut dropped = 0;
        while let Ok(item) = self.rx.try_recv() {
            if let Inbound::Data(bytes) = item {
                dropped += bytes.len();
            }
        }
        if dropped > 0 {
            self.conn_recv.release(dropped);
        }
    }
}

enum Outbound {
    OpenOk(u32),
    Data(u32, Vec<u8>),
    Window(u32, u32),
    End(u32),
    Rst(u32, &'static str, String),
    Closed(u32),
}

struct StreamSlot {
    inbound: mpsc::UnboundedSender<Inbound>,
    recv_pending: Arc<AtomicUsize>,
    send_credit: Arc<Credit>,
    cancel: CancellationToken,
}

/// One Desktop activity record per forwarded port, like the legacy forward
/// pipe: `running` at the session's first stream to the port, `succeeded`
/// when the session ends.
#[derive(Default)]
struct ForwardActivity(HashMap<u16, PipeActivityRecord>);

impl ForwardActivity {
    fn opened(&mut self, port: u16, labels: ActivityLabels) {
        if self.0.contains_key(&port) {
            return;
        }
        let record = PipeActivityRecord {
            id: uuid::Uuid::new_v4().to_string(),
            kind: "pipe",
            status: "running",
            reason: labels.reason,
            thread_id: labels.thread_id,
            thread_title: labels.thread_title,
            host: Some("localhost".to_string()),
            port: Some(port),
            started_at: now_iso8601(),
            ..Default::default()
        };
        append_activity_record(&record);
        self.0.insert(port, record);
    }
}

impl Drop for ForwardActivity {
    fn drop(&mut self) {
        for (_, mut record) in self.0.drain() {
            record.status = "succeeded";
            record.finished_at = Some(now_iso8601());
            append_activity_record(&record);
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Target {
    Service(&'static str),
    Tcp(u16),
}

fn parse_target(raw: &str) -> Option<Target> {
    match raw {
        "svc:meta" => Some(Target::Service(SCOPE_META)),
        "svc:fs" => Some(Target::Service(SCOPE_FS)),
        "svc:exec" => Some(Target::Service(SCOPE_EXEC)),
        _ => {
            let rest = raw.strip_prefix("tcp://127.0.0.1:")?;
            let port = rest.parse::<u16>().ok().filter(|p| *p > 0)?;
            Some(Target::Tcp(port))
        }
    }
}

fn target_policy(target: Target, claims: &TicketClaims, client: &ClientInfo) -> Result<(), String> {
    let scope = match target {
        Target::Service(scope) => scope,
        Target::Tcp(_) => SCOPE_TCP,
    };
    if !claims.allows(scope) {
        return Err(format!("Ticket scope does not allow {scope}"));
    }
    // `svc:exec` and `tcp` are CLI-only targets.
    let cli_only = matches!(target, Target::Tcp(_) | Target::Service(SCOPE_EXEC));
    if cli_only && client.kind == "web" {
        return Err("Browser clients cannot open this target".to_string());
    }
    Ok(())
}

async fn send_frame(link: &LinkIo, frame: Frame) -> bool {
    link.tx.send(frame.encode()).await.is_ok()
}

async fn fail_handshake(link: &LinkIo, code: &str, message: &str) -> String {
    let _ = send_frame(
        link,
        frame::control_frame(&Control::Error {
            code: code.to_string(),
            message: message.to_string(),
        }),
    )
    .await;
    format!("handshake failed: {code}")
}

/// Runs one tunnel session until the link closes, access is revoked, the node
/// shuts down, or a GOAWAY drain completes. Returns the close reason.
pub async fn run(
    mut link: LinkIo,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
    kind: LinkKind,
) -> String {
    let first = tokio::select! {
        () = cancel.cancelled() => return ctx.cancel_reason().to_string(),
        res = tokio::time::timeout(HANDSHAKE_TIMEOUT, link.rx.recv()) => res,
    };
    let Ok(Some(first)) = first else {
        return "handshake timed out".to_string();
    };
    let hello = frame::decode(&first)
        .ok()
        .filter(|f| f.frame_type == frame::CONTROL)
        .and_then(|f| serde_json::from_slice::<Control>(&f.payload).ok());
    let Some(Control::Hello {
        versions: [min, max],
        ticket,
        client,
    }) = hello
    else {
        return fail_handshake(&link, "protocol_error", "Expected hello").await;
    };
    if !(min..=max).contains(&PROTOCOL_VERSION) {
        return fail_handshake(&link, "unsupported_version", "No common protocol version").await;
    }
    if client.kind != "web" && client.kind != "cli" {
        return fail_handshake(&link, "protocol_error", "Unknown client kind").await;
    }
    let mut claims = match ctx.verify_ticket(&ticket).await {
        Ok(claims) => claims,
        Err(err) => return fail_handshake(&link, err.code(), &err.to_string()).await,
    };
    if claims.loopback_only && kind == LinkKind::Relay {
        return fail_handshake(&link, "ticket_invalid", LOOPBACK_ONLY_MESSAGE).await;
    }
    let Some(node_id) = ctx.node_id() else {
        return fail_handshake(&link, "ticket_invalid", "Node is not registered").await;
    };
    let services: Vec<String> = ctx
        .services()
        .into_iter()
        .filter(|service| claims.allows(service))
        .map(str::to_string)
        .collect();
    let welcome = Control::Welcome {
        version: PROTOCOL_VERSION,
        node_id,
        kind: ctx.kind.as_str().to_string(),
        node_version: ctx.node_version.clone(),
        services,
        limits: Limits {
            max_streams: MAX_STREAMS as u32,
            max_frame_payload: frame::MAX_FRAME_PAYLOAD_BYTES as u32,
            stream_window: STREAM_WINDOW_BYTES as u32,
            connection_window: CONNECTION_WINDOW_BYTES as u32,
        },
        session_id: uuid::Uuid::new_v4().to_string(),
        ticket_exp: claims.exp,
    };
    if !send_frame(&link, frame::control_frame(&welcome)).await {
        return "link closed".to_string();
    }

    let conn_send_credit = Credit::new(CONNECTION_WINDOW_BYTES);
    let conn_recv = ConnRecv::new();
    let (out_tx, mut out_rx) = mpsc::channel::<Outbound>(OUTBOUND_CAPACITY);
    let mut streams: HashMap<u32, StreamSlot> = HashMap::new();
    let mut last_client_stream: u32 = 0;
    let mut goaway_rx = ctx.goaway_receiver();
    let mut draining: Option<tokio::time::Instant> = None;
    let session_cancel = cancel.child_token();
    let mut forwards = ForwardActivity::default();

    let reason = loop {
        if draining.is_some() && streams.is_empty() {
            break "going_away".to_string();
        }
        let drain_deadline = async {
            match draining {
                Some(at) => tokio::time::sleep_until(at).await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            () = cancel.cancelled() => break ctx.cancel_reason().to_string(),
            () = drain_deadline => break "going_away".to_string(),
            () = conn_recv.flush.notified() => {
                let inc = conn_recv.take_unacked();
                if inc > 0 && !send_frame(&link, Frame::new(frame::WINDOW, 0, encode_u32(inc))).await {
                    break "link closed".to_string();
                }
            }
            changed = goaway_rx.changed(), if draining.is_none() => {
                if changed.is_err() {
                    continue;
                }
                let reason = goaway_rx.borrow_and_update().clone();
                if let Some(reason) = reason {
                    let payload = GoawayPayload { last_stream_id: last_client_stream, reason };
                    let frame = Frame::new(frame::GOAWAY, 0, serde_json::to_vec(&payload).unwrap_or_default());
                    if !send_frame(&link, frame).await {
                        break "link closed".to_string();
                    }
                    draining = Some(tokio::time::Instant::now() + GOAWAY_DRAIN_TIMEOUT);
                }
            }
            Some(event) = out_rx.recv() => {
                let frame = match event {
                    Outbound::OpenOk(id) => Frame::new(frame::OPEN_OK, id, Vec::new()),
                    Outbound::Data(id, data) => Frame::new(frame::DATA, id, data),
                    Outbound::Window(id, inc) => Frame::new(frame::WINDOW, id, encode_u32(inc)),
                    Outbound::End(id) => Frame::new(frame::END, id, Vec::new()),
                    Outbound::Rst(id, code, message) => {
                        if let Some(slot) = streams.remove(&id) {
                            slot.cancel.cancel();
                        }
                        rst_frame(id, code, &message)
                    }
                    Outbound::Closed(id) => {
                        streams.remove(&id);
                        continue;
                    }
                };
                if !send_frame(&link, frame).await {
                    break "link closed".to_string();
                }
            }
            incoming = link.rx.recv() => {
                let Some(bytes) = incoming else {
                    break "link closed".to_string();
                };
                let Ok(frame) = frame::decode(&bytes) else {
                    break "protocol_error".to_string();
                };
                match frame.frame_type {
                    frame::OPEN => {
                        let id = frame.stream_id;
                        if id % 2 != 1 || id <= last_client_stream {
                            break "protocol_error".to_string();
                        }
                        last_client_stream = id;
                        let reject = |code: &'static str, message: &str| rst_frame(id, code, message);
                        let rst = if draining.is_some() {
                            Some(reject("going_away", "Session is draining"))
                        } else if streams.len() >= MAX_STREAMS {
                            Some(reject("too_many_streams", "At most 128 streams can be open"))
                        } else if claims.exp <= now_unix() {
                            Some(reject("unauthorized", "Ticket expired; re-authenticate"))
                        } else {
                            match serde_json::from_slice::<OpenPayload>(&frame.payload)
                                .ok()
                                .and_then(|open| parse_target(&open.target).map(|t| (t, open)))
                            {
                                None => Some(reject("refused", "Unknown target")),
                                Some((target, open)) => match target_policy(target, &claims, &client) {
                                    Err(message) => Some(reject("policy_denied", &message)),
                                    Ok(()) => {
                                        if let Some(reason) = open.reason.as_deref() {
                                            tracing::info!(stream_id = id, target = %open.target, %reason, "Tunnel stream opened");
                                        }
                                        if let Target::Tcp(port) = target {
                                            forwards.opened(
                                                port,
                                                ActivityLabels::new(
                                                    open.reason.as_deref(),
                                                    open.thread_id.as_deref(),
                                                    open.thread_title.as_deref(),
                                                ),
                                            );
                                        }
                                        let slot = open_stream(
                                            id,
                                            target,
                                            ctx.clone(),
                                            out_tx.clone(),
                                            conn_send_credit.clone(),
                                            conn_recv.clone(),
                                            session_cancel.child_token(),
                                        );
                                        streams.insert(id, slot);
                                        None
                                    }
                                },
                            }
                        };
                        if let Some(rst) = rst
                            && !send_frame(&link, rst).await
                        {
                            break "link closed".to_string();
                        }
                    }
                    frame::DATA => {
                        let len = frame.payload.len();
                        let overflow = match streams.get(&frame.stream_id) {
                            Some(slot) => {
                                let pending = slot.recv_pending.fetch_add(len, Ordering::AcqRel) + len;
                                let within = conn_recv.buffer(len) && pending <= STREAM_WINDOW_BYTES;
                                let queued = within
                                    && slot.inbound.send(Inbound::Data(frame.payload)).is_ok();
                                if !queued {
                                    conn_recv.release(len);
                                }
                                !queued
                            }
                            // Data for a stream that already ended still used the window.
                            None => {
                                conn_recv.acknowledge(len);
                                false
                            }
                        };
                        if overflow {
                            if let Some(slot) = streams.remove(&frame.stream_id) {
                                slot.cancel.cancel();
                            }
                            if !send_frame(&link, rst_frame(frame.stream_id, "flow_control", "Flow control window exceeded")).await {
                                break "link closed".to_string();
                            }
                        }
                    }
                    frame::WINDOW => {
                        let Some(inc) = decode_u32(&frame.payload).filter(|inc| *inc > 0) else {
                            continue;
                        };
                        if frame.stream_id == 0 {
                            conn_send_credit.add(inc as usize);
                        } else if let Some(slot) = streams.get(&frame.stream_id) {
                            slot.send_credit.add(inc as usize);
                        }
                    }
                    frame::END => {
                        if let Some(slot) = streams.get(&frame.stream_id) {
                            let _ = slot.inbound.send(Inbound::End);
                        }
                    }
                    frame::RST => {
                        if let Some(slot) = streams.remove(&frame.stream_id) {
                            slot.cancel.cancel();
                        }
                    }
                    frame::CONTROL => {
                        let reply = match serde_json::from_slice::<Control>(&frame.payload) {
                            Ok(Control::Reauth { ticket }) => match ctx.verify_ticket(&ticket).await {
                                Ok(next) if next.sub != claims.sub => Control::Error {
                                    code: "ticket_invalid".to_string(),
                                    message: "Ticket subject changed".to_string(),
                                },
                                Ok(next) if next.loopback_only && kind == LinkKind::Relay => Control::Error {
                                    code: "ticket_invalid".to_string(),
                                    message: LOOPBACK_ONLY_MESSAGE.to_string(),
                                },
                                Ok(next) => {
                                    claims = next;
                                    Control::ReauthOk { ticket_exp: claims.exp }
                                }
                                Err(err) => Control::Error {
                                    code: err.code().to_string(),
                                    message: err.to_string(),
                                },
                            },
                            _ => continue,
                        };
                        if !send_frame(&link, frame::control_frame(&reply)).await {
                            break "link closed".to_string();
                        }
                    }
                    // ACK/RESUME belong to the relay link; GOAWAY from a client is not used.
                    _ => {}
                }
            }
        }
    };
    session_cancel.cancel();
    for (_, slot) in streams {
        slot.cancel.cancel();
    }
    reason
}

fn open_stream(
    id: u32,
    target: Target,
    ctx: Arc<NodeContext>,
    out: mpsc::Sender<Outbound>,
    conn_send_credit: Arc<Credit>,
    conn_recv: Arc<ConnRecv>,
    cancel: CancellationToken,
) -> StreamSlot {
    let (inbound_tx, rx) = mpsc::unbounded_channel();
    let inbound_rx = InboundQueue { rx, conn_recv };
    let recv_pending = Arc::new(AtomicUsize::new(0));
    let send_credit = Credit::new(STREAM_WINDOW_BYTES);
    let slot = StreamSlot {
        inbound: inbound_tx,
        recv_pending: recv_pending.clone(),
        send_credit: send_credit.clone(),
        cancel: cancel.clone(),
    };
    tokio::spawn(async move {
        match target {
            Target::Service(scope) => {
                let (node_side, service_side) = tokio::io::duplex(SERVICE_PIPE_BYTES);
                let via = Via::Tunnel(scope);
                let mut service = tokio::spawn(async move {
                    if let Err(err) = services::serve(service_side, ctx, via).await {
                        tracing::warn!(error = %err, "Tunnel service request failed");
                    }
                });
                let _ = out.send(Outbound::OpenOk(id)).await;
                bridge(
                    id,
                    node_side,
                    true,
                    inbound_rx,
                    recv_pending,
                    send_credit,
                    conn_send_credit,
                    out,
                    cancel.clone(),
                )
                .await;
                // Closing the stream ends the service's input; an exec then
                // terminates its process group (SIGTERM, SIGKILL after 2 s).
                // Abort only a service that does not finish within the grace.
                if cancel.is_cancelled()
                    && tokio::time::timeout(SERVICE_CANCEL_GRACE, &mut service)
                        .await
                        .is_err()
                {
                    service.abort();
                }
            }
            Target::Tcp(port) => {
                let connect = tokio::time::timeout(
                    TARGET_CONNECT_TIMEOUT,
                    TcpStream::connect(("127.0.0.1", port)),
                );
                match connect.await {
                    Ok(Ok(stream)) => {
                        let _ = out.send(Outbound::OpenOk(id)).await;
                        bridge(
                            id,
                            stream,
                            false,
                            inbound_rx,
                            recv_pending,
                            send_credit,
                            conn_send_credit,
                            out,
                            cancel,
                        )
                        .await;
                    }
                    Ok(Err(err)) => {
                        let _ = out
                            .send(Outbound::Rst(
                                id,
                                "refused",
                                format!("Connection refused: {err}"),
                            ))
                            .await;
                    }
                    Err(_) => {
                        let _ = out
                            .send(Outbound::Rst(
                                id,
                                "timeout",
                                "Target did not accept within 10 s".to_string(),
                            ))
                            .await;
                    }
                }
            }
        }
    });
    slot
}

#[allow(clippy::too_many_arguments)]
async fn bridge<S>(
    id: u32,
    io: S,
    service: bool,
    mut inbound: InboundQueue,
    recv_pending: Arc<AtomicUsize>,
    send_credit: Arc<Credit>,
    conn_send_credit: Arc<Credit>,
    out: mpsc::Sender<Outbound>,
    cancel: CancellationToken,
) where
    S: AsyncRead + AsyncWrite + Send + 'static,
{
    let (mut reader, mut writer) = tokio::io::split(io);
    let peer_ended = Arc::new(AtomicBool::new(false));

    let write_out = out.clone();
    let write_cancel = cancel.clone();
    let write_ended = peer_ended.clone();
    let write_task = async move {
        let mut since_update = 0usize;
        loop {
            let next = tokio::select! {
                () = write_cancel.cancelled() => return,
                next = inbound.recv() => next,
            };
            match next {
                Some(Inbound::Data(bytes)) => {
                    let len = bytes.len();
                    let written = writer.write_all(&bytes).await.is_ok();
                    recv_pending.fetch_sub(len, Ordering::AcqRel);
                    inbound.conn_recv.release(len);
                    if !written {
                        return;
                    }
                    since_update += len;
                    if since_update >= WINDOW_UPDATE_THRESHOLD_BYTES {
                        let inc = u32::try_from(since_update).unwrap_or(u32::MAX);
                        since_update = 0;
                        let _ = write_out.send(Outbound::Window(id, inc)).await;
                    }
                }
                Some(Inbound::End) => {
                    let _ = writer.shutdown().await;
                    write_ended.store(true, Ordering::Release);
                    return;
                }
                None => return,
            }
        }
    };

    let read_out = out.clone();
    let read_cancel = cancel.clone();
    let read_task = async move {
        let mut buf = vec![0u8; frame::MAX_FRAME_PAYLOAD_BYTES];
        loop {
            let read = tokio::select! {
                () = read_cancel.cancelled() => return false,
                read = reader.read(&mut buf) => read,
            };
            let n = match read {
                Ok(0) => {
                    let _ = read_out.send(Outbound::End(id)).await;
                    return true;
                }
                Ok(n) => n,
                Err(err) => {
                    let _ = read_out
                        .send(Outbound::Rst(
                            id,
                            "internal",
                            format!("Target read failed: {err}"),
                        ))
                        .await;
                    return false;
                }
            };
            let mut offset = 0;
            while offset < n {
                let want = n - offset;
                let stream_take = loop {
                    let notified = send_credit.notify.notified();
                    let take = send_credit.take_up_to(want);
                    if take > 0 {
                        break take;
                    }
                    tokio::select! {
                        () = read_cancel.cancelled() => return false,
                        () = notified => {}
                    }
                };
                let take = loop {
                    let notified = conn_send_credit.notify.notified();
                    let take = conn_send_credit.take_up_to(stream_take);
                    if take > 0 {
                        break take;
                    }
                    tokio::select! {
                        () = read_cancel.cancelled() => return false,
                        () = notified => {}
                    }
                };
                send_credit.give_back(stream_take - take);
                let chunk = buf.get(offset..offset + take).unwrap_or_default().to_vec();
                if read_out.send(Outbound::Data(id, chunk)).await.is_err() {
                    return false;
                }
                offset += take;
            }
        }
    };

    tokio::pin!(read_task);
    tokio::pin!(write_task);
    let mut write_done = false;
    let sent_end = loop {
        tokio::select! {
            sent = &mut read_task => break sent,
            () = &mut write_task, if !write_done => write_done = true,
        }
    };
    // Service streams finish with their response; a TCP stream stays open
    // until the peer half-closes too.
    if sent_end && !service && !write_done {
        write_task.await;
    }
    let peer_done = service || peer_ended.load(Ordering::Acquire);
    if sent_end && peer_done {
        let _ = out.send(Outbound::Closed(id)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_only_supported_targets() {
        assert_eq!(parse_target("svc:fs"), Some(Target::Service(SCOPE_FS)));
        assert_eq!(
            parse_target("tcp://127.0.0.1:5432"),
            Some(Target::Tcp(5432))
        );
        assert_eq!(parse_target("tcp://127.0.0.1:0"), None);
        assert_eq!(parse_target("tcp://10.0.0.1:22"), None);
        assert_eq!(parse_target("tcp://localhost:22"), None);
        assert_eq!(parse_target("svc:vnc"), None);
    }
}
