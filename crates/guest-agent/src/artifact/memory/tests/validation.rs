use super::*;

#[test]
fn merged_manifests_enforce_aggregate_budgets() {
    fn file(path: String, size: u64) -> FileEntry {
        FileEntry {
            path,
            hash: "0".repeat(64),
            size,
        }
    }

    fn indexed(files: impl IntoIterator<Item = FileEntry>) -> Files {
        files
            .into_iter()
            .map(|file| (file.path.clone(), file))
            .collect()
    }

    let count = (0..STORAGE_MANIFEST_MAX_FILES).map(|index| file(format!("note-{index}.md"), 0));
    // Each path has 256 directory components and exactly 64 KiB of UTF-8 path bytes.
    let directory = format!("{}d/", "é".repeat(127)).repeat(255);
    let prefix = format!("{directory}{}/", "é".repeat(126));
    let paths = (0..STORAGE_MANIFEST_MAX_PATH_BYTES / ARTIFACT_TRAVERSAL_MAX_PATH_BYTES)
        .map(|index| file(format!("{prefix}{index:03}"), 0));
    let delta = Delta {
        writes: indexed([file("candidate.md".to_owned(), 1)]),
        deletes: BTreeSet::new(),
    };
    for (budget, head) in [
        ("file count", indexed(count)),
        (
            "content bytes",
            indexed([file("large.md".to_owned(), MAX_CONTENT_BYTES)]),
        ),
        ("path bytes", indexed(paths)),
    ] {
        assert!(validate_file_entries(head.values()).is_ok(), "{budget}");
        let merged = apply_delta(head, &delta);
        assert!(validate_file_entries(merged.values()).is_err(), "{budget}");
    }
}

#[test]
fn matching_version_does_not_admit_invalid_manifest_shapes() {
    let duplicate = entries(&[("note.md", "first"), ("note.md", "last")]);
    // Use the version that would match if indexing silently kept the last entry.
    assert!(validate_files(STORAGE, &version(&duplicate[1..]), duplicate).is_err());

    let invalid_hash = FileEntry {
        hash: "g".repeat(64),
        ..entries(&[("note.md", "payload")]).pop().unwrap()
    };
    let too_deep = "d/".repeat(ARTIFACT_TRAVERSAL_MAX_DEPTH as usize + 1) + "note.md";
    let too_long = "d".repeat(ARTIFACT_TRAVERSAL_MAX_PATH_BYTES as usize + 1);
    for files in [
        entries(&[
            ("notes", "file"),
            ("notes-old", "other"),
            ("notes/a", "child"),
        ]),
        entries(&[("notes/../note.md", "payload")]),
        entries(&[(&too_deep, "payload")]),
        entries(&[(&too_long, "payload")]),
        vec![invalid_hash],
    ] {
        assert!(validate_files(STORAGE, &version(&files), files).is_err());
    }
}

#[tokio::test]
async fn recovery_rejects_mismatched_versions_and_oversized_merges() {
    let _log_guard = crate::lock_system_log_test_state_async().await;
    let _ops_guard = crate::SandboxOpsTestGuard::lock().await;
    guest_telemetry::log::clear_system_log_file();

    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    enum Rejection {
        OriginalVersion,
        BaseVersion,
        HeadVersion,
        EmptyHeadVersion,
        MergedSize,
    }

    for scenario in [
        Rejection::OriginalVersion,
        Rejection::BaseVersion,
        Rejection::HeadVersion,
        Rejection::EmptyHeadVersion,
        Rejection::MergedSize,
    ] {
        let server = MockServer::start();
        let origin = server.base_url();
        let mount = tempfile::tempdir().unwrap();
        let base_files = entries(&[("base.md", "mounted")]);
        let mut head_files = entries(&[("head.md", "concurrent edit")]);
        let candidate_files = entries(&[("candidate.md", "candidate write")]);
        fs::write(mount.path().join("candidate.md"), "candidate write").unwrap();
        if scenario == Rejection::MergedSize {
            // The HEAD manifest fits by itself. Adding the candidate write exceeds its budget.
            head_files[0].size = MAX_CONTENT_BYTES;
        }
        let base = version(&base_files);
        let head = version(&head_files);
        let candidate = version(&candidate_files);
        let original = if scenario == Rejection::OriginalVersion {
            &base
        } else {
            &candidate
        };
        let head_descriptor = if scenario == Rejection::EmptyHeadVersion {
            json!({"versionId": head, "empty": true})
        } else {
            json!({"versionId": head, "empty": false, "manifestUrl": format!("{origin}/head-manifest")})
        };
        server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/storages/prepare")
                .json_body(json!({"runId": "validation-run", "storageId": STORAGE, "files": candidate_files}));
            then.json_body(json!({"versionId": original, "existing": true}));
        });
        server.mock(|when, then| {
            when.method(POST)
                .path("/api/webhooks/run/storages/prepare")
                .json_body_includes(json!({"includeMemoryMerge": true}).to_string());
            then.json_body(json!({"versionId": candidate, "existing": true, "memoryMerge": {
                "base": {"versionId": base, "empty": false, "manifestUrl": format!("{origin}/base-manifest")},
                "head": head_descriptor,
            }}));
        });
        server.mock(|when, then| {
            when.method(GET).path("/base-manifest");
            let files = if scenario == Rejection::BaseVersion {
                &head_files
            } else {
                &base_files
            };
            then.json_body(json!({"files": files}));
        });
        server.mock(|when, then| {
            when.method(GET).path("/head-manifest");
            let files = if scenario == Rejection::HeadVersion {
                &base_files
            } else {
                &head_files
            };
            then.json_body(json!({"files": files}));
        });
        let commit = server.mock(|when, then| {
            when.method(POST).path("/api/webhooks/run/storages/commit");
            then.status(409)
                .json_body(json!({"error": {"code": "CONFLICT", "message": "HEAD moved"}}));
        });
        let http =
            HttpClient::with_api_config(origin, "token", "validation-run", Duration::ZERO).unwrap();
        let result = create_memory_snapshot(
            &http,
            CreateSnapshotRequest {
                mount_path: mount.path().to_str().unwrap(),
                files: candidate_files,
                storage_id: STORAGE,
                run_id: "validation-run",
                message: "Change Memory file",
                parent_version_id: &base,
            },
        )
        .await;
        let expected = if scenario == Rejection::MergedSize {
            "manifest exceeds the size limit"
        } else {
            "manifest does not match its version"
        };
        assert!(
            matches!(&result, Err(AgentError::Finalization(message)) if message.contains(expected)),
            "{scenario:?}",
        );
        commit.assert_calls(1);
    }
}
