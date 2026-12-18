//! A CLI client owns one control socket. Every connection to its private
//! listener is a distinct stream, including the first (control) stream.
use std::str::FromStr;
use std::time::Duration;

use iroh::EndpointId;
use iroh::endpoint::{ConnectError, ConnectingError, ConnectionError};

use super::{
    frame::write_json,
    iroh::{
        TUNNEL_V3_ALPN,
        endpoint::{
            IrohEndpointConfig, build_endpoint, build_endpoint_addr, describe_connection_path,
        },
        identity::IrohIdentity,
        stream::bridge_local,
    },
    link_relay, link_ws,
    mux::{MuxClient, MuxError, OPEN_STREAM_TIMEOUT},
    sandbox::GuestEndpoint,
    session::MAX_STREAMS,
};
use crate::config::validate_wss_or_loopback;
use tokio::{
    io::{AsyncReadExt, DuplexStream},
    net::{UnixListener, UnixStream},
    task::JoinSet,
};

pub(super) struct DialV3Target {
    pub endpoint_id: String,
    pub relay_urls: Vec<String>,
    pub relay_token: Option<String>,
    pub direct_addrs: Vec<String>,
}

/// Dials a target node over native `iroh` QUIC (Okou Tunnel v3) and maps every
/// accepted connection on the private `streams.sock` directly to a native QUIC
/// bidirectional stream (zero Yamux, zero WebRTC).
pub(super) async fn dial_v3(mut control: UnixStream, target: DialV3Target) -> Result<(), String> {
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
            "streamProtocol": 3,
            "path": path,
            "transportPath": path_info.transport_path,
            "remoteAddr": path_info.remote_addr,
        }),
    )
    .await
    .map_err(|_| "Client closed")?;

    let mut streams = JoinSet::new();
    loop {
        tokio::select! {
            _ = control.read_u8() => break,
            Some(_) = streams.join_next() => {},
            _ = conn.closed() => break,
            result = listener.accept(), if streams.len() <= MAX_STREAMS => {
                let Ok((socket, _)) = result else { break; };
                let Ok((send, recv)) = conn.open_bi().await else { break; };
                streams.spawn(bridge_local(socket,send,recv));
            }
        }
    }
    streams.shutdown().await;
    conn.close(iroh::endpoint::VarInt::from_u32(0), b"client_closed");
    let _ = tokio::time::timeout(Duration::from_secs(2), endpoint.0.close()).await;
    Ok(())
}

pub(super) async fn dial(mut control: UnixStream, relay: &str) -> Result<(), String> {
    let url = validate_wss_or_loopback(relay)?;
    if !url
        .query_pairs()
        .any(|(key, value)| key == "role" && value == "client")
    {
        return Err("Expected client grant".into());
    }
    let (ws, _) = tokio::select! {
        _=control.read_u8()=>return Ok(()),
        result=link_relay::pair(url.as_ref(),None)=>result?,
    };
    let dir = tempfile::tempdir().map_err(|_| "Cannot create stream directory")?;
    let path = dir.path().join("streams.sock");
    let listener = UnixListener::bind(&path).map_err(|_| "Cannot bind stream socket")?;
    write_json(&mut control, &serde_json::json!({"path":path}))
        .await
        .map_err(|_| "Client closed")?;
    link_ws::pump(ws, |io| multiplex(io, control, listener)).await;
    Ok(())
}

async fn multiplex(io: DuplexStream, mut control: UnixStream, listener: UnixListener) -> String {
    let mux = MuxClient::new(io, MAX_STREAMS + 1);
    let mut streams = JoinSet::new();
    loop {
        tokio::select! {
            _=control.read_u8()=>return "Client closed".into(),
            Some(_)=streams.join_next()=>{},
            _=mux.closed()=>return "Relay closed".into(),
            result=listener.accept(),if streams.len()<=MAX_STREAMS=>{
                let Ok((mut socket,_))=result else {return "Client listener closed".into();};
                let mut stream = match mux.open_stream(OPEN_STREAM_TIMEOUT).await {
                    Ok(stream) => stream,
                    Err(MuxError::Closed) => return "Relay closed".into(),
                    Err(MuxError::TooManyStreams | MuxError::TimedOut) => {
                        return "Cannot open stream".into();
                    }
                };
                streams.spawn(async move {
                    tokio::io::copy_bidirectional(&mut socket,&mut stream).await
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{future::poll_fn, time::Duration};
    use tokio::{io::AsyncWriteExt, sync::oneshot};
    use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};
    use yamux::{Config, Connection, Mode};

    #[tokio::test]
    async fn multiplex_forwards_streams_and_reports_relay_close_promptly() {
        let dir = tempfile::tempdir().unwrap();
        let sock_path = dir.path().join("streams.sock");
        let listener = UnixListener::bind(&sock_path).unwrap();
        let (control_server, _control_client) = UnixStream::pair().unwrap();
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let (close_server_tx, mut close_server_rx) = oneshot::channel::<()>();

        let mux_task = tokio::spawn(multiplex(client_io, control_server, listener));

        let server_task = tokio::spawn(async move {
            let mut config = Config::default();
            config.set_max_num_streams(MAX_STREAMS + 1);
            let mut conn = Connection::new(server_io.compat(), config, Mode::Server);
            let mut echo_tasks = JoinSet::new();
            loop {
                tokio::select! {
                    _ = &mut close_server_rx => break,
                    Some(_) = echo_tasks.join_next() => {}
                    next = poll_fn(|cx| conn.poll_next_inbound(cx)) => {
                        let Some(Ok(stream)) = next else { break };
                        let mut stream = stream.compat();
                        echo_tasks.spawn(async move {
                            let mut buf = [0u8; 4];
                            if stream.read_exact(&mut buf).await.is_ok() {
                                let _ = stream.write_all(&buf).await;
                                let _ = stream.shutdown().await;
                            }
                        });
                    }
                }
            }
        });

        for payload in [b"one!", b"two!"] {
            let mut local = UnixStream::connect(&sock_path).await.unwrap();
            local.write_all(payload).await.unwrap();
            let mut reply = [0u8; 4];
            tokio::time::timeout(Duration::from_secs(2), local.read_exact(&mut reply))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(&reply, payload);
        }

        // Server exits and drops its Yamux connection; multiplex must return "Relay closed".
        let _ = close_server_tx.send(());
        server_task.await.unwrap();
        let reason = tokio::time::timeout(Duration::from_secs(2), mux_task)
            .await
            .expect("multiplex should exit promptly when relay disconnects")
            .unwrap();
        assert_eq!(reason, "Relay closed");
    }
}
