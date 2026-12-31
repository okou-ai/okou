//! Streaming transfers over an authenticated svc:fs upgrade.

mod block;
mod delta;
mod stream;
pub mod tree;

use std::{
    io,
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use hyper::Version;
use hyper::header::{HeaderName, HeaderValue};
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
};

pub(super) const REUSE: HeaderName = HeaderName::from_static("okou-reuse");
pub(super) const SHA256: HeaderValue = HeaderValue::from_static("sha256");

/// Reuse an existing local file as a whole-file or block delta basis only when
/// both endpoints negotiated `Okou-Reuse: sha256`, the destination is writable
/// and readable, and the adaptive cost gate passes. Sequential-only storage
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

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Offer {
    stamp: Stamp,
    mode: u32,
}

impl Offer {
    fn validate(&self) -> super::Result<()> {
        if self.mode > 0o777 {
            return Err(Error::BadRequest("Invalid file permissions"));
        }
        let _ = self.stamp.modified()?;
        Ok(())
    }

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

/// Existing contents are optional and only need to support sequential reads
/// unless block reuse is negotiated.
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

pub(super) fn open_basis_sync(path: &Path, old: &Stat) -> super::Result<Option<std::fs::File>> {
    use rustix::fs::{CWD, Mode, OFlags, openat};
    match openat(
        CWD,
        path,
        OFlags::RDONLY | OFlags::NONBLOCK | OFlags::NOFOLLOW | OFlags::CLOEXEC,
        Mode::empty(),
    ) {
        Ok(fd) => {
            let file = std::fs::File::from(fd);
            verify_version(old, &file.metadata()?)?;
            Ok(Some(file))
        }
        // A write-only file may still be replaced under normal publication rules.
        Err(rustix::io::Errno::ACCESS | rustix::io::Errno::PERM) => Ok(None),
        Err(err) => Err(err.into()),
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Plan {
    Copy,
    Compare,
    Reuse,
    Skip,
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
    if req.version() != Version::HTTP_11
        || !http::has_upgrade(req.headers(), tree::PROTOCOL)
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
    tree::accept(host, &bytes, peer_reuse, upgrade, on_upgrade)
        .await
        .unwrap_or_else(Error::response)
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
