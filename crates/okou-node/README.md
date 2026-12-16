# okou-node

Single-binary device host daemon for Linux and macOS (`linux-x86_64`, `linux-aarch64`, `darwin-arm64`, `darwin-x86_64`).

Provides Okou Desktop's device capabilities without requiring a GUI app or Node.js on the host:

- **Per-host credential enrollment** (`okou-node login`): uses Clerk's OAuth 2.0 Device Authorization Grant without `offline_access` strictly in memory once during enrollment to mint a single-host `okou_gw_*` credential stored at `0600` in `~/.config/okou/node.json`. Revoking or deleting the host invalidates that credential immediately and never grants access to other hosts.
- **Node rendezvous** uses an outbound Pipe Worker WebSocket for presence, encrypted wakes, WebRTC signaling and revocation. Registrations with older APIs retain Ably.
- **Node tunnel v2** carries `okou remote exec`, uploads, downloads, directory browsing, file search and loopback TCP forwarding. A new standalone host is private. Where team sharing is enabled, the owner can share it with the organization or selected members. Members grant their own agent permissions per service. Managed transfers require file and command access. Current sharing recipients can view and control the desktop in the web app through a paired native session. See the [wire contract](../../docs/node-tunnel-protocol.md).

By default `okou-node run` is shareable with local activity logging off. Use
`--no-shareable` to disable sharing and `--activity-log` to opt into local
records independently. Owners and
members can connect directly or use the relay. Revocation blocks new grants and
renewals. A running direct session may survive a Worker revocation until expiry.

Sharing includes the local shell. Members can open, watch, take over and end
existing terminals under the account running the node. Closing the browser or
losing the link leaves the shell running. End the terminal to close it.
It receives no chat titles, thread IDs or request reasons. Files, commands,
credentials and process output on this machine may be visible to anyone with
shell access. Choose a dedicated account and review local secrets before sharing.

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
  gstreamer1.0-plugins-good gstreamer1.0-plugins-ugly libxtst6 libxss1 libxfixes3 gir1.2-gdkpixbuf-2.0
```

A new connection requests display wake through X11 (including DPMS where
enabled) or GNOME Mutter on Wayland. Other Wayland compositors may require
local wake. The machine must already be running. The helper cannot wake a
suspended host or unlock a session.

During capture, the helper asks the desktop portal to inhibit idle and suspend.
On systems without the portal, it requests an idle inhibitor from logind.
X11 also uses libXss to pause screen blanking for the connection. These
requests end with the helper and leave the configured timeouts unchanged.

X11 uses ximagesrc and XTest. For optional clipboard sharing, install
`gir1.2-gtk-3.0`. Sharing requires an active, unlocked X11 user session
on seat0 with a matching display and a logind lock state. It is disabled
on the login screen and on Wayland.

On GNOME Wayland, install
`gstreamer1.0-pipewire`, `xdg-desktop-portal` and `xdg-desktop-portal-gnome`.
Approve the system prompt on the host and select one monitor with keyboard
and pointer access. A compositor without a RemoteDesktop portal cannot
provide this session. Headless hosts still need a graphical session.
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
systemd with a lingering user manager. The Linux node advertises paired
video before login when its account owns the private systemd socket.
The socket activates a separate helper as `gdm`. The node stays under
its normal account and never receives GDM's Xauthority.

**Review sharing first.** All processes running as the selected account,
including anyone with shell access, can view and control the greeter.
Anyone authorized to control this node's desktop can interact with the
login screen. Use a dedicated, trusted account on a single-user machine.
Leave this disabled on multi-user or untrusted shared hosts.

After installing the dependencies above, run `okou-node install` as the
enrolled user in an interactive terminal. On a machine with GDM and sudo,
the installer offers to enable remote access to the X11 login screen.
Choose **yes** to authorize setup through sudo. The command installs
the bundled helper and systemd units, limits the socket to your
account, enables lingering and restarts the node. Restarting interrupts
active node connections. The node continues running as your user.

Press Enter to skip this step. Without sudo, on authorization failure,
or during a noninteractive install, ordinary user service installation
continues. Run `okou-node install` interactively later to opt in.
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
dependencies, `python3-dbus`, `dbus-daemon`, `xvfb`, `xauth`, `xclip`, `ffmpeg`
and `gir1.2-gtk-3.0` installed.

```sh
dbus-run-session -- xvfb-run -a /usr/bin/python3 -I linux/test_screen.py
```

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

Run these commands on the target Mac or Linux machine as the account that
will run the node. The ordinary user service needs no root access. Use the
browser link printed by `login` to authorize the device.

```sh
curl -fsSL https://node.okou.ai | sh
~/.local/bin/okou-node login
~/.local/bin/okou-node install
```

`login` enrolls the device. `install` writes the user service, starts it and
waits up to 30 seconds for the node to report a live connection. Check
`~/.local/bin/okou-node status` to see enrollment, the service file, the
running mode and connectivity separately. For example, a registered device
can have an installed service file while the process is stopped.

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
Return to the terminal to
recheck. Allow up to 15 seconds for capability changes to propagate.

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
On Linux use `journalctl --user -u okou-node.service -n 30`. Older installations
may use `okou-gateway.service` or `ai.okou.gateway`. Check the path in
`status` before using a service name.

### Installation options

Standalone binaries support Linux (`x86_64`, `aarch64`) and macOS
(`arm64`, `x86_64`). No Docker, `tar`, or Node.js is required.

For upgrades, use the same install directory to preserve existing scripts and service definitions. After replacing the binary with the shell installer, rerun `okou-node install`. New installations use `~/.config/okou/node.json`. Existing installations reuse the previous configuration file and service name.

To pin a version or change the install directory, pass `--version` or `--dir` to the installer (or set `OKOU_NODE_VERSION` / `OKOU_NODE_INSTALL_DIR`). Release tags use `okou-node-v<version>` and assets use `okou-node-<os>-<arch>`.

Unpinned default installs resolve the latest version from `.release-please-manifest.json` and, if that release's assets are still publishing (HTTP 404 or missing platform asset), fall back to the newest published stable `okou-node-v*` release via the GitHub tag refs API. Pinned installs (`--version` / `OKOU_NODE_VERSION`), explicit `OKOU_NODE_BASE_URL`, non-404 errors, and checksum mismatches always fail closed. Override URLs (`OKOU_NODE_MANIFEST_URL`, `OKOU_NODE_RELEASE_URL_PREFIX`, `OKOU_NODE_REFS_URL`, `OKOU_NODE_BASE_URL`) are documented in `install.sh --help`.

Or build from source:

```bash
cargo build --release --manifest-path crates/Cargo.toml -p okou-node
install -m 755 crates/target/release/okou-node ~/.local/bin/okou-node
```

## Updates

The official unpinned installer enables background updates for the user service.
Pinned and custom-source installations default to manual updates.

```sh
okou-node update --check
okou-node update           # apply now, interrupting active service connections
okou-node update --disable
okou-node update --enable
okou-node status           # compare CLI and running versions
```

Run manual updates locally. The CLI verifies the GitHub Actions release
workflow's Sigstore provenance and platform checksum, then probes the worker
before replacing the executable. If the CLI is already current but the running
service is older, it still restarts the service. A stopped service stays
stopped. Restart foreground processes yourself.

The user service checks about every six hours. Automatic updates wait for
open tunnels, terminals and running commands to finish. An independent
launchd job or systemd user unit handles the restart. Both manual and automatic
updates check that a new process with the expected version and enrollment
connects within 30 seconds. If activating a downloaded release fails, the
updater restores the previous executable and checks the connection again.
A concurrent external installation prevents rollback.

A server minimum version can require an update before registration.
Okou Desktop updates its bundled node separately through Sparkle.
