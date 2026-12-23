# Composer, drafts, and delivery

## Input layout

Show an editable composer on the first frame of new and existing chats while
history loads, applying
[cold-start readiness](workspace.md#cold-start-entry-and-readiness) to `+` and
`Send`. Center the shared composer in its pane up to `768dp` before side
insets, matching horizontal frame bounds and base appearance across new chats,
existing chats, [reply forks](#reply-forks), and
[For You](for-you.md#directions-and-send-outcomes) at equivalent pre-IME window
and pane widths.

- **Surface:** The branded iOS composer surface (`OkouComposerSurface`): the
  `card` fill (white in light) with the floating controls' `1dp` edge, the
  same focused or not, and no shadow or elevation, even over the scrolling
  transcript; amber stays for `Send`. Text is `bodyLarge` `OnSurface`; the
  single-line `What can I help with?` placeholder is `Placeholder`.
- **Capsule and open surface:** At one line the surface is a `48dp` capsule
  with `+` flush at its leading edge and the trailing action flush at its
  trailing edge. It opens, as iOS does, while the editor has focus or the
  draft holds anything (text, a quote, attachments, a voice clip being
  recorded or converted): `28dp` corners, the text across the full width at
  least two lines tall and aligned to the top, `17dp` below the top and `62dp`
  above the bottom, where the toolbar row sits (at least `116dp` in all). Each
  toolbar target is centred on its corner's arc (`4dp` in from the side and
  bottom), and the open text starts on the `+` glyph's edge. It folds back to
  the capsule when the draft is empty and either the editor loses focus or the
  keyboard goes away. For You's direction editor focuses as it appears, so its
  surface opens too (iOS `writesDirection`). Add to chat opened from the
  editor hands focus back when it closes, so the surface stays open under it
  instead of folding and reopening. The surface keeps the capsule while typing
  in a short window (`< 480dp`), or when less than `360dp` of the window shows
  above the keyboard. One `220ms` progress moves corners, height, text and
  toolbar together, and snaps with reduced motion; the editor keeps its focus
  and IME session throughout.
- **Rows above the card:** The quota banner, notices (`OkouBanner`), voice
  drafts and attachments sit above the card with an `8dp` gap, never inside
  it. Each arrives and leaves on the same progress (`ComposerSlot`).

| Area               | Specification                                                                                                                                                                                                                                                                                                             |
| ------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Outer insets       | `24dp` sides, the iOS page inset, so the surface lines up with the transcript (`12dp` in a short window); `6dp` bottom on phone (`16dp` in two panes, `8dp` in a short window) above safe and IME insets.                                                                                                                 |
| Single & multiline | At one line the text region is at least `max(48dp, 1 line + 22dp)`, vertically centred, `8dp` after `+` and `4dp` before the trailing action. Open, it is at least two lines.                                                                                                                                             |
| Height cap         | The editor grows to six lines, then scrolls; the text area is also capped at `30%` of pre-IME window height (`48–160dp` at default scale), measuring attachments separately.                                                                                                                                              |
| Actions            | Leading `+` (`20dp` `OnSurface` glyph, `48dp` target, always kept in place and disabled when locked or unready), then the chosen model's mark while open. Trailing: the plain ink mic, then the primary action in a `48dp` circle. Both always show; `Send` is neutral grey while there is nothing to send.                       |

The primary action keeps one place and changes role in it: `Send` (amber
`PrimaryAction`, ink `arrow-up`), `Stop` while a run is active and the draft is
empty (`interrupt` fill, a square, then a spinner and `Stopping…` until the
stop is confirmed), or `Accept suggestion` (neutral with an edge). The
suggested follow-up is the empty composer's placeholder; accepting it puts the
prompt in the draft and holds the action for `300ms`, so the same tap cannot
also send it. Typing always brings `Send` back.

The model mark opens [model settings](#per-chat-settings). It carries a
warning badge when the chosen model can no longer answer. A window of
`>= 480dp` that keeps the capsule shows it there; a narrower one keeps a
`Model` row in Add to chat.

Send, stop, accept, record start, a changed model setting and an error each
play one short touch feedback (`OkouHaptic`), under the phone's own setting.

## Short windows and keyboard

Choose ordinary vs. compact composer from pre-IME window height (`< 480dp` is
compact): in compact height, use `12dp` sides and `8dp` bottom, keep one
visible text line (`max(48dp, scaled 24sp + 16dp)`), and replace the inline
attachment strip with a `48 × 48dp` attachment-count button (`18dp`
`paperclip`, `bodySmall` count, `2dp` gap, `12dp` corners, `Error` tint on
upload issues) opening the attachment sheet (`96dp` image previews + `Done`).

- Follow the union of keyboard and navigation insets with platform IME motion
  while keeping horizontal bounds and height cap fixed (reserving New Chat's
  `Send to` touch area below the app bar).
- When the attachment rows would leave fewer than two lines of text, fall back
  to the compact attachment-count button. Keep the attachment sheet open across
  IME changes.
- For You applies a dedicated
  [low-space exception](for-you.md#low-space-above-the-keyboard) when space
  above the IME drops below `144dp`.

## Voice input

The mic stays beside `Send` across Home New Chat, Project New Chat,
conversation replies, reply forks, and For You, so a draft with text can still
take a recording.

- **Permission & limits:** Request microphone permission only after an explicit
  tap/hold (requiring a fresh hold after granting; linking to app settings if
  denied). Cap Android capture at `60s` foreground-only (`08 / 60 s` tabular
  timer with reserved width, turning `Error` in the final 10 seconds, live mic
  waveform).
- **Tap to record:** Replaces the toolbar with one tray inside the card,
  without changing keyboard visibility: `Discard recording`, the live waveform
  (`28dp`, new levels from the trailing edge) with the elapsed time, amber
  `Send recording`, and `Transcribe recording`, which inserts an editable
  transcript. While the text or the send is being prepared the tray says so.
- **Hold to record:** Expands a full-window circular recording surface from the
  mic button's screen position (dismissing the keyboard without shifting the
  mic or slide targets; RTL-mirrored). Place two large circular slide targets
  within thumb sweep—`To text` and `Send` (repositioning inward/below in high
  or short-landscape positions while keeping hit areas matched to visible
  circles, highlighting with haptics on crossing, showing the active release
  hint away from the finger, with no lock/cancel bubble). For You supports
  dictation only (`Release to transcribe`, no slide targets, temporary audio
  never attached).

| Release / stop event                                 | Result                                                                                                                                       |
| ---------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| Release over `Send`                                  | Privately upload the clip and send once while this unchanged composer remains active (upload failure cancels auto-send; never auto-resumes). |
| Release over `To text`                               | Restore editor focus and keyboard; dictate into the original selection and place caret after transcript without sending.                     |
| Other release, stop, Back, interruption, or `60s`    | Keep as a voice draft (`60s` limit overrides a highlighted target).                                                                          |
| No speech, quota/transcription failure, or edit race | Keep the recording and current editor text intact.                                                                                           |

- **Voice drafts:** One row above the card holds the clips as the chat draws
  them (`VoiceClip`, compact, with a `1dp` edge), each with play/pause, `To
  text`, remove, and upload retry on the clip itself (up to
  `32` clips / `25 MiB` audio per message; pause send/draft sync
  with a limit notice if a restored rejection + new clips exceed the limit).
  Preserve full-length synced recordings and segment long recordings cleanly
  during transcription. If Android evicts a failed local recording, keep the
  row removable while disabling playback, `To text`, and retry.
- **Voice transitions:** The tray and the drafts follow the surface's `220ms`
  progress. Hold-to-record
  expands a clipped circle from the mic over `400ms` fast-out-slow-in
  (blending fill from `Primary` through `PrimaryContainer` to `Surface`),
  stopping and fading out over `150ms` on early release. Zero animation scale
  settles all states immediately.

## Quoted passages

When a draft includes one or more quoted passages (from assistant replies,
reviewed mail drafts, or
[eligible artifact previews](artifacts-and-viewers.md#text-selection-quoting-into-chat)),
stack a bounded scrollable quote region above the bottom action row (`+`,
optional compact attachment count, localized multi-quote count when `>= 2`
quotes exist, and `Send`), keeping the shared composer card frame.

- Each quote header has a `2dp` RTL-aware `OnSurfaceVariant` start border, `12dp`
  start padding, optional single-line `labelSmall` source label (mail or
  artifact), two-line ellipsized `bodyMedium` `OnSurfaceVariant` excerpt, and
  an independent `48dp` remove (`×`) button.
- Place a dedicated note editor (`Ask or comment on this quote`) directly below
  each quote, showing interstitial text editors around quotes when non-empty or
  focused.
- Cap the quote scroll area at `280dp` (`140dp` in short/compact IME windows)
  clamped above the `48dp` bottom row so `+`, count, and `Send` stay visible.
- Adding a quote focuses and scrolls its note into view; removing a quote
  merges adjacent text gaps (preserving inline mention offsets) and returns to
  the single editor when the last quote is removed. Quote-only drafts are
  sendable; `@` mentions, `/` workflows, attachments, and dictation target the
  active editor.

## Draft persistence

Existing chats store individual drafts (text, inline mentions, quotes,
attachments); Home New Chat and Project New Chat share one workspace new-chat
draft (entry point chooses default destination; reopening restores chosen
destination). Retain input, selection, scroll, and keyboard across resize,
Back, and returns.

- **First-send handoff:** When the first message establishes a chat, move any
  follow-up text, recording, or file/camera pick into that new chat unless the
  chat already has a draft or the user started editing from another New Chat
  entry; on creation failure, keep follow-up edits with the restored draft.
- **Indicators & sync:** Update list draft indicators on meaningful local edits
  (pending/queued sends do not count as drafts). Persist locally and sync
  supported draft parts (text, inline Project/Chat/Computer mentions, editable quotes,
  files, voice clips) silently with bounded retry; leave server drafts
  containing unsupported parts untouched and pause sync for that draft while
  uneditable on Android.

### System share into a new chat

Sharing single or multiple text, link, media, or file items from another app
opens the active workspace's New Chat draft without auto-sending (dismissing
open overlays on warm arrival). Combine shared subject above shared text when
not duplicated; accept external content payloads up to `512 MiB` per file
(reporting oversized/unreadable items inline; ignoring empty/unsupported
shares). Populate an empty draft targeting `Outside Projects`, or append after
a blank line to an existing unsent draft without confirmation. If a first send
is already in flight, hold the share until it settles, then open a fresh draft.

## Reply forks

Opens the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
titled `Fork chat` over the source conversation (`fork_right` + `Forked from
<chat title>`, original Project if any, full-width shared composer with
separate temporary draft/model/attachments/voice, prefilled with a quote when
launched from text selection).

Sending starts a new chat in the original destination (never silently moving
out of its Project); dismissing after Send keeps delivery running (reopening
that reply shows pending progress). Uncertain outcomes reconcile with the same
submission; failures stay inline preserving draft and model. Acceptance
returns to the source reading position with `New chat created` and optional
`Open`.

## Project target

Show a floating selected Material 3 `InputChip` (`SecondaryContainer`, `6dp`
above the composer frame aligned to frame start, following IME without shifting
layout) displaying `No project` (no icon), `Send to <Project>`
(`folder`), or `Send to <Pending name>` (`create_new_folder`) with trailing
chevron.

- Tapping opens the shared single-choice panel titled `Send to` (`Outside
Projects`, `New Project`, then active Projects in order). `New Project` opens
  the shared name editor (`Project name` / `Use this name`, trimmed `<= 120`
  characters, bounded at `256` UTF-16 code units while editing) stored in the
  draft until first send.
- On Send, freeze the target and dismiss the chip (`200ms` accelerating fade +
  `8dp` downward tuck + `1.0 → 0.94` scale around bottom-start, RTL-mirrored,
  dropping interaction immediately; reversing over `200ms` decelerating on
  definitive rejection; immediate at reduced motion). Pending Projects create
  Project, chat, and first message as one submission. If the selected Project
  becomes unavailable, disable `Send` until the user selects another target.

## Add to chat

`+` (`Add attachments and tools`) opens the shared adaptive panel titled `Add to
chat`, as iOS `ComposerAddSheet`: an `88dp` `Camera` tile when a camera exists,
a card with `All photos` and `Choose Files`, and, while the draft holds
anything, `Clear draft` in a card of its own. The app asks for no photo
permission, so the strip shows no recent photos; `All photos` opens the system
picker. Workflows are reached by typing `/`.

`Model` appears here only in a window too narrow and too short for the
composer's own model mark. Its pages run inside the same panel using
[compact horizontal transitions](../shared/motion.md#adaptive-panel-transitions)
(Back steps one level; drag/scrim dismisses directly and restores draft,
captured cursor, and keyboard or `+` focus). Route active conversation
Snackbars over the open panel without shifting content.

### Per-chat settings

`Model settings` has two pages, as iOS. The first is one card of value rows:
`Model`, `Thinking effort` and `Speed` (`Standard` or `Fast`, with its
subscription cost under the card), the last two as value menus and only when
the model offers them. `Model` opens `Chat models`: `Okou` and Okou's own
models first, then `ChatGPT / Codex`, `Claude Code` and `Google AI` under their
marks, with a check on the chosen one and `Plan restricted` or `Reconnect
required` where it applies. Picking returns to the first page. Each choice is
saved as it is made.

New chats inherit member model defaults with optional draft overrides (carried
at creation, then cleared for future new chats). While drafts or defaults are
unknown, hide the model mark without guessing; while first send or
list sync is pending, show known selections disabled without reverting
overrides. If model catalog reads fail with no catalog, keep `Model` disabled
with `Couldn’t load` in its supporting line.

In existing chats, model, reasoning effort, and fast-mode changes apply
optimistically and save silently in order without blocking `Send` (running
tasks retain launch settings; changing effort preserves compatible speed tiers
including Ultrafast selected elsewhere). Failed or uncertain saves roll back
only that change with one panel or conversation Snackbar.

## Slash workflow suggestions

Trigger on a single caret inside an ASCII `/` token at start of text or after
whitespace (ignoring full-width `／`, URLs/paths, or selections). Rank exact →
prefix → contiguous → fuzzy (`>= 3` chars) matches case-insensitively with
recent use tie-breaking (bare `/` shows up to 3 recent uses, then remaining
workflows; private supersedes same-name shared). Retain the active query's
displayed list while unchanged (adopting background cache updates on query edit
or reopen; retiring immediately on access loss).

- **Popup presentation:** Panel as iOS `OkouSuggestionPanel` (a title of
  `Search workflows` or `Workflows` with a `Dismiss suggestions` close button,
  the floating controls' fill and `1dp` edge, `20dp` card corners, flat with no
  shadow, max `264dp` high, `8dp` above composer / below app bar,
  [150ms popup motion](../shared/motion.md#in-place-transitions)) with `>= 56dp`
  rows at the `16dp` chat radius (`20dp` workflow icon, `labelLarge` command
  with SemiBold matches,
  `bodySmall` `name · purpose`). Status copy: `Loading workflows`, `No
workflows available`, `No matching workflows`, `Workflows are temporarily
unavailable`. If a full row cannot fit above the composer, open the
  full-screen Workflow picker after IME commit. Tapping replaces the command
  token with a trailing space (preserving newlines); Escape or Back closes
  cleanly. Suppress reading jump while open; Snackbars take precedence.

## At-sign mention suggestions

[New chat from a computer](computers.md#new-chat-and-system-usage) inserts
`@Computer name` with a trailing space at the start of the new-chat draft.
Keep its device ID and name snapshot through editing, saved drafts, sends and
failed-send recovery. Reuse inline mention styling and deletion. Preserve
existing text, references, quotes, files and project selection. Opening the
composer neither sends a message nor grants access. Computer references enter
from device detail and do not expand the suggestion list.

Mutually exclusive with `/`; triggers on a single caret in an ASCII `@` token
at start or after whitespace (ignoring emails and full-width `＠`). Searches
loaded Projects and non-hidden titled Chats (prefix before substring, up to 3
per type filling unused slots up to 6 total, Projects before Chats per tier) in
the shared popup (`20dp` `folder`, `chat_bubble` or `computer` icon, `labelLarge` title,
full-screen sheet fallback when tight).

Inserts `@Title` inline with `SecondaryContainer` / `OnSecondaryContainer`
Medium highlight ([color exceptions](../shared/foundations.md#color-exceptions)).
Arrow keys cross the token in one press, taps snap to boundaries, Backspace at
end deletes the whole reference, partial IME edits convert safely to plain
text, and reference-only messages are sendable.

## Attachments

Uses Android's system Photo Picker, system camera (`Take photo`, without
requesting the camera permission; `Couldn’t open a camera app.` if unavailable),
document picker, and rich content paste / IME media / drag-and-drop (accepting
external content payloads only, leaving plain text/links to normal editing,
splitting mixed text+file clips, and staging bytes immediately so short-lived
clipboard/drag grants survive slow uploads or cold start).

- **Preview routing:** Staged local images, videos (with `40dp` extracted
  frame thumbnail), PDFs, audio, and supported text/Markdown/JSON/CSV/TSV/code
  files up to `256 KiB` open in the shared full-screen / detail-pane viewers
  (or full-window over the modal in reply forks); unpreviewable or oversized
  local files open in the shared adaptive panel: the shared result card with the
  name, kind and size, why there is no preview, then an outline `Save` beside the
  filled `Open with`. A window under `480dp` tall names the file in the panel's
  header instead of a card, so the save confirmation cannot cover it.
  Discard pending taps if another screen or Share selection takes over first.
- **Card geometry & upload states:** One horizontal row above the card, `8dp`
  gaps, `FloatingControl` fill and its `1dp` edge, `14dp` control corners as iOS
  `ChatAttachmentChips`. Every kind is one `240sp` wide chip: a `40dp`
  thumbnail or `file` icon, the name, one status line, and a `circle-x` remove
  button. A scrim and spinner cover the thumbnail while it uploads; a failure
  shows its reason with `Try again` or `Choose file again`. Uploaded
  animated image draft cards (GIF, Animated WebP, Animated HEIF, and other
  OS-supported animated formats) place the compact `GIF` badge `6dp` from
  bottom-start (hidden while the bottom upload/error status overlay is shown).
  Sent messages place attachments end-aligned above the text bubble, outside
  it and without a fill, `8dp` apart as iOS `UserMessageView` (up to `85%`
  width, `4:3` single image `<= 180dp` tall, 2-column grid
  `<= 160dp` each for multiple images with `8dp` bottom-start `GIF` badges and
  merged `Animated image` TalkBack state descriptions on animated images,
  followed by files).
- **Limits & failures:** `512 MiB` per file. Temporary upload errors show
  `Waiting to upload` during bounded retry; exhaustion shows inline `Error`
  `Upload failed · Retry` (or `Choose file again` if unreadable). Disable
  `Send` while uploading or when only failed attachments exist; sending with
  other valid content plus failed attachments opens confirmation
  `Skip attachments that didn’t upload?` (listing filenames and numbered voice
  messages; `Return to editing` vs. `Continue sending`).

## Send and queue

On `Send`, freeze target, body, and attachments into a pending end-aligned user
bubble with a `14dp` `OnSurfaceVariant` circular spinner (`Sending…`, static arc at
reduced motion) in a `16dp` outer-start slot (`8dp` gap, on the bubble's
first line) while keeping the
composer editable. Reconcile unknown outcomes with
[shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries)
in process memory using original deduplication IDs until accepted, definitively
rejected, access-lost, or process exit.

- **Existing chat rejection:** Replace the spinner with a `14dp` `Error`
  `error` icon (`Not sent`), exposing a `48 × 48dp` `Retry this same message`
  target while safely replayable in memory.
- **Acceptance:** Remove spinner immediately and merge seamlessly when history
  syncs.

### First-send confirmation

Applies the same in-memory retry lifecycle across `Outside Projects`, existing
Projects, and pending new Projects (keeping the destination locked and chip
dismissed until settled). On definitive rejection, return to the New Chat
editor restoring submitted draft, attachments, destination, and any follow-up
edits, and show one Snackbar `8dp` above `Send to`:
`Couldn’t send. Your draft is kept.` or
`This Project is unavailable. Choose another destination.`.

### Queue and Stop

Show `Queue` (`24dp` icon + upper-end `Primary`/`OnPrimary` numeric `Badge`,
`99+` cap with exact TalkBack count) beside the `⋮` overflow (`4dp` gap) whenever
automation triggers are queued. Opens the shared adaptive Queue panel (fixed
height across edits, `schedule` icon, up to two-line summary, trailing `close`
skip button (`Skip this automation`) in one grouped card with inset dividers,
`No queued items` when empty). Skipping a trigger removes it
optimistically (`Couldn’t skip the automation.` on failure); `Stop` takes the
send position in the [composer](#input-layout) (`Couldn’t stop the task.` on
failure).

## Verification

- Verify regular vs. compact composer bounds, IME inset tracking, voice tap and
  hold-to-record circular reveal (including RTL and 60s cap), and quoted
  passages with multi-quote scrolling.
- Verify draft persistence, first-send handoff, system share into empty vs.
  non-empty drafts, reply forks, `Send to` chip exit/re-entry motion, and
  `/` / `@` suggestion popups and full-screen fallbacks.
- Verify paste/drop/camera/picker attachment staging, skip-failed confirmation,
  pending bubble retry/reconciliation, and Queue skip / Stop error recovery.
