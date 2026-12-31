//! One registration and one serial transport writer per inbound endpoint.
//! Device and Run adapters own authentication and the lifetime of their grants.
use std::{sync::Arc, time::Duration};

use tokio::sync::{Notify, watch};
use tokio_util::sync::CancellationToken;

use super::{
    context::{NodeContext, NodeKind, SandboxStop},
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
    ) -> Result<Relays, Self::Error>;
    async fn presence(
        &self,
        grant: &Self::Grant,
        stop: CancellationToken,
    ) -> Result<(), Self::Error>;
    fn relay_error(&self, error: String) -> Self::Error;
    fn endpoint_error(&self) -> Self::Error;
    async fn drain(&self);
    // A Run can withdraw by endpoint even if the register response was lost.
    // A device needs the connection ID returned by a successful registration.
    // Withdrawal can be the first response to report a lost registration.
    async fn unregister(&self, grant: Option<&Self::Grant>, failure: Option<&mut Self::Error>);
}

// Devices register a live listener. Runs must authenticate the assignment
// before accepting traffic or installing the API's ticket verification keys.
pub(crate) enum Endpoint<'a> {
    Device(Box<IrohHost>),
    Run(Box<IrohIdentity>, &'a Notify),
}

pub(crate) async fn run<H: Host>(
    api: &H,
    mut endpoint: Endpoint<'_>,
    binding: &str,
    mut state: watch::Receiver<H::State>,
    shutdown: &CancellationToken,
) -> Result<(), H::Error> {
    // Discovery is cancellable. Once the registration is sent we must get
    // the reply so shutdown can withdraw the right endpoint.
    let discovery = async {
        match &mut endpoint {
            Endpoint::Device(host) => host.registration(binding).await,
            Endpoint::Run(identity, _) => identity.registration(binding),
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
        Err(mut error) => {
            if let Endpoint::Device(host) = endpoint {
                host.shutdown().await;
            } else {
                api.drain().await;
            }
            api.unregister(None, Some(&mut error)).await;
            return Err(error);
        }
    };
    let (mut host, pending) = match endpoint {
        Endpoint::Device(host) => (Some(*host), None),
        Endpoint::Run(identity, requested) => (None, Some((identity, requested))),
    };
    let stop = CancellationToken::new();
    let presence = api.presence(&grant, stop.clone());
    tokio::pin!(presence);
    let (mut result, presence_done) = tokio::select! {
        biased;
        () = shutdown.cancelled() => (Ok(()), false),
        result = &mut presence => (result, true),
        result = async {
            if let Some((identity, requested)) = pending {
                // Only one waiter for this registration, even on concurrent dials.
                requested.notified().await;
                host = Some(IrohHost::bind(*identity, context.clone(), shutdown.child_token())
                    .await
                    .map_err(|_| api.endpoint_error())?);
            }
            let host = host.as_mut().ok_or_else(|| api.endpoint_error())?;
            refresh(api, &grant, host, binding, state, (observed, transport), relays).await
        } => (result, false),
    };
    stop.cancel();
    let close = async {
        if !presence_done {
            let _ = presence.await;
        }
    };
    let teardown = async {
        if context.kind == NodeKind::Sandbox {
            // All listeners and publishers must see the same cause before drain wakes them.
            context.sandbox_stop.get_or_init(|| match result {
                Ok(()) => SandboxStop::RunExit,
                Err(_) => SandboxStop::HostFailure,
            });
        }
        api.drain().await;
        context.shutdown();
        let shutdown_host = async {
            if let Some(host) = host {
                host.shutdown().await;
            }
        };
        tokio::join!(
            shutdown_host,
            api.unregister(Some(&grant), result.as_mut().err())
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
    host.configure(&initial.urls, initial.token, initial.timeout)
        .await
        .map_err(|error| api.relay_error(error))?;
    let mut check_now = true;
    loop {
        let event = if std::mem::take(&mut check_now) {
            HostEvent::AddressChanged
        } else {
            tokio::select! {
                event = host.next_event() => event.ok_or_else(|| api.endpoint_error())?,
                Ok(()) = state.changed() => HostEvent::AddressChanged,
            }
        };
        let next = host.registration(binding).await;
        let current = state.borrow_and_update().clone();
        let changed = next.relay_urls != published.relay_urls
            || next.direct_addrs != published.direct_addrs
            || observed != current;
        if !changed && !matches!(event, HostEvent::RefreshCredentials) {
            continue;
        }
        let relays = api.publish(grant, &next, &current).await?;
        published = next;
        observed = current;
        check_now = host
            .configure(&relays.urls, relays.token, relays.timeout)
            .await
            .map_err(|error| api.relay_error(error))?;
    }
}
