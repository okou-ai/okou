//! Exercise the real daemon client, HTTP upgrade and both delta codecs with
//! short, sequential reads on the provider side.
use super::*;
use okou_node::node::files::{
    local::FileVersion,
    transfer::{
        Direction::{self, Download, Upload},
        Stats, TransferError, via_daemon,
    },
};
use std::{
    fs,
    io::Read,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    time::{Duration, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    net::UnixListener,
};

struct Provider {
    docs: Documents,
    path: PathBuf,
    targets: Mutex<Vec<PathBuf>>,
    stream: Mutex<Option<fs::File>>,
    readable: bool,
    grant: u16,
    wait_for_listing: Option<Mutex<std::sync::mpsc::Receiver<()>>>,
    basis_opens: Mutex<usize>,
    stages: Mutex<usize>,
    commits: Mutex<Vec<Value>>,
}

impl Provider {
    fn new(path: PathBuf) -> Self {
        Self {
            docs: Documents::default(),
            path,
            targets: Mutex::default(),
            stream: Mutex::default(),
            readable: true,
            grant: 200,
            wait_for_listing: None,
            basis_opens: Mutex::default(),
            stages: Mutex::default(),
            commits: Mutex::default(),
        }
    }

    fn offer(&self) -> Value {
        let meta = self.path.metadata().unwrap();
        json!({"file":["",[meta.len(),meta.mtime(),0,420]]})
    }

    fn existing(&self, path: &Path) -> Value {
        let Ok(meta) = path.metadata() else {
            return Value::Null;
        };
        json!({
            "dev":meta.dev() as i64,"ino":meta.ino() as i64,"size":meta.len(),
            "mtime":meta.mtime(),"mtime_ns":meta.mtime_nsec(),
            "ctime":meta.ctime(),"ctime_ns":meta.ctime_nsec(),
            "readable":self.readable,"writable":!meta.permissions().readonly(),
            "singleLink":meta.nlink()==1
        })
    }
}

impl Operation for Provider {
    fn index(&self) -> &ProviderIndex {
        self.docs.index()
    }
    fn pages(&self) -> &DirectoryPages {
        self.docs.pages()
    }
    fn begin(&self, req: Value) -> io::Result<Opened> {
        let mut status = 200;
        let body = match req["op"].as_str().unwrap() {
            "transferDownload" | "transferUpload" => {
                assert_eq!(req["path"], "/f1/note");
                self.targets.lock().unwrap().clear();
                status = self.grant;
                None
            }
            "transferNext" => Some(
                self.docs
                    .batches
                    .lock()
                    .unwrap()
                    .pop_front()
                    .unwrap_or_else(|| json!({"entries":[self.offer()],"done":true})),
            ),
            "transferRead" => {
                let targets = self.targets.lock().unwrap();
                let path = targets
                    .get(req["index"].as_u64().unwrap() as usize)
                    .unwrap_or(&self.path);
                *self.stream.lock().unwrap() = Some(fs::File::open(path)?);
                None
            }
            "transferPrepare" => {
                if let Some(wait) = &self.wait_for_listing {
                    self.docs.received.notify_one();
                    let _ = wait.lock().unwrap().recv();
                }
                let mut targets = self.targets.lock().unwrap();
                let versions: Vec<_> = req["entries"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .filter(|e| e.get("file").is_some())
                    .map(|e| {
                        let name = e["file"][0].as_str().unwrap();
                        let path = if name.is_empty() {
                            self.path.clone()
                        } else {
                            self.path.join(name)
                        };
                        let version = self.existing(&path);
                        targets.push(path);
                        version
                    })
                    .collect();
                Some(json!({"versions":versions}))
            }
            "transferStage" => {
                *self.stages.lock().unwrap() += 1;
                None
            }
            "transferCommit" => {
                let targets = self.targets.lock().unwrap();
                for copy in req["copies"].as_array().unwrap() {
                    let token = targets[copy[0].as_u64().unwrap() as usize]
                        .metadata()
                        .ok()
                        .map(|m| FileVersion::from(&m).token());
                    assert_eq!(copy[2], json!(token));
                }
                self.commits.lock().unwrap().push(req);
                None
            }
            command => panic!("unexpected command: {command}"),
        };
        Ok(Opened {
            body,
            status,
            ..Default::default()
        })
    }
    fn select_range(&self, _: ByteRange) -> io::Result<i32> {
        panic!("sender must never seek")
    }
    fn read(&self) -> io::Result<Option<Vec<u8>>> {
        let mut buf = vec![0; 53 * 1024 + 1];
        let len = self
            .stream
            .lock()
            .unwrap()
            .as_mut()
            .unwrap()
            .read(&mut buf)?;
        buf.truncate(len);
        Ok((len != 0).then_some(buf))
    }
    fn write(&self, bytes: &[u8]) -> io::Result<i32> {
        self.docs.write(bytes)
    }
    fn open_basis(&self, index: usize) -> files::Result<Option<fs::File>> {
        assert!(self.readable);
        *self.basis_opens.lock().unwrap() += 1;
        let targets = self.targets.lock().unwrap();
        match fs::File::open(&targets[index]) {
            Ok(file) => Ok(Some(file)),
            Err(err) if err.kind() == io::ErrorKind::PermissionDenied => Ok(None),
            Err(err) => Err(err.into()),
        }
    }
}

async fn transfer(
    provider: Arc<Provider>,
    direction: Direction,
    local: &Path,
) -> Result<Stats, TransferError> {
    use okou_node::node::frame;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let tmp = tempfile::tempdir().unwrap();
    let socket = tmp.path().join("daemon.sock");
    let stream_socket = tmp.path().join("streams.sock");
    let listener = UnixListener::bind(&socket).unwrap();
    let stream_listener = UnixListener::bind(&stream_socket).unwrap();
    let stream_socket_str = stream_socket.to_string_lossy().into_owned();
    let daemon = async {
        let (mut daemon_io, _) = listener.accept().await.unwrap();
        BufReader::new(&mut daemon_io)
            .read_line(&mut String::new())
            .await
            .unwrap();
        let ready = json!({
            "ok": true,
            "protocol": "okou-transfer/1",
            "streamSocket": stream_socket_str,
            "openHeader": {"target": "svc:control", "operation": "fs"},
        });
        daemon_io
            .write_all(format!("{ready}\n").as_bytes())
            .await
            .unwrap();
        let (mut data_io, _) = stream_listener.accept().await.unwrap();
        data_io.write_all(&1u32.to_be_bytes()).await.unwrap();
        let mut reg = [0u8; 4];
        daemon_io.read_exact(&mut reg).await.unwrap();
        assert_eq!(u32::from_be_bytes(reg), 1);

        let (mut server_io, bridge_io) = tokio::io::duplex(256 * 1024);
        let (mut bridge_r, mut bridge_w) = tokio::io::split(bridge_io);
        let (mut sock_r, mut sock_w) = data_io.into_split();
        let to_server = tokio::spawn(async move {
            let mut buf = vec![0u8; 64 * 1024];
            while let Ok(len) = sock_r.read_u32().await {
                if len == 0 {
                    let _ = bridge_w.shutdown().await;
                    break;
                }
                let n = len as usize;
                if sock_r.read_exact(&mut buf[..n]).await.is_err() {
                    break;
                }
                if bridge_w.write_all(&buf[..n]).await.is_err() {
                    break;
                }
            }
        });
        let from_server = tokio::spawn(async move {
            let mut buf = vec![0u8; 64 * 1024];
            while let Ok(n) = bridge_r.read(&mut buf).await {
                if n == 0 {
                    let _ = sock_w.write_all(&0u32.to_be_bytes()).await;
                    let _ = sock_w.shutdown().await;
                    break;
                }
                if sock_w.write_all(&(n as u32).to_be_bytes()).await.is_err()
                    || sock_w.write_all(&buf[..n]).await.is_err()
                {
                    break;
                }
            }
        });

        let open: Value = frame::read_json(&mut server_io).await.unwrap();
        assert_eq!(open, json!({"target": "svc:control", "operation": "fs"}));
        frame::write_json(&mut server_io, &frame::Control::Opened)
            .await
            .unwrap();
        let res = http::serve_once(server_io, move |req, slot| {
            handle(req, slot, provider, u64::MAX)
        })
        .await;
        let _ = tokio::join!(to_server, from_server);
        res
    };
    let client = via_daemon(&socket, direction, local, "/f1/note", "Transfer");
    let (result, server) = tokio::join!(client, daemon);
    if result.is_ok() {
        server.unwrap();
    }
    result
}

fn content(len: usize) -> Vec<u8> {
    let mut state = 31u32;
    (0..len)
        .map(|_| {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            (state >> 24) as u8
        })
        .collect()
}

fn save(path: &Path, bytes: &[u8], time: u64) {
    fs::write(path, bytes).unwrap();
    fs::File::open(path)
        .unwrap()
        .set_modified(UNIX_EPOCH + Duration::from_secs(time))
        .unwrap();
}

#[tokio::test]
async fn new_downloads_preserve_short_reads_across_raw_and_compressed_chunks() {
    let tmp = tempfile::tempdir().unwrap();
    let phone = Arc::new(Provider::new(tmp.path().join("phone")));
    let mut mixed = content(1024 * 1024);
    mixed.resize(8 * 1024 * 1024 + 4095, 0);
    for (bytes, compressible) in [
        (content(4095), false),
        (content(64 * 1024), false),
        (vec![0; 64 * 1024], true),
        (mixed, true),
    ] {
        let local = tmp.path().join(format!("{}-{compressible}", bytes.len()));
        save(&phone.path, &bytes, 1725000000);
        let stats = transfer(phone.clone(), Download, &local).await.unwrap();
        assert!(fs::read(local).unwrap() == bytes);
        if compressible {
            assert!(stats.payload_bytes < bytes.len() as u64 / 2);
        } else {
            assert_eq!(stats.payload_bytes, bytes.len() as u64);
        }
    }
}

#[tokio::test]
async fn packed_and_streamed_edits_use_receiver_basis_in_both_directions() {
    let tmp = tempfile::tempdir().unwrap();
    for size in [512 * 1024, 8 * 1024 * 1024 + 4095] {
        let original = content(size);
        let mut edited = original.clone();
        edited[100..144].fill(0);
        edited.extend_from_slice(b"new tail");
        for direction in [Upload, Download] {
            let phone = Arc::new(Provider::new(tmp.path().join("phone")));
            let local = tmp.path().join("local");
            let (src, dst) = match direction {
                Upload => (&local, &phone.path),
                Download => (&phone.path, &local),
            };
            save(src, &edited, 1725000010);
            save(dst, &original, 1725000000);
            let stats = transfer(phone.clone(), direction, &local).await.unwrap();

            assert!(stats.payload_bytes + stats.control_bytes < edited.len() as u64 / 8);
            assert_eq!(stats.bytes, edited.len() as u64);
            match direction {
                Upload => {
                    assert_eq!(*phone.basis_opens.lock().unwrap(), 1);
                    assert_eq!(phone.commits.lock().unwrap().len(), 1);
                    assert!(phone.docs.written.lock().unwrap().as_slice() == edited);
                }
                Download => {
                    assert_eq!(*phone.basis_opens.lock().unwrap(), 0);
                    assert!(fs::read(dst).unwrap() == edited);
                }
            }
        }
    }
}

#[tokio::test]
async fn new_write_only_and_unchanged_files_do_not_scan_a_delta_basis() {
    let tmp = tempfile::tempdir().unwrap();
    let local = tmp.path().join("src");
    let bytes = content(65536);
    save(&local, &bytes, 1725000000);
    let path = tmp.path().join("phone");
    for kind in ["new", "write-only", "write-only-match", "unchanged"] {
        let mut phone = Provider::new(path.clone());
        if kind == "write-only" {
            save(&path, &content(65000), 1725000001);
            phone.readable = false;
        }
        if kind == "write-only-match" {
            save(&path, &vec![0; bytes.len()], 1725000000);
            phone.readable = false;
        }
        if kind == "unchanged" {
            save(&path, &bytes, 1725000000);
        }
        let phone = Arc::new(phone);
        let stats = transfer(phone.clone(), Upload, &local).await.unwrap();
        assert_eq!(*phone.basis_opens.lock().unwrap(), 0);
        assert_eq!(phone.commits.lock().unwrap().len(), 1);
        if kind == "unchanged" {
            assert_eq!(stats.comparison_batches, 1);
            assert_eq!((stats.skipped, stats.payload_bytes), (1, 0));
            assert_eq!(phone.commits.lock().unwrap()[0]["skips"], json!([0]));
        } else {
            assert_eq!(stats.comparison_batches, 0, "{kind}");
            assert_eq!(stats.payload_bytes, bytes.len() as u64);
            assert!(phone.docs.written.lock().unwrap().as_slice() == bytes);
        }
    }
}

#[tokio::test]
async fn read_only_target_can_match_but_cannot_be_replaced_after_comparison() {
    use std::os::unix::fs::PermissionsExt;
    let tmp = tempfile::tempdir().unwrap();
    let phone = Arc::new(Provider::new(tmp.path().join("phone")));
    let local = tmp.path().join("src");
    save(&phone.path, b"old", 1725000000);
    fs::set_permissions(&phone.path, fs::Permissions::from_mode(0o444)).unwrap();
    save(&local, b"old", 1725000000);
    let stats = transfer(phone.clone(), Upload, &local).await.unwrap();
    assert_eq!((stats.skipped, stats.payload_bytes), (1, 0));
    save(&local, b"new", 1725000000);
    let result = transfer(phone.clone(), Upload, &local).await;
    assert!(
        matches!(result, Err(TransferError::Rejected(msg)) if msg.contains("permission_denied"))
    );
    assert_eq!(phone.commits.lock().unwrap().len(), 1);
    assert!(phone.docs.written.lock().unwrap().is_empty());
}

#[tokio::test]
async fn two_replacements_of_the_same_inode_fail_before_any_payload() {
    use okou_node::node::frame;
    let tmp = tempfile::tempdir().unwrap();
    let phone = Arc::new(Provider::new(tmp.path().join("phone")));
    fs::create_dir(&phone.path).unwrap();
    save(&phone.path.join("a"), b"old", 1725000000);
    fs::hard_link(phone.path.join("a"), phone.path.join("b")).unwrap();
    let (mut client, server) = tokio::io::duplex(4096);
    let owner = phone.clone();
    let serve = http::serve_once(server, move |req, slot| handle(req, slot, owner, u64::MAX));
    let peer = async {
        start_upload(&mut client, br#"[{"directory":["",[0,0,0,493]]},{"file":["a",[5,0,0,420]]},{"file":["b",[6,0,0,420]]},"leave"]"#).await;
        let reply: Value = frame::read_json(&mut client).await.unwrap();
        client.shutdown().await.unwrap();
        reply
    };
    let (result, reply) = tokio::join!(serve, peer);
    assert!(result.is_err());
    assert!(
        reply["failed"]["message"]
            .as_str()
            .unwrap()
            .contains("invalid_replacement")
    );
    assert!(phone.docs.written.lock().unwrap().is_empty());
    assert!(phone.commits.lock().unwrap().is_empty());
}

#[tokio::test]
async fn sequential_windows_preserve_empty_directories_and_reject_bad_sizes() {
    let tmp = tempfile::tempdir().unwrap();
    let local = tmp.path().join("out");
    let phone = Arc::new(Provider::new(tmp.path().join("phone")));
    save(&phone.path, b"contents", 1725000000);
    phone.docs.batches.lock().unwrap().extend([
        json!({"entries":[{"directory":["",[0,1725000000,0,493]]},{"directory":["empty",[0,1725000000,0,493]]},"leave"],"done":false}),
        json!({"entries":[{"file":[".hidden",[8,1725000000,0,420]]},"leave"],"done":true}),
    ]);
    let stats = transfer(phone.clone(), Download, &local).await.unwrap();
    assert_eq!(stats.manifest_windows, 2);
    assert!(local.join("empty").is_dir());
    assert_eq!(fs::read(local.join(".hidden")).unwrap(), b"contents");
    for length in [7, 9] {
        phone
            .docs
            .batches
            .lock()
            .unwrap()
            .push_back(json!({"entries":[{"file":["",[length,1725000000,0,420]]}],"done":true}));
        let file = tmp.path().join("incomplete");
        assert!(transfer(phone.clone(), Download, &file).await.is_err());
        assert!(!file.exists());
    }
}

#[tokio::test]
async fn denied_upload_and_unsupported_links_never_publish() {
    let tmp = tempfile::tempdir().unwrap();
    let local = tmp.path().join("source");
    fs::write(&local, "old").unwrap();
    let mut phone = Provider::new(tmp.path().join("missing"));
    phone.grant = 403;
    let denied = Arc::new(phone);
    assert!(transfer(denied.clone(), Upload, &local).await.is_err());
    assert!(denied.commits.lock().unwrap().is_empty());
    let phone = Arc::new(Provider::new(tmp.path().join("missing")));
    let link = tmp.path().join("link");
    std::os::unix::fs::symlink("source", &link).unwrap();
    assert!(transfer(phone.clone(), Upload, &link).await.is_err());
    assert!(phone.commits.lock().unwrap().is_empty());
}

const SINGLE_FILE: &[u8] = br#"[{"file":["",[3,0,0,420]]}]"#;

async fn start_upload(client: &mut tokio::io::DuplexStream, entries: &[u8]) {
    use okou_node::node::files::transfer::wire;
    let body = r#"{"direction":"upload","path":"/f1/note"}"#;
    let req = format!(
        "POST /v1/fs/transfer HTTP/1.1\r\nHost: node\r\nConnection: Upgrade\r\nUpgrade: okou-transfer/1\r\nContent-Length: {}\r\n\r\n{body}",
        body.len()
    );
    client.write_all(req.as_bytes()).await.unwrap();
    let mut reader = BufReader::new(&mut *client);
    let mut line = String::new();
    reader.read_line(&mut line).await.unwrap();
    assert!(line.starts_with("HTTP/1.1 101"));
    loop {
        line.clear();
        assert_ne!(reader.read_line(&mut line).await.unwrap(), 0);
        if line == "\r\n" {
            break;
        }
    }
    wire::write_manifest(client, entries).await.unwrap();
}

#[tokio::test]
async fn disconnect_cancels_an_upload_waiting_for_a_provider_listing() {
    let tmp = tempfile::tempdir().unwrap();
    let mut phone = Provider::new(tmp.path().join("missing"));
    let (finish, wait) = std::sync::mpsc::channel();
    phone.wait_for_listing = Some(Mutex::new(wait));
    let phone = Arc::new(phone);
    let (mut client, server) = tokio::io::duplex(4096);
    let owner = phone.clone();
    let serve = http::serve_once(server, move |req, slot| handle(req, slot, owner, u64::MAX));
    let peer = async {
        start_upload(&mut client, SINGLE_FILE).await;
        phone.docs.received.notified().await;
        client.shutdown().await.unwrap();
    };
    let (result, ()) =
        tokio::time::timeout(Duration::from_secs(5), async { tokio::join!(serve, peer) })
            .await
            .expect("server must finish before the storage call returns");
    drop(finish);
    assert!(result.is_err());
    assert!(phone.commits.lock().unwrap().is_empty());
}

#[tokio::test]
async fn disconnect_before_commit_leaves_the_batch_unpublished() {
    use okou_node::node::{files::transfer::wire, frame};
    let tmp = tempfile::tempdir().unwrap();
    let phone = Arc::new(Provider::new(tmp.path().join("missing")));
    let (mut client, server) = tokio::io::duplex(4096);
    let owner = phone.clone();
    let serve = http::serve_once(server, move |req, slot| handle(req, slot, owner, u64::MAX));
    let peer = async move {
        start_upload(&mut client, SINGLE_FILE).await;
        let request: wire::Requests = frame::read_json(&mut client).await.unwrap();
        assert_eq!(request.copy, vec![0]);
        client.write_all(b"new").await.unwrap();
        client.shutdown().await.unwrap();
    };
    let (result, ()) = tokio::join!(serve, peer);
    assert!(result.is_err());
    assert!(phone.commits.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_packed_batch_separates_skips_timestamps_and_file_data() {
    let tmp = tempfile::tempdir().unwrap();
    let phone = Arc::new(Provider::new(tmp.path().join("phone")));
    let local = tmp.path().join("src");
    fs::create_dir(&phone.path).unwrap();
    fs::create_dir(&local).unwrap();
    for name in ["skip", "touch"] {
        save(&phone.path.join(name), b"same", 1725000000);
    }
    save(&local.join("skip"), b"same", 1725000000);
    save(&local.join("touch"), b"same", 1725000123);
    save(&local.join("copy"), b"new", 1725000123);

    transfer(phone.clone(), Upload, &local).await.unwrap();
    let targets = phone.targets.lock().unwrap();
    let index = |name: &str| {
        targets
            .iter()
            .position(|path| path.ends_with(name))
            .unwrap()
    };
    let commits = phone.commits.lock().unwrap();
    assert_eq!(commits.len(), 1);
    assert_eq!(commits[0]["skips"], json!([index("skip")]));
    assert_eq!(commits[0]["touches"], json!([index("touch")]));
    assert_eq!(commits[0]["copies"], json!([[index("copy"), 3, null]]));
    assert_eq!(phone.docs.written.lock().unwrap().as_slice(), b"new");
}

#[tokio::test]
async fn timestamp_only_changes_do_not_stage_or_rewrite_identical_files() {
    let tmp = tempfile::tempdir().unwrap();
    let local = tmp.path().join("src");
    for len in [2048, 524288, 8 * 1024 * 1024 + 19] {
        let phone = Arc::new(Provider::new(tmp.path().join("phone")));
        let bytes = content(len);
        save(&local, &bytes, 1725000123);
        save(&phone.path, &bytes, 1725000000);
        transfer(phone.clone(), Upload, &local).await.unwrap();
        let commits = phone.commits.lock().unwrap();
        assert_eq!(commits[0]["touches"], json!([0]));
        assert_eq!(commits[0]["copies"], json!([]));
        assert_eq!(*phone.stages.lock().unwrap(), 0);
        assert!(phone.docs.written.lock().unwrap().is_empty());
    }
}
