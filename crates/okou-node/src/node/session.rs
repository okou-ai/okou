use std::collections::HashMap;
use std::future::poll_fn;
use std::io;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll, ready};
use std::time::Duration;

use futures_util::StreamExt;
use iroh::Watcher;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, DuplexStream, ReadBuf};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio::task::JoinSet;
use tokio::time::{Instant, timeout};
use tokio_util::compat::{Compat, FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};
use yamux::{Config, Connection, Mode, Stream};

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::NodeContext;
use crate::node::frame::{Control, Limits, OpenPayload, read_json, write_json};
use crate::node::iroh::endpoint::describe_connection_path;
use crate::node::iroh::stream::IrohBiStream;
use crate::node::policy::{self, AuthorizedTarget, RevocationEvent, SessionPolicy};
use crate::node::registry::Target;
use crate::node::services;

pub const PROTOCOL_VERSION: u32 = 2;
pub const MAX_STREAMS: usize = 128;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const TARGET_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const GOAWAY_DRAIN_TIMEOUT: Duration = Duration::from_secs(30);

/// The link a session runs on.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(tag = "transport")]
pub enum LinkKind {
    #[serde(rename = "WebRTC")]
    WebRtc {
        #[serde(skip)]
        managed: Option<String>,
    },
    Relay {
        #[serde(skip)]
        managed: Option<String>,
        colo: Option<String>,
        country: Option<String>,
    },
    #[serde(rename = "Iroh")]
    Iroh {
        #[serde(skip)]
        managed: Option<String>,
        #[serde(rename = "endpointId")]
        endpoint_id: String,
        path: String,
    },
    #[serde(skip)]
    Sandbox(Arc<super::sandbox::Publication>),
}

impl LinkKind {
    pub(super) fn control_version(&self) -> u32 {
        match self {
            Self::Iroh { .. } => super::iroh::CONTROL_VERSION,
            Self::Sandbox(publication) if publication.endpoint_id().is_some() => {
                super::iroh::CONTROL_VERSION
            }
            _ => PROTOCOL_VERSION,
        }
    }

    pub(super) fn node_kind(&self, kind: super::context::NodeKind) -> &'static str {
        if self.control_version() == super::iroh::CONTROL_VERSION
            && kind == super::context::NodeKind::Standalone
        {
            "standalone"
        } else {
            kind.as_str()
        }
    }
}

/// One Desktop activity record per destination, from first open to session end.
#[derive(Default)]
struct ForwardActivity(HashMap<String, PipeActivityRecord>);

impl ForwardActivity {
    fn opened(&mut self, host: &str, port: Option<u16>, labels: ActivityLabels) {
        let key = format!("{host}:{port:?}");
        if self.0.contains_key(&key) {
            return;
        }
        let record = PipeActivityRecord {
            id: uuid::Uuid::new_v4().to_string(),
            kind: "pipe",
            status: "running",
            reason: labels.reason,
            thread_id: labels.thread_id,
            thread_title: labels.thread_title,
            host: Some(match host {
                ip if ip.contains(':') => format!("[{ip}]"),
                name => name.to_string(),
            }),
            port,
            started_at: now_iso8601(),
            ..Default::default()
        };
        append_activity_record(&record);
        self.0.insert(key, record);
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

pub(super) enum TunnelStream {
    Yamux(Compat<Stream>),
    Iroh(IrohBiStream),
}

impl TunnelStream {
    fn is_closed(&self) -> bool {
        match self {
            Self::Yamux(stream) => stream.get_ref().is_closed(),
            Self::Iroh(stream) => stream.is_closed(),
        }
    }
}

impl AsyncRead for TunnelStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        match &mut *self {
            Self::Yamux(stream) => Pin::new(stream).poll_read(cx, buf),
            Self::Iroh(stream) => Pin::new(stream).poll_read(cx, buf),
        }
    }
}

impl AsyncWrite for TunnelStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match &mut *self {
            Self::Yamux(stream) => Pin::new(stream).poll_write(cx, buf),
            Self::Iroh(stream) => Pin::new(stream).poll_write(cx, buf),
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match &mut *self {
            Self::Yamux(stream) => Pin::new(stream).poll_flush(cx),
            Self::Iroh(stream) => Pin::new(stream).poll_flush(cx),
        }
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match &mut *self {
            Self::Yamux(stream) => Pin::new(stream).poll_shutdown(cx),
            Self::Iroh(stream) => Pin::new(stream).poll_shutdown(cx),
        }
    }
}
// Scoped to this authenticated tunnel. A second screen open cannot consume
// another ticket or reach a clipboard without the paired capture running.
#[derive(Default, Clone)]
struct Interactive {
    connection: Option<iroh::endpoint::Connection>,
    session_id: uuid::Uuid,
    clipboard: Arc<Mutex<Option<mpsc::Sender<TunnelStream>>>>,
}
impl Interactive {
    fn clipboard(&self) -> Option<mpsc::Sender<TunnelStream>> {
        self.clipboard
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .filter(|sender| !sender.is_closed())
    }
}

pub(super) struct ForwardStream {
    inner: TunnelStream,
    write_finished: bool,
}

impl AsyncRead for ForwardStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buffer: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let before = buffer.filled().len();
        ready!(Pin::new(&mut self.inner).poll_read(cx, buffer))?;
        if buffer.filled().len() == before && !self.write_finished && self.inner.is_closed() {
            return Poll::Ready(Err(io::ErrorKind::ConnectionReset.into()));
        }
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for ForwardStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write(cx, bytes)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        ready!(Pin::new(&mut self.inner).poll_shutdown(cx))?;
        self.write_finished = true;
        Poll::Ready(Ok(()))
    }
}

pub async fn run(io: DuplexStream, ctx: Arc<NodeContext>, kind: LinkKind) -> String {
    let mut config = Config::default();
    config.set_max_num_streams(MAX_STREAMS + 1);
    let mut connection = Connection::new(io.compat(), config, Mode::Server);
    let (sender, incoming) = mpsc::channel(MAX_STREAMS);
    let session = serve_session(incoming, ctx, kind, None, None);
    tokio::pin!(session);
    loop {
        tokio::select! {
            reason = &mut session => {
                let _ = timeout(Duration::from_secs(1), poll_fn(|cx| connection.poll_close(cx))).await;
                return reason;
            }
            next = poll_fn(|cx| connection.poll_next_inbound(cx)) => match next {
                Some(Ok(stream)) => {
                    if sender.try_send(TunnelStream::Yamux(stream.compat())).is_err() {
                        return "too_many_streams".into();
                    }
                }
                Some(Err(err)) => return err.to_string(),
                None => return "link closed".into(),
            }
        }
    }
}

/// Runs an Okou Tunnel v3 session directly on a native `iroh` QUIC connection (zero Yamux).
pub async fn run_iroh(
    conn: iroh::endpoint::Connection,
    ctx: Arc<NodeContext>,
    endpoint: iroh::Endpoint,
) -> String {
    let Some(endpoint_id) = ctx.endpoint_id() else {
        conn.close(
            iroh::endpoint::VarInt::from_u32(503),
            b"endpoint_uninitialized",
        );
        return "endpoint_uninitialized".into();
    };
    let path_info = describe_connection_path(&conn);
    let kind = LinkKind::Iroh {
        managed: None,
        endpoint_id,
        path: path_info.transport_path.to_string(),
    };
    run_iroh_connection(conn, ctx, kind, Some(endpoint)).await
}

/// Runs a Sandbox [`super::sandbox::Publication`] session over a native `iroh` QUIC connection (Okou Tunnel v3).
pub async fn run_iroh_sandbox(
    conn: iroh::endpoint::Connection,
    ctx: Arc<NodeContext>,
    publication: Arc<super::sandbox::Publication>,
) -> String {
    let Some(endpoint_id) = ctx.endpoint_id() else {
        conn.close(
            iroh::endpoint::VarInt::from_u32(503),
            b"endpoint_uninitialized",
        );
        return "endpoint_uninitialized".into();
    };
    let path_info = describe_connection_path(&conn);
    let bound =
        Arc::new(publication.with_iroh_binding(endpoint_id, path_info.transport_path.to_string()));
    run_iroh_connection(conn, ctx, LinkKind::Sandbox(bound), None).await
}

async fn run_iroh_connection(
    conn: iroh::endpoint::Connection,
    ctx: Arc<NodeContext>,
    kind: LinkKind,
    endpoint: Option<iroh::Endpoint>,
) -> String {
    let (sender, incoming) = mpsc::channel(MAX_STREAMS);
    let session_token = ctx.session_token();
    let live = if matches!(kind, LinkKind::Iroh { .. })
        && let Some(client) = ctx.v3()
    {
        let Some(token) = client.session() else {
            conn.close(iroh::endpoint::VarInt::from_u32(403), b"access_unavailable");
            return "access_unavailable".into();
        };
        token
    } else {
        session_token.clone()
    };
    let session = serve_session(incoming, ctx.clone(), kind, endpoint, Some(conn.clone()));
    tokio::pin!(session);
    loop {
        tokio::select! {
            _ = live.cancelled() => {
                conn.close(iroh::endpoint::VarInt::from_u32(403), b"access_revoked");
                return "access_revoked".into();
            }
            _ = session_token.cancelled() => {
                let reason = ctx.cancel_reason();
                conn.close(iroh::endpoint::VarInt::from_u32(403), reason.as_bytes());
                return reason.to_string();
            }
            reason = &mut session => {
                conn.close(iroh::endpoint::VarInt::from_u32(0), reason.as_bytes());
                return reason;
            }
            accepted = conn.accept_bi() => match accepted {
                Ok((send, recv)) => {
                    if sender.try_send(TunnelStream::Iroh(IrohBiStream::new(send, recv))).is_err() {
                        conn.close(iroh::endpoint::VarInt::from_u32(429), b"too_many_streams");
                        return "too_many_streams".into();
                    }
                }
                Err(_) => return "link closed".into(),
            }
        }
    }
}

fn error(code: &str, message: &str) -> Control {
    Control::Error {
        code: code.into(),
        message: message.chars().take(512).collect(),
    }
}

// CONNECTION_CLOSE can discard unacknowledged stream bytes. Only final control
// frames need a delivery barrier. Other streams end independently of the link.
async fn reject_session(stream: &mut TunnelStream, code: &str, message: &str) -> String {
    let reason = reject(stream, code, message).await;
    if let TunnelStream::Iroh(control) = stream {
        let _ = timeout(HANDSHAKE_TIMEOUT, control.send_finished()).await;
    }
    reason
}

async fn reject(stream: &mut TunnelStream, code: &str, message: &str) -> String {
    let _ = write_json(stream, &error(code, message)).await;
    let _ = stream.shutdown().await;
    format!("rejected: {code}")
}

// Sandbox and stand-alone test endpoints have no host presence channel.
async fn service_revoked(receiver: &mut Option<tokio::sync::watch::Receiver<()>>) {
    if let Some(receiver) = receiver {
        let _ = receiver.changed().await;
    } else {
        std::future::pending::<()>().await;
    }
}

async fn serve_session(
    mut incoming: mpsc::Receiver<TunnelStream>,
    ctx: Arc<NodeContext>,
    kind: LinkKind,
    endpoint: Option<iroh::Endpoint>,
    connection: Option<iroh::endpoint::Connection>,
) -> String {
    let started = Instant::now();
    let deadline = started + HANDSHAKE_TIMEOUT;
    let Ok(Some(mut control)) = tokio::time::timeout_at(deadline, incoming.recv()).await else {
        return "handshake timed out".into();
    };
    let hello = tokio::time::timeout_at(deadline, read_json(&mut control)).await;
    let Ok(Ok(Control::Hello {
        versions,
        ticket,
        client,
        watch_relay,
    })) = hello
    else {
        return reject_session(&mut control, "protocol_error", "Expected hello").await;
    };
    let version = kind.control_version();
    if let Err(err) = policy::validate_hello(versions, &client, version) {
        return reject_session(&mut control, err.code, &err.message).await;
    }
    let mut revoked = ctx.agent_revocations.subscribe();
    let revocations = match &control {
        TunnelStream::Iroh(_) => None,
        TunnelStream::Yamux(_) => Some((
            ctx.control_revocations.subscribe(),
            ctx.network_revocations.subscribe(),
        )),
    };
    let (mut control_revoked, mut network_revoked) = revocations.unzip();
    let claims = match ctx.verify_ticket(&ticket).await {
        Ok(claims) => claims,
        Err(err) => return reject_session(&mut control, err.code(), &err.to_string()).await,
    };
    let mut policy = match SessionPolicy::admit(kind, versions, claims, client) {
        Ok(policy) => policy,
        Err(err) => return reject_session(&mut control, err.code, &err.message).await,
    };
    let access = if matches!(policy.link(), LinkKind::Iroh { .. }) {
        match ctx.v3() {
            Some(client) => {
                let Ok(Some(access)) =
                    tokio::time::timeout_at(deadline, client.admit(policy.claims())).await
                else {
                    return reject_session(&mut control, "unauthorized", "Access revoked").await;
                };
                Some(access)
            }
            None if policy.claims().access_version.is_some() => {
                return reject_session(&mut control, "unauthorized", "Access unavailable").await;
            }
            None => None,
        }
    } else {
        None
    };
    let Some(node_id) = ctx.node_id() else {
        return reject_session(&mut control, "ticket_invalid", "Node is not registered").await;
    };
    let services = policy.advertised_services(&ctx.services());
    let interactive = Interactive {
        connection,
        session_id: uuid::Uuid::new_v4(),
        ..Default::default()
    };
    let transport = match policy.link() {
        LinkKind::WebRtc { .. } => "webrtc",
        LinkKind::Relay { .. } => "relay",
        LinkKind::Iroh { .. } => "iroh",
        LinkKind::Sandbox(_) => "sandbox",
    };
    let (welcome_endpoint_id, welcome_transport_path) = match policy.link() {
        LinkKind::Iroh {
            endpoint_id, path, ..
        } => (Some(endpoint_id.clone()), Some(path.clone())),
        LinkKind::Sandbox(publication) => (
            publication.endpoint_id().map(str::to_owned),
            publication.transport_path().map(str::to_owned),
        ),
        _ => (None, None),
    };
    // Older clients can mistake an unsolicited frame for a reauth reply.
    // The watcher emits the current state first, then follows this exact endpoint.
    let mut relay_updates = futures_util::stream::iter(endpoint.filter(|_| {
        watch_relay
            && policy.claims().owner
            && policy.claims().service == Some(super::ticket::Service::Control)
            && policy.claims().allows(super::ticket::SCOPE_RESOURCES)
    }))
    .flat_map(|ep| ep.home_relay_status().stream())
    .fuse();
    let mut goaway = ctx.goaway_receiver();
    tracing::info!(
        protocol = version,
        service_version = u8::from(policy.claims().service.is_some()),
        service = ?policy.claims().service,
        transport,
        sessions = ctx.active_sessions(),
        handshake_ms = started.elapsed().as_millis() as u64,
        "Tunnel session admitted"
    );
    let welcome = Control::Welcome {
        version,
        node_id,
        kind: policy.link().node_kind(ctx.kind).to_string(),
        node_version: ctx.node_version(),
        screen_features: if services
            .iter()
            .any(|service| service == super::ticket::SCOPE_SCREEN)
        {
            super::screen::features()
        } else {
            Vec::new()
        },
        services: match policy.claims().service {
            Some(service) => vec![service.name().to_owned()],
            None => services,
        },
        limits: Limits {
            max_streams: MAX_STREAMS as u32,
        },
        session_id: interactive.session_id.to_string(),
        ticket_exp: policy.ticket_exp(),
        endpoint_id: welcome_endpoint_id,
        transport_path: welcome_transport_path,
    };

    // The owner grant is a hard boundary for existing streams. Ordinary ticket
    // expiration only blocks new streams until a successful reauthentication.
    let deadline = policy.access_deadline();
    let session = async {
        if write_json(&mut control, &welcome).await.is_err() {
            return "link closed".into();
        }
        let delivered = match &control {
            TunnelStream::Iroh(stream) => Some(stream.send_finished()),
            TunnelStream::Yamux(_) => None,
        };
        let (mut reader, mut writer) = tokio::io::split(control);
        let forwards = Arc::new(Mutex::new(ForwardActivity::default()));

        let mut tasks = JoinSet::new();
        let mut draining = false;
        let drain = tokio::time::sleep(GOAWAY_DRAIN_TIMEOUT);
        tokio::pin!(drain);
        loop {
            let request = read_json(&mut reader);
            tokio::pin!(request);
            let ticket = loop {
                if draining && tasks.is_empty() {
                    if let Some(delivered) = delivered {
                        let _ = writer.shutdown().await;
                        let _ = tokio::time::timeout_at(drain.deadline(), delivered).await;
                    }
                    return "going_away".into();
                }
                tokio::select! {
                    // Delegated sessions have a dedicated Worker revocation channel.
                    _ = service_revoked(&mut control_revoked), if policy.should_close_on(RevocationEvent::AgentAccessRevoked) && policy.claims().scope.iter().any(|s|s!=super::ticket::SCOPE_TCP) => return "access_revoked".into(),
                    _ = service_revoked(&mut network_revoked), if policy.should_close_on(RevocationEvent::AgentAccessRevoked) && policy.claims().allows(super::ticket::SCOPE_TCP) => return "access_revoked".into(),
                    _ = revoked.changed(), if policy.should_close_on(RevocationEvent::AgentAccessRevoked) => return "access_revoked".into(),
                    _ = &mut drain, if draining => return "going_away".into(),
                    Some(result) = tasks.join_next(), if !tasks.is_empty() => {
                        match result {
                            Ok(Ok(())) => {},
                            Ok(Err(err)) => tracing::info!(error = %err, "Tunnel stream ended"),
                            Err(err) => tracing::warn!(error = %err, "Tunnel task failed"),
                        }
                    }
                    Some(statuses) = relay_updates.next(), if !draining => {
                        let host = statuses.iter().find(|status| status.is_connected())
                            .and_then(|status| status.url().host_str()).map(str::to_owned);
                        if write_json(&mut writer, &Control::HomeRelay { host }).await.is_err() {
                            return "link closed".into();
                        }
                    }
                    changed = goaway.changed(), if !draining => {
                        if changed.is_err() {
                            return "node stopped".into();
                        }
                        let reason = goaway.borrow_and_update().clone();
                        if let Some(reason) = reason {
                            draining = true;
                            drain.as_mut().reset(Instant::now() + GOAWAY_DRAIN_TIMEOUT);
                            if write_json(&mut writer, &Control::Goaway { reason }).await.is_err() {
                                return "link closed".into();
                            }
                        }
                    }
                    reply = &mut request => match reply {
                        Ok(Control::Reauth { ticket }) => break ticket,
                        _ => return "control stream closed".into(),
                    },
                    Some(stream) = incoming.recv() => {
                        if let LinkKind::Sandbox(publication) = policy.link() {
                            let ctx_stream = ctx.clone();
                            tasks.spawn(publication.clone().serve(
                                stream,
                                policy.clone(),
                                draining,
                                move || ctx_stream.now_unix(),
                            ));
                            continue;
                        }
                        tracing::info!(streams=tasks.len()+1,service=?policy.claims().service,"Opening tunnel stream");
                        tasks.spawn(serve_stream(
                            stream,
                            ctx.clone(),
                            policy.clone(),
                            forwards.clone(),
                            interactive.clone(),
                            draining,
                        ));
                    }
                }
            };
            let reply = match ctx.verify_ticket(&ticket).await {
                Ok(next) => match policy.apply_reauth(next) {
                    Ok(ticket_exp) => Control::ReauthOk { ticket_exp },
                    Err(err) => error(err.code, &err.message),
                },
                Err(err) => error(err.code(), &err.to_string()),
            };
            if write_json(&mut writer, &reply).await.is_err() {
                return "link closed".into();
            }
        }
    };
    // Cancel the entire session (including the forwarding JoinSet) even
    // if its control stream is blocked on a write or ticket verification.
    let session = async {
        let Some(access) = access else {
            return session.await;
        };
        tokio::select! {
            biased;
            _ = access.revoked() => "access_revoked".into(),
            reason = session => reason,
        }
    };
    let Some(end) = deadline else {
        return session.await;
    };
    let remaining = Duration::from_secs(end).saturating_sub(
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default(),
    );
    timeout(remaining, session)
        .await
        .unwrap_or_else(|_| "access_expired".into())
}

fn operation_target(open: &OpenPayload, service: Option<super::ticket::Service>) -> Option<String> {
    let Some(group) = service else {
        return (open.operation.is_none() && open.address.is_none() && open.pair_id.is_none())
            .then(|| open.target.clone());
    };
    if group.name() != open.target {
        return None;
    }
    let target = group.operation(open.operation.as_deref()?)?;
    if open.pair_id.is_some()
        && !matches!(
            target,
            super::ticket::SCOPE_SCREEN | super::ticket::SCOPE_TERMINAL
        )
    {
        return None;
    }
    match (target, open.address.as_ref()) {
        (super::ticket::SCOPE_TCP, Some(address)) => Some(format!("tcp://{address}")),
        (super::ticket::SCOPE_TCP, None) | (_, Some(_)) => None,
        (_, None) => Some(target.to_owned()),
    }
}

async fn serve_stream(
    mut stream: TunnelStream,
    ctx: Arc<NodeContext>,
    policy: SessionPolicy,
    forwards: Arc<Mutex<ForwardActivity>>,
    interactive: Interactive,
    draining: bool,
) -> io::Result<()> {
    let Ok(Ok(open)) = timeout(HANDSHAKE_TIMEOUT, read_json::<OpenPayload>(&mut stream)).await
    else {
        return Ok(());
    };
    let Some(destination) = operation_target(&open, policy.claims().service) else {
        reject(&mut stream, "policy_denied", "Invalid service operation").await;
        return Ok(());
    };
    let target = match policy.authorize_stream(&destination, draining, ctx.now_unix()) {
        Ok(AuthorizedTarget::Device(target)) => target,
        Ok(AuthorizedTarget::Sandbox(_)) => {
            reject(&mut stream, "refused", "Unknown target").await;
            return Ok(());
        }
        Err(err) => {
            reject(&mut stream, err.code, &err.message).await;
            return Ok(());
        }
    };
    match target {
        Target::Tcp { host, port } => {
            let mut socket =
                match timeout(TARGET_CONNECT_TIMEOUT, TcpStream::connect((host, port))).await {
                    Ok(Ok(socket)) => socket,
                    Ok(Err(err)) => {
                        reject(
                            &mut stream,
                            "refused",
                            &format!("Connection refused: {err}"),
                        )
                        .await;
                        return Ok(());
                    }
                    Err(_) => {
                        reject(&mut stream, "timeout", "Target did not accept within 10 s").await;
                        return Ok(());
                    }
                };
            forwards
                .lock()
                .unwrap_or_else(|err| err.into_inner())
                .opened(
                    host,
                    Some(port),
                    ActivityLabels::new(
                        open.reason.as_deref(),
                        open.thread_id.as_deref(),
                        open.thread_title.as_deref(),
                    ),
                );
            write_json(&mut stream, &Control::Opened).await?;
            let mut forward = ForwardStream {
                inner: stream,
                write_finished: false,
            };
            tokio::io::copy_bidirectional(&mut forward, &mut socket).await?;
        }
        Target::Service(scope @ (super::ticket::SCOPE_SCREEN | super::ticket::SCOPE_TERMINAL)) => {
            let claims = policy.claims();
            let shared = claims.service == Some(super::ticket::Service::Control);
            let remaining = Duration::from_secs(if shared {
                900
            } else {
                claims.exp.saturating_sub(ctx.now_unix())
            });
            let _ = timeout(remaining, async {
                if scope == super::ticket::SCOPE_SCREEN
                    && open.pair_id.is_none()
                    && let Some(sender) = interactive.clipboard()
                {
                    let Ok(slot) = sender.try_reserve() else {
                        reject(&mut stream, "refused", "No available clipboard stream").await;
                        return Ok(());
                    };
                    write_json(&mut stream, &Control::Opened).await?;
                    slot.send(stream);
                    return Ok(());
                }
                let id = match (shared, open.pair_id) {
                    (true, Some(pair)) => {
                        format!("{}/{}/{scope}/{pair}", claims.sub, interactive.session_id)
                    }
                    (false, None) => claims.jti.clone(),
                    _ => {
                        reject(&mut stream, "unauthorized", "Invalid stream pairing").await;
                        return Ok(());
                    }
                };
                let secret = match &stream {
                    TunnelStream::Iroh(_) => match ctx.v3() {
                        Some(client) if shared => client.pair(id).await,
                        _ => None,
                    },
                    TunnelStream::Yamux(_) => ctx.desktops.take(&id).await,
                };
                let Some(secret) = secret else {
                    reject(&mut stream, "unauthorized", "Missing service pairing").await;
                    return Ok::<(), io::Error>(());
                };
                write_json(&mut stream, &Control::Opened).await?;
                if scope == super::ticket::SCOPE_TERMINAL {
                    return super::terminal::serve(stream, secret, &ctx.terminals).await;
                }
                let mut enabled = ctx.native_screen.subscribe();
                if !*enabled.borrow_and_update() {
                    return Err(io::ErrorKind::PermissionDenied.into());
                }
                let connection = interactive.connection;
                let capture = super::desktop::serve(stream, secret, connection, |sender| {
                    *interactive
                        .clipboard
                        .lock()
                        .unwrap_or_else(|e| e.into_inner()) = Some(sender);
                    forwards
                        .lock()
                        .unwrap_or_else(|err| err.into_inner())
                        .opened(
                            "native-screen",
                            None,
                            ActivityLabels::new(Some("Native desktop"), None, None),
                        );
                });
                tokio::select! {
                    result = capture => result,
                    _ = enabled.changed() => Ok(()),
                }
            })
            .await;
        }
        Target::Service(scope) => {
            write_json(&mut stream, &Control::Opened).await?;
            let kind = policy.link().clone();
            // Only legacy streams may enter the local Yamux worker.
            if matches!(&stream, TunnelStream::Yamux(_))
                && scope != super::ticket::SCOPE_META
                && let Some(worker) = ctx.worker()
            {
                let channel = worker.open(&ctx, scope, kind).await?;
                if scope == super::ticket::SCOPE_EXEC {
                    let forward = ForwardStream {
                        inner: stream,
                        write_finished: false,
                    };
                    super::worker::forward_yamux_exec(forward, channel).await?;
                } else {
                    super::worker::forward(stream, channel).await?;
                }
            } else {
                let peer = match &stream {
                    TunnelStream::Iroh(quic) => {
                        super::exec::Peer::Quic(Box::pin(quic.send_finished()))
                    }
                    TunnelStream::Yamux(_) => super::exec::Peer::Yamux,
                };
                services::serve_tunnel(stream, ctx, scope, kind, peer).await?;
            }
        }
    }
    Ok(())
}
