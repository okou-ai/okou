# okou-node

Single-binary device host and outbound client for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Per-host credential enrollment** (`okou-node login`): uses Clerk's OAuth 2.0 Device Authorization Grant without `offline_access` strictly in memory once during enrollment to mint a single-host `okou_gw_*` credential stored at `0600` in `~/.config/okou/node.json`. Revoking or deleting the host invalidates that credential immediately and never grants access to other hosts.
- **Presence** uses an authenticated Ably channel. The Node synchronizes access versions with the API on attach, on notifications and while sessions are active.
- **Node tunnel v3** carries `okou remote exec`, uploads, downloads, directory browsing, file search and loopback TCP forwarding. A new standalone host is private. Where team sharing is enabled, the owner can share it with the organization or selected members. Members grant their own agent permissions per service. Managed transfers require file and command access. Current sharing recipients can view and control the desktop in the web app through a signed stream grant on a QUIC session. See the [wire contract](../../docs/node-tunnel-protocol.md).

By default `okou-node run` is shareable with local activity logging off. Use
`--activity-log` to opt into local records. Owners and
members can connect directly or use the relay. Revocation blocks new grants and
renewals. The host checks access versions before admission and closes affected sessions when it observes revocation.

Sharing includes the local shell. Members can open, watch, take over and end
existing terminals under the account running the node. Closing the browser or
losing the link leaves the shell running. End the terminal to close it.
It receives no chat titles, thread IDs or request reasons. Files, commands,
credentials and process output on this machine may be visible to anyone with
shell access. Choose a dedicated account and review local secrets before sharing.

The standalone node credential is bound to one connection. The server uses
the connection ID for presence and relay credentials. The node cannot use
that credential to retrieve Clerk user or organization IDs, list assigned
workspace paths, or sync skills. A user session handles workspace sync.

## Add a host from an MCP client

Use `remote_enroll` when the user asks to add a specific Linux or macOS
computer. The MCP client needs `okou:remote:read` and `okou:remote:connect`.
Run the commands as the intended user on that computer. If the client has
no shell there, the user can run the commands locally.

1. Call `remote_enroll` with `{}`. Run `inspect` to install the CLI if needed
   and check its status. Skip login for an enrolled host.
2. On a new host, run `login` and keep it running. Show the user the link
   and code from `okou-node login`. They must approve with the same account
   and organization. Stop on denial, expiry or failure. The host credential
   stays on the computer.
3. Pass only the `Connection ID` from the status output to `remote_enroll` as
   `{"connectionId":"<uuid>"}`. After verifying ownership, the tool returns
   `install` for a newly enrolled host. Run it once on the same computer.
4. Check local status for a connected background service and repeat the
   call with the same `connectionId` to verify `online`. A container may be online
   only while the foreground process runs. For an offline existing host,
   check `okou-node doctor` before making changes.

Match `connectionId` to `connections[].id` in `remote_list` to find the device.
Enrollment grants no Control or Network access. Follow the connection
flow below to request those permissions.

## Connect from an MCP client

Use this mode on the computer running Claude Code or Codex. It needs an
authenticated Okou MCP client and an online target device. The local CLI
does not enroll a host, read a host credential or need a personal API token.

1. Call `remote_setup` for installation instructions. Install with
   `curl -fsSL https://node.okou.ai | sh -s -- --install-only`.
2. Call `remote_list`. Select the intended device ID and either `control` or
   `network`. For `ask`, call `remote_request_access` with the device ID,
   service and reason. Show the returned URL to the user. Pass the returned
   `actionId` to `remote_list` to check this request's status. Wait while
   `pending` and stop on `denied`. A device policy of `ask` does not tell you
   whether a request was denied. After `approved`, confirm current access with
   `remote_list` without arguments.
3. Run `okou-node connect mac`. Send the returned `challenge` to
   `remote_connect` with the exact `deviceId` and `service`. Within five
   minutes, pass only the returned `permit` on standard input to
   `okou-node connect mac --authorize`. Keep the permit out of command
   arguments, logs and shell history.
4. Run commands against the local name. Use a distinct name per device
   and service. The examples assume a Control alias `mac` and Network
   alias `net`.

```sh
okou-node connections
okou-node exec mac 'git status --short'
okou-node exec mac 'make test' --background
okou-node jobs mac
okou-node logs mac "$JOB_ID"
okou-node upload mac ./patch.diff /tmp/
okou-node download mac /tmp/report.txt ./report.txt
okou-node fs mac list /tmp
okou-node fs mac search /tmp report
okou-node fs mac read /tmp/report.txt
okou-node terminal mac create
okou-node terminal mac send "$PTY_ID" 'pwd' --enter
okou-node terminal mac read "$PTY_ID"
okou-node terminal mac close "$PTY_ID"
okou-node desktop mac session start --name review --no-trace
okou-node desktop --session "$SID" mac status
okou-node desktop --session "$SID" mac snapshot -i
okou-node desktop mac session end "$SID"
okou-node browser mac profiles
okou-node browser mac tabs "$PROFILE_ID"
okou-node browser mac snapshot "$PROFILE_ID" "$TAB_ID"
okou-node agent mac list
okou-node agent mac send "$SESSION_NAME" 'Check the CI result' --enter
okou-node resources mac
okou-node pipe net open 127.0.0.1:3000
okou-node pipe net list
okou-node pipe net close "$PIPE_ID"
okou-node disconnect net
okou-node disconnect mac
```

`attach` streams newline-delimited JSON until the viewer disconnects.
`read` returns one snapshot. `send` reports queue acceptance. Check the
result before sending another instruction. The device needs the corresponding
helper for `desktop`, the extension for `browser` and local coding Agent
tools for `agent`. Use `--help` for each command. Uploads and downloads
stream regular files. Downloads require a new destination path.

A refused connection, a target timeout or a TCP reset affects only that client.
`pipe net list` reports the most recent client error in `lastConnectionError`.
Session loss or a failed authorization renewal closes the pipe.

Each alias owns an in-memory worker and a private local socket. Commands
open operation-specific tunnels. The worker renews tickets for active
streams within the grant lifetime. After expiry, connect again through MCP.
A disconnect closes local streams and discards job handles and credentials.
Remote jobs, terminals and Agents can continue running. Use `kill`,
`terminal close` or `agent stop` before disconnecting to stop them.

## Embedded Android host

The Rust library exposes [`node::embedded::Host`](src/node/embedded.rs) for a
single app-owned session. There is no Android CLI, browser loopback listener
or built-in file or network handler on this path.

1. Create an `IrohIdentity::ephemeral()` and send its `registration(installation_id)`
   proof through the app's authenticated registration API. The proof needs no
   listener or direct addresses.
2. Call `Host::start` with the same identity, registered node ID, presence channel,
   ticket keys, endpoint configuration and handlers. Set `relay_only` and supply
   the authorized relays when direct traffic is unavailable. Publish the bound
   host's `registration(installation_id)` immediately. A stable address might
   never trigger an `AddressChanged` event.
3. Drive `next_event` while the host is running. Reply to `RealtimeToken` and
   `Access` with the JSON responses from `realtime-token` and `v3-access` for
   this registration. Drop the sender on a transient error. If the API rejects
   host authority or the registration generation, immediately call `shutdown`.
   Pass refreshed relay credentials to `configure_relays`. Republish the host's
   registration when it returns `Ok(true)` or on `AddressChanged`. The configured
   relay URLs alone do not establish connectivity.
4. Keep polling after `Offline` so a temporary disconnect can recover. When
   `next_event` returns `None`, the subscription has ended. Await `shutdown`
   before starting another session. Use a new identity each time.

Only versioned, non-shared Run sessions can reach the handlers. The signed
operation and the matching local handler are both required. `Handlers::default()`
denies all streams. A file handler must enforce the user's local selection.
A TCP handler must authorize the exact numeric address and port and connect
on the approved network. Cancellation drops the handler future, so keep
resources and work within that future.

## Native remote desktop on Linux

When the node starts in an X11 or Wayland session, you and authorized
sharing recipients can view and control the logged-in desktop. Start
`okou-node run` from that session or ensure the systemd user service inherits
its display and D-Bus environment. Restart the service after changing its
environment.

The helper uses the distribution's `/usr/bin/python3`, PyGObject and GStreamer.
On Ubuntu, install the following packages.

```sh
sudo apt install python3-gi python3-gst-1.0 gstreamer1.0-plugins-base \
  gstreamer1.0-plugins-good gstreamer1.0-plugins-ugly libxtst6 libxss1 libxfixes3 libxrandr2 gir1.2-gdkpixbuf-2.0
```

A new connection requests display wake through X11 (including DPMS where
enabled) or GNOME Mutter on Wayland. Other Wayland compositors may require
local wake. The machine must already be running. The helper cannot wake a
suspended host or unlock a session.

During capture, the helper asks the desktop portal to inhibit idle and suspend.
On systems without the portal, it requests an idle inhibitor from logind.
X11 also uses libXss to pause screen blanking for the connection. These
requests end with the helper and leave the configured timeouts unchanged.

X11 uses ximagesrc and XTest. RandR 1.5 enables display selection and hotplug.
The separately installed GDM helper continues to serve the login desktop
as one X root until sign-in. For optional clipboard sharing, install
`gir1.2-gtk-3.0`. Sharing requires an active, unlocked X11 user session
on seat0 with a matching display and a logind lock state. It is disabled
on the login screen and on Wayland.

On GNOME Wayland, install
`gstreamer1.0-pipewire`, `xdg-desktop-portal` and `xdg-desktop-portal-gnome`.
Approve the system prompt on the host and select the monitors to share with
keyboard and pointer access. Switch between granted monitors in the viewer.
Reconnect to authorize an additional monitor. If the source changes size
or its aspect ratio no longer matches the grant, the session ends to
prevent misplaced clicks. Reconnect to obtain the new coordinates.
A compositor without a RemoteDesktop portal cannot provide this session.
Headless hosts still need a graphical session.
Linux requires H.264 support in the viewer and either `x264enc` or
`openh264enc` on the host. The helper prefers `x264enc` from plugins-ugly.
For OpenH264, use a distribution build of `gstreamer1.0-plugins-bad` with
`openh264enc`. The node only spawns the helper for an authenticated session.

When controlling with a mouse, the browser moves the pointer locally.
X11 uses XFixes for the shape and hotspot. Wayland uses the screen cast
portal’s cursor metadata with GStreamer 1.20 or newer, GdkPixbuf and
`gdkpixbufoverlay`. The portal must support mapped RGB frames through
PipeWire. Observers and touch clients see the pointer in the video.
Portals that only provide an embedded pointer keep that mode. On those
hosts an embedded pointer can trail the local arrow.

### Optional X11 login screen on a dedicated Ubuntu workstation

This requires GDM on seat0, a running X11 greeter on display `:0` and
systemd with a lingering user manager. The Linux node advertises desktop
video before login when its account owns the private systemd socket.
The socket activates a separate helper as `gdm`. The node stays under
its normal account and never receives GDM's Xauthority.

**Review sharing first.** All processes running as the selected account,
including anyone with shell access, can view and control the greeter.
Anyone authorized to control this node's desktop can interact with the
login screen. Use a dedicated, trusted account on a single-user machine.
Leave this disabled on multi-user or untrusted shared hosts.

After installing the dependencies above, run `okou-node install --login-screen` as the
enrolled user in an interactive terminal. On a machine with GDM and sudo,
the installer offers to enable remote access to the X11 login screen.
Choose **yes** to authorize setup through sudo. The command installs
the bundled helper and systemd units, limits the socket to your
account, enables lingering and restarts the node. Restarting interrupts
active node connections. The node continues running as your user.

Press Enter to skip this step. Without sudo, on authorization failure,
or during a noninteractive install, ordinary user service installation
continues. Run `okou-node install --login-screen` interactively later to opt in.
`install --no-start` only writes the user service definition.
An existing private socket for your account skips the prompt.

A seat change closes the video stream. Reopen Desktop after login to
pair with the enrolled user's active session. Other accounts are refused.
The user manager must have the current graphical environment. A Wayland
greeter is unsupported. The node still uses the portal for a logged-in
Wayland session.

If the dashboard requests an update, run `okou-node update` locally.
The service reconnects and advertises its updated screen capabilities.

To revoke login screen access, run
`sudo systemctl disable --now okou-gdm-screen.socket` and restart the user
service. Removing the user service alone leaves system-level access in
place. Disable lingering only if no other services need it.

Run the Linux screen and clipboard tests on Ubuntu with the capture
dependencies, `python3-dbus`, `dbus-daemon`, `xvfb`, `xauth`, `x11-xserver-utils`, `xclip`, `ffmpeg`
and `gir1.2-gtk-3.0` installed.

```sh
dbus-run-session -- xvfb-run -a /usr/bin/python3 -I linux/test_screen.py
```

## Install

Run this as the account that will host the node. Ordinary setup needs no sudo.

```sh
curl -fsSL https://node.okou.ai | sh
```

In a terminal the installer starts `okou-node setup`. Sign in using the browser
link (another device works over SSH), check the code and choose whether to run
in the background. The setup command reuses an existing enrollment and shows
status without interrupting a running node. A connected user service can keep
running after you close the terminal. Desktop checks are optional.
Set `LC_MESSAGES=zh_CN.UTF-8` in your environment for Chinese setup prompts.

For unattended installation use `curl -fsSL https://node.okou.ai | sh -s -- --install-only`.
CI and sessions without a controlling terminal also skip interactive setup.
The separate `okou-node login`, `okou-node install` and foreground
`okou-node run` commands remain available. Service installation waits up to
30 seconds for a new, matching process to connect. Use `okou-node status`
for a summary or `okou-node status --verbose` for configuration, identity and
runtime details. Redirected status output keeps the detailed format.

If your shell cannot find the command, run `~/.local/bin/okou-node doctor`.
Setup and `doctor --fix` can offer to add the default directory to PATH
for Bash or Zsh. Only an explicit yes changes the displayed startup file.
Open a new terminal afterwards. To undo, remove the marked Okou Node block.
Custom locations, unsupported shells and conflicting commands require manual
PATH configuration.

- **macOS** uses launchd. An SSH-only session uses Background in
  `user/<uid>`. A desktop session uses Aqua in `gui/<uid>`. A user agent
  requires its launchd domain and cannot guarantee startup before the first
  login after a reboot.
- **Linux with a systemd user manager** uses `systemctl --user`. This includes
  typical Ubuntu, Debian, Fedora, Rocky Linux, AlmaLinux and Amazon Linux
  installations. If logout stops the service, check
  `loginctl show-user "$USER" -p Linger`. Where permitted,
  `loginctl enable-linger "$USER"` keeps the user manager available after
  logout and starts it at boot. Only the optional login screen setup enables lingering.
- **Linux containers without a systemd user manager**: when `install` detects
  a container, it starts the enrolled node in the foreground. It writes no
  service file and stays attached until stopped. Keep the terminal open or
  use `okou-node run` as the container command with the same configuration.
- **Other hosts without a user manager** (for example WSL without systemd):
  use `~/.local/bin/okou-node run` in the foreground or supervise
  that command with the environment's process manager. Keep the terminal
  open for a foreground run. Stop the foreground node before installing a
  background service.

`okou-node uninstall` stops and removes the user service. It keeps your CLI,
enrollment and sharing settings. If the service manager fails to stop the job,
the command reports the error and keeps the definition for troubleshooting.

Before signing out or switching accounts, stop the background service with
`okou-node uninstall`, then run `okou-node logout`. Logout clears the saved
credential even if the server is unreachable. It does not stop a running
process. Run `okou-node install` after signing in again.

For configuration management, `install --no-start` writes the definition
without contacting a service manager to start the node. When using a custom
config path, configure the service environment explicitly.

### Check and repair a node

Run `okou-node doctor` for read-only diagnostics. It checks the credential
file, enrollment, running identity and connection before asking the running
host about its desktop session over a same-user Unix socket. A terminal's
privacy permissions can differ from those of a user service. A stopped or
older service cannot provide a live permission report.

`okou-node doctor --fix` can restrict a private config file to mode 0600
and start a failed, enabled user unit. It never logs in, replaces a running
instance, grants access, installs system packages or changes the sharing
policy. Repeat the command to check the result. Exit status 0 means all
applicable checks passed, 1 means action is needed, and 2 means the check
could not finish. A headless Linux node can pass without a desktop. With a
display, checks cover the service's X11 or Wayland environment, video
dependencies and optional agent-desktop integration. The Wayland portal
can still require approval at connection time.

Both `okou-node run` and the installed macOS service use the signed
**Okou Node.app** in release builds. The installed LaunchAgent starts the
app executable directly so macOS attributes Accessibility and Screen
Recording to the same app shown in System Settings. On service startup,
the app verifies the external CLI signature before asking the CLI to
refresh the bundle and helpers after an update. Full Desktop installations continue
using **Okou.app**. When both hosts are active, doctor reports each independently.

If doctor reports a LaunchAgent that starts the CLI, rerun `okou-node install`
locally with the original options when idle. Reinstalling reloads the agent
and interrupts current connections. If an old LaunchAgent runs in foreground
mode, run `okou-node uninstall` first to unload it. Stop any separately started
foreground process in its own terminal. After installing, run `okou-node doctor --fix`. A grant
for the CLI does not transfer to the app. Review both permissions on
**Okou Node.app**.

Install outside temporary folders. On macOS the standalone host registers
its bundle with Launch Services. Before offering the permission guide,
doctor checks that macOS resolves the bundle ID to the running copy.
If the path differs, check for duplicate installs. Run `doctor --fix` to
refresh registration. Ad hoc test builds have separate privacy identities
and require their own grants.

During interactive installation, review the macOS permission guide on
the logged-in desktop. Accessibility enables GUI control. Screen Recording
enables screenshots and capture. Remote Desktop requires both. Current
sharing recipients can access the desktop subject to the existing access
policy. After SSH or unattended setup, run `okou-node doctor --fix` locally
as the same user. Select the application identified by the running host
in **System Settings → Privacy & Security**. If the recording pane has
two sections, enable the app in the upper **Screen & System Audio Recording**
section. **System Audio Recording Only** cannot capture the screen.
Return to the terminal to recheck. The signed helper listens for permission,
console and wake changes. Each notification and each `okou-node doctor --fix`
recheck triggers a fresh probe. If the observer fails, Node disables remote
desktop and leaves the other services running. Restart Node when idle to
restore observation.

A locked session limits GUI automation. Locking alone does not revoke
screen capture. Unlock locally before resuming automation. The diagnostic
probe never captures a frame or sends input. To check reconnect behavior,
connect in Web Desktop while logged in, lock locally, disconnect and open a
new session. Verify fresh frames, then unlock locally and check pointer,
keyboard and automation in a disposable window. Startup disk unlock and
the first login after boot are outside this workflow.

### Troubleshooting

If startup or connection verification fails, inspect the service logs and
run `okou-node status` again. A network timeout can leave the process
running and retrying. On macOS use `tail -n 30 ~/Library/Logs/Okou/node.stderr.log`.
On Linux use `journalctl --user -u okou-node.service -n 30`.

### Installation options

Standalone binaries support Linux (`x86_64`, `aarch64`) and macOS
(`arm64`, `x86_64`). No Docker, `tar`, or Node.js is required.

For upgrades, use the same install directory to preserve existing scripts and service definitions. After replacing the binary with the shell installer, rerun `okou-node install`. The default configuration is `~/.config/okou/node.json`. If only `gateway.json` exists in the same directory, `run`, `install`, `login`, `logout`, and `doctor --fix` move it to `node.json` without changing the installation ID. Migration waits until the previous runtime and updater have released their locks. `status` and `doctor` can read the old file in place. An explicit `OKOU_NODE_CONFIG` disables migration.

To choose a version for this installation or change the install directory, pass `--version` or `--dir` to the installer (or set `OKOU_NODE_VERSION` / `OKOU_NODE_INSTALL_DIR`). Releases are published under `https://static.okou.io/node-updates/okou/releases/v<version>/` with assets named `okou-node-<os>-<arch>`.

By default the installer resolves the latest version from `https://static.okou.io/node-updates/okou/manifest.json` (which is updated atomically only after release assets are uploaded and verified). Invalid manifests, HTTP errors, missing platform assets, and checksum mismatches always fail closed. Override URLs (`OKOU_NODE_MANIFEST_URL`, `OKOU_NODE_RELEASE_URL_PREFIX`, `OKOU_NODE_BASE_URL`) are documented in `install.sh --help`.

The version and download URLs apply only to this installation. Later [updates](#updates) use the official release feed and can replace a version you selected or downloaded from a custom source.

Or build from source:

```bash
cargo build --release --manifest-path crates/Cargo.toml -p okou-node
install -m 755 crates/target/release/okou-node ~/.local/bin/okou-node
```

## Compare tree transfers

Run [benchmark-tree.py](scripts/benchmark-tree.py) manually from the repository
root on Linux with Python 3.11+, rsync 3.2.7, the packaged CLI and a release
build of `okou-node` on both ends. Use an isolated test connection with file
and command access to the **same machine and temporary paths**. Keep at least
2.5 GiB free. The script checks a shared file before transferring repository
data. It needs the Git objects for `fd376ec3b2`, `9d30f9b248` and `4a1a54badb`.

```bash
export OKOU_NODE_BIN="$PWD/crates/target/release/okou-node"
bench=crates/okou-node/scripts/benchmark-tree.py
for sample in full small; do
  python3 "$bench" --connection-id "$CONNECTION_ID" --sample "$sample" --repeats 3
done
python3 "$bench" --connection-id "$CONNECTION_ID" --sample archive --directions download --runs 4
```

Run once over direct UDP, then repeat on a relay-only test connection shaped
externally to 100 Mbit/s and 20 ms added RTT. Use `--cli` for another packaged
executable and `--source-dir` to put the source on a separate filesystem.
Use the same paths and builds for each comparison. The script warms the
sessions and alternates native and rsync order by direction and trial.
Use `--runs` to repeat the full trial on fresh destinations. Use `--repeats`
to measure an unchanged tree several times on the same destination.

Each trial starts with a new destination. The full tree and the subset
without migration snapshots use tracked regular files, with commit times
plus 123456789 ns. Only added or changed files get the second revision's
timestamp. The archive case uses whole seconds, adds rsync checksum mode,
and checks a same-size, same-time edit with native transfer. File paths,
contents, mtimes and executable bits are checked outside the timer.

JSON lines report elapsed time including CLI startup, foreground CPU and
peak RSS from Linux `wait4` (excluding the separate daemon and host).
Native counts use [tree stats](../../docs/node-tunnel-protocol.md#native-tree-transfer).
Compare `manifestFrames` with `manifestWindows` to see how many arrays
shared a decision round trip. The `batches` counter tracks commits.
Native `bytes` counts logical file data and `payloadBytes` measures file
content on the wire after compression.
For rsync, payload is literal data and control is total bytes sent and
received minus literal data. Both exclude transport framing.

## Local agent tools

Desktop and standalone releases build a pinned commit of
[kantutani](https://github.com/okou-ai/kantutani) and verify the Herdr
Core archive for each target with [the preparation script](scripts/prepare-agent-tools.py).
Both workflows run it from the repository root so Cargo uses the same Rust
toolchain that installed the target. Both sources are public. A failed fetch,
build or checksum check stops packaging.

For a local build set `OKOU_AGENT_TOOLS` to an absolute directory containing
`kantutani`, `herdr-core`, `LICENSE`, `THIRD-PARTY-NOTICES`, and
`kantutani-LICENSE`. Both macOS apps sign the helpers inside the app.
Linux embeds the files in okou-node and installs them under the service
user's `~/.local/share/okou/agent-tools`. Install and authenticate the
desired coding CLI separately. The Agent tab passes `--interactive` to
`kantutani start` and `kantutani resume`. This keeps the CLI's own hooks and
approval prompts in place without adding any hooks. Reconnecting attaches
to the running terminal. After a session ends, Resume opens the saved
conversation by ID when available. Without a saved ID, choose a conversation
in the native history picker (`codex resume` for Codex or `/resume` for
Antigravity) from the session's working directory.

## Updates

Standalone Node 1.33.0 and earlier require a manual upgrade. Run the
[shell installer](#install) in the [original install directory](#installation-options)
to keep the existing enrollment. For a managed service, run `okou-node install`
with the original options when idle. Restart a foreground process manually.
The built-in updater requires Node 1.33.1 or later.

Healthy services running a supported version require an explicit local or
remote request to install an ordinary release. A managed service uses the
default configuration and the executable referenced by its installed systemd
unit or LaunchAgent. It can also update automatically in two cases.

- **Required upgrade.** If the service falls below the minimum supported
  version, the server can request an update during token renewal. HTTP 426
  on registration or state sync triggers an immediate release check.
- **Persistent failure.** After at least five minutes of failures or continuous
  offline time, the service can check for an update during recovery. A network
  outage can trigger this even if the installed version is supported. The
  service retries in the same process and restarts only after installing a
  verified newer release. It keeps the new version even if still offline.

Foreground runs, services with custom configuration paths, and unmanaged
executables skip automatic updates.

```sh
okou-node update --check
okou-node update           # apply now, interrupting active service connections
okou-node status --verbose # compare CLI and running versions
```

Owners can also request an update from the Computers list or with
`okou remote update <connection-id>` for an online managed service.
The node verifies the GitHub Actions release workflow's Sigstore provenance
and platform checksum, then runs the candidate with `probe-update` and checks
its version before replacing the executable.
If the CLI is already current but the running service is older, it still
restarts the service. A stopped service stays stopped. Restart foreground
processes yourself.

For a remote update, an independent launchd job or systemd user unit handles
the restart. Manual service updates check that a new process with the
expected version and enrollment connects within 30 seconds. If activating a
downloaded release fails, the updater restores the previous executable and
checks the connection again.
A concurrent external installation prevents rollback.

Okou Desktop updates its bundled node separately through Sparkle.
