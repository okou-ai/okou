//! Optional cross-machine transport measurement. Only exchanges synthetic bytes.
use iroh::{Endpoint, EndpointAddr, RelayMode, endpoint::presets};
use iroh_relay::tls::CaTlsConfig;
use std::{
    env, io,
    time::{Duration, Instant},
};
use tokio::time::timeout;

const ALPN: &[u8] = b"okou-probe/1";
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

async fn probe() -> Result<()> {
    let ep = Endpoint::builder(presets::Minimal)
        .relay_mode(RelayMode::Default)
        .ca_tls_config(CaTlsConfig::system())
        .alpns(vec![ALPN.to_vec()])
        .bind()
        .await?;
    ep.online().await;
    if let Some(client) = env::args().nth(1) {
        let relay = ep
            .addr()
            .relay_urls()
            .next()
            .ok_or("no home relay")?
            .clone();
        println!("{} {relay}", ep.id());
        let conn = ep.accept().await.ok_or("endpoint closed")?.await?;
        if conn.remote_id() != client.parse::<iroh::EndpointId>()? {
            return Err("unexpected peer".into());
        }
        let (mut tx, mut rx) = conn.accept_bi().await?;
        for i in 0..15 {
            let mut data = vec![0; size(i)];
            rx.read_exact(&mut data).await?;
            tx.write_all(&data).await?;
        }
        tx.finish()?;
        conn.closed().await;
    } else {
        println!("Client ID: {}", ep.id());
        println!("Paste the peer ID and relay URL on one line.");
        let mut line = String::new();
        io::stdin().read_line(&mut line)?;
        let mut parts = line.split_whitespace();
        let addr = EndpointAddr::new(parts.next().ok_or("missing ID")?.parse()?)
            .with_relay_url(parts.next().ok_or("missing relay URL")?.parse()?);
        let start = Instant::now();
        let conn = ep.connect(addr, ALPN).await?;
        println!("Connected in {:?}", start.elapsed());
        let (mut tx, mut rx) = conn.open_bi().await?;
        for i in 0..15 {
            let data = vec![i; size(i)];
            let mut reply = vec![0; data.len()];
            let start = Instant::now();
            tx.write_all(&data).await?;
            rx.read_exact(&mut reply).await?;
            let elapsed = start.elapsed();
            assert_eq!(data, reply);
            let paths = conn.paths();
            let selected = paths
                .iter()
                .find(|p| p.is_selected())
                .ok_or("no selected path")?;
            let route = if selected.is_ip() { "direct" } else { "relay" };
            println!("{i} {route} {} bytes {elapsed:?}", data.len());
            if i < 12 {
                tokio::time::sleep(Duration::from_millis(800)).await;
            }
        }
        tx.finish()?;
        assert!(rx.read_to_end(1).await?.is_empty());
        conn.close(0u32.into(), b"done");
    }
    ep.close().await;
    Ok(())
}

fn size(i: u8) -> usize {
    if i == 12 { 1024 * 1024 } else { 64 }
}

#[tokio::main]
async fn main() -> Result<()> {
    timeout(Duration::from_secs(180), probe()).await?
}
