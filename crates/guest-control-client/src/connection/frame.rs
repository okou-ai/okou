//! Canonical cancellation-safe writer for every post-handshake frame.
//!
//! Admission runs under the writer lock before any bytes can be emitted. An
//! error or `Skip` leaves the stream untouched. Once writing starts, a guard
//! poisons the connection on error or cancellation because a partial frame
//! cannot safely be followed by another frame. The guard disarms only when all
//! parts of the frame have been sent. It drops before the writer lock is released.
//!
//! Callers retain ownership of encoding, admission, request/operation cleanup,
//! deadlines, and diagnostics. In particular, frame-builder callers must keep
//! their encoded buffer inside the builder gate for the entire write.

use std::borrow::Cow;
use std::io::{self, IoSlice};
use std::time::Duration;

use guest_control_proto::{StorageManifestFrame, WriteFilesFrame};
use sandbox::OperationCancellationContext;
use tokio::io::AsyncWriteExt;
use tokio::net::unix::OwnedWriteHalf;
use tokio::time::Instant;

use crate::{RequestWriteError, RequestWriteStage};

use super::{ConnectionCloseReason, Shared};

/// Linux `IOV_MAX` ceiling so high-slice-count vectored writes never trigger `EINVAL`.
const MAX_IOV_PER_WRITE: usize = 1024;

/// `Skip` is a successful no-frame outcome, decided under the writer lock.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum FrameWriteDecision {
    Write,
    Skip,
}

pub(crate) struct FrameWriteTiming {
    pub(crate) wait: Duration,
    pub(crate) write: Duration,
}

pub(crate) enum OutboundFrame<'a> {
    Bytes {
        prefix: Cow<'a, [u8]>,
        suffix: &'a [u8],
    },
    WriteFiles(WriteFilesFrame<'a>),
    StorageManifest(StorageManifestFrame<'a>),
}

async fn write_vectored_slices<'a>(
    writer: &mut OwnedWriteHalf,
    slices: impl Iterator<Item = &'a [u8]>,
    error_message: &'static str,
) -> io::Result<()> {
    let mut iovecs = Vec::with_capacity(slices.size_hint().0);
    iovecs.extend(slices.filter(|slice| !slice.is_empty()).map(IoSlice::new));
    let mut remaining = iovecs.as_mut_slice();
    while !remaining.is_empty() {
        let chunk = remaining
            .get(..remaining.len().min(MAX_IOV_PER_WRITE))
            .unwrap_or(remaining);
        let written = writer.write_vectored(chunk).await?;
        if written == 0 {
            return Err(io::Error::new(io::ErrorKind::WriteZero, error_message));
        }
        IoSlice::advance_slices(&mut remaining, written);
    }
    Ok(())
}

impl<'a> OutboundFrame<'a> {
    pub(crate) fn bytes(prefix: impl Into<Cow<'a, [u8]>>, suffix: &'a [u8]) -> Self {
        Self::Bytes {
            prefix: prefix.into(),
            suffix,
        }
    }

    async fn write_to(&self, writer: &mut OwnedWriteHalf) -> io::Result<()> {
        match self {
            Self::Bytes { prefix, suffix } => {
                writer.write_all(prefix).await?;
                if !suffix.is_empty() {
                    writer.write_all(suffix).await?;
                }
            }
            Self::WriteFiles(frame) => {
                write_vectored_slices(
                    writer,
                    frame.slices(),
                    "failed to finish writing file batch frame",
                )
                .await?;
            }
            Self::StorageManifest(frame) => {
                write_vectored_slices(
                    writer,
                    frame.slices(),
                    "failed to finish writing storage manifest frame",
                )
                .await?;
            }
        }
        Ok(())
    }
}

/// Exists only inside the possible partial-write window, while holding the writer.
struct FrameWriteGuard<'a> {
    shared: &'a Shared,
    progress: FrameWriteProgress,
    owner: Option<OperationCancellationContext>,
}

enum FrameWriteProgress {
    Pending,
    Complete,
    Failed(io::ErrorKind),
}

impl Drop for FrameWriteGuard<'_> {
    fn drop(&mut self) {
        let reason = match self.progress {
            FrameWriteProgress::Complete => return,
            FrameWriteProgress::Pending => ConnectionCloseReason::FrameWriteAbandoned,
            FrameWriteProgress::Failed(kind) => ConnectionCloseReason::FrameWriteError(kind),
        };
        self.shared.poison_connection(reason, self.owner.as_ref());
    }
}

impl Shared {
    /// Serialize admission and writing, then observe the finished write after unlocking.
    ///
    /// `pre_write` owns admission and write-start notifications. An admission
    /// error or `Skip` does not invoke `write_finished`. Wait timing excludes
    /// admission; write timing excludes poisoning, unlocking, and observation.
    pub(crate) async fn write_frame(
        &self,
        data: &[u8],
        pre_write: impl FnOnce() -> io::Result<FrameWriteDecision>,
        write_finished: impl FnOnce(FrameWriteTiming, &io::Result<()>),
    ) -> io::Result<FrameWriteDecision> {
        self.write_outbound_frame(OutboundFrame::bytes(data, &[]), pre_write, write_finished)
            .await
    }

    /// Write all parts of one frame under one admission and writer guard.
    pub(crate) async fn write_outbound_frame(
        &self,
        frame: OutboundFrame<'_>,
        pre_write: impl FnOnce() -> io::Result<FrameWriteDecision>,
        write_finished: impl FnOnce(FrameWriteTiming, &io::Result<()>),
    ) -> io::Result<FrameWriteDecision> {
        let wait_started_at = Instant::now();
        let mut writer = self.writer.lock().await;
        let wait = wait_started_at.elapsed();
        let decision = pre_write().map_err(|error| {
            RequestWriteError::into_io_error(RequestWriteStage::BeforeFrameWrite, error)
        })?;
        if decision == FrameWriteDecision::Skip {
            return Ok(FrameWriteDecision::Skip);
        }

        // Declared after the writer so cancellation poisons before unlocking.
        let mut guard = FrameWriteGuard {
            shared: self,
            progress: FrameWriteProgress::Pending,
            owner: OperationCancellationContext::current(),
        };
        let write_started_at = Instant::now();
        let result = frame.write_to(&mut writer).await;
        let write = write_started_at.elapsed();
        guard.progress = match &result {
            Ok(()) => FrameWriteProgress::Complete,
            Err(error) => FrameWriteProgress::Failed(error.kind()),
        };
        drop(guard);
        drop(writer);

        write_finished(FrameWriteTiming { wait, write }, &result);
        result.map_err(|error| {
            RequestWriteError::into_io_error(RequestWriteStage::FrameWrite, error)
        })?;
        Ok(FrameWriteDecision::Write)
    }
}
