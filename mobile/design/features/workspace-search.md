# Workspace search

Workspace search opens from the `search` button in the
[Inbox bottom bar](inbox.md#bottom-bar) on `All` with the search field focused,
the keyboard open, and placeholder `Search`. Both Android and iOS share the core
search categories (`All`, `Chats`, `Messages`, `Workflows`, `Artifacts`), plain
uncarded result lists with hairlines, blank `Recent chats` and `Search messages`
prompts, grouped message matches (`N matches`), `Searching messages…`, and empty
`No results` copy—while using platform-appropriate container chrome and tool
directory scope.

## Home-to-Search transition

- **Android:** Opens in place over the `720dp`-capped Inbox header, expanding as
  a Material search bar: Back takes the header's leading `48dp` slot, the
  [search field](../shared/components.md#search-bars-and-filters) grows across
  the header, and Clear sits inside the input when text is present. The Inbox
  header and Workspace Search share one header row at the top of the list pane
  and morph over `250ms` using [shared motion curves](../shared/motion.md):

  | Region                 | Motion at `1×`                                                                                                                                                                                                                   |
  | ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
  | Search field           | Keep leading edge, top, and height fixed; grow the trailing edge from Home width to a `16dp` end inset (`250ms` Standard) while its `FloatingControl` fill fades in with the growth. Field content shows only in Search.         |
  | Leading control        | Fade in Back in the leading `48dp` slot (`150ms` Decelerating after `60ms`); on return fade it out (`90ms` Accelerating).                                                                                                        |
  | Header controls        | The workspace switcher and list menu fade out (`90ms` Accelerating); on return they fade in (`150ms` Decelerating after `100ms`).                                                                                                |
  | List and search bodies | Fade out outgoing body (`90ms` Accelerating); fade in incoming body (`160ms` Decelerating after `90ms`) while panes stay steady through IME motion.                                                                              |

  Retain outgoing query and category visually during exit while disabling
  outgoing input, accessibility, and feedback immediately. Clip motion to the
  start pane in two-pane layouts, mirror in RTL, reverse smoothly on
  interruption, and settle immediately at reduced motion. On phone return from a
  search destination, restore Search directly without replaying the Home morph.
- **iOS:** Presents as a native large-detent modal sheet with a visible drag
  indicator, fixed search field (`Search`), trailing circular Liquid Glass close
  button (no separate inline clear button), and a hard top scroll edge so
  results terminate cleanly beneath the search header.

## Omnibox categories and filters

Opening from Home starts on `All` with input focus and the keyboard open. The
placeholder is `Search` in every category. Results use the plain uncarded search
list ([search results](../shared/components.md#list-rows-and-segmented-lists)):
rows on the page with a hairline between them, no cards.

### Platform differences (Omnibox categories and filters)

- **Android:**
  - Unified 7-category omnibox: place the seven fixed `FilterChip` categories in
    order (`All`, `Chats`, `Messages`, `Workflows`, `Artifacts`, `Connectors`,
    `Computers`) immediately below the search pill. Never add, remove, or resize
    a chip while typing; result counts belong to the section headings.
  - Clearing text keeps the active category, secondary filter, and input focus.
  - On `Artifacts`, `Workflows`, `Connectors`, and `Computers`, include the
    shared trailing `list-filter`
    [secondary-filter button](../shared/components.md#search-bars-and-filters)
    opening that category's anchored filter menu. The strip and the button both
    end on the page's `16dp` edge.
  - Selecting `Messages` with a blank query focuses the field and opens the IME
    over `Search messages` and `Find a message by any word in it.` Selecting any
    other category, opening a filter menu, or scrolling results clears input
    focus and dismisses the IME.
  - Switching categories runs the
    [150ms in-place category fade](../shared/motion.md#in-place-transitions) on
    the results viewport while keeping input and chips steady.
- **iOS:**
  - 5-category chip rail aligned on the search field and row leading edge:
    `All`, `Chats`, `Messages`, `Workflows`, `Artifacts` (Connectors and
    Computers live in
    [Settings](settings.md#platform-differences-settings-layout) rather than
    inside Search; no secondary `list-filter` button).

## Blank search

Before a query is entered:

- `All` and `Chats` show local `Recent chats` without querying messages or
  artifacts.
- `Messages` shows the centered empty state `Search messages` (`messages-square`)
  over `Find a message by any word in it.`.
- **Android:** Blank `All` and `Chats` stay strictly local (no remote requests)
  and `Recent chats` lists up to eight recently opened authorized unarchived
  chats (falling back to recent chats) with nothing above them; the category
  chips are the way into the `Workflows`, `Artifacts`, `Connectors`, and
  `Computers` directories/catalogs.
- **iOS:** Opening Search preloads workspace workflows in the background while
  blank `All` and `Chats` render local `Recent chats` respecting the Sidebar's
  active filter context (`Archived` / `Unread`). Blank `Workflows` lists all
  workspace workflows (`Loading workflows…` while loading, or an inline retry
  row on error). Blank `Artifacts` shows `Search artifacts` (`layers` icon) over
  `Find a file, site or deck by its name.` because artifact search is
  server-backed.

## Search results and domain sync

Both platforms search local chat titles (`Chats`) and remote authorized messages
(`Messages`, grouped as one row per chat showing title, highlighted excerpt,
date, and `N matches` when multiple), workflows (`Workflows`), and artifacts
(`Artifacts`, opening the in-app preview).

- **Loading:** Show `Searching messages…` while message results load (plus
  `Searching…` on Android for other domains after `250ms`, and `Searching
  artifacts…` / `Loading workflows…` on iOS in their dedicated tabs).
- **Empty:** One centered empty state with the `search` glyph: `No results` over
  `Recent messages may take time to appear in search.` (`All`, `Messages`) or
  `Try another search.` (`Chats`, and `Workflows`/`Artifacts` on iOS).

### Platform differences (Search results and domain sync)

- **Android:**
  - **Counts and `Top match`:** After a query commits, display each section's
    resolved result count after its heading in muted `labelMedium` (omitting
    counts while pending, failed, or unavailable; paged artifact counts with
    more pages show `N+` with lower-bound TalkBack wording). For Workflows,
    Connectors, and Computers, count each matching item once, including promoted
    results and those beyond the preview so `All` and the full directory agree.
    Only show and announce the total on an existing group heading in `All`;
    empty groups and groups with every match in `Top match` have no heading.
    When results are partial, keep available hits and omit that domain's total;
    a confirmed zero contributes to the empty state.
  - **`All` layout:** Lead with up to two `Top match` rows for exact or prefix
    workflow names/commands, connector service names, or computer display names
    (exact first, personal workflows favored on ties, each promoted item shown
    once with its domain label). Below `Top match`, show up to two hits per
    non-empty group across `Chats`, `Messages`, `Workflows`, `Artifacts`,
    `Connectors`, and `Computers` with a trailing `View all` `TextButton`
    switching to that category. Android hosts appear in `Computers` with the
    same phone icon as the directory; a promoted phone shows the `Android` label
    and opens its device detail.
  - **Connectors, IME composition, and sync stability:** In Connectors, if a
    required source fails without cached data and no rows match, show the load
    failure; keep a previously confirmed empty result on refresh failure when
    all required data remains available. During IME composition, keep committed
    results in place and defer new matches (deferring first arrivals without
    showing a false empty state). If a refresh withdraws a workflow, computer,
    connector, or matching account, update rows, count, and TalkBack description
    together; a partial connector denial keeps remaining hits visible without a
    total.
  - **Domain rows and actions:**

    | Domain    | Row presentation & action (Android)                                                                                                                                                                                              | Data behavior                                                                                                                                                                                                                                |
    | --------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | Chat      | Chat glyph, title, then Project/archive state; opens conversation                                                                                                                                                                | Searches synchronized local titles; continues during list sync and notes local coverage if sync fails.                                                                                                                                       |
    | Message   | One row per chat: chat glyph, title, the first match's highlighted excerpt, then its date and `N matches` when there are several                                                                                                 | Remote authorized query; opening jumps to the exact block and expands only its collapsed turn.                                                                                                                                               |
    | Workflow  | Name + purpose; opens [workflow detail](workflows.md#catalog-and-detail) directly                                                                                                                                                | Shows personal workflows before shared ones. Accessible shared rows stay in the full catalog even when a private command takes precedence in chat.                                                                                           |
    | Artifact  | The glyph of its kind, name + type; opens [artifact preview](artifacts.md)                                                                                                                                                       | Queries first page in `All`. The full paginated `Artifacts` directory supports [Favorites and type filters](artifacts.md#favorites-and-deletion).                                                                                            |
    | Connector | Service name + account status, description, or custom protocol · target; opens [service detail](connectors.md#service-detail-and-accounts) (and [custom connector detail](custom-connectors.md#catalog-and-detail-presentation)) | Matches connected built-in and user-managed custom services (including saved account names/identities and custom endpoints/prefixes, excluding integration-managed connectors) above discovery matches; `Connectors` tab hosts full catalog. |
    | Computer  | Computer name + ownership/access summary; opens [computer detail](computers.md#computer-detail)                                                                                                                                  | Matches owned and shared computer display names and connection names locally from the workspace remote-device directory; `Computers` tab hosts Cloud Computers concurrency and full device management.                                       |

  - **Assistant message excerpts:** Use readable text even when only hidden
    content matches. Show the title and picker labels for an inline
    [Options card](conversation-cards.md#options-preview-and-confirmation)
    without assuming a selection. Use the saved title and step text for a
    [workflow recap](conversation-cards.md#workflow-recaps). For a closed
    Mermaid diagram, show `Mermaid` or nearby prose. Keep card JSON, IDs, option
    previews, and diagram source out of excerpts. For a closed
    [HTML preview](conversation-content.md), use the same visible text as Copy
    reply and Find messages (a textless preview can use nearby prose); regular
    HTML examples, interrupted fences, disabled previews, and rejected documents
    stay searchable as code. Highlight only the visible occurrence, preferring a
    later readable match over a hidden one; a hidden-only hit opens the matching
    message without emphasizing unrelated text.
  - **Cross-tab consistency & partial failures:** When the unfiltered
    `Artifacts` tab refreshes the same keyword, update `All` artifact hits and
    counts accordingly; an artifact catalog denial withdraws artifact hits
    across `All`, `Artifacts`, and Conversation Resources immediately while
    keeping other domains visible. In `All`, partial failures keep available
    groups and report `Some search results are temporarily unavailable.` once on
    terminal partial failure.
  - **Loading & empty controls:** After `250ms`, one loading row stands where
    results are still expected (`Searching messages…` in `Messages`, adding its
    heading when empty, or `Searching…` at the end of the list) matching result
    row geometry so nothing shifts sideways. `Chats` and `Messages` add a tonal
    `Search all types` button under `No results` (preserving the query and
    selecting `All`, with focus for keyboard navigation).
- **iOS:**
  - **`All` layout:** Renders matching sections (`Chats`, `Messages`,
    `Workflows`, `Artifacts`) directly with scrolling section headers—without
    `Top match` promotion, heading result counts, `View all` buttons, or
    `Search all types`.
  - **Assistant message excerpts:** Sanitizes inline Options cards and workflow
    recaps in assistant message search excerpts (hiding card JSON, IDs, option
    previews, and diagram source, and mapping highlights to visible fields only;
    standalone closed Mermaid and HTML preview excerpt sanitization remain
    Android-only).
  - **Emoji match highlighting:** Because color emoji ignore bold emphasis,
    matched emoji graphemes in message snippets receive a subtle `brand-subtle`
    background tint while leaving unmatched text and emoji unchanged.
  - **Row actions & errors:**
    - Tapping a **Workflow** (`workflow` icon, title + one-line description)
      dismisses search, opens a new chat, and prefills `/<name> ` in the draft
      (rather than opening a separate workflow detail page).
    - Tapping a **Message** opens its conversation at its reading position
      (falling back to `New Chat` if the chat title is absent locally). While a
      chat or message result opens, a small spinner takes its trailing edge and
      other result taps disable until it settles; if opening fails, an inline
      message reads `This chat is no longer available. Refresh and try again.`.
    - Tapping an **Artifact** (`globe`, `presentation`, `image`, or format
      glyph) opens the in-app artifact preview (falling back to the web
      Artifacts page if an address cannot be parsed locally).
    - Underlying chat list read failures show an inline error row with
      `Reload chats`.

## Navigation and return

- **Android (Phone):** Selecting any hit pushes full screen. Back restores the
  omnibox hub with query, category, secondary filter, scroll position, and, for
  keyboard navigation, originating row focus. System Back closes IME first. From
  a category, system and toolbar Back return to `All` with the query kept
  (keyboard focus on the `All` chip); from `All` they leave Search. Only
  keyboard navigation focuses the search circle in the Inbox bottom bar on exit.
- **Android (Wide two-pane windows):** Selecting a chat/message opens it in the
  detail pane; selecting a workflow, connector, computer, or artifact keeps the
  omnibox hub in the start pane and displays the detail/preview in the right
  pane (with full-window expand/collapse for previews). Guard category switches
  or hub exit with discard confirmation if an inline workflow editor, connector
  permissions draft, or custom connector editor is dirty. System Back from a
  selected tool/artifact closes its detail and restores keyboard focus to the
  row. Contextual tool/artifact chains preserve nested return origins (e.g.,
  returning from a source chat restores the artifact preview).
- **iOS:** Selecting a chat, message, or workflow dismisses the Search sheet and
  navigates directly to the conversation or new-chat draft; selecting an
  artifact presents the artifact preview over the sheet. Closing via the
  trailing Liquid Glass close button or sheet swipe-down returns to the Sidebar.

## Verification

- Verify the bottom-bar `search` button opens Search on `All` with the field
  focused, the keyboard open, and placeholder `Search`; verify blank `All` and
  `Chats` show `Recent chats`, blank `Messages` shows `Search messages` /
  `Find a message by any word in it.`, message hits group with `N matches`,
  loading shows `Searching messages…`, and empty results show `No results` with
  the matching description.
- On Android: verify the `250ms` in-place header morph (and return reverse),
  predictive Back, RTL mirroring, and reduced motion; verify keyboard focus
  returning to the bottom-bar search circle on exit; verify one Back from a
  category lands on `All` and the next on Home; verify chip bounds stay stable
  when heading counts arrive; verify `Top match` ranking, heading counts (`N+`),
  `View all`, `Search all types`, partial-failure notices, artifact denial
  propagation, cross-tab consistency with tool directories, sanitized excerpts
  for Options cards / workflow recaps / Mermaid / closed HTML previews (with
  previews on and off), exact message jump, and wide two-pane hub persistence
  with dirty-editor discard guards at `200%` font scale.
- On iOS: verify large-detent modal sheet presentation with a hard top
  scroll edge and trailing circular Liquid Glass close button, 5-category chip
  rail, blank `Workflows` listing (`Loading workflows…`) and blank `Artifacts`
  empty state (`Search artifacts` / `Find a file, site or deck by its name.`),
  emoji match background tinting, Workflow tap inserting `/name ` into a new
  chat draft, unavailable chat error (`This chat is no longer available. Refresh
  and try again.`), `New Chat` fallback title, and `Reload chats` error row.
