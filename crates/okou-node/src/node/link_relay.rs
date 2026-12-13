use std::sync::Arc;

use futures_util::{SinkExt, StreamExt};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;

use crate::config::validate_wss_or_loopback;
use crate::node::{context::NodeContext, link_ws, session::LinkKind};
use crate::pipe_host::{CONNECT_TIMEOUT, HEARTBEAT_INTERVAL, PIPE_PAIR_TIMEOUT, dial_relay};

/// Dials the relay as `role=host` and serves one tunnel session over it.
pub async fn run_relay_tunnel(
    host_url: &str,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) -> String {
    let dial_url = match validate_wss_or_loopback(host_url) {
        Ok(mut url) => {
            url.query_pairs_mut().append_pair("mode", "tunnel");
            url.to_string()
        }
        Err(err) => return err,
    };
    let mut ws = tokio::select! {
        () = cancel.cancelled() => return ctx.cancel_reason().to_string(),
        res = dial_relay(&dial_url, CONNECT_TIMEOUT) => match res {
            Ok(ws) => ws,
            Err(err) => return err,
        },
    };

    let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
    let deadline = tokio::time::sleep(PIPE_PAIR_TIMEOUT);
    tokio::pin!(deadline);
    loop {
        tokio::select! {
            () = cancel.cancelled() => return ctx.cancel_reason().into(),
            () = &mut deadline => return "Relay pairing timed out".into(),
            _ = heartbeat.tick() => {
                if ws.send(Message::Text("ping".into())).await.is_err() {
                    return "relay closed".into();
                }
            }
            message = ws.next() => match message {
                Some(Ok(Message::Text(text))) if text == "pong" => {}
                Some(Ok(Message::Text(text))) => match link_ws::relay_control(&text) {
                    Ok(()) => break,
                    Err(reason) => return reason,
                },
                Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                _ => return "relay closed before pairing".into(),
            }
        }
    }
    link_ws::run_ws_link(ws, ctx, cancel, LinkKind::Relay).await
}

/// The two links have independent lifetimes. Revocation cancels both.
pub(crate) async fn run_woken_tunnel(
    host_url: &str,
    pipe_id: &str,
    token: Option<String>,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) -> String {
    let relay = run_relay_tunnel(host_url, ctx.clone(), cancel.clone());
    if let Some(token) = token {
        let direct = super::link_webrtc::run(pipe_id, &token, ctx, cancel);
        let (reason, ()) = tokio::join!(relay, direct);
        reason
    } else {
        relay.await
    }
}
