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
async fn large_files_mix_raw_and_compressed_chunks_in_both_directions() -> TestResult {
    with_file_grant(Vec::new(), async |session, home| {
        const MIB: usize = 1024 * 1024;
        let source = home.join("source");
        let copy = home.join("copy");
        let download = home.join("download");
        let time = UNIX_EPOCH + Duration::from_secs(1_728_000_000);
        let write_source = |data: &[u8]| -> std::io::Result<()> {
            fs::write(&source, data)?;
            fs::File::open(&source)?.set_modified(time)
        };

        // Keep the manifest length fixed so only the tail's length prefix changes.
        let mut data = vec![7; 8 * MIB + 4095];
        aws_lc_rs::rand::fill(data.split_at_mut(MIB).0).unwrap();
        write_source(&data)?;
        let short = session.transfer_tree(Upload, &source, "~/copy").await?;
        assert_eq!(fs::read(&copy)?, data);

        data.push(7);
        write_source(&data)?;
        let size = data.len() as u64;
        // Use a fresh 4-character remote name so this checks raw+compressed
        // full-file framing without triggering reuse against ~/copy.
        let up = session.transfer_tree(Upload, &source, "~/full").await?;
        let down = session.transfer_tree(Download, &download, "~/full").await?;
        for stats in [&up, &down] {
            assert_eq!((stats.bytes, stats.batches), (size, 1));
            assert!((MIB as u64..2 * MIB as u64).contains(&stats.payload_bytes));
            assert_eq!(stats.control_bytes, short.control_bytes + 4);
        }
        assert_eq!(up.payload_bytes, down.payload_bytes);
        assert_eq!(fs::read(home.join("full"))?, data);
        assert_eq!(fs::read(&download)?, data);

        // Overwriting existing ~/copy (8 MiB + 4095) with 8 MiB + 4096 triggers
        // adaptive block reuse and drops payload bytes far below the 1 MiB random prefix.
        let reused = session.transfer_tree(Upload, &source, "~/copy").await?;
        assert_eq!((reused.bytes, reused.batches), (size, 1));
        assert!(
            reused.payload_bytes < 64 * 1024,
            "expected large-file tree reuse, got {} payload bytes",
            reused.payload_bytes
        );
        assert_eq!(fs::read(&copy)?, data);

        // Same whole-second stamp and size force a digest comparison, then
        // adaptive block reuse over okou-tree/1 in both directions.
        *data.last_mut().unwrap() = 9;
        write_source(&data)?;
        let up_cmp = session.transfer_tree(Upload, &source, "~/copy").await?;
        let down_cmp = session.transfer_tree(Download, &download, "~/copy").await?;
        for stats in [&up_cmp, &down_cmp] {
            assert_eq!(stats.comparison_batches, 1);
            assert_eq!(stats.bytes, size);
            assert!(
                stats.payload_bytes < 64 * 1024,
                "expected compare mismatch reuse, got {} payload bytes",
                stats.payload_bytes
            );
        }
        assert_eq!(fs::read(copy)?, data);
        assert_eq!(fs::read(download)?, data);
        Ok(())
    })
    .await
}

#[tokio::test]
async fn helper_requires_the_tree_protocol_before_sending_paths_or_contents() -> TestResult {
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
async fn upload_rejects_a_redirected_root_before_the_first_offer() -> TestResult {
    async fn check(session: &IrohSession, home: &Path) -> TestResult {
        use okou_node::node::frame::read_json;
        use tokio::io::AsyncWriteExt;

        fs::create_dir(home.join("first"))?;
        fs::create_dir(home.join("second"))?;
        symlink("first", home.join("current"))?;
        let request = hyper::Request::post("/v1/fs/tree")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-tree/1")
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
        let wire = zstd::bulk::compress(&serde_json::to_vec(&entries)?, -1)?;
        io.write_u32(wire.len() as u32).await?;
        io.write_all(&wire).await?;
        io.flush().await?;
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

async fn check_tree_reuse(session: &IrohSession, home: &Path) -> TestResult {
    let src = home.join("src");
    let dst = home.join("dst");
    let down_dst = home.join("down");
    fs::create_dir_all(src.join("nested"))?;
    let t0 = UNIX_EPOCH + Duration::new(1_728_000_000, 10);
    let t1 = UNIX_EPOCH + Duration::new(1_728_000_050, 20);

    let big_base = deterministic_incompressible(9 * 1024 * 1024 + 17, 1);
    let packed_a = deterministic_incompressible(512 * 1024 + 13, 2);
    let packed_b = deterministic_incompressible(512 * 1024 + 77, 3);

    for (rel, data) in [
        ("big.bin", &big_base),
        ("nested/a.bin", &packed_a),
        ("nested/b.bin", &packed_b),
    ] {
        let p = src.join(rel);
        fs::write(&p, data)?;
        fs::File::open(&p)?.set_modified(t0)?;
    }

    session.transfer_tree(Upload, &src, "~/dst").await?;
    session.transfer_tree(Download, &down_dst, "~/dst").await?;

    let mut big_edit = big_base.clone();
    for b in big_edit
        .get_mut(4 * 1024 * 1024..4 * 1024 * 1024 + 4096)
        .ok_or("missing edit slice")?
    {
        *b ^= 0x5a;
    }
    let mut a_prepend = vec![0x7f];
    a_prepend.extend_from_slice(&packed_a);

    for (rel, data) in [
        ("big.bin", &big_edit),
        ("nested/a.bin", &a_prepend),
        // touch_mtime on packed_b (content unchanged, mtime changed)
        ("nested/b.bin", &packed_b),
    ] {
        let p = src.join(rel);
        fs::write(&p, data)?;
        fs::File::open(&p)?.set_modified(t1)?;
    }

    let up = session.transfer_tree(Upload, &src, "~/dst").await?;
    let down = session.transfer_tree(Download, &down_dst, "~/dst").await?;
    let total_logical = (big_edit.len() + a_prepend.len() + packed_b.len()) as u64;
    for stats in [&up, &down] {
        assert_eq!(stats.files, 3);
        assert_eq!(stats.skipped, 0);
        assert_eq!(stats.bytes, total_logical);
        assert!(
            stats.payload_bytes < 128 * 1024,
            "expected compact tree delta payload, got {} / {} bytes",
            stats.payload_bytes,
            stats.bytes
        );
    }
    for rel in ["big.bin", "nested/a.bin", "nested/b.bin"] {
        assert_eq!(fs::read(dst.join(rel))?, fs::read(src.join(rel))?);
        assert_eq!(fs::read(down_dst.join(rel))?, fs::read(src.join(rel))?);
    }
    Ok(())
}

#[tokio::test]
async fn tree_adaptive_block_reuse_reduces_wire_bytes_bidirectionally() -> TestResult {
    with_file_grant(Vec::new(), check_tree_reuse).await
}

#[cfg(feature = "dev-relay")]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn relayed_tree_adaptive_block_reuse() -> TestResult {
    let relay =
        LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), Some(Vec::new())).await?;
    with_file_grant(vec![relay.url()], async |session, home| {
        let src = home.join("src");
        let dst = home.join("dst");
        fs::create_dir(&src)?;
        fs::create_dir(&dst)?;
        let t0 = UNIX_EPOCH + Duration::new(1_728_000_000, 10);
        let t1 = UNIX_EPOCH + Duration::new(1_728_000_050, 20);
        let base = deterministic_incompressible(2 * 1024 * 1024 + 55, 4);
        let mut edited = base.clone();
        for b in edited
            .get_mut(1024 * 1024..1024 * 1024 + 4096)
            .ok_or("missing edit slice")?
        {
            *b ^= 0x33;
        }
        fs::write(dst.join("f.bin"), &base)?;
        fs::File::open(dst.join("f.bin"))?.set_modified(t0)?;
        fs::write(src.join("f.bin"), &edited)?;
        fs::File::open(src.join("f.bin"))?.set_modified(t1)?;

        let stats = session.transfer_tree(Upload, &src, "~/dst").await?;
        assert_eq!(stats.bytes, edited.len() as u64);
        assert!(stats.payload_bytes < 64 * 1024);
        assert_eq!(fs::read(dst.join("f.bin"))?, edited);
        Ok(())
    })
    .await?;
    let bytes = relay
        .shutdown()
        .await
        .ok_or("no relay counters")?
        .relayed_bytes;
    assert!(
        bytes < 256 * 1024,
        "expected compact relayed tree delta, got {bytes} bytes"
    );
    Ok(())
}

#[tokio::test]
async fn tree_without_reuse_header_falls_back_to_copy() -> TestResult {
    use okou_node::node::frame::{read_json, write_json};
    use tokio::io::AsyncWriteExt;

    with_file_grant(Vec::new(), async |session, home| {
        let dst = home.join("dst");
        fs::create_dir(&dst)?;
        let old = deterministic_incompressible(64 * 1024, 7);
        let new = deterministic_incompressible(64 * 1024, 8);
        fs::write(dst.join("f.bin"), &old)?;

        let request = hyper::Request::post("/v1/fs/tree")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-tree/1")
            .body(http_body_util::Full::new(bytes::Bytes::from_static(
                br#"{"direction":"upload","path":"~/dst"}"#,
            )))?;
        let response = session.request(SCOPE_FS, request).await?;
        assert_eq!(response.status(), 101);
        assert!(response.headers().get("okou-reuse").is_none());
        let mut io = hyper_util::rt::TokioIo::new(hyper::upgrade::on(response).await?);

        let entries = json!([
            {"directory": ["", [0, 1_728_000_000, 0, 493]]},
            {"file": ["f.bin", [new.len(), 1_728_000_100, 5, 420]]},
            "leave"
        ]);
        let wire = zstd::bulk::compress(&serde_json::to_vec(&entries)?, -1)?;
        io.write_u32(wire.len() as u32).await?;
        io.write_all(&wire).await?;
        io.flush().await?;

        let reqs: Value = read_json(&mut io).await?;
        assert_eq!(reqs, json!({"copy": [0], "compare": []}));

        // Send uncompressed 64 KiB block with length prefix (block::packed).
        io.write_u32(new.len() as u32).await?;
        io.write_all(&new).await?;
        write_json(&mut io, &"commit").await?;
        let receipt: String = read_json(&mut io).await?;
        assert_eq!(receipt, "committed");
        assert_eq!(fs::read(dst.join("f.bin"))?, new);
        Ok(())
    })
    .await
}

#[tokio::test]
async fn tree_with_legacy_sha256_reuse_header_falls_back_to_copy() -> TestResult {
    use okou_node::node::frame::{read_json, write_json};
    use tokio::io::AsyncWriteExt;

    with_file_grant(Vec::new(), async |session, home| {
        let dst = home.join("dst");
        fs::create_dir(&dst)?;
        let old = deterministic_incompressible(64 * 1024, 17);
        let new = deterministic_incompressible(64 * 1024, 18);
        fs::write(dst.join("f.bin"), &old)?;

        let request = hyper::Request::post("/v1/fs/tree")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", "okou-tree/1")
            .header("Okou-Reuse", "sha256")
            .body(http_body_util::Full::new(bytes::Bytes::from_static(
                br#"{"direction":"upload","path":"~/dst"}"#,
            )))?;
        let response = session.request(SCOPE_FS, request).await?;
        assert_eq!(response.status(), 101);
        assert!(response.headers().get("okou-reuse").is_none());
        let mut io = hyper_util::rt::TokioIo::new(hyper::upgrade::on(response).await?);

        let entries = json!([
            {"directory": ["", [0, 1_728_000_000, 0, 493]]},
            {"file": ["f.bin", [new.len(), 1_728_000_100, 5, 420]]},
            "leave"
        ]);
        let wire = zstd::bulk::compress(&serde_json::to_vec(&entries)?, -1)?;
        io.write_u32(wire.len() as u32).await?;
        io.write_all(&wire).await?;
        io.flush().await?;

        let reqs: Value = read_json(&mut io).await?;
        assert_eq!(reqs, json!({"copy": [0], "compare": []}));

        io.write_u32(new.len() as u32).await?;
        io.write_all(&new).await?;
        write_json(&mut io, &"commit").await?;
        let receipt: String = read_json(&mut io).await?;
        assert_eq!(receipt, "committed");
        assert_eq!(fs::read(dst.join("f.bin"))?, new);
        Ok(())
    })
    .await
}
