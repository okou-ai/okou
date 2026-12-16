//! A single-use offer owns the exact sockets that produced its candidates.
use super::*;
use serde::Deserialize;
use webrtc::{
    data_channel::data_channel_init::RTCDataChannelInit,
    ice_transport::ice_candidate::RTCIceCandidateInit,
};

struct Peer(Arc<RTCPeerConnection>);
impl Drop for Peer {
    fn drop(&mut self) {
        let pc = self.0.clone();
        tokio::spawn(async move {
            let _ = pc.close().await;
        });
    }
}
pub(crate) struct Prepared {
    pc: Peer,
    opened: mpsc::Receiver<PollDataChannel>,
    pub(crate) slot: String,
    pub(crate) offer: String,
}
pub(crate) enum Signal {
    Start(Option<Prepared>, mpsc::Sender<String>),
    Frame(String),
}
#[derive(Deserialize)]
struct Frame {
    kind: String,
    value: String,
}

impl Prepared {
    pub(crate) async fn new() -> Option<Self> {
        Self::gather(remote_peer().await.ok()?).await
    }
    async fn gather(peer: RTCPeerConnection) -> Option<Self> {
        let pc = Peer(Arc::new(peer));
        let dc =
            pc.0.create_data_channel(
                CHANNEL,
                Some(RTCDataChannelInit {
                    negotiated: Some(0),
                    ..Default::default()
                }),
            )
            .await
            .ok()?;
        let (tx, opened) = mpsc::channel(1);
        let weak = Arc::downgrade(&dc);
        dc.on_open(Box::new(move || {
            Box::pin(async move {
                if let Some(dc) = weak.upgrade()
                    && let Ok(raw) = dc.detach().await
                {
                    let mut io = PollDataChannel::new(raw);
                    io.set_read_buf_capacity(SCTP_CHUNK_BYTES);
                    let _ = tx.try_send(io);
                }
            })
        }));
        let mut gathered = pc.0.gathering_complete_promise().await;
        pc.0.set_local_description(pc.0.create_offer(None).await.ok()?)
            .await
            .ok()?;
        let _ = time::timeout(Duration::from_millis(500), gathered.recv()).await;
        let offer = pc.0.local_description().await?.sdp;
        Some(Self {
            pc,
            opened,
            offer,
            slot: uuid::Uuid::new_v4().to_string(),
        })
    }
    async fn connect(
        mut self,
        mut inbox: mpsc::Receiver<Signal>,
    ) -> Option<(Self, PollDataChannel)> {
        let mut answered = false;
        loop {
            let text = tokio::select! {
                channel = self.opened.recv() => return Some((self, channel?)),
                msg = inbox.recv() => match msg? {
                    Signal::Frame(text) => text,
                    Signal::Start(..) => return None,
                },
            };
            let frame: Frame = serde_json::from_str(&text).ok()?;
            match frame.kind.as_str() {
                "answer" if !answered => {
                    self.pc
                        .0
                        .set_remote_description(RTCSessionDescription::answer(frame.value).ok()?)
                        .await
                        .ok()?;
                    answered = true;
                }
                "candidate" if answered => self
                    .pc
                    .0
                    .add_ice_candidate(RTCIceCandidateInit {
                        candidate: frame.value,
                        sdp_mline_index: Some(0),
                        ..Default::default()
                    })
                    .await
                    .ok()?,
                _ => return None,
            }
        }
    }
}

async fn negotiate(
    pipe_id: String,
    mut inbox: mpsc::Receiver<Signal>,
) -> Option<(Prepared, PollDataChannel)> {
    let Signal::Start(warm, out) = inbox.recv().await? else {
        return None;
    };
    let prepared = if let Some(ready) = warm {
        ready
    } else {
        let ready = Prepared::new().await?;
        out.send(serde_json::json!({"pipeId":pipe_id,"offer":ready.offer}).to_string())
            .await
            .ok()?;
        ready
    };
    prepared.connect(inbox).await
}
pub(crate) async fn serve(
    request: crate::pipe_host::PipeWakeRequest,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
    inbox: mpsc::Receiver<Signal>,
) {
    let kind = LinkKind::WebRtc {
        managed: request.direct_link,
    };
    let session = async {
        let Ok(Some((_peer, channel))) =
            time::timeout(Duration::from_secs(5), negotiate(request.pipe_id, inbox)).await
        else {
            return;
        };
        bridge(channel, |io| session::run(io, ctx, kind)).await;
    };
    let remaining = request.exp.saturating_sub(super::super::ticket::now_unix());
    tokio::select! {
        () = cancel.cancelled() => {},
        () = time::sleep(Duration::from_secs(remaining)), if request.managed => {},
        () = session => {},
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;

    #[tokio::test]
    async fn prepared_host_offer_accepts_browser_answer_over_negotiated_channel()
    -> Result<(), Box<dyn std::error::Error>> {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let prepared = Prepared::gather(peer(RTCConfiguration::default()).await?)
            .await
            .ok_or("host offer")?;
        let browser = peer(RTCConfiguration::default()).await?;
        let channel = browser
            .create_data_channel(
                CHANNEL,
                Some(RTCDataChannelInit {
                    negotiated: Some(0),
                    ..Default::default()
                }),
            )
            .await?;
        let (open, ready) = tokio::sync::oneshot::channel();
        channel.on_open(Box::new(move || {
            Box::pin(async move {
                let _ = open.send(());
            })
        }));
        browser
            .set_remote_description(RTCSessionDescription::offer(prepared.offer.clone())?)
            .await?;
        let mut gathered = browser.gathering_complete_promise().await;
        browser
            .set_local_description(browser.create_answer(None).await?)
            .await?;
        let _ = gathered.recv().await;
        let sdp = browser.local_description().await.ok_or("answer")?.sdp;
        let (tx, rx) = mpsc::channel(1);
        tx.send(Signal::Frame(
            serde_json::json!({"kind":"answer","value":sdp}).to_string(),
        ))
        .await?;
        let (_owner, mut receiver) = time::timeout(Duration::from_secs(6), prepared.connect(rx))
            .await?
            .ok_or("host channel")?;
        time::timeout(Duration::from_secs(2), ready).await??;
        let client = channel.detach().await?;
        client.write(&bytes::Bytes::from_static(b"hello")).await?;
        let mut buf = [0; 5];
        time::timeout(Duration::from_secs(2), receiver.read_exact(&mut buf)).await??;
        assert_eq!(&buf, b"hello");
        browser.close().await?;
        Ok(())
    }
}
