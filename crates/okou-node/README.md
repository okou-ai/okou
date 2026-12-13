# okou-node

Single-binary device host daemon for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Per-host credential enrollment** (`okou-node login`): uses Clerk's OAuth 2.0 Device Authorization Grant without `offline_access` strictly in memory once during enrollment to mint a single-host `okou_gw_*` credential stored at `0600` in `~/.config/okou/node.json`. Revoking or deleting the host invalidates that credential immediately and never grants access to other hosts.
- **Ably Presence and notifications** keep the host online, wake the node on `pipeWake` and end its sessions on `accessRevoked`.
- **Node tunnel v2** carries `okou remote exec`, uploads, downloads, directory browsing, file search and loopback TCP forwarding. A new standalone host is private. Where team sharing is enabled, the owner can share it with the organization or selected members. Members grant their own agent permissions per service. Managed transfers require file and command access. Remote desktop stays with the owner. See the [wire contract](../../docs/node-tunnel-protocol.md).

By default `okou-node run` is shareable with local activity logging off. Use
`--no-shareable` to disable sharing and `--activity-log` to opt into local
records independently. A shareable node uses the relay even for its owner.
It receives no chat titles, thread IDs or request reasons. Files, commands,
credentials and process output on this machine may be visible to anyone with
shell access. Choose a dedicated account and review local secrets before sharing.

## Install

Linux (`x86_64`, `aarch64`) and macOS (`arm64`, `x86_64`) standalone binaries (no Docker, `tar`, or Node.js required):

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh
```

For upgrades, use the same install directory to preserve existing scripts and service definitions. Restart the service after installing. New installations use `~/.config/okou/node.json`. Existing installations reuse the previous configuration file and service name.

To pin a version or change the install directory, pass `--version` or `--dir` to the installer. Release tags use `okou-node-v<version>` and assets use `okou-node-<os>-<arch>`.

Or build from source:

```bash
cargo build --release --manifest-path crates/Cargo.toml -p okou-node
install -m 755 crates/target/release/okou-node ~/.local/bin/okou-node
```

## Usage

```bash
# 1. Authorize this host via browser device flow
okou-node login

# 2. Run in the foreground
okou-node run

# 3. Or install as a user service (systemd on Linux, launchd on macOS)
okou-node install

# Inspect status or clear local credentials
okou-node status
okou-node logout
```
