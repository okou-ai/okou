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

- **Surface:** The shared mobile composer surface: a borderless `ComposerFill`
  surface, unchanged whether focused or not, with no shadow or elevation, even
  over the scrolling transcript. Reserve amber for `Send`. Use `OnSurface` text
  and the same `bodyLarge` with `16sp` type and `24sp` line height for prose,
  typed references and quote notes, even before the first reference is inserted.
  The single-line `What can I help with?` placeholder is `Placeholder`.
- **Capsule and open surface:** At one line the surface is a `48dp` capsule
  with `+` flush at its leading edge and the trailing action flush at its
  trailing edge. It opens while the editor has focus or the
  draft holds anything (text, a quote, attachments, a voice clip being
  recorded or converted): `28dp` corners, the text across the full width at
  least two lines tall and aligned to the top, `17dp` below the top and `62dp`
  above the bottom, where the toolbar row sits (at least `116dp` in all). Each
  toolbar target is centred on its corner's arc (`4dp` in from the side and
  bottom), and the open text starts on the `+` glyph's edge. It folds back to
  the capsule when the draft is empty and either the editor loses focus or the
  keyboard goes away. For You's direction editor focuses as it appears, so its
  surface opens too. Add to chat opened from the
  editor hands focus back when it closes, so the surface stays open under it
  instead of folding and reopening. The surface keeps the capsule while typing
  in a short window (`< 480dp`), or when less than `360dp` of the window shows
  above the keyboard. One `220ms` progress moves corners, height, text and
  toolbar together, and snaps with reduced motion; the editor keeps its focus
  and IME session throughout.
- **Rows above the card:** The quota banner, status banners, voice
  drafts and attachments sit above the card with an `8dp` gap, never inside
  it. Each arrives and leaves on the same animated slot progress.

| Area               | Specification                                                                                                                                                                                                                                                                                               |
| ------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Outer insets       | `24dp` sides to match the iOS composer page inset (`12dp` in a short window); `6dp` bottom on phone (`16dp` in two panes, `8dp` in a short window) above safe and IME insets.                                                                                                                               |
| Single & multiline | At one line the text region is at least `max(48dp, 1 line + 22dp)`, vertically centred, `8dp` after `+` and `4dp` before the trailing action. Open, it is at least two lines.                                                                                                                               |
| Height cap         | The editor grows to six lines, then scrolls; the text area is also capped at `30%` of pre-IME window height (`48–160dp` at default scale), measuring attachments separately.                                                                                                                                |
| Actions            | Leading `+` (`20dp` `OnSurface` glyph, `48dp` target, always kept in place and disabled when locked or unready), then the chosen model's mark while open. Trailing: the plain ink mic, then the primary action in a `48dp` circle. Both always show; `Send` is neutral grey while there is nothing to send. |

At large font sizes, count whole lines using the scaled body text and its
line-height ratio. When the caret reaches the end of a long draft, show
complete lines up to the top of the editor.

The primary action keeps one place and changes role in it: `Send` (amber
`PrimaryAction`, ink `arrow-up`), `Stop` while a run is active and the draft is
empty (`interrupt` fill, a square, then a spinner and `Stopping…` until the
stop is confirmed), or `Accept suggestion` (borderless neutral tonal fill). The
suggested follow-up is the empty composer's placeholder; accepting it puts the
prompt in the draft and holds the action for `300ms`, so the same tap cannot
also send it. Typing always brings `Send` back.

The model mark opens [model settings](#per-chat-settings). It carries a
warning badge when the chosen model can no longer answer. A window of
`>= 480dp` that keeps the capsule shows it there; a narrower one keeps a
`Model` row in Add to chat.

Send, stop, accept, record start, a changed model setting and an error each
play short platform touch feedback under the phone's own setting.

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
  Ignore late taps on the ordinary `Send` button as soon as recording or
  conversion starts. Choosing `To text` must never send the original audio.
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

- **Voice drafts:** One row above the card holds compact voice-clip pills
  (`FloatingControl` fill, no edge), each with play/pause, `To
text`, remove, and upload retry on the clip itself (up to
  `32` clips / `25 MiB` audio per message; pause send/draft sync
  with a limit notice if a restored rejection + new clips exceed the limit).
  Preserve full-length synced recordings and segment long recordings cleanly
  during transcription. If a refresh has replaced the text and the editor
  still shows the old selection, keep the audio and let the user retry
  `To text` after the editor catches up. If Android evicts a failed local
  recording, keep the row removable while disabling playback, `To text`,
  and retry.
- **Voice transitions:** The tray and the drafts follow the surface's `220ms`
  progress. Hold-to-record
  expands a clipped circle from the mic over `400ms` fast-out-slow-in
  (blending fill from `Primary` through `PrimaryContainer` to `Surface`),
  stopping and fading out over `150ms` on early release. Zero animation scale
  settles all states immediately.

## Quoted passages

When a draft includes one or more quoted passages (from assistant replies,
reviewed mail drafts, or
[eligible artifact previews](artifacts.md#text-selection-quoting-into-chat)),
stack a bounded scrollable quote region above the bottom action row (`+`,
optional compact attachment count, localized multi-quote count when `>= 2`
quotes exist, and `Send`), keeping the shared composer card frame.

- Each quote header has a `2dp` RTL-aware `OnSurfaceVariant` start border, `12dp`
  start padding, optional single-line `labelSmall` source label (mail or
  artifact), two-line ellipsized `bodyMedium` `OnSurfaceVariant` excerpt, and
  an independent `48dp` remove (`×`) button.
- Place a dedicated note editor (`Ask or comment on this quote`) directly below
  each quote, showing interstitial text editors around quotes when non-empty or
  focused. Keep a newly emptied editor visible while its `+` menu is open and
  until focus returns.
- Cap the quote scroll area at `280dp` (`140dp` in short/compact IME windows)
  clamped above the `48dp` bottom row so `+`, count, and `Send` stay visible.
- Adding a quote focuses and scrolls its note into view; removing a quote
  merges adjacent text gaps (preserving inline mention offsets) and returns to
  the single editor when the last quote is removed. Quote-only drafts are
  sendable. Mentions, workflows, skills, templates, attachments and dictation
  target the active editor.

## Draft persistence

Existing chats store individual drafts (text, inline mentions, quotes,
attachments). Home New Chat and Project New Chat share one workspace new-chat
draft (entry point chooses default destination, reopening restores chosen
destination). Retain input, selection, scroll, and keyboard across resize,
Back, and returns.

- **Visualization choices** stay on this Android device with the local draft.
  Keep them through chat switches, reopen and changes to the shared draft from
  another device. Fork choices last only while the fork editor is open.
  Changing or clearing a choice never writes a shared draft.
- **First-send handoff:** When the first message establishes a chat, move any
  follow-up text, visualization choices, recording, or file/camera pick into
  that chat unless it already has a draft or the user started editing from
  another New Chat entry. Leave independent workspace content in New Chat.
  On creation failure, keep follow-up edits with the restored draft.
- **Indicators & sync:** Hide the submitted draft marker immediately on Send,
  including when returning to the list before it refreshes. Pending and queued
  messages do not count as drafts. Show new input immediately, including
  text and quotes added while local drafts load. If sending is rejected,
  show the saved draft marker in both single- and two-pane layouts
  and in the Status and Chats widget. Selecting a chat does not change its
  marker. A local edit shows the marker, deliberately clearing the draft
  hides it, and an unchanged editor follows the latest confirmed draft or
  list result. A send only hides the draft it submitted. Persist locally and sync
  text, inline references, editable quotes, uploaded files, and voice clips
  silently with bounded retry. Pause sync and leave the server draft untouched
  if Android cannot edit any part of it, including unknown attachment details
  or malformed references in the body or quote notes. A saved message with
  nonempty parts keeps its marker even when the editor cannot restore it,
  such as a computer with an invalid Chrome profile in the body or a quote note.
  This also applies when it replaces a message still being sent. An empty list
  of parts in a saved message is invalid. Each uploaded file needs an ID, filename and
  content type. File parts and attachment rows must agree on these fields
  and the number of copies. Each copy remains independently removable.
  A For You suggestion can keep a forwarded chat with its run, but the same
  checks apply to text, references and quotes. Leave the draft and card
  untouched if a quote range is invalid or only one of the range and event
  ID is present. Reject invalid source links and malformed MCP client details
  in either message, even when keeping the source as additional context.
- **Foreground reconnect:** Silently refresh the open chat or shared New Chat
  draft once its context is ready. Show remote changes in an untouched editor
  and preserve newer local input and pending saves. Skip For You and fork
  editors. A reconnect alone does not refresh inactive drafts.

### References from another device

Restore references in place in the message and in each quote note. Use the
same [icon and type](../../../mobile/design/shared/foundations.md#inline-references) as in the sent
message, including separate file and folder labels. Follow the type with
artifacts and templates by their saved title, workspace files and folders as
`@path`, and skills as `/name`. Use the [inline mention](#at-sign-mention-suggestions)
highlight, selection and deletion behavior. A bound skill does not open workflow
suggestions. A `/` or `@` query immediately before a reference stops at the
reference. Choosing a suggestion inserts a space before the reference and
leaves the caret there, even if the saved title starts with a space.
When inserting a workflow command or follow-up, only matching
plain text counts as already inserted. Spaces in a reference title do not
separate a command from that reference. Keep any same-label reference intact.
Typing the same label as ordinary text does not select a resource. If a
refresh binds that text to a reference without changing the underlying text,
keep focus in the current editor and snap the caret or selection to the
reference boundaries. Keep pending keystrokes on the refreshed bindings
when the text is unchanged. If a refresh replaces the text before an edit
is committed, show the replacement and discard edits to the previous text.
This also applies inside a quote note and between quotes when the quoted
passages and their order stay the same. If a refreshed reference replaces
a pending `/` or `@` query, dismiss its popup
or full-screen picker and return focus to the editor. Workflows, mentions and dictation stay with the editor where
they started. If a refresh rebuilds the quote editors, dismiss the picker
and never apply a pending selection or transcript to a different note.

Keep each reference tied to its original item, including the skill's scope and
the template's settings, through edits around it, reopening and failed sends.
When editing on two devices, typing beside a reference must not bring back
a reference or attachment removed on the other device. Edits within a quote
note stay in that note. Removing the quote also removes its note, even if
another device was editing the note.
Opening a draft does not request access to those items. As on Web, omit retired
video and avatar selections from editable drafts while keeping the surrounding
content and sent history intact. This also applies to quote notes when a For You
suggestion adds context to an existing chat. If two references with the same
label surround a quote, deleting or replacing one keeps the other on its
original side of the quote.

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

Opens the [shared adaptive
panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) titled
`Fork chat` over the source conversation (`git-branch` + `Forked from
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
(`folder`), or `Send to <Pending name>` (`folder-plus`) with trailing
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
chat`: an `88dp` `Camera` tile when a camera exists,
a card with `All photos` and `Choose Files`, and, while the draft holds
anything, `Clear draft` in a card of its own. The app asks for no photo
permission, so the strip shows no recent photos; `All photos` opens the system
picker. Workflows are reached by typing `/`.
[`Templates`](#templates) and [`Visualization`](#visualization) follow as value
rows, with the `grid_view` and `bar_chart` glyphs in the icon slot of the rows
around them. For You omits both.

`Model` appears here only in a window too narrow and too short for the
composer's own model mark. Its pages, `Templates` and `Visualization` stay in the same
panel using
[compact horizontal transitions](../../../mobile/design/shared/motion.md#adaptive-panel-transitions)
(Back steps one level; drag/scrim dismisses directly and restores draft,
captured cursor, and keyboard or `+` focus). Route active conversation
Snackbars over the open panel without shifting content.

### Templates

In New Message, replies and forks, `Templates` opens a searchable
grouped list. Load built-in and accessible workspace templates on entry. Show the
template name, kind and source. Include the owner when available for workspace
items. Offer posters, technical images and product materials only when
the workspace enables the additional image categories. Ordinary illustration
styles and other confirmed choices are usable immediately. If the switch
is off or its read fails, keep the extra categories hidden. Wait to show an
empty result or give up a saved position while another source or the switch
can still add templates. Restore a visible match as soon as it arrives.
Keep the other source usable if one fails. At the top
of the list, show workspace results as they arrive. After scrolling, keep the
visible template and its offset through a reload. A new search or scrolling
by touch, keyboard, or accessibility action takes precedence.
Keep the query and the first visible row while
configuring a template. After rotation, Back returns to that row even if
the catalogs are still loading or new rows arrive above it. Rotation also
preserves the settings and original editor selection.
Use `Search templates`,
`No templates available` and `No matching templates` for search and empty states.

For a built-in presentation, use the same single-choice groups as Visualization.
Choose `HTML` or `PPTX` under `Output format`
and, where available, a `Color theme`. Start with HTML and the template’s
own theme. Tap `Insert template` to apply. Other templates insert on tap.
Back, dismissal or an unavailable selection leaves the message intact.
When opened from an empty, unfocused capsule, dismissing the picker keeps
the capsule folded and the keyboard hidden.

Insert at the caret or replace the selected range in the original editor.
Close the picker after the editor accepts the insertion. If the original
position is no longer valid, keep the query and settings open and show
`Couldn’t insert here. Choose a new position in the draft.` in the sheet
Snackbar. Never apply the old selection to changed text or bindings. If the
editor itself disappears, dismiss the picker without editing another block.
Keep the title and settings together even when two titles are identical.
In the editor and sent bubble, move the icon, type and full title together
to a fresh line when they fit there, even for titles with spaces. Let longer
titles wrap at word boundaries when possible.
Typing the same name creates ordinary text. Changing a template leaves
[Visualization](#visualization) and the rest of the draft intact. A template
alone enables Send. Choosing one never sends, starts generation or grants access.

### Visualization

In new chats, replies and forks, open `Visualization` (`bar_chart`) for the
current message: two grouped lists with trailing checks, as the model page marks
its own, in one scrolling page. Under `Output format`, choose one of `No preference`,
`Presentation`, `Website`, `Spreadsheet` and `Report`. Under `Chart types`, check
any combination. Apply each change to this draft immediately. `Clear selections`,
its label on the rows' text edge, removes both choices. Opening, choosing or leaving never submits the message.

Show the selected format and charts in selection order above the composer, on a
flat `ComposerFill` row: a single-line `labelLarge` action with `bar_chart` and
a separate `close` action.
Ellipsize overflow while announcing all choices. Tap the summary to edit and
return directly to the composer. When the row would crowd the editor above the
keyboard, keep the summary in Chat options and announce it on `+`.

A preference alone cannot enable Send. Only submission attaches the current
choices to a message. Free the editor immediately and keep the saved choice
until acceptance. Reopen it if the app exits before confirmation. Retry sends
the same message. If the user picks or clears a preference in the meantime,
keep that change even if the next selection matches the submitted one.

### Per-chat settings

`Model settings` has two pages. The first is one card of value rows:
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
only that change with one panel or conversation Snackbar. Use
`Couldn’t save the model change for this chat.` for a known failure and
`Couldn’t confirm the model change for this chat.` for an unknown outcome.
When consecutive failures share one Snackbar, an unresolved write takes
precedence over a known rejection.

## Slash workflow suggestions

Use the same authorized skill list as Web. Look up the confirmed Project
by ID even if its cached row lacks connection or folder details.
The server returns one skill per case-insensitive name. A workspace skill
overrides a personal skill with the same name. Keep workflows separate.
Use the selected active Project for New Chat. For replies, use the chat’s
current Project, including one in the archive.

Use the [ten-minute catalog memory cache](../../../mobile/design/shared/state-and-feedback.md#catalog-memory-cache)
for the skill list, scoped to the signed-in workspace, Project and connected
folder. Show confirmed results (including an empty list) on entry and refresh
silently. Filter locally. Refresh open lists on skill changes and reconnect.
A skill change also invalidates closed lists because personal skills can be
shared across Projects. A denied or unavailable Project loses its skill rows
and cache immediately. Keep workflows available. Show `Loading skills` only
for a known connection. After a 404, show only workflows until the next
query or reopen. Keep the type labels on visible rows so their tap targets
do not shrink. For other failures, keep any still-authorized choices and show
`Couldn’t load skills` in the picker, since a Snackbar would dismiss the
popup. Report a failed background refresh in the popup header so the rows
stay in place.

Both the popup and full-screen picker keep the displayed labels, hints,
grouping and order for the current query. Background updates populate the
cache. Apply new matches and ranking when the user commits a changed query
(including deleting text) or reopens the picker. Scrolling, highlighting and
uncommitted IME edits do not adopt new matches. If a source has no snapshot
yet, show its first results for committed input even if the keyboard marks
the same word again without editing it. Append them after
any matches already shown. Reserve the popup height as soon as a mixed
search shows a result, even when both lists came from cache. Removing
later rows, reporting a failure or recovering a source must not move the
first result. Keep the highlighted choice and reading position.
Never keep a revoked or removed
target. A skill changing path or scope loses its old row immediately.
Recheck its exact binding before insertion. Changing workspace, Project,
editor or visit starts a new presentation. Keep `+` actions separate.

Use the same popup and short-window search for all slash results. When a
workflow and both skill scopes share `/review`, offer the workflow and the
workspace skill. Show the slash name in `bodyLarge` above `Workflow`,
`Personal skill` or `Workspace skill` in `bodySmall`. Let names wrap. Match
skill descriptions after name matches. Show the optional argument hint and
description on one secondary line with end ellipsis. Keep these hints out of
the draft and the sent message. Group each action, type and detail in a
single accessibility stop.

On tap or keyboard selection, recheck the live target and query. A skill
replaces only that slash token in the body, a gap or a quote note. Bind its
workspace, name, scope and path with the [shared inline style](../../../mobile/design/shared/foundations.md#inline-references).
Keep the destination, surrounding content and editor focus. Workflow selection
inserts plain text. Opening, selecting and reading never send, run or grant
access. A typed or pasted command remains text. Keep a saved binding even
when a later project list hides it behind a different skill of the same name.

Trigger on a single caret inside an ASCII `/` token at start of text or after
whitespace (ignoring full-width `／`, URLs/paths, or selections). Rank exact →
prefix → contiguous → fuzzy (`>= 3` chars) matches case-insensitively with
recent use tie-breaking (bare `/` shows up to 3 recent uses, then remaining
workflows, with private commands taking precedence over shared ones). Retire
a suggestion as soon as its command is renamed, removed or assigned to another
ID, including during IME composition. Clear the list
on access loss. Recheck the name and ID on tap or Enter before
inserting text. After an accepted send, record only complete, valid command
tokens in the user's text and quote notes. Ignore quoted passages and bound
references, including a skill with the same name as a workflow. A path such
as `/tmp/build.log` must never trigger a lookup.

- **Popup presentation:** Floating suggestion panel (a title of
  `Search workflows` or `Workflows`, extended to `Search workflows and skills`
  or `Workflows and skills` for connected projects, with a `Dismiss suggestions` close button,
  `FloatingControl` fill with no edge, `20dp` card corners, flat with no
  shadow, max `264dp` high, `8dp` above composer / below app bar,
  [150ms popup motion](../../../mobile/design/shared/motion.md#in-place-transitions)) with `>= 48dp`
  rows. Workflow rows have a `bodyLarge` title and monospaced `labelMedium`
  command with SemiBold matches. Show the type in a mixed list and the
  available description in `bodySmall`. Status copy: `Loading workflows`, `No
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
composer neither sends a message nor grants access.

With Chrome profiles enabled, open `+` in the body, a gap or a quote note
containing a computer. Each `Chrome profiles` row uses the `computer` glyph
and identifies one computer in reading order. Number repeated occurrences.
Opening that row requests
compatible profiles from that computer under existing Computer Control.
Keep ordinary mentions usable without connecting.

In the [adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs),
show the computer name and a grouped list of checkboxes. Identify same-name
profiles by their IDs. Keep saved choices checked, including those no longer
offered. Mark these unavailable and allow explicit removal. Apply updates
only that occurrence and returns to the editor. Back discards pending choices.
If the computer or access is unavailable, explain how to retry and preserve
the draft. Never apply choices to a changed draft.

Show saved profile names after the computer name, separated by middle dots,
using the same inline type and size. Keep the computer and its profiles one
selection and deletion unit. Reopening the draft on another device, editing
surrounding text and retrying a failed send preserve all choices without
connecting to the computer.

Trigger on a single caret inside an ASCII `@` token at the start or after
whitespace (ignoring emails and full-width `＠`). Show either `@` or `/`
suggestions in the shared popup, using the full-screen picker when tight.
Show a `20dp` symbol, localized type and up to two lines of `bodyLarge` for
titles. Include the source chat title when available for an artifact.
Announce each result as one action.

For a Project, title the popup and sheet `Mention an item`. When the
Project has a connected folder, append up to eight file and folder
matches in the computer’s search order. Use the current chat’s Project or
the selected `Send to` destination. Show the localized type, a `20dp` file
or open-folder icon and the complete relative path in `bodyLarge`, wrapping
across lines as needed. Announce the type and path together once.

Keep local suggestions available during search. Show `Searching…` while
checking the Project connection or waiting for the keyboard to commit a
changed query. Send only committed queries to the computer. Report file
search progress, no matches or an unavailable search after the Project
check. A Project without a connected folder keeps the other candidates.

Keep path results when the keyboard marks an already committed word without
changing the query. Changing the query, editor, Project or connection
retires earlier paths. Dismissing the panel or losing access keeps the
draft, selection and editor focus. Choosing a
path replaces the current token in the message, a gap or a quote note.
It never uploads, grants access or sends. `+` → `Files` still picks phone
attachments.

- Rank prefixes before substrings. Within each tier keep Projects, chats,
  computers and artifacts in that order. Loaded Projects and visible titled
  chats share six places, reserving three per type and filling unused places.
  Add up to three computers and three artifacts.
- Offer linked computers the member can see, including shared and offline
  computers. As in [computer detail](computers.md#new-chat-and-system-usage),
  exclude phone entries and devices without a connection.
  Offer the member’s whole artifacts from visible chats in the
  current Project. New Message uses the selected Project. Outside Projects or
  before a Project has a chat, omit artifacts. Quoting selected text from an
  artifact remains a separate action.
- Load each directory on demand. Keep other matches usable while loading or
  if a directory is unavailable. Search larger artifact lists after a pause
  in typing. When a search requires the server, clearing it loads the
  current list again so an earlier result cannot replace a newer one.
  Clear obsolete results on access, workspace or destination changes.
  Arrow keys highlight a result. Enter or a tap inserts that exact
  item at the active query, preserving focus and surrounding text. Choosing
  a result never sends a message, runs a command or grants access.

Keep the bound `@Title` token in the draft, or the title alone for an
artifact. Show the shared
[inline reference](../../../mobile/design/shared/foundations.md#inline-references) in its place,
including in text between quotes and notes below them. Use the same
[symbols and types as the sent message](conversation.md#structured-feedback-and-inline-references).
Match the bubble’s filled reference and foreground colors in each editor. Keep the
selection and caret visible as text scrolls or wraps. Typing or pasting the
same text leaves it unbound. Copy and cut preserve the
editable text without the display prefix.
Arrow keys cross the token in one press, taps snap to boundaries, Backspace at
end deletes the whole reference, partial IME edits convert safely to plain
text, and reference-only messages are sendable.
Tapping a reference or URL in an editor places the caret. Open it from the
[sent message or note](conversation.md#structured-feedback-and-inline-references)
when the destination is available.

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
  gaps, borderless `FloatingControl` fill, `14dp` control corners. Every kind is
  one `240sp` wide chip: a `40dp`
  thumbnail or `file` icon, the name, one status line, and a `circle-x` remove
  button. A scrim and spinner cover the thumbnail while it uploads; a failure
  shows its reason with `Try again` or `Choose file again`. Uploaded
  animated image draft cards (GIF, Animated WebP, Animated HEIF, and other
  OS-supported animated formats) place the compact `GIF` badge `6dp` from
  bottom-start (hidden while the bottom upload/error status overlay is shown).
  Sent messages place attachments end-aligned above the text bubble, outside
  it and without a fill, `8dp` apart (up to `85%`
  width, `4:3` single image `<= 180dp` tall, 2-column grid
  `<= 160dp` each for multiple images with `8dp` bottom-start `GIF` badges and
  merged `Animated image` TalkBack state descriptions on animated images,
  followed by files). Use the [sent attachment rules](conversation.md#sent-attachments)
  from the first pending bubble through delivery and reopening. For a
  structured send, show only files included in its message. Resolve local
  bytes by the displayed file ID.
- **Limits & failures:** `512 MiB` per file. Temporary upload errors show
  `Waiting to upload` during bounded retry; exhaustion shows inline `Error`
  `Upload failed · Retry` (or `Choose file again` if unreadable). Disable
  `Send` while uploading or when only failed attachments exist; sending with
  other valid content plus failed attachments opens confirmation
  `Skip attachments that didn’t upload?` (listing filenames and numbered voice
  messages; `Return to editing` vs. `Continue sending`). Returning to editing
  keeps the draft and failed attachments. Only the current confirmation can
  authorize sending without them.

## Send and queue

Only the active editor can start a send. This includes retrying a rejected
message and choosing `Retry` or `Continue` on a failed reply. Chat management,
project dialogs, conversation card reviews, authorization panels, Credit usage and Bad response
block Send and manual retry as soon as they open and until dismissal. Inline
or background authorization leaves the editor available. Opening Add to chat,
the project picker, Model or Visualization immediately blocks Send and manual
retry. This includes opening Model from a failed reply and editing a
visualization from its summary. A tap or confirmation from a covered, departing
or replaced editor cannot send the draft now on screen. Changing the selected project
keeps the draft but cancels pending taps, attachment
confirmations and automatic sending of a voice clip. The clip stays in the
draft. This also applies when a deleted project’s draft returns to the
workspace. Opening a draft attachment preview immediately blocks sending
and retrying, including when a reply fork shows the preview in a dialog.
Launching the camera, photo picker or file picker also blocks these actions
until it returns, including when launched directly from a message card.
Returning to a draft keeps its unsent content. Leaving after submission lets
that send finish for its original destination.

On `Send`, freeze target, body, and attachments into a pending end-aligned user
bubble with a `14dp` `OnSurfaceVariant` circular spinner (`Sending…`, static arc at
reduced motion) in a `16dp` outer-start slot (`8dp` gap, on the bubble's
first line) while keeping the
composer editable. Reconcile unknown outcomes with
[shared ongoing backoff](../../../mobile/design/shared/state-and-feedback.md#automatic-retries)
in process memory using original deduplication IDs until accepted, definitively
rejected, access-lost, or process exit.

- **Existing chat rejection:** Replace the spinner with a `14dp` `Error`
  `circle-alert` icon (`Not sent`), exposing a `48 × 48dp` `Retry this same message`
  target while safely replayable in memory. Only the active conversation can
  start a manual retry. Resume syncing follow-up edits, including deletion of
  the last reference during a retry. If the app exits before confirmation,
  reopen the saved draft.
- **Draft ownership:** Sending frees the editor immediately. Clear the saved
  draft only after acceptance and only if it belonged to that send. A quick
  reply sent before the first draft loads leaves that unseen draft intact.
  Retrying a rejected message can clear the same saved version after reopening
  it. Keep any local edits and any newer draft from another device, even when
  its text matches the original. For drafts without version information,
  compare the full message, including reference identities and attachments.
  If saving the next draft replaces a sent message's draft, keep that
  replacement until its own send succeeds or the user changes it.
  If the save response is lost, check which draft is on the server before
  retrying or clearing it. If a late save response indicates that another
  device already sent the draft, preserve that device's next draft through
  acceptance or retry. While its contents reload, show the new draft as soon
  as the chat list confirms it.
  If a newer refresh is pending, check it before clearing or saving.
  When sending a draft prepared by For You, a refresh of that draft still
  allows clearing it after acceptance or saving follow-up edits after
  rejection. Leave a replacement with hidden context untouched.
  If clearing a sent draft fails, adding a For You suggestion must preserve
  any newer draft. When the saved version matches the sent draft, exclude
  the sent content and its hidden context.
  This applies whether or not the user reopens the chat first.
  A failed or unfinished attachment on the next message delays saving that
  message while the previous signed draft can still be cleared.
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
height across edits, `clock` icon, up to two-line summary, trailing `x`
skip button (`Skip this automation`) in one grouped card with inset dividers,
`No queued items` when empty). While Queue is open, show the conversation
Snackbar in the panel. Opening or closing Queue preserves the current message
and its remaining time. While the panel covers the conversation, ignore late
Send and Retry taps and keep the draft for the user's return. Skipping a
trigger removes it optimistically (`Couldn’t skip the automation.` on failure).
`Stop` takes the send position in the [composer](#input-layout)
(`Couldn’t stop the task.` on failure).

## Verification

- Search connected and disconnected Projects. Check keyboard suggestions
  on committed words and edits before IME commit. Change destination and note
  while waiting. Check equal filenames in different folders, long paths,
  keyboard selection, a folder alone and cross-device edits before retry.
- Pick same-name computers and artifacts in New Chat, a reply, a quote note
  and between quotes. Check keyboard selection and compact search, an empty
  result, a delayed result after changing Projects, revoked access, and
  a replacement with the same title. Verify the chosen identity on reopen,
  remote refresh, rejection and retry.
- Check two occurrences of the same computer and two profiles with identical
  names. Verify labels in narrow windows and large text. Revoke access while
  loading, close the panel, and verify that a late reply cannot change the draft.

- Select, cancel and replace same-name templates in text and quote notes.
  Check that settings survive reopening and retry, and that a missing choice
  or a changed note leaves the remaining draft intact. Change a binding without
  changing its title during configuration and verify the message and settings.
  Delay the image switch through search and recreation. Check the restored
  row, ordinary choices, and the empty result when the switch stays off.
  Recreate the settings page after scrolling, then go Back before the
  catalog finishes loading. Check the first row again after both reads.
  Scroll with an accessibility action during a reload and check that late
  results preserve the new position.

- Switch between a conversation and a For You direction with unsent text.
  Verify each draft on return, including after covering the editor, and
  confirm that only a fresh Send from the active editor submits it.
- Open Add to chat just before tapping `Continue` on a failed reply or retrying
  a rejected message. Verify that neither sends until you dismiss the panel
  and tap again. Reverse the order and verify that the continuation finishes
  while the unsent draft stays in the editor.

- With both skill scopes and a workflow named `/review`, check that the
  workflow and workspace skill remain separately selectable. Check a
  personal skill without an override and a saved personal reference after
  an override. Exercise touch, keyboard, the short-window picker, Back,
  project and editor changes during a read, access loss and failed-send retry.
  Delay each source in turn and check that the first hit stays under the
  finger. Reopen with cached skills and verify that changed hints, additions
  and ranking wait for a new query while withdrawn bindings disappear.

- Check chart-only, multiple charts, edit, clear, switching and reopen.
  Verify no shared draft write for choices alone and no choices in body
  saves, including during a late read or write. Check accepted and rejected
  sends, exit before confirmation, repeated picks, explicit clear and retry.
  Verify keyboard return and reachable Send at 200%.

- Check that a local upload stays visible through delivery and that an
  annotated message only shows the marked copy, including after a retry.

- Check short and wrapped references with the keyboard open, at narrow widths
  and with large fonts. Check the fill and selection after theme changes.
  Verify scrolling, caret and selection, composition,
  copy, whole-reference deletion and reachable Send in each editor.
- Verify regular vs. compact composer bounds, IME inset tracking, voice tap and
  hold-to-record circular reveal (including RTL and 60s cap), and quoted
  passages with multi-quote scrolling.
- Verify draft persistence, first-send handoff, system share into empty vs.
  non-empty drafts, reply forks, `Send to` chip exit/re-entry motion, and
  `/` / `@` suggestion popups and full-screen fallbacks.
- Resume a mixed draft from another device in New Chat and existing chats.
  Include names and paths at the length limit with emoji in the message
  and a quote note. Type beside them and verify that the caret lands after
  the inserted text and each reference keeps its original target on send.
  Bind text in the focused note to a same-label skill on the other device,
  then continue typing without refocusing or breaking the reference. Repeat
  with the full-screen picker open in a short window, including an `@` path.
  Complete a slash command directly before an artifact and continue typing
  without changing the artifact. Switch the skill behind a label while
  typing next to it and check that both the new skill and the typed text
  survive. Edit around same-title references, remove one in a quote note,
  and verify the remaining selections after concurrent attachment removal,
  reopening, and sending a reference alone.
- Add a For You suggestion with hidden context to a draft with retired video
  templates before a quote and between two references in its note. Verify that
  saving and sending keep the quote and both references without the retired
  templates or extra blank lines. Repeat with matching labels on both sides
  of the quote. Delete either one and check the order after reopening.
- Verify paste/drop/camera/picker attachment staging, skip-failed confirmation,
  pending bubble retry/reconciliation, and Queue skip / Stop error recovery.
