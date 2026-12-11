//! Shared node state used by the HTTP services, tunnel sessions, and control.

use std::path::PathBuf;
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex, RwLock};

use serde::{Deserialize, Serialize};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

use crate::directories::DirectoryBrowser;
use crate::node::fs_search::WorkspaceFileIndex;
use crate::node::shell::ShellEnv;
use crate::node::ticket::{TicketClaims, TicketError, TicketKeys};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NodeKind {
    Desktop,
    Gateway,
}

impl NodeKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Desktop => "desktop",
            Self::Gateway => "gateway",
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
    /// N2: remove — authenticates the legacy `/ping`, `/directories`,
    /// `/files/search`. Clients and removal gates are stated in `legacy.rs`.
    pub local_token: Option<String>,
    pub workspaces: Vec<Workspace>,
    pub permissions: Option<Permissions>,
}

pub struct NodeContext {
    pub kind: NodeKind,
    pub node_version: String,
    pub desktop_version: Option<String>,
    /// Optional root that confines `svc:fs` on an `--allow-dir` Gateway.
    pub fs_root: Option<PathBuf>,
    pub keys: Arc<TicketKeys>,
    pub directories: Arc<DirectoryBrowser>,
    pub fs_index: Arc<WorkspaceFileIndex>,
    shell_env: tokio::sync::OnceCell<Arc<ShellEnv>>,
    state: RwLock<NodeState>,
    port: AtomicU16,
    revoke: Mutex<CancellationToken>,
    goaway: watch::Sender<Option<String>>,
    shutdown: CancellationToken,
}

pub struct NodeContextOptions {
    pub kind: NodeKind,
    pub desktop_version: Option<String>,
    pub fs_root: Option<PathBuf>,
    pub keys: Arc<TicketKeys>,
    pub directories: Arc<DirectoryBrowser>,
    pub node_id: Option<String>,
}

impl NodeContext {
    pub fn new(options: NodeContextOptions) -> Arc<Self> {
        let (goaway, _) = watch::channel(None);
        let shutdown = CancellationToken::new();
        Arc::new(Self {
            kind: options.kind,
            node_version: crate::config::GATEWAY_VERSION.to_string(),
            desktop_version: options.desktop_version,
            fs_root: options.fs_root,
            keys: options.keys,
            directories: options.directories,
            fs_index: Arc::new(WorkspaceFileIndex::default()),
            shell_env: tokio::sync::OnceCell::new(),
            state: RwLock::new(NodeState {
                node_id: options.node_id,
                ..NodeState::default()
            }),
            port: AtomicU16::new(0),
            revoke: Mutex::new(shutdown.child_token()),
            goaway,
            shutdown,
        })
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
            update(&mut state);
        }
    }

    pub fn node_id(&self) -> Option<String> {
        self.state().node_id
    }

    pub fn set_port(&self, port: u16) {
        self.port.store(port, Ordering::Release);
    }

    pub fn port(&self) -> u16 {
        self.port.load(Ordering::Acquire)
    }

    pub async fn verify_ticket(&self, ticket: &str) -> Result<TicketClaims, TicketError> {
        let Some(node_id) = self.node_id() else {
            return Err(TicketError::Invalid);
        };
        self.keys.verify(ticket, &node_id).await
    }

    /// Token that is cancelled when access is revoked or the node shuts down.
    pub fn session_token(&self) -> CancellationToken {
        match self.revoke.lock() {
            Ok(token) => token.child_token(),
            Err(_) => self.shutdown.child_token(),
        }
    }

    /// Why a cancelled session token ended: node shutdown or Ably `accessRevoked`.
    pub fn cancel_reason(&self) -> &'static str {
        if self.shutdown.is_cancelled() {
            "shutdown"
        } else {
            "access_revoked"
        }
    }

    /// Closes every tunnel session (Ably `accessRevoked`).
    pub fn revoke_all(&self) {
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

    pub fn shutdown_token(&self) -> CancellationToken {
        self.shutdown.clone()
    }

    pub fn services(&self) -> Vec<&'static str> {
        vec!["svc:meta", "svc:fs", "svc:exec", "tcp"]
    }
}
