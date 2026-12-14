//! Guest-side safety verifier for bounded concurrent storage manifest execution (`0x2B`).
//!
//! Concurrency is strictly opt-in and fail-closed: any malformed input, cleanup path,
//! archive readiness gate, non-decoded follow-up entry, logical mount overlap, symlinked
//! or non-directory ancestor, or bind-mount/submount alias causes the follow-up to fall
//! back to serial queuing behind its predecessor.

use std::collections::HashSet;
use std::path::{Component, Path, PathBuf};

use guest_contracts::storage_files::{self, inline_archives};
use guest_contracts::storage_manifest::Manifest;

#[derive(Debug, Clone)]
pub(super) struct BatchConcurrencyMeta {
    mounts: Vec<PathBuf>,
    decoded_files_only: bool,
}

/// Inspect a storage manifest payload (plain JSON or `VM0FILE1`) without copying bulk data.
///
/// Returns `None` whenever the batch is ineligible to participate in concurrent execution
/// (e.g. malformed input, `VM0ORD01` ordered pair, non-empty `cleanup_paths`, present
/// `archive_readiness`, empty mount list, or invalid/relative mount paths).
///
/// When `check_decoded_only` is `true`, also verifies that the payload is a pure decoded-files
/// `VM0FILE1` bundle covering 100% of manifest entries with no cached/empty/template-guidance
/// entries, setting `decoded_files_only = true` only when all checks pass.
pub(super) fn extract_concurrency_meta(
    input: &[u8],
    check_decoded_only: bool,
) -> Option<BatchConcurrencyMeta> {
    let (manifest, decoded_files_only) = if input.starts_with(storage_files::INPUT_MAGIC) {
        let (manifest_json, payload) = storage_files::split_input(input).ok()?;
        if inline_archives::split_ordered_payload(payload)
            .ok()?
            .is_some()
        {
            return None;
        }
        let manifest: Manifest = serde_json::from_slice(manifest_json).ok()?;
        if !manifest.cleanup_paths.is_empty() || manifest.archive_readiness.is_some() {
            return None;
        }
        let decoded_only = if check_decoded_only {
            is_pure_decoded_payload(&manifest, payload)
        } else {
            false
        };
        (manifest, decoded_only)
    } else {
        if input.len() > storage_files::MAX_MANIFEST_BYTES {
            return None;
        }
        let manifest: Manifest = serde_json::from_slice(input).ok()?;
        if !manifest.cleanup_paths.is_empty() || manifest.archive_readiness.is_some() {
            return None;
        }
        (manifest, false)
    };

    let mount_count = manifest.storages.len() + manifest.artifacts.len();
    if mount_count == 0 {
        return None;
    }

    let mut mounts = Vec::with_capacity(mount_count);
    for raw in manifest
        .storages
        .iter()
        .map(|entry| entry.mount_path.as_str())
        .chain(
            manifest
                .artifacts
                .iter()
                .map(|entry| entry.mount_path.as_str()),
        )
    {
        mounts.push(parse_strict_absolute_mount(raw)?);
    }

    Some(BatchConcurrencyMeta {
        mounts,
        decoded_files_only,
    })
}

fn is_pure_decoded_payload(manifest: &Manifest, payload: &[u8]) -> bool {
    if inline_archives::is_archive_payload(payload) {
        return false;
    }
    if !matches!(inline_archives::split_mixed_payload(payload), Ok(None)) {
        return false;
    }
    let total_mounts = manifest.storages.len() + manifest.artifacts.len();
    if total_mounts == 0
        || total_mounts > storage_files::MAX_MOUNTS
        || payload.len() > storage_files::MAX_PAYLOAD_BYTES
    {
        return false;
    }
    if manifest
        .storages
        .iter()
        .any(|entry| entry.cached || entry.template_guidance.is_some())
    {
        return false;
    }
    if manifest
        .artifacts
        .iter()
        .any(|entry| entry.cached || entry.empty)
    {
        return false;
    }
    let first_url = manifest
        .storages
        .first()
        .map(|entry| entry.archive_url.as_deref())
        .or_else(|| {
            manifest
                .artifacts
                .first()
                .map(|entry| entry.archive_url.as_deref())
        })
        .flatten();
    if first_url == Some(storage_files::PACKED_BATCH_START_URL)
        && !manifest
            .storages
            .iter()
            .map(|entry| entry.archive_url.as_deref())
            .chain(
                manifest
                    .artifacts
                    .iter()
                    .map(|entry| entry.archive_url.as_deref()),
            )
            .all(|url| {
                matches!(
                    url,
                    Some(
                        storage_files::PACKED_BATCH_START_URL
                            | storage_files::PACKED_BATCH_FILE_URL
                    )
                )
            })
    {
        return false;
    }
    // Check only the 4-byte mount-group count prefix instead of scanning the
    // full multi-megabyte payload body (which would page-fault the entire
    // mmap'd sealed memfd into guest-control-server RSS). `guest-storage-apply`
    // decodes and runs `validate_bindings` (plus `packed_files::batch_sizes`)
    // before any filesystem mutation, so a payload with `count == total_mounts`
    // can only apply decoded files for 100% of manifest entries or fail closed
    // without side effects.
    let Some((count_bytes, _)) = payload.split_first_chunk::<4>() else {
        return false;
    };
    let decoded_mount_count = u32::from_be_bytes(*count_bytes) as usize;
    if decoded_mount_count != total_mounts {
        return false;
    }
    let manifest_mounts = manifest
        .storages
        .iter()
        .map(|entry| entry.mount_path.as_str())
        .chain(
            manifest
                .artifacts
                .iter()
                .map(|entry| entry.mount_path.as_str()),
        );
    storage_files::validate_bindings(manifest, manifest_mounts).is_ok()
}

fn parse_strict_absolute_mount(raw: &str) -> Option<PathBuf> {
    if !raw.starts_with('/') || raw.as_bytes().contains(&0) {
        return None;
    }
    if raw
        .split('/')
        .any(|segment| segment == "." || segment == "..")
    {
        return None;
    }
    let mut normalized = PathBuf::from("/");
    let mut normal_count = 0usize;
    for component in Path::new(raw).components() {
        match component {
            Component::RootDir => {}
            Component::Normal(part) => {
                normalized.push(part);
                normal_count += 1;
            }
            _ => return None,
        }
    }
    (normal_count > 0).then_some(normalized)
}

/// Decide whether `followup` may execute concurrently alongside `primary`.
///
/// Must be called outside `StoragePipelineShared::state` lock because Linux physical
/// verification performs `openat2` and `/proc/self/mountinfo` reads.
pub(super) fn can_execute_concurrently(
    primary: &BatchConcurrencyMeta,
    followup: &BatchConcurrencyMeta,
) -> bool {
    if !followup.decoded_files_only || primary.mounts.is_empty() || followup.mounts.is_empty() {
        return false;
    }
    if !logical_mounts_disjoint(&primary.mounts, &followup.mounts) {
        return false;
    }
    mounts_physically_disjoint(&primary.mounts, &followup.mounts)
}

/// Verify that all `followup` mounts are mutually disjoint and that no mount in
/// `primary` equals, contains, or is contained by any mount in `followup`.
fn logical_mounts_disjoint(primary: &[PathBuf], followup: &[PathBuf]) -> bool {
    let mut tagged: Vec<(&Path, bool)> = Vec::with_capacity(primary.len() + followup.len());
    tagged.extend(primary.iter().map(|path| (path.as_path(), false)));
    tagged.extend(followup.iter().map(|path| (path.as_path(), true)));
    tagged.sort_unstable();

    let mut primary_ancestor: Option<&Path> = None;
    let mut followup_ancestor: Option<&Path> = None;
    for (path, is_followup) in tagged {
        if is_followup {
            if primary_ancestor.is_some_and(|ancestor| path.starts_with(ancestor)) {
                return false;
            }
            if followup_ancestor.is_some_and(|ancestor| path.starts_with(ancestor)) {
                return false;
            }
            followup_ancestor = Some(path);
        } else {
            if followup_ancestor.is_some_and(|ancestor| path.starts_with(ancestor)) {
                return false;
            }
            if !primary_ancestor.is_some_and(|ancestor| path.starts_with(ancestor)) {
                primary_ancestor = Some(path);
            }
        }
    }
    true
}

#[cfg(target_os = "linux")]
fn mounts_physically_disjoint(primary: &[PathBuf], followup: &[PathBuf]) -> bool {
    use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, openat2};

    let Ok(root_fd) = openat2(
        CWD,
        "/",
        OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
        ResolveFlags::NO_SYMLINKS,
    ) else {
        return false;
    };

    let mut unique_targets: Vec<&Path> = Vec::with_capacity(primary.len() + followup.len());
    let mut seen: HashSet<&Path> = HashSet::with_capacity(primary.len() + followup.len());
    for path in primary.iter().chain(followup.iter()) {
        if seen.insert(path.as_path()) {
            unique_targets.push(path.as_path());
        }
    }

    if !paths_symlink_free_from_root(&root_fd, &unique_targets) {
        return false;
    }

    let Ok(mountinfo) = std::fs::read("/proc/self/mountinfo") else {
        return false;
    };
    mountinfo_allows_concurrent(&unique_targets, &mountinfo)
}

#[cfg(not(target_os = "linux"))]
fn mounts_physically_disjoint(_primary: &[PathBuf], _followup: &[PathBuf]) -> bool {
    false
}

#[cfg(target_os = "linux")]
fn paths_symlink_free_from_root(root_fd: &std::os::fd::OwnedFd, targets: &[&Path]) -> bool {
    use rustix::fs::{Mode, OFlags, ResolveFlags, openat2};
    use rustix::io::Errno;

    // Cross normal mount boundaries (e.g. /home/user ext4 under /) while rejecting
    // every symlink along the path and requiring the longest existing ancestor (or
    // existing target itself) to be a directory.
    let flags = OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC;
    let resolve = ResolveFlags::BENEATH | ResolveFlags::NO_SYMLINKS;

    // Walk top-down and cache verified directories plus the shallowest missing
    // ancestor so hundreds of sibling skills under a shared directory resolve
    // in a handful of syscalls instead of O(targets * depth). Under
    // `RESOLVE_NO_SYMLINKS`, dangling symlinks return `ELOOP` and regular files
    // return `ENOTDIR` (never `ENOENT`), so `ENOENT` proves the path is absent
    // and none of its descendants exist.
    let mut verified_dirs: HashSet<&Path> = HashSet::new();
    let mut missing_dirs: HashSet<&Path> = HashSet::new();
    let mut ancestors: Vec<&Path> = Vec::new();

    for target in targets {
        let Ok(relative) = target.strip_prefix("/") else {
            return false;
        };
        if relative.as_os_str().is_empty() {
            return false;
        }
        ancestors.clear();
        ancestors.extend(
            relative
                .ancestors()
                .take_while(|path| !path.as_os_str().is_empty()),
        );
        for &ancestor in ancestors.iter().rev() {
            if verified_dirs.contains(ancestor) {
                continue;
            }
            if missing_dirs.contains(ancestor) {
                break;
            }
            match openat2(root_fd, ancestor, flags, Mode::empty(), resolve) {
                Ok(_) => {
                    verified_dirs.insert(ancestor);
                }
                Err(Errno::NOENT) => {
                    missing_dirs.insert(ancestor);
                    break;
                }
                Err(_) => return false,
            }
        }
    }
    true
}

#[cfg(target_os = "linux")]
fn mountinfo_allows_concurrent(targets: &[&Path], mountinfo_bytes: &[u8]) -> bool {
    use std::ffi::OsStr;
    use std::os::unix::ffi::OsStrExt;

    let Ok(mounts) = linux_mountinfo::parse(mountinfo_bytes).collect::<std::io::Result<Vec<_>>>()
    else {
        return false;
    };
    if mounts.is_empty() {
        return false;
    }

    let mut parsed_mounts: Vec<(&Path, usize, u64, (u32, u32))> = Vec::with_capacity(mounts.len());
    for mount in &mounts {
        let mount_target = Path::new(OsStr::from_bytes(&mount.target));
        if !mount_target.is_absolute() {
            return false;
        }
        parsed_mounts.push((
            mount_target,
            mount_target.components().count(),
            mount.id,
            mount.device,
        ));
    }

    // Reject any mount point sitting directly at or beneath any target directory.
    for &(mount_target, _, _, _) in &parsed_mounts {
        if targets
            .iter()
            .any(|target| mount_target.starts_with(target))
        {
            return false;
        }
    }

    // Resolve each target's top effective mount (longest prefix; on stacked mounts
    // sharing the same mount point, the later mountinfo record is on top). Reject any
    // pair on distinct mount IDs that share the same backing major:minor device
    // (bind-mount aliases), while permitting separate devices such as / vs /home/user.
    let mut device_mounts: Vec<((u32, u32), u64)> = Vec::new();
    for target in targets {
        let mut best: Option<(usize, u64, (u32, u32))> = None;
        for &(mount_target, depth, id, device) in &parsed_mounts {
            if target.starts_with(mount_target)
                && best.is_none_or(|(best_depth, _, _)| depth >= best_depth)
            {
                best = Some((depth, id, device));
            }
        }
        let Some((_, mount_id, device)) = best else {
            return false;
        };
        if let Some(&(_, seen_id)) = device_mounts
            .iter()
            .find(|&&(seen_dev, _)| seen_dev == device)
        {
            if seen_id != mount_id {
                return false;
            }
        } else {
            device_mounts.push((device, mount_id));
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use guest_contracts::storage_files::StorageFile;
    use serde_json::json;

    fn sample_file() -> [StorageFile; 1] {
        [StorageFile {
            path: "file.txt".into(),
            mode: 0o644,
            mtime: 1,
            content: b"hello".to_vec(),
        }]
    }

    fn decoded_bundle(mounts: &[&str]) -> Vec<u8> {
        let files = sample_file();
        let storage_entries: Vec<_> = mounts
            .iter()
            .enumerate()
            .map(|(idx, mount)| {
                json!({
                    "mountPath": mount,
                    "archiveUrl": if idx == 0 {
                        storage_files::PACKED_BATCH_START_URL
                    } else {
                        storage_files::PACKED_BATCH_FILE_URL
                    },
                })
            })
            .collect();
        let manifest = serde_json::to_vec(&json!({ "storageMounts": storage_entries })).unwrap();
        let groups: Vec<(&str, &[StorageFile])> = mounts
            .iter()
            .map(|mount| (*mount, files.as_slice()))
            .collect();
        storage_files::encode_input(&manifest, &groups).unwrap()
    }

    #[test]
    fn extract_meta_enforces_pure_decoded_and_rejects_ineligible_shapes() {
        // Pure decoded follow-up succeeds.
        let pure = decoded_bundle(&["/home/user/a", "/home/user/b"]);
        let meta = extract_concurrency_meta(&pure, true).unwrap();
        assert!(meta.decoded_files_only);
        assert_eq!(
            meta.mounts,
            vec![PathBuf::from("/home/user/a"), PathBuf::from("/home/user/b")]
        );

        // Plain JSON manifest is valid as primary, not as decoded-only follow-up.
        let plain_json = serde_json::to_vec(&json!({
            "storageMounts": [{"mountPath": "/home/user/p", "archiveUrl": "file:///p.tar.gz"}]
        }))
        .unwrap();
        let primary_meta = extract_concurrency_meta(&plain_json, false).unwrap();
        assert!(!primary_meta.decoded_files_only);
        let followup_plain = extract_concurrency_meta(&plain_json, true).unwrap();
        assert!(!followup_plain.decoded_files_only);

        // Plain VM0FILE1 carrying mixed remote + decoded (SingleMixed) is NOT decoded_files_only.
        let files = sample_file();
        let mixed_manifest = serde_json::to_vec(&json!({
            "storageMounts": [
                {"mountPath": "/home/user/d", "archiveUrl": "file:///d.tar.gz"},
                {"mountPath": "/home/user/r", "archiveUrl": "https://example.invalid/r.tar.gz"}
            ]
        }))
        .unwrap();
        let single_mixed =
            storage_files::encode_input(&mixed_manifest, &[("/home/user/d", &files)]).unwrap();
        let single_mixed_meta = extract_concurrency_meta(&single_mixed, true).unwrap();
        assert!(!single_mixed_meta.decoded_files_only);

        // Cleanup paths or archive_readiness return None.
        let with_cleanup = serde_json::to_vec(&json!({
            "storageMounts": [{"mountPath": "/home/user/a", "archiveUrl": "decoded://batch"}],
            "cleanupPaths": ["/home/user/old"]
        }))
        .unwrap();
        let cleanup_bundle =
            storage_files::encode_input(&with_cleanup, &[("/home/user/a", &files)]).unwrap();
        assert!(extract_concurrency_meta(&cleanup_bundle, true).is_none());

        let with_readiness = serde_json::to_vec(&json!({
            "storageMounts": [{
                "mountPath": "/home/user/a",
                "archiveUrl": "file:///tmp/vm0-storage-cache/a.tar.gz"
            }],
            "archiveReadiness": {
                "id": "00000000-0000-0000-0000-000000000001",
                "sources": ["file:///tmp/vm0-storage-cache/a.tar.gz"],
                "waitTimeoutMs": 5000,
                "checkOnly": false
            }
        }))
        .unwrap();
        assert!(serde_json::from_slice::<Manifest>(&with_readiness).is_ok());
        let readiness_bundle =
            storage_files::encode_input(&with_readiness, &[("/home/user/a", &files)]).unwrap();
        assert!(extract_concurrency_meta(&readiness_bundle, true).is_none());

        // Cached or template_guidance entry fails decoded_files_only.
        let with_cached = serde_json::to_vec(&json!({
            "storageMounts": [{
                "mountPath": "/home/user/a",
                "archiveUrl": "decoded://batch",
                "cached": true
            }]
        }))
        .unwrap();
        assert!(serde_json::from_slice::<Manifest>(&with_cached).is_ok());
        let cached_bundle =
            storage_files::encode_input(&with_cached, &[("/home/user/a", &files)]).unwrap();
        let cached_meta = extract_concurrency_meta(&cached_bundle, true).unwrap();
        assert!(!cached_meta.decoded_files_only);

        let with_template = serde_json::to_vec(&json!({
            "storageMounts": [{
                "mountPath": "/home/user/a",
                "archiveUrl": "decoded://batch",
                "templateGuidance": {
                    "sha256": "0".repeat(64),
                    "archiveBytes": 128
                }
            }]
        }))
        .unwrap();
        assert!(serde_json::from_slice::<Manifest>(&with_template).is_ok());
        let template_bundle =
            storage_files::encode_input(&with_template, &[("/home/user/a", &files)]).unwrap();
        let template_meta = extract_concurrency_meta(&template_bundle, true).unwrap();
        assert!(!template_meta.decoded_files_only);

        // Archive (VM0ARC01) and ordered (VM0ORD01) payloads.
        let archive_path = format!("{}/a.tar.gz", storage_files::STAGED_ARCHIVE_DIR);
        let archive_input =
            inline_archives::encode_input(&plain_json, &[(&archive_path, b"archive-bytes")])
                .unwrap();
        let archive_meta = extract_concurrency_meta(&archive_input, true).unwrap();
        assert!(!archive_meta.decoded_files_only);

        let prepared = storage_files::PreparedInput::new(
            serde_json::to_vec(&json!({
                "storageMounts": [{"mountPath": "/home/user/b", "archiveUrl": "decoded://batch"}]
            }))
            .unwrap(),
            vec![("/home/user/b", files.as_slice())],
        )
        .unwrap();
        let ordered_input = inline_archives::encode_ordered_input(
            &plain_json,
            &[(&archive_path, b"archive-bytes")],
            &prepared,
        )
        .unwrap();
        assert!(extract_concurrency_meta(&ordered_input, false).is_none());
        assert!(extract_concurrency_meta(&ordered_input, true).is_none());

        // Uncompacted pure decoded follow-up (original archiveUrl retained) also passes.
        let uncompacted_manifest = serde_json::to_vec(&json!({
            "storageMounts": [
                {"mountPath": "/home/user/u1", "archiveUrl": "https://example.invalid/u1.tar.gz"},
                {"mountPath": "/home/user/u2", "archiveUrl": "https://example.invalid/u2.tar.gz"}
            ]
        }))
        .unwrap();
        let uncompacted = storage_files::encode_input(
            &uncompacted_manifest,
            &[("/home/user/u1", &files), ("/home/user/u2", &files)],
        )
        .unwrap();
        let uncompacted_meta = extract_concurrency_meta(&uncompacted, true).unwrap();
        assert!(uncompacted_meta.decoded_files_only);

        // Packed manifest carrying a non-packed trailing URL is rejected.
        let bad_packed_manifest = serde_json::to_vec(&json!({
            "storageMounts": [
                {"mountPath": "/home/user/p1", "archiveUrl": storage_files::PACKED_BATCH_START_URL},
                {"mountPath": "/home/user/p2", "archiveUrl": "https://example.invalid/p2.tar.gz"}
            ]
        }))
        .unwrap();
        let bad_packed = storage_files::encode_input(
            &bad_packed_manifest,
            &[("/home/user/p1", &files), ("/home/user/p2", &files)],
        )
        .unwrap();
        let bad_packed_meta = extract_concurrency_meta(&bad_packed, true).unwrap();
        assert!(!bad_packed_meta.decoded_files_only);

        // Packed manifest with mismatched decoded payload count is rejected.
        let count_mismatch = storage_files::encode_input(
            &serde_json::to_vec(&json!({
                "storageMounts": [
                    {"mountPath": "/home/user/m1", "archiveUrl": storage_files::PACKED_BATCH_START_URL},
                    {"mountPath": "/home/user/m2", "archiveUrl": storage_files::PACKED_BATCH_FILE_URL}
                ]
            }))
            .unwrap(),
            &[("/home/user/m1", &files)],
        )
        .unwrap();
        let count_mismatch_meta = extract_concurrency_meta(&count_mismatch, true).unwrap();
        assert!(!count_mismatch_meta.decoded_files_only);

        // Artifact missing required identity fails decoded_files_only.
        let bad_artifact_manifest = serde_json::to_vec(&json!({
            "storageMounts": [{
                "mountPath": "/home/user/art",
                "archiveUrl": "https://example.invalid/art.tar.gz",
                "writeback": true
            }]
        }))
        .unwrap();
        let bad_artifact =
            storage_files::encode_input(&bad_artifact_manifest, &[("/home/user/art", &files)])
                .unwrap();
        let bad_artifact_meta = extract_concurrency_meta(&bad_artifact, true).unwrap();
        assert!(!bad_artifact_meta.decoded_files_only);

        // Relative, parent-dir, cur-dir, or root mounts rejected.
        for bad in ["relative/a", "/home/../etc", "/home/./a", "/"] {
            assert!(parse_strict_absolute_mount(bad).is_none(), "bad={bad}");
        }
    }

    #[test]
    fn logical_mounts_disjoint_handles_nesting_siblings_and_equal_paths() {
        let p = |s: &str| PathBuf::from(s);
        // Siblings and prefix-distractors are disjoint.
        assert!(logical_mounts_disjoint(
            &[p("/home/user/a"), p("/home/user/a/nested")],
            &[p("/home/user/a-other"), p("/home/user/b")],
        ));
        // Equal paths conflict.
        assert!(!logical_mounts_disjoint(
            &[p("/home/user/a")],
            &[p("/home/user/a")],
        ));
        // Primary ancestor of follow-up conflicts.
        assert!(!logical_mounts_disjoint(
            &[p("/home/user/a")],
            &[p("/home/user/a/sub")],
        ));
        // Follow-up ancestor of primary conflicts.
        assert!(!logical_mounts_disjoint(
            &[p("/home/user/a/sub")],
            &[p("/home/user/a")],
        ));
        // Follow-up self-overlap conflicts.
        assert!(!logical_mounts_disjoint(
            &[p("/home/user/other")],
            &[p("/home/user/f"), p("/home/user/f/child")],
        ));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn mountinfo_handles_home_mount_octal_escapes_stacked_and_bind_aliases() {
        let p = |s: &str| PathBuf::from(s);
        let normal_guest = b"\
25 1 253:0 / / rw,relatime - ext4 /dev/vda rw\n\
42 25 253:17 / /home/user rw,relatime - ext4 /dev/vdb rw\n\
55 25 0:35 / /tmp rw,nosuid - tmpfs tmpfs rw\n";

        // Normal Home VM: both targets under /home/user on mount 42.
        let a = p("/home/user/a");
        let b = p("/home/user/b");
        assert!(mountinfo_allows_concurrent(
            &[a.as_path(), b.as_path()],
            normal_guest
        ));

        // Separate backing devices (/home/user vs /tmp) are disjoint.
        let tmp_b = p("/tmp/work/b");
        assert!(mountinfo_allows_concurrent(
            &[a.as_path(), tmp_b.as_path()],
            normal_guest
        ));

        // Bind mount sharing major:minor 253:17 on distinct mount ID 99 is rejected.
        let with_bind = b"\
25 1 253:0 / / rw,relatime - ext4 /dev/vda rw\n\
42 25 253:17 / /home/user rw,relatime - ext4 /dev/vdb rw\n\
99 25 253:17 /sub /mnt/alias rw,relatime - ext4 /dev/vdb rw\n";
        let alias = p("/mnt/alias/x");
        assert!(!mountinfo_allows_concurrent(
            &[a.as_path(), alias.as_path()],
            with_bind
        ));

        // Mount point directly at or beneath a target is rejected.
        let with_submount = b"\
25 1 253:0 / / rw,relatime - ext4 /dev/vda rw\n\
42 25 253:17 / /home/user rw,relatime - ext4 /dev/vdb rw\n\
77 42 0:40 / /home/user/a/nested rw - tmpfs tmpfs rw\n";
        assert!(!mountinfo_allows_concurrent(
            &[a.as_path(), b.as_path()],
            with_submount
        ));
        let home = p("/home/user");
        assert!(!mountinfo_allows_concurrent(
            &[home.as_path(), tmp_b.as_path()],
            normal_guest
        ));

        // Octal escape (\040 space) decoded cleanly.
        let with_escape = br"25 1 253:0 / / rw - ext4 /dev/vda rw
42 25 253:17 / /home/user/my\040dir rw - ext4 /dev/vdb rw
99 25 253:17 / /mnt/other rw - ext4 /dev/vdb rw
";
        let spaced = p("/home/user/my dir/a");
        let other = p("/mnt/other/b");
        assert!(!mountinfo_allows_concurrent(
            &[spaced.as_path(), other.as_path()],
            with_escape
        ));

        // Stacked mounts on the same mount point: top (later) mount wins.
        let stacked_distinct_top = b"\
25 1 253:0 / / rw - ext4 /dev/vda rw\n\
42 25 253:17 / /home/user rw - ext4 /dev/vdb rw\n\
60 42 253:18 / /home/user rw - ext4 /dev/vdc rw\n\
99 25 253:17 / /mnt/old rw - ext4 /dev/vdb rw\n";
        let old = p("/mnt/old/x");
        assert!(mountinfo_allows_concurrent(
            &[a.as_path(), old.as_path()],
            stacked_distinct_top
        ));

        let stacked_same_dev_top = b"\
25 1 253:0 / / rw - ext4 /dev/vda rw\n\
42 25 253:18 / /home/user rw - ext4 /dev/vdc rw\n\
60 42 253:0 / /home/user rw - ext4 /dev/vda rw\n";
        let root_opt = p("/opt/b");
        assert!(!mountinfo_allows_concurrent(
            &[a.as_path(), root_opt.as_path()],
            stacked_same_dev_top
        ));

        // Empty or malformed mountinfo fails closed.
        assert!(!mountinfo_allows_concurrent(
            &[a.as_path(), b.as_path()],
            b""
        ));
        assert!(!mountinfo_allows_concurrent(
            &[a.as_path(), b.as_path()],
            b"malformed line\n"
        ));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn physical_check_rejects_symlinks_and_non_directory_targets() {
        let dir = tempfile::tempdir().unwrap();
        let real_a = dir.path().join("real-a");
        let real_b = dir.path().join("real-b");
        let absent_c = dir.path().join("nested/absent-c");
        std::fs::create_dir(&real_a).unwrap();
        std::fs::create_dir(&real_b).unwrap();

        let make_meta = |mount: &Path, decoded_only: bool| BatchConcurrencyMeta {
            mounts: vec![mount.to_path_buf()],
            decoded_files_only: decoded_only,
        };

        // Real directories and absent paths under real directories pass.
        assert!(can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&real_b, true),
        ));
        assert!(can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&absent_c, true),
        ));

        // Symlinked target or symlinked ancestor is rejected.
        let link_dir = dir.path().join("link-to-a");
        std::os::unix::fs::symlink(&real_a, &link_dir).unwrap();
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&link_dir, true),
        ));
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&link_dir.join("child"), true),
        ));

        // Dangling symlink at target or ancestor is rejected.
        let dangling = dir.path().join("dangling");
        std::os::unix::fs::symlink(dir.path().join("missing"), &dangling).unwrap();
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&dangling, true),
        ));
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&dangling.join("child"), true),
        ));

        // Regular file at target or ancestor is rejected.
        let regular_file = dir.path().join("regular");
        std::fs::write(&regular_file, b"data").unwrap();
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&regular_file, true),
        ));
        assert!(!can_execute_concurrently(
            &make_meta(&real_a, false),
            &make_meta(&regular_file.join("child"), true),
        ));

        // Sibling caching under a shared existing parent still catches a later
        // symlink, dangling symlink, or regular file sibling.
        let shared = dir.path().join("shared");
        std::fs::create_dir(&shared).unwrap();
        let shared_ok = shared.join("ok-dir");
        std::fs::create_dir(&shared_ok).unwrap();
        let shared_missing_1 = shared.join("missing-tree/a");
        let shared_missing_2 = shared.join("missing-tree/b");
        let shared_link = shared.join("evil-link");
        std::os::unix::fs::symlink(&real_a, &shared_link).unwrap();
        let shared_dangling = shared.join("evil-dangling");
        std::os::unix::fs::symlink(shared.join("nowhere"), &shared_dangling).unwrap();
        let shared_file = shared.join("evil-file");
        std::fs::write(&shared_file, b"x").unwrap();

        let primary_ok = BatchConcurrencyMeta {
            mounts: vec![real_a.clone()],
            decoded_files_only: false,
        };
        assert!(can_execute_concurrently(
            &primary_ok,
            &BatchConcurrencyMeta {
                mounts: vec![
                    shared_ok.clone(),
                    shared_missing_1.clone(),
                    shared_missing_2.clone(),
                ],
                decoded_files_only: true,
            },
        ));
        for bad_sibling in [
            shared_link,
            shared_dangling.join("leaf"),
            shared_file.join("leaf"),
        ] {
            assert!(
                !can_execute_concurrently(
                    &primary_ok,
                    &BatchConcurrencyMeta {
                        mounts: vec![
                            shared_ok.clone(),
                            shared_missing_1.clone(),
                            bad_sibling.clone(),
                        ],
                        decoded_files_only: true,
                    },
                ),
                "bad_sibling={}",
                bad_sibling.display()
            );
        }
    }
}
