use std::io;
use std::sync::Arc;

use bytes::Bytes;
use runner_rpc_proto::debug_events::{self, MAX_BATCH_BYTES, MAX_BATCH_EVENTS, RPC_TIMEOUT};
use runner_rpc_proto::{Request, Response, ResponseReader, VERSION};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc};
use tokio_util::task::AbortOnDropHandle;

const QUEUE_BYTES: usize = 2 * MAX_BATCH_BYTES;
const QUEUE_EVENTS: usize = 128;
pub(super) const EVENT_SEPARATOR: &[u8] = b"\n";

struct Event {
    data: Bytes,
    budget: OwnedSemaphorePermit,
}

pub(super) struct Sender {
    queue: mpsc::Sender<Event>,
    budget: Arc<Semaphore>,
}

impl Sender {
    pub(super) fn start() -> (Self, AbortOnDropHandle<()>) {
        let (queue, receiver) = mpsc::channel(QUEUE_EVENTS);
        let sender = Self {
            queue,
            budget: Arc::new(Semaphore::new(QUEUE_BYTES)),
        };
        (
            sender,
            AbortOnDropHandle::new(tokio::spawn(deliver(receiver))),
        )
    }

    pub(super) fn offer(&self, data: Bytes) {
        let size = data.len() + EVENT_SEPARATOR.len();
        if size > MAX_BATCH_BYTES {
            return;
        }
        #[cfg(feature = "test-support")]
        super::test_support::record_debug_event_payload(&data);
        if let Ok(budget) = Arc::clone(&self.budget).try_acquire_many_owned(size as u32) {
            let _ = self.queue.try_send(Event { data, budget });
        }
    }

    #[cfg(test)]
    pub(super) fn capture_event() -> (Self, impl Future<Output = Bytes>) {
        let (queue, mut receiver) = mpsc::channel::<Event>(1);
        let sender = Self {
            queue,
            budget: Arc::new(Semaphore::new(QUEUE_BYTES)),
        };
        (sender, async move { receiver.recv().await.unwrap().data })
    }
}

async fn deliver(mut queue: mpsc::Receiver<Event>) {
    let mut pending = None;
    loop {
        let first = match pending.take() {
            Some(event) => event,
            None => match queue.recv().await {
                Some(event) => event,
                None => return,
            },
        };
        let mut batch = Vec::with_capacity(first.data.len() + EVENT_SEPARATOR.len());
        batch.extend_from_slice(&first.data);
        batch.extend_from_slice(EVENT_SEPARATOR);
        let mut permits = vec![first.budget];

        while permits.len() < MAX_BATCH_EVENTS {
            let Ok(event) = queue.try_recv() else {
                break;
            };
            if batch.len() + event.data.len() + EVENT_SEPARATOR.len() > MAX_BATCH_BYTES {
                pending = Some(event);
                break;
            }
            batch.extend_from_slice(&event.data);
            batch.extend_from_slice(EVENT_SEPARATOR);
            permits.push(event.budget);
        }

        let _ = tokio::time::timeout(RPC_TIMEOUT, send_batch(&batch)).await;
    }
}

async fn send_batch(batch: &[u8]) -> io::Result<()> {
    let mut stream = runner_rpc_client::connect_vsock().await?;
    let request = Request {
        version: VERSION,
        method: debug_events::METHOD.into(),
        params: serde_json::value::to_raw_value(&serde_json::json!({}))?,
        remaining_ms: None,
    };
    runner_rpc_proto::write_request(&mut stream, &request).await?;
    debug_events::write_batch(&mut stream, batch).await?;

    let mut responses = ResponseReader::new(stream);
    if matches!(responses.next().await?, Some(Response::Result { .. }))
        && responses.next().await?.is_none()
    {
        Ok(())
    } else {
        Err(io::Error::other("debug event batch rejected"))
    }
}
