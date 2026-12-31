# Foundations

## Sources of values

| Source                            | Responsibility                                                                                                                                                                                                                                              |
| --------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Shared Okou brand & mobile design | Shared mobile hierarchy and shipped English copy, shared Web color roles, Geist and Geist Mono, Lucide icons, and Okou's signature surfaces ([Android Design System](../../../docs/android/android-design-system.md), [Mobile Design System](../../../docs/ios/mobile-design-system.md)) |
| Platform UI & OS mechanics        | **Android:** Material 3 system chrome themed with Okou tokens, window size classes, insets and IME, nonlinear font scaling, Long Press timing, system pickers, predictive Back, and TalkBack. **iOS:** Apple HIG controls, Liquid Glass, Dynamic Type, safe areas, system pickers, interactive edge-swipe pop, haptics, and VoiceOver. |
| Okou product values               | Explicit dimensions, thresholds, semantic role mappings, contrast floors, and cross-surface overrides defined in this specification                                                                                                                         |
| Runtime data                      | Confirmed content, permissions, capabilities, versions, progress, quotas, and model multipliers                                                                                                                                                             |

Evaluate platform library defaults when upgrading UI frameworks rather than
duplicating unmodified library constants in feature chapters.

## Typography

Use **Geist** for interface text (with each platform's system font fallback
chain for CJK and missing glyphs) and **Geist Mono** for code (`85%` of Body on
a `1.45` line height in Markdown and code blocks, plus monospaced Body and
Caption roles). Use only the four standard weights—Normal (400), Medium (500),
SemiBold (600), and Bold (700)—without ad-hoc sizes, line heights, or
intermediate weights (such as 550 or 650).

### Shared mobile type scale

Both platforms share one 11-step mobile text scale (at default content size, in
`sp` on Android and `pt` on iOS):

| Mobile role | Size | Weight                      | Primary uses                                                                                                                                           |
| ----------- | ---- | --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Large title | `34` | SemiBold (600)              | Standalone full-screen title when no navigation bar names the screen (reserved)                                                                        |
| Title       | `28` | SemiBold (600)              | Full-screen entry, sign-in, and subscription headers, Markdown H1                                                                                      |
| Title 2     | `22` | SemiBold (600)              | Page headings, new-chat greeting, For You header, compact dialog/entry titles, device codes, Markdown H2                                               |
| Title 3     | `20` | SemiBold (600)              | Headings inside a page over reading text (subject cards, detail titles)                                                                                |
| Headline    | `17` | SemiBold (600)              | App-bar and sheet titles, workspace header, dense row/card headings, Markdown H3–H6                                                                    |
| Body        | `17` | Normal (400) / Medium (500) | Replies, composer and form inputs, list/settings titles, sheet explanations (Normal); empty/error titles and unread Inbox titles (Medium)              |
| Callout     | `16` | Normal (400)                | Controls inside the composer, transcript card titles, quiet text beside body                                                                           |
| Subheadline | `15` | Normal (400) / Medium (500) | Supporting copy, subtitles, list descriptions (Normal); section headings, buttons, chips, menus, floating feedback messages (Medium)                   |
| Footnote    | `13` | Normal (400)                | Field labels and supporting text, status lines, banners, timestamps, metadata, code headers                                                            |
| Caption     | `12` | Normal (400)                | App-bar subtitles, reading jump pill, compact labels, short badges                                                                                     |
| Caption 2   | `11` | Normal (400)                | Floor size for numeric badge counts and quote source labels; never used for sentences                                                                  |

### Typography composition rules

- **Build on one neighbor set:** Reading surfaces (chat, sheet, subject card)
  build on Body (Title 3, Body, Subheadline, Footnote); dense surfaces (list
  rows, banners, compact cards) build one step down (Headline, Subheadline,
  Footnote). Use at most three sizes per surface (excluding short Caption
  labels) without mixing sets; a one-line Subheadline subtitle may sit under any
  heading.
- **Weight and color before size:** Use SemiBold for headings, Medium for
  control or row emphasis, Regular for body text, primary foreground for the
  lead line, and muted foreground for the secondary line.
- **Readability and scaling:** Keep sentences at Footnote (`13`) or larger
  (prefer Subheadline `15`+ for CJK reading text; Caption is for a word or two
  or one short label). Never shrink text to fit—wrap, truncate with a way to see
  the full value, or scroll, and always expose complete labels, titles, and
  statuses to TalkBack and VoiceOver.

### Platform differences (Typography)

- **Android:** Measured in `sp`/`dp` at Geist's `1.3` line height and `0sp`
  tracking; convert `em` responsive thresholds from scaled `16sp` and support up
  to `200%` font scaling. Within existing roles, use SemiBold (`600`) for detail
  section headings, inline emphasis (links, Markdown table headers, named
  targets in confirmations/details), and plain preview failure titles. Material
  3 role mappings live in
  [Android Design System — Type roles](../../../docs/android/android-design-system.md#type-roles).
- **iOS:** Measured in `pt` via Dynamic Type text styles so all ordinary copy
  scales with system accessibility sizes; reserve fixed point sizes for already
  scaled measurements or constrained artwork.

### Registered typography exceptions

Cross-surface typography overrides (single-feature exceptions live in their
owning `features/` chapter):

| Surface                                                               | Override and rationale                                                                                                                                                            |
| --------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Compact actions](components.md#tool-directories-and-actions) (Android) | SemiBold Subheadline (`15sp`) for compact action buttons, including preview recovery.                                                                                             |
| Circular member and custom-connector monograms                        | `Medium` (`500`), `0` tracking, `45%` of circle diameter (`10`-unit floor, matching line height); decorative initial stays centered at all font scales while the row names the item. |

## Spacing, shape, and accessibility

- **Spacing scale (`dp` / `pt`):** Hairline `0.5`; compact gaps `1`, `2`, `3`,
  `4`, `6`, `8`, `10`; content and section spacing `12`, `16`, `20`, `24`, `32`,
  `40`, `48`.
- **Corner radii:** Inline code `4`; thumbnails `6`; code cards and Markdown
  tables `8`; controls (text fields, menus, buttons) `14`; chat bubbles and
  transcript/action/resource cards `16`; general cards and Snackbar cards `20`;
  inset grouped cards `26` (`26dp` Android, native inset-grouped iOS); open
  composer, sheets, adaptive panels, and confirmation dialogs `28`. Search
  fields, filter chips, floating controls, and the one-line composer are full
  capsules/circles.
- **Shared control dimensions:** Large form control `52`, sidebar/chat row `48`,
  status column `22`, grouped-row leading slot `28`, filter chip `36`, segment
  track `48`, catalog logo tiles `44` / `64` (`32` add control), unread dot `8`,
  transcript media tile `200 × 180`, result card width cap `400` (`16:9` cover),
  readable single-column width `440`, empty-state mark circle `52`, and
  empty-state text width cap `300`.
- **Row-owned selection & focus:** When a selection control belongs to a row,
  the entire row is one touch and accessibility target exposing one selection
  state. Pair color with text, shape, or weight. Place keyboard focus inside
  open overlays and restore it to the trigger (or a surviving peer) on
  dismissal.

### Platform differences (Spacing, shape, and accessibility)

- **Android:** Minimum standalone touch target `48 × 48dp` (icon centered);
  one-line composer `48dp`; grouped list row `56dp`; page inset `16dp` (`24dp`
  at `>= 600dp`); `2dp` independent keyboard focus outlines in the surface's
  main text color (`OnSurface` on neutral surfaces and Snackbars; ink inside
  filled amber controls).
- **iOS:** Minimum standalone touch target `44 × 44pt` (inline content actions
  `36pt` tall × `44pt` wide); one-line composer `44pt`; grouped list row `52pt`;
  page inset `24pt`. Subtle floating elevation (`8%` black, radius `16`, y `6`)
  only on floating suggestion panels and selected segment lift (`8%` black,
  radius `1.5`, y `1`); keep in-flow content flat unless a feature chapter
  defines a stack shadow.

## Theme and color

Web owns the canonical `--color-*` palette and `sidebar-border`, synced into
independent sRGB light and dark tokens on both clients. Both platforms share a
pure white light canvas (dark surface in dark mode), warm `gray-50` sidebar
chrome, neutral copy/controls, and amber fills for primary commitments; Android
also uses the workspace accent for interactive states and text buttons.

- **Contrast floors:** Verify composited contrast across light, dark, selected,
  and pressed states—at least **4.5:1** for body and enabled action text, and
  **3:1** for functional icons, static status marks, independent focus outlines,
  active loading segments, and switch tracks/thumbs.
- **Page & sidebar grounds:** Pure `Background` / `Surface` under content and
  edge fades; warm `Sidebar` for the chat list; neutral `GroupedBackground`
  (`#F2F2F7` light, `#000000` dark) under white / `#1C1C1E` `GroupedRow` cards
  (`GroupedSelected` for selected filter chips on grouped grounds; `nested-fill`
  for quiet nested capsules, progress tracks, and detail strips on cards).
- **Primary, running & quiet roles:** `PrimaryAction` amber with
  `OnPrimaryAction` ink for filled commits (Send, primary buttons, sign-in
  `Continue`, voice hold), circular selection marks, and feature-documented
  active accents (keep ink on amber; use a darker accent for text on light
  surfaces). `Running` (`sky-600`, `#0084D1` in both appearances) for working
  spinners, unread dots, and Project badges; conversation activity uses the
  filled, textured four-petal Okou thinking mark with sheen. `QuietMark`
  (`gray-500`, staying `QuietMark` even when selected and dimming only on
  disabled Android rows; intentionally under `3:1`, so text or accessibility
  always names the state) for auxiliary Inbox marks and Project fold chevrons;
  `Placeholder` (`gray-600`) for placeholders and prompt capsules;
  `TrailingValue` (`gray-700`) for grouped-row values and disclosure chevrons.
- **Interrupt, Error, swipes & media:** Coral `Interrupt` fill with a white
  square for resumable stops. `Error` / destructive red for actionable
  account/authorization errors, field/upload failures, unavailable originals,
  destructive confirmations, confirmed delivery/installation failures, action
  card write rejections, and urgent limit/billing errors; run failures and
  temporary read/connection/check failures stay neutral/muted. Swipe actions use
  white glyphs on `SwipeNeutral` (`brand-dark-gray`) for archive/move,
  `SwipeReadState` (`Running` sky) for read/unread, and `SwipeDestructive`
  (system red) for Delete. Media overlays use fixed light/dark-independent white
  foreground and black scrim; played voice-clip bars use purple `VoiceProgress`.
- **Instant theme switching:** Light/dark changes update every surface together;
  animated colors resolve both endpoints from the active theme.

### Platform differences (Theme and color)

- **Android:**
  - **Opaque, borderless, flat tonal surfaces** (`FloatingControl`,
    `ComposerFill`, `CardFill`, `TonalFill`, `FieldFill`) with no blur and no
    control shadows; only floating layers (menus, sheets, dialogs) take Material
    elevation. `FloatingControl` holds at least `1.09:1` against page, sidebar,
    and grouped grounds across every theme. Use `Outline` (`gray-600`, `3:1`)
    only where a boundary defines control state or focus (checkboxes, off
    switches, latched terminal keys) and `OutlineVariant` (Web `border`) for
    `0.5dp` hairlines (dividers, tables, picture frames, timelines).
  - All eight workspace palettes follow Web in light and dark mode, updating
    page, sidebar, neutral ramp, selection layers, interactive accents, and
    filled actions together while keeping grouped grounds and native status
    colors. Only `System` follows device light/dark. System bars and text
    selection menus match their current surface; secondary clicks open the
    themed action menu at the pointer, while touch and Android smart-action
    selections keep the native floating toolbar. Changing appearance keeps open
    editors and drafts in place.
  - Web `brand-text` serves as `Primary` for focused field labels/borders,
    checked boxes, selected radios, search carets, linear progress (`OnPrimary`
    for the check), and text buttons (`brand-text-hover` when pressed labels
    need more contrast on dialogs). Keep body text, tonal buttons, navigation,
    and standalone keyboard outlines neutral, and loading spinners muted.
  - `Primary` handles and a fixed, opaque workspace selection highlight keep
    resting text, links, quotes, secondary text, and inline references at
    `>= 4.5:1` (using deeper light-mode resting shades for approval values and
    status text while preserving icon colors). Filled actions hold `3:1` glyph
    and `4.5:1` label contrast across all palettes and pressed states; draw
    share selection marks above row ripples. See
    [Android Design System — Color](../../../docs/android/android-design-system.md#color).
  - Account avatar initials without a photo render borderless in `Primary` on
    `PrimaryContainer` (iOS uses `muted` fill and `muted-foreground` with a
    `0.5pt` hairline border).
- **iOS:**
  - Native **Liquid Glass** for `44pt` circular/capsule bar controls and
    interactive bars; over strongly colored scenes or photos, add an `85%` page
    veil and switch prompts to vibrant secondary text.
  - `0.5pt` hairline borders on general cards, outline buttons, and resting
    inputs; opaque system grouped ground set at grouped sheet roots so partial
    detents keep white rows. Neutral ink for text actions, focus, carets,
    selection controls, tab indicators, uploads, and progress unless overridden.
  - Follows the default Okou palette and local `Appearance` (`System`, `Light`,
    `Dark`).

### Color exceptions

Cross-surface control color overrides beyond [Theme and color](#theme-and-color)
(single-feature overrides live in their owning `features/` or `platform/`
chapter). Amber and ink describe the default palette; Android adapts filled
actions and active Find highlights to the active workspace theme.

| Control | Override and scope |
| --- | --- |
| Switches | Web `primary-400` checked track with a white thumb (faded when disabled); thumb position, size, and off-state outline reinforce state where a fill drops below `3:1` on white. |
| [Floating controls](components.md#floating-controls) | Android: flat borderless `FloatingControl` with `OnSurface` glyph (`Placeholder` on prompt capsules). iOS: clear Liquid Glass `44pt` (`85%` page veil over colored scenes). |
| [Filter chips](components.md#search-bars-and-filters) | Android: borderless `CardFill` → `gray-300` (`GroupedRow` → `GroupedSelected` on `GroupedBackground`). iOS: `gray-50` with `gray-400` hairline → `state-selected`. |
| [Inline choices in mixed forms](components.md#mixed-form-sheets) | Transparent resting, selected, and disabled `ListItem` containers on the panel surface; leading native check/radio marks convey state. |
| [Active secondary-filter button](components.md#search-bars-and-filters) | Trailing `list-filter` `IconButton` uses `SecondaryContainer` / `OnSecondaryContainer` when a non-default secondary filter is active. |
| [Segmented list rows](components.md#list-rows-and-segmented-lists) & selected/current rows | Segmented rows use `GroupedRow` resting/disabled and `SecondaryContainer` / `OnSecondaryContainer` selected; two-pane active chat rows and selected composer candidates use translucent `state-selected` with ordinary foregrounds. |
| Video play badges | Fixed `55%` black scrim with white `circle-play` over posters and playable fallbacks in inline media and full-screen video playback. |
| 12-color categorical palette | Shared across usage charts, credit segments, and member/custom-connector monograms (`>= 3:1` against neutral/selected surfaces across all palettes): light `#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`; dark `#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8` (monograms pair light swatches with `#FFFFFF` and dark swatches with active `Surface` at `>= 4.5:1`). |

## Icons

Use [Lucide](https://lucide.dev) `1.49.0`: 24-unit paths, `2`-unit round
strokes, `20`-unit compiled intrinsic size, component-tinted, and auto-mirrored
for directional navigation. See
[Android Iconography](../../../docs/android/android-design-system.md#iconography)
and [iOS Iconography](../../../docs/ios/mobile-design-system.md#iconography) for
generation pipelines, optical calibration, and launcher packaging.

- **Standard sizes (`dp` / `pt`):** Toolbar, floating control, labeled row,
  system menu, and status-column glyphs `20`; inline, reference, disclosure
  (`chevron-right`), and accessory glyphs `16`; badge and working spinner `14`
  (folded Project running badge `10`); feature artwork / empty-state `24`, media
  overlay `32`, file preview `48`; partner logos `24` (list/card) / `36`
  (detail). On Android, menu leading icons and selected checks sit in `24dp`
  slots; `chevron-down` is `24dp` on outlined selectors, `18dp` in buttons and
  `InputChip` controls, `16dp` on inline text actions, and `20dp` on Inbox
  Project fold rows.
- **Launcher icon:** `#FFA500` Okou mark on `#FAF5F3`, supporting Android
  adaptive masks/themed monochrome and iOS light, dark, and tinted appearances.
- **Accessibility & ownership:** Standalone icons carry localized names;
  decorative icons inherit parent semantics; never enlarge a glyph to reach a
  touch target. Feature-specific symbols and monochrome vendor marks live in
  their owning `features/` chapter; the table below standardizes cross-app
  symbols reused across three or more surfaces.

### Platform differences (Icons)

- **Android:** `ellipsis-vertical` (`⋮`) overflow, `arrow-left` Back. Row
  leading icons and the Inbox status column scale with body text up to `1.6×`;
  toolbar glyphs, trailing chevrons, and badges keep fixed size.
- **iOS:** `ellipsis` (`…`) overflow, Lucide `chevron-left` native Back glyph.
  Toolbar glyphs cap Dynamic Type at XXXL while body and menu labels scale
  without cap.

### Core cross-app symbols

| Use                                               | Lucide                                                                                                               |
| ------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| Navigation, direction, disclosure, and stepping   | `arrow-left`, `arrow-right`, `arrow-up`, `arrow-down`, `chevron-left`, `chevron-right`, `chevron-up`, `chevron-down` |
| Toolbar, menus, search, and filtering             | `search`, `list-filter`, `settings`, `ellipsis-vertical` (Android `⋮`), `ellipsis` (iOS `…`), `x`, `plus`            |
| Creation, editing, sharing, copying, and deletion | `square-pen`, `pencil`, `copy`, `share-2`, `trash-2`, `arrow-up-right`, `info`, `eye`, `eye-off`                     |
| Fullscreen, media, and notifications              | `maximize-2`, `minimize-2`, `play`, `pause`, `volume-2`, `volume-x`, `mic`, `bell`, `bell-off`                       |
| Workspace hubs and common objects                 | `message-circle`, `message-square`, `folder`, `folder-open`, `workflow`, `puzzle`, `monitor`, `users`, `file-text`   |
| Status and outcomes                               | `check`, `circle-check`, `clock`, `circle-alert`, `ban`                                                              |
