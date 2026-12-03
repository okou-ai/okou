use std::io;
use std::time::Duration;

use guest_control_proto::{
    HEADER_SIZE, MAX_MESSAGE_SIZE, MIN_BODY_SIZE, MSG_PING, MSG_PONG, MSG_READY, RawMessage,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

#[derive(Default)]
pub(crate) struct GuestFrameTimeouts {
    pub(crate) header: Option<Duration>,
    pub(crate) body: Option<Duration>,
}

pub(crate) async fn read_vsock_message(stream: &mut (impl AsyncRead + Unpin)) -> RawMessage {
    read_vsock_message_with_timeouts(stream, GuestFrameTimeouts::default())
        .await
        .expect("read Guest Control frame")
}

/// Read one frame and leave any following bytes in the stream.
pub(crate) async fn read_vsock_message_with_timeouts(
    stream: &mut (impl AsyncRead + Unpin),
    timeouts: GuestFrameTimeouts,
) -> io::Result<RawMessage> {
    let mut header = [0; HEADER_SIZE];
    read_exact(stream, &mut header, timeouts.header).await?;

    let body_len = u32::from_be_bytes(header) as usize;
    if !(MIN_BODY_SIZE..=MAX_MESSAGE_SIZE).contains(&body_len) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid Guest Control body length: {body_len}"),
        ));
    }

    let mut body = vec![0; body_len];
    read_exact(stream, &mut body, timeouts.body).await?;
    Ok(RawMessage {
        msg_type: body[0],
        seq: u32::from_be_bytes(body[1..MIN_BODY_SIZE].try_into().unwrap()),
        payload: body[MIN_BODY_SIZE..].to_vec(),
    })
}

async fn read_exact(
    stream: &mut (impl AsyncRead + Unpin),
    buffer: &mut [u8],
    timeout: Option<Duration>,
) -> io::Result<()> {
    match timeout {
        Some(limit) => tokio::time::timeout(limit, stream.read_exact(buffer)).await?,
        None => stream.read_exact(buffer).await,
    }
    .map(|_| ())
}

pub(crate) async fn mock_vsock_handshake(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    timeouts: GuestFrameTimeouts,
) {
    let ready = guest_control_proto::encode(MSG_READY, 0, &[]).unwrap();
    stream.write_all(&ready).await.unwrap();

    let ping = read_vsock_message_with_timeouts(stream, timeouts)
        .await
        .expect("read Guest Control handshake PING");
    assert_eq!(ping.msg_type, MSG_PING);

    let pong = guest_control_proto::encode(MSG_PONG, ping.seq, &[]).unwrap();
    stream.write_all(&pong).await.unwrap();
}

#[tokio::test(start_paused = true)]
async fn mock_guest_replies_to_split_ping_with_matching_pong() {
    let (mut host, mut guest) = tokio::io::duplex(64);
    let ping_seq = 1;
    let ping = guest_control_proto::encode(MSG_PING, ping_seq, &[]).unwrap();

    tokio::time::timeout(Duration::from_secs(1), async {
        let mut handshake = std::pin::pin!(mock_vsock_handshake(&mut guest, Default::default()));
        assert!(futures_util::poll!(handshake.as_mut()).is_pending());

        let mut reply = [0; HEADER_SIZE + MIN_BODY_SIZE];
        host.read_exact(&mut reply).await.unwrap();
        assert_eq!(
            reply.as_slice(),
            guest_control_proto::encode(MSG_READY, 0, &[]).unwrap()
        );

        host.write_all(&ping[..HEADER_SIZE]).await.unwrap();
        // Poll while only the length header is available.
        assert!(futures_util::poll!(handshake.as_mut()).is_pending());
        host.write_all(&ping[HEADER_SIZE..]).await.unwrap();
        handshake.await;

        host.read_exact(&mut reply).await.unwrap();
        assert_eq!(
            reply.as_slice(),
            guest_control_proto::encode(MSG_PONG, ping_seq, &[]).unwrap()
        );
    })
    .await
    .expect("complete split PING handshake");
}

#[tokio::test]
async fn reads_two_frames_from_one_write_in_order() {
    let (mut host, mut guest) = tokio::net::UnixStream::pair().unwrap();
    let mut frames = guest_control_proto::encode(MSG_PING, 2, &[]).unwrap();
    let shutdown = guest_control_proto::MSG_SHUTDOWN;
    frames.extend(guest_control_proto::encode(shutdown, 3, &[]).unwrap());
    host.write_all(&frames).await.unwrap();
    host.shutdown().await.unwrap();

    let first = read_vsock_message(&mut guest).await;
    assert_eq!((first.msg_type, first.seq), (MSG_PING, 2));
    assert!(first.payload.is_empty());
    let second = read_vsock_message(&mut guest).await;
    assert_eq!((second.msg_type, second.seq), (shutdown, 3));
    assert!(second.payload.is_empty());
}

#[tokio::test]
async fn rejects_lengths_outside_guest_control_frame_bounds() {
    for len in [MIN_BODY_SIZE - 1, MAX_MESSAGE_SIZE + 1] {
        let (mut host, mut guest) = tokio::io::duplex(64);
        let header = u32::try_from(len).unwrap().to_be_bytes();
        host.write_all(&header).await.unwrap();
        host.shutdown().await.unwrap();

        let error = read_vsock_message_with_timeouts(&mut guest, Default::default())
            .await
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    }
}

#[tokio::test]
async fn reports_eof_before_a_complete_guest_control_frame() {
    let ping = guest_control_proto::encode(MSG_PING, 1, &[]).unwrap();
    for end in [0, HEADER_SIZE - 1, ping.len() - 1] {
        let (mut host, mut guest) = tokio::io::duplex(64);
        host.write_all(&ping[..end]).await.unwrap();
        host.shutdown().await.unwrap();

        let error = read_vsock_message_with_timeouts(&mut guest, Default::default())
            .await
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::UnexpectedEof);
    }
}
