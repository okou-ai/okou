# Conversation

## Transcript and app bar

Run the transcript behind [floating app bars](../shared/layout-and-navigation.md#app-bars)
and the [composer](composer.md#input-layout). Switch to opaque chrome during
[share selection](sharing.md#conversation-sharing). Top-align short history.
Center history within the [conversation width cap](../shared/layout-and-navigation.md#window-and-pane-rules).
Use `20` side margins, `24` between turns and `8` between messages from the
same speaker.

- Assistant replies span the column. Inset prose, actions and completion
  dividers `6` from the avatar edge. Keep [cards](conversation-cards.md) and
  [framed content](conversation-content.md) on the page margin.
- End-align user bubbles in `gray-200` with [shared corners](../shared/foundations.md#spacing-shape-and-accessibility),
  `14` padding and a maximum width of `85%`. Open bare web addresses as
  [reply links](conversation-cards.md#links-and-trusted-actions).
  Follow [delivery status](drafts-and-delivery.md#delivery-status) for pending
  and failed messages.
- Center a serif italic day label between rules above the day's first message.
  Use `Today` only after a visible `Yesterday`. Omit dates for a chat begun today.

### New Chat and navigation

Center the `56`-unit Okou avatar above a single greeting heading with no
supporting text. Choose anew from seven phrases without a first name or
sixteen with one. Preserve native spacing, punctuation, mixed scripts, and
bidirectional wrapping while each locale-segmented word unit animates in over
`720ms` (`(0.22, 1, 0.36, 1)`) starting `70ms` apart (stagger span capped at
`560ms` above 8 segments) on one shared clock, settling immediately under
[reduced motion](../shared/motion.md#continuity-and-reduced-motion).
Keep the editor available independently of history.

**Android** starts history `24dp` below the bar. Hide the whole greeting if
it cannot fit above the keyboard and composer. Keep the bar, history and
composer steady when the chat is created. Use `New chat` until titled and
follow [live title motion](../shared/motion.md#in-place-transitions).
Start the single-line title `12dp` after Back. Show an ellipsized Project
subtitle in `bodySmall` `OnSurfaceVariant` outside Share and For You. Keep the
[model](composer-tools.md#per-chat-settings) in the composer.

Place [Queue](conversation-tools.md#automation-queue) before `⋮`
(`ellipsis-vertical`). Align Back and More to the page margin. Offer `Share
chat` for shareable content and [Manage chat](inbox.md#manage-chat) for chat
actions, then a separator and [Find messages](conversation-tools.md#find-messages),
[Chat resources](conversation-tools.md#conversation-resources),
[Automations](workflows.md#chat-automations) and `Open browser`. Open the chat's
Cloud Browser with the [in-app browser](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview).

**iOS** floats a titleless header over a soft scroll edge. Show `Open sidebar`
(`menu` with unread dot as needed) when the list is hidden. Keep `chevron-left`
for chats opened from For You. Title `…` with the chat name and offer
`Pin chat` / `Unpin chat`, `Share chat`, `Rename`, `Move to project`, `Status`,
`Mute chat` / `Unmute chat`, `Mark as unread` when unmuted and `Archive chat` /
`Unarchive chat`. Reserve `Move up` and `Move down` for [Inbox](inbox.md#row-gestures-and-menu).

### Trigger sources

Identify delivered triggers above the user bubble. Keep queued triggers in
Queue and omit skipped ones. Show the source alone when there is no visible
text, summary, file or reference. End-align the caption with the bubble.
Show a disclosure indicator only for reachable sources.

| Source | Label and destination |
| --- | --- |
| Schedule | `Scheduled trigger`, `Loop trigger` or `One-time scheduled trigger` with workflow name. Open automation detail. |
| Manual or debug | `Manual trigger` or `Debug trigger` with workflow name. Typed slash commands stay ordinary messages. |
| Workflow event | `Event trigger` and workflow name, with subject or result in the bubble. Open workflow source detail. |
| Another conversation | `From chat` and title. Open the originating turn. See [forks](#fork-from-here). |
| External message or MCP | Name the integration or client and conversation. Open a permitted link when available. |
| Unknown or unavailable | Use `Workflow trigger` with summary for a missing type. Leave unavailable sources static and report navigation failures in a Snackbar. |

On Android use `labelMedium` in `OnSurfaceVariant` with a `16dp` icon, `6dp`
gap and `16dp` `chevron-right`. Give title and summary one line each and
announce both in full. Use the source brand mark, tint GitHub and Slack like
the label and use `message-square` for WhatsApp or unknown apps. On iOS use a
compact badge with a brand icon or glyph and a chevron or external-link arrow.

### Model changes

Above any trigger source, show one end-aligned muted `labelMedium` line with
`sliders-horizontal` (`16` units, `6` gap) on the message starting a changed
run. Compare consecutive confirmed runs with known settings. Omit the first
run, same-run instructions, unconfirmed or rejected messages and effort-only
changes. Use the catalog name or identifier and group built-in defaults as `Okou`.

| Change | Caption |
| --- | --- |
| Model | `Model: <model>` with `· Fast` or `· Ultrafast` when applicable |
| Same model entering or leaving Ultrafast | `Speed: <speed>` with `Ultrafast`, `Fast` or `Standard` |
| Other Fast mode change | `Fast mode on` or `Fast mode off` |

## Structured feedback and inline references

Keep saved names literal and selectable in prose and quote notes. Follow
[Inline references](#inline-references) below for appearance, wrapping, and tap
targets. Preserve identity even for identical names or offline
computers. Reading a snapshot never starts a session, runs a workflow or
requests access. Unavailable snapshots stay readable. Leave templates,
paths, skills and unbound lookalikes as text. Return from a linked item to
the same position and draft.

- Android distinguishes `Chat` (`message-square`), `Project` (`folder`),
  `Computer` (`monitor`), `Artifact` and `File` (`file-text`), `Folder`
  (`folder-open`), `Template` (`presentation`) and `Skill` (`puzzle`). Show the
  full Project-relative path or slash name.
  Use muted `bodySmall` placeholders for unsupported content.
- Keep the submitted [template](composer-tools.md#templates) title visible
  through retries and catalog changes without exposing settings or preview
  addresses. Wrap explicit [visualization](composer-tools.md#visualization)
  labels in selection order below the message in muted `bodySmall`. Omit
  unknown or implicit choices and private instructions. Changes to the next
  draft leave the submitted message intact.

### Inline references

In [composer text](composer-tools.md#at-sign-mention-suggestions) and user
messages, inline references stay inline on the surrounding paragraph baseline
without breaking selection or Find, and never trigger network calls or
navigation until tapped. In drafts on both platforms and sent messages on
Android, join the computer name and saved Chrome profile names with `" · "` in
selection order.

- **Android (composer and sent messages):** Keep the localized type and name on
  the surrounding baseline in Medium weight, using a dedicated `16/24sp`
  user-message body role (`0` tracking, distinct from `17sp` `bodyLarge`)
  throughout the message editor, send transition, and ordinary user bubble
  (including comments on quotes) so inserting or removing a reference never
  resizes the line (preserving smaller roles in compact previews). Center a
  decorative outlined symbol at `1.125×` the actual scaled local font size
  (`18dp` at default `16sp`) within the existing line. At default size leave
  about `3dp` on each side of the symbol and `6dp` on each side of the short
  `1dp` vertical rule (`32%` `Primary`) between type and name, centered in their
  respective gaps. Above `1.3×` font scale, use the natural width of the
  enlarged spaces without extra padding so short labels still fit with
  punctuation. Keep a thin space after the name in the editor and before
  following content, omitting it when the reference ends a paragraph in a sent
  message so it cannot wrap onto an empty colored line (all spacing is visual
  only). Draw a rounded accent wash behind the occupied text on each line
  (`PrimaryContainer` with `OnPrimaryContainer` for the symbol, type, and name)
  with no outer stroke—at default size a `21dp` band within the `24dp` line and
  `4dp` corners, scaling with text while keeping space between lines clear and
  drawing native text selection above it. Decorations never increase line height
  or add an accessibility stop. Move short references to a fresh line together
  when possible; start a leading reference on the first line even at `200%`;
  keep the type with the start of a longer name while letting the full name or
  path wrap; allow a break after the reference; announce type and name once; and
  keep copy, selection, and Find free of decorative marks. In a sent message or
  note, taps open addresses and available chats, projects, artifacts, and
  computers by their bound identity.
- **iOS:** Composer drafts render rounded `muted`-fill inline pills (`6pt`
  thumbnail radius) containing a muted icon (`message-circle`, `monitor`,
  `folder`, `file`, `terminal`, or `package`) and title only (no localized type
  label or vertical rule). Show workspace files and folders by path without a
  leading `@`. In sent messages and quote notes, use Medium text on a `muted`
  fill without an icon, type label, vertical rule, or Chrome profiles. Prefix
  workspace files and computers with `@` and skills with `/`. Taps open
  `http`/`https` links, chats, and projects by their bound identity. Display
  other saved snapshots inline.

Group consecutive quotes from one source under a muted heading in the bubble.
Use a `2`-unit leading rule, `12` start padding, selectable muted excerpt and
the user's note with references.

| Source | Heading |
| --- | --- |
| For You | `Suggestion` with literal title and optional rationale |
| Forwarded chat | `Forwarded from “<title>”` |
| Artifact | `Quoted from <filename>` |
| Mail | `Quoted from an email draft` or `Quoted from a sent email` |
| Reply | `Quoted from your reply` with count variants |

On Android separate quotes with a `1dp` `OutlineVariant` line. Support math
outside suggestions. Use `OnSecondaryContainer` for borders, headings and
text under Find highlights. On iOS use `Quoted from <title>` for forwarded
chats, `Feedback on email draft` or `Feedback on sent email` for mail and
`Quoted passage` / `Quoted passages` for replies and artifacts.

### Voice messages

Play [voice clips](composer.md#voice-clips) in document order. Load private
audio only on play, follow the [buffering delay](media-viewers.md#video-and-audio-playback)
and pause on background, departure or recording. Keep private identifiers and
addresses hidden. Leave mixed text independently selectable.

- **Android** places full players on `CardFill` inside the bubble. Remember
  recent durations for the workspace session. Shorten the waveform before
  letting text grow the row. Show `hourglass` while buffering. On failure
  replace the disc icon with `circle-alert`, announce `Can’t play audio` with
  clip position and count for multiple recordings, and let the same control retry.
- **iOS** places one sequential player outside the bubble, full for voice
  alone and compact with files or text.

## Sent attachments

End-align files in authored order above the bubble, without fill, `8` apart.
Use [Result cards and stacks](conversation-cards.md#result-cards). Keep
[one-run Gmail files](conversation-approvals.md#one-run-gmail-attachments)
separate from ordinary uploads.

Show only the marked PNG for annotated images, including older messages.
Keep the same marked filename through summaries, previews, image details,
copy, export, sharing, loading and retry. Never expose the original. If the
marked copy cannot be identified, show the filename alone without actions
and exclude the message from link sharing. On access loss hide staged images
in both message and viewer until access returns.

- **Android** places a `GIF` badge (`92%` `SecondaryContainer` /
  `OnSecondaryContainer`, `4`-unit corners) `8dp` from bottom-start on
  animations and announces `Animated image` with the image. Keep a failed
  standalone tile
  with a centered `refresh-cw` labelled `Try again`. The rest still opens the
  [viewer](media-viewers.md#image-viewer). Stacks remain one control. Viewing
  an image, even by swiping, restores its thumbnail on return. Keep healthy
  tiles steady. Return keyboard or D-pad focus to the retried tile or, if no
  longer actionable, its message. Touch restores position alone.
- **iOS** opens files directly in the shared viewers and Quick Look. Recover
  thumbnails through the viewer.

## Reading and live history

Show accessible saved history immediately, including replies received in the
background. Refresh quietly using [automatic retries](../shared/state-and-feedback.md#automatic-retries).
Use a skeleton only on an uncached open. If the first read fails show
`Unable to load chat`, `Check your connection and try again. Your draft is
still here.` and `Try again`. On confirmed deletion or access denial, clear
history and saved position immediately and show the access-lost state.
Omission of a hidden chat from a list alone does not imply deletion.

Follow arrivals at the end. Hold the reading position while scrolled up,
selecting, or using a menu. Publish streamed text at most every `120ms` on both
platforms, always finishing and showing any started layout pass while the
transcript follows growth directly without its own animation. At the end of a
settled transcript, new sends, replies, triggers, activity, and completion rows
enter smoothly (on Android, `150ms` decelerating with a `10dp` upward lift;
`200ms` standard easing for existing rows shifting to make room outside
streaming; direct placement during streaming, initial open, chat switch, resume,
resize, or reduced motion). Keep the Okou avatar steady when an activity row
hands off to the first reply; opening or closing earlier turn work unfolds under
its summary with `disclosure` motion while the summary stays anchored, snapping
under reduced motion. Direct links, notifications, and search targets take
priority over saved positions.

Conversation first-read skeletons follow
[shared skeleton shimmer](../shared/state-and-feedback.md#skeleton-and-progress-geometry)
and show two exchanges `24` apart: trailing `40`-tall user bubbles (`60%` /
`45%` wide, `14` corners) and reply blocks under a `28` avatar block (`8`
corners) with `16`-tall text bars (`8` corners, `8` gaps).

- **Android** restores the last visible message and offset for recent chats per
  account and workspace. Open at latest when no position remains or after
  reaching the end. Center a fitting target or top-align a tall one. Highlight
  for about `2s` in `SecondaryContainer` with `2dp` outset and `4dp` corners.
  Move accessibility focus without scrolling again. Show the shared top
  progress bar (`Syncing messages…`) when refreshing stale history (ten minutes
  or older) or immediately on a third consecutive sync failure, omitting a
  freshness-only bar when active send, queue, processing, reply, or recovery UI
  is already displayed. On repeated refresh failure offer `Retry` once in a
  Snackbar over history.
- **iOS** restores position during the session. Cold starts open at latest
  unless targeting a message. Show the destination on the first frame and
  keep text below a reloading HTML preview steady at the same width.

### Reading jump

Place one centered [floating control](../shared/components.md#floating-controls)
(flat borderless `FloatingControl` on Android; native Liquid Glass on iOS)
with `arrow-down` above the composer when away from the end. On Android, glide
to the end over `250ms` (`transition`), starting one screen above the end from
more than eight rows back so a long chat does not rush past; on iOS, use native
animated scrolling (jumping immediately under Reduce Motion), or return with the
[sent message](drafts-and-delivery.md#sending-a-message). Hide the control at
the bottom and under an open Android [suggestion panel](composer-tools.md#suggestion-panel).

On Android leave `8dp` above the composer or Snackbar. Fade and scale from
`0.8` with `press` motion. Remove interaction and accessibility on exit.
Without a composer, fade the last `24dp` when content continues below.
Use the first applicable accessible label.

| Label | Condition |
| --- | --- |
| `New reply` | Unseen reply while reading above the end. Clear when displayed. |
| `View progress` | Active run more than `80dp` below. Jump to its progress. |
| `Back to latest` | Otherwise more than `80dp` from the end. |

On iOS show `Scroll to bottom` more than `20pt` from the end. Use scale and
opacity, opacity alone with reduced motion.

## Automatic read

Clear the unread dot, Unread entry and Project count as soon as the latest
known reply is visible in the foreground. Saved history must cover the unread
point. Skeletons, older content and offscreen replies do not count. Preserve
later unseen replies and silently restore unread status if confirmation fails.

`Mark as unread` takes priority over automatic reads of the same reply.
Resume automatic reads on the next visit. On iOS also resume if a newer
reply becomes visible during the same visit.

## Run activity and turn summaries

Start a turn for every manual message, including instructions during a run,
and for each delivered trigger. Keep the latest reply and
[workflow recaps](conversation-cards.md#workflow-recaps) visible. Collapse
earlier replies into a timeline and surface their remaining
[Deliverables](conversation-cards.md#deliverables) below the answer.

On success, place the final reply and actions after instructions sent before
that reply even if confirmed later. Stop at the first instruction sent after
the reply. Keep original order during work and on failure or stop.

### Reply identity

Above the reply, leave `8` below a `28 × 28` avatar with `0.3×` corner radius,
the brand texture and a crop showing head and green collar. Announce `Okou`
without a visible name. Share its stable `28`-unit line with the summary or
live activity unless actions separate them. On Android extend the summary
touch target up to `10dp` above and below this line.

Animate only the latest assistant group at rest while visible, following
[avatar timing](../shared/motion.md#shared-rhythmic-timings-and-clocks).
Keep it continuous through activity, reply and completion. Hold earlier groups
and reduced-motion avatars still. Android shows crossed eyes on failure and a
surprised expression on stop. Keep the identity line even before the first
reply. A stopped run shows `circle-pause` and `Run paused — resume anytime.`
`8` below it.

Hiding avatars in Lab removes their space, placeholders, animation and
accessibility stops. Keep activity, summaries, status, actions, share
selection and the New Chat greeting intact.

### Activity and Stop

Show one status line through queueing and work. Refresh the visible summary
roughly every `15s`. Move activity below a new instruction while leaving the
previous turn's summary above it. See [Queue and Stop](drafts-and-delivery.md#queue-and-stop)
for interruption and recovery.

Show `Waiting in queue…` while queued and `Thinking…` while running without
a summary. Localize these labels and preserve the original summary text.
Use the same text for screen readers. Keep the thinking mark in both states.
Pause phrase rotation for VoiceOver. On Android
use a `16dp` icon slot, `8dp` gaps, a single muted `bodyMedium` line at least
`24dp` high and `24dp` optical clearance between the final row and composer.
Cycle amber/coral, coral/pink, blue/light blue and teal/lime with a `1.44s`
hold and `0.56s` blend. Breathe over `2.8s` and sweep the sheen every `5.6s`.
Pause offscreen or in background and hold amber under reduced motion.

### Summary and timeline

Count a saved workflow recap and confirmation together. Omit the summary
without a reply. For one reply show a static duration beside the avatar
(`32dp` minimum on Android, omitted if unavailable). For two or more use an
[inline action](../shared/components.md#inline-text-actions) with duration and
step count, collapsed initially and restored per turn.

- Exclude queue wait. Use `Working for 1 min · 1 step` or `Worked for 1 min ·
  2 steps`. Omit steps for a single reply. Show seconds under a minute, rounded
  minutes under an hour, then hours and minutes.
- Lead muted `bodyMedium` text with one `16`-unit `hourglass` and announce the
  phase. End an expandable row with a `16`-unit `chevron-right` turning down
  when open. List steps chronologically in muted body text `16` apart,
  indented `28` beside a `1`-unit `divider` rail at `80%` under the avatar
  center. Remove unmatched live previews on success. Keep partial text on
  stop or failure.

### Completion and follow-ups

On success leave `24` after final content or actions and show a finish line
at least `24` high, aligned to prose. Pair one of eight finish phrases with
local completion time in italic serif `bodyMedium`, `OnSurfaceVariant` at
`80%` on Android or `50%` on iOS. Leave `8` gaps and extend a `1`-unit
`divider` at `40%` to the end. Remove the footer on the next send, queued
trigger or new turn.

Offer [follow-ups](composer.md#recommended-follow-up) in the empty composer.
Reuse [saved suggestions](../shared/state-and-feedback.md#data-patterns) on
return without shifting history. Keep the footer but suppress suggestions
when the latest completed turn contains an [Options card](conversation-approvals.md#options-preview-and-confirmation),
even inside a collapsed step. Plain text and code examples leave suggestions
available. Resume on the next eligible turn.

## Failed replies and recovery

End a failed turn with one card `8` below content. Use `clock` for a resumable
time, length or autonomy limit and `circle-alert` otherwise. Keep historical
reasons readable. Offer actions only on the latest unresolved failure.
Stack account, usage and balance facts as [read-only details](../shared/components.md#read-only-detail-cards).
`Try again` and `Continue` each send one [continuation](drafts-and-delivery.md#send-and-queue)
without replacing the draft.

| Confirmed failure | Guidance and actions |
| --- | --- |
| Execution timeout, autonomy or reply length limit | Explain the limit, keep produced content and offer `Continue`. |
| Storage full or out of memory | Explain the interruption, keep content and offer `Try again`. |
| Sandbox DNS unavailable or Codex temporarily unavailable | Explain the temporary problem and offer `Try again` in the same chat with the same model. |
| Model rate limit, timeout, provider error or interruption | Explain the condition. Offer `Try again` or `Switch model`. |
| Model restricted or unavailable | Offer `Switch model` and enable `Try again` after saving an eligible replacement. |
| Model account limit | Show the account, known renewal times and eligible reset count. Offer `Switch model`, an eligible [Codex reset](conversation-approvals.md#codex-usage-resets) or `Continue` for Google AI without a paid reset. |
| Provider quota exhausted or credentials expired | Explain why. Offer `Open Subscriptions` (`Open model settings` on iOS). Back restores chat and draft. |
| Insufficient Okou credits | Show the known balance and `Open Credit balance`. On iOS use `Out of credits` with `Check credits` to refresh. Follow [billing restrictions](conversation-approvals.md#billing-and-link-wallet-handoffs). |
| Claude terms required | Offer [`Open Claude`](../shared/layout-and-navigation.md#external-links). |
| Conversation or context limit | Explain and offer `New chat`. |
| Oversized input or image, safety refusal | Explain the constraint and keep editing available. |
| Claude or Google verification | Explain provider verification. For Google open Antigravity with the same account. Avoid automatic retry. |
| Other failures including internal sign-in errors | `This run couldn’t finish` and `Send “continue” here to ask Okou to pick up where it left off.` Omit recovery buttons. |

Use a borderless `CardFill` on Android with `16dp` horizontal and `12dp` vertical
padding. Align the muted `16dp` glyph to the Medium `Callout` title's first
line with a `10dp` gap. Place muted `bodyMedium` detail `2dp` below. Use the
[delayed skeleton](../shared/state-and-feedback.md#skeleton-and-progress-geometry)
with `Loading recovery options…` on first read. Refresh in place.
Order tonal actions as model switch, retry or continuation, then reset, with
`12dp` horizontal or `8dp` stacked gaps. On iOS use `Card` and a `0.5pt`
`Border` hairline.

## Reply actions

Align one compact row with the prose at the end of each turn with available
actions. Omit it during share selection. Use `16`-unit icons at a `32`-unit
horizontal pitch (preserving `48dp` vertical touch-target expansion on Android
and `36 × 44pt` inline targets on iOS per
[accessibility targets](../shared/foundations.md#spacing-shape-and-accessibility)).
Style icons and Credit usage in `Placeholder` (`gray-600`) at rest; checked
rating toggles use `OnSecondaryContainer` on `SecondaryContainer`, preserving
color during navigation or reads and dimming when saving or failed. After a
successful copy, change `copy` to `check` for the [confirmation interval](../shared/motion.md#shared-rhythmic-timings-and-clocks).
A [share link for a reply](sharing.md#single-reply) includes the saved reply
and any eligible prompts that led to it.

**Android** orders `Copy reply`, `Share reply`, `Good response`, `Bad response`,
[Credit usage](#credit-usage) and `More reply actions` (`⋮`). Keep the primary
actions together and align `⋮` to the trailing edge of the last line. Count
pending credit usage as an action. Omit the row
on an unfinished user-only instruction. Keep a row with available actions
under the identity header even on a completed turn without text. Use `32dp`
circles with `4dp` wrap gaps, `8dp` start outset and `8dp` above except directly
under that header. Keep controls steady and block further reply actions
throughout panel opening, preview preparation and dismissal. Return keyboard
focus to the initiating action.

- `Copy reply` copies the [rendered text](conversation-content.md#selection-and-copy),
  including tables, image descriptions, permitted links and
  [Options text](conversation-approvals.md#options-preview-and-confirmation).
  Honor the latest copy action. Use `Reply copied` through Android 12L, system
  feedback from Android 13 and `Couldn’t copy reply.` on failure.
- `Share reply` opens the fixed-selection preview.
- Offer [Fork from here](#fork-from-here) and `View run logs` in More when
  eligible. Hide an empty menu. Open [logs externally](../shared/layout-and-navigation.md#external-links)
  only for a known run with [debug access](../platform/android/developer-options.md) enabled.

**iOS** presents `Copy response`, `Share response` and Credit usage.
`Copy response` copies the original reply text, including Markdown syntax.
In the `share-2` menu, `Share text…` passes the same text to the system share
sheet without the prompt. Show inline progress while creating a workspace
or public link and a check after copying.

### Fork from here

Allow forks from a completed reply. On Android offer `Fork from here` in More
on the last saved text reply of the turn after draft restoration. Exclude
streaming, failed and status-only turns. Use the [fork composer](composer.md#reply-forks).
Above the fork's first message show `git-branch` and `Forked from <chat title>`.
Open and highlight the exact source reply when accessible. Otherwise keep
the label static.

### Selection quote and fork

For a completed, non-error reply with an editable composer outside sharing,
use the [selection menu for the input method](../shared/foundations.md#platform-differences-theme-and-color).
`Quote` appends a [passage](composer.md#quoted-passages)
and focuses its note. `Fork` opens the [fork composer](composer.md#reply-forks)
with that passage. Follow [selectable content](conversation-content.md#selection-and-copy)
for both actions.

On Android place eligible actions immediately after Copy, ahead of Select all
and third-party actions, keeping a primary Smart Selection action first.
Leave the native menu unchanged for an empty selection. Associate a passage
with a particular location only when the match is unique.

### Response feedback

Keep ratings private and outside shared conversations. Show one pair of
toggles per run when a nonempty response is saved. Move them to the latest
turn with reply content without changing the rating or closing a form.
Status alone leaves them in place.

While ratings load on entry, preserve confirmed selections, disable toggles
and form submission, and leave the conversation usable. On failure dim the
icons and show `Couldn’t load feedback.` Clear feedback notices on departure.
Preserve form input across refresh and allow editing and cancellation until
submission.

- `Good response` saves immediately and clears previous reasons and comments.
  Tap a checked rating again to remove it. Keep checked circles visible during
  saves. Show progress in the active slot and announce `Saving…`. On failure
  retain the confirmed selection and show `Couldn’t save feedback.`
- `Bad response` opens the [mixed form](../shared/components.md#mixed-form-sheets)
  `What could be better?` Under `Reasons (optional)` wrap multi-select chips
  in order, `Inaccurate result`, `Didn’t follow instructions`, `Incomplete
  content`, `Poor formatting`, `Too slow or stuck` and `Other`. Follow with
  multiline `Additional feedback (optional)` and a count up to `2,000`.
- Cancel or dismissal keeps the rating. Allow `Submit feedback` even when
  empty. Close on confirmation. On failure keep input editable and show
  `Couldn’t save feedback.` above the actions.

### Credit usage

Show `coins` with a tabular settled total, including zero, on each run's last
eligible turn. Open `Credit usage` with `Total credits` and [grouped breakdowns](../shared/components.md#read-only-detail-cards).
Combine built-in defaults and presets under `Okou`.

- **Android** shows available totals immediately in `labelMedium`. Reserve
  a blank inactive `72dp` slot on first load. Fade in with `press` motion.
  Release it quietly on failure or no result without moving sibling icons.
  Remove a now-empty row.
- **iOS** hides the count while loading or absent. On error offer `Usage
  unavailable` beside the icon and open the sheet with the error and `Try again`.

## Verification

- Check greeting, title, Project and trigger labels in narrow and wide layouts,
  with large text and RTL.
- Compare a saved position, a search hit and a live reply. Check jump labels
  and access loss. After `Mark as unread`, view a newer reply before leaving
  the chat and check the unread dot on each platform.
- In a non-English chat, compare the visible and spoken status from queueing
  through the first summary. Follow another instruction through completion,
  failure or pause. Check avatar visibility settings and reduced motion.
- Check same-name references, annotated files and voice playback through
  interruption and return. Verify original images stay private.
- Compare a historical failure with the latest one. Keep the user's draft
  when continuing or changing models.
- Copy a reply with a Markdown link. Compare it with copying, quoting or
  forking a selection. On iOS check what `Share text…` and a share link
  include. Check focus on return.
- Check feedback cancellation and failed saves, private ratings and a zero
  credit total in light and dark themes. On Android, check the alignment of
  `⋮` as the credit total loads, clears or wraps.
