//! File version tokens and native local publication helpers.
use super::{Conflict, Error};
#[cfg(not(target_os = "android"))]
use super::{Result, WriteMode};
#[cfg(not(target_os = "android"))]
use rustix::fs::{
    AtFlags, CWD, FileType, Mode, RenameFlags, fchmod, fstat, renameat, renameat_with, statat,
};
use sha2::{Digest, Sha256};
use std::{fs, io, os::unix::fs::MetadataExt};
#[cfg(not(target_os = "android"))]
use std::{
    os::fd::{AsFd, BorrowedFd},
    path::Path,
    sync::{
        Mutex, OnceLock,
        atomic::{AtomicU64, Ordering},
    },
};

// Serialize the last version check and publication across competing writes to
// the same target without blocking independent files. Uploading, syncing, and
// copying access rules stay outside the critical section.
//
// Lock order is strictly `HARDLINK_PUBLICATION`, then `PUBLICATION[0..N]` in
// ascending stripe order.
#[cfg(not(target_os = "android"))]
const PUBLICATION_STRIPES: usize = 64;
#[cfg(not(target_os = "android"))]
static PUBLICATION: [Mutex<()>; PUBLICATION_STRIPES] =
    [const { Mutex::new(()) }; PUBLICATION_STRIPES];
#[cfg(not(target_os = "android"))]
static HARDLINK_PUBLICATION: Mutex<()> = Mutex::new(());

#[cfg(not(target_os = "android"))]
fn publication_stripe(name: &std::ffi::OsStr) -> usize {
    use std::os::unix::ffi::OsStrExt;
    let bytes = name.as_bytes();
    // Route non-ASCII names to one shared stripe so macOS case-folding and
    // canonically equivalent Unicode spellings always serialize together.
    if !bytes.is_ascii() {
        return 0;
    }
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &byte in bytes {
        hash ^= u64::from(byte.to_ascii_lowercase());
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    (hash as usize) % PUBLICATION_STRIPES
}

#[cfg(not(target_os = "android"))]
fn lock_publication_stripe(idx: usize) -> std::sync::MutexGuard<'static, ()> {
    let slot = PUBLICATION.get(idx).unwrap_or(&PUBLICATION[0]);
    slot.lock().unwrap_or_else(|err| err.into_inner())
}

#[cfg(not(target_os = "android"))]
struct PublicationGuard {
    // Declared in reverse acquisition order so Drop releases stripes before HARDLINK_PUBLICATION.
    _second: Option<std::sync::MutexGuard<'static, ()>>,
    _first: std::sync::MutexGuard<'static, ()>,
    _hardlink: Option<std::sync::MutexGuard<'static, ()>>,
}

#[cfg(not(target_os = "android"))]
impl PublicationGuard {
    fn lock_one(path: &Path, multi_link: bool) -> Self {
        let hardlink = multi_link.then(|| {
            HARDLINK_PUBLICATION
                .lock()
                .unwrap_or_else(|err| err.into_inner())
        });
        let idx = path.file_name().map_or(0, publication_stripe);
        let first = lock_publication_stripe(idx);
        Self {
            _second: None,
            _first: first,
            _hardlink: hardlink,
        }
    }

    fn lock_pair(first: &Path, second: &Path, multi_link: bool) -> Self {
        let hardlink = multi_link.then(|| {
            HARDLINK_PUBLICATION
                .lock()
                .unwrap_or_else(|err| err.into_inner())
        });
        let a = first.file_name().map_or(0, publication_stripe);
        let b = second.file_name().map_or(0, publication_stripe);
        if a == b {
            let first = lock_publication_stripe(a);
            Self {
                _second: None,
                _first: first,
                _hardlink: hardlink,
            }
        } else {
            let (low, high) = if a < b { (a, b) } else { (b, a) };
            let first = lock_publication_stripe(low);
            let second = lock_publication_stripe(high);
            Self {
                _second: Some(second),
                _first: first,
                _hardlink: hardlink,
            }
        }
    }
}

/// Android supplies the same fields from Os.fstat on its open read descriptor.
#[derive(Clone, Copy, serde::Deserialize, PartialEq, Eq)]
pub struct FileVersion {
    dev: i64,
    ino: i64,
    pub(super) size: u64,
    pub(super) mtime: i64,
    pub(super) mtime_ns: i64,
    ctime: i64,
    ctime_ns: i64,
}

impl From<&fs::Metadata> for FileVersion {
    fn from(meta: &fs::Metadata) -> Self {
        Self {
            dev: meta.dev() as i64,
            ino: meta.ino() as i64,
            size: meta.len(),
            mtime: meta.mtime(),
            mtime_ns: meta.mtime_nsec(),
            ctime: meta.ctime(),
            ctime_ns: meta.ctime_nsec(),
        }
    }
}

impl From<&rustix::fs::Stat> for FileVersion {
    fn from(meta: &rustix::fs::Stat) -> Self {
        Self {
            dev: meta.st_dev as _,
            ino: meta.st_ino as _,
            size: meta.st_size as u64,
            mtime: meta.st_mtime,
            mtime_ns: meta.st_mtime_nsec as _,
            ctime: meta.st_ctime,
            ctime_ns: meta.st_ctime_nsec as _,
        }
    }
}

impl FileVersion {
    pub fn identity(&self) -> (i64, i64) {
        (self.dev, self.ino)
    }

    pub fn token(&self) -> String {
        let digest = Sha256::new()
            .chain_update(self.dev.to_le_bytes())
            .chain_update(self.ino.to_le_bytes())
            .chain_update(self.size.to_le_bytes())
            .chain_update(self.mtime.to_le_bytes())
            .chain_update(self.mtime_ns.to_le_bytes())
            .chain_update(self.ctime.to_le_bytes())
            .chain_update(self.ctime_ns.to_le_bytes())
            .finalize();
        hex::encode(digest)
    }
}

impl From<io::Error> for Error {
    fn from(err: io::Error) -> Self {
        match err.kind() {
            io::ErrorKind::NotFound => Self::NotFound("File does not exist"),
            io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                Self::PermissionDenied
            }
            io::ErrorKind::AlreadyExists => Self::Conflict(Conflict::AlreadyExists),
            io::ErrorKind::DirectoryNotEmpty => Self::Conflict(Conflict::DirectoryNotEmpty),
            io::ErrorKind::CrossesDevices | io::ErrorKind::Unsupported => Self::Unsupported,
            io::ErrorKind::InvalidFilename | io::ErrorKind::InvalidInput => {
                Self::BadRequest("Invalid file name or move")
            }
            io::ErrorKind::NotADirectory => Self::NotDirectory,
            io::ErrorKind::IsADirectory => Self::IsDirectory,
            io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => Self::InsufficientSpace,
            _ => Self::Internal(err.to_string()),
        }
    }
}

impl From<rustix::io::Errno> for Error {
    fn from(err: rustix::io::Errno) -> Self {
        io::Error::from(err).into()
    }
}

#[cfg(not(target_os = "android"))]
mod native_ops {
    use super::*;

    pub(in crate::node::files) fn rename_exclusive_between(
        from_dir: BorrowedFd<'_>,
        source: &Path,
        to_dir: BorrowedFd<'_>,
        destination: &Path,
    ) -> Result<()> {
        match renameat_with(
            from_dir,
            source,
            to_dir,
            destination,
            RenameFlags::NOREPLACE,
        ) {
            Ok(()) => Ok(()),
            Err(rustix::io::Errno::NOSYS | rustix::io::Errno::OPNOTSUPP) => Err(Error::Unsupported),
            Err(err) => Err(io::Error::from(err).into()),
        }
    }
}

#[cfg(not(target_os = "android"))]
pub(super) use native_ops::rename_exclusive_between;

#[cfg(not(target_os = "android"))]
pub(super) fn rename_exclusive(
    dir: BorrowedFd<'_>,
    source: &Path,
    destination: &Path,
) -> Result<()> {
    rename_exclusive_between(dir, source, dir, destination)
}

/// An existing user file is not an upload stage. Never chmod it or transfer an
/// ACL to it in preparation for a move which could still fail.
#[cfg(not(target_os = "android"))]
pub(super) fn rename(source: &Path, destination: &Path, overwrite: bool) -> Result<()> {
    let from = fs::symlink_metadata(source)?;
    if !overwrite {
        if !from.is_dir() && !from.is_file() && !from.is_symlink() {
            return Err(Error::Unsupported);
        }
        return rename_exclusive(CWD, source, destination);
    }
    if from.is_dir() {
        return Err(Error::IsDirectory);
    }
    if !from.is_file() {
        return Err(Error::BadRequest(
            "Only a regular file can replace another file",
        ));
    }
    let to = match fs::symlink_metadata(destination) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            return rename_exclusive(CWD, source, destination);
        }
        Err(e) => return Err(e.into()),
    };
    if !to.is_file() || (from.dev(), from.ino()) == (to.dev(), to.ino()) {
        return Err(Error::Conflict(Conflict::InvalidReplacement));
    }
    if from.dev() != to.dev() {
        return Err(Error::Unsupported);
    }
    if from.uid() != to.uid() || from.gid() != to.gid() || to.permissions().readonly() {
        return Err(Error::PermissionDenied);
    }
    if from.mode() != to.mode() {
        return Err(Error::Conflict(Conflict::InvalidReplacement));
    }
    for path in [source, destination] {
        #[cfg(target_os = "linux")]
        require_no_acl(rustix::fs::lgetxattr_query(path, "system.posix_acl_access"))?;
        #[cfg(target_os = "macos")]
        {
            use std::os::unix::ffi::OsStrExt;
            let name = std::ffi::CString::new(path.as_os_str().as_bytes())
                .map_err(|_| Error::BadRequest("Invalid path"))?;
            // SAFETY: CHECK only queries the null-terminated source. No destination is used.
            let result = unsafe {
                libc::copyfile(
                    name.as_ptr(),
                    std::ptr::null(),
                    std::ptr::null_mut(),
                    libc::COPYFILE_ACL | libc::COPYFILE_CHECK | libc::COPYFILE_NOFOLLOW_SRC,
                )
            };
            if result < 0 {
                return Err(io::Error::last_os_error().into());
            }
            if result != 0 {
                return Err(Error::Unsupported);
            }
        }
    }
    let _guard =
        PublicationGuard::lock_pair(source, destination, from.nlink() > 1 || to.nlink() > 1);
    fs::rename(source, destination)?;
    Ok(())
}

#[cfg(target_os = "linux")]
fn require_no_acl(acl: rustix::io::Result<usize>) -> Result<()> {
    use rustix::io::Errno;
    match acl {
        Err(Errno::NODATA | Errno::OPNOTSUPP) => Ok(()),
        Ok(_) => Err(Error::Unsupported),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

#[cfg(not(target_os = "android"))]
fn check_stage_and_owner(
    stage: BorrowedFd<'_>,
    old: &rustix::fs::Stat,
) -> Result<rustix::fs::Stat> {
    let new = fstat(stage).map_err(io::Error::from)?;
    if FileType::from_raw_mode(new.st_mode) != FileType::RegularFile
        || old.st_uid != new.st_uid
        || old.st_gid != new.st_gid
        || (old.st_mode & 0o222) == 0
    {
        return Err(Error::PermissionDenied);
    }
    Ok(new)
}

#[cfg(not(target_os = "android"))]
fn apply_preserved_mode(
    stage: BorrowedFd<'_>,
    new: &rustix::fs::Stat,
    old: &rustix::fs::Stat,
) -> Result<()> {
    let mode = Mode::from_raw_mode(old.st_mode & 0o777);
    if Mode::from_raw_mode(new.st_mode) != mode {
        fchmod(stage, mode).map_err(io::Error::from)?;
        let updated = fstat(stage).map_err(io::Error::from)?;
        if Mode::from_raw_mode(updated.st_mode) != mode {
            return Err(Error::Unsupported);
        }
    }
    Ok(())
}

#[cfg(not(target_os = "android"))]
#[derive(Default)]
pub(super) struct DirPublishCache {
    no_inherited_acl: OnceLock<bool>,
    // Verified `(st_uid, st_gid, Mode)` of a fresh `0o600` stage in this directory.
    stage_template: OnceLock<(u32, u32, Mode)>,
    // Bitset of exact `0o000..=0o777` modes already verified via `fchmod` + `fstat`.
    verified_modes: [AtomicU64; 8],
}

#[cfg(not(target_os = "android"))]
impl DirPublishCache {
    fn is_mode_verified(&self, mode: Mode) -> bool {
        let m = (mode.bits() as usize) & 0o777;
        self.verified_modes
            .get(m >> 6)
            .is_some_and(|slot| (slot.load(Ordering::Relaxed) & (1u64 << (m & 63))) != 0)
    }

    fn mark_mode_verified(&self, mode: Mode) {
        let m = (mode.bits() as usize) & 0o777;
        if let Some(slot) = self.verified_modes.get(m >> 6) {
            slot.fetch_or(1u64 << (m & 63), Ordering::Relaxed);
        }
    }
}

#[cfg(target_os = "linux")]
pub(super) fn basis_has_no_acl(file: BorrowedFd<'_>) -> bool {
    matches!(
        rustix::fs::fgetxattr_query(file, "system.posix_acl_access"),
        Err(rustix::io::Errno::NODATA | rustix::io::Errno::OPNOTSUPP)
    )
}

#[cfg(target_os = "macos")]
pub(super) fn basis_has_no_acl(file: BorrowedFd<'_>) -> bool {
    has_no_acl(file)
}

#[cfg(not(any(target_os = "linux", target_os = "macos", target_os = "android")))]
pub(super) fn basis_has_no_acl(_file: BorrowedFd<'_>) -> bool {
    false
}

#[cfg(target_os = "macos")]
fn has_no_acl(file: BorrowedFd<'_>) -> bool {
    use std::os::fd::AsRawFd;

    let mut attrs = libc::attrlist {
        bitmapcount: libc::ATTR_BIT_MAP_COUNT,
        reserved: 0,
        commonattr: libc::ATTR_CMN_EXTENDED_SECURITY,
        volattr: 0,
        dirattr: 0,
        fileattr: 0,
        forkattr: 0,
    };
    // getattrlist returns a byte count followed by an attrreference_t
    // (offset, length). Request the full size so truncation cannot look empty.
    let mut reply = [0_u32; 3];
    let size = std::mem::size_of_val(&reply);
    // SAFETY: the descriptor is borrowed and both pointers cover the supplied sizes.
    let result = unsafe {
        libc::fgetattrlist(
            file.as_raw_fd(),
            (&raw mut attrs).cast(),
            reply.as_mut_ptr().cast(),
            size,
            libc::FSOPT_REPORT_FULLSIZE,
        )
    };
    let [reported, _, length] = reply;
    result == 0 && reported as usize == size && length == 0
}

#[cfg(target_os = "macos")]
fn has_no_acl_at(dir: BorrowedFd<'_>, destination: &Path) -> bool {
    use std::os::{fd::AsRawFd, unix::ffi::OsStrExt};

    let Ok(name) = std::ffi::CString::new(destination.as_os_str().as_bytes()) else {
        return false;
    };
    let mut attrs = libc::attrlist {
        bitmapcount: libc::ATTR_BIT_MAP_COUNT,
        reserved: 0,
        commonattr: libc::ATTR_CMN_EXTENDED_SECURITY,
        volattr: 0,
        dirattr: 0,
        fileattr: 0,
        forkattr: 0,
    };
    let mut reply = [0_u32; 3];
    let size = std::mem::size_of_val(&reply);
    // SAFETY: `dir` is a borrowed directory fd (or AT_FDCWD), `name` is null-terminated,
    // and both pointers cover their supplied sizes.
    let result = unsafe {
        libc::getattrlistat(
            dir.as_raw_fd(),
            name.as_ptr(),
            (&raw mut attrs).cast(),
            reply.as_mut_ptr().cast(),
            size,
            libc::c_ulong::from(libc::FSOPT_NOFOLLOW | libc::FSOPT_REPORT_FULLSIZE),
        )
    };
    let [reported, _, length] = reply;
    result == 0 && reported as usize == size && length == 0
}

#[cfg(target_os = "macos")]
fn copy_acl_from_at(
    dir: BorrowedFd<'_>,
    destination: &Path,
    stage: BorrowedFd<'_>,
    version_mismatch_on_missing: bool,
) -> Result<()> {
    use rustix::fs::{OFlags, openat};
    use std::os::fd::AsRawFd;

    let from = match openat(
        dir,
        destination,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
        Mode::empty(),
    ) {
        Ok(fd) => fs::File::from(fd),
        Err(rustix::io::Errno::NOENT | rustix::io::Errno::LOOP) if version_mismatch_on_missing => {
            return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
        }
        Err(err) => return Err(err.into()),
    };
    // SAFETY: both descriptors live for this call. fcopyfile accepts a null
    // state and COPYFILE_ACL copies neither data nor special mode bits.
    if unsafe {
        libc::fcopyfile(
            from.as_raw_fd(),
            stage.as_raw_fd(),
            std::ptr::null_mut(),
            libc::COPYFILE_ACL,
        )
    } != 0
    {
        return Err(io::Error::last_os_error().into());
    }
    Ok(())
}

/// Preserve ordinary permissions, never setuid/setgid. Changing owners or
/// silently discarding access rules could make a private file readable.
#[cfg(not(target_os = "android"))]
fn preserve_access(
    dir: BorrowedFd<'_>,
    destination: &Path,
    target: &Path,
    stage: BorrowedFd<'_>,
    old: &rustix::fs::Stat,
) -> Result<()> {
    let new = check_stage_and_owner(stage, old)?;

    #[cfg(target_os = "linux")]
    {
        let _ = (dir, destination);
        for acl in [
            rustix::fs::lgetxattr_query(target, "system.posix_acl_access"),
            rustix::fs::fgetxattr_query(stage, "system.posix_acl_access"),
        ] {
            require_no_acl(acl)?;
        }
    }

    #[cfg(target_os = "macos")]
    {
        let _ = target;
        // COPYFILE_ACL also considers inherited entries on the stage. Leave
        // either ACL and any inconclusive query to the original descriptor copy.
        if has_no_acl_at(dir, destination) && has_no_acl(stage) {
            return apply_preserved_mode(stage, &new, old);
        }
        copy_acl_from_at(dir, destination, stage, false)?;
    }
    apply_preserved_mode(stage, &new, old)
}

#[cfg(not(target_os = "android"))]
fn preserve_access_tree(
    dir: BorrowedFd<'_>,
    destination: &Path,
    target: &Path,
    stage: BorrowedFd<'_>,
    old: &rustix::fs::Stat,
    dir_cache: Option<&DirPublishCache>,
    basis_no_acl: bool,
) -> Result<()> {
    let stage_mode = if let Some(cache) = dir_cache
        && let Some(&(stage_uid, stage_gid, stage_mode)) = cache.stage_template.get()
        && old.st_uid == stage_uid
        && old.st_gid == stage_gid
        && (old.st_mode & 0o222) != 0
    {
        stage_mode
    } else {
        let new = check_stage_and_owner(stage, old)?;
        let stage_mode = Mode::from_raw_mode(new.st_mode);
        if let Some(cache) = dir_cache {
            let _ = cache
                .stage_template
                .set((new.st_uid, new.st_gid, stage_mode));
        }
        stage_mode
    };

    #[cfg(target_os = "linux")]
    {
        let _ = (dir, destination);
        if !basis_no_acl {
            match rustix::fs::lgetxattr_query(target, "system.posix_acl_access") {
                Err(rustix::io::Errno::NOENT) => {
                    return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
                }
                acl => require_no_acl(acl)?,
            }
        }
        let stage_no_acl = dir_cache.and_then(|c| c.no_inherited_acl.get().copied());
        if stage_no_acl != Some(true) {
            match require_no_acl(rustix::fs::fgetxattr_query(
                stage,
                "system.posix_acl_access",
            )) {
                Ok(()) => {
                    if let Some(cache) = dir_cache {
                        let _ = cache.no_inherited_acl.set(true);
                    }
                }
                Err(Error::Unsupported) => {
                    if let Some(cache) = dir_cache {
                        let _ = cache.no_inherited_acl.set(false);
                    }
                    return Err(Error::Unsupported);
                }
                Err(err) => return Err(err),
            }
        }
    }

    #[cfg(target_os = "macos")]
    {
        let _ = target;
        let stage_no_acl = match dir_cache.and_then(|c| c.no_inherited_acl.get().copied()) {
            Some(cached) => cached,
            None => {
                let clear = has_no_acl(stage);
                if let Some(cache) = dir_cache {
                    let _ = cache.no_inherited_acl.set(clear);
                }
                clear
            }
        };
        let target_no_acl = basis_no_acl || has_no_acl_at(dir, destination);
        if !(target_no_acl && stage_no_acl) {
            copy_acl_from_at(dir, destination, stage, true)?;
        }
    }

    let mode = Mode::from_raw_mode(old.st_mode & 0o777);
    if stage_mode != mode {
        fchmod(stage, mode).map_err(io::Error::from)?;
        if !dir_cache.is_some_and(|c| c.is_mode_verified(mode)) {
            let updated = fstat(stage).map_err(io::Error::from)?;
            if Mode::from_raw_mode(updated.st_mode) != mode {
                return Err(Error::Unsupported);
            }
            if let Some(cache) = dir_cache {
                cache.mark_mode_verified(mode);
            }
        }
    }
    Ok(())
}

#[cfg(not(target_os = "android"))]
enum PublishTarget<'a> {
    Create,
    Replace,
    IfToken(&'a str),
}

#[cfg(not(target_os = "android"))]
fn publish_entry(
    directory: Option<BorrowedFd<'_>>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    mode: PublishTarget<'_>,
) -> Result<()> {
    let (dir, destination) = match directory {
        Some(dir) => {
            let name = target
                .file_name()
                .ok_or(Error::BadRequest("Expected a file name"))?;
            (dir, Path::new(name))
        }
        None => (CWD, target),
    };
    if matches!(mode, PublishTarget::Create) {
        rename_exclusive(dir, source, destination)?;
        return Ok(());
    }
    let meta = match statat(dir, destination, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(meta) => match FileType::from_raw_mode(meta.st_mode) {
            FileType::Directory => return Err(Error::IsDirectory),
            FileType::RegularFile => meta,
            _ => return Err(Error::BadRequest("Destination is not a regular file")),
        },
        Err(rustix::io::Errno::NOENT) => match mode {
            PublishTarget::IfToken(_) => {
                return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
            }
            PublishTarget::Replace | PublishTarget::Create => {
                rename_exclusive(dir, source, destination)?;
                return Ok(());
            }
        },
        Err(err) => return Err(err.into()),
    };
    if let PublishTarget::IfToken(expected) = mode
        && FileVersion::from(&meta).token() != expected
    {
        return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
    }
    preserve_access(dir, destination, target, file.as_fd(), &meta)?;
    let _guard = PublicationGuard::lock_one(destination, meta.st_nlink > 1);
    if let PublishTarget::IfToken(expected) = mode {
        match statat(dir, destination, AtFlags::SYMLINK_NOFOLLOW) {
            Ok(current)
                if FileType::from_raw_mode(current.st_mode) == FileType::RegularFile
                    && FileVersion::from(&current).token() == expected => {}
            Err(e) if e != rustix::io::Errno::NOENT => return Err(e.into()),
            _ => return Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
        }
    }
    renameat(dir, source, dir, destination)?;
    Ok(())
}

/// Native uploads keep both handles open and pass a relative staging name.
/// The full target path stays available for the existing file's access rules.
#[cfg(not(target_os = "android"))]
pub(super) fn publish_in(
    directory: Option<BorrowedFd<'_>>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    mode: WriteMode,
) -> Result<Option<String>> {
    let publish_mode = match &mode {
        WriteMode::Create => PublishTarget::Create,
        WriteMode::Replace => PublishTarget::Replace,
        WriteMode::IfVersion(expected) => PublishTarget::IfToken(expected),
    };
    publish_entry(directory, source, file, target, publish_mode)?;
    // Rename changes ctime. Always sample the published handle afterwards,
    // even if a competing writer has already taken over the destination name.
    Ok(file
        .metadata()
        .ok()
        .map(|meta| FileVersion::from(&meta).token()))
}

/// Tree publication reuses the pinned destination `Stat` from manifest
/// preparation, verifying the live `FileVersion` once under `PublicationGuard`
/// and skipping post-rename ETag hashing.
#[cfg(not(target_os = "android"))]
pub(super) fn publish_tree(
    directory: BorrowedFd<'_>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    existing: Option<&rustix::fs::Stat>,
    dir_cache: Option<&DirPublishCache>,
    basis_no_acl: bool,
) -> Result<()> {
    let name = target
        .file_name()
        .ok_or(Error::BadRequest("Expected a file name"))?;
    let destination = Path::new(name);
    let Some(old) = existing else {
        rename_exclusive(directory, source, destination)?;
        return Ok(());
    };
    let expected = FileVersion::from(old);
    preserve_access_tree(
        directory,
        destination,
        target,
        file.as_fd(),
        old,
        dir_cache,
        basis_no_acl,
    )?;
    let _guard = PublicationGuard::lock_one(destination, old.st_nlink > 1);
    match statat(directory, destination, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(current)
            if FileType::from_raw_mode(current.st_mode) == FileType::RegularFile
                && FileVersion::from(&current) == expected => {}
        Err(e) if e != rustix::io::Errno::NOENT => return Err(e.into()),
        _ => return Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
    }
    renameat(directory, source, directory, destination)?;
    Ok(())
}

/// Update `mtime` in place on an existing non-hardlinked regular file once its
/// bytes have been verified unchanged, preserving destination mode, owner, and ACLs.
#[cfg(not(target_os = "android"))]
pub(super) fn update_tree_mtime(
    directory: BorrowedFd<'_>,
    leaf: &Path,
    expected: &FileVersion,
    modified: std::time::SystemTime,
) -> Result<()> {
    use rustix::fs::{OFlags, openat};
    // Open, verify, and update under the leaf publication stripe; drop the guard before closing the fd.
    let file = {
        let _guard = PublicationGuard::lock_one(leaf, false);
        let file = match openat(
            directory,
            leaf,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        ) {
            Ok(fd) => fs::File::from(fd),
            Err(rustix::io::Errno::NOENT | rustix::io::Errno::LOOP) => {
                return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
            }
            Err(err) => return Err(err.into()),
        };
        let current = fstat(&file).map_err(io::Error::from)?;
        if FileType::from_raw_mode(current.st_mode) != FileType::RegularFile
            || &FileVersion::from(&current) != expected
            || current.st_nlink != 1
        {
            return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
        }
        if (current.st_mode & 0o222) == 0 {
            return Err(Error::PermissionDenied);
        }
        file.set_modified(modified)?;
        file
    };
    drop(file);
    Ok(())
}

#[cfg(all(test, target_os = "macos"))]
#[test]
fn overwrite_preserves_mode_and_acl_entries() {
    use std::{os::unix::fs::PermissionsExt, process::Command};

    let dir = tempfile::tempdir().unwrap();
    let target = dir.path().join("target");
    let stage = dir.path().join("stage");
    let entries = || {
        let output = Command::new("/bin/ls")
            .arg("-led")
            .arg(&target)
            .output()
            .unwrap();
        assert!(output.status.success());
        String::from_utf8(output.stdout)
            .unwrap()
            .lines()
            .skip(1)
            .collect::<Vec<_>>()
            .join("\n")
    };
    fs::write(&target, b"initial").unwrap();
    fs::set_permissions(&target, fs::Permissions::from_mode(0o750)).unwrap();
    for with_acl in [false, true] {
        if with_acl {
            for entry in ["everyone deny execute", "everyone allow readattr"] {
                assert!(
                    Command::new("/bin/chmod")
                        .args(["+a", entry])
                        .arg(&target)
                        .status()
                        .unwrap()
                        .success()
                );
            }
        }
        let before = entries();
        assert_eq!(!before.is_empty(), with_acl);
        assert_eq!(
            has_no_acl(fs::File::open(&target).unwrap().as_fd()),
            !with_acl
        );
        let data = if with_acl { b"second" } else { b"first!" };
        fs::write(&stage, data).unwrap();
        let file = fs::OpenOptions::new().write(true).open(&stage).unwrap();
        publish_in(None, &stage, &file, &target, WriteMode::Replace).unwrap();
        assert_eq!(fs::read(&target).unwrap(), data);
        assert_eq!(target.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(entries(), before);
    }
}

#[cfg(all(test, not(target_os = "android")))]
mod publication_tests {
    use super::*;
    use std::ffi::OsStr;

    #[test]
    fn publication_stripe_folds_ascii_case_and_groups_non_ascii() {
        assert_eq!(
            publication_stripe(OsStr::new("Snapshot_0001.json")),
            publication_stripe(OsStr::new("snapshot_0001.JSON"))
        );
        assert_eq!(publication_stripe(OsStr::new("caf\u{00e9}.txt")), 0);
        assert_eq!(publication_stripe(OsStr::new("cafe\u{0301}.txt")), 0);
        let distinct: std::collections::HashSet<_> = (0..64)
            .map(|i| publication_stripe(OsStr::new(&format!("file-{i:04}.json"))))
            .collect();
        assert!(
            distinct.len() >= 16,
            "expected leaf names to spread across stripes, got {}",
            distinct.len()
        );
    }

    #[test]
    fn striped_publication_preserves_concurrent_version_and_hardlink_exclusion() {
        use std::sync::{Arc, Barrier};

        let dir = tempfile::tempdir().unwrap();
        let dir_fd = fs::File::open(dir.path()).unwrap();

        // 1. Concurrent overwrites of distinct single-link files all succeed.
        let count = 8usize;
        let targets: Vec<_> = (0..count)
            .map(|i| {
                let name = format!("distinct-{i}.txt");
                let target = dir.path().join(&name);
                fs::write(&target, format!("old-{i}")).unwrap();
                let stat =
                    statat(dir_fd.as_fd(), Path::new(&name), AtFlags::SYMLINK_NOFOLLOW).unwrap();
                (i, target, stat)
            })
            .collect();
        let cache = DirPublishCache::default();
        let barrier = Arc::new(Barrier::new(count));
        std::thread::scope(|scope| {
            let handles: Vec<_> = targets
                .iter()
                .map(|(i, target, stat)| {
                    let barrier = barrier.clone();
                    let dir_path = dir.path();
                    let dir_fd = &dir_fd;
                    let cache = &cache;
                    scope.spawn(move || {
                        let stage_name = format!(".stage-distinct-{i}");
                        let stage_path = dir_path.join(&stage_name);
                        fs::write(&stage_path, format!("new-{i}")).unwrap();
                        let file = fs::OpenOptions::new()
                            .write(true)
                            .open(&stage_path)
                            .unwrap();
                        barrier.wait();
                        publish_tree(
                            dir_fd.as_fd(),
                            Path::new(&stage_name),
                            &file,
                            target,
                            Some(stat),
                            Some(cache),
                            false,
                        )
                    })
                })
                .collect();
            for handle in handles {
                handle.join().unwrap().unwrap();
            }
        });
        for (i, target, _) in &targets {
            assert_eq!(fs::read_to_string(target).unwrap(), format!("new-{i}"));
        }

        // 2. Concurrent IfVersion overwrites of the same file admit exactly one winner.
        let shared = dir.path().join("shared.txt");
        fs::write(&shared, b"v0").unwrap();
        let shared_stat = statat(
            dir_fd.as_fd(),
            Path::new("shared.txt"),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .unwrap();
        let barrier = Arc::new(Barrier::new(2));
        let results: Vec<_> = std::thread::scope(|scope| {
            (0..2)
                .map(|i| {
                    let barrier = barrier.clone();
                    let dir_path = dir.path();
                    let dir_fd = &dir_fd;
                    let target = &shared;
                    scope.spawn(move || {
                        let stage_name = format!(".stage-shared-{i}");
                        let stage_path = dir_path.join(&stage_name);
                        fs::write(&stage_path, format!("winner-{i}")).unwrap();
                        let file = fs::OpenOptions::new()
                            .write(true)
                            .open(&stage_path)
                            .unwrap();
                        barrier.wait();
                        publish_tree(
                            dir_fd.as_fd(),
                            Path::new(&stage_name),
                            &file,
                            target,
                            Some(&shared_stat),
                            None,
                            false,
                        )
                    })
                })
                .collect::<Vec<_>>()
                .into_iter()
                .map(|h| h.join().unwrap())
                .collect()
        });
        assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
        assert_eq!(
            results
                .iter()
                .filter(|r| matches!(r, Err(Error::PreconditionFailed(Conflict::VersionMismatch))))
                .count(),
            1
        );

        // 3. Concurrent IfVersion overwrites of two hardlinks to one inode admit at most one.
        let link_a = dir.path().join("hard-a.txt");
        let link_b = dir.path().join("hard-b.txt");
        fs::write(&link_a, b"linked").unwrap();
        fs::hard_link(&link_a, &link_b).unwrap();
        let stat_a = statat(
            dir_fd.as_fd(),
            Path::new("hard-a.txt"),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .unwrap();
        let stat_b = statat(
            dir_fd.as_fd(),
            Path::new("hard-b.txt"),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .unwrap();
        let barrier = Arc::new(Barrier::new(2));
        let hard_results: Vec<_> = std::thread::scope(|scope| {
            [(&link_a, stat_a, "a"), (&link_b, stat_b, "b")]
                .into_iter()
                .map(|(target, stat, tag)| {
                    let barrier = barrier.clone();
                    let dir_path = dir.path();
                    let dir_fd = &dir_fd;
                    scope.spawn(move || {
                        let stage_name = format!(".stage-hard-{tag}");
                        let stage_path = dir_path.join(&stage_name);
                        fs::write(&stage_path, format!("replaced-{tag}")).unwrap();
                        let file = fs::OpenOptions::new()
                            .write(true)
                            .open(&stage_path)
                            .unwrap();
                        barrier.wait();
                        publish_tree(
                            dir_fd.as_fd(),
                            Path::new(&stage_name),
                            &file,
                            target,
                            Some(&stat),
                            None,
                            false,
                        )
                    })
                })
                .collect::<Vec<_>>()
                .into_iter()
                .map(|h| h.join().unwrap())
                .collect()
        });
        assert_eq!(hard_results.iter().filter(|r| r.is_ok()).count(), 1);
        assert_eq!(
            hard_results
                .iter()
                .filter(|r| matches!(r, Err(Error::PreconditionFailed(Conflict::VersionMismatch))))
                .count(),
            1
        );

        // 4. Reversed lock_pair ordering must not deadlock across threads.
        let p1 = Path::new("alpha.txt");
        let p2 = Path::new("omega.txt");
        let barrier = Arc::new(Barrier::new(2));
        std::thread::scope(|scope| {
            let b1 = barrier.clone();
            let h1 = scope.spawn(move || {
                b1.wait();
                for _ in 0..64 {
                    let _g = PublicationGuard::lock_pair(p1, p2, false);
                }
            });
            let h2 = scope.spawn(move || {
                barrier.wait();
                for _ in 0..64 {
                    let _g = PublicationGuard::lock_pair(p2, p1, false);
                }
            });
            h1.join().unwrap();
            h2.join().unwrap();
        });
    }

    #[test]
    fn publish_tree_cache_preserves_modes_and_rejects_concurrent_mutations() {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        let dir_fd = fs::File::open(dir.path()).unwrap();
        let cache = DirPublishCache::default();

        // First overwrite populates stage_template, no_inherited_acl, and verified mode 0o644.
        for (i, mode) in [(0, 0o644u32), (1, 0o644), (2, 0o755), (3, 0o600)] {
            let name = format!("f{i}.txt");
            let target = dir.path().join(&name);
            fs::write(&target, b"old").unwrap();
            fs::set_permissions(&target, fs::Permissions::from_mode(mode)).unwrap();
            let old_stat =
                statat(dir_fd.as_fd(), Path::new(&name), AtFlags::SYMLINK_NOFOLLOW).unwrap();
            let stage_name = format!(".stage-{i}");
            let stage_path = dir.path().join(&stage_name);
            fs::write(&stage_path, format!("new-{i}")).unwrap();
            fs::set_permissions(&stage_path, fs::Permissions::from_mode(0o600)).unwrap();
            let file = fs::OpenOptions::new()
                .write(true)
                .open(&stage_path)
                .unwrap();
            publish_tree(
                dir_fd.as_fd(),
                Path::new(&stage_name),
                &file,
                &target,
                Some(&old_stat),
                Some(&cache),
                true,
            )
            .unwrap();
            assert_eq!(fs::read_to_string(&target).unwrap(), format!("new-{i}"));
            assert_eq!(target.metadata().unwrap().mode() & 0o777, mode);
        }
        assert!(cache.stage_template.get().is_some());
        assert_eq!(cache.no_inherited_acl.get(), Some(&true));
        assert!(cache.is_mode_verified(Mode::from_raw_mode(0o644)));
        assert!(cache.is_mode_verified(Mode::from_raw_mode(0o755)));

        // Read-only target must still fail with PermissionDenied even with warm cache.
        let ro_name = "readonly.txt";
        let ro_target = dir.path().join(ro_name);
        fs::write(&ro_target, b"keep").unwrap();
        fs::set_permissions(&ro_target, fs::Permissions::from_mode(0o444)).unwrap();
        let ro_stat = statat(
            dir_fd.as_fd(),
            Path::new(ro_name),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .unwrap();
        let ro_stage = dir.path().join(".stage-ro");
        fs::write(&ro_stage, b"overwrite").unwrap();
        let ro_file = fs::OpenOptions::new().write(true).open(&ro_stage).unwrap();
        assert!(matches!(
            publish_tree(
                dir_fd.as_fd(),
                Path::new(".stage-ro"),
                &ro_file,
                &ro_target,
                Some(&ro_stat),
                Some(&cache),
                true,
            ),
            Err(Error::PermissionDenied)
        ));
        assert_eq!(fs::read(&ro_target).unwrap(), b"keep");

        // Concurrent chmod bumps st_ctime and must fail with VersionMismatch even with basis_no_acl=true.
        let race_name = "raced.txt";
        let race_target = dir.path().join(race_name);
        fs::write(&race_target, b"keep").unwrap();
        fs::set_permissions(&race_target, fs::Permissions::from_mode(0o644)).unwrap();
        let race_stat = statat(
            dir_fd.as_fd(),
            Path::new(race_name),
            AtFlags::SYMLINK_NOFOLLOW,
        )
        .unwrap();
        fs::set_permissions(&race_target, fs::Permissions::from_mode(0o600)).unwrap();
        let race_stage = dir.path().join(".stage-race");
        fs::write(&race_stage, b"new").unwrap();
        let race_file = fs::OpenOptions::new()
            .write(true)
            .open(&race_stage)
            .unwrap();
        assert!(matches!(
            publish_tree(
                dir_fd.as_fd(),
                Path::new(".stage-race"),
                &race_file,
                &race_target,
                Some(&race_stat),
                Some(&cache),
                true,
            ),
            Err(Error::PreconditionFailed(Conflict::VersionMismatch))
        ));
        assert_eq!(fs::read(&race_target).unwrap(), b"keep");
    }
}
