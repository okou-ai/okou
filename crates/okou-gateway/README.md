# okou-gateway

Single-binary device host daemon for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Clerk OAuth Device Flow login** (`okou-gateway login`): uses Clerk's OAuth 2.0 Device Authorization Grant (`okou:gateway:host` scope + `offline_access` refresh tokens) so credentials are scoped strictly to `/api/computer-use/hosts/*` and refresh automatically.
- **Ably Presence & Realtime command notifications**: stays online via `presenceOnly` mode without high-frequency heartbeats.
- **Desktop Shell (`shell.*`)**: persistent interactive PTY sessions (`bash` and `zsh`) with fd-3 metadata hooks and session-scoped process cleanup that preserves detached `setsid` jobs.
- **Directory browsing (`directories.list`)**: enables local-development directory binding.
- **Built-in Pipe host (`okou-gateway pipe-host`)**: loopback-only multiplexed WebSocket relay client compatible with `okou pipe forward`, eliminating the Node.js 22+ host dependency.

## Install

Linux (`x86_64`, `aarch64`) and macOS (`arm64`, `x86_64`) standalone binaries (no Docker, `tar`, or Node.js required):

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-gateway/install.sh | sh
```

Or download a binary directly from GitHub Releases (for example Linux x86_64):

```bash
curl -fsSL https://github.com/okou-ai/okou/releases/download/okou-gateway-v0.62.0/okou-gateway-linux-x86_64 -o ~/.local/bin/okou-gateway
chmod +x ~/.local/bin/okou-gateway
```

Pin a version or custom install directory:

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-gateway/install.sh | sh -s -- --version 0.62.0 --dir /usr/local/bin
```

Or build from source:

```bash
cargo build --release --manifest-path crates/Cargo.toml -p okou-gateway
install -m 755 crates/target/release/okou-gateway ~/.local/bin/okou-gateway
```

## Usage

```bash
# 1. Authorize this host via browser device flow
okou-gateway login

# 2. Run in the foreground
okou-gateway run

# 3. Or install as a user service (systemd on Linux, launchd on macOS)
okou-gateway install

# Inspect status or clear local credentials
okou-gateway status
okou-gateway logout
```
