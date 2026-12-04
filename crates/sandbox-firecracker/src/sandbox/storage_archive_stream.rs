use std::io;
use std::path::PathBuf;

use guest_contracts::storage_stream::VSOCK_PORT;
use tokio::io::AsyncReadExt;
use tokio::net::UnixListener;
use uuid::Uuid;

use crate::paths::SockPaths;

pub(super) struct Listener {
    socket: UnixListener,
    path: PathBuf,
}

impl Listener {
    pub(super) fn bind(paths: &SockPaths) -> io::Result<Self> {
        let path = paths.vsock_dir().join(format!("vsock.sock_{VSOCK_PORT}"));
        // The provider owns the private per-VM vsock directory. An existing
        // socket belongs to another operation and cannot be replaced here.
        UnixListener::bind(&path).map(|socket| Self { socket, path })
    }

    pub(super) async fn transfer(
        self,
        stream_id: Uuid,
        source: &mut dyn sandbox::StorageArchiveStream,
    ) -> io::Result<()> {
        let (mut socket, _) = self.socket.accept().await?;
        let mut id = [0; 16];
        socket.read_exact(&mut id).await?;
        if id != *stream_id.as_bytes() {
            return Err(io::Error::other(
                "unexpected Storage archive stream identifier",
            ));
        }
        source.send(&mut socket).await
    }
}

impl Drop for Listener {
    fn drop(&mut self) {
        if let Err(error) = std::fs::remove_file(&self.path)
            && error.kind() != io::ErrorKind::NotFound
        {
            tracing::warn!(%error, "could not retire Storage archive stream");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use async_trait::async_trait;
    use tokio::io::{AsyncWrite, AsyncWriteExt};
    use tokio::net::UnixStream;

    struct Archive;

    #[async_trait]
    impl sandbox::StorageArchiveStream for Archive {
        async fn send(&mut self, output: &mut (dyn AsyncWrite + Send + Unpin)) -> io::Result<()> {
            output.write_all(b"archive").await
        }
    }

    #[tokio::test]
    async fn only_the_bound_operation_can_read_the_archive() {
        let root = tempfile::tempdir().unwrap();
        let paths = SockPaths::new(root.path().to_owned());
        std::fs::create_dir(paths.vsock_dir()).unwrap();
        let id = Uuid::new_v4();
        for matched in [false, true] {
            let listener = Listener::bind(&paths).unwrap();
            let path = listener.path.clone();
            let received = async {
                let mut socket = UnixStream::connect(&path).await.unwrap();
                let claimed_id = if matched { id } else { Uuid::nil() };
                socket.write_all(claimed_id.as_bytes()).await.unwrap();
                let mut bytes = Vec::new();
                socket.read_to_end(&mut bytes).await.unwrap();
                bytes
            };
            let mut archive = Archive;
            let (transfer, bytes) = tokio::join!(listener.transfer(id, &mut archive), received);
            assert_eq!(transfer.is_ok(), matched);
            assert_eq!(
                bytes.as_slice(),
                if matched { &b"archive"[..] } else { &[] }
            );
            assert!(!path.exists());
        }
    }
}
