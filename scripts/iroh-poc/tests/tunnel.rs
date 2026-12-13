//! One bidirectional QUIC stream carries the complete v2 Yamux session.
use std::{
    future::poll_fn,
    sync::Arc,
    time::{Duration, Instant},
};

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use iroh::{
    Endpoint, EndpointAddr, RelayMode, endpoint::presets, test_utils::run_relay_server_with,
};
use iroh_relay::tls::CaTlsConfig;
use okou_node::{
    directories::DirectoryBrowser,
    node::{
        context::{NodeContext, NodeContextOptions, NodeKind},
        frame::{ClientInfo, Control, read_json, write_json},
        session::{self, LinkKind},
        ticket::{TicketKeys, now_unix},
    },
};
use serde_json::{Value, json};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
    time::timeout,
};
use tokio_util::compat::{Compat, FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

const ALPN: &[u8] = b"okou/iroh-poc/1";
const NODE: &str = "poc-node";
type Channel = Compat<yamux::Stream>;

fn ticket(key: &Ed25519KeyPair, link: Option<&str>) -> String {
    let encode = |value: Value| URL_SAFE_NO_PAD.encode(value.to_string());
    let header = encode(json!({"alg":"EdDSA","typ":"okou-node-ticket","kid":"poc"}));
    let payload = encode(json!({
        "iss":"okou-api", "aud":NODE, "sub":"poc:user", "scope":["svc:meta","tcp"],
        "exp":now_unix()+60, "jti":"probe", "link":link
    }));
    let input = format!("{header}.{payload}");
    let signature = key.sign(input.as_bytes());
    format!("{input}.{}", URL_SAFE_NO_PAD.encode(signature.as_ref()))
}

async fn exchange(channel: &mut Channel, request: Control) -> Control {
    write_json(channel, &request).await.unwrap();
    read_json(channel).await.unwrap()
}

async fn open(channel: &mut Channel, target: &str) -> Control {
    write_json(channel, &json!({"target":target}))
        .await
        .unwrap();
    read_json(channel).await.unwrap()
}

async fn check_meta(mut channel: Channel, token: &str) {
    assert_eq!(open(&mut channel, "svc:meta").await, Control::Opened);
    let request =
        format!("GET /v1/meta HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {token}\r\n\r\n");
    channel.write_all(request.as_bytes()).await.unwrap();
    channel.shutdown().await.unwrap();
    let mut response = String::new();
    channel.read_to_string(&mut response).await.unwrap();
    let (status, body) = response.split_once("\r\n\r\n").unwrap();
    assert!(status.starts_with("HTTP/1.1 200"));
    assert_eq!(serde_json::from_str::<Value>(body).unwrap()["nodeId"], NODE);
}

async fn check_tcp(mut channel: Channel) -> Duration {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = format!("tcp://{}", listener.local_addr().unwrap());
    assert_eq!(open(&mut channel, &target).await, Control::Opened);
    let (mut socket, _) = listener.accept().await.unwrap();
    // Exceed Yamux's initial window and require EOF before replying.
    let payload: Vec<u8> = (0..=255).cycle().take(1024 * 1024).collect();
    let start = Instant::now();
    tokio::join!(
        async {
            channel.write_all(&payload).await.unwrap();
            channel.shutdown().await.unwrap();
            let mut reply = Vec::new();
            channel.read_to_end(&mut reply).await.unwrap();
            assert_eq!(reply, payload);
        },
        async {
            let mut bytes = Vec::new();
            socket.read_to_end(&mut bytes).await.unwrap();
            assert_eq!(bytes, payload);
            socket.write_all(&bytes).await.unwrap();
            socket.shutdown().await.unwrap();
        }
    );
    start.elapsed()
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum Route {
    Direct,
    Relay,
    Upgrade,
}

async fn exercise(route: Route) {
    let relay = if route == Route::Direct {
        None
    } else {
        Some(run_relay_server_with(false).await.unwrap())
    };
    let endpoint = || {
        let mut builder = Endpoint::builder(presets::Minimal)
            .clear_ip_transports()
            .alpns(vec![ALPN.to_vec()]);
        if route != Route::Relay {
            builder = builder.bind_addr("127.0.0.1:0").unwrap();
        }
        if let Some((map, _, _)) = &relay {
            // Only the temporary, self-signed localhost relay uses this TLS configuration.
            builder = builder
                .relay_mode(RelayMode::Custom(map.clone()))
                .ca_tls_config(CaTlsConfig::insecure_skip_verify());
        }
        builder.bind()
    };
    let (host, client) = tokio::try_join!(endpoint(), endpoint()).unwrap();
    let addr = match &relay {
        Some((_, url, _)) => {
            tokio::join!(host.online(), client.online());
            EndpointAddr::new(host.id()).with_relay_url(url.clone())
        }
        None => host.addr(),
    };
    let started = Instant::now();
    let (outgoing, incoming) = tokio::join!(client.connect(addr, ALPN), async {
        let request = host.accept().await.unwrap();
        assert_eq!(
            matches!(
                request.remote_addr(),
                iroh::endpoint::IncomingAddr::Relay { .. }
            ),
            route != Route::Direct
        );
        request.await.unwrap()
    });
    let outgoing = outgoing.unwrap();
    assert_eq!(incoming.remote_id(), client.id());
    let connected = started.elapsed();
    let (send, recv) = outgoing.open_bi().await.unwrap();
    let mut mux = yamux::Connection::new(
        tokio::io::join(recv, send).compat(),
        yamux::Config::default(),
        yamux::Mode::Client,
    );
    let mut channels = Vec::new();
    for _ in 0..4 {
        channels.push(
            poll_fn(|cx| mux.poll_new_outbound(cx))
                .await
                .unwrap()
                .compat(),
        );
    }
    let [mut control, mut denied, meta, tcp]: [_; 4] = channels.try_into().unwrap();
    let key = Ed25519KeyPair::generate().unwrap();
    let keys = TicketKeys::from_static([("poc".into(), key.public_key().as_ref().to_vec())].into());
    let root = tempfile::tempdir().unwrap();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Desktop,
        desktop_version: None,
        keys,
        directories: Arc::new(DirectoryBrowser::new(root.path().into())),
        node_id: Some(NODE.into()),
    });
    let serve = async {
        let (send, recv) = incoming.accept_bi().await.unwrap();
        let mut quic = tokio::io::join(recv, send);
        let (io, mut bridge) = tokio::io::duplex(65536);
        // Even a direct IP path must require remote credentials.
        tokio::select! {
            reason = session::run(io, ctx, LinkKind::Relay) => panic!("session ended: {reason}"),
            result = tokio::io::copy_bidirectional(&mut bridge, &mut quic) => panic!("bridge ended: {result:?}"),
        }
    };
    let probe = async {
        let token = ticket(&key, None);
        let hello = Control::Hello {
            versions: [2, 2],
            ticket: token.clone(),
            client: ClientInfo {
                kind: "cli".into(),
                version: "poc".into(),
            },
        };
        let welcome = exchange(&mut control, hello).await;
        assert!(
            matches!(&welcome, Control::Welcome { node_id, version:2,.. } if node_id==NODE),
            "{welcome:?}"
        );
        let ready = started.elapsed();
        assert!(
            matches!(open(&mut denied,"svc:exec").await, Control::Error {code,..} if code=="policy_denied")
        );
        let mut paths = outgoing.paths_stream();
        let path = paths
            .wait_any(|p| {
                p.is_selected()
                    && match route {
                        Route::Relay => p.is_relay(),
                        Route::Direct | Route::Upgrade => p.is_ip(),
                    }
            })
            .await
            .expect("connection closed before the expected path was selected");
        let selected = started.elapsed();
        let rtt = path.rtt();
        let (_, transfer) = tokio::join!(check_meta(meta, &token), check_tcp(tcp));
        let reauth = Control::Reauth {
            ticket: ticket(&key, Some("loopback")),
        };
        assert!(
            matches!(exchange(&mut control,reauth).await, Control::Error {code,..} if code=="ticket_invalid")
        );
        eprintln!(
            "{route:?} connect={connected:?} welcome={ready:?} selected={selected:?} 1MiB_each_way={transfer:?} rtt={rtt:?}"
        );
    };
    tokio::select! {
        _ = serve => unreachable!(),
        result = poll_fn(|cx| mux.poll_next_inbound(cx)) => panic!("unexpected Yamux event: {result:?}"),
        () = probe => {}
    }
    outgoing.close(0u32.into(), b"done");
    tokio::join!(host.close(), client.close());
}

async fn verify(route: Route) {
    timeout(Duration::from_secs(30), exercise(route))
        .await
        .unwrap_or_else(|_| panic!("{route:?} tunnel timed out"));
}

#[tokio::test]
async fn direct_only() {
    verify(Route::Direct).await;
}

#[tokio::test]
async fn relay_only() {
    verify(Route::Relay).await;
}

#[tokio::test]
async fn relay_to_direct() {
    verify(Route::Upgrade).await;
}
