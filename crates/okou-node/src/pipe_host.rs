use crate::config::validate_wss_or_loopback;
use serde::Deserialize;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::net::TcpStream;
/// Signed empty service mask. The JWT binds both carriers to the entire pipe ID.
pub(crate) const DELEGATED_PORT: u16 = 16;
pub const DEFAULT_PIPE_RELAY_URL: &str = "wss://pipe.okou.site";
pub(crate) const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(10);
pub(crate) const RELAY_SILENCE_TIMEOUT: Duration = Duration::from_secs(30);
pub(crate) const PIPE_PAIR_TIMEOUT: Duration = Duration::from_secs(90);
pub(crate) const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
#[derive(Debug, Clone, Deserialize)]
pub(crate) struct RtcChannels {
    pub offer: String,
    pub answer: String,
}

#[derive(Debug, Clone)]
pub struct PipeWakeRequest {
    pub pipe_id: String,
    pub host_url: String,
    pub(crate) managed: bool,
    pub(crate) direct_link: Option<String>,
    pub(crate) exp: u64,
    pub(crate) delegated: bool,
    pub(crate) web_rtc_token: Option<String>,
    pub(crate) rtc_channels: Option<RtcChannels>,
    pub(crate) desktop: Option<crate::node::desktop::Pairing>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawPipeWakePayload {
    pipe_id: String,
    sub: String,
    port: u16,
    exp: u64,
    host_sig: String,
    web_rtc_token: Option<String>,
    rtc_channels: Option<RtcChannels>,
    mode: String,
    #[serde(default)]
    relay_url: Option<String>,
    desktop: Option<crate::node::desktop::Pairing>,
}

fn is_valid_pipe_token(value: &str) -> bool {
    value.len() == 43
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn is_valid_pipe_subject(value: &str) -> bool {
    let Some((org, user)) = value.split_once(':') else {
        return false;
    };
    !org.is_empty()
        && org.len() <= 128
        && !user.is_empty()
        && user.len() <= 128
        && org
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
        && user
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Validates an Ably `pipeWake` event payload and builds the signed `role=host`
/// relay URL locally without logging any signature material.
pub fn parse_pipe_wake_payload(data: &serde_json::Value) -> Result<PipeWakeRequest, String> {
    let raw: RawPipeWakePayload = match data {
        serde_json::Value::String(text) => serde_json::from_str(text)
            .map_err(|_| "Invalid pipeWake JSON string payload".to_string())?,
        other => serde_json::from_value(other.clone())
            .map_err(|_| "Invalid pipeWake payload".to_string())?,
    };
    if !is_valid_pipe_token(&raw.pipe_id) {
        return Err("Invalid pipeWake pipeId".to_string());
    }
    if !is_valid_pipe_subject(&raw.sub) {
        return Err("Invalid pipeWake subject".to_string());
    }
    if raw.port == 0 {
        return Err("Invalid pipeWake port".to_string());
    }
    if !is_valid_pipe_token(&raw.host_sig) {
        return Err("Invalid pipeWake hostSig".to_string());
    }
    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    if raw.exp <= now_secs {
        return Err("Pipe wake grant is already expired".to_string());
    }
    if raw.mode != "tunnel" {
        return Err("Unsupported pipeWake mode".to_string());
    }
    let relay_base = raw
        .relay_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(DEFAULT_PIPE_RELAY_URL);
    let mut url = validate_wss_or_loopback(relay_base)?;
    url.set_path(&format!("/v1/pipes/{}", raw.pipe_id));
    url.set_query(None);
    url.set_fragment(None);
    {
        let mut pairs = url.query_pairs_mut();
        pairs.append_pair("role", "host");
        pairs.append_pair("sub", &raw.sub);
        pairs.append_pair("port", &raw.port.to_string());
        pairs.append_pair("exp", &raw.exp.to_string());
        pairs.append_pair("sig", &raw.host_sig);
    }
    if let Some(channels) = &raw.rtc_channels {
        let suffix = format!(":{}", raw.pipe_id);
        if raw.port == DELEGATED_PORT
            || !channels.offer.starts_with("rtc-host:")
            || !channels.answer.starts_with("rtc-client:")
            || [&channels.offer, &channels.answer].iter().any(|name| {
                name.len() > 512
                    || !name.ends_with(&suffix)
                    || !name
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b':' | b'_' | b'-'))
            })
        {
            return Err("Invalid signaling channel".into());
        }
    }
    let direct_link = crate::node::policy::managed_link(&raw.sub, raw.port);
    let managed = direct_link.is_some();
    Ok(PipeWakeRequest {
        pipe_id: raw.pipe_id,
        host_url: url.to_string(),
        direct_link,
        exp: raw.exp,
        managed: managed || raw.port == DELEGATED_PORT,
        delegated: raw.port == DELEGATED_PORT,
        web_rtc_token: raw.web_rtc_token,
        rtc_channels: raw.rtc_channels,
        desktop: raw.desktop,
    })
}
type RelaySocket = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<TcpStream>>;
pub(crate) async fn dial_relay(
    url: &str,
    timeout: Duration,
) -> Result<(RelaySocket, tokio_tungstenite::tungstenite::http::HeaderMap), String> {
    let (stream, response) = tokio::time::timeout(timeout, tokio_tungstenite::connect_async(url))
        .await
        .map_err(|_| "Timed out connecting to the pipe relay".to_string())?
        .map_err(|err| format!("Could not connect to the pipe relay: {err}"))?;
    Ok((stream, response.into_parts().0.headers))
}
