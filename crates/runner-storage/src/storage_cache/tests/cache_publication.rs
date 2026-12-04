use super::*;

#[test]
fn queued_publication_retains_writer_after_awaiter_is_dropped() {
    use std::future::{Future, poll_fn};
    use std::task::Poll;

    let runtime = tokio::runtime::Builder::new_current_thread()
        .max_blocking_threads(1)
        .build()
        .unwrap();
    runtime.block_on(async {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let lock_path = home.storage_lock("publication", "version");
        let cache_dir = home.storage_cache_dir("publication", "version");
        let lock::TryLock::Acquired(writer) =
            lock::try_acquire_or_busy_blocking(&lock_path).unwrap()
        else {
            panic!("publication writer must be available");
        };
        let (entered_tx, entered_rx) = oneshot::channel();
        let (release_tx, release_rx) = oneshot::channel();
        let occupied = tokio::task::spawn_blocking(move || {
            entered_tx.send(()).unwrap();
            let _ = release_rx.blocking_recv();
        });
        entered_rx.await.unwrap();

        let bytes = Bytes::from_static(b"complete archive");
        let mut publication = Box::pin(write_to_cache(cache_dir.clone(), bytes.clone(), writer));
        poll_fn(|cx| {
            assert!(publication.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
        drop(publication);
        assert!(matches!(
            lock::try_acquire_or_busy_blocking(&lock_path).unwrap(),
            lock::TryLock::Busy
        ));

        release_tx.send(()).unwrap();
        occupied.await.unwrap();
        assert_eq!(
            fs::read(cache_dir.join("archive.tar.gz")).await.unwrap(),
            bytes
        );
        assert!(matches!(
            lock::try_acquire_or_busy_blocking(&lock_path).unwrap(),
            lock::TryLock::Acquired(_)
        ));
    });
}

#[tokio::test]
async fn publication_replaces_stale_staging_with_complete_archive() {
    let temp = tempfile::tempdir().unwrap();
    let cache_dir = temp.path().join("storages/name/version");
    let staging = staging_dir(&cache_dir);
    fs::create_dir_all(&staging).await.unwrap();
    fs::write(staging.join("stale"), b"interrupted attempt")
        .await
        .unwrap();

    publish_cache_archive(&cache_dir, b"complete archive").unwrap();

    assert_eq!(
        fs::read(cache_dir.join("archive.tar.gz")).await.unwrap(),
        b"complete archive"
    );
    assert!(!cache_dir.join("stale").exists());
    assert!(!staging.exists());
}

#[tokio::test]
async fn publication_collision_preserves_existing_archive_and_retires_staging() {
    let temp = tempfile::tempdir().unwrap();
    let cache_dir = temp.path().join("storages/name/version");
    fs::create_dir_all(&cache_dir).await.unwrap();
    let archive = cache_dir.join("archive.tar.gz");
    fs::write(&archive, b"winning archive").await.unwrap();

    publish_cache_archive(&cache_dir, b"superseded archive").unwrap();

    assert_eq!(fs::read(&archive).await.unwrap(), b"winning archive");
    assert!(!staging_dir(&cache_dir).exists());
}

#[tokio::test]
async fn publication_rejects_incomplete_destination_and_retires_staging() {
    let temp = tempfile::tempdir().unwrap();
    let cache_dir = temp.path().join("storages/name/version");
    fs::create_dir_all(&cache_dir).await.unwrap();
    let retained = cache_dir.join("unrelated");
    fs::write(&retained, b"existing contents").await.unwrap();

    let error = publish_cache_archive(&cache_dir, b"candidate archive").unwrap_err();

    assert!(error.to_string().contains("rename"), "got: {error}");
    assert_eq!(fs::read(&retained).await.unwrap(), b"existing contents");
    assert!(!cache_dir.join("archive.tar.gz").exists());
    assert!(!staging_dir(&cache_dir).exists());
}
