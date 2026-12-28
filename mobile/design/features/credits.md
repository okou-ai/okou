# Credits

Model selection, model accounts, and subscription token usage live in
[Models](models.md). Settings layout lives in [Settings](settings.md).

**Platform status:** Android ships the read-only `Credit balance`, administrator
`Member balances`, and `Credit usage` Settings pages specified below. iOS does
not currently ship these Settings pages—iOS surfaces per-run credit usage inside
conversations (see
[conversation credit usage](conversation.md#credit-usage))
and routes workspace billing/balance inspection to Web via `Open Okou on web`
under Settings `Workspace`.

While a credit page is active in the foreground, settled thread usage refreshes
the visible balances or the selected usage tab with its current range and time
zone. Billing changes and reconnects also refresh the member directory for
administrators. Keep confirmed content visible while updating. Changes received
during a read trigger one follow-up for that resource. Leaving the page stops
reads that no longer have a visible consumer.

## Credit balance

Read-only child Settings page opened from the `Credit balance` row (`coins` icon)
in the Workspace Settings group (with no Web handoff, purchase actions, or
duplicate Credit usage row). Lead with `Okou credits in “<workspace>”`, then
display separate **Personal usage pack** and authorized administrator
**Workspace balance** Settings group cards (removing administrator cards on
confirmed access loss).

- **Balance cards & breakdown:** Each card opens with `headlineSmall` Medium
  tabular balance and `credits` unit, a proportional `8dp` segmented bar (`3dp`
  gaps, pill outer caps, omitted at zero balance) using the registered
  [12-color categorical palette](../shared/foundations.md#color-exceptions), and
  breakdown rows with `10dp` circular swatches and end-aligned tabular credits
  using [read-only detail cards](../shared/components.md#read-only-detail-cards)
  (showing zero only when confirmed). When values stack below their labels,
  align the start of each value and its loading placeholder with the label
  after the swatch and its `8dp` gap.
  - _Personal usage pack:_ Show `Purchased credits` and `Bonus credits` with the
    earliest expiration date beneath each category when active grants exist.
  - _Workspace balance (administrators):_ Reserve a line for the category
    description in each loading row. When values stack, place the amount
    below the description. Distinguish `Team plan`, `Pro plan`,
    `Free plan`, `Promotional`, and `Pay as you go` separately with their
    category descriptions (distinguishing current-plan vs. previous-plan
    leftover credits). When auto-recharge is enabled or paused after consecutive
    payment failures, show a read-only `Auto-recharge` status row beneath a
    divider (`On` with its configured recharge threshold and amount when
    present, or `Paused` in `Error` Medium when paused after consecutive payment
    failures).
- **Credit additions:** Whenever active credit grants exist, they follow the
  balance they belong to as their own `Credit additions` card, one row per
  grant. Each row displays the source label and added credits (`+amount`) on the
  primary line, issue date with expiration date (or `Never expires` for
  non-expiring top-ups) and `<remaining> left` on the secondary line (stacking
  cleanly under the shared read-only stacking rule), and an optional supporting
  note (`<amount> credits covered a previous overdraft.`) when an earlier
  overdraft was offset.
- **Cache & refresh:** Restore persisted personal usage-pack and administrator
  workspace balance snapshots immediately, refresh on open and foreground
  return, and show `Couldn’t refresh the balance. Showing the last loaded
  balance.` in a Snackbar only when cached page content remains visible on
  refresh failure.

## Member balances

In multi-member workspaces (more than one confirmed member), administrators see
a navigable `Member balances` row (`users` icon) in its own card after the
personal ones inside [Credit balance](#credit-balance).

- Tapping pushes a read-only `Member balances` child page showing one Settings
  group card per workspace member (including zero-balance members): `40dp`
  circular monogram avatar (using the registered
  [monogram typography](../shared/foundations.md#registered-typography-exceptions)
  and [categorical color palette](../shared/foundations.md#color-exceptions)),
  member name and email (omitting duplicate email), `headlineSmall` Medium
  tabular balance, proportional segmented bar with `Purchased · Bonus` summary
  (or `No active usage pack credits` at zero), and—when the member has active
  grants—a row-owned expandable `Credit additions` disclosure row (`chevron-down`
  that turns on the same spring as the rows open).
- Keep administrator member balances and the member directory strictly in the
  [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
  Confirmed loss of administrator access clears cached member balances, exits
  `Member balances` back to `Credit balance`, and hides administrator cards.

## Credit usage

Read-only sibling page opened from the `Credit usage` row (`history` icon)
directly below `Credit balance` in the Workspace group on Settings Overview.
Back previews and returns to Settings Overview.

- **Scope, tabs & filters:** Lead with `Credit usage in “<workspace>”`. For
  administrators, show a Material 3 `PrimaryTabRow` switching between `My usage`
  and `Team usage` (omitting tabs for non-administrators; confirmed loss of
  administrator access clears team snapshots and returns to `My usage`). The tab
  row has no band of its own on the grouped ground (transparent container) and
  draws its selected label and indicator in `OnSurface` (unselected
  `OnSurfaceVariant`). Below tabs, show the shared single-select `FilterChip`
  strip (`Today`, `Yesterday`, `Last 24 hours`, `Last 7 days`, `Billing
  period`), defaulting independently to `Today` on `My usage` and `Billing
  period` on `Team usage` and resetting on leaving Settings. Backed by the
  [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
  keyed by tab, range, and confirmed Settings time zone (`Couldn’t refresh credit
  usage. Showing the last loaded usage.` on refresh failure; clear refresh
  failure Snackbars on pause and show again only if a subsequent refresh fails).
- **Summary & kind legend:** Inside one Settings group card, lead with
  `headlineSmall` Medium tabular total credits, thread or member count, and a
  wrapping legend (stacking vertically under the shared read-only rule) of `8dp`
  swatches for the five usage categories (`Models`, `Images`, `Videos`,
  `Connectors`, `Other`) using the registered 12-color categorical palette.
- **Usage rows & automatic paging:**
  - _My usage:_ Separate rows by `1dp` dividers; each row shows a `40 × 40dp`
    `message-square` logo tile (`FieldFill`, corners `27%` of its size), thread
    title (`(untitled)` when unnamed, `Unavailable thread` in `OnSurfaceVariant`
    when non-navigable), localized date and tabular credits (stacking via the
    shared read-only rule), and a `6dp` full-pill relative-magnitude stacked
    kind bar on a `nested-fill` track. Load additional pages automatically near
    the scroll tail without pagination buttons (a small `OnSurfaceVariant`
    spinner while loading), showing `Couldn’t load more` at the tail after
    bounded failure. For the same range and time zone, keep the loaded rows
    visible until the whole loaded range refreshes. Keep the thread being read
    in place when newer records move it. If usage shrinks, stop at the new end.
    A failed refresh leaves the last confirmed range intact while access remains
    valid. Losing access clears the rows and closes any open thread breakdown.
  - _Team usage (administrators):_ One row per member showing a `40dp` circular
    monogram avatar, member name and email, tabular credits, and the same `6dp`
    relative-magnitude stacked kind bar. The member ID selects a stable color
    from the shared categorical palette using the same FNV-1a hash as custom
    connector monograms.
- **Breakdown detail panel:** Tapping any thread or member row opens the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  displaying a `Total credits` card, then one card of provider rows per category
  under the category's name and total, using the same formatting rules as
  [conversation credit usage](conversation.md#credit-usage).
  Navigable threads include an `Open chat` action that closes Settings into that
  chat (failing closed with feedback if the chat is no longer accessible).
  While open, the panel reflects updates to the selected thread or member from
  the current confirmed snapshot (including current member labels and the
  personal unavailable-thread aggregate), preserves the last confirmed data
  during loading or transient failures, and closes—clearing any `Open chat`
  action without reopening later—if a refresh removes that selection or changes
  scope or access.
- **Empty states:** Show `No usage in this billing period.` or `No usage in this
  time range.` with `Credits you spend in threads show up here.` (`Credits your
  team spends in threads show up here.` on `Team usage`), or `No active billing
  period.` with `Team usage appears once a billing period starts.` when `Team
  usage` has no active billing period. Each uses the shared empty state below
  the filters, not a card: the `history` glyph on a soft circle, the title and
  the description centered.

## Verification

- Verify `Credit balance` and `Credit usage` appear as sibling entries on
  Android Settings Overview with read-only presentation, segmented bars, plan
  breakdowns, `Never expires` / overdraft notes, and Auto-recharge `On` vs.
  `Paused` (`Error`).
- Verify administrator `Member balances` (zero-balance members, expandable
  additions, single-member hiding, revocation exit).
- Verify `Credit usage` admin tabs vs. member view, independent range defaults,
  time-zone refresh, pause/return Snackbar clearing, reading position across
  background updates and shorter results, automatic tail paging, breakdown panel
  live refresh and removal dismissal with `Open chat` (and unavailable
  fail-closed), and `320dp` / `200%` stacking in light and dark themes.
