use std::sync::Arc;
use std::time::Duration;

use base64::{Engine, engine::general_purpose::STANDARD};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::OwnedSemaphorePermit;
use tokio_tungstenite::{
    WebSocketStream,
    tungstenite::{handshake::derive_accept_key, protocol::Role},
};

use crate::ProxyLimits;
use crate::wire::{ControlWire, PeerConnection};

const BAD_REQUEST: &str = "400 Bad Request";
const NOT_FOUND: &str = "404 Not Found";
const UNAVAILABLE: &str = "503 Service Unavailable";

pub(crate) async fn accept<S>(
    mut stream: S,
    wire: &ControlWire,
    permit: Arc<OwnedSemaphorePermit>,
    limits: ProxyLimits,
) -> Option<(WebSocketStream<S>, PeerConnection)>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let read = read_head(&mut stream, limits.max_upgrade_header_bytes);
    let key = match tokio::time::timeout(limits.upgrade_timeout, read).await {
        Ok(Ok(key)) => key,
        Ok(Err(Some(status))) => {
            reject(&mut stream, status, limits.upgrade_timeout).await;
            return None;
        }
        _ => return None,
    };

    let opening = wire.acquire(permit, limits);
    let mut early = [0; 1];
    let peer = tokio::select! {
        biased;
        // Until the server sends 101 a compliant client sends no frames. A
        // cancelled acquisition must still be reclaimed by the upstream wire.
        early_read = stream.read(&mut early) => {
            if matches!(early_read, Ok(n) if n > 0) {
                reject(&mut stream, BAD_REQUEST, limits.upgrade_timeout).await;
            }
            return None;
        }
        result = opening => match result {
            Ok(peer) => peer,
            Err(_) => {
                reject(&mut stream, UNAVAILABLE, limits.upgrade_timeout).await;
                return None;
            }
        },
    };
    let response = format!(
        "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: {}\r\n\r\n",
        derive_accept_key(key.as_bytes())
    );
    tokio::time::timeout(limits.upgrade_timeout, async {
        stream.write_all(response.as_bytes()).await?;
        stream.flush().await
    })
    .await
    .ok()?
    .ok()?;
    let socket =
        WebSocketStream::from_raw_socket(stream, Role::Server, Some(limits.websocket())).await;
    Some((socket, peer))
}

pub(crate) async fn unavailable<S: AsyncWrite + Unpin>(mut stream: S, limit: Duration) {
    reject(&mut stream, UNAVAILABLE, limit).await;
}

async fn reject<S: AsyncWrite + Unpin>(stream: &mut S, status: &str, limit: Duration) {
    let response = format!(
        "HTTP/1.1 {status}\r\nConnection: close\r\nContent-Length: 0\r\nCache-Control: no-store\r\n\r\n"
    );
    let _ = tokio::time::timeout(limit, async {
        stream.write_all(response.as_bytes()).await?;
        stream.shutdown().await
    })
    .await;
}

async fn read_head<S: AsyncRead + Unpin>(
    stream: &mut S,
    limit: usize,
) -> Result<String, Option<&'static str>> {
    let mut head = Vec::new();
    let mut chunk = [0; 1024];
    while head.len() < limit {
        let available = (limit - head.len()).min(chunk.len());
        let buffer = chunk.get_mut(..available).ok_or(Some(BAD_REQUEST))?;
        let len = stream.read(buffer).await.map_err(|_| None)?;
        if len == 0 {
            return Err(None);
        }
        let search_from = head.len().saturating_sub(3);
        head.extend_from_slice(buffer.get(..len).ok_or(Some(BAD_REQUEST))?);
        if let Some(end) = head
            .get(search_from..)
            .and_then(|new| new.windows(4).position(|part| part == b"\r\n\r\n"))
        {
            let trailing = head.split_off(search_from + end + 4);
            if !trailing.is_empty() {
                return Err(Some(BAD_REQUEST));
            }
            let header = std::str::from_utf8(&head).map_err(|_| Some(BAD_REQUEST))?;
            return parse(header).map(str::to_owned).map_err(Some);
        }
    }
    Err(Some(BAD_REQUEST))
}

fn parse(header: &str) -> Result<&str, &'static str> {
    let mut lines = header.trim_end_matches("\r\n").split("\r\n");
    let mut request = lines.next().ok_or(BAD_REQUEST)?.split(' ');
    let (verb, path, version) = (request.next(), request.next(), request.next());
    match (verb, path, version) {
        (Some("GET"), Some("/devtools/browser"), Some("HTTP/1.1")) if request.next().is_none() => {}
        (Some("GET"), Some(path), Some("HTTP/1.1"))
            if !path.is_empty() && request.next().is_none() =>
        {
            return Err(NOT_FOUND);
        }
        _ => return Err(BAD_REQUEST),
    }

    let mut host = false;
    let mut upgrade = false;
    let mut connection = false;
    let mut version = false;
    let mut key = None;
    for line in lines {
        let (name, value) = line.split_once(':').ok_or(BAD_REQUEST)?;
        if name.is_empty()
            || !name.bytes().all(http_token)
            || value
                .bytes()
                .any(|ch| (ch < 0x20 && ch != b'\t') || ch == 0x7f)
        {
            return Err(BAD_REQUEST);
        }
        let value = value.trim_matches([' ', '\t']);
        if name.eq_ignore_ascii_case("Host") {
            if host || value.is_empty() || value.bytes().any(|byte| byte.is_ascii_whitespace()) {
                return Err(BAD_REQUEST);
            }
            host = true;
        } else if name.eq_ignore_ascii_case("Upgrade") {
            upgrade |= value
                .split(',')
                .any(|item| item.trim().eq_ignore_ascii_case("websocket"));
        } else if name.eq_ignore_ascii_case("Connection") {
            connection |= value
                .split(',')
                .any(|item| item.trim().eq_ignore_ascii_case("upgrade"));
        } else if name.eq_ignore_ascii_case("Sec-WebSocket-Version") {
            if version || value != "13" {
                return Err(BAD_REQUEST);
            }
            version = true;
        } else if name.eq_ignore_ascii_case("Sec-WebSocket-Key") {
            if key.is_some()
                || value.len() != 24
                || !matches!(STANDARD.decode(value), Ok(decoded) if decoded.len() == 16)
            {
                return Err(BAD_REQUEST);
            }
            key = Some(value);
        } else if name.eq_ignore_ascii_case("Transfer-Encoding")
            || (name.eq_ignore_ascii_case("Content-Length") && value != "0")
        {
            return Err(BAD_REQUEST);
        }
    }
    if host && upgrade && connection && version {
        key.ok_or(BAD_REQUEST)
    } else {
        Err(BAD_REQUEST)
    }
}

fn http_token(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&byte)
}
