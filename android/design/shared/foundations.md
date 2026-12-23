# Foundations

## Sources of values

| Source                      | Responsibility                                                                                                                                                                                                                                           |
| --------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| iOS and Web design          | Page layout and hierarchy (following iOS for existing features), shared Web color roles, Geist and Geist Mono, Lucide icons, and the branded look of Okou's signature surfaces ([Android Design System](../../../docs/android/android-design-system.md)) |
| Android platform            | Window size classes, system insets and IME, nonlinear font scaling, Long Press timing and haptics, system pickers, predictive Back                                                                                                                       |
| Compose Material 3 defaults | System chrome and behavior (switches, checkboxes, radios, sliders, sheets, dialogs, Snackbars, menus, pickers, tabs, top app bars, Back), themed with Okou tokens, with its default geometry, state layers, interaction, and motion                      |
| Material theme              | Okou color roles mapped onto the Material scheme, iOS type sizes and Okou weights on the Material type slots, Okou shapes, standard motion scheme                                                                                                        |
| Okou product values         | Explicit dimensions, thresholds, semantic role mappings, and registered exceptions defined in this specification                                                                                                                                         |
| Runtime data                | Confirmed content, permissions, capabilities, versions, progress, quotas, and model multipliers                                                                                                                                                          |

Evaluate Material 3 component defaults when upgrading the UI library rather
than duplicating library constants in feature chapters.

## Typography

Use **Geist** with Android's system font fallback chain for missing glyphs
(including CJK and accessibility font-weight adjustments). Each iOS text style
takes the Material role that plays it, at the iOS size, on Geist's natural
`1.3` line height with `0sp` letter spacing: Title `28` → `headlineMedium`,
Title 2 `22` → `titleLarge`, Headline `17` SemiBold → `titleMedium`, Body `17`
→ `bodyLarge`, Subheadline `15` → `bodyMedium`, Subheadline medium `15` →
`titleSmall` and `labelLarge`, Footnote `13` → `bodySmall`, Caption `12` →
`labelMedium`, Caption 2 `11` → `labelSmall`. Display, `headlineLarge`, and
`headlineSmall` play no iOS role and keep Material's sizes. iOS styles with no
Material slot are extras: Large title `34`, Title 3 `20/26`, and Callout `16`.
Weights: display, headline, `titleLarge`, and `titleMedium` SemiBold (600);
`titleSmall` and `labelLarge` Medium (500); body, `labelMedium`, and
`labelSmall` Normal (400), as iOS draws them.

Code uses **Geist Mono**, the face iOS bundles: Markdown code and code blocks
at `85%` of Body (`14.45sp`) on a `1.45` line height, and `17sp` / `12sp`
monospaced text where iOS uses Body or Caption monospaced. Author UI styles using only
the four standard weights—Normal (400), Medium (500), SemiBold (600), and Bold
(700)—and avoid ad-hoc font sizes, line heights, or intermediate weights (such
as 550 or 650).

Use `sp` for text and line height and `dp` for geometry. When a responsive
threshold is expressed in base-font units (`em`), convert from scaled `16sp`.
Support up to 200% font scaling: let long text wrap, let rows grow, and allow
eligible filter strips to scroll. TalkBack must announce complete labels,
titles, and statuses even when truncated visually.

| Material 3 role  | Weight                                                                       | Primary uses                                                                                                                                                                                                   |
| ---------------- | ---------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `headlineLarge`  | SemiBold (600)                                                               | Full-screen entry brand title                                                                                                                                                                                  |
| `headlineMedium` | SemiBold (600)                                                               | Full-screen entry and new-chat welcome titles (regular height)                                                                                                                                                 |
| `headlineSmall`  | SemiBold (600); `500` on Credits balance & KPIs                              | Confirmation dialog titles, workflow/connector detail titles, Credits balance, usage KPIs                                                                                                                      |
| `titleLarge`     | SemiBold (600); `700` on Markdown H1                                         | Compact dialog/entry/welcome titles, device codes, H1                                                                                                                                                          |
| `titleMedium`    | SemiBold (600); `700` on Markdown H2–H6                                      | Small `TopAppBar` and sheet titles, the conversation's included (iOS's inline title), workspace name in the Inbox header, Markdown H2–H6 headings, failure/action card headings, empty and load-failure titles |
| `titleSmall`     | Medium (500)                                                                 | Section and group headings across Settings, catalogs, workspace search, Find, resources, and Chat options                                                                                                      |
| `bodyLarge`      | Normal (400); `500` for unread Inbox rows; `600` for detail section headings | Conversation replies and user bubbles, composer and form inputs, search fields, list/settings titles, the Inbox `New Message` capsule, setting choices      |
| `bodyMedium`     | Normal (400); `500` on Snackbar copy                                         | Supporting copy, subtitles, sheet explanations, collapsed earlier replies, trigger sources, Snackbar copy                                                                                                      |
| `bodySmall`      | Normal (400)                                                                 | Field supporting text, above-field labels, activity status (`Working…`), turn summaries, timestamps, metadata, code headers/footers                                                                            |
| `labelLarge`     | Medium (500); `700` for matched search characters                            | Buttons, `FilterChip`, `SuggestionChip`, tab rows, menu items, the named Inbox list menu, viewer scope labels, slash commands                                                                                  |
| `labelMedium`    | Normal (400)                                                                 | Conversation `TopAppBar` subtitle, reading jump pill, compact slash-popup headings                                                                                                                             |
| `labelSmall`     | Normal (400)                                                                 | Numeric `Badge` counts (queue count), quote source labels                                                                                                                                                      |

Use weight `600` (within each element's existing role) for the Okou reply
header name, [conversation resource card titles](../features/conversation-cards.md#conversation-resource-cards),
conversation links, Markdown table headers, integration/automation names in
detail sections, the account name being disconnected, and plain preview failure
titles.

### Registered typography exceptions

| Surface                                                                                                                                                 | Override and rationale                                                                                                                                                                                              |
| ------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Inbox header update download %](../features/app-updates.md#entry-and-presentation)                                                                     | `12sp` Bold (`700`), tabular digits, `0sp` tracking, visual size capped at `16dp` inside the `48dp`-wide update capsule.                                                                                            |
| [Workspace avatar monogram](../features/workspace.md#workspace-identity-and-switching)                                                                  | `SemiBold` (`600`), `0sp` tracking, sized at `44%` of diameter for wide glyphs and `50%` otherwise.                                                                                                                 |
| [Custom connector](../features/connectors.md#service-detail-and-accounts) and [credit member](../features/models-and-usage.md#credit-balance) monograms | `Medium` (`500`), `0sp` tracking, sized at `45%` of circle diameter with a `10dp` floor and matching line height. The decorative initial stays centered at all font scales. The surrounding row announces the name. |
| [Markdown `<sup>` and `<sub>`](../features/conversation-content.md#markdown-formatting)                                                                 | `75%` of surrounding text size with raised or lowered baseline.                                                                                                                                                     |

## Spacing, shape, and accessibility

- **Spacing scale:** Compact gaps use `2`, `3`, `4`, `6`, `8`, and `10dp`;
  content and section spacing use `12`, `16`, `20`, `24`, `32`, `40`, and
  `48dp`. Decorative hairlines (list dividers, filter chips, the Snackbar card)
  use `0.5dp`; control borders use `1dp`; independent
  keyboard focus outlines use `2dp`.
- **Corner radii:** Code cards and Markdown tables use `8dp`; action cards use
  `12dp`; text fields, menus, and buttons use iOS's `14dp` control radius;
  transcript cards and conversation resource cards use `16dp`; the Snackbar
  card uses `20dp`; inset grouped cards (Settings, grouped sheets) use iOS's
  `26dp`; the open composer, adaptive panels, and confirmation dialogs use
  `28dp`. Search fields, filter chips, floating controls, and the one-line
  composer are full capsules.
- **Touch targets:** Every standalone interactive action has at least a
  `48 × 48dp` touch target with its icon centered.
  - _Registered spacing exception:_ The inline
    [reply action bar](../features/conversation.md#reply-actions) uses a `32dp`
    horizontal pitch while preserving `48dp` vertical touch-target expansion.
- **Row-owned selection & focus:** When a selection control belongs to a row,
  the entire row is one touch and accessibility target exposing one selection
  state. Communicate state with text, shape, or weight in addition to color.
  Place keyboard focus inside open overlays and restore it to the trigger (or a
  surviving peer) on dismissal.

## Theme and color

The default Okou palette maps the shared Web color roles onto Material 3 in
light and dark, matching iOS: a white page and white sheets, neutral fills, no
tonal tint, ink `Primary`, and amber kept for a filled commit. The seven other
workspace palettes are Material Color Utilities Tonal Spot schemes (standard
contrast) generated from their seeds; Okou's own roles (`Running`, `QuietMark`,
`Placeholder`, `TrailingValue`, `GroupedBackground`, `FloatingControl` and its
edge, swipe fills) stay the same in every palette. Apply the active workspace's resolved display mode to both
the app and system bars.

- **Contrast floors:** Verify actual composited contrast in light, dark,
  selected, and pressed states—at least **4.5:1** for body and enabled action
  text, and at least **3:1** for functional icons, static status marks,
  independent focus outlines, active loading segments, and switch tracks/thumbs.
- **Borders:** Use `Outline` (`gray-600` in both appearances, darker than the
  iOS field border so it keeps 3:1) for boundaries essential to recognizing an
  interactive control (input frames, off-state switches). Use `OutlineVariant`
  (the Web `border`) for decorative hairlines: card edges, dividers, and
  timelines. Outlined buttons keep the Web's lighter `gray-400` edge, since their
  label identifies them. The composer, focused or not, and every neutral control
  standing on its own over a page use `FloatingControl` inside `FloatingControlEdge`
  ([Floating controls](components.md#floating-controls)): a neutral fill alone
  is under `1.1:1` on every light ground.
- **Semantic roles:**
  - `Background` / `Surface` under content and edge fades; `OnSurface` for
    primary text; `OnSurfaceVariant` for supporting copy.
  - `Primary` is ink in both appearances: text actions, focus indicators, the
    caret, `Checkbox` and `RadioButton`, tab indicators, uploads, and active
    progress. A bare Material `Button` therefore draws ink.
  - `PrimaryAction` amber with `OnPrimaryAction` ink only for a filled commit:
    Send, the primary button treatment, sign-in `Continue`, and the voice hold;
    and for the checked track of a `Switch`, under a white thumb. Never white
    text on amber, never amber text on the page.
  - `Running` (sky `#0084D1`, both appearances) for working spinners, the unread
    dot, and Project badges. Conversation activity uses the hollow four-petal
    Okou mark.
  - `QuietMark` (`gray-500`) for Inbox status glyphs, trailing marks, and the
    Project fold chevron; it stays under 3:1, so text or semantics always name
    the state. `Placeholder` (`gray-600`) for placeholders and prompt capsules;
    `TrailingValue` (`gray-700`) for a row's current value and chevron.
  - `GroupedBackground` under grouped pages (Settings, grouped sheets), with
    `GroupedRow` cards: iOS `systemGroupedBackground` (`#F2F2F7` light, black
    dark) under white (`#1C1C1E` dark) rows.
  - A switch between light and dark changes every surface at once: an animated
    color takes both ends from the current theme and animates only its own
    progress, never the color itself.
  - `Error` for actionable account or authorization errors, field or upload
    failures, unavailable originals, confirmed email delivery failures
    (`Bounced`), system incompatibility, installation errors, write rejections
    on action cards, imminent reset-credit expiration (24 hours or less), and
    auto-recharge paused after consecutive payment failures.
    Run failures and temporary read/update check failures use ordinary surfaces
    and `OnSurfaceVariant`.
  - Snackbars are a flat page-colored card (`SurfaceContainerLowest`,
    `OnSurface`, `OutlineVariant` hairline) with an `OnSurface` action, as iOS
    draws chat feedback; inverse roles are not used.
- **Keyboard focus outlines:** Use the surface's main text color (`OnSurface`
  on neutral surfaces and Snackbars, the paired ink foreground inside filled
  amber controls) for independent `2dp` focus outlines.

### Color exceptions

This table is the single registry for intentional Okou color treatments. Any
control not listed here uses its Material 3 default role mapping.

| Control                                                                                                                                                                                                                                                    | Treatment and scope                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Confirm delete or disconnect                                                                                                                                                                                                                               | Enabled destructive `TextButton` uses `Error`; disabled uses `TextButton` defaults.                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| [Queue count](../features/composer.md#send-and-queue)                                                                                                                                                                                                      | `Primary` (ink) container with `OnPrimary` numeral.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| [Send, microphone](../features/composer.md#send-and-queue), and primary commits                                                                                                                                                                            | `PrimaryAction` amber fill with `OnPrimaryAction` ink glyph or label; the focus outline uses the ink foreground.                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| Switches                                                                                                                                                                                                                                                   | `PrimaryAction` amber checked track with a white thumb, as iOS tints its toggle; a disabled checked switch keeps a faded amber. Amber on white is below the `3:1` floor, so the thumb position, its size, and the off-state outline carry the state too.                                                                                                                                                                                                                                                                                         |
| [Stop](../features/composer.md#queue-and-stop)                                                                                                                                                                                                             | Solid `32dp` `Interrupt` circle with a white `10dp` square (`2dp` corners) inside the `48dp` target.                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| Floating controls ([Inbox header and bottom bar](../features/inbox.md#home-toolbar), [conversation app bar](../features/conversation.md#transcript-and-app-bar))                                                                                           | Flat `FloatingControl` circle or capsule inside a `1dp` `FloatingControlEdge`, no shadow, `OnSurface` glyph; the `New chat` capsule's glyph and label use `Placeholder`.                                                                                                                                                                                                                                                                                                                                                                         |
| [Inbox rows](../features/inbox.md#chat-and-project-rows) and [For You entry](../features/for-you.md#inbox-entry)                                                                                                                                           | Status glyphs, trailing marks, and the Project fold chevron use `QuietMark`; the unread dot and Project badges use `Running`. Selected or disabled rows tint marks with the row's content color.                                                                                                                                                                                                                                                                                                                                                 |
| [Inbox row swipes](../features/inbox.md#row-gestures-and-menu)                                                                                                                                                                                             | Read/unread on `SwipeReadState` (sky); archive/restore and Project `New chat` on `SwipeNeutral` (brand dark gray); white glyph only.                                                                                                                                                                                                                                                                                                                                                                                                             |
| [Filter chips](components.md#search-bars-and-filters)                                                                                                                                                                                                      | `gray-50` capsule with a `0.5dp` `gray-400` hairline and `MutedForeground` label; selected uses `FillSelected` with an `OnSurface` label at the same weight.                                                                                                                                                                                                                                                                                                                                                                                     |
| [Loading skeletons](state-and-feedback.md#skeleton-and-progress-geometry)                                                                                                                                                                                  | Web `skeleton` grey under the shared shimmer band of the page's `Background`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| [For You dismissal reasons](../features/for-you.md#dismiss)                                                                                                                                                                                                | Single-line `ListItem` uses transparent resting and disabled containers over the shared panel surface.                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| [Inline choices in mixed forms](components.md#mixed-form-sheets)                                                                                                                                                                                           | Transparent resting, selected, and disabled `ListItem` containers on the shared panel surface; leading native check/radio marks convey state.                                                                                                                                                                                                                                                                                                                                                                                                    |
| [Composer frame](../features/composer.md#input-layout)                                                                                                                                                                                                     | `card` surface (a capsule at one line, `28dp` corners open) with the floating controls' `1dp` edge, the same on focus; no shadow and no amber ring.                                                                                                                                                                                                                                                                                                                                                                                       |
| [Draft image remove button](../features/composer.md#attachments)                                                                                                                                                                                           | Circular `FloatingControl` backing inside its `1dp` edge with an `OnSurface` glyph over thumbnails; state layers clipped to the circle.                                                                                                                                                                                                                                                                                                                                                                                                          |
| [Return to latest pill](../features/conversation.md#reading-jump)                                                                                                                                                                                          | The flat floating surface; its `1dp` edge separates the pill from transcript content.                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| [Active secondary-filter button](components.md#search-bars-and-filters)                                                                                                                                                                                    | Trailing `list-filter` `IconButton` uses `SecondaryContainer` and `OnSecondaryContainer` when a non-default secondary filter is active.                                                                                                                                                                                                                                                                                                                                                                                                          |
| [Settings group cards](../features/settings.md#settings-layout)                                                                                                                                                                                            | Borderless, shadowless `GroupedRow` cards (white in light, `#1C1C1E` in dark) at `26dp` corners on the `GroupedBackground` page ground and top bar.                                                                                                                                                                                                                                                                                                                                                                                              |
| [Segmented list rows](components.md#list-rows-and-segmented-lists)                                                                                                                                                                                         | Resting and disabled `SegmentedListItem` rows and loading skeletons use `SurfaceContainerLow` on `Background`; selected rows use `SecondaryContainer` / `OnSecondaryContainer`.                                                                                                                                                                                                                                                                                                                                                                  |
| Other selected and current rows                                                                                                                                                                                                                            | Current two-pane chat row and selected composer candidates use `SecondaryContainer` / `OnSecondaryContainer` (`8%` `OnSecondaryContainer` hover layer when enabled).                                                                                                                                                                                                                                                                                                                                                                             |
| [Inline composer mentions](../features/composer.md#at-sign-mention-suggestions)                                                                                                                                                                            | `SecondaryContainer` highlight with `OnSecondaryContainer` Medium-weight text span.                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| [Options preview template variables](../features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                                                   | `TertiaryContainer` highlight with `OnTertiaryContainer` Medium-weight text span on `SurfaceContainerLow`.                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Confirmed Options selection](../features/conversation-cards.md#options-preview-and-confirmation)                                                                                                                                                          | A decorative `16dp` `Primary` check distinguishes the submitted choice from the preview. Its label stays `bodyMedium` in `OnSurfaceVariant`.                                                                                                                                                                                                                                                                                                                                                                                                     |
| [Selected conversation share messages](../features/sharing.md#conversation-sharing)                                                                                                                                                                        | Selected message row uses `SecondaryContainer` and `OnSecondaryContainer`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| [Model account headers](../features/models-and-usage.md#subscriptions-and-limits)                                                                                                                                                                          | Active and standby headers share `SurfaceContainerLow` with their details; selection is shown solely by the trailing check (swapping to a `20dp` `Primary` spinner while switching).                                                                                                                                                                                                                                                                                                                                                             |
| [Model account reset expiration](../features/models-and-usage.md#subscriptions-and-limits)                                                                                                                                                                 | `Error` Medium (`500`) text on `SurfaceContainerLow` when `<= 24` hours remain; `OnSurfaceVariant` regular beyond 24 hours.                                                                                                                                                                                                                                                                                                                                                                                                                      |
| [For You read-only `Send to` chip](../features/for-you.md#directions-and-send-outcomes)                                                                                                                                                                    | Read-only `InputChip` retains enabled selected colors (`SecondaryContainer`) throughout editing and submission.                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| [App update preparing/downloading action](../features/app-updates.md#action-and-progress-appearance)                                                                                                                                                       | Button frame uses the `FloatingControl` fill and edge with an `OnSurface` label plus a `2dp` bottom `Primary` bar on `SecondaryContainer` once byte progress is known.                                                                                                                                                                                                                                                                                                                                                                           |
| [Workflow command badge](../features/workflows.md#catalog-and-detail)                                                                                                                                                                                      | Read-only command label uses `OnSurface` text on `SurfaceContainerHigh`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| [Video play badge](../features/artifacts-and-viewers.md#video-and-audio-playback)                                                                                                                                                                          | Circular `FloatingControl` badge inside its `1dp` edge over posters/thumbnails with an `OnSurface` play glyph.                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| [Animated image badge](../features/conversation-content.md#inline-images-and-video)                                                                                                                                                                        | Compact `4dp`-corner `GIF` pill over static animated-image previews (`labelSmall`) uses `92%` `SecondaryContainer` with `OnSecondaryContainer` text.                                                                                                                                                                                                                                                                                                                                                                                             |
| [Media playback speed button](../features/artifacts-and-viewers.md#video-and-audio-playback)                                                                                                                                                               | Playback speed `TextButton` in the shared media control bar uses `OnSurfaceVariant` at `1x` to match the elapsed/total time readout instead of `Primary`, and SemiBold `OnSurface` when another speed is active.                                                                                                                                                                                                                                                                                                                                 |
| [Reply action bar controls](../features/conversation.md#reply-actions)                                                                                                                                                                                     | Extra-small icons and Credit usage use `OnSurfaceVariant` at rest. Checked rating toggles use an `OnSecondaryContainer` icon on a `SecondaryContainer` circle. Keep both icon colors during navigation and rating reads. Use Material disabled icon colors while saving or after a failed read.                                                                                                                                                                                                                                                  |
| [Empty Inbox Project new-chat row](../features/inbox.md#chat-and-project-rows)                                                                                                                                                                             | Enabled `ListItem` uses `Primary` (ink) for `square-pen`, label, and state layers on the default container; disabled uses `38%` `OnSurface`; focus keeps `OnSurface`.                                                                                                                                                                                                                                                                                                                                                                            |
| [Model usage chart series](../features/models-and-usage.md#model-usage), [Credit balance & usage segments](../features/models-and-usage.md#credit-balance), & [Custom connector / member monograms](../features/connectors.md#service-detail-and-accounts) | Shared 12-color categorical palette (≥ 3:1 against light/dark neutral and selected surfaces across all 8 palettes): light `#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`; dark `#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8`. Monograms pair light swatches with `#FFFFFF` ink and dark swatches with the active theme `Surface` color (≥ 4.5:1 across all 16 schemes). |
| [Diff and patch lines](../features/artifacts-and-viewers.md#diff-and-patch-files)                                                                                                                                                                          | Preserve conventional edit meaning across palettes with `OnSurface` text on addition `#D9F1DF` / `#173C2A` and deletion `#FBE0DE` / `#512828` backgrounds (light / dark). File headers use `SurfaceContainerHigh` and hunk headers use `SurfaceContainer`. Mark the selected header with `SecondaryContainer` and a `Primary` start rule.                                                                                                                                                                                                        |
| [PDF search highlights](../features/artifacts-and-viewers.md#find-and-filter-in-previews)                                                                                                                                                                  | Fixed white-paper-safe multiply tints in both light and dark themes (because PDF pages render on white paper): `#99FFEB3B` for non-active matches and `#CCFF9800` for the active match (≥ 11:1 contrast against black PDF text).                                                                                                                                                                                                                                                                                                                 |

Sign-in fields inherit theme roles through the sign-in SDK integration; see
[Workspace](../features/workspace.md#sign-in).

## Icons

Use [Lucide](https://lucide.dev) `1.49.0`, the set Web and iOS use: 24-unit
paths with a `2`-unit stroke and round caps and joins, drawn at a `20dp`
intrinsic size, tinted by the component, and auto-mirrored for directional
navigation. Resource names did not change when the glyphs did; the module
manifests map each resource to its Lucide name. For the pipeline, pinning, and
license, see
[Android Design System iconography](../../../docs/android/android-design-system.md#iconography).

- **Standard sizes:** Toolbar, floating-control, row, and status-column glyphs
  `20dp`; supporting inline and reference glyphs `16dp`; running badges `10dp`
  and spinners `14dp`. Menu leading icons and the selected check sit in a
  `24dp` slot. The disclosure chevron (`chevron-right`) is `16dp` in
  `TrailingValue` on every row and card that opens a page. Expand arrows
  (`chevron-down`) are `24dp` on outlined selectors, `18dp` inside buttons and
  `InputChip` controls, and `16dp` on compact inline text actions. The Inbox
  Project fold chevron is `20dp`.
- **Large text:** Row leading icons and the Inbox status column scale with the
  body text up to `1.6×`; toolbar glyphs, trailing chevrons, and badges on
  controls keep their size.
- **Monochrome vendor brand marks:** `Okou`, `OpenAI`, `Anthropic`,
  `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`, and `FLUX` follow
  single-color content tinting with decorative semantics—`20dp` in model picker
  rows and `20dp` beside Subscriptions headings.
- **Accessibility:** Standalone icons carry localized action names; decorative
  icons inherit visible text or parent semantics.

| Use                                                                               | Lucide                                                                                  |
| --------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------- |
| Filter, Search, Settings, overflow (`⋮`, wherever iOS draws `•••`)                | `list-filter`, `search`, `settings`, `ellipsis-vertical`                                |
| Insert, Photo/video, Take photo, File, Remove                                     | `plus`, `image`, `camera`, `folder`, `x`                                                |
| Back, New chat, Send, Latest, Table sort, Source chat                             | `arrow-left`, `square-pen`, `arrow-up`, `arrow-down`, `arrow-right`                     |
| Archive/Unarchive, Pin/Unpin, Mute/Unmute, Mark all read                          | `archive`, `archive-restore`, `pin`, `pin-off`, `bell-off`, `bell`, `check-check`       |
| Read and unread actions                                                           | `message-circle-check`, `message-square-dot`                                            |
| Inbox, Unread, Archived, Muted filters                                            | `inbox`, `mail`, `archive`, `bell-off`                                                  |
| Compact draft attachment count, Rename/Edit, Delete, Pager/Disclosure chevrons    | `folder-open`, `pencil`, `trash-2`, `chevron-left`, `chevron-right`, `chevron-down`     |
| In-preview Find previous and next match                                           | `chevron-up`, `chevron-down`                                                            |
| Draft, New Project, closed/open Project                                           | `pencil`, `folder-plus`, `folder`, `folder-open`                                        |
| Inbox status column without an emoji; muted, draft, and pinned marks              | `message-circle`, `bell-off`, `pencil`, `pin` (working is a drawn spinner)              |
| Artifact actions, Copy, Share, Fork                                               | `ellipsis-vertical`, `copy`, `share-2`, `git-branch`                                    |
| Completed and incomplete Markdown tasks                                           | `square-check`, `square`                                                                |
| Show and hide passwords in Cloud Browser input                                    | `eye`, `eye-off`                                                                        |
| Stopped, Follow-up, Selected choice (Stop is drawn, not a glyph)                  | `square`, `lightbulb`, `check`                                                          |
| Queued, Replying, Completed, Rejected send or failed reply                        | `clock`, `cog`, `circle-check`, `circle-alert`                                          |
| Enter or exit fullscreen in a viewer or full-code panel                           | `maximize-2`, `minimize-2`                                                              |
| Open externally, Play, Pause, Mute/Unmute, Chat link, Voice input                 | `arrow-up-right`, `play`, `pause`, `volume-2`, `volume-x`, `message-circle`, `mic`      |
| Document, Website, Presentation, Video, Audio, Archive, SQLite database artifacts | `file-text`, `globe`, `presentation`, `video`, `file-audio`, `file-archive`, `database` |
| SQLite table, view, unsupported virtual table, table schema                       | `table`, `eye`, `ban`, `info`                                                           |
| Workflow, Connector, Computer, Artifact                                           | `workflow`, `puzzle`, `monitor`, `file-text`                                            |
| Shared computer, Cloud Computers                                                  | `users`, `cloud`                                                                        |
| Workflow catalog triggers (schedule/calendar, chat, Gmail, other events)          | `calendar`, `message-square`, `mail`, `zap`                                             |
| For You, Send to existing chat, Acknowledge expiring credits                      | `hand-heart`, `message-square`, `circle-check`                                          |
| Already done, Unplanned, Later, Less like this, Dismiss (For You dismissal)       | `circle-check`, `ban`, `clock`, `eye-off`, `x`                                          |
| Good response, Bad response                                                       | `thumbs-up`, `thumbs-down`                                                              |
| Mode, Palette, Language, Time zone                                                | `sun-moon`, `palette`, `languages`, `clock`                                             |
| Credits, Credit usage, Model, Subscriptions, Account, Sign out                    | `coins`, `history`, `brain`, `cpu`, `circle-user-round`, `log-out`                      |
| Contact support, Security and privacy, App version                                | `life-buoy`, `shield-check`, `info`                                                     |
| Built-in tools, Proactive, Morning Brief                                          | `wrench`, `sparkles`, `sunset`                                                          |
| What’s new, Offers, System updates                                                | `newspaper`, `tag`, `bell`                                                              |
| Web search, Web extraction, Company and contacts                                  | `search`, `file-text`, `contact`                                                        |
| Website traffic, Keywords and rankings, Ad creatives                              | `chart-no-axes-combined`, `list-ordered`, `megaphone`                                   |
| Creators and partners, Social media, Product research                             | `handshake`, `share-2`, `shopping-bag`                                                  |
| Financial data, Places and weather, Image generation, Other data tools            | `chart-column`, `map-pin`, `image-plus`, `wrench`                                       |
| Update status or loop trigger, Download                                           | `refresh-cw`, `download`                                                                |
| Developer options, View run logs / Model usage, Open source licenses              | `code`, `chart-no-axes-combined`, `file-text`                                           |

### Launcher icon

Use the Okou mark in `#FFA500` on `#FAF5F3` within a standard `108 × 108dp`
adaptive icon (`54 × 53.8dp` mark centered inside the `66 × 66dp` safe zone),
with a dedicated monochrome layer on Android 13+. Let the launcher own masks
and icon motion; verify circle, squircle, rounded square, square, and themed
monochrome rendering.
