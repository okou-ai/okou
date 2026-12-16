//! Hardened zero-n0 `iroh::Endpoint` construction and path inspection.

use std::net::{IpAddr, SocketAddr};
use std::time::Duration;

use iroh::endpoint::{Connection, QuicTransportConfig, VarInt, presets};
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMap, RelayMode, RelayUrl, TransportAddr};
use serde::Serialize;

use super::TUNNEL_V3_ALPN;
use super::identity::IrohIdentity;

const STREAM_RECEIVE_WINDOW_BYTES: u32 = 8 * 1024 * 1024;
const CONNECTION_RECEIVE_WINDOW_BYTES: u32 = 32 * 1024 * 1024;
const SEND_WINDOW_BYTES: u64 = 32 * 1024 * 1024;
const MAX_CONCURRENT_BIDI_STREAMS: u32 = 256;
const MAX_CONCURRENT_UNI_STREAMS: u32 = 64;
const DATAGRAM_BUFFER_BYTES: usize = 2 * 1024 * 1024;
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(5);
const MAX_IDLE_TIMEOUT_MS: u32 = 30_000;

/// Configuration for building a hardened Okou `iroh::Endpoint`.
#[derive(Debug, Clone, Default)]
pub struct IrohEndpointConfig {
    /// Self-hosted Okou relay URLs (empty means relay disabled; never uses n0 defaults).
    pub relay_urls: Vec<String>,
    /// Disable direct IP/UDP transports so traffic MUST traverse the configured relay.
    pub relay_only: bool,
    /// Optional explicit IP bind address (useful for isolated loopback tests).
    pub bind_addr: Option<SocketAddr>,
    /// Whether this endpoint accepts inbound Okou Tunnel v3 connections.
    pub accept_inbound: bool,
}

/// Snapshot of the currently selected path for an `iroh` QUIC connection.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectionPathInfo {
    /// `"direct"` when selected path is an IP/UDP socket, `"relay"` when relayed, `"unknown"` otherwise.
    pub transport_path: &'static str,
    /// Human-readable remote address (IP:port or relay URL).
    pub remote_addr: String,
    /// Current smoothed RTT in milliseconds.
    pub rtt_ms: u64,
    /// Whether a direct IP path is currently selected.
    pub is_direct: bool,
}

/// Builds the tuned QUIC transport configuration shared by server and client endpoints.
pub fn tuned_quic_config() -> QuicTransportConfig {
    QuicTransportConfig::builder()
        .stream_receive_window(VarInt::from_u32(STREAM_RECEIVE_WINDOW_BYTES))
        .receive_window(VarInt::from_u32(CONNECTION_RECEIVE_WINDOW_BYTES))
        .send_window(SEND_WINDOW_BYTES)
        .max_concurrent_bidi_streams(VarInt::from_u32(MAX_CONCURRENT_BIDI_STREAMS))
        .max_concurrent_uni_streams(VarInt::from_u32(MAX_CONCURRENT_UNI_STREAMS))
        .datagram_receive_buffer_size(Some(DATAGRAM_BUFFER_BYTES))
        .datagram_send_buffer_size(DATAGRAM_BUFFER_BYTES)
        .keep_alive_interval(KEEP_ALIVE_INTERVAL)
        .max_idle_timeout(Some(VarInt::from_u32(MAX_IDLE_TIMEOUT_MS).into()))
        .enable_segmentation_offload(true)
        .build()
}

/// Parses validated relay URLs into an `iroh::RelayMap`.
pub fn parse_relay_map(urls: &[String]) -> Result<Option<RelayMap>, String> {
    if urls.is_empty() {
        return Ok(None);
    }
    let mut parsed = Vec::with_capacity(urls.len());
    for raw in urls {
        let url =
            url::Url::parse(raw).map_err(|err| format!("Invalid iroh relay URL '{raw}': {err}"))?;
        if !matches!(url.scheme(), "https" | "http") {
            return Err(format!(
                "Invalid iroh relay URL scheme '{}' (expected https or http)",
                url.scheme()
            ));
        }
        parsed.push(RelayUrl::from(url));
    }
    Ok(Some(RelayMap::from_iter(parsed)))
}

/// Builds a hardened `iroh::Endpoint` with ZERO n0 relays, ZERO PKARR, ZERO DHT, and ZERO n0 DNS.
pub async fn build_endpoint(
    identity: &IrohIdentity,
    config: &IrohEndpointConfig,
) -> Result<Endpoint, String> {
    let relay_mode = match parse_relay_map(&config.relay_urls)? {
        Some(map) => RelayMode::Custom(map),
        None => {
            if config.relay_only {
                return Err("--iroh-relay-only requires at least one --iroh-relay URL".to_string());
            }
            RelayMode::Disabled
        }
    };

    // `presets::Minimal` configures `aws-lc-rs` TLS with NO n0 relays, NO DNS discovery, NO PKARR.
    let mut builder = Endpoint::builder(presets::Minimal)
        .secret_key(identity.secret_key())
        .clear_address_lookup()
        .relay_mode(relay_mode)
        .transport_config(tuned_quic_config());

    if config.accept_inbound {
        builder = builder.alpns(vec![TUNNEL_V3_ALPN.to_vec()]);
    }

    if config.relay_only {
        builder = builder.clear_ip_transports();
    } else if let Some(bind_addr) = config.bind_addr {
        builder = builder
            .clear_ip_transports()
            .bind_addr(bind_addr)
            .map_err(|err| format!("Invalid iroh bind address {bind_addr}: {err}"))?;
    }

    builder
        .bind()
        .await
        .map_err(|err| format!("Failed to bind iroh endpoint: {err}"))
}

/// Constructs an explicit `EndpointAddr` from verified control-plane hints (no public DHT/PKARR).
pub fn build_endpoint_addr(
    endpoint_id: EndpointId,
    relay_urls: &[String],
    direct_addrs: &[String],
) -> Result<EndpointAddr, String> {
    let mut addrs = Vec::with_capacity(relay_urls.len() + direct_addrs.len());
    for raw in relay_urls {
        let url =
            url::Url::parse(raw).map_err(|err| format!("Invalid relay URL hint '{raw}': {err}"))?;
        addrs.push(TransportAddr::Relay(RelayUrl::from(url)));
    }
    for raw in direct_addrs {
        let sock: SocketAddr = raw
            .parse()
            .map_err(|err| format!("Invalid direct address hint '{raw}': {err}"))?;
        addrs.push(TransportAddr::Ip(sock));
    }
    Ok(EndpointAddr::from_parts(endpoint_id, addrs))
}

/// Collects usable IP socket addresses from a bound `Endpoint` for registration with the Okou API.
pub fn endpoint_direct_addrs(endpoint: &Endpoint) -> Vec<String> {
    let addr = endpoint.addr();
    let mut out = Vec::new();
    for ip_addr in addr.ip_addrs() {
        if !is_unspecified_ip(ip_addr.ip()) {
            out.push(ip_addr.to_string());
        }
    }
    if out.is_empty() {
        for bound in endpoint.bound_sockets() {
            if !is_unspecified_ip(bound.ip()) {
                out.push(bound.to_string());
            }
        }
    }
    out.sort();
    out.dedup();
    out
}

/// Inspects the currently selected transport path and RTT of an active `iroh` QUIC connection.
pub fn describe_connection_path(conn: &Connection) -> ConnectionPathInfo {
    let paths = conn.paths();
    let selected = paths
        .iter()
        .find(|path| path.is_selected())
        .or_else(|| paths.iter().next());
    match selected {
        Some(path) => {
            let is_direct = path.is_ip();
            let transport_path = if is_direct {
                "direct"
            } else if path.is_relay() {
                "relay"
            } else {
                "unknown"
            };
            let remote_addr = match path.remote_addr() {
                TransportAddr::Ip(sock) => sock.to_string(),
                TransportAddr::Relay(url) => url.to_string(),
                other => format!("{other:?}"),
            };
            ConnectionPathInfo {
                transport_path,
                remote_addr,
                rtt_ms: path.rtt().as_millis() as u64,
                is_direct,
            }
        }
        None => ConnectionPathInfo {
            transport_path: "unknown",
            remote_addr: "none".to_string(),
            rtt_ms: 0,
            is_direct: false,
        },
    }
}

fn is_unspecified_ip(ip: IpAddr) -> bool {
    ip.is_unspecified()
}
