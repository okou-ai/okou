use std::time::Duration;

use tokio::sync::Semaphore;
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig;

/// Limits for one managed window and its downstream clients.
#[derive(Clone, Copy, Debug)]
pub struct ProxyLimits {
    pub max_concurrent_peers: usize,
    pub max_inflight_requests_per_peer: usize,
    pub max_peer_egress_messages: usize,
    pub max_ws_message_bytes: usize,
    pub max_ws_frame_bytes: usize,
    pub max_upgrade_header_bytes: usize,
    pub upgrade_timeout: Duration,
    pub unclaimed_timeout: Duration,
    pub control_request_timeout: Duration,
    pub peer_lifetime_timeout: Duration,
    pub internal_inject_timeout: Duration,
}

impl Default for ProxyLimits {
    fn default() -> Self {
        let rpc_timeout = Duration::from_secs(15);
        Self {
            max_concurrent_peers: 8,
            max_inflight_requests_per_peer: 256,
            max_peer_egress_messages: 512,
            max_ws_message_bytes: 32 * 1024 * 1024,
            max_ws_frame_bytes: 32 * 1024 * 1024,
            max_upgrade_header_bytes: 8 * 1024,
            upgrade_timeout: Duration::from_secs(5),
            unclaimed_timeout: Duration::from_secs(30),
            control_request_timeout: rpc_timeout,
            peer_lifetime_timeout: rpc_timeout,
            internal_inject_timeout: rpc_timeout,
        }
    }
}

impl ProxyLimits {
    pub(crate) fn valid(self) -> bool {
        let counts = [
            self.max_concurrent_peers,
            self.max_inflight_requests_per_peer,
            self.max_peer_egress_messages,
            self.max_ws_message_bytes,
            self.max_ws_frame_bytes,
            self.max_upgrade_header_bytes,
        ];
        let double_message = self.max_ws_message_bytes.saturating_mul(2);
        counts
            .iter()
            .all(|&count| count > 0 && count <= Semaphore::MAX_PERMITS)
            && double_message <= Semaphore::MAX_PERMITS
            && u32::try_from(double_message).is_ok()
    }

    pub(crate) fn websocket(self) -> WebSocketConfig {
        WebSocketConfig::default()
            .read_buffer_size(16 * 1024)
            .write_buffer_size(0)
            .max_message_size(Some(self.max_ws_message_bytes))
            .max_frame_size(Some(self.max_ws_frame_bytes))
    }
}
