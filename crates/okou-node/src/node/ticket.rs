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
const KEY_REFETCH_INTERVAL: Duration = Duration::from_secs(60);

pub const SCOPE_RESOURCES: &str = "svc:resources";
pub const SCOPE_META: &str = "svc:meta";
pub const SCOPE_FS: &str = "svc:fs";
pub const SCOPE_EXEC: &str = "svc:exec";
pub const SCOPE_TERMINAL: &str = "svc:terminal";
pub const SCOPE_VNC: &str = "svc:vnc";
pub const SCOPE_TCP: &str = "tcp";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TicketClaims {
    pub owner: bool,
    pub sub: String,
    pub scope: Vec<String>,
    pub exp: u64,
    pub access_exp: Option<u64>,
    pub jti: String,
    /// Issued without Remote Device approval; valid only on the loopback link.
    pub loopback_only: bool,
    pub managed_link: Option<String>,
}

impl TicketClaims {
    pub(super) fn delegated(&self) -> bool {
        self.managed_link
            .as_deref()
            .is_some_and(|link| link.starts_with("relay:delegate:"))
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
    exp: u64,
    access_exp: Option<u64>,
    jti: String,
    /// `"loopback"` restricts the ticket to the loopback link.
    link: Option<String>,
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
        Some(link) if link.starts_with("relay:") => false,
        Some(_) => return Err(TicketError::Invalid),
    };
    Ok(TicketClaims {
        owner: payload.owner,
        sub: payload.sub,
        scope: payload.scope,
        exp: payload.exp,
        access_exp: payload.access_exp,
        jti: payload.jti,
        loopback_only,
        managed_link: payload.link.filter(|link| link.starts_with("relay:")),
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
}

impl TicketKeys {
    pub fn from_api(api_url: &str) -> Arc<Self> {
        let url = format!("{}/api/node-tunnel/keys", api_url.trim_end_matches('/'));
        Arc::new(Self {
            source: KeySource::Api {
                url,
                client: reqwest::Client::builder()
                    .timeout(Duration::from_secs(10))
                    .build()
                    .unwrap_or_default(),
            },
            state: Mutex::new(KeyState {
                keys: HashMap::new(),
                last_fetch: None,
            }),
        })
    }

    pub fn from_static(keys: HashMap<String, Vec<u8>>) -> Arc<Self> {
        Arc::new(Self {
            source: KeySource::Static,
            state: Mutex::new(KeyState {
                keys,
                last_fetch: None,
            }),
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
            self.refresh().await;
        }
        let state = self.state.lock().await;
        verify_with_keys(&state.keys, ticket, node_id, now_unix())
    }

    async fn refresh(&self) {
        let KeySource::Api { url, client } = &self.source else {
            return;
        };
        {
            let mut state = self.state.lock().await;
            if state
                .last_fetch
                .is_some_and(|at| at.elapsed() < KEY_REFETCH_INTERVAL)
            {
                return;
            }
            state.last_fetch = Some(Instant::now());
        }
        let fetched = match client.get(url).send().await {
            Ok(resp) if resp.status().is_success() => resp.json::<PublicKeySet>().await.ok(),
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
            self.state.lock().await.keys = parse_key_set(&set);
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
}
