//! Guest transport to fixed Runner endpoints. No shell, payload logs, or replay.

pub mod bridge;
pub mod stream;

use std::future::Future;
use std::io;
use std::time::Duration;

use runner_rpc_proto::{
    Delivery, ErrorCode, MAX_REQUEST_BYTES, Request, Response, ResponseReader, VERSION,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::UnixStream;
use tokio::time::{Instant, timeout_at};

const TIMEOUT: Duration = Duration::from_secs(60);
const TERMINAL_BUDGET: Duration = Duration::from_millis(100);

/// Production entry point: only the fixed host CID and RPC port are reachable.
pub async fn run() -> io::Result<bool> {
    run_with_io(tokio::io::stdin(), tokio::io::stdout(), connect_vsock).await
}

/// In-process one-shot RPC. Discard progress and return the terminal response
/// only after the same deadline, framing and EOF checks as the CLI helper.
pub async fn call<F: Future<Output = io::Result<UnixStream>>>(
    method: &str,
    params: serde_json::Value,
    connect: impl FnOnce() -> F,
) -> Response {
    call_until(method, &params, connect, Instant::now() + TIMEOUT).await
}

/// Share a caller's shorter deadline while retaining the transmission witness
/// that distinguishes a failed connection from a lost reply.
pub async fn call_until<F: Future<Output = io::Result<UnixStream>>>(
    method: &str,
    params: &serde_json::Value,
    connect: impl FnOnce() -> F,
    deadline: Instant,
) -> Response {
    let deadline = deadline.min(Instant::now() + TIMEOUT);
    let mut sent = false;
    let mut output_usable = true;
    let result = timeout_at(deadline, async {
        let request = Request {
            version: VERSION,
            method: method.to_owned(),
            params: serde_json::value::to_raw_value(params)
                .map_err(|_| ErrorCode::InvalidRequest)?,
            remaining_ms: None,
        };
        request.validate().map_err(|_| ErrorCode::InvalidRequest)?;
        exchange(
            request,
            &mut tokio::io::sink(),
            connect,
            &mut sent,
            &mut output_usable,
            deadline,
        )
        .await
    })
    .await;
    terminal_response(result, sent)
}

/// Run one request with externally supplied I/O. The executable never exposes
/// a destination override. Returns true after a valid result, not business success.
pub async fn run_with_io<R, W, S, C, F>(input: R, mut output: W, connect: C) -> io::Result<bool>
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
    S: AsyncRead + AsyncWrite + Unpin,
    C: FnOnce() -> F,
    F: Future<Output = io::Result<S>>,
{
    let deadline = Instant::now() + TIMEOUT;
    let mut sent = false;
    let mut output_usable = true;
    let result = timeout_at(deadline - TERMINAL_BUDGET, async {
        let mut bytes = Vec::new();
        input
            .take((MAX_REQUEST_BYTES + 1) as u64)
            .read_to_end(&mut bytes)
            .await
            .map_err(|_| ErrorCode::InvalidRequest)?;
        let request =
            runner_rpc_proto::parse_request(&bytes).map_err(|_| ErrorCode::InvalidRequest)?;
        exchange(
            request,
            &mut output,
            connect,
            &mut sent,
            &mut output_usable,
            deadline - TERMINAL_BUDGET,
        )
        .await
    })
    .await;
    publish_terminal(result, sent, output_usable, deadline, async |terminal| {
        emit(&mut output, &terminal).await
    })
    .await
}

async fn publish_terminal(
    result: Result<Result<Response, ErrorCode>, tokio::time::error::Elapsed>,
    sent: bool,
    output_usable: bool,
    deadline: Instant,
    write: impl AsyncFnOnce(Response) -> io::Result<()>,
) -> io::Result<bool> {
    if !output_usable {
        // A partial output record cannot be followed by a terminal response.
        return Err(io::Error::new(
            io::ErrorKind::BrokenPipe,
            "RPC output unavailable",
        ));
    }
    let terminal = terminal_response(result, sent);
    let succeeded = matches!(terminal, Response::Result { .. });
    timeout_at(deadline, write(terminal))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "RPC output deadline"))??;
    Ok(succeeded)
}

fn terminal_response(
    result: Result<Result<Response, ErrorCode>, tokio::time::error::Elapsed>,
    sent: bool,
) -> Response {
    // Only synthesized failures use the local transmission witness. Accepted
    // host responses already carry their own delivery classification.
    match result
        .map_err(|_| ErrorCode::TimedOut)
        .and_then(std::convert::identity)
    {
        Ok(terminal) => terminal,
        Err(code) => Response::error(
            code,
            if sent {
                Delivery::Unknown
            } else {
                Delivery::NotDispatched
            },
        ),
    }
}

async fn exchange<W, S, C, F>(
    request: Request,
    output: &mut W,
    connect: C,
    sent: &mut bool,
    output_usable: &mut bool,
    deadline: Instant,
) -> Result<Response, ErrorCode>
where
    W: AsyncWrite + Unpin,
    S: AsyncRead + AsyncWrite + Unpin,
    C: FnOnce() -> F,
    F: Future<Output = io::Result<S>>,
{
    let mut stream = dispatch_request(request, connect, sent, deadline, 60_000).await?;
    stream.shutdown().await.map_err(|_| ErrorCode::Transport)?;
    let mut responses = ResponseReader::new(stream);
    let mut terminal = None;
    while let Some(response) = responses.next().await.map_err(response_read_error)? {
        if response.is_terminal() {
            terminal = Some(response);
        } else {
            *output_usable = false;
            emit(output, &response)
                .await
                .map_err(|_| ErrorCode::Transport)?;
            *output_usable = true;
        }
    }
    terminal.ok_or(ErrorCode::Protocol)
}

fn response_read_error(error: io::Error) -> ErrorCode {
    if error.kind() == io::ErrorKind::InvalidData {
        ErrorCode::Protocol
    } else {
        ErrorCode::Transport
    }
}

async fn dispatch_request<S, C, F>(
    mut request: Request,
    connect: C,
    sent: &mut bool,
    deadline: Instant,
    max_duration_ms: u64,
) -> Result<S, ErrorCode>
where
    S: AsyncRead + AsyncWrite + Unpin,
    C: FnOnce() -> F,
    F: Future<Output = io::Result<S>>,
{
    if request.remaining_ms.is_some() {
        return Err(ErrorCode::InvalidRequest);
    }
    let mut stream = connect().await.map_err(|_| ErrorCode::Unavailable)?;
    let remaining_ms = deadline
        .saturating_duration_since(Instant::now())
        .as_millis()
        .min(u128::from(max_duration_ms)) as u64;
    // Connecting can consume the last of a shared telemetry budget. The host
    // cannot dispatch this frame if only its terminal response time remains.
    if request.method == runner_rpc_proto::TELEMETRY_METHOD
        && remaining_ms <= runner_rpc_proto::STANDARD_TERMINAL_RESERVE_MS
    {
        return Err(ErrorCode::TimedOut);
    }
    request.remaining_ms = Some(remaining_ms);
    if serde_json::to_vec(&request)
        .map_err(|_| ErrorCode::InvalidRequest)?
        .len()
        > MAX_REQUEST_BYTES
    {
        return Err(ErrorCode::InvalidRequest);
    }
    if Instant::now() >= deadline {
        return Err(ErrorCode::TimedOut);
    }
    // Once transmission is attempted, any subsequent loss may hide effects.
    *sent = true;
    runner_rpc_proto::write_request(&mut stream, &request)
        .await
        .map_err(|_| ErrorCode::Transport)?;
    Ok(stream)
}

async fn emit(output: &mut (impl AsyncWrite + Unpin), response: &Response) -> io::Result<()> {
    let bytes = response.to_ndjson()?;
    output.write_all(&bytes).await?;
    output.flush().await
}

pub async fn connect_vsock() -> io::Result<UnixStream> {
    connect_vsock_port(runner_rpc_proto::VSOCK_PORT).await
}

#[cfg(target_os = "linux")]
async fn connect_vsock_port(port: u32) -> io::Result<UnixStream> {
    use rustix::net::{AddressFamily, SocketFlags, SocketType, socket_with};
    use std::os::fd::AsRawFd;

    let fd = socket_with(
        AddressFamily::VSOCK,
        SocketType::STREAM,
        SocketFlags::CLOEXEC | SocketFlags::NONBLOCK,
        None,
    )
    .map_err(io::Error::from)?;
    let address = libc::sockaddr_vm {
        svm_family: libc::AF_VSOCK as u16,
        svm_reserved1: 0,
        svm_port: port,
        svm_cid: runner_rpc_proto::HOST_CID,
        svm_zero: [0; 4],
    };
    // SAFETY: the initialized sockaddr_vm has the matching length and remains
    // alive for the syscall; fd remains owned even on failure.
    let result = unsafe {
        libc::connect(
            fd.as_raw_fd(),
            std::ptr::from_ref(&address).cast(),
            std::mem::size_of_val(&address) as libc::socklen_t,
        )
    };
    if result < 0 && io::Error::last_os_error().raw_os_error() != Some(libc::EINPROGRESS) {
        return Err(io::Error::last_os_error());
    }
    // AF_VSOCK stream descriptors support the same read/write/shutdown and
    // readiness operations. No AF_UNIX address operation is used here.
    let stream = UnixStream::from_std(std::os::unix::net::UnixStream::from(fd))?;
    if result < 0 {
        stream.writable().await?;
        if let Some(error) = stream.take_error()? {
            return Err(error);
        }
    }
    Ok(stream)
}

#[cfg(not(target_os = "linux"))]
async fn connect_vsock_port(_port: u32) -> io::Result<UnixStream> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "RPC transport requires Linux vsock",
    ))
}
