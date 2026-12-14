use super::super::metadata::HomeCacheMetadata;
use super::super::*;
use crate::storage_fingerprints::StorageFingerprints;
use runner_host::paths::{HomePaths, RunnerPaths};
use runner_types::ids::RunId;
use std::future::poll_fn;
use std::os::unix::fs::{FileExt, PermissionsExt};
use std::path::Path;
use std::pin::Pin;
use std::task::Poll;

pub(super) const SIZE: u64 = 1024 * 1024;
pub(super) const ROOTFS: &str = "test-rootfs-full-hash";
pub(super) const PROFILE: &str = "vm0/default";
pub(super) const CWD: &str = "/home/user/workspace";

pub(super) fn reclamation_deadline() -> tokio::time::Instant {
    tokio::time::Instant::now() + sandbox::HOME_DRIVE_RECLAIM_OBSERVATION
}

impl HomeImageCache {
    pub(crate) async fn wait_for_reclamation_checkout(
        &self,
        request: &HomeImagePrepareRequest<'_>,
        mut checkout: Pin<&mut impl Future>,
        count: usize,
    ) {
        let identity = &request.identity;
        let key = self.scoped_cache_key(
            identity.profile_name,
            identity.reuse_key.unwrap(),
            identity.image_size_bytes,
        );
        poll_fn(|cx| {
            assert!(
                checkout.as_mut().poll(cx).is_pending(),
                "checkout finished before subscribing"
            );
            let owners = self.inner.entry_lock_owners.lock().unwrap();
            let subscribed = owners
                .get(&key)
                .and_then(|registered| registered.reclamation_wait.as_ref())
                .is_some_and(|sender| sender.receiver_count() >= count);
            if subscribed {
                Poll::Ready(())
            } else {
                Poll::Pending
            }
        })
        .await;
    }
}

pub(super) struct Fixture {
    pub dir: tempfile::TempDir,
    pub paths: RunnerPaths,
    pub cache: HomeImageCache,
}
impl Fixture {
    pub async fn new() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let paths = RunnerPaths::new(dir.path().join("runner"));
        tokio::fs::create_dir_all(paths.base_dir()).await.unwrap();
        let home = HomePaths::with_root(dir.path().join("host"));
        let cache = HomeImageCache::shared(paths.clone(), &home, "group-a");
        Self { dir, paths, cache }
    }
    pub fn key(&self, reuse: &str) -> String {
        self.cache.scoped_cache_key(PROFILE, reuse, SIZE)
    }
    pub fn cache_under_pressure(&self) -> HomeImageCache {
        HomeImageCache::with_cache_dirs_and_fs_stats(
            self.paths.clone(),
            self.cache.inner.cache_dir.clone(),
            self.cache.inner.lock_dir.clone(),
            &self.cache.inner.cache_scope,
            FsStats {
                total_bytes: 100 * GIB,
                available_bytes: 1,
                ..FsStats::default()
            },
        )
    }
    pub async fn lease(&self, reuse: &str) -> HomeImageLease {
        self.lease_at_rootfs(reuse, ROOTFS).await
    }
    pub async fn lease_at_rootfs(&self, reuse: &str, rootfs: &str) -> HomeImageLease {
        self.cache
            .prepare(Self::prepare_request(reuse, rootfs))
            .await
    }
    pub fn prepare_request<'a>(reuse: &'a str, rootfs: &'a str) -> HomeImagePrepareRequest<'a> {
        HomeImagePrepareRequest {
            identity: HomeImageLeaseIdentity {
                run_id: RunId::new_v4(),
                sandbox_id: sandbox::SandboxId::new_v4(),
                profile_name: PROFILE,
                rootfs_hash: rootfs,
                reuse_key: Some(reuse),
                working_dir: CWD,
                image_size_bytes: SIZE,
            },
            home_drive_required: true,
        }
    }
    pub async fn context(
        &self,
        reuse: &str,
        marker: &[u8],
        completed_at: &str,
        terminal: HomeCacheTerminalStatus,
        fingerprints: StorageFingerprints,
    ) -> HomeImagePromotionContext {
        let run_id = RunId::new_v4();
        let sandbox_id = sandbox::SandboxId::new_v4();
        let lease = self
            .cache
            .lease_active(HomeImageLeaseRequest {
                identity: HomeImageLeaseIdentity {
                    run_id,
                    sandbox_id,
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some(reuse),
                    working_dir: CWD,
                    image_size_bytes: SIZE,
                },
                home_drive_available: true,
            })
            .await;
        write_image(&self.paths.active_home_image(&sandbox_id), marker, SIZE);
        lease
            .into_promotion_context(HomeImagePromotionRequest {
                run_id,
                sandbox_id,
                restored_session_identity: None,
                terminal_status: terminal,
                completed_at: completed_at.into(),
                storage_fingerprints: fingerprints,
            })
            .unwrap()
    }
    pub async fn commit(&self, reuse: &str, marker: &[u8], timestamp: &str) -> HomeCacheMetadata {
        let context = self
            .context(
                reuse,
                marker,
                timestamp,
                HomeCacheTerminalStatus::Success,
                StorageFingerprints::default(),
            )
            .await;
        assert_eq!(
            context.promote().await.unwrap(),
            HomeImagePromotionOutcome::Promoted
        );
        drop(context);
        self.metadata(reuse).await
    }
    pub async fn metadata(&self, reuse: &str) -> HomeCacheMetadata {
        self.cache
            .read_valid_metadata(
                &self.cache.entry_paths(&self.key(reuse)).metadata(),
                PROFILE,
                reuse,
                CWD,
                SIZE,
            )
            .await
            .unwrap()
            .unwrap()
    }
    pub fn image(&self, reuse: &str, metadata: &HomeCacheMetadata) -> std::path::PathBuf {
        self.cache
            .entry_paths(&self.key(reuse))
            .image(&metadata.image_generation)
            .unwrap()
    }
}

pub(super) fn write_image(path: &Path, marker: &[u8], size: u64) {
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    create_image(path, marker, size).sync_all().unwrap();
}

pub(super) fn create_image(path: &Path, marker: &[u8], size: u64) -> std::fs::File {
    let image = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .open(path)
        .unwrap();
    image
        .set_permissions(std::fs::Permissions::from_mode(0o600))
        .unwrap();
    image.set_len(size).unwrap();
    image.write_all_at(marker, 4096).unwrap();
    image
}

pub(super) fn binding(
    generation: &str,
) -> guest_contracts::home_cache_history::HomeCacheHistoryProofBinding {
    use guest_contracts::home_cache_history::{
        HomeCacheHistoryProof, HomeCacheHistoryProofBinding,
    };
    use guest_contracts::session_history_identity::{
        SessionHistoryFramework, SessionHistoryIdentity, SessionHistoryRefKind,
        SessionHistorySourceRef,
    };
    use sha2::{Digest, Sha256};
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::Codex,
        "a".repeat(64),
        SessionHistoryRefKind::Blob,
        "b".repeat(64),
        1024,
        SessionHistorySourceRef::Codex {
            sessions_dir: "/home/user/.codex/sessions".into(),
            thread_id: uuid::Uuid::nil().to_string(),
        },
    )
    .unwrap();
    let proof = HomeCacheHistoryProof {
        format_version: 1,
        generation: generation.into(),
        identity,
    };
    let sha256 = hex::encode(Sha256::digest(proof.to_json_vec().unwrap()));
    HomeCacheHistoryProofBinding { proof, sha256 }
}
