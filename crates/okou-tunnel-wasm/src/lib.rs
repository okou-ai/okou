//! Pure-browser `iroh` QUIC client compiled to WebAssembly (`wasm32-unknown-unknown`)
//! for Okou Tunnel v3 Path 2 (used when no local `127.0.0.1` bridge is reachable).
//!
//! Hardened zero-n0 posture:
//! - Uses upstream `iroh` (`presets::Minimal`) with `clear_address_lookup()`.
//! - Zero n0 public relays, zero PKARR, zero DHT, zero mDNS.
//! - Dedicated ALPN `okou/tunnel/3`.
//! - Strict HTTPS-only relay URL invariant (zero n0/public relays, zero userinfo;
//!   loopback `http://127.0.0.1` / `http://[::1]` permitted ONLY under `--features dev-relay`).

/// Dedicated ALPN for Okou Tunnel v3 over native `iroh` QUIC.
pub const TUNNEL_V3_ALPN: &[u8] = b"okou/tunnel/3";

/// Third-party public n0/iroh relay domains that are unconditionally forbidden.
const FORBIDDEN_RELAY_DOMAINS: &[&str] =
    &["iroh.link", "iroh.network", "n0.computer", "n0.network"];

fn host_matches_domain(host: &str, domain: &str) -> bool {
    host == domain
        || host
            .strip_suffix(domain)
            .is_some_and(|prefix| prefix.ends_with('.'))
}

fn is_forbidden_relay_host(host: &str) -> bool {
    FORBIDDEN_RELAY_DOMAINS
        .iter()
        .any(|domain| host_matches_domain(host, domain))
}

/// Validates a single `iroh-relay` URL for the pure-browser WASM client against
/// the client-side transport invariants:
/// - Unconditionally rejects embedded credentials (userinfo), non-root paths,
///   queries, fragments, and public n0/iroh relay domains.
/// - Requires `https://` in production builds; loopback `http://127.0.0.1:<port>`
///   and `http://[::1]:<port>` are permitted ONLY when compiled with `--features dev-relay`.
/// - Domain allowlisting is owned exclusively by the authenticated Okou API.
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

// Only recognize exact close frames emitted by the Node. Peer text is untrusted.
#[cfg(any(target_arch = "wasm32", test))]
fn application_close_cause(code: u64, reason: &[u8]) -> &'static str {
    match (code, reason) {
        (0, b"publication_withdrawn") => "publication_withdrawn",
        (403, b"shutdown") => "node_shutdown",
        _ => "peer_closed",
    }
}

#[cfg(target_arch = "wasm32")]
mod wasm_client {
    use std::str::FromStr;
    use std::sync::Arc;

    use futures_util::lock::Mutex;
    use iroh::endpoint::{
        Connection, ConnectionError, QuicTransportConfig, ReadError, RecvStream, SendStream,
        VarInt, WriteError, presets,
    };
    use iroh::{
        Endpoint, EndpointAddr, EndpointId, RelayMap, RelayMode, RelayUrl, TransportAddr, Watcher,
    };
    use js_sys::Uint8Array;
    use tokio_util::sync::CancellationToken;
    use wasm_bindgen::prelude::*;

    use super::{TUNNEL_V3_ALPN, validate_relay_url};

    // Match the receive credit advertised by native Tunnel v3 endpoints.
    const STREAM_RECEIVE_WINDOW: u32 = 16 * 1024 * 1024;
    const CONNECTION_RECEIVE_WINDOW: u32 = 64 * 1024 * 1024;

    fn js_err(message: impl std::fmt::Display) -> JsValue {
        JsValue::from_str(&message.to_string())
    }

    // Display loses the underlying connection error on reads and writes and
    // can include peer text on open. Classify it on the failing operation.
    fn connection_error_cause(error: ConnectionError) -> &'static str {
        match error {
            ConnectionError::ApplicationClosed(close) => {
                super::application_close_cause(close.error_code.into_inner(), &close.reason)
            }
            ConnectionError::ConnectionClosed(_) => "peer_aborted",
            ConnectionError::TimedOut => "timeout",
            ConnectionError::LocallyClosed => "local_close",
            ConnectionError::Reset => "connection_reset",
            _ => "connection_lost",
        }
    }

    fn read_error_cause(error: ReadError) -> &'static str {
        match error {
            ReadError::ConnectionLost(error) => connection_error_cause(error),
            ReadError::Reset(_) => "stream_reset",
            ReadError::ClosedStream => "closed_stream",
            ReadError::ZeroRttRejected => "zero_rtt_rejected",
        }
    }

    fn write_error_cause(error: WriteError) -> &'static str {
        match error {
            WriteError::ConnectionLost(error) => connection_error_cause(error),
            WriteError::Stopped(_) => "stream_stopped",
            WriteError::ClosedStream => "closed_stream",
            WriteError::ZeroRttRejected => "zero_rtt_rejected",
        }
    }

    /// A native QUIC bidirectional stream opened on a [`WasmIrohConnection`].
    #[wasm_bindgen]
    pub struct WasmIrohBiStream {
        cancel: CancellationToken,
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
            match self
                .cancel
                .run_until_cancelled(recv.read(&mut buf))
                .await
                .ok_or_else(|| js_err("iroh-wasm stream read error: local_reset"))?
            {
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
                    let cause = read_error_cause(err);
                    Err(JsValue::from_str(&format!(
                        "iroh-wasm stream read error: {cause}"
                    )))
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
                return Err(js_err("iroh-wasm stream write error: closed_stream"));
            };
            self.cancel
                .run_until_cancelled(send.write_all(&bytes))
                .await
                .ok_or_else(|| js_err("iroh-wasm stream write error: local_reset"))?
                .map_err(|err| {
                    let cause = write_error_cause(err);
                    js_err(format!("iroh-wasm stream write error: {cause}"))
                })
        }

        /// Half-closes the write side of the QUIC stream (FIN).
        #[wasm_bindgen(js_name = finishWrite)]
        pub async fn finish_write(&self) -> Result<(), JsValue> {
            let mut guard = self.send.lock().await;
            if let Some(mut send) = guard.take() {
                send.finish()
                    .map_err(|err| js_err(format!("iroh-wasm FIN failed: {err}")))?;
            }
            Ok(())
        }

        /// Abruptly resets both directions of the QUIC stream.
        #[wasm_bindgen]
        pub async fn reset(&self, code: u32) {
            // Wake blocked reads and writes before waiting for the half locks.
            self.cancel.cancel();
            let var_code = VarInt::from_u32(code);
            if let Some(mut send) = self.send.lock().await.take() {
                let _ = send.reset(var_code);
            }
            if let Some(mut recv) = self.recv.lock().await.take() {
                let _ = recv.stop(var_code);
            }
        }
    }

    /// A point-in-time view. Never export credentials, full URLs or direct peer IPs.
    #[wasm_bindgen(getter_with_clone)]
    pub struct WasmNetworkStats {
        #[wasm_bindgen(readonly, js_name = rttMs)]
        pub rtt_ms: Option<f64>,
        #[wasm_bindgen(readonly, js_name = homeRelay)]
        pub home_relay: Option<String>,
        #[wasm_bindgen(readonly, js_name = pathRelay)]
        pub path_relay: Option<String>,
        #[wasm_bindgen(readonly)]
        pub direct: bool,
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

        /// Read the selected path afresh, including after relay changes.
        #[wasm_bindgen(js_name = networkStats)]
        pub fn network_stats(&self) -> WasmNetworkStats {
            let paths = self.conn.paths();
            let selected = paths.iter().find(|path| path.is_selected());
            let statuses = self.endpoint.home_relay_status().get();
            WasmNetworkStats {
                home_relay: statuses
                    .iter()
                    .find(|s| s.is_connected())
                    .and_then(|s| s.url().host_str())
                    .map(str::to_owned),
                rtt_ms: selected
                    .as_ref()
                    .map(|path| path.rtt().as_secs_f64() * 1000.0),
                direct: selected.as_ref().is_some_and(|path| path.is_ip()),
                path_relay: selected.and_then(|path| match path.remote_addr() {
                    TransportAddr::Relay(url) => url.host_str().map(str::to_owned),
                    _ => None,
                }),
            }
        }

        /// Opens a new native QUIC bidirectional stream.
        #[wasm_bindgen(js_name = openBiStream)]
        pub async fn open_bi_stream(&self) -> Result<WasmIrohBiStream, JsValue> {
            let (send, recv) = self.conn.open_bi().await.map_err(|err| {
                let cause = connection_error_cause(err);
                js_err(format!("iroh-wasm open_bi failed: {cause}"))
            })?;
            Ok(WasmIrohBiStream {
                cancel: CancellationToken::new(),
                send: Arc::new(Mutex::new(Some(send))),
                recv: Arc::new(Mutex::new(Some(recv))),
            })
        }

        /// Report the same bounded cause even if the connection closes before the next stream opens.
        #[wasm_bindgen(js_name = waitClosed)]
        pub async fn wait_closed(&self) -> String {
            let cause = connection_error_cause(self.conn.closed().await);
            format!("iroh-wasm connection closed: {cause}")
        }

        /// Closes the QUIC connection and tears down the ephemeral browser `iroh::Endpoint`.
        #[wasm_bindgen]
        pub async fn close(&self, reason: String) {
            self.conn.close(VarInt::from_u32(0), reason.as_bytes());
            self.endpoint.close().await;
        }
    }

    /// Dials a target Okou node over pure-browser `iroh` QUIC using ONLY validated
    /// Okou `iroh-relay` URLs (zero n0 public relays, zero PKARR/DHT).
    ///
    /// When `relay_auth_token` is provided, attaches it via upstream `iroh`'s native
    /// `RelayMap::with_auth_token` (`?token=<token>` on browser WebSocket upgrade).
    #[wasm_bindgen(js_name = connectIrohTunnel)]
    pub async fn connect_iroh_tunnel(
        endpoint_id_hex: String,
        relay_urls: Vec<String>,
        relay_auth_token: Option<String>,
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
            let url = validate_relay_url(raw).map_err(js_err)?;
            parsed_relays.push(RelayUrl::from(url));
        }
        let mut relay_map = RelayMap::from_iter(parsed_relays.iter().cloned());
        if let Some(token) = relay_auth_token.filter(|t| !t.trim().is_empty()) {
            relay_map = relay_map.with_auth_token(token);
        }

        let transport = QuicTransportConfig::builder()
            .stream_receive_window(VarInt::from_u32(STREAM_RECEIVE_WINDOW))
            .receive_window(VarInt::from_u32(CONNECTION_RECEIVE_WINDOW))
            .build();
        let endpoint = Endpoint::builder(presets::Minimal)
            .clear_address_lookup()
            .relay_mode(RelayMode::Custom(relay_map))
            .transport_config(transport)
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
    fn distinguishes_withdrawal_and_shutdown_from_arbitrary_peer_closes() {
        assert_eq!(
            application_close_cause(0, b"publication_withdrawn"),
            "publication_withdrawn"
        );
        assert_eq!(application_close_cause(403, b"shutdown"), "node_shutdown");
        assert_eq!(application_close_cause(0, b""), "peer_closed");
        assert_eq!(application_close_cause(0, b"link closed"), "peer_closed");
        assert_eq!(application_close_cause(0, b"shutdown"), "peer_closed");
        assert_eq!(
            application_close_cause(403, b"publication_withdrawn"),
            "peer_closed"
        );
        assert_eq!(
            application_close_cause(403, b"access_revoked"),
            "peer_closed"
        );
        assert_eq!(
            application_close_cause(0, b"publication_withdrawn: private detail"),
            "peer_closed"
        );
    }

    #[test]
    fn validates_https_relays_and_blocks_n0_plaintext_and_userinfo() {
        assert!(validate_relay_url("https://relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://us-west.relay.okou.ai").is_ok());
        assert!(validate_relay_url("https://relay.okou.site").is_ok());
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
            "https://relay.okou.ai/?x=1",
            "https://relay.okou.ai/#frag",
            "https://relay.okou.ai/custom-path",
            "wss://relay.okou.ai",
        ] {
            assert!(
                validate_relay_url(bad).is_err(),
                "expected rejection for {bad}"
            );
        }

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
