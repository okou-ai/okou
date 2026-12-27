# Models

Read-only workspace credit balance, member balances, and credit usage live in
[Credits](credits.md). Settings layout and preferences live in
[Settings](settings.md).

## Model panel

Two-page model configuration sheet/panel showing a concise **Model form** that
drills into a provider-grouped **Model list** (`Chat models`). Lists eligible
models for the workspace member: plan-restricted models appear disabled with
`Plan restricted`; models whose linked subscription needs repair remain
selectable with `Reconnect required`. Built-in `Okou` appears first without a
provider header. Each subscription group shows the sandbox CLI name and
version from the model catalog (for example, `Codex 1.4.0`, `Claude Code 2.1.6`,
or `Antigravity 1.6.2`). If the catalog omits CLI details for a group, keep
its provider heading. Monochrome provider marks (`OpenAI`, `Anthropic`,
`Google`) lead the headings at `16dp` on Android and `20pt` on iOS.

Keep available models and the member's confirmed default synchronized across
surfaces so stale or superseded responses never overwrite a newer selection or
restore unavailable choices, while keeping explicit draft and conversation
overrides independent of the member default.

| Area            | Shared specification                                                                                                                                                                                                                    |
| --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Model form      | One inset grouped card: a `Model` row that opens the model list, followed by `Thinking effort` and `Speed` value pickers when the chosen model supports them. Built-in `Okou` shows the `Model` row alone.                              |
| Model list      | Second page of the panel. One grouped card per provider under its mark and CLI heading. `Okou` comes first without a header. A trailing checkmark indicates the selection, with no selected fill. Choosing a model returns to the form. |
| Thinking effort | Value picker over the server-supported effort values for the chosen model.                                                                                                                                                              |
| Speed           | `Standard` or `Fast` for selectable subscription models whose catalog tiers include `priority`. Show the usage note for both speeds.                                                                                                    |

When the catalog provides a positive Fast multiplier, show `Fast mode uses
X× your ChatGPT subscription allowance.` Otherwise, show `Fast mode uses
more of your subscription allowance.` A change to the multiplier alone keeps
the selected speed and keyboard focus.

Switching models resets `Speed` to `Standard` and restores the prior supported
`Thinking effort` when returning to a previously chosen model.

### Platform differences (Model panel)

- **Android:**
  - Opened from Settings (`Default model`, `brain` icon), the open composer's
    trailing model mark (falling back to [Add to chat](composer.md#add-to-chat)
    `Model` when the composer lacks room), and failed-reply recovery.
  - Hides the Model entry once `Okou` is confirmed as the sole selectable option
    and selected (keeping it visible when a specific model is saved so the user
    can switch back to `Okou`). Holds the entry disabled when the catalog is
    unknown (announcing failure status when terminal), showing a cached
    confirmed default when available rather than guessing `Okou`.
  - Built-in `Okou` shows supporting text `Okou chooses an available model`;
    extra-high effort renders `Extra high`; the Fast cost note sits below the
    card.
  - Synchronizes across Settings, Chat, and periodic ten-minute refreshes,
    updating the visible default on cross-device changes and reconnect.
  - Selecting a model keeps the panel open and saves immediately, reverting only
    failed saves with a panel or source Snackbar. If an account change resets
    the default while a save is pending, keep the edit visible until settled and
    respect newer server selections after disconnect. If a focused picker
    disappears on model change, move focus to the `Model` row or Back.
- **iOS:**
  - Opened from the open composer's model-mark icon (before the mic; hidden in
    the one-line composer and during dictation; displays the Okou mark for
    built-in/Auto, the provider mark for a subscription-backed model, or `cpu`
    when unknown, with a `circle-alert` warning badge when settings need
    attention) and from failed-reply recovery.
  - Presented as a half-to-full native sheet (`Model settings` → `Chat models`,
    keeping half height across push and opening the list scrolled to the checked
    model).
  - Choices remain a **local draft** while the sheet is open: pinned amber
    `Done` commits model, effort, and speed in one atomic write (closing with a
    selection haptic; failed save keeps the sheet and draft with the error above
    `Done`); `✕` or swipe dismissal drops the draft.
  - On a new chat whose drafted choice differs from the workspace default, shows
    `Set as default for new chats` in its own card below the form.
  - Built-in rows display `Okou credits` beside the model name; extra-high
    effort renders `xHigh`; the Fast cost note heads the `Speed` menu.
  - When the drafted model cannot run, shows an inline availability notice below
    the form (`"Reconnect your subscription to use this model."` with direct
    `Reconnect` action for device-auth providers, `"This model is restricted by
    your plan."`, or `"This model is unavailable. Choose an available model
    before sending."`). When subscription linking is enabled for the workspace,
    the `Chat models` list ends with `Connect <provider>` rows for unlinked
    device-auth providers and `Manage subscriptions`.

## Subscriptions and limits

Opened from `Subscriptions` (`cpu` icon) under `Models` in Settings or directly
from failed-reply recovery (and `Manage subscriptions` in the iOS model list).
Display personal workspace linked subscriptions in **ChatGPT**, **Claude**, then
**Google AI** order, leading each provider heading with a `20`-unit monochrome
provider mark (`OpenAI`, `Anthropic`, `Google`).

- **Account cards, identity & status:** Render one inset grouped card per
  account grouped under its provider heading. Each card leads with the identity
  row: email or workspace name in single-line middle-truncated medium `Body` /
  `bodyLarge` `OnSurface` (never exposing a raw UUID or fabricated `Account N`
  text visibly when both email and workspace name are absent), the plan in a
  quiet capsule (`nested-fill`, `6` × `1` padding), and a trailing overflow
  menu.
  - **Unified reconnect status copy:** When an account's authorization expires,
    replace its usage meters with a single divided row carrying
    **`Reconnect required`** in `Error` / destructive red and an independent
    `Reconnect` action (matching Web, Android, and iOS Model list,
    Subscriptions, and Connectors). On Android, a reconnect-needed account keeps
    its selection row disabled beside the independent `Reconnect` action.
- **Disconnection confirmation:** Confirm `Disconnect` through the
  [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs),
  explaining that future runs will no longer use this account while in-progress
  runs and the provider subscription itself remain unaffected.
- **Authorization flows:** Open an authorization sheet/panel launching the
  provider sign-in URL via
  [External links](../shared/layout-and-navigation.md#external-links):
  - _ChatGPT:_ Selectable monospace verification code polled at the supplied
    interval; if a new sign-in replaces or expires the session, stop polling,
    clear the old code, and offer restart (`Try again` on Android, `Start again`
    on iOS, per
    [interactive session restart rules](../shared/state-and-feedback.md#automatic-retries)).
    While the session starts, show a compact loading row (`OnSurfaceVariant`
    spinner beside status text).
  - _Claude (and Google AI on Android):_ Labeled sensitive input for the
    authorization code (or final redirect URL for Google AI), kept out of saved
    state and confirmed only on server receipt, allowing restart after expiry.
- **Limits:** One full-width usage meter per window, shortest first: the window
  name (`5-hour limit`, `Weekly limit`, `<Model> weekly limit`), remaining
  percentage in tabular figures (`64% remaining` in `OnSurfaceVariant` when
  normal, warning orange at `<= 25%`, `Limit reached` in `Error` at `0%`), a
  `6`-unit round-capped bar on a `nested-fill` track (`OnSurface` normal,
  warning orange at `<= 25%`, `Error` at `0%`), and the reset time beneath. Each
  meter reads as one combined accessibility element.
  - A reset under a day away counts down minute-by-minute (`Resets in 2 hr, 10
    min` / `Resets in 2 hr 10 min`, `Resets soon` in the last minute); beyond a
    day it shows the weekday and time (`Resets Tue 12:00 PM`) or later date.
  - A zero overall weekly window implies `Limit reached` in shorter and
    model-scoped weekly windows, while a zero model-scoped weekly window leaves
    overall windows intact.
  - Show `Usage unavailable` when window values are missing (reserving `Limit
    reached` for confirmed zero; on iOS, also show the next reset time beneath
    `Usage unavailable` when a future reset timestamp is present). Show the last
    Run observation timestamp once below measured windows (`Updated …`).
    Settings reads the latest snapshot, and each window drops out at its reset
    on the next read.
- **Usage resets (Codex):** For eligible healthy accounts with `>= 1` remaining
  reset credit, expose `Reset usage` behind a
  [confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
  naming the single-credit cost and irreversibility. Confirming uses one per-account
  idempotency key across retries so at most one credit is consumed, then
  refreshes account limits.

### Platform differences (Subscriptions and limits)

- **Android:**
  - **Provider visibility & headings:** Uses `ChatGPT`, `Claude`, `Google AI`
    headers (`20dp` mark in `OnSurfaceVariant`, `8dp` gap, merged heading).
    Shows Google AI when adding is enabled for the workspace or an account is
    already linked (keeping existing Google AI accounts manageable even when
    adding is disabled and limiting cold skeletons to ChatGPT and Claude).
  - **Cards, switching & actions:** Each account renders as its own borderless
    `GroupedRow` card on `GroupedBackground` under the provider heading; active
    and standby headers share the card
    ([color exceptions](../shared/foundations.md#color-exceptions)). Hidden-identity
    accounts omit the visible name line while keeping a numbered TalkBack
    description. Tapping an account header row directly activates it (trailing
    check in a `24dp` slot swaps to a `20dp` `OnSurfaceVariant` spinner
    announcing `Switching…`; `Couldn’t switch accounts.` on failure). A separate
    trailing `48dp` `⋮` (`ellipsis-vertical`) overflow button opens the shared
    action menu (`Reconnect`, `Disconnect`). Close an unsubmitted confirmation
    or sign-in panel if the account disappears or its displayed identity
    changes, even when the account ID stays the same. This includes changes
    received while the app is obtaining credentials. Once the request is sent,
    wait for its receipt before reporting success or offering a retry.
  - **Empty, refresh & 10-account cap:** Displays cached accounts/limits
    immediately and refreshes on open, foreground return, and confirmed changes
    (refreshing available models and member default together on return without
    inferring the default from the model list). Empty state `Connect account`
    opens a provider picker; in a populated list, each eligible provider ends
    with a separate grouped card holding a full-width `Connect account` row
    (leading `plus`, no chevron), disabled at ten accounts per provider with
    `You’ve reached the 10-account limit.`.
  - **Authorization & credits:** Panel notes that signing in with a different
    account replaces the selected connection; Claude and Google AI keep rejected
    input focused with a supporting error, and Claude also offers `Restart
    sign-in` in the browser action slot; browser launch failures show in the
    panel Snackbar. Displays provider credits via
    [read-only detail cards](../shared/components.md#read-only-detail-cards)
    after the observation time.
  - **Usage resets:** Rendered inside the account card as two divided rows:
    `Resets available` with aligned count and tabular expiration time (`Error`
    Medium at `<= 24h`, `OnSurfaceVariant` beyond `24h` per
    [color exceptions](../shared/foundations.md#color-exceptions)), followed by
    a `TextButton` `Reset usage` row. Both active and standby accounts can reset
    without switching. Show disabled `Resetting…` in the measured slot and omit
    a success Snackbar. After cancellation or completion, return keyboard focus
    to `Reset usage`, the account row if credits ran out, or `Reconnect` if the
    account needs a new sign-in. Bind confirmation to the account ID and
    displayed name, including the absence of a name. Dismiss the dialog and
    require fresh confirmation if either changes or the account becomes
    unavailable or ineligible. Recheck both identity and eligibility on submit.
    A change in the number of remaining credits alone updates the count while
    the account stays eligible.
- **iOS:**
  - **Provider headings & cards:** Uses `ChatGPT / Codex`, `Claude Code`, and
    `Google AI` headers, showing the provider header only on the first card of
    each provider with compact spacing between cards of the same provider.
  - **Identity, actions & auth:** Email supports text selection; active status
    shows an `Active` caption beside the plan capsule (falling back to
    `Connected` when all identity and metadata fields are absent). A trailing
    `44pt` horizontal `ellipsis` menu offers `Use account` (when standby),
    `Reconnect` (for device-auth providers), and destructive `Disconnect`. A
    reconnect-needed card adds an explanatory section footer (`"Okou can't read
    usage or run tasks with this account until you sign in again."`). Rejected
    Claude authorization codes clear the input field and show the error in
    destructive red.
  - **Refresh & adding accounts:** Pull-to-refresh replaces a manual refresh
    button (footer: `"Runs use the active account of each provider. Pull down to
    refresh usage."`). Bottom `Add account` section lists `Connect ChatGPT /
    Codex` and `Connect Claude Code` (existing Google AI accounts are displayed
    and can be activated or disconnected, while in-app linking is currently
    limited to ChatGPT and Claude).
  - **Usage resets:** Shown as a `Reset usage` value row (`N left`, stacking
    when narrow) with `"Credits expire …"` in the section footer and `"Use one
    reset credit"` in the confirmation dialog.

## Model usage

Currently implemented on Android; shown under `Models` directly below
`Subscriptions` (`20dp` `chart-no-axes-combined` icon) only when subscription
token usage is enabled for the active workspace (reusing the workspace's cached
visibility on Settings open so cold start issues no usage reads; if confirmed
disabled while viewing, clear snapshots, exit to Settings Overview, hide the
row, and focus `Subscriptions`). iOS Settings does not currently ship this page.

- **Scope, filters & cache:** Child Settings page querying usage in the member's
  confirmed Settings time zone (re-reading automatically if time zone changes).
  Lead with `bodySmall` `OnSurfaceVariant` workspace scope and a single-select
  `FilterChip` strip (`Today` default, `Yesterday`, `Last 24 hours`, `Last 7
  days`, `Billing period`, resetting to `Today` on leaving Settings). Backed by
  the [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
  keyed by range and time zone (`Couldn’t refresh model usage. Showing the last
  loaded usage.` on refresh failure; clear refresh failure Snackbars on pause
  and show again only if a subsequent refresh fails).
- **Summary KPIs & stacked bar chart:** Inside one Settings group card, show
  total tokens and cache hit rate (`headlineSmall` Medium tabular figures with
  `bodySmall` `In · Out · Cache` and cache ratio lines, formatted to 1 decimal
  place or `—` at zero input, stacking vertically via
  [read-only detail cards](../shared/components.md#read-only-detail-cards)) above
  a native stacked bar chart using the registered
  [12-color categorical palette](../shared/foundations.md#color-exceptions)
  (`3dp` top-segment radius, `2dp` minimum bar height for tiny non-zero values,
  dynamically measured Y-axis ticks and thinned X-axis labels preventing clip at
  `320dp` / `200%`, RTL-mirrored bar order).
  - Support tap, horizontal drag scrubbing (without blocking vertical scroll),
    and keyboard Left/Right/Enter/Space/Escape bucket selection, revealing an
    animated inline `nested-fill` detail strip (`14dp` corners) with interval
    label, totals, cache rate, `x` button, and up to 4 models + overflow (or
    `No usage in this interval.`).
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

- Verify Model panel provider groups, `Okou` alone, effort picker, conditional
  Speed with and without a usage multiplier, `Plan restricted` / `Reconnect required`
  states, and cross-surface default synchronization (including Android immediate
  save + focus fallback and iOS drafted sheet `Done` / `Set as default for new
  chats` / `✕` discard).
- On Android, reset an unavailable default to `Okou` when it is the only
  option. If the `Default model` row disappears, close the picker and check
  that keyboard focus moves to `Subscriptions` once Settings regains focus.
- Verify Subscriptions provider order, limit meters at `80%`, `20%`, and `0%` in
  light and dark themes, live reset countdowns, weekly-limit propagation,
  `Usage unavailable`, last observation time, authorization expiry/restart flows,
  disconnect confirmation, and idempotent Codex usage reset confirmation.
- On Android, check Codex resets from Subscriptions, inline cards, and failed
  replies in light and dark themes. Only the final confirmation uses `Error`.
  Cancel retains `OnSurface` and spends no credit.
- On Android, switch input modes during reset confirmation and while the reset
  is pending. Check the return target after cancellation and the last credit.
- On Android: verify Subscriptions switching spinner, hidden-identity TalkBack
  labels, 10-account limit state, Google AI redirect-URL flow, fresh Disconnect
  and reset confirmations after an account name change, reset expiry `Error` highlight
  at `<= 24h`, and Model usage chart scrubbing/keyboard
  selection, `By model` highlight toggle, pause/return Snackbar clearing, empty
  states, and `320dp` / `200%` layout.
- On iOS: verify composer model-mark icon and attention badge, half-to-full
  sheet push stability, per-account cards with pull-to-refresh and `ellipsis`
  menu (`Use account`, `Reconnect`, `Disconnect`), and `Reset usage` row +
  footer expiry in light/dark and large Dynamic Type.
