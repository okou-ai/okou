use super::*;
use http_body_util::{BodyExt, Full};
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper::{Request, Response as HyperResponse, StatusCode as HyperStatusCode, Version};
use hyper_util::rt::{TokioExecutor, TokioIo};
use std::future::Future;
use std::net::Ipv4Addr;
use std::pin::Pin;
use std::sync::atomic::{AtomicUsize, Ordering};
use tokio::net::TcpListener;
use tokio::sync::Notify;
use tokio_rustls::TlsAcceptor;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum TestProtocol {
    Http1,
    Http2,
}

impl TestProtocol {
    fn alpn(self) -> Vec<u8> {
        match self {
            Self::Http1 => b"http/1.1".to_vec(),
            Self::Http2 => b"h2".to_vec(),
        }
    }

    fn expected_version(self) -> Version {
        match self {
            Self::Http1 => Version::HTTP_11,
            Self::Http2 => Version::HTTP_2,
        }
    }
}

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send>>;
type RequestHandler =
    Arc<dyn Fn(usize, Request<Incoming>) -> BoxFuture<HyperResponse<Full<Bytes>>> + Send + Sync>;

struct TestTlsServer {
    base_url: String,
    root_cert: reqwest::Certificate,
    connections_accepted: Arc<AtomicUsize>,
    first_conn_closed: Arc<Notify>,
    shutdown: Arc<Notify>,
    accept_task: tokio::task::JoinHandle<()>,
}

impl TestTlsServer {
    async fn start(
        protocol: TestProtocol,
        close_after_first_request: bool,
        handler: RequestHandler,
    ) -> Self {
        let mut ca_params = rcgen::CertificateParams::new(Vec::<String>::new()).unwrap();
        ca_params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
        ca_params
            .distinguished_name
            .push(rcgen::DnType::CommonName, "guest-agent-test-ca");
        let ca_key = rcgen::KeyPair::generate().unwrap();
        let ca_cert = ca_params.self_signed(&ca_key).unwrap();
        let ca_issuer = rcgen::Issuer::from_params(&ca_params, &ca_key);

        let leaf_params =
            rcgen::CertificateParams::new(vec!["127.0.0.1".to_string(), "localhost".to_string()])
                .unwrap();
        let leaf_key = rcgen::KeyPair::generate().unwrap();
        let leaf_cert = leaf_params.signed_by(&leaf_key, &ca_issuer).unwrap();

        let cert_chain = vec![leaf_cert.der().clone(), ca_cert.der().clone()];
        let private_key =
            rustls::pki_types::PrivateKeyDer::try_from(leaf_key.serialize_der()).unwrap();
        let mut server_cfg = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(cert_chain, private_key)
        .unwrap();
        server_cfg.alpn_protocols = vec![protocol.alpn()];

        let acceptor = TlsAcceptor::from(Arc::new(server_cfg));
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let root_cert = reqwest::Certificate::from_der(ca_cert.der().as_ref()).unwrap();
        let connections_accepted = Arc::new(AtomicUsize::new(0));
        let first_conn_closed = Arc::new(Notify::new());
        let shutdown = Arc::new(Notify::new());

        let accept_connections = Arc::clone(&connections_accepted);
        let accept_first_closed = Arc::clone(&first_conn_closed);
        let accept_shutdown = Arc::clone(&shutdown);
        let accept_task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    () = accept_shutdown.notified() => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { break; };
                        let conn_id = accept_connections.fetch_add(1, Ordering::SeqCst) + 1;
                        let acceptor = acceptor.clone();
                        let handler = Arc::clone(&handler);
                        let first_closed = Arc::clone(&accept_first_closed);
                        tokio::spawn(async move {
                            let Ok(tls_stream) = acceptor.accept(stream).await else {
                                return;
                            };
                            let io = TokioIo::new(tls_stream);
                            let close_trigger = Arc::new(Notify::new());
                            let served_count = Arc::new(AtomicUsize::new(0));
                            let svc = service_fn({
                                let handler = Arc::clone(&handler);
                                let close_trigger = Arc::clone(&close_trigger);
                                let served_count = Arc::clone(&served_count);
                                move |req: Request<Incoming>| {
                                    let handler = Arc::clone(&handler);
                                    let close_trigger = Arc::clone(&close_trigger);
                                    let served_count = Arc::clone(&served_count);
                                    async move {
                                        let resp = handler(conn_id, req).await;
                                        if close_after_first_request
                                            && conn_id == 1
                                            && served_count.fetch_add(1, Ordering::SeqCst) == 0
                                        {
                                            close_trigger.notify_one();
                                        }
                                        Ok::<_, std::convert::Infallible>(resp)
                                    }
                                }
                            });
                            match protocol {
                                TestProtocol::Http1 => {
                                    let conn = hyper::server::conn::http1::Builder::new()
                                        .keep_alive(true)
                                        .serve_connection(io, svc);
                                    tokio::pin!(conn);
                                    tokio::select! {
                                        _ = &mut conn => {}
                                        () = close_trigger.notified() => {
                                            conn.as_mut().graceful_shutdown();
                                            let _ = conn.await;
                                        }
                                    }
                                }
                                TestProtocol::Http2 => {
                                    let conn = hyper::server::conn::http2::Builder::new(
                                        TokioExecutor::new(),
                                    )
                                    .serve_connection(io, svc);
                                    tokio::pin!(conn);
                                    tokio::select! {
                                        _ = &mut conn => {}
                                        () = close_trigger.notified() => {
                                            conn.as_mut().graceful_shutdown();
                                            let _ = conn.await;
                                        }
                                    }
                                }
                            }
                            if conn_id == 1 {
                                first_closed.notify_waiters();
                            }
                        });
                    }
                }
            }
        });

        Self {
            base_url: format!("https://127.0.0.1:{port}"),
            root_cert,
            connections_accepted,
            first_conn_closed,
            shutdown,
            accept_task,
        }
    }

    fn client(&self) -> HttpClient {
        HttpClient::with_api_config_and_root_cert(
            &self.base_url,
            "test-token",
            "test-session",
            Duration::ZERO,
            self.root_cert.clone(),
        )
        .unwrap()
    }

    async fn stop(self) {
        self.shutdown.notify_one();
        let _ = self.accept_task.await;
    }
}

fn json_response(status: HyperStatusCode, body: serde_json::Value) -> HyperResponse<Full<Bytes>> {
    HyperResponse::builder()
        .status(status)
        .header("content-type", "application/json")
        .body(Full::new(Bytes::from(body.to_string())))
        .unwrap()
}

#[tokio::test]
async fn https_negotiates_http1_and_http2_for_json_and_streaming_uploads() {
    for protocol in [TestProtocol::Http1, TestProtocol::Http2] {
        let observed_versions = Arc::new(Mutex::new(Vec::<Version>::new()));
        let uploaded_bytes = Arc::new(Mutex::new(Vec::<u8>::new()));
        let observed_upload_len = Arc::new(Mutex::new(None::<String>));

        let server = TestTlsServer::start(
            protocol,
            false,
            Arc::new({
                let observed_versions = Arc::clone(&observed_versions);
                let uploaded_bytes = Arc::clone(&uploaded_bytes);
                let observed_upload_len = Arc::clone(&observed_upload_len);
                move |conn_id, req| {
                    let observed_versions = Arc::clone(&observed_versions);
                    let uploaded_bytes = Arc::clone(&uploaded_bytes);
                    let observed_upload_len = Arc::clone(&observed_upload_len);
                    Box::pin(async move {
                        let version = req.version();
                        let path = req.uri().path().to_string();
                        let content_len = req
                            .headers()
                            .get("content-length")
                            .and_then(|v| v.to_str().ok())
                            .map(String::from);
                        let body = req.into_body().collect().await.unwrap().to_bytes();
                        observed_versions.lock().unwrap().push(version);
                        if path == "/upload" {
                            *observed_upload_len.lock().unwrap() = content_len;
                            *uploaded_bytes.lock().unwrap() = body.to_vec();
                            return HyperResponse::builder()
                                .status(HyperStatusCode::OK)
                                .body(Full::new(Bytes::new()))
                                .unwrap();
                        }
                        json_response(
                            HyperStatusCode::OK,
                            serde_json::json!({
                                "connId": conn_id,
                                "receivedBytes": body.len(),
                            }),
                        )
                    })
                }
            }),
        )
        .await;

        let client = server.client();
        let resp = client
            .post_json(
                &format!("{}/api/webhooks/run/heartbeat", server.base_url),
                &serde_json::json!({ "runId": "run-1" }),
                1,
            )
            .await
            .unwrap()
            .unwrap();
        assert_eq!(resp["connId"], 1);

        // Multi-chunk streaming upload (> STREAM_CHUNK_SIZE) over the same TLS protocol.
        let dir = tempfile::tempdir().unwrap();
        let file_path = dir.path().join("payload.bin");
        let payload = vec![0x5a_u8; STREAM_CHUNK_SIZE + 4096];
        tokio::fs::write(&file_path, &payload).await.unwrap();
        client
            .put_presigned_file(
                &format!("{}/upload", server.base_url),
                &file_path,
                "application/octet-stream",
            )
            .await
            .unwrap();

        assert_eq!(*uploaded_bytes.lock().unwrap(), payload);
        assert_eq!(
            *observed_upload_len.lock().unwrap(),
            Some(payload.len().to_string())
        );
        let versions = observed_versions.lock().unwrap().clone();
        assert_eq!(versions, vec![protocol.expected_version(); 2]);
        assert_eq!(
            server.connections_accepted.load(Ordering::SeqCst),
            1,
            "both requests should reuse one pooled {protocol:?} TLS connection",
        );

        server.stop().await;
    }
}

#[tokio::test]
async fn https_http2_reconnects_after_server_closes_connection() {
    let seen_conns = Arc::new(Mutex::new(Vec::<(usize, Version)>::new()));
    let server = TestTlsServer::start(
        TestProtocol::Http2,
        true,
        Arc::new({
            let seen_conns = Arc::clone(&seen_conns);
            move |conn_id, req| {
                let seen_conns = Arc::clone(&seen_conns);
                Box::pin(async move {
                    let version = req.version();
                    let _ = req.into_body().collect().await.unwrap();
                    seen_conns.lock().unwrap().push((conn_id, version));
                    json_response(
                        HyperStatusCode::OK,
                        serde_json::json!({ "connId": conn_id }),
                    )
                })
            }
        }),
    )
    .await;

    let client = server.client();
    let url = format!("{}/api/webhooks/run/heartbeat", server.base_url);
    let first_conn_closed = Arc::clone(&server.first_conn_closed);
    let first_closed = first_conn_closed.notified();
    tokio::pin!(first_closed);
    first_closed.as_mut().enable();

    let first = client
        .post_json(&url, &serde_json::json!({ "seq": 1 }), 2)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(first["connId"], 1);

    // Wait deterministically until the server finishes graceful H2 shutdown on conn #1.
    first_closed.await;

    let second = client
        .post_json(&url, &serde_json::json!({ "seq": 2 }), 2)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(second["connId"], 2);
    assert_eq!(
        *seen_conns.lock().unwrap(),
        vec![(1, Version::HTTP_2), (2, Version::HTTP_2)]
    );

    server.stop().await;
}

#[tokio::test]
async fn https_http2_retires_pool_on_sticky_502_without_aborting_inflight_request() {
    let slow_started = Arc::new(Notify::new());
    let release_slow = Arc::new(Notify::new());
    let webhook_attempts = Arc::new(Mutex::new(Vec::<(usize, Version)>::new()));

    let server = TestTlsServer::start(
        TestProtocol::Http2,
        false,
        Arc::new({
            let slow_started = Arc::clone(&slow_started);
            let release_slow = Arc::clone(&release_slow);
            let webhook_attempts = Arc::clone(&webhook_attempts);
            move |conn_id, req| {
                let slow_started = Arc::clone(&slow_started);
                let release_slow = Arc::clone(&release_slow);
                let webhook_attempts = Arc::clone(&webhook_attempts);
                Box::pin(async move {
                    let version = req.version();
                    let path = req.uri().path().to_string();
                    let _ = req.into_body().collect().await.unwrap();
                    if path == "/slow" {
                        slow_started.notify_one();
                        release_slow.notified().await;
                        return json_response(
                            HyperStatusCode::OK,
                            serde_json::json!({ "slowConnId": conn_id }),
                        );
                    }
                    webhook_attempts.lock().unwrap().push((conn_id, version));
                    if conn_id == 1 {
                        // Simulate a proxy returning HTTP/2 502 without closing client_conn.
                        return json_response(
                            HyperStatusCode::BAD_GATEWAY,
                            serde_json::json!({ "error": "sticky h2 502" }),
                        );
                    }
                    json_response(
                        HyperStatusCode::OK,
                        serde_json::json!({ "connId": conn_id }),
                    )
                })
            }
        }),
    )
    .await;

    let client = server.client();
    let slow_client = client.clone();
    let slow_url = format!("{}/slow", server.base_url);
    let slow_task = tokio::spawn(async move {
        slow_client
            .post_json(&slow_url, &serde_json::json!({}), 1)
            .await
    });

    slow_started.notified().await;

    // Cloned client shares the active HTTP/2 connection #1, receives 502 on attempt 1,
    // retires the pool, and recovers on connection #2 on attempt 2.
    let webhook_url = format!("{}/webhook", server.base_url);
    let recovered = client
        .post_json(&webhook_url, &serde_json::json!({ "retry": true }), 2)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(recovered["connId"], 2);
    assert_eq!(
        *webhook_attempts.lock().unwrap(),
        vec![(1, Version::HTTP_2), (2, Version::HTTP_2)]
    );

    // Retiring the pool must not interrupt the healthy in-flight stream on connection #1.
    release_slow.notify_one();
    let slow_result = slow_task.await.unwrap().unwrap().unwrap();
    assert_eq!(slow_result["slowConnId"], 1);

    server.stop().await;
}

#[tokio::test]
async fn initial_heartbeat_recovers_on_a_fresh_connection_after_sticky_502() {
    let shutdown = tokio_util::sync::CancellationToken::new();
    let attempts = Arc::new(Mutex::new(Vec::new()));
    let server = TestTlsServer::start(
        TestProtocol::Http2,
        false,
        Arc::new({
            let shutdown = shutdown.clone();
            let attempts = Arc::clone(&attempts);
            move |conn_id, req| {
                assert_eq!(req.uri().path(), "/api/webhooks/run/heartbeat");
                let mut attempts = attempts.lock().unwrap();
                attempts.push(conn_id);
                if attempts.len() == 3 {
                    // The next scheduled heartbeat proves the initial probe recovered.
                    shutdown.cancel();
                }
                let status = if conn_id == 1 {
                    HyperStatusCode::BAD_GATEWAY
                } else {
                    HyperStatusCode::OK
                };
                Box::pin(async move { json_response(status, serde_json::json!({})) })
            }
        }),
    )
    .await;

    tokio::time::timeout(
        Duration::from_secs(5),
        crate::heartbeat::heartbeat_loop_for_run_with_interval(
            "test-run".to_owned(),
            server.client(),
            shutdown,
            Duration::from_millis(10),
        ),
    )
    .await
    .expect("heartbeat should continue after the retry")
    .unwrap();
    assert_eq!(*attempts.lock().unwrap(), [1, 2, 2]);
    server.stop().await;
}

#[tokio::test]
async fn https_single_attempt_502_retires_pool_for_subsequent_calls() {
    let seen = Arc::new(Mutex::new(Vec::<(usize, String, Version)>::new()));
    let server = TestTlsServer::start(
        TestProtocol::Http2,
        false,
        Arc::new({
            let seen = Arc::clone(&seen);
            move |conn_id, req| {
                let seen = Arc::clone(&seen);
                Box::pin(async move {
                    let version = req.version();
                    let path = req.uri().path().to_string();
                    let _ = req.into_body().collect().await.unwrap();
                    seen.lock().unwrap().push((conn_id, path, version));
                    if conn_id == 1 {
                        return json_response(
                            HyperStatusCode::BAD_GATEWAY,
                            serde_json::json!({ "error": "gateway failure" }),
                        );
                    }
                    json_response(
                        HyperStatusCode::OK,
                        serde_json::json!({ "connId": conn_id }),
                    )
                })
            }
        }),
    )
    .await;

    let first_client = server.client();
    let heartbeat_client = first_client.clone();

    let first_err = first_client
        .post_json(
            first_client.heartbeat_url().unwrap(),
            &serde_json::json!({"runId":"run-1"}),
            1,
        )
        .await
        .expect_err("single-attempt request should surface 502");
    assert!(first_err.to_string().contains("failed after 1 attempts"));

    // Next call on a cloned HttpClient must immediately use the replacement pool (conn #2).
    let heartbeat = heartbeat_client
        .post_json(
            heartbeat_client.heartbeat_url().unwrap(),
            &serde_json::json!({ "runId": "run-1" }),
            1,
        )
        .await
        .unwrap()
        .unwrap();
    assert_eq!(heartbeat["connId"], 2);
    let recorded = seen.lock().unwrap().clone();
    assert_eq!(recorded.len(), 2);
    assert_eq!(recorded[0].0, 1);
    assert_eq!(recorded[0].2, Version::HTTP_2);
    assert_eq!(recorded[1].0, 2);
    assert_eq!(recorded[1].2, Version::HTTP_2);

    server.stop().await;
}

#[tokio::test]
async fn https_http1_retires_pool_on_504_and_recovers_on_retry() {
    let seen = Arc::new(Mutex::new(Vec::<(usize, Version)>::new()));
    let server = TestTlsServer::start(
        TestProtocol::Http1,
        false,
        Arc::new({
            let seen = Arc::clone(&seen);
            move |conn_id, req| {
                let seen = Arc::clone(&seen);
                Box::pin(async move {
                    let version = req.version();
                    let _ = req.into_body().collect().await.unwrap();
                    seen.lock().unwrap().push((conn_id, version));
                    if conn_id == 1 {
                        return json_response(
                            HyperStatusCode::GATEWAY_TIMEOUT,
                            serde_json::json!({ "error": "gateway timeout" }),
                        );
                    }
                    json_response(
                        HyperStatusCode::OK,
                        serde_json::json!({ "connId": conn_id }),
                    )
                })
            }
        }),
    )
    .await;

    let client = server.client();
    let recovered = client
        .post_json(
            &format!("{}/api/webhooks/run/complete", server.base_url),
            &serde_json::json!({ "runId": "run-1" }),
            2,
        )
        .await
        .unwrap()
        .unwrap();
    assert_eq!(recovered["connId"], 2);
    assert_eq!(
        *seen.lock().unwrap(),
        vec![(1, Version::HTTP_11), (2, Version::HTTP_11)]
    );

    server.stop().await;
}
