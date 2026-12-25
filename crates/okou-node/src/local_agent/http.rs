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

use super::{ApprovalDecision, ApprovalVerdict, Hub, ResolveError};

const MAX_APPROVAL_BODY_BYTES: usize = 64 * 1024;
const SSE_KEEPALIVE_SECS: u64 = 15;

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
