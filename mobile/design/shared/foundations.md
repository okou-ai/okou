# Foundations

## Sources of values

| Source                            | Responsibility                                                                                                                                                                                                                                       |
| --------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Shared Okou brand & mobile design | Shared mobile page hierarchy and shipped copy across Android and iOS, shared Web color roles, Geist and Geist Mono, Lucide icons, and Okou's signature surfaces ([Android Design System](../../../docs/android/android-design-system.md), [Mobile Design System](../../../docs/ios/mobile-design-system.md)) |
| Platform UI & OS mechanics        | **Android:** Material 3 system chrome themed with Okou tokens, window size classes, insets and IME, nonlinear font scaling, Long Press timing, system pickers, predictive Back, and TalkBack. **iOS:** Apple HIG controls, Liquid Glass, Dynamic Type, safe areas, system pickers, interactive edge-swipe pop, haptics, and VoiceOver. |
| Okou product values               | Explicit dimensions, thresholds, semantic role mappings, contrast floors, and registered exceptions defined in this specification                                                                                                                    |
| Runtime data                      | Confirmed content, permissions, capabilities, versions, progress, quotas, and model multipliers                                                                                                                                                      |

Evaluate platform library defaults when upgrading UI frameworks rather than
duplicating unmodified library constants in feature chapters.

## Typography

Use **Geist** for interface text (with each platform's system font fallback
chain for CJK and missing glyphs) and **Geist Mono** for code (`85%` of Body on
a `1.45` line height in Markdown and code blocks, plus monospaced Body and
Caption roles). Author UI styles using only the four standard weights—Normal
(400), Medium (500), SemiBold (600), and Bold (700)—and avoid ad-hoc sizes,
line heights, or intermediate weights (such as 550 or 650).

### Shared mobile type scale

Both platforms share one 11-step mobile text scale (at default content size, in
`sp` on Android and `pt` on iOS):

| Mobile role | Default size | Weight         | Primary uses                                                                                   |
| ----------- | ------------ | -------------- | ---------------------------------------------------------------------------------------------- |
| Large title | `34`         | SemiBold (600) | Standalone full-screen title when no navigation bar names the screen (reserved)                |
| Title       | `28`         | SemiBold (600) | Full-screen entry and new-chat welcome titles, sign-in and subscription headers, Markdown H1   |
| Title 2     | `22`         | SemiBold (600) | Page headings, For You header, compact dialog/entry/welcome titles, device codes, Markdown H2  |
| Title 3     | `20`         | SemiBold (600) | Headings inside a page over reading text (subject cards, connector detail)                     |
| Headline    | `17`         | SemiBold (600) | App-bar and sheet titles, workspace header, dense row/card headings, Markdown H3–H6, empty/error titles |
| Body        | `17`         | Normal (400)   | Conversation replies, composer and form inputs, list/settings titles, sheet explanations       |
| Callout     | `16`         | Normal (400)   | Controls inside the composer, transcript card titles, quiet text beside body                   |
| Subheadline | `15`         | Normal (400) / Medium (500) | Supporting copy, subtitles, list descriptions (Normal); section headings, buttons, chips, menus (Medium) |
| Footnote    | `13`         | Normal (400)   | Field labels and supporting text, status lines, banners, timestamps, metadata, code headers    |
| Caption     | `12`         | Normal (400)   | App-bar subtitles, reading jump pill, compact labels, short badges                             |
| Caption 2   | `11`         | Normal (400)   | Floor size for numeric badge counts and quote source labels; never used for sentences          |

### Typography composition rules

- **Build a surface on one neighbor set:** A reading surface (chat, sheet, or
  subject card) builds on Body (Title 3 heading, Body copy, Subheadline
  secondary line, Footnote metadata only). A dense surface (list rows, banners,
  compact cards) builds one step down (Headline, Subheadline, Footnote). Use at
  most three sizes on one surface (short Caption labels do not count toward the
  three-size cap).
- **Do not mix sets:** Pick the set by what the surface is for, then take its
  neighbors. A one-line subtitle tagging a heading (such as a connector tagline
  or empty-state sentence) may sit in Subheadline under any heading.
- **Separate nearby lines with weight and color before adding another size:**
  Use SemiBold for headings, Medium for control or row emphasis, Regular for
  body text, primary foreground for the lead line, and muted foreground for the
  secondary line.
- **Keep text readable:** Keep sentences at Footnote (`13`) or larger; Caption
  is for a word or two or one short label line. Because CJK reads denser at the
  same size, prefer Subheadline (`15`) or larger for CJK reading text and keep
  Footnote (`13`) as the smallest sentence.
- **Never shrink text to fit:** Let long text wrap, truncate with a way to see
  the full value, or scroll. Screen readers (TalkBack and VoiceOver) must
  announce complete labels, titles, and statuses even when truncated visually.

### Platform differences (Typography)

- **Android:** Measured in `sp` (text and line height) and `dp` (geometry),
  mapped onto Material 3 typography slots at Geist's `1.3` line height and
  `0sp` tracking (`Title` → `headlineMedium`, `Title 2` → `titleLarge`,
  `Headline` → `titleMedium`, `Body` → `bodyLarge`, `Subheadline` →
  `bodyMedium`, `Subheadline` Medium → `titleSmall` / `labelLarge`, `Footnote`
  → `bodySmall`, `Caption` → `labelMedium`, `Caption 2` → `labelSmall`;
  `Display`, `headlineLarge`, and `headlineSmall` keep Material's sizes).
  Convert `em` responsive thresholds from scaled `16sp` and support up to
  `200%` font scaling.
  - Weight overrides within existing Android Material roles: `headlineSmall`
    Medium (`500`) on Credits balance & KPIs; `headlineMedium` / `titleLarge` /
    `titleMedium` SemiBold (`600`) on Markdown H1 / H2 / H3–H6; `bodyLarge`
    Medium (`500`) for unread Inbox rows and SemiBold (`600`) for detail section
    headings; `bodyMedium` Medium (`500`) on Snackbar copy; `labelLarge` Bold
    (`700`) for matched search characters; `Callout` Medium (`500`) for
    [conversation resource card titles](../features/conversation-cards.md#conversation-resource-cards);
    and SemiBold (`600`) within existing roles for conversation links, Markdown
    table headers, integration/automation names in detail sections, the account
    name being disconnected, and plain preview failure titles.
- **iOS:** Measured in `pt` through Dynamic Type text styles so all ordinary
  copy scales with system accessibility sizes. Fixed point sizes are used only
  for already scaled measurements or constrained artwork.

### Inline references

In [composer text](../features/composer.md#at-sign-mention-suggestions)
and [user messages](../features/conversation.md#structured-feedback-and-inline-references),
inline references stay inline on the surrounding paragraph baseline without
breaking selection or Find, and never trigger network calls or navigation until
tapped.

- **Android (composer and sent messages):** Keep the localized type and name on
  the surrounding baseline in Medium weight, using consistent single-paragraph
  body metrics (`16/24sp` `bodyLarge`) throughout the message editor, send
  transition, and ordinary user bubble (including comments on quotes) so
  inserting or removing a reference never resizes the line (preserving smaller
  roles in compact previews). Center a decorative outlined symbol at `1.125×`
  the actual scaled local font size (`18dp` at default `16sp`) within the
  existing line. At default size leave about `3dp` on each side of the symbol
  and `6dp` on each side of the short `1dp` vertical rule between type and name,
  centered in their respective gaps. Above `1.3×` font scale, use the natural
  width of the enlarged spaces without extra padding so short labels still fit
  with punctuation. Keep a thin space after the name in the editor and before
  following content, omitting it when the reference ends a paragraph in a sent
  message so it cannot wrap onto an empty colored line (all spacing is visual
  only). Draw a rounded accent wash behind the occupied text on each line
  (`PrimaryContainer` with `OnPrimaryContainer` for the symbol, type, and name)
  with no outer stroke—at default size a `21dp` band within the `24dp` line and
  `4dp` corners, scaling with text while keeping space between lines clear and
  drawing native selection above it. Decorations never increase line height or
  add an accessibility stop. Move short references to a fresh line together when
  possible; start a leading reference on the first line even at `200%`; keep the
  type with the start of a longer name while letting the full name or path wrap;
  allow a break after the reference; announce type and name once; and keep copy,
  selection, and Find free of decorative marks. In a sent message or note, taps
  open addresses and available chats, projects, artifacts, and computers by
  their bound identity.
- **iOS:** Composer drafts render rounded `muted`-fill inline pills (`6pt`
  thumbnail radius) containing a muted icon (`message-circle`, `monitor`,
  `folder`, `file`, `terminal`, or `package`) and title only (no localized type
  label or vertical rule), preserving saved Chrome profiles joined by `" · "`
  and rendering workspace files/folders by path without a leading `@`. Sent user
  messages and quote notes render iconless Medium-weight text over a `muted`
  fill (no icon, localized type label, or vertical rule; prefixing workspace
  files and computers with `@` and skills with `/`, without Chrome profiles in
  sent messages), where taps open `http`/`https` links, chats, and projects by
  their bound identity while displaying other saved snapshots inline.

### Registered typography exceptions

| Surface                                                                                                                                                              | Override and rationale                                                                                                                                                                                              |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Saved workflow recaps](../features/conversation-cards.md#workflow-recaps)                                                                      | Step titles use `bodyMedium` Medium (`500`) to separate them from descriptions. Use `labelMedium` for summary, connector, and output labels.                                                                        |
| [Status and Chats widget header](../features/home-screen.md#status-and-chats-widget) (Android)                                                  | `14sp` Bold busy summary and `12sp` muted clock time inside the compact single-line home-screen widget header.                                                                                                      |
| [Workspace avatar monogram](../features/workspace.md#workspace-identity-and-switching)                                                          | `SemiBold` (`600`), `0` tracking, sized at `44%` of diameter for wide glyphs and `50%` otherwise.                                                                                                                   |
| [Custom connector](../features/custom-connectors.md#catalog-and-detail-presentation) & [credit member](../features/credits.md#member-balances) monograms | `Medium` (`500`), `0` tracking, sized at `45%` of circle diameter with a `10`-unit floor and matching line height. The decorative initial stays centered at all font scales. The surrounding row announces the name. |
| [Markdown `<sup>`, `<sub>` and footnote references](../features/conversation-content.md#markdown-formatting)                                      | `75%` of surrounding text size with raised or lowered baseline.                                                                                                                                                     |
| [Inline references](#inline-references)                                                                                                                              | Use `16/24sp` (`bodyLarge` on Android) for the entire editable or sent user paragraph to fit the `21`-unit band and leave clear space between lines, with `0` tracking.                                             |

## Spacing, shape, and accessibility

- **Spacing scale (shared across `dp` on Android and `pt` on iOS):** Hairline
  `0.5`; compact gaps `1`, `2`, `3`, `4`, `6`, `8`, and `10`; content and
  section spacing `12`, `16`, `20`, `24`, `32`, `40`, and `48`.
- **Corner radii (shared):** Inline code `4`; thumbnails `6`; code cards and
  Markdown tables `8`; controls (text fields, menus, buttons) `14`; chat bubbles
  and transcript, action, and resource cards `16`; general cards and Snackbar
  cards `20`; inset grouped cards `26` (`26dp` on Android, native inset-grouped
  on iOS); open composer, sheets, adaptive panels, and confirmation dialogs
  `28`. Search fields, filter chips, floating controls, and the one-line
  composer are full capsules/circles.
- **Shared control dimensions:** Large form control `52`, sidebar/chat row
  `48`, status column `22`, grouped-row leading slot `28`, filter chip `36`,
  segment track `48`, catalog logo tiles `44` / `64` (`32` add control), unread
  dot `8`, transcript media tile `200 × 180`, result card width cap `400` with
  `16:9` cover, readable single-column width `440`, reply action pitch `32`,
  empty-state mark circle `52` and text width cap `300`.
- **Row-owned selection & focus:** When a selection control belongs to a row,
  the entire row is one touch and accessibility target exposing one selection
  state. Communicate state with text, shape, or weight in addition to color.
  Place keyboard focus inside open overlays and restore it to the trigger (or a
  surviving peer) on dismissal.

### Platform differences (Spacing, shape, and accessibility)

- **Android:**
  - Minimum standalone interactive touch target `48 × 48dp` with icon centered.
  - One-line composer height `48dp`; grouped list row height `56dp`; compact
    page inset `16dp` (`24dp` at `>= 600dp`).
  - Independent keyboard focus outlines use `2dp` in the surface's main text
    color (`OnSurface` on neutral surfaces and Snackbars; ink foreground inside
    filled amber controls).
  - _Registered touch-target exceptions (Android):_
    - The inline [reply action bar](../features/conversation.md#reply-actions)
      uses a `32dp` horizontal pitch while preserving `48dp` vertical
      touch-target expansion.
    - The compact unified [Status and Chats widget](../features/home-screen.md#status-and-chats-widget)
      uses a `36dp` minimum row height (growing with font scale) on full-width
      list rows and a `48 × 36dp` compact header `New chat` pill so 3–4 rows
      remain scannable in `4×2` widgets.
- **iOS:**
  - Minimum standalone interactive touch target `44 × 44pt`; inline content
    actions `36pt` tall × `44pt` wide.
  - One-line composer height `44pt`; grouped list row height `52pt`; screen
    page inset `24pt`.
  - Subtle floating elevation (`8%` black, radius `16`, y `6`) only on floating
    suggestion panels over the transcript and selected segment lift (`8%`
    black, radius `1.5`, y `1`); zero shadows on in-flow content.

## Theme and color

Web owns the canonical `--color-*` palette and `sidebar-border` definitions,
synced into independent sRGB light and dark tokens on both Android and iOS.
Both mobile clients share the same default product look: a pure white page
canvas in light mode (dark surface in dark mode), warm `gray-50` sidebar
chrome, neutral copy and controls, and amber fills for primary commitments.
Android also uses the workspace accent for interactive states and text buttons.

- **Contrast floors:** Verify actual composited contrast in light, dark,
  selected, and pressed states—at least **4.5:1** for body and enabled action
  text, and at least **3:1** for functional icons, static status marks,
  independent focus outlines, active loading segments, and switch tracks/thumbs.
- **Shared semantic roles:**
  - **Page & sidebar grounds:** Pure `Background` / `Surface` under content and
    edge fades; warm `Sidebar` ground for the chat list/sidebar; neutral
    `GroupedBackground` (`#F2F2F7` light, `#000000` dark) under white /
    `#1C1C1E` `GroupedRow` cards in Settings and grouped sheets (with
    `GroupedSelected` for selected filter chips on grouped grounds, and
    `nested-fill` for quiet nested capsules, progress tracks, and detail strips
    on cards).
  - **Default theme actions:** `PrimaryAction` amber with `OnPrimaryAction`
    ink is used for filled commits (Send, primary buttons, sign-in `Continue`,
    voice hold), circular photo/message selection marks,
    Android's built-in Okou composer model mark, iOS standalone sign-in field
    focus borders/rings, the For You corner brush texture and sending-option
    progress bar, the registered active Find match highlight in
    text/Markdown/code previews, and iOS Remote Computers/Sessions active
    highlights (see [Color exceptions](#color-exceptions)). Keep ink on amber
    and use a darker accent for text on light surfaces.
  - **Running & unread:** `Running` (`sky-600`, `#0084D1` in both appearances)
    for working spinners, unread dots, and Project badges. Conversation
    activity uses the filled, textured multi-palette four-petal Okou thinking
    mark with sheen.
  - **Quiet, placeholder & trailing values:** `QuietMark` (`gray-500`) for
    auxiliary Inbox status glyphs, trailing marks, and Project fold chevrons
    (intentionally under `3:1`, so visible text or accessibility semantics
    always name the state); `Placeholder` (`gray-600`) for input placeholders
    and prompt capsules; `TrailingValue` (`gray-700`) for grouped-row current
    values and disclosure chevrons.
  - **Interrupt & Error / Destructive:** Coral `Interrupt` fill with a white
    square for stopping active work (resumable). `Error` / destructive red for
    actionable account or authorization errors, field or upload failures,
    unavailable originals, confirmed email delivery failures (`Bounced`),
    system incompatibility, installation errors, write rejections on action
    cards, imminent reset-credit expiration (`<= 24` hours), and auto-recharge
    paused after consecutive payment failures. Run failures and temporary read,
    connection, or check failures use ordinary neutral surfaces and muted text.
  - **Swipe actions & media overlays:** Swipe actions use white glyphs on
    `SwipeNeutral` (`brand-dark-gray`) for archive/move, `SwipeReadState`
    (`Running` sky) for read/unread, and `SwipeDestructive` (system red) for
    Delete. Media overlays use fixed light/dark-independent white foreground and
    black scrim because raw Web white/black tokens invert with the theme; played
    voice-clip bars use the shared purple `VoiceProgress` role over muted
    remaining bars.
  - **Instant theme switching:** Switching between light and dark updates every
    surface together; animated colors resolve both endpoints from the active
    theme rather than animating across appearances.

### Platform differences (Theme and color)

- **Android:**
  - Uses **opaque, borderless, flat tonal surfaces** with no blur and no
    control shadows (`FloatingControl`, `ComposerFill`, `CardFill`,
    `TonalFill`, `FieldFill`); only floating layers (menus, sheets, dialogs)
    take Material elevation. Floating controls keep at least `1.09:1` contrast
    against the page, sidebar and grouped ground in every theme.
  - Uses `Outline` (`gray-600`, keeping `3:1` contrast on the page) only where
    a boundary is essential to recognize control state or focus (checkboxes,
    off-state switches, latched terminal modifier keys),
    and `OutlineVariant` (Web `border`) for `0.5dp` decorative hairlines on
    dividers, tables, picture frames, and timelines.
  - All eight workspace palettes follow Web in light and dark mode. Switching
    palettes updates the page, sidebar, neutral ramp, selection layers,
    interactive accents and filled actions together. Keep grouped grounds and
    native status colors.
    Only `System` follows the device's light or dark setting. System bars and
    text selection menus match their current page, sheet or dialog. On Android,
    secondary clicks open the themed action menu at the pointer. Keep the
    native floating toolbar for touch and for selections with Android smart
    actions. Changing appearance keeps open editors and their drafts in place.
  - Use Web `brand-text` as `Primary` for focused field labels and borders,
    checked form boxes, selected radios, search carets and linear progress.
    Use `OnPrimary` (page color) for the check. Text buttons use this accent
    or its stronger `brand-text-hover` shade when the pressed label needs
    more contrast on a dialog. Keep body text, tonal buttons, navigation and
    standalone keyboard outlines neutral. Keep loading spinners muted.
  - Use `Primary` handles and a fixed, opaque workspace highlight for text
    selection. Derive the highlight from `Primary` at Oklab lightness `0.92`
    in light mode and `0.33` in dark mode. Keep it distinct from page, bubble,
    row and field backgrounds. Body text, links, quotes, secondary text and
    inline references keep their colors throughout selection and need at
    least `4.5:1` contrast against the highlight. In light mode, approval
    values and status messages use deeper shades even at rest so they read
    on both the white row and the highlight. Keep the original icon colors.
  - For filled actions, use the Web foreground for glyphs. To keep text at
    `4.5:1`, use black labels on Golden Hour in both modes and on Berry Blush
    and Blue Horizon in dark mode. In light Golden Hour, use the press ripple
    over the resting fill to preserve label contrast. Use the Web foreground
    for the ripple except on dark Blue Horizon, where it needs the black label
    color to keep the arrow at `3:1`. Draw share selection marks above the row ripple.
  - Clerk shares one color between text actions and button fills. Use Web
    `brand-text` with `background` labels in its account and fallback sign-in views.
  - Snackbars use a flat `FloatingControl` card with `OnSurface` text and an
    `OnSurface` action (no inverse Material roles).
- **iOS:**
  - Uses native **Liquid Glass** for `44pt` circular/capsule bar controls and
    interactive bars. Over strongly colored scenes, glass controls carry an
    `85%` veil of the page background and prompts switch from placeholder grey
    to vibrant secondary text so contrast holds over imagery.
  - Uses the system `.soft` top scroll-edge progressive blur (bottom edge
    hidden) and `0.5pt` hairline borders on general cards and resting inputs;
    grouped sheets present with an opaque system grouped ground from their root
    so partial detents stay opaque with white rows.
  - Uses neutral ink for text actions, focus, carets, selection controls, tab
    indicators, uploads and progress unless a color exception applies.
  - Follows the default Okou product palette and the local `Appearance` setting
    (`System` by default, `Light`, or `Dark`; optional workspace color palettes
    are not currently synced to iOS).

### Color exceptions

This table is the single registry for intentional Okou color overrides (entries
written with Material 3 role names specify the Android treatment, with iOS
equivalents noted where both platforms override defaults; any unlisted control
uses its platform default mapping). Amber and ink on filled actions describe
Default. Android uses the selected theme’s action fill, glyph and readable
label colors for those controls and the active Find highlight.

| Control                                                                                                                                                                                                                                                  | Treatment and scope                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Confirm delete or disconnect                                                                                                                                                                                                                             | Enabled destructive action uses `Error` / destructive red; disabled uses platform default.                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Manage chat](../features/inbox.md#manage-chat)                                                                                                                                                                                     | Quick action icons use `OnSurface` on `SurfaceContainerHigh` with `OnSurface` labels. Use `Error` for the enabled delete row's icon and label.                                                                                                                                                                                                                                                                                                                                                                                                   |
| [Saved workflow recap labels](../features/conversation-cards.md#workflow-recaps)                                                                                                                                                    | Read-only connector tags use `OnSurfaceVariant` on `state-hover`; output tags use `OnSurface` text and check marks on `state-selected`.                                                                                                                                                                                                                                                                                                                                                                                                          |
| [Queue count](../features/composer.md#queue-and-stop)                                                                                                                                                                               | `OnSurface` (neutral ink) container with `Surface` numeral so the badge stays neutral across all workspace palettes.                                                                                                                                                                                                                                                                                                                                                                                                                             |
| [Send](../features/composer.md#send-and-queue), [voice-hold reveal](../features/composer.md#voice-input), and primary commits                                                                                                      | `PrimaryAction` amber fill with `OnPrimaryAction` ink glyph or label; keyboard focus outline uses the ink foreground.                                                                                                                                                                                                                                                                                                                                                                                                                            |
| Switches                                                                                                                                                                                                                                                 | Web `primary-400` checked track with a white thumb. Keep a faded track when disabled. Some fills fall below `3:1` against white, so thumb position, size and the off-state outline also convey state.                                                                                                                                                                                                                                                                                                                              |
| [Stop](../features/composer.md#queue-and-stop)                                                                                                                                                                                      | Solid `Interrupt` coral circle with a white `16`-unit square glyph inside the platform minimum target (`48dp` Android / `44pt` iOS).                                                                                                                                                                                                                                                                                                                                                                                                             |
| Floating controls ([Inbox header and bottom bar](../features/inbox.md#home-toolbar), [conversation app bar](../features/conversation.md#transcript-and-app-bar))                                               | Android: flat `FloatingControl` circle or capsule, no edge or shadow, `OnSurface` glyph; `New Message` capsule uses `Placeholder`. iOS: clear Liquid Glass `44pt` circle or capsule (veiled `85%` over colored scenes).                                                                                                                                                                                                                                                                                                                          |
| [Inbox rows](../features/inbox.md#chat-and-project-rows) and [For You entry](../features/for-you.md#inbox-entry)                                                                                               | Status glyphs, trailing marks, and the Project fold chevron use `QuietMark`; the unread dot and Project badges use `Running`. Marks stay `QuietMark` when selected and dim to the row's disabled content color only on disabled Android rows.                                                                                                                                                                                                                                                                                                      |
| [Inbox row swipes](../features/inbox.md#row-gestures-and-menu)                                                                                                                                                                      | Read/unread on `SwipeReadState` (sky); archive/restore and Project `New chat` on `SwipeNeutral` (brand dark gray); Delete on `SwipeDestructive` (system red); white glyph only.                                                                                                                                                                                                                                                                                                                                                                  |
| [Filter chips](components.md#search-bars-and-filters)                                                                                                                                                                                                    | Android: borderless `CardFill` capsule with an `OnSurfaceVariant` label, stepping to `gray-300` with `OnSurface` when selected (`GroupedRow` → `GroupedSelected` on `GroupedBackground`). iOS: `gray-50` capsule with a `gray-400` hairline, stepping to `state-selected` with `OnSurface`.                                                                                                                                                                                                                                                      |
| [Loading skeletons](state-and-feedback.md#skeleton-and-progress-geometry)                                                                                                                                                                                | Web `skeleton` grey under the shared shimmer band of the page's `Background`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| [Inline choices in mixed forms](components.md#mixed-form-sheets)                                                                                                                                                                                         | Transparent resting, selected, and disabled `ListItem` containers on the shared panel surface; leading native check/radio marks convey state.                                                                                                                                                                                                                                                                                                                                                                                                    |
| [Composer frame](../features/composer.md#input-layout)                                                                                                                                                                              | Android: `ComposerFill` surface (capsule at one line, `28dp` corners open) with no edge, shadow, or amber ring. iOS: Liquid Glass (`44pt` capsule at one line, `28pt` corners open).                                                                                                                                                                                                                                                                                                                                                                   |
| [Return to latest pill](../features/conversation.md#reading-jump)                                                                                                                                                                   | Flat floating surface on Android (Liquid Glass on iOS); its tone separates the pill from transcript content.                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| [Active secondary-filter button](components.md#search-bars-and-filters)                                                                                                                                                                                  | Trailing `list-filter` `IconButton` uses `SecondaryContainer` and `OnSecondaryContainer` when a non-default secondary filter is active.                                                                                                                                                                                                                                                                                                                                                                                                          |
| [Settings group cards](../features/settings.md#settings-layout)                                                                                                                                                                     | Borderless, shadowless `GroupedRow` cards (white in light, `#1C1C1E` in dark) at `26dp` corners (Android) or native inset-grouped rows (iOS) on the neutral `GroupedBackground` page ground.                                                                                                                                                                                                                                                                                                                                                     |
| [Segmented list rows](components.md#list-rows-and-segmented-lists)                                                                                                                                                                                       | Resting and disabled `SegmentedListItem` rows and loading skeletons use `GroupedRow`; selected rows use `SecondaryContainer` / `OnSecondaryContainer`.                                                                                                                                                                                                                                                                                                                                                                                           |
| Other selected and current rows                                                                                                                                                                                                                          | Current two-pane chat row and selected composer candidates use translucent `state-selected` with ordinary foreground colors on both Android and iOS (`8%` hover layer when enabled on Android).                                                                                                                                                                                                                                                                                                                                                  |
| [Inline references](#inline-references)                                                                                                                                                                                                                  | Keep the `PrimaryContainer` and `OnPrimaryContainer` pair in editors, notes, bubbles, and Find results. Use `32%` `Primary` for the internal separator. Use the shared Android text selection colors over `PrimaryContainer`.                                                                                                                                                                                                                                                                                                                    |
| [Options preview template variables](../features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                            | `TertiaryContainer` highlight with `OnTertiaryContainer` Medium-weight text span on `FieldFill`.                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| [Confirmed Options selection](../features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                                   | Decorative `16dp` `OnSurfaceVariant` check distinguishes the submitted choice from the preview; its label stays `bodyMedium` in `OnSurfaceVariant`.                                                                                                                                                                                                                                                                                                                                                                                              |
| [Selected conversation share messages](../features/sharing.md#conversation-sharing)                                                                                                                                                 | Selected message row uses `state-selected` with ordinary message foreground colors and a `PrimaryAction` amber circular selection mark with an `OnPrimaryAction` ink check.                                                                                                                                                                                                                                                                                                                                                                   |
| [Model account headers](../features/models.md#subscriptions-and-limits)                                                                                                                                                             | Active and standby headers share the account's `GroupedRow` card with its details; selection is shown solely by the trailing check (swapping to a `20dp` `OnSurfaceVariant` spinner while switching).                                                                                                                                                                                                                                                                                                                                          |
| [Model account reset expiration](../features/models.md#subscriptions-and-limits)                                                                                                                                                    | `Error` Medium (`500`) text on `GroupedRow` when `<= 24` hours remain; `OnSurfaceVariant` regular beyond 24 hours.                                                                                                                                                                                                                                                                                                                                                                                                                               |
| [New Chat and For You `Send to` chip](../features/for-you.md#directions-and-send-outcomes)                                                                                                                                          | Selected `InputChip` uses `FloatingControl` with an `OnSurface` label and `OnSurfaceVariant` icons, retaining those colors when read-only throughout editing and submission.                                                                                                                                                                                                                                                                                                                                                                     |
| [For You corner brush texture](../features/for-you.md#detail-deck-and-dock)                                                                                                                                                           | Decorative line-brush artwork in the four corners of the For You ground tints with `PrimaryAction` amber at `12%` in light mode and `8%` in dark mode on both Android and iOS, masked away before the card.                                                                                                                                                                                                                                                                                                                                        |
| [For You sending-option progress bar](../features/for-you.md#detail-deck-and-dock)                                                                                                                                                  | `2`-unit progress line along a sending direction button's foot uses `PrimaryAction` amber on both Android and iOS while sending (control border color otherwise).                                                                                                                                                                                                                                                                                                                                                                                |
| [Remote Computers & Sessions highlights (iOS)](../features/remote-sessions.md#remote-desktop)                                                                                                                                       | Current iOS divergence: `PrimaryAction` amber tints the Interactive Mini Map viewport frame, inline `Live usage` progress meters, Control Center window/selected-display/zoom controls, active pointer toggle, and armed/locked modifier indicators and `"Locked"` / `"Next key"` release labels.                                                                                                                                                                                                                                                 |
| [App update preparing/downloading action](../platform/android/app-updates.md#action-and-progress-appearance)                                                                                                                                | Button frame uses the `FloatingControl` fill with an `OnSurface` label plus a `2dp` bottom `Running` bar on `SecondaryContainer` once byte progress is known.                                                                                                                                                                                                                                                                                                                                                                                    |
| [Workflow command badge](../features/workflows.md#catalog-and-detail)                                                                                                                                                               | Read-only command label uses `OnSurface` text on `SurfaceContainerHigh`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| [Video play badge](../features/media-viewers.md#video-and-audio-playback)                                                                                                                                                           | Circular `55%` fixed black media-scrim badge over posters/thumbnails with a fixed white `circle-play` glyph.                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| [Animated image badge](../features/conversation-content.md#inline-images-and-video)                                                                                                                                                 | Compact `4dp`-corner `GIF` pill over static animated-image previews (`labelSmall`) uses `92%` `SecondaryContainer` with `OnSecondaryContainer` text.                                                                                                                                                                                                                                                                                                                                                                                             |
| [Media playback speed button](../features/media-viewers.md#video-and-audio-playback)                                                                                                                                                | Playback speed `TextButton` in the shared media control bar uses `OnSurfaceVariant` at `1x` to match the elapsed/total time readout instead of `Primary`, and SemiBold `OnSurface` when another speed is active.                                                                                                                                                                                                                                                                                                                                 |
| [Reply action bar controls](../features/conversation.md#reply-actions)                                                                                                                                                              | Extra-small icons and Credit usage use `Placeholder` (`gray-600`) at rest. Checked rating toggles use an `OnSecondaryContainer` icon on a `SecondaryContainer` circle. Keep both icon colors during navigation and rating reads. Use disabled icon colors while saving or after a failed read.                                                                                                                                                                                                                                                    |
| [Model usage chart series](../features/models.md#model-usage), [Credit balance & usage segments](../features/credits.md#credit-balance), & [Custom connector / member monograms](../features/custom-connectors.md#catalog-and-detail-presentation) | Shared 12-color categorical palette (`>= 3:1` against light/dark neutral and selected surfaces across all 8 palettes): light `#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`; dark `#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8`. Monograms pair light swatches with `#FFFFFF` ink and dark swatches with the active theme `Surface` color (`>= 4.5:1` across all 16 schemes). |
| [Diff and patch lines](../features/document-viewers.md#diff-and-patch-files)                                                                                                                                                        | Preserve conventional edit meaning across palettes with `OnSurface` text on addition `#D9F1DF` / `#173C2A` and deletion `#FBE0DE` / `#512828` backgrounds (light / dark). File headers use `state-pressed` and hunk headers use `state-selected`. The selected header keeps its band with a `3dp` `OnSurfaceVariant` start rule.                                                                                                                                                                                                                      |
| [Text, Markdown, JSON, & code Find highlights](../features/artifacts.md#find-and-filter-in-previews)                                                                                                                                                 | Non-active matches use `SecondaryContainer` / `OnSecondaryContainer`; the active match uses amber `PrimaryAction` with ink `OnPrimaryAction` (overriding syntax colors at `>= 4.5:1` contrast).                                                                                                                                                                                                                                                                                                                                                   |
| [PDF search highlights](../features/artifacts.md#find-and-filter-in-previews)                                                                                                                                                       | Fixed white-paper-safe multiply tints in both light and dark themes (because PDF pages render on white paper): `#99FFEB3B` for non-active matches and `#CCFF9800` for the active match (`>= 11:1` contrast against black PDF text).                                                                                                                                                                                                                                                                                                               |

Sign-in SDK fallback screens inherit theme roles through the sign-in SDK
integration; see [Workspace](../features/workspace.md#sign-in).

## Icons

Use [Lucide](https://lucide.dev) `1.49.0`, the icon set shared across Web,
Android, and iOS: 24-unit paths with a `2`-unit stroke and round caps and
joins, compiled at a `20`-unit intrinsic size, tinted by the component, and
auto-mirrored for directional navigation. For each platform's generation
pipeline, pinning, and license handling, see
[Android Iconography](../../../docs/android/android-design-system.md#iconography)
and [iOS Iconography](../../../docs/ios/mobile-design-system.md#iconography).

- **Standard sizes (`dp` on Android / `pt` on iOS):** Toolbar, floating
  control, labeled row, system menu, and status-column glyphs `20`; supporting
  inline, reference, disclosure chevron (`chevron-right`), and accessory glyphs
  `16`; badge and working spinner `14` (folded Project running badge `10`);
  feature artwork / empty-state glyph `24`, media overlay `32`, file preview
  `48`; partner logos `24` (list/card) / `36` (detail). On Android, menu
  leading icons and the selected check sit in a `24dp` slot, and expand arrows
  (`chevron-down`) are `24dp` on outlined selectors, `18dp` inside buttons and
  `InputChip` controls, `16dp` on compact inline text actions, and `20dp` on
  Inbox Project fold rows.
- **Monochrome vendor brand marks:** `OpenAI`, `Anthropic`, `Google Gemini`,
  `ByteDance`, `Recraft`, `Qwen`, and `FLUX` follow single-color content tinting
  with decorative semantics—`18` inside composer toolbars (visually balanced
  against stroked icons), `16dp` on Android / `20pt` on iOS in Model list
  provider section headers, and `20` beside Subscriptions headings. Built-in
  `Okou` renders at `20dp` tinted `PrimaryAction` amber in Android's composer
  toolbar (and `18pt` monochrome in iOS's composer toolbar).
- **Accessibility:** Standalone icons carry localized action names; decorative
  icons inherit visible text or parent semantics. Keep glyph size and touch
  target size separate—never enlarge a glyph to reach a minimum touch target.
- **Ownership:** The table below standardizes symbols reused across three or
  more surfaces. Feature-specific symbols are defined once in their owning
  `features/` chapter.

### Platform differences (Icons)

- **Android:** Overflow menus use vertical `ellipsis-vertical` (`⋮`) and
  navigation back uses `arrow-left`. Row leading icons and the Inbox status
  column scale with body text up to `1.6×` while toolbar glyphs, trailing
  chevrons, and control badges keep fixed size. Drawables emit canonical
  unscaled Lucide paths.
- **iOS:** Overflow menus use horizontal `ellipsis` (`…`) and the native
  navigation back button uses Lucide `chevron-left` as its back indicator glyph
  (keeping native back behavior and chrome). Toolbar glyphs cap Dynamic Type
  scaling at XXXL while body
  and menu labels scale without cap. The icon manifest owns per-glyph optical
  calibration (for example, outline `pencil` scaled at `0.8×` with inverse
  stroke compensation to match native line weight).

### Core cross-app symbols

| Use                                               | Lucide                                                                                                                      |
| ------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Navigation, direction, disclosure, and stepping   | `arrow-left`, `arrow-right`, `arrow-up`, `arrow-down`, `chevron-left`, `chevron-right`, `chevron-up`, `chevron-down`        |
| Toolbar, menus, search, and filtering             | `search`, `list-filter`, `settings`, `ellipsis-vertical` (Android `⋮`), `ellipsis` (iOS `…`), `x`, `plus`                   |
| Creation, editing, sharing, copying, and deletion | `square-pen`, `pencil`, `copy`, `share-2`, `trash-2`, `arrow-up-right`, `info`, `eye`, `eye-off`                            |
| Fullscreen, media, and notifications              | `maximize-2`, `minimize-2`, `play`, `pause`, `volume-2`, `volume-x`, `mic`, `bell`, `bell-off`                              |
| Workspace hubs and common objects                 | `message-circle`, `message-square`, `folder`, `folder-open`, `workflow`, `puzzle`, `monitor`, `users`, `file-text`          |
| Status and outcomes                               | `check`, `circle-check`, `clock`, `circle-alert`, `ban`                                                                     |

### Launcher icon

Use the Okou mark in `#FFA500` on `#FAF5F3`:

- **Android:** Standard `108 × 108dp` adaptive icon (`54 × 53.8dp` mark
  centered inside the `66 × 66dp` safe zone) with a dedicated monochrome layer
  on Android 13+. Let the launcher own masks and icon motion; verify circle,
  squircle, rounded square, square, and themed monochrome rendering.
- **iOS:** Approved app-icon asset catalog set for light, dark, and tinted
  home-screen appearances.
