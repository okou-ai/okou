//! A unique channel pair identifies one handshake. Concurrent POSTs and
//! attachment rewind can deliver duplicates and candidates ahead of the SDP.
use super::{Client, PollDataChannel, RTCPeerConnection, RTCSessionDescription, listen, mpsc};
use futures_util::{StreamExt, stream::FuturesUnordered};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use webrtc::ice_transport::ice_candidate::RTCIceCandidateInit;

const LIMIT: u64 = 128;

#[derive(serde::Deserialize)]
struct Signal {
    seq: u64,
    kind: String,
    value: String,
}

#[derive(Default)]
struct Inbox {
    next: u64,
    pending: BTreeMap<u64, Signal>,
}
impl Inbox {
    fn push(&mut self, data: Value) {
        let Ok(frame) = serde_json::from_value::<Signal>(data) else {
            return;
        };
        if frame.seq >= self.next && frame.seq < LIMIT && frame.value.len() <= 65536 {
            self.pending.entry(frame.seq).or_insert(frame);
        }
    }
    fn pop(&mut self) -> Option<Signal> {
        let frame = self.pending.remove(&self.next)?;
        self.next += 1;
        Some(frame)
    }
}

pub(super) async fn connect(
    pc: &RTCPeerConnection,
    token: &str,
    answer_channel: &str,
    inbox: mpsc::Receiver<Value>,
) -> Option<PollDataChannel> {
    let client = Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .ok()?;
    let url = format!("https://rest.ably.io/channels/{answer_channel}/messages");
    negotiate(pc, inbox, |frame| {
        let request = client
            .post(&url)
            .bearer_auth(token)
            .json(&json!({"name":"rtc","data":frame}));
        async move {
            request.send().await.ok()?.error_for_status().ok()?;
            Some(())
        }
    })
    .await
}

async fn negotiate<F: Future<Output = Option<()>>>(
    pc: &RTCPeerConnection,
    mut inbox: mpsc::Receiver<Value>,
    publish: impl Fn(Value) -> F,
) -> Option<PollDataChannel> {
    let (tx, mut ready) = mpsc::channel(1);
    listen(pc, tx);
    let (send, mut candidates) = mpsc::channel(128);
    pc.on_ice_candidate(Box::new(move |candidate| {
        let send = send.clone();
        Box::pin(async move {
            let value = match candidate {
                Some(candidate) => {
                    let Ok(init) = candidate.to_json() else {
                        return;
                    };
                    init.candidate
                }
                None => String::new(),
            };
            let _ = send.try_send(value);
        })
    }));
    let mut received = Inbox::default();
    let mut next = 1;
    let mut uploads = FuturesUnordered::new();
    // No task outlives setup. Dropping this future cancels every REST write.
    loop {
        tokio::select! {
            channel = ready.recv() => return channel,
            Some(result) = uploads.next(), if !uploads.is_empty() => result?,
            Some(candidate) = candidates.recv(), if next < LIMIT => {
                let kind = if candidate.is_empty() { "end-of-candidates" } else { "candidate" };
                uploads.push(publish(json!({"seq": next, "kind": kind, "value": candidate})));
                next += 1;
            }
            incoming = inbox.recv() => {
                received.push(incoming?);
                while let Some(frame) = received.pop() {
                    match (frame.seq, frame.kind.as_str()) {
                        (0, "offer") => {
                            let offer = RTCSessionDescription::offer(frame.value).ok()?;
                            pc.set_remote_description(offer).await.ok()?;
                            let answer = pc.create_answer(None).await.ok()?;
                            let sdp = answer.sdp.clone();
                            pc.set_local_description(answer).await.ok()?;
                            uploads.push(publish(json!({"seq": 0, "kind": "answer", "value": sdp})));
                        }
                        (0, _) => return None,
                        (_, "candidate" | "end-of-candidates") => {
                            let candidate = RTCIceCandidateInit {
                                candidate: frame.value,
                                sdp_mline_index: Some(0),
                                ..Default::default()
                            };
                            pc.add_ice_candidate(candidate).await.ok()?;
                        }
                        _ => return None,
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::{CHANNEL, RTCConfiguration, peer};
    use super::*;
    use tokio::time::{Duration, timeout};

    #[tokio::test]
    async fn trickled_candidates_can_precede_sdp_and_be_replayed()
    -> Result<(), Box<dyn std::error::Error>> {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let client = peer(RTCConfiguration::default()).await?;
        let host = peer(RTCConfiguration::default()).await?;
        let channel = client.create_data_channel(CHANNEL, None).await?;
        let (tx, rx) = mpsc::channel(128);
        let (send, mut signals) = mpsc::channel(128);
        let operation = async {
            let offer = client.create_offer(None).await?;
            let sdp = offer.sdp.clone();
            let mut gathered = client.gathering_complete_promise().await;
            client.set_local_description(offer).await?;
            let _ = gathered.recv().await;
            let description = client.local_description().await.ok_or("no local SDP")?;
            let candidate = description
                .sdp
                .lines()
                .find_map(|line| line.strip_prefix("a=candidate:"))
                .ok_or("no candidate")?;
            let frame =
                json!({"kind":"candidate","seq":1,"value":format!("candidate:{candidate}")});
            tx.send(frame.clone()).await?;
            tx.send(json!({"kind":"offer","seq":0,"value":sdp})).await?;
            tx.send(frame).await?;
            let respond = negotiate(&host, rx, |data| {
                let send = send.clone();
                async move { send.send(data).await.ok() }
            });
            let accept = async {
                let mut received = Inbox::default();
                loop {
                    received.push(signals.recv().await?);
                    while let Some(frame) = received.pop() {
                        match frame.kind.as_str() {
                            "answer" => client
                                .set_remote_description(
                                    RTCSessionDescription::answer(frame.value).ok()?,
                                )
                                .await
                                .ok()?,
                            "candidate" => client
                                .add_ice_candidate(RTCIceCandidateInit {
                                    candidate: frame.value,
                                    sdp_mline_index: Some(0),
                                    ..Default::default()
                                })
                                .await
                                .ok()?,
                            _ => {}
                        }
                    }
                }
            };
            tokio::select! {
                result = respond => { result.ok_or("no data channel")?; }
                result = accept => { let _: Option<()> = result; return Err("signal stream ended".into()) },
            }
            channel.close().await?;
            Ok::<_, Box<dyn std::error::Error>>(())
        };
        timeout(Duration::from_secs(8), operation).await??;
        client.close().await?;
        host.close().await?;
        Ok(())
    }
}
