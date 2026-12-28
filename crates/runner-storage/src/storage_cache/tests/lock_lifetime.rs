use std::future::Future;
use std::path::Path;
use std::pin::Pin;
use std::task::{Context, Poll, Waker};
use std::time::{Duration, SystemTime};

use runner_host::lock::{self, ExistingTryLock, TryLock};
use runner_host::test_fixtures::blocking_worker::{BlockingWorkerRelease, occupy_blocking_worker};
use tokio::runtime::{Builder, Runtime};
use tokio::task::JoinHandle;

use super::super::{
    CacheProcessMetrics, TargetOutcome, collect_targets, process_one_hit_or_passthrough,
    read_cache_entry, remove_storage_lock_after_missing_cache,
};
use super::{fresh_storage_plan, home_at, write_cached_archive, write_storage_lock};

const WAIT: Duration = Duration::from_secs(5);

fn runtime() -> Runtime {
    Builder::new_current_thread()
        .enable_all()
        .max_blocking_threads(1)
        .build()
        .unwrap()
}

fn acquire(path: &Path) -> nix::fcntl::Flock<std::fs::File> {
    match lock::try_acquire_or_busy_blocking(path).unwrap() {
        TryLock::Acquired(lock) => lock,
        TryLock::Busy => panic!("test lock unexpectedly held"),
    }
}

fn poll_pending(runtime: &Runtime, work: Pin<&mut impl Future>) {
    let _entered = runtime.enter();
    assert!(
        work.poll(&mut Context::from_waker(Waker::noop()))
            .is_pending()
    );
}

fn drain_blocking(runtime: &Runtime, worker: JoinHandle<()>) {
    runtime.block_on(async {
        tokio::time::timeout(WAIT, async {
            worker.await.unwrap();
            tokio::task::spawn_blocking(|| ()).await.unwrap();
        })
        .await
        .expect("blocking work did not retire");
    });
}

fn queue_second_blocking_operation(
    runtime: &Runtime,
    mut work: Pin<&mut impl Future>,
) -> (BlockingWorkerRelease, JoinHandle<()>) {
    // Retire the initial lock probe without polling its observer.
    let (first_gate, first_worker) = occupy_blocking_worker(runtime, WAIT);
    poll_pending(runtime, work.as_mut());
    drop(first_gate);
    drain_blocking(runtime, first_worker);

    // Admit the next operation while the only blocking worker is occupied.
    let (gate, worker) = occupy_blocking_worker(runtime, WAIT);
    poll_pending(runtime, work);
    (gate, worker)
}

#[test]
fn cancelled_cached_read_retains_flock_until_physical_retirement() {
    let temp = tempfile::tempdir().unwrap();
    let lock_path = temp.path().join("storage.lock");
    let archive_path = temp.path().join("archive.tar.gz");
    drop(acquire(&lock_path));
    std::fs::write(&archive_path, b"published archive").unwrap();
    let reader = match lock::try_acquire_existing_shared_or_missing_blocking(&lock_path).unwrap() {
        ExistingTryLock::Acquired(reader) => reader,
        _ => panic!("could not acquire cache reader"),
    };
    let runtime = runtime();
    let mut read = Box::pin(read_cache_entry(&archive_path, reader));
    let (gate, worker) = occupy_blocking_worker(&runtime, WAIT);
    poll_pending(&runtime, read.as_mut());
    drop(read);

    assert!(
        matches!(
            lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap(),
            ExistingTryLock::Busy
        ),
        "cancelled observer released the flock before the physical read retired"
    );

    drop(gate);
    drain_blocking(&runtime, worker);
    drop(acquire(&lock_path));
}

#[test]
fn cached_read_finishes_after_one_blocking_dispatch() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let plan = fresh_storage_plan("https://example.invalid/archive".into(), "storage", "v1");
    let targets = collect_targets(plan.cache_candidates());
    write_cached_archive(&home, "storage", "v1", b"published archive");
    write_storage_lock(&home, "storage", "v1");
    let cache_dir = std::fs::File::open(home.storage_cache_dir("storage", "v1")).unwrap();
    let old_mtime = SystemTime::UNIX_EPOCH;
    cache_dir
        .set_times(std::fs::FileTimes::new().set_modified(old_mtime))
        .unwrap();
    let lock_path = home.storage_lock("storage", "v1");
    let runtime = runtime();
    let mut metrics = CacheProcessMetrics::default();
    let mut read = std::pin::pin!(process_one_hit_or_passthrough(
        &targets[0],
        &home,
        &mut metrics,
    ));
    let (first_gate, first_worker) = occupy_blocking_worker(&runtime, WAIT);
    poll_pending(&runtime, read.as_mut());
    drop(first_gate);
    drain_blocking(&runtime, first_worker);

    assert_eq!(
        cache_dir.metadata().unwrap().modified().unwrap(),
        old_mtime,
        "the blocking read refreshed an unobserved hit"
    );
    assert!(matches!(
        lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap(),
        ExistingTryLock::Busy
    ));
    let (gate, worker) = occupy_blocking_worker(&runtime, WAIT);
    let entered = runtime.enter();
    let Poll::Ready(Ok(result)) = read.as_mut().poll(&mut Context::from_waker(Waker::noop()))
    else {
        panic!("reading an already locked archive required another blocking dispatch");
    };
    drop(entered);
    assert!(matches!(result.outcome, TargetOutcome::Hit));
    assert_eq!(
        result.stage_write.unwrap().bytes.as_ref(),
        b"published archive"
    );
    assert!(
        cache_dir.metadata().unwrap().modified().unwrap() > old_mtime,
        "the observed hit did not refresh cache age"
    );
    drop(acquire(&lock_path));
    drop(gate);
    drain_blocking(&runtime, worker);
}

#[test]
fn cancelled_missing_cache_cleanup_retains_flock_until_physical_retirement() {
    let temp = tempfile::tempdir().unwrap();
    let lock_path = temp.path().join("storage.lock");
    let archive_path = temp.path().join("archive.tar.gz");
    drop(acquire(&lock_path));
    let runtime = runtime();
    let mut cleanup = Box::pin(remove_storage_lock_after_missing_cache(
        &lock_path,
        &archive_path,
    ));
    let (gate, worker) = queue_second_blocking_operation(&runtime, cleanup.as_mut());
    drop(cleanup);

    assert!(
        matches!(
            lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap(),
            ExistingTryLock::Busy
        ),
        "cancelled observer released the flock before physical cleanup retired"
    );

    drop(gate);
    drain_blocking(&runtime, worker);
    assert!(!lock_path.exists());

    let successor = acquire(&lock_path);
    std::fs::write(&lock_path, b"successor").unwrap();
    runtime.block_on(async {
        tokio::time::timeout(WAIT, tokio::task::spawn_blocking(|| ()))
            .await
            .unwrap()
            .unwrap();
    });
    assert!(lock::lock_matches_path(&successor, &lock_path).unwrap());
    assert_eq!(std::fs::read(&lock_path).unwrap(), b"successor");
    assert!(matches!(
        lock::try_acquire_or_busy_blocking(&lock_path).unwrap(),
        TryLock::Busy
    ));
}

#[test]
fn queued_missing_cache_cleanup_preserves_replacement_inode() {
    let temp = tempfile::tempdir().unwrap();
    let lock_path = temp.path().join("storage.lock");
    let archive_path = temp.path().join("archive.tar.gz");
    drop(acquire(&lock_path));
    let runtime = runtime();
    let mut cleanup = Box::pin(remove_storage_lock_after_missing_cache(
        &lock_path,
        &archive_path,
    ));
    let (gate, worker) = queue_second_blocking_operation(&runtime, cleanup.as_mut());

    std::fs::rename(&lock_path, temp.path().join("retired.lock")).unwrap();
    let replacement = acquire(&lock_path);
    std::fs::write(&lock_path, b"replacement").unwrap();
    drop(gate);
    runtime.block_on(async {
        tokio::time::timeout(WAIT, async {
            worker.await.unwrap();
            cleanup.await;
        })
        .await
        .expect("queued cleanup did not retire");
    });

    assert!(lock::lock_matches_path(&replacement, &lock_path).unwrap());
    assert_eq!(std::fs::read(&lock_path).unwrap(), b"replacement");
}

#[test]
fn queued_missing_cache_cleanup_rechecks_archive_before_removal() {
    let temp = tempfile::tempdir().unwrap();
    let lock_path = temp.path().join("storage.lock");
    let archive_path = temp.path().join("archive.tar.gz");
    drop(acquire(&lock_path));
    std::fs::write(&lock_path, b"archive lock").unwrap();
    let runtime = runtime();
    let mut cleanup = Box::pin(remove_storage_lock_after_missing_cache(
        &lock_path,
        &archive_path,
    ));
    let (gate, worker) = queue_second_blocking_operation(&runtime, cleanup.as_mut());

    std::fs::write(&archive_path, b"published archive").unwrap();
    drop(gate);
    runtime.block_on(async {
        tokio::time::timeout(WAIT, async {
            worker.await.unwrap();
            cleanup.await;
        })
        .await
        .expect("queued cleanup did not retire");
    });

    assert_eq!(std::fs::read(&lock_path).unwrap(), b"archive lock");
    let retained = acquire(&lock_path);
    assert!(lock::lock_matches_path(&retained, &lock_path).unwrap());
    assert_eq!(std::fs::read(&archive_path).unwrap(), b"published archive");
}
