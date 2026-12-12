//! N2: remove — the retired Swift loopback endpoints (`/ping`, `/directories`,
//! `/files/search`) served with the same Origin allowlist, CORS, and
//! `localToken` authentication.
//!
//! Serves clients on the legacy transports: web tabs and CLIs from before the
//! node tunnel, and current ones while the `nodeTunnel` switch is off for
//! their account. Gates (docs/fallback.md section 7): the `nodeTunnel` switch
//! is on for everyone and removed; old app -> API: the web client floor
//! excludes pre-tunnel builds; old runner/sandbox: pre-tunnel CLI instances
//! have drained.

use std::io;
use std::path::Path;

use serde_json::{Value, json};
use tokio::io::{AsyncWrite, AsyncWriteExt};

use crate::node::context::NodeContext;
use crate::node::http::{self, Request};
use crate::node::services::directory_error_status;

pub fn is_allowed_origin(origin: &str) -> bool {
    let Ok(url) = url::Url::parse(origin) else {
        return false;
    };
    let Some(host) = url.host_str().map(str::to_ascii_lowercase) else {
        return false;
    };
    match url.scheme() {
        "https" => {
            host == "app.okou.ai"
                || host == "okou.ai"
                || host.ends_with(".okou.ai")
                || host.ends_with(".vm0.ai")
                || host.ends_with(".vm0.dev")
        }
        "http" => host == "localhost" || host == "127.0.0.1",
        _ => false,
    }
}

pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |diff, (x, y)| diff | (x ^ y)) == 0
}

fn cors_headers(origin: &str) -> Vec<(&'static str, String)> {
    vec![
        ("Access-Control-Allow-Origin", origin.to_string()),
        ("Access-Control-Allow-Private-Network", "true".to_string()),
        ("Vary", "Origin".to_string()),
    ]
}

async fn respond<S: AsyncWrite + Unpin>(
    io: &mut S,
    status: u16,
    origin: Option<&str>,
    body: Value,
) -> io::Result<()> {
    let headers = origin.map(cors_headers).unwrap_or_default();
    http::write_json(io, status, &headers, &body).await
}

pub async fn serve<S: AsyncWrite + Unpin>(
    mut io: S,
    request: &Request,
    ctx: &NodeContext,
) -> io::Result<()> {
    let Some(origin) = request.header("origin").filter(|o| is_allowed_origin(o)) else {
        return respond(&mut io, 403, None, json!({ "error": "origin_forbidden" })).await;
    };
    if request.method == "OPTIONS" {
        http::write_head(
            &mut io,
            204,
            &[
                ("Access-Control-Allow-Origin", origin.to_string()),
                ("Access-Control-Allow-Methods", "GET, OPTIONS".to_string()),
                (
                    "Access-Control-Allow-Headers",
                    "Authorization, Content-Type".to_string(),
                ),
                ("Access-Control-Allow-Private-Network", "true".to_string()),
                ("Access-Control-Max-Age", "600".to_string()),
                ("Vary", "Origin".to_string()),
                ("Connection", "close".to_string()),
            ],
        )
        .await?;
        return io.flush().await;
    }
    if request.method != "GET" {
        return respond(
            &mut io,
            405,
            Some(origin),
            json!({ "error": "method_not_allowed" }),
        )
        .await;
    }
    let state = ctx.state();
    let authorized = match (state.local_token.as_deref(), request.bearer()) {
        (Some(expected), Some(provided)) => constant_time_eq(provided, expected),
        _ => false,
    };
    if !authorized {
        return respond(
            &mut io,
            401,
            Some(origin),
            json!({ "error": "unauthorized" }),
        )
        .await;
    }

    match request.path.as_str() {
        "/ping" => {
            let body = json!({
                "hostId": state.node_id,
                "appVersion": ctx.desktop_version.clone().unwrap_or_else(|| ctx.node_version.clone()),
            });
            respond(&mut io, 200, Some(origin), body).await
        }
        "/directories" => {
            let directories = ctx.directories.clone();
            let path = request.query("path").map(str::to_string);
            match tokio::task::spawn_blocking(move || directories.list(path.as_deref())).await {
                Ok(Ok(listing)) => respond(&mut io, 200, Some(origin), listing).await,
                Ok(Err(err)) => {
                    let status = directory_error_status(&err.code);
                    let body = json!({ "error": { "code": err.code, "message": err.message } });
                    respond(&mut io, status, Some(origin), body).await
                }
                Err(_) => {
                    let body = json!({ "error": { "code": "failed", "message": "Unable to list directory" } });
                    respond(&mut io, 500, Some(origin), body).await
                }
            }
        }
        "/files/search" => {
            let Some(workspace_id) = request.query("workspaceId").filter(|id| !id.is_empty())
            else {
                return respond(
                    &mut io,
                    400,
                    Some(origin),
                    json!({ "error": "missing_workspace_id" }),
                )
                .await;
            };
            let Some(workspace) = state.workspaces.iter().find(|w| w.id == workspace_id) else {
                return respond(
                    &mut io,
                    404,
                    Some(origin),
                    json!({ "error": "workspace_not_found" }),
                )
                .await;
            };
            let limit = request
                .query("limit")
                .and_then(|l| l.parse::<usize>().ok())
                .unwrap_or(30);
            let result = ctx
                .fs_index
                .search(
                    Path::new(&workspace.path),
                    request.query("q").unwrap_or(""),
                    limit,
                )
                .await;
            respond(
                &mut io,
                200,
                Some(origin),
                serde_json::to_value(result).unwrap_or(Value::Null),
            )
            .await
        }
        _ => respond(&mut io, 404, Some(origin), json!({ "error": "not_found" })).await,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_the_desktop_origin_allowlist() {
        for allowed in [
            "https://app.okou.ai",
            "https://okou.ai",
            "https://pr-1-app.okou.ai",
            "https://x.vm0.ai",
            "https://x.vm0.dev",
            "http://localhost:3000",
            "http://127.0.0.1:5173",
        ] {
            assert!(is_allowed_origin(allowed), "{allowed}");
        }
        for denied in [
            "https://evil.com",
            "http://app.okou.ai",
            "https://okou.ai.evil.com",
            "null",
            "file://",
        ] {
            assert!(!is_allowed_origin(denied), "{denied}");
        }
    }

    #[test]
    fn compares_tokens_in_constant_time() {
        assert!(constant_time_eq("abc", "abc"));
        assert!(!constant_time_eq("abc", "abd"));
        assert!(!constant_time_eq("abc", "abcd"));
    }
}
