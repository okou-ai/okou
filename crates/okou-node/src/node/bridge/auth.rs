//! Strict Origin/Host allowlisting, single-use `jti` replay cache, and `bridgeToken` verification.

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::node::bridge::cert::CERT_ROTATION_INTERVAL;
use crate::node::ticket::{BridgeTokenClaims, TicketError, TicketKeys, now_unix};

/// Default production Okou web origin allowed to connect to the local bridge.
///
/// SECURITY: Never include `*.okou.app` here because user-generated hosted sites run on `*.okou.app`.
pub const DEFAULT_BRIDGE_ORIGIN: &str = "https://app.okou.ai";
pub const BRIDGE_ALLOWED_ORIGINS_ENV: &str = "OKOU_BRIDGE_ALLOWED_ORIGINS";
const MAX_REPLAY_ENTRIES: usize = 4096;

/// Configuration for the local loopback WT/WS bridge.
#[derive(Debug, Clone)]
pub struct BridgeConfig {
    /// Additional explicitly allowed browser origins (exact `scheme://host[:port]`).
    pub extra_allowed_origins: Vec<String>,
    /// Automatic WebTransport certificate rotation cadence (default 7 days).
    pub wt_cert_rotation_interval: Duration,
}

impl Default for BridgeConfig {
    fn default() -> Self {
        Self {
            extra_allowed_origins: Vec::new(),
            wt_cert_rotation_interval: CERT_ROTATION_INTERVAL,
        }
    }
}

/// Errors returned while authenticating a local bridge connection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BridgeAuthError {
    pub code: &'static str,
    pub message: String,
}

impl BridgeAuthError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }
}

/// Shared authenticator for both the WebTransport and WebSocket local bridges.
pub struct BridgeAuth {
    local_endpoint_id: String,
    keys: Arc<TicketKeys>,
    allowed_origins: HashSet<String>,
    replay_cache: Mutex<HashMap<String, u64>>,
}

impl BridgeAuth {
    pub fn new(
        local_endpoint_id: String,
        keys: Arc<TicketKeys>,
        extra_allowed_origins: &[String],
    ) -> Self {
        let mut allowed_origins = HashSet::new();
        allowed_origins.insert(DEFAULT_BRIDGE_ORIGIN.to_string());
        for origin in extra_allowed_origins {
            if let Some(clean) = normalize_allowed_origin(origin) {
                allowed_origins.insert(clean);
            }
        }
        if let Ok(env_val) = std::env::var(BRIDGE_ALLOWED_ORIGINS_ENV) {
            for origin in env_val.split(',') {
                if let Some(clean) = normalize_allowed_origin(origin) {
                    allowed_origins.insert(clean);
                }
            }
        }
        Self {
            local_endpoint_id,
            keys,
            allowed_origins,
            replay_cache: Mutex::new(HashMap::new()),
        }
    }

    pub fn local_endpoint_id(&self) -> &str {
        &self.local_endpoint_id
    }

    /// Strict exact-match `Origin` check (never wildcard, never `*.okou.app`).
    pub fn is_origin_allowed(&self, origin: Option<&str>) -> bool {
        let Some(origin) = origin else {
            return false;
        };
        self.allowed_origins.contains(origin.trim())
    }

    /// Strict loopback `Host` header check preventing DNS rebinding against `ws://127.0.0.1:<port>`.
    pub fn is_host_allowed(host: Option<&str>, expected_port: u16) -> bool {
        let Some(host) = host else {
            return false;
        };
        host.trim() == format!("127.0.0.1:{expected_port}")
    }

    /// Verifies a signed `okou-bridge-token` JWS and consumes its single-use `jti`.
    pub async fn verify_connect_token(
        &self,
        token: &str,
    ) -> Result<BridgeTokenClaims, BridgeAuthError> {
        let claims = self
            .keys
            .verify_bridge_token(token, &self.local_endpoint_id)
            .await
            .map_err(|err| match err {
                TicketError::Expired => {
                    BridgeAuthError::new("bridge_token_expired", "Bridge token expired")
                }
                TicketError::WrongAudience => BridgeAuthError::new(
                    "bridge_wrong_audience",
                    "Bridge token was issued for another local bridge",
                ),
                TicketError::Invalid => {
                    BridgeAuthError::new("bridge_token_invalid", "Bridge token is invalid")
                }
            })?;

        self.consume_jti(&claims.jti, claims.exp)?;
        Ok(claims)
    }

    fn consume_jti(&self, jti: &str, exp: u64) -> Result<(), BridgeAuthError> {
        if jti.is_empty() {
            return Err(BridgeAuthError::new(
                "bridge_token_invalid",
                "Bridge token missing jti",
            ));
        }
        let now = now_unix();
        let mut cache = self
            .replay_cache
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        cache.retain(|_, &mut entry_exp| entry_exp > now);
        if cache.contains_key(jti) {
            return Err(BridgeAuthError::new(
                "bridge_token_replayed",
                "Bridge token has already been used",
            ));
        }
        if cache.len() >= MAX_REPLAY_ENTRIES {
            return Err(BridgeAuthError::new(
                "bridge_busy",
                "Bridge replay cache saturated",
            ));
        }
        cache.insert(jti.to_string(), exp);
        Ok(())
    }
}

fn normalize_allowed_origin(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() || trimmed.contains('*') {
        return None;
    }
    let parsed = url::Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "https" | "http") {
        return None;
    }
    let host = parsed.host_str()?;
    // Never allow `*.okou.app` user-artifact origins even if accidentally passed.
    if host == "okou.app" || host.ends_with(".okou.app") {
        return None;
    }
    if parsed.path() != "/" || parsed.query().is_some() || parsed.fragment().is_some() {
        return None;
    }
    Some(parsed.origin().ascii_serialization())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn origin_allowlist_blocks_wildcards_and_okou_app_artifacts() {
        let auth = BridgeAuth::new(
            "00".repeat(32),
            TicketKeys::from_static(HashMap::new()),
            &[
                "http://127.0.0.1:3000".into(),
                "https://evil.okou.app".into(),
                "https://*.okou.ai".into(),
            ],
        );
        assert!(auth.is_origin_allowed(Some("https://app.okou.ai")));
        assert!(auth.is_origin_allowed(Some("http://127.0.0.1:3000")));
        assert!(!auth.is_origin_allowed(Some("https://evil.okou.app")));
        assert!(!auth.is_origin_allowed(Some("https://attacker.example")));
        assert!(!auth.is_origin_allowed(None));
    }

    #[test]
    fn host_header_must_match_exact_loopback_port() {
        assert!(BridgeAuth::is_host_allowed(Some("127.0.0.1:44123"), 44123));
        assert!(!BridgeAuth::is_host_allowed(Some("127.0.0.1:44124"), 44123));
        assert!(!BridgeAuth::is_host_allowed(Some("localhost:44123"), 44123));
        assert!(!BridgeAuth::is_host_allowed(
            Some("rebind.evil:44123"),
            44123
        ));
        assert!(!BridgeAuth::is_host_allowed(None, 44123));
    }
}
