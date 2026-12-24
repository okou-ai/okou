# Okou Android Design System

This is the Android counterpart of the [Mobile Design System](../ios/mobile-design-system.md),
in the same structure, so a token, component or pattern sits in the same place in both
guides. Its executable foundations and shared components live in
[`android/core/ui/src/main/kotlin/ai/okou/android/designsystem`](../../android/core/ui/src/main/kotlin/ai/okou/android/designsystem)
(package `ai.okou.android.designsystem`). The user-observable contract of each screen stays
in the [Android design specification](../../android/design/README.md); this guide maps the
tokens, composables and patterns that implement it. Web owns the shared brand and color
definitions, iOS and Web own the information architecture, and Android owns its platform
mechanics on Material 3. A component reads semantic roles; it never picks palette stops on
its own.

## How the system is organised

The system has the same three layers as iOS: foundations, then components grouped by what
they do, then patterns. The source folders, the catalog's pages and this guide follow the same
groups.

| Layer       | What it holds                                         | Code                                                                                                                                                  | Catalog pages                                                                                       |
| ----------- | ----------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------- |
| Foundations | Color, type, shape, layout and motion tokens, icons   | `designsystem/foundations/` (`core/ui`)                                                                                                               | Color, Typography, Iconography, Materials & surfaces                                                |
| Components  | Reusable composables, grouped by what they do         | `designsystem/components/actions`, `selectionandinput`, `listsandrows`, `navigationandsearch`, `statusandfeedback`, `content`, `identity` (`core/ui`) | Actions, Selection & input, Lists & rows, Navigation & search, Status & feedback, Content, Identity |
| Patterns    | The product's assemblies of components on its screens | The owning feature in `app/` or `feature/*`                                                                                                           | Chat, Message cards & sheets, Sidebar, Sign-in & account, Connectors                                |
| Catalog     | The debug-only reference itself                       | `app/src/debug/kotlin/ai/okou/android/designsystem/catalog/`, one `Catalog<Page>.kt` per page                                                         | The index                                                                                           |

- A component goes in the group for what it does, not for the screen that first used it.
  System chrome is Material's own component, themed; it needs a wrapper only when several
  call sites share its Okou styling, and the wrapper then takes the name of the iOS component
  it stands for (`OkouChip` over `FilterChip`, `OkouSegmentControl` over `SegmentedButton`,
  `OkouActionButton` over `Button`, `OkouTopAppBar` over `TopAppBar`). A signature surface is built
  in the branded iOS look under its iOS name (`OkouChatRowLabel`, `OkouInsetGroup`,
  `OkouEmptyState`, `OkouBanner`), from Material parts where they fit. One file holds one
  component family; a file that gains a second family is split.
- Patterns have no code of their own in `designsystem/`. A reusable piece of a pattern
  becomes a component in its group first.
- The older shared composables at the root of `core/ui` (`ai.okou.android`) stay the
  features' entry points and now draw through the components: `SettingsGroup` and
  `SettingsSection` are `OkouInsetGroup` with `OkouSectionHeader` / `OkouSectionNote`,
  `OkouFilterChip` is `OkouChip`,
  `ContentEmpty` and `ContentReadFailure` are `OkouEmptyState`, and `SettingsModal` is the
  themed `ModalBottomSheet` with `OkouSheetDragHandle`. New code calls the components
  directly.

## Sources and ownership

| Layer                                   | Authority                                                                                                                                                                         | Android consumer                                                                                                                                  |
| --------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| Shared colors, light/dark, state layers | [`globals.css`](../../turbo/packages/ui/src/styles/globals.css) `--color-*` bindings, plus `sidebar-border` from [`index.css`](../../turbo/apps/platform/src/views/css/index.css) | `OkouColorTokens.generated.kt` ([`sync-design-tokens.py`](../../android/scripts/sync-design-tokens.py)), `OkouColors`, the Material `ColorScheme` |
| Workspace palettes                      | The shared workspace palette preference; seeds in [`generate.mjs`](../../android/scripts/theme/generate.mjs)                                                                      | `PaletteColorSchemes.kt` (`resolvePalette`)                                                                                                       |
| App fonts                               | `ios/Okou/Resources/Fonts/Geist.ttf` and `GeistMono.ttf`, copied into generated resources by `:core:ui`'s `generateBrandFonts` task                                               | `GeistFontFamily`, `OkouMonoFontFamily`, `okouTypography`, `OkouTextStyles`                                                                       |
| Native geometry and motion              | `foundations/OkouMetrics.kt`, `foundations/OkouMotion.kt`, named after iOS `OkouMetrics.swift`                                                                                    | `OkouSpace`, `OkouRadius`, `OkouControl`, `OkouIconSize`, `OkouAvatarSize`, `OkouElevation`, `OkouMotion`                                         |
| Typography and shapes                   | `foundations/OkouType.kt`                                                                                                                                                         | `MaterialTheme.typography`, `okouLargeTitle`, `okouTitle3`, `okouCallout`, `okouCode`, `OkouShapes`                                               |
| Product icons                           | Web's pinned `lucide-react`; the matching official `lucide-static` vectors, pinned with iOS                                                                                       | `foundations/icons.json`, [`sync-design-assets.py`](../../android/scripts/sync-design-assets.py), VectorDrawables in each module's `res/drawable` |
| Product brand assets                    | The Okou mark, launcher icon and workspace textures already in the app                                                                                                            | Entry screens, launcher, `WorkspaceLogo`                                                                                                          |
| Common components                       | The iOS component of the same name in `ios/Okou/DesignSystem/Components/<Group>/`                                                                                                 | `designsystem/components/<group>/`; the older `core/ui` root composables draw through them                                                        |
| Catalog                                 | `ios/Okou/DesignSystem/Catalog/OkouCatalog{Foundations,Components,Patterns}.swift`                                                                                                | `app/src/debug/kotlin/ai/okou/android/designsystem/catalog/`, page for page                                                                       |
| Feature composition                     | The owning feature                                                                                                                                                                | Inbox, conversation, composer, search, Settings                                                                                                   |

`OkouTheme` (`core/ui`, `OkouTheme.kt`) wires the layers together: it resolves the Material
scheme for the active palette and appearance, installs `OkouShapes`, the Geist
`okouTypography` and Material's standard motion scheme, provides `LocalOkouColors` for the
roles Material lacks, and wraps content in the shared button focus outline. Dynamic color is
off: the scheme never comes from the wallpaper.

Brand artwork keeps its approved shape, aspect ratio and colors. Do not redraw logos with
generic icons. Partner and connector logos keep their own artwork and licenses; the Lucide
pipeline is for product interface icons only.

## Principles

Okou is warm, clear and capable on Android as on iOS: the Web's Amber/Ink action pair,
Geist, Lucide at its native 2-unit weight, quiet neutral surfaces, and amber only for a
primary commitment. The specification's [design principles](../../android/design/principles.md)
govern trade-offs. Alignment restyles the features Android already has; it adds none. Five
rules decide where each piece comes from and how it looks:

1. **Pages copy iOS layout and hierarchy**: which controls exist and where, their order,
   grouping and sizes on the page, empty, loading and error presentation, and the hierarchy
   of copy.
2. **System chrome and behavior are Material 3, themed with Okou tokens** (Okou colors,
   Geist, Okou shapes and spacing): `Switch`, `Checkbox`, `RadioButton`, `Slider`,
   `ModalBottomSheet` with its drag handle, `AlertDialog`, `Snackbar`, `DropdownMenu`, date
   and time pickers, tabs and `TopAppBar`. Back is `arrow-left` with full predictive Back.
   The overflow is `⋮` (`okou_ic_more_vert`, Lucide `ellipsis-vertical`) wherever iOS draws
   `•••`, and an iOS `⌃⌄` pop-up button becomes a `DropdownMenu` opened from a
   `chevron-down` value. Platform mechanics stay Android's: sheet drag and scrim, ripple and
   state layers, 48 dp touch targets, IME, two panes at 840 dp and wider, and TalkBack
   semantics.
3. **Signature surfaces keep the branded iOS look, even where Material has an equivalent**:
   the composer, message bubbles and Markdown, model and mode chips, the floating top
   buttons, inset grouped rows (section headers and notes inset 16 dp, as in iOS Forms),
   chat rows, empty states, banners, cards, avatars and logo tiles. Type is Geist and Geist
   Mono, icons are Lucide, and the accent is amber, with dynamic color off.
4. **iOS glass becomes an opaque surface.** Nothing is blurred and no blur library is added;
   the study of the Claude, ChatGPT, Perplexity and Grok Android apps backs this choice.
5. **No shadows on controls.** Buttons, chips, fields, the composer and floating controls
   are flat, even over scrolling content. Elevation belongs to layers that float over
   content: menus, sheets and dialogs. The feedback card stays flat too.

A visible difference from iOS that follows from these rules is recorded under
[Platform and SDK exceptions](#platform-and-sdk-exceptions). Do not copy Apple materials or
SwiftUI APIs as Android rules; translate iOS values through the mapping in this guide.

## Foundations

Tokens every component is built from, in `designsystem/foundations/`.

### Color

`sync-design-tokens.py` reads `globals.css` (the `:root` and `[data-theme="dark"]` blocks and
the `@theme` `--color-*` bindings), adds the platform's `sidebar-border` and the raw
`state-layer`, and writes all 97 Web roles for both appearances into
`OkouColorTokens.generated.kt` (`OkouLightColorTokens`, `OkouDarkColorTokens`). It uses the
same parsing and sRGB mixing as `ios/scripts/sync-design-tokens.py`, so both native clients
read one set of values. `--check` fails when the generated file has drifted.

`OkouColors` (read through `LocalOkouColors.current`) carries those `tokens` plus the native
roles iOS adds, and builds the Material `ColorScheme` every stock component reads:

| Use                            | Web role                                                           | Android role / rule                                                                                                                                                                                                                   |
| ------------------------------ | ------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Page canvas, menus             | `background`, `popover`                                            | `background` / `surface`; in light `surfaceContainerLowest…surfaceContainer` are white, `surfaceContainerHigh` is `fillHover` and `surfaceContainerHighest` `fillSelected`. `surfaceTint` is the background, so elevation never tints |
| Main / supporting copy         | `foreground` / `muted-foreground`                                  | `onSurface` / `onSurfaceVariant`; supporting text never becomes disabled opacity                                                                                                                                                      |
| Brand CTA and Send             | `primary` + `primary-foreground`                                   | `primaryAction` amber with `onPrimaryAction` ink in both appearances (`primaryActionPressed` when pressed). Not a Material role; never white on amber                                                                                 |
| Material `primary`             | `foreground`                                                       | Ink, with the page as `onPrimary`: text actions, focus edges, the caret, selection controls, tab indicators and progress all draw ink, as iOS keeps them                                                                              |
| Neutral action color           | `foreground`                                                       | `secondary` is ink, `onSecondary` the page                                                                                                                                                                                            |
| Content hyperlinks             | `link`                                                             | `tertiary` (`tertiaryContainer` is 12 % link over the page)                                                                                                                                                                           |
| Field edge / hairline          | — / `border`                                                       | `outline` is `gray-600`, the first gray that keeps 3:1 on the page, for checkboxes and field focus; `outlineVariant` is the hairline of dividers, tables and picture frames. Controls, cards and chips have no edge                                                                         |
| Neutral fills on white         | `state-hover`, `state-selected`, `state-pressed` over `background` | `fillHover`, `fillSelected`, `fillPressed`; Material's `surfaceVariant`, `surfaceContainerHigh` and `secondaryContainer` / `surfaceContainerHighest` take them                                                                        |
| Control over a page            | `card`; `control-border` / `border`                                | `floatingControl`, a tonal fill between `gray-200` and `gray-300` (`gray-300` in dark), `floatingControlPressed` when pressed; `composerFill`, `cardFill`, `tonalFill` and `fieldFill` are the quieter steps. The same in every palette                                                                 |
| Placeholder text and its glyph | `gray-600`                                                         | `placeholder`, lighter than supporting text                                                                                                                                                                                           |
| A row's trailing value         | `gray-700`                                                         | `trailingValue`                                                                                                                                                                                                                       |
| A chat row's quiet marks       | `gray-500`                                                         | `quietMark`: under 3:1, so a mark never carries meaning alone                                                                                                                                                                         |
| Working and unread             | Web `RunningIndicator`'s `sky-600`                                 | `running` (#0084D1, both appearances): the spinner, the unread dot and Project badges. Amber stays for a commit                                                                                                                       |
| Grouped pages and sheets       | —                                                                  | `groupedBackground` (iOS `systemGroupedBackground`: #F2F2F7 light, black dark) under `groupedRow` cards (white / #1C1C1E)                                                                                                             |
| Stop                           | `interrupt`                                                        | `tokens.interrupt` coral fill with a white square                                                                                                                                                                                     |
| Delete, invalid input, failure | `destructive`                                                      | `error`; `errorContainer` is 12 % destructive over the page                                                                                                                                                                           |
| Swipe-action fills             | —                                                                  | `swipeNeutral` (`brand-dark-gray`), `swipeReadState` (`running`), `swipeDestructive` (system red); glyphs are white                                                                                                                   |
| Status green / orange          | —                                                                  | `success` / `warning`, iOS `OkouStatusColor`'s values; text or an icon must also name the state                                                                                                                                       |
| Played part of a voice clip    | —                                                                  | `voiceProgress`, iOS `systemPurple`                                                                                                                                                                                                   |
| Media controls over imagery    | —                                                                  | `mediaForeground` white, `mediaScrim` black, fixed in both appearances                                                                                                                                                                |
| Skeletons                      | `skeleton`                                                         | `tokens.skeleton`                                                                                                                                                                                                                     |
| Brand wash                     | `brand-subtle`                                                     | `primaryContainer`                                                                                                                                                                                                                    |

- **Palettes.** `OkouTheme(dark, palette)` resolves the Material scheme through
  `resolvePalette`: the default palette is `okouColors(dark).scheme`, Okou's own mapping of
  the Web roles; Golden Hour, Citrus Spark, Berry Blush, Cotton Sky, Blue Horizon, Daydream
  and Deep Lagoon stay Material Tonal Spot schemes (2021 specification, phone) generated from
  their seeds by `node scripts/theme/generate.mjs` (`--check` runs in CI).
  `LocalOkouColors` always provides the Okou roles, so a non-default palette changes only
  what reads the Material scheme. Dynamic color is off.
- **Appearance** follows the active workspace member's display mode (`OkouThemeMode`: light,
  dark or system); there is no separate brand dark palette.
- **Amber is not Material's `primary`.** Amber text or a focus edge on white cannot reach the
  4.5:1 that Material's `primary` must carry, so the scheme's `primary` is ink and amber is
  kept for a filled commit, as on iOS. A Material `Button` left at its defaults therefore
  draws ink. The amber commit comes from `OkouActionSurface` / `OkouActionButton`'s Primary
  treatment, or from `okouBrandColorScheme()`, which swaps amber in as `primary` for brand
  surfaces that carry no text on the page: Send and the mic, the voice hold and its waveform,
  and the running wave. Sign-in's Continue gets the same amber through the Clerk theme.

### Typography, layout and motion

Geometry is in dp and text in sp. Values follow the iOS names; where Material sets a platform
rule (48 dp targets, 16 dp compact margin, 56 dp one-line list items) Android keeps it.

| Foundation   | Rule                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| ------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Typeface     | Geist, a variable font on its `wght` axis (`GeistFontFamily`), and Geist Mono for code (`OkouMonoFontFamily`, used by `OkouTextStyles.code`, `bodyMono` and `captionMono`), both copied from the iOS fonts and licensed OFL-1.1. From API 29 each face is attached to the untouched `sans-serif` system fallback chain, so CJK and missing glyphs keep native weight matching; API 28 loads weighted typefaces                                                                                                                              |
| Type scale   | iOS's sizes in Material's slots, at Geist's 1.3 line height: `headlineMedium` 28, `titleLarge` 22, `okouTitle3` 20/26, `titleMedium` 17, `bodyLarge` 17, `okouCallout` 16, `bodyMedium` 15, `titleSmall` and `labelLarge` 15 medium, `bodySmall` 13, `labelMedium` 12, `labelSmall` 11, plus `okouLargeTitle` 34. Letter spacing 0; `headlineMedium`, `titleLarge` and `titleMedium` semibold; `titleSmall` and `labelLarge` medium; body and the small labels regular. Display, `headlineLarge` and `headlineSmall` keep Material's values |
| Text scaling | `sp` with Android's nonlinear font scaling to 200 %. Long text wraps or truncates with a way to see the rest; never shrink text to fit                                                                                                                                                                                                                                                                                                                                                                                                      |
| Spacing      | `OkouSpace`: hairline 0.5, 1, 2, 3, `xs` 4, 6, `sm` 8, 10, `md` 12, `lg` 16, `xl` 20, `xxl` 24, `xxxl` 32, `section` 40, `hero` 48                                                                                                                                                                                                                                                                                                                                                                                                          |
| Radius       | `OkouRadius`: inline code 4, thumbnail 6, small 8, control 14, chat 16, card 20, grouped card 26, sheet 28. `OkouShapes` gives Material extraSmall 14 (text fields, menus, snackbars, tooltips), small 8, medium 16, large 20 and extraLarge 28 (sheets, dialogs); capsules stay `CircleShape`                                                                                                                                                                                                                                              |
| Controls     | `minimumTarget` 48 (iOS 44); one-line composer 48; large control 52; inbox row `listRow` 48; grouped row 56 (Material one-line; iOS 52); status column 22; row leading slot 28; chip 36; segment 48; logo tile 44 / 64 with a 32 add control; unread dot 8; inline action 36; message action pitch 32; empty-state mark 52 and width 300; media tile 200 × 180; result width 400 at 16:9; dictation waveform 28 tall (3 bars, 2 gaps)                                                                                                       |
| Layout       | `pageInset` 16, Material's compact margin (iOS uses 24), and `pageInsetWide` 24 from 600 dp; readable width 440; content caps and pane rules in [Layout and navigation](../../android/design/shared/layout-and-navigation.md)                                                                                                                                                                                                                                                                                                               |
| Icons        | Lucide 24-unit paths with a 2-unit stroke, 20 dp intrinsic size; explicit sizes follow the [role table](#iconography)                                                                                                                                                                                                                                                                                                                                                                                                                       |
| Motion       | `OkouMotion`: press 150 ms, transition 250 ms, Material standard easing (0.2, 0, 0, 1), `disclosure()` a no-bounce spring, greeting words 720 ms / 70 ms apart / 14 dp rise / 8 dp blur, shimmer 1.6 s, running breath 2.4 s, spinner turn 1 s. `composer()` 220 ms and `send()` 200 ms (0.2, 0.4, 0.4, 1) belong to the composer. Android chrome alone takes `chromeMillis` 200 ms and the standard, decelerate and accelerate easings, and `page()` 360 ms (0.35, 0, 0.1, 1) for the page slide. A pressed floating control gives to `pressedScale` 95 %. When each applies: `android/design/shared/motion.md`. Reduced motion is `rememberReducedMotion()`: the system animator scale at 0                                                                     |
| Elevation    | No shadow on controls: buttons, chips, fields, the composer and floating controls are flat, even over scrolling content, and so is the feedback card. Only Material's floating layers (menus, sheets, dialogs) keep their elevation. `OkouElevation` holds iOS's floating-panel and segment shadow values for reference; nothing draws them                                                                                                                                                                                                 |
| Haptics      | `rememberOkouHaptics()` (`OkouHaptics.kt`) for iOS's committed moments: send, stop, selection, success, error and record start, under the phone's own setting. Long press and the swipe threshold (`GestureThresholdActivate`) stay the platform's                                                                                                                                                                                                                                                                                          |

An icon beside text is decorative (`contentDescription = null`); an icon-only control carries
a localized label. Keep keyboard type, IME composition, focus restoration and native dismissal
with their owning input.

#### Type roles

Each iOS role takes the Material slot that plays it, at the iOS size. The size follows from
the role, never the other way round.

| iOS style   | Size    | Android slot                                     | In Okou                                                                                   |
| ----------- | ------- | ------------------------------------------------ | ----------------------------------------------------------------------------------------- |
| Large title | 34      | `okouLargeTitle` (no Material slot)              | Not used on a page yet                                                                    |
| Title       | 28      | `headlineMedium`                                 | Entry and new-chat welcome titles                                                         |
| Title 2     | 22      | `titleLarge`                                     | Compact dialog, entry and welcome titles                                                  |
| Title 3     | 20      | `okouTitle3` (no Material slot)                  | A card or panel that is the page's subject                                                |
| Headline    | 17      | `titleMedium`                                    | `TopAppBar` and sheet titles (iOS's inline title), the workspace name, empty-state titles |
| Body        | 17      | `bodyLarge`                                      | Messages, the composer, row titles                                                        |
| Callout     | 16      | `okouCallout` (no Material slot)                 | Transcript card titles                                                                    |
| Subheadline | 15      | `bodyMedium`; `titleSmall` / `labelLarge` medium | Supporting lines, feedback text; button, chip and menu labels                             |
| Footnote    | 13      | `bodySmall`                                      | Metadata, timestamps, status lines, section notes                                         |
| Caption     | 12 / 11 | `labelMedium` / `labelSmall`                     | Badges, counts                                                                            |

`labelLarge` (15 medium) labels buttons, chips and menu items. The iOS rules carry over:
build a surface on one set of neighbours, at most three sizes; let weight (semibold heading,
medium label, regular text) and color (`onSurface`, `onSurfaceVariant`) make the hierarchy
within a size; keep sentences at `bodySmall` or larger and prefer `bodyMedium` or
larger for CJK reading text.

### Iconography

Product icons are Lucide, the set Web and iOS use.

- `sync-design-assets.py` reads `foundations/icons.json`, which maps each module's drawable
  resource names to Lucide names (134 drawables in `core/ui`, `core/media`, `core/markdown`,
  `app` and four feature modules: artifacts, remote-devices, workflows and settings). It refuses to run unless the library, version (1.49.0),
  integrity, stroke width and intrinsic size equal the iOS manifest, downloads
  `lucide-static` from the npm registry over HTTPS (or takes `--archive`), verifies its
  SHA-512, and writes each glyph as a VectorDrawable: a 24-unit viewport, 20 dp intrinsic
  size, 2-unit stroke with round caps and joins, tinted by the composable. A drawable that
  was `android:autoMirrored` keeps it. It also copies the ISC license to
  `app/src/main/assets/licenses/Lucide-LICENSE.txt`. `--check` fails on any drift.
- Resource names did not change, so call sites keep their references and the Material-era
  names now hold Lucide glyphs: `okou_ic_filter_list` is `list-filter`, `ic_edit_square`
  `square-pen`, `okou_ic_chat` `message-circle`, `okou_ic_expand_more` `chevron-down`,
  `okou_ic_arrow_back` `arrow-left`, `ic_volunteer_activism` `hand-heart`, `okou_ic_more_vert`
  `ellipsis-vertical` (the `⋮` overflow). The manifest is the map; the specification names
  icons by their Lucide name.
- Transformed SVG groups fail the script. iOS's per-glyph `opticalScales` (the pencil at 0.8)
  are not ported, so Android's pencil draws at full size.

| Role                                 | Token (`OkouIconSize`)                                        | Use                                                    |
| ------------------------------------ | ------------------------------------------------------------- | ------------------------------------------------------ |
| Menu item                            | `menu` 20 dp                                                  | Anchored menu leading icons                            |
| Icon-only toolbar or floating action | `toolbar` 20 dp                                               | In a separate 48 dp target                             |
| Labeled row                          | `standard` 20 dp                                              | Settings rows, chat-row marks, the status column glyph |
| Supporting inline / reference        | `inline`, `reference` 16 dp                                   | Status lines, reference chips                          |
| Disclosure / accessory               | `accessory` 16 dp                                             | A hint beside a labeled action                         |
| Badge                                | `badge` 14 dp; `runningIndicator` 14, `runningBadge` 10       | Overlays and the running spinner                       |
| Feature artwork / media overlay      | `large` 24 / `mediaOverlay` 32 dp                             | Card or media artwork                                  |
| Empty state / file preview           | `emptyState` 24 (on a 52 dp circle) / `filePreview` 48 dp     | Placeholder artwork                                    |
| Marks                                | `toolbarMark` 18, `providerMark` 20, `partnerLogo` 24 / 36 dp | Model and partner marks                                |

- Glyph size and touch target are separate choices: a 20 dp glyph sits in a 48 dp target.
  `Icon(painterResource(…))` without a size modifier draws the 20 dp intrinsic size; call sites
  that still pass 24 dp scale the stroke by 1.2× and move to the role sizes when revised.
- Resting navigation icons are `onSurface`; brand color is reserved for emphasis.
- Running the script and naming new resources are covered in
  [Android development](android-development.md#interface-icons).

### Materials and surfaces

- **Page** canvas is `background`, white as on the web; cards and menus are white too. The
  inbox stands on the Web's warm `sidebar` ground, as on iOS, and its search on the page.
- **Fills on white are neutral.** Tiles, placeholders and selected rows use `fillHover` /
  `fillSelected` (Material's `surfaceContainerHigh`, `secondaryContainer`), never the warm
  `muted` or `control-surface`.
- **Opaque surfaces stand in for iOS glass.** Android has no system glass material and Okou
  adds no blur, so a control that floats over content is `OkouFloatingSurface`: a flat
  circle (a capsule when wider) in the tonal `floatingControl` fill, with no edge and no
  shadow, at the 48 dp target. The step in tone does the work of the glass and its rim. The
  inbox header's switcher circle and list menu, the bottom bar's New chat capsule and search
  circle, the search bar, the chat page's Back and `⋮`, and the reading-jump pill all use
  it. There is no veiled variant: an opaque surface reads on any backdrop, photos included.
- **Tone carries the shape, not a line.** Controls, cards, chips, fields and banners have no
  outline: a page of outlined parts reads as a wireframe, and the Claude, ChatGPT and Gemini
  Android apps separate theirs by fill. Use the role made for the part: `floatingControl`
  over a page, `composerFill` for the composer, `cardFill` for a card and a chip,
  `tonalFill` for a secondary button, a track and a banner, `fieldFill` for a field, a tile
  and a code block. `floatingControl` keeps at least 1.09:1 on the page, the sidebar and the
  grouped ground in both appearances and all eight palettes (`PaletteColorsTest`); its glyph
  or label identifies it at 4.5:1. A line stays only where it carries meaning: photos and
  picture frames, tables, dividers, a field's focus and error, a selection ring and keyboard
  focus.
- **A prompt on a floating capsule** (the inbox's New chat) uses the `placeholder` grey for
  its label and `square-pen` glyph, as an empty input's placeholder does.
- **Floating panels** (the composer's `/` and `@` suggestions, iOS `OkouFloatingPanelStyle`)
  take the `floatingControl` fill at the card radius (20), with no edge and no shadow.
- **Grouped pages and sheets** (Settings, the shared adaptive panel, the catalog index)
  stand on `groupedBackground`, which reaches under the system bars, with a top bar of the
  same color and no divider. Their cards are `OkouInsetGroup`: `groupedRow` at iOS 26's
  26 dp corners, borderless and flat.
- **Sheets and dialogs** are Material's, opaque at every height, and keep Material's
  elevation as floating layers; there is no partial-detent glass to correct.
- **Edges under bars.** Android has no progressive edge blur and Okou draws none. Bars are
  opaque and page-colored, or the page shows between floating controls. Under floating
  controls (the chat list's header, the chat's header and its composer) a list runs on for
  32 dp behind them and dissolves into the ground on a smooth curve (`underFloatingBars`),
  gone where the bar's title ends: iOS's soft scroll edge without the blur. Settings and a
  sheet's body end at their bar, and fade over 16 dp there (`topScrollEdge`). A sheet's body
  stops above its margin and the gesture bar, so `bottomScrollEdge` fades its foot too.

## Components

Reusable composables, grouped by what they do. Each group is a folder in
`designsystem/components/` and a page of the catalog. Each component's KDoc states its iOS
counterpart and its numbers; this section says what each one is for.

### Actions

- **Buttons** are `OkouActionButton` (iOS `OkouButtonStyle`, `OkouFormControls.kt`) on
  Material's `Button`, `FilledTonalButton` and `TextButton`: Primary is amber with an ink
  label, Outline (iOS's name for the secondary treatment) an ink label on `tonalFill` with
  no line, and Text an ink text action. `isCompact = false` is the full-size button, 52 dp
  tall; compact ones are 48 dp. `isCapsule = false` takes iOS's 14 dp control radius. All
  are flat. A destructive label turns `error`; a pending button keeps its focus and place,
  reads as disabled and ignores presses; `leadingIcon` puts a 16 dp glyph 6 dp before the
  title. `OkouActionSurface` is the same frame around free content, and `ChatCardButton` the
  8 dp button of a chat card. Pressed, every one of them deepens its fill over
  `OkouMotion.press()`, under Material's ripple. A bare Material `Button` draws ink, not
  amber; use the Primary treatment for a commit.
- **Floating controls** (`OkouFloatingControls.kt`): `OkouFloatingIconButton` is Material's
  `FilledIconButton` on the floating surface, 48 dp with a 20 dp glyph and an explicit
  content description; `OkouFloatingCapsule` is a 48 dp capsule with a 20 dp leading glyph,
  a one-line `bodyLarge` prompt in `placeholder` grey, an optional trailing slot and the
  `Button` role. Both share `OkouFloatingControlDefaults`: the `floatingControl` fill, no
  edge or shadow, and the `state-pressed` layer under Material's ripple while the control
  gives to 95 % (still under reduced motion). Disabled keeps the fill and draws the content
  at 38 %. `Modifier.okouFloatingContainer()` is the same container for a mark that takes no
  touches of its own (the switcher's logo circle, a badge on a photo). `OkouFloatingGroup`
  draws it once behind related controls (the inbox's list menu and its way back to the
  chat), whose `grouped` surfaces show only their own press. A bar button in a top
  app bar stays a plain `IconButton`.
- **Close** is `OkouCloseButton` (iOS `OkouCloseButton` / `OkouCloseToolbarItem`): Lucide
  `x` at 20 dp in ink on Material's 48 dp `IconButton`, named Close, at the trailing end of a
  sheet's or viewer's top bar after its own actions. Sheets also close with system Back, a
  drag or the scrim.
- **Provider buttons** are `OkouProviderButton` (iOS `OkouProviderButtonStyle`): Material's
  `FilledTonalButton`, full width, 52 dp, on `tonalFill` at 14 dp and a Body medium ink
  title. Google and Apple are drawn by the Clerk SDK. The post-sign-in workspace picker
  draws the same style (`SessionProviderRow`, app).
- **Stop** is a solid `interrupt` circle (32 dp) with a 10 dp white square (2 dp corners) in
  a 48 dp target, as on Web and iOS (`ConversationStopButton`, app).
- **Swipe-action fills** say what kind of change it is: `swipeReadState` for read and
  unread, `swipeNeutral` for archive and restore and the Project New chat swipe; the glyph is
  white and the action shows no label. Delete is never a swipe on Android, so
  `swipeDestructive` is unused.

### Selection and input

- **Switches, checkboxes and radio buttons** are Material's. `Switch` takes
  `OkouSwitchDefaults.colors()`: the brand amber track (`primaryAction`) with a white thumb.
  `OkouCheckboxDefaults` is an ink box with a page-colored check (the unchecked edge is
  `outline`, which keeps 3:1), and `OkouRadioButtonDefaults` is ink.
  `OkouToggleRow` (the features' `SettingsSwitchRow` draws it) and `OkouChoiceRow` make the
  whole row the control, so the row gives the one ripple. `OkouCheckmark` is the iOS check
  (16 dp) in a reserved slot.
- **One choice from a list is a check row, never a radio button.** `OkouCheckRow` ends the
  chosen row in the iOS check and keeps the other rows' slot empty, on the white card of a
  sheet or a page; TalkBack still hears a radio button. A radio button is left only where iOS
  itself leads each option with a circle, the options of an elicitation form.
- **Value pickers** are `OkouValuePicker` / `OkouValuePickerRow` (iOS `okouValuePicker()`):
  the current value and a `chevron-down` in Body `trailingValue` at the row's trailing edge,
  opening Material's `DropdownMenu` (`WorkspaceMenu`) with the current option checked; focus
  returns to the row. Every iOS `⌃⌄` pop-up button lands this way.
- **Chips** are `OkouChip` in a `WorkspaceFilterRow` (iOS `OkouChipRail`): Material's
  `FilterChip` drawn as a 36 dp capsule on `cardFill` with no line and a supporting-text
  label (`labelLarge`, 16 dp from each end). Selected, it steps to `gray-300` and the text
  color at the same weight, so selecting never widens it. Flat in every state; Material
  keeps its 48 dp target and focus. The rail scrolls out to the screen edges with its first
  chip on the content edge, fades at an edge that hides more, and brings the chosen chip
  into view. The features' `OkouFilterChip` is the same chip.
- **Segments** are `OkouSegmentControl` (iOS `OkouSegmentControl`): Material's single-choice
  `SegmentedButton`s as one full-width 48 dp capsule track in `tonalFill`, the selected
  segment inset 2 dp in `segment-selected`; no check mark, seams or shadow (iOS's 1.5 dp
  lift is dropped).
- **Text fields** are Material outlined fields (`OkouOutlinedTextField`,
  `OkouOutlinedSecureTextField`, `OkouOutlinedSelectionField`) at iOS's 14 dp control
  radius, with an above-field label and a reserved supporting line. At rest they are a
  `fieldFill` surface with no line; focus draws the 2 dp ink edge and an error the `error`
  one. The caret is ink.
- **Add** is `OkouAddIndicator` (iOS `OkouAddIndicator`): `+` in a 32 dp `tonalFill` square
  (8 dp corners) that adds straight from a catalog card; once added it is a chevron with no
  edge and the whole card opens the item. The card owns the click and the accessible name.
- **The composer** is the branded `OkouComposerSurface` (app, `chat/OkouComposerSurface.kt`);
  see [Chat](#chat). Its `/` and `@` suggestions (`ComposerWorkflowPickerContent`,
  `ComposerMentionPickerContent`) are iOS's `OkouSuggestionPanel` and `OkouSuggestionRow`.
- **Placeholders** use `placeholder`, in the composer and on the New chat capsule alike.

### Lists and rows

- **Inset grouped lists** (`OkouGroupedList.kt`) are the iOS 26 inset grouped list, a
  signature surface built from Material parts: `OkouInsetGroup` is a flat `Card` in
  `groupedRow` at 26 dp corners on `groupedBackground`, 16 dp from the screen edge, with no
  border or shadow; `OkouListItem` is Material's `ListItem` as a grouped row (Body title,
  Footnote supporting text, content 16 dp inside the card and 15 dp above and below, a 28 dp
  leading slot with the title 12 dp after it). `OkouSectionHeader` (Subheadline medium in
  the text color) and `OkouSectionNote` (Footnote, muted) sit on the row text's 16 dp inset,
  as in iOS Forms; a control's explanation goes in the note, never in a row.
  `OkouInsetDivider` runs from the titles' edge to 16 dp short of the card's edge: one of
  `DividerInset` (text alone), `DividerInsetWithLeading` (a 28 dp slot) or
  `DividerInsetWithAccount` (a 40 dp mark), and one inset per card. `OkouGroupedItem` is one
  row's slice of the same card for a lazy list.
- **Leading graphics follow the text**, as iOS's scaled metrics do. `okouLeadingSize` grows a
  size with the body style up to 1.6 times and never shrinks it; the leading slot, the row
  icons, the inbox's status column, emoji and trailing marks all take it, so an icon is never
  clipped and titles keep one edge at every text size.
- **One trailing chevron.** `OkouRowChevron` is 16 dp in `trailingValue` at the end of every
  row and card that opens a page, and does not scale. A chevron that turns to fold uses
  `okouFoldTurn`, on the same disclosure spring as the body under it.
  `okouRowClickable`, `okouRowToggleable` and `okouRowSelectable` give a row one ripple, one
  focus edge and one semantics node.
- **Row kinds**: `OkouValueRow` (a value in Body `trailingValue`, and the chevron when it opens
  a page) and the features' `SettingsRow`, whose value moves under the title at large text;
  `OkouToggleRow` (Material `Switch`; the whole row toggles), `OkouCheckRow` (the iOS
  checkmark for a single choice), `OkouActionRow` (a 48 dp action in a plain sheet;
  destructive turns red), and `OkouAccountRow` (a 40 dp mark, the name in Body medium and
  the email in Footnote).
  `OkouRowLabel`, `OkouRowLeading`, `OkouRowIcon`, `OkouRowValue`, `OkouRowChevron` and
  `OkouRowCheckmark` are their parts. The features' `SettingsGroup`, `SettingsSection` and
  `SettingsPickerRow` draw through them.
- **Inbox rows** share one layout, as the iOS sidebar draws them (`OkouChatRow.kt`): the
  status column, one body line of title, one trailing mark, 10 dp apart, at least `listRow`
  (48 dp) tall.
  - `OkouChatStatusColumn` is 22 dp wide: the chat's status emoji (the one emoji that starts
    its title, split off the title) or, without one, a quiet `message-circle` in `quietMark`.
    Android shows the column on every chat row, so titles always share one edge.
  - `OkouChatRowLabel` sets the title in `bodyLarge`, medium weight when unread.
  - `OkouChatTrailingMark` draws one mark centred in a 20 dp column so marks line up down the
    list: `OkouRunningSpinner` for working, a quiet `bell-off` for muted, the 8 dp `running`
    dot for unread, a `pencil` for a draft, the resting `pin` of a pinned chat. Glyphs are
    20 dp in `quietMark` (the row's content color when selected or disabled).
    `OkouChatTrailing.of(…)` picks the first state in the Web's order: working, muted,
    unread, draft, pinned.
  - Column and mark are hidden from TalkBack; the row's state description names the status
    emoji, then Muted or Unread, Has draft and Pinned, as iOS VoiceOver reads a chat.
  - One gap remains against iOS: the inbox resolves a muted chat before a working one, so a
    muted working chat shows the bell.
- **Project rows** put the folder (20 dp, `quietMark`) in the status column so the name
  starts on the chat titles' edge, and end with a 20 dp `chevron-down` in `quietMark` that
  points toward the reading direction while folded. A folded Project badges its folder at the
  top end with `OkouUnreadBadge` (the `running` dot) when a chat is unread, else
  `OkouRunningBadge` (a 10 dp spinner) when one works, each cut out by a page-colored ring.
- `OkouListDivider` is a 0.5 dp hairline between list sections.
- **Segmented lists** (tool directories, resource lists, Find messages, licenses) use
  `OkouSegmentedItem` and `WorkspaceToolDirectoryRow`, Material's segmented list items.

### Navigation and search

- **Top app bars** are `OkouTopAppBar` (iOS `OkouNavigationBar`): Material's small or
  centre-aligned `TopAppBar` on the page's own color with no divider, the title in
  `titleMedium` (iOS's inline Headline title), and bar buttons as plain 48 dp `IconButton`s
  with 20 dp Lucide glyphs in `onSurface` (`OkouTopAppBarIconButton`). Back is
  `OkouNavigationBackButton`: Lucide `arrow-left`, auto-mirrored, on system Back's target,
  with predictive Back. The features' `WorkspaceDetailTopBar` uses the same defaults; the
  chat page draws its Back and `⋮` as floating circles.
- **The overflow** is `⋮` (`okou_ic_more_vert`, Lucide `ellipsis-vertical`) wherever iOS
  draws `•••`. It opens Material's `DropdownMenu` (`WorkspaceMenu`): the theme's menu shape
  (14 dp) and white surface with Material's menu elevation and no edge (in dark a menu is
  `gray-200`, a step above the page and the sidebar), leading icons, a check on the current
  choice and optional dividers. A menu opens from what it is attached to.
- **Sheets** are Material's `ModalBottomSheet` with `OkouSheetDefaults`: the grouped ground
  at 28 dp corners, `OkouSheetDragHandle` (Material's handle and 48 dp touch area drawn as
  iOS's 36 dp `gray-400` grabber, 8 dp from the edge above and the title below), and
  `OkouSheetTitle` in the inline title role. The shared adaptive panel (`SettingsSheet`) is
  this sheet on phones and a centred dialog in wide windows.
- **A sheet has one left edge.** Cards, fields and buttons sit 16 dp in; the title, section
  headers, row text and notes all start 32 dp in, on the text inside the cards. Rows never lie
  on the grouped ground: `SettingsChoiceSheet` draws its options on one white card, and a sheet
  with content of its own puts its rows in `SettingsGroup`s.
- **The inbox header** (`WorkspaceListSearchToolbar`) is the workspace switcher at the start
  and the list menu at the end; see [Inbox](#inbox-the-ios-sidebar).
- **Search** is `OkouSearchBar` (iOS `OkouSearchBar`): Material's search-bar input capsule
  on the floating controls' fill, where iOS draws glass, flat, 48 dp, with the 20 dp
  `search` glyph and prompt in `placeholder` grey. `OkouSearchSectionTitle`,
  `OkouSearchResultRow` and `OkouSearchResultSupporting` draw iOS's plain result list (rows
  on the page, a hairline under each, no cards). Workspace search opens in place over the
  inbox header rather than in a sheet: Back (`WorkspaceSearchBackButton`) takes the header's
  leading slot and the field grows across the header while both fade in, over
  `OkouMotion.transitionMillis`, and the header's switcher and menu fade out. The category
  chips below are `OkouChip`s: All, Chats, Messages, Artifacts, Workflows, Connectors,
  Computers. Focus, IME and return rules are in [Workspace
  search](../../android/design/features/workspace-search.md).

### Status and feedback

- **A working chat** uses `OkouRunningSpinner`: a 14 dp `running` arc over 28 % of a circle on
  a 20 % track of the same blue, one turn per second (`OkouMotion.runningSpinMillis`). It is
  Material's determinate circular indicator turned on the frame clock, so every spinner turns
  in phase, as iOS's shared clock does; under reduced motion it holds still as a 70 % arc
  from the top.
- **The running wave** uses `drawOkouRunningIndicator`, the Web's breathing sky dot with a ring
  that spreads once per 2.4 s cycle on one shared clock; a list can trail it row by row.
- **Unread** is the 8 dp `running` dot, never amber; on a glyph it is `OkouUnreadBadge`.
- **Feedback** is `WorkspaceFeedbackHost`: Material's `SnackbarHost` queue and timing (five
  seconds, extended by the system's accessibility timeout; a message with a ✕ stays until it
  is dismissed) drawn as iOS's `ChatFeedbackSurface`: a flat card in the `floatingControl`
  fill at the card radius (20), with no line; an optional 16 dp muted glyph, one Subheadline
  medium line, an optional semibold ink text action and a 16 dp ✕.
- **Banners** are `OkouBanner`: a status line in a screen's flow, a `tonalFill` card at the
  chat radius (16) with a 16 dp glyph, one Footnote sentence, at most a couple of
  Footnote-semibold ink actions (`OkouBannerAction`) and an optional ✕. Never red, never a
  coloured fill.
- **Empty and failed screens** are `OkouEmptyState`: a 24 dp muted glyph on a 52 dp
  `state-hover` circle, a 17 sp medium title and a 15 sp muted description, at most 300 dp
  wide, and one or two compact tonal actions. A failed read is not an alarm, so it is never
  red. The features' `ContentEmpty` and `ContentReadFailure` draw through it.
- **Inline loading and errors** are `OkouLoadingRow` (a small muted spinner and what is
  loading) and `OkouLoadErrorRow` (one muted sentence and a quiet ink Try again).
- **Skeletons** are `OkouSkeletonBlock` / `OkouSkeletonLine` in the Web's `skeleton` grey,
  shimmering as one with `okouShimmer`: a soft band of the page's ground, slanted 12°, crosses
  every block together every 1.6 s, drawn in window coordinates so separate blocks share the
  band. Under reduced motion nothing travels: the blocks breathe 1 → 0.7 over two seconds.
  `OkouChatSkeleton` is a chat while its first messages load: two exchanges, never a spinner
  in an empty page.
- **Usage** is `OkouUsageMeter`: the name, the remaining value in tabular digits (orange at
  25 % or less, "Limit reached" in red), a 6 dp capsule that fills with what is left, and the
  reset in Caption.
- **Dictation** draws `OkouLiveWaveform`: a 3 dp bar per level sample, 2 dp apart, gliding
  toward the leading edge and fading over its first 24 dp; static under reduced motion.
- **Progress** is `ContentReadProgress` / `OkouLinearProgressIndicator` (the top bar) and
  `OkouCircularProgressIndicator`.

### Content

- **Transcript cards** are `ChatCardSurface` (iOS `ChatCardSurface`): Material's `Card` on
  `cardFill` at 16 dp corners, with no edge or elevation. `ChatCardHeader` puts a 16 dp
  muted glyph on the title's first line, the title in Callout medium and every detail line
  in muted Subheadline. `ChatCardSummary` keeps one line budget in every request state;
  `ChatActionCard` puts the actions in a 208 dp column beside the information from 608 dp of
  content width, below it when narrower; `ChatCardActions` lays them side by side when every
  label fits, else stacked.
- **Card buttons** are `ChatCardButton` (iOS `ChatCardButtonStyle`): amber primary, tonal
  standard and text detail on Material's buttons, 8 dp corners, 12 × 8 dp padding, a 44 dp
  control in a 48 dp target, a medium Subheadline label, no elevation.
- **Approval sheets** are `OkouApprovalSheet` on Material's `ModalBottomSheet`: the grouped
  ground, a centred title with a trailing close button, grouped `OkouApprovalSection`s 16 dp
  apart, and a pinned `OkouSheetActionDock`; `OkouApprovalDetailRow`,
  `OkouApprovalLinkRow` and `OkouApprovalStatusRow` are its rows.
- **Results and media**: `OkouResultCard` is the card heading over one 16:9 cover, at most
  400 dp wide, whose height never moves when the picture arrives; `OkouResultTile` fits a
  whole picture in a fixed 200 × 180 dp frame; `OkouPictureLoading` and `OkouPlayMark` are
  their loading state and video mark. `OkouActionTile`, `OkouMediaThumbnail`,
  `OkouSelectionMark` (amber with an ink check once picked) and `OkouImageStack` draw media
  strips and stacks.
- **Markdown and code** render in `core/markdown` (`MarkdownDocument`,
  `ConversationCodeReader`), specified in
  [Conversation content](../../android/design/features/conversation-content.md) and
  [Conversation cards](../../android/design/features/conversation-cards.md). Code cards and
  Markdown tables use 8 dp corners (`OkouRadius.small`) with a `gray-400` hairline, inline
  code chips 4 dp (`OkouRadius.inline`). Code's face is Geist Mono (`OkouTextStyles.code`);
  `MarkdownDocument` and `ConversationCodeReader` still name `FontFamily.Monospace` and
  should read `OkouMonoFontFamily`.

### Identity

- `OkouProfileAvatar` is the signed-in person: the account's own picture in a circle with a
  hairline edge so a light photo keeps its shape, as Web's `UserAvatar` (the picture Clerk
  makes for an account without an upload counts), or, when none loads, the account's initial
  in medium `brandText` at 36 % of the circle on `brandSubtle`, empty until the account has
  a name; decorative, since the button around it names the action. `okouAccountInitial(name,
  email)` takes the first letter of the name, else of the email.
- **Workspace logos** are iOS `OkouWorkspaceLogo`'s frame (`okouWorkspaceLogoShape`): a rounded square with corners a
  quarter of its size, on the neutral `state-hover` tile while an upload loads. `WorkspaceLogo`
  (app) draws the upload, or the Web's texture for the workspace with its initial, which also
  stands in for an upload that fails. In the inbox header the 28 dp logo is clipped to a circle,
  concentric in the 48 dp flat floating circle (`WorkspaceHeaderLabel`).
- `OkouLogoTile` is a partner or connector mark on a quiet square tile (44 dp on a card, 64
  dp on a detail page), its corner 27 % of the side, on `fieldFill`.
- **Okou's avatar** in the transcript is one idle animated vector (32 dp, 10 dp corners) that
  plays while visible. iOS's 21-mood rig (`OkouAvatar`) is not ported; the catalog shows the
  frames Android ships.

### Component index

Every iOS component and its Android counterpart, in the same groups. **Source** says where
each comes from: `Material 3 · <component>` is Material's component themed with Okou
tokens (system chrome, and signature surfaces built on a Material part);
`Okou · <iOS name>` is the iOS component rebuilt where Material has no part for it. Nothing
is invented for a feature Android does not have.

#### Foundations

| iOS                                                 | Android                                                                                                   | Source                                                    | Use / states                                         |
| --------------------------------------------------- | --------------------------------------------------------------------------------------------------------- | --------------------------------------------------------- | ---------------------------------------------------- |
| `OkouColor` / `OkouPlatformColor`                   | `OkouColorTokens` (generated), `OkouColors` via `LocalOkouColors`, `MaterialTheme.colorScheme`            | `Okou · OkouColor` mapped onto `Material 3 · ColorScheme` | Web roles, native roles, the Material mapping        |
| `Font.okou`                                         | `okouTypography(GeistFontFamily)`, `OkouTextStyles`, `OkouMonoFontFamily`                                 | `Material 3 · Typography` at iOS sizes                    | Geist and Geist Mono, iOS roles by slot              |
| `OkouMetrics`                                       | `OkouSpace`, `OkouRadius`, `OkouControl`, `OkouIconSize`, `OkouAvatarSize`, `OkouElevation`; `OkouShapes` | `Okou · OkouMetrics`; `Material 3 · Shapes`               | Geometry in dp                                       |
| `OkouMotion`                                        | `designsystem.foundations.OkouMotion`                                                                     | `Okou · OkouMotion` on Material's standard motion scheme  | Timing, easing, springs                              |
| `OkouSurfaceStyle`                                  | `OkouInsetGroup` with the card color and card radius; `ChatCardSurface`                                   | `Material 3 · Card`                                       | A card on the page canvas                            |
| `OkouIcon`, `OkouToolbarIcon`, `Label(okouSymbol:)` | `Icon(painterResource(…))` with the Lucide drawables, sized by `OkouIconSize`                             | `Material 3 · Icon` with Lucide assets                    | Labels, menu and button roles kept                   |
| `OkouGlassControl`                                  | `OkouFloatingSurface`, `OkouFloatingIconButton`                                                           | `Material 3 · FilledIconButton`, `Surface`                | Opaque tonal circle or capsule, no edge or shadow    |
| `OkouGlassPrompt`                                   | `OkouFloatingCapsule`                                                                                     | `Material 3 · Surface`                                    | Placeholder-grey prompt that opens an input          |
| `OkouFloatingPanelStyle`                            | The composer's suggestion panel                                                                           | `Okou · OkouFloatingPanelStyle`                           | Floating fill, card radius, no edge or shadow        |
| `okouGroupedBackground()`                           | `groupedBackground` + `groupedRow`, `OkouInsetGroup`                                                      | `Okou · okouGroupedBackground()`                          | Grouped page ground and cards                        |
| `okouSheetBackground()`                             | `OkouSheetDefaults.containerColor`; Material sheets are opaque                                            | `Material 3 · ModalBottomSheet`                           | The grouped ground in sheets                         |
| `OkouWordmark`                                      | `OkouWordmark`, 96 dp wide on every page before the app itself                                            | `Okou · OkouWordmark`                                     |                                                      |
| `OkouAuthTheme`                                     | The Clerk Android SDK, themed through `MaterialTheme` roles                                               | `Material 3 · ColorScheme`, through the Clerk SDK         | SDK-owned authentication                             |

#### Actions

| iOS                                             | Android                                                                                    | Source                                                | Use / states                                                                        |
| ----------------------------------------------- | ------------------------------------------------------------------------------------------ | ----------------------------------------------------- | ----------------------------------------------------------------------------------- |
| `OkouButtonStyle`                               | `OkouActionButton`, `OkouActionSurface`; `ChatCardButton` in cards                         | `Material 3 · Button`, `FilledTonalButton`, `TextButton` | Amber primary, tonal secondary, ink text; compact, capsule, destructive, pending    |
| `OkouCloseButton`, `OkouCloseToolbarItem`       | `OkouCloseButton`                                                                          | `Material 3 · IconButton`                             | Lucide `x`, trailing end of the bar                                                 |
| `OkouProviderButtonStyle` / `OkouProviderLabel` | `OkouProviderButton`                                                                       | `Material 3 · FilledTonalButton`                      | Tonal fill, 14 dp, 52 dp                                                            |
| `OkouSwipeTint`                                 | `swipeNeutral`, `swipeReadState`, `swipeDestructive` in the row swipe (`ChatRowSwipe`)     | `Okou · OkouSwipeTint`                                | White glyph on the action's fill                                                    |
| Composer Stop                                   | `ConversationStopButton` (app)                                                             | `Okou · composer Stop`                                | Interrupt circle with a white square                                                |

#### Selection and input

| iOS                                         | Android                                                                              | Source                                                | Use / states                                              |
| ------------------------------------------- | ------------------------------------------------------------------------------------ | ----------------------------------------------------- | --------------------------------------------------------- |
| `OkouTextFieldStyle`                        | `OkouOutlinedTextField`, `OkouOutlinedSecureTextField`, `OkouOutlinedSelectionField` | `Material 3 · OutlinedTextField`                      | Resting, focused, error, disabled; 14 dp; no line at rest |
| `okouValuePicker()`                         | `OkouValuePicker`, `OkouValuePickerRow`; the features' `SettingsPickerRow`           | `Material 3 · ListItem` + `DropdownMenu`              | Value and `chevron-down` in `trailingValue`               |
| System `Toggle`                             | `OkouToggleRow`, the features' `OkouSwitch`                                          | `Material 3 · Switch`                                 | Row-owned; amber checked track, white thumb               |
| Selection buttons                           | `OkouCheckboxDefaults`, `OkouRadioButtonDefaults`, `OkouChoiceRow`, `OkouCheckmark`  | `Material 3 · Checkbox`, `RadioButton`                | Ink; row-owned                                            |
| System `DatePicker` (time)                  | `OkouTimePickerDialog`                                                               | `Material 3 · TimePicker`                             | Ink selection; typed fields where the dial does not fit   |
| `OkouComposerModelMark`                     | The model mark in the composer (`ComposerActions.kt`, app)                           | `Okou · OkouComposerModelMark`                        | Opens the model settings; warning badge                   |
| `OkouChip` / `OkouChipRail`                 | `OkouChip`, `OkouChipLabel`, `WorkspaceFilterRow`; the features' `OkouFilterChip`    | `Material 3 · FilterChip`                             | Capsule on `gray-50`, selected in `state-selected`        |
| `OkouSegmentControl`                        | `OkouSegmentControl`                                                                 | `Material 3 · SegmentedButton`                        | 48 dp tonal track, selected inset 2 dp, flat              |
| `OkouAddIndicator`                          | `OkouAddIndicator`                                                                   | `Okou · OkouAddIndicator`                             | `+` in a 32 dp square, then a chevron                     |
| `OkouNameDialog`                            | `RenameTextField` in the shared adaptive panel (`SettingsModal`)                     | `Material 3 · OutlinedTextField` in a sheet or dialog | Trimmed, required, length-limited name                    |
| `OkouComposerSurface`                       | `OkouComposerSurface`, `ChatComposerField` (app)                                     | `Okou · OkouComposerSurface`                          | Capsule at one line, 28 dp open, tonal fill, flat         |
| `OkouSuggestionPanel` / `OkouSuggestionRow` | `ComposerWorkflowPickerContent`, `ComposerMentionPickerContent` (app)                | `Okou · OkouSuggestionPanel`                          | `/` workflows and `@` mentions above the composer         |

#### Lists and rows

| iOS                                        | Android                                                                                | Source                                                 | Use / states                                     |
| ------------------------------------------ | -------------------------------------------------------------------------------------- | ------------------------------------------------------ | ------------------------------------------------ |
| Inset grouped `List` / `Form`              | `OkouInsetGroup`, `OkouListItem`, `OkouInsetDivider`; the features' `SettingsGroup`    | `Material 3 · Card` + `ListItem` + `HorizontalDivider` | 26 dp cards on the grouped ground                |
| `OkouRowLabel`                             | `OkouRowLabel`, `OkouRowLeading`, `OkouRowIcon`                                        | `Okou · OkouRowLabel`                                  | 28 dp (or 40 dp) leading slot, title 12 dp after |
| `OkouValueRow`                             | `OkouValueRow`, `SettingsRow`, `OkouRowValue`, `OkouRowChevron`                        | `Material 3 · ListItem`                                | Value in Body `trailingValue`                    |
| Checkmark rows                             | `OkouCheckRow`, `OkouRowCheckmark`                                                     | `Material 3 · ListItem`                                | Selectable as a radio                            |
| `okouSectionHeader()`, `okouSectionNote()` | `OkouSectionHeader`, `OkouSectionNote`; the features' `SettingsSection`                | `Okou · okouSectionHeader()`                           | On the row text's 16 dp inset                    |
| `OkouChatRowLabel` / `OkouChatStatusMark`  | `OkouChatRowLabel`, `OkouChatStatusColumn`, `OkouChatTrailingMark`, `OkouChatTrailing` | `Okou · OkouChatRowLabel` on `Material 3 · ListItem`   | Status column, one title line, one trailing mark |
| `OkouListDivider`                          | `OkouListDivider`                                                                      | `Material 3 · HorizontalDivider`                       | 0.5 dp hairline                                  |
| `OkouActionRow`                            | `OkouActionRow`                                                                        | `Okou · OkouActionRow`                                 | 48 dp action in a plain sheet                    |
| `OkouAccountRowLabel`                      | `OkouAccountRow`                                                                       | `Material 3 · ListItem`                                | 40 dp mark, name and email                       |
| —                                          | `OkouSegmentedItem`, `WorkspaceToolDirectoryRow`                                       | `Material 3 · SegmentedListItem`                       | Segmented directory rows                         |
| `OkouSurfaceStyle`                         | `OkouSurfaceCard`, `okouSurfaceCardSlice` for lazy lists                               | `Material 3 · Card`                                    | Card on the page canvas; tonal, 20 dp            |
| `ComposerConnectorDirectory` card          | `OkouDirectoryCard`, `OkouDirectoryCardSkeleton`                                       | `Material 3 · Card`                                    | 44 dp tile; `+`, or a chevron once added         |

#### Navigation and search

| iOS                      | Android                                                                                                                  | Source                               | Use / states                                                               |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------ | ------------------------------------ | -------------------------------------------------------------------------- |
| `OkouNavigationBar`      | `OkouTopAppBar`, `OkouTopAppBarIconButton`, `OkouNavigationBackButton`; the features' `WorkspaceDetailTopBar`            | `Material 3 · TopAppBar`             | Page-colored, no divider, `titleMedium`, `arrow-left` with predictive Back |
| `•••` menu               | `okou_ic_more_vert` opening `WorkspaceMenu`                                                                              | `Material 3 · DropdownMenu`          | `⋮` overflow; 14 dp, white, no edge, Material's menu elevation             |
| Sheet chrome             | `SettingsSheet`, `SettingsChoiceSheet`; `OkouSheetDefaults`, `OkouSheetDragHandle`, `OkouSheetTitle`                     | `Material 3 · ModalBottomSheet`      | Grouped ground, iOS grabber, inline title                                  |
| `OkouSearchBar`          | `OkouSearchBar`; `WorkspaceSearchField`, `WorkspaceSearchInput`                                                          | `Material 3 · SearchBar` input field | Floating fill, `placeholder` glyph and prompt                              |
| `OkouSearchPage`         | Workspace search in place over the inbox header (`WorkspaceListSearchToolbar` + `WorkspaceSearchPane`)                   | `Okou · workspace search`            | In place, not a sheet (exception)                                          |
| `ChatSearchView` results | `OkouSearchSectionTitle`, `OkouSearchResultRow`, `OkouSearchResultSupporting`, `OkouSearchResultMetadata`                | `Material 3 · ListItem`              | Plain rows, a hairline under each                                          |

#### Status and feedback

| iOS                                      | Android                                                                                    | Source                                                      | Use / states                                        |
| ---------------------------------------- | ------------------------------------------------------------------------------------------ | ----------------------------------------------------------- | --------------------------------------------------- |
| `OkouThinkingMark`                       | The conversation's hollow four-petal Okou mark (app)                                       | `Okou · OkouThinkingMark`                                   | Current activity                                    |
| `OkouRunningIndicator`                   | `drawOkouRunningIndicator`; `ChatRunningWave` (app)                                        | `Okou · Running indicator`                                  | Breathing sky dot on one shared clock               |
| `OkouRunningSpinner`                     | `OkouRunningSpinner`                                                                       | `Material 3 · CircularProgressIndicator` on the frame clock | Turning arc in phase; still under reduced motion    |
| `OkouRunningBadge`, `OkouUnreadBadge`    | `OkouRunningBadge`, `OkouUnreadBadge`                                                      | `Okou · OkouRunningBadge`; `Material 3 · Badge`             | On a folded Project's folder; unread wins           |
| `OkouLoadErrorRow` / `OkouLoadingRow`    | `OkouLoadErrorRow`, `OkouLoadingRow`                                                       | `Okou · OkouLoadErrorRow / OkouLoadingRow`                  | Quiet, never red                                    |
| `OkouChatSkeleton` / `OkouSkeletonBlock` | `OkouChatSkeleton`, `OkouSkeletonBlock`, `OkouSkeletonLine`, `okouShimmer`                 | `Okou · OkouSkeletonBlock`                                  | `skeleton` grey, one shared shimmer                 |
| `OkouBanner`                             | `OkouBanner`, `OkouBannerAction`                                                           | `Okou · OkouBanner`                                         | Status or problem; tonal card                       |
| Attention labels                         | `OkouAttentionLabel`                                                                       | `Okou · OkouAttentionLabel`                                 | Orange `triangle-alert`, words in ink               |
| `ChatFeedbackSurface`                    | `WorkspaceFeedbackHost`                                                                    | `Material 3 · Snackbar`                                     | Flat tonal card                                     |
| `OkouEmptyState`                         | `OkouEmptyState`, `OkouEmptyStateMark`; the features' `ContentEmpty`, `ContentReadFailure` | `Okou · OkouEmptyState`                                     | Glyph on a soft circle, title, description, actions |
| `OkouUsageMeter`                         | `OkouUsageMeter`                                                                           | `Okou · OkouUsageMeter`                                     | One remaining allowance                             |
| `OkouLiveWaveform`                       | `OkouLiveWaveform`                                                                         | `Okou · OkouLiveWaveform`                                   | Live dictation                                      |

#### Content

| iOS                                                                   | Android                                                                                                                                    | Source                                                | Use / states                                    |
| --------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------- | ----------------------------------------------- |
| `ChatCardSurface` / `ChatCardHeader` / `ChatCardSummary`              | `ChatCardSurface`, `ChatCardHeader`, `ChatCardDetails`, `ChatCardSummary`                                                                  | `Material 3 · Card`                                   | Card fill, 16 dp, no edge or elevation          |
| `ChatActionCard`                                                      | `ChatActionCard`, `ChatCardActions`                                                                                                        | `Okou · ChatActionCard`                               | Actions beside or below the information         |
| `ChatCardButtonStyle`                                                 | `ChatCardButton`                                                                                                                           | `Material 3 · Button`, `FilledTonalButton`, `TextButton` | Primary, standard, detail; destructive; pending |
| `OkouApprovalSheet` / `OkouSheetActionDock` / `OkouApprovalDetailRow` | `OkouApprovalSheet`, `OkouSheetActionDock`, `OkouApprovalSection`, `OkouApprovalDetailRow`, `OkouApprovalLinkRow`, `OkouApprovalStatusRow` | `Material 3 · ModalBottomSheet`                       | Grouped sections, pinned action dock            |
| `OkouInlineCodeChip`                                                  | Inline code in `core/markdown`                                                                                                             | `Okou · OkouInlineCodeChip`                           | 4 dp corners                                    |
| `OkouActionTile` / `OkouMediaThumbnail` / `OkouSelectionMark`         | `OkouActionTile`, `OkouMediaThumbnail`, `OkouSelectionMark`, `OkouImageStack`                                                              | `Okou · OkouActionTile / OkouMediaThumbnail`          | 88 dp media strip tiles                         |
| `OkouResultCard` / `OkouResultTile` / `OkouPreviewState`              | `OkouResultCard`, `OkouResultTile`, `OkouPictureLoading`, `OkouPlayMark`                                                                   | `Okou · OkouResultCard`                               | 16:9 cover; 200 × 180 tile                      |

#### Identity

| iOS                      | Android                                                                | Source                          | Use / states                                       |
| ------------------------ | ---------------------------------------------------------------------- | ------------------------------- | -------------------------------------------------- |
| `OkouAvatar`             | The idle animated reply avatar (app); the mood rig is not ported       | `Okou · OkouAvatar`             | Plays while visible                                |
| `OkouAgentAvatar`        | Not ported                                                             | —                               |                                                    |
| `OkouWorkspaceLogo`      | `okouWorkspaceLogoShape`; `WorkspaceLogo` (app)                        | `Okou · OkouWorkspaceLogo`      | Rounded square; upload or texture with the initial |
| `OkouProfileAvatar`      | `OkouProfileAvatar`                                                    | `Okou · OkouProfileAvatar`      | Photo, or initial on the `muted` fill              |
| `OkouWorkspaceMenuLogos` | Not needed: the switcher is the shared adaptive panel with 40 dp logos | —                               |                                                    |
| `OkouWorkspaceGlassLogo` | The inbox header switcher, `WorkspaceHeaderLabel` (app)                | `Okou · OkouWorkspaceGlassLogo` | Round 28 dp logo in a flat 48 dp circle            |
| `OkouLogoTile`           | `OkouLogoTile`                                                         | `Okou · OkouLogoTile`           | 44 / 64 dp partner tile                            |

#### Feature and catalog

| iOS                   | Android                                                                          | Source                           | Use / states                    |
| --------------------- | -------------------------------------------------------------------------------- | -------------------------------- | ------------------------------- |
| `NewChatGreeting`     | `ConversationGreeting` (app): the Okou avatar and words rising in as they unblur | `Okou · NewChatGreeting`         | 720 ms per word, 70 ms apart    |
| `ConnectorLogo`       | Connector logos in `feature/connectors` on `OkouLogoTile`                        | `Okou · ConnectorLogo`           |                                 |
| `ResultStylesGallery` | The Content catalog page's result samples                                        | `Okou · ResultStylesGallery`     |                                 |
| Catalog               | `OkouDesignSystemCatalog` and the `Catalog<Page>` pages (debug)                  | `Okou · OkouDesignSystemCatalog` | See [The catalog](#the-catalog) |

## Patterns

How the product assembles components on its screens. The code stays with the owning feature;
the specification chapter linked from each pattern is the contract.

### Chat

- **Chat header**: a floating round Back (`arrow-left`) at the start and the chat's floating
  `⋮` menu at the end, with no divider under the bar; the transcript passes behind them and
  dissolves there. The title (`titleMedium`), with the Project's name under it,
  stays between them, 12 dp after Back; the model stands in the composer, as on iOS. Share
  mode keeps a plain bar with ✕ and a divider.
  ([Conversation](../../android/design/features/conversation.md#transcript-and-app-bar))
- **Composer**: the branded iOS composer surface (`OkouComposerSurface`) on `composerFill`,
  the same focused or not, with no edge and no shadow, even over the transcript. At one line
  it is a 48 dp capsule with `+` and the trailing action flush at its ends. It opens while
  the editor has focus or the draft holds anything: 28 dp corners, the text across the full
  width at least two lines tall, 17 dp below the top and 62 dp above the bottom where the
  toolbar row sits. For You's direction editor opens it too (iOS `writesDirection`). It
  keeps the capsule in a short window (< 480 dp) or when less than 360 dp of the window
  shows above the keyboard. After `+` comes the chosen model's mark, which opens the model
  settings; the plain ink mic and the primary action always show together at the end.
  ([Composer](../../android/design/features/composer.md#input-layout))
- **The primary action** keeps one place and changes role in it: Send (an amber circle with
  an ink `arrow-up`, neutral while there is nothing to send), Stop (the `interrupt` coral
  circle with a white square), or accepting the suggested follow-up.
- **Reply forks, dictation, slash workflows and mentions** follow the composer chapter. The
  new-chat greeting (`ConversationGreeting`) runs on the iOS greeting tokens.

### Inbox (the iOS sidebar)

- **The inbox is workspace home and the chat pushes over it**, as iOS pushes the chat over the
  sidebar. System Back and predictive Back return to the inbox and reveal it live; there is
  no back-to-chat button. From 840 dp the inbox is the start pane beside the chat.
  ([Layout and navigation](../../android/design/shared/layout-and-navigation.md#window-and-pane-rules))
- **Header**: the workspace switcher top start (the 28 dp logo concentric in a 48 dp flat
  floating circle, the workspace name 12 dp beside it in `titleMedium`, one control that
  opens the switcher, as in Slack and on iOS) and one floating round list menu top end
  (`list-filter`).
  The menu is an icon on Inbox and names any other filter ("Unread"), so a filtered list never
  reads as missing chats. It holds the filters (Inbox, Unread, Archived, Muted), a divider,
  then Mark all as read and New Project. ([Inbox](../../android/design/features/inbox.md#home-toolbar))
- **Thumb-reach bottom bar**: the account's avatar (`OkouProfileAvatar` filling its own
  48 dp target, with no circle behind it) opens Settings on the start side. It shows an unread
  dot and announces `New version` for an
  [available update](../../android/design/features/app-updates.md#entry-and-presentation).
  The floating capsule with `square-pen` fills the middle. The floating circle on the end
  side opens search in place over the header. The bar floats 16 dp above the safe bottom,
  with Snackbars 8 dp above it. In a short window it sits inline at the start of the list.
  ([Inbox](../../android/design/features/inbox.md#bottom-bar))
- **Rows**: For You first (its `hand-heart` in the status column, a sky unread dot, a medium
  title while unread), then Projects, then chats; pinned chats lead their group. Chat rows are
  the status column, one title line and one trailing mark; Project rows badge their folder and
  end with a chevron that turns toward the reading direction as the Project folds. Row content
  starts on the header's edge.
- **Gestures**: long press (or right-click, or the keyboard context key) opens the row's
  menu. A right swipe marks read or unread on the sky fill; a left swipe archives or restores
  on the dark-gray fill; swipe actions are glyphs only. Delete stays in the menu and always
  confirms. ([Inbox](../../android/design/features/inbox.md#row-gestures-and-menu))

### For you

The inbox entry matches iOS: `hand-heart` in the status column, a medium title and the sky
unread dot while anything is unread. The page follows iOS `ForYouView` in
`foryou/ForYouDeck.kt` (`ForYouCover`, `ForYouDeckLayers`, `ForYouCardSurface`,
`ForYouCardLayout`, `ForYouOptionButton`, `ForYouDock`): the grouped ground warmed at the
top by a `brand-subtle` wash, one white card at the sheet radius in front of a receding deck
that casts no shadow, directions as buttons on a fill a step off the card, and a dock where
a chat keeps its composer. Only the front card can be read, and it stays until it is
handled: there is no paging or counter. The page keeps Android's small `TopAppBar`. The [For
You](../../android/design/features/for-you.md#detail-deck-and-dock) chapter is the contract.

### Sign-in and account

- **Sign-in** is one native flow in the full-screen entry layout, as on iOS: providers and
  email first, then a page for each step the account needs, with Continue in amber and an
  ink label. A step without a native page opens the Clerk Android SDK's own authentication
  view, themed with the Okou roles.
  ([Workspace](../../android/design/features/workspace.md#sign-in))
- **Choosing a workspace after sign-in** follows iOS: one full-width stack in which each
  invitation and workspace is its own neutral tonal button in iOS `OkouProviderButtonStyle`
  (`SessionProviderRow`: `tonalFill`, 14 dp corners, 52 dp tall), and the amber filled
  button only for the commit (creating a workspace).
- **Settings** opens from the inbox's account avatar. It is an iOS inset grouped page: the
  `groupedBackground` ground under the system bars, a `titleMedium` top bar of the same color
  without a divider, and borderless `OkouInsetGroup` cards at 26 dp corners, 16 dp from the
  edge (24 dp in wide windows) and 24 dp apart, with section headers and notes on the row
  text's 16 dp inset.
  ([Settings](../../android/design/features/settings.md#settings-layout))
- **Signing out asks first** in the shared confirmation dialog.

### Subscriptions and usage

Subscriptions, their limits, model usage and credits follow
[Models and usage](../../android/design/features/models.md). Each limit is one
full-width row in iOS's `OkouUsageMeter` layout (the name, what is left in tabular digits, a
capacity bar that turns orange at 25 % and red at the limit, the reset in Caption); the
component `OkouUsageMeter` draws the same.

### Connectors

The connector catalog is the Connectors category of workspace search, with its scope and
service categories in the category's secondary filter menu, and each service has its own
page, specified in [Connectors](../../android/design/features/connectors.md). Services show
their marks on `OkouLogoTile`s and add from the catalog with `OkouAddIndicator`; the remote
computer pages use `OkouSegmentControl`.

## Platform and SDK exceptions

The rules behind every exception are in [Principles](#principles): pages follow iOS, system
chrome is Material 3 themed with Okou tokens, signature surfaces keep the branded iOS look,
glass becomes an opaque surface, and controls are flat. Each item below is a visible
difference from iOS that follows from those rules or from an Android platform requirement.

- **Material system chrome, themed.** `Switch`, checkboxes, radio buttons, sliders, sheets,
  dialogs, Snackbars, menus, pickers, tabs and top app bars keep Material's form (for
  example the `Switch` thumb and track, the text field with its above-field label, the
  bottom sheet's drag handle), drawn in Okou colors, Geist and Okou shapes.
- **`⋮` instead of `•••`.** Every overflow is Android's vertical ellipsis
  (`okou_ic_more_vert`); iOS's `⌃⌄` pop-up buttons are `DropdownMenu`s from a
  `chevron-down` value.
- **Touch targets are 48 dp** (`OkouControl.minimumTarget`), not 44 pt. Glyphs stay 20 dp;
  floating controls, the one-line composer and inbox rows are 48 dp, grouped rows at least
  Material's 56 dp.
- **Ink `primary`.** Material's `primary` is ink in both appearances, so text actions, focus
  edges, the caret, tab indicators, progress, checkboxes and radio buttons draw ink, and a bare
  Material `Button` is ink. Amber stays the filled commit (`primaryAction`), as on iOS.
- **Fills instead of outlines.** iOS draws hairlines around cards, secondary buttons, chips
  and fields. On Android a step in tone does that work, as in Material 3 and the Android
  apps people know; a field shows its line on focus and on error.
- **Material switch.** Toggles keep Material's shape and thumb motion. The checked track is
  the brand amber (`primaryAction`), one step brighter than the `primary-400` iOS uses.
- **Opaque, flat surfaces instead of glass.** Floating controls, the composer and the
  feedback card are opaque and draw no shadow; nothing is blurred. A floating control's
  tonal fill stands in for the glass, its rim and its shadow. iOS's segment lift and the For
  You deck's faint shadow are dropped too.
- **System Back and predictive Back instead of a swipe-from-edge pop.** The edge swipe is the
  system's Back gesture; the inbox has no back-to-chat control.
- **Back is `arrow-left`** (auto-mirrored), not `chevron-left`.
- **Material sheets, dialogs and menus**, restyled by the theme (the grouped ground in
  sheets, 28 dp sheet and dialog corners, 14 dp menus), keep Material's elevation as floating
  layers. Sheets also close with Back, a drag or the scrim.
- **Snackbar mechanics.** `SnackbarHost` owns queueing and timing (five seconds plus the
  accessibility timeout) under iOS's card styling. There is no horizontal-swipe dismissal and
  no spinner.
- **Two panes at 840 dp and wider.** iOS never shows the chat beside the sidebar on a phone;
  Android tablets, foldables and wide windows show the inbox as the start pane.
- **Search opens in place over the inbox header**, Material's search-bar pattern, instead of
  a sheet.
- **Workspace palettes.** Android applies the shared palette preference: non-default palettes
  are Material Tonal Spot schemes, while the Okou roles stay. iOS follows the default palette
  only. Dynamic color is off.
- **Sign-in** stays in the Clerk Android SDK's view.
- **Ripple and TalkBack.** Material ripples and state layers give press feedback; semantics
  follow TalkBack (state descriptions, roles, merged rows).
- **Platform pickers, share sheet, Custom Tabs, notifications, App Shortcuts, widgets and the
  launcher icon** keep their platform presentation; in-app icons stay Lucide.

## The catalog

The catalog is the live reference, mirroring the iOS catalog
(`ios/Okou/DesignSystem/Catalog`) page for page, with the same samples and order. It
lives in the app's debug source set,
[`app/src/debug/kotlin/ai/okou/android/designsystem/catalog`](../../android/app/src/debug/kotlin/ai/okou/android/designsystem/catalog),
so release builds contain none of it. `OkouDesignSystemCatalog` is the shell: an index on the
grouped ground with a Dark switch, grouped as on iOS, pushing one page each with the app's
predictive Back. Every page is an `OkouCatalogPage`: the bar carries the title, and the summary
and sections share one 24 dp margin inside the readable width, which also caps the index in a
wide window.

| Group       | Pages (`Catalog<Page>.kt`)                                                                          |
| ----------- | --------------------------------------------------------------------------------------------------- |
| Foundations | Color, Typography, Iconography, Materials & surfaces                                                |
| Components  | Actions, Selection & input, Lists & rows, Navigation & search, Status & feedback, Content, Identity |
| Patterns    | Chat, Message cards & sheets (`CatalogChatCards`), Sidebar, Sign-in & account, Connectors           |

Two more pages open from another page, not the index: Color tokens (from Color) and Chat sync
feedback (from Status & feedback).

`OkouCatalogSection` says once, under its heading, where its component comes from:
`Material 3 · <Component>` for a themed Material component, or `Okou` for a signature surface.
`CatalogSampleLabel` names a sample's state in plain words ("Working, and unavailable") where the
sample alone does not say it. Samples draw the composables the screens use, never a copy.

A component stays only while a screen uses it. `DesignSystemTest` in
[`checks`](../../android/checks/src/test/kotlin/ai/okou/checks/DesignSystemTest.kt) fails for a
public component in `designsystem/components/` or `designsystem/patterns/` that no `main` source
reaches; the catalog does not count, and an exception needs its reason there. The same test keeps
code in `OkouMonoFontFamily` instead of the system monospace.

The debug manifest declares `DesignSystemCatalogActivity` (not exported), and
`MainActivity` opens it only in debug builds when launched with the `okou.design_system`
extra, as the iOS `--mobile-design-system` launch argument does:

```sh
adb shell am start -n ai.okou.android.debug/ai.okou.android.MainActivity --ez okou.design_system true
```

There is no in-app entry under Settings.

## Updating the system

1. Look for an existing role, token, asset or component before introducing another.
2. For shared color changes, update the Web authority and regenerate. For native dimensions
   or composition, update the foundation or the owning component, then its consumers and the
   catalog.
3. Put a new component in the `components/` group for what it does, use it on the screen that
   needs it, show its states in that group's catalog section, and add its row to the
   [component index](#component-index). A
   new group needs its folder, its catalog section and its section here together.
4. Register new Lucide names in `foundations/icons.json` under the module that uses them, and
   regenerate rather than drawing substitute paths. Keep the version, integrity, stroke and
   intrinsic size equal to the iOS manifest (the script refuses otherwise) and aligned with
   both Web dependencies.
5. Document a platform exception here with its reason, register a color or type override in
   [Foundations](../../android/design/shared/foundations.md), and update the owning
   specification chapter and its `## Verification` list in the same change.
6. Verify light and dark, 200 % font scale, RTL, reduced motion and TalkBack, following
   [Android testing](android-testing.md).

From the repository root:

```sh
python3 android/scripts/sync-design-tokens.py
python3 android/scripts/sync-design-assets.py
python3 android/scripts/sync-design-tokens.py --check
python3 android/scripts/sync-design-assets.py --check
pnpm --dir android/scripts/theme install --frozen-lockfile --ignore-scripts
(cd android && node scripts/theme/generate.mjs --check)
```

The asset script and its `--check` fetch the pinned archive from the npm registry; pass
`--archive /path/to/lucide-static-1.49.0.tgz` to use a cached official archive, which is still
verified. CI runs the palette check; wiring the token and asset checks into CI is planned.
Never edit `OkouColorTokens.generated.kt`, `PaletteColorSchemes.kt` or the generated Lucide
drawables by hand.
