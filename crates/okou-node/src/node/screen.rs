//! One screen protocol. The helper writes a display header followed
//! by complete access units, never a network socket. See docs/node-tunnel-protocol.md.
mod handoff;
mod iroh_rate;
use bytes::Buf;
pub(super) use handoff::Hub;
use handoff::{HANDOFF, Helper, Request, Seat};
use iroh_rate::IrohRate;
use std::io;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::process::Command;
use tokio::sync::{mpsc, watch};
use tokio::time::{Instant, timeout};

const MAX_PENDING: usize = 6;

enum PendingFrame {
    Probe,
    Picture,
    Timed(u32),
}

const AVC: u8 = 1;
const HEVC: u8 = 2;
const KEY: u8 = 1;
const DELTA: u8 = 2;
const CURSOR: u8 = 3;
const DISPLAYS: u8 = 4;
const TIMED_DELTA: u8 = 5;
const PRIVACY: u8 = 6;
const PROBE_BYTES: u32 = 28 * 1024;
const SWITCH: u8 = 0x20;
const FEEDBACK: u8 = 0x40;
const MAX_DISPLAY_PACKET: u32 = 16 + 64 * 9;
type Size = (u16, u16);

pub(super) fn features() -> Vec<String> {
    let mut features = vec![
        "displaySwitch".into(),
        "resolution".into(),
        #[cfg(target_os = "macos")]
        "pixelScroll".into(),
        #[cfg(target_os = "macos")]
        "privacyScreen".into(),
        #[cfg(target_os = "macos")]
        "desktopHandoff".into(),
        #[cfg(any(target_os = "macos", target_os = "linux"))]
        "clipboard".into(),
    ];
    // The separately installed login helper cannot reselect its X root.
    #[cfg(target_os = "linux")]
    if greeter_socket().is_some() {
        return features;
    }
    features.push("videoFeedback".into());
    features
}

fn validate_flags(flags: u8) -> io::Result<()> {
    if (flags & HANDOFF != 0 && !cfg!(target_os = "macos"))
        || flags & (AVC | HEVC) == 0
        || (flags & (FEEDBACK | HANDOFF) != 0 && flags & SWITCH == 0)
    {
        return Err(invalid());
    }
    Ok(())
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

fn clipboard_helper() -> io::Result<Command> {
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

// The screen owns its clipboard helper. Dropping the screen closes queued streams.
async fn clipboard(mut streams: tokio::sync::mpsc::Receiver<super::session::TunnelStream>) {
    while let Some(stream) = streams.recv().await {
        let _ = clipboard_link(stream).await;
    }
}

async fn clipboard_link(stream: super::session::TunnelStream) -> io::Result<()> {
    let staging = tempfile::tempdir()?;
    let mut child = clipboard_helper()?
        .arg(staging.path())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let mut output = child.stdout.take().ok_or(io::ErrorKind::BrokenPipe)?;
    let mut input = child.stdin.take().ok_or(io::ErrorKind::BrokenPipe)?;
    let (mut recv, mut send) = stream.into_inner();
    tokio::select! {
        result = tokio::io::copy(&mut recv, &mut input) => result.map(|_| ()),
        result = tokio::io::copy(&mut output, &mut send) => result.map(|_| ()),
    }
}

pub(super) async fn serve(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    bind_clipboard: impl FnOnce(mpsc::Sender<super::session::TunnelStream>),
    connection: iroh::endpoint::Connection,
    hub: &Hub,
) -> io::Result<()> {
    stream.write_all(b"OKS2").await?;
    stream.flush().await?;
    let flags = timeout(Duration::from_secs(10), stream.read_u8()).await??;
    validate_flags(flags)?;
    let (mut seat, streams) = handoff::admit(
        &mut stream,
        cfg!(target_os = "macos").then_some(hub),
        flags,
        bind_clipboard,
    )
    .await?;
    let mut process = match seat.as_mut().and_then(|seat| seat.helper.take()) {
        Some(process) => process,
        None => {
            // Legacy, fixed-geometry helpers cannot own a privacy screen or restart in place.
            if let Some(seat) = &mut seat
                && seat.replacing
            {
                stream.write_u8(0).await?;
                seat.replacing = false;
            }
            spawn_helper()?
        }
    };
    let request = serve_after_flags(
        &mut stream,
        flags,
        &mut process.input,
        &mut process.output,
        streams,
        connection,
        seat,
    )
    .await?;
    if let Some(request) = request {
        request
            .finish(
                (flags & SWITCH != 0).then_some(process),
                stream,
                flags & HANDOFF != 0,
            )
            .await?;
    }
    Ok(())
}

fn spawn_helper() -> io::Result<Helper> {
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
    Ok(Helper {
        input,
        output,
        _lifetime: _guard,
    })
}

async fn serve_after_flags(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    flags: u8,
    mut input: impl AsyncWrite + Unpin,
    mut output: impl AsyncRead + Unpin,
    streams: mpsc::Receiver<super::session::TunnelStream>,
    connection: iroh::endpoint::Connection,
    mut seat: Option<Seat>,
) -> io::Result<Option<Request>> {
    let switching_viewer = seat.as_ref().is_some_and(|seat| seat.replacing);
    let flags = flags & !HANDOFF;
    let header = if switching_viewer {
        let (style, header) = timeout(
            Duration::from_secs(10),
            handoff::restart(&mut input, &mut output, flags),
        )
        .await??;
        stream.write_u8(style).await?;
        header
    } else {
        input.write_all(format!("{flags}\n").as_bytes()).await?;
        let mut header = [0; 5];
        timeout(Duration::from_secs(90), output.read_exact(&mut header)).await??;
        header
    };
    let (header, size, _, local_cursor) = decode_header(header, flags)?;
    stream.write_all(&header).await?;
    stream.write_u8(u8::from(local_cursor)).await?;
    stream.flush().await?;

    // OKS2 reserves a zero-length offer for in-stream video.
    if timeout(Duration::from_secs(12), stream.read_u32()).await?? != 0 {
        return Err(invalid());
    }
    let (sent, pending) = mpsc::channel(MAX_PENDING);
    sent.try_send(PendingFrame::Probe).map_err(|_| invalid())?;
    stream.write_all(&[0; 5]).await?;
    stream.flush().await?;
    let (next_frame, requests) = mpsc::channel(4);
    let mut feedback = IrohRate::new(connection, size);
    let probes = (flags & FEEDBACK != 0).then(|| feedback.enable_probes());
    let (geometry, current) = watch::channel((0, size));
    let switch = flags & SWITCH != 0;
    input.write_all(b"V\n").await?;
    let (reader, writer) = tokio::io::split(stream);
    tokio::select! {
        _ = clipboard(streams) => Ok(None),
        result = events(reader, input, size, pending, requests, feedback, switch.then_some(current)) => result.map(|()| None),
        result = frames(output, writer, sent, next_frame, switch.then_some(geometry), probes, seat.as_mut().map(|seat| &mut seat.requests)) => result,
    }
}

async fn events(
    mut reader: impl AsyncRead + Unpin,
    mut input: impl AsyncWrite + Unpin,
    (mut w, mut h): Size,
    mut pending: mpsc::Receiver<PendingFrame>,
    mut requests: mpsc::Receiver<()>,
    mut feedback: IrohRate,
    geometry: Option<watch::Receiver<(u32, Size)>>,
) -> io::Result<()> {
    let mut ready = 0;
    loop {
        let kind = tokio::select! {
            Some(()) = requests.recv() => {
                feedback.frame_sent();
                continue;
            }
            () = feedback.grant(pending.len()) => {
                input.write_all(b"G\n").await?;
                continue;
            }
            kind = reader.read_u8() => kind?,
        };
        let line = match kind {
            0 | 7 => {
                match (kind, pending.try_recv().map_err(|_| invalid())?) {
                    (0, PendingFrame::Probe) => continue,
                    (0, PendingFrame::Picture) => {}
                    (7, PendingFrame::Timed(bytes)) => {
                        feedback.measured(bytes, reader.read_u32().await?);
                    }
                    _ => return Err(invalid()),
                }
                let Some(target) = feedback.decoded() else {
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
            4 if geometry.is_some() => format!("S {}\n", reader.read_u32().await?),
            6 => {
                let current = geometry.as_ref().ok_or_else(invalid)?;
                let epoch = reader.read_u32().await?;
                let (latest, size) = *current.borrow();
                if epoch != latest || epoch <= ready || size.0 == 0 {
                    continue;
                }
                // The old decoder has stopped. The helper cannot send a new
                // picture until it receives R, so every queued ACK is obsolete.
                ready = epoch;
                while pending.try_recv().is_ok() {}
                while requests.try_recv().is_ok() {}
                (w, h) = size;
                feedback.reset(size);
                format!("R {epoch}\n")
            }
            8 | 9 if cfg!(target_os = "macos") && geometry.is_some() => {
                let value = reader.read_u8().await?;
                match (kind, value) {
                    (8, 0..=4) => format!("M {value}\n"),
                    (9, 1..=3) => format!("Q {value}\n"),
                    _ => return Err(invalid()),
                }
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
    sent: mpsc::Sender<PendingFrame>,
    next_frame: mpsc::Sender<()>,
    geometry: Option<watch::Sender<(u32, Size)>>,
    mut probes: Option<watch::Receiver<Instant>>,
    mut handoff: Option<&mut mpsc::Receiver<Request>>,
) -> io::Result<Option<Request>> {
    loop {
        // Never interrupt a partial helper packet or split a viewer packet.
        let kind = if let Some(requests) = &mut handoff {
            tokio::select! {
                biased;
                Some(request) = requests.recv() => {
                    if request.cancelled() { continue; }
                    return Ok(Some(request));
                }
                kind = output.read_u8() => kind?,
            }
        } else {
            output.read_u8().await?
        };
        let len = output.read_u32().await?;
        if !matches!(kind, KEY | DELTA | CURSOR | DISPLAYS | PRIVACY)
            || (kind == PRIVACY && (geometry.is_none() || len != 2))
            || (kind == DISPLAYS
                && (geometry.is_none()
                    || !(16..=MAX_DISPLAY_PACKET).contains(&len)
                    || !(len - 16).is_multiple_of(9)))
            || !(1..=16 * 1024 * 1024).contains(&len)
            || (kind == CURSOR && len > 65536)
        {
            return Err(invalid());
        }
        // Stall the raw frame producer before reading another encoded frame.
        // Never discard reference pictures or block the independent input loop.
        let slot = if matches!(kind, KEY | DELTA) {
            Some(sent.reserve().await.map_err(|_| invalid())?)
        } else {
            None
        };
        let mut data = vec![0; len as usize];
        output.read_exact(&mut data).await?;
        if kind == DISPLAYS {
            // The fixed prefix was length-checked before allocation.
            let mut header = data.as_slice();
            let epoch = header.get_u32();
            header.advance(8); // Completed selections and active display ID.
            let width = header.get_u16();
            let height = header.get_u16();
            if epoch == 0 || width > 3840 || height > 2160 || (width == 0) != (height == 0) {
                return Err(invalid());
            }
            geometry
                .as_ref()
                .ok_or_else(invalid)?
                .send_replace((epoch, (width, height)));
        }
        // Use a moving desktop's next substantial delta. Never synthesize
        // a picture on an idle screen or pad a frame already large enough.
        let timed = kind == DELTA
            && len >= 8192
            && probes.as_mut().is_some_and(|due| {
                if !due.has_changed().unwrap_or(false) || *due.borrow() > Instant::now() {
                    return false;
                }
                due.borrow_and_update();
                true
            });
        let size = if timed { len.max(PROBE_BYTES) } else { len };
        if let Some(slot) = slot {
            slot.send(if timed {
                PendingFrame::Timed(size)
            } else {
                PendingFrame::Picture
            });
        }
        if timed {
            data.resize(size as usize, 0);
            writer.write_u8(TIMED_DELTA).await?;
            writer.write_u32(size + 4).await?;
        } else {
            writer.write_u8(kind).await?;
        }
        writer.write_u32(len).await?;
        writer.write_all(&data).await?;
        writer.flush().await?;
        if matches!(kind, KEY | DELTA) {
            next_frame.send(()).await.map_err(|_| invalid())?;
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

    async fn screen_connections() -> (
        iroh::endpoint::Connection,
        iroh::endpoint::Connection,
        iroh::Endpoint,
        iroh::Endpoint,
    ) {
        use crate::node::iroh::TUNNEL_V3_ALPN;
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
        (connected.unwrap(), accepted.unwrap(), client, server)
    }
    #[test]
    fn display_extension_preserves_the_ceiling_and_reserved_bits() {
        assert!(features().contains(&"displaySwitch".into()));
        assert!(validate_flags(0x1f).is_ok());
        assert!(validate_flags(SWITCH | 0x1f).is_ok());
        assert!(validate_flags(SWITCH).is_err());
        assert!(validate_flags(FEEDBACK | AVC).is_err());
        assert!(validate_flags(FEEDBACK | SWITCH | AVC).is_ok());
        assert!(validate_flags(0x80 | AVC).is_err());
    }

    #[cfg(target_os = "macos")]
    #[tokio::test]
    async fn privacy_and_quality_share_the_live_display_stream() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        let (_, current) = watch::channel((1, (8, 8)));
        client
            .write_all(&[8, 1, 9, 3, 8, 4, 8, 0, 8, 5])
            .await
            .unwrap();
        let result = events(
            host,
            input,
            (8, 8),
            mpsc::channel(1).1,
            mpsc::channel(1).1,
            IrohRate::new(screen_connections().await.1, (8, 8)),
            Some(current),
        )
        .await;
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidData);
        let mut lines = String::new();
        helper.read_to_string(&mut lines).await.unwrap();
        assert_eq!(lines, "M 1\nQ 3\nM 4\nM 0\n");
    }

    #[tokio::test]
    async fn privacy_status_needs_no_video_ack() {
        let (mut helper, output) = duplex(64);
        let (writer, mut viewer) = duplex(64);
        let (sent, mut pending) = mpsc::channel(1);
        let (geometry, _) = watch::channel((1, (8, 8)));
        let packet = [PRIVACY, 0, 0, 0, 2, 4, 0];
        helper.write_all(&packet).await.unwrap();
        helper.shutdown().await.unwrap();
        let result = frames(
            output,
            writer,
            sent,
            mpsc::channel(1).0,
            Some(geometry),
            None,
            None,
        )
        .await;
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
        let mut data = vec![];
        viewer.read_to_end(&mut data).await.unwrap();
        assert_eq!(data, packet);
        assert!(pending.recv().await.is_none());
    }

    #[tokio::test]
    async fn only_the_latest_geometry_retires_pending_pictures_and_remaps_input() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        let (sent, pending) = mpsc::channel(2);
        sent.try_send(PendingFrame::Timed(PROBE_BYTES)).unwrap();
        sent.try_send(PendingFrame::Picture).unwrap();
        // A timed ACK retires only its own picture. READY retires the other one.
        client.write_u8(7).await.unwrap();
        client.write_u32(50_000).await.unwrap();
        let (_tx, current) = watch::channel((3, (24, 6)));
        client
            .write_all(&[
                4, 0, 0, 0, 1, 6, 0, 0, 0, 2, 6, 0, 0, 0, 3, 3, 1, 0, 18, 0, 10, 0,
            ])
            .await
            .unwrap();
        let result = events(
            host,
            input,
            (8, 8),
            pending,
            mpsc::channel(1).1,
            IrohRate::new(screen_connections().await.1, (8, 8)),
            Some(current),
        )
        .await;
        // The final ACK has no picture left to acknowledge.
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidData);
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "S 1\nR 3\nP 1 18 5\n");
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
                IrohRate::new(screen_connections().await.1, (8, 8)),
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
    async fn v3_waits_for_the_first_decode_without_blocking_input_or_cursor() {
        let (client, server, _client_endpoint, _server_endpoint) = screen_connections().await;
        let (send, recv) = client.open_bi().await.unwrap();
        let mut viewer = tokio::io::join(recv, send);
        viewer.write_u8(AVC).await.unwrap();
        let (send, recv) = server.accept_bi().await.unwrap();
        let mut host = tokio::io::join(recv, send);
        let flags = host.read_u8().await.unwrap();
        let (input, mut commands) = duplex(64);
        let (mut helper, output) = duplex(64);
        let (_sender, streams) = mpsc::channel(1);
        let capture = serve_after_flags(host, flags, input, output, streams, server.clone(), None);
        let client = async {
            helper.write_all(&[0, 8, 0, 8, AVC]).await.unwrap();
            let mut header = [0; 6];
            viewer.read_exact(&mut header).await.unwrap();
            assert_eq!(header, [0, 8, 0, 8, AVC, 1]);
            viewer.write_u32(0).await.unwrap();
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
            IrohRate::new(screen_connections().await.1, (8, 8)),
            None,
        )
        .await;
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "W 7 3 -8 258\n");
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
        let (next, requests) = mpsc::channel(1);
        let send = frames(output, writer, sent, next, None, None, None);
        let receive = events(
            reader,
            input,
            (8, 8),
            pending,
            requests,
            IrohRate::new(screen_connections().await.1, (8, 8)),
            None,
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
    async fn a_probe_uses_one_delta_and_only_pads_the_shortfall() {
        let (mut helper, output) = duplex(64);
        let (writer, mut viewer) = duplex(64);
        let (sent, mut pending) = mpsc::channel(MAX_PENDING);
        let (next, mut requests) = mpsc::channel(4);
        let (schedule, probes) = watch::channel(Instant::now());
        let send = frames(output, writer, sent, next, None, Some(probes), None);
        let produce = async {
            for len in [64, 8192, 8192, 32_768] {
                helper.write_u8(DELTA).await.unwrap();
                helper.write_u32(len).await.unwrap();
                helper.write_all(&vec![42; len as usize]).await.unwrap();
            }
        };
        let consume = async {
            schedule.send_replace(Instant::now());
            for (len, timed) in [(64, false), (8192, true), (8192, false), (32_768, true)] {
                let size = if timed { len.max(PROBE_BYTES) } else { len };
                if timed {
                    assert_eq!(viewer.read_u8().await.unwrap(), TIMED_DELTA);
                    assert_eq!(viewer.read_u32().await.unwrap(), size + 4);
                    assert!(
                        matches!(pending.recv().await, Some(PendingFrame::Timed(n)) if n == size)
                    );
                } else {
                    assert_eq!(viewer.read_u8().await.unwrap(), DELTA);
                    assert!(matches!(pending.recv().await, Some(PendingFrame::Picture)));
                }
                assert_eq!(viewer.read_u32().await.unwrap(), len);
                if !timed && len == 8192 {
                    schedule.send_replace(Instant::now());
                }
                let mut payload = vec![0; size as usize];
                viewer.read_exact(&mut payload).await.unwrap();
                let (video, padding) = payload.split_at(len as usize);
                assert!(video.iter().all(|byte| *byte == 42));
                assert!(padding.iter().all(|byte| *byte == 0));
                requests.recv().await.unwrap();
            }
        };
        tokio::select! {
            result = send => panic!("unexpected end of stream: {result:?}"),
            () = async {tokio::join!(produce, consume);} => {}
        }
    }

    #[tokio::test]
    async fn rejects_oversized_packets_before_allocating() {
        let (output, mut helper) = duplex(64);
        let (writer, _client) = duplex(128);
        helper.write_all(&[KEY, 255, 255, 255, 255]).await.unwrap();
        assert_eq!(
            frames(
                output,
                writer,
                mpsc::channel(1).0,
                mpsc::channel(1).0,
                None,
                None,
                None
            )
            .await
            .unwrap_err()
            .kind(),
            io::ErrorKind::InvalidData
        );
    }
}
