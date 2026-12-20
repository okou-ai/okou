use std::collections::HashMap;
use std::io;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::{FutureExt, StreamExt};
use iroh::Watcher;
use tokio::io::AsyncWriteExt;
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio::task::JoinSet;
use tokio::time::{Instant, timeout};

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::NodeContext;
use crate::node::desktop::InteractiveAuth;
use crate::node::frame::{
    Control, Limits, OpenPayload, StreamAuthorization, read_json, write_json,
};
use crate::node::iroh::endpoint::describe_connection_path;
use crate::node::iroh::stream::IrohBiStream;
use crate::node::policy::SessionPolicy;
use crate::node::registry::Target;
use crate::node::services;

pub const MAX_STREAMS: usize = 128;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const TARGET_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const GOAWAY_DRAIN_TIMEOUT: Duration = Duration::from_secs(30);

/// The link a session runs on.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(tag = "transport")]
pub enum LinkKind {
    #[serde(rename = "Iroh")]
    Iroh {
        #[serde(rename = "endpointId")]
        endpoint_id: String,
        path: String,
    },
    #[serde(skip)]
    Sandbox(Arc<super::sandbox::Publication>),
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

pub(super) type TunnelStream = IrohBiStream;
// A grant never crosses QUIC sessions. Track it only until it expires.
#[derive(Default)]
struct InteractiveState {
    consumed: HashMap<uuid::Uuid, u64>,
    desktop: Option<(Option<uuid::Uuid>, mpsc::Sender<TunnelStream>)>,
}

#[derive(Clone)]
struct Interactive {
    connection: iroh::endpoint::Connection,
    session_id: uuid::Uuid,
    state: Arc<Mutex<InteractiveState>>,
}

impl Interactive {
    fn clipboard(&self, id: Option<uuid::Uuid>) -> Option<mpsc::Sender<TunnelStream>> {
        let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let (active, sender) = state.desktop.as_ref()?;
        (*active == id && !sender.is_closed()).then(|| sender.clone())
    }

    async fn authorize(
        &self,
        ctx: &NodeContext,
        policy: &SessionPolicy,
        scope: &str,
        open: &OpenPayload,
    ) -> Option<InteractiveAuth> {
        let claims = policy.claims();
        match (&open.authorization, open.pair_id) {
            (Some(StreamAuthorization::Ticket(ticket)), None) => {
                let grant = ctx.keys.verify_stream(ticket).await.ok()?;
                if !grant.matches(&ctx.node_id()?, self.session_id, claims, scope) {
                    return None;
                }
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                let now = ctx.now_unix();
                state.consumed.retain(|_, exp| *exp > now);
                if grant.exp <= now || claims.exp <= now || state.consumed.contains_key(&grant.jti)
                {
                    return None;
                }
                state.consumed.insert(grant.jti, grant.exp);
                Some(InteractiveAuth::Quic(grant.jti))
            }
            (None, Some(pair)) => {
                let id = format!("{}/{}/{scope}/{pair}", claims.sub, self.session_id);
                ctx.v3()?.pair(id).await.map(InteractiveAuth::Paired)
            }
            _ => None,
        }
    }
}

/// Runs a session over native iroh QUIC streams.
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
    let session_token = ctx.session_token();
    let (code, reason) = tokio::select! {
        _ = session_token.cancelled() => (403, ctx.cancel_reason().to_string()),
        reason = serve_session(ctx.clone(), kind, endpoint, conn.clone()) => (0, reason),
    };
    conn.close(iroh::endpoint::VarInt::from_u32(code), reason.as_bytes());
    reason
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
    let _ = timeout(HANDSHAKE_TIMEOUT, stream.writer().stopped()).await;
    reason
}

async fn reject(stream: &mut TunnelStream, code: &str, message: &str) -> String {
    let _ = write_json(stream, &error(code, message)).await;
    let _ = stream.shutdown().await;
    format!("rejected: {code}")
}

// Sandbox and stand-alone test endpoints have no host presence channel.
async fn serve_session(
    ctx: Arc<NodeContext>,
    kind: LinkKind,
    endpoint: Option<iroh::Endpoint>,
    connection: iroh::endpoint::Connection,
) -> String {
    let started = Instant::now();
    let deadline = started + HANDSHAKE_TIMEOUT;
    let Ok(Ok((send, recv))) = tokio::time::timeout_at(deadline, connection.accept_bi()).await
    else {
        return "handshake timed out".into();
    };
    let mut control = tokio::io::join(recv, send);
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
    let version = super::iroh::CONTROL_VERSION;
    let mut revoked = ctx.agent_revocations.subscribe();
    let claims = match ctx.verify_ticket(&ticket).await {
        Ok(claims) => claims,
        Err(err) => return reject_session(&mut control, err.code(), &err.to_string()).await,
    };
    // A shared Sandbox endpoint selects exactly one local owner after verification.
    // It must never enter device admission, even with a valid device ticket.
    let mut withdrawal = None;
    let kind = match kind {
        LinkKind::Iroh { endpoint_id, path } if ctx.kind == super::context::NodeKind::Sandbox => {
            let Some((publication, cancelled)) = ctx
                .thread_services
                .get()
                .and_then(|services| services.resolve(&claims))
            else {
                return reject_session(&mut control, "policy_denied", "No matching publication")
                    .await;
            };
            withdrawal = Some(cancelled);
            LinkKind::Sandbox(Arc::new(publication.with_iroh_binding(endpoint_id, path)))
        }
        other => other,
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
    let interactive = Interactive {
        connection: connection.clone(),
        session_id: uuid::Uuid::new_v4(),
        state: Default::default(),
    };
    let transport = match policy.link() {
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
        kind: ctx.kind.as_str().to_string(),
        node_version: ctx.node_version(),
        screen_features: if policy.claims().allows(super::ticket::SCOPE_SCREEN) {
            super::screen::features()
        } else {
            Vec::new()
        },
        services: match policy.claims().service {
            Some(service) => vec![service.name().to_owned()],
            None => policy.claims().scope.clone(),
        },
        session_http: true,
        stream_grants: policy.claims().owner && policy.claims().access_version.is_some(),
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
        let delivered = control.writer().stopped();
        let (mut reader, mut writer) = control.into_inner();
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
                    let _ = writer.shutdown().await;
                    let _ = tokio::time::timeout_at(drain.deadline(), delivered).await;
                    return "going_away".into();
                }
                tokio::select! {
                    _ = revoked.changed(), if !policy.claims().owner => return "access_revoked".into(),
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
                    incoming = connection.accept_bi(), if tasks.len() < MAX_STREAMS => {
                        let Ok((send, recv)) = incoming else { return "link closed".into() };
                        let stream = tokio::io::join(recv, send);
                        if let LinkKind::Sandbox(publication) = policy.link() {
                            let ctx_stream = ctx.clone();
                            let forward = publication.clone().serve(
                                stream, policy.clone(), draining, move || ctx_stream.now_unix(),
                            );
                            let owner = withdrawal.clone();
                            tasks.spawn(async move {
                                if let Some(owner) = owner {
                                    tokio::select! {
                                        biased;
                                        _ = owner.cancelled() => Ok(()),
                                        result = forward => result,
                                    }
                                } else {
                                    forward.await
                                }
                            });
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
                // An unrelated publisher can rotate the epoch. A renewed
                // ticket must be current and the session stays pinned to its owner.
                Ok(next)
                    if ctx
                        .thread_services
                        .get()
                        .is_some_and(|services| services.resolve(&next).is_none()) =>
                {
                    error("ticket_invalid", "Stale Thread publication")
                }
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
    if let Some(withdrawal) = &withdrawal {
        return tokio::select! {
            biased;
            _ = withdrawal.cancelled() => "publication_withdrawn".into(),
            reason = session => reason,
        };
    }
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
    policy: SessionPolicy,
    forwards: Arc<Mutex<ForwardActivity>>,
    interactive: Interactive,
    draining: bool,
) -> io::Result<()> {
    let Ok(Ok(open)) = timeout(HANDSHAKE_TIMEOUT, read_json::<OpenPayload>(&mut stream)).await
    else {
        return Ok(());
    };
    let target = match policy.authorize_stream(&open, draining, ctx.now_unix()) {
        Ok(target) => target,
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
            tokio::io::copy_bidirectional(&mut stream, &mut socket).await?;
        }
        Target::Service(scope @ (super::ticket::SCOPE_SCREEN | super::ticket::SCOPE_TERMINAL)) => {
            let clipboard = match &open.authorization {
                Some(StreamAuthorization::Desktop(id)) => interactive.clipboard(Some(*id)),
                None if open.pair_id.is_none() => interactive.clipboard(None),
                _ => None,
            };
            if scope == super::ticket::SCOPE_SCREEN
                && let Some(sender) = clipboard
            {
                let Ok(slot) = sender.try_reserve() else {
                    reject(&mut stream, "refused", "No available clipboard stream").await;
                    return Ok(());
                };
                write_json(&mut stream, &Control::Opened).await?;
                slot.send(stream);
                return Ok(());
            }
            let Some(auth) = interactive.authorize(&ctx, &policy, scope, &open).await else {
                reject(&mut stream, "unauthorized", "Invalid interactive grant").await;
                return Ok(());
            };
            if scope == super::ticket::SCOPE_TERMINAL {
                write_json(&mut stream, &Control::Opened).await?;
                return super::terminal::serve(stream, auth, &ctx.terminals).await;
            }
            let mut enabled = ctx.native_screen.subscribe();
            if !*enabled.borrow_and_update() {
                reject(&mut stream, "refused", "Screen unavailable").await;
                return Ok(());
            }
            write_json(&mut stream, &Control::Opened).await?;
            let connection = interactive.connection;
            // A peer can cancel while the capture helper is waiting for permission.
            let stopped = stream.writer().stopped();
            let capture = super::desktop::serve(stream, auth, connection, |sender| {
                let id = match auth {
                    InteractiveAuth::Quic(id) => Some(id),
                    InteractiveAuth::Paired(_) => None,
                };
                interactive
                    .state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .desktop = Some((id, sender));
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
                result = capture => result?,
                _ = stopped => {},
                _ = enabled.changed() => {}
            }
        }
        Target::Service(scope) => {
            write_json(&mut stream, &Control::Opened).await?;
            let kind = policy.link().clone();
            let peer = Box::pin(stream.writer().stopped().map(drop));
            services::serve_tunnel(stream, ctx, scope, kind, policy.ticket_exp(), peer).await?;
        }
    }
    Ok(())
}
