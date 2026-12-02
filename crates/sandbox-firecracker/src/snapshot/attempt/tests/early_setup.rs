use std::future::{Future, pending};
use std::path::PathBuf;
use std::pin::pin;
use std::time::Duration;

use nbd_cow::KeptCow;
use tokio::sync::oneshot;

use super::super::*;
use crate::snapshot::cow::snapshot_attempt_home_image_file;
use crate::snapshot::tests::write_kept_cow_for_test;

struct EarlyAttempt {
    _dir: tempfile::TempDir,
    attempt: SnapshotAttempt,
    cow_file: PathBuf,
    bitmap_file: PathBuf,
    sock_dir: PathBuf,
    destroy_started: oneshot::Receiver<()>,
    release_destroy: oneshot::Sender<bool>,
    cow_cleanup_complete: oneshot::Receiver<()>,
}

impl EarlyAttempt {
    async fn new() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let output = SnapshotOutputPaths::new(dir.path().join("output"));
        let paths = SandboxPaths::new(output.work_dir());
        let KeptCow {
            cow_file,
            bitmap_file,
        } = write_kept_cow_for_test(paths.workspace(), "early").await;
        let attempt_dir = cow_file.parent().unwrap().to_path_buf();
        let sock_dir = dir.path().join("sockets");
        std::fs::create_dir(&sock_dir).unwrap();

        let (started_tx, destroy_started) = oneshot::channel();
        let (release_destroy, release_rx) = oneshot::channel();
        let (done_tx, cow_cleanup_complete) = oneshot::channel();
        let destroy_cow_file = cow_file.clone();
        let destroy_bitmap_file = bitmap_file.clone();
        let cow = SnapshotCowDevice::Test {
            cow_file: cow_file.clone(),
            destroy: Box::pin(async move {
                started_tx.send(()).unwrap();
                if release_rx.await.unwrap() {
                    // Model the kernel-device boundary's successful finalizer;
                    // snapshot directory cleanup remains production code.
                    std::fs::remove_file(destroy_cow_file).unwrap();
                    std::fs::remove_file(destroy_bitmap_file).unwrap();
                    Ok(())
                } else {
                    Err(nbd_cow::error::NbdCowError::Io(std::io::Error::other(
                        "device shutdown remains uncertain",
                    ))
                    .into())
                }
            }),
            cleanup_complete: Some(done_tx),
        };
        let home_image = snapshot_attempt_home_image_file(paths.workspace(), "early");
        let attempt = SnapshotAttempt::new(
            paths,
            SockPaths::new(sock_dir.clone()),
            output,
            DevicePoolHandle::new(nbd_cow::pool::DevicePoolConfig::default()),
            cow,
            home_image,
            SnapshotAttemptDirGuard::new(attempt_dir),
        );

        Self {
            _dir: dir,
            attempt,
            cow_file,
            bitmap_file,
            sock_dir,
            destroy_started,
            release_destroy,
            cow_cleanup_complete,
        }
    }
}

async fn bounded<T>(future: impl Future<Output = T>) -> T {
    tokio::time::timeout(Duration::from_secs(5), future)
        .await
        .expect("snapshot cleanup should make progress")
}

fn assert_backing_files(cow_file: &std::path::Path, bitmap_file: &std::path::Path) {
    assert_eq!(std::fs::read(cow_file).unwrap(), b"cow");
    assert_eq!(std::fs::read(bitmap_file).unwrap(), b"bitmap");
}

fn gate_blocking_worker() -> (oneshot::Receiver<()>, oneshot::Sender<()>) {
    let (started_tx, started) = oneshot::channel();
    let (release, release_rx) = oneshot::channel();
    tokio::task::spawn_blocking(move || {
        if started_tx.send(()).is_ok() {
            let _ = release_rx.blocking_recv();
        }
    });
    (started, release)
}

#[test]
fn cancellation_during_home_image_creation_cleans_the_attempt() {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .max_blocking_threads(1)
        .build()
        .unwrap()
        .block_on(async {
            for (create_first, safe_to_delete) in [(true, true), (false, true), (false, false)] {
                let EarlyAttempt {
                    _dir,
                    mut attempt,
                    cow_file,
                    bitmap_file,
                    sock_dir,
                    destroy_started,
                    release_destroy,
                    cow_cleanup_complete,
                } = EarlyAttempt::new().await;
                let attempt_dir = cow_file.parent().unwrap();
                let home_image = attempt_dir.join("home.ext4");
                let config = SnapshotCreateConfig {
                    id: "early".into(),
                    binary_path: _dir.path().join("firecracker"),
                    kernel_path: _dir.path().join("vmlinux"),
                    rootfs_path: _dir.path().join("rootfs.ext4"),
                    output_dir: attempt.output().dir().to_owned(),
                    vcpu_count: 2,
                    memory_mb: 512,
                    home_disk_mb: 8,
                };
                let (done_tx, done_rx) = oneshot::channel();
                attempt.notify_cleanup_complete_for_test(done_tx);

                let (busy, mut release) = gate_blocking_worker();
                bounded(busy).await.unwrap();
                let mut prepare = Box::pin(attempt.prepare_firecracker_files(&config));
                // Advance over each blocking operation preceding the open. The
                // next gate sits behind that operation on the sole worker.
                for stage in ["root bind", "home bind", "home directory", "headroom"] {
                    assert!(
                        futures_util::poll!(prepare.as_mut()).is_pending(),
                        "{stage}"
                    );
                    let (next_busy, next_release) = gate_blocking_worker();
                    release.send(()).unwrap();
                    bounded(next_busy).await.unwrap();
                    release = next_release;
                }
                assert!(futures_util::poll!(prepare.as_mut()).is_pending());
                assert!(!home_image.try_exists().unwrap());

                let (open_completed, allow_followup) = gate_blocking_worker();
                let mut finish_open = Some(async {
                    release.send(()).unwrap();
                    bounded(open_completed).await.unwrap();
                    assert_eq!(std::fs::metadata(&home_image).unwrap().len(), 0);
                });
                if create_first {
                    finish_open.take().unwrap().await;
                }

                drop(prepare);
                // Drive the same finalizer Drop uses. Poll it while the worker
                // is still gated so cleanup cannot accidentally win or lose
                // the race based on when the runtime schedules the finalizer.
                let mut cleanup = pin!(attempt.take_cleanup_finalizer().unwrap().run());
                assert!(futures_util::poll!(cleanup.as_mut()).is_pending());
                if let Some(finish_open) = finish_open {
                    finish_open.await;
                }
                allow_followup.send(()).unwrap();

                bounded(async {
                    tokio::join!(cleanup, async {
                        destroy_started.await.unwrap();
                        assert_backing_files(&cow_file, &bitmap_file);
                        release_destroy.send(safe_to_delete).unwrap();
                    });
                })
                .await;
                bounded(cow_cleanup_complete).await.unwrap();
                let report = bounded(done_rx).await.unwrap();
                assert!(report.home_image_cleaned);
                assert_eq!(report.cow_destroyed, safe_to_delete);
                assert!(
                    !home_image.try_exists().unwrap(),
                    "home image survived cleanup with create_first={create_first}, size={:?}",
                    std::fs::metadata(&home_image).map(|metadata| metadata.len()),
                );
                assert!(sock_dir.try_exists().unwrap());
                if safe_to_delete {
                    assert!(!attempt_dir.try_exists().unwrap());
                } else {
                    assert_backing_files(&cow_file, &bitmap_file);
                }
            }
        });
}

#[tokio::test]
async fn netns_failure_respects_cow_cleanup_safety_and_preserves_setup_error() {
    for safe_to_delete in [true, false] {
        let EarlyAttempt {
            _dir,
            mut attempt,
            cow_file,
            bitmap_file,
            sock_dir,
            destroy_started,
            release_destroy,
            cow_cleanup_complete,
        } = EarlyAttempt::new().await;
        assert_backing_files(&cow_file, &bitmap_file);
        let result = bounded(async {
            tokio::join!(
                attempt.initialize_netns_pool(async {
                    Err(SnapshotError::Setup(
                        "netns pool: lock allocation failed".into(),
                    ))
                }),
                async {
                    destroy_started.await.unwrap();
                    assert_backing_files(&cow_file, &bitmap_file);
                    release_destroy.send(safe_to_delete).unwrap();
                }
            )
            .0
        })
        .await;
        assert!(
            matches!(result, Err(SnapshotError::Setup(message)) if message == "netns pool: lock allocation failed")
        );
        bounded(cow_cleanup_complete).await.unwrap();
        assert!(!attempt.has_cleanup_work());
        drop(attempt);
        assert!(
            !sock_dir.exists(),
            "explicit cleanup still owns the snapshot lock"
        );
        if safe_to_delete {
            assert!(!cow_file.parent().unwrap().exists());
        } else {
            assert_backing_files(&cow_file, &bitmap_file);
        }
    }
}

#[tokio::test]
async fn cancellation_during_netns_creation_uses_attempt_finalizer() {
    for safe_to_delete in [true, false] {
        let EarlyAttempt {
            _dir,
            mut attempt,
            cow_file,
            bitmap_file,
            sock_dir,
            destroy_started,
            release_destroy,
            cow_cleanup_complete,
        } = EarlyAttempt::new().await;
        let (netns_started_tx, netns_started_rx) = oneshot::channel();
        let (attempt_done_tx, attempt_done_rx) = oneshot::channel();
        attempt.notify_cleanup_complete_for_test(attempt_done_tx);
        let task = tokio::spawn(async move {
            attempt
                .initialize_netns_pool(async {
                    netns_started_tx.send(()).unwrap();
                    pending().await
                })
                .await
        });
        bounded(netns_started_rx).await.unwrap();
        task.abort();
        assert!(bounded(task).await.unwrap_err().is_cancelled());
        bounded(destroy_started).await.unwrap();
        assert_backing_files(&cow_file, &bitmap_file);
        release_destroy.send(safe_to_delete).unwrap();
        bounded(cow_cleanup_complete).await.unwrap();
        let report = bounded(attempt_done_rx).await.unwrap();
        assert_eq!(report.cow_destroyed, safe_to_delete);
        assert!(report.device_pool_cleaned);
        assert!(report.netns_pool_cleaned);
        assert!(
            sock_dir.exists(),
            "detached cleanup cannot remove stable sockets"
        );
        if safe_to_delete {
            assert!(!cow_file.parent().unwrap().exists());
        } else {
            assert_backing_files(&cow_file, &bitmap_file);
        }
    }
}

#[tokio::test]
async fn cancellation_during_netns_failure_cleanup_waits_for_cow_safety() {
    for safe_to_delete in [true, false] {
        let EarlyAttempt {
            _dir,
            mut attempt,
            cow_file,
            bitmap_file,
            sock_dir,
            destroy_started,
            release_destroy,
            cow_cleanup_complete,
        } = EarlyAttempt::new().await;
        let (attempt_done_tx, attempt_done_rx) = oneshot::channel();
        attempt.notify_cleanup_complete_for_test(attempt_done_tx);
        let task = tokio::spawn(async move {
            attempt
                .initialize_netns_pool(async {
                    Err(SnapshotError::Setup(
                        "netns pool: forwarding setup failed".into(),
                    ))
                })
                .await
        });
        bounded(destroy_started).await.unwrap();
        task.abort();
        assert!(bounded(task).await.unwrap_err().is_cancelled());
        assert_backing_files(&cow_file, &bitmap_file);
        release_destroy.send(safe_to_delete).unwrap();
        bounded(cow_cleanup_complete).await.unwrap();
        let report = bounded(attempt_done_rx).await.unwrap();
        assert!(report.device_pool_cleaned);
        assert!(
            sock_dir.exists(),
            "detached cleanup cannot remove stable sockets"
        );
        if safe_to_delete {
            assert!(!cow_file.parent().unwrap().exists());
        } else {
            assert_backing_files(&cow_file, &bitmap_file);
        }
    }
}

#[tokio::test]
async fn successful_netns_creation_keeps_cow_owned_until_attempt_cleanup() {
    let EarlyAttempt {
        _dir,
        mut attempt,
        cow_file,
        bitmap_file,
        destroy_started,
        release_destroy,
        cow_cleanup_complete,
        ..
    } = EarlyAttempt::new().await;
    attempt
        .initialize_netns_pool(async { Ok(NetnsPool::inactive_for_test()) })
        .await
        .unwrap();
    assert_backing_files(&cow_file, &bitmap_file);
    assert!(attempt.cleanup_resources.netns_pool.is_some());
    let (done_tx, done_rx) = oneshot::channel();
    attempt.notify_cleanup_complete_for_test(done_tx);
    drop(attempt);
    bounded(destroy_started).await.unwrap();
    release_destroy.send(true).unwrap();
    bounded(cow_cleanup_complete).await.unwrap();
    let report = bounded(done_rx).await.unwrap();
    assert!(report.cow_destroyed);
    assert!(report.netns_pool_cleaned);
    assert!(!cow_file.parent().unwrap().exists());
}
