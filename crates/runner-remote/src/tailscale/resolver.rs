//! Resolver capacity belongs to the blocking work, including cancelled waiters.

use futures_util::{StreamExt, stream::FuturesUnordered};
use std::{
    io,
    net::{SocketAddr, ToSocketAddrs},
    sync::Arc,
    time::Duration,
};
use tokio::sync::Semaphore;

use super::{
    Failure,
    evidence::{self, Trace},
};

const ADDRESS_ATTEMPT_DELAY: Duration = Duration::from_millis(250);

#[derive(Clone)]
pub(super) struct Resolver {
    slots: Arc<Semaphore>,
}

impl Resolver {
    pub(super) fn new() -> Self {
        Self {
            slots: Arc::new(Semaphore::new(4)),
        }
    }

    pub(super) async fn resolve(&self, host: &str, port: u16) -> Result<Vec<SocketAddr>, Failure> {
        let stage = super::evidence::Trace::current().role().network_stages().0;
        super::evidence::observe(stage, self.resolve_owned(host, port)).await
    }

    async fn resolve_owned(&self, host: &str, port: u16) -> Result<Vec<SocketAddr>, Failure> {
        if !super::diagnostics::in_domain() || !super::region_map::hostname(host) || port == 0 {
            return Err(Failure::DomainFailed);
        }
        if let Ok(ip) = host.parse() {
            return Ok(vec![SocketAddr::new(ip, port)]);
        }
        let permit = Arc::clone(&self.slots)
            .try_acquire_owned()
            .map_err(|_| Failure::ResourceExhausted)?;
        let host = host.to_owned();
        // Dropping this async join cannot release the permit retained by libc
        // resolver work. The owning runtime joins every blocking descendant.
        tokio::task::spawn_blocking(move || {
            let _capacity = permit;
            (host.as_str(), port)
                .to_socket_addrs()
                .map(|addresses| addresses.take(32).collect())
        })
        .await
        .map_err(|_| Failure::DomainFailed)?
        .map_err(|_| Failure::DomainFailed)
    }

    pub(super) async fn connect(
        &self,
        host: &str,
        port: u16,
    ) -> Result<tokio::net::TcpStream, Failure> {
        let addresses = self.resolve(host, port).await?;
        connect_addresses(addresses, tokio::net::TcpStream::connect).await
    }
}

pub(super) async fn connect_addresses<Io>(
    addresses: Vec<SocketAddr>,
    connect: impl AsyncFn(SocketAddr) -> io::Result<Io>,
) -> Result<Io, Failure> {
    let trace = Trace::current();
    let mut addresses = addresses.into_iter();
    // The resolver caps the list at 32. Owning every dial here drops losing
    // sockets on success and all pending sockets when the caller stops waiting.
    let mut pending = FuturesUnordered::new();
    evidence::observe(trace.role().network_stages().1, async {
        loop {
            if let Some(address) = addresses.next() {
                trace.endpoint(address);
                let attempt = connect(address);
                pending.push(async move { attempt.await.map(|io| (address, io)) });
            }
            tokio::select! {
                biased;
                result = pending.next() => match result {
                    Some(Ok((address, io))) => {
                        trace.endpoint(address);
                        return Ok(io);
                    }
                    Some(Err(_)) => {}
                    None => return Err(Failure::DomainFailed),
                },
                () = tokio::time::sleep(ADDRESS_ATTEMPT_DELAY), if addresses.len() > 0 => {}
            }
        }
    })
    .await
}
