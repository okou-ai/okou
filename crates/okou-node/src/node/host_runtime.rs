//! One registration and one serial transport writer per inbound endpoint.
//! Device and Run adapters own authentication and the lifetime of their grants.
use std::{sync::Arc, time::Duration};

use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use super::{
    context::NodeContext,
    iroh::{
        host::{HostEvent, IrohHost},
        identity::{IrohIdentity, IrohTransportRegistration as Transport},
    },
};

pub(crate) struct Relays {
    pub urls: Vec<String>,
    pub token: Option<String>,
    pub timeout: Duration,
}

pub(crate) struct Registration<G> {
    pub grant: G,
    pub context: Arc<NodeContext>,
    pub relays: Relays,
}

pub(crate) trait Host {
    type Grant;
    type Error;
    type State: Clone + PartialEq;

    async fn register(
        &self,
        transport: &Transport,
        state: &Self::State,
    ) -> Result<Registration<Self::Grant>, Self::Error>;
    async fn publish(
        &self,
        grant: &Self::Grant,
        transport: &Transport,
        state: &Self::State,
    ) -> Result<Option<Relays>, Self::Error>;
    async fn presence(
        &self,
        grant: &Self::Grant,
        stop: CancellationToken,
    ) -> Result<(), Self::Error>;
    fn relay_error(&self, error: String) -> Result<(), Self::Error>;
    fn endpoint_error(&self) -> Self::Error;
    async fn drain(&self);
    // A Run can withdraw by endpoint even if the register response was lost.
    // A device needs the generation returned by a successful registration.
    async fn unregister(&self, grant: Option<&Self::Grant>, failure: Option<&Self::Error>);
}

// Devices register a live listener. Runs must authenticate the assignment
// before accepting traffic or installing the API's ticket verification keys.
pub(crate) enum Endpoint {
    Device(Box<IrohHost>),
    Run(Box<IrohIdentity>),
}

pub(crate) async fn run<H: Host>(
    api: &H,
    mut endpoint: Endpoint,
    binding: &str,
    mut state: watch::Receiver<H::State>,
    shutdown: &CancellationToken,
) -> Result<(), H::Error> {
    // Discovery is cancellable. Once the registration is sent we must get
    // the reply so shutdown can withdraw the right generation.
    let discovery = async {
        match &mut endpoint {
            Endpoint::Device(host) => host.registration(binding).await,
            Endpoint::Run(identity) => identity.registration(binding),
        }
    };
    let transport = tokio::select! {
        biased;
        () = shutdown.cancelled() => {
            if let Endpoint::Device(host) = endpoint { host.shutdown().await; }
            return Ok(());
        }
        transport = discovery => transport,
    };
    let observed = state.borrow_and_update().clone();
    let Registration {
        grant,
        relays,
        context,
    } = match api.register(&transport, &observed).await {
        Ok(reply) => reply,
        Err(error) => {
            if let Endpoint::Device(host) = endpoint {
                host.shutdown().await;
            } else {
                api.drain().await;
            }
            api.unregister(None, Some(&error)).await;
            return Err(error);
        }
    };
    let mut host = match endpoint {
        Endpoint::Device(host) => *host,
        Endpoint::Run(identity) => {
            match IrohHost::bind(*identity, context.clone(), shutdown.child_token()).await {
                Ok(host) => host,
                Err(_) => {
                    api.drain().await;
                    context.shutdown();
                    let error = api.endpoint_error();
                    api.unregister(Some(&grant), Some(&error)).await;
                    return Err(error);
                }
            }
        }
    };

    let stop = CancellationToken::new();
    let presence = api.presence(&grant, stop.clone());
    tokio::pin!(presence);
    let (result, presence_done) = tokio::select! {
        biased;
        () = shutdown.cancelled() => (Ok(()), false),
        result = &mut presence => (result, true),
        result = refresh(api, &grant, &mut host, binding, state, (observed, transport), relays) => (result, false),
    };
    stop.cancel();
    let close = async {
        if !presence_done {
            let _ = presence.await;
        }
    };
    let teardown = async {
        api.drain().await;
        context.shutdown();
        tokio::join!(
            host.shutdown(),
            api.unregister(Some(&grant), result.as_ref().err())
        );
    };
    tokio::join!(close, teardown);
    result
}

async fn refresh<H: Host>(
    api: &H,
    grant: &H::Grant,
    host: &mut IrohHost,
    binding: &str,
    mut state: watch::Receiver<H::State>,
    (mut observed, mut published): (H::State, Transport),
    initial: Relays,
) -> Result<(), H::Error> {
    // Addresses can change during registration even if the API has no
    // relay directory. Sample once before waiting for the next change.
    if let Err(error) = host
        .configure(&initial.urls, initial.token, initial.timeout)
        .await
    {
        api.relay_error(error)?;
    }
    let mut check_now = true;
    let mut unpublished = false;
    loop {
        let event = if std::mem::take(&mut check_now) {
            HostEvent::AddressChanged
        } else {
            tokio::select! {
                event = host.next_event() => event.ok_or_else(|| api.endpoint_error())?,
                Ok(()) = state.changed() => HostEvent::AddressChanged,
                // Standalone devices retry dirty state only. Run failures are terminal.
                () = tokio::time::sleep(Duration::from_secs(15)), if unpublished => HostEvent::AddressChanged,
            }
        };
        let next = host.registration(binding).await;
        let current = state.borrow_and_update().clone();
        unpublished = next.relay_urls != published.relay_urls
            || next.direct_addrs != published.direct_addrs
            || observed != current;
        if !unpublished && !matches!(event, HostEvent::RefreshCredentials) {
            continue;
        }
        let Some(relays) = api.publish(grant, &next, &current).await? else {
            continue;
        };
        unpublished = false;
        published = next;
        observed = current;
        match host
            .configure(&relays.urls, relays.token, relays.timeout)
            .await
        {
            Ok(changed) => check_now = changed,
            Err(error) => api.relay_error(error)?,
        }
    }
}
