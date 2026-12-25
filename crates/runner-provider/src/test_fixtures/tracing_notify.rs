use std::sync::Arc;
use std::time::Duration;

use tokio::sync::Notify;
use tracing::{Event, Subscriber};
use tracing_subscriber::layer::{Context, Layer};
use tracing_test_support::{CapturedEvent, CapturedEvents};

/// `CapturedEvents` paired with a `Notify` woken whenever a tracing event is recorded.
#[derive(Clone, Default)]
pub(crate) struct NotifyingCapturedEvents {
    events: CapturedEvents,
    changed: Arc<Notify>,
}

impl NotifyingCapturedEvents {
    pub(crate) fn entries(&self) -> Vec<CapturedEvent> {
        self.events.entries()
    }

    pub(crate) fn clear(&self) {
        self.events.clear();
    }

    pub(crate) async fn wait_for<T>(
        &self,
        timeout: Duration,
        context: &str,
        mut extract: impl FnMut(&[CapturedEvent]) -> Option<T>,
    ) -> T {
        tokio::time::timeout(timeout, async {
            loop {
                let notified = self.changed.notified();
                tokio::pin!(notified);
                notified.as_mut().enable();
                let entries = self.events.entries();
                if let Some(matched) = extract(&entries) {
                    return matched;
                }
                notified.await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{context}"))
    }
}

impl<S: Subscriber> Layer<S> for NotifyingCapturedEvents {
    fn on_event(&self, event: &Event<'_>, ctx: Context<'_, S>) {
        self.events.on_event(event, ctx);
        self.changed.notify_waiters();
    }
}
