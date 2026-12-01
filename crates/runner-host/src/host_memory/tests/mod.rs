use super::*;

#[test]
fn exact_units_checked_bytes_and_zero() {
    assert_eq!(
        parse_available_bytes(b"MemTotal: 1234 kB\nMemAvailable: 42 kB\n"),
        Ok(43008)
    );
    assert_eq!(parse_available_bytes(b"MemAvailable:\t0 kB\n"), Ok(0));
    assert_eq!(
        parse_available_bytes(b"MemAvailable: 1 kB\nMemAvailable: 2 kB\n"),
        Err(HostMemoryUnknown::Duplicate)
    );
    assert_eq!(
        parse_available_bytes(b"MemAvailableX: 42 kB\n"),
        Err(HostMemoryUnknown::Missing)
    );
}

#[test]
fn malformed_missing_and_overflow_are_unknown() {
    for input in [
        "MemAvailable:",
        "MemAvailable: 1",
        "MemAvailable: -1 kB",
        "MemAvailable: +1 kB",
        "MemAvailable: 1 MB",
        "MemAvailable: 1 kB extra",
        "MemAvailable: 1.0 kB",
    ] {
        assert_eq!(
            parse_available_bytes(input.as_bytes()),
            Err(HostMemoryUnknown::Malformed),
            "{input}"
        );
    }
    for input in [
        "MemAvailable: 18446744073709551616 kB",
        "MemAvailable: 18014398509481984 kB",
    ] {
        assert_eq!(
            parse_available_bytes(input.as_bytes()),
            Err(HostMemoryUnknown::Overflow)
        );
    }
    assert_eq!(
        parse_available_bytes(b"MemTotal: 1 kB\n"),
        Err(HostMemoryUnknown::Missing)
    );
    assert_eq!(
        parse_available_bytes(&[255]),
        Err(HostMemoryUnknown::Malformed)
    );
    assert_eq!(
        parse_available_bytes(&vec![b' '; MAX_MEMINFO_BYTES + 1]),
        Err(HostMemoryUnknown::Oversized)
    );
}

#[tokio::test]
async fn real_file_failure_replaces_success() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("meminfo");
    tokio::fs::write(&path, "MemAvailable: 42 kB\n")
        .await
        .unwrap();
    let valid = HostMemoryObservation::read_at(&path).await;
    assert_eq!(
        valid.available_bytes_at(Instant::now(), Duration::from_secs(1)),
        Ok(43008)
    );
    tokio::fs::remove_file(&path).await.unwrap();
    let failed = HostMemoryObservation::read_at(&path).await;
    assert_eq!(
        failed.available_bytes_at(Instant::now(), Duration::from_secs(1)),
        Err(HostMemoryUnknown::ReadFailed(ErrorKind::NotFound))
    );
}

#[cfg(target_os = "linux")]
#[tokio::test(start_paused = true)]
async fn read_at_counts_pending_io_toward_sample_age() {
    use std::io::{Write as _, pipe};
    use std::os::fd::AsRawFd as _;
    use std::pin::pin;

    let (reader, mut writer) = pipe().unwrap();
    let path = Path::new("/proc/self/fd").join(reader.as_raw_fd().to_string());
    let mut read = pin!(HostMemoryObservation::read_at(&path));

    // Start the read with the pipe still empty and keep it open across the clock advance.
    assert!(futures_util::poll!(read.as_mut()).is_pending());
    let elapsed = Duration::from_secs(3);
    tokio::time::advance(elapsed).await;
    writer.write_all(b"MemAvailable: 42 kB\n").unwrap();
    drop(writer);
    let sample = read.await;

    let now = Instant::now();
    assert_eq!(
        sample.available_bytes_at(now, elapsed + Duration::from_millis(1)),
        Ok(42 * 1024)
    );
    assert_eq!(
        sample.available_bytes_at(now, elapsed),
        Err(HostMemoryUnknown::Stale)
    );
    assert_eq!(sample.read_duration(), elapsed);
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn oversized_read_leaves_bytes_after_the_limit_unread() {
    use std::os::fd::AsRawFd;
    use tokio::io::AsyncWriteExt;

    let (mut sender, mut receiver) = tokio::net::unix::pipe::pipe().unwrap();
    // Reopening the pipe through procfs reads from the same queue.
    let path = format!("/proc/self/fd/{}", receiver.as_raw_fd());
    let marker = b"!";
    let send = async move {
        sender
            .write_all(&vec![b' '; MAX_MEMINFO_BYTES + 1])
            .await
            .unwrap();
        sender.write_all(marker).await.unwrap();
    };
    let read = async {
        let observation = HostMemoryObservation::read_at(Path::new(&path)).await;
        let mut remaining = Vec::new();
        receiver.read_to_end(&mut remaining).await.unwrap();
        (observation, remaining)
    };
    let ((), (observation, remaining)) = tokio::join!(send, read);

    assert_eq!(
        observation.available_bytes_at(Instant::now(), Duration::from_secs(1)),
        Err(HostMemoryUnknown::Oversized)
    );
    assert_eq!(remaining.as_slice(), marker, "bytes left in the pipe");
}

#[tokio::test(start_paused = true)]
async fn freshness_includes_read_latency_and_never_renews_at_completion() {
    let started_at = Instant::now();
    let sample = HostMemoryObservation {
        started_at,
        read_duration: Duration::from_secs(3),
        available_bytes: Ok(0),
    };
    assert_eq!(
        sample.available_bytes_at(started_at + Duration::from_secs(2), Duration::from_secs(4)),
        Err(HostMemoryUnknown::InvalidTiming)
    );
    tokio::time::advance(Duration::from_secs(3)).await;
    assert_eq!(
        sample.available_bytes_at(Instant::now(), Duration::from_secs(4)),
        Ok(0)
    );
    tokio::time::advance(Duration::from_secs(1)).await;
    assert_eq!(
        sample.available_bytes_at(Instant::now(), Duration::from_secs(4)),
        Err(HostMemoryUnknown::Stale)
    );
    assert_eq!(
        sample.available_bytes_at(started_at - Duration::from_secs(1), Duration::from_secs(4)),
        Err(HostMemoryUnknown::InvalidTiming)
    );
    assert_eq!(
        sample.available_bytes_at(Instant::now(), Duration::ZERO),
        Err(HostMemoryUnknown::Stale)
    );
}
