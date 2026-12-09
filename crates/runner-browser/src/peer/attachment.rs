use std::collections::{BTreeMap, HashMap, HashSet};

use serde_json::{Value, json};
use tokio::sync::oneshot;

use super::{Channel, OrderedReply, Peer, Reply, envelope};
use crate::{Object, ProtocolError, text_field};

#[derive(Clone)]
pub(super) struct AutoAttachment {
    pub(super) params: Object,
    pub(super) roots: BTreeMap<String, bool>,
    pub(super) flatten: bool,
    related: Option<Related>,
}

#[derive(Clone, Default)]
struct Related {
    selectors: BTreeMap<String, bool>,
    // None records an explicitly detached browser session until reselection.
    direct: HashMap<String, Option<String>>,
}

impl AutoAttachment {
    pub(super) fn automatic(params: Object, flatten: bool) -> Self {
        Self {
            params,
            roots: BTreeMap::new(),
            flatten,
            related: None,
        }
    }

    pub(super) fn forget(&mut self, id: &str) {
        if let Some(related) = self.related.as_mut() {
            for session in related.direct.values_mut() {
                if session.as_deref() == Some(id) {
                    *session = None;
                }
            }
        }
    }
}

impl Peer {
    pub(super) async fn configure_attachment(
        &self,
        channel: &Channel,
        method: &str,
        params: Object,
    ) -> Reply {
        let _serial = self.control.lock().await;
        self.session_available(channel).await?;
        let previous = self.lock().automatic.get(channel).cloned();
        let mut refresh = None;
        let next = if method == "Target.setAutoAttach" {
            self.disable_attachment(channel, previous.as_ref()).await?;
            if params.get("autoAttach").and_then(Value::as_bool) != Some(true) {
                self.lock().automatic.remove(channel);
                return Ok(json!({}));
            }
            let flatten = params.get("flatten").and_then(Value::as_bool) == Some(true);
            AutoAttachment::automatic(params, flatten)
        } else {
            let target = text_field(&params, "targetId")
                .ok_or_else(ProtocolError::unavailable_target)?
                .to_owned();
            if !self.scope.allows(&target).await? {
                return Err(ProtocolError::unavailable_target());
            }
            let related = match previous.as_ref() {
                Some(auto) if auto.related.is_none() => {
                    self.disable_attachment(channel, Some(auto)).await?;
                    None
                }
                Some(auto) => auto.related.clone(),
                None => None,
            };
            let roots = previous
                .as_ref()
                .filter(|auto| auto.related.is_some())
                .map(|auto| auto.roots.clone())
                .unwrap_or_default();
            let mut related = related.unwrap_or_default();
            related.selectors.insert(
                target.clone(),
                params
                    .get("waitForDebuggerOnStart")
                    .and_then(Value::as_bool)
                    == Some(true),
            );
            refresh = Some(target);
            AutoAttachment {
                params,
                roots,
                flatten: true,
                related: Some(related),
            }
        };
        self.lock().automatic.insert(channel.clone(), next);
        let result = self.apply_attachment(channel, refresh.as_deref()).await;
        if result.is_err() {
            // Restore the prior scoped selectors and their wait/filter options.
            // A failed rollback cannot leave unknown native debugger waits alive.
            if self.restore_attachment(channel, previous).await.is_err() {
                self.wire.closed.cancel();
            }
        }
        result
    }

    async fn disable_attachment(
        &self,
        channel: &Channel,
        previous: Option<&AutoAttachment>,
    ) -> Result<(), ProtocolError> {
        self.inject(
            "Target.setAutoAttach",
            json!({
                "autoAttach": false, "waitForDebuggerOnStart": false, "flatten": true
            }),
            channel,
        )
        .await?;
        if let Some(related) = previous.and_then(|auto| auto.related.as_ref()) {
            for (target, id) in &related.direct {
                let Some(id) = id else {
                    continue;
                };
                if !self.lock().sessions.contains_key(id) {
                    continue;
                }
                let detached = self
                    .inject_ordered("Target.detachFromTarget", json!({"sessionId": id}), channel)
                    .await;
                if self.lock().sessions.contains_key(id) {
                    if let Err(error) = detached {
                        self.lock().automatic.remove(channel);
                        self.wire.closed.cancel();
                        return Err(error);
                    }
                    if self.forget(id) {
                        self.emit(
                            channel,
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

    async fn restore_attachment(
        &self,
        channel: &Channel,
        previous: Option<AutoAttachment>,
    ) -> Result<(), ProtocolError> {
        let failed = self.lock().automatic.remove(channel);
        self.disable_attachment(channel, failed.as_ref()).await?;
        if let Some(mut previous) = previous {
            previous.roots.clear();
            if let Some(related) = previous.related.as_mut() {
                related.direct.retain(|_, session| session.is_none());
            }
            self.lock().automatic.insert(channel.clone(), previous);
            self.apply_attachment(channel, None).await?;
        }
        Ok(())
    }

    pub(super) async fn reconcile_attachment(&self) -> Result<(), ProtocolError> {
        let _serial = self.control.lock().await;
        let channels: Vec<_> = self.lock().automatic.keys().cloned().collect();
        for channel in channels {
            if self.channel_target(&channel).is_none() && self.session_live(&channel).await? {
                self.apply_attachment(&channel, None).await?;
            }
        }
        Ok(())
    }

    async fn apply_attachment(&self, channel: &Channel, refresh: Option<&str>) -> Reply {
        let mut result = json!({});
        let mut refreshed = HashSet::new();
        loop {
            let Some(auto) = self.lock().automatic.get(channel).cloned() else {
                return Ok(result);
            };
            let revision = self.scope.revision();
            let (roots, browsers, stale_selectors) = self.observed_roots(&auto).await?;
            if revision != self.scope.revision() {
                continue;
            }
            if !stale_selectors.is_empty()
                && let Some(related) = self
                    .lock()
                    .automatic
                    .get_mut(channel)
                    .and_then(|current| current.related.as_mut())
            {
                for id in stale_selectors {
                    related.selectors.remove(&id);
                }
            }
            let invalidated = auto
                .roots
                .keys()
                .any(|id| !roots.contains_key(id) && self.scope.target(id).is_some());
            if invalidated {
                self.inject(
                    "Target.setAutoAttach",
                    json!({
                        "autoAttach": false, "waitForDebuggerOnStart": false, "flatten": true
                    }),
                    channel,
                )
                .await?;
            }
            if let Some(current) = self.lock().automatic.get_mut(channel) {
                current
                    .roots
                    .retain(|id, _| !invalidated && roots.contains_key(id));
            } else {
                return Err(ProtocolError::unavailable_session());
            }
            let refresh_browser = refresh.is_some_and(|id| browsers.contains(&id.to_owned()));
            for (id, params) in roots {
                if revision != self.scope.revision() {
                    break;
                }
                let wait = params
                    .get("waitForDebuggerOnStart")
                    .and_then(Value::as_bool)
                    == Some(true);
                let refresh_root = refresh == Some(id.as_str())
                    || (refresh_browser
                        && self.scope.target(&id).is_some_and(|info| {
                            matches!(
                                info.target_type(),
                                "tab" | "service_worker" | "shared_worker"
                            )
                        }));
                let previous = self
                    .lock()
                    .automatic
                    .get_mut(channel)
                    .ok_or_else(ProtocolError::unavailable_session)?
                    .roots
                    .insert(id.clone(), wait);
                if previous == Some(wait) && (!refresh_root || refreshed.contains(&id)) {
                    continue;
                }
                match self
                    .inject_ordered("Target.autoAttachRelated", Value::Object(params), channel)
                    .await
                {
                    Ok(reply) => {
                        if refresh == Some(id.as_str()) {
                            result = reply;
                        }
                        if refresh_root {
                            refreshed.insert(id);
                        }
                    }
                    Err(error) => {
                        if let Some(current) = self.lock().automatic.get_mut(channel) {
                            current.roots.remove(&id);
                        }
                        return Err(error);
                    }
                }
            }
            if revision != self.scope.revision() {
                continue;
            }
            if let Some(selector) = refresh
                && !self.scope.admits(selector)
            {
                return Err(ProtocolError::unavailable_target());
            }
            for target in browsers {
                if matches_type("browser", &auto.params) {
                    self.attach_browser(channel, &target, refresh == Some(target.as_str()))
                        .await?;
                }
            }
            return Ok(result);
        }
    }

    async fn attach_browser(
        &self,
        channel: &Channel,
        target: &str,
        refresh: bool,
    ) -> Result<(), ProtocolError> {
        let existing = self
            .lock()
            .automatic
            .get(channel)
            .and_then(|auto| auto.related.as_ref())
            .and_then(|related| related.direct.get(target).cloned());
        match existing {
            Some(Some(_)) => return Ok(()),
            Some(None) if !refresh => return Ok(()),
            _ => {}
        }
        let (done, rx) = oneshot::channel();
        let tag = self.register_ordered(OrderedReply::AttachBrowser {
            channel: channel.clone(),
            target: target.to_owned(),
            done,
        });
        if let Err(error) = self
            .wire
            .send_ordered(
                tag,
                "Target.attachToTarget",
                json!({"targetId": target, "flatten": true}),
                channel.as_deref(),
                true,
                None,
            )
            .await
        {
            self.lock().ordered_replies.remove(&tag);
            return Err(error);
        }
        tokio::select! {
            biased;
            () = self.wire.closed.cancelled() => Err(ProtocolError::unavailable_session()),
            outcome = rx => outcome.unwrap_or_else(|_| Err(ProtocolError::unconfirmed())),
        }
    }

    pub(super) fn complete_browser_attachment(
        &self,
        channel: &Channel,
        target: &str,
        result: Reply,
    ) -> Result<(), ProtocolError> {
        let result = result?;
        let id = result
            .get("sessionId")
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty())
            .ok_or_else(ProtocolError::unconfirmed)?;
        if !self.lock().sessions.contains_key(id) {
            return Err(ProtocolError::unavailable_target());
        }
        self.remember(id, Some(target), channel, true, true)?;
        let mut state = self.lock();
        if let Some(related) = state
            .automatic
            .get_mut(channel)
            .and_then(|auto| auto.related.as_mut())
        {
            related.direct.insert(target.into(), Some(id.into()));
        }
        Ok(())
    }

    async fn observed_roots(
        &self,
        auto: &AutoAttachment,
    ) -> Result<(BTreeMap<String, Object>, Vec<String>, Vec<String>), ProtocolError> {
        let mut roots = BTreeMap::new();
        let mut browsers = Vec::new();
        let mut stale_selectors = Vec::new();
        let Some(related) = &auto.related else {
            for target in self.scope.targets() {
                if matches!(
                    target.target_type(),
                    "page" | "tab" | "service_worker" | "shared_worker"
                ) && matches_type(target.target_type(), &auto.params)
                    && self.scope.allows(target.target_id()).await?
                {
                    let wait = auto
                        .params
                        .get("waitForDebuggerOnStart")
                        .and_then(Value::as_bool)
                        == Some(true);
                    // A browser-wide auto-attach command would pause foreign
                    // pages. Select individual proven roots with a narrow filter.
                    let root = Object::from_iter([(
                        "filter".into(),
                        json!([
                            {"type": target.target_type()}, {"exclude": true}
                        ]),
                    )]);
                    merge_root(&mut roots, target.target_id(), root, wait);
                }
            }
            return Ok((roots, browsers, stale_selectors));
        };
        for (id, wait) in &related.selectors {
            if !self.scope.allows(id).await? {
                stale_selectors.push(id.clone());
                continue;
            }
            if self
                .scope
                .target(id)
                .is_some_and(|info| info.target_type() == "browser")
            {
                browsers.push(id.clone());
                for target in self.scope.targets() {
                    let kind = target.target_type();
                    let selected = kind == "tab"
                        || (matches!(kind, "service_worker" | "shared_worker")
                            && (matches_type(kind, &auto.params)
                                || auto.roots.contains_key(target.target_id())));
                    if selected && self.scope.allows(target.target_id()).await? {
                        merge_root(&mut roots, target.target_id(), auto.params.clone(), *wait);
                    }
                }
            } else {
                merge_root(&mut roots, id, auto.params.clone(), *wait);
            }
        }
        Ok((roots, browsers, stale_selectors))
    }
}

fn merge_root(roots: &mut BTreeMap<String, Object>, id: &str, mut params: Object, wait: bool) {
    let wait = wait
        || roots
            .get(id)
            .and_then(|root| root.get("waitForDebuggerOnStart"))
            .and_then(Value::as_bool)
            == Some(true);
    params.insert("targetId".into(), id.into());
    params.insert("waitForDebuggerOnStart".into(), wait.into());
    roots.insert(id.into(), params);
}

pub(super) fn matches_type(kind: &str, params: &Object) -> bool {
    let Some(filter) = params.get("filter").and_then(Value::as_array) else {
        return !matches!(kind, "browser" | "tab");
    };
    filter
        .iter()
        .filter_map(Value::as_object)
        .find(|entry| text_field(entry, "type").is_none_or(|target| target == kind))
        .is_some_and(|entry| entry.get("exclude").and_then(Value::as_bool) != Some(true))
}

pub(super) fn valid(method: &str, params: &Object) -> bool {
    let wait = params
        .get("waitForDebuggerOnStart")
        .and_then(Value::as_bool);
    let filter = params.get("filter");
    let valid_filter = filter.is_none_or(|value| {
        value.as_array().is_some_and(|entries| {
            entries.iter().all(|entry| {
                entry.as_object().is_some_and(|entry| {
                    entry.get("type").is_none_or(Value::is_string)
                        && entry.get("exclude").is_none_or(Value::is_boolean)
                })
            })
        })
    });
    if wait.is_none() || !valid_filter {
        return false;
    }
    if method == "Target.autoAttachRelated" {
        return text_field(params, "targetId").is_some();
    }
    let Some(enable) = params.get("autoAttach").and_then(Value::as_bool) else {
        return false;
    };
    params.get("flatten").is_none_or(Value::is_boolean)
        && (enable || filter.and_then(Value::as_array).is_none_or(Vec::is_empty))
        && !(matches_type("page", params) && matches_type("tab", params))
}
