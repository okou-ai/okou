# Home screen and system quick entries

Android provides native entry surfaces outside the app so people can start a
task or review active conversations with one tap: launcher App Shortcuts,
Quick Settings Tiles, and resizable home-screen App Widgets. Every surface
follows Material 3 defaults, honors system light/dark appearance and Android
12+ Dynamic Color (falling back to the Okou Default Tonal Spot palette),
protects private conversation data on the lock screen, and reuses existing
app capabilities without adding server endpoints.

## Shared entry routing

All external entry points launch `MainActivity` with explicit internal actions
(`ai.okou.android.action.ENTRY_*`) and deliver validated requests into a
process-scoped handoff inbox (`AppEntryInbox`), outside Activity saved state.

- Strip entry extras and action immediately on ingestion in `MainActivity`
  (`onCreate` when `savedInstanceState == null`, and `onNewIntent`). Ignore
  `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` so task switching or configuration
  recreation never replays an entry action.
- Preserve existing unsent new-chat drafts when opening a new chat, voice
  input, camera capture, photo picker, or file picker. Never send a message
  automatically on launch.
- Gate delivery on workspace readiness and access rules from
  [Workspace](workspace.md):
  - While signed out, restoring, choosing a workspace, signing out, or
    blocked by a required update, hold non-account-specific quick-entry
    requests until an active workspace becomes ready, or discard them when
    the session ends or access is removed.
  - For `OpenChat(userId, workspaceId, threadId)`, validate identifier format
    at the boundary, discard on user mismatch or access removal, and switch
    to an authorized target workspace using the same verification and failure
    feedback rules as push notification taps.
  - Dismiss transient overlays and secondary sheets before navigating to the
    target destination.
  - Execute one-shot composer actions (`NewChat` focus/IME, `VoiceInput`,
    `TakePhoto`, `PickPhotos`, `PickFiles`) once when the composer is
    interactive, resumed, and ready. If camera hardware or camera app launch
    is unavailable, stay on the new-chat composer and surface the existing
    camera-unavailable Snackbar.

| Entry action | Destination and immediate behavior |
| --- | --- |
| `NewChat` | Open new chat, focus the composer editor, and show the keyboard. |
| `VoiceInput` | Open new chat and start tap-to-record voice capture through the existing voice and microphone-permission flow. |
| `TakePhoto` | Open new chat and launch system camera capture (`TakePicture`) attached to the new-chat draft. |
| `PickPhotos` | Open new chat and launch the system photo picker (`PickMultipleVisualMedia`). |
| `PickFiles` | Open new chat and launch the system document picker (`OpenMultipleDocuments`). |
| `Search` | Open the unified [workspace search](inbox.md#workspace-search) omnibox with the search input focused. |
| `OpenChat` | Verify workspace membership, resolve the chat thread, and open the conversation (or show the shared missing/failed list error if unavailable). |

## App Shortcuts

Long-pressing the Okou launcher icon exposes static quick actions plus
dynamic shortcuts for the highest-priority confirmed chats in the active
workspace. Do not add in-app "Pin to Home screen" (1×1 pinned shortcut) UI.

- **Static shortcuts (`shortcuts.xml`)**: Publish three static entries so
  dynamic chat shortcuts remain visible inside launchers capped at four total
  slots:
  1. `New chat` (`ic_shortcut_new_chat`, `NewChat`)
  2. `Voice input` (`ic_shortcut_voice`, `VoiceInput`)
  3. `Take photo` (`ic_shortcut_camera`, `TakePhoto`)
- **Dynamic shortcuts (`ShortcutManagerCompat`)**: Publish up to two
  confirmed chats from the active workspace using the shared priority list
  below. Each shortcut displays the chat title (falling back to `New chat`
  when untitled) with `ic_shortcut_chat` and routes via `OpenChat(userId,
  workspaceId, threadId)`.
- **Privacy and clearing**: Remove all dynamic shortcuts immediately on sign
  out, user change, workspace switch, or access removal.
- **Icons**: Use Material 3 adaptive shortcut drawables (`minSdk 28`) with a
  tinted container background and Material Symbols Outlined foreground glyphs
  so shortcuts remain legible on light and dark launchers.

## Quick Settings Tiles

Provide two stateless `TileService` tiles guarded by
`android.permission.BIND_QUICK_SETTINGS_TILE`:

| Tile | Label | Subtitle (API 29+) | Monochrome icon | Action |
| --- | --- | --- | --- | --- |
| `OkouNewChatTileService` | `Okou Chat` | `New chat` | `ic_qs_okou_chat` (`okou_logomark` path) | `NewChat` |
| `OkouVoiceTileService` | `Okou Voice` | `Voice input` | `ic_mic` | `VoiceInput` |

- Report `Tile.STATE_INACTIVE` because both tiles perform one-shot launches
  rather than persistent toggles.
- Use `unlockAndRun` when the device is locked, and collapse the shade with
  `startActivityAndCollapse(PendingIntent)` on API 34+ (falling back to
  `startActivityAndCollapse(Intent)` on API 28–33).

## Home screen widgets

Home-screen widgets are authored with native Android `AppWidgetProvider` and
`RemoteViews` (zero third-party widget runtime dependencies), using Material 3
surface/container tokens (`values` / `values-night` Okou Default palette and
`values-v31` Dynamic Color) and at least 48 × 48dp touch targets for every
interactive control.

### Quick Capture Bar widget

A stateless, resizable launcher bar for fast capture. Because it displays no
account or conversation data, it opts into both the home screen and lock
screen (`widgetCategory="home_screen|keyguard"`).

| Responsive size | Layout and controls |
| --- | --- |
| `2×1` (`110×40dp`) | Compact pill: `New chat` primary button + `Voice input` button. |
| `4×1` (`250×40dp`, default) | Full pill: Okou mark + `What can I help with?` (`NewChat`) + `Voice input` + `Take photo`. |
| `5×1` (`320×40dp`) | Full pill + progressive `Photos` and `Files` buttons. |
| `2×2` (`110×110dp`) | Card: `New chat` pill over 3 tonal buttons (`Voice`, `Camera`, `Search`). |
| `4×2` (`250×110dp`) | Card: prompt pill (`NewChat`) over 4 tonal tiles (`Voice`, `Camera`, `Photos`, `Search`). |

### Status and Chats widget

A resizable home-screen widget summarizing active and recent conversations
from the confirmed workspace snapshot. To prevent private titles from leaking
on the lock screen, it is restricted to the home screen
(`widgetCategory="home_screen"`, excluding `keyguard`).

- **Shared chat list filtering and ordering** (shared by dynamic App
  Shortcuts and the Status and Chats widget):
  - Source: confirmed chats from the active workspace, flattened across
    non-archived Projects.
  - Exclude `archived`, `hidden`, `muted`, and chats belonging to an archived
    Project.
  - Order groups by priority, newest `sortAt` first within each group (cap at
    12 chats for the widget, 2 for dynamic shortcuts):
    1. Unread results (non-muted, non-active)
    2. Running chats (`ACTIVE` indicator)
    3. Pinned chats (`pinnedAt != null`)
    4. Recent remaining chats
- **Presentation and sizes**:
  - `2×2`: Shows the highest-priority unread or running chat (Okou avatar,
    state label, up to 3 lines of title, relative time or `Updated HH:mm`);
    when quiet, shows the Okou avatar with `What can I help with?` and
    `Nothing running`.
  - `4×2`: Unified header (Okou avatar, busy count summary `N unread · M
    working` with `Updated HH:mm` or quiet `What can I help with?` with
    `Nothing running`, and one circular `New chat` button) plus up to 2 chat
    rows.
  - `4×3` / `4×4+`: Same unified header plus a scrollable list filling to the
    bottom edge (API 31+ `RemoteViews.RemoteCollectionItems` with a private
    `BIND_REMOTEVIEWS` `RemoteViewsService` fallback on API 28–30). Do not
    display decorative scroll or item-limit footer copy inside the widget.
  - **Row alignment with [Inbox](inbox.md#chat-and-project-rows)**: Omit
    redundant chat-bubble and pin leading icons; show leading `edit_note`
    only on draft rows. Unread titles use SemiBold (`600`) with an 8dp solid
    `Primary` trailing dot; running rows show a static 8dp hollow `Primary`
    ring centered identically to the unread dot without a remote chronometer;
    idle rows show a short relative time.
  - **Empty and signed-out states**: Empty workspaces keep the header and
    invite starting a new chat. Signed-out state clears all persisted titles
    and displays `Sign in to Okou` / `Your chats will show up here` with
    non-private placeholder rows and `Open Okou`.
- **Snapshot persistence and refresh**:
  - Store the compact confirmed snapshot under `noBackupFilesDir` (excluded
    from cloud backup), keyed by active `userId` and `workspaceId`, and clear
    it immediately on sign out, user change, workspace switch, or access
    removal.
  - Republish whenever the confirmed chat list or indicators change in the
    app, and on background FCM `completed` / `failed` push receipts matching
    the active user and workspace without introducing new backend endpoints.

## Acceptance scenarios

1. **Static shortcut launch (cold and warm)**: Tapping `New chat`, `Voice
   input`, or `Take photo` from the launcher icon opens `MainActivity`,
   clears transient overlays, preserves any existing new-chat draft, and
   focuses the composer, starts voice capture, or launches `TakePicture`
   once. Rotating the device afterward does not replay the action.
2. **Dynamic shortcut lifecycle**: When signed in to a workspace with
   confirmed chats, up to two shortcuts appear ordered unread → working →
   pinned → recent while excluding archived, hidden, muted, and
   archived-Project chats. Signing out or switching workspaces immediately
   clears the previous workspace's dynamic shortcuts.
3. **Quick Settings tile launch**: Tapping `Okou Chat` or `Okou Voice` from
   Quick Settings collapses the shade (prompting unlock first when locked)
   and routes into `MainActivity` with the matching `NewChat` or `VoiceInput`
   action.
4. **Cross-workspace or wrong-user `OpenChat`**: Tapping a dynamic shortcut
   or widget chat row for another authorized workspace switches to that
   workspace before opening the thread; tapping a stale entry for a different
   signed-in user discards the request without exposing data.
5. **Security and privacy**: Only reviewed manifest entries (`MainActivity`
   with `android.app.shortcuts` metadata, `ShareEntryActivity`,
   `BIND_QUICK_SETTINGS_TILE` services, and audited widget providers) are
   public; Status and Chats widgets never appear on the lock screen and
   retain no titles after sign out.
6. **Accessibility and scaling**: All widget controls keep ≥ 48 × 48dp touch
   targets, localized TalkBack descriptions, and remain legible in light,
   dark, Dynamic Color, and 200% font scale without clipping primary actions.
