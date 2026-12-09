use super::phase_diagnostics::GatedResponse;
use super::*;
use std::future::{Future, poll_fn};
use std::sync::atomic::AtomicBool;
use std::task::Poll;
use tokio::sync::mpsc;

struct GatedHttpBatchServer {
    address: std::net::SocketAddr,
    requests: mpsc::Receiver<oneshot::Sender<Vec<u8>>>,
    cancel: CancellationToken,
    task: Option<JoinHandle<()>>,
}

impl GatedHttpBatchServer {
    async fn start(body: Vec<u8>) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let (request_tx, requests) = mpsc::channel(128);
        let cancel = CancellationToken::new();
        let stop = cancel.clone();
        let body = Arc::new(body);
        let task = tokio::spawn(async move {
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    biased;
                    () = stop.cancelled() => break,
                    accepted = listener.accept() => {
                        let (mut socket, _) = accepted.unwrap();
                        let requests = request_tx.clone();
                        let stop = stop.clone();
                        let body = Arc::clone(&body);
                        connections.spawn(async move {
                            loop {
                                let mut peek = [0u8; 1];
                                let ready = tokio::select! {
                                    biased;
                                    () = stop.cancelled() => return,
                                    read = socket.peek(&mut peek) => read,
                                };
                                match ready {
                                    Ok(0) | Err(_) => return,
                                    Ok(_) => {}
                                }
                                if read_http_request(&mut socket).await.is_err() {
                                    return;
                                }
                                let (tx, rx) = oneshot::channel();
                                if requests.send(tx).await.is_err() {
                                    return;
                                }
                                let response_body = tokio::select! {
                                    biased;
                                    () = stop.cancelled() => return,
                                    reply = rx => match reply {
                                        Ok(bytes) => bytes,
                                        Err(_) => (*body).clone(),
                                    },
                                };
                                let head = format!(
                                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: keep-alive\r\n\r\n",
                                    response_body.len()
                                );
                                if socket.write_all(head.as_bytes()).await.is_err()
                                    || socket.write_all(&response_body).await.is_err()
                                {
                                    return;
                                }
                            }
                        });
                    }
                }
            }
            connections.abort_all();
            while connections.join_next().await.is_some() {}
        });
        Self {
            address,
            requests,
            cancel,
            task: Some(task),
        }
    }

    fn url(&self, path: &str) -> String {
        format!("http://{}{path}", self.address)
    }

    async fn recv_n(&mut self, count: usize) -> Vec<oneshot::Sender<Vec<u8>>> {
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let reply = tokio::time::timeout(Duration::from_secs(5), self.requests.recv())
                .await
                .expect("expected gated HTTP request")
                .expect("gated server closed unexpectedly");
            out.push(reply);
        }
        out
    }

    async fn assert_no_pending_request(&mut self) {
        tokio::task::yield_now().await;
        assert!(
            self.requests.try_recv().is_err(),
            "unexpected HTTP request exceeded concurrency limit"
        );
    }

    async fn stop(mut self) {
        self.cancel.cancel();
        if let Some(task) = self.task.take() {
            join_raw_http_task(task, "gated batch server shutdown").await;
        }
    }
}

impl Drop for GatedHttpBatchServer {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(task) = &self.task {
            task.abort();
        }
    }
}

/// Deterministic `Connection: close` test server that emits an event only after
/// the Runner HTTP client finishes reading the body and closes the socket.
struct CloseSyncServer {
    address: std::net::SocketAddr,
    completed: mpsc::Receiver<()>,
    cancel: CancellationToken,
    task: Option<JoinHandle<()>>,
}

impl CloseSyncServer {
    async fn start(body: Vec<u8>) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let (done_tx, completed) = mpsc::channel(64);
        let cancel = CancellationToken::new();
        let stop = cancel.clone();
        let body = Arc::new(body);
        let task = tokio::spawn(async move {
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    biased;
                    () = stop.cancelled() => break,
                    accepted = listener.accept() => {
                        let (mut socket, _) = accepted.unwrap();
                        let done_tx = done_tx.clone();
                        let body = Arc::clone(&body);
                        connections.spawn(async move {
                            if read_http_request(&mut socket).await.is_err() {
                                return;
                            }
                            let head = format!(
                                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                                body.len()
                            );
                            if socket.write_all(head.as_bytes()).await.is_err()
                                || socket.write_all(&body).await.is_err()
                                || socket.flush().await.is_err()
                            {
                                return;
                            }
                            let mut eof = [0u8; 1];
                            let _ = socket.read(&mut eof).await;
                            let _ = done_tx.send(()).await;
                        });
                    }
                }
            }
            connections.abort_all();
            while connections.join_next().await.is_some() {}
        });
        Self {
            address,
            completed,
            cancel,
            task: Some(task),
        }
    }

    fn url(&self, path: &str) -> String {
        format!("http://{}{path}", self.address)
    }

    async fn wait_completed(&mut self, count: usize) {
        for _ in 0..count {
            tokio::time::timeout(Duration::from_secs(5), self.completed.recv())
                .await
                .expect("expected client socket close after body download")
                .expect("close sync server exited early");
        }
    }

    async fn stop(mut self) {
        self.cancel.cancel();
        if let Some(task) = self.task.take() {
            join_raw_http_task(task, "close sync server shutdown").await;
        }
    }
}

impl Drop for CloseSyncServer {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(task) = &self.task {
            task.abort();
        }
    }
}

#[tokio::test]
async fn small_archive_admission_bounds_per_run_runner_and_http_concurrency() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let body = tarball_bytes();
    let body_size = body.len() as u64;
    assert!(body_size <= FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES);

    let mut server = GatedHttpBatchServer::start(body.clone()).await;
    let admission = FreshArchiveDeliveryAdmission::new();
    let cancel = CancellationToken::new();

    // 1. Single run with 26 small cold entries admits 24, reports per-run once,
    //    and runs HTTP in bounded waves of FRESH_DELIVERY_HTTP_PER_RUN_LIMIT (12)
    //    before apply_rx is ever signaled.
    let mut plan_one = plan_from_entries(
        (0..FRESH_DELIVERY_SMALL_PER_RUN_LIMIT + 2)
            .map(|i| {
                storage_entry_with_archive_size(
                    format!("/home/user/small-a-{i}"),
                    server.url(&format!("/small-a-{i}.tar.gz")),
                    &format!("small-a-{i}"),
                    "v1",
                    Some(body_size),
                )
            })
            .collect(),
        Vec::new(),
        None,
    );
    let mut telemetry_one = new_telemetry();
    let mut delivery_one = prepare_fresh_archive_delivery(
        &mut plan_one,
        &home,
        &admission,
        &cancel,
        &mut telemetry_one,
        None,
    )
    .await
    .unwrap();
    assert_eq!(delivery_one.apply.len(), FRESH_DELIVERY_SMALL_PER_RUN_LIMIT);
    assert_eq!(delivery_one.regular_owned_count(), 0);
    assert_eq!(
        admission.permits.available_permits(),
        FRESH_DELIVERY_RUNNER_LIMIT
    );
    assert_eq!(
        admission.small_permits.available_permits(),
        FRESH_DELIVERY_SMALL_RUNNER_LIMIT - FRESH_DELIVERY_SMALL_PER_RUN_LIMIT
    );

    // Wave 1 saturates per-run HTTP concurrency (12), leaving runner-wide slots
    // available for concurrent runs.
    let wave1 = server.recv_n(FRESH_DELIVERY_HTTP_PER_RUN_LIMIT).await;
    server.assert_no_pending_request().await;
    assert_eq!(
        admission.http_permits.available_permits(),
        FRESH_DELIVERY_HTTP_RUNNER_LIMIT - FRESH_DELIVERY_HTTP_PER_RUN_LIMIT
    );

    // Release Wave 1 while delivery_one has NOT started population (apply_rx
    // still pending): Wave 2 must start immediately because HTTP permits drop
    // before apply_wait.
    for reply in wave1 {
        reply.send(body.clone()).unwrap();
    }
    let remaining = FRESH_DELIVERY_SMALL_PER_RUN_LIMIT - FRESH_DELIVERY_HTTP_PER_RUN_LIMIT;
    let wave2 = server.recv_n(remaining).await;
    for reply in wave2 {
        reply.send(body.clone()).unwrap();
    }

    // 2. Two more concurrent runs (24 + 24) exhaust FRESH_DELIVERY_SMALL_RUNNER_LIMIT (64):
    //    run 2 gets 24, run 3 gets 16 (64 - 48) and records runner-wide capacity.
    let make_plan = |prefix: &str, count: usize| {
        plan_from_entries(
            (0..count)
                .map(|i| {
                    storage_entry_with_archive_size(
                        format!("/home/user/{prefix}-{i}"),
                        server.url(&format!("/{prefix}-{i}.tar.gz")),
                        &format!("{prefix}-{i}"),
                        "v1",
                        Some(body_size),
                    )
                })
                .collect(),
            Vec::new(),
            None,
        )
    };
    let mut plan_two = make_plan("small-b", FRESH_DELIVERY_SMALL_PER_RUN_LIMIT);
    let mut plan_three = make_plan("small-c", FRESH_DELIVERY_SMALL_PER_RUN_LIMIT);
    let mut telemetry_two = new_telemetry();
    let mut telemetry_three = new_telemetry();
    let mut delivery_two = prepare_fresh_archive_delivery(
        &mut plan_two,
        &home,
        &admission,
        &cancel,
        &mut telemetry_two,
        None,
    )
    .await
    .unwrap();
    let mut delivery_three = prepare_fresh_archive_delivery(
        &mut plan_three,
        &home,
        &admission,
        &cancel,
        &mut telemetry_three,
        None,
    )
    .await
    .unwrap();
    assert_eq!(delivery_two.apply.len(), FRESH_DELIVERY_SMALL_PER_RUN_LIMIT);
    let expected_third = FRESH_DELIVERY_SMALL_RUNNER_LIMIT - 2 * FRESH_DELIVERY_SMALL_PER_RUN_LIMIT;
    assert_eq!(delivery_three.apply.len(), expected_third);
    assert_eq!(admission.small_permits.available_permits(), 0);
    assert_eq!(
        admission.permits.available_permits(),
        FRESH_DELIVERY_RUNNER_LIMIT
    );

    // Concurrent HTTP across runs 2 and 3 is capped at FRESH_DELIVERY_HTTP_RUNNER_LIMIT (16).
    let concurrent_wave = server.recv_n(FRESH_DELIVERY_HTTP_RUNNER_LIMIT).await;
    server.assert_no_pending_request().await;
    assert_eq!(admission.http_permits.available_permits(), 0);

    let ops_one = telemetry_one.pending_ops_snapshot();
    assert_eq!(
        ops_one
            .iter()
            .filter(|(action, _, err)| {
                action == STORAGE_CACHE_FRESH_DELIVERY_CAPACITY && err.as_deref() == Some("per-run")
            })
            .count(),
        1
    );
    let ops_three = telemetry_three.pending_ops_snapshot();
    assert!(ops_three.iter().any(|(action, _, err)| {
        action == STORAGE_CACHE_FRESH_DELIVERY_CAPACITY && err.as_deref() == Some("runner-wide")
    }));

    // Complete delivery_one to verify staging of all 24 admitted small archives
    // and passthrough of the 2 overflow archives.
    let sandbox_one = MockSandbox::new("small-24");
    let deferred = populate_cache_with_fresh_delivery(
        &mut plan_one,
        &sandbox_one,
        &home,
        &mut telemetry_one,
        Some(&mut delivery_one),
        None,
    )
    .await
    .unwrap();
    assert!(deferred.is_some());
    for i in 0..FRESH_DELIVERY_SMALL_PER_RUN_LIMIT {
        assert_eq!(
            storage_archive_url(&plan_one, i),
            Some(
                format!(
                    "file://{}",
                    guest_archive_path(&format!("small-a-{i}"), "v1")
                )
                .as_str()
            )
        );
    }
    for i in FRESH_DELIVERY_SMALL_PER_RUN_LIMIT..FRESH_DELIVERY_SMALL_PER_RUN_LIMIT + 2 {
        assert_eq!(
            storage_archive_url(&plan_one, i),
            Some(server.url(&format!("/small-a-{i}.tar.gz")).as_str())
        );
    }

    drop(concurrent_wave);
    cancel.cancel();
    delivery_one.cancel_and_drain(&mut telemetry_one).await;
    delivery_two.cancel_and_drain(&mut telemetry_two).await;
    delivery_three.cancel_and_drain(&mut telemetry_three).await;
    assert_eq!(
        admission.small_permits.available_permits(),
        FRESH_DELIVERY_SMALL_RUNNER_LIMIT
    );
    assert_eq!(
        admission.permits.available_permits(),
        FRESH_DELIVERY_RUNNER_LIMIT
    );
    assert_eq!(
        admission.http_permits.available_permits(),
        FRESH_DELIVERY_HTTP_RUNNER_LIMIT
    );
    server.stop().await;
    admission.shutdown().await;
}

#[tokio::test]
async fn small_archive_size_hint_mismatch_upgrades_or_fails_closed() {
    let actual = regular_tarball_bytes();
    assert!(actual.len() as u64 > FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES);
    assert!(actual.len() as u64 <= CACHE_MAX_SIZE);
    let small_hint = 4096u64;

    // Case 1: Upgrade succeeds non-blockingly from small permit to regular permit.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let server = MockServer::start_async().await;
        let get = server
            .mock_async(|when, then| {
                when.method(GET).path("/upgraded.tar.gz");
                then.status(200).body(actual.clone());
            })
            .await;
        let mut plan = fresh_storage_plan_with_archive_size(
            server.url("/upgraded.tar.gz"),
            "upgraded",
            "v1",
            small_hint,
        );
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let mut delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            None,
        )
        .await
        .unwrap();
        let sandbox = Arc::new(MockSandbox::new("upgrade-ok"));
        let gate = MockLifecycleGate::new();
        sandbox.set_write_file_lifecycle_gate(gate.clone());
        let task = tokio::spawn({
            let home = home.clone();
            let sandbox = Arc::clone(&sandbox);
            async move {
                let res = populate_cache_with_fresh_delivery(
                    &mut plan,
                    sandbox.as_ref(),
                    &home,
                    &mut telemetry,
                    Some(&mut delivery),
                    None,
                )
                .await;
                (res, delivery.regular_owned_count(), telemetry)
            }
        });
        gate.wait_entered(1, Duration::from_secs(5)).await.unwrap();
        // While staged write is blocked, small permit was released and regular permit is held.
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        assert_eq!(
            admission.permits.available_permits(),
            FRESH_DELIVERY_RUNNER_LIMIT - 1
        );
        gate.release_one();
        let (res, regular_count, _telemetry) = task.await.unwrap();
        res.unwrap();
        assert_eq!(regular_count, 1);
        get.assert_calls_async(1).await;
        assert_eq!(
            admission.permits.available_permits(),
            FRESH_DELIVERY_RUNNER_LIMIT
        );
        admission.shutdown().await;
    }

    // Case 2: Runner-wide regular permits exhausted -> fails closed with small-archive-oversized.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let server = MockServer::start_async().await;
        let get = server
            .mock_async(|when, then| {
                when.method(GET).path("/exhausted-runner.tar.gz");
                then.status(200).body(actual.clone());
            })
            .await;
        let mut plan = fresh_storage_plan_with_archive_size(
            server.url("/exhausted-runner.tar.gz"),
            "exhausted-runner",
            "v1",
            small_hint,
        );
        let admission = FreshArchiveDeliveryAdmission::new();
        let held_regular = Arc::clone(&admission.permits)
            .try_acquire_many_owned(FRESH_DELIVERY_RUNNER_LIMIT as u32)
            .unwrap();
        let mut telemetry = new_telemetry();
        let mut delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            None,
        )
        .await
        .unwrap();
        let sandbox = MockSandbox::new("upgrade-runner-exhausted");
        let err = populate_cache_with_fresh_delivery(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            Some(&mut delivery),
            None,
        )
        .await
        .err()
        .expect("oversized small archive must fail closed when regular permits are exhausted");
        assert!(
            err.to_string().contains("small-archive-oversized"),
            "got: {err}"
        );
        assert_eq!(delivery.regular_owned_count(), 0);
        assert!(sandbox.write_files_calls().is_empty());
        assert!(!home.storage_cache_dir("exhausted-runner", "v1").exists());
        get.assert_calls_async(1).await;
        drop(held_regular);
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        assert_eq!(
            admission.permits.available_permits(),
            FRESH_DELIVERY_RUNNER_LIMIT
        );
        admission.shutdown().await;
    }

    // Case 3: Per-run regular cap (4) already reached -> fails closed with small-archive-oversized.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let server = MockServer::start_async().await;
        let _get_regular = server
            .mock_async(|when, then| {
                when.method(GET).path_includes("/reg-");
                then.status(200).body(actual.clone());
            })
            .await;
        let _get_small = server
            .mock_async(|when, then| {
                when.method(GET).path("/sneaky-small.tar.gz");
                then.status(200).body(actual.clone());
            })
            .await;
        let mut entries: Vec<_> = (0..FRESH_DELIVERY_PER_RUN_LIMIT)
            .map(|i| {
                storage_entry_with_archive_size(
                    format!("/home/user/reg-{i}"),
                    server.url(format!("/reg-{i}.tar.gz")),
                    &format!("reg-{i}"),
                    "v1",
                    Some(actual.len() as u64),
                )
            })
            .collect();
        entries.push(storage_entry_with_archive_size(
            "/home/user/sneaky-small".into(),
            server.url("/sneaky-small.tar.gz"),
            "sneaky-small",
            "v1",
            Some(small_hint),
        ));
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let mut delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            None,
        )
        .await
        .unwrap();
        let sandbox = MockSandbox::new("upgrade-per-run-exhausted");
        let err = populate_cache_with_fresh_delivery(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            Some(&mut delivery),
            None,
        )
        .await
        .err()
        .expect("oversized small archive must fail closed when per-run regular cap is full");
        assert!(
            err.to_string().contains("small-archive-oversized"),
            "got: {err}"
        );
        assert_eq!(delivery.regular_owned_count(), FRESH_DELIVERY_PER_RUN_LIMIT);
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        assert_eq!(
            admission.permits.available_permits(),
            FRESH_DELIVERY_RUNNER_LIMIT
        );
        admission.shutdown().await;
    }
}

#[tokio::test]
async fn small_archive_chunked_overflow_fails_closed_at_exact_size() {
    for (expected_size, streamed_len, expected_reason) in [
        (4096u64, 4096usize + 512, "body-size-mismatch"),
        (
            FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES,
            FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES as usize + 512,
            "body-oversized",
        ),
    ] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let payload = vec![b'z'; streamed_len];
        let mut chunked =
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".to_vec();
        chunked.extend_from_slice(format!("{:x}\r\n", payload.len()).as_bytes());
        chunked.extend_from_slice(&payload);
        chunked.extend_from_slice(b"\r\n0\r\n\r\n");

        let server = RawHttpTestServer::spawn(vec![RawHttpAction::Respond(chunked)]).await;
        let mut plan = fresh_storage_plan_with_archive_size(
            format!("{}/chunked.tar.gz", server.url()),
            "chunked-small",
            "v1",
            expected_size,
        );
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let mut delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            None,
        )
        .await
        .unwrap();
        let sandbox = MockSandbox::new("chunked-overflow");
        let err = populate_cache_with_fresh_delivery(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            Some(&mut delivery),
            None,
        )
        .await
        .err()
        .expect("chunked overflow must fail closed");
        assert!(
            err.to_string().contains(expected_reason),
            "expected {expected_reason}, got: {err}"
        );
        assert!(sandbox.write_files_calls().is_empty());
        assert!(!home.storage_cache_dir("chunked-small", "v1").exists());
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        let _ = server.assert_finished_with_requests().await;
        admission.shutdown().await;
    }
}

#[tokio::test]
async fn blank_small_fresh_preserves_warm_inline_overlap_and_combined_late_inline() {
    let warm_bytes = tarball_with_contents(b"warm blank archive payload\n");
    let small_bytes = tarball_with_contents(b"small fresh skill payload\n");
    assert!(small_bytes.len() as u64 <= FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES);

    // 1. Delayed HTTP: 4 and 16 small fresh archives do not starve warm reads;
    //    Blank starts early archive_readiness with warm inlined and zero warm WriteFiles.
    for small_count in [4usize, 16usize] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        write_cached_archive(&home, "warm-base", "v1", &warm_bytes);

        let mut gated = Vec::new();
        let mut entries = vec![storage_entry_with_archive_size(
            "/home/user/warm-base".into(),
            "https://example.invalid/warm-base.tar.gz".into(),
            "warm-base",
            "v1",
            Some(warm_bytes.len() as u64),
        )];
        for i in 0..small_count {
            let server = GatedResponse::start(small_bytes.clone()).await;
            entries.push(storage_entry_with_archive_size(
                format!("/home/user/skill-{i}"),
                server.url.clone(),
                &format!("skill-{i}"),
                "v1",
                Some(small_bytes.len() as u64),
            ));
            gated.push(server);
        }
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            Some(&cache),
        )
        .await
        .unwrap();
        assert_eq!(delivery.apply.len(), small_count);
        assert_eq!(delivery.regular_owned_count(), 0);

        // First wave reaches the HTTP server immediately; hold all bodies so
        // HTTP remains in flight while Blank populates warm archives.
        let wave1 = small_count.min(FRESH_DELIVERY_HTTP_PER_RUN_LIMIT);
        let mut held_bodies = Vec::new();
        let mut servers = Vec::new();
        for server in gated.drain(..wave1) {
            tokio::time::timeout(Duration::from_secs(5), server.requested)
                .await
                .unwrap()
                .unwrap();
            server.headers.send(()).unwrap();
            held_bodies.push(server.body);
            servers.push(server.task);
        }

        let sandbox = Arc::new(MockSandbox::new("blank-small-overlap"));
        let (send, receive) = oneshot::channel();
        let application = GuestApplication::new(
            send,
            temp.path().join("runtime"),
            "blank-small-overlap".into(),
            Duration::from_secs(300),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
        .with_blank_startup();
        let task = tokio::spawn({
            let home = home.clone();
            let sandbox = Arc::clone(&sandbox);
            async move {
                let mut prepared = PreparedStorage { plan, delivery };
                let res = populate_cache_for_guest(
                    &mut prepared,
                    sandbox.as_ref(),
                    &home,
                    &mut telemetry,
                    &cache,
                    application,
                )
                .await;
                cache.shutdown().await;
                res
            }
        });

        // Early Guest handoff MUST arrive while all small HTTP bodies are still held.
        let input = tokio::time::timeout(Duration::from_secs(5), receive)
            .await
            .expect("warm archives must hand off early without waiting for small HTTP bodies")
            .unwrap();
        let readiness = input
            .initial
            .manifest
            .archive_readiness
            .as_ref()
            .expect("early archive_readiness expected");
        assert_eq!(readiness.sources.len(), small_count);
        assert!(
            sandbox.write_files_calls().is_empty(),
            "warm archives must be inlined, not written via WriteFiles"
        );
        let warm_path = guest_archive_path("warm-base", "v1");
        assert_eq!(
            input.pending_archives.inline_source_bytes(&warm_path),
            Some(warm_bytes.as_slice())
        );

        // Release Wave 1, then Wave 2 (if small_count > 12).
        for body in held_bodies {
            body.send(()).unwrap();
        }
        for server in gated {
            tokio::time::timeout(Duration::from_secs(5), server.requested)
                .await
                .unwrap()
                .unwrap();
            server.headers.send(()).unwrap();
            server.body.send(()).unwrap();
            servers.push(server.task);
        }

        let res = tokio::time::timeout(Duration::from_secs(5), task)
            .await
            .unwrap()
            .unwrap();
        drop(res.unwrap());
        let staged_paths: HashSet<_> = sandbox
            .write_files_calls()
            .into_iter()
            .flat_map(|c| c.files.into_iter().map(|f| f.path))
            .collect();
        assert!(!staged_paths.contains(&warm_path));
        assert_eq!(staged_paths.len(), small_count);
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        for server in servers {
            server.finish().await;
        }
        admission.shutdown().await;
    }

    // 2. Fast/already-completed HTTP: Blank skips check_only RPC and inlines
    //    warm + all 4 small fresh archives together in one PendingGuestArchives.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        write_cached_archive(&home, "warm-fast", "v1", &warm_bytes);
        let mut server = CloseSyncServer::start(small_bytes.clone()).await;
        let mut entries = vec![storage_entry_with_archive_size(
            "/home/user/warm-fast".into(),
            "https://example.invalid/warm-fast.tar.gz".into(),
            "warm-fast",
            "v1",
            Some(warm_bytes.len() as u64),
        )];
        for i in 0..4 {
            entries.push(storage_entry_with_archive_size(
                format!("/home/user/fast-{i}"),
                server.url(&format!("/fast-{i}.tar.gz")),
                &format!("fast-{i}"),
                "v1",
                Some(small_bytes.len() as u64),
            ));
        }
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            Some(&cache),
        )
        .await
        .unwrap();
        // Wait for all 4 HTTP fetch tasks to exit fetch_fresh_archive and
        // release http_permits (parked on apply_rx, simulating boot overlap).
        server.wait_completed(4).await;
        tokio::time::timeout(Duration::from_secs(5), admission.wait_http_idle_for_test())
            .await
            .expect("HTTP fetches must release permits before apply_wait");

        let sandbox = MockSandbox::new("blank-fast-combined-inline");
        let (send, receive) = oneshot::channel();
        let application = GuestApplication::new(
            send,
            temp.path().join("runtime"),
            "blank-fast-combined-inline".into(),
            Duration::from_secs(300),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
        .with_blank_startup();
        let mut prepared = PreparedStorage { plan, delivery };
        populate_cache_for_guest(
            &mut prepared,
            &sandbox,
            &home,
            &mut telemetry,
            &cache,
            application,
        )
        .await
        .unwrap();

        let input = receive.await.unwrap();
        assert!(input.initial.manifest.archive_readiness.is_none());
        assert!(sandbox.storage_manifest_calls().is_empty());
        assert!(sandbox.write_files_calls().is_empty());
        assert_eq!(input.pending_archives.source_count(), 5);
        assert_eq!(input.pending_archives.fresh_source_count(), 4);
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT - 4
        );
        input
            .pending_archives
            .finish_without_staging(&mut telemetry);
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        server.stop().await;
        cache.shutdown().await;
        admission.shutdown().await;
    }

    // 3. Combined warm + fresh > 15 MiB on late Blank handoff: warm stays
    //    inlined while only overflowing fresh archives are staged to disk.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        let mut warm_half = tarball_with_contents(b"large warm half\n");
        warm_half.resize(7 * 1024 * 1024 + 256 * 1024, 0);
        let mut med_fresh = tarball_with_contents(b"medium fresh\n");
        med_fresh.resize(1024 * 1024, 0);
        assert!(warm_half.len() as u64 <= CACHE_MAX_SIZE);
        assert!(warm_half.len() * 2 <= GUEST_STAGE_BATCH_MAX_BYTES);
        assert!(warm_half.len() * 2 + med_fresh.len() > GUEST_STAGE_BATCH_MAX_BYTES);
        write_cached_archive(&home, "warm-7m-a", "v1", &warm_half);
        write_cached_archive(&home, "warm-7m-b", "v1", &warm_half);

        let mut server = CloseSyncServer::start(med_fresh.clone()).await;
        let mut plan = plan_from_entries(
            vec![
                storage_entry_with_archive_size(
                    "/home/user/warm-7m-a".into(),
                    "https://example.invalid/warm-7m-a.tar.gz".into(),
                    "warm-7m-a",
                    "v1",
                    Some(warm_half.len() as u64),
                ),
                storage_entry_with_archive_size(
                    "/home/user/warm-7m-b".into(),
                    "https://example.invalid/warm-7m-b.tar.gz".into(),
                    "warm-7m-b",
                    "v1",
                    Some(warm_half.len() as u64),
                ),
                storage_entry_with_archive_size(
                    "/home/user/fresh-1m".into(),
                    server.url("/fresh-1m.tar.gz"),
                    "fresh-1m",
                    "v1",
                    Some(med_fresh.len() as u64),
                ),
            ],
            Vec::new(),
            None,
        );
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            Some(&cache),
        )
        .await
        .unwrap();
        server.wait_completed(1).await;
        tokio::time::timeout(Duration::from_secs(5), admission.wait_http_idle_for_test())
            .await
            .expect("HTTP fetch must release permit before apply_wait");

        let sandbox = MockSandbox::new("blank-warm-inline-fresh-stage");
        let (send, receive) = oneshot::channel();
        let application = GuestApplication::new(
            send,
            temp.path().join("runtime"),
            "blank-warm-inline-fresh-stage".into(),
            Duration::from_secs(300),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
        .with_blank_startup();
        let mut prepared = PreparedStorage { plan, delivery };
        populate_cache_for_guest(
            &mut prepared,
            &sandbox,
            &home,
            &mut telemetry,
            &cache,
            application,
        )
        .await
        .unwrap();

        let input = receive.await.unwrap();
        let warm_a_path = guest_archive_path("warm-7m-a", "v1");
        let warm_b_path = guest_archive_path("warm-7m-b", "v1");
        let fresh_path = guest_archive_path("fresh-1m", "v1");
        assert_eq!(input.pending_archives.source_count(), 2);
        assert_eq!(input.pending_archives.fresh_source_count(), 0);
        assert_eq!(
            input.pending_archives.inline_source_bytes(&warm_a_path),
            Some(warm_half.as_slice())
        );
        assert_eq!(
            input.pending_archives.inline_source_bytes(&warm_b_path),
            Some(warm_half.as_slice())
        );
        let staged_paths: Vec<_> = sandbox
            .write_files_calls()
            .into_iter()
            .flat_map(|c| c.files.into_iter().map(|f| f.path))
            .collect();
        assert_eq!(staged_paths, vec![fresh_path]);
        input
            .pending_archives
            .finish_without_staging(&mut telemetry);
        let ops = telemetry.pending_ops_snapshot();
        assert_op_count(&ops, STORAGE_CACHE_STAGE_TOTAL, 1);
        server.stop().await;
        cache.shutdown().await;
        admission.shutdown().await;
    }
}

#[tokio::test]
async fn blank_over_limit_warm_keeps_early_archive_readiness_overlap() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());

    let mut chunk = tarball_with_contents(b"over-limit warm chunk\n");
    chunk.resize(8 * 1024 * 1024, 0);
    assert!(chunk.len() * 2 > GUEST_STAGE_BATCH_MAX_BYTES);
    write_cached_archive(&home, "warm-a", "v1", &chunk);
    write_cached_archive(&home, "warm-b", "v1", &chunk);

    let fresh_bytes = tarball_with_contents(b"delayed fresh\n");
    let server = GatedResponse::start(fresh_bytes.clone()).await;
    let mut plan = plan_from_entries(
        vec![
            storage_entry_with_archive_size(
                "/home/user/warm-a".into(),
                "https://example.invalid/warm-a.tar.gz".into(),
                "warm-a",
                "v1",
                Some(chunk.len() as u64),
            ),
            storage_entry_with_archive_size(
                "/home/user/warm-b".into(),
                "https://example.invalid/warm-b.tar.gz".into(),
                "warm-b",
                "v1",
                Some(chunk.len() as u64),
            ),
            storage_entry_with_archive_size(
                "/home/user/delayed-fresh".into(),
                server.url.clone(),
                "delayed-fresh",
                "v1",
                Some(fresh_bytes.len() as u64),
            ),
        ],
        Vec::new(),
        None,
    );
    let admission = FreshArchiveDeliveryAdmission::new();
    let mut telemetry = new_telemetry();
    let delivery = prepare_fresh_archive_delivery(
        &mut plan,
        &home,
        &admission,
        &CancellationToken::new(),
        &mut telemetry,
        Some(&cache),
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(5), server.requested)
        .await
        .unwrap()
        .unwrap();
    server.headers.send(()).unwrap();

    let sandbox = Arc::new(MockSandbox::new("over-limit-warm-overlap"));
    let (send, receive) = oneshot::channel();
    let application = GuestApplication::new(
        send,
        temp.path().join("runtime"),
        "over-limit-warm-overlap".into(),
        Duration::from_secs(300),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap()
    .with_blank_startup();
    let task = tokio::spawn({
        let home = home.clone();
        let sandbox = Arc::clone(&sandbox);
        async move {
            let mut prepared = PreparedStorage { plan, delivery };
            let res = populate_cache_for_guest(
                &mut prepared,
                sandbox.as_ref(),
                &home,
                &mut telemetry,
                &cache,
                application,
            )
            .await;
            cache.shutdown().await;
            res
        }
    });

    // Even with >15 MiB warm archives, early archive_readiness handoff MUST
    // happen while the fresh HTTP body is still held.
    let input = tokio::time::timeout(Duration::from_secs(5), receive)
        .await
        .expect(">15 MiB warm must preserve early archive_readiness overlap")
        .unwrap();
    assert!(input.initial.manifest.archive_readiness.is_some());
    assert!(input.pending_archives.is_empty());
    assert!(!sandbox.write_files_calls().is_empty());

    server.body.send(()).unwrap();
    task.await.unwrap().unwrap();
    server.task.finish().await;
    admission.shutdown().await;
}

#[tokio::test]
async fn shutdown_waits_for_retained_small_permits_and_closes_both_tiers() {
    let admission = FreshArchiveDeliveryAdmission::new();
    let small_permit = admission.try_reserve_small(1).unwrap();
    assert_eq!(
        admission.small_permits.available_permits(),
        FRESH_DELIVERY_SMALL_RUNNER_LIMIT - 1
    );

    let mut shutdown = Box::pin(admission.shutdown());
    poll_fn(|cx| {
        assert!(shutdown.as_mut().poll(cx).is_pending());
        Poll::Ready(())
    })
    .await;
    assert!(admission.is_closed_for_test());
    assert!(matches!(
        admission.try_reserve(1),
        Err(TryAcquireError::Closed)
    ));
    assert!(matches!(
        admission.try_reserve_small(1),
        Err(TryAcquireError::Closed)
    ));

    drop(small_permit);
    tokio::time::timeout(Duration::from_secs(5), shutdown)
        .await
        .expect("shutdown must wait for retained small permit");
}

#[tokio::test]
async fn small_archive_suffix_expansion_admits_complete_bounded_suffix_past_scan_limit() {
    let warm_bytes = tarball_bytes();
    let small_bytes = tarball_with_contents(b"suffix small skill\n");
    assert!(small_bytes.len() as u64 <= FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES);

    for (suffix_count, expect_admitted) in [
        (6usize, true),
        (FRESH_DELIVERY_SMALL_PER_RUN_LIMIT + 1, false),
    ] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let server = MockServer::start_async().await;
        let get_suffix = server
            .mock_async(|when, then| {
                when.method(GET).path_includes("/suffix-");
                then.status(200).body(small_bytes.clone());
            })
            .await;

        let mut entries = Vec::with_capacity(FRESH_DELIVERY_SCAN_LIMIT + suffix_count);
        for i in 0..FRESH_DELIVERY_SCAN_LIMIT {
            let name = format!("warm-prefix-{i}");
            write_cached_archive(&home, &name, "v1", &warm_bytes);
            entries.push(storage_entry_with_archive_size(
                format!("/home/user/{name}"),
                format!("https://example.invalid/{name}.tar.gz"),
                &name,
                "v1",
                Some(warm_bytes.len() as u64),
            ));
        }
        for i in 0..suffix_count {
            let name = format!("suffix-small-{i}");
            entries.push(storage_entry_with_archive_size(
                format!("/home/user/{name}"),
                server.url(format!("/suffix-{i}.tar.gz")),
                &name,
                "v1",
                Some(small_bytes.len() as u64),
            ));
        }

        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let admission = FreshArchiveDeliveryAdmission::new();
        let mut telemetry = new_telemetry();
        let mut delivery = prepare_fresh_archive_delivery(
            &mut plan,
            &home,
            &admission,
            &CancellationToken::new(),
            &mut telemetry,
            None,
        )
        .await
        .unwrap();

        if expect_admitted {
            assert_eq!(delivery.apply.len(), suffix_count);
            assert_eq!(delivery.regular_owned_count(), 0);
            let sandbox = MockSandbox::new("suffix-small-ok");
            populate_cache_with_fresh_delivery(
                &mut plan,
                &sandbox,
                &home,
                &mut telemetry,
                Some(&mut delivery),
                None,
            )
            .await
            .unwrap();
            get_suffix.assert_calls_async(suffix_count).await;
            for i in 0..suffix_count {
                let idx = FRESH_DELIVERY_SCAN_LIMIT + i;
                assert_eq!(
                    storage_archive_url(&plan, idx),
                    Some(
                        format!(
                            "file://{}",
                            guest_archive_path(&format!("suffix-small-{i}"), "v1")
                        )
                        .as_str()
                    )
                );
            }
        } else {
            assert!(delivery.apply.is_empty());
            get_suffix.assert_calls_async(0).await;
            let ops = telemetry.pending_ops_snapshot();
            assert!(ops.iter().any(|(action, _, err)| {
                action == STORAGE_CACHE_FRESH_DELIVERY_CAPACITY && err.as_deref() == Some("per-run")
            }));
            delivery.cancel_and_drain(&mut telemetry).await;
        }
        assert_eq!(
            admission.small_permits.available_permits(),
            FRESH_DELIVERY_SMALL_RUNNER_LIMIT
        );
        admission.shutdown().await;
    }
}

#[tokio::test]
async fn blank_saturated_regular_fresh_retains_single_batch_warm_inline() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let warm_bytes = tarball_with_contents(b"warm archive retained after saturated regular\n");
    let regular_bytes = regular_tarball_bytes();
    write_cached_archive(&home, "warm-late", "v1", &warm_bytes);

    let mut server = CloseSyncServer::start(regular_bytes.clone()).await;
    let mut entries = vec![storage_entry_with_archive_size(
        "/home/user/warm-late".into(),
        "https://example.invalid/warm-late.tar.gz".into(),
        "warm-late",
        "v1",
        Some(warm_bytes.len() as u64),
    )];
    for i in 0..FRESH_DELIVERY_PER_RUN_LIMIT {
        entries.push(storage_entry_with_archive_size(
            format!("/home/user/reg-{i}"),
            server.url(&format!("/reg-{i}.tar.gz")),
            &format!("reg-{i}"),
            "v1",
            Some(regular_bytes.len() as u64),
        ));
    }

    let mut plan = plan_from_entries(entries, Vec::new(), None);
    let admission = FreshArchiveDeliveryAdmission::new();
    let mut telemetry = new_telemetry();
    let delivery = prepare_fresh_archive_delivery(
        &mut plan,
        &home,
        &admission,
        &CancellationToken::new(),
        &mut telemetry,
        Some(&cache),
    )
    .await
    .unwrap();
    assert_eq!(delivery.regular_owned_count(), FRESH_DELIVERY_PER_RUN_LIMIT);
    server.wait_completed(FRESH_DELIVERY_PER_RUN_LIMIT).await;
    tokio::time::timeout(Duration::from_secs(5), admission.wait_http_idle_for_test())
        .await
        .expect("HTTP fetches must release permits before apply_wait");

    let sandbox = MockSandbox::new("blank-saturated-regular-warm-inline");
    let (send, receive) = oneshot::channel();
    let application = GuestApplication::new(
        send,
        temp.path().join("runtime"),
        "blank-saturated-regular-warm-inline".into(),
        Duration::from_secs(300),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap()
    .with_blank_startup();
    let mut prepared = PreparedStorage { plan, delivery };
    populate_cache_for_guest(
        &mut prepared,
        &sandbox,
        &home,
        &mut telemetry,
        &cache,
        application,
    )
    .await
    .unwrap();

    let input = receive.await.unwrap();
    let warm_path = guest_archive_path("warm-late", "v1");
    assert!(input.initial.manifest.archive_readiness.is_none());
    assert_eq!(input.pending_archives.source_count(), 1);
    assert_eq!(input.pending_archives.fresh_source_count(), 0);
    assert_eq!(
        input.pending_archives.inline_source_bytes(&warm_path),
        Some(warm_bytes.as_slice())
    );
    let staged_paths: HashSet<_> = sandbox
        .write_files_calls()
        .into_iter()
        .flat_map(|c| c.files.into_iter().map(|f| f.path))
        .collect();
    assert!(!staged_paths.contains(&warm_path));
    assert_eq!(staged_paths.len(), FRESH_DELIVERY_PER_RUN_LIMIT);
    input
        .pending_archives
        .finish_without_staging(&mut telemetry);
    let ops = telemetry.pending_ops_snapshot();
    assert_op_count(&ops, STORAGE_CACHE_STAGE_TOTAL, 1);
    assert_eq!(
        admission.permits.available_permits(),
        FRESH_DELIVERY_RUNNER_LIMIT
    );
    server.stop().await;
    cache.shutdown().await;
    admission.shutdown().await;
}
