# Workflows and automation

Invoke a workflow from the
[composer slash menu](composer-tools.md#slash-workflow-suggestions) or find it in
[Workspace search](workspace-search.md). On iOS a search selection opens a
draft with `/name `. Automation annotations open the web destination and
[For You](for-you.md) offers actions for paused automations.

## Catalog and detail

Search the `Workflows` directory by name, purpose or command. Use the
[scope filter](../shared/components.md#search-bars-and-filters) for `All`,
`Only me` and `Workspace shared`. In `All` put private results above shared
ones and omit empty sections.

Use [catalog cards](../shared/components.md#catalog-cards) with name, purpose,
visibility and trigger. Pair schedules with `calendar`, chat with
`message-square`, Gmail with `mail` and other events with `zap`. Use `workflow`
for manual or mixed triggers, naming mixed types in supporting text. Pair
`Enabled`, `Paused` and `Needs connection` with
[standard indicators](../shared/components.md#tool-directories-and-actions).
Use the shared directory header for `Import skills` and `+ New`. Wrap actions
when narrow.

Keep the directory, detail and composer consistent with confirmed workspace
commands. Use
[catalog refresh](../shared/state-and-feedback.md#catalog-memory-cache) after
creation, import, changes to automations or connections and reconnect. Preserve
the current suggestion query, visible order and unsaved edits. Recent use
follows the confirmed command for an accepted send.

A private command takes priority over a shared namesake. Keep the shared
workflow and its personal automations manageable. After a rename offer each
command only for its confirmed owner. Withhold obsolete actions while the new
name is unknown.

### Import skills

Offer Claude Code and Codex in a scrollable dialog. Explain that sensitive
instructions belong only in the member’s desktop session. Copy on explicit
request without showing the instructions. Reuse an unexpired session for
another copy. Always allow Close.

Show waiting feedback, then confirmed names as imports arrive. Update the
directory and active suggestions even after closing. Keep results through a
failed copy or expiry. Offer a fresh copy after expiry and a separate retry for
failed result checks. Changing provider, closing or leaving the workspace
clears the selection and sign-in information.

### Workflow detail

Open full-screen on phones or in the detail pane. Above pinned `Instructions`
and `Automations` tabs show the Title 3 name, muted purpose, read-only command
badge (`OnSurface` text on `SurfaceContainerHigh`, `8` corners, `4 × 8`
padding), and scope. Show instructions as text. Keep each tab’s scroll
position and use the
[tab transition](../shared/motion.md#in-place-transitions).

Pin `Use in chat` in the
[action bar](../shared/components.md#tool-directories-and-actions). Insert the
current command into an editable new-chat draft without sending. A direct link
may use a confirmed, unambiguous command. Disable the action with a reason if
unavailable or reassigned. Preserve detail and edits. Leaving cancels an
unfinished handoff. Returning restores the prior tab.

## Sharing and workflow deletion

Only owners manage `Sharing` from the overflow. Choose `Only me`, workspace
viewers or workspace editors. Explain that unsharing removes others’ access.
Follow the [sharing edit rules](sharing.md#sharing-edits)
when the role changes. After an uncertain result keep the choice pending
confirmation. Reflect confirmed visibility in detail and catalog.

- Viewers can read files and instructions, run the workflow and manage their
  own automations. Editors can also change content.
- Let members select text while checking permission. Enable edits only with
  confirmed access. If editing becomes unavailable, explain why and keep
  readable drafts for recovery or discard. Resume in place if permission
  returns. On loss of visibility remove content, drafts and commands.
- Only the owner sees `Delete workflow`. Confirm the name and permanent removal
  of files and every member’s automations. Keep chats and started runs. On
  success return to the originating catalog or chat and remove suggestions and
  links, leaving historical triggers readable. On failure keep the workflow
  with feedback.

## Supporting files

List relative paths under `Instructions`. Open a file to read or edit its text.
`Add file` offers a blank document or the system picker. Show a path field only
for new or imported files. Explain import failures beside the action, including
a missing picker or unavailable external source.

- Accept text files with a single-line relative path of 1–256 trimmed
  characters. Treat pasted newlines as spaces and ignore carriage returns.
  Reject incomplete characters, nulls, empty or dot segments, `..`,
  backslashes, the reserved root `SKILL.md`, file/directory conflicts and names
  exceeding the 255-byte filename limit.
- Allow up to 500 files and 5 MiB of combined content after replacement. Keep
  the exact path of existing files. Identical additions need no save or discard
  confirmation.
- Show existing path and selectable text before replacement. Confirm
  replacement or deletion for the reviewed content only. On cancellation return
  to the draft. If another version appears, show it alongside the retained
  draft and require confirmation again. If the original disappears keep the
  edit as an addition.
- Keep file actions unavailable until current contents are available. Preserve
  confirmed metadata on read failure and keep unrelated files intact.

## Workflow editor

`New` starts a chat to describe repeated work and confirm a private workflow.
Edit the display name (up to 256 characters, preserved as entered) separately
from the command. Allow an optional purpose up to 1,024 characters and
multiline instructions with raw Markdown image syntax.

Follow
[shared editing and discard behavior](../shared/state-and-feedback.md#editing-and-saving)
and [action layout](../shared/components.md#tool-directories-and-actions) for
`Cancel` / `Save`. Show errors on blur or keyboard confirmation and keep
invalid forms unsavable.

## Automations

Anyone who can run a workflow can create a personal automation. List the
member’s `Your automations` in one card with `16`-inset dividers. Keep
system-managed entries read-only.

Use `16` horizontal and `12` vertical padding. Show the event heading, watched
source, conditions, live status, recovery guidance and wrapping tonal actions
`8` apart. Wrap full names, identifiers and patterns.

- **Schedule** shows frequency, local time, zone and next run when known. Show
  the offset at that run, or at the one-time occurrence even when paused.
  Include zone and offset in the Once action and confirmation.
- **Chat run finished** shows the full chat identifier, matching outcomes
  (completed, failed and canceled by default) and optional output pattern. Keep
  outcome separate from automation status.
- **Google Forms and Notion** show the form, parent page, data source or
  watched page title. Distinguish pages from data sources. Show full IDs for
  blank or ambiguous labels.
- **Gmail, GitHub and Calendar** show mail filters, repositories and filters,
  or calendar identifiers.
- **Webhook received** shows the full automation identifier. Keep the webhook
  URL and signing secrets private.

### Create and manage

New automations start paused. After saving, focus the saved entry. Keep local
edits and removals while refreshing untouched conditions. Keep errors until an
edit or confirmation, even for unchanged defaults. On an uncertain creation
show
`Couldn’t confirm creation. Close the editor and check your automations before trying again.`

Gmail matches all selected sender, recipient, Cc, subject, body and exact
thread conditions. Text fields offer contains, contains any, excludes and
excludes any with separate inputs per alternative. Removing the last condition
requires a new filter or explicit consent to match all incoming mail. Label
unrestricted automations in the list. Calendar requires a trimmed Calendar ID.

Both require a healthy connection to save. Offer `View connections` beside
`Save` with `A <service> connection is required to save this automation.` Keep
edits on return from [Connectors](connectors.md). For existing entries show
`Needs connection` and `View connections` while allowing pause.

Confirm `Delete automation` separately from the overflow. Identify the schedule
or event and explain that pending triggers are canceled. Keep the row through
submission or failure and show errors. On success remove only this automation
across detail, directory and chat. Preserve the workflow, other automations,
chats and started runs.

### Chat automations

From [chat More](conversation.md#transcript-and-app-bar), open `Automations`
as a grouped [detail page](../shared/motion.md#page-transitions-and-predictive-back)
with Back. Extend `GroupedBackground` through the bar without a divider and
keep the list pane on wide screens. Show the signed-in member's automations
that deliver here, even when paused or never run. The watched chat may differ.
Group the [rows](#automations) under workflow names in the supplied order,
including last run when known. Show the full-page empty state when none deliver here.

Use the [catalog cache](../shared/state-and-feedback.md#catalog-memory-cache).
Keep the list visible during refresh and show confirmed changes to status,
destination, connection and availability across chat, detail and directory.

- `View automation` opens the workflow's Automations tab at the selected item
  for editing and connection recovery. Back restores the row, then the chat's
  reading position and draft.
- `Run now` requests one run even when paused, leaving schedule and status
  unchanged. Keep the action in place while pending. Confirm queueing with a
  Snackbar. Follow progress in the chat and [Queue](#automation-queue).
  If uncertain, ask the user to check the chat before retrying. Show failures
  before queued confirmations. Keep readable rows after rejection, remove
  missing items on refresh and clear the list if chat access is lost.

### Automation Queue

Show `Queue` in the [conversation app bar](conversation.md#transcript-and-app-bar)
only while automation triggers await delivery. Place a `20`-unit `clock` in a
[floating circle](../shared/components.md#floating-controls) `4` before `⋮`.
Cap the upper-end badge (`OnSurface` container with `Surface` numeral so it
stays neutral across workspace palettes) at `99+` and announce the exact count.

Open an [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
of stable height with one grouped card and inset dividers. Each row has a
`clock`, up to two summary lines, and a trailing `x` labelled `Skip this
automation`. Disable Skip for a trigger that replaces an earlier one.

Hide the row as soon as the user taps Skip. Show `No queued items` when empty.
If the chat confirms the same trigger is still waiting, restore its row with
Skip enabled and show `Couldn’t skip the automation.` Keep the draft and
remaining Snackbar time across opening and dismissal, presenting conversation
feedback inside the panel and suspending Send and Retry. On keyboard dismissal
return focus to Queue or, if empty, the timeline; touch dismissal leaves both
unfocused.

## Schedule editor

`Schedule` offers a frequency, applicable date and time controls, and the
[time zone picker](settings.md#time-zone). Use the system clock format and
offer typed time in compact layouts or large text. Keep the clock time when
changing zones.

- `Weekdays` and `Daily` use time and zone alone.
- `Weekly` starts with no `Run days` selected. Offer wrapping weekday chips in
  Monday–Sunday order with selected checks and full accessible names. Require
  at least one day.
- `Monthly` requires a `Day of month` from 1–31. Explain
  `Runs only in months with this date.`
- `Custom cron` accepts up to 100 characters and a zone. Show validation and
  the next occurrence when available.
- `Interval` accepts a positive whole number of seconds, minutes or hours. The
  first run may start immediately. Count the interval from completion.
- `Once` requires a future date, time and zone. Flag nonexistent local times.
  For repeated times require an explicit offset after date, time or zone
  changes. Label both picker and field for the selected occurrence. Keep
  original precision when returning to it and use minute precision for a new
  choice. Disable Save once the instant passes.

Carry the previous clock time and zone into a new frequency, then remember each
frequency’s inputs. Keep distinct locations even for matching offsets. Preserve
the enabled state. Enable Save only for an effective change, including when
comparing equivalent durations or preset and saved cron spellings.

## Verification

- Check scope, private overrides, renamed commands and draft handoff without
  sending.
- Check import privacy, expiry and separate copy and result recovery.
- Check viewer, editor and owner access, including a role change during a
  sharing edit and revocation with a draft.
- Verify file limits, replacement review, cancellation and conflicting changes.
- Verify paused creation, explicit all-mail selection and connection recovery.
- Open an automation from its delivery chat, run it while paused, skip the last
  queued trigger (including failure recovery and keyboard/touch focus return),
  and return to the original draft.
- Check invalid dates, repeated or missing local times, expired occurrences and
  switching frequencies.
- Verify accessible status labels, wrapping, keyboard navigation and the
  distinct effects of both deletion actions.
