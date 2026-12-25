# Home screen and system quick entries

Android provides native entry surfaces outside the app so users can capture a
task or review active conversations with one tap: launcher App Shortcuts,
Quick Settings Tiles, and resizable home-screen widgets. All surfaces follow
Material 3 defaults, honor system light/dark appearance and Android 12+ Dynamic
Color (falling back to Okou's default palette), protect private conversation
titles on the lock screen, and reuse existing app capabilities.

For manifest-export and entry-point security boundaries, see [Public Android
Entry
Points](../../../docs/android/android-development.md#public-android-entry-points).

## Shared entry routing

- **One-shot delivery:** Consume external launch actions once on arrival so
  task switching, recents relaunch, or configuration recreation never replays
  an action. Dismiss transient overlays and sheets before navigating.
- **Draft safety:** Never overwrite an existing unsent new-chat draft and never
  auto-send a message on launch.
- **Workspace gating:** While signed out, restoring, picking a workspace,
  signing out, or blocked by a required update, hold non-account-specific
  actions until an active workspace becomes ready (discarding on session end or
  access loss). For chat-specific launches, verify user identity and workspace
  access—discarding silently on user mismatch and switching authorized
  workspaces using the same verification and error feedback as
  [notification taps](../../../mobile/design/features/notifications.md#tap-routing-and-tray-sync).
- **Composer handoff:** Run one-shot composer actions once the composer is
  resumed and ready. If camera hardware or a camera app is unavailable, stay on
  New Chat and show the standard `Couldn’t open a camera app.` Snackbar.

| Quick entry | Destination and immediate behavior                                                                  |
| ----------- | --------------------------------------------------------------------------------------------------- |
| New chat    | Open New Chat, focus the composer, and show the keyboard.                                           |
| Voice input | Open New Chat and start tap-to-record voice capture through the standard permission flow.           |
| Take photo  | Open New Chat and launch system camera capture attached to the new-chat draft.                      |
| Photos      | Open New Chat and launch the system photo/video picker.                                             |
| Files       | Open New Chat and launch the system document picker.                                                |
| Search      | Open [Workspace search](workspace-search.md) with the search field focused.                         |
| Open chat   | Verify workspace access, resolve the thread, and open the conversation (or show shared list error). |

## App Shortcuts

Long-pressing the launcher icon exposes three static actions plus up to two
dynamic chat shortcuts (staying within launchers capped at four visible slots).
Do not add in-app "Pin to Home screen" shortcut UI.

- **Static shortcuts:** `New chat`, `Voice input`, and `Take photo`, using
  adaptive Material 3 shortcut icons (tinted container with Lucide `square-pen`,
  `mic`, and `camera` glyphs legible on light and dark launchers).
- **Dynamic shortcuts:** Up to two highest-priority confirmed chats from the
  active workspace using the shared priority list below (adaptive
  `message-square` shortcut icon; untitled chats fall back to `New chat`).
  Clear all dynamic shortcuts immediately on sign-out, account change,
  workspace switch, or access loss.

## Quick Settings Tiles

Provide two stateless one-shot Quick Settings tiles (always reported inactive):

| Label        | Subtitle (API 29+) | Monochrome icon | Action      |
| ------------ | ------------------ | --------------- | ----------- |
| `Okou Chat`  | `New chat`         | Okou mark       | New chat    |
| `Okou Voice` | `Voice input`      | `mic`           | Voice input |

Prompt device unlock when triggered from a locked screen and collapse the
notification shade when opening Okou.

## Home screen widgets

Author widgets with native Android widgets and Material 3 color tokens
(supporting light, dark, and Android 12+ Dynamic Color) with `>= 48 × 48dp`
touch targets on interactive controls (except the registered compact Status and
Chats widget overrides in
[Foundations](../../../mobile/design/shared/foundations.md#spacing-shape-and-accessibility)).

### Quick Capture Bar widget

A stateless, resizable launcher bar for fast capture. Because it shows no
account or private conversation data, it is allowed on both the home screen and
lock screen.

The Okou mark is always the brand's amber (`#FFA500`): it does not
follow Dynamic Color. The other glyphs take the widget's color roles.

| Size                      | Layout and controls                                                                       |
| ------------------------- | ----------------------------------------------------------------------------------------- |
| `2×1` (`110 × 40dp`)      | Compact pill: `New chat` primary button + `Voice input`.                                  |
| `4×1` (`250 × 40dp`, def) | Full pill: Okou mark + `What can I help with?` (New chat) + `Voice input` + `Take photo`. |
| `5×1` (`320 × 40dp`)      | Full pill + `Photos` and `Files`.                                                         |
| `2×2` (`110 × 110dp`)     | Card: `New chat` pill over 2 tonal buttons (`Voice`, `Camera`).                           |
| `4×2` (`250 × 110dp`)     | Card: prompt pill (New chat) over 4 tonal tiles (`Voice`, `Camera`, `Photos`, `Search`).  |

### Status and Chats widget

A resizable home-screen widget summarizing active and recent chats from the
active workspace's confirmed snapshot. Restrict it to the home screen only
(never the lock screen) to protect private titles.

- **Shared filtering & priority** (shared with dynamic App Shortcuts): Take
  confirmed chats from the active workspace flattened across active Projects;
  exclude archived, hidden, muted, and archived-Project chats; order newest
  first within priority tiers (capped at 12 rows for the widget, 2 for dynamic
  shortcuts): (1) unread, (2) running, (3) pinned, (4) recent remaining.
- **Responsive layouts:**
  - `2×2`: Highest-priority unread or running chat (Okou avatar, state label,
    up to 3 title lines, relative time or `Updated HH:mm`), or quiet state
    (`What can I help with?` / `Nothing running`).
  - `4×2` / `4×3+` (`>= 220dp` wide, unified scrollable list): Compact
    single-line header (`36dp` minimum height: `22dp` Okou avatar, single-line
    `14sp` bold busy summary `N unread · M working` with inline `12sp` muted
    clock time `HH:mm` per
    [typography exceptions](../../../mobile/design/shared/foundations.md#registered-typography-exceptions),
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
  immediately scannable in default `4×2` ([registered touch-target
  exceptions](../../../mobile/design/shared/foundations.md#spacing-shape-and-accessibility)). Quick
  Capture widgets and signed-out CTAs keep `>= 48 × 48dp`.
- **Row alignment with Inbox:** Omit redundant chat/pin icons; show leading
  `pencil` only for draft rows. Unread rows use SemiBold (`600`) with an
  `8dp` solid `Primary` trailing dot; running rows show a static `8dp` hollow
  `Primary` ring; idle rows show short relative time.
- **Empty & signed-out states:** Empty workspaces keep the header and invite a
  new chat. Signed-out state clears all cached titles immediately and shows
  `Sign in to Okou` / `Your chats will show up here` with non-private
  placeholders and `Open Okou`.
- **Privacy & refresh:** Scope persisted widget snapshots to active account and
  workspace (excluded from cloud backup), clear immediately on sign-out,
  account/workspace switch, or access loss, and refresh whenever confirmed chat
  state changes or matching background run-completion/failure pushes arrive.

## Verification

- Verify cold and warm launches from static shortcuts, Quick Settings tiles
  (locked and unlocked), and Quick Capture Bar preserve unsent drafts and do
  not replay on rotation or recents return.
- Verify dynamic shortcut and Status and Chats priority ordering, cross-workspace
  switching, wrong-user discard, and immediate privacy clearing on sign-out or
  workspace switch.
- Verify lock-screen exclusion for Status and Chats, `>= 48 × 48dp` targets
  outside the registered compact Status and Chats widget overrides (`36dp`
  minimum row height growing with font scale and `48 × 36dp` header pill), and
  legibility across light, dark, Dynamic Color, and `200%` font scale.
