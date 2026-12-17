//! Coalescing `iroh-relay-v3` custom transport for Okou Tunnel v3.
//!
//! Upstream `iroh 1.7.0`'s built-in `RelayTransport` writes each `noq` transmit as
//! an individual WebSocket frame (`0x04 ClientToRelayDatagram`). On macOS (where
//! `noq-udp` reports `max_gso_segments() == 1`) and in `relay_only` mode, a 64 MiB
//! bulk transfer turns into ~50,000 tiny 1,452-byte WebSocket messages, hitting
//! Cloudflare Durable Objects' per-DO WebSocket message-rate ceiling at ~12 Mbps.
//!
//! This transport speaks 100% standard `iroh-relay-v3` (`iroh_relay::client::ClientBuilder`)
//! on the wire — fully interoperable with `pipe-worker`, standard `iroh-relay`, and
//! browser `iroh-wasm` — while coalescing full-MTU bulk QUIC packets into standard
//! `0x05 ClientToRelayDatagramBatch` frames (up to ~60 KiB, ~40 QUIC packets per WS
//! message) and flushing short interactive/ACK packets with zero added delay.

use std::collections::{HashMap, HashSet};
use std::io;
use std::num::{NonZeroU16, NonZeroUsize};
use std::str::FromStr;
use std::sync::{Arc, Mutex, RwLock};
use std::task::{Context, Poll};
use std::time::Duration;

use bytes::{Bytes, BytesMut};
use futures_util::{SinkExt, StreamExt};
use iroh::dns::DnsResolver;
use iroh::endpoint::transports::{
    AddrKind, CustomEndpoint, CustomSender, CustomTransport, FourTuple, PathSelection,
    PathSelectionContext, PathSelectionData, PathSelector, RecvInfo, Transmit,
};
use iroh::{EndpointId, RelayUrl, SecretKey};
use iroh_base::CustomAddr;
use iroh_relay::client::{ClientBuilder, ClientSink, ClientStream};
use iroh_relay::protos::relay::{ClientToRelayMsg, Datagrams, RelayToClientMsg, Status};
use n0_watcher::Watchable;
use tokio::sync::{mpsc, watch};
use tokio::time::MissedTickBehavior;
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use super::endpoint::validate_relay_url;

/// Custom transport identifier for Okou's coalescing `iroh-relay-v3` transport (`"okour1"`).
pub const OKOU_RELAY_TRANSPORT_ID: u64 = 0x6f6b_6f75_7231;

/// Maximum datagram payload bytes packed into a single `0x05 ClientToRelayDatagramBatch`
/// WebSocket frame. Leaves > 4 KiB headroom below `MAX_PACKET_SIZE` (65,536 B) for the
/// 36-byte relay batch frame header.
pub const MAX_BATCH_PAYLOAD_BYTES: usize = 61_440;

/// Maximum GSO segments reported to `noq` so `relay_only` endpoints coalesce directly while
/// keeping `40 * 1500 B = 60,000 B <= MAX_BATCH_PAYLOAD_BYTES`.
pub const MAX_TRANSMIT_SEGMENTS: usize = 40;

/// Minimum QUIC packet size eligible for timed coalescing (standard QUIC min MTU).
/// Smaller packets (ACKs, RPC frames, control messages, interactive keystrokes) flush
/// immediately with 0 ms added latency.
pub const COALESCE_MIN_PACKET_BYTES: usize = 1200;

/// Maximum time a partial bulk batch waits for additional full-MTU packets before flushing.
pub const COALESCE_MAX_WAIT: Duration = Duration::from_millis(2);

const SEND_CHANNEL_CAPACITY: usize = 4096;
const RECV_CHANNEL_CAPACITY: usize = 1024;
const PING_INTERVAL: Duration = Duration::from_secs(15);
const PING_TIMEOUT: Duration = Duration::from_secs(10);
const SEND_TIMEOUT: Duration = Duration::from_secs(15);
const INITIAL_RECONNECT_BACKOFF: Duration = Duration::from_millis(200);
const MAX_RECONNECT_BACKOFF: Duration = Duration::from_secs(5);

const IPV6_RTT_ADVANTAGE: Duration = Duration::from_millis(3);
const RTT_SWITCHING_MIN: Duration = Duration::from_millis(5);

/// Encodes `(relay_url, endpoint_id)` into a [`CustomAddr`] for internal transport dispatch.
///
/// Format: `[32-byte remote EndpointId][UTF-8 RelayUrl]`. Never transmitted on the wire;
/// on the wire this transport speaks standard `iroh-relay-v3`.
pub fn encode_relay_custom_addr(relay_url: &RelayUrl, endpoint_id: EndpointId) -> CustomAddr {
    let url_bytes = relay_url.as_str().as_bytes();
    let mut data = Vec::with_capacity(32 + url_bytes.len());
    data.extend_from_slice(endpoint_id.as_bytes());
    data.extend_from_slice(url_bytes);
    CustomAddr::from_parts(OKOU_RELAY_TRANSPORT_ID, &data)
}

/// Decodes a [`CustomAddr`] created by [`encode_relay_custom_addr`].
pub fn decode_relay_custom_addr(addr: &CustomAddr) -> Option<(RelayUrl, EndpointId)> {
    if addr.id() != OKOU_RELAY_TRANSPORT_ID {
        return None;
    }
    let (id_bytes, url_bytes) = addr.data().split_at_checked(32)?;
    let id_arr: [u8; 32] = id_bytes.try_into().ok()?;
    let endpoint_id = EndpointId::from_bytes(&id_arr).ok()?;
    let url_str = std::str::from_utf8(url_bytes).ok()?;
    let relay_url = RelayUrl::from_str(url_str).ok()?;
    Some((relay_url, endpoint_id))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum TransportTier {
    Primary,
    Backup,
}

/// Path selector matching `iroh`'s `BiasedRttPathSelector` while classifying Okou's
/// custom batched relay transport as a `Backup` tier so direct LAN IPv4/IPv6 paths
/// always win over relayed paths regardless of RTT.
#[derive(Debug, Default, Clone)]
pub struct OkouPathSelector;

impl OkouPathSelector {
    fn sort_key(addr: &FourTuple, rtt: Duration) -> (TransportTier, i128) {
        let (tier, bias) = match addr.addr_kind() {
            AddrKind::IpV6 => (
                TransportTier::Primary,
                -(IPV6_RTT_ADVANTAGE.as_nanos() as i128),
            ),
            AddrKind::IpV4 => (TransportTier::Primary, 0),
            AddrKind::Relay => (TransportTier::Backup, 0),
            AddrKind::Custom(id) if id == OKOU_RELAY_TRANSPORT_ID => (TransportTier::Backup, 0),
            AddrKind::Custom(_) => (TransportTier::Primary, 0),
        };
        let biased_rtt = (rtt.as_nanos() as i128).saturating_add(bias);
        (tier, biased_rtt)
    }
}

impl PathSelector for OkouPathSelector {
    fn select(&self, ctx: &PathSelectionContext<'_>) -> PathSelection {
        let current = ctx.current();
        let mut best: Option<(PathSelectionData<'_>, (TransportTier, i128))> = None;
        let mut current_key: Option<(TransportTier, i128)> = None;

        for psd in ctx.paths() {
            let network_path = psd.network_path();
            let Some(stats) = psd.stats() else {
                continue;
            };
            let key = Self::sort_key(network_path, stats.rtt);

            if Some(network_path) == current && current_key.is_none_or(|c| key < c) {
                current_key = Some(key);
            }
            if best.as_ref().is_none_or(|(_, b)| key < *b) {
                best = Some((psd, key));
            }
        }

        let mut selection = PathSelection::none();
        let Some((best_psd, (best_tier, best_biased))) = best else {
            return selection;
        };
        let Some((current_tier, current_biased)) = current_key else {
            selection.set(&best_psd);
            return selection;
        };

        if current_tier != best_tier
            || best_biased + RTT_SWITCHING_MIN.as_nanos() as i128 <= current_biased
        {
            selection.set(&best_psd);
        }
        selection
    }
}

#[derive(Debug)]
struct PerRelaySendItem {
    dst_endpoint_id: EndpointId,
    datagrams: Datagrams,
}

#[derive(Debug)]
struct RelayRecvDatagram {
    url: RelayUrl,
    src: EndpointId,
    datagrams: Datagrams,
}

/// Shared runtime controller for a bound [`BatchedRelayTransport`].
pub struct BatchedRelayController {
    secret_key: SecretKey,
    my_endpoint_id: EndpointId,
    tls_config: rustls::ClientConfig,
    dns_resolver: DnsResolver,
    relays: RwLock<HashMap<RelayUrl, mpsc::Sender<PerRelaySendItem>>>,
    connected_relays: Mutex<HashSet<RelayUrl>>,
    local_addrs: Watchable<Vec<CustomAddr>>,
    recv_tx: mpsc::Sender<RelayRecvDatagram>,
    online_tx: watch::Sender<bool>,
    online_rx: watch::Receiver<bool>,
    cancel: CancellationToken,
}

impl std::fmt::Debug for BatchedRelayController {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("BatchedRelayController")
            .field("endpoint_id", &self.my_endpoint_id)
            .finish()
    }
}

impl BatchedRelayController {
    /// Ensures a background `iroh-relay-v3` connection actor exists for `url`.
    ///
    /// Re-validates `url` against Okou's relay invariants (no public n0 relays,
    /// HTTPS-only in production).
    pub fn ensure_relay(self: &Arc<Self>, url: RelayUrl) -> Result<(), String> {
        let _ = self.ensure_relay_sender(url)?;
        Ok(())
    }

    fn ensure_relay_sender(
        self: &Arc<Self>,
        url: RelayUrl,
    ) -> Result<mpsc::Sender<PerRelaySendItem>, String> {
        if let Ok(guard) = self.relays.read()
            && let Some(existing) = guard.get(&url)
        {
            return Ok(existing.clone());
        }

        // Defense-in-depth: never dial a relay URL that violates transport invariants.
        let _ = validate_relay_url(url.as_str())?;

        let mut guard = self
            .relays
            .write()
            .map_err(|_| "BatchedRelayController relay lock poisoned".to_string())?;
        if let Some(existing) = guard.get(&url) {
            return Ok(existing.clone());
        }
        if self.cancel.is_cancelled() {
            return Err("BatchedRelayController is shut down".to_string());
        }

        let (tx, rx) = mpsc::channel(SEND_CHANNEL_CAPACITY);
        guard.insert(url.clone(), tx.clone());
        drop(guard);

        let controller = Arc::clone(self);
        tokio::spawn(async move {
            run_relay_connection_loop(controller, url, rx).await;
        });

        Ok(tx)
    }

    /// Waits until at least one configured relay has an active authenticated WebSocket
    /// session, or until `timeout` elapses.
    pub async fn wait_online(&self, timeout: Duration) -> bool {
        let mut rx = self.online_rx.clone();
        if *rx.borrow_and_update() {
            return true;
        }
        tokio::time::timeout(timeout, async move {
            loop {
                if rx.changed().await.is_err() {
                    return false;
                }
                if *rx.borrow_and_update() {
                    return true;
                }
            }
        })
        .await
        .unwrap_or(false)
    }

    /// Signals all per-relay connection actors to exit cleanly.
    pub fn shutdown(&self) {
        self.cancel.cancel();
        let _ = self.online_tx.send_replace(false);
    }

    fn set_relay_connected(&self, url: &RelayUrl, connected: bool) {
        let Ok(mut set) = self.connected_relays.lock() else {
            return;
        };
        let changed = if connected {
            set.insert(url.clone())
        } else {
            set.remove(url)
        };
        if !changed {
            return;
        }
        let is_online = !set.is_empty();
        let mut addrs: Vec<CustomAddr> = set
            .iter()
            .map(|u| encode_relay_custom_addr(u, self.my_endpoint_id))
            .collect();
        addrs.sort();
        drop(set);

        let _ = self.online_tx.send_replace(is_online);
        let _ = self.local_addrs.set(addrs);
    }
}

struct BindState {
    recv_rx: mpsc::Receiver<RelayRecvDatagram>,
    initial_relays: Vec<RelayUrl>,
}

/// [`CustomTransport`] factory installing Okou's coalescing `iroh-relay-v3` transport.
pub struct BatchedRelayTransport {
    controller: Arc<BatchedRelayController>,
    bind_state: Mutex<Option<BindState>>,
}

impl std::fmt::Debug for BatchedRelayTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("BatchedRelayTransport")
            .field("endpoint_id", &self.controller.my_endpoint_id)
            .finish()
    }
}

impl BatchedRelayTransport {
    /// Creates a new transport factory and its runtime controller handle.
    pub fn new(
        secret_key: SecretKey,
        tls_config: rustls::ClientConfig,
        initial_relays: Vec<RelayUrl>,
    ) -> (Arc<Self>, Arc<BatchedRelayController>) {
        let my_endpoint_id = secret_key.public();
        let (recv_tx, recv_rx) = mpsc::channel(RECV_CHANNEL_CAPACITY);
        let (online_tx, online_rx) = watch::channel(false);
        let controller = Arc::new(BatchedRelayController {
            secret_key,
            my_endpoint_id,
            tls_config,
            dns_resolver: DnsResolver::new(),
            relays: RwLock::new(HashMap::new()),
            connected_relays: Mutex::new(HashSet::new()),
            local_addrs: Watchable::new(Vec::new()),
            recv_tx,
            online_tx,
            online_rx,
            cancel: CancellationToken::new(),
        });
        let transport = Arc::new(Self {
            controller: Arc::clone(&controller),
            bind_state: Mutex::new(Some(BindState {
                recv_rx,
                initial_relays,
            })),
        });
        (transport, controller)
    }
}

impl CustomTransport for BatchedRelayTransport {
    fn bind(&self) -> io::Result<Box<dyn CustomEndpoint>> {
        let mut guard = self
            .bind_state
            .lock()
            .map_err(|_| io::Error::other("batched relay bind state poisoned"))?;
        let state = guard
            .take()
            .ok_or_else(|| io::Error::other("BatchedRelayTransport::bind called more than once"))?;
        drop(guard);

        for url in state.initial_relays {
            if let Err(err) = self.controller.ensure_relay(url.clone()) {
                warn!(relay = %url, error = %err, "Failed to start initial batched relay actor");
            }
        }

        Ok(Box::new(BatchedRelayEndpoint {
            controller: Arc::clone(&self.controller),
            recv_rx: state.recv_rx,
            pending_item: None,
        }))
    }
}

struct BatchedRelayEndpoint {
    controller: Arc<BatchedRelayController>,
    recv_rx: mpsc::Receiver<RelayRecvDatagram>,
    pending_item: Option<RelayRecvDatagram>,
}

impl std::fmt::Debug for BatchedRelayEndpoint {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("BatchedRelayEndpoint")
            .field("endpoint_id", &self.controller.my_endpoint_id)
            .finish()
    }
}

impl Drop for BatchedRelayEndpoint {
    fn drop(&mut self) {
        self.controller.shutdown();
    }
}

impl BatchedRelayEndpoint {
    fn poll_recv_queue<'a>(
        &'a mut self,
        cx: &mut Context<'_>,
    ) -> Poll<Option<&'a mut RelayRecvDatagram>> {
        if self.pending_item.is_some() {
            return Poll::Ready(self.pending_item.as_mut());
        }
        let item = match self.recv_rx.poll_recv(cx) {
            Poll::Ready(Some(item)) => item,
            Poll::Ready(None) => return Poll::Ready(None),
            Poll::Pending => return Poll::Pending,
        };
        Poll::Ready(Some(self.pending_item.insert(item)))
    }
}

impl CustomEndpoint for BatchedRelayEndpoint {
    fn watch_local_addrs(&self) -> n0_watcher::Direct<Vec<CustomAddr>> {
        self.controller.local_addrs.watch()
    }

    fn create_sender(&self) -> Arc<dyn CustomSender> {
        Arc::new(BatchedRelaySender {
            controller: Arc::clone(&self.controller),
        })
    }

    fn max_transmit_segments(&self) -> NonZeroUsize {
        NonZeroUsize::new(MAX_TRANSMIT_SEGMENTS).unwrap_or(NonZeroUsize::MIN)
    }

    fn poll_recv(
        &mut self,
        cx: &mut Context<'_>,
        bufs: &mut [io::IoSliceMut<'_>],
        metas: &mut [noq_udp::RecvMeta],
        recv_infos: &mut [RecvInfo],
    ) -> Poll<io::Result<usize>> {
        let slots = bufs.len().min(metas.len()).min(recv_infos.len());
        let mut num_msgs = 0usize;

        for _ in 0..slots {
            let dm = match self.poll_recv_queue(cx) {
                Poll::Ready(Some(recv)) => recv,
                Poll::Ready(None) => {
                    return Poll::Ready(Err(io::Error::new(
                        io::ErrorKind::NotConnected,
                        "batched relay recv channel closed",
                    )));
                }
                Poll::Pending => {
                    if num_msgs == 0 {
                        return Poll::Pending;
                    }
                    break;
                }
            };

            if dm.datagrams.contents.is_empty() {
                self.pending_item = None;
                continue;
            }

            let Some(buf_out) = bufs.get_mut(num_msgs) else {
                break;
            };
            let buf_cap = buf_out.len();
            let num_segments = dm
                .datagrams
                .segment_size
                .map_or(1, |ss| buf_cap / usize::from(u16::from(ss)));
            let datagrams = dm.datagrams.take_segments(num_segments);
            let empty_now = datagrams.contents.is_empty();
            let empty_after = dm.datagrams.contents.is_empty();
            let src = dm.src;
            let url = dm.url.clone();

            if empty_after || empty_now {
                self.pending_item = None;
            }
            if empty_now {
                warn!(
                    noq_buf_len = buf_cap,
                    segment_size = ?datagrams.segment_size,
                    "Dropping received relay datagram: segment_size exceeds buffer"
                );
                continue;
            }
            if buf_cap < datagrams.contents.len() {
                warn!(
                    noq_buf_len = buf_cap,
                    datagram_len = datagrams.contents.len(),
                    segment_size = ?datagrams.segment_size,
                    "Dropping received relay datagram: noq buffer too small"
                );
                continue;
            }

            let Some(dst_slice) = buf_out.get_mut(..datagrams.contents.len()) else {
                continue;
            };
            dst_slice.copy_from_slice(&datagrams.contents);

            if let Some(meta_out) = metas.get_mut(num_msgs) {
                meta_out.len = datagrams.contents.len();
                meta_out.stride = datagrams
                    .segment_size
                    .map_or(datagrams.contents.len(), |s| usize::from(u16::from(s)));
                meta_out.ecn = None;
                meta_out.dst_ip = None;
            }
            if let Some(info_out) = recv_infos.get_mut(num_msgs) {
                *info_out = RecvInfo::new(
                    encode_relay_custom_addr(&url, src),
                    Some(encode_relay_custom_addr(
                        &url,
                        self.controller.my_endpoint_id,
                    )),
                );
            }
            num_msgs += 1;
        }

        if num_msgs > 0 {
            Poll::Ready(Ok(num_msgs))
        } else {
            if slots > 0 {
                cx.waker().wake_by_ref();
            }
            Poll::Pending
        }
    }
}

struct BatchedRelaySender {
    controller: Arc<BatchedRelayController>,
}

impl std::fmt::Debug for BatchedRelaySender {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("BatchedRelaySender")
            .field("endpoint_id", &self.controller.my_endpoint_id)
            .finish()
    }
}

impl CustomSender for BatchedRelaySender {
    fn is_valid_send_addr(&self, addr: &CustomAddr) -> bool {
        decode_relay_custom_addr(addr).is_some()
    }

    fn poll_send(
        &self,
        _cx: &mut Context<'_>,
        dst: &CustomAddr,
        _src: Option<&CustomAddr>,
        transmit: &Transmit<'_>,
    ) -> Poll<io::Result<()>> {
        let Some((relay_url, dst_endpoint_id)) = decode_relay_custom_addr(dst) else {
            return Poll::Ready(Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid Okou batched relay custom address",
            )));
        };

        let tx = match self.controller.ensure_relay_sender(relay_url) {
            Ok(tx) => tx,
            Err(err) => {
                return Poll::Ready(Err(io::Error::new(io::ErrorKind::NotConnected, err)));
            }
        };

        let item = PerRelaySendItem {
            dst_endpoint_id,
            datagrams: datagrams_from_transmit(transmit),
        };
        match tx.try_send(item) {
            Ok(()) => Poll::Ready(Ok(())),
            Err(mpsc::error::TrySendError::Full(_)) => Poll::Pending,
            Err(mpsc::error::TrySendError::Closed(_)) => Poll::Ready(Err(io::Error::new(
                io::ErrorKind::ConnectionReset,
                "batched relay channel closed",
            ))),
        }
    }
}

fn datagrams_from_transmit(transmit: &Transmit<'_>) -> Datagrams {
    // `iroh::endpoint::transports::Transmit` keeps `ecn` crate-private; over a
    // TCP/WebSocket relay ECN is not signaled by intermediate routers anyway.
    Datagrams {
        ecn: None,
        segment_size: transmit
            .segment_size
            .and_then(|ss| u16::try_from(ss).ok())
            .and_then(NonZeroU16::new),
        contents: Bytes::copy_from_slice(transmit.contents),
    }
}

/// Coalesces consecutive QUIC datagrams bound for the same peer and ECN codepoint
/// into standard `iroh-relay` `0x05 ClientToRelayDatagramBatch` frames up to
/// [`MAX_BATCH_PAYLOAD_BYTES`].
#[derive(Debug, Default)]
pub(crate) struct BatchAccumulator {
    dst: Option<EndpointId>,
    ecn: Option<noq_proto::EcnCodepoint>,
    segment_size: Option<NonZeroU16>,
    buf: BytesMut,
}

impl BatchAccumulator {
    pub(crate) fn new() -> Self {
        Self {
            dst: None,
            ecn: None,
            segment_size: None,
            buf: BytesMut::with_capacity(MAX_BATCH_PAYLOAD_BYTES),
        }
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.buf.is_empty()
    }

    pub(crate) fn push(
        &mut self,
        dst: EndpointId,
        mut datagrams: Datagrams,
        out: &mut Vec<ClientToRelayMsg>,
    ) {
        if datagrams.contents.is_empty() {
            return;
        }
        if let Some(in_seg) = datagrams.segment_size {
            let seg_len = usize::from(u16::from(in_seg));
            let max_segs = (MAX_BATCH_PAYLOAD_BYTES / seg_len).max(1);
            while !datagrams.contents.is_empty() {
                let chunk = if datagrams.contents.len() > MAX_BATCH_PAYLOAD_BYTES {
                    datagrams.take_segments(max_segs)
                } else {
                    std::mem::replace(&mut datagrams, Datagrams::from(&[][..]))
                };
                if chunk.contents.is_empty() {
                    break;
                }
                self.push_bounded_chunk(dst, chunk, out);
            }
            return;
        }
        self.push_single_packet(dst, datagrams, out);
    }

    fn push_bounded_chunk(
        &mut self,
        dst: EndpointId,
        chunk: Datagrams,
        out: &mut Vec<ClientToRelayMsg>,
    ) {
        let Some(in_seg) = chunk.segment_size else {
            self.push_single_packet(dst, chunk, out);
            return;
        };
        let seg_len = usize::from(u16::from(in_seg));
        let len = chunk.contents.len();
        let has_short_tail = !len.is_multiple_of(seg_len);

        let can_append = self.dst == Some(dst)
            && self.ecn == chunk.ecn
            && self.segment_size == Some(in_seg)
            && self.buf.len() + len <= MAX_BATCH_PAYLOAD_BYTES;

        if !self.is_empty() && !can_append {
            self.flush_into(out);
        }

        if self.is_empty() {
            if len <= seg_len && len < COALESCE_MIN_PACKET_BYTES {
                out.push(ClientToRelayMsg::Datagrams {
                    dst_endpoint_id: dst,
                    datagrams: Datagrams {
                        ecn: chunk.ecn,
                        segment_size: None,
                        contents: chunk.contents,
                    },
                });
                return;
            }
            self.dst = Some(dst);
            self.ecn = chunk.ecn;
            self.segment_size = Some(in_seg);
        }

        self.buf.extend_from_slice(&chunk.contents);
        if has_short_tail || self.buf.len() + seg_len > MAX_BATCH_PAYLOAD_BYTES {
            self.flush_into(out);
        }
    }

    fn push_single_packet(
        &mut self,
        dst: EndpointId,
        datagrams: Datagrams,
        out: &mut Vec<ClientToRelayMsg>,
    ) {
        let len = datagrams.contents.len();
        if !self.is_empty() {
            if self.dst == Some(dst)
                && self.ecn == datagrams.ecn
                && let Some(seg) = self.segment_size
            {
                let seg_len = usize::from(u16::from(seg));
                if len == seg_len && self.buf.len() + len <= MAX_BATCH_PAYLOAD_BYTES {
                    self.buf.extend_from_slice(&datagrams.contents);
                    if self.buf.len() + seg_len > MAX_BATCH_PAYLOAD_BYTES {
                        self.flush_into(out);
                    }
                    return;
                }
                if len < seg_len && self.buf.len() + len <= MAX_BATCH_PAYLOAD_BYTES {
                    // Valid shorter final segment in a GSO/relay batch: piggyback and flush immediately.
                    self.buf.extend_from_slice(&datagrams.contents);
                    self.flush_into(out);
                    return;
                }
            }
            self.flush_into(out);
        }

        // Short packets (ACKs, RPCs, keystrokes) and oversized packets flush immediately.
        let seg = u16::try_from(len).ok().and_then(NonZeroU16::new);
        if len < COALESCE_MIN_PACKET_BYTES || seg.is_none() || len * 2 > MAX_BATCH_PAYLOAD_BYTES {
            out.push(ClientToRelayMsg::Datagrams {
                dst_endpoint_id: dst,
                datagrams: Datagrams {
                    ecn: datagrams.ecn,
                    segment_size: None,
                    contents: datagrams.contents,
                },
            });
            return;
        }

        self.dst = Some(dst);
        self.ecn = datagrams.ecn;
        self.segment_size = seg;
        self.buf.extend_from_slice(&datagrams.contents);
    }

    fn flush_into(&mut self, out: &mut Vec<ClientToRelayMsg>) {
        if let Some(msg) = self.take() {
            out.push(msg);
        }
    }

    pub(crate) fn take(&mut self) -> Option<ClientToRelayMsg> {
        let dst = self.dst.take()?;
        let ecn = self.ecn.take();
        let seg = self.segment_size.take();
        let contents = self.buf.split().freeze();
        if contents.is_empty() {
            return None;
        }
        // Only emit `0x05` batch framing when more than one segment is present.
        let segment_size = seg.filter(|s| contents.len() > usize::from(u16::from(*s)));
        Some(ClientToRelayMsg::Datagrams {
            dst_endpoint_id: dst,
            datagrams: Datagrams {
                ecn,
                segment_size,
                contents,
            },
        })
    }
}

async fn run_relay_connection_loop(
    controller: Arc<BatchedRelayController>,
    url: RelayUrl,
    mut send_rx: mpsc::Receiver<PerRelaySendItem>,
) {
    let mut backoff = INITIAL_RECONNECT_BACKOFF;
    loop {
        if controller.cancel.is_cancelled() {
            break;
        }

        let builder = ClientBuilder::new(
            url.clone(),
            controller.secret_key.clone(),
            controller.dns_resolver.clone(),
        )
        .tls_client_config(controller.tls_config.clone());

        let connect_res = tokio::select! {
            biased;
            _ = controller.cancel.cancelled() => break,
            res = builder.connect() => res,
        };

        let client = match connect_res {
            Ok(client) => {
                backoff = INITIAL_RECONNECT_BACKOFF;
                controller.set_relay_connected(&url, true);
                info!(relay = %url, "Batched iroh relay connected");
                client
            }
            Err(err) => {
                warn!(relay = %url, error = %err, "Failed connecting batched iroh relay");
                tokio::select! {
                    biased;
                    _ = controller.cancel.cancelled() => break,
                    _ = tokio::time::sleep(backoff) => {}
                }
                backoff = (backoff * 2).min(MAX_RECONNECT_BACKOFF);
                continue;
            }
        };

        let run_res = run_connected_relay(&controller, &url, client, &mut send_rx).await;
        controller.set_relay_connected(&url, false);

        match run_res {
            Ok(()) => break,
            Err(reason) => {
                warn!(relay = %url, reason = %reason, "Batched iroh relay disconnected; reconnecting");
                tokio::select! {
                    biased;
                    _ = controller.cancel.cancelled() => break,
                    _ = tokio::time::sleep(backoff) => {}
                }
                backoff = (backoff * 2).min(MAX_RECONNECT_BACKOFF);
            }
        }
    }
    controller.set_relay_connected(&url, false);
}

struct InboundRelayState {
    pong_pending: Option<[u8; 8]>,
    pending_ping: Option<([u8; 8], tokio::time::Instant)>,
    rate_limited: bool,
}

fn handle_inbound_msg(
    msg: RelayToClientMsg,
    url: &RelayUrl,
    recv_tx: &mpsc::Sender<RelayRecvDatagram>,
    inbound: &mut InboundRelayState,
) {
    match msg {
        RelayToClientMsg::Datagrams {
            remote_endpoint_id,
            datagrams,
        } => {
            if let Err(err) = recv_tx.try_send(RelayRecvDatagram {
                url: url.clone(),
                src: remote_endpoint_id,
                datagrams,
            }) {
                warn!(relay = %url, error = %err, "Dropping inbound relay datagram (queue full)");
            }
        }
        RelayToClientMsg::Ping(data) => {
            inbound.pong_pending = Some(data);
        }
        RelayToClientMsg::Pong(data) => {
            if inbound
                .pending_ping
                .is_some_and(|(expected, _)| expected == data)
            {
                inbound.pending_ping = None;
            }
        }
        RelayToClientMsg::EndpointGone(_) | RelayToClientMsg::Restarting { .. } => {}
        RelayToClientMsg::Status(status) => match status {
            Status::Healthy => info!(relay = %url, "Relay server reports: {status}"),
            Status::RateLimited => {
                if !inbound.rate_limited {
                    inbound.rate_limited = true;
                    warn!(relay = %url, "{status}");
                }
            }
            other => warn!(relay = %url, "Relay server reports problem: {other}"),
        },
        RelayToClientMsg::Health { problem } => {
            warn!(relay = %url, "Relay server reports problem: {problem}");
        }
        _ => {}
    }
}

async fn send_while_reading(
    sink: &mut ClientSink,
    stream: &mut ClientStream,
    msg: ClientToRelayMsg,
    url: &RelayUrl,
    recv_tx: &mpsc::Sender<RelayRecvDatagram>,
    inbound: &mut InboundRelayState,
    cancel: &CancellationToken,
) -> Result<bool, String> {
    let send_fut = sink.send(msg);
    tokio::pin!(send_fut);
    let timeout = tokio::time::sleep(SEND_TIMEOUT);
    tokio::pin!(timeout);

    loop {
        tokio::select! {
            biased;
            _ = cancel.cancelled() => return Ok(false),
            _ = &mut timeout => return Err("relay send timeout".to_string()),
            res = &mut send_fut => {
                return res
                    .map(|()| true)
                    .map_err(|err| format!("relay sink write failed: {err}"));
            }
            maybe_in = stream.next() => {
                match maybe_in {
                    Some(Ok(in_msg)) => handle_inbound_msg(in_msg, url, recv_tx, inbound),
                    Some(Err(err)) => return Err(format!("relay stream read failed: {err}")),
                    None => return Err("relay server closed connection".to_string()),
                }
            }
        }
    }
}

async fn run_connected_relay(
    controller: &BatchedRelayController,
    url: &RelayUrl,
    client: iroh_relay::client::Client,
    send_rx: &mut mpsc::Receiver<PerRelaySendItem>,
) -> Result<(), String> {
    let (mut stream, mut sink) = client.split();
    let mut acc = BatchAccumulator::new();
    let mut ready_to_send: Vec<ClientToRelayMsg> = Vec::with_capacity(8);
    let mut flush_deadline: Option<tokio::time::Instant> = None;
    let mut inbound = InboundRelayState {
        pong_pending: None,
        pending_ping: None,
        rate_limited: false,
    };
    let mut ping_seq: u64 = 1;
    let mut ping_interval =
        tokio::time::interval_at(tokio::time::Instant::now() + PING_INTERVAL, PING_INTERVAL);
    ping_interval.set_missed_tick_behavior(MissedTickBehavior::Delay);

    loop {
        if let Some(pong) = inbound.pong_pending.take()
            && !send_while_reading(
                &mut sink,
                &mut stream,
                ClientToRelayMsg::Pong(pong),
                url,
                &controller.recv_tx,
                &mut inbound,
                &controller.cancel,
            )
            .await?
        {
            return Ok(());
        }

        let has_buffered = !acc.is_empty();
        let deadline_sleep = async {
            match flush_deadline {
                Some(deadline) => tokio::time::sleep_until(deadline).await,
                None => std::future::pending::<()>().await,
            }
        };

        tokio::select! {
            biased;
            _ = controller.cancel.cancelled() => {
                let _ = tokio::time::timeout(Duration::from_secs(1), sink.close()).await;
                return Ok(());
            }
            maybe_in = stream.next() => {
                match maybe_in {
                    Some(Ok(in_msg)) => {
                        handle_inbound_msg(in_msg, url, &controller.recv_tx, &mut inbound);
                        ping_interval.reset();
                    }
                    Some(Err(err)) => return Err(format!("relay stream read failed: {err}")),
                    None => return Err("relay server closed connection".to_string()),
                }
            }
            _ = deadline_sleep, if has_buffered => {
                flush_deadline = None;
                if let Some(batch) = acc.take()
                    && !send_while_reading(
                        &mut sink,
                        &mut stream,
                        batch,
                        url,
                        &controller.recv_tx,
                        &mut inbound,
                        &controller.cancel,
                    )
                    .await?
                {
                    return Ok(());
                }
            }
            maybe_item = send_rx.recv() => {
                let Some(first) = maybe_item else {
                    let _ = tokio::time::timeout(Duration::from_secs(1), sink.close()).await;
                    return Ok(());
                };
                ready_to_send.clear();
                acc.push(first.dst_endpoint_id, first.datagrams, &mut ready_to_send);
                while ready_to_send.len() < 4 {
                    match send_rx.try_recv() {
                        Ok(item) => acc.push(item.dst_endpoint_id, item.datagrams, &mut ready_to_send),
                        Err(_) => break,
                    }
                }
                for msg in ready_to_send.drain(..) {
                    if !send_while_reading(
                        &mut sink,
                        &mut stream,
                        msg,
                        url,
                        &controller.recv_tx,
                        &mut inbound,
                        &controller.cancel,
                    )
                    .await?
                    {
                        return Ok(());
                    }
                }
                if acc.is_empty() {
                    flush_deadline = None;
                } else if flush_deadline.is_none() {
                    flush_deadline = Some(tokio::time::Instant::now() + COALESCE_MAX_WAIT);
                }
            }
            _ = ping_interval.tick() => {
                if let Some((_, sent_at)) = inbound.pending_ping
                    && sent_at.elapsed() >= PING_TIMEOUT
                {
                    return Err("relay ping timeout".to_string());
                }
                if inbound.pending_ping.is_none() {
                    ping_seq = ping_seq.wrapping_add(1);
                    let data = ping_seq.to_be_bytes();
                    inbound.pending_ping = Some((data, tokio::time::Instant::now()));
                    if !send_while_reading(
                        &mut sink,
                        &mut stream,
                        ClientToRelayMsg::Ping(data),
                        url,
                        &controller.recv_tx,
                        &mut inbound,
                        &controller.cancel,
                    )
                    .await?
                    {
                        return Ok(());
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_eid(seed: u8) -> EndpointId {
        SecretKey::from_bytes(&[seed; 32]).public()
    }

    #[test]
    fn custom_addr_roundtrip_and_invalid_rejected() {
        let url: RelayUrl = "https://pipe.okou.site/".parse().unwrap();
        let eid = test_eid(7);
        let addr = encode_relay_custom_addr(&url, eid);
        assert_eq!(addr.id(), OKOU_RELAY_TRANSPORT_ID);
        assert_eq!(decode_relay_custom_addr(&addr), Some((url, eid)));

        let wrong_id = CustomAddr::from_parts(0x1234, addr.data());
        assert_eq!(decode_relay_custom_addr(&wrong_id), None);

        let too_short = CustomAddr::from_parts(OKOU_RELAY_TRANSPORT_ID, &[1, 2, 3]);
        assert_eq!(decode_relay_custom_addr(&too_short), None);
    }

    #[test]
    fn accumulator_flushes_small_packets_immediately() {
        let mut acc = BatchAccumulator::new();
        let mut out = Vec::new();
        let peer = test_eid(1);
        acc.push(peer, Datagrams::from(vec![0xaa; 64]), &mut out);
        assert!(acc.is_empty());
        assert_eq!(out.len(), 1);
        match &out[0] {
            ClientToRelayMsg::Datagrams {
                dst_endpoint_id,
                datagrams,
            } => {
                assert_eq!(*dst_endpoint_id, peer);
                assert_eq!(datagrams.segment_size, None);
                assert_eq!(datagrams.contents.len(), 64);
            }
            other => panic!("unexpected frame: {other:?}"),
        }
    }

    #[test]
    fn accumulator_coalesces_42_full_mtu_packets_into_single_batch() {
        let mut acc = BatchAccumulator::new();
        let mut out = Vec::new();
        let peer = test_eid(2);
        for i in 0..42u8 {
            acc.push(peer, Datagrams::from(vec![i; 1452]), &mut out);
        }
        // 42 * 1452 = 60,984 <= 61,440; 43 * 1452 = 62,436 > 61,440 -> auto-flushed at 42!
        assert!(acc.is_empty());
        assert_eq!(out.len(), 1);
        match &out[0] {
            ClientToRelayMsg::Datagrams {
                dst_endpoint_id,
                datagrams,
            } => {
                assert_eq!(*dst_endpoint_id, peer);
                assert_eq!(datagrams.segment_size, NonZeroU16::new(1452));
                assert_eq!(datagrams.contents.len(), 42 * 1452);
            }
            other => panic!("unexpected frame: {other:?}"),
        }
    }

    #[test]
    fn accumulator_piggybacks_short_tail_and_flushes_immediately() {
        let mut acc = BatchAccumulator::new();
        let mut out = Vec::new();
        let peer = test_eid(3);
        acc.push(peer, Datagrams::from(vec![1u8; 1452]), &mut out);
        acc.push(peer, Datagrams::from(vec![2u8; 1452]), &mut out);
        assert!(out.is_empty());
        acc.push(peer, Datagrams::from(vec![3u8; 500]), &mut out);
        assert!(acc.is_empty());
        assert_eq!(out.len(), 1);
        match &out[0] {
            ClientToRelayMsg::Datagrams { datagrams, .. } => {
                assert_eq!(datagrams.segment_size, NonZeroU16::new(1452));
                assert_eq!(datagrams.contents.len(), 1452 * 2 + 500);
            }
            other => panic!("unexpected frame: {other:?}"),
        }
    }

    #[test]
    fn accumulator_splits_on_peer_change_and_clears_seg_size_on_single_flush() {
        let mut acc = BatchAccumulator::new();
        let mut out = Vec::new();
        let peer_a = test_eid(4);
        let peer_b = test_eid(5);
        acc.push(peer_a, Datagrams::from(vec![1u8; 1452]), &mut out);
        assert!(out.is_empty());
        acc.push(peer_b, Datagrams::from(vec![2u8; 1452]), &mut out);
        assert_eq!(out.len(), 1);
        match &out[0] {
            ClientToRelayMsg::Datagrams {
                dst_endpoint_id,
                datagrams,
            } => {
                assert_eq!(*dst_endpoint_id, peer_a);
                assert_eq!(datagrams.segment_size, None);
                assert_eq!(datagrams.contents.len(), 1452);
            }
            other => panic!("unexpected frame: {other:?}"),
        }
        let trailing = acc.take().expect("peer_b should still be buffered");
        match trailing {
            ClientToRelayMsg::Datagrams {
                dst_endpoint_id,
                datagrams,
            } => {
                assert_eq!(dst_endpoint_id, peer_b);
                assert_eq!(datagrams.segment_size, None);
                assert_eq!(datagrams.contents.len(), 1452);
            }
            other => panic!("unexpected frame: {other:?}"),
        }
    }

    #[test]
    fn path_selector_prefers_direct_ip_over_batched_relay_regardless_of_rtt() {
        let v4 = FourTuple::new(
            iroh::endpoint::transports::Addr::Ip("127.0.0.1:4433".parse().unwrap()),
            iroh::endpoint::LocalTransportAddr::Ip(None),
        );
        let url: RelayUrl = "https://pipe.okou.site/".parse().unwrap();
        let relay = FourTuple::new(
            iroh::endpoint::transports::Addr::Custom(encode_relay_custom_addr(&url, test_eid(6))),
            iroh::endpoint::LocalTransportAddr::Custom(None),
        );
        assert!(
            OkouPathSelector::sort_key(&v4, Duration::from_millis(250))
                < OkouPathSelector::sort_key(&relay, Duration::from_millis(1))
        );
    }
}
