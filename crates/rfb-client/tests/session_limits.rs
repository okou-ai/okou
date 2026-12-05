#![cfg(test)]

pub mod common_framebuffer;

use std::{io, io::Cursor, time::Duration};

use common_framebuffer::*;
use rfb_client::{Capture, Error, Session};
use tokio::{
    io::AsyncWriteExt,
    net::TcpStream,
    time::{Instant, timeout},
};

const MEMORY_LIMIT: usize = 256 * 1024 * 1024;

fn noisy_pixels(width: u16, height: u16) -> Vec<u8> {
    let count = usize::from(width) * usize::from(height);
    let mut pixels = vec![0; count * 4];
    fill_noisy_pixels(pixels.as_chunks_mut::<4>().0, 0, 0);
    pixels
}

fn fill_noisy_pixels(pixels: &mut [[u8; 4]], start: usize, fourth_byte: u8) {
    for (offset, pixel) in pixels.iter_mut().enumerate() {
        let index = start + offset;
        // Deterministic avalanche mixing supplies independent RGB bytes without
        // random seeds. The caller supplies the wire padding or expected alpha.
        let mut value = (index as u32).wrapping_add(0x9e37_79b9);
        value = (value ^ (value >> 16)).wrapping_mul(0x85eb_ca6b);
        value = (value ^ (value >> 13)).wrapping_mul(0xc2b2_ae35);
        value ^= value >> 16;
        *pixel = [
            value as u8,
            (value >> 8) as u8,
            (value >> 16) as u8,
            fourth_byte,
        ];
    }
}

async fn capture_raw(
    session: &mut Session<TcpStream>,
    peer: &mut Peer,
    width: u16,
    height: u16,
    frame: impl AsRef<[u8]>,
) -> Result<Capture, Error> {
    let row_bytes = usize::from(width) * 4;
    let frame_bytes = row_bytes * usize::from(height);
    let server = async move {
        let rows = frame.as_ref();
        assert!(!rows.is_empty() && rows.len().is_multiple_of(row_bytes));
        read_request(peer, false, width, height).await;
        peer.write_all(&[0, 0, 0, 1]).await?;
        peer.write_all(&rectangle(0, 0, width, height, 0, &[]))
            .await?;
        // Repeat a solid band as needed. A complete noisy frame takes one write.
        for offset in (0..frame_bytes).step_by(rows.len()) {
            let write_len = rows.len().min(frame_bytes - offset);
            peer.write_all(&rows[..write_len]).await?;
        }
        // Flushing the TLS peer no longer needs the fixture's source bytes.
        drop(frame);
        peer.flush().await?;
        Ok::<(), io::Error>(())
    };
    let caller = session.capture(Instant::now() + Duration::from_secs(30));
    let (result, sent) = timeout(Duration::from_secs(35), async {
        tokio::join!(caller, server)
    })
    .await
    .expect("bounded full-frame capture and peer cleanup");
    if result.is_ok() {
        sent.unwrap();
    } else if let Err(error) = sent {
        // Budget rejection can close the connection before the complete Raw
        // payload arrives. The client result below still has to be the expected
        // resource/image error, not a transport error disguising the test case.
        assert!(matches!(
            error.kind(),
            io::ErrorKind::BrokenPipe
                | io::ErrorKind::ConnectionReset
                | io::ErrorKind::ConnectionAborted
                | io::ErrorKind::UnexpectedEof
        ));
    }
    result
}

#[tokio::test]
async fn captures_the_maximum_frame_as_complete_png_within_the_shared_budget() {
    const ROWS_PER_WRITE: usize = 8;
    let (client, mut peer) = initialized(6144, 3456).await;
    let mut session = Session::new(client);
    let rows = [17, 34, 51, 0].repeat(6144 * ROWS_PER_WRITE);
    let capture = capture_raw(&mut session, &mut peer, 6144, 3456, rows.as_slice())
        .await
        .unwrap();
    assert_eq!(
        (capture.metadata().width, capture.metadata().height),
        (6144, 3456)
    );
    let mut reader = png::Decoder::new(Cursor::new(capture.png()))
        .read_info()
        .unwrap();
    let info = reader.info();
    let dimensions = info
        .frame_control
        .as_ref()
        .map_or(info.size(), |frame| (frame.width, frame.height));
    assert_eq!(dimensions, (6144, 3456));
    assert_eq!(
        reader.output_color_type(),
        (png::ColorType::Rgba, png::BitDepth::Eight)
    );
    let decoded_size = reader.output_buffer_size().unwrap();
    assert_eq!(decoded_size, 6144 * 3456 * 4);
    let expected_row = [17, 34, 51, 255].repeat(6144);
    // Compare every decoded pixel while retaining only the decoder's row buffer.
    let mut decoded_bytes = 0;
    while let Some(row) = reader.next_row().unwrap() {
        let actual = row.data();
        assert_eq!(
            actual,
            &expected_row[..actual.len()],
            "maximum-frame PNG pixel bytes changed"
        );
        decoded_bytes += actual.len();
    }
    assert_eq!(decoded_bytes, decoded_size);
    drop(expected_row);
    drop(reader);
    let (retained, peak) = session.memory_usage();
    assert!(retained <= peak && peak <= MEMORY_LIMIT);
    eprintln!(
        "maximum-frame PNG: bytes={}, retained={retained}, peak={peak}",
        capture.png().len()
    );
    session.close();
    disconnected(&mut peer).await;
    assert!(session.memory_usage().0 >= capture.png().len());
    drop(capture);
    assert_eq!(session.memory_usage().0, 0);
}

#[tokio::test]
async fn captures_noisy_6k_above_the_old_image_limit_and_releases_storage() {
    const WIDTH: u16 = 6144;
    const HEIGHT: u16 = 3456;
    // Build the independent input before starting the operation deadline.
    let pixels = noisy_pixels(WIDTH, HEIGHT);
    let (client, mut peer) = initialized(WIDTH, HEIGHT).await;
    let mut session = Session::new(client);
    let capture = capture_raw(&mut session, &mut peer, WIDTH, HEIGHT, pixels)
        .await
        .unwrap();
    assert_eq!(
        (capture.metadata().width, capture.metadata().height),
        (WIDTH, HEIGHT)
    );
    assert!(capture.png().len() > 16 * 1024 * 1024);
    assert!(capture.png().len() <= 96 * 1024 * 1024);
    let mut reader = png::Decoder::new(Cursor::new(capture.png()))
        .read_info()
        .unwrap();
    // Regenerate one expected RGBA row at a time after releasing the RGBX frame.
    let width = usize::from(WIDTH);
    let mut expected = vec![[0; 4]; width];
    for y in 0..usize::from(HEIGHT) {
        let row = reader
            .next_row()
            .unwrap()
            .expect("PNG must contain every original row");
        fill_noisy_pixels(&mut expected, y * width, 255);
        assert_eq!(row.data(), expected.as_flattened());
    }
    assert!(reader.next_row().unwrap().is_none(), "PNG has excess rows");
    drop(expected);
    assert!(session.memory_usage().1 <= MEMORY_LIMIT);
    eprintln!(
        "noisy 6K PNG: bytes={}, retained={}, peak={}",
        capture.png().len(),
        session.memory_usage().0,
        session.memory_usage().1
    );
    drop(reader);
    session.close();
    disconnected(&mut peer).await;
    assert!(session.memory_usage().0 >= capture.png().len());
    drop(capture);
    assert_eq!(session.memory_usage().0, 0);
}

#[tokio::test]
async fn retained_captures_exhaust_the_shared_budget_and_release_it_when_dropped() {
    // Each smaller capture is below 16 MiB individually. Retaining their
    // actual noisy PNG buffers, rather than synthetic reservations, eventually
    // prevents another real capture from fitting the shared 256 MiB budget.
    // Leave headroom for framing even when the selected deflate encoder
    // produces close to the uncompressed pixel size.
    const WIDTH: u16 = 1856;
    const HEIGHT: u16 = 2048;
    let pixels = noisy_pixels(WIDTH, HEIGHT);
    let (client, mut peer) = initialized(WIDTH, HEIGHT).await;
    let mut session = Session::new(client);
    let mut captures = Vec::new();
    let mut exhausted = false;
    for _ in 0..20 {
        match capture_raw(&mut session, &mut peer, WIDTH, HEIGHT, pixels.as_slice()).await {
            Ok(capture) => {
                assert!(capture.png().len() > 8 * 1024 * 1024);
                assert!(
                    capture.png().len() <= 16 * 1024 * 1024,
                    "fixture capture should stay below 16 MiB, got {} bytes",
                    capture.png().len()
                );
                captures.push(capture);
            }
            Err(Error::ResourceLimit) => {
                exhausted = true;
                break;
            }
            Err(error) => panic!("unexpected retained-capture failure: {error}"),
        }
    }
    assert!(
        exhausted,
        "retained image buffers must consume the session budget"
    );
    assert!(captures.len() >= 2);
    assert!(session.is_closed());
    disconnected(&mut peer).await;
    let image_bytes: usize = captures.iter().map(|capture| capture.png().len()).sum();
    let (retained, peak) = session.memory_usage();
    assert!(retained >= image_bytes && peak <= MEMORY_LIMIT);
    eprintln!(
        "retained PNG limit: captures={}, image_bytes={image_bytes}, retained={retained}, peak={peak}",
        captures.len()
    );
    let removed = captures.pop().unwrap();
    let removed_bytes = removed.png().len();
    drop(removed);
    assert!(session.memory_usage().0 <= retained - removed_bytes);
    drop(captures);
    assert_eq!(session.memory_usage().0, 0);
}
