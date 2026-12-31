use super::*;
use crate::cmd::gc::test_support::{old_gc_time, set_mtime, test_home};

#[tokio::test]
async fn gc_job_logs_deletes_stale() {
    use std::fs::FileTimes;
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    let old_file = logs_dir.join("network-550e8400-e29b-41d4-a716-446655440000.jsonl");
    std::fs::write(&old_file, r#"{"timestamp":"2026-01-01T00:00:00"}"#).unwrap();
    let old_time = SystemTime::now() - Duration::from_secs(8 * 24 * 3600);
    std::fs::File::open(&old_file)
        .unwrap()
        .set_times(FileTimes::new().set_modified(old_time))
        .unwrap();

    let report = gc_job_logs(&home, false).await.unwrap();
    assert_eq!(report.activity_count, 1);
    assert!(!old_file.exists());
}

#[tokio::test]
async fn gc_job_logs_keeps_recent() {
    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    let recent = logs_dir.join("network-aabbccdd-1234-5678-9abc-def012345678.jsonl");
    std::fs::write(&recent, r#"{"timestamp":"2026-02-18T00:00:00"}"#).unwrap();

    let report = gc_job_logs(&home, false).await.unwrap();
    assert_eq!(report.activity_count, 0);
    assert!(recent.exists());
}

#[tokio::test]
async fn gc_job_logs_deletes_stale_runner_logs() {
    use std::fs::FileTimes;
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    // Old runner log file — should be deleted.
    let runner_log = logs_dir.join("runner-default.2026-02-10.log");
    std::fs::write(&runner_log, "log content").unwrap();
    let allocated_bytes = std::fs::metadata(&runner_log).unwrap().blocks() * 512;
    assert!(allocated_bytes > 0);
    let old_time = SystemTime::now() - Duration::from_secs(30 * 24 * 3600);
    std::fs::File::open(&runner_log)
        .unwrap()
        .set_times(FileTimes::new().set_modified(old_time))
        .unwrap();

    let report = gc_job_logs(&home, false).await.unwrap();
    assert_eq!(report.activity_count, 1);
    assert_eq!(report.freed_bytes, allocated_bytes);
    assert!(!runner_log.exists());
}

#[tokio::test]
async fn gc_job_logs_skips_log_removed_before_unlink() {
    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    let runner_log = logs_dir.join("runner-default.2026-02-10.log");
    std::fs::write(&runner_log, "log content").unwrap();
    set_mtime(&runner_log, old_gc_time());

    let report = gc_job_logs_with_clock_and_remove(&home, false, SystemTime::now, |path| {
        // Simulate rotation after GC has read the metadata.
        std::fs::remove_file(path).unwrap();
        let error = std::fs::remove_file(path).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::NotFound);
        Err(error)
    })
    .await
    .unwrap();

    assert!(!runner_log.exists());
    assert_eq!((report.activity_count, report.freed_bytes), (0, 0));
}

#[tokio::test]
async fn gc_job_logs_keeps_recent_runner_logs() {
    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    // Recent runner log — should be kept.
    let runner_log = logs_dir.join("runner-default.2026-03-19.log");
    std::fs::write(&runner_log, "log content").unwrap();

    let report = gc_job_logs(&home, false).await.unwrap();
    assert_eq!(report.activity_count, 0);
    assert!(runner_log.exists());
}

#[tokio::test]
async fn gc_job_logs_respects_age_boundary() {
    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    let boundary = logs_dir.join("network-11111111-1111-1111-1111-111111111111.jsonl");
    std::fs::write(&boundary, r#"{"timestamp":"2026-02-11T00:00:00"}"#).unwrap();
    // Derive the fixed reference from the mtime the filesystem actually stored.
    let mtime = std::fs::metadata(&boundary).unwrap().modified().unwrap();
    let now = mtime + JOB_LOG_MAX_AGE;

    let report = gc_job_logs_with_clock_and_remove(
        &home,
        false,
        move || now,
        |path| std::fs::remove_file(path),
    )
    .await
    .unwrap();
    assert_eq!(report.activity_count, 0);
    assert!(boundary.exists(), "file at max age should be kept");

    // Advance only the reference, avoiding another mtime write and its rounding.
    let report = gc_job_logs_with_clock_and_remove(
        &home,
        false,
        move || now + Duration::from_nanos(1),
        |path| std::fs::remove_file(path),
    )
    .await
    .unwrap();
    assert_eq!(report.activity_count, 1);
    assert!(
        !boundary.exists(),
        "file older than max age should be deleted"
    );
}

#[tokio::test]
async fn gc_job_logs_skips_stale_directories_in_both_modes() {
    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();

    let archive_dir = logs_dir.join("runner-archive.log");
    let archived_log = archive_dir.join("runner-saved.log");
    let archived_contents = "archived log";
    std::fs::create_dir_all(&archive_dir).unwrap();
    std::fs::write(&archived_log, archived_contents).unwrap();
    let regular_log = logs_dir.join("network-00000000-0000-0000-0000-000000000001.jsonl");
    std::fs::write(&regular_log, r#"{"timestamp":"2026-01-01T00:00:00"}"#).unwrap();
    let old_time = old_gc_time();
    set_mtime(&archived_log, old_time);
    set_mtime(&archive_dir, old_time);
    set_mtime(&regular_log, old_time);
    let regular_log_bytes = std::fs::metadata(&regular_log).unwrap().blocks() * 512;

    let preview = gc_job_logs(&home, true).await.unwrap();
    assert!(regular_log.is_file());
    assert_eq!(
        std::fs::read_to_string(&archived_log).unwrap(),
        archived_contents
    );

    let live = gc_job_logs(&home, false).await.unwrap();
    assert!(!regular_log.exists());
    assert_eq!(
        std::fs::read_to_string(&archived_log).unwrap(),
        archived_contents
    );
    assert_eq!(live.activity_count, 1);
    assert_eq!(live.freed_bytes, regular_log_bytes);
    assert_eq!(preview, live);
}

#[tokio::test]
async fn gc_job_logs_deletes_stale_system_metrics_and_sandbox_ops() {
    use std::fs::FileTimes;
    use std::time::Duration;

    let dir = tempfile::tempdir().unwrap();
    let home = test_home(dir.path());
    let logs_dir = home.logs_dir();
    std::fs::create_dir_all(&logs_dir).unwrap();

    let old_time = SystemTime::now() - Duration::from_secs(8 * 24 * 3600);

    let system_log = logs_dir.join("system-550e8400-e29b-41d4-a716-446655440000.log");
    std::fs::write(&system_log, "log content").unwrap();
    std::fs::File::open(&system_log)
        .unwrap()
        .set_times(FileTimes::new().set_modified(old_time))
        .unwrap();

    let metrics_log = logs_dir.join("metrics-550e8400-e29b-41d4-a716-446655440000.jsonl");
    std::fs::write(&metrics_log, "{}").unwrap();
    std::fs::File::open(&metrics_log)
        .unwrap()
        .set_times(FileTimes::new().set_modified(old_time))
        .unwrap();

    let sandbox_ops_log = logs_dir.join("sandbox-ops-550e8400-e29b-41d4-a716-446655440000.jsonl");
    std::fs::write(&sandbox_ops_log, "{}").unwrap();
    std::fs::File::open(&sandbox_ops_log)
        .unwrap()
        .set_times(FileTimes::new().set_modified(old_time))
        .unwrap();

    let report = gc_job_logs(&home, false).await.unwrap();
    assert_eq!(report.activity_count, 3);
    assert!(!system_log.exists());
    assert!(!metrics_log.exists());
    assert!(!sandbox_ops_log.exists());
}
