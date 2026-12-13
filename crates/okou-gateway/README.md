# okou-node

Single-binary device host daemon for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Per-host credential enrollment** (`okou-node login`): uses Clerk's OAuth 2.0 Device Authorization Grant (`okou:gateway:host` scope, no `offline_access`) strictly in memory once during enrollment to mint a single-host `okou_gw_*` credential stored at `0600` in `~/.config/okou/gateway.json`. Revoking or deleting the host invalidates that credential immediately and never grants access to other hosts.
- **Ably Presence and notifications** keep the host online, wake the node on `pipeWake` and end its sessions on `accessRevoked`.
- **Node tunnel v2** carries `okou remote exec`, uploads, downloads, directory browsing, file search and loopback TCP forwarding. Device approval covers the whole host. The browser receives only file and metadata scopes. See the [wire contract](../../docs/node-tunnel-protocol.md).

## Install

Linux (`x86_64`, `aarch64`) and macOS (`arm64`, `x86_64`) standalone binaries (no Docker, `tar`, or Node.js required):

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-gateway/install.sh | sh
```

When upgrading, use the same install directory as before. The installer links the existing `okou-gateway` command to `okou-node` so scripts and background services keep working. Restart the service to use the new binary. Your login, service name, and `OKOU_GATEWAY_*` settings stay the same.

Release tags and asset names still use `okou-gateway`. To download a binary directly from GitHub Releases on Linux x86_64:

```bash
curl -fsSL https://github.com/okou-ai/okou/releases/download/okou-gateway-v0.62.0/okou-gateway-linux-x86_64 -o ~/.local/bin/okou-node
chmod +x ~/.local/bin/okou-node
```

Pin a version or custom install directory:

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-gateway/install.sh | sh -s -- --version 0.62.0 --dir /usr/local/bin
```

Or build from source:

```bash
cargo build --release --manifest-path crates/Cargo.toml -p okou-gateway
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
