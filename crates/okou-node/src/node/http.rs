//! HTTP/1.1 connection runner and request/response helpers backed by `hyper`.
//! Every connection or tunnel stream carries one request (`Connection: close`)
//! or upgrades to a raw protocol (`101 Switching Protocols`).

use std::convert::Infallible;
use std::future::{Future, poll_fn};
use std::io;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};

use bytes::Bytes;
use http_body::{Body, Frame, SizeHint};
use hyper::body::Incoming;
use hyper::header::{self, HeaderName, HeaderValue};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{HeaderMap, StatusCode, Uri};
use hyper_util::rt::TokioIo;
use serde_json::Value;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::mpsc;

const MAX_HEAD_BYTES: usize = 32 * 1024;
const MAX_HEADERS: usize = 64;
const FILE_CHUNK_BYTES: usize = 64 * 1024;

pub type Request = hyper::Request<Incoming>;
pub type Response = hyper::Response<ResponseBody>;
pub type UpgradedIo = TokioIo<hyper::upgrade::Upgraded>;

type UpgradeFut = Pin<Box<dyn Future<Output = io::Result<()>> + Send>>;
type UpgradeRunner = Box<dyn FnOnce(UpgradedIo) -> UpgradeFut + Send>;

struct PendingUpgrade {
    on_upgrade: hyper::upgrade::OnUpgrade,
    run: UpgradeRunner,
}

/// Connection-local slot armed by a `101` handler so [`serve_once`] runs the
/// upgraded protocol inline on the same task after `hyper` flushes the upgrade
/// response.
#[derive(Clone, Default)]
pub struct UpgradeSlot {
    inner: Arc<Mutex<Option<PendingUpgrade>>>,
}

impl UpgradeSlot {
    pub fn arm<F, Fut>(&self, on_upgrade: hyper::upgrade::OnUpgrade, run: F)
    where
        F: FnOnce(UpgradedIo) -> Fut + Send + 'static,
        Fut: Future<Output = io::Result<()>> + Send + 'static,
    {
        let mut slot = self.inner.lock().unwrap_or_else(|err| err.into_inner());
        *slot = Some(PendingUpgrade {
            on_upgrade,
            run: Box::new(move |io| Box::pin(run(io))),
        });
    }

    fn take(&self) -> Option<PendingUpgrade> {
        self.inner
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take()
    }
}

/// Concrete response body avoiding extra body-combinator crates.
pub enum ResponseBody {
    Full(Option<Bytes>),
    File {
        file: tokio::fs::File,
        remaining: u64,
        buf: Vec<u8>,
    },
    Stream(mpsc::Receiver<io::Result<Bytes>>),
}

impl ResponseBody {
    pub fn empty() -> Self {
        Self::Full(None)
    }

    pub fn full(bytes: impl Into<Bytes>) -> Self {
        let bytes = bytes.into();
        if bytes.is_empty() {
            Self::Full(None)
        } else {
            Self::Full(Some(bytes))
        }
    }

    pub fn file(file: tokio::fs::File, remaining: u64) -> Self {
        if remaining == 0 {
            return Self::Full(None);
        }
        let chunk_size = usize::try_from(remaining)
            .unwrap_or(FILE_CHUNK_BYTES)
            .min(FILE_CHUNK_BYTES);
        Self::File {
            file,
            remaining,
            buf: vec![0u8; chunk_size],
        }
    }

    pub fn stream(rx: mpsc::Receiver<io::Result<Bytes>>) -> Self {
        Self::Stream(rx)
    }
}

impl Body for ResponseBody {
    type Data = Bytes;
    type Error = io::Error;

    fn poll_frame(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Self::Data>, Self::Error>>> {
        match self.get_mut() {
            Self::Full(slot) => Poll::Ready(slot.take().map(|bytes| Ok(Frame::data(bytes)))),
            Self::File {
                file,
                remaining,
                buf,
            } => {
                if *remaining == 0 {
                    return Poll::Ready(None);
                }
                let want = usize::try_from(*remaining)
                    .unwrap_or(buf.len())
                    .min(buf.len());
                let Some(slice) = buf.get_mut(..want) else {
                    return Poll::Ready(Some(Err(io::Error::other("read buffer unavailable"))));
                };
                let mut read_buf = ReadBuf::new(slice);
                match Pin::new(file).poll_read(cx, &mut read_buf) {
                    Poll::Pending => Poll::Pending,
                    Poll::Ready(Err(err)) => {
                        *remaining = 0;
                        Poll::Ready(Some(Err(err)))
                    }
                    Poll::Ready(Ok(())) => {
                        let filled = read_buf.filled();
                        if filled.is_empty() {
                            *remaining = 0;
                            return Poll::Ready(Some(Err(io::Error::new(
                                io::ErrorKind::UnexpectedEof,
                                "file truncated during read",
                            ))));
                        }
                        let data = Bytes::copy_from_slice(filled);
                        *remaining = remaining.saturating_sub(data.len() as u64);
                        Poll::Ready(Some(Ok(Frame::data(data))))
                    }
                }
            }
            Self::Stream(rx) => match rx.poll_recv(cx) {
                Poll::Pending => Poll::Pending,
                Poll::Ready(None) => Poll::Ready(None),
                Poll::Ready(Some(Ok(bytes))) => Poll::Ready(Some(Ok(Frame::data(bytes)))),
                Poll::Ready(Some(Err(err))) => Poll::Ready(Some(Err(err))),
            },
        }
    }

    fn is_end_stream(&self) -> bool {
        match self {
            Self::Full(slot) => slot.is_none(),
            Self::File { remaining, .. } => *remaining == 0,
            Self::Stream(_) => false,
        }
    }

    fn size_hint(&self) -> SizeHint {
        match self {
            Self::Full(slot) => SizeHint::with_exact(slot.as_ref().map_or(0, |b| b.len() as u64)),
            Self::File { remaining, .. } => SizeHint::with_exact(*remaining),
            Self::Stream(_) => SizeHint::default(),
        }
    }
}

/// Serves a single HTTP/1.1 request over `io` using `hyper`, then runs any
/// armed protocol upgrade inline on the same task.
pub async fn serve_once<S, F, Fut>(io: S, handler: F) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    F: FnOnce(Request, UpgradeSlot) -> Fut + Send + 'static,
    Fut: Future<Output = Response> + Send + 'static,
{
    let upgrade = UpgradeSlot::default();
    let handler_slot = Arc::new(Mutex::new(Some(handler)));
    let service_upgrade = upgrade.clone();
    let service = service_fn(move |req: Request| {
        let handler = handler_slot
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take();
        let upgrade = service_upgrade.clone();
        async move {
            let response = match handler {
                Some(handler) => handler(req, upgrade).await,
                None => error_response(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "internal",
                    "Connection accepts one request",
                ),
            };
            Ok::<Response, Infallible>(response)
        }
    });

    let mut builder = http1::Builder::new();
    builder
        .keep_alive(false)
        .half_close(true)
        .title_case_headers(true)
        .auto_date_header(false)
        .max_headers(MAX_HEADERS)
        .max_header_size(MAX_HEAD_BYTES);

    builder
        .serve_connection(TokioIo::new(io), service)
        .with_upgrades()
        .await
        .map_err(io::Error::other)?;

    if let Some(pending) = upgrade.take() {
        let upgraded = pending.on_upgrade.await.map_err(io::Error::other)?;
        (pending.run)(TokioIo::new(upgraded)).await?;
    }
    Ok(())
}

/// Returns the first header value for `name` as trimmed UTF-8 text.
/// Decodes raw bytes rather than `HeaderValue::to_str()` so valid UTF-8
/// values (such as non-ASCII labels) are preserved.
pub fn header<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    let value = headers.get(name)?;
    std::str::from_utf8(value.as_bytes()).ok().map(str::trim)
}

/// Returns the first header value for `name` as trimmed lossy UTF-8 text.
pub fn header_lossy(headers: &HeaderMap, name: &str) -> Option<String> {
    let value = headers.get(name)?;
    Some(String::from_utf8_lossy(value.as_bytes()).trim().to_string())
}

pub fn bearer(headers: &HeaderMap) -> Option<&str> {
    let (scheme, token) = header(headers, "authorization")?.split_once(' ')?;
    if !scheme.eq_ignore_ascii_case("bearer") {
        return None;
    }
    let token = token.trim();
    (!token.is_empty()).then_some(token)
}

pub fn has_upgrade(headers: &HeaderMap, protocol: &str) -> bool {
    headers.get_all(header::UPGRADE).iter().any(|value| {
        std::str::from_utf8(value.as_bytes()).is_ok_and(|raw| {
            raw.split(',')
                .any(|token| token.trim().eq_ignore_ascii_case(protocol))
        })
    })
}

pub fn query_param(uri: &Uri, name: &str) -> Option<String> {
    let query = uri.query()?;
    url::form_urlencoded::parse(query.as_bytes())
        .filter(|(key, _)| key == name)
        .map(|(_, value)| value.into_owned())
        .last()
}

#[derive(Debug, PartialEq, Eq)]
pub enum BodyError {
    TooLarge,
    Invalid(String),
}

/// Polls the next non-empty data chunk from a `hyper` request body, skipping
/// trailer frames.
pub async fn next_body_chunk(body: &mut Incoming) -> Result<Option<Bytes>, BodyError> {
    loop {
        match poll_fn(|cx| Pin::new(&mut *body).poll_frame(cx)).await {
            Some(Ok(frame)) => {
                if let Ok(data) = frame.into_data()
                    && !data.is_empty()
                {
                    return Ok(Some(data));
                }
            }
            Some(Err(err)) => return Err(BodyError::Invalid(err.to_string())),
            None => return Ok(None),
        }
    }
}

/// Reads an entire request body up to `limit` bytes. Checks the declared lower
/// bound before reading so oversized `Content-Length` requests return `413`
/// without waiting for body bytes.
pub async fn read_body_limited(mut body: Incoming, limit: usize) -> Result<Vec<u8>, BodyError> {
    if body.size_hint().lower() > limit as u64 {
        return Err(BodyError::TooLarge);
    }
    let mut out = Vec::new();
    while let Some(chunk) = next_body_chunk(&mut body).await? {
        if out.len().saturating_add(chunk.len()) > limit {
            return Err(BodyError::TooLarge);
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

pub fn response_with_body(status: StatusCode, body: ResponseBody) -> Response {
    let mut response = Response::new(body);
    *response.status_mut() = status;
    response
}

pub fn json_response(status: StatusCode, body: &Value) -> Response {
    let bytes = serde_json::to_vec(body).unwrap_or_default();
    let mut response = response_with_body(status, ResponseBody::full(bytes));
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/json; charset=utf-8"),
    );
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

pub fn empty_response(status: StatusCode) -> Response {
    response_with_body(status, ResponseBody::empty())
}

pub fn error_body(code: &str, message: &str) -> Value {
    serde_json::json!({ "error": { "code": code, "message": message } })
}

pub fn error_response(status: StatusCode, code: &str, message: &str) -> Response {
    json_response(status, &error_body(code, message))
}

pub fn body_error_response(err: BodyError) -> Response {
    match err {
        BodyError::TooLarge => error_response(
            StatusCode::PAYLOAD_TOO_LARGE,
            "bad_request",
            "Request body too large",
        ),
        BodyError::Invalid(message) => {
            error_response(StatusCode::BAD_REQUEST, "bad_request", &message)
        }
    }
}

pub fn upgrade_response(protocol: &'static str, extra: &[(HeaderName, HeaderValue)]) -> Response {
    let mut response = response_with_body(StatusCode::SWITCHING_PROTOCOLS, ResponseBody::empty());
    let headers = response.headers_mut();
    headers.insert(header::UPGRADE, HeaderValue::from_static(protocol));
    headers.insert(header::CONNECTION, HeaderValue::from_static("Upgrade"));
    for (name, value) in extra {
        headers.insert(name.clone(), value.clone());
    }
    response
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    fn headers_from(pairs: &[(&str, &str)]) -> HeaderMap {
        let mut map = HeaderMap::new();
        for (name, value) in pairs {
            map.append(
                HeaderName::from_bytes(name.as_bytes()).unwrap(),
                HeaderValue::from_bytes(value.as_bytes()).unwrap(),
            );
        }
        map
    }

    async fn exchange<F, Fut>(raw_request: &[u8], half_close: bool, handler: F) -> String
    where
        F: FnOnce(Request, UpgradeSlot) -> Fut + Send + 'static,
        Fut: Future<Output = Response> + Send + 'static,
    {
        let (server_io, mut client_io) = tokio::io::duplex(64 * 1024);
        let server = tokio::spawn(serve_once(server_io, handler));
        client_io.write_all(raw_request).await.unwrap();
        if half_close {
            client_io.shutdown().await.unwrap();
        }
        let mut out = Vec::new();
        client_io.read_to_end(&mut out).await.unwrap();
        let _ = server.await.unwrap();
        String::from_utf8(out).unwrap()
    }

    #[test]
    fn bearer_is_case_insensitive_and_rejects_empty_token() {
        assert_eq!(
            bearer(&headers_from(&[("authorization", "Bearer tok123")])),
            Some("tok123")
        );
        assert_eq!(
            bearer(&headers_from(&[("authorization", "bearer   tok456  ")])),
            Some("tok456")
        );
        assert_eq!(
            bearer(&headers_from(&[("authorization", "Bearer   ")])),
            None
        );
        assert_eq!(bearer(&headers_from(&[("authorization", "Bearer")])), None);
        assert_eq!(
            bearer(&headers_from(&[("authorization", "Basic dXNlcjpwYXNz")])),
            None
        );
    }

    #[test]
    fn header_and_upgrade_helpers_preserve_utf8_and_tokens() {
        let headers = headers_from(&[
            ("x-okou-thread-title", "  检查日志  "),
            ("upgrade", "h2c, Okou-Exec/1"),
        ]);
        assert_eq!(header(&headers, "x-okou-thread-title"), Some("检查日志"));
        assert_eq!(
            header_lossy(&headers, "x-okou-thread-title").as_deref(),
            Some("检查日志")
        );
        assert!(has_upgrade(&headers, "okou-exec/1"));
        assert!(!has_upgrade(&headers, "websocket"));
    }

    #[tokio::test]
    async fn chunked_reader_rejects_signed_size_and_non_empty_terminator() {
        for bad in ["+5\r\nhello\r\n0\r\n\r\n", "5\r\nhelloJUNK\r\n0\r\n\r\n"] {
            let raw = format!("POST /test HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n{bad}");
            let response = exchange(raw.as_bytes(), true, |req, _| async move {
                match read_body_limited(req.into_body(), 1024).await {
                    Ok(_) => empty_response(StatusCode::NO_CONTENT),
                    Err(err) => body_error_response(err),
                }
            })
            .await;
            assert!(response.starts_with("HTTP/1.1 400"), "{response}");
        }

        let valid =
            b"POST /test HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n";
        let response = exchange(valid, true, |req, _| async move {
            let body = read_body_limited(req.into_body(), 1024).await.unwrap();
            assert_eq!(body, b"hello");
            empty_response(StatusCode::NO_CONTENT)
        })
        .await;
        assert!(response.starts_with("HTTP/1.1 204"), "{response}");
    }

    #[tokio::test]
    async fn read_body_limited_rejects_signed_length_and_enforces_limit() {
        let signed = exchange(
            b"POST /test HTTP/1.1\r\nContent-Length: +5\r\n\r\n",
            true,
            |_, _| async { empty_response(StatusCode::NO_CONTENT) },
        )
        .await;
        assert!(signed.starts_with("HTTP/1.1 400"), "{signed}");

        // Declared oversized Content-Length fails with 413 even when client
        // sends no body bytes and keeps the write half open.
        let too_large = exchange(
            b"POST /test HTTP/1.1\r\nContent-Length: 100\r\n\r\n",
            false,
            |req, _| async move {
                match read_body_limited(req.into_body(), 16).await {
                    Ok(_) => empty_response(StatusCode::NO_CONTENT),
                    Err(err) => body_error_response(err),
                }
            },
        )
        .await;
        assert!(too_large.starts_with("HTTP/1.1 413"), "{too_large}");

        let chunked_too_large = exchange(
            b"POST /test HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\na\r\n0123456789\r\na\r\n0123456789\r\n0\r\n\r\n",
            true,
            |req, _| async move {
                match read_body_limited(req.into_body(), 16).await {
                    Ok(_) => empty_response(StatusCode::NO_CONTENT),
                    Err(err) => body_error_response(err),
                }
            },
        )
        .await;
        assert!(
            chunked_too_large.starts_with("HTTP/1.1 413"),
            "{chunked_too_large}"
        );
    }

    #[tokio::test]
    async fn serve_once_handles_half_close_utf8_headers_and_oversized_head() {
        let raw = "GET /test?path=%2Ftmp%2Fa&path=%2Ftmp%2Fb HTTP/1.1\r\nX-Okou-Thread-Title: 检查日志\r\n\r\n";
        let response = exchange(raw.as_bytes(), true, |req, _| async move {
            assert_eq!(
                header(req.headers(), "x-okou-thread-title"),
                Some("检查日志")
            );
            assert_eq!(query_param(req.uri(), "path").as_deref(), Some("/tmp/b"));
            json_response(StatusCode::OK, &serde_json::json!({ "ok": true }))
        })
        .await;
        assert!(response.starts_with("HTTP/1.1 200"), "{response}");
        assert!(response.contains("\"ok\":true"), "{response}");

        let big_header = "a".repeat(MAX_HEAD_BYTES + 1024);
        let oversized = format!("GET /test HTTP/1.1\r\nX-Big: {big_header}\r\n\r\n");
        let response = exchange(oversized.as_bytes(), true, |_, _| async {
            empty_response(StatusCode::NO_CONTENT)
        })
        .await;
        assert!(response.starts_with("HTTP/1.1 431"), "{response}");
    }

    #[tokio::test]
    async fn file_response_body_reports_exact_size_and_truncation_error() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("sample.bin");
        tokio::fs::write(&path, b"hello").await.unwrap();

        let file = tokio::fs::File::open(&path).await.unwrap();
        let empty = ResponseBody::file(file, 0);
        assert!(empty.is_end_stream());
        assert_eq!(empty.size_hint().exact(), Some(0));

        // Declare more bytes than exist so polling detects mid-read truncation.
        let file = tokio::fs::File::open(&path).await.unwrap();
        let mut body = ResponseBody::file(file, 10);
        assert_eq!(body.size_hint().exact(), Some(10));
        let first = poll_fn(|cx| Pin::new(&mut body).poll_frame(cx))
            .await
            .unwrap()
            .unwrap()
            .into_data()
            .unwrap();
        assert_eq!(&first[..], b"hello");
        assert_eq!(body.size_hint().exact(), Some(5));

        let err = poll_fn(|cx| Pin::new(&mut body).poll_frame(cx))
            .await
            .unwrap()
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::UnexpectedEof);
    }

    #[tokio::test]
    async fn serve_once_treats_immediate_eof_as_clean_close() {
        let (server_io, mut client_io) = tokio::io::duplex(1024);
        let server = tokio::spawn(serve_once(server_io, |_, _| async {
            panic!("handler must not run on an empty connection")
        }));
        client_io.shutdown().await.unwrap();
        drop(client_io);
        server.await.unwrap().unwrap();
    }
}
