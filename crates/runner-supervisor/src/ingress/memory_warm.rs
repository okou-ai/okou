use super::framing::{ContentEncodingPolicy, read_json_body, validate_json_control_request};
use super::{
    Bytes, Duration, Full, Incoming, IngressHandler, Request, Response, StatusCode, response,
};
use api_contracts::generated::types::webhooks::run::storages::memory_archive::ResponseArchive;
use runner_executor::executor::ExecutorConfig;
use runner_host::paths::HomePaths;
use runner_storage::SandboxOpReporter;
use runner_storage::storage_cache::{StorageCacheBackgroundFillCoordinator, decoded::DecodedCache};

const MAX_BODY: usize = 8192;
const BODY_TIMEOUT: Duration = Duration::from_secs(2);

pub(super) struct MemoryWarm {
    home: HomePaths,
    queue: StorageCacheBackgroundFillCoordinator,
    decoded: DecodedCache,
}

impl MemoryWarm {
    pub(super) fn new(config: &ExecutorConfig) -> Self {
        Self {
            home: config.home.clone(),
            queue: config.background_fill.clone(),
            decoded: config.decoded_cache.clone(),
        }
    }
}

impl IngressHandler {
    pub(super) async fn handle_memory_warm(
        &self,
        request: Request<Incoming>,
    ) -> Response<Full<Bytes>> {
        if let Err(status) =
            validate_json_control_request(&request, ContentEncodingPolicy::UnencodedOnly, MAX_BODY)
        {
            return response(status, "");
        }
        if !self.has_current_heartbeat_generation(&request) {
            return response(StatusCode::CONFLICT, "");
        }
        let Some(warm) = self.memory_warm.get() else {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        };
        let body = match read_json_body(request.into_body(), MAX_BODY, BODY_TIMEOUT, || {}).await {
            Ok(body) => body,
            Err(status) => return response(status, ""),
        };
        let Ok(archive) = serde_json::from_slice::<ResponseArchive>(&body) else {
            return response(StatusCode::BAD_REQUEST, "");
        };
        if archive.version_id.is_empty()
            || archive.version_id.len() > 4096
            || archive.archive_size == 0
            || !reqwest::Url::parse(&archive.archive_url).is_ok_and(|url| {
                url.scheme() == "https" && url.username().is_empty() && url.password().is_none()
            })
        {
            return response(StatusCode::BAD_REQUEST, "");
        }
        warm.queue.warm_committed_memory(
            warm.home.clone(),
            &archive.version_id,
            &archive.archive_url,
            archive.archive_size,
            warm.decoded.clone(),
            SandboxOpReporter::new(|_| std::future::ready(())),
        );
        response(StatusCode::ACCEPTED, "")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ingress::test_support::{HOST, RUNNER_VERSION, TOKEN};
    use crate::ingress::{
        HEARTBEAT_GENERATION_HEADER, IngressRuntime,
        tests::{namespace, request},
    };
    use runner_host::runner_process_identity::RunnerProcessIdentity;

    fn warm_request_head(
        identity: RunnerProcessIdentity,
        credential: &str,
        generation: u64,
    ) -> String {
        format!(
            "POST /runners/{}/control/memory-warm HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {credential}\r\n{HEARTBEAT_GENERATION_HEADER}: {generation}\r\n",
            identity.runner_id(),
        )
    }

    #[tokio::test]
    async fn memory_warm_checks_headers_before_generation_and_readiness() {
        let (_root, directory) = namespace();
        let identity = RunnerProcessIdentity::new(uuid::Uuid::from_u128(123), 7).unwrap();
        let runtime = IngressRuntime::start(
            directory.clone(),
            identity,
            HOST.into(),
            TOKEN,
            RUNNER_VERSION,
        )
        .await
        .unwrap();
        let socket = directory.join(format!("{}.sock", identity.runner_id()));
        for (generation, unavailable_status) in [(6, 409), (7, 503)] {
            let head = warm_request_head(identity, TOKEN, generation);
            let oversized = format!(
                "Content-Type: application/json\r\nContent-Length: {}\r\n\r\n",
                MAX_BODY + 1,
            );
            for (headers, expected_status) in [
                ("Content-Type: application/json\r\n\r\n", unavailable_status),
                ("\r\n", 400),
                (
                    "Content-Type: application/json\r\nUpgrade: websocket\r\n\r\n",
                    400,
                ),
                (
                    "Content-Type: application/json\r\nContent-Encoding: identity\r\n\r\n",
                    400,
                ),
                (
                    "Content-Type: application/json\r\nContent-Encoding: gzip\r\n\r\n",
                    400,
                ),
                (&oversized, 413),
            ] {
                let (status, _, _) = request(&socket, &format!("{head}{headers}")).await;
                assert_eq!(
                    status, expected_status,
                    "generation {generation}, {headers:?}"
                );
            }
            let wrong_method = head.replacen("POST", "GET", 1);
            assert_eq!(
                request(&socket, &format!("{wrong_method}\r\n")).await.0,
                405
            );
        }
        runtime.shutdown().await;
    }

    #[tokio::test]
    async fn authenticated_current_runner_warms_a_resident_memory_archive() {
        let (root, directory) = namespace();
        let home = HomePaths::with_root(root.path().join("home"));
        let version = "test-version";
        let storage = home.storage_cache_dir("memory", version);
        std::fs::create_dir_all(&storage).unwrap();
        let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        let mut archive = tar::Builder::new(encoder);
        let content = b"peer Memory cache";
        let mut header = tar::Header::new_gnu();
        header.set_size(content.len() as u64);
        header.set_mode(0o644);
        header.set_cksum();
        archive
            .append_data(&mut header, "peer.txt", &content[..])
            .unwrap();
        let bytes = archive.into_inner().unwrap().finish().unwrap();
        std::fs::write(storage.join("archive.tar.gz"), &bytes).unwrap();
        drop(runner_host::lock::open_lock_file(&home.storage_lock("memory", version)).unwrap());

        let identity = RunnerProcessIdentity::new(uuid::Uuid::from_u128(123), 7).unwrap();
        let runtime = IngressRuntime::start(
            directory.clone(),
            identity,
            HOST.into(),
            TOKEN,
            RUNNER_VERSION,
        )
        .await
        .unwrap();
        let queue = StorageCacheBackgroundFillCoordinator::new().unwrap();
        let decoded = DecodedCache::new(home.clone());
        assert!(
            runtime
                .handler
                .memory_warm
                .set(MemoryWarm {
                    home,
                    queue: queue.clone(),
                    decoded: decoded.clone(),
                })
                .is_ok()
        );
        let socket = directory.join(format!("{}.sock", identity.runner_id()));
        let json = serde_json::json!({
            "versionId": version,
            "archiveSize": bytes.len(),
            "archiveUrl": "https://storage.example/archive.tar.gz",
        })
        .to_string();
        let send = |credential: &str, generation| {
            format!(
                "{}Content-Type: application/json\r\nContent-Length: {}\r\n\r\n{json}",
                warm_request_head(identity, credential, generation),
                json.len(),
            )
        };
        assert_eq!(request(&socket, &send("wrong-token", 7)).await.0, 401);
        assert_eq!(request(&socket, &send(TOKEN, 6)).await.0, 409);
        let chunked = format!(
            "{}Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n",
            warm_request_head(identity, TOKEN, 7),
        );
        let oversized = " ".repeat(MAX_BODY + 1);
        assert_eq!(
            request(
                &socket,
                &format!("{chunked}{:x}\r\n{oversized}\r\n0\r\n\r\n", oversized.len()),
            )
            .await
            .0,
            413
        );
        assert_eq!(
            request(
                &socket,
                &format!(
                    "{chunked}{:x}\r\n{json}\r\n0\r\nx-test-trailer: value\r\n\r\n",
                    json.len()
                ),
            )
            .await
            .0,
            400
        );
        assert!(
            decoded
                .get_ready("memory", version)
                .await
                .unwrap()
                .is_none()
        );
        assert_eq!(request(&socket, &send(TOKEN, 7)).await.0, 202);
        tokio::time::timeout(Duration::from_secs(5), queue.wait_idle_for_test())
            .await
            .expect("peer warm should finish");
        let files = decoded.get_ready("memory", version).await.unwrap().unwrap();
        assert_eq!(files.files[0].content, content);
        runtime.shutdown().await;
        queue.shutdown().await;
        decoded.shutdown().await;
    }
}
