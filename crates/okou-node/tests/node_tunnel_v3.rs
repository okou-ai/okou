//! End-to-end integration tests for Okou Tunnel v3:
//! - Native `iroh` QUIC direct multi-stream (`meta`, `fs`, `exec`, revocation, `eid` enforcement)
//! - Forced loopback standard `iroh-relay` + TCP tap proving `relayedBytes > 0` and `markerHits == 0`
//! - 1-RTT pipelined stream open and token-expiry recovery

mod transfer;

use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};
use tokio_util::sync::CancellationToken;

use okou_node::directories::DirectoryBrowser;
use okou_node::node::context::{NodeContext, NodeContextOptions, NodeKind};
use okou_node::node::frame::OpenPayload;
use okou_node::node::iroh::client::IrohSession;
use okou_node::node::iroh::endpoint::{
    IrohEndpointConfig, build_endpoint, build_endpoint_addr, endpoint_direct_addrs,
    wait_relay_online,
};
#[cfg(feature = "dev-relay")]
use okou_node::node::iroh::endpoint::{
    apply_relay_urls, is_home_relay_connected, wait_relay_auth_failure,
};
use okou_node::node::iroh::identity::IrohIdentity;
#[cfg(feature = "dev-relay")]
use okou_node::node::iroh::relay_server::LocalIrohRelay;
use okou_node::node::iroh::server::spawn_server;
use okou_node::node::ticket::{
    SCOPE_EXEC, SCOPE_FS, SCOPE_META, TICKET_TYPE, TicketKeys, now_unix,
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
        self.sign_expiring_ticket(node_id, endpoint_id, scopes, now_unix() + 300)
    }

    fn sign_expiring_ticket(
        &self,
        node_id: &str,
        endpoint_id: Option<&str>,
        scopes: &[&str],
        exp: u64,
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
            "scope": [if scopes == ["tcp"] { "svc:network" } else { "svc:control" }],
            "operations": scopes.iter().map(|s| s.trim_start_matches("svc:")).collect::<Vec<_>>(),
            "exp": exp,
            "jti": uuid::Uuid::new_v4().to_string(),
        });
        if let Some(eid) = endpoint_id
            && let Some(map) = payload.as_object_mut()
        {
            map.insert("eid".to_string(), json!(eid));
        }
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
async fn embedded_host_ends_events_when_initial_presence_authentication_fails() {
    use okou_node::node::embedded::{Event, Handlers, Host};

    ensure_crypto_provider();
    let mut host = Host::start(
        IrohIdentity::ephemeral(),
        "node".into(),
        "channel".into(),
        TicketKeys::from_static(HashMap::new()),
        IrohEndpointConfig {
            bind_addr: Some("127.0.0.1:0".parse().unwrap()),
            ..Default::default()
        },
        Handlers::default(),
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(5), async {
        let mut requested = false;
        while let Some(event) = host.next_event().await {
            match event {
                Event::RealtimeToken(reply) => {
                    requested = true;
                    drop(reply);
                }
                Event::AddressChanged | Event::Offline => {}
                _ => panic!("unexpected event without a presence token"),
            }
        }
        assert!(requested);
        assert!(host.next_event().await.is_none());
        host.shutdown().await;
    })
    .await
    .unwrap();
}

#[cfg(feature = "dev-relay")]
async fn rejecting_relay() -> httpmock::MockServer {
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
    relay
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn embedded_host_registers_before_binding_and_remains_relay_only_on_refresh() {
    use okou_node::node::embedded::{Event, Handlers, Host};
    use okou_node::node::iroh::identity::verify_endpoint_proof;

    ensure_crypto_provider();
    let id = IrohIdentity::ephemeral();
    let proof = id.registration("install");
    assert!(proof.direct_addrs.is_empty() && proof.relay_urls.is_empty());
    assert!(verify_endpoint_proof(
        &proof.endpoint_id,
        "install",
        proof.proof_timestamp,
        &proof.endpoint_proof,
    ));

    let expired = rejecting_relay().await;
    let mut host = Host::start(
        id,
        "node".into(),
        "channel".into(),
        TicketKeys::from_static(HashMap::new()),
        IrohEndpointConfig {
            relay_only: true,
            relay_urls: vec![expired.base_url()],
            relay_auth_token: Some("okr1.expired".into()),
            ..Default::default()
        },
        Handlers::default(),
    )
    .await
    .unwrap();
    let wait = Duration::from_secs(5);
    // Hold the app's token request open. Transport events must still progress.
    let mut token = None;
    let mut refresh = false;
    tokio::time::timeout(wait, async {
        while token.is_none() || !refresh {
            match host.next_event().await.unwrap() {
                Event::RefreshCredentials => refresh = true,
                Event::RealtimeToken(reply) => token = Some(reply),
                Event::AddressChanged => {}
                _ => panic!("unexpected event before presence authentication"),
            }
        }
    })
    .await
    .unwrap();
    let relay = LocalIrohRelay::spawn("127.0.0.1:0".parse().unwrap(), None)
        .await
        .unwrap();
    assert!(
        host.configure_relays(&[relay.url()], Some("okr1.fresh".into()), wait)
            .await
            .unwrap()
    );
    let updated = host.registration("install").await;
    assert_eq!(updated.endpoint_id, proof.endpoint_id);
    assert_eq!(updated.relay_urls, [relay.url()]);
    assert!(updated.direct_addrs.is_empty());
    // The registration lists configured relays even if they never connect.
    // A V3 rejection proves the replacement listener answered before presence.
    let addr = build_endpoint_addr(
        updated.endpoint_id.parse().unwrap(),
        &updated.relay_urls,
        &updated.direct_addrs,
    )
    .unwrap();
    let dialer = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_only: true,
            relay_urls: updated.relay_urls,
            ..Default::default()
        },
    )
    .await
    .unwrap();
    assert!(wait_relay_online(&dialer, wait).await);
    let Err(reason) = IrohSession::connect(&dialer, addr, "invalid", "cli").await else {
        panic!("accepted an invalid ticket");
    };
    assert!(reason.contains("ticket_invalid"), "{reason}");
    let token = token.unwrap();
    assert!(!token.is_closed());
    tokio::time::timeout(wait, host.shutdown()).await.unwrap();
    assert!(token.is_closed());
    dialer.close().await;
    relay.shutdown().await;
}

#[cfg(unix)]
#[tokio::test]
async fn mux_reports_live_network_only_after_ready_and_stops_at_stdin_eof() {
    use std::process::Stdio;

    ensure_crypto_provider();
    let identity = IrohIdentity::ephemeral();
    let receiver = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            accept_inbound: true,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            ..Default::default()
        },
    )
    .await
    .unwrap();
    let mut mux = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args(["iroh", "mux", "--watch-network", "--endpoint-id"])
        .arg(identity.endpoint_id_hex())
        .arg("--direct-addr")
        .arg(endpoint_direct_addrs(&receiver).await.first().unwrap())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    tokio::time::timeout(Duration::from_secs(15), async {
        let _connection = receiver.accept().await.unwrap().await.unwrap();
        let mut lines = tokio::io::BufReader::new(mux.stdout.take().unwrap()).lines();
        let ready: Value =
            serde_json::from_str(&lines.next_line().await.unwrap().unwrap()).unwrap();
        assert_eq!(ready["type"], "ready");
        for _ in 0..2 {
            let stats: Value =
                serde_json::from_str(&lines.next_line().await.unwrap().unwrap()).unwrap();
            assert_eq!(stats["direct"], true);
            assert!(stats["rttMs"].is_number());
            assert!(stats.get("remoteAddr").is_none());
        }
        drop(mux.stdin.take());
        assert!(mux.wait().await.unwrap().success());
    })
    .await
    .unwrap();
    receiver.close().await;
}

#[tokio::test]
async fn unread_streams_share_a_bounded_tunnel_receive_window() {
    use bytes::Bytes;
    use futures_util::FutureExt;
    use iroh::endpoint::{QuicTransportConfig, presets};
    use okou_node::node::iroh::TUNNEL_V3_ALPN;

    ensure_crypto_provider();
    let loopback = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
    let receiver = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            accept_inbound: true,
            bind_addr: Some(loopback),
            ..Default::default()
        },
    )
    .await
    .unwrap();
    // Give the test peer more send credit than the receiver can advertise.
    let sender = iroh::Endpoint::builder(presets::Minimal)
        .clear_ip_transports()
        .bind_addr(loopback)
        .unwrap()
        .transport_config(
            QuicTransportConfig::builder()
                .send_window(80 * 1024 * 1024)
                .build(),
        )
        .bind()
        .await
        .unwrap();
    let addr =
        build_endpoint_addr(receiver.id(), &[], &endpoint_direct_addrs(&receiver).await).unwrap();
    let connect = async { sender.connect(addr, TUNNEL_V3_ALPN).await.unwrap() };
    let accept = async { receiver.accept().await.unwrap().await.unwrap() };
    let (conn, incoming) = tokio::join!(connect, accept);
    // Leave the receiver unread so the peer cannot replenish its initial credit.
    let chunk = Bytes::from(vec![0; 16 * 1024 * 1024]);
    let mut streams = Vec::new();
    for _ in 0..4 {
        let (mut tx, rx) = conn.open_bi().await.unwrap();
        tx.write_chunk(chunk.clone())
            .now_or_never()
            .expect("each stream should admit 16 MiB")
            .unwrap();
        assert!(tx.write(&[1]).now_or_never().is_none());
        streams.push((tx, rx));
    }
    let (mut fifth, _rx) = conn.open_bi().await.unwrap();
    assert!(fifth.write(&[1]).now_or_never().is_none());
    incoming.close(0u32.into(), b"done");
    sender.close().await;
    receiver.close().await;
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
            relay_auth_token: None,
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
            relay_auth_token: None,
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
        &endpoint_direct_addrs(&server_ep).await,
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

    // A diagnostic run must not report a digest of the HTTP error payload.
    let missing = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "iroh",
            "dial",
            "--endpoint-id",
            &server_id.endpoint_id_hex(),
            "--ticket",
            &ticket,
        ])
        .arg("--direct-addr")
        .arg(endpoint_direct_addrs(&server_ep).await.first().unwrap())
        .arg("--read-file")
        .arg(temp.path().join("missing.bin"))
        .output()
        .await
        .unwrap();
    assert!(!missing.status.success());
    assert!(
        String::from_utf8_lossy(&missing.stderr).contains("HTTP 404"),
        "{missing:?}"
    );

    // Concurrent 1 MiB file read + meta + exec on independent QUIC streams.
    let encoded_path: String =
        url::form_urlencoded::byte_serialize(big_file.to_string_lossy().as_bytes()).collect();
    let fs_path = format!("/v1/fs/read?path={encoded_path}");

    let (meta_res, fs_res, exec_res) = tokio::join!(
        session.http_request(SCOPE_META, "GET", "/v1/meta", None, None),
        session.http_request(SCOPE_FS, "GET", &fs_path, None, None),
        session.exec_script("echo iroh-v3-ok"),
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

    // The child produces output before consuming its input. Queue more than the
    // exec stdin budget while the two QUIC halves flow independently.
    tokio::time::timeout(Duration::from_secs(15), async {
        use okou_node::node::exec_codec::{self, Decoder};
        let mut stream = session.open_target(&OpenPayload {
            target: "svc:control".into(), authorization: None, operation: Some("exec".into()),
            address: None, reason: None, thread_id: None, thread_title: None,
        }).await.unwrap();
        let body = json!({"argv":["sh","-c","head -c 2097152 /dev/zero; wc -c"]}).to_string();
        let req = format!("POST /v1/exec HTTP/1.1\r\nHost: node\r\nConnection: Upgrade\r\nUpgrade: okou-exec/1\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}", body.len());
        stream.write_all(req.as_bytes()).await.unwrap();
        let (recv,send) = stream.into_inner();
        let mut reader = tokio::io::BufReader::new(recv);
        let mut line = String::new();
        reader.read_line(&mut line).await.unwrap();
        assert!(line.starts_with("HTTP/1.1 101"),"{line}");
        while line != "\r\n" {
            line.clear();
            assert_ne!(reader.read_line(&mut line).await.unwrap(),0);
        }
        let mut send = send;
        let input = exec_codec::encode(exec_codec::STDIN,&vec![7;65536]);
        for _ in 0..64 { send.write_all(&input).await.unwrap(); }
        send.write_all(&exec_codec::encode(exec_codec::STDIN_EOF,&[])).await.unwrap();
        let mut decoder = Decoder::default();
        let mut stdout = Vec::new();
        let mut buf = vec![0;65536];
        loop {
            let n = reader.read(&mut buf).await.unwrap();
            if n==0 { break; }
            decoder.push(&buf[..n]);
            while let Some((kind, payload))=decoder.next_message().unwrap(){
                if kind == exec_codec::STDOUT { stdout.extend_from_slice(&payload); }
            }
        }
        assert_eq!(std::str::from_utf8(&stdout[2097152..]).unwrap().trim(),"4194304");
    }).await.expect("QUIC exec must resume when the child drains stdin");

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
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());
    let direct_addrs = endpoint_direct_addrs(&server_ep).await;

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();

    for (versions, expected) in [
        ([2, 2], None),
        ([2, 3], Some(3)),
        ([3, 3], Some(3)),
        ([4, 4], None),
        ([3, 2], None),
    ] {
        use okou_node::node::frame::{read_json, write_json};
        use okou_node::node::iroh::TUNNEL_V3_ALPN;
        let conn = client_ep
            .connect(server_ep.addr(), TUNNEL_V3_ALPN)
            .await
            .unwrap();
        let (send, recv) = conn.open_bi().await.unwrap();
        let mut stream = tokio::io::join(recv, send);
        let ticket = signer.sign_node_ticket(
            "node-sec",
            Some(&server_id.endpoint_id_hex()),
            &[SCOPE_META],
        );
        write_json(
            &mut stream,
            &json!({
                "type": "hello", "versions": versions, "ticket": ticket,
                "client":{"kind":"cli","version":"test"}
            }),
        )
        .await
        .unwrap();
        let reply = tokio::time::timeout(Duration::from_secs(5), read_json::<Value>(&mut stream))
            .await
            .unwrap()
            .unwrap();
        if let Some(version) = expected {
            assert_eq!(reply["type"], "welcome");
            assert_eq!(reply["version"], version);
            assert_eq!(reply["endpointId"], server_id.endpoint_id_hex());
        } else {
            assert_eq!(reply["code"], "unsupported_version");
        }
    }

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
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    assert!(
        wait_relay_online(&server_ep, Duration::from_secs(5)).await,
        "server endpoint should connect to local relay"
    );
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(
        wait_relay_online(&client_ep, Duration::from_secs(5)).await,
        "client endpoint should connect to local relay"
    );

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
        .exec_script(&format!("echo {tap_probe}"))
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
async fn desktop_node_fetches_ticket_keys_from_its_host() -> Result<(), Box<dyn std::error::Error>>
{
    use tokio::time::timeout;

    ensure_crypto_provider();
    let home = tempfile::tempdir()?;
    let mut node = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.0.0-test",
            "--host-ticket-keys",
        ])
        .env("HOME", home.path())
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let mut input = node.stdin.take().ok_or("missing node stdin")?;
    let mut lines =
        tokio::io::BufReader::new(node.stdout.take().ok_or("missing node stdout")?).lines();
    let mut receive = async || -> Result<Value, Box<dyn std::error::Error>> {
        let line = timeout(Duration::from_secs(10), lines.next_line())
            .await??
            .ok_or("node exited")?;
        Ok(serde_json::from_str(&line)?)
    };
    let ready = receive().await?;
    assert_eq!(ready.get("type"), Some(&json!("ready")));
    let id = ready
        .get("endpointId")
        .and_then(Value::as_str)
        .ok_or("missing endpoint")?;
    let config = json!({
        "type": "configure", "hostId": "desktop", "installationId": "test-installation", "workspaces": [],
        "permissions": {"accessibility": false, "screenRecording": false}
    });
    input.write_all(format!("{config}\n").as_bytes()).await?;
    let transport = receive().await?;
    let direct: Vec<String> = serde_json::from_value(
        transport
            .pointer("/irohTransport/directAddrs")
            .ok_or("missing addresses")?
            .clone(),
    )?;
    let addr = build_endpoint_addr(id.parse()?, &[], &direct)?;
    let client = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            ..Default::default()
        },
    )
    .await?;
    let signer = TestSigner::new([66u8; 32], "k-desk");
    let keys = json!({"keys": [{"kid": signer.kid, "publicKey": URL_SAFE_NO_PAD.encode(signer.pair.public_key().as_ref())}]});
    let ticket = signer.sign_node_ticket("desktop", Some(id), &[SCOPE_META]);
    // A failed refresh rejects the connection, without caching the failure.
    for (failed, body) in [(true, Value::Null), (false, keys)] {
        let connect = IrohSession::connect(&client, addr.clone(), &ticket, "web");
        let respond = async {
            let request = receive().await?;
            assert_eq!(request.get("type"), Some(&json!("v3Request")));
            assert_eq!(request.get("route"), Some(&json!("ticket-keys")));
            let request_id = request.get("id").ok_or("missing request id")?;
            // An unrelated response must not consume the pending key refresh.
            for (id, body) in [
                (json!(uuid::Uuid::new_v4()), Value::Null),
                (request_id.clone(), body),
            ] {
                let reply = json!({"type":"v3Response","id":id,"body":body});
                input.write_all(format!("{reply}\n").as_bytes()).await?;
            }
            input.flush().await?;
            Ok::<(), Box<dyn std::error::Error>>(())
        };
        let (session, response) = tokio::join!(connect, respond);
        response?;
        if failed {
            let error = session
                .err()
                .ok_or("accepted a connection without ticket keys")?;
            assert!(error.contains("ticket_invalid"), "{error}");
        } else {
            let session = session?;
            let (status, data) = session
                .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
                .await?;
            assert_eq!(status, 200);
            let meta: Value = serde_json::from_slice(&data)?;
            assert_eq!(meta.get("nodeId"), Some(&json!("desktop")));
            session.close();
        }
    }
    client.close().await;
    drop(input);
    assert!(
        timeout(Duration::from_secs(10), node.wait())
            .await??
            .success()
    );
    Ok(())
}

#[tokio::test]
async fn desktop_node_emits_iroh_transport() {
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

    // Default `okou-node desktop` binds native iroh without any flag or env var and serves svc:meta.
    let mut v3_child = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
        .args([
            "desktop",
            "--app-version",
            "1.0.0-test",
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
    assert_eq!(v3_ready["tunnelV3Version"], 3);
    let endpoint_id_hex = v3_ready["endpointId"].as_str().unwrap().to_string();

    // Send Configure with installationId -> node emits signed irohTransport.
    let configure = json!({
        "type": "configure",
        "hostId": "desktop-v3-on",
        "installationId": "install-desktop-v3",
        "workspaces": [{"id": "project", "path": "/tmp/project"}],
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
            relay_auth_token: None,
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
        .http_request("svc:meta", "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(status, 200);
    let meta: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(meta["kind"], "desktop");
    assert_eq!(meta["nodeId"], "desktop-v3-on");
    assert_eq!(meta["workspaces"], configure["workspaces"]);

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
        let alternate = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
            .await
            .unwrap();
        let mut send_relays = async |urls: &[String]| {
            let mut cfg = configure.clone();
            cfg["irohRelays"] = json!(urls);
            v3_stdin
                .write_all(format!("{cfg}\n").as_bytes())
                .await
                .unwrap();
            v3_stdin.flush().await.unwrap();
        };
        let mut wait_for_relays = async |urls: &[String]| {
            tokio::time::timeout(Duration::from_secs(10), async {
                loop {
                    let line = v3_lines.next_line().await.unwrap().unwrap();
                    let msg: Value = serde_json::from_str(&line).unwrap();
                    assert_eq!(msg["type"], "irohTransport");
                    let advertised: Vec<String> =
                        serde_json::from_value(msg["irohTransport"]["relayUrls"].clone()).unwrap();
                    if advertised.len() == urls.len()
                        && urls.iter().all(|url| advertised.contains(url))
                    {
                        break advertised;
                    }
                }
            })
            .await
            .expect("desktop must publish the configured relays")
        };
        let both = [local_relay.url(), alternate.url()];
        send_relays(&both).await;
        let initial = wait_for_relays(&both).await;

        // Split a real HTTP request across reordering, removing the home relay and
        // adding it back. Rebinding with the same endpoint ID still breaks the stream.
        assert!(session.path_info().is_direct);
        let mut stream = session
            .open_target(&OpenPayload {
                target: "svc:control".into(),
                authorization: None,
                operation: Some("meta".into()),
                address: None,
                reason: None,
                thread_id: None,
                thread_title: None,
            })
            .await
            .unwrap();
        stream
            .write_all(b"GET /v1/meta HTTP/1.1\r\nHost: node\r\n")
            .await
            .unwrap();
        send_relays(&[alternate.url(), local_relay.url()]).await;
        let remaining = [initial[1].clone()];
        send_relays(&remaining).await;
        wait_for_relays(&remaining).await;
        send_relays(&both).await;
        let advertised_relays = wait_for_relays(&both).await;
        stream
            .write_all(b"Connection: close\r\n\r\n")
            .await
            .unwrap();
        stream.shutdown().await.unwrap();
        let mut response = Vec::new();
        stream.read_to_end(&mut response).await.unwrap();
        assert!(response.starts_with(b"HTTP/1.1 200 OK"));

        let (active, standby) = if advertised_relays[0] == local_relay.url() {
            (local_relay, alternate)
        } else {
            (alternate, local_relay)
        };
        assert_eq!(advertised_relays, [active.url(), standby.url()]);
        // No Configure, token refresh or direct route.
        let _ = active.shutdown().await;
        let switched = tokio::time::timeout(Duration::from_secs(35), async {
            loop {
                let line = v3_lines.next_line().await.unwrap().unwrap();
                let msg: Value = serde_json::from_str(&line).unwrap();
                if msg["irohTransport"]["relayUrls"][0] == standby.url() {
                    break msg;
                }
            }
        })
        .await
        .expect("desktop must report a new home relay");
        assert_eq!(switched["irohTransport"]["endpointId"], endpoint_id_hex);
        let urls = vec![standby.url()];
        let dialer = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                relay_urls: urls.clone(),
                relay_only: true,
                ..Default::default()
            },
        )
        .await
        .unwrap();
        let addr = build_endpoint_addr(target_id, &urls, &[]).unwrap();
        let ticket =
            signer.sign_node_ticket("desktop-v3-on", Some(&endpoint_id_hex), &[SCOPE_META]);
        let reconnected = IrohSession::connect(&dialer, addr, &ticket, "web")
            .await
            .unwrap();
        assert_eq!(reconnected.path_info().transport_path, "relay");
        assert_eq!(
            reconnected
                .http_request("svc:meta", "GET", "/v1/meta", None, None)
                .await
                .unwrap()
                .0,
            200
        );
        reconnected.close();
        dialer.close().await;
        // Exercise the real child IPC boundary, including a relay rejection
        // and the parent's replacement grant, with the original direct session open.
        let rejected = rejecting_relay().await;
        let mut cfg = configure.clone();
        cfg["irohRelays"] = json!([rejected.base_url()]);
        cfg["irohRelayToken"] = json!("okr1.expired");
        v3_stdin
            .write_all(format!("{cfg}\n").as_bytes())
            .await
            .unwrap();
        tokio::time::timeout(Duration::from_secs(15), async {
            loop {
                let line = v3_lines.next_line().await.unwrap().unwrap();
                let message: Value = serde_json::from_str(&line).unwrap();
                if message["type"] == "irohRelayRefresh" {
                    break;
                }
            }
        })
        .await
        .expect("relay rejection must reach Desktop");
        cfg["irohRelays"] = json!([standby.url()]);
        cfg["irohRelayToken"] = json!("okr1.renewed");
        v3_stdin
            .write_all(format!("{cfg}\n").as_bytes())
            .await
            .unwrap();
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let line = v3_lines.next_line().await.unwrap().unwrap();
                let message: Value = serde_json::from_str(&line).unwrap();
                assert_eq!(message["type"], "irohTransport");
                let renewed = &message["irohTransport"];
                if renewed["relayUrls"] == cfg["irohRelays"]
                    && renewed["directAddrs"] != transport["directAddrs"]
                {
                    assert_eq!(renewed["endpointId"], endpoint_id_hex);
                    break;
                }
            }
        })
        .await
        .expect("replacement endpoint must advertise its new address");
        assert_eq!(
            session
                .http_request("svc:meta", "GET", "/v1/meta", None, None)
                .await
                .unwrap()
                .0,
            200
        );
        let _ = standby.shutdown().await;
    }

    session.close();
    client_ep.close().await;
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
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let applied = apply_relay_urls(&server_ep, &[relay.url().to_string()], None)
        .await
        .unwrap();
    assert_eq!(applied, vec![relay.url().to_string()]);
    assert!(
        wait_relay_online(&server_ep, Duration::from_secs(5)).await,
        "server endpoint must connect to dynamically inserted relay"
    );

    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());

    // Relay-only client dials the host strictly via the dynamically attached relay (no direct addrs!).
    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay.url().to_string()],
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(
        wait_relay_online(&client_ep, Duration::from_secs(5)).await,
        "relay-only client must come online"
    );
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
        .http_request("svc:meta", "GET", "/v1/meta", None, None)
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

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn control_subscriber_follows_the_computer_home_relay_on_a_live_connection() {
    use okou_node::node::frame::{read_json, write_json};
    use okou_node::node::iroh::TUNNEL_V3_ALPN;

    ensure_crypto_provider();
    let signer = TestSigner::new([66; 32], "relay-watch");
    let temp = tempfile::tempdir().unwrap();
    let identity = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-watch".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(identity.endpoint_id_hex()));
    let config = IrohEndpointConfig {
        bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
        accept_inbound: true,
        ..Default::default()
    };
    let host = build_endpoint(&identity, &config).await.unwrap();
    let server = spawn_server(host.clone(), ctx, CancellationToken::new());
    let client = build_endpoint(&IrohIdentity::ephemeral(), &config)
        .await
        .unwrap();
    let conn = client.connect(host.addr(), TUNNEL_V3_ALPN).await.unwrap();
    let ticket = signer.sign_jws(
        &json!({"alg":"EdDSA", "typ":TICKET_TYPE, "kid":signer.kid}),
        &json!({
            "iss":"okou-api", "aud":"node-watch", "sub":"org_test:user_test",
            "owner":true, "scope":["svc:control"], "operations":["resources"],
            "exp":now_unix()+300, "jti":uuid::Uuid::new_v4().to_string(),
            "eid":identity.endpoint_id_hex()
        }),
    );
    let (send, recv) = conn.open_bi().await.unwrap();
    let mut stream = tokio::io::join(recv, send);
    write_json(
        &mut stream,
        &json!({
            "type":"hello", "versions":[3,3], "ticket":ticket,
            "client":{"kind":"web","version":"test"}, "watchRelay":true
        }),
    )
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(10), async {
        assert_eq!(
            read_json::<Value>(&mut stream).await.unwrap()["type"],
            "welcome"
        );
        assert_eq!(
            read_json::<Value>(&mut stream).await.unwrap(),
            json!({"type":"homeRelay","host":null})
        );
        let relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
            .await
            .unwrap();
        apply_relay_urls(&host, &[relay.url()], None).await.unwrap();
        loop {
            let notification = read_json::<Value>(&mut stream).await.unwrap();
            assert_eq!(notification["type"], "homeRelay");
            if !notification["host"].is_null() {
                assert_eq!(notification["host"], "127.0.0.1");
                break;
            }
        }
        let _ = relay.shutdown().await;
    })
    .await
    .unwrap();
    server.shutdown().await;
    client.close().await;
    host.close().await;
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
            relay_auth_token: None,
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
            relay_auth_token: None,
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
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let addr = build_endpoint_addr(
        server_ep.id(),
        &[],
        &endpoint_direct_addrs(&server_ep).await,
    )
    .unwrap();
    let ticket =
        signer.sign_node_ticket("node-tcp-v3", Some(&server_id.endpoint_id_hex()), &["tcp"]);
    let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
        .await
        .unwrap();
    let mut tcp_stream = session
        .open_target(&OpenPayload {
            target: "svc:network".into(),
            authorization: None,
            operation: Some("tcp".into()),
            address: Some(format!("127.0.0.1:{echo_port}")),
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

/// Proves two critical invariants of upstream `iroh` built-in `RelayTransport`:
/// 1. Standard `iroh-relay-v3` wire interoperability: a vanilla upstream `iroh::Endpoint`
///    (identical on the wire to browser `iroh-wasm`) exchanges `svc:meta` and a 2 MiB
///    `svc:fs` download with an `okou-node` server over a standard `iroh-relay`.
/// 2. LAN direct priority: when both relay and direct loopback IP addresses are provided,
///    `iroh` selects the direct IP path (`is_direct == true`, `transport_path == "direct"`).
#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn builtin_relay_interops_with_vanilla_iroh_and_preserves_direct_ip_priority() {
    use aws_lc_rs::digest::{SHA256, digest};

    ensure_crypto_provider();
    let relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
        .await
        .unwrap();
    let relay_url_str = relay.url();
    let relay_url: iroh::RelayUrl = relay_url_str.parse().unwrap();

    let signer = TestSigner::new([91u8; 32], "k-batch-interop");
    let temp = tempfile::tempdir().unwrap();
    let payload: Vec<u8> = (0..(2 * 1024 * 1024))
        .map(|i| ((i * 29 + 13) % 251) as u8)
        .collect();
    let expected_sha = digest(&SHA256, &payload);
    let big_file = temp.path().join("interop-2m.bin");
    std::fs::write(&big_file, &payload).unwrap();

    // Part 1: Vanilla upstream iroh::Endpoint <-> okou-node built-in RelayTransport (relay-only).
    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-batch-interop".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url_str.clone()],
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    assert!(
        wait_relay_online(&server_ep, Duration::from_secs(5)).await,
        "batched relay server should come online"
    );
    let shutdown = CancellationToken::new();
    let server = spawn_server(server_ep.clone(), ctx.clone(), shutdown.clone());

    let vanilla_client_ep = iroh::Endpoint::builder(iroh::endpoint::presets::Minimal)
        .clear_ip_transports()
        .relay_mode(iroh::RelayMode::Custom(iroh::RelayMap::from_iter([
            relay_url.clone(),
        ])))
        .bind()
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(5), vanilla_client_ep.online())
        .await
        .expect("vanilla iroh client should connect to local relay");

    let ticket = signer.sign_node_ticket(
        "node-batch-interop",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META, SCOPE_FS],
    );
    let vanilla_addr = iroh::EndpointAddr::from_parts(
        server_id.endpoint_id(),
        [iroh::TransportAddr::Relay(relay_url.clone())],
    );
    let vanilla_session = IrohSession::connect(&vanilla_client_ep, vanilla_addr, &ticket, "web")
        .await
        .expect("vanilla iroh client must interoperate with okou-node built-in RelayTransport");
    assert_eq!(vanilla_session.path_info().transport_path, "relay");

    let (meta_status, meta_body) = vanilla_session
        .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(meta_status, 200);
    let meta_json: Value = serde_json::from_slice(&meta_body).unwrap();
    assert_eq!(meta_json["nodeId"], "node-batch-interop");

    let encoded_path: String =
        url::form_urlencoded::byte_serialize(big_file.to_string_lossy().as_bytes()).collect();
    let (fs_status, fs_body) = vanilla_session
        .http_request(
            SCOPE_FS,
            "GET",
            &format!("/v1/fs/read?path={encoded_path}"),
            None,
            None,
        )
        .await
        .unwrap();
    assert_eq!(fs_status, 200);
    assert_eq!(fs_body.len(), payload.len());
    assert_eq!(digest(&SHA256, &fs_body).as_ref(), expected_sha.as_ref());

    vanilla_session.close();
    vanilla_client_ep.close().await;
    shutdown.cancel();
    server.shutdown().await;
    server_ep.close().await;

    // Part 2: Both relay and direct IP present -> iroh must select direct IP.
    let direct_server_id = IrohIdentity::ephemeral();
    let direct_ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-direct-priority".into()),
    });
    direct_ctx.update_state(|s| s.endpoint_id = Some(direct_server_id.endpoint_id_hex()));

    let direct_server_ep = build_endpoint(
        &direct_server_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url_str.clone()],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    assert!(wait_relay_online(&direct_server_ep, Duration::from_secs(5)).await);
    let direct_shutdown = CancellationToken::new();
    let direct_server = spawn_server(
        direct_server_ep.clone(),
        direct_ctx,
        direct_shutdown.clone(),
    );

    let direct_client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url_str.clone()],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(wait_relay_online(&direct_client_ep, Duration::from_secs(5)).await);

    let direct_addrs = endpoint_direct_addrs(&direct_server_ep).await;
    assert!(!direct_addrs.is_empty());
    let both_addr = build_endpoint_addr(
        direct_server_id.endpoint_id(),
        std::slice::from_ref(&relay_url_str),
        &direct_addrs,
    )
    .unwrap();
    let direct_ticket = signer.sign_node_ticket(
        "node-direct-priority",
        Some(&direct_server_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    let direct_session = IrohSession::connect(&direct_client_ep, both_addr, &direct_ticket, "cli")
        .await
        .unwrap();
    // Wait briefly if the initial handshake completed over relay while direct path probes settle.
    let mut selected = direct_session.path_info();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    while !selected.is_direct && tokio::time::Instant::now() < deadline {
        tokio::time::sleep(Duration::from_millis(50)).await;
        selected = direct_session.path_info();
    }
    assert!(
        selected.is_direct && selected.transport_path == "direct",
        "iroh must prefer direct IP over relay path: {selected:?}"
    );

    let (status, _) = direct_session
        .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(status, 200);

    direct_session.close();
    direct_shutdown.cancel();
    direct_server.shutdown().await;
    direct_client_ep.close().await;
    direct_server_ep.close().await;
    let _ = relay.shutdown().await;
}

/// Verifies that outbound `https://` relay connections use the OS certificate trust store
/// (`rustls-platform-verifier`), accepting a sandbox/enterprise MITM CA configured via
/// `SSL_CERT_FILE` on Linux while always rejecting untrusted certificates.
#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn builtin_relay_verifies_https_with_system_ca_and_rejects_untrusted_cert() {
    use aws_lc_rs::digest::{SHA256, digest};
    use iroh_relay::server::{CertConfig, RelayConfig, RelayUrls, Server, ServerConfig, TlsConfig};

    ensure_crypto_provider();

    // Generate a fresh test MITM CA and a leaf cert for 127.0.0.1 / localhost signed by it.
    let mut ca_params = rcgen::CertificateParams::new(Vec::<String>::new()).unwrap();
    ca_params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    ca_params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "okou-test-mitm-ca");
    let ca_key = rcgen::KeyPair::generate().unwrap();
    let ca_cert = ca_params.self_signed(&ca_key).unwrap();
    let ca_issuer = rcgen::Issuer::from_params(&ca_params, &ca_key);

    let leaf_params =
        rcgen::CertificateParams::new(vec!["127.0.0.1".to_string(), "localhost".to_string()])
            .unwrap();
    let leaf_key = rcgen::KeyPair::generate().unwrap();
    let leaf_cert = leaf_params.signed_by(&leaf_key, &ca_issuer).unwrap();

    // Also generate an unrelated CA for the negative test.
    let mut other_ca_params = rcgen::CertificateParams::new(Vec::<String>::new()).unwrap();
    other_ca_params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    other_ca_params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "okou-other-ca");
    let other_ca_key = rcgen::KeyPair::generate().unwrap();
    let other_ca_cert = other_ca_params.self_signed(&other_ca_key).unwrap();

    let cert_chain = vec![leaf_cert.der().clone(), ca_cert.der().clone()];
    let private_key = rustls::pki_types::PrivateKeyDer::try_from(leaf_key.serialize_der()).unwrap();
    let mut tls_server_cfg = rustls::ServerConfig::builder_with_provider(Arc::new(
        rustls::crypto::aws_lc_rs::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .unwrap()
    .with_no_client_auth()
    .with_single_cert(cert_chain, private_key)
    .unwrap();
    tls_server_cfg.alpn_protocols = vec![b"http/1.1".to_vec()];

    let http_listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let https_listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let https_port = https_listener.local_addr().unwrap().port();
    let https_relay_url_str = format!("https://127.0.0.1:{https_port}");
    let https_relay_url: iroh::RelayUrl = https_relay_url_str.parse().unwrap();

    let mut relay_cfg = RelayConfig::from_http_listener(http_listener).unwrap();
    relay_cfg.tls = Some(
        TlsConfig::from_https_listener(
            https_listener,
            CertConfig::Manual {
                server_config: tls_server_cfg,
            },
        )
        .unwrap(),
    );
    relay_cfg.relay_urls = Some(RelayUrls::new([https_relay_url]).unwrap());

    let mut server_cfg = ServerConfig::default();
    server_cfg.relay = Some(relay_cfg);
    let https_relay = Server::spawn(server_cfg).await.unwrap();

    let temp = tempfile::tempdir().unwrap();
    let trusted_ca_pem = temp.path().join("mitm-ca.pem");
    let untrusted_ca_pem = temp.path().join("other-ca.pem");
    std::fs::write(&trusted_ca_pem, ca_cert.pem()).unwrap();
    std::fs::write(&untrusted_ca_pem, other_ca_cert.pem()).unwrap();

    // Negative check (cross-platform): untrusted CA must NEVER verify (TLS verification is active).
    let untrusted_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![https_relay_url_str.clone()],
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(
        !wait_relay_online(&untrusted_ep, Duration::from_millis(800)).await,
        "untrusted MITM CA must fail TLS verification"
    );
    untrusted_ep.close().await;

    // Positive + negative child-process check on Linux where rustls-platform-verifier honors SSL_CERT_FILE
    // (the exact mechanism used by Okou sandboxes with `/etc/ssl/certs/ca-certificates.crt`).
    #[cfg(target_os = "linux")]
    {
        let signer = TestSigner::new([92u8; 32], "k-mitm");
        let keys_path = temp.path().join("keys.json");
        let pub_b64 = URL_SAFE_NO_PAD.encode(signer.pair.public_key().as_ref());
        std::fs::write(
            &keys_path,
            json!({ "keys": [{ "kid": "k-mitm", "publicKey": pub_b64 }] }).to_string(),
        )
        .unwrap();
        let probe_file = temp.path().join("mitm-probe.bin");
        let probe_bytes = b"sandbox-mitm-tls-system-ca-verified-payload".to_vec();
        let expected_sha = hex::encode(digest(&SHA256, &probe_bytes).as_ref());
        std::fs::write(&probe_file, &probe_bytes).unwrap();

        let mut srv = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .args([
                "iroh",
                "serve",
                "--node-id",
                "node-mitm-test",
                "--ticket-keys",
                keys_path.to_str().unwrap(),
                "--home",
                temp.path().to_str().unwrap(),
                "--relay",
                &https_relay_url_str,
                "--relay-only",
            ])
            .env("SSL_CERT_FILE", &trusted_ca_pem)
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .spawn()
            .unwrap();

        let mut srv_lines = tokio::io::BufReader::new(srv.stdout.take().unwrap()).lines();
        let ready_line = tokio::time::timeout(Duration::from_secs(10), srv_lines.next_line())
            .await
            .expect("okou-node iroh serve should start through SSL_CERT_FILE MITM CA")
            .unwrap()
            .unwrap();
        let ready: Value = serde_json::from_str(&ready_line).unwrap();
        assert_eq!(ready["type"], "ready");
        let server_eid = ready["endpointId"].as_str().unwrap().to_string();

        let ticket =
            signer.sign_node_ticket("node-mitm-test", Some(&server_eid), &[SCOPE_META, SCOPE_FS]);

        // Positive: client with SSL_CERT_FILE=<trusted MITM CA> completes svc:meta + svc:fs.
        let dial_ok = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .args([
                "iroh",
                "dial",
                "--endpoint-id",
                &server_eid,
                "--ticket",
                &ticket,
                "--relay",
                &https_relay_url_str,
                "--relay-only",
                "--meta",
                "--read-file",
                probe_file.to_str().unwrap(),
            ])
            .env("SSL_CERT_FILE", &trusted_ca_pem)
            .output()
            .await
            .unwrap();
        assert!(
            dial_ok.status.success(),
            "okou-node iroh dial should succeed with SSL_CERT_FILE MITM CA; stderr={}",
            String::from_utf8_lossy(&dial_ok.stderr)
        );
        let dial_stdout = String::from_utf8_lossy(&dial_ok.stdout);
        let dial_json: Value = serde_json::from_str(dial_stdout.trim()).unwrap();
        assert_eq!(dial_json["path"]["transportPath"], "relay");
        assert_eq!(dial_json["meta"]["status"], 200);
        assert_eq!(dial_json["meta"]["body"]["nodeId"], "node-mitm-test");
        assert_eq!(dial_json["file"]["sha256"], expected_sha);

        // Negative: client with unrelated SSL_CERT_FILE must fail TLS verification.
        let dial_bad = tokio::time::timeout(
            Duration::from_secs(10),
            tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
                .args([
                    "iroh",
                    "dial",
                    "--endpoint-id",
                    &server_eid,
                    "--ticket",
                    &ticket,
                    "--relay",
                    &https_relay_url_str,
                    "--relay-only",
                ])
                .env("SSL_CERT_FILE", &untrusted_ca_pem)
                .output(),
        )
        .await;
        if let Ok(Ok(output)) = dial_bad {
            assert!(
                !output.status.success(),
                "client with untrusted SSL_CERT_FILE must not succeed"
            );
        }

        drop(srv.stdin.take());
        let _ = srv.kill().await;
        let _ = srv.wait().await;
    }

    let _ = https_relay.shutdown().await;
}

#[allow(clippy::unwrap_used, clippy::indexing_slicing)]
async fn spawn_udp_wan_proxy(
    server_udp: SocketAddr,
    one_way_delay: Duration,
    c2s_loss_permille: u32,
    s2c_loss_permille: u32,
    shutdown: CancellationToken,
) -> (SocketAddr, Arc<std::sync::atomic::AtomicU64>) {
    use std::collections::VecDeque;
    use tokio::net::UdpSocket;

    let front = Arc::new(UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap());
    let back = Arc::new(
        UdpSocket::bind((std::net::Ipv6Addr::LOCALHOST, 0))
            .await
            .unwrap(),
    );
    let front_addr = front.local_addr().unwrap();
    let client_addr = Arc::new(tokio::sync::RwLock::new(None::<SocketAddr>));
    let s2c_bytes = Arc::new(std::sync::atomic::AtomicU64::new(0));

    let (c2s_tx, mut c2s_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(4096);
    let (s2c_tx, mut s2c_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(4096);

    // Client -> Proxy -> Server
    {
        let front = front.clone();
        let client_addr = client_addr.clone();
        let shutdown = shutdown.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 65536];
            let mut rng: u64 = 0x9e37_79b9_7f4a_7c15;
            loop {
                tokio::select! {
                    _ = shutdown.cancelled() => break,
                    res = front.recv_from(&mut buf) => {
                        let Ok((n, src)) = res else { break };
                        {
                            let mut guard = client_addr.write().await;
                            if *guard != Some(src) {
                                *guard = Some(src);
                            }
                        }
                        if c2s_loss_permille > 0 {
                            rng ^= rng << 13;
                            rng ^= rng >> 7;
                            rng ^= rng << 17;
                            if (rng % 1000) < u64::from(c2s_loss_permille) {
                                continue;
                            }
                        }
                        let _ = c2s_tx.try_send(buf[..n].to_vec());
                    }
                }
            }
        });
    }
    {
        let back = back.clone();
        let shutdown = shutdown.clone();
        tokio::spawn(async move {
            let mut queue: VecDeque<(tokio::time::Instant, Vec<u8>)> = VecDeque::new();
            loop {
                let next_deadline = queue.front().map(|(at, _)| *at);
                tokio::select! {
                    _ = shutdown.cancelled() => break,
                    maybe = c2s_rx.recv() => {
                        let Some(pkt) = maybe else { break };
                        queue.push_back((tokio::time::Instant::now() + one_way_delay, pkt));
                    }
                    _ = async {
                        if let Some(at) = next_deadline {
                            tokio::time::sleep_until(at).await;
                        } else {
                            std::future::pending::<()>().await;
                        }
                    } => {
                        let now = tokio::time::Instant::now();
                        while queue.front().is_some_and(|(at, _)| *at <= now) {
                            if let Some((_, pkt)) = queue.pop_front() {
                                let _ = back.send_to(&pkt, server_udp).await;
                            }
                        }
                    }
                }
            }
        });
    }

    // Server -> Proxy -> Client
    {
        let back = back.clone();
        let shutdown = shutdown.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 65536];
            let mut rng: u64 = 0xd1b5_4a32_d192_ed03;
            loop {
                tokio::select! {
                    _ = shutdown.cancelled() => break,
                    res = back.recv_from(&mut buf) => {
                        let Ok((n, _)) = res else { break };
                        if s2c_loss_permille > 0 {
                            rng ^= rng << 13;
                            rng ^= rng >> 7;
                            rng ^= rng << 17;
                            if (rng % 1000) < u64::from(s2c_loss_permille) {
                                continue;
                            }
                        }
                        let _ = s2c_tx.try_send(buf[..n].to_vec());
                    }
                }
            }
        });
    }
    {
        let front = front.clone();
        let client_addr = client_addr.clone();
        let s2c_bytes = s2c_bytes.clone();
        let shutdown = shutdown.clone();
        tokio::spawn(async move {
            let mut queue: VecDeque<(tokio::time::Instant, Vec<u8>)> = VecDeque::new();
            loop {
                let next_deadline = queue.front().map(|(at, _)| *at);
                tokio::select! {
                    _ = shutdown.cancelled() => break,
                    maybe = s2c_rx.recv() => {
                        let Some(pkt) = maybe else { break };
                        queue.push_back((tokio::time::Instant::now() + one_way_delay, pkt));
                    }
                    _ = async {
                        if let Some(at) = next_deadline {
                            tokio::time::sleep_until(at).await;
                        } else {
                            std::future::pending::<()>().await;
                        }
                    } => {
                        let now = tokio::time::Instant::now();
                        let dst = *client_addr.read().await;
                        while queue.front().is_some_and(|(at, _)| *at <= now) {
                            if let Some((_, pkt)) = queue.pop_front()
                                && let Some(dst) = dst
                            {
                                s2c_bytes.fetch_add(pkt.len() as u64, std::sync::atomic::Ordering::Relaxed);
                                let _ = front.send_to(&pkt, dst).await;
                            }
                        }
                    }
                }
            }
        });
    }

    (front_addr, s2c_bytes)
}

/// Head-to-head benchmark (run with `--release --features dev-relay -- --ignored --nocapture`):
/// 1. Official upstream `/tmp/iroh-relay-1.7.0/iroh-relay` 64 MiB `svc:fs` download across
///    `CubicConfig` vs `Bbr3Config` and transport parameter profiles (`256 KiB` vs `512 KiB`
///    initial window, `4 MiB` vs `16 MiB` stream window, default ACK vs `ACK_ELICITING_THRESHOLD=64`).
/// 2. Idle-then-burst (`n0-computer/noq#852`): warm up on 240 ms RTT, stay idle with keepalive
///    active (both 5s keepalive/16s idle and 1s keepalive/15s idle = 15 keepalive rounds),
///    then burst 4 MiB on 0% and 2% loss.
/// 3. 10%–25% random packet loss cross-border WAN (`CubicConfig` vs `Bbr3Config`).
/// 4. Transport parameter sweep (`256 KiB`/`512 KiB`, `4 MiB`/`16 MiB`, default ACK vs `64`)
///    on clean & lossy cross-border WAN (`240 ms` @ `0%`, `5%`, `15%` loss).
#[cfg(feature = "dev-relay")]
#[tokio::test]
#[ignore = "manual benchmark for CubicConfig vs Bbr3Config, noq#852 idle-burst, 10-25% loss, and transport tuning"]
async fn bench_bbr3_vs_cubic_and_upstream_iroh_relay_64mib() {
    use aws_lc_rs::digest::{SHA256, digest};
    use iroh::endpoint::{AckFrequencyConfig, QuicTransportConfig, VarInt, presets};
    use iroh::{Endpoint, RelayMap, RelayMode, RelayUrl};
    use noq_proto::congestion::{Bbr3Config, CubicConfig};
    use okou_node::node::iroh::TUNNEL_V3_ALPN;
    use okou_node::node::iroh::endpoint::relay_ca_tls_config;

    ensure_crypto_provider();

    #[derive(Clone, Copy)]
    struct BenchProfile {
        label: &'static str,
        use_bbr3: bool,
        initial_window: u64,
        stream_window: u32,
        ack_threshold: Option<u32>,
        keep_alive: Duration,
    }

    fn build_quic_cfg(p: BenchProfile) -> QuicTransportConfig {
        let conn_window = p.stream_window.saturating_mul(2).max(16 * 1024 * 1024);
        let send_window = u64::from(conn_window);
        let mut builder = QuicTransportConfig::builder()
            .stream_receive_window(VarInt::from_u32(p.stream_window))
            .receive_window(VarInt::from_u32(conn_window))
            .send_window(send_window)
            .max_concurrent_bidi_streams(VarInt::from_u32(256))
            .max_concurrent_uni_streams(VarInt::from_u32(64))
            .keep_alive_interval(p.keep_alive)
            .max_idle_timeout(Some(VarInt::from_u32(60_000).into()))
            .enable_segmentation_offload(true);
        if let Some(thresh) = p.ack_threshold {
            let mut ack_cfg = AckFrequencyConfig::default();
            ack_cfg
                .ack_eliciting_threshold(VarInt::from_u32(thresh))
                .max_ack_delay(Some(Duration::from_millis(10)));
            builder = builder.ack_frequency_config(Some(ack_cfg));
        }
        if p.use_bbr3 {
            let mut bbr = Bbr3Config::default();
            bbr.initial_window(p.initial_window);
            builder = builder.congestion_controller_factory(Arc::new(bbr));
        } else {
            let mut cubic = CubicConfig::default();
            cubic.initial_window(p.initial_window);
            builder = builder.congestion_controller_factory(Arc::new(cubic));
        }
        builder.build()
    }

    let signer = TestSigner::new([91u8; 32], "k-bench-cc");
    let temp = tempfile::tempdir().unwrap();

    // 1. Official upstream iroh-relay 1.7.0 binary 64 MiB download benchmark (CC + params)
    let relay_bin = std::path::Path::new("/tmp/iroh-relay-1.7.0/iroh-relay");
    if relay_bin.exists() {
        let probe_listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let relay_port = probe_listener.local_addr().unwrap().port();
        drop(probe_listener);

        let relay_url_str = format!("http://127.0.0.1:{relay_port}");
        let cfg_path = temp.path().join("relay.toml");
        std::fs::write(
            &cfg_path,
            format!(
                "enable_relay = true\nhttp_bind_addr = \"127.0.0.1:{relay_port}\"\nenable_quic_addr_discovery = false\nenable_metrics = false\naccess = \"everyone\"\nrelay_urls = [\"{relay_url_str}/\"]\n"
            ),
        )
        .unwrap();

        let mut relay_proc = tokio::process::Command::new(relay_bin)
            .args(["--config-path", cfg_path.to_str().unwrap()])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .unwrap();

        for _ in 0..50 {
            if tokio::net::TcpStream::connect((Ipv4Addr::LOCALHOST, relay_port))
                .await
                .is_ok()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }

        let size_64m = 64 * 1024 * 1024usize;
        let payload_64m: Vec<u8> = (0..size_64m).map(|i| ((i * 29 + 13) % 251) as u8).collect();
        let expected_sha_64m = digest(&SHA256, &payload_64m);
        let file_64m = temp.path().join("bench-64m.bin");
        std::fs::write(&file_64m, &payload_64m).unwrap();
        drop(payload_64m);

        let encoded_64m: String =
            url::form_urlencoded::byte_serialize(file_64m.to_string_lossy().as_bytes()).collect();

        let relay_profiles = [
            BenchProfile {
                label: "Cubic_iw256k_sw4m_ackDef",
                use_bbr3: false,
                initial_window: 256 * 1024,
                stream_window: 4 * 1024 * 1024,
                ack_threshold: None,
                keep_alive: Duration::from_secs(5),
            },
            BenchProfile {
                label: "Cubic_iw256k_sw16m_ackDef",
                use_bbr3: false,
                initial_window: 256 * 1024,
                stream_window: 16 * 1024 * 1024,
                ack_threshold: None,
                keep_alive: Duration::from_secs(5),
            },
            BenchProfile {
                label: "Cubic_iw512k_sw16m_ack64",
                use_bbr3: false,
                initial_window: 512 * 1024,
                stream_window: 16 * 1024 * 1024,
                ack_threshold: Some(64),
                keep_alive: Duration::from_secs(5),
            },
            BenchProfile {
                label: "Bbr3_iw256k_sw4m_ackDef",
                use_bbr3: true,
                initial_window: 256 * 1024,
                stream_window: 4 * 1024 * 1024,
                ack_threshold: None,
                keep_alive: Duration::from_secs(5),
            },
            BenchProfile {
                label: "Bbr3_iw512k_sw16m_ack64",
                use_bbr3: true,
                initial_window: 512 * 1024,
                stream_window: 16 * 1024 * 1024,
                ack_threshold: Some(64),
                keep_alive: Duration::from_secs(5),
            },
        ];

        for profile in relay_profiles {
            let server_id = IrohIdentity::ephemeral();
            let ctx = NodeContext::new(NodeContextOptions {
                kind: NodeKind::Standalone,
                desktop_version: None,
                keys: signer.keys.clone(),
                directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
                node_id: Some("node-bench-relay".into()),
            });
            ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

            let relay_url: RelayUrl = relay_url_str.parse().unwrap();
            let server_ep = Endpoint::builder(presets::Minimal)
                .secret_key(server_id.secret_key())
                .clear_address_lookup()
                .clear_ip_transports()
                .relay_mode(RelayMode::Custom(RelayMap::from_iter([relay_url.clone()])))
                .ca_tls_config(relay_ca_tls_config())
                .transport_config(build_quic_cfg(profile))
                .alpns(vec![TUNNEL_V3_ALPN.to_vec()])
                .bind()
                .await
                .unwrap();
            assert!(wait_relay_online(&server_ep, Duration::from_secs(10)).await);
            let shutdown = CancellationToken::new();
            let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());

            let client_ep = Endpoint::builder(presets::Minimal)
                .secret_key(IrohIdentity::ephemeral().secret_key())
                .clear_address_lookup()
                .clear_ip_transports()
                .relay_mode(RelayMode::Custom(RelayMap::from_iter([relay_url])))
                .ca_tls_config(relay_ca_tls_config())
                .transport_config(build_quic_cfg(profile))
                .bind()
                .await
                .unwrap();
            assert!(wait_relay_online(&client_ep, Duration::from_secs(10)).await);

            let ticket = signer.sign_node_ticket(
                "node-bench-relay",
                Some(&server_id.endpoint_id_hex()),
                &[SCOPE_FS],
            );
            let addr = build_endpoint_addr(
                server_id.endpoint_id(),
                std::slice::from_ref(&relay_url_str),
                &[],
            )
            .unwrap();
            let session = IrohSession::connect(&client_ep, addr, &ticket, "cli")
                .await
                .unwrap();
            let path = session.path_info();
            assert_eq!(path.transport_path, "relay");

            let started = std::time::Instant::now();
            let (status, body) = session
                .http_request(
                    SCOPE_FS,
                    "GET",
                    &format!("/v1/fs/read?path={encoded_64m}"),
                    None,
                    None,
                )
                .await
                .unwrap();
            let elapsed = started.elapsed();
            assert_eq!(status, 200);
            assert_eq!(body.len(), size_64m);
            assert_eq!(digest(&SHA256, &body).as_ref(), expected_sha_64m.as_ref());
            let mbps = (size_64m as f64 * 8.0) / elapsed.as_secs_f64() / 1_000_000.0;
            println!(
                "[BENCH][upstream-iroh-relay-1.7.0][{}] 64MiB path={} elapsed_ms={} throughput={mbps:.1} Mbps",
                profile.label,
                path.transport_path,
                elapsed.as_millis()
            );

            session.close();
            shutdown.cancel();
            server.shutdown().await;
            client_ep.close().await;
            server_ep.close().await;
        }

        let _ = relay_proc.kill().await;
        let _ = relay_proc.wait().await;
    }

    // Helper for WAN transfers
    #[allow(clippy::too_many_arguments)]
    async fn run_wan_case(
        temp: &tempfile::TempDir,
        signer: &TestSigner,
        case_name: &str,
        one_way_ms: u64,
        loss_permille: u32,
        size_bytes: usize,
        profile: BenchProfile,
        idle_test: Option<(usize, Duration)>,
    ) {
        let payload: Vec<u8> = (0..size_bytes)
            .map(|i| ((i * 17 + 5) % 251) as u8)
            .collect();
        let expected_sha = digest(&SHA256, &payload);
        let file_path = temp.path().join(format!("{case_name}_{size_bytes}.bin"));
        if !file_path.exists() {
            std::fs::write(&file_path, &payload).unwrap();
        }
        let encoded_path: String =
            url::form_urlencoded::byte_serialize(file_path.to_string_lossy().as_bytes()).collect();

        let warmup_encoded = if let Some((warm_bytes, _)) = idle_test {
            let wp = temp.path().join(format!("warmup_{warm_bytes}.bin"));
            if !wp.exists() {
                let wdata: Vec<u8> = (0..warm_bytes)
                    .map(|i| ((i * 13 + 3) % 251) as u8)
                    .collect();
                std::fs::write(&wp, &wdata).unwrap();
            }
            Some(
                url::form_urlencoded::byte_serialize(wp.to_string_lossy().as_bytes())
                    .collect::<String>(),
            )
        } else {
            None
        };

        let server_id = IrohIdentity::ephemeral();
        let ctx = NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: signer.keys.clone(),
            directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
            node_id: Some("node-bench-wan".into()),
        });
        ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));

        let server_ep = Endpoint::builder(presets::Minimal)
            .secret_key(server_id.secret_key())
            .clear_address_lookup()
            .clear_ip_transports()
            .bind_addr(SocketAddr::from((std::net::Ipv6Addr::LOCALHOST, 0)))
            .unwrap()
            .relay_mode(RelayMode::Custom(RelayMap::empty()))
            .transport_config(build_quic_cfg(profile))
            .alpns(vec![TUNNEL_V3_ALPN.to_vec()])
            .bind()
            .await
            .unwrap();
        let server_udp = server_ep.bound_sockets()[0];

        let shutdown = CancellationToken::new();
        let server = spawn_server(server_ep.clone(), ctx, shutdown.clone());
        let (proxy_addr, s2c_bytes) = spawn_udp_wan_proxy(
            server_udp,
            Duration::from_millis(one_way_ms),
            loss_permille,
            loss_permille,
            shutdown.clone(),
        )
        .await;

        let client_ep = Endpoint::builder(presets::Minimal)
            .secret_key(IrohIdentity::ephemeral().secret_key())
            .clear_address_lookup()
            .clear_ip_transports()
            .bind_addr(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))
            .unwrap()
            .relay_mode(RelayMode::Custom(RelayMap::empty()))
            .transport_config(build_quic_cfg(profile))
            .bind()
            .await
            .unwrap();

        let ticket = signer.sign_node_ticket(
            "node-bench-wan",
            Some(&server_id.endpoint_id_hex()),
            &[SCOPE_FS],
        );
        let addr =
            build_endpoint_addr(server_id.endpoint_id(), &[], &[proxy_addr.to_string()]).unwrap();
        let session = match tokio::time::timeout(
            Duration::from_secs(20),
            IrohSession::connect(&client_ep, addr, &ticket, "cli"),
        )
        .await
        {
            Ok(Ok(s)) => s,
            other => {
                println!(
                    "[BENCH][WAN][{case_name}][{}] CONNECT_FAILED: {:?}",
                    profile.label,
                    other.err()
                );
                shutdown.cancel();
                server.shutdown().await;
                client_ep.close().await;
                server_ep.close().await;
                return;
            }
        };

        let mut warmup_note = String::new();
        if let (Some((warm_bytes, idle_dur)), Some(warm_enc)) = (idle_test, warmup_encoded) {
            let w_start = std::time::Instant::now();
            let (ws, wb) = session
                .http_request(
                    SCOPE_FS,
                    "GET",
                    &format!("/v1/fs/read?path={warm_enc}"),
                    None,
                    None,
                )
                .await
                .unwrap();
            assert_eq!(ws, 200);
            assert_eq!(wb.len(), warm_bytes);
            let w_mbps = (warm_bytes as f64 * 8.0) / w_start.elapsed().as_secs_f64() / 1_000_000.0;
            warmup_note = format!(" warmup={w_mbps:.2}Mbps idle_s={}", idle_dur.as_secs());
            tokio::time::sleep(idle_dur).await;
        }

        let started = std::time::Instant::now();
        let res = tokio::time::timeout(
            Duration::from_secs(45),
            session.http_request(
                SCOPE_FS,
                "GET",
                &format!("/v1/fs/read?path={encoded_path}"),
                None,
                None,
            ),
        )
        .await;
        match res {
            Ok(Ok((status, body))) => {
                let elapsed = started.elapsed();
                assert_eq!(status, 200);
                assert_eq!(body.len(), size_bytes);
                assert_eq!(digest(&SHA256, &body).as_ref(), expected_sha.as_ref());
                let forwarded = s2c_bytes.load(std::sync::atomic::Ordering::Relaxed);
                assert!(
                    forwarded >= size_bytes as u64,
                    "WAN proxy was bypassed: forwarded={forwarded} < size={size_bytes}"
                );
                let mbps = (size_bytes as f64 * 8.0) / elapsed.as_secs_f64() / 1_000_000.0;
                println!(
                    "[BENCH][WAN][{case_name}][{}] rtt_ms={} loss={:.1}% size={}KiB{warmup_note} elapsed_ms={} forwarded={}B throughput={mbps:.2} Mbps",
                    profile.label,
                    one_way_ms * 2,
                    f64::from(loss_permille) / 10.0,
                    size_bytes / 1024,
                    elapsed.as_millis(),
                    forwarded
                );
            }
            Ok(Err(err)) => {
                println!("[BENCH][WAN][{case_name}][{}] ERROR: {err}", profile.label);
            }
            Err(_) => {
                println!(
                    "[BENCH][WAN][{case_name}][{}] TIMEOUT(>45s) rtt_ms={} loss={:.1}%{warmup_note}",
                    profile.label,
                    one_way_ms * 2,
                    f64::from(loss_permille) / 10.0
                );
            }
        }

        session.close();
        shutdown.cancel();
        server.shutdown().await;
        client_ep.close().await;
        server_ep.close().await;
    }

    // 2. Idle-then-burst (n0-computer/noq#852): CubicConfig vs Bbr3Config
    for (case_name, loss_permille, ka_secs, idle_secs) in [
        ("noq852_240ms_0pct_idle16s_ka5s", 0u32, 5u64, 16u64),
        ("noq852_240ms_0pct_idle15s_ka1s", 0u32, 1u64, 15u64),
        ("noq852_240ms_2pct_idle15s_ka1s", 20u32, 1u64, 15u64),
    ] {
        for (label, use_bbr3) in [("Cubic_iw256k_sw16m", false), ("Bbr3_iw256k_sw16m", true)] {
            run_wan_case(
                &temp,
                &signer,
                case_name,
                120,
                loss_permille,
                4 * 1024 * 1024,
                BenchProfile {
                    label,
                    use_bbr3,
                    initial_window: 256 * 1024,
                    stream_window: 16 * 1024 * 1024,
                    ack_threshold: None,
                    keep_alive: Duration::from_secs(ka_secs),
                },
                Some((2 * 1024 * 1024, Duration::from_secs(idle_secs))),
            )
            .await;
        }
    }

    // 3. 10%–25% random packet loss cross-border WAN: CubicConfig vs Bbr3Config
    let high_loss_scenarios: &[(&str, u64, u32, usize)] = &[
        ("loss_240ms_10pct_2MiB", 120, 100, 2 * 1024 * 1024),
        ("loss_240ms_15pct_1MiB", 120, 150, 1024 * 1024),
        ("loss_240ms_20pct_1MiB", 120, 200, 1024 * 1024),
        ("loss_240ms_25pct_512KiB", 120, 250, 512 * 1024),
        ("loss_530ms_10pct_1MiB", 265, 100, 1024 * 1024),
    ];
    for &(name, one_way_ms, loss_permille, size_bytes) in high_loss_scenarios {
        for (label, use_bbr3) in [("Cubic_iw256k_sw16m", false), ("Bbr3_iw256k_sw16m", true)] {
            run_wan_case(
                &temp,
                &signer,
                name,
                one_way_ms,
                loss_permille,
                size_bytes,
                BenchProfile {
                    label,
                    use_bbr3,
                    initial_window: 256 * 1024,
                    stream_window: 16 * 1024 * 1024,
                    ack_threshold: None,
                    keep_alive: Duration::from_secs(5),
                },
                None,
            )
            .await;
        }
    }

    // 4. Transport parameter sweep (256 KiB vs 512 KiB IW, 4 MiB vs 16 MiB SW, default ACK vs 64)
    let param_profiles = [
        BenchProfile {
            label: "Cubic_iw256k_sw4m_ackDef",
            use_bbr3: false,
            initial_window: 256 * 1024,
            stream_window: 4 * 1024 * 1024,
            ack_threshold: None,
            keep_alive: Duration::from_secs(5),
        },
        BenchProfile {
            label: "Cubic_iw256k_sw16m_ackDef",
            use_bbr3: false,
            initial_window: 256 * 1024,
            stream_window: 16 * 1024 * 1024,
            ack_threshold: None,
            keep_alive: Duration::from_secs(5),
        },
        BenchProfile {
            label: "Cubic_iw512k_sw16m_ackDef",
            use_bbr3: false,
            initial_window: 512 * 1024,
            stream_window: 16 * 1024 * 1024,
            ack_threshold: None,
            keep_alive: Duration::from_secs(5),
        },
        BenchProfile {
            label: "Cubic_iw512k_sw16m_ack64",
            use_bbr3: false,
            initial_window: 512 * 1024,
            stream_window: 16 * 1024 * 1024,
            ack_threshold: Some(64),
            keep_alive: Duration::from_secs(5),
        },
        BenchProfile {
            label: "Bbr3_iw256k_sw4m_ackDef",
            use_bbr3: true,
            initial_window: 256 * 1024,
            stream_window: 4 * 1024 * 1024,
            ack_threshold: None,
            keep_alive: Duration::from_secs(5),
        },
        BenchProfile {
            label: "Bbr3_iw512k_sw16m_ack64",
            use_bbr3: true,
            initial_window: 512 * 1024,
            stream_window: 16 * 1024 * 1024,
            ack_threshold: Some(64),
            keep_alive: Duration::from_secs(5),
        },
    ];
    for &(name, one_way_ms, loss_permille, size_bytes) in &[
        ("params_240ms_0pct_4MiB", 120u64, 0u32, 4 * 1024 * 1024usize),
        ("params_240ms_5pct_2MiB", 120, 50, 2 * 1024 * 1024),
        ("params_240ms_15pct_1MiB", 120, 150, 1024 * 1024),
    ] {
        for profile in param_profiles {
            run_wan_case(
                &temp,
                &signer,
                name,
                one_way_ms,
                loss_permille,
                size_bytes,
                profile,
                None,
            )
            .await;
        }
    }
}

/// Proves 1-RTT pipelined stream open:
/// 1. Preserves all server error codes (`policy_denied`, `refused`, `draining`, `ticket_invalid`)
///    even when request bytes are pipelined before `Control::Opened`.
/// 2. Saves ~1 full RTT on high-latency WAN links (`240 ms` and `530 ms`) compared to 2-RTT open.
#[tokio::test]
async fn one_rtt_stream_open_preserves_error_codes_and_cuts_wan_latency() {
    ensure_crypto_provider();
    let signer = TestSigner::new([93u8; 32], "k-1rtt");
    let temp = tempfile::tempdir().unwrap();

    // Part A: Server error-code preservation under pipelined 1-RTT stream open.
    let server_id = IrohIdentity::ephemeral();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-1rtt-errors".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(server_id.endpoint_id_hex()));
    let server_ep = build_endpoint(
        &server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_auth_token: None,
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
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let addr = build_endpoint_addr(
        server_id.endpoint_id(),
        &[],
        &endpoint_direct_addrs(&server_ep).await,
    )
    .unwrap();
    let ticket = signer.sign_node_ticket(
        "node-1rtt-errors",
        Some(&server_id.endpoint_id_hex()),
        &[SCOPE_META],
    );
    let session = IrohSession::connect(&client_ep, addr.clone(), &ticket, "cli")
        .await
        .unwrap();

    // 1. policy_denied: ticket has only svc:meta, pipelined request asks for svc:fs.
    let denied = session
        .http_request(SCOPE_FS, "GET", "/v1/fs/list", None, None)
        .await
        .expect_err("unauthorized scope must be rejected");
    assert!(denied.contains("policy_denied"), "{denied}");

    let network_ticket = signer.sign_node_ticket(
        "node-1rtt-errors",
        Some(&server_id.endpoint_id_hex()),
        &["tcp"],
    );
    let network = IrohSession::connect(&client_ep, addr.clone(), &network_ticket, "cli")
        .await
        .unwrap();

    // 2. refused: pipelined TCP stream to a guaranteed-closed loopback port.
    let closed_listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let closed_port = closed_listener.local_addr().unwrap().port();
    drop(closed_listener);
    let mut pending_tcp = network
        .open_target_pipelined(&OpenPayload {
            target: "svc:network".into(),
            authorization: None,
            operation: Some("tcp".into()),
            address: Some(format!("127.0.0.1:{closed_port}")),
            reason: None,
            thread_id: None,
            thread_title: None,
        })
        .await
        .unwrap();
    let _ = pending_tcp.write_all(b"pipelined-bytes").await;
    let refused = pending_tcp
        .finish_open()
        .await
        .expect_err("closed TCP port must return refused");
    assert!(refused.contains("refused"), "{refused}");

    // 3. draining: keep one active stream open so the session stays in draining mode
    // after GOAWAY, then confirm a new pipelined stream open receives `draining`.
    let hold_listener = tokio::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .await
        .unwrap();
    let hold_port = hold_listener.local_addr().unwrap().port();
    let hold_accept = tokio::spawn(async move {
        if let Ok((sock, _)) = hold_listener.accept().await {
            tokio::time::sleep(Duration::from_secs(5)).await;
            drop(sock);
        }
    });
    let active_tcp = network
        .open_target(&OpenPayload {
            target: "svc:network".into(),
            authorization: None,
            operation: Some("tcp".into()),
            address: Some(format!("127.0.0.1:{hold_port}")),
            reason: None,
            thread_id: None,
            thread_title: None,
        })
        .await
        .unwrap();
    ctx.send_goaway("upgrade");
    tokio::time::sleep(Duration::from_millis(50)).await;
    let draining = network
        .open_target(&OpenPayload {
            target: "svc:network".into(),
            authorization: None,
            operation: Some("tcp".into()),
            address: Some(format!("127.0.0.1:{hold_port}")),
            reason: None,
            thread_id: None,
            thread_title: None,
        })
        .await
        .expect_err("draining session must reject new streams");
    assert!(draining.contains("draining"), "{draining}");
    drop(active_tcp);
    network.close();
    hold_accept.abort();

    session.close();
    shutdown.cancel();
    server.shutdown().await;
    server_ep.close().await;

    // 4. unauthorized: expired ticket rejected when opening new pipelined stream.
    let initial_now = now_unix();
    let exp_clock = Arc::new(std::sync::atomic::AtomicU64::new(initial_now));
    let exp_server_id = IrohIdentity::ephemeral();
    let exp_ctx = NodeContext::with_clock(
        NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: signer.keys.clone(),
            directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
            node_id: Some("node-1rtt-exp".into()),
        },
        {
            let exp_clock = Arc::clone(&exp_clock);
            Arc::new(move || exp_clock.load(std::sync::atomic::Ordering::Acquire))
        },
    );
    exp_ctx.update_state(|s| s.endpoint_id = Some(exp_server_id.endpoint_id_hex()));
    let exp_server_ep = build_endpoint(
        &exp_server_id,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let exp_shutdown = CancellationToken::new();
    let exp_server = spawn_server(exp_server_ep.clone(), exp_ctx, exp_shutdown.clone());
    let short_exp = initial_now + 10;
    let short_header = json!({ "alg": "EdDSA", "typ": TICKET_TYPE, "kid": signer.kid });
    let short_payload = json!({
        "iss": "okou-api",
        "aud": "node-1rtt-exp",
        "sub": "org_test:user_test",
        "owner": false,
        "scope": ["svc:control"], "operations":["meta"],
        "exp": short_exp,
        "jti": uuid::Uuid::new_v4().to_string(),
        "eid": exp_server_id.endpoint_id_hex(),
    });
    let short_ticket = signer.sign_jws(&short_header, &short_payload);
    let exp_addr = build_endpoint_addr(
        exp_server_id.endpoint_id(),
        &[],
        &endpoint_direct_addrs(&exp_server_ep).await,
    )
    .unwrap();
    let exp_session = IrohSession::connect(&client_ep, exp_addr, &short_ticket, "cli")
        .await
        .unwrap();
    exp_clock.store(short_exp, std::sync::atomic::Ordering::Release);
    let expired = exp_session
        .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
        .await
        .expect_err("expired ticket must reject new pipelined stream");
    assert!(expired.contains("unauthorized"), "{expired}");

    exp_session.close();
    exp_shutdown.cancel();
    exp_server.shutdown().await;
    exp_server_ep.close().await;
    client_ep.close().await;

    // Part B: High-RTT WAN benchmark (240 ms and 530 ms) comparing 2-RTT vs 1-RTT svc:meta.
    for rtt_ms in [240u64, 530u64] {
        let one_way_ms = rtt_ms / 2;
        let wan_server_id = IrohIdentity::ephemeral();
        let wan_ctx = NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: signer.keys.clone(),
            directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
            node_id: Some("node-1rtt-wan".into()),
        });
        wan_ctx.update_state(|s| s.endpoint_id = Some(wan_server_id.endpoint_id_hex()));
        let wan_server_ep = build_endpoint(
            &wan_server_id,
            &IrohEndpointConfig {
                relay_urls: vec![],
                relay_auth_token: None,
                relay_only: false,
                bind_addr: Some(SocketAddr::from((std::net::Ipv6Addr::LOCALHOST, 0))),
                accept_inbound: true,
            },
        )
        .await
        .unwrap();
        let server_udp = wan_server_ep.bound_sockets()[0];
        let wan_shutdown = CancellationToken::new();
        let wan_server = spawn_server(wan_server_ep.clone(), wan_ctx, wan_shutdown.clone());
        let (proxy_addr, _) = spawn_udp_wan_proxy(
            server_udp,
            Duration::from_millis(one_way_ms),
            0,
            0,
            wan_shutdown.clone(),
        )
        .await;
        let wan_client_ep = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                relay_urls: vec![],
                relay_auth_token: None,
                relay_only: false,
                bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
                accept_inbound: false,
            },
        )
        .await
        .unwrap();
        let wan_addr =
            build_endpoint_addr(wan_server_id.endpoint_id(), &[], &[proxy_addr.to_string()])
                .unwrap();
        let wan_ticket = signer.sign_node_ticket(
            "node-1rtt-wan",
            Some(&wan_server_id.endpoint_id_hex()),
            &[SCOPE_META],
        );
        let wan_session = IrohSession::connect(&wan_client_ep, wan_addr, &wan_ticket, "cli")
            .await
            .unwrap();

        // Warm-up request.
        let (status, _) = wan_session
            .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
            .await
            .unwrap();
        assert_eq!(status, 200);

        let open_meta = OpenPayload {
            target: "svc:control".into(),
            authorization: None,
            operation: Some("meta".into()),
            address: None,
            reason: None,
            thread_id: None,
            thread_title: None,
        };
        let http_req =
            "GET /v1/meta HTTP/1.1\r\nHost: node\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";

        let rounds = 3u32;
        let t2 = std::time::Instant::now();
        for _ in 0..rounds {
            let mut stream = wan_session.open_target(&open_meta).await.unwrap();
            stream.write_all(http_req.as_bytes()).await.unwrap();
            stream.shutdown().await.unwrap();
            let mut resp = Vec::new();
            stream.read_to_end(&mut resp).await.unwrap();
            assert!(String::from_utf8_lossy(&resp).contains("200 OK"));
        }
        let two_rtt_avg_ms = t2.elapsed().as_millis() as u64 / u64::from(rounds);

        let t1 = std::time::Instant::now();
        for _ in 0..rounds {
            let (st, _) = wan_session
                .http_request(SCOPE_META, "GET", "/v1/meta", None, None)
                .await
                .unwrap();
            assert_eq!(st, 200);
        }
        let one_rtt_avg_ms = t1.elapsed().as_millis() as u64 / u64::from(rounds);

        let saved_ms = two_rtt_avg_ms.saturating_sub(one_rtt_avg_ms);
        println!(
            "[BENCH][1RTT][{rtt_ms}ms] 2-RTT={two_rtt_avg_ms}ms 1-RTT={one_rtt_avg_ms}ms saved={saved_ms}ms"
        );
        assert!(
            saved_ms >= (rtt_ms * 6 / 10),
            "1-RTT pipelining should save ~1 full RTT at {rtt_ms}ms: 2-RTT={two_rtt_avg_ms}ms 1-RTT={one_rtt_avg_ms}ms"
        );

        wan_session.close();
        wan_shutdown.cancel();
        wan_server.shutdown().await;
        wan_client_ep.close().await;
        wan_server_ep.close().await;
    }
}

/// Verifies that production `okou-node` (`relay_ca_tls_config()` -> `CaTlsConfig::system()`)
/// dials an external HTTPS relay (e.g. `https://wnam.relay.okou.site`)
/// without passing any extra CA overrides and without hitting `UnknownIssuer` under a
/// sandbox/enterprise MITM proxy whose CA is installed in the OS trust store.
#[tokio::test]
#[ignore = "requires network access to OKOU_TEST_EXTERNAL_IROH_RELAY_URL"]
async fn external_https_relay_tls_uses_system_ca_without_unknown_issuer() {
    use std::sync::Mutex;
    use tracing::Subscriber;
    use tracing_subscriber::Layer;
    use tracing_subscriber::layer::{Context, SubscriberExt};

    ensure_crypto_provider();
    let relay_url = std::env::var("OKOU_TEST_EXTERNAL_IROH_RELAY_URL")
        .unwrap_or_else(|_| "https://wnam.relay.okou.site".to_string());
    assert!(
        relay_url.starts_with("https://"),
        "expected https:// relay URL, got {relay_url}"
    );

    #[derive(Clone, Default)]
    struct CaptureLayer {
        lines: Arc<Mutex<Vec<String>>>,
    }

    struct MsgVisitor(String);
    impl tracing::field::Visit for MsgVisitor {
        fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn std::fmt::Debug) {
            if !self.0.is_empty() {
                self.0.push(' ');
            }
            self.0.push_str(&format!("{}={value:?}", field.name()));
        }
    }

    impl<S: Subscriber> Layer<S> for CaptureLayer {
        fn on_event(&self, event: &tracing::Event<'_>, _ctx: Context<'_, S>) {
            let meta = event.metadata();
            let mut visitor = MsgVisitor(String::new());
            event.record(&mut visitor);
            let line = format!("[{} {}] {}", meta.level(), meta.target(), visitor.0);
            if let Ok(mut guard) = self.lines.lock() {
                guard.push(line);
            }
        }
    }

    let capture = CaptureLayer::default();
    let subscriber = tracing_subscriber::registry().with(capture.clone());
    let _guard = tracing::subscriber::set_default(subscriber);

    // 1. Direct HTTPS probe via `reqwest` (rustls) to confirm sandbox TLS trust & edge /generate_204.
    let probe_url = format!("{}/generate_204", relay_url.trim_end_matches('/'));
    let probe_res = reqwest::Client::new()
        .get(&probe_url)
        .header("X-Iroh-Challenge", "sandbox-tls-check")
        .send()
        .await
        .expect("HTTPS /generate_204 probe should verify TLS cleanly without extra CA");
    assert_eq!(probe_res.status().as_u16(), 204);
    assert_eq!(
        probe_res
            .headers()
            .get("x-iroh-response")
            .and_then(|v| v.to_str().ok()),
        Some("response sandbox-tls-check")
    );
    let cf_ray = probe_res
        .headers()
        .get("cf-ray")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("none")
        .to_string();

    // 2. Real `iroh::Endpoint` built via production `build_endpoint` (`relay_ca_tls_config()` ->
    //    `CaTlsConfig::system()`), dialing the HTTPS relay WebSocket `/relay` with zero extra CA.
    let id = IrohIdentity::ephemeral();
    let ep = build_endpoint(
        &id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_auth_token: None,
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .expect("build_endpoint should accept https:// preview relay URL");

    // Wait briefly so iroh's built-in RelayTransport performs the HTTPS/WSS handshake.
    let online = wait_relay_online(&ep, Duration::from_secs(4)).await;
    ep.close().await;

    let captured = capture.lines.lock().unwrap().clone();
    let relevant: Vec<&String> = captured
        .iter()
        .filter(|line| {
            line.contains("iroh_relay")
                || line.contains("rustls")
                || line.contains("UnknownIssuer")
                || line.contains("certificate")
                || line.contains("403")
                || line.contains("relay")
        })
        .collect();
    println!(
        "[SANDBOX-TLS-CHECK] url={relay_url} cf_ray={cf_ray} online={online} captured_total={} relevant={}",
        captured.len(),
        relevant.len()
    );
    for line in relevant.iter().take(40) {
        println!("  {line}");
    }

    for line in &captured {
        assert!(
            !line.contains("UnknownIssuer")
                && !line.contains("InvalidCertificate")
                && !line.contains("certificate verify failed")
                && !line.contains("BadSignature"),
            "TLS certificate verification failed while dialing {relay_url}: {line}"
        );
    }
    assert!(
        !online,
        "unauthenticated ephemeral endpoint must still be rejected fail-closed by {relay_url}"
    );
    assert!(
        captured.iter().any(|line| {
            line.contains("401")
                || line.contains("Unauthorized")
                || line.contains("403")
                || line.contains("Forbidden")
                || line.contains("HTTP")
        }),
        "expected iroh_relay to complete TLS handshake and receive HTTP 401/403 from {relay_url}; captured {} lines",
        captured.len()
    );
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn host_recovers_relay_after_token_expiry_and_disconnect() {
    use iroh::Watcher as _;
    use std::collections::HashSet;
    use std::sync::Mutex;
    use std::sync::atomic::{AtomicUsize, Ordering};

    let signer = TestSigner::new([91u8; 32], "k-recovery");
    let temp = tempfile::tempdir().unwrap();

    // Bind the token-gating proxy first so `iroh-relay`'s `relay_urls` matches the public
    // proxy URL (required by iroh-relay-v3's URL-bound ClientAuth signature, matching how
    // Cloudflare Worker fronts the `iroh-relay` Container).
    let proxy_listener = tokio::net::TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let proxy_addr = proxy_listener.local_addr().unwrap();
    let proxy_url = format!("http://{proxy_addr}");

    let relay_std_listener =
        std::net::TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let upstream_addr = relay_std_listener.local_addr().unwrap();
    let mut relay_cfg = iroh_relay::server::RelayConfig::from_http_listener(relay_std_listener)
        .expect("init upstream iroh-relay config");
    relay_cfg.relay_urls = Some(
        iroh_relay::server::RelayUrls::new([proxy_url.parse::<iroh::RelayUrl>().unwrap()])
            .expect("set proxy relay url"),
    );
    let mut server_cfg = iroh_relay::server::ServerConfig::default();
    server_cfg.relay = Some(relay_cfg);
    let upstream_relay = iroh_relay::server::Server::spawn(server_cfg)
        .await
        .expect("spawn upstream iroh-relay");

    // Front upstream `iroh-relay` with a token-gating proxy that mirrors `okou-relay`
    // Worker's `/relay` check: validates `Authorization: Bearer <token>`, returns 401 on
    // expired/unknown tokens, keeps already-established sockets alive after token expiry,
    // and lets the test force-drop active relay sockets to simulate a network blip.
    let valid_tokens: Arc<Mutex<HashSet<String>>> =
        Arc::new(Mutex::new(HashSet::from(["okr1.token-v1".to_string()])));
    let active_tunnels: Arc<Mutex<Vec<CancellationToken>>> = Arc::new(Mutex::new(Vec::new()));
    let rejected_401 = Arc::new(AtomicUsize::new(0));
    let proxy_shutdown = CancellationToken::new();

    let proxy_tokens = valid_tokens.clone();
    let proxy_tunnels = active_tunnels.clone();
    let proxy_rejected = rejected_401.clone();
    let proxy_cancel = proxy_shutdown.clone();
    let proxy_task = tokio::spawn(async move {
        loop {
            let accepted = tokio::select! {
                _ = proxy_cancel.cancelled() => break,
                res = proxy_listener.accept() => res,
            };
            let Ok((mut client, _)) = accepted else {
                break;
            };
            let tokens = proxy_tokens.clone();
            let tunnels = proxy_tunnels.clone();
            let rejected = proxy_rejected.clone();
            let conn_parent = proxy_cancel.clone();
            tokio::spawn(async move {
                let mut buf = Vec::with_capacity(2048);
                let mut chunk = [0u8; 1024];
                let header_end = loop {
                    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        break pos + 4;
                    }
                    let Ok(n) = client.read(&mut chunk).await else {
                        return;
                    };
                    if n == 0 || buf.len() > 16 * 1024 {
                        return;
                    }
                    buf.extend_from_slice(&chunk[..n]);
                };
                let head = String::from_utf8_lossy(&buf[..header_end]);
                let request_line = head.lines().next().unwrap_or("");
                let is_relay_upgrade = request_line.starts_with("GET /relay");

                if is_relay_upgrade {
                    let bearer = head
                        .lines()
                        .skip(1)
                        .find_map(|line| {
                            let (name, value) = line.split_once(':')?;
                            if name.eq_ignore_ascii_case("authorization") {
                                value.trim().strip_prefix("Bearer ").map(str::trim)
                            } else {
                                None
                            }
                        })
                        .unwrap_or("");
                    let allowed = tokens.lock().unwrap().contains(bearer);
                    if !allowed {
                        rejected.fetch_add(1, Ordering::SeqCst);
                        let _ = client
                            .write_all(
                                b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 13\r\nConnection: close\r\n\r\ntoken expired",
                            )
                            .await;
                        let _ = client.shutdown().await;
                        return;
                    }
                }

                let Ok(mut upstream) = tokio::net::TcpStream::connect(upstream_addr).await else {
                    return;
                };
                if upstream.write_all(&buf).await.is_err() {
                    return;
                }
                if is_relay_upgrade {
                    let tunnel_cancel = conn_parent.child_token();
                    tunnels.lock().unwrap().push(tunnel_cancel.clone());
                    tokio::select! {
                        _ = tunnel_cancel.cancelled() => {
                            let _ = client.shutdown().await;
                            let _ = upstream.shutdown().await;
                        }
                        _ = tokio::io::copy_bidirectional(&mut client, &mut upstream) => {}
                    }
                } else {
                    let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
                }
            });
        }
    });

    // 1. Host boots with token v1 and serves Client 1 over relay.
    let host_id = IrohIdentity::ephemeral();
    let original_endpoint_id = host_id.endpoint_id_hex();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(temp.path().to_path_buf())),
        node_id: Some("node-relay-recovery".into()),
    });
    ctx.update_state(|s| s.endpoint_id = Some(original_endpoint_id.clone()));

    let host_ep_v1 = build_endpoint(
        &host_id,
        &IrohEndpointConfig {
            relay_urls: vec![proxy_url.clone()],
            relay_auth_token: Some("okr1.token-v1".into()),
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    assert!(
        wait_relay_online(&host_ep_v1, Duration::from_secs(5)).await,
        "host must come online with initial v1 relay token; status={:?}",
        host_ep_v1
            .home_relay_status()
            .get()
            .iter()
            .map(|s| format!(
                "{}: connected={} err={:?}",
                s.url(),
                s.is_connected(),
                s.last_error()
            ))
            .collect::<Vec<_>>()
    );
    assert!(is_home_relay_connected(&host_ep_v1));

    let server_shutdown = CancellationToken::new();
    let server_v1 = spawn_server(host_ep_v1.clone(), ctx.clone(), server_shutdown.clone());

    let client1_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![proxy_url.clone()],
            relay_auth_token: Some("okr1.token-v1".into()),
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(wait_relay_online(&client1_ep, Duration::from_secs(5)).await);
    let ticket = signer.sign_node_ticket(
        "node-relay-recovery",
        Some(&original_endpoint_id),
        &[SCOPE_META],
    );
    let addr = build_endpoint_addr(host_ep_v1.id(), std::slice::from_ref(&proxy_url), &[]).unwrap();
    let session1 = IrohSession::connect(&client1_ep, addr.clone(), &ticket, "cli")
        .await
        .expect("client1 should connect via token-gated relay");
    assert_eq!(session1.path_info().transport_path, "relay");
    let (status, _) = session1
        .http_request("svc:meta", "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(status, 200);

    // 2. Expire token v1 (past 10-min TTL) while connected: already-established relay
    //    socket stays alive, `wait_relay_auth_failure` MUST NOT fire, and active
    //    sessions keep serving without interruption.
    {
        let mut tokens = valid_tokens.lock().unwrap();
        tokens.clear();
        tokens.insert("okr1.token-v2".to_string());
    }
    let premature = tokio::time::timeout(
        Duration::from_millis(400),
        wait_relay_auth_failure(&host_ep_v1),
    )
    .await;
    assert!(
        premature.is_err(),
        "connected relay must NOT trigger recovery merely because token expired"
    );
    assert!(is_home_relay_connected(&host_ep_v1));
    let (status_after_expiry, _) = session1
        .http_request("svc:meta", "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(status_after_expiry, 200);
    session1.close();
    let _ = tokio::time::timeout(Duration::from_secs(2), client1_ep.close()).await;

    // 3. Force-drop active relay TCP sockets (simulating network blip after token expiry).
    //    Host reconnect attempts reuse expired token v1 -> proxy returns HTTP 401 ->
    //    `wait_relay_auth_failure` wakes promptly so host refreshes its token.
    let watcher_ep = host_ep_v1.clone();
    let disconnect_watch = tokio::spawn(async move { wait_relay_auth_failure(&watcher_ep).await });
    for token in active_tunnels.lock().unwrap().drain(..) {
        token.cancel();
    }
    let failure_reason = tokio::time::timeout(Duration::from_secs(8), disconnect_watch)
        .await
        .expect("host must detect relay disconnect + 401 failure promptly")
        .unwrap()
        .expect("expected Some(failure_reason)");
    assert!(
        rejected_401.load(Ordering::SeqCst) >= 1,
        "expected expired-token reconnect to hit HTTP 401; reason={failure_reason}"
    );

    // 4. Host fetches fresh token v2 and rebuilds Endpoint with the SAME IrohIdentity
    //    (same EndpointId!), swapping server and closing the stuck v1 endpoint.
    let host_ep_v2 = build_endpoint(
        &host_id,
        &IrohEndpointConfig {
            relay_urls: vec![proxy_url.clone()],
            relay_auth_token: Some("okr1.token-v2".into()),
            relay_only: true,
            bind_addr: None,
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    assert_eq!(host_ep_v2.id(), host_ep_v1.id());
    let server_v2 = spawn_server(host_ep_v2.clone(), ctx.clone(), server_shutdown.clone());
    server_v1.shutdown().await;
    let _ = tokio::time::timeout(Duration::from_secs(2), host_ep_v1.close()).await;

    assert!(
        wait_relay_online(&host_ep_v2, Duration::from_secs(5)).await,
        "rebound host endpoint must reconnect to relay with fresh v2 token"
    );
    assert!(is_home_relay_connected(&host_ep_v2));

    // Client 2 connects to the SAME original EndpointId using fresh token v2.
    let client2_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![proxy_url.clone()],
            relay_auth_token: Some("okr1.token-v2".into()),
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    assert!(wait_relay_online(&client2_ep, Duration::from_secs(5)).await);
    let session2 = IrohSession::connect(&client2_ep, addr, &ticket, "cli")
        .await
        .expect("client2 should connect to recovered host via token v2");
    assert_eq!(session2.path_info().transport_path, "relay");
    let (status2, _) = session2
        .http_request("svc:meta", "GET", "/v1/meta", None, None)
        .await
        .unwrap();
    assert_eq!(status2, 200);

    // 5. Negative check: a client carrying expired token v1 is rejected by the relay.
    let bad_client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![proxy_url],
            relay_auth_token: Some("okr1.token-v1".into()),
            relay_only: true,
            bind_addr: None,
            accept_inbound: false,
        },
    )
    .await
    .unwrap();
    let bad_err = tokio::time::timeout(
        Duration::from_secs(5),
        wait_relay_auth_failure(&bad_client_ep),
    )
    .await
    .expect("expired-token client should report relay failure")
    .expect("expected failure reason for expired-token client");
    assert!(!bad_err.is_empty());
    assert!(!is_home_relay_connected(&bad_client_ep));

    session2.close();
    let _ = tokio::time::timeout(Duration::from_secs(2), bad_client_ep.close()).await;
    let _ = tokio::time::timeout(Duration::from_secs(2), client2_ep.close()).await;
    server_shutdown.cancel();
    server_v2.shutdown().await;
    let _ = tokio::time::timeout(Duration::from_secs(2), host_ep_v2.close()).await;
    proxy_shutdown.cancel();
    let _ = proxy_task.await;
    let _ = upstream_relay.shutdown().await;
}

#[tokio::test]
async fn desktop_reports_a_new_endpoint_on_restart() {
    let home = tempfile::tempdir().unwrap();
    let installation_id = uuid::Uuid::new_v4().to_string();

    let start_desktop = async || {
        let mut child = tokio::process::Command::new(env!("CARGO_BIN_EXE_okou-node"))
            .args([
                "desktop",
                "--app-version",
                "1.0.0-test",
                "--host-ticket-keys",
                "--installation-id",
                &installation_id,
            ])
            .env("HOME", home.path())
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .kill_on_drop(true)
            .spawn()
            .unwrap();
        let mut lines = tokio::io::BufReader::new(child.stdout.take().unwrap()).lines();
        let mut receive = async || {
            let line = tokio::time::timeout(Duration::from_secs(10), lines.next_line())
                .await
                .unwrap()
                .unwrap()
                .expect("desktop exited before reporting its transport");
            serde_json::from_str::<Value>(&line).unwrap()
        };
        let ready = receive().await;
        assert_eq!(ready["type"], "ready");
        let endpoint_id = ready["endpointId"].as_str().unwrap().to_owned();
        assert_eq!(endpoint_id.len(), 64);
        let transport = receive().await;
        assert_eq!(transport["type"], "irohTransport");
        assert_eq!(transport["irohTransport"]["endpointId"], endpoint_id);
        child.kill().await.unwrap();
        endpoint_id
    };

    let first = start_desktop().await;
    let second = start_desktop().await;
    assert_ne!(first, second);
}

/// Only the ticket authority is a fixture. Use the released command surface
/// and real signed loopback QUIC streams for every device operation.
#[tokio::test]
async fn outbound_dialer_uses_only_the_linked_device_and_closes_on_disconnect() {
    use std::process::Stdio;
    use tokio::process::Command;
    ensure_crypto_provider();
    let home = tempfile::tempdir().unwrap();
    let host = tempfile::tempdir().unwrap();
    let issuer = httpmock::MockServer::start_async().await;
    let signer = TestSigner::new([48; 32], "dialer");
    let identity = IrohIdentity::ephemeral();
    let eid = identity.endpoint_id_hex();
    let ctx = NodeContext::new(NodeContextOptions {
        kind: NodeKind::Standalone,
        desktop_version: None,
        keys: signer.keys.clone(),
        directories: Arc::new(DirectoryBrowser::new(host.path().into())),
        node_id: Some("remote".into()),
    });
    ctx.update_state(|state| state.endpoint_id = Some(eid.clone()));
    let endpoint = build_endpoint(
        &identity,
        &IrohEndpointConfig {
            relay_urls: vec![],
            relay_auth_token: None,
            relay_only: false,
            bind_addr: Some(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))),
            accept_inbound: true,
        },
    )
    .await
    .unwrap();
    let shutdown = CancellationToken::new();
    let server = spawn_server(endpoint.clone(), ctx, shutdown.clone());
    let direct = endpoint_direct_addrs(&endpoint).await;
    let expires_at = now_unix() + 300;
    for (operation, scope) in [
        ("connect", SCOPE_FS),
        ("exec", SCOPE_EXEC),
        ("fs", SCOPE_FS),
        ("agent-pty", "svc:agent-pty"),
        ("resources", "svc:resources"),
    ] {
        let ticket = signer.sign_node_ticket("remote", Some(&eid), &[scope]);
        issuer
            .mock_async(|when, then| {
                when.method("POST")
                    .path("/api/mcp/remote/ticket")
                    .json_body_includes(
                        json!({"permit":"control-test","operation":operation}).to_string(),
                    );
                then.status(200).json_body(json!({
                "service":"control","ticket":ticket,"expiresAt":expires_at,
                "target":{"nodeId":"remote","endpointId":eid,"directAddrs":direct,"relayUrls":[]}
            }));
            })
            .await;
    }
    let cli = |args: &[&str]| {
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_okou-node"));
        cmd.args(args)
            .env("HOME", home.path())
            .env_remove("OKOU_TOKEN")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        cmd
    };
    let parse = |output: std::process::Output| {
        assert!(output.status.success(), "{output:?}");
        let text = String::from_utf8(output.stdout).unwrap();
        assert!(!text.contains("control-test"));
        assert!(!text.contains("verifier"));
        serde_json::from_str::<Value>(&text).unwrap()
    };
    let start = parse(
        cli(&["connect", "mac", "--api-url", &issuer.base_url()])
            .output()
            .await
            .unwrap(),
    );
    assert_eq!(start["challenge"].as_str().unwrap().len(), 64);
    let mut activate = cli(&["connect", "mac", "--authorize"])
        .stdin(Stdio::piped())
        .spawn()
        .unwrap();
    activate
        .stdin
        .take()
        .unwrap()
        .write_all(b"control-test")
        .await
        .unwrap();
    let info = parse(activate.wait_with_output().await.unwrap());
    assert_eq!(info["deviceId"], "remote");
    assert_eq!(
        parse(cli(&["connections"]).output().await.unwrap())["connections"],
        json!([info])
    );
    let exec = parse(
        cli(&["exec", "mac", "printf dialer-ok"])
            .output()
            .await
            .unwrap(),
    );
    assert_eq!(exec["stdout"], "dialer-ok");
    let job = parse(
        cli(&["exec", "mac", "sleep 60", "--background"])
            .output()
            .await
            .unwrap(),
    );
    let job_id = job["id"].as_str().unwrap();
    parse(cli(&["kill", "mac", job_id]).output().await.unwrap());
    let result = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let logs = parse(cli(&["logs", "mac", job_id]).output().await.unwrap());
            if logs["running"] == false {
                break logs;
            }
        }
    })
    .await
    .unwrap();
    assert!(result["result"]["signal"].is_string(), "{result}");
    let large = parse(
        cli(&["exec", "mac", "head -c 1048577 /dev/zero | tr '\\000' a"])
            .output()
            .await
            .unwrap(),
    );
    assert_eq!(large["truncated"][0]["bytesSent"], 1024 * 1024);
    assert!(large["truncated"][0]["path"].is_string());
    let data = vec![125; 1024 * 1024];
    let from = home.path().join("source");
    let to = home.path().join("download");
    let remote = host.path().join("file with spaces");
    std::fs::write(&from, &data).unwrap();
    parse(
        cli(&[
            "upload",
            "mac",
            from.to_str().unwrap(),
            remote.to_str().unwrap(),
        ])
        .output()
        .await
        .unwrap(),
    );
    parse(
        cli(&[
            "download",
            "mac",
            remote.to_str().unwrap(),
            to.to_str().unwrap(),
        ])
        .output()
        .await
        .unwrap(),
    );
    assert_eq!(std::fs::read(to).unwrap(), data);

    std::fs::create_dir(host.path().join("notes")).unwrap();
    let listing = parse(cli(&["fs", "mac", "list", "~"]).output().await.unwrap());
    assert_eq!(listing["directories"][0]["name"], "notes");
    let note = "~/notes/report #1.txt";
    let text = "Test results ✓\n";
    parse(
        cli(&["fs", "mac", "write", note, text])
            .output()
            .await
            .unwrap(),
    );
    let matches = parse(
        cli(&["fs", "mac", "search", "~/notes", "report"])
            .output()
            .await
            .unwrap(),
    );
    assert_eq!(matches["items"][0]["path"], "report #1.txt");
    let contents = parse(cli(&["fs", "mac", "read", note]).output().await.unwrap());
    assert_eq!(contents["text"], text);

    let terminal = parse(cli(&["terminal", "mac", "create"]).output().await.unwrap());
    let id = terminal["id"].as_str().unwrap();
    let mut viewer = cli(&["terminal", "mac", "attach", id])
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut frames = tokio::io::BufReader::new(viewer.stdout.take().unwrap()).lines();
    let snapshot = tokio::time::timeout(Duration::from_secs(10), frames.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&snapshot).unwrap()["type"],
        "snapshot"
    );
    assert_eq!(
        parse(
            cli(&["terminal", "mac", "send", id, "echo hello", "--enter"])
                .output()
                .await
                .unwrap()
        )["queued"],
        true
    );
    assert_eq!(
        parse(
            cli(&["terminal", "mac", "close", id])
                .output()
                .await
                .unwrap()
        )["type"],
        "ended"
    );
    let status = tokio::time::timeout(Duration::from_secs(10), viewer.wait())
        .await
        .unwrap()
        .unwrap();
    assert!(status.success());
    assert!(
        !cli(&["pipe", "mac", "open", "127.0.0.1:8000"])
            .output()
            .await
            .unwrap()
            .status
            .success()
    );
    parse(
        cli(&["connect", "net", "--api-url", &issuer.base_url()])
            .output()
            .await
            .unwrap(),
    );
    let issue = |request: Value, expiry: u64| {
        let ticket = signer.sign_expiring_ticket("remote", Some(&eid), &["tcp"], expiry);
        let endpoint = eid.clone();
        let direct = direct.clone();
        issuer.mock_async(move |when, then| {
            when.method("POST")
                .path("/api/mcp/remote/ticket")
                .json_body_includes(request.to_string());
            then.status(200).json_body(json!({
                "service":"network","ticket":ticket,"expiresAt":expires_at,
                "target":{"nodeId":"remote","endpointId":endpoint,"directAddrs":direct,"relayUrls":[]}
            }));
        })
    };
    issue(
        json!({"permit":"network-test","operation":"connect"}),
        expires_at,
    )
    .await;
    let mut activate = cli(&["connect", "net", "--authorize"])
        .stdin(Stdio::piped())
        .spawn()
        .unwrap();
    activate
        .stdin
        .take()
        .unwrap()
        .write_all(b"network-test")
        .await
        .unwrap();
    parse(activate.wait_with_output().await.unwrap());
    // Reserve the port without listening yet so the first connection is refused.
    let destination = tokio::net::TcpSocket::new_v4().unwrap();
    destination.bind((Ipv4Addr::LOCALHOST, 0).into()).unwrap();
    let renewed = issue(
        json!({"permit":"network-test","operation":"tcp","renewEndpoint":eid}),
        expires_at,
    )
    .await;
    let first_expiry = now_unix() + 5;
    issue(
        json!({"permit":"network-test","operation":"tcp"}),
        first_expiry,
    )
    .await;
    let pipe = parse(
        cli(&[
            "pipe",
            "net",
            "open",
            &destination.local_addr().unwrap().to_string(),
        ])
        .output()
        .await
        .unwrap(),
    );
    // Opening a new stream after the first ticket expires requires a real
    // Reauth exchange on the original QUIC session.
    tokio::time::sleep(Duration::from_secs(first_expiry.saturating_sub(now_unix()))).await;
    renewed.assert_calls_async(1).await;
    tokio::time::timeout(Duration::from_secs(10), async {
        let port = u16::try_from(pipe["port"].as_u64().unwrap()).unwrap();
        let mut early = tokio::net::TcpStream::connect((Ipv4Addr::LOCALHOST, port))
            .await
            .unwrap();
        assert_eq!(early.read(&mut [0]).await.unwrap(), 0);
        let pipes = parse(cli(&["pipe", "net", "list"]).output().await.unwrap());
        assert_eq!(pipes[0]["id"], pipe["id"]);
        assert_eq!(pipes[0]["running"], true);
        assert!(pipes[0]["lastConnectionError"].is_string());
        // A new TCP client can use the same pipe after the service comes up.
        let destination = destination.listen(8).unwrap();
        let mut local = tokio::net::TcpStream::connect((Ipv4Addr::LOCALHOST, port))
            .await
            .unwrap();
        let (mut remote, _) = destination.accept().await.unwrap();
        local.write_all(b"through").await.unwrap();
        let mut bytes = [0; 7];
        remote.read_exact(&mut bytes).await.unwrap();
        assert_eq!(&bytes, b"through");
        remote.write_all(b"reverse").await.unwrap();
        local.read_exact(&mut bytes).await.unwrap();
        assert_eq!(&bytes, b"reverse");
    })
    .await
    .unwrap();
    parse(
        cli(&["pipe", "net", "close", pipe["id"].as_str().unwrap()])
            .output()
            .await
            .unwrap(),
    );
    parse(cli(&["disconnect", "net"]).output().await.unwrap());
    parse(cli(&["disconnect", "mac"]).output().await.unwrap());
    assert!(
        !cli(&["exec", "mac", "printf expired"])
            .output()
            .await
            .unwrap()
            .status
            .success()
    );
    shutdown.cancel();
    server.shutdown().await;
    endpoint.close().await;
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
async fn build_endpoint_tunnels_relay_via_env_http_connect_proxy() {
    use base64::Engine as _;
    use std::sync::Mutex;

    #[derive(Debug, Clone)]
    struct RecordedProxyRequest {
        method: String,
        target: String,
        proxy_auth: Option<String>,
    }

    let relay = LocalIrohRelay::spawn(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), None)
        .await
        .expect("spawn local iroh relay");
    let relay_url = relay.url();
    let expected_target = relay_url
        .strip_prefix("http://")
        .expect("local dev-relay uses http://")
        .trim_end_matches('/')
        .to_string();

    let proxy_listener = tokio::net::TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let proxy_addr = proxy_listener.local_addr().unwrap();
    let recorded = Arc::new(Mutex::new(Vec::<RecordedProxyRequest>::new()));
    let proxy_shutdown = CancellationToken::new();

    let proxy_recorded = recorded.clone();
    let proxy_cancel = proxy_shutdown.clone();
    let proxy_task = tokio::spawn(async move {
        loop {
            let accepted = tokio::select! {
                _ = proxy_cancel.cancelled() => break,
                res = proxy_listener.accept() => res,
            };
            let Ok((mut client, _)) = accepted else {
                break;
            };
            let recorded = proxy_recorded.clone();
            tokio::spawn(async move {
                let mut buf = Vec::with_capacity(1024);
                let mut chunk = [0u8; 512];
                let header_end = loop {
                    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                        break pos + 4;
                    }
                    let Ok(n) = client.read(&mut chunk).await else {
                        return;
                    };
                    if n == 0 {
                        return;
                    }
                    buf.extend_from_slice(&chunk[..n]);
                };
                let head = String::from_utf8_lossy(&buf[..header_end]).into_owned();
                let mut lines = head.split("\r\n");
                let request_line = lines.next().unwrap_or_default();
                let mut parts = request_line.split_whitespace();
                let method = parts.next().unwrap_or_default().to_string();
                let raw_target = parts.next().unwrap_or_default().to_string();
                let header_lines: Vec<&str> = lines.filter(|l| !l.is_empty()).collect();
                let proxy_auth = header_lines.iter().find_map(|line| {
                    let (name, value) = line.split_once(':')?;
                    name.eq_ignore_ascii_case("proxy-authorization")
                        .then(|| value.trim().to_string())
                });

                if method == "CONNECT" {
                    recorded.lock().unwrap().push(RecordedProxyRequest {
                        method,
                        target: raw_target.clone(),
                        proxy_auth,
                    });
                    let Ok(mut upstream) = tokio::net::TcpStream::connect(&raw_target).await else {
                        let _ = client
                            .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                            .await;
                        return;
                    };
                    if client
                        .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                        .await
                        .is_err()
                    {
                        return;
                    }
                    if header_end < buf.len()
                        && upstream.write_all(&buf[header_end..]).await.is_err()
                    {
                        return;
                    }
                    let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
                    return;
                }

                // Forward plain HTTP proxy requests (used by iroh's net_report probe
                // when the local dev-relay URL uses http://).
                let Ok(parsed) = url::Url::parse(&raw_target) else {
                    let _ = client
                        .write_all(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
                        .await;
                    return;
                };
                let Some(host) = parsed.host_str() else {
                    return;
                };
                let port = parsed.port_or_known_default().unwrap_or(80);
                let target_addr = format!("{host}:{port}");
                recorded.lock().unwrap().push(RecordedProxyRequest {
                    method: method.clone(),
                    target: target_addr.clone(),
                    proxy_auth,
                });
                let Ok(mut upstream) = tokio::net::TcpStream::connect(&target_addr).await else {
                    let _ = client
                        .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                        .await;
                    return;
                };
                let path_and_query = match parsed.query() {
                    Some(q) => format!("{}?{q}", parsed.path()),
                    None => parsed.path().to_string(),
                };
                let mut forward = format!("{method} {path_and_query} HTTP/1.1\r\n");
                for line in header_lines {
                    if let Some((name, _)) = line.split_once(':')
                        && (name.eq_ignore_ascii_case("proxy-authorization")
                            || name.eq_ignore_ascii_case("proxy-connection")
                            || name.eq_ignore_ascii_case("connection"))
                    {
                        continue;
                    }
                    forward.push_str(line);
                    forward.push_str("\r\n");
                }
                forward.push_str("Connection: close\r\n\r\n");
                if upstream.write_all(forward.as_bytes()).await.is_err() {
                    return;
                }
                if header_end < buf.len() && upstream.write_all(&buf[header_end..]).await.is_err() {
                    return;
                }
                let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
            });
        }
    });

    let mut cmd = tokio::process::Command::new(std::env::current_exe().unwrap());
    for var in ["HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy"] {
        cmd.env_remove(var);
    }
    let output = tokio::time::timeout(
        Duration::from_secs(30),
        cmd.args([
            "--ignored",
            "--exact",
            "relay_proxy_env_child",
            "--nocapture",
        ])
        .env("OKOU_NODE_PROXY_TEST_RELAY_URL", &relay_url)
        .env(
            "HTTPS_PROXY",
            format!("http://alice:s%3Aecret@{proxy_addr}"),
        )
        .kill_on_drop(true)
        .output(),
    )
    .await
    .expect("proxied child timed out")
    .expect("spawn proxied child");
    assert!(
        output.status.success(),
        "proxied child failed:\nstdout:\n{}\nstderr:\n{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );

    let expected_auth = format!(
        "Basic {}",
        base64::engine::general_purpose::STANDARD.encode("alice:s:ecret")
    );
    {
        let requests = recorded.lock().unwrap();
        let connects: Vec<_> = requests.iter().filter(|r| r.method == "CONNECT").collect();
        assert!(
            connects.len() >= 2,
            "expected host and client to connect through HTTP CONNECT proxy, got {requests:?}"
        );
        for connect in connects {
            assert_eq!(connect.target, expected_target);
            assert_eq!(connect.proxy_auth.as_deref(), Some(expected_auth.as_str()));
        }
        for req in requests.iter() {
            assert_eq!(req.proxy_auth.as_deref(), Some(expected_auth.as_str()));
        }
    }

    proxy_shutdown.cancel();
    let _ = proxy_task.await;
    relay.shutdown().await;
}

#[cfg(feature = "dev-relay")]
#[tokio::test]
#[ignore = "invoked in an isolated child process with controlled proxy environment variables"]
async fn relay_proxy_env_child() {
    let Some(relay_url) = std::env::var("OKOU_NODE_PROXY_TEST_RELAY_URL").ok() else {
        return;
    };
    let host_id = IrohIdentity::ephemeral();
    let host_ep = build_endpoint(
        &host_id,
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            accept_inbound: true,
            ..Default::default()
        },
    )
    .await
    .expect("build host endpoint");
    assert!(
        wait_relay_online(&host_ep, Duration::from_secs(10)).await,
        "host endpoint failed to reach home relay"
    );

    let client_ep = build_endpoint(
        &IrohIdentity::ephemeral(),
        &IrohEndpointConfig {
            relay_urls: vec![relay_url.clone()],
            relay_only: true,
            ..Default::default()
        },
    )
    .await
    .expect("build client endpoint");
    let addr = build_endpoint_addr(host_ep.id(), &[relay_url], &[]).unwrap();

    let (client_conn, host_conn) = tokio::join!(
        async {
            client_ep
                .connect(addr, okou_node::node::iroh::TUNNEL_V3_ALPN)
                .await
                .expect("client connect via relay")
        },
        async {
            host_ep
                .accept()
                .await
                .expect("accept incoming")
                .await
                .expect("complete handshake")
        }
    );

    let (client_reply, host_received) = tokio::join!(
        async {
            let (mut send, mut recv) = client_conn.open_bi().await.expect("open bi stream");
            send.write_all(b"ping-via-proxy").await.unwrap();
            send.finish().unwrap();
            recv.read_to_end(64).await.unwrap()
        },
        async {
            let (mut send, mut recv) = host_conn.accept_bi().await.expect("accept bi stream");
            let received = recv.read_to_end(64).await.unwrap();
            send.write_all(b"pong-via-proxy").await.unwrap();
            send.finish().unwrap();
            received
        }
    );
    assert_eq!(host_received, b"ping-via-proxy");
    assert_eq!(client_reply, b"pong-via-proxy");

    client_ep.close().await;
    host_ep.close().await;
}
