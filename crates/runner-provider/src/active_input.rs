use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use guest_contracts::active_input::encoded_active_input_len;
use tokio::sync::watch;
use uuid::Uuid;

use api_contracts::generated::{
    constants::runners::ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES as ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES_U64,
    types::runners::runs::steerable_inputs::next::Response as NextSteerableInputResponse,
};

use crate::error::ProviderResult;
use crate::local_queue::{ActiveInputEntry, LocalQueue};
use crate::provider::ApiClient;
use runner_types::ids::RunId;

/// Shared active-input payload limit across API, vsock, and guest process-control IPC.
pub const ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES: usize =
    ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES_U64 as usize;
const _: () = assert!(
    ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES == guest_control_proto::EXEC_CONTROL_MAX_PAYLOAD_BYTES,
    "API active-input payload limit must match the vsock exec-control limit",
);
const _: () = assert!(
    ACTIVE_INPUT_CONTROL_PAYLOAD_MAX_BYTES == process_control_ipc::MAX_CONTROL_PAYLOAD_BYTES,
    "API active-input payload limit must match the guest process-control IPC limit",
);

pub fn identified_active_input_payload_len(text: &str) -> Result<usize, serde_json::Error> {
    let event_id = Uuid::nil().hyphenated().to_string();
    encoded_active_input_len(&event_id, text)
}

/// Stable input identity for a local-queue entry, which has no chat event.
pub fn local_active_input_event_id(run_id: RunId, sequence: u64) -> String {
    Uuid::new_v5(
        &Uuid::NAMESPACE_OID,
        format!("vm0:local-active-input:{run_id}:{sequence}").as_bytes(),
    )
    .hyphenated()
    .to_string()
}

pub enum ActiveInputSource {
    LocalQueue(LocalQueueActiveInputSource),
    Api(ApiActiveInputSource),
}

#[derive(Clone)]
pub struct LocalQueueActiveInputSource {
    pub queue: LocalQueue,
    pub run_id: RunId,
}

pub struct ApiActiveInputSource {
    api: ApiClient,
    sandbox_token: String,
    reader: ActiveInputReader,
}

pub enum ActiveInputBatch {
    Local(Option<ActiveInputEntry>),
    Api(NextSteerableInputResponse),
}

const LOCAL_ACTIVE_INPUT_POLL_INTERVAL: Duration = Duration::from_millis(250);

#[derive(Clone, Default)]
pub struct ActiveInputReaders {
    by_run: Arc<Mutex<HashMap<RunId, watch::Sender<()>>>>,
}

struct ActiveInputReader {
    run_id: RunId,
    wake: watch::Sender<()>,
    pending: watch::Receiver<()>,
    registry: ActiveInputReaders,
}

impl ActiveInputReaders {
    fn register(&self, run_id: RunId) -> ActiveInputReader {
        let (wake, pending) = watch::channel(());
        self.by_run
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(run_id, wake.clone());
        ActiveInputReader {
            run_id,
            wake,
            pending,
            registry: self.clone(),
        }
    }

    /// The API owns the queue. One pending wake per reader is enough to pull
    /// its next eligible input, including when a wake arrives during a read.
    pub fn wake(&self, runs: &[RunId]) {
        let readers = self.by_run.lock().unwrap_or_else(|e| e.into_inner());
        for run in runs {
            if let Some(reader) = readers.get(run) {
                reader.send_replace(());
            }
        }
    }
}

impl Drop for ActiveInputReader {
    fn drop(&mut self) {
        let mut readers = self
            .registry
            .by_run
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if readers
            .get(&self.run_id)
            .is_some_and(|current| current.same_channel(&self.wake))
        {
            readers.remove(&self.run_id);
        }
    }
}

impl ActiveInputSource {
    pub fn local_queue(queue: LocalQueue, run_id: RunId) -> Self {
        Self::LocalQueue(LocalQueueActiveInputSource { queue, run_id })
    }

    pub fn api(
        api: ApiClient,
        run_id: RunId,
        sandbox_token: String,
        readers: &ActiveInputReaders,
    ) -> Self {
        Self::Api(ApiActiveInputSource {
            api,
            sandbox_token,
            reader: readers.register(run_id),
        })
    }

    pub async fn read(&mut self, next_local_sequence: u64) -> ProviderResult<ActiveInputBatch> {
        match self {
            Self::LocalQueue(source) => {
                let source = source.clone();
                let entry = tokio::task::spawn_blocking(move || {
                    source
                        .queue
                        .read_active_input_entry_sync(source.run_id, next_local_sequence)
                })
                .await
                .map_err(|error| {
                    crate::error::ProviderError::Internal(format!(
                        "active-input reader task failed: {error}"
                    ))
                })?;
                Ok(ActiveInputBatch::Local(entry))
            }
            Self::Api(source) => read_api_active_input(source).await,
        }
    }

    /// Local queues poll. API sources wait for a wake for this run.
    /// The caller owns cancellation.
    pub async fn wait_until_next_read(&mut self) {
        match self {
            Self::LocalQueue(_) => tokio::time::sleep(LOCAL_ACTIVE_INPUT_POLL_INTERVAL).await,
            Self::Api(source) => {
                // The reader owns a sender, so the channel stays open while it waits.
                let _ = source.reader.pending.changed().await;
            }
        }
    }
}

async fn read_api_active_input(source: &ApiActiveInputSource) -> ProviderResult<ActiveInputBatch> {
    source
        .api
        .next_steerable_input(source.reader.run_id, &source.sandbox_token)
        .await
        .map(ActiveInputBatch::Api)
}

#[cfg(test)]
mod tests;
