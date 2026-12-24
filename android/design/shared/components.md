# Components

Pages copy the iOS layout and hierarchy. System chrome and behavior use the
official Material 3 component, themed with Okou colors, Geist type, shapes, and
spacing, with its library defaults for geometry, state layers, and feedback
unless an explicit Okou value or override is recorded here or in
[Foundations](foundations.md#color-exceptions): `Switch`, `Checkbox`,
`RadioButton`, `Slider`, `ModalBottomSheet` with its drag handle,
`AlertDialog`, `Snackbar`, `DropdownMenu`, pickers, tabs, and `TopAppBar`, with
`arrow-left` Back and predictive Back, the `⋮` overflow (`ellipsis-vertical`)
wherever iOS shows `•••`, and a `DropdownMenu` wherever iOS shows a `⌃⌄`
pop-up button. Okou's signature surfaces keep the branded iOS look even where
Material has an equivalent: the composer, bubbles and Markdown, model and mode
chips, floating top buttons, inset grouped rows, chat rows, empty states,
banners, cards, avatars, and logo tiles. iOS glass becomes an opaque surface
with no blur. Buttons, chips, fields, the composer, and floating controls draw
no shadow, even over scrolling content; only floating layers (menus, sheets,
dialogs) take elevation. The component map, with each component's source, is
in the
[Android Design System](../../../docs/android/android-design-system.md#component-index).

## Press, hover, focus, and selection

- Use native Material 3 ripples and state layers clipped to the visible shape
  (touch targets may extend beyond the visible shape). Use one ripple for a
  row-owned control. Inline text links use native text-link interaction without
  a ripple.
- **Input mode:** Follow [Android touch
  mode](https://developer.android.com/develop/ui/views/touch-and-input/input-events#TouchMode).
  Tapping an action gives press feedback without giving it navigation focus.
  Keyboard and D-pad navigation show a visible focus indicator. Switching to
  touch removes navigation outlines and transient keyboard candidate highlights.
  Preserve selection, search matches, pointer hover, editor focus and
  independent accessibility focus.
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
  - _Inbox row override:_ Chat, Project, and For You rows replace Material 3's
    `28dp` selected/pressed/focused corner shape with a full-pill shape and lay
    out as the iOS sidebar does: a `22dp` status column, one `bodyLarge` title
    line, and one trailing mark in a `20dp` column, `10dp` apart
    ([Inbox](../features/inbox.md#chat-and-project-rows)).
- **Inset grouped rows:** Settings and every sheet use the iOS inset grouped
  list, a signature surface built from Material parts: flat `GroupedRow` cards
  (`26dp` corners, no border or shadow) `16dp` from the screen edge on
  `GroupedBackground`; `ListItem` rows with content `16dp` inside the card, a
  `28dp` leading slot, the title `12dp` after it, and `15dp` above and below;
  inset dividers from the title edge to `16dp` short of the card's edge. Section
  headers (Subheadline medium, `15sp`, `OnSurface`) and notes (Footnote, `13sp`,
  `OnSurfaceVariant`) sit on the row text's `16dp` inset, as iOS Forms place
  them; a control's explanation goes in the note, never in a row.
  - The leading slot, its icon, and the Inbox status column, emoji, and
    trailing marks grow with the body text up to `1.6×` and never shrink, so
    nothing clips and titles keep one edge.
  - A row that opens a page ends in the one `16dp` chevron in `TrailingValue`,
    which does not scale; a chevron that turns to fold is the fold's own.
- **Search results:** Workspace search results are the iOS plain search list:
  Material 3 `ListItem` rows on the page with no cards (`16dp` edge, `56dp` for
  one line), a hairline between two rows of one section from the text's
  leading edge to `16dp` before the trailing edge (none above a heading or
  under a section's last row), and each section titled in Subheadline medium.
  Every row leads with a muted `20dp` Lucide glyph on its title's line, so all
  text starts at `48dp`. The title is one `bodyLarge` line, a snippet at most
  two muted Subheadline lines, then a muted `labelMedium` (`12sp`) line of
  metadata. A section still loading ends in one row of the same height: a
  spinner in the glyph's column and a muted label at `48dp`.
- **Segmented list groups:** Tool directories, resource lists, Find messages,
  and Open source licenses use Material 3 `SegmentedListItem` grouped by
  semantic section:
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
  - A sheet uses the inset grouped cards above, not segmented rows.

## Search bars and filters

- **Search bar:** Use Material 3 `SearchBar` styling on the [floating
  control](#floating-controls) surface (`OnSurface`, `OnSurfaceVariant`,
  `Primary` cursor, `40%` `Primary` selection, full-pill radius) with a stable
  start edge and height across focus changes:
  - _Workspace Search and reference panels:_ minimum height is the larger of
    `48dp` and scaled `24sp` line height + `16dp`, `12dp` inner horizontal
    padding, `20dp` leading `search` icon (`8dp` gap to `bodyLarge` text). Home
    has no search bar: Workspace Search opens from the Inbox bottom bar and its
    field grows in place over the Inbox header
    ([Workspace search](../features/workspace-search.md#home-to-search-transition)).
  - _Find messages integrated pill:_ minimum height is the larger of `56dp` and
    scaled `24sp` line height + `16dp`, `16dp` outer horizontal margin, `4dp`
    leading padding around the `48 × 48dp` Back `IconButton` (`4dp` gap to
    text), and `4dp` trailing padding with Clear visible (`16dp` without).
  - Show a `20dp` Clear `IconButton` (`48 × 48dp` target) when non-empty;
    clearing keeps scope, restores default results, and retains input focus.
    Update results once IME composition commits.
- **Filter chips and strips:** Use Material 3 `FilterChip` drawn as the iOS
  chip: a capsule at least `36dp` tall inside a `48 × 48dp` target,
  `labelLarge`, `CardFill` container with no line, and `MutedForeground` label;
  selected chips step to `gray-300` with an `OnSurface` label at the same
  weight:
  - _Single-select chips_ (omnibox categories, maintainer/range filters) omit
    the leading check icon so chip widths stay stable.
  - _Multi-select chips_ (such as workflow `Run days`) reserve the `18dp`
    leading icon slot and show `check` when selected.
  - Separate chips by `8dp`. Edge-to-edge scrolling strips use `16dp` internal
    start/end padding and a `16dp` edge fade when more options extend offscreen;
    scroll focused or chosen chips clear of the fade.
- **Trailing secondary-filter button:** When a category strip pairs with a
  secondary filter menu (`Artifacts`, `Workflows`, `Connectors`, `Computers`), place a
  `48 × 48dp` `list-filter` `IconButton` (`20dp` glyph, `8dp` gap from the
  strip, `12dp` end inset so its `40dp` state layer aligns with the `16dp`
  outer column edge). Tint with `SecondaryContainer` / `OnSecondaryContainer`
  whenever a non-default filter is active.

## Floating controls

Controls that float over content, where iOS draws glass, are one opaque, flat
surface: a `48dp` circle (a capsule when it carries a label) in the tonal
`FloatingControl` fill (between `gray-200` and `gray-300` in light, `gray-300`
in dark), with no edge and no shadow, even over scrolling content; a `20dp`
`OnSurface` glyph; and circular ripple and focus state layers. Related controls
share one capsule (`OkouFloatingGroup`), each keeping its own `48dp` target and
press. There is no blur
or veiled variant: an opaque surface reads over a photo too.

The step in tone shows the shape, never a line: outlined controls read as a
wireframe. One fill holds on every ground, at least `1.09:1` against the page,
the Inbox's `sidebar` ground, the grouped ground and every palette's surface,
while the glyph or label that identifies the control keeps `4.5:1`.

| Appearance | Fill             | Edge                       | Edge on page | On `sidebar` | On grouped ground |
| ---------- | ---------------- | -------------------------- | ------------ | ------------ | ----------------- |
| Light      | `card` `#FFFFFF` | `control-border` `#CFCCCB` | `1.60:1`     | `1.52:1`     | `1.43:1`          |
| Dark       | `card` `#2C2B2A` | `border` `#494847`         | `1.72:1`     | `1.38:1`     | `2.30:1`          |

- **Pressed:** The fill takes the `state-pressed` layer over `150ms` under
  Material's ripple, and the control gives to `95%` until it is let go (never
  under reduced motion).

- **Icon button:** One glyph with a localized accessible name (search, the
  conversation's Back and its `⋮` overflow).
- **Prompt capsule:** A leading `20dp` glyph and one-line `bodyLarge` label
  (`16dp` side padding, `8dp` gap), both in `Placeholder`, filling the space it
  is given (the Inbox `New chat`).
- **Named menu capsule:** A glyph plus a short `labelLarge` name when the menu
  holds a non-default choice (`16dp` side padding, `6dp` gap); the glyph alone
  otherwise (the Inbox list menu).
- **Logo circle:** The `28dp` workspace logo, concentric in the same `48dp`
  circle. The account's avatar fills its own `48dp` target with no circle behind
  it, as on iOS.
- **Search bar:** The search capsule is the same surface, as iOS draws it as one
  of its glass controls.
- **Over media:** The desktop viewer's fullscreen capsule, a video's Play badge,
  the image and video viewers' status notes, the pager's edge loader, a remove
  button on an attachment, and the hold-to-record targets use it as well.
- Disabled floating controls keep their fill and draw their content at `38%`.
  Bars of floating controls keep `8–12dp` gaps and never add a divider or bar
  background.
- In a top app bar, use a plain `IconButton` with no container; only the
  conversation's bar draws floating controls.

## Tool directories and actions

- **Content width caps:** `720dp` for Inbox, Workspace Search, tool catalogs
  and details, Settings, and Find messages; `768dp` for conversations,
  composer, conversation resources, and reading artifact previews. Detail
  bodies use `20dp` horizontal insets in one pane and `32dp` in two panes.
- **Directory rows:** Use segmented list rows above with a `40 × 40dp` leading
  icon or thumbnail tile (`12dp` corners, `20dp` symbol, `12dp` gap to title).
  Center empty-detail guidance in `bodyMedium` `OnSurfaceVariant` with `16dp`
  padding.
- **Directory cards:** Workflow and connector directories draw each entry as a
  card on the page canvas (`CardFill`, `44dp` tile, `20dp` corners, `8dp`
  apart). It ends in the shared `16dp` chevron once added and in a plus while
  not. Their footers have no rule above them, and end-aligned buttons at their
  natural width.
- **Time of day:** Pick it in the Material 3 time picker, which becomes typed
  fields in a small window or with large text.
- **Buttons and chips:** Use the shared button treatments on Material 3 button
  mechanics, as iOS draws them: primary fills `PrimaryAction` amber with an
  `OnPrimaryAction` ink label; secondary is an ink label on `TonalFill` with no
  line; tertiary is an ink text button (a bare Material filled `Button` would
  draw ink, not amber). Pressed, the fill deepens over `150ms` under Material's
  ripple, in cards and forms alike. Keep library geometry except for the
  registered overrides in
  [Foundations](foundations.md#registered-typography-exceptions). Trailing `View
  all` and `New` header `TextButton` controls align their label with the `16dp`
  outer edge. Conversation follow-up chips use outlined `SuggestionChip` with
  `4dp` vertical inner padding to fit one- and two-line labels.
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
  toggle target. It is the native counterpart of the iOS toggle and stays on
  purpose; its checked track is `PrimaryAction` amber with a white thumb.
- **Adaptive single-choice panels:** Use the shared adaptive panel below with
  a fixed `titleMedium` header (`8dp` below header) and the options on one
  inset grouped card that scrolls as a whole: [inset grouped
  rows](#list-rows-and-segmented-lists) with a wrapping title, optional
  Footnote detail, and a `24dp` trailing slot for the iOS checkmark (or a
  centered `20dp` progress indicator while switching). The checkmark alone
  marks the choice: no radio buttons and no selected fill. TalkBack announces
  each row as a radio button. Open scrolled to
  the current choice (or first eligible option), keep arrow-key focus movement
  separate from commit on confirm/tap, and restore origin focus on close.

## Menus, panels, and confirmation dialogs

- **Anchored action menu:** Material 3 `DropdownMenu` (`SurfaceContainer`, the
  theme's `14dp` menu corners, Material's menu elevation as a floating layer, no
  edge, `8dp` vertical padding) with a `244dp` Okou width cap (shrinking on
  narrow windows while keeping `>= 12dp` screen margin and `4dp` from anchor).
  Menu items use `>= 48dp` height, `labelLarge`, `12dp` horizontal padding,
  `24dp` leading icon (`12dp` gap), and internal scroll when constrained. Arrow
  keys skip disabled entries. Back or Escape returns from a submenu to its
  parent and dismisses the menu at the first level. Tab dismisses the entire
  menu. Restore origin focus on dismissal.
- **Shared adaptive panel:** Adapts automatically by window size before IME:
  - _Regular-height phones (`>= 480dp`):_ Material 3 `ModalBottomSheet` on
    the `GroupedBackground` ground (so grouped rows read on it), `28dp` top
    corners, Material's drag handle drawn as the iOS grabber (`36dp` wide,
    `gray-400`, `8dp` above and below, Material's `48dp` touch area) when drag
    dismissal is allowed,
    `16dp` side and `22dp` bottom padding + system insets, handoff from
    scrolled body to sheet drag. A body that scrolls fades into the ground over
    `16dp` at each end that hides more (`topScrollEdge`, `bottomScrollEdge`);
    under a compact-height app bar only its foot does.
  - _Wide regular-height windows:_ Centered dialog (`28dp` corners, `460dp` max
    width, no drag handle, `16dp` side and `22dp` bottom padding).
  - _Compact height (`< 480dp` pre-IME, any width):_ Full-window square-corner
    panel with a small `TopAppBar` (Back, `titleMedium` title, `1dp`
    `OutlineVariant` divider),
    `16dp` side and `12dp` bottom padding + insets.
  - _One left edge:_ cards, fields, and buttons sit `16dp` in; the title,
    section headers, row text, and notes all start `32dp` in, on the text
    inside the cards. Back's arrow takes that edge on a pushed page and the
    title follows it. The compact-height app bar keeps Material's title inset.
  - _Content rules:_ `titleMedium` title (iOS's inline sheet title); action and
    option rows are inset grouped rows on a white card, never bare on the
    grouped ground; explanations are section notes. Keep reading footers pinned
    whenever at least one body line fits above them (tightening vertical gaps
    first); otherwise scroll body and footer together, keeping the app bar fixed
    while at least one `48dp` target fits below it. Reply fork composers supply
    their own outer side insets across all three panel layouts.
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
  multiline (`14dp` corners, iOS's control radius; a `FieldFill` surface with no
  line at rest, a `2dp` ink frame on focus and an `Error` one on error; `16dp`
  between field groups). Use the field's error state for field errors (keeping
  input text readable in `OnSurface`). Reserve one `bodySmall` supporting-text
  line (`4dp` below frame, `16dp` inset; invisible and skipped by TalkBack when
  blank) so inline validation does not jump nearby controls. Outlined selectors
  share the same frame with a trailing `chevron-down` (or `clock` for the native
  time picker).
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
