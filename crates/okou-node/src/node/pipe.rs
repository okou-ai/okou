//! A delegated client has no user credentials and cannot renew its own grant.
use super::{
    frame::{ClientInfo, Control, OpenPayload, read_json, write_json},
    link_relay, link_webrtc, link_ws,
    registry::{parse_target, target_policy},
    session::{MAX_STREAMS, PROTOCOL_VERSION},
    ticket::TicketKeys,
};
use crate::config::{validate_https_or_loopback, validate_wss_or_loopback};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::Deserialize;
use std::{future::poll_fn, io, net::Ipv4Addr, task::Poll, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, BufReader, DuplexStream},
    net::{TcpListener, TcpStream},
    sync::watch,
    task::JoinSet,
    time::timeout,
};
use tokio_util::compat::{FuturesAsyncReadCompatExt, TokioAsyncReadCompatExt};
use yamux::{Config, Connection, Mode};

#[derive(Deserialize)]
struct Delegation {
    grant: Grant,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Grant {
    pipe_id: String,
    sub: String,
    port: u16,
    exp: u64,
    client_sig: String,
    relay_url: String,
    web_rtc_token: Option<String>,
}

pub async fn run(id: uuid::Uuid, port: u16, target: String, api_url: &str) -> Result<(), String> {
    validate_https_or_loopback(api_url, "API")?;
    let mut ticket = String::new();
    BufReader::new(tokio::io::stdin().take(65537))
        .read_line(&mut ticket)
        .await
        .map_err(|_| "Cannot read ticket")?;
    if ticket.len() > 65536 {
        return Err("Ticket too large".into());
    }
    let ticket = ticket.trim();
    let node_id = id.to_string();
    let claims = TicketKeys::from_api(api_url)
        .verify(ticket, &node_id)
        .await
        .map_err(|e| e.to_string())?;
    let client = ClientInfo {
        kind: "cli".into(),
        version: env!("CARGO_PKG_VERSION").into(),
    };
    target_policy(
        parse_target(&target).ok_or("Invalid target")?,
        &claims,
        &client,
    )?;
    let Delegation { grant } = ticket
        .split('.')
        .nth(1)
        .and_then(|s| URL_SAFE_NO_PAD.decode(s).ok())
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .ok_or("Expected a delegated pipe ticket")?;
    if grant.port != crate::pipe_host::DELEGATED_PORT
        || claims.managed_link != Some(format!("relay:delegate:{}", grant.pipe_id))
    {
        return Err("Wrong pipe grant".into());
    }
    let mut url = validate_wss_or_loopback(&grant.relay_url)?;
    url.set_path(&format!("/v1/pipes/{}", grant.pipe_id));
    url.set_query(None);
    url.query_pairs_mut()
        .append_pair("role", "client")
        .append_pair("mode", "tunnel")
        .append_pair("sub", &grant.sub)
        .append_pair("port", &grant.port.to_string())
        .append_pair("exp", &grant.exp.to_string())
        .append_pair("sig", &grant.client_sig);
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, port))
        .await
        .map_err(|e| format!("Cannot bind local port: {e}"))?;
    let (ws, _) = link_relay::pair(url.as_ref(), None)
        .await
        .map_err(|_| "Cannot pair relay. Request a fresh ticket")?;
    let pipe = Pipe {
        listener,
        node_id,
        hello: Control::Hello {
            versions: [PROTOCOL_VERSION; 2],
            ticket: ticket.into(),
            client,
        },
        open: OpenPayload {
            target,
            reason: None,
            thread_id: None,
            thread_title: None,
        },
    };
    let (ready, mut preferred) = watch::channel(false);
    let direct = async {
        if let Some(token) = grant.web_rtc_token {
            link_webrtc::dial(&grant.pipe_id, &token, |io| {
                pipe.serve(io, Carrier::Direct(ready))
            })
            .await;
        }
    };
    let relay = link_ws::pump(ws, true, |io| async {
        pipe.serve(io, Carrier::Relay(&mut preferred))
            .await
            .err()
            .unwrap_or_else(|| "Pipe closed".into())
    });
    tokio::pin!(relay);
    let reason = tokio::select! {
      reason=&mut relay=>reason,
      ()=direct=>relay.await,
    };
    Err(reason)
}

struct Pipe {
    listener: TcpListener,
    node_id: String,
    hello: Control,
    open: OpenPayload,
}
enum Carrier<'a> {
    Relay(&'a mut watch::Receiver<bool>),
    Direct(watch::Sender<bool>),
}

impl Pipe {
    async fn serve(&self, io: DuplexStream, mut carrier: Carrier<'_>) -> Result<(), String> {
        let mut config = Config::default();
        config.set_max_num_streams(MAX_STREAMS + 1);
        let mut conn = Connection::new(io.compat(), config, Mode::Client);
        let mut control = poll_fn(|cx| conn.poll_new_outbound(cx))
            .await
            .map_err(|_| "Cannot open control")?
            .compat();
        let welcome = async {
            write_json(&mut control, &self.hello).await?;
            read_json::<Control>(&mut control).await
        };
        let reply = tokio::select! {
            _=poll_fn(|cx|conn.poll_next_inbound(cx))=>return Err("Link closed during handshake".into()),
            reply=timeout(Duration::from_secs(10),welcome)=>reply,
        };
        let Ok(Ok(Control::Welcome {
            node_id,
            services,
            version: PROTOCOL_VERSION,
            ..
        })) = reply
        else {
            return Err("Node rejected ticket".into());
        };
        let scope = if self.open.target.starts_with("tcp://") {
            "tcp"
        } else {
            &self.open.target
        };
        if node_id != self.node_id || !services.iter().any(|svc| svc == scope) {
            return Err("Unexpected node or service".into());
        }
        let addr = self
            .listener
            .local_addr()
            .map_err(|_| "Local listener closed")?;
        match &carrier {
            Carrier::Direct(tx) => {
                tx.send_replace(true);
                eprintln!("{addr} ready via WebRTC");
            }
            Carrier::Relay(_) => eprintln!("{addr} relay connected"),
        }
        let mut tasks = JoinSet::new();
        let closed = read_json::<Control>(&mut control);
        tokio::pin!(closed);
        loop {
            tokio::select! {
              _=&mut closed=>return Err("Node ended the session".into()),
              _=poll_fn(|cx|conn.poll_next_inbound(cx))=>return Err("Node disconnected".into()),
              Some(_)=tasks.join_next()=>{},
              socket=self.accept(&mut carrier),if tasks.len()<MAX_STREAMS=>{
                 let mut socket=socket.map_err(|_|"Local listener closed")?;
                 let mut stream=open_outbound(&mut conn).await?.compat();
                 let open=self.open.clone();
                 tasks.spawn(async move {
                     write_json(&mut stream,&open).await?;
                     if matches!(read_json::<Control>(&mut stream).await?,Control::Opened){
                        tokio::io::copy_bidirectional(&mut stream,&mut socket).await?;
                     }else{eprintln!("Node refused target");}
                     Ok::<_,io::Error>(())
                 });
              }
            }
        }
    }
    // Only new connections change carrier. An interrupted stream is never replayed.
    async fn accept(&self, carrier: &mut Carrier<'_>) -> io::Result<TcpStream> {
        if let Carrier::Relay(rx) = carrier {
            loop {
                let direct = *rx.borrow_and_update();
                tokio::select! {
                  biased;
                  changed=rx.changed()=>if changed.is_err(){break},
                  result=self.listener.accept(), if !direct=>return result.map(|(s,_)|s),
                }
            }
        }
        self.listener.accept().await.map(|(s, _)| s)
    }
}

async fn open_outbound<T>(conn: &mut Connection<T>) -> Result<yamux::Stream, String>
where
    T: futures_util::AsyncRead + futures_util::AsyncWrite + Unpin,
{
    timeout(
        Duration::from_secs(10),
        poll_fn(|cx| {
            // Drain dropped-stream notifications and drive I/O so `poll_new_outbound`
            // reflects completed tasks and cannot stall waiting for connection progress.
            match conn.poll_next_inbound(cx) {
                Poll::Ready(Some(Err(_)) | None | Some(Ok(_))) => {
                    return Poll::Ready(Err("Node disconnected".to_string()));
                }
                Poll::Pending => {}
            }
            match conn.poll_new_outbound(cx) {
                Poll::Ready(Ok(stream)) => Poll::Ready(Ok(stream)),
                Poll::Ready(Err(yamux::ConnectionError::TooManyStreams)) => Poll::Pending,
                Poll::Ready(Err(_)) => Poll::Ready(Err("Cannot open stream".to_string())),
                Poll::Pending => Poll::Pending,
            }
        }),
    )
    .await
    .map_err(|_| "Cannot open stream".to_string())?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn open_outbound_reclaims_dropped_stream_before_opening() {
        let (client_io, _server_io) = tokio::io::duplex(4096);
        let mut config = Config::default();
        config.set_max_num_streams(2);
        let mut conn = Connection::new(client_io.compat(), config, Mode::Client);

        let _control = open_outbound(&mut conn).await.unwrap();
        let data = open_outbound(&mut conn).await.unwrap();
        drop(data);

        // Without driving `poll_next_inbound`, yamux would reject this with `TooManyStreams`.
        let _next = open_outbound(&mut conn)
            .await
            .expect("should reclaim dropped stream slot");
    }
}
