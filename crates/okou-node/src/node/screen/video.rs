//! Only exchange SDP inside the paired stream. No signaling service, TURN,
//! or separate ticket. Dropping that stream also tears down DTLS-SRTP.
mod hevc;
use super::{AVC, HEVC, invalid};
use std::{io, sync::Arc, time::Duration};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::time::{Instant, timeout};
use webrtc::{
    api::{
        APIBuilder, interceptor_registry::register_default_interceptors, media_engine::MediaEngine,
    },
    interceptor::registry::Registry,
    peer_connection::{RTCPeerConnection, sdp::session_description::RTCSessionDescription},
    rtcp::payload_feedbacks::{
        full_intra_request::FullIntraRequest, picture_loss_indication::PictureLossIndication,
    },
    rtp::{
        codecs::h264::H264Payloader,
        packet::Packet,
        packetizer::{Packetizer, Payloader, new_packetizer},
        sequence::new_random_sequencer,
    },
    rtp_transceiver::{rtp_codec::RTCRtpCodecCapability, rtp_sender::RTCRtpSender},
    track::track_local::track_local_static_rtp::TrackLocalStaticRTP,
};

struct Peer(Arc<RTCPeerConnection>);

impl Drop for Peer {
    fn drop(&mut self) {
        // The enclosing service can be cancelled at any await point, including
        // ICE gathering and local permission revocation.
        let peer = self.0.clone();
        tokio::spawn(async move {
            let _ = peer.close().await;
        });
    }
}

pub(super) struct Video {
    _peer: Peer,
    track: Arc<TrackLocalStaticRTP>,
    sender: Arc<RTCRtpSender>,
    last: Instant,
    packetizer: Box<dyn Packetizer + Send + Sync>,
}

async fn answer(offer: String, codec: u8) -> webrtc::error::Result<(Video, String)> {
    let mut media = MediaEngine::default();
    media.register_default_codecs()?;
    let registry = register_default_interceptors(Registry::new(), &mut media)?;
    let pc = APIBuilder::new()
        .with_media_engine(media)
        .with_interceptor_registry(registry)
        .build()
        .new_peer_connection(Default::default())
        .await?;
    let peer = Peer(Arc::new(pc));
    let pc = &peer.0;
    let track = Arc::new(TrackLocalStaticRTP::new(
        RTCRtpCodecCapability {
            mime_type: if codec == HEVC {
                "video/H265"
            } else {
                "video/H264"
            }
            .into(),
            clock_rate: 90000,
            sdp_fmtp_line: if codec == AVC {
                "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f".into()
            } else {
                String::new()
            },
            ..Default::default()
        },
        "desktop".into(),
        "screen".into(),
    ));
    let sender = pc.add_track(track.clone()).await?;
    pc.set_remote_description(RTCSessionDescription::offer(offer)?)
        .await?;
    let answer = pc.create_answer(None).await?;
    let mut gathered = pc.gathering_complete_promise().await;
    pc.set_local_description(answer).await?;
    gathered.recv().await;
    let sdp = pc
        .local_description()
        .await
        .ok_or(webrtc::Error::ErrNoRemoteDescription)?
        .sdp;
    Ok((
        Video {
            packetizer: video_packetizer(codec),
            _peer: peer,
            track,
            sender,
            last: Instant::now(),
        },
        sdp,
    ))
}

pub(super) async fn negotiate(
    stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
    codec: u8,
) -> io::Result<Option<Video>> {
    let len = stream.read_u32().await?;
    if len == 0 {
        return Ok(None);
    }
    if len > 64 * 1024 || !matches!(codec, AVC | HEVC) {
        return Err(invalid());
    }
    let mut offer = vec![0; len as usize];
    stream.read_exact(&mut offer).await?;
    let offer = String::from_utf8(offer).map_err(|_| invalid())?;
    let Ok(Ok((video, sdp))) = timeout(Duration::from_secs(3), answer(offer, codec)).await else {
        stream.write_u32(0).await?;
        return Ok(None);
    };
    stream.write_u32(sdp.len() as u32).await?;
    stream.write_all(sdp.as_bytes()).await?;
    match stream.read_u8().await? {
        1 => Ok(Some(video)),
        0 => Ok(None),
        _ => Err(invalid()),
    }
}

fn video_packetizer(codec: u8) -> Box<dyn Packetizer + Send + Sync> {
    let payloader: Box<dyn Payloader + Send + Sync> = if codec == HEVC {
        Box::new(hevc::Hevc)
    } else {
        Box::<H264Payloader>::default()
    };
    // The track supplies the negotiated payload type and SSRC at write time.
    Box::new(new_packetizer(
        1200,
        0,
        0,
        payloader,
        Box::new(new_random_sequencer()),
        90_000,
    ))
}

// packetize advances its clock *after* stamping the entire access unit.
// The gap we just measured belongs before this frame, including idle time.
fn packetize_frame(
    packetizer: &mut dyn Packetizer,
    data: Vec<u8>,
    elapsed: Duration,
) -> io::Result<Vec<Packet>> {
    let ticks = (elapsed.as_secs_f64() * 90_000.0).round() as u32;
    packetizer.skip_samples(ticks.max(1));
    packetizer
        .packetize(&data.into(), 0)
        .map_err(io::Error::other)
}

impl Video {
    pub(super) fn feedback(&self) -> Arc<RTCRtpSender> {
        self.sender.clone()
    }

    pub(super) async fn send(&mut self, data: Vec<u8>) -> io::Result<()> {
        let now = Instant::now();
        let elapsed = now.duration_since(self.last);
        self.last = now;
        let packets = packetize_frame(self.packetizer.as_mut(), data, elapsed)?;
        for packet in packets {
            self.track
                .write_rtp_with_extensions(&packet, &[])
                .await
                .map_err(io::Error::other)?;
        }
        Ok(())
    }
}

pub(super) async fn feedback(
    sender: Option<Arc<RTCRtpSender>>,
    refresh: tokio::sync::mpsc::Sender<super::Request>,
) -> io::Result<()> {
    let Some(sender) = sender else {
        return std::future::pending().await;
    };
    let mut buf = [0; 1500];
    loop {
        let (packets, _) = sender.read(&mut buf).await.map_err(io::Error::other)?;
        if packets.iter().any(|p| {
            p.as_any().is::<PictureLossIndication>() || p.as_any().is::<FullIntraRequest>()
        }) {
            let _ = refresh.try_send(super::Request::KeyFrame);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;

    #[test]
    fn rtp_timestamps_preserve_idle_time_on_the_first_frame_after_a_pause() {
        let mut packetizer = video_packetizer(AVC);
        let mut stamp = |ms| {
            let frame = vec![0, 0, 0, 1, 0x65, 1, 2, 3];
            packetize_frame(packetizer.as_mut(), frame, Duration::from_millis(ms)).unwrap()[0]
                .header
                .timestamp
        };
        let first = stamp(8);
        let resumed = stamp(500);
        assert_eq!(resumed.wrapping_sub(first), 45_000);
        assert_eq!(stamp(8).wrapping_sub(resumed), 720);
    }

    #[tokio::test]
    async fn browser_can_decline_the_track_after_receiving_a_matching_answer() {
        for (codec, name, fmtp) in [
            (
                AVC,
                "H264",
                "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
            ),
            (HEVC, "H265", "level-id=153;profile-id=1;tier-flag=0"),
        ] {
            let offer = format!(
                "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\n\
                a=group:BUNDLE 0\r\nm=video 9 UDP/TLS/RTP/SAVPF 100\r\n\
                c=IN IP4 0.0.0.0\r\na=mid:0\r\na=rtcp-mux\r\na=recvonly\r\n\
                a=ice-ufrag:test\r\na=ice-pwd:desktop-test-password-1234\r\n\
                a=fingerprint:sha-256 {}\r\na=setup:actpass\r\n\
                a=rtpmap:100 {name}/90000\r\na=fmtp:100 {fmtp}\r\n",
                ["00"; 32].join(":")
            );
            let (mut host, mut browser) = duplex(8192);
            let client = async {
                browser.write_u32(offer.len() as u32).await.unwrap();
                browser.write_all(offer.as_bytes()).await.unwrap();
                let mut bytes = vec![0; browser.read_u32().await.unwrap() as usize];
                browser.read_exact(&mut bytes).await.unwrap();
                let answer = String::from_utf8(bytes).unwrap();
                assert!(
                    answer.contains(&format!("a=rtpmap:100 {name}/90000")),
                    "{answer}"
                );
                assert!(answer.contains("a=sendonly"));
                browser.write_u8(0).await.unwrap();
            };
            let (result, ()) = tokio::join!(negotiate(&mut host, codec), client);
            assert!(result.unwrap().is_none());
        }
    }
}
