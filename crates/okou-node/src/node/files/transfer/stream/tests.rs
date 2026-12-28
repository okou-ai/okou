use super::*;
use crate::node::files::transfer::{Destination, Stamp};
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
    let (result, ()) = tokio::join!(send(io, source, &path), change);
    assert!(matches!(result, Err(TransferError::Rejected(_))));
}

#[tokio::test]
async fn receiver_failure_unblocks_a_flow_controlled_sender() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("source");
    fs::write(&path, b"contents").unwrap();
    for consumed in [1, 8] {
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
            tokio::join!(send(io, source, &path), reject)
        })
        .await
        .unwrap();
        assert!(
            matches!(result, Err(TransferError::Rejected(error)) if error.contains("insufficient_space"))
        );
    }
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
        let (result, ()) = tokio::join!(send(io, source, &path), respond);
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
    assert!(!coarse.matches(Some(coarse)));
    let precise = Stamp {
        mtime_ns: 500_000_000,
        ..coarse
    };
    assert_eq!(
        precise.modified().unwrap(),
        UNIX_EPOCH - Duration::from_millis(500)
    );
    assert!(!precise.matches(Some(Stamp { size: 4, ..precise })));
    assert!(
        Stamp {
            mtime_ns: 1_000_000_000,
            ..coarse
        }
        .modified()
        .is_err()
    );
}
