//! Streaming transfers over an authenticated svc:fs upgrade.

mod block;
pub mod delta;
mod stream;
#[cfg(not(target_os = "android"))]
pub mod tree;
pub mod wire;

use std::{
    io,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use hyper::Version;
use hyper::header::{HeaderName, HeaderValue};
#[cfg(not(target_os = "android"))]
use rustix::fs::Stat;
use serde::{Deserialize, Serialize};
use std::path::Path;

use super::{Conflict, Error, local::FileVersion};
#[cfg(not(target_os = "android"))]
use super::{
    Native,
    native::{self, Destination, FileAttributes, LocalFile, Upload},
};
use crate::node::{
    frame::{self, MAX_HEADER_BYTES},
    http::{self, Request, Response},
};

pub const REUSE: HeaderName = HeaderName::from_static("okou-reuse");
pub const SHA256: HeaderValue = HeaderValue::from_static("sha256");

/// The same destination metadata comes from a native stat or the Android provider.
#[derive(Clone, Copy, Deserialize)]
pub struct ExistingFile {
    #[serde(flatten)]
    pub version: FileVersion,
    pub readable: bool,
    pub writable: bool,
    #[serde(rename = "singleLink")]
    pub single_link: bool,
}

#[cfg(not(target_os = "android"))]
impl From<&Stat> for ExistingFile {
    fn from(meta: &Stat) -> Self {
        Self {
            version: FileVersion::from(meta),
            readable: meta.st_mode & 0o444 != 0,
            writable: meta.st_mode & 0o222 != 0,
            single_link: meta.st_nlink == 1,
        }
    }
}

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Offer {
    pub stamp: Stamp,
    pub mode: u32,
}

impl Offer {
    pub fn validate(&self) -> super::Result<()> {
        if self.mode > 0o777 {
            return Err(Error::BadRequest("Invalid file permissions"));
        }
        let _ = self.stamp.modified()?;
        Ok(())
    }

    #[cfg(not(target_os = "android"))]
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
pub struct Stamp {
    pub size: u64,
    pub mtime: i64,
    pub mtime_ns: u32,
}

#[cfg(not(target_os = "android"))]
impl From<&Stat> for Stamp {
    fn from(meta: &Stat) -> Self {
        Self {
            size: meta.st_size as u64,
            mtime: meta.st_mtime,
            mtime_ns: meta.st_mtime_nsec as u32,
        }
    }
}

impl From<&super::local::FileVersion> for Stamp {
    fn from(version: &super::local::FileVersion) -> Self {
        Self {
            size: version.size,
            mtime: version.mtime,
            mtime_ns: version.mtime_ns as u32,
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
#[cfg(not(target_os = "android"))]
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

pub fn open_basis_sync(
    path: &Path,
    old: impl Into<FileVersion>,
) -> super::Result<Option<std::fs::File>> {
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

/// Publish a verified identity match under a provider-pinned parent.
pub fn touch_basis(
    path: &Path,
    expected: &FileVersion,
    seconds: i64,
    nanos: u32,
) -> super::Result<()> {
    let modified = Stamp {
        size: expected.size,
        mtime: seconds,
        mtime_ns: nanos,
    }
    .modified()?;
    super::local::update_tree_mtime(rustix::fs::CWD, path, expected, modified)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Plan {
    Copy,
    Compare,
    Reuse,
    Skip,
}

impl Plan {
    pub fn for_file(source: Stamp, existing: Option<ExistingFile>, reuse: bool) -> Self {
        let Some(old) = existing else {
            return Self::Copy;
        };
        match source.plan(Some(Stamp::from(&old.version))) {
            // A write-only destination cannot use a digest. Avoid a full source scan.
            Self::Compare if !old.readable => Self::Copy,
            Self::Copy
                if reuse && old.readable && delta::eligible(source.size, old.version.size) =>
            {
                Self::Reuse
            }
            plan => plan,
        }
    }

    /// Comparison is only requested for equal sizes. A mismatch rules out whole-file
    /// reuse, but a readable basis can still supply blocks for a larger file.
    pub fn after_comparison(
        size: u64,
        local: Option<[u8; 32]>,
        expected: [u8; 32],
        reuse: bool,
    ) -> Self {
        match local {
            Some(hash) if hash == expected => Self::Skip,
            Some(_) if reuse && size >= delta::MIN_DELTA_BYTES && delta::eligible(size, size) => {
                Self::Reuse
            }
            _ => Self::Copy,
        }
    }

    pub fn needs_digest(self, stamp: Stamp) -> super::Result<bool> {
        match self {
            Self::Copy | Self::Reuse => Ok(false),
            plan if plan == stamp.on_match() => Ok(plan == Self::Compare),
            _ => Err(Error::BadRequest("Invalid tree comparison")),
        }
    }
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

/// Validate the HTTP envelope and exact remote address before touching storage.
pub async fn open(
    mut req: Request,
) -> Result<(wire::Open, hyper::upgrade::OnUpgrade), Box<Response>> {
    if req.method() != hyper::Method::POST
        || req.uri().path() != wire::ROUTE
        || req.version() != Version::HTTP_11
        || !http::has_upgrade(req.headers(), wire::PROTOCOL)
        || req.uri().query().is_some()
        || super::validate_request(req.method(), req.uri(), req.headers()).is_err()
    {
        return Err(
            Error::BadRequest("Expected a transfer upgrade without query or conditions")
                .response()
                .into(),
        );
    }
    let on_upgrade = hyper::upgrade::on(&mut req);
    let bytes = http::read_body_limited(req.into_body(), MAX_HEADER_BYTES)
        .await
        .map_err(http::body_error_response)?;
    let mut request: wire::Open = serde_json::from_slice(&bytes)
        .map_err(|_| Error::BadRequest("Invalid tree request").response())?;
    request.path = super::target_address(request.path).map_err(Error::response)?;
    Ok((request, on_upgrade))
}

#[cfg(not(target_os = "android"))]
pub(in crate::node) async fn handle(
    req: Request,
    upgrade: http::UpgradeSlot,
    host: Native<'_>,
) -> Response {
    let peer_reuse = req.headers().get(REUSE) == Some(&SHA256);
    let (request, on_upgrade) = match open(req).await {
        Ok(opened) => opened,
        Err(response) => return *response,
    };
    tree::accept(host, request, peer_reuse, upgrade, on_upgrade)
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
