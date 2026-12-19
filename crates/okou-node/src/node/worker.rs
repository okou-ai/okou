//! Local update probe. Installed supervisors exchange one version challenge
//! over a private Unix socket before promoting the candidate binary.
use super::frame::{read_json, write_json};
use crate::config::NODE_VERSION;
use std::{
    future::poll_fn,
    io,
    os::fd::{AsFd, OwnedFd},
    os::unix::net::UnixStream as Socket,
    path::Path,
    process::Stdio,
    time::Duration,
};
use tokio::{net::UnixStream, process::Command, time::timeout};
use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

const PROTOCOL: u32 = 1;

async fn probe(io: UnixStream, mode: yamux::Mode) -> io::Result<Option<String>> {
    let mut conn = yamux::Connection::new(io.compat(), yamux::Config::default(), mode);
    let stream = match mode {
        yamux::Mode::Client => poll_fn(|cx| conn.poll_new_outbound(cx)).await,
        yamux::Mode::Server => poll_fn(|cx| conn.poll_next_inbound(cx))
            .await
            .ok_or(io::ErrorKind::UnexpectedEof)?,
    }
    .map_err(io::Error::other)?;
    let mut stream = stream.compat();
    let exchange = async {
        match mode {
            yamux::Mode::Client => {
                write_json(&mut stream, &()).await?;
                let version: String = read_json(&mut stream).await?;
                Ok::<_, io::Error>(Some(version))
            }
            yamux::Mode::Server => {
                read_json::<()>(&mut stream).await?;
                write_json(&mut stream, &NODE_VERSION).await?;
                Ok(None)
            }
        }
    };
    let response = tokio::select! {
        biased;
        result = exchange => result?,
        _ = poll_fn(|cx| conn.poll_next_inbound(cx)) => {
            return Err(io::Error::other("Unexpected update stream"));
        }
    };
    if matches!(mode, yamux::Mode::Server) {
        // Drive the reply until the supervisor disconnects. Closing the mux
        // immediately can race the supervisor reading the version frame.
        drop(stream);
        if let Some(Ok(_)) = poll_fn(|cx| conn.poll_next_inbound(cx)).await {
            return Err(io::Error::other("Unexpected extra update stream"));
        }
    }
    Ok(response)
}

pub async fn check(path: &Path, expected: &str) -> io::Result<()> {
    let (socket, child_socket) = Socket::pair()?;
    socket.set_nonblocking(true)?;
    let mut io = UnixStream::from_std(socket)?;
    let mut command = Command::new(path);
    let mut child = command
        .arg("worker")
        .stdin(Stdio::from(OwnedFd::from(child_socket)))
        .stdout(Stdio::null())
        .env_remove("OKOU_NODE_TOKEN")
        .kill_on_drop(true)
        .spawn()?;
    timeout(Duration::from_secs(10), async {
        write_json(&mut io, &crate::activity_log::options()).await?;
        let (protocol, version): (u32, String) = read_json(&mut io).await?;
        if protocol != PROTOCOL || version != expected {
            return Err(io::Error::other("Incompatible node worker"));
        }
        if probe(io, yamux::Mode::Client).await?.as_deref() != Some(expected) {
            return Err(io::Error::other("Worker probe failed"));
        }
        if !child.wait().await?.success() {
            return Err(io::Error::other("Worker exited unsuccessfully"));
        }
        Ok(())
    })
    .await?
}

pub async fn run() -> io::Result<()> {
    let socket = Socket::from(std::io::stdin().as_fd().try_clone_to_owned()?);
    socket.set_nonblocking(true)?;
    let mut io = UnixStream::from_std(socket)?;
    let (logging, shareable) = read_json(&mut io).await?;
    crate::configure_activity_log(logging, shareable);
    write_json(&mut io, &(PROTOCOL, NODE_VERSION)).await?;
    probe(io, yamux::Mode::Server).await?;
    Ok(())
}
