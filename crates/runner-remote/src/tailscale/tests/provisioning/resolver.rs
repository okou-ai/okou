//! Owned resolution and TCP dialing, including the provider request deadline.

use std::{
    future::pending,
    io,
    net::{Ipv4Addr, Ipv6Addr, SocketAddr},
    time::Duration,
};

use runner_types::ids::RunId;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::{Instant, timeout};
use tokio_util::sync::CancellationToken;

use super::super::fixture::bounded;
use crate::{
    tailscale::tests::fixture::Cache,
    tailscale::{
        Failure, Key, Work, diagnostics,
        evidence::Trace,
        provisioning_io::{Admission, Api, Dial},
        resolver::{Resolver, connect_addresses},
    },
};

const PREFERRED: SocketAddr =
    SocketAddr::V6(std::net::SocketAddrV6::new(Ipv6Addr::LOCALHOST, 443, 0, 0));
const ALTERNATE: SocketAddr = SocketAddr::V4(std::net::SocketAddrV4::new(Ipv4Addr::LOCALHOST, 443));

#[tokio::test(start_paused = true)]
async fn an_immediately_refused_address_does_not_delay_the_alternate() {
    let started = Instant::now();
    let connected = connect_addresses(vec![PREFERRED, ALTERNATE], async |address| {
        if address == PREFERRED {
            return Err(io::ErrorKind::ConnectionRefused.into());
        }
        Ok(address)
    })
    .await
    .unwrap();
    assert_eq!(connected, ALTERNATE);
    assert_eq!(started.elapsed(), Duration::ZERO);
}

#[tokio::test(start_paused = true)]
async fn a_stalled_address_does_not_block_the_alternate_and_is_dropped_when_it_wins() {
    let released = CancellationToken::new();
    let started = Instant::now();
    let race = connect_addresses(vec![PREFERRED, ALTERNATE], async |address| {
        if address == PREFERRED {
            let _socket = released.clone().drop_guard();
            return pending().await;
        }
        Ok(address)
    });
    assert_eq!(
        timeout(Duration::from_secs(1), race).await.unwrap(),
        Ok(ALTERNATE)
    );
    assert!(started.elapsed() >= Duration::from_millis(250));
    assert!(released.is_cancelled());
}

#[tokio::test(start_paused = true)]
async fn the_earlier_attempt_can_still_win_after_the_alternate_starts() {
    let trace = Trace::new(true);
    let alternate_started = CancellationToken::new();
    let race = connect_addresses(vec![PREFERRED, ALTERNATE], async |address| {
        if address == PREFERRED {
            alternate_started.cancelled().await;
            return Ok(address);
        }
        alternate_started.cancel();
        pending().await
    });
    assert_eq!(
        timeout(Duration::from_secs(1), trace.clone().scope(race))
            .await
            .unwrap(),
        Ok(PREFERRED)
    );
    assert_eq!(trace.snapshot().unwrap().endpoints[0].address, PREFERRED);
}

#[derive(Clone, Default)]
struct StalledDial {
    alternate_started: CancellationToken,
    preferred_released: CancellationToken,
    alternate_released: CancellationToken,
}

impl Dial for StalledDial {
    type Io = tokio::io::DuplexStream;

    async fn connect(&self) -> Result<Self::Io, Failure> {
        connect_addresses(vec![PREFERRED, ALTERNATE], async |address| {
            let _socket = if address == PREFERRED {
                self.preferred_released.clone().drop_guard()
            } else {
                self.alternate_started.cancel();
                self.alternate_released.clone().drop_guard()
            };
            pending().await
        })
        .await
    }
}

#[tokio::test(start_paused = true)]
async fn cancelling_the_caller_drops_both_started_connections() {
    let dial = StalledDial::default();
    timeout(Duration::from_secs(1), async {
        tokio::select! {
            () = dial.alternate_started.cancelled() => {}
            result = dial.connect() => panic!("both connections should be pending: {result:?}"),
        }
    })
    .await
    .unwrap();
    assert!(dial.preferred_released.is_cancelled());
    assert!(dial.alternate_released.is_cancelled());
}

#[tokio::test(start_paused = true)]
async fn the_provider_deadline_drops_both_connections_ten_seconds_after_request_start() {
    let _domain = diagnostics::Guard::enter(&diagnostics::private_dispatch());
    let dial = StalledDial::default();
    let api = Api::new(dial.clone());
    let started = Instant::now();
    let request = api.request(
        ts_http_util::Method::POST,
        "/api/v2/oauth/token",
        "application/x-www-form-urlencoded",
        Vec::new(),
        None,
        Admission {
            cancelled: None,
            creation: None,
        },
    );
    let failure = timeout(Duration::from_secs(11), request)
        .await
        .unwrap()
        .unwrap_err();
    assert_eq!(failure, Failure::DomainFailed);
    assert_eq!(started.elapsed(), Duration::from_secs(10));
    assert!(dial.preferred_released.is_cancelled());
    assert!(dial.alternate_released.is_cancelled());
}

#[tokio::test]
async fn an_unowned_system_resolver_cannot_start_network_work() {
    assert_eq!(
        Resolver::new().resolve("localhost", 443).await,
        Err(Failure::DomainFailed)
    );
}

#[tokio::test]
async fn a_system_resolved_connection_remains_in_the_run_until_actual_socket_closure() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let peer = tokio::spawn(async move {
        let (mut io, _) = listener.accept().await.unwrap();
        let mut message = [0; 20];
        bounded(io.read_exact(&mut message)).await.unwrap();
        assert_eq!(&message, b"owned-system-resolve");
        let mut byte = [0];
        assert_eq!(bounded(io.read(&mut byte)).await.unwrap(), 0);
    });
    let cache = Cache::new();
    let run = cache.register(RunId::new_v4());
    let access = run.lookup(uuid::Uuid::new_v4()).unwrap();
    let trace = crate::tailscale::evidence::Trace::new(true);
    let observed = trace.clone();
    let work: Work = Box::new(move |control| {
        Box::pin(observed.scope(async move {
            let mut io = Resolver::new().connect("localhost", port).await?;
            io.write_all(b"owned-system-resolve")
                .await
                .map_err(|_| Failure::DomainFailed)?;
            control.ready();
            control.cancelled().cancelled().await;
            Ok(())
        }))
    });
    let node = access
        .native_node(
            Key {
                configuration: uuid::Uuid::new_v4(),
                generation: 1,
            },
            work,
        )
        .unwrap();
    bounded(node.ready()).await.unwrap();
    let snapshot = trace.snapshot().unwrap();
    assert_eq!(
        snapshot.endpoints[0].address,
        std::net::SocketAddr::from(([127, 0, 0, 1], port))
    );
    for stage in [
        crate::tailscale::evidence::Stage::ControlDns,
        crate::tailscale::evidence::Stage::ControlTcp,
    ] {
        assert!(
            snapshot.steps.iter().any(|step| step.stage == stage
                && step.status == crate::tailscale::evidence::Status::Passed)
        );
    }
    run.close();
    bounded(node.physical()).await.unwrap();
    bounded(run.shutdown_native()).await.unwrap();
    bounded(peer).await.unwrap();
}

async fn dns_fixture(action: &str) -> serde_json::Value {
    let address = std::env::var("OKOU_NATIVE_DNS_CONTROL")
        .expect("isolated DNS qualification harness required");
    let address: std::net::SocketAddr = address.parse().unwrap();
    assert_eq!(
        address.ip(),
        "127.0.0.2".parse::<std::net::IpAddr>().unwrap()
    );
    let mut io = bounded(tokio::net::TcpStream::connect(address))
        .await
        .unwrap();
    io.write_all(format!("{action}\n").as_bytes())
        .await
        .unwrap();
    let mut bytes = Vec::new();
    bounded(io.take(4096).read_to_end(&mut bytes))
        .await
        .unwrap();
    serde_json::from_slice(&bytes).unwrap()
}

#[tokio::test]
#[ignore = "requires an isolated resolv.conf and the owned loopback DNS fixture"]
async fn cancelled_system_dns_keeps_all_four_nodes_until_libc_and_runtime_physically_finish() {
    let cache = Cache::new();
    let run = cache.register(RunId::new_v4());
    let access = run.lookup(uuid::Uuid::new_v4()).unwrap();
    let mut nodes = Vec::new();
    for i in 0..4 {
        let work: Work = Box::new(move |_control| {
            Box::pin(async move {
                Resolver::new()
                    .resolve(&format!("n{i}.native-dns.invalid"), 443)
                    .await?;
                Ok(())
            })
        });
        nodes.push(
            access
                .native_node(
                    Key {
                        configuration: uuid::Uuid::new_v4(),
                        generation: 1,
                    },
                    work,
                )
                .unwrap(),
        );
    }
    bounded(async {
        loop {
            if dns_fixture("status").await["names"]
                .as_array()
                .unwrap()
                .len()
                == 4
            {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await;
    run.close();
    for node in &nodes {
        assert_eq!(bounded(node.ready()).await, Err(Failure::Cancelled));
    }
    assert_eq!(
        tokio::time::timeout(std::time::Duration::from_secs(8), run.shutdown_native())
            .await
            .unwrap(),
        Err(Failure::CleanupTimedOut)
    );
    let next = cache.register(RunId::new_v4());
    let fresh = next.lookup(uuid::Uuid::new_v4()).unwrap();
    let inert: Work = Box::new(|_| Box::pin(async { Ok(()) }));
    assert!(matches!(
        fresh.native_node(
            Key {
                configuration: uuid::Uuid::new_v4(),
                generation: 1
            },
            inert
        ),
        Err(crate::ssh::FailureReason::ResourceExhausted)
    ));
    assert!(dns_fixture("release").await["released"].as_u64().unwrap() >= 4);
    for node in &nodes {
        bounded(node.physical()).await.unwrap();
    }
    assert_eq!(run.shutdown_native().await, Err(Failure::CleanupTimedOut));
    // Actual TCP can start again only after all cancelled libc workers and
    // their native runtimes have completed their physical joins.
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let peer = tokio::spawn(async move {
        let (mut io, _) = listener.accept().await.unwrap();
        let mut message = [0; 17];
        bounded(io.read_exact(&mut message)).await.unwrap();
        assert_eq!(&message, b"DNS-retired-once!");
        let mut byte = [0];
        assert_eq!(bounded(io.read(&mut byte)).await.unwrap(), 0);
    });
    let work: Work = Box::new(move |control| {
        Box::pin(async move {
            let mut io = tokio::net::TcpStream::connect(address)
                .await
                .map_err(|_| Failure::DomainFailed)?;
            io.write_all(b"DNS-retired-once!")
                .await
                .map_err(|_| Failure::DomainFailed)?;
            control.ready();
            control.cancelled().cancelled().await;
            Ok(())
        })
    });
    let node = fresh
        .native_node(
            Key {
                configuration: uuid::Uuid::new_v4(),
                generation: 1,
            },
            work,
        )
        .unwrap();
    bounded(node.ready()).await.unwrap();
    next.close();
    bounded(node.physical()).await.unwrap();
    bounded(next.shutdown_native()).await.unwrap();
    bounded(peer).await.unwrap();
}
