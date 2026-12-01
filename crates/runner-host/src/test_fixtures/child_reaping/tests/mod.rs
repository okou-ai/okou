use super::*;
use crate::process::read_process_stat_checked_from;

#[tokio::test]
async fn observes_only_confirmed_child_reaping() {
    let proc = tempfile::tempdir().unwrap();
    let pid = 42;
    let starttime = 100;
    let process = proc.path().join(pid.to_string());
    let stat = process.join("stat");
    let observe = || async {
        classify_child_reap(
            pid,
            starttime,
            read_process_stat_checked_from(proc.path(), pid).await,
        )
    };

    let missing = observe().await.unwrap();
    assert_eq!(missing, ChildReapObservation::Missing);
    assert!(missing.is_reaped());

    let disappeared_during_read = classify_child_reap(
        pid,
        starttime,
        ProcessStatRead::Unreadable(io::Error::from_raw_os_error(libc::ESRCH)),
    )
    .unwrap();
    assert_eq!(disappeared_during_read, ChildReapObservation::Missing);

    std::fs::create_dir(&process).unwrap();
    let unused_stat_fields = ["0"; 16].join(" ");
    for state in ['S', 'Z'] {
        std::fs::write(
            &stat,
            format!("{pid} (test child) {state} 1 {pid} {unused_stat_fields} {starttime}\n"),
        )
        .unwrap();
        let original = observe().await.unwrap();
        assert_eq!(original, ChildReapObservation::Original { state });
        assert!(!original.is_reaped());
    }

    std::fs::write(
        &stat,
        format!(
            "{pid} (replacement) S 1 {pid} {unused_stat_fields} {}\n",
            starttime + 1
        ),
    )
    .unwrap();
    let reused = observe().await.unwrap();
    assert_eq!(reused, ChildReapObservation::Reused);
    assert!(reused.is_reaped());

    std::fs::write(&stat, b"invalid stat contents").unwrap();
    let invalid = observe().await.unwrap_err();
    assert_eq!(invalid.kind(), io::ErrorKind::InvalidData);
    assert_eq!(
        invalid.to_string(),
        format!("failed to parse /proc/{pid}/stat")
    );

    std::fs::remove_file(&stat).unwrap();
    std::fs::create_dir(&stat).unwrap();
    let unreadable = observe().await.unwrap_err();
    assert_eq!(unreadable.kind(), io::ErrorKind::IsADirectory);
    assert!(
        unreadable
            .to_string()
            .starts_with(&format!("failed to read /proc/{pid}/stat: "))
    );
}
