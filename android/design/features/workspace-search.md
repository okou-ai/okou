# Workspace search

Workspace search is the unified omnibox hub for workspace search and tool
browsing across `All`, `Chats`, `Messages`, `Artifacts`, `Workflows`,
`Connectors`, and `Computers`. It shares the `720dp`-capped toolbar frame and
[search bar](../shared/components.md#search-bars-and-filters) with Home,
placing Back in the workspace avatar's leading slot and Clear inside the input
when text is present.

## Home-to-Search transition

Home and Workspace Search share one toolbar at the top of the list pane and
morph over `250ms` using [shared motion curves](../shared/motion.md):

| Region                 | Motion at `1×`                                                                                                                                     |
| ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| Search field           | Keep leading edge, top, and height fixed; animate trailing edge between Home width and `16dp` end inset (`250ms` Standard).                        |
| Leading control        | Fade out workspace avatar or Back (`90ms` Accelerating); fade in replacement in the same `48dp` slot (`150ms` Decelerating after `60ms`).          |
| Home actions           | Fade out (`90ms` Accelerating); on return fade in (`150ms` Decelerating after `100ms`).                                                            |
| List and search bodies | Fade out outgoing body (`90ms` Accelerating); fade in incoming body (`160ms` Decelerating after `90ms`) while panes stay steady through IME motion. |

Retain outgoing query and category visually during exit while disabling
outgoing input, accessibility, and feedback immediately. Clip motion to the
start pane in two-pane layouts, mirror in RTL, reverse smoothly on
interruption, and settle immediately at reduced motion. On phone return from a
search destination, restore Search directly without replaying the Home morph.

## Omnibox categories and filters

Opening from Home starts on `All` with input focus and the keyboard open.
Update the placeholder to match the active category (`Search workspace`,
`Search chats`, `Search messages`, `Search artifacts`, `Search workflows`,
`Search connectors`, `Search computers`). Clearing text keeps the active category, secondary
filter, and input focus.

- Place the seven fixed `FilterChip` categories (`All`, `Chats`, `Messages`,
  `Artifacts`, `Workflows`, `Connectors`, `Computers`) immediately below the search pill,
  never adding or removing chips while typing.
- On `Artifacts`, `Workflows`, `Connectors`, and `Computers`, include the shared trailing
  `filter_list` [secondary-filter button](../shared/components.md#search-bars-and-filters)
  opening that category's anchored filter menu.
- Selecting `Messages` with a blank query focuses the field and opens the IME
  with `Enter a keyword to search`. Selecting any other category, opening a
  filter menu, or scrolling results clears input focus and dismisses the IME.
- Switching categories runs the
  [150ms in-place category fade](../shared/motion.md#in-place-transitions) on
  the results viewport while keeping input and chips steady.
- Results and loading skeletons use
  [segmented list rows](../shared/components.md#list-rows-and-segmented-lists).

## Blank directory entries

Before a query is entered, `All` and `Chats` stay strictly local (no remote
requests) and show up to eight recently opened authorized unarchived chats
(falling back to recent chats).

In blank `All`, place four equal-width Material 3 cards—`Workflows`,
`Connectors`, `Artifacts`, and `Computers`—in a `2 × 2` grid above recents
(`16dp` outer horizontal inset, `8dp` below the filter strip, `8dp` horizontal
and vertical gaps between cards, `16dp` corners, `SurfaceContainerLow` surface).
Center the icon tile, title and subtitle horizontally within each card.
Stack the `28dp` `SecondaryContainer` / `OnSecondaryContainer` tile with its
`20dp` glyph above a single-line `labelLarge` title and a single-line
`bodySmall` `OnSurfaceVariant` subtitle.

- Use the workspace's already cached workflow count, connected service count,
  and linked computer count when available (including confirmed zero) without
  issuing fresh reads; otherwise show localized `Yours & shared`, `Apps & MCP`,
  and `Cloud & devices`. `Artifacts` always shows `Files & sites`.
- If inset content width drops below `19em` or a localized title does not fit
  cleanly in a card, switch to four shared segmented directory rows with
  wrapping text and trailing chevrons.
- Activating a card switches to that category (obeying the same IME dismissal
  and unsaved-editor guards as chips); keyboard Back to blank `All` restores
  focus to that entry. Hide cards as soon as a non-blank query commits or
  another category is selected.

## Search results and domain sync

After a query commits, display resolved result counts on each category chip
(omitting counts while pending, failed, or unavailable; paged artifact counts
with more pages show `N+` with lower-bound TalkBack wording).

- **`All` layout:** Lead with up to two `Top match` rows for exact or prefix
  workflow names/commands, connector service names, or computer display names
  (exact first, personal workflows favored on ties, each promoted item shown
  once with its domain label). Below `Top match`, show up to two hits per
  non-empty group across `Chats`, `Messages`, `Workflows`, `Artifacts`,
  `Connectors`, and `Computers` with a trailing `View all` `TextButton`
  switching to that category.
- Android hosts appear in `Computers` with the same phone icon as the directory.
  A promoted phone shows the `Android` label and opens its device detail.

| Domain    | Row presentation & action                                         | Data behavior                                                                                                                               |
| --------- | ----------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Chat      | Title with Project/archive state; opens conversation              | Searches synchronized local titles; continues during list sync and notes local coverage if sync fails.                                      |
| Message   | Chat title + highlighted matching excerpt or image description    | Remote authorized query; opening jumps to the exact block and expands only its collapsed turn.                                              |
| Workflow  | Name + purpose; opens [workflow detail](workflows.md#catalog-and-detail) directly | Show personal workflows before shared ones. Keep accessible shared rows in the full catalog even when a private command takes precedence in chat.                   |
| Artifact  | Name + type, opens [artifact preview](artifacts.md)   | Queries first page in `All`. The full paginated `Artifacts` directory supports [Favorites and type filters](artifacts.md#favorites-and-deletion). |
| Connector | Service name + account status, description, or custom protocol · target; opens [service detail](connectors.md#service-detail-and-accounts) (and [custom connector detail](custom-connectors.md#catalog-and-detail-presentation)) | Matches connected built-in and user-managed custom services (including saved account names/identities and custom endpoints/prefixes, excluding integration-managed connectors) above discovery matches; `Connectors` tab hosts full catalog. |
| Computer  | Computer name + ownership/access summary; opens [computer detail](computers.md#computer-detail) | Matches owned and shared computer display names and connection names locally from the workspace remote-device directory; `Computers` tab hosts Cloud Computers concurrency and full device management. |

- **Assistant message excerpts** use readable text even when only hidden
  content matches. Show the title and picker labels for an inline
  [Options card](conversation-cards.md#options-preview-and-confirmation)
  without assuming a selection. Use the saved title and step text for a
  [workflow recap](conversation-cards.md#workflow-recaps). For a closed
  Mermaid diagram, show `Mermaid` or nearby prose. Keep card JSON, IDs,
  option previews and diagram source out of excerpts.
  For a closed [HTML preview](conversation-content.md), use the same visible
  text as Copy reply and Find messages. A textless preview can use nearby
  prose. Regular HTML examples, interrupted fences, disabled previews and
  rejected documents stay searchable as code.
  Highlight only the visible occurrence, preferring a later readable match
  over a hidden one. A hidden-only hit opens the matching message without
  emphasizing unrelated text.
- **Cross-tab consistency & partial failures:** When the unfiltered `Artifacts`
  tab refreshes the same keyword, update `All` artifact hits and counts
  accordingly; an artifact catalog denial withdraws artifact hits across `All`,
  `Artifacts`, and Conversation Resources immediately while keeping other
  domains visible. In `All`, partial failures keep available groups, show the
  `250ms` `Searching…` bar while remaining domains load, and report
  `Some search results are temporarily unavailable.` once on terminal partial
  failure. Single empty `Chats` or `Messages` results offer `Search all types`
  (preserving the query and selecting `All`, with focus for keyboard navigation).

## Navigation and return

- **Phone:** Selecting any hit pushes full screen. Back restores the omnibox
  hub with query, category, secondary filter, scroll position and, for keyboard
  navigation, originating row focus. System Back closes IME first. Toolbar Back
  exits directly to Home. Only keyboard navigation focuses the Home search
  button on exit.
- **Wide two-pane windows:** Selecting a chat/message opens it in the detail
  pane; selecting a workflow, connector, computer, or artifact keeps the omnibox
  hub in the start pane and displays the detail/preview in the right pane (with
  full-window expand/collapse for previews). Guard category switches or hub
  exit with discard confirmation if an inline workflow editor, connector
  permissions draft, or custom connector editor is dirty.
  System Back from a selected tool/artifact closes its detail and restores
  keyboard focus to the row. Contextual tool/artifact chains preserve nested return origins
  (e.g., returning from a source chat restores the artifact preview).

## Verification

- Verify Home ↔ Search toolbar morph, predictive Back cancellation/commit,
  RTL mirroring, and reduced motion.
- Verify blank `All` cards keep their contents centered and their bounds stable
  when counts appear. Check that narrow widths and large text still switch to
  start-aligned segmented rows when needed.
- Verify `Top match` ranking, chip counts (`N+`), partial-failure
  notices, and artifact catalog denial propagation across `All` and `Artifacts`.
- Search for a picker label, a workflow step, a diagram node and an HTML
  preview heading. Check the highlight and jump target when a word appears
  only in hidden content and when it also appears in visible text. Verify
  the same HTML result with previews turned off.
- Verify wide-pane hub persistence, dirty workflow and custom connector editor
  discard guards, and focus restoration across phones and two-pane layouts at
  `200%` font scale.
