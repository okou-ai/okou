use super::*;
use std::fs;
use std::os::unix::fs::symlink;

#[test]
fn shm_sweep_reserves_only_managed_root_records_and_never_follows_links() -> io::Result<()> {
    let root = tempfile::tempdir_in("/dev/shm")?;
    let shm = root.path().join("shm");
    fs::create_dir_all(shm.join("nested"))?;
    let managed = [
        ".okou-current-session",
        ".okou-home-completion",
        ".okou-run-failure",
    ];
    for name in managed {
        fs::write(shm.join(name), b"record")?;
        fs::write(shm.join("nested").join(name), b"temporary")?;
        fs::write(shm.join(format!("{name}.old")), b"temporary")?;
    }
    let outside = root.path().join("outside");
    fs::create_dir(&outside)?;
    fs::write(outside.join("keep"), b"outside")?;
    symlink(&outside, shm.join("link"))?;

    let report = cleanup_shm(&shm, Duration::from_secs(5))?;

    assert!(report.complete);
    assert_eq!(report.removed_entries, 5);
    assert_eq!(fs::read_dir(&shm)?.count(), managed.len());
    for name in managed {
        assert_eq!(fs::read(shm.join(name))?, b"record");
    }
    assert_eq!(fs::read(outside.join("keep"))?, b"outside");
    Ok(())
}

#[test]
fn expired_shm_budget_reports_incomplete_without_removing_files() -> io::Result<()> {
    let shm = tempfile::tempdir_in("/dev/shm")?;
    let file = shm.path().join("workload");
    fs::write(&file, b"temporary")?;

    let report = cleanup_shm(shm.path(), Duration::ZERO)?;

    assert!(!report.complete);
    assert_eq!(report.removed_entries, 0);
    assert!(report.before_used_bytes.is_some());
    assert!(report.after_used_bytes.is_some());
    assert!(file.exists());
    Ok(())
}
