use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::Notify;

use crate::proxy::Lifecycle;
use crate::wire::ControlWire;
use crate::{Object, ProtocolError, ProxyExitReason, ProxyStartupError, TargetInfo, text_field};

const EVENT_BINDING: &str = "__okouBrowserEvent";
const READINESS_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_BOOTSTRAP_EVENTS: usize = 256;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct NativeTab {
    pub(crate) id: i64,
    pub(crate) window_id: i64,
    pub(crate) url: Option<String>,
    pub(crate) pending_url: Option<String>,
}

#[derive(Deserialize)]
pub(crate) struct NativeWindow {
    pub(crate) id: i64,
    #[serde(default)]
    pub(crate) tabs: Vec<NativeTab>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct NativeEvent {
    epoch: String,
    sequence: u64,
    pub(crate) kind: String,
    pub(crate) window_id: Option<i64>,
    pub(crate) old_window_id: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Observation {
    ok: bool,
    epoch: String,
    started_sequence: u64,
    sequence: u64,
}

struct Readiness {
    target: String,
    session: Option<String>,
    lost: bool,
}

#[derive(Default)]
struct State {
    browser: Option<String>,
    observer: Option<Readiness>,
    worker: Option<String>,
    worker_target: Option<String>,
    sequence: Option<(String, u64)>,
    bootstrap: Vec<NativeEvent>,
}

type NativeObserver = Arc<dyn Fn(&NativeEvent) + Send + Sync>;

pub(crate) struct ExtensionClient {
    wire: ControlWire,
    lifecycle: Arc<Lifecycle>,
    runtime_id: String,
    state: Mutex<State>,
    changed: Notify,
    notify: NativeObserver,
}

impl ExtensionClient {
    pub(crate) async fn connect(
        wire: ControlWire,
        lifecycle: Arc<Lifecycle>,
        runtime_id: String,
        notify: NativeObserver,
    ) -> Result<Arc<Self>, ProxyStartupError> {
        let client = Arc::new(Self {
            wire,
            lifecycle,
            runtime_id,
            state: Mutex::new(State::default()),
            changed: Notify::new(),
            notify,
        });
        let observer = Arc::downgrade(&client);
        client.wire.observe(Arc::new(move |event| {
            if let Some(client) = observer.upgrade() {
                client.event(event);
            }
        }));
        if client.initialize().await.is_err() {
            // Close the native root during failed startup. The outer lifecycle
            // also retires the transport, including any late/cancelled attachment.
            client.cleanup().await;
            return Err(ProxyStartupError::ExtensionUnavailable);
        }
        Ok(client)
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    async fn initialize(self: &Arc<Self>) -> Result<(), ProtocolError> {
        let browser = self.attach(Attach::Browser, None, None).await?;
        self.wire
            .request(
                "Target.setDiscoverTargets",
                json!({ "discover": true, "filter": [{}] }),
                Some(&browser),
            )
            .await?;
        let inventory = self.inventory(&browser).await?;
        let worker =
            tokio::time::timeout(READINESS_TIMEOUT, self.ready_worker(&browser, inventory))
                .await
                .map_err(|_| ProtocolError::unconfirmed())??;
        self.wire
            .request("Runtime.enable", json!({}), Some(&worker))
            .await?;
        self.wire
            .request(
                "Runtime.addBinding",
                json!({ "name": EVENT_BINDING }),
                Some(&worker),
            )
            .await?;
        self.call("hello", Object::new()).await?;
        Ok(())
    }

    async fn attach(
        self: &Arc<Self>,
        kind: Attach,
        target: Option<&str>,
        parent: Option<&str>,
    ) -> Result<String, ProtocolError> {
        let (method, params) = match target {
            Some(target) => (
                "Target.attachToTarget",
                json!({"targetId": target, "flatten": true}),
            ),
            None => ("Target.attachToBrowserTarget", json!({})),
        };
        let client = Arc::downgrade(self);
        let reply = self
            .wire
            .checked_request(
                method,
                params,
                parent,
                Some(Box::new(move |reply| {
                    let reply = reply?;
                    let id = session_id(&reply)?;
                    if let Some(client) = client.upgrade() {
                        let mut state = client.lock();
                        match kind {
                            Attach::Browser => state.browser = Some(id.into()),
                            Attach::Worker => state.worker = Some(id.into()),
                            Attach::Observer => {
                                if let Some(observer) = state.observer.as_mut() {
                                    observer.session = Some(id.into());
                                }
                            }
                        }
                    }
                    Ok(reply)
                })),
            )
            .await?;
        Ok(session_id(&reply)?.into())
    }

    async fn inventory(&self, browser: &str) -> Result<Vec<TargetInfo>, ProtocolError> {
        crate::scope::target_inventory(
            self.wire
                .request(
                    "Target.getTargets",
                    json!({ "filter": [{}] }),
                    Some(browser),
                )
                .await?,
        )
    }

    async fn ready_worker(
        self: &Arc<Self>,
        browser: &str,
        mut targets: Vec<TargetInfo>,
    ) -> Result<String, ProtocolError> {
        let mut wake_sent = false;
        let mut observed = false;
        loop {
            let page = targets.iter().find(|target| target.target_type() == "page");
            if observed && page.is_none() {
                return Err(ProtocolError::unconfirmed());
            }
            if let Some(page) = page {
                observed = true;
                self.lock().worker_target = None;
                self.lock().observer = Some(Readiness {
                    target: page.target_id().into(),
                    session: None,
                    lost: false,
                });
                if let Err(error) = self.enable_readiness(browser, page.target_id()).await {
                    let confirmed = self.inventory(browser).await?;
                    if !self.observer_lost()
                        && confirmed.iter().any(|t| t.target_id() == page.target_id())
                    {
                        return Err(error);
                    }
                    {
                        let mut state = self.lock();
                        if let Some(observer) = state.observer.as_mut() {
                            observer.lost = true;
                        }
                        state.worker_target = None;
                    }
                    self.retire_observer(browser).await;
                    targets = confirmed;
                    continue;
                }
            } else if let Some(worker) = targets.iter().find(|t| self.is_worker(t)) {
                let mut state = self.lock();
                if state.worker_target.is_none() {
                    state.worker_target = Some(worker.target_id().into());
                }
            }

            if !self.observer_lost()
                && !wake_sent
                && let Some(tab) = targets.iter().find(|target| target.target_type() == "tab")
            {
                let result = self
                    .wire
                    .request(
                        "Extensions.triggerAction",
                        json!({
                            "id": self.runtime_id, "targetId": tab.target_id()
                        }),
                        Some(browser),
                    )
                    .await;
                if result.is_err() && !self.observer_lost() {
                    result?;
                } else {
                    wake_sent = result.is_ok();
                }
            }
            let worker = loop {
                {
                    let state = self.lock();
                    if state
                        .observer
                        .as_ref()
                        .is_some_and(|observer| observer.lost)
                    {
                        break None;
                    }
                    if let Some(worker) = state.worker_target.as_ref() {
                        break Some(worker.clone());
                    }
                    if !wake_sent && state.observer.is_none() {
                        return Err(ProtocolError::unconfirmed());
                    }
                }
                self.changed.notified().await;
            };
            self.retire_observer(browser).await;
            if let Some(worker) = worker {
                return self
                    .attach(Attach::Worker, Some(&worker), Some(browser))
                    .await;
            }
            targets = self.inventory(browser).await?;
        }
    }

    async fn enable_readiness(
        self: &Arc<Self>,
        browser: &str,
        target: &str,
    ) -> Result<(), ProtocolError> {
        let observer = self
            .attach(Attach::Observer, Some(target), Some(browser))
            .await?;
        if !self.observer_lost() {
            self.wire
                .request("ServiceWorker.enable", json!({}), Some(&observer))
                .await?;
        }
        Ok(())
    }

    fn observer_lost(&self) -> bool {
        self.lock()
            .observer
            .as_ref()
            .is_some_and(|observer| observer.lost)
    }

    async fn retire_observer(&self, browser: &str) {
        let observer = self.lock().observer.take();
        if let Some(observer) = observer
            && let Some(id) = observer.session
        {
            // A temporary observer page can disappear concurrently with detach.
            let _ = self
                .wire
                .request(
                    "Target.detachFromTarget",
                    json!({ "sessionId": id }),
                    Some(browser),
                )
                .await;
        }
    }

    fn worker_url(&self, url: &str) -> bool {
        url.strip_prefix("chrome-extension://")
            .and_then(|path| path.split('/').next())
            == Some(self.runtime_id.as_str())
    }

    fn is_worker(&self, info: &TargetInfo) -> bool {
        info.target_type() == "service_worker" && info.url().is_some_and(|url| self.worker_url(url))
    }

    fn event(&self, event: &Object) {
        let Some(params) = event.get("params").and_then(Value::as_object) else {
            return;
        };
        let method = text_field(event, "method");
        let channel = text_field(event, "sessionId");
        let mut state = self.lock();
        let browser_event = state
            .browser
            .as_deref()
            .is_some_and(|id| channel == Some(id));
        if let Some(observer) = state.observer.as_mut() {
            let detached = method == Some("Target.detachedFromTarget")
                && observer
                    .session
                    .as_deref()
                    .is_some_and(|id| text_field(params, "sessionId") == Some(id));
            let destroyed = method == Some("Target.targetDestroyed")
                && text_field(params, "targetId") == Some(&observer.target);
            if browser_event && (detached || destroyed) {
                observer.lost = true;
                state.worker_target = None;
                self.changed.notify_one();
            } else if !observer.lost
                && observer
                    .session
                    .as_deref()
                    .is_some_and(|id| channel == Some(id))
                && method == Some("ServiceWorker.workerVersionUpdated")
                && let Some(versions) = params.get("versions").and_then(Value::as_array)
            {
                let mut matched = false;
                let mut running = None;
                for version in versions.iter().filter_map(Value::as_object) {
                    if text_field(version, "scriptURL").is_some_and(|url| self.worker_url(url)) {
                        matched = true;
                        if text_field(version, "runningStatus") == Some("running")
                            && let Some(target_id) =
                                text_field(version, "targetId").filter(|id| !id.is_empty())
                        {
                            running = Some(target_id.to_owned());
                        }
                    }
                }
                if matched {
                    state.worker_target = running;
                    self.changed.notify_one();
                }
            }
        }

        let worker_event = state
            .worker
            .as_deref()
            .is_some_and(|id| channel == Some(id));
        if (method == Some("Target.detachedFromTarget")
            && text_field(params, "sessionId").is_some_and(|id| {
                (channel.is_none() && state.browser.as_deref() == Some(id))
                    || (browser_event && state.worker.as_deref() == Some(id))
            }))
            || (browser_event
                && method == Some("Target.targetDestroyed")
                && state
                    .worker_target
                    .as_deref()
                    .is_some_and(|id| text_field(params, "targetId") == Some(id)))
            || (worker_event
                && matches!(
                    method,
                    Some(
                        "Inspector.targetCrashed"
                            | "Inspector.detached"
                            | "Runtime.executionContextsCleared"
                    )
                ))
        {
            drop(state);
            self.invalidate();
            return;
        }
        if browser_event
            && state.observer.is_none()
            && method == Some("Target.targetCreated")
            && let Some(info) = params
                .get("targetInfo")
                .cloned()
                .and_then(TargetInfo::parse)
            && self.is_worker(&info)
        {
            if state.worker.is_some() && state.worker_target.as_deref() != Some(info.target_id()) {
                drop(state);
                self.invalidate();
                return;
            } else {
                state.worker_target = Some(info.target_id().into());
                self.changed.notify_one();
            }
        }
        let mut accepted = None;
        let mut invalid = false;
        if worker_event
            && method == Some("Runtime.bindingCalled")
            && text_field(params, "name") == Some(EVENT_BINDING)
        {
            let event = text_field(params, "payload")
                .and_then(|payload| serde_json::from_str::<NativeEvent>(payload).ok());
            match event {
                Some(event) if !event.kind.is_empty() => {
                    if state.sequence.is_some() {
                        match self.accept_event(&mut state, event) {
                            EventOutcome::Emit(event) => accepted = Some(event),
                            EventOutcome::Ignore => {}
                            EventOutcome::Invalid => invalid = true,
                        }
                    } else if state.bootstrap.len() < MAX_BOOTSTRAP_EVENTS {
                        state.bootstrap.push(event);
                    } else {
                        invalid = true;
                    }
                }
                _ => invalid = true,
            }
        }
        drop(state);
        if invalid {
            self.invalidate();
        } else if let Some(event) = accepted
            && !self.lifecycle.cancel.is_cancelled()
        {
            (self.notify)(&event);
        }
    }

    fn accept_event(&self, state: &mut State, event: NativeEvent) -> EventOutcome {
        if let Some((epoch, sequence)) = state.sequence.as_mut() {
            if event.epoch != *epoch || event.sequence > sequence.saturating_add(1) {
                return EventOutcome::Invalid;
            }
            if event.sequence > *sequence {
                *sequence = event.sequence;
                return EventOutcome::Emit(event);
            }
        }
        EventOutcome::Ignore
    }

    fn invalidate(&self) {
        self.lifecycle
            .stop(ProxyExitReason::NativeClientAborted.into());
    }

    async fn call(
        self: &Arc<Self>,
        method: &'static str,
        mut args: Object,
    ) -> Result<Value, ProtocolError> {
        let worker = self
            .lock()
            .worker
            .clone()
            .ok_or_else(ProtocolError::unconfirmed)?;
        args.insert("method".into(), method.into());
        let expression = format!("globalThis.__okouBrowser?.invoke({})", Value::Object(args));
        let client = Arc::downgrade(self);
        self.wire
            .checked_request(
                "Runtime.evaluate",
                json!({
                    "expression": expression, "awaitPromise": true, "returnByValue": true,
                }),
                Some(&worker),
                Some(Box::new(move |reply| {
                    let client = client.upgrade().ok_or_else(ProtocolError::unconfirmed)?;
                    client.accept_reply(method, reply?)
                })),
            )
            .await
    }

    fn accept_reply(&self, method: &str, mut reply: Value) -> Result<Value, ProtocolError> {
        if reply.get("exceptionDetails").is_some() {
            return Err(ProtocolError::unconfirmed());
        }
        let mut observation = reply
            .get_mut("result")
            .and_then(|result| result.get_mut("value"))
            .map(Value::take)
            .ok_or_else(ProtocolError::unconfirmed)?;
        // Keep a JSON null native value distinct from an omitted value.
        let native_value = observation
            .as_object_mut()
            .and_then(|value| value.remove("value"));
        let observed: Observation =
            serde_json::from_value(observation).map_err(|_| ProtocolError::unconfirmed())?;
        if observed.epoch.is_empty() || observed.started_sequence > observed.sequence {
            return Err(ProtocolError::unconfirmed());
        }
        let mut emit = Vec::new();
        let mut invalid = false;
        {
            let mut state = self.lock();
            if let Some((epoch, sequence)) = state.sequence.as_ref() {
                if *epoch != observed.epoch || observed.sequence > *sequence {
                    invalid = true;
                }
            } else if method == "hello" && observed.ok {
                let Some(value) = native_value.as_ref() else {
                    return Err(ProtocolError::unconfirmed());
                };
                let capabilities = value.get("capabilities").and_then(Value::as_array);
                if value.get("protocol").and_then(Value::as_u64) != Some(1)
                    || !["windows", "tabs", "events"].iter().all(|capability| {
                        capabilities.is_some_and(|list| {
                            list.iter().any(|item| item.as_str() == Some(capability))
                        })
                    })
                {
                    return Err(ProtocolError::unconfirmed());
                }
                state.sequence = Some((observed.epoch, observed.sequence));
                for event in std::mem::take(&mut state.bootstrap) {
                    match self.accept_event(&mut state, event) {
                        EventOutcome::Emit(event) => emit.push(event),
                        EventOutcome::Ignore => {}
                        EventOutcome::Invalid => {
                            invalid = true;
                            break;
                        }
                    }
                }
            } else {
                return Err(ProtocolError::unconfirmed());
            }
        }
        if invalid {
            self.invalidate();
            return Err(ProtocolError::unconfirmed());
        }
        for event in emit {
            if self.lifecycle.cancel.is_cancelled() {
                break;
            }
            (self.notify)(&event);
        }
        if !observed.ok || self.lifecycle.cancel.is_cancelled() {
            return Err(ProtocolError::unconfirmed());
        }
        native_value.ok_or_else(ProtocolError::unconfirmed)
    }

    pub(crate) async fn window(
        self: &Arc<Self>,
        id: i64,
        populate: bool,
    ) -> Result<Option<NativeWindow>, ProtocolError> {
        let args = Object::from_iter([
            ("windowId".into(), id.into()),
            ("populate".into(), populate.into()),
        ]);
        serde_json::from_value(self.call("getWindow", args).await?)
            .map_err(|_| ProtocolError::unconfirmed())
    }

    pub(crate) async fn move_tab(
        self: &Arc<Self>,
        tab: i64,
        window: i64,
    ) -> Result<(), ProtocolError> {
        let args = Object::from_iter([
            ("tabIds".into(), json!([tab])),
            ("windowId".into(), window.into()),
            ("index".into(), (-1).into()),
        ]);
        let tabs: Vec<NativeTab> = serde_json::from_value(self.call("moveTabs", args).await?)
            .map_err(|_| ProtocolError::unconfirmed())?;
        match tabs.as_slice() {
            [moved] if moved.id == tab && moved.window_id == window => Ok(()),
            _ => Err(ProtocolError::unconfirmed()),
        }
    }

    async fn cleanup(&self) {
        let (browser, worker, observer) = {
            let mut state = self.lock();
            (
                state.browser.take(),
                state.worker.take(),
                state.observer.take().and_then(|observer| observer.session),
            )
        };
        if let Some(worker) = worker {
            let _ = self
                .wire
                .request(
                    "Runtime.removeBinding",
                    json!({ "name": EVENT_BINDING }),
                    Some(&worker),
                )
                .await;
            if let Some(browser) = browser.as_deref() {
                let _ = self
                    .wire
                    .request(
                        "Target.detachFromTarget",
                        json!({ "sessionId": worker }),
                        Some(browser),
                    )
                    .await;
            }
        }
        if let Some(observer) = observer
            && let Some(browser) = browser.as_deref()
        {
            let _ = self
                .wire
                .request(
                    "Target.detachFromTarget",
                    json!({ "sessionId": observer }),
                    Some(browser),
                )
                .await;
        }
        if let Some(browser) = browser {
            let _ = self
                .wire
                .request(
                    "Target.detachFromTarget",
                    json!({ "sessionId": browser }),
                    None,
                )
                .await;
        }
    }
}

enum EventOutcome {
    Emit(NativeEvent),
    Ignore,
    Invalid,
}

fn session_id(value: &Value) -> Result<&str, ProtocolError> {
    value
        .get("sessionId")
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .ok_or_else(ProtocolError::unconfirmed)
}

enum Attach {
    Browser,
    Observer,
    Worker,
}
