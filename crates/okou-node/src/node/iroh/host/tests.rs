use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::{context::NodeContextOptions, iroh::TUNNEL_V3_ALPN, ticket::TicketKeys};
use iroh::{EndpointAddr, endpoint::ConnectionError};
use tokio::{net::UdpSocket, sync::Notify, time::timeout};

enum Stop {
    RunExit,
    HostFailure,
}

async fn sandbox_handshake_close(cause: Stop, refresh: bool) -> ConnectionError {
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Sandbox,
        desktop_version: None,
        keys: TicketKeys::from_static(Default::default()),
        directories: Arc::new(DirectoryBrowser::new("/".into())),
        node_id: Some(uuid::Uuid::new_v4().to_string()),
    });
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
            // Replace the listener while its direct handshake is in flight.
            host.refresh_pending = true;
            host.configure(
                &["https://127.0.0.1:1".into()],
                Some("fresh".into()),
                Duration::ZERO,
            )
            .await
            .unwrap();
        }
        if matches!(cause, Stop::RunExit) {
            run_exit.cancel();
        }
        ctx.shutdown();
        host.shutdown().await;
    };
    let dial = async {
        let conn = client.connect(target, TUNNEL_V3_ALPN).await.unwrap();
        let reason = conn.closed().await;
        client.close().await;
        reason
    };

    // Hold the first reply until shutdown starts, then forward normally.
    let forward = async {
        tokio::pin!(dial);
        let mut buf = vec![0; 65535];
        loop {
            let (len, src) = tokio::select! {
                reason = &mut dial => break reason,
                packet = relay.recv_from(&mut buf) => packet.unwrap(),
            };
            let dst = if src == server_addr {
                accepted.notify_one();
                ctx.shutdown.cancelled().await;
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
    for refresh in [false, true] {
        let reason = sandbox_handshake_close(Stop::RunExit, refresh).await;
        assert!(
            matches!(&reason, ConnectionError::ApplicationClosed(close)
                if close.error_code.into_inner() == 403 && close.reason.as_ref() == b"shutdown"),
            "refresh={refresh}: {reason:?}"
        );
    }
}

#[tokio::test]
async fn retired_listener_aborts_a_pending_handshake_on_host_failure() {
    let reason = sandbox_handshake_close(Stop::HostFailure, true).await;
    assert!(
        matches!(reason, ConnectionError::ConnectionClosed(_)),
        "{reason:?}"
    );
}
