//! Run-owned, outbound-only node. The CLI registers local services over a
//! Unix socket. It never handles relay credentials, tickets or Yamux frames.
use super::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::{Control, OpenPayload, read_json, write_json},
    iroh::{
        endpoint::{
            IrohEndpointConfig, apply_relay_urls, build_endpoint, endpoint_direct_addrs,
            is_home_relay_connected, ordered_host_relay_urls, wait_relay_online,
        },
        identity::IrohIdentity,
        server::spawn_server_sandbox,
    },
    link_relay,
    policy::SessionPolicy,
    session::LinkKind,
    ticket::{PublicKeySet, TicketKeys, now_unix, parse_key_set},
};
use crate::{directories::DirectoryBrowser, pipe_host::parse_pipe_wake_payload};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{io, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpStream, UnixListener, UnixStream},
    sync::{mpsc, oneshot},
    task::JoinSet,
    time::{Instant, timeout, timeout_at},
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Publication {
    subject: String,
    targets: Vec<String>,
    agent_port: Option<u16>,
    context: Option<(String, ContextKey)>,
    endpoint_id: Option<String>,
    transport_path: Option<String>,
}
// A local process can dial the same Unix socket. Bind Pi control to the
// registration that actually owns the authorized relay, never to the Run ID alone.
#[derive(Clone, Copy, PartialEq, Eq)]
struct ContextKey(Uuid);

impl std::fmt::Debug for ContextKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("ContextKey")
    }
}

async fn relay_context(
    remote: &mut (impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin),
    local: &mut UnixStream,
    key: ContextKey,
) -> io::Result<()> {
    let (mut input, mut output) = tokio::io::split(remote);
    let (mut reader, mut writer) = local.split();
    // Legacy viewers may read indefinitely without sending a request.
    let downstream = async {
        tokio::io::copy(&mut reader, &mut output).await?;
        output.shutdown().await
    };
    let upstream = async {
        let mut first = [0];
        if input.read(&mut first).await? != 0 {
            writer.write_all(&first).await?;
            if first[0] == b'D' {
                writer.write_all(key.0.to_string().as_bytes()).await?;
            }
            tokio::io::copy(&mut input, &mut writer).await?;
        }
        writer.shutdown().await
    };
    tokio::try_join!(upstream, downstream)?;
    Ok(())
}

async fn reject(
    stream: &mut (impl tokio::io::AsyncWrite + Unpin),
    code: &str,
    message: &str,
) -> io::Result<()> {
    let _ = write_json(
        stream,
        &Control::Error {
            code: code.into(),
            message: message.into(),
        },
    )
    .await;
    let _ = stream.shutdown().await;
    Ok(())
}

impl Publication {
    pub(crate) fn subject(&self) -> &str {
        &self.subject
    }

    pub(crate) fn allows_target(&self, target: &str) -> bool {
        self.targets.iter().any(|allowed| allowed == target)
    }

    pub(crate) fn endpoint_id(&self) -> Option<&str> {
        self.endpoint_id.as_deref()
    }

    pub(crate) fn transport_path(&self) -> Option<&str> {
        self.transport_path.as_deref()
    }

    pub(crate) fn with_iroh_binding(&self, endpoint_id: String, transport_path: String) -> Self {
        Self {
            endpoint_id: Some(endpoint_id),
            transport_path: Some(transport_path),
            ..self.clone()
        }
    }

    #[cfg(test)]
    pub(crate) fn for_test(subject: impl Into<String>, targets: Vec<String>) -> Self {
        Self {
            subject: subject.into(),
            targets,
            agent_port: None,
            context: None,
            endpoint_id: None,
            transport_path: None,
        }
    }

    pub(super) async fn serve<S>(
        self: Arc<Self>,
        mut stream: S,
        policy: SessionPolicy,
        draining: bool,
        now: impl FnOnce() -> u64,
    ) -> io::Result<()>
    where
        S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
    {
        let open: OpenPayload = timeout(Duration::from_secs(10), read_json(&mut stream)).await??;
        if let Err(err) = policy.authorize_stream(&open.target, draining, now()) {
            return reject(&mut stream, err.code, &err.message).await;
        }
        if open.target == "svc:agent"
            && let Some((path, key)) = &self.context
        {
            let Ok(Ok(mut local)) =
                timeout(Duration::from_secs(10), UnixStream::connect(path)).await
            else {
                return reject(&mut stream, "refused", "Local service unavailable").await;
            };
            write_json(&mut stream, &Control::Opened).await?;
            return relay_context(&mut stream, &mut local, *key).await;
        }
        let port = if open.target == "svc:agent" {
            self.agent_port
        } else {
            open.target
                .strip_prefix("tcp://127.0.0.1:")
                .and_then(|p| p.parse().ok())
        };
        let Some(port) = port else {
            return reject(&mut stream, "refused", "Unknown target").await;
        };
        let Ok(Ok(mut local)) = timeout(
            Duration::from_secs(10),
            TcpStream::connect(("127.0.0.1", port)),
        )
        .await
        else {
            return reject(&mut stream, "refused", "Local service unavailable").await;
        };
        write_json(&mut stream, &Control::Opened).await?;
        tokio::io::copy_bidirectional(&mut stream, &mut local).await?;
        Ok(())
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Registration {
    ports: Vec<u16>,
    agent_port: Option<u16>,
    context: bool,
}

fn registration_targets(registration: &Registration) -> Result<Vec<String>, &'static str> {
    if registration.ports.contains(&0) || registration.agent_port == Some(0) {
        return Err("Port must be non-zero");
    }
    let mut targets: Vec<_> = registration
        .ports
        .iter()
        .map(|p| format!("tcp://127.0.0.1:{p}"))
        .collect();
    if registration.agent_port.is_some() {
        targets.push("svc:agent".into());
    }
    if registration.context {
        if !targets.is_empty() {
            return Err("Context must be isolated");
        }
        targets.push("svc:agent:context".into());
    }
    if targets.is_empty()
        || targets.len() > 32
        || targets
            .iter()
            .collect::<std::collections::HashSet<_>>()
            .len()
            != targets.len()
    {
        return Err("Expected 1 to 32 distinct targets");
    }
    Ok(targets)
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Offer {
    run_id: Uuid,
    node_id: Uuid,
    lease_seconds: u64,
    grant: Value,
    #[serde(flatten)]
    keys: PublicKeySet,
    #[serde(default)]
    iroh_relays: Vec<String>,
    #[serde(default)]
    iroh_relay_token: Option<String>,
}
#[derive(Deserialize)]
#[serde(untagged)]
enum Request {
    #[serde(rename_all = "camelCase")]
    DialV3 {
        endpoint_id: String,
        #[serde(default)]
        relay_urls: Vec<String>,
        #[serde(default)]
        relay_token: Option<String>,
        #[serde(default)]
        direct_addrs: Vec<String>,
    },
    Dial {
        relay: String,
    },
    Publish(Registration),
}
struct Node {
    shutdown: CancellationToken,
    client: reqwest::Client,
    base: String,
    token: String,
    run_id: Uuid,
    tunnel_v3: bool,
    iroh_relay_urls: Vec<String>,
}
impl Node {
    fn post(&self, endpoint: &str, body: &Value) -> reqwest::RequestBuilder {
        self.client
            .post(format!("{}/api/node-tunnel/sandbox/{endpoint}", self.base))
            .bearer_auth(&self.token)
            .json(body)
    }
    async fn handle(
        &self,
        mut control: UnixStream,
        publisher: Arc<tokio::sync::Semaphore>,
    ) -> Result<(), String> {
        let request: Request = timeout(Duration::from_secs(5), read_json(&mut control))
            .await
            .map_err(|_| "Registration timed out")?
            .map_err(|_| "Invalid registration")?;
        let registration = match request {
            Request::DialV3 {
                endpoint_id,
                relay_urls,
                relay_token,
                direct_addrs,
            } => {
                return tokio::select! {
                    _ = self.shutdown.cancelled() => Ok(()),
                    result = super::sandbox_client::dial_v3(
                        control,
                        super::sandbox_client::DialV3Target {
                            endpoint_id,
                            relay_urls,
                            relay_token,
                            direct_addrs,
                        },
                    ) => result,
                };
            }
            Request::Dial { relay } => {
                return tokio::select! {
                    _ = self.shutdown.cancelled() => Ok(()),
                    result = super::sandbox_client::dial(control, &relay) => result,
                };
            }
            Request::Publish(value) => value,
        };
        let targets = registration_targets(&registration)?;
        let _permit = publisher
            .try_acquire_many(targets.len() as u32)
            .map_err(|_| "Too many published targets")?;
        // A registration owns only its leases and sessions. Dropping a renew
        // future also drops its JoinSet, closing that target's active links.
        let node_id = Uuid::new_v4();
        let context_key = registration.context.then(|| ContextKey(Uuid::new_v4()));
        let (mut read, mut write) = control.split();
        let (ready, mut connected) = mpsc::channel(targets.len());
        let renewals =
            futures_util::future::try_join_all(targets.iter().map(|target| {
                self.renew(node_id, &registration, target, ready.clone(), context_key)
            }));
        let announce = async {
            for _ in &targets {
                connected.recv().await.ok_or("Registration closed")?;
            }
            let header = match context_key {
                Some(key) => json!({"runId":self.run_id,"targets":targets,"contextKey":key.0}),
                None => json!({"runId":self.run_id,"targets":targets}),
            };
            write_json(&mut write, &header)
                .await
                .map_err(|_| "Publisher closed".to_string())
        };
        let result = tokio::select! {
            _ = self.shutdown.cancelled() => Ok(()),
            // A CLI may disconnect while one of its relays is still pairing.
            _ = read.read_u8() => Ok(()),
            result = async { tokio::try_join!(announce, renewals) } => result.map(|_| ()),
        };
        let _ = self
            .post("release", &json!({"nodeId":node_id}))
            .send()
            .await;
        result
    }
    async fn renew(
        &self,
        node_id: Uuid,
        registration: &Registration,
        target: &str,
        registered: mpsc::Sender<()>,
        context_key: Option<ContextKey>,
    ) -> Result<(), String> {
        let mut sessions = JoinSet::new();
        let mut lease = Instant::now() + Duration::from_secs(15);
        let mut previous: Option<String> = None;
        let mut v3_relay_urls = self.iroh_relay_urls.clone();
        let v3_identity = self.tunnel_v3.then(IrohIdentity::ephemeral);
        let mut v3_endpoint = if let Some(identity) = &v3_identity {
            let ep = build_endpoint(
                identity,
                &IrohEndpointConfig {
                    relay_urls: v3_relay_urls.clone(),
                    relay_auth_token: None,
                    relay_only: false,
                    bind_addr: None,
                    accept_inbound: true,
                },
            )
            .await?;
            if !v3_relay_urls.is_empty() {
                let _ = wait_relay_online(&ep, Duration::from_secs(5)).await;
            }
            Some(ep)
        } else {
            None
        };
        let mut v3_server = Option::<super::iroh::server::IrohServerHandle>::None;
        let v3_proof_binding = format!("sandbox:{}:{node_id}", self.run_id);
        loop {
            let mut body = json!({"nodeId":node_id,"targets":[target]});
            if let Some(pipe_id) = previous.as_ref() {
                body.as_object_mut()
                    .ok_or("Invalid registration")?
                    .insert("previousPipeId".into(), json!(pipe_id));
            }
            if let (Some(identity), Some(endpoint)) = (&v3_identity, &v3_endpoint) {
                let proof_ts = now_unix();
                let proof = identity.sign_endpoint_proof(&v3_proof_binding, proof_ts);
                body.as_object_mut().ok_or("Invalid registration")?.insert(
                    "irohTransport".into(),
                    json!({
                        "endpointId": identity.endpoint_id_hex(),
                        "endpointProof": proof,
                        "proofTimestamp": proof_ts,
                        "relayUrls": ordered_host_relay_urls(endpoint, &v3_relay_urls),
                        "directAddrs": endpoint_direct_addrs(endpoint),
                    }),
                );
            }
            let start = Instant::now();
            let offer: Offer = timeout_at(lease, async {
                self.post("offer", &body)
                    .send()
                    .await?
                    .error_for_status()?
                    .json()
                    .await
            })
            .await
            .map_err(|_| "Sandbox lease expired")?
            .map_err(|_| "Sandbox offer refused")?;
            if offer.run_id != self.run_id
                || offer.node_id != node_id
                || !(10..=300).contains(&offer.lease_seconds)
            {
                return Err("Wrong Sandbox assignment".into());
            }
            lease = start + Duration::from_secs(offer.lease_seconds);
            let wake = parse_pipe_wake_payload(&offer.grant)?;
            let id = if registration.context {
                format!("context:{}:{}:{}", self.run_id, node_id, wake.pipe_id)
            } else {
                format!("sandbox:{}:{}", self.run_id, node_id)
            };
            let ctx = NodeContext::new(NodeContextOptions {
                kind: NodeKind::Sandbox,
                desktop_version: None,
                keys: TicketKeys::from_static(parse_key_set(&offer.keys)),
                directories: Arc::new(DirectoryBrowser::new("/".into())),
                node_id: Some(id),
            });
            if let Some(identity) = &v3_identity {
                ctx.update_state(|s| s.endpoint_id = Some(identity.endpoint_id_hex()));
            }
            let publication = Publication {
                subject: offer
                    .grant
                    .get("sub")
                    .and_then(Value::as_str)
                    .ok_or("Missing subject")?
                    .into(),
                targets: if registration.context {
                    vec!["svc:agent".into()]
                } else {
                    vec![target.into()]
                },
                context: context_key
                    .map(|key| (format!("/tmp/okou-context-{}.sock", self.run_id), key)),
                agent_port: registration.agent_port,
                endpoint_id: None,
                transport_path: None,
            };
            let first = previous.is_none();
            previous = Some(wake.pipe_id);
            while sessions.try_join_next().is_some() {}
            if let (Some(identity), Some(endpoint)) = (&v3_identity, v3_endpoint.as_mut()) {
                if !offer.iroh_relays.is_empty() {
                    if v3_relay_urls.is_empty() {
                        if let Ok(applied) = apply_relay_urls(
                            endpoint,
                            &offer.iroh_relays,
                            offer.iroh_relay_token.as_deref(),
                        )
                        .await
                        {
                            v3_relay_urls = applied;
                            let _ = wait_relay_online(endpoint, Duration::from_secs(2)).await;
                        }
                    } else if !is_home_relay_connected(endpoint)
                        && let Ok(rebound) = build_endpoint(
                            identity,
                            &IrohEndpointConfig {
                                relay_urls: offer.iroh_relays.clone(),
                                relay_auth_token: offer.iroh_relay_token.clone(),
                                relay_only: false,
                                bind_addr: None,
                                accept_inbound: true,
                            },
                        )
                        .await
                    {
                        if let Some(old_server) = v3_server.take() {
                            old_server.shutdown().await;
                        }
                        let old_ep = std::mem::replace(endpoint, rebound);
                        let _ = tokio::time::timeout(Duration::from_secs(2), old_ep.close()).await;
                        v3_relay_urls = offer.iroh_relays.clone();
                        let _ = wait_relay_online(endpoint, Duration::from_secs(2)).await;
                    }
                }
                if let Some(old_server) = v3_server.take() {
                    old_server.shutdown().await;
                }
                v3_server = Some(spawn_server_sandbox(
                    endpoint.clone(),
                    ctx.clone(),
                    Arc::new(publication),
                    self.shutdown.child_token(),
                ));
                if first {
                    registered.send(()).await.map_err(|_| "Publisher closed")?;
                }
                let refresh = start + Duration::from_secs(offer.lease_seconds * 2 / 3);
                tokio::time::sleep_until(refresh).await;
                continue;
            }
            let (tx, rx) = oneshot::channel();
            let (ready, connected) = oneshot::channel();
            let waiting = sessions.spawn(async move {
                let url = format!("{}&mode=tunnel", wake.host_url);
                let (ws, _) = match link_relay::pair(&url, Some(ready)).await {
                    Ok(ws) => ws,
                    Err(err) => return err,
                };
                let _ = tx.send(());
                super::link_ws::run_ws_link(
                    ws,
                    ctx,
                    CancellationToken::new(),
                    LinkKind::Sandbox(Arc::new(publication)),
                )
                .await
            });
            if first {
                timeout_at(lease, connected)
                    .await
                    .map_err(|_| "Registration expired")?
                    .map_err(|_| "Relay unavailable")?;
                registered.send(()).await.map_err(|_| "Publisher closed")?;
            }
            let refresh = start + Duration::from_secs(offer.lease_seconds * 2 / 3);
            match timeout_at(refresh, rx).await {
                Ok(Ok(())) if sessions.len() <= 8 => {}
                Ok(Ok(())) => waiting.abort(),
                Ok(Err(_)) => return Err("Relay connection failed".into()),
                Err(_) => waiting.abort(),
            }
        }
    }
}

/// Sandbox Tunnel v3 skips V2 relay pairing when enabled, so it remains
/// opt-in via `OKOU_TUNNEL_V3` until sandbox traffic is cut over.
fn sandbox_tunnel_v3_enabled() -> bool {
    std::env::var("OKOU_TUNNEL_V3")
        .ok()
        .is_some_and(|raw| matches!(raw.trim().to_ascii_lowercase().as_str(), "1" | "true"))
}

pub async fn run(run_id: Uuid) -> Result<(), String> {
    let token = std::env::var("OKOU_TOKEN").map_err(|_| "Missing Run credential")?;
    let base =
        std::env::var("OKOU_API_BACKEND_URL").unwrap_or_else(|_| "https://api.okou.ai".into());
    let base = base.trim_end_matches('/');
    let base = if base.starts_with("http") {
        base.to_owned()
    } else {
        format!("https://{base}")
    };
    let client = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|_| "HTTP client unavailable")?;
    let node = Node {
        shutdown: CancellationToken::new(),
        client,
        base,
        token,
        run_id,
        tunnel_v3: sandbox_tunnel_v3_enabled(),
        iroh_relay_urls: Vec::new(),
    };
    let path = format!("/tmp/okou-node-{run_id}.sock");
    let listener = UnixListener::bind(&path).map_err(|_| "Cannot bind Run socket")?;
    let mut stdout = tokio::io::stdout();
    stdout.write_u8(1).await.map_err(|_| "Guest closed")?;
    stdout.flush().await.map_err(|_| "Guest closed")?;
    let mut stdin = tokio::io::stdin();
    let node = Arc::new(node);
    let mut clients = JoinSet::new();
    let publisher = Arc::new(tokio::sync::Semaphore::new(32));
    loop {
        tokio::select! {
            _=stdin.read_u8()=>break,
            Some(_)=clients.join_next()=>{},
            result=listener.accept(),if clients.len()<64=>{
                let Ok((control,_))=result else {break;};
                let node=node.clone();
                let publisher=publisher.clone();
                clients.spawn(async move {
                    if let Err(message)=node.handle(control,publisher).await {tracing::warn!(%message,"Sandbox connection stopped");}
                });
            }
        }
    }
    node.shutdown.cancel();
    // The Guest waits two seconds. A Run deletion also cascades all leases.
    let _ = timeout(Duration::from_secs(1), async {
        while clients.join_next().await.is_some() {}
    })
    .await;
    clients.shutdown().await;
    let _ = tokio::fs::remove_file(&path).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::frame::ClientInfo;
    use crate::node::session::PROTOCOL_VERSION;
    use crate::node::ticket::TicketClaims;
    use std::future::poll_fn;
    use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

    async fn run_open(
        publication: Arc<Publication>,
        claims: TicketClaims,
        draining: bool,
        target: &str,
    ) -> Control {
        let policy = SessionPolicy::admit(
            LinkKind::Sandbox(publication.clone()),
            [PROTOCOL_VERSION; 2],
            claims,
            ClientInfo {
                kind: "web".into(),
                version: "test".into(),
            },
        )
        .unwrap();
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let mut client_mux = yamux::Connection::new(
            client_io.compat(),
            yamux::Config::default(),
            yamux::Mode::Client,
        );
        let mut server_mux = yamux::Connection::new(
            server_io.compat(),
            yamux::Config::default(),
            yamux::Mode::Server,
        );

        let server_task = tokio::spawn(async move {
            let stream = poll_fn(|cx| server_mux.poll_next_inbound(cx))
                .await
                .unwrap()
                .unwrap()
                .compat();
            let serve = publication.serve(stream, policy, draining, now_unix);
            tokio::pin!(serve);
            let res = loop {
                tokio::select! {
                    res = &mut serve => break res,
                    _ = poll_fn(|cx| server_mux.poll_next_inbound(cx)) => {}
                }
            };
            while let Some(Ok(_)) = poll_fn(|cx| server_mux.poll_next_inbound(cx)).await {}
            res
        });

        let mut stream = poll_fn(|cx| client_mux.poll_new_outbound(cx))
            .await
            .unwrap()
            .compat();
        let target = target.to_string();
        let reply = {
            let client_drive = async {
                write_json(
                    &mut stream,
                    &OpenPayload {
                        pair_id: None,
                        operation: None,
                        address: None,
                        target,
                        reason: None,
                        thread_id: None,
                        thread_title: None,
                    },
                )
                .await
                .unwrap();
                read_json::<Control>(&mut stream).await.unwrap()
            };
            tokio::pin!(client_drive);
            loop {
                tokio::select! {
                    reply = &mut client_drive => break reply,
                    _ = poll_fn(|cx| client_mux.poll_next_inbound(cx)) => {}
                }
            }
        };
        drop(stream);
        drop(client_mux);
        server_task.await.unwrap().unwrap();
        reply
    }

    fn test_claims(scope: &str, exp: u64) -> TicketClaims {
        TicketClaims {
            service: None,
            owner: false,
            sub: "org_1:user_1".into(),
            scope: vec![scope.into()],
            exp,
            access_exp: None,
            jti: "jti-1".into(),
            loopback_only: false,
            managed_link: None,
            endpoint_id: None,
        }
    }

    #[tokio::test]
    async fn serve_reports_distinct_errors_for_draining_expired_and_refused_targets() {
        let missing_sock = format!("/tmp/okou-missing-{}.sock", Uuid::new_v4());
        let pub_ctx = Arc::new(Publication {
            subject: "org_1:user_1".into(),
            targets: vec!["svc:agent".into()],
            agent_port: None,
            context: Some((missing_sock, ContextKey(Uuid::new_v4()))),
            endpoint_id: None,
            transport_path: None,
        });

        let reply = run_open(
            pub_ctx.clone(),
            test_claims("svc:agent", now_unix() + 60),
            true,
            "svc:agent",
        )
        .await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "going_away"),
            "{reply:?}"
        );

        let reply = run_open(
            pub_ctx.clone(),
            test_claims("svc:agent", now_unix().saturating_sub(1)),
            false,
            "svc:agent",
        )
        .await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "unauthorized"),
            "{reply:?}"
        );

        let reply = run_open(
            pub_ctx.clone(),
            test_claims("svc:agent", now_unix() + 60),
            false,
            "tcp://127.0.0.1:8080",
        )
        .await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "policy_denied"),
            "{reply:?}"
        );

        let reply = run_open(
            pub_ctx,
            test_claims("svc:agent", now_unix() + 60),
            false,
            "svc:agent",
        )
        .await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "refused"),
            "{reply:?}"
        );

        let pub_no_port = Arc::new(Publication {
            subject: "org_1:user_1".into(),
            targets: vec!["svc:agent".into()],
            agent_port: None,
            context: None,
            endpoint_id: None,
            transport_path: None,
        });
        let reply = run_open(
            pub_no_port,
            test_claims("svc:agent", now_unix() + 60),
            false,
            "svc:agent",
        )
        .await;
        assert!(
            matches!(&reply, Control::Error { code, .. } if code == "refused"),
            "{reply:?}"
        );
    }

    #[tokio::test]
    async fn only_pi_control_gets_the_registration_key_on_the_local_leg() {
        let key = ContextKey(Uuid::new_v4());
        for request in ["Ddelegate", "S", ""] {
            let (mut viewer, mut remote) = UnixStream::pair().unwrap();
            let (mut local, mut cli) = UnixStream::pair().unwrap();
            let exchange = async {
                cli.write_all(b"snapshot").await.unwrap();
                cli.shutdown().await.unwrap();
                let mut output = String::new();
                viewer.read_to_string(&mut output).await.unwrap();
                assert_eq!(output, "snapshot");
                viewer.write_all(request.as_bytes()).await.unwrap();
                viewer.shutdown().await.unwrap();
                let mut input = String::new();
                cli.read_to_string(&mut input).await.unwrap();
                if request == "Ddelegate" {
                    assert_eq!(input, format!("D{}delegate", key.0));
                } else {
                    assert_eq!(input, request);
                }
            };
            let (result, ()) = tokio::join!(relay_context(&mut remote, &mut local, key), exchange);
            result.unwrap();
        }
    }

    #[tokio::test]
    async fn context_and_tcp_registrations_hold_independent_relays() {
        use httpmock::prelude::*;
        use tokio::net::TcpListener;

        let api = MockServer::start_async().await;
        let run_id = Uuid::new_v4();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay = format!("ws://127.0.0.1:{}", listener.local_addr().unwrap().port());
        let offers = api
            .mock_async(move |when, then| {
                when.method(POST).path("/api/node-tunnel/sandbox/offer");
                then.respond_with(move |req: &HttpMockRequest| {
                    let body: Value = serde_json::from_slice(req.body_ref()).unwrap();
                    let grant = json!({
                        "pipeId": "a".repeat(43), "port": 1, "sub": "org:user",
                        "hostSig": "b".repeat(43), "exp": now_unix()+300,
                        "mode": "tunnel", "relayUrl": relay
                    });
                    HttpMockResponse::builder()
                        .status(200)
                        .body(
                            json!({
                                "runId":run_id, "nodeId":body["nodeId"], "keys":[],
                                "grant":grant, "leaseSeconds":60
                            })
                            .to_string(),
                        )
                        .build()
                });
            })
            .await;
        let releases = api
            .mock_async(|when, then| {
                when.method(POST).path("/api/node-tunnel/sandbox/release");
                then.status(200);
            })
            .await;
        let node = Arc::new(Node {
            shutdown: CancellationToken::new(),
            client: reqwest::Client::new(),
            base: api.base_url(),
            token: "test".into(),
            run_id,
            iroh_relay_urls: Vec::new(),
            tunnel_v3: false,
        });
        let permits = Arc::new(tokio::sync::Semaphore::new(32));
        let publish = |body: Value| {
            let (mut cli, control) = UnixStream::pair().unwrap();
            let node = node.clone();
            let permits = permits.clone();
            async move {
                let task = tokio::spawn(async move { node.handle(control, permits).await });
                write_json(&mut cli, &body).await.unwrap();
                let ready: Value = read_json(&mut cli).await.unwrap();
                assert_eq!(ready["runId"], run_id.to_string());
                assert_eq!(ready["contextKey"].is_string(), body["context"] == true);
                (cli, task, ready["targets"].clone())
            }
        };
        let relay = async {
            let mut sockets = Vec::new();
            for _ in 0..3 {
                let (tcp, _) = listener.accept().await.unwrap();
                sockets.push(tokio_tungstenite::accept_async(tcp).await.unwrap());
            }
            sockets
        };
        let register = async {
            let context = publish(json!({"ports":[], "context":true})).await;
            let tcp = publish(json!({"ports":[3000,8080], "context":false})).await;
            (context, tcp)
        };
        let (_sockets, ((context, context_task, agent), (tcp, tcp_task, ports))) =
            timeout(Duration::from_secs(5), async {
                tokio::join!(relay, register)
            })
            .await
            .unwrap();
        assert_eq!(agent, json!(["svc:agent:context"]));
        assert_eq!(
            ports,
            json!(["tcp://127.0.0.1:3000", "tcp://127.0.0.1:8080"])
        );
        offers.assert_calls_async(3).await;
        drop(tcp);
        tcp_task.await.unwrap().unwrap();
        releases.assert_calls_async(1).await;
        assert!(!context_task.is_finished());
        node.shutdown.cancel();
        context_task.await.unwrap().unwrap();
        releases.assert_calls_async(2).await;
        drop(context);
    }

    #[test]
    fn registration_targets_rejects_zero_ports_and_mixed_context() {
        assert_eq!(
            registration_targets(&Registration {
                ports: vec![0],
                agent_port: None,
                context: false,
            }),
            Err("Port must be non-zero")
        );
        assert_eq!(
            registration_targets(&Registration {
                ports: vec![8080],
                agent_port: Some(0),
                context: false,
            }),
            Err("Port must be non-zero")
        );
        assert_eq!(
            registration_targets(&Registration {
                ports: vec![8080],
                agent_port: None,
                context: true,
            }),
            Err("Context must be isolated")
        );
        assert_eq!(
            registration_targets(&Registration {
                ports: vec![8080],
                agent_port: Some(9090),
                context: false,
            }),
            Ok(vec!["tcp://127.0.0.1:8080".into(), "svc:agent".into()])
        );
        assert_eq!(
            registration_targets(&Registration {
                ports: vec![],
                agent_port: None,
                context: true,
            }),
            Ok(vec!["svc:agent:context".into()])
        );
    }
}
