use super::*;
use std::future::{pending, ready};
use std::net::SocketAddr;
use std::pin::Pin;
use std::task::{Context, Poll};
use tokio::io::{AsyncReadExt, DuplexStream, duplex, join};
use tokio::sync::mpsc::{UnboundedReceiver, unbounded_channel};
use tokio::sync::oneshot;
use tokio::task::JoinHandle;
use tokio::time::{advance, pause, resume};

type Bridge = JoinHandle<io::Result<()>>;
const TEST_BUDGET: Duration = Duration::from_secs(10);

async fn start() -> (SocketAddr, UnboundedReceiver<DuplexStream>, Bridge) {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let address = listener.local_addr().unwrap();
    let (accepted, peers) = unbounded_channel();
    let task = tokio::spawn(serve(
        listener,
        move || {
            let accepted = accepted.clone();
            async move {
                let (proxy, upstream) = duplex(2048);
                accepted.send(upstream).unwrap();
                Ok(proxy)
            }
        },
        pending(),
    ));
    (address, peers, task)
}

#[tokio::test]
async fn probe_before_concurrent_clients_and_half_close_preserve_bytes() {
    timeout(TEST_BUDGET, async {
        let (address, mut peers, _) = start().await;
        // The driver opens and closes a raw TCP reachability probe before upgrading.
        drop(TcpStream::connect(address).await.unwrap());
        let mut probe = peers.recv().await.unwrap();
        assert_eq!(probe.read(&mut [0]).await.unwrap(), 0);
        // The zero-byte probe must release its upstream immediately, not wait for drain.
        assert!(probe.write_all(b"late").await.is_err());
        drop(probe);

        let mut first = TcpStream::connect(address).await.unwrap();
        let mut first_upstream = peers.recv().await.unwrap();
        let mut second = TcpStream::connect(address).await.unwrap();
        let mut second_upstream = peers.recv().await.unwrap();
        second_upstream.write_all(b"secondary").await.unwrap();
        let mut message = [0; 9];
        second.read_exact(&mut message).await.unwrap();
        assert_eq!(&message, b"secondary");

        let payload = [0, 255, 128, 10].repeat(512 * 1024);
        let mut received = Vec::new();
        tokio::try_join!(
            async {
                first.write_all(&payload).await?;
                first.shutdown().await
            },
            first_upstream.read_to_end(&mut received),
        )
        .unwrap();
        assert_eq!(received, payload);
        received.clear();
        tokio::try_join!(
            async {
                first_upstream.write_all(&payload).await?;
                first_upstream.shutdown().await
            },
            first.read_to_end(&mut received),
        )
        .unwrap();
        assert_eq!(received, payload);
    })
    .await
    .unwrap();
}

// Signal when the Runner stops reading the upload, independently of its reply.
struct RejectedUpload(Option<oneshot::Sender<()>>);

impl AsyncWrite for RejectedUpload {
    fn poll_write(
        mut self: Pin<&mut Self>,
        _: &mut Context<'_>,
        _: &[u8],
    ) -> Poll<io::Result<usize>> {
        if let Some(rejected) = self.0.take() {
            let _ = rejected.send(());
        }
        Poll::Ready(Err(io::ErrorKind::BrokenPipe.into()))
    }

    fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}

#[tokio::test]
async fn drains_runner_rejection_after_its_upload_side_closes() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let address = listener.local_addr().unwrap();
    let (response, mut runner) = duplex(128);
    let (rejected, upload_closed) = oneshot::channel();
    let bridge = async {
        let (client, _) = listener.accept().await?;
        relay(
            client,
            ready(Ok(join(response, RejectedUpload(Some(rejected))))),
        )
        .await
    };
    let caller = async {
        let mut client = TcpStream::connect(address).await?;
        client.write_all(b"request").await?;
        upload_closed.await.unwrap();
        let rejection = b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n";
        runner.write_all(rejection).await?;
        runner.shutdown().await?;
        let mut received = Vec::new();
        client.read_to_end(&mut received).await?;
        assert_eq!(received, rejection);
        Ok(())
    };
    timeout(TEST_BUDGET, async { tokio::try_join!(bridge, caller) })
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test]
async fn upstream_eof_releases_a_slot_even_if_the_client_keeps_writing_open() {
    timeout(TEST_BUDGET, async {
        let (address, mut peers, _) = start().await;
        let mut clients = Vec::new();
        let mut upstreams = Vec::new();
        for _ in 0..MAX_CONNECTIONS {
            clients.push(TcpStream::connect(address).await.unwrap());
            upstreams.push(peers.recv().await.unwrap());
        }
        let mut excess = TcpStream::connect(address).await.unwrap();
        assert_eq!(excess.read(&mut [0]).await.unwrap(), 0);

        let upstream = upstreams.pop().unwrap();
        drop(upstream);
        assert_eq!(clients.last_mut().unwrap().read(&mut [0]).await.unwrap(), 0);

        let mut replacement = TcpStream::connect(address).await.unwrap();
        replacement.write_all(b"ready").await.unwrap();
        let mut input = [0; 5];
        peers
            .recv()
            .await
            .unwrap()
            .read_exact(&mut input)
            .await
            .unwrap();
        assert_eq!(&input, b"ready");
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn unclaimed_listener_self_exits() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let started = Instant::now();
    timeout(
        UNCLAIMED_TIMEOUT + Duration::from_secs(1),
        serve(listener, pending::<io::Result<DuplexStream>>, pending()),
    )
    .await
    .unwrap()
    .unwrap();
    assert_eq!(started.elapsed(), UNCLAIMED_TIMEOUT);
}

#[tokio::test]
async fn active_client_survives_startup_deadline_and_upstream_eof_starts_idle_exit() {
    let (address, mut peers, task) = start().await;
    let mut client = TcpStream::connect(address).await.unwrap();
    let mut upstream = peers.recv().await.unwrap();
    pause();
    advance(UNCLAIMED_TIMEOUT).await;
    resume();
    upstream.write_all(b"x").await.unwrap();
    assert_eq!(client.read_u8().await.unwrap(), b'x');
    drop(upstream);
    assert_eq!(client.read(&mut [0]).await.unwrap(), 0);

    // Even after UNCLAIMED_TIMEOUT has elapsed, the idle grace must keep the
    // listener alive long enough for a follow-up connection before self-exiting.
    pause();
    advance(IDLE_GRACE / 2).await;
    resume();
    assert!(!task.is_finished());

    let mut reconnect = TcpStream::connect(address).await.unwrap();
    let mut reconnect_upstream = peers.recv().await.unwrap();
    pause();
    advance(IDLE_GRACE).await;
    resume();
    reconnect_upstream.write_all(b"y").await.unwrap();
    assert_eq!(reconnect.read_u8().await.unwrap(), b'y');
    drop(reconnect_upstream);
    assert_eq!(reconnect.read(&mut [0]).await.unwrap(), 0);

    pause();
    advance(IDLE_GRACE / 2).await;
    assert!(!task.is_finished());
    advance(IDLE_GRACE).await;
    resume();
    timeout(TEST_BUDGET, task).await.unwrap().unwrap().unwrap();
    assert!(TcpStream::connect(address).await.is_err());
}

#[tokio::test]
async fn bounds_response_drain_when_the_runner_keeps_the_stream_open() {
    timeout(TEST_BUDGET, async {
        let (address, mut peers, _) = start().await;
        let mut client = TcpStream::connect(address).await.unwrap();
        let mut upstream = peers.recv().await.unwrap();
        client.write_all(b"request").await.unwrap();
        client.shutdown().await.unwrap();
        let mut request = Vec::new();
        upstream.read_to_end(&mut request).await.unwrap();
        assert_eq!(request, b"request");
        upstream.write_all(b"reply").await.unwrap();
        let mut reply = [0; 5];
        client.read_exact(&mut reply).await.unwrap();
        assert_eq!(&reply, b"reply");

        pause();
        advance(RESPONSE_DRAIN_TIMEOUT).await;
        resume();
        assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        assert!(upstream.write_all(b"late reply").await.is_err());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn failed_and_timed_out_dials_leave_the_listener_available() {
    use std::cell::Cell;

    timeout(TEST_BUDGET, async {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let address = listener.local_addr().unwrap();
        let attempts = Cell::new(0);
        let (started, mut dials) = unbounded_channel();
        let server = serve(
            listener,
            || {
                let attempt = attempts.get() + 1;
                attempts.set(attempt);
                let started = started.clone();
                async move {
                    started.send(attempt).unwrap();
                    match attempt {
                        1 => Err(io::ErrorKind::ConnectionRefused.into()),
                        2 => pending().await,
                        _ => {
                            let (stream, mut upstream) = duplex(32);
                            upstream.write_all(b"ok").await?;
                            Ok(stream)
                        }
                    }
                }
            },
            pending(),
        );
        let clients = async {
            let mut refused = TcpStream::connect(address).await.unwrap();
            assert_eq!(dials.recv().await, Some(1));
            assert_eq!(refused.read(&mut [0]).await.unwrap(), 0);
            let mut stalled = TcpStream::connect(address).await.unwrap();
            assert_eq!(dials.recv().await, Some(2));
            pause();
            advance(CONNECT_TIMEOUT).await;
            resume();
            assert_eq!(stalled.read(&mut [0]).await.unwrap(), 0);
            let mut recovered = TcpStream::connect(address).await.unwrap();
            let mut reply = Vec::new();
            recovered.read_to_end(&mut reply).await.unwrap();
            assert_eq!(reply, b"ok");
        };
        tokio::select! {
            () = clients => (),
            result = server => panic!("listener closed before recovery: {result:?}"),
        }
    })
    .await
    .unwrap();
}
