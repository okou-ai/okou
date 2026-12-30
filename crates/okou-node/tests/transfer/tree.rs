use super::*;
use okou_node::node::files::transfer::tree::Direction::{Download, Upload};
use std::os::unix::fs::symlink;

async fn round_trip_tree(session: &IrohSession, home: &Path) -> TestResult {
    let source = home.join("source");
    let dest = home.join("dest");
    let again = home.join("again");
    fs::create_dir_all(source.join(".hidden/empty"))?;
    fs::create_dir(&dest)?;
    fs::write(dest.join("unrelated"), "keep")?;
    let outside = home.join("outside");
    fs::create_dir(&outside)?;
    fs::write(outside.join("private"), "untouched")?;
    symlink("../outside", source.join("link"))?;
    let time = UNIX_EPOCH + Duration::from_secs(1_725_000_000);
    for n in 0..130 {
        let path = source.join(format!(".hidden/文 {n}"));
        fs::write(&path, b"old!")?;
        if n == 1 {
            fs::set_permissions(&path, fs::Permissions::from_mode(0o755))?;
        }
        fs::File::open(&path)?.set_modified(if n % 2 == 0 {
            time
        } else {
            time + Duration::from_nanos(123_456)
        })?;
    }
    for dir in [&source, &source.join(".hidden")] {
        fs::File::open(dir)?.set_modified(time)?;
    }
    let up = session.transfer_tree(Upload, &source, "~/dest").await?;
    assert_eq!(
        (up.files, up.skipped, up.bytes, up.batches),
        (130, 0, 520, 1)
    );
    assert_eq!(up.comparison_batches, 0);
    assert_eq!(fs::read(dest.join("unrelated"))?, b"keep");
    let repeat = session.transfer_tree(Upload, &source, "~/dest").await?;
    assert_eq!((repeat.files, repeat.skipped, repeat.bytes), (130, 130, 0));
    assert_eq!(repeat.batches, 1);
    assert_eq!(repeat.comparison_batches, 1);
    assert_eq!(repeat.manifest_frames, 1);
    assert_eq!(repeat.manifest_windows, 1);
    assert!(repeat.control_bytes > up.control_bytes);

    let down = session.transfer_tree(Download, &again, "~/dest").await?;
    assert_eq!(
        (down.files, down.skipped, down.bytes, down.batches),
        (131, 0, 524, 1)
    );
    for dir in [&dest, &again] {
        assert_eq!(dir.metadata()?.modified()?, time);
        assert!(dir.join(".hidden/empty").is_dir());
        assert_eq!(dir.join(".hidden").metadata()?.modified()?, time);
        assert_ne!(dir.join(".hidden/文 1").metadata()?.mode() & 0o100, 0);
        assert_eq!(fs::read_link(dir.join("link"))?, Path::new("../outside"));
    }
    let changed = dest.join(".hidden/文 0");
    fs::write(&changed, b"edit")?;
    fs::File::open(&changed)?.set_modified(time)?;
    let delta = session.transfer_tree(Download, &again, "~/dest").await?;
    assert_eq!((delta.files, delta.skipped, delta.bytes), (131, 130, 4));
    assert_eq!(delta.comparison_batches, 1);
    assert!(delta.control_bytes > down.control_bytes);
    assert_eq!(fs::read(again.join(".hidden/文 0"))?, b"edit");
    let one = session
        .transfer_tree(Download, &home.join("one"), "~/dest/.hidden/文 0")
        .await?;
    assert_eq!((one.files, one.bytes), (1, 4));
    assert_eq!(fs::read(home.join("one"))?, b"edit");
    Ok(())
}

#[tokio::test]
async fn helper_rejects_an_old_daemon_before_sending_paths_or_contents() -> TestResult {
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
    let dir = tempfile::tempdir()?;
    let file = dir.path().join("local");
    fs::write(&file, b"private")?;
    let socket = dir.path().join("daemon.sock");
    let listener = tokio::net::UnixListener::bind(&socket)?;
    let child = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args(["__fs", "--"])
        .arg(socket)
        .arg("upload")
        .arg(file)
        .args(["~/remote", "Copy files"])
        .kill_on_drop(true)
        .stderr(std::process::Stdio::piped())
        .spawn()?;
    let (stream, _) = tokio::time::timeout(Duration::from_secs(10), listener.accept()).await??;
    let mut daemon = BufReader::new(stream);
    let mut line = String::new();
    daemon.read_line(&mut line).await?;
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&line)?,
        serde_json::json!({"type":"tree","protocol":"okou-tree/1"})
    );
    daemon.get_mut().write_all(b"{\"ok\":true}\n").await?;
    let output = tokio::time::timeout(Duration::from_secs(10), child.wait_with_output()).await??;
    assert!(!output.status.success());
    assert!(String::from_utf8_lossy(&output.stderr).contains("Incompatible file daemon"));
    assert_eq!(daemon.read(&mut [0; 1]).await?, 0);
    Ok(())
}

#[tokio::test]
async fn direct_trees() -> TestResult {
    with_file_grant(Vec::new(), round_trip_tree).await
}

#[cfg(feature = "dev-relay")]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn relayed_trees() -> TestResult {
    let relay =
        LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), Some(Vec::new())).await?;
    with_file_grant(vec![relay.url()], round_trip_tree).await?;
    assert!(
        relay
            .shutdown()
            .await
            .ok_or("no relay counters")?
            .relayed_bytes
            > 0
    );
    Ok(())
}

#[tokio::test]
async fn tree_upload_requires_a_valid_manifest_limit() -> TestResult {
    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        for headers in [
            vec![],
            vec![("Okou-Tree-Window", "2048")],
            vec![("Okou-Tree-Manifest", "512")],
        ] {
            let mut request = hyper::Request::post("/v1/fs/tree")
                .header("Host", "node")
                .header("Connection", "Upgrade")
                .header("Upgrade", "okou-tree/1");
            for (name, value) in headers {
                request = request.header(name, value);
            }
            let request = request.body(http_body_util::Full::new(bytes::Bytes::from_static(
                br#"{"direction":"upload","path":"~/dest"}"#,
            )))?;
            let response = session.request(SCOPE_FS, request).await?;
            assert_eq!(response.status(), 400);
            assert!(!home.join("dest").exists());
        }
        Ok(())
    }
    with_file_grant(Vec::new(), check).await
}

#[tokio::test]
async fn download_negotiates_manifest_limit() -> TestResult {
    use okou_node::node::frame::{read_json, write_json};

    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        fs::create_dir(home.join("source"))?;
        for i in 0..8 {
            fs::create_dir(home.join(format!("source/{i}")))?;
        }
        let request = hyper::Request::post("/v1/fs/tree")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-tree/1")
            .header("Okou-Tree-Manifest", 2048)
            .body(http_body_util::Full::new(bytes::Bytes::from_static(
                br#"{"direction":"download","path":"~/source"}"#,
            )))?;
        let response = session.request(SCOPE_FS, request).await?;
        assert_eq!(response.status(), 101);
        assert_eq!(
            response.headers().get("okou-tree-manifest").unwrap(),
            "2048"
        );
        let mut io = hyper_util::rt::TokioIo::new(hyper::upgrade::on(response).await?);
        let frame = read_json::<Vec<Value>>(&mut io).await?;
        assert_eq!(frame.len(), 18);
        write_json(&mut io, &json!({"copy":[],"compare":[]})).await?;
        assert_eq!(read_json::<String>(&mut io).await?, "commit");
        write_json(&mut io, &"committed").await?;
        Ok(())
    }
    with_file_grant(Vec::new(), check).await
}

#[tokio::test]
async fn upload_rejects_a_redirected_root_before_the_first_offer() -> TestResult {
    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        use okou_node::node::frame::{read_json, write_json};

        fs::create_dir(home.join("first"))?;
        fs::create_dir(home.join("second"))?;
        symlink("first", home.join("current"))?;
        let request = hyper::Request::post("/v1/fs/tree")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-tree/1")
            .header("Okou-Tree-Manifest", 2048)
            .body(http_body_util::Full::new(bytes::Bytes::from_static(
                br#"{"direction":"upload","path":"~/current/root"}"#,
            )))?;
        let response = session.request(SCOPE_FS, request).await?;
        assert_eq!(response.status(), 101);
        let mut io = hyper_util::rt::TokioIo::new(hyper::upgrade::on(response).await?);
        symlink("second", home.join("next"))?;
        fs::rename(home.join("next"), home.join("current"))?;
        let entries = json!([
            {"directory":["",[0,1,0,493]]},
            "leave"
        ]);
        write_json(&mut io, &entries).await?;
        let reply: Value = read_json(&mut io).await?;
        assert!(
            reply["failed"]["message"]
                .as_str()
                .is_some_and(|m| m.contains("directory_changed")),
            "{reply}"
        );
        assert!(!home.join("first/root").exists());
        assert!(!home.join("second/root").exists());
        Ok(())
    }
    with_file_grant(Vec::new(), check).await
}

#[tokio::test]
async fn root_link_supports_a_symlinked_destination_parent() -> TestResult {
    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        fs::create_dir(home.join("dir"))?;
        symlink("dir", home.join("alias"))?;
        symlink("../missing", home.join("source"))?;
        session
            .transfer_tree(Upload, &home.join("source"), "~/alias/uploaded")
            .await?;
        session
            .transfer_tree(Download, &home.join("alias/downloaded"), "~/alias/uploaded")
            .await?;
        for name in ["uploaded", "downloaded"] {
            assert_eq!(
                fs::read_link(home.join("dir").join(name))?,
                Path::new("../missing")
            );
        }
        Ok(())
    }
    with_file_grant(Vec::new(), check).await
}

#[tokio::test]
async fn tree_refuses_link_traversal_and_unsupported_inputs() -> TestResult {
    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        fs::create_dir_all(home.join("source/inner"))?;
        fs::write(home.join("source/inner/file"), b"no")?;
        fs::create_dir_all(home.join("target"))?;
        fs::create_dir_all(home.join("outside"))?;
        symlink("../outside", home.join("target/inner"))?;
        assert!(
            session
                .transfer_tree(Upload, &home.join("source"), "~/target")
                .await
                .is_err()
        );
        assert!(
            session
                .transfer_tree(Download, &home.join("target"), "~/source")
                .await
                .is_err()
        );
        assert!(!home.join("outside/file").exists());
        let _socket = std::os::unix::net::UnixListener::bind(home.join("source/socket"))?;
        assert!(
            session
                .transfer_tree(Download, &home.join("copy"), "~/source")
                .await
                .is_err()
        );
        assert!(
            session
                .transfer_tree(Upload, &home.join("source"), "~/target/../outside")
                .await
                .is_err()
        );
        Ok(())
    }
    with_file_grant(Vec::new(), check).await
}
