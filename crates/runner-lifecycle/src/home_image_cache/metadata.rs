use super::fs::{StagingFile, sync_directory};
use super::{CACHE_FORMAT_VERSION, HomeImageCache};
use crate::error::{LifecycleError, LifecycleResult};
use crate::storage_fingerprints::StorageFingerprints;
use api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR;
use guest_contracts::session_source::{SessionSource, pi_session_file_name};
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use tokio::fs;
use tracing::{info, warn};

/// The only authority selecting an immutable generation image.
/// Only the seven core fields participate in cache eligibility.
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
    pub(super) business: HomeCacheBusiness,
}

/// Losing any or all of these hints must leave the Home reusable.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct HomeCacheBusiness {
    pub(super) storage_fingerprints: StorageFingerprints,
    #[serde(
        skip_serializing_if = "Option::is_none",
        serialize_with = "serialize_session_source"
    )]
    pub(super) session_source: Option<SessionSource>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawHomeCacheMetadata<'a> {
    format_version: u32,
    cache_scope: String,
    profile_name: String,
    reuse_key: String,
    image_generation: String,
    last_completed_at: String,
    current_image: HomeImageFileIdentity,
    #[serde(borrow)]
    business: Option<&'a RawValue>,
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
    pub(super) fn classify_loaded_metadata_scope(
        &self,
        key: &str,
        metadata: &HomeCacheMetadata,
    ) -> HomeCacheScopeClassification {
        if !self.metadata_matches_cache_key(key, metadata) {
            return HomeCacheScopeClassification::Unclassified;
        }
        if metadata.cache_scope == self.inner.cache_scope {
            HomeCacheScopeClassification::Relevant
        } else {
            HomeCacheScopeClassification::Foreign
        }
    }

    pub(super) async fn classify_metadata_scope(
        &self,
        key: &str,
        path: &Path,
        reader: &mut MetadataReader,
    ) -> HomeCacheScopeClassification {
        let Ok(metadata) = reader.read(path).await else {
            return HomeCacheScopeClassification::Unclassified;
        };
        self.classify_loaded_metadata_scope(key, &metadata)
    }

    pub(super) fn classify_metadata_scope_blocking(
        &self,
        key: &str,
        path: &Path,
        reader: &mut MetadataReader,
    ) -> HomeCacheScopeClassification {
        let Ok(metadata) = reader.read_blocking(path) else {
            return HomeCacheScopeClassification::Unclassified;
        };
        self.classify_loaded_metadata_scope(key, &metadata)
    }

    pub(super) async fn read_valid_metadata(
        &self,
        path: &Path,
        profile: &str,
        reuse_key: &str,
        image_size_bytes: u64,
    ) -> LifecycleResult<Option<HomeCacheMetadata>> {
        let metadata = match MetadataReader::Single.read(path).await {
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

    pub(super) fn metadata_matches_current_image_blocking(
        &self,
        key: &str,
        metadata: &HomeCacheMetadata,
    ) -> bool {
        let Some(path) = self.entry_paths(key).image(&metadata.image_generation) else {
            return false;
        };
        std::fs::symlink_metadata(path)
            .is_ok_and(|m| validate_current_image_identity(metadata, &m).is_ok())
    }

    pub(super) fn serialize_metadata(metadata: &HomeCacheMetadata) -> LifecycleResult<Vec<u8>> {
        serde_json::to_vec(metadata)
            .map_err(|e| LifecycleError::Internal(format!("serialize home metadata: {e}")))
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
        let bytes = Self::serialize_metadata(&metadata)?;
        self.write_metadata_bytes_with_progress(key, run_id, &metadata, &bytes, &mut None)
            .await
    }

    /// Entry and IO admission outlive every accepted write/sync.
    /// Retain the exclusively created staging descriptor before writing, so a
    /// partial-write retry cannot adopt or overwrite another attempt's inode.
    pub(super) async fn write_metadata_bytes_with_progress(
        &self,
        key: &str,
        run_id: RunId,
        metadata: &HomeCacheMetadata,
        bytes: &[u8],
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
        pin.write_owned(&tmp, bytes.to_vec()).await?;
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

pub(super) enum MetadataReader {
    Single,
    Scan { missing: usize },
    Recheck,
}

impl MetadataReader {
    pub(super) fn scan() -> Self {
        Self::Scan { missing: 0 }
    }

    pub(super) fn report_missing_fingerprints(self) {
        if let Self::Scan { missing } = self
            && missing > 0
        {
            info!(
                reason = "missing",
                count = missing,
                "home cache scan found entries missing the storageFingerprints hint"
            );
        }
    }

    pub(super) async fn read(&mut self, path: &Path) -> LifecycleResult<HomeCacheMetadata> {
        let bytes = runner_host::state_file::read_to_bytes_required(
            path,
            runner_host::state_file::HOME_METADATA_MAX_BYTES,
            runner_host::state_file::OwnerCheck::None,
        )
        .await?;
        self.parse(&bytes, path)
    }

    pub(super) fn read_blocking(&mut self, path: &Path) -> LifecycleResult<HomeCacheMetadata> {
        let bytes = runner_host::state_file::read_to_bytes_required_blocking(
            path,
            runner_host::state_file::HOME_METADATA_MAX_BYTES,
            runner_host::state_file::OwnerCheck::None,
        )?;
        self.parse(&bytes, path)
    }

    pub(super) fn parse(
        &mut self,
        bytes: &[u8],
        path: &Path,
    ) -> LifecycleResult<HomeCacheMetadata> {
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
            business: HomeCacheBusiness::decode(raw.business, path, self),
        };
        validate_metadata_structure(&metadata)?;
        Ok(metadata)
    }
}

impl HomeCacheBusiness {
    fn decode(raw: Option<&RawValue>, path: &Path, reader: &mut MetadataReader) -> Self {
        // Borrow the JSON fragments so an unknown schema or an out-of-range
        // number in one hint cannot fail the core or a different hint.
        #[derive(Default, Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Hints<'a> {
            #[serde(borrow)]
            storage_fingerprints: Option<&'a RawValue>,
            #[serde(borrow)]
            session_source: Option<&'a RawValue>,
        }

        let hints = raw
            .filter(|value| value.get().starts_with('{'))
            .and_then(|value| serde_json::from_str::<Hints>(value.get()).ok())
            .unwrap_or_default();
        Self {
            storage_fingerprints: decode_storage_fingerprints(
                hints.storage_fingerprints,
                path,
                reader,
            ),
            session_source: hints.session_source.and_then(decode_session_source),
        }
    }
}

// Only Pi needs a filename in addition to its ID. The canonical directory
// comes from the CLI contract, never from a cached path.
fn serialize_session_source<S: serde::Serializer>(
    source: &Option<SessionSource>,
    serializer: S,
) -> Result<S::Ok, S::Error> {
    if let Some(SessionSource::Pi { id, file }) = source {
        let name = pi_session_file_name(file)
            .ok_or_else(|| serde::ser::Error::custom("invalid Pi session file"))?;
        return SessionSource::Pi {
            id: id.clone(),
            file: name.into(),
        }
        .serialize(serializer);
    }
    source.serialize(serializer)
}

fn decode_session_source(raw: &RawValue) -> Option<SessionSource> {
    let mut source = serde_json::from_str(raw.get()).ok()?;
    if let SessionSource::Pi { file, .. } = &mut source {
        let name = file.file_name()?;
        if name != file.as_os_str() {
            return None;
        }
        *file = Path::new(CANONICAL_PI_SESSION_DIR).join(name);
    }
    source.is_valid().then_some(source)
}

fn decode_storage_fingerprints(
    raw: Option<&RawValue>,
    path: &Path,
    reader: &mut MetadataReader,
) -> StorageFingerprints {
    let Some(raw) = raw else {
        match reader {
            MetadataReader::Single => info!(
                path = %path.display(),
                reason = "missing",
                "home cache metadata missing storageFingerprints hint; falling back to empty fingerprints"
            ),
            MetadataReader::Scan { missing } => *missing += 1,
            MetadataReader::Recheck => {}
        }
        return StorageFingerprints::default();
    };
    let decoded: StorageFingerprints = match serde_json::from_str(raw.get()) {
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

pub(super) fn validate_metadata_structure(metadata: &HomeCacheMetadata) -> LifecycleResult<()> {
    if metadata.format_version != CACHE_FORMAT_VERSION
        || !super::entry::valid_generation(&metadata.image_generation)
        || metadata.current_image.len == 0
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
