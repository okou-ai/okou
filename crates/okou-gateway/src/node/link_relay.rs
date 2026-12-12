//! Relay link with L2 reliability (seq/ACK/RESUME from seq 0, bounded replay,
//! heartbeat, reconnect). Session state lives in `session::run`; this link only
//! sequences, replays, and forwards frames.

use std::collections::VecDeque;
use std::sync::Arc;
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;

use crate::config::validate_wss_or_loopback;
use crate::node::context::NodeContext;
use crate::node::frame::{self, decode_u32, encode_u32};
use crate::node::session::{self, LinkIo};
use crate::pipe_host::{
    CONNECT_TIMEOUT, HEARTBEAT_INTERVAL, PEER_SILENCE_TIMEOUT, PIPE_PAIR_TIMEOUT,
    RELAY_SILENCE_TIMEOUT, dial_relay, is_terminal_close, reconnect_relay, seq_gt, seq_le, seq_lt,
};

pub const REPLAY_LIMIT_BYTES: usize = 4 * 1024 * 1024;
const ACK_THRESHOLD_BYTES: usize = 256 * 1024;
const LINK_CAPACITY: usize = 64;
/// Bounded wait for the relay's Close reply after the node closes the link.
const CLOSE_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(1);

#[derive(Debug, Deserialize)]
struct RelayControl {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    reason: Option<String>,
}

/// Replay buffer and cumulative counters for one direction pair.
#[derive(Default)]
pub(crate) struct Reliability {
    next_seq: u32,
    acknowledged: u32,
    received: u32,
    replay: VecDeque<(u32, Vec<u8>)>,
    replay_bytes: usize,
}

impl Reliability {
    pub(crate) fn has_room(&self) -> bool {
        self.replay_bytes < REPLAY_LIMIT_BYTES
    }

    /// Assigns the next sequence number to an outbound frame and keeps it for replay.
    pub(crate) fn sequence(&mut self, mut encoded: Vec<u8>) -> Vec<u8> {
        frame::set_seq(&mut encoded, self.next_seq);
        self.replay.push_back((self.next_seq, encoded.clone()));
        self.replay_bytes += encoded.len();
        self.next_seq = self.next_seq.wrapping_add(1);
        encoded
    }

    pub(crate) fn acknowledge(&mut self, count: u32) -> Result<(), &'static str> {
        if seq_gt(count, self.next_seq) {
            return Err("Peer acknowledged frames that were never sent");
        }
        if seq_le(count, self.acknowledged) {
            return Ok(());
        }
        self.acknowledged = count;
        while let Some((seq, _)) = self.replay.front() {
            if !seq_lt(*seq, count) {
                break;
            }
            if let Some((_, dropped)) = self.replay.pop_front() {
                self.replay_bytes -= dropped.len();
            }
        }
        Ok(())
    }

    /// Handles a peer RESUME and returns the frames to retransmit.
    pub(crate) fn resume(&mut self, count: u32) -> Result<Vec<Vec<u8>>, &'static str> {
        if seq_lt(count, self.acknowledged) {
            return Err("Peer lost data it had acknowledged");
        }
        self.acknowledge(count)?;
        Ok(self.replay.iter().map(|(_, bytes)| bytes.clone()).collect())
    }

    /// Accepts an inbound sequenced frame; returns false for duplicates/out-of-order.
    pub(crate) fn accept(&mut self, seq: u32) -> bool {
        if seq != self.received {
            return false;
        }
        self.received = self.received.wrapping_add(1);
        true
    }

    pub(crate) fn received(&self) -> u32 {
        self.received
    }
}

/// Dials the relay as `role=host` and serves one tunnel session over it.
pub async fn run_relay_tunnel(
    host_url: &str,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) -> String {
    let dial_url = match validate_wss_or_loopback(host_url) {
        Ok(url) => url.to_string(),
        Err(err) => return err,
    };
    let mut ws = tokio::select! {
        () = cancel.cancelled() => return ctx.cancel_reason().to_string(),
        res = dial_relay(&dial_url, CONNECT_TIMEOUT) => match res {
            Ok(ws) => ws,
            Err(err) => return err,
        },
    };
    let (to_link_tx, mut to_link_rx) = mpsc::channel::<Vec<u8>>(LINK_CAPACITY);
    let (from_link_tx, from_link_rx) = mpsc::unbounded_channel::<Vec<u8>>();
    let session_cancel = cancel.child_token();
    let mut session = tokio::spawn(session::run(
        LinkIo {
            tx: to_link_tx,
            rx: from_link_rx,
        },
        ctx.clone(),
        session_cancel.clone(),
        session::LinkKind::Relay,
    ));

    let mut l2 = Reliability::default();
    let mut unacked_bytes = 0usize;
    let mut live = false;
    let mut paired = false;
    let pair_deadline = Instant::now() + PIPE_PAIR_TIMEOUT;
    let mut last_relay_heard = Instant::now();
    let mut last_peer_heard = Instant::now();
    let mut down_since: Option<Instant> = None;
    let mut attempts = 0usize;
    let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
    heartbeat.tick().await;
    let _ = ws.send(Message::Text("ping".into())).await;

    let reason = loop {
        if !paired && Instant::now() >= pair_deadline {
            break "The other end of the pipe did not connect within 90 s".to_string();
        }
        let mut reconnect = false;
        tokio::select! {
            () = cancel.cancelled() => break ctx.cancel_reason().to_string(),
            finished = &mut session => {
                // Deliver the session's last frames, such as a handshake error,
                // before closing the link.
                while let Ok(encoded) = to_link_rx.try_recv() {
                    let sequenced = l2.sequence(encoded);
                    if live {
                        let _ = ws.send(Message::Binary(sequenced.into())).await;
                    }
                }
                break finished.unwrap_or_else(|_| "session failed".to_string());
            }
            _ = heartbeat.tick() => {
                if paired && last_peer_heard.elapsed() > PEER_SILENCE_TIMEOUT {
                    break "The other end of the pipe stopped responding".to_string();
                }
                if last_relay_heard.elapsed() > RELAY_SILENCE_TIMEOUT
                    || ws.send(Message::Text("ping".into())).await.is_err()
                {
                    reconnect = true;
                } else if live {
                    unacked_bytes = 0;
                    let ack = frame::encode(frame::ACK, 0, 0, &encode_u32(l2.received()));
                    let _ = ws.send(Message::Binary(ack.into())).await;
                }
            }
            Some(encoded) = to_link_rx.recv(), if l2.has_room() => {
                let sequenced = l2.sequence(encoded);
                if live {
                    let _ = ws.send(Message::Binary(sequenced.into())).await;
                }
            }
            incoming = ws.next() => match incoming {
                Some(Ok(Message::Text(text))) => {
                    last_relay_heard = Instant::now();
                    if down_since.take().is_some() {
                        attempts = 0;
                    }
                    if text.as_str() == "pong" {
                        continue;
                    }
                    if let Ok(ctrl) = serde_json::from_str::<RelayControl>(text.as_str()) {
                        match ctrl.kind.as_str() {
                            "paired" => {
                                live = false;
                                unacked_bytes = 0;
                                paired = true;
                                last_peer_heard = Instant::now();
                                let resume = frame::encode(frame::RESUME, 0, 0, &encode_u32(l2.received()));
                                let _ = ws.send(Message::Binary(resume.into())).await;
                            }
                            "closed" => break ctrl.reason.unwrap_or_else(|| "Pipe closed".to_string()),
                            _ => {}
                        }
                    }
                }
                Some(Ok(Message::Binary(bytes))) => {
                    last_relay_heard = Instant::now();
                    last_peer_heard = Instant::now();
                    if down_since.take().is_some() {
                        attempts = 0;
                    }
                    let Ok(decoded) = frame::decode(&bytes) else {
                        break "protocol_error".to_string();
                    };
                    match decoded.frame_type {
                        frame::ACK => {
                            if let Err(reason) = decode_u32(&decoded.payload)
                                .ok_or("Malformed ACK")
                                .and_then(|count| l2.acknowledge(count))
                            {
                                break reason.to_string();
                            }
                        }
                        frame::RESUME => {
                            let replay = match decode_u32(&decoded.payload)
                                .ok_or("Malformed RESUME")
                                .and_then(|count| l2.resume(count))
                            {
                                Ok(replay) => replay,
                                Err(reason) => break reason.to_string(),
                            };
                            for bytes in replay {
                                let _ = ws.send(Message::Binary(bytes.into())).await;
                            }
                            live = true;
                        }
                        _ => {
                            if !l2.accept(decoded.seq) {
                                continue;
                            }
                            unacked_bytes += bytes.len();
                            if unacked_bytes >= ACK_THRESHOLD_BYTES {
                                unacked_bytes = 0;
                                let ack = frame::encode(frame::ACK, 0, 0, &encode_u32(l2.received()));
                                let _ = ws.send(Message::Binary(ack.into())).await;
                            }
                            if from_link_tx.send(bytes.to_vec()).is_err() {
                                break "session closed".to_string();
                            }
                        }
                    }
                }
                Some(Ok(Message::Ping(payload))) => {
                    last_relay_heard = Instant::now();
                    let _ = ws.send(Message::Pong(payload)).await;
                }
                Some(Ok(Message::Pong(_))) => last_relay_heard = Instant::now(),
                Some(Ok(Message::Close(close))) => {
                    if let Some(close) = close
                        && is_terminal_close(close.code.into())
                    {
                        break if close.reason.is_empty() { "Pipe closed".to_string() } else { close.reason.to_string() };
                    }
                    reconnect = true;
                }
                Some(Ok(Message::Frame(_))) => {}
                Some(Err(_)) | None => reconnect = true,
            },
        }
        if reconnect {
            live = false;
            let _ = ws.close(None).await;
            match reconnect_relay(&dial_url, &mut down_since, &mut attempts, &cancel).await {
                Ok(next) => {
                    ws = next;
                    last_relay_heard = Instant::now();
                    let _ = ws.send(Message::Text("ping".into())).await;
                }
                Err(reason) => break reason,
            }
        }
    };
    session_cancel.cancel();
    session.abort();
    let _ = ws
        .send(Message::Text(
            serde_json::json!({ "type": "close", "reason": reason })
                .to_string()
                .into(),
        ))
        .await;
    let _ = ws.close(None).await;
    // Finish the close handshake. Dropping the socket with unread relay input
    // (such as a heartbeat pong) resets TCP and can discard the close reason.
    let _ = tokio::time::timeout(CLOSE_HANDSHAKE_TIMEOUT, async {
        while let Some(Ok(_)) = ws.next().await {}
    })
    .await;
    reason
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sequences_from_zero_and_trims_replay_on_cumulative_ack() {
        let mut l2 = Reliability::default();
        let first = l2.sequence(frame::encode(frame::DATA, 1, 0, b"a"));
        let second = l2.sequence(frame::encode(frame::DATA, 1, 0, b"b"));
        assert_eq!(frame::decode(&first).unwrap().seq, 0);
        assert_eq!(frame::decode(&second).unwrap().seq, 1);
        l2.acknowledge(1).unwrap();
        assert_eq!(l2.resume(1).unwrap(), vec![second]);
        assert!(l2.resume(0).is_err());
        assert!(l2.acknowledge(5).is_err());
    }

    #[test]
    fn accepts_only_the_next_inbound_sequence_number() {
        let mut l2 = Reliability::default();
        assert!(l2.accept(0));
        assert!(!l2.accept(0));
        assert!(!l2.accept(2));
        assert!(l2.accept(1));
        assert_eq!(l2.received(), 2);
    }
}
