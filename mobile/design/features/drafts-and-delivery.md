# Drafts and delivery

## Draft persistence

Keep a draft per existing chat. Home and Project New Chat share one draft per
workspace. The entry point supplies the default destination. Reopening restores
the [chosen target](composer.md#project-target). Preserve input, selection,
scroll and keyboard across resize, Back and return.

- Show new text and quotes immediately, even during restoration. Save locally
  and sync text, references, editable quotes, uploaded files and voice clips
  with [bounded retry](../shared/state-and-feedback.md#automatic-retries).
  On foreground reconnect, refresh the open chat or New Chat quietly. Reflect
  remote changes in an untouched editor and protect local edits. Leave inactive,
  For You and fork drafts alone.
- Editing shows the draft marker. Clearing or sending hides it at once, even
  before list refresh. Pending and queued messages do not count. Opening a chat
  alone leaves its marker unchanged. Follow confirmed changes when unedited.
- When the first send creates a chat, move follow-up text, recordings, file or
  camera picks and visualization choices there. Respect a draft already in that
  chat and keep independent New Chat edits in their workspace. On creation
  failure, keep follow-ups. Never put an optimistically submitted voice
  message or its accompanying text and files back into the composer.

On Android, [visualization choices](composer-tools.md#visualization) stay on
this device across chat changes, reopening and remote edits. Fork choices last
only for that editor. If any saved part cannot be edited safely, keep the
remote draft and its marker and pause sync silently. Leave each file copy
independently removable. Show the saved marker again on rejection, including
in two panes and the Status and Chats widget.

On iOS a failed refresh stays quiet when there is no pending edit. Show one
dismissible notice above the editor for a failed write. Give local storage
and conflict decisions priority, then the failed voice, delivery or import
action, then an unsynced edit (including a clear) with `Sync draft`.
Keep per-message and per-file retry controls with the content. Closing the
notice keeps the recording, local edits and pending writes intact. A successful
read alone does not reset draft dismissal. When realtime recovers, check the
remote draft before uploading pending edits, including a clear or an edit made
before the first successful load. Keep conflict resolution explicit.

For local restore or save failures, enable `Copy draft text` only when the
editor contains text.

| Problem | Available actions |
| --- | --- |
| Unsupported draft content | Explain the limitation and offer `Open on web`. |
| Local restore failed | Show `Cannot restore the device draft. Clear it explicitly to start again.` with the reason. Disable `Save on this device`, sending and sync until the user chooses `Clear draft` in [Add to chat](composer-tools.md#add-to-chat). |
| Cross-device conflict | `Keep this draft` or `Use other device's draft` |
| Local save failed | Retry with `Save on this device`. |
| Sync failed | `Retry draft sync` or `Sync draft` |
| Chat or send error | `Refresh` and `Open on web` |

### References from another device

Restore [inline references](conversation-content.md#inline-references) in place
in text and quote notes. Keep the original item, saved title, skill scope and
`/name`, profile choices and template settings through editing, reopening and
retry. Use [mention editing](composer-tools.md#at-sign-mention-suggestions)
for movement and deletion. Android displays workspace paths as `@path`.
Opening a draft never requests access. Omit retired video and avatar choices
while preserving adjacent content, quotes and sent history.

- A bound skill never opens suggestions. Stop a `/` or `@` query at the next
  reference. Insert a space before it and leave the caret there even if the
  title begins with a space. Only plain text counts as a command or follow-up
  already present. Spaces in a title do not separate commands.
- If Android recognizes a reference without changing the text, retain focus
  and typing and move the selection to its boundaries. On replacement, close
  obsolete pickers and return focus. Never apply typing or a choice
  intended for replaced text to another field.
- Keep each occurrence on its own side of a [quote](composer.md#quoted-passages),
  even with identical labels. Keep note edits with their quote and drop them
  if another device removes it. Edits beside a reference never restore a
  reference or file removed on another device.

## System share into a new chat

**Android** opens the active workspace's New Chat without sending. Dismiss open
overlays. Accept one or more text, link, media or file items. Put a distinct
subject above the text. Ignore empty or unsupported shares and report
unreadable or oversized files inline. Start an empty draft `Outside projects`
or append after a blank line to an existing draft without confirmation. During
a first send, wait for the outcome and open a fresh draft.

**iOS** accepts one web link or up to ten files in the Share Extension.
For unsupported selections show `Choose one web link or up to 10 files of 512
MB or less each.` Present `New chat` in the extension with `Cancel`, the Okou
wordmark, inline editing, image paste and removable chips.

- Ask `Share with AI services?` on every attempt, including retries, before
  uploading files, creating a chat or sending a message. Allow `Cancel` and
  swipe to dismiss during initial consent and upload. Disable both during
  chat creation and submission.
- If an upload fails before chat creation, show the error on the file.
  For a recoverable failure, keep the draft editable and files removable.
  Tap `Send message` again to retry, reusing completed uploads.
  Block editing and sending if sign-in, access or an app update is required.
- If delivery is uncertain, show `Send not confirmed. Retry to check before
  sending again.` Restore `Cancel` and swipe dismissal until the user retries.
  Keep text and attachments read-only. On retry, check the chat first and
  finish without resending if the original message is there.
- In the main app offer `Add` and `Discard` for any remaining
  `Shared on this device: <filename>` banner.

## Attachments

Accept photos, videos, documents, camera captures and pasted images from
[Add to chat](composer-tools.md#add-to-chat) or the editor. Keep selected files
available through slow uploads and reopening. The same limits apply to shares.

| Platform | Per file | Oversize message |
| --- | --- | --- |
| Android | `512 MiB` | `File exceeds 512 MiB` |
| iOS | `512 MB` | `File too large (max 512 MB).` |

Place a horizontally scrolling `36`-unit single-row strip above the composer with
`8` gaps (`11pt` Liquid Glass corners on iOS, `10dp` `FloatingControl` corners on
Android). Every composer item shares the same single-row height and embedded
trailing `x` removal control:

- Visual media (images and videos) show a `24 × 24` thumbnail (with a centered
  play glyph on ready videos) beside the embedded `x`, without repeating the
  filename.
- Files show a `24 × 24` file-type icon beside one middle-ellipsized filename
  (capped at `220sp` on Android and `220pt` at default scale on iOS, bounded by
  available width) and the embedded `x`.
- During upload, show a determinate progress ring (or spinner while waiting or
  checking) inside the `24 × 24` leading slot, with an inline tabular percent on
  file chips and full accessible status (`Waiting to upload…`, `Uploading N%`,
  or `Checking uploaded file…`).

Block Send during upload. Recover temporary failures quietly. Never
automatically restart a cancelled, inaccessible or refused upload, or one
awaiting confirmation after transfer. Preserve other files and text. Keep
failed attachments in the same single-row `36`-unit height with `Error` styling,
inline retry or reselect action, and embedded `x` removal; expose the full
failure reason to accessibility and in the shared composer notice when shown.

### Android files

Use the system photo and document pickers and external camera without requesting
camera access. If unavailable show `Couldn’t open a camera app.` Accept keyboard
media, paste and drag and drop. Insert accompanying text once, immediately,
without inserting a file's URI as text. Keep editing available while files are
checked. Add eligible external files to the original draft in selection order.
A wholly invalid selection leaves the draft and any file being replaced untouched.
Offer `Clear draft` even when the only input is a file still being checked.
Clearing the draft discards pending files and cancels active uploads. Files
still waiting for an upload slot must not start. Keep later input and other
drafts intact.

While the camera opens, show progress in place of `+` without moving the
composer. Keep the draft and selection, and block another picker or Send.
Back cancels preparation. Leaving the editor or changing its destination
before the camera opens also cancels it. After capture, return the photo to
the draft that requested it. On cancellation or failure, restore the controls
and focus without adding a photo.

Use `FloatingControl` chips with [control corners](../shared/foundations.md#spacing-shape-and-accessibility).
Show the [`GIF` badge](conversation-content.md#sent-attachments) at bottom-start for
uploaded animations only when clear of progress or errors.

- Open images, videos, PDFs and audio in their [viewers](media-viewers.md).
  Also preview supported text, Markdown, JSON, CSV, TSV and code files up to
  `256 KiB` in [document viewers](document-viewers.md).
  Use a detail pane where available and full window over a fork. Keep previews
  within the active screen outside share selection.
- For unsupported or oversized previews, show a [Result card](conversation-cards.md#result-cards)
  in a panel with name, kind, size, explanation, tonal `Save` and filled
  `Open with`. Below `480dp` height move the filename into the header so save
  confirmation leaves it visible.
- Show `File unavailable` for unreadable files and `Upload failed` for failed
  transfers. Offer `Retry attachment` for a failed transfer with a readable
  copy or `Choose file again` for unreadable or oversized files. Replace the
  file in place.
- Failed attachments alone cannot send. With other valid content, ask
  `Skip attachments that didn’t upload?` and list filenames and numbered voice
  messages. `Return to editing` keeps everything. Only `Continue sending` on
  this confirmation can omit the failed items.

### iOS files

Omit the animation badge. Follow [Share Extension recovery](#system-share-into-a-new-chat)
when sharing from another app. In the main app, keep Send disabled until
each failed file is ready or removed.

- Offer `Retry attachment` on the file. If checking a saved upload failed,
  retry the check without uploading again.
- If the upload is missing, show `File unavailable. Retry to upload it again.`
  when a local copy is readable. Without a readable copy, show
  `File unavailable. Remove it and choose it again.` with removal only.

## Send and queue

Start sends and retries, including `Try again` and `Continue` on replies, only
from the active editor. On Android a covering panel, dialog, preview or system
picker blocks submission until dismissal. Inline or background authorization
leaves editing available. Changing Project cancels pending taps, skip
confirmations and automatic voice sends while preserving the draft and clip.

On Send fix the destination, message and attachments in an end-aligned bubble.
Follow [Sending a message](#sending-a-message) below for send motion and
indicator timing.
Let an already submitted message finish for its original destination even after
navigation. Show the next draft immediately, even if the user retypes the
departing message. Keep [sent attachments](conversation-content.md#sent-attachments)
visible. On acceptance remove progress immediately and show one history entry.

### Sending a message

The text the reader typed becomes the message. One `send` progress (`200ms`,
`(0.2, 0.4, 0.4, 1)`) drives all of it on both Android and iOS:

- The text leaves the composer from where it was drawn and travels to its
  bubble. Its frame, wrap width, and size move together, and the bubble's fill
  is complete halfway. The bubble itself stays empty until the text lands.
- The transcript moves up under it to its new end, and the composer folds
  behind it. On Android, the composer starts at its displayed height even when
  the sent draft spans several lines or includes quotes. If the reader resumes
  editing, the composer takes over from its displayed position and reopens over
  the usual `220ms`, even if the message lands sooner. A second send starts
  folding from the height on screen. A reader far up in the chat first returns
  to just above the new message, so the travel is always short. On iOS the fold
  uses `composer` timing, synchronized with the system keyboard curve when the
  keyboard animates.
- The activity line keeps its place and fades in over `160ms` after landing.
- A message with files, quotes or mentions, or a voice clip—or on Android more
  than `1,000` characters, and on iOS active IME marked-text composition—does
  not travel: it fades in where it lands while the transcript moves (`composer`
  timing).
- Dragging the transcript hands it back to the reader at once. With reduced
  motion, the message and transcript settle immediately in place.

On Android the top of the open composer lifts with the text before moving
sideways. Its opaque fill narrows to the message width. A short curve of the
same color joins the two edges as they part, then pinches away within a `32dp`
gap. The text keeps its size and gains room for new lines before the bubble
narrows. The toolbar stays clear. A compact composer has no separate text row,
so only the message lifts. A scrolled draft lifts from the text in view, both
for a single line scrolled sideways and for a multiline draft that wraps into
fewer lines in a wider bubble. In a short window, the single-line editor shows
line breaks as spaces. The bubble restores those breaks as it opens, before it
lands. When the line wraps, horizontal scrolling ends. A wider bubble reveals
the final lines as it opens. When wrapping stays the same, the text follows the
reading edge, including the right edge in right-to-left layouts.

The `Sending…` mark, and the matching screen-reader state, appear only when a
message is still unconfirmed after `2s`.

### Delivery status

Show the delayed circular indicator before the bubble. Android uses a `14dp`
`OnSurfaceVariant` spinner in a `16dp` slot, `8dp` from the first line, with
a static arc under reduced motion. Place failure captions and `Check and retry`
below the affected message.

- **Android** follows [ongoing recovery](../shared/state-and-feedback.md#automatic-retries)
  for unconfirmed sends in the foreground. On rejection in an existing
  chat show muted `Not sent` and offer retry while that message remains
  available. Reopen the saved draft after interruption without resending.
- **iOS** makes one attempt per tap and retains pending messages across
  restarts. Show `Message not sent. <reason>` for a definite rejection and
  `Delivery not confirmed` for uncertain or restored failures. Retry is manual.

### Protecting the next draft

On Android, sending clears only the sent draft while preserving unseen remote
content, newer local or cross-device edits (even with identical wording), and
each message's quotes, notes, references, files, and For You context. If a
replacement draft arrives while follow-up input is present, show the remote
draft first followed by the new input after a blank line, and keep local edits
intact on uncertain saves or pending uploads.

### First-send confirmation

Lock the chosen destination until the first send settles.

- **Android** shows one Snackbar `8dp` above [Send to](composer.md#project-target).
  For a rejected voice message, show `Couldn’t send the voice message.`
  For other messages, restore the draft, files, target and follow-up edits and
  show `Couldn’t send. Your draft is kept.` When the Project is unavailable,
  show `This Project is unavailable. Choose another destination.`
- **iOS** retains a pending first send outside Projects across restart and
  checks it on launch. Disable New Chat and show `Delivery not confirmed` while uncertain.
  Offer `Keep editing`
  with a `Sending again may create a duplicate chat.` warning and `Check and
  retry`, switching to `Check status` when a retry is no longer safe. Inside
  an existing Project create the chat first, keeping non-voice drafts on
  creation failure, then use [existing-chat delivery](#delivery-status).

### Queue and Stop

With an empty draft, put [`Stop`](../shared/foundations.md#theme-and-color)
in the Send slot when there is work to stop. For recovery, show
`Stopping has not been confirmed.` above the composer. `Check status`
checks the outcome without repeating the stop. Clear the banner when the
stop is confirmed or the affected work ends.

- **Android** targets the displayed run. While waiting for confirmation,
  disable Stop, show a spinner and announce `Stopping…`. If a fresh check
  shows the run still active without a confirmed stop, show the banner with
  `Check status` and `Stop again`. Keep them on one line or stack them in
  that order when space is short. Disable both in place during a status
  check. Re-enable them if the run is still active or the check fails.
- **iOS** offers Stop even when work is only queued. Recall queued items
  before interrupting active runs. Return to Send while the stop is pending
  unless other work remains available to stop. Show the banner for rejected
  or uncertain stops. Offer `Check status` alone unless history is available
  and at least one stop was rejected. In that case, `Stop again` retries only
  the rejected stops, leaving newer work untouched.

For queued triggers see [Automation Queue](workflows.md#automation-queue).

## Verification

- Switch between New Chat and existing chats. Check markers, local edits and
  quote boundaries after reopening and cross-device changes.
- On iOS compare a draft that cannot be restored with a failed save. Check
  that `Clear draft` remains available in an empty editor after a restore failure.
- On Android, paste a file with a caption and keep typing while it loads.
  Check that the caption appears once. Clear a file without a caption while
  it loads and check that new text can be sent immediately. Share into an
  occupied draft.
  In the iOS Share Extension, compare dismissal during initial consent and
  upload, after an unconfirmed send and while retrying.
- Check chip width with large text in a narrow window. When one of several
  uploads fails, compare retry in the app and Share Extension. Check that
  replacing, removing or skipping a file preserves the others.
- On Android, try Back and a Project change while the camera opens. Return
  with and without a photo and check the original draft, focus and controls.
- Type while sending and check the next draft after rejection or interruption.
- Compare first-send recovery inside and outside a Project. Confirm that a
  status check never creates a duplicate.
- Check Stop with queued and running work in a narrow window. Compare the
  actions after rejection, an uncertain result and a failed status check.
