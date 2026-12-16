//! Pure-browser `iroh` QUIC client compiled to WebAssembly (`wasm32-unknown-unknown`)
//! for Okou Tunnel v3 Path 2 (used when no local `127.0.0.1` bridge is reachable).
//!
//! Hardened zero-n0 posture:
//! - Uses upstream `iroh` (`presets::Minimal`) with `clear_address_lookup()`.
//! - Zero n0 public relays, zero PKARR, zero DHT, zero mDNS.
//! - Dedicated ALPN `okou/tunnel/3`.
//! - Strict HTTPS-only Okou relay URL allowlist (loopback `http://127.0.0.1` / `http://[::1]`
//!   permitted ONLY when caller explicitly enables local dev/E2E loopback mode).

/// Dedicated ALPN for Okou Tunnel v3 over native `iroh` QUIC.
pub const TUNNEL_V3_ALPN: &[u8] = b"okou/tunnel/3";

/// Default Okou-managed relay domain suffixes (strictly HTTPS-only).
const ALLOWED_RELAY_DOMAINS: &[&str] = &["relay.okou.ai", "relay.okou.site"];

/// Third-party public n0 relay domains that are unconditionally forbidden.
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

fn normalize_extra_allowed_origins(entries: &[String]) -> Vec<String> {
    entries
        .iter()
        .filter_map(|entry| {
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
        })
        .collect()
}

/// Validates a single `iroh-relay` URL for the pure-browser WASM client against
/// the unified Okou relay allowlist policy:
/// - Unconditionally rejects public n0 domains, credentials, non-root paths,
///   queries, and fragments.
/// - Requires `https://` matching default Okou relay domains (`relay.okou.ai`,
///   `relay.okou.site`) or an explicit `https://` origin in `extra_allowed_origins`.
/// - Permits loopback `http://127.0.0.1:<port>` / `http://[::1]:<port>` ONLY
///   when `allow_loopback_http` is `true` for local E2E testing.
pub fn validate_relay_url(
    raw: &str,
    extra_allowed_origins: &[String],
    allow_loopback_http: bool,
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

    if allow_loopback_http && url.scheme() == "http" {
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
            "Plaintext http:// relay URL '{raw}' is only allowed for loopback 127.0.0.1/[::1] with an explicit port"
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
    if normalize_extra_allowed_origins(extra_allowed_origins)
        .iter()
        .any(|allowed| allowed == &origin)
    {
        return Ok(url);
    }

    Err(format!(
        "Relay URL '{raw}' is not in the Okou relay allowlist"
    ))
}

#[cfg(target_arch = "wasm32")]
mod wasm_client {
    use std::str::FromStr;
    use std::sync::Arc;

    use futures_util::lock::Mutex;
    use iroh::endpoint::{Connection, RecvStream, SendStream, VarInt, presets};
    use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMap, RelayMode, RelayUrl, TransportAddr};
    use js_sys::Uint8Array;
    use wasm_bindgen::prelude::*;

    use super::{TUNNEL_V3_ALPN, validate_relay_url};

    fn js_err(message: impl std::fmt::Display) -> JsValue {
        JsValue::from_str(&message.to_string())
    }

    /// A native QUIC bidirectional stream opened on a [`WasmIrohConnection`].
    #[wasm_bindgen]
    pub struct WasmIrohBiStream {
        send: Arc<Mutex<Option<SendStream>>>,
        recv: Arc<Mutex<Option<RecvStream>>>,
    }

    #[wasm_bindgen]
    impl WasmIrohBiStream {
        /// Reads up to `max_bytes` from the QUIC stream. Returns `undefined` on clean EOF.
        #[wasm_bindgen(js_name = readChunk)]
        pub async fn read_chunk(&self, max_bytes: usize) -> Result<Option<Uint8Array>, JsValue> {
            let size = max_bytes.clamp(1, 256 * 1024);
            let mut guard = self.recv.lock().await;
            let Some(recv) = guard.as_mut() else {
                return Ok(None);
            };
            let mut buf = vec![0u8; size];
            match recv.read(&mut buf).await {
                Ok(Some(0)) => Ok(Some(Uint8Array::new_with_length(0))),
                Ok(Some(n)) => {
                    let slice = buf.get(..n).unwrap_or_default();
                    Ok(Some(Uint8Array::from(slice)))
                }
                Ok(None) => {
                    *guard = None;
                    Ok(None)
                }
                Err(err) => {
                    *guard = None;
                    Err(js_err(format!("iroh-wasm stream read error: {err}")))
                }
            }
        }

        /// Writes `chunk` bytes to the QUIC stream.
        #[wasm_bindgen(js_name = writeBytes)]
        pub async fn write_bytes(&self, chunk: Uint8Array) -> Result<(), JsValue> {
            let bytes = chunk.to_vec();
            if bytes.is_empty() {
                return Ok(());
            }
            let mut guard = self.send.lock().await;
            let Some(send) = guard.as_mut() else {
                return Err(js_err("iroh-wasm send stream already closed"));
            };
            send.write_all(&bytes)
                .await
                .map_err(|err| js_err(format!("iroh-wasm stream write error: {err}")))
        }

        /// Half-closes the write side of the QUIC stream (FIN).
        #[wasm_bindgen(js_name = finishWrite)]
        pub async fn finish_write(&self) -> Result<(), JsValue> {
            let mut guard = self.send.lock().await;
            if let Some(mut send) = guard.take() {
                let _ = send.finish();
            }
            Ok(())
        }

        /// Abruptly resets both directions of the QUIC stream.
        #[wasm_bindgen]
        pub async fn reset(&self, code: u32) {
            let var_code = VarInt::from_u32(code);
            if let Some(mut send) = self.send.lock().await.take() {
                let _ = send.reset(var_code);
            }
            if let Some(mut recv) = self.recv.lock().await.take() {
                let _ = recv.stop(var_code);
            }
        }
    }

    /// An active end-to-end encrypted `iroh` QUIC connection in the browser.
    #[wasm_bindgen]
    pub struct WasmIrohConnection {
        endpoint: Endpoint,
        conn: Connection,
    }

    #[wasm_bindgen]
    impl WasmIrohConnection {
        /// Returns the authenticated peer `EndpointId` (64-char lowercase hex).
        #[wasm_bindgen(js_name = remoteEndpointId)]
        pub fn remote_endpoint_id(&self) -> String {
            self.conn.remote_id().to_string()
        }

        /// Opens a new native QUIC bidirectional stream.
        #[wasm_bindgen(js_name = openBiStream)]
        pub async fn open_bi_stream(&self) -> Result<WasmIrohBiStream, JsValue> {
            let (send, recv) = self
                .conn
                .open_bi()
                .await
                .map_err(|err| js_err(format!("iroh-wasm open_bi failed: {err}")))?;
            Ok(WasmIrohBiStream {
                send: Arc::new(Mutex::new(Some(send))),
                recv: Arc::new(Mutex::new(Some(recv))),
            })
        }

        /// Sends an unreliable QUIC datagram over the connection.
        #[wasm_bindgen(js_name = sendDatagram)]
        pub fn send_datagram(&self, payload: Uint8Array) -> Result<(), JsValue> {
            let bytes = payload.to_vec();
            self.conn
                .send_datagram(bytes.into())
                .map_err(|err| js_err(format!("iroh-wasm send_datagram failed: {err}")))
        }

        /// Resolves with a reason string once the QUIC connection closes.
        #[wasm_bindgen(js_name = waitClosed)]
        pub async fn wait_closed(&self) -> String {
            self.conn.closed().await.to_string()
        }

        /// Closes the QUIC connection and tears down the ephemeral browser `iroh::Endpoint`.
        #[wasm_bindgen]
        pub async fn close(&self, reason: String) {
            self.conn.close(VarInt::from_u32(0), reason.as_bytes());
            self.endpoint.close().await;
        }
    }

    /// Dials a target Okou node over pure-browser `iroh` QUIC using ONLY validated
    /// Okou self-hosted `iroh-relay` URLs (zero n0 public relays, zero PKARR/DHT).
    #[wasm_bindgen(js_name = connectIrohTunnel)]
    pub async fn connect_iroh_tunnel(
        endpoint_id_hex: String,
        relay_urls: Vec<String>,
        allowed_relay_origins: Vec<String>,
        allow_loopback_http: bool,
    ) -> Result<WasmIrohConnection, JsValue> {
        let target_id = EndpointId::from_str(&endpoint_id_hex).map_err(|err| {
            js_err(format!(
                "Invalid target EndpointId '{endpoint_id_hex}': {err}"
            ))
        })?;
        if relay_urls.is_empty() {
            return Err(js_err(
                "Pure-browser iroh-wasm requires at least one validated Okou relay URL",
            ));
        }

        let mut parsed_relays = Vec::with_capacity(relay_urls.len());
        for raw in &relay_urls {
            let url = validate_relay_url(raw, &allowed_relay_origins, allow_loopback_http)
                .map_err(js_err)?;
            parsed_relays.push(RelayUrl::from(url));
        }
        let relay_map = RelayMap::from_iter(parsed_relays.iter().cloned());

        let endpoint = Endpoint::builder(presets::Minimal)
            .clear_address_lookup()
            .relay_mode(RelayMode::Custom(relay_map))
            .bind()
            .await
            .map_err(|err| js_err(format!("iroh-wasm endpoint bind failed: {err}")))?;

        let addrs: Vec<TransportAddr> = parsed_relays
            .into_iter()
            .map(TransportAddr::Relay)
            .collect();
        let target_addr = EndpointAddr::from_parts(target_id, addrs);

        let conn = match endpoint.connect(target_addr, TUNNEL_V3_ALPN).await {
            Ok(conn) => conn,
            Err(err) => {
                endpoint.close().await;
                return Err(js_err(format!("iroh-wasm QUIC connect failed: {err}")));
            }
        };

        Ok(WasmIrohConnection { endpoint, conn })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_okou_https_relays_and_blocks_n0_and_plaintext() {
        assert!(validate_relay_url("https://relay.okou.ai", &[], false).is_ok());
        assert!(validate_relay_url("https://us-west.relay.okou.ai", &[], false).is_ok());
        assert!(validate_relay_url("https://relay.okou.site", &[], false).is_ok());

        for bad in [
            "https://use1-1.relay.n0.iroh-canary.iroh.link",
            "https://relay.iroh.link",
            "https://relay.n0.computer",
            "https://relay.n0.network",
            "https://evil.example.com",
            "http://relay.okou.ai",
            "http://127.0.0.1:3340",
            "https://user:pass@relay.okou.ai",
            "https://relay.okou.ai/?x=1",
            "https://relay.okou.ai/custom-path",
        ] {
            assert!(
                validate_relay_url(bad, &[], false).is_err(),
                "expected rejection for {bad}"
            );
        }

        // Enterprise self-hosted HTTPS relay origin allowed when explicitly allowlisted.
        let enterprise = vec![
            "https://relay.acme-corp.internal:8443".to_string(),
            "https://relay.iroh.link".to_string(),
            "http://plaintext.acme-corp.internal".to_string(),
        ];
        assert!(
            validate_relay_url("https://relay.acme-corp.internal:8443/", &enterprise, false)
                .is_ok()
        );
        // Unlisted hosts, plaintext, and public n0 remain rejected even when present in allowlist.
        assert!(
            validate_relay_url("https://other.acme-corp.internal", &enterprise, false).is_err()
        );
        assert!(validate_relay_url("https://relay.iroh.link", &enterprise, false).is_err());
        assert!(
            validate_relay_url("http://plaintext.acme-corp.internal", &enterprise, false).is_err()
        );

        assert!(validate_relay_url("http://127.0.0.1:3340", &[], true).is_ok());
        assert!(validate_relay_url("http://[::1]:3340", &[], true).is_ok());
        assert!(validate_relay_url("http://relay.okou.ai:3340", &[], true).is_err());
        assert!(validate_relay_url("https://relay.iroh.link", &[], true).is_err());
    }
}
