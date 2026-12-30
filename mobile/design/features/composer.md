# Composer

## Input layout

Show an editable composer on the first frame, even while history loads. Apply
[cold-start readiness](workspace.md#cold-start-entry-and-readiness) to `+` and
`Send`. Center the frame in its pane at the [conversation width](../shared/layout-and-navigation.md#window-and-pane-rules)
before the usual `24` side insets. Match its bounds and appearance across new chats, replies,
[reply forks](#reply-forks) and [For You](for-you.md#directions-and-send-outcomes).

Keep `+` (`Add attachments and tools`) at the leading edge. The trailing group
holds the [model](composer-tools.md#per-chat-settings), mic and one primary
circle. Keep `Send` in place when empty. Use the ink `arrow-up` on
`PrimaryAction` when enabled and the same slot for
[Stop](drafts-and-delivery.md#queue-and-stop). Respect system haptics on
send, stop, suggestion acceptance, recording start, model changes and errors.

Use the [shared capsule dimensions and corner radii](../shared/foundations.md#spacing-shape-and-accessibility).

| State | Layout |
| --- | --- |
| Resting | One centered line in a capsule. Use `What can I help with?` in `Placeholder`. |
| Focused, text or quotes present | Open the card with a bottom toolbar. Start full-width text `17` from the top, leaving `62` at the bottom and at least `116` total height. Grow from two to six lines, then scroll. |
| Banners, quota notices, voice drafts or [attachments](drafts-and-delivery.md#attachments) | Stack rows `8` above the frame. Attachments, recording and conversion alone leave an empty capsule compact. |

Keep the editor open for suggestions, sheets and For You direction editing.
Fold an empty editor without quotes when focus leaves or the keyboard hides.
Move height, corners, text, toolbar and recording tray together with
[composer motion](../shared/motion.md#shared-mobile-motion-tokens). Preserve
focus and keyboard state. Use the
[user-message paragraph metrics](conversation-content.md#inline-references) from the
first keystroke, including quote notes.

- **Android** uses a flat borderless `ComposerFill` frame with no edge or amber
  ring. Inset concentric toolbar targets `4dp` from
  the bottom and sides. Align open text with the `+` glyph (`20dp` in a
  `48dp` target, disabled while locked or unready). Leave `8dp` after `+` and
  `4dp` before the trailing control in the capsule. Allow the taller of `48dp`
  or one line plus `22dp`. Use an ink mic and `48dp` primary circle, neutral
  grey for empty Send. Return focus after [Add to chat](composer-tools.md#add-to-chat).
- **iOS** uses Liquid Glass. Mirror connector warnings on `+`. Hardware Return
  follows the Send checks and never activates Stop. Give text composition and
  open `@` or `/` menus priority. Shift-Return and onscreen Return insert a
  newline. Obtain
  [iOS AI data-sharing consent](../shared/state-and-feedback.md#platform-compliance-and-consent-gates)
  before sending content, voice, or share requests to third-party AI services.

### Recommended follow-up

Show an [eligible suggestion](conversation.md#completion-and-follow-ups) as
placeholder text. Accepting it inserts editable text without sending.

- In the compact capsule, show only the single-line suggestion. Tapping the
  text area opens an empty editor when the window allows expansion.
- In the expanded editor, place a localized `Use` button after the last
  visible word. Leave the first line full width when the preview wraps.
  Move text with the button if it would otherwise sit on its own line.
  Truncate at two lines, keeping the button after the ellipsis. Always
  insert the full suggestion.
- Extend the inline target downwards, keeping the previous line tappable
  as ordinary editor space. The target includes part of the usual bottom
  padding. Leave a gap of `4` before the toolbar targets.
- Keep Send in its usual position and disabled for an empty draft.
  On iOS, Space or Tab can also accept the suggestion.

## Short windows and keyboard

On Android, measure the window before the keyboard opens. Follow the larger of
keyboard and navigation insets without changing the frame width or height cap.
Leave `6dp` below the frame on phones and `16dp` in two panes. Reserve the
`Send to` touch area below the app bar. Cap text at `30%` of window height
(`48–160dp` at default scale), measuring attachments separately. Keep complete
scaled lines visible at the caret.

- Below `480dp` window height, use `12dp` sides and `8dp` bottom. Keep the
  capsule while typing here or when less than `360dp` remains above the
  keyboard. Allow at least `48dp` or one scaled line plus `16dp`.
- In short windows, or when attachments would leave fewer than two lines,
  replace the strip with a `48dp` square count button (`12dp` corners, `16dp`
  `paperclip`, `2dp` gap, `bodySmall` count, `Error` for upload issues). Its
  sheet keeps file chips, voice drafts and `Done` visible across keyboard changes.
- For You has a [low-space exception](for-you.md#low-space-above-the-keyboard)
  below `144dp` above the keyboard.

On iOS, native keyboard avoidance keeps the open card, toolbar and horizontal
attachment strip available even in short windows.

## Voice input

By default, keep the mic beside Send, including with text in the draft.
Request permission only on tap or hold. Offer system settings after denial.
[For You](for-you.md#directions-and-send-outcomes) accepts dictation only and
never attaches the temporary audio.

Tap to replace the toolbar without changing keyboard visibility. Show
`Discard recording` (`x`), a `28`-unit live waveform scrolling in from the
trailing edge, amber `Send recording` (`arrow-up`) and `Transcribe recording`
(`check`). Show `Uploading recording…` or `Preparing text…` during processing.
Disable ordinary Send while recording or converting. Transcription inserts
editable text without sending a voice message. Leave the text intact on
silence, quota or conversion failure, or if the original selection changed.

### Voice clips

| Player | Size | Waveform |
| --- | --- | --- |
| Compact draft or mixed iOS message | `136 × 44`, `12` corners | `7` bars |
| Full message | `245 × 48` capsule | `22` bars |

Make each player one play/pause button with a disc, evenly spaced bars and
tabular duration such as `0:05`. The bars show [playback progress](../shared/foundations.md#theme-and-color)
independently of loudness. Show `–:––` until the duration is known, elapsed
time while playing or paused and total time again on completion.
Keep draft removal separate. See
[sent playback](conversation-content.md#voice-messages) for playback order and errors.

### Recording controls

**Android** labels the mic `Record voice`. Record only in the foreground.
Keep the display awake during recording. After granting permission, start
a fresh hold. Stop on interruption or leaving the foreground.

Allow slight finger movement when tapping a recording control. Dragging
off the button cancels the tap. Keep the editor underneath out of reach
while the recording tray fades.

At start, use the remaining whole seconds in this message. Count all
voice clips and their known sizes, including pending and failed uploads.
An empty message allows `13:39`. A five-minute local recording leaves
`8:39`. At 32 clips or under one second remaining, ask the user to send
or remove a clip. Keep this limit fixed through the gesture. For You
dictation uses the empty-message duration.

Show tabular elapsed time such as `1:08` beside the tap waveform and above
the hold waveform. Switch to time left at one minute, including shorter
budgets from the start, and use `Error` in the last ten seconds. Reserve
space for both formats. Shorten the waveform first, then allow a two-line
timer. If the time would split or the countdown would be cut off, put
the timer above the controls for the whole recording. Keep tap targets
in place. Expose both times to screen readers and
announce countdown thresholds without speaking every tick.

On timeout, confirm the saved chat draft in a status banner. Discard still
removes the recording. If capture fails partway through, retain usable
audio and explain the interruption. Show segment progress for longer
transcriptions and apply the complete text once.

Holding expands a circle from the mic over `400ms` with fast-out-slow-in easing
from `PrimaryAction` through `PrimaryContainer` to `Surface`. Fade an early
release over `150ms`. Hide the keyboard without shifting the mic or targets.
Mirror `To text` and `Send` in RTL. Keep both circles in thumb reach, moving
them inward or lower in short landscape or high positions. Match hit areas to
the circles, give haptic feedback on crossing and keep the release hint clear
of the finger.

For You shows only `Release to transcribe`. Transcribe on release or at the
time limit. Keep only the text on interruption or failure. For silence show
`No speech detected.`

In chats and reply forks, keep the clip if transcription fails, the quota
runs out or the selection changes. For silence show
`No speech detected. Your recording is saved.`

| Release | Outcome |
| --- | --- |
| `Send` (tap or hold) | Upload privately. Send once when all attachments are ready and the same draft is active and unchanged. Any upload failure cancels automatic sending, even after retry. |
| `To text` | Restore focus and keyboard, dictate into the original selection and put the caret after the transcript. |
| Elsewhere, stop, Back, interruption or time limit | Keep a draft. The time limit overrides a highlighted target. |

Keep one row of `FloatingControl` clips with `To text` and upload retry.
Allow `32` clips and `25 MiB` of audio per message. If restoring a failed send
puts the draft over either limit, explain the limit and pause sending and sync.
Keep full-length synced recordings. If local audio is lost, keep the chip
removable and disable playback, conversion and retry.

**iOS** labels the tap-only mic `Voice input` and records continuously without
a countdown. Keep one draft chip above the composer. If dictation finds no
speech, show `No speech detected.` and discard the silent recording. After
interruption, capture or transcription failure, quota denial or a changed
selection, show `Recording saved` for retained audio and allow sending or
transcribing again. For an interruption show `Recording paused. Use the saved
recording when you're ready.` Show errors above the composer with
`Open Settings` for denied access.

### Voice-only recording

Hide transcription for new and restored recordings and the mic in For You.
Keep discard, waveform and send in the tray. On Android remove the `To text`
target and chip action. Releasing outside Send still saves a draft. When a
tapped recording cannot be sent, replace the arrow with `audio-lines` labelled
`Save draft` in the same filled icon button.

## Quoted passages

Stack quotes from [replies](conversation.md#selection-quote-and-fork), reviewed
mail and [eligible previews](artifacts.md#text-selection-quoting-into-chat) in
a scrollable region above the toolbar. Cap it at `280` units (`140dp` in a
compact Android window or keyboard layout). Keep `+` and Send reachable.

- Give each muted excerpt a `2`-unit leading rule and its own `×`. Android
  uses `12dp` start padding, an optional one-line mail or artifact source and
  two ellipsized lines. iOS uses `10pt` padding and the full excerpt.
- Focus and scroll to `Ask or comment on this quote` below each new excerpt.
  Show text between quotes when populated or focused. Keep a newly emptied
  field visible while its `+` menu is open and until focus returns.
- Target the active field for [tools](composer-tools.md), mentions, attachments
  and dictation. Allow quote-only sends.
- Removing a quote joins the surrounding text without losing references.
  Return to one field after the last removal. Discard the note except in
  [iOS reply forks](#reply-forks).
- On Android show a localized count for two or more quotes beside any compact
  attachment count.

## Reply forks

Open a separate temporary composer from an [eligible reply](conversation.md#fork-from-here).
Prefill a quote for a text selection. Keep the original Project when sending.

- **Android** opens a [panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  titled `Fork chat` with `git-branch`, `Forked from <chat title>` and the
  original Project (supplying the fork composer's own outer side insets across
  all three adaptive panel layouts). Keep the draft, model, attachments and voice separate from
  the source. Removing the quote keeps the fork linked to the original reply.
  Dismissing after Send leaves delivery running. Reopening that reply shows
  progress. Check uncertain delivery against the same send and
  preserve the draft and model with inline errors. Return to the original
  reading position on success. Give each `New chat created` notice its full
  display time, with `Open` targeting the latest fork. Clear it on departure.
- **iOS** opens a fitted `New chat` sheet from text selection. Removing the
  quote turns its note into editable message text and detaches the new chat
  from the source reply. Block swipe and close while sending. Allow editing
  after rejection. If delivery is unconfirmed, keep the message read-only
  and offer `Retry` for the same message. Ask `Discard draft?` before closing
  with edits or a pending attempt. Warn that closing won’t cancel an unconfirmed
  message. The prefilled quote alone needs no confirmation.

## Project target

On Android place a floating `Send to` chip `6dp` above New Chat at the frame's
leading edge. Follow the keyboard without shifting layout. Use a selected
`InputChip` with `FloatingControl` fill, `OnSurface` text, `OnSurfaceVariant`
icons and a trailing chevron. Show `No project` without an icon, `Send to
<Project>` with `folder` or `Send to <Pending name>` with `folder-plus`.

1. Open `Send to` with `Outside projects`, `New project` and active Projects in
   order. Use the [Project form](projects.md#project-form) with its optional
   computer folder (`1–120` trimmed characters; reject edits past the
   `256`-character input limit without truncating existing text or splitting an
   emoji).
2. Explain `The project will be created when you send your first message.` Use
   `Use this name` or `Use this project` with a folder. Save name and folder
   locally with the draft. Cancel preserves the previous target. Renaming a
   computer or changing its home leaves the same selected path unchanged.
3. At Send, lock the target and submit the pending Project, folder, chat and
   message together. Reuse that destination on retry. Disable the chip at once,
   fading it down `8dp` and scaling to `0.94` around bottom-start over `200ms`
   accelerating. Reverse on rejection over `200ms` decelerating and follow
   [reduced motion](../shared/motion.md#continuity-and-reduced-motion).
4. On confirmed loss of computer access in the picker or first send, hide the
   path, keep name and message and block Send even after Cancel or reopening.
   Require a confirmed folder removal or reselection, or another destination.
   Temporary errors and changes to other computers leave the choice intact.
   An unavailable Project also requires a new target.

On iOS show a dismissible `folder` banner with the Project name and `×` above
the composer when composing inside a Project.

## Verification

- Check focus, toolbar reach and caret visibility with a short window, keyboard
  and large text. Check folding with reduced motion.
- On both platforms, tap the end of a compact suggestion. Confirm the editor
  opens empty and folding it hides `Use`. Check short, wrapped and truncated
  prompts, including a line that fits without the button. Tap the previous
  line before using the button and confirm only the button fills the draft.
- Accept a suggestion by touch or keyboard and confirm it remains editable.
- Check microphone denial, interruption and the recording limit. Compare
  silence with a failed transcription and check voice-only labels on saved clips.
- On Android, check that tapping or holding to send a recording with a file
  delivers both together in one message.
- Edit and remove adjacent quotes in RTL without losing intervening text.
- Remove a fork’s quote and check the note, source link and Project. Check
  dismissal and retry after an unconfirmed send on each platform.
- Reopen a pending Project with a folder and verify recovery after access loss.
