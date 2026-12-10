use std::{
    io,
    net::{IpAddr, Ipv4Addr, SocketAddr},
    sync::{Arc, Mutex},
};

use async_trait::async_trait;
use runner_browser::{ProxyStartupError, UpstreamConnector};
use rustls::{ClientConfig, RootCertStore, ServerConfig, pki_types::PrivatePkcs8KeyDer};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
};
use tokio_rustls::TlsAcceptor;
use tokio_tungstenite::{
    accept_hdr_async,
    tungstenite::handshake::server::{Request, Response},
};
use tokio_util::sync::CancellationToken;

use super::within;
use crate::{browser::upstream::ProductionUpstream, destination::Network};

const HOST: &str = "session.browser-use.com";
const PUBLIC: IpAddr = IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1));

struct PinnedNetwork {
    backend: SocketAddr,
    answer: Vec<IpAddr>,
    resolved: Mutex<Vec<(String, u16)>>,
    dials: Mutex<Vec<SocketAddr>>,
}

#[async_trait]
impl Network for PinnedNetwork {
    async fn resolve(&self, host: &str, port: u16) -> io::Result<Vec<SocketAddr>> {
        self.resolved.lock().unwrap().push((host.to_owned(), port));
        Ok(self
            .answer
            .iter()
            .map(|ip| SocketAddr::new(*ip, port))
            .collect())
    }

    async fn connect(&self, socket: SocketAddr) -> io::Result<TcpStream> {
        self.dials.lock().unwrap().push(socket);
        TcpStream::connect(self.backend).await
    }
}

async fn fixture(
    answer: Vec<IpAddr>,
    trust: bool,
) -> (
    ProductionUpstream,
    Arc<PinnedNetwork>,
    TcpListener,
    TlsAcceptor,
) {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let network = Arc::new(PinnedNetwork {
        backend: listener.local_addr().unwrap(),
        answer,
        resolved: Mutex::default(),
        dials: Mutex::default(),
    });
    let cert = rcgen::generate_simple_self_signed(vec![HOST.into()]).unwrap();
    let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
    let server = ServerConfig::builder_with_provider(Arc::clone(&provider))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![cert.cert.der().clone()],
            PrivatePkcs8KeyDer::from(cert.signing_key.serialize_der()).into(),
        )
        .unwrap();
    let mut roots = RootCertStore::empty();
    if trust {
        roots.add(cert.cert.der().clone()).unwrap();
    }
    let client = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_root_certificates(roots)
        .with_no_client_auth();
    let upstream = ProductionUpstream {
        network: network.clone(),
        tls: Arc::new(client),
    };
    (
        upstream,
        network,
        listener,
        TlsAcceptor::from(Arc::new(server)),
    )
}

async fn denied(upstream: &ProductionUpstream, url: &str) {
    let result = within(upstream.connect(url, CancellationToken::new())).await;
    assert!(matches!(
        result,
        Err(ProxyStartupError::UpstreamUnavailable)
    ));
}

#[tokio::test]
async fn validates_provider_origin_before_dns_and_checks_every_dns_answer_before_dial() {
    let (upstream, network, _listener, _tls) =
        fixture(vec![PUBLIC, Ipv4Addr::LOCALHOST.into()], true).await;
    // Downgrade the scheme of an otherwise valid provider endpoint. Admission
    // must reject the protocol change before asking DNS about the allowed host.
    for scheme in ["http", "ws"] {
        let mut endpoint = url::Url::parse(&format!("wss://{HOST}/session")).unwrap();
        endpoint.set_scheme(scheme).unwrap();
        denied(&upstream, endpoint.as_str()).await;
    }
    for url in [
        "wss://notbrowser-use.com/session",
        "wss://browser-use.com.example.invalid/session",
        "wss://127.0.0.1/session",
        "wss://session.browser-use.com./session",
        "wss://name@session.browser-use.com/session",
        "wss://@session.browser-use.com/session",
        "wss://session.browser-use.com/session#fragment",
        "wss://session.browser-use.com:0/session",
    ] {
        denied(&upstream, url).await;
    }
    assert!(network.resolved.lock().unwrap().is_empty());
    denied(&upstream, "wss://SESSION.BROWSER-USE.COM:443/cdp").await;
    assert_eq!(
        *network.resolved.lock().unwrap(),
        [(format!("{HOST}."), 443)]
    );
    assert!(network.dials.lock().unwrap().is_empty());
}

#[tokio::test]
async fn discovery_preserves_path_and_query_and_redials_the_validated_websocket_over_tls() {
    for framing in ["length", "chunked", "eof"] {
        let (upstream, network, listener, tls) = fixture(vec![PUBLIC], true).await;
        let task = tokio::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            let mut reader = BufReader::new(tls.accept(socket).await.unwrap());
            let mut line = String::new();
            reader.read_line(&mut line).await.unwrap();
            assert_eq!(
                line,
                "GET /api/session/json/version?auth=synthetic HTTP/1.1\r\n"
            );
            let mut accept_encoding_identity = false;
            loop {
                line.clear();
                assert!(reader.read_line(&mut line).await.unwrap() > 0);
                if line == "\r\n" {
                    break;
                }
                if line.eq_ignore_ascii_case("Accept-Encoding: identity\r\n") {
                    accept_encoding_identity = true;
                }
            }
            assert!(accept_encoding_identity);
            let body =
                format!(r#"{{"webSocketDebuggerUrl":"wss://{HOST}:8443/devtools/browser"}}"#);
            let wire = match framing {
                "length" => format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n{body}",
                    body.len()
                ),
                "chunked" => format!(
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n{:x};fixture=yes\r\n{body}\r\n0\r\nX-Diagnostic: fixture\r\n\r\n",
                    body.len()
                ),
                _ => format!("HTTP/1.0 200 OK\r\n\r\n{body}"),
            };
            let mut stream = reader.into_inner();
            stream.write_all(wire.as_bytes()).await.unwrap();
            stream.shutdown().await.unwrap();
            let (socket, _) = listener.accept().await.unwrap();
            accept_hdr_async(
                tls.accept(socket).await.unwrap(),
                |request: &Request, response: Response| {
                    assert_eq!(request.uri().path(), "/devtools/browser");
                    assert!(!request.headers().contains_key("sec-websocket-extensions"));
                    Ok(response)
                },
            )
            .await
            .unwrap()
        });
        let websocket = within(upstream.connect(
            &format!("https://{HOST}/api/session/?auth=synthetic"),
            CancellationToken::new(),
        ))
        .await
        .unwrap();
        assert_eq!(
            *network.dials.lock().unwrap(),
            [SocketAddr::new(PUBLIC, 443), SocketAddr::new(PUBLIC, 8443)]
        );
        drop(websocket);
        within(task).await.unwrap();
    }
}

#[tokio::test]
async fn discovery_rejects_redirects_ambiguous_framing_and_out_of_scope_websocket_addresses() {
    let valid_head = "HTTP/1.1 200 OK";
    for reply in [
        "HTTP/1.1 302 Redirect\r\nLocation: https://session.browser-use.com/elsewhere\r\nContent-Length: 0\r\n\r\n".to_owned(),
        "HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\n\r\n".to_owned(),
        format!("{valid_head}\r\nContent-Length: 65537\r\n\r\n"),
        format!("{valid_head}\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n"),
        format!("{valid_head}\r\nTransfer-Encoding: chunked\r\n\r\n8\r\n{{}}"),
        format!("{valid_head}\r\n\r\n{{\"webSocketDebuggerUrl\":\"wss://other.example.invalid/ws\"}}"),
        format!("{valid_head}\r\n\r\n{{\"webSocketDebuggerUrl\":\"https://{HOST}/ws\"}}"),
    ] {
        let (upstream, network, listener, tls) = fixture(vec![PUBLIC], true).await;
        let task = tokio::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            let mut reader = BufReader::new(tls.accept(socket).await.unwrap());
            loop {
                let mut line = String::new();
                assert!(reader.read_line(&mut line).await.unwrap() > 0);
                if line == "\r\n" {
                    break;
                }
            }
            let mut stream = reader.into_inner();
            stream.write_all(reply.as_bytes()).await.unwrap();
            let _ = stream.shutdown().await;
        });
        denied(&upstream, &format!("https://{HOST}/api/session")).await;
        assert_eq!(
        *network.resolved.lock().unwrap(),
        [(format!("{HOST}."), 443)]
    );
        within(task).await.unwrap();
    }
}

#[tokio::test]
async fn rejects_untrusted_tls_and_provider_offered_websocket_extensions() {
    let (upstream, _network, listener, tls) = fixture(vec![PUBLIC], false).await;
    let task = tokio::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        assert!(tls.accept(socket).await.is_err());
    });
    denied(&upstream, &format!("wss://{HOST}/devtools/browser")).await;
    within(task).await.unwrap();

    let (upstream, _network, listener, tls) = fixture(vec![PUBLIC], true).await;
    let task = tokio::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        accept_hdr_async(
            tls.accept(socket).await.unwrap(),
            |_: &Request, mut response: Response| {
                response.headers_mut().insert(
                    "sec-websocket-extensions",
                    "permessage-deflate".parse().unwrap(),
                );
                Ok(response)
            },
        )
        .await
        .unwrap()
    });
    denied(&upstream, &format!("wss://{HOST}/devtools/browser")).await;
    within(task).await.unwrap();
}

#[test]
fn upstream_diagnostics_report_stage_without_exposing_provider_credentials() {
    use tracing_subscriber::prelude::*;

    const SECRET: &str = "upstream-ws-query-secret-canary";
    let captured = tracing_test_support::CapturedEvents::default();
    let subscriber = tracing_subscriber::registry()
        .with(tracing_subscriber::filter::filter_fn(
            crate::ssh::safe_log_metadata,
        ))
        .with(captured.clone());
    tracing::subscriber::with_default(subscriber, || {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                let (upstream, _network, listener, tls) = fixture(vec![PUBLIC], true).await;
                let task = tokio::spawn(async move {
                    let (socket, _) = listener.accept().await.unwrap();
                    accept_hdr_async(
                        tls.accept(socket).await.unwrap(),
                        |_: &Request, response: Response| Ok(response),
                    )
                    .await
                    .unwrap()
                });
                let websocket = within(upstream.connect(
                    &format!("wss://{HOST}/devtools/browser?token={SECRET}"),
                    CancellationToken::new(),
                ))
                .await
                .unwrap();
                drop(websocket);
                within(task).await.unwrap();

                let (upstream, _network, listener, tls) = fixture(vec![PUBLIC], false).await;
                let task = tokio::spawn(async move {
                    let (socket, _) = listener.accept().await.unwrap();
                    assert!(tls.accept(socket).await.is_err());
                });
                denied(
                    &upstream,
                    &format!("wss://{HOST}/devtools/browser?token={SECRET}"),
                )
                .await;
                within(task).await.unwrap();
            });
    });
    let logs = format!("{:?}", captured.entries());
    assert!(logs.contains("Browser upstream connection failed"));
    assert!(logs.contains("tls_handshake"));
    assert!(!logs.contains(SECRET));
}
