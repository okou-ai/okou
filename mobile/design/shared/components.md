# Components

Pages share Okou's consistent mobile layout, hierarchy, tokens, signature
surfaces, and shipped English copy across Android and iOS: the composer,
bubbles and Markdown, model and mode chips, floating controls, inset grouped
rows, inbox rows, empty states, banners, cards, avatars, logo tiles, adaptive
choice/action panels, and forms. Each platform hosts those surfaces on its own
native system chrome and material language, keeping library defaults for
geometry, state layers, and feedback unless an explicit Okou value or override
is recorded here or in
[Foundations](foundations.md#color-exceptions).

- **Android:** Uses official Material 3 components themed with Okou colors,
  Geist type, shapes, and spacing—`Switch`, `Checkbox`, `RadioButton`,
  `Slider`, `ModalBottomSheet` with its drag handle, `AlertDialog`, `Snackbar`,
  `DropdownMenu`, pickers, tabs, and `TopAppBar`, with `arrow-left` Back and
  predictive Back, the vertical `⋮` overflow (`ellipsis-vertical`), and
  dropdown value pickers. Android surfaces are opaque, borderless, flat tonal
  fills with no blur and no shadows on buttons, chips, fields, the composer, or
  floating controls; only floating layers (menus, sheets, dialogs) take
  elevation. For the Compose component map and package layout, see the
  [Android Design System](../../../docs/android/android-design-system.md#component-index).
- **iOS:** Uses native Apple HIG system chrome—inset-grouped `List`/`Form`,
  `Toggle`, `Menu`, `Picker`, sheets, confirmation dialogs, native alerts,
  navigation stacks, `chevron-left` Back, `•••` overflow, and a trailing `✕`
  close button—paired with native **Liquid Glass** for floating bar controls
  and subtle `0.5pt` hairlines on cards, resting fields, and outline buttons.
  In-flow content draws no shadows; only floating suggestion panels and raised
  selected segments carry soft elevation. For the SwiftUI/UIKit component map
  and Debug Catalog, see the
  [Mobile Design System](../../../docs/ios/mobile-design-system.md#component-index).

## Press, hover, focus, and selection

- **Pending confirmations:** Keep the activating control in place with disabled
  styling and semantics, announce the pending label, and suppress duplicate
  activation until settled. Read-only metadata retains normal content colors.
- **Scroll preservation:** If the user drags a list while results load or
  refresh, keep their new reading position when data arrives.
- **Inline links & haptics:** Inline text links use native link interaction.
  Haptics fire only for committed moments (send, stop, selection, success,
  error, sidebar toggle, record start), never while scrolling or typing.
- **Android:**
  - Uses native Material 3 ripples and state layers clipped to the visible
    shape (touch targets may extend beyond the visible shape). Use one ripple
    for a row-owned control and no ripple on inline text links.
  - **Input mode:** Follows
    [Android touch mode](https://developer.android.com/develop/ui/views/touch-and-input/input-events#TouchMode).
    Tapping an action gives press feedback without giving it navigation focus.
    Keyboard and D-pad navigation show a visible focus indicator. Switching to
    touch removes navigation outlines and transient keyboard candidate
    highlights while preserving selection, search matches, pointer hover,
    editor focus, and independent accessibility focus.
  - **Returning to a control:** Restore the reading position in either mode.
    References to restoring button or row focus throughout this specification
    apply to keyboard and D-pad navigation. Use the input mode when the control
    is ready to receive focus, even if it changed while a panel was open or a
    request was pending. If the trigger is temporarily disabled after an action,
    wait until it becomes available; cancel the pending return if the target
    disappears or the user moves focus elsewhere (including in another pane).
    In touch mode leave the original and fallback actions unfocused, including
    after refresh or window recreation. Switching back to the keyboard later
    must not replay a completed return. An overlay still handles Back and an
    editor can still receive input focus. Keep keyboard focus distinct from
    selection and hover.
  - **Disabled row content:** In shared settings rows, switch rows, and
    adaptive single-choice rows, disabled titles, supporting text, values,
    icons, and selection marks use `38%` `OnSurface` while preserving the row
    surface and decorative placeholders. Switches use Material 3 disabled
    defaults.
- **iOS:**
  - Uses native press highlights and `150ms` pressed color mixes (generated
    pressed tokens for filled controls and `state-pressed` overlays for neutral
    surfaces rather than fading an active control's opacity). Disabled controls
    use `50%` visual opacity while retaining their accessible labels.
  - Retains native system focus, keyboard first-responder ownership, and
    VoiceOver focus behavior.

## List rows and segmented lists

- **Inbox rows:** Share one mobile row layout across Android and iOS (`10`-unit
  horizontal gaps): a `22`-unit status column (always present on Android; on iOS
  collapsing only when no chat in that section carries a status emoji and no
  Projects appear beside it—holding the chat's title status emoji, or a quiet
  `message-circle` glyph for chats without one so titles share one leading
  edge), one `Body` (`17`) title line (medium weight when unread), and one
  trailing mark centered in a `20`-unit column showing the highest-priority
  active state (`working` > `muted` > `unread` > `draft` > `pinned`, using
  `20`-unit `QuietMark` icons and an `8`-unit `Running` unread dot; screen
  readers announce all active states in that order). See
  [Inbox](../features/inbox.md#chat-and-project-rows).
- **Inset grouped rows:** Settings and grouped sheets use inset grouped cards
  on `GroupedBackground`: rows share a `28`-unit leading slot so titles align
  to one edge across every row and sheet (`16`-unit horizontal inset; a sheet
  gives every row in a group a leading graphic or none so separators align
  consistently). Section headers use `Subheadline` medium (`15`, `OnSurface`)
  and section notes use `Footnote` (`13`, `OnSurfaceVariant`) beneath the card
  (a control's explanation belongs in the section note, never as a row inside
  the card). Trailing values and the fixed `16`-unit disclosure chevron use
  `TrailingValue` (`gray-700`, visibly lighter than the title while staying AA
  on white, never `Placeholder`). Action rows in grouped lists use `OnSurface`
  text with a leading icon (never amber text).
- **Search results:** Workspace search results use plain uncarded list rows on
  `Background` (`16`-unit horizontal inset), a hairline between consecutive
  rows of one section from the text's leading edge to `16` before the trailing
  edge (none above a heading or below a section's last row), and `Subheadline`
  medium section titles. Each row leads with a muted `20`-unit Lucide glyph on
  its title line (`48`-unit text start), one `Body` title line, up to two muted
  `Subheadline` snippet lines, and one muted `12`-unit metadata line.
- **Android:**
  - **Standard rows:** Uses Material 3 `ListItem` (`16dp` horizontal and `10dp`
    vertical touch padding, `56` / `72` / `88dp` baseline heights growing with
    font scale, `bodyLarge` title, `bodyMedium` supporting text) for chat,
    Project, and queue rows (Settings and inset grouped sheet rows use the
    grouped-card rules directly below). Inbox Chat, Project, and For You rows
    use a `14dp` rounded-rectangle shape across resting, selected, pressed, and
    focused states (clipping to a full pill only while swiped).
  - **Inset grouped cards:** Flat `GroupedRow` cards (`26dp` corners, no border
    or shadow) `16dp` from the screen edge on `GroupedBackground`; `ListItem`
    rows with `bodyLarge` title, `bodySmall` (`13sp` Footnote) supporting text,
    content `16dp` inside the card, `12dp` after the `28dp` leading slot,
    `15dp` vertical padding, and inset dividers from the title edge to `16dp`
    short of the card's edge. The leading slot, its icon, and the Inbox status
    column, emoji, and trailing marks grow with body text up to `1.6×` and never
    shrink, while the `16dp` disclosure chevron stays fixed.
  - **Search loading rows:** A search section still loading ends in one row of
    the same height with a spinner in the glyph's column and a muted label at
    `48dp`.
  - **Segmented list groups:** Artifacts, Conversation resources, archive and
    SQLite directory rows, Find messages, Connector firewall permissions,
    Computers `My active chats`, and Chat automations use Material 3
    `SegmentedListItem` grouped by semantic section (Workflows and Connectors
    catalogs use standalone `CardFill` cards `8dp` apart, Computers uses
    standalone `CardFill` cards `10dp` apart, and Open source licenses uses an
    inset grouped card):
    - Inset outer card edges `16dp` horizontally from the content column
      (aligning with the search bar, leading filter chip, and section headings;
      inner text starts at `32dp`).
    - Separate consecutive rows in a group by Material 3's segmented gap
      (`2dp`) with outer `16dp` corners and inner `4dp` corners, using
      `GroupedRow` resting/disabled containers
      ([color exceptions](foundations.md#color-exceptions)).
    - **Group heading rhythm:** `titleSmall` headings aligned at `16dp`, with
      `8dp` top padding on the first heading, `12dp` top padding on subsequent
      headings, and `8dp` bottom padding above cards (`0dp` bottom padding when
      a trailing `48dp` `View all` or `New` `TextButton` supplies clearance).
      Unheaded segmented lists and skeletons start `8dp` below the filter
      strip.
    - Sheets always use inset grouped cards, never segmented rows.
- **iOS:**
  - Uses native inset-grouped `List` and `Form` with a `52pt` minimum grouped
    row height (matching rows with `28pt` icon slots or toggles so text-only
    rows never shrink shorter beside them) and `48pt` sidebar chat rows. Whole-row
    choice buttons drop system vertical padding and own the full `52pt` hit
    area.
  - Search results use plain uncarded `List` rows with transparent row
    backgrounds on `Background`, placing section titles as the first scrolling
    row of each section rather than pinned headers.

## Search bars and filters

- **Search bar:** Uses a capsule input with a leading `20`-unit `search` icon
  in `Placeholder`, `Body` input text, stable height and start edge across
  focus changes, and native IME composition and selection.
- **Filter chips and strips:** `36`-unit tall single-line capsules separated by
  `8` in horizontal scrolling rails aligned to the `16` content edge. Keep
  label weight constant between unselected (`OnSurfaceVariant`) and selected
  (`OnSurface`) states so selecting a chip never shifts neighboring chips.
- **Android:**
  - Uses Material 3 `SearchBar` styling on the
    [floating control](#floating-controls) surface (`OnSurface`,
    `OnSurfaceVariant`, `Primary` cursor, shared text selection highlight, full-pill
    radius):
    - _Workspace Search and reference panels:_ minimum height is the larger of
      `48dp` and scaled `bodyLarge` line height + `16dp`, `12dp` inner
      horizontal padding, `8dp` gap from the `20dp` leading `search` icon to
      text. Home has no search bar: Workspace Search opens from the Inbox
      bottom bar and grows in place over the Inbox header
      ([Workspace search](../features/workspace-search.md#home-to-search-transition)).
    - _Find messages integrated pill:_ minimum height is the larger of `56dp`
      and scaled `bodyLarge` line height + `16dp`, `16dp` outer horizontal
      margin, `4dp` leading padding around the `48 × 48dp` Back `IconButton`
      (`4dp` gap to text), and `4dp` trailing padding with Clear visible
      (`16dp` without).
    - Shows a `20dp` Clear `IconButton` (`48 × 48dp` target) when non-empty;
      clearing keeps scope, restores default results, and retains input focus.
      Update results once IME composition commits.
  - **Filter chips:** Material 3 `FilterChip` styled as a borderless tonal
    capsule inside a `48 × 48dp` target (`labelLarge`, `CardFill` resting →
    `gray-300` selected). Single-select chips omit the leading check so chip
    widths stay stable; multi-select chips (such as workflow `Run days`)
    reserve the `18dp` leading icon slot and show `check` when selected.
    Edge-to-edge scrolling strips use `16dp` internal start/end padding and a
    `16dp` edge fade when more options extend offscreen; scroll focused or
    chosen chips clear of the fade.
  - **Trailing secondary-filter button:** When a category strip pairs with a
    secondary filter menu (`Artifacts`, `Workflows`, `Connectors`,
    `Computers`), place a `48 × 48dp` `list-filter` `IconButton` (`20dp` glyph,
    `8dp` gap from the strip, `12dp` end inset so its `40dp` state layer aligns
    with the `16dp` outer column edge), tinted with `SecondaryContainer` /
    `OnSecondaryContainer` whenever a non-default filter is active.
- **iOS:**
  - Opens search in a large native sheet (visible drag indicator, opaque
    `Background` sheet ground) holding a fixed `44pt` Liquid Glass search
    capsule beside a trailing `44pt` circular Liquid Glass `✕` close button
    that closes the sheet in one action, including while editing (no inline
    clear button or search-controller cancel button).
  - Requests initial focus during the sheet's incoming presentation; dismissing
    the keyboard while browsing results does not refocus it, and keyboard
    `Search` ends editing while preserving the query, results, and header
    position. The header and filter rail sit on a solid hard top scroll edge
    with one centered empty state above the keyboard.
  - **Filter chips:** `36pt` capsules in `gray-50` with a `gray-400` hairline
    and `Subheadline` medium text, stepping to `state-selected` and `OnSurface`
    when selected.

## Floating controls

Controls that float over content share one circular shape for a single glyph
(`48dp` Android / `44pt` iOS) and a matching-height capsule for a labeled
control or a group of related controls—paired controls in one bar share the
same size, and each control in a shared capsule keeps its own independent
target and press. Bars of floating controls keep clean spacing and never add a
bar background or divider.

Shared floating-control roles:

- **Icon button:** One `20`-unit `OnSurface` glyph with a localized accessible
  name (search, conversation Back/menu, and overflow).
- **Prompt capsule:** A leading `20`-unit glyph and one-line `Body` label
  (`16` side padding, `8` gap), both in `Placeholder` on plain surfaces,
  filling its available width (Inbox `New Message`, For You prompt).
- **Named menu capsule:** A glyph plus a short label when the menu holds a
  non-default choice (`16` side padding, `6` gap); the glyph alone otherwise
  (Inbox list menu).
- **Logo circle:** The `28`-unit workspace logo centered concentrically inside
  the circular control. The account avatar fills its own target with no circle
  behind it.
- **Search bar & media overlays:** The search capsule, fullscreen/status
  capsules, pager edge loader, and hold-to-record
  targets use the floating control surface (video Play badges instead use the
  fixed `55%` black scrim / white glyph media overlay per
  [color exceptions](foundations.md#color-exceptions)).

Platform surface treatments:

- **Android:**
  - Uses one opaque, flat, borderless tonal `FloatingControl` fill (between
    `gray-200` and `gray-300` in light, `gray-300` in dark) with no blur, no
    edge, and no shadow—even over scrolling content, photos, and colored scenes
    (no separate veiled variant needed). The tonal step holds at least `1.09:1`
    against the page, Inbox `sidebar`, grouped ground, and all eight workspace
    palettes, while glyphs and labels keep `4.5:1`.
  - Pressed controls take `state-pressed` over `150ms` under Material's ripple
    and give to `95%` scale until released (never under reduced motion).
    Disabled floating controls keep their fill with `38%` content. Bars keep
    `8–12dp` gaps.
  - In a top app bar, use a plain `IconButton` with no container; only the
    conversation bar draws floating controls.
- **iOS:**
  - Uses native interactive **Liquid Glass** on exact `44pt` circles and
    capsules (clear glass over plain pages and bars).
  - Over strongly colored scenes or photos, floating glass controls add an
    `85%` veil of the page `Background` so controls stay lifted off the scene
    in both themes, and prompt text switches from `Placeholder` to hierarchical
    secondary vibrancy so contrast holds over imagery.

## Tool directories and actions

- **Buttons:** Use three semantic tiers across both platforms:
  - _Primary:_ `PrimaryAction` amber fill with `OnPrimaryAction` ink label
    (never white on amber), reserved for primary commitments.
  - _Secondary:_ Neutral ink label.
  - _Tertiary:_ Text button in the workspace accent on Android and ink on iOS.
  - Destructive actions use red (`Error` / `destructive`), never amber. Pressed
    fills deepen over `150ms`. Compact buttons (`44`–`48` tall, one line) fit
    two side-by-side actions cleanly on cards and sheets; full-height (`52`)
    buttons serve a screen's main full-width action.
- **Directory cards, headers & segment controls:** Directory entries render as
  cards with a `44`-unit logo tile (`64` on detail views, `27%` corner radius),
  title and description, and a `32`-unit trailing control showing `+` while not
  added and the `16`-unit disclosure chevron once added. Directory pages with a
  creation or setup entry keep a fixed `>= 48`-tall header action row (trailing
  `New`, `Connect`, or `Import` text action aligned to the `16` outer edge)
  reachable across loading, empty, and error states and hidden only on zero
  search matches. Page-level list switches (such as `Connected` / `Discover` or
  `Discover` / `Custom`) use a `48`-unit full-width capsule segment control with
  equal segments and a `2`-unit inset selected pill in `segment-selected`.
- **Status indicators & copyable code snippets:** Status badges pair a small
  status indicator with text (color never acts alone). Inline read-only
  commands or URLs (such as OAuth callback URLs or CLI install commands) render
  on a `FieldFill` surface (`8`-unit corners) in monospace with a trailing copy
  action.
- **Android:**
  - **Content width caps:** `720dp` for Inbox, Workspace Search, tool catalogs
    and details, Settings, and Find messages; `760dp` for conversations and the
    composer; `768dp` for conversation resources and reading artifact previews.
    Detail bodies use `20dp` horizontal insets in one pane and `32dp` in two
    panes.
  - **Directory rows & cards:** Segmented directory rows use `44 × 44dp`
    leading icon/thumbnail tiles (`27%` corners, `20dp` symbol, `12dp` gap to
    title, `16dp` trailing chevron); centered empty-detail guidance uses
    `bodyMedium` `OnSurfaceVariant` with `16dp` padding. Workflow and connector
    directory cards use `CardFill`
    (`20dp` corners, `8dp` apart, no footer rule, end-aligned natural-width
    buttons) with a `32dp` `TonalFill` `+` tile (`8dp` corners) or `16dp`
    chevron.
  - **Buttons, segments & chips:** Secondary buttons use flat borderless
    `TonalFill` with ink labels (keeping Material 3 geometry except overrides
    registered in
    [Foundations](foundations.md#registered-typography-exceptions)). Segment
    controls use a flat `TonalFill` track with no shadow. Trailing `View all`
    and `New` header `TextButton` controls align their label with the `16dp`
    outer edge. Compact page-action buttons use borderless `TonalFill`
    (`44`–`48dp` tall).
  - **Time of day:** Uses the Material 3 time picker, falling back to typed
    fields in small windows or large text.
  - **Detail layout and tabs:** Detail titles use `Title 3` (`20sp` SemiBold);
    section headings and prose use `bodyLarge`. Anchor pinned bottom action bars
    to the page surface with no divider above them and trailing natural-width
    buttons `8dp` apart. Status labels use `bodySmall` `OnSurfaceVariant` with a
    `6dp` dot (`6dp` gap): `Success` green for enabled/online states,
    `QuietMark` for paused workflow automations, and `OnSurfaceVariant` for
    offline computers (never amber); items requiring
    attention use the shared attention label (warning orange `triangle-alert`
    glyph before ink text). Uses Material 3 primary tabs with equal widths and
    an `OnSurface` ink indicator (scrolling horizontally when the widest label
    exceeds its share, capping each tab at viewport width with wrapping, keeping
    the selected tab visible across resizes/font changes, and supporting
    Left/Right wrapping and Home/End keyboard navigation).
- **iOS:**
  - **Readable widths:** `440pt` single-column cap on entry screens, For You,
    Computers, and Share; `760pt` centered transcript column on wide screens.
  - **Buttons & sheet commits:** Secondary buttons use Web's outline treatment
    (`Background` or `card` fill with a `0.5pt` hairline; capsule shape
    concentric with iOS 26 sheet corners in pinned docks; destructive role
    keeps the outline with red label). Compact labels pair `15pt` semibold text
    with a `16pt` glyph (`6pt` gap). Viewing sheets and immediately applied
    settings use a trailing `✕` close button (`Done` for completed or drafted
    sheets, `Save` for explicit commits, `Back` inside navigation stacks).
  - **Segments & add controls:** Segment controls use `segment-track` with a
    soft-shadowed raised `segment-selected` pill; catalog add buttons draw `+`
    in a `32pt` outlined square inside a `44pt` touch target; time selection
    uses the native time picker.

### Catalog cards

Directory catalog cards (used across Connectors, Workflows, and Computers) sit
on the platform card surface (borderless `CardFill` on Android; `Card` with
`0.5pt` `Border` hairline on iOS) at `20`-unit corners (`8`–`10`-unit card gap,
`16` leading / `6` trailing / `12` vertical padding, `12` internal gaps): a
`44`-unit logo tile (`27%` corners, `24`-unit mark or neutral fallback glyph),
a single-line medium title, up to two muted supporting lines (or attention label
when an account needs action), and a trailing `48`-unit slot holding either the
`16`-unit disclosure chevron (once added/connected) or the `32`-unit `+` tile
(`8`-unit corners). On Android the whole card opens the item (highlighting the
active item in two panes with `SecondaryContainer`); on iOS unconnected catalog
cards let tapping `+` start adding directly while tapping the card opens detail.

### Inline text actions

Shared compact text-action style on Android for secondary inline navigation and
expansion triggers (such as turn-summary expansion, navigable trigger sources,
and artifact source-conversation links): transparent at rest with
`OnSurfaceVariant` text and `16dp` icon (`8dp` gap), `12dp` ripple/hover clip,
`2dp` focus outline inset `3dp`, `>= 48 × 48dp` target, extending its visual
bounds `8dp` toward the aligned edge so resting text stays flush with
surrounding prose or bubbles. On iOS, compact inline content actions use a
`36pt` tall × `44pt` wide minimum target with `16pt` `OnSurfaceVariant` glyphs
or text aligned to the surrounding prose edge.

## Switches and single choices

- **Switches:** Use one row-owned toggle target and the
  [checked track and thumb colors](foundations.md#color-exceptions).
- **Single choices:** Single-choice lists mark the active selection with a
  trailing checkmark alone—no radio buttons and no selected row fill. Open
  scrolled to the current choice (or first eligible option) and show a compact
  inline progress indicator in the trailing slot while switching.
- **Android:**
  - Uses Material 3 `Switch` with a themed checked track.
  - **Adaptive single-choice panels:** Uses the shared adaptive panel below
    with a fixed `titleMedium` header (`8dp` below header) and the options on
    one scrolling inset grouped card (`24dp` trailing slot for the checkmark or
    centered `20dp` progress indicator). TalkBack announces each row as a radio
    button. Arrow-key focus movement stays separate from commit on confirm/tap,
    and origin focus restores on close.
- **iOS:**
  - Uses native `Toggle` tinted with amber (`primary-400`) and the native thumb.
  - Short single-choice settings use native menu pickers with `TrailingValue`
    (`gray-700`) value and chevron; longer multi-provider lists (such as models)
    push a grouped list inside the sheet scrolled to the checked item while
    keeping consistent sheet height.

## Menus, panels, and confirmation dialogs

- **Anchored action menus:** Open anchored to the triggering control (keep the
  menu trigger sized to its control rather than stretching across a full row),
  skip disabled entries, and restore context on dismissal.
- **Sheets and adaptive panels:** Host grouped action and detail rows inside
  inset grouped cards on `GroupedBackground` (never bare on the grouped
  ground), place explanations in section notes, keep primary reading or action
  footers pinned whenever vertical space permits (scrolling body and footer
  together when height is constrained), preserve unsaved drafts across
  accidental dismissal where appropriate, and keep active write locks blocking
  dismissal.
- **Confirmation dialogs:** Required whenever an action is destructive,
  irreversible, credit-consuming, discards unsaved work, or hands off an
  unverified package or permission prompt. Clearly state the object and impact,
  and pair Cancel with a red destructive confirmation (`Error` / `destructive`).
- **Android:**
  - **Anchored action menu:** Material 3 `DropdownMenu` (`SurfaceContainer`,
    `14dp` corners, Material menu elevation as a floating layer, no edge, `8dp`
    vertical padding, `244dp` width cap shrinking on narrow windows while
    keeping `>= 12dp` screen margin and `4dp` from anchor). Menu items use
    `>= 48dp` height, `labelLarge`, `12dp` horizontal padding, `20dp` leading
    icon in a `24dp` slot (`12dp` gap), and internal scroll when constrained.
    Arrow keys skip
    disabled entries; Back or Escape returns from a submenu or dismisses the
    menu; Tab dismisses the menu; origin focus restores on dismissal.
  - **Shared adaptive panel:** Adapts automatically by pre-IME window size:
    - _Regular-height phones (`>= 480dp`):_ Material 3 `ModalBottomSheet` on
      `GroupedBackground`, `28dp` top corners, `36dp`-wide `gray-400` drag
      handle (`8dp` above/below, `48dp` touch area) when drag dismissal is
      allowed, `16dp` side and `22dp` bottom padding + system insets, handoff
      from scrolled body to sheet drag, and a `16dp` scroll-edge fade at each
      end hiding overflow (foot only under a compact-height app bar).
    - _Wide regular-height windows:_ Centered dialog (`28dp` corners, `460dp`
      max width, no drag handle, `16dp` side and `22dp` bottom padding).
    - _Compact height (`< 480dp` pre-IME, any width):_ Full-window square-corner
      panel with a small `TopAppBar` (Back, `titleMedium` title, `1dp`
      `OutlineVariant` divider), `16dp` side and `12dp` bottom padding + insets.
    - _One left edge & content rules:_ Cards, fields, and buttons sit `16dp`
      in; titles, section headers, row text, and notes align `32dp` in (Back
      takes that edge on a pushed page; compact-height app bars keep Material's
      title inset). `titleMedium` inline title; keep reading footers pinned
      whenever at least one body line fits above them (tightening vertical gaps
      first), otherwise scroll body and footer together while keeping the app
      bar fixed while at least one `48dp` target fits below it. Reply fork
      composers supply their own outer side insets across all three layouts.
  - **Shared confirmation dialog:** Centered Material 3 dialog
    (`SurfaceContainer`, `28dp` corners, `360dp` max width, `>= 24dp` outer
    margin, `24dp` padding, `headlineSmall` title, `16dp` to scrollable
    `bodyMedium` `OnSurfaceVariant` body, `24dp` to `TextButton` actions with
    `8dp` gap). Below `12em` usable height, tighten to `12dp` outer margin,
    `16dp` padding, `titleLarge` title, `8dp` / `12dp` gaps, and `8dp` button
    side padding with full-dialog scroll if needed.
- **iOS:**
  - **Anchored action menu:** Native UIKit/SwiftUI `Menu` (`20pt` compiled
    Lucide icons) sized to its triggering button.
  - **Sheets:** Native sheets hosting a navigation stack and inset-grouped
    `List` with an opaque grouped presentation background set at the sheet root
    (so partial detents stay opaque with white rows rather than glass with grey
    rows), visible drag indicator, trailing `✕` close button, `.soft` top
    scroll edge / hidden bottom edge, `8pt` top content margin, and a pinned
    bottom action dock with concentric capsule buttons where actions commit.
    Fitted sheets (such as Fork) size vertically to their content and focus the
    editor only after the fitted height settles.
  - **Confirmation dialogs & name alerts:** Destructive confirmations use
    native confirmation dialogs anchored to the triggering button (destructive
    confirm + Cancel); single-field renames and creations use native alerts
    with one text field, Cancel, and a neutral-tinted preferred Save (ink in
    light, mid-gray in dark) disabled while empty or over the length limit.

## Outlined fields, forms, and mixed form sheets

- **Text inputs and validation:** Text fields use `14`-unit control corners,
  `Body` text, readable `OnSurface` input text even in error states, and native
  IME composition, selection, and autofill. Validate on submit or on blur after
  an edit and preserve entered input on failure. In single-field rename panels,
  keyboard `Done` submits the same change as `Save` under the same validation
  and pending state.
- **Android:**
  - **Outlined text and selection fields:** Uses Material 3 `OutlinedTextField`
    with an above-field `bodySmall` label (`4dp` horizontal inset, `4dp` above
    outline; a sole-field dialog title may substitute visually while retaining
    accessibility name). Minimum height is `56dp` single-line and `112dp`
    multiline (`14dp` corners, `FieldFill` surface with no line at rest, `2dp`
    `Primary` frame on focus and `Error` frame on error, `16dp` between field
    groups). Reserve one `bodySmall` supporting-text line (`4dp` below frame,
    `16dp` inset; invisible and skipped by TalkBack when blank) so inline
    validation never jumps nearby controls. Outlined selectors share the same
    frame with a trailing `chevron-down` (or `clock` for the native time
    picker).
  - **Form actions:** Leave `16dp` before the form action group and `8dp`
    between actions. Measure the primary action slot from the longest localized
    label across resting, pending, and verification states so buttons stay
    fixed in place.
- **iOS:**
  - Standalone first-party fields use `52pt` minimum height on `input` fill
    with a `0.5pt` `control-border` hairline that strengthens to `primary` with
    a `10%` `3pt` focus ring when focused (`50%` opacity when disabled).
  - Grouped form sheets use native inset-grouped `Form`/`List` fields and menu
    value pickers, while single-field renames use the native name alert above.

### Mixed form sheets

Host mixed forms (choices plus text inputs or selectors) inside the platform
grouped sheet / shared adaptive panel with consistent group spacing, validating
on submit or blur after an edit and retaining entered input on failure.

- **Android:** Uses `16dp` between field groups in the shared adaptive panel.
  Inline checkboxes and radios use transparent `ListItem` rows (`12dp` corners)
  with a `24dp` **leading** selection control (distinguishing them from
  trailing-mark single-choice panels). Place a polite `bodyMedium` form status
  row `8dp` above the actions (reserving up to two measured lines in a pinned
  footer and scrolling longer messages; scroll footer with fields when height
  is tight).
- **iOS:** Hosts mixed forms and approvals in inset-grouped native sheets with
  leading/native selection controls, section notes for explanations, status
  rows above or inside the grouped sections, and a pinned bottom action dock.

## Read-only detail cards

Key-value detail cards and grouped detail sections (used for read-only
technical diagnostics, quotas, balances, usage summaries, image details,
approval metadata, and recovery facts) pair readable labels with tabular or
monospaced values without repeating decorative icons on individual technical
rows. Wrap or stack values cleanly when horizontal space tightens or text
scales up so values never clip.

- **Android:** Uses `16dp` inner padding, `8dp` row gaps, `bodyLarge` labels in
  `OnSurface`, and end-aligned tabular `bodyLarge` (or monospaced `bodySmall`
  for technical approval metadata) values in `TrailingValue`. Selectable
  approval values use `ApprovalValue`, a deeper shade in light mode that
  stays readable on the selection highlight. Whenever the card is narrower
  than `312dp` or font scale exceeds `1.3×`, stack each value
  start-aligned directly beneath its label. In a panel, use the available width
  inside the panel's side insets.
- **iOS:** Uses inset-grouped detail rows pairing a single-line `Body` label in
  `foreground` with a trailing-aligned `Body` (or monospaced `Footnote`) value
  in `TrailingValue` that wraps vertically across multiple lines with text
  selection enabled.

## Status banners

In-flow status banners communicate non-blocking notices, degraded reads,
truncation warnings, or local problems inside a screen or panel without using
`Error` red fills:

- **Shared anatomy:** `16`-unit corners, optional `16`-unit muted glyph,
  supporting prose (`Footnote` / `Subheadline`), optional inline text actions
  (and optional dismiss `✕`). Keep notices quiet and never tint the banner red.
- **Android:** Borderless flat `TonalFill` card (`12 × 8dp` padding) aligned to
  the content column.
- **iOS:** `0.5pt` hairline card on the page/card surface at `16pt` corners,
  with muted `.status` text or `foreground` `.problem` text and `Footnote`
  SemiBold text actions.
