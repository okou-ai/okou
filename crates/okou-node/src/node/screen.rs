//! Minimal RFB 3.8 endpoint for the paired browser only. The private helper
//! has no network listener. Its stdout is size (u16 × 2), then repeated
//! encoding (u8), length (u32), access unit. Integers are big endian.
use std::io;
use std::process::Stdio;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream};
use tokio::process::Command;
use tokio::time::timeout;

const VERSION: &[u8; 12] = b"RFB 003.008\n";
const H264: u8 = 50;
const JPEG: u8 = 21;
const CONTINUOUS: i32 = -313;

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

#[cfg(target_os = "macos")]
fn helper() -> io::Result<Command> {
    Ok(Command::new(
        std::env::current_exe()?.with_file_name("okou-screen"),
    ))
}

#[cfg(target_os = "linux")]
fn helper() -> io::Result<Command> {
    let mut cmd = Command::new("/usr/bin/python3");
    cmd.args(["-I", "-u", "-c", include_str!("screen.py")]);
    Ok(cmd)
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
fn helper() -> io::Result<Command> {
    Err(io::ErrorKind::Unsupported.into())
}

pub(super) async fn serve(mut stream: DuplexStream) -> io::Result<()> {
    timeout(Duration::from_secs(10), negotiate(&mut stream)).await??;
    let mut child = helper()?
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let mut input = child.stdin.take().ok_or_else(invalid)?;
    let mut output = child.stdout.take().ok_or_else(invalid)?;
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
    let size = timeout(Duration::from_secs(90), async {
        let size = (output.read_u16().await?, output.read_u16().await?);
        init(&mut stream, size, &mut input).await?;
        io::Result::Ok(size)
    })
    .await??;
    let (reader, writer) = tokio::io::split(stream);
    tokio::select! {
        result = events(reader, input, size) => result,
        result = frames(output, writer, size) => result,
    }
}

async fn negotiate(stream: &mut DuplexStream) -> io::Result<()> {
    stream.write_all(VERSION).await?;
    let mut reply = [0; 12];
    stream.read_exact(&mut reply).await?;
    if &reply != VERSION {
        return Err(invalid());
    }
    // Authentication already happened at the encrypted transport layer.
    stream.write_all(&[1, 1]).await?;
    if stream.read_u8().await? != 1 {
        return Err(invalid());
    }
    stream.write_u32(0).await?;
    stream.read_u8().await?; // ClientInit
    Ok(())
}

async fn encodings(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<Vec<i32>> {
    reader.read_u8().await?;
    let n = reader.read_u16().await?;
    if n > 256 {
        return Err(invalid());
    }
    let mut result = Vec::with_capacity(usize::from(n));
    for _ in 0..n {
        result.push(reader.read_i32().await?);
    }
    Ok(result)
}

type Size = (u16, u16);

async fn init(
    stream: &mut DuplexStream,
    (w, h): Size,
    input: &mut (impl AsyncWrite + Unpin),
) -> io::Result<()> {
    if !(1..=1920).contains(&w) || !(1..=1080).contains(&h) {
        return Err(invalid());
    }
    stream.write_u16(w).await?;
    stream.write_u16(h).await?;
    stream
        .write_all(&[32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 16, 8, 0, 0, 0, 0])
        .await?;
    stream.write_all(b"\0\0\0\x04Okou").await?;
    let mut formats = Vec::new();
    loop {
        match stream.read_u8().await? {
            0 => {
                stream.read_exact(&mut [0; 19]).await?;
            }
            2 => formats = encodings(stream).await?,
            3 => {
                stream.read_exact(&mut [0; 9]).await?;
                break;
            }
            _ => return Err(invalid()),
        }
    }
    if !formats.contains(&CONTINUOUS) || !formats.contains(&i32::from(JPEG)) {
        return Err(invalid());
    }
    // EndOfContinuousUpdates prompts noVNC to enable push mode. One
    // frame per request would otherwise cap the frame rate at 1/RTT.
    stream.write_u8(150).await?;
    input
        .write_all(if formats.contains(&i32::from(H264)) {
            b"H\n"
        } else {
            b"J\n"
        })
        .await
}

async fn events(
    mut reader: impl AsyncRead + Unpin,
    mut input: impl AsyncWrite + Unpin,
    (w, h): Size,
) -> io::Result<()> {
    loop {
        let line = match reader.read_u8().await? {
            2 => {
                encodings(&mut reader).await?;
                continue;
            }
            3 => {
                reader.read_exact(&mut [0; 9]).await?;
                continue;
            }
            4 => {
                let down = reader.read_u8().await? != 0;
                reader.read_u16().await?;
                let key = reader.read_u32().await?;
                if key > i32::MAX as u32 {
                    return Err(invalid());
                }
                format!("K {} {key}\n", u8::from(down))
            }
            5 => {
                let mask = reader.read_u8().await?;
                let x = reader.read_u16().await?.min(w - 1);
                let y = reader.read_u16().await?.min(h - 1);
                format!("P {mask} {x} {y}\n")
            }
            6 => {
                reader.read_exact(&mut [0; 3]).await?;
                let len = u64::from(reader.read_u32().await?);
                if len > 1024 * 1024 {
                    return Err(invalid());
                }
                tokio::io::copy(&mut (&mut reader).take(len), &mut tokio::io::sink()).await?;
                continue;
            }
            150 => {
                if reader.read_u8().await? != 1 {
                    return Err(invalid());
                }
                reader.read_exact(&mut [0; 8]).await?;
                continue;
            }
            _ => return Err(invalid()),
        };
        input.write_all(line.as_bytes()).await?;
    }
}

async fn frames(
    mut output: impl AsyncRead + Unpin,
    mut writer: impl AsyncWrite + Unpin,
    (w, h): Size,
) -> io::Result<()> {
    let mut packet = Vec::new();
    loop {
        let format = output.read_u8().await?;
        let len = output.read_u32().await?;
        if !matches!(format, JPEG | H264) || !(1..=16 * 1024 * 1024).contains(&len) {
            return Err(invalid());
        }
        packet.clear();
        packet.extend_from_slice(&[0, 0, 0, 1, 0, 0, 0, 0]);
        packet.extend_from_slice(&w.to_be_bytes());
        packet.extend_from_slice(&h.to_be_bytes());
        packet.extend_from_slice(&u32::from(format).to_be_bytes());
        if format == H264 {
            packet.extend_from_slice(&len.to_be_bytes());
            packet.extend_from_slice(&[0; 4]);
        }
        let offset = packet.len();
        packet.resize(offset + len as usize, 0);
        output
            .read_exact(packet.get_mut(offset..).ok_or_else(invalid)?)
            .await?;
        writer.write_all(&packet).await?;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;

    #[tokio::test]
    async fn browser_confirms_continuous_updates_and_selects_a_supported_codec() {
        for (advertised, mode) in [(50, b"H\n"), (0, b"J\n")] {
            let (mut host, mut client) = duplex(256);
            let (mut input, mut helper) = duplex(64);
            client.write_all(&[2, 0, 0, 3]).await.unwrap();
            for encoding in [advertised, i32::from(JPEG), CONTINUOUS] {
                client.write_i32(encoding).await.unwrap();
            }
            client.write_all(&[3; 10]).await.unwrap();
            init(&mut host, (640, 480), &mut input).await.unwrap();
            let mut reply = [0; 29];
            client.read_exact(&mut reply).await.unwrap();
            assert_eq!(reply.last(), Some(&150));
            let mut selection = [0; 2];
            helper.read_exact(&mut selection).await.unwrap();
            assert_eq!(&selection, mode);
        }
    }

    #[tokio::test]
    async fn input_clamps_coordinates_and_does_not_forward_clipboard_contents() {
        let (host, mut client) = duplex(64);
        let (input, mut helper) = duplex(64);
        client
            .write_all(&[
                150, 1, 0, 0, 0, 0, 0, 8, 0, 8, 6, 0, 0, 0, 0, 0, 0, 2, 65, 66, 4, 1, 0, 0, 0, 0,
                255, 13, 5, 1, 0, 10, 0, 3,
            ])
            .await
            .unwrap();
        drop(client);
        assert!(events(host, input, (8, 8)).await.is_err());
        let mut text = String::new();
        helper.read_to_string(&mut text).await.unwrap();
        assert_eq!(text, "K 1 65293\nP 1 7 3\n");
    }

    #[tokio::test]
    async fn frames_preserve_annex_b_and_jpeg_boundaries_and_reject_oversized_packets() {
        let (output, mut helper) = duplex(64);
        let (writer, mut client) = duplex(128);
        helper
            .write_all(&[
                50, 0, 0, 0, 5, 0, 0, 0, 1, 101, 21, 0, 0, 0, 4, 255, 216, 255, 217, 21, 255, 255,
                255, 255,
            ])
            .await
            .unwrap();
        assert_eq!(
            frames(output, writer, (8, 8)).await.unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        let mut response = Vec::new();
        client.read_to_end(&mut response).await.unwrap();
        assert_eq!(
            response,
            [
                0, 0, 0, 1, 0, 0, 0, 0, 0, 8, 0, 8, 0, 0, 0, 50, 0, 0, 0, 5, 0, 0, 0, 0, 0, 0, 0,
                1, 101, 0, 0, 0, 1, 0, 0, 0, 0, 0, 8, 0, 8, 0, 0, 0, 21, 255, 216, 255, 217,
            ]
        );
    }
}
