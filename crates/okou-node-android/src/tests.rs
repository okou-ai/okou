use std::time::Duration;

use okou_node::node::iroh::{
    endpoint::{IrohEndpointConfig, build_endpoint, wait_relay_online},
    identity::IrohIdentity,
    relay_server::LocalIrohRelay,
};
use serde_json::json;
use tokio::time::timeout;

use crate::transport::{Result, Viewer, probe};

const LIMIT: Duration = Duration::from_secs(20);

#[tokio::test]
async fn independent_viewers_reach_a_restarted_restricted_host() -> Result<()> {
    timeout(LIMIT, async {
        for _ in 0..2 {
            let (host, offer) = probe().await?;
            let first = Viewer::connect(&offer).await?;
            let other = Viewer::connect(&offer).await?;
            assert_ne!(first.endpoint.id(), other.endpoint.id());
            assert_ne!(other.endpoint.id(), other.connection.remote_id());
            first.close().await;

            let control = other.open().await?;
            assert!(other.path().is_some_and(|[direct, _]| direct == 1));
            // No V3 hello or grants. The host must reject the frame even
            // though the QUIC handshake with the expected peer succeeded.
            let mut tx = control.tx.lock().await;
            tx.write_all(b"\0\0\0\x02{}").await?;
            tx.finish()?;
            let length = control.read(4, true).await?.unwrap();
            let size = u32::from_be_bytes(length.try_into().unwrap());
            let frame = control.read(size as usize, true).await?.unwrap();
            let error: serde_json::Value = serde_json::from_slice(&frame)?;
            assert_eq!(error["type"], "error");
            assert_eq!(error["code"], "protocol_error");
            other.close().await;
            host.shutdown().await;
        }
        Ok(())
    })
    .await?
}

#[tokio::test]
async fn relay_only_peer_allows_duplex_streams_and_survives_local_host_stop() -> Result<()> {
    timeout(LIMIT, async {
        let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse()?, None).await?;
        let identity = IrohIdentity::ephemeral();
        let config = IrohEndpointConfig {
            relay_urls: vec![relay.url()],
            relay_only: true,
            accept_inbound: true,
            ..Default::default()
        };
        let peer = build_endpoint(&identity, &config).await?;
        assert!(wait_relay_online(&peer, Duration::from_secs(5)).await);
        let offer = serde_json::to_vec(&json!({
            "endpointId": identity.endpoint_id_hex(),
            "relayUrls": [relay.url()],
            "directAddrs": [],
        }))?;
        let (phone, _) = probe().await?;
        let (viewer, connection) = tokio::join!(Viewer::connect(&offer), async {
            peer.accept().await.unwrap().await.unwrap()
        });
        let viewer = viewer?;
        assert!(viewer.path().is_some_and(|[direct, _]| direct == 0));
        let data = viewer.open().await?;
        let blocked = data.read(8192, false);
        tokio::pin!(blocked);
        tokio::select! {
            biased;
            _ = &mut blocked => panic!("read completed before the peer sent anything"),
            _ = phone.shutdown() => {}
        }
        data.tx.lock().await.write_all(b"hello").await?;
        let (mut reply, mut incoming) = connection.accept_bi().await?;
        let mut request = [0; 5];
        incoming.read_exact(&mut request).await?;
        assert_eq!(&request, b"hello");

        let clipboard = viewer.open().await?;
        clipboard.tx.lock().await.write_all(b"clip").await?;
        let (_, mut second) = connection.accept_bi().await?;
        let mut bytes = [0; 4];
        second.read_exact(&mut bytes).await?;
        assert_eq!(&bytes, b"clip");
        reply.write_all(b"x").await?;
        reply.finish()?;
        assert_eq!(blocked.await?, Some(vec![b'x']));
        assert_eq!(data.read(8192, false).await?, None);
        viewer.close().await;
        peer.close().await;
        relay.shutdown().await;
        Ok(())
    })
    .await?
}

#[tokio::test]
async fn a_different_key_cannot_impersonate_the_offered_endpoint() -> Result<()> {
    let (host, offer) = probe().await?;
    let mut target: serde_json::Value = serde_json::from_slice(&offer)?;
    target["endpointId"] = json!(IrohIdentity::ephemeral().endpoint_id_hex());
    let forged = serde_json::to_vec(&target)?;
    let result = timeout(Duration::from_secs(2), Viewer::connect(&forged)).await;
    assert!(!matches!(result, Ok(Ok(_))));
    host.shutdown().await;
    Ok(())
}
