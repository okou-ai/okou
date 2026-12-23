# Components

Use official Material 3 components and their library defaults for colors,
dimensions, shapes, state layers, and feedback unless an explicit Okou value
or override is recorded here or in
[Foundations](foundations.md#color-exceptions).

## Press, hover, focus, and selection

- Use native Material 3 ripples and state layers clipped to the visible shape
  (touch targets may extend beyond the visible shape). Use one ripple for a
  row-owned control. Inline text links use native text-link interaction without
  a ripple.
- **Input mode:** Follow [Android touch mode](https://developer.android.com/develop/ui/views/touch-and-input/input-events#TouchMode).
  Tapping an action gives press feedback without giving it navigation focus.
  Keyboard and D-pad navigation show a visible focus indicator. Switching to
  touch removes navigation outlines and transient keyboard candidate highlights.
  Preserve selection, search matches, pointer hover, editor focus and independent
  accessibility focus.
- **Returning to a control:** Restore the reading position in either mode.
  References to restoring button or row focus throughout this specification
  apply to keyboard and D-pad navigation. Use the input mode when the control
  is ready to receive focus, even if it changed while a panel was open or a
  request was pending. In touch mode leave the original and fallback actions
  unfocused, including after refresh or window recreation. Switching back to
  the keyboard later must not replay a completed return.
  If the user drags the list while results load or refresh, keep their new
  reading position when the data arrives.
  An overlay still handles Back and an editor can still receive input focus.
- **Disabled row content:** In shared settings rows, switch rows, and adaptive
  single-choice rows, disabled titles, supporting text, values, icons, and
  selection marks use `38%` `OnSurface` while preserving the row surface and
  decorative placeholders. Switches themselves use Material 3 disabled defaults.
  Read-only metadata retains normal content colors.
- **Pending confirmations:** Keep the activating control in place with disabled
  styling and semantics, announce the pending label, and suppress duplicate
  activation until settled. Keep keyboard focus distinct from selection and
  hover.

## List rows and segmented lists

- **Standard rows:** Use Material 3 `ListItem` (default `16dp` horizontal and
  `10dp` vertical touch padding, `56` / `72` / `88dp` baseline heights growing
  with font scale, `bodyLarge` title, `bodyMedium` supporting text) for chat,
  Project, queue, settings, and modal-sheet rows.
  - *Chat row shape override:* Chat rows replace Material 3's `28dp`
    selected/pressed/focused corner shape with a full-pill shape
    ([Inbox](../features/inbox.md#chat-and-project-rows)).
- **Segmented list groups:** Full-page search, tool directories, resource
  lists, Find messages, and Open source licenses use Material 3
  `SegmentedListItem` grouped by semantic section:
  - Inset outer card edges `16dp` horizontally from the content column (aligning
    with the search bar, leading filter chip, and section headings; inner text
    starts at `32dp`).
  - Separate consecutive rows in a group by Material 3's segmented gap (`2dp`)
    with outer `16dp` corners and inner `4dp` corners, and use
    `SurfaceContainerLow` resting/disabled containers on `Background`
    ([color exceptions](foundations.md#color-exceptions)).
  - **Group heading rhythm:** `titleSmall` headings aligned at `16dp`, with
    `8dp` top padding on the first heading, `12dp` top padding on subsequent
    headings, and `8dp` bottom padding above cards (`0dp` bottom padding when a
    trailing `48dp` `View all` or `New` `TextButton` supplies clearance).
    Unheaded segmented lists and skeletons start `8dp` below the filter strip.
  - Rows hosted inside a `SurfaceContainerLow` modal sheet stay flat
    transparent `ListItem` rows.

## Search bars and filters

- **Search bar:** Use Material 3 `SearchBar` styling (`SurfaceContainerHigh`,
  `OnSurface`, `OnSurfaceVariant`, `Primary` cursor, `40%` `Primary` selection,
  full-pill radius) with a stable start edge and height across focus changes:
  - *Home, Workspace Search, and reference panels:* minimum height is the larger
    of `48dp` and scaled `24sp` line height + `16dp`, `12dp` inner horizontal
    padding, `20dp` leading search icon (`8dp` gap to `bodyLarge` text).
  - *Find messages integrated pill:* minimum height is the larger of `56dp` and
    scaled `24sp` line height + `16dp`, `16dp` outer horizontal margin, `4dp`
    leading padding around the `48 × 48dp` Back `IconButton` (`4dp` gap to
    text), and `4dp` trailing padding with Clear visible (`16dp` without).
  - Show a `20dp` Clear `IconButton` (`48 × 48dp` target) when non-empty;
    clearing keeps scope, restores default results, and retains input focus.
    Update results once IME composition commits.
- **Filter chips and strips:** Use Material 3 `FilterChip` (`32dp` visual
  height, `48 × 48dp` target, `8dp` corners, `labelLarge`, `OutlineVariant`
  unselected border, `SecondaryContainer` / `OnSecondaryContainer` selected):
  - *Single-select chips* (omnibox categories, maintainer/range filters) omit
    the leading check icon so chip widths stay stable.
  - *Multi-select chips* (such as workflow `Run days`) reserve the `18dp`
    leading icon slot and show `check` when selected.
  - Separate chips by `8dp`. Edge-to-edge scrolling strips use `16dp` internal
    start/end padding and a `16dp` edge fade when more options extend offscreen;
    scroll focused or chosen chips clear of the fade.
- **Trailing secondary-filter button:** When a category strip pairs with a
  secondary filter menu (`Artifacts`, `Workflows`, `Connectors`, `Computers`), place a
  `48 × 48dp` `filter_list` `IconButton` (`24dp` glyph, `8dp` gap from the
  strip, `12dp` end inset so its `40dp` state layer aligns with the `16dp`
  outer column edge). Tint with `SecondaryContainer` / `OnSecondaryContainer`
  whenever a non-default filter is active.

## Tool directories and actions

- **Content width caps:** `720dp` for Inbox, Workspace Search, tool catalogs
  and details, Settings, and Find messages; `768dp` for conversations,
  composer, conversation resources, and reading artifact previews. Detail
  bodies use `20dp` horizontal insets in one pane and `32dp` in two panes.
- **Directory rows:** Use segmented list rows above with a `40 × 40dp` leading
  icon or thumbnail tile (`12dp` corners, `20dp` symbol, `12dp` gap to title).
  Center empty-detail guidance in `bodyMedium` `OnSurfaceVariant` with `16dp`
  padding.
- **Buttons and chips:** Use Material 3 filled `Button` (primary),
  `OutlinedButton` (secondary with boundary), and `TextButton` (tertiary) with
  library defaults (except registered overrides in
  [Foundations](foundations.md#registered-typography-exceptions)).
  Trailing `View all` and `New` header `TextButton` controls align their label
  with the `16dp` outer edge. Conversation follow-up chips use outlined
  `SuggestionChip` with `4dp` vertical inner padding to fit one- and two-line
  labels.
- **Detail layout and tabs:** Detail titles use `headlineSmall`; section
  headings and prose use `bodyLarge`. Anchor bottom action bars to the page
  surface with a `1dp` `OutlineVariant` divider (full content width in one
  pane, end-aligned in two panes). Status badges use `bodySmall` with a `7dp`
  dot (`5dp` gap): `Primary` for enabled/running/connected, `OnSurfaceVariant`
  for paused/completed, `Error` for actionable account errors. Use Material 3
  primary tabs with equal widths and a `Primary` indicator. If the widest
  label needs more than its share, let the row scroll horizontally. Cap each
  tab at the viewport width and let longer labels wrap. Keep the selected tab
  visible when the window or text size changes. Left and Right move focus
  and selection in visual order, wrapping at either end. Home and End select
  and focus the first and last tabs in reading order.

### Inline text actions

Shared compact text-action style for secondary inline navigation and expansion
triggers (such as turn-summary expansion, navigable trigger sources, and
artifact source-conversation links): transparent at rest with `OnSurfaceVariant`
text and `16dp` icon (`8dp` gap), `12dp` ripple/hover clip, `2dp` focus outline
inset `3dp`, `>= 48 × 48dp` target, extending its visual bounds `8dp` toward
the aligned edge so resting text stays flush with surrounding prose or bubbles.

## Switches and single choices

- **Switches:** Use Material 3 `Switch` with library defaults and one row-owned
  toggle target.
- **Adaptive single-choice panels:** Use the shared adaptive panel below with
  a fixed `titleLarge` header (`8dp` below header) and scrolling choice rows
  (`>= 56dp` one-line / `>= 72dp` two-line, `12dp` corners, `ListItem` padding,
  `12dp` element gap, wrapping `bodyLarge` title and `bodyMedium` supporting
  text, and a `24dp` trailing selection mark slot—or centered `20dp` `Primary`
  progress indicator while switching). Selected rows use full-row
  `SecondaryContainer` / `OnSecondaryContainer` (except
  [Model account headers](foundations.md#color-exceptions)). Open scrolled to
  the current choice (or first eligible option), keep arrow-key focus movement
  separate from commit on confirm/tap, and restore origin focus on close.

## Menus, panels, and confirmation dialogs

- **Anchored action menu:** Material 3 `DropdownMenu` (`SurfaceContainer`,
  `4dp` corners, `3dp` elevation, `8dp` vertical padding) with a `244dp` Okou
  width cap (shrinking on narrow windows while keeping `>= 12dp` screen margin
  and `4dp` from anchor). Menu items use `>= 48dp` height, `labelLarge`, `12dp`
  horizontal padding, `24dp` leading icon (`12dp` gap), and internal scroll
  when constrained. Arrow keys skip disabled entries. Back or Escape returns
  from a submenu to its parent and dismisses the menu at the first level.
  Tab dismisses the entire menu. Restore origin focus on dismissal.
- **Shared adaptive panel:** Adapts automatically by window size before IME:
  - *Regular-height phones (`>= 480dp`):* Material 3 `ModalBottomSheet`
    (`SurfaceContainerLow`, `28dp` top corners, visible drag handle when drag
    dismissal is allowed, `16dp` side and `22dp` bottom padding + system
    insets, handoff from scrolled body to sheet drag).
  - *Wide regular-height windows:* Centered dialog (`28dp` corners, `460dp` max
    width, no drag handle, `16dp` side and `22dp` bottom padding).
  - *Compact height (`< 480dp` pre-IME, any width):* Full-window square-corner
    panel with a small `TopAppBar` (Back + `1dp` `OutlineVariant` divider),
    `16dp` side and `12dp` bottom padding + insets.
  - *Content rules:* `titleLarge` title; action/option rows match single-choice
    row geometry (`56` / `72dp`, `12dp` corners, `24dp` icons); explanations
    use `bodyMedium`. Keep reading footers pinned whenever at least one body
    line fits above them (tightening vertical gaps first); otherwise scroll
    body and footer together, keeping the app bar fixed while at least one
    `48dp` target fits below it. Reply fork composers supply their own outer
    side insets across all three panel layouts.
- **Shared confirmation dialog:** Centered Material 3 dialog used whenever an
  action is destructive, irreversible, credit-consuming, discards unsaved work,
  or hands off an unverified package or permission prompt: `SurfaceContainerHigh`,
  `28dp` corners, `360dp` max width, `>= 24dp` outer margin, `24dp` padding,
  `headlineSmall` title (`16dp` to scrollable `bodyMedium` `OnSurfaceVariant`
  body stating object and impact, `24dp` to `TextButton` actions with `8dp`
  gap; destructive confirm uses `Error`). When usable dialog height drops below
  `12em`, tighten to `12dp` outer margin, `16dp` padding, `titleLarge` title,
  `8dp` / `12dp` gaps, and `8dp` button side padding, allowing full-dialog
  scroll if needed.

## Outlined fields, forms, and mixed form sheets

- **Outlined text and selection fields:** Use Material 3 `OutlinedTextField`
  with an above-field `bodySmall` label (`4dp` horizontal inset, `4dp` above
  outline; a sole-field dialog title may substitute visually while retaining
  accessibility name). Minimum height is `56dp` single-line and `112dp`
  multiline (`4dp` corners, `16dp` between field groups). Use the field's error
  state for field errors (keeping input text readable in `OnSurface`). Reserve
  one `bodySmall` supporting-text line (`4dp` below frame, `16dp` inset;
  invisible and skipped by TalkBack when blank) so inline validation does not
  jump nearby controls. Outlined selectors share the same frame with a trailing
  `expand_more` (or clock icon for the native time picker).
- **Form actions:** Leave `16dp` before the form action group and `8dp` between
  actions. Measure the primary action slot from the longest localized label
  across resting, pending, and verification states so buttons stay fixed in
  place. In single-field rename panels, keyboard `Done` submits the same
  change as `Save` and is subject to the same validation and pending state.

### Mixed form sheets

Host mixed forms (choices + text/selectors) in the shared adaptive panel with
`16dp` between field groups. Inline checkboxes and radios use transparent
`ListItem` rows (`12dp` corners) with a `24dp` **leading** selection control
(distinguishing them from trailing-mark single-choice panels). Place a polite
`bodyMedium` form status row `8dp` above the actions (reserving up to two
measured lines in a pinned footer and scrolling longer messages; scroll footer
with fields when height is tight). Validate on submit or on blur after an edit;
keep entered input on failure.

## Read-only detail cards

Key-value detail cards (used for read-only technical diagnostics, quotas,
balances, usage summaries, image details, and recovery facts) use `16dp` inner
padding, `8dp` row gaps, and `bodyMedium` labels and values in `OnSurface` with
end-aligned tabular digits. Whenever the card is narrower than `312dp` or font
scale exceeds `1.3×`, stack each value start-aligned directly beneath its
label. In a panel, use the available width inside the panel's side insets.
Do not repeat decorative icons on individual technical rows.
