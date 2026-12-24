# Conversation

Rich reply content rendering (Markdown, math, tables, inline media, code,
diagrams, and HTML preview) is specified in
[Conversation content](conversation-content.md). Inline links and action cards
live in [Conversation cards](conversation-cards.md), email review in
[Mail review](mail-review.md), and conversation snapshots in
[Sharing](sharing.md#conversation-sharing).

## Transcript and app bar

Use a small Material 3 `TopAppBar` on the page colour with no divider: Back as a
round [floating control](../../../mobile/design/shared/components.md#floating-controls) at the
start, the title and an optional subtitle, and end actions (Queue when
non-empty, then the round floating `⋮` overflow, `ellipsis-vertical`, in the
shared chat-menu order: pin, `Share chat` when the chat has something to
share, read state, the shared [`Manage chat` panel](inbox.md#manage-chat), then
the open chat's own tools—`Find messages`, `Chat resources`, `Automations` and
`Open browser`, opening the chat’s Cloud Browser session via the
[authenticated in-app
WebView](../../../mobile/design/shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
or Custom Tabs fallback—then `Archive`). Back
and `⋮` stand on the page's `20dp` side margin, and the title starts `12dp`
after Back. The bar has no ground of its own: the transcript runs on behind it
and behind the composer and [dissolves
there](../../../mobile/design/shared/layout-and-navigation.md#app-bars), with no blur. Share mode's
bars are opaque.

- **Title typography:** Use `titleMedium` (`17/22sp` SemiBold,
  `0sp` tracking) for the single-line chat title and `bodySmall`
  `OnSurfaceVariant` for the subtitle. Untitled chats and New Chat both show `New chat` so promoting a new chat
  never flashes placeholder copy; keep the top bar, transcript, and composer
  mounted across promotion. Live in-place title changes use the
  [200ms vertical crossfade](../../../mobile/design/shared/motion.md#in-place-transitions).
- **Project subtitle:** A chat in a Project names it below the title in
  `bodySmall` `OnSurfaceVariant`, on one line that ends in an ellipsis before the
  end actions. The model stands in the [composer](composer.md#per-chat-settings),
  not in the bar. Share mode and For You have no Project line.
- **Transcript geometry:** Center in a column up to `768dp` with the page's
  `20dp` side margins, starting the first item `24dp` below the top, `24dp`
  between turns and `8dp` between messages of the same speaker, top-aligned when
  short. Reply text, its actions and the finish line stand `6dp` inside the
  avatar's edge; the avatar and cards keep the page margin. Render user bubbles
  end-aligned in gray-200 (`16dp` chat corners, up
  to `85%` column width, `14dp` inset on every side); attachments stand above
  the bubble without a fill, `8dp` apart. A send that takes longer than a moment
  shows a `16dp` spinner `8dp` before the bubble, centered on its first line. A
  send that failed says so under the bubble: a `labelMedium` `Not sent` caption
  with `Check and retry`. Web addresses in the user's own text open like links
  in a reply. Replies span full column width.
- **Day labels:** Name a new calendar day on a centered `serif` italic
  `bodyMedium` label between two rules above its first message. Name today only
  after a visible yesterday; a chat that begins today shows no date.
- **New Chat welcome:** The `56dp` Okou avatar over one of the shared mobile
  new-chat greeting taglines, drawn anew for each new chat and by first name
  when the account has one. There is no supporting text. Hide the greeting as
  one unit when the composer and keyboard leave too little room to show it
  whole. Show the [composer](composer.md#input-layout) independently of
  transcript load state.

### Trigger sources

End-align the source caption above the user bubble (up to `85%` column width,
`16dp` icon, `6dp` gap, `labelMedium` `OnSurfaceVariant`). Keep source title and
generated trigger
summary on separate single lines with full TalkBack labels; navigable sources
end in a `16dp` `chevron-right`. A message from another app leads with that
app's mark in its own colors (Discord, WeChat, Feishu, Lark, Teams, Telegram,
iMessage); the single-color GitHub and Slack marks take the label's color.
WhatsApp and unknown apps keep the `message-square` glyph.

| Source                    | Presentation and destination                                                                                                                                           |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Scheduled workflow        | `Scheduled trigger`, `Loop trigger`, or `One-time scheduled trigger` + workflow name; opens automation detail.                                                         |
| Manual run or debug       | `Manual trigger` or `Debug trigger` + workflow name (user-typed slash commands stay ordinary messages).                                                                |
| Workflow event            | `Event trigger` + workflow name (mail, GitHub, Calendar, Forms, Meet, Notion, webhooks) with event subject/result in the bubble; opens workflow source detail.         |
| Another conversation      | `From chat` + title; opens originating turn. For forks, see [Fork from here](#fork-from-here).                                                                         |
| External messages and MCP | Names integration/client and conversation (Slack, Discord, WeChat, Feishu, Lark, Teams, Telegram, GitHub, SMS/WhatsApp, MCP), opening a permitted link when available. |
| Historical or unavailable | `Workflow trigger` + summary when type is missing; static when unavailable (transient Snackbar if navigation fails).                                                   |

Show only confirmed delivered triggers (queued triggers live in Queue; skipped
triggers show no row). Keep the bubble for visible body, summary, attachments,
or references; show the source row alone when all are absent.

### Model changes

Show a model change between consecutive distinct confirmed Runs as a one-line,
end-aligned `labelMedium` `OnSurfaceVariant` caption with a `16dp`
`sliders-horizontal` glyph (`6dp` gap) over the message that starts the changed
Run, above any trigger source. Omit the
first Run, same-Run follow-ups, rejected/unconfirmed inputs, and transitions
across unannotated legacy Runs. Treat built-in default aliases as one `Okou`
selection; display catalog names (falling back to identifier if unavailable).

| Confirmed change                          | Copy                                                         |
| ----------------------------------------- | ------------------------------------------------------------ |
| Different model                           | `Model changed to %1$s`, including Fast or Ultrafast suffix  |
| Same model, entering or leaving Ultrafast | `Speed changed to %1$s` (`Ultrafast`, `Fast`, or `Standard`) |
| Same model, fast mode toggled             | `Fast mode on` / `Fast mode off`                             |

Changing the model while a Run is active leaves the transcript alone; the
control that changed it already shows the choice. Reasoning effort alone creates
no transcript notice.

## Structured feedback and inline references

- **[Templates](composer.md#templates):** Keep the submitted title visible
  in the message or quote note through delivery, retry and reopening, even
  after a catalog entry disappears. Keep settings and preview addresses out
  of the paragraph. Reading a template never opens its preview or starts a task.

- **Visualization choices:** Below the message, wrap the selected output and
  chart names in a compact `bodySmall` line in `OnSurfaceVariant`. Use the
  [composer labels](composer.md#visualization) in selection order. Keep the
  summary from the submitted message while sending, on failure and in history.
  Changes in the local draft leave the message unchanged. Show only recognized
  choices, never private instructions or an older automatic report default.
  Omit the entire row when there are no explicit choices.
- **[Inline references](../../../mobile/design/shared/foundations.md#inline-references):** Keep
  adjacent prose and references in a single selectable paragraph. Match the
  editor’s `16sp` text and `24sp` line height in ordinary user bubbles and
  quote notes. Scale the `18dp` symbol with the actual text size. Show the
  literal snapshot even for URL- or Markdown-like names. Distinguish `Chat`
  (`chat_bubble`), `Project` (`folder`), `Computer` (`computer`, including the
  saved browser profile names separated by middle dots in selection order,
  even when the computer is offline), `Artifact` (`description`), `Template`
  (`slideshow`), workspace `File` (`description`) or `Folder` (`folder_open`)
  with the full path, and `Skill` (`extension`) with its slash name.
  Keep the workspace path relative to the selected Project in pending,
  failed and confirmed messages, including notes. Keep a typed path plain.
  Reading a file or folder reference never contacts the computer.
  Use that same skill label in pending messages, retries and confirmed
  quote notes. Keep the bound workspace, scope and path, even if the current
  project list now returns a different skill for that name.
  A literal slash command stays plain text. Reading either
  form never runs a workflow or requests access.
  Match the editor’s `PrimaryContainer` fill and `OnPrimaryContainer` symbol and text.
  Keep the selected computer name or whole artifact title from the message
  through sending, retry and reload, including when a quote note contains the
  reference. A whole artifact stays distinct from a file attachment and a
  quoted passage, even with the same name.
  Leave line spacing and adjacent prose clear when a long label wraps. Keep
  the editor’s normal line breaking so a short label can move with its symbol.
  A reference can stand alone. In the message and the user's note, tap a
  linked type or name to open that exact item, even among repeated names.
  Chats and artifacts open in the conversation's native navigation. Projects
  and computers open their signed-in pages. Opening a computer never starts
  a remote session, loads Chrome profiles or changes a choice. Back returns to the reading
  position with the draft intact. Keep the snapshot readable when the item
  is unavailable. Leave templates, paths, skills and typed lookalikes as text.
  Keep originating turns in the source row. Show unsupported or malformed parts as `bodySmall`
  `OnSurfaceVariant` placeholders.
- **Voice message parts:** Make a voice-only bubble one play/pause button
  with one ripple and TalkBack action. The row owns the bubble padding
  (`184dp` standard width, `48dp` minimum height). Keep the user bubble shape,
  color and width limit. In a mixed message only the voice row plays audio.
  - Place `play` / `pause` beside a fixed voice pattern and a tabular
    `bodyMedium` time. Mark the played portion of the current clip in
    `Primary` with a gap to the remaining bars. The pattern represents
    playback progress and carries no recording amplitude data.
  - Show the known duration (`0:05`) or `Voice` until available. Keep the
    duration of recent locally sent recordings within the workspace session.
    Show elapsed time during playback and pause, then restore the total at
    completion. For multiple clips, display the current clip number and count
    instead. Let the row grow with text and shorten the pattern first.
  - Resolve private audio only on play. Follow the [media buffering
    delay](media-viewers.md#video-and-audio-playback) for the ring
    around the icon. Show `Can’t play audio` in place on failure and let
    the same action retry. Advance in document order, pause on background,
    departure or recording, and never display clip IDs or signed URLs.
- **Structured quote groups (feedback):** Group consecutive quoted items
  sharing a source inside the user bubble beneath a `bodySmall`
  `OnSurfaceVariant` heading:
  - `Suggestion` when paired with a valid For You suggestion context (showing
    snapshot title and optional rationale as literal text);
  - `Forwarded from “<title>”` for forwarded chat quotes (non-artifact);
  - `Quoted from <filename>` (artifact), `Quoted from an email draft` /
    `Quoted from a sent email` (mail), or `Quoted from your reply` (with count
    variants for multi-quote groups).
    Render each quote with a `2dp` RTL-aware `OutlineVariant` start border,
    `12dp` start padding, and selectable `bodyMedium` `OnSurfaceVariant` text
    (separating multiple quotes by `1dp` `OutlineVariant`; supporting LaTeX math
    on non-suggestion quotes), followed by the user's `bodyLarge` note and inline
    references. Shift borders, headings, and text to `OnSecondaryContainer` under
    Find highlights.

## Sent attachments

- For an annotated image, show only the marked PNG from the first frame.
  Use the rendered file as received. For older messages with two IDs,
  use the copy ID and replace the last extension with `.annotated.png`
  (keep a leading dot).
  Use this copy in the [attachment grid](composer.md#attachments), phone
  and detail-pane viewers, image details, sharing and permitted file actions.
  Show the same filename in summaries.
- If a file carries marks without a distinct copy ID, show only its filename
  in the message. Omit the image and file actions and exclude
  the message from link sharing.
- For any failed sent image thumbnail, keep the tile in place with a
  centered `refresh-cw` icon button labeled `Try again`. The rest of the tile
  still opens the [image viewer](media-viewers.md#image-viewer). Retry the
  same file regardless of its name. After the viewer loads that image,
  restore its failed thumbnail on Back, including when the user swiped
  from a neighboring image. Keep healthy thumbnails and pending reads.
  If access is revoked while sending, hide the staged image in both the
  bubble and viewer. Wait for fresh access before showing it again.
  Never show the unmarked original while loading or recovering.
- With a keyboard or D-pad, move focus to the image tile when retrying its
  thumbnail. If the attachment is no longer actionable on return from the
  viewer, focus its message until the user moves on. Touch returns only
  restore the reading position.
- For [one-run Gmail attachments](conversation-cards.md#one-run-gmail-attachments),
  show the wrapping filename in `bodyMedium` with `This run only` in
  `bodySmall` `OnSurfaceVariant`. Read them together as static text. Omit
  thumbnails, paging and file actions. The approval card stays independent.

## Reading and live history

- **Saved reading positions:** Remember the last message ID and viewport offset
  for up to 200 recently visited chats per local account and workspace; reopen
  at that position, or at latest if absent, evicted, or cleared on reaching the
  end, deletion, or access loss. Direct links, notifications, and search hits
  take priority (centering fitting targets or aligning tall targets to top) and
  highlight the target block for ~2 seconds (`SecondaryContainer` + `2dp`
  outline, `4dp` corners; moving accessibility focus without shifting scroll).
- **Cache-first & access revocation:** Show local history immediately
  (including background-saved replies while foreground refresh is pending),
  using the two-turn skeleton on cold uncached opens and
  [ongoing retry](../../../mobile/design/shared/state-and-feedback.md#automatic-retries). Sync
  validated snapshots and forward incremental updates while holding the visible
  anchor. Confirmed deletion or access denial immediately clears history and
  saved position (never overridden by stale saves or list omissions of hidden
  chats) and replaces the view with the access-lost message.
- **Refresh failures:** Retry quietly while a transcript is on screen. Only when
  the retries keep failing does a Snackbar say so and offer `Try again`, once for
  each run of failures.
- **Following vs. reading:** Follow arriving messages when already at the end;
  hold the viewport steady while scrolled up, selecting text, or using a menu.

### Live transcript motion

At the end of a settled transcript, fade new sends, replies, triggers, activity,
and completion rows in over `150ms` decelerating with a `10dp` upward lift
(`200ms` standard easing for existing rows shifting to make room outside
streaming; direct placement during streaming and on initial open, switch,
resume, resize, or reduced motion). Keep the Okou avatar/name steady when an
activity row hands off to the first reply. Opening or closing the earlier work
of a turn unfolds under its summary with the `disclosure` motion while the
summary stays in place; it snaps at reduced motion.

### Reading jump

Show at most one floating pill `4dp` above the transcript bottom (`8dp` above
any Snackbar; centered normally, `12dp` from end in compact height). Without a
composer to run behind, the transcript ends in a `24dp` fade when content
extends below:

| Priority         | Condition                                              | Action                                  |
| ---------------- | ------------------------------------------------------ | --------------------------------------- |
| `New reply`      | Unseen newer reply arrived while reading above the end | Jump to latest and clear once displayed |
| `View progress`  | Active run while more than `80dp` above the end        | Jump to active progress at the end      |
| `Back to latest` | Otherwise more than `80dp` above the end               | Jump to end of transcript               |

Icon-only `Back to latest` is a `48dp` circle (`20dp` `arrow-down`);
labelled pills are `>= 48dp` tall (`labelMedium`, `16dp` icon). Both use the
flat, borderless [floating surface](../../../mobile/design/shared/components.md#floating-controls)
(`FloatingControl` fill, no edge or shadow), like the chat's
floating Back and `⋮` controls. Fade in/out over `150ms`,
dropping action/semantics immediately on exit. The jump
glides to its place, and sending from an older position brings the transcript
to its end with the message ([Motion](../../../mobile/design/shared/motion.md#sending-a-message)).

## Automatic read

When foregrounded and the latest known reply actually displays on screen
(including cached history covering the unread timestamp), optimistically clear
the unread dot, Unread list entry, and Project unread count immediately and
acknowledge that exact boundary in the background using bounded retry (never
marking read on skeletons, old messages, stale cache, or offscreen replies).
Preserve later unseen arrivals independently. A manual `Mark as unread` takes
precedence over older auto-read requests and pauses auto-read for that visit,
resuming normally on the next visit. Unconfirmed auto-read failures revert
silently.

## Run activity and turn summaries

Each manual message starts a visible turn (including follow-ups to active
runs); automation triggers start a turn on delivery. Keep each turn's latest
reply and [saved workflow recaps](conversation-cards.md#workflow-recaps) visible.
Collapse other earlier replies into an expandable timeline.

When a run finishes successfully, show its final reply and actions below any
trailing follow-ups sent before the reply but confirmed afterward. Stop at
the first follow-up sent after the reply. Keep the original order while the run
is active or if it fails or stops.

### Reply identity

The `28 × 28dp` Okou avatar (corners at `0.3×` its size, the shared brand
texture, and the character cropped so its head and green collar fill the tile)
stands alone on the line above the reply, `8dp` over its text. No name label
sits beside it; the avatar keeps the accessible name `Okou` for TalkBack. The
avatar shares its line with the turn's work summary when there is one, and with
the activity row while a run
is queued or working (unless visible reply actions sit between them). The line
stays `28dp`: the summary's `48dp` touch target overflows it by up to `10dp`
above and below, so the avatar never shifts between phases. Play the gentle 8s
idle animated avatar on the latest assistant reply group (queued, working,
replying, and after normal completion) while visible and at rest, pausing while
the transcript is actively scrolling, off-screen, or backgrounded, and holding
static under reduced motion. Keep playback continuous across waiting-to-reply
and completion handoffs while earlier reply groups stay static (including during
share selection). Use static crossed eyes on failure and a surprised expression
when stopped (retaining the identity row and terminal avatar with the failure
card or the paused card `8dp` below even if a run ends before its first reply).
The paused card reads `Run paused — resume anytime.`

### Activity and Stop

Show `Waiting to start` below accepted messages awaiting a run (keeping the Okou
header continuous across waiting → active), then refresh task activity summaries
roughly every 15s while visible (falling back to `Working…` or `Replying…`).
During a steer while a run is active, move activity below the latest steer while
keeping the prior turn's summary above it.

- **Activity row geometry:** `>= 24dp` height (the avatar's `28dp` line when
  they share it), `16dp` status slot (`clock` for queued; when active,
  the animated thinking logomark in a slowly cycling brand
  palette—amber/coral, coral/pink, blue/light blue, teal/lime, `1.44s` hold and
  `0.56s` blend—with a `1.4s` breathing brush-stroke ink and a sheen sweep every
  `5.6s`; held still in amber at reduced motion and paused
  offscreen/background), `8dp` gaps, and single-line `bodyMedium`
  `OnSurfaceVariant` status.
- Keep `24dp` optical clearance from the final visible activity, stopped status,
  failure card border, reply actions, or completion footer to the composer
  frame. Stop stands only in the composer's send position; see [Stop
  outcomes](composer.md#queue-and-stop).
- When a stop cannot be confirmed, a [banner](../../../mobile/design/shared/components.md) over the
  composer reads `Stopping has not been confirmed.` with `Check status` and
  `Stop again`, and leaves once the run settles.

### Summary and timeline

Count saved workflow cards and their confirmation as one reply.

| Visible replies this turn | Summary row                                                                                                                                           |
| ------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| Zero                      | Omit; use activity, pending, or failure feedback.                                                                                                     |
| One                       | Static `>= 32dp` summary beside the avatar, above the reply (`Working` / `Completed` or elapsed duration).                                            |
| Two or more               | Expandable [inline text action](../../../mobile/design/shared/components.md#inline-text-actions) showing duration + step count (collapsed by default, restored per turn). |

Format execution duration excluding pre-start queue wait
(`Working for 1 min · 1 step`, `Worked for 1 min 24 sec · 2 steps`; omit step
count for single replies; round to seconds under 1 hour, minutes above, up to
two units). One `16dp` `hourglass` in `OnSurfaceVariant` leads the
summary in every phase; the phase stays in the label and the state description.
The label is `bodyMedium` `OnSurfaceVariant`;
an expandable summary ends in one `16dp` chevron that turns `90°` to point down
while open (`disclosure` motion, snapped at reduced motion). Expanded earlier
replies render chronologically in `bodyMedium` `OnSurfaceVariant` (`16dp` gaps)
beside a `1dp` rail in `divider` at `80%`, drawn under the avatar's center
(`14dp` from the start edge) with the steps indented `28dp`. Confirmed
completion clears unmatched streaming previews; failure or stop keeps partial
text visible.

### Completion and follow-ups

On normal completion, show a `>= 24dp` finish row (`24dp` optical gap after
final content or reply actions): one of the shared mobile finish phrases with
the localized completion time (serif italic `bodyMedium` in `OnSurfaceVariant`
at `80%`) on the reply's text edge, then a `1dp` rule in `divider` at `40%` to
the end (`8dp` gaps).

The suggested next message stands in the empty [composer](composer.md), never in
the transcript. Fetch it once per eligible reply and retain it in the workspace
[process-memory cache](../../../mobile/design/shared/state-and-feedback.md#data-patterns), so
reopening offers it at once and its arrival never moves the conversation. Remove
the completion footer as soon as the next send, queued trigger, or turn starts.

Keep the finish row but omit the suggested reply when the latest completed
turn contains an [Options card](conversation-cards.md#options-preview-and-confirmation),
including one in a collapsed earlier message. A fixed suggestion could name
the wrong choice after the reader switches previews. Do not request or show
one, even from cache or a late response. The card's own actions still use
the selected choice. Examples and links that stay ordinary text or code do
not suppress suggestions. The next eligible turn can offer one again.

## Failed replies and recovery

Place one outlined failure card (`Surface`, `1dp` `OutlineVariant`, `12dp`
corners, `16dp` horizontal / `12dp` vertical padding, `8dp` below turn content)
at the end of a failed turn. Its heading leads with a `16dp`
`circle-alert` glyph in `OnSurfaceVariant` on the title's first line (`10dp` gap, no
tile), a clock (`clock`) when the run only ran out of time, budget or length
and can go on, the title in `bodyLarge` Medium and the description in `bodyMedium`
`OnSurfaceVariant` `2dp` below. Place it at the end of
the turn, exposing actions only on the latest recoverable turn while
keeping historical reasons readable. Format account, usage, and balance facts
with the [shared read-only detail card](../../../mobile/design/shared/components.md#read-only-detail-cards)
stacking rule (`< 312dp` or `> 1.3×` font scale). Use a `250ms` static skeleton
(`Loading recovery options…`) on cold server-backed recovery reads, refreshing
details in place when returning to the chat. Every action is a neutral
`OutlinedButton` (`8dp` wrapping gaps), in the order `Switch model`, `Retry` or
`Continue`, then the usage reset.

On Google Play, an insufficient-credit failure shows the reason and keeps
read-only balance access. Omit purchase instructions and checkout addresses
from system errors, including past failures. Keep agent replies intact.

| Confirmed failure                                      | Guidance and available actions                                                                                                                                                              |
| ------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Execution timeout / Reply length limit                 | Explain limit; keep produced content and offer `Continue`.                                                                                                                                  |
| Run storage full / Run out of memory                   | Explain interruption; keep content and offer `Retry`.                                                                                                                                       |
| Sandbox DNS readiness failed                           | Offer `Retry` in the same chat. Keep the selected model.                                                                                                                                    |
| Codex temporarily unavailable                          | Explain temporary issue; `Retry` in the same chat.                                                                                                                                          |
| Model rate limit, timeout, provider error, interrupted | Explain condition; offer `Retry` or `Switch model`.                                                                                                                                         |
| Selected model unavailable or restricted               | Offer `Switch model`; expose `Retry` once an eligible replacement saves.                                                                                                                    |
| Usage limit on model account                           | Show affected account, known renewal times, and eligible reset count; offer `Switch model` or (Codex-eligible) `Reset usage and continue` (Google AI offers `Continue` without paid reset). |
| Provider out of quota / Credential expired             | Explain condition; show `Open Subscriptions` (returns directly to the chat and preserved draft on Back).                                                                                    |
| Okou credits insufficient                              | Show known balance and offer `Open Credit balance`.                                                                                                                                         |
| Claude terms required                                  | Offer `Open Claude` via [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links).                                                                                                |
| Conversation/context length limit                      | Explain limit and offer `New chat`.                                                                                                                                                         |
| Oversized input or image / Safety refusal              | Explain constraint; keep composer available for revision.                                                                                                                                   |
| Claude or Google account verification required         | Explain required provider verification (Google instructs opening Antigravity with the same account; no automatic retry).                                                                    |
| Generic failure, including internal auth errors        | `This run couldn’t finish` — `Send “continue” here to ask Okou to pick up where it left off.` No recovery button.                                                                           |

`Retry` and `Continue` send one continuation through ordinary send/queue while
preserving the user's draft. `Reset usage and continue` confirms account and
single-credit consumption via the shared confirmation dialog, uses an
idempotent per-account key (`Check original reset` / `Checking the original
request…` on uncertain outcomes, never consuming more than one allowance), and
sends a continuation only if no newer message superseded the turn (else shows
`Usage reset. Sent messages will continue as usual.`).

## Reply actions

Show one wrapping action row at the end of each display turn whenever at least
one action is available (including pending cold Credit usage; omitted during
Share selection and on non-ended bare user-only steers; shown under a standard
Okou header on ended textless completed turns when actions exist). Order: **Copy
reply**, **Share reply**, **Good response**, **Bad response**, **More reply
actions**, and **Credit usage**. The `⋮` menu holds **Fork from here** and
**View run logs** (only when Developer options debug access is enabled for the
workspace and the turn has a run ID); it is left out when neither applies.

Keep all eligible actions in place while the Share reply, Fork, Bad response
or Credit usage panel opens and closes. Once a panel is requested, ignore
further reply actions across the chat until dismissal, including while the
share preview prepares.
Restore keyboard focus to the initiating action when returning to the chat.
Only conversation-wide Share selection hides the whole row for sharing.

- **Compact pitch exception:** Extra-small `IconButton` controls
  (`copy`, `share-2`, `thumbs-up`, `thumbs-down`, `ellipsis-vertical`—`32 ×
32dp` visual circles with `16dp` glyphs) and Extra-small pill `TextButton`
  (`16dp` `paid` + tabular `labelMedium` count for Credit usage), all in
  `Placeholder` gray, sit at a **`32dp` horizontal
  pitch** (`0dp` horizontal gap, `4dp` vertical wrap gap, `8dp` start outset
  aligning the first glyph to reply text) while preserving `48dp` vertical touch
  targets ([spacing
  exception](../../../mobile/design/shared/foundations.md#spacing-shape-and-accessibility) and
  [color exceptions](../../../mobile/design/shared/foundations.md#color-exceptions)). Leave `8dp`
  above after content (`0dp` directly under a synthesized Okou header) and
  `24dp` optical clearance below to activity, completion, or composer.
- **View run logs:** Opens the run debugger URL via
  [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links), updating
  immediately when debug visibility toggles in
  [Developer options](developer-options.md).
- **Copy reply** copies the rendered reply, including tables, image
  descriptions, permitted links and [inline Options
  text](conversation-cards.md#options-preview-and-confirmation). A new copy
  request supersedes any pending reply, table or code copy. Show `Reply copied`
  on Android 12L and earlier (system feedback on Android 13+), or `Couldn’t copy
reply.` on clipboard failure. After a successful copy the glyph shows a check
  for `1.5s`.
- **Share reply:** Opens the fixed-selection
  [Share preview](sharing.md#conversation-sharing) with the persisted reply and
  its preceding shareable prompt.

### Fork from here

Shown on the last persisted text reply of each display turn (hidden while local
drafts restore, and excluded on streaming, error, or status-only turns). Opens
the [fork composer](composer.md#reply-forks). The resulting forked chat shows
`Forked from <chat title>` with `git-branch` above its first message, jumping
to and highlighting the exact source output when accessible (static label if
unavailable).

### Selection quote and fork

On completed, non-error replies when the composer is editable outside share
mode, place `Quote` (when the draft accepts quotes) and `Fork` (when forkable)
in Android's native text-selection menu immediately after native `Copy`—ahead
of `Select all` and third-party text-processing actions—without replacing or
overlaying the system toolbar (leaving any platform Smart Selection primary
assist action first when present). Exclude Markdown card headers (language and
`Table` labels), Mermaid source toggles and unavailable notices, and code
truncation footers (`Showing 12 / N lines`, `View full code`) from selected,
copied, and quoted text while preserving body text, table cells, and code or
expanded source selection. Strip invisible color-swatch joiners and trim
whitespace; omit empty selections and leave Compose's default menu order
untouched when no normalized selection exists. Pair message/range metadata only
when the selection matches uniquely. `Quote` appends a
[quoted passage](composer.md#quoted-passages) and focuses its note; `Fork` opens
the fork composer prefilled with that quote.

### Response feedback

Keep the two rating toggles together. Show them once per run, under the latest
turn with reply content, as soon as the run has a saved nonempty response.
An additional instruction can move the controls to a new reply without
changing the rating or closing an open form. A status alone does not move
them. Keep feedback private and outside shared conversations.

Read ratings together once per visit when the conversation has a saved reply.
Keep the controls in place and preserve the [toolbar
colors](../../../mobile/design/shared/foundations.md#color-exceptions) and any confirmed selections
while waiting. Disable both toggles on every reply, including new arrivals, and
disable form submission until this visit's read succeeds. Reading ratings never
blocks the conversation. If the read fails, dim the icons and show
`Couldn’t load feedback.` in a Snackbar.

Leaving ends the read and dismisses feedback Snackbars. Reopening the chat
starts a fresh read after any pending save or removal for that chat settles.
Pending writes do not block other chats. Keep an open form's input across
a refresh and allow editing and cancellation while waiting for ratings.
Only a pending submission freezes the form.

- `Good response` saves immediately. Selecting the checked rating again
  removes it. Switching to good clears the previous reasons and comment.
  For changes made directly from the toolbar, show progress in the action slot
  and announce `Saving…` on that toggle. Keep the checked circle visible on
  every confirmed rating while the controls are disabled, including on other
  replies. If the action fails, keep the last confirmed selection and show
  `Couldn’t save feedback.` in a Snackbar.
- `Bad response` opens the [shared mixed form](../../../mobile/design/shared/components.md#mixed-form-sheets)
  titled `What could be better?`. Wrap multi-select chips under `Reasons (optional)`
  in this order: `Inaccurate result`, `Didn’t follow instructions`, `Incomplete content`,
  `Poor formatting`, `Too slow or stuck`, `Other`. Follow with the multiline
  `Additional feedback (optional)` field and a character count up to 2,000.
- `Cancel` or dismissal leaves the existing rating unchanged. `Submit feedback`
  accepts even an empty form. Follow [editing and
  saving](../../../mobile/design/shared/state-and-feedback.md#editing-and-saving) while submitting.
  Close on confirmation. On failure show `Couldn’t save feedback.` above the
  actions and keep the form editable with all input intact.

### Credit usage

Show settled usage once per run at its last eligible display turn (batching
visible ended runs, showing confirmed zero). On a cold read, reserve a blank
non-interactive `72dp`-wide slot (no skeleton) and fade the total in over
`150ms` decelerating when loaded (or release width silently on empty/failed
reads without shifting row height or sibling icons; drop the row if no other
actions remain). Reuse cached totals immediately from
[process memory](../../../mobile/design/shared/state-and-feedback.md#data-patterns). Tapping opens
the shared adaptive panel titled `Credit usage` with `Total credits` and
grouped breakdowns (grouping default/preset model keys under `Okou`, using
[read-only stacking](../../../mobile/design/shared/components.md#read-only-detail-cards)).

## Find messages

Opens via the standard [250ms
slide-over](../../../mobile/design/shared/motion.md#page-transitions-and-predictive-back) (clipped
to the detail pane on wide windows; predictive Back returns to the chat while
keeping Workspace Search priority on wide windows when both are open). Uses the
`56dp`-minimum integrated [Find search
pill](../../../mobile/design/shared/components.md#search-bars-and-filters) (`720dp` cap) above
`16dp`-inset [segmented list
rows](../../../mobile/design/shared/components.md#list-rows-and-segmented-lists).

- Searches the loaded chat snapshot (user and Okou text, displayed quotes,
  suggestion summaries, notes, inline reference titles, earlier replies, alt
  text, filenames) case-insensitively after IME commit; an empty field browses
  sent requests (labeling attachment/reference-only prompts by type).
- Groups results by local calendar day newest-first (`Today`, `Yesterday`,
  localized month/day, year when different, trailing `Date unavailable`),
  showing local clock time in `bodySmall` and bolding matches. Empty states:
  `No messages to search` / `No matching messages`.
- Tapping a hit slides the highlighted target block forward over Find results
  (expanding its turn if collapsed); predictive Back returns to Find results
  (restoring query, scroll, and focus), then to the chat. Missing hits stay in
  place with `This message is unavailable.`.

## Conversation resources

Opens from the `⋮` overflow via [250ms
slide-over](../../../mobile/design/shared/motion.md#page-transitions-and-predictive-back) (`768dp`
cap) using [segmented list
groups](../../../mobile/design/shared/components.md#list-rows-and-segmented-lists) (`40dp` leading
tile, `24dp` trailing icon) in section order: `Artifacts` (newest-first with
tail pagination and the same [live updates](artifacts.md#artifact-catalog) and
[artifact actions](artifacts.md#favorites-and-deletion) as the directory), `Origin`,
`Previously triggered workflows`, and `Related chats`. Display persisted
per-chat cache immediately and sync on open. Show full empty only when every
section is confirmed empty (`No artifacts yet` if only Artifacts is empty);
report section refresh failures on confirmed content via the Resources Snackbar
without discarding existing rows. Returning from a preview restores the opening
artifact's position. Keyboard navigation also restores focus to that artifact
(or the nearest surviving row / Back button if removed).

The workflow section reflects earlier triggers in the conversation. A
workflow can remain here after its automation is removed. When a workflow
is created in this chat, refresh the visible section using only those
earlier references.

## Chat automations

In an existing chat, `⋮` → `Automations` opens a
[detail page](../../../mobile/design/shared/motion.md#page-transitions-and-predictive-back)
with Back and the title `Automations`. Keep the list pane on wide screens.
Show only the signed-in member's rules that deliver to this chat, including
paused rules and those that have never run. A chat watched by a trigger may
differ from the delivery chat.

Group by workflow in server order. Use the workflow name as a heading and
the [automation row](workflows.md#automations) for each rule, including the
last run when available. Back the per-chat list with the
[ten-minute memory cache](../../../mobile/design/shared/state-and-feedback.md#catalog-memory-cache),
loading only while the page is open. A remote rule change invalidates the
affected chat's cached list. Reconnecting invalidates all cached chat lists.
Keep the open list visible during refresh and read closed chats only when
reopened. Recheck connection status for rules that depend on a connector
when the connection or account access changes.

Keep confirmed rule status, edits, binding
moves, and deletions synchronized across Chat automations, workflow detail, and
the workflow directory (removing deleted rules or unavailable workflow groups
immediately while keeping system rules and unrelated rule edits intact). Show
the full-page empty state when no rules deliver here.

- `View rule` opens the workflow's Automations tab at that rule for management
  and connection recovery. Back returns to the originating row, then the
  original chat with its draft and reading position intact.
- `Run now` submits a single run, even when paused. Keep the action in place
  while pending. Confirm queueing with a Snackbar. Leave schedule and status
  unchanged. Follow progress in the existing conversation and queue. When
  submission is uncertain, direct the user to check the chat before retrying.
  Show failures before queued confirmations when several runs finish together.
  Keep readable rules visible after a rejection. Remove a missing rule while
  refreshing the list. Only loss of access to the chat clears the whole list.
- System-managed rules are read-only.

## Verification

- Compare a folder-only message and a mixed message with a long file path
  before and after retry. Check the same names and types after a draft
  edit on another device, including when the computer is disconnected.

- Compare the selected template with the pending, rejected and delivered
  bubbles, both on its own and beside another reference with the same name.

- Verify explicit Report and chart-only messages after reload, including
  mixed languages, wrapped labels, light/dark themes and large text.

- Reopen an annotated message with its original cached. Check loading,
  failure, retry, restored preview, keyboard focus and export. Swipe to
  a file with a failed thumbnail, then return to the restored tile. Also
  verify recovery after opening an animated image and an SVG. Beside a
  one-run Gmail file, open a same-name upload and verify paging skips the
  restricted file.

- Compare ordinary and referenced lines, repeated names, mixed scripts,
  long paths and notes under selection and Find across workspace palettes
  in light and dark modes. Check TalkBack link actions, copy, Back and
  read-only sharing at narrow widths and large fonts. Tap next to a wrapped
  link and long-press its name to check that neither opens the target.
- Check sent voice playback from the time and icon, pause, resume, delayed
  buffering, failure, clip advancement and replay. Verify mixed text stays
  selectable, sharing stays read-only and the row fits in both themes at `320dp`
  with `200%` text.
- Check that More lists the available tools followed by `Manage chat` when
  applicable. Verify the quick actions fit or switch to rows with long labels or
  large text. Check that dismissing management returns to the conversation and
  that a pending chat action does not disable the tools.
- Switch Options previews and reopen the chat. Verify the completion mark stays
  visible without a suggestion, then check a plain reply can offer one.
- Verify `New chat` → confirmed chat promotion without flicker, Project subtitle
  truncation, model-change captions, and day labels across yesterday and today.
- Verify transcript visual details in light and dark: user bubble inset and fill,
  attachments above the bubble, the avatar-only reply header, the thinking mark
  (and its still amber state at reduced motion), work summary chevron and rail,
  and the finish divider.
- Verify saved reading positions, `New reply` / `View progress` / `Back to
latest` jump pills, auto-read boundary races against manual mark-unread,
  late-confirmed follow-up ordering, and access-loss history clearing.
- Verify turn timelines, completion mark, the cached suggestion in the composer,
  failure recovery cards (Codex idempotent reset, Google AI renewal display),
  compact `32dp` reply action bar and its copy check, response feedback (live
  reply movement, reopen reads, cancellation, failure), and selection
  `Quote`/`Fork`.
- Verify Find date grouping, Conversation Resources focus return, and Chat
  automations (paused never-run rules, `View rule`, `Run now`, cross-view sync)
  across narrow/wide screens, light/dark, RTL, and `200%` font scale.
