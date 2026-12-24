# Inbox and Projects

## Home toolbar

The chat list is workspace home on phones and wide windows, capped at `720dp`:
a header at the top, the list, and a thumb-reach
bottom bar. The header row keeps app-bar height (`>= 64dp`, `8dp` vertical
padding, the shared app-bar side padding) and holds one control at each edge.
Rows run on behind it and [dissolve
there](../../../mobile/design/shared/layout-and-navigation.md#app-bars) into the `sidebar` ground;
they pass plainly behind the bottom bar:

- **Workspace switcher (start):** The
  [workspace logo](workspace.md#workspace-identity-and-switching) at `28dp`,
  concentric in a `48dp` [floating circle](../../../mobile/design/shared/components.md#floating-controls)
  (as tall as the header's controls at large text), then the workspace name in
  one-line `titleMedium` `OnSurface` (`12dp` gap),
  as one control: a full-pill ripple and focus outline, accessible name
  `Switch workspace, <name>`, opening the workspace switcher
  menu. Until the name is known, a `112 × 16dp` skeleton block holds its place;
  until there is a workspace to list, the control is disabled.
- **List menu and way back (end):** One floating capsule of `48dp` controls. The
  first has the `list-filter` glyph (accessible name `Filter`, state the current
  filter); any filter other than `Chats` also names itself (`16sp` Medium;
  `16dp` side padding, `6dp` gap), so a filtered list never reads as missing
  chats. It opens the [list menu](#filters-and-bulk-read). The second,
  `arrow-right` (`Back to chat`), returns to the conversation opened last, or to
  New chat when there is none or it has left the list. Beside an open
  conversation in two panes the menu stands alone.
- The header has no Settings, search, or More control, and no divider.
- Place [For You](for-you.md#inbox-entry) at the top of the scrolling list in
  every filter, loaded or not, above Projects and chats. Do not add separate
  Home shortcut bars or Settings entries for Workflows, Connectors, Computers,
  or Artifacts—all four live inside the unified [Workspace
  search](workspace-search.md) hub alongside their contextual entries.

### Bottom bar

A row of three controls `12dp` apart, inset at least `16dp` from the list
column's edges: the account avatar, then two
[floating controls](../../../mobile/design/shared/components.md#floating-controls). The bar is
flat and borderless: no shadow, divider, edge, or background behind it.

- **Account (start):** The account's picture, as Web shows it: the uploaded
  photo, or the coloured one the account came with (or, when neither loads, the
  initial in Medium `BrandText` at `36%` of the circle on `BrandSubtle`),
  filling its own `48dp` target, with no floating circle behind it.
  It opens Settings (accessible name `Settings`). Show the unread dot and
  announce `New version` on this control for a known
  [app update](app-updates.md#entry-and-presentation).
- **New Message (middle):** A prompt capsule filling the remaining width: the
  `square-pen` glyph and `New Message` in `bodyLarge`, both in `Placeholder`. It
  opens the workspace's new-chat draft; disabled it draws at `38%`.
  Tap starts a chat outside Projects. Long press opens the same `New project`
  form as the Filter menu, with platform long-press haptics; releasing leaves
  the form open. Expose `New project` as the accessible long-click action when
  available. A disabled capsule accepts neither gesture.
- **Search (end):** A `48dp` floating circle with the `search` glyph
  (accessible name `Search`), opening
  [Workspace search](workspace-search.md) in place over the header.

Placement:

- **Regular height:** Pin the bar `16dp` above the safe bottom (matching the
  wide composer baseline), adding list bottom scroll padding so the last row
  clears the bar by `8dp`, and place Snackbars `8dp` above the bar.
- **Short height** (below the larger of `216dp` and `9em` between header and
  safe bottom): Place the bar inline at the start of the scrolling list (`8dp`
  vertical padding) and anchor Snackbars `8dp` above the safe bottom.

## Filters and bulk read

| Filter     | Content                                                                                 |
| ---------- | --------------------------------------------------------------------------------------- |
| `Chats`    | Default. Unarchived chats and active Projects.                                          |
| `Unread`   | Unmuted unread chats, including individually archived chats. Running chats are omitted. |
| `Archived` | Archived chats and Projects.                                                            |
| `Muted`    | Muted chats, including individually archived ones.                                      |

Filters affect the list pane only, preserving each filter's scroll position.
No filter draws a heading: the list menu names it. Every filter but `Chats` ends
its list with `Show all chats`, a quiet `bodyMedium` `MutedForeground` row on the
titles' edge that returns to `Chats`. Returning restores
the scroll position and, for keyboard navigation, list focus.

Open the shared anchored menu from the list menu: the four filters (`inbox`,
`mail`, `archive`, `bell-off`, with a trailing check on the active filter) →
divider → `Mark all as read` (`check-check`) → divider → `New project`
(`folder-plus`). During workspace preparation, allow opening the menu when
`New project` is ready while keeping filter items disabled until list readiness.
Enable `Mark all as read` whenever any eligible unread chat exists (including
inside collapsed Projects), disable while submitting, refresh indicators on
completion, and show `No unread chats` if `Unread` becomes empty.

## Chat and Project rows

### Loading and empty states

Each state is one quiet line on the titles' edge under For You, with no
illustration:

| State                         | Line                                                                               | Below it                                     |
| ----------------------------- | ---------------------------------------------------------------------------------- | -------------------------------------------- |
| First read, after the delay   | The shared loading row: a small spinner in the status column and `Loading chats…`  | —                                            |
| First read failed             | `Your chats could not be loaded. Try updating again.` with `Retry` on its baseline | —                                            |
| No chats at all               | `Your chats will appear here.`                                                     | —                                            |
| Only archived chats           | `Your inbox is empty`                                                              | `Show archived chats` row                    |
| Open Project without chats    | None (renders no placeholder rows)                                                 | —                                            |
| `Unread`, `Archived`, `Muted` | `No unread chats`, `No archived chats`, `No muted chats`                           | `Show all chats` row                         |

### Rows

Order Projects before chats outside Projects; inside each group place pinned
chats first, a thin separator, then ordinary chats. Unread, running, and draft
changes update rows in place without reordering. Leave `0dp` gap between For
You and the first Project/chat, and `0dp` between the last Project section and
chats outside Projects.

Use Material 3 `ListItem` with a **full-pill shape** for selected, pressed, and
focused states (`2dp` focus outline inset `3dp`). Row content starts on the
header's edge (`12dp` list inset on large phones, `4dp` otherwise, plus the
row's own padding). Every row uses the shared inbox row layout: a `22dp`
status column, one single-line `bodyLarge` title (`New chat` when untitled or
provisional), and one trailing mark in a `20dp` column, `10dp` apart. Every
leading glyph is centered in its column and grows with the text. Chat and For
You titles are weight `400`, rising to Medium (`500`) while unread; Project
titles stay regular (`400`). Live same-chat title
updates use the [200ms vertical title
crossfade](../../../mobile/design/shared/motion.md#in-place-transitions). Current two-pane chats use
`SecondaryContainer` / `OnSecondaryContainer`.

| Slot or state     | Specification                                                                                                                                                                                                                                                                                                                                        |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Status column     | The chat's [status emoji](#chat-status) (split off the title, `18sp`), or a quiet `20dp` `message-circle` without one, so every title shares one edge. A Project shows its `20dp` folder here; For You its `hand-heart`.                                                                                                                             |
| Project children  | Indented so their status column starts on the Project title’s edge, with no guide line, sharing the same end edge as top-level chats.                                                                                                                                                                                                                |
| Trailing          | One mark, the first that applies in Web order: **working** (`14dp` spinner, below), **muted** (`bell-off`), **unread** (`8dp` solid `Running` dot), **draft** (`pencil`), **pinned** (`pin`). Glyphs are `20dp` in `QuietMark`; selected or disabled rows tint them with the row's content color. Projects end with a `20dp` `chevron-down` instead. |
| Muting            | Excludes the chat from `Unread` and bulk read and omits its swipe read toggle. Unmuting acknowledges the latest message at that time.                                                                                                                                                                                                                |
| Collapsed Project | Badges its folder at the top end in LTR and RTL, with a transparent `2dp` cutout centered on the badge (leaving the opposite corner intact): the `6dp` `Running` glyph dot (distinct from a chat row's trailing `8dp` dot) when a child is unread, else a `10dp` spinner when one is working (unread wins). Announces nonzero unmuted unread/running child counts within the active filter. The Project title stays regular (`400`), unlike unread chat titles. |
| Expanded Project  | Regular Project title with individual child indicators. Keep focus on the header as children appear or disappear.                                                                                                                                                                                                                                    |

The row's state description names its status (`Active`, `Unread`, or
`Muted`), `Has draft`, and `Pinned`, whichever apply, since the marks are
decorative.

Use the [shared Project expansion
timing](../../../mobile/design/shared/motion.md#timing-curves-and-reduced-motion) for the child list
height and both header icons. The Lucide `folder` opens into `folder-open`.
With the back tab and baseline fixed, the front cover pivots out from the
bottom. Its top edge levels about 40% into the fold, then the lower-left tip
lifts to reveal the gap in the open glyph. Keep the rounded strokes the same
width throughout, allowing the edges to overlap. The chevron turns from the
reading direction to down. Both icons retrace their motion on collapse. Folder
badges and their transparent `2dp` cutout scale and fade together from the same
fold progress across the closed `60%` of the fold (`0%` ↔ `60%` expansion):
exiting cleanly as the front cover lifts on expand, staying hidden until the
cover closes past `40%` on collapse, and reversing smoothly in place on
interruption. While a Project stays collapsed, status changes between none,
working, and unread animate badge scale, opacity, and a single shared cutout
over `150ms` ease-out (`press`) without one badge clipping the other. Show
restored Projects, newly created auto-expanded Projects, closing snapshots, and
reduced-motion changes in their final badge and icon state immediately, and
stop the working spinner once hidden.

An expanded Project without chats renders no placeholder rows; its menu and
right swipe start a chat in it.

### Working spinner

A working chat shows the shared working spinner in its trailing column: a
`14dp` `Running` arc over `28%` of a circle on a `20%` track of the same blue,
one turn per second, distinct from the solid unread dot. Play only while
visible.

- **Reduced motion:** The arc holds still as a `70%` arc from the top.

### Row gestures and menu

- **Tap / context menu:** Tap opens a chat or toggles a Project. Long press
  (native timing/haptics), right-click, or keyboard context key opens the
  anchored menu headed by the row's name, directly on the first action.
  Separators divide its groups:
  - _Chat actions:_ Pin/unpin, pin order, mute/unmute, eligible read/unread,
    [`Manage chat`](#manage-chat) for the other actions | archive/restore. An
    open conversation's `⋮` menu keeps this order and adds its own tools
    before archive.
  - _Project actions:_ `New chat` (active Projects only), move up/down,
    archive/restore, `Rename` | `Delete project`.
- **Horizontal row swipes (mirrored in RTL):**
  - _Chat:_ Swipe right for read/unread (when unmuted); swipe left for
    archive/restore, then `Delete chat` inward of it.
  - _Active Project header:_ Swipe right for `New chat` (`square-pen`,
    translating only the header even when expanded and opening the shared
    workspace draft targeting that Project); left drag stays stationary.
  - Keep system edge gestures and vertical scrolling unobstructed; clip the
    moving row to its full-pill outline.
  - The row follows the finger `1:1`. Each action is an icon-only capsule
    (`16dp` around the `20dp` white glyph, at least the row's height wide,
    `8dp` apart and `8dp` from the row), first action at the outer edge:
    read/unread on `SwipeReadState` (sky), archive/restore and the Project
    `New chat` on `SwipeNeutral` (brand dark gray), Delete on
    `SwipeDestructive` (system red). The action keeps its name for
    accessibility. Short of the open width the capsules grow from dots; past
    it they stretch.
  - On release the row rests open with its capsules when it passed half the
    open width (or was flung outward), else closes; both settle over `250ms`,
    decelerating. A tap on a capsule performs it (Delete only asks) and closes
    the row; a tap on the open row, a list scroll or another row's swipe closes
    it. One row is open at a time.
  - A full swipe: past half the row (`>= 1.5×` vertical travel) the first
    action arms, playing threshold haptics while its capsule covers the reveal
    over `150ms`; a release there commits it. Where the open capsules take more
    than half the row, it arms one capsule past them, at most `80%` of the row.
  - Committed swipes that stay in the filter (including Project `New chat`)
    return over `250ms`, decelerating, keeping the committed capsule. Accepted
    swipes leaving the filter (`Inbox` archive, `Archived` restore outside
    archived Projects, and `Unread` mark read) slide out in the swipe direction
    while fading and closing their list slot, all on one decelerating `250ms`
    progress (clearing the row's unread dot and bold title immediately on
    release for `Unread` mark read, closing empty pinned separators and
    `Unread` or `Archived` Project headers cleanly with their last child,
    reversing smoothly if interrupted or undone, and updating directly at
    reduced motion).
- **List changes:** Every later membership or order change
  (archive or restore from the menu, pin, pin order, delete, a new chat, a
  sync reorder, a filter switch) moves rows and fades them in and out over
  `250ms` ease-in-out. The first list shown and reduced motion update at once;
  a Project folds on the `disclosure` spring.

### Manage chat

Both the row menu and [conversation More](conversation.md#transcript-and-app-bar)
offer `Manage chat` (`sliders-horizontal`) after their quick actions when there
are actions to manage. Close the menu and open the shared
[adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
titled `Manage chat`. Identify the target with its current chat title below
the heading. Start at the top even when the originating menu was scrolled.

- **Conversation only:** Put eligible unpin, read/unread, mute/unmute and
  archive/restore actions first. Pair each icon with its own visible label
  underneath, with one touch and focus target per action. Use equal-width
  columns when all `labelMedium` labels fit on one line, otherwise use regular
  panel rows. Apply the [management colors](../../../mobile/design/shared/foundations.md#color-exceptions).
  Separate these actions from editing with a divider. The list already
  exposes these commands directly, so omit this group there.
- **Both origins:** Show eligible `Rename chat`, [`Chat status`](#chat-status),
  `Move chat` and `Delete chat` rows in order. Separate delete with a divider
  and require the [shared confirmation
  dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs).
- When sync adds or removes actions, keep keyboard focus on the same
  available action even if its label changes or the group switches layouts.
- Rename, status and move use [nested
  pages](../../../mobile/design/shared/motion.md#adaptive-panel-transitions) in this panel. Back
  steps out to management. Back at the root, outside dismissal or a downward
  dismissal gesture closes the panel without reopening the menu. Restore
  keyboard focus to the origin on dismissal. A completed action closes the
  panel. Keep the existing feedback and Undo behavior. Dismiss management if its
  target disappears.

### Chat status

- Show `Status` (`circle-check`) after `Rename` in
  [`Manage chat`](#manage-chat) when the chat can be renamed and has a nonblank
  title. Leave untitled chats eligible for automatic naming.
- Open the [adaptive single-choice
  panel](../../../mobile/design/shared/components.md#switches-and-single-choices) titled `Status`.
  Pair each emoji with its label in order — ✅ `Done`, 🔥 `Urgent`, ❌ `No`, ⚠️
  `Risk`, 💡 `Idea`, ❓ `Question`, ⏳ `Waiting`, 👀 `Watching`, 🚀 `Shipped`. Show a
  different existing emoji first as `Current status`. Selecting the current
  status closes without writing.
- A status is one emoji at the start of the trimmed title, followed by a
  space or the end of the title. Use the device's Unicode emoji presentation
  and grapheme rules. Recognition of newer emoji can vary by Android version.
  Replace or clear only that first token. Keep the rest of the title intact,
  including embedded emoji and internal spacing. For example, setting 🔥 on
  `🚀Launch 🇯🇵` produces `🔥 🚀Launch 🇯🇵`. Treat pasted byte order marks
  (`U+FEFF`) as whitespace at title and separator boundaries.
  Run, mute and unread indicators remain independent.
- End with `Clear status` (`x`) when removal leaves a nonempty title.
  If another emoji would become the status, label the action
  `Remove first emoji`. A single emoji can be replaced or edited through
  `Rename`.
- Apply a change immediately using the latest title. While saving, keep the
  panel's choices and selection in place even if a synced title would remove
  the chosen action. Show progress in that row's reserved slot and prevent
  dismissal and repeat actions. Close on confirmation.
- On failure, keep the panel open for retry against the latest title. Show
  `Couldn’t confirm the change to chat status.` once in the panel’s
  [Snackbar](../../../mobile/design/shared/state-and-feedback.md#floating-feedback-and-undo), even if
  resizing hides the originating pane. Reserve no space for an absent
  message. Keep choices reachable at large font sizes and in short windows.
  Retrying or closing the panel clears the notice.

## Reads and local state

Show scoped cached chats, Projects, and unread snapshots immediately on entry
or resume regardless of age, syncing list and indicators independently with
[ongoing backoff](../../../mobile/design/shared/state-and-feedback.md#automatic-retries) and
[list refresh priority](../../../mobile/design/shared/state-and-feedback.md#refresh-priority).
Persist Project expansion and scroll positions locally per account and
workspace (defaulting to `Inbox` with collapsed Projects); local persistence
errors stay silent while preserving in-memory state.

A refresh shows no progress over the list. On the third consecutive recoverable
failure, or at once on a terminal one, one pane notice says what is stale over
the rows it keeps (`Unable to update chats`, or
`Couldn’t refresh unread status. Showing the last loaded status.` in `Unread`)
with `Retry` and a close button. It stays until the next success, a filter
change, or its own dismissal; `Retry` reads again immediately, and a further
failure brings the notice back.

## Project management

- **Archive / restore:** Preserves child membership, independent archive/pin
  states, drafts, active runs, order, and expansion. `Inbox` and `Unread` hide
  archived Projects; `Archived` shows archived Projects (even empty) with all
  children, and shows only independently archived children under non-archived
  Projects. A new unmuted unread task restores an archived Project on sync.
- **Reorder:** `Move up` / `Move down` moves the whole group
  beside the adjacent visible Project (disabling boundary options, preserving
  hidden-group order and focus).
- **Concurrency:** Pending deletion of one Project blocks only conflicting
  actions on that same Project and hides `Move to project` for its member chats until
  settled, leaving other Projects editable.
- **Create & rename:** `New project`, `Rename project`, and `Rename chat` are the
  [shared dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
  over one outlined field, focused on open, prompting `Project name` or
  `Chat title`. The keyboard's Done submits. Trim
  ends, require nonblank input, and enforce `<= 120` characters
  (`Project name must be 120 characters or fewer.`). Standalone creation shows
  `Creating…` / `Checking…`, keeps the name on failure
  (`Couldn’t create the project. Your name is kept.`), replays with the same
  Project identity if the same trimmed name is resubmitted after an uncertain
  result, and on confirmation switches to `Inbox`, expands the new Project,
  scrolls to it, and restores keyboard focus to its header. Rename shows `Saving…` and
  `Couldn’t save. Your changes are kept.` on failure.
- **Delete Project:** Uses the [shared confirmation
  dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
  (`Your chats will be kept and moved out of this project.`). Optimistically
  hides the group and moves chats outside Projects (preserving messages, drafts,
  global pin order, active runs, and recovering unsent Project new-chat drafts
  to `Outside projects`); restores the group with `Couldn’t delete the project.`
  on failure.

## List writes and Undo

Project archive/restore, pin/unpin, pin order, mute/unmute, read/unread, move,
and Project organization/deletion optimistically, coalescing duplicate pending
actions on the same object and rolling back only failed unconfirmed projections
with one pane Snackbar.

- **Eligible Undo Snackbars:** Show `Chat archived` / `Chat unarchived` with
  `Undo` after confirmed archive/restore, and `Chat marked as read` with `Undo`
  after manual read inside `Unread`. Other writes communicate success visually.
  Failed bulk read reports `Couldn’t mark chats as read.`.
- **Move to project:** Opens the shared adaptive panel listing the active
  Projects in order on one card with a check on the chat's own, headed by
  `Search projects` above eight Projects, then a card with `New project` and,
  inside a Project, `Remove from project`. `Create and move` creates the Project
  and moves the chat atomically with idempotent retry on uncertain outcomes.
  Moving into a collapsed Project focuses its header; global pin order stays
  intact across moves and Project deletions.
- **Delete chat:** Ends menus with destructive confirmation (`Delete`) saying that
  running tasks stop, linked automations pause, and it cannot be undone. Leaves an
  open deleted chat for the list; reports `Couldn’t delete the chat.` on
  failure.

## Verification

- Verify the header: the workspace switcher (logo in a `48dp` floating circle
  and the name) opens the switcher and reads `Switch workspace, <name>`; the
  list menu names `Unread`, `Archived`, or `Muted`, and `Back to chat` returns
  to the last conversation, or to New chat before any was opened. Check that rows
  pass behind the header's controls and are gone where its name ends, and that
  update availability leaves the menu in place and the avatar announces the new version.
- Verify menu order (four filters with a check on the active one, divider, `Mark
all as read`, divider, `New project`), For You first and `Show all chats` last
  in each filter, and bulk read.
- Verify the loading row, the failed first read and its `Retry`, each empty
  state, and the refresh notice after three failures with its `Retry` and close.
- Verify the bottom bar: the avatar opens Settings, the `New Message` capsule
  fills the middle in `Placeholder` grey, the search circle opens Workspace
  search in place and gets focus back on return; regular vs. short-height
  placement, Snackbars `8dp` above the bar, and the last row clearing the bar.
- Verify Inbox rows: status emoji or quiet `message-circle` in the `22dp` column
  with titles on one edge; Medium titles only while unread; one trailing mark in
  Web order (working → muted → unread → draft → pinned) in `QuietMark`; the sky
  unread dot; TalkBack reading status, `Has draft`, and `Pinned`.
- Verify that a tap on `New Message` opens a chat and a long press opens only
  `New project`. Cancel and check that the list stays in place. Check the
  accessible action label and disabled behavior.
- Check menu and panel eligibility for pinned, muted and untitled chats. Verify
  the target, order and absence of duplicate actions from both origins. Check
  keyboard focus, nested Back, outside dismissal and access to the last action
  in short windows with large text.
- Verify For You's `hand-heart`, Medium title, and sky dot while unread, and
  that row content starts on the header's edge in LTR and RTL.
- Verify Project rows: the folder in the status column with a regular title and
  the top-end unread dot or working badge while folded (unread wins, with its
  transparent cutout centered on the badge and the opposite corner intact in
  LTR and RTL), and the chevron pointing toward the reading direction while
  folded and down while open.
- Verify the working spinner turns once per second and holds a still `70%` arc
  with reduced motion.
- Verify LTR/RTL swipes: sky fill for read/unread, brand dark gray for archive,
  restore, and Project `New chat`, a white glyph with no label growing to `112%`
  at the threshold, haptics, and Undo rollback.
- Check that the folder, chevron, folder badge, and child list move together in
  LTR and RTL, reverse smoothly on a second tap, and settle immediately with
  reduced motion. The folder tab and baseline must stay in place as the cover
  flips, including the first and last frames; the badge and cutout must exit
  early as the cover lifts, stay hidden early during collapse before scaling in
  as the cover closes, animate collapsed `working` ↔ `unread` ↔ none changes
  over `150ms` (including at `200%` font scale) without flashing a cleared
  badge on collapse, and stop the working spinner once hidden.
- Verify Project create/rename/reorder/archive/delete and `Create and move`
  failure recovery, focus restoration, and narrow/`200%` font wrapping.
- Verify status selection, replacement and removal from both menus, including
  combined emoji, custom and emoji-only titles, retry, and keyboard access to
  the last choice in a short window at `200%` font scale. Check notice timeout
  and retry when resizing hides the originating pane.
