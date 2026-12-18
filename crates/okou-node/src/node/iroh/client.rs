//! Native `iroh` QUIC tunnel client for CLI verification and integration tests.

use std::time::{Duration, Instant};

use iroh::endpoint::{Connection, VarInt};
use iroh::{Endpoint, EndpointAddr};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::timeout;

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
}

/// Metadata negotiated on the control stream of a native `iroh` tunnel session.
#[derive(Debug, Clone)]
pub struct WelcomeInfo {
    pub node_id: String,
    pub endpoint_id: Option<String>,
    pub transport_path: Option<String>,
    pub services: Vec<String>,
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
    pub async fn finish_open(mut self) -> Result<IrohBiStream, String> {
        let reply: Control = timeout(HANDSHAKE_TIMEOUT, read_json(&mut self.stream))
            .await
            .map_err(|_| "Timed out reading Opened".to_string())?
            .map_err(|err| format!("Failed reading Opened: {err}"))?;

        match reply {
            Control::Opened => Ok(self.stream),
            Control::Error { code, message } => {
                Err(format!("Stream open rejected ({code}): {message}"))
            }
            other => Err(format!("Unexpected open reply: {other:?}")),
        }
    }
}

/// Active native `iroh` QUIC tunnel session.
pub struct IrohSession {
    conn: Connection,
    control: IrohBiStream,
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
        let mut control = IrohBiStream::new(send, recv);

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
                session_id,
                ticket_exp,
                ..
            } if endpoint_id.as_deref() == Some(conn.remote_id().to_string().as_str()) => {
                Ok(Self {
                    conn,
                    control,
                    welcome: WelcomeInfo {
                        node_id,
                        endpoint_id,
                        transport_path,
                        services,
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
        let mut stream = IrohBiStream::new(send, recv);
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

    /// Sends a single HTTP/1.1 request on a dedicated QUIC stream (1-RTT pipelined open)
    /// and reads the full response.
    pub async fn http_request(
        &self,
        target: &str,
        method: &str,
        path: &str,
        ticket: &str,
        body: Option<&[u8]>,
        content_type: Option<&str>,
    ) -> Result<(u16, Vec<u8>), String> {
        let mut pending = self
            .open_target_pipelined(&OpenPayload {
                target: target.to_string(),
                pair_id: None,
                operation: None,
                address: None,
                reason: None,
                thread_id: None,
                thread_title: None,
            })
            .await?;

        let body_bytes = body.unwrap_or(&[]);
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {ticket}\r\nConnection: close\r\nContent-Length: {}\r\n",
            body_bytes.len()
        );
        if let Some(ct) = content_type {
            req.push_str(&format!("Content-Type: {ct}\r\n"));
        }
        req.push_str("\r\n");

        let write_result = async {
            pending.write_all(req.as_bytes()).await?;
            if !body_bytes.is_empty() {
                pending.write_all(body_bytes).await?;
            }
            pending.shutdown().await
        }
        .await;

        let mut stream = match write_result {
            Ok(()) => pending.finish_open().await?,
            Err(write_err) => {
                // Always surface the server's exact Control::Error if it rejected OpenPayload.
                let _ = pending.finish_open().await?;
                return Err(write_err);
            }
        };

        let mut raw = Vec::new();
        stream
            .read_to_end(&mut raw)
            .await
            .map_err(|err| format!("Failed reading HTTP response: {err}"))?;
        parse_http_response(&raw)
    }

    /// Runs a shell script over `svc:exec` using `POST /v1/exec` + `Upgrade: okou-exec/1`
    /// with 1-RTT pipelined stream open.
    pub async fn exec_script(&self, ticket: &str, script: &str) -> Result<ExecOutput, String> {
        let mut pending = self
            .open_target_pipelined(&OpenPayload {
                target: "svc:exec".to_string(),
                pair_id: None,
                operation: None,
                address: None,
                reason: None,
                thread_id: None,
                thread_title: None,
            })
            .await?;

        let body_bytes = serde_json::to_vec(&serde_json::json!({ "script": script }))
            .map_err(|err| format!("Failed to encode exec request: {err}"))?;
        let req = format!(
            "POST /v1/exec HTTP/1.1\r\nHost: node\r\nAuthorization: Bearer {ticket}\r\nConnection: Upgrade\r\nUpgrade: {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n",
            exec::UPGRADE_PROTOCOL,
            body_bytes.len()
        );
        let write_result = async {
            pending.write_all(req.as_bytes()).await?;
            pending.write_all(&body_bytes).await?;
            pending.flush().await
        }
        .await;

        let mut stream = match write_result {
            Ok(()) => pending.finish_open().await?,
            Err(write_err) => {
                let _ = pending.finish_open().await?;
                return Err(write_err);
            }
        };

        let mut raw = Vec::new();
        let mut chunk = [0u8; 4096];
        let header_end = loop {
            if let Some(pos) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                break pos;
            }
            let n = stream
                .read(&mut chunk)
                .await
                .map_err(|err| format!("Failed reading exec upgrade response: {err}"))?;
            if n == 0 {
                return Err("Exec stream closed before HTTP upgrade response".into());
            }
            if let Some(slice) = chunk.get(..n) {
                raw.extend_from_slice(slice);
            }
            if raw.len() > 64 * 1024 {
                return Err("Exec HTTP upgrade response headers too large".into());
            }
        };

        let head_bytes = raw
            .get(..header_end)
            .ok_or_else(|| "Malformed exec upgrade response".to_string())?;
        let head = std::str::from_utf8(head_bytes)
            .map_err(|err| format!("Non-UTF-8 exec upgrade headers: {err}"))?;
        let status_line = head
            .lines()
            .next()
            .ok_or_else(|| "Empty exec upgrade status line".to_string())?;
        let status: u16 = status_line
            .split_whitespace()
            .nth(1)
            .ok_or_else(|| format!("Missing HTTP status in '{status_line}'"))?
            .parse()
            .map_err(|err| format!("Invalid HTTP status: {err}"))?;
        if status != 101 {
            let tail = raw.get(header_end + 4..).unwrap_or_default();
            return Err(format!(
                "Expected 101 Switching Protocols for svc:exec, got {status}: {}",
                String::from_utf8_lossy(tail)
            ));
        }

        let mut decoder = ExecDecoder::default();
        if let Some(leftover) = raw.get(header_end + 4..) {
            decoder.push(leftover);
        }

        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let mut exit_code = None;
        let mut done = false;

        while !done {
            while let Some((msg_type, payload)) = decoder
                .next_message()
                .map_err(|err| format!("Exec codec error: {err}"))?
            {
                match msg_type {
                    exec_codec::STDOUT => stdout.extend_from_slice(&payload),
                    exec_codec::STDERR => stderr.extend_from_slice(&payload),
                    exec_codec::EXIT => {
                        let exit: ExitPayload = serde_json::from_slice(&payload)
                            .map_err(|err| format!("Invalid exec EXIT payload: {err}"))?;
                        exit_code = exit.code;
                        done = true;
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
            if done {
                break;
            }
            let n = stream
                .read(&mut chunk)
                .await
                .map_err(|err| format!("Failed reading exec stream: {err}"))?;
            if n == 0 {
                break;
            }
            if let Some(slice) = chunk.get(..n) {
                decoder.push(slice);
            }
        }

        let _ = stream.shutdown().await;
        Ok(ExecOutput {
            exit_code,
            stdout: String::from_utf8_lossy(&stdout).into_owned(),
            stderr: String::from_utf8_lossy(&stderr).into_owned(),
        })
    }

    /// Performs in-session ticket re-authentication on the control stream.
    pub async fn reauth(&mut self, ticket: &str) -> Result<u64, String> {
        write_json(
            &mut self.control,
            &Control::Reauth {
                ticket: ticket.to_string(),
            },
        )
        .await
        .map_err(|err| format!("Failed sending Reauth: {err}"))?;
        match read_json::<Control>(&mut self.control)
            .await
            .map_err(|err| format!("Failed reading ReauthOk: {err}"))?
        {
            Control::ReauthOk { ticket_exp } => Ok(ticket_exp),
            Control::Error { code, message } => Err(format!("Reauth rejected ({code}): {message}")),
            other => Err(format!("Unexpected reauth reply: {other:?}")),
        }
    }

    /// Gracefully closes the underlying QUIC connection.
    pub fn close(self) {
        self.conn.close(VarInt::from_u32(0), b"client_close");
    }
}

fn parse_http_response(raw: &[u8]) -> Result<(u16, Vec<u8>), String> {
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| "Malformed HTTP response: missing header terminator".to_string())?;
    let head_slice = raw
        .get(..split)
        .ok_or_else(|| "Malformed HTTP response header slice".to_string())?;
    let body_slice = raw
        .get(split + 4..)
        .ok_or_else(|| "Malformed HTTP response body slice".to_string())?;
    let head = std::str::from_utf8(head_slice)
        .map_err(|err| format!("Non-UTF-8 HTTP response header: {err}"))?;
    let status_line = head
        .lines()
        .next()
        .ok_or_else(|| "Empty HTTP status line".to_string())?;
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .ok_or_else(|| format!("Missing HTTP status code in '{status_line}'"))?
        .parse()
        .map_err(|err| format!("Invalid HTTP status code: {err}"))?;

    let is_chunked = head.lines().any(|line| {
        line.to_ascii_lowercase().starts_with("transfer-encoding:")
            && line.to_ascii_lowercase().contains("chunked")
    });
    let body = if is_chunked {
        decode_chunked(body_slice)?
    } else {
        body_slice.to_vec()
    };
    Ok((status, body))
}

fn decode_chunked(mut input: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    while let Some(crlf) = input.windows(2).position(|w| w == b"\r\n") {
        let size_bytes = input
            .get(..crlf)
            .ok_or_else(|| "Truncated chunk header".to_string())?;
        let size_str = std::str::from_utf8(size_bytes)
            .map_err(|err| format!("Invalid chunk size UTF-8: {err}"))?
            .split(';')
            .next()
            .unwrap_or_default()
            .trim();
        let size = usize::from_str_radix(size_str, 16)
            .map_err(|err| format!("Invalid chunk size '{size_str}': {err}"))?;
        let rest = input
            .get(crlf + 2..)
            .ok_or_else(|| "Truncated chunk body".to_string())?;
        if size == 0 {
            break;
        }
        let chunk = rest
            .get(..size)
            .ok_or_else(|| "Chunk larger than remaining bytes".to_string())?;
        out.extend_from_slice(chunk);
        input = rest
            .get(size + 2..)
            .ok_or_else(|| "Missing chunk trailing CRLF".to_string())?;
    }
    Ok(out)
}
