//! One paired screen protocol. The helper writes a display header followed
//! by complete access units, never a network socket. See docs/node-tunnel-protocol.md.
mod direct_rate;
mod iroh_rate;
mod video;
use direct_rate::{DirectRate, Sample};
use iroh_rate::IrohRate;
use std::io;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream};
use tokio::process::Command;
use tokio::sync::mpsc;
use tokio::time::{Instant, timeout};

const MAX_PENDING: usize = 6;

enum Request {
    KeyFrame,
    NextFrame,
}

const AVC: u8 = 1;
const HEVC: u8 = 2;
const KEY: u8 = 1;
const DELTA: u8 = 2;
const CURSOR: u8 = 3;
type Size = (u16, u16);

pub(super) fn features() -> Vec<String> {
    vec![
        "resolution".into(),
        "rtpFeedback".into(),
        #[cfg(target_os = "macos")]
        "pixelScroll".into(),
        #[cfg(any(target_os = "macos", target_os = "linux"))]
        "clipboard".into(),
    ]
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

#[cfg(target_os = "macos")]
fn helper() -> io::Result<Command> {
    Ok(Command::new(
        crate::doctor::mac::helpers()?.join("okou-screen"),
    ))
}

// The administrator selects one local account with SocketUser. Never
// advertise a different user's login screen to a node on the same host.
#[cfg(target_os = "linux")]
pub(crate) fn greeter_socket() -> Option<&'static str> {
    const SOCKET: &str = "/run/okou-gdm-screen.sock";
    // SAFETY: geteuid has no preconditions.
    let uid = unsafe { libc::geteuid() };
    owns_private_socket(std::path::Path::new(SOCKET), uid).then_some(SOCKET)
}

#[cfg(target_os = "linux")]
fn owns_private_socket(path: &std::path::Path, uid: u32) -> bool {
    use std::os::unix::fs::{FileTypeExt, MetadataExt};

    path.symlink_metadata().is_ok_and(|file| {
        file.file_type().is_socket() && file.uid() == uid && file.mode() & 0o777 == 0o600
    })
}

#[cfg(target_os = "linux")]
fn helper() -> io::Result<Command> {
    let mut cmd = Command::new("/usr/bin/python3");
    cmd.args([
        "-I",
        "-u",
        "-c",
        concat!(
            include_str!("screen/pipewire.py"),
            "\n",
            include_str!("screen.py")
        ),
    ]);
    if let Some(socket) = greeter_socket() {
        cmd.args(["--seat", socket]);
    }
    Ok(cmd)
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
fn helper() -> io::Result<Command> {
    Err(io::ErrorKind::Unsupported.into())
}

pub(super) fn clipboard_helper() -> io::Result<Command> {
    #[cfg(target_os = "macos")]
    {
        let mut cmd = helper()?;
        cmd.arg("--clipboard");
        Ok(cmd)
    }
    #[cfg(target_os = "linux")]
    {
        let mut cmd = Command::new("/usr/bin/python3");
        cmd.args([
            "-I",
            "-u",
            "-c",
            concat!(
                include_str!("screen.py"),
                "\n",
                include_str!("screen/clipboard.py")
            ),
            "--clipboard",
        ]);
        if greeter_socket().is_some() {
            cmd.arg("--seat");
        }
        Ok(cmd)
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    Err(io::ErrorKind::Unsupported.into())
}

fn decode_header(mut header: [u8; 5], flags: u8) -> io::Result<([u8; 5], Size, u8, bool)> {
    // The high bit is private to the Linux helper. A portal may only
    // offer an embedded pointer, fixed at consent for the whole session.
    let embedded_only = cfg!(target_os = "linux") && header[4] & 0x80 != 0;
    if embedded_only {
        header[4] &= 0x7f;
    }
    let [a, b, c, d, codec] = header;
    let size = (u16::from_be_bytes([a, b]), u16::from_be_bytes([c, d]));
    if !(1..=3840).contains(&size.0)
        || !(1..=2160).contains(&size.1)
        || !matches!(codec, AVC | HEVC)
        || flags & codec == 0
    {
        return Err(invalid());
    }
    Ok((header, size, codec, !embedded_only))
}

pub(super) async fn serve(
    mut stream: DuplexStream,
    streams: mpsc::Receiver<super::session::TunnelStream>,
    secret: [u8; 32],
    connection: Option<iroh::endpoint::Connection>,
) -> io::Result<()> {
    stream.write_all(b"OKS2").await?;
    stream.flush().await?;
    let flags = timeout(Duration::from_secs(10), stream.read_u8()).await??;
    // Bits 3–4 select the capture ceiling.
    if flags > 0x1f || flags & (AVC | HEVC) == 0 {
        return Err(invalid());
    }
    let mut child = helper()?
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let input = child.stdin.take().ok_or_else(invalid)?;
    let output = child.stdout.take().ok_or_else(invalid)?;
    // Cancellation drops both pipes. Allow the helper to release held input
    // and close its portal session on EOF, even on an idle or blocked display.
    let (_guard, closed) = tokio::sync::oneshot::channel::<()>();
    tokio::spawn(async move {
        tokio::select! {
            _ = child.wait() => return,
            _ = closed => {}
        }
        if timeout(Duration::from_secs(2), child.wait()).await.is_err() {
            let _ = child.kill().await;
        }
    });
    serve_after_flags(stream, flags, input, output, streams, secret, connection).await
}

async fn serve_after_flags(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    flags: u8,
    mut input: impl AsyncWrite + Unpin,
    mut output: impl AsyncRead + Unpin,
    streams: mpsc::Receiver<super::session::TunnelStream>,
    secret: [u8; 32],
    connection: Option<iroh::endpoint::Connection>,
) -> io::Result<()> {
    input.write_all(format!("{flags}\n").as_bytes()).await?;
    let mut header = [0; 5];
    timeout(Duration::from_secs(90), output.read_exact(&mut header)).await??;
    let (header, size, codec, local_cursor) = decode_header(header, flags)?;
    stream.write_all(&header).await?;
    stream.write_u8(u8::from(local_cursor)).await?;
    stream.flush().await?;

    let video = if connection.is_some() {
        // A zero selector starts OKS2 immediately. Decline older clients' alternate mode.
        if timeout(Duration::from_secs(12), stream.read_u32()).await?? != 0 {
            stream.write_u8(0).await?;
            stream.flush().await?;
        }
        None
    } else {
        timeout(
            Duration::from_secs(12),
            video::negotiate(&mut stream, codec),
        )
        .await??
    };

    let webrtc_feedback = video.as_ref().map(video::Video::feedback);
    let (sent, pending) = mpsc::channel(MAX_PENDING);
    if video.is_none() {
        // Measure unloaded RTT before the first large key frame.
        sent.try_send((Instant::now(), 0)).map_err(|_| invalid())?;
        stream.write_all(&[0; 5]).await?;
        stream.flush().await?;
    }
    let (control, requests) = mpsc::channel(4);
    let (mode, feedback, next_frame) = match connection {
        Some(conn) => (
            b"V\n",
            Feedback::Iroh(IrohRate::new(conn, size)),
            Some(control.clone()),
        ),
        None if video.is_some() => (b"D\n", Feedback::Direct(DirectRate::new(size)), None),
        None => (b"R\n", Feedback::Relay(Rate::new()), None),
    };
    input.write_all(mode).await?;
    let (reader, writer) = tokio::io::split(stream);
    tokio::select! {
        _ = super::desktop::clipboard(streams, secret) => Ok(()),
        result = events(reader, input, size, pending, requests, feedback) => result,
        result = frames(output, writer, video, sent, next_frame) => result,
        result = video::feedback(webrtc_feedback, control) => result,
    }
}

// Estimate queueing from the excess over this session's best frame round
// trip. A long but stable route alone should not lower image quality.
struct Rate {
    baseline: Duration,
    start: Instant,
    bytes: u64,
    target: u64,
}

impl Rate {
    fn new() -> Self {
        Self {
            baseline: Duration::MAX,
            start: Instant::now(),
            bytes: 0,
            target: 6_000_000,
        }
    }

    fn delivered(&mut self, sent: Instant, bytes: usize, now: Instant) -> Option<u64> {
        let delay = now.duration_since(sent);
        self.baseline = self.baseline.min(delay);
        self.bytes += bytes as u64;
        let elapsed = now.duration_since(self.start);
        if elapsed < Duration::from_millis(500) {
            return None;
        }
        let bps = self.bytes * 8000 / elapsed.as_millis() as u64;
        self.bytes = 0;
        self.start = now;
        let queued = delay - self.baseline;
        let previous = self.target;
        if queued > Duration::from_millis(60) {
            self.target = (bps * 4 / 5)
                .clamp(self.target / 2, self.target * 4 / 5)
                .max(500_000);
        } else if queued < Duration::from_millis(20) && bps >= self.target / 2 {
            self.target = (self.target + 250_000).min(6_000_000);
        }
        (self.target != previous).then_some(self.target)
    }
}

enum Feedback {
    Relay(Rate),
    Direct(DirectRate),
    Iroh(IrohRate),
}

async fn events(
    mut reader: impl AsyncRead + Unpin,
    mut input: impl AsyncWrite + Unpin,
    (w, h): Size,
    mut pending: mpsc::Receiver<(Instant, usize)>,
    mut requests: mpsc::Receiver<Request>,
    mut feedback: Feedback,
) -> io::Result<()> {
    loop {
        let kind = tokio::select! {
            Some(request) = requests.recv() => {
                match (&mut feedback, request) {
                    (Feedback::Iroh(rate), Request::NextFrame) => rate.frame_sent(),
                    (Feedback::Direct(_), Request::KeyFrame) => input.write_all(b"I\n").await?,
                    _ => return Err(invalid()),
                }
                continue;
            }
            () = async {
                match &mut feedback {
                    Feedback::Iroh(rate) => rate.grant(pending.len()).await,
                    _ => std::future::pending().await,
                }
            } => {
                input.write_all(b"G\n").await?;
                continue;
            }
            kind = reader.read_u8() => kind?,
        };
        let line = match kind {
            0 => {
                let (sent, bytes) = pending.try_recv().map_err(|_| invalid())?;
                let target = match &mut feedback {
                    Feedback::Iroh(_) if bytes == 0 => continue,
                    Feedback::Iroh(rate) => rate.decoded().map(u64::from),
                    Feedback::Relay(rate) => rate.delivered(sent, bytes, Instant::now()),
                    Feedback::Direct(_) => return Err(invalid()),
                };
                let Some(target) = target else { continue };
                format!("B {target}\n")
            }
            1 => format!("C {}\n", u8::from(reader.read_u8().await? != 0)),
            2 => {
                let down = reader.read_u8().await? != 0;
                let key = reader.read_u32().await?;
                if key > 0x0110ffff {
                    return Err(invalid());
                }
                format!("K {} {key}\n", u8::from(down))
            }
            3 => {
                let mask = reader.read_u8().await? & 127;
                let x = reader.read_u16().await?.min(w - 1);
                let y = reader.read_u16().await?.min(h - 1);
                format!("P {mask} {x} {y}\n")
            }
            4 => {
                let Feedback::Direct(controller) = &mut feedback else {
                    return Err(invalid());
                };
                let sample = Sample::read(&mut reader).await?;
                let Some(target) = controller.observe(sample, Instant::now()) else {
                    continue;
                };
                format!("B {target}\n")
            }
            5 if cfg!(target_os = "macos") => {
                let x = reader.read_u16().await?.min(w - 1);
                let y = reader.read_u16().await?.min(h - 1);
                let dx = reader.read_i16().await?;
                let dy = reader.read_i16().await?;
                format!("W {x} {y} {dx} {dy}\n")
            }
            _ => return Err(invalid()),
        };
        input.write_all(line.as_bytes()).await?;
    }
}

async fn frames(
    mut output: impl AsyncRead + Unpin,
    mut writer: impl AsyncWrite + Unpin,
    mut video: Option<video::Video>,
    sent: mpsc::Sender<(Instant, usize)>,
    next_frame: Option<mpsc::Sender<Request>>,
) -> io::Result<()> {
    loop {
        let kind = output.read_u8().await?;
        let len = output.read_u32().await?;
        if !matches!(kind, KEY | DELTA | CURSOR)
            || !(1..=16 * 1024 * 1024).contains(&len)
            || (kind == CURSOR && len > 65536)
        {
            return Err(invalid());
        }
        // Stall the raw frame producer before reading another encoded frame.
        // Never discard reference pictures or block the independent input loop.
        let slot = if kind != CURSOR && video.is_none() {
            Some(sent.reserve().await.map_err(|_| invalid())?)
        } else {
            None
        };
        let mut data = vec![0; len as usize];
        output.read_exact(&mut data).await?;
        if kind != CURSOR
            && let Some(rtc) = &mut video
        {
            rtc.send(data).await?;
            continue;
        }
        if let Some(slot) = slot {
            slot.send((Instant::now(), data.len()));
        }
        writer.write_u8(kind).await?;
        writer.write_u32(len).await?;
        writer.write_all(&data).await?;
        writer.flush().await?;
        if kind != CURSOR
            && let Some(tx) = &next_frame
        {
            tx.send(Request::NextFrame).await.map_err(|_| invalid())?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;

    #[cfg(target_os = "linux")]
    #[test]
    fn greeter_access_requires_a_private_socket_for_the_node_account() {
        use std::os::unix::fs::{MetadataExt, PermissionsExt, symlink};
        use std::os::unix::net::UnixListener;

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("screen");
        let _listener = UnixListener::bind(&path).unwrap();
        let uid = path.metadata().unwrap().uid();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600)).unwrap();
        assert!(owns_private_socket(&path, uid));
        assert!(!owns_private_socket(&path, uid.wrapping_add(1)));
        let link = dir.path().join("alias");
        symlink(&path, &link).unwrap();
        assert!(!owns_private_socket(&link, uid));
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o660)).unwrap();
        assert!(!owns_private_socket(&path, uid));
    }

    #[test]
    fn decode_header_maps_the_linux_embedded_cursor_bit_to_local_cursor_support() {
        let (header, size, codec, local_cursor) =
            decode_header([0x07, 0x80, 0x04, 0x38, AVC], AVC).unwrap();
        assert_eq!(header, [0x07, 0x80, 0x04, 0x38, AVC]);
        assert_eq!(size, (1920, 1080));
        assert_eq!(codec, AVC);
        assert!(local_cursor);

        let embedded = decode_header([0x07, 0x80, 0x04, 0x38, AVC | 0x80], AVC);
        if cfg!(target_os = "linux") {
            let (header, size, codec, local_cursor) = embedded.unwrap();
            assert_eq!(header, [0x07, 0x80, 0x04, 0x38, AVC]);
            assert_eq!(size, (1920, 1080));
            assert_eq!(codec, AVC);
            assert!(!local_cursor);
        } else {
            assert_eq!(embedded.unwrap_err().kind(), io::ErrorKind::InvalidData);
        }
    }

    #[tokio::test]
    async fn input_clamps_coordinates_and_rejects_unknown_commands() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        client
            .write_all(&[1, 1, 2, 1, 0, 0, 255, 13, 3, 1, 0, 10, 0, 3, 1, 0, 99])
            .await
            .unwrap();
        assert_eq!(
            events(
                host,
                input,
                (8, 8),
                mpsc::channel(1).1,
                mpsc::channel(1).1,
                Feedback::Relay(Rate::new())
            )
            .await
            .unwrap_err()
            .kind(),
            io::ErrorKind::InvalidData
        );
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "C 1\nK 1 65293\nP 1 7 3\nC 0\n");
    }

    #[tokio::test]
    async fn v3_waits_for_the_first_decode_without_blocking_input_or_cursor() {
        use crate::node::iroh::{TUNNEL_V3_ALPN, stream::IrohBiStream};
        use iroh::{Endpoint, EndpointAddr, endpoint::presets};

        let server = Endpoint::builder(presets::Minimal)
            .alpns(vec![TUNNEL_V3_ALPN.to_vec()])
            .clear_ip_transports()
            .bind_addr("127.0.0.1:0")
            .unwrap()
            .bind()
            .await
            .unwrap();
        let client = Endpoint::builder(presets::Minimal).bind().await.unwrap();
        let addr = EndpointAddr::new(server.id())
            .with_ip_addr(server.bound_sockets().into_iter().next().unwrap());
        let (connected, accepted) = tokio::join!(client.connect(addr, TUNNEL_V3_ALPN), async {
            server.accept().await.unwrap().await
        });
        let (client, server) = (connected.unwrap(), accepted.unwrap());
        for selector in [0, 1] {
            let (send, recv) = client.open_bi().await.unwrap();
            let mut viewer = IrohBiStream::new(send, recv);
            viewer.write_u8(AVC).await.unwrap();
            let (send, recv) = server.accept_bi().await.unwrap();
            let mut host = IrohBiStream::new(send, recv);
            let flags = host.read_u8().await.unwrap();
            let (input, mut commands) = duplex(64);
            let (mut helper, output) = duplex(64);
            let (_sender, streams) = mpsc::channel(1);
            let capture = serve_after_flags(
                host,
                flags,
                input,
                output,
                streams,
                [0; 32],
                Some(server.clone()),
            );
            let client = async {
                helper.write_all(&[0, 8, 0, 8, AVC]).await.unwrap();
                let mut header = [0; 6];
                viewer.read_exact(&mut header).await.unwrap();
                assert_eq!(header, [0, 8, 0, 8, AVC, 1]);
                viewer.write_u32(selector).await.unwrap();
                if selector != 0 {
                    assert_eq!(viewer.read_u8().await.unwrap(), 0);
                }
                let mut probe = [0; 5];
                viewer.read_exact(&mut probe).await.unwrap();
                assert_eq!(probe, [0; 5]);
                viewer.write_u8(0).await.unwrap();
                let mut mode = [0; 4];
                commands.read_exact(&mut mode).await.unwrap();
                assert_eq!(&mode, b"1\nV\n");
                for kind in [KEY, CURSOR, DELTA] {
                    let packet = [kind, 0, 0, 0, 2, 7, 8];
                    helper.write_all(&packet).await.unwrap();
                    let mut frame = [0; 7];
                    viewer.read_exact(&mut frame).await.unwrap();
                    assert_eq!(frame, packet);
                    if kind == CURSOR {
                        viewer.write_all(&[3, 0, 0, 4, 0, 5]).await.unwrap();
                        let mut pointer = [0; 8];
                        commands.read_exact(&mut pointer).await.unwrap();
                        assert_eq!(&pointer, b"P 0 4 5\n");
                        assert!(futures_util::poll!(Box::pin(commands.read_u8())).is_pending());
                        viewer.write_u8(0).await.unwrap();
                        let mut grant = [0; 2];
                        commands.read_exact(&mut grant).await.unwrap();
                        assert_eq!(&grant, b"G\n");
                    }
                }
            };
            tokio::select! {
                result = capture => panic!("capture ended early {result:?}"),
                result = timeout(Duration::from_secs(2), client) => result.unwrap(),
            }
        }
    }

    #[cfg(target_os = "macos")]
    #[tokio::test]
    async fn pixel_scroll_clamps_the_point_and_preserves_signed_distances() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        client
            .write_all(&[5, 0, 10, 0, 3, 255, 248, 1, 2])
            .await
            .unwrap();
        client.shutdown().await.unwrap();
        let result = events(
            host,
            input,
            (8, 8),
            mpsc::channel(1).1,
            mpsc::channel(1).1,
            Feedback::Relay(Rate::new()),
        )
        .await;
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "W 7 3 -8 258\n");
    }

    #[tokio::test(start_paused = true)]
    async fn direct_feedback_updates_the_encoder_without_blocking_input() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        let size = (1920, 1080);
        let receive = events(
            host,
            input,
            size,
            mpsc::channel(1).1,
            mpsc::channel(1).1,
            Feedback::Direct(DirectRate::new(size)),
        );
        let exercise = async {
            // High jitter, then elevated buffer and decode time. The
            // interleaved pointer command must reach the helper immediately.
            client
                .write_all(&[4, 0, 0, 0, 30, 0, 0, 0, 0, 3, 0, 0, 5, 0, 6])
                .await
                .unwrap();
            let mut position = [0; 8];
            helper.read_exact(&mut position).await.unwrap();
            assert_eq!(&position, b"P 0 5 6\n");
            tokio::time::advance(Duration::from_millis(500)).await;
            client
                .write_all(&[4, 0, 0, 0, 0, 0, 30, 0, 25])
                .await
                .unwrap();
            let mut rate = [0; 11];
            helper.read_exact(&mut rate).await.unwrap();
            assert_eq!(&rate, b"B 11200000\n");
        };
        tokio::select! {
            result = receive => panic!("unexpected input end: {result:?}"),
            result = timeout(Duration::from_secs(2), exercise) => result.unwrap(),
        }
    }

    #[tokio::test]
    async fn feedback_cannot_change_the_tunnel_bitrate_or_send_arbitrary_rates() {
        for (rate, loss) in [
            (Feedback::Relay(Rate::new()), 10_u16),
            (Feedback::Direct(DirectRate::new((8, 8))), 1001),
        ] {
            let [hi, lo] = loss.to_be_bytes();
            let (host, mut client) = duplex(64);
            let (input, mut helper) = duplex(64);
            client
                .write_all(&[4, hi, lo, 0, 1, 0, 1, 0, 1])
                .await
                .unwrap();
            client.shutdown().await.unwrap();
            let result = events(
                host,
                input,
                (8, 8),
                mpsc::channel(1).1,
                mpsc::channel(1).1,
                rate,
            )
            .await;
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidData);
            assert_eq!(helper.read(&mut [0; 1]).await.unwrap(), 0);
        }
    }

    #[tokio::test]
    async fn a_full_video_window_still_accepts_input_and_cursor_shapes_then_resumes_on_ack() {
        let (output, mut helper) = duplex(64);
        let (input, mut commands) = duplex(64);
        let (writer, mut client) = duplex(128);
        let (reader, mut browser) = duplex(64);
        let (sent, pending) = mpsc::channel(1);
        helper
            .write_all(&[
                KEY, 0, 0, 0, 1, 42, CURSOR, 0, 0, 0, 1, 5, DELTA, 0, 0, 0, 1, 43,
            ])
            .await
            .unwrap();
        let send = frames(output, writer, None, sent, None);
        let receive = events(
            reader,
            input,
            (8, 8),
            pending,
            mpsc::channel(1).1,
            Feedback::Relay(Rate::new()),
        );
        let exercise = async {
            let mut frame = [0; 12];
            client.read_exact(&mut frame).await.unwrap();
            assert_eq!(frame, [KEY, 0, 0, 0, 1, 42, CURSOR, 0, 0, 0, 1, 5]);
            browser
                .write_all(&[1, 1, 3, 0, 0, 4, 0, 5, 1, 0])
                .await
                .unwrap();
            let mut input = [0; 16];
            commands.read_exact(&mut input).await.unwrap();
            assert_eq!(&input, b"C 1\nP 0 4 5\nC 0\n");
            assert!(futures_util::poll!(Box::pin(client.read_u8())).is_pending());
            browser.write_u8(0).await.unwrap();
            let mut delta = [0; 6];
            client.read_exact(&mut delta).await.unwrap();
            assert_eq!(delta, [DELTA, 0, 0, 0, 1, 43]);
        };
        tokio::select! {
            result = send => panic!("unexpected video end: {result:?}"),
            result = receive => panic!("unexpected input end: {result:?}"),
            () = exercise => {}
        }
    }

    #[tokio::test]
    async fn rejects_oversized_packets_before_allocating() {
        let (output, mut helper) = duplex(64);
        let (writer, _client) = duplex(128);
        helper.write_all(&[KEY, 255, 255, 255, 255]).await.unwrap();
        assert_eq!(
            frames(output, writer, None, mpsc::channel(1).0, None)
                .await
                .unwrap_err()
                .kind(),
            io::ErrorKind::InvalidData
        );
    }
    #[test]
    fn rate_tracks_queue_growth_and_recovers_on_a_stable_long_route() {
        let mut rate = Rate::new();
        let start = rate.start;
        let sample = |rate: &mut Rate, ms, delay| {
            let now = start + Duration::from_millis(ms);
            rate.delivered(now - Duration::from_millis(delay), 150_000, now)
        };
        assert_eq!(sample(&mut rate, 120, 120), None);
        assert_eq!(sample(&mut rate, 500, 120), None);
        let reduced = sample(&mut rate, 1000, 250).unwrap();
        assert!(reduced < 6_000_000);
        assert!(sample(&mut rate, 1500, 120).unwrap() > reduced);
    }
}
