//! HTTP and HTTP/1.0 SSE endpoints served under `svc:local-agent`.

use std::io;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use hyper::header::{self, HeaderValue};
use hyper::{Method, StatusCode, Version};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::mpsc;

use crate::node::context::NodeContext;
use crate::node::http::{self, Request, Response, ResponseBody};

use super::{
    ApprovalDecision, ApprovalVerdict, Hub, ResolveError, SessionLookupError, read_session_messages,
};

const MAX_APPROVAL_BODY_BYTES: usize = 64 * 1024;
const SSE_KEEPALIVE_SECS: u64 = 15;
const DEFAULT_MESSAGES_LIMIT: usize = 20;
const MAX_MESSAGES_LIMIT: usize = 100;

#[derive(Deserialize)]
struct ApprovalRequestBody {
    decision: ApprovalVerdict,
    #[serde(default)]
    message: Option<String>,
}

async fn refresh_hooks_health(hub: &Hub) {
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    if let Ok(home) = crate::config::home_dir() {
        let fresh = super::hooks::inspect_hooks(&home).await;
        hub.set_hooks_health(fresh.health);
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    let _ = hub;
}

pub(crate) async fn handle(ctx: Arc<NodeContext>, req: Request) -> Response {
    let method = req.method().clone();
    let path = req.uri().path().to_string();
    let query = req.uri().query().unwrap_or("").to_string();
    let stream = http::header(req.headers(), "accept") == Some("text/event-stream");

    match (&method, path.as_str()) {
        (&Method::GET, "/v1/local-agent/summary") => {
            refresh_hooks_health(&ctx.local_agent).await;
            serve_stream_or_json(ctx.local_agent.clone(), stream, move |hub| {
                serde_json::to_value(hub.summary_snapshot()).unwrap_or(Value::Null)
            })
            .await
        }
        (&Method::GET, "/v1/local-agent/sessions") => {
            let Some(target) = query_param(&query, "path") else {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "Missing path query parameter",
                );
            };
            refresh_hooks_health(&ctx.local_agent).await;
            // Held by the stream so blocking approvals know somebody can answer.
            let viewer = stream.then(|| ctx.local_agent.watch(&target));
            serve_stream_or_json(ctx.local_agent.clone(), stream, move |hub| {
                let _viewer = &viewer;
                serde_json::to_value(hub.sessions_snapshot(&target)).unwrap_or(Value::Null)
            })
            .await
        }
        (&Method::GET, p)
            if p.starts_with("/v1/local-agent/sessions/") && p.ends_with("/messages") =>
        {
            let raw_id = p
                .strip_prefix("/v1/local-agent/sessions/")
                .and_then(|rest| rest.strip_suffix("/messages"))
                .unwrap_or("");
            if raw_id.is_empty() || raw_id.contains('/') {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "Invalid session id",
                );
            }
            let Some(session_ref) = percent_decode_segment(raw_id)
                .filter(|decoded| !decoded.is_empty() && !decoded.contains('/'))
            else {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "Invalid session id",
                );
            };
            let limit = match query_param(&query, "limit") {
                None => DEFAULT_MESSAGES_LIMIT,
                Some(raw) => match raw.parse::<usize>() {
                    Ok(n) if (1..=MAX_MESSAGES_LIMIT).contains(&n) => n,
                    _ => {
                        return http::error_response(
                            StatusCode::BAD_REQUEST,
                            "bad_request",
                            "limit must be an integer between 1 and 100",
                        );
                    }
                },
            };
            let target = match ctx.local_agent.lookup_session(&session_ref) {
                Ok(target) => target,
                Err(SessionLookupError::NotFound) => {
                    return http::error_response(
                        StatusCode::NOT_FOUND,
                        "not_found",
                        "Session not found",
                    );
                }
                Err(SessionLookupError::Ambiguous) => {
                    return http::error_response(
                        StatusCode::CONFLICT,
                        "ambiguous_session",
                        "Multiple sessions match this id; pass the full <harness>:<sessionId> key",
                    );
                }
            };
            let home = crate::config::home_dir().ok();
            match tokio::task::spawn_blocking(move || {
                read_session_messages(&target, limit, home.as_deref())
            })
            .await
            {
                Ok(snapshot) => http::json_response(
                    StatusCode::OK,
                    &serde_json::to_value(snapshot).unwrap_or(Value::Null),
                ),
                Err(_) => http::error_response(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "internal",
                    "Failed to read session transcript",
                ),
            }
        }
        (&Method::GET, "/v1/local-agent/hooks") => {
            refresh_hooks_health(&ctx.local_agent).await;
            http::json_response(
                StatusCode::OK,
                &serde_json::to_value(ctx.local_agent.hooks_health()).unwrap_or(Value::Null),
            )
        }
        (&Method::POST, p) if p.starts_with("/v1/local-agent/approvals/") => {
            let id = p.trim_start_matches("/v1/local-agent/approvals/");
            if id.is_empty() || id.contains('/') {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "Invalid approval id",
                );
            }
            let body = match http::read_body_limited(req.into_body(), MAX_APPROVAL_BODY_BYTES).await
            {
                Ok(bytes) => bytes,
                Err(err) => return http::body_error_response(err),
            };
            let Ok(parsed) = serde_json::from_slice::<ApprovalRequestBody>(&body) else {
                return http::error_response(
                    StatusCode::BAD_REQUEST,
                    "bad_request",
                    "Invalid approval body",
                );
            };
            let decision = match parsed.decision {
                ApprovalVerdict::Allow => ApprovalDecision::allow(),
                ApprovalVerdict::Deny => ApprovalDecision::deny(parsed.message),
            };
            match ctx.local_agent.resolve_approval(id, decision) {
                Ok(()) => http::json_response(StatusCode::OK, &json!({ "status": "applied" })),
                Err(ResolveError::AlreadyResolved(outcome)) => http::json_response(
                    StatusCode::CONFLICT,
                    &json!({ "code": "already_resolved", "outcome": outcome }),
                ),
                Err(ResolveError::NotFound) => {
                    http::error_response(StatusCode::NOT_FOUND, "not_found", "Approval not found")
                }
            }
        }
        _ => http::error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            "Unknown local-agent route",
        ),
    }
}

async fn serve_stream_or_json<F>(hub: Arc<Hub>, stream: bool, snapshot: F) -> Response
where
    F: Fn(&Hub) -> Value + Send + Sync + 'static,
{
    if !stream {
        return http::json_response(StatusCode::OK, &snapshot(&hub));
    }
    let (tx, rx) = mpsc::channel::<io::Result<Bytes>>(4);
    let mut rev_rx = hub.subscribe();
    tokio::spawn(async move {
        let mut last = Value::Null;
        loop {
            let value = snapshot(&hub);
            let frame = if value != last {
                let bytes = Bytes::from(format!("data: {value}\n\n"));
                last = value;
                bytes
            } else {
                Bytes::from_static(b": keepalive\n\n")
            };
            if tx.send(Ok(frame)).await.is_err() {
                return;
            }
            tokio::select! {
                () = tx.closed() => return,
                changed = rev_rx.changed() => {
                    if changed.is_err() {
                        return;
                    }
                }
                () = tokio::time::sleep(Duration::from_secs(SSE_KEEPALIVE_SECS)) => {}
            }
        }
    });
    // Match `resources.rs`: HTTP/1.0 close-delimited SSE framing preserves raw
    // events across tunnel clients without chunked encoding overhead.
    let mut response = http::response_with_body(StatusCode::OK, ResponseBody::stream(rx));
    *response.version_mut() = Version::HTTP_10;
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/event-stream"),
    );
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

fn query_param(query: &str, name: &str) -> Option<String> {
    url::form_urlencoded::parse(query.as_bytes())
        .find(|(k, _)| k == name)
        .map(|(_, v)| v.into_owned())
}

fn percent_decode_segment(raw: &str) -> Option<String> {
    let mut out = Vec::with_capacity(raw.len());
    let mut bytes = raw.bytes();
    while let Some(b) = bytes.next() {
        if b == b'%' {
            let hi = hex_nibble(bytes.next()?)?;
            let lo = hex_nibble(bytes.next()?)?;
            out.push((hi << 4) | lo);
        } else {
            out.push(b);
        }
    }
    String::from_utf8(out).ok()
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}
