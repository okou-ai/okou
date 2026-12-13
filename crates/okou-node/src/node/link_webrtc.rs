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
    context::NodeContext,
    session::{self, LinkKind},
};

const CHANNEL: &str = "okou-node-v2";
const SETUP_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Deserialize)]
struct Message {
    data: String,
}

async fn read_offer(client: &Client, url: &str, token: &str) -> Option<String> {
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
    let offer = read_offer(&client, &format!("{base}-offer/messages?limit=1"), token).await?;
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

pub(super) async fn run(
    pipe_id: &str,
    token: &str,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) {
    let config = RTCConfiguration {
        ice_servers: vec![RTCIceServer {
            urls: vec!["stun:stun.cloudflare.com:3478".to_string()],
            ..Default::default()
        }],
        ..Default::default()
    };
    let Ok(pc) = peer(config).await else { return };
    let serve = async {
        let Ok(Some(mut channel)) =
            time::timeout(SETUP_TIMEOUT, connect(&pc, pipe_id, token)).await
        else {
            return;
        };
        let (io, mut bridge) = io::duplex(64 * 1024);
        // Keep SCTP messages at or below the interoperable 16 KiB size.
        tokio::select! {
            _ = io::copy_bidirectional_with_sizes(&mut channel, &mut bridge, 16384, 16384) => {}
            _ = session::run(io, ctx, LinkKind::WebRtc) => {}
        }
    };
    tokio::select! {
        () = cancel.cancelled() => {}
        () = serve => {}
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
            let dc = client.create_data_channel(CHANNEL, None).await?;
            let (tx, mut rx) = mpsc::channel(1);
            let local = dc.clone();
            dc.on_open(Box::new(move || {
                Box::pin(async move {
                    let _ = tx.send(local.detach().await).await;
                })
            }));
            let mut gathered = client.gathering_complete_promise().await;
            client
                .set_local_description(client.create_offer(None).await?)
                .await?;
            let _ = gathered.recv().await;
            let offer = client.local_description().await.ok_or("missing offer")?;
            let (tx, mut opened) = mpsc::channel(1);
            let sdp = answer(&host, offer.sdp, tx).await?;
            client
                .set_remote_description(RTCSessionDescription::answer(sdp)?)
                .await?;
            let mut inbound = opened.recv().await.ok_or("host failed to open")?;
            let mut outbound =
                PollDataChannel::new(rx.recv().await.ok_or("client failed to open")??);
            outbound.set_read_buf_capacity(16384);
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
}
