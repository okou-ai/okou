//! HTTP routing for the node port and tunnel `svc:*` streams.

use std::io;
use std::path::PathBuf;
use std::sync::Arc;

use hyper::header::{self, HeaderValue};
use hyper::{HeaderMap, Method, StatusCode};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncSeekExt, AsyncWrite, AsyncWriteExt};

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::{NodeContext, Workspace};
use crate::node::http::{self, BodyError, Request, Response, ResponseBody, UpgradeSlot};
use crate::node::resources::Resources;
use crate::node::session::LinkKind;
use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES, TicketClaims};
use crate::node::{exec, link_ws};

const MAX_JSON_BODY_BYTES: usize = 1024 * 1024;

pub async fn serve<S>(io: S, ctx: Arc<NodeContext>) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    http::serve_once(io, move |req, upgrade| async move {
        if req.uri().path() == "/v2/tunnel" {
            return link_ws::prepare(req, upgrade, ctx);
        }
        route(req, upgrade, ctx, None).await
    })
    .await
}

pub(super) async fn serve_tunnel<S>(
    io: S,
    ctx: Arc<NodeContext>,
    scope: &'static str,
    link: LinkKind,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    http::serve_once(io, move |req, upgrade| async move {
        route(req, upgrade, ctx, Some((scope, link))).await
    })
    .await
}

async fn route(
    req: Request,
    upgrade: UpgradeSlot,
    ctx: Arc<NodeContext>,
    target: Option<(&'static str, LinkKind)>,
) -> Response {
    let path = req.uri().path().to_string();
    let method = req.method().clone();
    let scope = match path.as_str() {
        p if p == "/v1/meta" || p.starts_with("/v1/meta/") => SCOPE_META,
        p if p.starts_with("/v1/fs/") => SCOPE_FS,
        "/v1/resources" if target.is_some() => SCOPE_RESOURCES,
        "/v1/exec" => SCOPE_EXEC,
        _ => return http::error_response(StatusCode::NOT_FOUND, "not_found", "Not found"),
    };
    if let Some((target_scope, _)) = &target
        && *target_scope != scope
    {
        return http::error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            "Route is not served by this target",
        );
    }
    let claims = match authorize(&ctx, req.headers(), scope).await {
        Ok(claims) => claims,
        Err((status, code, message)) => return http::error_response(status, code, message),
    };
    let link_allowed = match &target {
        Some((_, link)) => link.accepts(&claims),
        None => LinkKind::Loopback.accepts(&claims),
    };
    if !link_allowed {
        return http::error_response(
            StatusCode::FORBIDDEN,
            "policy_denied",
            "Ticket belongs to another link",
        );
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
        (&Method::GET, "/v1/resources") if let Some((_, link)) = target => {
            let stream = http::header(req.headers(), "accept") == Some("text/event-stream");
            Resources::handle(ctx, link, stream).await
        }
        (&Method::GET, "/v1/meta") => meta(&ctx),
        (&Method::PUT, "/v1/meta/workspaces") => put_workspaces(&ctx, req).await,
        (&Method::GET, "/v1/fs/list") => fs_list(&ctx, &req).await,
        (&Method::GET, "/v1/fs/search") => fs_search(&ctx, &req).await,
        (&Method::GET, "/v1/fs/read") => fs_read(&req).await,
        (&Method::PUT, "/v1/fs/write") => fs_write(req, labels).await,
        (&Method::POST, "/v1/exec") => exec::handle(req, upgrade, &ctx, &claims, labels).await,
        _ => http::error_response(
            StatusCode::METHOD_NOT_ALLOWED,
            "bad_request",
            "Method not allowed",
        ),
    }
}

async fn authorize(
    ctx: &NodeContext,
    headers: &HeaderMap,
    scope: &str,
) -> Result<TicketClaims, (StatusCode, &'static str, &'static str)> {
    let Some(ticket) = http::bearer(headers) else {
        return Err((StatusCode::UNAUTHORIZED, "unauthorized", "Missing ticket"));
    };
    let claims = ctx.verify_ticket(ticket).await.map_err(|_| {
        (
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "Ticket is invalid or expired",
        )
    })?;
    if !claims.allows(scope) {
        return Err((
            StatusCode::FORBIDDEN,
            "policy_denied",
            "Ticket scope does not allow this service",
        ));
    }
    Ok(claims)
}

fn meta(ctx: &NodeContext) -> Response {
    let state = ctx.state();
    let body = json!({
        "nodeId": state.node_id,
        "kind": ctx.kind.as_str(),
        "os": std::env::consts::OS,
        "arch": std::env::consts::ARCH,
        "versions": { "node": ctx.node_version, "desktop": ctx.desktop_version },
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

pub(crate) fn directory_error_status(code: &str) -> u16 {
    match code {
        "permission_denied" => 403,
        "invalid_arguments" => 404,
        _ => 500,
    }
}

async fn fs_list(ctx: &NodeContext, req: &Request) -> Response {
    let directories = ctx.directories.clone();
    let path = http::query_param(req.uri(), "path");
    let result = tokio::task::spawn_blocking(move || directories.list(path.as_deref())).await;
    match result {
        Ok(Ok(listing)) => http::json_response(StatusCode::OK, &listing),
        Ok(Err(err)) => {
            let status = StatusCode::from_u16(directory_error_status(&err.code))
                .unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            http::error_response(status, &err.code, &err.message)
        }
        Err(_) => http::error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal",
            "Directory listing failed",
        ),
    }
}

async fn fs_search(ctx: &NodeContext, req: &Request) -> Response {
    let Some(root) = http::query_param(req.uri(), "workspace").and_then(|raw| absolute_path(&raw))
    else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "workspace must be an absolute path",
        );
    };
    if !root.is_dir() {
        return http::error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            "Workspace does not exist",
        );
    }
    let limit = http::query_param(req.uri(), "limit")
        .and_then(|l| l.parse::<usize>().ok())
        .unwrap_or(30);
    let query = http::query_param(req.uri(), "q").unwrap_or_default();
    let result = ctx.fs_index.search(&root, &query, limit).await;
    http::json_response(
        StatusCode::OK,
        &serde_json::to_value(result).unwrap_or(Value::Null),
    )
}

/// Accepts an absolute request path. An authorized device grants access to its
/// whole file system, so there is no root to enforce.
fn absolute_path(raw: &str) -> Option<PathBuf> {
    (raw.starts_with('/') && !raw.contains('\0')).then(|| PathBuf::from(raw))
}

fn parse_range(header: &str, size: u64) -> Option<(u64, u64)> {
    let spec = header.trim().strip_prefix("bytes=")?;
    if spec.contains(',') {
        return None;
    }
    let (start, end) = spec.split_once('-')?;
    let (start, end) = match (start.trim(), end.trim()) {
        ("", suffix) => {
            let len: u64 = suffix.parse().ok()?;
            (size.saturating_sub(len), size.checked_sub(1)?)
        }
        (start, "") => (start.parse().ok()?, size.checked_sub(1)?),
        (start, end) => (
            start.parse().ok()?,
            end.parse::<u64>().ok()?.min(size.checked_sub(1)?),
        ),
    };
    (start <= end && end < size).then_some((start, end))
}

async fn fs_read(req: &Request) -> Response {
    let Some(path) = http::query_param(req.uri(), "path").and_then(|raw| absolute_path(&raw))
    else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "path must be an absolute path",
        );
    };
    let mut open = tokio::fs::OpenOptions::new();
    open.read(true).custom_flags(libc::O_NONBLOCK);
    let mut file = match open.open(&path).await {
        Ok(file) => file,
        Err(err) => return io_error_response(&err),
    };
    let meta = match file.metadata().await {
        Ok(meta) => meta,
        Err(err) => return io_error_response(&err),
    };
    if !meta.is_file() {
        return http::error_response(StatusCode::BAD_REQUEST, "bad_request", "Path is not a file");
    }
    let size = meta.len();
    let (status, start, len, content_range) = match req.headers().get(header::RANGE) {
        Some(range) => match std::str::from_utf8(range.as_bytes())
            .ok()
            .and_then(|value| parse_range(value, size))
        {
            Some((start, end)) => (
                StatusCode::PARTIAL_CONTENT,
                start,
                end - start + 1,
                Some(format!("bytes {start}-{end}/{size}")),
            ),
            None => {
                let mut response = http::empty_response(StatusCode::RANGE_NOT_SATISFIABLE);
                if let Ok(value) = HeaderValue::from_str(&format!("bytes */{size}")) {
                    response.headers_mut().insert(header::CONTENT_RANGE, value);
                }
                return response;
            }
        },
        None => (StatusCode::OK, 0, size, None),
    };
    if start > 0
        && let Err(err) = file.seek(io::SeekFrom::Start(start)).await
    {
        return io_error_response(&err);
    }
    let mut response = http::response_with_body(status, ResponseBody::file(file, len));
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/octet-stream"),
    );
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    if let Some(range) = content_range
        && let Ok(value) = HeaderValue::from_str(&range)
    {
        headers.insert(header::CONTENT_RANGE, value);
    }
    response
}

fn io_error_response(err: &io::Error) -> Response {
    match err.kind() {
        io::ErrorKind::NotFound => {
            http::error_response(StatusCode::NOT_FOUND, "not_found", "File does not exist")
        }
        io::ErrorKind::PermissionDenied => http::error_response(
            StatusCode::FORBIDDEN,
            "permission_denied",
            "Permission denied",
        ),
        _ => http::error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal",
            &err.to_string(),
        ),
    }
}

async fn fs_write(req: Request, labels: ActivityLabels) -> Response {
    let Some(path) = http::query_param(req.uri(), "path").and_then(|raw| absolute_path(&raw))
    else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "path must be an absolute path",
        );
    };
    let (Some(parent), Some(name)) = (path.parent(), path.file_name()) else {
        return http::error_response(
            StatusCode::BAD_REQUEST,
            "bad_request",
            "path must name a file",
        );
    };
    if !parent.is_dir() {
        return http::error_response(
            StatusCode::NOT_FOUND,
            "not_found",
            "Parent directory does not exist",
        );
    }
    let temp = parent.join(format!(
        ".{}.okou-tmp-{}",
        name.to_string_lossy(),
        uuid::Uuid::new_v4()
    ));
    enum WriteError {
        Body(BodyError),
        Fs(io::Error),
    }

    let started_at = now_iso8601();
    let mut body = req.into_body();
    let outcome = async {
        let (file, temp) = tokio::task::spawn_blocking(move || {
            let file = std::fs::File::create_new(&temp)?;
            Ok::<_, io::Error>((file, tempfile::TempPath::try_from_path(temp)?))
        })
        .await
        .map_err(|err| WriteError::Fs(err.into()))?
        .map_err(WriteError::Fs)?;
        let mut file = tokio::fs::File::from_std(file);
        let mut written: u64 = 0;
        while let Some(chunk) = http::next_body_chunk(&mut body)
            .await
            .map_err(WriteError::Body)?
        {
            file.write_all(&chunk).await.map_err(WriteError::Fs)?;
            written += chunk.len() as u64;
        }
        file.sync_all().await.map_err(WriteError::Fs)?;
        drop(file);
        tokio::fs::rename(&temp, &path)
            .await
            .map_err(WriteError::Fs)?;
        Ok::<u64, WriteError>(written)
    }
    .await;
    match outcome {
        Ok(written) => {
            append_activity_record(&PipeActivityRecord {
                id: uuid::Uuid::new_v4().to_string(),
                kind: "upload",
                status: "succeeded",
                reason: labels.reason,
                thread_id: labels.thread_id,
                thread_title: labels.thread_title,
                destination: Some(path.display().to_string()),
                bytes_transferred: Some(written),
                started_at,
                finished_at: Some(now_iso8601()),
                ..Default::default()
            });
            http::empty_response(StatusCode::NO_CONTENT)
        }
        Err(WriteError::Body(err)) => http::body_error_response(err),
        Err(WriteError::Fs(err)) => io_error_response(&err),
    }
}

#[cfg(test)]
mod tests {
    use super::parse_range;

    #[test]
    fn parses_single_byte_ranges() {
        assert_eq!(parse_range("bytes=0-9", 100), Some((0, 9)));
        assert_eq!(parse_range("bytes=90-", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=-10", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=95-200", 100), Some((95, 99)));
        assert_eq!(parse_range("bytes=100-", 100), None);
        assert_eq!(parse_range("bytes=0-1,4-5", 100), None);
    }
}
