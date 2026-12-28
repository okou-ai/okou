# Composer, drafts, and delivery

## Input layout

Show an editable composer on the first frame of new and existing chats while
history loads, applying
[cold-start readiness](workspace.md#cold-start-entry-and-readiness) to `+` and
`Send`. Center the shared composer in its pane up to readable width (`760dp` on
Android, `760pt` on iOS) before side insets, matching horizontal frame bounds
and base appearance across new chats, existing chats,
[reply forks](#reply-forks), and
[For You](for-you.md#directions-and-send-outcomes) at equivalent pre-IME window
and pane widths.

- **Capsule and open surface:** At one line, the composer is a single-line
  capsule (`48dp` tall on Android, `44pt` on iOS) with `+` (`Add attachments
  and tools`) flush at its leading edge and the trailing controls flush at its
  trailing edge. The single-line `What can I help with?` placeholder uses
  `Placeholder` (`gray-600`). It opens while the editor has focus (or retains
  its open state for suggestions, sheets, or For You direction editing) or while
  the draft holds text or a quoted passage: `28`-unit corners, full-width text
  at least two lines tall aligned to the top (`17` below the top and `62` above
  the bottom, `>= 116` total height), growing from 2 to 6 lines before scrolling
  vertically, with concentric toolbar targets along the bottom row. Attachments
  sit above the composer without opening an empty surface, and voice recording
  or conversion keeps the compact capsule tray unless existing text/content
  already keeps it open. One `220ms` progress moves corners, height, text, and
  toolbar together (snapping under reduced motion) while keeping editor focus
  and IME session intact. It folds back to the capsule when the draft has no
  text or quotes and the editor loses focus or the keyboard dismisses.
- **Outer insets & rows above the composer:** Use `24`-unit horizontal page
  insets on standard screens. Status banners, quota notices, voice drafts, and
  attachment chips sit above the composer frame with an `8`-unit gap, never
  inside the text box. Reserve amber (`PrimaryAction`) for `Send` (plus
  Android's built-in Okou model mark in the toolbar per
  [Foundations](../shared/foundations.md#theme-and-color)).
- **Touch feedback:** Send, stop, suggestion accept, record start, model
  changes, and errors play short platform haptic feedback respecting system
  settings.

### Platform differences (Input layout)

- **Android:**
  - **Surface & typography:** Uses a borderless opaque `ComposerFill` surface,
    unchanged whether focused or not, with no shadow or elevation even over the
    scrolling transcript. Uses `OnSurface` `bodyLarge` (`16sp` type, `24sp`
    line height) for prose, typed references, and quote notes even before the
    first reference is inserted. Each toolbar target is centered on its corner's
    arc (`4dp` in from the side and bottom), and open text starts on the `+`
    glyph's edge. For You's direction editor focuses as it appears so its
    surface opens too; Add to chat opened from the editor hands focus back when
    it closes so the surface stays open underneath. Keeps the capsule while
    typing in a short window (`< 480dp`) or when less than `360dp` shows above
    the keyboard.

    | Area               | Specification                                                                                                                                                                                                                                                                                               |
    | ------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | Outer insets       | `24dp` sides (`12dp` in a short window); `6dp` bottom on phone (`16dp` in two panes, `8dp` in a short window) above safe and IME insets.                                                                                                                                                                    |
    | Single & multiline | At one line the text region is at least `max(48dp, 1 line + 22dp)`, vertically centered, `8dp` after `+` and `4dp` before the trailing action. Open, it is at least two lines.                                                                                                                              |
    | Height cap         | The editor grows to six lines, then scrolls; the text area is also capped at `30%` of pre-IME window height (`48–160dp` at default scale), measuring attachments separately. At large font sizes, count whole lines using scaled body text and line-height ratio; keep complete lines visible at caret end. |
    | Actions            | Leading `+` (`20dp` `OnSurface` glyph, `48dp` target, always kept in place and disabled when locked or unready). Trailing: the chosen model's mark while open (or in the capsule on short windows `>= 480dp`), plain ink mic (`Record voice`), then the primary action in a `48dp` circle (`Send` is neutral grey while empty). |

  - **Primary action & recommended follow-up:** The primary trailing action
    keeps one slot and changes role: `Send` (amber `PrimaryAction`, ink
    `arrow-up`), `Stop` while a run is active and the draft is empty
    (`Interrupt` fill, a
    square, then a spinner and `Stopping…` until confirmed), or `Accept
    suggestion` (borderless neutral tonal fill). The suggested follow-up
    appears as the empty composer's placeholder; accepting inserts it into the
    draft and holds the action for `300ms` so the same tap cannot also send it.
    Typing restores `Send`.
  - **Model control placement:** Sits at the trailing side ahead of mic and the
    primary action while open (also shown in the capsule on short windows
    `>= 480dp`; narrower short windows place a `Model` row inside `Add to
    chat`), carrying a warning badge when the chosen model can no longer answer.
- **iOS:**
  - **Liquid Glass surface & toolbar order:** Uses a Liquid Glass capsule
    (`44pt` compact) and open card (`28pt` radius) with no `< 480pt` compact
    collapse. Leading `+` (mirroring a warning dot when connector settings need
    confirmation); trailing group shows the model mark (in the open composer
    only, mapped to its vendor brand mark with a `circle-alert` badge when
    unavailable), then `mic` (`Voice input`), then the solid-fill `Send` /
    `Stop` circle.
  - **Recommended follow-up:** Never repurposes the `Send`/`Stop` button. Shows
    the suggestion in placeholder grey inside the empty editor with an inline
    trailing `Use` chip (`Use this suggestion`). Tapping `Use`, or pressing
    `Space` or `Tab`, inserts the suggestion as editable draft text; tapping
    the suggestion text itself focuses the editor without inserting it.
  - **Keyboard submit & AI sharing consent:** In chat, hardware Return sends
    through the same checks as the toolbar `Send` button. It never activates
    `Stop`. The input method and open `@` or `/` menus keep priority for
    confirmation. Shift-Return and the onscreen Return key insert a newline.
    Before sending user content, voice, or share requests to third-party AI
    services, the app checks the account's one-time `Share with AI services`
    consent (configurable in [Settings](settings.md#settings-layout)).

## Short windows and keyboard

- **Android:** Chooses ordinary vs. compact composer from pre-IME window height
  (`< 480dp` is compact): in compact height, uses `12dp` sides and `8dp`
  bottom, keeps one visible text line (`max(48dp, scaled 24sp + 16dp)`), and
  replaces the inline attachment strip with a `48 × 48dp` attachment-count
  button (`16dp` `paperclip`, `bodySmall` count, `2dp` gap, `12dp` corners,
  `Error` tint on upload issues) opening the attachment sheet (showing the
  shared `40dp`-thumbnail draft attachment chips, any voice drafts, and `Done`).
  - Follows the union of keyboard and navigation insets with platform IME
    motion while keeping horizontal bounds and height cap fixed (reserving New
    Chat's `Send to` touch area below the app bar).
  - When attachment rows would leave fewer than two lines of text, falls back
    to the compact attachment-count button and keeps the attachment sheet open
    across IME changes.
  - For You applies a dedicated
    [low-space exception](for-you.md#low-space-above-the-keyboard) when space
    above the IME drops below `144dp`.
- **iOS:** Does not collapse into a `< 480pt` compact composer mode; tracks
  keyboard height natively via keyboard-avoidance insets and keeps the full
  toolbar and horizontal attachment strip visible above the open card.

## Voice input

With voice-only recording enabled, the recording tray keeps
`Discard recording`, the live waveform and `Send recording`. Hide transcription
for both new and restored recordings. Keep the mic out of For You directions,
which only accept text. On Android, remove the `To text` slide target and chip
action. Releasing outside `Send` still saves the draft. When a tap recording
cannot be sent, replace the send arrow with an `audio-lines` icon button
labelled `Save draft` for accessibility. Both actions use the same filled
circle and show only the icon.

With the switch off (default), the mic stays beside `Send` across Home New Chat, Project New Chat,
conversation replies, reply forks, and For You so a draft with text can still
take a recording. Request microphone permission only after an explicit tap or
hold, linking to system app settings if denied.

- **Tap to record (shared tray):** Replaces the toolbar row with one recording
  tray inside the composer without changing keyboard visibility:
  `Discard recording` (`x`), a `28`-unit tall live waveform scrolling new
  levels from the trailing edge, amber `Send recording` (`arrow-up`), and
  `Transcribe recording` (`check`, inserting an editable transcript without
  sending the audio). While transcribing or uploading, the tray reports
  `Preparing text…` or `Uploading recording…`. Ignore late taps on the ordinary
  `Send` button once recording or conversion starts. Choosing transcription
  must never send the original audio.
- **Voice draft chips:** Compact voice-clip pills sit above the composer card
  (`136 × 44` compact pill with `7` waveform bars, play/pause, and remove;
  Android also exposes per-chip transcription and upload retry). No speech,
  quota/transcription failure, or edit race keeps the recording and current
  editor text intact.

### Platform differences (Voice input)

- **Android:**
  - **Accessible label & `60s` cap:** Mic button is labeled `Record voice`.
    Capture is foreground-only and capped at `60s` with a tabular `08 / 60 s`
    timer (reserved width) that turns `Error` in the final 10 seconds. Granting
    permission requires a fresh hold for hold-to-record.
  - **Hold to record (Android-only):** Expands a full-window circular recording
    surface from the mic button's screen position over `400ms`
    fast-out-slow-in (blending fill from `PrimaryAction` through
    `PrimaryContainer` to `Surface`; stopping and fading out over `150ms` on
    early release;
    instant at reduced motion), dismissing the keyboard without shifting the
    mic or slide targets (RTL-mirrored). Places two large circular slide
    targets within thumb sweep—`To text` and `Send` (repositioning inward/below
    in high or short-landscape positions while keeping hit areas matched to
    visible circles, highlighting with haptics on crossing, showing the active
    release hint away from the finger, with no lock/cancel bubble). For You
    supports dictation only (`Release to transcribe`, no slide targets,
    temporary audio never attached).

    | Release / stop event                                 | Result                                                                                                                                       |
    | ---------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
    | Release over `Send`                                  | Privately upload the clip and send once while this unchanged composer remains active (upload failure cancels auto-send; never auto-resumes). |
    | Release over `To text`                               | Restore editor focus and keyboard; dictate into the original selection and place caret after transcript without sending.                     |
    | Other release, stop, Back, interruption, or `60s`    | Keep as a voice draft (`60s` limit overrides a highlighted target).                                                                          |
    | No speech, quota/transcription failure, or edit race | Keep the recording and current editor text intact.                                                                                           |

  - **Multiple voice drafts:** One row above the card holds `FloatingControl`
    voice-clip pills (no edge, with play/pause, `To text` transcription, remove,
    and upload retry), up to `32` clips / `25 MiB` audio per message
    (pausing send/draft sync with a limit notice if a restored rejection + new
    clips exceed the limit). Preserves full-length synced recordings and
    segments long recordings cleanly during transcription. If a refresh
    replaced text while the editor still shows the old selection, keeps the
    audio for retry after catching up; if Android evicts a failed local
    recording, keeps the row removable while disabling playback, `To text`, and
    retry. The tray and drafts follow the composer's `220ms` progress.
- **iOS:**
  - **Tap-only continuous PCM capture:** Mic button is labeled `Voice input`
    (no hold-to-record gesture or `60s` hard timer). Captures continuous PCM
    audio with on-device voice activity detection (VAD), renders a `50ms`
    gliding RMS live waveform, and retains interrupted or failed captures in a
    `Recording saved` recovery state (`Recording paused. Use the saved
    recording when you're ready.`) so users can retry sending or transcribing
    without losing audio. Displays a single voice draft chip above the
    composer, and shows permission/capture errors in an inline banner above the
    composer (offering `Open Settings` when microphone access is denied).

## Quoted passages

When a draft includes one or more quoted passages (from assistant replies,
reviewed mail drafts, or
[eligible artifact previews](artifacts.md#text-selection-quoting-into-chat)),
stack a bounded scrollable quote region inside the shared composer card frame
above the bottom toolbar.

- Each quote header has a `2`-unit RTL-aware leading border, muted quote
  excerpt, and an independent remove (`×`) button. On Android, headers use
  `12dp` start padding, an optional single-line source label (mail or
  artifact), and a two-line ellipsized excerpt; on iOS, headers use `10pt`
  start padding and render the muted excerpt without a source label or two-line
  truncation cap.
- Place a dedicated note editor (`Ask or comment on this quote`) directly below
  each quote, showing interstitial text editors around quotes when non-empty or
  focused (keeping a newly emptied editor visible while its `+` menu is open
  and until focus returns).
- Cap the quote scroll area at `280` units (`140dp` in Android short/compact
  IME windows) clamped above the bottom toolbar row so `+` and `Send` stay
  visible.
- Adding a quote focuses and scrolls its note into view; removing a quote
  merges adjacent text gaps (preserving inline mention offsets) and returns to
  the single editor when the last quote is removed. Quote-only drafts are
  sendable. Mentions, workflows, skills, attachments, and dictation (plus
  templates on Android) target the active editor.
- On Android, display a localized multi-quote count in the bottom action row
  when `>= 2` quotes exist alongside any compact attachment count.

## Draft persistence

Existing chats store individual drafts (text, inline mentions, quotes,
attachments, voice clips). Home New Chat and Project New Chat share one
workspace new-chat draft (entry point chooses default destination; reopening
restores chosen destination). Retain input, selection, scroll, and keyboard
across resize, Back, and returns.

- **First-send handoff:** When the first message establishes a chat, move any
  follow-up text, recording, or file/camera pick (and visualization choices on
  Android) into that chat unless it already has a draft or the user started
  editing from another New Chat entry. Leave independent workspace content in
  New Chat. On creation failure, keep follow-up edits with the restored draft.
- **Draft sync & indicators:** Hide the submitted draft marker immediately on
  Send, including when returning to the list before refresh. Pending and queued
  messages do not count as drafts. Show new input immediately, including text
  and quotes added while local drafts load. Selecting a chat does not change
  its marker; a local edit shows the marker, deliberately clearing hides it,
  and an unchanged editor follows the latest confirmed draft or list result.
  Persist locally and sync text, inline references, editable quotes, uploaded
  files, and voice clips with bounded retry.
- **Foreground reconnect:** Silently refresh the open chat or shared New Chat
  draft once its context is ready, showing remote changes in an untouched
  editor while preserving newer local input and pending saves (skipping For You
  and fork editors; reconnect alone does not refresh inactive drafts).

### Platform differences (Draft persistence)

- **Android:**
  - **Local-only visualization choices:** Stay on this Android device with the
    local draft through chat switches, reopen, and remote draft changes. Fork
    choices last only while the fork editor is open; changing or clearing a
    choice never writes a shared draft.
  - **Silent pause on uneditable remote drafts:** If sending is rejected, show
    the saved draft marker in single-pane, two-pane, and Status and Chats
    widget views. Pause sync silently and leave the server draft untouched if
    Android cannot edit any part of it (including unknown attachment details or
    malformed references in body or quote notes). A saved message with nonempty
    parts keeps its marker even when the editor cannot restore it (such as a
    computer with an invalid Chrome profile, including when replacing a message
    still being sent). An empty parts list is invalid. Each uploaded file needs
    an ID, filename, and content type; file parts and attachment rows must
    agree on these fields and copy count, with each copy independently
    removable. For You suggestions may keep a forwarded chat with its run under
    the same checks; leave the draft and card untouched if a quote range is
    invalid or only one of range/event ID is present, and reject invalid source
    links or malformed MCP client details.
- **iOS:**
  - **Explicit draft notice banners:** Surfaces uneditable remote drafts,
    cross-device draft conflicts, and local save/sync failures in quiet inline
    status banners above the composer:
    - Uneditable remote draft: explains the limitation with an `Open on web`
      link.
    - Cross-device conflict: offers `Keep this draft` and `Use other device's
      draft` directly in the banner.
    - Local save or sync failure: displays a problem banner without silently
      discarding local edits (`Copy draft text` and `Save on this device` for
      local save failures; `Retry draft sync` or `Sync draft` for sync issues;
      `Refresh` and `Open on web` for chat/send errors).

### References from another device

Restore bound references in place in the draft and in each quote note
(preserving saved titles for artifacts and templates, skills as `/name`, and
saved Chrome profiles joined by `" · "`) using each platform's
[inline reference styling](../shared/foundations.md#inline-references): Android
uses the same icon, localized type label (including separate file and folder
labels), and vertical rule as in sent messages with workspace files and folders
as `@path`, while iOS renders rounded `muted`-fill inline pills with icon and
title only (no localized type label or vertical rule, rendering workspace files
and folders by path without a leading `@`). Use the
[inline mention](#at-sign-mention-suggestions) highlight, selection, and
deletion behavior.

- A bound skill does not open workflow suggestions. A `/` or `@` query
  immediately before a reference stops at the reference; choosing a suggestion
  inserts a space before the reference and leaves the caret there even if the
  saved title starts with a space.
- When inserting a workflow command or follow-up, only matching plain text
  counts as already inserted; spaces in a reference title do not separate a
  command from that reference. Keep any same-label reference intact; typing the
  same label as ordinary text does not select a resource.
- On Android, if a refresh binds plain text to a reference without changing the
  underlying text, keep focus in the current editor and snap the caret or
  selection to the reference boundaries while keeping pending keystrokes. If a
  refresh replaces text before an edit is committed, show the replacement and
  discard edits to the previous text (including inside and between quote notes
  when quoted passages and order stay the same). If a refreshed reference
  replaces a pending `/` or `@` query, dismiss its popup or full-screen picker
  and return focus to the editor; if a refresh rebuilds quote editors, dismiss
  the picker and never apply a pending selection or transcript to a different
  note.
- Keep each reference tied to its original item (including skill scope and
  Android template settings) through edits around it, reopening, and failed
  sends. When editing on two devices, typing beside a reference must not bring
  back a reference or attachment removed on the other device; edits within a
  quote note stay in that note, and removing a quote removes its note even if
  another device was editing it.
- Opening a draft never requests access to referenced items. Omit retired video
  and avatar selections from editable drafts while keeping surrounding content
  and sent history intact (including quote notes when a For You suggestion adds
  context to an existing chat). If two references with the same label surround
  a quote, deleting or replacing one keeps the other on its original side.

### System share into a new chat

- **Android:** Sharing single or multiple text, link, media, or file items from
  another app opens the active workspace's New Chat draft without auto-sending
  (dismissing open overlays on warm arrival). Combines shared subject above
  shared text when not duplicated; accepts external content payloads up to
  `512 MiB` per file (reporting oversized/unreadable items inline; ignoring
  empty/unsupported shares). Populates an empty draft targeting
  `Outside projects`, or appends after a blank line to an existing unsent draft
  without confirmation. If a first send is already in flight, holds the share
  until it settles, then opens a fresh draft.
- **iOS:** The iOS Share Extension accepts either one `http`/`https` web link or
  up to `10` files (`<= 512 MB` each; showing
  `"Choose one web link or up to 10 files of 512 MB or less each."` on
  unsupported selections) and opens an in-extension `New chat` composer
  (`Cancel` + `Okou` wordmark, inline text editing, image paste, and removable
  attachment chips) without switching into the main app. Because the extension
  cannot read the main app sandbox's saved consent, every send attempt prompts
  `"Share with AI services?"` before uploading files, creating the chat, and
  sending directly from the extension. `Cancel` and interactive dismissal stay
  enabled during consent confirmation and file uploads, locking only once chat
  creation or message submission is in flight; if a send fails unconfirmed,
  `Cancel` unlocks while text editing and chip removal stay locked during
  reconciliation (`"Send not confirmed. Retry to check before sending again."`).
  Separately, the main-app composer still displays a
  `Shared on this device: <filename>` `Add` / `Discard` banner if residual
  device-inbox files are present.

## Reply forks

- **Android:** Opens the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  titled `Fork chat` over the source conversation (`git-branch` + `Forked from
  <chat title>`, original Project if any, full-width shared composer with
  separate temporary draft/model/attachments/voice, prefilled with a quote when
  launched from text selection; reachable from both the reply `⋮` overflow and
  text selection). Sending starts a new chat in the original destination (never
  silently moving out of its Project); dismissing after Send keeps delivery
  running (reopening that reply shows pending progress). Uncertain outcomes
  reconcile with the same submission; failures stay inline preserving draft and
  model. Acceptance returns to the source reading position with
  `New chat created` and optional `Open`. If another fork succeeds in the
  same conversation while the notice is visible, the new notice gets its
  own display time and `Open` leads to the latest chat.
- **iOS:** Launched from text selection only, presenting a fitted native sheet
  titled `New chat` with no header banner above the prefilled quote and
  composer. Interactive swipe dismissal and close controls are blocked while
  sending; closing with an unsent draft triggers a `Discard draft?`
  confirmation guard.

## Project target

- **Android:** Currently implements the floating `Send to` selector chip in New
  Chat: a selected Material 3 `InputChip` (`FloatingControl` fill with
  `OnSurface` label and `OnSurfaceVariant` icons, `6dp` above
  the composer frame aligned to frame start, following IME without shifting
  layout) displaying `No project` (no icon), `Send to <Project>` (`folder`), or
  `Send to <Pending name>` (`folder-plus`) with trailing chevron.
  - Tapping opens the shared single-choice panel titled `Send to`
    (`Outside projects`, `New project`, then active Projects in order). `New project`
    opens the [Inbox project form](inbox.md#project-management) with the same optional
    computer folder picker. Keep the name bounded at `256` UTF-16 code units
    during editing. Apply the Inbox name limit after trimming. Show
    `The project will be created when you send your first message.`
    Confirm with `Use this name` or, with a folder, `Use this project`.
    Save the selection with the local draft. Reopening restores both fields,
    and cancelling edits preserves the previous target. Reselecting the
    same connection and exact path after a computer rename or a change to its
    home directory does not count as an edit. No project is created before Send.
  - On Send, freeze the target and dismiss the chip (`200ms` accelerating fade,
    `8dp` downward tuck and `1.0 → 0.94` scale around bottom-start,
    RTL-mirrored, dropping interaction immediately; reversing over `200ms`
    decelerating on definitive rejection; immediate at reduced motion). Pending
    Projects create the Project with its optional folder, chat, and first
    message as one submission. Reuse the original binding for retries. If the
    picker or first send confirms loss of access to the saved computer, keep
    the name and message, hide the path and disable `Send`. Cancelling edits
    or reopening the draft keeps this restriction. To send, clear the folder
    or select one again and confirm the change, or choose another destination.
    A temporary loading error or loss of access to a different computer leaves
    the saved choice intact. If the selected Project becomes unavailable,
    disable `Send` until the user selects another target.
- **iOS:** Shows a dismissible Project banner (`folder` icon + project name +
  dismiss `×`) above the composer when composing inside a Project rather than a
  floating `Send to` picker chip.

## Add to chat

Tapping `+` (`Add attachments and tools`) opens the `Add to chat` sheet.
Workflows are reached by typing `/`. When the draft holds anything, `Clear
draft` appears as its own section/row.

- **Android:** Opens the shared adaptive panel titled `Add to chat` on the plain
  page `Background` with flat rows separated by inset hairline dividers: an
  `88dp` `Camera` tile when a camera exists; flat `All photos` and
  `Choose Files` action rows; a divider followed by value rows for
  [`Chrome profiles`](#at-sign-mention-suggestions) (when computer
  mentions exist), [`Templates`](#templates) (`layout-grid`), `Model` (only in a
  window too narrow and too short for the composer's own model mark), and
  [`Visualization`](#visualization) (`chart-column`) (with `Templates` and
  `Visualization` omitted in For You); and a divider followed by destructive
  `Clear draft` while non-empty. Child subpages (`Chrome profiles`, `Model`,
  `Templates`, and `Visualization`) switch to the grouped adaptive panel surface
  (`GroupedBackground` cards) inside the same panel using
  [compact horizontal transitions](../shared/motion.md#adaptive-panel-transitions)
  (Back steps one level; drag/scrim dismisses directly and restores draft,
  captured cursor, and keyboard or `+` focus). Android requests no photo library
  permission, so the strip shows no recent photos and `All photos` launches the
  system Photo Picker. Route active conversation Snackbars over the open panel
  without shifting content.
- **iOS:** Opens a native sheet titled `Add to chat` (medium/compact detent
  expanding to large):
  - An `88pt` horizontal media strip starting with `Camera` followed by up to
    `24` recent photos and videos (when full or limited photo access is
    granted; videos display duration badges) supporting multi-selection with a
    pinned primary `Add N` button at the bottom of the sheet.
  - Action rows: `All photos` (`images`), `Scan Document` (`scan-text`, when
    document scanning is available), `Choose Files` (`folder`), then (when
    supported in the chat) `Connectors` (`plug`, showing `Confirm settings` +
    warning icon when connector changes are unconfirmed, mirrored as a badge on
    `+`) and `Computers` (`monitor`), followed by destructive `Clear draft`
    (`trash-2`) when the draft is non-empty.

### Templates

Currently implemented on Android. In New Message, replies, and forks,
`Templates` opens a searchable grouped list. Load built-in and accessible
workspace templates on entry, showing template name, kind, and source
(including owner when available for workspace items). Offer posters, technical
images, and product materials only when the workspace enables the additional
image categories; ordinary illustration styles and other confirmed choices are
usable immediately. If the switch is off or its read fails, keep the extra
categories hidden. Wait to show an empty result or give up a saved position
while another source or the switch can still add templates, restoring a visible
match as soon as it arrives and keeping the other source usable if one fails.
Show workspace results at the top as they arrive. After scrolling, keep the
visible template and its offset through a reload (new search or touch,
keyboard, or accessibility scrolling takes precedence). Keep query and first
visible row while configuring a template; after rotation, Back returns to that
row even while catalogs load or rows arrive above it, preserving settings and
original editor selection. Use `Search templates`, `No templates available`, and
`No matching templates` for search and empty states.

For a built-in presentation, use the same single-choice groups as
Visualization: choose `HTML` or `PPTX` under `Output format` and, where
available, a `Color theme` (starting with HTML and the template’s own theme;
tap `Insert template` to apply). Other templates insert on tap. Back,
dismissal, or an unavailable selection leaves the message intact; when opened
from an empty unfocused capsule, dismissing keeps the capsule folded and the
keyboard hidden.

Insert at the caret or replace the selected range in the original editor and
close the picker after acceptance. If the original position is no longer valid,
keep query and settings open and show `Couldn’t insert here. Choose a new
position in the draft.` in the sheet Snackbar without applying the old
selection to changed text or bindings; if the editor disappears, dismiss
without editing another block. Keep title and settings together even when two
titles are identical. In the editor and sent bubble, move icon, type, and full
title together to a fresh line when they fit (even with spaces), wrapping
longer titles at word boundaries. Typing the same name creates ordinary text.
Changing a template leaves [Visualization](#visualization) and the rest of the
draft intact. A template alone enables Send; choosing one never sends, starts
generation, or grants access.

### Visualization

Currently implemented on Android. In new chats, replies, and forks, open
`Visualization` (`chart-column`) for the current message: two grouped lists with
trailing checks in one scrolling page. Under `Output format`, choose one of
`No preference`, `Presentation`, `Website`, `Spreadsheet`, and `Report`. Under
`Chart types`, check any combination. Apply each change to this draft
immediately. `Clear selections` (label on the rows' text edge) removes both
choices. Opening, choosing, or leaving never submits the message.

Show the selected format and charts in selection order above the composer on a
flat `ComposerFill` row: a single-line `labelLarge` action with `chart-column` and
a separate `x` action, ellipsizing overflow while announcing all choices.
Tap the summary to edit and return directly to the composer. When the row would
crowd the editor above the keyboard, keep the summary in `Add to chat` and
announce it on `+`.

A preference alone cannot enable Send. Only submission attaches the current
choices to a message. Free the editor immediately and keep the saved choice
until acceptance; reopen it if the app exits before confirmation. Retry sends
the same message. If the user picks or clears a preference in the meantime,
keep that change even if the next selection matches the submitted one.

### Per-chat settings

Both platforms provide per-chat model selection covering `Okou` (built-in
default), Okou's catalog models, and personal subscriptions (`ChatGPT / Codex`,
`Claude Code`, `Google AI`), plus model-dependent `Thinking effort` and
`Speed` (`Standard` / `Fast`, explaining subscription allowance impact) and
`Plan restricted` / `Reconnect required` status cues. New chats inherit member
defaults with optional draft overrides carried at creation then cleared for
future new chats; running tasks retain their launch settings.

- **Android:** `Model settings` has two pages inside the adaptive panel. Page 1
  is one card of value rows (`Model`, `Thinking effort`, and `Speed`—the last
  two as value menus only when offered). `Model` opens `Chat models` (`Okou`
  and Okou's models first, then provider sections under their marks, with a
  check on the chosen model); picking returns to Page 1. Each choice applies
  optimistically and saves immediately without blocking `Send` (preserving
  compatible speed tiers including `Ultrafast` selected elsewhere; when an
  existing chat uses `Ultrafast` and `Speed` is shown, the row displays
  `Ultrafast` with neither `Standard` nor `Fast` checked so choosing either
  option sends an explicit speed update). While
  drafts or defaults are unknown, hide the model mark without guessing; while
  first send or list sync is pending, show known selections disabled without
  reverting overrides. If catalog reads fail with no catalog, keep `Model`
  disabled with `Couldn’t load`. Failed or uncertain saves roll back only that
  change with one Snackbar (`Couldn’t save the model change for this chat.` for
  known failure; `Couldn’t confirm the model change for this chat.` for unknown
  outcome, with unresolved writes taking precedence when coalesced).
- **iOS:** Opens a native sheet from the trailing model mark inside the open
  composer. Model, thinking effort, and Fast mode edits stay drafted inside the
  sheet and commit together when the user taps `Done` (dismissing without
  `Done` leaves the chat's saved selection untouched).

## Slash workflow suggestions

Trigger on a single caret inside an ASCII `/` token at start of text or after
whitespace (ignoring full-width `／`, URLs/paths such as `/tmp/build.log`, or
selections). Offer both workflows and authorized skills (project/workspace
skills overriding personal skills of the same case-insensitive name while
keeping workflows separate). Selecting a workflow inserts its plain command
text with a trailing space (preserving newlines); selecting a skill binds an
atomic [inline reference](../shared/foundations.md#inline-references) keeping
its workspace, name, scope, and path. Opening, selecting, and reading never
send, run, or grant access; a typed or pasted command remains plain text.

- **Android:**
  - Uses the [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache)
    scoped to signed-in workspace, confirmed Project (active Project in New
    Chat; chat's current Project including archived for replies), and connected
    folder. Shows confirmed results (including empty) immediately, filters
    locally, and refreshes silently on skill changes and reconnect (a skill
    change also invalidates closed lists because personal skills span Projects;
    a denied/unavailable Project clears its skill rows and cache immediately
    while keeping workflows). Shows `Loading skills` only for a known
    connection; when workspace skills are unavailable for the project, shows
    only workflows until next query/reopen; for
    other failures keeps authorized choices and shows `Couldn’t load skills` in
    the picker header (never a Snackbar that would dismiss the popup).
  - Keeps displayed labels, hints, grouping, and order stable for the current
    query until the user commits a changed query or reopens (scrolling,
    highlighting, and uncommitted IME edits do not reorder matches; reserves
    popup height as soon as a mixed search shows a result; immediately retires
    revoked, removed, renamed, or scope/path-changed items and rechecks exact
    binding on tap or Enter).
  - Ranks exact → prefix → contiguous → fuzzy (`>= 3` chars) case-insensitively
    with recent-use tie-breaking (bare `/` shows up to 3 recent uses, then
    remaining workflows, private before shared; records complete valid workflow
    commands after an accepted send, ignoring quotes and bound skills).
  - Labels workflow rows with the display name in `bodyLarge` and a trailing
    monospaced `/command` in `labelMedium` (plus optional description /
    `Workflow · ` prefix in `bodySmall`), and labels skill rows with `/name` in
    `bodyLarge` above `Personal skill` or `Workspace skill` in `bodySmall`
    (matching skill descriptions after name matches, showing optional argument
    hint and description on one ellipsized secondary line kept out of the
    draft).
  - **Popup presentation:** Flat borderless `FloatingControl` panel (`20dp`
    corners, no shadow, max `264dp` high, `8dp` above composer / below app bar,
    [150ms popup motion](../shared/motion.md#in-place-transitions)) titled
    `Search workflows` / `Workflows` (or `Search workflows and skills` /
    `Workflows and skills` for connected projects) with `Dismiss suggestions`
    close button, `>= 48dp` rows, status copy (`Loading workflows`, `No
    workflows available`, `No matching workflows`, `Workflows are temporarily
    unavailable`), falling back to a full-screen picker after IME commit when a
    full row cannot fit above the composer. Suppresses reading jump while open.
- **iOS:**
  - Displays a floating card suggestion panel with subtle shadow above the
    composer listing matching workflows, `Project skill` (exact iOS label for
    workspace/project-scoped skills), and `Personal skill` rows, inserting
    plain workflow commands or atomic skill inline references on tap.

## At-sign mention suggestions

Trigger on a single caret inside an ASCII `@` token at the start or after
whitespace (ignoring emails and full-width `＠`). Offer titled Chats, Artifacts,
linked Computers (including shared and offline computers, excluding phone
entries and devices without a connection), and connected-folder Files and
Directories. Artifact search covers the user’s own visible chats across the
workspace, including chats outside projects. A source chat title distinguishes
artifacts with the same name. Project names can label chats, but the menu does
not offer projects as references. Selecting a result inserts an atomic
[inline reference](../shared/foundations.md#inline-references) (preserving
bound identity, wrapping cleanly, crossing in one arrow press, deleting as one
unit on Backspace, preserving saved Chrome profiles joined by `" · "` across
devices) without uploading, sending, or granting access. Typing or pasting the
same text stays unbound; reference-only messages are sendable.

- **Android:**
  - **[New chat from a computer](computers.md#new-chat-and-system-usage):**
    Inserts `@Computer name` with a trailing space at the start of the new-chat
    draft, preserving device ID, name snapshot, and any existing draft content.
  - **`Chrome profiles` interactive picker (Android-only):** When Chrome
    profiles are enabled and the body, gap, or quote note contains a computer,
    `+` lists one `Chrome profiles` row (`monitor` glyph) per computer in
    reading order (numbering repeats). Opening requests compatible profiles
    under existing Computer Control into the
    [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    with checkboxes (identifying same-name profiles by ID, keeping saved
    choices checked and marking unavailable ones removable; Apply updates only
    that occurrence; Back discards; never applies to a changed draft). When no
    profiles are available or the read fails, shows `Check Computer Control and
    connect a Chrome profile in Okou Desktop.` with manual `Try again` retry;
    when the draft changed underneath, shows non-retryable `The draft changed.
    Reopen Add to chat.`. Saved profile names appear after the computer name
    separated by middle dots as one selection/deletion unit.
  - **Popup & ranking:** Shares the flat `FloatingControl` popup. The title is
    `Mention an item` when paths are included and `Insert a reference` otherwise.
    Tight spaces use a full-screen picker. Rows have a `20dp` symbol, a
    localized type and up to two lines of `bodyLarge` title.
    Ranks prefixes before substrings. Chats and artifacts share 6 slots, with
    up to 3 artifacts. Also shows up to 3 computers
    and 8 connected-folder file/folder matches in the computer's search order
    (`Searching…` while checking connection or awaiting
    IME commit; keeps local suggestions usable while loading or if a directory
    is unavailable; clears obsolete results on access, workspace, or
    destination changes). Keeps bound `@Title` (or title alone for artifact
    references), snapping taps to boundaries and safely
    converting partial IME edits to plain text. Copy/cut preserves editable
    text without the display prefix.
- **iOS:**
  - Displays a headerless floating card suggestion panel with shadow above the
    composer (no `Mention an item` header or full-screen fallback), offering
    Chats, Artifacts, Computers (excluding Android phones and unconnected
    devices), and connected-folder Files and Directories as
    atomic inline references. Preserves saved Chrome profiles joined by `" · "`
    when viewing or editing synced drafts without exposing an interactive
    Chrome profile picker.

## Attachments

Accept photos, videos, documents, camera captures, and rich image paste (up to
`512 MiB` per file on Android / `512 MB` on iOS). Stage selected bytes
immediately so temporary clipboard or picker grants survive slow uploads or
cold starts.

- **Transfer retries.** On Web, Android and iOS, if a temporary error persists
  through four attempts, restart the entire file once from the beginning.
  Respect the server’s suggested wait when available. Leave other attachments
  and the message intact. If the upload still fails, keep the file in the draft
  for manual retry or removal. Never restart automatically after cancellation,
  loss of access to the file, a definitive refusal, or failure to confirm an
  upload that has already finished transferring.
- **Draft attachment chips:** Display attachments in one horizontal scrolling
  row above the composer (`8` gaps) using `240`-unit wide chips: a `40 × 40`
  thumbnail (or `file` icon), filename, upload status line (`Waiting to
  upload…`, `Uploading N%`, or `Checking uploaded file…`), and a `circle-x`
  remove button; failed chips display the failure message below in `Error` /
  destructive red followed by a separate platform-minimum-target (`48dp` on
  Android, `44pt` on iOS) `Retry attachment` action (`Choose file again` on
  Android when unreadable). On iOS, if an uploaded file is missing, show
  `File unavailable. Retry to upload it again.` when a local copy is readable.
  Otherwise show `File unavailable. Remove it and choose it again.` without a
  retry action. Sent messages
  place attachments end-aligned above the text bubble without a fill, `8` apart
  (following [sent attachment rules](conversation.md#sent-attachments)).

### Platform differences (Attachments)

- **Android:**
  - **Sources & previews:** Uses Android's system Photo Picker, system camera
    (`Camera` without requesting camera permission; `Couldn’t open a camera
    app.` if unavailable), document picker, and rich content paste / IME media
    / drag-and-drop (accepting external content payloads only, splitting mixed
    text+file clips). From photo and document pickers, keep only items from
    external providers, in selection order. If none qualify, leave the draft
    and any attachment being replaced intact. Staged local images, videos
    (`40dp` extracted frame thumbnail), PDFs, audio, and supported
    text/Markdown/JSON/CSV/TSV/code files up to `256 KiB` open in shared
    full-screen / detail-pane viewers (or full-window over the modal in
    reply forks). Unpreviewable or oversized files open in the shared
    adaptive panel showing the shared result card
    (name, kind, size, why unpreviewable) with tonal `Save` beside filled
    `Open with` (windows `< 480dp` tall move the filename into the panel header
    so save confirmation cannot cover it). Discard pending taps if another
    screen or Share selection takes over.
  - **Card styling, GIF badge & sent attachments:** Borderless `FloatingControl`
    chips (`14dp` corners, `240sp` wide) with a scrim and spinner over the
    `40dp` thumbnail while uploading, and a compact `GIF` badge flush at
    bottom-start on uploaded animated image draft thumbnails (hidden while
    upload or error overlay shows). Sent attachments render in authored order
    using the shared
    [result card, `200 × 180` tile, and consecutive-image stack](conversation-cards.md#result-cards)
    layout, adding `8dp` bottom-start `GIF` badges and merged `Animated image`
    TalkBack state descriptions on animated sent images.
  - **Limits & skip-failed confirmation:** Enforces `512 MiB` per file
    (`File exceeds 512 MiB`). Temporary upload errors show `Waiting to upload…`
    during bounded retry; exhaustion shows `Upload failed` in `Error` followed
    below by a `48dp` `Retry attachment` row (or `Choose file again` if
    unreadable). Disables `Send` while
    uploading or when only failed attachments exist; sending with other valid
    content plus failed attachments opens confirmation `Skip attachments that
    didn’t upload?` (listing filenames and numbered voice messages; `Return to
    editing` vs. `Continue sending`). Returning keeps the draft and failed
    attachments; only the current confirmation authorizes sending without them.
- **iOS:**
  - **Sources & limits:** Supports the `Add to chat` recent media strip, system
    `All photos` picker, `Camera`, `Scan Document`, `Choose Files`, the
    in-extension Share Extension `New chat` composer (plus the residual
    device-inbox banner when legacy shared files exist), and rich image paste.
    Enforces `512 MB` per file (`File too large (max 512 MB).`).
  - **Send gating & chips:** Renders `240pt` draft attachment chips without a
    `GIF` badge overlay and keeps `Send` disabled while any attachment is
    uploading or in a failed state (requiring retry or removal rather than a
    skip-failed confirmation dialog).

## Send and queue

Only the active editor can start a send, including retrying a rejected message
or triggering `Try again` / `Continue` on a failed reply. On `Send`,
freeze target, body, and attachments into a pending end-aligned user bubble
while freeing the composer immediately for the next draft. On Android,
reconcile unknown outcomes with
[shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries) in
process memory using original deduplication IDs until accepted, definitively
rejected, access-lost, or process exit; on iOS, persist pending sends locally
with original deduplication IDs and offer manual retry on failure. Acceptance
removes the pending indicator immediately and merges seamlessly when history
syncs.

- **Android:**
  - While the sent text travels to its bubble, hide only the departing copy
    in the composer. Show new input immediately, even when it matches the
    message still in motion.
  - **Modal send lock:** Chat management, project dialogs, conversation card
    reviews, authorization panels, Credit usage, Bad response, Add to chat,
    project picker, Model, Visualization (including from failed replies or
    summary rows), draft attachment previews (including fork dialogs), and
    system camera/photo/file pickers (including from message cards) immediately
    block Send and manual retry until dismissal (inline/background
    authorization leaves the editor available). A tap or confirmation from a
    covered, departing, or replaced editor cannot send the draft on screen.
    Changing the selected project keeps the draft but cancels pending taps,
    attachment confirmations, and automatic sending of a voice clip (keeping
    the clip in the draft; also applies when a deleted project's draft returns
    to the workspace). Leaving after submission lets that send finish for its
    original destination.
  - **Pending bubble & rejection:** Delays the `14dp` `OnSurfaceVariant`
    circular spinner (`Sending…`, static arc at reduced motion) by `2s` in a
    `16dp` outer-start slot (`8dp` gap, on the bubble's first line). On
    existing-chat rejection,
    clears the spinner and shows a muted `Not sent` (`OnSurfaceVariant`) caption
    with a `Check and retry` action below the bubble while safely replayable in
    memory (matching [Conversation delivery status](conversation.md#transcript-and-app-bar),
    resuming follow-up edit sync including deleting the last reference, and
    reopening the saved draft if the app exits before confirmation).
  - **Draft ownership:** Clears the saved draft only after acceptance and only
    if it belonged to that send. A quick reply sent before the first draft
    loads leaves that unseen draft intact. Retrying a rejected message can
    clear the same saved version after reopening it. Keep local edits and any
    newer draft from another device even when its text matches (comparing full
    message including reference identities and attachments when version info is
    absent). In an existing chat with realtime drafts, if a replacement
    arrives while typing in the empty editor after Send, show the replacement
    first and the new input after a blank line. Save both together. This also
    applies when another device saves between the read after rejection and
    the autosave. Preserve quotes, their notes and any For You context.
    If the original is still unchanged when the save commits, save the new
    input alone. If the save result is unknown, keep the local input across
    restarts, even if it duplicates text in the saved draft.
    If Android exits before confirming the send, reopen the saved draft with
    the new input in the same order, even when the saved draft is still the
    original message.
    Never replay the interrupted send. Sending before the saved draft loads
    sends only the local input. A later send includes the full visible draft.
    If saving the next draft replaces a sent message's draft, keep
    that replacement until its own send succeeds or changes; check server draft
    before retrying/clearing after lost save responses, and preserve another
    device's next draft if it already sent the draft. When sending a For You
    draft, a refresh still allows clearing on acceptance or saving follow-up
    edits on rejection (leaving replacements with hidden context untouched;
    preserving newer drafts if clearing fails). A failed or unfinished
    attachment on the next message delays saving that message while the
    previous sent draft can still be cleared.
- **iOS:**
  - Delays the pending-send spinner by `2s` before showing it beside the user
    bubble (matching Android). Runs a single send attempt per tap without
    ongoing `3..48s` backoff, persisting pending sends across restarts. Shows
    `Message not sent. <reason>` on client rejections (`4xx` other than
    timeout/conflict) and `Delivery not confirmed` on unconfirmed or restored
    failures, both with manual `Check and retry` below the bubble while keeping
    the composer ready for follow-up edits.

### First-send confirmation

- **Android:** Locks the destination across `Outside projects`, existing
  Projects, and pending new Projects until settled, applying the same in-memory
  [shared ongoing backoff](../shared/state-and-feedback.md#automatic-retries)
  retry lifecycle. On definitive rejection, restores the New Chat editor with
  the submitted draft, attachments, destination, and any follow-up edits, shows
  one Snackbar `8dp` above `Send to` (`Couldn’t send. Your draft is kept.` or
  `This Project is unavailable. Choose another destination.`), and reverses the
  `Send to` chip dismissal.
- **iOS:** For `Outside projects`, locks the destination, persists the
  first-send attempt before submission, and checks status passively on startup
  without ongoing backoff; while unconfirmed, disables the New Chat composer
  and displays `Delivery not confirmed` with `Keep editing` (guarded by a
  duplicate-chat confirmation alert: `"Sending again may create a duplicate
  chat."`) and `Check and retry` (or `Check status` when the attempt can no
  longer be replayed, such as after a conflict or replay-window expiry). For
  existing Projects, iOS creates the chat first and then submits through the
  existing-chat pending-send path above (reporting creation failure in place
  while keeping the draft intact).

### Queue and Stop

- **Stop (shared):** `Stop` occupies the send slot in the
  [composer](#input-layout) while a run is active and the draft is empty;
  failed or unconfirmed stops surface the shared `"Stopping has not been
  confirmed."` banner (`Check status` / `Stop again`) above the composer on both
  platforms.
  - **Android:** `Check status` checks the displayed run without sending another
    stop. Keep the banner in place with both actions disabled during the check.
    If the run is still active or the check fails, enable both actions again.
    Dismiss the banner when the stop is confirmed or the run ends.
- **Automation Queue (currently implemented on Android):** Show `Queue` (`20dp`
  `clock` icon in a `48dp` floating circle + upper-end `OnSurface`/`Surface`
  numeric `Badge`, `99+` cap with exact TalkBack count) beside the `⋮` overflow
  (`4dp` gap) whenever automation triggers are queued. Opens the shared adaptive Queue panel (fixed height
  across edits, `clock` icon, up to two-line summary, trailing `x` skip button
  `Skip this automation` in one grouped card with inset dividers, `No queued
  items` when empty). While Queue is open, route the conversation Snackbar into
  the panel, ignore late Send and Retry taps, and preserve the draft and
  remaining time across open/close. On dismissal, return keyboard focus to
  `Queue` or to the conversation timeline if the queue emptied. Skipping removes
  the item optimistically (`Couldn’t skip the automation.` on failure).

## Verification

- Verify shared composer geometry, expand/collapse `220ms` motion (and reduced
  motion), `24`-unit horizontal inset, `What can I help with?` placeholder,
  rows stacked `8` units above the frame, quoted passages (`Ask or comment on
  this quote`, `x` removal, multi-quote scroll cap), tap-to-record voice tray
  (`Discard recording`, `28`-tall waveform, `Send recording`, `Transcribe
  recording`), `/` workflows + skills, `@` mentions (Chats, Artifacts, Computers
  excluding phones/unconnected devices, connected-folder
  Files/Directories, preserved Chrome profiles), `240`-wide attachment chips,
  and per-chat model selection on both Android and iOS.
- With voice-only recording enabled, verify the recording tray shows just
  discard, waveform and a send arrow. Check the accessible name and verify no
  transcription action appears, including when restoring a recording.
- On Android:
  - Compare both voice-only examples in the Chat catalog in light and dark
    themes. Check the TalkBack labels `Send recording` and `Save draft`.
    In a chat, verify the arrow sends a recording and the waveform icon
    saves a draft when sending is unavailable.
  - Send a short message, type it again and edit it before the bubble lands.
    Verify the new draft stays visible and focused, including when an edit
    restores the original wording.
  - Search connected and disconnected Projects; check keyboard suggestions on
    committed words and edits before IME commit, changing destination and note
    while waiting, equal filenames in different folders, long paths, keyboard
    selection, a folder alone, and cross-device edits before retry.
  - Pick same-name computers in New Chat, a reply, a quote note,
    and between quotes; check keyboard selection and compact search, empty
    results, delayed results after changing Projects, revoked access, and
    same-title replacements across reopen, remote refresh, rejection, and
    retry.
  - Check two occurrences of the same computer and two identical Chrome profile
    names in narrow windows and large text; revoke access while loading, close
    the panel, and verify a late reply cannot change the draft.
  - Select, cancel, and replace same-name templates in text and quote notes;
    verify settings survive reopening/retry, invalid positions show the
    Snackbar without editing changed text, delayed image-category switch
    restores rows cleanly, and rotation/Back preserve the first visible row.
  - Switch between a conversation and a For You direction with unsent text;
    verify each draft on return and confirm only a fresh Send from the active
    editor submits; verify Add to chat blocks `Continue` and rejected-message
    retry until dismissed.
  - With both skill scopes and a workflow named `/review`, verify workflow and
    `Workspace skill` remain separately selectable, `Personal skill` works
    without override, saved personal references survive override, and delayed
    sources keep the first hit stable while withdrawn bindings disappear.
  - Check Visualization chart-only, multiple charts, edit, clear, switching,
    reopen, no shared draft writes for choices alone, accepted/rejected sends,
    exit before confirmation, and reachable Send at `200%`.
  - Check a mixed file selection, a rejected replacement, and a new camera
    capture. Only eligible items and the capture should appear in the draft.
  - Check that local uploads stay visible through delivery, annotated messages
    only show the marked copy after retry, skip-failed-attachments dialog
    protects valid content, and `GIF` badges render on animated draft chips.
  - Verify regular vs. compact (`< 480dp`) composer bounds, IME inset tracking,
    hold-to-record `400ms` circular reveal (RTL and `60s` cap), `Send to` chip
    `200ms` exit/re-entry motion, `Accept suggestion` `300ms` guard, immediate
    per-chat model saves, mixed cross-device drafts (including retired video
    templates around quotes), system share into empty vs. non-empty drafts,
    and Automation `Queue` badge/panel skip.
  - Verify that `Send to` preserves a new Project name ending in an emoji at
    the limit when reopening the draft.
  - Verify the `Fork chat` adaptive panel and that `Open` leads to the latest
    chat after two quick forks. Leaving the source dismisses the notice.
  - After an unconfirmed stop, check status while the run is active, after a
    failed check, and after the run ends. Verify that only `Stop again` can
    resubmit the stop from the banner.
  - Open and dismiss `Queue` with each combination of touch and keyboard.
    Check the button and the empty-queue timeline fallback. A touch return
    leaves both unfocused, including after switching back to the keyboard.
- On iOS:
  - Verify Liquid Glass `44pt` capsule / `28pt` open composer, trailing model
    mark (brand icon + `circle-alert` badge + draft-until-`Done` sheet),
    placeholder follow-up suggestion with inline `Use` chip (`Use`/`Space`/`Tab`
    inserts; tapping text only focuses), `Add to chat` `88pt` media strip
    (`Camera` + 24 recent items + `Add N`), `Scan Document`, `Connectors`
    (`Confirm settings` + badge mirrored on `+`), `Computers`, and destructive
    `Clear draft`.
  - Verify tap-only continuous PCM voice input with VAD, `50ms` gliding
    waveform, `Recording saved` recovery, and `Open Settings` denied-mic
    banner; verify explicit draft conflict (`Keep this draft` / `Use other
    device's draft`) and uneditable draft (`Open on web`) banners, plus the
    in-extension Share Extension `New chat` composer (`1` web link or up to `10`
    files `<= 512 MB`, per-send AI data-sharing prompt, `Cancel`/dismiss enabled
    during consent and uploads and locked once chat creation or message
    submission is in flight, and editing/removal locked while reconciling
    `"Send not confirmed. Retry to check before sending again."`); verify
    `Project
    skill` label, headerless `@` card, `File too large (max 512 MB).`, Send
    disabled until attachments finish, hardware Return sending, Shift-Return
    and onscreen Return inserting a newline, and the fitted
    `New chat` fork sheet with `Discard draft?` guard.
