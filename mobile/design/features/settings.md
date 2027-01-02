# Settings and appearance

## Settings layout

Open Settings from the account avatar in the
[Inbox bottom bar](inbox.md#bottom-bar). Preserve the active chat, draft or
list and restore scroll and focus on return. Use
[inset grouped rows](../shared/components.md#list-rows-and-segmented-lists),
neutral navigation labels and `TrailingValue` before disclosure chevrons. Place
section notes below cards. Keep workspace scope first in the same scrolling
column as the content.

Start with a headerless profile card. Show the `40` photo, name and email. Lead
with email if unnamed, or `Signed in` if both are absent. Align the workspace
mark and `Open Okou on web` in matching slots. Keep administration, billing,
invoices and wallet on the web with their existing access restrictions.

### Platform differences (Settings layout)

Android pushes pages with a small app bar and a `16` top fade. Use `24` between
groups and `24` side insets in wide windows. Preserve each page’s scroll
position. iOS presents a
[grouped navigation sheet](../shared/components.md#menus-panels-and-confirmation-dialogs)
with an inline title and trailing close button.

| Order | Android | iOS |
| --- | --- | --- |
| 1 | Profile | Profile |
| 2 | Workspace | Workspace |
| 3 | Models | Preferences |
| 4 | Tools | Connections |
| 5 | My Okou | Models |
| 6 | Preferences | Privacy |
| 7 | On this device | Support |
| 8 | Support | Account |
| 9 | About | |
| 10 | Account | |

Omit empty groups.

- **Workspace** includes the current workspace and web entry. Android adds an
  inline switcher (`chevron-down`) returning to the new list,
  [Credit balance](credits.md#credit-balance) and
  [Credit usage](credits.md#credit-usage). iOS switches from the sidebar.
- **Models** links to [Subscriptions](models.md#subscriptions-and-limits)
  (`cpu`), conditional on subscription linking on iOS. Android puts
  [Default model](models.md#model-panel) first and workspace-enabled
  [Model usage](models.md#model-usage) last.
- **Tools** opens [Built-in tools](#built-in-tools-and-image-model) when
  available. **My Okou** groups [Personal instructions](#personal-instructions)
  and [Proactive services](#proactive-services).
- **Preferences** contains `Appearance` and `Language`. Android adds
  `Color theme` after appearance and [Time zone](#time-zone) last. iOS leads
  with [Notifications](notifications.md) and the footer
  `Notifications tell you when a chat finishes. Choose connectors under + in the message composer.`
- **Connections** pushes [Connectors](connectors.md) (`plug`) and
  [Devices](computers.md#catalog) (`monitor`) on iOS. Android uses
  [Workspace search](workspace-search.md) for both.
- **Privacy** offers `Share with AI services` (`share-2`) with disclosure when
  off and a
  [one-time consent alert](../shared/state-and-feedback.md#platform-compliance-and-consent-gates)
  before sending content to third parties.
- **On this device** links to [Notifications](notifications.md),
  [App updates](../platform/android/app-updates.md), and
  [Developer options](developer-options.md) with workspace debug access.
- **Support** shows `Contact support` with `contact@okou.ai` opening mail,
  `Security & privacy` opening the browser and `Version` with build number
  (selectable on iOS). **About** opens
  [Open source licenses](#open-source-licenses).
- **Account** offers [account controls](#account-and-security),
  [Email updates](#email-updates) on Android and destructive
  [Sign out](workspace.md#sign-out-and-reauthenticate) last.

## Preference defaults and scope

- `Appearance` offers `System` (default), `Light` and `Dark`. Apply
  immediately. Start with the Okou palette. Android previews all eight action
  fills in outlined `24` swatches in the current mode.
- Use a supported device language or English. Preserve route, focus and drafts
  on change. Confirmed Android language also applies to future server tasks.
  iOS opens system app settings.
- New chats inherit `Okou`, default effort and standard speed unless
  overridden. Changing defaults leaves existing chats and active runs intact.

## Synchronization and feedback

On Android restore scoped preferences immediately and refresh quietly on entry
and foreground activity without interrupting open Settings edits (accounts,
balances, and usage refresh independently). Apply edits immediately, preserving
unconfirmed choices across workspace switches in the same session and clearing
them on sign-out or access loss, following
[shared write feedback](../shared/state-and-feedback.md#write-results-and-reconciliation):
restore unconfirmed options with one notice such as `Couldn’t confirm the time
zone change.`, and keep appearance locally with `Couldn’t sync appearance.
Applied it to this device.` On iOS keep appearance on the device and AI consent
per account, refreshing workspace resources on opening Settings and foreground
return.

When Android restores [Developer options](developer-options.md) or
[Model usage](models.md#model-usage) with access still unknown, keep Back
available and follow [first-read feedback](../shared/state-and-feedback.md#content-reads).
Keep diagnostics and usage data hidden and the usage filters disabled until
access is granted. Continue the same loading feedback through the first usage
read. If access is denied or the initial access check fails, return to Settings
with keyboard focus on `Account and security` or `Subscriptions`, respectively.

### Usage filters

[Model usage](models.md#model-usage) and
[Credit usage](credits.md#credit-usage) lead with the workspace and a
[single-select filter strip](../shared/components.md#search-bars-and-filters)
below any tabs. Offer `Today`, `Yesterday`, `Last 24 hours`, `Last 7 days` and
`Billing period`. Default to `Today` except for team credits. Remember choices
separately per tab until leaving Settings.

Use the
[catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
for the selected scope, range and confirmed time zone. Refresh on zone changes.
Keep valid results and show the page’s refresh message on failure. Dismiss it
on pause and show it again only for a new failure.

## Proactive services

State the workspace above a single group of switches. `Morning Brief`
(`sunset`) and eligible `Suggestions` (`lightbulb`) default off without a saved
preference. Morning Brief needs a saved [time zone](#time-zone). Keep zone
repair and any error below the schedule rows in the same card.

`Suggestions` controls periodic checks, profile updates and card delivery
together. If confirmed checks and delivery differ, replace the switch with
`Partially enabled`. A choice panel starts with neither option checked. Explain
`Currently only checks content and updates your profile.` or
`Currently only delivers suggestion cards.` and offer `Turn both on` and
`Turn both off`.

The remaining sources default on when confirmed unset. Disabling one stops
future cards and alerts while retaining delivered cards.

- `What’s new` (`newspaper`) — `Get updates about new Okou features in For you.`
- `Offers` (`tag`) — `Receive offer cards in For you.`
- `System updates` (`bell`) — `Receive system announcements in For you.`

Refresh on entry and foreground return. Show per-row loading or
`Couldn’t load this setting.` Keep known switches usable with
`Couldn’t refresh. Showing the last loaded setting.` Save independently with
source-specific feedback such as `Couldn’t confirm the change to Offers.`
Refresh [For You](for-you.md) on confirmation.

## Personal instructions

Open a multiline
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
with a field-shaped placeholder. Allow at least two lines plus padding. Style
Markdown headings (on Android, Bold `titleLarge` for H1 and Bold `titleMedium`
for H2–H6 so heading markers stay legible within the input),
emphasis, quotes, strikethrough, underlined links, monospace code and task
markers as the user types. Keep the original characters, selection and image
syntax.

While the panel is open, pick up changes saved on another device and catch up
after reconnecting. Keep local edits and the current selection intact.
Discarding an edit reveals the latest confirmed text.

Follow [shared editing](../shared/state-and-feedback.md#editing-and-saving) for
changed or cleared text. Keep focus during `Saving…`, close on success and show
`Couldn’t save. Your changes are kept.` beneath the field on failure.

## Time zone

Use the same picker for preferences, Morning Brief repair and workflow
schedules. Default to the device zone or server default and prefill new
automations. Focus the current zone. Sort by effective offset, localized city
and zone identifier. Show city and minute-precision UTC offset (`UTC+0` at
zero). Honor saved aliases and display untranslated identifiers when needed.

Restore the confirmed zone on failure. If only the schedule repair fails,
retain the new zone with
`Time zone saved. Couldn’t update the Morning Brief schedule.`

## Built-in tools and image model

State workspace scope and credit usage. Available tools default on.

- **Common tools** groups the `Web search` and `Image generation`
  switches and the `Image generation model` row (its choice under the title,
  disabled when image generation is off, keeping the saved choice). The two
  switches are explained in the note under the card, one line each.
- **Data tools** offers one switch per released category. Show its
  localized name and description (English fallback) in the row because every
  category differs. Use the
  [catalog cache](../shared/state-and-feedback.md#catalog-memory-cache),
  keep loading feedback inside Data tools and clear data on access denial.

| Category | Icon |
| --- | --- |
| Web extraction | `file-text` |
| Company and contacts | `contact` |
| Website traffic | `chart-no-axes-combined` |
| Keywords and rankings | `list-ordered` |
| Ad creatives | `megaphone` |
| Creators and partners | `handshake` |
| Social media | `share-2` |
| Product research | `shopping-bag` |
| Financial data | `chart-column` |
| Places and weather | `map-pin` |
| Other data tools | `wrench` |

Use muted `Tools are temporarily unavailable.` or
`Couldn’t check the workspace plan.` below the card. For switches distinguish
`Couldn’t save this change.` from `Couldn’t confirm this change.`

Unset image-model values default to `Nano Banana 3` (legacy choices resolve to
their current model family). The model picker lists options with relative price
cues (`$`, `$$`, `$$$`) and decorative `20` monochrome vendor brand marks
(`OpenAI`, `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`, `FLUX`) tinted to
row content color (keeping the settings row itself on `brain`). Gate paid-plan
choices with a `Pro` label when unconfirmed or ineligible (displaying `Nano
Banana 3` while retaining the stored choice if the plan disallows it). Image
model saves independently of text model settings, reflects cross-device changes
on return, and keeps a pending choice visible until saved.

## Account and security

- Android shows the primary email when known. `Account and security` and email
  help open the same native profile. Keep loading or error feedback visible
  through [workspace preparation](workspace.md#cold-start-entry-and-readiness)
  and access checks. Use the Settings background behind provider controls.
  Leave `16` between profile and session actions. Give Security and Manage
  account the available height and let short windows scroll. Back navigates
  inside the profile first.
- iOS uses the underlined `Delete account` footer link to open hosted account
  security.
- For `Sign out`, follow
  [Sign out and reauthenticate](workspace.md#sign-out-and-reauthenticate).

## Email updates

Show recipient address and confirmed account-wide subscription in a panel.
Refresh on open and foreground return. Apply
[preference feedback](#synchronization-and-feedback) with
`Couldn’t confirm the email subscription change.` Without a verified
deliverable address, show `Email unavailable` and link
`Check your account email` to the profile.

## Open source licenses

Keep `Open source licenses` (`file-text`) accessible offline and during
workspace failure. Search library name, artifact coordinates, authors,
copyright and license locally. Keep search in place during loading. Use one
alphabetical group with license and version for single-version libraries. List
multiple versions in detail.

Show read-only `License`, `Copyright`, wrapping monospace `Artifacts` /
`Source`, `Project website` (`arrow-up-right` for HTTPS), distinct `Notices`
and selectable license text. Back restores search, scroll and focus.

## Verification

- Check group order, conditional entries, navigation, Back and focus in both
  presentations.
- Restore Developer options and Model usage during a slow access check. Verify
  Back, unavailable actions, uninterrupted loading on grant and return focus
  on denial or failure. Check that the first Developer options card keeps its
  height when the build commit wraps at large text sizes.
- Change appearance and language with a draft open. Confirm independent
  recovery for failed preferences.
- Check partial Suggestions, source controls and Morning Brief repair after a
  saved zone change.
- Verify Markdown styling, clearing, failed saves and discarding to the latest
  instructions. Confirm long press and secondary click follow the active theme.
  After keyboard dismissal, check editor focus and copy the retained selection.
- Check tool availability, credit cues and image choice when plan eligibility
  changes.
- Check account navigation, missing email, sign-out failure and offline license
  search.
- Check wrapping and reading order with large text, narrow widths, RTL and both
  themes.
