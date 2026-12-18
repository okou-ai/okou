//! Use a real QUIC link and TCP socket. Only the authenticated API response is simulated.
use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::OpenPayload,
    iroh::{
        client::IrohSession,
        endpoint::{
            IrohEndpointConfig, build_endpoint, build_endpoint_addr, endpoint_direct_addrs,
        },
        identity::IrohIdentity,
        server::spawn_server,
    },
    ticket::{TICKET_TYPE, TicketKeys, now_unix},
};
use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::timeout;

fn ticket(key: &Ed25519KeyPair, eid: &str, member: &str) -> String {
    let header = json!({"alg":"EdDSA","typ":TICKET_TYPE,"kid":"key"});
    let payload = json!({
        "iss":"okou-api","aud":"node","sub":format!("org:{member}"),
        "scope":["svc:network"],"operations":["tcp"],"eid":eid,
        "exp":now_unix()+300,"jti":uuid::Uuid::new_v4(),
        "access_version":{"generation":1,"memberId":member,"control":0,"network":0}
    });
    let input = format!(
        "{}.{}",
        URL_SAFE_NO_PAD.encode(header.to_string()),
        URL_SAFE_NO_PAD.encode(payload.to_string())
    );
    format!(
        "{input}.{}",
        URL_SAFE_NO_PAD.encode(key.sign(input.as_bytes()).as_ref())
    )
}

async fn respond(requests: &mut mpsc::Receiver<Request>, owner: u64, alice: u64, shared: bool) {
    let request = timeout(Duration::from_secs(5), requests.recv())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(request.route, "v3-access");
    let members = if shared {
        json!([
            {"memberId":"alice","control":owner,"network":alice},
            {"memberId":"bob","control":0,"network":0}
        ])
    } else {
        json!([])
    };
    request
        .reply
        .send(json!({"generation":1,"control":0,"network":owner,"members":members}))
        .unwrap();
}

#[tokio::test]
async fn missed_notification_closes_only_revoked_tcp_and_rejects_old_ticket() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let key = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
    let id = IrohIdentity::ephemeral();
    let temp = tempfile::tempdir().unwrap();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        node_id: Some("node".into()),
        keys: TicketKeys::from_static([("key".into(), key.public_key().as_ref().to_vec())].into()),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
    });
    ctx.update_state(|s| s.endpoint_id = Some(id.endpoint_id_hex()));
    let (client, mut requests) = Client::new();
    ctx.set_v3(client.clone());
    let (sync, ()) = tokio::join!(client.synchronize(), respond(&mut requests, 0, 0, true));
    sync.unwrap();
    let config = IrohEndpointConfig {
        bind_addr: Some("127.0.0.1:0".parse().unwrap()),
        ..Default::default()
    };
    let dialer = build_endpoint(&IrohIdentity::ephemeral(), &config)
        .await
        .unwrap();
    let ep = build_endpoint(
        &id,
        &IrohEndpointConfig {
            accept_inbound: true,
            ..config
        },
    )
    .await
    .unwrap();
    let addr = build_endpoint_addr(ep.id(), &[], &endpoint_direct_addrs(&ep)).unwrap();
    let server = spawn_server(ep.clone(), ctx, CancellationToken::new());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let open = OpenPayload {
        target: "svc:network".into(),
        operation: Some("tcp".into()),
        address: Some(listener.local_addr().unwrap().to_string()),
        pair_id: None,
        reason: None,
        thread_id: None,
        thread_title: None,
    };
    let connect = async |member: &str| {
        let session = IrohSession::connect(
            &dialer,
            addr.clone(),
            &ticket(&key, &id.endpoint_id_hex(), member),
            "cli",
        )
        .await
        .unwrap();
        let mut link = session.open_target(&open).await.unwrap();
        let (mut tcp, _) = listener.accept().await.unwrap();
        link.write_all(b"x").await.unwrap();
        assert_eq!(tcp.read_u8().await.unwrap(), b'x');
        (session, link, tcp)
    };
    let (alice, mut first_link, mut first) = connect("alice").await;
    let (bob, mut second_link, mut second) = connect("bob").await;
    // Neither the owner's Network nor Alice's Control affects her forwarding.
    let (synced, ()) = tokio::join!(client.synchronize(), respond(&mut requests, 1, 0, true));
    synced.unwrap();
    first_link.write_all(b"z").await.unwrap();
    assert_eq!(first.read_u8().await.unwrap(), b'z');
    let (checked, ()) = tokio::join!(client.recheck(), respond(&mut requests, 1, 1, true));
    checked.unwrap();
    timeout(Duration::from_secs(5), alice.connection().closed())
        .await
        .unwrap();
    assert_eq!(
        timeout(Duration::from_secs(5), first.read(&mut [0]))
            .await
            .unwrap()
            .unwrap(),
        0
    );
    second_link.write_all(b"y").await.unwrap();
    assert_eq!(second.read_u8().await.unwrap(), b'y');
    let stale = ticket(&key, &id.endpoint_id_hex(), "alice");
    let (result, ()) = tokio::join!(
        IrohSession::connect(&dialer, addr.clone(), &stale, "cli"),
        respond(&mut requests, 1, 1, true)
    );
    assert!(result.is_err_and(|message| message.contains("unauthorized")));
    // Removing the audience must also close an otherwise valid session.
    let (synced, ()) = tokio::join!(client.synchronize(), respond(&mut requests, 1, 1, false));
    synced.unwrap();
    timeout(Duration::from_secs(5), bob.connection().closed())
        .await
        .unwrap();
    server.shutdown().await;
    ep.close().await;
    dialer.close().await;
}
