//! A standalone device keeps its registered endpoint while replacing Ably subscriptions.
use super::{ApiError, AuthorityLoss, NodeContext, v3_presence};
use ably_subscriber::{BoxError, SubscribeConfig, TokenRequest, TokenRequestStatus};
use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{sync::watch, time::Instant};
use tokio_util::sync::CancellationToken;

const FIRST_RETRY: Duration = Duration::from_secs(5);
const MAX_RETRY: Duration = Duration::from_secs(300);
const STABLE: Duration = Duration::from_secs(60);

#[derive(PartialEq)]
struct Target {
    channel: String,
    client_id: String,
}

impl Target {
    // The host API grants exactly one concrete presence channel. Its name can
    // change after registration. Never edit the signed capability or guess a name.
    fn from_request(request: &TokenRequest) -> Option<Self> {
        let client_id = request
            .client_id
            .as_ref()
            .filter(|id| !id.is_empty() && *id != "*")?;
        let channels: BTreeMap<String, Vec<String>> =
            serde_json::from_str(&request.capability).ok()?;
        if channels.len() != 1 {
            return None;
        }
        let (channel, ops) = channels.into_iter().next()?;
        if channel.is_empty()
            || channel.contains('*')
            || !ops.iter().any(|op| op == "presence")
            || !ops.iter().any(|op| op == "subscribe")
        {
            return None;
        }
        Some(Self {
            channel,
            client_id: client_id.clone(),
        })
    }
}

#[derive(Clone)]
enum End {
    Retry,
    Rotate(TokenRequest),
    Denied,
}

fn token_failure(error: &BoxError) -> End {
    if let Some(TokenRequestStatus(status)) = error.downcast_ref() {
        tracing::warn!(status, "Device presence token request failed");
        if matches!(status, 401 | 403 | 409) {
            return End::Denied;
        }
    } else {
        tracing::warn!("Device presence token request failed");
    }
    End::Retry
}

async fn listen(
    mut config: SubscribeConfig,
    client: &v3_presence::Client,
    stop: &CancellationToken,
    next: Option<TokenRequest>,
) -> End {
    let first = match next {
        Some(token) => token,
        None => match stop.run_until_cancelled((config.get_token)()).await {
            Some(Ok(token)) => token,
            Some(Err(error)) => return token_failure(&error),
            None => return End::Retry,
        },
    };
    let Some(target) = Target::from_request(&first) else {
        tracing::warn!("Invalid device presence token target");
        return End::Retry;
    };
    if config.channel != target.channel {
        tracing::info!("Device presence channel changed since registration");
        config.channel.clone_from(&target.channel);
    }
    let target = Arc::new(target);
    let first = Mutex::new(Some(first));
    let fetch = config.get_token;
    let (end, mut reason) = watch::channel(End::Retry);
    config.get_token = Box::new(move || {
        // subscribe() requests the first token through the same callback as
        // renewals. Pass it through exactly once, without another HTTP request.
        if let Some(token) = first.lock().unwrap_or_else(|e| e.into_inner()).take() {
            return Box::pin(async move { Ok(token) });
        }
        let request = fetch();
        let target = target.clone();
        let end = end.clone();
        Box::pin(async move {
            let token = request.await.inspect_err(|error| {
                if matches!(token_failure(error), End::Denied) {
                    end.send_replace(End::Denied);
                }
            })?;
            match Target::from_request(&token) {
                Some(new) if new == *target => Ok(token),
                Some(_) => {
                    // A different identity cannot be authorized on this socket.
                    end.send_replace(End::Rotate(token));
                    Err("Device presence target changed".into())
                }
                None => {
                    end.send_replace(End::Retry);
                    Err("Invalid device presence token target".into())
                }
            }
        })
    });

    let close = async {
        tokio::select! {
            () = stop.cancelled() => {},
            Ok(()) = reason.changed() => {},
        }
        client.disconnect();
    };
    if let Err(error) = v3_presence::listen(config, v3_presence::Host::Device(client), close).await
    {
        match error {
            ably_subscriber::Error::Protocol { code, .. } => {
                tracing::warn!(code, "Device presence setup failed")
            }
            ably_subscriber::Error::Http(error) => {
                tracing::warn!(status = ?error.status(), "Device presence exchange failed")
            }
            _ => tracing::warn!("Device presence setup failed"),
        }
    }
    reason.borrow().clone()
}

#[derive(Default)]
struct Recovery {
    delay: Duration,
    attached: Option<Instant>,
}

impl Recovery {
    fn offline(&mut self) {
        if self
            .attached
            .take()
            .is_some_and(|time| time.elapsed() >= STABLE)
        {
            self.delay = Duration::ZERO;
        }
    }

    fn retry(&mut self, changed: bool) -> Duration {
        self.offline();
        if self.delay.is_zero() {
            self.delay = FIRST_RETRY;
            if changed {
                return Duration::ZERO;
            }
        }
        let delay = self.delay;
        self.delay = (delay * 2).min(MAX_RETRY);
        // Spread retries over the last fifth of the interval, including at the cap.
        delay - delay * (uuid::Uuid::new_v4().as_fields().0 % 201) / 1000
    }
}

pub(super) async fn run(
    node: &Arc<NodeContext>,
    authority_loss: &AuthorityLoss,
    stop: &CancellationToken,
    config: impl Fn() -> SubscribeConfig,
    mut connected: impl FnMut(bool),
    handle: impl AsyncFn(v3_presence::Request) -> Result<(), ApiError>,
) -> Result<(), String> {
    let mut recovery = Recovery::default();
    let mut next = None;
    while !stop.is_cancelled() {
        // An old access watcher must never observe the replacement's snapshot.
        let (client, mut requests) = v3_presence::Client::new();
        node.set_v3(client.clone());
        let catalog = crate::node::catalog::start(node.clone(), client.clone());
        let control = async {
            while let Some(request) = requests.recv().await {
                match request.route {
                    "v3Ready" => {
                        recovery.attached = Some(Instant::now());
                        connected(true);
                    }
                    "v3Offline" => {
                        recovery.offline();
                        connected(false);
                    }
                    _ => handle(request).await?,
                }
            }
            Ok(End::Retry)
        };
        let cancel = stop.child_token();
        let listening = listen(config(), &client, &cancel, next.take());
        tokio::pin!(listening);
        let result = tokio::select! {
            biased;
            result = control => {
                cancel.cancel();
                match listening.await {
                    End::Denied => Ok(End::Denied),
                    _ => result,
                }
            }
            end = &mut listening => Ok(end),
        };
        client.disconnect();
        drop(catalog);
        drop(requests);
        if recovery.attached.is_some() {
            connected(false);
        }
        let rotation = match result {
            Ok(End::Retry) => None,
            Ok(End::Rotate(token)) => Some(token),
            Err(ApiError::ConnectionInvalid) => {
                authority_loss.access_conflict(node);
                return Err("Host access rejected. Check for a required okou-node update.".into());
            }
            Err(error @ ApiError::UpgradeRequired { .. }) => {
                node.revoke_all();
                return Err(error.to_string());
            }
            Ok(End::Denied) | Err(_) => {
                authority_loss.record(node);
                break;
            }
        };
        if stop.is_cancelled() {
            break;
        }
        let delay = recovery.retry(rotation.is_some());
        if delay.is_zero() {
            next = rotation;
        } else {
            // Never carry a time-limited signed request across a retry delay.
            tracing::warn!(?delay, "Retrying device presence");
            tokio::select! {
                () = stop.cancelled() => break,
                () = tokio::time::sleep(delay) => {}
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests;
