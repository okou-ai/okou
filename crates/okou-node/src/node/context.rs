//! Shared node state used by the HTTP services, tunnel sessions, and control.

use std::sync::{Arc, Mutex, OnceLock, RwLock};

use serde::{Deserialize, Serialize};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;
use tokio_util::task::TaskTracker;

use crate::directories::DirectoryBrowser;
use crate::node::shell::ShellEnv;
use crate::node::ticket::{TicketClaims, TicketError, TicketKeys, now_unix};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NodeKind {
    Android,
    Desktop,
    Standalone,
    Sandbox,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum SandboxStop {
    RunExit,
    HostFailure,
}

impl NodeKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Android => "android",
            Self::Sandbox => "sandbox",
            Self::Desktop => "desktop",
            Self::Standalone => "standalone",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Workspace {
    pub id: String,
    pub path: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Permissions {
    pub accessibility: bool,
    pub screen_recording: bool,
}

#[derive(Debug, Clone, Default)]
pub struct NodeState {
    pub node_id: Option<String>,
    pub endpoint_id: Option<String>,
    pub workspaces: Vec<Workspace>,
    pub permissions: Option<Permissions>,
}

/// A Desktop update may start only after the last connection, detached
/// terminal and script have finished. Close admission under the same lock
/// that counts activity so a new connection cannot race updateReady.
pub(super) struct UpdateWindow {
    state: Mutex<UpdateState>,
    active_count: watch::Sender<usize>,
    pub ready: tokio::sync::Notify,
}

impl Default for UpdateWindow {
    fn default() -> Self {
        Self {
            state: Mutex::default(),
            active_count: watch::channel(0).0,
            ready: tokio::sync::Notify::new(),
        }
    }
}

#[derive(Default)]
struct UpdateState {
    active: usize,
    preparing: bool,
}

pub(crate) struct Activity(Arc<UpdateWindow>);

impl UpdateWindow {
    pub fn subscribe(&self) -> watch::Receiver<usize> {
        self.active_count.subscribe()
    }

    pub fn enter(self: &Arc<Self>) -> Option<Activity> {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if state.preparing && state.active == 0 {
            return None;
        }
        state.active += 1;
        self.active_count.send_replace(state.active);
        Some(Activity(self.clone()))
    }

    pub fn prepare(&self) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if !state.preparing && state.active == 0 {
            self.ready.notify_one();
        }
        state.preparing = true;
    }
}

impl Drop for Activity {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
        state.active -= 1;
        self.0.active_count.send_replace(state.active);
        if state.preparing && state.active == 0 {
            self.0.ready.notify_one();
        }
    }
}

pub struct NodeContext {
    pub(super) updates: Arc<UpdateWindow>,
    pub(super) handlers: super::embedded::Handlers,
    // Connections can outlive their accept loop during relay credential renewal.
    pub(super) tunnel_tasks: TaskTracker,
    pub(super) thread_services: OnceLock<Arc<super::sandbox::Services>>,
    pub(super) chrome: super::chrome::Hub,
    pub kind: NodeKind,
    pub desktop_version: Option<String>,
    pub keys: Arc<TicketKeys>,
    pub directories: Arc<DirectoryBrowser>,
    #[cfg(not(target_os = "android"))]
    pub fs_index: Arc<super::fs_search::WorkspaceFileIndex>,
    #[cfg(not(target_os = "android"))]
    pub(super) directory_pages: Arc<super::files::DirectoryPages>,
    pub(super) agent_events: super::terminal::agent::Events,
    pub(super) terminals: super::terminal::Hub,
    pub(super) desktops: super::screen::Hub,
    // Dialers must never enumerate, attach to or take a human viewer's shell.
    pub(super) agent_terminals: super::terminal::Hub,
    pub(crate) native_screen: watch::Sender<bool>,
    shell_env: Arc<tokio::sync::OnceCell<Arc<ShellEnv>>>,
    state: RwLock<NodeState>,
    revoke: Mutex<CancellationToken>,
    v3: RwLock<Option<Arc<super::v3_presence::Client>>>,
    pub(super) agent_revocations: watch::Sender<()>,
    pub(super) resources: Arc<super::resources::Resources>,
    goaway: watch::Sender<Option<String>>,
    pub(super) shutdown: CancellationToken,
    clock: Arc<dyn Fn() -> u64 + Send + Sync>,
}

pub struct NodeContextOptions {
    pub kind: NodeKind,
    pub desktop_version: Option<String>,
    pub keys: Arc<TicketKeys>,
    pub directories: Arc<DirectoryBrowser>,
    pub node_id: Option<String>,
}

impl NodeContext {
    pub fn new(options: NodeContextOptions) -> Arc<Self> {
        Self::with_clock(options, Arc::new(now_unix))
    }

    pub(crate) fn with_native_screen(
        options: NodeContextOptions,
        native_screen: watch::Sender<bool>,
    ) -> Arc<Self> {
        Self::build(
            options,
            Arc::new(now_unix),
            Default::default(),
            native_screen,
        )
    }

    pub fn with_clock(
        options: NodeContextOptions,
        clock: Arc<dyn Fn() -> u64 + Send + Sync>,
    ) -> Arc<Self> {
        Self::with_handlers(options, clock, Default::default())
    }

    pub(super) fn with_handlers(
        options: NodeContextOptions,
        clock: Arc<dyn Fn() -> u64 + Send + Sync>,
        handlers: super::embedded::Handlers,
    ) -> Arc<Self> {
        Self::build(options, clock, handlers, watch::channel(false).0)
    }

    fn build(
        options: NodeContextOptions,
        clock: Arc<dyn Fn() -> u64 + Send + Sync>,
        handlers: super::embedded::Handlers,
        native_screen: watch::Sender<bool>,
    ) -> Arc<Self> {
        let (goaway, _) = watch::channel(None);
        let shutdown = CancellationToken::new();
        let updates = Arc::new(UpdateWindow::default());
        Arc::new(Self {
            handlers,
            tunnel_tasks: TaskTracker::new(),
            thread_services: Default::default(),
            chrome: Default::default(),
            kind: options.kind,
            desktop_version: options.desktop_version,
            keys: options.keys,
            directories: options.directories.clone(),
            #[cfg(not(target_os = "android"))]
            fs_index: Default::default(),
            #[cfg(not(target_os = "android"))]
            directory_pages: Default::default(),
            agent_events: Default::default(),
            terminals: super::terminal::Hub::new(updates.clone(), options.directories.clone()),
            agent_terminals: super::terminal::Hub::new(updates.clone(), options.directories),
            updates,
            desktops: Default::default(),
            native_screen,
            shell_env: Default::default(),
            state: RwLock::new(NodeState {
                node_id: options.node_id,
                ..NodeState::default()
            }),
            agent_revocations: watch::channel(()).0,
            resources: Default::default(),
            revoke: Mutex::new(shutdown.child_token()),
            v3: RwLock::default(),
            goaway,
            shutdown,
            clock,
        })
    }

    pub fn now_unix(&self) -> u64 {
        (self.clock)()
    }

    /// The shell and environment `svc:exec` scripts run with, read from the
    /// login shell once per node process.
    pub async fn shell_env(&self) -> Arc<ShellEnv> {
        self.shell_env
            .get_or_init(|| async { Arc::new(ShellEnv::resolve().await) })
            .await
            .clone()
    }

    pub fn state(&self) -> NodeState {
        self.state
            .read()
            .map(|state| state.clone())
            .unwrap_or_default()
    }

    pub fn update_state(&self, update: impl FnOnce(&mut NodeState)) {
        if let Ok(mut state) = self.state.write() {
            let before = state.node_id.clone();
            update(&mut state);
            if before.is_some() && before != state.node_id {
                self.revoke_all();
            }
        }
    }

    pub fn node_id(&self) -> Option<String> {
        self.state().node_id
    }

    pub fn endpoint_id(&self) -> Option<String> {
        self.state().endpoint_id
    }

    pub fn node_version(&self) -> String {
        crate::config::NODE_VERSION.into()
    }
    pub async fn verify_ticket(&self, ticket: &str) -> Result<TicketClaims, TicketError> {
        let Some(node_id) = self.node_id() else {
            return Err(TicketError::Invalid);
        };
        let claims = self
            .keys
            .verify_with_clock(ticket, &node_id, || self.now_unix())
            .await?;
        // Apply this to both Hello and Reauth. Interactive tickets skip the
        // agent grant counters, and shared members have separate authority.
        if self.kind == NodeKind::Android
            && (claims.owner
                || claims.bridge.is_some()
                || claims
                    .access_version
                    .as_ref()
                    .is_none_or(|v| v.member_id.is_some()))
        {
            return Err(TicketError::Invalid);
        }
        Ok(claims)
    }

    pub(super) fn sandbox_stop(&self) -> Option<SandboxStop> {
        self.thread_services.get()?.stop_reason.get().copied()
    }

    /// Token that is cancelled when access is revoked or the node shuts down.
    pub fn session_token(&self) -> CancellationToken {
        match self.revoke.lock() {
            Ok(token) => token.child_token(),
            Err(_) => self.shutdown.child_token(),
        }
    }

    /// Why a cancelled session token ended: node shutdown or access revocation.
    pub fn cancel_reason(&self) -> &'static str {
        if self.shutdown.is_cancelled() {
            "shutdown"
        } else {
            "access_revoked"
        }
    }

    /// Cancel sessions without a signed owner claim, on agent revocation.
    pub fn revoke_agents(&self) {
        self.agent_terminals.clear();
        self.agent_revocations.send_replace(());
    }

    pub(crate) fn v3(&self) -> Option<Arc<super::v3_presence::Client>> {
        self.v3.read().unwrap_or_else(|e| e.into_inner()).clone()
    }
    pub(crate) fn set_v3(&self, client: Arc<super::v3_presence::Client>) {
        if let Some(previous) = self
            .v3
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .replace(client)
        {
            previous.disconnect();
        }
    }
    pub fn revoke_all(&self) {
        self.terminals.clear();
        self.agent_terminals.clear();
        if let Ok(mut token) = self.revoke.lock() {
            token.cancel();
            *token = self.shutdown.child_token();
        }
    }

    pub fn goaway_receiver(&self) -> watch::Receiver<Option<String>> {
        self.goaway.subscribe()
    }

    /// Asks every session to drain (GOAWAY) before an upgrade or restart.
    pub fn send_goaway(&self, reason: &str) {
        self.goaway.send_replace(Some(reason.to_string()));
    }

    pub fn active_sessions(&self) -> usize {
        self.goaway.receiver_count()
    }

    pub fn has_active_sessions(&self) -> bool {
        self.active_sessions() > 0
    }

    pub fn shutdown(&self) {
        self.terminals.clear();
        self.agent_terminals.clear();
        self.shutdown.cancel();
    }

    #[cfg(test)]
    pub(crate) fn hold_update_activity(&self) -> Option<Activity> {
        self.updates.enter()
    }

    pub fn services(&self) -> Vec<&'static str> {
        if self.kind == NodeKind::Android {
            return self.handlers.services();
        }
        crate::node::registry::services()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::path::PathBuf;

    #[tokio::test]
    async fn with_clock_controls_ticket_expiry_checks() {
        use std::sync::atomic::{AtomicU64, Ordering};

        use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
        use base64::Engine as _;
        use base64::engine::general_purpose::URL_SAFE_NO_PAD;
        use serde_json::json;

        use crate::node::ticket::TICKET_TYPE;

        let pair = Ed25519KeyPair::from_seed_unchecked(&[41u8; 32]).unwrap();
        let mut keys = HashMap::new();
        keys.insert("k-clock".to_owned(), pair.public_key().as_ref().to_vec());

        let exp = 1_700_000_010u64;
        let header = json!({ "alg": "EdDSA", "typ": TICKET_TYPE, "kid": "k-clock" });
        let payload = json!({
            "iss": "okou-api",
            "aud": "node-clock",
            "sub": "org_1:user_1",
            "scope": ["svc:control"],
            "operations": ["meta"],
            "exp": exp,
            "jti": "clock-test-jti",
        });
        let input = format!(
            "{}.{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&header).unwrap()),
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload).unwrap()),
        );
        let sig = pair.sign(input.as_bytes());
        let ticket = format!("{input}.{}", URL_SAFE_NO_PAD.encode(sig.as_ref()));

        let clock = Arc::new(AtomicU64::new(exp - 1));
        let ctx = NodeContext::with_clock(
            NodeContextOptions {
                kind: NodeKind::Standalone,
                desktop_version: None,
                keys: TicketKeys::from_static(keys),
                directories: Arc::new(DirectoryBrowser::new(PathBuf::from("/"))),
                node_id: Some("node-clock".to_owned()),
            },
            {
                let clock = Arc::clone(&clock);
                Arc::new(move || clock.load(Ordering::Acquire))
            },
        );

        assert_eq!(ctx.now_unix(), exp - 1);
        assert!(ctx.verify_ticket(&ticket).await.is_ok());

        clock.store(exp, Ordering::Release);
        assert_eq!(ctx.now_unix(), exp);
        assert_eq!(
            ctx.verify_ticket(&ticket).await.unwrap_err(),
            TicketError::Expired
        );
    }
}
