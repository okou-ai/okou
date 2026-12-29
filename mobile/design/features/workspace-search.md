# Workspace search

## Home-to-Search transition

The [Inbox search button](inbox.md#bottom-bar) opens `All` with the field
focused and keyboard open. Keep the placeholder `Search` in every category.
Use the shared [search field, filters and iOS sheet](../shared/components.md#search-bars-and-filters)
and [result rows](../shared/components.md#list-rows-and-segmented-lists).

On Android, expand the field (`12dp` inner horizontal padding, `8dp` gap from
the `20dp` leading `search` icon to text) across the existing Inbox header.
Replace the workspace and menu controls with Back and the field while the list
fades into results. Keep the leading edge and pane steady through keyboard
changes. Reverse on exit (and smoothly shrink the field back toward the Inbox
header during predictive Back, fading in the workspace switcher and list menu
over live Home and cancelling cleanly if released early), retaining the outgoing
query visually while immediately removing its input and accessibility actions.
Returning from a result on a phone restores Search directly.

## Categories and filters

Keep the chip order and widths stable while typing and switching categories.
Use `All`, `Chats`, `Messages`, `Workflows` and `Artifacts` in that order.

- **Android** adds `Connectors` and `Computers`. The four tool and artifact
  directories have a trailing secondary filter. Clearing text keeps the
  category, filter and focus. Selecting blank `Messages` focuses the field.
  Selecting another category, opening a filter or scrolling results dismisses
  the keyboard. Fade the [results](../shared/motion.md#in-place-transitions)
  while the field and chips stay in place.
- **iOS** uses the five categories without a secondary filter. Reach Connectors
  and Computers from [Settings](settings.md#settings-layout).

## Blank search

- `All` and `Chats` show local `Recent chats` without searching messages or
  artifacts. On Android show up to eight recently opened, accessible,
  unarchived chats, falling back to recent chats. On iOS respect the active
  sidebar filter.
- `Messages` shows `Search messages` (`messages-square`) above
  `Find a message by any word in it.`
- Android directory categories open their full catalogs. On iOS, `Workflows`
  lists workspace workflows with `Loading workflows…` or inline retry.
  `Artifacts` shows `Search artifacts` (`layers`) above
  `Find a file, site or deck by its name.`

## Results

Search only content the user can access. Keep the last committed results
while the keyboard composes text. Remove withdrawn items immediately,
including unavailable accounts. Keep the result list, counts and screen
reader announcements consistent across `All` and individual categories.

### All and category results

On Android, start with up to two `Top match` entries for workflow names or
commands, connector service names and computer display names. Rank exact
matches before prefixes and prefer personal workflows on ties. Label each
with its category and show it only once. Then show up to two more hits per
nonempty section, in category order. `View all` opens that category.

Put the resolved total on the section heading, counting each item once
including promoted hits and those beyond the preview. Omit headings with no
remaining rows and totals for partial, unavailable, pending or failed groups.
Show `N+` and announce a lower bound when more artifact pages remain.

On iOS, show matching sections directly under scrolling headings. Omit
promotion, counts and shortcuts to other categories.

### Result destinations

- **Chats** match local titles. Include Project and archive state on Android.
  Open the conversation. On a list failure, identify local coverage on
  Android and offer `Reload chats` on iOS.
- **Messages** group matches by chat. Show the title, first highlighted
  excerpt (`labelLarge` Bold `700` on Android), date and `N matches` for
  multiple hits. On Android jump to the
  matching block, expanding only its turn. On iOS open at the reading
  position and use `New Chat` when a local title is missing.
- **Workflows** show name and purpose. On Android put personal workflows
  first and open [workflow detail](workflows.md#catalog-and-detail). Keep
  accessible shared workflows discoverable even when a personal command
  takes precedence. On iOS open a new chat with `/<name> ` in the draft.
- **Artifacts** show a type glyph, name and kind. Open the
  [preview](artifacts.md#preview-framing-and-containers). Android shows
  first-page hits in `All`. The full directory supports paging, type and
  [Favorites](artifacts.md#favorites-and-deletion). On iOS, use the web
  Artifacts page for an address the app cannot open.
- **Connectors** match connected services and accounts, including account
  names and identities, and user-managed custom endpoints and prefixes.
  Exclude integration-managed services. List connected matches before
  discovery. Show status, description or protocol and target. Open
  [service detail](connectors.md#service-detail-and-accounts) or
  [custom connector detail](custom-connectors.md#catalog-and-detail-presentation).
- **Computers** match owned and shared display or connection names. Show
  ownership or access and open [computer detail](computers.md#computer-detail).
  Use the phone icon for Android hosts and label promoted phones `Android`.

### Message excerpts

Show the text a reader would recognize. Use titles and choice labels for
[Options](conversation-approvals.md#options-preview-and-confirmation) without
implying a selection, and saved titles and steps for
[workflow recaps](conversation-cards.md#workflow-recaps). Omit hidden card
data, option previews and diagram source. For a diagram use `Mermaid` or nearby
prose. For a rendered [HTML preview](conversation-content.md#static-html-preview)
use the text available to Copy reply and Find messages, or surrounding prose.
Examples displayed as code remain searchable as code.

Highlight a visible match even if a hidden match occurs earlier. A hidden-only
match still opens the message without highlighting unrelated words. On iOS
give matched emoji a subtle brand tint so the emphasis remains visible.

## Loading, empty and partial results

Follow [on-demand queries](../shared/state-and-feedback.md#data-patterns).
With partial results, show progress after `250ms` (`Searching…`), resetting the
timer per query or category. Show `Searching messages…` where message results
will appear. Use `Searching artifacts…` or `Loading workflows…` in the
corresponding iOS tabs.

- Retain usable hits when another group fails. On Android show
  `Some search results are temporarily unavailable.` once for a lasting
  partial failure in `All`. If connector data is missing and no hits are
  known, show the failure. Preserve an established empty result when a
  refresh fails but all necessary data remains available.
- Refreshing unfiltered artifacts updates the same search in `All`. Losing
  artifact access removes affected hits across Search and conversation
  resources without hiding other groups.
- Once empty, show `search` and `No results` above
  `Recent messages may take time to appear in search.` in `All` and
  `Messages`. Use `Try another search.` for `Chats` and iOS workflow and
  artifact searches. Android `Chats` and `Messages` offer `Search all types`
  to select `All` with the same query.

## Navigation and return

- **Android** follows [Back and restoration](../shared/layout-and-navigation.md#back-and-restoration).
  On a phone, open a result full screen. System Back hides the keyboard first.
  From a category, Back returns to `All` with the query intact. From `All`,
  exit to Inbox. Restore keyboard focus to the result, `All` chip or Inbox
  search button as appropriate.
- In two panes keep Search beside the selected chat, tool or preview.
  Allow previews to expand and collapse. Back from a tool or artifact
  restores its row. Preserve nested destinations when returning from a source
  chat. Ask before discarding workflow, permission or custom connector edits
  on a category change or exit.
- **iOS** dismisses the sheet for chats, messages and workflows. While a
  chat opens, put a spinner on the chosen row and disable other taps.
  On failure show `This chat is no longer available. Refresh and try again.`
  Present artifact previews above Search. Closing Search returns to the sidebar.

## Verification

- Check initial focus, blank categories, clear and keyboard dismissal.
- Compare promoted items, grouped messages, paged counts and full results.
- Check readable excerpts and highlights for visible and hidden matches.
- Compare loading, empty and partial states. Withdrawn content disappears
  everywhere while unrelated results remain.
- Open each result type and return. Check keyboard focus, nested previews
  and unsaved edits in a wide window.
- Check the transition in RTL, with large text and reduced motion.
