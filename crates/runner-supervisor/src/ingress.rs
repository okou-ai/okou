//! Host ingress with startup-only public reachability validation.
//! Caddy's runtime availability never acquires or cancels Run ownership.
//! All control routes use service authentication. Sandbox routes use scoped credentials. Caddy
//! terminates TLS and preserves the original URI.

pub(crate) mod dispatch;
mod dispatch_telemetry;
mod framing;
mod memory_warm;
mod route;
mod run_activity;
mod run_control;
mod run_wss;

use std::convert::Infallible;
use std::io::{self, Read};
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use api_contracts::generated::constants::runners::HEARTBEAT_GENERATION_HEADER;
use bytes::Bytes;
use framing::{
    ContentEncodingPolicy, read_json_body, validate_empty_control_request,
    validate_json_control_request,
};
use http_body_util::Full;
use hyper::body::Incoming;
use hyper::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use route::{ControlRoute, IngressRoute};
use runner_host::runner_ingress_socket::RunnerIngressSocket;
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_lifecycle::active_runs::ActiveRuns;
use runner_network::axiom_ingest::{AxiomIngest, IngestGuard};
use runner_provider::RunControlRegistry;
use runner_types::ids::RunId;
use subtle::ConstantTimeEq;
use tokio::task::{JoinHandle, JoinSet};
use tokio_util::sync::CancellationToken;

const MAX_CONNECTIONS: usize = 32;
const HEALTH_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_HEALTH_RESPONSE_BYTES: usize = 2;

/// Required only for official, non-local Runner startup.
pub struct IngressConfig {
    pub directory: PathBuf,
    pub hostname: String,
    pub token: String,
}

struct IngressHandler {
    identity: RunnerProcessIdentity,
    runner_prefix: String,
    hostname: String,
    token: String,
    runner_version: &'static str,
    dispatch: OnceLock<dispatch::DispatchIntake>,
    dispatch_telemetry: OnceLock<tokio::sync::mpsc::Sender<dispatch_telemetry::Operation>>,
    memory_warm: OnceLock<memory_warm::MemoryWarm>,
    run_control: OnceLock<runner_provider::RunControl>,
    active_runs: OnceLock<ActiveRuns>,
    run_wss: OnceLock<Arc<run_wss::RunWebSocket>>,
}

impl IngressHandler {
    fn new(
        identity: RunnerProcessIdentity,
        hostname: String,
        token: &str,
        runner_version: &'static str,
    ) -> Self {
        Self {
            identity,
            runner_prefix: format!("/runners/{}/", identity.runner_id()),
            hostname,
            token: token.to_owned(),
            runner_version,
            dispatch: OnceLock::new(),
            dispatch_telemetry: OnceLock::new(),
            memory_warm: OnceLock::new(),
            run_control: OnceLock::new(),
            active_runs: OnceLock::new(),
            run_wss: OnceLock::new(),
        }
    }

    async fn check_public(&self) -> io::Result<()> {
        let client = reqwest::Client::builder()
            .https_only(true)
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(HEALTH_TIMEOUT)
            .build()
            .map_err(io::Error::other)?;
        self.check(&client, &self.url()).await
    }

    fn url(&self) -> String {
        format!(
            "https://{}{}control/health",
            self.hostname, self.runner_prefix
        )
    }

    async fn check(&self, client: &reqwest::Client, url: &str) -> io::Result<()> {
        let mut response = client
            .get(url)
            .bearer_auth(&self.token)
            .send()
            .await
            .map_err(io::Error::other)?;
        if response.status() != StatusCode::OK {
            return Err(io::Error::other(format!(
                "public Runner health returned {}",
                response.status()
            )));
        }
        let mut body = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(io::Error::other)? {
            if body.len().saturating_add(chunk.len()) > MAX_HEALTH_RESPONSE_BYTES {
                return Err(io::Error::other(
                    "public Runner health response is too large",
                ));
            }
            body.extend_from_slice(&chunk);
        }
        if body != b"ok" {
            return Err(io::Error::other("public Runner health did not return ok"));
        }
        Ok(())
    }

    async fn handle(&self, request: Request<Incoming>) -> Response<Full<Bytes>> {
        let Some(route) = IngressRoute::classify(request.uri(), &self.runner_prefix) else {
            return response(StatusCode::NOT_FOUND, "");
        };
        if !self.matches_host(&request) {
            return response(StatusCode::NOT_FOUND, "");
        }
        match route {
            IngressRoute::SandboxWebSocket(run_id) => self.handle_run_wss(request, run_id),
            IngressRoute::Control(control) => self.handle_control(request, control).await,
        }
    }

    async fn handle_control(
        &self,
        request: Request<Incoming>,
        control: ControlRoute,
    ) -> Response<Full<Bytes>> {
        if matches!(control, ControlRoute::WssTicket(_)) && self.run_wss.get().is_none() {
            return response(StatusCode::NOT_FOUND, "");
        }
        if !self.has_service_auth(&request) {
            return response(StatusCode::UNAUTHORIZED, "");
        }
        match control {
            ControlRoute::Health => {
                if let Err(status) = validate_empty_control_request(&request, Method::GET) {
                    return response(status, "");
                }
                response(StatusCode::OK, "ok")
            }
            ControlRoute::MemoryWarm => self.handle_memory_warm(request).await,
            ControlRoute::Batch(route) => self.handle_run_control(request, route).await,
            ControlRoute::Activity(run_id) => self.handle_run_activity(request, run_id).await,
            ControlRoute::WssTicket(run_id) => self.handle_run_wss_ticket(request, run_id).await,
            ControlRoute::Dispatch(run_id) => {
                let attempt_id = dispatch_telemetry::attempt_id(request.headers());
                let mut timing = dispatch::DispatchTiming::start(self.runner_version);
                let result = self.handle_dispatch(request, run_id, &mut timing).await;
                let reply = match result {
                    Ok(verdict) => self.dispatch_response(run_id, verdict),
                    Err(status) => response(status, ""),
                };
                if let Some(queue) = self.dispatch_telemetry.get() {
                    let op = dispatch_telemetry::Operation::new(
                        self.identity,
                        run_id,
                        attempt_id,
                        timing,
                        result,
                        reply.status(),
                    );
                    if queue.try_send(op).is_err() {
                        tracing::warn!("dispatch telemetry queue unavailable");
                    }
                }
                reply
            }
        }
    }

    fn matches_host(&self, request: &Request<Incoming>) -> bool {
        let host = request.headers().get("host").and_then(|v| v.to_str().ok());
        request.headers().get_all("host").iter().count() == 1
            && host.is_some_and(|host| {
                host == self.hostname || host == format!("{}:443", self.hostname)
            })
    }

    fn has_service_auth(&self, request: &Request<Incoming>) -> bool {
        let credential = request
            .headers()
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.strip_prefix("Bearer "));
        request.headers().get_all("authorization").iter().count() == 1
            && credential.is_some_and(|credential| {
                bool::from(credential.as_bytes().ct_eq(self.token.as_bytes()))
            })
    }

    fn has_current_heartbeat_generation(&self, request: &Request<Incoming>) -> bool {
        let mut generations = request
            .headers()
            .get_all(HEARTBEAT_GENERATION_HEADER)
            .iter();
        matches!(
            (generations.next(), generations.next()),
            (Some(value), None) if value == &self.identity.heartbeat_generation().to_string()
        )
    }

    async fn handle_dispatch(
        &self,
        request: Request<Incoming>,
        run_id: RunId,
        timing: &mut dispatch::DispatchTiming,
    ) -> Result<dispatch::Disposition, StatusCode> {
        let gzip = validate_json_control_request(
            &request,
            ContentEncodingPolicy::AllowGzip,
            dispatch::MAX_BODY,
        )?;
        let Some(intake) = self.dispatch.get() else {
            return Ok(dispatch::Disposition::Unknown);
        };
        let Some(permit) = intake.try_reserve() else {
            return Ok(dispatch::Disposition::Busy);
        };
        let read_started = Instant::now();
        let mut first_data_at = None;
        let mut last_data_at = None;
        let read = read_json_body(
            request.into_body(),
            dispatch::MAX_BODY,
            Duration::from_secs(5),
            || {
                let received_at = Instant::now();
                first_data_at.get_or_insert(received_at);
                last_data_at = Some(received_at);
            },
        )
        .await;
        timing.body_read_ms = Some(read_started.elapsed().as_secs_f64() * 1000.0);
        timing.body_first_frame_ms =
            first_data_at.map(|at| at.duration_since(read_started).as_secs_f64() * 1000.0);
        let bytes = read?;
        timing.body_first_to_last_frame_ms = first_data_at
            .zip(last_data_at)
            .map(|(first, last)| last.duration_since(first).as_secs_f64() * 1000.0);
        let bytes = if gzip {
            let started = Instant::now();
            let decoded = decode_dispatch_gzip(&bytes);
            timing.body_gzip_decode_ms = Some(started.elapsed().as_secs_f64() * 1000.0);
            decoded?
        } else {
            bytes
        };
        let verdict = intake
            .submit(
                self.identity,
                run_id,
                &bytes,
                permit,
                dispatch::now_ms(),
                timing,
            )
            .await;
        Ok(verdict)
    }

    fn dispatch_response(
        &self,
        run_id: RunId,
        disposition: dispatch::Disposition,
    ) -> Response<Full<Bytes>> {
        let body = serde_json::json!({
            "runnerId": self.identity.runner_id(),
            "heartbeatGeneration": self.identity.heartbeat_generation(),
            "runId": run_id,
            "disposition": disposition.as_str(),
        })
        .to_string();
        let status = if matches!(
            disposition,
            dispatch::Disposition::Busy | dispatch::Disposition::HomeBusy
        ) {
            StatusCode::TOO_MANY_REQUESTS
        } else {
            StatusCode::OK
        };
        uncached_json_response(status, &body)
    }
}

fn decode_dispatch_gzip(bytes: &[u8]) -> Result<Vec<u8>, StatusCode> {
    let mut decoder = flate2::bufread::GzDecoder::new(bytes);
    let mut decoded = Vec::new();
    let result = (&mut decoder)
        .take(dispatch::MAX_BODY as u64 + 1)
        .read_to_end(&mut decoded);
    if decoded.len() > dispatch::MAX_BODY {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }
    if result.is_err() || !decoder.into_inner().is_empty() {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(decoded)
}

fn response(status: StatusCode, body: &str) -> Response<Full<Bytes>> {
    let mut result = Response::new(Full::new(Bytes::copy_from_slice(body.as_bytes())));
    *result.status_mut() = status;
    result.headers_mut().insert(
        "connection",
        hyper::header::HeaderValue::from_static("close"),
    );
    result.headers_mut().insert(
        "content-type",
        hyper::header::HeaderValue::from_static("text/plain; charset=utf-8"),
    );
    result
}

fn uncached_json_response(status: StatusCode, body: &str) -> Response<Full<Bytes>> {
    let mut result = response(status, body);
    let headers = result.headers_mut();
    headers.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
    headers.insert(CACHE_CONTROL, HeaderValue::from_static("no-store"));
    result
}

/// Owned by startup and then the running reactor, independently of Caddy.
pub struct IngressRuntime {
    handler: Arc<IngressHandler>,
    cancel: CancellationToken,
    task: Option<JoinHandle<()>>,
    telemetry: Option<IngestGuard>,
}

impl IngressRuntime {
    pub async fn start(
        directory: PathBuf,
        identity: RunnerProcessIdentity,
        hostname: String,
        token: &str,
        runner_version: &'static str,
    ) -> io::Result<Self> {
        if !canonical_hostname(&hostname) || token.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Runner ingress requires a canonical public hostname and service credential",
            ));
        }
        let handler = Arc::new(IngressHandler::new(
            identity,
            hostname,
            token,
            runner_version,
        ));
        let socket = tokio::task::spawn_blocking(move || {
            RunnerIngressSocket::bind(&directory, identity.runner_id())
        })
        .await
        .map_err(io::Error::other)??;
        let mut runtime = Self {
            handler: handler.clone(),
            cancel: CancellationToken::new(),
            task: None,
            telemetry: None,
        };
        let cancel = runtime.cancel.clone();
        runtime.task = Some(tokio::spawn(async move {
            let mut connections = JoinSet::new();
            let mut expiry_tick = tokio::time::interval(Duration::from_secs(1));
            expiry_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    biased;
                    () = cancel.cancelled() => break,
                    _ = expiry_tick.tick() => {
                        if let Some(intake) = handler.dispatch.get() {
                            intake.expire(dispatch::now_ms());
                        }
                    },
                    Some(_) = connections.join_next(), if !connections.is_empty() => {},
                    accepted = socket.accept() => {
                        let stream = match accepted {
                            Ok(stream) => stream,
                            Err(error) => { tracing::warn!(%error, "Runner ingress accept failed"); break; }
                        };
                        if connections.len() >= MAX_CONNECTIONS { continue; }
                        let handler = handler.clone();
                        connections.spawn(async move {
                            let service = service_fn(move |request| {
                                let handler = handler.clone();
                                async move { Ok::<_, Infallible>(handler.handle(request).await) }
                            });
                            // Bounded HTTP requests; the same transport
                            // supports upgrades when a real application owns one.
                            let _ = http1::Builder::new()
                                .timer(TokioTimer::new())
                                .header_read_timeout(Duration::from_secs(5))
                                .max_buf_size(8192)
                                .keep_alive(false)
                                .serve_connection(TokioIo::new(stream), service)
                                .with_upgrades().await;
                        });
                    }
                }
            }
            cancel.cancel();
            connections.abort_all();
            while connections.join_next().await.is_some() {}
            if let Some(run_wss) = handler.run_wss.get() {
                run_wss.join().await;
            }
            drop(socket);
        }));
        Ok(runtime)
    }

    /// Called once before the first Running publication, never as a watchdog.
    pub async fn check_public_health(&self) -> io::Result<()> {
        self.handler.check_public().await
    }

    pub(crate) fn enable_dispatch_telemetry(&mut self, ingest: AxiomIngest) {
        let (queue, guard) = ingest.spawn(256, Duration::from_secs(1));
        assert!(
            self.handler.dispatch_telemetry.set(queue).is_ok(),
            "dispatch telemetry configured once"
        );
        self.telemetry = Some(guard);
    }

    pub(crate) fn enable_dispatch(&self, intake: dispatch::DispatchIntake) {
        assert!(
            self.handler.dispatch.set(intake).is_ok(),
            "dispatch intake configured once"
        );
    }

    pub(crate) fn enable_memory_warm(&self, config: &runner_executor::executor::ExecutorConfig) {
        assert!(
            self.handler
                .memory_warm
                .set(memory_warm::MemoryWarm::new(config))
                .is_ok(),
            "memory warm configured once"
        );
    }

    pub(crate) fn enable_run_control(&self, control: runner_provider::RunControl) {
        assert!(
            self.handler.run_control.set(control).is_ok(),
            "run control configured once"
        );
    }

    pub(crate) fn enable_run_wss(
        &self,
        active_runs: ActiveRuns,
        cancellations: RunControlRegistry,
    ) {
        let _ = self.handler.active_runs.set(active_runs.clone());
        let run_wss = run_wss::RunWebSocket::new(active_runs, cancellations, self.cancel.clone());
        assert!(
            self.handler.run_wss.set(Arc::new(run_wss)).is_ok(),
            "Run WSS configured once"
        );
    }

    #[cfg(test)]
    pub(crate) async fn check_public_health_with_client(
        &self,
        client: &reqwest::Client,
    ) -> io::Result<()> {
        self.handler.check(client, &self.handler.url()).await
    }

    pub async fn shutdown(mut self) {
        self.cancel.cancel();
        if let Some(task) = self.task.take() {
            let _ = task.await;
        }
        if let Some(guard) = self.telemetry.take() {
            guard.shutdown().await;
        }
    }
}

impl Drop for IngressRuntime {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(task) = &self.task {
            task.abort();
        }
    }
}

fn canonical_hostname(value: &str) -> bool {
    let labels: Vec<_> = value.split('.').collect();
    value.len() <= 253
        && labels.len() >= 2
        && labels.iter().all(|label| {
            !label.is_empty()
                && label.len() <= 63
                && label
                    .bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
                && label
                    .as_bytes()
                    .first()
                    .is_some_and(u8::is_ascii_alphanumeric)
                && label
                    .as_bytes()
                    .last()
                    .is_some_and(u8::is_ascii_alphanumeric)
        })
        && labels
            .last()
            .is_some_and(|label| label.as_bytes().first().is_some_and(u8::is_ascii_lowercase))
        && ![
            "localhost",
            "local",
            "internal",
            "home.arpa",
            "invalid",
            "test",
            "example",
        ]
        .iter()
        .any(|suffix| value == *suffix || value.ends_with(&format!(".{suffix}")))
}

#[cfg(test)]
mod tests;

#[cfg(test)]
pub(crate) mod test_support;
