//! Real V3 sessions with a controlled presence feed and authenticated API replies.
use super::*;
use crate::node::{
    embedded::{Event as HostEvent, Files, Handlers, Host, Tcp},
    iroh::stream::IrohBiStream,
};
use futures_util::{FutureExt, future::BoxFuture};
use iroh::endpoint::{QuicTransportConfig, VarInt, presets};
use std::{io, net::SocketAddr};
use tokio::net::{TcpListener, TcpStream};

const WAIT: Duration = Duration::from_secs(5);

fn version(control: u64) -> Value {
    json!({ "control":control, "network":0})
}

struct Phone {
    host: Host,
    events: mpsc::Sender<Event>,
    dialer: iroh::Endpoint,
    addr: iroh::EndpointAddr,
    key: Ed25519KeyPair,
}

impl Phone {
    async fn start(handlers: Handlers) -> Self {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
        let key = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
        let id = IrohIdentity::ephemeral();
        let (client, requests) = Client::new();
        let (events, mut rx) = mpsc::channel(4);
        let presence = client.clone();
        let task = tokio::spawn(async move {
            tokio::select! {
                _ = presence.requests.closed() => {}
                _ = presence.listen_events(stream::poll_fn(move |cx| rx.poll_recv(cx))) => {}
            }
        });
        let loopback = "127.0.0.1:0".parse().unwrap();
        let mut host = Host::bind(
            id,
            "node".into(),
            TicketKeys::from_static([("key".into(), key.public_key().as_ref().to_vec())].into()),
            IrohEndpointConfig {
                bind_addr: Some(loopback),
                ..Default::default()
            },
            handlers,
            (client, requests, AbortOnDropHandle::new(task)),
        )
        .await
        .unwrap();
        let registration = host.registration("install").await;
        let addr = build_endpoint_addr(
            registration.endpoint_id.parse().unwrap(),
            &[],
            &registration.direct_addrs,
        )
        .unwrap();
        // The file handler can fill the peer's entire stream window in one write.
        let dialer = iroh::Endpoint::builder(presets::Minimal)
            .clear_ip_transports()
            .bind_addr(loopback)
            .unwrap()
            .transport_config(
                QuicTransportConfig::builder()
                    .stream_receive_window(VarInt::from_u32(1024))
                    .build(),
            )
            .bind()
            .await
            .unwrap();
        events.send(Event::Connected).await.unwrap();
        assert!(matches!(event(&mut host).await, HostEvent::Ready));
        Self {
            host,
            events,
            dialer,
            addr,
            key,
        }
    }

    fn ticket(&self, fields: Value) -> String {
        let mut claims = json!({
            "iss":"okou-api", "aud":"node", "sub":"org:user", "eid":self.addr.id.to_string(),
            "scope":["svc:control"], "operations":["fs"], "access_version":version(0),
            "exp":now_unix()+300, "jti":uuid::Uuid::new_v4()
        });
        for (name, value) in fields.as_object().unwrap() {
            claims[name] = value.clone();
        }
        sign(&self.key, TICKET_TYPE, claims)
    }

    async fn connect(&mut self, ticket: &str, control: u64) -> Result<IrohSession, String> {
        let dial = IrohSession::connect(&self.dialer, self.addr.clone(), ticket, "cli");
        let (result, ()) = tokio::join!(dial, respond_access(&self.addr, &mut self.host, control));
        result
    }
}

async fn event(host: &mut Host) -> HostEvent {
    timeout(WAIT, async {
        loop {
            match host.next_event().await.unwrap() {
                HostEvent::AddressChanged
                | HostEvent::AccessChanged
                | HostEvent::ActiveSessions(_) => continue,
                event => return event,
            }
        }
    })
    .await
    .unwrap()
}

async fn respond_access(endpoint: &iroh::EndpointAddr, host: &mut Host, control: u64) {
    let HostEvent::Access(reply) = event(host).await else {
        panic!("expected access request")
    };
    let mut snapshot = version(control);
    snapshot["endpointId"] = json!(endpoint.id.to_string());
    reply.send(snapshot).unwrap();
}

fn open(operation: &str, address: Option<String>) -> OpenPayload {
    serde_json::from_value(json!({
        "target":if operation == "tcp" { "svc:network" } else { "svc:control" },
        "operation":operation, "address":address
    }))
    .unwrap()
}

struct PendingLookup(mpsc::UnboundedSender<oneshot::Sender<u8>>);

impl Files for PendingLookup {
    fn serve(&self, mut stream: IrohBiStream, _: Option<u64>) -> BoxFuture<'_, io::Result<()>> {
        Box::pin(async move {
            // The client finished sending. Wait for the provider without polling the socket.
            assert_eq!(stream.read(&mut [0]).await?, 0);
            let (reply, lookup) = oneshot::channel();
            self.0.send(reply).unwrap();
            stream.write_u8(lookup.await.unwrap()).await
        })
    }
}

#[tokio::test]
async fn stopping_one_file_response_cancels_only_its_pending_lookup() {
    let (tx, mut rx) = mpsc::unbounded_channel();
    let mut phone = Phone::start(Handlers {
        files: Some(Box::new(PendingLookup(tx))),
        tcp: None,
    })
    .await;
    let ticket = phone.ticket(json!({}));
    let session = phone.connect(&ticket, 0).await.unwrap();
    let request = async || {
        let mut stream = session.open_target(&open("fs", None)).await.unwrap();
        stream.shutdown().await.unwrap();
        stream
    };
    let mut first = request().await;
    let mut cancelled = timeout(WAIT, rx.recv()).await.unwrap().unwrap();
    let mut second = request().await;
    let sibling = timeout(WAIT, rx.recv()).await.unwrap().unwrap();

    first.reader_mut().stop(VarInt::from_u32(1)).unwrap();
    timeout(WAIT, cancelled.closed()).await.unwrap();
    sibling.send(42).unwrap();
    assert_eq!(timeout(WAIT, second.read_u8()).await.unwrap().unwrap(), 42);
    phone.host.shutdown().await;
}

struct BlockedFiles(mpsc::UnboundedSender<CancellationToken>);

impl Files for BlockedFiles {
    fn serve(
        &self,
        mut stream: IrohBiStream,
        access_deadline: Option<u64>,
    ) -> BoxFuture<'_, io::Result<()>> {
        // The ticket expires in five minutes. Its underlying grant has no deadline.
        assert_eq!(access_deadline, None);
        Box::pin(async move {
            let byte = stream.read_u8().await?;
            stream.write_u8(byte).await?;
            let write = stream.write_all(&[0; 4096]);
            tokio::pin!(write);
            assert!(futures_util::poll!(&mut write).is_pending());
            let released = CancellationToken::new();
            let _guard = released.clone().drop_guard();
            self.0.send(released).unwrap();
            write.await
        })
    }
}

struct FileRequest {
    _stream: IrohBiStream,
    released: CancellationToken,
    handlers: mpsc::UnboundedReceiver<CancellationToken>,
}

async fn blocked_file() -> (Phone, IrohSession, FileRequest) {
    let (tx, mut rx) = mpsc::unbounded_channel();
    let mut phone = Phone::start(Handlers {
        files: Some(Box::new(BlockedFiles(tx))),
        tcp: None,
    })
    .await;
    let ticket = phone.ticket(json!({}));
    let session = phone.connect(&ticket, 0).await.unwrap();
    assert_eq!(session.welcome().services, ["svc:control"]);
    let mut stream = session.open_target(&open("fs", None)).await.unwrap();
    stream.write_u8(42).await.unwrap();
    assert_eq!(timeout(WAIT, stream.read_u8()).await.unwrap().unwrap(), 42);
    let released = timeout(WAIT, rx.recv()).await.unwrap().unwrap();
    assert!(!released.is_cancelled());
    (
        phone,
        session,
        FileRequest {
            _stream: stream,
            released,
            handlers: rx,
        },
    )
}

#[tokio::test]
async fn renew_without_expansion_and_revoke_a_blocked_handler() {
    let (mut phone, mut session, file) = blocked_file().await;
    phone
        .events
        .send(Event::Disconnected { reason: None })
        .await
        .unwrap();
    assert!(matches!(event(&mut phone.host).await, HostEvent::Offline));
    phone.events.send(Event::Connected).await.unwrap();
    assert!(matches!(event(&mut phone.host).await, HostEvent::Ready));
    respond_access(&phone.addr, &mut phone.host, 0).await;
    assert!(!file.released.is_cancelled());
    let exp = now_unix() + 600;
    assert_eq!(
        session
            .reauth(&phone.ticket(json!({"exp":exp})))
            .await
            .unwrap(),
        exp
    );
    for changes in [
        json!({"operations":["fs","exec"]}),
        json!({"bridge":{"nonce":uuid::Uuid::new_v4(),"relayUrls":[],"directAddrs":[]}}),
        json!({"access_version":version(1)}),
        json!({"access_version":null}),
    ] {
        assert!(
            session
                .reauth(&phone.ticket(changes))
                .await
                .is_err_and(|err| err.contains("ticket_invalid"))
        );
    }
    assert!(
        session
            .open_target(&open("exec", None))
            .await
            .is_err_and(|err| err.contains("policy_denied"))
    );
    assert!(!file.released.is_cancelled());
    phone
        .events
        .send(Event::Message(ably_subscriber::Message {
            name: Some("accessChanged".into()),
            data: Value::Null,
            id: None,
            client_id: None,
            timestamp: None,
        }))
        .await
        .unwrap();
    respond_access(&phone.addr, &mut phone.host, 1).await;
    timeout(WAIT, file.released.cancelled()).await.unwrap();
    timeout(WAIT, session.connection().closed()).await.unwrap();
    let stale = phone.ticket(json!({}));
    assert!(
        phone
            .connect(&stale, 1)
            .await
            .is_err_and(|err| err.contains("unauthorized"))
    );
    phone.host.shutdown().await;
}

#[tokio::test]
async fn shutdown_joins_blocked_handlers_and_cancels_pending_admission_before_restart() {
    let (mut phone, session, file) = blocked_file().await;
    let ticket = phone.ticket(json!({}));
    let dial = IrohSession::connect(&phone.dialer, phone.addr.clone(), &ticket, "cli");
    tokio::pin!(dial);
    let pending = tokio::select! {
        _ = &mut dial => panic!("admitted without a fresh response"),
        e = event(&mut phone.host) => e,
    };
    let HostEvent::Access(reply) = pending else {
        panic!("expected access request")
    };
    timeout(WAIT, phone.host.shutdown()).await.unwrap();
    assert!(file.released.is_cancelled());
    // The accept loop and every session retain the handler set. Its release
    // observes host shutdown without racing the OS for an ephemeral UDP port.
    assert!(file.handlers.is_closed());
    assert!(phone.events.is_closed());
    assert!(reply.is_closed());
    timeout(WAIT, session.connection().closed()).await.unwrap();
    assert!(timeout(WAIT, dial).await.unwrap().is_err());
    let mut next = Phone::start(Handlers::default()).await;
    assert_ne!(phone.addr.id, next.addr.id);
    let result = IrohSession::connect(&next.dialer, next.addr.clone(), &ticket, "cli").await;
    assert!(result.is_err_and(|err| err.contains("ticket_invalid")));
    let current = next.ticket(json!({}));
    let fresh = next.connect(&current, 0).await.unwrap();
    assert!(fresh.welcome().services.is_empty());
    next.host.shutdown().await;
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn shutdown_drains_direct_sessions_after_relay_refresh() {
    use iroh::endpoint::ConnectionError;

    let (mut phone, mut session, file) = blocked_file().await;
    let relay = httpmock::MockServer::start_async().await;
    relay
        .mock_async(|when, then| {
            when.path("/ping");
            then.status(200);
        })
        .await;
    relay
        .mock_async(|when, then| {
            when.path("/relay")
                .header("Authorization", "Bearer okr1.expired");
            then.status(401);
        })
        .await;
    let urls = [relay.base_url()];
    phone
        .host
        .configure_relays(&urls, Some("okr1.expired".into()), Duration::ZERO)
        .await
        .unwrap();
    assert!(matches!(
        event(&mut phone.host).await,
        HostEvent::RefreshCredentials
    ));
    // Only the old direct path matters here. Do not wait for a new relay session.
    assert!(
        phone
            .host
            .configure_relays(&urls, Some("okr1.fresh".into()), Duration::ZERO)
            .await
            .unwrap()
    );
    let ticket = phone.ticket(json!({}));
    timeout(WAIT, session.reauth(&ticket))
        .await
        .unwrap()
        .unwrap();
    assert!(!file.released.is_cancelled());

    timeout(WAIT, phone.host.shutdown()).await.unwrap();
    assert!(file.released.is_cancelled());
    let reason = timeout(WAIT, session.connection().closed()).await.unwrap();
    assert!(
        matches!(reason, ConnectionError::ApplicationClosed(_)),
        "{reason}"
    );
}

#[tokio::test]
async fn empty_host_rejects_unversioned_shared_interactive_and_unhandled_access() {
    let mut phone = Phone::start(Handlers::default()).await;
    let ticket = phone.ticket(json!({}));
    let web = IrohSession::connect(&phone.dialer, phone.addr.clone(), &ticket, "web").await;
    assert!(web.is_err_and(|err| err.contains("unauthorized")));
    for fields in [
        json!({"access_version":null}),
        json!({"access_version":{"control":0,"network":0,"memberId":"member"}}),
        json!({"owner":true,"operations":["fs","terminal","desktop"]}),
    ] {
        let ticket = phone.ticket(fields);
        let result = IrohSession::connect(&phone.dialer, phone.addr.clone(), &ticket, "cli").await;
        assert!(result.is_err_and(|err| err.contains("ticket_invalid")));
    }
    let ticket = phone.ticket(json!({"operations":["fs","meta","exec","resources"]}));
    let control = phone.connect(&ticket, 0).await.unwrap();
    assert!(control.welcome().services.is_empty());
    for op in ["fs", "meta", "exec", "resources", "desktop", "terminal"] {
        assert!(
            control
                .open_target(&open(op, None))
                .await
                .is_err_and(|err| err.contains("policy_denied"))
        );
    }
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let ticket = phone.ticket(json!({"scope":["svc:network"], "operations":["tcp"]}));
    let network = phone.connect(&ticket, 0).await.unwrap();
    let target = open("tcp", Some(listener.local_addr().unwrap().to_string()));
    assert!(
        network
            .open_target(&target)
            .await
            .is_err_and(|err| err.contains("policy_denied"))
    );
    assert!(listener.accept().now_or_never().is_none());
    phone.host.shutdown().await;
}

struct LocalTarget(SocketAddr);

impl Tcp for LocalTarget {
    fn connect(&self, address: SocketAddr) -> BoxFuture<'_, io::Result<TcpStream>> {
        Box::pin(async move {
            if address != self.0 {
                return Err(io::ErrorKind::PermissionDenied.into());
            }
            TcpStream::connect(address).await
        })
    }
}

#[tokio::test]
async fn only_the_installed_connector_can_accept_a_numeric_target() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let mut phone = Phone::start(Handlers {
        files: None,
        tcp: Some(Box::new(LocalTarget(address))),
    })
    .await;
    let ticket = phone.ticket(json!({"scope":["svc:network"], "operations":["tcp"]}));
    let session = phone.connect(&ticket, 0).await.unwrap();
    for (target, code) in [
        ("localhost:80", "policy_denied"),
        ("192.0.2.1:80", "refused"),
    ] {
        let result = session.open_target(&open("tcp", Some(target.into()))).await;
        assert!(result.is_err_and(|err| err.contains(code)));
    }
    let mut stream = session
        .open_target(&open("tcp", Some(address.to_string())))
        .await
        .unwrap();
    let (mut socket, _) = timeout(WAIT, listener.accept()).await.unwrap().unwrap();
    stream.write_u8(42).await.unwrap();
    assert_eq!(timeout(WAIT, socket.read_u8()).await.unwrap().unwrap(), 42);
    phone.host.shutdown().await;
    assert_eq!(
        timeout(WAIT, socket.read(&mut [0])).await.unwrap().unwrap(),
        0
    );
}

#[tokio::test]
async fn emits_active_sessions_on_connect_and_disconnect() {
    let mut phone = Phone::start(Handlers::default()).await;
    let ticket = phone.ticket(json!({}));
    let session = phone.connect(&ticket, 0).await.unwrap();
    let count = timeout(WAIT, async {
        loop {
            if let HostEvent::ActiveSessions(n) = phone.host.next_event().await.unwrap() {
                break n;
            }
        }
    })
    .await
    .unwrap();
    assert_eq!(count, 1);

    session.connection().close(VarInt::from_u32(0), b"done");
    drop(session);
    let count = timeout(WAIT, async {
        loop {
            if let HostEvent::ActiveSessions(n) = phone.host.next_event().await.unwrap() {
                break n;
            }
        }
    })
    .await
    .unwrap();
    assert_eq!(count, 0);
    phone.host.shutdown().await;
}
