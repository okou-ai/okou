use std::sync::Arc;

use futures_util::{SinkExt, StreamExt};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;

use crate::config::validate_wss_or_loopback;
use crate::node::{context::NodeContext, link_ws, policy, session::LinkKind};
use crate::pipe_host::{CONNECT_TIMEOUT, HEARTBEAT_INTERVAL, PIPE_PAIR_TIMEOUT, dial_relay};

/// Dials the relay as `role=host` and serves one tunnel session over it.
pub async fn run_relay_tunnel(
    host_url: &str,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) -> String {
    let mut managed = None;
    let dial_url = match validate_wss_or_loopback(host_url) {
        Ok(mut url) => {
            let subject = url.query_pairs().find(|(key, _)| key == "sub");
            let port = url.query_pairs().find(|(key, _)| key == "port");
            if let (Some((_, sub)), Some((_, value))) = (subject, port)
                && let Ok(port) = value.parse::<u16>()
            {
                managed = policy::managed_link(&sub, port);
            }
            url.query_pairs_mut().append_pair("mode", "tunnel");
            url.to_string()
        }
        Err(err) => return err,
    };
    let (ws, headers) = tokio::select! {
        ()=cancel.cancelled()=>return ctx.cancel_reason().to_string(),
        result=pair(&dial_url,None)=>match result { Ok(ws)=>ws, Err(error)=>return error },
    };
    let kind = relay_kind(managed, &headers);
    link_ws::run_ws_link(ws, ctx, cancel, kind).await
}

fn relay_kind(
    managed: Option<String>,
    headers: &tokio_tungstenite::tungstenite::http::HeaderMap,
) -> LinkKind {
    let field = |key: &str, len: usize| {
        let code = headers.get(key)?.to_str().ok()?;
        (code.len() == len && code.bytes().all(|b| b.is_ascii_uppercase())).then(|| code.to_owned())
    };
    LinkKind::Relay {
        managed,
        colo: field("x-okou-colo", 3),
        country: field("x-okou-country", 2),
    }
}

pub(super) async fn pair(
    url: &str,
    connected: Option<tokio::sync::oneshot::Sender<()>>,
) -> Result<
    (
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
        tokio_tungstenite::tungstenite::http::HeaderMap,
    ),
    String,
> {
    let (mut ws, headers) = dial_relay(url, CONNECT_TIMEOUT).await?;
    if let Some(ready) = connected {
        let _ = ready.send(());
    }
    let mut heartbeat = tokio::time::interval(HEARTBEAT_INTERVAL);
    let deadline = tokio::time::sleep(PIPE_PAIR_TIMEOUT);
    tokio::pin!(deadline);
    loop {
        tokio::select! {
            () = &mut deadline => return Err("Relay pairing timed out".into()),
            _ = heartbeat.tick() => {
                if ws.send(Message::Text("ping".into())).await.is_err() {
                    return Err("relay closed".into());
                }
            }
            message = ws.next() => match message {
                Some(Ok(Message::Text(text))) if text == "pong" => {}
                Some(Ok(Message::Text(text))) => match link_ws::relay_control(&text) {
                    Ok(()) => break,
                    Err(reason) => return Err(reason),
                },
                Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                _ => return Err("relay closed before pairing".into()),
            }
        }
    }
    Ok((ws, headers))
}

pub async fn run_woken_tunnel(
    request: crate::pipe_host::PipeWakeRequest,
    ctx: Arc<NodeContext>,
    cancel: CancellationToken,
) -> String {
    let host_url = &request.host_url;
    let pipe_id = &request.pipe_id;
    if request.delegated {
        let Ok(mut url) = validate_wss_or_loopback(host_url) else {
            return "Invalid relay URL".into();
        };
        url.query_pairs_mut().append_pair("mode", "tunnel");
        let (ws, headers) = tokio::select! {
            ()=cancel.cancelled()=>return ctx.cancel_reason().to_string(),
            result=pair(url.as_ref(),None)=>match result {Ok(ws)=>ws, Err(reason)=>return reason},
        };
        return link_ws::run_ws_link(
            ws,
            ctx,
            cancel,
            relay_kind(Some(policy::delegated_link(pipe_id)), &headers),
        )
        .await;
    }
    run_relay_tunnel(host_url, ctx, cancel).await
}
