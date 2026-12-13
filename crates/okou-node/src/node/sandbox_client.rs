//! A CLI client owns one control socket. Every connection to its private
//! listener is a distinct Yamux stream, including the first (control) stream.
use super::{frame::write_json, link_relay, link_ws, session::MAX_STREAMS};
use crate::config::validate_wss_or_loopback;
use std::{future::poll_fn, time::Duration};
use tokio::{
    io::{AsyncReadExt, DuplexStream},
    net::{UnixListener, UnixStream},
    task::JoinSet,
    time::timeout,
};
use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};
use yamux::{Config, Connection, Mode};

pub(super) async fn dial(mut control: UnixStream, relay: &str) -> Result<(), String> {
    let url = validate_wss_or_loopback(relay)?;
    if !url
        .query_pairs()
        .any(|(key, value)| key == "role" && value == "client")
    {
        return Err("Expected client grant".into());
    }
    let (ws, _) = tokio::select! {
        _=control.read_u8()=>return Ok(()),
        result=link_relay::pair(url.as_ref(),None)=>result?,
    };
    let dir = tempfile::tempdir().map_err(|_| "Cannot create stream directory")?;
    let path = dir.path().join("streams.sock");
    let listener = UnixListener::bind(&path).map_err(|_| "Cannot bind stream socket")?;
    write_json(&mut control, &serde_json::json!({"path":path}))
        .await
        .map_err(|_| "Client closed")?;
    link_ws::pump(ws, true, |io| multiplex(io, control, listener)).await;
    Ok(())
}

async fn multiplex(io: DuplexStream, mut control: UnixStream, listener: UnixListener) -> String {
    let mut config = Config::default();
    config.set_max_num_streams(MAX_STREAMS + 1);
    let mut connection = Connection::new(io.compat(), config, Mode::Client);
    let mut streams = JoinSet::new();
    loop {
        tokio::select! {
            _=control.read_u8()=>return "Client closed".into(),
            Some(_)=streams.join_next()=>{},
            _=poll_fn(|cx|connection.poll_next_inbound(cx))=>return "Relay closed".into(),
            result=listener.accept(),if streams.len()<=MAX_STREAMS=>{
                let Ok((mut socket,_))=result else {return "Client listener closed".into();};
                let Ok(Ok(stream))=timeout(Duration::from_secs(10),poll_fn(|cx|connection.poll_new_outbound(cx))).await else {return "Cannot open stream".into();};
                streams.spawn(async move {
                    tokio::io::copy_bidirectional(&mut socket,&mut stream.compat()).await
                });
            }
        }
    }
}
