//! Readiness producers retained by the original Sandbox, not borrowed observers.

use std::future::Future;
use std::io;
use std::panic::AssertUnwindSafe;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::FutureExt;
use futures_util::future::{BoxFuture, Shared};
use sandbox::{SandboxUnparkObserver, SandboxUnparkStage, SandboxUnparkStageOutcome};
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct UnparkStageTiming {
    pub(super) stage: SandboxUnparkStage,
    pub(super) duration: Duration,
    pub(super) success: bool,
    pub(super) outcome: Option<SandboxUnparkStageOutcome>,
}

#[derive(Debug)]
struct Failure {
    kind: io::ErrorKind,
    message: String,
}

pub(super) struct Step {
    producer: Shared<BoxFuture<'static, Result<(), Arc<Failure>>>>,
}

impl Step {
    pub(super) fn new(future: impl Future<Output = io::Result<()>> + Send + 'static) -> Self {
        Self {
            producer: async move {
                AssertUnwindSafe(future)
                    .catch_unwind()
                    .await
                    .unwrap_or_else(|_| {
                        Err(io::Error::other("native transition producer panicked"))
                    })
                    .map_err(|error| {
                        Arc::new(Failure {
                            kind: error.kind(),
                            message: error.to_string(),
                        })
                    })
            }
            .boxed()
            .shared(),
        }
    }

    /// Losing this observation leaves the original producer/result here.
    pub(super) async fn join(&self) -> io::Result<()> {
        self.producer
            .clone()
            .await
            .map_err(|error| io::Error::new(error.kind, error.message.clone()))
    }
}

pub(super) struct Attempt {
    pub(super) id: Uuid,
    pub(super) native: Step,
    pub(super) guest: Step,
    native_stages: Arc<Mutex<Vec<UnparkStageTiming>>>,
    guest_stage: Arc<Mutex<Option<UnparkStageTiming>>>,
}

impl Attempt {
    pub(super) fn with_stages(
        id: Uuid,
        native: impl Future<Output = io::Result<()>> + Send + 'static,
        guest: impl Future<Output = io::Result<()>> + Send + 'static,
        native_stages: Arc<Mutex<Vec<UnparkStageTiming>>>,
        guest_stage: Arc<Mutex<Option<UnparkStageTiming>>>,
    ) -> Self {
        Self {
            id,
            native: Step::new(native),
            guest: Step::new(guest),
            native_stages,
            guest_stage,
        }
    }

    pub(super) fn report_stages(&self, observer: &mut dyn SandboxUnparkObserver) {
        let native = self
            .native_stages
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        for record in native {
            observer.record_stage(
                record.stage,
                record.duration,
                record.success,
                record.outcome,
            );
        }
        let guest = *self
            .guest_stage
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(record) = guest {
            observer.record_stage(
                record.stage,
                record.duration,
                record.success,
                record.outcome,
            );
        }
    }
}

#[cfg(test)]
mod tests;
