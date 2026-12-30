use super::*;
use crate::node::files::transfer::{Plan, Stamp};
use futures_util::FutureExt;
use serde_json::json;
use std::fs;
use std::time::{Duration, UNIX_EPOCH};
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
async fn payload_without_sender_confirmation_never_publishes() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    fs::write(&path, b"old").unwrap();
    for (payload, finish) in [
        (b"n".as_slice(), None),
        (b"new", None),
        (b"new", Some(json!({"commit": null}))),
    ] {
        let (mut peer, io) = duplex(1024);
        peer.write_all(payload).await.unwrap();
        if let Some(finish) = finish {
            frame::write_json(&mut peer, &finish).await.unwrap();
        }
        peer.shutdown().await.unwrap();
        assert!(
            receive(io, stage(&path).await, 3, ATTRIBUTES)
                .await
                .is_err()
        );
        assert_eq!(fs::read(&path).unwrap(), b"old");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn large_file_commit_requires_an_exact_final_chunk() {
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
        let (mut peer, io) = duplex(4096);
        for _ in 0..8 {
            peer.write_u32(part.len() as u32).await.unwrap();
            peer.write_all(&part).await.unwrap();
        }
        peer.write_u32(length as u32).await.unwrap();
        peer.write_all(bytes).await.unwrap();
        // A missing commit would reject even a correctly decoded tail.
        frame::write_json(&mut peer, &COMMIT).await.unwrap();
        peer.shutdown().await.unwrap();

        let size = block::MAX_BYTES + 4096;
        let result = receive(io, stage(&path).await, size, ATTRIBUTES).await;
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        if valid {
            result.unwrap();
            assert_eq!(reply, COMMITTED);
            let data = fs::read(&path).unwrap();
            assert_eq!(data.len() as u64, size);
            assert_eq!(&data[block::MAX_BYTES as usize..], &[7; 4096]);
        } else {
            assert!(result.is_err());
            assert!(reply.pointer("/failed/code").is_some());
            assert_eq!(fs::read(&path).unwrap(), b"old");
        }
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn cancelling_a_stalled_transfer_only_discards_its_own_stage() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    let other = stage(&path).await;
    let (_peer, io) = duplex(1);
    assert!(
        receive(io, stage(&path).await, 1, ATTRIBUTES)
            .now_or_never()
            .is_none()
    );
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    other.finish(None).await.unwrap();
    assert_eq!(fs::read(path).unwrap(), b"");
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
async fn competing_create_or_replacement_survives_commit() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    for content in [b"created".as_slice(), b"changed again"] {
        let pending = stage(&path).await;
        fs::write(&path, content).unwrap();
        let (mut peer, io) = duplex(1024);
        peer.write_all(b"new").await.unwrap();
        frame::write_json(&mut peer, &"commit").await.unwrap();
        assert!(receive(io, pending, 3, ATTRIBUTES).await.is_err());
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert!(reply.pointer("/failed/code").is_some_and(Value::is_string));
        assert_eq!(fs::read(&path).unwrap(), content);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn replaced_source_aborts_even_after_the_original_bytes_were_read() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    fs::write(&path, b"original").unwrap();
    let source = LocalFile::open(&path).await.unwrap();
    let (mut peer, io) = duplex(1);
    let change = async {
        assert_eq!(peer.read_u8().await.unwrap(), b'o');
        fs::rename(&path, dir.path().join("before")).unwrap();
        fs::write(&path, b"modified").unwrap();
        peer.read_exact(&mut [0; 7]).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "sourceChanged"
        );
    };
    let (result, ()) = tokio::join!(send(io, source, &path, false), change);
    assert!(matches!(result, Err(TransferError::Rejected(_))));
}

#[tokio::test]
async fn comparison_requires_a_boolean_and_a_stable_source() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    let data = vec![7; 4097];
    fs::write(&path, &data).unwrap();
    for reply in [json!("true"), json!(true)] {
        let source = LocalFile::open(&path).await.unwrap();
        let (mut peer, io) = duplex(256);
        let compare = async {
            let mut hash = [0; 32];
            peer.read_exact(&mut hash).await.unwrap();
            assert_eq!(hash, <[u8; 32]>::from(Sha256::digest(&data)));
            if reply.is_boolean() {
                fs::rename(&path, dir.path().join("old")).unwrap();
                fs::write(&path, b"replacement").unwrap();
            }
            frame::write_json(&mut peer, &reply).await.unwrap();
            if reply.is_boolean() {
                assert_eq!(
                    frame::read_json::<String>(&mut peer).await.unwrap(),
                    "sourceChanged"
                );
            }
        };
        let (result, ()) = tokio::join!(send(io, source, &path, true), compare);
        if reply.is_boolean() {
            assert!(matches!(result, Err(TransferError::Rejected(_))));
        } else {
            assert!(matches!(result, Err(TransferError::Io(_))));
        }
    }
}

#[tokio::test]
async fn comparison_cannot_skip_a_download_if_the_sender_detects_a_change() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    let target = dir.path().join("target");
    let data = vec![7; 4097];
    fs::write(&path, &data).unwrap();
    fs::write(&target, &data).unwrap();
    let source = LocalFile::open(&path).await.unwrap();
    let dest = Destination::inspect(target.clone()).await.unwrap();
    let (io, mut peer) = duplex(256);
    let download = async {
        // Hold the digest in transit until the source has been replaced.
        let mut hash = [0; 32];
        peer.read_exact(&mut hash).await.unwrap();
        fs::rename(&path, dir.path().join("old")).unwrap();
        fs::write(&path, vec![8; data.len()]).unwrap();
        let (read, write) = tokio::io::split(peer);
        let stream = tokio::io::join(hash.as_slice().chain(read), write);
        receive_checked(stream, dest, None, data.len() as u64, ATTRIBUTES).await
    };
    let (sent, received) = tokio::join!(send(io, source, &path, true), download);
    assert!(matches!(sent, Err(TransferError::Rejected(_))));
    assert!(
        matches!(received, Err(TransferError::Rejected(error)) if error.contains("Source changed"))
    );
    assert_eq!(fs::read(target).unwrap(), data);
}

#[tokio::test]
async fn comparison_requires_confirmation_after_a_fragmented_digest() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("target");
    let data = vec![3; 4097];
    fs::write(&path, &data).unwrap();
    let hash = Sha256::digest(&data);
    for reply in [
        None,
        Some(json!({"unchanged": null})),
        Some(json!("committed")),
        Some(json!("unchanged")),
    ] {
        let dest = Destination::inspect(path.clone()).await.unwrap();
        // Force the receiver to assemble the digest one byte at a time.
        let (mut peer, io) = duplex(1);
        let confirmed = reply == Some(json!("unchanged"));
        let respond = async {
            peer.write_all(&hash).await.unwrap();
            assert!(frame::read_json::<bool>(&mut peer).await.unwrap());
            if let Some(reply) = reply {
                frame::write_json(&mut peer, &reply).await.unwrap();
            }
            peer.shutdown().await.unwrap();
        };
        let (result, ()) = tokio::join!(
            receive_checked(io, dest, None, data.len() as u64, ATTRIBUTES),
            respond
        );
        if confirmed {
            assert!(matches!(result, Ok(Outcome::Skipped)));
        } else {
            assert!(result.is_err());
        }
        assert_eq!(fs::read(&path).unwrap(), data);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn comparison_stops_reading_the_source_when_the_peer_is_gone() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    fs::File::create(&path)
        .unwrap()
        .set_len(8 * 1024 * 1024)
        .unwrap();
    let source = LocalFile::open(&path).await.unwrap();
    // A duplicate descriptor shares the read offset with the sender.
    let mut monitor = source.file.try_clone().await.unwrap();
    let (io, peer) = duplex(256);
    drop(peer);
    assert!(send(io, source, &path, true).await.is_err());
    assert_eq!(monitor.stream_position().await.unwrap(), 0);
}

#[tokio::test]
async fn comparison_stops_on_cancellation_during_or_after_the_digest() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("destination");
    let size = 8 * 1024 * 1024;
    fs::File::create(&path).unwrap().set_len(size).unwrap();
    for len in [31, 32] {
        let dest = Destination::inspect(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(256);
        peer.write_all(&vec![0; len]).await.unwrap();
        peer.shutdown().await.unwrap();
        assert!(
            receive_checked(io, dest, None, size, ATTRIBUTES)
                .await
                .is_err()
        );
        // Even a complete digest still requires a payload or a match confirmation.
        assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn comparison_rejects_a_replaced_destination_before_replying() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("destination");
    let data = vec![3; 4097];
    fs::write(&path, &data).unwrap();
    let dest = Destination::inspect(path.clone()).await.unwrap();
    // Even an identical replacement is no longer the file we inspected.
    fs::write(dir.path().join("new"), &data).unwrap();
    fs::rename(dir.path().join("new"), &path).unwrap();
    let (mut peer, io) = duplex(256);
    peer.write_all(&Sha256::digest(&data)).await.unwrap();
    let observe = async move { peer.read(&mut [0]).await.unwrap() };
    let (result, received) = tokio::join!(
        receive_checked(io, dest, None, data.len() as u64, ATTRIBUTES),
        observe,
    );
    assert!(matches!(result, Err(TransferError::Rejected(_))));
    assert_eq!(received, 0);
    assert_eq!(fs::read(&path).unwrap(), data);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn receiver_failure_unblocks_a_flow_controlled_sender() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    for (size, consumed) in [(8, 1), (8, 8), (block::MAX_BYTES + 1, 5)] {
        fs::File::create(&path).unwrap().set_len(size).unwrap();
        let source = LocalFile::open(&path).await.unwrap();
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
        let (result, ()) = tokio::time::timeout(Duration::from_secs(5), async {
            tokio::join!(send(io, source, &path, false), reject)
        })
        .await
        .unwrap();
        assert!(
            matches!(result, Err(TransferError::Rejected(error)) if error.contains("insufficient_space"))
        );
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
    let (result, ()) = tokio::time::timeout(Duration::from_secs(5), async {
        tokio::join!(send(io, source, &path, false), respond)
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
        let (result, ()) = tokio::join!(send(io, source, &path, false), respond);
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

fn deterministic_test_bytes(len: usize, seed: u8) -> Vec<u8> {
    let mut out = vec![0u8; len];
    let mut state: u64 = 0x517C_C1B7_2722_0A95 ^ u64::from(seed);
    for b in &mut out {
        state = state
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1);
        *b = (state >> 56) as u8;
    }
    out
}

#[tokio::test]
async fn delta_round_trip_transfers_edited_file_and_preserves_attributes() {
    let dir = tempfile::tempdir().unwrap();
    let src_path = dir.path().join("source");
    let dst_path = dir.path().join("dest");

    let base = deterministic_test_bytes(512 * 1024 + 123, 1);
    let mut edited = base.clone();
    for b in &mut edited[128 * 1024..128 * 1024 + 4096] {
        *b ^= 0x5a;
    }
    fs::write(&dst_path, &base).unwrap();
    fs::write(&src_path, &edited).unwrap();

    let source = LocalFile::open(&src_path).await.unwrap();
    let dest = Destination::inspect(dst_path.clone()).await.unwrap();
    let old = dest.existing.unwrap();
    let stage = dest.stage(None).await.unwrap();

    let (sender_io, receiver_io) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send_delta(sender_io, source, &src_path),
        receive_delta(
            receiver_io,
            dst_path.clone(),
            old,
            stage,
            edited.len() as u64,
            ATTRIBUTES
        ),
    );
    assert_eq!(sent.unwrap(), Outcome::Transferred(edited.len() as u64));
    assert_eq!(received.unwrap(), Outcome::Transferred(edited.len() as u64));
    assert_eq!(fs::read(&dst_path).unwrap(), edited);
    assert_eq!(
        fs::metadata(&dst_path).unwrap().modified().unwrap(),
        ATTRIBUTES.modified
    );
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 2);
}

#[tokio::test]
async fn delta_rejects_stale_basis_without_publishing_or_leaking_stage() {
    let dir = tempfile::tempdir().unwrap();
    let src_path = dir.path().join("source");
    let dst_path = dir.path().join("dest");

    let base = deterministic_test_bytes(64 * 1024, 2);
    let mut edited = base.clone();
    edited[0] ^= 0xff;
    let concurrent = deterministic_test_bytes(64 * 1024, 9);

    fs::write(&dst_path, &base).unwrap();
    fs::write(&src_path, &edited).unwrap();

    let source = LocalFile::open(&src_path).await.unwrap();
    let dest = Destination::inspect(dst_path.clone()).await.unwrap();
    let old = dest.existing.unwrap();
    let stage = dest.stage(None).await.unwrap();

    // Replace the destination before receive_delta opens its basis.
    let tmp_swap = dir.path().join("swap");
    fs::write(&tmp_swap, &concurrent).unwrap();
    fs::rename(&tmp_swap, &dst_path).unwrap();

    let (sender_io, receiver_io) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send_delta(sender_io, source, &src_path),
        receive_delta(
            receiver_io,
            dst_path.clone(),
            old,
            stage,
            edited.len() as u64,
            ATTRIBUTES
        ),
    );
    assert!(
        matches!(sent, Err(TransferError::Rejected(ref msg)) if msg.contains("version_mismatch")),
        "{sent:?}"
    );
    assert!(matches!(received, Err(TransferError::Rejected(_))));
    assert_eq!(fs::read(&dst_path).unwrap(), concurrent);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 2);
}

#[tokio::test]
async fn delta_rejects_corrupt_ops_and_digest_mismatch() {
    let dir = tempfile::tempdir().unwrap();
    let dst_path = dir.path().join("dest");
    let base = deterministic_test_bytes(32 * 1024, 3);
    fs::write(&dst_path, &base).unwrap();

    for mode in ["bad_opcode", "oob_block", "bad_digest"] {
        let dest = Destination::inspect(dst_path.clone()).await.unwrap();
        let old = dest.existing.unwrap();
        let stage = dest.stage(None).await.unwrap();
        let (mut peer, receiver_io) = duplex(64 * 1024);

        let fake_sender = async {
            let raw_sig = delta::read_signature_frame(&mut peer).await.unwrap();
            let mut slice = raw_sig.as_slice();
            let sig = delta::Signature::decode_from(&mut slice).unwrap();
            assert!(slice.is_empty());
            match mode {
                "bad_opcode" => {
                    let bad = [0x99u8];
                    peer.write_u32(bad.len() as u32).await.unwrap();
                    peer.write_u32(bad.len() as u32).await.unwrap();
                    peer.write_all(&bad).await.unwrap();
                    peer.write_u32(0).await.unwrap();
                    peer.write_all(&[0u8; 32]).await.unwrap();
                }
                "oob_block" => {
                    let mut bad = vec![0x01u8];
                    bad.extend_from_slice(&999_999u32.to_be_bytes());
                    bad.extend_from_slice(&1u32.to_be_bytes());
                    peer.write_u32(bad.len() as u32).await.unwrap();
                    peer.write_u32(bad.len() as u32).await.unwrap();
                    peer.write_all(&bad).await.unwrap();
                    peer.write_u32(0).await.unwrap();
                    peer.write_all(&[0u8; 32]).await.unwrap();
                }
                _ => {
                    let (ops, mut digest) = delta::encode_slice(&base, sig);
                    digest[0] ^= 0xff;
                    peer.write_u32(ops.len() as u32).await.unwrap();
                    peer.write_u32(ops.len() as u32).await.unwrap();
                    peer.write_all(&ops).await.unwrap();
                    peer.write_u32(0).await.unwrap();
                    peer.write_all(&digest).await.unwrap();
                }
            }
            let _ = frame::write_json(&mut peer, &COMMIT).await;
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert!(
                reply.pointer("/failed/code").is_some_and(Value::is_string),
                "{mode}: {reply}"
            );
        };

        let (result, ()) = tokio::join!(
            receive_delta(
                receiver_io,
                dst_path.clone(),
                old,
                stage,
                base.len() as u64,
                ATTRIBUTES
            ),
            fake_sender
        );
        assert!(result.is_err(), "{mode} should fail");
        assert_eq!(fs::read(&dst_path).unwrap(), base);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn delta_cancellation_during_signature_or_payload_cleans_stage() {
    let dir = tempfile::tempdir().unwrap();
    let dst_path = dir.path().join("dest");
    let base = deterministic_test_bytes(64 * 1024, 4);
    fs::write(&dst_path, &base).unwrap();

    // Case 1: peer closes before receiving signature.
    let dest = Destination::inspect(dst_path.clone()).await.unwrap();
    let old = dest.existing.unwrap();
    let stage = dest.stage(None).await.unwrap();
    let (peer, receiver_io) = duplex(16);
    drop(peer);
    assert!(
        receive_delta(
            receiver_io,
            dst_path.clone(),
            old,
            stage,
            base.len() as u64,
            ATTRIBUTES
        )
        .await
        .is_err()
    );
    assert_eq!(fs::read(&dst_path).unwrap(), base);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);

    // Case 2: peer reads signature then disconnects mid-delta.
    let dest = Destination::inspect(dst_path.clone()).await.unwrap();
    let old = dest.existing.unwrap();
    let stage = dest.stage(None).await.unwrap();
    let (mut peer, receiver_io) = duplex(64 * 1024);
    let drop_mid = async {
        let _ = delta::read_signature_frame(&mut peer).await.unwrap();
        peer.write_u32(1024).await.unwrap();
        peer.write_u32(1024).await.unwrap();
        peer.write_all(&[0u8; 16]).await.unwrap();
        peer.shutdown().await.unwrap();
    };
    let (res, ()) = tokio::join!(
        receive_delta(
            receiver_io,
            dst_path.clone(),
            old,
            stage,
            base.len() as u64,
            ATTRIBUTES
        ),
        drop_mid
    );
    assert!(res.is_err());
    assert_eq!(fs::read(&dst_path).unwrap(), base);
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn delta_replaces_unreadable_write_only_basis_via_empty_signature() {
    use std::os::unix::fs::PermissionsExt;

    let dir = tempfile::tempdir().unwrap();
    let src_path = dir.path().join("source");
    let dst_path = dir.path().join("dest");

    let base = deterministic_test_bytes(16 * 1024, 5);
    let replacement = deterministic_test_bytes(16 * 1024, 6);
    fs::write(&dst_path, &base).unwrap();
    fs::set_permissions(&dst_path, fs::Permissions::from_mode(0o200)).unwrap();
    fs::write(&src_path, &replacement).unwrap();

    let source = LocalFile::open(&src_path).await.unwrap();
    let dest = Destination::inspect(dst_path.clone()).await.unwrap();
    let old = dest.existing.unwrap();
    let stage = dest.stage(None).await.unwrap();

    let (sender_io, receiver_io) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send_delta(sender_io, source, &src_path),
        receive_delta(
            receiver_io,
            dst_path.clone(),
            old,
            stage,
            replacement.len() as u64,
            ATTRIBUTES
        ),
    );
    assert_eq!(
        sent.unwrap(),
        Outcome::Transferred(replacement.len() as u64)
    );
    assert_eq!(
        received.unwrap(),
        Outcome::Transferred(replacement.len() as u64)
    );
    assert_eq!(
        fs::metadata(&dst_path).unwrap().permissions().mode() & 0o777,
        0o200
    );
    fs::set_permissions(&dst_path, fs::Permissions::from_mode(0o600)).unwrap();
    assert_eq!(fs::read(&dst_path).unwrap(), replacement);
}
