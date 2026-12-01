use std::io;
use std::time::Duration;

#[cfg(any(test, feature = "test-support"))]
use guest_control_client::test_support::ConnectionScope;
use guest_control_client::{GuestConnectionTiming, GuestControlClient};
use tokio_util::task::AbortOnDropHandle;

const VSOCK_CONNECT_TIMEOUT: Duration = Duration::from_secs(30);

pub(crate) enum GuestConnectionTarget {
    Sandbox { id: String, observe: bool },
    Snapshot,
}

pub(crate) type GuestConnectionTask = AbortOnDropHandle<(
    io::Result<GuestControlClient>,
    Option<GuestConnectionTiming>,
)>;

pub(crate) fn spawn_guest_connection(
    vsock_path: String,
    target: GuestConnectionTarget,
) -> GuestConnectionTask {
    #[cfg(any(test, feature = "test-support"))]
    let connection_scope = match &target {
        GuestConnectionTarget::Sandbox { .. } => ConnectionScope::current(),
        GuestConnectionTarget::Snapshot => None,
    };

    // Dropping the startup workflow also aborts its pending listener or handshake.
    AbortOnDropHandle::new(tokio::spawn(async move {
        let connection = async move {
            match target {
                GuestConnectionTarget::Sandbox { id, observe: true } => {
                    let (result, timing) =
                        GuestControlClient::wait_for_connection_with_timing_for_sandbox(
                            &vsock_path,
                            VSOCK_CONNECT_TIMEOUT,
                            &id,
                        )
                        .await;
                    (result, Some(timing))
                }
                GuestConnectionTarget::Sandbox { id, observe: false } => (
                    GuestControlClient::wait_for_connection_for_sandbox(
                        &vsock_path,
                        VSOCK_CONNECT_TIMEOUT,
                        &id,
                    )
                    .await,
                    None,
                ),
                GuestConnectionTarget::Snapshot => (
                    GuestControlClient::wait_for_connection(&vsock_path, VSOCK_CONNECT_TIMEOUT)
                        .await,
                    None,
                ),
            }
        };
        #[cfg(any(test, feature = "test-support"))]
        let connection = async move {
            match connection_scope {
                Some(scope) => scope.scope(connection).await,
                None => connection.await,
            }
        };
        connection.await
    }))
}

pub(crate) async fn abort_and_join_guest_connection(task: GuestConnectionTask) {
    task.abort();
    let _ = task.await;
}
