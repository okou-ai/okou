//! Local `127.0.0.1:0` bridge orchestrating WebTransport (Safari 26.4+/27.3) and WebSocket (Chrome).

pub mod auth;
pub mod cert;
pub mod mux;
pub mod websocket;
pub mod webtransport;

use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::{Arc, RwLock};

use iroh::{Endpoint, EndpointAddr, EndpointId, TransportAddr};
use tokio::sync::watch;
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

pub use auth::{BridgeAuth, BridgeConfig, DEFAULT_BRIDGE_ORIGIN};
pub use cert::BridgeCert;
use websocket::WebSocketBridge;
use webtransport::WebTransportBridge;

use crate::node::iroh::TUNNEL_V3_ALPN;
use crate::node::iroh::endpoint::{
    IrohEndpointConfig, build_endpoint, is_home_relay_connected, wait_relay_online,
};
use crate::node::iroh::identity::{IrohIdentity, SignedBridgeDescriptor, UnsignedBridgeDescriptor};
use crate::node::ticket::TicketKeys;

/// Active local loopback bridge exposing both WebTransport and WebSocket endpoints.
pub struct LocalBridge {
    wt: WebTransportBridge,
    ws: WebSocketBridge,
    endpoint_tx: watch::Sender<Endpoint>,
    descriptor: Arc<RwLock<SignedBridgeDescriptor>>,
    descriptor_tx: watch::Sender<SignedBridgeDescriptor>,
    rotation_cancel: CancellationToken,
    rotation_task: JoinHandle<()>,
}

impl LocalBridge {
    /// Starts both the WebTransport and WebSocket bridges on ephemeral `127.0.0.1:0` ports
    /// and begins automatic 7-day certificate rotation for WebTransport.
    pub async fn start(
        identity: IrohIdentity,
        iroh_endpoint: Endpoint,
        keys: Arc<TicketKeys>,
        config: BridgeConfig,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let cert = BridgeCert::generate()?;
        let auth = Arc::new(BridgeAuth::new(
            identity.endpoint_id_hex(),
            keys,
            &config.extra_allowed_origins,
        ));
        let (endpoint_tx, endpoint_rx) = watch::channel(iroh_endpoint);

        let wt =
            WebTransportBridge::start(&cert, endpoint_rx.clone(), auth.clone(), shutdown.clone())?;
        let ws =
            WebSocketBridge::start(identity.clone(), endpoint_rx, auth, shutdown.clone()).await?;

        let initial = identity.sign_bridge_descriptor(&UnsignedBridgeDescriptor {
            wt_port: wt.port(),
            ws_port: ws.port(),
            wt_cert_sha256: cert.sha256_b64().to_string(),
            wt_cert_exp: cert.expires_at(),
        });
        let descriptor = Arc::new(RwLock::new(initial.clone()));
        let (descriptor_tx, _) = watch::channel(initial);

        let rotation_cancel = shutdown.child_token();
        let wt_port = wt.port();
        let ws_port = ws.port();
        let rot_cancel = rotation_cancel.clone();
        let rot_desc = descriptor.clone();
        let rot_tx = descriptor_tx.clone();
        let rot_interval = config.wt_cert_rotation_interval;

        // Note: `WebTransportBridge::reload_cert` is invoked by the rotation loop when rotating.
        // We hold an Arc-wrapped reload closure via a channel or reload directly on the server.
        let reload_fn = wt.clone_reloader();
        let rotation_task = tokio::spawn(async move {
            let mut interval = tokio::time::interval(rot_interval);
            // Skip immediate first tick since we just generated a fresh cert.
            interval.tick().await;
            loop {
                tokio::select! {
                    _ = rot_cancel.cancelled() => break,
                    _ = interval.tick() => {
                        match BridgeCert::generate() {
                            Ok(next_cert) => {
                                if let Err(err) = reload_fn(&next_cert) {
                                    tracing::warn!(%err, "Failed to reload rotated WebTransport bridge cert");
                                    continue;
                                }
                                let next_desc = identity.sign_bridge_descriptor(&UnsignedBridgeDescriptor {
                                    wt_port,
                                    ws_port,
                                    wt_cert_sha256: next_cert.sha256_b64().to_string(),
                                    wt_cert_exp: next_cert.expires_at(),
                                });
                                *rot_desc.write().unwrap_or_else(|e| e.into_inner()) = next_desc.clone();
                                rot_tx.send_replace(next_desc);
                                tracing::info!(wt_port, "Rotated local WebTransport bridge certificate");
                            }
                            Err(err) => {
                                tracing::warn!(%err, "Failed to generate rotated WebTransport bridge cert");
                            }
                        }
                    }
                }
            }
        });

        Ok(Self {
            wt,
            ws,
            endpoint_tx,
            descriptor,
            descriptor_tx,
            rotation_cancel,
            rotation_task,
        })
    }

    /// Swaps the underlying `iroh::Endpoint` used for future outbound bridge dials without
    /// restarting the local `127.0.0.1` WebTransport/WebSocket listeners or rotating certs.
    pub fn update_endpoint(&self, endpoint: Endpoint) {
        self.endpoint_tx.send_replace(endpoint);
    }

    /// Returns a sender handle that updates the bridge's active `iroh::Endpoint`.
    pub fn endpoint_updater(&self) -> watch::Sender<Endpoint> {
        self.endpoint_tx.clone()
    }

    pub fn wt_port(&self) -> u16 {
        self.wt.port()
    }

    pub fn ws_port(&self) -> u16 {
        self.ws.port()
    }

    /// Returns the latest signed bridge descriptor (updated automatically after cert rotation).
    pub fn signed_descriptor(&self) -> SignedBridgeDescriptor {
        self.descriptor
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// Subscribes to signed bridge descriptor updates (e.g. after 7-day WT cert rotation).
    pub fn subscribe_descriptor(&self) -> watch::Receiver<SignedBridgeDescriptor> {
        self.descriptor_tx.subscribe()
    }

    /// Gracefully stops both local bridge listeners and the rotation task.
    pub async fn shutdown(self) {
        self.rotation_cancel.cancel();
        let _ = self.rotation_task.await;
        self.wt.shutdown().await;
        self.ws.shutdown().await;
    }
}

/// Dials `target_addr` over `TUNNEL_V3_ALPN`.
///
/// When a browser connects to the same host that runs its local bridge
/// (`target_id == iroh_endpoint.id()`), `iroh::Endpoint` rejects self-dialing on
/// the same endpoint ID. In that case we dial through an ephemeral loopback
/// `iroh::Endpoint`, preserving full QUIC + TLS 1.3 `EndpointId` verification.
pub(super) async fn dial_iroh_target(
    iroh_endpoint: &Endpoint,
    target_id: EndpointId,
    mut target_addr: EndpointAddr,
    relay_urls: &[String],
    relay_token: Option<&str>,
) -> Result<(iroh::endpoint::Connection, Option<Endpoint>), String> {
    if target_id != iroh_endpoint.id() {
        // Prefer the warm local endpoint when it already has an active home relay (or no
        // relays are configured); if dialing with a signed relay token fails or the host's
        // relay is offline, dial via a fresh ephemeral endpoint carrying `relay_token`.
        let should_try_shared = relay_urls.is_empty()
            || relay_token.is_none()
            || is_home_relay_connected(iroh_endpoint);
        if should_try_shared {
            match iroh_endpoint
                .connect(target_addr.clone(), TUNNEL_V3_ALPN)
                .await
            {
                Ok(conn) => return Ok((conn, None)),
                Err(err) if relay_token.is_none() || relay_urls.is_empty() => {
                    return Err(format!("Failed to dial target iroh endpoint: {err}"));
                }
                Err(err) => {
                    tracing::warn!(
                        error = %err,
                        "Shared local bridge endpoint dial failed; retrying with fresh relay-token endpoint"
                    );
                }
            }
        }
        let dial_id = IrohIdentity::ephemeral();
        let dial_ep = build_endpoint(
            &dial_id,
            &IrohEndpointConfig {
                relay_urls: relay_urls.to_vec(),
                relay_auth_token: relay_token.map(str::to_string),
                relay_only: false,
                bind_addr: None,
                accept_inbound: false,
            },
        )
        .await?;
        let _ = wait_relay_online(&dial_ep, std::time::Duration::from_secs(3)).await;
        return match dial_ep.connect(target_addr, TUNNEL_V3_ALPN).await {
            Ok(conn) => Ok((conn, Some(dial_ep))),
            Err(err) => {
                dial_ep.close().await;
                Err(format!("Failed to dial target iroh endpoint: {err}"))
            }
        };
    }

    for sock in iroh_endpoint.bound_sockets() {
        let loopback = match sock {
            SocketAddr::V4(v4) => SocketAddr::from((Ipv4Addr::LOCALHOST, v4.port())),
            SocketAddr::V6(v6) => SocketAddr::from((Ipv6Addr::LOCALHOST, v6.port())),
        };
        target_addr.addrs.insert(TransportAddr::Ip(loopback));
    }

    let loopback_id = IrohIdentity::ephemeral();
    let loopback_ep = build_endpoint(
        &loopback_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await?;
    match loopback_ep.connect(target_addr, TUNNEL_V3_ALPN).await {
        Ok(conn) => Ok((conn, Some(loopback_ep))),
        Err(err) => {
            loopback_ep.close().await;
            Err(format!("Failed to dial local iroh endpoint: {err}"))
        }
    }
}
