use super::block::ensure_scratch_len;
use super::*;
use serde_json::{Value, json};
use tokio::io::{AsyncWriteExt, duplex};

async fn send_entries(peer: &mut tokio::io::DuplexStream, entries: &impl Serialize) {
    let json = serde_json::to_vec(entries).unwrap();
    write_manifest(peer, &json).await.unwrap();
}

fn file(name: &str) -> Value {
    stamped_file(name, 3, 1710000000, 12)
}

fn stamped_file(name: &str, size: u64, seconds: i64, nanos: u32) -> Value {
    json!({"file":[name, [size, seconds, nanos, 420]]})
}

fn dir() -> Value {
    directory("", 0o755)
}

fn directory(name: &str, mode: u32) -> Value {
    json!({"directory":[name,[0,1710000000,0,mode]]})
}

#[tokio::test]
async fn download_preserves_edits_while_waiting_for_the_first_offer() {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

    let tmp = tempfile::tempdir().unwrap();
    let socket = tmp.path().join("daemon.sock");
    let stream_socket = tmp.path().join("streams.sock");
    let listener = tokio::net::UnixListener::bind(&socket).unwrap();
    let stream_listener = tokio::net::UnixListener::bind(&stream_socket).unwrap();
    let source = tmp.path().join("source");
    let target = tmp.path().join("target");
    fs::write(&source, b"download").unwrap();
    fs::write(&target, b"original").unwrap();
    let destination = target.clone();
    let stream_socket_str = stream_socket.to_string_lossy().into_owned();
    let daemon = async {
        let (mut daemon_io, _) = listener.accept().await.unwrap();
        BufReader::new(&mut daemon_io)
            .read_line(&mut String::new())
            .await
            .unwrap();
        let ready = json!({
            "ok": true,
            "protocol": PROTOCOL,
            "streamSocket": stream_socket_str,
            "openHeader": {"target": "svc:control", "operation": "fs"}
        });
        daemon_io
            .write_all(format!("{ready}\n").as_bytes())
            .await
            .unwrap();
        let (mut data_io, _) = stream_listener.accept().await.unwrap();
        data_io.write_all(&7u32.to_be_bytes()).await.unwrap();
        let mut reg = [0u8; 4];
        daemon_io.read_exact(&mut reg).await.unwrap();
        assert_eq!(u32::from_be_bytes(reg), 7);
        let mut stream = client::LocalRecordStream::new(data_io);
        let open: Value = frame::read_json(&mut stream).await.unwrap();
        assert_eq!(open, json!({"target": "svc:control", "operation": "fs"}));
        frame::write_json(&mut stream, &frame::Control::Opened)
            .await
            .unwrap();
        let _ = http::serve_once(stream, move |mut req, upgrade| async move {
            let on_upgrade = hyper::upgrade::on(&mut req);
            req.into_body().collect().await.unwrap();
            fs::write(destination, b"local edit").unwrap();
            upgrade.arm(on_upgrade, move |io| async move {
                send::run(io, source)
                    .await
                    .map(|_| ())
                    .map_err(io::Error::other)
            });
            http::upgrade_response(PROTOCOL)
        })
        .await;
        // Error path must not send the clean completion marker (0x01).
        let mut tail = Vec::new();
        daemon_io.read_to_end(&mut tail).await.unwrap();
        assert!(tail.is_empty(), "unexpected completion marker: {tail:?}");
    };
    let download = via_daemon(&socket, Direction::Download, &target, "~/source", "Copy");
    let (result, ()) = tokio::join!(download, daemon);
    assert_eq!(fs::read(target).unwrap(), b"local edit");
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch"))
    );
}

#[tokio::test]
async fn via_daemon_direct_stream_completes_cleanly_and_surfaces_open_rejections() {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

    let tmp = tempfile::tempdir().unwrap();
    let socket = tmp.path().join("daemon.sock");
    let stream_socket = tmp.path().join("streams.sock");
    let listener = tokio::net::UnixListener::bind(&socket).unwrap();
    let stream_listener = tokio::net::UnixListener::bind(&stream_socket).unwrap();
    let source = tmp.path().join("source");
    let target = tmp.path().join("target");
    fs::write(&source, b"direct-bytes").unwrap();
    let stream_socket_str = stream_socket.to_string_lossy().into_owned();

    // 1. Happy path: completes download over direct streamSocket and writes stream_id + 0x01.
    let daemon_ok = {
        let stream_socket_str = stream_socket_str.clone();
        let source = source.clone();
        let listener = &listener;
        let stream_listener = &stream_listener;
        async move {
            let (mut daemon_io, _) = listener.accept().await.unwrap();
            BufReader::new(&mut daemon_io)
                .read_line(&mut String::new())
                .await
                .unwrap();
            let ready = json!({
                "ok": true,
                "protocol": PROTOCOL,
                "streamSocket": stream_socket_str,
                "openHeader": {"target": "svc:control", "operation": "fs"}
            });
            daemon_io
                .write_all(format!("{ready}\n").as_bytes())
                .await
                .unwrap();
            let (mut data_io, _) = stream_listener.accept().await.unwrap();
            data_io.write_all(&42u32.to_be_bytes()).await.unwrap();
            let mut stream = client::LocalRecordStream::new(data_io);
            let _: Value = frame::read_json(&mut stream).await.unwrap();
            frame::write_json(&mut stream, &frame::Control::Opened)
                .await
                .unwrap();
            http::serve_once(stream, move |mut req, upgrade| async move {
                let on_upgrade = hyper::upgrade::on(&mut req);
                req.into_body().collect().await.unwrap();
                upgrade.arm(on_upgrade, move |io| async move {
                    send::run(io, source)
                        .await
                        .map(|_| ())
                        .map_err(io::Error::other)
                });
                http::upgrade_response(PROTOCOL)
            })
            .await
            .unwrap();
            let mut lifecycle = Vec::new();
            daemon_io.read_to_end(&mut lifecycle).await.unwrap();
            assert_eq!(lifecycle, [0, 0, 0, 42, 1]);
        }
    };
    let (res, ()) = tokio::join!(
        via_daemon(&socket, Direction::Download, &target, "~/source", "Copy"),
        daemon_ok
    );
    let stats = res.unwrap();
    assert_eq!(stats.files, 1);
    assert_eq!(fs::read(&target).unwrap(), b"direct-bytes");

    // 2. Peer Control::Error on pipelined Open surfaces as TransferError::Rejected without 0x01.
    let target2 = tmp.path().join("target2");
    let daemon_err = async {
        let (mut daemon_io, _) = listener.accept().await.unwrap();
        BufReader::new(&mut daemon_io)
            .read_line(&mut String::new())
            .await
            .unwrap();
        let ready = json!({
            "ok": true,
            "protocol": PROTOCOL,
            "streamSocket": stream_socket_str,
            "openHeader": {"target": "svc:control", "operation": "fs"}
        });
        daemon_io
            .write_all(format!("{ready}\n").as_bytes())
            .await
            .unwrap();
        let (mut data_io, _) = stream_listener.accept().await.unwrap();
        data_io.write_all(&99u32.to_be_bytes()).await.unwrap();
        let mut stream = client::LocalRecordStream::new(data_io);
        let _: Value = frame::read_json(&mut stream).await.unwrap();
        frame::write_json(
            &mut stream,
            &frame::Control::Error {
                code: "policy_denied".into(),
                message: "fs grant revoked".into(),
            },
        )
        .await
        .unwrap();
        let _ = stream.shutdown().await;
        let mut lifecycle = Vec::new();
        daemon_io.read_to_end(&mut lifecycle).await.unwrap();
        assert_eq!(lifecycle, [0, 0, 0, 99]);
    };
    let (res, ()) = tokio::join!(
        via_daemon(&socket, Direction::Download, &target2, "~/source", "Copy"),
        daemon_err
    );
    assert!(
        matches!(res, Err(TransferError::Rejected(ref msg)) if msg.contains("policy_denied") && msg.contains("fs grant revoked")),
        "expected policy_denied rejection, got {res:?}"
    );
}

#[tokio::test]
async fn local_record_stream_reads_peer_reply_with_pending_partial_write_after_peer_close() {
    use std::{
        pin::Pin,
        task::{Context, Poll, Waker},
    };
    use tokio::io::{AsyncReadExt, AsyncWrite};

    let (mut peer, client) = tokio::net::UnixStream::pair().unwrap();
    // Queue a framed peer reply + explicit FIN before closing the peer socket.
    peer.write_all(&[0, 0, 0, 5, b'r', b'e', b'p', b'l', b'y', 0, 0, 0, 0])
        .await
        .unwrap();

    // Fill the kernel Unix send buffer with unread records until a single
    // poll_write leaves a buffered partial frame inside LocalRecordStream.
    let mut stream = client::LocalRecordStream::new(client);
    let payload = vec![b'x'; 64 * 1024];
    let waker = Waker::noop();
    let mut cx = Context::from_waker(waker);
    let mut saw_partial_frame = false;
    for _ in 0..256 {
        match Pin::new(&mut stream).poll_write(&mut cx, &payload) {
            Poll::Ready(Ok(_)) => {
                if matches!(Pin::new(&mut stream).poll_flush(&mut cx), Poll::Pending) {
                    saw_partial_frame = true;
                    break;
                }
            }
            Poll::Pending => break,
            Poll::Ready(Err(err)) => panic!("unexpected write error while filling buffer: {err}"),
        }
    }
    assert!(
        saw_partial_frame,
        "expected a partial framed record to remain buffered in LocalRecordStream"
    );

    // Peer closes without draining client's writes; any write attempt now returns EPIPE/ECONNRESET.
    drop(peer);

    let mut received = Vec::new();
    stream.read_to_end(&mut received).await.unwrap();
    assert_eq!(received, b"reply");
}

#[tokio::test]
async fn a_recreated_root_cannot_receive_children_from_the_original_transfer() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("root");
    fs::create_dir(&path).unwrap();
    let dest = Target::pin(path.clone()).await.unwrap();
    fs::remove_dir(&path).unwrap();
    fs::create_dir(&path).unwrap();
    let (mut peer, io) = duplex(1024);
    send_entries(&mut peer, &vec![dir(), file("new")]).await;
    peer.shutdown().await.unwrap();
    let result = receive::run(io, dest, None, MAX_DIRECTORIES).await;
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("directory_changed"))
    );
    assert_eq!(fs::read_dir(path).unwrap().count(), 0);
}

#[tokio::test]
async fn skipped_siblings_reject_a_redirected_parent_before_replying() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path().join("root");
    fs::create_dir(&root).unwrap();
    for name in ["a", "b"] {
        let file = fs::File::create(root.join(name)).unwrap();
        file.set_len(3).unwrap();
        file.set_modified(std::time::UNIX_EPOCH + std::time::Duration::new(1710000000, 12))
            .unwrap();
    }
    let dest = Target::pin(root.clone()).await.unwrap();
    let (mut peer, io) = duplex(1024);
    let send = async {
        send_entries(&mut peer, &[dir()]).await;
        let _: Requests = frame::read_json(&mut peer).await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMITTED
        );

        // Both child paths still resolve to the same files through the new link.
        fs::rename(&root, tmp.path().join("moved")).unwrap();
        std::os::unix::fs::symlink("moved", &root).unwrap();
        let entries = [file("a"), file("b"), json!("leave")];
        send_entries(&mut peer, &entries).await;
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["code"], "transfer_failed");
    };
    let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("directory_changed"))
    );
}

#[tokio::test]
async fn cache_is_invalidated_before_the_receipt_and_interrupted_batch_keeps_old_file() {
    let Some(temp) = crate::node::fs_search::search_test_dir() else {
        return;
    };
    let path = temp.path().join("target");
    fs::create_dir(&path).unwrap();
    fs::write(path.join("old"), b"original").unwrap();
    let caches = Caches {
        index: Default::default(),
        pages: Default::default(),
    };
    assert!(
        caches
            .index
            .search(&path, "fresh", 10)
            .await
            .unwrap()
            .items
            .is_empty()
    );
    let (mut peer, io) = duplex(1024);
    let send = async {
        send_entries(&mut peer, &vec![dir(), file("fresh")]).await;
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0],"compare":[],"reuse":[]})
        );
        peer.write_all(b"one").await.unwrap();
        frame::write_json(&mut peer, &"commit").await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "committed"
        );
        assert_eq!(
            caches
                .index
                .search(&path, "fresh", 10)
                .await
                .unwrap()
                .items
                .len(),
            1
        );
        send_entries(&mut peer, &vec![file("old"), json!("leave")]).await;
        let _: Value = frame::read_json(&mut peer).await.unwrap();
        peer.write_all(b"two").await.unwrap();
        peer.shutdown().await.unwrap();
    };
    let dest = Target::pin(path.clone()).await.unwrap();
    let (result, ()) = tokio::join!(receive::run(io, dest, Some(&caches), MAX_DIRECTORIES), send);
    assert!(result.is_err());
    assert_eq!(fs::read(path.join("fresh")).unwrap(), b"one");
    assert_eq!(fs::read(path.join("old")).unwrap(), b"original");
    assert_eq!(fs::read_dir(path).unwrap().count(), 2);
}

#[tokio::test]
async fn an_interrupted_batch_releases_temporary_directory_permissions() {
    for closing in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("target");
        let root = directory("", 0o555);
        let mut entries = vec![root, file("fresh")];
        if closing {
            entries.push(json!("leave"));
        }

        let (mut peer, io) = duplex(1024);
        send_entries(&mut peer, &entries).await;
        peer.write_all(b"one").await.unwrap();
        peer.shutdown().await.unwrap();
        let dest = Target::pin(path.clone()).await.unwrap();
        assert!(receive::run(io, dest, None, MAX_DIRECTORIES).await.is_err());
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0],"compare":[],"reuse":[]})
        );
        assert_eq!(fs::read_dir(&path).unwrap().count(), 0);
        assert!(fs::metadata(&path).unwrap().permissions().readonly());
    }
}

#[tokio::test]
async fn a_new_read_only_root_cannot_replace_a_concurrent_empty_directory() {
    use std::os::unix::fs::MetadataExt;

    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("root");
    let dest = Target::pin(path.clone()).await.unwrap();
    fs::create_dir(&path).unwrap();
    let original = path.metadata().unwrap();
    let root = directory("", 0o555);
    let (mut peer, io) = duplex(1024);
    send_entries(&mut peer, &[root, json!("leave")]).await;
    peer.shutdown().await.unwrap();
    assert!(receive::run(io, dest, None, MAX_DIRECTORIES).await.is_err());
    let reply: Value = frame::read_json(&mut peer).await.unwrap();
    assert_eq!(reply["failed"]["code"], "transfer_failed");
    let current = path.metadata().unwrap();
    assert_eq!(current.ino(), original.ino());
    assert_eq!(current.mode(), original.mode());
    assert_eq!(fs::read_dir(temp.path()).unwrap().count(), 1);
}

#[tokio::test]
async fn directory_open_failure_leaves_no_temporary_access() {
    use nix::sys::resource::{Resource, setrlimit};
    use std::os::unix::fs::PermissionsExt;

    // Limit descriptors in a separate process so other tests can run normally.
    const CHILD: &str = "OKOU_TRANSFER_LIMITED_RECEIVER";
    if let Some(root) = std::env::var_os(CHILD) {
        let dest = Target::pin(root.into()).await.unwrap();
        let mut entries = vec![directory("child", 0o555); MAX_DEPTH];
        entries[0] = directory("", 0o555);
        entries.extend(std::iter::repeat_n(json!("leave"), MAX_DEPTH));
        let (mut peer, io) = duplex(MAX_HEADER_BYTES);
        let send = async move {
            send_entries(&mut peer, &entries).await;
            let _: Value = frame::read_json(&mut peer).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let _: Value = frame::read_json(&mut peer).await.unwrap();
        };
        setrlimit(Resource::RLIMIT_NOFILE, 32, 32).unwrap();
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        let error = io::Error::from_raw_os_error(libc::EMFILE).to_string();
        assert!(matches!(result, Err(TransferError::Rejected(msg)) if msg.contains(&error)));
        return;
    }

    let temp = tempfile::tempdir().unwrap();
    let mut path = temp.path().join("root");
    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "node::files::transfer::native::tests::directory_open_failure_leaves_no_temporary_access",
        ])
        .env(CHILD, &path)
        .status()
        .unwrap();
    assert!(status.success());
    loop {
        let permissions = path.metadata().unwrap().permissions();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
        assert!(permissions.readonly(), "temporary access left on {path:?}");
        if fs::read_dir(&path).unwrap().next().is_none() {
            break;
        }
        path.push("child");
    }
}

#[tokio::test]
async fn a_lost_receipt_only_fails_the_receiver_for_an_incomplete_transfer() {
    for complete in [true, false] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("target");
        let (mut peer, io) = duplex(1024);
        let send = async move {
            let mut entries = vec![dir(), file("fresh")];
            if complete {
                entries.push(json!("leave"));
            }
            send_entries(&mut peer, &entries).await;
            let _: Value = frame::read_json(&mut peer).await.unwrap();
            peer.write_all(b"one").await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            drop(peer);
        };
        let dest = Target::pin(path.clone()).await.unwrap();
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert_eq!(fs::read(path.join("fresh")).unwrap(), b"one");
        assert_eq!(result.is_ok(), complete, "{result:?}");
    }
}

fn batch_with_link() -> Value {
    json!([
        dir(), file("fresh"),
        {"link":["occupied","fresh"]},
        "leave"
    ])
}

#[tokio::test]
async fn known_file_conflicts_reject_the_batch_before_requesting_data() {
    use std::os::unix::fs::PermissionsExt;

    for linked in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path();
        let target = path.join("target");
        fs::write(&target, b"original").unwrap();
        let mut entries = vec![dir(), file("fresh"), file("target")];
        let reason = if linked {
            fs::hard_link(&target, path.join("alias")).unwrap();
            entries.push(file("alias"));
            "invalid_replacement"
        } else {
            fs::set_permissions(&target, fs::Permissions::from_mode(0o444)).unwrap();
            "permission_denied"
        };
        entries.push(json!("leave"));

        let dest = Target::pin(path.to_owned()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        send_entries(&mut peer, &entries).await;
        peer.shutdown().await.unwrap();
        let result = receive::run(io, dest, None, MAX_DIRECTORIES).await;
        let first: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(first["failed"]["code"], "transfer_failed", "{first}");
        assert!(matches!(result, Err(TransferError::Rejected(msg)) if msg.contains(reason)));
        assert_eq!(fs::read(target).unwrap(), b"original");
        assert!(!path.join("fresh").exists());
    }
}

#[tokio::test]
async fn a_read_only_file_can_be_skipped_but_not_replaced_after_comparison() {
    use std::os::unix::fs::PermissionsExt;

    for same in [true, false] {
        let temp = tempfile::tempdir().unwrap();
        let target = temp.path().join("target");
        fs::write(&target, b"old").unwrap();
        fs::File::open(&target)
            .unwrap()
            .set_modified(std::time::UNIX_EPOCH)
            .unwrap();
        fs::set_permissions(&target, fs::Permissions::from_mode(0o444)).unwrap();
        let offer = stamped_file("target", 3, 0, 0);

        let (mut peer, io) = duplex(1024);
        let send = async move {
            let entries = [dir(), file("fresh"), offer, json!("leave")];
            send_entries(&mut peer, &entries).await;
            assert_eq!(
                frame::read_json::<Value>(&mut peer).await.unwrap(),
                json!({"copy":[0],"compare":[1],"reuse":[]})
            );
            let digest = blake3::hash(if same { b"old" } else { b"new" });
            peer.write_all(digest.as_bytes()).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            if same {
                assert_eq!(reply, json!({"copy":[0],"compare":[],"reuse":[]}));
                peer.write_all(b"one").await.unwrap();
                frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
                assert_eq!(
                    frame::read_json::<String>(&mut peer).await.unwrap(),
                    "committed"
                );
            } else {
                assert_eq!(reply["failed"]["code"], "transfer_failed", "{reply}");
            }
        };
        let dest = Target::pin(temp.path().to_owned()).await.unwrap();
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert_eq!(result.is_ok(), same);
        assert_eq!(temp.path().join("fresh").exists(), same);
        assert_eq!(fs::read(target).unwrap(), b"old");
    }
}

#[tokio::test]
async fn known_link_conflicts_reject_the_batch_before_requesting_data() {
    for existing_link in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path();
        let occupied = path.join("occupied");
        if existing_link {
            // Resolves to the same path, but the literal link text differs.
            std::os::unix::fs::symlink("./fresh", &occupied).unwrap();
        } else {
            fs::write(&occupied, b"keep").unwrap();
        }
        let dest = Target::pin(path.to_owned()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        send_entries(&mut peer, &batch_with_link()).await;
        peer.shutdown().await.unwrap();
        let result = receive::run(io, dest, None, MAX_DIRECTORIES).await;
        let first: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(first["failed"]["code"], "transfer_failed", "{first}");
        assert!(
            matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("already_exists"))
        );
        assert!(!path.join("fresh").exists());
        if existing_link {
            assert_eq!(fs::read_link(occupied).unwrap().as_os_str(), "./fresh");
        } else {
            assert_eq!(fs::read(occupied).unwrap(), b"keep");
        }
    }
}

#[tokio::test]
async fn buffered_commits_preserve_concurrent_changes_and_existing_modes() {
    use std::os::unix::fs::PermissionsExt;

    for (existing, edit) in [(true, true), (false, true), (true, false)] {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("target");
        if existing {
            fs::write(&path, b"before").unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        }
        let dest = Target::pin(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(8192);
        let send = async {
            send_entries(&mut peer, &[stamped_file("", 4096, 2, 3)]).await;
            let _: Requests = frame::read_json(&mut peer).await.unwrap();
            peer.write_u32(4096).await.unwrap();
            peer.write_all(&[7; 4096]).await.unwrap();
            if edit {
                fs::write(&path, b"concurrent").unwrap();
            }
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        if edit {
            assert!(result.is_err());
            assert_eq!(fs::read(&path).unwrap(), b"concurrent");
        } else {
            result.unwrap();
            assert_eq!(fs::read(&path).unwrap(), [7; 4096]);
            assert_eq!(
                fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        assert_eq!(fs::read_dir(tmp.path()).unwrap().count(), 1);
    }
}

#[tokio::test]
async fn late_link_conflict_exposes_the_committed_file_before_the_receipt() {
    let Some(temp) = crate::node::fs_search::search_test_dir() else {
        return;
    };
    let path = temp.path();
    let caches = Caches {
        index: Default::default(),
        pages: Default::default(),
    };
    assert!(
        caches
            .index
            .search(path, "fresh", 10)
            .await
            .unwrap()
            .items
            .is_empty()
    );
    let (mut peer, io) = duplex(1024);
    let send = async {
        send_entries(&mut peer, &batch_with_link()).await;
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0],"compare":[],"reuse":[]})
        );
        fs::write(path.join("occupied"), b"keep").unwrap();
        peer.write_all(b"one").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["partial"], true);
        assert_eq!(fs::read(path.join("fresh")).unwrap(), b"one");
        assert_eq!(fs::read(path.join("occupied")).unwrap(), b"keep");
        assert_eq!(
            caches
                .index
                .search(path, "fresh", 10)
                .await
                .unwrap()
                .items
                .len(),
            1
        );
    };
    let dest = Target::pin(path.to_owned()).await.unwrap();
    let (result, ()) = tokio::join!(receive::run(io, dest, Some(&caches), MAX_DIRECTORIES), send);
    assert!(result.is_err());
}

#[cfg(target_os = "linux")]
async fn check_late_conflict(allow_in_flight_tail: bool) {
    use std::os::unix::fs::PermissionsExt;

    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("dst");
    let dest = Target::pin(path.clone()).await.unwrap();
    let (mut peer, io) = duplex(1024);
    let send = async {
        // First window creates the read-only root while keeping it open across windows.
        send_entries(&mut peer, &[directory("", 0o555), file("seed")]).await;
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0],"compare":[],"reuse":[]})
        );
        peer.write_all(b"nil").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "committed"
        );
        let temporary_permissions = fs::metadata(&path).unwrap().permissions();
        let entries = [
            file("first"),
            file("occupied"),
            file("last"),
            json!("leave"),
        ];
        send_entries(&mut peer, &entries).await;
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0,1,2],"compare":[],"reuse":[]})
        );
        fs::write(path.join("occupied"), b"keep").unwrap();
        peer.write_all(b"onetwosix").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["code"], "transfer_failed");
        assert_eq!(reply["failed"]["partial"], true);
        temporary_permissions
    };
    let (result, temporary_permissions) =
        tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(result.is_err());
    assert_eq!(fs::read(path.join("seed")).unwrap(), b"nil");
    assert_eq!(fs::read(path.join("first")).unwrap(), b"one");
    assert_eq!(fs::read(path.join("occupied")).unwrap(), b"keep");

    // The conflict clears queued work, but every file already taken by a worker settles.
    let mut names: Vec<_> = fs::read_dir(&path)
        .unwrap()
        .map(|entry| entry.unwrap().file_name())
        .collect();
    names.sort_unstable();
    if allow_in_flight_tail && names.len() == 4 {
        assert_eq!(names, ["first", "last", "occupied", "seed"]);
        assert_eq!(fs::read(path.join("last")).unwrap(), b"six");
    } else {
        assert_eq!(names, ["first", "occupied", "seed"]);
    }
    assert_eq!(
        fs::metadata(&path).unwrap().permissions().mode() & 0o777,
        temporary_permissions.mode() & 0o555
    );
    fs::set_permissions(path, temporary_permissions).unwrap();
}

#[cfg(target_os = "linux")]
#[test]
fn late_conflict_discards_queued_files() {
    with_one_blocking_worker(check_late_conflict(false));
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn late_conflict_settles_in_flight_files() {
    check_late_conflict(true).await;
}

fn with_one_blocking_worker(test: impl Future<Output = ()>) {
    tokio::runtime::Builder::new_current_thread()
        .max_blocking_threads(1)
        .build()
        .unwrap()
        .block_on(test);
}

async fn cancel_queued(mut transfer: impl Future + Unpin) {
    // Keep the only blocking worker busy until the receiver is dropped.
    let (release, gate) = std::sync::mpsc::channel();
    let worker = tokio::task::spawn_blocking(move || gate.recv());
    assert!(futures_util::poll!(&mut transfer).is_pending());
    drop(transfer);
    release.send(()).unwrap();
    worker.await.unwrap().unwrap();
}

#[test]
fn cancelling_a_queued_publish_discards_the_stage_before_revoking_write_access() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("target");
    with_one_blocking_worker(async {
        let root = directory("", 0o555);
        let empty = stamped_file("empty", 0, 1710000000, 12);

        // A commit cannot fit in the pipe until the receiver has created the stage.
        let (mut peer, io) = duplex(8);
        let send = async {
            send_entries(&mut peer, &[root, empty, json!("leave")]).await;
            let _: Value = frame::read_json(&mut peer).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        };
        let dest = Target::pin(path.clone()).await.unwrap();
        let mut transfer = Box::pin(receive::run(io, dest, None, MAX_DIRECTORIES));
        tokio::select! {
            () = send => {}
            result = &mut transfer => panic!("unexpected result: {result:?}"),
        }

        assert_eq!(fs::read_dir(&path).unwrap().count(), 1);
        cancel_queued(transfer).await;
    });
    assert_eq!(fs::read_dir(&path).unwrap().count(), 0);
    assert!(fs::metadata(&path).unwrap().permissions().readonly());
}

#[test]
fn cancelling_a_queued_batch_prevents_directory_creation() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("root");
    with_one_blocking_worker(async {
        let (mut peer, io) = duplex(1024);
        send_entries(&mut peer, &vec![dir()]).await;
        let dest = Target::pin(path.clone()).await.unwrap();
        cancel_queued(Box::pin(receive::run(io, dest, None, MAX_DIRECTORIES))).await;
    });
    assert!(!path.exists());
}

#[tokio::test]
async fn link_commit_preserves_concurrent_deletion_creation_and_replacement() {
    use std::os::unix::fs::symlink;

    for (existed, present_at_commit) in [(true, false), (false, true), (true, true)] {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("link");
        if existed {
            symlink("relative", &path).unwrap();
        }
        let dest = Target::pin(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        let send = async {
            send_entries(&mut peer, &json!([{"link":["","relative"]}])).await;
            assert_eq!(
                frame::read_json::<Value>(&mut peer).await.unwrap(),
                json!({"copy":[],"compare":[],"reuse":[]})
            );
            if present_at_commit {
                // A replacement with identical link text must still change the version.
                let new = tmp.path().join("new");
                symlink("relative", &new).unwrap();
                fs::rename(new, &path).unwrap();
            } else {
                fs::remove_file(&path).unwrap();
            }
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            frame::read_json::<Value>(&mut peer).await.unwrap()
        };
        let (result, receipt) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert_eq!(path.is_symlink(), present_at_commit);
        assert!(result.is_err());
        assert_eq!(receipt["failed"]["code"], "transfer_failed");
    }
}

#[tokio::test]
async fn root_link_rejects_a_redirected_parent_at_commit() {
    use std::os::unix::fs::symlink;

    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let alias = root.join("alias");
    for name in ["first", "second"] {
        fs::create_dir(root.join(name)).unwrap();
    }
    symlink("first", &alias).unwrap();
    let (mut peer, io) = duplex(1024);
    let send = async {
        send_entries(&mut peer, &json!([{"link":["","relative"]}])).await;
        let _: Value = frame::read_json(&mut peer).await.unwrap();
        symlink("second", root.join("new")).unwrap();
        fs::rename(root.join("new"), &alias).unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["partial"], true);
    };
    let dest = Target::pin(alias.join("link")).await.unwrap();
    let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("directory_changed"))
    );
    for name in ["first", "second"] {
        assert_eq!(fs::read_dir(root.join(name)).unwrap().count(), 0);
    }
}

async fn concurrent_downloads(concurrency: usize, directories: usize) {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    fs::create_dir(&src).unwrap();
    // Fill multiple frames across > PER_TRANSFER_DIRECTORIES directories.
    let stamp = std::time::UNIX_EPOCH + std::time::Duration::from_nanos(123);
    let updated_stamp = std::time::UNIX_EPOCH + std::time::Duration::from_nanos(456);
    let mut files = Vec::new();
    for i in 0..directories {
        let dir = i.to_string();
        fs::create_dir(src.join(&dir)).unwrap();
        for j in 0..4 {
            let name = format!("{dir}/{j}");
            let path = src.join(&name);
            fs::write(&path, [42; 32]).unwrap();
            fs::File::open(&path).unwrap().set_modified(stamp).unwrap();
            files.push(name);
        }
    }
    let download =
        async |name: &str, expect_bytes: u8, expect_stamp: std::time::SystemTime, repeat: bool| {
            let dst = tmp.path().join(name);
            let dest = Endpoint::local(Direction::Download, &dst).await.unwrap();
            let (sender, receiver) = duplex(1024);
            let (sent, received) = tokio::join!(
                send::run(sender, src.clone()),
                dest.transfer(receiver, None)
            );
            for stats in [sent.unwrap(), received.unwrap()] {
                assert_eq!(stats.files, files.len() as u64);
                // Fresh (lazy new dirs), repeat (transient 1-FD verify), and mass
                // overwrite (waved existing dirs) all complete in one 8,192-entry
                // window under the shared process-wide FD pool.
                assert_eq!(stats.manifest_windows, 1);
                if repeat {
                    assert_eq!(stats.skipped, stats.files);
                    assert_eq!(stats.payload_bytes, 0);
                }
            }
            for name in &files {
                let path = dst.join(name);
                assert_eq!(fs::read(&path).unwrap(), [expect_bytes; 32]);
                assert_eq!(
                    fs::metadata(&path).unwrap().modified().unwrap(),
                    expect_stamp
                );
            }
        };
    // Fresh and repeat concurrently under the active RLIMIT_NOFILE.
    let names: Vec<String> = (0..concurrency).map(|i| format!("copy-{i}")).collect();
    futures_util::future::join_all(names.iter().map(|name| async move {
        download(name, 42, stamp, false).await;
        download(name, 42, stamp, true).await;
    }))
    .await;
    // Modify every file so all existing directories require waved writes,
    // exercising concurrent receiver publication within the hard FD limit.
    for name in &files {
        let path = src.join(name);
        fs::write(&path, [99; 32]).unwrap();
        fs::File::open(&path)
            .unwrap()
            .set_modified(updated_stamp)
            .unwrap();
    }
    futures_util::future::join_all(
        names
            .iter()
            .map(|name| download(name, 99, updated_stamp, false)),
    )
    .await;
}

#[cfg(target_os = "linux")]
struct FdPeakSampler {
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
    peak: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    handle: std::thread::JoinHandle<()>,
}

#[cfg(target_os = "linux")]
impl FdPeakSampler {
    fn open_fd_count() -> usize {
        fs::read_dir("/proc/self/fd")
            .map(|d| d.count())
            .unwrap_or(0)
    }

    fn start() -> Self {
        use std::sync::Arc;
        use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

        let stop = Arc::new(AtomicBool::new(false));
        let peak = Arc::new(AtomicUsize::new(Self::open_fd_count()));
        let s = stop.clone();
        let p = peak.clone();
        let handle = std::thread::spawn(move || {
            while !s.load(Ordering::Relaxed) {
                p.fetch_max(Self::open_fd_count(), Ordering::Relaxed);
                std::thread::sleep(std::time::Duration::from_millis(2));
            }
        });
        Self { stop, peak, handle }
    }

    fn finish(self) -> usize {
        use std::sync::atomic::Ordering;

        self.stop.store(true, Ordering::Relaxed);
        self.handle.join().unwrap();
        self.peak.load(Ordering::Relaxed)
    }
}

// Run in the limited-process test so no other transfer uses the pool.
async fn blocked_reuse_signature_allows_the_previous_commit_to_finish() {
    use tokio::io::AsyncReadExt;

    let dst = tempfile::tempdir().unwrap();
    let first = vec![b'x'; 5 * 1024 * 1024];
    let encoded = zstd::bulk::compress(&first, 1).unwrap();
    let size = 4 * 1024 * 1024;
    fs::File::create(dst.path().join("second"))
        .unwrap()
        .set_len(size)
        .unwrap();
    let dest = Target::pin(dst.path().to_path_buf()).await.unwrap();
    let (mut peer, io) = duplex(16);
    let sender = async {
        let entries = [
            dir(),
            stamped_file("first", first.len() as u64, 1710000000, 12),
            stamped_file("second", size, 1710000000, 12),
            json!("leave"),
        ];
        send_entries(&mut peer, &entries).await;
        let requests: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(requests, json!({"copy":[0],"compare":[],"reuse":[1]}));

        // Make the scan win by delaying publication until the frame is in flight.
        let (_, lease) = FD_POOL.reuse_workers(transfer_fd_cap() + 1);
        peer.write_u32(encoded.len() as u32).await.unwrap();
        peer.write_all(&encoded).await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        let len = peer.read_u32().await.unwrap();
        assert!(len > 16);
        let path = dst.path().join("first");
        assert!(!path.exists());
        drop(lease);
        while !path.exists() || FD_POOL.snapshot().1 != 0 {
            FD_POOL.notify.notified().await;
        }
        assert_eq!(fs::read(path).unwrap(), first);

        // The receipt must follow the entire frame, even if the publication
        // finished while the peer was stalled in the middle of it.
        let prefix = len.to_be_bytes();
        let mut stream = prefix.as_slice().chain(&mut peer);
        let raw = delta::read_signature_frame(&mut stream, &mut None)
            .await
            .unwrap();
        let sig = delta::Signature::decode_from(&mut raw.as_slice()).unwrap();
        assert_eq!(sig.basis_size(), size);
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMITTED
        );
        drop(peer);
    };
    let (result, ()) = tokio::join!(
        receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
        sender
    );
    assert!(result.is_err());
}

#[tokio::test]
async fn limited_process_budgets_directories_and_serves_concurrent_downloads() {
    use nix::sys::resource::{Resource, setrlimit};

    const CHILD: &str = "OKOU_TRANSFER_LIMITED_PEER";
    if std::env::var_os(CHILD).is_some() {
        assert_eq!(transfer_fd_cap_for_limit(Some(4096)), MAX_POOL_FDS);
        assert_eq!(transfer_fd_cap_for_limit(Some(1024)), 512);
        assert_eq!(transfer_fd_cap_for_limit(Some(256)), 160);
        assert_eq!(transfer_fd_cap_for_limit(Some(255)), 160);
        assert_eq!(transfer_fd_cap_for_limit(Some(128)), 80);
        assert_eq!(transfer_fd_cap_for_limit(Some(64)), 32);
        assert_eq!(transfer_fd_cap_for_limit(Some(32)), 16);

        if crate::config::open_file_limit().unwrap().rlim_max >= 1024 {
            setrlimit(Resource::RLIMIT_NOFILE, 1024, 1024).unwrap();
            #[cfg(target_os = "linux")]
            let sampler = FdPeakSampler::start();
            // 6 concurrent multi-directory transfers (170 dirs × 4 files each)
            // under RLIMIT_NOFILE=1024 must succeed with zero EMFILE and stay
            // well within process headroom.
            concurrent_downloads(6, 170).await;
            #[cfg(target_os = "linux")]
            {
                let peak_fds = sampler.finish();
                assert!(
                    peak_fds <= 768,
                    "expected concurrent 1024-FD transfers to leave headroom, peaked at {peak_fds}"
                );
            }
            assert_eq!(FD_POOL.snapshot(), (0, 0, 0));
        }

        setrlimit(Resource::RLIMIT_NOFILE, 256, 256).unwrap();
        #[cfg(target_os = "linux")]
        let sampler = FdPeakSampler::start();
        // 4 concurrent multi-directory transfers under RLIMIT_NOFILE=256.
        concurrent_downloads(4, 170).await;
        #[cfg(target_os = "linux")]
        {
            let peak_fds = sampler.finish();
            assert!(
                peak_fds <= 224,
                "expected concurrent 256-FD transfers to stay bounded, peaked at {peak_fds}"
            );
        }
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));

        // Verify failed transfers and dropped endpoints release all pool slots cleanly.
        let tmp = tempfile::tempdir().unwrap();
        let ep = Endpoint::local(Direction::Download, &tmp.path().join("copy"))
            .await
            .unwrap();
        assert_eq!(FD_POOL.snapshot().0, 1);
        let (peer, io) = duplex(1024);
        drop(peer);
        assert!(ep.transfer(io, None).await.is_err());
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));

        // Verify publish leases share the pool ceiling, block excess waiters until
        // a lease drops, and still grant a floor when active_leases == 0.
        setrlimit(Resource::RLIMIT_NOFILE, 128, 128).unwrap();
        let cap_128 = transfer_fd_cap_for_limit(Some(128));
        assert_eq!(cap_128, 80);
        // Reuse takes only spare slots and never waits behind a full pool.
        let held: Vec<_> = (0..cap_128 - 2).map(|_| FD_POOL.hold_fd()).collect();
        let (workers, lease) = FD_POOL.reuse_workers(4);
        assert_eq!(workers, 3);
        assert_eq!(FD_POOL.reuse_workers(4).0, 1);
        drop(lease);
        drop(held);
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));

        let first = FD_POOL
            .acquire_publish(1, 64, PER_TRANSFER_DIRECTORIES)
            .await;
        let second = FD_POOL
            .acquire_publish(1, 64, PER_TRANSFER_DIRECTORIES)
            .await;
        assert!(first.reserved + second.reserved <= cap_128);
        // Drain any remaining headroom with prepare/publish leases until exhausted.
        let mut extras = Vec::new();
        while FD_POOL.snapshot().1 + MIN_PUBLICATIONS + MIN_WAVE_DIRS <= cap_128 {
            extras.push(
                FD_POOL
                    .acquire_publish(1, 64, PER_TRANSFER_DIRECTORIES)
                    .await,
            );
        }
        let waiter = tokio::spawn(async {
            FD_POOL
                .acquire_publish(1, 64, PER_TRANSFER_DIRECTORIES)
                .await
        });
        tokio::task::yield_now().await;
        assert!(
            !waiter.is_finished(),
            "waiter should block while pool is full"
        );
        drop(first);
        let woken = tokio::time::timeout(std::time::Duration::from_secs(2), waiter)
            .await
            .expect("waiter must wake when lease drops")
            .unwrap();
        drop(woken);
        drop(second);
        drop(extras);
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));

        // When held_fds alone exceeds cap with active_leases == 0, both prepare
        // and publish must still grant a minimal floor instead of deadlocking.
        let held: Vec<_> = (0..(cap_128 + 8)).map(|_| FD_POOL.hold_fd()).collect();
        let floor_prep = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            FD_POOL.acquire_prepare(cap_128 + 8, cap_128 + 16),
        )
        .await
        .expect("prepare floor must not deadlock");
        assert_eq!(floor_prep.reserved, MIN_SCAN_HANDLES);
        drop(floor_prep);
        let floor_pub = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            FD_POOL.acquire_publish(cap_128 + 8, 16, cap_128 + 16),
        )
        .await
        .expect("publish floor must not deadlock");
        assert_eq!(floor_pub.publications, MIN_PUBLICATIONS);
        drop(floor_pub);
        drop(held);
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));
        tokio::time::timeout(
            std::time::Duration::from_secs(10),
            blocked_reuse_signature_allows_the_previous_commit_to_finish(),
        )
        .await
        .expect("publication must finish without draining the signature");
        assert_eq!(FD_POOL.snapshot(), (0, 0, 0));
        return;
    }
    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "node::files::transfer::native::tests::limited_process_budgets_directories_and_serves_concurrent_downloads",
        ])
        .env(CHILD, "1")
        .status()
        .unwrap();
    assert!(status.success());
}

#[tokio::test]
async fn the_receiver_enforces_manifest_limits_before_creating_the_root() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path().join("root");
    let mut entries = vec![dir()];
    for _ in 0..MAX_DEPTH {
        entries.push(directory("child", 0o755));
    }
    let (mut peer, io) = duplex(MAX_HEADER_BYTES);
    send_entries(&mut peer, &entries).await;
    peer.shutdown().await.unwrap();
    let dest = Target::pin(root.clone()).await.unwrap();
    let result = receive::run(io, dest, None, MIN_DIRECTORIES).await;
    assert!(matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("depth limit")));
    assert!(!root.exists());
}

#[tokio::test]
async fn unchanged_directories_release_handles_and_reject_concurrent_changes_at_commit() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::from_nanos(123_456_789);
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    for i in 0..120 {
        let dir = src.join(i.to_string());
        fs::create_dir(&dir).unwrap();
        let file = dir.join("one");
        fs::write(&file, b"same").unwrap();
        fs::File::open(&file).unwrap().set_modified(stamp).unwrap();
        fs::File::open(&dir).unwrap().set_modified(stamp).unwrap();
    }
    fs::File::open(&src).unwrap().set_modified(stamp).unwrap();

    // Fresh copy and unchanged repeat both exceed MIN_DIRECTORIES yet complete in one window.
    for repeat in [false, true] {
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (sender, receiver) = duplex(1024);
        let (sent, received) = tokio::join!(
            send::run(sender, src.clone()),
            receive::run(receiver, dest, None, MIN_DIRECTORIES)
        );
        for stats in [sent.unwrap(), received.unwrap()] {
            assert_eq!((stats.files, stats.manifest_windows), (120, 1));
            if repeat {
                assert_eq!((stats.skipped, stats.payload_bytes), (120, 0));
            }
        }
    }

    // Replacing or touching an unchanged directory before commit must be rejected.
    for replace in [true, false] {
        let dir = dst.join("42");
        let original = fs::metadata(&dir).unwrap();
        let mtime = original
            .modified()
            .unwrap()
            .duration_since(UNIX_EPOCH)
            .unwrap();
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        let send = async {
            let entries = vec![
                directory("", 0o755),
                json!({"directory":["42",[0, mtime.as_secs(), mtime.subsec_nanos(), 0o755]]}),
                json!("leave"),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[],"compare":[],"reuse":[]}));
            if replace {
                fs::rename(&dir, tmp.path().join("moved")).unwrap();
                fs::create_dir(&dir).unwrap();
            } else {
                fs::File::open(&dir)
                    .unwrap()
                    .set_modified(stamp + Duration::from_secs(5))
                    .unwrap();
            }
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MIN_DIRECTORIES), send);
        let expected = if replace {
            "directory_changed"
        } else {
            "version_mismatch"
        };
        assert!(
            matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains(expected)),
            "replace={replace}, got {result:?}"
        );
        if replace {
            fs::remove_dir_all(&dir).unwrap();
            fs::rename(tmp.path().join("moved"), &dir).unwrap();
        } else {
            fs::File::open(&dir).unwrap().set_modified(stamp).unwrap();
        }
    }
}

#[tokio::test]
async fn existing_mutated_directories_wave_within_budget_and_reject_concurrent_changes() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();
    for i in 0..100 {
        let sdir = src.join(i.to_string());
        let ddir = dst.join(i.to_string());
        fs::create_dir(&sdir).unwrap();
        fs::create_dir(&ddir).unwrap();
        fs::write(sdir.join("one"), b"updated").unwrap();
        fs::write(ddir.join("one"), b"old").unwrap();
    }
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MIN_DIRECTORIES)
    );
    for stats in [sent.unwrap(), received.unwrap()] {
        // 302 entries fit in one 8,192-entry manifest (2 frames) and publish
        // in descriptor-bounded waves without chunking into extra round trips.
        assert_eq!(
            (
                stats.files,
                stats.manifest_frames,
                stats.manifest_windows,
                stats.batches
            ),
            (100, 2, 1, 1)
        );
    }
    for i in 0..100 {
        assert_eq!(fs::read(dst.join(format!("{i}/one"))).unwrap(), b"updated");
    }

    // Replacing an existing mutated directory with a new directory, replacing it
    // with a symlink, or touching it concurrently between inspection and
    // publication must be rejected before modifying its file.
    #[derive(Clone, Copy)]
    enum Mutation {
        ReplaceDir,
        ReplaceLink,
        TouchDir,
    }
    for mutation in [
        Mutation::ReplaceDir,
        Mutation::ReplaceLink,
        Mutation::TouchDir,
    ] {
        let case = tempfile::tempdir().unwrap();
        let root = case.path().join("dst");
        let sub = root.join("sub");
        let target_a = sub.join("a");
        let target_b = sub.join("b");
        fs::create_dir_all(&sub).unwrap();
        fs::write(&target_a, b"keep").unwrap();
        fs::write(&target_b, b"keep").unwrap();
        fs::File::open(&sub)
            .unwrap()
            .set_modified(std::time::UNIX_EPOCH + std::time::Duration::from_secs(1700000000))
            .unwrap();
        let elsewhere = case.path().join("elsewhere");
        fs::create_dir(&elsewhere).unwrap();

        let dest = Target::pin(root.clone()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        let send = async {
            let entries = vec![
                directory("", 0o755),
                directory("sub", 0o755),
                file("a"),
                file("b"),
                json!("leave"),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[0,1],"compare":[],"reuse":[]}));
            match mutation {
                Mutation::ReplaceDir => {
                    fs::rename(&sub, case.path().join("moved")).unwrap();
                    fs::create_dir(&sub).unwrap();
                    fs::write(sub.join("a"), b"other").unwrap();
                }
                Mutation::ReplaceLink => {
                    fs::rename(&sub, case.path().join("moved")).unwrap();
                    std::os::unix::fs::symlink(&elsewhere, &sub).unwrap();
                }
                Mutation::TouchDir => {
                    fs::write(sub.join("extra"), b"x").unwrap();
                }
            }
            peer.write_all(b"oneone").await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed", "{reply}");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MIN_DIRECTORIES), send);
        let expected = match mutation {
            Mutation::ReplaceDir | Mutation::ReplaceLink => "directory_changed",
            Mutation::TouchDir => "version_mismatch",
        };
        assert!(
            matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains(expected)),
            "expected {expected}, got {result:?}"
        );
        match mutation {
            Mutation::ReplaceDir => {
                assert_eq!(fs::read(sub.join("a")).unwrap(), b"other");
                assert!(!sub.join("b").exists());
            }
            Mutation::ReplaceLink => {
                assert!(!elsewhere.join("a").exists());
            }
            Mutation::TouchDir => {
                assert_eq!(fs::read(&target_a).unwrap(), b"keep");
                assert_eq!(fs::read(&target_b).unwrap(), b"keep");
            }
        }
    }
}

#[tokio::test]
async fn new_directories_with_restricted_modes_links_and_empty_subtrees_respect_budget() {
    use std::os::unix::fs::{PermissionsExt, symlink};

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    // Mixed new directories containing both files and symlinks/empty subdirs
    // finish in one window via descriptor-bounded waves, while nested 0o555
    // directories finish bottom-up.
    let nested = src.join("restricted/inner");
    fs::create_dir_all(&nested).unwrap();
    fs::write(nested.join("leaf"), b"hi").unwrap();
    for i in 0..80 {
        let dir = src.join(format!("m{i}"));
        fs::create_dir(&dir).unwrap();
        fs::write(dir.join("f"), b"v").unwrap();
        if i % 2 == 0 {
            symlink("f", dir.join("l")).unwrap();
        } else {
            fs::create_dir(dir.join("empty")).unwrap();
        }
    }
    fs::set_permissions(&nested, fs::Permissions::from_mode(0o555)).unwrap();
    fs::set_permissions(src.join("restricted"), fs::Permissions::from_mode(0o555)).unwrap();

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MIN_DIRECTORIES)
    );
    let (sent, received) = (sent.unwrap(), received.unwrap());
    assert_eq!(sent.files, 81);
    assert_eq!(received.files, 81);
    assert_eq!(sent.manifest_windows, 1);
    assert_eq!(received.manifest_windows, 1);
    assert!(
        fs::metadata(dst.join("restricted"))
            .unwrap()
            .permissions()
            .readonly()
    );
    assert!(
        fs::metadata(dst.join("restricted/inner"))
            .unwrap()
            .permissions()
            .readonly()
    );
    assert_eq!(fs::read(dst.join("restricted/inner/leaf")).unwrap(), b"hi");
    for i in 0..80 {
        assert_eq!(fs::read(dst.join(format!("m{i}/f"))).unwrap(), b"v");
        if i % 2 == 0 {
            assert_eq!(
                fs::read_link(dst.join(format!("m{i}/l"))).unwrap(),
                Path::new("f")
            );
        } else {
            assert!(dst.join(format!("m{i}/empty")).is_dir());
        }
    }
    // Restore write permissions so TempDir cleanup removes both trees cleanly.
    for root in [&src, &dst] {
        fs::set_permissions(root.join("restricted"), fs::Permissions::from_mode(0o755)).unwrap();
        fs::set_permissions(
            root.join("restricted/inner"),
            fs::Permissions::from_mode(0o755),
        )
        .unwrap();
    }
}

#[tokio::test]
async fn carried_over_open_branch_closes_before_deep_sibling_branch_within_budget() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();

    // Branch A (depth 35) has enough files to cross the 8,192-entry window
    // boundary while open, then closes in window 2 before Branch B (depth 35)
    // opens (35 + 35 = 70 > MIN_DIRECTORIES = 68).
    let mut branch_a = src.clone();
    for i in 0..35 {
        branch_a = branch_a.join(format!("a{i}"));
    }
    fs::create_dir_all(&branch_a).unwrap();
    for i in 0..MAX_WINDOW + 10 {
        fs::write(branch_a.join(format!("f{i:04}")), b"a").unwrap();
    }
    let mut branch_b = src.clone();
    for i in 0..35 {
        branch_b = branch_b.join(format!("b{i}"));
    }
    fs::create_dir_all(&branch_b).unwrap();
    fs::write(branch_b.join("leaf"), b"b").unwrap();

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MIN_DIRECTORIES)
    );
    let (sent, received) = (sent.unwrap(), received.unwrap());
    assert_eq!(sent.files, (MAX_WINDOW + 11) as u64);
    assert_eq!(received.files, (MAX_WINDOW + 11) as u64);
    assert_eq!(sent.manifest_windows, 2);
    assert_eq!(received.manifest_windows, 2);

    let mut dst_b = dst;
    for i in 0..35 {
        dst_b = dst_b.join(format!("b{i}"));
    }
    assert_eq!(fs::read(dst_b.join("leaf")).unwrap(), b"b");
}

const LARGE_FILE_SIZE: u64 = MAX_BYTES + 4;

async fn write_large_file(peer: &mut tokio::io::DuplexStream) {
    let chunk = zstd::bulk::compress(&vec![0; 1024 * 1024], 1).unwrap();
    for _ in 0..8 {
        peer.write_u32(chunk.len() as u32).await.unwrap();
        peer.write_all(&chunk).await.unwrap();
    }
    peer.write_all(b"tail").await.unwrap();
}

#[tokio::test]
async fn single_file_batches_after_carried_over_branch_respect_directory_limit() {
    use nix::sys::resource::{Resource, setrlimit};
    use std::os::unix::fs::PermissionsExt;

    const CHILD: &str = "OKOU_TRANSFER_SINGLE_BATCH_FD_LIMIT";
    const DEPTH: usize = 58;
    if std::env::var_os(CHILD).is_some() {
        // Without bounding Pending::Single, holding branch A (58 open dirs from
        // window 0) alongside branch B (58 dirs = 117 total) hits EMFILE at 100 FDs.
        setrlimit(Resource::RLIMIT_NOFILE, 100, 100).unwrap();
        for (large, existing_depth) in [(false, 0), (true, 0), (true, DEPTH), (true, 30)] {
            let tmp = tempfile::tempdir().unwrap();
            let dst = tmp.path().join("dst");
            let mut dst_b = dst.clone();
            let mut existing_prefix = dst.clone();
            for i in 0..DEPTH {
                dst_b = dst_b.join(format!("b{i}"));
                if i < existing_depth {
                    existing_prefix = existing_prefix.join(format!("b{i}"));
                }
            }
            if existing_depth > 0 {
                fs::create_dir_all(&existing_prefix).unwrap();
            }
            if existing_depth == DEPTH {
                fs::write(dst_b.join("leaf"), b"old").unwrap();
            }

            let file_size = if large { LARGE_FILE_SIZE } else { 4 };
            let dest = Target::pin(dst.clone()).await.unwrap();
            let (mut peer, io) = duplex(64 * 1024);
            let send = async move {
                // Window 0 opens root + DEPTH nested dirs in branch A and writes
                // one seed file so all 59 dirs stay pinned across the boundary.
                let mut window0 = Vec::with_capacity(DEPTH + 2);
                window0.push(directory("", 0o755));
                for i in 0..DEPTH {
                    window0.push(directory(&format!("a{i}"), 0o755));
                }
                window0.push(stamped_file("seed", 3, 1710000000, 1));
                send_entries(&mut peer, &window0).await;
                assert_eq!(
                    frame::read_json::<Value>(&mut peer).await.unwrap(),
                    json!({"copy":[0],"compare":[],"reuse":[]})
                );
                peer.write_all(b"nil").await.unwrap();
                frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
                assert_eq!(
                    frame::read_json::<String>(&mut peer).await.unwrap(),
                    stream::COMMITTED
                );

                // Window 1 leaves branch A (into early_finish_dirs) and writes a
                // single non-packed file inside deep sibling branch B.
                let mut window1 = Vec::with_capacity(DEPTH * 3 + 2);
                window1.extend(std::iter::repeat_n(json!("leave"), DEPTH));
                for i in 0..DEPTH {
                    let mode = if existing_depth < DEPTH && i + 1 == DEPTH {
                        0o555
                    } else {
                        0o755
                    };
                    window1.push(directory(&format!("b{i}"), mode));
                }
                window1.push(stamped_file("leaf", file_size, 1710000000, 2));
                window1.extend(std::iter::repeat_n(json!("leave"), DEPTH + 1));
                send_entries(&mut peer, &window1).await;
                assert_eq!(
                    frame::read_json::<Value>(&mut peer).await.unwrap(),
                    json!({"copy":[0],"compare":[],"reuse":[]})
                );
                if large {
                    write_large_file(&mut peer).await;
                } else {
                    peer.write_all(b"tiny").await.unwrap();
                }
                frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
                assert_eq!(
                    frame::read_json::<String>(&mut peer).await.unwrap(),
                    stream::COMMITTED
                );
            };
            let (received, ()) = tokio::join!(receive::run(io, dest, None, MIN_DIRECTORIES), send);
            let received = received.unwrap();
            assert_eq!(received.files, 2);
            assert_eq!(received.manifest_windows, 2);

            let dst_leaf = dst_b.join("leaf");
            if large {
                assert_eq!(fs::metadata(&dst_leaf).unwrap().len(), file_size);
                let mut f = fs::File::open(&dst_leaf).unwrap();
                let mut tail = [0u8; 4];
                std::io::Seek::seek(&mut f, std::io::SeekFrom::End(-4)).unwrap();
                std::io::Read::read_exact(&mut f, &mut tail).unwrap();
                assert_eq!(&tail, b"tail");
            } else {
                assert_eq!(fs::read(&dst_leaf).unwrap(), b"tiny");
            }
            if existing_depth < DEPTH {
                assert!(fs::metadata(&dst_b).unwrap().permissions().readonly());
                fs::set_permissions(&dst_b, fs::Permissions::from_mode(0o755)).unwrap();
            }
        }
        return;
    }

    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "node::files::transfer::native::tests::single_file_batches_after_carried_over_branch_respect_directory_limit",
        ])
        .env(CHILD, "1")
        .status()
        .unwrap();
    assert!(status.success());
}

#[tokio::test]
async fn source_link_changed_between_data_batches_rejects_final_commit() {
    use std::os::unix::fs::symlink;

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    fs::create_dir(&src).unwrap();
    symlink("first", src.join("alias")).unwrap();
    fs::File::create(src.join("big"))
        .unwrap()
        .set_len(MAX_BYTES + 1)
        .unwrap();
    fs::write(src.join("small"), b"tail").unwrap();

    let (mut peer, io) = duplex(64 * 1024);
    let receive = async {
        let entries: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
        let mut sizes = Vec::new();
        for entry in &entries {
            if let Entry::File(_, offer) = entry {
                sizes.push(offer.stamp.size);
            }
        }
        assert_eq!(sizes.len(), 2);
        frame::write_json(
            &mut peer,
            &Requests {
                copy: vec![0, 1],
                compare: vec![],
                ..Default::default()
            },
        )
        .await
        .unwrap();
        let drain = async |peer: &mut tokio::io::DuplexStream, size| {
            let dest = native::Destination::inspect(tmp.path().join("copy")).await?;
            let mut stage = dest.stage().await?;
            stream::read_data(peer, &mut stage, size).await
        };
        // Drain batch 0 (first file), receive its commit, then mutate the
        // enclosing directory's symlink before batch 1 commits.
        drain(&mut peer, sizes[0]).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMIT
        );
        fs::remove_file(src.join("alias")).unwrap();
        symlink("mutated", src.join("alias")).unwrap();
        frame::write_json(&mut peer, &stream::COMMITTED)
            .await
            .unwrap();
        let _ = drain(&mut peer, sizes[1]).await;
        // Sender must fail source verification before authorizing batch 1.
        assert!(frame::read_json::<String>(&mut peer).await.is_err());
    };
    let (result, ()) = tokio::join!(send::run(io, src.clone()), receive);
    assert!(
        matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
        "got {result:?}"
    );
}

#[tokio::test]
async fn long_link_targets_split_an_offer_at_the_frame_limit() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    let target = "part/".repeat(160);
    for i in 0..100 {
        std::os::unix::fs::symlink(&target, src.join(i.to_string())).unwrap();
    }
    let (sender, receiver) = duplex(4096);
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    assert_eq!(sent.unwrap().batches, 2);
    assert_eq!(received.unwrap().batches, 2);
    assert_eq!(fs::read_dir(dst).unwrap().count(), 100);
}

#[tokio::test]
async fn escaped_file_names_split_at_the_decoded_manifest_limit() {
    use std::time::{Duration, UNIX_EPOCH};

    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();
    // Escaping the quotes pushes the array over 64 KiB before 256 entries.
    for i in 0..200 {
        let name = format!("{i}{}", "\"".repeat(180));
        let file = fs::File::create(src.join(&name)).unwrap();
        file.set_len(1).unwrap();
        file.set_modified(UNIX_EPOCH + Duration::from_nanos(123_456_789))
            .unwrap();
        fs::hard_link(src.join(&name), dst.join(&name)).unwrap();
    }
    let (sender, receiver) = duplex(4096);
    let dest = Target::pin(dst).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    for stats in [sent.unwrap(), received.unwrap()] {
        assert_eq!((stats.manifest_frames, stats.skipped), (2, 200));
    }
}

#[tokio::test]
async fn oversized_manifest_length_is_rejected_before_reading_the_body() {
    let len = zstd::compress_bound(MAX_HEADER_BYTES) + 1;
    let mut wire = (len as u32).to_be_bytes().to_vec();
    wire.resize(4 + len, 0);
    let mut input = wire.as_slice();
    assert!(read_manifest(&mut input).await.is_err());
    assert_eq!(input.len(), len);
}

#[tokio::test]
async fn rejects_invalid_or_oversized_manifests_before_requesting_data() {
    // Keep the JSON valid on both sides of the decoded byte limit.
    let mut padded = serde_json::to_vec(&[dir(), file("new"), json!("leave")]).unwrap();
    padded.resize(MAX_HEADER_BYTES, b' ');
    let mut frame = Vec::new();
    write_manifest(&mut frame, &padded).await.unwrap();
    let entries = read_manifest(&mut frame.as_slice()).await.unwrap();
    assert_eq!(entries.len(), 3);

    padded.push(b' ');
    let oversized = zstd::bulk::compress(&padded, -1).unwrap();
    let streamed = zstd::stream::encode_all(padded.as_slice(), -1).unwrap();
    for wire in [b"bad".as_slice(), &oversized, &streamed] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("dst");
        let dest = Target::pin(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(1024);
        peer.write_u32(wire.len() as u32).await.unwrap();
        peer.write_all(wire).await.unwrap();
        peer.shutdown().await.unwrap();
        let send = async {
            let response: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(response["failed"]["code"], "transfer_failed");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert!(result.is_err());
        assert!(!path.exists());
    }
}

#[tokio::test]
async fn rejects_ambiguous_oversized_and_out_of_root_batches() {
    for entries in [
        vec![json!({"file":["",[1,2,3]]})],
        vec![json!({"file":["",[1,2,3,420,5]]})],
        vec![stamped_file("", 0, 0, 1_000_000_000)],
        vec![directory("", 0o7777)],
        vec![dir(), file("../outside")],
        vec![dir(), file("a/b")],
        vec![
            dir(),
            file(".okou-tmp-a0000000-0000-4000-8000-000000000001"),
        ],
        vec![dir(), file("file"), file("file")],
        vec![dir(), json!("leave"), file("")],
        vec![file("bad root")],
        vec![dir(); MAX_ENTRIES + 1],
        vec![],
    ] {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().join("root");
        let (mut peer, io) = duplex(MAX_HEADER_BYTES);
        send_entries(&mut peer, &entries).await;
        peer.shutdown().await.unwrap();
        let dest = Target::pin(root).await.unwrap();
        assert!(receive::run(io, dest, None, MAX_DIRECTORIES).await.is_err());
        let message: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(message["failed"]["code"], "transfer_failed");
        assert!(!temp.path().join("outside").exists());
    }
}

#[cfg(target_os = "macos")]
#[tokio::test]
async fn macos_rejects_equivalent_names_across_batches() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path().join("root");
    let (mut peer, io) = duplex(4096);
    let send = async {
        send_entries(&mut peer, &vec![dir(), file("Café")]).await;
        let _: Value = frame::read_json(&mut peer).await.unwrap();
        peer.write_all(b"one").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "committed"
        );
        send_entries(&mut peer, &vec![file("Cafe\u{301}"), json!("leave")]).await;
        peer.shutdown().await.unwrap();
        let failure: Value = frame::read_json(&mut peer).await.unwrap();
        assert!(
            failure["failed"]["message"]
                .as_str()
                .is_some_and(|msg| msg.contains("ambiguous_name")),
            "{failure}"
        );
    };
    let dest = Target::pin(root.clone()).await.unwrap();
    let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(result.is_err());
    assert_eq!(fs::read(root.join("Café")).unwrap(), b"one");
}

#[tokio::test]
async fn skip_checks_the_destination_again_at_commit() {
    let temp = tempfile::tempdir().unwrap();
    let target = temp.path().join("target");
    for (root, entries) in [
        (target.clone(), vec![file("")]),
        (
            temp.path().to_owned(),
            vec![dir(), file("target"), json!("leave")],
        ),
    ] {
        fs::write(&target, b"old").unwrap();
        fs::File::open(&target)
            .unwrap()
            .set_modified(std::time::UNIX_EPOCH + std::time::Duration::new(1710000000, 12))
            .unwrap();
        let (mut peer, io) = duplex(1024);
        let send = async {
            send_entries(&mut peer, &entries).await;
            let decisions: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(decisions, json!({"copy":[],"compare":[],"reuse":[]}));
            fs::write(&target, b"other").unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let receipt: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(receipt["failed"]["partial"], true);
        };
        let dest = Target::pin(root).await.unwrap();
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert!(
            matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch"))
        );
        assert_eq!(fs::read(&target).unwrap(), b"other");
    }
}

#[tokio::test]
async fn next_offer_arrives_before_receipt_but_no_more_data_is_committed() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("tree");
    fs::create_dir(&path).unwrap();
    let files = MAX_WINDOW;
    for i in 0..files {
        fs::write(path.join(i.to_string()), b"").unwrap();
    }
    let (mut peer, io) = duplex(32);
    let receive = async {
        let mut count = 0;
        for _ in 0..MAX_WINDOW / MAX_ENTRIES {
            let entries: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
            count += entries.len();
        }
        assert_eq!(count, MAX_WINDOW);
        let copy = (0..MAX_WINDOW - 1).collect();
        frame::write_json(
            &mut peer,
            &Requests {
                copy,
                compare: vec![],
                ..Default::default()
            },
        )
        .await
        .unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "commit"
        );
        let next: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
        assert_eq!(next.len(), 2);
        frame::write_json(
            &mut peer,
            &json!({"failed":Error::InsufficientSpace.details().1}),
        )
        .await
        .unwrap();
    };
    let (result, ()) = tokio::time::timeout(std::time::Duration::from_secs(5), async {
        tokio::join!(send::run(io, path), receive)
    })
    .await
    .unwrap();
    assert!(
        matches!(result,Err(TransferError::Rejected(msg)) if msg.contains("insufficient_space"))
    );
}

#[tokio::test]
async fn replacement_sources_are_rejected_before_reading_data_or_digests() {
    use tokio::io::AsyncReadExt;
    for (size, compare, link) in [(3, false, false), (4096, false, true), (3, true, false)] {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("source");
        let other = tmp.path().join("other");
        for (file, value) in [(&path, 1), (&other, 2)] {
            fs::write(file, vec![value; size]).unwrap();
            fs::File::open(file)
                .unwrap()
                .set_modified(std::time::UNIX_EPOCH)
                .unwrap();
        }
        let (mut peer, io) = duplex(1024);
        let receive = async {
            let _: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
            if link {
                fs::rename(&path, tmp.path().join("original")).unwrap();
                std::os::unix::fs::symlink("original", &path).unwrap();
            } else {
                fs::rename(&other, &path).unwrap();
            }
            let request = if compare {
                json!({"copy":[],"compare":[0],"reuse":[]})
            } else {
                json!({"copy":[0],"compare":[],"reuse":[]})
            };
            frame::write_json(&mut peer, &request).await.unwrap();
            assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        };
        let (result, ()) = tokio::join!(send::run(io, path.clone()), receive);
        assert!(result.is_err());
    }
}

#[tokio::test]
async fn a_changed_source_cannot_confirm_a_transfer_skip() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("file");
    fs::write(&path, b"old").unwrap();
    fs::File::open(&path)
        .unwrap()
        .set_modified(std::time::UNIX_EPOCH)
        .unwrap();
    let (mut peer, io) = duplex(1024);
    let receive = async {
        use tokio::io::AsyncReadExt;
        let _: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
        frame::write_json(&mut peer, &json!({"copy":[],"compare":[0],"reuse":[]}))
            .await
            .unwrap();
        peer.read_exact(&mut [0; 32]).await.unwrap();
        let new = dir.path().join("new");
        fs::write(&new, b"new").unwrap();
        fs::File::open(&new)
            .unwrap()
            .set_modified(std::time::UNIX_EPOCH)
            .unwrap();
        fs::rename(new, &path).unwrap();
        frame::write_json(&mut peer, &json!({"copy":[],"compare":[],"reuse":[]}))
            .await
            .unwrap();
        assert!(frame::read_json::<String>(&mut peer).await.is_err());
    };
    let (result, ()) = tokio::join!(send::run(io, path.clone()), receive);
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch"))
    );
}

#[tokio::test]
async fn compared_files_copy_from_the_start_for_raw_and_packed_batches() {
    for size in [3, stream::BUFFER + 1] {
        let temp = tempfile::tempdir().unwrap();
        let src = temp.path().join("src");
        let dst = temp.path().join("dst");
        let original = vec![0; size];
        let mut changed = original.clone();
        changed[size - 1] = 1;
        for (tree, contents) in [(&src, &changed), (&dst, &original)] {
            fs::create_dir(tree).unwrap();
            for (name, data) in [("same", &original), ("changed", contents)] {
                let path = tree.join(name);
                fs::write(&path, data).unwrap();
                fs::File::open(path)
                    .unwrap()
                    .set_modified(std::time::UNIX_EPOCH)
                    .unwrap();
            }
        }
        let (sender, receiver) = duplex(1024);
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (sent, received) = tokio::join!(
            send::run(sender, src),
            receive::run(receiver, dest, None, MAX_DIRECTORIES)
        );
        for stats in [sent.unwrap(), received.unwrap()] {
            assert_eq!((stats.files, stats.comparison_batches), (2, 1));
            assert_eq!((stats.skipped, stats.bytes), (1, size as u64));
        }
        assert_eq!(fs::read(dst.join("changed")).unwrap(), changed);
    }
}

#[tokio::test]
async fn unchanged_large_files_share_a_window_across_frames() {
    use std::os::unix::fs::{PermissionsExt, symlink};
    use std::time::{Duration, UNIX_EPOCH};

    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();
    for tree in [&src, &dst] {
        for i in 0..MAX_ENTRIES {
            symlink("relative", tree.join(i.to_string())).unwrap();
        }
        for name in ["big", "larger"] {
            let file = fs::File::create(tree.join(name)).unwrap();
            file.set_len(MAX_BYTES + 1).unwrap();
            file.set_modified(UNIX_EPOCH + Duration::from_nanos(123_456_789))
                .unwrap();
        }
    }
    // A precise metadata match needs no read permission on a nonempty source.
    fs::set_permissions(src.join("big"), fs::Permissions::from_mode(0o200)).unwrap();
    let (sender, receiver) = duplex(128);
    let dest = Target::pin(dst).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    for stats in [sent.unwrap(), received.unwrap()] {
        assert_eq!(
            (stats.manifest_frames, stats.manifest_windows, stats.batches),
            (2, 1, 1)
        );
        assert_eq!((stats.skipped, stats.bytes), (2, 0));
    }
}

#[test]
fn packed_reuse_scales_with_bytes_and_available_cores() {
    let mib = 1024 * 1024;
    let budget = ReuseBudget(8);
    for count in 2..=7 {
        assert_eq!(budget.cpu_workers(count, mib - 1), 1);
        assert_eq!(budget.cpu_workers(count, mib), count.min(4));
        assert_eq!(ReuseBudget(2).cpu_workers(count, MAX_BYTES), 2);
    }
    assert_eq!(budget.cpu_workers(1, MAX_BYTES), 1);
    assert_eq!(budget.cpu_workers(8, 128 * 1024 - 1), 1);
    assert_eq!(budget.cpu_workers(8, 128 * 1024), 4);
    assert_eq!(budget.cpu_workers(256, 0), 1);

    // Tags do not increase the count for either payload threshold.
    let sizes = [0, 0, 0, 0, 0, 0, 0, 1024 * 1024];
    assert_eq!(budget.payload_workers(sizes.into_iter()), 1);
    let sizes = [0, 0, 0, 0, 0, 0, 64 * 1024, 64 * 1024];
    assert_eq!(budget.payload_workers(sizes.into_iter()), 1);
    let sizes = [0, 0, 0, 0, 0, 0, 512 * 1024, 512 * 1024];
    assert_eq!(budget.payload_workers(sizes.into_iter()), 2);
    for (cores, expected) in [(1, 1), (2, 2), (4, 4), (8, 4)] {
        assert_eq!(ReuseBudget(cores).cpu_workers(6, MAX_BYTES), expected);
    }
}

#[test]
fn packed_workers_report_the_first_error_in_file_order() {
    let (ready, wait) = std::sync::mpsc::channel();
    let cancelled = CancellationToken::new();
    let result = run_shards(
        [Some(wait), None],
        Some(&cancelled),
        |wait| -> io::Result<()> {
            if let Some(wait) = wait {
                wait.recv_timeout(std::time::Duration::from_secs(5))
                    .unwrap();
                assert!(!cancelled.is_cancelled());
                Err(io::ErrorKind::PermissionDenied.into())
            } else {
                ready.send(()).unwrap();
                Err(io::ErrorKind::NotFound.into())
            }
        },
        |_, _| {},
    );
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::PermissionDenied);
}

#[tokio::test]
async fn packed_workers_stop_later_reads_before_joining_them() {
    let cancelled = CancellationToken::new();
    // Release the waiting worker even if the test times out.
    let _stop = cancelled.clone().drop_guard();
    let workers = tokio::task::spawn_blocking(move || {
        let runtime = tokio::runtime::Handle::current();
        run_shards(
            [0, 1, 2],
            Some(&cancelled),
            |index| -> io::Result<()> {
                match index {
                    0 => Ok(()),
                    1 => Err(io::ErrorKind::NotFound.into()),
                    _ => {
                        runtime.block_on(cancelled.cancelled());
                        Err(io::ErrorKind::Interrupted.into())
                    }
                }
            },
            |_, _| {},
        )
    });
    let result = tokio::time::timeout(std::time::Duration::from_secs(5), workers)
        .await
        .expect("later read outlived the first failure")
        .unwrap();
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::NotFound);
}

#[test]
fn uneven_packed_files_keep_nonempty_ordered_shards() {
    let files = [1, 2, 3, 4, 5, 6, 7_000_000];
    for count in 2..=files.len() {
        let tail = &files[files.len() - count..];
        let workers = count.min(4);
        let ranges = partition_by_weight(tail, workers, |size| file_weight(*size));
        assert_eq!(ranges.len(), workers);
        assert!(ranges.iter().all(|range| !range.is_empty()));
        assert!(ranges.into_iter().flatten().eq(0..count));
    }
}

#[test]
fn a_small_tail_does_not_put_two_large_files_on_one_worker() {
    for workers in 2..=4 {
        let mut sizes = vec![1536 * 1024; workers];
        sizes[1] = 2 * 1024 * 1024;
        sizes.push(4096);
        let ranges = partition_by_weight(&sizes, workers, |size| file_weight(*size));
        let heaviest = ranges
            .iter()
            .map(|range| sizes[range.clone()].iter().sum::<u64>())
            .max()
            .unwrap();
        assert!(heaviest <= 2 * 1024 * 1024 + 4096, "{ranges:?}");
    }
}

#[test]
fn data_batches_split_by_byte_budget_and_isolate_large_files() {
    let batches = data_batches(vec![MAX_BYTES, 0, 1, MAX_BYTES + 1, 0], |size| *size);
    assert_eq!(
        batches,
        vec![vec![MAX_BYTES, 0], vec![1], vec![MAX_BYTES + 1], vec![0]]
    );
}

#[tokio::test]
async fn only_requested_data_splits_the_commit_and_directories_finish_last() {
    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::File::create(src.join("big"))
        .unwrap()
        .set_len(MAX_BYTES + 1)
        .unwrap();
    fs::write(src.join("small"), b"data").unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    for stats in [sent.unwrap(), received.unwrap()] {
        assert!(stats.payload_bytes < 4096);
        assert_eq!(
            (stats.manifest_frames, stats.manifest_windows, stats.batches),
            (1, 1, 2)
        );
        assert_eq!((stats.files, stats.bytes), (2, MAX_BYTES + 5));
    }
    assert_eq!(fs::metadata(dst.join("big")).unwrap().len(), MAX_BYTES + 1);
    assert_eq!(fs::read(dst.join("small")).unwrap(), b"data");
    assert_eq!(
        fs::metadata(dst).unwrap().modified().unwrap(),
        fs::metadata(src).unwrap().modified().unwrap()
    );
}

#[tokio::test]
async fn interrupted_window_keeps_only_acknowledged_data_and_revokes_temporary_access() {
    use std::os::unix::fs::PermissionsExt;

    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("dst");
    let dest = Target::pin(path.clone()).await.unwrap();
    let (mut peer, io) = duplex(1024);
    let send = async {
        let entries = [
            directory("", 0o555),
            file("first"),
            stamped_file("second", MAX_BYTES, 0, 1),
            json!("leave"),
        ];
        send_entries(&mut peer, &entries).await;
        assert_eq!(
            frame::read_json::<Value>(&mut peer).await.unwrap(),
            json!({"copy":[0,1],"compare":[],"reuse":[]})
        );
        peer.write_all(b"one").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            "committed"
        );
        peer.write_all(b"partial").await.unwrap();
        peer.shutdown().await.unwrap();
    };
    let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(result.is_err());
    assert_eq!(fs::read(path.join("first")).unwrap(), b"one");
    assert_eq!(fs::read_dir(&path).unwrap().count(), 1);
    assert_eq!(fs::metadata(&path).unwrap().permissions().mode() & 0o200, 0);
}

#[tokio::test]
async fn rejection_stops_a_blocked_following_manifest_frame() {
    let temp = tempfile::tempdir().unwrap();
    for i in 0..MAX_ENTRIES + 32 {
        std::os::unix::fs::symlink("target", temp.path().join(i.to_string())).unwrap();
    }
    let (mut peer, io) = duplex(32);
    let receive = async {
        let first: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
        assert_eq!(first.len(), MAX_ENTRIES);
        frame::write_json(
            &mut peer,
            &json!({"failed":Error::PermissionDenied.details().1}),
        )
        .await
        .unwrap();
    };
    let (result, ()) = tokio::time::timeout(std::time::Duration::from_secs(5), async {
        tokio::join!(send::run(io, temp.path().to_owned()), receive)
    })
    .await
    .unwrap();
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("permission_denied"))
    );
}

#[test]
fn sparse_requests_must_be_ordered_disjoint_and_in_range() {
    for (copy, compare, reuse) in [
        (vec![1, 0], vec![], vec![]),
        (vec![0], vec![0], vec![]),
        (vec![], vec![0, 0], vec![]),
        (vec![2], vec![], vec![]),
        (vec![0], vec![], vec![0]),
        (vec![], vec![0], vec![0]),
        (vec![], vec![], vec![1, 0]),
        (vec![], vec![], vec![0, 0]),
        (vec![], vec![], vec![2]),
    ] {
        assert!(
            Requests {
                copy,
                compare,
                reuse,
            }
            .decisions(2)
            .is_err()
        );
    }
    let valid = Requests {
        copy: vec![0],
        compare: vec![],
        reuse: vec![1],
    }
    .decisions(2)
    .unwrap();
    assert_eq!(
        valid,
        vec![
            crate::node::files::transfer::Plan::Copy,
            crate::node::files::transfer::Plan::Reuse
        ]
    );
}

#[tokio::test]
async fn an_invalid_second_frame_rejects_the_entire_window_before_requesting_data() {
    for (next, reason) in [
        (file("1"), "ambiguous_name"),
        (
            stamped_file("new", 4, 1, 1_000_000_000),
            "Invalid modification time",
        ),
    ] {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("dst");
        let dest = Target::pin(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(128);
        let send = async {
            let mut first = vec![dir()];
            first.extend((1..MAX_ENTRIES).map(|i| file(&i.to_string())));
            send_entries(&mut peer, &first).await;
            send_entries(&mut peer, &[next, json!("leave")]).await;
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert!(matches!(result, Err(TransferError::Rejected(msg)) if msg.contains(reason)));
        assert!(!path.exists());
    }
}

#[tokio::test]
async fn files_preserve_individual_sizes_modes_and_timestamps() {
    use std::os::unix::fs::PermissionsExt;
    use std::time::{Duration, UNIX_EPOCH};

    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    for i in 0..8 {
        let path = src.join(i.to_string());
        fs::write(&path, vec![42; i]).unwrap();
        fs::set_permissions(
            &path,
            fs::Permissions::from_mode(if i == 3 { 0o755 } else { 0o644 }),
        )
        .unwrap();
        let time = UNIX_EPOCH + Duration::from_nanos(if i == 5 { 789 } else { 123 });
        fs::File::open(path).unwrap().set_modified(time).unwrap();
    }
    let (sender, receiver) = duplex(128);
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    assert_eq!(sent.unwrap().bytes, 28);
    assert_eq!(received.unwrap().bytes, 28);
    for i in 0..8 {
        let name = i.to_string();
        let original = fs::metadata(src.join(&name)).unwrap();
        let copy = fs::metadata(dst.join(&name)).unwrap();
        assert_eq!(original.len(), copy.len());
        assert_eq!(original.modified().unwrap(), copy.modified().unwrap());
        assert_eq!(
            original.permissions().mode() & 0o100,
            copy.permissions().mode() & 0o100
        );
    }
}

#[tokio::test]
async fn the_entire_next_manifest_can_arrive_before_the_previous_receipt() {
    let temp = tempfile::tempdir().unwrap();
    for n in 0..2 * MAX_WINDOW - 2 {
        std::os::unix::fs::symlink("target", temp.path().join(n.to_string())).unwrap();
    }
    let (mut peer, io) = duplex(128);
    let receive = async {
        for round in 0..2 {
            for _ in 0..MAX_WINDOW / MAX_ENTRIES {
                let entries: Vec<Entry> = read_manifest(&mut peer).await.unwrap();
                assert_eq!(entries.len(), MAX_ENTRIES);
            }
            if round == 0 {
                frame::write_json(
                    &mut peer,
                    &Requests {
                        copy: vec![],
                        compare: vec![],
                        ..Default::default()
                    },
                )
                .await
                .unwrap();
                assert_eq!(
                    frame::read_json::<String>(&mut peer).await.unwrap(),
                    stream::COMMIT
                );
            }
        }
        frame::write_json(
            &mut peer,
            &json!({"failed":Error::InsufficientSpace.details().1}),
        )
        .await
        .unwrap();
    };
    let (result, ()) = tokio::time::timeout(std::time::Duration::from_secs(5), async {
        tokio::join!(send::run(io, temp.path().to_owned()), receive)
    })
    .await
    .unwrap();
    assert!(
        matches!(result,Err(TransferError::Rejected(msg)) if msg.contains("insufficient_space"))
    );
}

#[tokio::test]
async fn consecutive_packed_blocks_resume_partial_writes_without_repeating_bytes() {
    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    let size = (MAX_BYTES / 2 + 1) as usize;
    fs::write(src.join("one"), vec![31; size]).unwrap();
    fs::write(src.join("two"), vec![47; size]).unwrap();
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(8);
    let (sent, received) = tokio::time::timeout(std::time::Duration::from_secs(10), async {
        tokio::join!(
            Endpoint::Send(src.clone()).transfer(sender, None),
            Endpoint::Receive(Box::new(dest)).transfer(receiver, None)
        )
    })
    .await
    .unwrap();
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.batches, 2);
    assert_eq!(sent.bytes, MAX_BYTES + 2);
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert!(sent.control_bytes > 0);
    assert_eq!(sent.control_bytes, received.control_bytes);
    for name in ["one", "two"] {
        assert_eq!(
            fs::read(src.join(name)).unwrap(),
            fs::read(dst.join(name)).unwrap()
        );
    }
}

#[tokio::test]
async fn packed_files_preserve_boundaries_and_count_encoded_bytes() {
    let temp = tempfile::tempdir().unwrap();
    let src = temp.path().join("src");
    let dst = temp.path().join("dst");
    fs::create_dir(&src).unwrap();
    for n in [0usize, 1, 4095, 65536] {
        fs::write(src.join(n.to_string()), vec![n as u8; n]).unwrap();
    }
    let (sender, receiver) = duplex(128);
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MAX_DIRECTORIES)
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.bytes, 69632);
    assert!(sent.payload_bytes < 1024);
    assert_eq!(
        (sent.payload_bytes, sent.bytes),
        (received.payload_bytes, received.bytes)
    );
    for child in fs::read_dir(src).unwrap() {
        let child = child.unwrap();
        assert_eq!(
            fs::read(dst.join(child.file_name())).unwrap(),
            fs::read(child.path()).unwrap()
        );
    }
}

#[tokio::test]
async fn raw_and_invalid_packed_blocks_respect_the_declared_file_length() {
    let wrong_length = zstd::bulk::compress(&[1; 4095], 1).unwrap();
    for (length, data) in [
        (0, vec![]),
        (4097, vec![]),
        (wrong_length.len(), wrong_length),
        (4096, vec![7; 4096]),
    ] {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("file");
        let dest = Target::pin(path.clone()).await.unwrap();
        let (mut peer, io) = duplex(8192);
        let send = async {
            send_entries(&mut peer, &[stamped_file("", 4096, 2, 3)]).await;
            let _: Requests = frame::read_json(&mut peer).await.unwrap();
            peer.write_u32(length as u32).await.unwrap();
            peer.write_all(&data).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        if length == 4096 {
            assert_eq!(result.unwrap().payload_bytes, 4096);
            assert_eq!(fs::read(&path).unwrap(), data);
        } else {
            assert!(result.is_err());
            assert!(!path.exists());
        }
    }
}

#[tokio::test]
async fn cancelled_transfer_with_nested_empty_directories_leaves_no_staging_or_open_modes() {
    use std::os::unix::fs::PermissionsExt;

    let tmp = tempfile::tempdir().unwrap();
    let dst = tmp.path().join("dst");
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (mut peer, io) = duplex(8192);
    let send = async {
        // Send a short single-frame window containing a nested empty/link-only
        // subtree plus a file whose payload truncates before COMMIT.
        send_entries(
            &mut peer,
            &vec![
                directory("", 0o555),
                directory("empty", 0o755),
                directory("deep", 0o755),
                json!({"link": ["sym", "target"]}),
                json!("leave"),
                json!("leave"),
                file("part"),
                json!("leave"),
            ],
        )
        .await;
        let req: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(req.copy, vec![0]);
        // Drop the peer before sending payload/COMMIT to cancel after build_plan.
        drop(peer);
    };
    let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
    assert!(result.is_err());
    // Staging the single-file batch materialized `dst` with temporary owner-write
    // access. Dropping the aborted plan must not be blocked by an Arc cycle from
    // `empty`/`deep`, so WriteDirectory::drop must restore mode 0o555 and leave
    // no staging file behind.
    let mode = fs::metadata(&dst).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode, 0o555);
    assert_eq!(fs::read_dir(&dst).unwrap().count(), 0);
    fs::set_permissions(&dst, fs::Permissions::from_mode(0o755)).unwrap();

    // Also test aborting after a 0o555 directory has already been opened in an
    // earlier window while window 2 has deferred nested empty subtrees.
    let dst2 = tmp.path().join("dst2");
    let dest2 = Target::pin(dst2.clone()).await.unwrap();
    let (mut peer, io) = duplex(8192);
    let send2 = async {
        send_entries(&mut peer, &vec![directory("", 0o555), file("first")]).await;
        let req: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(req.copy, vec![0]);
        peer.write_all(b"abc").await.unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMITTED
        );
        // Window 2 attaches nested deferred subdirectories to the already-open
        // 0o555 root, then disconnects before sending the file payload.
        send_entries(
            &mut peer,
            &vec![
                directory("empty", 0o755),
                directory("deep", 0o755),
                json!("leave"),
                json!("leave"),
                file("second"),
                json!("leave"),
            ],
        )
        .await;
        let req: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(req.copy, vec![0]);
        drop(peer);
    };
    let (result2, ()) = tokio::join!(receive::run(io, dest2, None, MAX_DIRECTORIES), send2);
    assert!(result2.is_err());
    // The already-opened 0o555 root must have been dropped (not pinned by an
    // Arc cycle), running WriteDirectory::drop and restoring mode 0o555.
    let mode = fs::metadata(&dst2).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode, 0o555);
    // Restore owner write so tempdir cleanup succeeds.
    fs::set_permissions(&dst2, fs::Permissions::from_mode(0o755)).unwrap();
    assert_eq!(fs::read(dst2.join("first")).unwrap(), b"abc");
}

#[tokio::test]
async fn deferred_open_leaf_existing_subtree_does_not_open_unchanged_ancestors() {
    use nix::sys::resource::{Resource, setrlimit};
    use std::os::unix::fs::MetadataExt;

    const CHILD: &str = "OKOU_TRANSFER_DEFERRED_OPEN_LEAF_FD_LIMIT";
    const DEPTH: usize = 60;
    if std::env::var_os(CHILD).is_some() {
        // Opening all 60 unchanged existing ancestors alongside root and the
        // already-open leaf exceeds this 64-FD limit; keeping ancestors unopened
        // stays well below it.
        setrlimit(Resource::RLIMIT_NOFILE, 64, 64).unwrap();
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        let mut dir_paths = vec![dst.clone()];
        let mut leaf_dir = dst.clone();
        for i in 0..DEPTH {
            leaf_dir = leaf_dir.join(format!("d{i}"));
            dir_paths.push(leaf_dir.clone());
        }
        fs::create_dir_all(&leaf_dir).unwrap();
        fs::write(leaf_dir.join("leaf"), b"old").unwrap();
        let stamped_dir = |name: &str, path: &Path| {
            let meta = fs::metadata(path).unwrap();
            json!({"directory":[name,[0, meta.mtime(), meta.mtime_nsec() as u32, meta.mode() & 0o7777]]})
        };

        let file_size = LARGE_FILE_SIZE;
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let send = async move {
            // Window 0 enters 60 existing directories and replaces a large file
            // in the deepest leaf, triggering open_leaf_existing while leaving
            // d0..d58 unopened.
            let mut window0 = Vec::with_capacity(DEPTH + 2);
            window0.push(stamped_dir("", &dir_paths[0]));
            for (i, path) in dir_paths.iter().enumerate().skip(1) {
                window0.push(stamped_dir(&format!("d{}", i - 1), path));
            }
            window0.push(stamped_file("leaf", file_size, 1710000000, 2));
            send_entries(&mut peer, &window0).await;
            assert_eq!(
                frame::read_json::<Value>(&mut peer).await.unwrap(),
                json!({"copy":[0],"compare":[],"reuse":[]})
            );
            write_large_file(&mut peer).await;
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            assert_eq!(
                frame::read_json::<String>(&mut peer).await.unwrap(),
                stream::COMMITTED
            );

            // Window 1 has no copied files, creates a new empty child inside the
            // already-open leaf, and leaves all 60 directories + root.
            let mut window1 = Vec::with_capacity(DEPTH + 3);
            window1.push(directory("new_empty", 0o755));
            window1.push(json!("leave"));
            window1.extend(std::iter::repeat_n(json!("leave"), DEPTH + 1));
            send_entries(&mut peer, &window1).await;
            assert_eq!(
                frame::read_json::<Value>(&mut peer).await.unwrap(),
                json!({"copy":[],"compare":[],"reuse":[]})
            );
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            assert_eq!(
                frame::read_json::<String>(&mut peer).await.unwrap(),
                stream::COMMITTED
            );
        };
        let (received, ()) = tokio::join!(receive::run(io, dest, None, 16), send);
        let received = received.unwrap();
        assert_eq!(received.files, 1);
        assert_eq!(received.manifest_windows, 2);
        assert!(leaf_dir.join("new_empty").is_dir());
        let mut f = fs::File::open(leaf_dir.join("leaf")).unwrap();
        assert_eq!(f.metadata().unwrap().len(), file_size);
        let mut tail = [0u8; 4];
        std::io::Seek::seek(&mut f, std::io::SeekFrom::End(-4)).unwrap();
        std::io::Read::read_exact(&mut f, &mut tail).unwrap();
        assert_eq!(&tail, b"tail");
        return;
    }

    let status = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "node::files::transfer::native::tests::deferred_open_leaf_existing_subtree_does_not_open_unchanged_ancestors",
        ])
        .env(CHILD, "1")
        .status()
        .unwrap();
    assert!(status.success());
}

#[test]
fn scratch_buffer_growth_stays_bounded_by_max_bytes() {
    let max = MAX_BYTES as usize;
    let mut buf = Vec::new();
    ensure_scratch_len(&mut buf, 16 * 1024);
    assert_eq!(buf.len(), 16 * 1024);
    assert_eq!(buf.capacity(), 16 * 1024);

    // Growing just under MAX_BYTES and then up to MAX_BYTES must cap at MAX_BYTES
    // instead of doubling to 2 * MAX_BYTES.
    ensure_scratch_len(&mut buf, max - 4096);
    assert_eq!(buf.len(), max - 4096);
    assert_eq!(buf.capacity(), max - 4096);

    ensure_scratch_len(&mut buf, max);
    assert_eq!(buf.len(), max);
    assert_eq!(buf.capacity(), max);

    // Shrinking requests reuse the existing allocation without reallocating.
    let ptr = buf.as_ptr();
    ensure_scratch_len(&mut buf, 4096);
    assert_eq!(buf.as_ptr(), ptr);
    assert_eq!(buf.capacity(), max);
}

fn pseudo_random(len: usize, seed: u8) -> Vec<u8> {
    let mut out = vec![0u8; len];
    let mut state: u64 = 0xD1B5_4A32_D192_ED03 ^ u64::from(seed);
    for b in &mut out {
        state = state
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1);
        *b = (state >> 56) as u8;
    }
    out
}

#[tokio::test]
async fn transfer_reuse_packed_and_large_batches_reduce_wire_bytes_and_match_stats() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir_all(src.join("sub")).unwrap();

    let t1 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_000, 111_000);
    let t2 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_100, 222_000);

    let big_len = MAX_BYTES as usize + 64 * 1024 + 17;
    let big_base = pseudo_random(big_len, 1);
    let mid_base = pseudo_random(512 * 1024 + 333, 2);
    let prepend_base = pseudo_random(256 * 1024, 3);
    let touch_base = pseudo_random(256 * 1024 + 19, 4);

    let write_stamped = |path: &Path, data: &[u8], ts: std::time::SystemTime| {
        fs::write(path, data).unwrap();
        fs::File::open(path).unwrap().set_modified(ts).unwrap();
    };

    write_stamped(&src.join("00_skip.bin"), &mid_base, t1);
    write_stamped(&src.join("01_small.txt"), b"hello", t1);
    write_stamped(&src.join("02_edit.bin"), &mid_base, t1);
    write_stamped(&src.join("03_prepend.bin"), &prepend_base, t1);
    write_stamped(&src.join("04_touch.bin"), &touch_base, t1);
    write_stamped(&src.join("05_big.bin"), &big_base, t1);
    write_stamped(&src.join("sub/06_fresh_tail.bin"), b"initial", t1);

    // Initial full sync into dst.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (s0, r0) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    s0.unwrap();
    r0.unwrap();

    // Mutate: keep 00_skip unchanged, modify tiny + packed >= 4 KiB + large > 8 MiB
    // + add a fresh pure-Copy trailing file to exercise Reuse -> Reuse -> Copy transitions.
    write_stamped(&src.join("01_small.txt"), b"world!", t2);
    let mut edited = mid_base.clone();
    for b in &mut edited[64 * 1024..64 * 1024 + 4096] {
        *b ^= 0x55;
    }
    write_stamped(&src.join("02_edit.bin"), &edited, t2);
    let mut prepended = vec![0x42];
    prepended.extend_from_slice(&prepend_base);
    write_stamped(&src.join("03_prepend.bin"), &prepended, t2);
    write_stamped(&src.join("04_touch.bin"), &touch_base, t2);
    let mut big_edited = big_base.clone();
    for b in &mut big_edited[4 * 1024 * 1024..4 * 1024 * 1024 + 4096] {
        *b ^= 0xa5;
    }
    write_stamped(&src.join("05_big.bin"), &big_edited, t2);
    write_stamped(
        &src.join("sub/07_new_copy.bin"),
        &pseudo_random(32 * 1024, 7),
        t2,
    );

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    let sent = sent.unwrap();
    let received = received.unwrap();

    assert_eq!(sent.files, 8);
    assert_eq!(sent.skipped, 2); // 00_skip.bin and sub/06_fresh_tail.bin
    assert_eq!(sent.bytes, received.bytes);
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert_eq!(sent.control_bytes, received.control_bytes);
    assert_eq!(sent.batches, received.batches);
    // Logical bytes are ~9.6 MiB incompressible; delta payload must be tiny (< 128 KiB).
    assert!(
        sent.payload_bytes < 128 * 1024,
        "expected compact transfer delta payload, got {} / {} bytes",
        sent.payload_bytes,
        sent.bytes
    );

    for rel in [
        "00_skip.bin",
        "01_small.txt",
        "02_edit.bin",
        "03_prepend.bin",
        "04_touch.bin",
        "05_big.bin",
        "sub/06_fresh_tail.bin",
        "sub/07_new_copy.bin",
    ] {
        assert_eq!(
            fs::read(src.join(rel)).unwrap(),
            fs::read(dst.join(rel)).unwrap(),
            "mismatch on {rel}"
        );
    }
}

#[tokio::test]
async fn transfer_reuse_upgrades_whole_second_compare_mismatch_and_skips_matches() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();

    let whole_sec = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_725_000_000);
    let data = pseudo_random(256 * 1024, 13);
    let mut edited = data.clone();
    edited[100_000] ^= 0xff;

    for (path, bytes) in [
        (src.join("same.bin"), &data),
        (dst.join("same.bin"), &data),
        (src.join("diff.bin"), &edited),
        (dst.join("diff.bin"), &data),
    ] {
        fs::write(&path, bytes).unwrap();
        fs::File::open(&path)
            .unwrap()
            .set_modified(whole_sec)
            .unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.comparison_batches, 1);
    assert_eq!(sent.skipped, 1);
    assert_eq!(sent.bytes, data.len() as u64);
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert!(
        sent.payload_bytes < 16 * 1024,
        "expected compare mismatch upgrade to reuse, got {} bytes",
        sent.payload_bytes
    );
    assert_eq!(fs::read(dst.join("diff.bin")).unwrap(), edited);
}

#[tokio::test]
async fn transfer_reuse_rejects_stale_basis_and_corrupt_packed_delta() {
    let tmp = tempfile::tempdir().unwrap();
    let dst = tmp.path().join("dst");
    fs::create_dir(&dst).unwrap();
    let base = pseudo_random(64 * 1024, 21);
    let concurrent = pseudo_random(64 * 1024, 22);
    let file_path = dst.join("item.bin");
    fs::write(&file_path, &base).unwrap();

    // Case 1: basis replaced before receiver reads it -> SIG_TAG_FAILURE propagated.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (mut peer, io) = duplex(64 * 1024);
    let mock_sender = async {
        send_entries(
            &mut peer,
            &[
                dir(),
                stamped_file("item.bin", base.len() as u64, 1_730_000_000, 99),
                json!("leave"),
            ],
        )
        .await;
        let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reqs.reuse, vec![0]);
        // Concurrent swap before receiver finishes opening basis (or right after request).
        let swap = tmp.path().join("swap");
        fs::write(&swap, &concurrent).unwrap();
        fs::rename(&swap, &file_path).unwrap();
        // Either signature phase fails with version_mismatch or final commit does;
        // feed valid delta if signature already passed before the rename race.
        match delta::read_signature_frame(&mut peer, &mut None).await {
            Err(TransferError::Rejected(msg)) => {
                assert!(msg.contains("version_mismatch"), "{msg}");
            }
            Ok(raw_sig) => {
                let mut slice = raw_sig.as_slice();
                let sig = delta::Signature::decode_from(&mut slice).unwrap();
                let (ops, digest) = delta::encode_slice(&base, sig);
                let mut raw = vec![delta::PACKED_DELTA];
                raw.extend_from_slice(&(ops.len() as u32).to_be_bytes());
                raw.extend_from_slice(&ops);
                raw.extend_from_slice(&digest);
                peer.write_u32(raw.len() as u32).await.unwrap();
                peer.write_u32(raw.len() as u32).await.unwrap();
                peer.write_all(&raw).await.unwrap();
                let _ = frame::write_json(&mut peer, &stream::COMMIT).await;
                let reply: Value = frame::read_json(&mut peer).await.unwrap();
                assert!(
                    reply["failed"]["message"]
                        .as_str()
                        .is_some_and(|m| m.contains("version_mismatch")),
                    "{reply}"
                );
            }
            other => panic!("unexpected result: {other:?}"),
        }
    };
    let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), mock_sender);
    assert!(res.is_err());
    assert_eq!(fs::read(&file_path).unwrap(), concurrent);

    // Case 2: sender supplies corrupt packed reuse digest -> receiver rejects cleanly.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (mut peer, io) = duplex(64 * 1024);
    let corrupt_sender = async {
        send_entries(
            &mut peer,
            &[
                dir(),
                stamped_file("item.bin", concurrent.len() as u64, 1_730_000_001, 99),
                json!("leave"),
            ],
        )
        .await;
        let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reqs.reuse, vec![0]);
        let raw_sig = delta::read_signature_frame(&mut peer, &mut None)
            .await
            .unwrap();
        let mut slice = raw_sig.as_slice();
        let sig = delta::Signature::decode_from(&mut slice).unwrap();
        let (ops, mut digest) = delta::encode_slice(&concurrent, sig);
        digest[0] ^= 0xff;
        let mut raw = vec![delta::PACKED_DELTA];
        raw.extend_from_slice(&(ops.len() as u32).to_be_bytes());
        raw.extend_from_slice(&ops);
        raw.extend_from_slice(&digest);
        peer.write_u32(raw.len() as u32).await.unwrap();
        peer.write_u32(raw.len() as u32).await.unwrap();
        peer.write_all(&raw).await.unwrap();
        let _ = frame::write_json(&mut peer, &stream::COMMIT).await;
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["code"], "transfer_failed");
    };
    let (res, ()) = tokio::join!(
        receive::run(io, dest, None, MAX_DIRECTORIES),
        corrupt_sender
    );
    assert!(res.is_err());
    assert_eq!(fs::read(&file_path).unwrap(), concurrent);
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn transfer_replaces_write_only_destination_without_reading_existing_basis() {
    use std::os::unix::fs::PermissionsExt;

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();

    let old_data = pseudo_random(32 * 1024, 30);
    let new_data = pseudo_random(32 * 1024, 31);
    let t1 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_000, 1);
    let t2 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_010, 2);

    fs::write(dst.join("wo.bin"), &old_data).unwrap();
    fs::File::open(dst.join("wo.bin"))
        .unwrap()
        .set_modified(t1)
        .unwrap();
    fs::set_permissions(dst.join("wo.bin"), fs::Permissions::from_mode(0o200)).unwrap();

    fs::write(src.join("wo.bin"), &new_data).unwrap();
    fs::File::open(src.join("wo.bin"))
        .unwrap()
        .set_modified(t2)
        .unwrap();

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MAX_DIRECTORIES),
    );
    sent.unwrap();
    received.unwrap();

    fs::set_permissions(dst.join("wo.bin"), fs::Permissions::from_mode(0o600)).unwrap();
    assert_eq!(fs::read(dst.join("wo.bin")).unwrap(), new_data);
}

#[tokio::test]
async fn transfer_reuse_respects_low_fd_budget_across_many_modified_files() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    let t1 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_000, 500);
    let t2 = std::time::UNIX_EPOCH + std::time::Duration::new(1_720_000_050, 900);

    let template = pseudo_random(16 * 1024, 41);
    let mut edited = template.clone();
    edited[8192] ^= 0xff;

    for d in 0..40 {
        let sdir = src.join(format!("d{d:02}"));
        let ddir = dst.join(format!("d{d:02}"));
        fs::create_dir_all(&sdir).unwrap();
        fs::create_dir_all(&ddir).unwrap();
        for f in 0..3 {
            let name = format!("f{f}.bin");
            fs::write(ddir.join(&name), &template).unwrap();
            fs::File::open(ddir.join(&name))
                .unwrap()
                .set_modified(t1)
                .unwrap();
            fs::write(sdir.join(&name), &edited).unwrap();
            fs::File::open(sdir.join(&name))
                .unwrap()
                .set_modified(t2)
                .unwrap();
        }
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, MIN_DIRECTORIES),
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.files, 120);
    assert_eq!(sent.bytes, 120 * 16 * 1024);
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert!(
        sent.payload_bytes < 256 * 1024,
        "expected compact low-FD transfer delta, got {} / {} bytes",
        sent.payload_bytes,
        sent.bytes
    );
    assert_eq!(fs::read(dst.join("d39/f2.bin")).unwrap(), edited);
}

#[tokio::test]
async fn transfer_reuse_large_file_rejects_stale_basis_corrupt_stream_and_cancellation() {
    let tmp = tempfile::tempdir().unwrap();
    let dst = tmp.path().join("dst");
    fs::create_dir(&dst).unwrap();
    let big_size = MAX_BYTES as usize + 4096;
    let base = pseudo_random(big_size, 51);
    let concurrent = pseudo_random(big_size, 52);
    let file_path = dst.join("big.bin");
    fs::write(&file_path, &base).unwrap();

    // Case 1: peer sends corrupt streaming delta (bad opcode / OOB block / flipped digest).
    for mode in ["bad_opcode", "oob_block", "bad_digest", "disconnect"] {
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let mock_sender = async {
            send_entries(
                &mut peer,
                &[
                    dir(),
                    stamped_file("big.bin", big_size as u64, 1_730_000_000, 99),
                    json!("leave"),
                ],
            )
            .await;
            let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reqs.reuse, vec![0]);
            let raw_sig = delta::read_signature_frame(&mut peer, &mut None)
                .await
                .unwrap();
            let mut slice = raw_sig.as_slice();
            let sig = delta::Signature::decode_from(&mut slice).unwrap();
            assert!(slice.is_empty());
            match mode {
                "bad_opcode" => {
                    peer.write_u32(1).await.unwrap();
                    peer.write_u32(1).await.unwrap();
                    peer.write_all(&[0x99]).await.unwrap();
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
                "bad_digest" => {
                    let (ops, mut digest) = delta::encode_slice(&base, sig);
                    digest[0] ^= 0xff;
                    peer.write_u32(ops.len() as u32).await.unwrap();
                    peer.write_u32(ops.len() as u32).await.unwrap();
                    peer.write_all(&ops).await.unwrap();
                    peer.write_u32(0).await.unwrap();
                    peer.write_all(&digest).await.unwrap();
                }
                _ => {
                    peer.shutdown().await.unwrap();
                    return;
                }
            }
            let _ = frame::write_json(&mut peer, &stream::COMMIT).await;
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(
                reply["failed"]["code"], "transfer_failed",
                "{mode}: {reply}"
            );
        };
        let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), mock_sender);
        assert!(res.is_err(), "{mode} should fail");
        assert_eq!(fs::read(&file_path).unwrap(), base);
        assert_eq!(fs::read_dir(&dst).unwrap().count(), 1);
    }

    // Case 2: basis replaced concurrently before receiver completes large-file reuse.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (mut peer, io) = duplex(64 * 1024);
    let stale_sender = async {
        send_entries(
            &mut peer,
            &[
                dir(),
                stamped_file("big.bin", big_size as u64, 1_730_000_001, 99),
                json!("leave"),
            ],
        )
        .await;
        let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reqs.reuse, vec![0]);
        let swap = tmp.path().join("swap_big");
        fs::write(&swap, &concurrent).unwrap();
        fs::rename(&swap, &file_path).unwrap();
        match delta::read_signature_frame(&mut peer, &mut None).await {
            Err(TransferError::Rejected(msg)) => {
                assert!(msg.contains("version_mismatch"), "{msg}");
            }
            Ok(raw_sig) => {
                let mut slice = raw_sig.as_slice();
                let sig = delta::Signature::decode_from(&mut slice).unwrap();
                let (ops, digest) = delta::encode_slice(&base, sig);
                peer.write_u32(ops.len() as u32).await.unwrap();
                peer.write_u32(ops.len() as u32).await.unwrap();
                peer.write_all(&ops).await.unwrap();
                peer.write_u32(0).await.unwrap();
                peer.write_all(&digest).await.unwrap();
                let _ = frame::write_json(&mut peer, &stream::COMMIT).await;
                let reply: Value = frame::read_json(&mut peer).await.unwrap();
                assert!(
                    reply["failed"]["message"]
                        .as_str()
                        .is_some_and(|m| m.contains("version_mismatch")),
                    "{reply}"
                );
            }
            other => panic!("unexpected result: {other:?}"),
        }
    };
    let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), stale_sender);
    assert!(res.is_err());
    assert_eq!(fs::read(&file_path).unwrap(), concurrent);
    assert_eq!(fs::read_dir(&dst).unwrap().count(), 1);
}

#[tokio::test]
async fn transfer_reuse_sender_rejects_ineligible_signatures_and_propagates_failure_receipts() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    fs::create_dir(&src).unwrap();
    fs::write(src.join("item.bin"), pseudo_random(4096, 61)).unwrap();

    // Case 1: WholeHash(1024) for a 4096-byte source violates eligibility gate.
    // Case 2: huge basis whose raw signature >= source_size / 4 violates eligibility gate.
    // Case 3: Blocks WITH whole_digest on mismatched-size 8192-byte basis violates eligibility gate.
    // Case 4: receiver sends standard Receipt::Failure JSON instead of a signature frame.
    let tiny_sig = {
        let mut raw = Vec::new();
        let mut cursor = std::io::Cursor::new(vec![1u8; 1024]);
        delta::Signature::from_reader(
            &mut cursor,
            1024,
            true,
            &tokio_util::sync::CancellationToken::new(),
        )
        .unwrap()
        .encode_into(&mut raw);
        raw
    };
    let oversized_basis_sig = {
        let mut raw = vec![0x02u8]; // SIG_BLOCKS
        let basis_size = 1024 * 1024u64;
        let bs = delta::block_size(basis_size).unwrap();
        let count = basis_size.div_ceil(bs as u64) as usize;
        raw.extend_from_slice(&basis_size.to_be_bytes());
        raw.extend_from_slice(&(bs as u32).to_be_bytes());
        raw.extend_from_slice(&(count as u32).to_be_bytes());
        raw.resize(raw.len() + count * 12, 0);
        raw
    };
    let mismatched_size_with_digest_sig = {
        let mut raw = Vec::new();
        let mut cursor = std::io::Cursor::new(vec![2u8; 8192]);
        delta::Signature::from_reader(
            &mut cursor,
            8192,
            true,
            &tokio_util::sync::CancellationToken::new(),
        )
        .unwrap()
        .encode_into(&mut raw);
        raw
    };

    for (label, sig_bytes, expected_err) in [
        ("tiny_basis", Some(tiny_sig), "Ineligible delta signature"),
        (
            "oversized_basis",
            Some(oversized_basis_sig),
            "Ineligible delta signature",
        ),
        (
            "mismatched_size_with_whole_digest",
            Some(mismatched_size_with_digest_sig),
            "Ineligible delta signature",
        ),
        ("failure_receipt", None, "version_mismatch"),
    ] {
        let (mut peer, io) = duplex(64 * 1024);
        let mock_receiver = async {
            let _manifest = read_manifest(&mut peer).await.unwrap();
            frame::write_json(
                &mut peer,
                &Requests {
                    copy: vec![],
                    compare: vec![],
                    reuse: vec![0],
                },
            )
            .await
            .unwrap();
            if let Some(raw) = sig_bytes {
                delta::write_signature_frame(
                    &mut peer,
                    raw,
                    &mut delta::SignatureEncoder::default(),
                )
                .await
                .unwrap();
            } else {
                let failed = Error::PreconditionFailed(Conflict::VersionMismatch)
                    .details()
                    .1;
                frame::write_json(
                    &mut peer,
                    &stream::Receipt::Failure {
                        failed: failed.into(),
                    },
                )
                .await
                .unwrap();
            }
        };
        let (res, ()) = tokio::join!(send::run(io, src.clone()), mock_receiver);
        assert!(
            matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains(expected_err)),
            "{label}: expected {expected_err}, got {res:?}"
        );
    }
}

#[tokio::test]
async fn skipped_subdirectory_redirected_before_commit_is_rejected_on_sender_and_receiver() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::new(1_710_000_000, 123_456_789);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path().join("tree");
    let sub = root.join("sub");
    fs::create_dir_all(&sub).unwrap();
    for name in ["a", "b"] {
        let path = sub.join(name);
        fs::write(&path, b"same").unwrap();
        fs::File::open(&path).unwrap().set_modified(stamp).unwrap();
    }
    fs::File::open(&sub).unwrap().set_modified(stamp).unwrap();
    fs::File::open(&root).unwrap().set_modified(stamp).unwrap();

    // Case 1: Sender replaces `sub` with a symlink to the moved directory before
    // commit verification while dirfd handles for `sub` are retained.
    {
        let moved = tmp.path().join("moved_sender");
        let (mut peer, io) = duplex(64 * 1024);
        let mock_receiver = async {
            let entries = read_manifest(&mut peer).await.unwrap();
            assert!(!entries.is_empty());
            fs::rename(&sub, &moved).unwrap();
            std::os::unix::fs::symlink(&moved, &sub).unwrap();
            frame::write_json(&mut peer, &Requests::default())
                .await
                .unwrap();
            assert!(frame::read_json::<String>(&mut peer).await.is_err());
        };
        let (result, ()) = tokio::join!(send::run(io, root.clone()), mock_receiver);
        assert!(
            matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
            "sender expected version_mismatch, got {result:?}"
        );
        fs::remove_file(&sub).unwrap();
        fs::rename(&moved, &sub).unwrap();
    }

    // Case 2: Receiver replaces `sub` with a symlink to the moved directory after
    // replying with an all-skip Requests frame and before receiving COMMIT.
    {
        let moved = tmp.path().join("moved_receiver");
        let sub_meta = fs::metadata(&sub).unwrap();
        let sub_mtime = sub_meta
            .modified()
            .unwrap()
            .duration_since(UNIX_EPOCH)
            .unwrap();
        let root_meta = fs::metadata(&root).unwrap();
        let root_mtime = root_meta
            .modified()
            .unwrap()
            .duration_since(UNIX_EPOCH)
            .unwrap();
        let dest = Target::pin(root.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let mock_sender = async {
            let entries = vec![
                json!({"directory":["",[0, root_mtime.as_secs(), root_mtime.subsec_nanos(), 0o755]]}),
                json!({"directory":["sub",[0, sub_mtime.as_secs(), sub_mtime.subsec_nanos(), 0o755]]}),
                stamped_file("a", 4, 1_710_000_000, 123_456_789),
                stamped_file("b", 4, 1_710_000_000, 123_456_789),
                json!("leave"),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[],"compare":[],"reuse":[]}));
            fs::rename(&sub, &moved).unwrap();
            std::os::unix::fs::symlink(&moved, &sub).unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), mock_sender);
        assert!(
            matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("directory_changed")),
            "receiver expected directory_changed, got {result:?}"
        );
        fs::remove_file(&sub).unwrap();
        fs::rename(&moved, &sub).unwrap();
    }
}

#[tokio::test]
async fn multi_window_open_directory_moved_before_second_window_is_rejected() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::new(1_710_000_000, 77);
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let sub = src.join("many");
    fs::create_dir_all(&sub).unwrap();
    for i in 0..(MAX_WINDOW + 16) {
        let p = sub.join(format!("f{i:04}"));
        fs::write(&p, b"ok").unwrap();
        fs::File::open(&p).unwrap().set_modified(stamp).unwrap();
    }
    let moved = tmp.path().join("moved_many");

    // Sender keeps `sub` open across window 1 -> window 2; redirecting `sub`
    // before window 2 commits must reject even though `sub` entered in window 1.
    let (mut peer, io) = duplex(128 * 1024);
    let mock_receiver = async {
        let mut total = 0;
        while total < MAX_WINDOW {
            let batch = read_manifest(&mut peer).await.unwrap();
            total += batch.len();
        }
        frame::write_json(&mut peer, &Requests::default())
            .await
            .unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMIT
        );
        frame::write_json(&mut peer, &stream::COMMITTED)
            .await
            .unwrap();

        // Read window 2 (remaining files + leaves), redirect `sub` before replying.
        let rest = read_manifest(&mut peer).await.unwrap();
        assert!(!rest.is_empty());
        fs::rename(&sub, &moved).unwrap();
        std::os::unix::fs::symlink(&moved, &sub).unwrap();
        frame::write_json(&mut peer, &Requests::default())
            .await
            .unwrap();
        assert!(frame::read_json::<String>(&mut peer).await.is_err());
    };
    let (result, ()) = tokio::join!(send::run(io, src.clone()), mock_receiver);
    assert!(
        matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
        "expected version_mismatch across window 2, got {result:?}"
    );
}

#[tokio::test]
async fn dir_names_promotion_rejects_duplicates_before_and_after_inline_threshold() {
    for duplicate in ["f00", "f15"] {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().join("dst");
        let dest = Target::pin(root.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let send = async {
            let mut entries = vec![dir()];
            for i in 0..20 {
                entries.push(file(&format!("f{i:02}")));
            }
            entries.push(file(duplicate));
            entries.push(json!("leave"));
            send_entries(&mut peer, &entries).await;
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (result, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), send);
        assert!(
            matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("ambiguous_name")),
            "duplicate={duplicate}, got {result:?}"
        );
        assert!(!root.exists());
    }
}

#[tokio::test]
async fn escaped_names_split_frames_and_round_trip_with_reused_manifest_codecs() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::new(1_710_000_000, 456);
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    // Each control character expands to 6 JSON bytes (\u0001), forcing a 64 KiB
    // split well below MAX_ENTRIES while exercising both fast and escaped JSON paths.
    let prefix = "\x01".repeat(200);
    for i in 0..140 {
        let name = if i % 2 == 0 {
            format!("{prefix}\\\"q_{i:03}")
        } else {
            format!("plain_file_{i:03}.txt")
        };
        let path = src.join(&name);
        fs::write(&path, format!("body-{i}").as_bytes()).unwrap();
        fs::File::open(&path).unwrap().set_modified(stamp).unwrap();
    }

    for repeat in [false, true] {
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (sender, receiver) = duplex(64 * 1024);
        let (sent, received) = tokio::join!(
            send::run(sender, src.clone()),
            receive::run(receiver, dest, None, MAX_DIRECTORIES)
        );
        let sent = sent.unwrap();
        let received = received.unwrap();
        assert_eq!((sent.files, received.files), (140, 140));
        assert!(sent.manifest_windows >= 2, "expected 64 KiB window split");
        if repeat {
            assert_eq!((sent.skipped, received.skipped), (140, 140));
            assert_eq!((sent.payload_bytes, received.payload_bytes), (0, 0));
        }
    }
    assert_eq!(fs::read_dir(&dst).unwrap().count(), 140);
}

#[tokio::test]
async fn mixed_window_skipped_subdirs_and_large_nested_file_stay_within_low_fd_limit() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::new(1_710_000_000, 789);
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();

    // 90 unchanged subdirectories (well above PER_TRANSFER_DIRECTORIES)
    // plus one large un-packed file (> MAX_BYTES) in a 20-level new subtree
    // within the same manifest window.
    for i in 0..90 {
        let rel = format!("d{i:03}/keep.txt");
        for root in [&src, &dst] {
            let p = root.join(&rel);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(&p, format!("same-{i}").as_bytes()).unwrap();
            fs::File::open(&p).unwrap().set_modified(stamp).unwrap();
        }
    }
    let mut deep = src.join("z_large");
    for level in 0..20 {
        deep.push(format!("l{level:02}"));
    }
    fs::create_dir_all(&deep).unwrap();
    let large_body = vec![0x5a_u8; (MAX_BYTES as usize) + 32 * 1024];
    fs::write(deep.join("blob.bin"), &large_body).unwrap();

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        send::run(sender, src.clone()),
        receive::run(receiver, dest, None, PER_TRANSFER_DIRECTORIES)
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!((sent.files, received.files), (91, 91));
    assert_eq!((sent.skipped, received.skipped), (90, 90));
    assert_eq!(sent.manifest_windows, 1);
    let mut dst_deep = dst.join("z_large");
    for level in 0..20 {
        dst_deep.push(format!("l{level:02}"));
    }
    assert_eq!(fs::read(dst_deep.join("blob.bin")).unwrap(), large_body);

    // Repeat with a second large file in a single window and mutate a skipped
    // file after Requests (after release_handles dropped kept dir handles) to
    // verify full-path skipped-file verification still rejects tampering.
    let tamper_target = dst.join("d000/keep.txt");
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (mut peer, io) = duplex(64 * 1024);
    let drive_sender = async {
        let mut entries = vec![dir()];
        for i in 0..90 {
            entries.push(directory(&format!("d{i:03}"), 0o755));
            let body_len = format!("same-{i}").len() as u64;
            entries.push(stamped_file("keep.txt", body_len, 1_710_000_000, 789));
            entries.push(json!("leave"));
        }
        entries.push(directory("z_large2", 0o755));
        for level in 0..10 {
            entries.push(directory(&format!("m{level:02}"), 0o755));
        }
        entries.push(stamped_file(
            "blob2.bin",
            large_body.len() as u64,
            1_710_000_000,
            789,
        ));
        for _ in 0..12 {
            entries.push(json!("leave"));
        }
        for chunk in entries.chunks(MAX_ENTRIES) {
            send_entries(&mut peer, &chunk).await;
        }
        let reqs: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reqs["copy"].as_array().unwrap().len(), 1);
        // Send chunked large file payload, then tamper skipped file before COMMIT.
        let blob = tokio::fs::File::open(dst_deep.join("blob.bin"))
            .await
            .unwrap();
        stream::copy(blob, large_body.len() as u64, &mut peer)
            .await
            .unwrap();
        peer.flush().await.unwrap();
        fs::write(&tamper_target, b"tampered!").unwrap();
        frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["code"], "transfer_failed");
    };
    let (res, ()) = tokio::join!(
        receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
        drive_sender
    );
    assert!(
        matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
        "expected tampered skipped file to fail commit with version_mismatch, got {res:?}"
    );
}

#[tokio::test]
async fn full_frame_with_second_root_directory_rejects_without_waiting_for_next_frame() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path().join("dst");
    let dest = Target::pin(root.clone()).await.unwrap();
    let (mut peer, io) = duplex(64 * 1024);
    let drive_sender = async {
        // Send exactly MAX_ENTRIES where a second root directory opens after the
        // first root closes, then wait for the error reply without sending frame 2.
        let mut entries = Vec::with_capacity(MAX_ENTRIES);
        entries.push(dir());
        entries.push(json!("leave"));
        entries.push(dir());
        for i in 0..(MAX_ENTRIES - 3) {
            entries.push(file(&format!("f{i:03}")));
        }
        assert_eq!(entries.len(), MAX_ENTRIES);
        send_entries(&mut peer, &entries).await;
        let reply: Value = frame::read_json(&mut peer).await.unwrap();
        assert_eq!(reply["failed"]["code"], "transfer_failed");
    };
    let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), drive_sender);
    assert!(
        matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains("Unexpected second root")),
        "expected Unexpected second root, got {res:?}"
    );
    assert!(!root.exists());
}

#[tokio::test]
async fn multi_batch_packed_reuse_overwrite_round_trips_with_reused_codecs() {
    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();

    // Seven files fit in the first batch and three in the prefetched batch.
    // Exercise both compressible 0%-match and partial-match overwrites.
    const SIZE: usize = 1152 * 1024;
    let mut expected = Vec::new();
    for i in 0..10usize {
        let name = format!("f{i:02}.bin");
        let basis = vec![b'A'.wrapping_add(i as u8); SIZE];
        fs::write(dst.join(&name), &basis).unwrap();

        let mut updated = if i % 2 == 0 {
            // 0% block matches (all literal ops), compressible.
            let mut buf = Vec::with_capacity(SIZE);
            for j in 0..(SIZE / 16) {
                buf.extend_from_slice(&((i as u64) << 40 | j as u64).to_be_bytes());
                buf.extend_from_slice(b"okou!!!!");
            }
            buf
        } else {
            // Partial match: overwrite middle 128 KiB.
            let mut buf = basis;
            buf[256 * 1024..384 * 1024].fill(0x3C);
            buf
        };
        if i == 9 {
            // Also exercise an incompressible tail file in batch 2.
            updated = pseudo_random(SIZE, 99);
        }
        fs::write(src.join(&name), &updated).unwrap();
        // Ensure distinct mtime so receiver selects Plan::Reuse without compare.
        filetime_offset(&src.join(&name), 10);
        expected.push((name, updated));
    }

    for touch_only in [false, true] {
        if touch_only {
            for (name, _) in &expected {
                filetime_offset(&src.join(name), 10);
            }
        }
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (a, b) = duplex(64 * 1024);
        let (sent, received) = tokio::join!(
            send::run(a, src.clone()),
            receive::run(b, dest, None, MAX_DIRECTORIES),
        );
        let (sent, received) = (sent.unwrap(), received.unwrap());
        assert_eq!((sent.batches, received.batches), (2, 2));
        assert_eq!((sent.files, received.files), (10, 10));
        assert_eq!((sent.skipped, received.skipped), (0, 0));
        assert_eq!(sent.payload_bytes, received.payload_bytes);
        if touch_only {
            assert_eq!(sent.payload_bytes, 10);
        }
        for (name, content) in &expected {
            assert_eq!(&fs::read(dst.join(name)).unwrap(), content, "{name}");
            assert_eq!(
                fs::metadata(dst.join(name)).unwrap().modified().unwrap(),
                fs::metadata(src.join(name)).unwrap().modified().unwrap()
            );
        }
    }
}

fn filetime_offset(path: &std::path::Path, delta_secs: u64) {
    let meta = fs::metadata(path).unwrap();
    let modified = meta.modified().unwrap() + std::time::Duration::from_secs(delta_secs);
    fs::OpenOptions::new()
        .write(true)
        .open(path)
        .unwrap()
        .set_modified(modified)
        .unwrap();
}

#[tokio::test]
async fn transfer_reuse_metadata_fast_path_preserves_inodes_and_modes_across_sizes() {
    use std::os::unix::fs::{MetadataExt, PermissionsExt};
    use std::time::{Duration, UNIX_EPOCH};

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir_all(src.join("sub")).unwrap();

    let t1 = UNIX_EPOCH + Duration::new(1_720_000_000, 123_456);
    let t2 = UNIX_EPOCH + Duration::new(1_720_000_500, 654_321);

    let files: Vec<(&str, Vec<u8>)> = vec![
        ("empty.bin", Vec::new()),
        ("small.bin", pseudo_random(1500, 71)),
        ("sub/nested_small.bin", pseudo_random(4095, 72)),
        ("medium.bin", pseudo_random(64 * 1024, 73)),
        (
            "large.bin",
            pseudo_random(MAX_BYTES as usize + 16 * 1024, 74),
        ),
    ];

    for (rel, data) in &files {
        let path = src.join(rel);
        fs::write(&path, data).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        fs::File::open(&path).unwrap().set_modified(t1).unwrap();
    }

    // Initial full transfer.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (s0, r0) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    s0.unwrap();
    r0.unwrap();

    // Restrict destination modes to 0o600 and record original (dev, ino), then touch source mtimes.
    let mut initial_ids = Vec::new();
    for (rel, _) in &files {
        let dst_path = dst.join(rel);
        fs::set_permissions(&dst_path, fs::Permissions::from_mode(0o600)).unwrap();
        let meta = fs::symlink_metadata(&dst_path).unwrap();
        initial_ids.push((rel, meta.dev(), meta.ino()));
        fs::File::open(src.join(rel))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    // Metadata-only transfer must update mtimes in place without replacing inodes or modes.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.files, files.len() as u64);
    assert_eq!(sent.files, received.files);
    assert_eq!(sent.bytes, received.bytes);
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert_eq!(sent.control_bytes, received.control_bytes);
    assert!(
        sent.payload_bytes < 512,
        "expected tiny payload for unchanged touch_mtime across >8 MiB, got {} bytes",
        sent.payload_bytes
    );

    for ((rel, data), (_, dev, ino)) in files.iter().zip(&initial_ids) {
        let dst_path = dst.join(rel);
        let meta = fs::symlink_metadata(&dst_path).unwrap();
        assert_eq!(
            (meta.dev(), meta.ino()),
            (*dev, *ino),
            "{rel}: expected in-place mtime update preserving inode"
        );
        assert_eq!(
            meta.mode() & 0o777,
            0o600,
            "{rel}: expected destination mode preserved"
        );
        assert_eq!(
            meta.modified().unwrap(),
            t2,
            "{rel}: expected updated mtime"
        );
        assert_eq!(fs::read(&dst_path).unwrap(), *data, "{rel}: bytes mismatch");
    }

    // Subsequent sync sees matching stamps and skips every file cleanly.
    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent2, received2) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    let sent2 = sent2.unwrap();
    let received2 = received2.unwrap();
    assert_eq!((sent2.skipped, received2.skipped), (5, 5));
    assert_eq!((sent2.payload_bytes, received2.payload_bytes), (0, 0));
}

#[tokio::test]
async fn transfer_reuse_same_size_one_byte_edits_on_small_and_block_files() {
    use std::os::unix::fs::{MetadataExt, PermissionsExt};
    use std::time::{Duration, UNIX_EPOCH};

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();

    let t1 = UNIX_EPOCH + Duration::new(1_721_000_000, 111);
    let t2 = UNIX_EPOCH + Duration::new(1_721_000_100, 222);

    let small_orig = pseudo_random(1500, 81);
    let medium_orig = pseudo_random(64 * 1024, 82);
    for (name, bytes) in [
        ("empty.bin", &[][..]),
        ("small.bin", small_orig.as_slice()),
        ("medium.bin", medium_orig.as_slice()),
    ] {
        let p = src.join(name);
        fs::write(&p, bytes).unwrap();
        fs::File::open(&p).unwrap().set_modified(t1).unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (s0, r0) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    s0.unwrap();
    r0.unwrap();

    for name in ["empty.bin", "small.bin", "medium.bin"] {
        fs::set_permissions(dst.join(name), fs::Permissions::from_mode(0o600)).unwrap();
    }
    let empty_ino = fs::symlink_metadata(dst.join("empty.bin")).unwrap().ino();

    // Flip 1 byte on small (< 4 KiB) and medium (>= 4 KiB) keeping exact same size; touch empty.
    let mut small_edited = small_orig.clone();
    small_edited[700] ^= 0xff;
    let mut medium_edited = medium_orig.clone();
    medium_edited[32 * 1024] ^= 0xff;
    for (name, bytes) in [
        ("empty.bin", &[][..]),
        ("small.bin", small_edited.as_slice()),
        ("medium.bin", medium_edited.as_slice()),
    ] {
        let p = src.join(name);
        fs::write(&p, bytes).unwrap();
        fs::File::open(&p).unwrap().set_modified(t2).unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.payload_bytes, received.payload_bytes);
    assert!(
        sent.payload_bytes < 8 * 1024,
        "expected compact literal + delta payload, got {} bytes",
        sent.payload_bytes
    );

    assert_eq!(fs::read(dst.join("small.bin")).unwrap(), small_edited);
    assert_eq!(fs::read(dst.join("medium.bin")).unwrap(), medium_edited);
    assert_eq!(
        fs::symlink_metadata(dst.join("empty.bin")).unwrap().ino(),
        empty_ino,
        "unchanged 0 B sibling must stay in place"
    );
    for name in ["empty.bin", "small.bin", "medium.bin"] {
        let meta = fs::symlink_metadata(dst.join(name)).unwrap();
        assert_eq!(meta.mode() & 0o777, 0o600);
        assert_eq!(meta.modified().unwrap(), t2);
    }
}

#[tokio::test]
async fn transfer_reuse_unchanged_hardlinks_fall_back_to_staged_replacement() {
    use std::os::unix::fs::MetadataExt;
    use std::time::{Duration, UNIX_EPOCH};

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    let external = tmp.path().join("external");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&external).unwrap();

    let t1 = UNIX_EPOCH + Duration::new(1_722_000_000, 100);
    let t2 = UNIX_EPOCH + Duration::new(1_722_000_500, 200);

    let files: Vec<(&str, Vec<u8>)> = vec![
        ("empty.bin", Vec::new()),
        ("small.bin", pseudo_random(1200, 91)),
        ("medium.bin", pseudo_random(32 * 1024, 92)),
        (
            "large.bin",
            pseudo_random(MAX_BYTES as usize + 8 * 1024, 93),
        ),
    ];
    for (name, data) in &files {
        let p = src.join(name);
        fs::write(&p, data).unwrap();
        fs::File::open(&p).unwrap().set_modified(t1).unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (s0, r0) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    s0.unwrap();
    r0.unwrap();

    // Link every destination file externally (st_nlink == 2) and touch source mtimes.
    let mut external_inos = Vec::new();
    for (name, _) in &files {
        let dst_path = dst.join(name);
        let ext_path = external.join(name);
        fs::hard_link(&dst_path, &ext_path).unwrap();
        let meta = fs::symlink_metadata(&ext_path).unwrap();
        assert_eq!(meta.nlink(), 2);
        external_inos.push((name, meta.ino()));
        fs::File::open(src.join(name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::join!(
        Endpoint::Send(src.clone()).transfer(sender, None),
        Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
    );
    sent.unwrap();
    received.unwrap();

    for ((name, data), (_, ext_ino)) in files.iter().zip(&external_inos) {
        let dst_meta = fs::symlink_metadata(dst.join(name)).unwrap();
        let ext_meta = fs::symlink_metadata(external.join(name)).unwrap();
        assert_ne!(
            dst_meta.ino(),
            *ext_ino,
            "{name}: hardlinked destination must be replaced with a new inode"
        );
        assert_eq!(dst_meta.nlink(), 1);
        assert_eq!(dst_meta.modified().unwrap(), t2);
        assert_eq!(fs::read(dst.join(name)).unwrap(), *data);

        assert_eq!(ext_meta.ino(), *ext_ino);
        assert_eq!(ext_meta.nlink(), 1);
        assert_eq!(
            ext_meta.modified().unwrap(),
            t1,
            "{name}: external hardlink mtime must remain untouched"
        );
        assert_eq!(fs::read(external.join(name)).unwrap(), *data);
    }
}

#[tokio::test]
async fn transfer_reuse_in_place_touch_rejects_concurrent_mutations_forged_tags_and_readonly() {
    use std::os::unix::fs::PermissionsExt;
    use std::time::{Duration, UNIX_EPOCH};

    let t1 = UNIX_EPOCH + Duration::new(1_723_000_000, 111);
    let t2 = UNIX_EPOCH + Duration::new(1_723_000_999, 222);

    // Cases 1-4: Concurrent edit, delete, symlink swap, and hardlink creation between
    // signature/PACKED_UNCHANGED and COMMIT must reject with version_mismatch without
    // corrupting concurrent data or mutating symlink/hardlink targets.
    #[derive(Clone, Copy, Debug)]
    enum MutationCase {
        Edit,
        Delete,
        Symlink,
        Hardlink,
    }

    for case in [
        MutationCase::Edit,
        MutationCase::Delete,
        MutationCase::Symlink,
        MutationCase::Hardlink,
    ] {
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        fs::create_dir(&dst).unwrap();
        let file_path = dst.join("item.txt");
        let original = b"original small payload";
        fs::write(&file_path, original).unwrap();
        fs::File::open(&file_path)
            .unwrap()
            .set_modified(t1)
            .unwrap();

        let victim_path = tmp.path().join("victim.txt");
        fs::write(&victim_path, b"victim").unwrap();
        fs::File::open(&victim_path)
            .unwrap()
            .set_modified(t1)
            .unwrap();
        let extra_link = tmp.path().join("extra_link");

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let drive_sender = async {
            send_entries(
                &mut peer,
                &[
                    dir(),
                    stamped_file("item.txt", original.len() as u64, 1_723_000_999, 222),
                    json!("leave"),
                ],
            )
            .await;
            let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reqs.reuse, vec![0]);
            let _raw_sig = delta::read_signature_frame(&mut peer, &mut None)
                .await
                .unwrap();
            let raw = [delta::PACKED_UNCHANGED];
            peer.write_u32(raw.len() as u32).await.unwrap();
            peer.write_u32(raw.len() as u32).await.unwrap();
            peer.write_all(&raw).await.unwrap();

            // Mutate destination concurrently right before COMMIT.
            match case {
                MutationCase::Edit => {
                    fs::write(&file_path, b"concurrently modified!").unwrap();
                }
                MutationCase::Delete => {
                    fs::remove_file(&file_path).unwrap();
                }
                MutationCase::Symlink => {
                    fs::remove_file(&file_path).unwrap();
                    std::os::unix::fs::symlink(&victim_path, &file_path).unwrap();
                }
                MutationCase::Hardlink => {
                    fs::hard_link(&file_path, &extra_link).unwrap();
                }
            }

            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), drive_sender);
        assert!(
            matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
            "{case:?}: expected version_mismatch, got {res:?}"
        );
        match case {
            MutationCase::Edit => {
                assert_eq!(fs::read(&file_path).unwrap(), b"concurrently modified!");
            }
            MutationCase::Delete => assert!(!file_path.exists()),
            MutationCase::Symlink => {
                assert_eq!(fs::metadata(&victim_path).unwrap().modified().unwrap(), t1);
            }
            MutationCase::Hardlink => {
                assert_eq!(fs::metadata(&extra_link).unwrap().modified().unwrap(), t1);
            }
        }
    }

    // Case 5: Forged PACKED_UNCHANGED on mismatched sizes (Blocks without whole_digest),
    // forged PACKED_DELTA on WholeHash, and forged PACKED_LITERAL on Blocks are all rejected.
    for (label, basis_len, offered_len, forged_raw, expected_err) in [
        (
            "unchanged_on_size_mismatch",
            8192usize,
            16384u64,
            vec![delta::PACKED_UNCHANGED],
            "Unexpected unchanged tag",
        ),
        (
            "delta_on_whole_hash",
            128usize,
            128u64,
            vec![delta::PACKED_DELTA, 0, 0, 0, 0],
            "Unexpected packed delta",
        ),
        (
            "literal_on_blocks",
            8192usize,
            8192u64,
            vec![delta::PACKED_LITERAL],
            "Unexpected packed literal",
        ),
    ] {
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        fs::create_dir(&dst).unwrap();
        let file_path = dst.join("item.bin");
        fs::write(&file_path, pseudo_random(basis_len, 95)).unwrap();
        fs::File::open(&file_path)
            .unwrap()
            .set_modified(t1)
            .unwrap();

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let drive_sender = async {
            send_entries(
                &mut peer,
                &[
                    dir(),
                    stamped_file("item.bin", offered_len, 1_723_000_999, 222),
                    json!("leave"),
                ],
            )
            .await;
            let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reqs.reuse, vec![0]);
            let _raw_sig = delta::read_signature_frame(&mut peer, &mut None)
                .await
                .unwrap();
            peer.write_u32(forged_raw.len() as u32).await.unwrap();
            peer.write_u32(forged_raw.len() as u32).await.unwrap();
            peer.write_all(&forged_raw).await.unwrap();
            let _ = frame::write_json(&mut peer, &stream::COMMIT).await;
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), drive_sender);
        assert!(
            matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains(expected_err)),
            "{label}: expected {expected_err}, got {res:?}"
        );
        assert_eq!(fs::metadata(&file_path).unwrap().modified().unwrap(), t1);
    }

    // Case 6: Concurrent symlink swap on > 8 MiB TouchSingle rejects with version_mismatch.
    {
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        fs::create_dir(&dst).unwrap();
        let big_len = MAX_BYTES as usize + 8 * 1024;
        let big_data = pseudo_random(big_len, 96);
        let file_path = dst.join("big.bin");
        fs::write(&file_path, &big_data).unwrap();
        fs::File::open(&file_path)
            .unwrap()
            .set_modified(t1)
            .unwrap();
        let victim_path = tmp.path().join("big_victim.bin");
        fs::write(&victim_path, b"victim").unwrap();
        fs::File::open(&victim_path)
            .unwrap()
            .set_modified(t1)
            .unwrap();

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let drive_sender = async {
            send_entries(
                &mut peer,
                &[
                    dir(),
                    stamped_file("big.bin", big_len as u64, 1_723_000_999, 222),
                    json!("leave"),
                ],
            )
            .await;
            let reqs: Requests = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reqs.reuse, vec![0]);
            let raw_sig = delta::read_signature_frame(&mut peer, &mut None)
                .await
                .unwrap();
            let mut slice = raw_sig.as_slice();
            let sig = delta::Signature::decode_from(&mut slice).unwrap();
            let (ops, digest) = delta::encode_slice(&big_data, sig);
            peer.write_u32(ops.len() as u32).await.unwrap();
            peer.write_u32(ops.len() as u32).await.unwrap();
            peer.write_all(&ops).await.unwrap();
            peer.write_u32(0).await.unwrap();
            peer.write_all(&digest).await.unwrap();

            // Swap destination with a symlink right before COMMIT so TouchSingle catches it.
            fs::remove_file(&file_path).unwrap();
            std::os::unix::fs::symlink(&victim_path, &file_path).unwrap();

            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            let reply: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(reply["failed"]["code"], "transfer_failed");
        };
        let (res, ()) = tokio::join!(receive::run(io, dest, None, MAX_DIRECTORIES), drive_sender);
        assert!(
            matches!(&res, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
            "expected version_mismatch on TouchSingle symlink swap, got {res:?}"
        );
        assert_eq!(fs::metadata(&victim_path).unwrap().modified().unwrap(), t1);
    }

    // Case 7: Read-only 0o444 destination rejects touch_mtime with permission_denied.
    {
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("src");
        let dst = tmp.path().join("dst");
        fs::create_dir(&src).unwrap();
        fs::create_dir(&dst).unwrap();

        let body = b"read-only small file";
        fs::write(src.join("ro.txt"), body).unwrap();
        fs::File::open(src.join("ro.txt"))
            .unwrap()
            .set_modified(t2)
            .unwrap();
        fs::write(dst.join("ro.txt"), body).unwrap();
        fs::File::open(dst.join("ro.txt"))
            .unwrap()
            .set_modified(t1)
            .unwrap();
        fs::set_permissions(dst.join("ro.txt"), fs::Permissions::from_mode(0o444)).unwrap();

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (sender, receiver) = duplex(64 * 1024);
        let (sent, received) = tokio::join!(
            Endpoint::Send(src.clone()).transfer(sender, None),
            Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
        );
        assert!(sent.is_err());
        assert!(
            matches!(&received, Err(TransferError::Rejected(msg)) if msg.contains("permission_denied")),
            "expected permission_denied on 0o444 target, got {received:?}"
        );
        assert_eq!(
            fs::metadata(dst.join("ro.txt"))
                .unwrap()
                .modified()
                .unwrap(),
            t1
        );
    }
}

#[tokio::test]
async fn transient_verify_rejects_redirected_dirs_below_and_above_dirfd_threshold() {
    use std::time::{Duration, UNIX_EPOCH};

    let stamp = UNIX_EPOCH + Duration::new(1_710_000_000, 123_456_789);
    for file_count in [1usize, VERIFY_DIRFD_THRESHOLD + 2] {
        for replace_with_symlink in [true, false] {
            let tmp = tempfile::tempdir().unwrap();
            let root = tmp.path().join("tree");
            let sub = root.join("sub");
            fs::create_dir_all(&sub).unwrap();
            for i in 0..file_count {
                let p = sub.join(format!("f{i}"));
                fs::write(&p, b"body").unwrap();
                fs::File::open(&p).unwrap().set_modified(stamp).unwrap();
            }
            let moved = tmp.path().join("moved");

            // Sender: redirect `sub` before replying with all-skip Requests.
            {
                let (mut peer, io) = duplex(64 * 1024);
                let mock_receiver = async {
                    let entries = read_manifest(&mut peer).await.unwrap();
                    assert!(!entries.is_empty());
                    fs::rename(&sub, &moved).unwrap();
                    if replace_with_symlink {
                        std::os::unix::fs::symlink(&moved, &sub).unwrap();
                    } else {
                        fs::create_dir(&sub).unwrap();
                        for i in 0..file_count {
                            let p = sub.join(format!("f{i}"));
                            fs::write(&p, b"body").unwrap();
                            fs::File::open(&p).unwrap().set_modified(stamp).unwrap();
                        }
                    }
                    frame::write_json(&mut peer, &Requests::default())
                        .await
                        .unwrap();
                    assert!(frame::read_json::<String>(&mut peer).await.is_err());
                };
                let (result, ()) = tokio::join!(send::run(io, root.clone()), mock_receiver);
                assert!(
                    matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
                    "sender (files={file_count}, symlink={replace_with_symlink}) expected version_mismatch, got {result:?}"
                );
                if replace_with_symlink {
                    fs::remove_file(&sub).unwrap();
                } else {
                    fs::remove_dir_all(&sub).unwrap();
                }
                fs::rename(&moved, &sub).unwrap();
            }

            // Receiver: redirect `sub` after all-skip Requests and before COMMIT.
            {
                let sub_mtime = fs::metadata(&sub)
                    .unwrap()
                    .modified()
                    .unwrap()
                    .duration_since(UNIX_EPOCH)
                    .unwrap();
                let root_mtime = fs::metadata(&root)
                    .unwrap()
                    .modified()
                    .unwrap()
                    .duration_since(UNIX_EPOCH)
                    .unwrap();
                let dest = Target::pin(root.clone()).await.unwrap();
                let (mut peer, io) = duplex(64 * 1024);
                let mock_sender = async {
                    let mut entries = vec![
                        json!({"directory":["",[0, root_mtime.as_secs(), root_mtime.subsec_nanos(), 0o755]]}),
                        json!({"directory":["sub",[0, sub_mtime.as_secs(), sub_mtime.subsec_nanos(), 0o755]]}),
                    ];
                    for i in 0..file_count {
                        entries.push(stamped_file(
                            &format!("f{i}"),
                            4,
                            1_710_000_000,
                            123_456_789,
                        ));
                    }
                    entries.push(json!("leave"));
                    entries.push(json!("leave"));
                    send_entries(&mut peer, &entries).await;
                    let req: Value = frame::read_json(&mut peer).await.unwrap();
                    assert_eq!(req, json!({"copy":[],"compare":[],"reuse":[]}));
                    fs::rename(&sub, &moved).unwrap();
                    if replace_with_symlink {
                        std::os::unix::fs::symlink(&moved, &sub).unwrap();
                    } else {
                        fs::create_dir(&sub).unwrap();
                        for i in 0..file_count {
                            let p = sub.join(format!("f{i}"));
                            fs::write(&p, b"body").unwrap();
                            fs::File::open(&p).unwrap().set_modified(stamp).unwrap();
                        }
                    }
                    frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
                    let reply: Value = frame::read_json(&mut peer).await.unwrap();
                    assert_eq!(reply["failed"]["code"], "transfer_failed");
                };
                let (result, ()) = tokio::join!(
                    receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
                    mock_sender
                );
                assert!(
                    matches!(&result, Err(TransferError::Rejected(msg)) if msg.contains("directory_changed")),
                    "receiver (files={file_count}, symlink={replace_with_symlink}) expected directory_changed, got {result:?}"
                );
            }
        }
    }
}

#[tokio::test]
async fn transfer_reuse_pipelined_multi_batch_transitions_and_cache_overflow_over_small_duplex() {
    use std::time::{Duration, UNIX_EPOCH};

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir_all(&src).unwrap();
    fs::create_dir_all(&dst).unwrap();

    let t1 = UNIX_EPOCH + Duration::new(1_720_000_000, 111_000_000);
    let t2 = UNIX_EPOCH + Duration::new(1_720_000_200, 222_000_000);

    // Construct a single window with 4 batches spanning Reuse -> Reuse -> Copy -> Reuse
    // transitions over a 64 KiB duplex pipe, including:
    // - Batch 0 (7.75 MiB, Reuse): 31 x 256 KiB modified files (next file is 512 KiB -> splits)
    // - Batch 1 (~7.03 MiB, Reuse + basis_cache overflow): 14 x 512 KiB source files
    //   whose destination basis files are each 700 KiB (~9.8 MiB total basis > 8 MiB
    //   basis_cache cap) + 12 small (< 4 KiB) unchanged/edited files + 1 hardlinked unchanged
    // - Batch 2 (8.0 MiB, pure Copy): 8 x 1 MiB brand-new files (splits right after Batch 1)
    // - Batch 3 (4.5 MiB, Reuse): 18 x 256 KiB modified files
    let make_pattern = |seed: u8, len: usize| -> Vec<u8> {
        (0..len)
            .map(|i| seed.wrapping_add((i.wrapping_mul(31) ^ (i >> 5)) as u8))
            .collect()
    };

    // Batch 0: b0_00..30 (31 x 256 KiB = 7.75 MiB reuse)
    for i in 0..31usize {
        let name = format!("b0_{i:02}.bin");
        let basis = make_pattern(i as u8, 256 * 1024);
        let mut edited = basis.clone();
        edited[0] ^= 0xff;
        edited[128 * 1024] ^= 0x5a;
        fs::write(dst.join(&name), &basis).unwrap();
        fs::File::open(dst.join(&name))
            .unwrap()
            .set_modified(t1)
            .unwrap();
        fs::write(src.join(&name), &edited).unwrap();
        fs::File::open(src.join(&name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    // Batch 1: b1_00..13 (14 x 512 KiB source over 700 KiB basis -> 9.8 MiB total basis > 8 MiB cap)
    for i in 0..14usize {
        let name = format!("b1_{i:02}.bin");
        let basis = make_pattern(100 + i as u8, 700 * 1024);
        let mut edited = basis[..512 * 1024].to_vec();
        edited[4096] ^= 0xaa;
        fs::write(dst.join(&name), &basis).unwrap();
        fs::File::open(dst.join(&name))
            .unwrap()
            .set_modified(t1)
            .unwrap();
        fs::write(src.join(&name), &edited).unwrap();
        fs::File::open(src.join(&name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }
    // Plus a hardlinked unchanged file in Batch 1 (tests cached hardlink fallback).
    let hl_body = make_pattern(77, 16 * 1024);
    fs::write(dst.join("b1_hl.bin"), &hl_body).unwrap();
    fs::hard_link(dst.join("b1_hl.bin"), tmp.path().join("hl_ext.bin")).unwrap();
    fs::File::open(dst.join("b1_hl.bin"))
        .unwrap()
        .set_modified(t1)
        .unwrap();
    fs::write(src.join("b1_hl.bin"), &hl_body).unwrap();
    fs::File::open(src.join("b1_hl.bin"))
        .unwrap()
        .set_modified(t2)
        .unwrap();

    // Plus small (< 4 KiB) unchanged & modified files in Batch 1.
    for i in 0..12usize {
        let name = format!("b1_s{i:02}.txt");
        let basis = make_pattern(200 + i as u8, 1500);
        let mut next = basis.clone();
        if i % 2 == 0 {
            next[0] ^= 0x0f;
        }
        fs::write(dst.join(&name), &basis).unwrap();
        fs::File::open(dst.join(&name))
            .unwrap()
            .set_modified(t1)
            .unwrap();
        fs::write(src.join(&name), &next).unwrap();
        fs::File::open(src.join(&name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    // Batch 2: b2_00..07 (8 x 1 MiB = 8.0 MiB pure Copy — absent at dst)
    for i in 0..8usize {
        let name = format!("b2_{i:02}.bin");
        let body = make_pattern(40 + i as u8, 1024 * 1024);
        fs::write(src.join(&name), &body).unwrap();
        fs::File::open(src.join(&name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    // Batch 3: b3_00..17 (18 x 256 KiB Reuse after Copy!)
    for i in 0..18usize {
        let name = format!("b3_{i:02}.bin");
        let basis = make_pattern(150 + i as u8, 256 * 1024);
        let mut edited = basis.clone();
        edited[17] ^= 0x33;
        fs::write(dst.join(&name), &basis).unwrap();
        fs::File::open(dst.join(&name))
            .unwrap()
            .set_modified(t1)
            .unwrap();
        fs::write(src.join(&name), &edited).unwrap();
        fs::File::open(src.join(&name))
            .unwrap()
            .set_modified(t2)
            .unwrap();
    }

    let dest = Target::pin(dst.clone()).await.unwrap();
    let (sender, receiver) = duplex(64 * 1024);
    let (sent, received) = tokio::time::timeout(Duration::from_secs(20), async {
        tokio::join!(
            Endpoint::Send(src.clone()).transfer(sender, None),
            Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
        )
    })
    .await
    .expect("pipelined multi-batch reuse transfer must not deadlock on 64 KiB duplex");

    let (sent, received) = (sent.unwrap(), received.unwrap());
    assert_eq!(sent.manifest_windows, 1);
    assert_eq!(received.manifest_windows, 1);
    assert_eq!(sent.batches, 4);
    assert_eq!(sent.batches, received.batches);
    assert_eq!(sent.files, received.files);
    assert_eq!(sent.bytes, received.bytes);
    assert_eq!(sent.payload_bytes, received.payload_bytes);

    // Verify every transferred file matches source bytes & mtime, and external hardlink stayed isolated.
    for entry in fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        let name = entry.file_name();
        assert_eq!(
            fs::read(dst.join(&name)).unwrap(),
            fs::read(src.join(&name)).unwrap(),
            "byte mismatch on {name:?}"
        );
        assert_eq!(
            fs::metadata(dst.join(&name)).unwrap().modified().unwrap(),
            t2,
            "mtime mismatch on {name:?}"
        );
    }
    assert_eq!(
        fs::metadata(tmp.path().join("hl_ext.bin"))
            .unwrap()
            .modified()
            .unwrap(),
        t1
    );
}

#[tokio::test]
async fn transfer_reuse_disconnect_during_prefetch_preserves_the_previous_commit() {
    use tokio::io::AsyncReadExt;

    let first = vec![b'a'; 5 * 1024 * 1024];
    let encoded = zstd::bulk::compress(&first, 1).unwrap();
    let size = 4 * 1024 * 1024;
    for before_signature in [true, false] {
        let dst = tempfile::tempdir().unwrap();
        for name in ["second", "third"] {
            fs::File::create(dst.path().join(name))
                .unwrap()
                .set_len(size)
                .unwrap();
        }
        let dest = Target::pin(dst.path().to_path_buf()).await.unwrap();
        let (mut peer, io) = duplex(16);
        let sender = async {
            let entries = vec![
                dir(),
                stamped_file("first", first.len() as u64, 1710000000, 12),
                stamped_file("second", size, 1710000000, 12),
                stamped_file("third", size, 1710000000, 12),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let requests: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(requests, json!({"copy":[0],"compare":[],"reuse":[1,2]}));
            peer.write_u32(encoded.len() as u32).await.unwrap();
            peer.write_all(&encoded).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            if before_signature {
                // No next payload can arrive. Keep reading the earlier receipt.
                peer.shutdown().await.unwrap();
                let reply = delta::read_signature_frame_or_receipt(&mut peer, &mut None)
                    .await
                    .unwrap();
                assert!(
                    matches!(reply, delta::SignatureOrReceipt::Committed),
                    "sent a prefetched signature after the sender disconnected"
                );
            } else {
                // The receipt can precede the signature. Disconnect after
                // reading only the length of the blocked signature frame.
                let mut len = peer.read_u32().await.unwrap();
                let receipt = serde_json::to_vec(stream::COMMITTED).unwrap();
                if len as usize == receipt.len() {
                    let mut bytes = vec![0; receipt.len()];
                    peer.read_exact(&mut bytes).await.unwrap();
                    assert_eq!(bytes, receipt);
                    len = peer.read_u32().await.unwrap();
                }
                assert!(len > 16);
            }
            drop(peer);
        };
        let (result, ()) = tokio::join!(
            receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
            sender
        );
        assert!(result.is_err());
        assert_eq!(fs::read(dst.path().join("first")).unwrap(), first);
    }
}

#[tokio::test]
async fn packed_reuse_preserves_the_previous_outcome_in_both_reply_orders() {
    use std::time::Duration;
    use tokio::io::AsyncReadExt;

    #[derive(Clone, Copy, Debug)]
    enum Case {
        RejectBeforeSignature,
        MalformedReceipt,
        RejectCommit,
        RejectCommitAndChangeSource,
        RejectSignature,
        CommittedBeforeSignature,
        CommittedAndChangeSource,
    }

    // Force two batches in one window. Both files match the basis in either scan order.
    let body = vec![b'x'; 5 * 1024 * 1024];
    let mut raw = Vec::new();
    delta::Signature::from_slice(&body, true, &tokio_util::sync::CancellationToken::new())
        .unwrap()
        .encode_into(&mut raw);
    for case in [
        Case::RejectBeforeSignature,
        Case::MalformedReceipt,
        Case::RejectCommit,
        Case::RejectCommitAndChangeSource,
        Case::RejectSignature,
        Case::CommittedBeforeSignature,
        Case::CommittedAndChangeSource,
    ] {
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().to_owned();
        fs::write(src.join("f0.bin"), &body).unwrap();
        fs::write(src.join("f1.bin"), &body).unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let mock_receiver = async {
            let entries = read_manifest(&mut peer).await.unwrap();
            if matches!(
                case,
                Case::RejectCommitAndChangeSource | Case::CommittedAndChangeSource
            ) {
                let Some(Entry::File(next, _)) = entries.get(2) else {
                    panic!("expected the second file");
                };
                fs::write(src.join(next), b"changed after manifest").unwrap();
            }
            frame::write_json(
                &mut peer,
                &Requests {
                    copy: vec![0],
                    compare: vec![],
                    reuse: vec![1],
                },
            )
            .await
            .unwrap();
            let mut dec = block::Decoder::default();
            let _ = dec.read(&mut peer, body.len()).await.unwrap();
            assert_eq!(
                frame::read_json::<String>(&mut peer).await.unwrap(),
                stream::COMMIT
            );
            if matches!(
                case,
                Case::RejectSignature
                    | Case::CommittedBeforeSignature
                    | Case::CommittedAndChangeSource
            ) {
                frame::write_json(&mut peer, &stream::COMMITTED)
                    .await
                    .unwrap();
            }
            if matches!(
                case,
                Case::RejectCommit
                    | Case::RejectCommitAndChangeSource
                    | Case::CommittedBeforeSignature
            ) {
                delta::write_signature_frame(
                    &mut peer,
                    raw.clone(),
                    &mut delta::SignatureEncoder::default(),
                )
                .await
                .unwrap();
            }
            let err = match case {
                Case::MalformedReceipt => {
                    frame::write_json(&mut peer, &json!({"failed": {"code": "conflict"}}))
                        .await
                        .unwrap();
                    return;
                }
                Case::CommittedAndChangeSource => {
                    // Withhold the signature. A failed prefetch after the
                    // receipt should close the stream without waiting for it.
                    assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
                    return;
                }
                Case::CommittedBeforeSignature => {
                    assert_eq!(peer.read_u32().await.unwrap(), 1);
                    assert_eq!(peer.read_u32().await.unwrap(), 1);
                    assert_eq!(peer.read_u8().await.unwrap(), delta::PACKED_UNCHANGED);
                    assert_eq!(
                        frame::read_json::<String>(&mut peer).await.unwrap(),
                        stream::COMMIT
                    );
                    frame::write_json(&mut peer, &stream::COMMITTED)
                        .await
                        .unwrap();
                    return;
                }
                // Distinguish this rejection from the sender's own version mismatch.
                Case::RejectBeforeSignature | Case::RejectCommitAndChangeSource => {
                    Error::InsufficientSpace
                }
                Case::RejectCommit | Case::RejectSignature => {
                    Error::PreconditionFailed(Conflict::VersionMismatch)
                }
            };
            frame::write_json(
                &mut peer,
                &stream::Receipt::Failure {
                    failed: err.details().1.into(),
                },
            )
            .await
            .unwrap();
        };
        let (sent, ()) = tokio::time::timeout(Duration::from_secs(10), async {
            tokio::join!(send::run(io, src.clone()), mock_receiver)
        })
        .await
        .expect("sender must not deadlock waiting for a packed reuse receipt");
        let expected = match case {
            Case::CommittedBeforeSignature => {
                assert_eq!(sent.unwrap().batches, 2);
                continue;
            }
            Case::MalformedReceipt => {
                assert!(
                    matches!(sent, Err(TransferError::UnknownOutcome)),
                    "{sent:?}"
                );
                continue;
            }
            Case::RejectBeforeSignature | Case::RejectCommitAndChangeSource => "insufficient_space",
            Case::RejectCommit | Case::RejectSignature | Case::CommittedAndChangeSource => {
                "version_mismatch"
            }
        };
        assert!(
            matches!(&sent, Err(TransferError::Rejected(msg)) if msg.contains(expected)),
            "{case:?} expected {expected}, got {sent:?}"
        );
    }
}

#[tokio::test]
async fn packed_reuse_rejection_interrupts_a_blocked_payload() {
    use std::time::Duration;
    use tokio::io::AsyncReadExt;

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    fs::create_dir_all(&src).unwrap();
    // Two files in each batch, independent of directory order.
    const SIZE: usize = 3 * 1024 * 1024;
    for i in 0..4 {
        fs::write(src.join(format!("f{i}.bin")), pseudo_random(SIZE, i)).unwrap();
    }

    let (mut peer, io) = duplex(64 * 1024);
    let mock_receiver = async {
        let entries = read_manifest(&mut peer).await.unwrap();
        assert!(!entries.is_empty());
        frame::write_json(
            &mut peer,
            &Requests {
                copy: vec![0, 1],
                compare: vec![],
                reuse: vec![2, 3],
            },
        )
        .await
        .unwrap();
        // Drain batch 0 and its commit.
        let mut dec = block::Decoder::default();
        let _ = dec.read(&mut peer, 2 * SIZE).await.unwrap();
        assert_eq!(
            frame::read_json::<String>(&mut peer).await.unwrap(),
            stream::COMMIT
        );
        // Missing bases force literals for both files. Read only
        // the header so the payload cannot finish before the rejection.
        let mut raw_sig = Vec::new();
        delta::Signature::missing().encode_into(&mut raw_sig);
        delta::Signature::missing().encode_into(&mut raw_sig);
        let mut encoder = delta::SignatureEncoder::default();
        delta::write_signature_frame(&mut peer, raw_sig, &mut encoder)
            .await
            .unwrap();
        assert_eq!(peer.read_u32().await.unwrap() as usize, 2 * (SIZE + 1));
        assert!(peer.read_u32().await.unwrap() > 64 * 1024);
        let err = Error::PreconditionFailed(Conflict::VersionMismatch);
        frame::write_json(
            &mut peer,
            &stream::Receipt::Failure {
                failed: err.details().1.into(),
            },
        )
        .await
        .unwrap();
    };
    let (sent, ()) = tokio::time::timeout(Duration::from_secs(10), async {
        tokio::join!(send::run(io, src.clone()), mock_receiver)
    })
    .await
    .expect("sender blocked after the previous commit was rejected");
    assert!(
        matches!(&sent, Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")),
        "expected version_mismatch, got {sent:?}"
    );
}

#[tokio::test]
async fn transfer_reuse_pipelining_fault_injection_preserves_commit_and_avoids_deadlock() {
    use std::time::{Duration, UNIX_EPOCH};

    let t1 = UNIX_EPOCH + Duration::new(1_720_100_000, 111_000_000);
    let t2 = UNIX_EPOCH + Duration::new(1_720_100_200, 222_000_000);

    // A sender abort during preparation of batch 1 must leave batch 0 committed.
    {
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("src");
        let dst = tmp.path().join("dst");
        fs::create_dir_all(&src).unwrap();
        fs::create_dir_all(&dst).unwrap();

        let body0 = vec![b'm'; 5 * 1024 * 1024];
        let body1_old = vec![b'n'; 5 * 1024 * 1024];
        let mut body1_new = body1_old.clone();
        body1_new[0] ^= 1;
        fs::write(src.join("f0.bin"), &body0).unwrap();
        fs::write(src.join("f1.bin"), &body1_new).unwrap();
        fs::File::open(src.join("f0.bin"))
            .unwrap()
            .set_modified(t2)
            .unwrap();
        fs::File::open(src.join("f1.bin"))
            .unwrap()
            .set_modified(t2)
            .unwrap();
        fs::write(dst.join("f1.bin"), &body1_old).unwrap();
        fs::File::open(dst.join("f1.bin"))
            .unwrap()
            .set_modified(t1)
            .unwrap();

        // Simulate a sender that observes the receipt before detecting the source change.
        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let mock_sender = async {
            let entries = vec![
                json!({"directory":["",[0, 1_720_100_200, 0, 0o755]]}),
                stamped_file("f0.bin", body0.len() as u64, 1_720_100_200, 222_000_000),
                stamped_file("f1.bin", body1_new.len() as u64, 1_720_100_200, 222_000_000),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[0],"compare":[],"reuse":[1]}));
            // Send raw uncompressed packed block for batch 0 + COMMIT_0.
            peer.write_u32(body0.len() as u32).await.unwrap();
            peer.write_all(&body0).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();
            // Abort after both replies, regardless of which finished first.
            let mut dec = None;
            match delta::read_signature_frame_or_receipt(&mut peer, &mut dec)
                .await
                .unwrap()
            {
                delta::SignatureOrReceipt::Committed => {
                    delta::read_signature_frame(&mut peer, &mut dec)
                        .await
                        .unwrap();
                }
                delta::SignatureOrReceipt::Signature(_) => {
                    assert_eq!(
                        frame::read_json::<String>(&mut peer).await.unwrap(),
                        stream::COMMITTED
                    );
                }
                delta::SignatureOrReceipt::Failure(msg) => panic!("{msg}"),
            }
            drop(peer);
        };
        let (received, ()) = tokio::time::timeout(Duration::from_secs(10), async {
            tokio::join!(
                receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
                mock_sender
            )
        })
        .await
        .expect("sender abort must not leave the receiver waiting");
        assert!(
            received.is_err(),
            "receiver must fail when batch 1 payload is aborted"
        );
        // Batch 0 must have committed cleanly before the batch 1 EOF!
        assert_eq!(fs::read(dst.join("f0.bin")).unwrap(), body0);
        // Batch 1 destination must remain untouched.
        assert_eq!(fs::read(dst.join("f1.bin")).unwrap(), body1_old);
    }

    // If the next basis disappears, the receiver acknowledges batch 0 before reporting failure.
    {
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        fs::create_dir_all(&dst).unwrap();
        let body0 = vec![b'p'; 5 * 1024 * 1024];
        let body1 = vec![b'q'; 5 * 1024 * 1024];
        fs::write(dst.join("f1.bin"), &body1).unwrap();
        fs::File::open(dst.join("f1.bin"))
            .unwrap()
            .set_modified(t1)
            .unwrap();

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let mock_sender = async {
            let entries = vec![
                json!({"directory":["",[0, 1_720_100_200, 0, 0o755]]}),
                stamped_file("f0.bin", body0.len() as u64, 1_720_100_200, 222_000_000),
                stamped_file("f1.bin", body1.len() as u64, 1_720_100_200, 222_000_000),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[0],"compare":[],"reuse":[1]}));
            // Unlink f1.bin right before sending COMMIT_0 so receiver's pipelined sig_gen(1)
            // fails with NotFound while publish(0) succeeds!
            fs::remove_file(dst.join("f1.bin")).unwrap();
            peer.write_u32(body0.len() as u32).await.unwrap();
            peer.write_all(&body0).await.unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();

            let mut dec = None;
            let first = delta::read_signature_frame_or_receipt(&mut peer, &mut dec)
                .await
                .unwrap();
            assert!(
                matches!(first, delta::SignatureOrReceipt::Committed),
                "expected COMMITTED_0 when sig_gen(1) failed"
            );
            let second = delta::read_signature_frame(&mut peer, &mut dec).await;
            assert!(
                matches!(second, Err(TransferError::Rejected(_))),
                "expected follow-up Receipt::Failure after COMMITTED_0, got {second:?}"
            );
        };
        let (received, ()) = tokio::time::timeout(Duration::from_secs(10), async {
            tokio::join!(
                receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
                mock_sender
            )
        })
        .await
        .expect("missing basis must not leave the sender waiting");
        assert!(received.is_err());
        // Batch 0 committed cleanly despite batch 1 sig_gen failure!
        assert_eq!(fs::read(dst.join("f0.bin")).unwrap(), body0);
    }
}

#[tokio::test]
async fn transfer_reuse_prefetches_third_batch_and_isolates_later_basis_failure() {
    use std::time::{Duration, UNIX_EPOCH};

    let t1 = UNIX_EPOCH + Duration::new(1_720_200_000, 111_000_000);
    let t2 = UNIX_EPOCH + Duration::new(1_720_200_200, 222_000_000);
    const SIZE: usize = 5 * 1024 * 1024;
    let make_pattern = |seed: u8| -> Vec<u8> {
        (0..SIZE)
            .map(|i| seed.wrapping_add((i.wrapping_mul(31) ^ (i >> 7)) as u8))
            .collect()
    };

    // 1. Four consecutive packed reuse batches (Reuse -> Reuse -> Reuse -> Reuse) in one
    // window exercise PrefetchReuseSigs spawning, consumption, and slab recycling end-to-end.
    {
        let tmp = tempfile::tempdir().unwrap();
        let src = tmp.path().join("src");
        let dst = tmp.path().join("dst");
        fs::create_dir_all(&src).unwrap();
        fs::create_dir_all(&dst).unwrap();

        let mut expected = Vec::new();
        for i in 0..4u8 {
            let name = format!("f{i}.bin");
            let basis = make_pattern(10 + i);
            let mut edited = basis.clone();
            edited[0] ^= 0x5a;
            edited[SIZE / 2] ^= 0xa5;
            fs::write(dst.join(&name), &basis).unwrap();
            fs::File::open(dst.join(&name))
                .unwrap()
                .set_modified(t1)
                .unwrap();
            fs::write(src.join(&name), &edited).unwrap();
            fs::File::open(src.join(&name))
                .unwrap()
                .set_modified(t2)
                .unwrap();
            expected.push((name, edited));
        }

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (sender, receiver) = duplex(64 * 1024);
        let (sent, received) = tokio::time::timeout(Duration::from_secs(20), async {
            tokio::join!(
                Endpoint::Send(src.clone()).transfer(sender, None),
                Endpoint::Receive(Box::new(dest)).transfer(receiver, None),
            )
        })
        .await
        .expect("4-batch consecutive reuse prefetch must not deadlock");
        let (sent, received) = (sent.unwrap(), received.unwrap());
        assert_eq!(sent.manifest_windows, 1);
        assert_eq!(received.manifest_windows, 1);
        assert_eq!(sent.batches, 4);
        assert_eq!(received.batches, 4);
        assert!(
            sent.payload_bytes < 128 * 1024,
            "expected small delta wire bytes across 4 x 5 MiB reuse batches, got {}",
            sent.payload_bytes
        );
        for (name, bytes) in expected {
            assert_eq!(fs::read(dst.join(&name)).unwrap(), bytes);
            assert_eq!(
                fs::metadata(dst.join(&name)).unwrap().modified().unwrap(),
                t2
            );
        }
    }

    // 2. Three consecutive packed reuse batches where batch 2's basis disappears after prepare:
    // PrefetchReuseSigs fails for batch 2 while batches 0 and 1 still commit and acknowledge.
    {
        let tmp = tempfile::tempdir().unwrap();
        let dst = tmp.path().join("dst");
        fs::create_dir_all(&dst).unwrap();

        let bases: Vec<Vec<u8>> = (0..3u8).map(|i| make_pattern(50 + i)).collect();
        let edited: Vec<Vec<u8>> = bases
            .iter()
            .map(|b| {
                let mut next = b.clone();
                next[4096] ^= 0xff;
                next
            })
            .collect();
        for (i, basis) in bases.iter().enumerate() {
            let path = dst.join(format!("f{i}.bin"));
            fs::write(&path, basis).unwrap();
            fs::File::open(&path).unwrap().set_modified(t1).unwrap();
        }

        let send_delta_batch = |raw_sig: Vec<u8>, source: &[u8]| -> Vec<u8> {
            let sig = delta::Signature::decode_from(&mut raw_sig.as_slice()).unwrap();
            let mut raw = Vec::new();
            let mut scratch = delta::DeltaScratch::default();
            delta::encode_packed(source, sig, None, &mut scratch, &mut raw).unwrap();
            let mut wire = Vec::with_capacity(8 + raw.len());
            wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
            wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
            wire.extend_from_slice(&raw);
            wire
        };

        let dest = Target::pin(dst.clone()).await.unwrap();
        let (mut peer, io) = duplex(64 * 1024);
        let edited_clone = edited.clone();
        let dst_clone = dst.clone();
        let mock_sender = async move {
            let entries = vec![
                json!({"directory":["",[0, 1_720_200_200, 0, 0o755]]}),
                stamped_file("f0.bin", SIZE as u64, 1_720_200_200, 222_000_000),
                stamped_file("f1.bin", SIZE as u64, 1_720_200_200, 222_000_000),
                stamped_file("f2.bin", SIZE as u64, 1_720_200_200, 222_000_000),
                json!("leave"),
            ];
            send_entries(&mut peer, &entries).await;
            let req: Value = frame::read_json(&mut peer).await.unwrap();
            assert_eq!(req, json!({"copy":[],"compare":[],"reuse":[0,1,2]}));

            // Remove batch 2's basis before batch 0 commits so PrefetchReuseSigs for batch 2
            // fails during batch 0/1 pipelining while batches 0 and 1 must still succeed.
            fs::remove_file(dst_clone.join("f2.bin")).unwrap();

            let mut dec = None;
            // Batch 0: read sig(0), send delta(0) + COMMIT_0.
            let sig0 = delta::read_signature_frame(&mut peer, &mut dec)
                .await
                .unwrap();
            peer.write_all(&send_delta_batch(sig0, &edited_clone[0]))
                .await
                .unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();

            // Receive COMMITTED_0 and sig(1) in either order.
            let sig1 = match delta::read_signature_frame_or_receipt(&mut peer, &mut dec)
                .await
                .unwrap()
            {
                delta::SignatureOrReceipt::Committed => {
                    delta::read_signature_frame(&mut peer, &mut dec)
                        .await
                        .unwrap()
                }
                delta::SignatureOrReceipt::Signature(raw) => {
                    assert_eq!(
                        frame::read_json::<String>(&mut peer).await.unwrap(),
                        stream::COMMITTED
                    );
                    raw
                }
                delta::SignatureOrReceipt::Failure(msg) => panic!("unexpected failure: {msg}"),
            };

            // Batch 1: send delta(1) + COMMIT_1.
            peer.write_all(&send_delta_batch(sig1, &edited_clone[1]))
                .await
                .unwrap();
            frame::write_json(&mut peer, &stream::COMMIT).await.unwrap();

            // Receiver must acknowledge batch 1 before reporting batch 2's prefetched failure.
            let reply1 = delta::read_signature_frame_or_receipt(&mut peer, &mut dec)
                .await
                .unwrap();
            assert!(
                matches!(reply1, delta::SignatureOrReceipt::Committed),
                "expected COMMITTED_1 before batch 2 failure"
            );
            let reply2 = delta::read_signature_frame(&mut peer, &mut dec).await;
            assert!(
                matches!(reply2, Err(TransferError::Rejected(ref msg)) if msg.contains("not_found")),
                "expected not_found failure for batch 2 after COMMITTED_1, got {reply2:?}"
            );
        };

        let (received, ()) = tokio::time::timeout(Duration::from_secs(20), async {
            tokio::join!(
                receive::run(io, dest, None, PER_TRANSFER_DIRECTORIES),
                mock_sender
            )
        })
        .await
        .expect("prefetched batch 2 basis failure must not hang");
        assert!(received.is_err());
        assert_eq!(fs::read(dst.join("f0.bin")).unwrap(), edited[0]);
        assert_eq!(fs::read(dst.join("f1.bin")).unwrap(), edited[1]);
    }
}

#[test]
fn reuse_budget_and_fd_pool_dir_cursor_respect_platform_caps() {
    static TEST_POOL: FdPool = FdPool::new();

    let budget = ReuseBudget(12);
    #[cfg(target_os = "macos")]
    {
        assert_eq!(budget.publish_workers(100, 8), 2);
        assert_eq!(budget.io_workers(1000, 1000 * 4096), 2);
        assert_eq!(budget.io_workers(8, 8 * 1024 * 1024), 4);
    }
    #[cfg(target_os = "linux")]
    {
        assert_eq!(budget.publish_workers(100, 8), 8);
        assert_eq!(budget.io_workers(1000, 1000 * 4096), 4);
    }

    assert_eq!(TEST_POOL.snapshot(), (0, 0, 0));
    let (workers, use_dir, lease) = TEST_POOL.reuse_workers_with_dir(4);
    assert!(use_dir);
    assert_eq!(workers, 4);
    assert_eq!(TEST_POOL.snapshot(), (0, 7, 1));
    drop(lease);
    assert_eq!(TEST_POOL.snapshot(), (0, 0, 0));

    // Low-FD boundaries: avail == 0 disables dir_fd; avail == 1 or 2 grants 1 worker + dir_fd;
    // avail == 3 grants 2 workers + dir_fd (3 leased FDs total).
    let cap = transfer_fd_cap();
    let mut held: Vec<_> = (0..cap).map(|_| TEST_POOL.hold_fd()).collect();
    assert_eq!(TEST_POOL.reuse_workers_with_dir(4).0, 1);
    assert!(!TEST_POOL.reuse_workers_with_dir(4).1);

    held.pop(); // avail == 1
    let (w1, dir1, l1) = TEST_POOL.reuse_workers_with_dir(4);
    assert_eq!((w1, dir1), (1, true));
    assert_eq!(TEST_POOL.snapshot().1, 1);
    drop(l1);

    held.pop(); // avail == 2
    let (w2, dir2, l2) = TEST_POOL.reuse_workers_with_dir(4);
    assert_eq!((w2, dir2), (1, true));
    assert_eq!(TEST_POOL.snapshot().1, 1);
    drop(l2);

    held.pop(); // avail == 3
    let (w3, dir3, l3) = TEST_POOL.reuse_workers_with_dir(4);
    assert_eq!((w3, dir3), (2, true));
    assert_eq!(TEST_POOL.snapshot().1, 3);
    drop(l3);
    drop(held);
    assert_eq!(TEST_POOL.snapshot(), (0, 0, 0));
}

#[tokio::test]
async fn adaptive_whole_digest_end_to_end_across_modified_and_unchanged_batches() {
    use std::os::unix::fs::MetadataExt;

    let tmp = tempfile::tempdir().unwrap();
    let src = tmp.path().join("src");
    let dst = tmp.path().join("dst");
    fs::create_dir(&src).unwrap();
    fs::create_dir(&dst).unwrap();

    // 3 batches (~5 MiB per file so each file is its own packed batch <= 8 MiB):
    // f0: modified (batch 0 flips whole_digest_for_blocks -> false)
    // f1: unchanged content, newer mtime (batch 1 receives SIG_BLOCKS, preserves inode via IdentityTouch)
    // f2: unchanged content, newer mtime (batch 2 re-enabled whole_digest_for_blocks -> PACKED_UNCHANGED)
    let len = 5 * 1024 * 1024;
    let old_t = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);
    let new_t = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_500);
    let mut orig = Vec::new();
    for i in 0..3u8 {
        let data = pseudo_random(len, 10 + i);
        fs::write(dst.join(format!("f{i}.bin")), &data).unwrap();
        fs::File::open(dst.join(format!("f{i}.bin")))
            .unwrap()
            .set_modified(old_t)
            .unwrap();
        orig.push(data);
    }
    let mut f0_edited = orig[0].clone();
    f0_edited[4096] ^= 0x55;
    fs::write(src.join("f0.bin"), &f0_edited).unwrap();
    fs::write(src.join("f1.bin"), &orig[1]).unwrap();
    fs::write(src.join("f2.bin"), &orig[2]).unwrap();
    for i in 0..3u8 {
        fs::File::open(src.join(format!("f{i}.bin")))
            .unwrap()
            .set_modified(new_t)
            .unwrap();
    }
    let ino1_before = fs::metadata(dst.join("f1.bin")).unwrap().ino();
    let ino2_before = fs::metadata(dst.join("f2.bin")).unwrap().ino();

    let (a, b) = duplex(256 * 1024);
    let target = receive::Target::pin(dst.clone()).await.unwrap();
    let (sent, received) = tokio::join!(
        send::run(a, src.clone()),
        receive::run(b, target, None, PER_TRANSFER_DIRECTORIES)
    );
    let sent = sent.unwrap();
    let received = received.unwrap();
    assert_eq!(sent.files, 3);
    assert_eq!(received.files, 3);
    assert_eq!(fs::read(dst.join("f0.bin")).unwrap(), f0_edited);
    assert_eq!(fs::read(dst.join("f1.bin")).unwrap(), orig[1]);
    assert_eq!(fs::read(dst.join("f2.bin")).unwrap(), orig[2]);
    // Both f1 (IdentityTouch) and f2 (PACKED_UNCHANGED) preserved inodes and updated mtime.
    assert_eq!(fs::metadata(dst.join("f1.bin")).unwrap().ino(), ino1_before);
    assert_eq!(fs::metadata(dst.join("f2.bin")).unwrap().ino(), ino2_before);
    assert_eq!(
        fs::metadata(dst.join("f1.bin"))
            .unwrap()
            .modified()
            .unwrap(),
        new_t
    );
    assert_eq!(
        fs::metadata(dst.join("f2.bin"))
            .unwrap()
            .modified()
            .unwrap(),
        new_t
    );
}
