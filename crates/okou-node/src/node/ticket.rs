//! Node ticket verification (compact JWS, EdDSA). See `docs/node-tunnel-protocol.md`.

use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use aws_lc_rs::signature::{ED25519, UnparsedPublicKey};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde::Deserialize;
use tokio::sync::Mutex;

pub const TICKET_TYPE: &str = "okou-node-ticket";
pub const BRIDGE_TOKEN_TYPE: &str = "okou-bridge-token";
const KEY_REFETCH_INTERVAL: Duration = Duration::from_secs(60);

pub const SCOPE_RESOURCES: &str = "svc:resources";
pub const SCOPE_META: &str = "svc:meta";
pub const SCOPE_FS: &str = "svc:fs";
pub const SCOPE_EXEC: &str = "svc:exec";
pub const SCOPE_TERMINAL: &str = "svc:terminal";
pub const SCOPE_SCREEN: &str = "svc:screen";
pub const SCOPE_TCP: &str = "tcp";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Service {
    Control,
    Network,
}

impl Service {
    pub fn name(self) -> &'static str {
        match self {
            Self::Control => "svc:control",
            Self::Network => "svc:network",
        }
    }

    pub fn operation(self, value: &str) -> Option<&'static str> {
        match (self, value) {
            (Self::Control, "meta") => Some(SCOPE_META),
            (Self::Control, "exec") => Some(SCOPE_EXEC),
            (Self::Control, "fs") => Some(SCOPE_FS),
            (Self::Control, "resources") => Some(SCOPE_RESOURCES),
            (Self::Control, "desktop") => Some(SCOPE_SCREEN),
            (Self::Control, "terminal") => Some(SCOPE_TERMINAL),
            (Self::Network, "tcp") => Some(SCOPE_TCP),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TicketClaims {
    pub service: Option<Service>,
    pub owner: bool,
    pub sub: String,
    pub scope: Vec<String>,
    pub exp: u64,
    pub access_exp: Option<u64>,
    pub jti: String,
    /// Issued without Remote Device approval; valid only on the loopback link.
    pub loopback_only: bool,
    pub managed_link: Option<String>,
    /// Target `iroh` 64-hex `EndpointId` bound to Tunnel v3 tickets (`eid` claim).
    pub endpoint_id: Option<String>,
}

/// Verified claims of a single-use `okou-bridge-token` JWS for local bridge authorization.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BridgeTokenClaims {
    pub aud: String,
    pub target: String,
    pub sub: String,
    pub exp: u64,
    pub jti: String,
    pub relay_urls: Vec<String>,
    pub relay_token: Option<String>,
    pub direct_addrs: Vec<String>,
}

impl TicketClaims {
    pub(super) fn delegated(&self) -> bool {
        self.managed_link
            .as_deref()
            .is_some_and(super::policy::is_delegated_link)
    }

    pub fn allows(&self, scope: &str) -> bool {
        self.scope.iter().any(|s| s == scope)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum TicketError {
    #[error("Ticket is invalid")]
    Invalid,
    #[error("Ticket expired")]
    Expired,
    #[error("Ticket was issued for another node")]
    WrongAudience,
}

impl TicketError {
    pub fn code(self) -> &'static str {
        match self {
            Self::Invalid => "ticket_invalid",
            Self::Expired => "ticket_expired",
            Self::WrongAudience => "wrong_audience",
        }
    }
}

#[derive(Debug, Deserialize)]
struct Header {
    alg: String,
    typ: String,
    kid: String,
}

#[derive(Debug, Deserialize)]
struct Payload {
    #[serde(default)]
    owner: bool,
    iss: String,
    aud: String,
    sub: String,
    scope: Vec<String>,
    operations: Option<Vec<String>>,
    exp: u64,
    access_exp: Option<u64>,
    jti: String,
    /// `"loopback"` restricts the ticket to the loopback link.
    link: Option<String>,
    /// Target `iroh` `EndpointId` for Tunnel v3.
    eid: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BridgePayload {
    iss: String,
    aud: String,
    target: String,
    sub: String,
    exp: u64,
    jti: String,
    #[serde(default)]
    relay_urls: Vec<String>,
    #[serde(default)]
    relay_token: Option<String>,
    #[serde(default)]
    direct_addrs: Vec<String>,
}

pub const LINK_LOOPBACK: &str = "loopback";

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublicKeyEntry {
    pub kid: String,
    pub public_key: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PublicKeySet {
    pub keys: Vec<PublicKeyEntry>,
}

pub fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

/// Verifies a ticket against a fixed key set. Pure and synchronous so both the
/// session and every HTTP service can call it.
pub fn verify_with_keys(
    keys: &HashMap<String, Vec<u8>>,
    ticket: &str,
    node_id: &str,
    now: u64,
) -> Result<TicketClaims, TicketError> {
    let (header, payload) = decode_unverified(ticket)?;
    let key = keys.get(&header.kid).ok_or(TicketError::Invalid)?;
    verify_signature(key, ticket)?;
    check_claims(payload, node_id, now)
}

/// Verifies a local bridge token (`typ = "okou-bridge-token"`) against a fixed key set.
pub fn verify_bridge_token_with_keys(
    keys: &HashMap<String, Vec<u8>>,
    token: &str,
    local_endpoint_id: &str,
    now: u64,
) -> Result<BridgeTokenClaims, TicketError> {
    let (header, payload) = decode_unverified_bridge(token)?;
    let key = keys.get(&header.kid).ok_or(TicketError::Invalid)?;
    verify_signature(key, token)?;
    if payload.iss != "okou-api" {
        return Err(TicketError::Invalid);
    }
    if payload.aud != local_endpoint_id {
        return Err(TicketError::WrongAudience);
    }
    if payload.exp <= now {
        return Err(TicketError::Expired);
    }
    if payload.target.is_empty() || payload.jti.is_empty() {
        return Err(TicketError::Invalid);
    }
    Ok(BridgeTokenClaims {
        aud: payload.aud,
        target: payload.target,
        sub: payload.sub,
        exp: payload.exp,
        jti: payload.jti,
        relay_urls: payload.relay_urls,
        relay_token: payload.relay_token,
        direct_addrs: payload.direct_addrs,
    })
}

fn decode_unverified_bridge(token: &str) -> Result<(Header, BridgePayload), TicketError> {
    let mut parts = token.split('.');
    let (Some(h), Some(p), Some(_sig), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        return Err(TicketError::Invalid);
    };
    let header: Header = URL_SAFE_NO_PAD
        .decode(h)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .ok_or(TicketError::Invalid)?;
    if header.alg != "EdDSA" || header.typ != BRIDGE_TOKEN_TYPE {
        return Err(TicketError::Invalid);
    }
    let payload: BridgePayload = URL_SAFE_NO_PAD
        .decode(p)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .ok_or(TicketError::Invalid)?;
    Ok((header, payload))
}

fn decode_unverified(ticket: &str) -> Result<(Header, Payload), TicketError> {
    let mut parts = ticket.split('.');
    let (Some(h), Some(p), Some(_sig), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        return Err(TicketError::Invalid);
    };
    let header: Header = URL_SAFE_NO_PAD
        .decode(h)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .ok_or(TicketError::Invalid)?;
    if header.alg != "EdDSA" || header.typ != TICKET_TYPE {
        return Err(TicketError::Invalid);
    }
    let payload: Payload = URL_SAFE_NO_PAD
        .decode(p)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .ok_or(TicketError::Invalid)?;
    Ok((header, payload))
}

fn verify_signature(public_key: &[u8], ticket: &str) -> Result<(), TicketError> {
    let (signing_input, signature) = ticket.rsplit_once('.').ok_or(TicketError::Invalid)?;
    let signature = URL_SAFE_NO_PAD
        .decode(signature)
        .map_err(|_| TicketError::Invalid)?;
    UnparsedPublicKey::new(&ED25519, public_key)
        .verify(signing_input.as_bytes(), &signature)
        .map_err(|_| TicketError::Invalid)
}

fn check_claims(payload: Payload, node_id: &str, now: u64) -> Result<TicketClaims, TicketError> {
    if payload.iss != "okou-api" {
        return Err(TicketError::Invalid);
    }
    if payload.aud != node_id {
        return Err(TicketError::WrongAudience);
    }
    if payload.exp <= now || payload.access_exp.is_some_and(|end| end <= now) {
        return Err(TicketError::Expired);
    }
    let loopback_only = match payload.link.as_deref() {
        None => false,
        Some(LINK_LOOPBACK) => true,
        Some(link) if super::policy::is_relay_link(link) => false,
        Some(_) => return Err(TicketError::Invalid),
    };
    let (service, scope) = match (payload.scope.as_slice(), payload.operations) {
        ([name], Some(operations)) if !operations.is_empty() => {
            let group = match name.as_str() {
                "svc:control" => Service::Control,
                "svc:network" if !payload.owner => Service::Network,
                _ => return Err(TicketError::Invalid),
            };
            let mut scopes = Vec::new();
            for operation in operations {
                let target = group.operation(&operation).ok_or(TicketError::Invalid)?;
                if scopes.iter().any(|scope| scope == target)
                    || (target == SCOPE_EXEC && payload.owner)
                    || (matches!(target, SCOPE_SCREEN | SCOPE_TERMINAL) && !payload.owner)
                {
                    return Err(TicketError::Invalid);
                }
                scopes.push(target.to_owned());
            }
            (Some(group), scopes)
        }
        (_, None)
            if !payload
                .scope
                .iter()
                .any(|s| matches!(s.as_str(), "svc:control" | "svc:network")) =>
        {
            (None, payload.scope)
        }
        _ => return Err(TicketError::Invalid),
    };
    Ok(TicketClaims {
        service,
        owner: payload.owner,
        sub: payload.sub,
        scope,
        exp: payload.exp,
        access_exp: payload.access_exp,
        jti: payload.jti,
        loopback_only,
        managed_link: payload
            .link
            .filter(|link| super::policy::is_relay_link(link)),
        endpoint_id: payload.eid,
    })
}

pub fn parse_key_set(set: &PublicKeySet) -> HashMap<String, Vec<u8>> {
    set.keys
        .iter()
        .filter_map(|key| {
            let raw = URL_SAFE_NO_PAD.decode(&key.public_key).ok()?;
            (raw.len() == 32).then(|| (key.kid.clone(), raw))
        })
        .collect()
}

enum KeySource {
    Api {
        url: String,
        client: reqwest::Client,
    },
    Static,
}

struct KeyState {
    keys: HashMap<String, Vec<u8>>,
    last_fetch: Option<Instant>,
}

/// Caches API ticket public keys and refetches at most once per minute when a
/// ticket names an unknown `kid`.
pub struct TicketKeys {
    source: KeySource,
    state: Mutex<KeyState>,
    refresh_lock: Mutex<()>,
}

impl TicketKeys {
    pub(super) async fn snapshot(&self) -> HashMap<String, Vec<u8>> {
        self.state.lock().await.keys.clone()
    }

    pub(super) fn keys_url(&self) -> Option<&str> {
        match &self.source {
            KeySource::Api { url, .. } => Some(url.as_str()),
            KeySource::Static => None,
        }
    }

    pub fn from_api(api_url: &str) -> Arc<Self> {
        let url = format!("{}/api/node-tunnel/keys", api_url.trim_end_matches('/'));
        Self::from_keys_url(url, HashMap::new())
    }

    pub(super) fn from_keys_url(url: String, keys: HashMap<String, Vec<u8>>) -> Arc<Self> {
        Arc::new(Self {
            source: KeySource::Api {
                url,
                client: reqwest::Client::builder()
                    .timeout(Duration::from_secs(10))
                    .build()
                    .unwrap_or_default(),
            },
            state: Mutex::new(KeyState {
                keys,
                last_fetch: None,
            }),
            refresh_lock: Mutex::new(()),
        })
    }

    /// Updates the seed snapshot from the supervisor until this instance has
    /// fetched directly from the key endpoint.
    pub(super) async fn sync_unfetched(&self, keys: HashMap<String, Vec<u8>>) {
        if keys.is_empty() {
            return;
        }
        let mut state = self.state.lock().await;
        if state.last_fetch.is_none() {
            state.keys = keys;
        }
    }

    pub fn from_static(keys: HashMap<String, Vec<u8>>) -> Arc<Self> {
        Arc::new(Self {
            source: KeySource::Static,
            state: Mutex::new(KeyState {
                keys,
                last_fetch: None,
            }),
            refresh_lock: Mutex::new(()),
        })
    }

    /// Loads a `{"keys":[{"kid","publicKey"}]}` file (development and interop tests only).
    pub fn from_file(path: &Path) -> Result<Arc<Self>, String> {
        let text = std::fs::read_to_string(path)
            .map_err(|err| format!("Could not read ticket keys {}: {err}", path.display()))?;
        let set: PublicKeySet =
            serde_json::from_str(&text).map_err(|err| format!("Invalid ticket keys: {err}"))?;
        Ok(Self::from_static(parse_key_set(&set)))
    }

    pub async fn verify(&self, ticket: &str, node_id: &str) -> Result<TicketClaims, TicketError> {
        let (header, _) = decode_unverified(ticket)?;
        let known = self.state.lock().await.keys.contains_key(&header.kid);
        if !known {
            self.refresh(&header.kid).await;
        }
        let state = self.state.lock().await;
        verify_with_keys(&state.keys, ticket, node_id, now_unix())
    }

    pub async fn verify_bridge_token(
        &self,
        token: &str,
        local_endpoint_id: &str,
    ) -> Result<BridgeTokenClaims, TicketError> {
        let (header, _) = decode_unverified_bridge(token)?;
        let known = self.state.lock().await.keys.contains_key(&header.kid);
        if !known {
            self.refresh(&header.kid).await;
        }
        let state = self.state.lock().await;
        verify_bridge_token_with_keys(&state.keys, token, local_endpoint_id, now_unix())
    }

    async fn refresh(&self, kid: &str) {
        let KeySource::Api { url, client } = &self.source else {
            return;
        };
        let _refresh = self.refresh_lock.lock().await;
        {
            let state = self.state.lock().await;
            if state.keys.contains_key(kid)
                || state
                    .last_fetch
                    .is_some_and(|at| at.elapsed() < KEY_REFETCH_INTERVAL)
            {
                return;
            }
        }
        let fetched = match client.get(url).send().await {
            Ok(resp) if resp.status().is_success() => match resp.json::<PublicKeySet>().await {
                Ok(set) => Some(set),
                Err(err) => {
                    tracing::warn!(error = %err, "Ticket key decode failed");
                    None
                }
            },
            Ok(resp) => {
                tracing::warn!(status = %resp.status(), "Ticket key fetch failed");
                None
            }
            Err(err) => {
                tracing::warn!(error = %err, "Ticket key fetch failed");
                None
            }
        };
        if let Some(set) = fetched {
            let mut state = self.state.lock().await;
            state.keys = parse_key_set(&set);
            state.last_fetch = Some(Instant::now());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Deserialize)]
    struct Fixtures {
        keys: Vec<PublicKeyEntry>,
        #[serde(rename = "nodeId")]
        node_id: String,
        now: u64,
        cases: Vec<Case>,
    }

    #[derive(Deserialize)]
    struct Case {
        name: String,
        /// Stored as dot-separated segments so secret scanners do not flag
        /// these never-issued test tickets as JWTs.
        #[serde(rename = "ticketSegments")]
        ticket_segments: Vec<String>,
        now: Option<u64>,
        expect: Expect,
    }

    #[derive(Deserialize)]
    struct Expect {
        ok: bool,
        code: Option<String>,
        sub: Option<String>,
        scope: Option<Vec<String>>,
        exp: Option<u64>,
    }

    pub(crate) fn fixture_keys_path() -> &'static str {
        concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../fixtures/node-tunnel/tickets.json"
        )
    }

    #[test]
    fn verifies_shared_ticket_fixtures() {
        let fixtures: Fixtures =
            serde_json::from_str(&std::fs::read_to_string(fixture_keys_path()).unwrap()).unwrap();
        let keys = parse_key_set(&PublicKeySet {
            keys: fixtures.keys,
        });
        for case in fixtures.cases {
            let now = case.now.unwrap_or(fixtures.now);
            let ticket = case.ticket_segments.join(".");
            let result = verify_with_keys(&keys, &ticket, &fixtures.node_id, now);
            if case.expect.ok {
                let claims = result.unwrap_or_else(|err| panic!("{}: {err}", case.name));
                assert_eq!(Some(claims.sub), case.expect.sub, "{}", case.name);
                assert_eq!(Some(claims.scope), case.expect.scope, "{}", case.name);
                assert_eq!(Some(claims.exp), case.expect.exp, "{}", case.name);
            } else {
                let err = result.expect_err(&case.name);
                assert_eq!(
                    Some(err.code().to_string()),
                    case.expect.code,
                    "{}",
                    case.name
                );
            }
        }
    }

    fn sign_test_ticket(seed: &[u8; 32], kid: &str, node_id: &str) -> (String, String) {
        use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
        let pair = Ed25519KeyPair::from_seed_unchecked(seed).unwrap();
        let header = serde_json::json!({ "alg": "EdDSA", "typ": TICKET_TYPE, "kid": kid });
        let payload = serde_json::json!({
            "iss": "okou-api",
            "aud": node_id,
            "sub": "org_1:user_1",
            "scope": ["svc:meta"],
            "exp": now_unix() + 300,
            "jti": "test-jti",
        });
        let input = format!(
            "{}.{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&header).unwrap()),
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload).unwrap())
        );
        let sig = pair.sign(input.as_bytes());
        let ticket = format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig.as_ref()));
        let pub_key = URL_SAFE_NO_PAD.encode(pair.public_key().as_ref());
        (ticket, pub_key)
    }

    #[tokio::test]
    async fn concurrent_cold_start_verify_shares_single_fetch_and_succeeds() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;
        use tokio::sync::oneshot;

        let (ticket, pub_key) = sign_test_ticket(&[7u8; 32], "k1", "node-1");
        let body = serde_json::json!({
            "keys": [{ "kid": "k1", "publicKey": pub_key }]
        })
        .to_string();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = hits.clone();
        let (first_hit_tx, first_hit_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();

        let server = tokio::spawn(async move {
            let mut first_hit_tx = Some(first_hit_tx);
            let mut release_rx = Some(release_rx);
            loop {
                let Ok((mut stream, _)) = listener.accept().await else {
                    break;
                };
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf).await;
                let count = hits_srv.fetch_add(1, Ordering::SeqCst);
                if count == 0 {
                    if let Some(tx) = first_hit_tx.take() {
                        let _ = tx.send(());
                    }
                    if let Some(rx) = release_rx.take() {
                        let _ = rx.await;
                    }
                }
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    body.len(),
                    body
                );
                let _ = stream.write_all(resp.as_bytes()).await;
                let _ = stream.shutdown().await;
            }
        });

        let keys = TicketKeys::from_api(&format!("http://127.0.0.1:{port}"));
        let k1 = keys.clone();
        let t1 = ticket.clone();
        let first = tokio::spawn(async move { k1.verify(&t1, "node-1").await });
        first_hit_rx.await.unwrap();
        let k2 = keys.clone();
        let t2 = ticket.clone();
        let second = tokio::spawn(async move { k2.verify(&t2, "node-1").await });
        tokio::task::yield_now().await;
        let _ = release_tx.send(());

        let (r1, r2) = tokio::join!(first, second);
        assert!(r1.unwrap().is_ok());
        assert!(r2.unwrap().is_ok());
        assert_eq!(hits.load(Ordering::SeqCst), 1);
        server.abort();
    }

    #[tokio::test]
    async fn transient_key_fetch_failure_does_not_lock_out_next_verify() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let (ticket, pub_key) = sign_test_ticket(&[9u8; 32], "k2", "node-2");
        let body = serde_json::json!({
            "keys": [{ "kid": "k2", "publicKey": pub_key }]
        })
        .to_string();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = hits.clone();

        let server = tokio::spawn(async move {
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf).await;
                let n = hits_srv.fetch_add(1, Ordering::SeqCst);
                let resp = if n == 0 {
                    "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .to_string()
                } else {
                    format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    )
                };
                let _ = stream.write_all(resp.as_bytes()).await;
                let _ = stream.shutdown().await;
            }
        });

        let keys = TicketKeys::from_api(&format!("http://127.0.0.1:{port}"));
        assert_eq!(
            keys.verify(&ticket, "node-2").await.unwrap_err(),
            TicketError::Invalid
        );
        assert!(keys.verify(&ticket, "node-2").await.is_ok());
        assert_eq!(hits.load(Ordering::SeqCst), 2);
        server.await.unwrap();
    }
}
