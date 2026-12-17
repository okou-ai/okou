//! Isolated CLI subcommands (`okou-node iroh { serve, dial, relay }`) for E2E verification.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use clap::Subcommand;
use iroh::EndpointId;
use serde_json::json;
use tokio::io::AsyncReadExt;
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
use super::stream::IrohBiStream;
use crate::directories::DirectoryBrowser;
use crate::node::bridge::{BridgeConfig, LocalBridge};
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
    /// Run an isolated native `iroh` tunnel server (+ optional local WT/WS bridge).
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
        /// Additional allowed browser Origins for the local bridge (repeatable).
        #[arg(long = "bridge-origin")]
        bridge_origins: Vec<String>,
        /// Disable the local 127.0.0.1 WT/WS bridge.
        #[arg(long)]
        no_bridge: bool,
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
            bridge_origins,
            no_bridge,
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
                bridge_origins,
                no_bridge,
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
        } => {
            run_mux(
                identity,
                endpoint_id,
                direct_addrs,
                relay_urls,
                relay_token,
                relay_only,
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

    wait_signal_or_stdin_eof().await;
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
    bridge_origins: Vec<String>,
    no_bridge: bool,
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
        keys: keys.clone(),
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

    let bridge = if no_bridge {
        None
    } else {
        let config = BridgeConfig {
            extra_allowed_origins: bridge_origins,
            ..Default::default()
        };
        Some(
            LocalBridge::start(
                identity.clone(),
                endpoint.clone(),
                keys,
                config,
                shutdown.clone(),
            )
            .await?,
        )
    };

    let direct_addrs = endpoint_direct_addrs(&endpoint);
    let ready = json!({
        "type": "ready",
        "nodeId": node_id,
        "endpointId": identity.endpoint_id_hex(),
        "directAddrs": direct_addrs,
        "relayUrls": relay_urls,
        "localBridge": bridge.as_ref().map(LocalBridge::signed_descriptor),
    });
    println!("{ready}");

    wait_signal_or_stdin_eof().await;
    shutdown.cancel();
    if let Some(bridge) = bridge {
        bridge.shutdown().await;
    }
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

    if !relay_urls.is_empty() {
        let _ = wait_relay_online(&endpoint, Duration::from_secs(5)).await;
    }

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
            .http_request("svc:meta", "GET", "/v1/meta", &ticket, None, None)
            .await?;
        let parsed: serde_json::Value =
            serde_json::from_slice(&body).unwrap_or_else(|_| json!(String::from_utf8_lossy(&body)));
        Some(json!({ "status": status, "body": parsed }))
    } else {
        None
    };

    let exec_result = if let Some(cmd) = exec_cmd {
        let out = session.exec_script(&ticket, &cmd).await?;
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
        let mut pending = session
            .open_target_pipelined(&crate::node::frame::OpenPayload {
                target: "svc:fs".to_string(),
                pair_id: None,
                operation: None,
                address: None,
                reason: None,
                thread_id: None,
                thread_title: None,
            })
            .await?;
        let req = format!(
            "GET {uri} HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {ticket}\r\nConnection: close\r\n\r\n"
        );
        let write_result = async {
            pending.write_all(req.as_bytes()).await?;
            pending.shutdown().await
        }
        .await;
        let mut stream = match write_result {
            Ok(()) => pending.finish_open().await?,
            Err(write_err) => {
                let _ = pending.finish_open().await?;
                return Err(write_err);
            }
        };
        let mut raw = Vec::new();
        stream
            .read_to_end(&mut raw)
            .await
            .map_err(|err| format!("Failed reading fs response: {err}"))?;
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let split = raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .ok_or_else(|| "Malformed fs HTTP response".to_string())?;
        let body = raw.get(split + 4..).unwrap_or_default();
        let mbps = if elapsed_ms > 0.0 {
            (body.len() as f64 * 8.0) / (elapsed_ms * 1000.0)
        } else {
            0.0
        };
        use sha2::{Digest, Sha256};
        let digest = hex::encode(Sha256::digest(body));
        Some(json!({
            "bytes": body.len(),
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

#[cfg(unix)]
async fn run_mux(
    identity_path: Option<PathBuf>,
    endpoint_id_hex: String,
    direct_addrs: Vec<String>,
    relay_urls: Vec<String>,
    relay_token: Option<String>,
    relay_only: bool,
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

    if !relay_urls.is_empty() {
        let _ = wait_relay_online(&endpoint, Duration::from_secs(5)).await;
    }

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
        "path": sock_path,
        "remoteEndpointId": conn.remote_id().to_string(),
        "transportPath": path_info.transport_path,
        "remoteAddr": path_info.remote_addr,
        "rttMs": path_info.rtt_ms,
    });
    println!("{ready}");

    let mut streams = tokio::task::JoinSet::new();
    let stop = wait_signal_or_stdin_eof();
    tokio::pin!(stop);
    loop {
        tokio::select! {
            () = &mut stop => break,
            _ = conn.closed() => break,
            Some(_) = streams.join_next() => {},
            accepted = listener.accept(), if streams.len() <= MAX_STREAMS => {
                let Ok((mut local, _)) = accepted else { break; };
                let Ok((send, recv)) = conn.open_bi().await else { break; };
                let mut remote = IrohBiStream::new(send, recv);
                streams.spawn(async move {
                    let _ = tokio::io::copy_bidirectional(&mut local, &mut remote).await;
                });
            }
        }
    }

    streams.shutdown().await;
    conn.close(iroh::endpoint::VarInt::from_u32(0), b"mux_closed");
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.close()).await;
    Ok(())
}

async fn wait_signal_or_stdin_eof() {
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
        let mut buf = [0u8; 256];
        loop {
            match stdin.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(_) => {}
            }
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
