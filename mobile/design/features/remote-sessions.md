# Remote sessions

Directory browsing, Okou Cloud Computers, setup, device management, and System
usage / Live usage live in [Computers](computers.md).

## Entry and session chrome

Show only modes advertised by a connection on a computer supporting interactive
service sessions (`Desktop`, `Terminal`). Enable each owned mode only for a
matching online connection; for a shared computer, confirm reachability and
membership on open. Personal sessions leave Agent access unchanged.

Open one full-window viewer over the page it was started from (including on wide
tablets), forcing **dark chrome** on both Android and iOS regardless of app
appearance. Verify the current workspace when required and authorize only the
selected operation via a single-use stream grant. Show `Connecting…` until the
host responds. Keep the screen private in system previews (secure window
privacy on Android; privacy-sensitive rendering plus closing active and Picture
in Picture sessions when the device locks on iOS).

- **Top bar:** Back / Close control, computer name over session status
  (`Connecting…`, `In control`, or `View only`; iOS also shows `Disconnected`
  in the subtitle, whereas Android clears the subtitle on Recovery and shows
  the failure reason in the viewer body), and session tools.
- **Mode switch:** When the computer offers both modes, show a `Desktop` /
  `Terminal` segmented control under the bar; switching releases the previous
  connection.
- **Waiting and failure:** The remote picture area uses the fixed dark media
  scrim (`Waiting for a display…`,
  `Display disconnected. Choose another display.`, or a light spinner while
  connecting). A failed or interrupted session shows its reason with a
  filled primary `Reconnect` button.

### Platform differences (Entry and session chrome)

- **Android:**
  - **Session buttons:** On the computer's card and in its
    [detail](computers.md#computer-detail), place the session modes as
    equal-width themed Material buttons, `48dp` tall at the `14dp` control
    radius with `12 × 8dp` content padding, a `16dp` glyph `6dp` before a
    `bodyMedium` medium label, `8dp` apart, stacking full width above `1.3×`
    font scale. `Desktop` (`monitor`) is filled in ink (`OnSurface` with a
    `Surface` label) and `Terminal` (`terminal`) uses the borderless
    `FloatingControl` fill with an `OnSurface` label. A mode waits at `50%`
    opacity while its host is being checked, and is not drawn once its host is
    known to be offline.
  - **Chrome & theme:** Use the dark variant of the selected workspace palette
    for the page and controls regardless of app appearance. Use the shared
    small app bar (Back, `titleMedium` computer name over muted `bodySmall`
    status, session tools, and a `⋮` overflow menu). The full-width `Desktop` /
    `Terminal` segmented control replaces the divider below the bar with
    `16dp` side and `8dp` vertical padding. Disable any mode without a
    reachable connection. While connecting on the media scrim, the `20dp`
    spinner and `Waiting for a display…` use the light media foreground.
    Other spinners are muted (`OnSurfaceVariant`). Failure copy uses
    `bodyLarge` with `Reconnect` `12dp` apart in `20dp` padding.
- **iOS:**
  - **Session buttons:** List cards offer `Desktop` and `Terminal` (and
    `Computer details` adds a **`View only`** desktop button beside them).
    Offline or status-unavailable owned cards show `Check connection` /
    `Try again` instead of hiding the row; tapping a session while checking
    shows a 3-second `Checking connection…` row with `Cancel`.
  - **Chrome & theme:** Forces dark chrome regardless of app appearance. The
    top header holds Back (`chevron-left`, labeled `Close`), computer name over
    status, pointer-mode toggle, Picture in Picture start button,
    `Control Center` (`sliders-horizontal`), or the terminal shell picker (`chevron-down`)
    in terminal mode, above a native segmented `Desktop` / `Terminal` picker
    when both modes are available.

## Remote desktop

Keep `Connecting…` visible while the host waits for screen-sharing permission
(up to 90 seconds on Android); closing or Back cancels the attempt. Fit the
display without distorting its aspect ratio. Support pinch-to-zoom, panning the
enlarged display, and a quick `Zoom` / `Fit` toggle (resetting to fit the
screen via `Fit`).

Send committed text before subsequent keys such as Enter without forwarding IME
composition. `View only` (`lock`) stops remote input while preserving local
zoom; `Take control` (`monitor`) resumes input.

### Platform differences (Remote desktop)

- **Android:**
  - **Pointer & portrait touchpad:** A single tap on the display targets that
    pixel. Two fingers on the display never click, even if both lift before
    zooming. In portrait, offer a separate touchpad card below the desktop tools
    for relative movement, tap for left-click, and two-finger scrolling (tracking
    direction reversals and retaining fractional movement during slow scrolls).
    On Linux or when the host system is unknown, long press for right-click and
    never click from a two-finger gesture.
  - **Mac touchpad gestures:** Hold one finger to press the left button, move to
    drag, and lift to release (releasing on cancellation, entering view-only
    mode, or switching displays). Tap with two fingers for right-click, slide to
    scroll, or pinch to zoom in steps in apps that support Mac zoom shortcuts.
    Swipe with three or four fingers left or right to bring in the adjacent
    desktop, up for Mission Control, or down for the current app's windows —
    triggering one action per swipe using standard Mac shortcuts, with
    sequential finger lifts never adding a click. Display gestures continue to
    zoom and pan the local picture.
  - **Touchpad look:** Borderless `TonalFill` pad at the `20dp` card radius with
    a muted `24dp` `monitor` glyph, `Trackpad` (`bodyMedium`), and help text
    (`bodySmall`) in muted text, `12dp` padding, and `8dp` spacing, sized to
    `28%` of available height clamped within `100–232dp`, with `16dp` side and
    `8dp` vertical insets.
  - **Tool row:** Directly under the picture, equal-width ink text buttons with
    `12dp` side padding (`>= 48dp` tall, `8dp` radius, `20dp` glyph `4dp` over a
    `bodySmall` caption) in order: `Zoom` (doubles the picture around the
    pointer and then reads `Fit`), `Keyboard`, **`Fullscreen`**, and
    `View only` (`lock`) / `Take control` (`monitor`).
  - **Shortcut keys:** While the keyboard is open, a sideways-scrolling strip
    (`Esc`, `Tab`, and arrows) sits above the IME: borderless Material buttons
    `>= 48dp` square on `TonalFill` at `8dp` corners with `bodyMedium` medium
    labels, `4dp` apart in `8 × 4dp` padding (latched `Ctrl` is offered in
    [Remote terminal](#remote-terminal) rather than Desktop). Committed pastes
    beyond the bounded input limit or remaining queue capacity are rejected
    before sending any part without disconnecting the session, showing a
    [floating feedback bar](../shared/state-and-feedback.md#floating-feedback-and-undo)
    `8dp` above the bottom bar (`Couldn’t send text. Paste a shorter piece.` or
    `Couldn’t send text while earlier input is catching up. Try again.`).
  - **Fullscreen:** The display and `Exit fullscreen` icons float in one flat
    capsule (the shared
    [floating surface](../shared/components.md#floating-controls), no shadow).
  - **Window, accessibility & control mode:** Expose the display to
    accessibility services as `Remote desktop`. Prioritize the display in short
    windows and keep zoomed bounds valid across window or keyboard resizes.
    Start in control; `Take control` resumes at the last pointer position sent
    to that display.
- **iOS:**
  - **Whole-surface pointer toggle:** Instead of a separate portrait touchpad
    card, toggles the entire video surface between **Trackpad mode** (default,
    persisted per scene: relative cursor movement with a local click ring,
    single-finger tap for left-click, two-finger tap for right-click,
    long-press-drag, and two-finger scroll) and **Direct touch**, plus a
    temporary **`Pan desktop`** mode entered from Zoom controls (exited via the
    header `Stop panning` hand control).
  - **iPhone rotation and tools:** Directly under the picture sit
    `Zoom` / `Fit`, `Keyboard` (tap to open system keyboard; touch and hold to
    open standalone `Shortcuts`), **`Landscape`** (explicitly rotates to
    landscape), and `View only` / `Take control`. In landscape, the top header,
    mode switch, and bottom tools hide in favor of a collapsible top-trailing
    translucent capsule (`Show controls` / `Hide controls` chevron, pointer
    mode, keyboard, control toggle, `Control Center`, Picture in Picture,
    `Portrait`, and `Close`). Omit both rotation actions on a folding display.
  - **iPad:** Follow system rotation without a manual orientation button or
    a rotation lock on exit. Keep the header, available connection modes, and
    bottom tools visible in regular-height windows in both orientations.
    Short landscape windows use the floating controls.
  - **Keyboard & Mac modifier capsule:** Dark capsule accessory bar above the
    IME (also shown standalone without the IME via long-press `Keyboard` or
    Control Center `Shortcuts`): `Esc`, `Tab`, and on Mac hosts `⌘` (`Command`),
    `⇧` (`Shift`), `⌥` (`Option`), and `⌃` (`Control`) supporting one-shot
    (`Next key`), locked (with lock badge), and simultaneous hold-while-clicking,
    plus an **`Arrow keys`** pad toggle replacing the system keyboard with a
    directional grid (`Home`, `End`, `PgUp`, `PgDn`, arrow keys, and
    `Letter keys` return). Non-Mac hosts show arrow keys directly in the
    capsule.
  - **Interactive Mini Map (iOS-only):** When zoomed (`> 1×`) with cropped
    display area, overlays a live bottom-trailing miniature display preview with
    an amber viewport frame; dragging inside the mini map pans the local
    viewport without moving the remote cursor (`Move viewport`).
  - **Picture in Picture (iOS-only):** Opt-in floating view-only desktop window
    launched from the header or landscape PiP button (never auto-starts from
    inline playback; switches the stream to view-only before starting PiP).
    Dismisses the full-screen viewer while floating, restores the full viewer
    when tapped, closes automatically when the device locks, and prompts
    `"End Picture in Picture?"` (`Cancel` / destructive `End viewing`) if
    opening a different computer session while floating.

### Desktop tools

Both platforms expose multi-display switching, stream resolution/quality
ceilings (`1080p` default), 1-second live connection statistics (`Direct` or
`Relay`, round-trip time, and rendered FPS), and explicit opt-in clipboard
transfer during control (never syncing or pasting automatically; supporting
plain text up to `1 MiB` and PNG up to `16 MiB`, skipping sensitive items, and
discarding offers on change, lock, view-only, interruption, or reconnect).

- **Displays (shared semantics):** Let owners and sharing recipients switch
  between authorized displays on the same stream (including in view-only mode)
  whenever more than one display is available, showing display identity /
  primary marker and logical size. Check the latest choice while switching,
  ignore repeated taps on it, allow changing choice before the host replies,
  and keep progress visible until the new picture arrives. Refresh choices as
  displays change (keeping the current view when another display changes;
  covering the old picture, stopping input, and letting the member pick from
  remaining displays—or showing `Waiting for a display…` when none remain—if the
  active display disappears). Fit each new capture, discard stale gestures,
  preserve control/view-only mode, and resume input only after the first new
  picture.
- **Privacy screen (supported Macs):** Cover all physical displays while the
  remote desktop stays visible. Offer a switch and four previews, `On the clock`,
  `In the cloud`, `No peeking` and `Black screen`. Explain that macOS dialogs
  can appear over the cover and local input still works. During
  `Waiting for the remote Mac…`, keep the last confirmed selection and block
  competing display or quality changes. Show the shield only for confirmed
  coverage. Remember confirmed choices per computer while the workspace viewer
  lives. Report an unavailable cover. A successful local lock turns off the
  cover and returns the viewer to view only. A failed lock keeps the cover on.
- **Quality on these Macs:** Changing the capture limit keeps the connection
  open, preserves the active cover and returns to view only. Fit the new
  picture before allowing control again. The physical display stays unchanged.

#### Platform differences (Desktop tools)

- **Android:**
  - The header `⋮` menu holds these tools (for desktop-only computers too),
    opening each tool in a private
    [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    above the viewer (Back returns to the same desktop):
  - **Displays:** Single-choice rows showing display number, primary marker, and
    logical size; in fullscreen, also expose a display button beside
    `Exit fullscreen`. Closes the picker if the active display becomes the sole
    display without auto-reopening on reconnect.
  - **Resolution:** Single-choice rows for `Auto`, `1080p` (default), `1440p`,
    and `4K` where decoding is supported (with `Reconnect at 1080p` recovery
    when needed). On Macs that support live changes, close the picker if the
    active display disconnects. It stays closed when video resumes. On other
    hosts changing the capture ceiling starts a new stream while retaining
    view-only mode and leaving the host display unchanged.
  - **Privacy screen:** Open `Privacy screen` below `Resolution` to reach the
    `Cover Mac displays` switch and labeled previews. Keep the panel open
    across capture changes. Show the shield in the header and the fullscreen
    capsule when the cover is on.
  - **Connection statistics:** Shows actual image size and codec, rendered
    frames per second, desktop upload and download rates, selected connection
    path (`Direct` or `Relay`), and round-trip time, sampling once per second
    while visible and excluding clipboard transfers.
  - **Clipboard:** Available during control once the host confirms support for
    the current desktop (hidden when unsupported; actions disabled while locked
    and resumed on unlock). Reads the phone clipboard only on explicit send
    (supporting one plain text item up to `1 MiB`, PNG up to `16 MiB`, or file
    up to `64 MiB` within host limits, skipping sensitive items). Confirms the
    host write before reporting success even if the computer clipboard changes
    mid-upload; never types or pastes automatically. For a new computer copy,
    displays its type or filename before copying to the phone, fetches file
    bytes only on request, uses system copy feedback when available, and keeps
    transfer actions in place when an offer changes. Dismissing a pending
    transfer cancels only the clipboard helper; offers `Try again` if the helper
    stops responding, and discards earlier offers on change, lock, view-only,
    interruption, or reconnect. Losing control closes the panel. Taking control
    again leaves it closed until the user opens it.
- **iOS:**
  - The header/landscape `sliders-horizontal` button opens an inline translucent
    **`Control Center`** drawer (below the picture in portrait, trailing side in
    landscape) containing:
  - **Mac quick actions (macOS hosts only):** `All windows` (`panels-top-left`)
    and `Show desktop` (`monitor`) buttons at the top of the drawer.
  - **Connection quality:** Summary row (`Direct`/`Relay`, RTT, FPS, mini
    sparkline) drilling into `Last 30 seconds` charts for `Round-trip time` and
    `Display frame rate` (does not display codec, image dimensions, or byte
    throughput).
  - **Displays:** Horizontal card strip of available displays (`Primary` or
    `Display N` with `W × H` logical dimensions).
  - **Quality:** Segmented picker for `1080p` (default), `1440p`, and `2160p`
    (no `Auto` option). Show `Privacy screen` below it on supported Macs and
    confirm quality changes there with `Change quality`. On other hosts use
    `Change quality and reconnect` with the confirmation
    “Changing quality reconnects in view-only mode. You can take control again
    afterward.”
  - **Zoom controls:** Subpage with `-` / `+` 25% steps, `1×–4×` slider, `Fit` /
    `200%` / `300%` presets, mini-map guidance, and `Pan desktop`.
  - **Shortcuts:** Opens the standalone dark key/modifier capsule bar.
  - **Clipboard:** Subpage with `Send` / `Receive` segmented control, explicit
    `Preview local clipboard` → `Send to computer` (invalidating the preview if
    the local pasteboard changes before sending), and `Copy to this device`.
    Supports plain text (`<= 1 MiB`) and PNG (`<= 16 MiB`) only (no `64 MiB`
    file transfer), skips concealed/transient/auto-generated/file-URL/password-
    manager items, and offers `Take control` when opened in view-only mode.

## Remote terminal

Create a shell when none exists on first entry, attach directly when only one
shell exists, or offer `Terminal sessions` selection when multiple shells exist
without a matching resume target. On refresh, preserve the relative order of
surviving shells, update titles, and append new shells, using the shell name or
numbered fallback (`Terminal N`). Prefer the last host-confirmed shell on
reconnect.

Expose shell switching, `New terminal`, and `End terminal` in `Terminal
sessions`, guarding `End terminal` behind a destructive confirmation warning
that running commands will stop for everyone. Only the controller sends input
or size changes; keep the host grid aligned with the latest local size across
rapid keyboard show/hide cycles.

### Platform differences (Remote terminal)

- **Android:**
  - Automatically opens the shared adaptive `Terminal sessions` panel when
    multiple shells exist on entry: `New terminal` is a tonal button,
    `End terminal` is a red text action, and `This terminal is unavailable.` is
    a muted status line. `End terminal` confirms with title `End <name>?` (using
    the shell name or `Terminal N`) and body
    `Running commands will stop for everyone who uses this terminal.`.
    Back only closes the viewer.
  - Until the host confirms control, a row above the terminal (`16dp` side
    padding) shows `View only` in `bodyMedium` with a tonal `Take control`
    button at its trailing edge.
  - Offers native IME, hardware keys, and a scrollable shortcut strip shown
    whenever in control (adding latched `Ctrl` ahead of `Esc`, `Tab`, and
    arrows, honoring the shell's cursor key mode and consuming `Ctrl` like
    physical keys; a latched `Ctrl` steps to the pressed fill with a `1dp`
    `Outline` border, never amber).
  - If the previous shell exits during a switch or creation, waits for the
    host's reply before offering another choice or enabling input. Sends
    accepted keystrokes in order before a shell switch and discards queued input
    if control is revoked.
- **iOS:**
  - When multiple shells exist without a matching resume target, shows a
    centered `Terminal sessions` button on the canvas rather than auto-opening
    the sheet. The header shell picker button (`<title>` + `chevron-down`) opens
    the `Terminal sessions` sheet (with a checkmark on the active shell,
    `New terminal`, destructive `End terminal`, and footer
    `"Closing the viewer keeps terminals running."`). `End terminal` confirms
    with fixed title `End this terminal for everyone?` and body
    `Running commands will stop. Closing the viewer keeps the terminal running.`.
  - View-only banner above the terminal reads `Viewing this terminal` with a
    bordered `Take control` button.
  - A bottom toolbar tracks the keyboard and offers `New terminal`, `Ctrl+C`,
    and `Keyboard` (hosting the same dark capsule shortcut bar and `Arrow keys`
    pad as desktop; terminal escape-sequence clipboard reads/writes are denied).

## Recovery and Back

Disconnect the active session on pause/background (even if resumed before the
next frame; on iOS, an explicitly started view-only Picture in Picture stream
remains floating until closed, restored, or the device locks) and clear live
output on interruption. Offer explicit `Reconnect` on interruption with fresh
access checks (per
[interactive session reconnect rules](../shared/state-and-feedback.md#automatic-retries))
and never replay input. Explain denial, offline, or unsupported hosts in the
viewer; show the same access-denied message for a missing or no-longer-shared
connection without disclosing whether the computer exists. Retire the viewer on
loss of workspace access, device removal, or leaving detail.

- **Android:** System Back dismisses the keyboard, open tool panel, or
  fullscreen mode before closing the viewer and restoring detail; the app bar
  Back button also dismisses a visible keyboard first while keeping the session
  connected. An interruption exits fullscreen mode, and with the keyboard hidden
  a single Back from the recovery screen returns to computer detail.
- **iOS:** Closing the viewer dismisses tools, keyboard, and landscape lock
  before returning to the computer list or detail; if a failure occurred, the
  underlying stream closes immediately (unless retained by active PiP). Device
  lock (protected data becoming unavailable) closes any active or floating PiP
  viewer.

## Verification

- Verify per-connection mode availability, owner vs. shared access checks,
  reverification, single-use stream authorization, mode switching, revocation,
  and explicit `Reconnect` without stale frames or replayed input on both
  Android and iOS.
- Verify aspect-fit display rendering, pinch-zoom/pan/`Zoom`↔`Fit`,
  committed-text keyboard forwarding, `View only` / `Take control`,
  multi-display switching (including rapid switch and display removal/reconnect),
  1s live Direct/Relay + RTT + FPS stats, explicit opt-in clipboard privacy
  (text `<= 1 MiB`, PNG `<= 16 MiB`, sensitive item skip, invalidation on
  lock/view-only/interruption), and multi-shell terminal lifecycle
  (`New terminal`, `End terminal` confirmation, controller-only input/resize) on both
  platforms.
- On a supported Mac, verify all four covers, confirmed Off, failed activation,
  both local lock outcomes, reconnect and a quality change with and without a
  cover. Check that the shield follows the Mac and input stays off after a
  quality change. Verify older hosts hide the tool and still reconnect.
- On Android: verify dark viewer chrome and recovery actions after changing
  the workspace palette, ink `Desktop` and borderless tonal `Terminal`
  buttons (stacked above `1.3×`), portrait `Trackpad` card
  (Mac 3/4-finger gestures, drag release during control changes, Linux long-press
  right-click), `Fullscreen` / `Exit fullscreen` floating flat capsule +
  fullscreen display button, `⋮` separate tool panels (`Displays`, `Resolution`
  with `Auto`/`1080p`/`1440p`/`4K`, `Privacy screen`, `Connection statistics` with codec/size/
  throughput, `Clipboard` including `64 MiB` files), Desktop shortcut strip
  (`Esc`, `Tab`, arrows) and Terminal shortcut strip with latched `Ctrl`, Back
  precedence, and IME/landscape/split-screen/`200%` font behavior.
- On iOS: verify forced dark chrome, whole-surface `Trackpad` vs. `Direct touch`
  with `Pan desktop` and local click ring, `Landscape` rotation with collapsible
  floating capsule, inline `Control Center` drawer (Mac-only `All windows` /
  `Show desktop`, `Connection quality` 30s
  sparklines, `Displays`, `Quality` `1080p`/`1440p`/`2160p` confirmation,
  `Privacy screen`, `Zoom controls`, `Shortcuts`, `Clipboard` `Send`/`Receive` text
  and PNG), Mac `⌘`/`⇧`/`⌥`/`⌃` one-shot/locked/hold-while-clicking capsule and
  `Arrow keys` pad (`Home`/`End`/`PgUp`/`PgDn`), terminal header shell picker +
  bottom bar (`New terminal`/`Ctrl+C`/`Keyboard`) + `Viewing this terminal`,
  Interactive Mini Map when zoomed (`> 1×`), and Picture in Picture (opt-in
  view-only, lock-screen close, `End Picture in Picture?` replacement alert).
