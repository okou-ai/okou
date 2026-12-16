use super::fs::{StagingFile, sync_directory};
use super::types::HomeCacheTerminalStatus;
use super::{CACHE_FORMAT_VERSION, HOME_DRIVE_LAYOUT, HomeImageCache};
use crate::error::{LifecycleError, LifecycleResult};
use crate::storage_fingerprints::StorageFingerprints;
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use tokio::fs;
use tracing::warn;

// Rollout compatibility fallback (docs/fallback.md §6.1 / §8):
// Release 1 continues serializing all 18 v4 fields so pre-Release-1 Runners
// draining during deployment and pre-Release-1 rollback targets can still
// decode newly published metadata.json under `deny_unknown_fields`.
// Surface: existing runner / rollback.
// Gate (§7): Release 1 deployed, draining pre-Release-1 Runners exited, and
// `.github/rollback-floors/` excludes pre-Release-1 builds.
// Removal: delete in Release 2 (#57153).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
enum HomeCacheState {
    Current,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
enum HomeTrust {
    Clean,
}

#[derive(Debug, Clone)]
pub(super) struct LegacyV4MetadataWriteFields {
    pub(super) rootfs_hash: String,
    pub(super) working_dir: String,
    pub(super) last_used_at: String,
    pub(super) last_terminal_status: HomeCacheTerminalStatus,
    pub(super) allocated_bytes: u64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct LegacyV4MetadataWrite<'a> {
    format_version: u32,
    cache_scope: &'a str,
    profile_name: &'a str,
    rootfs_hash: &'a str,
    reuse_key: &'a str,
    working_dir: &'a str,
    fingerprint_scope: &'static str,
    image_generation: &'a str,
    last_completed_at: &'a str,
    last_used_at: &'a str,
    last_terminal_status: HomeCacheTerminalStatus,
    home_trust: HomeTrust,
    logical_image_size_bytes: u64,
    allocated_bytes: u64,
    current_image: HomeImageFileIdentity,
    drive_layout: &'static str,
    storage_fingerprints: &'a StorageFingerprints,
    state: HomeCacheState,
}

// Rollout compatibility fallback (docs/fallback.md §6.1 / §8):
// Release 1 preserves optional legacy fields on `HomeImageCacheInspectionEntry`
// when present in 18-field v4 files, while treating missing or differently
// typed legacy fields in slim/future files as `None`.
// Surface: existing runner / operator CLI transition.
// Gate (§7): Release 1 deployed and Release 2 retires these columns from
// `HomeImageCacheInspectionEntry` and `runner home-image-cache list`.
// Removal: delete in Release 2 (#57153).
#[derive(Debug, Default)]
pub(super) struct LegacyInspectionFields {
    pub(super) rootfs_hash: Option<String>,
    pub(super) working_dir: Option<String>,
    pub(super) last_used_at: Option<String>,
    pub(super) last_terminal_status: Option<HomeCacheTerminalStatus>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawLegacyInspectionFields {
    #[serde(default)]
    rootfs_hash: Option<serde_json::Value>,
    #[serde(default)]
    working_dir: Option<serde_json::Value>,
    #[serde(default)]
    last_used_at: Option<serde_json::Value>,
    #[serde(default)]
    last_terminal_status: Option<serde_json::Value>,
}

/// The only authority selecting an immutable generation image.
/// Core identity fields are strictly validated; `storageFingerprints` is an
/// optional, fault-tolerant optimization hint.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct HomeCacheMetadata {
    pub(super) format_version: u32,
    pub(super) cache_scope: String,
    pub(super) profile_name: String,
    pub(super) reuse_key: String,
    pub(super) image_generation: String,
    pub(super) last_completed_at: String,
    pub(super) current_image: HomeImageFileIdentity,
    pub(super) storage_fingerprints: StorageFingerprints,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawHomeCacheMetadata {
    format_version: u32,
    cache_scope: String,
    profile_name: String,
    reuse_key: String,
    image_generation: String,
    last_completed_at: String,
    current_image: HomeImageFileIdentity,
    #[serde(default)]
    storage_fingerprints: Option<serde_json::Value>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum HomeCacheScopeClassification {
    Unclassified,
    Relevant,
    Foreign,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct HomeImageFileIdentity {
    pub(super) dev: u64,
    pub(super) ino: u64,
    pub(super) len: u64,
    pub(super) modified_seconds: i64,
    pub(super) modified_nanoseconds: i64,
}
impl HomeImageFileIdentity {
    pub(super) fn from_metadata(m: &std::fs::Metadata) -> Self {
        Self {
            dev: m.dev(),
            ino: m.ino(),
            len: m.len(),
            modified_seconds: m.mtime(),
            modified_nanoseconds: m.mtime_nsec(),
        }
    }
}

impl HomeImageCache {
    pub(super) async fn classify_metadata_scope(
        &self,
        key: &str,
        path: &Path,
    ) -> HomeCacheScopeClassification {
        let Ok(metadata) = self.read_metadata_file(path).await else {
            return HomeCacheScopeClassification::Unclassified;
        };
        if !self.metadata_matches_cache_key(key, &metadata) {
            return HomeCacheScopeClassification::Unclassified;
        }
        if metadata.cache_scope == self.inner.cache_scope {
            HomeCacheScopeClassification::Relevant
        } else {
            HomeCacheScopeClassification::Foreign
        }
    }

    pub(super) async fn read_valid_metadata(
        &self,
        path: &Path,
        profile: &str,
        reuse_key: &str,
        image_size_bytes: u64,
    ) -> LifecycleResult<Option<HomeCacheMetadata>> {
        let metadata = match self.read_metadata_file(path).await {
            Ok(value) => value,
            Err(LifecycleError::Io(e)) if e.kind() == std::io::ErrorKind::NotFound => {
                return Ok(None);
            }
            Err(e) => return Err(e),
        };
        validate_metadata_identity(
            &metadata,
            &self.inner.cache_scope,
            profile,
            reuse_key,
            image_size_bytes,
        )?;
        let key = self.scoped_cache_key(profile, reuse_key, image_size_bytes);
        let image = self
            .entry_paths(&key)
            .image(&metadata.image_generation)
            .ok_or_else(|| LifecycleError::Internal("invalid home generation".into()))?;
        let observed = match fs::symlink_metadata(&image).await {
            Ok(value) => value,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e.into()),
        };
        validate_current_image_identity(&metadata, &observed)?;
        runner_host::host_file::validate_private_file_destination(&image, "committed home image")?;
        Ok(Some(metadata))
    }

    pub(super) async fn metadata_matches_current_image(
        &self,
        key: &str,
        metadata: &HomeCacheMetadata,
    ) -> bool {
        let Some(path) = self.entry_paths(key).image(&metadata.image_generation) else {
            return false;
        };
        fs::symlink_metadata(path)
            .await
            .is_ok_and(|m| validate_current_image_identity(metadata, &m).is_ok())
    }

    pub(super) async fn read_metadata_file(
        &self,
        path: &Path,
    ) -> LifecycleResult<HomeCacheMetadata> {
        let bytes = runner_host::state_file::read_to_bytes_required(
            path,
            runner_host::state_file::HOME_METADATA_MAX_BYTES,
            runner_host::state_file::OwnerCheck::None,
        )
        .await?;
        parse_home_cache_metadata(&bytes, path)
    }

    pub(super) async fn read_metadata_file_for_inspection(
        &self,
        path: &Path,
    ) -> LifecycleResult<(HomeCacheMetadata, LegacyInspectionFields)> {
        let bytes = runner_host::state_file::read_to_bytes_required(
            path,
            runner_host::state_file::HOME_METADATA_MAX_BYTES,
            runner_host::state_file::OwnerCheck::None,
        )
        .await?;
        let metadata = parse_home_cache_metadata(&bytes, path)?;
        let legacy = parse_legacy_inspection_fields(&bytes);
        Ok((metadata, legacy))
    }

    /// Caller holds the entry lock and has already synced the pinned
    /// generation image. A late error may mean the commit became visible: never
    /// delete that candidate in response to an ambiguous rename/directory-sync.
    #[cfg(test)]
    pub(super) async fn write_metadata(
        &self,
        key: &str,
        run_id: RunId,
        metadata: HomeCacheMetadata,
    ) -> LifecycleResult<()> {
        let bytes = serde_json::to_vec(&metadata)
            .map_err(|e| LifecycleError::Internal(format!("serialize home metadata: {e}")))?;
        self.write_metadata_bytes_with_progress(key, run_id, &metadata, bytes, &mut None)
            .await
    }

    /// Entry and IO admission outlive every accepted write/sync.
    /// Retain the exclusively created staging descriptor before writing, so a
    /// partial-write retry cannot adopt or overwrite another attempt's inode.
    pub(super) async fn write_metadata_with_progress(
        &self,
        key: &str,
        run_id: RunId,
        metadata: &HomeCacheMetadata,
        legacy: &LegacyV4MetadataWriteFields,
        retained: &mut Option<StagingFile>,
    ) -> LifecycleResult<()> {
        let payload = LegacyV4MetadataWrite {
            format_version: metadata.format_version,
            cache_scope: &metadata.cache_scope,
            profile_name: &metadata.profile_name,
            rootfs_hash: &legacy.rootfs_hash,
            reuse_key: &metadata.reuse_key,
            working_dir: &legacy.working_dir,
            fingerprint_scope: "/home/user",
            image_generation: &metadata.image_generation,
            last_completed_at: &metadata.last_completed_at,
            last_used_at: &legacy.last_used_at,
            last_terminal_status: legacy.last_terminal_status,
            home_trust: HomeTrust::Clean,
            logical_image_size_bytes: metadata.current_image.len,
            allocated_bytes: legacy.allocated_bytes,
            current_image: metadata.current_image,
            drive_layout: HOME_DRIVE_LAYOUT,
            storage_fingerprints: &metadata.storage_fingerprints,
            state: HomeCacheState::Current,
        };
        let bytes = serde_json::to_vec(&payload)
            .map_err(|e| LifecycleError::Internal(format!("serialize home metadata: {e}")))?;
        self.write_metadata_bytes_with_progress(key, run_id, metadata, bytes, retained)
            .await
    }

    async fn write_metadata_bytes_with_progress(
        &self,
        key: &str,
        run_id: RunId,
        metadata: &HomeCacheMetadata,
        bytes: Vec<u8>,
        retained: &mut Option<StagingFile>,
    ) -> LifecycleResult<()> {
        validate_metadata_structure(metadata)?;
        if metadata.image_generation != run_id.to_string()
            || !self.metadata_matches_cache_key(key, metadata)
        {
            return Err(LifecycleError::Internal(
                "home metadata publication identity mismatch".into(),
            ));
        }
        let paths = self.entry_paths(key);
        self.ensure_home_cache_entry_dir(key).await?;
        if bytes.len() as u64 > runner_host::state_file::HOME_METADATA_MAX_BYTES {
            return Err(LifecycleError::Internal(
                "home metadata exceeds bound".into(),
            ));
        }
        let tmp = paths.tmp_metadata(run_id);
        // Creation establishes custody before a write can fail partially.
        let pin = match retained {
            Some(pin) => pin,
            slot @ None => slot.insert(StagingFile::create(&tmp)?),
        };
        #[cfg(test)]
        if self
            .inner
            .publication_fault
            .compare_exchange(
                super::PublicationFault::PartialMetadataWrite as usize,
                0,
                std::sync::atomic::Ordering::SeqCst,
                std::sync::atomic::Ordering::SeqCst,
            )
            .is_ok()
        {
            pin.write_owned(&tmp, bytes[..bytes.len() / 2].to_vec())
                .await?;
            return Err(LifecycleError::Internal(
                "injected partial metadata write".into(),
            ));
        }
        pin.write_owned(&tmp, bytes.clone()).await?;
        // Recovery uses the exact previously created staging file, never a
        // path-only adoption of another writer's metadata.
        if runner_host::state_file::read_to_bytes_required(
            &tmp,
            runner_host::state_file::HOME_METADATA_MAX_BYTES,
            runner_host::state_file::OwnerCheck::None,
        )
        .await?
            != bytes
        {
            return Err(LifecycleError::Internal(
                "publication metadata staging changed".into(),
            ));
        }
        #[cfg(test)]
        self.publication_fault(super::PublicationFault::BeforeMetadataSync)?;
        pin.sync_owned(&tmp).await?;
        sync_directory(paths.entry_dir()).await?;
        #[cfg(test)]
        self.publication_fault(super::PublicationFault::BeforeMetadataRename)?;
        fs::rename(&tmp, paths.metadata()).await.map_err(|error| {
            super::io_context::with_paths(error, "rename_metadata", &tmp, &paths.metadata())
        })?;
        #[cfg(test)]
        self.publication_fault(super::PublicationFault::AfterMetadataRename)?;
        sync_directory(paths.entry_dir()).await?;
        Ok(())
    }
}

fn parse_home_cache_metadata(bytes: &[u8], path: &Path) -> LifecycleResult<HomeCacheMetadata> {
    let raw: RawHomeCacheMetadata = serde_json::from_slice(bytes)
        .map_err(|e| LifecycleError::Internal(format!("parse {}: {e}", path.display())))?;
    let metadata = HomeCacheMetadata {
        format_version: raw.format_version,
        cache_scope: raw.cache_scope,
        profile_name: raw.profile_name,
        reuse_key: raw.reuse_key,
        image_generation: raw.image_generation,
        last_completed_at: raw.last_completed_at,
        current_image: raw.current_image,
        storage_fingerprints: decode_storage_fingerprints(raw.storage_fingerprints, path),
    };
    validate_metadata_structure(&metadata)?;
    Ok(metadata)
}

fn decode_storage_fingerprints(raw: Option<serde_json::Value>, path: &Path) -> StorageFingerprints {
    let Some(raw) = raw else {
        warn!(
            path = %path.display(),
            reason = "missing",
            "home cache metadata missing storageFingerprints hint; falling back to empty fingerprints"
        );
        return StorageFingerprints::default();
    };
    let decoded: StorageFingerprints = match serde_json::from_value(raw) {
        Ok(value) => value,
        Err(error) => {
            warn!(
                path = %path.display(),
                reason = "decode_failed",
                %error,
                "home cache metadata storageFingerprints hint invalid; falling back to empty fingerprints"
            );
            return StorageFingerprints::default();
        }
    };
    if super::path_safety::filter_storage_fingerprints_for_home(&decoded) != decoded {
        warn!(
            path = %path.display(),
            reason = "unsafe_mount_paths",
            "home cache metadata storageFingerprints hint contains out-of-scope paths; falling back to empty fingerprints"
        );
        return StorageFingerprints::default();
    }
    decoded
}

fn parse_legacy_inspection_fields(bytes: &[u8]) -> LegacyInspectionFields {
    let Ok(raw) = serde_json::from_slice::<RawLegacyInspectionFields>(bytes) else {
        return LegacyInspectionFields::default();
    };
    LegacyInspectionFields {
        rootfs_hash: raw
            .rootfs_hash
            .and_then(|value| serde_json::from_value(value).ok()),
        working_dir: raw
            .working_dir
            .and_then(|value| serde_json::from_value(value).ok()),
        last_used_at: raw
            .last_used_at
            .and_then(|value| serde_json::from_value(value).ok()),
        last_terminal_status: raw
            .last_terminal_status
            .and_then(|value| serde_json::from_value(value).ok()),
    }
}

pub(super) fn validate_metadata_structure(metadata: &HomeCacheMetadata) -> LifecycleResult<()> {
    if metadata.format_version != CACHE_FORMAT_VERSION
        || !super::entry::valid_generation(&metadata.image_generation)
        || metadata.current_image.len == 0
        || super::path_safety::filter_storage_fingerprints_for_home(&metadata.storage_fingerprints)
            != metadata.storage_fingerprints
    {
        return Err(LifecycleError::Internal(
            "invalid canonical home metadata".into(),
        ));
    }
    Ok(())
}

fn validate_metadata_identity(
    metadata: &HomeCacheMetadata,
    scope: &str,
    profile: &str,
    reuse_key: &str,
    size: u64,
) -> LifecycleResult<()> {
    if metadata.cache_scope != scope
        || metadata.profile_name != profile
        || metadata.reuse_key != reuse_key
        || metadata.current_image.len != size
    {
        return Err(LifecycleError::Internal(
            "home metadata identity/state mismatch".into(),
        ));
    }
    Ok(())
}

pub(super) fn validate_current_image_identity(
    metadata: &HomeCacheMetadata,
    current: &std::fs::Metadata,
) -> LifecycleResult<()> {
    validate_image_file_identity(metadata.current_image, current)
}

pub(super) fn validate_image_file_identity(
    expected: HomeImageFileIdentity,
    current: &std::fs::Metadata,
) -> LifecycleResult<()> {
    if !current.is_file()
        || current.nlink() != 1
        || expected.len == 0
        || expected != HomeImageFileIdentity::from_metadata(current)
    {
        return Err(LifecycleError::Internal(
            "home image identity mismatch".into(),
        ));
    }
    Ok(())
}
