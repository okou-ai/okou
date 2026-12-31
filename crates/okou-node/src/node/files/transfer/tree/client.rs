//! The CLI daemon owns the Control grant. Only this process sees the local path.
use super::{Direction, Endpoint, PROTOCOL, Stats, TransferError, request, run};
use crate::node::frame::MAX_HEADER_BYTES;
use hyper_util::rt::TokioIo;
use serde::Deserialize;
use std::{io, path::Path};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::UnixStream,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Ready {
    ok: bool,
    protocol: Option<String>,
    error: Option<String>,
    thread_id: Option<String>,
    thread_title: Option<String>,
}

/// Negotiate support before sending the HTTP request or reading any file bytes.
pub async fn via_daemon(
    socket: &Path,
    direction: Direction,
    local: &Path,
    remote: &str,
    reason: &str,
) -> Result<Stats, TransferError> {
    let local = Endpoint::local(direction, local).await?;
    let mut request = request(direction, remote, true)?;
    let mut io = UnixStream::connect(socket).await?;
    let hello = serde_json::json!({"type":"tree","protocol":PROTOCOL});
    io.write_all(format!("{hello}\n").as_bytes()).await?;
    let mut line = String::new();
    BufReader::new(&mut io)
        .take(MAX_HEADER_BYTES as u64)
        .read_line(&mut line)
        .await?;
    if !line.ends_with('\n') {
        return Err(TransferError::Rejected(
            "Incomplete daemon handshake".into(),
        ));
    }
    let ready: Ready = serde_json::from_str(&line).map_err(io::Error::other)?;
    if !ready.ok || ready.protocol.as_deref() != Some(PROTOCOL) {
        return Err(TransferError::Rejected(
            ready
                .error
                .unwrap_or_else(|| "Incompatible file daemon".into()),
        ));
    }
    for (key, label) in [
        ("x-okou-reason", Some(reason)),
        ("x-okou-thread-id", ready.thread_id.as_deref()),
        ("x-okou-thread-title", ready.thread_title.as_deref()),
    ] {
        if let Some(label) = label {
            request.headers_mut().insert(
                key,
                hyper::header::HeaderValue::from_bytes(label.replace(['\r', '\n'], " ").as_bytes())
                    .map_err(io::Error::other)?,
            );
        }
    }
    let (mut client, connection) = hyper::client::conn::http1::Builder::new()
        .max_buf_size(MAX_HEADER_BYTES)
        .handshake(TokioIo::new(io))
        .await
        .map_err(io::Error::other)?;
    tokio::spawn(connection.with_upgrades());
    let response = client
        .send_request(request)
        .await
        .map_err(io::Error::other)?;
    run(response, local, true).await
}
