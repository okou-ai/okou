mod attachment;

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use futures_util::future::BoxFuture;
use futures_util::stream::FuturesUnordered;
use futures_util::{FutureExt, SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc, oneshot};
use tokio_tungstenite::{WebSocketStream, tungstenite::Message};

use self::attachment::AutoAttachment;
use crate::policy::blocked_command;
use crate::proxy::Lifecycle;
use crate::scope::WindowScope;
use crate::wire::{DispatchCheck, PeerConnection, PeerWire, QueuedEvent, UpstreamFrame};
use crate::{Object, PolicyDecision, ProtocolError, ProxyLimits, TargetInfo, text_field};

type Channel = Option<String>;
type RequestKey = (Channel, i64);
type Reply = Result<Value, ProtocolError>;

#[derive(Clone, Debug, PartialEq, Eq)]
struct Session {
    target: Option<String>,
    parent: Channel,
    flatten: bool,
}

struct PendingAttach {
    target: Option<String>,
    flatten: bool,
    automatic: bool,
}

enum OrderedReply {
    Passthrough(oneshot::Sender<Reply>),
    AttachBrowser {
        channel: Channel,
        target: String,
        done: oneshot::Sender<Result<(), ProtocolError>>,
    },
    Adapt {
        method: &'static str,
        key: RequestKey,
        route: ReplyRoute,
        params: Value,
        flatten: bool,
        done: oneshot::Sender<()>,
    },
}

#[derive(Default)]
struct State {
    sessions: HashMap<String, Session>,
    pending: HashMap<RequestKey, Option<PendingAttach>>,
    next_order: u64,
    ordered_replies: HashMap<u64, OrderedReply>,
    queued_events: HashMap<Channel, usize>,
    discovery: HashMap<Channel, Arc<Object>>,
    visible: HashMap<Channel, HashSet<String>>,
    automatic: HashMap<Channel, AutoAttachment>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Command {
    id: i64,
    method: String,
    #[serde(default)]
    session_id: Channel,
    #[serde(default = "empty_params")]
    params: Value,
}

fn empty_params() -> Value {
    json!({})
}

/// Captures the accepted reply encoding even if its session is since retired.
#[derive(Clone)]
struct ReplyRoute {
    flat: Channel,
    legacy: Vec<String>,
}

impl ReplyRoute {
    fn encode(&self, mut value: Object) -> Object {
        for id in &self.legacy {
            value.remove("sessionId");
            let message = Value::Object(value).to_string();
            value = envelope(
                "Target.receivedMessageFromTarget",
                json!({"sessionId": id, "message": message}),
            );
        }
        if let Some(id) = &self.flat {
            value.insert("sessionId".into(), id.clone().into());
        }
        value
    }
}

struct InFlight {
    peer: Arc<Peer>,
    key: RequestKey,
    route: ReplyRoute,
    release_pending: bool,
    _bytes: Option<OwnedSemaphorePermit>,
}

impl Drop for InFlight {
    fn drop(&mut self) {
        if self.release_pending {
            self.peer.lock().pending.remove(&self.key);
        }
    }
}

struct Outbound {
    text: String,
    _bytes: OwnedSemaphorePermit,
}

pub(crate) async fn serve<S>(
    socket: WebSocketStream<S>,
    connection: PeerConnection,
    scope: Arc<WindowScope>,
    lifecycle: &Arc<Lifecycle>,
    limits: ProxyLimits,
    slot: Arc<OwnedSemaphorePermit>,
) where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (outbox, mut outgoing) = mpsc::channel::<Outbound>(limits.max_peer_egress_messages);
    let (target_events, mut adapted) = mpsc::channel(limits.max_peer_egress_messages);
    let (mut sink, mut input) = socket.split();
    let mut connection = connection;
    let peer = Arc::new(Peer {
        wire: connection.peer.clone(),
        scope,
        lifecycle: Arc::clone(lifecycle),
        limits,
        state: Mutex::new(State::default()),
        control: tokio::sync::Mutex::new(()),
        outbox,
        outgoing_bytes: Arc::new(Semaphore::new(limits.max_ws_message_bytes * 2)),
        incoming_bytes: Arc::new(Semaphore::new(limits.max_ws_message_bytes * 2)),
        slot,
    });
    let writer = async {
        while let Some(next) = outgoing.recv().await {
            if sink.send(Message::Text(next.text.into())).await.is_err() {
                return;
            }
        }
    };
    let router = async {
        while let Some(frame) = connection.inbound.recv().await {
            match frame {
                UpstreamFrame::Event(mut message) => {
                    let method = text_field(&message.value, "method").unwrap_or_default();
                    let channel = text_field(&message.value, "sessionId").map(str::to_owned);
                    if !method.starts_with("Target.") {
                        let fast = {
                            let mut state = peer.lock();
                            let fast = !state.queued_events.contains_key(&channel)
                                && channel
                                    .as_deref()
                                    .is_none_or(|id| peer.live_session(&state, id));
                            if !fast {
                                *state.queued_events.entry(channel.clone()).or_default() += 1;
                            }
                            fast
                        };
                        if fast {
                            peer.emit(&channel, std::mem::take(&mut message.value));
                            continue;
                        }
                    }
                    if target_events
                        .try_send(UpstreamFrame::Event(message))
                        .is_err()
                    {
                        return;
                    }
                }
                UpstreamFrame::Reply { tag, result } => {
                    if target_events
                        .try_send(UpstreamFrame::Reply { tag, result })
                        .is_err()
                    {
                        return;
                    }
                }
            }
        }
    };
    let ordered = async {
        while let Some(frame) = adapted.recv().await {
            match frame {
                UpstreamFrame::Event(event) => {
                    let queued = (!text_field(&event.value, "method")
                        .unwrap_or_default()
                        .starts_with("Target."))
                    .then(|| text_field(&event.value, "sessionId").map(str::to_owned));
                    let result = peer.event(event).await;
                    if let Some(channel) = queued {
                        let mut state = peer.lock();
                        if let Some(count) = state.queued_events.get_mut(&channel) {
                            *count -= 1;
                            if *count == 0 {
                                state.queued_events.remove(&channel);
                            }
                        }
                    }
                    if result.is_err() {
                        return;
                    }
                }
                UpstreamFrame::Reply { tag, result } => {
                    peer.ordered_reply(tag, result).await;
                }
            }
        }
    };
    let reader = async {
        let mut commands: FuturesUnordered<BoxFuture<'static, ()>> = FuturesUnordered::new();
        loop {
            tokio::select! {
                biased;
                Some(()) = commands.next(), if !commands.is_empty() => {}
                message = input.next() => match message {
                    Some(Ok(Message::Text(text))) => {
                        let Ok(command) = serde_json::from_str::<Command>(&text) else {
                            return;
                        };
                        let allowance = byte_permit(&peer.incoming_bytes, text.len());
                        if let Some(inflight) = peer.reserve(&command, None, None, allowance) {
                            commands.push(peer.clone().execute(command, inflight, 0).boxed());
                        }
                    }
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                    _ => return,
                }
            }
        }
    };
    let reconcile = async {
        let mut updates = peer.scope.subscribe();
        while updates.changed().await.is_ok() {
            if peer.reconcile().await.is_err() {
                return;
            }
        }
    };
    tokio::select! {
        biased;
        () = peer.wire.closed.cancelled() => {}
        () = writer => {}
        () = router => {}
        () = ordered => {}
        () = reconcile => {}
        () = reader => {}
    }
}

struct Peer {
    wire: PeerWire,
    scope: Arc<WindowScope>,
    lifecycle: Arc<Lifecycle>,
    limits: ProxyLimits,
    state: Mutex<State>,
    control: tokio::sync::Mutex<()>,
    outbox: mpsc::Sender<Outbound>,
    outgoing_bytes: Arc<Semaphore>,
    incoming_bytes: Arc<Semaphore>,
    slot: Arc<OwnedSemaphorePermit>,
}

impl Peer {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn send(&self, value: Object) {
        let text = Value::Object(value).to_string();
        if text.len() > self.limits.max_ws_message_bytes
            || byte_permit(&self.outgoing_bytes, text.len()).is_none_or(|bytes| {
                self.outbox
                    .try_send(Outbound {
                        text,
                        _bytes: bytes,
                    })
                    .is_err()
            })
        {
            self.wire.closed.cancel();
        }
    }

    fn emit(&self, channel: &Channel, message: Object) {
        let state = self.lock();
        if let Some(id) = channel
            && !self.live_session(&state, id)
        {
            return;
        }
        let route = reply_route(&state, channel);
        drop(state);
        self.send(route.encode(message));
    }

    fn live_session(&self, state: &State, id: &str) -> bool {
        let mut current = Some(id);
        while let Some(id) = current {
            let Some(session) = state.sessions.get(id) else {
                return false;
            };
            if session
                .target
                .as_ref()
                .is_some_and(|target| !self.scope.admits(target))
            {
                return false;
            }
            current = session.parent.as_deref();
        }
        true
    }

    async fn session_live(&self, channel: &Channel) -> Result<bool, ProtocolError> {
        let Some(id) = channel.as_deref() else {
            return Ok(true);
        };
        let mut targets = Vec::new();
        {
            let state = self.lock();
            if self.live_session(&state, id) {
                return Ok(true);
            }
            let mut current = Some(id);
            while let Some(id) = current {
                let Some(session) = state.sessions.get(id) else {
                    return Ok(false);
                };
                targets.extend(session.target.iter().cloned());
                current = session.parent.as_deref();
            }
        }
        for target in targets.into_iter().rev() {
            if !self.scope.allows(&target).await? {
                return Ok(false);
            }
        }
        Ok(self.live_session(&self.lock(), id))
    }

    async fn session_available(&self, channel: &Channel) -> Result<(), ProtocolError> {
        if self.session_live(channel).await? {
            Ok(())
        } else {
            Err(ProtocolError::unavailable_session())
        }
    }

    fn reserve(
        self: &Arc<Self>,
        command: &Command,
        inherited: Option<String>,
        route_override: Option<ReplyRoute>,
        bytes: Option<OwnedSemaphorePermit>,
    ) -> Option<InFlight> {
        let channel = command
            .session_id
            .as_ref()
            .filter(|id| !id.is_empty())
            .cloned()
            .or(inherited);
        let key = (channel, command.id);
        let mut state = self.lock();
        let route = route_override.unwrap_or_else(|| reply_route(&state, &key.0));
        if state.pending.contains_key(&key) {
            // There is no unambiguous way to reply to a duplicate unresolved ID.
            self.wire.closed.cancel();
            return None;
        }
        if bytes.is_none() || state.pending.len() >= self.limits.max_inflight_requests_per_peer {
            drop(state);
            self.send(route.encode(response(
                command.id,
                Err(ProtocolError::scoped(
                    "Too many outstanding Browser commands",
                )),
            )));
            return None;
        }
        let params = command.params.as_object();
        let attachment = match command.method.as_str() {
            "Target.attachToTarget" => Some(PendingAttach {
                target: params
                    .and_then(|p| text_field(p, "targetId"))
                    .map(str::to_owned),
                flatten: params
                    .and_then(|p| p.get("flatten"))
                    .and_then(Value::as_bool)
                    == Some(true),
                automatic: false,
            }),
            "Target.setAutoAttach"
                if params
                    .and_then(|p| p.get("autoAttach"))
                    .and_then(Value::as_bool)
                    == Some(true) =>
            {
                Some(PendingAttach {
                    target: None,
                    flatten: params
                        .and_then(|p| p.get("flatten"))
                        .and_then(Value::as_bool)
                        == Some(true),
                    automatic: true,
                })
            }
            _ => None,
        };
        state.pending.insert(key.clone(), attachment);
        Some(InFlight {
            peer: Arc::clone(self),
            key,
            route,
            release_pending: true,
            _bytes: bytes,
        })
    }

    async fn execute(self: Arc<Self>, mut command: Command, mut inflight: InFlight, mut depth: u8) {
        loop {
            if command.params.is_null() {
                command.params = Value::Object(Object::new());
            }
            let result = if !command.params.is_object() {
                Err(invalid_params())
            } else {
                self.authorize(&command, &inflight.key.0).await
            };
            let result = match result {
                Ok(()) if command.method == "Target.sendMessageToTarget" => {
                    let nested = command
                        .params
                        .as_object_mut()
                        .ok_or_else(invalid_params)
                        .and_then(|params| self.nested(params, &inflight.key.0, depth));
                    match nested {
                        Ok((child, nested, route)) => {
                            self.send(
                                inflight
                                    .route
                                    .encode(response(inflight.key.1, Ok(json!({})))),
                            );
                            let allowance = inflight._bytes.take();
                            drop(inflight);
                            // The outer request releases its ID before the inner
                            // command reserves one. Keep the original byte budget.
                            let Some(inner) =
                                self.reserve(&nested, Some(child), Some(route), allowance)
                            else {
                                return;
                            };
                            command = nested;
                            inflight = inner;
                            depth += 1;
                            continue;
                        }
                        Err(error) => Some(Err(error)),
                    }
                }
                Ok(()) => self.dispatch(command, &mut inflight).await,
                Err(error) => Some(Err(error)),
            };
            if let Some(result) = result {
                if inflight.release_pending {
                    self.lock().pending.remove(&inflight.key);
                    inflight.release_pending = false;
                }
                self.send(inflight.route.encode(response(inflight.key.1, result)));
            }
            return;
        }
    }

    async fn authorize(&self, command: &Command, channel: &Channel) -> Result<(), ProtocolError> {
        self.session_available(channel).await?;
        let params = command.params.as_object();
        let empty = Object::new();
        let params = params.unwrap_or(&empty);
        let method = command.method.as_str();
        if let Some(error) = blocked_command(method, params) {
            return Err(error);
        }
        let target = if target_addressed(method)
            && let Some(id) = text_field(params, "targetId")
        {
            if !self.scope.allows(id).await? {
                return Err(ProtocolError::unavailable_target());
            }
            self.scope.target(id)
        } else {
            self.channel_target(channel)
                .and_then(|id| self.scope.target(&id))
        };
        if matches!(
            method,
            "Target.detachFromTarget" | "Target.sendMessageToTarget"
        ) && let Some(id) = text_field(params, "sessionId")
        {
            self.session_available(&Some(id.into())).await?;
            if self
                .lock()
                .sessions
                .get(id)
                .is_none_or(|session| &session.parent != channel)
            {
                return Err(ProtocolError::unavailable_session());
            }
        }
        if let PolicyDecision::Deny { message } =
            self.scope
                .policy
                .allow_command(method, params, target.as_ref())
        {
            return Err(ProtocolError::scoped(message));
        }
        // Target authorization may have waited for native inventory. Recheck
        // the current session before selecting any dispatch path.
        if channel
            .as_ref()
            .is_some_and(|id| !self.live_session(&self.lock(), id))
        {
            return Err(ProtocolError::unavailable_session());
        }
        Ok(())
    }

    fn nested(
        &self,
        params: &mut Object,
        channel: &Channel,
        depth: u8,
    ) -> Result<(String, Command, ReplyRoute), ProtocolError> {
        let raw = params.remove("message").ok_or_else(invalid_nested)?;
        let raw = raw.as_str().ok_or_else(invalid_nested)?;
        if depth >= 16 {
            return Err(invalid_nested());
        }
        let state = self.lock();
        let child = if let Some(id) = text_field(params, "sessionId") {
            id.to_owned()
        } else if let Some(target) = text_field(params, "targetId") {
            let mut candidates = state.sessions.iter().filter(|(_, session)| {
                session.target.as_deref() == Some(target) && &session.parent == channel
            });
            candidates
                .next()
                .filter(|_| candidates.next().is_none())
                .map(|(id, _)| id.clone())
                .ok_or_else(ProtocolError::unavailable_session)?
        } else {
            return Err(ProtocolError::unavailable_session());
        };
        if !self.live_session(&state, &child)
            || state
                .sessions
                .get(&child)
                .is_none_or(|session| &session.parent != channel)
        {
            return Err(ProtocolError::unavailable_session());
        }
        let route = reply_route(&state, &Some(child.clone()));
        drop(state);
        let mut command: Command = serde_json::from_str(raw).map_err(|_| invalid_nested())?;
        // A legacy envelope is addressed to the child session selected by its
        // outer command. A non-empty inner ID cannot redirect that command.
        if command
            .session_id
            .as_deref()
            .is_some_and(|id| !id.is_empty() && id != child)
        {
            return Err(ProtocolError::unavailable_session());
        }
        command.session_id = None;
        Ok((child, command, route))
    }

    fn channel_target(&self, channel: &Channel) -> Option<String> {
        channel.as_ref().and_then(|id| {
            self.lock()
                .sessions
                .get(id)
                .and_then(|session| session.target.clone())
        })
    }

    async fn dispatch(
        self: &Arc<Self>,
        command: Command,
        inflight: &mut InFlight,
    ) -> Option<Reply> {
        let method = command.method.as_str();
        let channel = inflight.key.0.clone();
        let mut value = command.params;
        let Some(params) = value.as_object_mut() else {
            return Some(Err(invalid_params()));
        };
        match method {
            "Target.closeTarget" | "Page.close" => {
                let target = if method == "Page.close" {
                    self.channel_target(&channel)
                } else {
                    text_field(params, "targetId").map(str::to_owned)
                };
                if let Some(info) = target.as_deref().and_then(|id| self.scope.target(id)) {
                    if info.target_type() == "browser" {
                        return Some(Err(ProtocolError::scoped(
                            "This chat's Browser window must remain open; close individual tabs instead",
                        )));
                    }
                    if info.target_type() == "page"
                        || (info.target_type() == "tab" && method == "Target.closeTarget")
                    {
                        let peer = Arc::clone(self);
                        let scope = Arc::clone(&self.scope);
                        let wire = self.wire.clone();
                        let session = channel;
                        let target_id = info.target_id().to_owned();
                        let method = command.method;
                        return Some(
                            self.mutation(inflight._bytes.take(), async move {
                                scope
                                    .close_target(&target_id, |ownership, dispatched, retry| {
                                        let check_peer = Arc::clone(&peer);
                                        let check_session = session.clone();
                                        let check_target = target_id.clone();
                                        let check: DispatchCheck = Box::new(move || {
                                            if check_peer.scope.ownership() != ownership {
                                                retry.store(true, Ordering::Release);
                                                return Err(ProtocolError::unavailable_target());
                                            }
                                            let state = check_peer.lock();
                                            if check_session.as_deref().is_some_and(|id| {
                                                !check_peer.live_session(&state, id)
                                            }) {
                                                return Err(ProtocolError::unavailable_session());
                                            }
                                            if !check_peer.scope.admits(&check_target) {
                                                return Err(ProtocolError::unavailable_target());
                                            }
                                            dispatched.store(true, Ordering::Release);
                                            Ok(())
                                        });
                                        let wire = wire.clone();
                                        let method = method.clone();
                                        let value = value.clone();
                                        let session = session.clone();
                                        async move {
                                            wire.request(
                                                &method,
                                                value,
                                                session.as_deref(),
                                                true,
                                                Some(check),
                                            )
                                            .await
                                        }
                                    })
                                    .await
                            })
                            .await,
                        );
                    }
                }
            }
            "Target.createTarget" => {
                let scope = Arc::clone(&self.scope);
                let params = std::mem::take(params);
                let result = self
                    .mutation(
                        inflight._bytes.take(),
                        async move { scope.create(params).await },
                    )
                    .await;
                return Some(self.settle_reply(method, &channel, result).await);
            }
            "Browser.getWindowBounds" | "Browser.setContentsSize" => {
                params.insert("windowId".into(), self.scope.window_id.into());
            }
            "Browser.getWindowForTarget" if !params.contains_key("targetId") => {
                let target = match self.channel_target(&channel) {
                    Some(id) => id,
                    None => match self.scope.first_page().await {
                        Ok(info) => info.target_id().to_owned(),
                        Err(error) => return Some(Err(error)),
                    },
                };
                params.insert("targetId".into(), target.into());
            }
            "Target.setAutoAttach" | "Target.autoAttachRelated"
                if self.channel_target(&channel).is_none() && attachment::valid(method, params) =>
            {
                let result = self
                    .configure_attachment(&channel, method, std::mem::take(params))
                    .await;
                return Some(self.settle_reply(method, &channel, result).await);
            }
            _ => {}
        }

        let flatten = if matches!(method, "Target.attachToTarget" | "Target.setAutoAttach") {
            let requested = params.get("flatten");
            if requested.is_none() || requested.and_then(Value::as_bool) == Some(false) {
                params.insert("flatten".into(), true.into());
                false
            } else {
                requested.and_then(Value::as_bool) == Some(true)
            }
        } else {
            true
        };
        let adapt = adapted_method(method).map(|adapted| {
            let params = match adapted {
                "Target.setDiscoverTargets" | "Target.setAutoAttach" => {
                    Value::Object(params.clone())
                }
                "Target.attachToTarget" => json!({ "targetId": text_field(params, "targetId") }),
                "Target.detachFromTarget" => {
                    json!({ "sessionId": text_field(params, "sessionId") })
                }
                _ => Value::Null,
            };
            (adapted, params, flatten)
        });
        self.forward(method, value, inflight, adapt).await
    }

    async fn forward(
        self: &Arc<Self>,
        method: &str,
        params: Value,
        inflight: &mut InFlight,
        adapt: Option<(&'static str, Value, bool)>,
    ) -> Option<Reply> {
        let channel = &inflight.key.0;
        let target = if target_addressed(method) {
            params
                .get("targetId")
                .and_then(Value::as_str)
                .map(str::to_owned)
        } else {
            None
        };
        let child = if method == "Target.detachFromTarget" {
            params
                .get("sessionId")
                .and_then(Value::as_str)
                .map(str::to_owned)
        } else {
            None
        };
        for attempt in 0..5u8 {
            let ownership = self.scope.ownership();
            let recheck = Arc::new(AtomicBool::new(false));
            let dispatch: Option<DispatchCheck> =
                if channel.is_some() || target.is_some() || child.is_some() {
                    let peer = Arc::clone(self);
                    let channel = channel.clone();
                    let target = target.clone();
                    let child = child.clone();
                    let recheck = Arc::clone(&recheck);
                    Some(Box::new(move || {
                        // The wire may already have observed a native move or policy
                        // revocation since this command joined the upstream queue.
                        let state = peer.lock();
                        if channel
                            .iter()
                            .chain(&child)
                            .any(|id| !peer.live_session(&state, id))
                        {
                            if peer.scope.ownership() != ownership {
                                recheck.store(true, Ordering::Release);
                            }
                            return Err(ProtocolError::unavailable_session());
                        }
                        if target.as_ref().is_some_and(|id| !peer.scope.admits(id)) {
                            if peer.scope.ownership() != ownership {
                                recheck.store(true, Ordering::Release);
                            }
                            return Err(ProtocolError::unavailable_target());
                        }
                        Ok(())
                    }))
                } else {
                    None
                };
            if let Some((adapted, adapt_params, flatten)) = adapt.as_ref() {
                let (done, rx) = oneshot::channel();
                let tag = self.register_ordered(OrderedReply::Adapt {
                    method: adapted,
                    key: inflight.key.clone(),
                    route: inflight.route.clone(),
                    params: adapt_params.clone(),
                    flatten: *flatten,
                    done,
                });
                match self
                    .wire
                    .send_ordered(
                        tag,
                        method,
                        params.clone(),
                        channel.as_deref(),
                        false,
                        dispatch,
                    )
                    .await
                {
                    Ok(()) => {
                        inflight.release_pending = false;
                        tokio::select! {
                            biased;
                            () = self.wire.closed.cancelled() => {}
                            _ = rx => {}
                        }
                        return None;
                    }
                    Err(error) => {
                        self.lock().ordered_replies.remove(&tag);
                        if !recheck.load(Ordering::Acquire) || attempt >= 4 {
                            return Some(Err(error));
                        }
                    }
                }
            } else {
                let result = self
                    .wire
                    .request(method, params.clone(), channel.as_deref(), false, dispatch)
                    .await;
                if result.is_ok() || !recheck.load(Ordering::Acquire) || attempt >= 4 {
                    return Some(self.settle_reply(method, channel, result).await);
                }
            }
            if let Err(error) = self.session_available(channel).await {
                return Some(Err(error));
            }
            if let Some(child_id) = child.as_ref()
                && let Err(error) = self.session_available(&Some(child_id.clone())).await
            {
                return Some(Err(error));
            }
            if let Some(target_id) = target.as_ref() {
                match self.scope.allows(target_id).await {
                    Ok(true) => {}
                    Ok(false) => return Some(Err(ProtocolError::unavailable_target())),
                    Err(error) => return Some(Err(error)),
                }
            }
        }
        Some(Err(ProtocolError::unconfirmed()))
    }

    fn register_ordered(&self, pending: OrderedReply) -> u64 {
        let mut state = self.lock();
        state.next_order += 1;
        let tag = state.next_order;
        state.ordered_replies.insert(tag, pending);
        tag
    }

    async fn ordered_reply(&self, tag: u64, result: Reply) {
        let Some(pending) = self.lock().ordered_replies.remove(&tag) else {
            return;
        };
        match pending {
            OrderedReply::Passthrough(done) => {
                let _ = done.send(result);
            }
            OrderedReply::AttachBrowser {
                channel,
                target,
                done,
            } => {
                let outcome = self.complete_browser_attachment(&channel, &target, result);
                let _ = done.send(outcome);
            }
            OrderedReply::Adapt {
                method,
                key,
                route,
                params,
                flatten,
                done,
            } => {
                let settled = match result {
                    Ok(value) => {
                        self.adapt_reply(method, &key.0, params, flatten, value)
                            .await
                    }
                    Err(error) => Err(error),
                };
                self.lock().pending.remove(&key);
                self.send(route.encode(response(key.1, settled)));
                let _ = done.send(());
            }
        }
    }

    /// Finish already-dispatched window mutations even if their client goes
    /// away while another client still owns this proxy.
    async fn mutation(
        &self,
        bytes: Option<OwnedSemaphorePermit>,
        operation: impl Future<Output = Reply> + Send + 'static,
    ) -> Reply {
        let (reply, complete) = oneshot::channel();
        let slot = Arc::clone(&self.slot);
        self.lifecycle.spawn(async move {
            // Disconnected peers still occupy their allocation while their
            // retained mutations own buffers or native resources.
            let _retention = (slot, bytes);
            let _ = reply.send(operation.await);
        });
        complete.await.map_err(|_| ProtocolError::unconfirmed())?
    }

    async fn settle_reply(&self, method: &str, channel: &Channel, result: Reply) -> Reply {
        let result = result?;
        if !matches!(method, "Page.close" | "Target.closeTarget")
            && self.session_available(channel).await.is_err()
        {
            return Err(ProtocolError::unconfirmed());
        }
        Ok(result)
    }

    async fn adapt_reply(
        &self,
        method: &str,
        channel: &Channel,
        params: Value,
        flatten: bool,
        mut result: Value,
    ) -> Reply {
        match method {
            "Target.getTargets" => {
                if self.session_available(channel).await.is_err() {
                    return Err(ProtocolError::unconfirmed());
                }
                if let Some(Value::Array(targets)) = result.get_mut("targetInfos") {
                    let mut allowed = Vec::new();
                    for info in std::mem::take(targets)
                        .into_iter()
                        .filter_map(TargetInfo::parse)
                    {
                        let id = info.target_id().to_owned();
                        if self.scope.contains(info).await?
                            && let Some(info) = self.scope.public_target(&id)
                        {
                            allowed.push(info.into_value());
                        }
                    }
                    *targets = allowed;
                }
                self.settle_reply(method, channel, Ok(result)).await
            }
            "Target.getTargetInfo" => {
                if self.session_available(channel).await.is_err() {
                    return Err(ProtocolError::unconfirmed());
                }
                if let Some(info) = result
                    .get("targetInfo")
                    .cloned()
                    .and_then(TargetInfo::parse)
                {
                    let id = info.target_id().to_owned();
                    if !self.scope.contains(info).await? {
                        return Err(ProtocolError::unavailable_target());
                    }
                    let Some(info) = self.scope.public_target(&id) else {
                        return Err(ProtocolError::unavailable_target());
                    };
                    if let Some(value) = result.get_mut("targetInfo") {
                        *value = info.into_value();
                    }
                }
                self.settle_reply(method, channel, Ok(result)).await
            }
            "Target.detachFromTarget" => {
                if let Some(session) = params
                    .get("sessionId")
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty())
                {
                    self.forget(session);
                }
                self.settle_reply(method, channel, Ok(result)).await
            }
            "Target.attachToTarget" | "Target.attachToBrowserTarget" => {
                let session = result
                    .get("sessionId")
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty())
                    .ok_or_else(ProtocolError::unconfirmed)?;
                let target = params.get("targetId").and_then(Value::as_str);
                if method == "Target.attachToTarget" && !self.lock().sessions.contains_key(session)
                {
                    // Target.attachedToTarget ran strictly earlier in this ordered
                    // stream and already rejected or retired this native session.
                    if channel
                        .as_ref()
                        .is_some_and(|id| !self.lock().sessions.contains_key(id))
                    {
                        return Err(ProtocolError::unconfirmed());
                    }
                    return Err(ProtocolError::unavailable_target());
                }
                let mut channel_retired = self.session_available(channel).await.is_err();
                let target_denied = if channel_retired {
                    false
                } else if let Some(target) = target {
                    !self.scope.allows(target).await?
                } else {
                    false
                };
                if !channel_retired && !target_denied {
                    channel_retired = self.session_available(channel).await.is_err();
                }
                if channel_retired || target_denied {
                    let channel_native = channel
                        .as_ref()
                        .is_none_or(|id| self.lock().sessions.contains_key(id));
                    let detached = if channel_native {
                        Some(
                            self.wire
                                .request_if_session_live(
                                    "Target.detachFromTarget",
                                    json!({"sessionId": session}),
                                    channel.as_deref(),
                                    session,
                                )
                                .await,
                        )
                    } else {
                        None
                    };
                    let forgotten = self.forget(session);
                    if channel_retired {
                        if let Some(Err(_)) = detached
                            && channel
                                .as_ref()
                                .is_none_or(|id| self.lock().sessions.contains_key(id))
                        {
                            self.wire.closed.cancel();
                        }
                        return Err(ProtocolError::unconfirmed());
                    }
                    if forgotten {
                        if let Some(Err(error)) = detached {
                            self.wire.closed.cancel();
                            return Err(error);
                        }
                        let mut detached_params =
                            Object::from_iter([("sessionId".into(), session.into())]);
                        if let Some(target) = target {
                            detached_params.insert("targetId".into(), target.into());
                        }
                        self.emit(
                            channel,
                            envelope("Target.detachedFromTarget", Value::Object(detached_params)),
                        );
                    }
                    return Err(ProtocolError::unavailable_target());
                }
                self.remember(session, target, channel, flatten, true)?;
                Ok(result)
            }
            "Target.setDiscoverTargets" => {
                let result = self.settle_reply(method, channel, Ok(result)).await?;
                let mut state = self.lock();
                if params.get("discover").and_then(Value::as_bool) == Some(true) {
                    let params = params.as_object().cloned().unwrap_or_default();
                    state.discovery.insert(channel.clone(), Arc::new(params));
                } else {
                    state.discovery.remove(channel);
                    state.visible.remove(channel);
                }
                drop(state);
                self.scope.updated();
                Ok(result)
            }
            "Target.setAutoAttach" => {
                let result = self.settle_reply(method, channel, Ok(result)).await?;
                let mut state = self.lock();
                if params.get("autoAttach").and_then(Value::as_bool) == Some(true) {
                    state.automatic.insert(
                        channel.clone(),
                        AutoAttachment::automatic(
                            params.as_object().cloned().unwrap_or_default(),
                            flatten,
                        ),
                    );
                } else {
                    state.automatic.remove(channel);
                }
                Ok(result)
            }
            _ => self.settle_reply(method, channel, Ok(result)).await,
        }
    }

    fn remember(
        &self,
        id: &str,
        target: Option<&str>,
        parent: &Channel,
        flatten: bool,
        receipt: bool,
    ) -> Result<(), ProtocolError> {
        let mut state = self.lock();
        if Some(id) == parent.as_deref()
            || parent
                .as_ref()
                .is_some_and(|parent| !state.sessions.contains_key(parent))
        {
            return Err(ProtocolError::unavailable_session());
        }
        let target = target.filter(|id| {
            self.scope
                .target(id)
                .is_none_or(|info| info.target_type() != "browser")
        });
        let session = Session {
            target: target.map(str::to_owned),
            parent: parent.clone(),
            flatten,
        };
        if let Some(prior) = state.sessions.get_mut(id) {
            if prior.target != session.target || prior.parent != session.parent {
                return Err(ProtocolError::unconfirmed());
            }
            // A notification can arrive before either of two explicit attaches
            // to the same target. The matching native receipt owns its encoding.
            if receipt {
                prior.flatten = flatten;
            }
        } else {
            state.sessions.insert(id.to_owned(), session);
        }
        Ok(())
    }

    fn forget(&self, id: &str) -> bool {
        let mut state = self.lock();
        if !state.sessions.contains_key(id) {
            return false;
        }
        let mut work = vec![id.to_owned()];
        while let Some(id) = work.pop() {
            state.sessions.remove(&id);
            state.automatic.remove(&Some(id.clone()));
            state.discovery.remove(&Some(id.clone()));
            state.visible.remove(&Some(id.clone()));
            for auto in state.automatic.values_mut() {
                auto.forget(&id);
            }
            work.extend(
                state
                    .sessions
                    .iter()
                    .filter(|(_, session)| session.parent.as_deref() == Some(&id))
                    .map(|(child, _)| child.clone()),
            );
        }
        true
    }

    async fn inject(&self, method: &str, params: Value, channel: &Channel) -> Reply {
        self.wire
            .request(method, params, channel.as_deref(), true, None)
            .await
    }

    async fn inject_ordered(&self, method: &str, params: Value, channel: &Channel) -> Reply {
        let (done, rx) = oneshot::channel();
        let tag = self.register_ordered(OrderedReply::Passthrough(done));
        if let Err(error) = self
            .wire
            .send_ordered(tag, method, params, channel.as_deref(), true, None)
            .await
        {
            self.lock().ordered_replies.remove(&tag);
            return Err(error);
        }
        tokio::select! {
            biased;
            () = self.wire.closed.cancelled() => Err(ProtocolError::unavailable_session()),
            reply = rx => reply.unwrap_or_else(|_| Err(ProtocolError::unconfirmed())),
        }
    }

    async fn event(&self, event: QueuedEvent) -> Result<(), ProtocolError> {
        let mut event = event.value;
        let channel = text_field(&event, "sessionId").map(str::to_owned);
        let params = event
            .get("params")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();
        match text_field(&event, "method") {
            Some("Target.targetCreated" | "Target.targetInfoChanged") => {
                if !self.session_live(&channel).await? {
                    return Ok(());
                }
                let Some(info) = params
                    .get("targetInfo")
                    .cloned()
                    .and_then(TargetInfo::parse)
                else {
                    return Ok(());
                };
                if !self.scope.contains(info.clone()).await? {
                    return Ok(());
                }
                let Some(info) = self.scope.public_target(info.target_id()) else {
                    return Ok(());
                };
                let created = text_field(&event, "method") == Some("Target.targetCreated");
                let Some(discover) = self.lock().discovery.get(&channel).cloned() else {
                    // Early native notifications are replayed from the current
                    // inventory once the discovery acknowledgement arrives.
                    return Ok(());
                };
                if !attachment::matches_type(info.target_type(), &discover)
                    || !self.mark_visible(&channel, &discover, info.target_id(), created)
                {
                    return Ok(());
                }
                replace_target_info(&mut event, info);
            }
            Some("Target.targetDestroyed") => {
                if !self.session_live(&channel).await? {
                    return Ok(());
                }
                if !text_field(&params, "targetId").is_some_and(|id| {
                    self.lock()
                        .visible
                        .get_mut(&channel)
                        .is_some_and(|visible| visible.remove(id))
                }) {
                    return Ok(());
                }
            }
            Some("Target.attachedToTarget") => {
                let Some(info) = params
                    .get("targetInfo")
                    .cloned()
                    .and_then(TargetInfo::parse)
                else {
                    return Err(ProtocolError::unconfirmed());
                };
                let Some(session) = text_field(&params, "sessionId").filter(|id| !id.is_empty())
                else {
                    return Err(ProtocolError::unconfirmed());
                };
                let channel_ok = self.session_live(&channel).await?;
                let (parents, flatten) = if channel_ok {
                    self.resolve_attachment_provenance(&channel, &info, session)
                        .await?
                } else {
                    (Vec::new(), true)
                };
                if !parents.is_empty() {
                    self.scope.inherit(&info, parents);
                }
                let current = if channel_ok && self.scope.contains(info.clone()).await? {
                    self.scope.public_target(info.target_id())
                } else {
                    None
                };
                let Some(current) = current else {
                    if params.get("waitingForDebugger").and_then(Value::as_bool) == Some(true) {
                        let resumed = self
                            .wire
                            .request_if_session_live(
                                "Runtime.runIfWaitingForDebugger",
                                json!({}),
                                Some(session),
                                session,
                            )
                            .await;
                        if channel_ok {
                            resumed?;
                        }
                    }
                    let detached = self
                        .wire
                        .request_if_session_live(
                            "Target.detachFromTarget",
                            json!({"sessionId": session}),
                            channel.as_deref(),
                            session,
                        )
                        .await;
                    if channel_ok {
                        detached?;
                    }
                    return Ok(());
                };
                self.remember(session, Some(info.target_id()), &channel, flatten, false)?;
                replace_target_info(&mut event, current);
            }
            Some("Target.detachedFromTarget") => {
                if !text_field(&params, "sessionId").is_some_and(|id| self.forget(id)) {
                    return Ok(());
                }
                let _ = self.session_live(&channel).await?;
            }
            // The provider receives only flat attachments. Legacy envelopes
            // originate exclusively from the peer's checked session registry.
            Some("Target.receivedMessageFromTarget") => return Ok(()),
            _ => {
                if !self.session_live(&channel).await? {
                    return Ok(());
                }
            }
        }
        self.emit(&channel, event);
        Ok(())
    }

    async fn resolve_attachment_provenance(
        &self,
        channel: &Channel,
        info: &TargetInfo,
        id: &str,
    ) -> Result<(Vec<String>, bool), ProtocolError> {
        let (flatten, channel_target, auto_roots) = {
            let state = self.lock();
            let auto = state.automatic.get(channel);
            let flatten = state
                .sessions
                .get(id)
                .map(|session| session.flatten)
                .or_else(|| {
                    let mut requests = state.pending.iter().filter_map(|(key, request)| {
                        request
                            .as_ref()
                            .filter(|attach| {
                                &key.0 == channel
                                    && attach.target.as_deref() == Some(info.target_id())
                            })
                            .map(|attach| attach.flatten)
                    });
                    let first = requests.next()?;
                    requests.all(|mode| mode == first).then_some(first)
                })
                .or_else(|| {
                    state.pending.iter().find_map(|(key, request)| {
                        request
                            .as_ref()
                            .filter(|attach| &key.0 == channel && attach.automatic)
                            .map(|attach| attach.flatten)
                    })
                })
                .or_else(|| auto.map(|auto| auto.flatten))
                .unwrap_or(true);
            let channel_target = channel
                .as_ref()
                .and_then(|id| state.sessions.get(id))
                .and_then(|session| session.target.clone());
            let auto_roots: Vec<String> = auto
                .map(|auto| auto.roots.keys().cloned().collect())
                .unwrap_or_default();
            (flatten, channel_target, auto_roots)
        };
        let mut parents = Vec::new();
        if let Some(parent_id) = info.parent_id()
            && self.scope.allows(parent_id).await?
        {
            parents.push(parent_id.into());
        } else if let Some(target_id) = channel_target {
            parents.push(target_id);
        } else if !auto_roots.is_empty() {
            let mut all_allowed = true;
            for root in &auto_roots {
                if !self.scope.allows(root).await? {
                    all_allowed = false;
                    break;
                }
            }
            if all_allowed {
                parents = auto_roots;
            }
        }
        Ok((parents, flatten))
    }

    fn mark_visible(
        &self,
        channel: &Channel,
        subscription: &Arc<Object>,
        id: &str,
        created: bool,
    ) -> bool {
        let mut state = self.lock();
        if state
            .discovery
            .get(channel)
            .is_none_or(|current| !Arc::ptr_eq(current, subscription))
        {
            return false;
        }
        let new = state
            .visible
            .entry(channel.clone())
            .or_default()
            .insert(id.into());
        new || !created
    }

    async fn reconcile(&self) -> Result<(), ProtocolError> {
        let subscriptions = self.lock().discovery.clone();
        for (channel, subscription) in subscriptions {
            if !self.session_live(&channel).await? {
                continue;
            }
            let visible = self
                .lock()
                .visible
                .get(&channel)
                .cloned()
                .unwrap_or_default();
            for id in visible {
                if !self.scope.allows(&id).await? {
                    let removed = {
                        let mut state = self.lock();
                        state
                            .discovery
                            .get(&channel)
                            .is_some_and(|now| Arc::ptr_eq(now, &subscription))
                            && state
                                .visible
                                .get_mut(&channel)
                                .is_some_and(|visible| visible.remove(&id))
                    };
                    if removed {
                        self.emit(
                            &channel,
                            envelope("Target.targetDestroyed", json!({"targetId": id})),
                        );
                    }
                }
            }
            for info in self.scope.targets() {
                if attachment::matches_type(info.target_type(), &subscription)
                    && self.scope.allows(info.target_id()).await?
                    && let Some(info) = self.scope.public_target(info.target_id())
                    && self.mark_visible(&channel, &subscription, info.target_id(), true)
                {
                    self.emit(
                        &channel,
                        envelope(
                            "Target.targetCreated",
                            json!({
                                "targetInfo": info.into_value()
                            }),
                        ),
                    );
                }
            }
        }
        self.retire_sessions().await?;
        self.reconcile_attachment().await
    }

    async fn retire_sessions(&self) -> Result<(), ProtocolError> {
        let sessions = self.lock().sessions.clone();
        for (id, session) in sessions {
            let Some(target) = session.target.as_ref() else {
                continue;
            };
            if !self.session_live(&session.parent).await? {
                continue;
            }
            if self.scope.target(target).is_some()
                && !self.scope.allows(target).await?
                && self.scope.target(target).is_some()
                && self.lock().sessions.get(&id) == Some(&session)
            {
                let detached = self
                    .inject_ordered(
                        "Target.detachFromTarget",
                        json!({"sessionId": id}),
                        &session.parent,
                    )
                    .await;
                if self.scope.target(target).is_some()
                    && self.lock().sessions.get(&id) == Some(&session)
                {
                    detached?;
                    if self.forget(&id) {
                        self.emit(
                            &session.parent,
                            envelope(
                                "Target.detachedFromTarget",
                                json!({"sessionId": id, "targetId": target}),
                            ),
                        );
                    }
                }
            }
        }
        Ok(())
    }
}

fn reply_route(state: &State, channel: &Channel) -> ReplyRoute {
    let mut current = channel.as_ref();
    let mut legacy = Vec::new();
    while let Some(id) = current {
        let Some(session) = state.sessions.get(id).filter(|session| !session.flatten) else {
            break;
        };
        legacy.push(id.clone());
        current = session.parent.as_ref();
    }
    ReplyRoute {
        flat: current.cloned(),
        legacy,
    }
}

fn response(id: i64, reply: Reply) -> Object {
    let (key, value) = match reply {
        Ok(value) => ("result", value),
        Err(error) => ("error", json!(error)),
    };
    Object::from_iter([("id".into(), id.into()), (key.into(), value)])
}

fn envelope(method: &str, params: Value) -> Object {
    Object::from_iter([("method".into(), method.into()), ("params".into(), params)])
}

fn replace_target_info(event: &mut Object, info: TargetInfo) {
    if let Some(params) = event.get_mut("params").and_then(Value::as_object_mut) {
        params.insert("targetInfo".into(), info.into_value());
    }
}

fn adapted_method(method: &str) -> Option<&'static str> {
    match method {
        "Target.getTargets" => Some("Target.getTargets"),
        "Target.getTargetInfo" => Some("Target.getTargetInfo"),
        "Target.attachToTarget" => Some("Target.attachToTarget"),
        "Target.attachToBrowserTarget" => Some("Target.attachToBrowserTarget"),
        "Target.setDiscoverTargets" => Some("Target.setDiscoverTargets"),
        "Target.setAutoAttach" => Some("Target.setAutoAttach"),
        "Target.detachFromTarget" => Some("Target.detachFromTarget"),
        _ => None,
    }
}

fn target_addressed(method: &str) -> bool {
    matches!(
        method,
        "Target.attachToTarget"
            | "Target.detachFromTarget"
            | "Target.sendMessageToTarget"
            | "Target.activateTarget"
            | "Target.closeTarget"
            | "Target.getTargetInfo"
            | "Target.autoAttachRelated"
            | "Browser.getWindowForTarget"
    )
}

fn invalid_params() -> ProtocolError {
    ProtocolError {
        code: -32602,
        message: "Invalid parameters".into(),
        data: None,
    }
}

fn invalid_nested() -> ProtocolError {
    ProtocolError {
        code: -32602,
        message: "Invalid nested protocol command".into(),
        data: None,
    }
}

fn byte_permit(allowance: &Arc<Semaphore>, bytes: usize) -> Option<OwnedSemaphorePermit> {
    Arc::clone(allowance)
        .try_acquire_many_owned(u32::try_from(bytes).ok()?)
        .ok()
}
