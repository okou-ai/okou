//! Single-driver Yamux client multiplexer.
//!
//! `yamux 0.14.1` only removes dropped streams (`on_drop_stream`) and processes
//! remote ACKs inside `Connection::poll_next_inbound`, and treats any error from
//! `poll_new_outbound` (including `TooManyStreams`) as fatal to the connection.
//! Running one dedicated driver task that continuously drives `poll_next_inbound`
//! before servicing bounded `open_stream` requests prevents dropped-stream leaks,
//! ACK-backlog stalls, and hangs on peer disconnect.

use std::{future::poll_fn, task::Poll, time::Duration};

use tokio::{
    io::{AsyncRead, AsyncWrite},
    sync::{mpsc, oneshot, watch},
    task::JoinHandle,
    time::timeout,
};
use tokio_util::compat::{Compat, FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};
use yamux::{Config, Connection, ConnectionError, Mode, Stream};

/// Default timeout for opening a single outbound Yamux stream.
pub(crate) const OPEN_STREAM_TIMEOUT: Duration = Duration::from_secs(10);

const OPEN_REQUEST_QUEUE: usize = 32;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum MuxError {
    /// The underlying Yamux connection closed, errored, or received an unexpected inbound stream.
    Closed,
    /// Opening a new outbound stream hit the configured `max_num_streams` limit.
    TooManyStreams,
    /// Opening a new outbound stream did not finish within the caller's timeout.
    TimedOut,
}

type OpenRequest = oneshot::Sender<Result<Compat<Stream>, MuxError>>;

struct ClosedGuard(watch::Sender<bool>);

impl Drop for ClosedGuard {
    fn drop(&mut self) {
        self.0.send_replace(true);
    }
}

/// Client-side Yamux multiplexer driven by one background task.
///
/// Dropping `MuxClient` aborts its driver task so the underlying transport closes immediately.
pub(crate) struct MuxClient {
    requests: mpsc::Sender<OpenRequest>,
    closed: watch::Receiver<bool>,
    driver: JoinHandle<()>,
}

impl MuxClient {
    pub(crate) fn new<T>(io: T, max_streams: usize) -> Self
    where
        T: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    {
        let mut config = Config::default();
        config.set_max_num_streams(max_streams);
        let conn = Connection::new(io.compat(), config, Mode::Client);
        let (requests_tx, requests_rx) = mpsc::channel(OPEN_REQUEST_QUEUE);
        let (closed_tx, closed_rx) = watch::channel(false);
        let driver = tokio::spawn(drive(conn, requests_rx, closed_tx));
        Self {
            requests: requests_tx,
            closed: closed_rx,
            driver,
        }
    }

    pub(crate) async fn open_stream(
        &self,
        open_timeout: Duration,
    ) -> Result<Compat<Stream>, MuxError> {
        let (tx, rx) = oneshot::channel();
        timeout(open_timeout, async {
            self.requests.send(tx).await.map_err(|_| MuxError::Closed)?;
            rx.await.map_err(|_| MuxError::Closed)?
        })
        .await
        .map_err(|_| MuxError::TimedOut)?
    }

    /// Resolves once the underlying Yamux driver stops for any reason.
    ///
    /// Cancel-safe for use inside `tokio::select!` loops.
    pub(crate) async fn closed(&self) {
        let mut rx = self.closed.clone();
        let _ = rx.wait_for(|closed| *closed).await;
    }
}

impl Drop for MuxClient {
    fn drop(&mut self) {
        self.driver.abort();
    }
}

async fn drive<T>(
    mut conn: Connection<Compat<T>>,
    mut requests: mpsc::Receiver<OpenRequest>,
    closed_tx: watch::Sender<bool>,
) where
    T: AsyncRead + AsyncWrite + Unpin,
{
    let _closed = ClosedGuard(closed_tx);
    let mut pending_open: Option<OpenRequest> = None;

    poll_fn(|cx| {
        loop {
            // Always drive `poll_next_inbound` first to pump stream I/O, reap dropped
            // streams via `on_drop_stream`, process remote ACKs, and surface disconnects.
            // In tunnel v2 only clients open streams; any inbound stream from the server
            // terminates the connection.
            match conn.poll_next_inbound(cx) {
                Poll::Ready(None | Some(Err(_)) | Some(Ok(_))) => return Poll::Ready(()),
                Poll::Pending => {}
            }

            if let Some(reply) = pending_open.as_ref()
                && reply.is_closed()
            {
                pending_open = None;
            }

            if pending_open.is_none() {
                match requests.poll_recv(cx) {
                    Poll::Ready(Some(reply)) => {
                        if reply.is_closed() {
                            continue;
                        }
                        pending_open = Some(reply);
                    }
                    Poll::Ready(None) => return Poll::Ready(()),
                    Poll::Pending => return Poll::Pending,
                }
            }

            match conn.poll_new_outbound(cx) {
                Poll::Ready(Ok(stream)) => {
                    if let Some(reply) = pending_open.take() {
                        // If the caller dropped between the check above and here, `send` drops
                        // `stream` and the next loop iteration reaps it via `poll_next_inbound`.
                        let _ = reply.send(Ok(stream.compat()));
                    }
                }
                Poll::Ready(Err(err)) => {
                    // In yamux 0.14.1, any error from `poll_new_outbound` (including
                    // `TooManyStreams`) moves the connection into fatal `Cleanup` -> `Closed`.
                    let mapped = match err {
                        ConnectionError::TooManyStreams => MuxError::TooManyStreams,
                        _ => MuxError::Closed,
                    };
                    if let Some(reply) = pending_open.take() {
                        let _ = reply.send(Err(mapped));
                    }
                    return Poll::Ready(());
                }
                Poll::Pending => {
                    if let Some(reply) = pending_open.as_mut()
                        && reply.poll_closed(cx).is_ready()
                    {
                        pending_open = None;
                        continue;
                    }
                    return Poll::Pending;
                }
            }
        }
    })
    .await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn reclaims_dropped_stream_under_max_num_streams() {
        let (client_io, _server_io) = tokio::io::duplex(4096);
        let mux = MuxClient::new(client_io, 2);

        let _control = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();
        let data = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();
        drop(data);

        // Without driving `poll_next_inbound`, yamux would reject this with `TooManyStreams`.
        let _next = mux
            .open_stream(OPEN_STREAM_TIMEOUT)
            .await
            .expect("should reclaim dropped stream slot");
    }

    #[tokio::test]
    async fn fails_promptly_when_peer_disconnects() {
        let (client_io, server_io) = tokio::io::duplex(4096);
        let mux = MuxClient::new(client_io, 4);

        let _control = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();
        drop(server_io);

        timeout(Duration::from_secs(2), mux.closed())
            .await
            .expect("closed() should resolve promptly when peer disconnects");
        assert_eq!(
            mux.open_stream(Duration::from_secs(2)).await.unwrap_err(),
            MuxError::Closed
        );
    }

    #[tokio::test]
    async fn closes_on_unexpected_server_initiated_stream() {
        let (client_io, server_io) = tokio::io::duplex(4096);
        let mux = MuxClient::new(client_io, 4);

        let server_task = tokio::spawn(async move {
            let mut server = Connection::new(server_io.compat(), Config::default(), Mode::Server);
            let mut stream = poll_fn(|cx| server.poll_new_outbound(cx))
                .await
                .unwrap()
                .compat();
            // Writing triggers the SYN frame toward the client.
            tokio::select! {
                _ = stream.write_all(b"unexpected") => {}
                _ = poll_fn(|cx| server.poll_next_inbound(cx)) => {}
            }
            let _ = poll_fn(|cx| server.poll_next_inbound(cx)).await;
        });

        timeout(Duration::from_secs(2), mux.closed())
            .await
            .expect("unexpected inbound stream should close MuxClient promptly");
        assert_eq!(
            mux.open_stream(Duration::from_secs(1)).await.unwrap_err(),
            MuxError::Closed
        );
        server_task.await.unwrap();
    }

    #[tokio::test]
    async fn exceeds_max_streams_fails_immediately_without_hanging() {
        let (client_io, _server_io) = tokio::io::duplex(4096);
        let mux = MuxClient::new(client_io, 2);

        let _s1 = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();
        let _s2 = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();

        let err = timeout(Duration::from_secs(1), mux.open_stream(OPEN_STREAM_TIMEOUT))
            .await
            .expect("TooManyStreams must fail immediately instead of hanging until open_timeout")
            .unwrap_err();
        assert_eq!(err, MuxError::TooManyStreams);
        timeout(Duration::from_secs(1), mux.closed())
            .await
            .expect("driver should exit after fatal TooManyStreams");
    }

    #[tokio::test]
    async fn timeout_under_ack_backlog_cancels_cleanly_and_recovers() {
        let (client_io, _server_io) = tokio::io::duplex(1024 * 1024);
        let mux = MuxClient::new(client_io, 512);

        // yamux::MAX_ACK_BACKLOG is 256 unacknowledged outbound streams.
        let mut held = Vec::with_capacity(256);
        for _ in 0..256 {
            held.push(mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap());
        }

        let timed_out = mux
            .open_stream(Duration::from_millis(30))
            .await
            .unwrap_err();
        assert_eq!(timed_out, MuxError::TimedOut);

        // Dropping one held stream drops ack_backlog below 256 so the next open succeeds.
        held.pop();
        let mut recovered = mux
            .open_stream(Duration::from_secs(2))
            .await
            .expect("should recover cleanly after timed-out open");
        recovered.write_all(b"ok").await.unwrap();
        drop(recovered);
        drop(held);
    }

    #[tokio::test]
    async fn dropping_mux_client_closes_underlying_transport_promptly() {
        let (client_io, mut server_io) = tokio::io::duplex(4096);
        let mux = MuxClient::new(client_io, 4);
        let _stream = mux.open_stream(OPEN_STREAM_TIMEOUT).await.unwrap();
        drop(mux);

        let mut buf = Vec::new();
        timeout(Duration::from_secs(1), server_io.read_to_end(&mut buf))
            .await
            .expect("dropping MuxClient should close transport immediately")
            .unwrap();
    }
}
