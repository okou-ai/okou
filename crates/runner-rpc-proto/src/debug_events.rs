//! Bounded batches of compact, newline-delimited canonical events.

use std::io;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncWrite};

use crate::stream::{Reader, Writer};

pub const METHOD: &str = "run.debugEvents";
pub const MAX_BATCH_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_BATCH_EVENTS: usize = 32;
pub const RPC_TIMEOUT: Duration = Duration::from_secs(2);

pub async fn write_batch(writer: &mut (impl AsyncWrite + Unpin), data: &[u8]) -> io::Result<()> {
    if data.len() > MAX_BATCH_BYTES {
        return Err(crate::invalid("debug event batch too large"));
    }
    Writer::input(writer).write_input(data).await
}

pub async fn read_batch(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<Vec<u8>> {
    Reader::input(reader).read_input(MAX_BATCH_BYTES).await
}
