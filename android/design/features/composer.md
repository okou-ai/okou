# Composer, drafts, and delivery

## Input layout

Show the normal editable composer on the first frame of new and existing
chats. Keep input visible while history loads. Apply
[cold-start readiness](workspace.md#cold-start-entry-and-readiness) to the
actions. Within a ready workspace, `+` opens Chat Options from the first
frame and Send follows draft and attachment eligibility.

Center the shared `ChatComposerField` in its available pane. Cap the
composer layout at 768dp before applying its side insets. Use the same
horizontal frame bounds and base appearance in new chats, existing chats,
and [For You](for-you.md#directions-and-send-outcomes) at the same pre-IME
window size and available pane width. Use `SurfaceContainerLow`, 20dp corners
and 1dp `Outline` for the input frame. On input focus
draw a 2dp `Primary` outline inside the same bounds. Use 16/26sp
`OnSurface` text. For empty text show `Message` with the same size, spacing
and line height in supporting color. Align the empty cursor and hint
starts. Draft and selection include only actual input.

| Area                 | Specification                                                                                                                                                                                                                                                                                                                                       |
| -------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Outer insets         | 20dp per side on phone, 24dp from 600dp window width. Bottom 14dp on phone, 16dp in two panes shared with Inbox's floating action. Calculate from the available bottom edge after system insets.                                                                                                                                                    |
| Input interior       | 8dp start, 6dp end. Vertical 5dp per edge in one pane, 3dp in two. Text region has another 2dp start and 10dp end.                                                                                                                                                                                                                                  |
| Single and multiline | Center a single line in at least 48dp or one line height plus 22dp, whichever is larger. Use 6dp vertical inset for multiple lines, whether wrapped or entered. Anchor expansion upward and scroll within the text area above its cap. A default single-line wide composer has 56dp outer height including border and action area.                  |
| Height cap           | At standard text size cap the text area at 30% of pre-IME window height, clamped to 48–160dp. Measure attachments and outer padding separately. Grow for larger text while preserving available content.                                                                                                                                            |
| Actions              | `+` at the start uses the standard `IconButton` with 24dp supporting-color icon, 48dp target, and 8dp from the target's end to input text. Keep 6dp gaps for bottom action layout. End action is a Material 3 `FilledIconButton` with a 48dp touch area, 40dp circular visible container and 20dp send symbol. Use its enabled and disabled colors. |
| Operation feedback   | Place composer-specific status above input with 8dp horizontal inset, 4dp gap and 14/20sp supporting text. Send progress belongs to the pending bubble. Attachments, queue and task failures use their own regions.                                                                                                                                 |

Project targeting and For You use a floating destination above the input.
Keep text space, selection and neighboring message geometry consistent
through initialization, focus and submission.

### Reply follow-up

In an existing chat, display the [eligible reply suggestion](conversation.md#completion-and-follow-ups)
as a standard outlined Material 3 `SuggestionChip`. Show the Material
Symbols Outlined `lightbulb` and the suggestion text. Use component defaults
including the label style, icon size and touch target. Ellipsize after two
lines and expose the complete text to accessibility.

Float the chip at the start of the input frame, 6dp above it, using the
same alignment as [Send to](#project-target). Keep existing inline draft
recovery reachable above the input. A slash workflow panel takes precedence
while open. The chip follows the IME and leaves the input frame in place.

Each tap appends the original suggestion verbatim to the end of the
current draft and focuses the editor with the caret at the end. Preserve
existing text, attachments and references. Each tap adds another copy
with zero added separators. The chip stays available for the same
eligible reply, and only an explicit Send submits the draft.

Verify repeated taps in a populated draft with attachments, the caret and
keyboard, sending, returning to the same chat, and a short window with
large text and conversation feedback.

## Short windows and keyboard

Choose ordinary or compact composer from application window height before
IME. In compact height below 480dp, use 12dp sides and 8dp bottom before
insets. Keep one visible text line in a height of at least 48dp or the
scaled 26sp line height plus 16dp. Replace the inline attachment strip
with a 48 × 48dp attachment-count entry. Use an 18dp
`folder_open`, 12/16sp count, 2dp gap, 12dp corners, supporting color and
`Error` for attachment problems. The attachment panel uses the same cards,
96dp image area, and bottom `Done`.

Follow the union of keyboard and navigation insets with the platform
animation. Preserve the horizontal frame bounds when the keyboard opens.
In chats, preserve the composer mode and text height cap.
In very low remaining space allow the input region to scroll to
attachments and Send. Messages use remaining height. When the user
is at the end, keep following. During older reading keep its anchor.
Stop and jump placement follow [reading and live history](conversation.md#reading-and-live-history).
Use the compact full-screen panel with scrollable body and accessible Back
and submit for tool, task review and share details.

The For You direction editor uses the shared width and mode rules with a
[vertical layout exception](for-you.md#low-space-above-the-keyboard)
when space above the keyboard is limited.

## Draft persistence

Existing chats keep individual drafts of text, attachments and references.
Workspace Home and Project New Chat share the workspace new-chat draft.
Explicit entry chooses a default destination and reentry to the same edit
restores its selected destination. Retain input, cursor or selection,
scroll and keyboard across resize, Back and returns from other surfaces.

- Update existing chat draft indicators at edit, clear and send. Only
  meaningful text, attachment or reference counts. Pending or queued
  messages no longer count as drafts. A new edit during send is its own
  draft and indicator. Restore known indicators with the list before
  loading history and keep them through sync failure. A stale result
  cannot override a newer local edit or clear.
- Save locally first and silently. Retry recoverable failures up to the
  shared bounded budget. Final local failure keeps the current edit,
  references, attachments and insertion point in the open session. A
  subsequent edit starts another save. Cross-client synchronization is
  silent as well. Coalesce writes and bind confirmation to the submitted
  version. Keep unsupported remote draft content and suspend synchronization
  for that draft while Android cannot edit it.
- Open the available draft immediately. Apply a supported remote draft
  only when there is no newer unsubmitted local edit. Recover compatible
  legacy material only into a draft with no text, attachments or references.
  Send and retry use the frozen draft snapshot originally submitted.

## Project target

Show the floating `Send to` destination in a selected Material 3
`InputChip`. Use the component defaults for color, shape, border, label,
padding and interaction feedback. The enabled selected container uses
`SecondaryContainer`. Put the destination icon, when present, in the
leading slot, followed by a single-line label containing `Send to` and the
destination name. Ellipsize long labels. Use the trailing slot for a down
chevron when the chip has a destination picker.

In new chat, expose the chip as a button with the full `Send to` label and
keep the platform minimum touch target.

Align the chip's visible start with the input start, 6dp above the frame.
The overlay follows the input and IME without resizing the input or
moving surrounding content when the chip appears or leaves.

| Destination      | Leading icon                             | Single-line label                       | Notes                                        |
| ---------------- | ---------------------------------------- | --------------------------------------- | -------------------------------------------- |
| Outside Projects | None                                     | `Send to Outside Projects`              | Home default.                                |
| Existing Project | `folder`                                 | `Send to` followed by the Project name. | Default when started inside the Project.     |
| Pending Project  | `create_new_folder` (folder with a plus) | `Send to` followed by the chosen name.  | Keep the name in the draft until first send. |

Open the [shared selection panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
titled `Send to`. Show `Outside Projects`, then available Projects in list
order, then `New project`. Mark the current choice with a check. Use the
full-screen panel at compact height and let options scroll at large text
sizes. Selection closes the panel. Cancel preserves the choice. Selecting
New Project opens the name editor, focused and using
[Project name validation](inbox.md#project-management).
Use `Project name` and `Use this name`. Reopen a pending name for editing.
Name confirmation updates the draft metadata. Cancelling restores the
previous target. Keep text, attachments, references and cursor or selection
on every change. Restore focus and the previous keyboard state.

Freeze the target on Send. Keep the chip and chevron visible with the default
disabled selected appearance while confirming the attempt. Existing Project or
outside uses normal first send. The pending-Project operation covers Project, chat
and first message as one submission. Publish the new Project and its
chat together after confirming receipt. From that point the chat bar
shows its Project. Fade out the overlay in place for 150ms with exit
acceleration. At reduced motion dismiss immediately. Keep input and
reading position stable throughout.

On an unknown result, use [first-send confirmation](#first-send-confirmation)
for the original Project, chat, and message as one submission. Keep the
original target locked and show only confirmed membership in Inbox. On
definitive rejection keep the restored destination visible in `Send to` and
re-enable the selector. If the selected Project is unavailable, keep Send
disabled until the user selects a destination again, including after the
failure Snackbar disappears.

## Chat Options and references

`+` opens the shared adaptive panel. Group entries as Attachments,
References, and Chat Settings, in that order. Use 16dp outer panel
padding. Options use 56dp one-line or 72dp two-line minimums, 12dp
corners, 16/24sp heading and 14/20sp supporting text. Use 24dp icons,
16dp horizontal and 8dp vertical row padding, and a 1dp divider with
8dp on each side between groups. Group labels are supporting 13/20sp,
aligned to the leading icon and 4dp above the first row.

| Entry                    | Action                                                                                                                                                                                                                                                       |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Photos and videos, Files | Android system selection with multi-select. See [attachments](#attachments).                                                                                                                                                                                 |
| Workflow                 | Use the same directory as slash suggestions. Insert editable command at the captured cursor. “Use in chat” from the workflow detail can insert into a new chat. Confirm and run on explicit send.                                                            |
| Template                 | Search by name and preview. Insert a reference chip into the draft and save template use for send.                                                                                                                                                           |
| Chat                     | Search accessible chats by name. Insert a reference chip and open its info to reach the original chat or message. If invalid, explain `Source unavailable`.                                                                                                  |
| Model                    | Open the [shared model panel](settings.md#model-panel), showing current choice in the supporting row. Hide the entry once the available set is only Auto and current choice is Auto. Retain the entry for a specific saved model so Auto remains selectable. |
| Connectors               | Use the [chat connector picker](connectors.md#connectors-in-chat) with account availability and default policy.                                                                                                                                              |

Capture the cursor on open. Insert after a selected range, otherwise at
the captured caret. Move the caret after the insert. Reference pickers
use the shared `SearchBar`, with a fixed field and separately scrolling
results. Preserve the measured panel across filter and readback. Labels
are specific, such as `Search chats to reference`, `Search workflows`, and `Search templates`.
Mark an existing reference with `Already referenced` in the picker.

Keep chat, message and template references as whole inline units in
their original order, wrapping with text. Use a selected background and
paired foreground, 8dp corners, 6dp horizontal padding, 2dp vertical
padding, 13/20sp text and 16dp glyph with 4dp gap. Ellipsize very long
labels and provide the full title through accessibility and detail.
Tap a draft chip for details or removal and support Backspace just after
a chip. Workflow commands remain editable plain text. Back from pickers
restores cursor and configured keyboard.

### Per-chat settings

For new chats use the member's model and advanced defaults. Carry explicit
draft model overrides at creation. For computer access, member Settings
exposes the [Cloud Browser default](settings.md#preference-defaults-and-scope)
for new chats.

In an existing chat, display changes to model, reasoning effort and fast
mode immediately and save them in order in the background. Keep Send
available during these saves when the message is otherwise ready. The
server takes the model, reasoning effort and fast mode from the chat
settings saved when it processes the Android submission. The next turn
can use the previous setting even when the composer shows the new
selection. For computer access chosen on another client, the server uses
the chat setting saved when it prepares a new run. An already running task
and its delivered follow-ups keep the task's launch settings.

Existing connector account writes hold Send in place with a reason until
settled. Execution uses confirmed access and current authorization. Keep
unconfirmed model changes in the model panel's check flow. On rejection,
roll back only the rejected change while retaining newer valid settings,
draft, attachments, panel and focus.

## Slash workflow suggestions

Trigger when a focused editor has one caret in an ASCII slash command at
document start or after whitespace. The query extends from slash to
caret and accepts letters, combining marks, digits and hyphens. For
example `/launch` and `Run /launch` qualify. Treat adjacent text without
whitespace, full-width slash (U+FF0F), URL/path slash sequences and an active
selection as ordinary editing.

Use the authorized chat directory shared with the Workflow reference
picker. Private same-name items supersede shared ones. Official and
shadowed items are excluded. Persist this directory and confirmed recent
use by account and workspace, including empty. Refresh on opening and
coalesce reads. Use local matching per keystroke. Apply revocation,
deletion or scope change immediately. Keep the selected valid candidate
and visible offset during background updates. A new user query starts
at top.

Match case-insensitively and rank exact command, prefix, contiguous
command match, then in-order fuzzy command match or contiguous name or
purpose match. Fuzzy match requires at least three characters and groups
consecutive digits as one match. Within a rank use recent confirmed use
then command name and stable tie order. For slash alone show up to three
eligible recent uses in descending confirmation time, then all remaining
workflows by command. Omit empty groups and flatten grouped results when
there is a query. Bold matched command characters.

Tap replaces the entire command at the caret, including suffix characters
in that token. Move the caret past one existing space, leave another
whitespace kind such as a newline intact, or insert one space when needed.
Keep surrounding text and references. During composition IME owns Up,
Down and Enter and a tap can select a candidate. After commit, Up/Down
skip group labels and scroll to highlight. Enter selects a highlight
and otherwise follows editor behavior. Sending confirms actual workflow
availability. Reference picker insertion still uses the prior cursor.

Show suggestions while the caret remains in the eligible command during
ongoing composition, commit and keyboard layout changes. Replace query
results in the same region. Close on caret leaving the command, tap
outside the app's input and candidates, or opening another panel. Esc
closes suggestions and leaves the keyboard. System Back with IME closes
the keyboard and suggestions together. With the keyboard down, Back
closes suggestions first. Preserve the draft and allow a later eligible edit
to reopen the surface.

### Candidate presentation

Align the floating panel to composer edges and leave an 8dp gap above the
composer and below the app bar. Cap at 240dp and scroll all results
internally. Show it if a complete candidate and applicable heading fit.
Use the full-screen Workflow reference picker in a shorter space.
Follow the IME, using `Surface`, 1dp `OutlineVariant`, 12dp corners,
4dp padding and overlay elevation. Group headings are 12/16sp supporting
copy with 8dp side and 4dp vertical insets.

Reuse candidate rows between slash and reference. Use at least 56dp high,
8dp corners and 8dp padding, a 20dp supporting workflow icon with 8dp gap,
14/20sp command at weight 550 (750 for matches), and 12/16sp supporting
name and purpose joined by “ · ”. The two text lines ellipsize
independently with complete accessible content. Use the selected theme
roles and 2dp focus outline for keyboard highlight, and default ripple.
Status copy uses 12/16sp supporting tone and 8dp side / 12dp vertical
padding. Use `Loading workflows`, `No workflows available`, `No matching workflows`, or
`Workflows are temporarily unavailable` as applicable. Retry boundedly and continue matching
usable data. Open, close and update the candidates in place. Suppress read jump
while candidates are open, use app bar Stop when its inline target is
covered, and give Snackbar precedence. Closing preserves text and
reading position.

## Attachments

Open the system Photo Picker for photo and video and the system document
picker for files. Allow multiple selections. Keep selection scoped to
the origin draft and retain the original draft on cancel. Above text,
show attachments in add order in a horizontally scrolling strip.
Images show their full thumbnail and open the [image viewer](artifacts-and-sharing.md#image-viewer).
Other cards show file type, name and size and open appropriate preview or
system video playback.

| Element                 | Specification                                                                                                                                                                                                                                                                                                                                                                  |
| ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Draft cards             | 8dp gaps, `SurfaceContainerLow`, 1dp decorative `OutlineVariant`, 12dp radius, 4dp padding. Widths are 192dp file and 132dp image at baseline. Use 12 and 8.25 times the scaled 16sp size, capped at available attachment width. Image area height is max of 72dp and two scaled 16sp line heights plus 32dp.                                                                  |
| File text               | Single-line 14/20sp filename with full accessible label. Use 12/16sp supporting type and size or replacement upload status. With status width below six base-font units reserve two lines across states for retry and reselect labels.                                                                                                                                         |
| Image status and remove | 12/16sp status at thumbnail bottom, on `SurfaceContainerLow` backing with 4dp corners and 2dp padding. Upper-end remove has a 16dp `OnSurface` glyph on a 24dp circular backing, with 1dp `OutlineVariant`. Clip ripple to the backing. File remove uses a standard end icon button. Both remove and main actions use 48 × 48dp minimum touch targets.                         |
| Upload                  | Inline 2dp progress line with 8dp side insets, `SecondaryContainer` track and `Primary` fill. File status and image bottom update in place. Ready images show their clean thumbnail. Keep size, focus, scroll and composer height in all states.                                                                                                                               |
| Sent message            | Keep text above attachments in the same end-aligned bubble. Bubble width is limited by 292dp and 85% of transcript width. Use 8dp spacing and corners. A single image uses 4:3 with 180dp max height. Multiple images use two columns, 160dp max each, showing the full image. Files follow images, each type in selection order. Filename is 14/20sp, type and state 12/16sp. |

Per-file limit is 512 MiB. Identify the over-limit file while continuing
the rest. On temporary failure show `Waiting to upload`, preserving the card
while the bounded retry runs. After exhaustion, show the actionable
`Upload failed · Retry` inline in `Error` when safe and readable. A tap starts
one new upload attempt series for that same attachment. Keep focus on
the same item. An unreadable original shows `Choose file again` and remove.
Use the reason for an invalid selection. Announce the operation, name and
current state as one attachment action.

Disable Send while any attachment is uploading or waiting to upload or
retry. After settlement need usable text, a reference or an uploaded
attachment. Keep Send disabled when all content is failed attachments. With
otherwise sendable content and permanently failed or unreadable files, Send
opens the shared confirmation `Skip attachments that didn’t upload?`.
List the count and filenames and explain removal from this draft. Use
14/20sp supporting text, 8dp
before the list and 20dp start inset. Wrap names and scroll body as one
unit. `Return to editing` restores inputs, selection, scroll, IME and Send
focus. `Continue sending` submits eligible content and removes the skipped
items. Bind confirmation to the draft and exact files. If either
eligibility or the set changes before confirm, return for review.

Open sent details from their own attachment. Use permitted share/save
from file preview, or open the original in a suitable app when preview
is unsupported. Return to the originating message.

## Send and queue

On explicit Send freeze target, body, references and attachments and move
them from the draft to one pending message. Show the regular
end-aligned user bubble immediately. On its outside start reserve 16dp
with an 8dp gap and a centered 14dp indeterminate native
`CircularProgressIndicator`, 2dp stroke, default `Primary`, accessible
state `Sending…`. Keep the same indicator during submit, result check and
backoff, including status-only checks after safe resend is no longer possible.
The pending bubble and its indicator are the entire sending presentation.
Keep status text, clock icons and delivery-check actions out of the composer
and destination overlay. At reduced motion use a static arc. Keep the new
input editable.

Use the [shared send backoff](../shared/state-and-feedback.md#automatic-retries)
for recoverable failures with no attempt or elapsed-time limit while the
send remains active in the current app process. Check unknown outcomes
against the original chat and message before resending. Resend only while
the original identifiers provide server-side deduplication. Each resend uses
those identifiers and frozen input and preserves confirmed deletions.
End the attempt on confirmed acceptance,
a terminal rejection, loss of access, or the end of the app process.

- In an existing chat, reconcile against the receipt, queue status, or
  history. On definitive rejection, keep the original bubble and replace
  its progress with the centered 14dp Material Symbols Outlined `error`
  icon in the same slot. Use `Error` and announce the `Not sent` state on
  the bubble. Keep the bubble's content and position. When the send request
  was definitively rejected and the original submission remains safely
  replayable in memory, the icon is a button labeled `Retry this same message`.
  Tap it to retry the frozen submission with its original identifiers.
  Return the same bubble and slot to `Sending…`. Keep any newer draft and
  allow only one send at a time for the chat. Another definitive rejection
  restores the retry button while the submission remains eligible.
- Receipt or queue acknowledgement confirms acceptance. Remove progress
  immediately and keep the confirmed bubble visible before history
  arrives. Merge the same message in place when it does. Queue status
  is a separate current fact, and a late receipt preserves already
  confirmed queue or delivered state.
- A current task can receive follow-ups if that task accepts them.
  Delivery begins a new visible turn with the same user bubble. The
  queue holds messages awaiting delivery and scheduled triggers in
  server order. Withdrawal applies only before message delivery.
  Skip affects exactly one trigger. Stop targets the current run.
- Keep all pending submissions and retry state in memory. When the app
  process ends, discard that state. The next launch syncs accepted messages
  and the queue from the server and restores still-unsent editor drafts.

### First-send confirmation

Use the same in-memory retry lifecycle for a first-message submission
outside a Project, inside an existing Project, or with a new Project. Reuse the
original chat and message identities and, when creating a Project, its
original identity in every attempt. Confirm the first message and its
destination together. A late receipt or history update can resolve the
original submission while it is pending. Keep newer draft edits.
Confirmation establishes acceptance, and subsequent chat state reports
delivery and run completion.

Keep the destination label visible and its selection locked until the attempt
settles. Use the same bubble and progress indicator for all first-send
destinations. When acceptance remains unknown and the original IDs are no
longer safe to resend, continue checking those IDs with the shared backoff
for the lifetime of the active attempt.

On definitive rejection, return to the new-chat editor and restore the
submitted draft, attachments, references and destination. Keep edits made
while sending. Show the [shared Snackbar](../shared/state-and-feedback.md#snackbar-and-undo)
once for each rejection in the originating detail pane. Use
`Couldn’t send. Your draft is kept.` for an ordinary rejection and
`This project is unavailable. Choose another destination.` when the
selected Project becomes unavailable. Place the Snackbar above `Send to`
with an 8dp gap and leave the chooser reachable. The Snackbar takes no
layout space and follows the shared timeout and accessibility behavior.

### Queue and Stop

The app bar's end order is Stop, Queue, More, with 4dp action gaps. Show
Queue when there are items and More at the end. Use `IconButton`, 24dp
icon and numeric `Badge` in its upper end, with a 48 × 48dp target. Count
only visible queued messages and triggers. Badge uses the common 16dp
minimum, 4dp side padding, pill shape and `labelSmall` (11/16sp) with
`Primary` / `OnPrimary`. At more than 99 show 99+ and announce the
actual number.

Use the shared adaptive Queue panel, fixed title and independent
`LazyColumn` with Material 3 `ListItem`. A message uses up to two lines
of summary and supporting type/attachment count. A schedule uses its
type and workflow name. Use a 24dp supporting leading icon and 24dp
trailing Close in a 48 × 48dp target whose name specifies item and action.
Announce the full summary. Keep panel height as rows are added or
removed. Empty copy `No queued items` uses supporting text. Back restores Queue
focus or the message region if the entry disappeared.

Tapping Close removes just that item optimistically and updates count.
Keep the nearest available row or the title focused. Stop temporarily
hides that button while events continue. Coalesce repeat actions and
use bounded retry for a recoverable, safely repeatable failure.
On failure or unknown result restore the original active Stop or the
still-queued row by latest server position and show `Could not stop the task.`,
`Could not withdraw the message.` or `Could not skip the automation.` in the originating pane/panel. If the
item delivered or run ended, adopt that result. Keep draft and history
position throughout.

## Voice and markup

Expose voice and markup only when the current capability is available.
`+ → Voice input` opens recording. Request system microphone permission at
use, show a timer, Cancel, and Finish recording. Keep the panel heading
and controls in place during transcription. After 250ms show
`Transcribing…` with 14/20sp supporting text, 20dp indeterminate `Primary`
circular progress and 12dp gap. Insert successful text at the captured
cursor. Retry the same recording boundedly only when safe. Explain
timeout, no voice or missing permission in the body and offer Record
again where needed. Cancellation leaves the prior draft intact.

From the draft image viewer, Markup uses a pen, arrow, and text tools
with top Back and Undo and bottom `Add to draft`. Confirm discarding
unsaved work on Back. Confirmation replaces the attachment in place with
one edited copy for upload, preserving the rest of the draft. Keep zoom
and gesture context and return once.

## Acceptance scenarios

- Compare the input frame's left and right edges in new chat, existing
  chat, and For You. Repeat on a phone, in a wide detail pane including
  one where the 768dp cap applies, and in compact height with the IME open.
  Include the [For You low-space scenarios](for-you.md#acceptance-scenarios).
- Verify ordinary mode at 520dp with IME shrinking the remaining height:
  text cap is 156dp at baseline, attachments remain inline. At 479dp
  keep one line and count entry across IME, then resize to 480dp and
  retain draft, cursor, upload and reading position. At 200% text in
  short landscape, exercise full-screen review with both actions reachable.
- Open outside Project, existing Project, and pending-name destinations.
  Verify the label starts the chip for Outside Projects. For an existing
  Project or pending name, verify the plain folder or folder with a plus
  appears before the label. Check the trailing down chevron for all three
  destinations, including while the first send is pending and after rejection.
  Check one-line clipped label, focus, IME and no content displacement,
  including the post-send fade. Lose the first-send receipt and verify
  automatic retries retain the original input and destination. Accept a
  late receipt and verify one result per submission, including one Project,
  one chat and one first message for a new Project. Keep newer edits.
  Verify rejection preserves the pending name, attachments and newer edits.
- Check the selected destination chip in light and dark, including a long
  name at large text size in a short window. Verify the full accessible name
  and default disabled appearance during send.
- Hold an existing-chat write and each first-send destination through a slow
  response, unknown result, status check and backoff. Verify one original
  bubble and one `Sending…` indicator with the same geometry and semantics
  throughout, including the static arc at reduced motion. Verify late
  acceptance removes progress in place. On a definitive rejection in an
  existing chat, verify the same slot shows the error icon and the bubble
  announces `Not sent`. Check the destination while confirmation is pending.
- Reject a first send outside Projects, to an existing Project and with a
  pending Project. Verify the restored editor shows one shared Snackbar above
  `Send to` without moving the input. Reject a retry while that notice is
  visible. When it expires, verify the new failure appears once. Leave the
  originating pane and verify its notice disappears. Settle another rejection
  off-pane and verify the draft is restored without displaying the notice on
  the other pane or on return.
- Reject a first send because its Project is unavailable. Verify the
  unavailable-Project Snackbar and the retained destination. Let it expire,
  verify Send is still disabled, and select a destination to re-enable Send.
- Tap the eligible error icon after a definitive existing-chat send rejection.
  Verify that the original bubble returns to sending in place, the request
  keeps its original identifiers and content, and newer draft edits survive.
  Verify that repeated taps cannot create a second send and that acceptance
  removes progress in place.
- For an existing chat, new chat, and new chat with a new Project, use a test
  clock to cover both a write that never arrived and an accepted write whose
  receipt was lost. Within the safe resend window verify every write uses
  the original identifiers, produces at most one accepted result, and
  preserves confirmed deletions. After that window closes, verify automatic
  checks continue with the same identifiers and the write count stays fixed.
- End the app process during an unconfirmed send and relaunch. Verify that
  the abandoned attempt makes no further writes. Restore still-unsent
  drafts. If the original send was accepted, verify it appears once
  through normal sync.
- Test slash composition, commit and keyboard letter/symbol changes while
  the popup stays stable. Test partial replacement with a suffix,
  grouped matching, key selection, short-window fallback, and dismissal.
- Fail one of several uploads through retry exhaustion. Try original
  manual retry, reselect, only failures, returning from skip confirmation,
  and confirming an unchanged skip set. Inspect layout in both themes.
- Hold a save for an existing chat's model, reasoning effort, or fast
  mode. Verify the new selection appears immediately and Send remains
  available. Compare submissions that start new runs before and after
  the save reaches the server. Verify each uses the setting saved when
  the server processes the submission. Check that an active task keeps
  its launch settings. For a computer-access change made on another
  client, compare new runs prepared before and after that change is saved.
- Hold a send receipt, deliver queue state first, and then release
  receipt and history. Verify one bubble and scoped count. Withdraw
  or skip and fail it with the panel open and closed. Confirm no
  duplicate delivery and stable anchors.
