//! A delegated client has no user credentials and cannot renew its own grant.
use super::{
    frame::{ClientInfo, Control, OpenPayload, read_json, write_json},
    link_relay, link_ws,
    mux::{MuxClient, MuxError, OPEN_STREAM_TIMEOUT},
    policy,
    registry::parse_target,
    session::{MAX_STREAMS, PROTOCOL_VERSION},
    ticket::TicketKeys,
};
use crate::config::{validate_https_or_loopback, validate_wss_or_loopback};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::Deserialize;
use std::{io, net::Ipv4Addr, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, BufReader, DuplexStream},
    net::TcpListener,
    task::JoinSet,
    time::timeout,
};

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
    policy::authorize_device_target(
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
        || claims.managed_link != Some(policy::delegated_link(&grant.pipe_id))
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
            watch_relay: false,
            versions: [PROTOCOL_VERSION; 2],
            ticket: ticket.into(),
            client,
        },
        open: OpenPayload {
            pair_id: None,
            operation: None,
            address: None,
            target,
            reason: None,
            thread_id: None,
            thread_title: None,
        },
    };
    // This paired relay is also the revocation channel. Its authenticated
    // session must live for the entire delegation, including on older hosts.
    let reason = link_ws::pump(ws, |io| async {
        pipe.serve(io)
            .await
            .err()
            .unwrap_or_else(|| "Pipe closed".into())
    })
    .await;
    Err(reason)
}

struct Pipe {
    listener: TcpListener,
    node_id: String,
    hello: Control,
    open: OpenPayload,
}

impl Pipe {
    async fn serve(&self, io: DuplexStream) -> Result<(), String> {
        let mux = MuxClient::new(io, MAX_STREAMS + 1);
        let mut control = mux
            .open_stream(OPEN_STREAM_TIMEOUT)
            .await
            .map_err(|_| "Cannot open control")?;
        let welcome = async {
            write_json(&mut control, &self.hello).await?;
            read_json::<Control>(&mut control).await
        };
        let reply = tokio::select! {
            _ = mux.closed() => return Err("Link closed during handshake".into()),
            reply = timeout(Duration::from_secs(10), welcome) => reply,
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
        eprintln!("{addr} relay connected");
        let mut tasks = JoinSet::new();
        let closed = read_json::<Control>(&mut control);
        tokio::pin!(closed);
        loop {
            tokio::select! {
              _=&mut closed=>return Err("Node ended the session".into()),
              _=mux.closed()=>return Err("Node disconnected".into()),
              Some(_)=tasks.join_next()=>{},
              socket=self.listener.accept(),if tasks.len()<MAX_STREAMS=>{
                 let (mut socket,_)=socket.map_err(|_|"Local listener closed")?;
                 let mut stream=mux.open_stream(OPEN_STREAM_TIMEOUT).await.map_err(|err| match err {
                     MuxError::Closed => "Node disconnected",
                     MuxError::TooManyStreams | MuxError::TimedOut => "Cannot open stream",
                 })?;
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
}
