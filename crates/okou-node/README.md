# okou-node

Single-binary device host daemon for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Per-host credential enrollment** (`okou-node login`): uses Clerk's OAuth 2.0 Device Authorization Grant without `offline_access` strictly in memory once during enrollment to mint a single-host `okou_gw_*` credential stored at `0600` in `~/.config/okou/node.json`. Revoking or deleting the host invalidates that credential immediately and never grants access to other hosts.
- **Ably Presence and notifications** keep the host online, wake the node on `pipeWake` and end its sessions on `accessRevoked`.
- **Node tunnel v2** carries `okou remote exec`, uploads, downloads, directory browsing, file search and loopback TCP forwarding. A new standalone host is private. Where team sharing is enabled, the owner can share it with the organization or selected members. Members grant their own agent permissions per service. Managed transfers require file and command access. Current sharing recipients can view and control the desktop via VNC in the web app. See the [wire contract](../../docs/node-tunnel-protocol.md).

By default `okou-node run` is shareable with local activity logging off. Use
`--no-shareable` to disable sharing and `--activity-log` to opt into local
records independently. Shareable nodes never listen on loopback. With WebRTC enabled, owners and
members can connect directly or use the relay. Revocation blocks new grants and
renewals. A running direct session may survive a Worker revocation until expiry.

Sharing includes the local shell. Members can open, watch, take over and end
existing terminals under the account running the node. Closing the browser or
losing the link leaves the shell running. End the terminal to close it.
It receives no chat titles, thread IDs or request reasons. Files, commands,
credentials and process output on this machine may be visible to anyone with
shell access. Choose a dedicated account and review local secrets before sharing.

## Delegated pipe (beta)

An authorized Sandbox can stream a JWT to a trusted client on A. Set `B` to
the target connection UUID and `A` to the SSH destination. Use an authenticated
channel and keep the ticket out of logs, arguments and shell history.

```sh
okou remote delegate --connection-id "$B" --services tcp |
  ssh -T "$A" okou-node pipe 8080 --connection-id "$B" --target tcp://127.0.0.1:8000
```

On A, connect to `127.0.0.1:8080` to reach B's loopback port 8000.
Web sessions can request the same ticket with
`POST /api/node-tunnel/delegate` and a JSON body containing `connectionId` and
`services`. Send the returned `ticket` on stdin immediately. The host waits
up to 90 seconds for pairing. The JWT is a bearer credential for one pipe,
one destination and the listed scopes. It expires within five minutes or at
the earliest permission deadline. A cannot renew it.

Use `tcp` for loopback IP targets on B, or pass a service name such as
`svc:meta`, `svc:fs`, `svc:resources` or `svc:exec` as the target. Service HTTP requests must
also carry the same JWT as a bearer token. Meta and file scopes require file
access, TCP requires forwarding, resources requires device usage access, and exec requires command access. Each scope
is checked independently. Revoking any included permission closes the pipe.

For delegated connections, WebRTC can carry new streams once
ready. The authenticated relay remains connected for revocation and fallback.
Both nodes need delegation support. Older managed nodes support direct delegation only for the owner.

## Install

Linux (`x86_64`, `aarch64`) and macOS (`arm64`, `x86_64`) standalone binaries (no Docker, `tar`, or Node.js required):

```bash
curl -fsSL https://raw.githubusercontent.com/okou-ai/okou/main/crates/okou-node/install.sh | sh
```

For upgrades, use the same install directory to preserve existing scripts and service definitions. Restart the service after installing. New installations use `~/.config/okou/node.json`. Existing installations reuse the previous configuration file and service name.

To pin a version or change the install directory, pass `--version` or `--dir` to the installer (or set `OKOU_NODE_VERSION` / `OKOU_NODE_INSTALL_DIR`). Release tags use `okou-node-v<version>` and assets use `okou-node-<os>-<arch>`.

Unpinned default installs resolve the latest version from `.release-please-manifest.json` and, if that release's assets are still publishing (HTTP 404 or missing platform asset), fall back to the newest published stable `okou-node-v*` release via the GitHub tag refs API. Pinned installs (`--version` / `OKOU_NODE_VERSION`), explicit `OKOU_NODE_BASE_URL`, non-404 errors, and checksum mismatches always fail closed. Override URLs (`OKOU_NODE_MANIFEST_URL`, `OKOU_NODE_RELEASE_URL_PREFIX`, `OKOU_NODE_REFS_URL`, `OKOU_NODE_BASE_URL`) are documented in `install.sh --help`.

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

On macOS, follow the commands printed by `okou-node install` to start and
inspect the agent. Stop any foreground node first. An SSH-only session uses
the Background agent in `user/<uid>`. A graphical session uses Aqua in
`gui/<uid>`. The agent runs under the installing user and requires that
user's launchd domain to exist. Installing a user agent does not guarantee
startup before login after a reboot.

## Updates

The official unpinned installer enables background updates for the user service.
After upgrading from an older release, run `okou-node install` again and reload
the service once to pick up the new launch arguments. Pinned and custom-source
installations default to manual updates. Foreground runs never replace themselves.

```sh
okou-node update --check
okou-node update           # request a live update, or install when stopped
okou-node update --disable
okou-node update --enable
okou-node status
```

The service checks at startup and about every six hours. It verifies the
GitHub Actions release workflow's Sigstore provenance and platform checksum,
then probes the new worker before replacing the executable. Both versions
need the same private worker protocol. Failure before promotion leaves the
existing release in place. An unexpected worker exit routes future requests
back to the resident version. Interrupted operations are never replayed.

New tunnel requests for execution, files and resources use the new worker.
Open streams finish on their original worker. Registration, transport, TCP,
terminal sessions and direct loopback HTTP stay with the running supervisor
until the next service start. A server minimum version can still require a
full restart. Okou Desktop updates its signed bundle with Sparkle and waits
for idle before an optional background relaunch.
