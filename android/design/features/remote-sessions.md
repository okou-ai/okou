# Remote sessions

Directory browsing, Okou Cloud Computers, setup, device management, and System
usage live in [Computers](computers.md).

## Entry and session chrome

On the computer's card in the list and in its [detail](computers.md#computer-detail),
place the session modes as equal-width themed
Material buttons, `48dp` tall at the `14dp` control radius with `12 × 8dp`
content padding, a `16dp` glyph `6dp` before a `bodyMedium` medium label, `8dp`
apart, stacking full width above `1.3×` font scale. `Desktop` (`monitor`) is
filled in ink (`OnSurface` with a `Surface` label) and `Terminal` (`terminal`)
uses the borderless `FloatingControl` fill with an `OnSurface` label. A mode
waits at `50 %` opacity while its host is being checked, and is not drawn once
its host is known to be offline.

Show only modes advertised by a connection on a computer supporting interactive
service sessions. Enable each owned mode only for a matching online connection;
for a shared computer, confirm reachability and membership on open. Personal
sessions leave Agent access unchanged.

Open one full-window viewer over the page it was started from (including on wide
tablets). Verify the current workspace when required and authorize only the
selected operation. Show `Connecting…` until the host responds. Keep the screen
private in system previews.

- **Bar:** Use the shared small app bar with Back, the
  computer name (`titleMedium`) over the session status (`bodySmall`, muted),
  the session tools and a `⋮` overflow menu.
- **Mode switch:** When the computer offers both modes, a full-width `Desktop` /
  `Terminal` segmented control sits under the bar with `16dp` side and `8dp`
  vertical padding, replacing the bar's divider; the mode without a reachable
  connection is disabled. Switching releases the previous connection.
- **Waiting and failure:** The remote picture's area is the fixed `mediaScrim`;
  while it connects, its `20dp` spinner and any `Waiting for a display…` text
  use `mediaForeground`. Other spinners are muted (`OnSurfaceVariant`). A failed
  or interrupted session shows its reason in `bodyLarge` and `Reconnect` as the
  amber primary action, `12dp` apart in `20dp` padding.

## Remote desktop

Keep `Connecting…` visible while the host waits for screen-sharing permission
(up to 90 seconds); Back cancels the attempt. Fit the display without distorting
its aspect ratio. Support pinch-to-zoom, panning the enlarged display, and
`Fit to screen` reset.

- **Pointer & touchpad:** A single tap on the display targets that pixel. Two
  fingers on the display never click, even if both lift before zooming. In
  portrait, offer a separate touchpad for relative movement, tap for left-click
  and two-finger scrolling. Track direction reversals and retain fractional
  movement during slow scrolls. On Linux or when the host system is unknown,
  long press for right-click and never click from a two-finger gesture.
- On the **Mac touchpad**, hold one finger to press the left button, move to drag and
  lift to release. Release on cancellation, entering view-only mode or switching
  displays. Tap with two fingers for right-click, slide to scroll or pinch to
  zoom in steps in apps that support Mac zoom shortcuts. Swipe with three or
  four fingers left or right to bring in the adjacent desktop, up for Mission
  Control or down for the current app's windows. Trigger one action per swipe
  using the standard Mac shortcuts. Lifting fingers in sequence never adds a click.
  Display gestures continue to zoom and pan the local picture.
- **Touchpad look:** Use a borderless `TonalFill` pad at the `20dp` card radius
  with a muted `24dp` `monitor` glyph, `Trackpad` (`bodyMedium`) and its help
  (`bodySmall`) in muted text, `12dp` padding, and `8dp` spacing. It sits below
  the desktop tools, `28 %` of the available height kept within `100–232dp`,
  with `16dp` side and `8dp` vertical insets.
- **Tool row:** Directly under the picture, equal-width ink text buttons with
  `12dp` side padding, each a `20dp` glyph `4dp` over a `bodySmall` caption, in
  this order: `Zoom`, which doubles the picture around the pointer and then
  reads `Fit`; `Keyboard`; `Full screen`; and
  `View only` with `lock` or `Take control` with `monitor`. Each is at least
  `48dp` tall at the `8dp` radius.
- **Shortcut keys:** While the keyboard is open, a sideways-scrolling strip
  (`Esc`, `Tab`, arrows) sits above the IME: borderless Material buttons at
  least `48dp` square on `TonalFill` at `8dp` corners with `bodyMedium` medium
  labels, `4dp` apart in `8 × 4dp` padding (latched modifier keys such as
  `Ctrl` step to `FillPressed` with a `1dp` `Outline` border).
- **Fullscreen:** The display and `Exit fullscreen` icons float in one flat
  capsule (the shared [floating
  surface](../../../mobile/design/shared/components.md#floating-controls), no shadow).
- **Window, keyboard & control mode:** Expose the display to accessibility
  services as `Remote desktop`. Prioritize the display in short windows and
  keep zoomed bounds valid across window or keyboard resizes. Offer keyboard
  input and fullscreen; send committed text before subsequent keys such as
  Enter without forwarding IME composition. Start in control. `View only` stops
  remote input while preserving local zoom. `Take control` resumes at the last
  pointer position sent to that display.

### Desktop tools

The `⋮` menu holds these tools, for desktop-only computers too, opening each
tool in a private [shared adaptive
panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) above the
viewer (Back returns to the same desktop):

- **Displays:** Let owners and sharing recipients switch between authorized
  displays on the same stream (including in view-only mode) whenever more than
  one display is available; in fullscreen, also expose a display button beside
  `Exit fullscreen`. Use single-choice rows showing display number, primary
  marker, and logical size. Check the latest choice while switching, ignore
  repeated taps on it, allow changing choice before the host replies, and keep
  progress visible until the new picture arrives. Refresh choices as displays
  change (keeping the current view when another display changes; closing the
  picker if the active display becomes the sole display without auto-reopening
  on reconnect; covering the old picture, stopping input, and letting the
  member pick from any remaining displays—or showing `Waiting for a display…`
  when none remain—if the active display disappears). Fit each new capture,
  discard stale gestures, preserve control/view-only mode, and resume input
  only after the first new picture.
- **Resolution:** Single-choice rows for `Auto`, `1080p` (default), `1440p`,
  and `4K` where decoding is supported. Changing the capture ceiling starts a
  new stream while retaining view-only mode and leaving the host display
  unchanged.
- **Connection statistics:** Show actual image size and codec, rendered frames
  per second, desktop upload and download rates, selected connection path
  (`Direct` or `Relay`), and round-trip time, sampling once per second while
  visible and excluding clipboard transfers.
- **Clipboard:** Available during control once the host confirms support for
  the current desktop (hidden when unsupported; actions disabled while locked
  and resumed on unlock). Read the phone clipboard only on explicit send
  (supporting one plain text item up to `1 MiB`, PNG up to `16 MiB`, or file up
  to `64 MiB` within host limits, skipping sensitive items). Confirm the host
  write before reporting success even if the computer clipboard changes mid-
  upload; never type or paste automatically. For a new computer copy, display
  its type or filename before copying to the phone, fetch file bytes only on
  request, use system copy feedback when available, and keep transfer actions
  in place when an offer changes. Dismissing a pending transfer cancels only
  the clipboard helper; offer `Try again` if the helper stops responding, and
  discard earlier offers on change, lock, view-only, interruption, or reconnect.

## Remote terminal

Create a shell when none exists on first entry, attach directly when only one
shell exists, or present the shared adaptive `Terminal sessions` panel when
multiple shells exist. On refresh, preserve the relative order of surviving
shells, update titles, and append new shells, using the same name or numbered
fallback (`Terminal N`) in both the picker and the end confirmation. Prefer the
last host-confirmed shell on reconnect.

- Expose shell switching, `New terminal`, and `End terminal` in the panel.
  Confirm `End terminal` via the shared confirmation dialog explaining that
  running commands stop for everyone. `New terminal` is outlined, `End terminal`
  a red text action, and `This terminal is unavailable.` a muted status line.
  Back only closes the viewer.
- Until the host confirms control, a row above the terminal (`16dp` side
  padding) shows `View only` in `bodyMedium` with an outlined `Take control` at
  its trailing edge. Offer native IME, hardware keys, and a scrollable strip of
  the same shortcut keys as the desktop (honoring the shell's cursor key mode
  and consuming Ctrl like physical keys); a latched `Ctrl` takes the pressed
  fill and an `Outline` hairline, never amber. Only the
  controller sends input or size changes.
- If the previous shell exits during a switch or creation, wait for the host's
  reply before offering another choice or enabling input. Send accepted
  keystrokes in order before a shell switch, discard queued input if control is
  revoked, and keep the host grid aligned with the latest local size across
  rapid keyboard show/hide cycles.

## Recovery and Back

Disconnect the active session on pause (even if resumed before the next frame)
and clear live output on interruption. Offer explicit `Reconnect` on
interruption with fresh access checks (per
[interactive session reconnect rules](../../../mobile/design/shared/state-and-feedback.md#automatic-retries))
and never replay input. Explain denial, offline, or unsupported hosts in the
viewer; show the same access-denied message for a missing or no-longer-shared
connection without disclosing whether the computer exists. Retire the viewer on
loss of workspace access, device removal, or leaving detail.

System Back dismisses the keyboard, open tool panel, or fullscreen mode before
closing the viewer and restoring detail; the app bar Back button also dismisses
a visible keyboard first while keeping the session connected. An interruption
exits fullscreen mode, and with the keyboard hidden a single Back from the
recovery screen returns to computer detail.

## Verification

- Verify per-connection mode availability, owner vs. shared access checks,
  reverification, mode switching, revocation, and explicit `Reconnect` without
  stale frames or replayed input.
- Verify desktop zoom/pan/pointer accuracy, portrait touchpad gestures on Mac
  and Linux, drag release during control changes,
  multi-display switching (including fullscreen picker, rapid switch, and
  display removal/reconnect), resolution changes, live connection statistics,
  and clipboard privacy/cancellation/retry.
- Verify terminal creation, attach, takeover, switching, confirmed termination,
  shortcut strip, Back precedence, and IME/landscape/split-screen/`200%` font
  behavior.
- Verify visual presentation in light and dark: the ink `Desktop` button and
  borderless tonal `Terminal` button, stacked modes at large font sizes,
  desktop tools, touchpad, shortcut keys (including latched `Ctrl`), and the
  scrim behind the remote picture while it connects.
