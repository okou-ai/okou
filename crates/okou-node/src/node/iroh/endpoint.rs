//! Hardened zero-n0 `iroh::Endpoint` construction and path inspection.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;

use iroh::endpoint::{AckFrequencyConfig, Connection, QuicTransportConfig, VarInt, presets};
use iroh::tls::CaTlsConfig;
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMap, RelayUrl, TransportAddr};
use noq_proto::congestion::CubicConfig;
use serde::Serialize;

use super::TUNNEL_V3_ALPN;
use super::batched_relay::{
    BatchedRelayController, BatchedRelayTransport, OkouPathSelector, decode_relay_custom_addr,
    encode_relay_custom_addr,
};
use super::identity::IrohIdentity;

const STREAM_RECEIVE_WINDOW_BYTES: u32 = 16 * 1024 * 1024;
const CONNECTION_RECEIVE_WINDOW_BYTES: u32 = 32 * 1024 * 1024;
const SEND_WINDOW_BYTES: u64 = 32 * 1024 * 1024;
const MAX_CONCURRENT_BIDI_STREAMS: u32 = 256;
const MAX_CONCURRENT_UNI_STREAMS: u32 = 64;
const DATAGRAM_BUFFER_BYTES: usize = 2 * 1024 * 1024;
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(5);
const MAX_IDLE_TIMEOUT_MS: u32 = 30_000;
const INITIAL_CONGESTION_WINDOW_BYTES: u64 = 512 * 1024;
const ACK_ELICITING_THRESHOLD: u32 = 64;
const MAX_ACK_DELAY: Duration = Duration::from_millis(10);

fn relay_controllers() -> &'static Mutex<HashMap<EndpointId, Weak<BatchedRelayController>>> {
    static CONTROLLERS: OnceLock<Mutex<HashMap<EndpointId, Weak<BatchedRelayController>>>> =
        OnceLock::new();
    CONTROLLERS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn register_relay_controller(endpoint_id: EndpointId, controller: &Arc<BatchedRelayController>) {
    if let Ok(mut map) = relay_controllers().lock() {
        map.retain(|_, weak| weak.strong_count() > 0);
        map.insert(endpoint_id, Arc::downgrade(controller));
    }
}

fn lookup_relay_controller(endpoint: &Endpoint) -> Option<Arc<BatchedRelayController>> {
    relay_controllers()
        .lock()
        .ok()
        .and_then(|map| map.get(&endpoint.id()).and_then(Weak::upgrade))
}

/// Builds the CA TLS verifier configuration for outbound relay HTTPS/WSS connections.
///
/// Uses the operating system's certificate trust store (`rustls-platform-verifier`,
/// honoring `SSL_CERT_FILE` / `/etc/ssl/certs/ca-certificates.crt` on Linux, Keychain on
/// macOS, and CryptoAPI on Windows) so enterprise and sandbox outbound MITM TLS proxies
/// with installed CA roots verify cleanly. Falls back to embedded WebPKI roots only when
/// the OS trust store cannot be initialized. Never disables certificate verification.
pub fn relay_ca_tls_config() -> CaTlsConfig {
    let system = CaTlsConfig::system();
    let provider = iroh_relay::tls::default_provider();
    match system.client_config(provider) {
        Ok(_) => system,
        Err(err) => {
            tracing::warn!(
                error = %err,
                "System TLS trust store unavailable; falling back to embedded WebPKI roots for iroh relay"
            );
            CaTlsConfig::embedded()
        }
    }
}

fn relay_tls_client_config(ca_tls: &CaTlsConfig) -> Result<rustls::ClientConfig, String> {
    let provider = iroh_relay::tls::default_provider();
    ca_tls
        .client_config(provider)
        .map_err(|err| format!("Failed to initialize iroh relay TLS client config: {err}"))
}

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
    let mut ack_cfg = AckFrequencyConfig::default();
    ack_cfg
        .ack_eliciting_threshold(VarInt::from_u32(ACK_ELICITING_THRESHOLD))
        .max_ack_delay(Some(MAX_ACK_DELAY));

    let mut cubic = CubicConfig::default();
    cubic.initial_window(INITIAL_CONGESTION_WINDOW_BYTES);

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
        .ack_frequency_config(Some(ack_cfg))
        .congestion_controller_factory(Arc::new(cubic))
        .enable_segmentation_offload(true)
        .build()
}

/// Third-party public n0/iroh relay domains that are unconditionally forbidden even if
/// passed via environment variables or control-plane hints.
const FORBIDDEN_RELAY_DOMAINS: &[&str] =
    &["iroh.link", "iroh.network", "n0.computer", "n0.network"];

fn host_matches_domain(host: &str, domain: &str) -> bool {
    host == domain
        || host
            .strip_suffix(domain)
            .is_some_and(|prefix| prefix.ends_with('.'))
}

fn normalized_origin(url: &url::Url) -> Option<String> {
    let host = url.host_str()?.trim_end_matches('.').to_ascii_lowercase();
    match url.port() {
        Some(port) => Some(format!("{}://{host}:{port}", url.scheme())),
        None => Some(format!("{}://{host}", url.scheme())),
    }
}

fn is_forbidden_relay_host(host: &str) -> bool {
    FORBIDDEN_RELAY_DOMAINS
        .iter()
        .any(|domain| host_matches_domain(host, domain))
}

/// Validates a single `iroh-relay` URL against the client-side transport invariants:
///
/// - Rejects embedded credentials (userinfo), non-root paths, queries, and fragments.
/// - Unconditionally rejects public n0/iroh relay domains (`iroh.link`, `iroh.network`,
///   `n0.computer`, `n0.network`, and subdomains).
/// - Requires `https://` in production builds; loopback `http://127.0.0.1:<port>` and
///   `http://[::1]:<port>` are permitted ONLY when compiled with `--features dev-relay`.
/// - Domain allowlisting is owned exclusively by the authenticated Okou API control plane.
pub fn validate_relay_url(raw: &str) -> Result<url::Url, String> {
    let url = url::Url::parse(raw.trim())
        .map_err(|err| format!("Invalid iroh relay URL '{raw}': {err}"))?;
    if !url.username().is_empty() || url.password().is_some() {
        return Err(format!(
            "Invalid iroh relay URL '{raw}': credentials are not permitted"
        ));
    }
    if url.query().is_some() || url.fragment().is_some() {
        return Err(format!(
            "Invalid iroh relay URL '{raw}': query or fragment is not permitted"
        ));
    }
    if !url.path().is_empty() && url.path() != "/" {
        return Err(format!(
            "Invalid iroh relay URL '{raw}': non-root path is not permitted"
        ));
    }
    let host_raw = url
        .host_str()
        .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing host"))?;
    let host = host_raw.trim_end_matches('.').to_ascii_lowercase();

    if is_forbidden_relay_host(&host) {
        return Err(format!(
            "Forbidden public n0 relay host '{host}' in '{raw}'"
        ));
    }

    #[cfg(feature = "dev-relay")]
    if url.scheme() == "http" {
        let is_loopback_ip = matches!(
            url.host(),
            Some(url::Host::Ipv4(v4)) if v4.is_loopback()
        ) || matches!(
            url.host(),
            Some(url::Host::Ipv6(v6)) if v6.is_loopback()
        );
        if is_loopback_ip && url.port().is_some() {
            return Ok(url);
        }
        return Err(format!(
            "Plaintext http:// relay URL '{raw}' is only allowed for loopback 127.0.0.1/[::1] in dev-relay builds"
        ));
    }

    if url.scheme() != "https" {
        return Err(format!(
            "Invalid iroh relay URL scheme '{}' in '{raw}' (expected https)",
            url.scheme()
        ));
    }

    Ok(url)
}

/// Parses validated relay URLs into an `iroh::RelayMap`.
pub fn parse_relay_map(urls: &[String]) -> Result<Option<RelayMap>, String> {
    if urls.is_empty() {
        return Ok(None);
    }
    let mut parsed = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url(raw)?;
        parsed.push(RelayUrl::from(url));
    }
    Ok(Some(RelayMap::from_iter(parsed)))
}

/// Dynamically validates and inserts API-delivered relay URLs into a running `iroh::Endpoint`.
///
/// Returns the deduplicated, normalized relay origin URLs that were inserted.
pub async fn apply_relay_urls(endpoint: &Endpoint, urls: &[String]) -> Result<Vec<String>, String> {
    let controller = lookup_relay_controller(endpoint);
    let mut normalized = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url(raw)?;
        let origin = normalized_origin(&url)
            .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing origin"))?;
        if normalized.iter().any(|existing| existing == &origin) {
            continue;
        }
        let relay_url = RelayUrl::from(url);
        if let Some(ctrl) = controller.as_ref() {
            ctrl.ensure_relay(relay_url)?;
        } else {
            endpoint
                .insert_relay(
                    relay_url.clone(),
                    Arc::new(iroh::RelayConfig::from(relay_url)),
                )
                .await;
        }
        normalized.push(origin);
    }
    Ok(normalized)
}

/// Waits until the endpoint's coalescing relay transport has at least one connected,
/// authenticated `iroh-relay-v3` WebSocket session, or until `timeout` elapses.
///
/// Returns `true` when online, `false` on timeout.
pub async fn wait_relay_online(endpoint: &Endpoint, timeout: Duration) -> bool {
    if let Some(controller) = lookup_relay_controller(endpoint) {
        return controller.wait_online(timeout).await;
    }
    tokio::time::timeout(timeout, endpoint.online())
        .await
        .is_ok()
}

/// Builds a hardened `iroh::Endpoint` with ZERO n0 relays, ZERO PKARR, ZERO DHT, and ZERO n0 DNS.
///
/// Installs Okou's coalescing `BatchedRelayTransport` (speaking standard `iroh-relay-v3` on
/// the wire) together with [`OkouPathSelector`] so LAN direct IPv4/IPv6 paths remain primary
/// while relayed bulk transfers coalesce up to ~60 KiB per WebSocket frame.
///
/// When `config.relay_urls` is empty (and `relay_only` is false), starts with zero active
/// relay connections so relays delivered later by the Okou API can be activated dynamically
/// via [`apply_relay_urls`] without restarting the QUIC endpoint.
pub async fn build_endpoint(
    identity: &IrohIdentity,
    config: &IrohEndpointConfig,
) -> Result<Endpoint, String> {
    let mut initial_relays = Vec::with_capacity(config.relay_urls.len());
    for raw in &config.relay_urls {
        let url = validate_relay_url(raw)?;
        let relay_url = RelayUrl::from(url);
        if !initial_relays.contains(&relay_url) {
            initial_relays.push(relay_url);
        }
    }
    if config.relay_only && initial_relays.is_empty() {
        return Err("--iroh-relay-only requires at least one --iroh-relay URL".to_string());
    }

    let ca_tls = relay_ca_tls_config();
    let tls_client_config = relay_tls_client_config(&ca_tls)?;
    let (batched_transport, controller) =
        BatchedRelayTransport::new(identity.secret_key(), tls_client_config, initial_relays);

    // `presets::Minimal` configures `aws-lc-rs` TLS with NO n0 relays, NO DNS discovery, NO PKARR.
    let mut builder = Endpoint::builder(presets::Minimal)
        .secret_key(identity.secret_key())
        .clear_address_lookup()
        .clear_relay_transports()
        .ca_tls_config(ca_tls)
        .add_custom_transport(batched_transport)
        .path_selector(Arc::new(OkouPathSelector))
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

    let endpoint = builder
        .bind()
        .await
        .map_err(|err| format!("Failed to bind iroh endpoint: {err}"))?;
    register_relay_controller(endpoint.id(), &controller);
    Ok(endpoint)
}

/// Constructs an explicit `EndpointAddr` from verified control-plane hints (no public DHT/PKARR).
pub fn build_endpoint_addr(
    endpoint_id: EndpointId,
    relay_urls: &[String],
    direct_addrs: &[String],
) -> Result<EndpointAddr, String> {
    let mut addrs = Vec::with_capacity(relay_urls.len() + direct_addrs.len());
    for raw in relay_urls {
        let url = validate_relay_url(raw)?;
        let relay_url = RelayUrl::from(url);
        addrs.push(TransportAddr::Custom(encode_relay_custom_addr(
            &relay_url,
            endpoint_id,
        )));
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
            let (transport_path, remote_addr, is_direct) = match path.remote_addr() {
                TransportAddr::Ip(sock) => ("direct", sock.to_string(), true),
                TransportAddr::Relay(url) => ("relay", url.to_string(), false),
                TransportAddr::Custom(custom) => {
                    if let Some((relay_url, _)) = decode_relay_custom_addr(custom) {
                        ("relay", relay_url.to_string(), false)
                    } else {
                        ("unknown", format!("{custom}"), false)
                    }
                }
                other => ("unknown", format!("{other:?}"), false),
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validate_relay_url_enforces_https_blocks_n0_and_userinfo() {
        assert!(validate_relay_url("https://relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://us-west.relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://relay.okou.site").is_ok());
        assert!(validate_relay_url("https://sg.relay.okou.site:8443").is_ok());
        // Enterprise self-hosted HTTPS relays delivered by the authenticated API are accepted.
        assert!(validate_relay_url("https://relay.acme-corp.internal:8443/").is_ok());

        for bad in [
            "https://use1-1.relay.n0.iroh-canary.iroh.link",
            "https://relay.iroh.link",
            "https://relay.iroh.network",
            "https://relay.n0.computer",
            "https://relay.n0.network",
            "http://relay.okou.ai",
            "http://evil.example.com:3340",
            "https://user:pass@relay.okou.ai",
            "https://user@relay.okou.ai",
            "https://relay.okou.ai/?foo=bar",
            "https://relay.okou.ai/#frag",
            "https://relay.okou.ai/custom-path",
            "wss://relay.okou.ai",
        ] {
            assert!(
                validate_relay_url(bad).is_err(),
                "expected relay URL to be rejected: {bad}"
            );
        }

        // Loopback http:// is rejected in production builds and allowed ONLY under `dev-relay`.
        #[cfg(not(feature = "dev-relay"))]
        {
            assert!(validate_relay_url("http://127.0.0.1:3340").is_err());
            assert!(validate_relay_url("http://[::1]:3340").is_err());
        }
        #[cfg(feature = "dev-relay")]
        {
            assert!(validate_relay_url("http://127.0.0.1:3340").is_ok());
            assert!(validate_relay_url("http://[::1]:3340").is_ok());
            assert!(validate_relay_url("http://127.0.0.1").is_err());
            assert!(validate_relay_url("http://relay.okou.ai:3340").is_err());
        }
    }
}
