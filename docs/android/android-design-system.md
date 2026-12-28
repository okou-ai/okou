# Okou Android Design System

This is the Android engineering counterpart of the [Mobile Design System](../ios/mobile-design-system.md),
organized in the same package and catalog groups so tokens, components, and screen
references sit in predictable places on both platforms. Its executable foundations and
shared components live in
[`android/core/ui/src/main/kotlin/ai/okou/android/designsystem`](../../android/core/ui/src/main/kotlin/ai/okou/android/designsystem)
(package `ai.okou.android.designsystem`).

Normative product principles, UX behavior, visual overrides, copy, and screen contracts
live in the [Mobile design specification](../../mobile/design/README.md). This guide
maps the executable tokens, asset pipelines, Compose components, platform-native
boundaries, and Debug Catalog that implement that specification. Web owns shared brand
and color definitions; Android and iOS stay consistent on mobile product design,
information architecture, visual tokens, signature surfaces, and shipped copy; each
platform owns its native capabilities and system mechanics (for example, Liquid Glass
stays on iOS, while Material 3 system chrome, opaque flat tonal surfaces, predictive
Back, and two-pane layouts belong to Android). A component reads semantic roles; it never
picks palette stops on its own.

## How the system is organised

The implementation uses three layers—foundations, components grouped by what they do, and
feature patterns—matching the source folders and Debug Catalog pages:

| Layer       | What it holds                                         | Code                                                                                                                                                  | Catalog pages                                                                                       |
| ----------- | ----------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------- |
| Foundations | Color, type, shape, layout and motion tokens, icons   | `designsystem/foundations/` (`core/ui`)                                                                                                               | Color, Typography, Iconography, Materials & surfaces                                                |
| Components  | Reusable composables, grouped by what they do         | `designsystem/components/actions`, `selectionandinput`, `listsandrows`, `navigationandsearch`, `statusandfeedback`, `content`, `identity` (`core/ui`) | Actions, Selection & input, Lists & rows, Navigation & search, Status & feedback, Content, Identity |
| Patterns    | The product's assemblies of components on its screens | The owning feature in `app/` or `feature/*`                                                                                                           | Chat, Message cards & sheets, Sidebar, Sign-in & account, Connectors                                |
| Catalog     | The debug-only reference itself                       | `app/src/debug/kotlin/ai/okou/android/designsystem/catalog/`, one `Catalog<Page>.kt` per page                                                         | The index                                                                                           |

- A component belongs in the group for what it does, not the screen that first used it.
  System chrome uses Material 3's own component, themed; add a wrapper only when multiple
  call sites share Okou styling (`OkouChip` over `FilterChip`, `OkouSegmentControl` over
  `SegmentedButton`, `OkouActionButton` over `Button`, `OkouTopAppBar` over `TopAppBar`).
  Signature Okou surfaces (`OkouChatRowLabel`, `OkouInsetGroup`, `OkouEmptyState`,
  `OkouBanner`, `OkouComposerSurface`) use consistent cross-platform names and compose
  Material parts where they fit. One file holds one component family; split a file that
  gains a second family.
- Patterns have no code of their own in `designsystem/`. Promote any reusable piece of a
  pattern into its `components/` group first.
- Legacy shared composables at the root of `core/ui` (`ai.okou.android`) remain feature
  entry points and delegate to the design-system components: `SettingsGroup` and
  `SettingsSection` draw through `OkouInsetGroup` / `OkouSectionHeader` /
  `OkouSectionNote`, `OkouFilterChip` through `OkouChip`, `ContentEmpty` and
  `ContentReadFailure` through `OkouEmptyState`, and `SettingsModal` through the themed
  `ModalBottomSheet` with `OkouSheetDragHandle`. New code calls `designsystem` components
  directly.

## Sources and ownership

| Layer                                   | Authority                                                                                                                                                                         | Android consumer                                                                                                                                  |
| --------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| Shared colors, light/dark, state layers | [`globals.css`](../../turbo/packages/ui/src/styles/globals.css) `--color-*` bindings, plus `sidebar-border` from [`index.css`](../../turbo/apps/platform/src/views/css/index.css) | `OkouColorTokens.generated.kt` ([`sync-design-tokens.py`](../../android/scripts/sync-design-tokens.py)), `OkouColors`, the Material `ColorScheme` |
| Workspace palettes                      | Web theme presets and their light/dark overrides in [`index.css`](../../turbo/apps/platform/src/views/css/index.css)                                                              | `OkouColorTokens.generated.kt` and `okouColors(dark, palette)`                                                                                    |
| App fonts                               | Shared Geist files (`ios/Okou/Resources/Fonts/Geist.ttf`, `GeistMono.ttf`), copied into generated resources by `:core:ui`'s `generateBrandFonts` task                             | `GeistFontFamily`, `OkouMonoFontFamily`, `okouTypography`, `OkouTextStyles`                                                                       |
| Native geometry and motion              | `foundations/OkouMetrics.kt`, `foundations/OkouMotion.kt` (aligned with shared mobile scales)                                                                                     | `OkouSpace`, `OkouRadius`, `OkouControl`, `OkouIconSize`, `OkouAvatarSize`, `OkouElevation`, `OkouMotion`                                         |
| Typography and shapes                   | `foundations/OkouType.kt`                                                                                                                                                         | `MaterialTheme.typography`, `okouLargeTitle`, `okouTitle3`, `okouCallout`, `okouCode`, `OkouShapes`                                               |
| Product icons                           | Web's pinned `lucide-react`; matching official `lucide-static` vectors pinned across Web, iOS, and Android                                                                        | `foundations/icons.json`, [`sync-design-assets.py`](../../android/scripts/sync-design-assets.py), VectorDrawables in each module's `res/drawable` |
| Product brand assets                    | Approved Okou mark, launcher icon, and workspace textures                                                                                                                         | Entry screens, launcher, `WorkspaceLogo`                                                                                                          |
| Common components                       | Shared mobile component semantics aligned across `designsystem/components/<group>/` and `ios/Okou/DesignSystem/Components/<Group>/`                                               | `designsystem/components/<group>/`; legacy `core/ui` root composables delegate to them                                                            |
| Catalog                                 | Parallel Debug Catalog structure (`app/src/debug/.../catalog/` and `ios/Okou/DesignSystem/Catalog/`)                                                                              | `app/src/debug/kotlin/ai/okou/android/designsystem/catalog/`                                                                                      |
| Product UI & interaction contract       | [`mobile/design/`](../../mobile/design/README.md)                                                                                                 | Owning features (`app/`, `feature/*`)                                                                                                             |

`OkouTheme` (`core/ui`, `OkouTheme.kt`) wires these layers together: it resolves the
Material `ColorScheme` for the active palette and appearance, installs `OkouShapes`, the
Geist `okouTypography`, and Material's standard motion scheme, provides `LocalOkouColors`
for roles Material lacks, and wraps content in the shared button focus outline. Dynamic
color is off (except home-screen widgets per [Home screen](../../mobile/design/features/home-screen.md)):
the in-app scheme never comes from the wallpaper.

Brand artwork keeps its approved shape, aspect ratio, and colors. Do not redraw logos
with generic icons. Partner and connector logos keep their own artwork and licenses; the
Lucide pipeline is for product interface icons only.

## Principles

Product trade-offs are governed by [Mobile design principles](../../mobile/design/principles.md).
In implementation, four engineering rules apply across `core/ui` and feature screens:

1. **Keep mobile design and copy consistent across Android and iOS** without treating
   either client as a subordinate copy. Shared information architecture, visual tokens,
   signature surfaces, and shipped copy stay aligned.
2. **Use themed Material 3 components for system chrome and Android mechanics**:
   `Switch`, `Checkbox`, `RadioButton`, `Slider`, `ModalBottomSheet`, `AlertDialog`,
   `Snackbar`, `DropdownMenu`, pickers, tabs, `TopAppBar`, `arrow-left` predictive Back,
   `⋮` (`ellipsis-vertical`) overflow, ripples, 48 dp touch targets, IME, 840 dp two-pane
   layouts, and TalkBack semantics.
3. **Keep signature surfaces on shared Okou tokens**: composer, bubbles and Markdown,
   chips, floating controls, inset grouped cards, inbox rows, empty states, banners,
   cards, avatars, and logo tiles use Geist/Geist Mono, Lucide, and Okou color roles.
4. **Keep Android surfaces opaque, borderless, and flat**: platform-only glass/blur
   materials (such as iOS Liquid Glass and progressive scroll-edge blur) are not
   replicated on Android. Controls, cards, chips, fields at rest, the composer, and
   floating controls draw tonal fills with no border and no shadow; only floating layers
   (menus, sheets, dialogs) take elevation.

Do not copy Apple materials or SwiftUI APIs into Compose; implement Android-native
mechanics under [Platform-native boundaries and SDK constraints](#platform-native-boundaries-and-sdk-constraints).

## Foundations

Executable tokens live in `designsystem/foundations/`. Normative product rules and
registered visual overrides live in [Foundations](../../mobile/design/shared/foundations.md)
and [Motion](../../mobile/design/shared/motion.md).

### Color

`sync-design-tokens.py` reads the base variables and `--color-*` bindings in `globals.css`,
plus `sidebar-border` and the named presets in the platform stylesheet `index.css`. It applies
the shared and dark overrides before resolving aliases and sRGB mixes. The 97 roles include
raw `state-layer`. `OkouColorTokens.generated.kt` stores Default in both appearances and the
differences for each named theme. Android CI runs `--check` even for CSS-only edits.

`OkouColors` (`LocalOkouColors.current`) exposes those `tokens` plus Android semantic
roles and constructs the Material `ColorScheme`:

| Use                            | Web role                                                           | Android role / mapping                                                                                                                                                                                                               |
| ------------------------------ | ------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Page canvas, menus             | `background`, `popover`                                            | `background` / `surface`; in light `surfaceContainerLowest…surfaceContainer` are white, `surfaceContainerHigh` is `fillHover`, `surfaceContainerHighest` is `fillSelected`. `surfaceTint` matches background so elevation never tints |
| Main / supporting copy         | `foreground` / `muted-foreground`                                  | `onSurface` / `onSurfaceVariant`                                                                                                                                                                                                     |
| Brand CTA and Send             | `primary` + `primary-foreground`                                   | `primaryAction` fill, `onPrimaryAction` glyph, `primaryActionLabel` text and `primaryActionPressed` pressed fill. Default uses amber with ink.                                                                                       |
| Material `primary`             | `brand-text`                                                       | Accent for field focus, search carets, form controls and linear progress. `onPrimary` uses the page color.                                                                                                       |
| Neutral action color           | `foreground`                                                       | `secondary` is ink, `onSecondary` the page                                                                                                                                                                                           |
| Content hyperlinks             | `link`                                                             | `tertiary` (`tertiaryContainer` is 12 % link over the page)                                                                                                                                                                          |
| Field edge / hairline          | — / `border`                                                       | `outline` is `gray-600` (3:1 on page) for unchecked boxes, off switches and latched terminal keys; `outlineVariant` is the `0.5dp` hairline for dividers, tables, and picture frames                                         |
| Neutral fills on white         | `state-hover`, `state-selected`, `state-pressed` over `background` | `fillHover`, `fillSelected`, `fillPressed`; Material `surfaceVariant`, `surfaceContainerHigh`, and `secondaryContainer` / `surfaceContainerHighest` map here                                                                          |
| Controls over page / content   | `card`, neutral gray ramp                                          | `floatingControl`, `floatingControlPressed`, `composerFill` (`gray-200`), `cardFill`, `tonalFill`, `fieldFill`                                                                                                                       |
| Placeholder, trailing, quiet   | `gray-600`, `gray-700`, `gray-500`                                 | `placeholder`, `trailingValue`, `quietMark` (`quietMark` is under 3:1, so text or semantics always name state)                                                                                                                        |
| Working and unread             | Web `RunningIndicator` `sky-600`                                   | `running` (`#0084D1`, both appearances) for working spinners, unread dots, and Project badges                                                                                                                                        |
| Grouped pages and sheets       | —                                                                  | `groupedBackground` (`#F2F2F7` light, `#000000` dark) under `groupedRow` cards (white / `#1C1C1E`), `groupedSelected` for chips on grouped grounds                                                                                   |
| Stop                           | `interrupt`                                                        | `tokens.interrupt` coral fill with a white square                                                                                                                                                                                    |
| Delete, invalid input, failure | `destructive`                                                      | `error`; `errorContainer` is 12 % destructive over the page                                                                                                                                                                          |
| Swipe-action fills             | —                                                                  | `swipeNeutral` (`brand-dark-gray`), `swipeReadState` (`running`), `swipeDestructive` (red); white glyphs                                                                                                                             |
| Status green / orange          | —                                                                  | `success` / `warning` (always paired with text or icon)                                                                                                                                                                              |
| Played voice clip / media      | —                                                                  | `voiceProgress` (purple); `mediaForeground` white, `mediaScrim` black (fixed in both appearances)                                                                                                                                    |
| Skeletons / brand wash         | `skeleton` / `brand-subtle`                                        | `tokens.skeleton` / `primaryContainer`                                                                                                                                                                                               |

- `OkouTheme(dark, palette)` supplies the same `OkouColors` to `LocalOkouColors` and its
  `scheme` to Material. Changing the selection updates page and sidebar surfaces, action
  fills, control accents, state layers and Settings previews together. A nested
  `OkouTheme` that only changes appearance inherits the workspace palette. Grouped
  surfaces and native status colors keep their platform roles.
- Use `textAction` for text buttons and `menuAction` for action labels in menu
  rows. A button's ripple matches the label. A menu row's `onSurface` ripple
  covers both the label and the menu background. If that 10% layer over
  `surfaceContainer` would put the accent below 4.5:1, use Web `brand-text-hover`
  throughout the interaction. Keep tonal labels and standalone keyboard outlines neutral.
- `OkouTheme` provides the same `LocalTextSelectionColors` to text, fields and inline
  references. Use `primary` handles and one opaque highlight per workspace palette
  and appearance. Set the primary color's Oklab lightness to 0.92 in light mode
  or 0.33 in dark mode and convert back to sRGB. This keeps the same reading
  contrast over a page, a bubble, a table or a field. Keep at least 4.5:1 for
  text on the highlight and an Oklab distance of at least 0.04 from the ground.
  Use native `SelectionContainer` boundaries and keep foregrounds and spans
  independent of selection. Light approval values and status messages use
  fixed deeper shades for legibility on both the row and the highlight.
  Their icons keep the original tones.
- Use `onPrimaryAction` for glyphs on a filled action (3:1) and `primaryActionLabel` for
  text (4.5:1). Golden Hour in both modes and dark Berry Blush and Blue Horizon need black
  text on the Web fill. Light Golden Hour keeps its resting fill under the native press
  ripple because the darker pressed fill loses text contrast. Use `primaryActionRipple`
  for Send and filled buttons. It uses the Web foreground except on dark Blue Horizon,
  where a black ripple keeps the arrow legible. Draw the share selection mark above its
  row ripple.
- Clerk uses one primary color for both text actions and button fills. Give its account
  and fallback sign-in views Web `brand-text` with `background` for the button label.
  The native sign-in button still uses `primaryAction`.

### Typography, layout and motion

Geometry is in `dp` and text in `sp`, aligned with shared mobile scales while keeping
Android platform baselines (48 dp targets, 16 dp compact page inset, 56 dp one-line list
rows):

| Foundation   | Implementation tokens & rules                                                                                                                                                                                                                                            |
| ------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Typeface     | `GeistFontFamily` (variable `wght`) and `OkouMonoFontFamily` (`OkouTextStyles.code`, `bodyMono`, `captionMono`), OFL-1.1. API 29+ attaches the system `sans-serif` fallback chain for CJK and missing glyphs; API 28 loads weighted typefaces                            |
| Spacing      | `OkouSpace`: `hairline` 0.5, `one` 1, `two` 2, `three` 3, `xs` 4, `six` 6, `sm` 8, `ten` 10, `md` 12, `lg` 16, `xl` 20, `xxl` 24, `xxxl` 32, `section` 40, `hero` 48                                                                                                     |
| Radius       | `OkouRadius`: `inline` 4, `thumbnail` 6, `small` 8, `control` 14, `chat` 16, `card` 20, `groupedCard` 26, `sheet` 28. `OkouShapes` maps extraSmall 14, small 8, medium 16, large 20, extraLarge 28; capsules use `CircleShape`                                           |
| Controls     | `OkouControl`: `minimumTarget` 48, one-line composer 48, `largeHeight` 52, `listRow` 48, grouped row 56, status column 22, row leading slot 28, `chipHeight` 36, segment 48, logo tile 44/64 (32 add control), unread dot 8, media tile 200 × 180, result width 400 (16:9) |
| Layout       | `pageInset` 16 (`pageInsetWide` 24 at `>= 600dp`), readable width 440; pane and cap rules in [Layout and navigation](../../mobile/design/shared/layout-and-navigation.md)                                                                                                |
| Motion       | `OkouMotion`: `press` 150 ms, `transition` 250 ms, `disclosure()` no-bounce spring, `dock()` spring (0.38 s / 0.86), `composer()` 220 ms, `send()` 200 ms, `page()` 360 ms, `chromeMillis` 200 ms, `pressedScale` 95 %, `runningSpinMillis` 1000 ms, shimmer 1.6 s; reduced motion via `rememberReducedMotion()` |
| Elevation    | Controls, cards, chips, fields, composer, and floating controls draw zero elevation. Only floating layers (menus, sheets, dialogs) use Material elevation. `OkouElevation` holds reference constants; nothing draws control shadows                                      |
| Haptics      | `rememberOkouHaptics()` (`OkouHaptics.kt`) for committed actions (send, stop, selection, success, error, record start); long press and swipe thresholds stay Android's                                                                                                   |

#### Type roles

Shared mobile text roles map onto Material 3 slots at Geist's `1.3` line height and `0sp`
letter spacing (`OkouType.kt`):

| Shared mobile role | Size    | Android slot                                     | Primary use                                                                           |
| ------------------ | ------- | ------------------------------------------------ | ------------------------------------------------------------------------------------- |
| Large title        | 34      | `okouLargeTitle` (extra)                         | Reserved (unused)                                                                     |
| Title              | 28      | `headlineMedium`                                 | Entry and new-chat welcome titles                                                     |
| Title 2            | 22      | `titleLarge`                                     | Compact dialog, entry, and welcome titles                                             |
| Title 3            | 20      | `okouTitle3` (extra)                             | Subject card or detail titles                                                         |
| Headline           | 17      | `titleMedium` (SemiBold)                         | `TopAppBar` and sheet titles, workspace name, empty-state titles                      |
| Body               | 17      | `bodyLarge`                                      | Replies, list titles (composer/user messages use `userMessageBody` `16/24sp` for inline references) |
| Callout            | 16      | `okouCallout` (extra)                            | Transcript card titles                                                                |
| Subheadline        | 15      | `bodyMedium`; `titleSmall` / `labelLarge` Medium | Supporting copy, feedback; section headers, buttons, chips, menus                     |
| Footnote           | 13      | `bodySmall`                                      | Metadata, timestamps, status lines, section notes                                     |
| Caption            | 12 / 11 | `labelMedium` / `labelSmall`                     | Badges, counts                                                                        |

Display, `headlineLarge` (`32/40sp`), and `headlineSmall` (`24/32sp`) keep Material sizes
at SemiBold weight. For normative typography rules and exceptions, see
[Foundations — Typography](../../mobile/design/shared/foundations.md#typography).

### Iconography

Product interface icons are [Lucide](https://lucide.dev), shared across Web, iOS, and
Android:

- `sync-design-assets.py` reads `foundations/icons.json`, mapping each module's drawable
  resource names to Lucide names across `core/ui`, `core/media`, `core/markdown`, `app`,
  and feature modules, plus the `108dp` adaptive launcher shortcut foreground drawables
  declared under `shortcuts`. It verifies version (`1.49.0`), SHA-512
  integrity, stroke width (`2`), and intrinsic size (`20dp`) match `ios/Okou/DesignSystem/Foundations/icons.json`,
  emits untinted VectorDrawables (preserving `android:autoMirrored`), and copies the ISC
  license to `app/src/main/assets/licenses/Lucide-LICENSE.txt`. `--check` fails on drift.
- Material-era resource names remain stable while holding Lucide paths (for example,
  `okou_ic_filter_list` → `list-filter`, `okou_ic_edit_square` → `square-pen`,
  `okou_ic_more_vert` → `ellipsis-vertical`). The specification names icons by Lucide name.
- Transformed SVG groups fail the script; per-glyph optical scales from iOS are not ported.

| Role                                 | Token (`OkouIconSize`)                                        | Use                                                    |
| ------------------------------------ | ------------------------------------------------------------- | ------------------------------------------------------ |
| Menu item                            | `menu` 20 dp                                                  | Anchored menu leading icons                            |
| Icon-only toolbar or floating action | `toolbar` 20 dp                                               | Inside a separate 48 dp target                         |
| Labeled row                          | `standard` 20 dp                                              | Settings rows, chat-row marks, status column glyph     |
| Supporting inline / reference        | `inline`, `reference` 16 dp                                   | Status lines, reference chips                          |
| Disclosure / accessory               | `accessory` 16 dp                                             | Trailing chevrons and hints beside labeled actions     |
| Badge                                | `badge` 14 dp; `runningIndicator` 14, `runningBadge` 10       | Overlays and the working spinner                       |
| Feature artwork / media overlay      | `large` 24 / `mediaOverlay` 32 dp                             | Card or media artwork                                  |
| Empty state / file preview           | `emptyState` 24 (on a 52 dp circle) / `filePreview` 48 dp     | Placeholder artwork                                    |
| Marks                                | `toolbarMark` 18, `providerMark` 20, `partnerLogo` 24 / 36 dp | Model and partner marks                                |

Running the script and naming new drawables are documented in
[Android development — Interface Icons](android-development.md#interface-icons).

### Materials and surfaces

Android renders opaque, borderless, flat tonal surfaces instead of blur or glass:

- Pages use `background` and the Inbox uses the active `sidebar` color.
  Grouped screens (Settings, adaptive sheets, catalog index) use
  `groupedBackground` under `OkouInsetGroup` (`groupedRow`, 26 dp corners, flat).
- **Tonal separation, no outlines:** Use `floatingControl` (`OkouFloatingSurface` /
  `OkouFloatingIconButton` / `OkouFloatingCapsule`), `composerFill`, `cardFill`,
  `tonalFill`, and `fieldFill`. `floatingControl` keeps at least 1.09:1 against page,
  sidebar, and grouped grounds across light/dark and all eight palettes
  (`PaletteColorsTest`), while icons/labels keep 4.5:1. In light mode start 35% of the way
  from `gray-200` to `gray-300`. Use `gray-300` if that mix misses the grouped contrast
  floor or the appearance is dark. Outlines appear only where
  meaningful (photo frames, dividers, tables, focused/error fields, checkboxes, off
  switches, latched terminal keys, keyboard focus rings).
- **Bars and scroll edges:** No edge is blurred. Under floating controls (the Inbox
  header, the conversation header and composer) a list runs on for 32 dp and dissolves
  into the ground (`underFloatingBars`), gone where the bar's title ends. Settings and a
  sheet's body end at their bar and fade over 16 dp there (`topScrollEdge`); a sheet's
  foot fades the same way (`bottomScrollEdge`).

## Components

Behavioral contracts for shared components live in
[Components](../../mobile/design/shared/components.md). Each composable's KDoc records
exact parameters and states; the index below maps each design-system building block to
its Android implementation, Material/Okou base, and cross-platform iOS counterpart.

### Component index

**Source** distinguishes themed Material 3 primitives (`Material 3 · <component>`) from
bespoke Okou signature composables (`Okou`). The **iOS counterpart** column is a
cross-platform lookup for engineers maintaining mobile parity.

#### Foundations

| Android (`designsystem/foundations/` & core)                                                               | Source                                            | iOS counterpart                                     | Engineering role                                      |
| ---------------------------------------------------------------------------------------------------------- | ------------------------------------------------- | --------------------------------------------------- | ----------------------------------------------------- |
| `OkouColorTokens` (generated), `OkouColors` (`LocalOkouColors`), `MaterialTheme.colorScheme`               | `Okou` mapped onto `Material 3 · ColorScheme`     | `OkouColor` / `OkouPlatformColor`                   | Web tokens, native roles, Material scheme             |
| `okouTypography(GeistFontFamily)`, `OkouTextStyles`, `OkouMonoFontFamily`                                  | `Material 3 · Typography`                         | `Font.okou`                                         | Geist / Geist Mono mapped to Material slots           |
| `OkouSpace`, `OkouRadius`, `OkouControl`, `OkouIconSize`, `OkouAvatarSize`, `OkouElevation`; `OkouShapes`  | `Okou`; `Material 3 · Shapes`                     | `OkouMetrics`                                       | Geometry and corner-radius tokens                     |
| `designsystem.foundations.OkouMotion`                                                                      | `Okou` on Material standard motion scheme         | `OkouMotion`                                        | Timing, curves, and springs                           |
| `OkouInsetGroup` / `OkouSurfaceCard` / `ChatCardSurface`                                                   | `Material 3 · Card`                               | `OkouSurfaceStyle`                                  | Flat borderless card surfaces                         |
| `Icon(painterResource(…))` with generated Lucide drawables (`OkouIconSize`)                                | `Material 3 · Icon` + Lucide assets               | `OkouIcon`, `OkouToolbarIcon`, `Label(okouSymbol:)` | Product interface icons                               |
| `OkouFloatingSurface`, `OkouFloatingIconButton`, `OkouFloatingCapsule`, `OkouFloatingGroup`                | `Material 3 · FilledIconButton`, `Surface`        | `OkouGlassControl`, `OkouGlassPrompt`               | Opaque tonal floating controls (no blur/glass/border) |
| Composer suggestion panel (`ComposerWorkflowPanel.kt`, `app`)                                              | `Okou`                                            | `OkouFloatingPanelStyle`                            | Flat `floatingControl` panel, 20 dp corners           |
| `groupedBackground` + `groupedRow`, `OkouInsetGroup`, `OkouSheetDefaults.containerColor`                   | `Okou`; `Material 3 · ModalBottomSheet`           | `okouGroupedBackground()`, `okouSheetBackground()`  | Grouped page/sheet grounds and opaque sheets          |
| `OkouWordmark`                                                                                             | `Okou`                                            | `OkouWordmark`                                      | 96 dp entry wordmark                                  |
| Clerk Android SDK themed via `MaterialTheme` roles                                                         | `Material 3 · ColorScheme` via Clerk SDK          | `OkouAuthTheme`                                     | SDK-owned authentication views                        |

#### Actions

| Android (`designsystem/components/actions/`)                                           | Source                                                   | iOS counterpart                                 | Engineering role                                                          |
| -------------------------------------------------------------------------------------- | -------------------------------------------------------- | ----------------------------------------------- | ------------------------------------------------------------------------- |
| `OkouActionButton`, `OkouActionSurface`                                                | `Material 3 · Button`, `FilledTonalButton`, `TextButton` | `OkouButtonStyle`                               | Filled primary, borderless `tonalFill` secondary, accent text |
| `OkouCloseButton`                                                                      | `Material 3 · IconButton`                                | `OkouCloseButton`, `OkouCloseToolbarItem`       | Trailing Lucide `x` in sheets and viewers                                 |
| `OkouProviderButton`                                                                   | `Material 3 · FilledTonalButton`                         | `OkouProviderButtonStyle` / `OkouProviderLabel` | Full-width 52 dp tonal button (`tonalFill`, 14 dp corners)                |
| `swipeNeutral`, `swipeReadState`, `swipeDestructive` (`ChatRowSwipe`, `app`)           | `Okou`                                                   | `OkouSwipeTint`                                 | Icon-only swipe capsules with white glyphs                                |
| `ComposerPrimaryButton` (`ComposerActions.kt`, `:feature:composer`)                                  | `Material 3 · FilledIconButton`                          | Composer primary action                         | Single 48 dp circle cycling Send (`primaryAction`), Stop (`interrupt` + 16 dp white square), and borderless tonal Accept |

#### Selection and input

| Android (`designsystem/components/selectionandinput/`)                               | Source                                                | iOS counterpart                             | Engineering role                                                                      |
| ------------------------------------------------------------------------------------ | ----------------------------------------------------- | ------------------------------------------- | ------------------------------------------------------------------------------------- |
| `OkouOutlinedTextField`, `OkouOutlinedSecureTextField`, `OkouOutlinedSelectionField` | `Material 3 · OutlinedTextField`                      | `OkouTextFieldStyle`                        | 14 dp corners, `fieldFill` with no border at rest, 2 dp accent or error border      |
| `OkouValuePicker`, `OkouValuePickerRow`; `SettingsPickerRow`                         | `Material 3 · ListItem` + `DropdownMenu`              | `okouValuePicker()`                         | Value + `chevron-down` in `trailingValue` opening anchored `WorkspaceMenu`            |
| `OkouToggleRow`, `OkouSwitch`, `SettingsSwitchRowPlaceholder`                        | `Material 3 · Switch`                                 | System `Toggle`                             | Row-owned toggle with a Web `primary-400` checked track and white thumb                    |
| `OkouCheckboxDefaults`, `OkouRadioButtonDefaults`, `OkouChoiceRow`, `OkouCheckmark`  | `Material 3 · Checkbox`, `RadioButton`                | Selection buttons                           | Accent form controls and neutral trailing marks in row-owned targets                                        |
| `OkouTimePickerDialog`                                                               | `Material 3 · TimePicker`                             | System `DatePicker` (time)                  | Ink dial, falling back to typed fields in compact/large-text layouts                  |
| Model mark in `ComposerActions.kt` (`app`)                                           | `Okou`                                                | `OkouComposerModelMark`                     | Opens model settings; warning badge when attention is required                        |
| `OkouChip`, `OkouChipLabel`, `WorkspaceFilterRow`; `OkouFilterChip`                  | `Material 3 · FilterChip`                             | `OkouChip` / `OkouChipRail`                 | 36 dp borderless capsule: `cardFill` → `gray-300` (`groupedRow` → `groupedSelected` when `grouped = true`) |
| `OkouSegmentControl`                                                                 | `Material 3 · SegmentedButton`                        | `OkouSegmentControl`                        | 48 dp flat tonal track (`tonalFill`), selected inset 2 dp in `segment-selected`       |
| `OkouAddIndicator`                                                                   | `Okou`                                                | `OkouAddIndicator`                          | `+` in 32 dp `tonalFill` square (8 dp corners); chevron once added                    |
| `RenameTextField` in `SettingsModal`                                                 | `Material 3 · OutlinedTextField` in sheet/dialog      | `OkouNameDialog`                            | Trimmed, required, length-limited rename field                                        |
| `OkouComposerSurface`, `ChatComposerField` (`app`)                                   | `Okou`                                                | `OkouComposerSurface`                       | Borderless flat `composerFill` surface (48 dp capsule at one line, 28 dp open)        |
| `ComposerWorkflowPickerContent`, `ComposerMentionPickerContent` (`app`)              | `Okou`                                                | `OkouSuggestionPanel` / `OkouSuggestionRow` | `/` workflow and `@` mention popups above the composer                                |

#### Lists and rows

| Android (`designsystem/components/listsandrows/`)                                      | Source                                                 | iOS counterpart                            | Engineering role                                                                      |
| -------------------------------------------------------------------------------------- | ------------------------------------------------------ | ------------------------------------------ | ------------------------------------------------------------------------------------- |
| `OkouInsetGroup`, `OkouListItem`, `OkouInsetDivider`, `OkouGroupedItem`; `SettingsGroup` | `Material 3 · Card` + `ListItem` + `HorizontalDivider` | Inset grouped `List` / `Form`              | Flat borderless 26 dp `groupedRow` cards on `groupedBackground`                       |
| `OkouRowLabel`, `OkouRowLeading`, `OkouRowIcon`, `okouLeadingSize`                     | `Okou`                                                 | `OkouRowLabel`                             | 28 dp (or 40 dp) leading slot scaling up to 1.6× with body text, 12 dp gap to title   |
| `OkouValueRow`, `SettingsRow`, `OkouRowValue`, `OkouRowChevron`                        | `Material 3 · ListItem`                                | `OkouValueRow`                             | Trailing value + 16 dp `trailingValue` chevron                                        |
| `OkouCheckRow`, `OkouRowCheckmark`                                                     | `Material 3 · ListItem`                                | Checkmark rows                             | Single choice marked by trailing check; TalkBack radio semantics                      |
| `OkouSectionHeader`, `OkouSectionNote`; `SettingsSection`                              | `Okou`                                                 | `okouSectionHeader()`, `okouSectionNote()` | Section header (`titleSmall`) and note (`bodySmall`) aligned at 16 dp text inset      |
| `OkouChatRowLabel`, `OkouChatStatusColumn`, `OkouChatTrailingMark`, `OkouChatTrailing` | `Okou` on `Material 3 · ListItem`                      | `OkouChatRowLabel` / `OkouChatStatusMark`  | 22 dp status column, one `bodyLarge` title line, trailing mark (`working` > `muted` > `unread` > `draft` > `pinned`) with `150ms` `press` staggered transitions and dynamic slot release |
| `OkouListDivider`                                                                      | `Material 3 · HorizontalDivider`                       | `OkouListDivider`                          | 0.5 dp `outlineVariant` hairline                                                      |
| `OkouActionRow`                                                                        | `Okou`                                                 | `OkouActionRow`                            | 48 dp action row in plain sheets                                                      |
| `OkouAccountRow`                                                                       | `Material 3 · ListItem`                                | `OkouAccountRowLabel`                      | 40 dp profile mark, name, and email                                                   |
| `OkouSegmentedItem`, `WorkspaceToolDirectoryRow`                                       | `Material 3 · SegmentedListItem`                       | —                                          | Android segmented directory rows                                                      |
| `OkouSurfaceCard`, `okouSurfaceCardSlice`                                              | `Material 3 · Card`                                    | `OkouSurfaceStyle`                         | Flat borderless `cardFill` card (20 dp corners) on page canvas                        |
| `OkouDirectoryCard`, `OkouDirectoryCardSkeleton`                                       | `Material 3 · Card`                                    | `ComposerConnectorDirectory` card          | 44 dp logo tile, title/subtitle, `+` or trailing chevron                              |

#### Navigation and search

| Android (`designsystem/components/navigationandsearch/`)                                 | Source                               | iOS counterpart          | Engineering role                                                            |
| ---------------------------------------------------------------------------------------- | ------------------------------------ | ------------------------ | --------------------------------------------------------------------------- |
| `OkouTopAppBar`, `OkouTopAppBarIconButton`, `OkouNavigationBackButton`; `WorkspaceDetailTopBar` | `Material 3 · TopAppBar`             | `OkouNavigationBar`      | Page-colored bar, no divider, `titleMedium`, `arrow-left` predictive Back   |
| `okou_ic_more_vert` opening `WorkspaceMenu`                                              | `Material 3 · DropdownMenu`          | `•••` menu               | Vertical `⋮` overflow; 14 dp corners, Material menu elevation               |
| `SettingsSheet`, `SettingsChoiceSheet`, `OkouSheetDefaults`, `OkouSheetDragHandle`, `OkouSheetTitle` | `Material 3 · ModalBottomSheet`      | Sheet chrome             | Grouped ground, 36 dp grabber handle, inline `titleMedium` title            |
| `OkouSearchBar`; `WorkspaceSearchField`, `WorkspaceSearchInput`                          | `Material 3 · SearchBar` input field | `OkouSearchBar`          | Flat `floatingControl` capsule with `placeholder` glyph and prompt          |
| `WorkspaceListSearchToolbar` + `WorkspaceSearchPane` (`app`)                             | `Okou`                               | `OkouSearchPage`         | In-place search expansion over Inbox header                                 |
| `OkouSearchSectionTitle`, `OkouSearchResultRow`, `OkouSearchResultSupporting`, `OkouSearchResultMetadata` | `Material 3 · ListItem`              | `ChatSearchView` results | Plain uncarded result rows with inset hairlines                             |

#### Status and feedback

For normative cross-platform caching, retry, reconciliation, loading, feedback,
and error-copy contracts, see
[State and feedback](../../mobile/design/shared/state-and-feedback.md).

| Android (`designsystem/components/statusandfeedback/`)                                    | Source                                                      | iOS counterpart                          | Engineering role                                                    |
| ----------------------------------------------------------------------------------------- | ----------------------------------------------------------- | ---------------------------------------- | ------------------------------------------------------------------- |
| `ConversationThinkingMark` (`app`)                                                        | `Okou`                                                      | `OkouThinkingMark`                       | Filled, textured multi-palette four-petal animated thinking mark    |
| `drawOkouRunningIndicator`; `ChatRunningWave` (`app`)                                     | `Okou`                                                      | `OkouRunningIndicator`                   | Breathing sky dot on shared clock                                   |
| `OkouRunningSpinner`                                                                      | `Material 3 · CircularProgressIndicator` on frame clock     | `OkouRunningSpinner`                     | 14 dp `running` arc turning in phase; 70 % static arc at reduced motion |
| `OkouActivityBadge`, `OkouUnreadBadge`                                                    | `Okou`; `Material 3 · Badge`                                | `OkouRunningBadge`, `OkouUnreadBadge`    | Folded Project folder badges and avatar update dot (unread wins)    |
| `OkouLoadErrorRow`, `OkouLoadingRow`                                                      | `Okou`                                                      | `OkouLoadErrorRow` / `OkouLoadingRow`    | Quiet muted inline loading/failure rows (never red)                 |
| `OkouChatSkeleton`, `OkouSkeletonBlock`, `OkouSkeletonLine`, `okouShimmer`                | `Okou`                                                      | `OkouChatSkeleton` / `OkouSkeletonBlock` | `skeleton` grey with window-coordinated shimmer                     |
| `OkouBanner`, `OkouBannerAction`                                                          | `Okou`                                                      | `OkouBanner`                             | In-flow `tonalFill` status card (16 dp corners, never red)          |
| `OkouAttentionLabel`                                                                      | `Okou`                                                      | Attention labels                         | Orange `triangle-alert` glyph with `onSurface` label                |
| `WorkspaceFeedbackHost`                                                                   | `Material 3 · Snackbar`                                     | `ChatFeedbackSurface`                    | Flat `floatingControl` card (20 dp corners) on `SnackbarHost` queue |
| `OkouEmptyState`, `OkouEmptyStateMark`; `ContentEmpty`, `ContentReadFailure`              | `Okou`                                                      | `OkouEmptyState`                         | 24 dp glyph on 52 dp circle, title, description, tonal actions      |
| `OkouUsageMeter`                                                                          | `Okou`                                                      | `OkouUsageMeter`                         | Tabular remaining quota meter (orange `<= 25%`, red at limit)       |
| `OkouLiveWaveform`                                                                        | `Okou`                                                      | `OkouLiveWaveform`                       | Gliding 3 dp / 2 dp dictation waveform                              |

#### Content

| Android (`designsystem/components/content/`)                                                               | Source                                                   | iOS counterpart                                                       | Engineering role                                                       |
| ---------------------------------------------------------------------------------------------------------- | -------------------------------------------------------- | --------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| `ChatCardSurface`, `ChatCardHeader`, `ChatCardDetails`, `ChatCardSummary`                                  | `Material 3 · Card`                                      | `ChatCardSurface` / `ChatCardHeader` / `ChatCardSummary`              | Borderless flat `cardFill` card (16 dp corners)                        |
| `ChatActionCard`, `ChatCardActions`                                                                        | `Okou`                                                   | `ChatActionCard`                                                      | Responsive side-by-side (`>= 608dp`) or stacked action card            |
| `ChatCardButtonDefaults`, `LocalChatCardActions` (with `OkouActionButton` in `ChatCardActions`)            | `Material 3 · Button`, `FilledTonalButton`, `TextButton` | `ChatCardButtonStyle`                                                 | Compact 8 dp card button metrics (primary, tonal, text, destructive, pending) |
| `OkouApprovalSheet`, `OkouSheetActionDock`, `OkouApprovalSection`, `OkouApprovalDetailRow`, `OkouApprovalLinkRow`, `OkouApprovalStatusRow` | `Material 3 · ModalBottomSheet` | `OkouApprovalSheet` / `OkouSheetActionDock` / `OkouApprovalDetailRow` | Grouped approval sheet with pinned action dock                         |
| Inline code in `core/markdown` (`MarkdownDocument`, `ConversationCodeReader`)                              | `Okou`                                                   | `OkouInlineCodeChip`                                                  | 4 dp inline code chip; 8 dp borderless code card; tables keep hairline |
| `OkouActionTile`, `OkouImageStack`                                                                         | `Okou`                                                   | `OkouActionTile` / `OkouImageStack`                                   | 88 dp Camera tile and stacked image preview (Android uses the system Photo Picker instead of an inline recent-photos strip) |
| `OkouResultCard`, `OkouResultTile`, `OkouPictureLoading`, `OkouPlayMark`                                   | `Okou`                                                   | `OkouResultCard` / `OkouResultTile` / `OkouPreviewState`              | 16:9 result cover (max 400 dp) and 200 × 180 dp media tile             |

#### Identity

| Android (`designsystem/components/identity/`)                  | Source | iOS counterpart          | Engineering role                                                                             |
| -------------------------------------------------------------- | ------ | ------------------------ | -------------------------------------------------------------------------------------------- |
| Idle animated reply avatar (`app`)                             | `Okou` | `OkouAvatar`             | 28–32 dp animated vector while visible (iOS 21-mood rig not ported)                          |
| `okouWorkspaceLogoShape`; `WorkspaceLogo` (`app`)              | `Okou` | `OkouWorkspaceLogo`      | Rounded square (25 % corner radius); uploaded art or workspace texture + initial             |
| `OkouProfileAvatar`, `okouAccountInitial`, `okouAvatarInitial` | `Okou` | `OkouProfileAvatar`      | Circular photo with `0.5dp` hairline, or borderless `brandText` initial on `brandSubtle` (Web/iOS fallback uses `muted` / `mutedForeground`) |
| `WorkspaceHeaderLabel` (`app`)                                 | `Okou` | `OkouWorkspaceGlassLogo` | Round 28 dp workspace logo concentric in 48 dp flat `floatingControl` circle                 |
| `OkouLogoTile`                                                 | `Okou` | `OkouLogoTile`           | 44 / 64 dp `fieldFill` partner tile (27 % corners)                                           |

#### Feature and catalog

| Android                                                  | Source | iOS counterpart       | Engineering role                           |
| -------------------------------------------------------- | ------ | --------------------- | ------------------------------------------ |
| `ConversationGreeting` (`app`)                           | `Okou` | `NewChatGreeting`     | Staggered word reveal (720 ms / 70 ms)     |
| Connector logos (`feature/connectors` on `OkouLogoTile`) | `Okou` | `ConnectorLogo`       | Partner logos inside shared logo tile      |
| `CatalogContent.kt` result samples (`app/src/debug`)     | `Okou` | `ResultStylesGallery` | Result card and tile showcase              |
| `OkouDesignSystemCatalog` + `Catalog<Page>.kt` (`debug`) | `Okou` | Catalog               | Debug-only catalog; see [The catalog](#the-catalog) |

## Patterns

Screen-level product contracts live in
[the mobile design specification](../../mobile/design/README.md) rather than in `docs/`.
This table maps each product pattern to its owning feature code, Debug Catalog page, and
normative specification:

| Pattern                 | Owning Android code                                                                    | Catalog page (`app/src/debug/.../catalog/`) | Normative specification                                                                                                          |
| ----------------------- | -------------------------------------------------------------------------------------- | ------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| Chat & composer         | `feature/composer/.../chat/` (`OkouComposerSurface`, `ChatComposerField`), `feature/conversation/.../chat/` (`ConversationRoute`, `ConversationGreeting`) | `CatalogChat.kt`, `CatalogChatCards.kt`     | [Conversation](../../mobile/design/features/conversation.md), [Composer](../../mobile/design/features/composer.md), [Cards](../../mobile/design/features/conversation-cards.md) |
| Inbox & bottom bar      | `feature/chat-list/.../chat/` (`ChatListScreen`, `ChatListViewport`), `core/ui` (`WorkspaceListSearchToolbar`) | `CatalogSidebar.kt`               | [Inbox](../../mobile/design/features/inbox.md), [Workspace search](../../mobile/design/features/workspace-search.md)           |
| For you                 | `feature/for-you/.../foryou/` (`ForYouScreen`, `ForYouDeck`, `ForYouCard`)             | `CatalogMaterials.kt` (warm ground)         | [For You](../../mobile/design/features/for-you.md)                                                                              |
| Sign-in & account       | `feature/sign-in/.../auth/` (`SignInScreen`), `app/.../auth/` (`SessionEntryScreen`), `feature/settings/` | `CatalogSignInAndAccount.kt`                | [Workspace](../../mobile/design/features/workspace.md), [Settings](../../mobile/design/features/settings.md), [Notifications](../../mobile/design/features/notifications.md) |
| Subscriptions & usage   | `feature/settings/` (with `OkouUsageMeter` in `core/ui`)                               | `CatalogStatusAndFeedback.kt`               | [Models](../../mobile/design/features/models.md), [Credits](../../mobile/design/features/credits.md)                                                                         |
| Connectors & computers  | `feature/connectors/`, `feature/remote-devices/`                                       | `CatalogConnectors.kt`                      | [Connectors](../../mobile/design/features/connectors.md), [Computers](../../mobile/design/features/computers.md)               |

## Platform-native boundaries and SDK constraints

Android and iOS share product design and copy, while each platform implements its own
native capabilities. Platform-only features such as iOS Liquid Glass and progressive
scroll-edge blur stay on iOS; the items below record Android's own platform mechanics and
SDK constraints:

- **Material 3 system chrome, themed:** `Switch`, `Checkbox`, `RadioButton`, `Slider`,
  `ModalBottomSheet` (with drag handle), `AlertDialog`, `Snackbar`, `DropdownMenu`,
  pickers, tabs, and `TopAppBar` keep Material behavior and anatomy, styled with Okou
  colors, Geist type, and Okou shapes.
- **Overflow and pickers:** Overflows use Android's vertical `⋮` (`okou_ic_more_vert`,
  Lucide `ellipsis-vertical`); value pickers open anchored `DropdownMenu`s (`WorkspaceMenu`)
  from a `chevron-down` value row.
- **Touch targets and row heights:** Standalone interactive controls use Android's 48 dp
  minimum target (`OkouControl.minimumTarget`) with 20 dp glyphs; inbox rows are 48 dp
  and grouped rows at least 56 dp.
- **Accent controls and borderless tonal fills:** Use the workspace's `brand-text`
  for Material `primary`, `primaryAction` for filled commits and `checkedSwitchTrack`
  for enabled and faded checked switches. Controls, cards, secondary buttons, chips and resting
  fields use tonal fills. Fields show borders on focus and error.
- **Opaque, flat surfaces (no blur or control shadows):** Floating controls, the composer,
  segments, the For You deck, and feedback cards are opaque and flat with zero elevation.
  Only floating layers (menus, sheets, dialogs) keep Material elevation.
- **System Back and predictive Back:** Edge swipes drive Android's system Back and live
  predictive Back previews; Back icons use auto-mirrored `arrow-left`.
- **Snackbar mechanics:** `SnackbarHost` owns queueing and 5-second (+ accessibility)
  timing with Okou's flat tonal card surface; Snackbars support horizontal
  swipe-to-dismiss in either direction and omit inline spinners.
- **Two panes at `>= 840dp`:** Wide tablets, foldables, and split-screen windows show the
  Inbox start pane beside the active chat or detail pane.
- **In-place Workspace Search:** Search expands in place over the Inbox header rather
  than opening a modal sheet.
- All eight workspace palettes follow Web colors in both appearances. Dynamic wallpaper
  color is off in the app.
- **Sign-in SDK:** Additional authentication verification and account profile screens use
  the Clerk Android SDK themed via `MaterialTheme` roles.
- **Platform surfaces & accessibility:** Press feedback uses Material ripples and state
  layers; semantics target TalkBack. System pickers, share sheet, Custom Tabs,
  notifications, App Shortcuts, Quick Settings Tiles, home-screen widgets, and the
  adaptive launcher icon follow Android platform presentation.

## The catalog

The Debug Catalog lives in
[`app/src/debug/kotlin/ai/okou/android/designsystem/catalog`](../../android/app/src/debug/kotlin/ai/okou/android/designsystem/catalog)
and is excluded from release builds. `OkouDesignSystemCatalog` renders an index on the
grouped ground with a Dark switch, pushing one `OkouCatalogPage` per group with
predictive Back (24 dp margin inside readable width).

| Group       | Pages (`Catalog<Page>.kt`)                                                                          |
| ----------- | --------------------------------------------------------------------------------------------------- |
| Foundations | Color, Typography, Iconography, Materials & surfaces                                                |
| Components  | Actions, Selection & input, Lists & rows, Navigation & search, Status & feedback, Content, Identity |
| Patterns    | Chat, Message cards & sheets (`CatalogChatCards`), Sidebar, Sign-in & account, Connectors           |

Two subpages open from their parent pages: Color tokens (from Color) and Chat sync
feedback (from Status & feedback). `OkouCatalogSection` labels each specimen as
`Material 3 · <Component>` or `Okou`, and samples render the real production composables.

A public component stays in `designsystem/components/` or `designsystem/patterns/` only
while a screen in `main`, `apk` or `play` uses it. `DesignSystemTest` in
[`checks`](../../android/checks/src/test/kotlin/ai/okou/checks/DesignSystemTest.kt)
fails on unused components (the catalog alone does not count) and enforces
`OkouMonoFontFamily` over system monospace.

Launch the debug catalog without an in-app Settings entry:

```sh
adb shell am start -n ai.okou.android.debug/ai.okou.android.MainActivity --ez okou.design_system true
```

## Updating the system

1. Reuse an existing role, token, asset, or component before introducing a new one.
2. For shared color changes, update the Web authority (`globals.css` / `index.css`) and
   regenerate. For native dimensions or composition, update the foundation or component,
   then its consumers and catalog page.
3. Place new components in the `components/` group matching their function, use them on a
   production screen, add catalog specimens, and add a row to
   [Component index](#component-index).
4. Register new Lucide icons in `foundations/icons.json` under the owning module and run
   `sync-design-assets.py` (keeping version, integrity, stroke, and intrinsic size aligned
   with Web and iOS).
5. Update the normative specification chapter and its `## Verification` list in
   [the mobile design specification](../../mobile/design/README.md) (and register any visual override in
   [Foundations](../../mobile/design/shared/foundations.md)) in the same PR.
6. Verify light/dark, 200 % font scale, RTL, reduced motion, and TalkBack per
   [Android testing](android-testing.md).

From the repository root:

```sh
python3 android/scripts/sync-design-tokens.py
python3 android/scripts/sync-design-assets.py
python3 android/scripts/sync-design-tokens.py --check
python3 android/scripts/sync-design-assets.py --check
python3 .github/scripts/checks/check-mobile-design-docs.py
```

`sync-design-assets.py` accepts `--archive /path/to/lucide-static-1.49.0.tgz` to verify a
cached official archive offline. CI runs the palette and design-doc checks. Regenerate
`OkouColorTokens.generated.kt` and generated Lucide drawables with their scripts.
