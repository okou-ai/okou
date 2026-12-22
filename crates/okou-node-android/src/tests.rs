use std::time::Duration;

use okou_node::node::{
    iroh::{
        endpoint::{IrohEndpointConfig, build_endpoint, wait_relay_online},
        identity::{IrohIdentity, IrohTransportRegistration, verify_endpoint_proof},
        relay_server::LocalIrohRelay,
    },
    ticket::{PublicKeyEntry, PublicKeySet, TICKET_TYPE, TicketKeys},
};
use serde_json::json;
use tokio::sync::mpsc;
use tokio::time::timeout;

use crate::{
    host::{HostHandle, HostIdentity},
    transport::{Result, Viewer, probe},
};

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

#[test]
fn host_identity_creates_verifiable_proof_and_rejects_empty_installation() -> Result<()> {
    assert!(HostIdentity::create("   ").is_err());
    let installation = "11111111-1111-4111-8111-111111111111";
    let (_identity, raw) = HostIdentity::create(installation)?;
    let reg: IrohTransportRegistration = serde_json::from_slice(&raw)?;
    assert!(verify_endpoint_proof(
        &reg.endpoint_id,
        installation,
        reg.proof_timestamp,
        &reg.endpoint_proof
    ));
    assert!(reg.relay_urls.is_empty());
    assert!(reg.direct_addrs.is_empty());
    Ok(())
}

#[tokio::test]
async fn host_actor_handles_concurrent_commands_events_and_shutdown_alongside_viewer() -> Result<()>
{
    timeout(LIMIT, async {
        let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse()?, None).await?;
        let installation = "22222222-2222-4222-8222-222222222222";
        let (identity, initial_raw) = HostIdentity::create(installation)?;
        let initial_reg: IrohTransportRegistration = serde_json::from_slice(&initial_raw)?;

        let start_config = serde_json::to_vec(&json!({
            "installationId": installation,
            "nodeId": "33333333-3333-4333-8333-333333333333",
            "channel": "computer-use-host:u:o:host:1",
            "relayUrls": [relay.url()],
            "relayOnly": true,
            "ticketKeys": [],
        }))?;
        let (host, bound_raw) = HostHandle::start(identity, &start_config).await?;
        let bound_reg: IrohTransportRegistration = serde_json::from_slice(&bound_raw)?;
        assert_eq!(bound_reg.endpoint_id, initial_reg.endpoint_id);
        assert!(verify_endpoint_proof(
            &bound_reg.endpoint_id,
            installation,
            bound_reg.proof_timestamp,
            &bound_reg.endpoint_proof
        ));

        // Wait for the presence task's first realtime-token callback.
        let mut realtime_reply_id = None;
        for _ in 0..8 {
            let raw = host.next_event().await.expect("expected host event");
            let event: serde_json::Value = serde_json::from_slice(&raw)?;
            if event["type"] == "realtimeToken" {
                realtime_reply_id = event["replyId"].as_i64();
                break;
            }
        }
        let reply_id = realtime_reply_id.expect("expected realtimeToken event");

        // Concurrent commands must not deadlock while another task awaits next_event().
        let next_waiter = host.next_event();
        tokio::pin!(next_waiter);
        host.network_change();
        let refreshed_raw = host.registration(installation.to_string()).await?;
        let refreshed: IrohTransportRegistration = serde_json::from_slice(&refreshed_raw)?;
        assert_eq!(refreshed.endpoint_id, initial_reg.endpoint_id);

        let configure_raw = host
            .configure_relays(&serde_json::to_vec(&json!({
                "relayUrls": [relay.url()],
                "onlineTimeoutMs": 1000,
            }))?)
            .await?;
        let configured: serde_json::Value = serde_json::from_slice(&configure_raw)?;
        assert_eq!(configured["changed"], json!(false));

        // Coexistence check: an independent viewer connects cleanly while HostHandle runs.
        let (peer_host, peer_offer) = probe().await?;
        let viewer = Viewer::connect(&peer_offer).await?;
        assert!(viewer.path().is_some());
        viewer.close().await;
        peer_host.shutdown().await;

        // Dropping the pending realtimeToken reply via None must not hang shutdown.
        host.reply(reply_id, None);
        host.shutdown().await;

        // After shutdown, any remaining queued events drain and next_event eventually returns None.
        while next_waiter.as_mut().await.is_some() {
            next_waiter.set(host.next_event());
        }
        relay.shutdown().await;
        Ok(())
    })
    .await?
}

#[tokio::test]
async fn ticket_keys_fetcher_refreshes_unknown_kid() -> Result<()> {
    let (tx, mut rx) = mpsc::channel(4);
    let keys = TicketKeys::from_fetcher(Default::default(), tx);
    // Construct a syntactically valid compact JWS with header kid="k-rot" and typ=okou-node-ticket.
    // Verification will trigger the fetcher once for unknown kid "k-rot", then fail signature
    // check cleanly because the dummy key does not match the dummy signature.
    let header = base64_url(br#"{"alg":"EdDSA","typ":"okou-node-ticket","kid":"k-rot"}"#);
    let payload = base64_url(br#"{"iss":"okou-api","aud":"node-1","sub":"u1","scope":["svc:control"],"operations":["fs"],"exp":9999999999,"jti":"j1"}"#);
    let sig = base64_url(&[0u8; 64]);
    let ticket = format!("{header}.{payload}.{sig}");
    let _ = TICKET_TYPE;

    let dummy_pub = base64_url(&[7u8; 32]);
    let verify = keys.verify(&ticket, "node-1");
    let responder = async {
        let reply = rx.recv().await.expect("expected key refresh request");
        reply
            .send(PublicKeySet {
                keys: vec![PublicKeyEntry {
                    kid: "k-rot".to_string(),
                    public_key: dummy_pub,
                }],
            })
            .ok();
    };
    let (result, ()) = tokio::join!(verify, responder);
    assert!(result.is_err());
    // Second call within 60s finds the cached kid (no second fetch request).
    let _ = keys.verify(&ticket, "node-1").await;
    assert!(rx.try_recv().is_err());
    Ok(())
}

fn base64_url(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 0x3f) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3f) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 0x3f) as usize] as char);
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 0x3f) as usize] as char);
        }
    }
    out
}
