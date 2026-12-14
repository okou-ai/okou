//! Run-owned, outbound-only node. The CLI registers local services over a
//! Unix socket. It never handles relay credentials, tickets or Yamux frames.
use super::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::{Control, OpenPayload, read_json, write_json},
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
async fn reject(stream: &mut Compat<yamux::Stream>, code: &str, message: &str) -> io::Result<()> {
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

    #[cfg(test)]
    pub(crate) fn for_test(subject: impl Into<String>, targets: Vec<String>) -> Self {
        Self {
            subject: subject.into(),
            targets,
            agent_port: None,
            context: None,
        }
    }

    pub(super) async fn serve(
        self: Arc<Self>,
        mut stream: Compat<yamux::Stream>,
        policy: SessionPolicy,
        draining: bool,
    ) -> io::Result<()> {
        let open: OpenPayload = timeout(Duration::from_secs(10), read_json(&mut stream)).await??;
        if let Err(err) = policy.authorize_stream(&open.target, draining, now_unix()) {
            return reject(&mut stream, err.code, &err.message).await;
        }
        if open.target == "svc:agent"
            && let Some(path) = &self.context
        {
            let Ok(Ok(mut local)) =
                timeout(Duration::from_secs(10), UnixStream::connect(path)).await
            else {
                return reject(&mut stream, "refused", "Local service unavailable").await;
            };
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
        let targets = registration_targets(&registration)?;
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
            let serve = publication.serve(stream, policy, draining);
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
            owner: false,
            sub: "org_1:user_1".into(),
            scope: vec![scope.into()],
            exp,
            access_exp: None,
            jti: "jti-1".into(),
            loopback_only: false,
            managed_link: None,
        }
    }

    #[tokio::test]
    async fn serve_reports_distinct_errors_for_draining_expired_and_refused_targets() {
        let missing_sock = format!("/tmp/okou-missing-{}.sock", Uuid::new_v4());
        let pub_ctx = Arc::new(Publication {
            subject: "org_1:user_1".into(),
            targets: vec!["svc:agent".into()],
            agent_port: None,
            context: Some(missing_sock),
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
