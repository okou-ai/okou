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
[reply forks](#reply-forks), and [For You](for-you.md#directions-and-send-outcomes)
at the same pre-IME window size and available width. Use `SurfaceContainerLow`, 20dp corners
and 1dp `Outline` for the input frame. On input focus
draw a 2dp `Primary` outline inside the same bounds. Use Material 3 default
`bodyLarge` (16/24sp) `OnSurface` text. For empty chat text show `What can I help with?` as a single line in supporting
color with the same size, spacing and line height. Align the empty cursor and hint
starts. Draft and selection include only actual input.

| Area                 | Specification                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Outer insets         | 20dp per side on phone, 24dp from 600dp window width. Bottom 14dp on phone, 16dp in two panes shared with Inbox's floating action. Calculate from the available bottom edge after system insets.                                                                                                                                                                                                                                                            |
| Input interior       | No frame-level horizontal padding. Vertical 5dp per edge in one pane, 4dp in two, including the outline. The input row has a 2dp start inset to clear the 2dp focus outline, and 5dp end inset in one pane or 4dp in two. Text has 8dp end inset; no start inset after `+`, or 4dp after the compact attachment count.                                                                                                                                      |
| Single and multiline | Set the ordinary text region's minimum to the larger of 48dp or one line height plus 22dp. Center a single line within it. Give the text 6dp above and below as it grows beyond the minimum, whether wrapped or entered. Anchor expansion upward and scroll the text within its cap. A default single-line two-pane composer has 56dp outer height.                                                                                                         |
| Height cap           | At standard text size cap the text area at 30% of pre-IME window height, clamped to 48–160dp. Measure attachments and outer padding separately. Grow for larger text while preserving available content.                                                                                                                                                                                                                                                    |
| Actions              | `+` at the input row start (2dp inside the frame edge, clear of the 2dp focus outline) uses the standard `IconButton` with a 24dp supporting-color icon and an independent 48dp target. Place input directly after that target, without another gap. Keep compact action targets adjacent. End action is a Material 3 `FilledIconButton` with a 48dp touch area, 40dp circular visible container and 20dp send symbol. Use its enabled and disabled colors. |

At the default ordinary single-line size, the Send circle has equal top, bottom and
end clearance: 9dp in one pane and 8dp in two. The 2dp start inset balances `+`
between the 2dp focused outline and the editor start (`17dp` clear on both sides
of the `14dp` cross glyph, and `4dp` on both sides of the `40dp` press circle)
without shifting horizontally on focus changes. Keep the leading and trailing
touch targets at 48dp without overlap with the editor. Always retain `+` at
the row start, including while capabilities are unavailable or editing is
locked. Disable it when the editor is locked or no option is available.
A 320dp-wide ordinary frame leaves 209dp for text, starting 50dp from the
frame start.

Give inline draft attachments their own 8dp horizontal `LazyRow` content
insets and retain the 8dp gap between cards. Clip scrolling content at the
input frame's rounded boundary rather than at the content inset. Limit each
card to the viewport width after content insets. Keep attachment-panel
spacing independent of these inline insets.

Project targeting and For You use a floating destination above the input.
Keep text space, selection and neighboring message geometry consistent
through initialization, focus and submission.

## Short windows and keyboard

Choose ordinary or compact composer from application window height before
IME. In compact height below 480dp, use 12dp sides and 8dp bottom before
insets. Keep one visible text line in a height of at least 48dp or the
scaled 24sp (`bodyLarge`) line height plus 16dp. Replace the inline attachment strip
with a 48 × 48dp attachment-count entry. Use an 18dp
`folder_open`, 12/16sp count, 2dp gap, 12dp corners, supporting color and
`Error` for attachment problems. The attachment panel uses the same cards,
96dp image area, and bottom `Done`.

Follow the union of keyboard and navigation insets with the platform
animation. Preserve the horizontal frame bounds when the keyboard opens.
Keep the composer mode and text height cap. In New Chat, reserve the
destination's touch area and gap below the top bar even as the keyboard
rises. Size the scrolling text area in whole lines within the cap. Reserve
a row for recording, transcription or errors. When only one row fits
above the text, let the recorder replace the summary until recording
stops. Keep the text width stable.
In New Chat and conversation replies, show a full-width 48dp summary
above the editor if there are more than two clips or the attachment rows
would leave less than two lines of text. Show file and voice counts
separately with Material folder and microphone symbols. Open the existing
attachment sheet for all clips in
order and the ordinary file strip. Keep the sheet open across IME changes.
In short windows or with less than one row to spare, use the existing
attachment-count button beside the editor for the combined draft instead.
For You and reply forks keep their existing thumbnail strip in regular
height and their existing compact attachment button. Allow scrolling when
even the minimum input cannot fit. Messages use remaining height. When the user
is at the end, keep following. During older reading keep its anchor.
Jump placement follows [reading and live history](conversation.md#reading-and-live-history).
Stop stays in the [conversation activity row](conversation.md#activity-and-stop).
Use the compact full-screen panel with scrollable body and accessible Back
and submit for tool and artifact sharing.

The For You direction editor uses the shared width and mode rules with a
[vertical layout exception](for-you.md#low-space-above-the-keyboard)
when space above the keyboard is limited.

## Voice input

In Home, Project New Chat, conversation replies, reply forks and
[For You directions](for-you.md#directions-and-send-outcomes), share the trailing
48dp action slot between a Material Symbols Outlined microphone and Send.
Any text, mention, file or voice clip restores Send. Keep Send disabled
while the previous submission awaits confirmation. Never add a second
trailing action or reduce the text width. Record voice also appears in
Chat Options so the user can add to a draft without clearing it.

In a reply fork, keep voice clips in the sheet's temporary draft until
submission. Dismissing an unsent fork also discards unfinished recordings.
Allow recording and dictation wherever the next chat draft is editable,
including a newly opened fork while its chat list row is still loading.
If a hold begins while waiting for a receipt or for the chat to appear
in the list, keep Send hidden for that entire gesture. Keep recording in
the same editor when the first message establishes the new chat. If the
receipt arrives as the user releases over To text, restore the keyboard
for that editor even if the transcript is still pending. A late
recording or transcript follows the local follow-up draft even if a second
new chat is confirmed before recording finishes. After navigation releases
the editor, keep any interrupted recording with that draft.
For You supports dictation only. The voice draft and send actions below
apply to chats and forks.

Ask for microphone permission only after an explicit action. A tap starts
inline recording without changing keyboard visibility. Stop keeps a draft
and To text inserts an editable transcript. After granting permission
for a hold, require a fresh press.
Show a link to app settings after denial. Both modes use a foreground-only
60-second limit on Android capture only. Show elapsed and maximum
seconds together (08 / 60 s),
with the error color in the final ten seconds. Use tabular digits and reserve
the localized timer width in both modes so the waveform and controls stay
in place as seconds change. Use actual microphone levels.

When a system long press starts recording, expand the microphone background
into the full-window recording surface. Keep the 40dp circle and 24dp mic
at their original screen position inside the 48dp touch target. Use the
button's latest placement when the overlay is first positioned. Keep the
mic and both slide targets still while the keyboard retracts. Leave the
keyboard closed on draft or direct send.
In RTL, start the reveal at the left-hand mic and keep the visible
controls aligned with their screen-space hit areas.
Place two large circular targets within a thumb sweep. With room above the
mic, place To text towards the centre and Send above. As the starting mic
position rises, move both inward and use the space below the mic for To text.
Keep Send above the thumb and leave room for the timer, waveform and release
hint. Size the waveform to the space left by the text. In a very short
landscape window, place the targets side by side towards the centre.
Keep the mic touch area neutral. Match hit testing to the actual on-screen
circles even when system bars inset the overlay. Highlight and provide haptic
feedback on crossing without moving either target. Show the current release
action outside the finger. There is no lock or cancel bubble.

| Event | Result |
| --- | --- |
| Release over Send | Privately upload the original clip and request the normal send once while this unchanged composer remains active. |
| Release over To text | Restore editor focus and the keyboard. Dictate into the original selection and place the caret after the transcript. Never dispatch the transcript. |
| Other release, Stop, Back, interruption or 60 seconds | Keep a voice draft. The limit takes priority even over a highlighted target. |
| No speech, quota, failure or an edit during dictation | Keep the recording and the current editor text. |

Show drafts above the editor with playback, conversion, deletion and upload
retry. Show up to two clips inline when space allows. In the attachment
sheet keep every clip accessible by scrolling the sheet body. Return to
the editor for dictation. Each clip uses
the private attachment staging and retry lifecycle, with up to 32 clips and
25 MiB of audio per message. Sync ordered clip IDs in a voice part, separate
from ordinary file parts and draft attachments. When inserting a suggestion,
prepend its clips and preserve every occurrence in the existing draft.
Clips that reference the same recording remain independently removable.
If a rejected first message and a follow-up recording together exceed the
message limit, keep all clips in the local draft. Show the limit and pause
Send and draft sync until removing a clip or converting it to text brings
the message back within the limit.
Apply the [attachment upload
and skip rules](#attachments) to recordings too. Show the inline retry action
in the waveform area, keeping the play, To text and delete buttons in place.
Keep the row height stable through upload, failure and retry. In a narrow
space keep the retry action readable and announce the full status. Keep
the duration visible when it fits next to the action. When reopening a draft
or returning to the app, check the local sources of failed uploads. If
Android cleared a failed recording, keep its row removable, disable playback
and To text, and hide retry. Uploaded recordings still use private playback
and conversion when their local copy is gone.
An upload failure ends a release-to-send gesture. Retrying the upload does
not send the message. Never restore a pending gesture or automatically resume recording.
Read, preview, play and send synced recordings at their full length.
For WAV recordings longer than the transcription service's 75-second
segment limit, transcribe in order with two seconds of overlap. Polish
the recognized segments together and insert the result in one edit.
If any segment fails, keep the whole recording and the current text.

### Voice transitions

Use [shared motion](../shared/components.md#motion) above the editor. At
1×, fade between the recorder, transcription, error, voice drafts and
their summary over 150ms. Resize this area from the bottom over 250ms
with standard easing. When it closes, immediately retire its controls
from input and accessibility. Preserve the live editor, caret and IME.
Insert the complete transcript in one edit and fade the result in place.
Resize the text area with the closing voice rows when the transcript wraps.
Ordinary text edits keep their normal layout behavior.

At 1×, expand one circle from the mic's 20dp radius to the farthest window
corner over 400ms with fast-out-slow-in easing. Clip the recording surface
and its contents to that circle, leaving the chat unchanged outside it.
Use the same progress to blend the opaque fill from Primary to Surface
along a quadratic curve with PrimaryContainer as the control color. Keep
the mic and recording controls in place as the circle reaches them.
Dismiss the keyboard halfway through the expansion or once the composer
is covered, whichever comes later. Size the surface to the full window
from the start so the receding keyboard cannot expose the editor again.
On early release, dismiss the keyboard and stop expanding as soon as
the finger lifts, even while the recorder finishes. Fade only the visible
area out over 150ms. During that fade, keep the popup mic only while it
aligns with the composer button. Once the composer moves, show just its
own button.

Interpolate the target colors over 150ms without moving the circles.
Change the release action and provide haptic feedback immediately on
crossing. Fade the new hint, playback icon and upload status in their
existing bounds over 150ms.
Keep elapsed seconds and microphone samples live.

Crossfade the mic and Send glyphs over 200ms with standard easing. Scale
the outgoing glyph from 100% to 75% and the incoming glyph from 75% to
100%. Reverse from the current frame on rapid edits. Keep the circle and
hit area steady. Only the current action accepts input and has an
accessibility label. At zero animation scale, apply all final states
immediately and use static progress. Re-enabling animations must leave
a dismissed recording surface closed.

## Quoted passages

Keep drafts without quoted passages on the single-editor [input layout](#input-layout).
When one or more quoted passages are present inside `chat_input_card`, stack a
bounded scrollable quote region above the bottom action row (`+`, optional
compact attachment count, localized multi-quote count label when two or more
quotes are present, and `Send`). Keep `SurfaceContainerLow`, `20dp` corners,
and the `1dp` `Outline` / `2dp` `Primary` focus outline on the card.

- Render each quote header with a `2dp` RTL-aware `OutlineVariant` start border,
  `12dp` start padding, an optional single-line `labelSmall` source label for
  mail or artifact quotes, a two-line ellipsized `bodyMedium` `OnSurfaceVariant`
  excerpt, and an independent `48dp` remove (`×`) button.
- Place a dedicated native `BasicTextField` note editor directly beneath each
  quote with `Ask or comment on this quote` as its placeholder. Show
  interstitial text gaps around quotes when they contain text, mentions, or
  active focus.
- Cap the scrollable quote region at `280dp` (`140dp` in short or compact IME
  windows), clamped to the available viewport above the `48dp` bottom action
  row so `+`, any ellipsized quote count, and `Send` remain visible and
  unclipped at `320dp` width and `200%` font scale.
- Adding a quote focuses and scrolls its note editor into view. Removing a quote
  merges its adjacent text gaps (shifting inline mention offsets), moves focus
  to the merged gap or a neighboring quote, and returns to the plain single
  editor when the last quote is removed.
- Quote-only drafts with empty notes are sendable and replace the trailing
  microphone action with `Send`. Inline `@` mentions, `/` workflows, follow-ups,
  drag/paste attachments, and voice dictation target the active block editor.

## Draft persistence

Existing chats keep individual drafts of text, inline mentions, quoted passages,
and attachments.
Workspace Home and Project New Chat share the workspace new-chat draft.
Explicit entry chooses a default destination and reentry to the same edit
restores its selected destination. Retain input, cursor or selection,
scroll and keyboard across resize, Back and returns from other surfaces.

- When the first message opens a conversation, move any follow-up text,
  recording, file selection and camera capture together, including results
  still in progress. Keep file and camera results bound to the same draft
  across rotation while the system picker or camera is open.
  Keep the whole follow-up in New Chat if the conversation already has a
  draft or the user edited the shared draft from another New Chat entry
  while waiting. An unfinished recording, transcription, file selection or
  camera capture from that other entry counts as an edit at confirmation.
  Simply opening another entry or cancelling there before confirmation
  does not count. Once confirmed, keep the draft in its chosen location
  even if the user cancels an unfinished input. A later first message cannot
  claim an earlier recording, file or photo. If creation fails, keep the follow-up
  with the restored first message. Apply a transcript only if its original
  editor text, mentions and selection still match.
- Update existing chat draft indicators at edit, clear and send. Meaningful
  text, mentions, quoted passages, or attachments count in local edits, while
  confirmed
  indicators for unsupported remote drafts remain until changed. Pending or
  queued messages no longer count as drafts. A new edit during send is its
  own draft and indicator. Restore known indicators with the list before
  loading history and keep them through sync failure. A stale result
  cannot override a newer local edit or clear.
- Read and save local drafts silently. Start with an editable composer.
  If the local journal cannot be read, continue in memory and keep any
  input already entered. Retry recoverable writes up to the shared bounded
  budget. Keep the edit, attachments and insertion point in the open
  session if saving fails. A subsequent edit starts another save.
  Cross-client synchronization is silent as well.
  Coalesce writes and bind confirmation to the submitted version. Sync
  inline Project references, Chat references without an attached run, and
  editable `feedback` parts (quote, optional paired `eventId` and UTF-16
  `range`, mail or artifact source, and `text`, `chat_thread`, or `project`
  note items), preserving raw whitespace in drafts and trimming edge whitespace
  on send.
  Restore files whether they precede the body on Web or follow it on Android.
  Keep file order, recording order, quote order and inline mention positions across edits.
  Keep remote drafts containing forwarded runs, unsupported `feedback` note
  items, annotations, or other
  unsupported parts untouched on the server and suspend synchronization for
  that draft while Android cannot edit it.
- Open the available draft immediately. Apply a supported remote draft
  only when there is no newer unsubmitted local edit. Silently recover compatible
  legacy material only into a draft with no text or attachments.
  Send and retry use the frozen draft snapshot originally submitted.

### System share into a new chat

Android registers as a system share target for single and multiple text, link,
media, and file shares. Sharing opens the active workspace's New Chat composer
in draft state without submitting automatically, leaving the user free to add
instructions, change the `Send to` Project destination, adjust Chat Options,
or tap Send directly.

- Combine a shared subject (or a text-only share's title) above the shared text
  on its own line when it is not already present in the text. Keep combined
  text and attachments together in selection order.
- Follow the standard attachment rules for shared files: accept external
  content payloads only, enforce the 512 MiB per-file limit, surface unreadable
  or oversized items inline, and gate Send until uploads settle. Ignore empty
  or wholly unsupported shares without altering the existing draft.
- When the workspace new-chat draft is empty, populate it with the shared
  content and reset the destination to `Outside Projects`. When it already has
  unsent text or attachments, preserve that draft by appending the shared text
  after a blank line and appending the shared attachments, placing the cursor
  at the end without confirmation dialogs.
- If a new-chat first send is already in flight, inside or outside a Project,
  hold the share until the first send settles. Open a fresh New Chat draft with
  the shared content after settlement.
- Dismiss open routes, sheets, or composer overlays when a warm share arrives
  so the updated New Chat composer is immediately visible.

## Reply forks

Open the shared sheet titled `Fork chat` over the source conversation.
Label the source `Forked from <chat title>` beside the `fork_right` icon.
Show the original Project if present and the standard composer with model,
attachment and voice controls. When launched from a text selection, prefill the
fork composer with that quoted passage and focus its note editor; otherwise
focus the plain editor. Keep Send reachable with
the keyboard and at large text sizes.
Keep this visit's editor and model separate from both saved drafts.

Apply the [input layout](#input-layout) to the full safe width of the
[adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs).
Keep the panel's text insets on the title, source and status only. Verify
that both input edges match the source chat on a full-width phone sheet
and that the Project chip starts at the input edge with the keyboard open.

Send starts a new chat in the original destination with context through
the chosen answer. Show sending progress and prevent repeat submission.
Dismissing after Send leaves delivery running. Reopening the same reply
shows the pending send until it resolves. Keep ordinary New Chat available.
If the new chat appears in the list before its first message is confirmed,
allow drafting a follow-up there and keep Send disabled until confirmation.
Recover an uncertain result with the same submission. On a confirmed
failure in the open sheet, show an inline error and retain the draft
and its model choice. Never silently move the fork out of its Project.
On acceptance return to the original reading position and show
`New chat created` with an optional `Open` action. The new chat's
history includes a [source link](conversation.md#fork-from-here).

Verify closing before Send creates nothing, restores keyboard focus to
the invoking action and leaves both saved drafts intact. Check Project
and non-Project sends, delayed attachments, rotation, retry after rejection,
opening a listed fork before its first receipt, and lost-response recovery.
While a send is pending, switch workspaces and return to the same reply.
If the reopened fork is rejected, verify that retry keeps the chosen model.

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
titled `Send to`, using shared choice rows with a 56dp minimum height,
[ListItem padding](../shared/components.md#list-rows), 12dp spacing,
`bodyLarge` wrapping labels, 24dp leading icons, and a 24dp trailing
selection check slot. Show `Outside Projects` (`folder_open`),
`New Project` (`create_new_folder`), then
active Projects (`folder`) in list order. Mark the current choice
with a check. Use the full-screen panel at compact height and let options
scroll at large text sizes. Selection closes the panel. Cancel preserves the
choice. Selecting New Project opens the name editor, focused and using
[Project name validation](inbox.md#project-management).
Use `Project name` and `Use this name`. Reopen a pending name for editing.
Name confirmation updates the draft metadata. Cancelling restores the
previous target. Keep text, attachments, and cursor or selection
on every change. Restore focus and the previous keyboard state.
Recreation restores the open picker or name editor with its in-progress
name and selection. Closing the editor discards its unconfirmed changes.
The composer's name field rejects edits above 256 UTF-16 code units to
bound the restored input. Name confirmation uses the shared trimmed
120-character validation.

Freeze the target on Send and immediately dismiss the chip for that draft.
Keep the selected `SecondaryContainer` appearance throughout the exit. The
exiting chip and its chevron are decorative. Remove the picker action and its
accessibility semantics. The editor stops announcing the destination. Use
the shared [motion](../shared/components.md#motion) 200ms accelerating exit
`(0.3, 0, 1, 1)`.
In the draw layer, fade from 100% to 0%, tuck down from 0 to 8dp, and scale
from 1 to 0.94 around the chip's bottom-start corner, mirrored in RTL. Keep
the input and transcript layout independent of the overlay's motion.

An existing Project or Outside Projects uses the normal first send. A pending
Project covers the Project, chat, and first message in one submission. Publish
the new Project and chat together after confirming receipt. At that point the
chat bar shows its Project. Keep the chip hidden through the chat handoff.

On an unknown result, use [first-send confirmation](#first-send-confirmation)
for the original Project, chat, and message as one submission. Keep the
original target locked and show only confirmed membership in Inbox. On
definitive rejection, restore the destination picker below the Snackbar with
the existing 8dp gap. Reverse the draw-layer motion from its current value
over 200ms with decelerating entry `(0, 0, 0, 1)`. The restored picker is
interactive. At zero animation scale, switch immediately for exit and
re-entry. Show the chip immediately when opening a new draft or the For You
direction editor. If the selected Project is unavailable, keep Send disabled
until the user selects a destination again, including after the failure
Snackbar disappears.

## Chat Options and references

`+` opens the shared adaptive panel. Group entries as Attachments,
References, and Chat Settings, in that order. Use 16dp outer panel
padding. Options use 56dp one-line or 72dp two-line minimums, 12dp
corners, `bodyLarge` (16/24sp) heading and `bodyMedium` (14/20sp)
supporting text. Use 24dp leading icons and default 24dp trailing chevrons
on navigation entries, shared [ListItem padding](../shared/components.md#list-rows),
12dp element spacing, and a 1dp divider with 8dp on each side between groups.
Group labels are supporting `titleSmall` (14/20sp, weight 500), aligned to
the 16dp leading edge and 4dp above the first row.

Use the editor's availability for Chat Options and workflow insertion in
every chat-style composer, including For You. When editing becomes locked,
close open Chat Options and composer suggestions and prevent candidate
selection. Opening Chat Options also closes suggestions.
Keep attachment capabilities present while locked so the option
groups and input geometry do not change. Ordinary chat sends keep their
existing editable next-draft behavior; For You submission and confirmation
use the lock described in its [send outcomes](for-you.md#directions-and-send-outcomes).

| Entry                    | Action                                                                                                                                                                                                                                                       |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Photos and videos, Take photo, Files | Android system Photo Picker (`Photos and videos`), system camera (`Take photo`, shown when the device has a camera), and system document picker (`Files`). See [attachments](#attachments).                                                                   |
| Workflow                 | Use the same directory as slash suggestions. Insert editable command at the captured cursor. “Use in chat” from the workflow detail can insert into a new chat. Confirm and run on explicit send.                                                            |
| Model                    | Open the [shared model panel](settings.md#model-panel), showing current choice in the supporting row. Hide the entry when `Okou` is the only selectable model and is selected. Keep the entry for a saved specific model so the user can return to `Okou`.   |
| Connectors               | Use the [chat connector picker](connectors.md#connectors-in-chat) to manage workspace member access policies.                                                                                                                                                |

Capture the cursor on open. Transition between Chat Options and its
sub-panels (`Workflow`, `Model`, and `Connectors`) within the same adaptive
panel across every chat-style composer, including For You. Use the
[shared adaptive panel motion](../shared/components.md#motion) for
drill-down and return. Route active conversation Snackbar feedback over the
open panel without displacing its content. `Back` (the panel `Back` button
or system Back once any visible IME is hidden) steps back one level
through Chat Options to the composer, restoring parent scroll
position and originating row focus. Dismissing the panel (bottom-sheet drag
or outside-scrim tap on phone and wide windows) closes Chat Options directly
from any page without reopening parent pages. Leaving Chat Options by either
path restores the draft, captured cursor or selection, and configured keyboard
when the editor was focused on open, or restores focus to `+`.

Insert the workflow command as editable plain text after a selected range,
otherwise at the captured caret, and move the caret after the insert. The
Workflow picker uses the shared `SearchBar` labeled `Search workflows`, with
a fixed field and separately scrolling results. Preserve the measured panel
across filter and readback.

### Per-chat settings

For new chats use the member's model and advanced defaults. Carry explicit
draft model overrides at creation.

While the draft is restoring or its inherited model is unknown, hide the
app bar selection and reserve the supporting line in Chat Options without
showing a guessed name. If choices arrive first, allow selection with no
radio button checked, even when only `Okou` is available. Hide that entry
only after `Okou` is confirmed or explicitly selected. A draft choice
takes precedence when the member default arrives.

Keep the draft selection visible but disabled while the first send is
pending. Once the server accepts it, the editor belongs to the new chat and the
new-chat override clears for future chats. If the chat list has not caught up,
keep that submitted chat's known selection visible and disabled in the app bar
and Chat Options without reverting an explicit override to the member default
or guessing an unknown default. Keep the next message editable, and enable the
chat's own confirmed selection when its list entry arrives.

If the model list fails to load and no list is available, keep the Model
row disabled and politely announce `Couldn’t load` in its supporting line.
Keep any known name before the status, separated by a middle dot. The app
bar keeps only the name. Clear the status when the list loads again.

The [app bar](conversation.md#transcript-and-app-bar) and Chat Options share
the same selection. It describes the current chat setting, including pending
edits. Keep the running task's own model notices separate. Tapping the app
bar selection opens Model directly. Back or dismissal returns to the chat
with the draft, selection and prior keyboard state intact. If the editor
had focus, restore it. For keyboard activation from the app bar, keep focus
on the model button or return it to `+` if that button disappears. Verify
that the nested Chat Options path still returns to its Model row and that
the app bar reflects draft overrides, switches and save rollback.

In an existing chat, display changes to model, reasoning effort and fast
mode immediately and save them silently in order in the background. Keep Send
available during these saves when the message is otherwise ready. The
server takes the model, reasoning effort and fast mode from the chat
settings saved when it processes the Android submission. The next turn
can use the previous setting even when the composer shows the new
selection. An already running task and its delivered follow-ups keep the
task's launch settings.

The [transcript model notices](conversation.md#model-changes) distinguish the
current task's captured model from the optimistic choice for its next Run.
Changing reasoning effort preserves the chat's current speed while the model
offers it, including Ultrafast selected on another client. If that speed is
no longer available, save the effort with Standard speed. When Android shows
Standard and the model offers Fast or Ultrafast, send only the effort so a
newer speed selection from another client survives. Reasoning effort alone
does not add a transcript notice.

Send stays available while a workspace member connector policy is saving.
Execution uses confirmed access and current authorization. If a model
write is refused, exhausts its retries, or has an unknown result, roll
back only that local change. Follow the
[shared feedback pattern](../shared/state-and-feedback.md#error-copy-and-formatting).
Keep newer valid settings, draft,
attachments, panel and focus. Show one [model panel Snackbar](settings.md#model-panel),
or a conversation Snackbar if the panel has closed.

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
coalesce reads. Use local matching per keystroke. Once a query presents usable
data, retain its complete directory and recent-use snapshot while that query
remains unchanged. Background responses update the cache without changing
visible candidate content, groups, order, highlight or scroll position.
Typing or deleting changes the query and filters the latest available data,
including when returning to an earlier query. A new query starts at top;
closing and reopening the suggestions also uses the latest data. Scrolling,
keyboard highlight and IME composition-range changes alone do not adopt a
background response. A popup suppressed by a Snackbar or without enough
space has no retained presentation. Its first visible frame uses the latest
available cache. Start each popup visit at the top without a keyboard
highlight. Clear the highlight when the popup closes, the query changes
or access is invalidated. Enter must never select a previous visit's row.
With no snapshot, allow the first usable response to
replace loading; a confirmed-empty snapshot is usable data. Apply the same
rule to the shared Workflow reference picker and compact full-screen fallback,
preserving committed-query behavior during uncommitted search composition.
Retire retained presentation immediately on access denial or account,
workspace or access-scope replacement. Ordinary catalog edits, deletions and
recent-use changes wait for new input or a new visit; sending still confirms
actual workflow availability.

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
Keep surrounding text. During composition IME owns Up,
Down and Enter and a tap can select a candidate. After commit, Up/Down
skip group labels and scroll to highlight. Enter selects a highlight
and otherwise follows editor behavior. Sending confirms actual workflow
availability. Workflow picker insertion still uses the prior cursor.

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
Use the full-screen Workflow reference picker in a shorter space once
IME composition commits.
Start its search with the command at the caret. Selecting replaces that
command, and dismissal keeps the draft and caret.
Show conversation Snackbar feedback in the full-screen picker while it is open.
Follow the IME, using `Surface`, 1dp `OutlineVariant`, 12dp corners,
4dp padding and overlay elevation. Group headings use `labelMedium` (12/16sp,
weight 500) supporting copy with 8dp side and 4dp vertical insets.

Reuse candidate rows between slash and the Workflow picker. Use at least 56dp high,
8dp corners and 8dp padding, a 20dp supporting workflow icon with 8dp gap,
`labelLarge` (14/20sp, weight 500) command (weight 700 `Bold` for matches), and 12/16sp supporting
name and purpose joined by “ · ”. The two text lines ellipsize
independently with complete accessible content. Use the selected theme
roles and 2dp focus outline for keyboard highlight, and default ripple.
Status copy uses 12/16sp supporting tone and 8dp side / 12dp vertical
padding. Use `Loading workflows`, `No workflows available`, `No matching workflows`, or
`Workflows are temporarily unavailable` as applicable. Retry boundedly and continue matching
usable data. Open and close with the shared
[composer suggestion popup motion](../shared/components.md#in-place-motion)
(150ms bottom-anchored 6dp lift, 96%–100% scale, and fade, settling directly at
zero animation scale and dropping immediately on pause), updating query results
and `/` ↔ `@` switches in place while keeping the editor focused and retaining
the exiting rows non-interactively through dismissal. Suppress read jump
while candidates are open and give Snackbar precedence. Closing preserves text
and reading position.

## At-sign mention suggestions

Trigger at a single caret in an ASCII `@` token at the start of the
editor or after whitespace. The query extends from the at-sign to the
caret. Email-like text, full-width `＠`, selected ranges, and existing
mentions are ordinary editor input. Slash and at-sign suggestions are
mutually exclusive and share dismissal, keyboard, and Snackbar behavior.

Use the loaded workspace's Projects and non-hidden titled Chats. Search
case-insensitively, ranking prefix matches before substring matches and
keeping source order within each tier and type. Reserve up to three
results per type. Fill any unused slots with the other type's next
ranked matches, up to six results total. In the combined list, show
prefixes first and put Projects before Chats within each tier. Use the
slash popup geometry and surface. Each row is at least 56dp high, with a
20dp `folder` or `chat_bubble` icon and a single ellipsized `labelLarge`
title with bold matched characters. Keep the full title and entity type
available to TalkBack. Use the same selected colors, focus outline, and
ripple as workflow candidates. Announce empty and no-match states politely.

When a complete row cannot fit above the composer, wait for IME commit,
then open the full-screen search sheet with the current query. Selecting
replaces the whole at-sign token. Cancelling preserves the draft and caret.
Show conversation Snackbar feedback in the sheet while it is open.

Insert the reference inline as `@Title` with
`SecondaryContainer`, `OnSecondaryContainer`, and Medium weight. The
highlight marks the editable token's boundaries. The same reference
appears as a Medium title on the message surface in the
[conversation bubble](conversation.md#structured-feedback-and-inline-references).
Move past an existing space, preserve other whitespace, or insert a space.
From either boundary, press the arrow key toward the reference once to
cross it, even when the title ends in an emoji or a combining sequence.
Snap taps to the nearest boundary and expand partial selections to include
the whole reference. Leave active IME composition to the keyboard. Delete
the whole reference with a single Backspace at its end. If the IME edits
inside a reference, keep the resulting text as plain text. Copy exposes
the visible title and at-sign as text. Preserve references in place in the
draft and send them as structured message parts, including when they are
the only content.

## Attachments

Open the system Photo Picker for photo and video, the system camera (`Take photo`, shown when the device has a camera) for capturing a new photo, and the system document picker for files. Allow multiple selections for photo/video and file pickers, and delegate camera capture without requesting the `CAMERA` permission. Keep selection and capture scoped to the originating workspace and draft, stage valid captured photos locally even across Activity recreation or process death before remote workspace verification completes, and upload automatically once authorized. Retain the original draft, cursor/selection, and focus restoration rules on cancel, 0-byte capture, or unavailable camera app; when no camera app can handle capture, show `Couldn’t open a camera app.` in the originating pane or panel Snackbar. Keep failed/unreadable attachment reselection routed to the photo and file pickers. Above text, show attachments in add order in a horizontally scrolling strip.
Images show their full thumbnail and open the [image viewer](artifacts-and-sharing.md#image-viewer).
Locally selected videos show an extracted frame in a 40dp leading thumbnail
with 8dp corners in the existing file card. Use a video type icon if decoding
fails or the local file is unavailable. Keep status, remove, and upload
progress unchanged; tapping a staged local video opens the full-screen
[video viewer](artifacts-and-sharing.md#video-and-audio-playback) directly from
the local file (`ImageViewerSurface` + 64dp `ImageViewerToolbar` with 0dp stage
padding, Save and Share actions, wide-pane expand/collapse, and card focus or
keyboard restoration on dismiss).
Locally staged PDFs keep the file card with a document icon and `PDF` type
label and open the full-screen native [PDF viewer](artifacts-and-sharing.md#pdf-viewer)
directly from the staged file (with Save and Share actions and return focus or
keyboard restoration on dismiss).
Locally staged audio files open the shared full-screen audio preview (centered
up to 768dp with 20dp phone / 32dp wide-detail horizontal insets, type icon,
filename, metadata, shared Material 3 playback controls, and Save and Share
actions).
Locally staged Text, Markdown, JSON, CSV, TSV, log, and recognized code or
configuration documents (YAML, XML, TOML, INI/Conf/Properties/Env, Kotlin,
Java, Python, JS/TS, Rust, Go, C/C++, C#, Swift, Ruby, Shell, SQL, CSS,
Diff/Patch, `Dockerfile`, `Makefile`, and extensionless plain-text docs) up to
256 KiB open the shared full-screen document reader (centered up to 768dp with
20dp phone / 32dp wide-detail horizontal insets, rendered Markdown, native
CSV/TSV tables, 2-space formatted syntax-highlighted JSON, syntax-highlighted
code/config cards, or selectable plain text, rejecting NUL-byte binary payloads
as unsupported, and offering Save and Share actions).
Restored server-only draft attachments route through the uploaded artifact
preview.
Previewable staged draft attachments in workspace composers (existing chats,
New Chat, and For You) open in the shared full-screen / detail-pane preview
route with standard/image transitions, predictive back, an interactive wide
list pane, and in-place expand/collapse; previewable draft attachments inside
the modal [reply fork](#reply-forks) sheet open full-window over that sheet
without an expand toggle.
Unpreviewable ephemeral local files (such as `.zip`, unknown binaries, text
files above 256 KiB, or unavailable local files without an uploaded reference)
remain in the [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
with Save and `Open with` actions, matching the shared
[preview container and viewport framing](artifacts-and-sharing.md#preview-container-and-viewport-framing)
rules.

### Pasting, IME media, and dropping attachments

The shared chat composer accepts rich content across New Chat, existing chats,
reply forks, and For You via Android `ReceiveContent`: long-press Paste
(including media-only clips), hardware `Ctrl+V`, IME `commitContent` (such as
stickers and GIFs), and Drag & Drop.

- Accept external `content://` payloads (images, videos, audio, PDFs, and
  documents) using the same external-URI boundary as system share. Reject
  `file://` URIs, own-app providers, intents, unreadable providers, and
  non-streamable cursor URIs that expose no concrete stream type.
- Leave incoming content untouched whenever editing is locked or attachments
  are unavailable for the current composer surface.
- Leave plain text and `http(s)` links to normal text editing. For mixed clips
  combining text with accepted files (multi-item clips or single items carrying
  distinct text alongside a URI), attach the files and pass the remaining text
  through to normal insertion. When all clip items are consumed as attachments,
  preserve the existing draft text and selection.
- Copy incoming attachment bytes into local staging immediately on IO,
  independent of network upload concurrency, while holding the platform
  transferable content until copying finishes so short-lived clipboard, IME,
  and drag grants survive slow uploads or workspace preparation. Attachments
  staged while the workspace is preparing automatically upload once workspace
  readiness completes.
- Resolve concrete MIME types from the provider (`getType`, `getStreamTypes`),
  unambiguous clip metadata, zero-allocation image header inspection on staged
  bytes when needed, or filename extension (falling back to
  `application/octet-stream`), and safely normalize missing or mismatched
  attachment filenames and extensions.

A tap can open a preview only while the same draft remains interactive.
If another page or Share selection takes over before the preview opens,
discard the tap. Returning to the draft can restore an already open file
preview. It must never replay a pending tap or navigate to an uploaded
file without a new tap.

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
retry. After settlement need usable text or an uploaded
attachment. Keep Send disabled when all content is failed attachments. With
otherwise sendable content and failed or unreadable attachments, Send
opens the shared confirmation `Skip attachments that didn’t upload?`.
List the count and filenames and explain removal from this draft. Identify
recordings as voice messages with their position among clips when there
are several. Use 14/20sp supporting text, 8dp before the list and a 20dp
start inset. Wrap names and scroll body as one
unit. `Return to editing` restores inputs, selection, scroll, IME and Send
focus. `Continue sending` submits eligible content and removes the skipped
items. Bind confirmation to the draft and exact files. If either
eligibility or the set changes before confirm, return for review.

Open sent details from their own attachment. Use permitted share/save
from file preview, or open the original in a suitable app when preview
is unsupported. Return to the originating message.

## Send and queue

On explicit Send freeze target, body, and attachments and move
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
  Keep the 16dp visual slot 8dp from the bubble and give Retry a 48 × 48dp
  target extending toward the start of the row. Tap it to retry the frozen
  submission with its original identifiers. Return the same bubble and slot
  to `Sending…`. Keep any newer draft and
  allow only one send at a time for the chat. Another definitive rejection
  restores the retry button while the submission remains eligible.
- Receipt or queue acknowledgement confirms acceptance. Remove progress
  immediately and keep the confirmed bubble visible before history
  arrives. Merge the same message in place when it does. Queue status
  is a separate current fact, and a late receipt preserves already
  confirmed queue or delivered state.
- A current task can receive follow-ups if that task accepts them.
  Keep manual messages in the transcript through acceptance and delivery,
  with one bubble per message. An accepted message awaiting a run follows
  the [activity rules](conversation.md#activity-and-stop). Queue holds
  automation triggers awaiting delivery in server order. Skip affects
  exactly one trigger. Stop targets the current run.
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

Keep the destination selection locked and the originating chip dismissed until
the attempt settles. Use the same bubble and progress indicator for all
first-send destinations. When acceptance remains unknown and the original IDs
are no longer safe to resend, continue checking those IDs with the shared
backoff for the lifetime of the active attempt.

On definitive rejection, return to the new-chat editor and restore the
submitted draft, attachments, and destination. Keep edits made
while sending. Show the [shared Snackbar](../shared/state-and-feedback.md#snackbar-and-undo)
once for each rejection in the originating detail pane. Use
`Couldn’t send. Your draft is kept.` for an ordinary rejection and
`This Project is unavailable. Choose another destination.` when the
selected Project becomes unavailable. Place the Snackbar above `Send to`
with an 8dp gap and leave the chooser reachable. The Snackbar takes no
layout space and follows the shared timeout and accessibility behavior.

### Queue and Stop

The app bar's end order is Queue, More, with a 4dp action gap. Show
Queue when there are items and More at the end. Stop lives in the
[conversation activity row](conversation.md#activity-and-stop). Queue uses an
`IconButton` with a 24dp icon, an upper-end numeric `Badge`, and a 48 × 48dp target. Count
only visible queued automation triggers. Badge uses the common 16dp
minimum, 4dp side padding, pill shape and `labelSmall` (11/16sp) with
`Primary` / `OnPrimary`. At more than 99 show 99+ and announce the
actual number.

Use the shared adaptive Queue panel, fixed title and independent
`LazyColumn` with Material 3 `ListItem`. A trigger shows its workflow name
or summary on up to two lines with its type. Use a 24dp schedule icon and
24dp trailing Close in a 48 × 48dp target naming the trigger and Skip action.
Announce the full summary. Keep panel height as rows are added or
removed. Empty copy `No queued items` uses supporting text. Back restores Queue
focus or the message region if the entry disappeared.

Tapping Close removes just that item optimistically and updates count.
Keep the nearest available row or the title focused. Stop temporarily
hides that button while events continue. Coalesce repeat actions and
use bounded retry for a recoverable, safely repeatable failure.
On failure or unknown result restore the original active Stop or the
still-queued row by latest server position and show `Couldn’t stop the task.`,
`Couldn’t skip the automation.` in the corresponding pane or panel. If the
trigger was delivered or the run ended, adopt that result. Keep draft and history
position throughout.

## Acceptance scenarios

- From New Chat, an existing chat, and For You, type `@`, filter by
  prefix and substring, and select a Chat or Project. Check the inline
  style in light and dark, caret snapping, and single-Backspace deletion
  at the token end. Verify the plain-text clipboard and keep composing
  text next to a mention with a composing keyboard.
- In a left-to-right draft, insert `@Research🚀 `. Press Left once to cross
  the space, then once to reach the start of the reference. Press Right to
  return to its end. Tap just before the emoji and verify that the caret
  stays at the nearer end.
- With at least three matching Projects and Chats, verify three of each.
  Narrow the query to one Project and at least six Chats, then to only
  Chats. Check that the list shows five and then six Chats while keeping
  prefix matches first. Reach the sixth result in both picker layouts,
  scrolling as needed.
- At 320dp and 200% text, use the popup or compact picker as space allows.
  Confirm `/` and `@` never overlap, Back and outside taps retain the
  draft, and the compact picker retains the query and insertion point.
- Reopen a draft from this device and another client. Send a draft with
  interleaved text and references and one with only a reference. Verify
  the same structured references through sending and history. Check that
  highlighted `@Title` tokens become Medium titles on the message surface.

- Compare the input frame's left and right edges in new chat, existing
  chat, and For You. Repeat on a phone, in a wide detail pane including
  one where the 768dp cap applies, and in compact height with the IME open.
  Include the [For You low-space scenarios](for-you.md#acceptance-scenarios).
- Verify ordinary mode at 520dp with IME shrinking the remaining height:
  text cap is 156dp at baseline, attachments remain inline. At 479dp
  keep one line and count entry across IME, then resize to 480dp and
  retain draft, cursor, upload and reading position. At 200% text in
  short landscape, exercise a compact full-screen panel with both actions reachable.
- In ordinary mode, compare a single line, two entered lines, and two
  wrapped lines at default and large text. Verify that the one-line field
  keeps its height and that multiline growth uses 6dp above and below the
  laid-out text. The lower edge and horizontal bounds follow the keyboard.
- Check `+` sits 2dp inside the frame start (clear of the 2dp focus outline),
  keeping balanced horizontal clearance from the focused outline to `+` and from
  `+` to the text/cursor start without shifting horizontally on focus changes.
  Check text starts immediately after the 48dp `+` target and retains an
  independent hit area. Tap the first text position to edit and the leading
  target to open Chat Options. Verify Send keeps its full 48dp target. Check
  compact attachment count spacing and the disabled fixed `+` when no action
  is available. Scroll inline attachments through both ends and check rounded
  clipping, large-text card fitting and unchanged attachment-panel spacing.
- Open outside Project, existing Project, and pending-name destinations.
  Verify the label starts the chip for Outside Projects. For an existing
  Project or pending name, verify the plain folder or folder with a plus
  appears before the label. Check the one-line clipped label and trailing
  chevron. Send with each destination, checking that the chip keeps its
  selected colors, fades and tucks down over 200ms, and immediately stops
  taking input or being announced. Check its bottom-start pivot in LTR and
  RTL. Verify the overlay does not displace the input or transcript as the
  IME moves. At zero animation scale, verify the chip disappears immediately
  on Send and returns immediately on rejection. Lose the first-send receipt
  and verify retries retain the original input and destination with the chip
  hidden. Accept a late receipt and verify one result per submission, including
  one Project, one chat, and one first message for a new Project. Keep newer
  edits, focus and selection at the chat handoff.
- Recreate the Activity with the destination picker open, then with the
  name editor open after typing. Verify the active panel, typed name and
  selection. Cancel and reopen the editor and verify it starts from the
  selected destination.
- Check the selected destination chip in light and dark, including a long
  name at large text size in a short window. Verify the full accessible name
  before Send and after rejection. Opening a new draft or the read-only
  For You editor shows its chip immediately.
- Hold an existing-chat write and each first-send destination through a slow
  response, unknown result, status check and backoff. Verify one original
  bubble and one `Sending…` indicator with the same geometry and semantics
  throughout, including the static arc at reduced motion. Verify late
  acceptance removes progress in place. On a definitive rejection in an
  existing chat, verify the same slot shows the error icon and the bubble
  announces `Not sent`. Check the destination while confirmation is pending.
- Reject a first send outside Projects, to an existing Project and with a
  pending Project. Verify `Send to` eases back in below one shared Snackbar
  without moving the input. Reject during the exit and verify that the motion
  reverses from the current frame. Check that the restored name,
  attachments, newer edits, and destination picker are available. Reject a
  retry while that notice is visible. When it expires, verify the new failure
  appears once. Leave the originating pane and verify its notice disappears.
  Settle another rejection off-pane and verify the draft is restored without
  displaying the notice on the other pane or on return.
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
- Fail local draft storage on initial read and during later edits. Verify
  that new chat, existing chat, and failed-reply recovery keep an
  immediately editable composer and working Send in the current session,
  with no inline error or retry/restore control above the input.
- Test slash composition, commit and keyboard letter/symbol changes while
  the popup stays stable. Test partial replacement with a suffix,
  grouped matching, key selection, short-window fallback, and dismissal.
  Hold background catalog and recent-use responses after cached candidates
  appear, then release them without editing. Verify unchanged row text,
  groups, order, positions and selection targets. Type and delete back to
  the previous query, then close and reopen; each uses the latest cache.
  Repeat in the full-screen picker, including composition-range changes,
  unknown initial data, confirmed-empty data and access denial. While the
  Activity is stopped, deny a catalog read and then return a different
  authorized directory. On resume, verify that only the new rows can be
  selected, even if the query did not change.
  Type a slash while a Snackbar suppresses candidates, update the cache,
  then dismiss the Snackbar without editing. Verify that the first visible
  candidates use the latest directory and recent-use data.
  Highlight a row, update recent use while the popup stays open and verify
  that Enter inserts the highlighted command. Then highlight the last row,
  show a Snackbar and change recent use while the popup is hidden. When it
  reopens at the top, Enter must follow normal editor behavior.
  Repeat selection and inside/outside-touch dismissal in For You, including
  a large-text app bar and the hidden-bar low-space layout. Lock a direction
  during submission/confirmation: retain the leading target and text start,
  disable `+`, close suggestions/options, and prevent draft mutation. Reject
  the send and verify editing and options recover without reopening a sheet.
- Fail one of several uploads through retry exhaustion. Try original
  manual retry, reselect, only failures, returning from skip confirmation,
  and confirming an unchanged skip set. Inspect layout in both themes.
- At normal and zero animation scale, record, stop, convert a recording,
  retry an upload and remove the last clip. Check the intermediate and
  final heights, editor focus, and that only current controls are available.
  Hold with the keyboard open and closed. Check the mic size and center,
  the chat outside the expanding circle and coverage of every corner.
  With a raised mic, check that the recording feedback has room above
  Send and that To text stays above the navigation bar. Repeat in RTL,
  including a direction change between recordings. Slide to the visible
  To text and Send labels.
  Watch for a second mic as the keyboard retracts and during the exit fade.
  Also release early enough for the draft to switch the button to Send
  before the keyboard moves it. Check that no mic lingers at the old position.
  Release before the circle reaches the targets and check for a draft
  without a full-window flash.
  Reverse a slide across both targets and release during the color change.
  Verify the action at the release point runs once.
- Fail a voice upload alone and in a draft with text, files and other
  recordings. Verify stable controls, playback, conversion and retry in
  both the editor and the attachment sheet. Send stays disabled with only
  failures. Cancel keeps the draft. Confirm skips the listed items only,
  preserving the order of successful clips. A retry never resumes a direct send.
- Hold a save for an existing chat's model, reasoning effort, or fast
  mode. Verify the new selection appears immediately and Send remains
  available. Verify the panel stays silent while saving and a failed
  save returns the control to its last confirmation. Lose a response and
  check that one Snackbar reports uncertainty. Compare submissions
  that start new runs before and after the save reaches the server.
  Verify each uses the setting saved when the server processes the
  submission. Check that an active task keeps its launch settings.
- Hold a send receipt, deliver queue status first, and then release
  receipt and history. Verify one transcript bubble and a Queue count
  scoped to automation. Skip a trigger successfully and exercise failure
  with the panel open and closed. Confirm stable focus and reading anchors.
- From New Chat, an existing chat, Reply Fork, and For You on a device with a
  camera, open Chat Options and verify `Take photo` appears between `Photos and
  videos` and `Files` (and is omitted on devices without a camera). Capture a
  photo, confirm thumbnail rendering, EXIF orientation, 512 MiB enforcement, and
  upload; verify cancel and 0-byte results clean up scratch files and restore
  draft, selection, and focus; verify unavailable camera apps show `Couldn’t
  open a camera app.` without mutating the draft; and verify process-death
  recovery stages the captured photo locally and uploads once workspace
  verification settles.
- Share plain text, a link with a subject, a single photo/file, combined text
  and media, and multiple files from Android's share flow into both an empty
  and a non-empty workspace new-chat draft, on cold start and warm start.
  Verify display during workspace preparation with locally staged attachments
  that upload once workspace verification completes, deferred application when
  a first send inside or outside a Project is in flight, inline failure for
  oversized or unreadable external files, and safe no-op for empty or rejected shares.
- In New Chat, an existing chat, a reply fork, and For You, paste a media-only
  clipboard item, paste mixed text plus a file, insert media through an IME,
  and drop external files onto the composer. Verify attached cards appear in
  order, mixed text still inserts without leaking raw `content://` URIs,
  media-only clips preserve existing text and selection, locked composers and
  rejected URIs (`file://`, own-app providers, intents, non-streamable cursor
  URIs) leave the draft unchanged, and items pasted during workspace
  preparation stage locally and auto-upload once workspace readiness completes.
  Verify inline `@mention` highlighting, boundary snapping, single-Backspace
  deletion, `/` workflow suggestions, IME composition, and draft/selection
  restoration retain parity under `TextFieldState`.
- Attach staged local PDF, video, audio, Markdown, plain text/JSON/CSV
  (`<= 256 KiB`), over-limit text (`> 256 KiB`), and unpreviewable `.zip` files
  in a composer draft. Verify PDF and video open full-screen with 0dp stage
  padding below the 64dp toolbar; audio and text/Markdown/JSON/CSV open
  full-screen in the centered 768dp column with 20dp phone / 32dp wide-detail
  insets, Save/Share actions, wide expand/collapse, and card focus or keyboard
  restoration on dismiss; removing a staged item while open displays the
  unavailable state and releases active PDF/media handles; restored server-only
  drafts open the uploaded artifact preview; and over-limit text or `.zip` files
  remain in the adaptive panel with `Save` and `Open with`.
