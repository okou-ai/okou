# Models

## Model panel

Open from the composer or failed-reply recovery, and from `Default model`
(`brain`) in Android [Settings](settings.md#settings-layout). Keep available
choices and the confirmed member default in sync across surfaces and devices.
Preserve explicit draft and conversation overrides.

- One grouped card leads with `Model`. Offer `Thinking effort` and `Speed` only
  when supported by the chosen model. Built-in `Okou` has only the model row.
- `Model` opens `Chat models`. Show `Okou` first without a header, then one
  card per provider. Label groups with the available CLI name and version or
  the provider name. Use decorative monochrome vendor brand marks (`OpenAI`,
  `Anthropic`, `Google Gemini`) tinted to content color: `18` inside composer
  toolbars, `16dp` on Android / `20pt` on iOS in Model list provider section
  headers, and `20` beside Subscriptions headings (for image-generation vendor
  marks, see [Built-in tools and image model](settings.md#built-in-tools-and-image-model)).
  Built-in `Okou` renders at `20dp` tinted `PrimaryAction` amber in Android's
  composer toolbar and `18pt` monochrome in iOS's composer toolbar. Mark
  selection with a trailing check. Choosing returns to the form.
- Disable `Plan restricted` choices. Keep `Reconnect required` choices
  selectable so the member can repair access.
- Offer supported effort values. Show `Standard` and `Fast` on eligible
  subscriptions with the cost note for both choices.

When the catalog provides a positive Fast multiplier, show `Fast mode uses
X× your ChatGPT subscription allowance.` Otherwise, show `Fast mode uses
more of your subscription allowance.` A change to the multiplier alone keeps
the selected speed and keyboard focus.

Switching models resets `Speed` to `Standard` and restores the prior supported
`Thinking effort` when returning to a previously chosen model.

### Platform differences (Model panel)

**Android** uses the trailing model mark or
[Add to chat](composer-tools.md#add-to-chat) when space is tight. Hide the entry only
when `Okou` is selected and confirmed as the sole choice. While choices are
unknown, show the last confirmed default, disable the entry and announce
failure. Explain `Okou chooses an available model` and put the Fast note below
the card. In both the default and chat pickers, group Grok models under the
Grok mark and CLI label only when returned in the catalog. Use each model’s
availability, effort and speed options.

Save changes immediately with the panel open. Keep the pending selection
visible while choices refresh. If the updated list removes or restricts a
model before it can be saved as the default, restore the last confirmed
default. Revert only failed edits with feedback in the panel or at the source.
If the focused picker disappears move focus to `Model` or Back.

**iOS** places the mark before the mic outside one-line mode and recording. Use
Okou or provider artwork, `cpu` when unknown and a `circle-alert` badge for
attention. Preserve half height when pushing `Chat models` from
`Model settings` and scroll to the selection. Show `Okou credits` for built-in
choices and the cost note in the speed menu. Use the same provider mark in the
composer, model list and Subscriptions, including Grok. Use catalog names,
versions, effort choices and defaults. Offer `Standard` and `Fast` when the
selected subscription model advertises `priority`. Grok 4.7 uses one model
entry with independent speed and effort choices. Grok 4.6 and 4.5 have no
speed menu. Use the generic Fast note for Grok and reserve the ChatGPT
multiplier for Codex. A restricted model is disabled. A model needing
reconnection can open sign-in but cannot be used for a send or saved as a
new default. Omit unknown providers and unsupported routes.

`Done` commits the full draft, closes with a selection haptic on success and
retains edits with the error above the button on failure. Close or swipe to
discard. For a new chat differing from the default, offer
`Set as default for new chats` below the form.

Use an inline `Reconnect your subscription to use this model.` with `Reconnect`
when supported, `This model is restricted by your plan.` or
`This model is unavailable. Choose an available model before sending.` If
linking is enabled, end the list with `Connect <provider>` for unlinked
eligible providers and `Manage subscriptions`.

## Subscriptions and limits

Open from [Settings](settings.md#settings-layout), failed-reply recovery or
`Manage subscriptions`. Group personal accounts in the order ChatGPT, Claude,
Google AI and Grok with a `20` monochrome mark per provider.
Hide Grok’s connection entry when new connections are disabled. Keep linked
accounts visible for switching, reconnection and removal. When email is absent,
use the verified account label if available.

### Account cards

Use one grouped card per account. Show email or workspace name on a
middle-truncated line, the plan in a quiet capsule and a separate overflow
menu. Omit missing identity text and raw identifiers. Keep a distinct
accessible name for each account. Show known accounts on entry and refresh on
return or confirmed changes.

- On **Android**, tap the header to activate an account. Both active and
  standby headers share `GroupedRow` (showing selection solely with a trailing
  check or spinner announcing `Switching…`). On failure show
  `Couldn’t switch accounts.` The `ellipsis-vertical` menu offers `Reconnect`
  and `Disconnect`. `Connect account` opens a provider picker when empty or
  follows each eligible group with a `plus`. At ten per provider disable adding
  with `You’ve reached the 10-account limit.`
- **iOS** groups `ChatGPT / Codex`, `Claude Code`, `Google AI` and `Grok`. Show
  the selectable email, falling back to the account label or workspace name.
  Show `Active` by the plan or `Connected` if all details are
  absent. The `ellipsis` menu offers `Use account` for standby, `Reconnect`
  when supported and destructive `Disconnect`. Use
  `Runs use the active account of each provider. Pull down to refresh usage.`
  Under `Add account` offer `Connect ChatGPT / Codex`, `Connect Claude Code`
  and, when new Grok connections are enabled, `Connect Grok`. Apply the same
  rule to the model list. Turning off new Grok connections keeps existing
  accounts, usage, switching, reconnect and disconnect available.

On expiry replace meters with `Reconnect required` in error red and a separate
`Reconnect` action. Disable Android account selection. Add the iOS footer
`Okou can't read usage or run tasks with this account until you sign in again.`

Confirm disconnect with its effect on future runs. In-progress runs and the
provider subscription continue. Close an unconfirmed action if the account
disappears or its displayed identity changes. Signing in with another account
replaces the selected connection.

### Sign-in

Open [provider sign-in](../shared/layout-and-navigation.md#external-links) from
the panel. Keep sensitive input temporary. Confirm only a successful
connection. An expired or replaced session clears its code and offers a fresh
sign-in.

- **ChatGPT** shows a compact loading row, then a selectable monospace
  verification code. If ChatGPT reports a regional restriction while connecting
  or reconnecting, stop waiting for approval, hide any code and show
  `This subscription is unavailable in your current region.`
  Offer `Try again` on Android or `Start again` on iOS.
- **Grok** uses the same selectable device code and browser handoff as
  ChatGPT. Keep the code available on return while approval is pending.
  Dismissing sign-in cancels the session. Clear the code on completion,
  cancellation, failure, expiry or workspace change. On Android, offer
  `Try again` on denial or expiry. On iOS, offer `Start again` on failure
  or expiry.
- **Claude** asks for an authorization code. Android also accepts a final
  redirect URL for Google AI. On Android retain and focus rejected input with
  supporting error text, offer `Restart sign-in` for Claude and show browser
  failures in the panel.
- **iOS** treats the Claude code as a one-time credential. Clear it on failed
  submission and show the error in red. This exception to
  [input preservation](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  applies only to that credential.

### Allowance meters

Order windows shortest first. Each accessible unit combines the name
(`5-hour limit`, `Weekly limit` or `<Model> weekly limit`), tabular percentage
remaining, `6`-high rounded bar on `nested-fill` and reset time. Style the bar
and value in `OnSurface` normally, warning orange at `<= 25%` remaining, and
`Error` red at limit.

- Show `Limit reached` only for confirmed zero. An exhausted overall weekly
  allowance covers shorter and model-specific weekly windows. A model-specific
  limit leaves overall windows unchanged.
- Use `Usage unavailable` for missing values. On iOS include any known future
  reset. Count down by minute within a day, using `Resets soon` in the final
  minute. Otherwise show weekday and time or a later date. Drop expired windows
  on refresh.
- For Grok, show the reported `Weekly limit` or `Monthly limit`, observation
  time and next reset. Keep the last confirmed data visible while refreshing.
  On Android, show the observation time even when a percentage is unavailable.
  On iOS, show `Usage out of date` after the reset until a new observation
  arrives. Grok has no reset credit action.
- Show `Updated …` once below observed windows. Follow with any available
  provider credits in
  [read-only cards](../shared/components.md#read-only-detail-cards).

### Usage resets

These rules cover Subscriptions and failed replies. For a request in an
assistant message, follow [Subscription reset in chat](conversation-approvals.md#subscription-reset-in-chat).

Offer `Reset usage` from Subscriptions or [failed-turn recovery](conversation.md#failed-replies-and-recovery)
to eligible active or standby Codex accounts with at least one reset credit.
Show the account (omitting identity when neither name nor email is available),
usage windows, renewal times, and remaining resets; explain ineligibility for
other providers or reconnect-required accounts. Confirm the account,
irreversible action, and single-credit cost. Require fresh confirmation after a
change in identity or eligibility. Update a changed count in place while
eligible. One confirmation consumes at most one credit. Refresh limits without
switching accounts and keep the result visible.

- **Android** shows `Resets available` with count and tabular expiry (using
  `Error` Medium when expiry is `<= 24` hours) in Subscriptions, disabling the
  action as `Resetting…`, returning focus to the action (or account row if
  exhausted / `Reconnect` if needed), and updating quietly on success. In
  failed-turn recovery, offer `Reset usage and continue`; for uncertain results
  offer `Check original reset` (`Checking the original request…`) and
  distinguish an already redeemed request. Continue the turn only if no newer
  message arrived after it; otherwise show
  `Usage reset. Sent messages will continue as usual.`
- **iOS** shows `N left`, `Credits expire …` in the footer, and
  `Use one reset credit` in confirmation under Subscriptions. In recovery, use
  `Reset · N left`; the `Reset subscription usage` card (`refresh-cw`) opens
  `Reset usage` with provider, plan, account details, `View on Web`, and `Reset
  usage` (`Check status` on error or `Done`), distinguishing `Subscription usage
  window reset.`, `Nothing to reset right now.`, `No reset credits remaining.`,
  and `This reset link was already redeemed.`

## Model usage

Show `Model usage` (`chart-no-axes-combined`) when subscription token usage is
enabled. On confirmed loss of access clear the data and return to Settings
focused on `Subscriptions`. Use [usage filters](settings.md#usage-filters). On
failed refresh with results show
`Couldn’t refresh model usage. Showing the last loaded usage.`

Show total tokens and cache hit rate in a
[read-only card](../shared/components.md#read-only-detail-cards) with tabular
values, `In · Out · Cache` and a ratio to one decimal place or `—` at zero
input. Use the [categorical palette](../shared/foundations.md#color-exceptions)
for the stacked chart. Round top segments by `3` and keep nonzero bars at least
`2` high. Thin labels to fit and mirror bar order in RTL.

Select an interval by tap, horizontal scrubbing without stealing vertical
scroll, or keyboard arrows, Enter, Space and Escape. Show an inline
`nested-fill` strip with `14` corners, interval, totals, rate, close action and
up to four models plus overflow or `No usage in this interval.`

Order `By model` by descending total. Pair a `10` swatch and wrapping name
including ` (Fast)` with `In · Out · Cache`, total and `Cache <rate>`.
Selecting a row toggles its chart highlight and `state-selected` row treatment.

Replace both chart and breakdown with
`No active billing period for subscription token usage.` or
`No subscription token usage in this time range.` as appropriate.

## Verification

- Check restricted and reconnectable choices, effort restoration and Fast cost
  labels.
- Check independent defaults and drafts, dismissal and failed save recovery,
  including a pending default that becomes unavailable.
- Verify account selection, identity changes, reconnect and disconnect with
  new connections enabled and disabled.
- Check accessible feedback for expired and rejected codes. Verify that a
  regional restriction shows the reason even before a code is issued.
- Distinguish missing, stale and depleted weekly or monthly allowances.
  Confirm the single reset cost for eligible accounts.
- Verify filters, keyboard chart navigation, RTL, large type and removal of
  access.
