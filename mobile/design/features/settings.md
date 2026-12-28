# Settings and appearance

Model selection, model accounts, and subscription token usage live in
[Models](models.md). Read-only credit balance and credit usage live in
[Credits](credits.md). Notifications live in [Notifications](notifications.md),
and debug-only diagnostics live in
[Developer options](developer-options.md).

## Settings layout

Open Settings from the account avatar at the leading end of the
[Inbox bottom bar](inbox.md#bottom-bar).
Leaving Settings restores the prior scroll position and focus while preserving
the active chat, draft, or list.

Groups follow the shared mobile Settings rhythm: the person and their workspace
first, preferences and models in the middle, Support near the end, and Account
with destructive `Sign out` last.

- **Profile:** A headerless account card showing the `40`-unit account photo,
  name, and email under it (leading with email when unnamed, or `Signed in`
  when both name and email are absent).
- **Workspace:** Current workspace logo and name sharing the `40`-unit leading
  slot with `Open Okou on web` so titles start on one edge.
- **Models:** [Subscriptions](models.md#subscriptions-and-limits) (`cpu` icon;
  plus `Default model` and workspace-gated `Model usage` on Android; omitted on
  iOS when subscription linking is disabled for the workspace).
- **Preferences:** `Appearance` (`System`, `Light`, `Dark`) and `Language`
  (plus `Color theme` and `Time zone` on Android; `Notifications` sits here on
  iOS).
- **Support:** `Contact support` (`contact@okou.ai` trailing value, opens
  `mailto:contact@okou.ai`), `Security & privacy` (opens the browser), and the
  app `Version` with its build number.
- **Account:** Destructive [`Sign out`](workspace.md#sign-out-and-reauthenticate)
  in `Error` / destructive red behind the `"Sign out of Okou?"`
  [confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with destructive `Sign out` and `Cancel`, applying only to the current
  account on this device.
- **Shared inset-grouped surface:** Every Settings page uses the shared
  [inset grouped rows](../shared/components.md#list-rows-and-segmented-lists) on
  `GroupedBackground` with `28`-unit leading icon slots (`40`-unit mark slots
  in profile/workspace cards), `TrailingValue` current values before disclosure
  chevrons, section notes under cards rather than second lines inside control
  rows, and neutral labels on navigation rows.

### Platform differences (Settings layout)

- **Android:**
  - **Group order:**

    | Group          | Contents                                                                                                                                                                                                                                                                                                            |
    | -------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | Profile        | Headerless account card (`40dp` photo, name, email under it; email-only fallback when unnamed, `Signed in` when both are absent).                                                                                                                                                                                   |
    | Workspace      | Inline workspace switcher row (`chevron-down` opens switcher menu; switching returns to the new list), [Credit balance](credits.md#credit-balance), [Credit usage](credits.md#credit-usage), `Open Okou on web`.                                                                                                    |
    | Models         | [Default model](models.md#model-panel), [Subscriptions](models.md#subscriptions-and-limits), and [Model usage](models.md#model-usage) (when enabled for the workspace).                                                                                                                                             |
    | Tools          | Built-in tools (including image generation model). Omit this group when Built-in tools is unavailable.                                                                                                                                                                                                              |
    | My Okou        | [Personal instructions](#personal-instructions) and Proactive services.                                                                                                                                                                                                                                             |
    | Preferences    | `Appearance`, `Color theme`, `Language`, and `Time zone` in one card.                                                                                                                                                                                                                                               |
    | On this device | [Notifications](notifications.md), [App updates](../platform/android/app-updates.md), and [Developer options](developer-options.md) (when debug access is enabled).                                                                                                    |
    | Support        | `Contact support` (`contact@okou.ai` trailing value, opens a mail app), `Security & privacy` (opens the browser), and app `Version` with build number.                                                                                                                                                              |
    | About          | [Open source licenses](#open-source-licenses) (always available, including during cold start or after workspace read failure).                                                                                                                                                                                      |
    | Account        | [Account and security](#account-and-security) with current email, [Email updates](#email-updates), and [`Sign out`](workspace.md#sign-out-and-reauthenticate) in `Error` behind the shared confirmation dialog.                                                                       |

  - Connectors and computers live in
    [Workspace search](workspace-search.md)
    rather than inside Settings.
  - **Geometry:** Full pushed pages capped at `720dp` max width (`16dp` side
    insets on phones, `24dp` in wide windows), small Material 3 `TopAppBar`
    (`titleMedium` inline title) on `GroupedBackground` with no divider and a
    `16dp` fade where scrolling content meets the bar. Borderless, shadowless
    `GroupedRow` cards at `26dp` corners, `24dp` between groups, section headers
    and notes on the `16dp` text inset, `>= 56dp` Material `ListItem` rows
    (`bodyLarge` title, footnote `OnSurfaceVariant` supporting text, `20dp` icon
    in the `28dp` slot, `15dp` vertical padding), `bodyLarge` `TrailingValue`
    before a `16dp` chevron (stacking below title at narrow widths or large text
    sizes), and no icon slot on iconless rows. On Subscriptions, Credit balance
    and Member balances, the workspace note comes first in the same scrolling
    column as the sections and cards below it. Each block takes its full height
    as text wraps or placeholders give way to content.
  - **Dividers & chips:** One hairline between consecutive rows of a card from
    the title's edge to the card's edge (after the `28dp` icon slot, after the
    `40dp` mark, or at `16dp` when iconless; none above the first or below the
    last). Filter chips on `GroupedBackground` use `GroupedRow` at rest and
    `GroupedSelected` when chosen with faded strip edges. Disabled content uses
    `38%` `OnSurface`. Overview and Developer options retain separate scroll
    positions; Personal instructions opens as a sheet over Overview.
  - **Loading, empty, and failed states:** First loads use shared `skeleton`
    grey outlines matching real row metrics with one shared shimmer (static
    under reduced motion). Keep the license search field and the feature
    switch search and maintainer controls in place and disabled until data
    is available, including on a failed first read. Reserve the first feature
    switch section heading with the same spacing as a loaded section. Match
    each switch row with a title line, a description line and a switch slot.
    Include the leading icon for data tools. Reserve the total, bar and breakdown slots for
    credit balances. Empty child pages use the shared empty state (`24dp`
    `OnSurfaceVariant` glyph on a `52dp` `state-hover` circle, `bodyLarge`
    Medium title, `bodyMedium` `OnSurfaceVariant` description, centered up to
    `300dp` wide). Failed reads stay muted status (`OnSurfaceVariant`), never
    `Error` red; red is reserved for user-initiated action failures and
    destructive verbs. Status spinners stay small and `OnSurfaceVariant`.
  - **Proactive services:** Opens from `My Okou` with workspace scope above one
    Settings group of switch rows (`20dp` icons): `Morning Brief` (`sunset`),
    `Suggestions` (`lightbulb`, when eligible), `What’s new` (`newspaper` —
    `Get updates about new Okou features in For you.`), `Offers` (`tag` —
    `Receive offer cards in For you.`), and `System updates` (`bell` —
    `Receive system announcements in For you.`). Keep missing-zone repair and
    its failure inside the schedule's card right under its rows. When confirmed
    periodic checks and card delivery for `Suggestions` differ with no pending
    change, replace the switch with a navigable row showing `Partially enabled`
    opening the shared single-choice panel (neither option checked) explaining
    `Currently only checks content and updates your profile.` or `Currently only
    delivers suggestion cards.`, with `Turn both on` and `Turn both off`
    updating both together.
- **iOS:**
  - **Group order:** `Profile` → `Workspace` (current workspace row without
    inline switcher—workspace switching lives in the Sidebar header—plus `Open
    Okou on web`) → `Preferences` (`Notifications` with `bell` icon +
    conditional `Retry notification setup` on registration failure, `Appearance`
    menu picker, `Language` row opening iOS app Settings; footer:
    `"Notifications tell you when a chat finishes. Choose connectors under + in
    the message composer."`) → `Connections` (`Connectors` with `plug`,
    `Computers` with `monitor`, pushed inside Settings) → `Models`
    (`Subscriptions` with `cpu`, omitted when subscription linking is disabled)
    → `Privacy` (`Share with AI services` switch with `share-2` icon, amber
    tint, and explanatory disclosure footer when off; paired with a one-time
    system alert before sending user content to third-party AI services) →
    `Support` (`Contact support`, `Security & privacy`, selectable `Version`) →
    Debug-only `Developer` (`Design system`, `Results in a chat`, footer
    `"Only in Debug builds."`) → `Account` (destructive `Sign out` row plus
    underlined `Delete account` footer link opening account security on Web).
  - **Presentation:** Presented as a modal grouped navigation sheet
    (`Settings` inline title, trailing `✕` close button, opaque system
    `GroupedBackground` from the sheet root, `.soft` top scroll-edge blur,
    native inset-grouped rows `>= 52pt`, `28pt` leading icon slot, `40pt`
    account/workspace mark slot).
  - **Current scope:** `Color theme`, `Time zone`, `Built-in tools`, `Personal
    instructions`, `Proactive services`, `Open source licenses`, `Email
    updates`, `Account and security` in-app profile, `Credit balance`, `Credit
    usage`, and `Model usage` are not yet shipped inside iOS Settings.

## Preference defaults and scope

| Preference                          | Default and confirmed effect                                                                                                                                                                       |
| ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Appearance and color theme          | `System` + Okou default palette. Changes apply immediately. Both platforms offer `System`, `Light` and `Dark`. Android previews all eight action fills in the current mode with outlined `24dp` swatches. |
| Language                            | Supported device language or English. Applies immediately without losing route, focus, or drafts; on Android, confirmed language also drives future server tasks (iOS delegates per-app language to system Settings). |
| Time zone                           | Device zone (or server default). Prefills new automations. If zone saves while Morning Brief repair fails, keep the zone and show `Time zone saved. Couldn’t update the Morning Brief schedule.`.  |
| Default model and advanced settings | `Okou`, default effort, standard speed. Inherited by new chats without explicit overrides; existing chats and active runs keep their own settings.                                                 |
| Built-in tools and image model      | Available tools default on; image model defaults to `Nano Banana 3` when confirmed unset.                                                                                                          |
| Morning Brief and Suggestions       | Off without a local record; Morning Brief requires a saved time zone; toggling Suggestions updates checks, profile updates, and card delivery together.                                            |
| For You card sources                | `What’s new`, `Offers`, and `System updates` default on when confirmed unset; turning off stops future cards/alerts while keeping already-delivered cards.                                         |

Workspace administration, billing, invoices, and wallet open on Web via their
existing roles and routes.

## Synchronization and feedback

On Android, restore local scoped preferences immediately on entry; sync after
startup, on workspace entry when due, and every ten foreground minutes
(pausing periodic preference reads while visiting Settings so edits stay
undisturbed, while independent pages like accounts, usage, and balance keep
their own reads). On iOS, `Appearance` is stored locally on-device,
`Share with AI services` is persisted locally per account, and Settings
refreshes workspace resources (such as connections and subscriptions) on open
and foreground return.

- **Optimistic writes (Android synced preferences):** Apply preference edits
  immediately (persisting appearance locally immediately; keeping other pending
  writes in memory across workspace switches in the same session, discarding on
  sign-out or access loss). Coalesce consecutive writes per option to the latest
  value, retrying safe failures boundedly. On refusal, exhaustion, or unknown
  outcome, restore only the failed option's confirmed value with one source
  Snackbar (e.g. `Couldn’t confirm the time zone change.`); appearance keeps its
  local choice with `Couldn’t sync appearance. Applied it to this device.`.
- **Proactive / For You source rows (Android):** Read on entry and foreground
  return once workspace scope is available. With no cache, show per-row `250ms`
  skeletons, falling back to `Couldn’t load this setting.` on terminal
  read failure (or keeping switches usable with supporting text `Couldn’t
  refresh. Showing the last loaded setting.` when cached). Save each source
  switch independently with optimistic coalescing (`Couldn’t confirm the change
  to Offers.` on failure) and refresh
  [For You](for-you.md) on confirmation.

## Personal instructions

Currently implemented on Android; opens in the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
backed by the [ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
While the instructions load, the editor's frame is a shared skeleton block at
the field's `14dp` corner. Uses a multiline `OutlinedTextField`
(`>= max(112dp, 2 lines + padding)`) with live visual styling for Markdown
headings (`titleLarge` bold H1, `titleMedium` bold H2–H6), emphasis, quotes,
strikethrough, underlined links, and monospace code/task markers (`[x] `,
`[ ] `) while preserving exact characters, offsets, and raw image syntax.

While the panel is open, pick up changes saved on another device and catch up
after reconnecting. Keep local edits and the current selection intact.
Discarding an edit reveals the latest confirmed text.

Follow [shared edit and discard rules](../shared/state-and-feedback.md#editing-and-saving):
`Save` enables only on real difference (including clearing), shows `Saving…`
retaining focus, restores editor focus/selection/scroll/keyboard on
`Keep editing`, closes on success, and keeps edits with `Couldn’t save. Your
changes are kept.` in the field supporting line on failure.

## Time zone

Currently implemented on Android as a shared single-choice panel used by
Preferences, missing-zone Morning Brief repair, and workflow schedules. Sources
IANA zones and UTC from Android ICU, ordered by effective offset at one
reference instant, then localized city, then ID (showing localized city +
minute-precision UTC offset, `UTC+0` for zero, replacing canonical rows with
matching saved aliases, falling back to raw ID if untranslated). Opens focused
on the current zone; failed preference saves restore the confirmed zone with
Settings feedback.

## Built-in tools and image model

Currently implemented on Android. State workspace scope and credit usage under
the title, then group in order:

- **Common tools:** One card with the `Web search` and `Image generation`
  switches and the `Image generation model` row (its choice under the title,
  disabled when image generation is off, keeping the saved choice). The two
  switches are explained in the note under the card, one line each.
- **Data tools:** One switch per category with released tools, with its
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

For built-in tool switches, use `Couldn’t save this change.` for a known failure
and `Couldn’t confirm this change.` for an unknown outcome.

Older GPT Image and Nano Banana choices resolve to the current model in the same
family. Unset values default to `Nano Banana 3`. The model picker lists options
with relative price cues (`$`, `$$`, `$$$`) and decorative `20dp` monochrome
vendor brand marks (`OpenAI`, `Google Gemini`, `ByteDance`, `Recraft`, `Qwen`,
`FLUX`) tinted to row content color (keeping the settings row itself on
`brain`). Gate paid-plan choices with a `Pro` label when unconfirmed or
ineligible (displaying `Nano Banana 3` while retaining the stored choice if the
plan disallows it). Image model saves independently of text model settings.
While viewing Built-in tools, reflect changes made on another device and catch
up after reconnecting. Keep a pending choice visible until its save settles.

## Account and security

- **Android:** Show the signed-in user's primary email below `Account and
  security` when available. Tapping the row or the email help action opens the
  same page immediately. During
  [workspace preparation](workspace.md#cold-start-entry-and-readiness),
  show the shared delayed skeleton, or the shared read failure if preparation
  fails. Keep that loading or error state through access verification and
  preference loading. Show the sign-in SDK's native profile in place once the
  workspace is ready for edits and account switching. The sign-in SDK owns its
  toolbar, account details
  and security controls. Use the Settings page background behind the toolbar,
  avatar, actions and footer in both light and dark mode. Separate profile and
  session actions by a small gap (`16dp`). Leave extra room below the actions on
  tall screens. Let Security and Manage account use the full available height,
  even when the account overview is shorter. Keep the profile scrollable in
  short windows and at large font sizes. Available actions depend on the account
  and provider configuration. Back navigates within the profile first. Closing
  the profile returns to Settings and restores focus to the initiating row for
  keyboard users.
- **iOS:** Account deletion and security links open the sign-in SDK's hosted
  account security page from the `Delete account` footer link under `Account`.
- On both platforms, confirmed
  [`Sign out`](workspace.md#sign-out-and-reauthenticate)
  applies only to the current account on this device. On sign-out failure,
  Android shows the inline failure below the Account card, while iOS dismisses
  Settings and presents the error in an `"Unable to update account"` alert.

## Email updates

Currently implemented on Android as an account-level toggle across workspaces
hosted in the shared adaptive panel showing recipient address and confirmed
state (refreshed on open and foreground return). Follows the optimistic
coalescing switch rules above, reporting `Couldn’t confirm the email
subscription change.` in the panel or Settings Snackbar on failure, or `Email
unavailable` when no verified deliverable address exists. In that case, `Check
your account email` closes the panel and opens the same native profile. Return
focus to `Email updates` on dismissal.

## Open source licenses

Currently implemented on Android under `About` (`file-text` icon, `>= 56dp` row,
no subtitle/count). Opens a `720dp`-capped list page with local search (matching
library name, artifact coordinates, authors, copyright, and license) above
alphabetically sorted rows of one grouped card, with no icon slot (showing
version + license for single-version libraries, or license only with exact
versions in detail for multi-version libraries) with a quiet `16dp`
`TrailingValue` chevron.

Detail child page shows read-only summary cards for `License`, `Copyright`,
`Artifacts`/`Source` (wrapping monospace), `Project website` (`arrow-up-right`
when HTTPS), deduplicated `Notices`, and full `License` text in selectable
`bodyMedium`. Loaded once from bundled app data into process memory; Back
restores search, scroll, and focus (falling back to list if a recreated library
ID is absent).

## Verification

- On Android, check that search and filter controls stay in place through
  loading, failure and success at large text sizes. Check that the first group
  stays in place when its feature switch heading appears. Check successive
  switch rows keep their bounds as short labels and descriptions arrive,
  with or without icons. Check balance cards retain their row structure.
  The member balance placeholders stay visible when profiles arrive before
  the credit amounts.
- Verify `Sign out` on both Android and iOS: destructive styling, `"Sign out of
  Okou?"` confirmation dialog, focus/state preservation after `Cancel`, and
  failure feedback when sign-out fails.
- Verify `Contact support`, `Security & privacy`, `Open Okou on web`, and
  `Version` display (including selectable version on iOS and missing-app
  fallbacks on Android).
- On Android, open Subscriptions, Credit balance and Member balances from Settings.
  Verify that the workspace note, headings and cards stay vertically separated
  while loading and after data arrives, including at `320dp` with `200%` text.
  Scroll to the last group and check focus on return from Member balances.
- Check that English source descriptions use `For you` and that the Personal
  instructions title, loading label and failure messages use the same casing.
- On Android, choose `Light` while the device is light, then switch the device
  to dark. Check that the color swatches, system bars and newly opened text
  selection menus in chat and Personal instructions stay light. Repeat with
  the modes reversed. In `System`, change the device theme with a draft
  selected in Personal instructions. Verify that the menu follows the new
  theme when reopened and that the draft and selection survive the change.
  Check both long press and secondary click. Use the keyboard to dismiss the
  dropdown, verify focus returns to the editor, then reopen it and copy text.
- On Android: verify profile entry and focus restoration from both account rows
  (including Back during entry, tall-screen spacing, Security/Manage account
  full-height layout, pause/resume recovery, and `320dp` / `200%` text); verify
  all 8 palettes in light and dark modes (check focused fields, form controls,
  switches, pressed dialog text and filled actions against the selected palette),
  live language switching without losing drafts or routes, optimistic
  preference rollback Snackbars, Proactive services
  partial-Suggestions panel and independent source switches, Personal
  instructions Markdown styling and discard restoration, Built-in tools plan
  gating + Data tools cache expiry, Time zone ordering/aliases, Email updates
  failure handling, Open source licenses search/detail wrapping, and grouped
  card/skeleton/muted-error styling across light and dark themes.
- On iOS: verify modal Settings sheet root opaque grouped background at partial
  and full detents, `Profile` / `Workspace` `40pt` leading alignment,
  `Appearance` local switching, `Language` system handoff, `Connections` push
  navigation, `Privacy` `Share with AI services` toggle + off-state disclosure
  footer, Debug-only `Developer` entries, and `Delete account` footer link in
  light/dark and large Dynamic Type.
