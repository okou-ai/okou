//! Real loopback HTTP recording and explicit response gates.

use std::sync::{
    Arc, Mutex, MutexGuard,
    atomic::{AtomicUsize, Ordering},
};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;
use tokio_util::task::AbortOnDropHandle;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RecordedRequest {
    pub path: String,
    pub authorization: Option<String>,
    pub content_type: Option<String>,
    pub client_request_id: Option<String>,
    pub body: String,
}

pub fn event_request_sequences(request: &RecordedRequest) -> Result<Vec<u32>, String> {
    use serde_json::value::RawValue;
    use std::collections::BTreeMap;

    #[derive(serde::Deserialize)]
    struct EventRequest<'a> {
        #[serde(borrow)]
        events: Vec<BTreeMap<String, &'a RawValue>>,
    }

    // Serde structs also accept positional arrays; this HTTP boundary requires
    // an object. Acknowledgement observation needs only sequence metadata, not
    // owned multi-MiB contents. Callers still assert complete parsed payloads.
    if !request.body.trim_start().starts_with('{') {
        return Err("event request omitted events array".into());
    }
    let body: EventRequest<'_> = serde_json::from_str(&request.body)
        .map_err(|error| format!("parse event request body: {error}"))?;
    body.events
        .into_iter()
        .map(|event| {
            let invalid = || "event omitted a u32 sequenceNumber".to_string();
            let sequence = event.get("sequenceNumber").ok_or_else(invalid)?;
            serde_json::from_str(sequence.get()).map_err(|_| invalid())
        })
        .collect()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RecordedHttpEvent {
    Request(RecordedRequest),
    Response { path: String, status: u16 },
}

pub struct RecordingServer {
    // Request abort before releasing the remaining fixture fields.
    _handle: AbortOnDropHandle<()>,
    pub base_url: String,
    events: Arc<Mutex<Vec<RecordedHttpEvent>>>,
}

impl RecordingServer {
    pub async fn start(ably_status: u16, ably_response_delay: Duration) -> Result<Self, String> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|e| format!("bind recording server: {e}"))?;
        let addr = listener
            .local_addr()
            .map_err(|e| format!("recording server local_addr: {e}"))?;
        let events = Arc::new(Mutex::new(Vec::new()));
        let task_events = Arc::clone(&events);
        let handle = tokio::spawn(async move {
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    accepted = listener.accept() => {
                        let Ok((mut socket, _peer)) = accepted else { break };
                        let connection_events = Arc::clone(&task_events);
                        connections.spawn(async move {
                            let Ok(request) = read_http_request(&mut socket).await else {
                                let _ = write_http_response(&mut socket, 400).await;
                                return;
                            };
                            let status = if request.path.starts_with("/channels/") {
                                ably_status
                            } else {
                                200
                            };
                            let path = request.path.clone();
                            push_recorded_event(&connection_events, RecordedHttpEvent::Request(request));
                            if path.starts_with("/channels/") && !ably_response_delay.is_zero() {
                                tokio::time::sleep(ably_response_delay).await;
                            }
                            let _ = write_http_response(&mut socket, status).await;
                            push_recorded_event(
                                &connection_events,
                                RecordedHttpEvent::Response { path, status },
                            );
                        });
                    }
                    _ = connections.join_next(), if !connections.is_empty() => {}
                }
            }
        });

        Ok(Self {
            base_url: format!("http://{addr}"),
            events,
            _handle: AbortOnDropHandle::new(handle),
        })
    }

    fn lock_events(&self) -> Result<MutexGuard<'_, Vec<RecordedHttpEvent>>, String> {
        self.events
            .lock()
            .map_err(|_| "recording server event mutex poisoned".to_string())
    }

    pub fn events(&self) -> Result<Vec<RecordedHttpEvent>, String> {
        self.lock_events().map(|events| events.clone())
    }

    pub fn requests(&self) -> Result<Vec<RecordedRequest>, String> {
        Ok(self
            .events()?
            .into_iter()
            .filter_map(|event| match event {
                RecordedHttpEvent::Request(request) => Some(request),
                RecordedHttpEvent::Response { .. } => None,
            })
            .collect())
    }

    /// Consume the recording after all request producers have finished.
    pub fn into_requests(self) -> Result<Vec<RecordedRequest>, String> {
        let events = std::mem::take(&mut *self.lock_events()?);
        Ok(events
            .into_iter()
            .filter_map(|event| match event {
                RecordedHttpEvent::Request(request) => Some(request),
                RecordedHttpEvent::Response { .. } => None,
            })
            .collect())
    }
}

pub struct ControlledRequest {
    pub request: RecordedRequest,
    response: oneshot::Sender<u16>,
}

impl ControlledRequest {
    pub fn respond(self, status: u16) -> Result<(), String> {
        self.response
            .send(status)
            .map_err(|_| "controlled HTTP request closed before response".to_string())
    }
}

pub struct ControlledHttpServer {
    // Request abort before releasing queued response gates.
    _handle: AbortOnDropHandle<()>,
    pub base_url: String,
    requests: Arc<AtomicUsize>,
    completed_responses: Arc<AtomicUsize>,
    completed_responses_rx: watch::Receiver<usize>,
    recorded_requests: Option<Arc<Mutex<Vec<RecordedRequest>>>>,
    request_rx: mpsc::UnboundedReceiver<ControlledRequest>,
}

impl ControlledHttpServer {
    pub async fn start() -> Result<Self, String> {
        Self::start_with_recording(true, false).await
    }

    pub async fn start_with_passive_requests() -> Result<Self, String> {
        Self::start_with_recording(true, true).await
    }

    /// Deliver complete gated requests without retaining independent snapshots.
    /// Snapshot reads through `requests()` return an error in this mode.
    pub async fn start_without_recording() -> Result<Self, String> {
        Self::start_with_recording(false, false).await
    }

    async fn start_with_recording(
        record_requests: bool,
        include_passive: bool,
    ) -> Result<Self, String> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|error| format!("bind controlled HTTP server: {error}"))?;
        let addr = listener
            .local_addr()
            .map_err(|error| format!("controlled HTTP server local_addr: {error}"))?;
        let requests = Arc::new(AtomicUsize::new(0));
        let task_requests = Arc::clone(&requests);
        let completed_responses = Arc::new(AtomicUsize::new(0));
        let task_completed_responses = Arc::clone(&completed_responses);
        let (completed_responses_tx, completed_responses_rx) = watch::channel(0usize);
        let recorded_requests = record_requests.then(|| Arc::new(Mutex::new(Vec::new())));
        let task_recorded_requests = recorded_requests.clone();
        let (request_tx, request_rx) = mpsc::unbounded_channel();
        let handle = tokio::spawn(async move {
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    accepted = listener.accept() => {
                        let Ok((mut socket, _peer)) = accepted else { break };
                        let connection_tx = request_tx.clone();
                        let connection_requests = Arc::clone(&task_requests);
                        let connection_completed_responses = Arc::clone(&task_completed_responses);
                        let connection_completed_tx = completed_responses_tx.clone();
                        let connection_recorded_requests = task_recorded_requests.clone();
                        connections.spawn(async move {
                            let Ok(request) = read_http_request(&mut socket).await else {
                                let _ = write_http_response(&mut socket, 400).await;
                                return;
                            };
                            // Event delivery fixtures only gate requests on the critical path.
                            if !include_passive && request.path.starts_with("/api/runs/current/inner-voice/") {
                                let _ = write_http_response(&mut socket, 204).await;
                                return;
                            }
                            connection_requests.fetch_add(1, Ordering::SeqCst);
                            if let Some(recorded_requests) = &connection_recorded_requests
                                && let Ok(mut requests) = recorded_requests.lock()
                            {
                                requests.push(request.clone());
                            }
                            let (response, response_rx) = oneshot::channel();
                            if connection_tx
                                .send(ControlledRequest { request, response })
                                .is_err()
                            {
                                return;
                            }
                            let Ok(status) = response_rx.await else {
                                return;
                            };
                            let _ = write_http_response(&mut socket, status).await;
                            connection_completed_responses.fetch_add(1, Ordering::SeqCst);
                            connection_completed_tx.send_modify(|count| *count += 1);
                        });
                    }
                    _ = connections.join_next(), if !connections.is_empty() => {}
                }
            }
        });

        Ok(Self {
            base_url: format!("http://{addr}"),
            requests,
            completed_responses,
            completed_responses_rx,
            recorded_requests,
            request_rx,
            _handle: AbortOnDropHandle::new(handle),
        })
    }

    pub async fn next_request(&mut self, timeout: Duration) -> Result<ControlledRequest, String> {
        tokio::time::timeout(timeout, self.request_rx.recv())
            .await
            .map_err(|_| format!("controlled HTTP server received no request within {timeout:?}"))?
            .ok_or_else(|| "controlled HTTP server stopped accepting requests".to_string())
    }

    pub fn request_count(&self) -> usize {
        self.requests.load(Ordering::SeqCst)
    }

    pub fn completed_response_count(&self) -> usize {
        self.completed_responses.load(Ordering::SeqCst)
    }

    pub async fn wait_for_completed_responses(
        &mut self,
        expected: usize,
        timeout: Duration,
    ) -> Result<(), String> {
        let completed_responses = Arc::clone(&self.completed_responses);
        tokio::time::timeout(
            timeout,
            self.completed_responses_rx
                .wait_for(|count| *count >= expected),
        )
        .await
        .map_err(|_| {
            format!(
                "controlled HTTP server completed {} responses within {timeout:?}, expected at least {expected}",
                completed_responses.load(Ordering::SeqCst)
            )
        })?
        .map(|_| ())
        .map_err(|_| "controlled HTTP server stopped before completing expected responses".to_string())
    }

    pub fn requests(&self) -> Result<Vec<RecordedRequest>, String> {
        self.recorded_requests
            .as_ref()
            .ok_or("controlled HTTP server request recording is disabled")?
            .lock()
            .map(|requests| requests.clone())
            .map_err(|_| "controlled HTTP request mutex poisoned".to_string())
    }

    /// Transfer the recorded requests without closing the server or response gates.
    /// Subsequent reads contain only requests recorded after this transfer.
    pub fn take_requests(&self) -> Result<Vec<RecordedRequest>, String> {
        self.recorded_requests
            .as_ref()
            .ok_or("controlled HTTP server request recording is disabled")?
            .lock()
            .map(|mut requests| std::mem::take(&mut *requests))
            .map_err(|_| "controlled HTTP request mutex poisoned".to_string())
    }
}

async fn read_http_request(socket: &mut tokio::net::TcpStream) -> Result<RecordedRequest, String> {
    let mut buffer = Vec::new();
    let header_end = loop {
        if let Some(index) = find_subsequence(&buffer, b"\r\n\r\n") {
            break index;
        }
        let mut chunk = [0u8; 1024];
        let read = socket
            .read(&mut chunk)
            .await
            .map_err(|e| format!("read request: {e}"))?;
        if read == 0 {
            return Err("connection closed before request headers".to_string());
        }
        buffer.extend_from_slice(
            chunk
                .get(..read)
                .ok_or_else(|| "read chunk length out of bounds".to_string())?,
        );
    };

    let header_bytes = buffer
        .get(..header_end)
        .ok_or_else(|| "request header range out of bounds".to_string())?;
    let headers = std::str::from_utf8(header_bytes)
        .map_err(|e| format!("request headers are not UTF-8: {e}"))?;
    let (request_line, header_lines) = headers
        .split_once("\r\n")
        .map_or((headers, ""), |(line, rest)| (line, rest));
    let path = request_line
        .split_whitespace()
        .nth(1)
        .ok_or_else(|| format!("invalid request line: {request_line:?}"))?
        .to_string();

    let mut authorization = None;
    let mut content_type = None;
    let mut client_request_id = None;
    let mut content_length = 0usize;
    for line in header_lines.lines() {
        let Some((name, value)) = line.split_once(':') else {
            continue;
        };
        let trimmed_name = name.trim();
        let trimmed_value = value.trim();
        if trimmed_name.eq_ignore_ascii_case("authorization") {
            authorization = Some(trimmed_value.to_string());
        }
        if trimmed_name.eq_ignore_ascii_case("content-type") {
            content_type = Some(trimmed_value.to_string());
        }
        if trimmed_name.eq_ignore_ascii_case("x-client-request-id") {
            client_request_id = Some(trimmed_value.to_string());
        }
        if trimmed_name.eq_ignore_ascii_case("content-length") {
            content_length = trimmed_value
                .parse()
                .map_err(|e| format!("invalid content-length {trimmed_value:?}: {e}"))?;
        }
    }

    let body_start = header_end
        .checked_add(4)
        .ok_or_else(|| "request header length overflow".to_string())?;
    let body_end = body_start
        .checked_add(content_length)
        .ok_or_else(|| "request body length overflow".to_string())?;
    buffer.truncate(body_end);
    buffer.drain(..body_start);
    if buffer.len() < content_length {
        socket
            .take((content_length - buffer.len()) as u64)
            .read_to_end(&mut buffer)
            .await
            .map_err(|e| format!("read request body: {e}"))?;
        if buffer.len() < content_length {
            return Err("connection closed before request body".to_string());
        }
    }
    let body = match String::from_utf8(buffer) {
        Ok(body) => body,
        Err(error) => String::from_utf8_lossy(error.as_bytes()).into_owned(),
    };

    Ok(RecordedRequest {
        path,
        authorization,
        content_type,
        client_request_id,
        body,
    })
}

async fn write_http_response(
    socket: &mut tokio::net::TcpStream,
    status: u16,
) -> Result<(), String> {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        500 => "Internal Server Error",
        _ => "OK",
    };
    let response =
        format!("HTTP/1.1 {status} {reason}\r\ncontent-length: 0\r\nconnection: close\r\n\r\n");
    socket
        .write_all(response.as_bytes())
        .await
        .map_err(|e| format!("write response: {e}"))
}

fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

fn push_recorded_event(events: &Arc<Mutex<Vec<RecordedHttpEvent>>>, event: RecordedHttpEvent) {
    if let Ok(mut events) = events.lock() {
        events.push(event);
    }
}

#[cfg(test)]
mod tests;
