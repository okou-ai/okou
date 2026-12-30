//! Streaming transfers over an authenticated svc:fs upgrade.

mod block;
mod delta;
mod stream;
pub mod tree;

use std::{
    fs::Metadata,
    io,
    os::unix::fs::MetadataExt,
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use bytes::Bytes;
use http_body_util::{BodyExt, Full, Limited};
use hyper::header::{HeaderName, HeaderValue};
use hyper::{Method, StatusCode, Version};
use hyper_util::rt::TokioIo;
use rustix::fs::Stat;
use serde::{Deserialize, Serialize};

use super::{
    Conflict, Error, Native,
    local::FileVersion,
    native::{self, Destination, FileAttributes, LocalFile, Upload},
};
use crate::node::{
    frame::{self, MAX_HEADER_BYTES},
    http::{self, Request, Response, UpgradeSlot},
    iroh::client::IrohSession,
    ticket::SCOPE_FS,
};

const PROTOCOL: &str = "okou-transfer/1";
const ROUTE: &str = "/v1/fs/transfer";
const COMPARE: HeaderName = HeaderName::from_static("okou-compare");
pub(super) const REUSE: HeaderName = HeaderName::from_static("okou-reuse");
pub(super) const SHA256: HeaderValue = HeaderValue::from_static("sha256");

/// Reuse an existing local file as a random-access delta basis only when both
/// endpoints negotiated `Okou-Reuse: sha256`, the destination is writable and
/// readable, and the adaptive cost gate passes. Sequential-only storage
/// backends (such as Android SAF) omit `Okou-Reuse` and stream full files
/// without scanning existing contents.
pub(super) fn can_reuse_basis(source_size: u64, existing: Option<&Stat>) -> bool {
    let Some(old) = existing else {
        return false;
    };
    old.st_mode & 0o222 != 0
        && old.st_mode & 0o444 != 0
        && delta::eligible(source_size, old.st_size as u64)
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "direction", rename_all = "lowercase", deny_unknown_fields)]
enum Open {
    Upload {
        path: String,
        file: Offer,
    },
    Download {
        path: String,
        existing: Option<Stamp>,
    },
}

// Only a source offers permissions. An existing destination retains its
// access rules, so the quick check needs just its size and modification time.
#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Offer {
    stamp: Stamp,
    mode: u32,
}

impl From<&Metadata> for Offer {
    fn from(meta: &Metadata) -> Self {
        Self {
            stamp: Stamp::from(meta),
            mode: meta.mode() & 0o777,
        }
    }
}

impl Offer {
    fn attributes(&self) -> super::Result<FileAttributes> {
        if self.mode > 0o777 {
            return Err(Error::BadRequest("Invalid file permissions"));
        }
        Ok(FileAttributes {
            modified: self.stamp.modified()?,
            mode: rustix::fs::Mode::from_raw_mode(self.mode as _),
        })
    }
}

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Stamp {
    size: u64,
    mtime: i64,
    mtime_ns: u32,
}

impl From<&Metadata> for Stamp {
    fn from(meta: &Metadata) -> Self {
        Self {
            size: meta.len(),
            mtime: meta.mtime(),
            mtime_ns: meta.mtime_nsec() as u32,
        }
    }
}

impl From<&Stat> for Stamp {
    fn from(meta: &Stat) -> Self {
        Self {
            size: meta.st_size as u64,
            mtime: meta.st_mtime,
            mtime_ns: meta.st_mtime_nsec as u32,
        }
    }
}

impl Stamp {
    fn modified(self) -> super::Result<SystemTime> {
        if self.mtime_ns >= 1_000_000_000 {
            return Err(Error::BadRequest("Invalid modification time"));
        }
        let secs = Duration::from_secs(self.mtime.unsigned_abs());
        let time = if self.mtime < 0 {
            UNIX_EPOCH.checked_sub(secs)
        } else {
            UNIX_EPOCH.checked_add(secs)
        };
        time.and_then(|t| t.checked_add(Duration::from_nanos(self.mtime_ns.into())))
            .ok_or(Error::BadRequest("Modification time out of range"))
    }

    fn plan(self, existing: Option<Self>) -> Plan {
        if Some(self) != existing {
            Plan::Copy
        } else {
            self.on_match()
        }
    }

    fn on_match(self) -> Plan {
        // Whole seconds cannot distinguish successive edits in one tick.
        if self.mtime_ns == 0 {
            Plan::Compare
        } else {
            Plan::Skip
        }
    }
}

/// Existing contents are optional and only need to support sequential reads.
async fn open_basis(path: &Path, old: &Stat) -> super::Result<Option<tokio::fs::File>> {
    match tokio::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .await
    {
        Ok(file) => {
            verify_version(old, &file.metadata().await?)?;
            Ok(Some(file))
        }
        // A write-only file may still be replaced under normal publication rules.
        Err(err) if err.kind() == io::ErrorKind::PermissionDenied => Ok(None),
        Err(err) => Err(err.into()),
    }
}

impl Destination {
    fn comparison_stamp(&self) -> Option<Stamp> {
        let meta = self.existing.as_ref()?;
        let stamp = Stamp::from(meta);
        // A direct copy saves a round trip for small files, but replacing
        // a read-only file would fail even when its contents match.
        if stamp.mtime_ns == 0 && stamp.size <= 4096 && meta.st_mode & 0o222 != 0 {
            return None;
        }
        Some(stamp)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Plan {
    Copy,
    Compare,
    Reuse,
    Skip,
}

impl Plan {
    fn response(self) -> Response {
        match self {
            Self::Skip => http::empty_response(StatusCode::NO_CONTENT),
            Self::Copy => http::upgrade_response(PROTOCOL, &[]),
            Self::Compare => http::upgrade_response(PROTOCOL, &[(COMPARE, SHA256)]),
            Self::Reuse => http::upgrade_response(PROTOCOL, &[(REUSE, SHA256)]),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum TransferMode {
    Copy,
    Compare,
    Reuse,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Outcome {
    Skipped,
    Transferred(u64),
}

#[derive(Debug, thiserror::Error)]
pub enum TransferError {
    #[error("{0}")]
    Rejected(String),
    #[error(transparent)]
    Io(#[from] io::Error),
    #[error("Missing commit receipt. Destination state is unknown")]
    UnknownOutcome,
}

impl From<Error> for TransferError {
    fn from(error: Error) -> Self {
        Self::Rejected(serde_json::Value::Object(error.details().1).to_string())
    }
}

pub(in crate::node) async fn handle(
    mut req: Request,
    upgrade: UpgradeSlot,
    host: Native<'_>,
) -> Response {
    let tree = req.uri().path() == tree::ROUTE;
    let protocol = if tree { tree::PROTOCOL } else { PROTOCOL };
    if req.version() != Version::HTTP_11
        || !http::has_upgrade(req.headers(), protocol)
        || req.uri().query().is_some()
        || super::validate_request(req.method(), req.uri(), req.headers()).is_err()
    {
        return Error::BadRequest("Expected a transfer upgrade without query or conditions")
            .response();
    }
    let peer_reuse = req.headers().get(REUSE) == Some(&SHA256);
    let on_upgrade = hyper::upgrade::on(&mut req);
    let bytes = match http::read_body_limited(req.into_body(), MAX_HEADER_BYTES).await {
        Ok(bytes) => bytes,
        Err(error) => return http::body_error_response(error),
    };
    if tree {
        return tree::accept(host, &bytes, peer_reuse, upgrade, on_upgrade)
            .await
            .unwrap_or_else(Error::response);
    }
    let Ok(open) = serde_json::from_slice(&bytes) else {
        return Error::BadRequest("Invalid transfer request").response();
    };
    accept(host, open, peer_reuse, upgrade, on_upgrade)
        .await
        .unwrap_or_else(Error::response)
}

async fn accept(
    host: Native<'_>,
    open: Open,
    peer_reuse: bool,
    upgrade: UpgradeSlot,
    on_upgrade: hyper::upgrade::OnUpgrade,
) -> super::Result<Response> {
    let resolve = |path| native::resolve(&host.ctx.directories, &super::target_address(path)?);
    match open {
        Open::Upload { path, file } => {
            let attributes = file.attributes()?;
            let dest = Destination::inspect(resolve(path)?).await?;
            let mut plan = file.stamp.plan(dest.comparison_stamp());
            if plan == Plan::Copy
                && peer_reuse
                && can_reuse_basis(file.stamp.size, dest.existing.as_ref())
            {
                plan = Plan::Reuse;
            }
            match plan {
                Plan::Skip => {}
                Plan::Copy => {
                    let stage = dest.stage(Some(host.into())).await?;
                    upgrade.arm(on_upgrade, move |io| async move {
                        stream::receive(io, stage, file.stamp.size, attributes)
                            .await
                            .map_err(io::Error::other)
                    });
                }
                Plan::Reuse => {
                    let old = dest
                        .existing
                        .ok_or(Error::BadRequest("Missing reuse basis"))?;
                    let dest_path = dest.path.clone();
                    let stage = dest.stage(Some(host.into())).await?;
                    upgrade.arm(on_upgrade, move |io| async move {
                        stream::receive_delta(
                            io,
                            dest_path,
                            old,
                            stage,
                            file.stamp.size,
                            attributes,
                        )
                        .await
                        .map(|_| ())
                        .map_err(io::Error::other)
                    });
                }
                Plan::Compare => {
                    let host = host.into();
                    upgrade.arm(on_upgrade, move |io| async move {
                        stream::receive_checked(io, dest, Some(host), file.stamp.size, attributes)
                            .await
                            .map(|_| ())
                            .map_err(io::Error::other)
                    });
                }
            }
            Ok(plan.response())
        }
        Open::Download { path, existing } => {
            if let Some(stamp) = existing {
                stamp.modified()?;
            }
            let path = resolve(path)?;
            let source = LocalFile::open(&path).await?;
            let file = Offer::from(&source.meta);
            let mut plan = file.stamp.plan(existing);
            if plan == Plan::Copy
                && peer_reuse
                && existing.is_some_and(|e| delta::eligible(file.stamp.size, e.size))
            {
                plan = Plan::Reuse;
            }
            if plan != Plan::Skip {
                upgrade.arm(on_upgrade, move |mut io| async move {
                    frame::write_json(&mut io, &file).await?;
                    match plan {
                        Plan::Reuse => stream::send_delta(io, source, &path).await,
                        Plan::Compare => stream::send(io, source, &path, true).await,
                        Plan::Copy => stream::send(io, source, &path, false).await,
                        Plan::Skip => Ok(Outcome::Skipped),
                    }
                    .map(|_| ())
                    .map_err(io::Error::other)
                });
            }
            Ok(plan.response())
        }
    }
}

impl IrohSession {
    async fn open_transfer(
        &self,
        open: Open,
        offer_reuse: bool,
    ) -> Result<Option<(http::UpgradedIo, TransferMode)>, TransferError> {
        let body = serde_json::to_vec(&open).map_err(io::Error::other)?;
        let mut builder = hyper::Request::builder()
            .method(Method::POST)
            .uri(ROUTE)
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", PROTOCOL)
            .header("Content-Type", "application/json");
        if offer_reuse {
            builder = builder.header(REUSE, SHA256);
        }
        let request = builder
            .body(Full::new(Bytes::from(body)))
            .map_err(io::Error::other)?;
        let response = self
            .request(SCOPE_FS, request)
            .await
            .map_err(TransferError::Rejected)?;
        let on_match = match open {
            Open::Upload { file, .. } => file.stamp.on_match(),
            Open::Download { existing, .. } => existing.map_or(Plan::Copy, Stamp::on_match),
        };
        match response.status() {
            StatusCode::NO_CONTENT if on_match == Plan::Skip => Ok(None),
            StatusCode::NO_CONTENT => Err(TransferError::Rejected("Invalid metadata skip".into())),
            StatusCode::SWITCHING_PROTOCOLS if http::has_upgrade(response.headers(), PROTOCOL) => {
                let compare = match response.headers().get(COMPARE) {
                    None => false,
                    Some(value) if value == SHA256 && on_match == Plan::Compare => true,
                    _ => {
                        return Err(TransferError::Rejected(
                            "Invalid transfer comparison".into(),
                        ));
                    }
                };
                let reuse = match response.headers().get(REUSE) {
                    None => false,
                    Some(value) if value == SHA256 && offer_reuse => true,
                    _ => {
                        return Err(TransferError::Rejected("Invalid transfer reuse".into()));
                    }
                };
                if compare && reuse {
                    return Err(TransferError::Rejected(
                        "Conflicting transfer comparison and reuse".into(),
                    ));
                }
                let mode = if compare {
                    TransferMode::Compare
                } else if reuse {
                    TransferMode::Reuse
                } else {
                    TransferMode::Copy
                };
                let io = hyper::upgrade::on(response)
                    .await
                    .map_err(io::Error::other)?;
                Ok(Some((TokioIo::new(io), mode)))
            }
            status => {
                let body = Limited::new(response.into_body(), MAX_HEADER_BYTES)
                    .collect()
                    .await
                    .map_err(io::Error::other)?
                    .to_bytes();
                Err(TransferError::Rejected(format!(
                    "HTTP {status}: {}",
                    String::from_utf8_lossy(&body)
                )))
            }
        }
    }

    /// Copy one local file to an exact remote destination under the session's file grant.
    pub async fn upload_file(&self, local: &Path, remote: &str) -> Result<Outcome, TransferError> {
        let source = LocalFile::open(local).await?;
        let offer_reuse = source.meta.len() >= delta::MIN_DELTA_BYTES;
        let open = Open::Upload {
            path: remote.to_owned(),
            file: Offer::from(&source.meta),
        };
        let Some((io, mode)) = self.open_transfer(open, offer_reuse).await? else {
            verify(local, &source.meta).await?;
            return Ok(Outcome::Skipped);
        };
        match mode {
            TransferMode::Copy => stream::send(io, source, local, false).await,
            TransferMode::Compare => stream::send(io, source, local, true).await,
            TransferMode::Reuse => stream::send_delta(io, source, local).await,
        }
    }

    /// Download to a local file using the same publication rules as the host.
    pub async fn download_file(
        &self,
        remote: &str,
        local: &Path,
    ) -> Result<Outcome, TransferError> {
        // absolute() removes a final "/." and file_name() ignores a trailing slash.
        // Neither spelling may turn a directory address into a file replacement.
        let raw = local.as_os_str().as_encoded_bytes();
        if local.file_name().is_none() || raw.ends_with(b"/") || raw.ends_with(b"/.") {
            return Err(Error::BadRequest("Expected a file name").into());
        }
        let dest = Destination::inspect(std::path::absolute(local)?).await?;
        let existing = dest.comparison_stamp();
        let offer_reuse = dest.existing.as_ref().is_some_and(|old| {
            old.st_mode & 0o222 != 0
                && old.st_mode & 0o444 != 0
                && old.st_size as u64 >= delta::MIN_DELTA_BYTES
        });
        let open = Open::Download {
            path: remote.to_owned(),
            existing,
        };
        let Some((mut io, mode)) = self.open_transfer(open, offer_reuse).await? else {
            let old = dest
                .existing
                .ok_or(Error::BadRequest("Cannot skip a missing destination"))?;
            verify_version(&old, &tokio::fs::symlink_metadata(&dest.path).await?)?;
            return Ok(Outcome::Skipped);
        };
        let file: Offer = frame::read_json(&mut io).await?;
        let attributes = file.attributes()?;
        match mode {
            TransferMode::Compare => {
                if file.stamp.plan(existing) != Plan::Compare {
                    return Err(Error::BadRequest("Mismatched comparison metadata").into());
                }
                stream::receive_checked(io, dest, None, file.stamp.size, attributes).await
            }
            TransferMode::Reuse => {
                if file.stamp.plan(existing) != Plan::Copy
                    || !can_reuse_basis(file.stamp.size, dest.existing.as_ref())
                {
                    return Err(Error::BadRequest("Mismatched reuse metadata").into());
                }
                let old = dest
                    .existing
                    .ok_or(Error::BadRequest("Missing reuse basis"))?;
                let dest_path = dest.path.clone();
                let stage = match dest.stage(None).await {
                    Ok(stage) => stage,
                    Err(err) => {
                        let _ =
                            delta::write_signature_failure(&mut io, err.details().1.into()).await;
                        return Err(err.into());
                    }
                };
                stream::receive_delta(io, dest_path, old, stage, file.stamp.size, attributes).await
            }
            TransferMode::Copy => {
                let stage = dest.stage(None).await?;
                stream::receive(io, stage, file.stamp.size, attributes).await?;
                Ok(Outcome::Transferred(file.stamp.size))
            }
        }
    }
}

async fn verify(path: &Path, before: &Metadata) -> super::Result<()> {
    verify_version(before, &tokio::fs::metadata(path).await?)
}

fn verify_version(
    before: impl Into<FileVersion>,
    current: impl Into<FileVersion>,
) -> super::Result<()> {
    if current.into() != before.into() {
        return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
    }
    Ok(())
}
