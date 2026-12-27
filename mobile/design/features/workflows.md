# Workflows and automation

Full workflow management (catalog with `Only me` / `Workspace shared` grouping,
workflow detail with `Instructions` and `Automations` tabs, sharing and
deletion, supporting files, workflow metadata/instruction editor, personal
automations, and the schedule editor) is currently shipped on **Android**. On
**iOS**, users invoke workflows from the
[composer `/` menu](composer.md#slash-workflow-suggestions) and the
[Workspace search](workspace-search.md) `Workflows` scope (which starts a new
chat draft prefilled with `/name `), follow external Web links from automation
message annotations, and act on paused-automation cards in
[For You](for-you.md).

## Catalog and detail

Currently implemented on Android for full directory browsing and detail
management. Host the workflow catalog inside the `Workflows` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
name, purpose, or command), catalog cards ([Catalog
cards](connectors.md#catalog-cards)), and the
[ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Expose scope filtering (`All`, `Only me`, `Workspace shared`) in the trailing
`list-filter`
[secondary-filter menu](../shared/components.md#search-bars-and-filters).

Search, detail, and chat share one command list per authorized workspace.
Search loads the full catalog. Chat reuses that request and can show cached
commands while it waits. When a send is accepted during a search, wait for
that search before recording recent use, even if chat started loading first.
If search closes before the result arrives, chat can fetch just the command
fields it needs. After a workflow creation or reconnect, confirm the current
command IDs before recording recent use, even if the picker was closed.
If that read fails, keep the displayed choices and skip recording that send.
Only command fields and confirmed recent IDs are cached on disk.

When a chat creates a workflow, refresh the open catalog and that chat's
active command suggestions. Preserve the
[current query and visible order](composer.md#slash-workflow-suggestions).
Rule changes refresh the open directory and selected detail. Connection and
account access changes recheck connector availability and refresh rules
that carry account settings or reconnection warnings. On reconnect, refresh
all active views. Keep edits in place and wait for pending saves before
refreshing the affected workflow.

A command refresh updates known names, titles, and purposes by ID, including
chat automation headings. It cannot change permissions, remove a shared row
or its personal rules, or extend their cache lifetimes. A newer command read
wins over an older detail for command fields even if the detail finishes last.
The detail can still supply instructions. Keep edited fields intact and refresh
untouched fields. Remove inaccessible data on confirmed access loss and ignore
earlier responses for that data.

When a private workflow changes its command and the shared workflow takes
back the old name, offer the old name only for the shared workflow. Until
the private workflow's new name is known, hide its obsolete entry and rule
actions. Show its details and personal rules again under the confirmed name.
If another shared detail identifies the private command, offer it immediately
even when its old name has already disappeared. Keep the purpose from that
private ID when known. A shared workflow overridden by a private one stays
visible and manageable with its existing permissions.

- **Grouping:** In `All` scope (blank or searching), split matching workflows
  into two groups—`Only me` above `Workspace shared`—omitting empty groups. Each
  workflow is its own card, the connector catalog's
  ([Catalog cards](connectors.md#catalog-cards)): `8dp` apart, `44dp` logo tile,
  name, supporting lines, `16dp` chevron. The Android loading card reserves
  one line for the purpose and one for visibility and trigger. Show
  purpose, visibility, and trigger per row (single-trigger icons:
  schedule/calendar `calendar`, chat `message-square`, Gmail `mail`, other
  events `zap`; generic `workflow` for manual or mixed triggers, listing mixed
  types in the supporting line). A row's status uses a
  `6dp` dot `6dp` before a `bodySmall` `OnSurfaceVariant` label that names the
  state, the dot in status green (`Success`) for enabled automations and
  `QuietMark` while paused. `Needs connection` uses the shared attention label
  (an orange `triangle-alert` glyph before words in the text color). Amber is
  never a
  status color; it stays for a primary commit.
- **Fixed catalog actions:** Place a `>= 48dp` header row at the top of the
  `Workflows` body (`Only me`, `Workspace shared`, or `Workflows` while
  loading) with trailing `Import skills` and `+ New` text buttons. The last
  action's words end at the `16dp` page edge. Wrap at narrow widths or large
  text sizes. Keep both actions across loading, empty, failure, and content
  states, disabled until ready. With no keyword matches, replace the header and
  rows with the search empty state and clear-query action.
- **Import skills:** Open a scrollable dialog with Claude Code and Codex
  choices. Explain that the member should paste the sensitive instructions
  only into their own desktop session. Create a session on explicit copy.
  A second copy uses the same unexpired session. Keep Close available during
  a request. Never display the instructions or put them in saved state.
  Show waiting feedback after copy and the names of confirmed imports as
  they arrive. Refresh the catalog and read results again on return. A desktop
  import also refreshes the open directory and active command suggestions
  after the dialog closes. Recheck command IDs before recording recent use
  because a private import can override a shared name. After expiry keep
  showing results and offer a new copy. A failed copy leaves the
  previous results intact. Retry a failed result read without copying again.
  Changing providers, closing, or leaving the workspace forgets the selection
  and credential. Reopening starts fresh.
- **Detail layout:** Tapping any workflow row opens workflow detail directly
  (full screen on phone, detail pane on wide screens;
  [360ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
  for direct entries, `Use in chat`, and editor transitions). Show name in
  Title 3 (`20sp` SemiBold), purpose in `bodyLarge` `OnSurfaceVariant`,
  read-only command badge (`OnSurface` on the neutral `SurfaceContainerHigh`
  fill, small `8dp` shape, `bodySmall`, `4 × 8dp` padding per
  [color exceptions](../shared/foundations.md#color-exceptions)), and sharing
  scope above pinned equal `PrimaryTabRow` tabs (`Instructions` rendered as
  text, and `Automations`, each preserving scroll position with
  [150ms tab body fade](../shared/motion.md#in-place-transitions)). The tab row
  keeps Material's tabs, drawn in ink: selected label and indicator
  `OnSurface`, unselected labels `OnSurfaceVariant` (never amber, which is kept
  for a commit). Section headings inside a tab (`Instructions`, `Automations`)
  use the shared section header (`titleSmall`, `15sp` Medium `OnSurface`), with
  their tonal action at the trailing edge.
- **`Use in chat`:** Pinned filled bottom `Button` inserting an editable
  command into the new-chat draft (never auto-sending; surviving rotation while
  in flight, cancelling if leaving the workflow, restoring the prior tab on
  return). Use the current command for this ID and recheck both on tap.
  A direct link can use a confirmed, unshadowed detail until the first list
  is available. If the command disappears or another ID takes it over, disable
  the button and explain why. Keep the accessible detail and unsaved edits.

### Platform differences (Catalog and detail)

- **Android:** Ships the full `Workflows` directory inside Workspace Search
  (with scope filter, `Only me` / `Workspace shared` grouping, `Import skills`,
  and `+ New`), workflow detail (`Instructions` and `Automations` tabs),
  sharing, deletion, supporting files, metadata/instruction editing, personal
  automations, and the schedule editor described below.
- **iOS:** Does not yet ship a workflow detail screen, workflow editor,
  supporting-file editor, `Import skills`, or automation/schedule management UI.
  Users invoke workflows via the composer `/` suggestion menu (combined with
  project/personal skills when inside a project) or the `Workflows` scope in
  [Workspace search](workspace-search.md) (selecting a workflow opens a new chat
  draft prefilled with `/name `), open external Web links from automation
  annotations on chat messages, and act on paused-automation cards in
  [For You](for-you.md).

## Sharing and workflow deletion

Currently implemented on Android. The owner opens the detail overflow and
selects `Sharing`. Present one choice among `Only me`, workspace viewers, and
workspace editors. Explain that unsharing removes other members’ access. Keep
the selection when the role refreshes and disable Save until the current role is
known and the selection differs. If the selection or confirmed access changes
before a Save tap is handled, ignore that tap and keep the dialog open.
If the save response is lost, keep the choice
and wait for a fresh confirmation before allowing another change. The previous
visibility alone cannot confirm that the workflow is still private.
Confirmed sharing updates the detail and catalog together.
A successful role read keeps the workflow visible if an earlier catalog
omitted it. It cannot restore an absent chat command or overwrite a newer
title, command, or purpose.

Viewers may read instructions and files, run the workflow, and maintain their
own automations. Editors may also change workflow content. Confirm this
permission on shared detail, including when the catalog first reveals
sharing. Closing a detail releases file contents and the shared role. Opening
the same workflow again from chat can show cached metadata while checking
the role, but must wait for confirmation before enabling shared edits.
An open file follows the current role. Show selectable text while waiting
for permission or viewing a file. Enable editing in place when access arrives.
If an editor becomes a viewer, keep an unchanged file open for reading.
After an edit is forbidden, disable submission while checking the
role. If the workflow is still visible, retain unsaved changes in the editor
and explain why editing is unavailable. Resume when access returns or allow
discard. Remove inaccessible content when the workflow is no longer visible.
If the detail read before saving or deleting a file is denied, immediately
remove the workflow, its draft, and its command without waiting for a retry.

Only the owner sees `Delete workflow`. Name the workflow and explain that
deleting it permanently removes its files and every member’s automations.
Keep chats and started runs. Disable actions during submission. After
confirmation, remove the workflow from the catalog, command suggestions, and
rules, then return to the originating catalog or chat. Keep the historical
trigger readable without a link. A rejected deletion keeps the workflow
available and shows an error.

## Supporting files

Currently implemented on Android. List relative paths under `Instructions`. Open
a file to read or edit its text. `Add file` offers a blank document or the
system file picker. Only new files and imports have a path field. Match the
single-line field when checking and saving a new name. Ignore carriage returns,
treat line feeds as spaces, and trim surrounding whitespace. Preserve an
existing file’s exact path when a refresh requires confirmation or the original
disappears.

Accept UTF-8 text and relative paths of 1–256 characters. Keep Save disabled if a
path or file contains a NUL or an incomplete Unicode character. Encoding it
could change the text or make the path match another file. Reject empty or dot
segments, `..`, backslashes, the generated root `SKILL.md`, file and
directory conflicts, and names over 255 UTF-8 bytes. Limit the resulting set
to 500 files and 5 MiB of content. A replacement frees the previous file’s
slot and bytes. Explain a failed import beside `Add file`, including when no
system picker is available or the file is not from an external provider.

Confirm replacement or deletion against the reviewed path and text. Show
the existing path and selectable text before replacement. Canceling returns
to the draft. A change to that text invalidates confirmation even at the
same byte count. Keep modified text as an addition if its original disappears.
An addition matching an existing path and text needs neither Save nor a
discard prompt.

For all file changes, read the full set again, stop on missing or inconsistent
contents or a changed target, and preserve the latest siblings. When a
complete read reveals a conflict, show that version and keep the draft.
Refresh the shared role separately. Read the detail again if the response
was incomplete or the server rejected the write with a conflict. The API
replaces the entire set without a client revision precondition. Another
write between the final read and the start of the update can still be lost.

Omit files from unrelated edits. Show confirmed metadata immediately after
saving. Refresh missing bodies and keep file actions disabled until the
current text arrives. Keep the saved metadata visible on a read failure.
Only the open detail retains text in memory.

## Workflow editor

Currently implemented on Android. `New` starts a chat where the user describes
repeated work and confirms saving a private workflow. Editable workflows expose
metadata editing (keeping display name separate from command): verbatim display
name (`<= 256` chars), optional purpose (`<= 1,024` chars), and optional
raw-text instructions in a multiline `OutlinedTextField` (including Markdown
image syntax). Follow
[shared editing and discard rules](../shared/state-and-feedback.md#editing-and-saving),
showing field errors on blur or keyboard confirm and keeping `Save` disabled
while invalid.

## Automations

Currently implemented on Android. List the signed-in member's own automations
under `Your automations` (any member who can run a workflow, including shared
ones, can create personal ones; system-managed ones stay read-only). Interface
copy says "automation", never "rule". They stand in one card with `16dp`-inset
hairlines between them.

A chat's own `Automations` page is a grouped page: `GroupedBackground` through
the top bar, white cards, no line under the bar.

- **Row layout:** `16dp` sideways and `12dp` vertical padding; event heading
  (`titleMedium`), wrapping watched source and matching conditions, live status
  (`Enabled` / `Paused` / `Needs connection`, with the catalog row's status dot
  colors), optional recovery guidance on its own line, and wrapping tonal
  actions (`8dp` gaps). Wrap long names, IDs, and patterns in full.
  - _Schedules:_ Frequency, local time, and zone label (e.g. `Shanghai (UTC+8)`),
    plus the next run when the server supplies one. Use the offset at that
    run, or at the one-time occurrence even when paused. Show the zone and
    offset for Once in the action label and confirmation so repeated local
    times are distinguishable.
  - _Chat run finished:_ Full watched chat ID, matching run outcomes
    (completed/failed/canceled by default), and optional output pattern
    (distinct from rule enabled/paused status).
  - _Google Forms / Notion:_ Form title or Notion parent page / data source /
    watched page title (labeling page vs. data source separately; falling back
    to full ID when blank; appending IDs whenever distinct sources with the
    same label share a trimmed title).
  - _Gmail / GitHub / Calendar:_ Thread/label/message filters, repositories and
    filters, or calendar IDs.
  - _Webhook received:_ Full automation ID (keeping webhook URL and signing secrets
    private).
- **Creation & connections:** New rules start paused; after saving/closing an
  editor, scroll to and focus the saved rule. Gmail message rules can match
  the sender, recipients, Cc, subject, body, and exact thread ID. Require all
  conditions. Each text field supports contains, contains any, excludes, and
  excludes any. Show each alternative as a separate input. Clearing the last
  condition disables Save until the member chooses to match all incoming
  mail or adds a filter. Show an unrestricted rule explicitly in the list.
  Calendar rules require a trimmed Calendar ID. Both require
  a healthy connection before saving—keeping `View connections` beside `Save`
  (returning from Connectors with edits intact, with the `A <service> connection
  is required to save this automation.` attention label showing a warning
  `triangle-alert` glyph before ink text) and showing `Needs connection` + `View
  connections` on existing rules while keeping already enabled rules pauseable.
  The editor's
  heading uses the same Title 3 as the detail. Unknown creation results show
  `Couldn’t confirm creation. Close the editor and check your automations before trying again.`
  inside the editor.
- **Refreshing an editor:** Keep local changes and removals. Update untouched
  Gmail conditions from the latest rule, treating each field and operator
  pair as one condition. Keep errors on unrelated refreshes and clear them
  on an edit or once the server confirms the requested change. Keep new-rule
  failures visible even if the member submitted the defaults.
- **Delete automation:** The personal rule’s overflow menu opens a separate
  destructive confirmation. Identify the schedule or event and explain that
  pending triggers are canceled. Keep the row while saving. On confirmation,
  remove only that rule from the directory, detail, and chat. On rejection,
  keep the row and show the error. Keep the workflow, sibling rules, existing
  chats, and runs that have started.

## Schedule editor

Currently implemented on Android. On the Add/Edit Automation page, choosing
`Schedule` presents frequency (`Weekdays`, `Daily`, `Weekly`, `Monthly`,
`Custom cron`, `Interval`, `Once`), optional weekday or day-of-month picker
(`16dp` field gaps, animated height change), a Material 3 time picker (dial, or
typed fields in a narrow or short window and at large text; ink selection,
12/24-hour from the system), and the shared
[time zone picker](settings.md#time-zone) (preserving numeric clock time when
changing zones; server scheduling owns DST and next run).

| Frequency            | Controls                                                                                                                                  | Validation & semantics                                                                          |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `Weekly`             | Wrapping multi-select `FilterChip` group (`Run days`, Mon–Sun, `4dp` row gaps, leading `check` when selected, full weekday TalkBack).     | Starts empty; requires `>= 1` day; canonicalized Mon–Sun regardless of tap order.               |
| `Monthly`            | Read-only outlined single-select `Day of month` (`1–31` scrollable menu) with fixed supporting text `Runs only in months with this date.` | Starts empty; choose one day (`31` skips shorter months; `29` runs in leap years for February). |
| `Weekdays` / `Daily` | Frequency, time, and time zone only.                                                                                                      | No extra date selector.                                                                         |

- **Custom cron** accepts an expression of up to 100 characters and a time
  zone. The server checks the expression and computes the next occurrence.
- **Interval** accepts a positive whole number of seconds, minutes, or hours
  that fits in 1–2,147,483,647 seconds. The first run can start immediately.
  The interval starts after completion.
- **Once** uses a Material date picker, time, and zone. Show an error for
  nonexistent local times. For repeated times, offer both UTC offsets and
  require a choice after a date, time, or zone change. Disable Save when the
  selected instant passes, including on return. Use the selected occurrence
  for zone labels in both the field and picker. Restore seconds and fractional
  seconds when returning to the confirmed occurrence. A different occurrence
  uses the selected minute.

Start each frequency with the previous wall time and zone. Retain its own
inputs across switches. An unedited schedule follows a confirmed change of
frequency. Merge time, zone, weekday set, month day, and cron expression
independently against each frequency’s latest baseline. Keep a duration
and its unit together, and treat a one-time occurrence as one instant.
Distinguish locations even when their offsets match. Preserve the confirmed
zone ID when reselecting its picker entry.

Compare the active submission to the confirmed schedule. Equivalent durations
and the preset or stored spelling of the same cron keep Save disabled. Keep
the member’s enabled state on edits.

## Action bars

Currently implemented on Android. `Use in chat` on the detail and `Cancel` /
`Save` in the editor stand at the trailing edge at their natural width, `8dp`
apart and `8dp` from the bar's top and bottom, with no line above them.

## Verification

- Check the Android loading cards against a workflow with a short purpose
  and a single status line. Longer content can grow the card.
- On Android: change sharing among all three roles. Downgrade and restore an
  editor with unsaved changes. Verify owner actions stay unavailable to
  non-owners.
- On Android: open files as viewer and editor. Check narrow screens and large
  text, picker cancellation, rejected imports, invalid text, reserved paths,
  byte limits, same-size changes, and incomplete reads. Confirm that editing
  instructions leaves files intact and editing one file preserves newly
  edited siblings.
- On Android, cancel Discard using touch and a hardware keyboard. Verify the
  field selection and keyboard visibility. Refresh to a matching draft and
  check that Discard closes without leaving the editor. Check that a refused
  action does not signal success and a write failure appears above the actions.
  Check the same rate limit during the file read and the update. The read
  failure uses muted text, while a rejected update uses red. Keep an
  unconfirmed result muted.
- On Android: reject and confirm owner deletion from the catalog and a chat
  trigger. Check the original chat, command list, and personal rules after
  navigation.
- On Android: verify `Only me` above `Workspace shared` grouping, fixed `New`
  and `Import skills` slot across loading/empty/search states, command badge
  contrast, and `Use in chat` handoff + return.
- On Android: rename a private workflow that overrides a shared one. Verify
  both names, the private rules, and the recent workflow after sending,
  including when the shared detail opens before search finishes. Verify that a
  removed workflow stays unavailable after an older refresh completes.
- On Android: verify all automation source displays (including duplicate-title
  Notion/Form disambiguation, webhook IDs, and Gmail/Calendar `View connections`
  round-trip).
- On Android: verify weekly chip wrapping, monthly `1–31` selection, canonical
  dirty-state checking, custom expression preservation, and `320dp` / `200%`
  font layout.
- On Android: edit a time while changing weekdays elsewhere, and a Gmail sender
  while adding a body exclusion elsewhere. Verify the combined requests, consent
  for all mail, and connection recovery. Check both occurrences in a repeated
  hour and the missing hour in spring.
- On Android: cancel, reject, and confirm deletion with sibling rules present.
  Check the detail, directory, and chat after each outcome and after a lost
  response.
- On Android: verify no amber outside `Use in chat` and `Save`: ink tabs,
  green / quiet status dots that always carry a label, and the warning
  `triangle-alert` attention label (with ink text), in light and dark themes.
- On iOS: verify workflow invocation from the composer `/` menu and Workspace
  Search `Workflows` scope (opening a new chat draft prefilled with `/name `),
  external Web link handoff from automation message annotations, and
  paused-automation card actions in [For You](for-you.md).
