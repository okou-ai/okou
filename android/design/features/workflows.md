# Workflows and automation

## Catalog and detail

Use the [shared tool directory](../shared/components.md#tool-directory-and-actions)
for search by name, purpose, or command. Filter in order by All,
Private, and Shared with Workspace. Private includes private workflows
only. A shared workflow the current user manages remains Shared.
Show purpose, visibility and trigger in the row. Use the generic
workflow icon for manual or mixed triggers, or the specific icon for
a single trigger, such as calendar for schedule or envelope for Gmail.
List mixed trigger types in the supporting line.

The search field has 16dp side insets, and the `FilterChip` strip scrolls
edge-to-edge across the catalog column with 16dp internal start and end
padding. Align the toolbar's trailing `New` label with the end of the search
field, including when the catalog reaches its 730dp width cap. Keep the Back
button at the pane's standard start inset. Catalog rows and their loading
placeholders use 16dp-inset Material 3 segmented
[list rows](../shared/components.md#list-rows) starting 8dp below the filter
strip (or directly below a visible access notice) so their outer card edges
align flush with the search field edges and row content sits at a 32dp inset.

Open a full detail page on phones or the right pane on wide. In wide
layout, filtering the left pane keeps the right detail. Back preserves
catalog query, filter and scroll. Use the [catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
for list, detail and automations, and shared read states. Chat
slash candidates have their own [persistent directory](composer.md#slash-workflow-suggestions).

Detail starts with name, purpose, command and sharing scope. The command
label uses [`OnTertiaryContainer` text on `TertiaryContainer`](../shared/components.md#color-exceptions),
8dp corners, 12/16sp text, 4dp vertical and 8dp horizontal padding.
Use equal primary tabs for
`Instructions` and `Automations`, pinned when they reach the top of
content. Keep each tab's scroll position. Render Instructions as text.
Pin the filled `Use in chat` action to the bottom of the detail.
It inserts an editable command into the new-chat draft. Run only on
Send. Returning restores the original tab. The editor uses its own
fixed primary and secondary actions.

## Workflow editor

Use a top-bar Material 3 `TextButton` for `New` with native `Primary`.
Open a chat where the user describes the repeated work and confirms
the instructions to save a private workflow. Enable metadata editing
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

- Each row includes trigger and status. Use 12dp above and below and
  allow status to wrap below the condition. Event rules have source
  and matching conditions. Schedule rules have frequency, local time,
  and zone label, for example `Shanghai (UTC+8)`.
- Save with the [shared form fields](../shared/components.md#outlined-fields-and-form-actions).
  New rules start paused. Enable, pause, and action-required status
  update the same row after server confirmation. Return focus to its
  applicable action. After saving or closing either a schedule or event
  rule editor, scroll the saved or edited rule into view if needed and
  restore focus to it. Enabled schedules show the server-confirmed next
  run.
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
| Weekly            | A wrapping group of independently selectable Material 3 `FilterChip` controls, Monday through Sunday, labelled `Run days`. Use native visual height, 8dp shape and `labelLarge`. Set minimum touch target to 48 × 48dp, 8dp horizontal gap and 4dp between rows. Grow for large text. Reserve the selected check's slot so other chips stay in place. Use `SecondaryContainer` / `OnSecondaryContainer` selected and `OnSurfaceVariant` with `OutlineVariant` border unselected. Use default disabled treatment and state layers. | Start empty. Require one or more arbitrary distinct days, contiguous or noncontiguous. Compare and show in Monday–Sunday order, ignoring selection order. Focus stays on a toggled chip. TalkBack announces full weekday and state. |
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

- In compact and wide catalogs, compare the search field edges with the outer
  edges of segmented catalog cards and loading placeholders. Verify that card
  edges and leading tiles stay aligned when loading placeholders resolve.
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
