//! Desktop and standalone storage for the node file service.

use bytes::Bytes;
use serde_json::Value;
use std::{io, path::PathBuf, sync::Arc};
use tokio::io::{AsyncSeekExt, AsyncWriteExt};

use super::{Backend, ByteRange, Error, Reader, ResponseBody, Result, Writer};
use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::node::context::NodeContext;
use crate::node::fs_search::WorkspaceFileIndex;

pub(crate) struct Native<'a> {
    pub ctx: &'a NodeContext,
    pub labels: ActivityLabels,
}

impl From<io::Error> for Error {
    fn from(err: io::Error) -> Self {
        match err.kind() {
            io::ErrorKind::NotFound => Self::NotFound("File does not exist"),
            io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                Self::PermissionDenied
            }
            io::ErrorKind::InvalidFilename => Self::BadRequest("Invalid file name"),
            io::ErrorKind::NotADirectory | io::ErrorKind::IsADirectory => {
                Self::BadRequest("Unexpected file type")
            }
            _ => Self::Internal(err.to_string()),
        }
    }
}

impl Native<'_> {
    fn resolve(&self, address: &str) -> Result<PathBuf> {
        self.ctx
            .directories
            .resolve_path(address)
            .ok_or(Error::BadRequest("path must be an absolute or ~ path"))
    }
}

impl Backend for Native<'_> {
    type Reader = LocalFile;
    type Writer = Upload;

    async fn list(self, path: String) -> Result<Value> {
        let path = self.resolve(&path)?;
        let directories = self.ctx.directories.clone();
        tokio::task::spawn_blocking(move || directories.list(path))
            .await
            .map_err(|_| Error::Internal("Directory listing failed".into()))?
            .map_err(Error::from)
    }

    async fn search(self, path: String, query: String, limit: usize) -> Result<Value> {
        let root = self.resolve(&path)?;
        // Stat can succeed after directory read access is revoked. Check the
        // same access as list before serving even a warm search, without walking it.
        tokio::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY)
            .open(&root)
            .await?;
        let result = self.ctx.fs_index.search(&root, &query, limit).await;
        serde_json::to_value(result).map_err(|err| Error::Internal(err.to_string()))
    }

    async fn open_read(self, path: String) -> Result<LocalFile> {
        let path = self.resolve(&path)?;
        let opened = tokio::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NONBLOCK)
            .open(&path)
            .await
            .map_err(Error::from);
        // A socket can fail to open before we get a descriptor to inspect.
        if matches!(opened, Err(Error::Internal(_)))
            && tokio::fs::metadata(&path)
                .await
                .is_ok_and(|meta| !meta.is_file())
        {
            return Err(Error::BadRequest("Path is not a file"));
        }
        let file = opened?;
        let meta = file.metadata().await?;
        if !meta.is_file() {
            return Err(Error::BadRequest("Path is not a file"));
        }
        Ok(LocalFile {
            file,
            size: meta.len(),
        })
    }

    async fn open_write(self, path: String) -> Result<Upload> {
        let path = self.resolve(&path)?;
        if path.file_name().is_none() {
            return Err(Error::BadRequest("path must name a file"));
        }
        // The destination name may already use the entire component length.
        let temp = path.with_file_name(format!(".okou-tmp-{}", uuid::Uuid::new_v4()));
        let started_at = now_iso8601();
        let (file, temp) = tokio::task::spawn_blocking(move || {
            let file = std::fs::File::create_new(&temp)?;
            Ok::<_, io::Error>((file, tempfile::TempPath::try_from_path(temp)?))
        })
        .await
        .map_err(io::Error::from)??;
        Ok(Upload {
            index: self.ctx.fs_index.clone(),
            file: tokio::fs::File::from_std(file),
            temp,
            path,
            started_at,
            labels: self.labels,
            written: 0,
        })
    }
}

pub(crate) struct LocalFile {
    file: tokio::fs::File,
    size: u64,
}

impl Reader for LocalFile {
    fn size(&self) -> Option<u64> {
        Some(self.size)
    }

    async fn into_body(mut self, range: Option<ByteRange>) -> Result<ResponseBody> {
        let length = if let Some(range) = range {
            if range.start > 0 {
                self.file.seek(io::SeekFrom::Start(range.start)).await?;
            }
            range.length
        } else {
            self.size
        };
        Ok(ResponseBody::file(self.file, length))
    }
}

pub(crate) struct Upload {
    index: Arc<WorkspaceFileIndex>,
    file: tokio::fs::File,
    temp: tempfile::TempPath,
    path: PathBuf,
    started_at: String,
    labels: ActivityLabels,
    written: u64,
}

impl Writer for Upload {
    async fn append(&mut self, chunk: Bytes) -> Result<()> {
        self.file.write_all(&chunk).await?;
        self.written += chunk.len() as u64;
        Ok(())
    }

    async fn commit(mut self) -> Result<()> {
        // Tokio can defer the last write error until flush. sync_all alone can
        // successfully sync the bytes that did make it to disk.
        self.file.flush().await?;
        self.file.sync_all().await?;
        drop(self.file);
        // Once rename succeeds, retire stale snapshots even if the peer
        // disconnects before this task can resume.
        tokio::task::spawn_blocking(move || {
            // Rename replaces the final entry itself, even for a link to a directory.
            match std::fs::symlink_metadata(&self.path) {
                Ok(meta) if !meta.is_file() => {
                    return Err(Error::BadRequest("Destination is not a regular file"));
                }
                Err(err) if err.kind() != io::ErrorKind::NotFound => return Err(err.into()),
                _ => {}
            }
            std::fs::rename(&self.temp, &self.path)?;
            self.index.invalidate();
            let _ = self.temp.keep();
            append_activity_record(&PipeActivityRecord {
                id: uuid::Uuid::new_v4().to_string(),
                kind: "upload",
                status: "succeeded",
                reason: self.labels.reason,
                thread_id: self.labels.thread_id,
                thread_title: self.labels.thread_title,
                destination: Some(self.path.display().to_string()),
                bytes_transferred: Some(self.written),
                started_at: self.started_at,
                finished_at: Some(now_iso8601()),
                ..Default::default()
            });
            Ok(())
        })
        .await
        .map_err(io::Error::from)?
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn read_only_filesystem_denies_writes() {
        let error = Error::from(io::Error::from_raw_os_error(libc::EROFS));
        assert_eq!(error.response().status(), hyper::StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn a_deferred_write_error_preserves_the_destination() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        std::fs::write(&path, b"previous").unwrap();
        let temp = tempfile::NamedTempFile::new_in(dir.path())
            .unwrap()
            .into_temp_path();
        // A read-only handle makes the OS fail the last asynchronous write.
        let mut upload = Upload {
            index: Arc::default(),
            file: tokio::fs::File::open(&temp).await.unwrap(),
            temp,
            path: path.clone(),
            started_at: now_iso8601(),
            labels: ActivityLabels::default(),
            written: 0,
        };
        let save = async {
            upload.append(Bytes::from_static(b"new")).await?;
            upload.commit().await
        }
        .await;
        assert!(save.is_err());
        assert_eq!(std::fs::read(path).unwrap(), b"previous");
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}
