# Inbox and Projects

## Home toolbar

The chat list is workspace home: a header at the top, the scrolling list, and a
thumb-reach bottom bar. The header holds one control at each edge, with no
Settings, search, or More control and no divider:

- **Workspace switcher (start):** The
  [workspace logo](workspace.md#workspace-identity-and-switching) at `28`
  units, clipped to a circle inside a floating circular control beside the
  one-line `Headline` workspace name, opening the workspace switcher menu.
  Until workspace metadata arrives, a placeholder holds the name's place and the
  control stays disabled.
- **List menu (end):** A floating capsule holding the `list-filter` glyph. Any
  filter other than `Chats` also names itself in the capsule (`Medium` weight,
  `16` side padding, `6` gap) so a filtered list never reads as missing chats.
  It opens the [list menu](#filters-and-bulk-read).
- Place [For You](for-you.md#inbox-entry) at the top of the scrolling list in
  every filter, loaded or not, above Projects and chats.

### Platform differences (Home toolbar)

- **Android:**
  - The list pane is capped at `720dp` on phones and wide windows (beside an
    open conversation in `>= 840dp` two-pane layouts). The header keeps app-bar
    height (`>= 64dp`, `8dp` vertical padding, shared app-bar side padding).
    Rows run behind it and
    [dissolve there](../shared/layout-and-navigation.md#app-bars) into the
    `sidebar` ground (no blur); they pass plainly behind the bottom bar.
  - **Workspace switcher:** `28dp` circular logo concentric in a `48dp`
    [floating circle](../shared/components.md#floating-controls) (as tall as
    the header's controls at large text) plus the `titleMedium` workspace name
    (`12dp` gap) as one pill control with a full-pill ripple and focus outline
    (accessible name `Switch workspace, <name>`). Until the name is known, a
    `112 × 16dp` skeleton block holds its place.
  - **List menu and way back:** One floating capsule of `48dp` controls. The
    first has `list-filter` (accessible name `Filter`, state the current filter;
    non-`Chats` labels in `16sp` Medium). The second, `arrow-right`
    (`Back to chat`), returns to the conversation opened last, or to New chat
    when there is none or it has left the list. Beside an open conversation in
    two panes the menu stands alone.
  - Do not add separate Home shortcut bars or Settings entries for Workflows,
    Connectors, Computers, or Artifacts—all four live inside the unified
    [Workspace search](workspace-search.md) hub alongside their contextual
    entries.
- **iOS:**
  - Follow the [window and pane rules](../shared/layout-and-navigation.md#window-and-pane-rules).
    In a stack, an edge swipe returns from the chat to the Sidebar and
    VoiceOver escape returns to the chat. In two columns, selecting a row
    updates the conversation in place. When the list slides in or out, the
    transcript and composer move together to the center of the available pane
    in one [transition](../shared/motion.md#timing-curves-and-reduced-motion).
    Preserve the reading position and apply the final layout immediately
    under Reduce Motion.
  - Rows scroll under the header with the native `.soft` top scroll-edge blur
    (bottom scroll edge hidden) and start below the header so selection never
    touches the Liquid Glass controls. As rows scroll under the header, the
    workspace name beside the logo fades out while the Liquid Glass controls
    stay visible.
  - **Workspace switcher:** `28pt` circular logo inside a `44pt` circular
    Liquid Glass control (accessible label `Workspace: <name>`, with the
    adjacent name hidden from VoiceOver and placeholder-redacted until known).
  - **List menu:** The trailing Liquid Glass capsule holds `list-filter`
    (accessible label `Chat list`, value the active filter). In two columns,
    `panel-left-close` (`Hide sidebar`) shares that capsule unless a fold
    separates the panes. Each action has its own minimum `44pt` target.
    A named filter takes precedence over the workspace name when space is tight.
  - Connectors and Computers live inside
    [Settings](settings.md#platform-differences-settings-layout) rather than in
    Search; hardware keyboard shortcuts `⌘1–⌘9` open the first nine chats
    outside Projects whether or not the Sidebar is open.

### Bottom bar

A thumb-reach row of three controls `12` units apart: the account avatar at the
start, a `New Message` prompt capsule filling the middle (`square-pen` glyph and
`New Message` in `Body`, both in `Placeholder`), and a circular `search` button
at the end. The bar has no divider or opaque shelf behind it.

- **Account (start):** The account's picture (uploaded photo, account avatar,
  or initial fallback), opening [Settings](settings.md) (accessible name
  `Settings`).
- **New Message (middle):** Tap opens the workspace's new-chat draft outside
  Projects.
- **Search (end):** Opens [Workspace search](workspace-search.md).

#### Platform differences (Bottom bar)

- **Android:**
  - Inset at least `16dp` from the list column's edges using flat, borderless
    `48dp` [floating controls](../shared/components.md#floating-controls) (the
    account picture fills its own `48dp` target with no floating circle behind
    it; disabled `New Message` draws at `38%`).
  - Show the unread dot and announce `New version` on the account control for a
    known [app update](../platform/android/app-updates.md#entry-and-presentation).
  - Long-pressing `New Message` opens the same `New project` form as the Filter
    menu, with platform long-press haptics; releasing leaves the form open.
    Expose `New project` as the accessible long-click action when available. A
    disabled capsule accepts neither gesture.
  - The `search` circle (accessible name `Search`) opens Workspace search in
    place over the header.
  - **Placement:** At regular height, pin the bar `16dp` above the safe bottom
    (matching the wide composer baseline), adding list bottom scroll padding so
    the last row clears the bar by `8dp`, and place Snackbars `8dp` above the
    bar. At short height (below the larger of `216dp` and `9em` between header
    and safe bottom), place the bar inline at the start of the scrolling list
    (`8dp` vertical padding) and anchor Snackbars `8dp` above the safe bottom.
- **iOS:**
  - Align the `New Message` icon and text to the leading edge with `16pt`
    insets when they fit. In a narrow capsule, center them together with at
    least `8pt` on each side. Keep the gaps between controls unchanged.
  - Uses `44pt` Liquid Glass controls for the `New Message` capsule (tap only;
    no long-press `New project`) and trailing circular `search` button
    (accessible label `Search chats`, opening the Search modal sheet), beside
    the `44pt` account avatar (no app-update dot).
  - Pin the controls to the bottom safe area with floating feedback above them.
    On iPad, keep the bar transparent and anchored to the sidebar's bottom
    edge even when the conversation keyboard covers it.

## Filters and bulk read

| Filter     | Content                                                                                 |
| ---------- | --------------------------------------------------------------------------------------- |
| `Chats`    | Default. Unarchived chats and active Projects.                                          |
| `Unread`   | Unmuted unread chats, including individually archived chats. Running chats are omitted. |
| `Archived` | Archived chats and Projects.                                                            |
| `Muted`    | Muted chats, including individually archived ones.                                      |

Filters affect the list pane only, preserving each filter's scroll position. No
filter draws a heading: the list menu names it. Every filter other than `Chats`
ends its list with `Show all chats`, a quiet muted row on the titles' edge that
returns to `Chats` (restoring scroll position and, for keyboard navigation on
Android, list focus).

Open the list menu from the header filter capsule: the four filters
(`message-circle`, `mail`, `archive`, `bell-off`, with a check on the active
filter) → divider → `Mark all as read` (`check-check`) → divider →
`New project` (`folder-plus`). Enable `Mark all as read` whenever any eligible
unread chat exists (including inside collapsed Projects), disable while
submitting, refresh indicators on completion, and show `No unread chats` if
`Unread` becomes empty. On Android during workspace preparation, allow opening
the menu when `New project` is ready while keeping filter items disabled until
list readiness.

## Chat and Project rows

### Loading and empty states

The inbox is empty only when there are no visible Projects and no visible
chats outside Projects. A Project counts even when collapsed or empty. When
only Projects remain, the list ends there without a divider, empty message
or `Show archived chats` row.

Each state is one quiet line on the titles' edge under For You, with no
illustration:

| State                         | Line                                                                              | Below it                  |
| ----------------------------- | --------------------------------------------------------------------------------- | ------------------------- |
| First read (`250ms` delayed on Android; immediate on iOS) | Shared loading row: a small spinner in the status column and `Loading chats…` | — |
| First read failed             | `Your chats could not be loaded. Try updating again.` (with inline `Retry` on Android) | —                    |
| No chats at all               | `Your chats will appear here.`                                                    | —                         |
| Only archived chats           | `Your inbox is empty`                                                             | `Show archived chats` row |
| Open Project without chats    | None (renders no placeholder rows)                                                | —                         |
| `Unread`, `Archived`, `Muted` | `No unread chats`, `No archived chats`, `No muted chats`                          | `Show all chats` row      |

On iOS, a failed first load displays the quiet footnote line without an inline
`Retry` button; retry is offered from the floating sync-failure feedback bar.

### Rows

Order Projects before chats outside Projects; inside each group place pinned
chats first, then ordinary chats. Unread, running, and draft changes update rows
in place without reordering.

Every row uses the shared inbox row layout: a `22`-unit status column, one
single-line `Body` title (`New chat` when untitled or provisional), and one
trailing mark in a `20`-unit column, `10` units apart. Chat and For You titles
are weight `400`, rising to Medium (`500`) while unread; Project titles stay
regular (`400`).

| Slot or state     | Specification                                                                                                                                                                                                                                                                                                                                         |
| ----------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Status column     | The chat's [status emoji](#chat-status) (split off the title), or a quiet `20`-unit `message-circle` without one, so titles share one edge (collapsed on iOS when a section has no status emojis and no Projects beside it). A Project shows its `20`-unit folder here; For You its `hand-heart`.                                                      |
| Project children  | Indented so their status column starts on the Project title's edge, with no guide line, sharing the same end edge as top-level chats.                                                                                                                                                                                                                 |
| Trailing          | One mark, the first that applies in Web order: **working** (`14`-unit spinner, below), **muted** (`bell-off`), **unread** (`8`-unit solid `Running` dot), **draft** (`pencil`), **pinned** (`pin`). Glyphs are `20` units in `QuietMark` (staying `QuietMark` when selected, dimming only on disabled Android rows). Projects end with a `20`-unit `chevron-down` instead. |
| Muting            | Excludes the chat from `Unread` and bulk read and omits its swipe read toggle. Unmuting acknowledges the latest message at that time.                                                                                                                                                                                                                 |
| Collapsed Project | Badges its folder at the top end in LTR and RTL, with a transparent `2`-unit cutout centered on the badge (leaving the opposite corner intact): the `6`-unit `Running` glyph dot (distinct from a chat row's trailing `8`-unit dot) when a child is unread, else a `10`-unit spinner when one is working (unread wins). The Project title stays regular (`400`), unlike unread chat titles. Archived Projects show a muted `Archived` caption beside the Project name. |
| Expanded Project  | Regular Project title with individual child indicators. An expanded Project without chats renders no placeholder rows; its menu (and right swipe on Android) starts a chat in it.                                                                                                                                                                     |
| Section divider   | Both platforms draw a hairline divider (`8`-unit vertical padding above and below) between the last Project section and chats outside Projects, and draw no separator between pinned chats and ordinary chats (the pin mark identifies pinned rows).                                                                                                   |

#### Platform differences (Rows)

- **Android:**
  - Leaves `0dp` gap between For You and the first Project/chat.
  - Uses Material 3 `ListItem` with a **`14dp` rounded-rectangle shape** for
    resting, selected, pressed, and focused states (`2dp` focus outline inset
    `3dp`; full-pill clip applies only while swiping). Row content starts on the
    header's `24dp` page edge (`12dp` list inset plus `12dp` row horizontal
    padding). The `22dp` status column is always present (`17dp` base emoji
    matching iOS body size or `20dp` `message-circle`, centered and scaling with
    text up to `1.6×`). Current two-pane chats use `state-selected` with
    ordinary foreground colors. Live same-chat title updates use the
    [200ms vertical title crossfade](../shared/motion.md#in-place-transitions).
  - Row state description names status (`Active`, `Unread`, or `Muted`),
    `Has draft`, and `Pinned`, whichever apply, since the marks are decorative;
    collapsed Projects announce nonzero unmuted unread/running child counts
    within the active filter; expanded Projects keep focus on the header as
    children appear or disappear.
  - **Trailing status mark animation:** Live trailing mark changes on mounted
    chat and For You rows animate within `150ms` ease-out (`press`) using
    weight-calibrated scale (`0.4×` for the `8dp` unread dot, `0.65×` for the
    `14dp` working spinner, `0.78×` for `20dp` muted/draft/pinned icons) and
    `0%` ↔ `100%` opacity. Swaps between two visible marks stagger inside the
    same `150ms` window (departing exits over `0–65ms`, entering starts after a
    `35ms` delay over `115ms`), unmounting a departing working spinner as soon
    as its exit completes while preserving the dynamic trailing column (released
    once an exit settles to none). Mid-flight interruptions continue from live
    visible values. Initial load, scroll-in, row-identity switches,
    filter-leaving swipes, and reduced motion settle immediately; unread title
    weight switches directly without per-frame reflow.
  - **Folder cover animation:** Uses the
    [shared Project expansion timing](../shared/motion.md#timing-curves-and-reduced-motion)
    for child list height and both header icons. The Lucide `folder` opens into
    `folder-open` by pivoting the front cover out from the bottom (back tab and
    baseline fixed; top edge levels about `40%` into the fold, lower-left tip
    lifts to reveal the gap; rounded strokes keep constant width). The chevron
    turns from the reading direction to down, retracing on collapse. Folder
    badges and their transparent `2dp` cutout scale and fade together across the
    closed `60%` of the fold (`0%` ↔ `60%` expansion), exiting cleanly as the
    front cover lifts, staying hidden until the cover closes past `40%` on
    collapse, and reversing smoothly on interruption. Collapsed status changes
    between none, working, and unread animate badge scale, opacity, and one
    shared cutout over `150ms` ease-out (`press`). Restored Projects, newly
    created auto-expanded Projects, closing snapshots, and reduced-motion
    changes settle immediately, stopping the working spinner once hidden.
- **iOS:**
  - The status column collapses in a section when no chat in that section has a
    status emoji and no Projects are shown beside it; whenever Projects are
    present in the list, outside chats keep the status column so titles align
    with Project names.
  - Selected rows use a `14pt`-corner translucent `state-selected` rounded
    rectangle on an opaque `sidebar` row background so removal animations never
    bleed through departing titles.
  - Folder disclosure switches between `folder` and `folder-open` and rotates
    `chevron-down` (`-90°` collapsed ↔ `0°` expanded) on the disclosure spring
    (immediate under Reduce Motion).
  - VoiceOver announces `Expanded`/`Collapsed`, `Unread`, `Working`, `Draft`,
    and `Pinned` (compare Android's `Active` and `Has draft`).

### Working spinner

A working chat shows the shared working spinner in its trailing column: a
`14`-unit `Running` arc over `28%` of a circle on a `20%` track of the same
blue, one turn per second, distinct from the solid unread dot. Play only while
visible.

- **Reduced motion:** The arc holds still as a `70%` arc from the top.

### Row gestures and menu

Tap opens a chat or toggles a Project. Horizontal row swipes (mirrored in RTL)
expose icon-only capsules with accessible names:

- **Chat swipe right (leading):** Read/unread toggle (when unmuted) tinted with
  `SwipeReadState` (sky).
- **Chat swipe left (trailing):** Archive / restore (`Unarchive` on iOS) at the
  outer edge tinted with `SwipeNeutral` (brand dark gray), and `Delete chat`
  inward of it tinted with `SwipeDestructive` (system red).

#### Platform differences (Row gestures and menu)

- **Android:**
  - **Context menu:** Long press (native timing/haptics), right-click, or
    keyboard context key opens the anchored menu headed by the row's name,
    directly on the first action, with separators dividing groups:
    - _Chat actions:_ Pin/unpin, pin order, mute/unmute, eligible read/unread,
      [`Manage chat`](#manage-chat) for the other actions | archive/restore. An
      open conversation's `⋮` menu instead groups pin, read/unread, mute, and
      archive inside [`Manage chat`](#manage-chat), showing `Share chat` and
      `Manage chat` above a separator and its own tools (`Find messages`, `Chat
      resources`, `Automations`, `Open browser`).
    - _Project actions:_ `New chat` (active Projects only), move up/down,
      archive/restore, `Rename` | `Delete project`.
  - **Active Project header swipe:** Swipe right for `New chat` (`square-pen` on
    `SwipeNeutral`, translating only the header even when expanded and opening
    the shared workspace draft targeting that Project); left drag stays
    stationary.
  - **Swipe mechanics:** Keep system edge gestures and vertical scrolling
    unobstructed; clip the moving row to its full-pill outline. The row follows
    the finger `1:1`. Each action is an icon-only capsule (`16dp` around the
    `20dp` white glyph, at least the row's height wide, `8dp` apart and `8dp`
    from the row), first action at the outer edge. Short of the open width the
    capsules grow from dots; past it they stretch. On release the row rests open
    past half the open width (or when flung outward), else closes (`250ms`
    `standard` easing). Tapping a capsule performs it (`Delete chat` asks first) and
    closes the row; tapping the open row, scrolling, or swiping another row
    closes it (one row open at a time). Past half the row (`>= 1.5×` vertical
    travel, or one capsule past open capsules up to `80%`), the first action
    arms with threshold haptics while covering the reveal over `150ms`;
    releasing commits it. Committed swipes staying in the filter (including
    Project `New chat`) return over `250ms` (`standard` easing); swipes leaving the
    filter (`Chats` archive, `Archived` restore outside archived Projects,
    `Unread` mark read) slide out while fading and closing their slot on one
    `250ms` (`standard` easing) progress (clearing unread dot and Medium title on
    release for `Unread` mark read, closing empty `Unread`/`Archived` Project
    headers with their last child, reversing if interrupted/undone, and updating
    directly under reduced motion).
  - **List changes:** Later membership or order changes (archive/restore from
    menu, pin, pin order, delete, new chat, sync reorder, filter switch) move
    and fade rows over `250ms` ease-in-out; first list and reduced motion update
    immediately.
- **iOS:**
  - **Chat long-press preview and context menu:** Long-pressing a chat lifts a
    native `320 × 300pt` read-only chat preview (`Loading chat`, recent user and
    Okou turns with timestamps, working indicator, `No messages yet`, or
    `Preview unavailable` / `Open the chat to try again.`) over a flat native
    context menu headed by the chat title in fixed order: `Pin chat`/`Unpin
    chat`, `Share chat` (when this chat is currently open), `Move up`/`Move
    down` (when pinned in the `Chats` filter, disabling unavailable boundary
    directions), `Rename`, `Move to project`,
    inline `Status` submenu, `Mute chat`/`Unmute chat`, `Mark as unread` (when
    unmuted), divider, `Archive chat`/`Unarchive chat`. `Delete chat` lives on
    the trailing swipe action rather than in the context menu, and `Mark as
    read` lives on the leading swipe action.
  - **Project context menu:** Long-pressing a Project opens a native context
    menu with `New chat`, `Archive project`/`Restore project`, `Rename`, and
    destructive `Delete project` (no Project row swipe and no `Move up`/`Move
    down` Project reordering on iOS).
  - **Native row swipes:** Uses native full-swipe leading (`Mark as read`/`Mark
    as unread`, icon-only `SwipeReadState`) and trailing (`Archive`/`Unarchive`
    as outer full-swipe on `SwipeNeutral`, `Delete chat` on `SwipeDestructive`,
    icon-only; archive/unarchive uses the destructive role when removing the row
    from the current filter so the system slides it out cleanly while `Delete
    chat` stays non-destructive until confirmed). Subsequent membership changes
    animate on the shared transition curve (immediate on first load and under
    Reduce Motion).

### Manage chat

Currently implemented on Android (iOS exposes chat management actions directly
in the flat native long-press context menu and open-chat `…` menu without an
intermediate panel, keeping `Delete chat` and `Mark as read` on Inbox row
swipes and `Move up`/`Move down` in the Inbox context menu).

On Android, both the row menu and
[conversation More](conversation.md#transcript-and-app-bar) offer `Manage chat`
(`sliders-horizontal`) after their quick actions when there are actions to
manage. Close the menu and open the shared
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
titled `Manage chat`. Identify the target with its current chat title below the
heading. Start at the top even when the originating menu was scrolled.

- **Conversation only:** Put eligible unpin, read/unread, mute/unmute and
  archive/restore actions first. Pair each icon with its own visible label
  underneath, with one touch and focus target per action. Use equal-width
  columns when all `labelMedium` labels fit on one line, otherwise use regular
  panel rows. Apply the
  [management colors](../shared/foundations.md#color-exceptions). Separate these
  actions from editing with a divider. The list already exposes these commands
  directly, so omit this group there.
- **Both origins:** Show eligible `Rename chat`, [`Status`](#chat-status),
  `Move to project` and `Delete chat` rows in order. Separate delete with a
  divider and require the
  [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).
- When sync adds or removes actions, keep keyboard focus on the same available
  action even if its label changes or the group switches layouts.
- Rename, status and move use
  [nested pages](../shared/motion.md#adaptive-panel-transitions) in this panel.
  Back steps out to management. Back at the root, outside dismissal or a downward
  dismissal gesture closes the panel without reopening the menu. Restore
  keyboard focus to the origin on dismissal. A completed action closes the
  panel. Keep the existing feedback and Undo behavior. Dismiss management if its
  target disappears.

### Chat status

Both platforms share the nine status presets in order—✅ `Done`, 🔥 `Urgent`, ❌
`No`, ⚠️ `Risk`, 💡 `Idea`, ❓ `Question`, ⏳ `Waiting`, 👀 `Watching`, 🚀
`Shipped`—plus `Clear status` (`x`) after a separator when a status emoji is
present; run, mute, and unread indicators remain independent.

- **Android:**
  - Show `Status` (`circle-check`) after `Rename` in
    [`Manage chat`](#manage-chat) when the chat can be renamed and has a
    nonblank title (leaving untitled chats eligible for automatic naming).
  - Opens the
    [adaptive single-choice panel](../shared/components.md#switches-and-single-choices)
    titled `Status`. Show a different existing emoji first as `Current status`.
    Selecting the current status closes without writing.
  - A status is one emoji at the start of the trimmed title, followed by a space
    or the end of the title, using the device's Unicode emoji presentation and
    grapheme rules (recognition of newer emoji can vary by Android version).
    Replace or clear only that first token, keeping the rest of the title
    intact, including embedded emoji and internal spacing (for example, setting
    🔥 on `🚀Launch 🇯🇵` produces `🔥 🚀Launch 🇯🇵`). Treat pasted byte order
    marks (`U+FEFF`) as whitespace at title and separator boundaries.
  - End with `Clear status` (`x`) when removal leaves a nonempty title; if
    another emoji would become the status, label the action
    `Remove first emoji`. A single emoji can be replaced or edited through
    `Rename`.
  - Apply immediately against the latest title. While saving, keep the panel's
    choices and selection in place even if a synced title would remove the
    chosen action, show progress in that row's reserved slot, and prevent
    dismissal and repeat actions; close on confirmation. On failure, keep the
    panel open for retry with `Couldn’t confirm the change to chat status.` once
    in the panel's
    [Snackbar](../shared/state-and-feedback.md#floating-feedback-and-undo), even
    if resizing hides the originating pane (reserving no space when absent and
    clearing on retry or close).
- **iOS:**
  - Opens as an inline native `Status` (`circle-check`) submenu inside the chat
    context menu and open-chat `•••` menu, showing the 9 presets with a check on
    the current preset and `Clear status` (`x`) below a divider whenever the
    trimmed title contains a status emoji (splitting the first emoji anywhere in
    the trimmed title to match Web, and allowing `Clear status` even on an
    emoji-only title).

## Reads and local state

Show scoped cached chats, Projects, and unread snapshots immediately on entry or
resume regardless of age, syncing list and indicators independently under each
platform's [automatic retry policy](../shared/state-and-feedback.md#automatic-retries)
(ongoing backoff on Android; bounded `1s`/`3s` read recovery on iOS) and
[list refresh priority](../shared/state-and-feedback.md#refresh-priority).
Persist Project expansion and scroll positions locally per account and workspace
(defaulting to `Chats` with collapsed Projects); local persistence errors stay
silent while preserving in-memory state.

- **Android:** A refresh shows no progress over the list. On the third
  consecutive recoverable failure, or at once on a terminal one, one pane notice
  says what is stale over the rows it keeps (`Unable to update chats`, or
  `Couldn’t refresh unread status. Showing the last loaded status.` in `Unread`)
  with `Retry` and a close button. It stays until the next success, a filter
  change, or its own dismissal; `Retry` reads again immediately, and a further
  failure brings the notice back.
- **iOS:** Routine refreshes stay silent over the list. Sync failures surface in
  the floating Liquid Glass feedback bar above the bottom bar after a `300ms`
  delay (`Unable to update chats`) with `Retry` and a close button. Project read
  and Project action failures display as inline problem banners directly beneath
  `For you` (`Retry` or dismiss).

## Project management

- **Archive / restore:** Preserves child membership, independent archive/pin
  states, drafts, active runs, order, and expansion. `Chats` and `Unread` hide
  archived Projects; `Archived` shows archived Projects (even empty) with all
  children, and shows only independently archived children under non-archived
  Projects. A new unmuted unread task restores an archived Project on sync.
- **Reorder (Android):** `Move up` / `Move down` moves the whole group beside
  the adjacent visible Project (disabling boundary options, preserving
  hidden-group order and focus). Not yet exposed on iOS.
- **Concurrency:** Pending deletion of one Project blocks only conflicting
  actions on that same Project and hides `Move to project` for its member chats
  until settled, leaving other Projects editable.
- **New project** in Inbox and `Create and move` share a
  [mixed form](../shared/components.md#mixed-form-sheets) with `Project name`
  and an optional `Computer folder` row. Android uses the adaptive panel and iOS
  uses an inset-grouped sheet. Opening the form requires no computer access.
  Trim the name using the API's ECMAScript whitespace rules. Require 1–120
  Unicode code points on Android and 1–120 UTF-16 code units on iOS.
  - Open the folder row to search accessible personal and shared computers.
    Show offline computers disabled. Use the computer's file service without
    enabling Agent access. Start at its home directory (`~`) or reopen the
    selected folder. Make ancestors in the current path tappable and include
    a parent row and subfolders. If the list is truncated, show an incomplete
    list notice even when there are no results. Show the empty state only for
    a complete listing. Keep the previous directory visible but unselectable
    during a read and after a failure. If a child fails to open, bring the
    error and retry action into view even from the end of a long list.
    Allow retrying or opening a different folder. Send a typed path as
    entered, preserving spaces. If the computer returns a different directory,
    treat the read as failed. Allow expansion of `~` and a single trailing
    slash, but keep folder names byte-exact.
    Only a successful read can make the returned path selectable. The absolute
    path must fit the API limit of 1,024 Unicode code points and survive
    trimming unchanged.
  - Show a typed path's read error and retry action only while the input
    still matches that path. Use `~` only for the computer's exact home
    directory and its descendants, comparing paths by UTF-8 bytes.
    Cancelling path entry restores the previous directory, error and retry
    target without another read. Ignore late results from the cancelled entry.
    Losing computer access clears both the listing and the edit.
  - Entering a folder only browses. Select the current folder explicitly to
    return to the form without reopening the keyboard. Back inside the picker
    preserves the previous choice.
    Show the computer and path, a clear action, and a warning that the binding
    cannot change after creation. Suggest a name from the folder only when the
    name is blank. Android uses the first 120 Unicode code points of the
    folder name. Changing or clearing the folder preserves an entered name.
    Ask before discarding unsaved edits.
  - On access loss, hide the path and block creation until the user chooses a
    folder with access or clears it. Submit the computer and absolute path
    together, or omit both. Preserve the draft on failure. Reuse a pending
    creation ID only for the same trimmed name, source chat and binding.
    Compare the submitted name by its UTF-8 bytes without Unicode normalization.
  - Android reserves space above the actions for creation status. Show a
    rejected creation in the error color and an unconfirmed result in muted
    text. Keep the draft editable in both cases.
  - Android shows `Creating…` / `Checking…`. Standalone success switches to
    `Chats`, expands the new Project, scrolls to it and restores keyboard focus
    to its header. On iOS the new Project joins the list expanded.
- **Rename** trims input, requires a nonblank name and applies the same length
  limit to Projects only. On Android, renaming a Project uses the same
  ECMAScript whitespace rules as creation. Android keeps the single-field
  [dialog](../shared/components.md#menus-panels-and-confirmation-dialogs) for
  `Rename project` and the [nested page](#manage-chat) for `Rename chat`. Done
  submits. Show `Saving…` and keep edits on failure. iOS uses a native alert
  for either rename and reopens it with the name and error on failure.
- **Delete Project:** Uses the
  [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
  (`"Delete project?"` / `"Your chats will be kept and moved out of this
  project."`). Optimistically hides the group and moves chats outside Projects
  (preserving messages, drafts, global pin order, active runs, and recovering
  unsent Project new-chat drafts to `Outside projects`); restores the group on
  failure (`Couldn’t delete the project.` on Android).

## List writes and Undo

Apply archive/restore, pin/unpin, pin order, mute/unmute, read/unread, move, and
Project organization/deletion optimistically, coalescing duplicate pending
actions on the same object and rolling back failed unconfirmed projections.

- **Move to project:**
  - **Android:** Opens the shared adaptive panel listing active Projects in
    order on one card with a check on the chat's own, headed by
    `Search projects` above eight Projects, then a card with `New project` and,
    inside a Project, `Remove from project`. `Create and move` creates the
    Project and moves the chat atomically with idempotent retry on uncertain
    outcomes. Moving into a collapsed Project reveals its header and restores
    focus there for keyboard navigation. Global pin order stays intact across
    moves and Project deletions.
  - **iOS:** Opens a modal picker listing workspace Projects with
    `Search projects`, `New project` (`folder-plus`, opening the same creation
    form to create and move atomically), and `Remove from project`
    (`folder-minus`) when the chat belongs to a Project.
- **Delete chat:** Requires destructive confirmation (`"Delete chat?"` /
  destructive `Delete`, explaining that running tasks stop immediately, linked
  automations pause, and the action cannot be undone). Leaves an open deleted
  chat for the list.
- **Floating feedback and Undo:**
  - **Android:** Show pane Snackbars for `Chat archived` / `Chat unarchived`
    with `Undo` after confirmed archive/restore, and `Chat marked as read` with
    `Undo` after manual read inside `Unread`. Disable `Undo` while another action
    on that chat is pending. Keep `Undo` for a read disabled while confirming
    a change back to unread. When the action settles, keep the offer only if
    the original change still applies. Other writes communicate success
    visually. Report `Couldn’t mark chats as read.` and `Couldn’t delete the
    chat.` on failure.
  - **iOS:** Show the floating Liquid Glass feedback bar above the bottom bar
    (`6s` idle auto-dismiss or swipe dismiss) for `Chat archived`,
    `Chat unarchived`, `Chat muted`, and `Chat unmuted` with `Undo`. Undoing
    archive/unarchive replaces the bar briefly with a plain `Undone`
    confirmation; undoing mute/unmute replaces it with the opposite `Chat
    unmuted`/`Chat muted` + `Undo` offer. Archive, delete, mute, and
    move-to-project failures surface in the persistent floating feedback bar with
    `Retry`, while other non-rename chat write failures (pin, reorder, read,
    status) surface in an `"Unable to update chats"` alert.

## Verification

- Verify the header on both platforms: workspace switcher opens the switcher
  menu, filter capsule names `Unread`, `Archived`, or `Muted` when active, menu
  order is `Chats` (`message-circle`), `Unread` (`mail`), `Archived`
  (`archive`), `Muted` (`bell-off`) → divider → `Mark all as read`
  (`check-check`) → divider → `New project` (`folder-plus`), `For you` appears
  first in every filter, and `Show all chats` appears last in non-`Chats`
  filters.
- Verify the loading row, failed first read, each empty state, and `Show
  archived chats`.
- Verify the bottom bar: avatar opens Settings, `New Message` fills the middle
  in `Placeholder` grey, and `search` opens Workspace search.
- On iOS, compare the full-width list with a `320pt` sidebar. Check both gaps
  against the bottom bar spacing and confirm the full English `New Message`
  label fits at the default text size in both layouts.
- Verify Inbox rows: status emoji or quiet `message-circle`, Medium titles only
  while unread, one trailing mark in Web order (working → muted → unread → draft
  → pinned) in `QuietMark`, sky `Running` unread dot, `For you` `hand-heart`,
  Project folder with collapsed top-end unread/working badge (unread wins,
  `2`-unit cutout) and disclosure chevron, and working spinner (`1` turn/s,
  still `70%` arc under reduced motion).
- Verify LTR/RTL chat swipes (sky read/unread, brand dark gray archive/restore,
  system red delete), status presets + `Clear status`, Project create/rename/
  archive/delete, `Move to project`, and Delete chat confirmation.
- On Android, verify a Project name ending in an emoji at the limit survives
  folder selection, creation, rename and reload alongside other Projects.
  Check that creation and rename trim `U+FEFF` and preserve `U+001C`–`U+001F`.
- After a subfolder fails to open, edit the path and cancel. Check that the
  parent stays unselectable and retry opens the failed subfolder.
- On Android, switch between touch and keyboard while a row menu, Manage chat,
  rename, delete confirmation, or New project from Filter is open. Check the
  originating row or Filter on dismissal and the collapsed Project header after
  a move. Apply the [return rule](../shared/components.md) when the target is
  ready. Switching to keyboard after a touch return must leave focus alone.
- On Android: verify `Switch workspace, <name>`, `Filter`, `Back to chat` (and
  its absence beside two-pane chats), rows dissolving behind the header, avatar
  `New version` dot, long-press `New Message` -> `New project`, regular vs.
  short-height bottom bar + Snackbar clearance, TalkBack `Active`/`Has draft`/
  `Pinned`, `14dp` row selection shape and full-pill swipe clip, `250ms`
  swipe/list motion, `150ms` chat/For You trailing mark transitions (including
  `65ms`/`35ms` staggered swaps, dynamic slot release, and immediate settlement
  on filter-leaving swipes and reduced motion), animated folder
  cover fold + `150ms` collapsed badge transition, `Manage chat` from both
  origins + nested Back/focus, leading-token-only status rules (`Current
  status`, `Remove first emoji`, BOM, panel Snackbar retry), `Move up`/`Move
  down` Project reorder, `Create and move`, and `Chat marked as read` Undo at
  `200%` font scale.
- On Android, verify that a failed `Mark as unread` restores the previous
  `Undo` action if the chat is still read and unmuted. A refresh that mutes
  the chat or reverses an archive must retire the corresponding offer. If an
  automatic read fails or a new view no longer covers the latest reply, the
  previous `Mark as read` offer must disappear as soon as the unread dot
  returns. Verify that another chat’s offer still works in the other pane.
- On iPad, rotate and resize with a draft, switch chats, and hide and restore
  the list. Verify the active chat, reading position, draft, and selected filter.
- In tiled and floating iPad windows, verify that the workspace switcher
  stays aligned with the list and opens independently of the window controls.
- On iPad, scroll rows behind the bottom controls and check that they remain
  visible between the buttons. Show and dismiss the chat keyboard. The composer
  follows the keyboard while the sidebar controls stay in place.
- On iOS: verify `.soft` top scroll-edge blur and workspace name fade on scroll,
  `Workspace: <name>` and `Chat list` labels, collapsing status column when a
  section has no emojis/Projects, `14pt` translucent row selection, long-press
  `320 × 300pt` live chat preview + flat context menu + inline `Status` submenu,
  `⌘1–⌘9` hardware shortcuts, floating Liquid Glass feedback bar (`6s` / swipe
  dismiss, `Chat archived`/`unarchived` + `Undo` -> `Undone`, `Chat muted`/
  `unmuted` + `Undo`, persistent `Retry` on archive/delete/mute/move failures,
  `300ms` delayed `Unable to update chats` with `Retry`), and native name
  alerts.
