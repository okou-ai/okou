# Desktop Testing Patterns

Okou Desktop is a native Swift application under `desktop/`. Exercise production
entry points and mock only external operating-system, helper-process, and HTTP
boundaries. Keep host lifecycle, preferences, command budgets, and native
transport real.

## Automated Checks

```bash
swift test --package-path desktop -j 4 --parallel --num-workers 2
swift test --package-path desktop/ComputerUse -j 4 --disable-automatic-resolution
```

The root XCTest suite uses two workers, each running a case in a separate
process to isolate SDK and fixture globals. `-j 4` limits compilation jobs
independently. CI uses the same commands for ordinary and canonical validation.

Core tests exercise existing Electron preferences, service-origin compatibility,
server claim deadlines, stdio protocol retirement, and the host HTTP lifecycle.
Verify that a late claim is completed without dispatch after admission closes,
that every host request obtains the current Clerk session token, and that input
cannot be replayed after helper retirement. Native helper tests cover Accessibility policy,
window targeting, screenshots, and input recovery in the existing backend.

Build each affected packaged configuration with `desktop/scripts/build.py`.
Use `--development` for preview isolation. Packaging must retain the Clerk
resource bundle, native backend, same production bundle ID, and Sparkle updater. `--smoke-test` checks startup
without touching account
state or registering a host. `--auth-smoke-test` initializes the real Clerk SDK
and reports the Keychain service and signed-in state without registering a host.
Clean CI builds must start signed out in the new production/preview namespaces.
These checks do not prove interactive login, permissions, or remote commands.

## Native Acceptance

Use the actual packaged app for these cases:

- On a Retina display, open an unmaximized chat window away from screen
  edges. With the navigation rail visible, drag horizontally from the top
  border of the workspace sheet (8 pt below the window top at default zoom).
  The window should move without resizing. Double-click the conversation
  title and verify that the rename dialog opens.
- With Workspace Mode on, pin a computer in the right panel and open Artifacts
  so both appear as panel tabs. Switch between them and close one by clicking.
  Drag the empty space beside the tabs and verify that the window moves.
- Choose **Sign in or sign up** with a new account and an invited account.
  Verify that Clerk completes workspace setup before Desktop opens Status or
  chat for that workspace. With chat enabled, check that developer onboarding
  offers setup for this Mac and can continue without granting permissions.
- With chat enabled in two workspaces, switch in both directions from the chat
  workspace menu. Verify the selected workspace opens without a second picker
  or native settings, and that the host connects to the new workspace when
  both macOS permissions are granted. Check
  **App → General** has no Account section. Use **Sign out** in the avatar
  menu and verify that the desktop login screen replaces chat.
- With Safari and Chrome each set as the default browser, sign in to Google
  and the Web app in the same regular browser profile. From a signed-out
  Desktop profile, choose **Sign in or sign up**, dismiss the sheet, then reopen
  it from the menu bar. Select Google and verify the browser recognizes the
  existing Google account. Cancel the browser prompt and retry. Complete
  authentication and check workspace selection. With `desktopWebChat` enabled,
  chat should open for the selected account without a second prompt. Reload
  the original Web tab after Desktop sign-in and again after Desktop sign-out.
  The original Web account must remain signed in both times.
- For **Sign in with Apple in your browser**, check that the hosted sign-in
  window opens separately and preserves the original Web session.
- Electron upgrade users start signed out and retain their installation ID.
- Subsequent native launches and updates retain the new native session.
- Accessibility, Screen Recording, and browser Automation display their actual
  state and expose request/settings actions.
- Launch with a verified workspace and both permissions. Check that the Mac
  connects automatically and that General and the menu bar show its status.
  Interrupt the connection and verify that **Reconnect** is available only
  while disconnected or in error. One click starts a connection attempt
  without a prompt. Check that cancelling the native workspace picker keeps
  the current connection active.
- With tasks running in two Chrome profiles, rename a profile inline.
  Cancel **Stop** and **Stop all** inside Settings and check that both
  profiles keep running. Confirm **Stop** for one profile and check that
  the other keeps running.
- In Computers, open a remote desktop and choose Disconnect. Verify that the
  same computer's Dashboard appears immediately. Repeat in full screen and
  verify the window exits full screen. Interrupt the connection during a new
  session and verify that Reconnect is available.
- Computer Use returns a target-window screenshot and indexed Accessibility
  state, and delivers input only to the selected app/window.
- Open Settings in Dark Mode, then switch macOS to Light Mode and back with
  the same window open. Check the toolbar wordmark, section headers, permission
  labels, footnotes and enabled buttons against their backgrounds. Repeat with
  the workspace sheet open and confirm the selected workspace stays visible.
- In both appearances, resize the Logs window with several commands visible.
  Check that each separator spans the bottom of its row and that long commands
  remain clear of vertical lines as the table width changes.
- In both appearances, check Status and select a Logs row with output. Switch
  detail tabs and change appearance again. The selection must persist and
  command text, output, errors and selection highlights must remain legible.
- Close the window with the red button and confirm the Dock icon and menu-bar
  host remain. Click the Dock icon to reopen the window. Repeat with Command-W,
  reopen from the menu bar, then use Command-Q to verify the app quits.
- Workspace changes, sign-out, quit, and updates drain work and report
  completion with the current Clerk session before retiring authority.

For distribution changes, test signed ZIP and mounted DMG startup, validate
Developer ID and notarization, and exercise the actual old Squirrel replacement
and relaunch into the retained migration ZIP in an isolated installation, then
its Native Sparkle continuation into the current package. A fabricated feed alone
does not
prove that an installed updater can start the native app. Preserve the real
production feed and installation while using the isolated updater harness.

Exercise native updates with complete signed/notarized apps, an
isolated bundle/profile, and an HTTPS appcast using an already trusted
certificate. Pinned Sparkle's code-signing-only validation rejects HTTP feeds.
With a higher optional release and automatic checks previously enabled, verify
that chat shows the release in the sidebar without opening a window or downloading
the package. Check at startup, after 24 hours, and once on wake after a missed
interval. Open the reminder, verify that deferring keeps it and skipping the
release clears it. Verify that a current install has no reminder.
Exercise a local check and a remote request separately. Verify the remote
install waits for active sessions. With a minimum version above the installed
version, verify automatic download, replacement, and relaunch after draining
work. Validate the installed app's signature, Gatekeeper acceptance, version,
and executable against the candidate. A successful feed response or download
alone is insufficient.

## Release Workflow Contracts

The API appcast route must be deployed before Electron clients receive the first
native ZIP. Release Please workspace coverage must recognize the standalone
`desktop` component.

The API's Desktop update-route tests protect both legacy `RELEASES.json` and
native `appcast.xml` responses, the frozen Electron migration hop, Native
blocked-version selection, retired lines, XML escaping, and manifest-unavailable
behavior.
