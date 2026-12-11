use super::*;

const BYTE_LIMIT: usize = 15 * 1024 * 1024;

fn byte_boundary_archives(combined_bytes: usize) -> Vec<Vec<u8>> {
    [BYTE_LIMIT / 2, combined_bytes - BYTE_LIMIT / 2]
        .into_iter()
        .enumerate()
        .map(|(index, size)| {
            let mut body = tarball_with_contents(format!("archive {index}\n").as_bytes());
            // Pad the gzip stream so the opaque archive transfer hits the exact
            // byte boundary without relying on compression ratios.
            body.resize(size, 0);
            body
        })
        .collect()
}

fn assert_staged_batches(
    sandbox: &MockSandbox,
    plan: &StoragePlan,
    bodies: &[Vec<u8>],
    expected_batch_sizes: &[usize],
    telemetry: &JobTelemetry,
) {
    let mut expected = bodies
        .iter()
        .enumerate()
        .map(|(index, body)| (guest_archive_path(&format!("batch-{index}"), "v1"), body))
        .collect::<HashMap<_, _>>();
    let batches = sandbox.write_files_calls();
    let observations = telemetry.pending_stage_write_payloads();
    assert_eq!(observations.len(), batches.len());
    for (op, batch) in observations.iter().zip(&batches) {
        assert_eq!(op["action_type"], STORAGE_CACHE_STAGE_BATCH_WRITE);
        assert_eq!(op["success"], true);
        let observation = &op["storage_stage_write"];
        assert_eq!(observation["file_count"], batch.files.len());
        assert_eq!(
            observation["content_bytes"],
            batch.files.iter().map(|f| f.content.len()).sum::<usize>()
        );
        assert_eq!(observation["host_timing"], "unavailable");
        assert!(observation["lock_wait_us"].is_u64());
        assert_eq!(observation.as_object().unwrap().len(), 4);
    }
    assert_eq!(
        batches
            .iter()
            .map(|batch| batch.files.len())
            .collect::<Vec<_>>(),
        expected_batch_sizes
    );
    for batch in batches {
        assert!(!batch.files.is_empty());
        assert!(batch.files.len() <= 64);
        assert!(
            batch
                .files
                .iter()
                .map(|file| file.content.len())
                .sum::<usize>()
                <= BYTE_LIMIT
        );
        for file in batch.files {
            let body = expected
                .remove(&file.path)
                .expect("each archive must be staged exactly once");
            assert_eq!(&file.content, body);
        }
    }
    assert!(expected.is_empty(), "every archive must reach the guest");
    for index in 0..bodies.len() {
        let source = format!(
            "file://{}",
            guest_archive_path(&format!("batch-{index}"), "v1")
        );
        assert_eq!(storage_archive_url(plan, index), Some(source.as_str()));
    }
}

#[tokio::test]
async fn warm_batches_split_at_the_file_limit() {
    for (count, expected_batch_sizes) in [(63, vec![63]), (64, vec![64]), (65, vec![64, 1])] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let sandbox = MockSandbox::new("warm-file-boundary");
        let mut telemetry = new_telemetry();
        let bodies = vec![tarball_bytes(); count];
        let entries = bodies
            .iter()
            .enumerate()
            .map(|(index, body)| {
                let name = format!("batch-{index}");
                write_cached_archive(&home, &name, "v1", body);
                storage_entry(
                    format!("/mnt/batch-{index}"),
                    format!("https://r2.example.com/{index}.tar.gz"),
                    &name,
                    "v1",
                )
            })
            .collect();
        let mut plan = plan_from_entries(entries, Vec::new(), None);

        assert!(
            populate_cache_with_fresh_delivery(
                &mut plan,
                &sandbox,
                &home,
                &mut telemetry,
                None,
                None,
            )
            .await
            .unwrap()
            .is_none()
        );

        assert_staged_batches(&sandbox, &plan, &bodies, &expected_batch_sizes, &telemetry);
        let ops = telemetry.pending_ops_snapshot();
        assert_op_count(
            &ops,
            STORAGE_CACHE_STAGE_BATCH_WRITE,
            expected_batch_sizes.len(),
        );
        assert_op_count(&ops, "storage_cache_hit", count);
    }
}

#[tokio::test]
async fn warm_batches_preserve_exact_byte_boundaries() {
    for combined_bytes in [BYTE_LIMIT - 1, BYTE_LIMIT, BYTE_LIMIT + 1] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let sandbox = MockSandbox::new("warm-byte-boundary");
        let mut telemetry = new_telemetry();
        let bodies = byte_boundary_archives(combined_bytes);
        let entries = bodies
            .iter()
            .enumerate()
            .map(|(index, body)| {
                let name = format!("batch-{index}");
                write_cached_archive(&home, &name, "v1", body);
                storage_entry(
                    format!("/mnt/batch-{index}"),
                    format!("https://r2.example.com/{index}.tar.gz"),
                    &name,
                    "v1",
                )
            })
            .collect();
        let mut plan = plan_from_entries(entries, Vec::new(), None);

        assert!(
            populate_cache_with_fresh_delivery(
                &mut plan,
                &sandbox,
                &home,
                &mut telemetry,
                None,
                None,
            )
            .await
            .unwrap()
            .is_none()
        );

        let expected_batch_sizes = if combined_bytes > BYTE_LIMIT {
            vec![1, 1]
        } else {
            vec![2]
        };
        assert_staged_batches(&sandbox, &plan, &bodies, &expected_batch_sizes, &telemetry);
        let ops = telemetry.pending_ops_snapshot();
        assert_op_count(
            &ops,
            STORAGE_CACHE_STAGE_BATCH_WRITE,
            expected_batch_sizes.len(),
        );
        assert_op_count(&ops, "storage_cache_hit", bodies.len());
    }
}

#[tokio::test]
async fn fresh_batches_preserve_exact_byte_boundaries() {
    for combined_bytes in [BYTE_LIMIT - 1, BYTE_LIMIT, BYTE_LIMIT + 1] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let server = MockServer::start_async().await;
        let sandbox = MockSandbox::new("fresh-byte-boundary");
        let bodies = byte_boundary_archives(combined_bytes);
        let mut gets = Vec::new();
        let mut entries = Vec::new();
        for (index, body) in bodies.iter().enumerate() {
            let path = format!("/batch-{index}.tar.gz");
            gets.push(
                server
                    .mock_async(|when, then| {
                        when.method(GET).path(&path).header_missing("range");
                        then.status(200).body(body.clone());
                    })
                    .await,
            );
            entries.push(storage_entry_with_archive_size(
                format!("/mnt/batch-{index}"),
                server.url(&path),
                &format!("batch-{index}"),
                "v1",
                Some(body.len() as u64),
            ));
        }
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let mut telemetry = new_telemetry();
        let admission = FreshArchiveDeliveryAdmission::new();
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

        assert!(
            populate_cache_with_fresh_delivery(
                &mut plan,
                &sandbox,
                &home,
                &mut telemetry,
                Some(&mut delivery),
                None,
            )
            .await
            .unwrap()
            .is_none()
        );

        let expected_batch_sizes = if combined_bytes > BYTE_LIMIT {
            vec![1, 1]
        } else {
            vec![2]
        };
        assert_staged_batches(&sandbox, &plan, &bodies, &expected_batch_sizes, &telemetry);
        for (index, body) in bodies.iter().enumerate() {
            gets[index].assert_calls_async(1).await;
            assert_eq!(
                fs::read(
                    home.storage_cache_dir(&format!("batch-{index}"), "v1")
                        .join("archive.tar.gz")
                )
                .await
                .unwrap(),
                *body
            );
        }
        assert_eq!(
            admission.permits.available_permits(),
            FRESH_DELIVERY_RUNNER_LIMIT
        );
        let ops = telemetry.pending_ops_snapshot();
        assert_op_count(
            &ops,
            STORAGE_CACHE_STAGE_BATCH_WRITE,
            expected_batch_sizes.len(),
        );
        assert_op_count(&ops, STORAGE_CACHE_FRESH_DELIVERY_STAGED, bodies.len());
        assert_op_count(&ops, "storage_cache_hit", bodies.len());
    }
}

#[tokio::test]
async fn retaining_warm_archives_keeps_sub_mib_and_multi_batch_and_flushes_over_cap() {
    // 1. Sub-1 MiB pure warm archive is retained without staging.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let decoded = decoded::DecodedCache::new(home.clone());
        let sandbox = MockSandbox::new("retain-sub-mib");
        let mut telemetry = new_telemetry();
        let body = tarball_with_contents(b"tiny warm archive\n");
        assert!(body.len() < 1024 * 1024);
        write_cached_archive(&home, "small-0", "v1", &body);
        let mut plan = plan_from_entries(
            vec![storage_entry(
                "/home/user/small-0".into(),
                "https://r2.example.com/small.tar.gz".into(),
                "small-0",
                "v1",
            )],
            Vec::new(),
            None,
        );
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            None,
            &decoded,
        )
        .await
        .unwrap();
        drop(deferred);
        assert!(sandbox.write_files_calls().is_empty());
        assert_eq!(pending.source_count(), 1);
        assert_eq!(
            pending.inline_source_bytes(&guest_archive_path("small-0", "v1")),
            Some(body.as_slice())
        );
        decoded.shutdown().await;
    }

    // 2. 22 MiB across 4 warm archives (each 5.5 MiB <= CACHE_MAX_SIZE) is
    // retained without staging and stages in <= 15 MiB chunks if fallen back.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let decoded = decoded::DecodedCache::new(home.clone());
        let sandbox = MockSandbox::new("retain-multi-batch");
        let mut telemetry = new_telemetry();
        let archive_size = 5_500 * 1024;
        let mut entries = Vec::new();
        for index in 0..4 {
            let name = format!("multi-{index}");
            let mut body = tarball_with_contents(format!("multi {index}\n").as_bytes());
            body.resize(archive_size, index as u8);
            write_cached_archive(&home, &name, "v1", &body);
            entries.push(storage_entry(
                format!("/home/user/multi-{index}"),
                format!("https://r2.example.com/multi-{index}.tar.gz"),
                &name,
                "v1",
            ));
        }
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            None,
            &decoded,
        )
        .await
        .unwrap();
        drop(deferred);
        assert!(sandbox.write_files_calls().is_empty());
        assert_eq!(pending.source_count(), 4);

        pending.stage(&sandbox, &mut telemetry).await.unwrap();
        let staged = sandbox.write_files_calls();
        assert_eq!(staged.len(), 2);
        for batch in &staged {
            let batch_bytes: usize = batch.files.iter().map(|file| file.content.len()).sum();
            assert!(batch_bytes <= BYTE_LIMIT);
        }
        assert_eq!(
            staged.iter().map(|batch| batch.files.len()).sum::<usize>(),
            4
        );
        decoded.shutdown().await;
    }

    // 3. Over 30 MiB (5 x 7 MiB = 35 MiB) overflows retention immediately into <= 15 MiB stage writes.
    {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let decoded = decoded::DecodedCache::new(home.clone());
        let sandbox = MockSandbox::new("retain-over-cap");
        let mut telemetry = new_telemetry();
        let archive_size = 7 * 1024 * 1024;
        let mut entries = Vec::new();
        for index in 0..5 {
            let name = format!("over-{index}");
            let mut body = tarball_with_contents(format!("over {index}\n").as_bytes());
            body.resize(archive_size, index as u8);
            write_cached_archive(&home, &name, "v1", &body);
            entries.push(storage_entry(
                format!("/home/user/over-{index}"),
                format!("https://r2.example.com/over-{index}.tar.gz"),
                &name,
                "v1",
            ));
        }
        let mut plan = plan_from_entries(entries, Vec::new(), None);
        let (deferred, pending) = populate_cache_retaining_warm_archives(
            &mut plan,
            &sandbox,
            &home,
            &mut telemetry,
            None,
            &decoded,
        )
        .await
        .unwrap();
        drop(deferred);
        assert!(pending.is_empty());
        let staged = sandbox.write_files_calls();
        assert!(staged.len() >= 3);
        for batch in &staged {
            let batch_bytes: usize = batch.files.iter().map(|file| file.content.len()).sum();
            assert!(batch_bytes <= BYTE_LIMIT);
        }
        assert_eq!(
            staged.iter().map(|batch| batch.files.len()).sum::<usize>(),
            5
        );
        decoded.shutdown().await;
    }
}

#[tokio::test]
async fn ordered_payload_len_matches_vectored_encoding_and_bounds() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let decoded = decoded::DecodedCache::new(home.clone());
    let sandbox = MockSandbox::new("ordered-len");
    let mut telemetry = new_telemetry();
    let archive_bytes = vec![0x33; 1024 * 1024];
    write_cached_archive(&home, "ord-archive", "v1", &archive_bytes);
    let mut plan = plan_from_entries(
        vec![storage_entry(
            "/home/user/ord-archive".into(),
            "https://r2.example.com/ord-archive.tar.gz".into(),
            "ord-archive",
            "v1",
        )],
        Vec::new(),
        None,
    );
    let (deferred, pending) = populate_cache_retaining_warm_archives(
        &mut plan,
        &sandbox,
        &home,
        &mut telemetry,
        None,
        &decoded,
    )
    .await
    .unwrap();
    drop(deferred);

    let file = guest_contracts::storage_files::StorageFile {
        path: "hello.txt".into(),
        content: vec![0x5a; 4096],
        mode: 0o644,
        mtime: 1234,
    };
    let prepared = guest_contracts::storage_files::PreparedInput::new(
        b"{}".to_vec(),
        vec![("/home/user/decoded", std::slice::from_ref(&file))],
    )
    .unwrap();
    let manifest = b"{}";
    let encoded = pending.inline_ordered_input(manifest, &prepared).unwrap();
    assert_eq!(
        PendingGuestArchives::default().ordered_payload_len(manifest.len(), &prepared),
        None
    );
    assert_eq!(
        pending.ordered_payload_len(manifest.len(), &prepared),
        Some(encoded.payload_len())
    );
    assert_eq!(
        pending.ordered_payload_len(
            guest_contracts::storage_files::MAX_MANIFEST_BYTES + 1,
            &prepared
        ),
        None
    );

    // 14 MiB decoded + 1 MiB archive + framing exceeds the 15 MiB ordered-pair cap.
    let large_files: Vec<_> = (0..56)
        .map(|index| guest_contracts::storage_files::StorageFile {
            path: format!("chunk-{index}.bin"),
            content: vec![0x5a; 256 * 1024],
            mode: 0o644,
            mtime: 1234,
        })
        .collect();
    let large_groups = vec![
        ("/home/user/large-0", &large_files[..28]),
        ("/home/user/large-1", &large_files[28..]),
    ];
    let large_prepared =
        guest_contracts::storage_files::PreparedInput::new(b"{}".to_vec(), large_groups).unwrap();
    assert_eq!(
        pending.ordered_payload_len(manifest.len(), &large_prepared),
        None
    );
    assert!(
        pending
            .inline_ordered_input(manifest, &large_prepared)
            .is_none()
    );

    pending.finish_without_staging(&mut telemetry);
    decoded.shutdown().await;
}
