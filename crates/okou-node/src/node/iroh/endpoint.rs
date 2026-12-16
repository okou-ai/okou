//! Hardened zero-n0 `iroh::Endpoint` construction and path inspection.

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use iroh::endpoint::{Connection, QuicTransportConfig, VarInt, presets};
use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayConfig, RelayMap, RelayMode, RelayUrl, TransportAddr,
};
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

/// Default Okou-managed relay domain suffixes (strictly HTTPS-only).
const ALLOWED_RELAY_DOMAINS: &[&str] = &["relay.okou.ai", "relay.okou.site"];

/// Third-party public n0 relay domains that are unconditionally forbidden even if
/// passed via environment variables or control-plane hints.
const FORBIDDEN_RELAY_DOMAINS: &[&str] = &["iroh.link", "n0.computer", "n0.network"];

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

fn parse_allowed_https_origin(entry: &str) -> Option<String> {
    let parsed = url::Url::parse(entry.trim()).ok()?;
    if parsed.scheme() != "https"
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || parsed.query().is_some()
        || parsed.fragment().is_some()
        || (!parsed.path().is_empty() && parsed.path() != "/")
    {
        return None;
    }
    let host = parsed
        .host_str()?
        .trim_end_matches('.')
        .to_ascii_lowercase();
    if host.is_empty() || is_forbidden_relay_host(&host) {
        return None;
    }
    normalized_origin(&parsed)
}

fn env_extra_allowed_relay_origins() -> Vec<String> {
    std::env::var("OKOU_IROH_RELAY_ALLOWLIST")
        .ok()
        .map(|raw| {
            raw.split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .filter_map(parse_allowed_https_origin)
                .collect()
        })
        .unwrap_or_default()
}

/// Validates a single `iroh-relay` URL against Okou's unified allowlist policy.
///
/// - Unconditionally rejects public n0 domains (`*.iroh.link`, `*.n0.computer`, `*.n0.network`).
/// - Rejects credentials, non-root paths, queries, and fragments.
/// - Production builds require `https://` matching an Okou relay domain
///   (`relay.okou.ai`, `*.relay.okou.ai`, `relay.okou.site`, `*.relay.okou.site`)
///   or an explicit `https://` origin in `OKOU_IROH_RELAY_ALLOWLIST` or `extra_allowed_origins`
///   (supplied by the authenticated Okou API control plane for enterprise self-hosted relays).
/// - Only `test` / `dev-relay` builds permit loopback `http://127.0.0.1:<port>` or `http://[::1]:<port>`.
pub fn validate_relay_url_with_allowlist(
    raw: &str,
    extra_allowed_origins: &[String],
) -> Result<url::Url, String> {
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

    #[cfg(any(test, feature = "dev-relay"))]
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
            "Plaintext http:// relay URL '{raw}' is only allowed for loopback 127.0.0.1/[::1] in dev/test builds"
        ));
    }

    if url.scheme() != "https" {
        return Err(format!(
            "Invalid iroh relay URL scheme '{}' in '{raw}' (expected https)",
            url.scheme()
        ));
    }

    if ALLOWED_RELAY_DOMAINS
        .iter()
        .any(|domain| host_matches_domain(&host, domain))
    {
        return Ok(url);
    }

    let origin = normalized_origin(&url)
        .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing origin"))?;
    if env_extra_allowed_relay_origins()
        .iter()
        .any(|allowed| allowed == &origin)
        || extra_allowed_origins
            .iter()
            .filter_map(|entry| parse_allowed_https_origin(entry))
            .any(|allowed| allowed == origin)
    {
        return Ok(url);
    }

    Err(format!(
        "Relay URL '{raw}' is not in the Okou relay allowlist"
    ))
}

/// Validates a single `iroh-relay` URL against default Okou domains and `OKOU_IROH_RELAY_ALLOWLIST`.
pub fn validate_relay_url(raw: &str) -> Result<url::Url, String> {
    validate_relay_url_with_allowlist(raw, &[])
}

/// Parses validated relay URLs into an `iroh::RelayMap` using the unified allowlist.
pub fn parse_relay_map_with_allowlist(
    urls: &[String],
    extra_allowed_origins: &[String],
) -> Result<Option<RelayMap>, String> {
    if urls.is_empty() {
        return Ok(None);
    }
    let mut parsed = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url_with_allowlist(raw, extra_allowed_origins)?;
        parsed.push(RelayUrl::from(url));
    }
    Ok(Some(RelayMap::from_iter(parsed)))
}

/// Parses validated relay URLs into an `iroh::RelayMap`.
pub fn parse_relay_map(urls: &[String]) -> Result<Option<RelayMap>, String> {
    parse_relay_map_with_allowlist(urls, &[])
}

/// Dynamically validates and inserts Okou/enterprise relay URLs into a running `iroh::Endpoint`.
///
/// Returns the deduplicated, normalized relay origin URLs that were inserted.
pub async fn apply_relay_urls(
    endpoint: &Endpoint,
    urls: &[String],
    extra_allowed_origins: &[String],
) -> Result<Vec<String>, String> {
    let mut normalized = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url_with_allowlist(raw, extra_allowed_origins)?;
        let origin = normalized_origin(&url)
            .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing origin"))?;
        if normalized.iter().any(|existing| existing == &origin) {
            continue;
        }
        let relay_url = RelayUrl::from(url);
        endpoint
            .insert_relay(relay_url.clone(), Arc::new(RelayConfig::from(relay_url)))
            .await;
        normalized.push(origin);
    }
    Ok(normalized)
}

/// Builds a hardened `iroh::Endpoint` with ZERO n0 relays, ZERO PKARR, ZERO DHT, and ZERO n0 DNS.
///
/// When `config.relay_urls` is empty (and `relay_only` is false), binds with an empty
/// `RelayMode::Custom(RelayMap::empty())` so relays delivered later by the Okou API can be
/// activated dynamically via [`apply_relay_urls`] without restarting the QUIC endpoint.
pub async fn build_endpoint_with_allowlist(
    identity: &IrohIdentity,
    config: &IrohEndpointConfig,
    extra_allowed_origins: &[String],
) -> Result<Endpoint, String> {
    let relay_mode =
        match parse_relay_map_with_allowlist(&config.relay_urls, extra_allowed_origins)? {
            Some(map) => RelayMode::Custom(map),
            None => {
                if config.relay_only {
                    return Err(
                        "--iroh-relay-only requires at least one --iroh-relay URL".to_string()
                    );
                }
                RelayMode::Custom(RelayMap::empty())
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

/// Builds a hardened `iroh::Endpoint` with ZERO n0 relays, ZERO PKARR, ZERO DHT, and ZERO n0 DNS.
pub async fn build_endpoint(
    identity: &IrohIdentity,
    config: &IrohEndpointConfig,
) -> Result<Endpoint, String> {
    build_endpoint_with_allowlist(identity, config, &[]).await
}

/// Constructs an explicit `EndpointAddr` from verified control-plane hints using the unified allowlist.
pub fn build_endpoint_addr_with_allowlist(
    endpoint_id: EndpointId,
    relay_urls: &[String],
    direct_addrs: &[String],
    extra_allowed_origins: &[String],
) -> Result<EndpointAddr, String> {
    let mut addrs = Vec::with_capacity(relay_urls.len() + direct_addrs.len());
    for raw in relay_urls {
        let url = validate_relay_url_with_allowlist(raw, extra_allowed_origins)?;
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

/// Constructs an explicit `EndpointAddr` from verified control-plane hints (no public DHT/PKARR).
pub fn build_endpoint_addr(
    endpoint_id: EndpointId,
    relay_urls: &[String],
    direct_addrs: &[String],
) -> Result<EndpointAddr, String> {
    build_endpoint_addr_with_allowlist(endpoint_id, relay_urls, direct_addrs, &[])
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validate_relay_url_accepts_okou_https_and_rejects_untrusted_or_n0() {
        assert!(validate_relay_url("https://relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://us-west.relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://relay.okou.site").is_ok());
        assert!(validate_relay_url("https://sg.relay.okou.site:8443").is_ok());

        for bad in [
            "https://use1-1.relay.n0.iroh-canary.iroh.link",
            "https://relay.iroh.link",
            "https://relay.n0.computer",
            "https://relay.n0.network",
            "https://evil.example.com",
            "https://relay.okou.ai.evil.com",
            "http://relay.okou.ai",
            "http://evil.example.com:3340",
            "https://user:pass@relay.okou.ai",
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

        // Enterprise self-hosted HTTPS relay origin allowed when explicitly allowlisted,
        // while public n0 and unlisted hosts remain unconditionally rejected.
        let enterprise = vec![
            "https://relay.acme-corp.internal:8443".to_string(),
            "https://relay.iroh.link".to_string(),
            "http://plaintext.acme-corp.internal".to_string(),
        ];
        assert!(
            validate_relay_url_with_allowlist(
                "https://relay.acme-corp.internal:8443/",
                &enterprise
            )
            .is_ok()
        );
        assert!(
            validate_relay_url_with_allowlist("https://other.acme-corp.internal", &enterprise)
                .is_err()
        );
        assert!(validate_relay_url_with_allowlist("https://relay.iroh.link", &enterprise).is_err());
        assert!(
            validate_relay_url_with_allowlist("http://plaintext.acme-corp.internal", &enterprise)
                .is_err()
        );

        // Loopback http:// is allowed ONLY in test / dev-relay builds.
        assert!(validate_relay_url("http://127.0.0.1:3340").is_ok());
        assert!(validate_relay_url("http://[::1]:3340").is_ok());
        assert!(validate_relay_url("http://127.0.0.1").is_err());
    }
}
