use std::io;

use async_trait::async_trait;
use bytes::Bytes;
use guest_contracts::storage_manifest::Manifest;
use guest_contracts::storage_stream::{ArchiveStream, COMMITTED};
use tokio::io::{AsyncWrite, AsyncWriteExt};
use tokio::sync::{oneshot, watch};
use tokio::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;

use super::{BoundedArchiveBody, CACHE_MAX_SIZE, RunnerResult};

// Fast bodies are cheaper to stage normally when Guests compete for CPU.
// Admission waits only on the existing GET and opens no socket for them.
const BODY_OVERLAP_MIN_AGE: Duration = Duration::from_millis(100);

struct ResponsePreview {
    body: BoundedArchiveBody,
    complete: Option<Bytes>,
    started: Option<Instant>,
}

pub(super) struct MemoryStreamProducer {
    bytes: u64,
    state: watch::Sender<ResponsePreview>,
}

impl Drop for MemoryStreamProducer {
    fn drop(&mut self) {
        self.state.send_if_modified(|state| {
            if state.complete.is_some() {
                return false;
            }
            // A failed first response gives its allocation back before any
            // retry allocates another body under the same admission permit.
            state.body.bytes = Vec::new();
            true
        });
    }
}

struct MemoryStreamReader {
    bytes: u64,
    state: watch::Receiver<ResponsePreview>,
    commit: oneshot::Receiver<()>,
    cancel: CancellationToken,
}

pub(super) struct PendingMemoryStream {
    reader: MemoryStreamReader,
    commit: oneshot::Sender<()>,
}

pub(super) fn channel(
    bytes: u64,
    cancel: CancellationToken,
) -> (MemoryStreamProducer, PendingMemoryStream) {
    let (send, receive) = watch::channel(ResponsePreview {
        body: BoundedArchiveBody::new(0, CACHE_MAX_SIZE),
        complete: None,
        started: None,
    });
    let (commit, wait_commit) = oneshot::channel();
    (
        MemoryStreamProducer { bytes, state: send },
        PendingMemoryStream {
            reader: MemoryStreamReader {
                bytes,
                state: receive,
                commit: wait_commit,
                cancel,
            },
            commit,
        },
    )
}

impl PendingMemoryStream {
    pub(super) async fn into_archive(
        mut self,
        plan: &crate::storage_plan::StoragePlan,
    ) -> Option<(FreshMemoryArchive, oneshot::Sender<()>)> {
        if !self.reader.has_overlap().await {
            return None;
        }
        let mut manifest = plan.clone().into_guest_manifest();
        let [artifact] = manifest.artifacts.as_mut_slice() else {
            return None;
        };
        let stream = ArchiveStream {
            id: uuid::Uuid::new_v4(),
            bytes: self.reader.bytes,
        };
        artifact.archive_url = Some(stream.url());
        Some((
            FreshMemoryArchive {
                stream,
                manifest,
                reader: self.reader,
            },
            self.commit,
        ))
    }
}

pub(super) enum FreshResponseBody {
    Buffered(BoundedArchiveBody),
    Streamed(MemoryStreamProducer),
}

impl FreshResponseBody {
    pub(super) fn new(
        body: BoundedArchiveBody,
        producer: Option<MemoryStreamProducer>,
        response_size: u64,
    ) -> Self {
        if let Some(producer) =
            producer.filter(|p| p.bytes == response_size && !p.state.is_closed())
        {
            producer.state.send_modify(|state| {
                state.body = body;
                state.started = Some(Instant::now());
            });
            Self::Streamed(producer)
        } else {
            Self::Buffered(body)
        }
    }

    pub(super) fn append(&mut self, chunk: &[u8]) -> RunnerResult<Option<u64>> {
        match self {
            Self::Buffered(body) => body.append(chunk),
            Self::Streamed(producer) => {
                let mut result = Ok(None);
                // The original body stays in one bounded buffer. Neither a
                // slow consumer nor its socket is awaited by the fetch.
                producer.state.send_if_modified(|state| {
                    result = state.body.append(chunk);
                    matches!(&result, Ok(None))
                });
                result
            }
        }
    }

    pub(super) fn len(&self) -> RunnerResult<u64> {
        match self {
            Self::Buffered(body) => body.len(),
            Self::Streamed(producer) => producer.state.borrow().body.len(),
        }
    }

    pub(super) fn into_bytes(self) -> Bytes {
        match self {
            Self::Buffered(body) => body.into_bytes(),
            Self::Streamed(producer) => {
                let mut complete = Bytes::new();
                producer.state.send_modify(|state| {
                    complete = Bytes::from(std::mem::take(&mut state.body.bytes));
                    state.complete = Some(complete.clone());
                });
                complete
            }
        }
    }
}

/// A one-shot source and fixed Storage manifest for the speculative apply.
pub struct FreshMemoryArchive {
    /// The fixed helper's stream binding.
    pub stream: ArchiveStream,
    /// Dedicated request with the internal source substituted.
    pub manifest: Manifest,
    reader: MemoryStreamReader,
}

#[async_trait]
impl sandbox::StorageArchiveStream for FreshMemoryArchive {
    async fn send(&mut self, output: &mut (dyn AsyncWrite + Send + Unpin)) -> io::Result<()> {
        self.reader.send(output).await
    }
}

impl MemoryStreamReader {
    async fn has_overlap(&mut self) -> bool {
        let started = self
            .state
            .wait_for(|state| state.started.is_some())
            .await
            .ok()
            .and_then(|state| state.started);
        let Some(started) = started else {
            return false;
        };
        let deadline_reached = tokio::select! {
            biased;
            () = self.cancel.cancelled() => false,
            // A closed channel also retains ordinary staging after a failed
            // first response followed by a successful retry.
            _ = self.state.wait_for(|state| state.complete.is_some()) => false,
            () = tokio::time::sleep_until(started + BODY_OVERLAP_MIN_AGE) => true,
        };
        let progress = self.state.borrow();
        // Do not start a second transport when most of the body is ready.
        deadline_reached
            && progress.complete.is_none()
            && progress.body.bytes.len() as u64 <= self.bytes / 2
    }

    async fn send(&mut self, output: &mut (dyn AsyncWrite + Send + Unpin)) -> io::Result<()> {
        let cancel = self.cancel.clone();
        tokio::select! {
            biased;
            () = cancel.cancelled() => Err(io::ErrorKind::Interrupted.into()),
            result = self.transfer(output) => result,
        }
    }

    async fn transfer(&mut self, output: &mut (dyn AsyncWrite + Send + Unpin)) -> io::Result<()> {
        let mut block = vec![0; 64 * 1024];
        let length = self.bytes as usize;
        let mut sent = 0;
        while sent < length {
            let count = {
                let snapshot = self.state.borrow_and_update();
                let bytes = snapshot.complete.as_deref().unwrap_or(&snapshot.body.bytes);
                let available = bytes.get(sent..bytes.len().min(length)).unwrap_or_default();
                let count = available.len().min(block.len());
                block
                    .split_at_mut(count)
                    .0
                    .copy_from_slice(available.split_at(count).0);
                count
            };
            if count == 0 {
                self.state.changed().await.map_err(closed)?;
            } else {
                output.write_all(block.split_at(count).0).await?;
                sent += count;
            }
        }
        // Even a complete prefix may belong to a failed first response. A
        // later retry's cache publication cannot commit those earlier bytes.
        let _ = self
            .state
            .wait_for(|state| state.complete.is_some())
            .await
            .map_err(closed)?;
        (&mut self.commit).await.map_err(closed)?;
        output.write_u8(COMMITTED).await
    }
}

fn closed(error: impl Into<Box<dyn std::error::Error + Send + Sync>>) -> io::Error {
    io::Error::new(io::ErrorKind::UnexpectedEof, error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;
    use tokio::time::{Duration, timeout};

    #[tokio::test(start_paused = true)]
    async fn skips_complete_bodies_and_bodies_with_little_transfer_left() {
        for received in [3, 4] {
            let (producer, PendingMemoryStream { mut reader, .. }) =
                channel(4, CancellationToken::new());
            let mut body = FreshResponseBody::new(BoundedArchiveBody::new(4, 4), Some(producer), 4);
            assert!(body.append(&b"body"[..received]).unwrap().is_none());
            if received == 4 {
                assert_eq!(body.into_bytes(), b"body"[..]);
                assert!(!reader.has_overlap().await);
            } else {
                assert!(!reader.has_overlap().await);
                drop(body);
            }
        }
    }

    #[tokio::test]
    async fn never_commits_an_aborted_or_cancelled_response_prefix() {
        timeout(Duration::from_secs(5), async {
            for cancelled in [false, true] {
                let cancel = CancellationToken::new();
                let (producer, PendingMemoryStream { mut reader, commit }) =
                    channel(4, cancel.clone());
                let mut body =
                    FreshResponseBody::new(BoundedArchiveBody::new(4, 4), Some(producer), 4);
                assert!(body.append(b"body").unwrap().is_none());
                let (mut guest, mut host) = tokio::io::duplex(4);
                let task = tokio::spawn(async move { reader.send(&mut host).await });
                let mut prefix = [0; 4];
                guest.read_exact(&mut prefix).await.unwrap();
                assert_eq!(&prefix, b"body");
                if cancelled {
                    assert_eq!(body.into_bytes(), b"body"[..]);
                    cancel.cancel();
                } else {
                    drop(body);
                }
                let _ = commit.send(());
                let mut trailing = Vec::new();
                guest.read_to_end(&mut trailing).await.unwrap();
                assert!(trailing.is_empty());
                assert!(task.await.unwrap().is_err());
            }
        })
        .await
        .unwrap();
    }
}
