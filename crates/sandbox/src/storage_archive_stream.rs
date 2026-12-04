use std::io;

use async_trait::async_trait;
use tokio::io::AsyncWrite;

/// One borrowed source for the fixed Guest Storage helper.
#[async_trait]
pub trait StorageArchiveStream: Send {
    /// Send exactly the announced bytes, followed by the cache publication byte
    /// on success. A producer failure closes the stream before publication.
    async fn send(&mut self, output: &mut (dyn AsyncWrite + Send + Unpin)) -> io::Result<()>;
}
