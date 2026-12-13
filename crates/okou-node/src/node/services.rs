//! HTTP routing for the node port and tunnel `svc:*` streams.

use std::io;
use std::path::PathBuf;
use std::sync::Arc;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt};

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::{NodeContext, Workspace};
use crate::node::http::{self, BodyReader, Request};
use crate::node::session::LinkKind;
use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, SCOPE_RESOURCES, TicketClaims};
use crate::node::{exec, link_ws};

const MAX_JSON_BODY_BYTES: usize = 1024 * 1024;
const READ_CHUNK_BYTES: usize = 64 * 1024;

pub async fn serve<S>(mut io: S, ctx: Arc<NodeContext>) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let Some((request, rest)) = http::read_head(&mut io).await? else {
        return Ok(());
    };
    let path = request.path.clone();

    if path == "/v2/tunnel" {
        return link_ws::accept(io, request, ctx).await;
    }
    route(io, ctx, None, request, rest).await
}

pub(super) async fn serve_tunnel(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin + Send),
    ctx: Arc<NodeContext>,
    scope: &'static str,
    link: &LinkKind,
) -> io::Result<()> {
    let Some((request, rest)) = http::read_head(io).await? else {
        return Ok(());
    };
    route(io, ctx, Some((scope, link)), request, rest).await
}

async fn route<S: AsyncRead + AsyncWrite + Unpin + Send>(
    mut io: S,
    ctx: Arc<NodeContext>,
    target: Option<(&str, &LinkKind)>,
    request: Request,
    rest: Vec<u8>,
) -> io::Result<()> {
    let path = request.path.clone();
    let method = request.method.clone();
    let scope = match path.as_str() {
        p if p == "/v1/meta" || p.starts_with("/v1/meta/") => SCOPE_META,
        p if p.starts_with("/v1/fs/") => SCOPE_FS,
        "/v1/resources" if target.is_some() => SCOPE_RESOURCES,
        "/v1/exec" => SCOPE_EXEC,
        _ => return http::write_error(&mut io, 404, "not_found", "Not found").await,
    };
    if let Some((target, _)) = target
        && target != scope
    {
        return http::write_error(
            &mut io,
            404,
            "not_found",
            "Route is not served by this target",
        )
        .await;
    }
    let claims = match authorize(&ctx, &request, scope).await {
        Ok(claims) => claims,
        Err((status, code, message)) => {
            return http::write_error(&mut io, status, code, message).await;
        }
    };
    let link_allowed = match target {
        Some((_, link)) => link.accepts(&claims),
        None => LinkKind::Loopback.accepts(&claims),
    };
    if !link_allowed {
        return http::write_error(
            &mut io,
            403,
            "policy_denied",
            "Ticket belongs to another link",
        )
        .await;
    }
    let labels = ActivityLabels::new(
        request.header("x-okou-reason"),
        request.header("x-okou-thread-id"),
        request.header("x-okou-thread-title"),
    );
    if let Some(ref reason) = labels.reason {
        tracing::info!(%path, %method, %reason, traceparent = request.header("traceparent").unwrap_or(""), "Node service request");
    }

    match (method.as_str(), path.as_str()) {
        ("GET", "/v1/resources") if let Some((_, link)) = target => {
            ctx.resources
                .serve(
                    &mut io,
                    link,
                    request.header("accept") == Some("text/event-stream"),
                )
                .await
        }
        ("GET", "/v1/meta") => meta(&mut io, &ctx).await,
        ("PUT", "/v1/meta/workspaces") => put_workspaces(&mut io, &ctx, &request, rest).await,
        ("GET", "/v1/fs/list") => fs_list(&mut io, &ctx, &request).await,
        ("GET", "/v1/fs/search") => fs_search(&mut io, &ctx, &request).await,
        ("GET", "/v1/fs/read") => fs_read(&mut io, &request).await,
        ("PUT", "/v1/fs/write") => fs_write(&mut io, &request, rest, labels).await,
        ("POST", "/v1/exec") => exec::serve(io, &ctx, request, rest, &claims, labels).await,
        _ => http::write_error(&mut io, 405, "bad_request", "Method not allowed").await,
    }
}

async fn authorize(
    ctx: &NodeContext,
    request: &Request,
    scope: &str,
) -> Result<TicketClaims, (u16, &'static str, &'static str)> {
    let Some(ticket) = request.bearer() else {
        return Err((401, "unauthorized", "Missing ticket"));
    };
    let claims = ctx
        .verify_ticket(ticket)
        .await
        .map_err(|_| (401, "unauthorized", "Ticket is invalid or expired"))?;
    if !claims.allows(scope) {
        return Err((
            403,
            "policy_denied",
            "Ticket scope does not allow this service",
        ));
    }
    Ok(claims)
}

async fn meta<S: AsyncWrite + Unpin>(io: &mut S, ctx: &NodeContext) -> io::Result<()> {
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
    http::write_json(io, 200, &[], &body).await
}

#[derive(Deserialize)]
struct WorkspacesBody {
    workspaces: Vec<Workspace>,
}

async fn put_workspaces<S: AsyncRead + AsyncWrite + Unpin>(
    io: &mut S,
    ctx: &NodeContext,
    request: &Request,
    rest: Vec<u8>,
) -> io::Result<()> {
    let body = match BodyReader::new(request, io, rest) {
        Ok(mut reader) => match reader.read_to_end(MAX_JSON_BODY_BYTES).await {
            Ok(body) => body,
            Err(err) => return http::write_body_error(io, err).await,
        },
        Err(err) => return http::write_body_error(io, err).await,
    };
    let Ok(parsed) = serde_json::from_slice::<WorkspacesBody>(&body) else {
        return http::write_error(io, 400, "bad_request", "Invalid workspaces body").await;
    };
    ctx.update_state(|state| state.workspaces = parsed.workspaces);
    http::write_empty(io, 204).await
}

pub(crate) fn directory_error_status(code: &str) -> u16 {
    match code {
        "permission_denied" => 403,
        "invalid_arguments" => 404,
        _ => 500,
    }
}

async fn fs_list<S: AsyncWrite + Unpin>(
    io: &mut S,
    ctx: &NodeContext,
    request: &Request,
) -> io::Result<()> {
    let directories = ctx.directories.clone();
    let path = request.query("path").map(str::to_string);
    let result = tokio::task::spawn_blocking(move || directories.list(path.as_deref())).await;
    match result {
        Ok(Ok(listing)) => http::write_json(io, 200, &[], &listing).await,
        Ok(Err(err)) => {
            let status = directory_error_status(&err.code);
            http::write_error(io, status, &err.code, &err.message).await
        }
        Err(_) => http::write_error(io, 500, "internal", "Directory listing failed").await,
    }
}

async fn fs_search<S: AsyncWrite + Unpin>(
    io: &mut S,
    ctx: &NodeContext,
    request: &Request,
) -> io::Result<()> {
    let Some(root) = request.query("workspace").and_then(absolute_path) else {
        return http::write_error(io, 400, "bad_request", "workspace must be an absolute path")
            .await;
    };
    if !root.is_dir() {
        return http::write_error(io, 404, "not_found", "Workspace does not exist").await;
    }
    let limit = request
        .query("limit")
        .and_then(|l| l.parse::<usize>().ok())
        .unwrap_or(30);
    let result = ctx
        .fs_index
        .search(&root, request.query("q").unwrap_or(""), limit)
        .await;
    http::write_json(
        io,
        200,
        &[],
        &serde_json::to_value(result).unwrap_or(Value::Null),
    )
    .await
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

async fn fs_read<S: AsyncWrite + Unpin>(io: &mut S, request: &Request) -> io::Result<()> {
    let Some(path) = request.query("path").and_then(absolute_path) else {
        return http::write_error(io, 400, "bad_request", "path must be an absolute path").await;
    };
    let mut open = tokio::fs::OpenOptions::new();
    open.read(true).custom_flags(libc::O_NONBLOCK);
    let mut file = match open.open(&path).await {
        Ok(file) => file,
        Err(err) => return write_io_error(io, &err).await,
    };
    let meta = file.metadata().await?;
    if !meta.is_file() {
        return http::write_error(io, 400, "bad_request", "Path is not a file").await;
    }
    let size = meta.len();
    let (status, start, len, mut headers) = match request.header("range") {
        Some(range) => match parse_range(range, size) {
            Some((start, end)) => (
                206,
                start,
                end - start + 1,
                vec![("Content-Range", format!("bytes {start}-{end}/{size}"))],
            ),
            None => {
                http::write_head(
                    io,
                    416,
                    &[
                        ("Content-Range", format!("bytes */{size}")),
                        ("Content-Length", "0".to_string()),
                        ("Connection", "close".to_string()),
                    ],
                )
                .await?;
                return io.flush().await;
            }
        },
        None => (200, 0, size, Vec::new()),
    };
    headers.extend([
        ("Content-Type", "application/octet-stream".to_string()),
        ("Content-Length", len.to_string()),
        ("Accept-Ranges", "bytes".to_string()),
        ("Connection", "close".to_string()),
    ]);
    http::write_head(io, status, &headers).await?;
    file.seek(io::SeekFrom::Start(start)).await?;
    let mut remaining = len;
    let mut buf = vec![0u8; READ_CHUNK_BYTES];
    while remaining > 0 {
        let want = usize::try_from(remaining)
            .unwrap_or(READ_CHUNK_BYTES)
            .min(READ_CHUNK_BYTES);
        let read = file.read(buf.get_mut(..want).unwrap_or_default()).await?;
        if read == 0 {
            break;
        }
        io.write_all(buf.get(..read).unwrap_or_default()).await?;
        remaining -= read as u64;
    }
    io.flush().await
}

async fn write_io_error<S: AsyncWrite + Unpin>(io: &mut S, err: &io::Error) -> io::Result<()> {
    match err.kind() {
        io::ErrorKind::NotFound => {
            http::write_error(io, 404, "not_found", "File does not exist").await
        }
        io::ErrorKind::PermissionDenied => {
            http::write_error(io, 403, "permission_denied", "Permission denied").await
        }
        _ => http::write_error(io, 500, "internal", &err.to_string()).await,
    }
}

async fn fs_write<S: AsyncRead + AsyncWrite + Unpin>(
    io: &mut S,
    request: &Request,
    rest: Vec<u8>,
    labels: ActivityLabels,
) -> io::Result<()> {
    let Some(path) = request.query("path").and_then(absolute_path) else {
        return http::write_error(io, 400, "bad_request", "path must be an absolute path").await;
    };
    let (Some(parent), Some(name)) = (path.parent(), path.file_name()) else {
        return http::write_error(io, 400, "bad_request", "path must name a file").await;
    };
    if !parent.is_dir() {
        return http::write_error(io, 404, "not_found", "Parent directory does not exist").await;
    }
    let temp = parent.join(format!(
        ".{}.okou-tmp-{}",
        name.to_string_lossy(),
        uuid::Uuid::new_v4()
    ));
    enum WriteError {
        Body(io::Error),
        Fs(io::Error),
    }

    let started_at = now_iso8601();
    let outcome = async {
        let mut body = BodyReader::new(request, io, rest).map_err(WriteError::Body)?;
        let (file, temp) = tokio::task::spawn_blocking(move || {
            let file = std::fs::File::create_new(&temp)?;
            Ok::<_, io::Error>((file, tempfile::TempPath::try_from_path(temp)?))
        })
        .await
        .map_err(|err| WriteError::Fs(err.into()))?
        .map_err(WriteError::Fs)?;
        let mut file = tokio::fs::File::from_std(file);
        let mut written: u64 = 0;
        while let Some(chunk) = body.next_chunk().await.map_err(WriteError::Body)? {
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
            http::write_empty(io, 204).await
        }
        Err(WriteError::Body(err)) => http::write_body_error(io, err).await,
        Err(WriteError::Fs(err)) => write_io_error(io, &err).await,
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
