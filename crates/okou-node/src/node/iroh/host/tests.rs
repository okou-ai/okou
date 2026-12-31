use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::NodeContextOptions, iroh::TUNNEL_V3_ALPN, sandbox::Services, ticket::TicketKeys,
};
use iroh::{EndpointAddr, endpoint::ConnectionError};
use tokio::{net::UdpSocket, sync::Notify, time::timeout};
use uuid::Uuid;

#[derive(Debug, Clone, Copy)]
enum Stage {
    Quic,
    Control,
}

async fn sandbox_handshake_close(
    stops: &[SandboxStop],
    refresh: bool,
    stage: Stage,
) -> ConnectionError {
    let thread = Uuid::new_v4();
    let services = Services::for_test(Uuid::new_v4(), thread);
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Sandbox,
        desktop_version: None,
        keys: TicketKeys::from_static(Default::default()),
        directories: Arc::new(DirectoryBrowser::new("/".into())),
        node_id: Some(thread.to_string()),
    });
    assert!(ctx.thread_services.set(services.clone()).is_ok());
    let config = IrohEndpointConfig {
        bind_addr: Some("127.0.0.1:0".parse().unwrap()),
        ..Default::default()
    };
    let client = build_endpoint(&IrohIdentity::ephemeral(), &config)
        .await
        .unwrap();
    let run_exit = CancellationToken::new();
    let mut host = IrohHost::bind_with(
        IrohIdentity::ephemeral(),
        ctx.clone(),
        run_exit.child_token(),
        config,
    )
    .await
    .unwrap();
    let server = host.server.endpoint();
    let server_addr = server.bound_sockets()[0];
    let client_addr = client.bound_sockets()[0];
    let relay = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let target = EndpointAddr::new(server.id()).with_ip_addr(relay.local_addr().unwrap());

    let accepted = Notify::new();
    let shutdown = async {
        accepted.notified().await;
        if refresh {
            // Replace the listener while it still owns this connection.
            host.refresh_pending = true;
            host.configure(
                &["https://127.0.0.1:1".into()],
                Some("fresh".into()),
                Duration::ZERO,
            )
            .await
            .unwrap();
        }
        // Apply the stops in order before the connection task handles shutdown.
        for &cause in stops {
            services.stop(cause);
            if cause == SandboxStop::RunExit {
                run_exit.cancel();
            }
        }
        ctx.shutdown();
        host.shutdown().await;
    };
    let dial = async {
        let conn = client.connect(target, TUNNEL_V3_ALPN).await.unwrap();
        if matches!(stage, Stage::Control) {
            // Wait for a QUIC acknowledgement without opening the control stream.
            let mut probe = conn.open_uni().await.unwrap();
            probe.finish().unwrap();
            probe.stopped().await.unwrap();
            accepted.notify_one();
        }
        let reason = conn.closed().await;
        client.close().await;
        reason
    };

    // For a pending QUIC handshake, withhold the first reply until shutdown.
    let forward = async {
        tokio::pin!(dial);
        let mut buf = vec![0; 65535];
        loop {
            let (len, src) = tokio::select! {
                reason = &mut dial => break reason,
                packet = relay.recv_from(&mut buf) => packet.unwrap(),
            };
            let dst = if src == server_addr {
                if matches!(stage, Stage::Quic) {
                    accepted.notify_one();
                    ctx.shutdown.cancelled().await;
                }
                client_addr
            } else {
                server_addr
            };
            relay.send_to(&buf[..len], dst).await.unwrap();
        }
    };
    timeout(Duration::from_secs(5), async {
        tokio::join!(shutdown, forward).1
    })
    .await
    .unwrap()
}

#[tokio::test]
async fn sandbox_shutdown_preserves_the_close_reason_during_handshake() {
    // Host drain also runs after Guest exit.
    let stops = [SandboxStop::RunExit, SandboxStop::HostFailure];
    for (refresh, stage) in [
        (false, Stage::Quic),
        (true, Stage::Quic),
        (true, Stage::Control),
    ] {
        let reason = sandbox_handshake_close(&stops, refresh, stage).await;
        assert!(
            matches!(&reason, ConnectionError::ApplicationClosed(close)
                if close.error_code.into_inner() == 403 && close.reason.as_ref() == b"shutdown"),
            "refresh={refresh}, stage={stage:?}: {reason:?}"
        );
    }
}

async fn assert_host_failure(stops: &[SandboxStop]) {
    let reason = sandbox_handshake_close(stops, true, Stage::Quic).await;
    assert!(
        matches!(reason, ConnectionError::ConnectionClosed(_)),
        "pending QUIC handshake: {reason:?}"
    );

    let reason = sandbox_handshake_close(stops, true, Stage::Control).await;
    assert!(
        matches!(&reason, ConnectionError::ApplicationClosed(close)
            if close.error_code.into_inner() == 0 && close.reason.as_ref() == b"link closed"),
        "opening control stream: {reason:?}"
    );
}

#[tokio::test]
async fn retired_listener_reports_host_failure_during_handshake() {
    assert_host_failure(&[SandboxStop::HostFailure]).await;
}

#[tokio::test]
async fn guest_exit_preserves_an_earlier_host_failure() {
    assert_host_failure(&[SandboxStop::HostFailure, SandboxStop::RunExit]).await;
}
