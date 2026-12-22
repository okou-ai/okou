# Workflows and automation

## Catalog and detail

Host the workflow catalog inside the `Workflows` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
name, purpose, or command),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Expose scope filtering (`All`, `Only me`, `Workspace shared`) in the trailing
`filter_list` [secondary-filter menu](../shared/components.md#search-bars-and-filters).

Share one directory within the authorized workspace. Search and management
load the visible workflow summaries, including same-name overrides. Chat uses
the available commands from that directory. When only chat needs a refresh,
request just the ID, command, display name and purpose. Reuse an in-flight
directory read while showing the authorized disk cache. After a send succeeds,
record recent use only for complete slash commands with valid workflow names.
Paths such as `/tmp/build.log` must not cause a command read. If search closes
before returning IDs needed for an accepted send, use one command read.
Apply refreshed labels by workflow ID to known catalog rows, details and chat
automation headings, even when other commands appear or disappear. A sharing
receipt updates access while preserving those labels. Wait for management
data before showing a new ID in the catalog. Refreshing one detail must keep
unrelated commands. When a detail and a command read overlap, use the labels
and command IDs from the request started later, whichever finishes first.
An earlier detail still supplies instructions and access. Keep confirmed
headings when older rules arrive or a new rule creates a chat group.
When a full catalog arrives during a rule read, use that catalog to check
which workflows are still visible. A command can hide a shared workflow of
the same name without removing its rules. Command reads cannot establish
management permissions or extend the lifetime of cached details or rules.
Keep only command fields and confirmed recent IDs on disk.

Apply confirmed labels to the next query even if the detail was closed before
the response arrived. Retire a deleted or inaccessible workflow immediately.
When a private override disappears, wait for confirmation of the shared
command before offering it. A detail that confirms the active command
supersedes an older same-name entry, including a pending list response.
If a command is renamed, replace both its old name and any previous winner
of the new name. Keep loading unrelated commands and recent usage when a
single detail arrives. Only a complete directory can replace a pending list.
Keep the recent order associated with workflow IDs. An access denial clears
the workspace directory and prevents earlier save responses from restoring it.

- **Grouping:** In `All` scope (blank or searching), split matching workflows
  into two segmented groups—`Only me` above `Workspace shared`—omitting empty
  groups. Show purpose, visibility, and trigger per row (single-trigger icons:
  schedule/calendar `event`, chat `chat_bubble`, Gmail `mail`, other events
  `bolt`, loop `update`; generic `account_tree` for manual or mixed triggers,
  listing mixed types in the supporting line).
- **Fixed header & `New`:** Place a `>= 48dp` header row at the top of the
  `Workflows` body (`Only me`, `Workspace shared`, or `Workflows` while
  loading) with a trailing `New` `TextButton` aligned to the `16dp` outer edge
  alongside an `Import skills` text action. Wrap actions at large font scales.
  Keep this header across loading, empty, failure, and content states (disabled
  during cold start until ready). On zero keyword matches, replace header and
  rows with the search empty state + clear-query action, restoring `New` when
  cleared.
- **Detail layout:** Tapping any workflow row opens workflow detail directly
  (full screen on phone, detail pane on wide screens; [250ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
  for direct entries, `Use in chat`, and editor transitions). Show name,
  purpose, read-only command badge (`OnSurface` on `SurfaceContainerHigh`,
  `8dp` corners, `bodySmall`, `4 × 8dp` padding per
  [color exceptions](../shared/foundations.md#color-exceptions)), and sharing
  scope above pinned equal `PrimaryTabRow` tabs (`Instructions` rendered as
  text, and `Automations`, each preserving scroll position with
  [150ms tab body fade](../shared/motion.md#in-place-transitions)).
- **`Use in chat`:** Pinned filled bottom `Button` inserting an editable
  command into the new-chat draft (never auto-sending; surviving rotation while
  in flight, cancelling if leaving the workflow, restoring the prior tab on
  return). Use the same command list as suggestions and recent usage. A direct
  link can use the detail's command before the first list arrives. Once a
  list is available, show its current command and label for this ID. Disable
  the button if this ID has no command, even while a detail refresh is pending
  or has failed. Recheck the ID and command on tap. Keep permissions and
  unsaved edits independent of command availability.

## Management and access

- Use the detail overflow for owner-only `Sharing` and `Delete workflow`.
  Show the current audience and workspace role as one editable choice
  (`Only me`, workspace viewers or workspace editors). Confirm with Save.
  Keep the dialog open and disable changes while a new workspace role loads.
  Load the role when the catalog or a content save first confirms sharing.
  If an older role response says `Only me` after a newer catalog confirms
  sharing, keep the workflow shared and request the current role. Reuse
  a pending detail refresh for that check.
  Apply confirmed access changes to the open detail, cached detail and
  directory together, preserving unrelated changes such as a new title.
  Keep an unsaved choice across refreshes until it matches the confirmed role.
  Explain that members lose access when sharing ends. Editors can change
  content. Viewers can read it and use the workflow. Only offer member
  editing when the current permissions allow it. After a shared edit is
  forbidden, disable changes while checking the role. Restore the draft for
  an editor or return to read-only content for a viewer.
- Keep a separate deletion action on each personal automation. Confirm
  deletion in a Material alert naming the target. Explain that deleting a
  rule cancels pending triggers and retains chats and started runs. Deleting
  a workflow also removes its files and everyone's rules. Keep actions
  disabled during submission. After deleting a workflow, return once to the
  originating catalog or chat. Keep historical chat triggers visible as
  static text. Show link errors only when navigation fails. Preserve confirmed
  content on failure and use shared write feedback.
- List supporting files by relative path under Instructions. Open a file
  to read it. Editors may edit text, add a document via the system picker,
  replace a path with confirmation, or confirm removal. Accept UTF-8 text,
  up to 500 files and 5 MiB total. Check the resulting set before enabling
  Save, counting only the new contents of a replaced path. Reserve the root
  `SKILL.md`, reject file/directory collisions and limit each path segment
  to 255 UTF-8 bytes. Dismiss a pending removal or replacement confirmation
  if the contents at that path change. Keep it open for unrelated changes.
  Require complete, current file contents for changes. Keep unsaved text
  under the same discard and failure rules as instructions. If the file
  disappears while being edited, keep modified text as an unsaved addition.
  If an addition matches the current path and text, disable Save and allow
  leaving without a discard prompt. Keep the path editable for saving a copy.
  Different text at an existing path always requires replacement confirmation
  for an addition.
  After saving instructions or files, show the confirmed metadata immediately.
  When a nonempty file list lacks bodies, refresh the open detail and keep
  file actions disabled until the current text arrives. A failed refresh
  leaves the confirmed save visible and uses the detail read error.

## Import skills

From the directory, choose Claude Code or Codex. Explain that the copied
instructions contain a temporary credential for the user's own desktop
session. Copy on explicit request with the system sensitive flag. Show the
private workflows actually created in this session, refresh the directory,
and allow a fresh session after expiry. Keep incoming results and expiry
visible when copying again. While the dialog stays open, refresh its results
on resume even if the upload credential expired in the background. Release
the expired credential and keep only the session ID for member-authorized
reads. Keep credentials out of displayed text, saved state and logs.

## Workflow editor

`New` starts a chat where the user describes repeated work and confirms saving
a private workflow. Editable workflows expose metadata editing (keeping display
name separate from command): verbatim display name (`<= 256` chars), optional
purpose (`<= 1,024` chars), and optional raw-text instructions in a multiline
`OutlinedTextField` (including Markdown image syntax). Follow
[shared editing and discard rules](../shared/state-and-feedback.md#editing-and-saving),
showing field errors on blur or keyboard confirm and keeping `Save` disabled
while invalid. Refresh the display name, purpose and instructions independently.
Keep local edits and selections, including an intentional clear. Show the
latest confirmed text in untouched fields and omit them from the save request.
When a chat command refresh arrives after opening a detail or its editor,
apply the same field rules to the name and purpose for that workflow ID.
If the response arrives during a save, reconcile any remaining draft with
those values as soon as the save finishes, even if its response was lost.
Keep Save disabled if the response confirms all outstanding edits.
When a save or a later refresh confirms a new display name or purpose, update
the [composer suggestions](composer.md#slash-workflow-suggestions) for the next
query. Editing only the instructions or files leaves those suggestions intact.

For instructions, files and automation rules, keep the save error visible
when a refresh updates untouched fields. Clear the error when the user edits
the form or the confirmed values match all pending edits. A new automation
has no saved rule to compare against, even when submitting valid defaults.

## Automations

List the signed-in member's own trigger rules under `Automations` (any member
who can run a workflow, including shared ones, can create personal rules;
system-managed rules stay read-only).

- **Row layout:** `12dp` vertical padding; event heading, wrapping watched
  source and matching conditions, live status (`Enabled` / `Paused` / `Needs
  connection`), optional recovery guidance on its own line, and wrapping
  actions (`8dp` gaps). Wrap long names, IDs, and patterns in full.
  - *Schedules:* Frequency, local time, and zone label (e.g. `Shanghai (UTC+8)`),
    plus server-confirmed next run once enabled. Use the UTC offset at that
    run or, for Once, at the scheduled instant even while paused. Include the
    Once zone and offset in the action label and deletion confirmation so
    the two occurrences of a repeated hour are distinguishable. Resolve
    zone IDs case-insensitively for both the row and the picker. Preserve
    the latest confirmed rule's spelling when the user returns to the same
    zone, even after changing frequencies. Match the picker's location,
    including aliases. Distinct locations can have the same offset.
  - *Chat run finished:* Full watched chat ID, matching run outcomes
    (completed/failed/canceled by default), and optional output pattern
    (distinct from rule enabled/paused status).
  - *Google Forms / Notion:* Form title or Notion parent page / data source /
    watched page title (labeling page vs. data source separately; falling back
    to full ID when blank; appending IDs whenever distinct sources with the
    same label share a trimmed title).
  - *Gmail / GitHub / Calendar:* Thread/label/message filters, repositories and
    filters, or calendar IDs.
  - *Webhook received:* Full rule ID (keeping webhook URL and signing secrets
    private).
- **Creation & connections:** New rules start paused; after saving/closing an
  editor, scroll to and focus the saved rule. Gmail rules allow sender, To,
  Cc, subject, body and exact thread ID. Require all conditions. Each text
  field supports contains, contains any, excludes and excludes any. Keep
  alternative terms individually editable. On refresh, keep local changes
  and removals, and apply confirmed updates to untouched conditions. Treat
  each field and operator pair, including all its alternatives, as one
  condition. Require an explicit all-mail choice before submitting an
  unrestricted trigger. Clearing the last condition leaves Save disabled.
  Calendar rules require a trimmed Calendar ID. Both
  require a healthy connection before saving—keeping `View connections` beside
  `Save` (returning from Connectors with edits intact) and showing `Needs
  connection` + `View connections` on existing rules while keeping already
  enabled rules pauseable. Unknown creation results show
  `Couldn’t confirm creation. Close the editor and check the rules before
  trying again.` inside the editor.

## Schedule editor

On the Add/Edit Automation page, choosing `Schedule` presents frequency
(`Weekdays`, `Daily`, `Weekly`, `Monthly`, `Custom cron`, `Interval`, `Once`), optional weekday or day-of-month
picker (`16dp` field gaps, animated height change), native time picker, and
shared [time zone picker](settings.md#time-zone) (preserving numeric clock time
when changing zones; server scheduling owns DST and next run).

| Frequency           | Controls                                                                                                                               | Validation & semantics                                                                          |
| ------------------- | -------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `Weekly`            | Wrapping multi-select `FilterChip` group (`Run days`, Mon–Sun, `4dp` row gaps, leading `check` when selected, full weekday TalkBack).  | Starts empty; requires `>= 1` day; canonicalized Mon–Sun regardless of tap order.               |
| `Monthly`           | Read-only outlined single-select `Day of month` (`1–31` scrollable menu) with fixed supporting text `Runs only in months with this date.` | Starts empty; choose one day (`31` skips shorter months; `29` runs in leap years for February). |
| `Weekdays` / `Daily`| Frequency, time, and time zone only.                                                                                                   | No extra date selector.                                                                         |

Custom cron exposes the unmodified expression and time zone. The server
validates the expression and supplies the next run. Interval accepts a
positive whole duration measured after completion. The first run can start
immediately. Once uses a Material date picker, time and zone for a future
instant. Disable Save and show the time error when the chosen instant passes,
including on return to the app. Reject nonexistent local times and distinguish
repeated times. Once a valid instant is selected, use it as the reference
for the zone field and picker. Confirming an unchanged date, time or zone
preserves the chosen offset and any seconds in the original timestamp.
When the chosen date, time and zone match the latest confirmation, keep
its precision, whether the user returned to that time or a refresh caught up.
For repeated times, require the user to pick the occurrence again after a
date, time or zone change. Save a different occurrence at the selected minute,
including when only the offset changes. Restore seconds and milliseconds only
for the confirmed occurrence.

When first switching frequencies, start with the previous wall time and zone.
On return, restore that frequency's edits, including across refreshes of
another frequency. An untouched frequency follows its latest confirmed values,
even if you opened it earlier and saw the defaults. If the current frequency
has no outstanding edit and a refresh changes the frequency, show the newly
confirmed schedule with Save disabled.

Refresh each frequency against its own previous inputs, including while
another frequency is visible. Selecting a frequency does not count as editing
its defaults. Keep edited inputs and accept updates to untouched inputs.
For calendar presets, compare the time, zone, set of weekdays and day of
month independently. For custom cron, compare the expression and zone
independently. Keep the interval number and unit together, and treat a
one-time schedule as one instant. When a confirmed value matches an edit,
that input follows later updates even if a different input is still edited.

Compare only the submitted schedule for `Save` eligibility. When switching from
a preset to custom cron, both the stored expression and the preset's generated
expression leave Save disabled in the same time zone. For example, a stored
`00 09 * * *` also matches `0 9 * * *`. Changing interval units without
changing the duration leaves Save disabled. On refresh, keep the edited interval
number and unit even if they describe the previous duration. Compare that
input with the latest confirmed duration. A clock time carried over to
Interval or Custom cron and an automatically determined Once offset do
not count as edits.

## Verification

- Verify `Only me` above `Workspace shared` grouping, fixed `New` slot across
  loading/empty/search states, command badge contrast, and `Use in chat`
  handoff + return.
- Verify all automation source displays (including duplicate-title Notion/Form
  disambiguation, webhook IDs, and Gmail/Calendar `View connections` round-trip).
- Verify weekly chip wrapping, monthly `1–31` selection, canonical dirty-state
  checking, custom expression preservation, and `320dp` / `200%` font layout.
- Change a schedule elsewhere while alternate frequencies have unsaved inputs.
  Reopen each frequency and verify its inputs and Save state. Edit only the
  time while another client changes the weekday. Verify the submitted schedule
  includes both changes and reverting the time disables Save. Change a Gmail
  sender while another client adds a body exclusion and verify both are saved.
- Exercise interval and one-time editing, compound Gmail conditions, sharing
  and deletion boundaries, file replacement and import expiry. Verify failed
  writes retain drafts and confirmed changes reach other entry points.
