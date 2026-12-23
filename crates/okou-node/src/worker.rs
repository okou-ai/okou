//! Node 1.33.0 starts a candidate as `worker` and checks its version before
//! installing it. Only answer that single challenge on the inherited socket.
use okou_node::config::NODE_VERSION;
use okou_node::node::frame::{read_json, write_json};
use std::{future::poll_fn, io, os::fd::AsFd, os::unix::net::UnixStream as Socket};
use tokio::net::UnixStream;
use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};

pub async fn answer_worker_probe() -> io::Result<()> {
    let socket = Socket::from(std::io::stdin().as_fd().try_clone_to_owned()?);
    socket.set_nonblocking(true)?;
    let mut io = UnixStream::from_std(socket)?;
    read_json::<(bool, bool)>(&mut io).await?;
    write_json(&mut io, &(1u32, NODE_VERSION)).await?;
    let mut conn =
        yamux::Connection::new(io.compat(), yamux::Config::default(), yamux::Mode::Server);
    let mut stream = poll_fn(|cx| conn.poll_next_inbound(cx))
        .await
        .ok_or(io::ErrorKind::UnexpectedEof)?
        .map_err(io::Error::other)?
        .compat();
    tokio::select! {
        biased;
        result = async {
            read_json::<()>(&mut stream).await?;
            write_json(&mut stream, &NODE_VERSION).await
        } => result?,
        _ = poll_fn(|cx| conn.poll_next_inbound(cx)) => {
            return Err(io::Error::other("Unexpected update stream"));
        }
    }
    // Flush the reply until the supervisor disconnects.
    drop(stream);
    if let Some(Ok(_)) = poll_fn(|cx| conn.poll_next_inbound(cx)).await {
        return Err(io::Error::other("Unexpected extra update stream"));
    }
    Ok(())
}
