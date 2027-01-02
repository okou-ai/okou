use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::Notify;

use crate::proxy::Lifecycle;
use crate::wire::ControlWire;
use crate::{
    ExtensionFailureReason, ExtensionStartupDiagnostic, ExtensionStartupStage, Object,
    ProtocolError, ProxyStartupError, TargetInfo, text_field,
};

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
    worker_version: Option<String>,
    lost: bool,
}

struct State {
    stage: ExtensionStartupStage,
    browser: Option<String>,
    observer: Option<Readiness>,
    worker: Option<String>,
    worker_target: Option<String>,
    worker_lost: bool,
    sequence: Option<(String, u64)>,
    bootstrap: Vec<NativeEvent>,
    hello_failure: Option<ExtensionFailureReason>,
}

impl Default for State {
    fn default() -> Self {
        Self {
            stage: ExtensionStartupStage::AttachBrowser,
            browser: None,
            observer: None,
            worker: None,
            worker_target: None,
            worker_lost: false,
            sequence: None,
            bootstrap: Vec::new(),
            hello_failure: None,
        }
    }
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
        if let Err(diagnostic) = client.initialize().await {
            // Close the native root during failed startup. The outer lifecycle
            // also retires the transport, including any late/cancelled attachment.
            client.cleanup().await;
            return Err(ProxyStartupError::ExtensionUnavailable(diagnostic));
        }
        Ok(client)
    }

    pub(crate) fn set_stage(&self, stage: ExtensionStartupStage) {
        self.lock().stage = stage;
    }

    fn current_stage(&self) -> ExtensionStartupStage {
        self.lock().stage
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    async fn initialize(self: &Arc<Self>) -> Result<(), ExtensionStartupDiagnostic> {
        self.set_stage(ExtensionStartupStage::AttachBrowser);
        let browser = self
            .attach(Attach::Browser, None, None)
            .await
            .map_err(|error| cdp_diagnostic(ExtensionStartupStage::AttachBrowser, &error))?;
        self.set_stage(ExtensionStartupStage::DiscoverTargets);
        self.wire
            .request(
                "Target.setDiscoverTargets",
                json!({ "discover": true, "filter": [{}] }),
                Some(&browser),
            )
            .await
            .map_err(|error| cdp_diagnostic(ExtensionStartupStage::DiscoverTargets, &error))?;
        self.set_stage(ExtensionStartupStage::ListTargets);
        let inventory = self
            .inventory(&browser)
            .await
            .map_err(|error| cdp_diagnostic(ExtensionStartupStage::ListTargets, &error))?;
        let worker =
            tokio::time::timeout(READINESS_TIMEOUT, self.ready_worker(&browser, inventory))
                .await
                .map_err(|_| ExtensionStartupDiagnostic {
                    stage: self.current_stage(),
                    reason: ExtensionFailureReason::ReadinessTimeout,
                })??;
        self.set_stage(ExtensionStartupStage::EnableRuntime);
        self.wire
            .request("Runtime.enable", json!({}), Some(&worker))
            .await
            .map_err(|error| cdp_diagnostic(ExtensionStartupStage::EnableRuntime, &error))?;
        self.set_stage(ExtensionStartupStage::BindEvents);
        self.wire
            .request(
                "Runtime.addBinding",
                json!({ "name": EVENT_BINDING }),
                Some(&worker),
            )
            .await
            .map_err(|error| cdp_diagnostic(ExtensionStartupStage::BindEvents, &error))?;
        self.set_stage(ExtensionStartupStage::Hello);
        if let Err(error) = self.call("hello", Object::new()).await {
            let reason = self
                .lock()
                .hello_failure
                .take()
                .unwrap_or_else(|| error.cdp_failure_reason());
            return Err(ExtensionStartupDiagnostic {
                stage: ExtensionStartupStage::Hello,
                reason,
            });
        }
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
        let target_id = target.map(str::to_owned);
        let stale_worker = Arc::new(Mutex::new(None::<String>));
        let stale_capture = Arc::clone(&stale_worker);
        let client = Arc::downgrade(self);
        let reply = self
            .wire
            .checked_request(
                method,
                params,
                parent,
                Some(Box::new(move |reply| {
                    let client = client.upgrade();
                    if matches!(kind, Attach::Browser)
                        && let Some(client) = &client
                    {
                        client.lifecycle.record_browser_attach(
                            reply
                                .as_ref()
                                .map(|_| ())
                                .map_err(ProtocolError::cdp_failure_reason),
                        );
                    }
                    let reply = reply?;
                    let id = session_id(&reply)?;
                    if let Some(client) = client {
                        let mut state = client.lock();
                        match kind {
                            Attach::Browser => state.browser = Some(id.into()),
                            Attach::Worker => {
                                if state.worker_target.as_deref() != target_id.as_deref() {
                                    // Never publish a rejected session into `state.worker`;
                                    // subsequent wire events for it must not abort startup.
                                    *stale_capture
                                        .lock()
                                        .unwrap_or_else(std::sync::PoisonError::into_inner) =
                                        Some(id.into());
                                    return Err(ProtocolError::unconfirmed());
                                }
                                state.worker = Some(id.into());
                            }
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
            .await;
        match reply {
            Ok(reply) => Ok(session_id(&reply)?.into()),
            Err(error) => {
                let stale = stale_worker
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .take();
                if let Some(session) = stale {
                    self.detach_best_effort(&session, parent).await;
                }
                Err(error)
            }
        }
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
    ) -> Result<String, ExtensionStartupDiagnostic> {
        let mut wake_sent = false;
        let mut observed = false;
        let mut worker_recovered = false;
        loop {
            let page = targets.iter().find(|target| target.target_type() == "page");
            if observed && page.is_none() {
                return Err(ExtensionStartupDiagnostic {
                    stage: ExtensionStartupStage::ObserveReadiness,
                    reason: ExtensionFailureReason::WorkerUnobserved,
                });
            }
            if let Some(page) = page {
                observed = true;
                self.set_stage(ExtensionStartupStage::ObserveReadiness);
                {
                    let mut state = self.lock();
                    state.worker_target = None;
                    state.observer = Some(Readiness {
                        target: page.target_id().into(),
                        session: None,
                        worker_version: None,
                        lost: false,
                    });
                }
                if let Err(error) = self.enable_readiness(browser, page.target_id()).await {
                    let confirmed = self
                        .inventory(browser)
                        .await
                        .map_err(|err| cdp_diagnostic(ExtensionStartupStage::ListTargets, &err))?;
                    if !self.observer_lost()
                        && confirmed.iter().any(|t| t.target_id() == page.target_id())
                    {
                        return Err(cdp_diagnostic(
                            ExtensionStartupStage::ObserveReadiness,
                            &error,
                        ));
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

            let wait = loop {
                self.set_stage(ExtensionStartupStage::WaitWorker);
                let outcome = loop {
                    {
                        let mut state = self.lock();
                        if state
                            .observer
                            .as_ref()
                            .is_some_and(|observer| observer.lost)
                        {
                            break WaitOutcome::ObserverLost;
                        }
                        if let Some(worker) = state.worker_target.as_ref() {
                            break WaitOutcome::Worker(worker.clone());
                        }
                        // A running worker can disappear before triggerAction replies.
                        // Share the single recovery with a failed worker attach.
                        if wake_sent && state.worker_lost && !worker_recovered {
                            worker_recovered = true;
                            wake_sent = false;
                        }
                        if !wake_sent {
                            if let Some(tab) =
                                targets.iter().find(|target| target.target_type() == "tab")
                            {
                                state.worker_lost = false;
                                break WaitOutcome::NeedWake(tab.target_id().to_owned());
                            }
                            if state.observer.is_none() {
                                return Err(ExtensionStartupDiagnostic {
                                    stage: ExtensionStartupStage::WaitWorker,
                                    reason: ExtensionFailureReason::WorkerUnobserved,
                                });
                            }
                        }
                    }
                    self.changed.notified().await;
                };
                match outcome {
                    WaitOutcome::NeedWake(tab_id) => {
                        self.set_stage(ExtensionStartupStage::WakeExtension);
                        let result = self
                            .wire
                            .request(
                                "Extensions.triggerAction",
                                json!({
                                    "id": self.runtime_id, "targetId": tab_id
                                }),
                                Some(browser),
                            )
                            .await;
                        match result {
                            Ok(_) => wake_sent = true,
                            Err(error) if !self.observer_lost() => {
                                let confirmed = self.inventory(browser).await.map_err(|err| {
                                    cdp_diagnostic(ExtensionStartupStage::ListTargets, &err)
                                })?;
                                if !self.observer_lost()
                                    && confirmed.iter().any(|t| t.target_id() == tab_id)
                                {
                                    return Err(cdp_diagnostic(
                                        ExtensionStartupStage::WakeExtension,
                                        &error,
                                    ));
                                }
                                break WaitExit::Refresh(confirmed);
                            }
                            Err(_) => break WaitExit::ObserverLost,
                        }
                    }
                    WaitOutcome::ObserverLost => break WaitExit::ObserverLost,
                    WaitOutcome::Worker(worker) => break WaitExit::Worker(worker),
                }
            };

            match wait {
                WaitExit::Worker(worker) => {
                    self.set_stage(ExtensionStartupStage::AttachWorker);
                    match self
                        .attach(Attach::Worker, Some(&worker), Some(browser))
                        .await
                    {
                        Ok(session) => {
                            self.retire_observer(browser).await;
                            return Ok(session);
                        }
                        Err(error) => {
                            let confirmed = self.inventory(browser).await.map_err(|err| {
                                cdp_diagnostic(ExtensionStartupStage::ListTargets, &err)
                            })?;
                            let still_present = confirmed.iter().any(|t| t.target_id() == worker);
                            let invalidated =
                                self.lock().worker_target.as_deref() != Some(worker.as_str());
                            if worker_recovered || (still_present && !invalidated) {
                                self.retire_observer(browser).await;
                                return Err(cdp_diagnostic(
                                    ExtensionStartupStage::AttachWorker,
                                    &error,
                                ));
                            }
                            worker_recovered = true;
                            wake_sent = false;
                            {
                                let mut state = self.lock();
                                if state.worker_target.as_deref() == Some(worker.as_str()) {
                                    state.worker_target = None;
                                }
                            }
                            self.retire_observer(browser).await;
                            targets = confirmed;
                        }
                    }
                }
                WaitExit::Refresh(confirmed) => {
                    self.retire_observer(browser).await;
                    targets = confirmed;
                }
                WaitExit::ObserverLost => {
                    self.retire_observer(browser).await;
                    targets = self
                        .inventory(browser)
                        .await
                        .map_err(|err| cdp_diagnostic(ExtensionStartupStage::ListTargets, &err))?;
                }
            }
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

    async fn detach_best_effort(&self, session: &str, parent: Option<&str>) {
        let _ = self
            .wire
            .request(
                "Target.detachFromTarget",
                json!({ "sessionId": session }),
                parent,
            )
            .await;
    }

    async fn retire_observer(&self, browser: &str) {
        let observer = self.lock().observer.take();
        if let Some(observer) = observer
            && let Some(id) = observer.session
        {
            // A temporary observer page can disappear concurrently with detach.
            self.detach_best_effort(&id, Some(browser)).await;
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
        if let State {
            worker: None,
            observer: Some(observer),
            worker_target,
            worker_lost,
            ..
        } = &mut *state
        {
            let detached = method == Some("Target.detachedFromTarget")
                && observer
                    .session
                    .as_deref()
                    .is_some_and(|id| text_field(params, "sessionId") == Some(id));
            let destroyed = method == Some("Target.targetDestroyed")
                && text_field(params, "targetId") == Some(&observer.target);
            if browser_event && (detached || destroyed) {
                observer.lost = true;
                self.changed.notify_one();
            } else if !observer.lost
                && observer
                    .session
                    .as_deref()
                    .is_some_and(|id| channel == Some(id))
                && method == Some("ServiceWorker.workerVersionUpdated")
                && let Some(versions) = params.get("versions").and_then(Value::as_array)
            {
                let mut lost = false;
                let mut running = None;
                for version in versions.iter().filter_map(Value::as_object) {
                    if !text_field(version, "scriptURL").is_some_and(|url| self.worker_url(url)) {
                        continue;
                    }
                    let target = text_field(version, "targetId").filter(|id| !id.is_empty());
                    let version_id = text_field(version, "versionId");
                    if text_field(version, "runningStatus") == Some("running")
                        && let Some(id) = target
                    {
                        running = Some((id, version_id));
                    } else if let Some(current) = worker_target.as_deref() {
                        // Chrome can omit targetId once a version stops. A delayed
                        // stop for a previous version must not retire its replacement.
                        lost |= match target {
                            Some(id) => id == current,
                            None => {
                                version_id.is_some()
                                    && version_id == observer.worker_version.as_deref()
                            }
                        };
                    }
                }
                if running.is_some() || lost {
                    *worker_lost = running.is_none();
                    *worker_target = running.map(|(id, _)| id.to_owned());
                    observer.worker_version =
                        running.and_then(|(_, version)| version.map(str::to_owned));
                    self.changed.notify_one();
                }
            }
        }

        let worker_event = state
            .worker
            .as_deref()
            .is_some_and(|id| channel == Some(id));
        let abort_reason = if method == Some("Target.detachedFromTarget")
            && channel.is_none()
            && text_field(params, "sessionId")
                .is_some_and(|id| state.browser.as_deref() == Some(id))
        {
            Some(ExtensionFailureReason::BrowserSessionDetached)
        } else if browser_event
            && method == Some("Target.detachedFromTarget")
            && text_field(params, "sessionId").is_some_and(|id| state.worker.as_deref() == Some(id))
        {
            Some(ExtensionFailureReason::WorkerSessionDetached)
        } else if browser_event
            && method == Some("Target.targetDestroyed")
            && state
                .worker_target
                .as_deref()
                .is_some_and(|id| text_field(params, "targetId") == Some(id))
        {
            if state.worker.is_some() {
                Some(ExtensionFailureReason::WorkerTargetDestroyed)
            } else {
                // Before attaching to a worker, target turnover stays inside the
                // bounded readiness phase so we can observe/wake a fresh worker.
                state.worker_lost = true;
                state.worker_target = None;
                self.changed.notify_one();
                None
            }
        } else if worker_event {
            match method {
                Some("Inspector.targetCrashed") => Some(ExtensionFailureReason::WorkerCrashed),
                Some("Inspector.detached") => Some(ExtensionFailureReason::WorkerDetached),
                Some("Runtime.executionContextsCleared") => {
                    Some(ExtensionFailureReason::WorkerContextCleared)
                }
                _ => None,
            }
        } else {
            None
        };
        if let Some(reason) = abort_reason {
            let stage = state.stage;
            drop(state);
            self.invalidate(stage, reason);
            return;
        }
        if browser_event
            && method == Some("Target.targetCreated")
            && let Some(info) = params
                .get("targetInfo")
                .cloned()
                .and_then(TargetInfo::parse)
            && self.is_worker(&info)
        {
            if state.worker.is_some() {
                if state.worker_target.as_deref() != Some(info.target_id()) {
                    let stage = state.stage;
                    drop(state);
                    self.invalidate(stage, ExtensionFailureReason::WorkerTargetReplaced);
                    return;
                }
            } else if state.observer.is_none() {
                state.worker_target = Some(info.target_id().into());
                self.changed.notify_one();
            }
        }
        let mut accepted = None;
        let mut invalid = None;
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
                            EventOutcome::Invalid(reason) => invalid = Some(reason),
                        }
                    } else if state.bootstrap.len() < MAX_BOOTSTRAP_EVENTS {
                        state.bootstrap.push(event);
                    } else {
                        invalid = Some(ExtensionFailureReason::BootstrapEventOverflow);
                    }
                }
                _ => invalid = Some(ExtensionFailureReason::BindingMalformed),
            }
        }
        let stage = state.stage;
        drop(state);
        if let Some(reason) = invalid {
            self.invalidate(stage, reason);
        } else if let Some(event) = accepted
            && !self.lifecycle.cancel.is_cancelled()
        {
            (self.notify)(&event);
        }
    }

    fn accept_event(&self, state: &mut State, event: NativeEvent) -> EventOutcome {
        if let Some((epoch, sequence)) = state.sequence.as_mut() {
            if event.epoch != *epoch {
                return EventOutcome::Invalid(ExtensionFailureReason::EpochChanged);
            }
            if event.sequence > sequence.saturating_add(1) {
                return EventOutcome::Invalid(ExtensionFailureReason::SequenceGap);
            }
            if event.sequence > *sequence {
                *sequence = event.sequence;
                return EventOutcome::Emit(event);
            }
        }
        EventOutcome::Ignore
    }

    fn invalidate(&self, stage: ExtensionStartupStage, reason: ExtensionFailureReason) {
        self.lifecycle
            .abort_extension(ExtensionStartupDiagnostic { stage, reason });
    }

    fn record_hello_failure(&self, method: &str, reason: ExtensionFailureReason) -> ProtocolError {
        if method == "hello" {
            self.lock().hello_failure = Some(reason);
        }
        ProtocolError::unconfirmed()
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
            return Err(self.record_hello_failure(method, ExtensionFailureReason::NativeException));
        }
        let Some(result) = reply.get_mut("result").and_then(Value::as_object_mut) else {
            return Err(self.record_hello_failure(method, ExtensionFailureReason::InvalidResponse));
        };
        if method == "hello" && result.get("type").and_then(Value::as_str) == Some("undefined") {
            return Err(self.record_hello_failure(method, ExtensionFailureReason::BridgeMissing));
        }
        let Some(mut observation) = result.get_mut("value").map(Value::take) else {
            return Err(self.record_hello_failure(method, ExtensionFailureReason::InvalidResponse));
        };
        // Keep a JSON null native value distinct from an omitted value.
        let native_value = observation
            .as_object_mut()
            .and_then(|value| value.remove("value"));
        let Ok(observed) = serde_json::from_value::<Observation>(observation) else {
            return Err(self.record_hello_failure(method, ExtensionFailureReason::InvalidResponse));
        };
        if observed.epoch.is_empty() || observed.started_sequence > observed.sequence {
            return Err(self.record_hello_failure(method, ExtensionFailureReason::InvalidResponse));
        }
        let mut emit = Vec::new();
        let mut invalid = None;
        let stage;
        {
            let mut state = self.lock();
            stage = state.stage;
            if let Some((epoch, sequence)) = state.sequence.as_ref() {
                if *epoch != observed.epoch {
                    invalid = Some(ExtensionFailureReason::EpochChanged);
                } else if observed.sequence > *sequence {
                    invalid = Some(ExtensionFailureReason::ResponseSequenceAhead);
                }
            } else if method == "hello" && observed.ok {
                let Some(value) = native_value.as_ref() else {
                    state.hello_failure = Some(ExtensionFailureReason::InvalidResponse);
                    return Err(ProtocolError::unconfirmed());
                };
                if value.get("protocol").and_then(Value::as_u64) != Some(1) {
                    state.hello_failure = Some(ExtensionFailureReason::ProtocolMismatch);
                    return Err(ProtocolError::unconfirmed());
                }
                let capabilities = value.get("capabilities").and_then(Value::as_array);
                if !["windows", "tabs", "events"].iter().all(|capability| {
                    capabilities.is_some_and(|list| {
                        list.iter().any(|item| item.as_str() == Some(capability))
                    })
                }) {
                    state.hello_failure = Some(ExtensionFailureReason::CapabilityMissing);
                    return Err(ProtocolError::unconfirmed());
                }
                state.sequence = Some((observed.epoch, observed.sequence));
                for event in std::mem::take(&mut state.bootstrap) {
                    match self.accept_event(&mut state, event) {
                        EventOutcome::Emit(event) => emit.push(event),
                        EventOutcome::Ignore => {}
                        EventOutcome::Invalid(reason) => {
                            invalid = Some(reason);
                            break;
                        }
                    }
                }
            } else if method == "hello" {
                state.hello_failure = Some(ExtensionFailureReason::NativeOperationFailed);
                return Err(ProtocolError::unconfirmed());
            } else {
                return Err(ProtocolError::unconfirmed());
            }
        }
        if let Some(reason) = invalid {
            self.invalidate(stage, reason);
            return Err(ProtocolError::unconfirmed());
        }
        for event in emit {
            if self.lifecycle.cancel.is_cancelled() {
                break;
            }
            (self.notify)(&event);
        }
        if !observed.ok || self.lifecycle.cancel.is_cancelled() {
            return Err(
                self.record_hello_failure(method, ExtensionFailureReason::NativeOperationFailed)
            );
        }
        native_value.ok_or_else(|| {
            self.record_hello_failure(method, ExtensionFailureReason::InvalidResponse)
        })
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
                self.detach_best_effort(&worker, Some(browser)).await;
            }
        }
        if let Some(observer) = observer
            && let Some(browser) = browser.as_deref()
        {
            self.detach_best_effort(&observer, Some(browser)).await;
        }
        if let Some(browser) = browser {
            self.detach_best_effort(&browser, None).await;
        }
    }
}

enum WaitOutcome {
    Worker(String),
    ObserverLost,
    NeedWake(String),
}

enum WaitExit {
    Worker(String),
    ObserverLost,
    Refresh(Vec<TargetInfo>),
}

enum EventOutcome {
    Emit(NativeEvent),
    Ignore,
    Invalid(ExtensionFailureReason),
}

fn cdp_diagnostic(
    stage: ExtensionStartupStage,
    error: &ProtocolError,
) -> ExtensionStartupDiagnostic {
    ExtensionStartupDiagnostic {
        stage,
        reason: error.cdp_failure_reason(),
    }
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
