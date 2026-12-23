# Inbox and Projects

## Home toolbar

The chat list is workspace home on phones and wide windows, capped at `720dp`.
Place the [workspace avatar](workspace.md#workspace-identity-and-switching) at
the start, the [shared search bar](../shared/components.md#search-bars-and-filters)
filling remaining width (`8dp` gap on each side), and two fixed `48dp` action
slots (`4dp` apart):

- Without a known update: **Filter** (`filter_list`) and **Settings**
  (`settings`).
- With a known update: [Update](app-updates.md#entry-and-presentation) in slot
  one and **More** (`more_horiz`) in slot two (listing Filter and Settings).
  Search pill width stays fixed across both states.
- The search pill opens [Workspace search](workspace-search.md) with accessible
  name `Search workspace`. Below `5em` of available text space, shorten the
  visible prompt to `Search`; below `2em`, center the search icon only.
- Place [For You](for-you.md#inbox-entry) at the top of the scrolling Inbox
  list above Projects and chats. Do not add separate Home shortcut bars or
  Settings entries for Workflows, Connectors, Computers, or Artifacts—all four live inside
  the unified [Workspace search](workspace-search.md) hub alongside their
  contextual entries.

## Filters and bulk read

| Filter     | Icon                | Content                                                                                 |
| ---------- | ------------------- | --------------------------------------------------------------------------------------- |
| `Inbox`    | `inbox`             | Default. Unarchived chats and active Projects.                                          |
| `Unread`   | `mail`              | Unmuted unread chats, including individually archived chats. Running chats are omitted. |
| `Archived` | `archive`           | Archived chats and Projects.                                                            |
| `Muted`    | `notifications_off` | Muted chats, including individually archived ones.                                      |

Filters affect the list pane only, preserving each filter's scroll position.
`Inbox` omits a filter header; other filters display a list header matching
one-line `ListItem` height (`>= 56dp` beneath a `4dp` top gap, applying
`ListItem` vertical content padding to the filter label so switching between
`Inbox` and filtered views preserves header height at standard and single-line
scaled text sizes—`18dp` matching icon sharing the chat/Project leading icon
size, `8dp` gap, `bodyLarge` `OnSurfaceVariant`, and a trailing `Back to Inbox`
`TextButton` with `bodyLarge` label text (registered in
[Foundations](../shared/foundations.md#registered-typography-exceptions) so the
filter header matches adjacent chat and Project rows, wrapping on narrow/large
text). Returning to `Inbox` restores
its scroll position and, for keyboard navigation, list focus.

Open the shared anchored `DropdownMenu` from Filter (or Filter submenu under
More): `Mark all as read` (`done_all`) → divider → the four filters (with `24dp`
icons and trailing check on active filter) → divider → `New Project`
(`create_new_folder`). During workspace
preparation, allow opening the menu when `New Project` is ready while keeping
filter items disabled until list readiness. Enable `Mark all as read` whenever
any eligible unread chat exists (including inside collapsed Projects), disable
while submitting, refresh indicators on completion, and show `No unread chats`
if `Unread` becomes empty.

## Chat and Project rows

Order Projects before chats outside Projects; inside each group place pinned
chats first, a thin separator, then ordinary chats. Unread, running, and draft
changes update rows in place without reordering. Leave `0dp` gap between For
You and the first Project/chat, and `0dp` between the last Project section and
chats outside Projects.

Use Material 3 `ListItem` with a **full-pill shape** for selected, pressed, and
focused states (`2dp` focus outline inset `3dp`). Titles are single-line
`bodyLarge` (`New chat` when untitled or provisional), weight `400` rising to
`600` only when an unread dot is shown. Live same-chat title updates use the
[200ms vertical title crossfade](../shared/motion.md#in-place-transitions).
Current two-pane chats use `SecondaryContainer` / `OnSecondaryContainer`.

| Slot or state     | Specification                                                                                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Leading           | Project folder and draft `edit_note` are `18dp` `OnSurfaceVariant` (`8dp` gap); Project collapse chevron is `16dp` (`6dp` gap). Keep row height identical with or without draft icon.    |
| Project children  | Indented `24dp` with a `1dp` decorative `OutlineVariant` guide line, sharing the same end edge as top-level chats.                                                                       |
| Trailing          | Reserved centered `16 × 16dp` slot (`8dp` after title): priority order **muted** (`16dp` `notifications_off`), **running** (breathing pulse below), **unread** (`8dp` solid `Primary` dot). Running hides unread until the next eligible result; draft icon may coexist with any state. |
| Muting            | Excludes the chat from `Unread` and bulk read and omits its swipe read toggle. Unmuting acknowledges the latest message at that time.                                                    |
| Collapsed Project | Announces nonzero unmuted unread/running child counts within the active filter; displays unread first, else running, else empty slot.                                                    |
| Expanded Project  | Regular Project title with individual child indicators. Keep focus on the header as children appear or disappear.                                                                        |

Use the [shared Project expansion timing](../shared/motion.md#timing-curves-and-reduced-motion)
for the child list height and both header icons. As the list opens, the folder's
front cover folds out from the stationary tab and the chevron turns from end to
down. Both return with the list on collapse. Keep the folder strokes the same
width throughout, allowing the edges to overlap. Show restored Projects in
their saved state immediately.

In an expanded empty active Inbox Project (after list confirmation, counting
provisional children as content), show one child `ListItem` labeled
`New chat in this Project` (`18dp` `edit_square`, `Primary` icon/label/state
layers per [color exceptions](../shared/foundations.md#color-exceptions),
aligned with draft rows).

### Running pulse

Inside the `16 × 16dp` trailing slot, render a calm breathing hollow `Primary`
ring with a soft exhale-only outer ripple (`>= 3:1` contrast against the row on
every frame, no center dot, distinct from the solid `8dp` unread dot):

- `2.4s` breathing cycle (shorter inhale, slower exhale) with the inner hollow
  ring gently expanding and pulsing high opacity, emitting one soft fading
  outer hollow ripple during exhale and leaving inhale/rest quiet.
- Synchronize rows to a shared `2.4s` clock staggered by `200ms` per adjacent
  row (repeating every 12 rows, counting empty-Project new-chat rows so phases
  stay aligned). Play only while foregrounded and visible.
- **Reduced motion:** Two static concentric hollow `Primary` rings (`100%`
  inner, `50%` outer) with no center dot.

### Row gestures and menu

- **Tap / context menu:** Tap opens a chat or toggles a Project. Long press
  (native timing/haptics), right-click, or keyboard context key opens the
  anchored `DropdownMenu` directly on the first action.
  - *Chat actions:* Keep pin/unpin (`keep` / `keep_off`), pin order,
    read/unread (`mark_chat_read` / `mark_chat_unread`), mute/unmute
    (`notifications_off` / `notifications`), and archive/restore
    (`archive` / `unarchive`) directly available when eligible. End with
    [`Manage chat`](#manage-chat) for the other actions.
  - *Project actions:* New chat inside (active Projects only), rename,
    archive/restore (`archive` / `unarchive`), move up/down, delete.
- **Horizontal row swipes (mirrored in RTL):**
  - *Chat:* Swipe right for read/unread (when unmuted); swipe left for
    archive/restore.
  - *Active Project header:* Swipe right for `New chat` (`edit_square`,
    translating only the header even when expanded and opening the shared
    workspace draft targeting that Project); left drag stays stationary.
  - Keep system edge gestures and vertical scrolling unobstructed; clip moving
    rows and revealed action backgrounds to the row's full-pill outline.
  - Follow finger travel `1:1` initially, then apply progressive resistance up
    to `112dp`. Anchor the `18dp` icon + concise single-line `bodyLarge` label
    to the outer edge (clipping at the moving row edge rather than hiding/swapping
    labels by width).
  - Trigger readiness at `>= 72dp` horizontal travel (`>= 1.5×` vertical),
    transitioning from `SecondaryContainer` to `Primary` accent, scaling the
    icon to `112%` over `150ms`, and playing threshold haptics. Commit only on
    release while ready.
  - Cancelled or in-filter swipes (including active Project `New chat` swipes)
    spring back over `200ms` standard easing, keeping the committed action's
    armed accent and label while returning. Accepted swipes leaving the filter
    (`Inbox` archive, `Archived` restore outside archived Projects, and
    `Unread` mark read) exit in the swipe direction over `150ms` accelerating
    and close their list slot over `200ms` standard easing (clearing the row's
    unread dot and bold title immediately on release for `Unread` mark read,
    revealing the empty-Project new-chat row in place when the last Inbox child
    leaves, closing empty pinned separators and `Unread` or `Archived` Project
    headers cleanly with their last child, reversing smoothly if interrupted or
    undone, and updating directly at reduced motion). Menu actions and
    background sync never trigger swipe exit motion.

### Manage chat

Both the row menu and [conversation More](conversation.md#transcript-and-app-bar)
end with `Manage chat` (`tune`) when there are actions to manage. Separate it
from preceding items with a divider. Close the menu and open the shared
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
titled `Manage chat`. Identify the target with its current chat title below
the heading. Start at the top even when the originating menu was scrolled.

- **Conversation only:** Put eligible unpin, read/unread, mute/unmute and
  archive/restore actions first. Pair each icon with its own visible label
  underneath, with one touch and focus target per action. Use equal-width
  columns when all `labelMedium` labels fit on one line, otherwise use regular
  panel rows. Apply the [management colors](../shared/foundations.md#color-exceptions).
  Separate these actions from editing with a divider. The list already
  exposes these commands directly, so omit this group there.
- **Both origins:** Show eligible `Rename chat`, [`Chat status`](#chat-status),
  `Move chat` and `Delete chat` rows in order. Separate delete with a divider
  and require the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).
- When sync adds or removes actions, keep keyboard focus on the same
  available action even if its label changes or the group switches layouts.
- Rename, status and move use [nested pages](../shared/motion.md#adaptive-panel-transitions)
  in this panel. Back steps out to management. Back at the root, outside
  dismissal or a downward dismissal gesture closes the panel without
  reopening the menu. Restore keyboard focus to the origin on dismissal.
  A completed action closes the panel. Keep the existing feedback and Undo
  behavior. Dismiss management if its target disappears.

### Chat status

- Show `Chat status` (`check_circle`) after `Rename chat` in
  [`Manage chat`](#manage-chat) when the chat can be renamed and has a nonblank
  title. Leave untitled chats eligible for automatic naming.
- Open the [adaptive single-choice panel](../shared/components.md#switches-and-single-choices)
  titled `Chat status`. Pair each emoji with its label in order — ✅ `Done`,
  🔥 `Urgent`, ❌ `No`, ⚠️ `Risk`, 💡 `Idea`, ❓ `Question`, ⏳ `Waiting`,
  👀 `Watching`, 🚀 `Shipped`. Show a different existing emoji first as
  `Current status`. Selecting the current status closes without writing.
- A status is one emoji at the start of the trimmed title, followed by a
  space or the end of the title. Use the device's Unicode emoji presentation
  and grapheme rules. Recognition of newer emoji can vary by Android version.
  Replace or clear only that first token. Keep the rest of the title intact,
  including embedded emoji and internal spacing. For example, setting 🔥 on
  `🚀Launch 🇯🇵` produces `🔥 🚀Launch 🇯🇵`. Treat pasted byte order marks
  (`U+FEFF`) as whitespace at title and separator boundaries.
  Run, mute and unread indicators remain independent.
- End with `Clear status` (`close`) when removal leaves a nonempty title.
  If another emoji would become the status, label the action
  `Remove first emoji`. A single emoji can be replaced or edited through
  `Rename chat`.
- Apply a change immediately using the latest title. While saving, keep the
  panel's choices and selection in place even if a synced title would remove
  the chosen action. Show progress in that row's reserved slot and prevent
  dismissal and repeat actions. Close on confirmation.
- On failure, keep the panel open for retry against the latest title. Show
  `Couldn’t confirm the change to chat status.` once in the panel’s
  [Snackbar](../shared/state-and-feedback.md#snackbar-and-undo), even if
  resizing hides the originating pane. Reserve no space for an absent
  message. Keep choices reachable at large font sizes and in short windows.
  Retrying or closing the panel clears the notice.

## New chat action and list bottom

Tap `New chat` to start a chat outside Projects. Long press to open the same
`New Project` form as the Filter menu, with platform long-press haptics.
Releasing after a long press leaves the form open. Expose `New Project` as
the accessible long-click action when available. A disabled button accepts
neither gesture.

Match the Material 3 extended FAB (`edit_square` + `New chat`) with a single
target for both gestures. The disabled state uses a `12%` `OnSurface` container,
`38%` `OnSurface` content and `0dp` shadow. Align to the logical end of the
`720dp`-capped list column (`16dp` inset `< 600dp`, `24dp` wider single pane,
`12dp` two-pane):

- **Regular height:** Pin `16dp` above the safe bottom (matching the wide
  composer baseline), adding list bottom scroll padding so the last row clears
  the FAB by `8dp` and placing Snackbars `8dp` above the FAB.
- **Short height** (below the larger of `216dp` and `9em` between toolbar and
  safe bottom): Place the FAB inline at the start of the scrolling list
  (end-aligned, `8dp` vertical padding) and anchor Snackbars to the safe bottom.

## Reads and local state

Show scoped cached chats, Projects, and unread snapshots immediately on entry
or resume regardless of age, syncing list and indicators independently with
[ongoing backoff](../shared/state-and-feedback.md#automatic-retries) and
[list refresh priority](../shared/state-and-feedback.md#refresh-priority).
Persist Project expansion and scroll positions locally per account and
workspace (defaulting to `Inbox` with collapsed Projects); local persistence
errors stay silent while preserving in-memory state.

## Project management

- **Archive / restore:** Preserves child membership, independent archive/pin
  states, drafts, active runs, order, and expansion. `Inbox` and `Unread` hide
  archived Projects; `Archived` shows archived Projects (even empty) with all
  children, and shows only independently archived children under non-archived
  Projects. A new unmuted unread task restores an archived Project on sync.
- **Reorder:** `Move Project up` / `Move Project down` moves the whole group
  beside the adjacent visible Project (disabling boundary options, preserving
  hidden-group order and focus).
- **Concurrency:** Pending deletion of one Project blocks only conflicting
  actions on that same Project and hides `Move chat` for its member chats until
  settled, leaving other Projects editable.
- **Create & rename:** `New Project` and `Rename Project` / `Rename chat` open
  the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with an outlined `Project name` (or `New name`) field focused on open. Trim
  ends, require nonblank input, and enforce `<= 120` characters
  (`Project name must be 120 characters or fewer.`). Standalone creation shows
  `Creating…` / `Checking…`, keeps the name on failure
  (`Couldn’t create the Project. Your name is kept.`), replays with the same
  Project identity if the same trimmed name is resubmitted after an uncertain
  result, and on confirmation switches to `Inbox`, expands the new Project,
  scrolls to it, and restores keyboard focus to its header. Rename shows `Saving…` and
  `Couldn’t save. Your changes are kept.` on failure.
- **Delete Project:** Uses the
  [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
  explaining that chats move outside Projects and active runs continue.
  Optimistically hides the group and moves chats outside Projects (preserving
  messages, drafts, global pin order, active runs, and recovering unsent
  Project new-chat drafts to `Outside Projects`); restores the group with
  `Couldn’t delete the Project.` on failure.

## List writes and Undo

Project archive/restore, pin/unpin, pin order, mute/unmute, read/unread, move,
and Project organization/deletion optimistically, coalescing duplicate pending
actions on the same object and rolling back only failed unconfirmed projections
with one pane Snackbar.

- **Eligible Undo Snackbars:** Show `Chat archived` / `Chat unarchived` with
  `Undo` after confirmed archive/restore, and `Chat marked as read` with `Undo`
  after manual read inside `Unread`. Other writes communicate success visually.
  Failed bulk read reports `Couldn’t mark chats as read.`.
- **Move chat:** Opens the shared adaptive panel listing `Outside Projects`
  (when currently in a Project), `New Project`, and other active Projects in
  order. `Create and move` creates the Project and moves the chat atomically
  with idempotent retry on uncertain outcomes. Moving into a collapsed Project
  focuses its header; global pin order stays intact across moves and Project
  deletions.
- **Delete chat:** Ends menus with destructive confirmation explaining loss of
  messages/drafts, stopping active runs, and pausing automations. Leaves an
  open deleted chat for the list; reports `Couldn’t delete the chat.` on
  failure.

## Verification

- Verify Home toolbar slot stability with and without an available update,
  filter headers, bulk read, and FAB regular vs. short-height placement.
- In both placements, verify that a tap opens a chat and a long press opens
  only `New Project`. Cancel and check that the list stays in place. Check
  the accessible action label and disabled behavior.
- Check menu and panel eligibility for pinned, muted and untitled chats.
  Verify the target, order and absence of duplicate actions from both origins.
  Check keyboard focus, nested Back, outside dismissal and access to the last
  action in short windows with large text.
- Verify chat/Project row priority indicators (muted > running > unread),
  running pulse contrast and reduced-motion static rings, and LTR/RTL swipe
  thresholds, haptics, and Undo rollback.
- Check that the folder, chevron and child list move together in LTR and RTL,
  reverse smoothly on a second tap, and settle immediately with reduced motion.
- Verify Project create/rename/reorder/archive/delete and `Create and move`
  failure recovery, focus restoration, and narrow/`200%` font wrapping.
- Verify status selection, replacement and removal from both menus, including
  combined emoji, custom and emoji-only titles, retry, and keyboard access to
  the last choice in a short window at `200%` font scale. Check notice timeout
  and retry when resizing hides the originating pane.
