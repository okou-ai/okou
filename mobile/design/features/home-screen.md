# Home screen and system quick entries

Both Android and iOS provide native entry surfaces outside the app so users can
capture a task or review active conversations with one tap: launcher/Home Screen
shortcuts, system quick controls, and widgets. All surfaces honor system light
and dark appearance, protect private conversation titles when locked or signed
out, and reuse existing app capabilities without duplicating chat flows.

For Android manifest-export and entry-point security boundaries, see [Public
Android Entry
Points](../../../docs/android/android-development.md#public-android-entry-points).

## Shared entry routing

- **One-shot delivery:** Consume external launch actions once on arrival so task
  switching, recents relaunch, or configuration recreation never replays an
  action. Dismiss transient overlays and sheets before navigating.
- **Draft safety:** Never overwrite an existing unsent new-chat draft and never
  auto-send a message on launch.
- **Workspace gating:** While signed out, restoring, picking a workspace,
  signing out, or blocked by a required update, hold non-account-specific
  actions (`New chat` and `Voice input` / `Voice Input`) one-shot until an
  active workspace becomes ready.
  - **Android:** Discards held actions on session end or access loss. For
    chat-specific launches, verifies user identity and workspace
    access—discarding silently on user mismatch and switching authorized
    workspaces using the same verification and error feedback as
    [notification taps](notifications.md#tap-routing-and-tray-sync).
  - **iOS:** Cancels a pending voice-input start if the app enters the
    background before an active workspace is ready. For widget chat links, opens
    the chat only when the active workspace matches the link's workspace.
- **Composer handoff:** Run one-shot composer actions once the composer is
  resumed and ready. On Android, if camera hardware or a camera app is
  unavailable, stay on New Chat and show the standard `Couldn’t open a camera
  app.` Snackbar.

| Quick entry | Platforms     | Destination and immediate behavior                                                                  |
| ----------- | ------------- | --------------------------------------------------------------------------------------------------- |
| New chat    | Android, iOS  | Open New Chat, focus the composer, and show the keyboard.                                           |
| Voice input | Android, iOS  | Open New Chat and start tap-to-record voice capture through the standard permission flow.           |
| Take photo  | Android       | Open New Chat and launch system camera capture attached to the new-chat draft.                      |
| Photos      | Android       | Open New Chat and launch the system photo/video picker.                                             |
| Files       | Android       | Open New Chat and launch the system document picker.                                                |
| Search      | Android       | Open [Workspace search](workspace-search.md) with the search field focused.                         |
| Open chat   | Android, iOS  | Verify workspace access (or match active workspace on iOS), resolve the thread, and open the chat.  |

## App Shortcuts

- **Android:** Long-pressing the launcher icon exposes three static actions plus
  up to two dynamic chat shortcuts (staying within launchers capped at four
  visible slots). Do not add in-app "Pin to Home screen" shortcut UI.
  - **Static shortcuts:** `New chat`, `Voice input`, and `Take photo`, using
    adaptive Material 3 shortcut icons (tinted container with Lucide
    `square-pen`, `mic`, and `camera` glyphs legible on light and dark
    launchers).
  - **Dynamic shortcuts:** Up to two highest-priority confirmed chats from the
    active workspace using the shared priority list below (adaptive
    `message-square` shortcut icon; untitled chats fall back to `New chat`).
    Clear all dynamic shortcuts immediately on sign-out, account change,
    workspace switch, or access loss.
- **iOS:** Exposes two static Home Screen Quick Actions on app-icon long press
  plus two system App Shortcuts (App Intents) for Spotlight, Siri, and Shortcuts:
  - **Home Screen Quick Actions:** `New chat` (Lucide `square-pen`) and `Voice
    Input` (Lucide `mic`).
  - **App Shortcuts (App Intents):** `New chat` (`"New <App> chat"`) and `Voice
    Input` (`"Start voice input in <App>"`), opening the app to New Chat or
    voice input without sending. Because system App Shortcuts accept only SF
    Symbols, they use `square.and.pencil` and `mic` as a registered system-surface
    exception.

## Quick Settings Tiles

Both platforms expose two stateless one-shot system controls for instant text or
voice capture from anywhere on the device:

- **Android (Quick Settings Tiles):** Provide two stateless one-shot Quick
  Settings tiles (always reported inactive):

  | Label        | Subtitle (API 29+) | Monochrome icon | Action      |
  | ------------ | ------------------ | --------------- | ----------- |
  | `Okou Chat`  | `New chat`         | Okou mark       | New chat    |
  | `Okou Voice` | `Voice input`      | `mic`           | Voice input |

  Prompt device unlock when triggered from a locked screen and collapse the
  notification shade when opening Okou.
- **iOS (Control Center, Lock Screen, and Action Button):** Provide two system
  controls that launch Okou through the shared widget entry links (`New chat`
  with SF Symbol `square.and.pencil` and `Voice` with SF Symbol `mic`). As with
  App Shortcuts, system controls require SF Symbols on this system surface.

## Home screen widgets

- **Android:** Author widgets with native Android widgets and Material 3 color
  tokens (supporting light, dark, and Android 12+ Dynamic Color) with
  `>= 48 × 48dp` touch targets on interactive controls (except the registered
  compact Status and Chats widget overrides in
  [Foundations](../shared/foundations.md#spacing-shape-and-accessibility)).
- **iOS:** Author widgets with WidgetKit using Okou tokens, Geist / Geist Mono
  widget typography, desaturated accented rendering for tinted and clear Home
  Screens, and system privacy redaction on chat titles so Lock Screen text stays
  hidden while locked.

### Quick Capture Bar widget

Currently implemented on Android (iOS does not ship a Quick Capture Bar widget;
fast capture on iOS uses Control Center / Lock Screen / Action Button controls,
Home Screen Quick Actions, App Shortcuts, and the top-right `New chat` button in
medium and large Status widgets).

On Android, Quick Capture Bar is a stateless, resizable launcher bar for fast
capture. Because it shows no account or private conversation data, it is allowed
on both the home screen and lock screen.

The Okou mark is always the brand's amber (`#FFA500`): it does not follow
Dynamic Color. The other glyphs take the widget's color roles.

| Size                      | Layout and controls                                                                       |
| ------------------------- | ----------------------------------------------------------------------------------------- |
| `2×1` (`110 × 40dp`)      | Compact pill: `New chat` primary button + `Voice input`.                                  |
| `4×1` (`250 × 40dp`, def) | Full pill: Okou mark + `What can I help with?` (New chat) + `Voice input` + `Take photo`. |
| `5×1` (`320 × 40dp`)      | Full pill + `Photos` and `Files`.                                                         |
| `2×2` (`110 × 110dp`)     | Card: `New chat` pill over 2 tonal buttons (`Voice`, `Camera`).                           |
| `4×2` (`250 × 110dp`)     | Card: prompt pill (New chat) over 4 tonal tiles (`Voice`, `Camera`, `Photos`, `Search`).  |

### Status and Chats widget

A status and recent-chats widget summarizing active and recent conversations
from the active workspace's confirmed snapshot.

- **Shared snapshot, priority, and privacy rules:**
  - Cap persisted widget snapshots at **12 confirmed non-archived, non-hidden
    chats** from the active workspace, ordered newest first within priority
    tiers: (1) unread (`Finished` on iOS), (2) running (`Working`), (3) pinned,
    (4) recent remaining.
  - Scope snapshots to the active workspace and clear all cached titles
    immediately on sign-out, account change, workspace switch, or access loss.
  - Signed-out state never displays private titles: show `Sign in to Okou` /
    `Your chats will show up here` with non-private placeholder rows and
    `Open Okou` (plus `Open Okou to sign in` on iOS Lock Screen families).
  - Daytime quiet copy is `Nothing running`.

#### Platform differences (Status and Chats widget)

- **Android:**
  - **Placement & filtering:** Restricted to the home screen only (never the
    lock screen) to protect private titles, and excluded from cloud backup.
    Shared with dynamic App Shortcuts (capped at 2 for shortcuts, 12 for the
    widget): flattens active Projects and also excludes muted and
    archived-Project chats.
  - **Responsive layouts:**
    - `2×2`: Highest-priority unread or running chat (Okou avatar, `Unread` or
      `Working` state label, up to 3 title lines, relative time or
      `Updated HH:mm`), or quiet state (`What can I help with?` /
      `Nothing running`).
    - `4×2` / `4×3+` (`>= 220dp` wide, unified scrollable list): Compact
      single-line header (`36dp` minimum height: `22dp` Okou avatar, single-line
      `14sp` bold busy summary `N unread · M working` with inline `12sp` muted
      clock time `HH:mm` per
      [typography exceptions](../shared/foundations.md#registered-typography-exceptions),
      or quiet `What can I help with?` with time hidden, plus a pill-shaped
      `New chat` button — `44 × 30dp` pill inside a `48 × 36dp` frame) over a
      scrollable list with `1dp` `OutlineVariant` inter-item dividers (no outer
      header/footer dividers), `12dp` bottom scroll clearance so the last row
      clears the rounded card outline while scrolling rows extend edge-to-edge,
      and no decorative scroll or item-limit footer copy.
  - **Compact widget touch-target exception:** In the unified `4×2` / `4×3+`
    Status and Chats widget only, full-width scrollable chat rows use a `36dp`
    minimum height (growing with font scale at `200%` without clipping) and the
    compact header `New chat` pill uses a `48 × 36dp` frame so 3–4 rows remain
    immediately scannable in default `4×2`
    ([registered touch-target exceptions](../shared/foundations.md#spacing-shape-and-accessibility)).
    Quick Capture widgets and signed-out CTAs keep `>= 48 × 48dp`.
  - **Row alignment with Inbox:** Omit redundant chat/pin icons; show leading
    `pencil` only for draft rows. Unread rows use SemiBold (`600`) with an
    `8dp` solid `Primary` trailing dot; running rows show a static `8dp` hollow
    `Primary` ring; idle rows show short relative time.
  - **Empty state & refresh:** Empty workspaces keep the header and invite a new
    chat with `Start a chat to see updates here`. Refreshes whenever confirmed
    chat state changes or matching background run-completion/failure pushes
    arrive; tapping a chat verifies identity and switches authorized workspaces
    when needed.
- **iOS:**
  - **Families & lock-screen privacy:** Ships as the Okou status widget across
    **6 WidgetKit families**: Home Screen `systemSmall`, `systemMedium` (2
    rows), and `systemLarge` (6 rows), plus Lock Screen `accessoryRectangular`,
    `accessoryCircular`, and `accessoryInline`. Chat titles use system privacy
    redaction so Lock Screen widgets redact titles while the device is locked;
    when signed out, Lock Screen families show `Open Okou to sign in`.
  - **Time-of-day timeline & moods:** Advances across 4 daily timeline steps
    (`05:00` morning, `11:00` day, `17:00` evening, `22:00` night), pairing
    time-of-day new-chat greetings with 7 Okou moods (`ready`, `evening`,
    `working`, `needs`, `done`, `oops`, `sleep` — textured continuous-corner
    avatar at `30%` corner radius on Home Screen, monochrome bust on Lock
    Screen) and switching quiet copy from `Nothing running` to
    `All quiet tonight` at night.
  - **Layouts & rows:**
    - `systemSmall`: Shows the lead active chat (mascot, `Finished` or `Working`
      label, up to 4 title lines, relative time or live running timer) or quiet
      mascot over the greeting and quiet note.
    - `systemMedium` / `systemLarge`: Unified header with mascot (`44pt` medium,
      `48pt` large), quiet greeting or busy summary (`N unread · M working` over
      `Updated <time>`), and a top-right `36pt` circular `square-pen` `New chat`
      button. Quiet large widgets show a `Pinned`, `Recent`, or
      `Pinned and recent` heading with `Updated <time>` above 6 rows. Rows
      (`36–52pt` high, separated by inset hairlines) show the chat's status
      emoji or quiet `message-circle`, one-line title (SemiBold for unread), and
      trailing state: `9pt` solid `Running` dot for unread (`Finished`), live
      monospaced elapsed timer beside a `9pt` `Running` dot on a `15pt`
      translucent ring for `Working`, `pencil` for drafts, or short relative
      time (`Just now`, `4m`, `2h`, weekday) for idle rows.
    - Lock Screen families: `accessoryRectangular` shows heading
      (`Finished`/`Working`/`Okou`), lead title (privacy-redacted), and count
      summary (or quiet greeting); `accessoryCircular` shows the monochrome
      mascot opening New Chat; `accessoryInline` shows `Okou: N unread`,
      `Okou: N working`, or the greeting.
  - **Reserved approval state:** The widget model and views include a `Needs
    you` / `Review` (`shield-alert`, warning tint) tier ahead of unread/working
    for future approval prompts.
  - **Publishing & routing:** Publishes snapshots only while at least one widget
    instance is installed (clearing on sign-out or workspace switch). Tapping a
    chat opens it only when the active workspace matches the snapshot's
    workspace.

## Verification

- Verify cold and warm launches from static shortcuts / Quick Actions, App
  Shortcuts, Quick Settings tiles / Control Center controls, and widgets
  preserve unsent drafts and do not replay on rotation, app switch, or recents
  return; verify iOS cancels pending voice startup if backgrounded before
  readiness.
- Verify Status and Chats priority ordering, 12-chat snapshot cap, signed-out
  placeholder state (`Sign in to Okou` / `Your chats will show up here`), and
  immediate privacy clearing on sign-out or workspace switch.
- On Android: verify Quick Capture Bar layouts on home and lock screens,
  lock-screen exclusion for Status and Chats, cross-workspace switching and
  wrong-user discard, `>= 48 × 48dp` targets outside the registered compact
  Status and Chats widget overrides (`36dp` minimum row height growing with font
  scale and `48 × 36dp` header pill), and legibility across light, dark, Dynamic
  Color, and `200%` font scale.
- On iOS: verify all 6 WidgetKit families (small/medium/large Home Screen and
  rectangular/circular/inline Lock Screen), privacy redaction on Lock Screen
  titles, `Open Okou to sign in` on signed-out Lock Screen widgets, the 4 daily
  timeline steps (`05:00`/`11:00`/`17:00`/`22:00`) and quiet night copy
  (`All quiet tonight`), live timers on working rows, desaturated accented Home
  Screen rendering, and same-workspace chat link routing.
