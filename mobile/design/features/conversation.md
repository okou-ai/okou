# Conversation

Rich reply content rendering (Markdown, math, tables, inline media, code,
diagrams, and HTML preview) is specified in
[Conversation content](conversation-content.md). Inline links and action cards
live in [Conversation cards](conversation-cards.md), email review in
[Mail review](mail-review.md), and conversation snapshots in
[Sharing](sharing.md#conversation-sharing).

## Transcript and app bar

The conversation transcript runs edge-to-edge behind floating header controls at
the top and the [composer](composer.md#input-layout) at the bottom so content
owns the viewport. Share selection mode switches to opaque chrome.

- **Transcript geometry:** Center the transcript in a readable column (`760dp`
  max width on Android, `760pt` on iOS) with `20`-unit side margins, `24`
  between turns, and `8` between messages of the same speaker, top-aligned when
  short. Assistant reply text, reply actions, and completion dividers sit `6`
  units inside the avatar's leading edge; the Okou avatar and framed blocks
  (cards, tables, code blocks, diagrams, and media galleries) keep the `20`-unit
  page margin.
- **User bubbles:** Render user messages end-aligned in `gray-200` with `16`
  chat corners, up to `85%` column width, and `14` inset on every side. Sent
  attachments stand end-aligned above the text bubble without a bubble fill, `8`
  apart (see [Voice message parts](#structured-feedback-and-inline-references)
  for voice-clip placement). Bare `http(s)` web addresses in the user's own text
  open like links in a reply. Assistant replies span the full column width.
- **Pending send & failed delivery:** After a `2s` delay so fast sends stay
  calm, a send in progress shows a leading circular spinner before the user
  bubble (on Android, `14dp` in a `16dp` slot `8dp` before the bubble centered
  on its first line). A send whose delivery failed or could not be confirmed
  displays a failed-delivery caption beneath the bubble (`Not sent` on Android;
  `Message not sent. <reason>` on client rejection or `Delivery not confirmed`
  on unconfirmed outcomes on iOS) with `Check and retry`.
- **Day labels:** Name a new calendar day on a centered `serif` italic label
  between two horizontal rules above its first message. Name `Today` only after
  a visible `Yesterday`; a chat that begins today shows no date.
- **New Chat welcome:** Center the `56`-unit Okou avatar over one of the
  rotating shared mobile new-chat greeting taglines (7 without a first name, 16
  with a first name when the account has one), drawn anew for each new chat with
  no supporting text. Lay the entire tagline out as a single native centered
  heading paragraph (preserving native word spacing, balanced/heading line
  breaks, UAX #14 punctuation rules including `\u00A0` before French `?`,
  mixed-script baseline alignment, Dynamic Type / `200%` font scaling, and
  RTL/BiDi), and animate locale-segmented word units in over `720ms` (`70ms`
  stagger, capping total stagger span at `560ms` for taglines over 8 segments,
  settling to direct native rendering with zero active layers or filters at rest
  and immediately under reduced motion). Show the
  [composer](composer.md#input-layout) independently of transcript load state.

### Platform differences (Transcript and app bar)

- **Android:**
  - **App bar:** Uses a small Material 3 `TopAppBar` on the page color with no
    divider: a round [floating control](../shared/components.md#floating-controls)
    for Back at the start, a single-line `titleMedium` (`17/22sp` SemiBold,
    `0sp` tracking) title and optional subtitle starting `12dp` after Back, and
    end actions (`Queue` when non-empty, then the round floating `⋮` overflow,
    `ellipsis-vertical`, listing `Share chat` when the chat has something to
    share and the shared [`Manage chat` panel](inbox.md#manage-chat) when chat
    actions exist, followed by a separator and the open chat's own tools—`Find
    messages`, `Chat resources`, `Automations`, and `Open browser`, opening the
    chat’s Cloud Browser session via the
    [authenticated in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
    or Custom Tabs fallback; pin, read state, mute, and archive live inside
    `Manage chat`). Back and `⋮` stand on the page's
    `20dp` side margin. The bar has no ground of its own: the transcript runs
    behind the bar and composer and
    [dissolves there](../shared/layout-and-navigation.md#app-bars) with no blur.
  - **Title & Project subtitle:** Untitled chats and New Chat both show
    `New chat` so promoting a new chat never flashes placeholder copy; keep the
    top bar, transcript, and composer mounted across promotion. Live in-place
    title changes use the
    [200ms vertical crossfade](../shared/motion.md#in-place-transitions). A chat
    in a Project names it below the title in `bodySmall` `OnSurfaceVariant` on
    one ellipsized line before the end actions (omitted in Share mode and For
    You; the model stands in the [composer](composer.md#per-chat-settings)).
  - **Transcript top offset & New Chat greeting:** The first item starts `24dp`
    below the top bar. Hide the New Chat greeting as one unit when the composer
    and keyboard leave too little room to show it whole.
- **iOS:**
  - **Titleless glass header:** Floats over a `.soft` top scroll-edge blur with
    no inline title bar. Show the leading `44pt` Liquid Glass `menu` button
    (`Open sidebar`, with the unread dot when needed) only when the list is
    hidden. Chats opened from For You keep their `chevron-left` back action.
    Keep the trailing `44pt` Liquid Glass `…` overflow menu titled with
    the chat name (`Pin chat`/`Unpin chat`, `Share chat`, `Rename`, `Move to
    project`, `Status` submenu, `Mute chat`/`Unmute chat`, `Mark as unread` when
    unmuted, `Archive chat`/`Unarchive chat`; pin reordering via `Move up`/
    `Move down` lives in [Inbox row menus](inbox.md#row-gestures-and-menu)
    only).

### Trigger sources

Messages originating from automations, other chats, or external integrations
identify their source above the user bubble. Show only confirmed delivered
triggers (queued triggers live in Queue on Android; skipped triggers show no
row). Keep the bubble for visible body, summary, attachments, or references;
show the source row alone when all are absent.

- **Android:** End-align the source caption above the user bubble (up to `85%`
  column width, `16dp` icon, `6dp` gap, `labelMedium` `OnSurfaceVariant`). Keep
  source title and generated trigger summary on separate single lines with full
  TalkBack labels; navigable sources end in a `16dp` `chevron-right`. A message
  from another app leads with that app's mark in its own colors (Discord,
  WeChat, Feishu, Lark, Teams, Telegram, iMessage); the single-color GitHub and
  Slack marks take the label's color. WhatsApp and unknown apps keep the
  `message-square` glyph.

  | Source                    | Presentation and destination                                                                                                                                           |
  | ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
  | Scheduled workflow        | `Scheduled trigger`, `Loop trigger`, or `One-time scheduled trigger` + workflow name; opens automation detail.                                                         |
  | Manual run or debug       | `Manual trigger` or `Debug trigger` + workflow name (user-typed slash commands stay ordinary messages).                                                                |
  | Workflow event            | `Event trigger` + workflow name (mail, GitHub, Calendar, Forms, Meet, Notion, webhooks) with event subject/result in the bubble; opens workflow source detail.         |
  | Another conversation      | `From chat` + title; opens originating turn. For forks, see [Fork from here](#fork-from-here).                                                                         |
  | External messages and MCP | Names integration/client and conversation (Slack, Discord, WeChat, Feishu, Lark, Teams, Telegram, GitHub, SMS/WhatsApp, MCP), opening a permitted link when available. |
  | Historical or unavailable | `Workflow trigger` + summary when type is missing; static when unavailable (transient Snackbar if navigation fails).                                                   |

- **iOS:** Displays a compact end-aligned origin badge above the user bubble
  with a brand-colored source icon asset (or Lucide glyph), the source title,
  and a trailing disclosure chevron or external-link arrow when navigable.

### Model changes

Show a model change between consecutive distinct confirmed Runs as a one-line,
end-aligned `labelMedium` / caption `OnSurfaceVariant` label with a `16`-unit
`sliders-horizontal` glyph (`6` gap) over the message that starts the changed
Run, above any trigger source. Omit the first Run, same-Run follow-ups,
rejected/unconfirmed inputs, and transitions across unannotated legacy Runs.
Treat built-in default aliases as one `Okou` selection; display catalog names
(falling back to identifier if unavailable).

| Confirmed change                          | Copy                                                                                              |
| ----------------------------------------- | ------------------------------------------------------------------------------------------------- |
| Different model                           | `Model: <model>`, including Fast suffix (`· Fast` on iOS; Fast or Ultrafast suffix on Android)    |
| Same model, entering or leaving Ultrafast | `Speed: <speed>` (`Ultrafast`, `Fast`, or `Standard`; currently implemented on Android)           |
| Same model, fast mode toggled             | `Fast mode on` / `Fast mode off`                                                                  |

Changing the model while a Run is active leaves the transcript alone; the
control that changed it already shows the choice. Reasoning effort alone creates
no transcript notice.

## Structured feedback and inline references

- **[Inline references](../shared/foundations.md#inline-references):** Keep
  adjacent prose and references in a single selectable paragraph, showing the
  literal snapshot even for URL- or Markdown-like names, with bound items
  preserving their saved target identity (including bound skills keeping their
  workspace, scope, and path; saved Chrome profiles joined by `" · "` in
  selection order appear in composer drafts on both platforms and in sent
  messages on Android even when a computer is offline). Reading a reference
  never contacts a computer, starts a remote session, loads Chrome profiles,
  runs a workflow, or requests access. Literal typed lookalikes stay plain text.
  - **Android:** Matches the editor’s `16sp` text and `24sp` line height in
    ordinary user bubbles and quote notes, scaling the `18dp` symbol with the
    actual text size on a `PrimaryContainer` fill with `OnPrimaryContainer`
    symbol and text. Distinguishes `Chat` (`message-square`), `Project` (`folder`),
    `Computer` (`monitor`, including saved browser profile names separated by
    middle dots), `Artifact` (`file-text`), `Template` (`presentation`),
    workspace `File` (`file-text`) or `Folder` (`folder-open`) with the full
    path relative to the selected Project, and `Skill` (`puzzle`) with its
    slash name. Whole artifacts stay distinct from file attachments and quoted
    passages even with the same name. Leave line spacing and adjacent prose
    clear when a long label wraps, keeping normal line breaking so a short label
    can move with its symbol; a reference can stand alone. In the message and
    the user's note, tap a linked type or name to open that exact item even
    among repeated names: chats and artifacts open in native conversation
    navigation, projects and computers open their signed-in pages, and Back
    returns to the reading position with the draft intact. Keep snapshots
    readable when unavailable; leave templates, paths, skills, and typed
    lookalikes as text; keep originating turns in the source row; show
    unsupported or malformed parts as `bodySmall` `OnSurfaceVariant`
    placeholders.
  - **iOS:** Renders inline references inside sent user messages and quote notes
    as iconless Medium-weight text over a quiet `muted` fill (no icon, localized
    type label, or vertical rule; workspace files and computers prefixed with
    `@`, skills with `/`, omitting saved Chrome profiles in sent messages),
    keeping `http`/`https` links, chat, and Project references directly tappable
    to navigate while displaying other saved snapshots inline.
- **[Templates](composer.md#templates) (Android):** Currently implemented on
  Android. Keep the submitted title visible in the message or quote note through
  delivery, retry, and reopening even after a catalog entry disappears. Keep
  settings and preview addresses out of the paragraph. Reading a template never
  opens its preview or starts a task.
- **Visualization choices (Android):** Currently implemented on Android. Below
  the message, wrap the selected output and chart names in a compact `bodySmall`
  line in `OnSurfaceVariant` using the [composer labels](composer.md#visualization)
  in selection order. Keep the summary from the submitted message while sending,
  on failure, and in history; changes in the local draft leave the message
  unchanged. Show only recognized choices, never private instructions or an
  older automatic report default, and omit the entire row when there are no
  explicit choices.
- **Voice message parts:** Play sent voice recordings sequentially in document
  order using the shared voice clip pill (`245 × 48` full capsule with `22`
  fixed waveform bars for sent messages; `136 × 44` compact `12`-radius pill
  with `7` bars in composer drafts). The whole pill is one play/pause button
  with play/pause disc, uniformly pitched progress-only waveform (carrying no
  recording amplitude data, marking the played portion in the shared purple
  `VoiceProgress` role over muted remaining bars), and tabular duration (`0:05`,
  elapsed while playing or paused, total restored at completion, or `–:––`
  until known).
  - Resolve private audio only on play, follow the
    [media buffering delay](media-viewers.md#video-and-audio-playback) for the
    loading indicator, advance clips in document order, pause on background,
    departure, or recording, and never display clip IDs or signed URLs.
  - **Android:** Renders sent voice clips inside the `gray-200` user bubble
    (`14dp` inset) as a `245 × 48dp` full capsule pill on `CardFill` (in a
    mixed message only the voice pill plays audio; while buffering, swaps the
    play glyph to `hourglass` inside the disc). Keep the duration of recent
    locally sent recordings within the workspace session; let the row grow with
    text and shorten the pattern first; on failure swap the disc glyph to
    `circle-alert` (exposing `Can’t play audio` and, for multiple clips, the
    current clip number and count in TalkBack state descriptions) and let the
    same action retry.
  - **iOS:** Renders one sequential voice player pill outside the text bubble
    backed by the native system media player—using the `245 × 48pt` full pill
    for voice-only messages and the `136 × 44pt` compact pill when mixed with
    files or text—advancing sequentially through clips in the same message and
    pausing when leaving or recording.
- **Structured quote groups (feedback):** Group consecutive quoted items sharing
  a source inside the user bubble beneath a muted source heading, rendering each
  quote with a `2`-unit RTL-aware leading border, `12` start padding, and
  selectable muted text followed by the user's note and inline references.
  - **Android:** Uses `bodySmall` `OnSurfaceVariant` headings: `Suggestion` when
    paired with a valid For You suggestion context (showing snapshot title and
    optional rationale as literal text); `Forwarded from “<title>”` for
    forwarded chat quotes (non-artifact); `Quoted from <filename>` (artifact),
    `Quoted from an email draft` / `Quoted from a sent email` (mail), or
    `Quoted from your reply` (with count variants for multi-quote groups).
    Separates multiple quotes by `1dp` `OutlineVariant`, supports LaTeX math on
    non-suggestion quotes, and shifts borders, headings, and text to
    `OnSecondaryContainer` under Find highlights.
  - **iOS:** Renders quoted excerpts with the `2pt` leading border and muted
    headings (`Quoted from <title>` for forwarded chats, `Feedback on email
    draft` / `Feedback on sent email` for mail, and `Quoted passage` / `Quoted
    passages` for reply and artifact quotes) followed by the user's note;
    artifact filename headings and For You `Suggestion` headings are currently
    Android-only.

## Sent attachments

Sent attachments sit end-aligned above the user text bubble without a fill, `8`
apart, using the shared
[result card, `200 × 180` tile, and consecutive-image stack](conversation-cards.md#result-cards)
layout. For historical annotated images carrying both an original and a rendered
copy ID, both platforms project the rendered copy ID with the last extension
replaced by `.annotated.png` (keeping any leading dot) and `image/png` media
type so redactions survive viewing, copying, and sharing.

- **Android:**
  - **One-run Gmail attachments:** For
    [one-run Gmail attachments](conversation-cards.md#one-run-gmail-attachments),
    show the wrapping filename with `This run only` in muted supporting text as
    static content, omitting thumbnails, paging, and file actions while keeping
    the approval card independent.
  - **Annotated images:** Show only the marked PNG from the first frame using
    the rendered file as received (or the `.annotated.png` copy projection above
    for older two-ID messages) across
    [sent attachment tiles and stacks](composer.md#attachments), phone and
    detail-pane viewers, image details, sharing, and permitted file actions,
    showing the same filename in summaries. If a file carries marks without a
    distinct copy ID, show only its filename, omit the image and file actions,
    and exclude the message from link sharing.
  - **Failed thumbnail recovery & focus:** For any standalone failed sent image
    tile, keep the tile in place with a centered `refresh-cw` icon button
    labeled `Try again`; the rest of the tile still opens the
    [image viewer](media-viewers.md#image-viewer) (multi-image stacks act as one
    control without per-tile retry buttons; opening a picture repairs its
    thumbnail). Retry the same file
    regardless of its name. After the viewer loads that image, restore its
    failed thumbnail on Back (including when swiped from a neighboring image),
    keeping healthy thumbnails and pending reads. If access is revoked while
    sending, hide the staged image in both the bubble and viewer and wait for
    fresh access; never show the unmarked original while loading or recovering.
    With a keyboard or D-pad, move focus to the image tile when retrying its
    thumbnail; if the attachment is no longer actionable on return from the
    viewer, focus its message until the user moves on. Touch returns only
    restore the reading position.
- **iOS:** Displays sent images, videos, and files above the user bubble with
  direct preview opening in the shared viewers and Quick Look, applying the same
  `.annotated.png` rendered-copy substitution for historical annotated images
  while omitting inline thumbnail retry buttons and not separating one-run Gmail
  sent files into static `This run only` rows.

## Reading and live history

- **Cache-first & access revocation:** Show local history immediately (including
  background-saved replies while foreground refresh is pending), using loading
  skeletons on cold uncached opens and each platform's
  [automatic retry policy](../shared/state-and-feedback.md#automatic-retries)
  (ongoing backoff on Android; bounded `1s`/`3s` read recovery on iOS). Sync
  validated snapshots and forward incremental updates while holding the visible
  anchor. Confirmed deletion or access denial immediately clears history and any
  saved position (never overridden by stale saves or list omissions of hidden
  chats) and replaces the view with the access-lost state.
- **Following vs. reading:** Follow arriving messages when already at the end;
  hold the viewport steady while scrolled up, selecting text, or using a menu.
- **Cold failure state:** When an uncached chat fails its initial read, show an
  empty error state (`Unable to load chat` — `Check your connection and try
  again. Your draft is still here.`) with `Try again`.

### Platform differences (Reading and live history)

- **Android:**
  - **Saved reading positions:** Remembers the last message ID and viewport
    offset for up to 200 recently visited chats per local account and workspace;
    reopens at that position, or at latest if absent, evicted, or cleared on
    reaching the end, deletion, or access loss. Direct links, notifications, and
    search hits take priority (centering fitting targets or aligning tall
    targets to top) and highlight the target block for ~2 seconds
    (`SecondaryContainer` fill with `2dp` outset and `4dp` corners; moving
    accessibility focus without shifting scroll).
  - **Refresh failures:** Uses the two-turn skeleton on cold uncached opens and
    retries quietly while a transcript is on screen; only when retries keep
    failing does a Snackbar report the failure and offer `Retry`, once per run
    of failures.
- **iOS:**
  - **Session reading position:** Retains scroll position in memory per resident
    chat during the session (not persisted across cold restarts across a 200-chat
    table) and opens cold chats at the latest turn unless navigated to a direct
    message target. Show the first transcript frame at that destination. At the
    same width, reopening a rendered HTML preview keeps the text below it in
    place while its contents reload.

### Live transcript motion

At the end of a settled transcript, fade new sends, replies, triggers, activity,
and completion rows in smoothly (on Android, `150ms` decelerating with a `10dp`
upward lift; `200ms` standard easing for existing rows shifting to make room
outside streaming; direct placement during streaming and on initial open,
switch, resume, resize, or reduced motion). Keep the Okou avatar steady when an
activity row hands off to the first reply. Opening or closing the earlier work
of a turn unfolds under its summary with the `disclosure` motion while the
summary stays in place, snapping under reduced motion.

### Reading jump

When scrolled away from the latest message, offer a floating jump control above
the composer (suppressing it when the reading position is already at the bottom
or while a suggestion popup covers the bottom on Android). Sending from an older
position brings the transcript to its end with the message
([Motion](../shared/motion.md#sending-a-message)).

- **Android:** Shows at most one centered icon-only `48dp` floating circle
  (`20dp` `arrow-down`, flat borderless
  [floating surface](../shared/components.md#floating-controls) on
  `FloatingControl`, no edge or shadow) `8dp` above the composer (`8dp` above
  any Snackbar), animating scale (`0.8 → 1`) and alpha over `150ms` (`press`)
  and dropping action/semantics immediately on exit. Without a composer to run
  behind, the transcript ends in a `24dp` fade when content extends below.

  | Priority (TalkBack label) | Condition                                              | Action                                  |
  | ------------------------- | ------------------------------------------------------ | --------------------------------------- |
  | `New reply`               | Unseen newer reply arrived while reading above the end | Jump to latest and clear once displayed |
  | `View progress`           | Active run while more than `80dp` above the end        | Jump to active progress at the end      |
  | `Back to latest`          | Otherwise more than `80dp` above the end               | Jump to end of transcript               |
- **iOS:** Shows a single centered `44pt` Liquid Glass circle (`arrow-down`,
  accessible label `Scroll to bottom`) whenever scrolled more than `20pt` above
  the end, animating in/out with scale and opacity (opacity-only under reduced
  motion).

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

Each manual message starts a visible turn (including follow-ups to active runs);
automation triggers start a turn on delivery. Keep each turn's latest reply
(and, on Android, [saved workflow recaps](conversation-cards.md#workflow-recaps))
visible, collapsing other earlier replies into an expandable timeline.

When collapsed earlier replies contain artifacts not already shown in the final
answer, surface them below the final answer in the shared **collapsed-work
deliverables** presentation on both Android and iOS:

- **0 remaining artifacts:** Render nothing below the answer.
- **1 remaining artifact:** Render the standard inline
  [result card](conversation-cards.md#result-cards).
- **2+ remaining artifacts:** Show a header row with `Deliverables (N)` and
  `View all` in muted medium footnote text above either the shared image stack
  (when all remaining items are plain images) or a horizontal scrolling rail of
  `220`-unit compact result cards. Tapping `View all` opens the `Deliverables`
  sheet listing every remaining artifact for preview.

When a run finishes successfully, show its final reply and actions below any
trailing follow-ups sent before the reply but confirmed afterward, stopping at
the first follow-up sent after the reply. Keep the original order while the run
is active or if it fails or stops.

### Reply identity

When the user hides reply avatars in Lab, omit the Okou avatar,
its animation, accessibility element, loading placeholder and any avatar-only
spacing throughout the transcript. Keep activity, work summaries, status cards,
actions and share selection controls. The New Chat welcome is unchanged.

By default, the `28 × 28` Okou avatar (corners at `0.3×` its size, shared brand texture,
character cropped so head and green collar fill the tile) stands alone on the
line above the reply, `8` over its text, with no visible name label beside it
and accessible name `Okou`. The avatar shares its line with the turn's work
summary when present, and with the activity row while a run is queued or working
(unless visible reply actions sit between them). The line stays `28` tall so the
avatar never shifts between phases. When a run stops early, retain the identity
row and show the paused card reading `Run paused — resume anytime.` (`circle-pause`)
even if the run ended before its first reply.

- **Android:** The summary's `48dp` touch target overflows the `28dp` line by up
  to `10dp` above and below. Plays the gentle 8s idle animated avatar on the
  latest assistant reply group (queued, working, replying, and after normal
  completion) while visible and at rest, pausing while the transcript is
  actively scrolling, off-screen, or backgrounded, and holding static under
  reduced motion. Keeps playback continuous across waiting-to-reply and
  completion handoffs while earlier reply groups stay static (including during
  share selection). Uses static crossed eyes on failure and a surprised
  expression when stopped (retaining the identity row and terminal avatar with
  the failure or paused card `8dp` below even if a run ends before its first
  reply).
- **iOS:** Uses the 21-mood avatar rig playing its `idle` animation at `30fps`
  on the latest assistant group only, holding earlier groups still (static under
  reduced motion) with no separate failure or stopped expression overrides.

### Activity and Stop

Show a live activity status row while a run is queued or working, keeping the
Okou header continuous across waiting-to-active handoff and refreshing task
activity summaries roughly every `15s` while visible. During a steer while a run
is active, move activity below the latest steer while keeping the prior turn's
summary above it. Stop stands only in the composer's send position; see
[Queue and Stop](composer.md#queue-and-stop).

When a stop cannot be confirmed, show a status banner over the composer reading
`Stopping has not been confirmed.` with `Check status` and `Stop again`,
clearing automatically once the run settles. On Android, keep the actions on
one line when they fit. Otherwise, move `Stop again` below `Check status` so
both labels remain readable and each action has its own touch target.

- **Activity fallback copy & icon:**
  - **Android:** Falls back to `Waiting in queue…` (Unicode ellipsis) when
    queued and `Thinking…` when active without a summary. Uses `>= 24dp` height
    (or the avatar's `28dp` line when shared), `16dp` status slot (animated
    thinking logomark in both queued and active states, cycling a brand
    palette—amber/coral, coral/pink, blue/light blue, teal/lime, `1.44s` hold
    and `0.56s` blend—with a `2.8s` breathing brush-stroke ink (`1.4s` each way)
    and a sheen sweep every `5.6s`; held still in amber at reduced motion and
    paused
    offscreen/background), `8dp` gaps, single-line `bodyMedium`
    `OnSurfaceVariant` status, and `24dp` optical clearance from final activity,
    stopped status, failure card border, reply actions, or completion footer to
    the composer frame.
  - **iOS:** Falls back to `Waiting in queue...` (ASCII dots) when queued and
    `Thinking...` when active without a summary, using the animated thinking
    mark in both queued and active states (pausing summary rotation while
    VoiceOver is active so phrases remain readable).

### Summary and timeline

Count saved workflow cards and their confirmation as one reply (Android).

| Visible replies this turn | Summary row                                                                                                                                      |
| ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------ |
| Zero                      | Omit; use activity, pending, or failure feedback.                                                                                                |
| One                       | Static summary beside the avatar, above the reply (`>= 32dp` on Android; elapsed duration `Working for <duration>` / `Worked for <duration>`, omitted on Android if duration is unavailable; phase in accessibility state description). |
| Two or more               | Expandable [inline text action](../shared/components.md#inline-text-actions) showing duration + step count (collapsed by default, restored per turn). |

Format execution duration excluding pre-start queue wait (`Working for 1 min ·
1 step`, `Worked for 1 min · 2 steps`; omit step count for single replies; show
seconds under `1 min`, whole rounded minutes from `1 min` to under `1 hr`, and
hours + minutes at `1 hr` and above). One `16`-unit `hourglass` in
`OnSurfaceVariant` leads the summary in
every phase; the phase stays in the label and accessibility state description.
The label is muted body text (`bodyMedium` `OnSurfaceVariant`); an expandable
summary ends in one `16`-unit `chevron-right` that turns `0° → 90°` to point
down while open (`disclosure` motion, snapped at reduced motion). Expanded
earlier replies render chronologically in muted body text (`16` gaps) beside a
`1`-unit vertical rail in `divider` at `80%`, drawn under the avatar's center
(`14` from the start edge) with the steps indented `28`. Confirmed completion
clears unmatched streaming previews; failure or stop keeps partial text visible.

### Completion and follow-ups

On normal completion, show a `>= 24`-unit finish row (`24` optical gap after
final content or reply actions): one of the 8 shared mobile finish phrases with
the localized completion time (serif italic `bodyMedium` in `OnSurfaceVariant`
at `80%` on Android and `50%` on iOS) aligned to the reply's prose edge, then a
`1`-unit rule in `divider`
at `40%` to the end (`8` gaps).

Recommended follow-ups stand in the empty [composer](composer.md), never as
transcript cards. Fetch once per eligible reply and retain in
[process-memory cache](../shared/state-and-feedback.md#data-patterns) so
reopening offers it immediately without shifting the conversation. Remove the
completion footer as soon as the next send, queued trigger, or turn starts.

- **Android:** Keeps the finish row but omits the suggested reply when the
  latest completed turn contains an
  [Options card](conversation-cards.md#options-preview-and-confirmation)
  (including one in a collapsed earlier message), never requesting or showing
  one from cache or a late response so a fixed suggestion cannot name the wrong
  choice after switching previews. Ordinary text/code examples do not suppress
  suggestions, and the next eligible turn can offer one again.

## Failed replies and recovery

Place one failure card (`16`-unit corners; borderless `CardFill` on Android,
`Card` with `0.5pt` `Border` hairline on iOS) at the end of a failed turn (`8`
below turn content), leading with `clock` when the run hit a time, length, or
autonomy
limit and can continue, or `circle-alert` otherwise. Expose recovery actions
only on the latest unretired failure turn while keeping historical reasons
readable. Format account, usage, and balance facts using the
[shared read-only detail card](../shared/components.md#read-only-detail-cards)
stacking rule.

`Try again` and `Continue` send one continuation through ordinary send/queue
while preserving the user's draft. Codex usage reset confirms the
account and single-credit consumption, uses an idempotent per-account key (never
consuming more than one allowance), and continues only when no newer message
superseded the turn.

### Platform differences (Failed replies and recovery)

- **Android:**
  - **Card geometry & action order:** Borderless `CardFill` card (`16dp`
    corners, `16dp` horizontal / `12dp` vertical padding), `16dp`
    `OnSurfaceVariant` glyph on the title's first line (`10dp` gap, no tile),
    `Callout` (`16sp`) Medium title and `bodyMedium` `OnSurfaceVariant`
    description `2dp` below. Uses a `250ms` skeleton (`Loading recovery
    options…`) on cold server-backed recovery reads, refreshing in place on
    return. Every action is a secondary tonal button (`12dp` row / `8dp` stacked
    gaps) in order: `Switch model`, `Try again` or `Continue`, then the usage
    reset.
  - **Google Play billing suppression:** On Google Play installs, an
    insufficient-credit failure shows the reason and keeps read-only balance
    access while omitting purchase instructions and checkout addresses from
    system errors (including past failures). Keep agent replies intact.
  - **Confirmed failure table:**

    | Confirmed failure                                      | Guidance and available actions                                                                                                                                                              |
    | ------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | Execution timeout / Reply length limit                 | Explain limit; keep produced content and offer `Continue`.                                                                                                                                  |
    | Run storage full / Run out of memory                   | Explain interruption; keep content and offer `Try again`.                                                                                                                                   |
    | Sandbox DNS readiness failed                           | Offer `Try again` in the same chat. Keep the selected model.                                                                                                                                |
    | Codex temporarily unavailable                          | Explain temporary issue; `Try again` in the same chat.                                                                                                                                      |
    | Model rate limit, timeout, provider error, interrupted | Explain condition; offer `Try again` or `Switch model`.                                                                                                                                     |
    | Selected model unavailable or restricted               | Offer `Switch model`; expose `Try again` once an eligible replacement saves.                                                                                                                |
    | Usage limit on model account                           | Show affected account, known renewal times, and eligible reset count; offer `Switch model` or (Codex-eligible) `Reset usage and continue` (Google AI offers `Continue` without paid reset). |
    | Provider out of quota / Credential expired             | Explain condition; show `Open Subscriptions` (returns directly to the chat and preserved draft on Back).                                                                                    |
    | Okou credits insufficient                              | Show known balance and offer `Open Credit balance`.                                                                                                                                         |
    | Claude terms required                                  | Offer `Open Claude` via [External links](../shared/layout-and-navigation.md#external-links).                                                                                                |
    | Conversation/context length limit                      | Explain limit and offer `New chat`.                                                                                                                                                         |
    | Oversized input or image / Safety refusal              | Explain constraint; keep composer available for revision.                                                                                                                                   |
    | Claude or Google account verification required         | Explain required provider verification (Google instructs opening Antigravity with the same account; no automatic retry).                                                                    |
    | Generic failure, including internal auth errors        | `This run couldn’t finish` — `Send “continue” here to ask Okou to pick up where it left off.` No recovery button.                                                                           |

  - **Codex reset reconciliation:** Confirms via the shared confirmation dialog;
    on uncertain outcomes shows `Check original reset` / `Checking the original
    request…`; if superseded by a newer message shows `Usage reset. Sent
    messages will continue as usual.`.
- **iOS:**
  - **Action copy & billing:** Uses the same failure families, `Try again` /
    `Continue` / `Switch model` labels, and latest-turn action gating with
    platform copy: `Reset · N left` (for Codex usage resets), `Open model
    settings` (for provider quota/credential settings—the iOS counterpart of
    Android's `Open Subscriptions`), and `Out of credits` with `Check credits`
    to refresh balance (suppressing raw billing error text and omitting
    purchase/checkout links).

## Reply actions

Show one compact action row aligned to the reply's prose edge (`6` inside the
avatar margin) at the end of each display turn whenever at least one action is
available (omitted during conversation Share selection). All icon buttons use
`16`-unit glyphs in `gray-600` (`Placeholder`) at a **`32`-unit horizontal
pitch** (`0` horizontal gap, start outset aligning the first glyph to reply
text) while preserving accessible vertical targets
([spacing exception](../shared/foundations.md#spacing-shape-and-accessibility)
and [color exceptions](../shared/foundations.md#color-exceptions)).

- **Copy:** Copies the rendered reply (`copy` switching to `check` for `1.5s`
  after a successful copy).
- **Share (`share-2`):** Shares the persisted reply and its preceding prompt.
- **Credit usage:** Inline tabular count for settled per-run usage (see
  [Credit usage](#credit-usage)).

### Platform differences (Reply actions)

- **Android:**
  - **Full action order:** **Copy reply**, **Share reply**, **Good response**,
    **Bad response**, **More reply actions** (`⋮`), and **Credit usage**
    (`16dp` `coins` + tabular `labelMedium` count). Shown whenever at least one
    action is available (including pending cold Credit usage; omitted on
    non-ended bare user-only steers; shown under a standard Okou header on ended
    textless completed turns when actions exist). The `⋮` menu holds **Fork from
    here** and **View run logs** (only when Developer options debug access is
    enabled for the workspace and the turn has a run ID; omitted when neither
    applies).
  - **Panel lock & focus:** Keep all eligible actions in place while Share
    reply, Fork, Bad response, or Credit usage opens and closes; once a panel is
    requested, ignore further reply actions across the chat until dismissal
    (including while the share preview prepares) and restore keyboard focus to
    the initiating action on return.
  - **Geometry & Copy/Share details:** Extra-small `IconButton` controls
    (`32 × 32dp` visual circles, `4dp` vertical wrap gap, `8dp` start outset,
    `48dp` vertical touch targets), `8dp` above after content (`0dp` directly
    under a synthesized Okou header), `24dp` optical clearance below. **View run
    logs** opens the run debugger URL via
    [External links](../shared/layout-and-navigation.md#external-links)
    (updating immediately with [Developer options](../platform/android/developer-options.md)).
    **Copy reply** includes tables, image descriptions, permitted links, and
    [inline Options text](conversation-cards.md#options-preview-and-confirmation),
    superseding any pending reply/table/code copy (`Reply copied` on Android 12L
    and earlier, system feedback on Android 13+, `Couldn’t copy reply.` on
    failure). **Share reply** opens the fixed-selection
    [Share preview](sharing.md#conversation-sharing).
- **iOS:**
  - **Action set & copy:** Renders **Copy response**, **Share response**, and
    inline **Credit usage** (`coins` icon + tabular count); response feedback
    thumbs and the reply `⋮` overflow (`Fork from here` / `View run logs`) are
    not currently shipped in the iOS reply action row.
  - **Direct Share menu:** Tapping `share-2` opens a native menu with
    `Copy link for the workspace`, `Copy public link` (creating a share link for
    that reply and prompt, showing an inline spinner while creating and turning
    the copy icon to a check on success), and `Share text…` (system share
    sheet).

### Fork from here

Both platforms support creating a forked chat from a completed reply, keeping a
separate temporary draft until sent.

- **Android:** Available from the reply `⋮` overflow (`Fork from here` on the
  last persisted text reply of each display turn, hidden while local drafts
  restore and excluded on streaming, error, or status-only turns) as well as
  from text selection. Opens the [fork composer](composer.md#reply-forks)
  adaptive panel titled `Fork chat` with `Forked from <chat title>` and the
  original Project. The resulting forked chat shows `Forked from <chat title>`
  with `git-branch` above its first message, jumping to and highlighting the
  exact source output when accessible (static label if unavailable).
- **iOS:** Currently launched from text selection only (not from the reply
  action row), opening a fitted native sheet titled `New chat` with no header
  banner (see [Reply forks](composer.md#reply-forks)).

### Selection quote and fork

On completed, non-error replies when the composer is editable outside share
mode, place `Quote` and `Fork` directly in the platform's native text-selection
menu without replacing or overlaying the system toolbar. `Quote` appends a
[quoted passage](composer.md#quoted-passages) to the active composer and focuses
its note; `Fork` opens the [fork composer](composer.md#reply-forks) prefilled
with that quote.

- **Android:** Places `Quote` (when the draft accepts quotes) and `Fork` (when
  forkable) immediately after native `Copy`—ahead of `Select all` and
  third-party text-processing actions (leaving any platform Smart Selection
  primary assist action first when present). Excludes Markdown code card
  language headers, Mermaid source toggles and unavailable notices, and code
  truncation footers (`Showing 12 / N lines`, `View full code`) from
  selected, copied, and quoted text while preserving body text, table cells, and
  code or expanded source selection. Strips invisible color-swatch joiners,
  trims whitespace, omits empty selections (leaving default menu order untouched
  when no normalized selection exists), and pairs message/range metadata only
  when the selection matches uniquely.
- **iOS:** Adds `Quote` and `Fork` to the native edit menu on selectable reply
  text, forwarding the selected passage into the composer's quote region or the
  fitted `New chat` fork sheet.

### Response feedback

Currently implemented on Android. Keep the two rating toggles together and show
them once per run, under the latest turn with reply content, as soon as the run
has a saved nonempty response. An additional instruction can move the controls
to a new reply without changing the rating or closing an open form. A status
alone does not move them. Keep feedback private and outside shared
conversations.

Read ratings together once per visit when the conversation has a saved reply.
Keep the controls in place and preserve the
[toolbar colors](../shared/foundations.md#color-exceptions) and any confirmed
selections while waiting. Disable both toggles on every reply, including new
arrivals, and disable form submission until this visit's read succeeds. Reading
ratings never blocks the conversation. If the read fails, dim the icons and show
`Couldn’t load feedback.` in a Snackbar.

Leaving ends the read and dismisses feedback Snackbars. Reopening the chat
starts a fresh read after any pending save or removal for that chat settles.
Pending writes do not block other chats. Keep an open form's input across a
refresh and allow editing and cancellation while waiting for ratings. Only a
pending submission freezes the form.

- `Good response` saves immediately. Selecting the checked rating again removes
  it. Switching to good clears the previous reasons and comment. For changes
  made directly from the toolbar, show progress in the action slot and announce
  `Saving…` on that toggle. Keep the checked circle visible on every confirmed
  rating while the controls are disabled, including on other replies. If the
  action fails, keep the last confirmed selection and show `Couldn’t save
  feedback.` in a Snackbar.
- `Bad response` opens the
  [shared mixed form](../shared/components.md#mixed-form-sheets) titled
  `What could be better?`. Wrap multi-select chips under `Reasons (optional)` in
  this order: `Inaccurate result`, `Didn’t follow instructions`, `Incomplete
  content`, `Poor formatting`, `Too slow or stuck`, `Other`. Follow with the
  multiline `Additional feedback (optional)` field and a character count up to
  2,000.
- `Cancel` or dismissal leaves the existing rating unchanged. `Submit feedback`
  accepts even an empty form. Follow
  [editing and saving](../shared/state-and-feedback.md#editing-and-saving) while
  submitting. Close on confirmation. On failure show `Couldn’t save feedback.`
  above the actions and keep the form editable with all input intact.

### Credit usage

Show settled per-run usage once per run at its last eligible display turn
(batching visible ended runs and showing confirmed zero). Tapping opens the
`Credit usage` sheet displaying `Total credits` and grouped breakdowns, merging
built-in default/preset model aliases under `Okou`.

- **Android:** Uses `16dp` `coins` icon + tabular `labelMedium` count. On a cold
  read, reserves a blank non-interactive `72dp`-wide slot (no skeleton) and
  fades the total in over `150ms` (`press` ease-out) when loaded, releasing width
  silently on empty or failed reads without shifting row height or sibling icons
  (dropping the row if no other actions remain). Reuses cached totals
  immediately from [process memory](../shared/state-and-feedback.md#data-patterns)
  and formats breakdowns in the shared adaptive panel using
  [read-only stacking](../shared/components.md#read-only-detail-cards).
- **iOS:** Uses `16pt` `coins` icon + tabular caption count (hiding the button
  while loading or when settled usage is unavailable). On a read failure, shows
  a tappable `Usage unavailable` chip beside the `coins` icon that opens the
  `Credit usage` grouped sheet with the error and a `Try again` action.

## Find messages

Currently implemented on Android. Opens via the standard
[360ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
(clipped to the detail pane on wide windows; predictive Back returns to the chat
while keeping Workspace Search priority on wide windows when both are open).
Uses the `56dp`-minimum integrated
[Find search pill](../shared/components.md#search-bars-and-filters) (`720dp`
cap) above `16dp`-inset
[segmented list rows](../shared/components.md#list-rows-and-segmented-lists).

- Searches the loaded chat snapshot (user and Okou text, displayed quotes,
  suggestion summaries, notes, inline reference titles, earlier replies, alt
  text, filenames) case-insensitively after IME commit; an empty field browses
  sent requests (labeling attachment/reference-only prompts by type).
- On Android, reserve the first date heading above the loading rows.
- Group results by local calendar day newest-first (`Today`, `Yesterday`,
  localized month/day, year when different, trailing `Date unavailable`),
  showing local clock time in `bodySmall` and bolding matches. Empty states:
  `No messages to search` / `No matching messages`.
- Tapping a hit slides the highlighted target block forward over Find results
  (expanding its turn if collapsed); predictive Back returns to Find results
  (restoring query, scroll, and focus), then to the chat. Missing hits stay in
  place with `This message is unavailable.`.

## Conversation resources

Currently implemented on Android. Opens from the `⋮` overflow via
[360ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
(`768dp` cap) using
[segmented list groups](../shared/components.md#list-rows-and-segmented-lists)
(`44dp` leading tile with `27%` corners, `16dp` trailing chevron). Show `Artifacts`
(newest-first with tail pagination and the same
[live updates](artifacts.md#artifact-catalog) and
[artifact actions](artifacts.md#favorites-and-deletion) as the directory),
then `Origin` for external sources, `Previously triggered workflows`, and
`Related chats`.

Display this chat's saved resources immediately and sync on open. Show the full
empty state only when every section is confirmed empty (`No artifacts yet` if
only Artifacts is empty). If a section refresh fails temporarily, keep its
confirmed rows visible while the user still has access and report the failure
in the Resources Snackbar. Returning from a preview restores the opening
artifact's position. Keyboard navigation also restores focus to that artifact
(or the nearest surviving row / Back button if removed).

The workflow section reflects earlier triggers in the conversation. A workflow
can remain here after its automation is removed. When a workflow is created in
this chat, refresh the visible section using only those earlier references.

In `Related chats`, combine chats created from this conversation with chats
that exchanged messages with it. Show only chats visible in the workspace.
Omit a chat if either source marks it unavailable. If this conversation began
with a forwarded message or a fork, list the source chat first with the
subtitle `Origin` when available. Show each chat only once. For the remaining
rows, use the title from each chat's latest activity (creation or last message
exchanged) and sort by that activity, newest first.

If one source temporarily fails, combine fresh results from the other with any
still-accessible chats last confirmed by the failed source. If retries fail,
show `Couldn’t load related chats` once in the Resources Snackbar. If either
source confirms [loss of access](../shared/state-and-feedback.md#data-patterns),
clear all rows and saved results for this conversation's `Related chats` and
show `Related chats are no longer available` in their place.

## Chat automations

Currently implemented on Android. In an existing chat, `⋮` → `Automations` opens
a [detail page](../shared/motion.md#page-transitions-and-predictive-back) with
Back and the title `Automations`. Keep the list pane on wide screens. Show only
the signed-in member's rules that deliver to this chat, including paused rules
and those that have never run. A chat watched by a trigger may differ from the
delivery chat.

Group by workflow in server order. Use the workflow name as a heading and the
[automation row](workflows.md#automations) for each rule, including the last run
when available. Back the per-chat list with the
[ten-minute memory cache](../shared/state-and-feedback.md#catalog-memory-cache),
loading only while the page is open. A remote rule change invalidates the
affected chat's cached list. Reconnecting invalidates all cached chat lists.
Keep the open list visible during refresh and read closed chats only when
reopened. Recheck connection status for rules that depend on a connector when
the connection or account access changes.

Keep confirmed rule status, edits, binding moves, and deletions synchronized
across Chat automations, workflow detail, and the workflow directory (removing
deleted rules or unavailable workflow groups immediately while keeping system
rules and unrelated rule edits intact). Show the full-page empty state when no
rules deliver here.

- `View automation` opens the workflow's Automations tab at that rule for
  management and connection recovery. Back returns to the originating row, then
  the original chat with its draft and reading position intact.
- `Run now` submits a single run, even when paused. Keep the action in place
  while pending. Confirm queueing with a Snackbar. Leave schedule and status
  unchanged. Follow progress in the existing conversation and queue. When
  submission is uncertain, direct the user to check the chat before retrying.
  Show failures before queued confirmations when several runs finish together.
  Keep readable rules visible after a rejection. Remove a missing rule while
  refreshing the list. Only loss of access to the chat clears the whole list.
- System-managed rules are read-only.

## Verification

- On Android, check the first row of Find messages stays below the date
  heading as history arrives, including with large text.
- Check both avatar settings during first send, history loading,
  queued and streaming replies, completion, failure, stop and share selection.
  Check that dates and work summaries remain visible and the selection mark
  never overlaps a reply.
- Verify transcript layout, spacing, and visual details in light and dark on
  both Android and iOS: `20`-unit margins, `6`-unit assistant prose inset, user
  bubble fill/inset, attachments above bubbles, avatar-only reply header,
  work summary `hourglass`/`chevron-right`/rail, collapsed-work `Deliverables`
  rail and `View all` sheet (0, 1, 2+ images, 2+ mixed), paused run card
  (`Run paused — resume anytime.`), unconfirmed stop banner, and finish divider.
- Verify model-change captions (`Model: <model>`, `Speed: <speed>`, `Fast mode
  on` / `Fast mode off`), queued/active activity fallback copy (`Waiting in
  queue…` / `Thinking…` on Android; `Waiting in queue...` / `Thinking...` on
  iOS), day
  labels across yesterday and today, and `New chat` welcome greetings (with and
  without a first name, including `720ms` / `70ms` word stagger and reduced
  motion).
- Verify automatic read boundary races against manual `Mark as unread`,
  late-confirmed follow-up ordering, access-loss history clearing, inline
  `Credit usage` sheet breakdown (merging aliases under `Okou`), sequential
  voice playback (`245 × 48` full vs. `136 × 44` compact), and native selection
  `Quote` and `Fork`.
- On Android:
  - Check that both stop banner actions remain reachable with long translations
    and large text in a narrow window. Both are disabled during a status check.
  - In `Related chats`, verify that a chat created here and later contacted
    appears once, ordered by the latest exchange. When one source fails to
    refresh, check for updated and retained rows together with one Snackbar.
    Revoke access and check that the notice replaces every row. Reopen
    `Chat resources` and verify the saved rows stay hidden.
  - Compare a folder-only message and a mixed message with a long file path
    before and after retry; check the same names and types after a draft edit on
    another device, including when the computer is disconnected.
  - Compare the selected template with pending, rejected, and delivered bubbles,
    both on its own and beside another reference with the same name.
  - Verify explicit Report and chart-only visualization summaries after reload,
    including mixed languages, wrapped labels, light/dark themes, and large
    text.
  - Reopen an annotated message with its original cached; check loading,
    failure, retry, restored preview, keyboard focus, and export. Swipe to a
    file with a failed thumbnail, then return to the restored tile; verify
    recovery after opening an animated image and an SVG; beside a one-run Gmail
    file, open a same-name upload and verify paging skips the restricted file.
  - Compare ordinary and referenced lines, repeated names, mixed scripts, long
    paths, and notes under selection and Find across workspace palettes in light
    and dark modes; check TalkBack link actions, copy, Back, and read-only
    sharing at narrow widths and large fonts; verify tapping next to a wrapped
    link or long-pressing its name does not open the target.
  - Check sent voice playback from the time and icon, pause, resume, delayed
    buffering, failure, clip advancement, and replay; verify mixed text stays
    selectable, sharing stays read-only, and the row fits at `320dp` with `200%`
    text.
  - Verify `New chat` → confirmed chat promotion without flicker, Project
    subtitle truncation, overflow menu ordering and `Manage chat` quick actions,
    saved reading positions, centered `48dp` jump circle (`New reply` / `View
    progress` / `Back to latest` TalkBack labels), Options-card suggestion
    suppression, failure recovery cards
    (including Google Play suppression, Codex idempotent reset, Google AI
    renewal), compact `32dp` reply action bar (`Copy reply` / `Share reply` /
    thumbs / `⋮` / `Credit usage`), response feedback (live movement, reopen
    reads, cancellation, failure), Find date grouping, Conversation Resources
    focus return, and Chat automations (`View automation`, `Run now`, cross-view
    sync) across narrow/wide screens, light/dark, RTL, and `200%` font scale.
- On iOS:
  - Switch away from and back to a long reply with an HTML preview. Check both
    the latest turn and a saved reading position. Earlier turns must not flash
    and the text below the preview must stay still at the same width.
  - Verify titleless glass header over `.soft` scroll-edge blur (`menu` with
    unread dot, `chevron-left` from For You, `…` menu titled with chat name),
    `2s` delayed pending spinner and `Delivery not confirmed` retry, `44pt`
    glass `Scroll to bottom` button (`> 20pt`), 30fps `idle` avatar only on the
    latest assistant group, direct `Share response` menu (`Copy link for the
    workspace`, `Copy public link`, `Share text…`), `Usage unavailable` retry
    chip, failure recovery copy (`Try again`, `Switch model`, `Reset · N left`,
    `Open model settings`, `Out of credits` / `Check credits`), and selection
    `Quote` /
    `Fork` into the fitted `New chat` sheet.
