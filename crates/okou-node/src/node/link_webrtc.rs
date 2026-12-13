//! Optional remote carrier. Only signaling uses Ably. DTLS authenticates
//! the SDP fingerprint and the existing tunnel handshake verifies the ticket.
use std::{sync::Arc, time::Duration};

use reqwest::Client;
use serde::Deserialize;
use tokio::{io, sync::mpsc, time};
use tokio_util::sync::CancellationToken;
use webrtc::{
    api::{APIBuilder, setting_engine::SettingEngine},
    data::data_channel::PollDataChannel,
    ice_transport::ice_server::RTCIceServer,
    peer_connection::{
        RTCPeerConnection, configuration::RTCConfiguration,
        sdp::session_description::RTCSessionDescription,
    },
};

use super::{
    carrier::{self, BridgeTermination},
    context::NodeContext,
    session::{self, LinkKind},
};

const CHANNEL: &str = "okou-node-v2";
const SETUP_TIMEOUT: Duration = Duration::from_secs(15);
const SCTP_CHUNK_BYTES: usize = 16 * 1024;

#[derive(Deserialize)]
struct Message {
    data: String,
}

async fn read_sdp(client: &Client, url: &str, token: &str) -> Option<String> {
    let mut delay = Duration::from_millis(150);
    loop {
        let messages = client
            .get(url)
            .bearer_auth(token)
            .send()
            .await
            .ok()?
            .error_for_status()
            .ok()?
            .json::<Vec<Message>>()
            .await
            .ok()?;
        if let Some(message) = messages.into_iter().next() {
            return Some(message.data);
        }
        time::sleep(delay).await;
        delay = (delay * 2).min(Duration::from_secs(1));
    }
}

async fn peer(config: RTCConfiguration) -> webrtc::error::Result<RTCPeerConnection> {
    let mut settings = SettingEngine::default();
    settings.detach_data_channels();
    APIBuilder::new()
        .with_setting_engine(settings)
        .build()
        .new_peer_connection(config)
        .await
}

async fn answer(
    pc: &RTCPeerConnection,
    offer: String,
    ready: mpsc::Sender<PollDataChannel>,
) -> webrtc::error::Result<String> {
    pc.on_data_channel(Box::new(move |dc| {
        let ready = ready.clone();
        Box::pin(async move {
            if dc.label() != CHANNEL
                || !dc.ordered()
                || dc.max_retransmits().is_some()
                || dc.max_packet_lifetime().is_some()
            {
                let _ = dc.close().await;
                return;
            }
            let channel = dc.clone();
            dc.on_open(Box::new(move || {
                Box::pin(async move {
                    if let Ok(detached) = channel.detach().await {
                        let mut stream = PollDataChannel::new(detached);
                        stream.set_read_buf_capacity(16 * 1024);
                        let _ = ready.try_send(stream);
                    }
                })
            }));
        })
    }));
    pc.set_remote_description(RTCSessionDescription::offer(offer)?)
        .await?;
    let answer = pc.create_answer(None).await?;
    let mut gathered = pc.gathering_complete_promise().await;
    pc.set_local_description(answer).await?;
    let _ = gathered.recv().await;
    Ok(pc
        .local_description()
        .await
        .ok_or(webrtc::Error::new("Missing local SDP".to_owned()))?
        .sdp)
}

async fn connect(pc: &RTCPeerConnection, pipe_id: &str, token: &str) -> Option<PollDataChannel> {
    let client = Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .ok()?;
    let base = format!("https://rest.ably.io/channels/okou-rtc-{pipe_id}");
    let offer = read_sdp(&client, &format!("{base}-offer/messages?limit=1"), token).await?;
    let (tx, mut rx) = mpsc::channel(1);
    let sdp = answer(pc, offer, tx).await.ok()?;
    client
        .post(format!("{base}-answer/messages"))
        .bearer_auth(token)
        .json(&serde_json::json!({"name": "answer", "data": sdp}))
        .send()
        .await
        .ok()?
        .error_for_status()
        .ok()?;
    rx.recv().await
}

pub(super) async fn run_on(
    pipe_id: &str,
    token: &str,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
    kind: LinkKind,
    deadline: Option<u64>,
) {
    let Ok(pc) = remote_peer().await else { return };
    let expiry = async {
        if let Some(end) = deadline {
            time::sleep(Duration::from_secs(
                end.saturating_sub(super::ticket::now_unix()),
            ))
            .await;
        } else {
            std::future::pending::<()>().await;
        }
    };
    tokio::pin!(expiry);
    let channel = tokio::select! {
        () = &mut expiry => None,
        () = cancel.cancelled() => None,
        result = time::timeout(SETUP_TIMEOUT, connect(&pc, pipe_id, token)) => {
            result.ok().flatten()
        }
    };
    if let Some(channel) = channel {
        bridge(channel, |io| async {
            tokio::select! {
                () = &mut expiry => {}
                () = cancel.cancelled() => {}
                _ = session::run(io, ctx, kind) => {}
            }
        })
        .await;
    }
    let _ = pc.close().await;
}

async fn remote_peer() -> webrtc::error::Result<RTCPeerConnection> {
    let config = RTCConfiguration {
        ice_servers: vec![RTCIceServer {
            urls: vec!["stun:stun.cloudflare.com:3478".to_string()],
            ..Default::default()
        }],
        ..Default::default()
    };
    peer(config).await
}

async fn copy_chunks<R, W>(reader: &mut R, writer: &mut W) -> io::Result<()>
where
    R: io::AsyncRead + Unpin,
    W: io::AsyncWrite + Unpin,
{
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let mut buf = vec![0u8; SCTP_CHUNK_BYTES];
    loop {
        let n = reader.read(&mut buf).await?;
        if n == 0 {
            return Ok(());
        }
        writer.write_all(buf.get(..n).unwrap_or_default()).await?;
        writer.flush().await?;
    }
}

async fn bridge<C, F>(channel: C, run: impl FnOnce(io::DuplexStream) -> F) -> BridgeTermination
where
    C: io::AsyncRead + io::AsyncWrite + Unpin,
    F: Future,
{
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let (mut chan_read, mut chan_write) = io::split(channel);
    // Keep SCTP messages within the interoperable 16 KiB size, and finish
    // draining outbound frames (e.g. Control::Error or Goaway) after `run` exits.
    let outcome = {
        let chan_read = &mut chan_read;
        let chan_write = &mut chan_write;
        carrier::run_bridge(
            carrier::DRAIN_TIMEOUT,
            |mut bridge_write| async move {
                let mut buf = vec![0u8; SCTP_CHUNK_BYTES];
                loop {
                    match chan_read.read(&mut buf).await {
                        Ok(0) | Err(_) => return Some(()),
                        Ok(n) => {
                            if bridge_write
                                .write_all(buf.get(..n).unwrap_or_default())
                                .await
                                .is_err()
                            {
                                return None;
                            }
                        }
                    }
                }
            },
            |mut bridge_read| async move {
                copy_chunks(&mut bridge_read, chan_write)
                    .await
                    .map_err(|_| ())
            },
            |io| async move {
                let _ = run(io).await;
            },
        )
        .await
    };
    if outcome.termination.should_graceful_close() {
        let _ = time::timeout(carrier::DRAIN_TIMEOUT, chan_write.shutdown()).await;
    }
    outcome.termination
}

async fn offer(
    pc: &RTCPeerConnection,
    exchange: impl AsyncFnOnce(String) -> Option<String>,
) -> Option<PollDataChannel> {
    let dc = pc.create_data_channel(CHANNEL, None).await.ok()?;
    let (tx, mut rx) = mpsc::channel(1);
    let local = dc.clone();
    dc.on_open(Box::new(move || {
        Box::pin(async move {
            let _ = tx.send(local.detach().await).await;
        })
    }));
    let mut gathered = pc.gathering_complete_promise().await;
    pc.set_local_description(pc.create_offer(None).await.ok()?)
        .await
        .ok()?;
    let _ = gathered.recv().await;
    let answer = exchange(pc.local_description().await?.sdp).await?;
    pc.set_remote_description(RTCSessionDescription::answer(answer).ok()?)
        .await
        .ok()?;
    let mut channel = PollDataChannel::new(rx.recv().await?.ok()?);
    channel.set_read_buf_capacity(16384);
    Some(channel)
}

pub(super) async fn dial<F: Future>(
    pipe_id: &str,
    token: &str,
    run: impl FnOnce(io::DuplexStream) -> F,
) {
    let Ok(pc) = remote_peer().await else { return };
    let setup = offer(&pc, async |sdp| {
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .ok()?;
        let base = format!("https://rest.ably.io/channels/okou-rtc-{pipe_id}");
        client
            .post(format!("{base}-offer/messages"))
            .bearer_auth(token)
            .json(&serde_json::json!({"name":"offer","data":sdp}))
            .send()
            .await
            .ok()?
            .error_for_status()
            .ok()?;
        read_sdp(&client, &format!("{base}-answer/messages?limit=1"), token).await
    });
    if let Ok(Some(channel)) = time::timeout(SETUP_TIMEOUT, setup).await {
        bridge(channel, run).await;
    }
    let _ = pc.close().await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn reliable_channel_carries_full_size_chunks_in_both_directions()
    -> Result<(), Box<dyn std::error::Error>> {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let client = peer(RTCConfiguration::default()).await?;
        let host = peer(RTCConfiguration::default()).await?;
        let exchange = async {
            let (tx, mut opened) = mpsc::channel(1);
            let mut outbound = offer(&client, async |sdp| answer(&host, sdp, tx).await.ok())
                .await
                .ok_or("client failed to open")?;
            let mut inbound = opened.recv().await.ok_or("host failed to open")?;
            let data = vec![42; 16384];
            let mut buffer = vec![0; data.len()];
            outbound.write_all(&data).await?;
            inbound.read_exact(&mut buffer).await?;
            assert_eq!(data, buffer);
            inbound.write_all(&data).await?;
            outbound.read_exact(&mut buffer).await?;
            assert_eq!(data, buffer);
            Ok::<_, Box<dyn std::error::Error>>(())
        };
        time::timeout(SETUP_TIMEOUT, exchange).await??;
        client.close().await?;
        host.close().await?;
        Ok(())
    }

    #[tokio::test]
    async fn bridge_drains_outbound_bytes_written_before_run_exits() {
        let (mut peer, channel) = io::duplex(64 * 1024);
        let payload: Vec<u8> = (0..(SCTP_CHUNK_BYTES + 8192))
            .map(|i| (i % 251) as u8)
            .collect();
        let expected = payload.clone();

        let reader = tokio::spawn(async move {
            let mut got = vec![0u8; expected.len()];
            peer.read_exact(&mut got).await.unwrap();
            assert_eq!(got, expected);
        });

        bridge(channel, |mut io| async move {
            io.write_all(&payload).await.unwrap();
            io.flush().await.unwrap();
        })
        .await;

        time::timeout(Duration::from_secs(2), reader)
            .await
            .unwrap()
            .unwrap();
    }

    #[derive(Clone, Copy)]
    enum WriteBehavior {
        Immediate,
        Stall,
        Fail,
    }

    #[derive(Clone, Copy)]
    enum ReadBehavior {
        Pending,
        ImmediateEof,
    }

    #[derive(Clone, Copy)]
    enum ShutdownBehavior {
        Immediate,
        Stall,
    }

    struct MockChannel {
        read: ReadBehavior,
        write: WriteBehavior,
        shutdown: ShutdownBehavior,
        written: Arc<std::sync::Mutex<Vec<u8>>>,
        shutdown_called: Arc<std::sync::atomic::AtomicBool>,
    }

    impl io::AsyncRead for MockChannel {
        fn poll_read(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
            _buf: &mut io::ReadBuf<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            match self.read {
                ReadBehavior::Pending => std::task::Poll::Pending,
                ReadBehavior::ImmediateEof => std::task::Poll::Ready(Ok(())),
            }
        }
    }

    impl io::AsyncWrite for MockChannel {
        fn poll_write(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
            buf: &[u8],
        ) -> std::task::Poll<std::io::Result<usize>> {
            match self.write {
                WriteBehavior::Immediate => {
                    self.written.lock().unwrap().extend_from_slice(buf);
                    std::task::Poll::Ready(Ok(buf.len()))
                }
                WriteBehavior::Stall => std::task::Poll::Pending,
                WriteBehavior::Fail => std::task::Poll::Ready(Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "channel broken",
                ))),
            }
        }

        fn poll_flush(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            match self.write {
                WriteBehavior::Immediate => std::task::Poll::Ready(Ok(())),
                WriteBehavior::Stall => std::task::Poll::Pending,
                WriteBehavior::Fail => std::task::Poll::Ready(Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "channel broken",
                ))),
            }
        }

        fn poll_shutdown(
            self: std::pin::Pin<&mut Self>,
            _cx: &mut std::task::Context<'_>,
        ) -> std::task::Poll<std::io::Result<()>> {
            self.shutdown_called
                .store(true, std::sync::atomic::Ordering::SeqCst);
            match self.shutdown {
                ShutdownBehavior::Immediate => std::task::Poll::Ready(Ok(())),
                ShutdownBehavior::Stall => std::task::Poll::Pending,
            }
        }
    }

    #[tokio::test]
    async fn bridge_calls_shutdown_on_clean_drain() {
        let written = Arc::new(std::sync::Mutex::new(Vec::new()));
        let shutdown_called = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let channel = MockChannel {
            read: ReadBehavior::Pending,
            write: WriteBehavior::Immediate,
            shutdown: ShutdownBehavior::Immediate,
            written: written.clone(),
            shutdown_called: shutdown_called.clone(),
        };

        let termination = bridge(channel, |mut io| async move {
            io.write_all(b"goodbye").await.unwrap();
            io.flush().await.unwrap();
        })
        .await;

        assert_eq!(termination, BridgeTermination::Drained);
        assert_eq!(*written.lock().unwrap(), b"goodbye");
        assert!(shutdown_called.load(std::sync::atomic::Ordering::SeqCst));
    }

    #[tokio::test]
    async fn bridge_abandons_shutdown_promptly_when_peer_stalls() {
        let shutdown_called = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let channel = MockChannel {
            read: ReadBehavior::Pending,
            write: WriteBehavior::Stall,
            shutdown: ShutdownBehavior::Immediate,
            written: Arc::new(std::sync::Mutex::new(Vec::new())),
            shutdown_called: shutdown_called.clone(),
        };

        let termination = time::timeout(
            Duration::from_secs(4),
            bridge(channel, |mut io| async move {
                io.write_all(b"buffered-frame").await.unwrap();
                io.flush().await.unwrap();
            }),
        )
        .await
        .expect("bridge must not hang when peer stops reading");

        assert_eq!(termination, BridgeTermination::DrainTimedOut);
        assert!(!shutdown_called.load(std::sync::atomic::Ordering::SeqCst));
    }

    #[tokio::test]
    async fn bridge_skips_shutdown_on_transmit_error() {
        let shutdown_called = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let channel = MockChannel {
            read: ReadBehavior::Pending,
            write: WriteBehavior::Fail,
            shutdown: ShutdownBehavior::Immediate,
            written: Arc::new(std::sync::Mutex::new(Vec::new())),
            shutdown_called: shutdown_called.clone(),
        };

        let termination = bridge(channel, |mut io| async move {
            io.write_all(b"frame").await.unwrap();
            std::future::pending::<()>().await;
        })
        .await;

        assert_eq!(termination, BridgeTermination::TransmitFailed);
        assert!(!shutdown_called.load(std::sync::atomic::Ordering::SeqCst));
    }

    #[tokio::test]
    async fn bridge_bounds_shutdown_on_peer_close() {
        let shutdown_called = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let channel = MockChannel {
            read: ReadBehavior::ImmediateEof,
            write: WriteBehavior::Immediate,
            shutdown: ShutdownBehavior::Stall,
            written: Arc::new(std::sync::Mutex::new(Vec::new())),
            shutdown_called: shutdown_called.clone(),
        };

        let termination = time::timeout(
            Duration::from_secs(4),
            bridge(channel, |_io| std::future::pending::<()>()),
        )
        .await
        .expect("peer-close shutdown must be bounded by DRAIN_TIMEOUT");

        assert_eq!(termination, BridgeTermination::PeerClosed);
        assert!(shutdown_called.load(std::sync::atomic::Ordering::SeqCst));
    }
}
