use super::{
    Bytes, Duration, Full, Incoming, IngressHandler, Method, Request, Response, StatusCode,
    response,
};
use http_body_util::{BodyExt, Limited};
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

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct MemoryArchive {
    version_id: String,
    archive_size: u64,
    archive_url: String,
}

impl IngressHandler {
    pub(super) async fn handle_memory_warm(
        &self,
        request: Request<Incoming>,
    ) -> Response<Full<Bytes>> {
        if request.method() != Method::POST {
            return response(StatusCode::METHOD_NOT_ALLOWED, "");
        }
        if !self.has_current_heartbeat_generation(&request) {
            return response(StatusCode::CONFLICT, "");
        }
        let Some(warm) = self.memory_warm.get() else {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        };
        if request.headers().contains_key("upgrade")
            || request
                .headers()
                .get("content-type")
                .is_none_or(|v| v != "application/json")
        {
            return response(StatusCode::BAD_REQUEST, "");
        }
        let body = match tokio::time::timeout(
            BODY_TIMEOUT,
            Limited::new(request.into_body(), MAX_BODY).collect(),
        )
        .await
        {
            Ok(Ok(body)) => body.to_bytes(),
            Ok(Err(error)) if error.is::<http_body_util::LengthLimitError>() => {
                return response(StatusCode::PAYLOAD_TOO_LARGE, "");
            }
            Ok(Err(_)) => return response(StatusCode::BAD_REQUEST, ""),
            Err(_) => return response(StatusCode::REQUEST_TIMEOUT, ""),
        };
        let Ok(archive) = serde_json::from_slice::<MemoryArchive>(&body) else {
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
        IngressRuntime,
        tests::{namespace, request},
    };
    use runner_host::runner_process_identity::RunnerProcessIdentity;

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
        let send = |credential: &str, generation, body: &str| {
            format!(
                "POST /runners/{}/control/memory-warm HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {credential}\r\nx-okou-runner-heartbeat-generation: {generation}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{body}",
                identity.runner_id(),
                body.len(),
            )
        };
        assert_eq!(
            request(&socket, &send("wrong-token", 7, &json)).await.0,
            401
        );
        assert_eq!(request(&socket, &send(TOKEN, 6, &json)).await.0, 409);
        assert_eq!(
            request(&socket, &send(TOKEN, 7, &" ".repeat(MAX_BODY + 1)))
                .await
                .0,
            413
        );
        assert!(
            decoded
                .get_ready("memory", version)
                .await
                .unwrap()
                .is_none()
        );
        assert_eq!(request(&socket, &send(TOKEN, 7, &json)).await.0, 202);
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
