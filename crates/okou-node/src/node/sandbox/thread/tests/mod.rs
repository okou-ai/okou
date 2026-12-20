use super::*;
use crate::node::{
    frame::OpenPayload,
    iroh::{
        client::IrohSession,
        endpoint::{IrohEndpointConfig, build_endpoint},
        server::spawn_server,
    },
    sandbox::registration_targets,
    ticket::TICKET_TYPE,
};
use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, UnixListener},
    time::timeout,
};

fn signed(pair: &Ed25519KeyPair, claims: &Value) -> String {
    let header = json!({"alg":"EdDSA","typ":TICKET_TYPE,"kid":"test"});
    let input = format!(
        "{}.{}",
        URL_SAFE_NO_PAD.encode(header.to_string()),
        URL_SAFE_NO_PAD.encode(claims.to_string())
    );
    format!(
        "{input}.{}",
        URL_SAFE_NO_PAD.encode(pair.sign(input.as_bytes()))
    )
}

fn open(target: &str) -> OpenPayload {
    serde_json::from_value(json!({"target":target})).unwrap()
}

fn token(run: Uuid, thread: Uuid) -> String {
    let payload = URL_SAFE_NO_PAD.encode(
        json!({"orgId":"org","userId":"user","chatThreadId":thread,"runId":run,
        "nodeAssignment":{"runnerId":Uuid::new_v4(),"heartbeatGeneration":42}})
        .to_string(),
    );
    format!("vm0_sandbox_test.{payload}.proxy")
}

#[tokio::test]
async fn publishing_over_the_guest_socket_needs_no_api_or_renewal() {
    use crate::node::frame::{read_json, write_json};
    use tokio::net::UnixStream;
    let run_id = Uuid::new_v4();
    let thread = Uuid::new_v4();
    let token = token(run_id, thread);
    let services = Services::from_token(run_id, &token).unwrap();
    let api = httpmock::MockServer::start_async().await;
    let requests = api
        .mock_async(|when, then| {
            when.any_request();
            then.status(500);
        })
        .await;
    let node = Node {
        shutdown: CancellationToken::new(),
        client: reqwest::Client::new(),
        base: api.base_url(),
        token,
        run_id,
        iroh_relay_urls: vec![],
        services: Some(services),
    };
    let slots = Arc::new(tokio::sync::Semaphore::new(32));
    let request = json!({"ports":[3000,8080],"context":false});
    let (mut cli, socket) = UnixStream::pair().unwrap();
    let serving = node.handle(socket, slots.clone());
    tokio::pin!(serving);
    write_json(&mut cli, &request).await.unwrap();
    let receipt: Value = tokio::select! {
        result = &mut serving => panic!("Publisher stopped before admission: {result:?}"),
        receipt = read_json(&mut cli) => receipt.unwrap(),
    };
    assert_eq!(receipt["threadId"], json!(thread));
    assert_eq!(
        receipt["targets"],
        json!(["tcp://127.0.0.1:3000", "tcp://127.0.0.1:8080"])
    );

    // Leave the admitted publisher unpolled while advancing past three renewals.
    tokio::time::pause();
    tokio::time::advance(Duration::from_secs(125)).await;
    tokio::time::resume();
    let (mut peer, socket) = UnixStream::pair().unwrap();
    write_json(&mut peer, &request).await.unwrap();
    peer.shutdown().await.unwrap();
    tokio::select! {
        biased;
        result = &mut serving => panic!("Publisher stopped while held: {result:?}"),
        result = node.handle(socket, slots.clone()) => assert!(result.is_err()),
    }
    assert_eq!(peer.read(&mut [0; 1]).await.unwrap(), 0);
    drop(cli);
    serving.await.unwrap();

    // Withdrawal frees both targets for the next owner on the same Run socket.
    let (mut next, socket) = UnixStream::pair().unwrap();
    let publish = async {
        write_json(&mut next, &request).await.unwrap();
        assert_eq!(read_json::<Value>(&mut next).await.unwrap(), receipt);
        drop(next);
    };
    let (result, ()) = tokio::join!(node.handle(socket, slots), publish);
    result.unwrap();
    requests.assert_calls_async(0).await;
    requests.delete_async().await;
}

#[tokio::test]
async fn shared_quic_endpoint_pins_each_connection_to_the_exact_local_owner() {
    let run = Uuid::new_v4();
    let thread = Uuid::new_v4();
    let services = Services::from_token(run, &token(run, thread)).unwrap();
    let pair = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Sandbox,
        desktop_version: None,
        keys: TicketKeys::from_static(HashMap::from([(
            "test".into(),
            pair.public_key().as_ref().to_vec(),
        )])),
        directories: Arc::new(DirectoryBrowser::new("/".into())),
        node_id: Some(thread.to_string()),
    });
    assert!(ctx.thread_services.set(services.clone()).is_ok());
    let identity = IrohIdentity::ephemeral();
    let endpoint = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            bind_addr: Some("127.0.0.1:0".parse().unwrap()),
            accept_inbound: true,
            ..Default::default()
        },
    )
    .await
    .unwrap();
    ctx.update_state(|s| s.endpoint_id = Some(identity.endpoint_id_hex()));
    let server = spawn_server(endpoint.clone(), ctx.clone(), CancellationToken::new());
    let client = build_endpoint(&IrohIdentity::ephemeral(), &IrohEndpointConfig::default())
        .await
        .unwrap();
    let addr = iroh::EndpointAddr::new(endpoint.id()).with_ip_addr(endpoint.bound_sockets()[0]);
    let dial =
        async |ticket: &str| IrohSession::connect(&client, addr.clone(), ticket, "cli").await;

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let target = format!("tcp://127.0.0.1:{port}");
    let tcp = Registration {
        ports: vec![port],
        agent_port: None,
        context: false,
    };
    let publish =
        |request: &Registration| services.publish(request, &registration_targets(request).unwrap());
    let publisher = publish(&tcp).unwrap();
    assert!(publish(&tcp).is_err());
    let agent = publish(&Registration {
        ports: vec![],
        agent_port: Some(port),
        context: false,
    })
    .unwrap();
    let path = format!("/tmp/okou-context-{run}.sock");
    let context = UnixListener::bind(&path).unwrap();
    let _context = publish(&Registration {
        ports: vec![],
        agent_port: None,
        context: true,
    })
    .unwrap();

    let claims = |scope: &str| {
        let iat = now_unix();
        json!({"iss":"okou-api","aud":thread,"runId":run,"sub":"org:user",
            "epoch":services.epoch.borrow()["epoch"],"eid":identity.endpoint_id_hex(),
            "scope":[scope],"iat":iat,"exp":iat+60,"jti":Uuid::new_v4()})
    };
    for (key, wrong) in [
        ("aud", json!(Uuid::new_v4())),
        ("runId", json!(Uuid::new_v4())),
        ("sub", json!("other:user")),
        ("eid", json!(IrohIdentity::ephemeral().endpoint_id_hex())),
        ("epoch", Value::Null),
        ("scope", json!(["tcp://127.0.0.1:0"])),
        ("scope", json!(["svc:agent", &target])),
        ("scope", json!(["tcp://127.0.0.1:65535"])),
        ("operations", json!(["tcp"])),
    ] {
        let mut bad = claims(&target);
        bad[key] = wrong;
        let result = dial(&signed(&pair, &bad)).await;
        assert!(result.err().unwrap().contains("rejected"), "{key}");
    }
    let mut device = claims("svc:network");
    device["operations"] = json!(["tcp"]);
    device["runId"] = Value::Null;
    device["epoch"] = Value::Null;
    assert!(dial(&signed(&pair, &device)).await.is_err());

    let ticket = signed(&pair, &claims(&target));
    let unused = signed(&pair, &claims(&target));
    let custom = signed(&pair, &claims("svc:agent"));
    let readonly = signed(&pair, &claims("svc:agent:context"));
    let (a, b, c, d) = tokio::join!(dial(&ticket), dial(&ticket), dial(&custom), dial(&readonly));
    let (a, b, mut c, mut d) = (a.unwrap(), b.unwrap(), c.unwrap(), d.unwrap());
    assert_eq!(a.welcome().node_id, thread.to_string());
    assert!(d.open_target(&open("svc:agent")).await.is_err());
    assert!(c.open_target(&open("svc:agent:context")).await.is_err());
    assert!(a.open_target(&open("svc:agent")).await.is_err());
    assert!(d.reauth(&custom).await.is_err());
    let mut stream = d.open_target(&open("svc:agent:context")).await.unwrap();
    let (mut viewer, _) = context.accept().await.unwrap();
    stream.write_all(&[0x54, 0x41]).await.unwrap();
    assert_eq!(viewer.read_u8().await.unwrap(), 0x54);
    viewer.write_all(b"context").await.unwrap();
    let mut frame = [0; 7];
    stream.read_exact(&mut frame).await.unwrap();
    assert_eq!(&frame, b"context");

    let mut pipe = a.open_target(&open(&target)).await.unwrap();
    let (mut socket, _) = listener.accept().await.unwrap();
    pipe.write_all(b"a").await.unwrap();
    assert_eq!(socket.read_u8().await.unwrap(), b'a');
    drop(publisher);
    timeout(Duration::from_secs(3), async {
        tokio::join!(a.connection().closed(), b.connection().closed());
        assert!(socket.read_u8().await.is_err());
    })
    .await
    .unwrap();
    assert!(dial(&unused).await.is_err());
    let _next = publish(&tcp).unwrap();
    assert!(dial(&unused).await.is_err());
    let fresh = dial(&signed(&pair, &claims(&target))).await.unwrap();
    assert!(c.reauth(&custom).await.is_err());
    c.reauth(&signed(&pair, &claims("svc:agent")))
        .await
        .unwrap();
    let mut independent = c.open_target(&open("svc:agent")).await.unwrap();
    let (mut peer, _) = listener.accept().await.unwrap();
    independent.write_all(b"c").await.unwrap();
    assert_eq!(peer.read_u8().await.unwrap(), b'c');
    drop(agent);
    timeout(Duration::from_secs(3), c.connection().closed())
        .await
        .unwrap();
    assert!(fresh.open_target(&open(&target)).await.is_ok());
    ctx.shutdown();
    timeout(Duration::from_secs(3), fresh.connection().closed())
        .await
        .unwrap();
    server.shutdown().await;
    tokio::fs::remove_file(path).await.unwrap();
}
