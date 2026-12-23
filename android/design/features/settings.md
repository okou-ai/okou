# Settings and appearance

Model selection, model accounts, and subscription token usage live in
[Models](models.md). Read-only credit balance and credit usage live in
[Credits](credits.md). Notifications live in [Notifications](notifications.md),
and debug-only diagnostics live in [Developer options](developer-options.md).

## Settings layout

Open from the account avatar at the start of the
[Inbox bottom bar](inbox.md#bottom-bar). Back
restores the prior scroll position and focus; leaving Settings preserves the
active chat, draft, or list.

Groups follow iOS Settings: the person and their workspace first, Support near
the end, and Account with `Sign out` last.

| Group          | Contents                                                                                                                                                                                                                                                                                                        |
| -------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Profile        | A card with no header (`OkouAccountRow`): the `40dp` account photo, the name, and the email under it. An account without a name leads with its email.                                                                                                                                                           |
| Workspace      | Workspace switcher row; [Credit balance](credits.md#credit-balance); [Credit usage](credits.md#credit-usage); `Open Okou on web`. Switching workspaces returns to the new list.                                                                                                                                 |
| Models         | [Default model](models.md#model-panel), [Subscriptions](models.md#subscriptions-and-limits), and [Model usage](models.md#model-usage) (when enabled for the workspace).                                                                                                                                         |
| Tools          | Built-in tools (including image generation model). Omit this group when Built-in tools is unavailable.                                                                                                                                                                                                          |
| My Okou        | Personal instructions and Proactive services.                                                                                                                                                                                                                                                                   |
| Preferences    | Appearance, color theme, language and time zone in one card.                                                                                                                                                                                                                                                    |
| On this device | [Notifications](notifications.md), [App updates](app-updates.md), and [Developer options](developer-options.md) (when debug access is enabled).                                                                                                                                                                 |
| Support        | `Contact support` (opens a mail app), `Security & privacy` (opens the browser) and the app `Version` with its build number.                                                                                                                                                                                     |
| About          | Open source licenses (always available, including during cold start or after workspace read failure).                                                                                                                                                                                                           |
| Account        | [Account and security](#account-and-security) with the current email, [Email updates](#email-updates), and [`Sign out`](workspace.md#sign-out-and-reauthenticate) in `Error` behind the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs) with a destructive confirm. |

iOS's Connections group is not repeated here: connectors and computers live in
[Workspace search](inbox.md).

- **Geometry:** `720dp` max width, `16dp` side insets on phones (`24dp` in
  wide windows), small `TopAppBar` (`titleMedium`, iOS's inline title) on the
  grouped ground with no divider. Content that scrolls under the bar fades into
  the ground over `16dp` (`topScrollEdge`) instead of being cut. Every Settings
  page, Overview and child pages alike, is the iOS inset grouped list
  ([inset grouped rows](../shared/components.md#list-rows-and-segmented-lists)):
  the `groupedBackground` ground with borderless, shadowless `groupedRow` cards
  at iOS's `26dp` corners, `24dp` between groups, and section headers and notes
  on the row text's `16dp` inset. A note, scope line or status line on the
  ground is `bodySmall` `OnSurfaceVariant`; an explanation of a control is a
  note under its card, not a second line inside the row. Every row in the
  Workspace card shares the `40dp` slot of the workspace logo, so the titles
  start on one edge; the switcher row ends in an `chevron-down` glyph and opens
  its menu there. Standard rows are iOS grouped rows on Material's `ListItem`
  (`bodyLarge` title, footnote `OnSurfaceVariant` supporting text, a `20dp`
  leading icon in the `28dp` slot, `15dp` above and below), with the current
  value in `bodyLarge` `TrailingValue` before a `16dp` `TrailingValue` chevron,
  stacking below the title at narrow widths or large text sizes. A row without
  an icon has no icon slot.
- **Dividers:** One hairline between two rows of a card, from the title's edge
  to the card's edge (`SettingsDivider`): after the `28dp` icon slot, after the
  `40dp` mark in a card of accounts or people, or on the `16dp` text inset when
  the rows have no leading item. None above the first row or below the last.
- **Filters on the ground:** `OkouFilterChip(grouped = true)` and
  `WorkspaceFilterRow(ground = …)`: a resting chip is `groupedRow`, the chosen
  one `groupedSelected`, and the strip's edges fade into the ground behind it.
- Disabled content uses `38%` `OnSurface`.
  Overview and Developer options keep their own scroll positions; Personal
  instructions opens as a sheet over Overview.
- **Loading, empty and failed states:** First loads draw the content's outline
  in the shared `skeleton` grey with its one shimmer (iOS `okouShimmer()`),
  never ad-hoc container fills. A placeholder row has the metrics of the row it
  stands for (icon slot, line heights, switch), so nothing moves when the
  content arrives. An empty result on a child page is the iOS
  empty state: a `24dp` `OnSurfaceVariant` glyph on a `52dp` `state-hover`
  circle, a `bodyLarge` Medium title and a `bodyMedium` `OnSurfaceVariant`
  description, centred at most `300dp` wide. A failed read is muted status,
  never `Error` red; red stays for an action the reader started (a save that
  could not be confirmed, a failed connection) and for destructive verbs.
  Spinners that report status are small and `OnSurfaceVariant`; amber stays for
  a primary commit.
- **Proactive services:** Opens from My Okou with workspace scope above one
  Settings group of switch rows (`20dp` icons): `Morning Brief` (`sunset`),
  `Suggestions` (`lightbulb`, when eligible), `What’s new` (`newspaper` — `Get
updates about new Okou features in For You.`), `Offers` (`sell` — `Receive
offer cards in For You.`), and `System updates` (`notifications` — `Receive
system announcements in For You.`). Keep any missing-zone repair and
  its failure in the schedule's card, right under its rows.
  - When confirmed periodic checks and card delivery for `Suggestions` differ
    with no pending change, replace the switch with a navigable row showing
    `Partially enabled` opening the shared single-choice panel (neither option
    checked) explaining `Currently only checks content and updates your
profile.` or `Currently only delivers suggestion cards.`, with
    `Turn both on` and `Turn both off` updating both together.

## Preference defaults and scope

| Preference                          | Default and confirmed effect                                                                                                                                                                      |
| ----------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Appearance and color theme          | System + Okou default palette. Applies locally right away to this member's workspace (8 palettes, light & dark). Swatches are `24dp` circles in the theme's accent; Okou's own is amber.          |
| Language                            | Supported device language or English. Applies immediately without losing route, focus, or drafts; confirmed language drives future server tasks.                                                  |
| Time zone                           | Device zone (or server default). Prefills new automations. If zone saves while Morning Brief repair fails, keep the zone and show `Time zone saved. Couldn’t update the Morning Brief schedule.`. |
| Default model and advanced settings | `Okou`, default effort, standard speed. Inherited by new chats without explicit overrides; existing chats and active runs keep their own settings.                                                |
| Built-in tools and image model      | Available tools default on; image model defaults to `Nano Banana 3` when confirmed unset.                                                                                                         |
| Morning Brief and Suggestions       | Off without a local record; Morning Brief requires a saved time zone; toggling Suggestions updates checks, profile updates, and card delivery together.                                           |
| For You card sources                | `What’s new`, `Offers`, and `System updates` default on when confirmed unset; turning off stops future cards/alerts while keeping already-delivered cards.                                        |

Workspace administration, billing, invoices, and wallet open on Web via their
existing roles and routes.

## Synchronization and feedback

Restore local scoped preferences immediately on entry; sync after startup, on
workspace entry when due, and every ten foreground minutes (pausing periodic
preference reads while visiting Settings so edits stay undisturbed, while
independent pages like accounts, usage, and balance keep their own reads).

- **Optimistic writes:** Apply preference edits immediately (persisting
  appearance locally immediately; keeping other pending writes in memory across
  workspace switches in the same session, discarding on sign-out or access
  loss). Coalesce consecutive writes per option to the latest value, retrying
  safe failures boundedly. On refusal, exhaustion, or unknown outcome, restore
  only the failed option's confirmed value with one source Snackbar (e.g.
  `Couldn’t confirm the time zone change.`); appearance keeps its local choice
  with `Couldn’t sync appearance. Applied it to this device.`.
- **Proactive / For You source rows:** Read on entry and foreground return once
  workspace scope is available. With no cache, show per-row `250ms` static
  skeletons, falling back to `Couldn’t load this setting.` on terminal read
  failure (or keeping switches usable with supporting text `Couldn’t refresh.
Showing the last loaded setting.` when cached). Save each source switch
  independently with optimistic coalescing (`Couldn’t confirm the change to
Offers.` on failure) and refresh [For You](for-you.md) on confirmation.

## Personal instructions

Opens in the [shared adaptive
panel](../shared/components.md#menus-panels-and-confirmation-dialogs) backed by
the [ten-minute memory
cache](../shared/state-and-feedback.md#catalog-memory-cache). While the
instructions load, the editor's frame is a shared skeleton block at the field's
`8dp` corner. Uses a multiline `OutlinedTextField`
(`>= max(112dp, 2 lines + padding)`) with live visual styling for Markdown
headings (`titleLarge` bold H1, `titleMedium` bold H2–H6), emphasis, quotes,
strikethrough, underlined links, and monospace code/task markers (`[x] `,
`[ ] `) while preserving exact characters, offsets, and raw image syntax.

While the panel is open, pick up changes saved on another device and catch
up after reconnecting. Keep local edits and the current selection intact.
Discarding an edit reveals the latest confirmed text.

Follow [shared edit and discard
rules](../shared/state-and-feedback.md#editing-and-saving): `Save` enables only
on real difference (including clearing), shows `Saving…` retaining focus,
restores editor focus/selection/scroll/keyboard on `Keep editing`, closes on
success, and keeps edits with `Couldn’t save. Your changes are kept.` in the
field supporting line on failure.

## Time zone

Shared single-choice panel used by Preferences, missing-zone Morning Brief repair,
and workflow schedules. Sources IANA zones and UTC from Android ICU, ordered by
effective offset at one reference instant, then localized city, then ID
(showing localized city + minute-precision UTC offset, `UTC+0` for zero,
replacing canonical rows with matching saved aliases, falling back to raw ID if
untranslated). Opens focused on the current zone; failed preference saves
restore the confirmed zone with Settings feedback.

## Built-in tools and image model

State workspace scope and credit usage under the title, then group in order:

- **Common tools:** one card with the `Web search` and `Image generation`
  switches and the `Image generation model` row (its choice under the title,
  disabled when image generation is off, keeping the saved choice). The two
  switches are explained in the note under the card, one line each.
- **Data tools:** one switch per category with released tools, with its
  localized name and description (English fallback) in the row because every
  category differs. Uses the
  [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache),
  shows first-read feedback only inside Data tools when expired, and clears on
  access denial. Category icons: Web extraction `file-text`, Company and
  contacts `contact`, Website traffic `chart-no-axes-combined`, Keywords and
  rankings `list-ordered`, Ad creatives `megaphone`, Creators and partners
  `handshake`, Social media `share-2`, Product research `shopping-bag`,
  Financial data `chart-column`, Places and weather `map-pin`, Other data tools
  `wrench`.

When the catalog or the plan check cannot be read, the status line under the
card (`Tools are temporarily unavailable.`, `Couldn’t check the workspace
plan.`) is `bodySmall` `OnSurfaceVariant`, not `Error`.

For built-in tool switches, use `Couldn’t save this change.` for a known
failure and `Couldn’t confirm this change.` for an unknown outcome.

Older GPT Image and Nano Banana choices resolve to the current
model in the same family. Unset values default to `Nano Banana 3`. The
model picker lists options with relative price cues (`$`, `$$`, `$$$`) and
decorative `20dp` monochrome vendor brand marks (`OpenAI`, `Google Gemini`,
`ByteDance`, `Recraft`, `Qwen`, `FLUX`) tinted to row content color (keeping
the settings row itself on `memory`). Gate paid-plan choices with a `Pro` label
when unconfirmed or ineligible (displaying `Nano Banana 3` while retaining the
stored choice if the plan disallows it). Image model saves independently of
text model settings. While viewing Built-in tools, reflect changes made on
another device and catch up after reconnecting. Keep a pending choice visible
until its save settles.

## Account and security

Show the signed-in user's primary email below `Account and security` when
available. Tapping the row or the email help action opens the same page
immediately. During [workspace preparation](workspace.md#cold-start-entry-and-readiness),
show the shared delayed skeleton, or the shared read failure if preparation
fails. Keep that loading or error state through access verification and
preference loading. Show Clerk's native profile in place once the workspace
is ready for edits and account switching. Clerk owns its toolbar, account
details and security controls. Use the Settings page background behind the
toolbar, avatar, actions and footer in both light and dark mode. Separate
profile and session actions by a small gap (16dp). Leave extra room below
the actions on tall screens. Let Security and Manage account use the full
available height, even when the account overview is shorter. Keep the profile
scrollable in short windows and at large font sizes. Available actions depend
on the account and provider configuration. Back navigates within the profile
first. Closing the profile returns to Settings and restores focus to the
initiating row for keyboard users.
The Settings overview's confirmed [Sign out](workspace.md#sign-out-and-reauthenticate)
applies only to the current account on this device.

## Email updates

Account-level toggle across workspaces hosted in the shared adaptive panel
showing recipient address and confirmed state (refreshed on open and foreground
return). Follows the optimistic coalescing switch rules above, reporting
`Couldn’t confirm the email subscription change.` in the panel or Settings
Snackbar on failure, or `Email unavailable` when no verified deliverable
address exists. In that case, `Check your account email` closes the panel and
opens the same native profile. Return focus to `Email updates` on dismissal.

## Open source licenses

Placed under `About` (`file-text` icon, `>= 56dp` row, no subtitle/count).
Opens a `720dp`-capped list page with local search (matching library name,
artifact coordinates, authors, copyright, and license) above alphabetically
sorted rows of one grouped card, with no icon slot
(showing version + license for single-version libraries, or license
only with exact versions in detail for multi-version libraries) with a quiet
`16dp` `TrailingValue` chevron.

Detail child page shows read-only summary cards for `License`, `Copyright`,
`Artifacts`/`Source` (wrapping monospace), `Project website` (`arrow-up-right`
when HTTPS), deduplicated `Notices`, and full `License` text in selectable
`bodyMedium`. Loaded once from bundled app data into process memory; Back
restores search, scroll, and focus (falling back to list if a recreated library
ID is absent).

## Verification

- Verify profile entry and focus restoration from both account rows, including
  Back during entry. Check that the email belongs to the current user.
- On a tall phone, check profile colors and section spacing. Interrupt a Back
  swipe on the account overview by pausing the app. Resume and open Security.
  Scroll to the last active device, pause and resume again, then use system
  Back to return to the account overview.
  Check that both Security and Manage account extend to the bottom safe edge
  and that returning restores the compact overview.
- With a wrapping name and multiple accounts, reach the last action in short
  landscape and at 320dp with 200% text. Check scrolling, the keyboard and
  Back in nested forms.
- Verify all 8 palettes in light/dark modes, live language switching without
  losing drafts/routes, and optimistic preference rollback Snackbars.
- Verify Proactive services partial-Suggestions panel, independent source
  switches, Personal instructions Markdown styling/discard restoration, and
  Built-in tools plan gating + Data tools cache expiry.
- Verify `Sign out` on Overview: `Error` title, destructive confirm, focus back
  on the row after Cancel, and the inline failure under the Account card.
- Verify `Contact support` and `Open Okou on web` with and without an app that
  can open them.
- Verify Time zone ordering/aliases, Email updates failure handling, and Open
  source licenses search/detail wrapping at `320dp` and `200%` font scale.
- In light and dark themes, check each child page against its iOS counterpart:
  white cards on the grouped ground with no outline, skeletons in `skeleton`
  grey sharing one shimmer (breathing in place under Remove animations), muted
  failed-read lines, and no amber outside a primary commit.
