//! Minimal HTTP/1.1 request parsing and response writing. Every connection or
//! tunnel stream carries exactly one request (`Connection: close`).

use std::collections::HashMap;
use std::io;

use serde_json::Value;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

const MAX_HEAD_BYTES: usize = 32 * 1024;
const MAX_HEADERS: usize = 64;

#[derive(Debug, Clone)]
pub struct Request {
    pub method: String,
    pub path: String,
    pub query: HashMap<String, String>,
    headers: Vec<(String, String)>,
}

impl Request {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    pub fn query(&self, name: &str) -> Option<&str> {
        self.query.get(name).map(String::as_str)
    }

    pub fn bearer(&self) -> Option<&str> {
        let (scheme, token) = self.header("authorization")?.split_once(' ')?;
        if !scheme.eq_ignore_ascii_case("bearer") {
            return None;
        }
        let token = token.trim();
        (!token.is_empty()).then_some(token)
    }

    pub fn has_upgrade(&self, protocol: &str) -> bool {
        self.header("upgrade")
            .is_some_and(|value| value.eq_ignore_ascii_case(protocol))
    }
}

/// Reads one request head. Returns the request and any bytes read past the
/// head (the start of the body).
pub async fn read_head<R: AsyncRead + Unpin>(io: &mut R) -> io::Result<Option<(Request, Vec<u8>)>> {
    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 4096];
    loop {
        let read = io.read(&mut chunk).await?;
        if read == 0 {
            return Ok(None);
        }
        buf.extend_from_slice(chunk.get(..read).unwrap_or_default());
        let mut headers = [httparse::EMPTY_HEADER; MAX_HEADERS];
        let mut parsed = httparse::Request::new(&mut headers);
        match parsed.parse(&buf) {
            Ok(httparse::Status::Complete(head_len)) => {
                let method = parsed.method.unwrap_or_default().to_string();
                let target = parsed.path.unwrap_or("/");
                let (path, query) = split_target(target);
                let headers = parsed
                    .headers
                    .iter()
                    .map(|h| {
                        (
                            h.name.to_ascii_lowercase(),
                            String::from_utf8_lossy(h.value).trim().to_string(),
                        )
                    })
                    .collect();
                let rest = buf.get(head_len..).unwrap_or_default().to_vec();
                return Ok(Some((
                    Request {
                        method,
                        path,
                        query,
                        headers,
                    },
                    rest,
                )));
            }
            Ok(httparse::Status::Partial) if buf.len() < MAX_HEAD_BYTES => {}
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "bad request head",
                ));
            }
        }
    }
}

fn split_target(target: &str) -> (String, HashMap<String, String>) {
    let parsed = url::Url::parse(&format!("http://127.0.0.1{target}"));
    match parsed {
        Ok(url) => (
            url.path().to_string(),
            url.query_pairs()
                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                .collect(),
        ),
        Err(_) => (target.to_string(), HashMap::new()),
    }
}

/// Streams a request body framed by `Content-Length` or chunked encoding.
pub struct BodyReader<'a, R> {
    io: &'a mut R,
    buffered: Vec<u8>,
    mode: BodyMode,
}

enum BodyMode {
    Length(u64),
    Chunked { remaining_in_chunk: u64, done: bool },
}

impl<'a, R: AsyncRead + Unpin> BodyReader<'a, R> {
    pub fn new(request: &Request, io: &'a mut R, buffered: Vec<u8>) -> io::Result<Self> {
        let chunked = request
            .header("transfer-encoding")
            .is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));
        let mode = if chunked {
            BodyMode::Chunked {
                remaining_in_chunk: 0,
                done: false,
            }
        } else {
            let len = match request.header("content-length") {
                Some(value) => {
                    if value.is_empty() || !value.bytes().all(|b| b.is_ascii_digit()) {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "bad content-length",
                        ));
                    }
                    value.parse::<u64>().map_err(|_| {
                        io::Error::new(io::ErrorKind::InvalidData, "bad content-length")
                    })?
                }
                None => 0,
            };
            BodyMode::Length(len)
        };
        Ok(Self { io, buffered, mode })
    }

    async fn fill(&mut self) -> io::Result<bool> {
        let mut chunk = vec![0u8; 64 * 1024];
        let read = self.io.read(&mut chunk).await?;
        chunk.truncate(read);
        self.buffered.extend_from_slice(&chunk);
        Ok(read > 0)
    }

    async fn read_line(&mut self) -> io::Result<String> {
        loop {
            if let Some(pos) = self.buffered.windows(2).position(|w| w == b"\r\n") {
                let line: Vec<u8> = self.buffered.drain(..pos + 2).collect();
                return Ok(
                    String::from_utf8_lossy(line.get(..pos).unwrap_or_default()).into_owned()
                );
            }
            if self.buffered.len() > 4096 || !self.fill().await? {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "bad chunk"));
            }
        }
    }

    /// Returns the next body chunk, or `None` at the end of the body.
    pub async fn next_chunk(&mut self) -> io::Result<Option<Vec<u8>>> {
        match self.mode {
            BodyMode::Length(0) => Ok(None),
            BodyMode::Length(remaining) => {
                if self.buffered.is_empty() && !self.fill().await? {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "body truncated",
                    ));
                }
                let take = usize::try_from(remaining)
                    .unwrap_or(usize::MAX)
                    .min(self.buffered.len());
                let out: Vec<u8> = self.buffered.drain(..take).collect();
                self.mode = BodyMode::Length(remaining - out.len() as u64);
                Ok(Some(out))
            }
            BodyMode::Chunked { done: true, .. } => Ok(None),
            BodyMode::Chunked {
                remaining_in_chunk, ..
            } => {
                let mut remaining = remaining_in_chunk;
                if remaining == 0 {
                    let line = self.read_line().await?;
                    let size_text = line.split(';').next().unwrap_or("").trim();
                    if size_text.is_empty() || !size_text.bytes().all(|b| b.is_ascii_hexdigit()) {
                        return Err(io::Error::new(io::ErrorKind::InvalidData, "bad chunk size"));
                    }
                    remaining = u64::from_str_radix(size_text, 16).map_err(|_| {
                        io::Error::new(io::ErrorKind::InvalidData, "bad chunk size")
                    })?;
                    if remaining == 0 {
                        // Trailer section ends with an empty line.
                        while !self.read_line().await?.is_empty() {}
                        self.mode = BodyMode::Chunked {
                            remaining_in_chunk: 0,
                            done: true,
                        };
                        return Ok(None);
                    }
                }
                if self.buffered.is_empty() && !self.fill().await? {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "body truncated",
                    ));
                }
                let take = usize::try_from(remaining)
                    .unwrap_or(usize::MAX)
                    .min(self.buffered.len());
                let out: Vec<u8> = self.buffered.drain(..take).collect();
                remaining -= out.len() as u64;
                if remaining == 0 && !self.read_line().await?.is_empty() {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "bad chunk terminator",
                    ));
                }
                self.mode = BodyMode::Chunked {
                    remaining_in_chunk: remaining,
                    done: false,
                };
                Ok(Some(out))
            }
        }
    }

    pub async fn read_to_end(&mut self, limit: usize) -> io::Result<Vec<u8>> {
        if let BodyMode::Length(len) = self.mode
            && len > limit as u64
        {
            return Err(io::Error::new(
                io::ErrorKind::FileTooLarge,
                "body too large",
            ));
        }
        let mut out = Vec::new();
        while let Some(chunk) = self.next_chunk().await? {
            if out.len().saturating_add(chunk.len()) > limit {
                return Err(io::Error::new(
                    io::ErrorKind::FileTooLarge,
                    "body too large",
                ));
            }
            out.extend_from_slice(&chunk);
        }
        Ok(out)
    }
}

pub fn reason_phrase(status: u16) -> &'static str {
    match status {
        101 => "Switching Protocols",
        200 => "OK",
        204 => "No Content",
        206 => "Partial Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        413 => "Payload Too Large",
        416 => "Range Not Satisfiable",
        _ => "Internal Server Error",
    }
}

pub async fn write_head<W: AsyncWrite + Unpin>(
    io: &mut W,
    status: u16,
    headers: &[(&str, String)],
) -> io::Result<()> {
    let mut head = format!("HTTP/1.1 {status} {}\r\n", reason_phrase(status));
    for (name, value) in headers {
        head.push_str(name);
        head.push_str(": ");
        head.push_str(value);
        head.push_str("\r\n");
    }
    head.push_str("\r\n");
    io.write_all(head.as_bytes()).await
}

pub async fn write_json<W: AsyncWrite + Unpin>(
    io: &mut W,
    status: u16,
    extra_headers: &[(&str, String)],
    body: &Value,
) -> io::Result<()> {
    let bytes = serde_json::to_vec(body).unwrap_or_default();
    let mut headers = vec![
        (
            "Content-Type",
            "application/json; charset=utf-8".to_string(),
        ),
        ("Content-Length", bytes.len().to_string()),
        ("Cache-Control", "no-store".to_string()),
        ("Connection", "close".to_string()),
    ];
    headers.extend(extra_headers.iter().cloned());
    write_head(io, status, &headers).await?;
    io.write_all(&bytes).await?;
    io.flush().await
}

pub async fn write_empty<W: AsyncWrite + Unpin>(io: &mut W, status: u16) -> io::Result<()> {
    write_head(
        io,
        status,
        &[
            ("Content-Length", "0".to_string()),
            ("Connection", "close".to_string()),
        ],
    )
    .await?;
    io.flush().await
}

pub fn error_body(code: &str, message: &str) -> Value {
    serde_json::json!({ "error": { "code": code, "message": message } })
}

pub async fn write_error<W: AsyncWrite + Unpin>(
    io: &mut W,
    status: u16,
    code: &str,
    message: &str,
) -> io::Result<()> {
    write_json(io, status, &[], &error_body(code, message)).await
}

pub async fn write_body_error<W: AsyncWrite + Unpin>(io: &mut W, err: io::Error) -> io::Result<()> {
    match err.kind() {
        io::ErrorKind::FileTooLarge => {
            write_error(io, 413, "bad_request", "Request body too large").await
        }
        io::ErrorKind::InvalidData | io::ErrorKind::UnexpectedEof => {
            write_error(io, 400, "bad_request", &err.to_string()).await
        }
        _ => Err(err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request_with_headers(headers: &[(&str, &str)]) -> Request {
        Request {
            method: "POST".to_string(),
            path: "/test".to_string(),
            query: HashMap::new(),
            headers: headers
                .iter()
                .map(|(k, v)| (k.to_ascii_lowercase(), (*v).to_string()))
                .collect(),
        }
    }

    #[test]
    fn bearer_is_case_insensitive_and_rejects_empty_token() {
        assert_eq!(
            request_with_headers(&[("authorization", "Bearer tok123")]).bearer(),
            Some("tok123")
        );
        assert_eq!(
            request_with_headers(&[("authorization", "bearer   tok456  ")]).bearer(),
            Some("tok456")
        );
        assert_eq!(
            request_with_headers(&[("authorization", "Bearer   ")]).bearer(),
            None
        );
        assert_eq!(
            request_with_headers(&[("authorization", "Bearer")]).bearer(),
            None
        );
        assert_eq!(
            request_with_headers(&[("authorization", "Basic dXNlcjpwYXNz")]).bearer(),
            None
        );
    }

    #[tokio::test]
    async fn chunked_reader_rejects_signed_size_and_non_empty_terminator() {
        let req = request_with_headers(&[("transfer-encoding", "chunked")]);

        let mut empty = tokio::io::empty();
        let mut reader =
            BodyReader::new(&req, &mut empty, b"+5\r\nhello\r\n0\r\n\r\n".to_vec()).unwrap();
        assert_eq!(
            reader.read_to_end(1024).await.unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        let mut empty = tokio::io::empty();
        let mut reader =
            BodyReader::new(&req, &mut empty, b"5\r\nhelloJUNK\r\n0\r\n\r\n".to_vec()).unwrap();
        assert_eq!(
            reader.read_to_end(1024).await.unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        let mut empty = tokio::io::empty();
        let mut reader =
            BodyReader::new(&req, &mut empty, b"5\r\nhello\r\n0\r\n\r\n".to_vec()).unwrap();
        assert_eq!(reader.read_to_end(1024).await.unwrap(), b"hello");
    }

    #[tokio::test]
    async fn read_to_end_enforces_limit_with_file_too_large() {
        let signed_len = request_with_headers(&[("content-length", "+5")]);
        let mut empty = tokio::io::empty();
        assert_eq!(
            BodyReader::new(&signed_len, &mut empty, Vec::new())
                .err()
                .map(|err| err.kind()),
            Some(io::ErrorKind::InvalidData)
        );

        let req = request_with_headers(&[("content-length", "100")]);
        let mut empty = tokio::io::empty();
        let mut reader = BodyReader::new(&req, &mut empty, Vec::new()).unwrap();
        assert_eq!(
            reader.read_to_end(16).await.unwrap_err().kind(),
            io::ErrorKind::FileTooLarge
        );

        let chunked = request_with_headers(&[("transfer-encoding", "chunked")]);
        let mut empty = tokio::io::empty();
        let mut reader = BodyReader::new(
            &chunked,
            &mut empty,
            b"a\r\n0123456789\r\na\r\n0123456789\r\n0\r\n\r\n".to_vec(),
        )
        .unwrap();
        assert_eq!(
            reader.read_to_end(16).await.unwrap_err().kind(),
            io::ErrorKind::FileTooLarge
        );
    }
}
