//! Shared L1 carrier bidirectional bridge with bounded outbound draining and
//! clean stalled-peer teardown semantics.

use std::time::Duration;

use tokio::io::{DuplexStream, ReadHalf, WriteHalf};

/// Size of the in-memory duplex buffer between an L1 carrier and the L2 session.
pub(super) const BRIDGE_BUFFER_BYTES: usize = 64 * 1024;

/// Maximum window allowed to flush buffered outbound frames (such as `Control::Error`
/// or `Control::Goaway`) after `run` exits, and to complete the carrier close handshake.
pub(super) const DRAIN_TIMEOUT: Duration = Duration::from_secs(1);

/// How a bidirectional carrier bridge terminated.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum BridgeTermination {
    /// `run` finished and all outbound bytes drained within the drain window.
    Drained,
    /// `run` finished, but outbound bytes did not finish draining before the timeout.
    DrainTimedOut,
    /// Outbound transmission failed with a carrier/write error.
    TransmitFailed,
    /// Inbound carrier closed or reported a peer/control termination.
    PeerClosed,
}

impl BridgeTermination {
    /// Whether the carrier should attempt its bounded graceful close/shutdown handshake.
    ///
    /// Skipped when draining timed out (peer stalled on backpressure) or when the outbound
    /// transmit path already failed.
    pub(super) fn should_graceful_close(self) -> bool {
        matches!(self, Self::Drained | Self::PeerClosed)
    }
}

/// Output of [`run_bridge`], pairing the termination value with how the bridge ended.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct BridgeOutcome<T> {
    pub(super) value: T,
    pub(super) termination: BridgeTermination,
}

enum SelectEvent<T> {
    PeerClosed(T),
    TransmitFailed(T),
    TransmitDrained,
    ServeFinished(T),
}

/// Bridges an L1 carrier's inbound (`receive`) and outbound (`transmit`) tasks with a
/// session/client future (`run`) over an in-memory [`DuplexStream`].
///
/// Semantics enforced identically for every L1 carrier:
/// - `receive` returns `Some(reason)` when the peer closes or sends a terminal control
///   event, or `None` when writing into the duplex pipe fails because `run` already dropped
///   its transport (in which case `receive` is disabled rather than aborting outbound drain).
/// - `transmit` returns `Ok(())` on clean EOF of the duplex read half, or `Err(reason)` on
///   carrier write failure.
/// - When `run` finishes, its transport handle is dropped before entering the bounded
///   `drain_timeout` window on `transmit`, and `receive` is dropped so a late peer close
///   cannot abort outbound flushing.
/// - When `transmit` observes clean EOF slightly before `run` returns (for example after
///   Yamux shuts down its write half during `poll_close`), `receive` is dropped and `run`
///   is awaited to completion so its return value is preserved.
pub(super) async fn run_bridge<T, RecvF, TxF, RunF>(
    drain_timeout: Duration,
    receive: impl FnOnce(WriteHalf<DuplexStream>) -> RecvF,
    transmit: impl FnOnce(ReadHalf<DuplexStream>) -> TxF,
    run: impl FnOnce(DuplexStream) -> RunF,
) -> BridgeOutcome<T>
where
    RecvF: Future<Output = Option<T>>,
    TxF: Future<Output = Result<(), T>>,
    RunF: Future<Output = T>,
{
    let (transport, socket) = tokio::io::duplex(BRIDGE_BUFFER_BYTES);
    let (output, input) = tokio::io::split(socket);
    let transmit = transmit(output);
    // Wrap `run(transport)` so the future owning `transport` drops before
    // entering the bounded outbound drain timeout.
    let serve = async move { run(transport).await };
    tokio::pin!(transmit);
    tokio::pin!(serve);

    let event = {
        let receive = receive(input);
        tokio::pin!(receive);
        let mut receive_active = true;
        loop {
            tokio::select! {
                result = &mut receive, if receive_active => match result {
                    Some(value) => break SelectEvent::PeerClosed(value),
                    None => receive_active = false,
                },
                result = &mut transmit => match result {
                    Ok(()) => break SelectEvent::TransmitDrained,
                    Err(value) => break SelectEvent::TransmitFailed(value),
                },
                value = &mut serve => break SelectEvent::ServeFinished(value),
            }
        }
    };

    match event {
        SelectEvent::PeerClosed(value) => BridgeOutcome {
            value,
            termination: BridgeTermination::PeerClosed,
        },
        SelectEvent::TransmitFailed(value) => BridgeOutcome {
            value,
            termination: BridgeTermination::TransmitFailed,
        },
        SelectEvent::TransmitDrained => BridgeOutcome {
            value: serve.await,
            termination: BridgeTermination::Drained,
        },
        SelectEvent::ServeFinished(value) => {
            let termination = match tokio::time::timeout(drain_timeout, &mut transmit).await {
                Ok(Ok(())) => BridgeTermination::Drained,
                Ok(Err(_)) => BridgeTermination::TransmitFailed,
                Err(_) => BridgeTermination::DrainTimedOut,
            };
            BridgeOutcome { value, termination }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::sync::oneshot;

    #[tokio::test]
    async fn clean_exit_drains_outbound_bytes_and_allows_graceful_close() {
        let sent = Arc::new(Mutex::new(Vec::new()));
        let sent_tx = sent.clone();
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| std::future::pending::<Option<&'static str>>(),
            |mut output| async move {
                let mut buf = Vec::new();
                output.read_to_end(&mut buf).await.unwrap();
                sent_tx.lock().unwrap().extend_from_slice(&buf);
                Ok(())
            },
            |mut io| async move {
                io.write_all(b"final-control-frame").await.unwrap();
                io.flush().await.unwrap();
                "going_away"
            },
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "going_away",
                termination: BridgeTermination::Drained,
            }
        );
        assert!(outcome.termination.should_graceful_close());
        assert_eq!(*sent.lock().unwrap(), b"final-control-frame");
    }

    #[tokio::test]
    async fn stalled_transmit_times_out_and_skips_graceful_close() {
        let outcome = tokio::time::timeout(
            Duration::from_secs(2),
            run_bridge(
                Duration::from_millis(40),
                |input| async move {
                    let _keep = input;
                    std::future::pending::<Option<&'static str>>().await
                },
                |output| async move {
                    let _keep = output;
                    std::future::pending::<Result<(), &'static str>>().await
                },
                |mut io| async move {
                    io.write_all(b"stuck-frame").await.unwrap();
                    "access_revoked"
                },
            ),
        )
        .await
        .expect("bridge must time out promptly when transmit stalls");

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "access_revoked",
                termination: BridgeTermination::DrainTimedOut,
            }
        );
        assert!(!outcome.termination.should_graceful_close());
    }

    #[tokio::test]
    async fn transmit_error_before_run_exits_skips_graceful_close() {
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| std::future::pending::<Option<&'static str>>(),
            |_output| async { Err("link closed") },
            |_io| std::future::pending::<&'static str>(),
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "link closed",
                termination: BridgeTermination::TransmitFailed,
            }
        );
        assert!(!outcome.termination.should_graceful_close());
    }

    #[tokio::test]
    async fn transmit_error_during_post_exit_drain_preserves_run_value_and_skips_close() {
        let (fail_tx, fail_rx) = oneshot::channel::<()>();
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| std::future::pending::<Option<&'static str>>(),
            |mut output| async move {
                let mut byte = [0u8; 1];
                let _ = output.read(&mut byte).await;
                let _ = fail_rx.await;
                Err("write failed")
            },
            |mut io| async move {
                io.write_all(b"frame").await.unwrap();
                let _ = fail_tx.send(());
                "access_revoked"
            },
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "access_revoked",
                termination: BridgeTermination::TransmitFailed,
            }
        );
        assert!(!outcome.termination.should_graceful_close());
    }

    #[tokio::test]
    async fn peer_close_returns_peer_reason_and_allows_graceful_close() {
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| async { Some("relay closed") },
            |_output| std::future::pending::<Result<(), &'static str>>(),
            |_io| std::future::pending::<&'static str>(),
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "relay closed",
                termination: BridgeTermination::PeerClosed,
            }
        );
        assert!(outcome.termination.should_graceful_close());
    }

    #[tokio::test]
    async fn early_transmit_eof_preserves_serve_return_value() {
        let (tx_done_tx, tx_done_rx) = oneshot::channel::<()>();
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| std::future::pending::<Option<&'static str>>(),
            |mut output| async move {
                let mut buf = Vec::new();
                output.read_to_end(&mut buf).await.unwrap();
                assert_eq!(buf, b"goaway");
                let _ = tx_done_tx.send(());
                Ok(())
            },
            |mut io| async move {
                io.write_all(b"goaway").await.unwrap();
                io.shutdown().await.unwrap();
                // Wait until transmit has already observed EOF and returned Ok(()).
                tx_done_rx.await.unwrap();
                "access_revoked"
            },
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "access_revoked",
                termination: BridgeTermination::Drained,
            }
        );
        assert!(outcome.termination.should_graceful_close());
    }

    #[tokio::test]
    async fn receive_returning_none_does_not_abort_drain_or_repoll() {
        let (recv_done_tx, recv_done_rx) = oneshot::channel::<()>();
        let outcome = run_bridge(
            Duration::from_millis(200),
            |_input| async move {
                let _ = recv_done_tx.send(());
                None
            },
            |mut output| async move {
                let mut buf = Vec::new();
                output.read_to_end(&mut buf).await.unwrap();
                assert_eq!(buf, b"bye");
                Ok(())
            },
            |mut io| async move {
                recv_done_rx.await.unwrap();
                // Yield so the bridge select loop runs again with `receive` disabled.
                tokio::task::yield_now().await;
                io.write_all(b"bye").await.unwrap();
                io.flush().await.unwrap();
                "done"
            },
        )
        .await;

        assert_eq!(
            outcome,
            BridgeOutcome {
                value: "done",
                termination: BridgeTermination::Drained,
            }
        );
    }
}
