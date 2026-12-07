use std::time::Duration;

use http_body_util::BodyExt;
use hyper::body::Incoming;
use hyper::header::{CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_TYPE, TRANSFER_ENCODING, UPGRADE};
use hyper::{Method, Request, StatusCode};

pub(super) enum ContentEncodingPolicy {
    UnencodedOnly,
    AllowGzip,
}

pub(super) fn has_empty_body(request: &Request<Incoming>) -> bool {
    !request.headers().contains_key(TRANSFER_ENCODING)
        && request
            .headers()
            .get(CONTENT_LENGTH)
            .is_none_or(|value| value == "0")
}

pub(super) fn validate_empty_control_request(
    request: &Request<Incoming>,
    method: Method,
) -> Result<(), StatusCode> {
    if request.method() != method {
        return Err(StatusCode::METHOD_NOT_ALLOWED);
    }
    if request.headers().contains_key(UPGRADE) || !has_empty_body(request) {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(())
}

/// Return whether the request body is gzip encoded.
pub(super) fn validate_json_control_request(
    request: &Request<Incoming>,
    encoding_policy: ContentEncodingPolicy,
    max_bytes: usize,
) -> Result<bool, StatusCode> {
    if request.method() != Method::POST {
        return Err(StatusCode::METHOD_NOT_ALLOWED);
    }
    let headers = request.headers();
    if headers.contains_key(UPGRADE)
        || headers
            .get(CONTENT_TYPE)
            .is_none_or(|value| value != "application/json")
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut encodings = headers.get_all(CONTENT_ENCODING).iter();
    let gzip = match (encodings.next(), encodings.next()) {
        (None, None) => false,
        (Some(value), None)
            if matches!(encoding_policy, ContentEncodingPolicy::AllowGzip)
                && value.as_bytes().eq_ignore_ascii_case(b"gzip") =>
        {
            true
        }
        _ => return Err(StatusCode::BAD_REQUEST),
    };
    if headers
        .get(CONTENT_LENGTH)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.parse::<u64>().ok())
        .is_some_and(|length| length > max_bytes as u64)
    {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }
    Ok(gzip)
}

pub(super) async fn read_json_body(
    mut body: Incoming,
    max_bytes: usize,
    timeout: Duration,
    mut on_data: impl FnMut(),
) -> Result<Vec<u8>, StatusCode> {
    tokio::time::timeout(timeout, async {
        let mut bytes = Vec::new();
        while let Some(frame) = body.frame().await {
            let data = frame
                .map_err(|_| StatusCode::BAD_REQUEST)?
                .into_data()
                .map_err(|_| StatusCode::BAD_REQUEST)?;
            if bytes.len().saturating_add(data.len()) > max_bytes {
                return Err(StatusCode::PAYLOAD_TOO_LARGE);
            }
            if !data.is_empty() {
                on_data();
            }
            bytes.extend_from_slice(&data);
        }
        Ok(bytes)
    })
    .await
    .map_err(|_| StatusCode::REQUEST_TIMEOUT)?
}
