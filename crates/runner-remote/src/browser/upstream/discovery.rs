//! The one redirect-free HTTP/1.1 request used to discover a provider WebSocket.

use std::fmt::Write as _;

use serde::Deserialize;
use tokio::io::{
    AsyncBufRead, AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader,
};
use zeroize::Zeroizing;

use super::ProviderUrl;

const HEADER_LIMIT: usize = 16 * 1024;
const BODY_LIMIT: usize = 64 * 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Version {
    web_socket_debugger_url: String,
}

pub(super) async fn websocket_url(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    endpoint: &ProviderUrl,
) -> Result<Zeroizing<String>, ()> {
    // Pre-size past host duplication and fixed headers so the Zeroizing buffer
    // never reallocates and leaves the request query string in freed memory.
    let mut request = Zeroizing::new(String::with_capacity(
        endpoint.url.as_str().len() + endpoint.host.len() + 160,
    ));
    let path = endpoint.url.path();
    let path = path.strip_suffix('/').unwrap_or(path);
    write!(request, "GET {path}/json/version").map_err(|_| ())?;
    if let Some(query) = endpoint.url.query() {
        write!(request, "?{query}").map_err(|_| ())?;
    }
    write!(request, " HTTP/1.1\r\nHost: {}", endpoint.host).map_err(|_| ())?;
    if endpoint.port != 443 {
        write!(request, ":{}", endpoint.port).map_err(|_| ())?;
    }
    request.push_str(
        "\r\nAccept: application/json\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n",
    );
    stream.write_all(request.as_bytes()).await.map_err(|_| ())?;
    stream.flush().await.map_err(|_| ())?;
    let body = read_body(&mut BufReader::new(stream)).await?;
    let version: Version = serde_json::from_slice(&body).map_err(|_| ())?;
    Ok(Zeroizing::new(version.web_socket_debugger_url))
}

enum Framing {
    Length(usize),
    Chunked,
    Eof,
}

async fn read_body(reader: &mut (impl AsyncBufRead + Unpin)) -> Result<Zeroizing<Vec<u8>>, ()> {
    let mut line = Zeroizing::new(Vec::with_capacity(HEADER_LIMIT));
    let framing = response_head(reader, &mut line).await?;
    let mut body = Zeroizing::new(Vec::with_capacity(BODY_LIMIT));
    match framing {
        Framing::Length(size) => append_exact(reader, &mut body, size).await?,
        Framing::Chunked => read_chunks(reader, &mut line, &mut body).await?,
        Framing::Eof => loop {
            let available = reader.fill_buf().await.map_err(|_| ())?;
            if available.is_empty() {
                break;
            }
            let count = available.len();
            if count > BODY_LIMIT - body.len() {
                return Err(());
            }
            body.extend_from_slice(available);
            reader.consume(count);
        },
    }
    Ok(body)
}

async fn response_head(
    reader: &mut (impl AsyncBufRead + Unpin),
    line: &mut Vec<u8>,
) -> Result<Framing, ()> {
    let mut budget = HEADER_LIMIT;
    let status = read_line(reader, line, &mut budget).await?;
    let mut status = status.splitn(3, |&byte| byte == b' ');
    if !matches!(status.next(), Some(b"HTTP/1.0" | b"HTTP/1.1")) || status.next() != Some(b"200") {
        return Err(());
    }
    let mut length = None;
    let mut chunked = false;
    loop {
        let header = read_line(reader, line, &mut budget).await?;
        if header.is_empty() {
            break;
        }
        let (name, value) = header_fields(header)?;
        if name.eq_ignore_ascii_case(b"content-length") {
            if length.is_some() || chunked {
                return Err(());
            }
            length = Some(size_field(value, 10)?);
        } else if name.eq_ignore_ascii_case(b"transfer-encoding") {
            if length.is_some() || chunked || !value.eq_ignore_ascii_case(b"chunked") {
                return Err(());
            }
            chunked = true;
        }
    }
    Ok(if chunked {
        Framing::Chunked
    } else if let Some(length) = length {
        Framing::Length(length)
    } else {
        Framing::Eof
    })
}

async fn read_chunks(
    reader: &mut (impl AsyncBufRead + Unpin),
    line: &mut Vec<u8>,
    body: &mut Vec<u8>,
) -> Result<(), ()> {
    let mut budget = BODY_LIMIT;
    loop {
        let header = read_line(reader, line, &mut budget).await?;
        let size = header.split(|&byte| byte == b';').next().ok_or(())?;
        let size = size_field(size.trim_ascii_end(), 16)?;
        if size == 0 {
            break;
        }
        append_exact(reader, body, size).await?;
        let mut delimiter = [0; 2];
        reader.read_exact(&mut delimiter).await.map_err(|_| ())?;
        if delimiter != *b"\r\n" {
            return Err(());
        }
    }
    loop {
        let trailer = read_line(reader, line, &mut budget).await?;
        if trailer.is_empty() {
            return Ok(());
        }
        let (name, _) = header_fields(trailer)?;
        if name.eq_ignore_ascii_case(b"content-length")
            || name.eq_ignore_ascii_case(b"transfer-encoding")
        {
            return Err(());
        }
    }
}

fn size_field(value: &[u8], radix: u32) -> Result<usize, ()> {
    let valid_digit = |byte: &u8| match radix {
        16 => byte.is_ascii_hexdigit(),
        _ => byte.is_ascii_digit(),
    };
    if value.is_empty() || !value.iter().all(valid_digit) {
        return Err(());
    }
    usize::from_str_radix(std::str::from_utf8(value).map_err(|_| ())?, radix)
        .ok()
        .filter(|&size| size <= BODY_LIMIT)
        .ok_or(())
}

fn header_fields(line: &[u8]) -> Result<(&[u8], &[u8]), ()> {
    let mut fields = line.splitn(2, |&byte| byte == b':');
    let name = fields.next().ok_or(())?;
    let value = fields.next().ok_or(())?;
    if name.is_empty()
        || !name
            .iter()
            .all(|&byte| byte.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&byte))
    {
        return Err(());
    }
    Ok((name, value.trim_ascii()))
}

async fn append_exact(
    reader: &mut (impl AsyncRead + Unpin),
    body: &mut Vec<u8>,
    len: usize,
) -> Result<(), ()> {
    if len > BODY_LIMIT - body.len() {
        return Err(());
    }
    let offset = body.len();
    body.resize(offset + len, 0);
    reader
        .read_exact(body.get_mut(offset..).ok_or(())?)
        .await
        .map_err(|_| ())?;
    Ok(())
}

async fn read_line<'a>(
    reader: &mut (impl AsyncBufRead + Unpin),
    line: &'a mut Vec<u8>,
    budget: &mut usize,
) -> Result<&'a [u8], ()> {
    line.clear();
    loop {
        let available = reader.fill_buf().await.map_err(|_| ())?;
        if available.is_empty() {
            return Err(());
        }
        let newline = available.iter().position(|&byte| byte == b'\n');
        let count = newline.map_or(available.len(), |index| index + 1);
        if count > *budget || count > line.capacity() - line.len() {
            return Err(());
        }
        line.extend_from_slice(available.get(..count).ok_or(())?);
        *budget -= count;
        reader.consume(count);
        if newline.is_some() {
            let line = line.strip_suffix(b"\r\n").ok_or(())?;
            if line
                .iter()
                .any(|&byte| byte.is_ascii_control() && byte != b'\t')
            {
                return Err(());
            }
            return Ok(line);
        }
    }
}
