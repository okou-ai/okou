# Models and usage

## Model panel

Shared adaptive single-choice panel used from Settings (`Default model`), Chat
Options (`Model`), the conversation app bar, and failed-reply recovery. Lists
eligible models for the workspace member: plan-restricted models appear
disabled with `Plan restricted`; models whose linked subscription
needs repair remain selectable with `Reconnect required`. Hide the Model entry
once `Okou` is confirmed as the sole selectable option and selected (keeping it
visible when a specific model is saved so the user can switch back to `Okou`).
Hold the entry disabled if the catalog is unknown (announcing failure status
when terminal). Show a cached, confirmed default when available. Otherwise
keep the value placeholder until the first response instead of assuming `Okou`.

Settings, Chat and the periodic sync share each successful models response.
Publish the available choices and the member's default together, even on first
load. A page that needs models can replace a slow periodic request. Other
visible consumers share the page request, and its success starts the next
ten-minute interval. A late cache restore must never restart a failed request
or bring back a selection after access is denied.
A superseded response cannot change the selection or
restore unavailable choices. Keep explicit draft and conversation settings
independent of the member default.

| Area             | Specification                                                                                                                                                                                                                                                                                                                                                                              |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Model form       | One grouped card, as on iOS: a `Model` row that opens the model list, then a `Thinking effort` picker and a `Speed` picker when the chosen model supports them, with dividers on the text inset. Built-in `Okou` shows the `Model` row alone. |
| Model list       | A second page of the panel. One grouped card per company under a header with its monochrome mark, `Okou` first and without a header; `OkouCheckRow`s with a trailing check and no selected fill. Built-in `Okou` shows `Okou chooses an available model`. Choosing a model returns to the form. |
| Thinking effort  | A value picker over the server-supported effort values. |
| Speed            | `Standard` or `Fast`, shown only for eligible subscription-backed models with a positive server multiplier. The note under the card gives the cost (`Fast mode uses X× your ChatGPT subscription allowance.`). |

Selecting a model keeps the panel open, resets to standard mode when switching
models (restoring prior supported effort when returning to a prior model), and
reverts only failed saves with a panel or source Snackbar. If an account change
resets the default while a save is pending, keep the edit visible and roll back
to the latest confirmed selection if the save fails. A late successful save
must also respect a newer server selection after disconnect, regardless of
which response reaches the device first. If a focused
picker disappears on model change, move focus to the `Model` row or Back.

## Subscriptions and limits

Display personal workspace linked subscriptions in **ChatGPT**, **Claude**,
then **Google AI** order. Show Google AI when adding is enabled or an account
is already linked. When opened from Settings, keep observing its workspace
switch read and update the open provider picker as soon as eligibility arrives.
Direct recovery uses the conversation's last known value and never waits for
or starts a switch read.
Existing Google AI accounts remain manageable even before eligibility is
known or when adding is disabled. Keep cold skeletons limited to ChatGPT and Claude.
Lead each provider heading with a `20dp` monochrome provider mark (iOS
`providerMark`: `OpenAI`, `Anthropic`, `Google`) in `OnSurfaceVariant`
(`8dp` gap, merged accessibility heading).

- **Account cards:** One borderless grouped card per provider on the grouped
  ground, with dividers between accounts. Headers and details share the card in
  every selection state ([color exceptions](../shared/foundations.md#color-exceptions)).
  Show email or workspace name in `bodyLarge` Medium `OnSurface` (iOS: the
  account's email in body medium; when both are absent, omit the visible name
  line rather than showing `Account N` or a UUID, keeping a numbered TalkBack
  description so multiple hidden accounts stay distinct). Under it, the plan
  is a quiet capsule (`labelMedium` on `nested-fill`, `6dp` × `1dp` padding)
  and `Reconnect required` is `bodyMedium` `Error`, the iOS "Sign-in expired"
  (with a disabled row and independent `Reconnect` action when repair is
  needed). A trailing check on the active account sits in a `24dp` slot (swapping
  to a `20dp` `OnSurfaceVariant` spinner announcing `Switching…` while
  switching; `Couldn’t switch accounts.` on failure). Android keeps the
  row itself as the way to choose the active account, where iOS uses a menu item.
- **Account actions:** Keep the choice row separate from a trailing `48dp`
  `⋮` overflow button (a `20dp` `ellipsis-vertical` in `OnSurfaceVariant`,
  Android's overflow where iOS draws `•••`). Give each button an account-specific accessible name. Use the [shared action menu, adaptive panel and confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).
  Offer `Reconnect` and `Disconnect` in the menu. Confirm disconnection
  with the account name (provider when hidden) and impact on future runs.
  Disconnecting leaves the provider subscription intact.
  If a refresh removes the selected account, close its pending confirmation
  or sign-in panel. An already submitted request can cause that refresh.
  Wait for its receipt before reporting success or offering another attempt.
- **Empty & refresh:** Display cached accounts/quotas immediately and refresh
  on open, foreground return and confirmed changes. After a confirmed change,
  refresh the available models and default selection together. When returning
  from Subscriptions to Settings or directly to Chat, refresh both values
  even if the app missed a change notification from another device. Keep
  the last authorized selection through a failed refresh, even after reopening
  the app, until a successful refresh updates it. A newer account change still
  triggers a refresh if an earlier read fails. Never infer the default from
  the list of available models.
- **Connect account:** In the empty state, `Connect account` opens
  the provider picker (rows led by `20dp` provider marks). In a populated
  list, end each eligible provider card with a full-width `Connect account`
  row, even before its first account.
  Use a leading `add` icon, no chevron and one tap target for the entire row.
  Include the provider in the accessible name. At ten accounts for that
  provider, keep the row disabled and show `You’ve reached the 10-account limit.`
  as supporting text. Announce the reason with the row. Clear it and restore
  the action when the count drops below ten.
- **Authorization:** Open one adaptive panel titled by action and provider.
  Explain that signing in with a different account replaces the selected
  connection. Open the sign-in URL using [External links](../shared/layout-and-navigation.md#external-links).
  For ChatGPT show a selectable monospace `titleLarge` verification code
  and poll at the supplied interval. If a new sign-in replaces the session,
  stop polling, remove the old code and offer `Try again`.
  For Claude and Google AI use a labeled
  sensitive field for the authorization code or final redirect URL respectively.
  Keep secrets out of saved state. Confirm only on a successful server receipt.
  While the session starts, show a small `OnSurfaceVariant` spinner beside a
  `bodyMedium` `OnSurfaceVariant` line (iOS `OkouLoadingRow`).
  Use the panel Snackbar for browser launch failures. Keep rejected input in
  the focused field with a supporting error. For Claude also offer
  `Restart sign-in` in the browser action slot because a rejected grant can
  end that session. Allow restarting expired authorization for each provider.
- **Limits:** One full-width `OkouUsageMeter` per window, shortest first, as on
  iOS: the name in `bodyLarge` (`5-hour limit`, `Weekly limit`, `Fable weekly
  limit`), what is left in tabular `bodyMedium` (`64% remaining`, `Limit
  reached` at zero), a `6dp` (`OkouControl.meterHeight`) round-capped bar on a
  `nested-fill` track, and the reset time in `bodySmall`. The bar is
  `OnSurface`, the status orange at `<= 25%` and `Error` at zero, and the words
  take the bar's color. Each meter reads as one element with its progress.
  - A reset under a day away counts down (`Resets in 2 hr, 10 min`, refreshed
    each minute, `Resets soon` in the last one); within a week it names the
    weekday and time (`Resets Tue 12:00 PM`); later it names the date.
  - Show overall shorter + weekly windows (a zero overall weekly window implies
    `Limit reached` in shorter and model-scoped weekly windows, while a zero
    model-scoped weekly window leaves overall windows intact).
  - Show the window's name with `Usage unavailable` when its value is missing
    (reserving `Limit reached` for confirmed zero); display provider credits
    separately using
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

Shown under `Models` directly below `Subscriptions` (`20dp` `monitoring` icon)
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
    animated inline `nested-fill` detail strip (`14dp` corners, iOS
    `nestedFill`) with interval label, totals, cache rate, `close` button, and
    up to 4 models + overflow (or `No usage in this interval.`).
- **`By model` breakdown:** Ordered by descending total tokens; each row shows
  a `10dp` swatch, wrapping model label (including ` (Fast)`), `In · Out ·
Cache`, total tokens, and `Cache <rate>` (stacking via the shared rule).
  Tapping a row toggles segment highlight in the chart; the highlighted row
  takes the `state-selected` layer, which reads on the white card in both
  themes.
- **Empty states:** Show `No active billing period for subscription token
usage.` when `Billing period` has no active period, or `No subscription token
usage in this time range.` when totals are zero—omitting the chart and `By
model` card in both cases.

## Credit balance

Read-only child Settings page opened from the Workspace Settings group (with no
Web handoff or purchase actions). Lead with `Okou credits in “<workspace>”`,
then display separate **Personal usage pack** and authorized administrator
**Workspace balance** Settings group cards (removing administrator cards on
confirmed access loss).

- **Balance cards & breakdown:** Each card opens with `headlineSmall` Medium
  tabular balance and `credits` unit, a proportional `8dp` segmented bar (`3dp`
  gaps, pill outer caps, omitted at zero balance) using the registered
  [12-color categorical palette](../shared/foundations.md#color-exceptions), and
  breakdown rows with `10dp` circular swatches and end-aligned tabular credits
  using [shared read-only stacking](../shared/components.md#read-only-detail-cards)
  (showing zero only when confirmed).
  - _Personal usage pack:_ Show `Purchased credits` and `Bonus credits` with the
    earliest expiration date beneath each category when active grants exist.
  - _Workspace balance (administrators):_ Distinguish `Team plan`, `Pro plan`,
    `Free plan`, `Promotional`, and `Pay as you go` separately with their
    category descriptions (distinguishing current-plan vs. previous-plan
    leftover credits). When auto-recharge is enabled or paused after consecutive
    payment failures, show a read-only `Auto-recharge` status row beneath a
    divider (`On` with its configured recharge threshold and amount when
    present, or `Paused` in `Error` Medium when paused after consecutive payment
    failures).
- **Credit additions:** Whenever active credit grants exist, they follow the
  balance they belong to as their own `Credit additions` card, one row per
  grant. Each row displays
  the source label and added credits (`+amount`) on the primary line, issue date
  with expiration date (or `Never expires` for non-expiring top-ups) and
  `<remaining> left` on the secondary line (stacking cleanly under the shared
  read-only stacking rule), and an optional supporting note (`<amount> credits
covered a previous overdraft.`) when an earlier overdraft was offset.
- **Member balances (administrators):** In multi-member workspaces (more than
  one confirmed member), a navigable `Member balances` row (`group` icon) has
  its own card after the personal ones. Tapping pushes a read-only
  `Member balances` child page showing one Settings group card per workspace
  member (including zero-balance members): `40dp` circular monogram avatar
  (using the registered categorical palette and contrast ink), member name and
  email (omitting duplicate email), `headlineSmall` Medium tabular balance,
  proportional segmented bar with `Purchased · Bonus` summary (or `No active
usage pack credits` at zero), and—when the member has active grants—a
  row-owned expandable `Credit additions` disclosure row (a `16dp` `expand_more`
  that turns on the same spring as the rows open). Confirmed loss of administrator access
  clears cached member balances, exits `Member balances` back to `Credit
balance`, and hides administrator cards.
- **Cache & refresh:** Restore persisted personal usage-pack and administrator
  workspace balance snapshots immediately, keep administrator member balances
  and the member directory strictly in the ten-minute memory cache, refresh on
  open and foreground return, and show `Couldn’t refresh the balance. Showing
the last loaded balance.` in a Snackbar only when cached page content remains
  visible on refresh failure.

## Credit usage

Open this read-only page from the `Credit usage` row (`history` icon) directly
below `Credit balance` in the Workspace group on Settings Overview. Back returns
to Settings Overview.

- **Scope, tabs & filters:** Lead with `Credit usage in “<workspace>”`. For
  administrators, show a Material 3 `PrimaryTabRow` switching between `My usage`
  and `Team usage` (omitting tabs for non-administrators; confirmed loss of
  administrator access clears team snapshots and returns to `My usage`). The
  tab row has no band of its own on the grouped ground (transparent container)
  and draws its selected label and indicator in `OnSurface` (unselected
  `OnSurfaceVariant`); iOS uses a segment control here, Android keeps tabs.
  Below tabs, show the shared single-select `FilterChip` strip (`Today`,
  `Yesterday`, `Last 24 hours`, `Last 7 days`, `Billing period`), defaulting
  independently to `Today` on `My usage` and `Billing period` on `Team usage`
  and resetting on leaving Settings. Backed by the
  [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
  keyed by tab, range, and confirmed Settings time zone (`Couldn’t refresh
credit usage. Showing the last loaded usage.` on refresh failure).
- **Summary & kind legend:** Inside one Settings group card, lead with
  `headlineSmall` Medium tabular total credits, thread or member count, and a
  wrapping legend (stacking vertically under the shared read-only rule) of `8dp`
  swatches for the five usage categories (`Models`, `Images`, `Videos`,
  `Connectors`, `Other`) using the registered 12-color categorical palette.
- **Usage rows & automatic paging:**
  - _My usage:_ Separate rows by `1dp` dividers; each row shows a `40 × 40dp`
    `message-square` logo tile (iOS `OkouLogoTile`: `state-hover` fill, hairline
    `OutlineVariant` edge, corners `27%` of its size), thread
    title (`(untitled)` when unnamed, `Unavailable thread` in `OnSurfaceVariant`
    when non-navigable), localized date and tabular credits (stacking via the
    shared read-only rule), and a `6dp` full-pill relative-magnitude stacked
    kind bar on a `nested-fill` track. Load additional pages automatically near
    the scroll tail without pagination buttons (a small `OnSurfaceVariant`
    spinner while loading), showing `Couldn’t load more` at the tail after
    bounded failure.
  - _Team usage (administrators):_ One row per member showing a `40dp` circular
    monogram avatar, member name and email, tabular credits, and the same `6dp`
    relative-magnitude stacked kind bar.
- **Breakdown detail panel:** Tapping any thread or member row opens the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  displaying a `Total credits` card, then one card of provider rows per category
  under the category's name and total, using the same formatting rules as
  [conversation credit usage](conversation.md#credit-usage). Navigable threads
  include an `Open chat` action that closes Settings into that chat (failing
  closed with feedback if the chat is no longer accessible).
- **Empty states:** Show `No usage in this billing period.` or `No usage in this
time range.` with `Credits you spend in threads show up here.` (`Credits your
team spends in threads show up here.` on `Team usage`), or `No active billing
period.` with `Team usage appears once a billing period starts.` when `Team
usage` has no active billing period. Each is the iOS empty state below the
  filters, not a card: the `history` glyph on a soft circle, the title and the
  description centred.

## Verification

- Verify Model panel company groups, the form for `Okou` alone, the effort
  picker, conditional Speed with its cost note, and focus fallback.
- Verify Subscriptions switching spinner, hidden-identity TalkBack labels,
  overall vs. model-scoped weekly limit propagation, `< 24h` reset expiry
  `Error` highlight, and idempotent reset confirmation.
- Compare a limit meter at `80%`, `20%` and `0%` with iOS `OkouUsageMeter` in
  both themes: ink, orange and red fills on the nested track, the words colored
  with their bar, and TalkBack still reading each window's progress.
- Tap the trailing space on a `Connect account` row and verify the provider.
  Check the disabled row and its explanation at ten, another provider still
  available, and recovery after disconnecting one account.
- Verify the empty picker, gated Google AI, repair, browser
  return, cancellation, expiry, code rejection, and removing a standby,
  active or last account. Check independent menu and row targets at
  `320dp` with large text and both themes.
- Disconnect the last account elsewhere while Subscriptions is open. Return
  to Settings and verify the new default, including after a failed save.
  Check that a late refresh cannot overwrite a newer confirmed edit or
  restore an unavailable model when the picker and periodic refresh overlap.
  Also disconnect a different provider while keeping the same default.
  On a cold start, open New chat before the initial sync completes and check
  that the page response confirms the model without overriding an edited draft.
- Verify Model usage chart scrubbing/keyboard selection, `By model` highlight
  toggle, and empty billing-period/zero-usage states.
- On Model usage and each Credit usage tab, pause while a refresh failure
  Snackbar is visible. On return, keep the last loaded usage and show another
  Snackbar only if a new refresh fails.
- Verify Credit balance and Credit usage are sibling entries on Settings
  Overview. Credit balance has no Credit usage row. Back from Credit usage
  previews and returns to Settings Overview.
- Verify Credit balance read-only presentation (no Web link), segmented bars,
  tier-specific `Team plan` / `Pro plan` breakdown, `Never expires` and
  overdraft notes, Auto-recharge `On` and `Paused` (`Error`) states, admin
  `Member balances` child page (zero-balance members, expandable additions,
  single-member hiding, and revocation exit), and `320dp` / `200%` stacking in
  light and dark themes.
- Verify Credit usage admin `PrimaryTabRow` vs. member tabless view, independent
  range defaults, ten-minute cache and time-zone refresh, automatic scroll-tail
  paging (`Couldn’t load more`), breakdown adaptive panel with `Open chat`
  (navigable and unavailable fail-closed), and empty states across light/dark
  and `320dp` / `200%` font scale.
