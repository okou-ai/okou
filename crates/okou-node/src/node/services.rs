//! HTTP routing for tunnel `svc:*` streams.

use std::io;
use std::sync::Arc;

use hyper::{Method, StatusCode};
use serde::Deserialize;
use serde_json::json;
use tokio::io::{AsyncRead, AsyncWrite};

use crate::activity_log::ActivityLabels;
use crate::node::context::{NodeContext, Workspace};
use crate::node::exec;
use crate::node::http::{self, Request, Response, UpgradeSlot};
use crate::node::resources::Resources;
use crate::node::session::LinkKind;
use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES};

const MAX_JSON_BODY_BYTES: usize = 1024 * 1024;

pub(super) async fn serve_tunnel<S>(
    io: S,
    ctx: Arc<NodeContext>,
    scope: &'static str,
    link: LinkKind,
    ticket_exp: u64,
    peer: exec::Peer,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    http::serve_once(io, move |req, upgrade| async move {
        route(req, upgrade, ctx, scope, link, ticket_exp, peer).await
    })
    .await
}

async fn route(
    req: Request,
    upgrade: UpgradeSlot,
    ctx: Arc<NodeContext>,
    target_scope: &str,
    link: LinkKind,
    ticket_exp: u64,
    peer: exec::Peer,
) -> Response {
    let path = req.uri().path().to_string();
    let method = req.method().clone();
    let scope = match path.as_str() {
        p if p == "/v1/meta" || p.starts_with("/v1/meta/") => SCOPE_META,
        p if p.starts_with("/v1/fs/") => SCOPE_FS,
        "/v1/resources" => SCOPE_RESOURCES,
        "/v1/exec" => SCOPE_EXEC,
        _ => return http::error_response(StatusCode::NOT_FOUND, "not_found", "Not found"),
    };
    if target_scope != scope {
        return http::error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            "Route is not served by this target",
        );
    }
    // The authenticated stream carries exactly one request. A client cannot
    // reserve streams before expiry and send new commands on them afterwards.
    if ctx.now_unix() >= ticket_exp {
        return http::error_response(StatusCode::UNAUTHORIZED, "unauthorized", "Ticket expired");
    }
    let reason = http::header_lossy(req.headers(), "x-okou-reason");
    let thread_id = http::header_lossy(req.headers(), "x-okou-thread-id");
    let thread_title = http::header_lossy(req.headers(), "x-okou-thread-title");
    let labels = ActivityLabels::new(
        reason.as_deref(),
        thread_id.as_deref(),
        thread_title.as_deref(),
    );
    if let Some(ref reason) = labels.reason {
        tracing::info!(
            %path,
            %method,
            %reason,
            traceparent = http::header(req.headers(), "traceparent").unwrap_or(""),
            "Node service request"
        );
    }

    match (&method, path.as_str()) {
        (&Method::GET, "/v1/resources") => {
            let stream = http::header(req.headers(), "accept") == Some("text/event-stream");
            Resources::handle(ctx, link, stream).await
        }
        (&Method::GET, "/v1/meta") => meta(&ctx),
        (&Method::PUT, "/v1/meta/workspaces") => put_workspaces(&ctx, req).await,
        #[cfg(not(target_os = "android"))]
        (
            &Method::GET,
            "/v1/fs/git/summary" | "/v1/fs/git/status" | "/v1/fs/git/diff" | "/v1/fs/git/file",
        ) => super::git::read(&ctx, &req).await,
        #[cfg(not(target_os = "android"))]
        (&Method::POST, "/v1/fs/transfer" | super::files::transfer::tree::ROUTE)
            if super::files::supports_transfer(ctx.kind) =>
        {
            super::files::transfer::handle(req, upgrade, super::files::Native { ctx: &ctx, labels })
                .await
        }
        #[cfg(not(target_os = "android"))]
        _ if scope == SCOPE_FS => {
            super::files::handle(req, super::files::Native { ctx: &ctx, labels }).await
        }
        (&Method::POST, "/v1/exec") => exec::handle(req, upgrade, &ctx, peer, labels).await,
        _ => http::error_response(
            StatusCode::METHOD_NOT_ALLOWED,
            "bad_request",
            "Method not allowed",
        ),
    }
}

fn meta(ctx: &NodeContext) -> Response {
    let state = ctx.state();
    let body = json!({
        "nodeId": state.node_id,
        "kind": ctx.kind.as_str(),
        "os": std::env::consts::OS,
        "arch": std::env::consts::ARCH,
        "versions": { "node": ctx.node_version(), "desktop": ctx.desktop_version },
        "services": ctx.services(),
        "permissions": state.permissions,
        "workspaces": state.workspaces,
    });
    http::json_response(StatusCode::OK, &body)
}

#[derive(Deserialize)]
struct WorkspacesBody {
    workspaces: Vec<Workspace>,
}

async fn put_workspaces(ctx: &NodeContext, req: Request) -> Response {
    let body = match http::read_body_limited(req.into_body(), MAX_JSON_BODY_BYTES).await {
        Ok(body) => body,
        Err(err) => return http::body_error_response(err),
    };
    let Ok(parsed) = serde_json::from_slice::<WorkspacesBody>(&body) else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "Invalid workspaces body",
        );
    };
    ctx.update_state(|state| state.workspaces = parsed.workspaces);
    http::empty_response(StatusCode::NO_CONTENT)
}
