# Models

Read-only workspace credit balance, member balances, and credit usage live in
[Credits](credits.md). Settings layout and preferences live in
[Settings](settings.md).

## Model panel

Shared adaptive single-choice panel opened from Settings (`Default model`,
`memory` icon), Chat Options (`Model`), the conversation app bar, and
failed-reply recovery. Lists eligible models for the workspace member:
plan-restricted models appear disabled with `Requires a different plan`; models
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

| Area             | Specification                                                                                                                                                                                          |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Model options    | Flat ungrouped radio rows (`>= 56dp` / `>= 72dp`, `12dp` corners, `ListItem` padding, leading `20dp` monochrome provider mark `Okou`/`OpenAI`/`Anthropic`/`Google Gemini`, `12dp` gap, `bodyLarge` title, `bodyMedium` supporting text, trailing `RadioButton`, `SecondaryContainer` selected fill). Built-in `Okou` shows `Okou chooses an available model` and omits the Advanced group. |
| Advanced group   | `8dp` below model rows, `1dp` divider, `8dp` top padding (omitted for `Okou`), animating panel height cleanly when appearing/disappearing.                                                             |
| Reasoning effort | Native discrete Material 3 `Slider` across server-supported effort values (`Reasoning effort` + current value above track; first/last endpoints below; label-only when 1 value; preview while dragging, commit on release/tap/key). |
| Fast mode        | Shown only for eligible subscription-backed models with a positive server multiplier (`When on, uses X× as much of your ChatGPT subscription as standard mode`). Row-owned `Switch` (`>= 72dp`, `16dp` below effort). |

Selecting a model keeps the panel open, resets to standard mode when switching
models (restoring prior supported effort when returning to a prior model), and
reverts only failed saves with a panel or source Snackbar. If an account change
resets the default while a save is pending, keep the edit visible until settled
and respect newer server selections after disconnect. If focused Fast mode
disappears on model change, move focus to the selected model or Back.

## Model accounts and quota

Opened from `Model accounts` (`account_circle` icon) in Settings or directly
from failed-reply recovery. Display personal workspace linked subscriptions in
**ChatGPT**, **Claude**, then **Google AI** order. Show Google AI when adding
is enabled for the workspace or an account is already linked (observing
workspace eligibility when opened from Settings without delaying direct
recovery; keeping existing Google AI accounts manageable even when adding is
disabled and limiting cold skeletons to ChatGPT and Claude). Lead each provider
heading with a `16dp` monochrome provider mark (`OpenAI`, `Anthropic`,
`Google Gemini`) in `OnSurfaceVariant` (`8dp` gap, merged accessibility
heading).

- **Account cards:** One `SurfaceContainerLow` card per provider with dividers
  between accounts. Headers and details share `SurfaceContainerLow` in every
  selection state ([color exceptions](../shared/foundations.md#color-exceptions)).
  Show email or workspace name in `OnSurface` (when both are absent, omit the
  visible name line rather than showing `Account N` or a UUID, keeping a
  numbered TalkBack description so hidden accounts stay distinct), optional
  `OnSurfaceVariant` plan / `Reconnect required` supporting line (with disabled
  radio and independent `Reconnect` action when repair is needed), and a
  trailing Material 3 `RadioButton` in a `24dp` slot (swapping to a `20dp`
  `Primary` spinner announcing `Switching…` while switching; `Couldn’t switch
  model accounts.` on failure).
- **Account actions:** Keep the radio row separate from a trailing `48dp`
  horizontal More button with an account-specific accessible name. Offer
  `Reconnect` and `Disconnect` in the shared action menu. Confirm disconnection
  via the shared confirmation dialog naming the account (or provider when
  hidden) and impact on future runs (leaving the provider subscription intact).
  Close a pending confirmation or sign-in panel if a refresh removes that
  account, while waiting for any already-submitted request receipt before
  reporting success or offering another attempt.
- **Empty & refresh:** Display cached accounts/quotas immediately and refresh
  on open, foreground return, and confirmed changes. After a confirmed account
  change—or on returning from Model accounts to Settings or Chat—refresh
  available models and the member default together without inferring the
  default from the model list, retaining the last authorized selection across
  failed refreshes until a successful read updates it.
- **Connect account:** In the illustrated empty state, `Connect account` opens
  the provider picker. In a populated list, end each eligible provider card
  with a full-width `Connect account` row (leading `add`, no chevron, one
  row-owned tap target announcing the provider), even before its first account.
  At ten accounts for that provider, disable the row with supporting text
  `You’ve reached the 10-account limit.` and restore it once below ten.
- **Authorization:** Open one adaptive panel titled by action and provider,
  explaining that signing in with a different account replaces the selected
  connection and launching the sign-in URL via
  [External links](../shared/layout-and-navigation.md#external-links):
  - *ChatGPT:* Selectable monospace `titleLarge` verification code polled at
    the supplied interval; if a new sign-in replaces or expires the session,
    stop polling, remove the old code, and offer `Try again` (per
    [interactive session restart rules](../shared/state-and-feedback.md#automatic-retries)).
  - *Claude & Google AI:* Labeled sensitive field for the authorization code or
    final redirect URL (kept out of saved state, confirmed only on server
    receipt, keeping rejected input focused with a supporting error; for Claude
    also offering `Restart sign-in` in the browser action slot). Use the panel
    Snackbar for browser launch failures and allow restarting expired
    authorization for each provider.
- **Quota windows:** Determinate `4dp` Material 3 `LinearProgressIndicator`
  (`Primary` fill / `SecondaryContainer` track) with tabular remaining percentage
  (`%1$s left`) and renewal time in `bodyMedium`. Use full width for a single
  window or an odd trailing window. In two columns, place the percentage
  below the quota label so the two do not compete for width. Stack windows
  vertically at narrow width or large text. When the overall weekly quota
  reaches zero, show `0%` for shorter and model-scoped weekly windows too.
  A zero model-scoped weekly quota leaves overall windows intact. Use
  `%1$s weekly quota` for each model and `Quota temporarily unavailable`
  for missing data. Show the last Run observation time once below measured
  windows, before the separate credit and reset details. Settings
  reads the latest snapshot, and each window drops out at its reset on the
  next read. Display provider credits using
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
  refreshes quotas without a redundant success Snackbar, and moves focus to the
  account row if consuming the last credit collapses the block.

## Model usage

Shown under `Models` directly below `Model accounts` (`20dp` `monitoring` icon)
only when subscription token usage is enabled for the active workspace (reusing
the workspace's cached visibility on Settings open so cold start issues no
usage reads; if confirmed disabled while viewing, clear snapshots, exit to
Settings Overview, hide the row, and focus `Model accounts`).

- **Scope, filters & cache:** Child Settings page querying usage in the
  member's confirmed Settings time zone (re-reading automatically if time zone
  changes). Lead with `bodyMedium` `OnSurfaceVariant` workspace scope and a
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
    animated inline `SurfaceContainer` detail strip (`12dp` corners) with
    interval label, totals, cache rate, `close` button, and up to 4 models +
    overflow (or `No usage in this interval.`).
- **`By model` breakdown:** Ordered by descending total tokens; each row shows
  a `10dp` swatch, wrapping model label (including ` (Fast)`), `In · Out ·
  Cache`, total tokens, and `Cache <rate>` (stacking via the shared rule).
  Tapping a row toggles segment highlight in the chart.
- **Empty states:** Show `No active billing period for subscription token
  usage.` when `Billing period` has no active period, or `No subscription token
  usage in this time range.` when totals are zero—omitting the chart and `By
  model` card in both cases.

## Verification

- Verify Model panel provider marks, `Okou` Advanced-group hiding, discrete
  effort slider, Fast mode multiplier copy, focus fallback, and model/default
  synchronization across account changes and cold start.
- Verify Model accounts switching spinner, hidden-identity TalkBack labels,
  10-account limit state, authorization flows (`Try again` / `Restart sign-in`
  on expiry/rejection), paired and stacked remaining percentages, the quota
  timestamp without credit details, weekly quota propagation, reset expiry
  `Error` highlight at `<= 24h`, and idempotent reset confirmation.
- Verify Model usage chart scrubbing/keyboard selection, `By model` highlight
  toggle, pause/return Snackbar clearing, empty states, and `320dp` / `200%`
  layout in light and dark themes.
