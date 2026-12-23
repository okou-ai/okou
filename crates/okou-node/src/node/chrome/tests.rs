use super::*;
use crate::directories::DirectoryBrowser;
use crate::node::context::NodeContextOptions;
use crate::node::ticket::TicketKeys;
use std::sync::atomic::Ordering;

fn context(kind: NodeKind) -> Arc<NodeContext> {
    let ctx = NodeContext::with_clock(
        NodeContextOptions {
            kind,
            desktop_version: None,
            keys: TicketKeys::from_static(HashMap::new()),
            directories: Arc::new(DirectoryBrowser::new(PathBuf::from("/"))),
            node_id: Some("test".to_owned()),
        },
        Arc::new(|| 100),
    );
    ctx.native_screen.send_replace(true);
    ctx.chrome.enabled.store(true, Ordering::Release);
    ctx
}

async fn post(peer: &mut UnixStream, body: Value) {
    let raw = serde_json::to_vec(&body).unwrap();
    peer.write_u32_le(raw.len() as u32).await.unwrap();
    peer.write_all(&raw).await.unwrap();
}

async fn next(peer: &mut UnixStream) -> Value {
    timeout(Duration::from_secs(2), read_native(peer))
        .await
        .unwrap()
        .unwrap()
}

async fn connect(ctx: &Arc<NodeContext>, profile: Uuid, protocol: u32) -> UnixStream {
    let (node, mut peer) = UnixStream::pair().unwrap();
    let mut changed = ctx.chrome.changed();
    tokio::spawn(native_port(ctx.clone(), node));
    post(
        &mut peer,
        json!({"profileId":profile,"name":"Work","version":"0.1.0","protocol":protocol}),
    )
    .await;
    timeout(Duration::from_secs(2), changed.changed())
        .await
        .unwrap()
        .unwrap();
    peer
}

fn client(ctx: &Arc<NodeContext>, expiry: watch::Receiver<u64>) -> tokio::io::DuplexStream {
    let (mut server, client) = tokio::io::duplex(16384);
    let ctx = ctx.clone();
    tokio::spawn(async move { serve(&ctx, &mut server, expiry, None, Some(Uuid::nil())).await });
    client
}

#[test]
fn inactive_host_is_silent_until_explicitly_configured() {
    let ctx = context(NodeKind::Desktop);
    ctx.chrome.clear();
    ctx.native_screen.send_replace(false);
    let mut host = Host::default();
    let mut status = ctx.chrome.changed();
    host.stop(&ctx);
    assert!(!status.has_changed().unwrap());
    host.configure(&ctx, Path::new("/"), Some("p".repeat(32)))
        .unwrap();
    assert!(status.has_changed().unwrap());
    assert!(host.active_id().is_none());
    status.borrow_and_update();
    host.stop(&ctx);
    assert!(!status.has_changed().unwrap());
}

#[test]
fn store_and_bundled_origins_share_only_the_production_listener() {
    use std::os::unix::net::UnixListener;

    // Keep the socket paths below macOS's sockaddr_un limit.
    let home = tempfile::tempdir_in("/tmp").unwrap();
    let dir = home.path().join(".okou/chrome");
    std::fs::create_dir_all(&dir).unwrap();
    let bundled = "poamihhgpdaecnbkadnjdbnnbbcjbjbc";
    let store = "bmognlenmkabmphpncckgpgihdapkief";
    let dev = "hhgdkphkgelbkkpkmhipademihjdgfcd";
    let production = UnixListener::bind(dir.join(bundled)).unwrap();
    let development = UnixListener::bind(dir.join(dev)).unwrap();
    production.set_nonblocking(true).unwrap();
    development.set_nonblocking(true).unwrap();
    for (id, listener) in [
        (store, &production),
        (bundled, &production),
        (dev, &development),
    ] {
        let origin = format!("chrome-extension://{id}/");
        let _connection = connect_extension(home.path(), &origin).unwrap();
        listener.accept().unwrap();
    }
    for origin in [
        format!("chrome-extension://{store}"),
        format!("chrome-extension://{store}/extra/"),
        format!("https://{store}/"),
        format!("chrome-extension://{}/", "a".repeat(32)),
    ] {
        assert_eq!(
            connect_extension(home.path(), &origin).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }
}

#[test]
fn requires_desktop_permissions_switch_and_valid_extension_id() {
    let ctx = context(NodeKind::Standalone);
    assert!(!ctx.chrome.available(&ctx));
    let ctx = context(NodeKind::Desktop);
    assert!(ctx.chrome.available(&ctx));
    ctx.native_screen.send_replace(false);
    assert!(!ctx.chrome.available(&ctx));
    ctx.native_screen.send_replace(true);
    ctx.chrome.clear();
    assert!(!ctx.chrome.available(&ctx));
    assert!(socket_path(Path::new("/home"), "../../helper").is_err());
    assert!(socket_path(Path::new("/home"), &"p".repeat(32)).is_ok());
    assert!(socket_path(Path::new("/home"), &"z".repeat(32)).is_err());
}

#[tokio::test]
async fn duplicate_port_cannot_steal_identity_and_incompatible_profiles_cannot_bind() {
    let ctx = context(NodeKind::Desktop);
    let id = Uuid::new_v4();
    let _first = connect(&ctx, id, 1).await;
    let (node, mut duplicate) = UnixStream::pair().unwrap();
    post(
        &mut duplicate,
        json!({"profileId":id,"name":"Duplicate","version":"1","protocol":1}),
    )
    .await;
    assert!(native_port(ctx.clone(), node).await.is_err());
    assert_eq!(ctx.chrome.profiles().len(), 1);
    assert_eq!(ctx.chrome.profiles()[0]["compatible"], false);
    let (_tx, rx) = watch::channel(200);
    let mut session = client(&ctx, rx);
    write_json(
        &mut session,
        &json!({"kind":"bind","profileId":id,"newTab":true}),
    )
    .await
    .unwrap();
    assert!(read_json::<Value>(&mut session).await.unwrap()["error"].is_string());
}

#[tokio::test]
async fn distinct_ports_route_replies_by_binding_and_drop_late_input_at_expiry() {
    let ctx = context(NodeKind::Desktop);
    let a = Uuid::new_v4();
    let b = Uuid::new_v4();
    let mut work = connect(&ctx, a, 2).await;
    let mut personal = connect(&ctx, b, 2).await;
    let (tx, rx) = watch::channel(200);
    let mut first = client(&ctx, rx);
    let (_second_tx, rx) = watch::channel(300);
    let mut second = client(&ctx, rx);
    write_json(
        &mut first,
        &json!({"kind":"bind","profileId":a,"newTab":true,"title":"  机票\n比价  "}),
    )
    .await
    .unwrap();
    write_json(
        &mut second,
        &json!({"kind":"bind","profileId":b,"newTab":true}),
    )
    .await
    .unwrap();
    let left = next(&mut work).await;
    let right = next(&mut personal).await;
    assert_ne!(left["binding"], right["binding"]);
    assert_eq!(left["title"], "机票比价");
    assert!(right["title"].is_null());
    post(
        &mut personal,
        json!({"id":left["id"],"body":{"origin":"wrong"}}),
    )
    .await;
    post(
        &mut personal,
        json!({"id":right["id"],"body":{"origin":"personal"}}),
    )
    .await;
    post(&mut work, json!({"id":left["id"],"body":{"origin":"work"}})).await;
    assert_eq!(
        read_json::<Value>(&mut first).await.unwrap()["origin"],
        "work"
    );
    assert_eq!(
        read_json::<Value>(&mut second).await.unwrap()["origin"],
        "personal"
    );
    write_json(
        &mut first,
        &json!({"kind":"bind","binding":right["binding"],"method":"Page.getFrameTree"}),
    )
    .await
    .unwrap();
    let query = next(&mut work).await;
    assert_eq!(query["binding"], left["binding"]);
    assert_eq!(query["kind"], "cdp");
    write_json(&mut first, &json!({"method":"Input.insertText"}))
        .await
        .unwrap();
    tx.send_replace(100);
    let release = next(&mut work).await;
    assert_eq!(release["kind"], "release");
    assert_eq!(release["binding"], left["binding"]);
    post(
        &mut work,
        json!({"id":query["id"],"body":{"result":"late"}}),
    )
    .await;
    assert!(first.read_u8().await.is_err());
    write_json(&mut second, &json!({"method":"Page.getFrameTree"}))
        .await
        .unwrap();
    assert_eq!(next(&mut personal).await["binding"], right["binding"]);
    ctx.chrome.clear();
    assert!(
        timeout(Duration::from_secs(2), second.read_u8())
            .await
            .unwrap()
            .is_err()
    );
    assert!(ctx.chrome.profiles().is_empty());
}

#[tokio::test]
async fn rejects_oversized_frame_and_ambiguous_or_spoofed_tab_selection() {
    let (mut a, mut b) = UnixStream::pair().unwrap();
    a.write_u32_le(MAX_FRAME as u32 + 1).await.unwrap();
    assert!(read_native(&mut b).await.is_err());
    let ctx = context(NodeKind::Desktop);
    let id = Uuid::new_v4();
    let _peer = connect(&ctx, id, 2).await;
    for req in [
        json!({"kind":"bind","profileId":id,"tab":Uuid::new_v4(),"newTab":true}),
        json!({"kind":"bind","profileId":id,"newTab":false}),
        json!({"kind":"bind","profileId":id,"newTab":true,"binding":Uuid::new_v4()}),
        json!({"kind":"bind","profileId":id,"newTab":false,"tab":Uuid::new_v4(),"title":"Rename"}),
    ] {
        let (_tx, rx) = watch::channel(200);
        let mut session = client(&ctx, rx);
        write_json(&mut session, &req).await.unwrap();
        assert!(
            timeout(Duration::from_secs(2), session.read_u8())
                .await
                .unwrap()
                .is_err()
        );
    }
}

#[tokio::test]
async fn actions_are_bound_to_one_run_and_cannot_change_target_between_chunks() {
    let ctx = context(NodeKind::Desktop);
    let id = Uuid::new_v4();
    let mut peer = connect(&ctx, id, PROTOCOL).await;
    let (_tx, rx) = watch::channel(200);
    let request =
        json!({"kind":"action","profileId":id,"op":"content.export","args":{"format":"text"}});
    let mut session = client(&ctx, rx.clone());
    write_json(&mut session, &request).await.unwrap();
    let first = next(&mut peer).await;
    assert_eq!(first["run"], json!(Uuid::nil()));
    assert_eq!(first["op"], "content.export");
    post(
        &mut peer,
        json!({"id":first["id"],"body":{"next":"read","chunk":"YQ=="}}),
    )
    .await;
    assert_eq!(
        read_json::<Value>(&mut session).await.unwrap()["next"],
        "read"
    );
    write_json(
        &mut session,
        &json!({"kind":"action","op":"bookmarks.remove","binding":Uuid::new_v4(),"offset":1}),
    )
    .await
    .unwrap();
    let part = next(&mut peer).await;
    assert_eq!(part["kind"], "continue");
    assert_eq!(part["binding"], first["binding"]);
    assert_eq!(part["offset"], 1);
    assert!(part.get("op").is_none());
    post(
        &mut peer,
        json!({"id":part["id"],"body":{"result":{"size":1}}}),
    )
    .await;
    assert_eq!(
        read_json::<Value>(&mut session).await.unwrap()["result"]["size"],
        1
    );
    assert_eq!(next(&mut peer).await["kind"], "release");
    let (mut server, mut caller) = tokio::io::duplex(2048);
    write_json(&mut caller, &request).await.unwrap();
    assert!(serve(&ctx, &mut server, rx, None, None).await.is_err());
}
