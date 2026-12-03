use std::ffi::OsStr;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use nbd_cow::cow::{RestoredCowLayer, bitmap_path_for};
use tracing::info;

use super::{
    CowPoolConfig, CowPoolError, PreparedCowSlot, PrewarmedSlot, SlotSpawner, destroy_slot_async,
};
use crate::command;
use crate::duration::duration_ms;

const COW_SPARSE_COPY_TIMEOUT: Duration = Duration::from_secs(300);

#[derive(Clone)]
pub(super) struct CowFileConfig {
    pub(super) workspaces_dir: PathBuf,
    pub(super) base_image: PathBuf,
    pub(super) base_size: u64,
    pub(super) golden_cow: Option<PathBuf>,
}

pub(super) fn default_slot_spawner() -> SlotSpawner {
    Arc::new(|config| tokio::spawn(prepare_slot(config)))
}

// ---------------------------------------------------------------------------
// Slot creation and teardown helpers
// ---------------------------------------------------------------------------

async fn prepare_slot(config: CowPoolConfig) -> Result<PreparedCowSlot, CowPoolError> {
    let file_started = Instant::now();
    let create_config = CowFileConfig {
        workspaces_dir: config.workspaces_dir,
        base_image: config.base_image,
        base_size: config.base_size,
        golden_cow: config.golden_cow,
    };
    let (slot, restored_layer) = create_slot(&create_config).await?;
    let file_elapsed_ms = duration_ms(file_started.elapsed());

    let nbd_started = Instant::now();
    let device_result = match restored_layer {
        Some(layer) => config.device_pool.create_restored_cow_device(layer).await,
        None => {
            config
                .device_pool
                .create_cow_device(
                    &create_config.base_image,
                    &slot.cow_file(),
                    create_config.base_size,
                )
                .await
        }
    };
    let nbd_elapsed_ms = duration_ms(nbd_started.elapsed());
    info!(
        file_elapsed_ms,
        nbd_elapsed_ms,
        success = device_result.is_ok(),
        "prepared COW slot resources"
    );

    let device = match device_result {
        Ok(device) => device,
        Err(error) => {
            destroy_slot_async(slot).await;
            return Err(CowPoolError::CowDeviceCreation(error.to_string()));
        }
    };
    Ok(PreparedCowSlot::new(slot, device))
}

/// Prepare the slot's files and load the COW layer when restoring a snapshot.
pub(super) async fn create_slot(
    config: &CowFileConfig,
) -> Result<(PrewarmedSlot, Option<RestoredCowLayer>), CowPoolError> {
    create_slot_with_copy_timeout(config, COW_SPARSE_COPY_TIMEOUT).await
}

pub(super) async fn create_slot_with_copy_timeout(
    config: &CowFileConfig,
    copy_timeout: Duration,
) -> Result<(PrewarmedSlot, Option<RestoredCowLayer>), CowPoolError> {
    let id = uuid::Uuid::new_v4().to_string();
    let workspace = config.workspaces_dir.join(&id);
    let cow_file = workspace.join("cow.img");

    match create_cow_file(config, &workspace, &cow_file, copy_timeout).await {
        Ok(layer) => Ok((PrewarmedSlot::new(id, workspace), layer)),
        Err(e) => {
            // Best-effort cleanup: remove any partially-created workspace.
            let _ = tokio::fs::remove_dir_all(&workspace).await;
            Err(e)
        }
    }
}

/// Copy and open snapshot storage or allocate a fresh COW file.
async fn create_cow_file(
    config: &CowFileConfig,
    workspace: &Path,
    cow_file: &Path,
    copy_timeout: Duration,
) -> Result<Option<RestoredCowLayer>, CowPoolError> {
    tokio::fs::create_dir_all(workspace)
        .await
        .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))?;
    validate_base_size(config.base_size)?;
    match &config.golden_cow {
        Some(golden) => {
            sparse_copy(golden, cow_file, copy_timeout).await?;
            ensure_owner_read_write(cow_file).await?;
            // Snapshot restore requires the dirty bitmap sidecar to preserve COW reads.
            sparse_copy(
                &bitmap_path_for(golden),
                &bitmap_path_for(cow_file),
                copy_timeout,
            )
            .await?;
            let base_image = config.base_image.clone();
            let base_size = config.base_size;
            let cow_file = cow_file.to_path_buf();
            let layer = tokio::task::spawn_blocking(move || {
                RestoredCowLayer::open(&base_image, &cow_file, base_size)
            })
            .await
            .map_err(|e| CowPoolError::CowFileCreation(format!("restore COW layer task: {e}")))?
            .map_err(|e| CowPoolError::CowFileCreation(format!("restore COW layer: {e}")))?;
            Ok(Some(layer))
        }
        None => {
            let f = tokio::fs::File::create(cow_file)
                .await
                .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))?;
            f.set_len(config.base_size)
                .await
                .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))?;
            Ok(None)
        }
    }
}

fn validate_base_size(base_size: u64) -> Result<(), CowPoolError> {
    if base_size == 0 {
        return Err(CowPoolError::CowFileCreation(
            "base image size is empty".to_string(),
        ));
    }

    let block_size = nbd_cow::BLOCK_SIZE as u64;
    if !base_size.is_multiple_of(block_size) {
        return Err(CowPoolError::CowFileCreation(format!(
            "base image size {base_size} is not a multiple of {block_size} bytes"
        )));
    }

    Ok(())
}

async fn ensure_owner_read_write(path: &Path) -> Result<(), CowPoolError> {
    let metadata = tokio::fs::metadata(path)
        .await
        .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))?;
    let mut permissions = metadata.permissions();
    let mode = permissions.mode();
    let mode_with_owner_rw = mode | 0o600;
    if mode_with_owner_rw != mode {
        permissions.set_mode(mode_with_owner_rw);
        tokio::fs::set_permissions(path, permissions)
            .await
            .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))?;
    }
    Ok(())
}

async fn sparse_copy(src: &Path, dst: &Path, timeout: Duration) -> Result<(), CowPoolError> {
    let args = [
        OsStr::new("--sparse=always"),
        OsStr::new("--"),
        src.as_os_str(),
        dst.as_os_str(),
    ];
    command::exec_status_os_with_timeout(OsStr::new("cp"), &args, timeout)
        .await
        .map_err(|e| CowPoolError::CowFileCreation(e.to_string()))
}
