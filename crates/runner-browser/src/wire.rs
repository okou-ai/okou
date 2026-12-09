use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::future::BoxFuture;
use futures_util::stream::FuturesUnordered;
use futures_util::{FutureExt, SinkExt, StreamExt};
use serde_json::{Value, json};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc, oneshot};
use tokio::time::timeout;
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;
use tokio_util::time::{DelayQueue, delay_queue};

use crate::proxy::Lifecycle;
use crate::{
    Object, ProtocolError, ProxyExit, ProxyExitReason, ProxyLimits, UpstreamIo, text_field,
};

type Reply = Result<Value, ProtocolError>;
type Receipt = oneshot::Sender<PeerReply>;
type Check = Box<dyn FnOnce(Reply) -> Reply + Send>;
pub(crate) type DispatchCheck = Box<dyn FnOnce() -> Result<(), ProtocolError> + Send>;
type Observer = Arc<dyn Fn(&Object) + Send + Sync>;
type PeerId = u64;

struct PeerReply {
    result: Reply,
    barrier: Option<oneshot::Receiver<()>>,
}

pub(crate) enum PeerEvent {
    Message(QueuedEvent),
    Barrier(oneshot::Sender<()>),
}

#[derive(Clone)]
pub(crate) struct ControlWire {
    tx: mpsc::Sender<Command>,
    observers: Arc<Mutex<Vec<Observer>>>,
}

impl ControlWire {
    pub(crate) fn spawn(
        socket: WebSocketStream<Box<dyn UpstreamIo>>,
        lifecycle: &Arc<Lifecycle>,
        limits: ProxyLimits,
    ) -> Self {
        let (tx, commands) = mpsc::channel(256);
        let observers = Arc::new(Mutex::new(Vec::new()));
        let driver = Driver {
            socket,
            commands,
            observers: Arc::clone(&observers),
            lifecycle: Arc::clone(lifecycle),
            limits,
            next_id: 0,
            pending: HashMap::new(),
            deadlines: DelayQueue::new(),
            peers: HashMap::new(),
            dropped: FuturesUnordered::new(),
            sessions: HashMap::new(),
        };
        lifecycle.spawn(driver.run());
        Self { tx, observers }
    }

    pub(crate) fn observe(&self, observer: Observer) {
        self.observers
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .push(observer);
    }

    pub(crate) async fn request(
        &self,
        method: &str,
        params: Value,
        session: Option<&str>,
    ) -> Reply {
        self.checked_request(method, params, session, None).await
    }

    /// The check consumes the receipt in upstream order, before any later native event.
    pub(crate) async fn checked_request(
        &self,
        method: &str,
        params: Value,
        session: Option<&str>,
        check: Option<Check>,
    ) -> Reply {
        self.send(Request {
            method: method.into(),
            params,
            session: session.map(str::to_owned),
            peer: None,
            internal: true,
            ordered: false,
            check,
            dispatch: None,
        })
        .await
        .map(|reply| reply.result)?
    }

    async fn send(&self, request: Request) -> Result<PeerReply, ProtocolError> {
        let (reply, receipt) = oneshot::channel();
        self.tx
            .send(Command::Request(request, reply))
            .await
            .map_err(|_| ProtocolError::unconfirmed())?;
        receipt.await.map_err(|_| ProtocolError::unconfirmed())
    }

    pub(crate) async fn acquire(
        &self,
        permit: Arc<OwnedSemaphorePermit>,
        limits: ProxyLimits,
    ) -> Result<PeerConnection, ProtocolError> {
        let closed = CancellationToken::new();
        let (tx, events) = mpsc::channel(limits.max_peer_egress_messages);
        let (ready, receipt) = oneshot::channel();
        // Dropping this future during an incomplete upgrade cancels acquisition,
        // while the wire retains the receipt and retires any late native root.
        let acquire_guard = closed.clone().drop_guard();
        self.tx
            .send(Command::Acquire(Acquire {
                events: tx,
                allowance: Arc::new(Semaphore::new(limits.max_ws_message_bytes * 2)),
                closed: closed.clone(),
                ready,
                _permit: permit,
            }))
            .await
            .map_err(|_| ProtocolError::unconfirmed())?;
        let id = receipt.await.map_err(|_| ProtocolError::unconfirmed())??;
        Ok(PeerConnection {
            peer: PeerWire {
                id,
                control: self.clone(),
                closed,
            },
            events,
            _lifetime: acquire_guard,
        })
    }
}

#[derive(Clone)]
pub(crate) struct PeerWire {
    id: PeerId,
    control: ControlWire,
    pub(crate) closed: CancellationToken,
}

impl PeerWire {
    pub(crate) async fn request(
        &self,
        method: &str,
        params: Value,
        session: Option<&str>,
        internal: bool,
        dispatch: Option<DispatchCheck>,
    ) -> Reply {
        self.send(method, params, session, internal, false, dispatch)
            .await
    }

    /// Wait for the peer's ordered event task to drain every upstream event
    /// that preceded this response before returning the reply.
    pub(crate) async fn ordered_request(
        &self,
        method: &str,
        params: Value,
        session: Option<&str>,
        internal: bool,
        dispatch: Option<DispatchCheck>,
    ) -> Reply {
        self.send(method, params, session, internal, true, dispatch)
            .await
    }

    async fn send(
        &self,
        method: &str,
        params: Value,
        session: Option<&str>,
        internal: bool,
        ordered: bool,
        dispatch: Option<DispatchCheck>,
    ) -> Reply {
        let reply = tokio::select! {
            biased;
            () = self.closed.cancelled() => return Err(ProtocolError::unavailable_session()),
            result = self.control.send(Request {
                method: method.into(),
                params,
                session: session.map(str::to_owned),
                peer: Some(self.id),
                internal,
                ordered,
                check: None,
                dispatch,
            }) => result?,
        };
        if let Some(barrier) = reply.barrier {
            tokio::select! {
                biased;
                () = self.closed.cancelled() => return Err(ProtocolError::unavailable_session()),
                drained = barrier => {
                    if drained.is_err() {
                        return Err(ProtocolError::unconfirmed());
                    }
                }
            }
        }
        reply.result
    }
}

pub(crate) struct PeerConnection {
    pub(crate) peer: PeerWire,
    pub(crate) events: mpsc::Receiver<PeerEvent>,
    _lifetime: tokio_util::sync::DropGuard,
}

pub(crate) struct QueuedEvent {
    pub(crate) value: Object,
    _bytes: OwnedSemaphorePermit,
}

enum Command {
    Acquire(Acquire),
    Request(Request, Receipt),
}

struct Request {
    method: String,
    params: Value,
    session: Option<String>,
    peer: Option<PeerId>,
    internal: bool,
    ordered: bool,
    check: Option<Check>,
    dispatch: Option<DispatchCheck>,
}

struct Acquire {
    events: mpsc::Sender<PeerEvent>,
    allowance: Arc<Semaphore>,
    closed: CancellationToken,
    ready: oneshot::Sender<Result<PeerId, ProtocolError>>,
    // The peer slot is owned until the native root is retired, including a late receipt.
    _permit: Arc<OwnedSemaphorePermit>,
}

enum Lifetime {
    Acquiring(oneshot::Sender<Result<PeerId, ProtocolError>>),
    Cancelled,
    Attached(String),
    Releasing(String),
}

struct Peer {
    lifetime: Lifetime,
    events: mpsc::Sender<PeerEvent>,
    allowance: Arc<Semaphore>,
    closed: CancellationToken,
    _permit: Arc<OwnedSemaphorePermit>,
}

struct SessionOwner {
    peer: PeerId,
    parent: Option<String>,
}

enum PendingKind {
    Request {
        peer: Option<PeerId>,
        parent: Option<String>,
        attachment: bool,
        detached: Option<String>,
        ordered: bool,
        reply: Receipt,
        check: Option<Check>,
    },
    ExpiredAttachment {
        parent: Option<String>,
        peer: Option<PeerId>,
    },
    Acquire(PeerId),
    Release(PeerId),
    Detach {
        peer: Option<PeerId>,
        session: String,
    },
}

struct Pending {
    kind: PendingKind,
    deadline: Option<delay_queue::Key>,
}

struct Driver {
    socket: WebSocketStream<Box<dyn UpstreamIo>>,
    commands: mpsc::Receiver<Command>,
    observers: Arc<Mutex<Vec<Observer>>>,
    lifecycle: Arc<Lifecycle>,
    limits: ProxyLimits,
    next_id: u64,
    pending: HashMap<u64, Pending>,
    deadlines: DelayQueue<u64>,
    peers: HashMap<PeerId, Peer>,
    dropped: FuturesUnordered<BoxFuture<'static, PeerId>>,
    sessions: HashMap<String, SessionOwner>,
}

impl Driver {
    async fn run(mut self) {
        let cancel = self.lifecycle.cancel.clone();
        let exit = loop {
            tokio::select! {
                () = cancel.cancelled() => break ProxyExitReason::OwnerCancelled.into(),
                Some(id) = self.dropped.next(), if !self.dropped.is_empty() => {
                    if let Err(reason) = self.release(id).await {
                        break reason.into();
                    }
                }
                Some(expired) = self.deadlines.next(), if !self.deadlines.is_empty() => {
                    if self.expire(expired.into_inner()).is_err() {
                        break ProxyExitReason::ControlTransportRetired.into();
                    }
                }
                // Keep queued writes and native events fair under load.
                action = self.commands.recv() => match action {
                    Some(command) => {
                        if let Err(reason) = self.command(command).await {
                            break reason.into();
                        }
                    }
                    None => break ProxyExitReason::Closed.into(),
                },
                message = self.socket.next() => {
                    if let Err(exit) = self.message(message).await {
                        break exit;
                    }
                }
            }
        };
        self.lifecycle.stop(exit);
        for peer in self.peers.values() {
            peer.closed.cancel();
        }
        // Dropping the socket immediately retires all provider-owned sessions,
        // including unconfirmed acquisitions/releases.
    }

    async fn send(
        &mut self,
        id: u64,
        method: &str,
        params: Value,
        session: Option<&str>,
    ) -> Result<(), ProxyExitReason> {
        let mut envelope = Object::from_iter([
            ("id".into(), id.into()),
            ("method".into(), method.into()),
            ("params".into(), params),
        ]);
        if let Some(session) = session {
            envelope.insert("sessionId".into(), session.into());
        }
        let write = self
            .socket
            .send(Message::Text(Value::Object(envelope).to_string().into()));
        tokio::select! {
            biased;
            () = self.lifecycle.cancel.cancelled() => Err(ProxyExitReason::OwnerCancelled),
            result = timeout(self.limits.control_request_timeout, write) => match result {
                Ok(Ok(())) => Ok(()),
                _ => Err(ProxyExitReason::UpstreamSocketError),
            },
        }
    }

    fn reserve(&mut self, kind: PendingKind, deadline: Option<Duration>) -> u64 {
        self.next_id += 1;
        let id = self.next_id;
        self.pending.insert(
            id,
            Pending {
                kind,
                deadline: deadline.map(|limit| self.deadlines.insert(id, limit)),
            },
        );
        id
    }

    async fn command(&mut self, command: Command) -> Result<(), ProxyExitReason> {
        match command {
            Command::Acquire(acquire) => {
                if acquire.closed.is_cancelled() {
                    return Ok(());
                }
                // The acquisition request ID also identifies the logical peer.
                let id = self.next_id + 1;
                self.reserve(
                    PendingKind::Acquire(id),
                    Some(self.limits.peer_lifetime_timeout),
                );
                let closed = acquire.closed.clone();
                self.dropped.push(
                    async move {
                        closed.cancelled().await;
                        id
                    }
                    .boxed(),
                );
                self.peers.insert(
                    id,
                    Peer {
                        lifetime: Lifetime::Acquiring(acquire.ready),
                        events: acquire.events,
                        allowance: acquire.allowance,
                        closed: acquire.closed,
                        _permit: acquire._permit,
                    },
                );
                self.send(id, "Target.attachToBrowserTarget", json!({}), None)
                    .await
            }
            Command::Request(request, reply) => self.request(request, reply).await,
        }
    }

    async fn request(&mut self, request: Request, reply: Receipt) -> Result<(), ProxyExitReason> {
        if reply.is_closed() {
            return Ok(());
        }
        let parent = if let Some(peer_id) = request.peer {
            let Some(peer) = self.peers.get(&peer_id) else {
                let _ = reply.send(PeerReply {
                    result: Err(ProtocolError::unavailable_session()),
                    barrier: None,
                });
                return Ok(());
            };
            let Lifetime::Attached(root) = &peer.lifetime else {
                let _ = reply.send(PeerReply {
                    result: Err(ProtocolError::unavailable_session()),
                    barrier: None,
                });
                return Ok(());
            };
            if peer.closed.is_cancelled()
                || request.session.as_ref().is_some_and(|session| {
                    self.sessions
                        .get(session)
                        .is_none_or(|owner| owner.peer != peer_id)
                })
            {
                let _ = reply.send(PeerReply {
                    result: Err(ProtocolError::unavailable_session()),
                    barrier: None,
                });
                return Ok(());
            }
            Some(request.session.unwrap_or_else(|| root.clone()))
        } else {
            request.session
        };
        if let Some(check) = request.dispatch
            && let Err(error) = check()
        {
            let _ = reply.send(PeerReply {
                result: Err(error),
                barrier: None,
            });
            return Ok(());
        }
        let deadline = if request.peer.is_none() {
            Some(self.limits.control_request_timeout)
        } else {
            request
                .internal
                .then_some(self.limits.internal_inject_timeout)
        };
        let detached = (request.method == "Target.detachFromTarget")
            .then(|| {
                request
                    .params
                    .get("sessionId")
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty())
                    .map(str::to_owned)
            })
            .flatten();
        let id = self.reserve(
            PendingKind::Request {
                peer: request.peer,
                parent: parent.clone(),
                attachment: matches!(
                    request.method.as_str(),
                    "Target.attachToTarget" | "Target.attachToBrowserTarget"
                ),
                detached,
                ordered: request.ordered,
                reply,
                check: request.check,
            },
            deadline,
        );
        self.send(id, &request.method, request.params, parent.as_deref())
            .await
    }

    fn remove_pending(&mut self, id: u64) -> Option<PendingKind> {
        let pending = self.pending.remove(&id)?;
        if let Some(deadline) = pending.deadline.as_ref() {
            self.deadlines.remove(deadline);
        }
        Some(pending.kind)
    }

    fn expire(&mut self, id: u64) -> Result<(), ()> {
        let Some(pending) = self.pending.remove(&id) else {
            return Ok(());
        };
        if let PendingKind::Request {
            parent,
            peer,
            attachment,
            reply,
            ..
        } = pending.kind
        {
            let _ = reply.send(PeerReply {
                result: Err(ProtocolError::unconfirmed()),
                barrier: None,
            });
            if attachment {
                self.pending.insert(
                    id,
                    Pending {
                        kind: PendingKind::ExpiredAttachment { parent, peer },
                        deadline: Some(
                            self.deadlines.insert(id, self.limits.peer_lifetime_timeout),
                        ),
                    },
                );
            }
            Ok(())
        } else {
            // A native attachment or release without a receipt still has
            // authority until the entire provider transport is retired.
            Err(())
        }
    }

    async fn message(
        &mut self,
        message: Option<Result<Message, tokio_tungstenite::tungstenite::Error>>,
    ) -> Result<(), ProxyExit> {
        let message = message
            .ok_or_else(|| ProxyExit::from(ProxyExitReason::UpstreamSocketClosed))?
            .map_err(|_| ProxyExitReason::UpstreamSocketError)?;
        match message {
            Message::Text(text) => {
                if text.len() > self.limits.max_ws_message_bytes {
                    return Err(ProxyExitReason::UpstreamSocketError.into());
                }
                let value: Object = serde_json::from_str(&text)
                    .map_err(|_| ProxyExitReason::UpstreamSocketError)?;
                if let Some(id) = value.get("id").and_then(Value::as_u64) {
                    self.response(id, value).await?;
                } else if text_field(&value, "method").is_some() {
                    self.event(value, text.len());
                }
                Ok(())
            }
            Message::Close(frame) => Err(ProxyExit {
                reason: ProxyExitReason::UpstreamSocketClosed,
                close_code: frame.map(|frame| u16::from(frame.code)),
            }),
            Message::Ping(_) | Message::Pong(_) => Ok(()),
            _ => Err(ProxyExitReason::UpstreamSocketError.into()),
        }
    }

    async fn response(&mut self, id: u64, value: Object) -> Result<(), ProxyExitReason> {
        let Some(kind) = self.remove_pending(id) else {
            return Ok(());
        };
        let result = decode_reply(value);
        match kind {
            PendingKind::Request {
                peer,
                parent,
                attachment,
                detached,
                ordered,
                reply,
                check,
            } => {
                if result.is_ok()
                    && let Some(peer) = peer
                    && let Some(session) = detached
                    && self
                        .sessions
                        .get(&session)
                        .is_some_and(|owner| owner.peer == peer)
                {
                    self.forget_session(&session);
                }
                if attachment && let Ok(value) = &result {
                    let Some(session) = value
                        .get("sessionId")
                        .and_then(Value::as_str)
                        .filter(|id| !id.is_empty())
                    else {
                        return Err(ProxyExitReason::ControlTransportRetired);
                    };
                    if reply.is_closed() {
                        self.detach_if_live(session, parent.as_deref(), peer)
                            .await?;
                        return Ok(());
                    } else if let Some(peer) = peer {
                        self.record_session(session, peer, parent.clone())?;
                    }
                }
                let result = match check {
                    Some(check) if !reply.is_closed() => check(result),
                    _ => result,
                };
                let barrier = if ordered
                    && !reply.is_closed()
                    && let Some(peer_id) = peer
                    && let Some(peer) = self.peers.get(&peer_id)
                {
                    let (tx, rx) = oneshot::channel();
                    if peer.events.try_send(PeerEvent::Barrier(tx)).is_err() {
                        peer.closed.cancel();
                        None
                    } else {
                        Some(rx)
                    }
                } else {
                    None
                };
                // The receiver can disappear after the is_closed check.
                if let Err(PeerReply {
                    result: Ok(late), ..
                }) = reply.send(PeerReply { result, barrier })
                    && attachment
                    && let Some(session) = late.get("sessionId").and_then(Value::as_str)
                {
                    self.detach_if_live(session, parent.as_deref(), peer)
                        .await?;
                }
            }
            PendingKind::ExpiredAttachment { parent, peer } => {
                if let Ok(value) = result
                    && let Some(session) = value.get("sessionId").and_then(Value::as_str)
                {
                    self.detach_if_live(session, parent.as_deref(), peer)
                        .await?;
                }
            }
            PendingKind::Acquire(id) => return self.acquired(id, result).await,
            PendingKind::Release(id) => {
                if self.peers.contains_key(&id) && result.is_err() {
                    return Err(ProxyExitReason::ControlTransportRetired);
                }
                self.retire_peer(id);
            }
            PendingKind::Detach { peer, session } => {
                if result.is_err() {
                    let still_owned = match peer {
                        None => true,
                        Some(peer_id) => {
                            self.peers
                                .get(&peer_id)
                                .is_some_and(|p| matches!(p.lifetime, Lifetime::Attached(_)))
                                && self.sessions.contains_key(&session)
                        }
                    };
                    if still_owned {
                        return Err(ProxyExitReason::ControlTransportRetired);
                    }
                } else {
                    self.forget_session(&session);
                }
            }
        }
        Ok(())
    }

    async fn acquired(&mut self, id: PeerId, result: Reply) -> Result<(), ProxyExitReason> {
        let root = match result {
            Ok(value) => value
                .get("sessionId")
                .and_then(Value::as_str)
                .filter(|session| !session.is_empty())
                .map(str::to_owned)
                .ok_or(ProxyExitReason::ControlTransportRetired)?,
            Err(error) => {
                if let Some(peer) = self.retire_peer(id)
                    && let Lifetime::Acquiring(ready) = peer.lifetime
                {
                    let _ = ready.send(Err(error));
                }
                return Ok(());
            }
        };
        self.record_session(&root, id, None)?;
        let peer = self
            .peers
            .get_mut(&id)
            .ok_or(ProxyExitReason::ControlTransportRetired)?;
        let lifetime = std::mem::replace(&mut peer.lifetime, Lifetime::Attached(root));
        if let Lifetime::Acquiring(ready) = lifetime
            && ready.send(Ok(id)).is_ok()
            && !peer.closed.is_cancelled()
        {
            return Ok(());
        }
        self.release(id).await
    }

    async fn detach_if_live(
        &mut self,
        session: &str,
        parent: Option<&str>,
        peer: Option<PeerId>,
    ) -> Result<(), ProxyExitReason> {
        if let Some(peer_id) = peer {
            if self.peers.get(&peer_id).is_none_or(|p| {
                p.closed.is_cancelled() || !matches!(p.lifetime, Lifetime::Attached(_))
            }) {
                // A closing or releasing peer detaches its native root, which cascades to children.
                return Ok(());
            }
            self.record_session(session, peer_id, parent.map(str::to_owned))?;
        }
        let id = self.reserve(
            PendingKind::Detach {
                peer,
                session: session.to_owned(),
            },
            Some(self.limits.peer_lifetime_timeout),
        );
        self.send(
            id,
            "Target.detachFromTarget",
            json!({ "sessionId": session }),
            parent,
        )
        .await
    }

    async fn release(&mut self, id: PeerId) -> Result<(), ProxyExitReason> {
        let Some(peer) = self.peers.get_mut(&id) else {
            return Ok(());
        };
        peer.closed.cancel();
        let root = match &peer.lifetime {
            Lifetime::Acquiring(_) => {
                peer.lifetime = Lifetime::Cancelled;
                return Ok(());
            }
            Lifetime::Attached(root) => root.clone(),
            Lifetime::Cancelled | Lifetime::Releasing(_) => return Ok(()),
        };
        peer.lifetime = Lifetime::Releasing(root.clone());
        self.remove_peer_requests(id);
        let request = self.reserve(
            PendingKind::Release(id),
            Some(self.limits.peer_lifetime_timeout),
        );
        self.send(
            request,
            "Target.detachFromTarget",
            json!({ "sessionId": root }),
            None,
        )
        .await
    }

    fn remove_peer_requests(&mut self, peer: PeerId) {
        let requests = self
            .pending
            .iter()
            .filter_map(|(&id, pending)| {
                matches!(
                    pending.kind,
                    PendingKind::Request { peer: Some(owner), .. }
                        | PendingKind::ExpiredAttachment { peer: Some(owner), .. }
                        | PendingKind::Detach { peer: Some(owner), .. } if owner == peer
                )
                .then_some(id)
            })
            .collect::<Vec<_>>();
        for id in requests {
            self.remove_pending(id);
        }
    }

    fn retire_peer(&mut self, id: PeerId) -> Option<Peer> {
        let peer = self.peers.remove(&id)?;
        peer.closed.cancel();
        self.sessions.retain(|_, owner| owner.peer != id);
        self.remove_peer_requests(id);
        let release = self.pending.iter().find_map(|(&request, pending)| {
            matches!(pending.kind, PendingKind::Release(owner) if owner == id).then_some(request)
        });
        if let Some(request) = release {
            self.remove_pending(request);
        }
        Some(peer)
    }

    fn record_session(
        &mut self,
        session: &str,
        peer: PeerId,
        parent: Option<String>,
    ) -> Result<(), ProxyExitReason> {
        if let Some(prior) = self.sessions.get(session) {
            if prior.peer != peer || prior.parent != parent {
                return Err(ProxyExitReason::ControlTransportRetired);
            }
        } else if parent.as_deref() != Some(session) {
            self.sessions
                .insert(session.into(), SessionOwner { peer, parent });
        } else {
            return Err(ProxyExitReason::ControlTransportRetired);
        }
        Ok(())
    }

    fn forget_session(&mut self, session: &str) {
        let mut stack = vec![session.to_owned()];
        while let Some(id) = stack.pop() {
            self.sessions.remove(&id);
            stack.extend(
                self.sessions
                    .iter()
                    .filter(|(_, owner)| owner.parent.as_deref() == Some(&id))
                    .map(|(child, _)| child.clone()),
            );
        }
    }

    fn event(&mut self, mut value: Object, len: usize) {
        let channel = text_field(&value, "sessionId").map(str::to_owned);
        let owner = channel
            .as_ref()
            .and_then(|id| self.sessions.get(id))
            .map(|owner| owner.peer);
        let params = value.get("params");
        let session = params
            .and_then(|p| p.get("sessionId"))
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty());
        let method = text_field(&value, "method");
        if let Some(peer) = owner {
            if method == Some("Target.attachedToTarget")
                && let Some(session) = session
                && self.record_session(session, peer, channel.clone()).is_err()
            {
                self.lifecycle.stop(ProxyExitReason::ControlTransportRetired.into());
                return;
            }
            if method == Some("Target.detachedFromTarget")
                && let Some(session) = session
                && self.sessions.get(session).is_some_and(|owner| owner.peer == peer)
            {
                self.forget_session(session);
            }
            if let Some(peer) = self.peers.get(&peer) {
                if matches!(&peer.lifetime, Lifetime::Attached(root) if channel.as_ref() == Some(root)) {
                    value.remove("sessionId");
                }
                let allowance = u32::try_from(len).ok().and_then(|len| {
                    Arc::clone(&peer.allowance).try_acquire_many_owned(len).ok()
                });
                if allowance.is_none_or(|bytes| {
                    peer.events
                        .try_send(PeerEvent::Message(QueuedEvent {
                            value,
                            _bytes: bytes,
                        }))
                        .is_err()
                }) {
                    peer.closed.cancel();
                }
            }
        } else if method == Some("Target.detachedFromTarget")
            && let Some(session) = session
            && let Some(owner) = self.sessions.get(session)
            && owner.parent.is_none()
            && self.peers.get(&owner.peer).is_some_and(|peer| {
                matches!(&peer.lifetime, Lifetime::Attached(root) | Lifetime::Releasing(root) if root == session)
            })
        {
            self.retire_peer(owner.peer);
        } else {
            let observers = self.observers.lock().unwrap_or_else(std::sync::PoisonError::into_inner).clone();
            for observer in observers {
                observer(&value);
            }
        }
    }
}

fn decode_reply(mut value: Object) -> Reply {
    if let Some(error) = value.remove("error") {
        return Err(serde_json::from_value(error).unwrap_or_else(|_| ProtocolError::unconfirmed()));
    }
    value
        .remove("result")
        .ok_or_else(ProtocolError::unconfirmed)
}
