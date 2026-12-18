//! Shared node state used by the HTTP services, tunnel sessions, and control.

use std::sync::{Arc, Mutex, RwLock};

use serde::{Deserialize, Serialize};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::fs_search::WorkspaceFileIndex;
use crate::node::shell::ShellEnv;
use crate::node::ticket::{TicketClaims, TicketError, TicketKeys, now_unix};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NodeKind {
    Desktop,
    Standalone,
    Sandbox,
}

impl NodeKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Sandbox => "sandbox",
            Self::Desktop => "desktop",
            // Tunnel v2 clients validate this wire value before opening streams.
            Self::Standalone => "gateway",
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

pub struct NodeContext {
    pub kind: NodeKind,
    worker: RwLock<Option<Arc<super::worker::Worker>>>,
    pub desktop_version: Option<String>,
    pub keys: Arc<TicketKeys>,
    pub directories: Arc<DirectoryBrowser>,
    pub fs_index: Arc<WorkspaceFileIndex>,
    pub(super) terminals: super::terminal::Hub,
    pub(crate) native_screen: watch::Sender<bool>,
    pub(crate) desktops: super::desktop::Pairings,
    shell_env: Arc<tokio::sync::OnceCell<Arc<ShellEnv>>>,
    state: RwLock<NodeState>,
    revoke: Mutex<CancellationToken>,
    v2: Mutex<CancellationToken>,
    v3: RwLock<Option<Arc<super::v3_presence::Client>>>,
    pub(super) control_revocations: watch::Sender<()>,
    pub(super) network_revocations: watch::Sender<()>,
    pub(super) agent_revocations: watch::Sender<()>,
    pub(super) resources: Arc<super::resources::Resources>,
    goaway: watch::Sender<Option<String>>,
    shutdown: CancellationToken,
    clock: Arc<dyn Fn() -> u64 + Send + Sync>,
}

#[derive(Clone, Default)]
pub(super) struct WorkerCaches {
    pub fs_index: Arc<WorkspaceFileIndex>,
    pub shell_env: Arc<tokio::sync::OnceCell<Arc<ShellEnv>>>,
    pub resources: Arc<super::resources::Resources>,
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
        Self::with_caches(options, WorkerCaches::default())
    }

    pub fn with_clock(
        options: NodeContextOptions,
        clock: Arc<dyn Fn() -> u64 + Send + Sync>,
    ) -> Arc<Self> {
        Self::new_inner(options, WorkerCaches::default(), clock)
    }

    pub(super) fn with_caches(options: NodeContextOptions, caches: WorkerCaches) -> Arc<Self> {
        Self::new_inner(options, caches, Arc::new(now_unix))
    }

    fn new_inner(
        options: NodeContextOptions,
        caches: WorkerCaches,
        clock: Arc<dyn Fn() -> u64 + Send + Sync>,
    ) -> Arc<Self> {
        let (goaway, _) = watch::channel(None);
        let shutdown = CancellationToken::new();
        Arc::new(Self {
            kind: options.kind,
            worker: RwLock::default(),
            desktop_version: options.desktop_version,
            keys: options.keys,
            directories: options.directories,
            fs_index: caches.fs_index,
            terminals: Default::default(),
            native_screen: watch::channel(false).0,
            desktops: Default::default(),
            shell_env: caches.shell_env,
            state: RwLock::new(NodeState {
                node_id: options.node_id,
                ..NodeState::default()
            }),
            control_revocations: watch::channel(()).0,
            network_revocations: watch::channel(()).0,
            agent_revocations: watch::channel(()).0,
            resources: caches.resources,
            revoke: Mutex::new(shutdown.child_token()),
            v2: Mutex::new(shutdown.child_token()),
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

    pub fn set_worker(&self, worker: Option<Arc<super::worker::Worker>>) {
        *self.worker.write().unwrap_or_else(|e| e.into_inner()) = worker;
    }
    pub(super) fn worker(&self) -> Option<Arc<super::worker::Worker>> {
        self.worker
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }
    pub fn node_version(&self) -> String {
        self.worker().map_or_else(
            || crate::config::NODE_VERSION.into(),
            |worker| worker.version.clone(),
        )
    }

    pub async fn verify_ticket(&self, ticket: &str) -> Result<TicketClaims, TicketError> {
        let Some(node_id) = self.node_id() else {
            return Err(TicketError::Invalid);
        };
        self.keys
            .verify_with_clock(ticket, &node_id, || self.now_unix())
            .await
    }

    /// Token that is cancelled when access is revoked or the node shuts down.
    pub fn session_token(&self) -> CancellationToken {
        match self.revoke.lock() {
            Ok(token) => token.child_token(),
            Err(_) => self.shutdown.child_token(),
        }
    }

    /// Why a cancelled session token ended: node shutdown or rendezvous `accessRevoked`.
    pub fn cancel_reason(&self) -> &'static str {
        if self.shutdown.is_cancelled() {
            "shutdown"
        } else {
            "access_revoked"
        }
    }

    /// Cancel sessions without a signed owner claim, on either transport.
    pub fn revoke_agents(&self) {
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
    pub(super) fn v2_session(&self) -> CancellationToken {
        self.v2
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .child_token()
    }
    pub(super) fn disconnect_v2(&self) {
        self.desktops.clear();
        let mut v2 = self.v2.lock().unwrap_or_else(|e| e.into_inner());
        v2.cancel();
        *v2 = self.shutdown.child_token();
    }
    pub fn revoke_all(&self) {
        self.disconnect_v2();
        self.terminals.clear();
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
        self.desktops.clear();
        self.terminals.clear();
        self.shutdown.cancel();
    }

    pub fn shutdown_token(&self) -> CancellationToken {
        self.shutdown.clone()
    }

    pub fn services(&self) -> Vec<&'static str> {
        crate::node::registry::services()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::path::PathBuf;

    #[test]
    fn with_caches_shares_fs_index_shell_env_and_resources() {
        let caches = WorkerCaches::default();
        let make = || {
            NodeContext::with_caches(
                NodeContextOptions {
                    kind: NodeKind::Standalone,
                    desktop_version: None,
                    keys: TicketKeys::from_static(HashMap::new()),
                    directories: Arc::new(DirectoryBrowser::new(PathBuf::from("/"))),
                    node_id: Some("node-1".to_owned()),
                },
                caches.clone(),
            )
        };
        let first = make();
        let second = make();
        assert!(Arc::ptr_eq(&first.fs_index, &second.fs_index));
        assert!(Arc::ptr_eq(&first.shell_env, &second.shell_env));
        assert!(Arc::ptr_eq(&first.resources, &second.resources));
    }

    #[tokio::test]
    async fn with_clock_controls_ticket_expiry_checks() {
        use std::sync::atomic::{AtomicU64, Ordering};

        use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
        use base64::Engine as _;
        use base64::engine::general_purpose::URL_SAFE_NO_PAD;
        use serde_json::json;

        use crate::node::ticket::{SCOPE_META, TICKET_TYPE};

        let pair = Ed25519KeyPair::from_seed_unchecked(&[41u8; 32]).unwrap();
        let mut keys = HashMap::new();
        keys.insert("k-clock".to_owned(), pair.public_key().as_ref().to_vec());

        let exp = 1_700_000_010u64;
        let header = json!({ "alg": "EdDSA", "typ": TICKET_TYPE, "kid": "k-clock" });
        let payload = json!({
            "iss": "okou-api",
            "aud": "node-clock",
            "sub": "org_1:user_1",
            "scope": [SCOPE_META],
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
