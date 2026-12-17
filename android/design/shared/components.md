# Components

## Sources of values

| Source                      | Use                                                                                                                                                                                                                       |
| --------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Android                     | Window size classes, system insets and IME, nonlinear font scaling, Long Press timing and haptics, system pickers, and predictive Back                                                                                    |
| Compose Material 3 defaults | Native component, variant, and public `Defaults` for geometry, color, input, feedback, and animation. Reference dimensions describe the expected result. Use the component to obtain any value the library keeps private. |
| Material theme              | `MaterialTheme.colorScheme`, `typography`, `shapes` and the selected motion scheme                                                                                                                                        |
| Okou product values         | Explicit dimensions, thresholds, token roles and overrides in this specification. Reuse the value for the same purpose.                                                                                                   |
| Runtime data                | Actual content, capabilities, resource permissions, versions, progress, quota and model multipliers                                                                                                                       |

The shared component audit used [Compose Material 3
1.5.0](https://dl.google.com/dl/android/maven2/androidx/compose/material3/material3-android/1.5.0/material3-android-1.5.0-sources.jar).
Use the repository's resolved native components and evaluate their defaults
when upgrading.

## Type, shape, and accessibility

Use Geist with Android system fallback for missing glyphs. Author UI styles
using only the four standard weights — Normal (400), Medium (500), SemiBold
(600), and Bold (700) — and inherit Compose Material 3's default Type Scale
sizes, line heights, letter spacing, and default weights across all 15 roles
(injecting only `fontFamily`). Register `Geist.ttf`'s `wght` variable axis
across `100–900` isolated to `Geist` itself while propagating the matching
`FontStyle` weight to Android's untouched `"sans-serif"` system fallback chain,
so static and OEM-calibrated variable CJK fallback fonts match requested weights
and Android accessibility font-weight adjustment (`fontWeightAdjustment`)
without fallback axis overrides. Do not use non-standard weights (such as 550,
650, or 750) or ad-hoc font-size/line-height overrides.
Use sp and Android font conversion for text and line height, dp for geometry.
For a threshold expressed in multiples of the base font size, use the dp
corresponding to scaled 16sp. Support 200% text sizing. Give long text room to
wrap, let rows grow, and allow eligible filter strips to scroll. TalkBack reads
complete labels, titles, and status, including text ellipsized on screen.

| Material 3 role  | Size / line height / default weight                                   | Primary uses                                                                                                                                                                                |
| ---------------- | --------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `headlineLarge`  | 32/40sp, 400                                                          | Full-screen entry brand title                                                                                                                                                               |
| `headlineMedium` | 28/36sp, 400 (`600` on entry/welcome titles)                          | Full-screen entry and new-chat welcome titles (regular height)                                                                                                                              |
| `headlineSmall`  | 24/32sp, 400 (`500` on Credits balance, `600` on detail titles)       | Confirmation dialog titles, workflow/connector detail titles, Credits balance                                                                                                               |
| `titleLarge`     | 22/28sp, 400 (`600` on compact entry/welcome, `700` on Markdown H1)   | Small `TopAppBar` titles (except the conversation bar), adaptive panel titles (including app update detail), compact confirmation/entry/welcome titles, monospace device codes, Markdown H1 |
| `titleMedium`    | 16/24sp, 500 (`700` on Markdown H2–H6)                                | Markdown H2–H6 headings, failure/recovery card headings, empty/load-failure titles                                                                                                          |
| `titleSmall`     | 14/20sp, 500                                                          | Section and group headings across Settings, catalogs, workspace search, conversation Find, resources, and Chat Options                                                                      |
| `bodyLarge`      | 16/24sp, 400 (`600` for unread chat rows and detail section headings) | Conversation replies and user bubbles, composer and form inputs, search fields, default list/settings row titles, swipe action labels, setting choices                                      |
| `bodyMedium`     | 14/20sp, 400                                                          | Standard supporting copy, list/settings/account subtitles, sheet explanations, collapsed earlier replies, trigger sources, Snackbar copy, monospace code blocks                             |
| `bodySmall`      | 12/16sp, 400                                                          | Field `supportingText`, above-field labels, activity status (`Working…`), turn summaries, completion timestamps, model notices, status/workflow metadata, code headers/footers              |
| `labelLarge`     | 14/20sp, 500 (`700` for matched characters)                           | Buttons, `FilterChip`, `SuggestionChip`, `ExtendedFAB`, `PrimaryTabRow`, `DropdownMenuItem`, viewer scope labels, slash command names                                                       |
| `labelMedium`    | 12/16sp, 500                                                          | Conversation `TopAppBar` Project subtitle, reading jump pill, compact slash-popup headings                                                                                                  |
| `labelSmall`     | 11/16sp, 500                                                          | Numeric `Badge` counts (For You unread and queue count)                                                                                                                                     |

Use 600 for the Okou name above replies,
[conversation resource card titles](../features/conversation.md#conversation-resource-cards)
(artifacts, mail drafts, and Cloud Browser previews), conversation links, and
Markdown table headers to distinguish them from nearby body copy.
Use 600 for integration and automation names in their detail sections, the
account being disconnected, and the plain preview failure title. These use
their existing type role and line height.

Deliberate text-size exceptions beyond the 15 default roles include the
conversation `TopAppBar` title (`18/24sp`, Medium `500`, `0sp` tracking, to
keep dynamic chat titles compact beside the optional Project subtitle while
other small `TopAppBar` screens remain on `titleLarge`; see
[conversation](../features/conversation.md#transcript-and-app-bar)), plus two
geometric exceptions where fixed circular bounds govern legibility: the home
toolbar update download percentage (`12sp` Bold tabular cap with `0sp` tracking
inside the 48dp button, see
[app updates](../features/app-updates.md#entry-and-presentation)) and the
circular [workspace avatar monogram](../features/workspace.md#workspace-identity-and-switching)
(44% of diameter for wide glyphs and 50% otherwise, converted to sp at the
current font scale, with a 16sp cap for the neutral failed-upload fallback).
Use `SemiBold` and `0sp` tracking for both monogram variants.

Inline Markdown `<sup>` and `<sub>` in the
[conversation transcript](../features/conversation.md#transcript-and-app-bar)
use 75% of the surrounding text size with a raised or lowered baseline.

Common compact gaps are 4, 6, and 8dp. Content and group spacing use 12, 16,
24, and 32dp. Use 1dp for separators and thin borders, and 2dp for an independent
focus outline. Standard fields, menus and Snackbar use 4dp corners. Settings
groups and conversation resource cards use 16dp. Standard panels and
confirmations use 28dp, and pill-shaped search uses half its measured height.

Use at least 48 × 48dp of touch area for standalone actions, using
`minimumInteractiveComponentSize()` where appropriate. Center the icon inside
its target. The compact inline
[reply action bar](../features/conversation.md#reply-actions) is the explicit
exception to 48dp horizontal layout spacing, using a 32dp horizontal pitch
while keeping Compose's 48dp vertical touch-target expansion. When a selection control belongs to a row, make the row the
touch and accessibility target and expose one selection state. Keep options
and dismissal accessible by keyboard and TalkBack. Use text, shape, or
weight along with color to communicate state. Place focus inside an open
overlay and restore it to the origin on dismissal.

## Theme and color

Generate the light and dark schemes from one seed per palette using Material
Color Utilities 0.4.0, Tonal Spot, specification 2021, Phone, and standard
contrast (0). The [Android generator](../../scripts/theme/generate.mjs) owns
the palette seeds and generated roles. Apply the workspace's resolved display
mode to the app and system bars.

- Use the component's default role mapping. Use `enabled`, `selected`, and
  `isError` to express state. Test the actual composited color: body and
  enabled action text at least 4.5:1, functional symbols, static status marks,
  independent focus outlines, and active loading segments at least 3:1.
  Check light, dark, selected and pressed states and disabled semantics.
- Use `Outline` for boundaries essential to recognizing a control. Measure
  contrast against the inside and adjacent surface. For an off switch also
  check the outline and thumb against its track. Use `OutlineVariant` for
  decorative card edges, separators and timelines. Outlined buttons in tool
  actions and recovery cards use their default `OutlineVariant` border and
  `OnSurfaceVariant` label, with the label identifying the action.
- Use the page background under content and reading-edge fades. Use `OnSurface`
  for primary text and `OnSurfaceVariant` for supporting copy. Use `Primary`
  for unread, running, update-available, upload, and loading indicators.
  The [chat-list running pulse](../features/inbox.md#running-pulse) shares the
  `Primary` role with the unread dot and uses a breathing hollow ring with an
  exhale ripple to distinguish the two states, while the
  [conversation activity row](../features/conversation.md#activity-and-stop)
  uses a hollow four-petal Okou mark. Use
  `Error` for actionable account or authorization errors, field or upload
  failure, unavailable originals, confirmed email delivery failure (`Bounced`),
  system incompatibility, installation error, and imminent reset credit
  expiration (24 hours or less remaining). Run failure and temporary
  update check/download failure use ordinary surfaces and supporting text.
  Snackbar uses its inverse roles.
- On neutral surfaces use the theme's main text color for the independent
  keyboard focus outline. Inside a filled control use its paired foreground.
  Snackbar focus uses `InversePrimary`. Check focus against its actual
  adjacent color.

### Color exceptions

The table records intentional treatments. Evaluate other standard controls
using their Material 3 defaults. Inspect color arguments, overridden theme
scopes, borders, and backgrounds when changing these surfaces.

| Control                                                                                                       | Treatment and scope                                                                                                                                                                                                                                               |
| ------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Confirm delete or disconnect                                                                                  | Enabled destructive `TextButton` uses `Error`. Disabled uses `TextButton` defaults.                                                                                                                                                                               |
| [Queue count](../features/composer.md#send-and-queue) and [For You count](../features/for-you.md#inbox-entry) | `Primary` container and `OnPrimary` number                                                                                                                                                                                                                        |
| [For You feedback reasons](../features/for-you.md#feedback)                                                   | Single-line `ListItem` has a transparent normal and disabled container to show the shared panel surface. Text, icons, shape, and state layers follow `ListItem` defaults.                                                                                         |
| [Inline choices in mixed forms](#mixed-form-sheets)                                                           | Use transparent resting, selected, and disabled `ListItem` containers on the shared panel surface. The leading native selection mark identifies the state.                                                                                                        |
| [Composer](../features/composer.md#input-layout)                                                              | `SurfaceContainerLow` with `Outline` for a recognizable input boundary                                                                                                                                                                                            |
| [Draft image remove](../features/composer.md#attachments)                                                     | Circular `SurfaceContainerLow` backing with `OutlineVariant` edge and `OnSurface` glyph over the thumbnail. Clip default state layers to the circle.                                                                                                              |
| [Return to latest](../features/conversation.md#reading-and-live-history)                                      | `SurfaceContainerLow` with `Outline` to distinguish the floating control from content                                                                                                                                                                             |
| [Omnibox secondary-filter button](../features/inbox.md#workspace-search)                                      | The category strip's trailing `filter_list` `IconButton` uses `SecondaryContainer` and `OnSecondaryContainer` when a non-default secondary filter is active.                                                                                                      |
| [Blank workspace search directory cards](#workspace-search-directory-entries)                                 | `SurfaceContainerLow` card with `SecondaryContainer` and `OnSecondaryContainer` for the leading icon tile.                                                                                                                                                        |
| [Settings group](../features/settings.md#settings-layout)                                                     | `SurfaceContainerLow` and `OutlineVariant` express grouping                                                                                                                                                                                                       |
| Segmented search, directory, and resource rows                                                                | Resting and disabled `SegmentedListItem` rows and loading skeletons use `SurfaceContainerLow` on `Background` to express group boundaries; selected rows use native `SecondaryContainer` and `OnSecondaryContainer`.                                              |
| [Selected single-choice rows in adaptive panels](#switches-and-single-choices)                                 | Full-row `SecondaryContainer` and enabled `OnSecondaryContainer` content for check and radio rows in Settings options, Workspaces, Models, [Artifact access](../features/artifacts-and-sharing.md#sharing-and-access), [Conversation share visibility](../features/conversation.md#share-conversation), and [Connector authorization](../features/connectors.md#authorization). Disabled selected rows keep the container and use 38% `OnSurface` for content and marks. |
| Other selected and current rows                                                                               | The current two-pane row and selected composer candidates use `SecondaryContainer` with `OnSecondaryContainer` across the row. Hover on an enabled selected row adds 8% `OnSecondaryContainer`. Preserve selection markers and default control semantics. |
| [Inline composer mentions](../features/composer.md#at-sign-mention-suggestions)                               | Apply `SecondaryContainer` and `OnSecondaryContainer` to the reference text span with Medium weight.                                                                                                                                                              |
| [Selected conversation share messages](../features/conversation.md#share-conversation)                        | The selected message row uses `SecondaryContainer` and `OnSecondaryContainer`.                                                                                                                                                                                    |
| [Model account headers](../features/settings.md#model-accounts-and-quota)                                     | In a provider card group, active and standby headers share `SurfaceContainerLow` with their details. A native trailing Material 3 radio inside a 24dp slot identifies selection, swapping in-place to a centered 20dp `Primary` progress indicator while switching. |
| [Model account reset credit expiration](../features/settings.md#model-accounts-and-quota)                     | When remaining duration is 24 hours or less, render the expiration text in `Error` with `Medium` weight on `SurfaceContainerLow`; keep `OnSurfaceVariant` regular weight beyond 24 hours. |
| [For You read-only Send to](../features/for-you.md#directions-and-send-outcomes)                              | The read-only `InputChip` retains the enabled selected colors, including its `SecondaryContainer` background, throughout editing and submission.                                                                                                                  |
| [App update preparing and downloading action](../features/app-updates.md#action-and-progress-appearance)      | Keep the primary button frame with a `SurfaceContainerHigh` container and `OnSurface` label. Once byte progress is known, show a 2dp line along the bottom with `Primary` fill on a `SecondaryContainer` track.                                                   |
| [Workflow command label](../features/workflows.md#catalog-and-detail)                                         | The read-only command uses `OnSurface` text on `SurfaceContainerHigh`.                                                                                                                                                                                            |
| [Video play badge](../features/artifacts-and-sharing.md#video-and-audio-playback)                             | Over video posters and their placeholders in the viewer, on inline video tiles, and on sent video attachment tiles, the circular badge uses `SecondaryContainer` at 92% opacity with an `OnSecondaryContainer` play glyph.                                        |
| [Reply actions](../features/conversation.md#reply-actions)                                                    | Extra Small `IconButton` controls (`monitoring`, `content_copy`, `share`) and Credit usage `TextButton` in the reply action row use `OnSurfaceVariant` for resting content color instead of `LocalContentColor` / `Primary`.                                                    |
| [Empty Inbox Project new chat row](../features/inbox.md#chat-and-project-rows)                                | Enabled `ListItem` uses `Primary` for its `edit_square` icon, label, and state layers on the default container surface. Disabled uses `ListItem` disabled content color (38% `OnSurface`). Independent keyboard focus keeps `OnSurface`. |
| [Model usage chart series](../features/settings.md#model-usage)                                               | Twelve-color categorical chart palette with separate light (`#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`) and dark (`#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8`) tables for stacked bars and model swatches, verified ≥ 3:1 against `SurfaceContainerLow` and `SurfaceContainer` across all eight palettes. |

Clerk's native fields obtain their surface and focus styling through its SDK
theme integration. See [Clerk sign-in](../features/workspace.md#clerk-sign-in).

## Press, hover, and selection

Use the native Material 3 indication on buttons, rows, menu items, tabs, cards,
standalone image links, and selection controls. Clip press and hover to the
visible shape. The touch target can extend beyond this shape. Use one ripple
for a row-owned choice. Disabled controls use their ordinary disabled surface
and semantics. In shared settings rows, switch rows and adaptive single-choice
rows, disabled titles, supporting copy, values, icons, and selection marks
use 38% `OnSurface`. Apply the opacity to each content color while preserving
the row surface and any decorative placeholder. The switch itself uses the
native disabled colors. Read-only information retains its normal content
colors. Inline text links use the native text link interaction.

Use the component's ripple timing, radius, and theme color. The audited state
layers use a 10% press starting opacity and 8% hover. Reference foregrounds are
`Primary` for `TextButton` and primary tabs, `OnSurfaceVariant` for
`OutlinedButton`, the icon or item foreground for standard icon buttons and
menu items, and `InversePrimary` / `InverseOnSurface` for Snackbar Undo and
Dismiss. Keep keyboard focus distinct from selection and hover.

A pending confirmation keeps its focused action in place with disabled
styling and semantics. Announce the pending label and suppress repeat
activation until the operation settles.

## List rows

Use Material 3 `ListItem` with the trailing `content` parameter for chat,
Project, queue, and modal-sheet rows. Baseline content padding is 16dp at both
ends and 10dp vertically. The component owns the precise-pointer value (12dp
reference). Default minimum heights for one, two and three lines are 56, 72 and
88dp. Let actual text and system size expand the row. The heading uses
`bodyLarge`, supporting copy uses `bodyMedium`.

Custom Settings rows and adaptive panel option and action rows use the same
touch-mode padding from `ListItemDefaults.ContentPadding`.

Use `ListItemDefaults.shapes()` (default theme references are 4dp at rest,
12dp on hover, and 28dp on selected, pressed, and focused states). The
[chat row](../features/inbox.md#chat-and-project-rows) uses its specified
full-pill treatment in the last three states.

For full-page search, tool directory, and conversation resource lists
(Workspace Search, Workflows, Artifacts, Connectors catalog, Find messages, and
Conversation Resources), use Material 3 `SegmentedListItem` grouped by semantic
section. Inset each segmented row 16dp horizontally from the content column
edges so the outer card edges align with the 16dp search bar, filter strip, and
section headings while `ListItemDefaults.ContentPadding` (16dp inner horizontal
padding) places row content at a 32dp inset. Separate consecutive rows within a
group by `ListItemDefaults.SegmentedGap` (2dp), use
`ListItemDefaults.segmentedShapes(index, count)` (16dp `CornerLarge` outer
corners, 4dp `CornerExtraSmall` inner corners, 16dp selected/pressed/focused,
and 12dp hovered), and use `SurfaceContainerLow` for resting and disabled row
containers (see [color exceptions](#color-exceptions)). Keep rows hosted inside
a `SurfaceContainerLow` modal sheet (such as [connectors in
chat](../features/connectors.md#connectors-in-chat)) as flat transparent
`ListItem` rows.

### Workspace search directory entries

Use equal-width Material 3 cards for the
[blank workspace search directories](../features/inbox.md#workspace-search).
Inset the group 16dp horizontally and 8dp below the filter strip. Use an
8dp gap, 16dp corners, `SurfaceContainerLow`, the default ripple, and the
shared keyboard focus outline. Place each 20dp glyph in a 28dp
`SecondaryContainer` with `OnSecondaryContainer`. Use the same color pair
for all three entries and identify each directory by its glyph and title.
Use a single line each of `labelLarge` and
`bodySmall` for the title and subtitle, with `OnSurfaceVariant` for the
enabled subtitle.

If the inset content width is less than 19 times the dp equivalent of
scaled 16sp, or a translated title needs more room than its card offers,
use the shared segmented directory rows. Keep the leading icon and
trailing chevron and allow both text lines to wrap.

## Search bars and filters

Use the Material 3 `SearchBar` appearance for search and its normal focus
behavior. The home and workspace search fields and reference-panel inputs use the larger
of 48dp and the dp equivalent of the scaled 24sp line height plus 16dp, a
radius of half the resulting height, 12dp inner horizontal padding, a 20dp
search icon, and an 8dp gap to the 16/24sp text. The [workspace search
hub](../features/inbox.md#workspace-search) places Back in the toolbar's leading
slot. Find messages uses an integrated search pill with a
minimum height of the larger of 56dp and the scaled 24sp line height plus 16dp,
inset 16dp horizontally from the content column, with 4dp leading padding
around the 48 × 48dp Back `IconButton`, a 4dp gap to the 16/24sp text, and
symmetric 4dp trailing padding when the clear `IconButton` is shown (16dp when
absent). The roles are `SurfaceContainerHigh`, `OnSurface`, and
`OnSurfaceVariant`. Use a `Primary` cursor and the theme selection background
(40% `Primary`). Keep the start and height stable across focus changes.

With text present, show a clear `IconButton` with a 20dp icon in a 48 × 48dp
target. Clearing keeps the scope and restores its default results and input
focus. Update results once IME composition commits. Give the field a localized
name that includes the search scope. In a reference panel, keep the field
under the title and 8dp above the independently scrolling results.

Use segmented [list rows](#list-rows) for search, directory, and resource
results. Group headers use `titleSmall` (14/20sp, weight 500) aligned at 16dp
with 8dp bottom padding above segmented cards (0dp bottom padding when a
trailing 48dp “View all” `TextButton` already supplies vertical clearance), 8dp
top padding on a leading group, and 12dp top padding on subsequent groups.
Unheaded segmented lists and skeletons start 8dp below the filter strip. “View
all” and “Search all types” use `TextButton` defaults, offsetting a trailing
“View all” button by 4dp from the pane edge so its label aligns with the 16dp
outer edge. “Search all types”
returns focus to All.

Use Material 3 `FilterChip` with its default 32dp visual height, 48 × 48dp
minimum touch target, 8dp corners, `labelLarge` text and `OutlineVariant`
unselected border. Use `SecondaryContainer` and `OnSecondaryContainer` for
the selected state.

- Single-select filters and categories, including the omnibox and the Feature
  switches maintainer filter, omit the leading check icon. The selected colors
  convey selection without changing chip width.
- Multi-select chips, including the workflow schedule's `Run days`, always
  reserve a leading slot sized to `FilterChipDefaults.IconSize` (18dp). Show
  `check` when selected so selection has a cue beyond color and chip widths
  stay stable when options are toggled.

Use 8dp horizontal gaps. Standalone filter strips span the full content column and
scroll edge-to-edge with 16dp internal start and end content padding and a 16dp
fade on any side that has more options. Bring the chosen or keyboard-focused
filter into view outside the edge fade.

## Tool directory and actions

Workflow, connector, and artifact catalogs live inside the
[workspace search](../features/inbox.md#workspace-search) omnibox hub. Their
rows and loading placeholders use 16dp-inset segmented [list rows](#list-rows)
within the hub's 720dp content width cap. Cards align with the leading chip
start edge and share their trailing edge with the expanded search field and
the trailing filter button's 40dp visual edge. Row media tiles sit at 32dp
from the column edge. Align group headings with the 16dp card start edge, using
8dp top and 8dp bottom padding on a leading heading (0dp bottom padding when a
trailing 48dp `New` or `View all` `TextButton` supplies clearance) and 12dp top
and 8dp bottom padding on subsequent headings; start unheaded segmented lists
and loading skeletons 8dp below the filter strip. The leading icon or thumbnail
region is 40 × 40dp with 12dp corners, a 20dp symbol, and a 12dp gap to the
title. Filter and query updates replace results in place. In an empty detail
pane, center 14/20sp `OnSurfaceVariant` guidance within 16dp padding.

Use Material 3 filled `Button` for a primary action, `OutlinedButton` for
a secondary action with a boundary, and `TextButton` for tertiary actions.
Reuse `ButtonDefaults` for the pill shape, `labelLarge` (14/20sp, 500),
content padding and state layers. Reference touch-mode containers are at
least 58dp wide and 40dp high, with 48 × 48dp touch targets and automatic
text-height growth.
Filled and outlined buttons use 8dp vertical and 24dp horizontal padding at
the baseline. Leading icons use 16dp start and 24dp end padding. Text buttons
use 12dp horizontally, with 16dp at the end when leading with an icon.
`ButtonDefaults.IconSize` is 18dp with an 8dp label gap. The
[conversation follow-up chip](../features/conversation.md#completion-and-follow-ups)
uses a standard outlined `SuggestionChip` with 4dp top and bottom inner
padding to fit single-line and two-line labels.

Workflow and connector detail bodies and action containers share the 720dp
cap used by directories, search, Inbox, and Settings. Inset detail content
20dp per side in one pane and 32dp per side in two. Conversation, composer,
conversation resources, and standard artifact previews use a 768dp cap.
Detail titles are 24/32sp. Section headings and prose are 16/24sp. Anchor
bottom actions to the page surface with a 1dp divider. Use full content width
in one pane and end alignment in two. An editor places Save and Cancel in its
own action group. Status labels use 12/16sp with a 7dp dot 5dp away where
applicable, `Primary` for enabled, running or connected, supporting color for
paused or completed, and `Error` for account errors requiring action.

Use Material 3 `PrimaryTabRow` where the design specifies primary tabs.
Distribute tabs equally, with `labelLarge` and at least 48dp touch height.
Use the page background and a 1dp bottom divider. The selected label and
under-label 3dp indicator use the default `Primary` with 3dp upper corners.
Unselected labels use `OnSurfaceVariant`. Keep the independent keyboard focus
outline, default indicator motion, arrow navigation, and accessibility state.

## Switches and single choices

Use Material 3 `Switch` for settings and model fast mode, with one row-owned
`toggleable` action and role.
Use the component defaults for interaction and animation. Its reference
track is 52 × 32dp with 16dp corners. Off thumb is 16dp with 8dp end
inset and on thumb is 24dp with 4dp inset. During an enabled press the
thumb is 28dp with 2dp inset. Keep the track in place and use ordinary
row surface. Use `Primary` / `OnPrimary` for on track and thumb.
Off track is `SurfaceContainerHighest` with 2dp `Outline` and
`Outline` thumb. Check 3:1 for thumb to track and track to row as
applicable. In disabled state keep thumb position. With `SwitchDefaults`
composited on `Surface`, on track uses 12% `OnSurface` and its thumb
uses `Surface`. Off track uses 12% of its track color, outline 12%
`OnSurface`, and thumb 38% `OnSurface`.

A selected row in an adaptive modal single-choice list uses full-row
`SecondaryContainer` with `OnSecondaryContainer` for enabled row content.
Apply this treatment to both check and radio rows. Keep the default enabled
radio mark colors. A disabled selected row retains its container and
selection with 38% `OnSurface` for content and the selection mark. Hover on
an enabled selected row uses the 8% `OnSecondaryContainer` layer. An in-flight
operation in the indicator slot uses `Primary` for its active progress.
The [Model accounts card header](../features/settings.md#model-accounts-and-quota)
is the registered exception for a row that shares one `SurfaceContainerLow`
with its details.

Text-only single-choice settings use the [shared adaptive panel](#menus-panels-and-confirmation-dialogs)
with 16dp side padding and a 28dp grouped shape. Use `titleLarge` and leave
8dp below the header. At least 56dp row height (72dp with supporting text),
12dp corner radius, shared [ListItem padding](#list-rows), and 12dp element
spacing, with `bodyLarge` (16/24sp) wrapping label and `bodyMedium` (14/20sp)
supporting text. Reserve a 24dp trailing selection mark slot (or centered
20dp progress indicator while switching). Use the shared 2dp focus treatment.
Where specified, use a default Material 3 `RadioButton` in this trailing
slot. The entire row is one selectable target and announces its complete
label and selection.

Open with the current choice in the independent scrolling region,
or first eligible choice if unresolved. Keep the title fixed. Move
only focus with arrow keys and commit on confirm key or tap.
Preserve focus and scroll on background updates. Restore the origin
on select or cancel, using related available focus if the entry
disappears. See [model panel](../features/settings.md#model-panel)
for its two-line variant.

## Menus, panels, and confirmation dialogs

- `DropdownMenu` / `WorkspaceMenu` uses `DropdownMenuPopup` with its default
  `SurfaceContainer`, 4dp corners, 3dp shadow, and 8dp vertical padding. Use an
  Okou width of 244dp, reduced for narrow windows with at least 12dp from each
  edge and 4dp from the anchor. Scale and fade from the anchor-relative
  transform origin using Material 3 `MotionScheme.standard()`, retain the last
  items visually during exit without flashing disabled styling, drop touch,
  focus, Back, and accessibility semantics immediately on dismissal so origin
  focus restores without waiting for the exit, settle directly at zero animation
  scale, and drop the popup immediately when its destination leaves `RESUMED`.
  `DropdownMenuItem` has a 48dp minimum height, `labelLarge`, 12dp
  horizontal padding, a 24dp icon and 12dp icon gap. Disabled text and icons
  use the default 38% `OnSurface`. Scroll a constrained menu internally.
  Direction keys skip disabled choices. Tab or Escape dismisses and restores
  origin focus.
- On phones at regular heights (480dp and above), use `ModalBottomSheet`,
  default `SurfaceContainerLow`, top shape
  (28dp in the default theme), shadow, and `BottomSheetDefaults.SheetMaxWidth`
  (640dp reference). Use the default visible handle (`OnSurfaceVariant`,
  32 × 4dp reference) where drag dismissal is available. Respect the top
  safe area and keep the measured body during drag. From scrolled content,
  drag it to the top and hand the remaining displacement of the same gesture
  to the sheet. Use native release, dismiss, rebound, and predictive Back.
- At regular heights, the wide centered panel has 28dp corners, a 460dp width
  cap and no drag handle. Use 16dp side padding, 22dp bottom padding and
  separate system insets for both regular-height variants.
- Every adaptive `SettingsSheet` fills the available window with square
  corners below 480dp of pre-IME window height. This includes reading, editing,
  single-choice and update-detail panels at any width. Use a small
  `TopAppBar` with Back and a 1dp `OutlineVariant` bottom divider spanning
  the safe width. The body and footer have their own 16dp side padding, with
  12dp bottom padding and separate system insets.
- The [reply fork composer](../features/composer.md#reply-forks) supplies
  its own side insets in all three panel layouts. Do not add panel padding
  to the input or its destination chip.
- Keep a reading footer pinned when a body line fits above it. Reduce the
  gaps above and below the body when needed to fit that line. If the inset
  viewport is shorter, let the body and footer scroll together. Keep the app
  bar fixed while at least one 48dp touch target fits below it.
- Use `titleLarge` (22/28sp) for panel titles.
  Panel option and action rows align with Material 3 `ListItem` geometry:
  56dp one-line or 72dp two-line minimum height, 12dp corners, shared
  [ListItem padding](#list-rows), 12dp element spacing, `bodyLarge` (16/24sp) titles,
  `bodyMedium` (14/20sp) supporting text, and 24dp standard leading icons
  and trailing selection mark slots. Panel explanations use `bodyMedium`
  (14/20sp) supporting text unless specified.
- Use the shared centered Material 3 confirmation dialog for delete, discard,
  disconnect, sign-out, usage reset, skipping unuploaded attachments, and
  install-source explanation. Use `SurfaceContainerHigh`, 28dp corners, a
  max width of 360dp, at least 24dp outer margin and 24dp padding. Use an
  action title at 24/32sp weight 400 in `OnSurface`, and scrollable 14/20sp
  `OnSurfaceVariant` text stating the object and impact. Leave 16dp from
  title to body and 24dp to the action row. Actions are default `TextButton`
  with 48dp touch height and 8dp gaps. See [destructive color](#color-exceptions).
- When usable dialog height is below 12 base-font units, use 12dp outer
  margin, 16dp padding, `titleLarge` (22/28sp) title, 8dp between title and body, 12dp
  between body and actions, and 8dp button side padding. Leave at least
  two readable body lines. At smaller height, allow the entire dialog to
  scroll through all actions. System permission, settings, and installer
  UI retain their system presentation.

### Visibility scope and confirmed link

Use the adaptive `SettingsSheet` for link visibility selection and confirmed
link display. Keep the sheet's own insets and align headings, notes, preview
text, status text, and the outside edge of the URL frame with the 16dp
`ListItemDefaults.ContentPadding` text column inside the body. The footer
uses the sheet's standard inset.

Use one selectable group of whole-row `SettingsRadioRow` controls. Conversation
snapshots use Who can view, with Only me (owner only), Workspace members,
and Anyone with the link. Keep Only me as the default. Artifacts use Who
can access, with Invited people, Workspace members and invited people,
and Anyone with the link. Use the same resource-specific labels in Current
access. Only [artifact access](../features/artifacts-and-sharing.md#sharing-and-access)
supports a second group for the audience role.

Each row has wrapping `bodyMedium` supporting text that explains who can open
the link. Name the source workspace or identify the original workspace
when its name is unavailable. When the
panel opens, use `SettingsChoiceFocus` once to reveal the selected option and
focus it in keyboard mode. In a bottom sheet, wait for expansion before
revealing the option so the opening scroll moves the body and the footer
stays on screen. Dialogs can reveal the option immediately. Arrow keys move
focus, and confirmation selects the draft. The option group remains readable
while submission is pending.

Use a wrapping `bodyMedium` URL in a `Surface` with a 1dp `OutlineVariant`
border, 12dp corners, and 12dp horizontal and 8dp vertical content padding.
Show the confirmed scope separately from an editable draft. Scope changes
take effect after the server confirms them. Use the confirmed address for
the actions that are available for the resource.

Use a filled `OkouActionButton` with an 88dp minimum width in the original
action slot. Measure all localized labels for that step, including progress,
at the current width and font scale. A pending submit retains keyboard focus
with disabled styling and semantics, announces its label, and prevents repeated
activation. Keep a polite `bodyMedium` status region 8dp above the primary
action. Measure the applicable localized messages and reserve up to two lines
in the fixed footer so scope choices stay visible with large text. Let longer
statuses scroll. If the footer scrolls together with the body, let the whole
status flow with it. Reserved text is invisible and excluded from accessibility.
Use `OnSurfaceVariant` for guidance or an unconfirmed outcome and `Error`
for failure. A failed read or save keeps Back and the applicable status
available. Follow the shared
[editing and save rules](state-and-feedback.md#editing-and-saving).

## Outlined fields and form actions

Use Material 3 `OutlinedTextField` for ordinary text. Use
`TextFieldLabelPosition.Above` for a visible label, with 12/16sp text,
4dp horizontal inset, and 4dp gap above the outline. A title can identify the
sole field while the field retains its accessibility name. Use 16/24sp input
text with 16dp horizontal content padding. Use a minimum of 56dp for single
line and 112dp for the Okou multiline editor, with `CornerExtraSmall` (4dp)
and 16dp between groups.

Keep the default transparent container, `OnSurface` value, and theme
selection. Use 1dp `Outline` at rest and the default 2dp `Primary` at focus.
Label is `OnSurfaceVariant` normally and `Primary` when focused. Disabled
label and value use 38% `OnSurface`, disabled outline uses 12%. Show field
failure via `isError`, which colors the label, hint, outline, and cursor with
`Error` while the value stays readable in `OnSurface`.

Outlined selectors for settings and workflow schedules use
the same field frame and above-label rules. The time field launches the
platform time picker and shows an `OnSurfaceVariant` clock. Secure inputs
and Clerk follow their owning component.

Use a shared `supportingText` region at 12/16sp, 4dp below the edge and
16dp inset, reserving one line where feedback can occur. Use
`OnSurfaceVariant` for guidance and pending verification and `Error` for
field failure. TalkBack ignores the reserved blank region. Keep other
controls in place for an in-line replacement. Animate only a necessary
height change.

Leave 16dp before the form action group and 8dp between controls. Follow the
owning Material 3 variant and minimum touch area. Measure the original action
slot using the longest state label, actual locale, and font. If width is
constrained, use the maximum wrapped height at that width. Use the same slot
for Save, pending and verification labels. Recalculate when the locale,
font, scale or available width changes. See [editing and form
feedback](state-and-feedback.md#editing-and-saving).

### Mixed form sheets

Use the [adaptive `SettingsSheet`](#menus-panels-and-confirmation-dialogs) for
a form that combines choices, text and other input controls. Keep context
and fields in the scroll body with 16dp between field groups.

Use native one- or two-line `ListItem` rows for inline checkboxes and radio
options. Use 12dp corners in every interaction state and keep the row
container transparent so related fields share the sheet surface. Put the
24dp checkbox or radio in the leading slot and use native checked, selected
and disabled marks. The whole row is one touch and accessibility target.
Use a selectable group for mutually exclusive options. Keep the separate
trailing-mark treatment for dedicated single-choice panels.

Use the shared outlined selection field for dropdowns, with a visible label
above the frame and a trailing `expand_more` icon. Reveal the current option
on open and restore focus to the field on keyboard dismissal. Preserve
unavailable choices with disabled semantics. Use the outlined text field
rules above for input typography, placeholder format hints and a reserved
supporting line, including secure entry.

Validate when the user submits, or on blur after an actual edit. Leave the
submit action available for an editable draft and show failures beside the
affected fields with accessible error semantics. Keep entered values so the
user can correct them.

Place the polite 14/20sp form status region 8dp above the form actions. For a
pinned footer, measure the localized status copy at the current width and
font scale, reserve up to two lines, and let longer messages scroll. Keep
reserved content invisible and out of accessibility. Show progress in the
action's original label when the action has a progress label. If the available
height cannot fit the footer and leave room for the form, scroll the full
status and actions together with the fields.

## Motion

Use platform navigation, IME and system chooser motion, native component
entry and exit, and the user's animation scale. `OkouTheme` configures Material
components with `MotionScheme.standard()`. Update background results,
progress values and same-size states in place. For a custom transition use
the documented behavior at 1×. The design uses 150ms (Short3), 200ms
(Short4) and 250ms (Medium1) from Material motion, as referenced by each
custom case. The [voice hold reveal](../features/composer.md#voice-transitions)
uses 400ms (Medium4) with fast-out-slow-in easing `(0.4, 0, 0.2, 1)`.
Standard easing is `(0.2, 0, 0, 1)`, decelerating entry is
`(0, 0, 0, 1)`, and accelerating exit is `(0.3, 0, 1, 1)`.

Reverse from the current visible value. App-window resizing reflows directly.
Animate an affected region's size when a user's action changes the layout.
Use Compose size transitions for supporting-text height, snackbars, and panel
substeps: let the outer modal or host anchor the sheet bottom, centered dialog,
or snackbar bottom while keeping animated content top-aligned inside its
changing bounds. At zero animation
scale, update directly and keep reading anchor, focus, tracking and static
status. Indeterminate circular progress becomes a static three-quarter arc
with the same bounds and accessibility status. Its default color is
`Primary`. Waiting thresholds count elapsed time from the operation independent
of animation scale. Verify custom motion at its endpoints, stage boundaries
and loop wrap, at 1× and zero. See [gesture continuity](layout-and-navigation.md#stable-layout-and-gestures).

Primary page push and pop and secondary destinations that drill down or
return use official Jetpack Navigation 3 `NavDisplay` `ContentTransform`
transitions with a symmetric 250ms (`Medium1`) full-width opaque horizontal
slide-over and 25% underlay parallax (`OkouMotion.Standard`). On push, slide
the opaque entering destination across 100% of the viewport width from end to
start with a subtle 16dp leading-edge shadow (peaking at 14% black and clearing
cleanly at rest), while parallaxing the departing underlay 25% toward start
under a subtle darkening scrim (0% to 12% black). Standard pop (including
toolbar Back, programmatic pop, and edge-free 3-button Back) is the symmetric
inverse: slide the opaque top page across 100% of the viewport width toward end
(or from start on a non-prefix pop) with its 16dp leading-edge shadow fading
cleanly at rest, while parallaxing the underlay across 25% of the viewport
width (returning from 25% toward start to rest as the 12% darkening scrim
lifts, or departing 25% toward end under the 12% darkening scrim on a
non-prefix pop). Mirror start and end in RTL. When a pop interrupts an
in-flight push, the already-parallaxed underlay returns smoothly from its
current visible offset to rest without snapping.

Clip secondary motion to its owning pane or full-window destination.
Keep the departing content visible through its exit and give only the
destination input, accessibility focus and Back so exiting controls cannot be
triggered during the transition. Conversation Find uses a 90ms
(`WorkspacePageExitMillis`) accelerating exit fade and 160ms decelerating
entry fade after a 90ms delay at a fixed horizontal position. Keyboard insets
can reflow the pane during the fade. Window or pane resizing reflows directly
in place.

For [predictive Back on a page](layout-and-navigation.md#primary-page-transitions),
only physical edge swipes (`EDGE_LEFT` / `EDGE_RIGHT`) drive `NavDisplay`'s
`SeekableTransitionState` predictive-back transition over the live `STARTED`
source: track the opaque current page linearly 1:1 with the gesture progress
across 100% of the viewport width away from the physical swipe edge (`EDGE_LEFT`
slides right, `EDGE_RIGHT` slides left) with its 16dp leading-edge shadow
fading cleanly as it exits, while parallaxing the live underlay linearly across
25% of the viewport width in the matching swipe direction (`EDGE_LEFT` returns
from 25% left to rest moving right, `EDGE_RIGHT` returns from 25% right to rest
moving left) as its 12% darkening scrim lifts.
Finish the predictive slide-over from the current progress on completion.
Clip the page and underlay inside the owning viewport, and skip drawing the
underlay and scrim at zero gesture progress until dragged. Edge-free Back
(`EDGE_NONE`, such as 3-button Back presses with or without gesture progress)
never enters predictive seek or mounts the underlay and always runs the
standard 250ms full-width opaque slide-over pop on release. When a Back
gesture starts while a previous page transition is still settling, skip the
preview drag and complete Back directly on release. On cancel, rewind both the
top page and the parallaxed underlay and restore the underlay scrim cleanly
back to the original state.
Workspace Search uses its fade-through and toolbar geometry along the gesture,
revealing live Home content. In-conversation Find results stay at a fixed
horizontal position at 100% scale, fading linearly as the gesture progresses,
cancelling back to 100% opacity, and finishing from the current opacity on
release.

### In-place motion

Use a 150ms (Short3) opacity transition for
[share-selection chrome](../features/conversation.md#share-conversation),
[workflow tab content](../features/workflows.md#catalog-and-detail) and
[Workspace Search categories](../features/inbox.md#workspace-search). Keep
the destination's layout stable during the animation. Share chrome uses
decelerating entry and accelerating exit. Tab and category bodies use standard
easing. Departing share chrome stays visible through its fade and yields
input and focus immediately. Same-category
keyword changes and Home list filters update directly.

For [image viewer routes](../features/artifacts-and-sharing.md#image-viewer),
use 200ms (Short4) with standard easing. Fade the viewer in over its stationary
source while scaling from 98% to 100% about the center. On ordinary dismissal,
reverse the same treatment over the restored source. Preserve the existing
predictive Back treatment when a gesture owns the transition. Show the
destination directly if its source is unavailable.

For live same-chat title updates in the
[conversation app bar](../features/conversation.md#transcript-and-app-bar) and
mounted [chat list rows](../features/inbox.md#chat-and-project-rows), use a
200ms (Short4) subtle vertical shared-axis crossfade: fade the outgoing title
out over 75ms with accelerating easing while drifting upward up to 5dp (capped
at one-third of line height), and fade the incoming title in over 150ms after a
40ms delay with decelerating easing while drifting upward into place from the
same offset. Snap container size immediately, clip to bounds only while
animating, hide the outgoing title from accessibility, and settle directly on
chat identity changes, window resize, or zero animation scale.

Apply these transitions to draw layers and settle directly on resize or at zero
animation scale. Use immediate switching between wide detail peers. Fading a
new live pane can expose the background during loading, and retaining the old
pane's pixels can obscure the newly selected destination.

Anchored [workspace menus](#menus-panels-and-confirmation-dialogs) use Material 3
`DropdownMenuPopup` with `MotionScheme.standard()` scale and fade around the
anchor-relative transform origin, yielding touch, focus, Back, and accessibility
immediately on dismissal. Anchored
[composer suggestion popups](../features/composer.md#candidate-presentation)
(`/` workflows and `@` mentions) share one non-focusable popup host that
animates over 150ms (`Short3`) with decelerating entry and accelerating exit:
fade between 0% and 100%, scale between 96% and 100% about the bottom center,
and lift 6dp into resting position within the 8dp composer gap. Query updates
and `/` ↔ `@` switches replace rows in place without overlapping popups;
dismissal retains the last rows visually without touch or accessibility
semantics, reverses cleanly if reopened mid-exit, settles directly at zero
animation scale, and drops immediately when the destination leaves `RESUMED`.

### Adaptive panel transitions

Within a `SettingsSheet`, a child level and its parent use Compose
`AnimatedContent` for a compact horizontal shared-axis transition driven by
`pageDepth`. A depth increase pushes the source 20dp toward start and brings
the destination in from 20dp toward end. A depth decrease reverses those
directions. At 1×, run the horizontal shared-axis transition over 200ms (Short4)
with standard translation easing `(0.2, 0, 0, 1)`, 72ms of accelerating
fade-out, and 128ms of decelerating fade-in. Mirror in RTL and reverse an
interrupted return from the current progress.

Only the active level receives touch, keyboard focus, accessibility actions,
and Snackbar feedback during the transition. Keep the footer with that
level and draw the departing header without interactive controls or
accessibility semantics. In sheets and centered dialogs, align a heading
without Back to the 16dp panel start inset. Keep a 48dp minimum header row
height at each depth so a one-line heading and body keep their vertical
alignment. When Back appears or disappears, move and fade the whole header
row with the body, clipping at the outer sheet or dialog surface rather than
the 16dp start inset. When both levels show Back, keep it stationary and
clip the transitioning heading text within its title slot beside Back. Keep
the short-window full-screen Back visible during the transition. If the
header must scroll with the content to keep controls reachable, replace the
header and body in place.

System Back from a child level runs the compact pop transition on completion;
root-level Back delegates to native `ModalBottomSheet` or `Dialog` dismissal,
including native sheet predictive-back scaling on Android 14 and later.

Replace same-level states or substeps in place without horizontal
translation. This includes changes between equal depths and panels with a
single level. For either kind of change, use `animateSize = true` to animate
necessary height changes: keep the inner header and body top-aligned while
the outer `ModalBottomSheet` anchors the sheet bottom and `Dialog` centers
the card. When `animateSize = true` without a pinned footer, let the outer
animated container clip departing body content vertically instead of clipping
it to the shorter target height on frame 1; keep body viewport clipping when
a pinned footer, full-screen layout, or non-animated size snap is active.
The full-screen panel keeps its window bounds. At zero animation scale,
settle both content and height immediately.

## Icons

Use Material Symbols Outlined. Use Google's 24dp Android vectors with weight
400, grade 0, fill 0, and component-provided tint. Use native
`Icon(painterResource(...))`. Preserve the source viewport and
`android:autoMirrored` setting. Directional navigation mirrors in RTL.
A toolbar icon is 24dp and the stop icon is 20dp. Trailing disclosure
chevrons (`chevron_right`) and expand arrows (`expand_more`) follow three
Material 3 host-default tiers. Use 24dp on standard list rows, directory rows,
resource rows, settings rows, workspace rows, conversation resource cards
with in-app navigation, and outlined selection fields. Use 18dp on
`TextButton` and `InputChip` controls (`ButtonDefaults.IconSize` and
`InputChipDefaults.IconSize`, with `ButtonDefaults.IconSpacing` inside
buttons). Use 16dp on compact inline text actions and for Project group-header
collapse chevrons paired with 16dp leading icons.
Standalone icons have localized action names. Decorative icons inherit a
visible label or parent semantics.
Monochrome model provider and image vendor brand marks (`Okou`, `OpenAI`,
`Anthropic`, `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`, `FLUX`) follow the
same single-color tinting rule via `LocalContentColor` with decorative
semantics—20dp inside model picker rows and 16dp beside Model accounts section
headings.

| Use                                                                            | Symbol                                                                                       |
| ------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------- |
| Filter, Search, Settings, More                                                 | `filter_list`, `search`, `settings`, `more_horiz`                                            |
| Insert, Photo/video, Take photo, File, Remove                                  | `add`, `image`, `photo_camera`, `folder`, `close`                                            |
| Back, New chat, Send, Latest, Source chat                                      | `arrow_back`, `edit_square`, `arrow_upward`, `arrow_downward`, `arrow_forward`               |
| Archive/Unarchive, Pin/Unpin, Mute/Unmute, Mark all read                       | `archive`, `unarchive`, `keep`, `keep_off`, `notifications_off`, `notifications`, `done_all` |
| Read and unread actions                                                        | `mark_chat_read`, `mark_chat_unread`                                                         |
| Inbox, Unread, Archived, Muted filters                                         | `inbox`, `mail`, `archive`, `notifications_off`                                              |
| Compact draft attachment count, Rename/Edit, Delete, Pager/Disclosure chevrons | `folder_open`, `edit`, `delete`, `chevron_left`, `chevron_right`, `expand_more`              |
| Draft, New Project, closed/open Project                                        | `edit_note`, `create_new_folder`, `folder`, `folder_open`                                    |
| Artifact actions, Copy, Share                                                  | `more_vert`, `content_copy`, `share`                                                         |
| Completed and incomplete Markdown tasks                                        | `check_box`, `check_box_outline_blank`                                                       |
| Show and hide passwords in Cloud Browser input                                 | `visibility`, `visibility_off`                                                               |
| Stop, Stopped, Follow-up, Selected choice                                      | `stop_circle`, `stop`, `lightbulb`, `check`                                                  |
| Queued, Replying, Completed, Rejected send or failed reply                     | `schedule`, `manufacturing`, `check_circle`, `error`                                         |
| Enter or exit fullscreen in a viewer or full-code panel                        | `fullscreen`, `fullscreen_exit`                                                              |
| Open externally, Play, Pause, Chat link                                        | `open_in_new`, `play_arrow`, `pause`, `chat`                                                 |
| Document, Website, Presentation, Video, Audio artifacts                        | `description`, `language`, `slideshow`, `videocam`, `audio_file`                             |
| Workflow, Connector, Artifact                                                  | `account_tree`, `extension`, `description`                                                   |
| Workflow catalog triggers (schedule/calendar, chat, Gmail, other events)       | `event`, `chat_bubble`, `mail`, `bolt`                                                       |
| For You, Send to existing chat, Acknowledge expiring credits                   | `volunteer_activism`, `chat_bubble`, `check_circle`                                          |
| Already done, Unplanned, Later, Fewer similar, Dismiss (For You feedback)      | `check_circle`, `block`, `schedule`, `thumb_down`, `close`                                   |
| Mode, Palette, Language, Time zone                                             | `brightness_6`, `palette`, `translate`, `schedule`                                           |
| Credits, Model, Accounts, Security, Sign out                                   | `paid`, `memory`, `account_circle`, `verified_user`, `logout`                                |
| Built-in tools, Proactive, Morning Brief                                       | `home_repair_service`, `auto_awesome`, `wb_twilight`                                         |
| What’s new, Offers, System updates                                            | `newspaper`, `sell`, `notifications`                                                         |
| Web search, Web extraction, Company and contacts                               | `search`, `description`, `contacts`                                                         |
| Website traffic, Keywords and rankings, Ad creatives                           | `monitoring`, `format_list_numbered`, `campaign`                                             |
| Creators and partners, Social media, Product research                          | `handshake`, `share`, `shopping_bag`                                                        |
| Financial data, Places and weather, Image generation, Other data tools          | `bar_chart`, `location_on`, `add_photo_alternate`, `build`                                    |
| Update status or loop trigger, Download                                        | `update`, `download`                                                                         |
| Developer options                                                              | `code`                                                                                       |
| View run logs, Model usage                                                     | `monitoring`                                                                                 |
| Open source licenses                                                           | `description`                                                                                |

[Material Symbols](https://fonts.google.com/icons) · [Android icon engineering](../../../docs/android/android-development.md#interface-icons)

### Launcher icon

Use the Okou mark in `#FFA500` on `#FAF5F3`. Adaptive foreground and
background layers are 108 × 108dp. Center the mark at 54dp high and about
53.8dp wide inside the 66 × 66dp safe zone. Let the launcher own mask and
motion. Use adaptive layers across supported Android releases (`minSdk` 28) and
a dedicated monochrome layer from Android 13.
Verify circle, squircle, rounded square, and square masks and monochrome
theming on a compatible launcher.

[Android adaptive icons](https://developer.android.com/develop/ui/views/launch/icon_design_adaptive)
