//! Local loopback WebTransport bridge (`wtransport` on `127.0.0.1:0`) for Safari 26.4+/27.3.
//!
//! 1:1 maps each WebTransport bidirectional stream and datagram directly onto an `iroh` QUIC
//! stream/datagram to the target `EndpointId` signed in the single-use `bridgeToken`.

use std::net::{Ipv4Addr, SocketAddr};
use std::str::FromStr;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use iroh::endpoint::VarInt;
use iroh::{Endpoint, EndpointId};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncWriteExt;
use tokio::sync::watch;
use tokio::task::{JoinHandle, JoinSet};
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;
use wtransport::endpoint::endpoint_side::Server as WtServerSide;
use wtransport::{Endpoint as WtEndpoint, ServerConfig};

use super::auth::BridgeAuth;
use super::cert::BridgeCert;
use super::dial_iroh_target;
use crate::node::frame::{read_json, write_json};
use crate::node::iroh::endpoint::{
    apply_relay_urls, build_endpoint_addr, describe_connection_path, wait_relay_online,
};

const BRIDGE_PATH: &str = "/bridge";
const AUTH_TIMEOUT: Duration = Duration::from_secs(10);
const DIAL_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_ACTIVE_STREAMS: usize = 256;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WtAuthRequest {
    bridge_token: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct WtAuthResponse {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    target_endpoint_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    remote_addr: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    rtt_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    message: Option<String>,
}

/// Running local WebTransport server bound strictly to `127.0.0.1:<port>`.
pub struct WebTransportBridge {
    port: u16,
    server: Arc<WtEndpoint<WtServerSide>>,
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

impl WebTransportBridge {
    pub fn start(
        cert: &BridgeCert,
        iroh_endpoint: watch::Receiver<Endpoint>,
        auth: Arc<BridgeAuth>,
        shutdown: CancellationToken,
    ) -> Result<Self, String> {
        let config = build_server_config(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), cert)?;
        let server = Arc::new(
            WtEndpoint::server(config)
                .map_err(|err| format!("Failed to bind local WebTransport bridge: {err}"))?,
        );
        let port = server
            .local_addr()
            .map_err(|err| format!("Failed to read WebTransport bridge local addr: {err}"))?
            .port();

        let cancel = shutdown.child_token();
        let loop_cancel = cancel.clone();
        let loop_server = server.clone();

        let task = tokio::spawn(async move {
            loop {
                let incoming = tokio::select! {
                    _ = loop_cancel.cancelled() => break,
                    incoming = loop_server.accept() => incoming,
                };
                let iroh_ep = iroh_endpoint.borrow().clone();
                let auth_conn = auth.clone();
                let conn_cancel = loop_cancel.child_token();
                tokio::spawn(async move {
                    handle_incoming(incoming, iroh_ep, auth_conn, conn_cancel).await;
                });
            }
        });

        tracing::info!(
            wt_port = port,
            "Local WebTransport bridge listening on 127.0.0.1"
        );
        Ok(Self {
            port,
            server,
            cancel,
            task,
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// Hot-reloads a rotated 10-day self-signed certificate without rebinding the UDP port.
    pub fn reload_cert(&self, cert: &BridgeCert) -> Result<(), String> {
        let config = build_server_config(SocketAddr::from((Ipv4Addr::LOCALHOST, self.port)), cert)?;
        self.server
            .reload_config(config, false)
            .map_err(|err| format!("Failed to reload WebTransport bridge certificate: {err}"))
    }

    pub(super) fn clone_reloader(
        &self,
    ) -> impl Fn(&BridgeCert) -> Result<(), String> + Send + Sync + 'static {
        let server = self.server.clone();
        let port = self.port;
        move |cert: &BridgeCert| {
            let config = build_server_config(SocketAddr::from((Ipv4Addr::LOCALHOST, port)), cert)?;
            server
                .reload_config(config, false)
                .map_err(|err| format!("Failed to reload WebTransport bridge certificate: {err}"))
        }
    }

    pub async fn shutdown(self) {
        self.cancel.cancel();
        let _ = self.task.await;
        self.server.close(0u32.into(), b"bridge_shutdown");
    }
}

fn build_server_config(bind_addr: SocketAddr, cert: &BridgeCert) -> Result<ServerConfig, String> {
    let builder = ServerConfig::builder()
        .with_bind_address(bind_addr)
        .with_identity(cert.clone_identity())
        .keep_alive_interval(Some(Duration::from_secs(5)))
        .max_idle_timeout(Some(Duration::from_secs(30)))
        .map_err(|err| format!("Invalid WebTransport idle timeout: {err}"))?;
    Ok(builder.build())
}

async fn handle_incoming(
    incoming: wtransport::endpoint::IncomingSession,
    iroh_endpoint: Endpoint,
    auth: Arc<BridgeAuth>,
    cancel: CancellationToken,
) {
    let request = match timeout(AUTH_TIMEOUT, incoming).await {
        Ok(Ok(req)) => req,
        Ok(Err(err)) => {
            tracing::warn!(error = %err, "WebTransport session request failed");
            return;
        }
        Err(_) => return,
    };

    if request.path() != BRIDGE_PATH {
        request.not_found().await;
        return;
    }
    if !auth.is_origin_allowed(request.origin()) {
        tracing::warn!(
            origin = ?request.origin(),
            "Rejected WebTransport bridge request from unauthorized origin"
        );
        request.forbidden().await;
        return;
    }

    let wt_conn = match request.accept().await {
        Ok(conn) => conn,
        Err(err) => {
            tracing::warn!(error = %err, "Failed to accept WebTransport bridge session");
            return;
        }
    };

    // First bidi stream is the Bridge Auth Stream.
    let (mut auth_send, mut auth_recv) = match timeout(AUTH_TIMEOUT, wt_conn.accept_bi()).await {
        Ok(Ok(stream)) => stream,
        _ => {
            wt_conn.close(401u32.into(), b"missing_auth_stream");
            return;
        }
    };

    let auth_req: WtAuthRequest = match timeout(AUTH_TIMEOUT, read_json(&mut auth_recv)).await {
        Ok(Ok(req)) => req,
        _ => {
            close_with_auth_error(
                &wt_conn,
                &mut auth_send,
                400,
                "protocol_error",
                "Expected bridgeToken",
            )
            .await;
            return;
        }
    };

    let claims = match auth.verify_connect_token(&auth_req.bridge_token).await {
        Ok(claims) => claims,
        Err(err) => {
            close_with_auth_error(&wt_conn, &mut auth_send, 401, err.code, &err.message).await;
            return;
        }
    };

    let target_id = match EndpointId::from_str(&claims.target) {
        Ok(id) => id,
        Err(err) => {
            close_with_auth_error(
                &wt_conn,
                &mut auth_send,
                400,
                "invalid_target",
                &format!("Invalid target endpointId: {err}"),
            )
            .await;
            return;
        }
    };

    let target_addr = match build_endpoint_addr(target_id, &claims.relay_urls, &claims.direct_addrs)
    {
        Ok(addr) => addr,
        Err(err) => {
            close_with_auth_error(&wt_conn, &mut auth_send, 400, "invalid_target", &err).await;
            return;
        }
    };
    if !claims.relay_urls.is_empty() {
        let _ = apply_relay_urls(
            &iroh_endpoint,
            &claims.relay_urls,
            claims.relay_token.as_deref(),
        )
        .await;
        let _ = wait_relay_online(&iroh_endpoint, Duration::from_secs(3)).await;
    }

    let (iroh_conn, loopback_ep) = match timeout(
        DIAL_TIMEOUT,
        dial_iroh_target(
            &iroh_endpoint,
            target_id,
            target_addr,
            &claims.relay_urls,
            claims.relay_token.as_deref(),
        ),
    )
    .await
    {
        Ok(Ok(pair)) => pair,
        Ok(Err(err)) => {
            close_with_auth_error(&wt_conn, &mut auth_send, 502, "target_unreachable", &err).await;
            return;
        }
        Err(_) => {
            close_with_auth_error(
                &wt_conn,
                &mut auth_send,
                504,
                "target_timeout",
                "Timed out dialing target iroh endpoint",
            )
            .await;
            return;
        }
    };

    let path = describe_connection_path(&iroh_conn);
    let reply = WtAuthResponse {
        ok: true,
        target_endpoint_id: Some(target_id.to_string()),
        path: Some(path.transport_path.to_string()),
        remote_addr: Some(path.remote_addr.clone()),
        rtt_ms: Some(path.rtt_ms),
        code: None,
        message: None,
    };
    if write_json(&mut auth_send, &reply).await.is_err() {
        iroh_conn.close(VarInt::from_u32(0), b"bridge_auth_write_failed");
        if let Some(ep) = loopback_ep {
            ep.close().await;
        }
        return;
    }
    let _ = auth_send.shutdown().await;

    tracing::info!(
        target_endpoint_id = %target_id,
        transport_path = path.transport_path,
        remote_addr = %path.remote_addr,
        rtt_ms = path.rtt_ms,
        "WebTransport local bridge paired with iroh QUIC target"
    );

    proxy_wt_and_iroh(wt_conn, iroh_conn, cancel).await;
    if let Some(ep) = loopback_ep {
        ep.close().await;
    }
}

async fn close_with_auth_error(
    wt_conn: &wtransport::Connection,
    send: &mut wtransport::SendStream,
    close_code: u32,
    code: &str,
    message: &str,
) {
    let _ = send_auth_error(send, code, message).await;
    // Allow the client to read the auth JSON error before CONNECTION_CLOSE tears down the stream.
    let _ = timeout(Duration::from_millis(75), wt_conn.closed()).await;
    wt_conn.close(close_code.into(), code.as_bytes());
}

async fn send_auth_error(
    send: &mut wtransport::SendStream,
    code: &str,
    message: &str,
) -> std::io::Result<()> {
    let resp = WtAuthResponse {
        ok: false,
        target_endpoint_id: None,
        path: None,
        remote_addr: None,
        rtt_ms: None,
        code: Some(code.to_string()),
        message: Some(message.to_string()),
    };
    write_json(send, &resp).await?;
    send.shutdown().await
}

async fn proxy_wt_and_iroh(
    wt_conn: wtransport::Connection,
    iroh_conn: iroh::endpoint::Connection,
    cancel: CancellationToken,
) {
    let wt_conn = Arc::new(wt_conn);
    let mut streams = JoinSet::new();

    // Forward datagrams in both directions.
    let wt_dg_in = wt_conn.clone();
    let iroh_dg_out = iroh_conn.clone();
    let dg_wt_to_iroh = tokio::spawn(async move {
        while let Ok(dgram) = wt_dg_in.receive_datagram().await {
            if iroh_dg_out
                .send_datagram(Bytes::copy_from_slice(&dgram.payload()))
                .is_err()
            {
                break;
            }
        }
    });

    let wt_dg_out = wt_conn.clone();
    let iroh_dg_in = iroh_conn.clone();
    let dg_iroh_to_wt = tokio::spawn(async move {
        while let Ok(dgram) = iroh_dg_in.read_datagram().await {
            if wt_dg_out.send_datagram(dgram.as_ref()).is_err() {
                break;
            }
        }
    });

    loop {
        tokio::select! {
            _ = cancel.cancelled() => break,
            _ = iroh_conn.closed() => break,
            Some(_) = streams.join_next(), if !streams.is_empty() => {}
            accepted = wt_conn.accept_bi() => {
                let Ok((mut wt_send, mut wt_recv)) = accepted else {
                    break;
                };
                if streams.len() >= MAX_ACTIVE_STREAMS {
                    let _ = wt_send.shutdown().await;
                    continue;
                }
                let iroh_conn_stream = iroh_conn.clone();
                streams.spawn(async move {
                    let Ok((mut iroh_send, mut iroh_recv)) = iroh_conn_stream.open_bi().await else {
                        let _ = wt_send.shutdown().await;
                        return;
                    };
                    let up = async {
                        let _ = tokio::io::copy(&mut wt_recv, &mut iroh_send).await;
                        let _ = iroh_send.shutdown().await;
                    };
                    let down = async {
                        let _ = tokio::io::copy(&mut iroh_recv, &mut wt_send).await;
                        let _ = wt_send.shutdown().await;
                    };
                    let _ = tokio::join!(up, down);
                });
            }
        }
    }

    dg_wt_to_iroh.abort();
    dg_iroh_to_wt.abort();
    iroh_conn.close(VarInt::from_u32(0), b"wt_bridge_closed");
    wt_conn.close(0u32.into(), b"iroh_closed");
    while streams.join_next().await.is_some() {}
}
