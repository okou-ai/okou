//! Node ticket verification (compact JWS, EdDSA). See `docs/node-tunnel-protocol.md`.

use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use jsonwebtoken::{Algorithm, DecodingKey, Validation, decode, decode_header};
use serde::{Deserialize, de::DeserializeOwned};
use tokio::sync::{Mutex, mpsc, oneshot};

pub const TICKET_TYPE: &str = "okou-node-ticket";
const KEY_REFETCH_INTERVAL: Duration = Duration::from_secs(60);

pub const SCOPE_RESOURCES: &str = "svc:resources";
pub const SCOPE_META: &str = "svc:meta";
pub const SCOPE_FS: &str = "svc:fs";
pub const SCOPE_EXEC: &str = "svc:exec";
pub const SCOPE_AGENT_PTY: &str = "svc:agent-pty";
pub const SCOPE_AGENT_SESSIONS: &str = "svc:agent-sessions";
pub const SCOPE_TERMINAL: &str = "svc:terminal";
pub const SCOPE_SCREEN: &str = "svc:screen";
pub const SCOPE_CHROME: &str = "svc:chrome";
pub const SCOPE_CHROME_PROFILES: &str = "svc:chrome-profiles";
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
            (Self::Control, "chrome") => Some(SCOPE_CHROME),
            (Self::Control, "chrome-profiles") => Some(SCOPE_CHROME_PROFILES),
            (Self::Control, "agent-pty") => Some(SCOPE_AGENT_PTY),
            (Self::Control, "agent-sessions") => Some(SCOPE_AGENT_SESSIONS),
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

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AccessVersion {
    pub member_id: Option<String>,
    pub control: u64,
    pub network: u64,
}

#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BridgeGrant {
    pub nonce: uuid::Uuid,
    pub relay_urls: Vec<String>,
    pub direct_addrs: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TicketClaims {
    /// Device control scope, independent of the sandbox endpoint's Run binding.
    pub chrome_run: Option<uuid::Uuid>,
    pub run_id: Option<uuid::Uuid>,
    pub direct_loopback: bool,
    pub epoch: Option<uuid::Uuid>,
    pub service: Option<Service>,
    pub owner: bool,
    pub sub: String,
    pub scope: Vec<String>,
    pub exp: u64,
    pub access_version: Option<AccessVersion>,
    pub access_exp: Option<u64>,
    /// Target `iroh` 64-hex `EndpointId` bound to Tunnel v3 tickets (`eid` claim).
    pub endpoint_id: Option<String>,
    pub bridge: Option<BridgeGrant>,
}

impl TicketClaims {
    // Interactive sessions retain their share identity but do not depend on
    // agent grants. An unrelated service change must not break a renewal.
    pub(super) fn uses_control_grant(&self) -> bool {
        !self.owner && self.scope.iter().any(|s| s != SCOPE_TCP)
    }

    pub(super) fn uses_network_grant(&self) -> bool {
        !self.owner && self.allows(SCOPE_TCP)
    }

    pub(super) fn same_grant(&self, next: &Self) -> bool {
        match (&self.access_version, &next.access_version) {
            (Some(a), Some(b)) => {
                self.endpoint_id == next.endpoint_id
                    && a.member_id == b.member_id
                    && (!self.uses_control_grant() || a.control == b.control)
                    && (!self.uses_network_grant() || a.network == b.network)
            }
            (None, None) => true,
            _ => false,
        }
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
struct Payload {
    chrome_run: Option<uuid::Uuid>,
    #[serde(default, rename = "directLoopback")]
    direct_loopback: bool,
    #[serde(rename = "runId")]
    run_id: Option<uuid::Uuid>,
    epoch: Option<uuid::Uuid>,
    iat: Option<u64>,
    #[serde(default)]
    owner: bool,
    iss: String,
    aud: String,
    sub: String,
    scope: Vec<String>,
    operations: Option<Vec<String>>,
    exp: u64,
    access_version: Option<AccessVersion>,
    access_exp: Option<u64>,
    jti: String,
    /// Any link-specific ticket is invalid on an endpoint-bound session.
    link: Option<String>,
    /// Target `iroh` `EndpointId` for Tunnel v3.
    eid: Option<String>,
    bridge: Option<BridgeGrant>,
}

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

/// A short-lived, single-operation approval for an existing browser session.
/// A stream grant can never be used as a session ticket or vice versa.
#[derive(Deserialize)]
pub(super) struct StreamGrant {
    iss: String,
    aud: String,
    sub: String,
    eid: String,
    access_version: AccessVersion,
    #[serde(rename = "sessionId")]
    session_id: uuid::Uuid,
    operation: String,
    pub jti: uuid::Uuid,
    pub exp: u64,
}

impl StreamGrant {
    pub fn is_agent(&self) -> bool {
        self.operation == "agent"
    }

    pub fn matches(
        &self,
        host: &str,
        session: uuid::Uuid,
        claims: &TicketClaims,
        scope: &str,
    ) -> bool {
        self.iss == "okou-api"
            && self.aud == host
            && claims.owner
            && self.sub == claims.sub
            && Some(self.eid.as_str()) == claims.endpoint_id.as_deref()
            && self.session_id == session
            && (if self.is_agent() {
                scope == SCOPE_TERMINAL
            } else {
                Service::Control.operation(&self.operation) == Some(scope)
            })
            && claims
                .access_version
                .as_ref()
                .is_some_and(|current| current.member_id == self.access_version.member_id)
    }
}

/// Verifies a ticket against a fixed key set. Pure and synchronous so both the
/// session and every HTTP service can call it.
pub fn verify_with_keys(
    keys: &HashMap<String, Vec<u8>>,
    ticket: &str,
    node_id: &str,
    now: u64,
) -> Result<TicketClaims, TicketError> {
    let kid = ticket_key_id(ticket, TICKET_TYPE)?;
    check_claims(decode_signed(keys, &kid, ticket)?, node_id, now)
}

fn decode_signed<T: DeserializeOwned>(
    keys: &HashMap<String, Vec<u8>>,
    kid: &str,
    ticket: &str,
) -> Result<T, TicketError> {
    let key = keys.get(kid).ok_or(TicketError::Invalid)?;
    let mut validation = Validation::new(Algorithm::EdDSA);
    // Each caller checks its audience and expiry against the live session clock.
    validation.validate_exp = false;
    validation.validate_aud = false;
    decode::<T>(ticket, &DecodingKey::from_ed_der(key), &validation)
        .map(|verified| verified.claims)
        .map_err(|_| TicketError::Invalid)
}

fn ticket_key_id(ticket: &str, expected_type: &str) -> Result<String, TicketError> {
    let header = decode_header(ticket).map_err(|_| TicketError::Invalid)?;
    if header.alg != Algorithm::EdDSA || header.typ.as_deref() != Some(expected_type) {
        return Err(TicketError::Invalid);
    }
    header.kid.ok_or(TicketError::Invalid)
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
    if payload.link.is_some() || payload.jti.is_empty() {
        return Err(TicketError::Invalid);
    }
    // Agent and Context grants bind the publication epoch.
    // Control and Network bind the Run independently of local publishers.
    if payload.epoch.is_some() != (payload.run_id.is_some() && payload.operations.is_none()) {
        return Err(TicketError::Invalid);
    }
    if payload.run_id.is_some()
        && (payload.owner
            || payload.chrome_run.is_some()
            || payload.bridge.is_some()
            || payload.access_version.is_some()
            || payload.access_exp.is_some()
            || !payload
                .iat
                .is_some_and(|start| start < payload.exp && payload.exp - start <= 60))
    {
        return Err(TicketError::Invalid);
    }
    let (service, scope) = match (payload.scope.as_slice(), payload.operations) {
        ([name], Some(operations)) if !operations.is_empty() => {
            let group = match name.as_str() {
                "svc:control" => Service::Control,
                "svc:network" if !payload.owner => Service::Network,
                _ => return Err(TicketError::Invalid),
            };
            if payload.run_id.is_some()
                && group == Service::Control
                && !matches!(operations.as_slice(), [op] if op == "fs" || op == "exec")
            {
                return Err(TicketError::Invalid);
            }
            let mut scopes = Vec::new();
            for operation in operations {
                let target = group.operation(&operation).ok_or(TicketError::Invalid)?;
                if scopes.iter().any(|scope| scope == target)
                    || (matches!(
                        target,
                        SCOPE_AGENT_PTY
                            | SCOPE_AGENT_SESSIONS
                            | SCOPE_EXEC
                            | SCOPE_CHROME
                            | SCOPE_CHROME_PROFILES
                    ) && payload.owner)
                    || (matches!(target, SCOPE_SCREEN | SCOPE_TERMINAL) && !payload.owner)
                {
                    return Err(TicketError::Invalid);
                }
                scopes.push(target.to_owned());
            }
            (Some(group), scopes)
        }
        ([target], None)
            if !payload.owner
                && payload.run_id.is_some()
                && matches!(target.as_str(), "svc:agent" | "svc:agent:context") =>
        {
            (None, payload.scope)
        }
        _ => return Err(TicketError::Invalid),
    };
    if payload.direct_loopback && (payload.run_id.is_none() || service != Some(Service::Network)) {
        return Err(TicketError::Invalid);
    }
    Ok(TicketClaims {
        direct_loopback: payload.direct_loopback,
        chrome_run: payload.chrome_run,
        run_id: payload.run_id,
        epoch: payload.epoch,
        service,
        owner: payload.owner,
        sub: payload.sub,
        scope,
        exp: payload.exp,
        access_version: payload.access_version,
        access_exp: payload.access_exp,
        endpoint_id: payload.eid,
        bridge: payload.bridge,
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
    Fetcher(mpsc::Sender<oneshot::Sender<PublicKeySet>>),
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

    /// Uses initial keys and requests refreshed key sets from the embedding host
    /// when a ticket names an unknown `kid`, throttled like API refreshes.
    pub fn from_fetcher(
        keys: HashMap<String, Vec<u8>>,
        requests: mpsc::Sender<oneshot::Sender<PublicKeySet>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            source: KeySource::Fetcher(requests),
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
        self.verify_with_clock(ticket, node_id, now_unix).await
    }

    pub(crate) async fn verify_with_clock(
        &self,
        ticket: &str,
        node_id: &str,
        now: impl FnOnce() -> u64,
    ) -> Result<TicketClaims, TicketError> {
        check_claims(self.decode(ticket, TICKET_TYPE).await?, node_id, now())
    }

    pub(super) async fn verify_stream(&self, ticket: &str) -> Result<StreamGrant, TicketError> {
        self.decode(ticket, "okou-node-stream").await
    }

    async fn decode<T: DeserializeOwned>(
        &self,
        ticket: &str,
        expected_type: &str,
    ) -> Result<T, TicketError> {
        let kid = ticket_key_id(ticket, expected_type)?;
        let known = self.state.lock().await.keys.contains_key(&kid);
        if !known {
            self.refresh(&kid).await;
        }
        let state = self.state.lock().await;
        decode_signed(&state.keys, &kid, ticket)
    }

    async fn refresh(&self, kid: &str) {
        if matches!(self.source, KeySource::Static) {
            return;
        }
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
        let fetched = match &self.source {
            KeySource::Api { url, client } => match client.get(url).send().await {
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
            },
            KeySource::Fetcher(requests) => {
                let (reply, rx) = oneshot::channel();
                if requests.try_send(reply).is_err() {
                    None
                } else {
                    tokio::time::timeout(Duration::from_secs(10), rx)
                        .await
                        .ok()
                        .and_then(Result::ok)
                }
            }
            KeySource::Static => None,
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
            "scope": ["svc:control"],
            "operations": ["meta"],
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

    #[tokio::test]
    async fn from_fetcher_refreshes_unknown_kid_and_recovers_from_transient_drop() {
        let (ticket, pub_key) = sign_test_ticket(&[11u8; 32], "k-rot", "node-3");
        let (tx, mut rx) = mpsc::channel(4);
        let keys = TicketKeys::from_fetcher(HashMap::new(), tx);

        // First attempt drops the reply sender (simulating transient API error): verify fails
        // without setting last_fetch, so the next verify immediately triggers a fresh fetch.
        let first_verify = keys.verify(&ticket, "node-3");
        let drop_once = async {
            let reply = rx.recv().await.expect("expected first refresh request");
            drop(reply);
        };
        let (first_res, ()) = tokio::join!(first_verify, drop_once);
        assert_eq!(first_res.unwrap_err(), TicketError::Invalid);

        // Second attempt supplies the rotated Ed25519 key and succeeds.
        let second_verify = keys.verify(&ticket, "node-3");
        let supply_key = async {
            let reply = rx.recv().await.expect("expected second refresh request");
            reply
                .send(PublicKeySet {
                    keys: vec![PublicKeyEntry {
                        kid: "k-rot".to_string(),
                        public_key: pub_key,
                    }],
                })
                .ok();
        };
        let (second_res, ()) = tokio::join!(second_verify, supply_key);
        let claims = second_res.expect("expected ticket to verify after key refresh");
        assert_eq!(claims.sub, "org_1:user_1");

        // Third verify hits the cached key without emitting another refresh request.
        assert!(keys.verify(&ticket, "node-3").await.is_ok());
        assert!(rx.try_recv().is_err());
    }
}
