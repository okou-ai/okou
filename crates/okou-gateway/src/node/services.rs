//! HTTP routing for the node port and tunnel `svc:*` streams.

use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt};

use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::{NodeContext, Workspace};
use crate::node::http::{self, BodyReader, Request};
use crate::node::ticket::{SCOPE_EXEC, SCOPE_FS, SCOPE_META, TicketClaims};
use crate::node::{exec, legacy, link_ws};

const MAX_JSON_BODY_BYTES: usize = 1024 * 1024;
const READ_CHUNK_BYTES: usize = 64 * 1024;

/// Where a request arrived from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Via {
    /// A TCP connection on the node port (local caller).
    Direct,
    /// A tunnel stream opened with this `svc:*` target.
    Tunnel(&'static str),
}

pub async fn serve<S>(mut io: S, ctx: Arc<NodeContext>, via: Via) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let Some((request, rest)) = http::read_head(&mut io).await? else {
        return Ok(());
    };
    let path = request.path.clone();
    let method = request.method.clone();

    if via == Via::Direct {
        if path == "/v1/tunnel" {
            return link_ws::accept(io, request, ctx).await;
        }
        // N2: remove — legacy Swift loopback endpoints. Clients and removal
        // gates are stated in `legacy.rs`.
        if matches!(path.as_str(), "/ping" | "/directories" | "/files/search") {
            return legacy::serve(io, &request, &ctx).await;
        }
    }

    let scope = match path.as_str() {
        p if p == "/v1/meta" || p.starts_with("/v1/meta/") => SCOPE_META,
        p if p.starts_with("/v1/fs/") => SCOPE_FS,
        "/v1/exec" => SCOPE_EXEC,
        _ => return http::write_error(&mut io, 404, "not_found", "Not found").await,
    };
    if let Via::Tunnel(target) = via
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
    let labels = ActivityLabels::new(
        request.header("x-okou-reason"),
        request.header("x-okou-thread-id"),
        request.header("x-okou-thread-title"),
    );
    if let Some(ref reason) = labels.reason {
        tracing::info!(%path, %method, %reason, traceparent = request.header("traceparent").unwrap_or(""), "Node service request");
    }

    match (method.as_str(), path.as_str()) {
        ("GET", "/v1/meta") => meta(&mut io, &ctx).await,
        ("PUT", "/v1/meta/workspaces") => put_workspaces(&mut io, &ctx, &request, rest).await,
        ("GET", "/v1/fs/list") => fs_list(&mut io, &ctx, &request).await,
        ("GET", "/v1/fs/search") => fs_search(&mut io, &ctx, &request).await,
        ("GET", "/v1/fs/read") => fs_read(&mut io, &ctx, &request).await,
        ("PUT", "/v1/fs/write") => fs_write(&mut io, &ctx, &request, rest, labels).await,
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
    let body = BodyReader::new(request, io, rest)?
        .read_to_end(MAX_JSON_BODY_BYTES)
        .await?;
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
    let Some(workspace) = request.query("workspace").filter(|w| w.starts_with('/')) else {
        return http::write_error(io, 400, "bad_request", "workspace must be an absolute path")
            .await;
    };
    let Some(root) = checked_path(ctx, workspace) else {
        return http::write_error(
            io,
            403,
            "permission_denied",
            "Path is outside the allowed root",
        )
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

/// Resolves an absolute request path, enforcing the optional `fs_root` boundary.
/// With a root, the caller gets the resolved path that passed the check: a raw
/// `<symlink>/..` names one directory to the OS and another to code that
/// removes `..` lexically, so the path that is used must be the checked one.
fn checked_path(ctx: &NodeContext, raw: &str) -> Option<PathBuf> {
    if !raw.starts_with('/') || raw.contains('\0') {
        return None;
    }
    let path = PathBuf::from(raw);
    let Some(root) = &ctx.fs_root else {
        return Some(path);
    };
    let root = std::fs::canonicalize(root).ok()?;
    let resolved = std::fs::canonicalize(&path)
        .or_else(|_| {
            let parent = path.parent().unwrap_or(Path::new("/"));
            std::fs::canonicalize(parent).map(|p| p.join(path.file_name().unwrap_or_default()))
        })
        .ok()?;
    resolved.starts_with(&root).then_some(resolved)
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

async fn fs_read<S: AsyncWrite + Unpin>(
    io: &mut S,
    ctx: &NodeContext,
    request: &Request,
) -> io::Result<()> {
    let Some(path) = request.query("path").and_then(|p| checked_path(ctx, p)) else {
        return http::write_error(
            io,
            400,
            "bad_request",
            "path must be an absolute path inside the allowed root",
        )
        .await;
    };
    let mut file = match tokio::fs::File::open(&path).await {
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
                return http::write_head(
                    io,
                    416,
                    &[
                        ("Content-Range", format!("bytes */{size}")),
                        ("Content-Length", "0".to_string()),
                        ("Connection", "close".to_string()),
                    ],
                )
                .await;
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
    ctx: &NodeContext,
    request: &Request,
    rest: Vec<u8>,
    labels: ActivityLabels,
) -> io::Result<()> {
    let Some(path) = request.query("path").and_then(|p| checked_path(ctx, p)) else {
        return http::write_error(
            io,
            400,
            "bad_request",
            "path must be an absolute path inside the allowed root",
        )
        .await;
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
    let started_at = now_iso8601();
    let outcome = async {
        let mut file = tokio::fs::File::create(&temp).await?;
        let mut body = BodyReader::new(request, io, rest)?;
        let mut written: u64 = 0;
        while let Some(chunk) = body.next_chunk().await? {
            file.write_all(&chunk).await?;
            written += chunk.len() as u64;
        }
        file.sync_all().await?;
        drop(file);
        tokio::fs::rename(&temp, &path).await?;
        Ok::<u64, io::Error>(written)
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
        Err(err) => {
            let _ = tokio::fs::remove_file(&temp).await;
            write_io_error(io, &err).await
        }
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
