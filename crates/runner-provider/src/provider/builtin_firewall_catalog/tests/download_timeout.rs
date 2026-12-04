use std::io;
use std::task::Poll;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio_util::task::AbortOnDropHandle;

use super::*;
use crate::test_fixtures::raw_http::{join_raw_http_task, read_http_request};

const PEER_TIMEOUT: Duration = Duration::from_secs(5);
const LARGE_CATALOG_COUNT: usize = 4_000;

struct CatalogBodyPeer {
    // Request abort before releasing the remaining fixture fields.
    task: Option<AbortOnDropHandle<io::Result<()>>>,
    url: String,
    prefix_sent: oneshot::Receiver<()>,
    release_tail: Option<oneshot::Sender<bool>>,
}

impl CatalogBodyPeer {
    async fn start(body: Vec<u8>, initial: Option<Vec<u8>>) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let (prefix_sent, prefix_received) = oneshot::channel();
        let (release_tail, tail_released) = oneshot::channel();
        let task = tokio::spawn(async move {
            if let Some(initial) = initial {
                let (mut socket, _) = listener.accept().await?;
                read_http_request(&mut socket).await?;
                socket.write_all(&initial).await?;
            }

            let (mut socket, _) = listener.accept().await?;
            let request = read_http_request(&mut socket).await?;
            assert!(request.starts_with("GET /api/runners/builtin-firewalls "));
            let headers = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                body.len()
            );
            socket.write_all(headers.as_bytes()).await?;
            // A multi-megabyte prefix also exercises real socket backpressure:
            // its completed write requires the production body reader to run.
            let prefix_len = body.len() / 2;
            socket.write_all(&body[..prefix_len]).await?;
            prefix_sent.send(()).unwrap();
            if tail_released.await.unwrap() {
                socket.write_all(&body[prefix_len..]).await?;
            } else {
                let mut byte = [0];
                assert_eq!(socket.read(&mut byte).await?, 0);
            }
            Ok(())
        });
        Self {
            url,
            prefix_sent: prefix_received,
            release_tail: Some(release_tail),
            task: Some(AbortOnDropHandle::new(task)),
        }
    }

    fn api(&self) -> ApiClient {
        ApiClient::new(
            HttpClient::new(HttpClientConfig {
                api_url: self.url.clone(),
                vercel_bypass: None,
                client_session_id: "catalog-download-timeout-test".to_string(),
                runner_version: env!("CARGO_PKG_VERSION"),
            })
            .unwrap(),
            "private-runner-token".to_string(),
        )
    }

    async fn wait_for_prefix<F>(&mut self, mut refresh: Pin<&mut F>)
    where
        F: Future<Output = ProviderResult<Option<ValidatedCatalog>>>,
    {
        tokio::time::timeout(PEER_TIMEOUT, async {
            tokio::select! {
                result = refresh.as_mut() => panic!("refresh finished before the body prefix: {result:?}"),
                result = &mut self.prefix_sent => result.unwrap(),
            }
        })
        .await
        .expect("peer prefix must finish on running time");
        std::future::poll_fn(|cx| {
            assert!(refresh.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        })
        .await;
    }

    fn release(&mut self, finish_body: bool) {
        self.release_tail.take().unwrap().send(finish_body).unwrap();
    }

    async fn finish(mut self) {
        join_raw_http_task(self.task.take().unwrap().detach(), "catalog body peer")
            .await
            .unwrap();
    }
}

// Each wire entry uses the same name for its map key and firewall name.
// Serialize the shared APIs once while still emitting each complete firewall.
fn catalog_body_with_shared_apis(
    catalog: &BuiltinFirewallCatalog,
    names: impl Iterator<Item = String>,
    apis: &[FirewallApi],
) -> Vec<u8> {
    let apis = serde_json::to_vec(apis).unwrap();
    let mut body = Vec::new();
    body.extend_from_slice(b"{\"catalogDigest\":");
    serde_json::to_writer(&mut body, &catalog.catalog_digest).unwrap();
    body.extend_from_slice(b",\"catalogVersion\":");
    serde_json::to_writer(&mut body, &catalog.catalog_version).unwrap();
    body.extend_from_slice(b",\"firewalls\":{");
    for (index, name) in names.enumerate() {
        if index != 0 {
            body.push(b',');
        }
        serde_json::to_writer(&mut body, &name).unwrap();
        body.extend_from_slice(b":{\"name\":");
        serde_json::to_writer(&mut body, &name).unwrap();
        body.extend_from_slice(b",\"apis\":");
        body.extend_from_slice(&apis);
        body.push(b'}');
    }
    body.extend_from_slice(b"}}");
    body
}

#[test]
fn shared_api_catalog_body_matches_canonical_serialization() {
    let mut expected = catalog("template");
    expected.catalog_version.push_str("-\"-\\-界");
    let firewall = expected.firewalls.remove("template").unwrap();
    for count in [0, 1, 3] {
        expected.firewalls = (0..count)
            .rev()
            .map(|index| {
                let mut entry = firewall.clone();
                entry.name = format!("connector-{index:04}");
                (entry.name.clone(), entry)
            })
            .collect();
        assert_eq!(
            catalog_body_with_shared_apis(
                &expected,
                expected.firewalls.keys().cloned(),
                &firewall.apis,
            ),
            serde_json::to_vec(&expected).unwrap()
        );
    }
}

fn large_catalog_names() -> impl Iterator<Item = String> {
    (0..LARGE_CATALOG_COUNT).map(|index| format!("connector-{index:04}"))
}

fn large_catalog() -> (BuiltinFirewallCatalog, Vec<u8>) {
    let mut expected = catalog("template");
    let firewall = expected.firewalls.get_mut("template").unwrap();
    firewall.apis[0].permissions.as_mut().unwrap()[0].rules = (0..32)
        .map(|rule| format!("GET /resources/{rule}/records/{}", "a".repeat(64)))
        .collect();
    let body = catalog_body_with_shared_apis(
        &expected,
        large_catalog_names(),
        &expected.firewalls["template"].apis,
    );
    assert!(body.len() > 10 * 1024 * 1024);
    assert!(u64::try_from(body.len()).unwrap() < BUILTIN_FIREWALL_CATALOG_MAX_BYTES);
    (expected, body)
}

// The real request/body future stays owned and unpolled while only its armed
// timer is advanced. Socket setup, prefix I/O, completion and cleanup run with
// the clock resumed, so kernel I/O cannot lose a race to automatic advancement.
async fn advance_download_time(elapsed: Duration) {
    tokio::time::pause();
    tokio::time::advance(elapsed).await;
    tokio::time::resume();
}

#[tokio::test]
async fn initial_refresh_publishes_large_body_after_delayed_download() {
    let (mut expected, body) = large_catalog();
    let mut peer = CatalogBodyPeer::start(body, None).await;
    let api = peer.api();
    let dir = tempfile::tempdir().unwrap();
    let cache_path = dir.path().join("catalog.json");
    let lock_path = dir.path().join("catalog.lock");
    let cancel = CancellationToken::new();
    let refresh = run_initial_refresh(&api, &cache_path, &lock_path, &cancel);
    tokio::pin!(refresh);

    peer.wait_for_prefix(refresh.as_mut()).await;
    assert!(!cache_path.exists(), "partial policy must not publish");
    advance_download_time(Duration::from_secs(15)).await;
    peer.release(true);
    tokio::time::timeout(PEER_TIMEOUT, refresh)
        .await
        .expect("complete large catalog must publish")
        .unwrap();

    // Publication already validated the full catalog. Read the actual file under
    // the same safety bounds and check its complete contents against the input.
    let content = runner_host::state_file::read_to_string(
        &cache_path,
        BUILTIN_FIREWALL_CATALOG_MAX_BYTES,
        runner_host::state_file::OwnerCheck::CurrentEuidNoUntrustedWrites,
    )
    .await
    .unwrap()
    .expect("refresh should publish the cache");
    let cache: BuiltinFirewallCatalogCache = serde_json::from_str(&content).unwrap();
    drop(content);
    assert_eq!(
        cache.schema_version,
        BUILTIN_FIREWALL_CATALOG_CACHE_SCHEMA_VERSION
    );
    assert!(!cache.updated_at.is_empty());
    assert_eq!(cache.catalog_digest, expected.catalog_digest);
    assert_eq!(cache.catalog_version, expected.catalog_version);
    assert_eq!(cache.firewalls.len(), LARGE_CATALOG_COUNT);
    let mut firewall = expected.firewalls.remove("template").unwrap();
    for ((key, actual), name) in cache.firewalls.iter().zip(large_catalog_names()) {
        assert_eq!(key, &name);
        firewall.name = name;
        assert_eq!(actual, &firewall, "cached firewall {key}");
    }
    peer.finish().await;
}

#[tokio::test]
async fn incomplete_large_body_times_out_and_preserves_last_good_cache() {
    let (_, body) = large_catalog();
    let body_len = u64::try_from(body.len()).unwrap();
    let mut peer = CatalogBodyPeer::start(body, Some(catalog_response())).await;
    let api = peer.api();
    let dir = tempfile::tempdir().unwrap();
    let cache_path = dir.path().join("catalog.json");
    let lock_path = dir.path().join("catalog.lock");
    let cancel = CancellationToken::new();
    run_initial_refresh(&api, &cache_path, &lock_path, &cancel)
        .await
        .unwrap();
    let original = tokio::fs::read(&cache_path).await.unwrap();
    let refresh = refresh_once(&api, &cache_path, &lock_path, cancel.clone(), None);
    tokio::pin!(refresh);

    peer.wait_for_prefix(refresh.as_mut()).await;
    advance_download_time(Duration::from_secs(61)).await;
    let error = tokio::time::timeout(PEER_TIMEOUT, refresh)
        .await
        .expect("incomplete catalog must retain a finite total deadline")
        .unwrap_err();
    let ProviderError::ApiBodyRead(error) = error else {
        panic!("expected response-body timeout, got {error}");
    };
    assert_eq!(error.failure_cause, ApiTransportCause::Timeout);
    assert_eq!(error.status.as_u16(), 200);
    assert_eq!(error.content_length, Some(body_len));
    assert!(error.received_bytes > 0 && error.received_bytes < body_len);
    assert_eq!(tokio::fs::read(&cache_path).await.unwrap(), original);
    peer.release(false);
    peer.finish().await;
}

#[tokio::test]
async fn cancellation_interrupts_large_body_before_download_deadline() {
    let (_, body) = large_catalog();
    let mut peer = CatalogBodyPeer::start(body, None).await;
    let api = peer.api();
    let dir = tempfile::tempdir().unwrap();
    let cache_path = dir.path().join("catalog.json");
    let lock_path = dir.path().join("catalog.lock");
    let cancel = CancellationToken::new();
    let refresh = run_initial_refresh(&api, &cache_path, &lock_path, &cancel);
    tokio::pin!(refresh);

    peer.wait_for_prefix(refresh.as_mut()).await;
    cancel.cancel();
    assert!(
        tokio::time::timeout(PEER_TIMEOUT, refresh)
            .await
            .expect("cancellation must interrupt the incomplete response")
            .is_err()
    );
    assert!(
        !cache_path.exists(),
        "cancelled partial policy must not publish"
    );
    peer.release(false);
    peer.finish().await;
}
