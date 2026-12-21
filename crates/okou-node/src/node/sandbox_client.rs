//! A CLI client owns one control socket. Every connection to its private
//! listener is a distinct stream, including the first (control) stream.
use std::str::FromStr;
use std::time::Duration;

use iroh::EndpointId;
use iroh::endpoint::{ConnectError, ConnectingError, ConnectionError};
use tokio_util::sync::CancellationToken;

use super::{
    frame::write_json,
    iroh::{
        TUNNEL_V3_ALPN,
        endpoint::{
            IrohEndpointConfig, build_endpoint, build_endpoint_addr, describe_connection_path,
        },
        identity::IrohIdentity,
        stream::serve_local,
    },
    sandbox::GuestEndpoint,
};
use tokio::{
    io::AsyncReadExt,
    net::{UnixListener, UnixStream},
};

pub(super) struct DialV3Target {
    pub endpoint_id: String,
    pub relay_urls: Vec<String>,
    pub relay_token: Option<String>,
    pub direct_addrs: Vec<String>,
}

/// Dials a target node over native `iroh` QUIC (Okou Tunnel v3) and maps every
/// accepted connection on the private `streams.sock` directly to a native QUIC
/// bidirectional stream.
pub(super) async fn dial_v3(
    mut control: UnixStream,
    target: DialV3Target,
    shutdown: &CancellationToken,
) -> Result<(), String> {
    // Only fixed diagnostic codes cross the Guest boundary. Upstream errors
    // can contain target addresses, tokens or peer-controlled close reasons.
    let setup = async {
        let target_id =
            EndpointId::from_str(&target.endpoint_id).map_err(|_| "invalid_endpoint")?;
        let addr = build_endpoint_addr(target_id, &target.relay_urls, &target.direct_addrs)
            .map_err(|_| "invalid_address")?;
        let endpoint = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                relay_urls: target.relay_urls,
                relay_auth_token: target.relay_token,
                ..Default::default()
            },
        )
        .await
        .map_err(|_| "endpoint_setup")?;
        let endpoint = GuestEndpoint(endpoint);
        let conn = tokio::time::timeout(
            Duration::from_secs(15),
            endpoint.0.connect(addr, TUNNEL_V3_ALPN),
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
        })?;
        let dir = tempfile::tempdir().map_err(|_| "stream_socket")?;
        let path = dir.path().join("streams.sock");
        let listener = UnixListener::bind(&path).map_err(|_| "stream_socket")?;
        Ok::<_, &'static str>((endpoint, conn, dir, path, listener))
    };
    let (endpoint, conn, _dir, path, listener) = tokio::select! {
        _ = shutdown.cancelled() => return Ok(()),
        _ = control.read_u8() => return Ok(()),
        result = setup => match result {
            Ok(ready) => ready,
            Err(code) => {
                let _ = write_json(&mut control, &serde_json::json!({"error": code})).await;
                return Err(format!("Guest QUIC dial failed: {code}"));
            }
        }
    };
    let path_info = describe_connection_path(&conn);
    write_json(
        &mut control,
        &serde_json::json!({
            "streamProtocol": 4,
            "path": path,
            "transportPath": path_info.transport_path,
            "remoteAddr": path_info.remote_addr,
        }),
    )
    .await
    .map_err(|_| "Client closed")?;

    let cancellations = futures_util::stream::unfold(control, |mut control| async move {
        let id = control.read_u32().await.ok()?;
        Some((id, control))
    });
    // Run shutdown must reach the same bounded QUIC close as a CLI disconnect.
    tokio::select! {
        _ = shutdown.cancelled() => (),
        _ = serve_local(&conn, listener, cancellations) => (),
    }
    conn.close(iroh::endpoint::VarInt::from_u32(0), b"client_closed");
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.0.close()).await;
    Ok(())
}
