//! Native QUIC bidirectional stream wrapper for Okou Tunnel v3.

use std::io;
use std::pin::Pin;
use std::task::{Context, Poll};

use iroh::endpoint::{RecvStream, SendStream};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

/// Pairs an `iroh` QUIC `SendStream` and `RecvStream` into a single `AsyncRead + AsyncWrite`
/// stream with zero Yamux framing or intermediate channel copies.
pub struct IrohBiStream {
    send: SendStream,
    recv: RecvStream,
    send_closed: bool,
    recv_closed: bool,
}

impl IrohBiStream {
    pub fn new(send: SendStream, recv: RecvStream) -> Self {
        Self {
            send,
            recv,
            send_closed: false,
            recv_closed: false,
        }
    }

    pub fn into_split(self) -> (SendStream, RecvStream) {
        (self.send, self.recv)
    }

    /// Completes on a peer STOP_SENDING, connection loss, or acknowledgement of our FIN.
    pub(crate) fn send_finished(&self) -> impl Future<Output = ()> + use<> {
        let stopped = self.send.stopped();
        async move {
            let _ = stopped.await;
        }
    }

    /// Returns whether both halves have closed.
    pub fn is_closed(&self) -> bool {
        self.send_closed && self.recv_closed
    }
}

impl AsyncRead for IrohBiStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if buf.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }
        let before = buf.filled().len();
        match Pin::new(&mut self.recv).poll_read(cx, buf) {
            Poll::Ready(Ok(())) => {
                if buf.filled().len() == before {
                    self.recv_closed = true;
                }
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(err)) => {
                self.recv_closed = true;
                Poll::Ready(Err(err))
            }
            Poll::Pending => Poll::Pending,
        }
    }
}

impl AsyncWrite for IrohBiStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        AsyncWrite::poll_write(Pin::new(&mut self.send), cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        AsyncWrite::poll_flush(Pin::new(&mut self.send), cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match AsyncWrite::poll_shutdown(Pin::new(&mut self.send), cx) {
            Poll::Ready(Ok(())) => {
                self.send_closed = true;
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(err)) => {
                self.send_closed = true;
                Poll::Ready(Err(err))
            }
            Poll::Pending => Poll::Pending,
        }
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
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (mut local_in, mut local_out) = socket.split();
    let upload = async {
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let len = local_in.read_u32().await? as usize;
            if len == 0 {
                return send.finish().map_err(io::Error::other);
            }
            let chunk = buf.get_mut(..len).ok_or(io::ErrorKind::InvalidData)?;
            local_in.read_exact(chunk).await?;
            match send.write_all(chunk).await {
                Ok(()) => {}
                // STOP_SENDING only closes this direction. A short command
                // can stop reading stdin before its exit frame reaches us.
                Err(iroh::endpoint::WriteError::Stopped(code)) => {
                    let _ = send.reset(code);
                    return Ok(());
                }
                Err(error) => return Err(io::Error::other(error)),
            }
        }
    };
    let download = async {
        let mut buf = vec![0u8; 64 * 1024];
        while let Some(n) = recv.read(&mut buf).await.map_err(io::Error::other)? {
            let chunk = buf.get(..n).ok_or(io::ErrorKind::InvalidData)?;
            local_out.write_u32(n as u32).await?;
            local_out.write_all(chunk).await?;
        }
        local_out.write_u32(0).await?;
        local_out.shutdown().await
    };
    let pump = async { tokio::try_join!(upload, download) };
    if !matches!(cancel.run_until_cancelled(pump).await, Some(Ok(_))) {
        let code = iroh::endpoint::VarInt::from_u32(1);
        let _ = recv.stop(code);
        let _ = send.reset(code);
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::bridge_local;
    use crate::node::iroh::TUNNEL_V3_ALPN;
    use iroh::endpoint::{VarInt, presets};
    use iroh::{Endpoint, EndpointAddr};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::UnixStream;
    use tokio_util::sync::CancellationToken;

    #[tokio::test]
    async fn peer_stopping_input_still_delivers_response_and_fin() {
        let host = Endpoint::builder(presets::Minimal)
            .alpns(vec![TUNNEL_V3_ALPN.to_vec()])
            .clear_ip_transports()
            .bind_addr("127.0.0.1:0")
            .unwrap()
            .bind()
            .await
            .unwrap();
        let client = Endpoint::builder(presets::Minimal).bind().await.unwrap();
        let addr = EndpointAddr::new(host.id())
            .with_ip_addr(host.bound_sockets().into_iter().next().unwrap());
        let (connected, accepted) = tokio::join!(client.connect(addr, TUNNEL_V3_ALPN), async {
            host.accept().await.unwrap().await
        });
        let (client_conn, host_conn) = (connected.unwrap(), accepted.unwrap());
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
}
