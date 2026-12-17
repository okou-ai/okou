//! End-to-end integration tests for Okou Tunnel v3:
//! - Native `iroh` QUIC direct multi-stream (`meta`, `fs`, `exec`, revocation, `eid` enforcement)
//! - Forced loopback standard `iroh-relay` + TCP tap proving `relayedBytes > 0` and `markerHits == 0`
//! - Local `127.0.0.1` WebTransport bridge (cert pinning, Origin enforcement, replay cache, 1:1 streams)
//! - Local `127.0.0.1` WebSocket bridge (Host/Origin enforcement, Ed25519 challenge-response, 9-byte mux, replay cache)

use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use futures_util::{SinkExt, StreamExt};
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_util::sync::CancellationToken;

use okou_node::directories::DirectoryBrowser;
use okou_node::node::bridge::mux::MuxFrame;
use okou_node::node::bridge::{BridgeConfig, LocalBridge};
use okou_node::node::context::{NodeContext, NodeContextOptions, NodeKind};
use okou_node::node::frame::{ClientInfo, Control, OpenPayload, read_json, write_json};
use okou_node::node::iroh::client::IrohSession;
#[cfg(feature = "dev-relay")]
use okou_node::node::iroh::endpoint::apply_relay_urls;
use okou_node::node::iroh::endpoint::{
    IrohEndpointConfig, build_endpoint, build_endpoint_addr, endpoint_direct_addrs,
};
use okou_node::node::iroh::identity::{
    IrohIdentity, verify_bridge_descriptor, verify_ws_challenge,
};
#[cfg(feature = "dev-relay")]
use okou_node::node::iroh::relay_server::LocalIrohRelay;
use okou_node::node::iroh::server::spawn_server;
use okou_node::node::session::PROTOCOL_VERSION;
use okou_node::node::ticket::{
    BRIDGE_TOKEN_TYPE, SCOPE_EXEC, SCOPE_FS, SCOPE_META, TICKET_TYPE, TicketKeys, now_unix,
};

struct TestSigner {
    pair: Ed25519KeyPair,
    kid: String,
    keys: Arc<TicketKeys>,
}

impl TestSigner {
    #[allow(clippy::expect_used)]
    fn new(seed: [u8; 32], kid: &str) -> Self {
        let pair =
            Ed25519KeyPair::from_seed_unchecked(&seed).expect("test Ed25519 seed must be valid");
        let mut map = HashMap::new();
        map.insert(kid.to_string(), pair.public_key().as_ref().to_vec());
        Self {
            pair,
            kid: kid.to_string(),
            keys: TicketKeys::from_static(map),
        }
    }

    fn sign_node_ticket(
        &self,
        node_id: &str,
        endpoint_id: Option<&str>,
        scopes: &[&str],
    ) -> String {
        let header = json!({
            "alg": "EdDSA",
            "typ": TICKET_TYPE,
            "kid": self.kid,
        });
        let mut payload = json!({
            "iss": "okou-api",
            "aud": node_id,
            "sub": "org_test:user_test",
            "owner": false,
            "scope": scopes,
            "exp": now_unix() + 300,
            "jti": uuid::Uuid::new_v4().to_string(),
        });
        if let Some(eid) = endpoint_id
            && let Some(map) = payload.as_object_mut()
        {
            map.insert("eid".to_string(), json!(eid));
        }
        self.sign_jws(&header, &payload)
    }

    fn sign_bridge_token(
        &self,
        local_endpoint_id: &str,
        target_endpoint_id: &str,
        relay_urls: &[String],
        direct_addrs: &[String],
    ) -> String {
        let header = json!({
            "alg": "EdDSA",
            "typ": BRIDGE_TOKEN_TYPE,
            "kid": self.kid,
        });
        let payload = json!({
            "iss": "okou-api",
            "aud": local_endpoint_id,
            "target": target_endpoint_id,
            "sub": "org_test:user_test",
            "exp": now_unix() + 30,
            "jti": uuid::Uuid::new_v4().to_string(),
            "relayUrls": relay_urls,
            "directAddrs": direct_addrs,
        });
        self.sign_jws(&header, &payload)
    }

    #[allow(clippy::expect_used)]
    fn sign_jws(&self, header: &Value, payload: &Value) -> String {
        let header_bytes =
            serde_json::to_vec(header).expect("test JWS header serialization must succeed");
        let payload_bytes =
            serde_json::to_vec(payload).expect("test JWS payload serialization must succeed");
        let input = format!(
            "{}.{}",
            URL_SAFE_NO_PAD.encode(header_bytes),
            URL_SAFE_NO_PAD.encode(payload_bytes),
        );
        let sig = self.pair.sign(input.as_bytes());
        format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig.as_ref()))
    }
}

fn ensure_crypto_provider() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
}

#[tokio::test]
async fn direct_iroh_quic_multi_stream_meta_fs_exec_and_revocation() {
    ensure_crypto_provider();
    let signer = TestSigner::new([11u8; 32], "k-v3");
    let temp = tempfile::tempdir().unwrap();
    let payload_bytes: Vec<u8> = (0..(1024 * 1024)).map(|i| (i % 251) as u8).collect();
    let big_file = temp.path().join("big.bin");
    std::fs::write(&big_file, &payload_bytes).unwrap();

    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-v3-direct".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();

    let ticket = signer.sign_node_ticket(
        "node-v3-direct",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META, SCOPE_FS, SCOPE_EXEC],
    );
    let addr = build_endpoint_addr(
        server_id.endpoint_id(),
        &[],
        &endpoint_direct_addrs(&server_ep),
    )
    .unwrap();

    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
        .await
        .unwrap();
    assert_eq!(session.welcome().node_id, "node-v3-direct");
    assert_eq!(
        session.welcome().endpoint_id.as_deref(),
        Some(server_id.endpoint_id_hex().as_str())
    );
    assert_eq!(session.path_info().transport_path, "direct");

    // Concurrent 1 MiB file read + meta + exec on independent QUIC streams.
    let encoded_path: String =
        url::form_urlencoded::byte_serialize(big_file.to_string_lossy().as_bytes()).collect();
    let fs_path = format!("/v1/fs/read?path={encoded_path}");

    let (meta_res, fs_res, exec_res) = tokio::join!(
        session.http_request(SCOPE_META, "GET", "/v1/meta", &ticket, None, None),
        session.http_request(SCOPE_FS, "GET", &fs_path, &ticket, None, None),
        session.exec_script(&ticket, "echo iroh-v3-ok"),
    );

    let (meta_status, meta_body) = meta_res.unwrap();
    assert_eq!(meta_status, 200);
    let meta_json: Value = serde_json::from_slice(&meta_body).unwrap();
    assert_eq!(meta_json["nodeId"], "node-v3-direct");

    let (fs_status, fs_body) = fs_res.unwrap();
    assert_eq!(fs_status, 200);
    assert_eq!(fs_body.len(), payload_bytes.len());
    assert_eq!(fs_body, payload_bytes);

    let exec_out = exec_res.unwrap();
    assert_eq!(exec_out.exit_code, Some(0), "{exec_out:?}");
    assert!(exec_out.stdout.contains("iroh-v3-ok"), "{exec_out:?}");

    // Revoking access closes the QUIC connection immediately.
    let closed_fut = session.connection().closed();
    ctx.revoke_all();
    tokio::time::timeout(Duration::from_secs(3), closed_fut)
        .await
        .expect("iroh QUIC connection must close immediately upon revoke_all");

    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
}

#[tokio::test]
async fn rejects_missing_or_mismatched_eid_and_wrong_endpoint_id() {
    ensure_crypto_provider();
    let signer = TestSigner::new([22u8; 32], "k-sec");
    let temp = tempfile::tempdir().unwrap();
    let server_id = IrohIdentity::ephemeral();
    let wrong_id = IrohIdentity::ephemeral();

    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-sec".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());
    let direct_addrs = endpoint_direct_addrs(&server_ep);

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();

    // 1. Ticket missing `eid` claim must be rejected on LinkKind::Iroh.
    let no_eid_ticket = signer.sign_node_ticket("node-sec", None, &[SCOPE_META]);
    let addr = build_endpoint_addr(server_id.endpoint_id(), &[], &direct_addrs).unwrap();
    let err = IrohSession::connect(&client_ep, addr.clone(), &no_eid_ticket, "cli")
        .await
        .err()
        .expect("ticket without eid must fail");
    assert!(err.contains("ticket_invalid"), "{err}");

    // 2. Ticket bound to another node's `eid` must be rejected.
    let wrong_eid_ticket =
        signer.sign_node_ticket("node-sec", Some(&wrong_id.endpoint_id_hex()), &[SCOPE_META]);
    let err = IrohSession::connect(&client_ep, addr, &wrong_eid_ticket, "cli")
        .await
        .err()
        .expect("ticket with mismatched eid must fail");
    assert!(err.contains("ticket_invalid"), "{err}");

    // 3. Dialing server UDP socket expecting a different EndpointId must fail TLS peer verification.
    let valid_ticket = signer.sign_node_ticket(
        "node-sec",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    let spoof_addr = build_endpoint_addr(wrong_id.endpoint_id(), &[], &direct_addrs).unwrap();
    let err = IrohSession::connect(&client_ep, spoof_addr, &valid_ticket, "cli")
        .await
        .err()
        .expect("mismatched EndpointId must fail QUIC TLS handshake");
    assert!(
        err.contains("Failed to connect") || err.contains("Timed out"),
        "{err}"
    );

    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn forced_local_iroh_relay_transfers_exec_and_file_with_zero_plaintext_hits() {
    ensure_crypto_provider();
    let tap_probe = "okou-v3-relay-e2ee-probe-alpha-beta-gamma";
    let relay = LocalIrohRelay::spawn(
        SocketAddr::from((Ipv4Addr::LOCALHOST, 0)),
        Some(tap_probe.as_bytes().to_vec()),
    )
    .await
    .unwrap();
    let relay_url = relay.url();

    let signer = TestSigner::new([33u8; 32], "k-relay");
    let temp = tempfile::tempdir().unwrap();
    let probe_file = temp.path().join("probe.txt");
    std::fs::write(&probe_file, format!("e2ee-payload:{tap_probe}:end\n")).unwrap();

    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-relay".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(5), server_ep.online())
        .await
        .expect("server endpoint should connect to local relay");
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(5), client_ep.online())
        .await
        .expect("client endpoint should connect to local relay");

    let ticket = signer.sign_node_ticket(
        "node-relay",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META, SCOPE_FS, SCOPE_EXEC],
    );
    let addr = build_endpoint_addr(server_id.endpoint_id(), &[relay_url], &[]).unwrap();

    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
        .await
        .unwrap();
    assert_eq!(session.path_info().transport_path, "relay");

    let exec_out = session
        .exec_script(&ticket, &format!("echo {tap_probe}"))
        .await
        .unwrap();
    assert_eq!(exec_out.exit_code, Some(0), "{exec_out:?}");
    assert!(exec_out.stdout.contains(tap_probe), "{exec_out:?}");

    let encoded_path: String =
        url::form_urlencoded::byte_serialize(probe_file.to_string_lossy().as_bytes()).collect();
    let (fs_status, fs_body) = session
        .http_request(
            SCOPE_FS,
            "GET",
            &format!("/v1/fs/read?path={encoded_path}"),
            &ticket,
            None,
            None,
        )
        .await
        .unwrap();
    assert_eq!(fs_status, 200);
    assert!(String::from_utf8_lossy(&fs_body).contains(tap_probe));

    session.close();
    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;

    let tap_stats = relay.shutdown().await.unwrap();
    assert!(tap_stats.connections >= 2, "{tap_stats:?}");
    assert!(tap_stats.relayed_bytes > 500, "{tap_stats:?}");
    assert_eq!(
        tap_stats.marker_hits, 0,
        "Relay TCP tap must NEVER see plaintext markers (TLS 1.3 E2EE)"
    );
}

#[tokio::test]
async fn webtransport_local_bridge_e2e_and_security_negatives() {
    ensure_crypto_provider();
    let signer = TestSigner::new([44u8; 32], "k-wt");
    let temp = tempfile::tempdir().unwrap();

    // Target node (remote host).
    let target_id = IrohIdentity::ephemeral();
    let target_ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-target-wt".into()),
    });
    target_ctx.update_state(|s| s.endpoint_id = Some(target_id.endpoint_id_hex()));
    let target_ep = build_endpoint(
        &target_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let target_srv = spawn_server(target_ep.clone(), target_ctx.clone(), shutdown.clone());
    let target_addrs = endpoint_direct_addrs(&target_ep);

    // Local node hosting 127.0.0.1 WebTransport + WebSocket bridge.
    let local_id = IrohIdentity::ephemeral();
    let local_ep = build_endpoint(
        &local_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let bridge = LocalBridge::start(
        local_id.clone(),
        local_ep.clone(),
        signer.keys.clone(),
        BridgeConfig::default(),
        shutdown.clone(),
    )
    .await
    .unwrap();

    let desc = bridge.signed_descriptor();
    assert!(verify_bridge_descriptor(&local_id.endpoint_id_hex(), &desc));

    let cert_hash_bytes: [u8; 32] = URL_SAFE_NO_PAD
        .decode(&desc.wt_cert_sha256)
        .unwrap()
        .try_into()
        .unwrap();
    let wt_url = format!("https://127.0.0.1:{}/bridge", desc.wt_port);

    // Negative 1: Wrong cert hash must fail TLS handshake.
    let wrong_client = wtransport::Endpoint::client(
        wtransport::ClientConfig::builder()
            .with_bind_config(wtransport::config::IpBindConfig::LocalV4)
            .with_server_certificate_hashes([wtransport::tls::Sha256Digest::new([0xAA; 32])])
            .build(),
    )
    .unwrap();
    let opts = wtransport::endpoint::ConnectOptions::builder(&wt_url)
        .add_header("origin", "https://app.okou.ai")
        .build();
    assert!(
        wrong_client.connect(opts).await.is_err(),
        "wrong serverCertificateHashes must be rejected"
    );

    // Negative 2: Evil `*.okou.app` origin must be rejected with 403 before accept.
    let wt_client = wtransport::Endpoint::client(
        wtransport::ClientConfig::builder()
            .with_bind_config(wtransport::config::IpBindConfig::LocalV4)
            .with_server_certificate_hashes([wtransport::tls::Sha256Digest::new(cert_hash_bytes)])
            .build(),
    )
    .unwrap();
    let evil_opts = wtransport::endpoint::ConnectOptions::builder(&wt_url)
        .add_header("origin", "https://artifact.okou.app")
        .build();
    assert!(
        wt_client.connect(evil_opts).await.is_err(),
        "*.okou.app origin must be rejected"
    );

    // Positive: Valid origin + pinned hash + single-use bridgeToken -> full tunnel meta + exec.
    let bridge_token = signer.sign_bridge_token(
        &local_id.endpoint_id_hex(),
        &target_id.endpoint_id_hex(),
        &[],
        &target_addrs,
    );
    let node_ticket = signer.sign_node_ticket(
        "node-target-wt",
        Some(&target_id.endpoint_id_hex()),
        &[SCOPE_META, SCOPE_EXEC],
    );
    let good_opts = wtransport::endpoint::ConnectOptions::builder(&wt_url)
        .add_header("origin", "https://app.okou.ai")
        .build();
    let wt_conn = wt_client.connect(good_opts).await.unwrap();

    // Auth stream.
    let (mut auth_s, mut auth_r) = wt_conn.open_bi().await.unwrap().await.unwrap();
    write_json(&mut auth_s, &json!({ "bridgeToken": bridge_token }))
        .await
        .unwrap();
    let _ = auth_s.shutdown().await;
    let auth_reply: Value = read_json(&mut auth_r).await.unwrap();
    assert_eq!(auth_reply["ok"], true, "{auth_reply}");
    assert_eq!(auth_reply["path"], "direct");

    // Tunnel control stream.
    let (mut ctrl_s, mut ctrl_r) = wt_conn.open_bi().await.unwrap().await.unwrap();
    write_json(
        &mut ctrl_s,
        &Control::Hello {
            versions: [PROTOCOL_VERSION, PROTOCOL_VERSION],
            ticket: node_ticket.clone(),
            client: ClientInfo {
                kind: "cli".into(),
                version: "1.0.0".into(),
            },
        },
    )
    .await
    .unwrap();
    let welcome: Control = read_json(&mut ctrl_r).await.unwrap();
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");

    // Tunnel svc:meta stream.
    let (mut meta_s, mut meta_r) = wt_conn.open_bi().await.unwrap().await.unwrap();
    write_json(
        &mut meta_s,
        &OpenPayload {
            target: SCOPE_META.into(),
            pair_id: None,
            operation: None,
            address: None,
            reason: None,
            thread_id: None,
            thread_title: None,
        },
    )
    .await
    .unwrap();
    let opened: Control = read_json(&mut meta_r).await.unwrap();
    assert_eq!(opened, Control::Opened);
    let req = format!(
        "GET /v1/meta HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {node_ticket}\r\nConnection: close\r\n\r\n"
    );
    meta_s.write_all(req.as_bytes()).await.unwrap();
    meta_s.shutdown().await.unwrap();
    let mut meta_resp = Vec::new();
    meta_r.read_to_end(&mut meta_resp).await.unwrap();
    assert!(
        String::from_utf8_lossy(&meta_resp).contains("node-target-wt"),
        "{}",
        String::from_utf8_lossy(&meta_resp)
    );

    // Negative 3: Replaying the exact same bridgeToken must be rejected.
    let replay_opts = wtransport::endpoint::ConnectOptions::builder(&wt_url)
        .add_header("origin", "https://app.okou.ai")
        .build();
    let replay_conn = wt_client.connect(replay_opts).await.unwrap();
    let (mut rep_s, mut rep_r) = replay_conn.open_bi().await.unwrap().await.unwrap();
    write_json(&mut rep_s, &json!({ "bridgeToken": bridge_token }))
        .await
        .unwrap();
    let rep_reply: Value = read_json(&mut rep_r).await.unwrap();
    assert_eq!(rep_reply["ok"], false);
    assert_eq!(rep_reply["code"], "bridge_token_replayed");
    replay_conn.close(0u32.into(), b"verified_replay_rejected");

    wt_conn.close(0u32.into(), b"done");
    shutdown.cancel();
    bridge.shutdown().await;
    target_srv.shutdown().await;
    local_ep.close().await;
    target_ep.close().await;
}

#[tokio::test]
async fn websocket_local_bridge_ed25519_proof_9b_mux_and_security_negatives() {
    ensure_crypto_provider();
    let signer = TestSigner::new([55u8; 32], "k-ws");
    let temp = tempfile::tempdir().unwrap();

    // Target node.
    let target_id = IrohIdentity::ephemeral();
    let target_ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-target-ws".into()),
    });
    target_ctx.update_state(|s| s.endpoint_id = Some(target_id.endpoint_id_hex()));
    let target_ep = build_endpoint(
        &target_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let target_srv = spawn_server(target_ep.clone(), target_ctx.clone(), shutdown.clone());
    let target_addrs = endpoint_direct_addrs(&target_ep);

    // Local bridge.
    let local_id = IrohIdentity::ephemeral();
    let local_ep = build_endpoint(
        &local_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let bridge = LocalBridge::start(
        local_id.clone(),
        local_ep.clone(),
        signer.keys.clone(),
        BridgeConfig::default(),
        shutdown.clone(),
    )
    .await
    .unwrap();
    let ws_port = bridge.ws_port();
    let ws_url = format!("ws://127.0.0.1:{ws_port}/bridge");

    // Negative 1: Evil origin -> HTTP 403 before upgrade.
    let mut evil_origin_req = ws_url.as_str().into_client_request().unwrap();
    evil_origin_req
        .headers_mut()
        .insert("Origin", "https://evil.okou.app".parse().unwrap());
    assert!(
        tokio_tungstenite::connect_async(evil_origin_req)
            .await
            .is_err(),
        "evil origin must fail WS upgrade"
    );

    // Negative 2: Wrong Host header -> HTTP 403 before upgrade.
    let mut bad_host_req = ws_url.as_str().into_client_request().unwrap();
    bad_host_req
        .headers_mut()
        .insert("Host", format!("rebind.evil:{ws_port}").parse().unwrap());
    bad_host_req
        .headers_mut()
        .insert("Origin", "https://app.okou.ai".parse().unwrap());
    assert!(
        tokio_tungstenite::connect_async(bad_host_req)
            .await
            .is_err(),
        "DNS-rebound Host header must fail WS upgrade"
    );

    // Positive: Ed25519 challenge-response BEFORE bridgeToken, then 9-byte mux for Hello + meta.
    let mut req = ws_url.as_str().into_client_request().unwrap();
    req.headers_mut()
        .insert("Origin", "https://app.okou.ai".parse().unwrap());
    let (mut ws, _) = tokio_tungstenite::connect_async(req).await.unwrap();

    let nonce = URL_SAFE_NO_PAD.encode([0x42u8; 32]);
    ws.send(Message::Text(
        json!({ "type": "challenge", "nonce": nonce })
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let proof_msg = ws.next().await.unwrap().unwrap();
    let proof: Value = serde_json::from_str(proof_msg.to_text().unwrap()).unwrap();
    assert_eq!(proof["type"], "proof");
    assert_eq!(proof["endpointId"], local_id.endpoint_id_hex());
    assert!(verify_ws_challenge(
        &local_id.endpoint_id_hex(),
        ws_port,
        "https://app.okou.ai",
        &nonce,
        proof["signature"].as_str().unwrap(),
    ));

    let bridge_token = signer.sign_bridge_token(
        &local_id.endpoint_id_hex(),
        &target_id.endpoint_id_hex(),
        &[],
        &target_addrs,
    );
    ws.send(Message::Text(
        json!({ "type": "connect", "bridgeToken": bridge_token })
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let connected_msg = ws.next().await.unwrap().unwrap();
    let connected: Value = serde_json::from_str(connected_msg.to_text().unwrap()).unwrap();
    assert_eq!(connected["type"], "connected", "{connected}");
    assert_eq!(connected["path"], "direct");

    // Stream 1: Control Hello -> Welcome over 9-byte binary mux.
    let node_ticket = signer.sign_node_ticket(
        "node-target-ws",
        Some(&target_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    ws.send(Message::Binary(
        MuxFrame::Open { stream_id: 1 }.encode().unwrap().into(),
    ))
    .await
    .unwrap();
    let hello_json = serde_json::to_vec(&Control::Hello {
        versions: [PROTOCOL_VERSION, PROTOCOL_VERSION],
        ticket: node_ticket.clone(),
        client: ClientInfo {
            kind: "cli".into(),
            version: "1.0.0".into(),
        },
    })
    .unwrap();
    let mut hello_framed = (hello_json.len() as u32).to_be_bytes().to_vec();
    hello_framed.extend_from_slice(&hello_json);
    ws.send(Message::Binary(
        MuxFrame::Data {
            stream_id: 1,
            payload: hello_framed,
        }
        .encode()
        .unwrap()
        .into(),
    ))
    .await
    .unwrap();

    // Read Welcome frame from stream 1.
    let mut ctrl_buf = Vec::new();
    let welcome: Control = loop {
        let bin = ws.next().await.unwrap().unwrap().into_data();
        match MuxFrame::decode(&bin).unwrap() {
            MuxFrame::Data {
                stream_id: 1,
                payload,
            } => {
                ctrl_buf.extend_from_slice(&payload);
                if ctrl_buf.len() >= 4 {
                    let len = u32::from_be_bytes(ctrl_buf[..4].try_into().unwrap()) as usize;
                    if ctrl_buf.len() >= 4 + len {
                        break serde_json::from_slice(&ctrl_buf[4..4 + len]).unwrap();
                    }
                }
            }
            MuxFrame::Window { .. } => continue,
            other => panic!("unexpected frame while waiting for Welcome: {other:?}"),
        }
    };
    assert!(matches!(welcome, Control::Welcome { .. }), "{welcome:?}");

    // Stream 2: Open svc:meta -> Opened -> HTTP GET /v1/meta -> 200 OK.
    ws.send(Message::Binary(
        MuxFrame::Open { stream_id: 2 }.encode().unwrap().into(),
    ))
    .await
    .unwrap();
    let open_json = serde_json::to_vec(&OpenPayload {
        target: SCOPE_META.into(),
        pair_id: None,
        operation: None,
        address: None,
        reason: None,
        thread_id: None,
        thread_title: None,
    })
    .unwrap();
    let mut open_framed = (open_json.len() as u32).to_be_bytes().to_vec();
    open_framed.extend_from_slice(&open_json);
    ws.send(Message::Binary(
        MuxFrame::Data {
            stream_id: 2,
            payload: open_framed,
        }
        .encode()
        .unwrap()
        .into(),
    ))
    .await
    .unwrap();

    let http_req = format!(
        "GET /v1/meta HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {node_ticket}\r\nConnection: close\r\n\r\n"
    );
    ws.send(Message::Binary(
        MuxFrame::Data {
            stream_id: 2,
            payload: http_req.into_bytes(),
        }
        .encode()
        .unwrap()
        .into(),
    ))
    .await
    .unwrap();
    ws.send(Message::Binary(
        MuxFrame::Fin { stream_id: 2 }.encode().unwrap().into(),
    ))
    .await
    .unwrap();

    let mut meta_buf = Vec::new();
    loop {
        let bin = ws.next().await.unwrap().unwrap().into_data();
        match MuxFrame::decode(&bin).unwrap() {
            MuxFrame::Data {
                stream_id: 2,
                payload,
            } => meta_buf.extend_from_slice(&payload),
            MuxFrame::Fin { stream_id: 2 } => break,
            MuxFrame::Window { .. } => continue,
            other => panic!("unexpected frame on stream 2: {other:?}"),
        }
    }
    let opened_len = u32::from_be_bytes(meta_buf[..4].try_into().unwrap()) as usize;
    let opened: Control = serde_json::from_slice(&meta_buf[4..4 + opened_len]).unwrap();
    assert_eq!(opened, Control::Opened);
    let http_resp = String::from_utf8_lossy(&meta_buf[4 + opened_len..]);
    assert!(http_resp.contains("HTTP/1.1 200 OK"), "{http_resp}");
    assert!(http_resp.contains("node-target-ws"), "{http_resp}");

    // Negative 3: Replaying the same bridgeToken over WS must be rejected.
    let mut replay_req = ws_url.as_str().into_client_request().unwrap();
    replay_req
        .headers_mut()
        .insert("Origin", "https://app.okou.ai".parse().unwrap());
    let (mut ws2, _) = tokio_tungstenite::connect_async(replay_req).await.unwrap();
    ws2.send(Message::Text(
        json!({ "type": "challenge", "nonce": "nonce-2" })
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let _ = ws2.next().await.unwrap().unwrap();
    ws2.send(Message::Text(
        json!({ "type": "connect", "bridgeToken": bridge_token })
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let err_msg = ws2.next().await.unwrap().unwrap();
    let err_json: Value = serde_json::from_str(err_msg.to_text().unwrap()).unwrap();
    assert_eq!(err_json["type"], "error");
    assert_eq!(err_json["code"], "bridge_token_replayed");

    let _ = ws.close(None).await;
    shutdown.cancel();
    bridge.shutdown().await;
    target_srv.shutdown().await;
    local_ep.close().await;
    target_ep.close().await;
}

#[tokio::test]
async fn desktop_node_defaults_v3_off_and_emits_iroh_transport_when_enabled() {
    ensure_crypto_provider();
    let signer = TestSigner::new([66u8; 32], "k-desk");
    let temp = tempfile::tempdir().unwrap();
    let keys_path = temp.path().join("keys.json");
    let pub_b64 = URL_SAFE_NO_PAD.encode(signer.pair.public_key().as_ref());
    std::fs::write(
        &keys_path,
        json!({ "keys": [{ "kid": "k-desk", "publicKey": pub_b64 }] }).to_string(),
    )
    .unwrap();

    // 1. Default `okou-node desktop` must NOT enable Tunnel v3.
    let mut default_child = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.0.0-test",
            "--dev-node-id",
            "desktop-default-off",
            "--dev-ticket-keys",
            keys_path.to_str().unwrap(),
        ])
        .env("HOME", temp.path())
        .env_remove("OKOU_TUNNEL_V3")
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .unwrap();
    let mut default_lines = tokio::io::BufReader::new(default_child.stdout.take().unwrap()).lines();
    let default_ready_line =
        tokio::time::timeout(Duration::from_secs(5), default_lines.next_line())
            .await
            .unwrap()
            .unwrap()
            .unwrap();
    let default_ready: Value = serde_json::from_str(&default_ready_line).unwrap();
    assert_eq!(default_ready["type"], "ready");
    assert!(
        default_ready.get("tunnelV3").is_none(),
        "default desktop node must not advertise tunnelV3: {default_ready}"
    );
    drop(default_child.stdin.take());
    let _ = tokio::time::timeout(Duration::from_secs(5), default_child.wait()).await;

    // 2. Opt-in `okou-node desktop --enable-tunnel-v3` binds iroh + LocalBridge and serves svc:meta.
    let mut v3_child = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.0.0-test",
            "--enable-tunnel-v3",
            "--dev-node-id",
            "desktop-v3-on",
            "--dev-ticket-keys",
            keys_path.to_str().unwrap(),
        ])
        .env("HOME", temp.path())
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .unwrap();
    let mut v3_stdin = v3_child.stdin.take().unwrap();
    let mut v3_lines = tokio::io::BufReader::new(v3_child.stdout.take().unwrap()).lines();

    let v3_ready_line = tokio::time::timeout(Duration::from_secs(10), v3_lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    let v3_ready: Value = serde_json::from_str(&v3_ready_line).unwrap();
    assert_eq!(v3_ready["type"], "ready");
    assert_eq!(v3_ready["tunnelV3"], true);
    let endpoint_id_hex = v3_ready["endpointId"].as_str().unwrap().to_string();

    // Send Configure with installationId -> node emits signed irohTransport with localBridge.
    let configure = json!({
        "type": "configure",
        "hostId": "desktop-v3-on",
        "installationId": "install-desktop-v3",
        "workspaces": [],
        "nativeScreen": false,
        "permissions": { "accessibility": false, "screenRecording": false }
    });
    v3_stdin
        .write_all(format!("{configure}\n").as_bytes())
        .await
        .unwrap();
    v3_stdin.flush().await.unwrap();

    let transport_line = tokio::time::timeout(Duration::from_secs(5), v3_lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    let transport_msg: Value = serde_json::from_str(&transport_line).unwrap();
    assert_eq!(transport_msg["type"], "irohTransport");
    let transport = &transport_msg["irohTransport"];
    assert_eq!(transport["endpointId"], endpoint_id_hex);
    assert!(transport["localBridge"]["wsPort"].as_u64().unwrap() > 0);
    assert!(transport["localBridge"]["wtPort"].as_u64().unwrap() > 0);

    // Dial the desktop embedded node directly over native iroh QUIC and fetch /v1/meta.
    let direct_addrs: Vec<String> = transport["directAddrs"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|v| v.as_str().map(str::to_string))
        .collect();
    let target_id: iroh::EndpointId = endpoint_id_hex.parse().unwrap();
    let client_id = IrohIdentity::ephemeral();
    let client_ep = build_endpoint(
        &client_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let addr = build_endpoint_addr(target_id, &[], &direct_addrs).unwrap();
    let ticket = signer.sign_node_ticket("desktop-v3-on", Some(&endpoint_id_hex), &[SCOPE_META]);
    let session = IrohSession::connect(&client_ep, addr, &ticket, "web")
        .await
        .unwrap();
    let (status, body) = session
        .http_request("svc:meta", "GET", "/v1/meta", &ticket, None, None)
        .await
        .unwrap();
    assert_eq!(status, 200);
    let meta: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(meta["kind"], "desktop");
    assert_eq!(meta["nodeId"], "desktop-v3-on");

    session.close();
    client_ep.close().await;

    // Request an on-demand proof refresh and verify fresh proofTimestamp emission.
    let initial_ts = transport["proofTimestamp"].as_u64().unwrap();
    v3_stdin
        .write_all(b"{\"type\":\"refreshIrohTransport\"}\n")
        .await
        .unwrap();
    v3_stdin.flush().await.unwrap();
    let refreshed_line = tokio::time::timeout(Duration::from_secs(5), v3_lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    let refreshed_msg: Value = serde_json::from_str(&refreshed_line).unwrap();
    assert_eq!(refreshed_msg["type"], "irohTransport");
    let refreshed_ts = refreshed_msg["irohTransport"]["proofTimestamp"]
        .as_u64()
        .unwrap();
    assert!(refreshed_ts >= initial_ts);

    // Deliver a local loopback relay dynamically via Configure.irohRelays and verify
    // desktop activates the relay and re-emits irohTransport with relayUrls populated.
    #[cfg(feature = "dev-relay")]
    {
        let local_relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
            .await
            .unwrap();
        let relay_cfg = serde_json::json!({
            "type": "configure",
            "hostId": "desktop-v3-on",
            "installationId": "install-desktop-v3",
            "workspaces": [],
            "permissions": { "accessibility": false, "screenRecording": false },
            "nativeScreen": false,
            "irohRelays": [local_relay.url()],
        });
        v3_stdin
            .write_all(format!("{relay_cfg}\n").as_bytes())
            .await
            .unwrap();
        v3_stdin.flush().await.unwrap();
        let relay_transport_line =
            tokio::time::timeout(Duration::from_secs(10), v3_lines.next_line())
                .await
                .unwrap()
                .unwrap()
                .unwrap();
        let relay_transport_msg: Value = serde_json::from_str(&relay_transport_line).unwrap();
        assert_eq!(relay_transport_msg["type"], "irohTransport");
        let advertised_relays: Vec<String> = relay_transport_msg["irohTransport"]["relayUrls"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|v| v.as_str().map(str::to_string))
            .collect();
        assert_eq!(advertised_relays, vec![local_relay.url().to_string()]);
        let _ = local_relay.shutdown().await;
    }

    drop(v3_stdin);
    let _ = tokio::time::timeout(Duration::from_secs(5), v3_child.wait()).await;
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn endpoint_dynamically_activates_api_delivered_relay_without_restart() {
    ensure_crypto_provider();
    let signer = TestSigner::new([88u8; 32], "k-dyn-relay");
    let temp = tempfile::tempdir().unwrap();
    let relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
        .await
        .unwrap();

    // Host starts with NO local relay URLs (default empty), then dynamically applies
    // API-delivered relay URL via `apply_relay_urls`.
    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-dyn-relay".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));
    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let applied = apply_relay_urls(&server_ep, &[relay.url().to_string()])
        .await
        .unwrap();
    assert_eq!(applied, vec![relay.url().to_string()]);
    tokio::time::timeout(Duration::from_secs(5), server_ep.online())
        .await
        .expect("server endpoint must connect to dynamically inserted relay");

    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());

    // Relay-only client dials the host strictly via the dynamically attached relay (no direct addrs!).
    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay.url().to_string()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(5), client_ep.online())
        .await
        .expect("relay-only client must come online");
    let addr = build_endpoint_addr(server_ep.id(), &[relay.url().to_string()], &[]).unwrap();
    let ticket = signer.sign_node_ticket(
        "node-dyn-relay",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    let session = IrohSession::connect(&client_ep, addr, &ticket, "web")
        .await
        .unwrap();
    let (status, _) = session
        .http_request("svc:meta", "GET", "/v1/meta", &ticket, None, None)
        .await
        .unwrap();
    assert_eq!(status, 200);

    session.close();
    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
    let _ = relay.shutdown().await;
}

#[tokio::test]
async fn iroh_v3_forwards_tcp_over_native_quic_stream() {
    ensure_crypto_provider();
    let signer = TestSigner::new([77u8; 32], "k-tcp");
    let temp = tempfile::tempdir().unwrap();

    // Start a local loopback TCP echo server.
    let echo_listener = tokio::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .await
        .unwrap();
    let echo_port = echo_listener.local_addr().unwrap().port();
    let echo_task = tokio::spawn(async move {
        if let Ok((mut sock, _)) = echo_listener.accept().await {
            let mut buf = [0u8; 64];
            if let Ok(n) = sock.read(&mut buf).await {
                let _ = sock.write_all(&buf[..n]).await;
            }
        }
    });

    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-tcp-v3".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));
    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await;
    drop(server_ep);
    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let addr =
        build_endpoint_addr(server_ep.id(), &[], &endpoint_direct_addrs(&server_ep)).unwrap();
    let ticket =
        signer.sign_node_ticket("node-tcp-v3", Some(&server_id.endpoint_id_hex()), &["tcp"]);
    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
        .await
        .unwrap();
    let mut tcp_stream = session
        .open_target(&OpenPayload {
            target: format!("tcp://127.0.0.1:{echo_port}"),
            pair_id: None,
            operation: None,
            address: None,
            reason: None,
            thread_id: None,
            thread_title: None,
        })
        .await
        .unwrap();
    tcp_stream.write_all(b"ping-over-iroh-quic").await.unwrap();
    let mut echoed = [0u8; 19];
    tcp_stream.read_exact(&mut echoed).await.unwrap();
    assert_eq!(&echoed, b"ping-over-iroh-quic");

    session.close();
    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
    let _ = echo_task.await;
}

/// Real `iroh 1.7.0` interop test against an externally hosted `iroh-relay`
/// (used by `turbo/apps/pipe-worker/scripts/interop-iroh-test.mjs` to prove
/// real `iroh::Endpoint` <-> Cloudflare `pipe-worker` v3 relay compatibility).
#[cfg(feature = "dev-relay")]
#[tokio::test]
#[ignore = "requires OKOU_TEST_EXTERNAL_IROH_RELAY_URL and OKOU_TEST_ADMITTED_SERVER_SEED_HEX"]
async fn external_iroh_relay_interop_meta_exec_fs_and_unauthorized_rejection() {
    use aws_lc_rs::digest::{SHA256, digest};

    ensure_crypto_provider();
    let relay_url = std::env::var("OKOU_TEST_EXTERNAL_IROH_RELAY_URL")
        .expect("OKOU_TEST_EXTERNAL_IROH_RELAY_URL must be set");
    let seed_hex = std::env::var("OKOU_TEST_ADMITTED_SERVER_SEED_HEX")
        .expect("OKOU_TEST_ADMITTED_SERVER_SEED_HEX must be set");
    assert_eq!(seed_hex.len(), 64, "seed must be 64 hex chars");
    let mut seed = [0u8; 32];
    for (i, slot) in seed.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&seed_hex[i * 2..i * 2 + 2], 16).unwrap();
    }

    let signer = TestSigner::new([77u8; 32], "k-cf-relay");
    let temp = tempfile::tempdir().unwrap();
    let payload: Vec<u8> = (0..(512 * 1024))
        .map(|i| ((i * 31 + 7) % 251) as u8)
        .collect();
    let expected_sha = digest(&SHA256, &payload);
    let test_file = temp.path().join("interop.bin");
    std::fs::write(&test_file, &payload).unwrap();

    let server_id = IrohIdentity::from_bytes(seed);
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-cf-interop".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(10), server_ep.online())
        .await
        .expect("admitted server endpoint should connect to pipe-worker /relay");
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(10), client_ep.online())
        .await
        .expect("ephemeral client endpoint should connect to pipe-worker /relay");

    let ticket = signer.sign_node_ticket(
        "node-cf-interop",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META, SCOPE_FS, SCOPE_EXEC],
    );
    let addr = build_endpoint_addr(
        server_id.endpoint_id(),
        std::slice::from_ref(&relay_url),
        &[],
    )
    .unwrap();

    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
        .await
        .expect("real iroh 1.7.0 session should establish through pipe-worker /relay");
    let path_info = session.path_info();
    assert_eq!(path_info.transport_path, "relay", "{path_info:?}");
    assert!(!path_info.is_direct, "{path_info:?}");

    // 1. svc:meta
    let (meta_status, meta_body) = session
        .http_request(SCOPE_META, "GET", "/v1/meta", &ticket, None, None)
        .await
        .unwrap();
    assert_eq!(meta_status, 200);
    let meta_json: Value = serde_json::from_slice(&meta_body).unwrap();
    assert_eq!(meta_json["nodeId"], "node-cf-interop");

    // 2. svc:exec
    let exec_out = session
        .exec_script(&ticket, "printf 'okou-cf-iroh-relay-ok'")
        .await
        .unwrap();
    assert_eq!(exec_out.exit_code, Some(0), "{exec_out:?}");
    assert_eq!(exec_out.stdout, "okou-cf-iroh-relay-ok");

    // 3. svc:fs 512 KiB SHA-256 verification
    let encoded_path: String =
        url::form_urlencoded::byte_serialize(test_file.to_string_lossy().as_bytes()).collect();
    let (fs_status, fs_body) = session
        .http_request(
            SCOPE_FS,
            "GET",
            &format!("/v1/fs/read?path={encoded_path}"),
            &ticket,
            None,
            None,
        )
        .await
        .unwrap();
    assert_eq!(fs_status, 200);
    assert_eq!(fs_body.len(), payload.len());
    assert_eq!(digest(&SHA256, &fs_body).as_ref(), expected_sha.as_ref());

    // 4. Negative check: two non-admitted endpoints MUST NOT be able to connect through the relay.
    let rogue_server_id = IrohIdentity::ephemeral();
    let rogue_ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-rogue".into()),
    });
    rogue_ctx.update_state(|s| s.endpoint_id = Some(rogue_server_id.endpoint_id_hex()));
    let rogue_server_ep = build_endpoint(
        &rogue_server_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let rogue_shutdown = CancellationToken::new();
    let rogue_server = spawn_server(rogue_server_ep.clone(), rogue_ctx, rogue_shutdown.clone());

    let rogue_client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let rogue_ticket = signer.sign_node_ticket(
        "node-rogue",
        Some(&rogue_server_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    let rogue_addr = build_endpoint_addr(rogue_server_id.endpoint_id(), &[relay_url], &[]).unwrap();
    let rogue_attempt = tokio::time::timeout(
        Duration::from_secs(3),
        IrohSession::connect(&rogue_client_ep, rogue_addr, &rogue_ticket, "cli"),
    )
    .await;
    assert!(
        rogue_attempt.is_err() || rogue_attempt.unwrap().is_err(),
        "two non-admitted endpoints must NOT relay traffic through pipe-worker"
    );

    rogue_shutdown.cancel();
    rogue_server.shutdown().await;
    rogue_client_ep.close().await;
    rogue_server_ep.close().await;

    session.close();
    shutdown.cancel();
    server.shutdown().await;
    client_ep.close().await;
    server_ep.close().await;
}
