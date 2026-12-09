use std::collections::{HashMap, HashSet};

use api_contracts::generated::types::runners::storage::ArtifactEntryMissingRootPolicy;

use super::{ArchiveSource, ArtifactAction, StorageAction, build_storage_plan};
use crate::storage_fingerprints::{StorageFingerprint, StorageFingerprints};
use runner_types::storage_manifest::{ArtifactEntry, StorageEntry, StorageManifest};

fn storage(mount_path: &str, name: &str, version: &str) -> StorageEntry {
    StorageEntry {
        template_guidance: None,
        name: name.into(),
        mount_path: mount_path.into(),
        vas_storage_name: name.into(),
        vas_version_id: version.into(),
        archive_url: format!("https://example.com/{name}/{version}.tar.gz"),
        archive_size: None,
    }
}

fn artifact(mount_path: &str, name: &str, version: &str, empty: bool) -> ArtifactEntry {
    ArtifactEntry {
        mount_path: mount_path.into(),
        vas_storage_name: name.into(),
        vas_storage_id: format!("{name}-id"),
        vas_version_id: version.into(),
        archive_url: (!empty).then(|| format!("https://example.com/{name}/{version}.tar.gz")),
        empty: empty.then_some(true),
        missing_root_policy: Some(ArtifactEntryMissingRootPolicy::PreserveParentVersion),
        archive_size: None,
    }
}

fn manifest(storages: Vec<StorageEntry>, artifacts: Vec<ArtifactEntry>) -> StorageManifest {
    StorageManifest {
        storages,
        artifacts,
    }
}

#[test]
fn reused_home_inline_allows_isolated_multi_entry_and_rejects_unsafe_layouts() {
    use crate::storage_cache::PendingGuestArchives;

    let skill = "/home/user/skill";
    let cases = [
        ("/home/user/output", skill, "v1", false, true),
        ("/home/user", skill, "v1", false, false),
        ("/home/user/child/../output", skill, "v1", false, false),
        ("/home/user/skill/output", skill, "v1", false, false),
        ("/tmp/vm0-storage-cache/output", skill, "v1", false, false),
        ("/home/user/output", "/mnt/skill", "v1", false, false),
        ("/home/user/output", skill, "v2", false, true),
        ("/home/user/output", skill, "v1", true, false),
    ];
    for (target, skill_mount, skill_version, empty, allowed) in cases {
        let before = manifest(vec![storage(skill_mount, "skill", "v1")], vec![]);
        let previous = StorageFingerprints::from_manifest(&before);
        let desired = manifest(
            vec![storage(skill_mount, "skill", skill_version)],
            vec![artifact(target, "artifact", "v2", empty)],
        );
        let plan = build_storage_plan(&desired, Some(&previous)).unwrap();
        assert_eq!(plan.can_retain_home_archives(), allowed, "{target}");
        assert_eq!(
            PendingGuestArchives::mounts_allow_inline(&plan.into_guest_manifest()),
            allowed,
            "{target}"
        );
    }

    // Multiple unchanged ReuseOrRepair artifacts, a changed storage, a changed
    // artifact, an empty artifact, and a removed mount under /home/user stay eligible.
    let mut prev_artifacts = (0..180)
        .map(|i| {
            artifact(
                &format!("/home/user/skills/s-{i}"),
                &format!("s-{i}"),
                "v1",
                false,
            )
        })
        .collect::<Vec<_>>();
    prev_artifacts.push(artifact("/home/user/memory", "memory", "v1", false));
    prev_artifacts.push(artifact("/home/user/removed-art", "removed", "v1", false));
    let before = manifest(
        vec![
            storage("/home/user/kept-storage", "kept", "v1"),
            storage("/home/user/changed-storage", "changed", "v1"),
            storage("/home/user/removed-storage", "old", "v1"),
        ],
        prev_artifacts,
    );
    let previous = StorageFingerprints::from_manifest(&before);
    let mut next_artifacts = (0..180)
        .map(|i| {
            artifact(
                &format!("/home/user/skills/s-{i}"),
                &format!("s-{i}"),
                "v1",
                false,
            )
        })
        .collect::<Vec<_>>();
    next_artifacts.push(artifact("/home/user/memory", "memory", "v2", false));
    next_artifacts.push(artifact("/home/user/scratch", "scratch", "v1", true));
    let desired = manifest(
        vec![
            storage("/home/user/kept-storage", "kept", "v1"),
            storage("/home/user/changed-storage", "changed", "v2"),
        ],
        next_artifacts,
    );
    let plan = build_storage_plan(&desired, Some(&previous)).unwrap();
    assert!(plan.can_retain_home_archives());
    assert!(PendingGuestArchives::mounts_allow_inline(
        &plan.into_guest_manifest()
    ));

    // Warm storage-only download with zero artifacts is also eligible.
    let storage_only_prev = StorageFingerprints::from_manifest(&manifest(
        vec![storage("/home/user/s1", "s1", "v1")],
        vec![],
    ));
    let storage_only_plan = build_storage_plan(
        &manifest(vec![storage("/home/user/s1", "s1", "v2")], vec![]),
        Some(&storage_only_prev),
    )
    .unwrap();
    assert!(storage_only_plan.can_retain_home_archives());
    assert!(PendingGuestArchives::mounts_allow_inline(
        &storage_only_plan.into_guest_manifest()
    ));

    // A removed mount that overlaps a preserved mount or sits outside /home/user is rejected.
    for bad_removed in ["/home/user/kept-storage/nested", "/mnt/removed"] {
        let overlap_prev = StorageFingerprints::from_manifest(&manifest(
            vec![
                storage("/home/user/kept-storage", "kept", "v1"),
                storage(bad_removed, "old", "v1"),
            ],
            vec![],
        ));
        let overlap_plan = build_storage_plan(
            &manifest(
                vec![
                    storage("/home/user/kept-storage", "kept", "v1"),
                    storage("/home/user/changed", "changed", "v2"),
                ],
                vec![],
            ),
            Some(&overlap_prev),
        )
        .unwrap();
        assert!(!overlap_plan.can_retain_home_archives(), "{bad_removed}");
        assert!(
            !PendingGuestArchives::mounts_allow_inline(&overlap_plan.into_guest_manifest()),
            "{bad_removed}"
        );
    }
}

#[test]
fn fresh_and_reused_empty_have_distinct_cleanup_semantics() {
    let manifest = manifest(vec![storage("/data", "data", "v1")], Vec::new());

    let fresh = build_storage_plan(&manifest, None).unwrap();
    let reused = build_storage_plan(&manifest, Some(&StorageFingerprints::default())).unwrap();

    assert!(fresh.cleanup_paths.is_empty());
    assert_eq!(reused.cleanup_paths, ["/data"]);
    assert!(matches!(
        fresh.storages[0].action,
        StorageAction::Download { .. }
    ));
    assert!(matches!(
        reused.storages[0].action,
        StorageAction::Download { .. }
    ));
}

#[test]
fn unchanged_storage_reuses_without_guest_work() {
    let manifest = manifest(vec![storage("/data", "data", "v1")], Vec::new());
    let previous = StorageFingerprints {
        storages: HashMap::from([("/data".into(), StorageFingerprint::new("data", "v1"))]),
        artifacts: HashMap::new(),
    };

    let plan = build_storage_plan(&manifest, Some(&previous)).unwrap();

    assert!(matches!(
        plan.storages[0].action,
        StorageAction::ReuseExisting
    ));
    assert!(!plan.requires_guest_work());
    assert!(plan.cache_candidates().is_empty());
    let wire = plan.into_guest_manifest();
    assert!(wire.storages[0].cached);
    assert_eq!(wire.storages[0].archive_url, None);
}

#[test]
fn template_guidance_retains_its_profile_through_archive_cache_and_home_reuse() {
    use guest_contracts::storage_manifest::{
        TEMPLATE_GUIDANCE_STORAGE_NAME, TemplateGuidanceReference,
    };
    let path = "/home/user/workspace/generated/user-template/859550cb-28ad-47ef-8728-f6b3849f8c55";
    let hash = "a".repeat(64);
    let reference = TemplateGuidanceReference {
        sha256: hash.clone(),
        archive_bytes: 40 * 1024 * 1024,
    };
    let mut entry = storage(path, TEMPLATE_GUIDANCE_STORAGE_NAME, &hash);
    entry.archive_size = Some(reference.archive_bytes);
    entry.template_guidance = Some(reference.clone());
    let source = manifest(vec![entry], Vec::new());
    let plan = build_storage_plan(&source, None).unwrap();
    let handle = plan.cache_candidates()[0].handle;
    assert!(!plan.is_decoded_download(handle));
    assert!(plan.decoded_mount(handle).is_none());
    let wire = plan.into_guest_manifest();
    assert_eq!(
        wire.storages[0].template_guidance.as_ref(),
        Some(&reference)
    );
    assert!(!wire.storages[0].cached);

    let previous = StorageFingerprints {
        storages: HashMap::from([(
            path.to_owned(),
            StorageFingerprint::new(TEMPLATE_GUIDANCE_STORAGE_NAME, &hash),
        )]),
        artifacts: HashMap::new(),
    };
    let reused = build_storage_plan(&source, Some(&previous)).unwrap();
    assert!(reused.cleanup_paths.is_empty());
    let wire = reused.into_guest_manifest();
    assert!(wire.storages[0].cached);
    assert_eq!(
        wire.storages[0].template_guidance.as_ref(),
        Some(&reference)
    );

    // Explicit later parent overlays remain authoritative on a warm filesystem.
    let mut overridden = source.clone();
    overridden
        .storages
        .push(storage("/home/user/workspace", "workspace", "v1"));
    let fingerprints = StorageFingerprints::from_manifest(&overridden);
    let warm = build_storage_plan(&overridden, Some(&fingerprints)).unwrap();
    assert!(!warm.requires_guest_work());
    let wire = warm.into_guest_manifest();
    assert!(wire.storages.iter().all(|entry| entry.cached));
}

#[test]
fn decoded_admission_selects_non_overlapping_storage_and_artifact_downloads() {
    let source = manifest(
        vec![storage("/ordinary", "ordinary", "v1")],
        vec![artifact("/artifact", "artifact", "v1", false)],
    );
    let plan = build_storage_plan(&source, None).unwrap();
    let selected: Vec<_> = plan
        .cache_candidates()
        .iter()
        .filter_map(|candidate| plan.decoded_mount(candidate.handle))
        .collect();
    assert_eq!(selected, ["/ordinary", "/artifact"]);
    for overlap in ["/ordinary/child", "/ordinary/child/../nested", "/"] {
        let source = manifest(
            vec![storage("/ordinary", "ordinary", "v1")],
            vec![artifact(overlap, "artifact", "v1", false)],
        );
        let plan = build_storage_plan(&source, None).unwrap();
        assert!(
            plan.cache_candidates()
                .iter()
                .all(|candidate| plan.decoded_mount(candidate.handle).is_none())
        );
    }
}

#[test]
fn decoded_artifact_admission_requires_complete_fresh_identity() {
    for missing in ["name", "storage-id", "version"] {
        let mut entry = artifact("/artifact", "artifact", "v1", false);
        if missing == "name" {
            entry.vas_storage_name.clear();
        } else if missing == "storage-id" {
            entry.vas_storage_id.clear();
        } else {
            entry.vas_version_id.clear();
        }
        let plan = build_storage_plan(&manifest(Vec::new(), vec![entry]), None).unwrap();
        assert!(
            plan.cache_candidates()
                .iter()
                .all(|candidate| plan.decoded_mount(candidate.handle).is_none()),
            "{missing}"
        );
    }

    let fresh = artifact("/artifact", "artifact", "v1", false);
    let previous = StorageFingerprints {
        storages: HashMap::new(),
        artifacts: HashMap::from([(
            "/artifact".into(),
            StorageFingerprint::new("artifact", "v1"),
        )]),
    };
    let plan = build_storage_plan(&manifest(Vec::new(), vec![fresh]), Some(&previous)).unwrap();
    assert!(plan.cache_candidates().is_empty());

    let mut oversized = artifact("/artifact", "artifact", "v1", false);
    oversized.archive_url = Some(format!("https://example.com/{}", "x".repeat(70_000)));
    let plan = build_storage_plan(&manifest(Vec::new(), vec![oversized]), None).unwrap();
    let candidate = plan.cache_candidates().pop().unwrap();
    assert!(!plan.decoded_entry_fits(candidate.handle).unwrap());
}

#[test]
fn decoded_selection_retains_mount_ownership_after_cloning_and_source_staging() {
    let source = manifest(
        vec![
            storage("/ordinary", "ordinary", "v1"),
            storage("/blocked", "blocked", "v1"),
        ],
        vec![artifact("/blocked/child", "artifact", "v1", false)],
    );
    let plan = build_storage_plan(&source, None).unwrap();
    let candidates = plan.cache_candidates();
    let selected: Vec<_> = candidates
        .iter()
        .map(|candidate| plan.decoded_mount(candidate.handle))
        .collect();
    assert_eq!(selected, [Some("/ordinary"), None, None]);
    let mut cloned = plan.clone();
    let candidate = &candidates[0];
    assert!(cloned.stage_archive(
        candidate.handle,
        &candidate.name,
        &candidate.version,
        &candidate.archive_url,
        "file:///staged-ordinary.tar.gz".into(),
    ));
    for candidate in &candidates {
        assert_eq!(
            cloned.decoded_mount(candidate.handle),
            plan.decoded_mount(candidate.handle)
        );
    }
}

#[test]
fn decoded_selection_matches_pairwise_conflicts_for_mixed_entries() {
    use std::path::{Component, Path};
    let paths = [
        "/a", "/a/b", "/a/c", "/a-b", "/a/./b", "/a//b/", "/", "relative", "/a/../b",
    ];
    let valid = |raw: &str| {
        Path::new(raw).is_absolute()
            && !raw.as_bytes().contains(&0)
            && Path::new(raw)
                .components()
                .all(|part| matches!(part, Component::RootDir | Component::Normal(_)))
    };
    for first in paths {
        for second in paths {
            for third in paths {
                let mounts = [first, second, third];
                let source = manifest(
                    vec![
                        storage(first, "first", "v1"),
                        storage(second, "second", "v1"),
                    ],
                    vec![artifact(third, "artifact", "v1", false)],
                );
                let plan = build_storage_plan(&source, None).unwrap();
                for (index, candidate) in plan.cache_candidates().iter().enumerate() {
                    let conflict = mounts.iter().enumerate().any(|(other_index, other)| {
                        index != other_index
                            && (!valid(mounts[index])
                                || !valid(other)
                                || Path::new(mounts[index]).starts_with(other)
                                || Path::new(other).starts_with(mounts[index]))
                    });
                    let expected = (valid(mounts[index]) && !conflict).then_some(mounts[index]);
                    assert_eq!(plan.decoded_mount(candidate.handle), expected, "{mounts:?}");
                }
            }
        }
    }
}

#[test]
fn changed_storage_name_or_version_requires_replacement() {
    let manifest = manifest(vec![storage("/data", "data", "v2")], Vec::new());

    for previous_fingerprint in [
        StorageFingerprint::new("old-name", "v2"),
        StorageFingerprint::new("data", "v1"),
    ] {
        let previous = StorageFingerprints {
            storages: HashMap::from([("/data".into(), previous_fingerprint)]),
            artifacts: HashMap::new(),
        };
        let plan = build_storage_plan(&manifest, Some(&previous)).unwrap();

        assert!(matches!(
            plan.storages[0].action,
            StorageAction::Download { .. }
        ));
        assert_eq!(plan.cleanup_paths, ["/data"]);
    }
}

#[test]
fn tainted_storage_and_changed_artifact_use_replacement_actions() {
    let manifest = manifest(
        vec![storage("/tainted", "tainted", "v1")],
        vec![artifact("/artifact", "artifact", "v2", false)],
    );
    let previous = StorageFingerprints {
        storages: HashMap::from([("/tainted".into(), StorageFingerprint::tainted())]),
        artifacts: HashMap::from([(
            "/artifact".into(),
            StorageFingerprint::new("artifact", "v1"),
        )]),
    };

    let plan = build_storage_plan(&manifest, Some(&previous)).unwrap();
    let cleanup_paths = plan
        .cleanup_paths
        .iter()
        .map(String::as_str)
        .collect::<HashSet<_>>();

    assert!(
        plan.storages
            .iter()
            .all(|entry| matches!(entry.action, StorageAction::Download { .. }))
    );
    assert!(matches!(
        plan.artifacts[0].action,
        ArtifactAction::Download { .. }
    ));
    assert_eq!(cleanup_paths, HashSet::from(["/tainted", "/artifact"]));
}

#[test]
fn artifact_actions_preserve_repair_and_empty_semantics() {
    let manifest = manifest(
        Vec::new(),
        vec![
            artifact("/workspace", "workspace", "v1", false),
            artifact("/memory", "memory", "v1", true),
        ],
    );
    let previous = StorageFingerprints {
        storages: HashMap::new(),
        artifacts: HashMap::from([
            (
                "/workspace".into(),
                StorageFingerprint::new("workspace", "v1"),
            ),
            ("/memory".into(), StorageFingerprint::new("memory", "v1")),
        ]),
    };

    let plan = build_storage_plan(&manifest, Some(&previous)).unwrap();

    assert!(matches!(
        plan.artifacts[0].action,
        ArtifactAction::ReuseOrRepair { .. }
    ));
    assert!(matches!(
        plan.artifacts[1].action,
        ArtifactAction::PrepareEmpty { cached: true }
    ));
    assert!(plan.cache_candidates().is_empty());
    assert!(plan.requires_guest_work());
    let wire = plan.into_guest_manifest();
    assert!(wire.artifacts[0].cached);
    assert!(wire.artifacts[0].archive_url.is_some());
    assert_eq!(
        wire.artifacts[0].missing_root_policy.as_deref(),
        Some("preserveParentVersion")
    );
    assert_eq!(
        wire.artifacts[0].vas_storage_id.as_deref(),
        Some("workspace-id")
    );
    assert!(wire.artifacts[1].cached);
    assert!(wire.artifacts[1].empty);
    assert_eq!(wire.artifacts[1].archive_url, None);
}

#[test]
fn only_current_memory_without_other_storage_work_uses_root_observation() {
    let memory = "/home/user/.codex/memories";
    let memory_entry = artifact(memory, "memory", "v1", false);
    let manifest = manifest(Vec::new(), vec![memory_entry]);
    let previous = StorageFingerprints::from_manifest(&manifest);
    let plan = build_storage_plan(&manifest, Some(&previous)).unwrap();
    assert!(plan.needs_only_memory_root_check(memory));
    assert!(!plan.needs_only_memory_root_check("/home/user/other"));

    let mut changed = manifest.clone();
    changed.artifacts[0].vas_version_id = "v2".into();
    let plan = build_storage_plan(&changed, Some(&previous)).unwrap();
    assert!(!plan.needs_only_memory_root_check(memory));

    let mut tainted = previous.clone();
    tainted
        .artifacts
        .insert(memory.into(), StorageFingerprint::tainted());
    let plan = build_storage_plan(&manifest, Some(&tainted)).unwrap();
    assert!(!plan.needs_only_memory_root_check(memory));

    let mut empty = manifest.clone();
    empty.artifacts[0].empty = Some(true);
    let empty_previous = StorageFingerprints::from_manifest(&empty);
    let plan = build_storage_plan(&empty, Some(&empty_previous)).unwrap();
    assert!(plan.needs_only_memory_root_check(memory));

    empty.artifacts[0].vas_version_id = "v2".into();
    let plan = build_storage_plan(&empty, Some(&empty_previous)).unwrap();
    assert!(!plan.needs_only_memory_root_check(memory));

    let mut workflow = manifest;
    workflow.storages.push(storage(
        "/home/user/.codex/skills/name--wf-demo",
        "workflow",
        "v1",
    ));
    let workflow_previous = StorageFingerprints::from_manifest(&workflow);
    let plan = build_storage_plan(&workflow, Some(&workflow_previous)).unwrap();
    assert!(plan.needs_only_memory_root_check(memory));

    workflow.storages[0].vas_version_id = "v2".into();
    let plan = build_storage_plan(&workflow, Some(&workflow_previous)).unwrap();
    assert!(!plan.needs_only_memory_root_check(memory));
}

#[test]
fn non_empty_artifact_requires_archive_source() {
    let mut artifact = artifact("/workspace", "workspace", "v1", false);
    artifact.archive_url = None;

    let error = build_storage_plan(&manifest(Vec::new(), vec![artifact]), None).unwrap_err();

    assert_eq!(
        error.to_string(),
        "internal error: storage manifest artifact workspace version v1 is missing archiveUrl"
    );
}

#[test]
fn cache_staging_changes_only_archive_source() {
    let manifest = manifest(vec![storage("/data", "data", "v1")], Vec::new());
    let mut plan = build_storage_plan(&manifest, None).unwrap();
    let candidate = plan.cache_candidates().pop().unwrap();

    assert!(!plan.stage_archive(
        candidate.handle,
        "wrong-name",
        &candidate.version,
        &candidate.archive_url,
        "file:///tmp/wrong.tar.gz".into(),
    ));
    assert!(plan.stage_archive(
        candidate.handle,
        &candidate.name,
        &candidate.version,
        &candidate.archive_url,
        "file:///tmp/cached.tar.gz".into(),
    ));

    assert!(matches!(
        plan.storages[0].action,
        StorageAction::Download {
            source: ArchiveSource::GuestStaged(ref url)
        } if url == "file:///tmp/cached.tar.gz"
    ));
    let wire = plan.into_guest_manifest();
    assert!(!wire.storages[0].cached);
    assert_eq!(
        wire.storages[0].archive_url.as_deref(),
        Some("file:///tmp/cached.tar.gz")
    );
}

#[test]
fn fresh_artifact_is_cache_eligible_without_changing_repair_semantics() {
    let manifest = manifest(
        Vec::new(),
        vec![artifact("/workspace", "workspace", "v1", false)],
    );
    let mut plan = build_storage_plan(&manifest, None).unwrap();
    let candidate = plan.cache_candidates().pop().unwrap();

    assert!(plan.stage_archive(
        candidate.handle,
        &candidate.name,
        &candidate.version,
        &candidate.archive_url,
        "file:///tmp/artifact.tar.gz".into(),
    ));

    assert!(matches!(
        plan.artifacts[0].action,
        ArtifactAction::Download {
            source: ArchiveSource::GuestStaged(ref url)
        } if url == "file:///tmp/artifact.tar.gz"
    ));
}

#[test]
fn removed_storage_and_artifact_schedule_stale_cleanup() {
    let previous = StorageFingerprints {
        storages: HashMap::from([("/stale-storage".into(), StorageFingerprint::tainted())]),
        artifacts: HashMap::from([(
            "/stale-artifact".into(),
            StorageFingerprint::new("artifact", "v1"),
        )]),
    };

    let plan = build_storage_plan(&manifest(Vec::new(), Vec::new()), Some(&previous)).unwrap();
    let cleanup_paths = plan
        .cleanup_paths
        .iter()
        .map(String::as_str)
        .collect::<HashSet<_>>();

    assert_eq!(
        cleanup_paths,
        HashSet::from(["/stale-storage", "/stale-artifact"])
    );
}

#[test]
fn planned_mount_inventory_reports_actions_and_only_removed_cleanup_paths() {
    use super::PlannedMountAction;

    let mut reused = storage("/home/user/.gemini/skills/github", "workflow", "v1");
    reused.name = "github".into();
    let mut updated = storage("/home/user/.gemini/skills/slack", "workflow", "v2");
    updated.name = "slack".into();
    let mut stale = storage("/home/user/.gemini/skills/old-skill", "workflow", "v0");
    stale.name = "old-skill".into();

    let before = manifest(
        vec![
            reused.clone(),
            storage("/home/user/.gemini/skills/slack", "workflow", "v1"),
            stale,
        ],
        vec![],
    );
    let previous = StorageFingerprints::from_manifest(&before);
    let desired = manifest(
        vec![reused, updated],
        vec![artifact(
            "/home/user/.gemini/memory",
            "memory",
            "mem-1",
            true,
        )],
    );

    let plan = build_storage_plan(&desired, Some(&previous)).unwrap();
    let inventory = plan.planned_mount_inventory();

    assert_eq!(
        inventory.cleanup_paths,
        vec!["/home/user/.gemini/skills/old-skill"]
    );
    assert_eq!(inventory.entries.len(), 3);
    assert_eq!(inventory.entries[0].name, "memory");
    assert!(inventory.entries[0].writeback);
    assert_eq!(
        inventory.entries[0].action,
        PlannedMountAction::PrepareEmpty { cached: false }
    );
    assert_eq!(inventory.entries[1].name, "github");
    assert_eq!(
        inventory.entries[1].action,
        PlannedMountAction::ReuseExisting
    );
    assert_eq!(inventory.entries[2].name, "slack");
    assert_eq!(inventory.entries[2].action, PlannedMountAction::Download);
}
