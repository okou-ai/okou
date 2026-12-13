use std::collections::HashMap;
use std::future::poll_fn;
use std::io;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll, ready};
use std::time::Duration;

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
use crate::node::frame::{ClientInfo, Control, Limits, OpenPayload, read_json, write_json};
use crate::node::registry::{Target, parse_target, target_policy};
use crate::node::services;
use crate::node::ticket::{TicketClaims, now_unix};

pub const PROTOCOL_VERSION: u32 = 2;
pub const MAX_STREAMS: usize = 128;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const TARGET_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const GOAWAY_DRAIN_TIMEOUT: Duration = Duration::from_secs(30);

/// The link a session runs on. Loopback-only tickets are refused on relays.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[serde(tag = "transport")]
pub enum LinkKind {
    Loopback,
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
    #[serde(skip)]
    Sandbox(Arc<super::sandbox::Publication>),
}

impl LinkKind {
    pub(super) fn accepts(&self, claims: &TicketClaims) -> bool {
        match self {
            Self::Sandbox(publication) => publication.accepts(claims),
            Self::Loopback => claims.managed_link.is_none(),
            Self::WebRtc { managed } | Self::Relay { managed, .. } => {
                !claims.loopback_only && claims.managed_link == *managed
            }
        }
    }
}

const LINK_ERROR: &str = "Ticket does not authorize this transport";

/// One Desktop activity record per destination, from first open to session end.
#[derive(Default)]
struct ForwardActivity(HashMap<String, PipeActivityRecord>);

impl ForwardActivity {
    fn opened(&mut self, host: &str, port: u16, labels: ActivityLabels) {
        let key = format!("{host}:{port}");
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
            port: Some(port),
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

type TunnelStream = Compat<Stream>;

struct ForwardStream {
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
        if buffer.filled().len() == before
            && !self.write_finished
            && self.inner.get_ref().is_closed()
        {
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
    let session = serve_session(incoming, ctx, kind);
    tokio::pin!(session);
    loop {
        tokio::select! {
            reason = &mut session => {
                let _ = timeout(Duration::from_secs(1), poll_fn(|cx| connection.poll_close(cx))).await;
                return reason;
            }
            next = poll_fn(|cx| connection.poll_next_inbound(cx)) => match next {
                Some(Ok(stream)) => {
                    if sender.try_send(stream.compat()).is_err() {
                        return "too_many_streams".into();
                    }
                }
                Some(Err(err)) => return err.to_string(),
                None => return "link closed".into(),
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

async fn reject(stream: &mut TunnelStream, code: &str, message: &str) -> String {
    let _ = write_json(stream, &error(code, message)).await;
    let _ = stream.shutdown().await;
    format!("rejected: {code}")
}

async fn serve_session(
    mut incoming: mpsc::Receiver<TunnelStream>,
    ctx: Arc<NodeContext>,
    kind: LinkKind,
) -> String {
    let deadline = Instant::now() + HANDSHAKE_TIMEOUT;
    let Ok(Some(mut control)) = tokio::time::timeout_at(deadline, incoming.recv()).await else {
        return "handshake timed out".into();
    };
    let hello = tokio::time::timeout_at(deadline, read_json(&mut control)).await;
    let Ok(Ok(Control::Hello {
        versions: [min, max],
        ticket,
        client,
    })) = hello
    else {
        return reject(&mut control, "protocol_error", "Expected hello").await;
    };
    if !(min..=max).contains(&PROTOCOL_VERSION) {
        return reject(
            &mut control,
            "unsupported_version",
            "No common protocol version",
        )
        .await;
    }
    if client.kind != "web" && client.kind != "cli" {
        return reject(&mut control, "protocol_error", "Unknown client kind").await;
    }
    let mut revoked = ctx.agent_revocations.subscribe();
    let mut claims = match ctx.verify_ticket(&ticket).await {
        Ok(claims) => claims,
        Err(err) => return reject(&mut control, err.code(), &err.to_string()).await,
    };
    if !kind.accepts(&claims) {
        return reject(&mut control, "ticket_invalid", LINK_ERROR).await;
    }
    let Some(node_id) = ctx.node_id() else {
        return reject(&mut control, "ticket_invalid", "Node is not registered").await;
    };
    let services: Vec<String> = if matches!(kind, LinkKind::Sandbox(_)) {
        claims.scope.clone()
    } else {
        ctx.services()
            .into_iter()
            .filter(|service| claims.allows(service))
            .map(str::to_string)
            .collect()
    };
    let welcome = Control::Welcome {
        version: PROTOCOL_VERSION,
        node_id,
        kind: ctx.kind.as_str().to_string(),
        node_version: ctx.node_version.clone(),
        services,
        limits: Limits {
            max_streams: MAX_STREAMS as u32,
        },
        session_id: uuid::Uuid::new_v4().to_string(),
        ticket_exp: claims.exp,
    };

    // The owner grant is a hard boundary for existing streams. Ordinary ticket
    // expiration only blocks new streams until a successful reauthentication.
    let deadline = claims.access_exp;
    let session = async {
        let mut goaway = ctx.goaway_receiver();
        if write_json(&mut control, &welcome).await.is_err() {
            return "link closed".into();
        }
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
                    return "going_away".into();
                }
                tokio::select! {
                    // Delegated sessions have a dedicated Worker revocation channel.
                    _ = revoked.changed(), if !claims.owner && !claims.delegated() => return "access_revoked".into(),
                    _ = &mut drain, if draining => return "going_away".into(),
                    Some(result) = tasks.join_next(), if !tasks.is_empty() => {
                        match result {
                            Ok(Ok(())) => {},
                            Ok(Err(err)) => tracing::info!(error = %err, "Tunnel stream ended"),
                            Err(err) => tracing::warn!(error = %err, "Tunnel task failed"),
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
                        if let LinkKind::Sandbox(publication) = &kind {
                            tasks.spawn(publication.clone().serve(stream,claims.clone(),draining));
                            continue;
                        }
                        tasks.spawn(serve_stream(
                            stream,
                            ctx.clone(),
                            claims.clone(),
                            client.clone(),
                            forwards.clone(),
                            kind.clone(),
                            draining,
                        ));
                    }
                }
            };
            let reply = match ctx.verify_ticket(&ticket).await {
                Ok(next) if next.sub != claims.sub || next.owner != claims.owner => {
                    error("ticket_invalid", "Ticket subject changed")
                }
                Ok(next) if !kind.accepts(&next) => error("ticket_invalid", LINK_ERROR),
                Ok(next) => {
                    claims = next;
                    Control::ReauthOk {
                        ticket_exp: claims.exp,
                    }
                }
                Err(err) => error(err.code(), &err.to_string()),
            };
            if write_json(&mut writer, &reply).await.is_err() {
                return "link closed".into();
            }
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

async fn serve_stream(
    mut stream: TunnelStream,
    ctx: Arc<NodeContext>,
    claims: TicketClaims,
    client: ClientInfo,
    forwards: Arc<Mutex<ForwardActivity>>,
    kind: LinkKind,
    draining: bool,
) -> io::Result<()> {
    let Ok(Ok(open)) = timeout(HANDSHAKE_TIMEOUT, read_json::<OpenPayload>(&mut stream)).await
    else {
        return Ok(());
    };
    if draining {
        reject(&mut stream, "going_away", "Session is draining").await;
        return Ok(());
    }
    if claims.exp <= now_unix() {
        reject(
            &mut stream,
            "unauthorized",
            "Ticket expired; re-authenticate",
        )
        .await;
        return Ok(());
    }
    let Some(target) = parse_target(&open.target) else {
        reject(&mut stream, "refused", "Unknown target").await;
        return Ok(());
    };
    if let Err(message) = target_policy(target, &claims, &client) {
        reject(&mut stream, "policy_denied", &message).await;
        return Ok(());
    }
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
                    port,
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
        Target::Service(scope @ (super::ticket::SCOPE_VNC | super::ticket::SCOPE_TERMINAL)) => {
            let remaining = Duration::from_secs(claims.exp.saturating_sub(now_unix()));
            let _ = timeout(remaining, async {
                let Some(secret) = ctx.desktops.take(&claims.jti).await else {
                    reject(&mut stream, "unauthorized", "Missing service pairing").await;
                    return Ok::<(), io::Error>(());
                };
                write_json(&mut stream, &Control::Opened).await?;
                if scope == super::ticket::SCOPE_TERMINAL {
                    return super::terminal::serve(stream, secret, &ctx.terminals).await;
                }
                super::desktop::serve(stream, secret, || {
                    forwards
                        .lock()
                        .unwrap_or_else(|err| err.into_inner())
                        .opened(
                            "localhost",
                            5900,
                            ActivityLabels::new(Some("Remote desktop"), None, None),
                        );
                })
                .await
            })
            .await;
        }
        Target::Service(scope) => {
            write_json(&mut stream, &Control::Opened).await?;
            services::serve_tunnel(&mut stream, ctx, scope, &kind).await?;
            stream.shutdown().await?;
        }
    }
    Ok(())
}
