# Foundations

## Sources of values

| Source                            | Responsibility                                                                                                                                                                                                                                       |
| --------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Shared Okou brand & mobile design | Shared mobile page hierarchy and shipped copy across iOS and Android, shared Web color roles, Geist and Geist Mono, Lucide icons, and Okou's signature surfaces ([Mobile Design System](../../../docs/ios/mobile-design-system.md), [Android Design System](../../../docs/android/android-design-system.md)) |
| Platform UI & OS mechanics        | **iOS:** Apple HIG controls, Liquid Glass, Dynamic Type, safe areas, system pickers, interactive edge-swipe pop, haptics, and VoiceOver. **Android:** Material 3 system chrome themed with Okou tokens, window size classes, insets and IME, nonlinear font scaling, Long Press timing, system pickers, predictive Back, and TalkBack. |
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
`pt` on iOS and `sp` on Android):

| Mobile role | Default size | Weight         | Primary uses                                                                                   |
| ----------- | ------------ | -------------- | ---------------------------------------------------------------------------------------------- |
| Large title | `34`         | SemiBold (600) | Standalone full-screen title when no navigation bar names the screen (reserved)                |
| Title       | `28`         | SemiBold (600) | Full-screen entry and new-chat welcome titles, sign-in and subscription headers                |
| Title 2     | `22`         | SemiBold (600) | Page headings, For You header, compact dialog/entry/welcome titles, device codes, Markdown H1  |
| Title 3     | `20`         | SemiBold (600) | Headings inside a page over reading text (subject cards, connector detail)                     |
| Headline    | `17`         | SemiBold (600) | App-bar and sheet titles, workspace header, dense row/card headings, Markdown H2–H6, empty/error titles |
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
  the full value, or scroll. Screen readers (VoiceOver and TalkBack) must
  announce complete labels, titles, and statuses even when truncated visually.

### Platform differences (Typography)

- **iOS:** Measured in `pt` through Dynamic Type text styles so all ordinary
  copy scales with system accessibility sizes. Fixed point sizes are used only
  for already scaled measurements or constrained artwork.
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
    Medium (`500`) on Credits balance & KPIs; `titleLarge` / `titleMedium` Bold
    (`700`) on Markdown H1 / H2–H6; `bodyLarge` Medium (`500`) for unread Inbox
    rows and SemiBold (`600`) for detail section headings; `bodyMedium` Medium
    (`500`) on Snackbar copy; `labelLarge` Bold (`700`) for matched search
    characters; SemiBold (`600`) within existing roles for the Okou reply
    header name,
    [conversation resource card titles](../../../android/design/features/conversation-cards.md#conversation-resource-cards),
    conversation links, Markdown table headers, integration/automation names in
    detail sections, the account name being disconnected, and plain preview
    failure titles.

### Inline references

In [composer text](../../../android/design/features/composer.md#at-sign-mention-suggestions)
and [user messages](../../../android/design/features/conversation.md#structured-feedback-and-inline-references),
keep the localized type and name on the surrounding baseline in Medium weight.
Use consistent single-paragraph body metrics (`16/24sp` on Android `bodyLarge`)
throughout the message editor, send transition, and ordinary user bubble
(including comments on quotes) so inserting or removing a reference never
resizes the line. Preserve smaller roles in compact previews.

Center a decorative outlined symbol at `1.125×` the actual scaled local font
size (`18dp` at default `16sp`) within the existing line. At default size leave
about `3` units on each side of the symbol and `6` units on each side of the
short `1`-unit vertical rule between type and name, centered in their
respective gaps. Above `1.3×` font scale, use the natural width of the enlarged
spaces without extra padding so short labels still fit with punctuation. Keep a
thin space after the name. On Android, omit this space when the reference
ends a paragraph in a sent message so it cannot wrap onto an empty colored
line. Keep it in the editor and before following content. All spacing is
visual only.

Draw a rounded accent wash behind the occupied text on each line (on Android,
the workspace's Material 3 `PrimaryContainer` with `OnPrimaryContainer` for the
symbol, type, and name) with no outer stroke—at default size a `21`-unit band
within the `24`-unit line and `4`-unit corners, scaling with text while keeping
space between lines clear and drawing native selection above it. Decorations
never increase line height or add an accessibility stop. In a sent message or
note, taps open addresses and available chats, projects, artifacts, and
computers by their bound identity.

Move short references to a fresh line together when possible. A reference at
the start of a paragraph starts on its first line, even at `200%`. Keep the
type with the start of a longer name and let the full name or path wrap. Allow
a break after the reference so following prose can wrap with its punctuation.
Announce type and name once. Keep copy, selection, and Find free of decorative
marks.

### Registered typography exceptions

| Surface                                                                                                                                                              | Override and rationale                                                                                                                                                                                              |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Saved workflow recaps](../../../android/design/features/conversation-cards.md#workflow-recaps)                                                                      | Step titles use `bodyMedium` SemiBold (`600`) to separate them from descriptions. Use `labelMedium` for summary and output labels and `bodySmall` for compact step labels.                                          |
| [Status and Chats widget header](../../../android/design/features/home-screen.md#status-and-chats-widget) (Android)                                                  | `14sp` Bold busy summary and `12sp` muted clock time inside the compact single-line home-screen widget header.                                                                                                      |
| [Workspace avatar monogram](../../../android/design/features/workspace.md#workspace-identity-and-switching)                                                          | `SemiBold` (`600`), `0` tracking, sized at `44%` of diameter for wide glyphs and `50%` otherwise.                                                                                                                   |
| [Custom connector](../../../android/design/features/custom-connectors.md#catalog-and-detail-presentation) & [credit member](../../../android/design/features/credits.md#member-balances) monograms | `Medium` (`500`), `0` tracking, sized at `45%` of circle diameter with a `10`-unit floor and matching line height. The decorative initial stays centered at all font scales. The surrounding row announces the name. |
| [Markdown `<sup>`, `<sub>` and footnote references](../../../android/design/features/conversation-content.md#markdown-formatting)                                      | `75%` of surrounding text size with raised or lowered baseline.                                                                                                                                                     |
| [Inline references](#inline-references)                                                                                                                              | Use `16/24sp` (`bodyLarge` on Android) for the entire editable or sent user paragraph to fit the `21`-unit band and leave clear space between lines, with `0` tracking.                                             |

## Spacing, shape, and accessibility

- **Spacing scale (shared across `pt` on iOS and `dp` on Android):** Hairline
  `0.5`; compact gaps `1`, `2`, `3`, `4`, `6`, `8`, and `10`; content and
  section spacing `12`, `16`, `20`, `24`, `32`, `40`, and `48`.
- **Corner radii (shared):** Inline code `4`; thumbnails `6`; code cards and
  Markdown tables `8`; action cards `12` (Android); controls (text fields,
  menus, buttons) `14`; chat bubbles and transcript/resource cards `16`;
  general cards and Snackbar cards `20`; inset grouped cards `26` (native
  inset-grouped on iOS, `26dp` on Android); open composer, sheets, adaptive
  panels, and confirmation dialogs `28`. Search fields, filter chips, floating
  controls, and the one-line composer are full capsules/circles.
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

- **iOS:**
  - Minimum standalone interactive touch target `44 × 44pt`; inline content
    actions `36pt` tall × `44pt` wide.
  - One-line composer height `44pt`; grouped list row height `52pt`; screen
    page inset `24pt`.
  - Subtle floating elevation (`8%` black, radius `16`, y `6`) only on floating
    suggestion panels over the transcript and selected segment lift (`8%`
    black, radius `1.5`, y `1`); zero shadows on in-flow content.
- **Android:**
  - Minimum standalone interactive touch target `48 × 48dp` with icon centered.
  - One-line composer height `48dp`; grouped list row height `56dp`; compact
    page inset `16dp` (`24dp` at `>= 600dp`).
  - Independent keyboard focus outlines use `2dp` in the surface's main text
    color (`OnSurface` on neutral surfaces and Snackbars; ink foreground inside
    filled amber controls).
  - _Registered touch-target exceptions (Android):_
    - The inline [reply action bar](../../../android/design/features/conversation.md#reply-actions)
      uses a `32dp` horizontal pitch while preserving `48dp` vertical
      touch-target expansion.
    - The compact unified [Status and Chats widget](../../../android/design/features/home-screen.md#status-and-chats-widget)
      uses a `36dp` minimum row height (growing with font scale) on full-width
      list rows and a `48 × 36dp` compact header `New chat` pill so 3–4 rows
      remain scannable in `4×2` widgets.

## Theme and color

Web owns the canonical `--color-*` palette and `sidebar-border` definitions,
synced into independent sRGB light and dark tokens on both iOS and Android.
Both mobile clients share the same default product look: a pure white page
canvas in light mode (dark surface in dark mode), warm `gray-50` sidebar
chrome, neutral fills with no warm pink cast on white cards, neutral ink for
text actions/focus/caret, and amber reserved exclusively for filled primary
commitments.

- **Contrast floors:** Verify actual composited contrast in light, dark,
  selected, and pressed states—at least **4.5:1** for body and enabled action
  text, and at least **3:1** for functional icons, static status marks,
  independent focus outlines, active loading segments, and switch tracks/thumbs.
- **Shared semantic roles:**
  - **Page & sidebar grounds:** Pure `Background` / `Surface` under content and
    edge fades; warm `Sidebar` ground for the chat list/sidebar; neutral
    `GroupedBackground` (`#F2F2F7` light, `#000000` dark) under white /
    `#1C1C1E` grouped rows in Settings and grouped sheets.
  - **Primary ink vs. primary amber commit:** Text actions, focus indicators,
    the caret, selection controls, tab indicators, uploads, and active progress
    draw neutral ink (`Primary` on Android; neutral accent ink on iOS).
    `PrimaryAction` amber with `OnPrimaryAction` ink is used only for a filled
    commit (Send, primary buttons, sign-in `Continue`, voice hold) and for the
    checked track of a switch under a white thumb. Never draw white text on
    amber or amber text on the page.
  - **Running & unread:** `Running` (`sky-600`, `#0084D1` in both appearances)
    for working spinners, unread dots, and Project badges. Conversation
    activity uses the hollow four-petal Okou mark.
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
    (`Running` sky) for read/unread, and destructive red for Delete. Media
    overlays use fixed light/dark-independent white foreground and black scrim
    because raw Web white/black tokens invert with the theme.
  - **Instant theme switching:** Switching between light and dark updates every
    surface together; animated colors resolve both endpoints from the active
    theme rather than animating across appearances.

### Platform differences (Theme and color)

- **iOS:**
  - Uses native **Liquid Glass** for `44pt` circular/capsule bar controls and
    interactive bars. Over strongly colored scenes, glass controls carry an
    `85%` veil of the page background and prompts switch from placeholder grey
    to vibrant `.secondary` text so contrast holds over imagery.
  - Uses the system `.soft` top scroll-edge progressive blur (bottom edge
    hidden) and `0.5pt` hairline borders on general cards and resting inputs;
    grouped sheets present with an opaque system grouped ground from their root
    so partial detents stay opaque with white rows.
  - Follows the default Okou product palette and system color scheme (optional
    workspace color palettes are not currently synced to iOS).
- **Android:**
  - Uses **opaque, borderless, flat tonal surfaces** with no blur and no
    control shadows (`FloatingControl`, `ComposerFill`, `CardFill`,
    `TonalFill`, `FieldFill`); only floating layers (menus, sheets, dialogs)
    take Material elevation.
  - Uses `Outline` (`gray-600`, keeping `3:1` contrast on the page) only where
    a boundary is essential to recognize control state or focus (checkboxes,
    off-state switches, focused text fields, latched terminal modifier keys),
    and `OutlineVariant` (Web `border`) for `0.5dp` decorative hairlines on
    dividers, tables, picture frames, and timelines.
  - Supports 8 workspace palettes: the default Okou palette plus 7 Material Color
    Utilities Tonal Spot schemes (standard contrast) generated from seeds;
    Okou's own semantic roles (`Running`, `QuietMark`, `Placeholder`,
    `TrailingValue`, `GroupedBackground`, `FloatingControl`, tonal fills, swipe
    fills) remain constant across palettes. Apply the active workspace's
    resolved display mode to both the app and system bars.
  - Snackbars use a flat `FloatingControl` card with `OnSurface` text and an
    `OnSurface` action (no inverse Material roles).

### Color exceptions

This table is the single registry for intentional Okou color overrides (entries
written with Material 3 role names currently document Android until their owning
feature is unified across iOS and Android; any unlisted control uses its
platform default mapping).

| Control                                                                                                                                                                                                                                                  | Treatment and scope                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Confirm delete or disconnect                                                                                                                                                                                                                             | Enabled destructive action uses `Error` / destructive red; disabled uses platform default.                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Manage chat](../../../android/design/features/inbox.md#manage-chat)                                                                                                                                                                                     | Quick action icons use `OnSurface` on `SurfaceContainerHigh` with `OnSurface` labels. Use `Error` for the enabled delete row's icon and label.                                                                                                                                                                                                                                                                                                                                                                                                   |
| [Saved workflow recap labels](../../../android/design/features/conversation-cards.md#workflow-recaps)                                                                                                                                                    | Read-only connector and output labels use `OnSurface` text and check marks on `SurfaceContainerHigh`.                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| [Queue count](../../../android/design/features/composer.md#send-and-queue)                                                                                                                                                                               | `Primary` (ink) container with `OnPrimary` numeral.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| [Send, microphone](../../../android/design/features/composer.md#send-and-queue), and primary commits                                                                                                                                                     | `PrimaryAction` amber fill with `OnPrimaryAction` ink glyph or label; keyboard focus outline uses the ink foreground.                                                                                                                                                                                                                                                                                                                                                                                                                            |
| Switches                                                                                                                                                                                                                                                 | `PrimaryAction` amber checked track with a white thumb; a disabled checked switch keeps a faded amber. Amber on white is below the `3:1` floor, so thumb position, size, and off-state outline carry the state too.                                                                                                                                                                                                                                                                                                                              |
| [Stop](../../../android/design/features/composer.md#queue-and-stop)                                                                                                                                                                                      | Solid `Interrupt` coral circle with a white `16`-unit square glyph inside the platform minimum target (`44pt` iOS / `48dp` Android).                                                                                                                                                                                                                                                                                                                                                                                                             |
| Floating controls ([Inbox header and bottom bar](../../../android/design/features/inbox.md#home-toolbar), [conversation app bar](../../../android/design/features/conversation.md#transcript-and-app-bar))                                               | Android: flat `FloatingControl` circle or capsule, no edge or shadow, `OnSurface` glyph; `New Message` capsule uses `Placeholder`. iOS: clear Liquid Glass `44pt` circle or capsule (veiled `85%` over colored scenes).                                                                                                                                                                                                                                                                                                                          |
| [Inbox rows](../../../android/design/features/inbox.md#chat-and-project-rows) and [For You entry](../../../android/design/features/for-you.md#inbox-entry)                                                                                               | Status glyphs, trailing marks, and the Project fold chevron use `QuietMark`; the unread dot and Project badges use `Running`. Selected or disabled rows tint marks with the row's content color.                                                                                                                                                                                                                                                                                                                                                 |
| [Inbox row swipes](../../../android/design/features/inbox.md#row-gestures-and-menu)                                                                                                                                                                      | Read/unread on `SwipeReadState` (sky); archive/restore and Project `New chat` on `SwipeNeutral` (brand dark gray); Delete on destructive red; white glyph only.                                                                                                                                                                                                                                                                                                                                                                                  |
| [Filter chips](../../../android/design/shared/components.md#search-bars-and-filters)                                                                                                                                                                     | `CardFill` capsule with a `MutedForeground` label and no line; selected uses `gray-300` with an `OnSurface` label at the same weight.                                                                                                                                                                                                                                                                                                                                                                                                            |
| [Loading skeletons](../../../android/design/shared/state-and-feedback.md#skeleton-and-progress-geometry)                                                                                                                                                 | Web `skeleton` grey under the shared shimmer band of the page's `Background`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| [For You dismissal reasons](../../../android/design/features/for-you.md#dismiss)                                                                                                                                                                         | Single-line `ListItem` uses transparent resting and disabled containers over the shared panel surface.                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| [Inline choices in mixed forms](../../../android/design/shared/components.md#mixed-form-sheets)                                                                                                                                                          | Transparent resting, selected, and disabled `ListItem` containers on the shared panel surface; leading native check/radio marks convey state.                                                                                                                                                                                                                                                                                                                                                                                                    |
| [Composer frame](../../../android/design/features/composer.md#input-layout)                                                                                                                                                                              | Android: `ComposerFill` surface (capsule at one line, `28dp` corners open) with no edge, shadow, or amber ring. iOS: card surface with hairline border strengthening on focus.                                                                                                                                                                                                                                                                                                                                                                   |
| [Draft image remove button](../../../android/design/features/composer.md#attachments)                                                                                                                                                                    | Circular `FloatingControl` backing with an `OnSurface` glyph over thumbnails; state layers clipped to the circle.                                                                                                                                                                                                                                                                                                                                                                                                                                |
| [Return to latest pill](../../../android/design/features/conversation.md#reading-jump)                                                                                                                                                                   | Flat floating surface on Android (Liquid Glass on iOS); its tone separates the pill from transcript content.                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| [Active secondary-filter button](../../../android/design/shared/components.md#search-bars-and-filters)                                                                                                                                                   | Trailing `list-filter` `IconButton` uses `SecondaryContainer` and `OnSecondaryContainer` when a non-default secondary filter is active.                                                                                                                                                                                                                                                                                                                                                                                                          |
| [Settings group cards](../../../android/design/features/settings.md#settings-layout)                                                                                                                                                                     | Borderless, shadowless `GroupedRow` cards (white in light, `#1C1C1E` in dark) at `26dp` corners (Android) or native inset-grouped rows (iOS) on the neutral `GroupedBackground` page ground.                                                                                                                                                                                                                                                                                                                                                     |
| [Segmented list rows](../../../android/design/shared/components.md#list-rows-and-segmented-lists)                                                                                                                                                        | Resting and disabled `SegmentedListItem` rows and loading skeletons use `SurfaceContainerLow` on `Background`; selected rows use `SecondaryContainer` / `OnSecondaryContainer`.                                                                                                                                                                                                                                                                                                                                                                  |
| Other selected and current rows                                                                                                                                                                                                                          | Current two-pane chat row and selected composer candidates use `SecondaryContainer` / `OnSecondaryContainer` (`8%` hover layer when enabled) on Android, or translucent `state-selected` over `sidebar` on iOS.                                                                                                                                                                                                                                                                                                                                  |
| [Inline references](#inline-references)                                                                                                                                                                                                                  | Keep the `PrimaryContainer` and `OnPrimaryContainer` pair in editors, notes, bubbles, and Find results. Use `32%` `Primary` for the internal separator. In fields and paragraphs containing references, use native selection color at `30%` in light mode and `20%` in dark mode so selected text stays readable over `PrimaryContainer`.                                                                                                                                                                                                        |
| [Options preview template variables](../../../android/design/features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                            | `TertiaryContainer` highlight with `OnTertiaryContainer` Medium-weight text span on `SurfaceContainerLow`.                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Confirmed Options selection](../../../android/design/features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                                   | Decorative `16dp` `Primary` check distinguishes the submitted choice from the preview; its label stays `bodyMedium` in `OnSurfaceVariant`.                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Selected conversation share messages](../../../android/design/features/sharing.md#conversation-sharing)                                                                                                                                                 | Selected message row uses `SecondaryContainer` and `OnSecondaryContainer`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Model account headers](../../../android/design/features/models.md#subscriptions-and-limits)                                                                                                                                                             | Active and standby headers share `SurfaceContainerLow` with their details; selection is shown solely by the trailing check (swapping to a `20dp` `Primary` spinner while switching).                                                                                                                                                                                                                                                                                                                                                             |
| [Model account reset expiration](../../../android/design/features/models.md#subscriptions-and-limits)                                                                                                                                                    | `Error` Medium (`500`) text on `SurfaceContainerLow` when `<= 24` hours remain; `OnSurfaceVariant` regular beyond 24 hours.                                                                                                                                                                                                                                                                                                                                                                                                                      |
| [For You read-only `Send to` chip](../../../android/design/features/for-you.md#directions-and-send-outcomes)                                                                                                                                             | Read-only `InputChip` retains enabled selected colors (`SecondaryContainer`) throughout editing and submission.                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| [App update preparing/downloading action](../../../android/design/features/app-updates.md#action-and-progress-appearance)                                                                                                                                | Button frame uses the `FloatingControl` fill with an `OnSurface` label plus a `2dp` bottom `running` bar on `SecondaryContainer` once byte progress is known.                                                                                                                                                                                                                                                                                                                                                                                    |
| [Workflow command badge](../../../android/design/features/workflows.md#catalog-and-detail)                                                                                                                                                               | Read-only command label uses `OnSurface` text on `SurfaceContainerHigh`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| [Video play badge](../../../android/design/features/media-viewers.md#video-and-audio-playback)                                                                                                                                                           | Circular `FloatingControl` badge over posters/thumbnails with an `OnSurface` play glyph.                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| [Animated image badge](../../../android/design/features/conversation-content.md#inline-images-and-video)                                                                                                                                                 | Compact `4dp`-corner `GIF` pill over static animated-image previews (`labelSmall`) uses `92%` `SecondaryContainer` with `OnSecondaryContainer` text.                                                                                                                                                                                                                                                                                                                                                                                             |
| [Media playback speed button](../../../android/design/features/media-viewers.md#video-and-audio-playback)                                                                                                                                                | Playback speed `TextButton` in the shared media control bar uses `OnSurfaceVariant` at `1x` to match the elapsed/total time readout instead of `Primary`, and SemiBold `OnSurface` when another speed is active.                                                                                                                                                                                                                                                                                                                                 |
| [Reply action bar controls](../../../android/design/features/conversation.md#reply-actions)                                                                                                                                                              | Extra-small icons and Credit usage use `OnSurfaceVariant` at rest. Checked rating toggles use an `OnSecondaryContainer` icon on a `SecondaryContainer` circle. Keep both icon colors during navigation and rating reads. Use disabled icon colors while saving or after a failed read.                                                                                                                                                                                                                                                         |
| [Empty Inbox Project new-chat row](../../../android/design/features/inbox.md#chat-and-project-rows)                                                                                                                                                      | Enabled `ListItem` uses `Primary` (ink) for `square-pen`, label, and state layers on the default container; disabled uses `38%` `OnSurface`; focus keeps `OnSurface`.                                                                                                                                                                                                                                                                                                                                                                            |
| [Model usage chart series](../../../android/design/features/models.md#model-usage), [Credit balance & usage segments](../../../android/design/features/credits.md#credit-balance), & [Custom connector / member monograms](../../../android/design/features/custom-connectors.md#catalog-and-detail-presentation) | Shared 12-color categorical palette (`>= 3:1` against light/dark neutral and selected surfaces across all 8 palettes): light `#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`; dark `#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8`. Monograms pair light swatches with `#FFFFFF` ink and dark swatches with the active theme `Surface` color (`>= 4.5:1` across all 16 schemes). |
| [Diff and patch lines](../../../android/design/features/document-viewers.md#diff-and-patch-files)                                                                                                                                                        | Preserve conventional edit meaning across palettes with `OnSurface` text on addition `#D9F1DF` / `#173C2A` and deletion `#FBE0DE` / `#512828` backgrounds (light / dark). File headers use `SurfaceContainerHigh` and hunk headers use `SurfaceContainer`. Mark the selected header with `SecondaryContainer` and a `Primary` start rule.                                                                                                                                                                                                        |
| [PDF search highlights](../../../android/design/features/artifacts.md#find-and-filter-in-previews)                                                                                                                                                       | Fixed white-paper-safe multiply tints in both light and dark themes (because PDF pages render on white paper): `#99FFEB3B` for non-active matches and `#CCFF9800` for the active match (`>= 11:1` contrast against black PDF text).                                                                                                                                                                                                                                                                                                               |

Sign-in fields inherit theme roles through the sign-in SDK integration; see
[Workspace](../../../android/design/features/workspace.md#sign-in).

## Icons

Use [Lucide](https://lucide.dev) `1.49.0`, the icon set shared across Web, iOS,
and Android: 24-unit paths with a `2`-unit stroke and round caps and joins,
compiled at a `20`-unit intrinsic size, tinted by the component, and
auto-mirrored for directional navigation. For each platform's generation
pipeline, pinning, and license handling, see
[iOS Iconography](../../../docs/ios/mobile-design-system.md#iconography) and
[Android Iconography](../../../docs/android/android-design-system.md#iconography).

- **Standard sizes (`pt` on iOS / `dp` on Android):** Toolbar, floating
  control, labeled row, system menu, and status-column glyphs `20`; supporting
  inline, reference, disclosure chevron (`chevron-right`), and accessory glyphs
  `16`; badge and working spinner `14` (folded Project running badge `10`);
  feature artwork / empty-state glyph `24`, media overlay `32`, file preview
  `48`; partner logos `24` (list/card) / `36` (detail). On Android, menu
  leading icons and the selected check sit in a `24dp` slot, and expand arrows
  (`chevron-down`) are `24dp` on outlined selectors, `18dp` inside buttons and
  `InputChip` controls, `16dp` on compact inline text actions, and `20dp` on
  Inbox Project fold rows.
- **Monochrome vendor brand marks:** `Okou`, `OpenAI`, `Anthropic`,
  `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`, and `FLUX` follow
  single-color content tinting with decorative semantics—`18` inside composer
  toolbars (visually balanced against stroked icons) and `20` in model picker
  rows and beside Subscriptions headings.
- **Accessibility:** Standalone icons carry localized action names; decorative
  icons inherit visible text or parent semantics. Keep glyph size and touch
  target size separate—never enlarge a glyph to reach a minimum touch target.
- **Ownership:** The table below standardizes symbols reused across three or
  more surfaces. Feature-specific symbols are defined once in their owning
  `features/` chapter.

### Platform differences (Icons)

- **iOS:** Overflow menus use horizontal `ellipsis` (`…`) and navigation back
  is system-owned. Toolbar glyphs cap Dynamic Type scaling at XXXL while body
  and menu labels scale without cap. The icon manifest owns per-glyph optical
  calibration (for example, outline `pencil` scaled at `0.8×` with inverse
  stroke compensation to match native line weight).
- **Android:** Overflow menus use vertical `ellipsis-vertical` (`⋮`) and
  navigation back uses `arrow-left`. Row leading icons and the Inbox status
  column scale with body text up to `1.6×` while toolbar glyphs, trailing
  chevrons, and control badges keep fixed size. Drawables emit canonical
  unscaled Lucide paths.

### Core cross-app symbols

| Use                                               | Lucide                                                                                                                      |
| ------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Navigation, direction, disclosure, and stepping   | `arrow-left`, `arrow-right`, `arrow-up`, `arrow-down`, `chevron-left`, `chevron-right`, `chevron-up`, `chevron-down`        |
| Toolbar, menus, search, and filtering             | `search`, `list-filter`, `settings`, `ellipsis` (iOS `…`), `ellipsis-vertical` (Android `⋮`), `x`, `plus`                   |
| Creation, editing, sharing, copying, and deletion | `square-pen`, `pencil`, `copy`, `share-2`, `trash-2`, `arrow-up-right`, `info`, `eye`, `eye-off`                            |
| Fullscreen, media, and notifications              | `maximize-2`, `minimize-2`, `play`, `pause`, `volume-2`, `volume-x`, `mic`, `bell`, `bell-off`                              |
| Workspace hubs and common objects                 | `message-circle`, `message-square`, `folder`, `folder-open`, `workflow`, `puzzle`, `monitor`, `users`, `file-text`          |
| Status and outcomes                               | `check`, `circle-check`, `clock`, `circle-alert`, `ban`                                                                     |

### Launcher icon

Use the Okou mark in `#FFA500` on `#FAF5F3`:

- **iOS:** Approved app-icon asset catalog set for light, dark, and tinted
  home-screen appearances.
- **Android:** Standard `108 × 108dp` adaptive icon (`54 × 53.8dp` mark
  centered inside the `66 × 66dp` safe zone) with a dedicated monochrome layer
  on Android 13+. Let the launcher own masks and icon motion; verify circle,
  squircle, rounded square, square, and themed monochrome rendering.
