# Workflows and automation

## Catalog and detail

Host the workflow catalog inside the `Workflows` category of the unified
[workspace search](inbox.md#workspace-search) omnibox hub, using the shared
search field to filter by name, purpose, or command and the
[shared tool directory](../shared/components.md#tool-directory-and-actions)
rows and memory cache. Filter scope from the trailing `filter_list`
`WorkspaceMenu` on the category strip in order: `All`, `Only me` (private
workflows only), and `Workspace shared` (including shared workflows the current
user manages), highlighting the filter icon with `SecondaryContainer` /
`OnSecondaryContainer` whenever a scope other than `All` is active.

In `All` scope (both blank query and keyword search), partition matching rows
into two Material 3 segmented [list rows](../shared/components.md#list-rows)
groups—`Only me` first, then `Workspace shared`—omitting an empty section when
the other has items so personal workflows remain above large shared workspace
catalogs. Show purpose, visibility and trigger in each row. Use the generic
workflow icon for manual or mixed triggers, or the specific icon for a single
trigger, such as calendar for schedule or envelope for Gmail. List mixed
trigger types in the supporting line.

Place a fixed-slot 48dp-minimum header row at the top of the `Workflows` body
(16dp start inset, with the trailing `New` `TextButton`'s 16dp trailing content
padding aligning flush with the 16dp outer edge of the search pill and segmented
cards).
The start slot shows the leading section or scope heading (`Only me`,
`Workspace shared`, or `Workflows` before rows resolve) while the trailing
`New` button stays in the same slot across cold-start loading, empty, failure,
and content states, disabled in place during cold start until workspace
readiness. Catalog rows and their loading placeholders use 16dp-inset Material
3 segmented [list rows](../shared/components.md#list-rows) so their outer card
trailing edges align with the expanded search field and row content sits at a 32dp
inset.

When a committed keyword has no matching workflows, replace the catalog header
and rows with the search empty state and its clear-query action. Clearing the
query restores the catalog header and `New` action.

Tapping a workflow row from `Workflows` or from an `All` keyword result opens
workflow detail directly with no intermediate summary sheet. Open a full detail
page on phones or the right detail pane alongside the omnibox hub on wide
windows. In wide layout, filtering or searching in the start pane keeps the
right detail open; switching omnibox categories or closing the hub while the
editor has unsaved changes triggers the shared discard confirmation. Back
preserves catalog query, scope, scroll position, and row focus. Use the
[catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
for list, detail and automations, and shared read states. Chat slash candidates
have their own [persistent directory](composer.md#slash-workflow-suggestions).

Detail starts with name, purpose, command and sharing scope. The command
label uses [`OnSurface` text on `SurfaceContainerHigh`](../shared/components.md#color-exceptions),
8dp corners, 12/16sp text, 4dp vertical and 8dp horizontal padding.
Use equal primary tabs for
`Instructions` and `Automations`, pinned when they reach the top of
content. Keep each tab's scroll position. Give the newly selected
tab body a [150ms fade-in](../shared/components.md#in-place-motion) from
partial opacity, leaving the tabs, detail header and Use in chat bar at
full opacity. Render Instructions as text.
Pin the filled `Use in chat` action to the bottom of the detail.
It inserts an editable command into the new-chat draft. Run only on
Send. An in-progress handoff survives rotation while the workspace is active.
Leaving the workflow or its search cancels an unfinished handoff. Returning from
the draft restores the original tab. The editor uses its own fixed primary and
secondary actions.

Opening or leaving a direct workflow, following its `Use in chat` action
and returning to it, and entering or leaving the editor use
[horizontal slide-over page motion](../shared/components.md#motion).
The editor's app bar moves with the editor inside its pane. The wide detail
body retains its position through the transition.

## Workflow editor

Use the Material 3 `TextButton` for `New` with native `Primary` in the
`Workflows` tab header row. Open a chat where the user describes the repeated
work and confirms the instructions to save a private workflow. Enable metadata
editing
when the user can manage the workflow. Keep display name separate
from the command. Submit the display name verbatim, with a limit
of 256 characters. Purpose can be blank and has a 1,024-character
limit. Instructions are optional and follow the workflow's current
length limit. Use raw text in a multiline outlined field, including
Markdown image syntax. Use the shared [edit and discard rules](../shared/state-and-feedback.md#editing-and-saving)
and confirmed saves and sharing. An affected authorized scope
updates only after confirmation.
Reserve supporting space for validation. Show the field's error after
leaving an edited field or confirming that field with the keyboard.
Save remains disabled while the input is invalid.

## Automations

Show the member's own Trigger Rules under Automation. A member who can
use a workflow, including one shared with the workspace, can create a
rule for themselves. System-managed rules are read-only.

- Give each row 12dp above and below. Start with the event name as a
  heading. Show the watched source and then its matching conditions on
  wrapping supporting lines. Put the live rule status below the details,
  followed by any recovery guidance and the available actions. Use a
  wrapping row with 8dp gaps so actions can follow the status on the same
  line when there is room. Give connection guidance its own line before
  actions. Let long names, IDs and patterns wrap in full.
  Schedules retain their frequency, local time and zone label, for example
  `Shanghai (UTC+8)`.
- For `Chat run finished`, identify the watched chat by its full ID.
  The workflow response supplies no watched title. Show the matching run
  outcomes (completed, failed and canceled by default), then the output
  pattern if configured. Keep these outcomes distinct from the rule's
  enabled or paused status.
- Show the Google Forms title or the Notion parent page, data source or
  watched page title. Label page and data source scopes separately. Use
  the full source ID for a missing or blank title. When different sources
  with the same label share a title, include their IDs alongside the title.
  Ignore leading and trailing whitespace when comparing titles and keep
  the original text for display. Multiple rules watching the same object
  do not make its title ambiguous.
  Keep Gmail thread or label, message filters, GitHub repositories and
  filters, and calendar IDs visible under their event headings.
- For `Webhook received`, show the full rule ID. Multiple webhooks can
  deliver to the same chat. Keep the webhook URL and signing details private.
- Save with the [shared form fields](../shared/components.md#outlined-fields-and-form-actions).
  New rules start paused. Enable, pause, and action-required status
  update the same row after server confirmation. Return focus to its
  applicable action. After saving or closing either a schedule or event
  rule editor, reveal the saved or edited rule and restore focus to it.
  Scroll if the tabs cover its heading or its status and actions extend
  below the viewport. Enabled schedules show the server-confirmed next run.
- Gmail and Google Calendar rules require a usable connection before
  saving. Keep the edit and `View connections` next to Save while unavailable.
  Return from Connectors with the same input and restore Save when
  eligible. An existing rule needing access shows `Needs connection` and
  `View connections`. An already-enabled rule remains pauseable. Return to that
  rule and its available control.
- A Gmail rule requires text in Subject contains. A Google Calendar
  rule requires a Calendar ID after trimming. Show missing values in
  the corresponding field's supporting line.
- On failure or unknown result, keep confirmed values, input and
  actionable status. Unknown creation uses `Couldn’t confirm creation. Close the editor and check the rules before trying again.` in the editor.
  Normal sync updates the rules list.

## Schedule editor

Use the shared Add/Edit Automation page. Selecting Scheduled presents
frequency, then weekday or month date when applicable, followed by
time and time zone. Use `Weekdays`, `Daily`, `Weekly`, and `Monthly` for the
four frequency choices. Only weekly and monthly have the extra field.
Use a native time picker from the outlined time field and the common
[time zone picker](settings.md#time-zone). Interpret the wall-clock
time in the saved rule zone. Changing the zone preserves its numeric
clock value. Server scheduling determines daylight saving behavior
and the next run.

| Frequency         | Native selection and layout                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       | Submission                                                                                                                                                                                                                          |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Weekly            | A wrapping group of [multi-select `FilterChip` controls](../shared/components.md#search-bars-and-filters), Monday through Sunday, labelled `Run days`. Use 4dp between rows. Grow for large text. Use `OnSurfaceVariant` for the unselected foreground and default disabled treatment and state layers. | Start empty. Require one or more arbitrary distinct days, contiguous or noncontiguous. Compare and show in Monday–Sunday order, ignoring selection order. Focus stays on a toggled chip. TalkBack announces full weekday and state. |
| Monthly           | Read-only outlined single-select `Day of month`. Menu lists numbers 1–31 in order, scrolls within the window and brings a current selection into view. Select applies and restores field focus. Cancel or Back retains the original number and focus. Use fixed supporting copy `Runs only in months with this date.`                                                                                                                                                                                                             | Start empty. Choose one day of the month. Skip months without that day. A rule on day 31 skips shorter months. February 29 occurs in leap years.                                                                                    |
| Weekdays or daily | Frequency, time and time zone, with their usual controls.                                                                                                                                                                                                                                                                                                                                                                                                                                                                         | No date selection required.                                                                                                                                                                                                         |

Use 16dp between fields. Keep the common outlined frame and 12/16sp
`OnSurfaceVariant` supporting area 4dp below selection, expanding to
fit the text. Focus remains on the frequency field when changing it.
Animate necessary date-region height changes with the shared size
transition. Chip changes use default feedback. At reduced motion
reflow directly. Use identical roles and geometry in light and dark.
Short windows and 200% text preserve field order, wrap chips and scroll
the editor and date menu so Save stays reachable.

Retain both frequency-specific edits and the shared time and zone when
switching frequency. Save requires a valid value for the active
frequency, valid time, and a zone. For an existing rule compare the
actual canonical submitted values. Hidden date edits are outside that
comparison. Returning to the original equivalent selection disables
Save. On readback restore compatible frequency, weekday set or date,
time and saved zone. Expressions outside the four presets retain
their existing summary and time zone. Preserve those rules without
opening a preset editor that would rewrite them.

Save uses original controls, preserving selections if the request
fails. After confirmation focus the saved rule. A new rule is paused
and an existing rule keeps its activation state. After enabling,
display the next run supplied by the server.

## Acceptance scenarios

- Switch between Instructions and Automations while scrolled. Check that the
  tab strip and Use in chat stay in place during the fade, each tab returns to
  its saved scroll position, and zero animation scale shows the new body
  immediately.

- Open a direct workflow, choose `Use in chat` and return. Open its editor and
  discard an edit. Verify motion direction, restored tab and focus, and fixed
  detail geometry on a wide window.

- In compact and wide catalogs, compare the search field edges with the outer
  edges of segmented catalog cards and loading placeholders. Verify that card
  edges and leading tiles stay aligned when loading placeholders resolve.
- In light and dark modes, verify that the read-only slash command has a
  neutral background and stays distinct from the adjacent sharing scope.
- Open Workflow detail at default text size in a pane wider than 720dp.
  Verify the body and actions share the 720dp cap. Repeat at 320dp with 200%
  text and verify that content wraps and the actions stay reachable.
- Compare chat rules with different watched IDs and outcomes, including
  rules without an output pattern. Compare named and untitled Notion
  sources, both update scopes, and same-name forms. Check that two Notion
  data sources whose names differ only by a trailing space show distinct IDs.
  Distinguish two enabled webhooks that deliver to the same chat by their
  rule IDs. At 320dp and 200% text, scroll to the correct Pause or Enable
  action. Verify system-managed rules still show their details and status
  without editing or toggling.
- Create a weekly rule with no selection, then one day and several
  nonconsecutive days. Read back single and multiple days. Switch to
  monthly and back. Verify the canonical set and disabled Save on an
  equivalent edit and check selected chip appearance and focus.
- Open day selection on an existing rule for day 31. Verify range
  1–31, return focus on cancel, and confirm the server skips shorter
  months. Exercise leap and nonleap years for February 29 and a
  fractional-offset rule zone different from the device's.
- Use compact height and 200% font, in light and dark, with reduced
  motion and a wide window. Verify weekday wrapping and reach,
  accessible state, the scrollable date selector, keyboard and save.
- Read a custom expression, fail a save, and check the preserved
  expression or edit. Confirm saved creation appears paused and the next
  run first appears on enablement. Verify connection-required loss and
  restoration on an event rule.
