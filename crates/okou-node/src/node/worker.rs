//! The supervisor keeps presence, ticket admission, tunnels, TCP and PTYs.
//! A service stream pins exactly one generation until its last byte. No
//! listener, host token, registration or stream replay in a worker.
use super::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::{read_json, write_json},
    mux::{MuxClient, OPEN_STREAM_TIMEOUT},
    services,
    session::LinkKind,
    ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_RESOURCES, TicketKeys},
};
use crate::{
    config::{NODE_VERSION, home_dir},
    directories::DirectoryBrowser,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    future::poll_fn,
    io,
    os::fd::{AsFd, OwnedFd},
    os::unix::net::UnixStream as Socket,
    path::Path,
    process::Stdio,
    sync::Arc,
};
use tokio::{
    io::{AsyncRead, AsyncWrite, AsyncWriteExt},
    net::UnixStream,
    process::Command,
    task::JoinSet,
    time::timeout,
};
use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

const PROTOCOL: u32 = 1;
const CAPACITY: usize = 512;

#[derive(Serialize, Deserialize)]
struct Request {
    scope: String,
    link: LinkKind,
    // Never serialize this binding in the public resources response.
    managed: Option<String>,
    node_id: String,
    keys: HashMap<String, Vec<u8>>,
}

pub struct Worker {
    pub version: String,
    mux: MuxClient,
}

impl Worker {
    pub async fn start(path: &Path, expected: &str) -> io::Result<Arc<Self>> {
        let (socket, child_socket) = Socket::pair()?;
        socket.set_nonblocking(true)?;
        let mut io = UnixStream::from_std(socket)?;
        let mut child = Command::new(path)
            .arg("worker")
            .stdin(Stdio::from(OwnedFd::from(child_socket)))
            .stdout(Stdio::null())
            .env_remove("OKOU_NODE_TOKEN")
            .env_remove("OKOU_GATEWAY_TOKEN")
            .kill_on_drop(true)
            .spawn()?;
        let mux = timeout(OPEN_STREAM_TIMEOUT, async {
            write_json(&mut io, &crate::activity_log::options()).await?;
            let (protocol, version): (u32, String) = read_json(&mut io).await?;
            if protocol != PROTOCOL || version != expected {
                return Err(io::Error::other("Incompatible node worker"));
            }
            let mux = MuxClient::new(io, CAPACITY);
            let mut probe = mux
                .open_stream(OPEN_STREAM_TIMEOUT)
                .await
                .map_err(|_| io::Error::other("Worker not responding"))?;
            write_json(&mut probe, &Option::<Request>::None).await?;
            if read_json::<String>(&mut probe).await? != expected {
                return Err(io::Error::other("Worker probe failed"));
            }
            Ok(mux)
        })
        .await??;
        // Closing the last generation reference closes the socket. Reap
        // independently so detached scripts can finish after their relay.
        tokio::spawn(async move {
            match child.wait().await {
                Ok(status) if status.success() => {}
                result => tracing::warn!(?result, "Node worker exited unexpectedly"),
            }
        });
        Ok(Arc::new(Self {
            version: expected.into(),
            mux,
        }))
    }

    pub(crate) async fn replacement(
        &self,
        candidate: impl Future<Output = Arc<Self>>,
    ) -> Option<Arc<Self>> {
        tokio::select! {
            _ = self.mux.closed() => None,
            worker = candidate => Some(worker),
        }
    }

    pub(super) async fn serve<S>(
        &self,
        mut io: S,
        ctx: &NodeContext,
        scope: &str,
        link: LinkKind,
    ) -> io::Result<()>
    where
        S: AsyncRead + AsyncWrite + Unpin,
    {
        let managed = match &link {
            LinkKind::WebRtc { managed } | LinkKind::Relay { managed, .. } => managed.clone(),
            LinkKind::Loopback => None,
            LinkKind::Sandbox(_) => return Err(io::Error::other("Unexpected sandbox stream")),
        };
        let request = Request {
            scope: scope.to_owned(),
            link,
            managed,
            node_id: ctx
                .node_id()
                .ok_or_else(|| io::Error::other("Node offline"))?,
            keys: ctx.keys.snapshot().await,
        };
        let mut stream = self
            .mux
            .open_stream(OPEN_STREAM_TIMEOUT)
            .await
            .map_err(|_| io::Error::other("Worker unavailable"))?;
        write_json(&mut stream, &Some(request)).await?;
        // A single HTTP response (including exec upgrades) ends the stream.
        // A client may keep its input open while waiting for that EOF.
        let (mut input, mut output) = tokio::io::split(&mut io);
        let (mut reader, mut writer) = tokio::io::split(stream);
        let send = async {
            tokio::io::copy(&mut input, &mut writer).await?;
            writer.shutdown().await
        };
        let receive = async {
            tokio::io::copy(&mut reader, &mut output).await?;
            output.shutdown().await
        };
        tokio::pin!(receive);
        tokio::select! {
            result = send => { result?; receive.await }
            result = &mut receive => result,
        }
    }
}

pub async fn run() -> io::Result<()> {
    let socket = Socket::from(std::io::stdin().as_fd().try_clone_to_owned()?);
    socket.set_nonblocking(true)?;
    let mut io = UnixStream::from_std(socket)?;
    let (logging, shareable) = read_json(&mut io).await?;
    crate::configure_activity_log(logging, shareable);
    let directories = Arc::new(DirectoryBrowser::new(home_dir().map_err(io::Error::other)?));
    write_json(&mut io, &(PROTOCOL, NODE_VERSION)).await?;
    let mut config = yamux::Config::default();
    config.set_max_num_streams(CAPACITY);
    let mut connection = yamux::Connection::new(io.compat(), config, yamux::Mode::Server);
    let mut tasks = JoinSet::new();
    loop {
        tokio::select! {
            inbound = poll_fn(|cx| connection.poll_next_inbound(cx)) => {
                let Some(Ok(stream)) = inbound else { break };
                let directories = directories.clone();
                tasks.spawn(async move {
                    if let Err(error) = handle(stream.compat(), directories).await {
                        tracing::warn!(%error, "Worker stream failed");
                    }
                });
            }
            _ = tasks.join_next(), if !tasks.is_empty() => {}
        }
    }
    drop(connection);
    while tasks.join_next().await.is_some() {}
    super::exec_job::wait_for_jobs().await;
    Ok(())
}

async fn handle(
    mut stream: impl AsyncRead + AsyncWrite + Unpin + Send + 'static,
    directories: Arc<DirectoryBrowser>,
) -> io::Result<()> {
    let Some(request) = read_json::<Option<Request>>(&mut stream).await? else {
        return write_json(&mut stream, &NODE_VERSION).await;
    };
    let scope = match request.scope.as_str() {
        SCOPE_FS => SCOPE_FS,
        SCOPE_EXEC => SCOPE_EXEC,
        SCOPE_RESOURCES => SCOPE_RESOURCES,
        _ => return Err(io::Error::other("Invalid worker scope")),
    };
    let mut link = request.link;
    if let LinkKind::Relay { managed, .. } | LinkKind::WebRtc { managed } = &mut link {
        *managed = request.managed;
    }
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: TicketKeys::from_static(request.keys),
        directories,
        node_id: Some(request.node_id),
    });
    services::serve_tunnel(stream, ctx, scope, link).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn lost_worker_interrupts_stalled_release_check() {
        let (local, remote) = UnixStream::pair().unwrap();
        let worker = Worker {
            version: NODE_VERSION.to_owned(),
            mux: MuxClient::new(local, CAPACITY),
        };
        let stalled = async move {
            drop(remote);
            std::future::pending().await
        };
        assert!(
            timeout(
                std::time::Duration::from_secs(2),
                worker.replacement(stalled)
            )
            .await
            .unwrap()
            .is_none()
        );
    }
}
