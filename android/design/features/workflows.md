# Workflows and automation

## Catalog and detail

Host the workflow catalog inside the `Workflows` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
name, purpose, or command),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Expose scope filtering (`All`, `Only me`, `Workspace shared`) in the trailing
`filter_list` [secondary-filter menu](../shared/components.md#search-bars-and-filters).

- **Grouping:** In `All` scope (blank or searching), split matching workflows
  into two groups—`Only me` above `Workspace shared`—omitting empty
  groups. Each workflow is its own card, the connector catalog's
  ([Catalog cards](connectors.md#catalog-cards)): `8dp` apart, `44dp` logo tile,
  name, supporting lines, `16dp` chevron; skeletons are the same card. Show purpose, visibility, and trigger per row (specific trigger icon
  for single triggers such as calendar or mail; generic workflow icon for
  manual/mixed triggers, listing mixed types in the supporting line). A row's
  status follows iOS `ComputerStatus`: a `6dp` dot `6dp` before a `bodySmall`
  `OnSurfaceVariant` label that names the state, the dot in status green
  (`LocalOkouColors.success`) for enabled automations and `quietMark` while
  paused. `Needs connection` is the shared attention label (`OkouAttentionLabel`:
  a `warning` glyph before words in the text colour), as iOS marks "Reconnect required". Amber is never a status colour; it stays for a primary commit.
- **Fixed header & `New`:** Place a `>= 48dp` header row at the top of the
  `Workflows` body (`Only me`, `Workspace shared`, or `Workflows` while
  loading) with a trailing `+ New` `TextButton` whose words end at the `16dp` page edge
  that stays fixed across loading, empty, failure, and content states (disabled
  during cold start until ready). On zero keyword matches, replace header and
  rows with the search empty state + clear-query action, restoring `New` when
  cleared.
- **Detail layout:** Tapping any workflow row opens workflow detail directly
  (full screen on phone, detail pane on wide screens; [250ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
  for direct entries, `Use in chat`, and editor transitions). Show name in iOS
  Title 3 (`okouTitle3`, semibold, the page's subject as iOS titles a
  computer's detail), purpose in `bodyLarge` `OnSurfaceVariant`, read-only
  command badge (`OnSurface` on the neutral `SurfaceContainerHigh` fill, small
  `8dp` shape, `bodySmall`, `4 × 8dp` padding per
  [color exceptions](../shared/foundations.md#color-exceptions)), and sharing
  scope above pinned equal `PrimaryTabRow` tabs (`Instructions` rendered as
  text, and `Automations`, each preserving scroll position with
  [150ms tab body fade](../shared/motion.md#in-place-transitions)). The tab
  row keeps Material's tabs, drawn in ink: selected label and indicator
  `OnSurface`, unselected labels `OnSurfaceVariant` (never amber, which is kept
  for a commit). Section headings inside a tab (`Instructions`, `Automations`)
  use the iOS section header: `titleSmall` (14sp medium) `OnSurface`, with
  their outlined action at the trailing edge.
- **`Use in chat`:** Pinned filled bottom `Button` inserting an editable
  command into the new-chat draft (never auto-sending; surviving rotation while
  in flight, cancelling if leaving the workflow, restoring the prior tab on
  return).

## Workflow editor

`New` starts a chat where the user describes repeated work and confirms saving
a private workflow. Editable workflows expose metadata editing (keeping display
name separate from command): verbatim display name (`<= 256` chars), optional
purpose (`<= 1,024` chars), and optional raw-text instructions in a multiline
`OutlinedTextField` (including Markdown image syntax). Follow
[shared editing and discard rules](../shared/state-and-feedback.md#editing-and-saving),
showing field errors on blur or keyboard confirm and keeping `Save` disabled
while invalid.

## Automations

List the signed-in member's own automations under `Your automations` (any member
who can run a workflow, including shared ones, can create personal ones;
system-managed ones stay read-only). Interface copy says "automation", never
"rule". They stand in one card with `16dp`-inset hairlines between them.

A chat's own `Automations` page is a grouped page: `GroupedBackground` through
the top bar, white cards, no line under the bar.

- **Row layout:** `16dp` sideways and `12dp` vertical padding; event heading (`titleMedium`),
  wrapping watched source and matching conditions, live status (`Enabled` /
  `Paused` / `Needs connection`, with the catalog row's status dot colours),
  optional recovery guidance on its own line, and wrapping outlined actions
  (`8dp` gaps). Wrap long names, IDs, and patterns in full.
  - _Schedules:_ Frequency, local time, and zone label (e.g. `Shanghai (UTC+8)`),
    plus server-confirmed next run once enabled.
  - _Chat run finished:_ Full watched chat ID, matching run outcomes
    (completed/failed/canceled by default), and optional output pattern
    (distinct from rule enabled/paused status).
  - _Google Forms / Notion:_ Form title or Notion parent page / data source /
    watched page title (labeling page vs. data source separately; falling back
    to full ID when blank; appending IDs whenever distinct sources with the
    same label share a trimmed title).
  - _Gmail / GitHub / Calendar:_ Thread/label/message filters, repositories and
    filters, or calendar IDs.
  - _Webhook received:_ Full automation ID (keeping webhook URL and signing secrets
    private).
- **Creation & connections:** New rules start paused; after saving/closing an
  editor, scroll to and focus the saved rule. Gmail rules require non-empty
  `Subject contains`; Calendar rules require a trimmed Calendar ID. Both
  require a healthy connection before saving—keeping `View connections` beside
  `Save` (returning from Connectors with edits intact, the `Connect … to save`
  status in warning orange) and showing `Needs connection` + `View
connections` on existing rules while keeping already enabled rules
  pauseable. The editor's heading uses the same Title 3 as the detail. Unknown creation results show
  `Couldn’t confirm creation. Close the editor and check your automations
before trying again.` inside the editor.

## Schedule editor

On the Add/Edit Automation page, choosing `Schedule` presents frequency
(`Weekdays`, `Daily`, `Weekly`, `Monthly`), optional weekday or day-of-month
picker (`16dp` field gaps, animated height change), a Material 3 time picker
(`OkouTimePickerDialog`: the dial, or typed fields in a narrow or short window and
at large text; ink selection, 12/24-hour from the system), and
shared [time zone picker](settings.md#time-zone) (preserving numeric clock time
when changing zones; server scheduling owns DST and next run).

| Frequency            | Controls                                                                                                                                  | Validation & semantics                                                                          |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `Weekly`             | Wrapping multi-select `FilterChip` group (`Run days`, Mon–Sun, `4dp` row gaps, leading `check` when selected, full weekday TalkBack).     | Starts empty; requires `>= 1` day; canonicalized Mon–Sun regardless of tap order.               |
| `Monthly`            | Read-only outlined single-select `Day of month` (`1–31` scrollable menu) with fixed supporting text `Runs only in months with this date.` | Starts empty; choose one day (`31` skips shorter months; `29` runs in leap years for February). |
| `Weekdays` / `Daily` | Frequency, time, and time zone only.                                                                                                      | No extra date selector.                                                                         |

Retain hidden frequency-specific edits while switching frequencies, comparing
only canonical submitted values of the active frequency for `Save` eligibility.
Preserve unsupported custom cron expressions read-only without opening the
preset editor.

## Action bars

`Use in chat` on the detail and `Cancel` / `Save` in the editor stand at the
trailing edge at their natural width, `8dp` apart and `8dp` from the bar's top
and bottom, with no line above them.

## Verification

- Verify `Only me` above `Workspace shared` grouping, fixed `New` slot across
  loading/empty/search states, command badge contrast, and `Use in chat`
  handoff + return.
- Verify all automation source displays (including duplicate-title Notion/Form
  disambiguation, webhook IDs, and Gmail/Calendar `View connections` round-trip).
- Verify weekly chip wrapping, monthly `1–31` selection, canonical dirty-state
  checking, custom expression preservation, and `320dp` / `200%` font layout.
- Verify no amber outside `Use in chat` and `Save`: ink tabs, green / orange /
  quiet status dots that always carry a label, in light and dark themes.
