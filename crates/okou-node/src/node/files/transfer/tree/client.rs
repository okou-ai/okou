//! The CLI daemon owns the Control grant. Only this process sees the local path.
use super::{Direction, Endpoint, PROTOCOL, Stats, TransferError, request, run};
use crate::node::{
    frame::{Control, MAX_HEADER_BYTES},
    iroh::stream::{MAX_LOCAL_RECORD, tune_unix_socket_buffers},
};
use hyper_util::rt::TokioIo;
use serde::Deserialize;
use std::{
    io,
    path::Path,
    pin::Pin,
    sync::{Arc, OnceLock},
    task::{Context, Poll, ready},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader, ReadBuf},
    net::UnixStream,
};

const READ_BUF_CAPACITY: usize = 256 * 1024;
const CLEAN_COMPLETION_MARKER: u8 = 1;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Ready {
    ok: bool,
    protocol: Option<String>,
    error: Option<String>,
    stream_socket: Option<String>,
    open_header: Option<serde_json::Value>,
    thread_id: Option<String>,
    thread_title: Option<String>,
}

/// Framed byte stream over a `streamProtocol: 4` local Unix socket (`serve_local`).
/// Each record is `[u32_be len][payload]` with `len == 0` signaling explicit FIN.
pub(super) struct LocalRecordStream {
    io: UnixStream,
    read_buf: Vec<u8>,
    read_pos: usize,
    read_len: usize,
    read_rem: usize,
    read_eof: bool,
    write_buf: Vec<u8>,
    write_pos: usize,
    write_len: usize,
    write_fin: bool,
    write_shutdown: bool,
}

impl LocalRecordStream {
    pub(super) fn new(io: UnixStream) -> Self {
        Self {
            io,
            read_buf: vec![0; READ_BUF_CAPACITY],
            read_pos: 0,
            read_len: 0,
            read_rem: 0,
            read_eof: false,
            write_buf: vec![0; 4 + MAX_LOCAL_RECORD],
            write_pos: 0,
            write_len: 0,
            write_fin: false,
            write_shutdown: false,
        }
    }

    fn poll_drain_write(&mut self, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        while self.write_pos < self.write_len {
            let pending = self
                .write_buf
                .get(self.write_pos..self.write_len)
                .ok_or_else(|| io::Error::other("Local write buffer range out of bounds"))?;
            let n = ready!(Pin::new(&mut self.io).poll_write(cx, pending))?;
            if n == 0 {
                return Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    "Local stream closed during write",
                )));
            }
            self.write_pos += n;
        }
        self.write_pos = 0;
        self.write_len = 0;
        Poll::Ready(Ok(()))
    }
}

impl AsyncRead for LocalRecordStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        out: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.write_pos < self.write_len {
            let _ = self.poll_drain_write(cx)?;
        }
        loop {
            if self.read_eof || out.remaining() == 0 {
                return Poll::Ready(Ok(()));
            }
            if self.read_rem > 0 {
                let avail = self.read_len - self.read_pos;
                if avail > 0 {
                    let take = avail.min(self.read_rem).min(out.remaining());
                    let slice = self
                        .read_buf
                        .get(self.read_pos..self.read_pos + take)
                        .ok_or_else(|| io::Error::other("Local read buffer range out of bounds"))?;
                    out.put_slice(slice);
                    self.read_pos += take;
                    self.read_rem -= take;
                    if self.read_pos == self.read_len {
                        self.read_pos = 0;
                        self.read_len = 0;
                    }
                    return Poll::Ready(Ok(()));
                }
                let this = &mut *self;
                let mut buf = ReadBuf::new(&mut this.read_buf);
                ready!(Pin::new(&mut this.io).poll_read(cx, &mut buf))?;
                let n = buf.filled().len();
                if n == 0 {
                    return Poll::Ready(Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "Local stream closed mid-record",
                    )));
                }
                this.read_pos = 0;
                this.read_len = n;
                continue;
            }
            while self.read_len - self.read_pos < 4 {
                let this = &mut *self;
                let avail = this.read_len - this.read_pos;
                if this.read_pos > 0 && avail > 0 {
                    this.read_buf.copy_within(this.read_pos..this.read_len, 0);
                }
                this.read_pos = 0;
                this.read_len = avail;
                let spare = this
                    .read_buf
                    .get_mut(avail..)
                    .ok_or_else(|| io::Error::other("Local read buffer spare out of bounds"))?;
                let mut buf = ReadBuf::new(spare);
                ready!(Pin::new(&mut this.io).poll_read(cx, &mut buf))?;
                let n = buf.filled().len();
                if n == 0 {
                    return Poll::Ready(Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "Local stream closed before FIN",
                    )));
                }
                this.read_len += n;
            }
            let header: [u8; 4] = self
                .read_buf
                .get(self.read_pos..self.read_pos + 4)
                .and_then(|slice| slice.try_into().ok())
                .ok_or_else(|| io::Error::other("Local record header out of bounds"))?;
            let len = u32::from_be_bytes(header) as usize;
            self.read_pos += 4;
            if self.read_pos == self.read_len {
                self.read_pos = 0;
                self.read_len = 0;
            }
            if len == 0 {
                self.read_eof = true;
                return Poll::Ready(Ok(()));
            }
            if len > MAX_LOCAL_RECORD {
                return Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Invalid local QUIC record size",
                )));
            }
            self.read_rem = len;
        }
    }
}

impl AsyncWrite for LocalRecordStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        src: &[u8],
    ) -> Poll<io::Result<usize>> {
        if self.write_fin {
            return Poll::Ready(Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "Local stream already shut down",
            )));
        }
        ready!(self.poll_drain_write(cx))?;
        if src.is_empty() {
            return Poll::Ready(Ok(0));
        }
        let n = src.len().min(MAX_LOCAL_RECORD);
        let chunk = src
            .get(..n)
            .ok_or_else(|| io::Error::other("Local write source out of bounds"))?;
        let this = &mut *self;
        let frame = this
            .write_buf
            .get_mut(..4 + n)
            .ok_or_else(|| io::Error::other("Local write frame out of bounds"))?;
        let (header, body) = frame.split_at_mut(4);
        header.copy_from_slice(&(n as u32).to_be_bytes());
        body.copy_from_slice(chunk);
        this.write_pos = 0;
        this.write_len = 4 + n;
        let pending = this
            .write_buf
            .get(..4 + n)
            .ok_or_else(|| io::Error::other("Local write frame out of bounds"))?;
        match Pin::new(&mut this.io).poll_write(cx, pending) {
            Poll::Ready(Ok(0)) => {
                this.write_pos = 0;
                this.write_len = 0;
                Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    "Local stream closed during write",
                )))
            }
            Poll::Ready(Ok(written)) => {
                this.write_pos = written;
                if this.write_pos == this.write_len {
                    this.write_pos = 0;
                    this.write_len = 0;
                }
                Poll::Ready(Ok(n))
            }
            Poll::Ready(Err(err)) => {
                this.write_pos = 0;
                this.write_len = 0;
                Poll::Ready(Err(err))
            }
            Poll::Pending => {
                this.write_pos = 0;
                this.write_len = 0;
                Poll::Pending
            }
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        ready!(self.poll_drain_write(cx))?;
        Pin::new(&mut self.io).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.write_shutdown {
            return Poll::Ready(Ok(()));
        }
        ready!(self.poll_drain_write(cx))?;
        if !self.write_fin {
            let header = self
                .write_buf
                .get_mut(..4)
                .ok_or_else(|| io::Error::other("Local FIN buffer out of bounds"))?;
            header.copy_from_slice(&0u32.to_be_bytes());
            self.write_pos = 0;
            self.write_len = 4;
            self.write_fin = true;
        }
        ready!(self.poll_drain_write(cx))?;
        ready!(Pin::new(&mut self.io).poll_shutdown(cx))?;
        self.write_shutdown = true;
        Poll::Ready(Ok(()))
    }
}

enum OpenGate {
    ReadLen { buf: [u8; 4], filled: usize },
    ReadBody { buf: Vec<u8>, filled: usize },
    Opened,
    Failed(String),
}

/// Validates the peer's initial `Control::Opened` / `Control::Error` reply on
/// the first read so outbound HTTP upgrade bytes can be pipelined at 0 extra RTT.
struct PipelinedTunnelStream {
    inner: LocalRecordStream,
    gate: OpenGate,
    rejection: Arc<OnceLock<String>>,
}

impl PipelinedTunnelStream {
    fn new(inner: LocalRecordStream, rejection: Arc<OnceLock<String>>) -> Self {
        Self {
            inner,
            gate: OpenGate::ReadLen {
                buf: [0; 4],
                filled: 0,
            },
            rejection,
        }
    }
}

impl AsyncRead for PipelinedTunnelStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        out: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let this = &mut *self;
        loop {
            match &mut this.gate {
                OpenGate::Opened => return Pin::new(&mut this.inner).poll_read(cx, out),
                OpenGate::Failed(msg) => return Poll::Ready(Err(io::Error::other(msg.clone()))),
                OpenGate::ReadLen { buf, filled } => {
                    while *filled < 4 {
                        let spare = buf
                            .get_mut(*filled..)
                            .ok_or_else(|| io::Error::other("Open reply length buffer bounds"))?;
                        let mut read_buf = ReadBuf::new(spare);
                        ready!(Pin::new(&mut this.inner).poll_read(cx, &mut read_buf))?;
                        let n = read_buf.filled().len();
                        if n == 0 {
                            return Poll::Ready(Err(io::Error::new(
                                io::ErrorKind::UnexpectedEof,
                                "Tunnel stream closed before Opened reply",
                            )));
                        }
                        *filled += n;
                    }
                    let len = u32::from_be_bytes(*buf) as usize;
                    if len == 0 || len > MAX_HEADER_BYTES {
                        return Poll::Ready(Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "Invalid tunnel open reply length",
                        )));
                    }
                    this.gate = OpenGate::ReadBody {
                        buf: vec![0; len],
                        filled: 0,
                    };
                }
                OpenGate::ReadBody { buf, filled } => {
                    while *filled < buf.len() {
                        let spare = buf
                            .get_mut(*filled..)
                            .ok_or_else(|| io::Error::other("Open reply body buffer bounds"))?;
                        let mut read_buf = ReadBuf::new(spare);
                        ready!(Pin::new(&mut this.inner).poll_read(cx, &mut read_buf))?;
                        let n = read_buf.filled().len();
                        if n == 0 {
                            return Poll::Ready(Err(io::Error::new(
                                io::ErrorKind::UnexpectedEof,
                                "Tunnel stream closed mid-Opened reply",
                            )));
                        }
                        *filled += n;
                    }
                    let reply: Control = serde_json::from_slice(buf).map_err(|err| {
                        io::Error::new(
                            io::ErrorKind::InvalidData,
                            format!("Invalid tunnel open reply: {err}"),
                        )
                    })?;
                    match reply {
                        Control::Opened => {
                            this.gate = OpenGate::Opened;
                        }
                        Control::Error { code, message } => {
                            let detail = format!("Stream open rejected ({code}): {message}");
                            let _ = this.rejection.set(detail.clone());
                            this.gate = OpenGate::Failed(detail.clone());
                            return Poll::Ready(Err(io::Error::other(detail)));
                        }
                        other => {
                            return Poll::Ready(Err(io::Error::new(
                                io::ErrorKind::InvalidData,
                                format!("Unexpected tunnel open reply: {other:?}"),
                            )));
                        }
                    }
                }
            }
        }
    }
}

impl AsyncWrite for PipelinedTunnelStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        src: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write(cx, src)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

/// Negotiate support with the CLI daemon and open a direct `streamProtocol: 4`
/// data stream before sending the HTTP upgrade or reading any file bytes.
pub async fn via_daemon(
    socket: &Path,
    direction: Direction,
    local: &Path,
    remote: &str,
    reason: &str,
) -> Result<Stats, TransferError> {
    let local = Endpoint::local(direction, local).await?;
    let mut request = request(direction, remote)?;
    let mut daemon_io = UnixStream::connect(socket).await?;
    let hello = serde_json::json!({"type":"tree","protocol":PROTOCOL});
    daemon_io.write_all(format!("{hello}\n").as_bytes()).await?;
    let mut line = String::new();
    BufReader::new(&mut daemon_io)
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
    let (Some(stream_socket), Some(open_header)) = (ready.stream_socket, ready.open_header) else {
        return Err(TransferError::Rejected("Incompatible file daemon".into()));
    };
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

    let mut data_io = UnixStream::connect(&stream_socket).await?;
    tune_unix_socket_buffers(&data_io);
    let stream_id = data_io.read_u32().await?;
    // Register stream_id with the daemon before sending any payload so an
    // abrupt exit can still cancel a QUIC stream blocked on flow control.
    daemon_io.write_all(&stream_id.to_be_bytes()).await?;

    let open_bytes = serde_json::to_vec(&open_header).map_err(io::Error::other)?;
    if open_bytes.is_empty() || open_bytes.len() > MAX_HEADER_BYTES {
        return Err(TransferError::Rejected("Invalid tunnel open header".into()));
    }
    let mut open_frame = Vec::with_capacity(4 + open_bytes.len());
    open_frame.extend_from_slice(&(open_bytes.len() as u32).to_be_bytes());
    open_frame.extend_from_slice(&open_bytes);

    let mut record_stream = LocalRecordStream::new(data_io);
    record_stream.write_all(&open_frame).await?;
    record_stream.flush().await?;

    let rejection = Arc::new(OnceLock::new());
    let tunnel_io = PipelinedTunnelStream::new(record_stream, rejection.clone());
    let (mut client, connection) = hyper::client::conn::http1::Builder::new()
        .max_buf_size(MAX_HEADER_BYTES)
        .handshake(TokioIo::new(tunnel_io))
        .await
        .map_err(io::Error::other)?;
    tokio::spawn(connection.with_upgrades());
    let response = match client.send_request(request).await {
        Ok(response) => response,
        Err(err) => {
            if let Some(reason) = rejection.get() {
                return Err(TransferError::Rejected(reason.clone()));
            }
            return Err(io::Error::other(err).into());
        }
    };
    let stats = run(response, local).await?;
    let _ = daemon_io.write_all(&[CLEAN_COMPLETION_MARKER]).await;
    let _ = daemon_io.shutdown().await;
    Ok(stats)
}
