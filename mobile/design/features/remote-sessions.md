# Remote sessions

## Entry and session chrome

From [session entry](computers.md#session-entry), open one full-window viewer
over the originating page even on tablets. Use dark chrome in either theme.
Reverify the workspace when required. Show `Connecting…` until the selected
session opens.

The top bar shows Back or Close, computer name over `Connecting…`, `In control`
or `View only`, and session tools. When both modes exist, offer `Desktop` /
`Terminal` below it. Disable unreachable modes. Switching ends the previous
connection. Show a light spinner on the dark display surface,
`Waiting for a display…` or `Display disconnected. Choose another display.` as
appropriate.

- **Android** uses the dark workspace palette and a small app bar with
  overflow. Use `16` side and `8` vertical padding around the full-width mode
  switch. Clear the subtitle on failure and show the reason above `Reconnect`.
  Use standard Android behavior for screenshots, screen recordings and
  Recents previews throughout the session, including tools and dialogs.
- **iOS** uses `chevron-left` labeled `Close`, pointer mode, Picture in Picture
  and `Control Center` (`sliders-horizontal`), or a shell picker
  (`chevron-down`) in Terminal. On failure show `Disconnected` in the subtitle.
  Keep session content private in system previews.

## Remote desktop

Keep `Connecting…` visible while the host waits for screen-sharing permission
(up to 90 seconds on Android). Closing or Back cancels the attempt. Fit the
display without distortion. Allow pinch-to-zoom, panning and a `Zoom` / `Fit`
toggle to return to the whole display.

Send committed text before subsequent keys such as Enter. Do not send
unfinished composition. `View only` (`lock`) stops remote input while
preserving local zoom. `Take control` (`monitor`) resumes input.

### Android display and touchpad

Start in control. Tap the picture to target that pixel. Two fingers zoom or pan
locally without clicking, even if lifted immediately. On resuming control, use
the last pointer position sent to that display.

In portrait, place a separate touchpad below the tools. Slide to move the
pointer, tap to left-click and scroll with two fingers. Follow slow scrolling
and direction changes. On Linux or an unknown host, long press to right-click.
Never click from a two-finger gesture on those hosts.

On Mac hosts, support these touchpad gestures.

- Hold one finger to press the left button and drag. Release on lift,
  cancellation, entering view-only or switching displays.
- Tap with two fingers to right-click, slide to scroll or pinch to zoom in
  steps in apps with Mac zoom shortcuts.
- Swipe three or four fingers sideways to switch desktops, up for Mission
  Control or down for the current app’s windows. Trigger once per swipe.
  Lifting fingers in sequence never adds a click.

Use a borderless `TonalFill` pad at the `20` card radius. Show a muted `24`
`monitor` glyph, `Trackpad` (`bodyMedium`) and muted help (`bodySmall`). Use
`12` padding, `8` spacing, `16` side and `8` vertical insets. Size to `28%` of
available height within `100–232`.

Place equal-width ink text buttons just under the picture with `12` side
padding. Use a minimum height of `48`, `8` radius and a `20` glyph `4` above a
`bodySmall` caption.

1. `Zoom` doubles the picture around the pointer and changes to `Fit`.
2. `Keyboard` opens a scrolling strip of `Esc`, `Tab` and arrows above the
   keyboard. Use `48` square tonal keys with `8` corners and `4` gaps.
3. `Fullscreen` puts display selection and `Exit fullscreen` in a flat
   [floating capsule](../shared/components.md#floating-controls) without
   shadow.
4. `View only` / `Take control` toggles input.

Reject an oversized or temporarily unavailable paste in full. Keep the session
open and use
[floating feedback](../shared/state-and-feedback.md#floating-feedback-and-undo)
for `Couldn’t send text. Paste a shorter piece.` or
`Couldn’t send text while earlier input is catching up. Try again.`

Expose the picture as `Remote desktop` to accessibility services. Prioritize it
in short windows. Keep the zoomed image in bounds when the window or keyboard
changes size.

### iOS display and controls

Use the whole picture for `Trackpad mode` (default) or `Direct touch`. Remember
the choice per window. Trackpad mode supports relative movement with a local
click ring, tap to left-click, two-finger tap to right-click, long-press drag
and two-finger scroll.

`Pan desktop` in Zoom controls temporarily pans the picture until the header’s
`Stop panning` hand control is tapped. When zoom crops the picture, show a live
mini map at bottom trailing with an amber viewport frame. Drag inside it to pan
locally without moving the remote cursor (`Move viewport`).

Place `Zoom` / `Fit`, `Keyboard`, `Landscape` and `View only` / `Take control`
below the picture on iPhone. In landscape, replace the header, mode switch and
tools with a translucent top-trailing capsule. Include `Show controls` /
`Hide controls`, pointer mode, keyboard, control toggle, `Control Center`,
Picture in Picture, `Portrait` and `Close`. Omit both rotation actions on
folding displays.

On iPad, follow system rotation without manual controls or locking orientation
on exit. Keep the header, modes and tools visible in regular-height windows in
either orientation. Use the capsule in short landscape windows.

Tap `Keyboard` for the system keyboard with a dark accessory capsule. Hold it
or choose `Shortcuts` in Control Center to show the capsule alone. Include
`Esc` and `Tab`.

- For Mac, add `⌘` (`Command`), `⇧` (`Shift`), `⌥` (`Option`) and `⌃`
  (`Control`). Support `Next key`, a locked state with lock badge and holding
  modifiers while clicking. `Arrow keys` replaces the keyboard with arrows,
  `Home`, `End`, `PgUp`, `PgDn` and `Letter keys` to return.
- For other hosts, show arrows directly in the capsule.

Start Picture in Picture from the header or landscape controls. Switch to
view-only before floating and dismiss the full viewer. Tap to restore it.
Locking closes the floating window. Before opening another session, ask
`End Picture in Picture?` with `Cancel` and destructive `End viewing`.

### Desktop tools

With multiple authorized displays, let owners and recipients switch even in
view-only mode. Identify the primary display, number and logical size. Mark the
latest choice and show progress until its fitted picture appears. If the
current display disappears, cover its image and pause input until another
picture is ready. Offer remaining choices or the waiting message. Keep the
current control mode.

Limit clipboard transfer to explicit actions while in control. Support one
plain text item up to `1 MiB` or PNG up to `16 MiB`. Skip sensitive items.
Never paste automatically. Discard outdated offers on clipboard change, lock,
view-only, interruption or reconnect.

#### Privacy screen and quality on supported Macs

`Privacy screen` covers all physical displays while keeping the remote desktop
visible. Offer a switch and four previews, `On the clock`, `In the cloud`,
`No peeking` and `Black screen`. Explain that macOS dialogs can appear over
the cover and local input still works.

- During `Waiting for the remote Mac…`, keep the last confirmed choice and
  disable display and quality changes. Show the shield only for confirmed
  coverage. Remember confirmed choices per computer for the life of the
  workspace viewer. Report an unavailable cover.
- A successful local lock turns off the cover and returns to view-only mode.
  A failed lock leaves the cover on.
- Changing quality keeps the connection and cover in place and returns to
  view-only mode. Fit the new picture before allowing control again.
  Leave the physical display unchanged.

#### Android tools

Open private
[panels](../shared/components.md#menus-panels-and-confirmation-dialogs) from
the header overflow. Back returns to the same desktop.

- `Displays` offers single-choice rows, also reachable from fullscreen. Close
  it when only the current display remains.
- `Resolution` offers `Auto`, `1080p` (default), `1440p` and `4K` where
  supported. On Macs with live quality changes, close the picker if the active
  display disconnects. Keep it closed when video resumes. On other hosts,
  reconnect at the selected ceiling without changing the host display or
  leaving view-only mode. Offer `Reconnect at 1080p` for recovery.
- On supported Macs, open `Privacy screen` below `Resolution` for the
  `Cover Mac displays` switch and labeled previews. Keep the panel open across
  capture changes. Show the shield in the header and fullscreen capsule when
  the cover is on.
- `Connection statistics` updates every second with image size, codec, rendered
  frames per second, desktop throughput excluding clipboard transfers, `Direct`
  or `Relay` path and round-trip time.
- Show `Clipboard` only with host support and disable it while locked. Read
  locally on send. Allow a file up to `64 MiB` within host limits. Confirm
  delivery before showing success. Preview type or filename before requesting a
  remote copy. Use system copy feedback. Dismissal stops only the transfer.
  Offer `Try again` if it stalls. Losing control closes the clipboard panel.
  Regaining control leaves it closed.

#### iOS Control Center

The translucent drawer opens below the picture in portrait and at the trailing
edge in landscape. Use `PrimaryAction` amber on the Mini Map viewport frame,
`Live usage` meters, Control Center selected controls, active pointer toggle,
and armed or locked modifier labels.

- Mac hosts offer `All windows` (`panels-top-left`) and `Show desktop`
  (`monitor`).
- `Connection quality` shows `Direct` / `Relay`, latency, frame rate and a
  sparkline updated every second. Open `Last 30 seconds` charts for
  `Round-trip time` and `Display frame rate`.
- `Displays` uses a horizontal strip of cards. `Quality` offers `1080p`
  (default), `1440p` and `2160p`. On supported Macs, show `Privacy screen`
  below `Quality` and confirm live changes with `Change quality`.
  On other hosts, confirm with
  `Changing quality reconnects in view-only mode. You can take control again afterward.`
  and `Change quality and reconnect`.
- `Zoom controls` provides 25% steps, a `1×–4×` slider, `Fit` / `200%` / `300%`
  presets, map guidance and `Pan desktop`. `Shortcuts` opens the standalone key
  bar.
- `Clipboard` offers `Send` / `Receive`. Use `Preview local clipboard` then
  `Send to computer`, or `Copy to this device`. Limit transfers to text and
  PNG. Skip concealed, transient, auto-generated, file URL and password manager
  items. Offer `Take control` when viewing.

## Remote terminal

Create a shell on first entry if none exists. Attach directly to a single
shell. Prefer the last confirmed shell on reconnect. Otherwise let the member
choose among multiple shells. Preserve order, append new shells and use their
names or `Terminal N`.

`Terminal sessions` offers switching, `New terminal` and destructive
`End terminal`. Closing the viewer keeps shells running. Only the controller
can type or resize the terminal. Keep the grid fitted to the keyboard. Never
send input to a different shell or after losing control.

- **Android** opens the chooser automatically when needed. Show
  `This terminal is unavailable.` for a missing shell. Confirm `End <name>?`
  with `Running commands will stop for everyone who uses this terminal.` Show
  `View only` with tonal `Take control` until control is confirmed. Support
  hardware and software keyboards. Add latched `Ctrl` with pressed fill and a
  `1` outline before the shortcut keys.
- **iOS** offers a centered `Terminal sessions` button or the header picker.
  Check the active shell and show `Closing the viewer keeps terminals running.`
  Confirm `End this terminal for everyone?` with
  `Running commands will stop. Closing the viewer keeps the terminal running.`
  Show `Viewing this terminal` with bordered `Take control`. The bottom toolbar
  follows the keyboard with `New terminal`, `Ctrl+C` and `Keyboard` using the
  desktop shortcut bar. Terminal output cannot access the clipboard.

## Recovery and Back

Disconnect on pause or background and clear interrupted output. An explicitly
floating iOS viewer may continue until restored, closed or locked. Locking
closes both active and floating iOS viewers. Explain offline, unsupported or
denied access. Use the same denial for missing and no-longer-shared
connections. Offer explicit
[Reconnect](../shared/state-and-feedback.md#automatic-retries) with fresh
access checks and no input replay. Close the viewer on loss of workspace
access, device removal or departure from detail.

- Android Back dismisses keyboard, tool panel or fullscreen before leaving. App
  bar Back also hides the keyboard first. Interruption exits fullscreen.
- Closing on iOS dismisses tools, keyboard and landscape lock. Return to the
  initiating list or detail.

## Verification

- Check mode switching and Back from both entry points
  in short and narrow windows and at large text sizes in both themes.
- Check screenshots, screen recording and Recents for both modes on Android,
  including with a tool open. Check preview privacy on iOS.
- Verify pointer gestures, zoom, display loss and control changes without
  unintended clicks.
- Check shortcuts, committed text and paste errors across keyboard and
  orientation changes.
- Check clipboard consent, limits, sensitive items and lock behavior.
- Confirm view-only floating playback, replacement confirmation and recovery
  after interruption.
- Verify shell selection, controller-only input and the distinction between
  leaving and ending a terminal.
- Check all four Mac covers, the shield, failed activation and both lock
  outcomes. Verify view-only after live quality changes with or without a
  cover, and reconnection without the tool on unsupported hosts.
