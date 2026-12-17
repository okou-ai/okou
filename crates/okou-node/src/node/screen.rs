//! One paired screen protocol. The helper writes a display header followed
//! by complete access units, never a network socket. See docs/node-tunnel-protocol.md.
mod direct_rate;
mod video;
use direct_rate::{DirectRate, Sample};
use std::io;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream};
use tokio::process::Command;
use tokio::sync::mpsc;
use tokio::time::{Instant, timeout};

use crate::node::iroh::screen_dgram::{STREAM_CMD_KEYFRAME, ScreenDgramSender};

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

enum VideoTransport {
    WebRtc(video::Video),
    QuicDgram(Box<ScreenDgramSender>),
}

pub(super) async fn serve(
    mut stream: DuplexStream,
    streams: mpsc::Receiver<super::session::TunnelStream>,
    secret: [u8; 32],
    iroh_conn: Option<iroh::endpoint::Connection>,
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
    serve_after_flags(stream, flags, input, output, streams, secret, iroh_conn).await
}

/// Runs the `OKS2` display header, transport negotiation, input loop, and frame pump
/// against an explicit helper `(input, output)` pair.
///
/// On Tunnel v3 (`iroh_conn.is_some()`), WebRTC (`video::negotiate` / `RTCPeerConnection`) is
/// NEVER invoked:
/// - `mode_token == 0`: encrypted `OKS2` stream (browser WebCodecs path, no reply byte).
/// - `mode_token != 0`: QUIC datagrams + adaptive Cauchy RS-FEC (both direct and relayed paths),
///   replying `1u8` when `max_datagram_size >= 1024` or `0u8` to fall back to the `OKS2` stream.
pub async fn serve_v3_with_helper(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    input: impl AsyncWrite + Unpin,
    output: impl AsyncRead + Unpin,
    secret: [u8; 32],
    iroh_conn: iroh::endpoint::Connection,
) -> io::Result<()> {
    stream.write_all(b"OKS2").await?;
    stream.flush().await?;
    let flags = timeout(Duration::from_secs(10), stream.read_u8()).await??;
    if flags > 0x1f || flags & (AVC | HEVC) == 0 {
        return Err(invalid());
    }
    let (_tx, streams) = mpsc::channel(1);
    serve_after_flags(
        stream,
        flags,
        input,
        output,
        streams,
        secret,
        Some(iroh_conn),
    )
    .await
}

async fn serve_after_flags(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    flags: u8,
    mut input: impl AsyncWrite + Unpin,
    mut output: impl AsyncRead + Unpin,
    streams: mpsc::Receiver<super::session::TunnelStream>,
    secret: [u8; 32],
    iroh_conn: Option<iroh::endpoint::Connection>,
) -> io::Result<()> {
    input.write_all(format!("{flags}\n").as_bytes()).await?;
    let mut header = [0; 5];
    timeout(Duration::from_secs(90), output.read_exact(&mut header)).await??;
    let (header, size, codec, local_cursor) = decode_header(header, flags)?;
    stream.write_all(&header).await?;
    stream.write_u8(u8::from(local_cursor)).await?;
    stream.flush().await?;

    let (refresh, requests) = mpsc::channel(4);
    let video = if let Some(conn) = iroh_conn {
        // Tunnel v3 NEVER negotiates WebRTC / RTCPeerConnection.
        let mode_token = timeout(Duration::from_secs(12), stream.read_u32()).await??;
        if mode_token == 0 {
            None
        } else {
            match ScreenDgramSender::new(conn, mode_token, secret, refresh.clone())? {
                Some(sender) => {
                    stream.write_u8(1).await?;
                    stream.flush().await?;
                    Some(VideoTransport::QuicDgram(Box::new(sender)))
                }
                None => {
                    stream.write_u8(0).await?;
                    stream.flush().await?;
                    None
                }
            }
        }
    } else {
        timeout(
            Duration::from_secs(12),
            video::negotiate(&mut stream, codec),
        )
        .await??
        .map(VideoTransport::WebRtc)
    };

    let webrtc_feedback = match &video {
        Some(VideoTransport::WebRtc(v)) => Some(v.feedback()),
        _ => None,
    };
    let (sent, pending) = mpsc::channel(6);
    if video.is_none() {
        // Measure unloaded RTT before the first large key frame.
        sent.try_send((Instant::now(), 0)).map_err(|_| invalid())?;
        stream.write_all(&[0; 5]).await?;
        stream.flush().await?;
        input.write_all(b"R\n").await?;
    } else {
        input.write_all(b"D\n").await?;
    }
    let direct_rate =
        matches!(&video, Some(VideoTransport::WebRtc(_))).then(|| DirectRate::new(size));
    let (reader, writer) = tokio::io::split(stream);
    tokio::select! {
        _ = super::desktop::clipboard(streams, secret) => Ok(()),
        result = events(reader, input, size, pending, requests, direct_rate) => result,
        result = frames(output, writer, video, sent) => result,
        result = video::feedback(webrtc_feedback, refresh) => result,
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

async fn events(
    mut reader: impl AsyncRead + Unpin,
    mut input: impl AsyncWrite + Unpin,
    (w, h): Size,
    mut pending: mpsc::Receiver<(Instant, usize)>,
    mut requests: mpsc::Receiver<()>,
    mut direct_rate: Option<DirectRate>,
) -> io::Result<()> {
    let mut rate = Rate::new();
    loop {
        let kind = tokio::select! {
            Some(()) = requests.recv() => {
                input.write_all(b"I\n").await?;
                continue;
            }
            kind = reader.read_u8() => kind?,
        };
        let line = match kind {
            0 => {
                let (sent, bytes) = pending.try_recv().map_err(|_| invalid())?;
                let Some(target) = rate.delivered(sent, bytes, Instant::now()) else {
                    continue;
                };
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
                let controller = direct_rate.as_mut().ok_or_else(invalid)?;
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
            STREAM_CMD_KEYFRAME => "I\n".to_string(),
            _ => return Err(invalid()),
        };
        input.write_all(line.as_bytes()).await?;
    }
}

async fn frames(
    mut output: impl AsyncRead + Unpin,
    mut writer: impl AsyncWrite + Unpin,
    mut video: Option<VideoTransport>,
    sent: mpsc::Sender<(Instant, usize)>,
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
        if kind != CURSOR {
            match &mut video {
                Some(VideoTransport::WebRtc(rtc)) => {
                    rtc.send(data).await?;
                    continue;
                }
                Some(VideoTransport::QuicDgram(dgram)) => {
                    if dgram.send_frame(kind, &data).await? {
                        continue;
                    }
                    // Datagram transport fell back mid-session; emit on encrypted stream.
                }
                None => {}
            }
        }
        if let Some(slot) = slot {
            slot.send((Instant::now(), data.len()));
        }
        writer.write_u8(kind).await?;
        writer.write_u32(len).await?;
        writer.write_all(&data).await?;
        writer.flush().await?;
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
                None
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
    async fn stream_keyframe_opcode_writes_i_to_helper() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        client.write_all(&[STREAM_CMD_KEYFRAME]).await.unwrap();
        client.shutdown().await.unwrap();
        let result = events(
            host,
            input,
            (8, 8),
            mpsc::channel(1).1,
            mpsc::channel(1).1,
            None,
        )
        .await;
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "I\n");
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
            None,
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
            Some(DirectRate::new(size)),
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
        for (rate, loss) in [(None, 10_u16), (Some(DirectRate::new((8, 8))), 1001)] {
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
        let send = frames(output, writer, None, sent);
        let receive = events(reader, input, (8, 8), pending, mpsc::channel(1).1, None);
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
            frames(output, writer, None, mpsc::channel(1).0)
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
