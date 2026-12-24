use super::super::*;
use super::support::*;
use crate::storage_fingerprints::{StorageFingerprint, StorageFingerprints};
use runner_storage::storage_plan::{PlannedMountAction, build_storage_plan};
use runner_types::storage_manifest::{StorageEntry, StorageManifest};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use tracing_subscriber::prelude::*;
use tracing_test_support::{CapturedEvent, CapturedEvents, capture_future_events};

#[tokio::test]
async fn pi_hint_persists_only_the_filename_and_rejects_arbitrary_paths() {
    use api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR;
    use guest_contracts::session_source::SessionSource;

    let fixture = Fixture::new().await;
    let mut metadata = fixture
        .commit("thread", b"home", "2026-10-09T09:00:00Z")
        .await;
    let path = fixture.cache.entry_paths(&fixture.key("thread")).metadata();
    assert!(
        serde_json::to_value(&metadata).unwrap()["business"]
            .get("sessionSource")
            .is_none()
    );
    metadata.business.session_source = Some(SessionSource::Pi {
        id: "pi-id".into(),
        file: std::path::Path::new(CANONICAL_PI_SESSION_DIR).join("native.jsonl"),
    });
    let mut encoded = serde_json::to_value(&metadata).unwrap();
    assert_eq!(
        encoded["business"]["sessionSource"]["Pi"]["file"],
        "native.jsonl"
    );
    std::fs::write(&path, serde_json::to_vec(&encoded).unwrap()).unwrap();
    assert_eq!(
        metadata::MetadataReader::Single.read(&path).await.unwrap(),
        metadata
    );
    encoded["business"]["sessionSource"]["Pi"]["file"] = serde_json::json!("../native.jsonl");
    std::fs::write(&path, serde_json::to_vec(&encoded).unwrap()).unwrap();
    assert!(
        metadata::MetadataReader::Single
            .read(&path)
            .await
            .unwrap()
            .business
            .session_source
            .is_none()
    );
}

#[tokio::test]
async fn malformed_core_identity_fields_are_not_hits() {
    for field in [
        "formatVersion",
        "cacheScope",
        "profileName",
        "reuseKey",
        "imageGeneration",
        "lastCompletedAt",
        "currentImage",
    ] {
        let f = Fixture::new().await;
        let metadata = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
        let mut value = serde_json::to_value(&metadata).unwrap();
        value[field] = match field {
            "formatVersion" => serde_json::json!(3),
            "lastCompletedAt" => serde_json::json!(12345),
            "currentImage" => {
                serde_json::json!({"dev":0,"ino":0,"len":SIZE,"modifiedSeconds":0,"modifiedNanoseconds":0})
            }
            "imageGeneration" => serde_json::json!("../../escape"),
            _ => serde_json::json!("wrong"),
        };
        std::fs::write(
            f.cache.entry_paths(&f.key("thread")).metadata(),
            serde_json::to_vec(&value).unwrap(),
        )
        .unwrap();
        let lease = f.lease("thread").await;
        assert!(!lease.is_cache_hit(), "{field}");
    }
}

#[tokio::test]
async fn publication_writes_slim_8_field_v4_metadata_on_disk() {
    let f = Fixture::new().await;
    let committed = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let raw: serde_json::Value = serde_json::from_slice(
        &std::fs::read(f.cache.entry_paths(&f.key("thread")).metadata()).unwrap(),
    )
    .unwrap();
    let object = raw.as_object().expect("metadata must be a JSON object");
    let expected_keys: BTreeSet<&str> = [
        "formatVersion",
        "cacheScope",
        "profileName",
        "reuseKey",
        "imageGeneration",
        "lastCompletedAt",
        "currentImage",
        "business",
    ]
    .into_iter()
    .collect();
    let actual_keys: BTreeSet<&str> = object.keys().map(String::as_str).collect();
    assert_eq!(actual_keys, expected_keys);
    assert_eq!(raw["formatVersion"], serde_json::json!(4));
    assert_eq!(raw["cacheScope"], serde_json::json!(committed.cache_scope));
    assert_eq!(raw["profileName"], serde_json::json!(PROFILE));
    assert_eq!(raw["reuseKey"], serde_json::json!("thread"));
    assert_eq!(
        raw["imageGeneration"],
        serde_json::json!(committed.image_generation)
    );
    assert_eq!(
        raw["lastCompletedAt"],
        serde_json::json!("2026-10-09T09:00:00Z")
    );
    assert_eq!(
        raw["currentImage"],
        serde_json::to_value(committed.current_image).unwrap()
    );
    assert_eq!(
        raw["business"],
        serde_json::json!({"storageFingerprints": {"storages": {}, "artifacts": {}}})
    );
}

#[tokio::test]
async fn legacy_18_field_and_mutated_retired_fields_remain_reusable() {
    let f = Fixture::new().await;
    let fingerprints = StorageFingerprints {
        storages: HashMap::from([(
            "/home/user/.npm".into(),
            StorageFingerprint::new("npm", "v1"),
        )]),
        artifacts: HashMap::new(),
    };
    let committed = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let metadata_path = f.cache.entry_paths(&f.key("thread")).metadata();
    let legacy_18_field = serde_json::json!({
        "formatVersion": 4,
        "cacheScope": committed.cache_scope,
        "profileName": committed.profile_name,
        "rootfsHash": ROOTFS,
        "reuseKey": committed.reuse_key,
        "workingDir": CWD,
        "fingerprintScope": "/home/user",
        "imageGeneration": committed.image_generation,
        "lastCompletedAt": committed.last_completed_at,
        "lastUsedAt": "2026-10-09T09:00:05.000Z",
        "lastTerminalStatus": "success",
        "homeTrust": "clean",
        "logicalImageSizeBytes": SIZE,
        "allocatedBytes": 4096,
        "currentImage": committed.current_image,
        "driveLayout": runner_host::paths::HOME_DRIVE_LAYOUT,
        "storageFingerprints": fingerprints,
        "state": "current",
    });
    let mut mutated_retired = legacy_18_field.clone();
    mutated_retired["driveLayout"] = serde_json::json!("future-layout");
    mutated_retired["rootfsHash"] = serde_json::Value::Null;
    mutated_retired["fingerprintScope"] = serde_json::json!("/other");
    mutated_retired["workingDir"] = serde_json::json!("../unsafe");
    mutated_retired["lastUsedAt"] = serde_json::json!(12345);
    mutated_retired["lastTerminalStatus"] = serde_json::json!("futureStatus");
    mutated_retired["homeTrust"] = serde_json::json!("futureTrust");
    mutated_retired["logicalImageSizeBytes"] = serde_json::json!(SIZE * 4);
    mutated_retired["allocatedBytes"] = serde_json::json!("not-a-number");
    mutated_retired["state"] = serde_json::json!("futureEligibilityState");
    mutated_retired["futureExtension"] = serde_json::json!({"v": 2});

    let mut flat_v4 = serde_json::to_value(&committed).unwrap();
    flat_v4.as_object_mut().unwrap().remove("business");
    flat_v4["storageFingerprints"] = serde_json::to_value(fingerprints).unwrap();
    for raw in [legacy_18_field, mutated_retired, flat_v4] {
        std::fs::write(&metadata_path, serde_json::to_vec(&raw).unwrap()).unwrap();

        let profiles = BTreeMap::from([(PROFILE, SIZE)]);
        let (states, locked, loaded) = f
            .cache
            .initial_held_home_states_for_profiles(&profiles)
            .await;
        assert_eq!(states.len(), 1);
        assert_eq!(states[0].reuse_key, "thread");
        assert!(locked.is_empty());
        assert_eq!(loaded, BTreeSet::from([f.key("thread")]));

        let inspection = f.cache.inspect().await.unwrap();
        assert_eq!(inspection.summary.reusable_entries, 1);
        assert_eq!(
            inspection.entries[0].status,
            HomeImageCacheInspectionStatus::Reusable
        );

        assert_eq!(f.cache.gc(false).await.unwrap(), 0);
        assert!(metadata_path.exists());

        let lease = f.lease("thread").await;
        assert!(lease.is_cache_hit());
        assert_eq!(
            lease.previous_storage(),
            Some(&StorageFingerprints::default())
        );
    }
}

#[tokio::test]
async fn unreadable_business_data_allows_inventory_inspection_gc_and_checkout() {
    for business in [
        None,
        Some(serde_json::Value::Null),
        Some(serde_json::json!("unknown format")),
        Some(serde_json::json!([null, {"ClaudeCode":"native-id"}])),
        Some(serde_json::json!({"futureHint": "v2"})),
        Some(serde_json::json!({"storageFingerprints": {}, "sessionSource": "invalid"})),
    ] {
        let f = Fixture::new().await;
        let committed = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
        let mut raw = serde_json::to_value(&committed).unwrap();
        if let Some(value) = business {
            raw["business"] = value;
        } else {
            raw.as_object_mut().unwrap().remove("business");
        }
        let metadata_path = f.cache.entry_paths(&f.key("thread")).metadata();
        std::fs::write(&metadata_path, serde_json::to_vec(&raw).unwrap()).unwrap();
        assert_eq!(
            f.metadata("thread").await.business,
            metadata::HomeCacheBusiness::default()
        );

        let profiles = BTreeMap::from([(PROFILE, SIZE)]);
        let (states, locked, _) = f
            .cache
            .initial_held_home_states_for_profiles(&profiles)
            .await;
        assert_eq!(states.len(), 1);
        assert!(locked.is_empty());

        let inspection = f.cache.inspect().await.unwrap();
        assert_eq!(inspection.summary.reusable_entries, 1);
        assert_eq!(
            inspection.entries[0].last_completed_at.as_deref(),
            Some("2026-10-09T09:00:00Z")
        );

        assert_eq!(f.cache.gc(false).await.unwrap(), 0);
        assert!(f.image("thread", &committed).exists());

        let lease = f.lease("thread").await;
        assert!(lease.is_cache_hit());
        assert_eq!(
            lease.previous_storage(),
            Some(&StorageFingerprints::default())
        );
    }
}

fn missing_events(events: &[CapturedEvent]) -> Vec<&CapturedEvent> {
    events
        .iter()
        .filter(|event| event.fields.get("reason").is_some_and(|r| r == "missing"))
        .collect()
}

fn assert_missing_summary(events: &[CapturedEvent], count: usize) {
    let missing = missing_events(events);
    assert_eq!(missing.len(), usize::from(count > 0));
    if let Some(event) = missing.first() {
        assert_eq!(event.level, tracing::Level::INFO);
        assert_eq!(event.fields["count"], count.to_string());
        assert_eq!(event.field_kinds["count"], "u64");
    }
}

#[tokio::test]
async fn home_cache_scans_summarize_missing_fingerprints_once_per_scan() {
    let f = Fixture::new().await;
    let profiles = BTreeMap::from([(PROFILE, SIZE)]);
    let timestamp = "2026-10-09T09:00:00Z";
    f.commit("empty", b"home", timestamp).await;
    let (_, events) =
        capture_future_events(f.cache.home_cache_inventory_for_profiles(&profiles)).await;
    assert_missing_summary(&events, 0);

    for name in ["first", "second", "busy"] {
        let mut raw = serde_json::to_value(f.commit(name, b"home", timestamp).await).unwrap();
        raw["business"]
            .as_object_mut()
            .unwrap()
            .remove("storageFingerprints");
        std::fs::write(
            f.cache.entry_paths(&f.key(name)).metadata(),
            serde_json::to_vec(&raw).unwrap(),
        )
        .unwrap();
    }
    let path = f.cache.entry_paths(&f.key("first")).metadata();
    for _ in 0..2 {
        let (metadata, events) = capture_future_events(f.metadata("first")).await;
        assert_eq!(
            metadata.business.storage_fingerprints,
            StorageFingerprints::default()
        );
        let missing = missing_events(&events);
        assert_eq!(missing.len(), 1);
        assert_eq!(missing[0].level, tracing::Level::INFO);
        assert_eq!(missing[0].fields["path"], path.display().to_string());
    }
    let busy = f.key("busy");
    let lock = runner_host::lock::acquire(f.cache.entry_lock_path(&busy))
        .await
        .unwrap();
    let (inventory, events) = capture_future_events(async {
        let mut watcher = HomeCacheWatcher::new(f.cache.clone()).await.unwrap();
        let inventory = f.cache.home_cache_inventory_for_profiles(&profiles).await;
        let mut keys = inventory.projected_cache_keys();
        keys.extend(inventory.locked_keys.iter().cloned());
        watcher
            .reconcile_initial_relevant_entries(&keys)
            .await
            .unwrap();
        inventory
    })
    .await;
    assert_eq!(inventory.entries.len(), 3);
    assert!(inventory.locked_keys.contains(&busy));
    assert_missing_summary(&events, 3);

    let (inspection, events) = capture_future_events(f.cache.inspect()).await;
    assert_eq!(inspection.unwrap().summary.reusable_entries, 3);
    assert_missing_summary(&events, 2);

    drop(lock);
    let keys = BTreeSet::from([f.key("first")]);
    let (inventory, events) =
        capture_future_events(f.cache.home_cache_inventory_after_change(&profiles, &keys)).await;
    assert_eq!(inventory.entries.len(), 4);
    assert_missing_summary(&events, 3);
}

#[tokio::test]
async fn invalid_business_hint_preserves_its_valid_sibling() {
    use guest_contracts::session_source::SessionSource;

    let f = Fixture::new().await;
    let committed = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let path = f.cache.entry_paths(&f.key("thread")).metadata();
    let fingerprints = StorageFingerprints {
        storages: HashMap::from([(
            "/home/user/.npm".into(),
            StorageFingerprint::new("npm", "v1"),
        )]),
        artifacts: HashMap::new(),
    };
    let mut raw = serde_json::to_value(&committed).unwrap();
    raw["business"] = serde_json::json!({
        "futureHint": true,
        "storageFingerprints": fingerprints,
        "sessionSource": {"ClaudeCode": "../invalid"}
    });
    std::fs::write(&path, serde_json::to_vec(&raw).unwrap()).unwrap();
    let metadata = f.metadata("thread").await;
    assert_eq!(metadata.business.storage_fingerprints, fingerprints);
    assert!(metadata.business.session_source.is_none());

    let source = SessionSource::ClaudeCode("native-id".into());
    raw["business"]["sessionSource"] = serde_json::to_value(&source).unwrap();
    // Valid JSON outside the range of serde_json::Value must stay local to this hint.
    raw["business"]["storageFingerprints"] = serde_json::json!("oversized-number");
    let bytes = serde_json::to_string(&raw)
        .unwrap()
        .replace("\"oversized-number\"", "1e999");
    std::fs::write(&path, bytes).unwrap();
    let metadata = f.metadata("thread").await;
    assert_eq!(
        metadata.business.storage_fingerprints,
        StorageFingerprints::default()
    );
    assert_eq!(metadata.business.session_source, Some(source));
}

#[tokio::test]
async fn malformed_future_or_unsafe_storage_fingerprints_fall_back_to_reused_empty_without_deletion()
 {
    let cases = [
        ("decode_failed", serde_json::json!("not-an-object")),
        (
            "decode_failed",
            serde_json::json!({
                "storages": {
                    "/home/user/.npm": { "state": "v2Hash", "sha256": "abc" }
                },
                "artifacts": {}
            }),
        ),
        (
            "decode_failed",
            serde_json::json!({
                "storages": {},
                "artifacts": {},
                "futurePartition": {}
            }),
        ),
        (
            "unsafe_mount_paths",
            serde_json::json!({
                "storages": {
                    "/outside": {
                        "state": "known",
                        "vasStorageName": "npm",
                        "vasVersionId": "v1"
                    }
                },
                "artifacts": {}
            }),
        ),
    ];

    let manifest = StorageManifest {
        storages: vec![StorageEntry {
            name: "npm".into(),
            mount_path: "/home/user/.npm".into(),
            vas_storage_name: "npm".into(),
            vas_version_id: "v1".into(),
            archive_url: "https://example.invalid/npm.tar.zst".into(),
            archive_size: Some(128),
        }],
        artifacts: Vec::new(),
    };

    for (expected_reason, bad_fingerprints) in cases {
        let f = Fixture::new().await;
        let committed = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
        let metadata_path = f.cache.entry_paths(&f.key("thread")).metadata();
        let mut raw: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&metadata_path).unwrap()).unwrap();
        raw["business"]["storageFingerprints"] = bad_fingerprints;
        std::fs::write(&metadata_path, serde_json::to_vec(&raw).unwrap()).unwrap();

        let profiles = BTreeMap::from([(PROFILE, SIZE)]);
        let ((states, _, _), events) =
            capture_future_events(f.cache.initial_held_home_states_for_profiles(&profiles)).await;
        assert_eq!(states.len(), 1);
        assert_missing_summary(&events, 0);
        assert!(events.iter().any(|event| {
            event.level == tracing::Level::WARN
                && event.fields.get("reason").map(String::as_str) == Some(expected_reason)
                && event.fields["path"] == metadata_path.display().to_string()
        }));
        assert_eq!(f.cache.inspect().await.unwrap().summary.reusable_entries, 1);
        assert_eq!(f.cache.gc(false).await.unwrap(), 0);
        assert!(f.image("thread", &committed).exists());

        let captured = CapturedEvents::default();
        let guard =
            tracing::subscriber::set_default(tracing_subscriber::registry().with(captured.clone()));
        let lease = f.lease("thread").await;
        drop(guard);

        assert!(lease.is_cache_hit());
        assert!(metadata_path.exists());
        assert!(f.image("thread", &committed).exists());
        assert_eq!(
            lease.previous_storage(),
            Some(&StorageFingerprints::default())
        );
        assert!(captured.entries().iter().any(|event| {
            event.level == tracing::Level::WARN
                && event.fields.get("reason").map(String::as_str) == Some(expected_reason)
        }));

        // Verify reused-filesystem clean+download semantics (Some(empty) != None).
        let reused_plan = build_storage_plan(&manifest, lease.previous_storage()).unwrap();
        let reused_inventory = reused_plan.planned_mount_inventory();
        assert_eq!(reused_inventory.entries.len(), 1);
        assert_eq!(
            reused_inventory.entries[0].action,
            PlannedMountAction::Download
        );
        assert_eq!(reused_plan.cleanup_path_count(), 1);
        assert_eq!(
            reused_plan.into_guest_manifest().cleanup_paths,
            vec!["/home/user/.npm"]
        );
        let fresh_plan = build_storage_plan(&manifest, None).unwrap();
        assert_eq!(fresh_plan.cleanup_path_count(), 0);
        assert!(fresh_plan.into_guest_manifest().cleanup_paths.is_empty());
    }
}

#[tokio::test]
async fn symlink_hardlink_and_same_size_image_replacements_fail_identity() {
    for mode in ["symlink", "hardlink", "replacement"] {
        let f = Fixture::new().await;
        let metadata = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
        let image = f.image("thread", &metadata);
        let held = f.dir.path().join("held.ext4");
        match mode {
            "symlink" => {
                std::fs::rename(&image, &held).unwrap();
                std::os::unix::fs::symlink(&held, &image).unwrap();
            }
            "hardlink" => {
                std::fs::hard_link(&image, &held).unwrap();
            }
            _ => {
                std::fs::rename(&image, &held).unwrap();
                write_image(&image, b"other", SIZE);
            }
        }
        assert!(!f.lease("thread").await.is_cache_hit());
        assert!(held.exists());
        assert_eq!(&std::fs::read(&held).unwrap()[4096..4100], b"home");
    }
}

#[test]
fn generation_paths_accept_only_canonical_uuid_and_never_traverse() {
    let paths = CacheEntryPaths::new(std::path::Path::new("/cache"), &"a".repeat(64));
    for generation in [
        "../escape",
        "/absolute",
        "",
        "x",
        "00000000-0000-0000-0000-000000000000/child",
    ] {
        assert!(paths.image(generation).is_none());
    }
    let generation = uuid::Uuid::new_v4().to_string();
    let image = paths.image(&generation).unwrap();
    assert_eq!(image.parent(), Some(paths.entry_dir()));
    assert_eq!(
        image.file_name().unwrap(),
        format!("image-{generation}.ext4").as_str()
    );
}
