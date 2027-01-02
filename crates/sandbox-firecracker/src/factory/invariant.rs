use sha2::{Digest, Sha256};

use crate::boot_config::{BalloonConfig, BootConfigInput, FirecrackerBootConfig};
use crate::network::{GUEST_NETWORK, generate_boot_args};

const HASH_VCPU_COUNT: u32 = 1;
const HASH_MEMORY_MB: u32 = 1;
const HASH_KERNEL_PATH: &str = "/kernel";
const HASH_ROOTFS_PATH: &str = "/rootfs";
const HASH_HOME_PATH: &str = "/home-image";
const HASH_VSOCK_PATH: &str = "/vsock";

/// Shell command executed during snapshot creation to pre-warm guest state.
/// Changing this invalidates all cached snapshots (included in [`config_hash`]).
///
/// **Note:** Do NOT wrap this in another user transition — the guest-control-server exec
/// handler already applies the sandbox credentials directly (`setgroups`,
/// `setgid`, and `setuid`) before executing an explicit non-login `/bin/sh` in
/// release builds.
/// Double-wrapping creates nested sessions where inner processes escape the
/// process group, surviving SIGKILL on timeout as orphans frozen into the
/// snapshot.
///
/// - `claude --print --verbose --output-format stream-json hi`:
///   disables telemetry, error reporting and nonessential traffic as in the
///   guest agent. Warms module loading, config parsing and API client setup
///   so the snapshot captures the relevant memory pages. Fails with
///   "Invalid API key" but still loads the complete module graph. The claude
///   binary is a Bun-compiled executable (not Node.js), so
///   `NODE_COMPILE_CACHE` has no effect.
/// - `codex ... app-server --listen stdio://`: npm `@openai/codex` uses a
///   Node.js launcher to run the native Rust CLI. Starting `app-server` with
///   updates, analytics, plugins, apps, and goals disabled and immediate stdin
///   EOF (`</dev/null`) initializes the `app-server` runtime pages without
///   credentials or spawning background plugin `git` syncs, then exits cleanly
///   before the VM is paused.
/// - `okou __agent-loop --help`: loads the installed Pi command's Node/ESM
///   module graph without Run configuration or starting an Agent session, then
///   exits before capture.
/// - `AGY_CLI_DISABLE_AUTO_UPDATE=true agy acp --disable-telemetry --include-default-customizations=false`:
///   enters the Antigravity ACP server startup path with auto-update,
///   telemetry, and default customizations disabled, observes immediate stdin
///   EOF (`</dev/null`), and exits cleanly before capture.
/// - `grok agent --no-leader stdio`: enters Grok ACP startup without a
///   shared leader or session. Disable remote fetches even without login
///   because the CLI otherwise tries to refresh the model catalog on startup.
///
/// All warmups exit before VM pause, so restored VMs retain warmed guest
/// file/page cache rather than live CLI processes or process-local JIT state.
/// Each warmup redirects stdin from `/dev/null` and output to `/dev/null` so
/// stdio servers exit deterministically and capture output stays bounded, and
/// runs in its own `(... || true)` sub-shell so a missing binary or failure on
/// one framework does not block the others from warming.
pub const PREWARM_SCRIPT: &str = "\
    (CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
        claude --print --verbose --output-format stream-json hi </dev/null >/dev/null 2>&1 || true); \
    (codex -c check_for_update_on_startup=false -c analytics.enabled=false -c features.plugins=false -c features.apps=false -c features.goals=false app-server --listen stdio:// </dev/null >/dev/null 2>&1 || true); \
    (okou __agent-loop --help </dev/null >/dev/null 2>&1 || true); \
    (AGY_CLI_DISABLE_AUTO_UPDATE=true agy acp --disable-telemetry --include-default-customizations=false </dev/null >/dev/null 2>&1 || true); \
    (GROK_DISABLE_AUTOUPDATER=1 GROK_REMOTE_FETCH=0 GROK_MEMORY=0 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
        grok agent --no-leader stdio </dev/null >/dev/null 2>&1 || true)";

/// Invariant configuration shared by all sandboxes.
///
/// These parameters affect snapshot output and are used by:
/// - [`config_hash`] — deterministic fingerprint for snapshot cache invalidation
/// - [`crate::sandbox::FirecrackerSandbox::build_config`] — fresh boot JSON configuration
/// - Snapshot creation API calls in `snapshot.rs`
///
/// Topology-owned values are serialized through the shared boot configuration
/// in [`config_hash`]. The remaining snapshot-affecting values are included
/// alongside that topology.
pub struct InvariantConfig {
    pub boot_args: String,
    pub guest_mac: &'static str,
    pub tap_name: &'static str,
    /// TAP MAC used in netns setup for ARP. Not in the Firecracker config JSON,
    /// but affects snapshot behavior (guest ARP cache is baked into the snapshot).
    pub tap_mac: &'static str,
    pub iface_id: &'static str,
    pub guest_cid: u32,
    pub balloon: BalloonConfig,
    pub prewarm_script: &'static str,
}

#[derive(serde::Serialize)]
struct ConfigHashInput<'a> {
    home_layout: &'a str,
    boot_config: &'a FirecrackerBootConfig,
    tap_mac: &'a str,
    prewarm_script: &'a str,
}

impl InvariantConfig {
    pub fn new() -> Self {
        Self {
            boot_args: generate_boot_args(),
            guest_mac: GUEST_NETWORK.guest_mac,
            tap_name: GUEST_NETWORK.tap_name,
            tap_mac: GUEST_NETWORK.tap_mac,
            iface_id: "eth0",
            guest_cid: 3,
            balloon: BalloonConfig {
                amount_mib: 0,
                deflate_on_oom: true,
                free_page_reporting: true,
                stats_polling_interval_s: 5,
            },
            prewarm_script: PREWARM_SCRIPT,
        }
    }
}

/// SHA-256 fingerprint of all sandbox-firecracker internal configuration that affects
/// snapshot output.
///
/// Derived from a canonical snapshot boot topology plus snapshot-affecting
/// invariants that are not part of the Firecracker configuration document.
///
/// This is the backing implementation for [`sandbox::SandboxFactory::config_hash`].
/// It is also available as a free function so callers that don't have a
/// factory instance (e.g. the snapshot subcommand) can compute the hash.
/// # Panics
/// Cannot panic — the hash input contains only serializable primitives,
/// strings, vectors, and structs.
#[allow(clippy::expect_used)]
pub fn config_hash() -> String {
    let invariant = InvariantConfig::new();
    let boot_config = canonical_snapshot_boot_config(&invariant);
    config_hash_for(&boot_config, invariant.tap_mac, invariant.prewarm_script)
        .expect("serialize Firecracker config hash input")
}

fn canonical_snapshot_boot_config(invariant: &InvariantConfig) -> FirecrackerBootConfig {
    FirecrackerBootConfig::new(BootConfigInput {
        invariant,
        vcpu_count: HASH_VCPU_COUNT,
        memory_mb: HASH_MEMORY_MB,
        kernel_path: HASH_KERNEL_PATH.to_owned(),
        rootfs_path: HASH_ROOTFS_PATH.to_owned(),
        home_path: Some(HASH_HOME_PATH.to_owned()),
        vsock_path: HASH_VSOCK_PATH.to_owned(),
    })
}

fn config_hash_for(
    boot_config: &FirecrackerBootConfig,
    tap_mac: &str,
    prewarm_script: &str,
) -> Result<String, serde_json::Error> {
    let input = ConfigHashInput {
        home_layout: guest_contracts::home_mount::HOME_DRIVE_LAYOUT,
        boot_config,
        tap_mac,
        prewarm_script,
    };
    let json = serde_json::to_string(&input)?;
    Ok(hex::encode(Sha256::digest(json.as_bytes())))
}

#[cfg(test)]
mod tests;
