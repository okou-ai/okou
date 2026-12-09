use std::collections::{HashMap, HashSet, VecDeque};
use std::future::Future;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use futures_util::future::{BoxFuture, Shared};
use futures_util::{FutureExt, StreamExt, stream};
use serde_json::{Value, json};
use tokio::sync::watch;
use uuid::Uuid;

use crate::extension::{ExtensionClient, NativeEvent, NativeWindow};
use crate::policy::is_chrome_extension_url;
use crate::proxy::Lifecycle;
use crate::wire::ControlWire;
use crate::{
    BrowserPolicy, Object, PolicyDecision, ProtocolError, ProxyExitReason, TargetInfo, text_field,
};

const CREATION_PREFIX: &str = "about:blank#okou-cdp-create-";
const MAX_DESTROYED_TARGETS: usize = 4096;
type Membership = Shared<BoxFuture<'static, Result<Option<i64>, ProtocolError>>>;

#[derive(Default)]
struct Inventory {
    targets: HashMap<String, TargetInfo>,
    destroyed: HashSet<String>,
    destroyed_order: VecDeque<String>,
    membership: HashMap<String, (u64, Membership)>,
    next_probe: u64,
    admitted: HashSet<String>,
    descendants: HashMap<String, Vec<String>>,
    creating: HashSet<String>,
    preparing: HashSet<i64>,
    created: HashMap<String, String>,
    closing: HashMap<String, usize>,
    // Ownership changes invalidate any membership observation in flight.
    ownership: u64,
}

pub(crate) struct WindowScope {
    wire: ControlWire,
    native: OnceLock<Arc<ExtensionClient>>,
    lifecycle: Arc<Lifecycle>,
    pub(crate) window_id: i64,
    pub(crate) policy: Arc<dyn BrowserPolicy>,
    inventory: Mutex<Inventory>,
    updates: watch::Sender<u64>,
    // Only tab closes synchronize here. Inventory and input remain independent.
    close_queue: tokio::sync::Mutex<()>,
}

impl WindowScope {
    pub(crate) fn new(
        wire: ControlWire,
        lifecycle: Arc<Lifecycle>,
        window_id: i64,
        policy: Arc<dyn BrowserPolicy>,
    ) -> Arc<Self> {
        let scope = Arc::new(Self {
            wire,
            native: OnceLock::new(),
            lifecycle,
            window_id,
            policy,
            inventory: Mutex::new(Inventory::default()),
            updates: watch::channel(0).0,
            close_queue: tokio::sync::Mutex::new(()),
        });
        let observer = Arc::downgrade(&scope);
        scope.wire.observe(Arc::new(move |event| {
            if let Some(scope) = observer.upgrade() {
                scope.event(event);
            }
        }));
        scope
    }

    pub(crate) async fn start(
        self: &Arc<Self>,
        native: Arc<ExtensionClient>,
    ) -> Result<(), ProtocolError> {
        self.native
            .set(native)
            .map_err(|_| ProtocolError::unconfirmed())?;
        self.window(self.window_id, false).await?;
        self.wire
            .request(
                "Target.setDiscoverTargets",
                json!({"discover": true, "filter":[{}]}),
                None,
            )
            .await?;
        let scope = Arc::downgrade(self);
        self.wire
            .checked_request(
                "Target.getTargets",
                json!({"filter":[{}]}),
                None,
                Some(Box::new(move |reply| {
                    let targets = target_inventory(reply?)?;
                    let scope = scope.upgrade().ok_or_else(ProtocolError::unconfirmed)?;
                    let mut inventory = scope.lock();
                    for info in targets {
                        if !inventory.destroyed.contains(info.target_id()) {
                            inventory.targets.insert(info.target_id().into(), info);
                        }
                    }
                    scope.updated();
                    Ok(Value::Null)
                })),
            )
            .await?;
        self.refresh().await?;
        self.first_page().await?;
        // Continue membership probes eagerly even if no peer is subscribed.
        // Ordinary session input can use the observations without its own RPC.
        let mut updates = self.subscribe();
        let scope = Arc::clone(self);
        self.lifecycle.spawn(async move {
            while updates.changed().await.is_ok() {
                if scope.refresh().await.is_err() {
                    scope
                        .lifecycle
                        .stop(ProxyExitReason::WindowRefreshFailed.into());
                    return;
                }
            }
        });
        Ok(())
    }

    fn lock(&self) -> MutexGuard<'_, Inventory> {
        self.inventory
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub(crate) fn subscribe(&self) -> watch::Receiver<u64> {
        self.updates.subscribe()
    }

    pub(crate) fn revision(&self) -> u64 {
        *self.updates.borrow()
    }

    pub(crate) fn ownership(&self) -> u64 {
        self.lock().ownership
    }

    pub(crate) fn updated(&self) {
        self.updates.send_modify(|revision| *revision += 1);
    }

    fn event(&self, message: &Object) {
        // Only our own root subscription is authoritative for the inventory.
        if message.contains_key("sessionId") {
            return;
        }
        let Some(params) = message.get("params").and_then(Value::as_object) else {
            return;
        };
        match text_field(message, "method") {
            Some("Target.targetCreated") => {
                if let Some(info) = params
                    .get("targetInfo")
                    .cloned()
                    .and_then(TargetInfo::parse)
                {
                    self.observe_target(info, true);
                }
            }
            Some("Target.targetInfoChanged") => {
                if let Some(info) = params
                    .get("targetInfo")
                    .cloned()
                    .and_then(TargetInfo::parse)
                {
                    self.observe_target(info, false);
                }
            }
            Some("Target.targetDestroyed") => {
                if let Some(id) = text_field(params, "targetId") {
                    self.forget(id);
                }
            }
            _ => {}
        }
    }

    pub(crate) fn native_event(&self, event: &NativeEvent) {
        if event.kind == "window-removed" && event.window_id == Some(self.window_id) {
            self.lifecycle.stop(ProxyExitReason::WindowRemoved.into());
        } else if matches!(
            event.kind.as_str(),
            "tab-attached" | "tab-detached" | "tab-removed" | "tab-replaced"
        ) && (event.window_id == Some(self.window_id)
            || event.old_window_id == Some(self.window_id)
            || event.kind == "tab-replaced")
        {
            let mut inventory = self.lock();
            inventory.ownership += 1;
            inventory.membership.clear();
            inventory.admitted.clear();
            self.updated();
        }
    }

    fn observe_target(&self, info: TargetInfo, created: bool) {
        let mut inventory = self.lock();
        let id = info.target_id().to_owned();
        if created {
            if inventory.destroyed.remove(&id) {
                inventory.destroyed_order.retain(|old| old != &id);
            }
        } else if inventory.destroyed.contains(&id) {
            return;
        }
        if inventory.targets.get(&id) != Some(&info) {
            if inventory.targets.get(&id).is_some_and(|prior| {
                prior.target_type() != info.target_type()
                    || prior.browser_context_id() != info.browser_context_id()
            }) {
                inventory.membership.remove(&id);
                inventory.admitted.remove(&id);
                inventory.ownership += 1;
            }
            inventory.targets.insert(id, info);
            self.updated();
        }
    }

    fn forget(&self, id: &str) {
        let mut inventory = self.lock();
        let known = forget_target(&mut inventory, id);
        record_destroyed(&mut inventory, id);
        if known {
            self.updated();
        }
    }

    pub(crate) fn target(&self, id: &str) -> Option<TargetInfo> {
        self.lock().targets.get(id).cloned()
    }

    pub(crate) fn targets(&self) -> Vec<TargetInfo> {
        self.lock().targets.values().cloned().collect()
    }

    fn eligible(&self, inventory: &Inventory, info: &TargetInfo) -> bool {
        let id = info.target_id();
        let url = info.url().unwrap_or_default();
        !self.lifecycle.cancel.is_cancelled()
            && !inventory.creating.contains(id)
            && !is_chrome_extension_url(url)
            && (info.target_type() != "service_worker" || !url.is_empty())
            && (!url.starts_with(CREATION_PREFIX) || inventory.created.contains_key(id))
            && self.policy.allow_target(info) == PolicyDecision::Allow
    }

    fn admitted(&self, inventory: &Inventory, id: &str) -> bool {
        let mut pending = vec![id];
        let mut visited = HashSet::new();
        while let Some(id) = pending.pop() {
            if !visited.insert(id) {
                continue;
            }
            let Some(info) = inventory.targets.get(id) else {
                return false;
            };
            if !self.eligible(inventory, info) {
                return false;
            }
            if inventory.admitted.contains(id) || is_global(info.target_type()) {
                continue;
            }
            let Some(parents) = inventory.descendants.get(id) else {
                return false;
            };
            pending.extend(parents.iter().map(String::as_str));
        }
        true
    }

    pub(crate) fn admits(&self, id: &str) -> bool {
        self.admitted(&self.lock(), id)
    }

    pub(crate) fn inherit(&self, info: &TargetInfo, parents: Vec<String>) {
        let mut inventory = self.lock();
        let id = info.target_id();
        if inventory.destroyed.contains(id) {
            return;
        }
        inventory
            .targets
            .entry(id.into())
            .or_insert_with(|| info.clone());
        let Some(current) = inventory.targets.get(id) else {
            return;
        };
        if parents.is_empty()
            || is_physical(current.target_type())
            || !self.eligible(&inventory, current)
            || parents
                .iter()
                .any(|parent| !self.admitted(&inventory, parent))
        {
            return;
        }
        if self.admitted(&inventory, id)
            && inventory
                .descendants
                .get(id)
                .is_some_and(|prior| prior.iter().all(|parent| parents.contains(parent)))
        {
            return;
        }
        let mut remaining: Vec<&str> = parents.iter().map(String::as_str).collect();
        let mut visited = HashSet::new();
        while let Some(parent) = remaining.pop() {
            if parent == id {
                return;
            }
            if visited.insert(parent)
                && let Some(ancestors) = inventory.descendants.get(parent)
            {
                remaining.extend(ancestors.iter().map(String::as_str));
            }
        }
        inventory.descendants.insert(id.into(), parents);
        self.updated();
    }

    /// Native discovery has priority over a snapshot or attach reply
    /// that may have been queued before a URL or ownership change.
    pub(crate) async fn contains(
        self: &Arc<Self>,
        info: TargetInfo,
    ) -> Result<bool, ProtocolError> {
        let id = info.target_id().to_owned();
        {
            let mut inventory = self.lock();
            if inventory.destroyed.contains(&id) {
                return Ok(false);
            }
            inventory.targets.entry(id.clone()).or_insert(info);
        }
        self.allows(&id).await
    }

    pub(crate) async fn allows(self: &Arc<Self>, id: &str) -> Result<bool, ProtocolError> {
        loop {
            let (owner, physical_targets, openers) = {
                let inventory = self.lock();
                if self.admitted(&inventory, id) {
                    return Ok(true);
                }
                let owner = inventory.ownership;
                let mut stack = vec![id.to_owned()];
                let mut visited = HashSet::new();
                let mut physical_targets = Vec::new();
                let mut openers = Vec::new();
                let mut viable = true;
                while let Some(current) = stack.pop() {
                    if !visited.insert(current.clone()) {
                        continue;
                    }
                    let Some(info) = inventory.targets.get(&current) else {
                        viable = false;
                        break;
                    };
                    if !self.eligible(&inventory, info) {
                        viable = false;
                        break;
                    }
                    if inventory.admitted.contains(&current) || is_global(info.target_type()) {
                        continue;
                    }
                    if is_physical(info.target_type()) {
                        physical_targets.push(current);
                        continue;
                    }
                    if let Some(parents) = inventory.descendants.get(&current) {
                        stack.extend(parents.iter().cloned());
                    } else if let Some(opener) = info.opener_id() {
                        openers.push((info.clone(), opener.to_owned()));
                        stack.push(opener.to_owned());
                    } else {
                        viable = false;
                        break;
                    }
                }
                if !viable {
                    return Ok(false);
                }
                (owner, physical_targets, openers)
            };

            for target_id in physical_targets {
                if !self.allows_physical(&target_id).await? {
                    return Ok(false);
                }
            }
            for (info, opener) in openers.into_iter().rev() {
                self.inherit(&info, vec![opener]);
            }
            let inventory = self.lock();
            if self.admitted(&inventory, id) {
                return Ok(true);
            }
            if inventory.ownership == owner {
                return Ok(false);
            }
        }
    }

    async fn allows_physical(self: &Arc<Self>, id: &str) -> Result<bool, ProtocolError> {
        loop {
            let (owner, probe, membership) = {
                let mut inventory = self.lock();
                let Some(info) = inventory.targets.get(id) else {
                    return Ok(false);
                };
                if !self.eligible(&inventory, info) {
                    return Ok(false);
                }
                if self.admitted(&inventory, id) {
                    return Ok(true);
                }
                if !is_physical(info.target_type()) {
                    return Ok(false);
                }
                let owner = inventory.ownership;
                let (probe, pending) = if let Some((probe, pending)) = inventory.membership.get(id)
                {
                    (*probe, pending.clone())
                } else {
                    inventory.next_probe += 1;
                    let probe = inventory.next_probe;
                    let wire = self.wire.clone();
                    let target_id = id.to_owned();
                    let pending = async move { location(&wire, &target_id).await }
                        .boxed()
                        .shared();
                    inventory
                        .membership
                        .insert(id.into(), (probe, pending.clone()));
                    (probe, pending)
                };
                (owner, probe, pending)
            };
            let location = membership.await;
            let mut inventory = self.lock();
            if inventory.ownership != owner {
                continue;
            }
            if !inventory.targets.contains_key(id) {
                return Ok(false);
            }
            let same_probe = inventory
                .membership
                .get(id)
                .is_some_and(|(current, _)| *current == probe);
            match location {
                Err(error) => {
                    if same_probe {
                        inventory.membership.remove(id);
                    }
                    return Err(error);
                }
                Ok(_) if !same_probe => continue,
                Ok(Some(window)) if window == self.window_id => {
                    inventory.admitted.insert(id.into());
                }
                Ok(None) => {
                    let known = forget_target(&mut inventory, id);
                    record_destroyed(&mut inventory, id);
                    if known {
                        self.updated();
                    }
                    return Ok(false);
                }
                Ok(Some(_)) => {}
            }
            return Ok(self.admitted(&inventory, id));
        }
    }

    async fn list_targets(&self) -> Result<Vec<TargetInfo>, ProtocolError> {
        target_inventory(
            self.wire
                .request("Target.getTargets", json!({"filter":[{}]}), None)
                .await?,
        )
    }

    async fn refresh(self: &Arc<Self>) -> Result<(), ProtocolError> {
        let targets = self
            .targets()
            .into_iter()
            .filter(|target| target.target_type() != "tab");
        let mut requests = stream::iter(targets)
            .map(|info| async move { self.allows(info.target_id()).await })
            .buffer_unordered(16);
        while let Some(result) = requests.next().await {
            result?;
        }
        Ok(())
    }

    pub(crate) fn public_target(&self, id: &str) -> Option<TargetInfo> {
        let inventory = self.lock();
        if !self.admitted(&inventory, id) {
            return None;
        }
        let info = inventory.targets.get(id)?.clone();
        if info
            .url()
            .is_some_and(|url| url.starts_with(CREATION_PREFIX))
            && let Some(url) = inventory.created.get(info.target_id())
        {
            return Some(info.with_masked_url(url));
        }
        Some(info)
    }

    pub(crate) async fn first_page(self: &Arc<Self>) -> Result<TargetInfo, ProtocolError> {
        for info in self.targets() {
            if info.target_type() == "page"
                && self.allows(info.target_id()).await?
                && let Some(current) = self.target(info.target_id())
            {
                return Ok(current);
            }
        }
        Err(ProtocolError::unavailable_target())
    }

    async fn window(&self, id: i64, populate: bool) -> Result<NativeWindow, ProtocolError> {
        self.native
            .get()
            .ok_or_else(ProtocolError::unconfirmed)?
            .window(id, populate)
            .await?
            .filter(|window| window.id == id)
            .ok_or_else(ProtocolError::unconfirmed)
    }

    pub(crate) async fn create(
        self: &Arc<Self>,
        mut params: Object,
    ) -> Result<Value, ProtocolError> {
        if params.get("newWindow").and_then(Value::as_bool) == Some(true) {
            return Err(ProtocolError::scoped(
                "Creating a new Browser window is not allowed; create a tab in this chat instead",
            ));
        }
        if params.get("hidden").and_then(Value::as_bool) == Some(true) {
            return Err(ProtocolError::scoped(
                "Hidden targets are not supported in this chat; create a visible tab instead",
            ));
        }
        if let Some(context) = params.get("browserContextId")
            && (context.as_str().is_none()
                || context.as_str() != self.first_page().await?.browser_context_id())
        {
            return Err(ProtocolError::scoped(
                "Creating a target in another browser context is not allowed; use this chat's browser context",
            ));
        }
        let url = match params.get("url").and_then(Value::as_str) {
            Some("") => "about:blank".to_owned(),
            Some(url) if !is_chrome_extension_url(url) => url.to_owned(),
            Some(_) => return Err(ProtocolError::unavailable_target()),
            None => {
                return Err(ProtocolError {
                    code: -32602,
                    message: "Invalid parameters".into(),
                    data: None,
                });
            }
        };
        let marker = format!("{CREATION_PREFIX}{}", Uuid::new_v4());
        params.insert("url".into(), marker.clone().into());
        // The window owns the creation receipt and any rollback even when
        // the originating peer disconnects before the provider replies.
        let result = self
            .wire
            .request("Target.createTarget", Value::Object(params), None)
            .await?;
        let Some(created) = result.get("targetId").and_then(Value::as_str) else {
            self.lifecycle
                .stop(ProxyExitReason::WindowCleanupFailed.into());
            return Err(ProtocolError::unconfirmed());
        };
        let mut creation = Creation {
            ids: vec![created.into()],
            tab: None,
        };
        self.lock().creating.insert(created.into());
        let placed = self
            .finish_creation(created, &marker, &url, &mut creation)
            .await;
        if placed.is_err() {
            self.reserve_close(created);
            let reply = self
                .wire
                .request("Target.closeTarget", json!({"targetId": created}), None)
                .await;
            if !matches!(reply, Ok(value) if value.get("success").and_then(Value::as_bool) == Some(true))
            {
                self.lifecycle
                    .stop(ProxyExitReason::WindowCleanupFailed.into());
            }
        }
        let mut inventory = self.lock();
        if let Some(tab) = creation.tab {
            inventory.preparing.remove(&tab);
        }
        if placed.is_ok() {
            for id in creation.ids {
                inventory.creating.remove(&id);
            }
        }
        self.updated();
        placed.map(|()| result)
    }

    async fn finish_creation(
        self: &Arc<Self>,
        created: &str,
        marker: &str,
        url: &str,
        creation: &mut Creation,
    ) -> Result<(), ProtocolError> {
        let targets = self.list_targets().await?;
        let mut matches = targets
            .iter()
            .filter(|target| target.target_type() == "page" && target.url() == Some(marker));
        let page = matches
            .next()
            .filter(|_| matches.next().is_none())
            .ok_or_else(ProtocolError::unconfirmed)?;
        creation.ids.push(page.target_id().into());
        self.lock().creating.insert(page.target_id().into());

        let location = location(&self.wire, created)
            .await?
            .ok_or_else(ProtocolError::unconfirmed)?;
        let native = self.window(location, true).await?;
        let mut tabs = native.tabs.into_iter().filter(|tab| {
            tab.url.as_deref() == Some(marker) || tab.pending_url.as_deref() == Some(marker)
        });
        let tab = tabs
            .next()
            .filter(|_| tabs.next().is_none())
            .ok_or_else(ProtocolError::unconfirmed)?;
        self.lock().preparing.insert(tab.id);
        creation.tab = Some(tab.id);
        if tab.window_id != self.window_id {
            self.native
                .get()
                .ok_or_else(ProtocolError::unconfirmed)?
                .move_tab(tab.id, self.window_id)
                .await?;
        }
        self.navigate_created(page.target_id(), url).await?;
        // The membership receipt must agree with the native move before
        // exposing either the page or its tab target to any downstream peer.
        loop {
            let confirmed = self.confirm_window(created).await?;
            let page_confirmed = if created != page.target_id() {
                self.confirm_window(page.target_id()).await?
            } else {
                confirmed
            };
            if page_confirmed != confirmed {
                continue;
            }
            let mut inventory = self.lock();
            if inventory.ownership != confirmed {
                continue;
            }
            let mut resolved = Vec::new();
            for observed in [
                Some(page),
                targets.iter().find(|target| target.target_id() == created),
            ]
            .into_iter()
            .flatten()
            {
                let id = observed.target_id().to_owned();
                let public = inventory.targets.get(&id).unwrap_or(observed);
                let public = if public.url() == Some(marker) {
                    public.with_masked_url(url)
                } else {
                    public.clone()
                };
                if self.policy.allow_target(&public) != PolicyDecision::Allow
                    || public.url().is_some_and(is_chrome_extension_url)
                {
                    return Err(ProtocolError::unavailable_target());
                }
                resolved.push((id, public));
            }
            for (id, public) in resolved {
                inventory.targets.insert(id.clone(), public);
                inventory.membership.remove(&id);
                inventory.created.insert(id.clone(), url.into());
                inventory.admitted.insert(id);
            }
            return Ok(());
        }
    }

    async fn navigate_created(&self, id: &str, url: &str) -> Result<(), ProtocolError> {
        let result = self
            .wire
            .request(
                "Target.attachToTarget",
                json!({ "targetId": id, "flatten": true }),
                None,
            )
            .await?;
        let session = result
            .get("sessionId")
            .and_then(Value::as_str)
            .ok_or_else(ProtocolError::unconfirmed)?;
        let navigation = self
            .wire
            .request("Page.navigate", json!({"url": url}), Some(session))
            .await;
        self.wire
            .request(
                "Target.detachFromTarget",
                json!({"sessionId": session}),
                None,
            )
            .await?;
        navigation.map(|_| ())
    }

    async fn confirm_window(&self, id: &str) -> Result<u64, ProtocolError> {
        loop {
            let ownership = self.lock().ownership;
            let current = location(&self.wire, id).await?;
            if ownership != self.lock().ownership {
                continue;
            }
            return if current == Some(self.window_id) {
                Ok(ownership)
            } else {
                Err(ProtocolError::unavailable_target())
            };
        }
    }

    fn reserve_close(&self, id: &str) {
        *self.lock().closing.entry(id.into()).or_default() += 1;
    }

    fn release_close(&self, id: &str) {
        let mut inventory = self.lock();
        if let Some(count) = inventory.closing.get_mut(id) {
            *count -= 1;
            if *count == 0 {
                inventory.closing.remove(id);
            }
        }
    }

    pub(crate) async fn close_target<F, Fut>(
        self: &Arc<Self>,
        id: &str,
        mut invoke: F,
    ) -> Result<Value, ProtocolError>
    where
        F: FnMut(u64, Arc<AtomicBool>, Arc<AtomicBool>) -> Fut,
        Fut: Future<Output = Result<Value, ProtocolError>>,
    {
        self.reserve_close(id);
        let _owner = self.close_queue.lock().await;
        for attempt in 0..5u8 {
            let ownership = match self.ensure_survivor(id).await {
                Ok(ownership) => ownership,
                Err(error) => {
                    self.release_close(id);
                    return Err(error);
                }
            };
            match self.allows(id).await {
                Ok(true) => {}
                Ok(false) => {
                    self.release_close(id);
                    return Err(ProtocolError::unavailable_target());
                }
                Err(error) => {
                    self.release_close(id);
                    return Err(error);
                }
            }
            if self.ownership() != ownership {
                continue;
            }
            let dispatched = Arc::new(AtomicBool::new(false));
            let retry = Arc::new(AtomicBool::new(false));
            let result = invoke(ownership, Arc::clone(&dispatched), Arc::clone(&retry)).await;
            if result.is_err()
                && !dispatched.load(Ordering::Acquire)
                && retry.load(Ordering::Acquire)
                && attempt < 4
            {
                continue;
            }
            // A dispatched receipt or an unconfirmed command can still result in
            // a native close. Release only when the close never left the proxy or
            // Chromium explicitly rejected it with success: false.
            if (result.is_err() && !dispatched.load(Ordering::Acquire))
                || matches!(&result, Ok(value) if value.get("success").and_then(Value::as_bool) == Some(false))
            {
                self.release_close(id);
            }
            return result;
        }
        self.release_close(id);
        Err(ProtocolError::unconfirmed())
    }

    async fn ensure_survivor(self: &Arc<Self>, id: &str) -> Result<u64, ProtocolError> {
        self.confirm_window(id).await?;
        loop {
            let (ownership, closing) = {
                let inventory = self.lock();
                (inventory.ownership, inventory.closing.len())
            };
            let window = self.window(self.window_id, true).await?;
            let needs_replacement = {
                let inventory = self.lock();
                if inventory.ownership != ownership {
                    continue;
                }
                if window.tabs.is_empty() {
                    return Err(ProtocolError::unconfirmed());
                }
                let usable = window
                    .tabs
                    .iter()
                    .filter(|tab| {
                        let urls = [tab.url.as_deref(), tab.pending_url.as_deref()];
                        !inventory.preparing.contains(&tab.id)
                            && urls.iter().flatten().any(|url| !url.is_empty())
                            && urls.iter().flatten().all(|url| {
                                !url.starts_with(CREATION_PREFIX) && !is_chrome_extension_url(url)
                            })
                    })
                    .count();
                usable <= closing.max(inventory.closing.len())
            };
            let verified_ownership = if needs_replacement {
                let params = Object::from_iter([
                    ("url".into(), "about:blank".into()),
                    ("background".into(), true.into()),
                ]);
                self.create(params).await?;
                self.ownership()
            } else {
                ownership
            };
            let confirmed = self.confirm_window(id).await?;
            if confirmed == verified_ownership {
                return Ok(confirmed);
            }
        }
    }
}

struct Creation {
    ids: Vec<String>,
    tab: Option<i64>,
}

fn record_destroyed(inventory: &mut Inventory, id: &str) {
    if inventory.destroyed.insert(id.into()) {
        inventory.destroyed_order.push_back(id.into());
        while inventory.destroyed.len() > MAX_DESTROYED_TARGETS {
            if let Some(oldest) = inventory.destroyed_order.pop_front() {
                inventory.destroyed.remove(&oldest);
            } else {
                break;
            }
        }
    }
}

fn forget_target(inventory: &mut Inventory, id: &str) -> bool {
    let known = inventory.targets.remove(id).is_some();
    inventory.membership.remove(id);
    inventory.admitted.remove(id);
    inventory.descendants.remove(id);
    // A second target reusing the same ID cannot inherit the old proof.
    inventory
        .descendants
        .retain(|_, parents| !parents.iter().any(|parent| parent == id));
    inventory.created.remove(id);
    inventory.creating.remove(id);
    inventory.closing.remove(id);
    if known {
        inventory.ownership += 1;
    }
    known
}

async fn location(wire: &ControlWire, id: &str) -> Result<Option<i64>, ProtocolError> {
    match wire
        .request("Browser.getWindowForTarget", json!({"targetId": id}), None)
        .await
    {
        Ok(result) => result
            .get("windowId")
            .and_then(Value::as_i64)
            .map(Some)
            .ok_or_else(ProtocolError::unconfirmed),
        Err(error) if error.code == -32000 => {
            let targets = target_inventory(
                wire.request("Target.getTargets", json!({"filter":[{}]}), None)
                    .await?,
            )?;
            if targets.iter().any(|target| target.target_id() == id) {
                Err(error)
            } else {
                Ok(None)
            }
        }
        Err(error) => Err(error),
    }
}

fn is_physical(kind: &str) -> bool {
    matches!(kind, "page" | "tab")
}

fn is_global(kind: &str) -> bool {
    matches!(kind, "browser" | "service_worker" | "shared_worker")
}

pub(crate) fn target_inventory(mut value: Value) -> Result<Vec<TargetInfo>, ProtocolError> {
    let Some(Value::Array(inventory)) = value.get_mut("targetInfos").map(Value::take) else {
        return Err(ProtocolError::unconfirmed());
    };
    Ok(inventory
        .into_iter()
        .filter_map(TargetInfo::parse)
        .collect())
}
