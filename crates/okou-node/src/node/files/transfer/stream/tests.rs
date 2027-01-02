use super::*;
use crate::node::files::{
    Error,
    native::{Destination, FileAttributes, LocalFile},
    transfer::{Plan, Stamp},
};
use futures_util::FutureExt;
use serde_json::json;
use std::{
    fs,
    path::Path,
    time::{Duration, UNIX_EPOCH},
};
use tokio::io::{AsyncWriteExt, duplex};

const ATTRIBUTES: FileAttributes = FileAttributes {
    modified: UNIX_EPOCH,
    mode: rustix::fs::Mode::RWXU,
};

async fn stage(path: &Path) -> Upload {
    Destination::inspect(path.to_owned())
        .await
        .unwrap()
        .stage(None)
        .await
        .unwrap()
}

#[tokio::test]
async fn pipelined_chunks_keep_order_framing_and_payload_counts() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    let mut data = vec![0; 8 * CHUNK + 4096];
    // Cover all four transitions between raw and compressed chunks.
    let compressible = |index: usize| matches!(index % 4, 1 | 2);
    for (i, chunk) in data.as_chunks_mut::<CHUNK>().0.iter_mut().enumerate() {
        if compressible(i) {
            chunk.fill(i as u8);
        } else {
            aws_lc_rs::rand::fill(chunk).unwrap();
        }
    }
    for tail in [4095, 4096] {
        let source = &data[..8 * CHUNK + tail];
        fs::write(&path, source).unwrap();
        let file = tokio::fs::File::open(&path).await.unwrap();
        let (mut writer, mut reader) = duplex(64 * 1024);
        let send = async move { copy(file, source.len() as u64, &mut writer).await.unwrap() };
        let receive = async {
            let mut decoder = block::Decoder::default();
            let mut counted = 0;
            for (i, expected) in source.chunks(CHUNK).enumerate() {
                let (chunk, encoded) = decoder.read(&mut reader, expected.len()).await.unwrap();
                assert_eq!(&chunk[..], expected);
                assert_eq!(
                    encoded < expected.len() as u64,
                    compressible(i) || expected.len() == 4096
                );
                counted += encoded;
            }
            assert_eq!(reader.read(&mut [0]).await.unwrap(), 0);
            counted
        };
        let (payload, counted) = tokio::join!(send, receive);
        assert_eq!(payload, counted);
    }
}

#[test]
fn an_expanding_frame_keeps_the_slot_bounded_and_the_encoder_reusable() {
    // A compressible sample does not guarantee that the whole chunk fits.
    let mut encoder = zstd::bulk::Compressor::new(1).unwrap();
    let mut wire = Vec::with_capacity(CHUNK);
    let mut data = vec![0; CHUNK];
    aws_lc_rs::rand::fill(&mut data).unwrap();
    assert!(!compress_chunk(&mut encoder, &data, &mut wire).unwrap());
    assert_eq!(wire.capacity(), CHUNK);
    data.fill(0);
    wire.clear();
    assert!(compress_chunk(&mut encoder, &data, &mut wire).unwrap());
    assert_eq!(zstd::bulk::decompress(&wire, CHUNK).unwrap(), data);
}

#[tokio::test]
async fn incompressible_stream_reads_full_chunks_and_keeps_compressed_scratch_unallocated() {
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };

    struct CountingReader {
        data: Vec<u8>,
        pos: usize,
        reads: Arc<AtomicUsize>,
    }

    impl std::io::Read for CountingReader {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            self.reads.fetch_add(1, Ordering::Relaxed);
            let n = buf.len().min(self.data.len() - self.pos);
            buf[..n].copy_from_slice(&self.data[self.pos..self.pos + n]);
            self.pos += n;
            Ok(n)
        }
    }

    let mut data = vec![0u8; 4 * CHUNK + 5000];
    aws_lc_rs::rand::fill(&mut data).unwrap();

    // Public send_chunks entry point: one full read per chunk and exact raw framing.
    let send_reads = Arc::new(AtomicUsize::new(0));
    let reader = CountingReader {
        data: data.clone(),
        pos: 0,
        reads: send_reads.clone(),
    };
    let (mut writer, mut peer) = duplex(64 * 1024);
    let total_len = data.len() as u64;
    let expected = data.clone();
    let (sent, ()) = tokio::join!(
        async move { send_chunks(reader, total_len, &mut writer).await.unwrap() },
        async move {
            let mut decoder = block::Decoder::default();
            for chunk in expected.chunks(CHUNK) {
                let (decoded, encoded) = decoder.read(&mut peer, chunk.len()).await.unwrap();
                assert_eq!(&decoded[..], chunk);
                assert_eq!(encoded, chunk.len() as u64);
            }
            assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        }
    );
    assert_eq!(sent, data.len() as u64);
    assert_eq!(send_reads.load(Ordering::Relaxed), 5);

    // Direct prepare_chunk invariant: compressed scratch stays unallocated on incompressible chunks.
    let prep_reads = Arc::new(AtomicUsize::new(0));
    let mut reader = CountingReader {
        data: data.clone(),
        pos: 0,
        reads: prep_reads.clone(),
    };
    let mut encoder = zstd::bulk::Compressor::new(1).unwrap();
    let mut raw = vec![0u8; CHUNK];
    let mut probe = Vec::with_capacity(PROBE_SAMPLE);
    let mut compressed = Vec::new();
    let mut backoff = ProbeBackoff::default();
    let mut reconstructed = Vec::with_capacity(data.len());

    let mut left = data.len();
    while left > 0 {
        let len = left.min(CHUNK);
        let prepared = prepare_chunk(
            &mut reader,
            &mut encoder,
            &mut raw,
            &mut probe,
            &mut compressed,
            len,
            &mut backoff,
        )
        .unwrap();
        assert!(matches!(prepared, PreparedChunk::Raw));
        assert_eq!(compressed.capacity(), 0);
        reconstructed.extend_from_slice(&raw[..len]);
        left -= len;
    }

    assert_eq!(prep_reads.load(Ordering::Relaxed), 5);
    assert_eq!(reconstructed, data);
}

#[test]
fn probe_backoff_skips_incompressible_streaks_and_resets_on_compressible() {
    let mut backoff = ProbeBackoff::default();
    // First 3 raw chunks are probed; the 3rd arms the 15-chunk skip window.
    for _ in 0..INCOMPRESSIBLE_STREAK_TRIGGER {
        assert!(backoff.should_probe());
        backoff.record(false);
    }
    for _ in 0..INCOMPRESSIBLE_SKIP_CHUNKS {
        assert!(!backoff.should_probe());
    }
    // Chunk 18 re-probes; hitting a compressible chunk resets streak and backoff immediately.
    assert!(backoff.should_probe());
    backoff.record(true);
    for _ in 0..INCOMPRESSIBLE_STREAK_TRIGGER {
        assert!(backoff.should_probe());
        backoff.record(false);
    }
    assert!(!backoff.should_probe());
}

#[tokio::test]
async fn read_ahead_detects_truncation_while_the_first_write_is_blocked() {
    let file = tempfile::tempfile().unwrap();
    file.set_len(CHUNK as u64).unwrap();
    let (mut writer, _blocked) = duplex(1);
    let result = tokio::time::timeout(
        Duration::from_secs(5),
        send_chunks(file, block::MAX_BYTES + 1, &mut writer),
    )
    .await
    .unwrap();
    assert!(
        matches!(result, Err(TransferError::Io(e)) if e.kind() == io::ErrorKind::UnexpectedEof)
    );
}

#[tokio::test]
async fn large_file_chunks_require_an_exact_final_tail() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let part = zstd::bulk::compress(&vec![0; CHUNK], 1).unwrap();
    let short = zstd::bulk::compress(&[7; 4095], 1).unwrap();
    let tail = zstd::bulk::compress(&[7; 4096], 1).unwrap();
    for (length, bytes, valid) in [
        (0, &[][..], false),
        (4097, &[][..], false),
        (4, &b"bad!"[..], false),
        (short.len(), short.as_slice(), false),
        (4096, &b"truncated"[..], false),
        (tail.len(), tail.as_slice(), true),
    ] {
        fs::write(&path, b"old").unwrap();
        let (mut peer, mut io) = duplex(4096);
        for _ in 0..8 {
            peer.write_u32(part.len() as u32).await.unwrap();
            peer.write_all(&part).await.unwrap();
        }
        peer.write_u32(length as u32).await.unwrap();
        peer.write_all(bytes).await.unwrap();
        peer.shutdown().await.unwrap();

        let size = block::MAX_BYTES + 4096;
        let mut upload = stage(&path).await;
        let result = read_data(&mut io, &mut upload, size).await;
        if valid {
            result.unwrap();
            upload.finish(Some(ATTRIBUTES)).await.unwrap();
            let data = fs::read(&path).unwrap();
            assert_eq!(data.len() as u64, size);
            assert_eq!(&data[block::MAX_BYTES as usize..], &[7; 4096]);
        } else {
            assert!(result.is_err());
            drop(upload);
            assert_eq!(fs::read(&path).unwrap(), b"old");
        }
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn double_buffered_read_data_streams_mixed_chunks_and_cleans_up_on_midstream_abort() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("big.bin");
    fs::write(&path, b"original").unwrap();

    // 10 MiB + 1234 B mixing raw (incompressible) and compressed chunks.
    let mut source = vec![0u8; 10 * CHUNK + 1234];
    for (i, chunk) in source.as_chunks_mut::<CHUNK>().0.iter_mut().enumerate() {
        if i % 2 == 0 {
            aws_lc_rs::rand::fill(chunk).unwrap();
        } else {
            chunk.fill((i as u8).wrapping_mul(17));
        }
    }
    let tail_start = 10 * CHUNK;
    aws_lc_rs::rand::fill(&mut source[tail_start..]).unwrap();

    let total_len = source.len() as u64;

    // Happy path: full double-buffered read_data + finish produces exact bytes.
    let (mut writer, mut reader) = duplex(64 * 1024);
    let src_clone = source.clone();
    let send = async move {
        send_chunks(io::Cursor::new(src_clone), total_len, &mut writer)
            .await
            .unwrap()
    };
    let mut upload = stage(&path).await;
    let receive = async {
        read_data(&mut reader, &mut upload, total_len)
            .await
            .unwrap()
    };
    let (sent, received) = tokio::join!(send, receive);
    assert_eq!(sent, received);
    upload.finish(Some(ATTRIBUTES)).await.unwrap();
    assert_eq!(fs::read(&path).unwrap(), source);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);

    // Mid-stream truncation after 3 chunks fails read_data, refuses finish, and cleans up stage.
    let (mut writer, mut reader) = duplex(64 * 1024);
    let trunc_src = source.clone();
    let truncated_send = async move {
        for chunk in trunc_src.chunks(CHUNK).take(3) {
            writer.write_u32(chunk.len() as u32).await.unwrap();
            writer.write_all(chunk).await.unwrap();
        }
        writer.write_u32(CHUNK as u32).await.unwrap();
        writer
            .write_all(&trunc_src[3 * CHUNK..3 * CHUNK + 4096])
            .await
            .unwrap();
        writer.shutdown().await.unwrap();
    };
    let mut abort_upload = stage(&path).await;
    let ((), result) = tokio::join!(
        truncated_send,
        read_data(&mut reader, &mut abort_upload, total_len)
    );
    assert!(result.is_err());
    // File handle was not restored after error; attempting finish must fail closed and unlink stage.
    assert!(abort_upload.finish(Some(ATTRIBUTES)).await.is_err());
    assert_eq!(fs::read(&path).unwrap(), source);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn download_cannot_move_to_a_new_parent_while_waiting_for_the_offer() {
    let dir = tempfile::tempdir().unwrap();
    let parent = dir.path().join("dest");
    let moved = dir.path().join("old");
    fs::create_dir(&parent).unwrap();
    let destination = Destination::inspect(parent.join("file")).await.unwrap();
    fs::rename(&parent, &moved).unwrap();
    fs::create_dir(&parent).unwrap();
    let pending = destination.stage(None).await.unwrap();
    assert!(pending.finish(Some(ATTRIBUTES)).await.is_err());
    assert_eq!(fs::read_dir(parent).unwrap().count(), 0);
    assert_eq!(fs::read_dir(moved).unwrap().count(), 0);
}

#[tokio::test]
async fn receiver_failure_unblocks_a_flow_controlled_sender() {
    use std::io::Seek;

    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    for (size, consumed) in [(8, 1), (8, 8), (block::MAX_BYTES + 1, 5)] {
        fs::File::create(&path).unwrap().set_len(size).unwrap();
        let source = LocalFile::open(&path).await.unwrap();
        let mut cursor = source.file.try_clone().await.unwrap().into_std().await;
        let (mut peer, io) = duplex(1);
        let reject = async {
            peer.read_exact(&mut vec![0; consumed]).await.unwrap();
            frame::write_json(
                &mut peer,
                &json!({"failed": Error::InsufficientSpace.details().1}),
            )
            .await
            .unwrap();
        };
        let (reader, mut writer) = tokio::io::split(io);
        let send = commit(reader, async {
            copy(source.file, size, &mut writer).await?;
            Ok(writer)
        });
        let (result, ()) =
            tokio::time::timeout(Duration::from_secs(5), async { tokio::join!(send, reject) })
                .await
                .unwrap();
        assert!(
            matches!(result, Err(TransferError::Rejected(error)) if error.contains("insufficient_space"))
        );
        // The peer has not drained the first frame. At most one further
        // chunk can have been read from the shared file description.
        assert!(cursor.stream_position().unwrap() <= 2 * CHUNK as u64);
    }
}

#[tokio::test]
async fn a_broken_next_offer_cannot_mask_the_current_receipt() {
    async fn broken_offer(reply: Option<Value>, delayed: bool) -> TransferError {
        let (reader, mut receipts) = duplex(256);
        let (writer, mut peer) = duplex(256);
        let mut send = Box::pin(commit_then(
            reader,
            async { Ok(writer) },
            |mut writer| async move { Ok(frame::write_json(&mut writer, &"x".repeat(512)).await?) },
            |_| async { Ok(()) },
        ));
        // Stop accepting data midway through the next offer.
        assert!(futures_util::poll!(&mut send).is_pending());
        assert_eq!(frame::read_json::<String>(&mut peer).await.unwrap(), COMMIT);
        drop(peer);
        if delayed {
            assert!(futures_util::poll!(&mut send).is_pending());
        }
        if let Some(reply) = reply {
            frame::write_json(&mut receipts, &reply).await.unwrap();
        }
        drop(receipts);
        send.await.unwrap_err()
    }

    for delayed in [false, true] {
        let failure = json!({"failed": Error::InsufficientSpace.details().1});
        assert!(matches!(
            broken_offer(Some(failure), delayed).await,
            TransferError::Rejected(msg) if msg.contains("insufficient_space")
        ));
        assert!(matches!(
            broken_offer(Some(json!(COMMITTED)), delayed).await,
            TransferError::Io(_)
        ));
        assert!(matches!(
            broken_offer(None, delayed).await,
            TransferError::UnknownOutcome
        ));
    }
}

#[tokio::test]
async fn every_commit_boundary_including_flush_handles_early_replies() {
    use std::{
        pin::Pin,
        task::{Context, Poll},
    };

    // Accept a prefix of the frame, then apply backpressure indefinitely.
    struct Blocked(usize);
    impl AsyncWrite for Blocked {
        fn poll_write(
            mut self: Pin<&mut Self>,
            _: &mut Context<'_>,
            data: &[u8],
        ) -> Poll<io::Result<usize>> {
            if self.0 == 0 {
                return Poll::Pending;
            }
            let n = self.0.min(data.len());
            self.0 -= n;
            Poll::Ready(Ok(n))
        }
        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Pending
        }
        fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
            Poll::Pending
        }
    }

    for prefix in 0..=4 + serde_json::to_vec(COMMIT).unwrap().len() {
        for success in [true, false] {
            let (reader, mut peer) = duplex(512);
            let mut writer = Blocked(prefix);
            let mut send = Box::pin(commit(reader, async { Ok(&mut writer) }));
            assert!(futures_util::poll!(&mut send).is_pending());
            let reply = if success {
                json!(COMMITTED)
            } else {
                json!({"failed": Error::InsufficientSpace.details().1})
            };
            frame::write_json(&mut peer, &reply).await.unwrap();
            let result = send
                .now_or_never()
                .expect("must process receipt during backpressure");
            assert_eq!(writer.0, 0);
            if success {
                assert!(matches!(result, Err(TransferError::UnknownOutcome)));
            } else {
                assert!(
                    matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("insufficient_space"))
                );
            }
        }
    }
}

#[tokio::test]
async fn a_partial_commit_cannot_be_acknowledged_as_successful() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    fs::write(&path, b"file").unwrap();
    let source = LocalFile::open(&path).await.unwrap();
    let (mut peer, io) = duplex(1);
    let respond = async move {
        peer.read_exact(&mut [0; 4]).await.unwrap();
        // Read only the length. The one-byte window cannot hold the commit body.
        assert_eq!(peer.read_u32().await.unwrap(), 8);
        frame::write_json(&mut peer, &"committed").await.unwrap();
    };
    let (reader, mut writer) = tokio::io::split(io);
    let send = commit(reader, async {
        copy(source.file, 4, &mut writer).await?;
        Ok(writer)
    });
    let (result, ()) = tokio::time::timeout(Duration::from_secs(5), async {
        tokio::join!(send, respond)
    })
    .await
    .unwrap();
    assert!(
        matches!(result, Err(TransferError::UnknownOutcome)),
        "{result:?}"
    );
}

#[tokio::test]
async fn missing_or_malformed_receipt_after_commit_is_an_unknown_outcome() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    fs::write(&path, b"file").unwrap();
    for reply in [
        None,
        Some(json!({"committed": null})),
        Some(json!({"failed": null})),
        Some(json!({"failed": {"message": "missing code"}})),
        Some(json!({"failed": {"code": "conflict"}})),
    ] {
        let source = LocalFile::open(&path).await.unwrap();
        let (mut peer, io) = duplex(256);
        let respond = async move {
            peer.read_exact(&mut [0; 4]).await.unwrap();
            assert_eq!(
                frame::read_json::<String>(&mut peer).await.unwrap(),
                "commit"
            );
            if let Some(reply) = reply {
                frame::write_json(&mut peer, &reply).await.unwrap();
            }
        };
        let (reader, mut writer) = tokio::io::split(io);
        let send = commit(reader, async {
            copy(source.file, 4, &mut writer).await?;
            Ok(writer)
        });
        let (result, ()) = tokio::join!(send, respond);
        assert!(
            matches!(result, Err(TransferError::UnknownOutcome)),
            "{result:?}"
        );
    }
}

#[test]
fn quick_check_avoids_ambiguous_times_and_rejects_invalid_metadata() {
    let coarse = Stamp {
        size: 3,
        mtime: -1,
        mtime_ns: 0,
    };
    assert_eq!(coarse.plan(Some(coarse)), Plan::Compare);
    let large = Stamp {
        size: 4097,
        ..coarse
    };
    assert_eq!(large.plan(Some(large)), Plan::Compare);
    assert_eq!(large.plan(None), Plan::Copy);
    assert_eq!(large.plan(Some(coarse)), Plan::Copy);
    assert_eq!(large.plan(Some(Stamp { mtime: 0, ..large })), Plan::Copy);
    assert_eq!(
        large.plan(Some(Stamp {
            mtime_ns: 1,
            ..large
        })),
        Plan::Copy
    );
    let precise = Stamp {
        mtime_ns: 500_000_000,
        ..coarse
    };
    assert_eq!(
        precise.modified().unwrap(),
        UNIX_EPOCH - Duration::from_millis(500)
    );
    assert_eq!(precise.plan(Some(precise)), Plan::Skip);
    assert_eq!(precise.plan(Some(Stamp { size: 4, ..precise })), Plan::Copy);
    assert!(
        Stamp {
            mtime_ns: 1_000_000_000,
            ..coarse
        }
        .modified()
        .is_err()
    );
}
