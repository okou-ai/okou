# Models

Read-only workspace credit balance, member balances, and credit usage live in
[Credits](credits.md). Settings layout and preferences live in
[Settings](settings.md).

## Model panel

Shared adaptive single-choice panel opened from Settings (`Default model`,
`memory` icon), Chat Options (`Model`), the conversation app bar, and
failed-reply recovery. Lists eligible models for the workspace member:
plan-restricted models appear disabled with `Plan restricted`; models
whose linked subscription needs repair remain selectable with
`Reconnect required`. Hide the Model entry once `Okou` is confirmed as the sole
selectable option and selected (keeping it visible when a specific model is
saved so the user can switch back to `Okou`). Hold the entry disabled if the
catalog is unknown (announcing failure status when terminal), showing a cached
confirmed default when available rather than guessing `Okou`.

Keep available models and the member's confirmed default synchronized across
Settings, Chat, and periodic ten-minute refreshes so stale or superseded
responses never overwrite a newer selection or restore unavailable choices.
Update the visible default when another device changes it and on reconnect.
Keep explicit draft and conversation overrides independent of the member default.

| Area            | Specification                                                                                                                                                                                                                                                                                   |
| --------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Model form      | One grouped card, as on iOS: a `Model` row that opens the model list, then a `Thinking effort` picker and a `Speed` picker when the chosen model supports them, with dividers on the text inset. Built-in `Okou` shows the `Model` row alone.                                                   |
| Model list      | A second page of the panel. One grouped card per company under a header with its monochrome mark, `Okou` first and without a header; `OkouCheckRow`s with a trailing check and no selected fill. Built-in `Okou` shows `Okou chooses an available model`. Choosing a model returns to the form. |
| Thinking effort | A value picker over the server-supported effort values.                                                                                                                                                                                                                                         |
| Speed           | `Standard` or `Fast`, shown only for eligible subscription-backed models with a positive server multiplier. The note under the card gives the cost (`Fast mode uses X× your ChatGPT subscription allowance.`).                                                                                  |

Selecting a model keeps the panel open, resets to standard mode when switching
models (restoring prior supported effort when returning to a prior model), and
reverts only failed saves with a panel or source Snackbar. If an account change
resets the default while a save is pending, keep the edit visible until settled
and respect newer server selections after disconnect. If a focused picker
disappears on model change, move focus to the `Model` row or Back.

## Subscriptions and limits

Opened from `Subscriptions` (`cpu` icon) in Settings or directly from
failed-reply recovery. Display personal workspace linked subscriptions in
**ChatGPT**, **Claude**, then **Google AI** order. Show Google AI when adding is
enabled for the workspace or an account is already linked (observing workspace
eligibility when opened from Settings without delaying direct recovery; keeping
existing Google AI accounts manageable even when adding is disabled and limiting
cold skeletons to ChatGPT and Claude). Lead each provider heading with a `20dp`
monochrome provider mark (iOS `providerMark`: `OpenAI`, `Anthropic`, `Google`)
in `OnSurfaceVariant` (`8dp` gap, merged accessibility heading).

- **Account cards:** One borderless grouped card per provider on the grouped
  ground, with dividers between accounts. Headers and details share the card in
  every selection state ([color
  exceptions](../shared/foundations.md#color-exceptions)). Show email or
  workspace name in `bodyLarge` Medium `OnSurface` (iOS: the account's email in
  body medium; when both are absent, omit the visible name line rather than
  showing `Account N` or a UUID, keeping a numbered TalkBack description so
  hidden accounts stay distinct). Under it, the plan is a quiet capsule
  (`labelMedium` on `nested-fill`, `6dp` × `1dp` padding) and
  `Reconnect required` is `bodyMedium` `Error`, the iOS "Sign-in expired" (with
  a disabled row and independent `Reconnect` action when repair is needed). A
  trailing check on the active account sits in a `24dp` slot (swapping to a
  `20dp` `OnSurfaceVariant` spinner announcing `Switching…` while switching;
  `Couldn’t switch accounts.` on failure). Android keeps the row itself as the
  way to choose the active account, where iOS uses a menu item.
- **Account actions:** Keep the choice row separate from a trailing `48dp`
  `⋮` overflow button (a `20dp` `ellipsis-vertical` in `OnSurfaceVariant`)
  with an account-specific accessible name. Offer
  `Reconnect` and `Disconnect` in the shared action menu. Confirm disconnection
  via the shared confirmation dialog naming the account (or provider when
  hidden) and impact on future runs (leaving the provider subscription intact).
  Close a pending confirmation or sign-in panel if a refresh removes that
  account, while waiting for any already-submitted request receipt before
  reporting success or offering another attempt.
- **Empty & refresh:** Display cached accounts/limits immediately and refresh
  on open, foreground return, and confirmed changes. After a confirmed account
  change—or on returning from Subscriptions to Settings or Chat—refresh
  available models and the member default together without inferring the
  default from the model list, retaining the last authorized selection across
  failed refreshes until a successful read updates it.
- **Connect account:** In the empty state, `Connect account` opens the provider
  picker (rows led by `20dp` provider marks). In a populated list, end each
  eligible provider card with a full-width `Connect account` row (leading
  `plus`, no chevron, one row-owned tap target announcing the provider), even
  before its first account. At ten accounts for that provider, disable the row
  with supporting text `You’ve reached the 10-account limit.` and restore it
  once below ten.
- **Authorization:** Open one adaptive panel titled by action and provider,
  explaining that signing in with a different account replaces the selected
  connection and launching the sign-in URL via
  [External links](../shared/layout-and-navigation.md#external-links):
  - _ChatGPT:_ Selectable monospace `titleLarge` verification code polled at the
    supplied interval; if a new sign-in replaces or expires the session, stop
    polling, remove the old code, and offer `Try again` (per [interactive
    session restart rules](../shared/state-and-feedback.md#automatic-retries)).
    While the session starts, show the shared loading row: a small
    `OnSurfaceVariant` spinner beside a `bodyMedium` line.
  - _Claude & Google AI:_ Labeled sensitive field for the authorization code or
    final redirect URL (kept out of saved state, confirmed only on server
    receipt, keeping rejected input focused with a supporting error; for Claude
    also offering `Restart sign-in` in the browser action slot). Use the panel
    Snackbar for browser launch failures and allow restarting expired
    authorization for each provider.
- **Limits:** One full-width `OkouUsageMeter` per window, shortest first, as on
  iOS: the name in `bodyLarge` (`5-hour limit`, `Weekly limit`, `Fable weekly
limit`), what is left in tabular `bodyMedium` (`64% remaining`, `Limit
reached` at zero), a `6dp` round-capped bar on a `nested-fill` track, and the
  reset time in `bodySmall`. The bar is `OnSurface`, the status orange at
  `<= 25%` and `Error` at zero, and the words take the bar's color. Each meter
  reads as one element with its progress.
  - A reset under a day away counts down (`Resets in 2 hr, 10 min`, refreshed
    each minute, `Resets soon` in the last one); within a week it names the
    weekday and time (`Resets Tue 12:00 PM`); later it names the date.
  - A zero overall weekly window implies `Limit reached` in shorter and
    model-scoped weekly windows, while a zero model-scoped weekly window leaves
    overall windows intact.
  - Show the window's name with `Usage unavailable` when its value is missing
    (reserving `Limit reached` for confirmed zero). Show the last Run
    observation time once below measured windows, before the separate credit and
    reset details. Settings reads the latest snapshot, and each window drops out
    at its reset on the next read. Display provider credits using
    [read-only detail cards](../shared/components.md#read-only-detail-cards).
- **Usage resets:** For eligible healthy accounts with `>= 1` remaining reset
  credit, separate the action area with an inset divider and show
  `Resets available`, aligned count, tabular expiration time
  (`Error` Medium when `<= 24h` remain, `OnSurfaceVariant` beyond `24h` per
  [color exceptions](../shared/foundations.md#color-exceptions)), and a
  `TextButton` `Reset usage` inside the details region (both active and standby
  accounts can reset without switching). Tapping opens the shared confirmation
  dialog naming the account (provider fallback when hidden, never a UUID),
  remaining count, single-credit cost, and irreversibility. Confirming shows
  disabled `Resetting…` in the measured slot, uses one per-account idempotency
  key across retries so at most one credit is consumed, updates count and
  refreshes limits without a redundant success Snackbar, and moves focus to the
  account row if consuming the last credit collapses the block.

## Model usage

Shown under `Models` directly below `Subscriptions` (`20dp` `chart-no-axes-combined` icon)
only when subscription token usage is enabled for the active workspace (reusing
the workspace's cached visibility on Settings open so cold start issues no
usage reads; if confirmed disabled while viewing, clear snapshots, exit to
Settings Overview, hide the row, and focus `Subscriptions`).

- **Scope, filters & cache:** Child Settings page querying usage in the
  member's confirmed Settings time zone (re-reading automatically if time zone
  changes). Lead with `bodySmall` `OnSurfaceVariant` workspace scope and a
  single-select `FilterChip` strip (`Today` default, `Yesterday`, `Last 24
hours`, `Last 7 days`, `Billing period`, resetting to `Today` on leaving
  Settings). Backed by the
  [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
  keyed by range and time zone (`Couldn’t refresh model usage. Showing the last
loaded usage.` on refresh failure; clear refresh failure Snackbars on pause
  and show again only if a subsequent refresh fails).
- **Summary KPIs & stacked bar chart:** Inside one Settings group card, show
  total tokens and cache hit rate (`headlineSmall` Medium tabular figures with
  `bodySmall` `In · Out · Cache` and cache ratio lines, formatted to 1 decimal
  place or `—` at zero input, stacking vertically via
  [read-only detail cards](../shared/components.md#read-only-detail-cards))
  above a native stacked bar chart using the registered
  [12-color categorical palette](../shared/foundations.md#color-exceptions)
  (`3dp` top-segment radius, `2dp` minimum bar height for tiny non-zero values,
  dynamically measured Y-axis ticks and thinned X-axis labels preventing clip
  at `320dp` / `200%`, RTL-mirrored bar order).
  - Support tap, horizontal drag scrubbing (without blocking vertical scroll),
    and keyboard Left/Right/Enter/Space/Escape bucket selection, revealing an
    animated inline `nested-fill` detail strip (`14dp` corners, iOS `nestedFill`) with
    interval label, totals, cache rate, `x` button, and up to 4 models +
    overflow (or `No usage in this interval.`).
- **`By model` breakdown:** Ordered by descending total tokens; each row shows a
  `10dp` swatch, wrapping model label (including ` (Fast)`), `In · Out · Cache`,
  total tokens, and `Cache <rate>` (stacking via the shared rule). Tapping a row
  toggles segment highlight in the chart; the highlighted row takes the
  `state-selected` layer, which reads on the white card in both themes.
- **Empty states:** Show `No active billing period for subscription token
usage.` when `Billing period` has no active period, or `No subscription token
usage in this time range.` when totals are zero—omitting the chart and `By
model` card in both cases.

## Verification

- Verify Model panel company groups, the form for `Okou` alone, the effort
  picker, conditional Speed with its cost note, focus fallback, and model/default
  synchronization across account changes and cold start.
- Verify Subscriptions switching spinner, hidden-identity TalkBack labels,
  10-account limit state, authorization flows (`Try again` / `Restart sign-in`
  on expiry/rejection), limit meters at `80%`, `20%` and `0%` against iOS in
  both themes, the observation time without credit details, weekly limit
  propagation, reset expiry `Error` highlight at `<= 24h`, and idempotent reset
  confirmation.
- Verify Model usage chart scrubbing/keyboard selection, `By model` highlight
  toggle, pause/return Snackbar clearing, empty states, and `320dp` / `200%`
  layout in light and dark themes.
