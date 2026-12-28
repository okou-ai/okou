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
        (130, 0, 520, 3)
    );
    assert_eq!(fs::read(dest.join("unrelated"))?, b"keep");
    let repeat = session.transfer_tree(Upload, &source, "~/dest").await?;
    assert_eq!((repeat.files, repeat.skipped, repeat.bytes), (130, 130, 0));

    let down = session.transfer_tree(Download, &again, "~/dest").await?;
    assert_eq!(
        (down.files, down.skipped, down.bytes, down.batches),
        (131, 0, 524, 3)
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
    assert_eq!(fs::read(again.join(".hidden/文 0"))?, b"edit");
    let one = session
        .transfer_tree(Download, &home.join("one"), "~/dest/.hidden/文 0")
        .await?;
    assert_eq!((one.files, one.bytes), (1, 4));
    assert_eq!(fs::read(home.join("one"))?, b"edit");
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
