# Okou Mobile Design System

This is the iOS design-system guide for first-party Okou UI. Its executable foundations
and reusable primitives live in [`ios/Okou/DesignSystem`](../../ios/Okou/DesignSystem).
New screens and design revisions start here. Web owns shared brand/color definitions;
iOS and Android stay consistent on mobile product design, information architecture,
visual tokens, signature surfaces, and shipped copy, while each platform owns its own
native capabilities and system mechanics (for example, Liquid Glass and HIG controls on
iOS; Material 3 system chrome, opaque flat surfaces, and predictive Back on Android; see
the [Android Design System](../android/android-design-system.md) and
[Mobile design specification](../../mobile/design/README.md)). A component uses
semantic roles rather than choosing palette stops independently in each screen.

## How the system is organised

The system has three layers, in the order Apple's Human Interface Guidelines and
Material 3 use: foundations, then components grouped by what they do, then patterns.
The source folders, the Debug catalog's pages and this guide follow the same groups, so
a component is in the same place in all three.

| Layer       | What it holds                                                  | Code (`ios/Okou/DesignSystem/`)                                                                                              | Catalog pages                                        |
| ----------- | -------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------- |
| Foundations | Color, type, layout and motion tokens, icons, materials, brand | `Foundations/`                                                                                                               | Color, Typography, Iconography, Materials & surfaces |
| Components  | Reusable views, grouped by what they do                        | `Components/Actions`, `SelectionAndInput`, `ListsAndRows`, `NavigationAndSearch`, `StatusAndFeedback`, `Content`, `Identity` | One page per group                                   |
| Patterns    | The product's assemblies of components on its screens          | The owning feature in `Features/`                                                                                            | Chat, Message cards & sheets, Sidebar, Sign-in & account, Connectors |
| Catalog     | The Debug-only reference itself                                | `Catalog/`                                                                                                                   | The index                                            |

- A component goes in the group for what it does, not for the screen that first used it.
  One file holds one component family; a file that gains a second family is split.
- Patterns have no code of their own in `DesignSystem/`. A reusable piece of a pattern
  becomes a component in its group first.

## Sources and ownership

| Layer                                    | Authority                                                                                      | Native consumer                                                        |
| ---------------------------------------- | ---------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| Shared colors, light/dark, state layers  | [`globals.css`](../../turbo/packages/ui/src/styles/globals.css), exported `--color-*` bindings | `OkouColor.generated.swift`                                            |
| App font family and sidebar-border alias | [`index.css`](../../turbo/apps/platform/src/views/css/index.css)                               | Geist / Geist Mono; generated sidebar-border                           |
| Native geometry and motion               | `OkouMetrics.swift`                                                                            | `OkouSpace`, `OkouRadius`, `OkouControl`, `OkouMotion`                 |
| Typography and scaling                   | `OkouTypography.swift`; licensed fonts in `Resources/Fonts`                                    | `Font.okou`, UIKit font adapter                                        |
| Product icons                            | Web's pinned `lucide-react`; matching official `lucide-static` vectors                         | `icons.json`, generated assets, `OkouIcon`                             |
| Product brand assets                     | Existing `OkouMark` and wordmark asset sets                                                    | `OkouBrand`, `OkouWordmark`                                            |
| Okou avatar                              | Web's `OkouAvatar` (`okou-avatar-artwork.ts`, `okou-avatar-rig.ts`) and the brand textures     | `OkouAvatarArtwork.generated.swift`, `OkouAvatarTexture`, `OkouAvatar` |
| Common components                        | `DesignSystem/Components/<group>/`                                                             | Buttons, fields, surfaces, empty states, auth theme                    |
| Feature composition                      | The owning feature                                                                             | Chat cards, composer, sidebar, attachment and permission views         |

Brand artwork retains its approved shape, aspect ratio, and colors. Do not
redraw logos with generic icons. Preserve multicolor partner/connector identities
and their own licenses; the Lucide template pipeline is for product interface
icons, not replacement partner logos. Add new assets to the owning catalog and
reference their semantic name through the shared layer.

Product principles and cross-platform trade-offs live in
[Mobile design principles](../../mobile/design/principles.md); iOS-specific HIG
and SDK constraints are listed under
[Platform and SDK exceptions](#platform-and-sdk-exceptions).

## Foundations

Tokens every component is built from, in `DesignSystem/Foundations/`. Normative
cross-platform visual, layout, navigation, accessibility, and motion rules live
in [Foundations](../../mobile/design/shared/foundations.md),
[Layout and navigation](../../mobile/design/shared/layout-and-navigation.md),
and [Motion](../../mobile/design/shared/motion.md).

### Color

These rules follow actual shared Web components and their consumers, including
[`button.tsx`](../../turbo/packages/ui/src/components/ui/button.tsx),
[`input.tsx`](../../turbo/packages/ui/src/components/ui/input.tsx),
[`card.tsx`](../../turbo/packages/ui/src/components/ui/card.tsx),
[`chat-composer.tsx`](../../turbo/apps/platform/src/views/okou-page/chat-composer.tsx),
[`chat-message-surface.tsx`](../../turbo/apps/platform/src/views/okou-page/chat-message-surface.tsx),
and [`sidebar-threads.tsx`](../../turbo/apps/platform/src/views/okou-page/sidebar-threads.tsx).

| Use                                         | Web role                                                     | iOS role / rule                                                                                             |
| ------------------------------------------- | ------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------- |
| Page canvas                                 | `background`                                                 | `OkouColor.background`                                                                                      |
| Cards and large composer surfaces           | `card`, `card-foreground`, `border`                          | Same semantic roles; use `OkouSurfaceStyle` for general cards                                               |
| Main copy / supporting copy                 | `foreground` / `muted-foreground`                            | Same roles; supporting text does not become disabled opacity                                                |
| Brand CTA and Send                          | `primary` + `primary-foreground`                             | Amber fill with Ink label in both schemes; never white on Amber                                             |
| Brand links and textual emphasis            | `brand-text`                                                 | Not used natively: it reads brown. Text actions and links are ink, card glyphs `muted-foreground`           |
| System tint (caret, alert actions, menus)   | `foreground`                                                 | `AccentColor` is neutral ink, never brand-text; an alert's filled Save is ink in light, `gray500` in dark   |
| Markdown/content hyperlinks                 | `link`                                                       | Blue content links; distinguish them from brand navigation/actions                                          |
| Neutral standalone controls                 | Web `outline` button: `background`, `gray-400`, `foreground` | `OkouButtonStyle(isPrimary: false)`; not `control-surface`, whose warm gray-50 read as pink on white cards  |
| Toolbar/composer utility icons              | Web `quiet`: `muted-foreground`                              | Neutral glyphs; brand color is reserved for action emphasis                                                 |
| Selected switch                             | Shared Switch uses `primary-400` with a white thumb          | Native switch tint `primary400`; retain the native thumb and interaction                                    |
| User-message bubble                         | `gray-200`, `foreground`                                     | Same roles, including the send-motion surface                                                               |
| Sidebar canvas and copy                     | `sidebar`, `sidebar-foreground`                              | Same roles; not the page canvas                                                                             |
| Selected navigation row                     | `state-selected`, `sidebar-foreground`                       | Translucent state layer over the sidebar; do not substitute an opaque muted fill                            |
| Input resting edge / fill                   | `gray-400` / `input`                                         | `controlBorder` / `input`; placeholder uses muted text                                                      |
| Field focus                                 | Shared Input uses `primary` edge and `primary/10` ring       | Primary focus edge; keep native keyboard/focus ownership                                                    |
| Large composer focus                        | `surface-focus` edge                                         | Strengthen existing edge rather than adding a second large ring                                             |
| Standard boundary / boundary on a fill      | `border` / `border-on-fill`                                  | Match the role; do not fade every border independently                                                      |
| Stop active work                            | `interrupt`, `interrupt-foreground`                          | Coral stop glyph button; interruption is resumable                                                          |
| Delete / invalid input / operation failure  | `destructive`, `destructive-foreground`                      | Use destructive semantics and preserve native destructive action roles                                      |
| Pressed filled action                       | `primary-pressed`, `interrupt-pressed`, etc.                 | Generated sRGB mixed colors; avoid opacity on the entire active control                                     |
| Pressed neutral / selected / nested surface | `state-pressed`, `state-selected`, `nested-fill`             | Generated alpha layers placed over an existing surface                                                      |
| Disabled / pending                          | Web components own disabled/pending behavior                 | Disable repeated actions, retain the accessible label, use loading progress; disabled visual opacity is 0.5 |

Colors are generated in sRGB with independent light/dark values. Raw `white` and
`black` Web tokens invert with the theme: media overlays instead use the fixed
`OkouMediaColor` pair. Do not treat palette ramps as semantic roles. Web's optional user-selected color palettes and custom navigation presets are not currently
synced to iOS preferences; the iOS mapping follows the default product
palette and the device color scheme.

### Typography, layout and motion

All geometry is measured in points. Values follow the shared mobile scale
(Android mirrors these roles in `dp`/`sp`); they are not copied from CSS and are
not all mandated by Apple.

| Foundation   | Rule                                                                                                                                                                                                                                                                                                                              |
| ------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Typeface     | Geist for UI, Geist Mono for code; system fallback covers unsupported scripts                                                                                                                                                                                                                                                     |
| Type scale   | Large title 34, title 28, title2 22, title3 20, body/headline 17, callout 16, subheadline 15, footnote 13, caption 12, caption2 11                                                                                                                                                                                                |
| Text scaling | Use `Font.okou(.body)` and corresponding named styles. A fixed `size:` is only for already scaled measurements or constrained artwork; ordinary body text uses Dynamic Type                                                                                                                                                       |
| Spacing      | Prefer 4, 8, 12, 16, 20, 24, 32, 40, 48 via `OkouSpace`; smaller named steps serve tight component internals                                                                                                                                                                                                                      |
| Radius       | Inline code 4, thumbnail 6, small 8, control 14, chat 16, card 20, sheet 28; circles/capsules remain native shapes                                                                                                                                                                                                                |
| Type roles   | Choose a text style by the role the text plays, at most three sizes on one surface; see [Type roles](#type-roles)                                                                                                                                                                                                                 |
| Controls     | Minimum interactive area 44 (`minimumTarget`); large form control 52; sidebar row 48; grouped row 52 (`groupedRow`); inline content action 36 tall × 44 wide; status column 22; filter chip 36; catalog logo tile 44 / 64 with a 32 pt add control; dictation waveform 28 tall (3 pt bars, 2 pt gaps); labels can grow vertically |
| Layout       | Page inset 24 (`pageInset`) is the one leading edge for a screen's header, section headings, rows and footer; readable single-column width 440; respect safe areas and keyboard avoidance                                                                                                                                         |
| Icons        | Canonical Lucide 24-unit paths; native 2-unit stroke. Compiled image intrinsic size is 20 pt for system menu hosts. Explicit SwiftUI geometry follows the role table below.                                                                                                                                                       |
| Motion       | Press feedback 150 ms, ordinary transition 250 ms; honor Reduce Motion; product-specific motion is ported from Web with its timing as `OkouMotion` tokens (greeting words, running cycle, 1 s working spinner turn, fold spring, 50 ms waveform sample, 30 fps Okou avatar; navigation transitions are system-owned)              |
| Elevation    | No shadows on in-flow content. Only surfaces floating over content (suggestion panels) take `OkouElevation.floating*` (8 % black, radius 16, y 6)                                                                                                                                                                                 |
| Haptics      | `sensoryFeedback` only for committed moments: send (light impact), stop (medium), success of a copy/approval/send or a handled For you card, error, and sidebar open/close. Never while a finger scrolls or on typing                                                                                                             |

An icon inside a `Label` is decorative: its text names the action. Icon-only
buttons require an explicit accessible label. Errors appear next to the owning
input/action and retain an accessible explanation. Keep keyboard type, content
type, autofill, IME composition, focus restoration, and native dismissal behavior
with their owning input/controller.

#### Type roles

Text takes the Dynamic Type style for the role it plays, through `Font.okou(_:)`;
its size follows from the role, never the other way round. Sizes are at the
default content size and grow with the reader's text size.

| Style       | Size        | Role                                                                                   | In Okou                                                  |
| ----------- | ----------- | -------------------------------------------------------------------------------------- | -------------------------------------------------------- |
| Large title | 34          | A screen's own title where no navigation bar names it                                  | Not used yet                                             |
| Title       | 28          | The one heading of a full-screen moment                                                | Sign-in, subscription headers                            |
| Title 2     | 22          | A page's heading                                                                       | For you header, new-chat greeting                        |
| Title 3     | 20          | A heading inside a page, over reading text: a card or panel that is the page's subject | For you card, connector detail                           |
| Headline    | 17 semibold | An emphasised line among dense text: a row's title, a short heading over a group       | Workspace header, catalog sections                       |
| Body        | 17          | Reading text and input                                                                 | Messages, the composer, sheets' explanations             |
| Callout     | 16          | Text beside body that reads a step quieter; controls inside the composer               | Composer controls, chat cards                            |
| Subheadline | 15          | The secondary line under a body or headline line, and the body of a dense surface      | Row details, list descriptions                           |
| Footnote    | 13          | Supporting text and metadata                                                           | Status lines, `OkouBanner`, timestamps, sources          |
| Caption     | 12 / 11     | The smallest labels, a word or two; Caption 2 (11) is the floor                        | Badges, counts, tile and chip captions; never a sentence |

For surface neighbor-set composition, size limits, weight/color hierarchy, CJK
readability, and truncation rules, see
[Foundations — Typography](../../mobile/design/shared/foundations.md#typography).

### Iconography

Native icon calibration is the sizing reference. Compare custom artwork with
SF Symbols inside the same actual native control, at the same text size and
appearance. A 24-unit SVG viewBox is a drawing coordinate system, not a required
24 pt display size. The line weight and drawn bounds matter alongside the box.

| Role                                 | Token                                 | Native use                                                                        |
| ------------------------------------ | ------------------------------------- | --------------------------------------------------------------------------------- |
| System menu image                    | `menu` 20 pt                          | Intrinsic size of compiled UIKit/SwiftUI menu images; the native menu owns layout |
| Icon-only toolbar/composer action    | `toolbar` 20 pt                       | `OkouToolbarIcon`, in a separate minimum 44 pt action area                        |
| Labeled body/list row                | `standard` 20 pt                      | Settings, connectors, ordinary body labels                                        |
| Supporting inline/status label       | `inline` / `reference` 16 pt          | Caption/footnote status, reference chips, secondary inline information            |
| Disclosure/accessory                 | `accessory` 16 pt                     | A small hint beside a full labeled action, never a standalone button              |
| Warning badge                        | `badge` 14 pt                         | Small overlay attached to a correctly sized action                                |
| Feature illustration / media overlay | `large` 24 / `mediaOverlay` 32 pt     | Card or media artwork, distinct from navigation                                   |
| Empty state / document preview       | `emptyState` 24 / `filePreview` 48 pt | Content placeholder artwork, never menu icons                                     |

- `OkouToolbarIcon` caps artwork scaling at XXXL to fit native action geometry;
  text and native menu labels retain full Dynamic Type. Glyph size and touch
  target size are separate choices; do not enlarge glyphs to obtain a 44 pt target.
- Resting navigation uses neutral `foreground`; brand/selected emphasis has a
  separate color role. Never tint icons, links or text actions with `brand-text`.
- Native UIKit menus consume the image's intrinsic dimensions. SwiftUI frame
  modifiers and SF Symbol configurations do not resize a custom UIImage there.
  The asset generator therefore emits `width="20" height="20"` while preserving
  `viewBox="0 0 24 24"` and the canonical vector paths. Do not pass uncalibrated
  raw 24 pt assets into `UIAction` or repair each menu with a different thumbnail.
  The manifest owns any per-glyph optical correction: the outline `pencil` uses
  0.8 scale around the viewBox center to match native pencil footprint. Its source
  paths remain unchanged, and the scaled group's stroke is widened by 1/scale so the
  drawn line keeps the set's 2-unit weight beside unscaled glyphs (a pencil next to a
  pin must not look like another icon set). Do not scatter scaleEffect adjustments
  across features.
- Use named roles throughout features. Keep larger card/media placeholders and
  small inline accessories intentional; they are not exceptions to fix by a
  global scale multiplier. Caption labels explicitly request an inline icon.
  Chevrons and diagonal external-link arrows use a 16 pt canvas because their
  paths occupy about half the viewBox; a 12 pt canvas makes the drawn hint tiny.
  Stop uses a 16 pt square, matching the smaller footprint of a native stop glyph,
  while send retains the calibrated toolbar arrow.

### Materials and surfaces

- **Page** canvas is `background`, pure white (`#FFFFFF`) as on the web, where the canvas
  carries no tint; cards and sheets in the page are white too. For you is the one page with a
  ground of its own, for its white card to stand on ([For you](../../mobile/design/features/for-you.md)). The **sidebar** is
  `sidebar` (gray-50), the web's warm chrome.
- **Fills on white are neutral.** The warm `muted` and `control-surface` read pink on `card`
  and `background`; tiles, placeholders, media backdrops, zebra rows and tracks use the
  `state-hover` or `nested-fill` layers instead.
- **Glass controls (iOS-only native capability)** use `OkouGlassControl`: native `.glassEffect(.regular.interactive())`
  drawn on an exact 44 pt shape — `.circle` for a single glyph (the chat's menu),
  `.capsule` at the same 44 pt height for a labeled control or a group (the sidebar's search
  field or the paired chat list menu and collapse button). Every bar control is the
  same clear glass, the sidebar's "New Message" capsule included —
  no dark-tinted "prominent" circle. `.buttonStyle(.glass)`
  drew a ~35 pt circle inside its 44 pt frame and looked smaller than the UIKit glass
  "…" menu beside it. UIKit menu entries keep `UIButton.Configuration.glass()`, unless a
  glass group draws the glass around them (the sidebar's chat list menu is `.plain()`).
  Paired controls in one bar are the same size.
- **Glass over a picture is veiled.** Clear glass takes the colour of what is behind it: over a
  strongly coloured picture a control turns the picture's colour and melts into it. Controls that stand on a
  strongly coloured scene use `OkouGlassControl(surface: .scene)` (and
  `OkouGlassPrompt(on: .scene)`): the glass holds an 85% veil of the page's `background`, so
  they read as controls lifted off the scene in both themes. `Glass.tint` with the background
  does not do this; a light tint on light glass left the sea's blue as it was. Bars over a page
  keep the clear glass.
- **Text on glass over a picture takes the glass's vibrancy.** A prompt that stands in for an
  input on glass over a picture or a coloured scene (`OkouGlassPrompt`) uses the hierarchical
  `.secondary` style, not the fixed placeholder grey: the system adapts it to whatever the glass
  picks up, so it keeps reading there, where a fixed colour washes out to about 2.3:1. On a plain
  page or ground, the sidebar's New Message and For you's "What do you have in mind?" take the
  placeholder grey with their `square-pen` mark, as an empty input's placeholder does.
  The sidebar filter uses `ChatListFilterMenu` with that native configuration.
  UIKit owns menu presentation and navigation-gesture arbitration.
- **Floating panels** over the transcript (slash workflows, @mentions) use
  `OkouFloatingPanelStyle`: the same card, card radius, plus the floating shadow.
  Not `.regularMaterial` — a grey material block did not match the rest of the UI.
- **Grouped sheets** (Settings, models, connectors, subscriptions,
  usage) all use `okouGroupedBackground()`, which owns everything a grouped sheet
  shares, so no sheet can drift:
  - the system grouped background with the system's white rows (the product grey ramp
    is warm and read as pink behind white rows);
  - an opaque `presentationBackground`: at a partial detent an iOS 26 sheet is glass
    and the system turns grouped rows grey, while full height they are white;
  - the soft blur under the title bar and none at the bottom (sheets do not inherit the
    root's style);
  - an 8 pt top content margin, so the first card starts just under the title bar.
- **A sheet's ground is set at its root.** Every sheet that shows grouped rows gets
  `okouSheetBackground()` on the view it presents, next to `presentationDetents`, so a
  partial detent stays opaque with white rows instead of glass with grey ones. Set from
  inside the sheet's `NavigationStack` (as part of `okouGroupedBackground()` once was), the
  ground reaches the sheet after its slide has begun: the sheet appears in place and only
  its rows slide up.
- **Edges under bars (iOS-only native capability)**: the top scroll edge defaults to native `.soft` and the bottom
  edge is hidden everywhere (`OkouAppearance`, and `okouGroupedBackground()` for sheets).
  Content passes plainly under the composer, the sidebar footer and other floating
  controls, which carry their own glass. Where a custom bar's text sits over scrolling text
  at the top, the edge must hide it:
  - The chat transcript uses the system's `.soft` top edge, a progressive blur:
    strongest at the screen's edge, clearing toward the content, with no
    colour of its own. Its reach follows the safe area. The header and composer heights are
    `contentInset`s, so the top edge blurs only the status bar band and text under the
    header's glass controls stays sharp. Putting the header in the safe area (as the
    redesign once did) blurs the whole header, a band far too tall. Its bottom edge is
    hidden (`bottomEdgeEffect.isHidden`).
  - Never draw an edge blur by hand. A `UIVisualEffectView` has one radius for the whole
    band, so masking it to fade reads as a hard, opaque strip, and every blur style tints
    a dark page grey. Only the system edge effect blurs progressively.
  - The sidebar's top is the system's `.soft` edge under its header bar:
    rows blur away under the glass buttons. The workspace name would sit over chat
    titles there, so it fades out (`OkouMotion.transition`) as soon as rows scroll under
    the bar and comes back at the top. Its bottom edge is hidden like the rest, so rows
    pass plainly under the footer.
    Verify both themes with text scrolled under each bar after changing either.
- Do not replace native Glass, Blur or safe-area bars with opaque cards, arbitrary
  opacity fills or custom outlines. Follow Reduce Transparency and Reduce Motion.

## Components

Reusable views live in `ios/Okou/DesignSystem/Components/`, grouped by role to
match the Debug Catalog. Normative cross-platform behavior, layout, copy,
search, feedback, and card contracts live in
[Components](../../mobile/design/shared/components.md),
[Layout and navigation](../../mobile/design/shared/layout-and-navigation.md),
[State and feedback](../../mobile/design/shared/state-and-feedback.md), and the
owning chapters under [`mobile/design/features/`](../../mobile/design/README.md).
The notes below capture SwiftUI/UIKit implementation pitfalls and engineering
contracts not owned by the product spec:

- **iPad pointer feedback:** Use `okouPlainButtonStyle()` for plain SwiftUI
  buttons (passing `.circle`, `.capsule`, or the surface rounded rectangle) and
  `enableOkouPointerInteraction()` for standalone UIKit buttons; apply
  `okouHoverEffect` to finished labels and keep system toolbars, menus, and
  text fields on native pointer behavior.
- **Toolbar close & back indicator:** Place `OkouCloseToolbarItem` at the
  trailing end (never `.cancellationAction`). Set Lucide `chevron-left` once
  at launch via `OkouNavigationBar.applyBackIndicator()` so system Back matches
  Lucide weight instead of SF Symbols.
- **Menus & pickers:** Keep a `Menu` label sized to its control (full-width
  labels open system menus from the middle of a row). Use `okouValuePicker()`
  so global `foreground` tint does not override `trailingValue` (`gray-700`).
- **Grouped rows:** Rely on `okouGroupedBackground()` for the `52 pt`
  `OkouControl.groupedRow` floor and `OkouRowLabel` (`28 pt` leading slot); do
  not mix leading-icon and text-only rows in one card (their separators inset
  differently). Whole-row choice buttons drop system vertical padding and claim
  the full `52 pt` target.
- **Search sheet focus & edges:** Use `OkouSearchField` (native `UITextField`)
  inside `OkouSearchPage` with `okouSheetBackground(OkouColor.background)` at
  the sheet root; request initial focus in `viewIsAppearing` (not after
  presentation) and keep `.hard` top scroll edge on the filter `safeAreaBar`.
- **Empty states, shimmer & banners:** Always use `OkouEmptyState` instead of
  `ContentUnavailableView` (whose styles inherit parent font/foreground). Apply
  `okouShimmer()` once per skeleton group (`OkouChatSkeleton` /
  `OkouPictureLoading`) and use `OkouBanner` rather than ad-hoc status strips.
- **Markdown, inline code & cards:** Style Textual Markdown through
  `OkouMarkdownStyle` / `OkouCodeBlockStyle`. `withInlineCodeChips()` converts
  short non-link spans (`<= 40` chars) into `OkouInlineCodeChip` attachments
  reserving body ascent only so line height stays stable, while keeping longer
  spans and VoiceOver on plain styled text. Use `ViewThatFits` inside
  `ChatCardSummary` for compact headers, `SitePreviewSnapshotter` (`1280 × 720`)
  for missing website covers, and Quick Look for PDF/deck covers under `25 MB`.
- **Suggestion overlays:** `OkouSuggestionPanel` / `OkouSuggestionRow` keep the
  composer's `UITextView` first responder active while scrolling or inserting
  candidates and self-size inside available height without moving the editor.

### Identity

#### Agent artwork

`OkouAvatar` draws Okou in chat rows, the new-chat greeting, and assistant
messages, keeping shared typography, semantic colors, native sizing, and
accessible names in one component.

`OkouAvatar` is Web's `OkouAvatar` drawn natively, and follows its rules:

- **Figure and crop.** Okou comes from the 21-mood expression rig (Liangyou's
  v27 artwork) on a 40-unit frame. The 48-unit artwork overhangs it, 4 left and
  1.5 up, which puts the bun just inside the top edge and cuts at the collar, as
  the iOS widget does.
- **Frame.** A continuous-corner square with a radius of 30% of its side. Web
  reaches the same profile with Figma's iOS corner smoothing.
- **Texture.** The default agent's brand tile, `drop-lightblue-blue`: the one
  tile that clears every colour Okou is painted in. It is centred at 180%, so two
  or three marks read per tile.
- **Lines.** Outlines are 2.89 artwork units, so their weight follows the
  avatar's size. Facial lines keep one on-screen weight through squash and
  stretch.
- **Motion.** The avatar plays its mood (`idle` unless a caller picks another)
  from the mood's hero moment, at 30 frames a second (`OkouMotion.avatarFrame`).
  `.still` holds that moment for places that cannot or should not move, and
  Reduce Motion always does. An avatar that leaves the screen stops drawing and
  resumes where it left off.
- **Thread motion.** Only the latest assistant group plays in the transcript.
  Earlier groups use the still frame, including while selecting messages to share.
  The new-chat greeting and long-press chat preview also play. An
  accessible name comes from the caller; without one the avatar is hidden from
  VoiceOver.

`sync-okou-avatar.py` generates `OkouAvatarArtwork.generated.swift` from Web's
`okou-avatar-artwork.ts` and bundles the texture as a vector asset. The overlays,
poses and drawing are ported by hand in `OkouAvatarArtwork.swift` and
`OkouAvatarRig.swift`, so a mood is the same moment on both clients.
`DesignSystem/Components/Identity/okou-avatar.json` records the hashes of the Web
sources (artwork, rig, component and texture library); `--check` verifies them
offline, so any Web change to the avatar fails until the port is reviewed.

Native has no avatar editor and does not bundle or compose avatar layers; the
default agent's drawing is the only avatar artwork it carries.
Preset identifiers and SVG URLs use the initial tile. Keep persisted avatar
values with their owning service; this presentation policy does not rewrite
another client's avatar configuration. Unavailable custom images use the same
initial tile.

#### Workspace artwork

`OkouWorkspaceLogo` shows an uploaded organization logo only when Clerk's
`hasImage` is true; the SDK also supplies generated image URLs, which must not
be mistaken for custom uploads. Without a custom image, use the exact eight
Web textures selected by FNV-1a of the workspace ID over UTF-16.
Default artwork stays the same across themes and clients, except that Web and
Android also draw the workspace initial from `core/src/workspace-logo.ts`
(`letter`, `workspaceInitial`) on the texture; iOS currently shows the texture
alone until it ports it (owner: tongx-blip; iOS release timing). Workspace marks are
rounded squares, with a radius of one quarter of their size; people remain a
separate avatar family. Use the shared logo in workspace chrome, selection,
and settings. The compact native workspace mark is 32 pt.

`sync-workspace-assets.py` derives the eight bundled vector compositions from
`core/src/workspace-logo.ts`, the published brand textures, and the same
centered 160% texture crop as Web.
`DesignSystem/Components/Identity/workspace-assets.json` records source and output hashes; `--check`
verifies them offline. Artwork fills are brand asset colors, not interface-role
substitutes. A missing upload falls back to that workspace's deterministic mark.

### Component index

Every shared view, in the same groups. Feature folders keep only views bound to a store.

#### Foundations

| Component                                                                  | Use / states                                                                                                                                                               |
| -------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouSurfaceStyle`                                                         | Noninteractive card shell; shared fill, border, native radius; add interaction only at the owning semantic control                                                         |
| `OkouIcon`, `OkouToolbarIcon`, `Label(okouSymbol:)`, `Button(okouSymbol:)` | Shared product icon assets; preserve native labels, menu behavior, and button roles                                                                                        |
| `OkouLineIcon`                                                             | A glyph centred on the first line of the text beside it in a `.firstTextBaseline` row (feedback, search results); a bare glyph there rides high because it has no baseline |
| `OkouGlassControl`                                                         | Clear glass icon (`.circle`) or labeled (`.capsule`) control on an exact 44 pt shape; pairs and bars read at one size; `surface: .scene` veils it over a picture           |
| `OkouGlassPrompt`                                                          | A one-line prompt on a 44 pt glass capsule that opens an input; its text takes the glass's vibrancy (`.secondary`) so it stays legible on any backdrop                     |
| `OkouFloatingPanelStyle`                                                   | Card surface plus the floating shadow for suggestion panels over the transcript                                                                                            |
| `okouGroupedBackground()`                                                  | The one ground for grouped List/Form sheets                                                                                                                                |
| `okouSheetBackground()`                                                    | A sheet's opaque ground, set on the view the sheet presents (beside its detents), never inside its navigation stack                                                        |
| `OkouWordmark`                                                             | Approved aspect ratio and theme-aware foreground                                                                                                                           |
| `OkouAuthTheme`                                                            | Public Clerk integration; retains SDK-owned authentication behavior                                                                                                        |

#### Actions

| Component                                       | Use / states                                                                                                                                                          |
| ----------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouButtonStyle`                               | Filled primary or the web outline button; `isCompact` for two actions side by side; a destructive role keeps the outline with a red label; default, pressed, disabled |
| `OkouCloseButton`                               | Native toolbar dismissal                                                                                                                                              |
| `OkouCloseToolbarItem`                          | The close button in its one place: the toolbar's trailing end                                                                                                         |
| `OkouProviderButtonStyle` / `OkouProviderLabel` | Full-width provider action: the provider's own mark (bundled, 20 pt slot) and an explicit provider name centred on one line; neutral resting/pressed/disabled states  |

#### Selection and input

| Component                                   | Use / states                                                                                                                                                                                                           |
| ------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouTextFieldStyle`                        | First-party standalone native text fields; resting, focused, disabled; the caller supplies `isFocused` from the native field binding and owns labels/validation                                                        |
| `okouValuePicker()`                         | Menu picker whose trailing value and chevron are `trailingValue` (gray-700), a step lighter than the label                                                                                                             |
| `OkouComposerModelMark`                     | The open composer's model control: Okou's or the model company's mark at `toolbarMark` (18 pt) artwork size, or Lucide `cpu`, on the 44 pt toolbar target                                                              |
| `OkouChip` / `OkouChipRail`                 | Filter capsules in the web's colours, in a sideways-scrolling row starting on the content edge; selected takes `state-selected`                                                                                        |
| `OkouSegmentControl`                        | Large segmented shape in the web's segment colours: grey track, white raised selection                                                                                                                                 |
| `OkouAddIndicator`                          | A catalog card's trailing "+" (add now) or chevron (added; the card opens it), 32 pt in a 44 pt target                                                                                                                 |
| `OkouNameDialog`                            | Native name alert (new or renamed project, renamed chat): one field, Cancel and a preferred Save, off while the name is empty or too long                                                                              |
| `OkouComposerSurface`                       | The composer's glass surface: 44 pt compact with 44 pt actions either side; expanded keeps the editor and puts the actions on a bottom row                                                                             |
| `OkouSuggestionPanel` / `OkouSuggestionRow` | The `@` panel starts with chat and computer matches. Chat titles wrap to two lines. The `/` panel keeps its title and close button above the results. Each workflow shows a slash command and an optional description. |

#### Lists and rows

| Component                                  | Use / states                                                                                                                                              |
| ------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouRowLabel`                             | Row title with its leading graphic in the shared 28 pt slot                                                                                               |
| `OkouValueRow`                             | A grouped row with a trailing value (system Settings style): the title keeps one line, the 17 pt `trailingValue` value yields and truncates in the middle |
| `okouSectionHeader()`, `okouSectionNote()` | Grouped-list section header (15 pt medium) and footer note (13 pt muted)                                                                                  |
| `OkouChatRowLabel` / `OkouChatStatusMark`  | A sidebar chat: status column (emoji or quiet glyph), one body line (medium when unread), trailing working / muted / unread / draft / pin                 |
| `OkouListDivider`                          | A hairline in `border` between list sections (the projects and the chats below)                                                                           |
| `OkouActionRow`                            | A plain sheet's action row (Add to chat): row label in body, 48 pt, page edge, destructive red, optional trailing note                                    |
| `OkouAccountRowLabel`                      | The Settings account: 40 pt mark, name in body medium, email in footnote supporting text                                                                  |

#### Navigation and search

| Component         | Use / states                                                                                                                                                                                             |
| ----------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouSearchBar`   | Shared 44 pt clear glass capsule with the Lucide `search` glyph in placeholder grey; wraps a static search prompt or the search page's native input                                                      |
| `OkouSearchPage`  | A large native sheet with a fixed search field, one-action trailing close, pinned filters on a solid header, transparent list rows and one empty state centred above the keyboard. Catalog: Search sheet |
| `OkouSearchField` | Native text editing focused once during presentation, with IME composition and selection preserved; keyboard Search ends editing without closing the page                                                |

#### Status and feedback

| Component                                | Use / states                                                                                                                                                                                                                                                       |
| ---------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `OkouThinkingMark`                       | The transcript's current activity: textured brand motion, still under Reduce Motion                                                                                                                                                                                |
| `OkouRunningIndicator`                   | Breathing running dot in a chat preview                                                                                                                                                                                                                            |
| `OkouRunningSpinner`                     | A working chat in the sidebar: a `running` arc turning on a faint track, still under Reduce Motion                                                                                                                                                                 |
| `OkouRunningBadge`                       | A 10 pt `OkouRunningSpinner` over a folded project's folder corner, with a cut ring, where `OkouUnreadBadge` puts its dot                                                                                                                                          |
| `OkouUnreadBadge`                        | An 8 pt `running` dot over a glyph's top-right corner, as an iOS badged symbol: a ring cut out of the glyph keeps a gap between them. It marks something unread inside (the menu button, a folded project's folder); the control's accessibility value says Unread |
| `OkouLoadErrorRow` / `OkouLoadingRow`    | A failed read (muted sentence + quiet Try again) and a loading line (small muted spinner + label) inside lists, sheets and cards                                                                                                                                   |
| `OkouChatSkeleton` / `OkouSkeletonBlock` | A chat's first load as the web draws it: placeholder exchanges in `skeleton` grey, shimmering as one (`okouShimmer()`)                                                                                                                                             |
| `OkouBanner`                             | In-flow status line: hairline card, glyph, footnote sentence, text actions, optional ✕; `.status` / `.problem`, never red                                                                                                                                          |
| `ChatFeedbackSurface`                    | Chat feedback above the bottom controls: glass, Lucide glyph or spinner, one 15 pt medium line, optional action and ✕ (`showsDismiss`; a plain toast has neither), horizontal-swipe dismissal                                                                      |
| `OkouEmptyState`                         | Quiet empty, failed or unavailable screen: muted glyph on a soft circle, 17 pt medium title, 15 pt muted description, up to two outline actions; `verbatim:` for a content title                                                                                   |
| `OkouUsageMeter`                         | Allowance row: label, "% remaining", capacity bar (normal / low / exhausted), reset time                                                                                                                                                                           |
| `OkouLiveWaveform`                       | Dictation waveform: one bar per level sample, gliding every frame, newest growing in at the trailing edge, baseline dots before audio; static under Reduce Motion                                                                                                  |

#### Content

| Component                                                                     | Use / states                                                                                                                                                                         |
| ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `ChatCardHeader` / `ChatCardButtonStyle` (`.standard`, `.detail`, `.primary`) | Web card heading (16 pt muted glyph, callout medium title, one detail style) and card actions (outline, primary, text; destructive role in red)                                      |
| `OkouApprovalSheet` / `OkouSheetActionDock` / `OkouApprovalDetailRow`         | Native approval and action detail sheet: inset-grouped `List` (`okouGroupedBackground()`), trailing `OkouCloseToolbarItem`, and pinned bottom dock with concentric capsule actions (`OkouButtonStyle(isPrimary:isCapsule: true)`) |
| `OkouInlineCodeChip`                                                          | Web-style inline code in Markdown: padding and a 4 pt corner, on the sentence's baseline without growing the line; short spans only, off under VoiceOver                             |
| `OkouActionTile` / `OkouMediaThumbnail` / `OkouSelectionMark`                 | An 88 pt media-strip tile (Camera), a photo thumbnail with a hairline, and its pick mark (open ring, then amber with an ink check)                                                   |
| `OkouResultCard` / `OkouResultTile` / `OkouPreviewState`                      | A result in the transcript: card heading over a 16:9 cover (website, slides, document) or a fixed 200 × 180 tile with the whole picture; loading pulse, picture, or the kind's glyph |

#### Identity

| Component                              | Use / states                                                                                                                                                              |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `OkouAvatar`                           | Okou, the default agent: Web's 21-mood rig in a continuous-corner square over the brand texture; plays its mood at 30 fps, `.still` and Reduce Motion hold its hero frame |
| `OkouWorkspaceLogo`                    | Shared workspace artwork (uploaded logo or deterministic brand texture) with native sizing                                                                                |
| `OkouProfileAvatar`                    | The signed-in person's photo in a circle with a hairline; without one the web's initial on `muted` (sidebar Settings, Settings profile row)                               |
| `OkouWorkspaceMenuLogos`               | Workspace logos for a system menu: each tile drawn once at 28 pt (`OkouAvatarSize.menu`) with the logo's own corners; a neutral tile until an upload loads                |
| `OkouWorkspaceGlassLogo`               | A workspace's logo as a 44 pt glass circle (the sidebar's switcher): the logo round at 28 pt (`OkouAvatarSize.glassControl`), concentric with the circle                  |
| `OkouLogoTile`                         | A partner logo or glyph on a quiet square tile (44 / 64 pt) so catalog marks line up                                                                                      |

#### Feature and catalog

| Component             | Use / states                                                                                                                                   |
| --------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| `NewChatGreeting`     | New-chat greeting with Web's word-by-word entrance                                                                                             |
| `ConnectorLogo`       | Partner catalog logo (PNG/SVG) in a 24 pt slot with a glyph fallback                                                                           |
| `ResultStylesGallery` | Debug page of every result style and state in a chat, with covers from the real pipeline; in the catalog, or on its own with `--result-styles` |
| Feature components    | Compose the foundations for domain-specific information; promote only reusable visual/interaction patterns into DesignSystem                   |

## Patterns

Screen-level product contracts live in
[the mobile design specification](../../mobile/design/README.md) rather than in `docs/`.
This table maps each product pattern to its owning iOS feature code, Debug Catalog page,
and normative specification:

| Pattern                | Owning iOS code                                                                                                                                             | Catalog page (`ios/Okou/DesignSystem/Catalog/`)                              | Normative specification                                                                                                                                       |
| ---------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat & composer        | `Features/ChatDetail/` (`ChatDetailView`, `ChatComposerView`, `ChatForkView`, `NewChatGreeting`, `ComposerAddSheet`)                                        | `OkouCatalogPatterns.swift` (`OkouCatalogChatPage`), `ChatCardsGallery.swift`, `ResultStylesGallery.swift` | [Conversation](../../mobile/design/features/conversation.md), [Composer](../../mobile/design/features/composer.md), [Cards](../../mobile/design/features/conversation-cards.md) |
| Sidebar & search       | `Features/ChatList/` (`ChatSidebarView`, `ChatSidebarHeader`, `ChatSidebarFooter`, `ChatSearchView`)                                                        | `OkouCatalogPatterns.swift` (`OkouCatalogSidebarPage`)                       | [Inbox](../../mobile/design/features/inbox.md), [Workspace search](../../mobile/design/features/workspace-search.md)                                          |
| For you                | `Features/ForYou/` (`ForYouView`, `ForYouCover`, `ForYouSuggestionView`, `ForYouDirectionComposer`)                                                         | `ForYouDeckGallery.swift` (`--for-you-deck`)                                 | [For You](../../mobile/design/features/for-you.md)                                                                                                            |
| Sign-in & account      | `Features/SignIn/` (`SignInPage`, `NativeAuthView`, `SignOutConfirmation`), `Features/ChatList/ChatSettingsView.swift`                                      | `OkouCatalogPatterns.swift` (`OkouCatalogSignInPage`)                        | [Workspace](../../mobile/design/features/workspace.md), [Settings](../../mobile/design/features/settings.md), [Notifications](../../mobile/design/features/notifications.md) |
| Subscriptions & usage  | `Features/ChatDetail/` (`ChatModelPickerView`, `PersonalSubscriptionsView`, `SubscriptionAuthorizationView`, `ConversationRunUsageView`; `OkouUsageMeter` in `DesignSystem/Components/StatusAndFeedback`) | `OkouCatalogComponents.swift` (`OkouCatalogStatusPage`)                      | [Models](../../mobile/design/features/models.md), [Credits](../../mobile/design/features/credits.md)                                                          |
| Connectors & computers | `Features/ChatDetail/` (`ComposerConnectorSheet`, `ComposerConnectorDirectory`, `ComposerConnectorDetail`), `Features/ChatList/SettingsConnectorsView.swift`, `Features/Computers/` (`ComputersView`, `ComputerSessionView`) | `OkouCatalogPatterns.swift` (`OkouCatalogConnectorsPage`), `ComputerAuthorizationGallery.swift` | [Connectors](../../mobile/design/features/connectors.md), [Computers](../../mobile/design/features/computers.md), [Remote sessions](../../mobile/design/features/remote-sessions.md) |

## Platform and SDK exceptions

iOS-only platform capabilities—such as Liquid Glass (`.glassEffect`), veiled scene glass,
partial-detent sheet materials, `.soft` progressive scroll-edge blur, UIKit interactive
pop, and HIG control chrome—belong exclusively to iOS and are not cross-platform
requirements for Android. The items below document iOS platform ownership and SDK
boundaries:

- System menus, alerts, keyboard, selection handles, sheets, share/preview/media
  controllers, and native Form/List row chrome retain platform interaction and
  material behavior. Product labels and supplied menu icons use the shared
  typography/assets where the public API permits it.
- The chat composer keeps the native multiline onscreen Return key. Hardware
  Return submits the draft like the toolbar Send button and never stops a run.
  Shift-Return inserts a newline. The active input method and suggestion lists
  own candidate confirmation. Accepting a follow-up inserts editable text in the
  same keyboard session.
- First-party authentication uses native provider, email, code, password, and
  required-profile steps, composed from shared controls. Provider availability,
  required fields, verification, transport, OAuth, and session authority come from
  the pinned Clerk SDK and server configuration. Do not infer completion from a
  submitted form or bypass additional factors. Native filled CTAs use
  `primary` / `primary-foreground`; provider rows use `card` / `control-border`.
  The full SDK flow remains available for additional account verification and
  recovery methods. Its public theme still shares link and filled-control primary
  colors; that SDK-owned surface uses ink for both through `OkouAuthTheme`, with the
  inverse on fills (white on ink, ink on near-white in dark). Native text actions on the
  sign-in steps (Change email, Resend code) are ink in medium weight. Do not modify
  dependency internals to style those exceptions.
- Web has no shared success/warning semantic pair for every native status case.
  `OkouStatusColor` centralizes native green/orange until those shared roles
  exist. Status text/icons must also identify the state; color alone is insufficient.
  `OkouStatusColor.running` is Tailwind `sky-600` (#0084D1), the palette stop Web's
  `RunningIndicator` uses; it moves to the generated roles once Web exports one.
- `OkouGroupedColor.background` is the system grouped background, owned by native
  List/Form rows; sheets reach it only through `okouGroupedBackground()`.
- System-owned dismiss/disclosure glyphs and third-party internals are outside
  the product Lucide replacement boundary.
- App Shortcuts use `AppShortcut.systemImageName`, which accepts only SF Symbols.
  This exception is limited to the system's shortcut presentation; in-app icons
  remain Lucide.

## The catalog

[`OkouDesignSystemCatalog.swift`](../../ios/Okou/DesignSystem/Catalog/OkouDesignSystemCatalog.swift)
is a live SwiftUI reference with light, dark, and large-text previews. Its index lists
the pages in this guide's order: Foundations (Color, Typography, Iconography, Materials &
surfaces), Components (one page per group) and Patterns (Chat, Message cards & sheets,
Sidebar, Sign-in & account, Connectors). Each page shows its components' states with
sample content; the
Iconography page holds the complete registered icon set. In a Debug
scheme, the `--mobile-design-system` launch argument opens this catalog without
initializing authentication or product services. In a Debug build it is also
in the app: **Settings ▸ Developer ▸ Design system** (and **Results in a chat**) pushes it
inside Settings, so Back returns to Settings and ✕ closes Settings from every catalog
page (`OkouDesignSystemCatalog(close:)`). Release builds do not
expose any of it.
Add `--composer-preview` alongside `--mobile-design-system` to open the catalog
on its Chat page, at the composer.
`--result-styles` opens only the results page (`ResultStylesGallery`): every way a
result looks in a chat, each state under a caption, with a live website snapshot and
Quick Look covers of a generated deck and document.
**Patterns ▸ Message cards & sheets** (also linked from **Components ▸ Content**) opens
`ChatCardsGallery`, which renders all native chat approval, action, and ZIP artifact
cards with their Scheme A detail sheets against an isolated `.chat-cards.invalid` fixture;
in Debug and Staging builds, `--chat-cards` opens this gallery directly without signing in.
Combine `--chat-cards` with `--composer-preview` to try the production composer with a long
follow-up on a device. This preview keeps the draft in memory and never sends messages.
**Components ▸ Content** also includes standalone `ChatCardSummary` and `OkouApprovalSheet`
specimens.

Reusable views live in `ios/Okou/DesignSystem` even when their names carry `Chat`
(`ChatCardSurface`, `ChatCardHeader`, `ChatCardSummary`, `ChatActionCard`, `ChatCardButtonStyle`,
`ChatFeedbackSurface`); feature folders keep only views bound to a store, such as
`ChatFeedbackBanner`.

The Status & feedback page links to **Chat sync feedback** (`ChatSyncStatusGallery`),
which previews the production retry surface for chat-read failures. In Debug builds,
`--chat-sync-status` opens this page directly without initializing authentication or
product services.

In Debug and Staging builds, `--for-you-deck` opens the production For you page (`ForYouDeckGallery`)
against an isolated `.invalid` HTTP fixture with suggestion and paused-automation cards, so
the deck, the dock, dismissal and the caught-up panel can be checked without signing
in or sending read receipts. Add `--for-you-deck-slow` to hold the first load (the skeleton)
and every choice (a direction's progress), or `--for-you-deck-failure` to fail the first load.
In Debug builds, `--computer-access-cards` opens `ComputerAuthorizationGallery` directly without
signing in.

The Iconography page's **Native icon calibration** includes native SF Symbol and
Okou glass actions, list labels, and a real UIKit menu containing both image
families. SF Symbols are restricted to these Debug comparison specimens; product
icons remain Lucide. Recheck this side-by-side reference when changing dimensions,
optical weight, asset generation, or supported OS versions. Inspect product menus,
composer/header controls, settings/connectors, content actions, and inline labels
as consumers of the same rules. Visual checks are on demand, not pixel assertions
in admission CI.

## Updating the system

1. Look for an existing role, asset, or component before introducing another.
2. For shared color changes, update the Web authority and regenerate native
   colors. For native dimensions or composition, update the iOS foundation or
   owning component (keeping shared product contracts and copy aligned with
   Android and Web), then its consumers and catalog.
3. Put a new component in the `Components/` group for what it does, show its states on
   that group's catalog page, and add its row to the component index here. A new group
   needs its folder, its catalog page and its section here together.
4. Register new Lucide names in `DesignSystem/Foundations/icons.json`; regenerate rather
   than drawing substitute paths. Keep its version aligned with Web and Android.
   The script verifies the official archive's SHA-512 integrity
   and preserves the ISC/MIT license. The manifest owns the native 2-unit stroke;
   it deliberately differs from Web’s 1.5-unit optical weight.
5. Document any necessary platform exception here with its owner and reason.
   A one-screen visual preference does not justify a new global token.
6. Verify resource loading and relevant behavior, then explicitly inspect native
   rendering, keyboard behavior, large text, light/dark, and the supported OS
   boundary. Follow [native testing rules](ios-testing.md); ordinary visual
   acceptance is not a new screenshot admission test suite.

```sh
python3 ios/scripts/sync-design-tokens.py
python3 ios/scripts/sync-design-assets.py
python3 ios/scripts/sync-design-tokens.py --check
python3 ios/scripts/sync-design-assets.py --check
python3 ios/scripts/sync-workspace-assets.py --check
python3 ios/scripts/sync-okou-avatar.py --check
python3 .github/scripts/checks/check-mobile-design-docs.py
xcrun swift-format lint --strict --recursive ios/Okou ios/OkouTests ios/Push
```

After native acceptance, restore the preview simulator to the standard text size and appearance before handing it back. Large-text inspection must be identified as an accessibility test, not presented as the default component scale.

The asset script accepts `--archive /path/to/lucide-static-VERSION.tgz` for a
cached official archive; integrity validation still applies. Never edit generated
Swift colors, icon maps, vector paths, or generated color assets manually.
