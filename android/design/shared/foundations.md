# Foundations

## Sources of values

| Source                      | Responsibility                                                                                                                     |
| --------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Android platform            | Window size classes, system insets and IME, nonlinear font scaling, Long Press timing and haptics, system pickers, predictive Back |
| Compose Material 3 defaults | Native components, variants, and default geometry, colors, state layers, interaction, and motion                                   |
| Material theme              | Generated light/dark color schemes, typography scale, shapes, and standard motion scheme                                           |
| Okou product values         | Explicit dimensions, thresholds, semantic role mappings, and registered exceptions defined in this specification                   |
| Runtime data                | Confirmed content, permissions, capabilities, versions, progress, quotas, and model multipliers                                    |

Evaluate Material 3 component defaults when upgrading the UI library rather
than duplicating library constants in feature chapters.

## Typography

Use **Geist** with Android's system font fallback chain for missing glyphs
(including CJK and accessibility font-weight adjustments). Inherit Compose
Material 3's default Type Scale sizes, line heights, letter spacing, and default
weights across all 15 roles. Author UI styles using only the four standard
weights—Normal (400), Medium (500), SemiBold (600), and Bold (700)—and avoid
ad-hoc font sizes, line heights, or intermediate weights (such as 550 or 650).

Use `sp` for text and line height and `dp` for geometry. When a responsive
threshold is expressed in base-font units (`em`), convert from scaled `16sp`.
Support up to 200% font scaling: let long text wrap, let rows grow, and allow
eligible filter strips to scroll. TalkBack must announce complete labels,
titles, and statuses even when truncated visually.

| Material 3 role  | Weight adjustments                                      | Primary uses                                                                                                                        |
| ---------------- | ------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------- |
| `headlineLarge`  | Default (400)                                           | Full-screen entry brand title                                                                                                       |
| `headlineMedium` | `600` on entry and welcome titles                       | Full-screen entry and new-chat welcome titles (regular height)                                                                      |
| `headlineSmall`  | `500` on Credits balance & KPIs; `600` on detail titles | Confirmation dialog titles, workflow/connector detail titles, Credits balance, usage KPIs                                           |
| `titleLarge`     | `600` on compact entry/welcome; `700` on Markdown H1    | Small `TopAppBar` titles (except conversation), adaptive panel titles, compact dialog/entry/welcome titles, device codes, H1        |
| `titleMedium`    | `700` on Markdown H2–H6                                 | Markdown H2–H6 headings, failure/action card headings, empty and load-failure titles                                                |
| `titleSmall`     | Default (500)                                           | Section and group headings across Settings, catalogs, workspace search, Find, resources, and Chat options                           |
| `bodyLarge`      | `600` for unread chat rows and detail section headings  | Conversation replies and user bubbles, composer and form inputs, search fields, list/settings titles, chat-list filter headings and `Back to Inbox` action, swipe labels, setting choices |
| `bodyMedium`     | Default (400)                                           | Supporting copy, subtitles, sheet explanations, collapsed earlier replies, trigger sources, Snackbar copy, monospace code blocks    |
| `bodySmall`      | Default (400)                                           | Field supporting text, above-field labels, activity status (`Working…`), turn summaries, timestamps, metadata, code headers/footers |
| `labelLarge`     | `700` for matched search characters                     | Buttons, `FilterChip`, `SuggestionChip`, `ExtendedFAB`, `PrimaryTabRow`, `DropdownMenuItem`, viewer scope labels, slash commands    |
| `labelMedium`    | Default (500)                                           | Conversation `TopAppBar` subtitle, reading jump pill, compact slash-popup headings                                                  |
| `labelSmall`     | Default (500)                                           | Numeric `Badge` counts (For You unread and queue count), quote source labels                                                        |

Use weight `600` (within each element's existing role) for the Okou reply
header name, [conversation resource card titles](../features/conversation-cards.md#conversation-resource-cards),
conversation links, Markdown table headers, integration/automation names in
detail sections, the account name being disconnected, and plain preview failure
titles.

### Registered typography exceptions

| Surface                                                                    | Override and rationale                                                                                                                                   |
| -------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Saved workflow recaps](../features/conversation-cards.md#workflow-recaps) | Step titles use `bodyMedium` SemiBold (`600`) to separate them from descriptions. Use `labelMedium` for summary and output labels and `bodySmall` for compact step labels. |
| [Conversation `TopAppBar` title](../features/conversation.md#transcript-and-app-bar) | `18/24sp`, Medium (`500`), `0sp` tracking—keeps dynamic chat titles compact above the model/Project subtitle while other small app bars stay on `titleLarge`. |
| [Home toolbar update download %](../features/app-updates.md#entry-and-presentation)  | `12sp` Bold (`700`), tabular digits, `0sp` tracking, visual size capped at `16dp` inside the `48dp` slot.                                                |
| [Workspace avatar monogram](../features/workspace.md#workspace-identity-and-switching) | `SemiBold` (`600`), `0sp` tracking, sized at `44%` of diameter for wide glyphs and `50%` otherwise (`16sp` cap on failed-upload neutral fallback).      |
| [Custom connector](../features/connectors.md#service-detail-and-accounts) and [credit member](../features/models-and-usage.md#credit-balance) monograms | `Medium` (`500`), `0sp` tracking, sized at `45%` of circle diameter with a `10dp` floor and matching line height. The decorative initial stays centered at all font scales. The surrounding row announces the name. |
| [Markdown `<sup>` and `<sub>`](../features/conversation-content.md#markdown-formatting) | `75%` of surrounding text size with raised or lowered baseline.                                                                                          |

## Spacing, shape, and accessibility

- **Spacing scale:** Compact gaps use `4`, `6`, and `8dp`; content and section
  spacing use `12`, `16`, `24`, and `32dp`. Separators and thin borders use
  `1dp`; independent keyboard focus outlines use `2dp`.
- **Corner radii:** Standard fields, menus, and Snackbars use `4dp`; Settings
  groups and conversation resource cards use `16dp`; action/code cards use
  `12dp`; adaptive panels and confirmation dialogs use `28dp`; pill search bars
  use half their measured height.
- **Touch targets:** Every standalone interactive action has at least a
  `48 × 48dp` touch target with its icon centered.
  - *Registered spacing exception:* The inline
    [reply action bar](../features/conversation.md#reply-actions) uses a `32dp`
    horizontal pitch while preserving `48dp` vertical touch-target expansion.
- **Row-owned selection & focus:** When a selection control belongs to a row,
  the entire row is one touch and accessibility target exposing one selection
  state. Communicate state with text, shape, or weight in addition to color.
  Place keyboard focus inside open overlays and restore it to the trigger (or a
  surviving peer) on dismissal.

## Theme and color

Generate light and dark schemes from one seed per palette using Material Color
Utilities Tonal Spot (standard contrast) across the eight workspace palettes,
applying the active workspace's resolved display mode to both the app and
system bars.

- **Contrast floors:** Verify actual composited contrast in light, dark,
  selected, and pressed states—at least **4.5:1** for body and enabled action
  text, and at least **3:1** for functional icons, static status marks,
  independent focus outlines, active loading segments, and switch tracks/thumbs.
- **Borders:** Use `Outline` for boundaries essential to recognizing an
  interactive control (such as input frames or off-state switches). Use
  `OutlineVariant` for decorative card edges, dividers, timelines, and default
  `OutlinedButton` borders.
- **Semantic roles:**
  - `Background` / `Surface` under content and edge fades; `OnSurface` for
    primary text; `OnSurfaceVariant` for supporting copy.
  - `Primary` for unread dots, running indicators, update-available indicators,
    uploads, and active progress. Chat-list running uses a breathing hollow ring
    to stay distinct from the solid unread dot; conversation activity uses the
    hollow four-petal Okou mark.
  - `Error` for actionable account or authorization errors, field or upload
    failures, unavailable originals, confirmed email delivery failures
    (`Bounced`), system incompatibility, installation errors, write rejections
    on action cards, imminent reset-credit expiration (24 hours or less), and
    auto-recharge paused after consecutive payment failures.
    Run failures and temporary read/update check failures use ordinary surfaces
    and `OnSurfaceVariant`.
  - Inverse roles for Snackbars (`InverseSurface`, `InverseOnSurface`,
    `InversePrimary`).
- **Keyboard focus outlines:** Use the surface's main text color (`OnSurface`
  on neutral surfaces, paired foreground inside filled controls,
  `InversePrimary` on Snackbars) for independent `2dp` focus outlines.

### Color exceptions

This table is the single registry for intentional Okou color treatments. Any
control not listed here uses its Material 3 default role mapping.

| Control                                                                                                             | Treatment and scope                                                                                                                                                                                                                                                                  |
| ------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Confirm delete or disconnect                                                                                        | Enabled destructive `TextButton` uses `Error`; disabled uses `TextButton` defaults.                                                                                                                                                                                                  |
| [Saved workflow recap labels](../features/conversation-cards.md#workflow-recaps) | Read-only connector and output labels use `OnSurface` text and check marks on `SurfaceContainerHigh`. |
| [Queue count](../features/composer.md#send-and-queue) & [For You count](../features/for-you.md#inbox-entry)         | `Primary` container with `OnPrimary` numeral.                                                                                                                                                                                                                                        |
| [For You feedback reasons](../features/for-you.md#feedback)                                                         | Single-line `ListItem` uses transparent resting and disabled containers over the shared panel surface.                                                                                                                                                                               |
| [Inline choices in mixed forms](components.md#mixed-form-sheets)                                                    | Transparent resting, selected, and disabled `ListItem` containers on the shared panel surface; leading native check/radio marks convey state.                                                                                                                                        |
| [Composer frame](../features/composer.md#input-layout)                                                              | `SurfaceContainerLow` with `1dp` `Outline` (`2dp` `Primary` on focus).                                                                                                                                                                                                               |
| [Draft image remove button](../features/composer.md#attachments)                                                    | Circular `SurfaceContainerLow` backing with `OutlineVariant` edge and `OnSurface` glyph over thumbnails; state layers clipped to the circle.                                                                                                                                         |
| [Return to latest pill](../features/conversation.md#reading-and-live-history)                                       | `SurfaceContainerLow` with `Outline` border to separate the floating pill from transcript content.                                                                                                                                                                                   |
| [Active secondary-filter button](components.md#search-bars-and-filters)                                             | Trailing `filter_list` `IconButton` uses `SecondaryContainer` and `OnSecondaryContainer` when a non-default secondary filter is active.                                                                                                                                              |
| [Blank workspace search directory cards](../features/workspace-search.md#blank-directory-entries)                   | `SurfaceContainerLow` cards with `SecondaryContainer` / `OnSecondaryContainer` icon tiles.                                                                                                                                                                                           |
| [Settings group cards](../features/settings.md#settings-layout)                                                     | `SurfaceContainerLow` container with `1dp` `OutlineVariant` border and dividers.                                                                                                                                                                                                     |
| [Segmented list rows](components.md#list-rows-and-segmented-lists)                                                  | Resting and disabled `SegmentedListItem` rows and loading skeletons use `SurfaceContainerLow` on `Background`; selected rows use `SecondaryContainer` / `OnSecondaryContainer`.                                                                                                     |
| [Selected single-choice rows in adaptive panels](components.md#switches-and-single-choices)                         | Full-row `SecondaryContainer` and enabled `OnSecondaryContainer` for check/radio rows in Settings, Workspaces, Models, [Sharing](../features/sharing.md), and [Connectors](../features/connectors.md#authorization). Disabled selected rows keep the container with `38%` `OnSurface`. |
| Other selected and current rows                                                                                     | Current two-pane chat row and selected composer candidates use `SecondaryContainer` / `OnSecondaryContainer` (`8%` `OnSecondaryContainer` hover layer when enabled).                                                                                                                 |
| [Inline composer mentions](../features/composer.md#at-sign-mention-suggestions)                                     | `SecondaryContainer` highlight with `OnSecondaryContainer` Medium-weight text span.                                                                                                                                                                                                  |
| [Options preview template variables](../features/conversation-cards.md#options-preview-and-confirmation)            | `TertiaryContainer` highlight with `OnTertiaryContainer` Medium-weight text span on `SurfaceContainerLow`.                                                                                                                                                                           |
| [Confirmed Options selection](../features/conversation-cards.md#options-preview-and-confirmation)                   | A decorative `16dp` `Primary` check distinguishes the submitted choice from the preview. Its label stays `bodyMedium` in `OnSurfaceVariant`.                                                                                                                                         |
| [Selected conversation share messages](../features/sharing.md#conversation-sharing)                                 | Selected message row uses `SecondaryContainer` and `OnSecondaryContainer`.                                                                                                                                                                                                           |
| [Model account headers](../features/models-and-usage.md#model-accounts-and-quota)                                   | Active and standby headers share `SurfaceContainerLow` with their details; selection is shown solely by the trailing radio (swapping to a `20dp` `Primary` spinner while switching).                                                                                                 |
| [Model account reset expiration](../features/models-and-usage.md#model-accounts-and-quota)                          | `Error` Medium (`500`) text on `SurfaceContainerLow` when `<= 24` hours remain; `OnSurfaceVariant` regular beyond 24 hours.                                                                                                                                                          |
| [For You read-only `Send to` chip](../features/for-you.md#directions-and-send-outcomes)                             | Read-only `InputChip` retains enabled selected colors (`SecondaryContainer`) throughout editing and submission.                                                                                                                                                                      |
| [App update preparing/downloading action](../features/app-updates.md#action-and-progress-appearance)                | Primary button frame uses `SurfaceContainerHigh` with `OnSurface` label plus a `2dp` bottom `Primary` bar on `SecondaryContainer` once byte progress is known.                                                                                                                       |
| [Workflow command badge](../features/workflows.md#catalog-and-detail)                                               | Read-only command label uses `OnSurface` text on `SurfaceContainerHigh`.                                                                                                                                                                                                             |
| [Video play badge](../features/artifacts-and-viewers.md#video-and-audio-playback)                                   | Circular badge over posters/thumbnails uses `92%` `SecondaryContainer` with `OnSecondaryContainer` play glyph.                                                                                                                                                                       |
| [Animated image badge](../features/conversation-content.md#inline-images-and-video)                                 | Compact `4dp`-corner `GIF` pill over static animated-image previews (`labelSmall`) uses `92%` `SecondaryContainer` with `OnSecondaryContainer` text.                                                                                                                                    |
| [Media playback speed button](../features/artifacts-and-viewers.md#video-and-audio-playback)                        | Playback speed `TextButton` in the shared media control bar uses `OnSurfaceVariant` at `1x` to match the elapsed/total time readout instead of `Primary`, and `Primary` when a non-default speed is active.                                                                          |
| [Reply action bar controls](../features/conversation.md#reply-actions)                                              | Extra-small icons and Credit usage use `OnSurfaceVariant` at rest. Checked rating toggles use an `OnSecondaryContainer` icon on a `SecondaryContainer` circle. Keep both icon colors during navigation and rating reads. Use Material disabled icon colors while saving or after a failed read. |
| [Empty Inbox Project new-chat row](../features/inbox.md#chat-and-project-rows)                                      | Enabled `ListItem` uses `Primary` for `edit_square`, label, and state layers on the default container; disabled uses `38%` `OnSurface`; focus keeps `OnSurface`.                                                                                                                     |
| [Model usage chart series](../features/models-and-usage.md#model-usage), [Credit balance & usage segments](../features/models-and-usage.md#credit-balance), & [Custom connector / member monograms](../features/connectors.md#service-detail-and-accounts) | Shared 12-color categorical palette (≥ 3:1 against light/dark neutral and selected surfaces across all 8 palettes): light `#2563EB`, `#C2410C`, `#047857`, `#7C3AED`, `#BE185D`, `#0E7490`, `#A16207`, `#4338CA`, `#BE123C`, `#0F766E`, `#7E22CE`, `#0369A1`; dark `#60A5FA`, `#FB923C`, `#34D399`, `#A78BFA`, `#F472B6`, `#22D3EE`, `#FBBF24`, `#818CF8`, `#FB7185`, `#2DD4BF`, `#C084FC`, `#38BDF8`. Monograms pair light swatches with `#FFFFFF` ink and dark swatches with the active theme `Surface` color (≥ 4.5:1 across all 16 schemes). |
| [Diff and patch lines](../features/artifacts-and-viewers.md#diff-and-patch-files) | Preserve conventional edit meaning across palettes with `OnSurface` text on addition `#D9F1DF` / `#173C2A` and deletion `#FBE0DE` / `#512828` backgrounds (light / dark). File headers use `SurfaceContainerHigh` and hunk headers use `SurfaceContainer`. Mark the selected header with `SecondaryContainer` and a `Primary` start rule. |
| [PDF search highlights](../features/artifacts-and-viewers.md#find-and-filter-in-previews) | Fixed white-paper-safe multiply tints in both light and dark themes (because PDF pages render on white paper): `#99FFEB3B` for non-active matches and `#CCFF9800` for the active match (≥ 11:1 contrast against black PDF text). |

Sign-in fields inherit theme roles through the sign-in SDK integration; see
[Workspace](../features/workspace.md#sign-in).

## Icons

Use [Material Symbols Outlined](https://fonts.google.com/icons) (24dp vectors,
weight 400, grade 0, fill 0, component-supplied tint, RTL-mirrored for
directional navigation). For vector bundling and license rules, see
[Android icon engineering](../../../docs/android/android-development.md#interface-icons).

- **Standard sizes:** Toolbar icons `24dp`; stop icon `20dp`; trailing
  disclosure chevrons (`chevron_right`) and expand arrows (`expand_more`) use
  three host tiers: `24dp` on standard list/directory/resource/settings/workspace
  rows, resource cards, and outlined selectors; `18dp` inside buttons and
  `InputChip` controls; `16dp` on compact inline text actions and Project
  collapse chevrons paired with `16dp` icons.
- **Monochrome vendor brand marks:** `Okou`, `OpenAI`, `Anthropic`,
  `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`, and `FLUX` follow
  single-color content tinting with decorative semantics—`20dp` in model picker
  rows and `16dp` beside Model accounts headings.
- **Accessibility:** Standalone icons carry localized action names; decorative
  icons inherit visible text or parent semantics.

| Use                                                                            | Material Symbol Outlined                                                                     |
| ------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------- |
| Filter, Search, Settings, More                                                 | `filter_list`, `search`, `settings`, `more_horiz`                                            |
| Insert, Photo/video, Take photo, File, Remove                                  | `add`, `image`, `photo_camera`, `folder`, `close`                                            |
| Back, New chat, Send, Latest, Table sort, Source chat                          | `arrow_back`, `edit_square`, `arrow_upward`, `arrow_downward`, `arrow_forward`               |
| Archive/Unarchive, Pin/Unpin, Mute/Unmute, Mark all read                       | `archive`, `unarchive`, `keep`, `keep_off`, `notifications_off`, `notifications`, `done_all` |
| Read and unread actions                                                        | `mark_chat_read`, `mark_chat_unread`                                                         |
| Inbox, Unread, Archived, Muted filters                                         | `inbox`, `mail`, `archive`, `notifications_off`                                              |
| Compact draft attachment count, Rename/Edit, Delete, Pager/Disclosure chevrons | `folder_open`, `edit`, `delete`, `chevron_left`, `chevron_right`, `expand_more`              |
| In-preview Find previous and next match                                        | `keyboard_arrow_up`, `keyboard_arrow_down`                                                   |
| Draft, New Project, closed/open Project                                        | `edit_note`, `create_new_folder`, `folder`, `folder_open`                                    |
| Artifact actions, Copy, Share, Fork                                            | `more_vert`, `content_copy`, `share`, `fork_right`                                           |
| Completed and incomplete Markdown tasks                                        | `check_box`, `check_box_outline_blank`                                                       |
| Show and hide passwords in Cloud Browser input                                 | `visibility`, `visibility_off`                                                               |
| Stop, Stopped, Follow-up, Selected choice                                      | `stop_circle`, `stop`, `lightbulb`, `check`                                                  |
| Queued, Replying, Completed, Rejected send or failed reply                     | `schedule`, `manufacturing`, `check_circle`, `error`                                         |
| Enter or exit fullscreen in a viewer or full-code panel                        | `fullscreen`, `fullscreen_exit`                                                              |
| Open externally, Play, Pause, Mute/Unmute, Chat link, Voice input              | `open_in_new`, `play_arrow`, `pause`, `volume_up`, `volume_off`, `chat`, `mic`               |
| Document, Website, Presentation, Video, Audio, Archive, SQLite database artifacts | `description`, `language`, `slideshow`, `videocam`, `audio_file`, `folder_zip`, `database`   |
| SQLite table, view, unsupported virtual table, table schema                    | `table_chart`, `visibility`, `block`, `info`                                                 |
| Workflow, Connector, Computer, Artifact                                        | `account_tree`, `extension`, `computer`, `description`                                       |
| Shared computer, Cloud Computers                                               | `group`, `cloud`                                                                             |
| Workflow catalog triggers (schedule/calendar, chat, Gmail, other events)       | `event`, `chat_bubble`, `mail`, `bolt`                                                       |
| For You, Send to existing chat, Acknowledge expiring credits                   | `volunteer_activism`, `chat_bubble`, `check_circle`                                          |
| Already done, Unplanned, Later, Fewer similar, Dismiss (For You feedback)      | `check_circle`, `block`, `schedule`, `thumb_down`, `close`                                   |
| Good response, Bad response                                                   | `thumb_up`, `thumb_down`                                                                    |
| Mode, Palette, Language, Time zone                                             | `brightness_6`, `palette`, `translate`, `schedule`                                           |
| Credits, Credit usage, Model, Accounts, Security, Sign out                     | `paid`, `history`, `memory`, `account_circle`, `verified_user`, `logout`                     |
| Built-in tools, Proactive, Morning Brief                                       | `home_repair_service`, `auto_awesome`, `wb_twilight`                                         |
| What’s new, Offers, System updates                                             | `newspaper`, `sell`, `notifications`                                                         |
| Web search, Web extraction, Company and contacts                               | `search`, `description`, `contacts`                                                          |
| Website traffic, Keywords and rankings, Ad creatives                           | `monitoring`, `format_list_numbered`, `campaign`                                             |
| Creators and partners, Social media, Product research                          | `handshake`, `share`, `shopping_bag`                                                         |
| Financial data, Places and weather, Image generation, Other data tools         | `bar_chart`, `location_on`, `add_photo_alternate`, `build`                                   |
| Update status or loop trigger, Download                                        | `update`, `download`                                                                         |
| Developer options, View run logs / Model usage, Open source licenses           | `code`, `monitoring`, `description`                                                          |

### Launcher icon

Use the Okou mark in `#FFA500` on `#FAF5F3` within a standard `108 × 108dp`
adaptive icon (`54 × 53.8dp` mark centered inside the `66 × 66dp` safe zone),
with a dedicated monochrome layer on Android 13+. Let the launcher own masks
and icon motion; verify circle, squircle, rounded square, square, and themed
monochrome rendering.
