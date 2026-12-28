//! Native `iroh` QUIC tunnel client for CLI verification and integration tests.

use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::{TryStreamExt, stream};
use http_body_util::{BodyExt, Full};
use hyper::{Request, Response, body::Incoming, client::conn::http1};
use hyper_util::rt::TokioIo;
use iroh::endpoint::{Connection, VarInt};
use iroh::{Endpoint, EndpointAddr};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::timeout;
use tokio_util::io::{ReaderStream, StreamReader};

use super::CONTROL_VERSION;
use super::TUNNEL_V3_ALPN;
use super::endpoint::{ConnectionPathInfo, describe_connection_path};
use super::stream::IrohBiStream;
use crate::node::exec;
use crate::node::exec_codec::{self, Decoder as ExecDecoder, ErrorPayload, ExitPayload};
use crate::node::frame::{ClientInfo, Control, OpenPayload, read_json, write_json};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);

/// Result of executing a script over `svc:exec` (`POST /v1/exec` + `Upgrade: okou-exec/1`).
#[derive(Debug, Clone)]
pub struct ExecOutput {
    pub exit_code: Option<i32>,
    pub stdout: String,
    pub stderr: String,
    pub truncated: Vec<exec_codec::TruncatedPayload>,
    pub signal: Option<String>,
}

/// Metadata negotiated on the control stream of a native `iroh` tunnel session.
#[derive(Debug, Clone)]
pub struct WelcomeInfo {
    pub node_id: String,
    pub endpoint_id: Option<String>,
    pub transport_path: Option<String>,
    pub services: Vec<String>,
    pub fs_features: Vec<String>,
    pub session_id: String,
    pub ticket_exp: u64,
    pub connect_ms: u64,
}

/// An outbound QUIC target stream whose [`OpenPayload`] has been written so initial
/// request bytes can be pipelined in the same 1-RTT flight before reading `Control::Opened`.
pub struct PendingTargetStream {
    stream: IrohBiStream,
}

impl PendingTargetStream {
    /// Writes pipelined request bytes onto the QUIC stream immediately after `OpenPayload`.
    pub async fn write_all(&mut self, bytes: &[u8]) -> Result<(), String> {
        self.stream
            .write_all(bytes)
            .await
            .map_err(|err| format!("Failed writing pipelined stream bytes: {err}"))
    }

    /// Flushes pipelined request bytes onto the QUIC stream.
    pub async fn flush(&mut self) -> Result<(), String> {
        self.stream
            .flush()
            .await
            .map_err(|err| format!("Failed flushing pipelined stream: {err}"))
    }

    /// Half-closes the write side of the pipelined QUIC stream (FIN).
    pub async fn shutdown(&mut self) -> Result<(), String> {
        self.stream
            .shutdown()
            .await
            .map_err(|err| format!("Failed half-closing pipelined stream: {err}"))
    }

    /// Reads the server's `Control::Opened` or `Control::Error` reply, returning the
    /// ready bidirectional stream or the exact server rejection error code.
    pub async fn finish_open(self) -> Result<IrohBiStream, String> {
        self.finish_open_io().await.map_err(|err| err.to_string())
    }

    /// Keep TCP target failures distinct from session and policy errors.
    pub async fn finish_open_io(mut self) -> std::io::Result<IrohBiStream> {
        Self::read_opened(&mut self.stream).await?;
        Ok(self.stream)
    }

    async fn read_opened(reader: &mut (impl tokio::io::AsyncRead + Unpin)) -> std::io::Result<()> {
        use std::io::{Error, ErrorKind};
        let reply: Control = timeout(HANDSHAKE_TIMEOUT, read_json(reader))
            .await
            .map_err(|_| Error::new(ErrorKind::TimedOut, "Timed out reading Opened"))?
            .map_err(|err| Error::other(format!("Failed reading Opened: {err}")))?;

        match reply {
            Control::Opened => Ok(()),
            Control::Error { code, message } => {
                let kind = match code.as_str() {
                    "refused" => ErrorKind::ConnectionRefused,
                    "timeout" => ErrorKind::TimedOut,
                    _ => ErrorKind::Other,
                };
                Err(Error::new(
                    kind,
                    format!("Stream open rejected ({code}): {message}"),
                ))
            }
            other => Err(Error::other(format!("Unexpected open reply: {other:?}"))),
        }
    }
}

/// Active native `iroh` QUIC tunnel session.
pub struct IrohSession {
    conn: Connection,
    control: tokio::sync::Mutex<IrohBiStream>,
    welcome: WelcomeInfo,
}

impl IrohSession {
    /// Connects to `addr` over `TUNNEL_V3_ALPN` and performs the tunnel `Hello` → `Welcome` handshake.
    pub async fn connect(
        endpoint: &Endpoint,
        addr: EndpointAddr,
        ticket: &str,
        client_kind: &str,
    ) -> Result<Self, String> {
        let started = Instant::now();
        let conn = timeout(HANDSHAKE_TIMEOUT, endpoint.connect(addr, TUNNEL_V3_ALPN))
            .await
            .map_err(|_| "Timed out connecting to iroh endpoint".to_string())?
            .map_err(|err| format!("Failed to connect to iroh endpoint: {err}"))?;

        let (send, recv) = conn
            .open_bi()
            .await
            .map_err(|err| format!("Failed to open control stream: {err}"))?;
        let mut control = tokio::io::join(recv, send);

        let hello = Control::Hello {
            watch_relay: false,
            versions: [CONTROL_VERSION; 2],
            ticket: ticket.to_string(),
            client: ClientInfo {
                kind: client_kind.to_string(),
                version: crate::config::NODE_VERSION.to_string(),
            },
        };
        timeout(HANDSHAKE_TIMEOUT, write_json(&mut control, &hello))
            .await
            .map_err(|_| "Timed out writing Hello".to_string())?
            .map_err(|err| format!("Failed writing Hello: {err}"))?;

        let reply: Control = timeout(HANDSHAKE_TIMEOUT, read_json(&mut control))
            .await
            .map_err(|_| "Timed out reading Welcome".to_string())?
            .map_err(|err| format!("Failed reading Welcome: {err}"))?;

        match reply {
            Control::Welcome {
                version: CONTROL_VERSION,
                node_id,
                endpoint_id,
                transport_path,
                services,
                fs_features,
                session_id,
                ticket_exp,
                ..
            } if endpoint_id.as_deref() == Some(conn.remote_id().to_string().as_str()) => {
                Ok(Self {
                    conn,
                    control: tokio::sync::Mutex::new(control),
                    welcome: WelcomeInfo {
                        node_id,
                        endpoint_id,
                        transport_path,
                        services,
                        fs_features: fs_features
                            .into_iter()
                            .filter(|f| crate::node::files::FEATURES.contains(&f.as_str()))
                            .collect(),
                        session_id,
                        ticket_exp,
                        connect_ms: started.elapsed().as_millis() as u64,
                    },
                })
            }
            Control::Error { code, message } => {
                conn.close(VarInt::from_u32(401), code.as_bytes());
                Err(format!("Tunnel handshake rejected ({code}): {message}"))
            }
            other => {
                conn.close(VarInt::from_u32(400), b"unexpected_reply");
                Err(format!("Unexpected control frame: {other:?}"))
            }
        }
    }

    pub fn welcome(&self) -> &WelcomeInfo {
        &self.welcome
    }

    pub fn connection(&self) -> &Connection {
        &self.conn
    }

    pub fn path_info(&self) -> ConnectionPathInfo {
        describe_connection_path(&self.conn)
    }

    /// Waits up to `budget` for the QUIC connection to select a direct IP path.
    pub async fn wait_direct(&self, budget: Duration) -> ConnectionPathInfo {
        let deadline = Instant::now() + budget;
        loop {
            let info = self.path_info();
            if info.is_direct || Instant::now() >= deadline {
                return info;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    }

    /// Opens a target QUIC bidi stream and writes [`OpenPayload`] without waiting 1 RTT
    /// for `Control::Opened`, allowing initial request bytes to be pipelined in the same flight.
    ///
    /// Call [`PendingTargetStream::finish_open`] before reading response bytes so server
    /// rejections (`policy_denied`, `ticket_invalid`, `refused`, `draining`, `timeout`,
    /// `unauthorized`) are always validated and surfaced with their exact error codes.
    pub async fn open_target_pipelined(
        &self,
        payload: &OpenPayload,
    ) -> Result<PendingTargetStream, String> {
        let (send, recv) = self
            .conn
            .open_bi()
            .await
            .map_err(|err| format!("Failed to open target QUIC stream: {err}"))?;
        let mut stream = tokio::io::join(recv, send);
        timeout(HANDSHAKE_TIMEOUT, write_json(&mut stream, payload))
            .await
            .map_err(|_| "Timed out writing OpenPayload".to_string())?
            .map_err(|err| format!("Failed writing OpenPayload: {err}"))?;
        Ok(PendingTargetStream { stream })
    }

    /// Opens an authenticated service or TCP target stream on its own native QUIC bidi stream
    /// and waits for `Control::Opened` before returning (2-RTT open).
    pub async fn open_target(&self, payload: &OpenPayload) -> Result<IrohBiStream, String> {
        self.open_target_pipelined(payload)
            .await?
            .finish_open()
            .await
    }

    pub async fn request<B>(
        &self,
        target: &str,
        request: Request<B>,
    ) -> Result<Response<Incoming>, String>
    where
        B: http_body::Body<Data = Bytes> + Send + Unpin + 'static,
        B::Error: Into<Box<dyn std::error::Error + Send + Sync>>,
    {
        if target == "svc:fs" {
            crate::node::files::check_support(
                request.method(),
                request.uri(),
                request.headers(),
                &self.welcome.fs_features,
            )?;
        }
        let pending = self
            .open_target_pipelined(&OpenPayload {
                target: "svc:control".into(),
                authorization: None,
                operation: Some(
                    target
                        .strip_prefix("svc:")
                        .ok_or("Invalid Control operation")?
                        .to_owned(),
                ),
                address: None,
                reason: None,
                thread_id: None,
                thread_title: None,
            })
            .await?;
        let (mut recv, send) = pending.stream.into_inner();

        // Hyper can send immediately. Only hand it the receive half after
        // consuming Opened, so a rejection keeps its original tunnel code.
        let (ready, incoming) = tokio::sync::oneshot::channel();
        let chunks = stream::once(incoming)
            .map_err(std::io::Error::other)
            .map_ok(ReaderStream::new)
            .try_flatten();
        let io = tokio::io::join(StreamReader::new(Box::pin(chunks)), send);
        let (mut sender, connection) = http1::Builder::new()
            .max_buf_size(64 * 1024)
            .handshake(TokioIo::new(io))
            .await
            .map_err(|err| err.to_string())?;
        tokio::spawn(connection.with_upgrades());
        let open = async move {
            PendingTargetStream::read_opened(&mut recv)
                .await
                .map_err(|err| err.to_string())?;
            let _ = ready.send(recv);
            Ok::<_, String>(())
        };
        // An Open rejection must also release a flow-controlled upload.
        let send = async { Ok(sender.send_request(request).await) };
        let ((), response) = tokio::try_join!(open, send)?;
        response.map_err(|err| format!("HTTP request failed: {err}"))
    }

    pub async fn http_response(
        &self,
        target: &str,
        method: &str,
        path: &str,
        body: Option<&[u8]>,
        content_type: Option<&str>,
    ) -> Result<Response<Incoming>, String> {
        let mut request = Request::builder()
            .method(method)
            .uri(path)
            .header("Host", "node")
            .header("Connection", "close");
        if let Some(ct) = content_type {
            request = request.header("Content-Type", ct);
        }
        let request = request
            .body(Full::new(Bytes::copy_from_slice(body.unwrap_or_default())))
            .map_err(|err| err.to_string())?;
        self.request(target, request).await
    }

    pub async fn http_request(
        &self,
        target: &str,
        method: &str,
        path: &str,
        body: Option<&[u8]>,
        content_type: Option<&str>,
    ) -> Result<(u16, Vec<u8>), String> {
        let response = self
            .http_response(target, method, path, body, content_type)
            .await?;
        let status = response.status().as_u16();
        let body = response
            .into_body()
            .collect()
            .await
            .map_err(|err| format!("Failed reading HTTP response: {err}"))?;
        Ok((status, body.to_bytes().to_vec()))
    }

    pub async fn exec_script(&self, script: &str) -> Result<ExecOutput, String> {
        self.exec_with_signal(script, None, std::future::pending(), |_| {})
            .await
    }

    pub async fn exec_with_signal(
        &self,
        script: &str,
        max_transfer_bytes: Option<u64>,
        stop: impl std::future::Future<Output = ()>,
        mut observe: impl FnMut(&[u8]),
    ) -> Result<ExecOutput, String> {
        tokio::pin!(stop);
        let mut stopped = false;
        let body = serde_json::to_vec(
            &serde_json::json!({ "script": script, "maxTransferBytes": max_transfer_bytes }),
        )
        .map_err(|err| format!("Failed to encode exec request: {err}"))?;
        let request = Request::post("/v1/exec")
            .header("Host", "node")
            .header("Connection", "Upgrade")
            .header("Upgrade", exec::UPGRADE_PROTOCOL)
            .header("Content-Type", "application/json")
            .body(Full::new(Bytes::from(body)))
            .map_err(|err| err.to_string())?;
        let response = self.request("svc:exec", request).await?;
        if response.status() != hyper::StatusCode::SWITCHING_PROTOCOLS {
            let status = response.status();
            let message = response
                .into_body()
                .collect()
                .await
                .map_err(|err| err.to_string())?;
            return Err(format!(
                "Expected 101 Switching Protocols for svc:exec, got {status}: {}",
                String::from_utf8_lossy(&message.to_bytes())
            ));
        }
        let mut stream = TokioIo::new(
            hyper::upgrade::on(response)
                .await
                .map_err(|err| err.to_string())?,
        );
        let mut chunk = [0u8; 4096];
        let mut decoder = ExecDecoder::default();
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let mut truncated = Vec::new();
        let mut exit = None;

        while exit.is_none() {
            while let Some((msg_type, payload)) = decoder
                .next_message()
                .map_err(|err| format!("Exec codec error: {err}"))?
            {
                if matches!(msg_type, exec_codec::STDOUT | exec_codec::STDERR) {
                    observe(&payload);
                }
                match msg_type {
                    exec_codec::STDOUT => stdout.extend_from_slice(&payload),
                    exec_codec::STDERR => stderr.extend_from_slice(&payload),
                    exec_codec::TRUNCATED => {
                        truncated.push(
                            serde_json::from_slice(&payload)
                                .map_err(|err| format!("Invalid TRUNCATED payload: {err}"))?,
                        );
                    }
                    exec_codec::EXIT => {
                        let exit_payload: ExitPayload = serde_json::from_slice(&payload)
                            .map_err(|err| format!("Invalid exec EXIT payload: {err}"))?;
                        exit = Some(exit_payload);
                        break;
                    }
                    exec_codec::ERROR => {
                        let err: ErrorPayload = serde_json::from_slice(&payload)
                            .map_err(|err| format!("Invalid exec ERROR payload: {err}"))?;
                        return Err(format!("Exec error ({}): {}", err.code, err.message));
                    }
                    _ => {}
                }
            }
            if exit.is_some() {
                break;
            }
            let n = tokio::select! {
                result = stream.read(&mut chunk) => result,
                () = &mut stop, if !stopped => {
                    stopped = true;
                    stream.write_all(&exec_codec::encode(exec_codec::SIGNAL, b"KILL")).await.map_err(|e| e.to_string())?;
                    continue;
                }
            }
                .map_err(|err| format!("Failed reading exec stream: {err}"))?;
            if n == 0 {
                break;
            }
            if let Some(slice) = chunk.get(..n) {
                decoder.push(slice);
            }
        }

        let _ = stream.shutdown().await;
        let exit =
            exit.ok_or("Exec stream closed before exit. Check the outcome before retrying")?;
        Ok(ExecOutput {
            exit_code: exit.code,
            signal: exit.signal,
            truncated,
            stdout: String::from_utf8_lossy(&stdout).into_owned(),
            stderr: String::from_utf8_lossy(&stderr).into_owned(),
        })
    }

    /// Performs in-session ticket re-authentication on the control stream.
    pub async fn reauth(&mut self, ticket: &str) -> Result<u64, String> {
        let exp = self.renew(ticket).await?;
        self.welcome.ticket_exp = exp;
        Ok(exp)
    }

    /// Renew while other tasks own active target streams.
    pub async fn renew(&self, ticket: &str) -> Result<u64, String> {
        let mut control = self.control.lock().await;
        write_json(
            &mut *control,
            &Control::Reauth {
                ticket: ticket.to_string(),
            },
        )
        .await
        .map_err(|err| format!("Failed sending Reauth: {err}"))?;
        match read_json::<Control>(&mut *control)
            .await
            .map_err(|err| format!("Failed reading ReauthOk: {err}"))?
        {
            Control::ReauthOk { ticket_exp } => Ok(ticket_exp),
            Control::Error { code, message } => Err(format!("Reauth rejected ({code}): {message}")),
            other => Err(format!("Unexpected reauth reply: {other:?}")),
        }
    }

    /// Wait for a lost or revoked session, even when no target streams are open.
    pub async fn closed(&self) -> String {
        self.conn.closed().await.to_string()
    }

    /// Gracefully closes the underlying QUIC connection.
    pub fn close(self) {
        self.conn.close(VarInt::from_u32(0), b"client_close");
    }
}
