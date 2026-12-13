//! Run-owned, outbound-only node. The CLI registers local services over a
//! Unix socket. It never handles relay credentials, tickets or Yamux frames.
use super::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::{Control, OpenPayload, read_json, write_json},
    link_relay,
    session::LinkKind,
    ticket::{PublicKeySet, TicketClaims, TicketKeys, now_unix, parse_key_set},
};
use crate::{directories::DirectoryBrowser, pipe_host::parse_pipe_wake_payload};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{io, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpStream, UnixListener, UnixStream},
    sync::oneshot,
    task::JoinSet,
    time::{Instant, timeout, timeout_at},
};
use tokio_util::{compat::Compat, sync::CancellationToken};
use uuid::Uuid;

#[derive(Debug, PartialEq, Eq)]
pub struct Publication {
    subject: String,
    targets: Vec<String>,
    agent_port: Option<u16>,
    context: Option<String>,
}
impl Publication {
    pub(super) fn accepts(&self, claims: &TicketClaims) -> bool {
        !claims.loopback_only
            && claims.managed_link.is_none()
            && claims.sub == self.subject
            && matches!(claims.scope.as_slice(),[target] if self.targets.contains(target))
    }
    pub(super) async fn serve(
        self: Arc<Self>,
        mut stream: Compat<yamux::Stream>,
        claims: TicketClaims,
        draining: bool,
    ) -> io::Result<()> {
        let open: OpenPayload = timeout(Duration::from_secs(10), read_json(&mut stream)).await??;
        if draining || claims.exp <= now_unix() || !claims.allows(&open.target) {
            return write_json(
                &mut stream,
                &Control::Error {
                    code: "policy_denied".into(),
                    message: "Target not authorized".into(),
                },
            )
            .await;
        }
        if open.target == "svc:agent"
            && let Some(path) = &self.context
        {
            let mut local = UnixStream::connect(path).await?;
            write_json(&mut stream, &Control::Opened).await?;
            tokio::io::copy_bidirectional(&mut stream, &mut local).await?;
            return Ok(());
        }
        let port = if open.target == "svc:agent" {
            self.agent_port
        } else {
            open.target
                .strip_prefix("tcp://127.0.0.1:")
                .and_then(|p| p.parse().ok())
        };
        let Some(port) = port else { return Ok(()) };
        let Ok(Ok(mut local)) = timeout(
            Duration::from_secs(10),
            TcpStream::connect(("127.0.0.1", port)),
        )
        .await
        else {
            return write_json(
                &mut stream,
                &Control::Error {
                    code: "refused".into(),
                    message: "Local service unavailable".into(),
                },
            )
            .await;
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
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Offer {
    run_id: Uuid,
    node_id: Uuid,
    lease_seconds: u64,
    grant: Value,
    #[serde(flatten)]
    keys: PublicKeySet,
}
#[derive(Deserialize)]
#[serde(untagged)]
enum Request {
    Dial { relay: String },
    Publish(Registration),
}
struct Node {
    published: std::sync::atomic::AtomicBool,
    client: reqwest::Client,
    base: String,
    token: String,
    run_id: Uuid,
    id: Uuid,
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
            Request::Dial { relay } => return super::sandbox_client::dial(control, &relay).await,
            Request::Publish(value) => value,
        };
        let _permit = publisher
            .try_acquire()
            .map_err(|_| "Another publication is active")?;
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
                return Err("Context must be isolated".into());
            }
            targets.push("svc:agent:context".into());
        }
        let (mut read, mut write) = control.split();
        let mut sessions = JoinSet::new();
        let result = tokio::select! {
            _=read.read_u8()=>Ok(()),
            result=self.renew(&mut write,&mut sessions,&registration,&targets)=>result,
        };
        sessions.shutdown().await;
        let _ = self
            .post("release", &json!({"nodeId":self.id}))
            .send()
            .await;
        self.published
            .store(false, std::sync::atomic::Ordering::Relaxed);
        result
    }
    async fn renew(
        &self,
        control: &mut tokio::net::unix::WriteHalf<'_>,
        sessions: &mut JoinSet<String>,
        registration: &Registration,
        targets: &[String],
    ) -> Result<(), String> {
        let mut lease = Instant::now() + Duration::from_secs(15);
        let mut previous: Option<String> = None;
        loop {
            let mut body = json!({"nodeId":self.id,"targets":targets});
            if let Some(pipe_id) = previous.as_ref() {
                body.as_object_mut()
                    .ok_or("Invalid registration")?
                    .insert("previousPipeId".into(), json!(pipe_id));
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
                || offer.node_id != self.id
                || !(10..=300).contains(&offer.lease_seconds)
            {
                return Err("Wrong Sandbox assignment".into());
            }
            self.published
                .store(true, std::sync::atomic::Ordering::Relaxed);
            lease = start + Duration::from_secs(offer.lease_seconds);
            let wake = parse_pipe_wake_payload(&offer.grant)?;
            let id = if registration.context {
                format!("context:{}:{}:{}", self.run_id, self.id, wake.pipe_id)
            } else {
                format!("sandbox:{}:{}", self.run_id, self.id)
            };
            let ctx = NodeContext::new(NodeContextOptions {
                kind: NodeKind::Sandbox,
                desktop_version: None,
                keys: TicketKeys::from_static(parse_key_set(&offer.keys)),
                directories: Arc::new(DirectoryBrowser::new("/".into())),
                node_id: Some(id),
            });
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
                    targets.to_vec()
                },
                context: registration
                    .context
                    .then(|| format!("/tmp/okou-context-{}.sock", self.run_id)),
                agent_port: registration.agent_port,
            };
            let first = previous.is_none();
            previous = Some(wake.pipe_id);
            while sessions.try_join_next().is_some() {}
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
                write_json(control, &json!({"runId":self.run_id,"targets":targets}))
                    .await
                    .map_err(|_| "Publisher closed")?;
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
        published: std::sync::atomic::AtomicBool::new(false),
        client,
        base,
        token,
        run_id,
        id: Uuid::new_v4(),
    };
    let path = format!("/tmp/okou-node-{run_id}.sock");
    let listener = UnixListener::bind(&path).map_err(|_| "Cannot bind Run socket")?;
    let mut stdout = tokio::io::stdout();
    stdout.write_u8(1).await.map_err(|_| "Guest closed")?;
    stdout.flush().await.map_err(|_| "Guest closed")?;
    let mut stdin = tokio::io::stdin();
    let node = Arc::new(node);
    let mut clients = JoinSet::new();
    let publisher = Arc::new(tokio::sync::Semaphore::new(1));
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
    clients.shutdown().await;
    // The Guest also closes stdin when the CLI loses its process group.
    if node.published.load(std::sync::atomic::Ordering::Relaxed) {
        let _ = node
            .post("release", &json!({"nodeId":node.id}))
            .send()
            .await;
    }
    let _ = tokio::fs::remove_file(&path).await;
    Ok(())
}
