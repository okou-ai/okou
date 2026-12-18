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

/// A Unix socket has no RESET_STREAM. A local record with length zero is
/// an explicit FIN. Loss of the socket before that record cancels the stream.
/// Only payload bytes cross the QUIC connection.
#[cfg(unix)]
pub(crate) async fn bridge_local(
    mut socket: tokio::net::UnixStream,
    mut send: SendStream,
    mut recv: RecvStream,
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
            send.write_all(chunk).await.map_err(io::Error::other)?;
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
    if tokio::try_join!(upload, download).is_err() {
        let code = iroh::endpoint::VarInt::from_u32(1);
        let _ = recv.stop(code);
        let _ = send.reset(code);
    }
}
