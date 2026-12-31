use super::super::*;
use super::support::*;
use crate::storage_fingerprints::StorageFingerprints;
use runner_types::ids::RunId;

#[tokio::test]
async fn fresh_preparation_preserves_hidden_home_and_can_publish_its_own_generation() {
    let f = Fixture::new().await;
    let old = f.commit("thread", b"hidden", "2026-10-28T00:00:00Z").await;
    let metadata_path = f.cache.entry_paths(&f.key("thread")).metadata();
    let original = tokio::fs::read(&metadata_path).await.unwrap();
    let source = f.image("thread", &old);
    let run_id = RunId::new_v4();
    let sandbox_id = sandbox::SandboxId::new_v4();
    let mut fresh = f
        .cache
        .prepare_with_policy(
            HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id,
                    sandbox_id,
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some("thread"),
                    working_dir: CWD,
                    image_size_bytes: SIZE,
                },
                home_drive_required: true,
            },
            HomeImagePreparePolicy::SkipCache,
            None,
        )
        .await;
    assert_eq!(fresh.result(), HomeCacheCheckoutResult::Miss);
    assert!(
        fresh
            .home_drive_config()
            .await
            .unwrap()
            .unwrap()
            .seed_image
            .is_none()
    );
    assert_eq!(tokio::fs::read(&metadata_path).await.unwrap(), original);
    assert_eq!(
        &tokio::fs::read(&source).await.unwrap()[4096..4102],
        b"hidden"
    );
    write_image(&f.paths.active_home_image(&sandbox_id), b"new-home", SIZE);
    let published = fresh
        .into_promotion_context(HomeImagePromotionRequest {
            run_id,
            sandbox_id,
            terminal_status: HomeCacheTerminalStatus::Success,
            completed_at: "2026-10-28T00:01:00Z".into(),
            storage_fingerprints: StorageFingerprints::default(),
        })
        .unwrap();
    assert_eq!(
        published.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(published);
    let next = f.metadata("thread").await;
    assert_eq!(next.image_generation, run_id.to_string());
    assert_eq!(
        &tokio::fs::read(f.image("thread", &next)).await.unwrap()[4096..4104],
        b"new-home"
    );
    assert!(f.lease("thread").await.is_cache_hit());
}

#[tokio::test]
async fn rootfs_update_reuses_one_physical_entry_and_preserves_current_vm_publication_identity() {
    let f = Fixture::new().await;
    let fingerprints = StorageFingerprints {
        storages: std::collections::HashMap::from([(
            "/home/user/.npm".into(),
            crate::storage_fingerprints::StorageFingerprint::new("npm", "v1"),
        )]),
        artifacts: Default::default(),
    };
    let original = f
        .context(
            "thread",
            b"retained-home",
            "2026-10-09T09:00:00Z",
            HomeCacheTerminalStatus::Success,
            fingerprints.clone(),
        )
        .await;
    assert_eq!(
        original.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(original);
    let committed = f.metadata("thread").await;
    let physical_image = f.image("thread", &committed);
    let run_id = RunId::new_v4();
    let sandbox_id = sandbox::SandboxId::new_v4();
    let mut lease = f
        .cache
        .prepare(HomeImagePrepareRequest {
            identity: HomeImageLeaseIdentity {
                run_id,
                sandbox_id,
                profile_name: PROFILE,
                rootfs_hash: "updated-rootfs",
                reuse_key: Some("thread"),
                working_dir: CWD,
                image_size_bytes: SIZE,
            },
            home_drive_required: true,
        })
        .await;
    assert!(lease.is_cache_hit());
    assert_eq!(lease.previous_storage(), Some(&fingerprints));
    let Some(sandbox::HomeDriveSeedImage::Move(source)) =
        lease.home_drive_config().await.unwrap().unwrap().seed_image
    else {
        panic!("checkout must use its pinned immutable move seed");
    };
    assert_eq!(source, physical_image);
    assert_eq!(
        &std::fs::read(&source).unwrap()[4096..4109],
        b"retained-home"
    );
    assert_eq!(
        f.lease_at_rootfs("thread", "next-rootfs").await.result(),
        HomeCacheCheckoutResult::LockBusy
    );
    assert_eq!(f.cache.gc(false).await.unwrap(), 0);
    assert!(source.exists());
    let active = f.paths.active_home_image(&sandbox_id);
    std::fs::create_dir_all(active.parent().unwrap()).unwrap();
    std::fs::rename(source, &active).unwrap();
    let promotion = lease
        .into_promotion_context(HomeImagePromotionRequest {
            run_id,
            sandbox_id,
            terminal_status: HomeCacheTerminalStatus::Success,
            completed_at: "2026-10-09T09:01:00Z".into(),
            storage_fingerprints: fingerprints,
        })
        .unwrap();
    let other_vm = f
        .cache
        .expected_promotion_identity(HomeImagePromotionIdentityRequest {
            sandbox_id,
            profile_name: PROFILE,
            rootfs_hash: ROOTFS,
            reuse_key: "thread",
            working_dir: CWD,
            image_size_bytes: SIZE,
        })
        .unwrap();
    assert_eq!(
        promotion.validate_identity(&other_vm),
        Err(HomeImagePromotionIdentityMismatch::RootfsHash)
    );
    assert_eq!(promotion.rootfs_hash(), "updated-rootfs");
    assert_eq!(
        promotion.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(promotion);
    let republished = f.metadata("thread").await;
    assert_eq!(
        f.image("thread", &republished).parent(),
        physical_image.parent()
    );
    let profiles = std::collections::BTreeMap::from([(PROFILE, SIZE)]);
    let (states, locked, loaded) = f
        .cache
        .initial_held_home_states_for_profiles(&profiles)
        .await;
    assert_eq!(states.len(), 1);
    assert!(locked.is_empty());
    assert_eq!(loaded, std::collections::BTreeSet::from([f.key("thread")]));
    assert!(
        f.lease_at_rootfs("thread", "next-rootfs")
            .await
            .is_cache_hit()
    );
}

#[tokio::test]
async fn source_checkout_rechecks_replaced_publication_and_pins_matching_generation() {
    let f = Fixture::new().await;
    let request = || HomeImagePrepareRequest {
        identity: HomeImageLeaseIdentity {
            run_id: RunId::new_v4(),
            sandbox_id: sandbox::SandboxId::new_v4(),
            profile_name: PROFILE,
            rootfs_hash: ROOTFS,
            reuse_key: Some("thread"),
            working_dir: CWD,
            image_size_bytes: SIZE,
        },
        home_drive_required: true,
    };
    let missing = f
        .cache
        .prepare_with_policy(
            request(),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            Some(RunId::new_v4()),
        )
        .await;
    assert_eq!(
        missing.checkout_observation().unwrap().reason.as_deref(),
        Some("cache_miss")
    );
    drop(missing);
    let first = f.commit("thread", b"first", "2026-10-20T00:00:00Z").await;
    let current = f.commit("thread", b"second", "2026-10-20T00:01:00Z").await;
    let stale = f
        .cache
        .prepare_with_policy(
            request(),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            Some(first.image_generation.parse().unwrap()),
        )
        .await;
    assert_eq!(stale.result(), HomeCacheCheckoutResult::Miss);
    assert_eq!(
        stale.checkout_observation().unwrap().reason.as_deref(),
        Some("source_mismatch")
    );
    assert!(stale.source_identity().is_none());
    drop(stale);
    assert_eq!(
        f.metadata("thread").await.image_generation,
        current.image_generation
    );
    let selected = f
        .cache
        .prepare_with_policy(
            request(),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            Some(current.image_generation.parse().unwrap()),
        )
        .await;
    assert!(selected.is_cache_hit());
    assert_eq!(
        selected.source_identity().unwrap().image_generation,
        current.image_generation
    );
    assert_eq!(
        &tokio::fs::read(selected.source_image.as_ref().unwrap())
            .await
            .unwrap()[4096..4102],
        b"second"
    );
    assert_eq!(f.cache.gc(false).await.unwrap(), 0);
}

#[tokio::test]
async fn checkout_selects_exact_committed_generation_and_pins_it() {
    let f = Fixture::new().await;
    let committed = f
        .commit("thread-a", b"home-content", "2026-10-09T09:00:00Z")
        .await;
    let lease = f.lease("thread-a").await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    assert_eq!(
        lease.source_image.as_ref(),
        Some(&f.image("thread-a", &committed))
    );
    assert_eq!(
        lease.previous_storage(),
        Some(&StorageFingerprints::default())
    );
    assert!(f.cache.entry_paths(&f.key("thread-a")).metadata().exists());
    assert!(!lease.consumed_cache_hit);
    assert!(f.cache.held_home_states().await.is_empty());
    assert!(lease.source_pin.is_some());
    let identity = lease.source_identity().expect("selected source is known");
    assert_eq!(identity.cache_key, f.key("thread-a"));
    assert_eq!(identity.profile_name, PROFILE);
    assert_eq!(identity.image_generation, committed.image_generation);
}

#[tokio::test]
async fn inventory_rounds_probe_each_hint_once_and_retain_unclassified_busy_entries() {
    use std::collections::{BTreeMap, BTreeSet};
    let f = Fixture::new().await;
    f.commit("busy", b"busy", "2026-10-19T10:00:00Z").await;
    f.commit("available", b"available", "2026-10-19T10:00:00Z")
        .await;
    let busy_key = f.key("busy");
    let available_key = f.key("available");
    let _lock = runner_host::lock::acquire(f.cache.entry_lock_path(&busy_key))
        .await
        .unwrap();
    tokio::fs::remove_file(f.cache.entry_paths(&busy_key).metadata())
        .await
        .unwrap();
    let keys = BTreeSet::from([busy_key.clone(), available_key.clone()]);
    let profiles = BTreeMap::from([(PROFILE, SIZE)]);
    for full in [false, true] {
        f.cache.reset_inventory_key_probe_count();
        f.cache.reset_held_state_root_scan_count();
        if full {
            let inventory = f
                .cache
                .home_cache_inventory_after_change(&profiles, &keys)
                .await;
            assert!(
                inventory.locked_keys.contains(&busy_key),
                "missing metadata under a busy known hint is unresolved, not an authoritative absence"
            );
            assert_eq!(inventory.states()[0].reuse_key, "available");
            assert_eq!(f.cache.held_state_root_scan_count(), 1);
        } else {
            let updates = f.cache.revalidate_home_cache_keys(&profiles, &keys).await;
            assert!(updates.busy_keys.contains(&busy_key));
            assert_eq!(
                updates.entries[&available_key].as_ref().unwrap().reuse_key,
                "available"
            );
            assert!(updates.entries[&busy_key].is_none());
            assert_eq!(f.cache.held_state_root_scan_count(), 0);
        }
        assert_eq!(
            f.cache.inventory_key_probe_count(),
            2,
            "full root enumeration must not repeat already inspected hints"
        );
    }
}

#[tokio::test]
async fn replaced_seed_is_rejected_at_consumption_and_all_image_evidence_is_discarded() {
    let f = Fixture::new().await;
    let committed = f
        .commit("thread", b"original", "2026-10-09T09:00:00Z")
        .await;
    let mut lease = f.lease_at_rootfs("thread", "updated-rootfs").await;
    assert!(lease.is_cache_hit());
    let image = f.image("thread", &committed);
    let pinned_old = f.dir.path().join("pinned-original.ext4");
    std::fs::rename(&image, &pinned_old).unwrap();
    write_image(&image, b"replacement", SIZE);
    assert!(lease.home_drive_config().await.is_err());
    assert!(f.cache.entry_paths(&f.key("thread")).metadata().exists());
    lease.discard_cached_image();
    assert!(!lease.is_cache_hit());
    assert!(lease.source_identity().is_none());
    assert!(lease.previous_storage().is_none());
    assert_eq!(&std::fs::read(pinned_old).unwrap()[4096..4104], b"original");
}

#[tokio::test]
async fn active_and_checkout_lock_owners_are_not_reusable_inventory() {
    let f = Fixture::new().await;
    f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let first = f.lease("thread").await;
    let second = f.lease("thread").await;
    assert_eq!(second.result(), HomeCacheCheckoutResult::LockBusy);
    let observation = second.checkout_observation().unwrap();
    assert_eq!(
        observation.outcome,
        runner_host::home_observation::HomeObservationOutcome::Busy
    );
    assert_eq!(observation.reason.as_deref(), Some("active"));
    assert!(f.cache.held_home_states().await.is_empty());
    assert!(
        second
            .into_promotion_context(HomeImagePromotionRequest {
                run_id: RunId::new_v4(),
                sandbox_id: sandbox::SandboxId::new_v4(),
                terminal_status: HomeCacheTerminalStatus::Success,
                completed_at: "2026-10-09T09:01:00Z".into(),
                storage_fingerprints: StorageFingerprints::default()
            })
            .is_none()
    );
    drop(first);
    assert_eq!(
        f.lease("thread").await.result(),
        HomeCacheCheckoutResult::Hit
    );
}

#[tokio::test]
async fn unused_selection_release_revalidates_same_generation_without_a_root_scan() {
    let f = Fixture::new().await;
    let committed = f.commit("thread", b"unused", "2026-10-09T09:00:00Z").await;
    let metadata = f.cache.entry_paths(&f.key("thread")).metadata();
    let original = tokio::fs::read(&metadata).await.unwrap();
    let mut watcher = HomeCacheWatcher::new(f.cache.clone()).await.unwrap();
    let lease = f.lease("thread").await;
    assert!(lease.is_cache_hit());
    assert_eq!(f.cache.gc(false).await.unwrap(), 0);
    assert_eq!(
        f.lease("thread").await.result(),
        HomeCacheCheckoutResult::LockBusy
    );
    drop(lease);

    let change = tokio::time::timeout(std::time::Duration::from_secs(10), watcher.next_change())
        .await
        .unwrap()
        .unwrap();
    assert!(!change.requires_full_reconcile);
    assert_eq!(
        change.dirty_cache_keys,
        std::collections::BTreeSet::from([f.key("thread")])
    );
    f.cache.reset_held_state_root_scan_count();
    let states = f
        .cache
        .revalidate_home_cache_keys(
            &std::collections::BTreeMap::from([(PROFILE, SIZE)]),
            &change.dirty_cache_keys,
        )
        .await
        .entries
        .into_values()
        .flatten()
        .collect::<Vec<_>>();
    assert_eq!(states.len(), 1);
    assert_eq!(states[0].reuse_key, "thread");
    assert_eq!(f.cache.held_state_root_scan_count(), 0);
    assert_eq!(tokio::fs::read(metadata).await.unwrap(), original);
    let next = f.lease("thread").await;
    assert!(next.is_cache_hit());
    assert_eq!(
        next.source_identity().unwrap().image_generation,
        committed.image_generation
    );
    assert_eq!(
        &tokio::fs::read(next.source_image.as_ref().unwrap())
            .await
            .unwrap()[4096..4102],
        b"unused"
    );
}

#[tokio::test]
async fn bounded_inventory_preserves_profile_caps_and_completion_order_across_root_refill() {
    use runner_types::types::{
        HOME_AFFINITY_VERSION, HeldHomeState, HomeCacheCapability, MAX_HELD_HOME_STATES,
        MAX_HOME_CACHES_PER_REUSE_KEY,
    };
    use std::collections::BTreeMap;

    let f = Fixture::new().await;
    let original = f.commit("template", b"home", "2026-01-01T00:00:00Z").await;
    let mut expected = vec![HeldHomeState {
        reuse_key: "template".into(),
        last_completed_at: original.last_completed_at.clone(),
        home_caches: vec![HomeCacheCapability {
            source_run_id: original.image_generation.parse().unwrap(),
            profile: PROFILE.into(),
            home_affinity_version: HOME_AFFINITY_VERSION,
        }],
    }];
    let profiles = (0..=MAX_HOME_CACHES_PER_REUSE_KEY)
        .map(|index| format!("vm0/profile-{index:02}"))
        .collect::<Vec<_>>();
    let mut metadata = original;
    let mut metadata_bytes = Vec::new();
    let mut seed = |reuse_key: &str, profile: &str, completed_at: &str| {
        profile.clone_into(&mut metadata.profile_name);
        reuse_key.clone_into(&mut metadata.reuse_key);
        completed_at.clone_into(&mut metadata.last_completed_at);
        let generation = f.seed_inventory_image(&mut metadata, &mut metadata_bytes);
        expected.push(HeldHomeState {
            reuse_key: reuse_key.into(),
            last_completed_at: completed_at.into(),
            home_caches: vec![HomeCacheCapability {
                source_run_id: generation,
                profile: profile.into(),
                home_affinity_version: HOME_AFFINITY_VERSION,
            }],
        });
    };
    for index in 0..=MAX_HELD_HOME_STATES {
        seed(
            &format!("group-{index:04}"),
            PROFILE,
            "2026-02-01T00:00:00Z",
        );
    }
    for (index, profile) in profiles.iter().enumerate() {
        seed(
            "shared",
            profile,
            if index == MAX_HOME_CACHES_PER_REUSE_KEY {
                "2026-04-01T00:00:00Z"
            } else {
                "2026-03-01T00:00:00Z"
            },
        );
    }
    drop(metadata);
    drop(metadata_bytes);
    let configured = profiles
        .iter()
        .map(|profile| (profile.as_str(), SIZE))
        .chain([(PROFILE, SIZE)])
        .collect::<BTreeMap<_, _>>();
    f.cache.reset_held_state_root_scan_count();
    let inventory = f.cache.home_cache_inventory_for_profiles(&configured).await;
    assert!(!inventory.incomplete);
    assert!(inventory.truncated);
    let states = inventory.states();
    assert_eq!(states, cap_held_home_states(expected));
    assert_eq!(f.cache.held_state_root_scan_count(), 2);
    assert!(inventory.completion_times.len() <= MAX_HELD_HOME_STATES);
    assert!(inventory.entries.len() <= MAX_HELD_HOME_STATES * MAX_HOME_CACHES_PER_REUSE_KEY);
    let shared = states
        .into_iter()
        .find(|state| state.reuse_key == "shared")
        .unwrap();
    assert_eq!(shared.last_completed_at, "2026-04-01T00:00:00Z");
    assert_eq!(shared.home_caches.len(), MAX_HOME_CACHES_PER_REUSE_KEY);
    assert_eq!(inventory.projected_cache_keys().len(), MAX_HELD_HOME_STATES);
}

#[tokio::test]
async fn keyed_inventory_validates_current_authority_without_scanning_independent_entries() {
    use super::super::snapshot::HomeCacheStateSnapshot;
    use std::collections::{BTreeMap, BTreeSet};
    use std::time::Duration;

    #[derive(Debug, PartialEq, Eq)]
    enum Scenario {
        Removed,
        Malformed,
        Foreign,
        Replaced,
        SymlinkedEntry,
        Busy,
        OldGeneration,
    }
    for scenario in [
        Scenario::Removed,
        Scenario::Malformed,
        Scenario::Foreign,
        Scenario::Replaced,
        Scenario::SymlinkedEntry,
        Scenario::Busy,
        Scenario::OldGeneration,
    ] {
        let f = Fixture::new().await;
        let committed = f.commit("changed", b"home", "2026-10-09T09:00:00Z").await;
        f.commit("independent", b"other", "2026-10-09T09:01:00Z")
            .await;
        let profiles = BTreeMap::from([(PROFILE, SIZE)]);
        let snapshot = HomeCacheStateSnapshot::new();
        let token = snapshot.begin_home_cache_refresh();
        snapshot.finish_home_cache_refresh(
            token,
            f.cache.home_cache_inventory_for_profiles(&profiles).await,
        );
        let key = f.key("changed");
        let metadata = f.cache.entry_paths(&key).metadata();
        let mut watcher = HomeCacheWatcher::new(f.cache.clone()).await.unwrap();
        let mut busy_lease = None;
        match scenario {
            Scenario::Removed => tokio::fs::remove_file(&metadata).await.unwrap(),
            Scenario::Malformed => tokio::fs::write(&metadata, b"{broken").await.unwrap(),
            Scenario::Foreign => {
                let mut value = serde_json::to_value(&committed).unwrap();
                value["cacheScope"] = serde_json::json!("another-group");
                tokio::fs::write(&metadata, serde_json::to_vec(&value).unwrap())
                    .await
                    .unwrap();
            }
            Scenario::Replaced => {
                let image = f.image("changed", &committed);
                tokio::fs::rename(&image, f.dir.path().join("old-image"))
                    .await
                    .unwrap();
                write_image(&image, b"replacement", SIZE);
            }
            Scenario::SymlinkedEntry => {
                let entry = f.cache.entry_paths(&key).entry_dir().to_owned();
                let relocated = f.dir.path().join("relocated-entry");
                tokio::fs::rename(&entry, &relocated).await.unwrap();
                tokio::fs::symlink(&relocated, &entry).await.unwrap();
                let change = tokio::time::timeout(Duration::from_secs(5), watcher.next_change())
                    .await
                    .unwrap()
                    .unwrap();
                assert_eq!(change.dirty_cache_keys, BTreeSet::from([key.clone()]));
                assert!(!change.requires_full_reconcile);
                let full = f.cache.home_cache_inventory_for_profiles(&profiles).await;
                assert_eq!(full.states().len(), 1);
                assert_eq!(full.states()[0].reuse_key, "independent");
            }
            Scenario::Busy => busy_lease = Some(f.lease("changed").await),
            Scenario::OldGeneration => {
                let old = f
                    .cache
                    .entry_paths(&key)
                    .image(&RunId::new_v4().to_string())
                    .unwrap();
                write_image(&old, b"old", SIZE);
                tokio::fs::remove_file(old).await.unwrap();
                let change = tokio::time::timeout(Duration::from_secs(5), watcher.next_change())
                    .await
                    .unwrap()
                    .unwrap();
                assert_eq!(change.dirty_cache_keys, BTreeSet::from([key.clone()]));
                assert!(!change.requires_full_reconcile);
            }
        }
        let change = HomeCacheChange {
            observed_at: tokio::time::Instant::now(),
            dirty_cache_keys: BTreeSet::from([key.clone()]),
            requires_full_reconcile: false,
        };
        snapshot.note_home_cache_change(&change);
        let token = snapshot.begin_home_cache_refresh();
        f.cache.reset_held_state_root_scan_count();
        let updates = f
            .cache
            .revalidate_home_cache_keys(&profiles, &change.dirty_cache_keys)
            .await;
        assert_eq!(updates.busy_keys.contains(&key), scenario == Scenario::Busy);
        let result = snapshot.finish_home_cache_key_updates(token, updates);
        let keys = result
            .states
            .iter()
            .map(|state| state.reuse_key.as_str())
            .collect::<BTreeSet<_>>();
        let expected = if scenario == Scenario::OldGeneration {
            BTreeSet::from(["changed", "independent"])
        } else {
            BTreeSet::from(["independent"])
        };
        assert_eq!(keys, expected, "{scenario:?}");
        assert!(!result.needs_reconcile, "{scenario:?}");
        assert_eq!(f.cache.held_state_root_scan_count(), 0, "{scenario:?}");
        if let Some(lease) = busy_lease {
            drop(lease);
            let updates = f
                .cache
                .revalidate_home_cache_keys(&profiles, &change.dirty_cache_keys)
                .await;
            assert!(updates.entries.get(&key).unwrap().is_some());
        }
    }
}

#[tokio::test]
async fn replacing_the_selecting_commit_rejects_handoff_without_deleting_its_replacement() {
    let f = Fixture::new().await;
    f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let mut lease = f.lease("thread").await;
    let metadata = f.cache.entry_paths(&f.key("thread")).metadata();
    let bytes = tokio::fs::read(&metadata).await.unwrap();
    tokio::fs::rename(&metadata, f.dir.path().join("original-metadata"))
        .await
        .unwrap();
    tokio::fs::write(&metadata, &bytes).await.unwrap();
    assert!(lease.home_drive_config().await.is_err());
    assert!(
        lease.home_drive_config().await.is_err(),
        "a rejected handoff cannot silently become fresh"
    );
    assert!(
        !lease
            .invalidate(RunId::new_v4(), "handoff_rejected")
            .await
            .unwrap()
    );
    drop(lease);
    assert_eq!(tokio::fs::read(metadata).await.unwrap(), bytes);
    assert!(f.lease("thread").await.is_cache_hit());
}

#[tokio::test]
async fn accepted_revocation_keeps_entry_and_pins_after_observer_loss_and_is_joined() {
    use std::time::Duration;
    let mut f = Fixture::new().await;
    let original = f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    let gate = HomeImageHandoffTestGate::default();
    let _release = gate.release_on_drop();
    f.cache = f.cache.with_handoff_test_gate(gate.clone());
    let mut lease = f.lease("thread").await;
    let pending = tokio::spawn(async move { lease.home_drive_config().await });
    gate.wait_entered(Duration::from_secs(10)).await;
    pending.abort();
    assert!(pending.await.unwrap_err().is_cancelled());
    assert_eq!(
        f.lease("thread").await.result(),
        HomeCacheCheckoutResult::LockBusy
    );
    assert_eq!(f.cache.gc(false).await.unwrap(), 0);
    assert!(f.cache.entry_paths(&f.key("thread")).metadata().exists());
    assert!(f.image("thread", &original).exists());
    let drain = f.cache.drain_checkout_handoffs();
    tokio::pin!(drain);
    assert!(futures_util::poll!(&mut drain).is_pending());
    gate.release();
    tokio::time::timeout(Duration::from_secs(10), drain)
        .await
        .unwrap();
    assert!(!f.cache.entry_paths(&f.key("thread")).metadata().exists());
    // Wait for the completed result's custody to retire, then publish a later
    // generation. No accepted unlink may touch that new selecting commit.
    let lock = runner_host::lock::acquire(f.cache.entry_lock_path(&f.key("thread")))
        .await
        .unwrap();
    drop(lock);
    let newer = f
        .commit("thread", b"new-home", "2026-10-09T09:01:00Z")
        .await;
    assert_ne!(newer.image_generation, original.image_generation);
    assert_eq!(
        f.metadata("thread").await.image_generation,
        newer.image_generation
    );
}

#[tokio::test]
async fn identity_partitions_cannot_checkout_another_home() {
    let f = Fixture::new().await;
    f.commit("thread", b"home", "2026-10-09T09:00:00Z").await;
    for (profile, rootfs, reuse, size) in [
        ("other", ROOTFS, "thread", SIZE),
        (PROFILE, ROOTFS, "other-thread", SIZE),
        (PROFILE, ROOTFS, "thread", SIZE * 2),
    ] {
        let lease = f
            .cache
            .prepare(HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: profile,
                    rootfs_hash: rootfs,
                    reuse_key: Some(reuse),
                    working_dir: CWD,
                    image_size_bytes: size,
                },
                home_drive_required: true,
            })
            .await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Miss);
        assert!(lease.previous_storage().is_none());
    }
    let other = HomeImageCache::shared(
        f.paths.clone(),
        &runner_host::paths::HomePaths::with_root(f.dir.path().join("host")),
        "other-group",
    );
    let lease = other
        .prepare(HomeImagePrepareRequest {
            identity: HomeImageLeaseIdentity {
                run_id: RunId::new_v4(),
                sandbox_id: sandbox::SandboxId::new_v4(),
                profile_name: PROFILE,
                rootfs_hash: ROOTFS,
                reuse_key: Some("thread"),
                working_dir: CWD,
                image_size_bytes: SIZE,
            },
            home_drive_required: true,
        })
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Miss);
}

#[tokio::test]
async fn no_key_unsafe_cwd_and_reserve_pressure_are_safe_nonfatal_misses() {
    let f = Fixture::new().await;
    for (cwd, reuse, expected) in [
        (CWD, None, HomeCacheCheckoutResult::NoReuseKey),
        (
            "/home/user/../other",
            Some("thread"),
            HomeCacheCheckoutResult::InvalidWorkingDir,
        ),
    ] {
        let lease = f
            .cache
            .prepare(HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: reuse,
                    working_dir: cwd,
                    image_size_bytes: SIZE,
                },
                home_drive_required: true,
            })
            .await;
        assert_eq!(lease.result(), expected);
        assert!(!lease.is_cache_hit());
    }
    let pressure = HomeImageCache::new_with_fs_stats(
        f.paths.clone(),
        FsStats {
            total_bytes: 100 * GIB,
            available_bytes: 1,
            ..FsStats::default()
        },
    );
    let lease = pressure
        .prepare(HomeImagePrepareRequest {
            identity: HomeImageLeaseIdentity {
                run_id: RunId::new_v4(),
                sandbox_id: sandbox::SandboxId::new_v4(),
                profile_name: PROFILE,
                rootfs_hash: ROOTFS,
                reuse_key: Some("thread"),
                working_dir: CWD,
                image_size_bytes: SIZE,
            },
            home_drive_required: true,
        })
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::DiskPressure);
}

#[tokio::test]
async fn pressured_hit_remains_owned_during_gc() {
    use std::time::Duration;
    let mut f = Fixture::new().await;
    let selected = f
        .commit("selected", b"selected-bytes", "2026-10-09T09:00:00Z")
        .await;
    let other = f
        .commit("other", b"other-bytes", "2026-10-09T09:00:01Z")
        .await;
    f.cache = f.cache_under_pressure();
    let mut lease = tokio::time::timeout(Duration::from_secs(10), f.lease("selected"))
        .await
        .unwrap();
    assert!(lease.is_cache_hit());
    let config = lease.home_drive_config().await.unwrap().unwrap();
    assert_eq!(config.space_reserve, HOME_IMAGE_SPACE_RESERVE);
    let Some(sandbox::HomeDriveSeedImage::Move(source)) = config.seed_image else {
        panic!("pressured hit must expose its owned Move seed");
    };
    let expected = tokio::fs::read(&source).await.unwrap();
    assert_eq!(&expected[4096..4110], b"selected-bytes");
    assert_eq!(f.cache.gc_root_scan_count(), 0);
    let cache = f.cache.clone();
    let gc = tokio::spawn(async move { cache.gc(false).await });
    assert!(
        tokio::time::timeout(Duration::from_secs(10), gc)
            .await
            .unwrap()
            .unwrap()
            .unwrap()
            > 0
    );
    assert!(!f.image("other", &other).exists());
    assert_eq!(source, f.image("selected", &selected));
    assert_eq!(tokio::fs::read(&source).await.unwrap(), expected);
    let active = f.dir.path().join("consumed/home.ext4");
    std::fs::create_dir_all(active.parent().unwrap()).unwrap();
    std::fs::rename(&source, &active).unwrap();
    assert_eq!(tokio::fs::read(active).await.unwrap(), expected);
}

#[tokio::test]
async fn pressured_miss_does_not_start_reclamation() {
    use std::time::Duration;
    let mut f = Fixture::new().await;
    let unrelated = f
        .commit("other", b"keep-other", "2026-10-09T09:00:00Z")
        .await;
    f.cache = f.cache_under_pressure();
    let mut lease = tokio::time::timeout(Duration::from_secs(10), f.lease("missing"))
        .await
        .unwrap();
    assert_eq!(lease.result(), HomeCacheCheckoutResult::DiskPressure);
    let config = lease.home_drive_config().await.unwrap().unwrap();
    assert!(config.seed_image.is_none());
    assert_eq!(config.space_reserve, HOME_IMAGE_SPACE_RESERVE);
    assert_eq!(f.cache.gc_root_scan_count(), 0);
    assert!(f.image("other", &unrelated).exists());
}

#[tokio::test]
async fn pressured_entry_wait_cancellation_preserves_commit_and_unlocks_for_retry() {
    use std::time::Duration;
    let mut f = Fixture::new().await;
    let committed = f
        .commit("thread", b"cancel-safe", "2026-10-09T09:00:00Z")
        .await;
    f.cache = f.cache_under_pressure();
    let entry = runner_host::lock::acquire(f.cache.entry_lock_path(&f.key("thread")))
        .await
        .unwrap();
    let gate = HomeImagePrepareLockTestGate::default();
    let immediate = tokio::time::timeout(
        Duration::from_secs(10),
        f.cache.prepare_with_policy(
            HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some("thread"),
                    working_dir: CWD,
                    image_size_bytes: SIZE,
                },
                home_drive_required: true,
            },
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        ),
    )
    .await
    .unwrap();
    assert_eq!(immediate.result(), HomeCacheCheckoutResult::LockBusy);
    let cache = f.cache.clone().with_prepare_lock_test_gate(gate.clone());
    let pending = tokio::spawn(async move {
        cache
            .prepare(HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some("thread"),
                    working_dir: CWD,
                    image_size_bytes: SIZE,
                },
                home_drive_required: true,
            })
            .await
    });
    gate.wait_entered(Duration::from_secs(10)).await;
    pending.abort();
    assert!(matches!(pending.await, Err(error) if error.is_cancelled()));
    assert!(f.cache.entry_paths(&f.key("thread")).metadata().exists());
    assert_eq!(
        &tokio::fs::read(f.image("thread", &committed))
            .await
            .unwrap()[4096..4107],
        b"cancel-safe"
    );
    drop(entry);
    let lease = tokio::time::timeout(Duration::from_secs(10), f.lease("thread"))
        .await
        .unwrap();
    assert!(lease.is_cache_hit());
    drop(lease);
    assert!(matches!(
        runner_host::lock::try_acquire_or_busy(f.cache.entry_lock_path(&f.key("thread")))
            .await
            .unwrap(),
        runner_host::lock::TryLock::Acquired(_)
    ));
}

#[tokio::test]
async fn incompatible_memory_layout_starts_with_a_fresh_home_on_upgrade_or_rollback() {
    for version in [3, CACHE_FORMAT_VERSION + 1] {
        let f = Fixture::new().await;
        let mut metadata = f
            .commit("thread", b"foreign layout", "2026-10-28T00:00:00Z")
            .await;
        let old_image = f.image("thread", &metadata);
        metadata.format_version = version;
        let path = f.cache.entry_paths(&f.key("thread")).metadata();
        tokio::fs::write(path, serde_json::to_vec(&metadata).unwrap())
            .await
            .unwrap();
        let lease = f.lease("thread").await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Miss);
        assert!(!old_image.exists());
        assert!(
            f.cache.entry_lock_path(&f.key("thread")).exists(),
            "active lease returned after invalid-metadata cleanup must keep its lock file"
        );
    }
}

#[tokio::test]
async fn inventory_and_revalidation_do_not_create_locks_and_skip_foreign_scopes() {
    use runner_host::paths::HomePaths;
    use std::collections::{BTreeMap, BTreeSet};

    let f = Fixture::new().await;
    let foreign_cache = HomeImageCache::shared(
        f.paths.clone(),
        &HomePaths::with_root(f.dir.path().join("host")),
        "foreign-runner-scope",
    );
    f.commit("mine", b"mine", "2026-10-19T10:00:00Z").await;
    f.commit("mine-with-lock", b"locked", "2026-10-19T10:00:30Z")
        .await;

    // Commit an entry under a different cache scope in the same shared cache dir.
    let foreign_run = RunId::new_v4();
    let foreign_sandbox = sandbox::SandboxId::new_v4();
    let foreign_lease = foreign_cache
        .lease_active(HomeImageLeaseRequest {
            identity: HomeImageLeaseIdentity {
                run_id: foreign_run,
                sandbox_id: foreign_sandbox,
                profile_name: PROFILE,
                rootfs_hash: ROOTFS,
                reuse_key: Some("theirs"),
                working_dir: CWD,
                image_size_bytes: SIZE,
            },
            home_drive_available: true,
        })
        .await;
    write_image(
        &f.paths.active_home_image(&foreign_sandbox),
        b"theirs",
        SIZE,
    );
    assert!(
        foreign_lease
            .promote(
                foreign_run,
                HomeCacheTerminalStatus::Success,
                "2026-10-19T10:01:00Z".to_owned(),
                &StorageFingerprints::default(),
            )
            .await
            .unwrap()
    );

    let mine_key = f.key("mine");
    let mine_with_lock_key = f.key("mine-with-lock");
    let foreign_key = foreign_cache.scoped_cache_key(PROFILE, "theirs", SIZE);
    let deleted_key = f.key("deleted");
    for key in [&mine_key, &foreign_key, &deleted_key] {
        let _ = std::fs::remove_file(f.cache.entry_lock_path(key));
    }
    assert!(
        f.cache.entry_lock_path(&mine_with_lock_key).exists(),
        "test setup keeps one existing lock to exercise ExistingTryLock::Acquired"
    );

    let profiles = BTreeMap::from([(PROFILE, SIZE)]);
    f.cache.reset_inventory_key_probe_count();
    let inventory = f.cache.home_cache_inventory_for_profiles(&profiles).await;
    let discovered: BTreeSet<String> = inventory
        .states()
        .into_iter()
        .map(|state| state.reuse_key)
        .collect();
    assert_eq!(
        discovered,
        BTreeSet::from(["mine".to_owned(), "mine-with-lock".to_owned()])
    );
    assert_eq!(
        f.cache.inventory_key_probe_count(),
        2,
        "foreign-scope entry must be skipped without probing its lock"
    );
    for key in [&mine_key, &foreign_key, &deleted_key] {
        assert!(
            !f.cache.entry_lock_path(key).exists(),
            "inventory scan must not create missing lock for {key}"
        );
    }

    let keys = BTreeSet::from([mine_key.clone(), deleted_key.clone()]);
    let updates = f.cache.revalidate_home_cache_keys(&profiles, &keys).await;
    assert_eq!(
        updates.entries[&mine_key].as_ref().unwrap().reuse_key,
        "mine"
    );
    assert!(updates.entries[&deleted_key].is_none());
    assert!(
        !f.cache.entry_lock_path(&mine_key).exists(),
        "revalidation must not create missing lock for valid entry"
    );
    assert!(
        !f.cache.entry_lock_path(&deleted_key).exists(),
        "revalidation must not create lock for deleted entry"
    );
}

#[tokio::test]
async fn whole_entry_removal_retires_lock_while_active_lease_invalidation_preserves_it() {
    let f = Fixture::new().await;

    // 1. Whole-entry GC dry-run neither creates nor deletes locks; live GC retires the lock.
    f.commit("stale", b"stale", "2026-10-19T10:00:00Z").await;
    f.commit("stale-nolock", b"stale", "2026-10-19T10:00:10Z")
        .await;
    let stale_key = f.key("stale");
    let stale_nolock_key = f.key("stale-nolock");
    tokio::fs::remove_file(f.cache.entry_paths(&stale_key).metadata())
        .await
        .unwrap();
    tokio::fs::remove_file(f.cache.entry_paths(&stale_nolock_key).metadata())
        .await
        .unwrap();
    tokio::fs::remove_file(f.cache.entry_lock_path(&stale_nolock_key))
        .await
        .unwrap();
    assert!(f.cache.entry_lock_path(&stale_key).exists());
    assert!(!f.cache.entry_lock_path(&stale_nolock_key).exists());
    assert!(f.cache.gc(true).await.unwrap() > 0);
    assert!(
        f.cache.entry_lock_path(&stale_key).exists(),
        "dry-run GC must not remove an existing entry lock"
    );
    assert!(
        !f.cache.entry_lock_path(&stale_nolock_key).exists(),
        "dry-run GC must not create a missing entry lock"
    );
    assert!(f.cache.gc(false).await.unwrap() > 0);
    assert!(!f.cache.entry_paths(&stale_key).entry_dir().exists());
    assert!(!f.cache.entry_paths(&stale_nolock_key).entry_dir().exists());
    assert!(
        !f.cache.entry_lock_path(&stale_key).exists(),
        "gc_whole_cache_entry must retire the entry lock"
    );
    assert!(
        !f.cache.entry_lock_path(&stale_nolock_key).exists(),
        "gc_whole_cache_entry must retire any lock acquired during removal"
    );

    // 2. Consuming promotion abandon retires the lock file.
    f.commit("abandoned", b"abandoned", "2026-10-19T10:01:00Z")
        .await;
    let abandoned_key = f.key("abandoned");
    let mut lease = f.lease("abandoned").await;
    let _ = lease.home_drive_config().await.unwrap();
    let promotion = lease
        .into_promotion_context(HomeImagePromotionRequest {
            run_id: RunId::new_v4(),
            sandbox_id: sandbox::SandboxId::new_v4(),
            terminal_status: HomeCacheTerminalStatus::NonzeroExit,
            completed_at: "2026-10-19T10:02:00Z".to_owned(),
            storage_fingerprints: StorageFingerprints::default(),
        })
        .unwrap();
    assert!(promotion.abandon_unpublished("test_abandon").await.unwrap());
    assert!(!f.cache.entry_paths(&abandoned_key).entry_dir().exists());
    assert!(
        !f.cache.entry_lock_path(&abandoned_key).exists(),
        "abandon_unpublished must retire the entry lock after invalidating the entry"
    );

    // 3. Consuming invalidate_current retires the lock file.
    f.commit("invalidated", b"invalidated", "2026-10-19T10:03:00Z")
        .await;
    let invalidated_key = f.key("invalidated");
    let mut lease = f.lease("invalidated").await;
    let _ = lease.home_drive_config().await.unwrap();
    let promotion = lease
        .into_promotion_context(HomeImagePromotionRequest {
            run_id: RunId::new_v4(),
            sandbox_id: sandbox::SandboxId::new_v4(),
            terminal_status: HomeCacheTerminalStatus::NonzeroExit,
            completed_at: "2026-10-19T10:04:00Z".to_owned(),
            storage_fingerprints: StorageFingerprints::default(),
        })
        .unwrap();
    assert!(
        promotion
            .invalidate_current("test_invalidate_current")
            .await
            .unwrap()
    );
    assert!(!f.cache.entry_paths(&invalidated_key).entry_dir().exists());
    assert!(
        !f.cache.entry_lock_path(&invalidated_key).exists(),
        "invalidate_current must retire the entry lock after invalidating the entry"
    );

    // 4. Active lease invalidate(&self) keeps the entry lock file while lease is live.
    f.commit("active", b"active", "2026-10-19T10:05:00Z").await;
    let active_key = f.key("active");
    let mut lease = f.lease("active").await;
    let _ = lease.home_drive_config().await.unwrap();
    assert!(
        lease
            .invalidate(RunId::new_v4(), "test_active_invalidate")
            .await
            .unwrap()
    );
    assert!(!f.cache.entry_paths(&active_key).entry_dir().exists());
    assert!(
        f.cache.entry_lock_path(&active_key).exists(),
        "active HomeImageLease::invalidate(&self) must keep its entry lock file"
    );
    drop(lease);
}
