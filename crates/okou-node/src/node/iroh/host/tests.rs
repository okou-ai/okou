use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::{context::NodeContextOptions, iroh::TUNNEL_V3_ALPN, ticket::TicketKeys};
use iroh::{EndpointAddr, endpoint::ConnectionError};
use tokio::{net::UdpSocket, time::timeout};

#[tokio::test]
async fn sandbox_shutdown_preserves_the_close_reason_during_handshake() {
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
    let stop = CancellationToken::new();
    let host = IrohHost::bind_with(
        IrohIdentity::ephemeral(),
        ctx.clone(),
        stop.child_token(),
        config,
    )
    .await
    .unwrap();
    let server = host.server.endpoint();
    let server_addr = server.bound_sockets()[0];
    let client_addr = client.bound_sockets()[0];
    let relay = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let target = EndpointAddr::new(server.id()).with_ip_addr(relay.local_addr().unwrap());

    let shutdown = async {
        stop.cancelled().await;
        ctx.shutdown();
        host.shutdown().await;
    };
    let dial = async {
        let conn = client.connect(target, TUNNEL_V3_ALPN).await.unwrap();
        let reason = conn.closed().await;
        client.close().await;
        reason
    };

    // The first reply proves the server accepted the connection. Stop the
    // Run before the client can complete the handshake, then forward normally.
    let reason = timeout(Duration::from_secs(5), async {
        let finish = async { tokio::join!(shutdown, dial) };
        tokio::pin!(finish);
        let mut buf = vec![0; 65535];
        loop {
            let (len, src) = tokio::select! {
                ((), reason) = &mut finish => break reason,
                packet = relay.recv_from(&mut buf) => packet.unwrap(),
            };
            let dst = if src == server_addr {
                stop.cancel();
                client_addr
            } else {
                server_addr
            };
            relay.send_to(&buf[..len], dst).await.unwrap();
        }
    })
    .await
    .unwrap();
    assert!(
        matches!(&reason, ConnectionError::ApplicationClosed(close)
            if close.error_code.into_inner() == 403 && close.reason.as_ref() == b"shutdown"),
        "{reason:?}"
    );
}
