//! Unified `pipeWake` parsing, bounded deduplication, policy enforcement,
//! Desktop pairing registration, and tunnel task lifecycle.
//!
//! Used by both the Standalone runtime (`runtime.rs`) and Desktop child process (`control.rs`).

use std::{
    collections::{HashSet, VecDeque},
    future::Future,
    sync::{Arc, Mutex},
    time::Duration,
};

use tokio::{sync::mpsc, task::JoinSet};
use tokio_util::sync::CancellationToken;

use crate::{
    node::{context::NodeContext, link_relay},
    pipe_host::{PipeWakeRequest, parse_pipe_wake_payload},
};

/// Maximum number of recently finished pipe IDs retained in the FIFO deduplication ring.
const DEFAULT_MAX_RECENT_PIPE_IDS: usize = 1024;

#[derive(Debug, PartialEq, Eq)]
enum WakeOutcome {
    Started,
    Invalid(String),
    RejectedUnscoped,
    Duplicate,
}

struct PipeDedup {
    max_recent: usize,
    active: HashSet<String>,
    recent_order: VecDeque<String>,
    recent_set: HashSet<String>,
}

impl PipeDedup {
    fn new(max_recent: usize) -> Self {
        Self {
            max_recent,
            active: HashSet::new(),
            recent_order: VecDeque::new(),
            recent_set: HashSet::new(),
        }
    }

    fn try_claim(&mut self, pipe_id: &str) -> bool {
        if self.active.contains(pipe_id) || self.recent_set.contains(pipe_id) {
            return false;
        }
        self.active.insert(pipe_id.to_string());
        true
    }

    fn finish(&mut self, pipe_id: &str) {
        self.active.remove(pipe_id);
        if self.max_recent == 0 {
            return;
        }
        if self.recent_set.insert(pipe_id.to_string()) {
            self.recent_order.push_back(pipe_id.to_string());
            while self.recent_order.len() > self.max_recent {
                if let Some(evicted) = self.recent_order.pop_front() {
                    self.recent_set.remove(&evicted);
                }
            }
        }
    }
}

struct ActivePipeGuard {
    dedup: Arc<Mutex<PipeDedup>>,
    pipe_id: String,
}

impl Drop for ActivePipeGuard {
    fn drop(&mut self) {
        self.dedup
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .finish(&self.pipe_id);
    }
}

fn parse_wake_request(
    payload: &serde_json::Value,
    shareable: bool,
) -> Result<PipeWakeRequest, WakeOutcome> {
    let request = parse_pipe_wake_payload(payload).map_err(|err| {
        tracing::warn!(error = %err, "Ignoring invalid pipeWake payload");
        WakeOutcome::Invalid(err)
    })?;
    if shareable && !request.managed {
        tracing::warn!("Rejected unscoped relay on shareable host");
        return Err(WakeOutcome::RejectedUnscoped);
    }
    Ok(request)
}

/// Legacy compatibility entry point backing `control::start_pipe`.
pub(crate) fn start_detached_pipe(
    ctx: &Arc<NodeContext>,
    payload: &serde_json::Value,
    seen: &mut HashSet<String>,
) {
    let Ok(mut request) = parse_wake_request(payload, false) else {
        return;
    };
    if !seen.insert(request.pipe_id.clone()) {
        return;
    }
    if seen.len() > DEFAULT_MAX_RECENT_PIPE_IDS {
        seen.clear();
        seen.insert(request.pipe_id.clone());
    }
    if let Some(pairing) = request.desktop.take() {
        ctx.desktops.register(pairing);
    }
    let ctx = ctx.clone();
    let cancel = ctx.session_token();
    tokio::spawn(async move {
        let reason = link_relay::run_woken_tunnel(request, ctx, cancel, None).await;
        tracing::info!(%reason, "Relay tunnel session closed");
    });
}

/// Coordinates `pipeWake` validation, active + bounded FIFO deduplication,
/// shareable rejection policy, Desktop pairing registration, and tunnel task lifecycle.
pub(crate) struct WakeDispatcher {
    ctx: Arc<NodeContext>,
    shareable: bool,
    dedup: Arc<Mutex<PipeDedup>>,
    tasks: JoinSet<()>,
}

impl WakeDispatcher {
    pub(crate) fn new(ctx: Arc<NodeContext>, shareable: bool) -> Self {
        Self::with_recent_limit(ctx, shareable, DEFAULT_MAX_RECENT_PIPE_IDS)
    }

    pub(crate) fn with_recent_limit(
        ctx: Arc<NodeContext>,
        shareable: bool,
        max_recent: usize,
    ) -> Self {
        Self {
            ctx,
            shareable,
            dedup: Arc::new(Mutex::new(PipeDedup::new(max_recent))),
            tasks: JoinSet::new(),
        }
    }

    pub(super) fn idle(&mut self) -> bool {
        while self.tasks.try_join_next().is_some() {}
        self.tasks.is_empty()
    }

    pub(crate) fn dispatch(
        &mut self,
        payload: &serde_json::Value,
        subscribe: impl FnOnce(String, String, mpsc::Sender<serde_json::Value>),
    ) {
        let _ = self.dispatch_with(payload, |request, ctx, cancel| {
            let inbox = request.rtc_channels.as_ref().map(|channels| {
                let (tx, rx) = mpsc::channel(128);
                subscribe(request.pipe_id.clone(), channels.offer.clone(), tx);
                rx
            });
            link_relay::run_woken_tunnel(request, ctx, cancel, inbox)
        });
    }

    pub(crate) fn rendezvous(
        &mut self,
        payload: &serde_json::Value,
        signals: Option<mpsc::Receiver<super::link_webrtc::prepared::Signal>>,
    ) {
        let direct_only = payload
            .get("directOnly")
            .and_then(serde_json::Value::as_bool)
            == Some(true);
        let _ = self.dispatch_with(payload, |request, ctx, cancel| async move {
            if direct_only {
                if let Some(inbox) = signals
                    && !request.delegated
                {
                    super::link_webrtc::prepared::serve(request, ctx, cancel, inbox).await;
                }
                return "direct session ended".to_owned();
            }
            if let Some(inbox) = signals
                && !request.delegated
            {
                let direct = super::link_webrtc::prepared::serve(
                    request.clone(),
                    ctx.clone(),
                    cancel.clone(),
                    inbox,
                );
                let relay = link_relay::run_woken_tunnel(request, ctx, cancel, None);
                tokio::join!(relay, direct).0
            } else {
                link_relay::run_woken_tunnel(request, ctx, cancel, None).await
            }
        });
    }
    fn dispatch_with<F, Fut>(&mut self, payload: &serde_json::Value, runner: F) -> WakeOutcome
    where
        F: FnOnce(PipeWakeRequest, Arc<NodeContext>, CancellationToken) -> Fut,
        Fut: Future<Output = String> + Send + 'static,
    {
        while self.tasks.try_join_next().is_some() {}

        let Ok(activity) = self.ctx.activity.clone().try_read_owned() else {
            return WakeOutcome::Invalid("Node is restarting".into());
        };
        let mut request = match parse_wake_request(payload, self.shareable) {
            Ok(request) => request,
            Err(outcome) => return outcome,
        };

        {
            let mut dedup = self.dedup.lock().unwrap_or_else(|e| e.into_inner());
            if !dedup.try_claim(&request.pipe_id) {
                return WakeOutcome::Duplicate;
            }
        }

        if let Some(pairing) = request.desktop.take() {
            self.ctx.desktops.register(pairing);
        }

        let guard = ActivePipeGuard {
            dedup: self.dedup.clone(),
            pipe_id: request.pipe_id.clone(),
        };
        let ctx = self.ctx.clone();
        let cancel = ctx.session_token();
        let fut = runner(request, ctx, cancel);
        self.tasks.spawn(async move {
            let _activity = activity;
            let _guard = guard;
            let reason = fut.await;
            tracing::info!(%reason, "Relay tunnel session closed");
        });
        WakeOutcome::Started
    }

    /// Waits up to `grace` for active tunnel tasks to finish, then aborts and reaps any stragglers.
    pub(crate) async fn drain_and_abort(&mut self, grace: Duration) {
        let _ = tokio::time::timeout(grace, async {
            while self.tasks.join_next().await.is_some() {}
        })
        .await;
        self.tasks.shutdown().await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::time::{SystemTime, UNIX_EPOCH};

    use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
    use serde_json::json;
    use tokio::sync::oneshot;

    use crate::directories::DirectoryBrowser;
    use crate::node::context::{NodeContextOptions, NodeKind};
    use crate::node::ticket::TicketKeys;

    fn test_ctx(kind: NodeKind) -> Arc<NodeContext> {
        NodeContext::new(NodeContextOptions {
            kind,
            desktop_version: None,
            keys: TicketKeys::from_static(HashMap::new()),
            directories: Arc::new(DirectoryBrowser::new(std::env::temp_dir())),
            node_id: Some("node-test".into()),
        })
    }

    fn pipe_id(ch: &str) -> String {
        ch.repeat(43)
    }

    fn wake_payload(id: &str, port: u16, desktop: Option<serde_json::Value>) -> serde_json::Value {
        let exp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
            + 600;
        let mut obj = json!({
            "pipeId": id,
            "sub": "org_1:user_1",
            "port": port,
            "exp": exp,
            "hostSig": "s".repeat(43),
            "mode": "tunnel",
            "relayUrl": "wss://127.0.0.1:9",
        });
        if let Some(desktop) = desktop {
            obj["desktop"] = desktop;
        }
        obj
    }

    #[tokio::test]
    async fn restart_reservation_excludes_new_wakes_and_waits_for_open_pipes_and_sessions() {
        let dir = tempfile::tempdir().unwrap();
        let config = dir.path().join("node.json");
        let ctx = test_ctx(NodeKind::Standalone);
        let listener = crate::doctor::listen(&config, ctx.clone()).unwrap();
        let mut dispatcher = WakeDispatcher::new(ctx.clone(), false);
        let payload = wake_payload(&pipe_id("a"), 1, None);
        let start = |dispatcher: &mut WakeDispatcher| {
            dispatcher.dispatch_with(&payload, |_, _, _| std::future::pending())
        };
        let session = ctx.goaway_receiver();
        assert!(
            crate::doctor::reserve_restart(&config)
                .await
                .unwrap()
                .is_none()
        );
        drop(session);
        let permit = crate::doctor::reserve_restart(&config)
            .await
            .unwrap()
            .unwrap();
        assert!(matches!(start(&mut dispatcher), WakeOutcome::Invalid(_)));
        drop(permit);
        // The server releases the guard on EOF before handling the next request.
        let session = ctx.goaway_receiver();
        assert!(
            crate::doctor::reserve_restart(&config)
                .await
                .unwrap()
                .is_none()
        );
        drop(session);
        assert_eq!(start(&mut dispatcher), WakeOutcome::Started);
        assert!(
            crate::doctor::reserve_restart(&config)
                .await
                .unwrap()
                .is_none()
        );
        listener.abort();
    }

    #[tokio::test]
    async fn active_pipe_is_never_evicted_and_recent_evicts_fifo() {
        let ctx = test_ctx(NodeKind::Desktop);
        let mut dispatcher = WakeDispatcher::with_recent_limit(ctx, false, 2);

        let (release_a, wait_a) = oneshot::channel::<()>();
        assert_eq!(
            dispatcher.dispatch_with(
                &wake_payload(&pipe_id("a"), 1, None),
                |_, _, _| async move {
                    let _ = wait_a.await;
                    "done".to_string()
                }
            ),
            WakeOutcome::Started
        );

        // Complete 3 other pipes (exceeding recent capacity = 2) while pipe `a` is still active.
        for ch in ["b", "c", "d"] {
            let (done_tx, done_rx) = oneshot::channel::<()>();
            assert_eq!(
                dispatcher.dispatch_with(
                    &wake_payload(&pipe_id(ch), 1, None),
                    |_, _, _| async move {
                        let _ = done_tx.send(());
                        "done".to_string()
                    },
                ),
                WakeOutcome::Started
            );
            done_rx.await.unwrap();
        }
        // Wait for the 3 completed tasks to finish dropping their ActivePipeGuard.
        tokio::time::timeout(Duration::from_secs(2), async {
            while dispatcher.tasks.len() > 1 {
                dispatcher.tasks.join_next().await;
            }
        })
        .await
        .expect("completed wake tasks should drain promptly");

        // `a` is still active so a duplicate wake must be rejected despite FIFO churn.
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&pipe_id("a"), 1, None), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::Duplicate
        );
        // `b` was evicted from recent (cap 2 holds `c`, `d`), while `c` and `d` are still deduplicated.
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&pipe_id("c"), 1, None), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::Duplicate
        );
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&pipe_id("d"), 1, None), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::Duplicate
        );
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&pipe_id("b"), 1, None), |_, _, _| async {
                "done".to_string()
            }),
            WakeOutcome::Started
        );

        // Release `a`; once finished it moves to `recent` and remains deduplicated.
        let _ = release_a.send(());
        dispatcher.drain_and_abort(Duration::from_secs(2)).await;
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&pipe_id("a"), 1, None), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::Duplicate
        );
    }

    #[tokio::test]
    async fn enforces_shareable_policy_for_standalone_and_desktop() {
        let shareable_ctx = test_ctx(NodeKind::Standalone);
        let mut shareable = WakeDispatcher::new(shareable_ctx, true);

        // Unscoped port=1 is rejected on shareable hosts.
        assert_eq!(
            shareable.dispatch_with(&wake_payload(&pipe_id("u"), 1, None), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::RejectedUnscoped
        );
        // Managed (17..=127) and delegated (16) wakes are allowed on shareable hosts.
        assert_eq!(
            shareable.dispatch_with(&wake_payload(&pipe_id("m"), 17, None), |_, _, _| async {
                "done".to_string()
            }),
            WakeOutcome::Started
        );
        assert_eq!(
            shareable.dispatch_with(&wake_payload(&pipe_id("g"), 16, None), |_, _, _| async {
                "done".to_string()
            }),
            WakeOutcome::Started
        );
        shareable.drain_and_abort(Duration::from_secs(2)).await;

        // Non-shareable (Desktop / personal Standalone) accepts unscoped port=1.
        let desktop_ctx = test_ctx(NodeKind::Desktop);
        let mut desktop = WakeDispatcher::new(desktop_ctx, false);
        assert_eq!(
            desktop.dispatch_with(&wake_payload(&pipe_id("u"), 1, None), |_, _, _| async {
                "done".to_string()
            }),
            WakeOutcome::Started
        );
        // Invalid payload is rejected cleanly.
        assert!(matches!(
            desktop.dispatch_with(&json!({"pipeId": "short"}), |_, _, _| async {
                "unexpected".to_string()
            }),
            WakeOutcome::Invalid(_)
        ));
        desktop.drain_and_abort(Duration::from_secs(2)).await;
    }

    #[tokio::test]
    async fn registers_desktop_pairing_only_for_accepted_wakes() {
        let key_rejected = [0x11u8; 32];
        let key_accepted = [0x22u8; 32];
        let key_duplicate = [0x33u8; 32];

        let shareable_ctx = test_ctx(NodeKind::Standalone);
        let mut shareable = WakeDispatcher::new(shareable_ctx.clone(), true);
        assert_eq!(
            shareable.dispatch_with(
                &wake_payload(
                    &pipe_id("r"),
                    1,
                    Some(json!({
                        "ticketId": "t-rejected",
                        "pairingKey": URL_SAFE_NO_PAD.encode(key_rejected),
                    })),
                ),
                |_, _, _| async { "unexpected".to_string() },
            ),
            WakeOutcome::RejectedUnscoped
        );
        assert!(
            tokio::time::timeout(
                Duration::from_millis(50),
                shareable_ctx.desktops.take("t-rejected"),
            )
            .await
            .is_err(),
            "rejected wake must not register a desktop pairing"
        );

        let ctx = test_ctx(NodeKind::Desktop);
        let mut dispatcher = WakeDispatcher::new(ctx.clone(), false);
        let id = pipe_id("p");
        assert_eq!(
            dispatcher.dispatch_with(
                &wake_payload(
                    &id,
                    1,
                    Some(json!({
                        "ticketId": "t-accepted",
                        "pairingKey": URL_SAFE_NO_PAD.encode(key_accepted),
                    })),
                ),
                |_, _, _| async { "done".to_string() },
            ),
            WakeOutcome::Started
        );
        assert_eq!(ctx.desktops.take("t-accepted").await, Some(key_accepted));

        // Duplicate pipe ID must not register another pairing.
        assert_eq!(
            dispatcher.dispatch_with(
                &wake_payload(
                    &id,
                    1,
                    Some(json!({
                        "ticketId": "t-dup",
                        "pairingKey": URL_SAFE_NO_PAD.encode(key_duplicate),
                    })),
                ),
                |_, _, _| async { "unexpected".to_string() },
            ),
            WakeOutcome::Duplicate
        );
        assert!(
            tokio::time::timeout(Duration::from_millis(50), ctx.desktops.take("t-dup"))
                .await
                .is_err(),
            "duplicate wake must not register a desktop pairing"
        );
        dispatcher.drain_and_abort(Duration::from_secs(2)).await;
    }

    #[tokio::test]
    async fn drain_and_abort_aborts_stuck_tasks_and_releases_active_guard() {
        let ctx = test_ctx(NodeKind::Standalone);
        let mut dispatcher = WakeDispatcher::with_recent_limit(ctx, false, 0);

        let id = pipe_id("z");
        let (started_tx, started_rx) = oneshot::channel::<()>();
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&id, 1, None), |_, _, _| async move {
                let _ = started_tx.send(());
                std::future::pending::<String>().await
            }),
            WakeOutcome::Started
        );
        started_rx.await.unwrap();

        dispatcher.drain_and_abort(Duration::from_millis(20)).await;
        assert!(dispatcher.tasks.is_empty());

        // With max_recent = 0, dropping ActivePipeGuard on abort must clear `active`.
        assert_eq!(
            dispatcher.dispatch_with(&wake_payload(&id, 1, None), |_, _, _| async {
                "done".to_string()
            }),
            WakeOutcome::Started
        );
        dispatcher.drain_and_abort(Duration::from_secs(1)).await;
    }
}
