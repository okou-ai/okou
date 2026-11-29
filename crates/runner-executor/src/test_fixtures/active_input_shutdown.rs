//! Drive the Runner active-input shutdown grace after its real timer is armed.

use std::future::Future;
use std::task::Poll;
use std::time::Duration;

use tokio::sync::mpsc;
use tokio::time::{Timeout, error::Elapsed};

tokio::task_local! {
    static SHUTDOWN_GRACE_OBSERVER: Option<mpsc::Sender<Duration>>;
}

/// Observe the grace of the controlled forwarder within this fixture.
pub fn observe_shutdown_grace<T>(
    observer: Option<mpsc::Sender<Duration>>,
    task: impl Future<Output = T>,
) -> impl Future<Output = T> {
    SHUTDOWN_GRACE_OBSERVER.scope(observer, task)
}

/// Carry the fixture's observation across an owned task spawn.
pub fn inherit_shutdown_grace_observer<T>(
    task: impl Future<Output = T>,
) -> impl Future<Output = T> {
    observe_shutdown_grace(
        SHUTDOWN_GRACE_OBSERVER
            .try_with(Clone::clone)
            .unwrap_or_default(),
        task,
    )
}

pub(crate) async fn wait_for_shutdown_grace<F: Future>(
    grace: Timeout<F>,
    duration: Duration,
) -> Result<F::Output, Elapsed> {
    let Some(observer) = SHUTDOWN_GRACE_OBSERVER
        .try_with(Clone::clone)
        .unwrap_or_default()
    else {
        return grace.await;
    };
    tokio::pin!(grace);
    if let Poll::Ready(result) = futures_util::poll!(grace.as_mut()) {
        return result;
    }
    // One pending poll arms the original timeout. The owning test advances it
    // only after its other real I/O observations have completed.
    let _ = observer.try_send(duration);
    grace.await
}

/// Advance the original armed timer in a current-thread fixture.
pub async fn advance_armed_shutdown_grace(armed: &mut mpsc::Receiver<Duration>, bound: Duration) {
    let duration = tokio::time::timeout(bound, armed.recv())
        .await
        .expect("active-input shutdown grace was not armed")
        .expect("active-input shutdown grace observer closed");
    raw_http_test_support::clock::advance_timer_phase(duration).await;
}
