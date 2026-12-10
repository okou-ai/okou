//! Guest-local TCP relay for the Runner-owned Browser CDP proxy.

use std::fs::File;
use std::future::Future;
use std::io::{self, Write};
use std::net::Ipv4Addr;
use std::os::fd::{FromRawFd, RawFd};
use std::time::Duration;

use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, Interest};
use tokio::net::{TcpListener, TcpStream};
use tokio::signal::unix::{SignalKind, signal};
use tokio::task::JoinSet;
use tokio::time::{Instant, sleep_until, timeout};

#[cfg(test)]
mod tests;

const MAX_CONNECTIONS: usize = 16;
const UNCLAIMED_TIMEOUT: Duration = Duration::from_secs(30);
const IDLE_GRACE: Duration = Duration::from_secs(5);
const STARTUP_TIMEOUT: Duration = Duration::from_secs(5);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const RESPONSE_DRAIN_TIMEOUT: Duration = Duration::from_secs(5);

/// Take an inherited private output descriptor. Call before opening other descriptors.
///
/// # Safety
/// No other owner may close or hold ownership of the inherited descriptor.
pub unsafe fn take_ready_pipe(fd: RawFd) -> io::Result<File> {
    if fd < 3 {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    // SAFETY: this fcntl operation reads descriptor flags without a pointer.
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    if !matches!(flags & libc::O_ACCMODE, libc::O_WRONLY | libc::O_RDWR) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
    // SAFETY: stat points to writable storage for fstat's result.
    if unsafe { libc::fstat(fd, stat.as_mut_ptr()) } < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: successful fstat initialized stat.
    let stat = unsafe { stat.assume_init() };
    if !matches!(stat.st_mode & libc::S_IFMT, libc::S_IFIFO | libc::S_IFSOCK) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    // SAFETY: F_SETFL takes integer flags for the verified descriptor.
    if unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: the caller supplied this inherited descriptor to consume once.
    Ok(unsafe { File::from_raw_fd(fd) })
}

/// Report the loopback port privately, then relay only to the fixed Browser port.
pub async fn run(ready: File) -> io::Result<()> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let mut terminate = signal(SignalKind::terminate())?;
    let mut interrupt = signal(SignalKind::interrupt())?;
    report_port(ready, listener.local_addr()?.port()).await?;
    serve(
        listener,
        || super::connect_vsock_port(runner_rpc_proto::BROWSER_CDP_VSOCK_PORT),
        async {
            tokio::select! {
                _ = terminate.recv() => (),
                _ = interrupt.recv() => (),
            }
        },
    )
    .await
}

async fn report_port(ready: File, port: u16) -> io::Result<()> {
    // SAFETY: File owns the descriptor for the lifetime of its registration.
    let ready = unsafe { AsyncFd::register_with_interest(ready, Interest::WRITABLE) }?;
    let record = format!("{{\"port\":{port}}}\n");
    timeout(STARTUP_TIMEOUT, async {
        let mut remaining = record.as_bytes();
        while !remaining.is_empty() {
            let written = ready
                .async_io(Interest::WRITABLE, |mut file| file.write(remaining))
                .await?;
            if written == 0 {
                return Err(io::ErrorKind::WriteZero.into());
            }
            remaining = remaining.get(written..).ok_or(io::ErrorKind::InvalidData)?;
        }
        Ok(())
    })
    .await?
}

async fn serve<S, F>(
    listener: TcpListener,
    connect: impl Fn() -> F,
    shutdown: impl Future<Output = ()>,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    F: Future<Output = io::Result<S>> + Send + 'static,
{
    tokio::pin!(shutdown);
    let mut connections = JoinSet::new();
    let mut deadline = Instant::now() + UNCLAIMED_TIMEOUT;
    loop {
        tokio::select! {
            biased;
            () = &mut shutdown => break,
            () = sleep_until(deadline), if connections.is_empty() => break,
            _ = connections.join_next(), if !connections.is_empty() => {
                if connections.is_empty() {
                    // agent-browser can close a TCP probe before opening its WebSocket.
                    deadline = Instant::now() + IDLE_GRACE;
                }
            }
            accepted = listener.accept() => {
                let (client, _) = match accepted {
                    Ok(connection) => connection,
                    Err(error) if matches!(error.kind(), io::ErrorKind::Interrupted | io::ErrorKind::ConnectionAborted | io::ErrorKind::ConnectionReset) => continue,
                    Err(error) => return Err(error),
                };
                if connections.len() < MAX_CONNECTIONS {
                    connections.spawn(relay(client, connect()));
                }
            }
        }
    }
    drop(listener);
    connections.shutdown().await;
    Ok(())
}

async fn relay<S: AsyncRead + AsyncWrite + Unpin>(
    client: TcpStream,
    connect: impl Future<Output = io::Result<S>>,
) -> io::Result<()> {
    client.set_nodelay(true)?;
    let upstream = timeout(CONNECT_TIMEOUT, connect).await??;
    let (mut client_read, mut client_write) = client.into_split();
    let (mut upstream_read, mut upstream_write) = tokio::io::split(upstream);
    let response = async {
        let copied = tokio::io::copy(&mut upstream_read, &mut client_write).await;
        let closed = client_write.shutdown().await;
        copied?;
        closed
    };
    tokio::pin!(response);
    tokio::select! {
        biased;
        result = &mut response => result,
        uploaded = async {
            let uploaded = tokio::io::copy(&mut client_read, &mut upstream_write).await;
            let _ = upstream_write.shutdown().await;
            uploaded
        } => {
            if matches!(uploaded, Ok(0)) {
                return Ok(()); // A client-first reachability probe sent no request.
            }
            // A Runner reply can still follow upload EOF or failure. Firecracker
            // does not pass Guest write shutdown through as EOF on the host socket.
            timeout(RESPONSE_DRAIN_TIMEOUT, response).await?
        }
    }
}
