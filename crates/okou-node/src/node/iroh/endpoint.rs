//! Hardened zero-n0 `iroh::Endpoint` construction and path inspection.

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use futures_util::StreamExt;
use iroh::endpoint::{
    ConnectError, ConnectingError, Connection, ConnectionError, QuicTransportConfig, VarInt,
    presets,
};
use iroh::tls::CaTlsConfig;
use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayConfig, RelayMap, RelayMode, RelayUrl, TransportAddr,
    Watcher,
};
use serde::Serialize;

use super::TUNNEL_V3_ALPN;
use super::identity::IrohIdentity;

#[cfg(target_os = "linux")]
mod interfaces;

// irohTransport.directAddrs in the node-tunnel API contract.
const MAX_DIRECT_ADDRS: usize = 16;
const MAX_CONCURRENT_BIDI_STREAMS: u32 = 256;
const MAX_CONCURRENT_UNI_STREAMS: u32 = 64;
const STREAM_RECEIVE_WINDOW: u32 = 16 * 1024 * 1024;
const CONNECTION_RECEIVE_WINDOW: u32 = 64 * 1024 * 1024;
const KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(5);
const MAX_IDLE_TIMEOUT_MS: u32 = 30_000;

/// Verify Android relays with iroh's bundled WebPKI roots. The platform verifier
/// can reject valid certificates without an OCSP responder when the app's
/// cleartext policy blocks HTTP CRL downloads.
#[cfg(target_os = "android")]
pub fn relay_ca_tls_config() -> CaTlsConfig {
    CaTlsConfig::embedded()
}

/// Uses the operating system's certificate trust store (`rustls-platform-verifier`,
/// honoring `SSL_CERT_FILE` / `/etc/ssl/certs/ca-certificates.crt` on Linux, Keychain on
/// macOS, and CryptoAPI on Windows) so enterprise and sandbox outbound MITM TLS proxies
/// with installed CA roots verify cleanly. Falls back to embedded WebPKI roots only when
/// the OS trust store cannot be initialized. Never disables certificate verification.
#[cfg(not(target_os = "android"))]
pub fn relay_ca_tls_config() -> CaTlsConfig {
    let system = CaTlsConfig::system();
    let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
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

/// Configuration for building a hardened Okou `iroh::Endpoint`.
#[derive(Debug, Clone, Default)]
pub struct IrohEndpointConfig {
    /// Self-hosted Okou relay URLs (empty means relay disabled; never uses n0 defaults).
    pub relay_urls: Vec<String>,
    /// Optional short-lived signed relay auth token (`okr1.`) attached natively via
    /// `iroh`'s `RelayMap::with_auth_token` (`Authorization: Bearer <token>` on native).
    pub relay_auth_token: Option<String>,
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

/// Builds the QUIC transport configuration shared by server and client endpoints.
///
/// Allow large transfers on high-RTT paths while bounding the receive credit
/// shared by all streams. Keep the upstream Cubic congestion controller.
pub fn quic_transport_config() -> QuicTransportConfig {
    QuicTransportConfig::builder()
        .stream_receive_window(VarInt::from_u32(STREAM_RECEIVE_WINDOW))
        .receive_window(VarInt::from_u32(CONNECTION_RECEIVE_WINDOW))
        .max_concurrent_bidi_streams(VarInt::from_u32(MAX_CONCURRENT_BIDI_STREAMS))
        .max_concurrent_uni_streams(VarInt::from_u32(MAX_CONCURRENT_UNI_STREAMS))
        .keep_alive_interval(KEEP_ALIVE_INTERVAL)
        .max_idle_timeout(Some(VarInt::from_u32(MAX_IDLE_TIMEOUT_MS).into()))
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

/// Validate the entire configuration before changing the running endpoint.
pub(crate) fn normalized_relay_urls(urls: &[String]) -> Result<Vec<String>, String> {
    let mut origins = Vec::with_capacity(urls.len());
    for raw in urls {
        let origin = normalized_origin(&validate_relay_url(raw)?)
            .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing origin"))?;
        if !origins.contains(&origin) {
            origins.push(origin);
        }
    }
    Ok(origins)
}

/// Parses validated relay URLs into an `iroh::RelayMap`, optionally attaching
/// an upstream `iroh` native `auth_token` (`Authorization: Bearer <token>`).
pub fn parse_relay_map(
    urls: &[String],
    auth_token: Option<&str>,
) -> Result<Option<RelayMap>, String> {
    if urls.is_empty() {
        return Ok(None);
    }
    let mut parsed = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url(raw)?;
        parsed.push(RelayUrl::from(url));
    }
    let mut map = RelayMap::from_iter(parsed);
    if let Some(token) = auth_token.filter(|t| !t.is_empty()) {
        map = map.with_auth_token(token);
    }
    Ok(Some(map))
}

/// Dynamically validates and inserts API-delivered relay URLs (and optional native
/// `auth_token`) into a running `iroh::Endpoint`.
///
/// Returns the deduplicated, normalized relay origin URLs that were inserted.
pub async fn apply_relay_urls(
    endpoint: &Endpoint,
    urls: &[String],
    auth_token: Option<&str>,
) -> Result<Vec<String>, String> {
    let mut normalized = Vec::with_capacity(urls.len());
    for raw in urls {
        let url = validate_relay_url(raw)?;
        let origin = normalized_origin(&url)
            .ok_or_else(|| format!("Invalid iroh relay URL '{raw}': missing origin"))?;
        if normalized.iter().any(|existing| existing == &origin) {
            continue;
        }
        let relay_url = RelayUrl::from(url);
        let mut cfg = RelayConfig::from(relay_url.clone());
        if let Some(token) = auth_token.filter(|t| !t.is_empty()) {
            cfg = cfg.with_auth_token(token);
        }
        endpoint.insert_relay(relay_url, Arc::new(cfg)).await;
        normalized.push(origin);
    }
    Ok(normalized)
}

/// Returns `true` if the endpoint currently has at least one connected home relay.
pub fn is_home_relay_connected(endpoint: &Endpoint) -> bool {
    endpoint
        .home_relay_status()
        .get()
        .iter()
        .any(|status| status.is_connected())
}

/// The advertised list also includes candidates that have never connected.
pub(super) fn connected_relay_index(endpoint: &Endpoint, advertised: &[String]) -> Option<usize> {
    endpoint
        .home_relay_status()
        .get()
        .iter()
        .filter(|status| status.is_connected())
        .find_map(|status| {
            let origin = normalized_origin(status.url())?;
            advertised.iter().position(|url| *url == origin)
        })
}

/// Returns the host's currently selected home relay origin(s) first, followed by
/// any remaining configured relay origins (deduplicated). Putting the active home
/// relay first lets dialers target the host's actual regional relay immediately.
pub fn ordered_host_relay_urls(endpoint: &Endpoint, configured_relays: &[String]) -> Vec<String> {
    // iroh can still report the previous home while it processes a removal.
    let mut ordered = Vec::with_capacity(configured_relays.len());
    for raw in configured_relays {
        if let Ok(parsed) = validate_relay_url(raw)
            && let Some(origin) = normalized_origin(&parsed)
            && !ordered.contains(&origin)
        {
            ordered.push(origin);
        }
    }
    let homes: Vec<_> = endpoint
        .addr()
        .relay_urls()
        .filter_map(|url| normalized_origin(url))
        .collect();
    ordered.sort_by_key(|origin| !homes.contains(origin));
    ordered
}

// The WebSocket upgrade precedes the iroh relay handshake. A gateway can
// reject a bearer token here, before auth_denied_reason() is available.
fn unauthorized_upgrade(error: &(dyn std::error::Error + 'static)) -> bool {
    std::iter::successors(Some(error), |err| err.source()).any(|cause| {
        matches!(
            cause.downcast_ref::<tokio_websockets::upgrade::Error>(),
            Some(tokio_websockets::upgrade::Error::DidNotSwitchProtocols(401))
        )
    })
}

fn relay_auth_failure(statuses: &[iroh::endpoint::RelayStatus]) -> Option<String> {
    if statuses.iter().any(|s| s.is_connected()) {
        return None;
    }
    statuses.iter().find_map(|status| {
        if let Some(reason) = status.auth_denied_reason() {
            return Some(format!("auth denied ({reason})"));
        }
        let error = status.last_error()?;
        unauthorized_upgrade(error).then(|| format!("{error:#}"))
    })
}

/// Only an explicit authentication rejection needs new credentials. Leave
/// connectivity changes, timeouts and transport errors to iroh itself.
pub async fn wait_relay_auth_failure(endpoint: &Endpoint) -> Option<String> {
    let mut watcher = endpoint.home_relay_status().stream();
    while let Some(statuses) = watcher.next().await {
        if let Some(reason) = relay_auth_failure(&statuses) {
            return Some(reason);
        }
    }
    None
}

/// Waits until the endpoint's built-in `iroh` relay transport has established a home relay
/// session, or until `timeout` elapses.
///
/// Returns `true` when online, `false` on timeout.
pub async fn wait_relay_online(endpoint: &Endpoint, timeout: Duration) -> bool {
    tokio::time::timeout(timeout, endpoint.online())
        .await
        .is_ok()
}

/// Builds a hardened `iroh::Endpoint` with ZERO n0 relays, ZERO PKARR, ZERO DHT, and ZERO n0 DNS.
///
/// Uses upstream `iroh`'s built-in `RelayTransport` with [`relay_ca_tls_config`].
/// When `config.relay_urls` is empty and `relay_only` is false, binds with an empty
/// `RelayMode::Custom(RelayMap::empty())` so [`apply_relay_urls`] can activate relays
/// delivered later by the Okou API without restarting the QUIC endpoint.
pub async fn build_endpoint(
    identity: &IrohIdentity,
    config: &IrohEndpointConfig,
) -> Result<Endpoint, String> {
    let relay_mode = match parse_relay_map(&config.relay_urls, config.relay_auth_token.as_deref())?
    {
        Some(map) => RelayMode::Custom(map),
        None => {
            if config.relay_only {
                return Err("relay_only requires at least one relay URL".to_string());
            }
            RelayMode::Custom(RelayMap::empty())
        }
    };

    // `presets::Minimal` configures `aws-lc-rs` TLS with NO n0 relays, NO DNS discovery, NO PKARR.
    let mut builder = Endpoint::builder(presets::Minimal)
        .secret_key(identity.secret_key())
        .clear_address_lookup()
        .relay_mode(relay_mode)
        .proxy_from_env()
        .ca_tls_config(relay_ca_tls_config())
        .transport_config(quic_transport_config());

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
        let url = validate_relay_url(raw)?;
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

/// The browser and Guest adapters expose only fixed codes. Native errors can
/// include addresses, credentials or peer-controlled close reasons.
pub(crate) async fn dial_endpoint(
    endpoint: &Endpoint,
    addr: EndpointAddr,
) -> Result<Connection, &'static str> {
    tokio::time::timeout(
        Duration::from_secs(15),
        endpoint.connect(addr, TUNNEL_V3_ALPN),
    )
    .await
    .map_err(|_| "dial_timeout")?
    .map_err(|error| match error {
        ConnectError::Connecting {
            source: ConnectingError::HandshakeFailure { .. },
            ..
        } => "handshake_failed",
        ConnectError::Connecting {
            source:
                ConnectingError::ConnectionError {
                    source: ConnectionError::TimedOut,
                    ..
                },
            ..
        }
        | ConnectError::Connection {
            source: ConnectionError::TimedOut,
            ..
        } => "dial_timeout",
        ConnectError::Connect { .. } => "connect_start",
        _ => "connection_failed",
    })
}

/// Collects usable IP socket addresses from a bound `Endpoint` for registration with the Okou API.
pub async fn endpoint_direct_addrs(endpoint: &Endpoint) -> Vec<String> {
    let mut addrs: Vec<_> = endpoint.addr().ip_addrs().copied().collect();
    if addrs.iter().all(|addr| addr.ip().is_unspecified()) {
        addrs = endpoint.bound_sockets();
    }
    #[cfg(target_os = "linux")]
    let roles = interfaces::lookup();
    #[cfg(not(target_os = "linux"))]
    let roles = std::future::ready(None);
    direct_hints(addrs, roles).await
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum InterfaceRole {
    Preferred,
    Local,
    Veth,
}

type InterfaceRoles = std::collections::HashMap<IpAddr, InterfaceRole>;

async fn direct_hints(
    addrs: Vec<SocketAddr>,
    roles: impl Future<Output = Option<InterfaceRoles>>,
) -> Vec<String> {
    let mut hints: Vec<_> = addrs
        .into_iter()
        .filter(|addr| !addr.ip().is_unspecified())
        .map(|addr| (addr.to_string(), addr.ip()))
        .collect();
    hints.sort_unstable();
    hints.dedup();
    if hints.len() > MAX_DIRECT_ADDRS {
        if let Some(roles) = roles.await {
            // An address with no local owner may be a public mapping discovered by iroh.
            let role = |ip: &IpAddr| roles.get(ip).copied().unwrap_or(InterfaceRole::Preferred);
            hints.retain(|(_, ip)| role(ip) != InterfaceRole::Veth);
            hints.sort_by_key(|(_, ip)| role(ip) == InterfaceRole::Local);
        }
        hints.truncate(MAX_DIRECT_ADDRS);
        hints.sort_unstable();
    }
    hints.into_iter().map(|(addr, _)| addr).collect()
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

#[cfg(test)]
pub(super) async fn test_pair() -> (Endpoint, Endpoint, Connection, Connection) {
    let host = Endpoint::builder(presets::Minimal)
        .alpns(vec![TUNNEL_V3_ALPN.to_vec()])
        .clear_ip_transports()
        .bind_addr("127.0.0.1:0")
        .unwrap()
        .bind()
        .await
        .unwrap();
    let client = Endpoint::builder(presets::Minimal).bind().await.unwrap();
    let addr =
        EndpointAddr::new(host.id()).with_ip_addr(host.bound_sockets().into_iter().next().unwrap());
    let (connected, accepted) = tokio::join!(client.connect(addr, TUNNEL_V3_ALPN), async {
        host.accept().await.unwrap().await
    });
    (host, client, connected.unwrap(), accepted.unwrap())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(feature = "dev-relay")]
    #[tokio::test]
    async fn connected_home_uses_its_position_in_the_advertised_list() {
        use crate::node::iroh::relay_server::LocalIrohRelay;

        let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse().unwrap(), None)
            .await
            .unwrap();
        let endpoint = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                relay_urls: vec![relay.url()],
                relay_only: true,
                ..Default::default()
            },
        )
        .await
        .unwrap();
        assert!(wait_relay_online(&endpoint, Duration::from_secs(5)).await);
        let advertised = ["https://other.example".to_owned(), relay.url()];
        assert_eq!(connected_relay_index(&endpoint, &advertised), Some(1));
        assert_eq!(connected_relay_index(&endpoint, &advertised[..1]), None);
        endpoint.close().await;
        relay.shutdown().await;
    }

    #[tokio::test]
    async fn direct_hints_apply_the_limit_after_deduplication() {
        let mut addrs: Vec<_> = (1..=16)
            .map(|i| SocketAddr::from(([10, 0, 0, i], 80)))
            .collect();
        let mut expected: Vec<_> = addrs.iter().map(ToString::to_string).collect();
        expected.sort();
        addrs.push("10.0.0.1:80".parse().unwrap());
        addrs.push("[::]:80".parse().unwrap());
        let no_lookup = async { panic!("in-limit registration queried interfaces") };
        assert_eq!(direct_hints(addrs.clone(), no_lookup).await, expected);

        addrs.push("192.0.2.1:80".parse().unwrap());
        addrs.reverse();
        assert_eq!(
            direct_hints(addrs, std::future::ready(None)).await,
            expected
        );
    }

    #[tokio::test]
    async fn default_route_and_mapped_addresses_survive_a_full_list_of_lan_ips() {
        let mut addrs: Vec<_> = (1..=20)
            .map(|i| SocketAddr::from(([10, 0, 0, i], 80)))
            .collect();
        let mut roles: InterfaceRoles = addrs
            .iter()
            .map(|a| (a.ip(), InterfaceRole::Local))
            .collect();
        let uplink = "[2001:db8::1]:80".parse::<SocketAddr>().unwrap();
        roles.insert(uplink.ip(), InterfaceRole::Preferred);
        addrs.extend([uplink, "203.0.113.1:81".parse().unwrap()]);
        let hints = direct_hints(addrs.clone(), std::future::ready(Some(roles.clone()))).await;
        assert_eq!(hints.len(), 16);
        assert!(hints.contains(&uplink.to_string()));
        assert!(hints.contains(&"203.0.113.1:81".to_string()));
        addrs.reverse();
        assert_eq!(
            direct_hints(addrs, std::future::ready(Some(roles))).await,
            hints
        );
    }

    #[test]
    fn only_an_http_unauthorized_upgrade_requests_credentials() {
        use tokio_websockets::{Error::Upgrade, upgrade::Error::DidNotSwitchProtocols};
        assert!(unauthorized_upgrade(&Upgrade(DidNotSwitchProtocols(401))));
        assert!(!unauthorized_upgrade(&Upgrade(DidNotSwitchProtocols(503))));
        assert!(!unauthorized_upgrade(&std::io::Error::other(
            "timeout at port 4010"
        )));
    }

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
