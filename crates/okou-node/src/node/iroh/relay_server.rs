//! Loopback-only standard `iroh-relay` server and TCP tap for relay/E2EE verification.

use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use iroh_relay::server::{RelayConfig, RelayUrls, Server, ServerConfig};
use serde::Serialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

/// Snapshot of bytes and plaintext-marker hits observed by [`LoopbackTcpTap`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TapStats {
    pub connections: u64,
    pub relayed_bytes: u64,
    pub marker_hits: u64,
}

/// Transparent loopback TCP tap that counts relayed bytes and scans for plaintext markers.
pub struct LoopbackTcpTap {
    listen_addr: SocketAddr,
    stats: Arc<TapCounters>,
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

struct TapCounters {
    connections: AtomicU64,
    relayed_bytes: AtomicU64,
    marker_hits: AtomicU64,
}

impl LoopbackTcpTap {
    /// Spawns a loopback-only TCP tap forwarding to `upstream`.
    pub async fn spawn(
        bind_addr: SocketAddr,
        upstream: SocketAddr,
        marker: Option<Vec<u8>>,
    ) -> Result<Self, String> {
        if !bind_addr.ip().is_loopback() || !upstream.ip().is_loopback() {
            return Err("LoopbackTcpTap refuses non-loopback addresses".to_string());
        }
        let listener = TcpListener::bind(bind_addr)
            .await
            .map_err(|err| format!("Failed to bind tap listener {bind_addr}: {err}"))?;
        let listen_addr = listener
            .local_addr()
            .map_err(|err| format!("Failed to read tap local address: {err}"))?;
        let stats = Arc::new(TapCounters {
            connections: AtomicU64::new(0),
            relayed_bytes: AtomicU64::new(0),
            marker_hits: AtomicU64::new(0),
        });
        let cancel = CancellationToken::new();
        let loop_cancel = cancel.clone();
        let loop_stats = stats.clone();
        let marker = Arc::new(marker.filter(|m| !m.is_empty()));

        let task = tokio::spawn(async move {
            loop {
                let accepted = tokio::select! {
                    _ = loop_cancel.cancelled() => break,
                    res = listener.accept() => res,
                };
                let Ok((client, _)) = accepted else {
                    break;
                };
                loop_stats.connections.fetch_add(1, Ordering::Relaxed);
                let stats_conn = loop_stats.clone();
                let marker_conn = marker.clone();
                tokio::spawn(async move {
                    let Ok(server) = TcpStream::connect(upstream).await else {
                        return;
                    };
                    let (cr, cw) = client.into_split();
                    let (sr, sw) = server.into_split();
                    let a = pump_and_scan(cr, sw, stats_conn.clone(), marker_conn.clone());
                    let b = pump_and_scan(sr, cw, stats_conn, marker_conn);
                    let _ = tokio::join!(a, b);
                });
            }
        });

        Ok(Self {
            listen_addr,
            stats,
            cancel,
            task,
        })
    }

    pub fn listen_addr(&self) -> SocketAddr {
        self.listen_addr
    }

    pub fn stats(&self) -> TapStats {
        TapStats {
            connections: self.stats.connections.load(Ordering::Relaxed),
            relayed_bytes: self.stats.relayed_bytes.load(Ordering::Relaxed),
            marker_hits: self.stats.marker_hits.load(Ordering::Relaxed),
        }
    }

    pub async fn shutdown(self) -> TapStats {
        let stats = self.stats;
        self.cancel.cancel();
        let _ = self.task.await;
        TapStats {
            connections: stats.connections.load(Ordering::Relaxed),
            relayed_bytes: stats.relayed_bytes.load(Ordering::Relaxed),
            marker_hits: stats.marker_hits.load(Ordering::Relaxed),
        }
    }
}

async fn pump_and_scan(
    mut reader: tokio::net::tcp::OwnedReadHalf,
    mut writer: tokio::net::tcp::OwnedWriteHalf,
    stats: Arc<TapCounters>,
    marker: Arc<Option<Vec<u8>>>,
) {
    let mut buf = [0u8; 16 * 1024];
    let mut tail: Vec<u8> = Vec::new();
    while let Ok(n) = reader.read(&mut buf).await {
        if n == 0 {
            let _ = writer.shutdown().await;
            break;
        }
        let Some(chunk) = buf.get(..n) else {
            break;
        };
        stats.relayed_bytes.fetch_add(n as u64, Ordering::Relaxed);
        if let Some(needle) = marker.as_ref() {
            let hits = scan_with_overlap(&mut tail, chunk, needle);
            if hits > 0 {
                stats.marker_hits.fetch_add(hits, Ordering::Relaxed);
            }
        }
        if writer.write_all(chunk).await.is_err() {
            break;
        }
    }
}

fn scan_with_overlap(tail: &mut Vec<u8>, chunk: &[u8], needle: &[u8]) -> u64 {
    if needle.is_empty() {
        return 0;
    }
    let mut combined = Vec::with_capacity(tail.len() + chunk.len());
    combined.extend_from_slice(tail);
    combined.extend_from_slice(chunk);

    let hits = combined
        .windows(needle.len())
        .filter(|window| *window == needle)
        .count() as u64;

    let keep = needle.len().saturating_sub(1);
    tail.clear();
    if keep > 0 && combined.len() >= keep {
        if let Some(suffix) = combined.get(combined.len() - keep..) {
            tail.extend_from_slice(suffix);
        }
    } else if keep > 0 {
        tail.extend_from_slice(&combined);
    }
    hits
}

/// Loopback-only standard `iroh-relay` server (optionally fronted by [`LoopbackTcpTap`]).
pub struct LocalIrohRelay {
    server: Server,
    tap: Option<LoopbackTcpTap>,
    public_addr: SocketAddr,
}

impl LocalIrohRelay {
    /// Spawns a standard `iroh-relay` server strictly bound to a loopback address.
    ///
    /// When `tap_marker` is `Some`, a [`LoopbackTcpTap`] sits in front of the relay so callers
    /// can prove relay byte traversal and zero plaintext leakage (`marker_hits == 0`).
    pub async fn spawn(bind_addr: SocketAddr, tap_marker: Option<Vec<u8>>) -> Result<Self, String> {
        if !bind_addr.ip().is_loopback() {
            return Err(format!(
                "LocalIrohRelay only binds loopback addresses (got {bind_addr})"
            ));
        }

        let relay_bind = if tap_marker.is_some() {
            SocketAddr::new(bind_addr.ip(), 0)
        } else {
            bind_addr
        };
        let std_listener = std::net::TcpListener::bind(relay_bind).map_err(|err| {
            format!("Failed to bind local iroh-relay listener {relay_bind}: {err}")
        })?;
        let relay_addr = std_listener
            .local_addr()
            .map_err(|err| format!("Failed to inspect relay local addr: {err}"))?;

        let (tap, public_addr) = if let Some(marker) = tap_marker {
            let tap = LoopbackTcpTap::spawn(bind_addr, relay_addr, Some(marker)).await?;
            let addr = tap.listen_addr();
            (Some(tap), addr)
        } else {
            (None, relay_addr)
        };

        let public_url: iroh::RelayUrl = format!("http://{public_addr}")
            .parse()
            .map_err(|err| format!("Invalid local relay URL: {err}"))?;
        let mut relay_cfg = RelayConfig::from_http_listener(std_listener)
            .map_err(|err| format!("Failed to initialize iroh-relay config: {err}"))?;
        relay_cfg.relay_urls = Some(
            RelayUrls::new([public_url])
                .map_err(|err| format!("Invalid local relay URL list: {err}"))?,
        );

        let mut server_cfg = ServerConfig::default();
        server_cfg.relay = Some(relay_cfg);

        let server = Server::spawn(server_cfg)
            .await
            .map_err(|err| format!("Failed to spawn local iroh-relay server: {err}"))?;

        Ok(Self {
            server,
            tap,
            public_addr,
        })
    }

    /// Returns the public HTTP URL (`http://127.0.0.1:<port>`) for configuring `iroh` endpoints.
    pub fn url(&self) -> String {
        format!("http://{}", self.public_addr)
    }

    pub fn listen_addr(&self) -> SocketAddr {
        self.public_addr
    }

    /// Returns live tap statistics when spawned with a marker tap.
    pub fn tap_stats(&self) -> Option<TapStats> {
        self.tap.as_ref().map(LoopbackTcpTap::stats)
    }

    /// Gracefully shuts down the relay and tap, returning final tap stats if enabled.
    pub async fn shutdown(self) -> Option<TapStats> {
        let stats = match self.tap {
            Some(tap) => Some(tap.shutdown().await),
            None => None,
        };
        let _ = self.server.shutdown().await;
        stats
    }
}
