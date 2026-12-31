//! Run-owned node. The CLI registers local services over a
//! Unix socket. Thread nodes share a single endpoint for the entire Run.
mod thread;
use super::{
    context::SandboxStop,
    frame::{Control, OpenPayload, read_json, write_json},
    policy::SessionPolicy,
};
use serde::Deserialize;
use serde_json::json;
use std::{
    io,
    os::fd::{AsFd, OwnedFd},
    sync::Arc,
    time::Duration,
};
pub(super) use thread::Services;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, Interest, unix::AsyncFd},
    net::{TcpStream, UnixListener, UnixStream},
    task::JoinSet,
    time::timeout,
};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

/// Close the outbound Guest endpoint even when a dial is cancelled.
pub(super) struct GuestEndpoint(pub(super) iroh::Endpoint);

impl Drop for GuestEndpoint {
    fn drop(&mut self) {
        if !self.0.is_closed() {
            let endpoint = self.0.clone();
            tokio::spawn(async move { endpoint.close().await });
        }
    }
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

impl Services {
    pub(super) async fn serve<S>(
        self: Arc<Self>,
        mut stream: S,
        policy: SessionPolicy,
        owner: Arc<thread::Local>,
        draining: bool,
        now: impl FnOnce() -> u64,
    ) -> io::Result<()>
    where
        S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
    {
        let open: OpenPayload = timeout(Duration::from_secs(10), read_json(&mut stream)).await??;
        if let Err(err) = policy.check_open(draining, now()) {
            return reject(&mut stream, err.code, &err.message).await;
        }
        if !policy.claims().allows(&open.target)
            || open.operation.is_some()
            || open.address.is_some()
            || open.authorization.is_some()
        {
            return reject(&mut stream, "policy_denied", "Target not authorized").await;
        }
        tokio::select! {
            biased;
            _ = owner.cancelled.cancelled() => Ok(()),
            result = self.forward(stream, &owner) => result,
        }
    }

    async fn forward<S>(&self, mut stream: S, owner: &thread::Local) -> io::Result<()>
    where
        S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
    {
        if owner.context {
            let path = format!("/tmp/okou-context-{}.sock", self.run_id());
            let Ok(Ok(mut local)) =
                timeout(Duration::from_secs(10), UnixStream::connect(path)).await
            else {
                return reject(&mut stream, "refused", "Local service unavailable").await;
            };
            write_json(&mut stream, &Control::Opened).await?;
            // Only forward known selectors. Older nodes consume just the first byte.
            let (mut input, mut output) = tokio::io::split(stream);
            let (mut snapshots, mut selector) = local.split();
            let select = async {
                if let Ok(byte @ (0x53 | 0x54 | 0x56)) = input.read_u8().await {
                    selector.write_u8(byte).await?;
                    if byte == 0x54 && matches!(input.read_u8().await, Ok(0x56)) {
                        selector.write_u8(0x56).await?;
                    }
                }
                io::Result::Ok(())
            };
            let send = async {
                tokio::io::copy(&mut snapshots, &mut output).await?;
                output.shutdown().await
            };
            tokio::pin!(send);
            tokio::select! {
                result = &mut send => result?,
                result = select => { result?; send.await?; }
            }
            return Ok(());
        }
        let Some(port) = owner.agent_port else {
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
    Publish(Registration),
}
struct Node {
    shutdown: CancellationToken,
    client: reqwest::Client,
    base: String,
    token: String,
    run_id: Uuid,
    services: Arc<Services>,
}
impl Node {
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
                return super::sandbox_client::dial_v3(
                    control,
                    super::sandbox_client::DialV3Target {
                        endpoint_id,
                        relay_urls,
                        relay_token,
                        direct_addrs,
                    },
                    &self.shutdown,
                )
                .await;
            }
            Request::Publish(value) => value,
        };
        let targets = registration_targets(&registration)?;
        let _permit = publisher
            .try_acquire_many(targets.len() as u32)
            .map_err(|_| "Too many published targets")?;
        let services = &self.services;
        let _owner = services.publish(&registration, &targets)?;
        let receipt = json!({
            "runId": self.run_id,
            "threadId": services.dispatch.chat_thread_id,
            "targets": targets,
        });
        tokio::select! {
            biased;
            _ = services.stopped.cancelled() => return Ok(()),
            result = write_json(&mut control, &receipt) => result.map_err(|_| "Publisher closed")?,
        }
        tokio::select! {
            _ = services.stopped.cancelled() => (),
            _ = control.read_u8() => (),
        }
        Ok(())
    }
}

// A blocking stdin read keeps the runtime alive after accept fails until the
// Guest closes its end. Watch the descriptor directly for both pipes and sockets.
fn guest_control() -> io::Result<AsyncFd<OwnedFd>> {
    let fd = io::stdin().as_fd().try_clone_to_owned()?;
    rustix::io::ioctl_fionbio(&fd, true)?;
    // SAFETY: AsyncFd owns the descriptor for the entire registration.
    Ok(unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE)? })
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
    let services = Services::from_token(run_id, &token).ok_or("Missing Thread assignment")?;
    let node = Node {
        shutdown: CancellationToken::new(),
        client,
        base,
        token,
        run_id,
        services,
    };
    let stdin = guest_control().map_err(|_| "Guest control pipe failed")?;
    let path = format!("/tmp/okou-node-{run_id}.sock");
    let listener = UnixListener::bind(&path).map_err(|_| "Cannot bind Run socket")?;
    let mut stdout = tokio::io::stdout();
    stdout.write_u8(1).await.map_err(|_| "Guest closed")?;
    stdout.flush().await.map_err(|_| "Guest closed")?;
    let node = Arc::new(node);
    let mut clients = JoinSet::new();
    {
        let services = node.services.clone();
        let node = node.clone();
        clients.spawn(async move {
            let _withdraw = services.stopped.clone().drop_guard();
            node.host_thread().await;
        });
    }
    let publisher = Arc::new(tokio::sync::Semaphore::new(32));
    let result = loop {
        tokio::select! {
            read = stdin.async_io(Interest::READABLE, |fd| {
                rustix::io::read(fd, &mut [0_u8]).map_err(Into::into)
            }) => break match read {
                Ok(0) => Ok(()),
                _ => Err("Guest control pipe failed"),
            },
            Some(_) = clients.join_next() => {},
            result = listener.accept(), if clients.len() < 64 => {
                let Ok((control, _)) = result else { break Err("Cannot accept Run connection") };
                let node = node.clone();
                let publisher = publisher.clone();
                clients.spawn(async move {
                    if let Err(message) = node.handle(control, publisher).await {
                        tracing::warn!(%message, "Sandbox connection stopped");
                    }
                });
            }
        }
    };
    node.services.stop(match result {
        Ok(()) => SandboxStop::RunExit,
        Err(_) => SandboxStop::HostFailure,
    });
    node.shutdown.cancel();
    // The Guest can reap us as soon as finalization finishes. Retire the
    // local socket before waiting for remote peers or the unregister response.
    drop(listener);
    let _ = tokio::fs::remove_file(&path).await;
    let _ = timeout(Duration::from_secs(1), async {
        while clients.join_next().await.is_some() {}
    })
    .await;
    clients.shutdown().await;
    result.map_err(String::from)
}

#[cfg(test)]
mod tests {
    use super::*;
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
