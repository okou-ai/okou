//! Isolated CLI subcommands (`okou-node iroh { serve, dial, relay }`) for E2E verification.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use clap::Subcommand;
use http_body_util::BodyExt;
use iroh::EndpointId;
use serde_json::json;
use sha2::{Digest, Sha256};
use tokio_util::sync::CancellationToken;

use super::TUNNEL_V3_ALPN;
use super::client::IrohSession;
use super::endpoint::{
    IrohEndpointConfig, build_endpoint, build_endpoint_addr, describe_connection_path,
    endpoint_direct_addrs, wait_relay_online,
};
use super::identity::IrohIdentity;
#[cfg(feature = "dev-relay")]
use super::relay_server::LocalIrohRelay;
use super::server::spawn_server;
use super::stream::serve_local;
use crate::directories::DirectoryBrowser;
use crate::node::context::{NodeContext, NodeContextOptions, NodeKind};
use crate::node::session::MAX_STREAMS;
use crate::node::ticket::TicketKeys;

#[derive(Debug, Subcommand)]
pub enum IrohCommand {
    /// Run a loopback-only standard `iroh-relay` server (optionally with a byte/marker tap).
    /// Available only in `dev-relay` builds.
    #[cfg(feature = "dev-relay")]
    Relay {
        /// Loopback listen address (default: 127.0.0.1:0).
        #[arg(long, default_value = "127.0.0.1:0")]
        listen: SocketAddr,
        /// Optional plaintext marker string to scan across relayed TCP bytes (proves E2EE).
        #[arg(long)]
        tap_marker: Option<String>,
    },
    /// Run an isolated native `iroh` tunnel server.
    Serve {
        /// Node ID verified against tunnel tickets.
        #[arg(long)]
        node_id: String,
        /// Path to `{"keys":[{"kid","publicKey"}]}` JSON file for ticket verification.
        #[arg(long)]
        ticket_keys: PathBuf,
        /// Optional path to persist or load the Ed25519 identity key (ephemeral if omitted).
        #[arg(long)]
        identity: Option<PathBuf>,
        /// Root directory served by `svc:fs` (defaults to current working directory).
        #[arg(long)]
        home: Option<PathBuf>,
        /// Self-hosted `iroh-relay` URLs (repeatable).
        #[arg(long = "relay")]
        relay_urls: Vec<String>,
        /// Optional signed relay auth token (`okr1.`, falls back to `OKOU_IROH_RELAY_TOKEN`).
        #[arg(long = "relay-token")]
        relay_token: Option<String>,
        /// Force relay-only mode by disabling direct IP/UDP transports.
        #[arg(long)]
        relay_only: bool,
        /// Optional explicit UDP bind address (e.g. `127.0.0.1:0`).
        #[arg(long)]
        bind_addr: Option<SocketAddr>,
    },
    /// Dial a target node over native `iroh` QUIC and optionally run meta/exec/throughput checks.
    Dial {
        /// Optional path to load or create the client Ed25519 identity key (ephemeral if omitted).
        #[arg(long)]
        identity: Option<PathBuf>,
        /// Target 64-hex `EndpointId`.
        #[arg(long)]
        endpoint_id: String,
        /// Signed EdDSA node ticket (`okou-node-ticket`) with matching `eid`.
        #[arg(long)]
        ticket: String,
        /// Direct UDP address hints (`IP:PORT`, repeatable).
        #[arg(long = "direct-addr")]
        direct_addrs: Vec<String>,
        /// Self-hosted `iroh-relay` URLs (repeatable).
        #[arg(long = "relay")]
        relay_urls: Vec<String>,
        /// Optional signed relay auth token (`okr1.`, falls back to `OKOU_IROH_RELAY_TOKEN`).
        #[arg(long = "relay-token")]
        relay_token: Option<String>,
        /// Force relay-only mode by disabling direct IP/UDP transports.
        #[arg(long)]
        relay_only: bool,
        /// Wait up to this many milliseconds for a direct path before running checks.
        #[arg(long, default_value_t = 0)]
        wait_direct_ms: u64,
        /// Call `GET /v1/meta` over `svc:meta`.
        #[arg(long)]
        meta: bool,
        /// Execute a shell command over `svc:exec`.
        #[arg(long)]
        exec: Option<String>,
        /// Read a file path over `svc:fs` and print its byte length / SHA-256.
        #[arg(long)]
        read_file: Option<String>,
    },
    /// Dial a target node over native `iroh` QUIC and expose each QUIC bidi stream on a private Unix socket.
    #[cfg(unix)]
    Mux {
        /// Optional path to load or create the client Ed25519 identity key (ephemeral if omitted).
        #[arg(long)]
        identity: Option<PathBuf>,
        /// Target 64-hex `EndpointId`.
        #[arg(long)]
        endpoint_id: String,
        /// Direct UDP address hints (`IP:PORT`, repeatable).
        #[arg(long = "direct-addr")]
        direct_addrs: Vec<String>,
        /// Self-hosted `iroh-relay` URLs (repeatable).
        #[arg(long = "relay")]
        relay_urls: Vec<String>,
        /// Optional signed relay auth token (`okr1.`, falls back to `OKOU_IROH_RELAY_TOKEN`).
        #[arg(long = "relay-token")]
        relay_token: Option<String>,
        /// Force relay-only mode by disabling direct IP/UDP transports.
        #[arg(long)]
        relay_only: bool,
        /// Emit a network sample on stdout once per second after the ready record.
        #[arg(long)]
        watch_network: bool,
    },
}

pub async fn run(command: IrohCommand) -> Result<(), String> {
    match command {
        #[cfg(feature = "dev-relay")]
        IrohCommand::Relay { listen, tap_marker } => run_relay(listen, tap_marker).await,
        IrohCommand::Serve {
            node_id,
            ticket_keys,
            identity,
            home,
            relay_urls,
            relay_token,
            relay_only,
            bind_addr,
        } => {
            run_serve(
                node_id,
                ticket_keys,
                identity,
                home,
                relay_urls,
                relay_token,
                relay_only,
                bind_addr,
            )
            .await
        }
        IrohCommand::Dial {
            identity,
            endpoint_id,
            ticket,
            direct_addrs,
            relay_urls,
            relay_token,
            relay_only,
            wait_direct_ms,
            meta,
            exec,
            read_file,
        } => {
            run_dial(
                identity,
                endpoint_id,
                ticket,
                direct_addrs,
                relay_urls,
                relay_token,
                relay_only,
                wait_direct_ms,
                meta,
                exec,
                read_file,
            )
            .await
        }
        #[cfg(unix)]
        IrohCommand::Mux {
            identity,
            endpoint_id,
            direct_addrs,
            relay_urls,
            relay_token,
            relay_only,
            watch_network,
        } => {
            run_mux(
                identity,
                endpoint_id,
                direct_addrs,
                relay_urls,
                relay_token,
                relay_only,
                watch_network,
            )
            .await
        }
    }
}

#[cfg(feature = "dev-relay")]
async fn run_relay(listen: SocketAddr, tap_marker: Option<String>) -> Result<(), String> {
    let relay = LocalIrohRelay::spawn(listen, tap_marker.map(String::into_bytes)).await?;
    let ready = json!({
        "type": "ready",
        "relayUrl": relay.url(),
        "listenAddr": relay.listen_addr().to_string(),
    });
    println!("{ready}");

    wait_signal_or_stdin_eof(None).await;
    let stats = relay.shutdown().await;
    if let Some(stats) = stats {
        let summary = json!({
            "type": "stats",
            "connections": stats.connections,
            "relayedBytes": stats.relayed_bytes,
            "markerHits": stats.marker_hits,
        });
        println!("{summary}");
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
async fn run_serve(
    node_id: String,
    ticket_keys: PathBuf,
    identity_path: Option<PathBuf>,
    home: Option<PathBuf>,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    relay_only: bool,
    bind_addr: Option<SocketAddr>,
) -> Result<(), String> {
    let identity = match identity_path {
        Some(path) => IrohIdentity::load_or_create(&path)?,
        None => IrohIdentity::ephemeral(),
    };
    let keys = TicketKeys::from_file(&ticket_keys)?;
    let root = match home {
        Some(dir) => dir,
        None => std::env::current_dir().map_err(|err| format!("Failed to read cwd: {err}"))?,
    };
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys,
        directories: Arc::new(DirectoryBrowser::new(root)),
        node_id: Some(node_id.clone()),
    });
    ctx.update_state(|state| {
        state.endpoint_id = Some(identity.endpoint_id_hex());
    });

    let relay_token = resolve_relay_token(relay_token);
    let endpoint = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            relay_urls: relay_urls.clone(),
            relay_auth_token: relay_token,
            relay_only,
            bind_addr,
            accept_inbound: true,
        },
    )
    .await?;

    if !relay_urls.is_empty() {
        let _ = wait_relay_online(&endpoint, Duration::from_secs(5)).await;
    }

    let shutdown = CancellationToken::new();
    let server = spawn_server(endpoint.clone(), ctx.clone(), shutdown.clone());

    let direct_addrs = endpoint_direct_addrs(&endpoint).await;
    let ready = json!({
        "type": "ready",
        "nodeId": node_id,
        "endpointId": identity.endpoint_id_hex(),
        "directAddrs": direct_addrs,
        "relayUrls": relay_urls,
    });
    println!("{ready}");

    wait_signal_or_stdin_eof(None).await;
    shutdown.cancel();
    server.shutdown().await;
    ctx.shutdown();
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    Ok(())
}

fn resolve_relay_token(explicit: Option<String>) -> Option<String> {
    explicit
        .filter(|value| !value.trim().is_empty())
        .or_else(|| {
            std::env::var("OKOU_IROH_RELAY_TOKEN")
                .ok()
                .filter(|value| !value.trim().is_empty())
        })
}

fn load_client_identity(identity_path: Option<PathBuf>) -> Result<IrohIdentity, String> {
    if let Some(path) = identity_path {
        return IrohIdentity::load_or_create(&path);
    }
    Ok(IrohIdentity::ephemeral())
}

#[allow(clippy::too_many_arguments)]
async fn run_dial(
    identity_path: Option<PathBuf>,
    endpoint_id_hex: String,
    ticket: String,
    direct_addrs: Vec<String>,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    relay_only: bool,
    wait_direct_ms: u64,
    do_meta: bool,
    exec_cmd: Option<String>,
    read_file: Option<String>,
) -> Result<(), String> {
    let target_id = EndpointId::from_str(&endpoint_id_hex)
        .map_err(|err| format!("Invalid target endpoint ID '{endpoint_id_hex}': {err}"))?;
    let identity = load_client_identity(identity_path)?;
    let relay_token = resolve_relay_token(relay_token);
    let endpoint = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            relay_urls: relay_urls.clone(),
            relay_auth_token: relay_token,
            relay_only,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await?;

    let addr = build_endpoint_addr(target_id, &relay_urls, &direct_addrs)?;
    let session = IrohSession::connect(&endpoint, addr, &ticket, "cli").await?;
    let path = if wait_direct_ms > 0 {
        session
            .wait_direct(Duration::from_millis(wait_direct_ms))
            .await
    } else {
        session.path_info()
    };

    let meta_result = if do_meta {
        let (status, body) = session
            .http_request("svc:meta", "GET", "/v1/meta", None, None)
            .await?;
        let parsed: serde_json::Value =
            serde_json::from_slice(&body).unwrap_or_else(|_| json!(String::from_utf8_lossy(&body)));
        Some(json!({ "status": status, "body": parsed }))
    } else {
        None
    };

    let exec_result = if let Some(cmd) = exec_cmd {
        let out = session.exec_script(&cmd).await?;
        Some(json!({
            "exitCode": out.exit_code,
            "stdout": out.stdout,
            "stderr": out.stderr,
        }))
    } else {
        None
    };

    let file_result = if let Some(path_arg) = read_file {
        let started = Instant::now();
        let encoded_path: String =
            url::form_urlencoded::byte_serialize(path_arg.as_bytes()).collect();
        let uri = format!("/v1/fs/read?path={encoded_path}");
        let response = session
            .http_response("svc:fs", "GET", &uri, None, None)
            .await?;
        let (bytes, digest) = download_digest(response).await?;
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let mbps = if elapsed_ms > 0.0 {
            (bytes as f64 * 8.0) / (elapsed_ms * 1000.0)
        } else {
            0.0
        };
        Some(json!({
            "bytes": bytes,
            "sha256": digest,
            "elapsedMs": elapsed_ms,
            "throughputMbps": mbps,
        }))
    } else {
        None
    };

    let output = json!({
        "ok": true,
        "localEndpointId": identity.endpoint_id_hex(),
        "remoteEndpointId": target_id.to_string(),
        "nodeId": session.welcome().node_id,
        "connectMs": session.welcome().connect_ms,
        "path": path,
        "meta": meta_result,
        "exec": exec_result,
        "file": file_result,
    });
    println!("{output}");

    session.close();
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    Ok(())
}

async fn download_digest(
    response: hyper::Response<hyper::body::Incoming>,
) -> Result<(u64, String), String> {
    let status = response.status().as_u16();
    if status != 200 {
        return Err(format!("File download failed with HTTP {status}"));
    }
    let mut body = response.into_body();
    let mut bytes = 0;
    let mut digest = Sha256::new();
    while let Some(frame) = body.frame().await {
        let frame = frame.map_err(|err| format!("Failed reading fs response: {err}"))?;
        if let Ok(data) = frame.into_data() {
            bytes += data.len() as u64;
            digest.update(data);
        }
    }
    Ok((bytes, hex::encode(digest.finalize())))
}

#[cfg(unix)]
async fn run_mux(
    identity_path: Option<PathBuf>,
    endpoint_id_hex: String,
    direct_addrs: Vec<String>,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    relay_only: bool,
    watch_network: bool,
) -> Result<(), String> {
    let target_id = EndpointId::from_str(&endpoint_id_hex)
        .map_err(|err| format!("Invalid target endpoint ID '{endpoint_id_hex}': {err}"))?;
    let identity = load_client_identity(identity_path)?;
    let relay_token = resolve_relay_token(relay_token);
    let endpoint = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            relay_urls: relay_urls.clone(),
            relay_auth_token: relay_token,
            relay_only,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await?;

    let addr = build_endpoint_addr(target_id, &relay_urls, &direct_addrs)?;
    let conn = tokio::time::timeout(
        Duration::from_secs(15),
        endpoint.connect(addr, TUNNEL_V3_ALPN),
    )
    .await
    .map_err(|_| "Timed out connecting to iroh endpoint".to_string())?
    .map_err(|err| format!("Failed connecting to iroh endpoint: {err}"))?;

    let dir =
        tempfile::tempdir().map_err(|err| format!("Cannot create stream directory: {err}"))?;
    let sock_path = dir.path().join("streams.sock");
    let listener = tokio::net::UnixListener::bind(&sock_path)
        .map_err(|err| format!("Cannot bind stream socket: {err}"))?;

    let path_info = describe_connection_path(&conn);
    let ready = json!({
        "type": "ready",
        "streamProtocol": 4,
        "path": sock_path,
        "remoteEndpointId": conn.remote_id().to_string(),
        "transportPath": path_info.transport_path,
        "remoteAddr": path_info.remote_addr,
        "rttMs": path_info.rtt_ms,
    });
    println!("{ready}");

    let (tx, mut rx) = tokio::sync::mpsc::channel(MAX_STREAMS);
    let cancellations = futures_util::stream::poll_fn(|cx| rx.poll_recv(cx));
    tokio::select! {
        () = wait_signal_or_stdin_eof(Some(tx)) => {}
        () = serve_local(&conn,listener,cancellations) => {}
        () = async {
            loop {
                tokio::time::sleep(Duration::from_secs(1)).await;
                println!("{}", super::loopback::network(&endpoint, &conn));
            }
        }, if watch_network => {}
    }
    conn.close(iroh::endpoint::VarInt::from_u32(0), b"mux_closed");
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    Ok(())
}

async fn wait_signal_or_stdin_eof(cancellations: Option<tokio::sync::mpsc::Sender<u32>>) {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sigterm) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sigterm.recv().await;
        } else {
            std::future::pending::<()>().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    let (stdin_tx, stdin_rx) = tokio::sync::oneshot::channel::<()>();
    std::thread::spawn(move || {
        use std::io::Read;
        let mut stdin = std::io::stdin().lock();
        if let Some(tx) = cancellations {
            let mut id = [0u8; 4];
            while stdin.read_exact(&mut id).is_ok() {
                if tx.blocking_send(u32::from_be_bytes(id)).is_err() {
                    break;
                }
            }
        } else {
            let _ = std::io::copy(&mut stdin, &mut std::io::sink());
        }
        let _ = stdin_tx.send(());
    });
    let stdin_eof = async move {
        let _ = stdin_rx.await;
    };

    tokio::select! {
        () = ctrl_c => {},
        () = terminate => {},
        () = stdin_eof => {},
    }
}

#[cfg(test)]
mod tests {
    use super::download_digest;
    use http_body_util::Empty;
    use hyper::client::conn::http1;
    use hyper_util::rt::TokioIo;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn download_rejects_truncated_responses() -> Result<(), Box<dyn std::error::Error>> {
        for partial in [
            "Content-Length: 4\r\n\r\nabc",
            "Transfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n",
        ] {
            let (client, mut server) = tokio::io::duplex(1024);
            let (mut sender, connection) = http1::handshake(TokioIo::new(client)).await?;
            tokio::spawn(connection);
            let reply = async {
                let mut buf = [0; 1024];
                assert!(server.read(&mut buf).await? > 0);
                server
                    .write_all(format!("HTTP/1.1 200 OK\r\n{partial}").as_bytes())
                    .await?;
                server.shutdown().await
            };
            let request = hyper::Request::new(Empty::<bytes::Bytes>::new());
            let (written, response) = tokio::join!(reply, sender.send_request(request));
            written?;
            assert!(download_digest(response?).await.is_err());
        }
        Ok(())
    }
}
