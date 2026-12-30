# Components

Pages share Okou's mobile hierarchy, tokens, signature surfaces, and shipped
English copy across Android and iOS. Each platform hosts those surfaces on its
native system chrome, keeping library defaults for geometry, state layers, and
feedback unless explicitly specified here or in
[Foundations](foundations.md#color-exceptions).

- **Android:** Material 3 components themed with Okou tokens (`Switch`,
  `Checkbox`, `RadioButton`, `Slider`, `ModalBottomSheet`, `AlertDialog`,
  `Snackbar`, `DropdownMenu`, pickers, tabs, `TopAppBar`, `arrow-left` Back,
  `⋮` overflow) using opaque, borderless, flat tonal fills per
  [Foundations](foundations.md#platform-differences-theme-and-color). Compose
  component map:
  [Android Design System](../../../docs/android/android-design-system.md#component-index).
- **iOS:** Native Apple HIG chrome (inset-grouped `List`/`Form`, `Toggle`,
  `Menu`, `Picker`, sheets, confirmation dialogs, alerts, navigation stacks,
  `chevron-left` Back, `•••` overflow) with Liquid Glass floating bar controls
  and `0.5pt` hairlines per
  [Foundations](foundations.md#platform-differences-theme-and-color). SwiftUI /
  UIKit map:
  [Mobile Design System](../../../docs/ios/mobile-design-system.md#component-index).

## Press, hover, focus, and selection

- **Pending confirmations & scroll:** Keep activating controls in place with
  disabled styling/semantics, announce the pending label, and suppress duplicate
  activation until settled; read-only metadata keeps normal colors. User list
  drags during load/refresh keep the user's new reading position.
- **Inline links & haptics:** Inline links use native link interaction. Haptics
  fire only on committed moments (send, stop, selection, success, error, sidebar
  toggle, record start), never while scrolling or typing.
- **Android:**
  - Native Material 3 ripples and state layers clipped to visible shape (one
    ripple per row-owned control; none on inline text links).
  - **Input mode and focus return:** Follows
    [Android touch mode](https://developer.android.com/develop/ui/views/touch-and-input/input-events#TouchMode).
    Tapping gives press feedback without assigning navigation focus; keyboard
    and D-pad show a focus outline distinct from selection and hover. Switching
    to touch clears navigation outlines and keyboard candidate highlights
    without disturbing selection, search matches, hover, editor focus, or
    accessibility focus. Returning from overlays/actions always restores scroll
    position, and restores trigger focus once the last modal closes and the
    original window regains focus when keyboard or D-pad mode is active at the
    moment the trigger is ready (existing focus behind the modal does not cancel
    that return; wait if briefly disabled, cancel if gone or if the user moves
    focus elsewhere, including another pane, and never replay later on mode
    switch).
  - **Disabled row content:** Shared settings, switch, and single-choice rows
    use `38%` `OnSurface` for disabled text, icons, and marks while keeping row
    surfaces and decorative placeholders; switches keep Material 3 disabled
    defaults.
- **iOS:** Native press highlights and `150ms` pressed color mixes (generated
  pressed tokens for filled controls and `state-pressed` overlays for neutral
  surfaces, never fading active opacity); disabled controls use `50%` opacity
  while keeping accessible labels. Retains native focus, first-responder, and
  VoiceOver behavior.

## List rows and segmented lists

- **Inset grouped rows:** Settings and grouped sheets use inset grouped cards on
  `GroupedBackground` (`16`-unit horizontal inset) with a shared `28`-unit
  leading slot so titles align across every row and sheet (every row in a sheet
  group either has a leading graphic or none). Section headers use `Subheadline`
  Medium (`15`, `OnSurface`), explanations live in `Footnote` (`13`,
  `OnSurfaceVariant`) section notes beneath the card (never as card rows),
  trailing values and fixed `16`-unit chevrons use `TrailingValue` (`gray-700`,
  never `Placeholder`), and grouped action rows use `OnSurface` text with a
  leading icon (never amber).
- **Search results:** Plain uncarded rows on `Background` (`16`-unit inset), a
  hairline between consecutive rows of a section from text start to `16` before
  the trailing edge, and `Subheadline` Medium section titles. Each row leads
  with a muted `20`-unit Lucide glyph on its title line (`48`-unit text start),
  one `Body` title, up to two muted `Subheadline` snippets, and a muted
  `12`-unit metadata line.
- **Android:**
  - **Standard rows:** Material 3 `ListItem` (`16dp` horizontal / `10dp`
    vertical touch padding, `bodyLarge` title, `bodyMedium` supporting text) for
    list, Project, and queue rows; Inbox Chat, Project, and For You rows use
    `14dp` rounded corners (full pill only while swiped).
  - **Inset grouped cards:** Flat `GroupedRow` cards (`26dp` corners) `16dp`
    from screen edge on `GroupedBackground`, `ListItem` rows (`bodyLarge` title,
    `bodySmall` supporting text, `16dp` inner padding, `12dp` after the `28dp`
    slot, `15dp` vertical padding), inset dividers from title start to `16dp`
    before card edge. Leading slots, icons, and Inbox status marks scale up to
    `1.6×` with body text and never shrink; `16dp` chevrons stay fixed.
  - **Search loading rows:** Same-height tail row with a spinner in the glyph
    column and muted label at `48dp`.
  - **Segmented list groups:** Grouped directory, resource, permission, and Find
    lists use Material 3 `SegmentedListItem` by semantic section (sheets always
    use inset grouped cards, never segmented rows): `16dp` outer horizontal
    inset (`32dp` inner text start), `2dp` segmented gap, `16dp` outer / `4dp`
    inner corners, `GroupedRow` containers
    ([color exceptions](foundations.md#color-exceptions)). Group headings use
    `titleSmall` at `16dp` (`8dp` top on first, `12dp` on subsequent, `8dp`
    below—`0dp` when a `48dp` trailing `View all`/`New` `TextButton` supplies
    clearance); unheaded lists/skeletons start `8dp` below the filter strip.
- **iOS:** Native inset-grouped `List`/`Form` with `52pt` minimum grouped row
  height (`48pt` sidebar chat rows; whole-row choice buttons own the full `52pt`
  hit area). Search results use transparent uncarded `List` rows on `Background`
  with scrolling section title rows rather than pinned headers.

## Search bars and filters

- **Search bar:** Capsule input (`16`-unit inner horizontal padding, `8`-unit
  gap from the leading `20`-unit `search` icon in `Placeholder` to `Body` input
  text), stable height and start edge across focus changes, and native IME
  composition/selection.
- **Filter chips and strips:** `36`-unit single-line capsules (`8` gaps) in
  horizontal scrolling rails aligned to `16`. Keep label weight constant between
  unselected (`OnSurfaceVariant`) and selected (`OnSurface`) so selection never
  shifts neighbors; colors follow [color exceptions](foundations.md#color-exceptions).
- **Android:**
  - Material 3 `SearchBar` on the [floating control](#floating-controls) surface
    (`Primary` cursor, shared selection highlight, minimum height `>= 48dp` or
    scaled `bodyLarge` line height + `16dp`), with a `20dp` Clear `IconButton`
    (`48 × 48dp` target) when non-empty (clearing preserves scope/focus and
    restores defaults; update results after IME commits).
  - Borderless tonal `FilterChip` inside `48 × 48dp` targets (`labelLarge`);
    single-select omits leading check, multi-select reserves an `18dp` slot for
    `check`. Edge-to-edge strips use `16dp` end padding and a `16dp` overflow
    fade, scrolling focused/chosen chips clear. Trailing secondary-filter
    `list-filter` `IconButton` (`48 × 48dp`, `20dp` glyph, `8dp` from strip,
    `12dp` end inset) follows [color exceptions](foundations.md#color-exceptions).
- **iOS:** Large native search sheet (drag indicator, opaque `Background`) with
  a fixed `44pt` Liquid Glass search capsule beside a trailing `44pt` circular
  Liquid Glass `✕` button that closes the sheet in one action including while
  editing (no inline clear or cancel button). Requests initial focus during
  presentation without refocusing after manual keyboard dismissal; keyboard
  `Search` ends editing keeping query, results, and header steady above a solid
  hard top scroll edge and centered empty state. Filter chips use `Subheadline`
  Medium.

## Floating controls

Circular (`48dp` Android / `44pt` iOS) for a single glyph and matching-height
capsule for labeled or grouped controls (paired controls match size; grouped
controls keep independent targets/presses; no bar background or divider).
Surface colors and iOS veiled glass treatment follow
[color exceptions](foundations.md#color-exceptions).

- **Roles:** _Icon button_ (`20`-unit `OnSurface` glyph with localized name);
  _Prompt capsule_ (`20`-unit glyph + one-line `Body` label in `Placeholder`,
  `16` side padding, `8` gap, filling available width); _Named menu capsule_
  (glyph + short label when non-default, `16` side padding, `6` gap; glyph alone
  otherwise); _Logo circle_ (`28`-unit logo centered; account avatar fills its
  own target directly); _Search bar & media overlays_ (search capsule,
  fullscreen/status capsules, pager edge loader, hold-to-record; video Play
  badges follow [color exceptions](foundations.md#color-exceptions)).
- **Android:** Pressed controls take `state-pressed` over `150ms` under ripple
  and scale to `95%` (never under reduced motion); disabled controls keep fill
  with `38%` content; bars keep `8–12dp` gaps. Top app bars use plain
  `IconButton` controls; only the conversation bar draws floating controls.
- **iOS:** Native interactive Liquid Glass on exact `44pt` circles/capsules.

## Tool directories and actions

- **Buttons:** Three tiers—_Primary_ (`PrimaryAction` amber + `OnPrimaryAction`
  ink for primary commitments), _Secondary_ (neutral ink), and _Tertiary_ (text
  button in workspace accent on Android, ink on iOS)—plus red (`Error` /
  `destructive`) for destructive actions. Pressed fills deepen over `150ms`.
  Compact buttons (`44`–`48` tall, one line) pair side-by-side on cards/sheets;
  full-height (`52`) buttons serve main full-width actions.
- **Directory headers, segments & snippets:** Directory pages with a
  creation/setup entry keep a fixed `>= 48`-tall header action row (trailing
  `New`, `Connect`, or `Import` aligned to `16`, visible across loading/empty/
  error and hidden only on zero search matches). Page-level list switches use a
  `48`-unit full-width capsule segment control (`2`-unit inset
  `segment-selected` pill). Status badges pair an indicator with text; inline
  read-only commands/URLs use monospace on `FieldFill` (`8`-unit corners) with a
  trailing copy action.
- **Android:**
  - Segmented directory rows use `44 × 44dp` icon tiles (`27%` corners, `20dp`
    glyph, `12dp` gap, `16dp` chevron); centered empty-detail guidance uses
    `bodyMedium` `OnSurfaceVariant` (`16dp` padding).
  - Secondary and compact (`44`–`48dp`) buttons use flat borderless `TonalFill`
    with ink labels
    ([typography exceptions](foundations.md#registered-typography-exceptions));
    segments use a flat `TonalFill` track; trailing header `TextButton` labels
    align to `16dp`. Time selection uses Material 3 time picker (typed fallback
    in small windows/large text).
  - Detail views use `Title 3` (`20sp` SemiBold) titles, `bodyLarge` section
    headings/prose, and borderless pinned bottom action bars (`8dp` gaps,
    trailing natural-width buttons). Status labels use `bodySmall`
    `OnSurfaceVariant` with a `6dp` dot (`6dp` gap: `Success` enabled/online,
    `QuietMark` paused, `OnSurfaceVariant` offline—never amber; attention uses
    warning orange `triangle-alert` before ink text). Primary tabs use equal
    widths with an `OnSurface` indicator (scrolling when needed, capping width
    at viewport with wrapping, keeping the active tab visible on resize/font
    change, supporting Left/Right wrapping and Home/End keys).
- **iOS:** Secondary buttons use `0.5pt` hairline outlines (`Background`/`card`
  fill; concentric capsules in iOS 26 sheet docks; destructive keeps outline
  with red label); compact labels pair `15pt` SemiBold text with a `16pt` glyph
  (`6pt` gap). Sheet commits use `Done` (completed/drafted), `Save` (explicit
  commits), `Back` (navigation stacks), or trailing `✕` per
  [App bars](layout-and-navigation.md#app-bars). Segments use `segment-track`
  with a soft-shadowed `segment-selected` pill; catalog `+` sits in a `32pt`
  outlined square (`44pt` target); time uses the native picker.

### Catalog cards

Directory catalog cards (Connectors, Workflows, Computers) use `CardFill`
(Android) or `Card` with `0.5pt` `Border` hairline (iOS) at `20`-unit corners
(`8`–`10` card gap, `16` leading / `6` trailing / `12` vertical padding, `12`
internal gaps, no footer rule, end-aligned natural-width buttons on Android):
`44`-unit logo tile (`64` on detail, `27%` corners, `24`-unit mark or neutral
fallback), single-line medium title, up to two muted supporting lines (or
attention label), and a trailing `48`-unit slot holding a `16`-unit chevron
(added/connected) or `32`-unit `+` tile (`8`-unit corners; `TonalFill` on
Android, outlined square on iOS). On Android the whole card opens the item
(`SecondaryContainer` active in two panes); on iOS unconnected cards let `+`
start adding directly while the card opens detail.

### Inline text actions

Compact inline navigation and expansion triggers: on Android, transparent at
rest with `OnSurfaceVariant` text and `16dp` icon (`8dp` gap), `12dp`
ripple/hover clip, `2dp` focus outline inset `3dp`, `>= 48 × 48dp` target,
extending visual bounds `8dp` toward the aligned edge so resting text stays
flush with prose; on iOS, `36pt` tall × `44pt` wide minimum target with `16pt`
`OnSurfaceVariant` glyphs/text aligned to the prose edge.

## Switches and single choices

- **Switches:** One row-owned toggle target following
  [color exceptions](foundations.md#color-exceptions) (Material 3 `Switch` on
  Android; amber-tinted `Toggle` on iOS).
- **Single choices:** Trailing checkmark alone (no radio buttons, no selected
  row fill), opening scrolled to the current/first eligible choice with a
  trailing inline progress indicator while switching.
  - **Android:** Shared adaptive panel with fixed `titleMedium` header (`8dp`
    gap) and one scrolling inset grouped card (`24dp` trailing slot for check or
    centered `20dp` spinner); TalkBack announces radio buttons; arrow focus
    stays separate from commit, restoring origin focus on close.
  - **iOS:** Native menu pickers (`TrailingValue` value + chevron) for short
    settings; pushed grouped list scrolled to selection (consistent sheet
    height) for longer multi-provider lists.

## Menus, panels, and confirmation dialogs

- **Anchored action menus:** Anchored to the triggering control (never stretched
  across a row), skipping disabled entries and restoring context on dismissal.
  - **Android:** Material 3 `DropdownMenu` (`SurfaceContainer`, `14dp` corners,
    floating elevation, `8dp` vertical padding, `244dp` max width, `>= 12dp`
    screen margin, `4dp` from anchor; `>= 48dp` `labelLarge` items, `12dp` side
    padding, `20dp` icon in `24dp` slot, `12dp` gap, internal scroll; arrows
    skip disabled items, Back/Escape steps out/dismisses, Tab dismisses, focus
    restores).
  - **iOS:** Native `Menu` (`20pt` compiled Lucide icons) sized to its trigger.
- **Sheets and adaptive panels:** Host grouped rows inside inset grouped cards
  on `GroupedBackground`, place explanations in section notes, keep primary
  reading/action footers pinned when height allows (scrolling together when
  tight), preserve drafts across accidental dismissal where appropriate, and
  block dismissal during active write locks.
  - **Android adaptive panel (pre-IME size):** _Regular-height phones
    (`>= 480dp`):_ `ModalBottomSheet` on `GroupedBackground`, `28dp` top
    corners, `36dp` `gray-400` drag handle (`8dp` padding, `48dp` touch area)
    when draggable, `16dp` side / `22dp` bottom padding + insets, scroll-to-drag
    handoff, `16dp` scroll-edge fades (foot only under a compact-height app
    bar). _Wide regular-height:_ centered dialog
    (`28dp` corners, `460dp` max width, no handle, `16dp` side / `22dp` bottom).
    _Compact height (`< 480dp`):_ full-window square panel with small
    `TopAppBar` (Back, `titleMedium`, `1dp` `OutlineVariant` divider), `16dp`
    side / `12dp` bottom + insets. _Alignment:_ cards/fields/buttons at `16dp`;
    titles/headers/row text/notes at `32dp` (Back takes that edge on a pushed
    page; compact-height app bars keep Material's title inset); `titleMedium`
    inline title; keep
    reading footers pinned while `>= 1` body line fits (tightening gaps first),
    keeping the compact app bar fixed while `>= 1` `48dp` target fits below.
  - **iOS sheets:** Native sheets hosting a navigation stack and inset-grouped
    `List` on an opaque grouped root background, drag indicator, trailing `✕`,
    `.soft` top / hidden bottom scroll edge, `8pt` top margin, and pinned bottom
    dock with concentric capsule buttons for commits. Fitted sheets size to
    content and focus editors only after height settles.
- **Confirmation dialogs:** Required for destructive, irreversible,
  credit-consuming, discard, or unverified package/permission actions; state
  object and impact clearly, pairing Cancel with red confirmation (`Error` /
  `destructive`).
  - **Android:** Centered Material 3 dialog (`SurfaceContainer`, `28dp` corners,
    `360dp` max width, `>= 24dp` margin, `24dp` padding, `headlineSmall` title,
    `16dp` to scrollable `bodyMedium` `OnSurfaceVariant` body, `24dp` to
    `TextButton` actions `8dp` apart; below `12em` usable height tighten to
    `12dp` margin, `16dp` padding, `titleLarge` title, `8dp`/`12dp` gaps, `8dp`
    button side padding, full-dialog scroll).
    For workflows, custom connectors and computers, deletion applies only
    to the item and name shown in the dialog. If the item or displayed name
    changes or the user loses management rights, close the dialog and require
    fresh confirmation even if the original name, selection or access
    returns. Keep it open for unrelated updates.
  - **iOS:** Native anchored confirmation dialogs for destructive prompts;
    single-field renames/creations use native alerts (one field, Cancel,
    neutral-tinted preferred Save—ink in light, mid-gray in dark—disabled while
    empty or over limit).

## Outlined fields, forms, and mixed form sheets

- **Text inputs and validation:** `14`-unit corners, `Body` text (readable
  `OnSurface` even in error), native IME/selection/autofill; validate on submit
  or blur after edit and retain input on failure. In single-field rename panels,
  keyboard `Done` submits identically to `Save`.
- **Android:** Material 3 `OutlinedTextField` with above-field `bodySmall` label
  (`4dp` inset, `4dp` above; sole-field dialog title may substitute visually
  with accessible name), `56dp` single-line / `112dp` multiline min height,
  `FieldFill` borderless at rest, `2dp` `Primary` focus / `Error` error frame,
  `16dp` between groups, one reserved `bodySmall` supporting-text line (`4dp`
  below, `16dp` inset, skipped by TalkBack when blank). Outlined selectors add
  trailing `chevron-down` (or `clock`). Form actions sit `16dp` below (`8dp`
  gap), sizing the primary slot to the longest localized resting/pending/check
  label.
- **iOS:** Standalone first-party fields use `52pt` height on `input` fill with
  `0.5pt` `control-border` strengthening to `primary` + `10%` `3pt` focus ring
  (`50%` opacity disabled); grouped form sheets use native inset-grouped
  `Form`/`List` fields and menu pickers.

### Mixed form sheets

Host mixed forms (choices + text/selectors) in the platform grouped sheet /
adaptive panel (`16dp` group gaps on Android), validating on submit or blur
after edit and retaining input on failure. On Android, inline checkboxes/radios
use transparent `ListItem` rows (`12dp` corners) with `24dp` **leading**
selection controls, and a polite `bodyMedium` form status row `8dp` above
actions (reserving up to two lines in pinned footers and scrolling longer text).
On iOS, use inset-grouped native sheets with native selection controls, section
notes, inline status rows, and a pinned bottom action dock.

## Read-only detail cards

Key-value detail cards/sections pair readable labels with tabular or monospaced
values without repeating decorative icons per technical row, wrapping or
stacking cleanly when narrow or scaled.

- **Android:** `16dp` padding, `8dp` row gaps, `bodyLarge` `OnSurface` labels,
  end-aligned tabular `bodyLarge` (or monospaced `bodySmall` for technical
  approval metadata) values in `TrailingValue` (selectable approval values use a
  deeper resting shade in light mode that stays readable over the text-selection
  highlight). Stack value start-aligned beneath label below `312dp` card width
  or `> 1.3×` font scale. Use available panel width inside side insets.
- **iOS:** Inset-grouped rows pairing single-line `Body` `foreground` label with
  wrapping, selectable trailing `Body` (or monospaced `Footnote`) value in
  `TrailingValue`.

## Status banners

In-flow non-blocking notices, degraded reads, truncation warnings, or local
problems without red fills: `16`-unit corners, optional `16`-unit muted glyph,
`Footnote`/`Subheadline` prose, optional inline text actions and Dismiss `✕`.
Android uses borderless flat `TonalFill` (`12 × 8dp` padding) aligned to the
content column; iOS uses a `0.5pt` hairline card (`16pt` corners) with muted
status or `foreground` problem text and `Footnote` SemiBold actions.
