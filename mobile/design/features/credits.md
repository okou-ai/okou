# Credits

Use [Settings](settings.md#settings-layout) for read-only balances and usage.
Keep billing and purchases on the web. For the cost of one run, see
[conversation credit usage](conversation.md#credit-usage).

Refresh visible totals when a run settles and refresh administrator data on
billing or membership changes and reconnect. Keep authorized figures visible
while updating. Show zero only when confirmed. Remove administrator content
immediately on confirmed access loss.

## Credit balance

Open `Credit balance` (`coins`) with `Okou credits in “<workspace>”`. Show
separate `Personal usage pack` and administrator `Workspace balance` cards.
Restore known balances on entry and refresh on open and foreground return. If
the last balance remains visible after failure, show
`Couldn’t refresh the balance. Showing the last loaded balance.`

Start each [read-only card](../shared/components.md#read-only-detail-cards)
with a Medium tabular total (`headlineSmall` Medium `500` on Android for
balances and KPIs) and `credits`. For positive balances, add a
proportional `8`-high bar with `3` gaps and round ends. Match `10`-unit
circular swatches to the
[categorical palette](../shared/foundations.md#color-exceptions). Align stacked
amounts and placeholders under their labels, after the swatch and `8` gap.

- **Personal usage pack** lists `Purchased credits` and `Bonus credits` with
  the earliest active expiry for each.
- **Workspace balance** distinguishes `Team plan`, `Pro plan`, `Free plan`,
  `Promotional` and `Pay as you go`. Explain current and previous-plan credits.
  Reserve room for descriptions above stacked amounts. Beneath a divider, show
  configured `Auto-recharge` as `On` with threshold and amount when known, or
  `Paused` in Medium error text after repeated payment failures.
- **Credit additions** follows each applicable balance in a separate card. For
  each active grant, show source and `+amount`, issue and expiration dates or
  `Never expires`, and `<remaining> left`. Where applicable add
  `<amount> credits covered a previous overdraft.`

## Member balances

For administrators with more than one confirmed workspace member, place
`Member balances` (`users`) in a separate card after personal balances. Show
every member, including those with no balance.

Use one card per member. Show a `40` circular
[monogram](../shared/foundations.md#registered-typography-exceptions) in a
stable categorical color, name and email without duplication, tabular total,
segmented bar and `Purchased · Bonus` summary. At zero show
`No active usage pack credits`. For active grants, expand `Credit additions`
from the whole row with a rotating `chevron-down`.

Limit member data to the
[memory cache](../shared/state-and-feedback.md#catalog-memory-cache). Loss of
administrator access clears it and returns to Credit balance.

## Credit usage

Open `Credit usage` (`history`) with `Credit usage in “<workspace>”`.
Administrators can switch between `My usage` and `Team usage`. Use
[usage filters](settings.md#usage-filters), defaulting the team tab to
`Billing period`. On loss of administrator access clear team data and return to
personal usage. On refresh failure with results show
`Couldn’t refresh credit usage. Showing the last loaded usage.`

Lead with total credits, thread or member count and a wrapping legend. Use `8`-unit
swatches for `Models`, `Images`, `Videos`, `Connectors` and `Other`. Each row
shows tabular credits and a `6`-high relative bar segmented by category on
`nested-fill`.

- **My usage** pairs a `40`-unit account-sized thread tile
  (`message-square` on `FieldFill` with `27%` corners, aligning with member
  avatars, with the entire row as the touch target) with title and localized
  date. Use `(untitled)` for an unnamed thread and a muted `Unavailable thread`
  for the inaccessible aggregate. Separate rows with `1` dividers. Load more
  near the end with a small spinner or `Couldn’t load more`. Preserve the
  visible thread, its position and the confirmed range on refresh while access
  remains valid.
- **Team usage** pairs the same member monogram, name and email with the amount
  and bar.

### Breakdown

Open a [panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
from a thread or member. Start with `Total credits` and group provider rows
under category names and totals as in
[conversation credit usage](conversation.md#credit-usage). Offer `Open chat`
only for accessible threads. Open the chat outside Settings or explain if
access ended.

On dismissal, keep the source row in view and return keyboard focus to it if
it is still available. Refresh the selected breakdown in place and keep
confirmed figures through temporary failure. Close it and remove its actions
if scope, access or selection is lost.

### Empty results

Use the `history` empty state under the filters. Show
`No usage in this billing period.` or `No usage in this time range.` with
`Credits you spend in threads show up here.` or
`Credits your team spends in threads show up here.` For a missing team billing
period use `No active billing period.` with
`Team usage appears once a billing period starts.`

## Verification

- Check personal and workspace amounts, expiry, previous overdrafts and paused
  recharge.
- Verify zero balances, grant expansion and loss of administrator access.
- Change tabs, periods and time zone. Check empty, unavailable and last known
  usage.
- Check scrolling, breakdown totals and chat availability when access changes.
- Check tabular alignment, legends and stacked amounts in narrow layouts, both
  themes and large type.
