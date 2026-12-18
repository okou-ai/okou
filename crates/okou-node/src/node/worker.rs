//! The supervisor keeps presence, ticket admission, tunnels, TCP and PTYs.
//! A service stream pins exactly one generation until its last byte. No
//! listener, host token, registration or stream replay in a worker.
use super::{
    context::{NodeContext, NodeContextOptions, NodeKind, WorkerCaches},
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
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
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
    // Optional for static key sources and pre-change PROTOCOL=1 supervisors
    // during live updates; retire omission compatibility when bumping PROTOCOL.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    keys_url: Option<String>,
}

struct WorkerState {
    directories: Arc<DirectoryBrowser>,
    caches: WorkerCaches,
    keys: tokio::sync::Mutex<Option<(String, Arc<TicketKeys>)>>,
}

impl WorkerState {
    fn new(directories: Arc<DirectoryBrowser>) -> Arc<Self> {
        Arc::new(Self {
            directories,
            caches: WorkerCaches::default(),
            keys: tokio::sync::Mutex::new(None),
        })
    }

    async fn ticket_keys(
        &self,
        keys_url: Option<String>,
        keys: HashMap<String, Vec<u8>>,
    ) -> Arc<TicketKeys> {
        let Some(url) = keys_url else {
            return TicketKeys::from_static(keys);
        };
        let cached = {
            let mut slot = self.keys.lock().await;
            match slot.as_ref() {
                Some((existing, cached)) if *existing == url => cached.clone(),
                _ => {
                    let fresh = TicketKeys::from_keys_url(url.clone(), keys);
                    *slot = Some((url, fresh.clone()));
                    return fresh;
                }
            }
        };
        cached.sync_unfetched(keys).await;
        cached
    }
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
        let mut command = Command::new(path);
        // A hot-swapped worker runs outside the signed application. Keep
        // its exec PATH on the resident host's helpers until restart.
        #[cfg(target_os = "macos")]
        if let Ok(dir) = crate::doctor::mac::helpers() {
            command.env("OKOU_NODE_WORKER_HELPERS", dir);
        }
        let mut child = command
            .arg("worker")
            .stdin(Stdio::from(OwnedFd::from(child_socket)))
            .stdout(Stdio::null())
            .env_remove("OKOU_NODE_TOKEN")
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

    pub(super) async fn open(
        &self,
        ctx: &NodeContext,
        scope: &str,
        link: LinkKind,
    ) -> io::Result<tokio_util::compat::Compat<yamux::Stream>> {
        let managed = match &link {
            LinkKind::WebRtc { managed }
            | LinkKind::Relay { managed, .. }
            | LinkKind::Iroh { managed, .. } => managed.clone(),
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
            keys_url: ctx.keys.keys_url().map(str::to_owned),
        };
        let mut stream = self
            .mux
            .open_stream(OPEN_STREAM_TIMEOUT)
            .await
            .map_err(|_| io::Error::other("Worker unavailable"))?;
        write_json(&mut stream, &Some(request)).await?;
        Ok(stream)
    }
}

pub(super) async fn forward(
    io: impl AsyncRead + AsyncWrite + Unpin,
    channel: impl AsyncRead + AsyncWrite + Unpin,
) -> io::Result<()> {
    let (mut input, output) = tokio::io::split(io);
    exchange(output, channel, async |writer| {
        tokio::io::copy(&mut input, writer).await?;
        Ok(())
    })
    .await
}

// A single HTTP response (including exec upgrades) ends the stream.
// A client may keep its input open while waiting for that EOF.
async fn exchange<W: AsyncRead + AsyncWrite + Unpin>(
    mut output: impl AsyncWrite + Unpin,
    channel: W,
    copy_input: impl AsyncFnOnce(&mut tokio::io::WriteHalf<W>) -> io::Result<()>,
) -> io::Result<()> {
    let (mut reader, mut writer) = tokio::io::split(channel);
    let send = async {
        copy_input(&mut writer).await?;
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

pub(super) async fn forward_quic_exec(
    stream: super::iroh::stream::IrohBiStream,
    channel: impl AsyncRead + AsyncWrite + Unpin,
) -> io::Result<()> {
    // A cancelled bidirectional RPC sends STOP_SENDING even if stdin is
    // backpressured. A FIN on stdin alone must still drain to the worker.
    let stopped = stream.send_finished();
    tokio::select! {
        biased;
        result = forward(stream, channel) => result,
        () = stopped => Err(io::ErrorKind::ConnectionReset.into()),
    }
}

// Only Yamux 0.14 registers a reset waker on a zero-capacity read.
// ForwardStream distinguishes a reset from a normal FIN.
pub(super) async fn forward_yamux_exec(
    stream: super::session::ForwardStream,
    channel: impl AsyncRead + AsyncWrite + Unpin,
) -> io::Result<()> {
    let (mut input, output) = tokio::io::split(stream);
    exchange(output, channel, async |writer| {
        let mut buf = Vec::with_capacity(8192);
        while input.read_buf(&mut buf).await? != 0 {
            tokio::select! {
                biased;
                result = writer.write_all(&buf) => result?,
                Err(err) = input.read(&mut []) => return Err(err),
            }
            buf.clear();
        }
        Ok(())
    })
    .await
}

pub async fn run() -> io::Result<()> {
    let socket = Socket::from(std::io::stdin().as_fd().try_clone_to_owned()?);
    socket.set_nonblocking(true)?;
    let mut io = UnixStream::from_std(socket)?;
    let (logging, shareable) = read_json(&mut io).await?;
    crate::configure_activity_log(logging, shareable);
    let state = WorkerState::new(Arc::new(DirectoryBrowser::new(
        home_dir().map_err(io::Error::other)?,
    )));
    write_json(&mut io, &(PROTOCOL, NODE_VERSION)).await?;
    let mut config = yamux::Config::default();
    config.set_max_num_streams(CAPACITY);
    let mut connection = yamux::Connection::new(io.compat(), config, yamux::Mode::Server);
    let mut tasks = JoinSet::new();
    loop {
        tokio::select! {
            inbound = poll_fn(|cx| connection.poll_next_inbound(cx)) => {
                let Some(Ok(stream)) = inbound else { break };
                let state = state.clone();
                tasks.spawn(async move {
                    if let Err(error) = handle(stream.compat(), state).await {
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
    state: Arc<WorkerState>,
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
    if let LinkKind::Relay { managed, .. }
    | LinkKind::WebRtc { managed }
    | LinkKind::Iroh { managed, .. } = &mut link
    {
        *managed = request.managed;
    }
    let keys = state.ticket_keys(request.keys_url, request.keys).await;
    let ctx = NodeContext::with_caches(
        NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys,
            directories: state.directories.clone(),
            node_id: Some(request.node_id),
        },
        state.caches.clone(),
    );
    services::serve_tunnel(stream, ctx, scope, link).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
    use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use tokio::io::AsyncReadExt;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn quic_worker_drains_fin_but_cancels_on_reset_while_stalled() {
        use crate::node::iroh::{
            TUNNEL_V3_ALPN,
            endpoint::{IrohEndpointConfig, build_endpoint},
            identity::IrohIdentity,
            stream::IrohBiStream,
        };
        use std::time::Duration;
        let config = IrohEndpointConfig {
            accept_inbound: true,
            bind_addr: Some("127.0.0.1:0".parse().unwrap()),
            ..Default::default()
        };
        let host = build_endpoint(&IrohIdentity::ephemeral(), &config)
            .await
            .unwrap();
        let client = build_endpoint(&IrohIdentity::ephemeral(), &config)
            .await
            .unwrap();
        let (conn, incoming) = tokio::join!(client.connect(host.addr(), TUNNEL_V3_ALPN), async {
            host.accept().await.unwrap().await.unwrap()
        });
        let conn = conn.unwrap();
        for reset in [false, true] {
            let (mut send, mut recv) = conn.open_bi().await.unwrap();
            send.write_all(b"stdin").await.unwrap();
            let (tx, rx) = incoming.accept_bi().await.unwrap();
            let (channel, mut worker) = tokio::io::duplex(1);
            let relay = tokio::spawn(forward_quic_exec(IrohBiStream::new(tx, rx), channel));
            assert_eq!(worker.read_u8().await.unwrap(), b's');
            if reset {
                recv.stop(1u32.into()).unwrap();
                send.reset(1u32.into()).unwrap();
            } else {
                send.finish().unwrap();
                let mut rest = Vec::new();
                worker.read_to_end(&mut rest).await.unwrap();
                assert_eq!(rest, b"tdin");
                worker.write_all(b"1").await.unwrap();
                worker.shutdown().await.unwrap();
                assert_eq!(recv.read_to_end(1).await.unwrap(), b"1");
            }
            let result = timeout(Duration::from_secs(3), relay)
                .await
                .unwrap()
                .unwrap();
            if reset {
                assert_eq!(result.unwrap_err().kind(), io::ErrorKind::ConnectionReset);
            } else {
                result.unwrap();
            }
        }
        conn.close(0u32.into(), b"done");
        client.close().await;
        host.close().await;
    }

    fn sign_worker_ticket(
        seed: &[u8; 32],
        kid: &str,
        node_id: &str,
        scope: &str,
    ) -> (String, Vec<u8>, String) {
        let pair = Ed25519KeyPair::from_seed_unchecked(seed).unwrap();
        let header = serde_json::json!({
            "alg": "EdDSA",
            "typ": super::super::ticket::TICKET_TYPE,
            "kid": kid,
        });
        let payload = serde_json::json!({
            "owner": true,
            "iss": "okou-api",
            "aud": node_id,
            "sub": "org_1:user_1",
            "scope": [scope],
            "exp": super::super::ticket::now_unix() + 300,
            "jti": "worker-test-jti",
        });
        let input = format!(
            "{}.{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&header).unwrap()),
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload).unwrap()),
        );
        let sig = pair.sign(input.as_bytes());
        let ticket = format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig.as_ref()));
        let raw_pub = pair.public_key().as_ref().to_vec();
        let b64_pub = URL_SAFE_NO_PAD.encode(&raw_pub);
        (ticket, raw_pub, b64_pub)
    }

    async fn call_worker(
        state: &Arc<WorkerState>,
        request_json: &serde_json::Value,
        http_request: &str,
    ) -> String {
        let (server, mut client) = tokio::io::duplex(65536);
        let state = state.clone();
        let task = tokio::spawn(async move { handle(server, state).await });
        write_json(&mut client, request_json).await.unwrap();
        client.write_all(http_request.as_bytes()).await.unwrap();
        client.shutdown().await.unwrap();
        let mut response = Vec::new();
        client.read_to_end(&mut response).await.unwrap();
        task.await.unwrap().unwrap();
        String::from_utf8(response).unwrap()
    }

    async fn call_via_supervisor(worker: &Worker, ctx: &NodeContext, http_request: &str) -> String {
        let (server, mut client) = tokio::io::duplex(65536);
        let channel = worker
            .open(ctx, SCOPE_FS, LinkKind::WebRtc { managed: None })
            .await
            .unwrap();
        let serve = forward(server, channel);
        let exchange = async {
            client.write_all(http_request.as_bytes()).await.unwrap();
            client.shutdown().await.unwrap();
            let mut response = Vec::new();
            client.read_to_end(&mut response).await.unwrap();
            String::from_utf8(response).unwrap()
        };
        let (res, response) = tokio::join!(serve, exchange);
        res.unwrap();
        response
    }

    #[tokio::test]
    async fn worker_refreshes_rotated_keys_and_accepts_legacy_requests() {
        let (t1, pk1, pk1_b64) = sign_worker_ticket(&[11u8; 32], "k1", "node-1", SCOPE_FS);
        let (t2, _pk2, pk2_b64) = sign_worker_ticket(&[22u8; 32], "k2", "node-1", SCOPE_FS);
        let initial_body = serde_json::json!({
            "keys": [
                { "kid": "k1", "publicKey": pk1_b64 },
            ]
        })
        .to_string();
        let rotated_body = serde_json::json!({
            "keys": [
                { "kid": "k1", "publicKey": pk1_b64 },
                { "kid": "k2", "publicKey": pk2_b64 },
            ]
        })
        .to_string();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = hits.clone();
        let rotated = Arc::new(AtomicBool::new(false));
        let rotated_srv = rotated.clone();
        let server = tokio::spawn(async move {
            loop {
                let Ok((mut stream, _)) = listener.accept().await else {
                    break;
                };
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf).await;
                hits_srv.fetch_add(1, Ordering::SeqCst);
                let body = if rotated_srv.load(Ordering::SeqCst) {
                    &rotated_body
                } else {
                    &initial_body
                };
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    body.len(),
                    body,
                );
                let _ = stream.write_all(resp.as_bytes()).await;
                let _ = stream.shutdown().await;
            }
        });

        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("alpha.txt"), b"hi").unwrap();
        let directories = Arc::new(DirectoryBrowser::new(dir.path().to_path_buf()));
        let state = WorkerState::new(directories.clone());

        let (local, remote) = UnixStream::pair().unwrap();
        let worker = Worker {
            version: NODE_VERSION.to_owned(),
            mux: MuxClient::new(local, CAPACITY),
        };
        let mut config = yamux::Config::default();
        config.set_max_num_streams(CAPACITY);
        let mut conn = yamux::Connection::new(remote.compat(), config, yamux::Mode::Server);
        let worker_state = state.clone();
        let worker_loop = tokio::spawn(async move {
            let mut tasks = JoinSet::new();
            while let Some(Ok(stream)) = poll_fn(|cx| conn.poll_next_inbound(cx)).await {
                let state = worker_state.clone();
                tasks.spawn(async move {
                    let _ = handle(stream.compat(), state).await;
                });
            }
            while tasks.join_next().await.is_some() {}
        });

        let supervisor_ctx = NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: TicketKeys::from_api(&format!("http://127.0.0.1:{port}")),
            directories,
            node_id: Some("node-1".to_owned()),
        });
        // Warm supervisor key cache via Hello-equivalent ticket verification.
        assert!(supervisor_ctx.verify_ticket(&t1).await.is_ok());
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        let search_req = |ticket: &str| {
            format!(
                "GET /v1/fs/search?workspace={}&q=alpha HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {ticket}\r\nConnection: close\r\n\r\n",
                dir.path().display()
            )
        };

        // 1. Known key from supervisor snapshot verifies in worker without fetching.
        let resp1 = call_via_supervisor(&worker, &supervisor_ctx, &search_req(&t1)).await;
        assert!(resp1.starts_with("HTTP/1.1 200 OK"), "{resp1}");
        assert!(resp1.contains("alpha.txt"), "{resp1}");
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        // 2. Key rotates while tunnel stays open; supervisor still sends stale k1
        //    snapshot plus keys_url, and worker refreshes k2 from the key endpoint.
        rotated.store(true, Ordering::SeqCst);
        let resp2 = call_via_supervisor(&worker, &supervisor_ctx, &search_req(&t2)).await;
        assert!(resp2.starts_with("HTTP/1.1 200 OK"), "{resp2}");
        assert_eq!(hits.load(Ordering::SeqCst), 2);

        // 3. Subsequent stream carrying the supervisor's stale k1 snapshot
        //    must not clobber the worker's fetched k2 key.
        let resp3 = call_via_supervisor(&worker, &supervisor_ctx, &search_req(&t2)).await;
        assert!(resp3.starts_with("HTTP/1.1 200 OK"), "{resp3}");
        assert_eq!(hits.load(Ordering::SeqCst), 2);

        // 4. Legacy supervisor request omitting `keys_url` falls back to static keys.
        let legacy_req = serde_json::json!({
            "scope": SCOPE_FS,
            "link": LinkKind::WebRtc { managed: None },
            "managed": null,
            "node_id": "node-1",
            "keys": { "k1": pk1 },
        });
        let resp4 = call_worker(&state, &legacy_req, &search_req(&t1)).await;
        assert!(resp4.starts_with("HTTP/1.1 200 OK"), "{resp4}");
        let resp5 = call_worker(&state, &legacy_req, &search_req(&t2)).await;
        assert!(resp5.starts_with("HTTP/1.1 401"), "{resp5}");
        assert_eq!(hits.load(Ordering::SeqCst), 2);

        drop(worker);
        worker_loop.await.unwrap();
        server.abort();
    }

    #[tokio::test]
    async fn worker_shares_process_caches_across_streams() {
        let (fs_ticket, pk, _) = sign_worker_ticket(&[33u8; 32], "k1", "node-1", SCOPE_FS);
        let (res_ticket, _, _) = sign_worker_ticket(&[33u8; 32], "k1", "node-1", SCOPE_RESOURCES);
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("initial.txt"), b"ok").unwrap();
        let state = WorkerState::new(Arc::new(DirectoryBrowser::new(dir.path().to_path_buf())));

        let fs_req = serde_json::json!({
            "scope": SCOPE_FS,
            "link": LinkKind::WebRtc { managed: None },
            "managed": null,
            "node_id": "node-1",
            "keys": { "k1": pk },
            "keys_url": null,
        });
        let first = call_worker(
            &state,
            &fs_req,
            &format!(
                "GET /v1/fs/search?workspace={}&q=initial HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {fs_ticket}\r\nConnection: close\r\n\r\n",
                dir.path().display()
            ),
        )
        .await;
        assert!(first.starts_with("HTTP/1.1 200 OK"), "{first}");
        assert!(first.contains("initial.txt"), "{first}");

        // Adding a file immediately must not appear on the next stream while
        // the shared WorkspaceFileIndex entry is still fresh.
        std::fs::write(dir.path().join("added_later.txt"), b"new").unwrap();
        let second = call_worker(
            &state,
            &fs_req,
            &format!(
                "GET /v1/fs/search?workspace={}&q=added_later HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {fs_ticket}\r\nConnection: close\r\n\r\n",
                dir.path().display()
            ),
        )
        .await;
        assert!(second.starts_with("HTTP/1.1 200 OK"), "{second}");
        assert!(!second.contains("added_later.txt"), "{second}");

        // Resources sampling warms the shared Resources cache on WorkerState.
        assert!(!state.caches.resources.is_warm().await);
        let res_req = serde_json::json!({
            "scope": SCOPE_RESOURCES,
            "link": LinkKind::WebRtc { managed: None },
            "managed": null,
            "node_id": "node-1",
            "keys": { "k1": pk },
            "keys_url": null,
        });
        let third = call_worker(
            &state,
            &res_req,
            &format!(
                "GET /v1/resources HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {res_ticket}\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(third.starts_with("HTTP/1.1 200 OK"), "{third}");
        assert!(state.caches.resources.is_warm().await);
    }
}
