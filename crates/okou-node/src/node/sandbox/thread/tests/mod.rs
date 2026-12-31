use super::*;
use crate::node::{
    frame::{ClientInfo, Control, OpenPayload, read_json, write_json},
    iroh::CONTROL_VERSION,
    iroh::{
        client::IrohSession,
        endpoint::{IrohEndpointConfig, build_endpoint},
        server::spawn_server,
    },
    policy::SessionPolicy,
    sandbox::registration_targets,
    session::LinkKind,
    ticket::{TICKET_TYPE, TicketClaims, now_unix},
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

impl Services {
    pub(in crate::node) fn for_test(run: Uuid, thread: Uuid) -> Arc<Self> {
        Self::from_token(run, &token(run, thread)).unwrap()
    }
}

#[tokio::test]
async fn publishing_over_the_guest_socket_needs_no_api_or_renewal() {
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
        services,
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
async fn tcp_grants_follow_live_ports_and_each_stream_stays_with_its_publisher() {
    let run = Uuid::new_v4();
    let thread = Uuid::new_v4();
    let services = Services::for_test(run, thread);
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
    let context_registration = Registration {
        ports: vec![],
        agent_port: None,
        context: true,
    };
    let context_owner = publish(&context_registration).unwrap();

    let claims = |scope: &str| {
        let iat = now_unix();
        let mut payload = json!({"iss":"okou-api","aud":thread,"runId":run,"sub":"org:user",
            "eid":identity.endpoint_id_hex(),
            "scope":[scope],"iat":iat,"exp":iat+60,"jti":Uuid::new_v4()});
        if scope == "svc:network" {
            payload["operations"] = json!(["tcp"]);
        } else {
            payload["epoch"] = services.presence.borrow()["epoch"].clone();
        }
        payload
    };
    let tcp_open = |port: u16| OpenPayload {
        operation: Some("tcp".into()),
        address: Some(format!("127.0.0.1:{port}")),
        ..open("svc:network")
    };
    let requested = Notify::new();
    let presence = v3_presence::Host::Run(&services.attached, &requested);
    let event = async |event| {
        v3_presence::listen_events(&presence, futures_util::stream::iter([event])).await;
    };
    let offline_ticket = signed(&pair, &claims("svc:network"));
    assert!(dial(&offline_ticket).await.is_err());
    event(ably_subscriber::Event::Connected).await;
    for (key, wrong) in [
        ("aud", json!(Uuid::new_v4())),
        ("runId", json!(Uuid::new_v4())),
        ("sub", json!("other:user")),
        ("eid", json!(IrohIdentity::ephemeral().endpoint_id_hex())),
        ("exp", json!(now_unix() + 600)),
        ("scope", json!(["svc:exec"])),
        ("scope", json!(["svc:agent", "svc:network"])),
        ("operations", json!(["exec"])),
        ("operations", json!(["tcp", "tcp"])),
        ("epoch", json!(Uuid::new_v4())),
        ("owner", json!(true)),
    ] {
        let mut bad = claims("svc:network");
        bad[key] = wrong;
        let result = dial(&signed(&pair, &bad)).await;
        assert!(result.err().unwrap().contains("rejected"), "{key}");
    }
    let mut device = claims("svc:network");
    device["runId"] = Value::Null;
    assert!(dial(&signed(&pair, &device)).await.is_err());

    let ticket = signed(&pair, &claims("svc:network"));
    let unused = signed(&pair, &claims("svc:network"));
    let custom = signed(&pair, &claims("svc:agent"));
    let readonly = signed(&pair, &claims("svc:agent:context"));
    let (a, b, c, d) = tokio::join!(dial(&ticket), dial(&ticket), dial(&custom), dial(&readonly));
    let (mut a, b, mut c, mut d) = (a.unwrap(), b.unwrap(), c.unwrap(), d.unwrap());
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

    for request in [b"V".as_slice(), b"TV"] {
        let mut stats = d.open_target(&open("svc:agent:context")).await.unwrap();
        let (mut publisher, _) = context.accept().await.unwrap();
        stats.write_all(request).await.unwrap();
        let mut received = vec![0; request.len()];
        publisher.read_exact(&mut received).await.unwrap();
        assert_eq!(received, request);
    }

    assert_eq!(a.welcome().services, ["svc:network"]);
    assert!(a.open_target(&open("svc:network")).await.is_err());
    for address in [
        format!("localhost:{port}"),
        format!("127.0.0.2:{port}"),
        format!("127.0.0.1:0{port}"),
    ] {
        assert!(
            a.open_target(&OpenPayload {
                address: Some(address),
                ..tcp_open(port)
            })
            .await
            .is_err()
        );
    }
    let mut pipe = a.open_target(&tcp_open(port)).await.unwrap();
    let (mut socket, _) = listener.accept().await.unwrap();
    pipe.write_all(b"a").await.unwrap();
    assert_eq!(socket.read_u8().await.unwrap(), b'a');
    let other = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let other_port = other.local_addr().unwrap().port();
    assert!(a.open_target(&tcp_open(other_port)).await.is_err());
    let _other_owner = publish(&Registration {
        ports: vec![other_port],
        agent_port: None,
        context: false,
    })
    .unwrap();
    assert!(c.open_target(&tcp_open(other_port)).await.is_err());
    assert!(a.reauth(&custom).await.is_err());
    let mut wrong_run = claims("svc:network");
    wrong_run["runId"] = json!(Uuid::new_v4());
    assert!(a.reauth(&signed(&pair, &wrong_run)).await.is_err());
    let mut sibling = a.open_target(&tcp_open(other_port)).await.unwrap();
    let (mut other_socket, _) = other.accept().await.unwrap();
    drop(publisher);
    timeout(Duration::from_secs(3), async {
        assert!(socket.read_u8().await.is_err());
    })
    .await
    .unwrap();
    assert!(a.open_target(&tcp_open(port)).await.is_err());
    sibling.write_all(b"b").await.unwrap();
    assert_eq!(other_socket.read_u8().await.unwrap(), b'b');
    assert!(b.open_target(&tcp_open(other_port)).await.is_ok());
    let _next = publish(&tcp).unwrap();
    event(ably_subscriber::Event::Disconnected { reason: None }).await;
    assert!(dial(&unused).await.is_err());
    assert!(dial(&custom).await.is_err());
    event(ably_subscriber::Event::Connected).await;
    let fresh = dial(&unused).await.unwrap();
    let mut reopened = a.open_target(&tcp_open(port)).await.unwrap();
    let (mut replacement, _) = listener.accept().await.unwrap();
    reopened.write_all(b"r").await.unwrap();
    assert_eq!(replacement.read_u8().await.unwrap(), b'r');
    a.reauth(&ticket).await.unwrap();
    c.reauth(&custom).await.unwrap();
    d.reauth(&readonly).await.unwrap();
    let mut independent = c.open_target(&open("svc:agent")).await.unwrap();
    let (mut peer, _) = listener.accept().await.unwrap();
    independent.write_all(b"c").await.unwrap();
    assert_eq!(peer.read_u8().await.unwrap(), b'c');
    drop(agent);
    timeout(Duration::from_secs(3), c.connection().closed())
        .await
        .unwrap();
    let _replacement_agent = publish(&Registration {
        ports: vec![],
        agent_port: Some(port),
        context: false,
    })
    .unwrap();
    assert!(dial(&custom).await.is_err());
    let _new_agent = dial(&signed(&pair, &claims("svc:agent"))).await.unwrap();
    // An Agent publication also rotates the Context epoch on this endpoint.
    let web = async |ticket: &str| IrohSession::connect(&client, addr.clone(), ticket, "web").await;
    let rejected = async |ticket: &str, code: &str| {
        let error = web(ticket).await.err().unwrap();
        assert!(error.contains(code), "{error}");
    };
    rejected(&readonly, "publication_stale").await;
    let pending = signed(&pair, &claims("svc:agent:context"));
    drop(context_owner);
    let withdrawn = timeout(Duration::from_secs(3), d.connection().closed())
        .await
        .unwrap();
    assert!(
        matches!(withdrawn, iroh::endpoint::ConnectionError::ApplicationClosed(close)
        if close.error_code.into_inner() == 0 && close.reason.as_ref() == b"publication_withdrawn")
    );
    rejected(&pending, "publication_unavailable").await;
    let mut wrong_run = claims("svc:agent:context");
    wrong_run["runId"] = json!(Uuid::new_v4());
    rejected(&signed(&pair, &wrong_run), "ticket_invalid").await;
    let _next_context = publish(&context_registration).unwrap();
    rejected(&pending, "publication_stale").await;
    let resumed = web(&signed(&pair, &claims("svc:agent:context")))
        .await
        .unwrap();
    assert!(fresh.open_target(&tcp_open(port)).await.is_ok());
    services.stop(SandboxStop::HostFailure);
    let failed = timeout(Duration::from_secs(3), resumed.connection().closed())
        .await
        .unwrap();
    assert!(
        matches!(failed, iroh::endpoint::ConnectionError::ApplicationClosed(close)
        if close.error_code.into_inner() == 0 && close.reason.as_ref() == b"link closed")
    );
    ctx.shutdown();
    timeout(Duration::from_secs(3), fresh.connection().closed())
        .await
        .unwrap();
    server.shutdown().await;
    tokio::fs::remove_file(path).await.unwrap();
}

async fn run_open(
    services: Arc<Services>,
    claims: TicketClaims,
    draining: bool,
    target: &str,
) -> Control {
    let mut claims = claims;
    claims.epoch = serde_json::from_value(services.presence.borrow()["epoch"].clone()).unwrap();
    let publisher = services.exact(&claims).unwrap();
    let policy = SessionPolicy::admit(
        LinkKind::Sandbox {
            run_id: services.run_id(),
            subject: services.subject.clone(),
            endpoint_id: "host".into(),
            path: "test".into(),
        },
        [CONTROL_VERSION; 2],
        claims,
        ClientInfo {
            kind: "web".into(),
            version: "test".into(),
        },
    )
    .unwrap();
    let (mut stream, server_io) = tokio::io::duplex(64 * 1024);
    let server_task = tokio::spawn(async move {
        services
            .serve(server_io, policy, publisher, draining, now_unix)
            .await
    });
    let target = target.to_string();
    write_json(
        &mut stream,
        &OpenPayload {
            authorization: None,
            operation: None,
            address: None,
            target,
            reason: None,
            thread_id: None,
            thread_title: None,
        },
    )
    .await
    .unwrap();
    let reply = read_json::<Control>(&mut stream).await.unwrap();
    drop(stream);
    server_task.await.unwrap().unwrap();
    reply
}

fn test_claims(scope: &str, exp: u64) -> TicketClaims {
    TicketClaims {
        chrome_run: None,
        run_id: Some(Uuid::nil()),
        direct_loopback: false,
        epoch: None,
        service: None,
        owner: false,
        sub: "org:user".into(),
        scope: vec![scope.into()],
        exp,
        access_version: None,
        access_exp: None,
        bridge: None,
        endpoint_id: Some("host".into()),
    }
}

#[tokio::test]
async fn serve_reports_distinct_errors_for_draining_expired_and_refused_targets() {
    let pub_ctx = Services::for_test(Uuid::nil(), Uuid::new_v4());
    let registration = Registration {
        ports: vec![],
        agent_port: None,
        context: true,
    };
    let _owner = pub_ctx
        .publish(&registration, &registration_targets(&registration).unwrap())
        .unwrap();

    let reply = run_open(
        pub_ctx.clone(),
        test_claims("svc:agent:context", now_unix() + 60),
        true,
        "svc:agent:context",
    )
    .await;
    assert!(
        matches!(&reply, Control::Error { code, .. } if code == "going_away"),
        "{reply:?}"
    );

    let reply = run_open(
        pub_ctx.clone(),
        test_claims("svc:agent:context", now_unix().saturating_sub(1)),
        false,
        "svc:agent:context",
    )
    .await;
    assert!(
        matches!(&reply, Control::Error { code, .. } if code == "unauthorized"),
        "{reply:?}"
    );

    let reply = run_open(
        pub_ctx.clone(),
        test_claims("svc:agent:context", now_unix() + 60),
        false,
        "svc:agent",
    )
    .await;
    assert!(
        matches!(&reply, Control::Error { code, .. } if code == "policy_denied"),
        "{reply:?}"
    );

    let reply = run_open(
        pub_ctx,
        test_claims("svc:agent:context", now_unix() + 60),
        false,
        "svc:agent:context",
    )
    .await;
    assert!(
        matches!(&reply, Control::Error { code, .. } if code == "refused"),
        "{reply:?}"
    );
}
