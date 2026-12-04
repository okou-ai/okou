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
    match apply_inner(manifest, artifact, runtime, stream) {
        Ok(()) => Ok(()),
        Err(StreamError::Declined(error)) => {
            guest_telemetry::log_info!(LOG_TAG, "Streamed Memory declined: {error}");
            Err(ApplyFailure::InlineArchiveStagingRequired)
        }
        Err(StreamError::InvalidArchive(error)) => {
            guest_telemetry::log_error!(LOG_TAG, "Streamed Memory archive invalid: {error}");
            Err(ApplyFailure::Failed)
        }
    }
}

#[derive(Debug)]
enum StreamError {
    Declined(io::Error),
    InvalidArchive(DownloadError),
}

impl From<io::Error> for StreamError {
    fn from(error: io::Error) -> Self {
        Self::Declined(error)
    }
}

fn apply_inner(
    manifest: &Manifest,
    artifact: &ArtifactEntry,
    runtime: Option<&Path>,
    stream: ArchiveStream,
) -> Result<(), StreamError> {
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
        return Err(io::Error::other("Memory target cannot be replaced in isolation").into());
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
        return Err(
            io::Error::other("Memory target requires ordinary checkout permissions").into(),
        );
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

fn unpack(mut input: impl Read, bytes: u64, tree: &Path) -> Result<(), StreamError> {
    let mut archive = (&mut input).take(bytes);
    let extraction = archive::extract_tar_gz_checked(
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
    );
    let extraction = match extraction {
        Err(error) if !error.archive_read_failed => {
            return Err(io::Error::other(error.to_string()).into());
        }
        result => result,
    };
    // A read failure may be an interrupted first response. Only the Host's
    // publication byte proves that staging would replay the same bad archive.
    // Drain the announced body before reading that byte in either case.
    io::copy(&mut archive, &mut io::sink())?;
    let mut committed = [0];
    if archive.limit() != 0 || input.read_exact(&mut committed).is_err() || committed != [COMMITTED]
    {
        return Err(io::Error::other("streamed Memory was not committed").into());
    }
    extraction.map_err(StreamError::InvalidArchive)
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

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::{Compression, write::GzEncoder};

    fn encode_tar(data: &[u8]) -> Vec<u8> {
        let mut gzip = GzEncoder::new(Vec::new(), Compression::fast());
        gzip.write_all(data).unwrap();
        gzip.finish().unwrap()
    }

    fn tar_file(configure: impl FnOnce(&mut tar::Header)) -> Vec<u8> {
        let mut tar = tar::Builder::new(Vec::new());
        let mut header = tar::Header::new_ustar();
        header.set_size(5);
        header.set_mode(0o644);
        configure(&mut header);
        tar.append_data(&mut header, "memory.txt", &b"hello"[..])
            .unwrap();
        tar.into_inner().unwrap()
    }

    #[test]
    fn published_archive_corruption_is_terminal() {
        let mut tar = tar_file(|_| {});
        let mut bad_crc = encode_tar(&tar);
        let crc = bad_crc.len() - 8;
        bad_crc[crc] ^= 1;
        let missing_payload = encode_tar(tar.split_at(512).0);
        tar[0] ^= 1;
        let bad_header = encode_tar(&tar);
        let bad_mode = encode_tar(&tar_file(|header| {
            header.as_ustar_mut().unwrap().mode = *b"invalid\0";
        }));

        for (case, mut archive) in [
            ("bad CRC", bad_crc),
            ("short member", missing_payload),
            ("bad tar checksum", bad_header),
            ("bad mode", bad_mode),
        ] {
            let target = tempfile::tempdir().unwrap();
            let size = archive.len() as u64;
            let result = unpack(archive.as_slice(), size, target.path());
            assert!(
                matches!(result, Err(StreamError::Declined(_))),
                "{case}: {result:?}"
            );

            let target = tempfile::tempdir().unwrap();
            archive.push(COMMITTED);
            let result = unpack(archive.as_slice(), size, target.path());
            assert!(
                matches!(result, Err(StreamError::InvalidArchive(_))),
                "{case}: {result:?}"
            );
        }
    }

    #[test]
    fn unsupported_published_archive_can_be_staged() {
        let mut tar = tar::Builder::new(Vec::new());
        let mut header = tar::Header::new_ustar();
        header.set_entry_type(tar::EntryType::Directory);
        header.set_size(0);
        header.set_mode(0o755);
        header.set_cksum();
        tar.append_data(&mut header, "directory", io::empty())
            .unwrap();
        let mut archive = encode_tar(&tar.into_inner().unwrap());
        let size = archive.len() as u64;
        archive.push(COMMITTED);
        let target = tempfile::tempdir().unwrap();
        assert!(matches!(
            unpack(archive.as_slice(), size, target.path()),
            Err(StreamError::Declined(_))
        ));
    }
}
