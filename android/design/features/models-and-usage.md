# Models and usage

## Model panel

Shared adaptive single-choice panel used from Settings (`Default model`), Chat
Options (`Model`), the conversation app bar, and failed-reply recovery. Lists
eligible models for the workspace member: plan-restricted models appear
disabled with `Requires a different plan`; models whose linked subscription
needs repair remain selectable with `Reconnect required`. Hide the Model entry
once `Okou` is confirmed as the sole selectable option and selected (keeping it
visible when a specific model is saved so the user can switch back to `Okou`).
Hold the entry disabled if the catalog is unknown (announcing failure status
when terminal).

| Area             | Specification                                                                                                                                                                                          |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Model options    | Flat ungrouped radio rows (`>= 56dp` / `>= 72dp`, `12dp` corners, `ListItem` padding, leading `20dp` monochrome provider mark `Okou`/`OpenAI`/`Anthropic`/`Google Gemini`, `12dp` gap, `bodyLarge` title, `bodyMedium` supporting text, trailing `RadioButton`, `SecondaryContainer` selected fill). Built-in `Okou` shows `Okou chooses an available model` and omits the Advanced group. |
| Advanced group   | `8dp` below model rows, `1dp` divider, `8dp` top padding (omitted for `Okou`), animating panel height cleanly when appearing/disappearing.                                                             |
| Reasoning effort | Native discrete Material 3 `Slider` across server-supported effort values (`Reasoning effort` + current value above track; first/last endpoints below; label-only when 1 value; preview while dragging, commit on release/tap/key). |
| Fast mode        | Shown only for eligible subscription-backed models with a positive server multiplier (`When on, uses X× as much of your ChatGPT subscription as standard mode`). Row-owned `Switch` (`>= 72dp`, `16dp` below effort). |

Selecting a model keeps the panel open, resets to standard mode when switching
models (restoring prior supported effort when returning to a prior model), and
reverts only failed saves with a panel or source Snackbar. If focused Fast mode
disappears on model change, move focus to the selected model or Back.

## Model accounts and quota

Display personal workspace linked subscriptions in **ChatGPT**, **Claude**,
then **Google AI** order (show Google AI whenever at least one Google AI
account is linked; keep cold skeletons and `No accounts connected` rows limited
to ChatGPT and Claude). Lead each provider heading with a `16dp` monochrome
provider mark (`OpenAI`, `Anthropic`, `Google Gemini`) in `OnSurfaceVariant`
(`8dp` gap, merged accessibility heading).

- **Account cards:** One `SurfaceContainerLow` card per provider with dividers
  between accounts. Headers and details share `SurfaceContainerLow` in every
  selection state ([color exceptions](../shared/foundations.md#color-exceptions)).
  Show email or workspace name in `OnSurface` (when both are absent, omit the
  visible name line rather than showing `Account N` or a UUID, keeping a
  numbered TalkBack description so multiple hidden accounts stay distinct),
  optional `OnSurfaceVariant` plan / `Reconnect required` supporting line (with
  disabled radio and independent Web reconnect action when repair is needed),
  and a trailing Material 3 `RadioButton` in a `24dp` slot (swapping in place
  to a `20dp` `Primary` spinner announcing `Switching…` while switching;
  `Couldn’t switch model accounts.` on failure).
- **Empty & refresh:** Display cached accounts/quotas immediately and refresh
  on open, foreground return, and Web return. Show `No model accounts
  connected` when no visible accounts exist; Web connect/manage links use
  [External links](../shared/layout-and-navigation.md#external-links).
- **Quota windows:** Determinate `4dp` Material 3 `LinearProgressIndicator`
  (`Primary` fill / `SecondaryContainer` track) with tabular percentage and
  renewal time in `bodyMedium` (single window spans full width; multiple
  windows use two columns ordinarily—odd trailing window full-width—stacking
  vertically at narrow width or large text). Show overall shorter + weekly
  windows (a zero overall weekly window implies `0%` in shorter and
  model-scoped weekly windows, while a zero model-scoped weekly window leaves
  overall windows intact; model-scoped windows display `%1$s weekly quota`).
  Show `Quota temporarily unavailable` when missing (reserving `0%` for
  confirmed zero); display provider credits separately using
  [shared read-only stacking](../shared/components.md#read-only-detail-cards).
- **Usage resets:** For eligible healthy accounts with `>= 1` remaining reset
  credit, show `Resets available`, aligned count, tabular expiration time
  (`Error` Medium when `<= 24h` remain, `OnSurfaceVariant` beyond `24h` per
  [color exceptions](../shared/foundations.md#color-exceptions)), and a
  `TextButton` `Reset usage` inside the details region (both active and standby
  accounts can reset without switching). Tapping opens the shared confirmation
  dialog naming the account (falling back to provider title when hidden, never
  a UUID), remaining count, single-credit cost, and irreversibility. Confirming
  shows disabled `Resetting…` in the measured slot, uses one per-account
  idempotency key across retries so at most one credit is consumed, updates
  count and refreshes quotas without a redundant success Snackbar, and moves
  focus to the account row if consuming the last credit collapses the block.

## Model usage

Shown under `Model` directly below `Model accounts` (`20dp` `monitoring` icon)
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
  loaded usage.` on refresh failure).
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

## Credit balance

Opened from the Workspace Settings group. Displays separate personal usage-pack
and authorized administrator workspace cards (removing admin cards on confirmed
access loss) with `headlineSmall` Medium tabular balance, purchase/reward/
service-provided breakdown using
[shared read-only stacking](../shared/components.md#read-only-detail-cards)
(showing zero only when confirmed), and `View credit details on Web`
(`TextButton` via [External links](../shared/layout-and-navigation.md#external-links)).
Restores cached balance immediately, refreshes on open/foreground/Web return,
and shows `Couldn’t refresh the balance. Showing the last loaded balance.` on
refresh failure.

## Verification

- Verify Model panel provider marks, `Okou` Advanced-group hiding, discrete
  effort slider, conditional Fast mode multiplier copy, and focus fallback.
- Verify Model accounts switching spinner, hidden-identity TalkBack labels,
  overall vs. model-scoped weekly quota propagation, `< 24h` reset expiry
  `Error` highlight, and idempotent reset confirmation.
- Verify Model usage chart scrubbing/keyboard selection, `By model` highlight
  toggle, empty billing-period/zero-usage states, and Credit balance stacking
  at `320dp` / `200%` font scale in light and dark themes.
