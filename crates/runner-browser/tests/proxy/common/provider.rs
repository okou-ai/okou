use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};

use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::DuplexStream;
use tokio::sync::{mpsc, oneshot};
use tokio::task::JoinHandle;
use tokio_tungstenite::WebSocketStream;
use tokio_tungstenite::tungstenite::{
    Message,
    protocol::{CloseFrame, Role, frame::coding::CloseCode},
};

use super::{RUNTIME_ID, within};

type Channel = Option<String>;
type Admin = Box<dyn FnOnce(&mut Browser) + Send>;

pub struct Provider {
    admin: mpsc::Sender<Admin>,
    task: JoinHandle<Browser>,
}

impl Provider {
    pub fn spawn(io: DuplexStream) -> Self {
        Self::resume(io, Browser::new())
    }

    pub fn resume(io: DuplexStream, mut browser: Browser) -> Self {
        browser.reset_connection();
        let (admin, mut controls) = mpsc::channel::<Admin>(16);
        let task = tokio::spawn(async move {
            let mut socket = WebSocketStream::from_raw_socket(io, Role::Server, None).await;
            'transport: loop {
                tokio::select! {
                    command = socket.next() => {
                        match command {
                            Some(Ok(Message::Text(text))) => browser.receive(serde_json::from_str(&text).unwrap()),
                            Some(Ok(Message::Ping(_) | Message::Pong(_))) => {}
                            _ => break,
                        }
                    }
                    Some(control) = controls.recv() => control(&mut browser),
                }
                for message in browser.output.drain(..) {
                    if socket.send(message).await.is_err() {
                        break 'transport;
                    }
                }
            }
            browser
        });
        Self { admin, task }
    }

    pub async fn edit<T: Send + 'static>(
        &self,
        edit: impl FnOnce(&mut Browser) -> T + Send + 'static,
    ) -> T {
        let (send, receive) = oneshot::channel();
        within(self.admin.send(Box::new(move |browser| {
            let _ = send.send(edit(browser));
        })))
        .await
        .unwrap();
        within(receive).await.unwrap()
    }

    pub async fn hold(&self, method: &str, selected: Option<&str>) -> Hold {
        let method = method.to_owned();
        let selected = selected.map(str::to_owned);
        let (observed, pending) = oneshot::channel();
        let id = self
            .edit(move |browser| {
                browser.next_hold += 1;
                let id = browser.next_hold;
                browser.holds.insert(
                    id,
                    Held {
                        method,
                        selected,
                        observed: Some(observed),
                        command: None,
                    },
                );
                id
            })
            .await;
        Hold { id, pending }
    }

    pub async fn calls(&self) -> Vec<Call> {
        self.edit(|browser| browser.calls.clone()).await
    }

    pub async fn join(self) -> Browser {
        within(self.task).await.unwrap()
    }
}

pub struct Hold {
    id: u64,
    pending: oneshot::Receiver<Call>,
}

impl Hold {
    pub async fn observed(&mut self) -> Call {
        within(&mut self.pending).await.unwrap()
    }

    pub async fn resume(self, provider: &Provider) {
        provider
            .edit(move |browser| {
                let held = browser.holds.remove(&self.id).unwrap();
                browser.execute(held.command.unwrap());
            })
            .await;
    }

    pub async fn reject(self, provider: &Provider, code: i64, message: &'static str) {
        provider
            .edit(move |browser| {
                let held = browser.holds.remove(&self.id).unwrap();
                browser.error(&held.command.unwrap(), code, message, Value::Null);
            })
            .await;
    }

    pub async fn receipt(self, provider: &Provider, result: Value) {
        provider
            .edit(move |browser| {
                let command = browser.holds.remove(&self.id).unwrap().command.unwrap();
                if let Some(error) = result.get("error") {
                    browser.error(
                        &command,
                        error["code"].as_i64().unwrap(),
                        error["message"].as_str().unwrap(),
                        error["data"].clone(),
                    );
                } else {
                    browser.reply(&command, result);
                }
            })
            .await;
    }

    pub async fn reply_and_close(self, provider: &Provider, mut reply: Value) {
        provider
            .edit(move |browser| {
                let command = browser.holds.remove(&self.id).unwrap().command.unwrap();
                reply["id"] = command.id.into();
                browser.send(reply, command.session_id);
                browser.close(1011);
            })
            .await;
    }
}

struct Held {
    method: String,
    selected: Option<String>,
    observed: Option<oneshot::Sender<Call>>,
    command: Option<Command>,
}

#[derive(Debug, Clone)]
pub struct Call {
    pub method: String,
    pub params: Value,
    pub session: Channel,
    pub target: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Command {
    id: u64,
    method: String,
    params: Value,
    session_id: Channel,
}

#[derive(Clone)]
struct Target {
    id: String,
    kind: String,
    url: String,
    window: i64,
    tab: i64,
    parent: Option<String>,
    context: String,
}

impl Target {
    fn info(&self) -> Value {
        let mut value = json!({
            "targetId": self.id, "type": self.kind, "url": self.url,
            "title": "fixture title", "browserContextId": self.context, "opaque": 7,
        });
        if let Some(parent) = &self.parent {
            value["parentId"] = parent.clone().into();
        }
        value
    }

    fn tab(&self) -> Value {
        json!({ "id": self.tab, "windowId": self.window, "url": self.url })
    }
}

struct Session {
    target: String,
    parent: Channel,
    automatic: bool,
}

#[derive(Default)]
struct Related {
    roots: HashMap<String, bool>,
    filter: Value,
}

pub struct Browser {
    output: VecDeque<Message>,
    targets: BTreeMap<String, Target>,
    sessions: BTreeMap<String, Session>,
    discoveries: HashMap<Channel, Value>,
    related: HashMap<Channel, Related>,
    readiness: HashSet<String>,
    pub calls: Vec<Call>,
    holds: BTreeMap<u64, Held>,
    next_hold: u64,
    next_session: u64,
    next_page: i64,
    sequence: u64,
    epoch: String,
    bounds: HashMap<i64, Value>,
    pub reject_related: bool,
    pub reject_detach: bool,
    pub defer_close: HashSet<String>,
    pub reply_ahead: bool,
    pub bootstrap_events: usize,
    pub ready: bool,
    pub wake: bool,
    pub worker_id: String,
    pub bridge_missing: bool,
    pub emit_after_attach: Option<(String, Value)>,
}

impl Browser {
    fn new() -> Self {
        let mut browser = Self {
            output: VecDeque::new(),
            targets: BTreeMap::new(),
            sessions: BTreeMap::new(),
            discoveries: HashMap::new(),
            related: HashMap::new(),
            readiness: HashSet::new(),
            calls: Vec::new(),
            holds: BTreeMap::new(),
            next_hold: 0,
            next_session: 0,
            next_page: 10,
            sequence: 0,
            epoch: "fixture".into(),
            bounds: HashMap::from([(0, json!({})), (1, json!({}))]),
            reject_related: false,
            reject_detach: false,
            defer_close: HashSet::new(),
            reply_ahead: false,
            bootstrap_events: 0,
            ready: true,
            wake: true,
            worker_id: "WORKER".into(),
            bridge_missing: false,
            emit_after_attach: None,
        };
        browser.put("BROWSER", "browser", "", -1, -1, None);
        browser.put("TAB-A", "tab", "", 0, 1, None);
        browser.put("TAB-B", "tab", "", 1, 2, None);
        browser.put("A", "page", "https://example.test/a", 0, 1, None);
        browser.put("B", "page", "https://example.test/b", 1, 2, None);
        browser.put("IFRAME-A", "iframe", "https://frame.test/a", 0, 1, None);
        browser.put("IFRAME-B", "iframe", "https://frame.test/b", 1, 2, None);
        browser.put(
            "WORKER",
            "service_worker",
            &format!("chrome-extension://{RUNTIME_ID}/background.js"),
            -1,
            -1,
            None,
        );
        browser.put(
            "SHARED",
            "shared_worker",
            "https://example.test/shared.js",
            -1,
            -1,
            None,
        );
        browser
    }

    fn reset_connection(&mut self) {
        self.output.clear();
        self.sessions.clear();
        self.discoveries.clear();
        self.related.clear();
        self.readiness.clear();
        self.holds.clear();
    }

    pub fn put(
        &mut self,
        id: &str,
        kind: &str,
        url: &str,
        window: i64,
        tab: i64,
        parent: Option<&str>,
    ) {
        let target = Target {
            id: id.into(),
            kind: kind.into(),
            url: url.into(),
            window,
            tab,
            parent: parent.map(str::to_owned),
            context: "default".into(),
        };
        self.targets.insert(id.into(), target.clone());
        self.broadcast(
            "Target.targetCreated",
            json!({"targetInfo": target.info()}),
            Some(&target.kind),
        );
        let mut attachments = Vec::new();
        for (session, related) in &self.related {
            if !selected_type(kind, &related.filter) {
                continue;
            }
            for (id, wait) in &related.roots {
                if let Some(root) = self.targets.get(id)
                    && (root.kind == "browser"
                        || (root.kind == "tab" && root.tab == tab)
                        || parent == Some(id.as_str()))
                {
                    attachments.push((session.clone(), *wait));
                }
            }
        }
        for (session, wait) in attachments {
            self.attach(id, session, true, wait);
        }
    }

    pub fn move_page(&mut self, id: &str, window: i64) {
        let target = self.targets.get(id).unwrap();
        let (tab, old) = (target.tab, target.window);
        for target in self.targets.values_mut().filter(|target| target.tab == tab) {
            target.window = window;
        }
        self.native("tab-detached", json!({"tabId": tab, "oldWindowId": old}));
        self.native(
            "tab-attached",
            json!({"tabId": tab, "windowId": window, "oldWindowId": old}),
        );
    }

    pub fn set_url(&mut self, id: &str, url: &str) {
        let target = self.targets.get_mut(id).unwrap();
        target.url = url.into();
        let target = target.clone();
        self.broadcast(
            "Target.targetInfoChanged",
            json!({"targetInfo": target.info()}),
            Some(&target.kind),
        );
    }

    pub fn pages(&self, window: i64) -> Vec<String> {
        self.targets
            .values()
            .filter(|target| target.kind == "page" && target.window == window)
            .map(|target| target.id.clone())
            .collect()
    }

    pub fn remove(&mut self, id: &str) {
        let Some(target) = self.targets.get(id).cloned() else {
            return;
        };
        let related: Vec<_> = self
            .targets
            .values()
            .filter(|item| {
                item.id == id
                    || (matches!(target.kind.as_str(), "tab" | "page") && target.tab == item.tab)
            })
            .map(|item| item.id.clone())
            .collect();
        for id in related {
            self.targets.remove(&id);
            for subscriptions in self.related.values_mut() {
                subscriptions.roots.remove(&id);
            }
            let sessions: Vec<_> = self
                .sessions
                .iter()
                .filter_map(|(session, owner)| (owner.target == id).then_some(session.clone()))
                .collect();
            for session in sessions {
                self.detach(&session);
            }
            self.broadcast("Target.targetDestroyed", json!({"targetId": id}), None);
        }
        if matches!(target.kind.as_str(), "tab" | "page") {
            self.native(
                "tab-removed",
                json!({"windowId": target.window, "tabId": target.tab}),
            );
            if self.pages(target.window).is_empty() {
                self.native("window-removed", json!({"windowId": target.window}));
            }
        }
    }

    pub fn remove_with_delayed_events(
        &mut self,
        id: &str,
        detach: bool,
        destroy: bool,
    ) -> Vec<Message> {
        let prior = self.output.len();
        self.remove(id);
        let emitted = self.output.split_off(prior);
        let mut delayed = Vec::new();
        for message in emitted {
            let kind = match &message {
                Message::Text(text) => {
                    serde_json::from_str::<Value>(text).unwrap()["method"].clone()
                }
                _ => Value::Null,
            };
            if (detach && kind == "Target.detachedFromTarget")
                || (destroy && kind == "Target.targetDestroyed")
            {
                delayed.push(message);
            } else {
                self.output.push_back(message);
            }
        }
        delayed
    }

    pub fn deliver(&mut self, events: Vec<Message>) {
        self.output.extend(events);
    }

    pub fn detach(&mut self, session: &str) {
        let children: Vec<_> = self
            .sessions
            .iter()
            .filter_map(|(child, owner)| {
                (owner.parent.as_deref() == Some(session)).then_some(child.clone())
            })
            .collect();
        for child in children {
            self.detach(&child);
        }
        self.discoveries.remove(&Some(session.into()));
        self.related.remove(&Some(session.into()));
        self.readiness.remove(session);
        if let Some(owner) = self.sessions.remove(session) {
            self.event(
                "Target.detachedFromTarget",
                json!({"sessionId": session, "targetId": owner.target}),
                owner.parent,
            );
        }
    }

    pub fn roots(&self) -> Vec<String> {
        self.sessions
            .iter()
            .filter(|(_, session)| session.parent.is_none() && session.target == "BROWSER")
            .map(|(session, _)| session.clone())
            .collect()
    }

    pub fn attached_targets(&self) -> Vec<String> {
        self.sessions
            .values()
            .map(|session| session.target.clone())
            .collect()
    }

    pub fn child_sessions(&self, parent: &str) -> Vec<String> {
        self.sessions
            .iter()
            .filter(|(_, session)| session.parent.as_deref() == Some(parent))
            .map(|(id, _)| id.clone())
            .collect()
    }

    pub fn close(&mut self, code: u16) {
        self.output.push_back(Message::Close(Some(CloseFrame {
            code: CloseCode::from(code),
            reason: "fixture".into(),
        })));
    }

    pub fn send_binary(&mut self) {
        self.output.push_back(Message::Binary(vec![1, 2, 3].into()));
    }

    pub fn gap(&mut self) {
        self.sequence += 1;
        self.native("tab-replaced", json!({}));
    }

    pub fn new_epoch(&mut self) {
        self.epoch = "new fixture epoch".into();
        self.native("tab-replaced", json!({}));
    }

    pub fn emit_session(&mut self, session: &str, method: &str, params: Value) {
        self.event(method, params, Some(session.into()));
    }

    pub fn attach_target(&mut self, target: &str, parent: Option<String>) -> String {
        self.attach(target, parent, false, false)
    }

    pub fn forget_session_silently(&mut self, session: &str) {
        self.sessions.remove(session);
        self.discoveries.remove(&Some(session.into()));
        self.related.remove(&Some(session.into()));
    }

    pub fn emit_to_root(&mut self, root: &str, count: usize, bytes: usize) {
        for _ in 0..count {
            self.event(
                "Fixture.payload",
                json!({"value": "x".repeat(bytes)}),
                Some(root.into()),
            );
        }
    }

    fn broadcast(&mut self, method: &str, params: Value, kind: Option<&str>) {
        let active: Vec<_> = self
            .discoveries
            .iter()
            .filter_map(|(session, filter)| {
                kind.is_none_or(|kind| selected_type(kind, filter))
                    .then_some(session.clone())
            })
            .collect();
        for session in active {
            self.event(method, params.clone(), session);
        }
    }

    fn native(&mut self, kind: &str, mut params: Value) {
        self.sequence += 1;
        params["epoch"] = self.epoch.clone().into();
        params["sequence"] = self.sequence.into();
        params["kind"] = kind.into();
        let bindings: Vec<_> = self
            .sessions
            .iter()
            .filter(|(_, session)| session.target == self.worker_id)
            .map(|(id, _)| id.clone())
            .collect();
        for session in bindings {
            self.event(
                "Runtime.bindingCalled",
                json!({
                    "name": "__okouBrowserEvent", "payload": params.to_string()
                }),
                Some(session),
            );
        }
    }

    fn event(&mut self, method: &str, params: Value, session: Channel) {
        self.send(json!({"method": method, "params": params}), session);
    }

    fn reply(&mut self, command: &Command, result: Value) {
        self.send(
            json!({"id": command.id, "result": result}),
            command.session_id.clone(),
        );
    }

    fn error(&mut self, command: &Command, code: i64, message: &str, data: Value) {
        let mut error = json!({"code": code, "message": message});
        if !data.is_null() {
            error["data"] = data;
        }
        self.send(
            json!({"id": command.id, "error": error}),
            command.session_id.clone(),
        );
    }

    fn send(&mut self, mut message: Value, session: Channel) {
        if let Some(session) = session {
            message["sessionId"] = session.into();
        }
        self.output
            .push_back(Message::Text(message.to_string().into()));
    }

    fn receive(&mut self, command: Command) {
        let target = command
            .session_id
            .as_ref()
            .and_then(|id| self.sessions.get(id))
            .map(|session| session.target.as_str())
            .unwrap_or("BROWSER");
        let call = Call {
            method: command.method.clone(),
            params: command.params.clone(),
            session: command.session_id.clone(),
            target: target.into(),
        };
        self.calls.push(call.clone());
        if let Some(held) = self.holds.values_mut().find(|hold| {
            hold.method == command.method
                && hold.command.is_none()
                && hold.selected.as_deref().is_none_or(|expected| {
                    expected == target
                        || command.params["targetId"] == expected
                        || command.params["sessionId"] == expected
                })
        }) {
            held.command = Some(command);
            let _ = held.observed.take().unwrap().send(call);
        } else {
            self.execute(command);
        }
    }

    fn attach(&mut self, target: &str, parent: Channel, automatic: bool, waiting: bool) -> String {
        if automatic
            && let Some((id, _)) = self.sessions.iter().find(|(_, session)| {
                session.automatic && session.target == target && session.parent == parent
            })
        {
            return id.clone();
        }
        let id = self.new_session(target, parent.clone(), automatic);
        let info = self.targets[target].info();
        self.event(
            "Target.attachedToTarget",
            json!({ "sessionId": id, "targetInfo": info, "waitingForDebugger": waiting }),
            parent,
        );
        if let Some((method, params)) = self.emit_after_attach.clone() {
            self.event(&method, params, Some(id.clone()));
        }
        id
    }

    fn new_session(&mut self, target: &str, parent: Channel, automatic: bool) -> String {
        self.next_session += 1;
        let id = format!("session-{}", self.next_session);
        self.sessions.insert(
            id.clone(),
            Session {
                target: target.into(),
                parent,
                automatic,
            },
        );
        id
    }

    fn execute(&mut self, command: Command) {
        let target = match command.session_id.as_ref() {
            None => "BROWSER".to_owned(),
            Some(id) => match self.sessions.get(id) {
                Some(session) => session.target.clone(),
                None => {
                    self.error(&command, -32001, "Native session not found", Value::Null);
                    return;
                }
            },
        };
        let params = &command.params;
        let target_id = params["targetId"].as_str().unwrap_or(&target);
        match command.method.as_str() {
            "Target.attachToBrowserTarget" => {
                let id = self.new_session("BROWSER", command.session_id.clone(), false);
                self.reply(&command, json!({"sessionId": id}));
            }
            "Target.attachToTarget" => {
                if params
                    .get("flatten")
                    .is_some_and(|value| !value.is_boolean())
                {
                    self.error(
                        &command,
                        -32602,
                        "Native invalid flatten parameter",
                        Value::Null,
                    );
                } else if !self.targets.contains_key(target_id) {
                    self.error(&command, -32000, "No target with given id", Value::Null);
                } else {
                    let id = self.attach(target_id, command.session_id.clone(), false, false);
                    self.reply(&command, json!({"sessionId": id}));
                }
            }
            "Target.detachFromTarget" => {
                let id = params["sessionId"].as_str().unwrap();
                if std::mem::take(&mut self.reject_detach) {
                    self.error(&command, -32000, "Native detach unavailable", Value::Null);
                } else if self.sessions.contains_key(id) {
                    self.detach(id);
                    self.reply(&command, json!({}));
                } else {
                    self.error(&command, -32602, "No session with given id", Value::Null);
                }
            }
            "Target.getTargets" => {
                let targets: Vec<_> = self
                    .targets
                    .values()
                    .filter(|target| selected_type(&target.kind, &params["filter"]))
                    .map(Target::info)
                    .collect();
                self.reply(
                    &command,
                    json!({"targetInfos": targets, "extra": "native-result-field"}),
                );
            }
            "Target.getTargetInfo" => {
                if let Some(target) = self.targets.get(target_id) {
                    self.reply(&command, json!({"targetInfo": target.info()}));
                } else {
                    self.error(&command, -32000, "No target with given id", Value::Null);
                }
            }
            "Target.setDiscoverTargets" => self.discover(&command),
            "Target.setAutoAttach" => self.automatic(&command, &target),
            "Target.autoAttachRelated" => self.related(&command, target_id),
            "Browser.getWindowForTarget" => {
                if let Some(target) = self
                    .targets
                    .get(target_id)
                    .filter(|target| target.window >= 0)
                {
                    self.reply(&command, json!({"windowId": target.window, "bounds": {}}));
                } else {
                    self.error(
                        &command,
                        -32000,
                        "No browser window for target",
                        Value::Null,
                    );
                }
            }
            "Browser.getWindowBounds" => {
                let window = params["windowId"].as_i64().unwrap();
                self.reply(&command, json!({"bounds": self.bounds[&window]}));
            }
            "Browser.setContentsSize" => {
                self.bounds.insert(
                    params["windowId"].as_i64().unwrap(),
                    json!({"width": params["width"], "height": params["height"]}),
                );
                self.reply(&command, json!({}));
            }
            "Target.createTarget" => {
                self.next_page += 1;
                let id = format!("new-{}", self.next_page);
                self.put(
                    &id,
                    "page",
                    params["url"].as_str().unwrap(),
                    1,
                    self.next_page,
                    None,
                );
                self.reply(&command, json!({"targetId": id}));
            }
            "Target.closeTarget" | "Page.close" => {
                if self
                    .targets
                    .get(target_id)
                    .is_some_and(|target| target.kind == "iframe")
                {
                    self.error(
                        &command,
                        -32000,
                        "Command can only be executed on top-level targets",
                        Value::Null,
                    );
                } else if command.method == "Page.close"
                    && self
                        .targets
                        .get(target_id)
                        .is_none_or(|target| target.kind != "page")
                {
                    self.error(&command, -32601, "Page.close is unavailable", Value::Null);
                } else if self.targets.contains_key(target_id) {
                    if !self.defer_close.contains(target_id) {
                        self.remove(target_id);
                    }
                    self.reply(
                        &command,
                        if command.method == "Page.close" {
                            json!({})
                        } else {
                            json!({"success": true})
                        },
                    );
                } else {
                    self.error(&command, -32000, "No target with given id", Value::Null);
                }
            }
            "Page.navigate" => {
                self.set_url(&target, params["url"].as_str().unwrap());
                self.reply(&command, json!({"frameId": target}));
            }
            "ServiceWorker.enable" => {
                let session = command.session_id.clone().unwrap();
                self.readiness.insert(session.clone());
                self.readiness_event(&session, self.ready);
                self.reply(&command, json!({}));
            }
            "Extensions.triggerAction" => {
                if let Some(target_id) = params["targetId"].as_str()
                    && !self.targets.contains_key(target_id)
                {
                    self.error(&command, -32000, "No target with given id", Value::Null);
                    return;
                }
                if self.wake {
                    if !self.targets.contains_key(&self.worker_id) {
                        let id = self.worker_id.clone();
                        let url = format!("chrome-extension://{RUNTIME_ID}/background.js");
                        self.put(&id, "service_worker", &url, -1, -1, None);
                    }
                    self.set_worker_running(true);
                }
                self.reply(&command, json!({}));
            }
            "Runtime.evaluate" => self.evaluate(&command, &target),
            "Future.echo" => self.reply(&command, json!({"opaque": params})),
            "Future.error" => self.error(
                &command,
                -32601,
                "Native error remains unchanged",
                json!({"original": true}),
            ),
            _ => self.reply(&command, json!({})),
        }
    }

    fn discover(&mut self, command: &Command) {
        let filter = &command.params["filter"];
        if command.params["discover"] == true {
            self.discoveries
                .insert(command.session_id.clone(), filter.clone());
            let targets: Vec<_> = self
                .targets
                .values()
                .filter(|target| selected_type(&target.kind, filter))
                .map(Target::info)
                .collect();
            for target in targets {
                self.event(
                    "Target.targetCreated",
                    json!({"targetInfo": target}),
                    command.session_id.clone(),
                );
            }
        } else {
            self.discoveries.remove(&command.session_id);
        }
        self.reply(command, json!({}));
    }

    fn automatic(&mut self, command: &Command, target: &str) {
        let params = &command.params;
        let filter = &params["filter"];
        if !params["autoAttach"].is_boolean()
            || !params["waitForDebuggerOnStart"].is_boolean()
            || params
                .get("flatten")
                .is_some_and(|value| !value.is_boolean())
            || !valid_filter(filter)
        {
            self.error(
                command,
                -32602,
                "Native invalid auto-attach parameters",
                Value::Null,
            );
        } else if params["autoAttach"] == false
            && filter.as_array().is_some_and(|filter| !filter.is_empty())
        {
            self.error(
                command,
                -32602,
                "Native filter when disabling auto-attach",
                Value::Null,
            );
        } else if target == "BROWSER"
            && selected_type("tab", filter)
            && selected_type("page", filter)
        {
            self.error(
                command,
                -32602,
                "Native incompatible tab/page filter",
                Value::Null,
            );
        } else if params["autoAttach"] == false {
            let ids: Vec<_> = self
                .sessions
                .iter()
                .filter(|(_, session)| session.automatic && session.parent == command.session_id)
                .map(|(id, _)| id.clone())
                .collect();
            for id in ids {
                self.detach(&id);
            }
            self.related.remove(&command.session_id);
            self.reply(command, json!({}));
        } else if target == "BROWSER" {
            self.error(
                command,
                -32000,
                "Global auto-attach is unavailable",
                Value::Null,
            );
        } else {
            let child = format!("IFRAME-{target}");
            if self.targets.contains_key(&child) && selected_type("iframe", filter) {
                self.attach(&child, command.session_id.clone(), true, false);
            }
            self.reply(command, json!({}));
        }
    }

    fn related(&mut self, command: &Command, target_id: &str) {
        let params = &command.params;
        if !params["waitForDebuggerOnStart"].is_boolean() || !valid_filter(&params["filter"]) {
            self.error(
                command,
                -32602,
                "Native invalid related parameters",
                Value::Null,
            );
            return;
        }
        if std::mem::take(&mut self.reject_related) {
            self.error(
                command,
                -32000,
                "Native related selection unavailable",
                json!({"original": true}),
            );
            return;
        }
        let handler = self.related.entry(command.session_id.clone()).or_default();
        let wait = params["waitForDebuggerOnStart"] == true;
        let added = handler.roots.insert(target_id.into(), wait).is_none();
        handler.filter = params["filter"].clone();
        if let Some(root) = self.targets.get(target_id).cloned() {
            if selected_type(&root.kind, &params["filter"]) {
                self.attach(target_id, command.session_id.clone(), true, false);
            }
            if added {
                let children: Vec<_> = self
                    .targets
                    .values()
                    .filter(|child| {
                        child.id != root.id
                            && (child.parent.as_deref() == Some(&root.id)
                                || child.id == format!("IFRAME-{target_id}")
                                || (root.kind == "tab"
                                    && child.kind == "page"
                                    && child.tab == root.tab))
                            && selected_type(&child.kind, &params["filter"])
                    })
                    .map(|child| child.id.clone())
                    .collect();
                for child in children {
                    self.attach(&child, command.session_id.clone(), true, wait);
                }
            }
        }
        self.reply(command, json!({}));
    }

    pub fn set_worker_running(&mut self, running: bool) {
        self.ready = running;
        for session in self.readiness.clone() {
            self.readiness_event(&session, running);
        }
    }

    fn readiness_event(&mut self, session: &str, ready: bool) {
        let mut version = json!({
            "scriptURL": format!("chrome-extension://{RUNTIME_ID}/background.js"),
            "versionId": "1",
            "runningStatus": if ready {"running"} else {"stopped"},
        });
        if ready {
            version["targetId"] = json!(self.worker_id);
        }
        self.event("ServiceWorker.workerVersionUpdated", json!({"versions":[
            {"scriptURL": "chrome-extension://different/runtime.js", "runningStatus": "running", "targetId": "FOREIGN-WORKER"},
            version
        ]}), Some(session.into()));
    }

    fn evaluate(&mut self, command: &Command, target: &str) {
        let expression = &command.params["expression"];
        let request = expression.as_str().and_then(|expression| {
            expression
                .strip_prefix("globalThis.__okouBrowser?.invoke(")?
                .strip_suffix(')')
        });
        let Some(request) = request.filter(|_| target == self.worker_id) else {
            self.reply(
                command,
                json!({"result": {"type": "string", "value": expression}}),
            );
            return;
        };
        let request: Value = serde_json::from_str(request).unwrap();
        if self.bridge_missing && request["method"].as_str() == Some("hello") {
            self.reply(command, json!({"result": {"type": "undefined"}}));
            return;
        }
        let value = match request["method"].as_str().unwrap() {
            "hello" => {
                for _ in 0..self.bootstrap_events {
                    self.native("fixture-event", json!({}));
                }
                json!({"protocol": 1, "capabilities": ["windows", "tabs", "events"]})
            }
            "getWindow" => {
                let id = request["windowId"].as_i64().unwrap();
                let tabs: Vec<_> = self
                    .targets
                    .values()
                    .filter(|target| target.window == id && target.kind == "page")
                    .map(Target::tab)
                    .collect();
                if tabs.is_empty() {
                    Value::Null
                } else {
                    json!({"id": id, "tabs": tabs})
                }
            }
            "moveTabs" => {
                let tab = request["tabIds"][0].as_i64().unwrap();
                let id = self
                    .targets
                    .values()
                    .find(|target| target.kind == "page" && target.tab == tab)
                    .unwrap()
                    .id
                    .clone();
                self.move_page(&id, request["windowId"].as_i64().unwrap());
                json!([self.targets[&id].tab()])
            }
            other => panic!("Unexpected extension command {other}"),
        };
        self.reply(
            command,
            json!({"result": {"type": "object", "value": {
                "ok": true, "epoch": self.epoch, "startedSequence": self.sequence,
                "sequence": self.sequence + u64::from(self.reply_ahead), "value": value
            }}}),
        );
    }
}

fn selected_type(kind: &str, filter: &Value) -> bool {
    let Some(filter) = filter.as_array() else {
        return !matches!(kind, "tab" | "browser");
    };
    filter
        .iter()
        .find(|entry| entry.get("type").is_none_or(|value| value == kind))
        .is_some_and(|entry| entry["exclude"] != true)
}

fn valid_filter(filter: &Value) -> bool {
    filter.is_null()
        || filter.as_array().is_some_and(|entries| {
            entries.iter().all(|entry| {
                entry.is_object()
                    && entry.get("type").is_none_or(Value::is_string)
                    && entry.get("exclude").is_none_or(Value::is_boolean)
            })
        })
}
