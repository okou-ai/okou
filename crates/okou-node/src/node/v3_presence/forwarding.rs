//! Use a real QUIC link and TCP socket. Only the authenticated API response is simulated.
use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::{
    context::{NodeContext, NodeContextOptions, NodeKind},
    frame::{OpenPayload, read_json, write_json},
    iroh::{
        client::IrohSession,
        endpoint::{
            IrohEndpointConfig, build_endpoint, build_endpoint_addr, endpoint_direct_addrs,
        },
        identity::IrohIdentity,
        server::{IrohServerHandle, spawn_server},
    },
    ticket::{TICKET_TYPE, TicketKeys, now_unix},
};
use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

mod embedded;

fn ticket(key: &Ed25519KeyPair, eid: &str, member: &str) -> String {
    let payload = json!({
        "iss":"okou-api","aud":"node","sub":format!("org:{member}"),
        "scope":["svc:network"],"operations":["tcp"],"eid":eid,
        "exp":now_unix()+300,"jti":uuid::Uuid::new_v4(),
        "access_version":{"memberId":member,"control":0,"network":0}
    });
    sign(key, TICKET_TYPE, payload)
}

fn sign(key: &Ed25519KeyPair, typ: &str, payload: Value) -> String {
    let header = json!({"alg":"EdDSA","typ":typ,"kid":"key"});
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

async fn respond(
    id: &IrohIdentity,
    requests: &mut mpsc::Receiver<Request>,
    owner: u64,
    alice: u64,
    shared: bool,
) {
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
        .send(json!({"endpointId":id.endpoint_id_hex(),"control":0,"network":owner,"members":members}))
        .unwrap();
}

async fn endpoints(
    key: &Ed25519KeyPair,
    id: &IrohIdentity,
    temp: &tempfile::TempDir,
    client: &Arc<Client>,
) -> (IrohServerHandle, iroh::Endpoint, iroh::EndpointAddr) {
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        node_id: Some("node".into()),
        keys: TicketKeys::from_static([("key".into(), key.public_key().as_ref().to_vec())].into()),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
    });
    ctx.update_state(|s| s.endpoint_id = Some(id.endpoint_id_hex()));
    ctx.set_v3(client.clone());
    ctx.native_screen.send_replace(true);
    let config = IrohEndpointConfig {
        bind_addr: Some("127.0.0.1:0".parse().unwrap()),
        ..Default::default()
    };
    let dialer = build_endpoint(&IrohIdentity::ephemeral(), &config)
        .await
        .unwrap();
    let ep = build_endpoint(
        id,
        &IrohEndpointConfig {
            accept_inbound: true,
            ..config
        },
    )
    .await
    .unwrap();
    let addr = build_endpoint_addr(ep.id(), &[], &endpoint_direct_addrs(&ep).await).unwrap();
    let server = spawn_server(ep.clone(), ctx, CancellationToken::new());
    (server, dialer, addr)
}

#[tokio::test]
async fn grants_authorize_one_interactive_stream_on_the_issuing_session() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let key = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
    let id = IrohIdentity::ephemeral();
    let temp = tempfile::tempdir().unwrap();
    let (client, mut requests) = Client::new();
    client.attached.store(true, Ordering::Release);
    let (server, dialer, addr) = endpoints(&key, &id, &temp, &client).await;
    let version = json!({"memberId":"alice","control":0,"network":0});
    let ticket = sign(
        &key,
        TICKET_TYPE,
        json!({
            "iss":"okou-api","aud":"node","sub":"org:alice:owner","owner":true,
            "scope":["svc:control"],"operations":["fs","terminal","desktop"],"eid":id.endpoint_id_hex(),
            "exp":now_unix()+300,"jti":uuid::Uuid::new_v4(),"access_version":version
        }),
    );
    let connect = || IrohSession::connect(&dialer, addr.clone(), &ticket, "web");
    let (a, ()) = tokio::join!(connect(), respond(&id, &mut requests, 0, 0, true));
    let (b, ()) = tokio::join!(connect(), respond(&id, &mut requests, 0, 0, true));
    let (mut a, b) = (a.unwrap(), b.unwrap());
    let session_id = a.welcome().session_id.clone();
    let grant = |operation: &str, exp: u64, jti: uuid::Uuid| {
        sign(
            &key,
            "okou-node-stream",
            json!({
                "iss":"okou-api","aud":"node","sub":"org:alice:owner","eid":id.endpoint_id_hex(),
                "access_version":version,"sessionId":session_id,"operation":operation,"exp":exp,"jti":jti
            }),
        )
    };
    let open = |operation: &str, auth: Value| {
        serde_json::from_value::<OpenPayload>(json!({
            "target":"svc:control","operation":operation,"authorization":auth
        }))
        .unwrap()
    };
    let terminal = grant("terminal", now_unix() + 45, uuid::Uuid::new_v4());
    let start = open("terminal", json!({"ticket":terminal}));
    assert!(a.reauth(&terminal).await.is_err());
    for invalid in [
        open("terminal", json!({"ticket":ticket})),
        open("desktop", json!({"ticket":terminal})),
        open(
            "terminal",
            json!({"ticket":grant("terminal",now_unix(),uuid::Uuid::new_v4())}),
        ),
        open("terminal", Value::Null),
    ] {
        assert!(
            a.open_target(&invalid)
                .await
                .is_err_and(|err| err.contains("unauthorized"))
        );
    }
    assert!(
        b.open_target(&start)
            .await
            .is_err_and(|err| err.contains("unauthorized"))
    );
    let (first, second) = tokio::join!(a.open_target(&start), a.open_target(&start));
    let mut shell = match (first, second) {
        (Ok(stream), Err(err)) | (Err(err), Ok(stream)) if err.contains("unauthorized") => stream,
        _ => panic!("one grant must admit exactly one stream"),
    };
    write_json(&mut shell, &json!({"type":"list"}))
        .await
        .unwrap();
    let reply: Value = read_json(&mut shell).await.unwrap();
    assert_eq!(reply["type"], "list");

    // Read only the protocol header. The native helper starts after codec selection.
    let desktop = uuid::Uuid::new_v4();
    let screen = open(
        "desktop",
        json!({"ticket":grant("desktop",now_unix()+45,desktop)}),
    );
    let mut display = a.open_target(&screen).await.unwrap();
    let mut magic = [0; 4];
    display.read_exact(&mut magic).await.unwrap();
    assert_eq!(&magic, b"OKS2");
    let clip = open("desktop", json!({"desktop":desktop}));
    assert!(b.open_target(&clip).await.is_err());
    assert!(
        a.open_target(&open("desktop", json!({"desktop":uuid::Uuid::new_v4()})))
            .await
            .is_err()
    );
    assert!(a.open_target(&open("desktop", Value::Null)).await.is_err());
    // A new window on the same session may cancel before codec negotiation.
    // Neither its pending stream nor cancellation may displace the first clipboard.
    let another = uuid::Uuid::new_v4();
    let second = open(
        "desktop",
        json!({"ticket":grant("desktop",now_unix()+45,another)}),
    );
    let mut pending = a.open_target(&second).await.unwrap();
    pending.read_exact(&mut magic).await.unwrap();
    assert_eq!(&magic, b"OKS2");
    let other_clip = open("desktop", json!({"desktop":another}));
    let mut queued = a.open_target(&other_clip).await.unwrap();
    pending.shutdown().await.unwrap();
    let closed = timeout(Duration::from_secs(5), queued.read_u8())
        .await
        .unwrap();
    assert!(closed.is_err());
    assert!(a.open_target(&other_clip).await.is_err());
    let _clipboard = a.open_target(&clip).await.unwrap();
    tokio::join!(
        client.check_access(),
        respond(&id, &mut requests, 0, 0, false)
    );
    timeout(Duration::from_secs(5), a.connection().closed())
        .await
        .unwrap();
    let ep = server.endpoint();
    server.shutdown().await;
    ep.close().await;
    dialer.close().await;
}

#[tokio::test]
async fn missed_notification_closes_only_revoked_tcp_and_rejects_old_ticket() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let key = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
    let id = IrohIdentity::ephemeral();
    let temp = tempfile::tempdir().unwrap();
    let (client, mut requests) = Client::new();
    let (events, mut rx) = mpsc::channel(4);
    let presence = client.clone();
    let task = tokio::spawn(async move {
        presence
            .listen_events(stream::poll_fn(move |cx| rx.poll_recv(cx)))
            .await
    });
    events.send(Event::Connected).await.unwrap();
    assert_eq!(requests.recv().await.unwrap().route, "v3Ready");
    assert_eq!(requests.recv().await.unwrap().route, "accessChanged");
    let (server, dialer, addr) = endpoints(&key, &id, &temp, &client).await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let open = OpenPayload {
        target: "svc:network".into(),
        operation: Some("tcp".into()),
        address: Some(listener.local_addr().unwrap().to_string()),
        authorization: None,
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
    let ((alice, mut first_link, mut first), ()) =
        tokio::join!(connect("alice"), respond(&id, &mut requests, 0, 0, true));
    let ((bob, mut second_link, mut second), ()) =
        tokio::join!(connect("bob"), respond(&id, &mut requests, 0, 0, true));
    events
        .send(Event::Disconnected { reason: None })
        .await
        .unwrap();
    assert_eq!(requests.recv().await.unwrap().route, "v3Offline");
    first_link.write_all(b"d").await.unwrap();
    assert_eq!(first.read_u8().await.unwrap(), b'd');
    let waiting = ticket(&key, &id.endpoint_id_hex(), "bob");
    let result = IrohSession::connect(&dialer, addr.clone(), &waiting, "cli").await;
    assert!(result.is_err_and(|message| message.contains("unauthorized")));
    events.send(Event::Connected).await.unwrap();
    assert_eq!(requests.recv().await.unwrap().route, "v3Ready");
    assert_eq!(requests.recv().await.unwrap().route, "accessChanged");
    respond(&id, &mut requests, 0, 0, true).await;
    // Neither the owner's Network nor Alice's Control affects her forwarding.
    events
        .send(Event::Message(ably_subscriber::Message {
            name: Some("accessChanged".into()),
            data: Value::Null,
            id: None,
            client_id: None,
            timestamp: None,
        }))
        .await
        .unwrap();
    assert_eq!(requests.recv().await.unwrap().route, "accessChanged");
    respond(&id, &mut requests, 1, 0, true).await;
    first_link.write_all(b"z").await.unwrap();
    assert_eq!(first.read_u8().await.unwrap(), b'z');
    tokio::join!(
        client.check_access(),
        respond(&id, &mut requests, 1, 1, true)
    );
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
        respond(&id, &mut requests, 1, 1, true)
    );
    assert!(result.is_err_and(|message| message.contains("unauthorized")));
    // The cached snapshot still permits Bob. Admission must discover the
    // missed removal, reject his new connection and close his existing one.
    let removed = ticket(&key, &id.endpoint_id_hex(), "bob");
    let (result, ()) = tokio::join!(
        IrohSession::connect(&dialer, addr.clone(), &removed, "cli"),
        respond(&id, &mut requests, 1, 1, false)
    );
    assert!(result.is_err_and(|message| message.contains("unauthorized")));
    timeout(Duration::from_secs(5), bob.connection().closed())
        .await
        .unwrap();
    drop(events);
    task.await.unwrap();
    let ep = server.endpoint();
    server.shutdown().await;
    ep.close().await;
    dialer.close().await;
}
