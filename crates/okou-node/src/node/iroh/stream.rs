//! Native QUIC bidirectional stream wrapper for Okou Tunnel v3.

#[cfg(unix)]
use std::io;
#[cfg(unix)]
use std::sync::atomic::{AtomicBool, Ordering};

use iroh::endpoint::{RecvStream, SendStream};

pub type IrohBiStream = tokio::io::Join<RecvStream, SendStream>;

/// Maximum payload per `streamProtocol: 4` local Unix socket record.
#[cfg(unix)]
pub(crate) const MAX_LOCAL_RECORD: usize = 64 * 1024;

/// Target send/receive buffer size for local `streamProtocol: 4` Unix sockets.
/// macOS defaults `net.local.stream.{send,recv}space` to 8 KiB, which causes
/// severe backpressure stalls on high-throughput transfers.
#[cfg(unix)]
const LOCAL_SOCKET_BUF_BYTES: libc::c_int = 512 * 1024;

/// Best-effort kernel socket buffer tuning for high-throughput local Unix streams.
#[cfg(unix)]
pub(crate) fn tune_unix_socket_buffers(socket: &tokio::net::UnixStream) {
    use std::os::fd::AsRawFd;
    let fd = socket.as_raw_fd();
    let size = LOCAL_SOCKET_BUF_BYTES;
    let len = std::mem::size_of_val(&size) as libc::socklen_t;
    let ptr = (&raw const size).cast::<libc::c_void>();
    // SAFETY: `fd` is a live Unix stream socket owned by `socket`, and `ptr`
    // points to a valid `c_int` of length `len`. Errors are ignored because
    // kernels may clamp or reject sizes above host-configured limits.
    unsafe {
        libc::setsockopt(fd, libc::SOL_SOCKET, libc::SO_SNDBUF, ptr, len);
        libc::setsockopt(fd, libc::SOL_SOCKET, libc::SO_RCVBUF, ptr, len);
    }
}

/// Only the local adapter uses these IDs. An abort travels on the existing
/// control pipe so it can interrupt a blocked data socket in either direction.
#[cfg(unix)]
pub(crate) async fn serve_local(
    conn: &iroh::endpoint::Connection,
    listener: tokio::net::UnixListener,
    cancellations: impl futures_util::Stream<Item = u32>,
) {
    use crate::node::session::MAX_STREAMS;
    use futures_util::{StreamExt, stream::FuturesUnordered};
    use tokio::io::AsyncWriteExt;
    use tokio_util::sync::CancellationToken;

    tokio::pin!(cancellations);
    let mut active = std::collections::HashMap::<u32, CancellationToken>::new();
    let mut streams = FuturesUnordered::new();
    let mut ids = 1..=u32::MAX;
    loop {
        tokio::select! {
            _ = conn.closed() => break,
            cancel = cancellations.next() => {
                let Some(id) = cancel else { break };
                if let Some(token) = active.get(&id) {
                    token.cancel();
                }
            }
            Some(id) = streams.next() => { active.remove(&id); }
            accepted = listener.accept(), if active.len() <= MAX_STREAMS => {
                let Ok((mut socket, _)) = accepted else { break };
                tune_unix_socket_buffers(&socket);
                // Never reuse a slot. A delayed abort cannot affect a sibling.
                let Some(id) = ids.next() else { break };
                let token = CancellationToken::new();
                active.insert(id,token.clone());
                streams.push(async move {
                    if socket.write_u32(id).await.is_ok()
                        && let Some(Ok((send,recv))) = token.run_until_cancelled(conn.open_bi()).await {
                        bridge_local(socket,send,recv,token).await;
                    }
                    id
                });
            }
        }
    }
}

/// A Unix socket has no RESET_STREAM. A local record with length zero is
/// an explicit FIN. Loss of the socket before that record cancels the stream.
/// Only payload bytes cross the QUIC connection.
#[cfg(unix)]
async fn bridge_local(
    mut socket: tokio::net::UnixStream,
    mut send: SendStream,
    mut recv: RecvStream,
    cancel: tokio_util::sync::CancellationToken,
) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt, BufReader};
    let (local_in, mut local_out) = socket.split();
    let mut local_in = BufReader::with_capacity(256 * 1024, local_in);
    let upload_finished = AtomicBool::new(false);
    let upload = async {
        let mut buf = vec![0u8; MAX_LOCAL_RECORD];
        loop {
            let len = local_in.read_u32().await? as usize;
            if len == 0 {
                send.finish().map_err(io::Error::other)?;
                upload_finished.store(true, Ordering::Release);
                return Ok(());
            }
            let chunk = buf.get_mut(..len).ok_or(io::ErrorKind::InvalidData)?;
            local_in.read_exact(chunk).await?;
            match send.write_all(chunk).await {
                Ok(()) => {}
                // STOP_SENDING only closes this direction. A short command
                // can stop reading stdin before its exit frame reaches us.
                Err(iroh::endpoint::WriteError::Stopped(code)) => {
                    let _ = send.reset(code);
                    upload_finished.store(true, Ordering::Release);
                    return Ok(());
                }
                Err(error) => return Err(io::Error::other(error)),
            }
        }
    };
    let download = async {
        let mut buf = vec![0u8; 4 + MAX_LOCAL_RECORD];
        loop {
            let payload = buf
                .get_mut(4..)
                .ok_or_else(|| io::Error::other("Local download buffer unavailable"))?;
            let Some(n) = recv.read(payload).await.map_err(io::Error::other)? else {
                break;
            };
            if n == 0 {
                continue;
            }
            let frame = buf
                .get_mut(..4 + n)
                .ok_or_else(|| io::Error::other("Local download frame out of bounds"))?;
            let (header, _) = frame.split_at_mut(4);
            header.copy_from_slice(&(n as u32).to_be_bytes());
            local_out.write_all(frame).await?;
        }
        local_out.write_all(&0u32.to_be_bytes()).await?;
        local_out.shutdown().await
    };
    let pump = async { tokio::try_join!(upload, download) };
    let code = iroh::endpoint::VarInt::from_u32(1);
    match cancel.run_until_cancelled(pump).await {
        Some(Ok(_)) => {}
        Some(Err(_)) => {
            let _ = recv.stop(code);
            if !upload_finished.load(Ordering::Acquire) {
                let _ = send.reset(code);
            }
        }
        None => {
            let _ = recv.stop(code);
            let _ = send.reset(code);
        }
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::bridge_local;
    use crate::node::iroh::endpoint::test_pair;
    use iroh::endpoint::VarInt;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::UnixStream;
    use tokio_util::sync::CancellationToken;

    #[tokio::test]
    async fn peer_stopping_input_still_delivers_response_and_fin() {
        let (_host, _client, client_conn, host_conn) = test_pair().await;
        let (mut send, recv) = client_conn.open_bi().await.unwrap();
        send.write_all(b"request").await.unwrap();
        let (mut reply, mut input) = host_conn.accept_bi().await.unwrap();
        let code = VarInt::from_u32(0);
        input.stop(code).unwrap();
        assert_eq!(send.stopped().await.unwrap(), Some(code));

        // A final stdin record arrives after the command stopped reading.
        let (mut local, socket) = UnixStream::pair().unwrap();
        local.write_all(&[0, 0, 0, 1, 42]).await.unwrap();
        socket.readable().await.unwrap();
        let bridge = bridge_local(socket, send, recv, CancellationToken::new());
        tokio::join!(biased; bridge, async {
            reply.write_all(b"x").await.unwrap();
            reply.finish().unwrap();
        });
        let mut response = Vec::new();
        local.read_to_end(&mut response).await.unwrap();
        assert_eq!(response, [0, 0, 0, 1, b'x', 0, 0, 0, 0]);
    }

    #[tokio::test]
    async fn clean_upload_fin_is_preserved_when_local_socket_closes_before_peer_fin() {
        let (_host, _client, client_conn, host_conn) = test_pair().await;
        let (send, recv) = client_conn.open_bi().await.unwrap();
        let (mut local, socket) = UnixStream::pair().unwrap();

        // Client writes payload + explicit 0-length FIN, then drops its Unix socket.
        local
            .write_all(&[0, 0, 0, 4, b'd', b'o', b'n', b'e'])
            .await
            .unwrap();
        local.write_all(&0u32.to_be_bytes()).await.unwrap();
        drop(local);

        let bridge = bridge_local(socket, send, recv, CancellationToken::new());
        let host = async {
            let (mut reply, mut input) = host_conn.accept_bi().await.unwrap();
            let received = input.read_to_end(64).await.unwrap();
            assert_eq!(received, b"done");
            reply.write_all(b"late").await.unwrap();
            let _ = reply.finish();
        };
        tokio::join!(bridge, host);
    }
}
