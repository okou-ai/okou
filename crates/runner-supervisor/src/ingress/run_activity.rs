//! Read-only live Run activity snapshot endpoint on the shared ingress socket.

use std::time::Duration;

use bytes::Bytes;
use http_body_util::Full;
use hyper::body::Incoming;
use hyper::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue, UPGRADE};
use hyper::{Method, Request, Response, StatusCode};
use runner_types::ids::RunId;

use super::{IngressHandler, has_empty_body, response};

const GENERATION_HEADER: &str = "x-okou-runner-heartbeat-generation";
const ACTIVITY_QUERY_TIMEOUT: Duration = Duration::from_secs(3);

impl IngressHandler {
    pub(super) async fn handle_run_activity(
        &self,
        request: Request<Incoming>,
        run_id: RunId,
    ) -> Response<Full<Bytes>> {
        if request.method() != Method::GET {
            return response(StatusCode::METHOD_NOT_ALLOWED, "");
        }
        if request.headers().contains_key(UPGRADE) || !has_empty_body(&request) {
            return response(StatusCode::BAD_REQUEST, "");
        }
        // The API treats 404 as a pre-activity Runner and uses its legacy DB
        // snapshot. This endpoint is present even when the assignment is unavailable.
        let mut generations = request.headers().get_all(GENERATION_HEADER).iter();
        if !matches!(
            (generations.next(), generations.next()),
            (Some(value), None) if value == &self.identity.heartbeat_generation().to_string()
        ) {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        }
        let Some((reader, runtime_dir)) = self
            .active_runs
            .get()
            .and_then(|active_runs| active_runs.activity_reader(run_id))
        else {
            return response(StatusCode::SERVICE_UNAVAILABLE, "");
        };
        match reader
            .read_activity_snapshot(&runtime_dir, ACTIVITY_QUERY_TIMEOUT)
            .await
        {
            Ok(bytes) => match String::from_utf8(bytes) {
                Ok(body) => {
                    let mut reply = response(StatusCode::OK, &body);
                    reply
                        .headers_mut()
                        .insert(CACHE_CONTROL, HeaderValue::from_static("no-store"));
                    reply
                        .headers_mut()
                        .insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
                    reply
                }
                Err(_) => response(StatusCode::SERVICE_UNAVAILABLE, ""),
            },
            Err(_) => response(StatusCode::SERVICE_UNAVAILABLE, ""),
        }
    }
}

#[cfg(test)]
mod tests {
    use std::io;
    use std::sync::Arc;

    use async_trait::async_trait;
    use runner_host::runner_process_identity::RunnerProcessIdentity;
    use runner_lifecycle::active_runs::ActiveRuns;
    use runner_provider::RunCancellationRegistry;
    use sandbox::GuestActivityReader;
    use tokio::sync::Notify;
    use uuid::Uuid;

    use super::*;
    use crate::ingress::IngressRuntime;
    use crate::ingress::test_support::{HOST, RUNNER_VERSION, TOKEN};
    use crate::ingress::tests::{namespace, request};

    struct StaticActivityReader {
        outcome: Result<Vec<u8>, io::ErrorKind>,
    }

    #[async_trait]
    impl GuestActivityReader for StaticActivityReader {
        async fn read_activity_snapshot(
            &self,
            _runtime_dir: &str,
            _timeout: Duration,
        ) -> io::Result<Vec<u8>> {
            match &self.outcome {
                Ok(bytes) => Ok(bytes.clone()),
                Err(kind) => Err(io::Error::new(*kind, "mock failure")),
            }
        }
    }

    fn activity_request(runner: RunnerProcessIdentity, run: RunId) -> String {
        format!(
            "GET /runners/{}/control/runs/{run}/activity HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {TOKEN}\r\n{GENERATION_HEADER}: {}\r\n\r\n",
            runner.runner_id(),
            runner.heartbeat_generation(),
        )
    }

    #[tokio::test]
    async fn run_activity_ingress_validates_auth_and_serves_attached_snapshot() {
        let (_root, directory) = namespace();
        let runner = RunnerProcessIdentity::new(Uuid::new_v4(), 5).unwrap();
        let runtime = IngressRuntime::start(
            directory.clone(),
            runner,
            HOST.into(),
            TOKEN,
            RUNNER_VERSION,
        )
        .await
        .unwrap();
        let active_runs = ActiveRuns::new(Arc::new(Notify::new()));
        let cancellations = RunCancellationRegistry::new();
        let run = RunId::new_v4();
        let _active_guard = active_runs.register(run, None, "vm0/default".into());
        runtime.enable_run_wss(active_runs.clone(), cancellations);

        let socket = directory.join(format!("{}.sock", runner.runner_id()));
        let req = activity_request(runner, run);

        // Unauthorized -> 401
        assert_eq!(
            request(&socket, &req.replace(TOKEN, "bad-token")).await.0,
            401
        );
        // A live endpoint with an unavailable assignment must stay distinct
        // from older Runners that answer 404 because they have no endpoint.
        assert_eq!(
            request(&socket, &req.replace(": 5\r\n", ": 9\r\n")).await.0,
            503
        );
        assert_eq!(request(&socket, &req).await.0, 503);

        let payload = br#"{"revision":"rev-1","entries":[]}"#.to_vec();
        let reader_guard = active_runs
            .attach_activity_reader(
                run,
                format!("/home/user/.vm0/guest-agent/runs/{run}"),
                Arc::new(StaticActivityReader {
                    outcome: Ok(payload.clone()),
                }),
            )
            .expect("attach reader");

        let (status, body, headers) = request(&socket, &req).await;
        assert_eq!(status, 200);
        assert_eq!(body.as_bytes(), payload.as_slice());
        assert!(headers.contains("content-type: application/json"));
        assert!(headers.contains("cache-control: no-store"));

        // A reader withdrawn while the Run finalizes is also unavailable.
        drop(reader_guard);
        assert_eq!(request(&socket, &req).await.0, 503);

        // The sandbox's ownership check can fail after lookup if it has
        // already moved on to a different assignment.
        let _err_guard = active_runs
            .attach_activity_reader(
                run,
                format!("/home/user/.vm0/guest-agent/runs/{run}"),
                Arc::new(StaticActivityReader {
                    outcome: Err(io::ErrorKind::NotFound),
                }),
            )
            .expect("attach error reader");
        assert_eq!(request(&socket, &req).await.0, 503);

        runtime.shutdown().await;
    }
}
