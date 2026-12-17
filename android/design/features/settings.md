# Settings and appearance

## Settings layout

Open from Settings in the Home toolbar, or from More when Update is visible.
Lead with the active workspace and Credits, then
the grouped settings in the order below. Use a switch for direct toggles
and a matching child page or panel for multi-value settings. Back restores
the previous scroll and originating focus. Closing Settings preserves the
workspace page, draft or conversation.

The Web action in `Account and security` follows the shared
[external link rule](../shared/layout-and-navigation.md#external-links).

| Group       | Contents                                                                                                                                    |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Workspace   | Workspace logo and name open the shared switcher. Credits opens scoped balance. Successful switching goes to the new workspace list.        |
| Model       | Default Model, Model Accounts, and (when `usageSubscriptionTokens` is enabled) Model usage for the current member and workspace.            |
| Tools       | Built-in tools, including the image generation model. Omit this group when Built-in tools is unavailable.                                   |
| My Okou     | Personal Instructions and Proactive services.                                                                                               |
| Appearance  | Display mode and palette.                                                                                                                   |
| Region      | Language and time zone.                                                                                                                     |
| Account     | Account and Security, Email Updates. Show signed-in email, Web security entry and native sign-out confirmation.                             |
| On this device | Notifications, App Update, and (when `_debug` is enabled) Developer options. App Update shares state with the Home entry and update detail. |
| About       | Open source licenses. Always available, including during workspace startup and after a workspace read failure.                              |

Use 720dp maximum content, 24dp side insets, scrollable body and shared
`TopAppBar` `titleLarge` (22/28sp) subpage title. Group cards use
`SurfaceContainerLow`, 1dp `OutlineVariant`, 16dp corners, 24dp between groups,
and `titleSmall` (14/20sp, weight 500) group labels 8dp before their card.
Workspace row has a 40dp avatar, 12dp icon gap, `bodyLarge` (16/24sp) name and
`bodyMedium` (14/20sp) scope. Standard rows have 56dp one-line or 72dp
supporting-text minimum height, shared [ListItem padding](../shared/components.md#list-rows),
20dp leading icon and default 24dp trailing chevron. Title is `bodyLarge` (16/24sp, weight
400), value and supporting text `bodyMedium` (14/20sp). Align value at end or below title
at narrow widths and large text sizes. Preserve disabled value and position.
Use the [shared disabled content treatment](../shared/components.md#press-hover-and-selection)
for every text and icon slot, at 38% `OnSurface` on the existing row surface.

Use 20dp Material Symbols Outlined. Use `memory` for default and image
models, `account_circle` for model accounts, `monitoring` for model usage,
`verified_user` for security,
`paid` for credits, `auto_awesome` for proactive features, `wb_twilight`
for Morning Brief, `lightbulb` for suggestions, `notifications` for device
notifications, and `code` for the Developer options entry. Build commit has no
leading icon and retains its trailing `open_in_new` icon. Account and Security's
Web management row uses the same external-link marker. The title identifies each setting.
Each 24dp circular swatch shows its palette's solid `Primary` color in the
current display mode. Keep 8dp gaps and use one column when constrained.
Use the [shared switch and choice layouts](../shared/components.md#switches-and-single-choices)
with system Back and motion. Keep setting row size and focus during changes.
Full-page settings move with their own toolbar. Overview and Developer Options
retain their own scroll positions after visiting a child. Personal Instructions
opens as a sheet over Overview and shares the underlying Overview scroll position.

Open Proactive services from My Okou. Lead with the current workspace scope
and show one Settings group with the rows below in order. Include Suggestions
when eligible. Keep any required time zone repair by the schedule controls.
Use 20dp Material Symbols Outlined, standard dividers, and the shared
row-owned Material 3 Switch for on and off states. Titles and supporting text
wrap. Keep controls reachable by touch and keyboard and restore the
originating row and scroll on Back.

| Row            | Icon            | Supporting text                                 |
| -------------- | --------------- | ----------------------------------------------- |
| Morning Brief  | `wb_twilight`   | Use the current schedule status and guidance.   |
| Suggestions    | `lightbulb`     | Use the current schedule and delivery status.   |
| What’s new     | `newspaper`     | Get updates about new Okou features in For You. |
| Offers         | `sell`          | Receive offer cards in For You.                 |
| System updates | `notifications` | Receive system announcements in For You.       |

If the confirmed settings for periodic checks and card delivery differ
and no change to Suggestions is pending, show a navigable Suggestions row
with the value `Partially enabled` in place of the switch. The row opens
the shared single-choice panel with neither option selected. Above the
choices, explain which setting is on.

- Checks only — `Currently only checks content and updates your profile.`
- Card delivery only — `Currently only delivers suggestion cards.`

Opening or dismissing the panel makes no change. Choosing `Turn both on`
or `Turn both off` closes the panel and requests the same value for checks
and card delivery in one update. Show the chosen switch state immediately
and keep it when both values are confirmed.

Read-only detail groups use 16dp inner padding, 8dp between fields and
`bodyMedium` (14/20sp) labels and values in `OnSurface`. Align values at the end,
using tabular digits for numbers and times. When the card is narrower than
312dp or font scale exceeds 1.3, put each value below its label, aligned at
the start. Share this rule across device checks, provider credits, reset-credit
counts and credit breakdowns. App Update follows the same setting-row rule
instead of a separate threshold. Preserve meaningful identity icons and
interactive controls; individual technical details do not repeat decorative icons.

## Preference defaults and scope

| Preference                          | Default and confirmed effect                                                                                                                                                                                                                                                                                                            |
| ----------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Display mode and palette            | Follow system and Okou default palette. Apply local appearance immediately to the current member's workspace. Eight palettes each have light and dark schemes. Other devices apply Follow system using their own system appearance.                                                                                                     |
| Language                            | Supported device language or English. Apply immediately without losing route, focus or input. Preserve already produced content. Server uses confirmed language for later tasks that need it.                                                                                                                                           |
| Time zone                           | Device zone, or server default if unusable. Prefill a new automation with it, while allowing override. Saved rules retain server scheduling. If the zone save succeeds but Morning Brief repair fails, keep the zone and show `Time zone saved. Couldn’t update the Morning Brief schedule.`.                                           |
| Default model and advanced settings | `Okou`, the model's default effort, and standard mode. New chat uses saved default where there is no explicit draft choice. A current conversation and active run keep their own settings.                                                                                                                                              |
| Built-in tools and image model      | Available tools without a saved off value are on. Use the directory default after the server confirms the image preference is unset. Save separately for this member's future tasks.                                                                                                                                                    |
| Morning Brief and Suggestions       | Available features are off without a local record. Follow confirmed eligibility and schedule. Morning Brief needs a saved zone. Changing Suggestions turns periodic checks, profile updates and new card delivery on or off together. Existing content stays readable. |
| For You card sources                | What’s new, Offers, and System updates are available to workspace members. Scope values to the signed-in member and workspace. Each defaults to on when the server confirms the preference is unset. Off stops later cards and unread alerts from that source. Already-delivered cards remain in For You. |

Show workspace management, billing, invoices, wallet and detailed credit
records via their existing Web scope and roles. Android sends from the
composer's Send action. Use server-returned eligibility and capability.

## Synchronization and feedback

Restore local scoped preference values or the specified defaults at
first presentation. Fetch following initial access, when entering a
workspace for the first time or once due, and every ten foreground
minutes. On foreground return fetch once if due. Coalesce per workspace.
Keep local values when a read fails. The whole Settings visit, including
subpages and panels, pauses periodic reads and invalidates unapplied
ordinary read results. Independent visible reads for accounts and quota,
balance, and mail still use their own boundaries.

Apply edits optimistically and keep ordinary pending preferences in
memory until confirmation. Preserve pending preferences when switching between
workspaces in the same sign-in or recovering from temporary unavailability.
Discard them when the sign-in ends, or for any workspace whose access is lost.
Persist appearance edits immediately.
Coalesce consecutive writes of one option to the latest remaining value.
Settle only the submitted edit and preserve subsequent edits. Bounded
retry applies to safe failures. On refusal, exhaustion or unknown result
restore the latest confirmed value, or product default without one.
Follow the [shared write rules](../shared/state-and-feedback.md#write-results-and-reconciliation).
Show one source Snackbar, for example `Couldn’t confirm the time zone change.`
Appearance keeps its current local value after sync failure and shows
`Couldn’t sync appearance. Applied it to this device.`. Continue ordinary readback. Resume due fetch
after leaving Settings and settling active writes. A newer authoritative
result supersedes an obsolete retry. Restore confirmations and local
appearance after restart and continue normal sync.

For You source reads run when Proactive services opens and on foreground
return, once the active workspace scope is available. App entry can proceed
independently. Restore confirmed values for the active member and workspace and
keep them actionable during refresh. Share the source read with the
Suggestions delivery check. With no cache, reserve each row and show its
static skeleton at 250ms using the shared ListItem padding (16dp horizontal,
10dp vertical) and the supporting-text row minimum. After terminal read
failure, keep each unavailable row in place with its title and
`Couldn’t load this setting.` and wait for the next ordinary read. With a
confirmed value, keep the switch and use the Proactive supporting-text
refresh status `Couldn’t refresh. Showing the last loaded setting.`

Update each source switch immediately and save only that source. Serialize
and coalesce rapid choices for the same source to the latest remaining
value. Keep sibling switches and schedule settings independently usable
while reads, writes, or retries are pending. Confirm only the submitted
source from its save receipt and persist confirmed values only.
Suggestions continues to update its own schedule and delivery together.
Use bounded retries for attempts known to be unexecuted. On refusal,
retry exhaustion, or an unknown outcome, restore only the affected
source to its latest confirmation, preserve later choices, and continue
ordinary readback. Name the affected source in one actionless Snackbar
using the [shared feedback pattern](../shared/state-and-feedback.md#error-copy-and-formatting),
for example `Couldn’t confirm the change to Offers.`

Refresh the [For You summary and visible cards](for-you.md) after a confirmed
source change. Local saves and workspace feed notifications use the same
synchronization path.

## Personal Instructions

Open the adaptive editor for this member and workspace. Use memory cache
for confirmed text and version, valid ten minutes after read or save.
Read on each open. Show valid cache immediately, reserve the full
editor region otherwise and use ordinary loading/terminal failure.
A refresh with available text preserves it and uses the panel Snackbar
on final failure. Expiry while editing preserves the open content.

Use a state-based multiline Material 3 `OutlinedTextField` with
`TextFieldState`. Its minimum height is the larger of 112dp and two
scaled lines of 24sp body height plus frame, outline and padding.
Use the [shared Markdown heading roles](../shared/components.md#type-shape-and-accessibility).
Style H1 in `titleLarge` (22sp) bold and H2–H6 in `titleMedium` (16/24sp,
weight 700, 0.15sp letter spacing). Apply heading styles, emphasis, quote,
strikethrough, underlined links (including struck-through links), and
monospace for code and task-list markers (`[x] ` and `[ ] `) through
`OutputTransformation`. Preserve all characters, line breaks,
spaces and offsets. Image syntax remains editable text without media
fetch. Keep original draft, selection, composition, cursor and scroll
together during save and readback.

Use shared [edit baseline and discard](../shared/state-and-feedback.md#editing-and-saving).
Save is eligible only for a real difference against the latest
confirmation, including clearing existing Instructions. Submit the
current complete text. Display `Saving…` in the original action and
disable duplicates while retaining keyboard focus on that action.
In the discard dialog, `Keep editing` restores the editor's focus,
selection, scroll, and keyboard visibility from before the dialog.
Update the confirmation and close to the Personal
Instructions row on success. On failure, including missing response,
end that attempt according to ordinary write rules and keep edit,
selection and last confirmation. Show `Couldn’t save. Your changes are kept.` in the
same field supporting line and restore Cancel and eligible Save.
Background reads use the same edit comparison. At compact height use
full-screen scrollable editor with reachable Save and Cancel.

## Model panel

Use the same adaptive panel from settings and chat. Show eligible models
for the current workspace member. Plan-restricted models remain disabled
with `Requires a different plan`; models whose linked subscription
requires reconnection stay selectable with `Reconnect required`
supporting text. When the catalog confirms `Okou` is the only selectable
model, hide the entry once it is selected. Keep the entry visible for a
saved specific model so the user can return to `Okou`. The built-in `Okou`
option shows `Okou chooses an available model` as supporting text and has
no advanced section. If the catalog is unknown, use a confirmed value or
decorative placeholder and hold the entry disabled. On a terminal failure
in this state, announce the supporting status in the disabled entry. Keep
usable choice content on refresh and apply shared failure rules. In Settings,
wait for the `Okou` preference to be confirmed before hiding the entry. Keep
an open picker available until the user dismisses it.

| Area             | Native component and values                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| ---------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Model options    | Shared panel or compact full screen, fixed heading and one scrollable body. Use 56dp or 72dp minimum row height for one or two lines, 12dp corners, shared [ListItem padding](../shared/components.md#list-rows), a leading 20dp monochrome provider brand mark (`Okou`, `OpenAI`, `Anthropic`, `Google Gemini`), and a 12dp icon gap. Keep the flat ungrouped radio-row layout. The decorative mark inherits the row supporting content color (`OnSurfaceVariant` unselected, `OnSecondaryContainer` selected, 38% `OnSurface` disabled). Name is `bodyLarge` (16/24sp, weight 400) with `bodyMedium` (14/20sp) supporting text. Trailing default Material 3 `RadioButton` uses a 20dp mark and row-owned single action. Unselected is `OnSurfaceVariant`, selected mark theme accent, disabled 38% `OnSurface` with selection retained. Use shared selected background and independent 2dp focus. |
| Advanced group   | 8dp after model rows, 1dp theme divider, 8dp inner top. Omit the group and divider for `Okou`. Preserve focus and selected row on model change. Adjust height from the same bottom or center using shared motion only when needed. Compact fills the same frame, and reduced motion updates immediately.                                                                                                                                                                                                                                                               |
| Reasoning effort | Default discrete Compose Material 3 `Slider`, reusing thumb, track, ticks, color and state/keyboard interaction. Reference 16dp track, 44dp tall × 4dp resting thumb and at least 48dp touch height. Active `Primary`, inactive `SecondaryContainer`, ticks use the opposite segment role. Steps reflect only supported effort values. Two values are endpoints only. One value shows a label without slider.                                                                                                                                                          |
| Slider labels    | `Reasoning effort` start and current value end above the track, first and last values below. Preview value during drag and apply once on release or new-point tap. Keyboard and accessibility actions commit each discrete adjustment, announcing its name. Failure restores latest confirmed effort with focus on slider.                                                                                                                                                                                                                                             |
| Fast mode        | Shared `Switch` and whole-row target, 72dp minimum, 12dp corners, shared [ListItem padding](../shared/components.md#list-rows), and 12dp from text to track. Title 16/24sp weight 400, supporting 14/20sp with wrap. Leave 16dp from effort. Use neutral row and 2dp focus. Keep geometry and scroll on toggle. |

Expose Fast Mode only for a specific eligible subscription-backed
model and a valid server multiplier greater than zero. Use localized
multiplier in `When on, uses X× as much of your ChatGPT subscription as standard mode` in both states.
Hide the switch and its supporting text for `Okou` or confirmed loss of
eligibility.
Read supported models, settings and multipliers from the server.

Apply each scope's saved or inherited value. Model selection keeps
the panel open and switches to standard mode for a different model
or `Okou`. Returning to a prior model restores supported prior
effort with standard mode. Effort changes preserve an eligible current
mode. Confirmed loss of fast-mode capability uses standard mode for
subsequent requests and runs. If the focused switch disappears,
focus the selected available model, otherwise Back. Scope settings
using [per-chat choices](composer.md#per-chat-settings). Default and
existing chat setting failures undo just the unconfirmed change and
show one panel Snackbar, or source page Snackbar after return. Overlay
it without affecting content position or focus.

## Model accounts and quota

Show personal workspace subscriptions in ChatGPT, Claude, then Google AI
order. Show Google AI whenever at least one linked Google AI account is
available, matching `/api/v2/models` and Web. Use the linked accounts returned
by the server to determine visibility. Keep the loading skeletons and
per-provider `No accounts connected` rows limited to ChatGPT and Claude.
Lead each provider section heading with a decorative 16dp monochrome provider
brand mark (`OpenAI`, `Anthropic`, `Google Gemini`) in `OnSurfaceVariant` with
an 8dp gap in both loading-skeleton and loaded states, keeping a single merged
heading node for accessibility.
Each provider has one `SurfaceContainerLow` card with dividers between
accounts. Headers and details share that surface in every selection state.
Use `OnSurface` for the email or name and `OnSurfaceVariant` for the plan. When
the server omits both email and workspace name (`accountEmail` and
`workspaceName` are `null`), omit the visible name line without falling back to
a numbered `Account N` label or account UUID, while retaining the numbered
fallback as the selectable row's TalkBack `contentDescription` so multiple
hidden accounts remain distinguishable. Place a default Material 3 radio in a
24dp trailing slot at the end of each header to communicate active and standby
selection without additional selection labels. Give the email or name the full
text column. Render the supporting line below the name only when a plan or
`Reconnect required` is present, allowing it to wrap for longer labels or large
text; omit it otherwise so single-line headers center cleanly inside the 56dp
minimum row. Align the header text and quota details at the same start inset.
The full header owns the radio action, ripple, and keyboard focus outline.
Tap a different header and replace its trailing radio in-place with a
centered 20dp `Primary` progress indicator (announcing localized
`Switching…` as a polite live region) immediately with stable row geometry,
order, and focus and one write per provider group. Show `Reconnect required`
in `OnSurface` regular text whenever reconnection is needed—including on an
active account—with the radio disabled in its current selection state and
an independent Web action in the details. The confirmed account owns
future runs. Existing runs retain launch configuration and any
server-scheduled continuation follows ordinary recovery.

Display scoped account and quota cache and refresh on open, foreground
or Web return. On failure restore confirmed account and
`Couldn’t switch model accounts.` via Settings Snackbar. Web connection,
reauthorization, and management actions follow the
[external link rule](../shared/layout-and-navigation.md#external-links).
An unconnected ChatGPT or Claude
provider keeps its header and `No accounts connected` with the common management link.
When no visible account remains after a read, use shared empty
`No model accounts connected` and explain that linking ChatGPT or Claude
enables quota and account choice.
Use the default `TextButton` for the Web manage or connect action.
Keep prior available data through reads, with shared first-read
and top bar feedback.

Use the provider's actual windows for remaining percentage and
renewal time. With weekly only, show weekly alone. With both, a zero
week implies zero available in the shorter window. When the server reports
model-scoped weekly windows (`subscriptionUsage.modelWindows`, such as Claude
Fable), show each window after the overall windows with its localized model
weekly quota label (`%1$s weekly quota`), remaining percentage, and own renewal
time. A zero overall weekly window also implies zero available in model-scoped
weekly windows, while a zero model-scoped weekly window leaves the overall
shorter and weekly windows unaffected. Convert used ratio where appropriate.
Use `Quota temporarily unavailable` or known renewal information
when missing and reserve 0% for a confirmed zero. If available,
display provider credits separately as amount, unlimited or unavailable.
Reset count is a separate allowance. For an eligible connected account that
confirms reset support, does not require reconnection, and has at least one
remaining reset credit, show `Resets available` with its aligned count, any future expiration
time using tabular digits in `bodyMedium` (`OnSurfaceVariant` ordinarily, or
`Error` with `Medium` weight when the remaining duration is 24 hours or less,
measured by time remaining rather than calendar day so cross-midnight
expirations within 24 hours are emphasized), and a default
Material 3 `TextButton` (`Reset usage`, at least `48dp` touch height with `2dp`
keyboard focus outline) inside the details region, separate from the selectable
account row. Hide the reset block for unsupported providers, reconnect-required
accounts, and missing or zero counts. Keep the count above the expiration and
independent action. Stack the expiration and button vertically at narrow widths
or large text sizes. Provider credits use the same label/value layout.
Both active and standby accounts can
reset without switching the active account.

Tapping `Reset usage` opens the shared confirmation dialog naming the target
account (falling back to the provider title when the server omits visible
account identity, never a numbered `Account N` label or UUID), remaining count,
consumption of one reset credit, and irreversibility.
Cancelling restores focus to `Reset usage`. Confirming dismisses the dialog
immediately and shows disabled `Resetting…` in the same measured button slot
without layout shift. Retain one per-account idempotency key across unsettled
retries in the workspace session until a definite outcome, a confirmed server
refresh showing the credit was spent or reset eligibility changed, or a terminal
not-found response settles so retries consume at most one credit. Keep the reset
write separate from the follow-up account refresh: a confirmed reset or
already-redeemed retry reconciles the cached count immediately and refreshes
quota windows without a redundant success Snackbar (any readback failure uses
the account-refresh Snackbar rather than a reset error), and
nothing-to-reset, no-credit (updating cached count to zero), or failed/uncertain
writes report Settings Snackbars. When consuming the last reset credit collapses
the reset block, animate the height transition and transfer keyboard focus to
that account's selectable row. See
[recovery reset](conversation.md#failed-replies-and-recovery).

Quota uses a 4dp determinate Material 3 linear indicator with default
`Primary` fill and `SecondaryContainer` track. Percentage and renewal
use 14/20sp with tabular digits. A single window spans the quota region.
Multiple windows use two columns per row ordinarily—with an odd trailing
window spanning the row—and stack vertically at narrow width or large text.
Keep the quota display distinct from the account selection action.

## Model usage

Show `Model usage` in the `Model` group directly below `Model accounts` with
the 20dp `monitoring` leading icon and default chevron only when the active
workspace enables the `usageSubscriptionTokens` feature switch
(`GET /api/feature-switches/enabled`). Reuse the workspace-scoped feature-switch
cache and per-visit refresh used for Developer options so reopening Settings
avoids layout jumps and cold start performs no usage reads. If a refresh,
workspace switch, or `404` response confirms `usageSubscriptionTokens` is
disabled while viewing `Model usage`, clear its snapshots, return cleanly to
Settings Overview, hide the row, and move return focus to `Model accounts`.

Open `Model usage` as a standard child Settings page with shared `TopAppBar`,
scroll state, system Back, and return-focus restoration. Query
`GET /api/usage/subscription-tokens` using the active workspace member's
confirmed time zone from `Settings → Region → Time zone` (falling back to the
cached member time zone or device time zone only before preferences confirm)
and re-read automatically if that time zone changes.

Lead with a `bodyMedium` (`OnSurfaceVariant`) scope line naming the active
workspace, followed by a single-select `WorkspaceFilterRow` for `Today`
(default), `Yesterday`, `Last 24 hours`, `Last 7 days`, and `Billing period`
without leading check icons. Keep a ten-minute monotonic in-memory LRU cache
keyed by `(range, timezone)` in the workspace settings owner, discarding it on
workspace or session change and resetting the selected range to `Today` when
leaving Settings. On entry or range switch,
show a fresh snapshot immediately while refreshing silently; when returning to
foreground with a stale snapshot, keep it visible with the shared top-bar
progress indicator; on cold load or expired re-entry, use the 250ms static
skeleton matching the summary, chart, and model breakdown geometry. Use bounded retries for safe read failures. After terminal failure,
show the shared `ContentReadFailure` when uncached or retain the last loaded
snapshot with one actionless Settings Snackbar (`Couldn’t refresh model usage.
Showing the last loaded usage.`).

Present total tokens and cache hit rate inside one `SettingsGroup` above the
stacked bar chart, using `headlineSmall` (24/32sp, weight 500, tabular digits)
for primary figures and `bodySmall` (`OnSurfaceVariant`, tabular digits) for
supporting lines (`In · Out · Cache` and `cacheRead / totalInput input`). Stack
the two KPI blocks vertically under the shared `settingsDetailsStacked()` rule
(below 312dp card width or above 1.3× font scale). Cache hit rate is
`cacheRead / (input + cacheRead + cacheWrite)` formatted with one decimal place
or `—` when total input is zero.

Render a native Compose `Canvas` stacked bar chart directly inside the summary
card using the registered [12-color categorical chart palette](../shared/components.md#color-exceptions)
with separate light and dark tables (≥ 3:1 contrast against `SurfaceContainerLow`
and `SurfaceContainer` across all eight palettes). Dynamically measure Y-axis
tick widths and thin X-axis labels so text never clips or overlaps at `320dp`
or `200%` font scale, round the top corners of the topmost segment (`3dp`), keep
tiny non-zero bars visible (`2dp` minimum height), and mirror bar order in RTL.
Support tap to select or toggle a time bucket, horizontal drag scrubbing across
buckets without intercepting vertical page scroll, and keyboard focus with
Left/Right arrow stepping (mirrored in RTL), Enter/Space, and Escape. Show an
inline `SurfaceContainer` detail strip (`12dp` corners, animated size respecting
reduced motion) directly below the chart when a bucket is selected, listing the
interval label, total tokens, cache hit rate, dismiss button (`close`, 48dp
target), and up to four contributing models plus an overflow summary (or
`No usage in this interval.` for zero buckets). Expose complete totals and
selected-interval summaries to TalkBack.

Below the summary card, display a `By model` `SettingsSection` card ordered by
descending total tokens. Each row shows a 10dp circular series swatch, wrapping
model label (including ` (Fast)` when returned), `In · Out · Cache` supporting
line, total tokens, and `Cache <rate>` using tabular digits and stacking cleanly
under `settingsDetailsStacked()`. Tapping a model row toggles segment highlight
in the chart (dimming non-matching segments) while keeping standard keyboard
focus and selection semantics.

When `Billing period` returns `period == null`, show the empty-state copy
`No active billing period for subscription token usage.` inside the summary card
and omit the chart and `By model` section. When totals are zero for any other
range (or an active billing period), show `No subscription token usage in this
time range.` and omit the chart and `By model` section.

## Credit balance

From the workspace card open Okou Credits for the workspace. Use
separate personal usage-pack and authorized administrator workspace
cards with distinct scope names. Show confirmed purchase, reward,
and service-provided breakdown where applicable. Use the Settings
card surface and shape, 24/32sp tabular main value, and 14/20sp
details. Detail values stack using the shared read-only layout at narrow widths
or large text sizes. Allow the main balance and its unit to wrap when needed.
Show zero only when confirmed.

Restore confirmed scoped caches and refresh on open, foreground and
return from Web. Revalidate administrator scope and remove the card
after confirmed loss. Use top bar loading and shared terminal status,
with `Couldn’t refresh the balance. Showing the last loaded balance.` in a
Snackbar if the previous balance remains readable.
Use a default `TextButton` for `View credit details on Web` for expiration,
purchase and history. Follow the
[external link rule](../shared/layout-and-navigation.md#external-links).
For expiration reminders see [For You](for-you.md#purchased-credit-expiration).

## Time zone

Share the native zone panel between Region, missing-zone Morning
Brief action, and the workflow schedule picker. Source IANA zones
and UTC from Android ICU. At one common reference instant order by
effective offset including daylight saving, then localized city,
then ID. Display localized city and UTC offset with minute precision
and UTC+0 for zero. An existing alias replaces its canonical row and
keeps its saved ID, using canonical localization. Missing translation
or unresolvable zone displays the original ID, and unknown offset goes
last.

Use the [shared text-only single-choice panel](../shared/components.md#switches-and-single-choices),
opening at the current zone and focusing it in keyboard mode. Move focus
with arrows. Tap or confirm to select. Retain complete city and offset
for TalkBack. On preference-save failure restore the confirmed zone
and show Settings feedback. Returning to Morning Brief after success
enables its switch for the user's next action. Schedule selection
updates the form under the [rule's own save behavior](workflows.md#schedule-editor).

## Built-in tools and image model

Order Web Search, Data Tools, then Image Generation. Use published
order and one switch per category containing released tools.
Use Router's current-language category name and description, with English
fallback. Use the identifier for a missing name and omit a missing description.
Below the page title, state the current workspace scope and that the tools
use credits. The Web Search switch controls Okou's
built-in search.
Web search and image generation have their own groups, with
same-category tools sharing a switch.

Use the [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
for Data Tools categories. Load the member's persisted tool and image model
preferences independently. On entry, show fresh categories immediately and
refresh silently. If the catalog expires while Built-in tools stays open,
keep the rows and show refresh progress in Data Tools on foreground return.
If the user leaves and reopens the page with an expired catalog, show
[first-read feedback](../shared/state-and-feedback.md#content-reads) in Data
Tools only. Keep the other groups stable. If the catalog request returns
401 or 403, clear the rows and the cached catalog.

Retain known applicable switches, or wait for the member value before
enabling an initially unknown one. Each write changes only its tool
setting for future work, using the shared optimistic and failure rules.

In Image Generation put the switch above the model row. Off retains
the saved model with that row disabled. When unset and confirmed,
the directory's default is GPT Image 2. Use the shared picker's order,
names, and relative prices ($, $$, $$$). Lead each image model choice row
with a decorative 20dp monochrome vendor brand mark (`OpenAI`, `Google`,
`ByteDance`, `Recraft`, `Alibaba`, `Black Forest Labs`) separated by a 12dp
gap, tinted with the choice row content color (`OnSurfaceVariant` unselected,
`OnSecondaryContainer` selected, 38% `OnSurface` disabled) while keeping the
Built-in tools settings row on its `memory` icon. Show a still-supported saved model
in the value, following the shared picker rule for whether it remains in the
list. Treat retired IDs as unset.

Use the workspace's plan to determine which models can be selected. Show
the Pro label and disable paid-plan choices when eligibility is unconfirmed
or unavailable. Keep eligible choices and tool switches available while
billing loads or fails. If the plan disallows the saved model, display
GPT Image 2 while image generation is on, and preserve the stored choice.
Actual credits are server-determined. Image model choice updates immediately, saves
separately from text model and advanced settings, and restores
confirmed value with Snackbar on error.

## Email updates

This account-level subscription applies across workspaces to briefs,
reminders and workspace updates. Use the shared
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
with aligned body copy and toggle group. Show account recipient and last
confirmed choice. Refresh on open and foreground. Use normal
loading and failure and the line below the panel title for refresh.
Reserve the layout based on explanation and toggle. Unknown state
waits for confirmation.

Use the shared optimistic switch and write rules from
[Synchronization and feedback](#synchronization-and-feedback). Toggle
changes apply optimistically while keeping normal enabled colors and
allowing consecutive toggles. Coalesce consecutive changes to the
latest remaining target value, settling only the submitted write while
preserving newer edits, and save silently in the background with
bounded retry for safe failures. On refusal, exhaustion or unknown
result restore the latest confirmed value and show one
`Couldn’t confirm the email subscription change.` Snackbar in the open panel, or
one Settings Snackbar if the panel closed. Without a deliverable
address, use `Email unavailable` and direct the user to verify the
account email.

## Notifications

Under `On this device` (above `App Update`, separated by a standard group divider),
show a single `Notifications` row using the shared `SettingsRow` layout with the
20dp `notifications` leading icon. Display one localized value: `On` when push
is available and OS notifications plus the `chat_runs` channel are enabled,
`Off` when push is available and permission or notifications are disabled, and
`Unavailable` on devices without Google Play Services or a configured Firebase
push target. Stack the value below the title at narrow widths and large text
sizes. Do not add bespoke inline error banners or custom toggle controls in
Settings.

When `Unavailable`, disable the row, omit the trailing chevron, and show the
localized supporting text `Push notifications require Google Play services.`
below the title. When available, tapping the row on Android 13+ requests the
`POST_NOTIFICATIONS` runtime permission if it has not yet been prompted or the
system allows showing a rationale. Otherwise, tapping opens Android's app
notification settings (`ACTION_APP_NOTIFICATION_SETTINGS`, falling back to app
details settings).
Returning to the foreground refreshes the displayed status and reconciles push
registration automatically.

On Android 13+, request `POST_NOTIFICATIONS` at most once after the user's
first accepted message send on push-capable devices (never on cold launch,
rejected sends, or devices where push is unavailable).

Run notifications use the monochrome Okou mark as the small icon and brand
orange (`#FFA500`) as the system notification accent. Android controls the
final tint on each notification surface.

Tapping a run completion or failure notification routes into the matching
authenticated account, automatically switching to the target workspace if
needed (including during fast-path startup before remaining memberships finish
loading), dismisses open overlays, opens the target chat (resolving newly
created threads via the workspace list read when absent from cache), scrolls to
and briefly highlights the target run, and returns to the workspace list on
Back. Ordinary navigation cancels only a pending route for the current
workspace. A deliberate workspace selection takes precedence over an automatic
switch. Show one session Snackbar if the automatic workspace switch fails.
On a failed chat list read, return to the Inbox and show its conversation
load failure Snackbar. If the target run is absent from ready network history,
keep the chat open and show its message unavailable Snackbar. A cancelled or
superseded tap and an incomplete history read stay silent.

Active status-bar notifications are reconciled against the server on
foreground resume, local read/mute/archive/delete confirmations, and debounced
realtime updates, and prior-account tray notifications are cleared locally on
sign-out or account switch. Publishing and deleting local run notifications
share one application-owned component. Reconciliation removes only the same
notification instance observed for the initiating session.

## Developer options

Show `Developer options` under `On this device` only when the active workspace
enables the `_debug` feature switch (`GET /api/feature-switches/enabled`).
Restore the last confirmed workspace-scoped visibility from settings cache on
Settings or foreground conversation open so reopening avoids layout jumps, and
refresh once per foreground visit when Overview, Personal Instructions,
Developer Options, or a conversation is visible. Do not read feature switches
during app cold start or direct entries into unrelated Settings subpages such as
Model Accounts from failure recovery.

Opening `Developer options` pushes its child page with shared `TopAppBar`
title, scroll state, system Back, and return-focus restoration. If a refresh or
workspace switch confirms `_debug` is disabled while viewing `Developer
options`, exit cleanly to Settings Overview and drop pending row focus
restoration. Display a `SettingsGroup` containing a clickable `Build commit`
row without a leading icon or reserved icon slot, the APK's 40-character lowercase build commit SHA
in monospace `bodyMedium` (`OnSurfaceVariant`) supporting text wrapping without
truncation at `320dp` and `200%` font scale, and trailing `open_in_new` icon.
Activating the row opens `https://github.com/okou-ai/okou/commit/<sha>` using the
[external link rule](../shared/layout-and-navigation.md#external-links).

Below Build commit, show peer `Push diagnostics` and `Recent push records`
Settings sections with the standard outside heading, 8dp heading gap and 24dp
between groups. The first card uses the shared read-only detail layout for
Google Play services, app notification permission and the chat-run notification
channel. Keep all three labels visible while checking. Refresh local checks on
entry and foreground return without changing existing event records.

The second card shows `Registration result` and `Push handling`, separated by a
standard divider. Use a 16/24sp title, separate 14/20sp localized time and
14/20sp outcome; put the time below the title under the shared stacking rule.
Do not repeat a leading icon. Absent records display `No record` without a
fabricated time. Preserve every recorded outcome, including foreground skips,
and retain ordinary supporting colors for closed notification settings,
unavailable capabilities and historical temporary failures. These results do
not establish current end-to-end delivery or whether the user saw a notification.

End the page after the recent push records card without an explanatory footer.
Records remain process-local and clear when the login session changes. Opening
the page does not start a registration sync or send a notification.

## Feature switches in Developer options

Under the existing `_debug` gate, place `Feature switches` after Build commit
and before push diagnostics. Use a Settings row without a repeated leading
icon and with the standard navigation chevron. Open a nested child page; Back
returns to Developer options with its scroll position and entry focus retained.

Start the child page with shared search and a
[single-select `FilterChip`](../shared/components.md#search-bars-and-filters) for
the maintainer, opening the shared choice panel. Search keys,
descriptions and maintainers locally after IME composition commits. Group the
available server catalog in Released, Beta, Alpha and Internal order, omitting
empty groups. Use the exact technical key as the bodyLarge row title, the
server description as wrapping bodyMedium supporting text, and the default
Material 3 Switch. The whole row owns one toggle action; do not repeat icons.
Retain ordinary Settings surfaces, spacing, focus and 320dp/200% text wrapping.

Use the shared [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
on entry. Fresh reads refresh
silently; expired reentry uses first-read feedback. Foreground return retains
current content, showing refresh progress only when stale. Do not load
the catalog during startup. Each toggle submits
only its target key and value and immediately shows pending feedback. During
a toggle or `Reset all` write, disable all management switches and the
`Reset all` action until the write settles. This serialization is the internal
`_debug` page's exception to the
[ordinary optimistic settings rules](#synchronization-and-feedback).
Server-confirmed effective states own feature behavior. Keep pending choices
out of confirmed state. Keep search, scroll and Back usable.
Use the shared bounded retry budget for a write known to have been refused
before execution, including a failed connection or throttled request. On
rejection, exhaustion or an unknown outcome, keep the last confirmed values,
re-enable management controls and show one actionless
`Couldn’t confirm the feature switch changes.` Snackbar. Apply the same rule to Reset all.
Ordinary entry and foreground refresh can update confirmed values later.
Preserve the confirmed result of a successful write when a catalog refresh
fails. With cached content, show `Couldn’t refresh feature switches. Showing the
last loaded feature switches.` Use the shared loading, first-read failure and
source Snackbar patterns.

Keep workspace context and shared effects in the reset confirmation. Put `Reset all`
in the child TopAppBar overflow menu. Confirm with the workspace
name and explain that it clears this member's overrides and shared workspace
overrides regardless of the active search/filter; it does not turn every switch
off. The current API has no single-switch default/reset operation or per-item
scope metadata, so do not invent three-state controls or personal-scope badges.
Confirm turning `_debug` off. Once the server confirms debug access is off,
leave either developer destination for Settings Overview and focus a stable
visible entry. Ordinary Back preserves the parent context. Retire pending
dialogs/results on actual account, workspace or authorization replacement.

Acceptance includes dynamic keys, filter/search and IME, patch-only and duplicate
actions, rejected and uncertain writes, confirmed writes followed by failed
refresh, shared reset, debug revocation, Back/focus, light/dark and narrow/large
text. Native screenshots use synthetic records and do not establish production
account changes or cross-device immediate propagation.

## Open source licenses

Place About after On this device. Its single standard Settings row opens
Open source licenses, with the 20dp `description` icon, default chevron,
and 56dp minimum height. The row has no supporting text or count.

Open a dedicated list page with the standard small Settings top bar. Let
titles wrap in both license pages at narrow widths and large text sizes.
Center the content at 720dp maximum. Use the shared local search field and
16dp side insets. Search library names, artifact coordinates, authors, copyright and
license names with committed input. Empty results use the shared empty state.
Use a lazy list of [segmented rows](../shared/components.md#list-rows) sorted
alphabetically by library. Give each row a 72dp minimum height, a `bodyLarge`
title, `bodyMedium` supporting text in `OnSurfaceVariant`, and a trailing
chevron. Show the version with the license for single-version libraries.
Multi-version libraries show the license name and list their exact versions
in the detail. Titles and supporting text wrap.

Open the detail as a child page with the library name in the standard small
top bar. Use the shared [primary page transition](../shared/layout-and-navigation.md#primary-page-transitions)
at both navigation levels. Use the shared Settings body and a read-only summary group for
License, Copyright when available, and Artifacts or Source. Coordinates and
source names wrap in monospace. Show Project website with `open_in_new` when
the project has a valid HTTPS URL, using the shared external link behavior.
Show a Notices group when the library includes notices. Show the full License
text in its own group. Both use selectable `bodyMedium` text and 16dp card
insets. Show identical vendor notice text once, with all covered library names
above it. Preserve the original language and wording of all attribution.

Load the catalog from the installed app on first entry. Keep a successful
read in [process memory](../shared/state-and-feedback.md#data-patterns) and
use the shared read-failure treatment if it is unavailable. Back from detail
preserves the search, list position and originating keyboard focus. Back from
the list restores the About row and Overview position. Recreate the selected
library by its saved ID and go back to the list if that ID is absent from the
installed catalog.

## Acceptance scenarios

- In light and dark modes, compare all eight swatches with their palettes'
  primary actions. Select a different palette and reopen the picker. Check
  that the row highlight and checkmark move while each swatch keeps its color.
- Open About during workspace startup and after startup read failure with
  the device offline. Read an embedded notice and its license. Confirm that
  cold start and Overview do not open the bundled catalog. Search by library,
  coordinate, copyright and license. While the IME composes, keep the last
  results until the text commits. Verify empty results and clearing search.
- Open a library using the keyboard and return. Verify the query, scroll
  and focus on both Back steps. Recreate the detail and verify that a missing
  saved ID returns to the list. Open a valid project website and verify the
  shared browser feedback if the device cannot launch it.
- Verify the About, list and detail in light and dark and at 320dp and 200%
  font scale. Confirm wrapping, scroll reachability and the 12 localized UI
  resource sets. Check that attribution and license texts stay in their
  original language.

- Open My Okou’s Proactive services without prior data. Hold source reads
  past 250ms, then confirm the source rows in order with the returned values.
  Verify the confirmed unset defaults, terminal failure in the original rows,
  and a cached reopen with immediate controls while refresh runs. Switch
  workspace or account and verify only the new scope’s confirmations appear.
- While one source save is held, change that source repeatedly and save a
  sibling source and Suggestions. Verify only the chosen sources change
  and each pending choice settles independently. Reject a write, exhaust
  safe retries, and lose a response. Verify only the affected choice rolls
  back locally, one Snackbar names the source without claiming a remote
  rollback, and a normal read can reconcile an applied change. Turn off a
  source with visible cards and verify For You refreshes its unread state
  and keeps those cards.
- Verify the Proactive card, workspace scope, row labels and order in light and
  dark native views and at 320dp and 200% font scale. Check wrapping,
  scroll reachability, one accessible switch per on/off row, keyboard
  activation, and Back restoration. Verify all 12 locales have the labels,
  supporting text, workspace scope and save feedback.
- Test Suggestions with only checks on and again with only card delivery
  on. Verify that Suggestions exposes one button with the value
  `Partially enabled` and no switch. Open the panel and check the
  explanation for each case. Verify that `Turn both on` receives initial
  focus only in keyboard mode and neither option is selected. Dismiss with
  Back. Verify that keyboard focus returns to Suggestions and that opening
  and dismissing the panel made no write.
- From each partial state, try each choice separately. Verify one linked
  update for both values and one accessible Suggestions switch that shows
  the chosen state while saving and after confirmation.
- Open Built-in tools from Settings and return with Back. Verify that the
  Tools group has one row and restores the source scroll and focus. With image
  generation off, verify that the disabled model row retains its confirmed
  value, shows 38% `OnSurface` on the group card, and cannot open the picker.
  On a paid plan, verify an expanded image choice round-trips across Web and
  Android. On a free plan, verify a paid-only choice is disabled and the
  saved paid-only model falls back to GPT Image 2 while the tool is on.
  Verify the tool descriptions and icons in light and dark themes and at
  320dp and 200% font scale. When Built-in tools is unavailable, verify
  that the group is absent.
- Load Data Tools categories, then hold subsequent catalog responses.
  Reopen Built-in tools after two minutes and verify the rows appear
  without a progress bar. Background the app and resume the same page
  ten minutes after the successful read. Verify the rows remain with a
  refresh bar. Go back to Settings and reopen Built-in tools. Verify
  Data Tools shows the first-read skeleton after 250ms. In a separate
  refresh with cached rows, return 401 or 403 and verify the rows
  disappear and stay absent on reentry until a new read succeeds.
- Open the Web actions for Model accounts, Credits, Account and security, and
  Build commit. Verify Custom Tabs and the original destination. If Android
  cannot launch the link, show the shared error in the current Settings
  page's Snackbar while keeping its controls available.
- Change setting scope, switch workspace, and visit Settings across
  a due refresh. Verify pause, invalidation, pending write settlement,
  and return to current focus and scroll. Fail an ordinary save and an
  appearance save and check their different documented outcomes.
- Hold a feature switch toggle or `Reset all` write. Verify all management
  switches and `Reset all` are disabled while search, scroll and Back stay
  usable. Lose the response and verify that the last confirmed values return,
  the controls re-enable and one save failure Snackbar appears.
  Return to the foreground and verify that the ordinary catalog read presents
  the server's current values. Fail a refresh after a confirmed toggle and
  check that the confirmed switch remains visible.
- Edit Instructions with IME composition and selection, then apply
  background readback, reject save and recover. Verify text offsets,
  supporting area and short-window actions. Enter Markdown H1 through H6
  and verify that H2–H6 use bold `titleMedium` while the original Markdown
  stays editable.
- Use models with one, two, and several effort values, and capability
  loss while Fast Mode is focused. Verify the native default slider,
  pending and refused changes, and continued draft/scroll.
- Confirm a catalog with only `Okou` selectable. Open the picker from a
  saved specific model and select `Okou`. Verify that the picker stays
  open after confirmation. Dismiss it and verify that the entry is hidden.
- Hold the Default model catalog read, then fail it with no usable catalog.
  Verify that the entry stays disabled, uses the same content colors as
  other disabled rows, shows its confirmed value or decorative placeholder
  while loading, and announces the failure status when it appears.
- Open a Settings option and the Default model picker. Verify that the
  selected check and radio rows have the same full-row selected surface and
  that disabled choices retain a single disabled selection target. Check
  light and dark themes and 320dp at 200% font scale.
- Open the image model picker with a saved model that remains supported
  in the server catalog but is omitted from the public list, and verify
  it appears at the end as selected and stays in the list until a
  replacement confirms. With a retired model, including one briefly
  restored from local cache, verify it never appears in the list and
  resolves to GPT Image 2 once the server confirms it as unset.
- Open Time zone below 480dp at 200% text in light and dark. Verify the full-screen
  header, the initially visible saved zone, independent list scrolling, and focus
  return on Back or selection.
- Check valid zero, missing data, one or two quota windows, and three or more
  quota windows including model-scoped weekly windows (verifying two-column
  rows with a full-width odd trailing window ordinarily, vertical stacking at
  320dp and 200% font scale in light and dark themes, overall weekly `0%`
  clamping shorter and model-scoped windows to `0%`, and a model-scoped `0%`
  leaving overall windows unaffected), unauthorized workspace balance, and a
  timezone with a fractional offset. Verify tool failures in their original
  slots, undeliverable email status with its account-verification entry, and
  email subscription write failure rollback with a panel Snackbar while open
  or a Settings Snackbar after close. In a short window, check the
  full-width header and aligned email description and toggle group.
- Open Model accounts before any data arrives, with only Google AI linked on a
  cold open, and with no linked Google AI account. Verify the Google AI group
  appears below Claude whenever at least one linked Google AI account exists
  (without flashing `No model accounts connected`), stays hidden when unlinked,
  and supports plan, quota, reconnect and account switching for linked
  accounts. Verify `Reconnect required` supporting text on a
  selectable reconnect-required model in the model panel.
- In light and dark themes, verify active and standby accounts share the same
  card surface from header to details. Only the confirmed account has a
  selected radio, steady headers show no selection copy, and plan-less steady
  rows render as cleanly centered single-line headers.
  Verify that the header is the sole selection control, tapping a selectable
  standby header swaps its trailing radio in-place for a centered 20dp
  `Primary` progress indicator without shifting row width or height while
  announcing `Switching…` and disabling the group, and reconnect-required
  accounts (both active and standby) show `Reconnect required` with a
  disabled radio and an enabled `Reconnect on Web` action.
  Check that a typical email fits on one line at standard phone width.
  At 320dp and 200% font scale, verify supporting text can wrap and quota
  windows stack, with credits and reset controls still readable and reachable.
- On Model accounts, verify eligible active and standby ChatGPT accounts with
  positive reset credits show remaining resets, future expiration time (omitted
  when absent or past; styled in `Error` with `Medium` weight when remaining
  duration is 24 hours or less—including cross-midnight expirations—and in
  `OnSurfaceVariant` regular weight when more than 24 hours remain), and
  `Reset usage` while Claude, Google AI,
  reconnect-required, missing, and zero-credit accounts omit the reset block.
  Verify confirmation cancellation restores focus, confirmation dismisses the
  dialog and shows `Resetting…` in place without switching the active account
  or shifting layout, retries after an uncertain failure reuse the same
  idempotency key and reconcile on an already-redeemed response, failed
  post-reset refresh reports a refresh error rather than a reset error,
  nothing-to-reset and no-credit outcomes show their Snackbars, `1 -> 0`
  exhaustion transfers keyboard focus back to the account row, and narrow/200%
  font layouts stack cleanly in light and dark themes.
- On Android 13+ with push available, verify `POST_NOTIFICATIONS` is never
  requested on cold launch or rejected sends, is requested at most once after
  the first accepted send, and is skipped when push is unavailable. Open
  `Settings -> On this device -> Notifications` across `On`, `Off`, and
  `Unavailable` states, narrow width, 200% font scale, light/dark themes, and
  all 12 locales. Verify the Google Play services explanation appears below the
  title only in the disabled `Unavailable` row. Verify clicking an available
  row triggers the runtime permission sheet or Android app notification settings
  as appropriate and refreshes status on foreground return. Verify cold and warm
  notification taps switch workspaces when needed, open the target thread and
  highlight the run, ignore mismatched user or Recents-replayed intents, and
  report a failed switch or chat read in the appropriate Snackbar. Hold network
  catch-up to verify an absent run stays silent until confirmed missing. Verify
  local navigation leaves a tap for a different workspace pending. Reconcile
  and clear active status-bar notifications on resume, local
  read/mute/archive/delete, realtime updates, and sign-out.
- With `_debug` disabled, verify `Developer options` is hidden in Settings and
  cold start or direct Model Accounts entry performs zero feature-switch reads.
  With `_debug` enabled, verify `Developer options` appears under `On this device`,
  restores immediately from workspace-scoped cache on reopen without layout jump,
  opens the child page showing the full 40-character monospace build commit SHA
  without truncation at `320dp` and `200%` font scale, launches
  `https://github.com/okou-ai/okou/commit/<sha>`, restores keyboard focus on Back,
  and exits cleanly to Overview if
  `_debug` is turned off while viewing the page.
- Change the time zone from Tokyo to Los Angeles and open `Model usage` while
  the save is pending. Verify the picker shows Los Angeles and `Today` loads
  Tokyo totals. A rejected save keeps those totals without another request.
  A confirmed save reloads `Today` once for Los Angeles, even if the Morning
  Brief schedule still needs repair.
- With `usageSubscriptionTokens` disabled, verify `Model usage` is hidden under
  `Model` in Settings Overview. With `usageSubscriptionTokens` enabled, verify
  `Model usage` appears below `Model accounts` with `monitoring`, opens using
  the member's configured `Settings → Region → Time zone`, defaults to `Today`,
  caches per `(range, timezone)` for ten minutes, cancels superseded range
  requests, supports tap/drag/keyboard bucket selection with the inline detail
  strip and model-row highlight, distinguishes empty range vs `period == null`
  billing period, handles initial `503` failure vs cached refresh Snackbar,
  exits cleanly to Overview with focus on `Model accounts` on `404` or switch
  disable, and renders cleanly across all 8 palettes (light and dark), `320dp`,
  `200%` font scale, RTL, and all 12 locales.
- Disable Model usage during a refresh. Verify the totals clear immediately,
  even if the refresh succeeds before the page closes. Re-enable the switch
  and reopen the same range and time zone within ten minutes. If the new
  request fails, verify the initial error appears without the old totals.
