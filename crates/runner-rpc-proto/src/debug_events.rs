//! Bounded batches of compact, newline-delimited canonical events.

use std::io;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncWrite};

use crate::stream::{Frame, MAX_DATA_BYTES, Reader, Writer};

pub const METHOD: &str = "run.debugEvents";
pub const MAX_BATCH_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_BATCH_EVENTS: usize = 32;
pub const RPC_TIMEOUT: Duration = Duration::from_secs(2);

pub async fn write_batch(writer: &mut (impl AsyncWrite + Unpin), data: &[u8]) -> io::Result<()> {
    if data.len() > MAX_BATCH_BYTES {
        return Err(crate::invalid("debug event batch too large"));
    }
    let mut writer = Writer::input(writer);
    for chunk in data.chunks(MAX_DATA_BYTES) {
        writer.send(&Frame::Data(chunk.to_vec())).await?;
    }
    writer.send(&Frame::End).await
}

pub async fn read_batch(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<Vec<u8>> {
    let mut reader = Reader::input(reader);
    let mut data = Vec::new();
    while let Some(frame) = reader.next().await? {
        match frame {
            Frame::Data(chunk) if chunk.len() <= MAX_BATCH_BYTES - data.len() => {
                data.extend_from_slice(&chunk);
            }
            Frame::End => return Ok(data),
            _ => return Err(crate::invalid("invalid debug event batch")),
        }
    }
    Err(crate::invalid("missing debug event batch end"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn reassembles_existing_frames_with_a_debug_specific_byte_cap() {
        let data = vec![b'x'; 900_000];
        let mut wire = Vec::new();
        write_batch(&mut wire, &data).await.unwrap();
        assert_eq!(read_batch(&mut wire.as_slice()).await.unwrap(), data);

        let mut wire = Vec::new();
        let mut writer = Writer::input(&mut wire);
        for _ in 0..MAX_BATCH_BYTES / MAX_DATA_BYTES {
            writer
                .send(&Frame::Data(vec![b'x'; MAX_DATA_BYTES]))
                .await
                .unwrap();
        }
        writer.send(&Frame::Data(vec![b'x'])).await.unwrap();
        assert!(read_batch(&mut wire.as_slice()).await.is_err());
    }
}
