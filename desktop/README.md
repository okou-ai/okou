# Okou Desktop

Okou is one macOS app for Apple silicon Macs running macOS 14 or later.
Electron owns the application lifecycle and sandboxed chat. The in-process
Swift module provides the native welcome window, Clerk authentication, Computer
Use, permissions, native viewers and Sparkle updates.

## Open Okou

A signed-out Mac shows a native welcome window. Choose **Sign in or sign up**
to use an existing account or create one. Clerk handles authentication and any
required workspace selection. Google uses the system browser’s authentication
session and can reuse an account signed in to that browser profile. Desktop
creates its own session and leaves the Web app signed in. For Apple, choose
**Sign in with Apple in your browser** on the welcome screen and select Apple
in the private sign-in window. A returning session skips sign-in. Desktop verifies the
account and workspace before selecting a window. If workspace settings cannot
be loaded on first use, choose **Try again**. A temporary connection failure
keeps the last window choice for the same verified session and workspace.

With `desktopWebChat` enabled for the verified workspace, foreground launch,
Dock reopen and **Open Okou** go straight to one sandboxed chat window.
Closing chat leaves the host running. Sign-in, required updates and startup
recovery stay native. With the switch off, Desktop keeps
its native Status page and opens the configured Web app in the default browser.

If the chat session ends, Desktop checks the native account and workspace
before trying one fresh transfer. An expired native session returns to the
welcome window. Choose **Sign in or sign up** to authenticate again.

In the chat window, Command-W returns to the home page (`/`). On the home
page, Command-W closes the window. The red close button works from any page.
The File menu follows the same rule. The chat and native windows share one
Dock entry, and macOS controls menu bar visibility in full screen. Command-Q,
**Quit Okou** and Dock Quit all quit the entire app. Okou drains local work
and stops Computer Use before exiting. Closing a viewer leaves independent
remote shells and agents running.

Desktop connects this Mac automatically once it verifies your workspace and
has both macOS permissions. If the connection drops, choose **Reconnect** in
**App → General** or the menu bar.

With the workspace sidebar enabled, the window buttons share the sidebar
header. Open the avatar menu at the bottom left and choose the current
workspace to see your other workspaces. The original navigation rail keeps
its workspace menu at the top left. Desktop checks
membership, drains the previous host and connects to the verified workspace.
**Sign out** in the avatar menu signs out of Desktop and closes chat. Neither
action opens the native settings panel.

Press **⌘,** or choose **Settings…** from the app menu, menu bar icon or
chat account menu. The first visit opens **App → General** just below
**Personal**. Later visits resume the last section in the same chat session.

- **General** shows this Mac’s status, the keep-awake switch, command logs,
  version and updates.
- **Computer use** shows agent access and macOS permissions, even before
  registration. The access menu uses the same device policy and identity
  checks as Remote devices.
- **Chrome extension** appears when enabled. Install the extension, manage
  connected profiles and stop active tasks here.

Computer use and Chrome setup are optional for chat. The sidebar and device
directory match the Web app. Registered Macs appear under **My devices**
alongside other devices. When this Mac is online, you can open its
**Terminal**. **Desktop** is available only for other computers.

Only the verified main frame can request a native panel or a viewer by
connection ID. Swift checks the current workspace, switches and inventory.
**Reconnect** starts a connection attempt immediately. Stopping tasks in one
or all Chrome profiles requires confirmation inside Settings.
Electron requires a trusted activation of the matching control and profile.
Account actions require a trusted activation of the matching menu item.
Only a trusted click can change the keep-awake preference. Chat receives
display state through a window-scoped preload. Native credentials stay in Swift.

The Web app keeps per-user, per-workspace IndexedDB across launches. A verified
account, native session and workspace match lets Desktop attempt to reuse the
Web session. The page must still verify its identity before display. A fresh
transfer clears only cookies before redeeming a single-use Clerk URL in the
Electron main process. Never log the transfer URL. Command-R refreshes the Web app.
A hidden, idle window can reload a new Web version after ten minutes.
Each full page load has 60 seconds to verify the account and workspace.
If a reload fails while chat is hidden, the window stays hidden. Open Okou
again and choose **Try again** to start a fresh chat window. A failure while
chat is visible or opening shows the retry prompt immediately.
Sparkle updates the enclosing app, including the bundled Electron runtime.

Run `node --test desktop/Chat/policy.test.cjs` for the navigation, identity
and refresh policy. The packaged smoke test starts the sandbox offline.

## Native remote desktop

When the signed Mac app is online and has both Screen Recording and
Accessibility permissions, you and authorized sharing recipients can view and
control the main display through ScreenCaptureKit. Choose **Quit Okou** in
the menu bar or revoke either system permission to stop native access.
The bundled `okou-screen` helper uses VideoToolbox HEVC or H.264 and CGEvent input.

### Connect to another computer

The `desktopComputers` Lab switch enables the viewer by default in staff
workspaces. After changing the switch, bring Desktop back to the foreground
to refresh it. Turning it off closes the viewer and hides the tab and its
menu shortcut. Hosting on this Mac is independent of the switch.

In the chat window, select a computer to open Dashboard. **Terminal** and
**Desktop** open as tabs in the same panel. Use **Open in a new window**
to launch the native viewer. Shared links ask for confirmation before
connecting. Closing the panel or viewer disconnects it and leaves shell
tasks running.

**Open in a new window** on an active
**Agent** tab attaches the native terminal to that named session. Manage
sessions in the panel. Viewers share input and window size. Closing the
window disconnects the viewer and leaves the agent running.

### Native Status navigation

The View menu numbers shortcuts in toolbar order. With Computers visible,
⌘1–⌘4 open Status, Computers, Logs and Settings. With Computers hidden,
⌘2 opens Logs and ⌘3 opens Settings.

**Status** manages this Mac. Open **Computers** (⌘2) after signing in and
selecting a workspace to browse computers. Search and filters only
change the sidebar. Selecting a computer automatically loads its resource
usage, network traffic and connection route in **Dashboard**. For shared
computers, Desktop checks access as the dashboard loads. You can connect
without going online as a host or enabling Screen Recording on this Mac.

**Terminal** and **Desktop** open in the same window. Use the full-screen
button to hide or show navigation. Switching computers,
leaving the tab or closing the window releases the connection. People with
access to the computer can see the terminal or desktop.

**Terminal** resumes the last active shell, attaches to the first available
one or creates a shell if none exist. Typing starts only after the host
grants control. If another viewer takes over, select the tab to resume.
Use **+** for another shell. Switching tabs leaves tasks running. Click **×**
and confirm, or press ⌘D in a focused terminal, to end the shell and its
tasks for everyone. You return to the most recently used remaining shell
or to Dashboard when the last shell ends.

**Desktop** opens in view-only mode. Choose **Take control** to send input.
The computer name opens details. The **Desktop** menu switches back to Dashboard
or Terminal, ending the desktop session. Choose **Stop control** to keep
watching without sending input, or **Disconnect** to end the stream and return to
the same computer’s **Dashboard**. Reconnecting starts in view-only mode.

**Shortcuts** sets the destination while controlling the focused desktop.
The remote computer is selected by default and receives shortcuts including
⌘W, ⌘Q, ⌘Tab, ⌘Space and zoom commands. Choose **This Mac** to keep shortcuts
local while typing and pointer control continue to work. The footer shows
the current destination. Some system shortcuts require Accessibility permission
on this Mac or are reserved by macOS.

While forwarding, tap Escape to send it to the remote app or hold it for
0.6 seconds to switch to view only without disconnecting or leaving full
screen. When shortcuts stay local, Escape exits full screen or stops control
in the focused windowed viewer.

Clicking outside the desktop or switching away releases held input. The toolbar
shows **Paused** until you click the desktop or choose **Resume input** in
Shortcuts. Changing the shortcut target or display also releases held input.
These actions do not change agent grants or pause or resume a running task.

The viewer uses the bundled node's private iroh mux. Desktop and Terminal
each require a separate single-use grant. The session never stores screen images
on disk. **Display** offers display switching on supported hosts, zoom, and
capture ceilings of 1080p (default), 1440p or 2160p. Confirming a new ceiling
reconnects in view-only mode. Desktop remembers the confirmed limit for each
computer until you switch workspaces, sign out or quit Okou.

Pinch to zoom. With local shortcuts, use ⌘0 to fit or ⌘1 for actual pixels.
Drag to pan in view-only mode, or use **Pan** while controlling. Click the
connection indicator for resolution, capture limit, route, latency and frame rate.

On supported Macs, **Display** → **Privacy screen** covers every physical
display with an illustration or solid black. The viewer continues to show the
desktop. Local input stays active, macOS can show system dialogs above the
cover, and other authorized viewers may still see the desktop. The indicator
appears once the panels are visible and filtered capture has started. If
activation fails, the viewer reports the failure and resumes ordinary video
without saving the failed choice. Changing displays or video quality keeps the
cover in place. Disconnecting removes it. The viewer remembers the last
confirmed setting for each computer.

On the covered Mac, press Control-Option-P to lock the Mac and end privacy
mode for this session. If macOS cannot confirm the lock, the cover stays up.
If another app has reserved this shortcut, Privacy screen stays off. Free
the shortcut on the remote Mac and try again in the same connection.

Open **Clipboard** even while viewing. On supported desktops, take control to
preview and send a new local copy. To receive text or an image, copy it while
the remote desktop has input focus. Opening **Clipboard** pauses reception but
keeps the last complete item for **Copy to this Mac**. Switching apps, resuming
input or ending control clears the preview. Nothing replaces the local
clipboard until you click **Copy to this Mac**.

For protected PR previews, the development app accepts the test environment's
`OKOU_PREVIEW_API_BYPASS` at launch. It is used only for API requests to the
configured preview host. Never bundle the value or pass it in arguments.
Okou Dev automatically pairs each PR or staging App with its matching
`-api.omby.ai` endpoint in both the native client and the chat window.
Earlier Desktop builds can still use their matching direct Worker URL.

## Okou Chrome Extension

1. Install Desktop in Applications, sign in and grant Screen Recording and
   Accessibility. Wait for **Online**. The `okouChromeExtension` beta is on by
   default in staff workspaces. In other workspaces, enable it in Lab.
2. Open **Settings → Chrome extension → Set up Chrome**. Copy
   `chrome://extensions` and paste it into the Chrome profile you want to connect.
3. Press Return, turn on **Developer mode**, then click **Load unpacked**.
   With the folder picker open, click **Show in Finder** in the guide.
4. Drag the selected `ChromeExtension` folder into the picker and click **Open**.
   Leave the folder in place. The guide shows the new profile when it connects.
   Use **Add profile** in Settings to repeat setup in another Chrome profile.

The pencil edits the profile name in place. Return saves it and Escape cancels.
When Chrome disconnects, reopen the profile with Okou enabled. An empty list
shows connection guidance because the app can only see active profiles.

Keep **Developer mode** on. After Desktop updates, the unpacked extension
checks for a newer version while idle. It waits for tasks to finish or expire
and for marked or controlled tabs to be released. Older copies need one manual
**Reload** in `chrome://extensions` to pick up this behavior. If Chrome disables
the extension or the version stays behind, turn on **Developer mode**, review
the update and click **Reload**. If you move Desktop, load the folder from the
new location.
Okou and Okou Dev bundle separate extension IDs and connect to separate Native
Messaging hosts (`ai.okou.chrome` and `ai.okou.chrome.dev`). Keep their public
keys stable across builds so Chrome retains profile settings.

The production host also accepts the Chrome Web Store item
(`bmognlenmkabmphpncckgpgihdapkief`) on the same local connection as the
bundled extension (`poamihhgpdaecnbkadnjdbnnbbcjbjbc`). Chrome keeps storage
separate for each ID. Enable one copy per Chrome profile. When switching
copies, check the new profile code in Desktop before selecting it for a task.

Chrome shows the debugger banner during use. Use the short profile codes to
distinguish identical names. Desktop can rename a profile or stop its work.
Use the extension popup to mark an existing tab. A blue and violet glow marks
the page Okou is using. Its labeled pointer shows where it clicks or types.
Switching tabs or windows, scrolling and typing keep the task connected.
Stop a task from the side panel, stop the profile from the popup, or cancel
Chrome debugging to disconnect a tab.

The Desktop Computer Control grant covers connected Chrome profiles, including
signed-in pages, history, bookmarks, tab and window changes, dialog responses
and file transfers. The extension uses the same expiration and revocation
without asking for each action. Requested content may reach the agent.
Use temporary profiles and synthetic data for tests. The extension
only runs with a connected bundled helper. It needs no remote debugging port.
A hidden tab can accept mouse commands without delivering the click. The
extension requests a compositor frame before the final hit test and checks
delivery where available. Check the page effect and stop on an uncertain
outcome. A click receipt alone does not prove a successful submission.

The [Desktop browser extension](../turbo/apps/desktop-browser-extension)
has its own Release Please version. Each extension release also ships a new
Desktop build. A Desktop-only update leaves the extension version unchanged.
Run `pnpm test` and `pnpm test:chrome` in that package for the worker, packaging
and browser tests. With a matching Playwright Chromium installed (or
`CHROME_BIN` set to Chrome for Testing), run `pnpm test:agent-browser` to
exercise the upstream executable against a disposable profile. Verify the
signed helper path after moving or updating Desktop.

### Browser actions

Chrome, Desktop and the bundled Node use protocol 2 together.
When Chrome requests site access,
only enable the sites you want Okou to use. The public Chrome Web Store
publication flow is separate from this developer installation.

The Runner registers the Okou command plugin with upstream agent-browser
for the agent process. It uses the packaged CLI and the existing Desktop
Computer Control grant. No plugin installation or profile configuration
changes are needed. Read `okou browser --help` for the interface on the
installed Runner. Use an authorized run and select the exact device and profile.

```sh
okou browser profiles --connection-id "$device" --json
agent-browser plugin run okou help
profile=$(jq -nc --arg c "$device" --arg p "$profileId" '{connectionId:$c,profileId:$p}')
agent-browser plugin run okou capabilities.get --payload "$profile"
agent-browser plugin run okou history.search --payload "$(jq '.args={query:"Design",limit:5}' <<<"$profile")"
agent-browser plugin run okou tabs.create --payload "$(jq '.args={ref:"<history ref>"}' <<<"$profile")"
agent-browser plugin run okou tabs.search --payload "$(jq '.args={query:"Design",icons:true}' <<<"$profile")"
agent-browser plugin run okou changes.preview --payload "$(jq '.args={op:"tabs.group",args:{tabs:["<first>","<second>"],title:"Design"}}' <<<"$profile")"
agent-browser plugin run okou changes.apply --payload "$(jq '.args={preview:"<preview>"}' <<<"$profile")"
agent-browser plugin run okou changes.list --payload "$profile"
```

- Open the extension side panel to inspect the selected profile, continue a
  chat or stop a task. A change preview expires after one use. Inspect the
  actual destination and group members after a change. Never replay a write
  after a disconnect.
- Reference IDs are local to this run and profile. They expire after ten
  minutes or on disconnect. Relist tabs after navigation.
- Use `okou browser use` with the same `--connection-id` and `--profile-id`.
  Pass an explicit `--tab` or `--new-tab`. For both Cloud Browser and Mac Chrome, operate the
  page through `agent-browser --session "$session"` with the returned session
  name. Start with `snapshot -i` and use current references for `get text`,
  `fill`, `check`, `select` and `click`. Reinspect after navigation. On Mac,
  `close` detaches and leaves the tab open. Stop on takeover or loss of access.
- Use `fill` with the complete number for numeric inputs. Incremental `type`
  is rejected before the first character. Leave user edits alone. If a page
  changes the number during input, inspect the result before continuing.
- Use `get value` with a current reference to verify an ordinary visible input,
  textarea or select. Sensitive fields, autofill and active user edits stay
  protected. After a click, inspect the destination with a fresh snapshot.
  Never repeat an unconfirmed click to determine whether it happened.
- Plain new-tab links open in the background in the source window and task
  group. This skips page click handlers and may omit the original referrer.
  Inspect `task.status` for the latest verified result in `opened` and use
  `browser use --tab` with the returned tab ID. Links with special navigation
  attributes, recognized popups and new-window form submissions can be blocked.
- Use `agent-browser --session "$session" screenshot output.png` for captures,
  including `--full` when needed. Bound replies are limited to 16 MiB of JSON.
  Use the plugin with a top-level `out` path for `content.export` (text or PDF),
  `assets.bundle` (JSON with base64 items) and `downloads.deliver`. These
  output files are created exclusively and limited to 32 MiB. PDF support
  depends on the target browser.
- `downloads.save` and `media.save` start a Chrome download from a listed
  resource. Use its download ID for status, waiting, cancellation and
  delivery. Upstream allows 60 seconds per plugin invocation. Use
  `downloads.wait` for at most 30 seconds (30000 ms), then check
  `downloads.status` with the same ID. For a completed download, the CLI reads
  the file through the same Mac's Computer Control file service. Only the task
  that started the download can resolve its ID. Direct asset delivery reads a same-origin linked resource.
  Opening a download requires a user click and optional Chrome permission.
  To attach a file, select a field with `uploads.choose`, then call
  `uploads.attach` with a top-level `file` path alongside `args`.
  An attachment may cause the website to upload immediately.
- Clipboard text is local to the task. `task.finish` leaves the tabs open.
  Use the plugin only for profile, tab, task and file operations. Never
  replay a page operation through the plugin.

## Development

Use Xcode 26 or later and Node.js with its Node-API headers. Build with
`desktop/scripts/build.py` to supply the pinned Electron Framework to Xcode.
The app executable links the `OkouNative` Swift library and calls `ElectronMain`.
Only the main process loads `OkouNative.node`, which forwards lifecycle and
window events to `NativeDesktop` on the AppKit thread. The renderer has no
Node access. The app target keeps the artwork, Clerk resources and Sparkle
framework. The root Swift package contains the transport, command executor,
host lifecycle and preferences. `desktop/scripts/build.py`
downloads, SHA-256 verifies, and bundles the pinned `vercel-labs/agent-desktop`
release binaries (`agent-desktop` and `agent-desktop-macos-helper`) into
`Contents/Helpers/`, which Desktop Shell prepends to `PATH`.

```bash
swift test --package-path desktop -j 4 --parallel --num-workers 2
CLERK_PUBLISHABLE_KEY=pk_test_example \
  OKOU_DESKTOP_PLATFORM_URL=https://staging-app.omby.ai \
  python3 desktop/scripts/build.py --development --package zip
```

The root package runs XCTest cases in separate processes with two workers, as
in CI. `-j 4` separately limits compilation jobs.

Use the real staging publishable key. Development packages use `Okou Dev`,
`ai.okou.desktop.dev`, and a separate Application Support directory. Production
packages use `Okou`, `ai.okou.desktop`, and the live Clerk publishable key. Set
`CLERK_PUBLISHABLE_KEY` when building; the generated runtime configuration is
ignored and removed from the source tree after packaging. Open the resulting
app in `desktop/out/` to exercise the real UI. `--smoke-test` verifies packaged
configuration, helper presence, and bundled resources without signing in or
registering a host. Production builds also require `SENTRY_DSN_DESKTOP`; package
verification rejects a missing DSN so error reporting cannot silently disappear.

`--package zip` creates only a ZIP; bare `--package` creates both ZIP and DMG for
distribution. Omitting `--package` still builds and verifies the app and symbols.

The Desktop workflow reports `ci-gate-desktop` on every PR and merge group.
The [native selector](../.github/scripts/checks/classify-native-changes.sh)
checks both sides of moves across the entire change. Desktop sources, the
bundled Chrome extension, the Node helper and its Rust dependencies, and
shared build or cache tooling select two parallel macOS jobs. Unrelated
changes only run detection and the gate. Manual builds always validate.

Desktop Swift, `ios/`, `crates/`, allowlisted Android native inputs, allowlisted
Markdown documentation (root `*.md`, `mobile/design/`, `docs/` except
`docs/billing/stripe-contract.md`, `android/`, `ios/`, and
`.github/scripts/checks/README.md`), the mobile design-doc audit scripts, and
their combinations skip Turbo TypeScript checks. Generated API bindings,
generated Android preview URLs, `docs/billing/stripe-contract.md`, TypeScript
changes, unlisted Markdown or scripts, and unknown inputs keep them.
Desktop previews still need the web deployment. API compatibility and security
checks use their own selection rules.

The gate requires both native tests and app construction for selected changes.
A version bump in the merge queue instead requires the canonical release
artifact. Failed detection, cancellations and unexpected skips fail the gate.
Queue jobs for cache tooling alone omit DMG fixtures.
Production configuration is built and validated without distribution archives.
Selected PRs additionally create a Preview ZIP and matching symbols. After
both jobs succeed, `ci-gate-desktop` publishes them as
`okou-desktop-macos-arm64-preview-unsigned`, retained for seven days. The PR-only
`okou-desktop-macos-arm64-staging` handoff contains the same Preview files and is
retained for one day. Non-PR validation does not upload GitHub Actions artifacts;
canonical R2 artifacts and signed release ZIP/DMG publication follow the release
process below.

### Error diagnostics

Desktop keeps the five-second Sentry hang threshold. The `desktopHang` context
records the last known AppKit activation state, the current Sparkle phase and
seconds since the last observed wake, if any. While a main-queue request is
still pending, a utility queue takes up to three earlier snapshots. Only the
last 32 main-thread frames per sample are retained as image names and offsets.
Use the event's matching binary UUIDs when resolving those offsets. Compare the
samples with the watchdog stack before attributing the delay to a single call.
The sample delay measures time since the queue request, not the duration of
the function at the top of the stack.

Host state synchronization failures upload a correlated episode to the Desktop Sentry project.
The first retryable failed attempt emits an info event; recovery, stopping the host,
or rejection of its authority emits an info summary with the same `episodeId`.
Transient HTTP 408/429/5xx, ordinary network failures (including TLS connection
failure), deadlines, and cancellation stay at info during normal retry/recovery.
Unexpected failures, including malformed successful responses and other HTTP
errors, emit an error immediately. An episode with at least 90 seconds of awake
failure emits one error when a subsequent failure or terminal outcome observes
that threshold, even if it ultimately recovers. Further retries do not repeat
the error. System suspension does not count toward this threshold, and the
threshold does not establish lease loss or command impact. Server-side errors
remain independently reported by the API.
Filter by `hostRequestOutcome` (`failed`, `recovered`, `stopped`, or
`authority_rejected`) or `hostRequestEpisodeId` and inspect `contexts.hostRequest`.
Successful state updates outside a failure episode do not emit events. The SDK's automatic state update
`HTTPClientError` is suppressed to avoid duplicate reports. Automatic HTTP error
capture for other routes is unchanged.

Each episode retains its first failure and its ten most recent failed attempts,
the total failure count, omitted-history count, retry delays, and observed duration.
Episode `durationMs`, `awakeElapsedMs`, and `systemSuspendedMs` include the first
failed operation when its timing is available, plus subsequent request/backoff
time. `observedDurationMs` retains its original meaning: time since the first
failure was captured, excluding that operation. The initial info event preserves
correlation evidence when a process exits without delivering a terminal summary.
Request diagnostics include client request/session IDs, HTTP status, response byte
count, duration, and bounded response headers (`cf-ray`, `x-request-id`,
`server`, `content-type`, and `retry-after`).
A forced 401 refresh retains both wire attempts with distinct request IDs.
HTTP metadata is recorded before JSON decoding, so HTML edge errors remain
attributable. Non-2xx responses with non-JSON bodies retain their HTTP status,
raw bytes, and `Retry-After`; their dynamic JSON view is `.null`. Structured JSON
errors remain readable, and nonempty successful responses still require valid
JSON. Transport failures retain their error type and URL error code.
Each failed attempt also identifies token lookup, forced token refresh, or HTTP
as its last operation phase. `operation.phaseTimings` retains bounded token-read
timings, and `operation.budgetScope` identifies the expired `operation` or
`http_request` budget using fixed labels that do not match credential scrubbing.
The full operation (including token reads and a forced refresh), each token-read
phase, and each wire request report `durationMs`, `awakeElapsedMs`, and
`systemSuspendedMs` from continuous and suspending clocks. Operation timing starts
when the API call begins, excluding retry delays, and ends
on success or failure before its snapshot is read. An inner cancellation after a
total deadline is not evidence of a user cancellation. A native HTTP timeout observed
with the total budget exhausted records the owning budget scope even if the total
timer has not resumed; its transport diagnostic still retains the native error.
Native timeouts before that deadline and caller cancellation remain unchanged.
Opt-in HTTP task metrics retain bounded
DNS, connection, TLS, response timing, connection reuse/proxy flags, and protocol
information. HTTP status and allowlisted headers survive a response-body failure
when URLSession's task metrics retain them. Missing metrics remain unavailable.
Raw URLs, connection IDs, host names, request/response bodies, credentials, cookies, and error
descriptions are excluded. Events use an event-local context, not shared breadcrumbs.
Retry, authentication, command execution, and cancellation behavior are unchanged.
The SDK owns delivery and caching; a capture call does not prove ingestion.
An interrupted process may leave only its initial failure event. These diagnostics
provide correlation evidence, not proof of a Cloudflare or origin root cause.

Malformed native helper responses and responses without a numeric request ID
automatically attach `native-helper-response.bin` and
`native-helper-diagnostics.txt` to their Sentry error event. The binary file
preserves the exact bytes passed to the decoder, excluding the terminating
newline, up to 4 MiB. The report includes the failure category, helper generation,
pending request IDs, original/captured byte counts, explicit truncation flags,
and a bounded decoder error. Successful reads do not accumulate diagnostic
fragment histories or decoding timings.
The transport sequences reads before parsing and bounds queued plus partial
output to 32 MiB before decoding, including when a read contains a newline.
Framing scans only newly received bytes for delimiters.

These attachments can contain screenshots, page content, and decoder excerpts.
They inherit Sentry's project and attachment access controls and retention;
Sentry does not scrub attachment contents. Ordinary event fields, macOS logs,
and command error responses retain only the safe summary. Successful responses
are not attached. Uploads use an event-local scope so later events cannot
inherit the raw response. The SDK owns asynchronous delivery and its disk cache;
capturing an event does not establish that Sentry stored its attachments.

Each native transport allows three diagnostic bundles per one-hour window,
including across helper restarts. Further protocol errors still emit their
summary events with `diagnosticAttachments=rate_limited`. Restarting the app
starts a new window. The SDK's per-attachment limit is 5 MiB.

Helper timeout events retain the allowlisted operation, caller intent, original
budget, total elapsed time, awake time, and system-suspended time. Exit events
retain Foundation's termination reason and status. Deadline enforcement and
sleep-interrupted permission handling belong to the transport; telemetry only
formats the resulting summary.

A launch that cannot start emits one `Desktop startup failed` error with a fixed
`startupPhase` (`configuration`, `profile`, `instance_lock`, or `updater`) and a
`startupFailureCode`: the `DesktopFailure` code, or `domain#code` for other errors.
Error descriptions are not sent because they can contain local paths. Every event
carries `readOnlyVolume`, which is `true` when the running bundle is on a read-only
volume, such as its mounted DMG, where Sparkle cannot update it.

One copy runs per profile. A launch that finds another live copy holding the
profile lock emits an info event, `Desktop startup found another running copy`,
with `otherCopyReadOnlyVolume` and a numeric `otherCopyVersion`, instead of the
startup error, then offers to replace that copy or switches to it. A launch from
a read-only volume offers to move into `/Applications`, or to open an Applications
copy that is at least as new. The moved copy drops its quarantine attribute so
Gatekeeper does not translocate it back to a read-only location.

`--auth-smoke-test` separately initializes the real Clerk SDK and reports its
Keychain namespace and whether a session was restored, without opening a login
window or registering a host. On the first Electron-to-native upgrade it must
report `signedIn: false`, even when the old native helper has a saved session.

```bash
CLERK_PUBLISHABLE_KEY=pk_live_example \
  python3 desktop/scripts/build.py --sign \
  'Developer ID Application: Max & Zoe, Inc. (C5UWSXYB67)' \
  --package --notarize --notary-profile vm0-desktop-notary
```

The local command requires that signing identity and notary profile in Keychain.
CI uses the existing atomic notarization API-key environment variables instead.
The builder signs all nested native code, submits the app ZIP, staples the app,
and creates, signs, notarizes, and staples a DMG. Archives retain the names
`Okou-darwin-arm64-VERSION.zip` and `.dmg`.

### Native passkey signing

Clerk issues `okou.ai` as the passkey relying party ID to the web app and the native
apps alike, so a passkey created on the web also works in Desktop. Confirm that
`https://okou.ai/.well-known/apple-app-site-association` lists the production Mac
App ID `C5UWSXYB67.ai.okou.desktop` under `webcredentials.apps`. Enable
Associated Domains on the Apple App ID, then supply the base64-encoded Developer ID
provisioning profile for the release signing certificate as the production
environment secret `MACOS_PROVISIONING_PROFILE_BASE64`. The signer embeds the
profile and requests only `webcredentials:okou.ai`. A missing profile
leaves the existing signing path in place without native passkeys. A supplied
profile that fails validation stops signing. Development and ad hoc builds
never embed this production profile.

## Generated bindings

`Okou/Core/Generated/` holds Swift generated from the TypeScript API contracts:
`ApiConstants.swift` (client header names, the Desktop client type, the force-upgrade
status, the update line, and error codes the app compares), `ApiRoutes.swift`
(the method and path of every route the app calls, with percent-encoded path
parameters), and `ApiTypes.swift` (the response bodies the app decodes). Do not
edit these files; change the binding lists in
`turbo/packages/api-contracts/src/swift-bindings/` and regenerate:

```bash
cd turbo && pnpm -F @okouai/api-contracts generate:swift
```

The Crates workflow regenerates the bindings and fails when the committed output
drifts, so a contract change that touches a bound schema must ship its regenerated
Swift and compile against the app. String enums render as `RawRepresentable`
structs with constants for the known values, so an unknown wire value decodes with
its raw string instead of failing. Desktop passes the authenticated V3 presence channel to the bundled Node.

## Existing installations

The bundle ID, URL scheme, Developer ID team, and Application Support directory
stay unchanged. All upgrading users sign in once with the native flow. Native
authentication uses a fresh Keychain service `ai.okou.desktop.native-auth`;
development builds use `ai.okou.desktop.dev.native-auth`. The application does
not restore or migrate Electron's browser or native login credentials. Subsequent
native launches and upgrades retain the new native session. The native application
reads `desktop-preferences.json` and preserves the existing
`computerUseInstallationId`, `keepAwakeEnabled`, and unrelated settings.

For a fresh sign-in on a shared test Mac, launch the development app with
`OKOU_DESKTOP_PREVIEW_PROFILE` set to a new UUID. A Clerk test build uses this
UUID for a separate Keychain service, preferences directory, installation ID
and instance lock. Reuse the UUID to reopen that test profile with the same
build. Omit it for the usual development profile. Release builds ignore it.

The legacy `RELEASES.json` endpoint pins the retained signed Native 0.52.2
migration ZIP. Installed Electron/Squirrel clients replace the entire `.app`
and execute `Contents/Frameworks/Squirrel.framework/Resources/ShipIt` inside
that retained package to relaunch. Keep the original 0.52.2 release assets
available without replacing their bytes or redirecting their URLs. The API's
fixed migration policy is independent of the mutable Native release manifest.

Current Native packages omit the Squirrel framework and relaunch bridge. Before
publishing these packages, the frozen-feed API must be deployed, old serving
APIs must drain, and rollback targets must contain the frozen migration policy.
The migration and automatic-update acceptance remains tracked in #37888.

Subsequent native updates use Sparkle 2.10, the API's `appcast.xml`, and the same
Developer ID designated requirement. Code-signing-only validation is supported
in this pinned Sparkle version but deprecated upstream. Adopting EdDSA requires
a separately provisioned release signing key and manifest signature metadata;
do not enable mandatory EdDSA verification without coordinating those inputs.
Unsigned development and CI apps keep production updates disabled.

Changing workspace, signing out, quitting, and installing updates close
command admission and drain claimed work before retiring the host connection. Native
input is never replayed after a timeout. Signed builds silently check for optional
updates when chat becomes available and every 24 hours thereafter. A missed
check runs once on wake. The sidebar offers the native update dialog. Installing
an optional release requires local confirmation or an explicit remote request
from the owner. Remote installs wait for active
sessions to finish. Required upgrades start automatically and wait for
claimed commands, completion reports, and host cleanup.

The current admission floor is owned by
[the API policy](../turbo/apps/api/src/lib/desktop-compatibility.json).
[The historical policy guide](https://github.com/okou-ai/okou/blob/97be706f45fc34d0ae9f9f408b9c48a58da03b19/docs/desktop-version-policy.md)
records rollout and acceptance rationale; revalidate the live policy before
applying those instructions.

## Release

Release Please owns `desktop/version.txt` and `desktop/CHANGELOG.md`, continuing
the existing Desktop version history and `desktop-v*` component tags. Builds
override the Xcode version from that file. Merge-group CI uploads the canonical
unsigned app under its exact commit SHA in R2. The production promotion job
downloads and verifies that artifact, signs and notarizes it without rebuilding,
publishes `okou-desktop-v*` ZIP/DMG assets, and updates the existing manifest only
after both Desktop promotion and API deployment succeed. This keeps the first
native ZIP behind deployment of its appcast route. Native releases use the
canonical API's channel/blocked-version selection; the legacy Squirrel feed
always returns the retained migration hop.

Release builds collect the app dSYM and the arm64 slice of Sparkle's dSYM in
the sibling `dSYMs/` directory, outside the distributed app. Canonical artifacts retain both in
`okou-dsyms.tar.gz`; the manifest binds both archives to the same commit,
version, size and SHA-256. Promotion checks binary/dSYM UUIDs before and after
signing and against the published ZIP and mounted DMG, including retained assets
on a rerun. Sentry upload targets the `desktop` project and waits for processing;
missing symbols, UUID mismatches and upload failures block update publication.

To check saved symbols locally, use the app and dSYMs from the same build:

```bash
python3 desktop/scripts/debug_symbols.py \
  --app desktop/out/Okou-darwin-arm64/Okou.app \
  --symbols desktop/out/Okou-darwin-arm64/dSYMs
python3 desktop/scripts/debug_symbols_test.py
```

`--zip` and `--dmg` also verify packaged binaries. `--upload` requires the pinned
Sentry CLI and `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, and `SENTRY_PROJECT`; it uploads
only the verified DWARF files, without source bundles. Historical releases need
UUID-matched symbols; rebuilding an old commit does not establish that match.

## Session authentication

Native Desktop uses the Clerk SDK's current session token for registration,
presence authorization, state synchronization, and stop. The API binds each host to the
verified user, organization, Clerk session ID, and connection generation. A JWT
refresh preserves that connection; a different session requires registration.
The connection ID and generation identify the registered connection. Requests still require authentication.

SDK reads and HTTP share a bounded deadline. A rejected bearer gets one forced
SDK refresh; an unavailable provider pauses execution without clearing Keychain.
Local sign-out drains claimed work before ending the SDK session. Remote
revocation can prevent result reporting: the local command log retains the
execution result, the server command times out, and native input is never replayed.

See [the authentication contract](https://github.com/okou-ai/okou/blob/9813db4b51faa42c982dcfec1720caf5bd5b1b82/docs/desktop-session-auth.md) for remote
revocation, mixed-version behavior, and acceptance steps.
