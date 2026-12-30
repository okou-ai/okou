mod tree;

use std::fs;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::Path;
use std::time::UNIX_EPOCH;

use okou_node::node::files::transfer::Outcome;

use super::*;

type TestResult = Result<(), Box<dyn std::error::Error>>;

async fn with_file_grant(
    relays: Vec<String>,
    check: impl AsyncFn(&IrohSession, &Path) -> TestResult,
) -> TestResult {
    ensure_crypto_provider();
    let temp = tempfile::tempdir()?;
    let home = temp.path().join("home");
    fs::create_dir(&home)?;
    let signer = TestSigner::new([15; 32], "file-transfer");
    let host = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(home.clone())),
        node_id: Some("file-host".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(host.endpoint_id_hex()));
    let relay_only = !relays.is_empty();
    let config = |accept_inbound| IrohEndpointConfig {
        relay_urls: relays.clone(),
        relay_auth_token: None,
        relay_only,
        bind_addr: (!relay_only).then_some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
        accept_inbound,
    };
    let server_ep = build_endpoint(&host, &config(true)).await?;
    let client_ep = build_endpoint(&IrohIdentity::ephemeral(), &config(false)).await?;
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());
    let direct = if relay_only {
        for endpoint in [&server_ep, &client_ep] {
            assert!(wait_relay_online(endpoint, Duration::from_secs(5)).await);
        }
        Vec::new()
    } else {
        endpoint_direct_addrs(&server_ep).await
    };
    let addr = build_endpoint_addr(host.endpoint_id(), &relays, &direct)?;
    let ticket = signer.sign_node_ticket("file-host", Some(&host.endpoint_id_hex()), &[SCOPE_FS]);
    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli").await?;
    assert_eq!(
        session.path_info().transport_path,
        if relay_only { "relay" } else { "direct" }
    );
    assert!(
        session
            .welcome()
            .fs_features
            .iter()
            .any(|f| f == "transfer")
    );
    let result = check(&session, &home).await;
    session.close();
    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
    result
}

async fn round_trip(session: &IrohSession, dir: &Path) -> TestResult {
    let source = dir.join("source");
    let remote = "~/copy + 漢字%";
    let uploaded = dir.join("copy + 漢字%");
    let download = dir.join("download");
    for size in [0, 17, 8 * 1024 * 1024] {
        let data: Vec<_> = (0..size).map(|i| (i % 251) as u8).collect();
        fs::write(&source, &data)?;
        let time = UNIX_EPOCH + Duration::new(1_728_000_000 + size, 123_456_789);
        fs::File::open(&source)?.set_modified(time)?;
        assert_eq!(
            session.upload_file(&source, remote).await?,
            Outcome::Transferred(size)
        );
        assert_eq!(fs::read(&uploaded)?, data);
        assert_eq!(uploaded.metadata()?.modified()?, time);
        assert_eq!(
            session.upload_file(&source, remote).await?,
            Outcome::Skipped
        );
        assert_eq!(
            session.download_file(remote, &download).await?,
            Outcome::Transferred(size)
        );
        assert_eq!(fs::read(&download)?, data);
        assert_eq!(download.metadata()?.modified()?, time);
        assert_eq!(
            session.download_file(remote, &download).await?,
            Outcome::Skipped
        );
    }
    assert!(session.upload_file(dir, "~/extra").await.is_err());
    assert!(session.upload_file(&source, "~").await.is_err());
    assert!(session.upload_file(&source, "~/../extra").await.is_err());
    assert!(session.download_file("~", &download).await.is_err());
    assert_eq!(fs::read(&download)?, fs::read(&source)?);
    assert_eq!(fs::read_dir(dir)?.count(), 3);
    whole_second_edits(session, dir).await?;
    read_only_repeats(session, dir).await?;
    transfer_permissions(session, dir).await
}

async fn read_only_repeats(session: &IrohSession, dir: &Path) -> TestResult {
    let source = dir.join("source");
    let uploaded = dir.join("immutable");
    let downloaded = dir.join("local");
    let time = UNIX_EPOCH + Duration::from_secs(1_728_000_000);
    fs::write(&source, b"original")?;
    fs::File::open(&source)?.set_modified(time)?;
    fs::set_permissions(&source, fs::Permissions::from_mode(0o444))?;
    session.upload_file(&source, "~/immutable").await?;
    session.download_file("~/source", &downloaded).await?;
    for target in [&uploaded, &downloaded] {
        assert!(target.metadata()?.permissions().readonly());
    }

    // The receiver's access rules determine whether a repeat can be copied.
    fs::set_permissions(&source, fs::Permissions::from_mode(0o644))?;
    for result in [
        session.upload_file(&source, "~/immutable").await,
        session.download_file("~/source", &downloaded).await,
    ] {
        assert_eq!(result?, Outcome::Skipped);
    }

    fs::write(&source, b"modified")?;
    fs::File::open(&source)?.set_modified(time)?;
    for result in [
        session.upload_file(&source, "~/immutable").await,
        session.download_file("~/source", &downloaded).await,
    ] {
        assert!(result.is_err_and(|err| err.to_string().contains("permission_denied")));
    }
    for target in [&uploaded, &downloaded] {
        assert_eq!(fs::read(target)?, b"original");
        assert!(target.metadata()?.permissions().readonly());
    }
    Ok(())
}

async fn whole_second_edits(session: &IrohSession, dir: &Path) -> TestResult {
    let source = dir.join("source");
    let remote = "~/copy + 漢字%";
    let uploaded = dir.join("copy + 漢字%");
    let download = dir.join("download");
    let time = UNIX_EPOCH + Duration::from_secs(1_728_000_000);
    for size in [4096, 4097, 256 * 1024 + 1] {
        let mut bytes = vec![1; size];
        let copied = Outcome::Transferred(size as u64);
        for path in [&source, &uploaded, &download] {
            fs::write(path, &bytes)?;
            fs::File::open(path)?.set_modified(time)?;
        }
        let repeat = if size == 4096 {
            Outcome::Transferred(4096)
        } else {
            Outcome::Skipped
        };
        let inodes = (uploaded.metadata()?.ino(), download.metadata()?.ino());
        assert_eq!(session.upload_file(&source, remote).await?, repeat);
        assert_eq!(session.download_file(remote, &download).await?, repeat);
        if repeat == Outcome::Skipped {
            assert_eq!(
                inodes,
                (uploaded.metadata()?.ino(), download.metadata()?.ino())
            );
        }

        // Keep size and mtime equal. The last byte can be in a second buffer.
        *bytes.last_mut().ok_or("Expected a nonempty test file")? = 2;
        fs::write(&source, &bytes)?;
        fs::File::open(&source)?.set_modified(time)?;
        assert_eq!(session.upload_file(&source, remote).await?, copied);
        assert_eq!(session.download_file(remote, &download).await?, copied);
        for path in [&uploaded, &download] {
            assert_eq!(fs::read(path)?, bytes);
            assert_eq!(path.metadata()?.modified()?, time);
        }
    }
    Ok(())
}

async fn transfer_permissions(session: &IrohSession, dir: &Path) -> TestResult {
    let source = dir.join("script");
    let uploaded = dir.join("uploaded");
    let downloaded = dir.join("downloaded");
    let remote = "~/uploaded";
    fs::write(&source, b"script")?;
    fs::set_permissions(&source, fs::Permissions::from_mode(0o1777))?;
    fs::File::open(&source)?
        .set_modified(UNIX_EPOCH + Duration::new(1_728_000_000, 123_456_789))?;
    // Account for the receiver's umask without changing it for parallel tests.
    let reference = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o777)
        .open(dir.join("reference"))?;
    let expected = reference.metadata()?.mode() & 0o777;
    session.upload_file(&source, remote).await?;
    session.download_file(remote, &downloaded).await?;
    for path in [&uploaded, &downloaded] {
        assert_eq!(path.metadata()?.mode() & 0o7777, expected);
    }

    // Mode differences alone neither trigger payloads nor change existing access.
    fs::set_permissions(&uploaded, fs::Permissions::from_mode(0o640))?;
    fs::set_permissions(&downloaded, fs::Permissions::from_mode(0o750))?;
    assert_eq!(
        session.upload_file(&source, remote).await?,
        Outcome::Skipped
    );
    assert_eq!(
        session.download_file(remote, &downloaded).await?,
        Outcome::Skipped
    );
    assert_eq!(uploaded.metadata()?.mode() & 0o777, 0o640);
    assert_eq!(downloaded.metadata()?.mode() & 0o777, 0o750);

    fs::write(&source, b"changed")?;
    assert_eq!(
        session.upload_file(&source, remote).await?,
        Outcome::Transferred(7)
    );
    assert_eq!(
        session.download_file(remote, &downloaded).await?,
        Outcome::Transferred(7)
    );
    assert_eq!(uploaded.metadata()?.mode() & 0o777, 0o640);
    assert_eq!(downloaded.metadata()?.mode() & 0o777, 0o750);
    Ok(())
}

#[tokio::test]
async fn direct_single_files() -> TestResult {
    with_file_grant(vec![], round_trip).await
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn whole_second_overwrite_does_not_require_read_access() -> TestResult {
    with_file_grant(vec![], async |session, home| {
        let source = home.join("source");
        let target = home.join("target");
        let time = UNIX_EPOCH + Duration::from_secs(1_728_000_000);
        for (path, byte) in [(&source, 1), (&target, 2)] {
            fs::write(path, vec![byte; 4097])?;
            fs::File::open(path)?.set_modified(time)?;
        }
        fs::set_permissions(&target, fs::Permissions::from_mode(0o200))?;
        assert_eq!(
            session.upload_file(&source, "~/target").await?,
            Outcome::Transferred(4097)
        );
        assert_eq!(target.metadata()?.mode() & 0o777, 0o200);
        fs::set_permissions(&target, fs::Permissions::from_mode(0o600))?;
        assert_eq!(fs::read(target)?, fs::read(source)?);
        Ok(())
    })
    .await
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn file_reads_distinguish_empty_files_from_procfs_data() -> TestResult {
    with_file_grant(vec![], async |session, home| {
        fs::write(home.join("empty"), b"")?;
        let empty = session
            .http_request(SCOPE_FS, "GET", "/v1/fs/read?path=~/empty", None, None)
            .await?;
        assert_eq!(empty, (200, Vec::new()));

        let (status, body) = session
            .http_request(
                SCOPE_FS,
                "GET",
                "/v1/fs/read?path=/proc/version",
                None,
                None,
            )
            .await?;
        assert_eq!(status, 501);
        let error: Value = serde_json::from_slice(&body)?;
        assert_eq!(error["error"]["code"], "unsupported");
        Ok(())
    })
    .await
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn nonempty_sources_reporting_zero_length_cannot_clear_files() -> TestResult {
    with_file_grant(vec![], async |session, home| {
        let source = "/proc/version";
        let upload = home.join("upload");
        let download = home.join("download");
        fs::write(&upload, b"original")?;
        fs::write(&download, b"original")?;
        let sent = session.upload_file(Path::new(source), "~/upload").await;
        let received = session.download_file(source, &download).await;
        for result in [sent, received] {
            assert!(result.unwrap_err().to_string().contains("unsupported"));
        }
        assert_eq!(fs::read(upload)?, b"original");
        assert_eq!(fs::read(download)?, b"original");
        Ok(())
    })
    .await
}

#[tokio::test]
async fn directory_addresses_cannot_become_file_destinations() -> TestResult {
    with_file_grant(vec![], async |session, home| {
        let source = home.join("source");
        let note = home.join("note");
        fs::write(&source, b"remote")?;
        fs::write(&note, b"local")?;
        assert!(
            session
                .download_file("~/source", &note.join("."))
                .await
                .is_err()
        );
        assert_eq!(fs::read(&note)?, b"local");
        assert!(
            session
                .download_file("~/source", &home.join("missing/"))
                .await
                .is_err()
        );
        assert!(!home.join("missing").try_exists()?);

        let moved = home.with_file_name("moved");
        fs::rename(home, &moved)?;
        assert!(
            session
                .upload_file(&moved.join("source"), "~")
                .await
                .is_err()
        );
        assert!(!home.try_exists()?);
        Ok(())
    })
    .await
}

#[tokio::test]
async fn an_old_client_receives_unframed_large_files() -> TestResult {
    use okou_node::node::frame::{read_json, write_json};

    with_file_grant(Vec::new(), async |session, home| {
        let data = vec![17; 8 * 1024 * 1024 + 1];
        fs::write(home.join("source"), &data)?;
        let body = json!({"direction":"download","path":"~/source","existing":null});
        let request = hyper::Request::post("/v1/fs/transfer")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-transfer/1")
            .body(http_body_util::Full::new(bytes::Bytes::from(
                body.to_string(),
            )))?;
        let response = session.request(SCOPE_FS, request).await?;
        assert_eq!(response.status(), 101);
        assert!(!response.headers().contains_key("okou-file-chunks"));
        let mut io = hyper_util::rt::TokioIo::new(hyper::upgrade::on(response).await?);
        let offer: Value = read_json(&mut io).await?;
        assert_eq!(offer["stamp"]["size"], data.len());
        let mut received = vec![0; data.len()];
        io.read_exact(&mut received).await?;
        assert_eq!(received, data);
        assert_eq!(read_json::<String>(&mut io).await?, "commit");
        write_json(&mut io, &"committed").await?;
        Ok(())
    })
    .await
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn relayed_single_files() -> TestResult {
    let relay =
        LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), Some(Vec::new())).await?;
    with_file_grant(vec![relay.url()], round_trip).await?;
    let bytes = relay
        .shutdown()
        .await
        .ok_or("missing relay counters")?
        .relayed_bytes;
    assert!(bytes > 16 * 1024 * 1024);
    Ok(())
}

#[cfg(feature = "dev-relay")]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "manual 2 GiB benchmark, requires space for one full destination"]
async fn large_single_files() -> TestResult {
    use std::os::unix::fs::FileExt;
    use std::time::Instant;

    const SIZE: u64 = 2 << 30;
    async fn measure(session: &IrohSession, dir: &Path) -> TestResult {
        let source = dir.join("sparse");
        let file = fs::File::create(&source)?;
        file.write_all_at(b"end", SIZE - 3)?;
        file.set_modified(UNIX_EPOCH + Duration::new(1_720_000_000, 123_456_789))?;
        for direction in ["upload", "download"] {
            let output = tempfile::tempdir_in(dir)?;
            let target = output.path().join("copy");
            for repeat in [false, true] {
                let before = session.connection().stats();
                let start = Instant::now();
                let result = match direction {
                    "upload" => {
                        session
                            .upload_file(&source, target.to_str().ok_or("non-UTF-8 target")?)
                            .await
                    }
                    _ => session.download_file("~/sparse", &target).await,
                }?;
                let elapsed = start.elapsed();
                let after = session.connection().stats();
                let bytes = (after.udp_tx.bytes - before.udp_tx.bytes)
                    + (after.udp_rx.bytes - before.udp_rx.bytes);
                eprintln!(
                    "{} {direction} {result:?} {elapsed:?}, {bytes} transport bytes",
                    session.path_info().transport_path
                );
                assert_eq!(
                    result,
                    if repeat {
                        Outcome::Skipped
                    } else {
                        Outcome::Transferred(SIZE)
                    }
                );
                assert_eq!(target.metadata()?.len(), SIZE);
                let mut tail = [0; 3];
                fs::File::open(&target)?.read_exact_at(&mut tail, SIZE - 3)?;
                assert_eq!(&tail, b"end");
            }
        }
        Ok(())
    }
    with_file_grant(vec![], measure).await?;
    let relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None).await?;
    with_file_grant(vec![relay.url()], measure).await?;
    relay.shutdown().await;
    Ok(())
}
