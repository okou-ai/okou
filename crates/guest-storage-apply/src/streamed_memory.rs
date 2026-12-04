//! Extract a fresh Memory archive before replacing the existing Home tree.

use std::ffi::OsStr;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::fs::MetadataExt;
use std::path::Path;

use guest_contracts::runtime_paths;
use guest_contracts::storage_manifest::{ArtifactEntry, MEMORY_STORAGE_NAME, Manifest};
use guest_contracts::storage_stream::{ArchiveStream, COMMITTED, VSOCK_PORT};

use crate::cleanup_directory::CleanupDirectory;
use crate::error::DownloadError;
use crate::plan::RunPlan;
use crate::{ApplyFailure, LOG_TAG, archive, inline_paths, source::ArchiveSource};

pub(super) fn apply(
    manifest: &Manifest,
    artifact: &ArtifactEntry,
    runtime: Option<&Path>,
    stream: ArchiveStream,
) -> Result<(), ApplyFailure> {
    if let Err(error) = apply_inner(manifest, artifact, runtime, stream) {
        guest_telemetry::log_info!(LOG_TAG, "Streamed Memory declined: {error}");
        return Err(ApplyFailure::InlineArchiveStagingRequired);
    }
    Ok(())
}

fn apply_inner(
    manifest: &Manifest,
    artifact: &ArtifactEntry,
    runtime: Option<&Path>,
    stream: ArchiveStream,
) -> io::Result<()> {
    let mount = Path::new(&artifact.mount_path);
    let private = runtime_paths::runtime_parent_for_home("/home/user");
    let runtime = runtime
        .filter(|path| path.parent() == Some(private.as_path()))
        .ok_or_else(|| io::Error::other("noncanonical runtime directory"))?;
    if artifact.vas_storage_name.as_deref() != Some(MEMORY_STORAGE_NAME)
        || artifact.cached
        || artifact.empty
        || manifest.archive_readiness.is_some()
        || !matches!(manifest.cleanup_paths.as_slice(), [path] if path == &artifact.mount_path)
        || mount.starts_with(&private)
        || private.starts_with(mount)
        || manifest.storages.iter().any(|entry| {
            let path = Path::new(&entry.mount_path);
            !entry.cached
                || entry.archive_url.is_some()
                || !path.is_absolute()
                || path.starts_with(mount)
                || mount.starts_with(path)
        })
        || !inline_paths::on_home_filesystem(&RunPlan::from_manifest(manifest))
    {
        return Err(io::Error::other(
            "Memory target cannot be replaced in isolation",
        ));
    }
    let (target, name) = CleanupDirectory::open_parent(mount)?;
    target.open_child(&name)?;

    runtime_paths::ensure_dir(runtime)?;
    let private_dir = CleanupDirectory::open(&private)?;
    let private_metadata = private_dir.metadata()?;
    let target_metadata = target.metadata()?;
    // A move from the runtime directory cannot inherit the target parent's
    // default ACL or setgid group as a direct checkout would.
    if private_metadata.mode() & 0o2777 != 0o700
        || target_metadata.mode() & 0o2000 != 0
        || private_metadata.dev() != target_metadata.dev()
        || !private_dir.has_no_default_acl()
        || !target.has_no_default_acl()
    {
        return Err(io::Error::other(
            "Memory target requires ordinary checkout permissions",
        ));
    }
    let scratch = tempfile::Builder::new()
        .prefix(".stale-input-memory-")
        .tempdir_in(&private)?;
    let scratch_dir = CleanupDirectory::open(scratch.path())?;
    let tree_name = OsStr::new("memory");
    let tree = scratch.path().join(tree_name);
    fs::create_dir(&tree)?;
    let mut connection = connect(stream)?;
    unpack(&mut connection, stream.bytes, &tree)?;

    // The same runtime cleanup owner that disposes of quarantined inputs
    // removes the previous Memory tree after the Run.
    target.exchange_child(&name, &scratch_dir, tree_name)?;
    let _ = scratch.keep();
    Ok(())
}

fn unpack(mut input: impl Read, bytes: u64, tree: &Path) -> io::Result<()> {
    let mut archive = (&mut input).take(bytes);
    archive::extract_tar_gz_checked(
        ArchiveSource::local(&mut archive, Some(bytes)),
        tree,
        1,
        u64::MAX,
        |path, kind, _, _| {
            if kind.is_file()
                && path.components().all(|part| {
                    matches!(
                        part,
                        std::path::Component::Normal(_) | std::path::Component::CurDir
                    )
                })
            {
                Ok(())
            } else {
                Err(DownloadError::new("unsupported streamed Memory entry"))
            }
        },
    )
    .map_err(|error| io::Error::other(error.to_string()))?;
    // The gzip decoder validates its trailer. Drain the remaining announced
    // body (if any) separately before accepting the Host's publication byte.
    io::copy(&mut archive, &mut io::sink())?;
    let mut committed = [0];
    if archive.limit() != 0 || input.read_exact(&mut committed).is_err() || committed != [COMMITTED]
    {
        return Err(io::Error::other("streamed Memory was not committed"));
    }
    Ok(())
}

fn connect(stream: ArchiveStream) -> io::Result<File> {
    // SAFETY: the socket uses scalar parameters and the returned fd is owned.
    let fd = unsafe { libc::socket(libc::AF_VSOCK, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: socket returned a new, nonnegative fd.
    let mut socket = unsafe { File::from_raw_fd(fd) };
    let address = libc::sockaddr_vm {
        svm_family: libc::AF_VSOCK as libc::sa_family_t,
        svm_reserved1: 0,
        svm_port: VSOCK_PORT,
        svm_cid: libc::VMADDR_CID_HOST,
        svm_zero: [0; 4],
    };
    // SAFETY: address is an initialized sockaddr_vm valid for this call.
    let connected = unsafe {
        libc::connect(
            socket.as_raw_fd(),
            std::ptr::from_ref(&address).cast(),
            size_of::<libc::sockaddr_vm>() as libc::socklen_t,
        )
    };
    if connected < 0 {
        return Err(io::Error::last_os_error());
    }
    socket.write_all(stream.id.as_bytes())?;
    Ok(socket)
}
